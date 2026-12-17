/*
 * YAPS Native CV Core — EDLines-Inspired Snap Line Extractor & Edge Refiner (Apache-2.0)
 */
#include "line_snap_engine.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <vector>

namespace yaps {

namespace {

struct Pt2f {
    float x;
    float y;
};

struct RawSegment {
    float x1, y1, x2, y2;
    float tx, ty;   // unit tangent
    float nx, ny;   // unit normal aligned with gradient
    float length;
    float strength;
    bool merged = false;
};

void downscaleToLuma(const BitmapGuard& bmp, int maxDim, int& outW, int& outH, std::vector<float>& luma) {
    const int srcW = bmp.width();
    const int srcH = bmp.height();
    const int maxSrc = std::max(srcW, srcH);
    const float scale = (maxSrc > maxDim) ? (static_cast<float>(maxDim) / maxSrc) : 1.0f;
    outW = std::max(16, static_cast<int>(std::round(srcW * scale)));
    outH = std::max(16, static_cast<int>(std::round(srcH * scale)));
    luma.resize(static_cast<size_t>(outW) * outH);

    const float sx = static_cast<float>(srcW) / outW;
    const float sy = static_cast<float>(srcH) / outH;

    for (int y = 0; y < outH; ++y) {
        int yStart = clampi(static_cast<int>(y * sy), 0, srcH - 1);
        int yEnd = clampi(static_cast<int>((y + 1) * sy), yStart + 1, srcH);
        int yStep = std::max(1, (yEnd - yStart) / 2);
        for (int x = 0; x < outW; ++x) {
            int xStart = clampi(static_cast<int>(x * sx), 0, srcW - 1);
            int xEnd = clampi(static_cast<int>((x + 1) * sx), xStart + 1, srcW);
            int xStep = std::max(1, (xEnd - xStart) / 2);
            float acc = 0.0f;
            int cnt = 0;
            for (int yy = yStart; yy < yEnd; yy += yStep) {
                const uint8_t* row = bmp.rowPtr(yy);
                for (int xx = xStart; xx < xEnd; xx += xStep) {
                    const uint8_t* p = row + xx * 4;
                    acc += rgbToLuma(p[0], p[1], p[2]);
                    ++cnt;
                }
            }
            luma[y * outW + x] = cnt > 0 ? (acc / cnt) : 0.0f;
        }
    }
}

void smooth3x3(const std::vector<float>& src, std::vector<float>& dst, int w, int h) {
    dst.resize(static_cast<size_t>(w) * h);
    for (int y = 0; y < h; ++y) {
        int ym = std::max(0, y - 1);
        int yp = std::min(h - 1, y + 1);
        for (int x = 0; x < w; ++x) {
            int xm = std::max(0, x - 1);
            int xp = std::min(w - 1, x + 1);
            float v =
                src[ym * w + xm] + 2.0f * src[ym * w + x] + src[ym * w + xp] +
                2.0f * src[y * w + xm] + 4.0f * src[y * w + x] + 2.0f * src[y * w + xp] +
                src[yp * w + xm] + 2.0f * src[yp * w + x] + src[yp * w + xp];
            dst[y * w + x] = v * (1.0f / 16.0f);
        }
    }
}

void computeScharr(
    const std::vector<float>& img,
    int w,
    int h,
    std::vector<float>& gx,
    std::vector<float>& gy,
    std::vector<float>& mag
) {
    const size_t n = static_cast<size_t>(w) * h;
    gx.assign(n, 0.0f);
    gy.assign(n, 0.0f);
    mag.assign(n, 0.0f);
    for (int y = 1; y < h - 1; ++y) {
        const float* r0 = img.data() + (y - 1) * w;
        const float* r1 = img.data() + y * w;
        const float* r2 = img.data() + (y + 1) * w;
        for (int x = 1; x < w - 1; ++x) {
            float dx = (-3.0f * r0[x - 1] + 3.0f * r0[x + 1]
                        -10.0f * r1[x - 1] + 10.0f * r1[x + 1]
                        -3.0f * r2[x - 1] + 3.0f * r2[x + 1]) * (1.0f / 16.0f);
            float dy = (-3.0f * r0[x - 1] - 10.0f * r0[x] - 3.0f * r0[x + 1]
                        +3.0f * r2[x - 1] + 10.0f * r2[x] + 3.0f * r2[x + 1]) * (1.0f / 16.0f);
            size_t idx = static_cast<size_t>(y) * w + x;
            gx[idx] = dx;
            gy[idx] = dy;
            mag[idx] = std::hypot(dx, dy);
        }
    }
}

// Total least squares line fit on pts[start .. end)
struct LineFit {
    float cx, cy;
    float tx, ty; // unit direction
    float nx, ny; // unit normal (-ty, tx)
};

LineFit fitLineTls(const std::vector<Pt2f>& pts, int start, int end) {
    double sx = 0.0, sy = 0.0;
    int count = end - start;
    for (int i = start; i < end; ++i) {
        sx += pts[i].x;
        sy += pts[i].y;
    }
    double cx = sx / count;
    double cy = sy / count;
    double sxx = 0.0, sxy = 0.0, syy = 0.0;
    for (int i = start; i < end; ++i) {
        double dx = pts[i].x - cx;
        double dy = pts[i].y - cy;
        sxx += dx * dx;
        sxy += dx * dy;
        syy += dy * dy;
    }
    double theta = 0.5 * std::atan2(2.0 * sxy, sxx - syy);
    float tx = static_cast<float>(std::cos(theta));
    float ty = static_cast<float>(std::sin(theta));
    return LineFit{
        static_cast<float>(cx),
        static_cast<float>(cy),
        tx, ty,
        -ty, tx
    };
}

float pointLineDist(const LineFit& lf, const Pt2f& p) {
    return std::fabs((p.x - lf.cx) * lf.nx + (p.y - lf.cy) * lf.ny);
}

void splitChainIntoSegments(
    const std::vector<Pt2f>& chain,
    int minChainPixels,
    const std::vector<float>& gx,
    const std::vector<float>& gy,
    const std::vector<float>& mag,
    int w,
    int h,
    std::vector<RawSegment>& outSegs
) {
    const int n = static_cast<int>(chain.size());
    if (n < minChainPixels) return;

    int i = 0;
    while (i + minChainPixels <= n) {
        int end = i + minChainPixels;
        LineFit lf = fitLineTls(chain, i, end);
        float maxErr = 0.0f;
        for (int k = i; k < end; ++k) {
            maxErr = std::max(maxErr, pointLineDist(lf, chain[k]));
        }
        if (maxErr > 1.35f) {
            i += 2;
            continue;
        }
        // Extend segment greedily while pixels remain collinear
        int consecutiveOutliers = 0;
        int lastGood = end;
        int refitCounter = 0;
        while (end < n) {
            float d = pointLineDist(lf, chain[end]);
            if (d <= 1.55f) {
                lastGood = end + 1;
                consecutiveOutliers = 0;
                if (++refitCounter >= 8) {
                    lf = fitLineTls(chain, i, lastGood);
                    refitCounter = 0;
                }
            } else {
                if (++consecutiveOutliers >= 2) break;
            }
            ++end;
        }
        int segCount = lastGood - i;
        if (segCount >= minChainPixels) {
            lf = fitLineTls(chain, i, lastGood);
            // Project endpoints onto principal axis
            float tMin = 1e9f, tMax = -1e9f;
            double gxSum = 0.0, gySum = 0.0;
            double alignedMagSum = 0.0;
            for (int k = i; k < lastGood; ++k) {
                float proj = (chain[k].x - lf.cx) * lf.tx + (chain[k].y - lf.cy) * lf.ty;
                tMin = std::min(tMin, proj);
                tMax = std::max(tMax, proj);
                int px = clampi(static_cast<int>(chain[k].x + 0.5f), 0, w - 1);
                int py = clampi(static_cast<int>(chain[k].y + 0.5f), 0, h - 1);
                size_t idx = static_cast<size_t>(py) * w + px;
                gxSum += gx[idx];
                gySum += gy[idx];
                alignedMagSum += std::fabs(gx[idx] * lf.nx + gy[idx] * lf.ny);
            }
            float length = tMax - tMin;
            float meanAligned = static_cast<float>(alignedMagSum / segCount);
            if (length >= static_cast<float>(minChainPixels) && meanAligned >= 6.0f) {
                float nx = lf.nx;
                float ny = lf.ny;
                if (gxSum * nx + gySum * ny < 0.0) {
                    nx = -nx;
                    ny = -ny;
                }
                RawSegment seg{};
                seg.x1 = lf.cx + tMin * lf.tx;
                seg.y1 = lf.cy + tMin * lf.ty;
                seg.x2 = lf.cx + tMax * lf.tx;
                seg.y2 = lf.cy + tMax * lf.ty;
                seg.tx = lf.tx;
                seg.ty = lf.ty;
                seg.nx = nx;
                seg.ny = ny;
                seg.length = length;
                seg.strength = meanAligned;
                outSegs.push_back(seg);
            }
        }
        i = std::max(i + 2, lastGood);
    }
}

bool isQuadConvex(const std::array<float, 8>& q) {
    float sign = 0.0f;
    for (int i = 0; i < 4; ++i) {
        int j = (i + 1) % 4;
        int k = (i + 2) % 4;
        float ax = q[i * 2], ay = q[i * 2 + 1];
        float bx = q[j * 2], by = q[j * 2 + 1];
        float cx = q[k * 2], cy = q[k * 2 + 1];
        float cross = (bx - ax) * (cy - by) - (by - ay) * (cx - bx);
        if (std::fabs(cross) < 1e-6f) return false;
        if (sign == 0.0f) sign = cross;
        else if ((sign > 0.0f && cross < 0.0f) || (sign < 0.0f && cross > 0.0f)) return false;
    }
    return true;
}

} // namespace

std::vector<float> extractSnapLines(
    const BitmapGuard& bmp,
    int workMaxDim,
    float minLengthRatio
) {
    std::vector<float> result;
    if (!bmp.isValidRgba()) return result;

    int w = 0, h = 0;
    std::vector<float> lumaRaw, luma;
    downscaleToLuma(bmp, std::max(128, workMaxDim), w, h, lumaRaw);
    smooth3x3(lumaRaw, luma, w, h);

    std::vector<float> gx, gy, mag;
    computeScharr(luma, w, h, gx, gy, mag);

    // Adaptive gradient threshold from magnitude statistics
    double sum = 0.0, sumSq = 0.0;
    int count = 0;
    for (int y = 2; y < h - 2; ++y) {
        for (int x = 2; x < w - 2; ++x) {
            float m = mag[y * w + x];
            sum += m;
            sumSq += static_cast<double>(m) * m;
            ++count;
        }
    }
    double mean = (count > 0) ? (sum / count) : 12.0;
    double var = (count > 0) ? std::max(0.0, sumSq / count - mean * mean) : 64.0;
    float gradThresh = clampf(static_cast<float>(mean + 0.9 * std::sqrt(var)), 8.0f, 34.0f);
    float anchorContrast = 2.5f;

    // Direction map: 0 = horizontal edge (|gy| >= |gx|), 1 = vertical edge (|gx| > |gy|)
    std::vector<uint8_t> dirMap(static_cast<size_t>(w) * h, 0);
    for (size_t idx = 0; idx < mag.size(); ++idx) {
        dirMap[idx] = (std::fabs(gx[idx]) > std::fabs(gy[idx])) ? 1 : 0;
    }

    // Collect anchor pixels (local maxima perpendicular to edge tangent)
    struct Anchor {
        int x, y;
        float m;
    };
    std::vector<Anchor> anchors;
    anchors.reserve(static_cast<size_t>(w * h / 16));
    for (int y = 2; y < h - 2; y += 2) {
        for (int x = 2; x < w - 2; x += 2) {
            size_t idx = static_cast<size_t>(y) * w + x;
            float m = mag[idx];
            if (m < gradThresh) continue;
            if (dirMap[idx] == 0) {
                // Horizontal edge -> compare vertically
                if (m - mag[(y - 1) * w + x] >= anchorContrast &&
                    m - mag[(y + 1) * w + x] >= anchorContrast) {
                    anchors.push_back({x, y, m});
                }
            } else {
                // Vertical edge -> compare horizontally
                if (m - mag[y * w + (x - 1)] >= anchorContrast &&
                    m - mag[y * w + (x + 1)] >= anchorContrast) {
                    anchors.push_back({x, y, m});
                }
            }
        }
    }

    std::sort(anchors.begin(), anchors.end(), [](const Anchor& a, const Anchor& b) {
        return a.m > b.m;
    });

    std::vector<uint8_t> visited(static_cast<size_t>(w) * h, 0);
    std::vector<RawSegment> rawSegs;
    const int minChainPixels = std::max(10, static_cast<int>(0.045f * std::min(w, h)));
    const float traceThresh = gradThresh * 0.55f;

    auto traceHalf = [&](int startX, int startY, int stepSign, std::vector<Pt2f>& outPts) {
        int x = startX;
        int y = startY;
        uint8_t curDir = dirMap[y * w + x];
        int dx = (curDir == 0) ? stepSign : 0;
        int dy = (curDir == 1) ? stepSign : 0;

        for (int step = 0; step < w + h; ++step) {
            // 3 forward candidate neighbors along (dx, dy)
            int cands[3][2];
            if (dx != 0) {
                cands[0][0] = x + dx; cands[0][1] = y;
                cands[1][0] = x + dx; cands[1][1] = y - 1;
                cands[2][0] = x + dx; cands[2][1] = y + 1;
            } else {
                cands[0][0] = x;     cands[0][1] = y + dy;
                cands[1][0] = x - 1; cands[1][1] = y + dy;
                cands[2][0] = x + 1; cands[2][1] = y + dy;
            }
            int bestX = -1, bestY = -1;
            float bestM = traceThresh;
            for (int c = 0; c < 3; ++c) {
                int nx = cands[c][0];
                int ny = cands[c][1];
                if (nx <= 1 || nx >= w - 2 || ny <= 1 || ny >= h - 2) continue;
                size_t nIdx = static_cast<size_t>(ny) * w + nx;
                if (visited[nIdx]) continue;
                if (mag[nIdx] > bestM) {
                    bestM = mag[nIdx];
                    bestX = nx;
                    bestY = ny;
                }
            }
            if (bestX < 0) break;
            x = bestX;
            y = bestY;
            size_t idx = static_cast<size_t>(y) * w + x;
            visited[idx] = 1;
            outPts.push_back({static_cast<float>(x), static_cast<float>(y)});

            // Allow smooth turning between horizontal and vertical edge traversal
            uint8_t nextDir = dirMap[idx];
            if (nextDir != curDir) {
                curDir = nextDir;
                if (curDir == 0) {
                    dx = (gx[idx] * dy >= 0.0f) ? 1 : -1;
                    if (dx == 0) dx = stepSign;
                    dy = 0;
                } else {
                    dy = (gy[idx] * dx >= 0.0f) ? 1 : -1;
                    if (dy == 0) dy = stepSign;
                    dx = 0;
                }
            }
        }
    };

    std::vector<Pt2f> fwd, bwd, chain;
    for (const auto& anc : anchors) {
        size_t idx = static_cast<size_t>(anc.y) * w + anc.x;
        if (visited[idx]) continue;
        visited[idx] = 1;

        fwd.clear();
        bwd.clear();
        traceHalf(anc.x, anc.y, +1, fwd);
        traceHalf(anc.x, anc.y, -1, bwd);

        chain.clear();
        chain.reserve(bwd.size() + 1 + fwd.size());
        for (auto it = bwd.rbegin(); it != bwd.rend(); ++it) {
            chain.push_back(*it);
        }
        chain.push_back({static_cast<float>(anc.x), static_cast<float>(anc.y)});
        for (const auto& p : fwd) {
            chain.push_back(p);
        }

        if (static_cast<int>(chain.size()) >= minChainPixels) {
            splitChainIntoSegments(chain, minChainPixels, gx, gy, mag, w, h, rawSegs);
        }
    }

    // Collinear segment merging (angle < 3.5 deg, perp dist < 4px, gap < 0.12 * maxDim bridged by gradient)
    std::sort(rawSegs.begin(), rawSegs.end(), [](const RawSegment& a, const RawSegment& b) {
        return a.length > b.length;
    });

    const float cosAngleTol = std::cos(3.5f * kDegToRad);
    const float maxGap = 0.12f * std::max(w, h);
    const float minFinalLen = std::max(14.0f, minLengthRatio * std::min(w, h));

    std::vector<RawSegment> mergedSegs;
    mergedSegs.reserve(rawSegs.size());

    for (size_t i = 0; i < rawSegs.size(); ++i) {
        if (rawSegs[i].merged) continue;
        RawSegment cur = rawSegs[i];
        bool changed = true;
        while (changed) {
            changed = false;
            float cx = 0.5f * (cur.x1 + cur.x2);
            float cy = 0.5f * (cur.y1 + cur.y2);
            float halfLen = 0.5f * cur.length;

            for (size_t j = i + 1; j < rawSegs.size(); ++j) {
                if (rawSegs[j].merged) continue;
                const auto& cand = rawSegs[j];
                float dotT = std::fabs(cur.tx * cand.tx + cur.ty * cand.ty);
                if (dotT < cosAngleTol) continue;

                float d1 = std::fabs((cand.x1 - cx) * cur.nx + (cand.y1 - cy) * cur.ny);
                float d2 = std::fabs((cand.x2 - cx) * cur.nx + (cand.y2 - cy) * cur.ny);
                if (std::max(d1, d2) > 4.0f) continue;

                float p1 = (cand.x1 - cx) * cur.tx + (cand.y1 - cy) * cur.ty;
                float p2 = (cand.x2 - cx) * cur.tx + (cand.y2 - cy) * cur.ty;
                float cMin = std::min(p1, p2);
                float cMax = std::max(p1, p2);

                float gap = 0.0f;
                float bridgeStart = 0.0f, bridgeEnd = 0.0f;
                if (cMin > halfLen) {
                    gap = cMin - halfLen;
                    bridgeStart = halfLen;
                    bridgeEnd = cMin;
                } else if (cMax < -halfLen) {
                    gap = -halfLen - cMax;
                    bridgeStart = cMax;
                    bridgeEnd = -halfLen;
                }
                if (gap > maxGap) continue;

                // Verify bridge has supporting edge energy if there is a gap
                if (gap > 3.0f) {
                    int steps = std::max(4, static_cast<int>(gap / 2.0f));
                    float bridgeGrad = 0.0f;
                    for (int s = 1; s < steps; ++s) {
                        float t = bridgeStart + (bridgeEnd - bridgeStart) * (static_cast<float>(s) / steps);
                        int bx = clampi(static_cast<int>(cx + t * cur.tx + 0.5f), 0, w - 1);
                        int by = clampi(static_cast<int>(cy + t * cur.ty + 0.5f), 0, h - 1);
                        size_t bIdx = static_cast<size_t>(by) * w + bx;
                        bridgeGrad += std::fabs(gx[bIdx] * cur.nx + gy[bIdx] * cur.ny);
                    }
                    bridgeGrad /= std::max(1, steps - 1);
                    if (bridgeGrad < 0.35f * gradThresh) continue;
                }

                // Merge candidate into cur
                rawSegs[j].merged = true;
                float wA = cur.length;
                float wB = cand.length;
                float signB = (cur.tx * cand.tx + cur.ty * cand.ty >= 0.0f) ? 1.0f : -1.0f;
                float ntx = wA * cur.tx + wB * signB * cand.tx;
                float nty = wA * cur.ty + wB * signB * cand.ty;
                float tNorm = std::hypot(ntx, nty);
                if (tNorm > 1e-6f) {
                    cur.tx = ntx / tNorm;
                    cur.ty = nty / tNorm;
                }
                float candNx = -cur.ty;
                float candNy = cur.tx;
                if (candNx * cur.nx + candNy * cur.ny < 0.0f) {
                    candNx = -candNx;
                    candNy = -candNy;
                }
                cur.nx = candNx;
                cur.ny = candNy;

                float newCx = (wA * cx + wB * 0.5f * (cand.x1 + cand.x2)) / (wA + wB);
                float newCy = (wA * cy + wB * 0.5f * (cand.y1 + cand.y2)) / (wA + wB);
                float projs[4] = {
                    (cur.x1 - newCx) * cur.tx + (cur.y1 - newCy) * cur.ty,
                    (cur.x2 - newCx) * cur.tx + (cur.y2 - newCy) * cur.ty,
                    (cand.x1 - newCx) * cur.tx + (cand.y1 - newCy) * cur.ty,
                    (cand.x2 - newCx) * cur.tx + (cand.y2 - newCy) * cur.ty
                };
                float tMin = *std::min_element(projs, projs + 4);
                float tMax = *std::max_element(projs, projs + 4);
                cur.x1 = newCx + tMin * cur.tx;
                cur.y1 = newCy + tMin * cur.ty;
                cur.x2 = newCx + tMax * cur.tx;
                cur.y2 = newCy + tMax * cur.ty;
                cur.length = tMax - tMin;
                cur.strength = (wA * cur.strength + wB * cand.strength) / (wA + wB);
                changed = true;
                break;
            }
        }
        if (cur.length >= minFinalLen) {
            mergedSegs.push_back(cur);
        }
    }

    // Score & normalize to [0, 1]
    float maxStrength = 1.0f;
    for (const auto& s : mergedSegs) {
        maxStrength = std::max(maxStrength, s.strength);
    }
    std::sort(mergedSegs.begin(), mergedSegs.end(), [](const RawSegment& a, const RawSegment& b) {
        return (a.length * a.strength) > (b.length * b.strength);
    });

    const size_t maxKeep = std::min<size_t>(mergedSegs.size(), 160);
    result.reserve(maxKeep * 7);
    const float invW = 1.0f / static_cast<float>(w);
    const float invH = 1.0f / static_cast<float>(h);

    for (size_t i = 0; i < maxKeep; ++i) {
        const auto& s = mergedSegs[i];
        float x1 = clampf(s.x1 * invW, 0.0f, 1.0f);
        float y1 = clampf(s.y1 * invH, 0.0f, 1.0f);
        float x2 = clampf(s.x2 * invW, 0.0f, 1.0f);
        float y2 = clampf(s.y2 * invH, 0.0f, 1.0f);
        float dx = x2 - x1;
        float dy = y2 - y1;
        float normLen = std::hypot(dx, dy);
        if (normLen < 1e-4f) continue;

        // Unit normal in normalized [0, 1] space oriented consistently with image gradient
        float nnx = -dy / normLen;
        float nny = dx / normLen;
        if (nnx * (s.nx * w) + nny * (s.ny * h) < 0.0f) {
            nnx = -nnx;
            nny = -nny;
        }
        float normStrength = clampf(s.strength / std::max(30.0f, maxStrength), 0.1f, 1.0f);

        result.push_back(x1);
        result.push_back(y1);
        result.push_back(x2);
        result.push_back(y2);
        result.push_back(nnx);
        result.push_back(nny);
        result.push_back(normStrength);
    }

    return result;
}

std::vector<float> extractGradientField(
    const BitmapGuard& bmp,
    int fieldMaxDim,
    int& outW,
    int& outH
) {
    outW = 0;
    outH = 0;
    if (!bmp.isValidRgba()) return {};

    std::vector<float> lumaRaw, luma;
    downscaleToLuma(bmp, std::max(64, fieldMaxDim), outW, outH, lumaRaw);
    smooth3x3(lumaRaw, luma, outW, outH);

    std::vector<float> gx, gy, mag;
    computeScharr(luma, outW, outH, gx, gy, mag);

    // Smooth gradient slightly so fallback snapping has a clean basin of attraction
    std::vector<float> gxS, gyS;
    smooth3x3(gx, gxS, outW, outH);
    smooth3x3(gy, gyS, outW, outH);

    float normScale = 1.0f / 64.0f;
    std::vector<float> field(static_cast<size_t>(outW) * outH * 2);
    for (size_t i = 0; i < gxS.size(); ++i) {
        field[i * 2] = clampf(gxS[i] * normScale, -1.0f, 1.0f);
        field[i * 2 + 1] = clampf(gyS[i] * normScale, -1.0f, 1.0f);
    }
    return field;
}

std::array<float, 8> refineEdgeSnap(
    const BitmapGuard& bmp,
    const std::array<float, 8>& quadNorm,
    float searchBandRatio,
    int samplesPerEdge
) {
    if (!bmp.isValidRgba() || !isQuadConvex(quadNorm)) return quadNorm;

    const int W = bmp.width();
    const int H = bmp.height();
    const int minDim = std::min(W, H);
    const int radius = clampi(static_cast<int>(std::round(searchBandRatio * minDim)), 8, 64);
    const int M = clampi(samplesPerEdge, 16, 96);

    // Quad centroid in pixels
    float cx = 0.0f, cy = 0.0f;
    float px[4], py[4];
    for (int i = 0; i < 4; ++i) {
        px[i] = quadNorm[i * 2] * W;
        py[i] = quadNorm[i * 2 + 1] * H;
        cx += px[i] * 0.25f;
        cy += py[i] * 0.25f;
    }

    // Homogeneous line ax + by + c = 0 for each of the 4 edges (in pixel coordinates)
    struct HLine {
        double a, b, c;
    };
    HLine lines[4];

    const int profLen = 2 * radius + 5; // indices 0..2*radius+4 represent d = -radius-2 .. +radius+2
    std::vector<float> profL(profLen), profR(profLen), profG(profLen), profB(profLen);
    std::vector<float> gradSigned(2 * radius + 1), gradColor(2 * radius + 1);
    std::vector<uint8_t> suppressed(2 * radius + 1);

    for (int e = 0; e < 4; ++e) {
        int eNext = (e + 1) % 4;
        float x0 = px[e], y0 = py[e];
        float x1 = px[eNext], y1 = py[eNext];
        float dx = x1 - x0;
        float dy = y1 - y0;
        float edgeLen = std::hypot(dx, dy);

        // Default original homogeneous line
        lines[e] = {static_cast<double>(y0 - y1), static_cast<double>(x1 - x0),
                    static_cast<double>(x0 * y1 - x1 * y0)};
        if (edgeLen < 24.0f) continue;

        // Outward unit normal pointing away from centroid
        float nx = -dy / edgeLen;
        float ny = dx / edgeLen;
        float midX = 0.5f * (x0 + x1);
        float midY = 0.5f * (y0 + y1);
        if ((midX - cx) * nx + (midY - cy) * ny < 0.0f) {
            nx = -nx;
            ny = -ny;
        }

        struct OffsetSample {
            float u; // [0.1, 0.9]
            float d; // offset in pixels along outward normal
            float w; // confidence weight
        };
        std::vector<OffsetSample> samples;
        samples.reserve(M);

        for (int s = 0; s < M; ++s) {
            float u = 0.10f + 0.80f * (static_cast<float>(s) / std::max(1, M - 1));
            float sx = x0 + u * dx;
            float sy = y0 + u * dy;

            for (int k = 0; k < profLen; ++k) {
                float d = static_cast<float>(k - (radius + 2));
                float r, g, b;
                sampleRgbaBilinear(bmp, sx + d * nx, sy + d * ny, r, g, b);
                profR[k] = r;
                profG[k] = g;
                profB[k] = b;
                profL[k] = 0.299f * r + 0.587f * g + 0.114f * b;
            }

            // 1D Sobel/central derivative along normal strip
            const int gLen = 2 * radius + 1;
            for (int idx = 0; idx < gLen; ++idx) {
                int p = idx + 2; // center in prof
                float dL = (profL[p + 1] - profL[p - 1]) * 0.5f +
                           0.25f * (profL[p + 2] - profL[p - 2]);
                float dR = (profR[p + 1] - profR[p - 1]) * 0.5f;
                float dG = (profG[p + 1] - profG[p - 1]) * 0.5f;
                float dB = (profB[p + 1] - profB[p - 1]) * 0.5f;
                gradSigned[idx] = dL;
                gradColor[idx] = std::sqrt(dR * dR + dG * dG + dB * dB);
                suppressed[idx] = 0;
            }

            // Opposite-polarity peak-pair filter:
            // Reject thin printed form/table lines (strong +peak paired closely with strong -peak
            // where outer background luminance matches on both sides of the line).
            const int maxThinLinePx = std::min(10, std::max(5, radius / 3));
            for (int i = 1; i < gLen - 1; ++i) {
                float gi = gradSigned[i];
                float absGi = std::fabs(gi);
                if (absGi < 10.0f) continue;
                bool isLocalPeak = (absGi >= std::fabs(gradSigned[i - 1])) &&
                                   (absGi >= std::fabs(gradSigned[i + 1]));
                if (!isLocalPeak) continue;

                for (int j = i + 1; j <= std::min(gLen - 2, i + maxThinLinePx); ++j) {
                    float gj = gradSigned[j];
                    if (gi * gj >= 0.0f) continue; // must be opposite polarity
                    float absGj = std::fabs(gj);
                    float ratio = std::min(absGi, absGj) / std::max(absGi, absGj);
                    if (ratio < 0.52f) continue;

                    // Check outer luminance on both sides of the dipole matches (paper -> ink -> paper)
                    int pLeft = std::max(0, i + 2 - 2);
                    int pRight = std::min(profLen - 1, j + 2 + 2);
                    if (std::fabs(profL[pLeft] - profL[pRight]) < 20.0f) {
                        for (int k = i; k <= j; ++k) {
                            suppressed[k] = 1;
                        }
                        break;
                    }
                }
            }

            // Pick strongest surviving step edge
            int bestIdx = -1;
            float bestScore = 10.0f;
            for (int idx = 1; idx < gLen - 1; ++idx) {
                if (suppressed[idx]) continue;
                float magC = std::max(std::fabs(gradSigned[idx]), gradColor[idx]);
                if (magC < 10.0f) continue;
                float dNorm = std::fabs(static_cast<float>(idx - radius)) / static_cast<float>(radius);
                float score = magC * (1.0f - 0.25f * dNorm);
                if (score > bestScore) {
                    bestScore = score;
                    bestIdx = idx;
                }
            }

            if (bestIdx >= 0) {
                // Parabolic sub-pixel refinement
                float yL = gradColor[bestIdx - 1];
                float yC = gradColor[bestIdx];
                float yR = gradColor[bestIdx + 1];
                float denom = (yL - 2.0f * yC + yR);
                float sub = (std::fabs(denom) > 1e-4f) ? clampf(0.5f * (yL - yR) / denom, -0.5f, 0.5f) : 0.0f;
                float dBest = static_cast<float>(bestIdx - radius) + sub;
                samples.push_back({u, dBest, bestScore});
            }
        }

        if (static_cast<int>(samples.size()) < std::max(8, M / 3)) continue;

        // 1D RANSAC on d(u) = intercept + slope * (u - 0.5)
        const float inlierTol = std::max(2.0f, 0.08f * radius);
        float bestIntercept = 0.0f, bestSlope = 0.0f;
        int bestInliers = 0;
        const int S = static_cast<int>(samples.size());
        for (int i = 0; i < S; ++i) {
            for (int j = i + 1; j < S; ++j) {
                float du = samples[j].u - samples[i].u;
                if (std::fabs(du) < 0.15f) continue;
                float slope = (samples[j].d - samples[i].d) / du;
                // Bound angular tilt of refined edge (<= ~8 deg)
                if (std::fabs(slope) > edgeLen * 0.14f) continue;
                float intercept = samples[i].d - slope * (samples[i].u - 0.5f);
                int inliers = 0;
                for (int k = 0; k < S; ++k) {
                    float pred = intercept + slope * (samples[k].u - 0.5f);
                    if (std::fabs(samples[k].d - pred) <= inlierTol) {
                        ++inliers;
                    }
                }
                if (inliers > bestInliers) {
                    bestInliers = inliers;
                    bestIntercept = intercept;
                    bestSlope = slope;
                }
            }
        }

        if (bestInliers < std::max(6, static_cast<int>(0.45f * S))) continue;

        // Weighted least squares refit on RANSAC inliers
        double sw = 0.0, su = 0.0, sd = 0.0, suu = 0.0, sud = 0.0;
        for (int k = 0; k < S; ++k) {
            float uu = samples[k].u - 0.5f;
            float pred = bestIntercept + bestSlope * uu;
            if (std::fabs(samples[k].d - pred) <= inlierTol) {
                double wgt = samples[k].w;
                sw += wgt;
                su += wgt * uu;
                sd += wgt * samples[k].d;
                suu += wgt * uu * uu;
                sud += wgt * uu * samples[k].d;
            }
        }
        double det = sw * suu - su * su;
        if (std::fabs(det) > 1e-6) {
            bestIntercept = static_cast<float>((sd * suu - su * sud) / det);
            bestSlope = static_cast<float>((sw * sud - su * sd) / det);
        }

        float d0 = bestIntercept + bestSlope * (-0.5f);
        float d1 = bestIntercept + bestSlope * (+0.5f);
        float rx0 = x0 + d0 * nx;
        float ry0 = y0 + d0 * ny;
        float rx1 = x1 + d1 * nx;
        float ry1 = y1 + d1 * ny;
        lines[e] = {
            static_cast<double>(ry0 - ry1),
            static_cast<double>(rx1 - rx0),
            static_cast<double>(rx0 * ry1 - rx1 * ry0)
        };
    }

    // Intersect adjacent refined lines to get 4 refined corners
    std::array<float, 8> refined = quadNorm;
    const float maxMoveNorm = searchBandRatio * 2.2f;
    for (int i = 0; i < 4; ++i) {
        const HLine& lPrev = lines[(i + 3) % 4];
        const HLine& lCur = lines[i];
        double denom = lPrev.a * lCur.b - lCur.a * lPrev.b;
        if (std::fabs(denom) < 1e-6) return quadNorm;
        double ix = (lPrev.b * lCur.c - lCur.b * lPrev.c) / denom;
        double iy = (lCur.a * lPrev.c - lPrev.a * lCur.c) / denom;
        float nxNorm = clampf(static_cast<float>(ix / W), 0.0f, 1.0f);
        float nyNorm = clampf(static_cast<float>(iy / H), 0.0f, 1.0f);
        float move = std::hypot(nxNorm - quadNorm[i * 2], nyNorm - quadNorm[i * 2 + 1]);
        if (move > maxMoveNorm) return quadNorm;
        refined[i * 2] = nxNorm;
        refined[i * 2 + 1] = nyNorm;
    }

    return isQuadConvex(refined) ? refined : quadNorm;
}

} // namespace yaps
