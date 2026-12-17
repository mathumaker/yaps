/*
 * YAPS Native CV Core — Finger Detection, Local ROI Inpainting & 9 Document Filters (Apache-2.0)
 */
#include "inpaint_filter_engine.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <mutex>
#include <numeric>
#include <thread>
#include <vector>

namespace yaps {

namespace {

inline float smoothstep(float edge0, float edge1, float x) {
    float t = clampf((x - edge0) / std::max(1e-5f, edge1 - edge0), 0.0f, 1.0f);
    return t * t * (3.0f - 2.0f * t);
}

// Fast deterministic hash noise in [-1, 1] for matched paper micro-grain
inline float hashNoise(int x, int y, uint32_t seed) {
    uint32_t h = static_cast<uint32_t>(x) * 374761393u +
                 static_cast<uint32_t>(y) * 668265263u + seed * 1442695041u;
    h = (h ^ (h >> 13u)) * 1274126177u;
    h ^= (h >> 16u);
    return (static_cast<float>(h & 0xFFFFu) / 32767.5f) - 1.0f;
}

// Downsample RGBA to 1/scale float RGB planes (area box average)
void downsampleRgbPlanes(
    const BitmapGuard& bmp,
    int targetW,
    int targetH,
    std::vector<float>& outR,
    std::vector<float>& outG,
    std::vector<float>& outB
) {
    const int srcW = bmp.width();
    const int srcH = bmp.height();
    const size_t n = static_cast<size_t>(targetW) * targetH;
    outR.resize(n);
    outG.resize(n);
    outB.resize(n);

    const float sx = static_cast<float>(srcW) / targetW;
    const float sy = static_cast<float>(srcH) / targetH;
    for (int y = 0; y < targetH; ++y) {
        int y0 = clampi(static_cast<int>(y * sy), 0, srcH - 1);
        int y1 = clampi(static_cast<int>((y + 1) * sy), y0 + 1, srcH);
        int yStep = std::max(1, (y1 - y0) / 2);
        for (int x = 0; x < targetW; ++x) {
            int x0 = clampi(static_cast<int>(x * sx), 0, srcW - 1);
            int x1 = clampi(static_cast<int>((x + 1) * sx), x0 + 1, srcW);
            int xStep = std::max(1, (x1 - x0) / 2);
            float sr = 0.0f, sg = 0.0f, sb = 0.0f;
            int cnt = 0;
            for (int yy = y0; yy < y1; yy += yStep) {
                const uint8_t* row = bmp.rowPtr(yy);
                for (int xx = x0; xx < x1; xx += xStep) {
                    const uint8_t* p = row + xx * 4;
                    sr += p[0];
                    sg += p[1];
                    sb += p[2];
                    ++cnt;
                }
            }
            float inv = (cnt > 0) ? (1.0f / cnt) : 1.0f;
            size_t idx = static_cast<size_t>(y) * targetW + x;
            outR[idx] = sr * inv;
            outG[idx] = sg * inv;
            outB[idx] = sb * inv;
        }
    }
}

// Inner-aligned alpha-aware RGBA downsampler for padded context bitmaps:
//   - Anchors the grid at (innerX, innerY) with exact inner scale (innerW / w, innerH / h)
//     so pixels inside [padL..padL+w, padT..padT+h] are 100% bit-identical to legacy
//     downsampleRgbPlanes() on the inner crop (zero subpixel shift or 3x3 text blur).
//   - Outside pixels use the exact same anchored scale and accumulate only observed camera
//     pixels with alpha >= 200 (ignoring BORDER_CONSTANT(0, 0, 0, 0) out-of-frame padding).
void downsamplePaddedRgbaInnerAligned(
    const BitmapGuard& bmp,
    int innerX,
    int innerY,
    int innerW,
    int innerH,
    int padL,
    int padT,
    int w,
    int h,
    int pw,
    int ph,
    std::vector<float>& outR,
    std::vector<float>& outG,
    std::vector<float>& outB,
    std::vector<uint8_t>& outValid
) {
    const int srcW = bmp.width();
    const int srcH = bmp.height();
    const size_t pn = static_cast<size_t>(pw) * ph;
    outR.assign(pn, 0.0f);
    outG.assign(pn, 0.0f);
    outB.assign(pn, 0.0f);
    outValid.assign(pn, 0);

    const float sx = static_cast<float>(innerW) / w;
    const float sy = static_cast<float>(innerH) / h;

    for (int py = 0; py < ph; ++py) {
        const int ry = py - padT;
        const bool yIn = (ry >= 0 && ry < h);
        int y0, y1, yStep;
        if (yIn) {
            y0 = innerY + clampi(static_cast<int>(ry * sy), 0, innerH - 1);
            y1 = innerY + clampi(static_cast<int>((ry + 1) * sy), (y0 - innerY) + 1, innerH);
            yStep = std::max(1, (y1 - y0) / 2);
        } else {
            y0 = static_cast<int>(std::floor(innerY + ry * sy));
            y1 = static_cast<int>(std::ceil(innerY + (ry + 1) * sy));
            if (y1 <= 0 || y0 >= srcH) continue;
            y0 = clampi(y0, 0, srcH - 1);
            y1 = clampi(y1, y0 + 1, srcH);
            yStep = 1;
        }
        for (int px = 0; px < pw; ++px) {
            const int rx = px - padL;
            const bool xIn = (rx >= 0 && rx < w);
            int x0, x1, xStep;
            if (xIn) {
                x0 = innerX + clampi(static_cast<int>(rx * sx), 0, innerW - 1);
                x1 = innerX + clampi(static_cast<int>((rx + 1) * sx), (x0 - innerX) + 1, innerW);
                xStep = std::max(1, (x1 - x0) / 2);
            } else {
                x0 = static_cast<int>(std::floor(innerX + rx * sx));
                x1 = static_cast<int>(std::ceil(innerX + (rx + 1) * sx));
                if (x1 <= 0 || x0 >= srcW) continue;
                x0 = clampi(x0, 0, srcW - 1);
                x1 = clampi(x1, x0 + 1, srcW);
                xStep = 1;
            }

            size_t idx = static_cast<size_t>(py) * pw + px;
            if (xIn && yIn) {
                float sr = 0.0f, sg = 0.0f, sb = 0.0f;
                int cnt = 0;
                for (int yy = y0; yy < y1; yy += yStep) {
                    const uint8_t* row = bmp.rowPtr(yy);
                    for (int xx = x0; xx < x1; xx += xStep) {
                        const uint8_t* p = row + xx * 4;
                        sr += p[0];
                        sg += p[1];
                        sb += p[2];
                        ++cnt;
                    }
                }
                float inv = (cnt > 0) ? (1.0f / cnt) : 1.0f;
                outR[idx] = sr * inv;
                outG[idx] = sg * inv;
                outB[idx] = sb * inv;
                outValid[idx] = 1;
            } else {
                float sr = 0.0f, sg = 0.0f, sb = 0.0f;
                int cnt = 0, vcnt = 0;
                for (int yy = y0; yy < y1; yy += yStep) {
                    const uint8_t* row = bmp.rowPtr(yy);
                    for (int xx = x0; xx < x1; xx += xStep) {
                        const uint8_t* p = row + xx * 4;
                        if (p[3] >= 200) {
                            sr += p[0];
                            sg += p[1];
                            sb += p[2];
                            ++vcnt;
                        }
                        ++cnt;
                    }
                }
                if (vcnt * 2 >= cnt && vcnt > 0) {
                    float inv = 1.0f / static_cast<float>(vcnt);
                    outR[idx] = sr * inv;
                    outG[idx] = sg * inv;
                    outB[idx] = sb * inv;
                    outValid[idx] = 1;
                }
            }
        }
    }
}

float percentileOf(std::vector<float> v, float q) {
    if (v.empty()) return 0.0f;
    size_t idx = static_cast<size_t>(clampf(q, 0.0f, 1.0f) * static_cast<float>(v.size() - 1));
    std::nth_element(v.begin(), v.begin() + static_cast<std::ptrdiff_t>(idx), v.end());
    return v[idx];
}

// Compute 1/4-res PhotoMask (0.0 = document/paper/text, 1.0 = embedded photo/diagram/vivid graphic)
void computePhotoMaskQuarter(
    const std::vector<float>& qR,
    const std::vector<float>& qG,
    const std::vector<float>& qB,
    int qw,
    int qh,
    std::vector<float>& photoMask
) {
    const size_t n = static_cast<size_t>(qw) * qh;
    std::vector<float> chroma(n), midTone(n);
    for (size_t i = 0; i < n; ++i) {
        float L, a, b;
        rgbToLab(clampu8(qR[i]), clampu8(qG[i]), clampu8(qB[i]), L, a, b);
        float c = std::hypot(a, b);
        chroma[i] = smoothstep(14.0f, 34.0f, c);
        // Continuous mid-tone non-white regions (typical in grayscale or muted photos)
        midTone[i] = (L > 18.0f && L < 78.0f) ? 1.0f : 0.0f;
    }

    // Large area density check: isolated thin colored highlighter lines have low spatial fill density,
    // whereas real embedded photos/ID cards have sustained dense chroma & mid-tone area.
    int rad = clampi(std::min(qw, qh) / 28, 4, 14);
    std::vector<float> cDens, mDens;
    boxBlur2D(chroma, cDens, qw, qh, rad);
    boxBlur2D(midTone, mDens, qw, qh, rad);

    std::vector<float> rawMask(n);
    for (size_t i = 0; i < n; ++i) {
        float cScore = smoothstep(0.32f, 0.68f, cDens[i]);
        float mScore = smoothstep(0.55f, 0.82f, mDens[i]) * smoothstep(0.08f, 0.25f, cDens[i] + 0.12f * mDens[i]);
        rawMask[i] = std::max(cScore, mScore * 0.85f);
    }
    boxBlur2D(rawMask, photoMask, qw, qh, std::max(2, rad / 2));
}

// Binary morphological open/close on uint8_t 0/1 mask
void binaryMorphDilate(const std::vector<uint8_t>& src, std::vector<uint8_t>& dst, int w, int h, int r) {
    std::vector<float> fSrc(src.size()), fDst;
    for (size_t i = 0; i < src.size(); ++i) fSrc[i] = src[i] ? 1.0f : 0.0f;
    morphDilate2D(fSrc, fDst, w, h, r);
    dst.resize(src.size());
    for (size_t i = 0; i < src.size(); ++i) dst[i] = (fDst[i] > 0.5f) ? 1 : 0;
}

void binaryMorphErode(const std::vector<uint8_t>& src, std::vector<uint8_t>& dst, int w, int h, int r) {
    std::vector<float> fSrc(src.size()), fDst;
    for (size_t i = 0; i < src.size(); ++i) fSrc[i] = src[i] ? 1.0f : 0.0f;
    morphErode2D(fSrc, fDst, w, h, r);
    dst.resize(src.size());
    for (size_t i = 0; i < src.size(); ++i) dst[i] = (fDst[i] > 0.5f) ? 1 : 0;
}

// Weighted 2D quadratic polynomial fit: f(x, y) = c0 + c1*x + c2*y + c3*x^2 + c4*x*y + c5*y^2
// Coordinates normalized to [-1, 1] for numerical conditioning.
struct QuadSurface {
    double c[3][6] = {};
    bool valid = false;
    float meanR = 240.0f, meanG = 240.0f, meanB = 240.0f;

    void eval(float nx, float ny, float& r, float& g, float& b) const {
        if (!valid) {
            r = meanR; g = meanG; b = meanB;
            return;
        }
        double basis[6] = {1.0, nx, ny, nx * nx, nx * ny, ny * ny};
        double vals[3] = {0.0, 0.0, 0.0};
        for (int ch = 0; ch < 3; ++ch) {
            for (int k = 0; k < 6; ++k) vals[ch] += c[ch][k] * basis[k];
        }
        r = clampf(static_cast<float>(vals[0]), std::max(0.0f, meanR - 36.0f), std::min(255.0f, meanR + 36.0f));
        g = clampf(static_cast<float>(vals[1]), std::max(0.0f, meanG - 36.0f), std::min(255.0f, meanG + 36.0f));
        b = clampf(static_cast<float>(vals[2]), std::max(0.0f, meanB - 36.0f), std::min(255.0f, meanB + 36.0f));
    }
};

QuadSurface fitQuadraticPaperSurface(
    const std::vector<uint8_t>& roiRgb, // 3*rw*rh
    const std::vector<uint8_t>& mask,   // 1 = masked
    const std::vector<uint8_t>& nonInk, // 1 = clean known paper pixel
    int rw,
    int rh,
    float& outGrainSigmaR,
    float& outGrainSigmaG,
    float& outGrainSigmaB
) {
    QuadSurface surf{};
    // Distance from mask to prioritize clean paper perimeter ring (1..36 px outside mask)
    std::vector<uint8_t> invMask(mask.size());
    for (size_t i = 0; i < mask.size(); ++i) invMask[i] = mask[i] ? 0 : 1;
    std::vector<float> sqDistOut;
    computeSquaredEdtInside(invMask, rw, rh, sqDistOut);

    std::vector<double> AtWA(36, 0.0);
    std::vector<double> AtWb[3] = {
        std::vector<double>(6, 0.0),
        std::vector<double>(6, 0.0),
        std::vector<double>(6, 0.0)
    };

    double sumW = 0.0, sumR = 0.0, sumG = 0.0, sumB = 0.0;
    int cleanSamples = 0;
    const float invHalfW = 2.0f / std::max(1, rw);
    const float invHalfH = 2.0f / std::max(1, rh);

    auto accumulate = [&](bool strictNonInk) {
        std::fill(AtWA.begin(), AtWA.end(), 0.0);
        for (int ch = 0; ch < 3; ++ch) std::fill(AtWb[ch].begin(), AtWb[ch].end(), 0.0);
        sumW = sumR = sumG = sumB = 0.0;
        cleanSamples = 0;

        for (int y = 0; y < rh; ++y) {
            float ny = y * invHalfH - 1.0f;
            for (int x = 0; x < rw; ++x) {
                size_t idx = static_cast<size_t>(y) * rw + x;
                if (mask[idx]) continue;
                if (strictNonInk && !nonInk[idx]) continue;
                float d = std::sqrt(sqDistOut[idx]);
                if (d > 48.0f) continue;
                double w = 1.0 / (1.0 + 0.12 * d);
                float nx = x * invHalfW - 1.0f;
                double basis[6] = {1.0, nx, ny, nx * nx, nx * ny, ny * ny};
                for (int r = 0; r < 6; ++r) {
                    for (int c = 0; c < 6; ++c) {
                        AtWA[r * 6 + c] += w * basis[r] * basis[c];
                    }
                }
                const uint8_t* p = roiRgb.data() + idx * 3;
                for (int ch = 0; ch < 3; ++ch) {
                    for (int r = 0; r < 6; ++r) {
                        AtWb[ch][r] += w * basis[r] * p[ch];
                    }
                }
                sumW += w;
                sumR += w * p[0];
                sumG += w * p[1];
                sumB += w * p[2];
                ++cleanSamples;
            }
        }
    };

    accumulate(true);
    if (cleanSamples < 32) {
        accumulate(false);
    }

    if (sumW > 1e-6) {
        surf.meanR = static_cast<float>(sumR / sumW);
        surf.meanG = static_cast<float>(sumG / sumW);
        surf.meanB = static_cast<float>(sumB / sumW);
    }

    if (cleanSamples >= 16) {
        // Small Tikhonov regularization on higher-order terms for conditioning
        for (int k = 1; k < 6; ++k) AtWA[k * 6 + k] += 1e-2 * sumW / std::max(1, cleanSamples);
        AtWA[0] += 1e-6;
        bool ok = true;
        for (int ch = 0; ch < 3; ++ch) {
            std::vector<double> A = AtWA;
            std::vector<double> b = AtWb[ch];
            std::vector<double> sol;
            if (!solveLinearSystem(6, A, b, sol)) {
                ok = false;
                break;
            }
            for (int k = 0; k < 6; ++k) surf.c[ch][k] = sol[k];
        }
        surf.valid = ok;
    }

    // Measure local paper micro-grain std on clean known paper pixels
    double varR = 0.0, varG = 0.0, varB = 0.0;
    int gCnt = 0;
    for (int y = 1; y < rh - 1; ++y) {
        float ny = y * invHalfH - 1.0f;
        for (int x = 1; x < rw - 1; ++x) {
            size_t idx = static_cast<size_t>(y) * rw + x;
            if (mask[idx] || !nonInk[idx]) continue;
            float nx = x * invHalfW - 1.0f;
            float sr, sg, sb;
            surf.eval(nx, ny, sr, sg, sb);
            const uint8_t* p = roiRgb.data() + idx * 3;
            double dr = p[0] - sr;
            double dg = p[1] - sg;
            double db = p[2] - sb;
            if (std::fabs(dr) < 20.0 && std::fabs(dg) < 20.0 && std::fabs(db) < 20.0) {
                varR += dr * dr;
                varG += dg * dg;
                varB += db * db;
                ++gCnt;
            }
        }
    }
    if (gCnt > 16) {
        outGrainSigmaR = clampf(static_cast<float>(std::sqrt(varR / gCnt)), 0.8f, 6.5f);
        outGrainSigmaG = clampf(static_cast<float>(std::sqrt(varG / gCnt)), 0.8f, 6.5f);
        outGrainSigmaB = clampf(static_cast<float>(std::sqrt(varB / gCnt)), 0.8f, 6.5f);
    } else {
        outGrainSigmaR = outGrainSigmaG = outGrainSigmaB = 1.8f;
    }
    return surf;
}

// Text-excluded Criminisi-inspired priority exemplar synthesis in CIELAB on an ROI
void runExemplarInpaintLab(
    std::vector<float>& imgR,
    std::vector<float>& imgG,
    std::vector<float>& imgB,
    const std::vector<uint8_t>& origMask,
    const std::vector<uint8_t>& textGlyphMask, // 1 = text blob to exclude from source patches
    int w,
    int h,
    int patchRad
) {
    const size_t n = static_cast<size_t>(w) * h;
    std::vector<float> labL(n), labA(n), labB(n);
    for (size_t i = 0; i < n; ++i) {
        rgbToLab(clampu8(imgR[i]), clampu8(imgG[i]), clampu8(imgB[i]), labL[i], labA[i], labB[i]);
    }

    std::vector<uint8_t> filled(n);
    std::vector<float> conf(n);
    int remaining = 0;
    for (size_t i = 0; i < n; ++i) {
        filled[i] = origMask[i] ? 0 : 1;
        conf[i] = origMask[i] ? 0.0f : 1.0f;
        if (origMask[i]) ++remaining;
    }
    if (remaining == 0) return;

    // Precompute valid source patch centers (completely outside origMask AND outside textGlyphMask)
    std::vector<int> validSrcX, validSrcY;
    const int pStride = (w * h > 360 * 360) ? 3 : 2;
    for (int y = patchRad + 1; y < h - patchRad - 1; y += pStride) {
        for (int x = patchRad + 1; x < w - patchRad - 1; x += pStride) {
            bool ok = true;
            for (int dy = -patchRad; dy <= patchRad && ok; dy += 2) {
                for (int dx = -patchRad; dx <= patchRad; dx += 2) {
                    size_t idx = static_cast<size_t>(y + dy) * w + (x + dx);
                    if (origMask[idx] || textGlyphMask[idx]) {
                        ok = false;
                        break;
                    }
                }
            }
            if (ok) {
                validSrcX.push_back(x);
                validSrcY.push_back(y);
            }
        }
    }
    // Relax text exclusion if almost no source patches available
    if (validSrcX.size() < 16) {
        validSrcX.clear();
        validSrcY.clear();
        for (int y = patchRad + 1; y < h - patchRad - 1; y += pStride) {
            for (int x = patchRad + 1; x < w - patchRad - 1; x += pStride) {
                bool ok = true;
                for (int dy = -patchRad; dy <= patchRad && ok; dy += 2) {
                    for (int dx = -patchRad; dx <= patchRad; dx += 2) {
                        if (origMask[static_cast<size_t>(y + dy) * w + (x + dx)]) {
                            ok = false;
                            break;
                        }
                    }
                }
                if (ok) {
                    validSrcX.push_back(x);
                    validSrcY.push_back(y);
                }
            }
        }
    }
    if (validSrcX.empty()) return;

    // Cap source candidates to keep latency fast (<180ms)
    if (validSrcX.size() > 900) {
        size_t keepStep = validSrcX.size() / 600;
        std::vector<int> sx2, sy2;
        sx2.reserve(700); sy2.reserve(700);
        for (size_t i = 0; i < validSrcX.size(); i += keepStep) {
            sx2.push_back(validSrcX[i]);
            sy2.push_back(validSrcY[i]);
        }
        validSrcX.swap(sx2);
        validSrcY.swap(sy2);
    }

    // Boundary priorities are cached per pixel. A pixel's priority depends only on filled / conf /
    // labL within (patchRad + 1) of it, and one fill only changes pixels within patchRad of the
    // chosen target, so after each fill only the (2 * patchRad + 2)-neighbourhood is re-scored.
    // The raster-order strict-max selection below therefore picks exactly the same target pixel
    // (same priority bits, same tie-breaking) as re-scoring the whole ROI every iteration.
    std::vector<uint8_t> isBoundary(n, 0);
    std::vector<float> prioCache(n, 0.0f);
    std::vector<float> confCache(n, 0.0f);
    auto rescore = [&](int x, int y) {
        size_t idx = static_cast<size_t>(y) * w + x;
        if (filled[idx] || (!filled[idx - 1] && !filled[idx + 1] && !filled[idx - w] && !filled[idx + w])) {
            isBoundary[idx] = 0;
            return;
        }
        // Confidence term C(p)
        float cSum = 0.0f;
        int cCnt = 0;
        int y0 = std::max(0, y - patchRad), y1 = std::min(h - 1, y + patchRad);
        int x0 = std::max(0, x - patchRad), x1 = std::min(w - 1, x + patchRad);
        for (int py = y0; py <= y1; py += 2) {
            for (int px = x0; px <= x1; px += 2) {
                cSum += conf[py * w + px];
                ++cCnt;
            }
        }
        float cVal = (cCnt > 0) ? (cSum / cCnt) : 0.0f;

        // Boundary normal n_p (gradient of filled mask)
        float nmx = static_cast<float>(filled[idx + 1] - filled[idx - 1]);
        float nmy = static_cast<float>(filled[idx + w] - filled[idx - w]);
        float nNorm = std::hypot(nmx, nmy);
        if (nNorm > 1e-4f) { nmx /= nNorm; nmy /= nNorm; }

        // Isophote term D(p) = max gradient perp dotted with normal (pulls ruled lines cleanly across!)
        float maxIso = 0.0f;
        for (int py = std::max(1, y0); py <= std::min(h - 2, y1); py += 2) {
            for (int px = std::max(1, x0); px <= std::min(w - 2, x1); px += 2) {
                size_t pIdx = static_cast<size_t>(py) * w + px;
                if (!filled[pIdx] || !filled[pIdx - 1] || !filled[pIdx + 1] ||
                    !filled[pIdx - w] || !filled[pIdx + w]) continue;
                float gx = 0.5f * (labL[pIdx + 1] - labL[pIdx - 1]);
                float gy = 0.5f * (labL[pIdx + w] - labL[pIdx - w]);
                // Isophote direction is (-gy, gx)
                float iso = std::fabs((-gy) * nmx + gx * nmy);
                maxIso = std::max(maxIso, iso);
            }
        }
        float dVal = 0.1f + maxIso / 25.0f;
        float prio = (cVal + 0.01f) * dVal;
        isBoundary[idx] = 1;
        prioCache[idx] = prio;
        confCache[idx] = cVal;
    };
    auto rescoreBox = [&](int cx, int cy, int rad) {
        const int ys = std::max(1, cy - rad), ye = std::min(h - 2, cy + rad);
        const int xs = std::max(1, cx - rad), xe = std::min(w - 2, cx + rad);
        for (int y = ys; y <= ye; ++y) {
            for (int x = xs; x <= xe; ++x) rescore(x, y);
        }
    };
    for (int y = 1; y < h - 1; ++y) {
        for (int x = 1; x < w - 1; ++x) rescore(x, y);
    }
    const int rescoreRad = 2 * patchRad + 2;

    const int maxIters = (remaining / std::max(1, patchRad)) + 256;
    for (int iter = 0; iter < maxIters && remaining > 0; ++iter) {
        // Find highest-priority boundary pixel p (unfilled with >=1 filled 4-neighbor)
        int bestPx = -1, bestPy = -1;
        float bestPriority = -1.0f;
        float bestConfVal = 0.0f;

        for (int y = 1; y < h - 1; ++y) {
            const size_t rowOff = static_cast<size_t>(y) * w;
            for (int x = 1; x < w - 1; ++x) {
                const size_t idx = rowOff + x;
                if (!isBoundary[idx]) continue;
                float prio = prioCache[idx];
                if (prio > bestPriority) {
                    bestPriority = prio;
                    bestPx = x;
                    bestPy = y;
                    bestConfVal = confCache[idx];
                }
            }
        }

        if (bestPx < 0) break;

        // Search best matching source patch in CIELAB over already-filled pixels in target patch
        int bestSx = validSrcX[0], bestSy = validSrcY[0];
        float bestSsd = 1e30f;

        // Pre-collect known offsets within target patch (step 1 for small patches, step 2 for large)
        struct PatchOff { int dx, dy; float l, a, b; };
        std::vector<PatchOff> knownOffs;
        knownOffs.reserve(81);
        for (int dy = -patchRad; dy <= patchRad; ++dy) {
            int ty = bestPy + dy;
            if (ty < 0 || ty >= h) continue;
            for (int dx = -patchRad; dx <= patchRad; ++dx) {
                int tx = bestPx + dx;
                if (tx < 0 || tx >= w) continue;
                size_t tIdx = static_cast<size_t>(ty) * w + tx;
                if (filled[tIdx]) {
                    knownOffs.push_back({dx, dy, labL[tIdx], labA[tIdx], labB[tIdx]});
                }
            }
        }

        for (size_t s = 0; s < validSrcX.size(); ++s) {
            int sx = validSrcX[s];
            int sy = validSrcY[s];
            // Slight spatial locality bias prefers nearby paper texture & matching ruled line pitch
            float spatialDist = std::hypot(static_cast<float>(sx - bestPx), static_cast<float>(sy - bestPy));
            float ssd = spatialDist * 0.15f;
            for (const auto& ko : knownOffs) {
                size_t sIdx = static_cast<size_t>(sy + ko.dy) * w + (sx + ko.dx);
                float dL = labL[sIdx] - ko.l;
                float da = labA[sIdx] - ko.a;
                float db = labB[sIdx] - ko.b;
                ssd += dL * dL + 0.6f * (da * da + db * db);
                if (ssd >= bestSsd) break;
            }
            if (ssd < bestSsd) {
                bestSsd = ssd;
                bestSx = sx;
                bestSy = sy;
            }
        }

        // Local 1px refinement around best match
        int refSx = bestSx, refSy = bestSy;
        for (int rdy = -2; rdy <= 2; ++rdy) {
            for (int rdx = -2; rdx <= 2; ++rdx) {
                int sx = bestSx + rdx;
                int sy = bestSy + rdy;
                if (sx <= patchRad || sx >= w - patchRad - 1 || sy <= patchRad || sy >= h - patchRad - 1) continue;
                bool cleanSrc = true;
                for (int dy = -patchRad; dy <= patchRad && cleanSrc; dy += 2) {
                    for (int dx = -patchRad; dx <= patchRad; dx += 2) {
                        if (origMask[static_cast<size_t>(sy + dy) * w + (sx + dx)]) {
                            cleanSrc = false; break;
                        }
                    }
                }
                if (!cleanSrc) continue;
                float ssd = 0.0f;
                for (const auto& ko : knownOffs) {
                    size_t sIdx = static_cast<size_t>(sy + ko.dy) * w + (sx + ko.dx);
                    float dL = labL[sIdx] - ko.l;
                    float da = labA[sIdx] - ko.a;
                    float db = labB[sIdx] - ko.b;
                    ssd += dL * dL + 0.6f * (da * da + db * db);
                    if (ssd >= bestSsd) break;
                }
                if (ssd < bestSsd) {
                    bestSsd = ssd;
                    refSx = sx;
                    refSy = sy;
                }
            }
        }

        // Copy unfilled pixels from refined source patch
        for (int dy = -patchRad; dy <= patchRad; ++dy) {
            int ty = bestPy + dy;
            int sy = refSy + dy;
            if (ty < 0 || ty >= h || sy < 0 || sy >= h) continue;
            for (int dx = -patchRad; dx <= patchRad; ++dx) {
                int tx = bestPx + dx;
                int sx = refSx + dx;
                if (tx < 0 || tx >= w || sx < 0 || sx >= w) continue;
                size_t tIdx = static_cast<size_t>(ty) * w + tx;
                if (!filled[tIdx]) {
                    size_t sIdx = static_cast<size_t>(sy) * w + sx;
                    imgR[tIdx] = imgR[sIdx];
                    imgG[tIdx] = imgG[sIdx];
                    imgB[tIdx] = imgB[sIdx];
                    labL[tIdx] = labL[sIdx];
                    labA[tIdx] = labA[sIdx];
                    labB[tIdx] = labB[sIdx];
                    filled[tIdx] = 1;
                    conf[tIdx] = std::max(0.05f, bestConfVal * 0.92f);
                    --remaining;
                }
            }
        }
        rescoreBox(bestPx, bestPy, rescoreRad);
    }
}

// Jung et al. (ACCV 2018) Local Water-Filling Shadow Surface Estimator on low-res luminance.
// Bridges narrow dark ink strokes & bold headings up to surrounding local paper luminance
// WITHOUT flooding broad shadows toward global bright peaks (so deep umbra shadows stay
// accurately modeled at their true local illumination and divide out to pure white!).
//
// Split into prepare / per-row Jacobi update / finish so the three colour channels and all rows of
// one iteration can run on every core. Each iteration reads only the previous iteration's buffer,
// so row order and thread count never change a single output value.
void waterFillPrepare(
    const std::vector<float>& gray,
    int w,
    int h,
    std::vector<float>& localEnv,
    std::vector<float>& hSurf
) {
    // Local morphological closing establishes the local paper upper envelope over text strokes
    const int closeRad = clampi(std::min(w, h) / 28, 3, 9);
    morphClose2D(gray, localEnv, w, h, closeRad);

    // Start from gentle closing over fine ink valleys so broad shadow edges remain crisp
    morphClose2D(gray, hSurf, w, h, clampi(std::min(w, h) / 48, 2, 4));
}

inline void waterFillUpdateRow(
    const float* water,
    float* nextW,
    const float* localEnv,
    const float* hSurf,
    int w,
    int h,
    int y
) {
    const float eta = 0.22f; // stable 4-neighbor diffusion rate (< 0.25)
    const float localPour = 0.14f;
    int ym = std::max(0, y - 1);
    int yp = std::min(h - 1, y + 1);
    for (int x = 0; x < w; ++x) {
        int xm = std::max(0, x - 1);
        int xp = std::min(w - 1, x + 1);
        size_t idx = static_cast<size_t>(y) * w + x;
        float wp = water[idx];
        // Pour strictly up toward the LOCAL paper envelope (never global peak!)
        float pouring = localPour * std::max(0.0f, localEnv[idx] - wp);
        // Edge-aware 4-neighbor smoothing preserves sharp umbra shadow steps without haloing
        float wL = water[y * w + xm];
        float wR = water[y * w + xp];
        float wU = water[ym * w + x];
        float wD = water[yp * w + x];
        auto weight = [&](float nb) -> float {
            float d = std::fabs(nb - wp);
            return 1.0f / (1.0f + (d * d) / 450.0f);
        };
        float gL = weight(wL), gR = weight(wR), gU = weight(wU), gD = weight(wD);
        float flow = eta * (gL * (wL - wp) + gR * (wR - wp) + gU * (wU - wp) + gD * (wD - wp));
        float cand = wp + pouring + flow;
        nextW[idx] = clampf(cand, hSurf[idx], localEnv[idx]);
    }
}

// Reusable generation barrier for a fixed team of threads.
class TeamBarrier {
public:
    explicit TeamBarrier(int parties) : parties_(parties) {}
    void arriveAndWait() {
        std::unique_lock<std::mutex> lock(mutex_);
        const long gen = generation_;
        if (++waiting_ == parties_) {
            waiting_ = 0;
            ++generation_;
            cv_.notify_all();
        } else {
            cv_.wait(lock, [&] { return generation_ != gen; });
        }
    }

private:
    std::mutex mutex_;
    std::condition_variable cv_;
    const int parties_;
    int waiting_ = 0;
    long generation_ = 0;
};

// Water-filling for the R, G, B planes at once (plus the optional PhotoMask on a spare core).
// Identical results to running the original single-channel estimator three times.
void computeWaterFillingIlluminationRgb(
    const std::vector<float>& dR,
    const std::vector<float>& dG,
    const std::vector<float>& dB,
    int w,
    int h,
    int iterations,
    std::vector<float>& outR,
    std::vector<float>& outG,
    std::vector<float>& outB,
    bool needPhotoMask,
    std::vector<float>& photoMask
) {
    const size_t n = static_cast<size_t>(w) * h;
    const std::vector<float>* planes[3] = {&dR, &dG, &dB};
    std::vector<float>* outs[3] = {&outR, &outG, &outB};
    std::vector<float> localEnv[3], hSurf[3];
    std::vector<float> buf[3][2];

    // Stage 1: per-channel envelopes (+ PhotoMask) concurrently.
    parallelForChunks(4, 1, 4, [&](int tBegin, int tEnd) {
        for (int t = tBegin; t < tEnd; ++t) {
            if (t < 3) {
                waterFillPrepare(*planes[t], w, h, localEnv[t], hSurf[t]);
                buf[t][0] = hSurf[t];
                buf[t][1].resize(n);
            } else if (needPhotoMask) {
                computePhotoMaskQuarter(dR, dG, dB, w, h, photoMask);
            }
        }
    });

    bool gpuIterated = false;
#if !defined(__ANDROID__)
    if (DesktopWaterFillHook hook = desktopWaterFillHook()) {
        const int fin = iterations & 1;
        DesktopWaterFillParams wp{
            w, h, iterations,
            {localEnv[0].data(), localEnv[1].data(), localEnv[2].data()},
            {hSurf[0].data(), hSurf[1].data(), hSurf[2].data()},
            {buf[0][0].data(), buf[1][0].data(), buf[2][0].data()},
            {buf[0][fin].data(), buf[1][fin].data(), buf[2][fin].data()},
        };
        gpuIterated = iterations > 0 && hook(wp);
    }
#endif
    if (!gpuIterated) {
    // Stage 2: Jacobi iterations; work items are (channel, 16-row band) pairs pulled dynamically,
    // with a barrier between iterations. Iteration i reads buf[c][i & 1] and writes buf[c][(i + 1) & 1].
    constexpr int kBand = 16;
    const int bandsPerChannel = (h + kBand - 1) / kBand;
    const int items = 3 * bandsPerChannel;
    const int team = plannedParallelWorkers(items, 1, kMaxPixelThreads);
    std::vector<std::atomic<int>> nextItem(static_cast<size_t>(std::max(1, iterations)));
    for (auto& c : nextItem) c.store(0, std::memory_order_relaxed);
    TeamBarrier barrier(team);
    auto member = [&]() {
        for (int iter = 0; iter < iterations; ++iter) {
            const int rd = iter & 1;
            const int wr = rd ^ 1;
            while (true) {
                const int item = nextItem[static_cast<size_t>(iter)].fetch_add(1, std::memory_order_relaxed);
                if (item >= items) break;
                const int c = item / bandsPerChannel;
                const int y0 = (item % bandsPerChannel) * kBand;
                const int y1 = std::min(h, y0 + kBand);
                const float* water = buf[c][rd].data();
                float* nextW = buf[c][wr].data();
                for (int y = y0; y < y1; ++y) {
                    waterFillUpdateRow(water, nextW, localEnv[c].data(), hSurf[c].data(), w, h, y);
                }
            }
            barrier.arriveAndWait();
        }
    };
    if (team <= 1) {
        member();
    } else {
        std::vector<std::thread> pool;
        pool.reserve(static_cast<size_t>(team - 1));
        for (int t = 1; t < team; ++t) pool.emplace_back(member);
        member();
        for (auto& th : pool) th.join();
    }
    } // !gpuIterated

    // Stage 3: light final box smooth so upsampling to full-res has zero grid quantization
    const int finalIdx = iterations & 1;
    parallelForChunks(3, 1, 3, [&](int tBegin, int tEnd) {
        for (int t = tBegin; t < tEnd; ++t) {
            boxBlur2D(buf[t][finalIdx], *outs[t], w, h, 2);
        }
    });
}

// Deshadow must flatten the LIGHTING, not the print. The Water-Filling surface follows the local
// paper envelope, so inside any printed area larger than the envelope radius (a colour box, a
// banner, a photo, a cover) it takes the print's own colour as "paper in shadow" and dividing by
// it bleaches the print white (or shifts its hue). This keeps the surface only where it really
// is paper and fills it across everything else from the surrounding paper:
//  - paper = reachable from the brightest paper-coloured areas through the text-free envelope by
//    gentle steps (a shadow fades over many pixels; a printed box or photo starts at a sharp
//    edge) while keeping the paper's chromaticity (shadows keep it, colour print does not);
//  - elsewhere the surface is rebuilt by push-pull interpolation of the paper values (a smooth
//    membrane), so a shadow crossing a box is still removed while the box keeps its colour.
// Paper pixels are untouched, so plain text pages render exactly as before.
void protectPrintedRegions(
    const std::vector<float>& dR,
    const std::vector<float>& dG,
    const std::vector<float>& dB,
    int w,
    int h,
    std::vector<float>& wfR,
    std::vector<float>& wfG,
    std::vector<float>& wfB
) {
    const size_t n = static_cast<size_t>(w) * h;
    if (n < 64) return;
    // Unsmoothed text-free envelope (same radius as the Water-Filling local envelope): sharp at
    // print edges, unlike the diffused surface.
    const int closeRad = clampi(std::min(w, h) / 28, 3, 9);
    std::vector<float> eR, eG, eB;
    morphClose2D(dR, eR, w, h, closeRad);
    morphClose2D(dG, eG, w, h, closeRad);
    morphClose2D(dB, eB, w, h, closeRad);
    std::vector<float> logY(n), cr(n), cg(n), cb(n), Y(n);
    for (size_t i = 0; i < n; ++i) {
        const float s = eR[i] + eG[i] + eB[i] + 1e-3f;
        Y[i] = s / 3.0f;
        logY[i] = std::log(Y[i]);
        cr[i] = eR[i] / s;
        cg[i] = eG[i] / s;
        cb[i] = eB[i] / s;
    }
    std::vector<float> ys = Y;
    const size_t k85 = static_cast<size_t>(0.85f * (n - 1));
    std::nth_element(ys.begin(), ys.begin() + static_cast<std::ptrdiff_t>(k85), ys.end());
    const float seedY = ys[k85] * 0.93f;
    std::vector<float> sr, sg, sb;
    for (size_t i = 0; i < n; ++i) {
        if (Y[i] >= seedY) { sr.push_back(cr[i]); sg.push_back(cg[i]); sb.push_back(cb[i]); }
    }
    if (sr.empty()) return;
    auto median = [](std::vector<float>& v) {
        const size_t m = v.size() / 2;
        std::nth_element(v.begin(), v.begin() + static_cast<std::ptrdiff_t>(m), v.end());
        return v[m];
    };
    const float c0r = median(sr), c0g = median(sg), c0b = median(sb);
    std::vector<uint8_t> paperLike(n), paper(n, 0);
    for (size_t i = 0; i < n; ++i) {
        const float cd = std::fabs(cr[i] - c0r) + std::fabs(cg[i] - c0g) + std::fabs(cb[i] - c0b);
        paperLike[i] = cd < 0.045f ? 1 : 0;
    }
    std::vector<int> queue;
    queue.reserve(n);
    for (size_t i = 0; i < n; ++i) {
        if (Y[i] >= seedY && paperLike[i]) { paper[i] = 1; queue.push_back(static_cast<int>(i)); }
    }
    for (size_t head = 0; head < queue.size(); ++head) {
        const int i = queue[head];
        const int x = i % w, y = i / w;
        const int nb[4] = {x > 0 ? i - 1 : -1, x < w - 1 ? i + 1 : -1, y > 0 ? i - w : -1, y < h - 1 ? i + w : -1};
        for (int j : nb) {
            if (j < 0 || paper[static_cast<size_t>(j)] || !paperLike[static_cast<size_t>(j)]) continue;
            if (std::fabs(logY[static_cast<size_t>(j)] - logY[static_cast<size_t>(i)]) >= 0.06f) continue;
            paper[static_cast<size_t>(j)] = 1;
            queue.push_back(j);
        }
    }
    size_t printed = 0;
    for (size_t i = 0; i < n; ++i) printed += paper[i] ? 0 : 1;
    // Nothing printed (plain text page) or nothing left to learn the lighting from: keep as is.
    if (printed < n / 200 || printed > n - n / 50) return;

    // Push-pull: pyramid of paper-weighted sums, coarse estimates fill the holes on the way up.
    struct Level { int w, h; std::vector<float> r, g, b, k; };
    std::vector<Level> levels;
    {
        Level l0{w, h, std::vector<float>(n), std::vector<float>(n), std::vector<float>(n), std::vector<float>(n)};
        for (size_t i = 0; i < n; ++i) {
            const float k = paper[i] ? 1.0f : 0.0f;
            l0.r[i] = wfR[i] * k; l0.g[i] = wfG[i] * k; l0.b[i] = wfB[i] * k; l0.k[i] = k;
        }
        levels.push_back(std::move(l0));
    }
    while (levels.back().w > 2 && levels.back().h > 2) {
        const Level& f = levels.back();
        Level c{(f.w + 1) / 2, (f.h + 1) / 2, {}, {}, {}, {}};
        const size_t cn = static_cast<size_t>(c.w) * c.h;
        c.r.assign(cn, 0.0f); c.g.assign(cn, 0.0f); c.b.assign(cn, 0.0f); c.k.assign(cn, 0.0f);
        for (int y = 0; y < f.h; ++y) {
            for (int x = 0; x < f.w; ++x) {
                const size_t fi = static_cast<size_t>(y) * f.w + x;
                const size_t ci = static_cast<size_t>(y / 2) * c.w + (x / 2);
                c.r[ci] += f.r[fi]; c.g[ci] += f.g[fi]; c.b[ci] += f.b[fi]; c.k[ci] += f.k[fi];
            }
        }
        levels.push_back(std::move(c));
    }
    // Estimates, coarsest first: est = own average where weighted, blended toward the coarser
    // estimate (bilinear, half-pixel centres) where the weight is thin.
    std::vector<float> er, eg, eb;
    {
        const Level& top = levels.back();
        const size_t tn = static_cast<size_t>(top.w) * top.h;
        er.resize(tn); eg.resize(tn); eb.resize(tn);
        float meanR = 0, meanG = 0, meanB = 0, meanK = 0;
        for (size_t i = 0; i < tn; ++i) { meanR += top.r[i]; meanG += top.g[i]; meanB += top.b[i]; meanK += top.k[i]; }
        meanK = std::max(meanK, 1e-6f);
        for (size_t i = 0; i < tn; ++i) {
            if (top.k[i] > 1e-6f) { er[i] = top.r[i] / top.k[i]; eg[i] = top.g[i] / top.k[i]; eb[i] = top.b[i] / top.k[i]; }
            else { er[i] = meanR / meanK; eg[i] = meanG / meanK; eb[i] = meanB / meanK; }
        }
    }
    for (int li = static_cast<int>(levels.size()) - 2; li >= 0; --li) {
        const Level& f = levels[static_cast<size_t>(li)];
        const Level& c = levels[static_cast<size_t>(li) + 1];
        std::vector<float> nr(static_cast<size_t>(f.w) * f.h), ng(nr.size()), nbv(nr.size());
        for (int y = 0; y < f.h; ++y) {
            const float cy = clampf((y + 0.5f) * c.h / f.h - 0.5f, 0.0f, static_cast<float>(c.h - 1));
            for (int x = 0; x < f.w; ++x) {
                const float cx = clampf((x + 0.5f) * c.w / f.w - 0.5f, 0.0f, static_cast<float>(c.w - 1));
                const size_t fi = static_cast<size_t>(y) * f.w + x;
                const float upR = sampleFloatBilinear(er.data(), c.w, c.h, cx, cy);
                const float upG = sampleFloatBilinear(eg.data(), c.w, c.h, cx, cy);
                const float upB = sampleFloatBilinear(eb.data(), c.w, c.h, cx, cy);
                const float k = f.k[fi];
                const float a = clampf(k, 0.0f, 1.0f);
                const float kk = std::max(k, 1e-6f);
                nr[fi] = (k > 1e-6f ? f.r[fi] / kk : upR) * a + upR * (1.0f - a);
                ng[fi] = (k > 1e-6f ? f.g[fi] / kk : upG) * a + upG * (1.0f - a);
                nbv[fi] = (k > 1e-6f ? f.b[fi] / kk : upB) * a + upB * (1.0f - a);
            }
        }
        er.swap(nr); eg.swap(ng); eb.swap(nbv);
    }
    // Light smoothing of the membrane, then use it only where the page is not paper.
    std::vector<float> sR, sG, sB;
    boxBlur2D(er, sR, w, h, 1);
    boxBlur2D(eg, sG, w, h, 1);
    boxBlur2D(eb, sB, w, h, 1);
    for (size_t i = 0; i < n; ++i) {
        if (paper[i]) continue;
        wfR[i] = sR[i];
        wfG[i] = sG[i];
        wfB[i] = sB[i];
    }
}

// Apply contrast (-1..+1), brightness (-1..+1), and intensity (0..1) blend
inline void finalizePixel(
    uint8_t origR, uint8_t origG, uint8_t origB,
    float fR, float fG, float fB,
    float intensity,
    float contrast,
    float brightness,
    uint8_t* outRgba
) {
    float r = origR + (fR - origR) * intensity;
    float g = origG + (fG - origG) * intensity;
    float b = origB + (fB - origB) * intensity;

    if (std::fabs(contrast) > 1e-4f || std::fabs(brightness) > 1e-4f) {
        float cScale = std::pow(2.0f, contrast * 0.9f);
        float bOff = brightness * 64.0f;
        r = (r - 127.5f) * cScale + 127.5f + bOff;
        g = (g - 127.5f) * cScale + 127.5f + bOff;
        b = (b - 127.5f) * cScale + 127.5f + bOff;
    }

    outRgba[0] = clampu8(r);
    outRgba[1] = clampu8(g);
    outRgba[2] = clampu8(b);
    outRgba[3] = 255;
}

} // namespace

bool detectFingers(
    const BitmapGuard& bmp,
    const BitmapGuard& outMaskBmp,
    int& outRegionCount,
    int& outOverlapsText
) {
    if (!bmp.isValidRgba()) {
        outRegionCount = 0;
        outOverlapsText = 0;
        return false;
    }
    return detectFingersWithContext(
        bmp,
        0,
        0,
        bmp.width(),
        bmp.height(),
        outMaskBmp,
        outRegionCount,
        outOverlapsText
    );
}

bool detectFingersWithContext(
    const BitmapGuard& paddedBmp,
    int innerX,
    int innerY,
    int innerW,
    int innerH,
    const BitmapGuard& outMaskBmp,
    int& outRegionCount,
    int& outOverlapsText
) {
    outRegionCount = 0;
    outOverlapsText = 0;
    if (!paddedBmp.isValidRgba() || !outMaskBmp.isValidAlpha8()) return false;

    const int srcW = paddedBmp.width();
    const int srcH = paddedBmp.height();
    if (innerX < 0 || innerY < 0 || innerW <= 0 || innerH <= 0 ||
        innerX + innerW > srcW || innerY + innerH > srcH) {
        return false;
    }

    const bool isFullFrame = (innerX == 0 && innerY == 0 && innerW == srcW && innerH == srcH);
    const int maxInner = std::max(innerW, innerH);
    const float scale = (maxInner > 512) ? (512.0f / maxInner) : 1.0f;
    const int w = std::max(48, static_cast<int>(std::round(innerW * scale)));
    const int h = std::max(48, static_cast<int>(std::round(innerH * scale)));
    const size_t n = static_cast<size_t>(w) * h;

    const int padL = isFullFrame ? 0 : std::max(0, static_cast<int>(std::round(innerX * scale)));
    const int padT = isFullFrame ? 0 : std::max(0, static_cast<int>(std::round(innerY * scale)));
    const int padR = isFullFrame ? 0 : std::max(0, static_cast<int>(std::round((srcW - innerX - innerW) * scale)));
    const int padB = isFullFrame ? 0 : std::max(0, static_cast<int>(std::round((srcH - innerY - innerH) * scale)));
    const int pw = w + padL + padR;
    const int ph = h + padT + padB;
    const size_t pn = static_cast<size_t>(pw) * ph;
    const bool hasContext = !isFullFrame && (padL >= 6 || padR >= 6 || padT >= 6 || padB >= 6);

    std::vector<float> labL(n), labA(n), labB(n), grad(n, 0.0f);
    std::vector<float> labLP, labAP, labBP;
    std::vector<uint8_t> validP;

    if (isFullFrame) {
        // Legacy no-context path: exact bit-identical downsampler & pixel order.
        std::vector<float> rP, gP, bP;
        downsampleRgbPlanes(paddedBmp, w, h, rP, gP, bP);
        for (size_t i = 0; i < n; ++i) {
            rgbToLab(clampu8(rP[i]), clampu8(gP[i]), clampu8(bP[i]), labL[i], labA[i], labB[i]);
        }
    } else {
        std::vector<float> rP, gP, bP;
        downsamplePaddedRgbaInnerAligned(
            paddedBmp, innerX, innerY, innerW, innerH, padL, padT, w, h, pw, ph, rP, gP, bP, validP
        );
        labLP.resize(pn);
        labAP.resize(pn);
        labBP.resize(pn);
        for (size_t i = 0; i < pn; ++i) {
            rgbToLab(clampu8(rP[i]), clampu8(gP[i]), clampu8(bP[i]), labLP[i], labAP[i], labBP[i]);
        }
        for (int y = 0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                size_t pi = static_cast<size_t>(y + padT) * pw + (x + padL);
                size_t ii = static_cast<size_t>(y) * w + x;
                labL[ii] = labLP[pi];
                labA[ii] = labAP[pi];
                labB[ii] = labBP[pi];
            }
        }
    }

    for (int y = 1; y < h - 1; ++y) {
        for (int x = 1; x < w - 1; ++x) {
            float gx = 0.5f * (labL[y * w + (x + 1)] - labL[y * w + (x - 1)]);
            float gy = 0.5f * (labL[(y + 1) * w + x] - labL[(y - 1) * w + x]);
            grad[y * w + x] = std::hypot(gx, gy);
        }
    }

    // 1. Estimate dominant paper color AND smooth linear illumination plane strictly from bright
    //    low-gradient interior pixels inside the inner crop (inset 14%). Fitting a plane removes
    //    curved-book tilt and spine shading so soft gray shadows NEVER trigger or flood-fill!
    int ix0 = static_cast<int>(0.14f * w), ix1 = static_cast<int>(0.86f * w);
    int iy0 = static_cast<int>(0.14f * h), iy1 = static_cast<int>(0.86f * h);
    std::vector<float> sL, sA, sB;
    std::vector<int> sX, sY;
    sL.reserve(n / 4); sA.reserve(n / 4); sB.reserve(n / 4);
    sX.reserve(n / 4); sY.reserve(n / 4);
    for (int y = iy0; y < iy1; y += 2) {
        for (int x = ix0; x < ix1; x += 2) {
            size_t idx = static_cast<size_t>(y) * w + x;
            if (grad[idx] < 4.5f && labL[idx] > 48.0f) {
                sL.push_back(labL[idx]);
                sA.push_back(labA[idx]);
                sB.push_back(labB[idx]);
                sX.push_back(x);
                sY.push_back(y);
            }
        }
    }
    if (sL.size() < 48) {
        sL.clear(); sA.clear(); sB.clear(); sX.clear(); sY.clear();
        for (int y = iy0; y < iy1; y += 2) {
            for (int x = ix0; x < ix1; x += 2) {
                size_t idx = static_cast<size_t>(y) * w + x;
                if (grad[idx] < 6.0f) {
                    sL.push_back(labL[idx]);
                    sA.push_back(labA[idx]);
                    sB.push_back(labB[idx]);
                    sX.push_back(x);
                    sY.push_back(y);
                }
            }
        }
    }
    if (sL.size() < 32) {
        sL.clear(); sA.clear(); sB.clear(); sX.clear(); sY.clear();
        for (int y = iy0; y < iy1; y += 2) {
            for (int x = ix0; x < ix1; x += 2) {
                size_t idx = static_cast<size_t>(y) * w + x;
                sL.push_back(labL[idx]);
                sA.push_back(labA[idx]);
                sB.push_back(labB[idx]);
                sX.push_back(x);
                sY.push_back(y);
            }
        }
    }
    auto medianOf = [](std::vector<float> v) -> float {
        if (v.empty()) return 0.0f;
        size_t mid = v.size() / 2;
        std::nth_element(v.begin(), v.begin() + static_cast<std::ptrdiff_t>(mid), v.end());
        return v[mid];
    };
    const float bgL = medianOf(sL);
    const float bgA = medianOf(sA);
    const float bgB = medianOf(sB);

    // Linear paper illumination plane: planeL(x, y) = pC0 + pC1*(x/w) + pC2*(y/h)
    float pC0 = bgL, pC1 = 0.0f, pC2 = 0.0f;
    if (sL.size() >= 32) {
        std::vector<double> A(9, 0.0);
        std::vector<double> bVec(3, 0.0);
        const double invW = 1.0 / std::max(1, w);
        const double invH = 1.0 / std::max(1, h);
        for (size_t i = 0; i < sL.size(); ++i) {
            double ux = sX[i] * invW;
            double vy = sY[i] * invH;
            double vL = sL[i];
            double row[3] = {1.0, ux, vy};
            for (int r = 0; r < 3; ++r) {
                bVec[r] += row[r] * vL;
                for (int c = 0; c < 3; ++c) A[r * 3 + c] += row[r] * row[c];
            }
        }
        A[0] += 1e-4; A[4] += 1e-3; A[8] += 1e-3;
        std::vector<double> sol;
        if (solveLinearSystem(3, A, bVec, sol)) {
            pC0 = static_cast<float>(sol[0]);
            pC1 = clampf(static_cast<float>(sol[1]), -35.0f, 35.0f);
            pC2 = clampf(static_cast<float>(sol[2]), -35.0f, 35.0f);
        }
    }

    // 2. Text-erased perceptual finger likelihood map (fixed CIELAB scale — immune to
    //    smooth-paper MAD collapse, cool blue-gray paper shadows, and dark printed text!).
    //    A radius-3 morphological closing on L erases 1-3px dark text strokes completely while
    //    keeping solid 18-90px fingers 100% intact.
    std::vector<float> textFreeL;
    morphClose2D(labL, textFreeL, w, h, 3);

    std::vector<float> dLPlane(n);
    std::vector<float> score(n), smoothScore;
    const float invWf = 1.0f / std::max(1, w);
    const float invHf = 1.0f / std::max(1, h);
    for (int y = 0; y < h; ++y) {
        const float vy = y * invHf;
        for (int x = 0; x < w; ++x) {
            size_t i = static_cast<size_t>(y) * w + x;
            float planeL = pC0 + pC1 * (x * invWf) + pC2 * vy;
            float dl = textFreeL[i] - planeL;
            dLPlane[i] = dl;
            float dA = labA[i] - bgA;
            float dB = labB[i] - bgB;
            float warmA = std::max(0.0f, dA);
            float warmB = std::max(0.0f, dB);
            float warmC = std::hypot(warmA, warmB);
            float darkness = std::max(0.0f, -dl);

            // Term 1: dark + warm skin tone (Fitzpatrick I-VI under LED/daylight)
            float tSkin = clampf((darkness - 8.0f) / 14.0f, 0.0f, 2.5f) *
                          clampf((warmC - 3.0f) / 4.5f, 0.0f, 2.2f);
            // Term 2: high warm chroma (light skin / pink nail / warm sleeve)
            float tWarm = clampf((warmC - 6.5f) / 4.5f, 0.0f, 3.0f) *
                          clampf((darkness - 3.0f) / 8.0f, 0.0f, 1.4f);
            // Term 3: very dark opaque finger/thumb/glove/sleeve (even in low saturation)
            float tDark = clampf((darkness - 24.0f) / 10.0f, 0.0f, 3.5f) *
                          (0.75f + 0.45f * clampf(warmC / 4.0f, 0.0f, 1.0f));
            score[i] = std::max(std::max(tSkin, tWarm), tDark);
        }
    }
    boxBlur2D(score, smoothScore, w, h, 2);

    // 2b. Outside-crop context model with global desk-color subtraction (only when padded context exists).
    std::vector<uint8_t> outFingerMask;
    bool hasGlobalDesk = false;
    float globalDeskL = 0.0f, globalDeskA = 0.0f, globalDeskB = 0.0f;
    if (hasContext) {
        std::vector<float> textFreeLP;
        morphClose2D(labLP, textFreeLP, pw, ph, 3);

        std::vector<float> scoreP(pn, 0.0f), smoothScoreP;
        for (int y = 0; y < ph; ++y) {
            float vy = clampf((y - padT) * invHf, 0.0f, 1.0f);
            for (int x = 0; x < pw; ++x) {
                size_t i = static_cast<size_t>(y) * pw + x;
                if (!validP[i]) continue;
                float planeL = pC0 + pC1 * clampf((x - padL) * invWf, 0.0f, 1.0f) + pC2 * vy;
                float dl = textFreeLP[i] - planeL;
                float warmC = std::hypot(std::max(0.0f, labAP[i] - bgA), std::max(0.0f, labBP[i] - bgB));
                float darkness = std::max(0.0f, -dl);
                float tSkin = clampf((darkness - 8.0f) / 14.0f, 0.0f, 2.5f) *
                              clampf((warmC - 3.0f) / 4.5f, 0.0f, 2.2f);
                float tWarm = clampf((warmC - 6.5f) / 4.5f, 0.0f, 3.0f) *
                              clampf((darkness - 3.0f) / 8.0f, 0.0f, 1.4f);
                float tDark = clampf((darkness - 24.0f) / 10.0f, 0.0f, 3.5f) *
                              (0.75f + 0.45f * clampf(warmC / 4.0f, 0.0f, 1.0f));
                scoreP[i] = std::max(std::max(tSkin, tWarm), tDark);
            }
        }
        boxBlur2D(scoreP, smoothScoreP, pw, ph, 2);

        // Estimate global outside desk color from valid outside-crop non-paper pixels
        // (eliminates warm wood/tan desk triangles exposed at curved book-spine corners).
        std::vector<float> deskLs, deskAs, deskBs;
        deskLs.reserve(pn / 4); deskAs.reserve(pn / 4); deskBs.reserve(pn / 4);
        for (int y = 0; y < ph; y += 2) {
            for (int x = 0; x < pw; x += 2) {
                if (x >= padL && x < padL + w && y >= padT && y < padT + h) continue;
                size_t i = static_cast<size_t>(y) * pw + x;
                if (!validP[i]) continue;
                if (labLP[i] < bgL - 16.0f && labLP[i] > 18.0f) {
                    deskLs.push_back(labLP[i]);
                    deskAs.push_back(labAP[i]);
                    deskBs.push_back(labBP[i]);
                }
            }
        }
        hasGlobalDesk = (deskLs.size() >= 60);
        // 65th-percentile of non-paper outside pixels = clean desk surface (brighter than skin/shadows)
        globalDeskL = hasGlobalDesk ? percentileOf(deskLs, 0.65f) : 0.0f;
        std::vector<float> gDeskAs, gDeskBs;
        if (hasGlobalDesk) {
            for (size_t k = 0; k < deskLs.size(); ++k) {
                if (std::fabs(deskLs[k] - globalDeskL) <= 7.0f) {
                    gDeskAs.push_back(deskAs[k]);
                    gDeskBs.push_back(deskBs[k]);
                }
            }
        }
        globalDeskA = gDeskAs.empty()
            ? (hasGlobalDesk ? percentileOf(deskAs, 0.5f) : 0.0f)
            : percentileOf(gDeskAs, 0.5f);
        globalDeskB = gDeskBs.empty()
            ? (hasGlobalDesk ? percentileOf(deskBs, 0.5f) : 0.0f)
            : percentileOf(gDeskBs, 0.5f);

        auto isGlobalDeskColor = [&](size_t i) -> bool {
            if (!hasGlobalDesk) return false;
            float dL = labLP[i] - globalDeskL;
            float dA = labAP[i] - globalDeskA;
            float dB = labBP[i] - globalDeskB;
            float dE = std::sqrt(dL * dL + 1.5f * (dA * dA + dB * dB));
            return (dE < 10.5f && dL > -7.0f && dA < 3.5f);
        };

        outFingerMask.assign(pn, 0);
        auto markOutsideStrip = [&](int x0, int y0, int x1, int y1, float edgePlaneL) {
            if (x1 <= x0 || y1 <= y0) return;
            std::vector<float> sLs, sAs, sBs;
            for (int y = y0; y < y1; y += 2) {
                for (int x = x0; x < x1; x += 2) {
                    size_t i = static_cast<size_t>(y) * pw + x;
                    if (validP[i]) {
                        sLs.push_back(labLP[i]);
                        sAs.push_back(labAP[i]);
                        sBs.push_back(labBP[i]);
                    }
                }
            }
            if (sLs.size() < 24) return;
            float bgOutL = percentileOf(sLs, 0.70f);
            std::vector<float> bAs, bBs;
            for (size_t k = 0; k < sLs.size(); ++k) {
                if (std::fabs(sLs[k] - bgOutL) <= 8.0f) {
                    bAs.push_back(sAs[k]);
                    bBs.push_back(sBs[k]);
                }
            }
            float bgOutA = bAs.empty() ? percentileOf(sAs, 0.5f) : percentileOf(bAs, 0.5f);
            float bgOutB = bBs.empty() ? percentileOf(sBs, 0.5f) : percentileOf(bBs, 0.5f);
            const bool outsideIsBrightPage = (bgOutL >= edgePlaneL - 16.0f);

            for (int y = y0; y < y1; ++y) {
                for (int x = x0; x < x1; ++x) {
                    size_t i = static_cast<size_t>(y) * pw + x;
                    if (!validP[i]) continue;
                    if (smoothScoreP[i] < 1.15f) continue;
                    if (isGlobalDeskColor(i)) continue;
                    if (outsideIsBrightPage) {
                        if (smoothScoreP[i] >= 1.35f) outFingerMask[i] = 1;
                    } else {
                        float dLDesk = bgOutL - labLP[i];
                        float dADesk = labAP[i] - bgOutA;
                        float dBDesk = labBP[i] - bgOutB;
                        float dEDesk = std::sqrt(dLDesk * dLDesk + 1.5f * (dADesk * dADesk + dBDesk * dBDesk));
                        if ((dLDesk >= 8.0f && dEDesk >= 10.0f) ||
                            (dEDesk >= 14.0f && dLDesk >= 4.0f) ||
                            (dADesk >= 4.5f && dLDesk >= 4.5f)) {
                            outFingerMask[i] = 1;
                        }
                    }
                }
            }
        };

        markOutsideStrip(0, padT, padL, padT + h, pC0 + 0.5f * pC2);                  // Left outside
        markOutsideStrip(padL + w, padT, pw, padT + h, pC0 + pC1 + 0.5f * pC2);       // Right outside
        markOutsideStrip(padL, 0, padL + w, padT, pC0 + 0.5f * pC1);                  // Top outside
        markOutsideStrip(padL, padT + h, padL + w, ph, pC0 + 0.5f * pC1 + pC2);       // Bottom outside
        markOutsideStrip(0, 0, padL, padT, pC0);                                      // TL corner
        markOutsideStrip(padL + w, 0, pw, padT, pC0 + pC1);                           // TR corner
        markOutsideStrip(0, padT + h, padL, ph, pC0 + pC2);                           // BL corner
        markOutsideStrip(padL + w, padT + h, pw, ph, pC0 + pC1 + pC2);                // BR corner

        // Light open(1) on outFingerMask to kill 1-2px desk grain specks
        std::vector<uint8_t> tmpO;
        binaryMorphErode(outFingerMask, tmpO, pw, ph, 1);
        binaryMorphDilate(tmpO, outFingerMask, pw, ph, 1);
    }

    const int dx4[4] = {-1, 1, 0, 0};
    const int dy4[4] = {0, 0, -1, 1};

    struct OutsideSupport {
        int area = 0;
        int depthOut = 0;
        float colorDist = 999.0f;
        bool verified = false;
    };
    std::vector<uint8_t> oVis;
    std::vector<int> oq;
    if (hasContext) {
        oVis.assign(pn, 0);
        oq.reserve(1024);
    }

    auto measureOutsideContinuation = [&](
        const std::vector<int>& comp,
        float inMeanL,
        float inMeanA,
        float inMeanB
    ) -> OutsideSupport {
        OutsideSupport res;
        if (!hasContext) return res;
        oq.clear();

        auto seedOutside = [&](int px, int py) {
            if (px < 0 || px >= pw || py < 0 || py >= ph) return;
            if (px >= padL && px < padL + w && py >= padT && py < padT + h) return;
            size_t pi = static_cast<size_t>(py) * pw + px;
            if (!oVis[pi] && outFingerMask[pi]) {
                oVis[pi] = 1;
                oq.push_back(static_cast<int>(pi));
            }
        };

        for (int c : comp) {
            int cx = c % w, cy = c / w;
            if (cx <= 2) { for (int dx = 1; dx <= 4; ++dx) seedOutside(padL - dx, padT + cy); }
            if (cx >= w - 3) { for (int dx = 1; dx <= 4; ++dx) seedOutside(padL + w - 1 + dx, padT + cy); }
            if (cy <= 2) { for (int dy = 1; dy <= 4; ++dy) seedOutside(padL + cx, padT - dy); }
            if (cy >= h - 3) { for (int dy = 1; dy <= 4; ++dy) seedOutside(padL + cx, padT + h - 1 + dy); }
        }
        if (oq.empty()) return res;

        size_t oh = 0;
        int maxDepthOut = 0;
        double sumL = 0.0, sumA = 0.0, sumB = 0.0;
        int nearCnt = 0;
        while (oh < oq.size()) {
            int p = oq[oh++];
            int px = p % pw, py = p / pw;
            int dOut = 0;
            if (px < padL) dOut = std::max(dOut, padL - px);
            if (px >= padL + w) dOut = std::max(dOut, px - (padL + w - 1));
            if (py < padT) dOut = std::max(dOut, padT - py);
            if (py >= padT + h) dOut = std::max(dOut, py - (padT + h - 1));
            maxDepthOut = std::max(maxDepthOut, dOut);
            if (dOut <= 14) {
                sumL += labLP[p];
                sumA += labAP[p];
                sumB += labBP[p];
                ++nearCnt;
            }
            for (int d = 0; d < 4; ++d) {
                int nx = px + dx4[d], ny = py + dy4[d];
                if (nx < 0 || nx >= pw || ny < 0 || ny >= ph) continue;
                if (nx >= padL && nx < padL + w && ny >= padT && ny < padT + h) continue;
                size_t ni = static_cast<size_t>(ny) * pw + nx;
                if (!oVis[ni] && outFingerMask[ni]) {
                    oVis[ni] = 1;
                    oq.push_back(static_cast<int>(ni));
                }
            }
        }
        for (int p : oq) oVis[static_cast<size_t>(p)] = 0;

        res.area = static_cast<int>(oq.size());
        res.depthOut = maxDepthOut;
        if (nearCnt > 0) {
            float oL = static_cast<float>(sumL / nearCnt);
            float oA = static_cast<float>(sumA / nearCnt);
            float oB = static_cast<float>(sumB / nearCnt);
            float dL = inMeanL - oL, dA = inMeanA - oA, dB = inMeanB - oB;
            res.colorDist = std::sqrt(dL * dL + 1.5f * (dA * dA + dB * dB));
        }
        res.verified = (res.area >= 140 && res.depthOut >= 9 && res.colorDist <= 22.0f);
        return res;
    };

    // Border-seeded hysteresis flood-fill INSIDE inner crop
    std::vector<uint8_t> candMask(n, 0);
    std::vector<int> q;
    q.reserve(n / 8);
    constexpr float kSeedThresh = 1.55f;
    constexpr float kGrowThresh = 0.85f;

    auto trySeed = [&](int x, int y, float thresh) {
        size_t idx = static_cast<size_t>(y) * w + x;
        if (!candMask[idx] && smoothScore[idx] >= thresh) {
            candMask[idx] = 1;
            q.push_back(static_cast<int>(idx));
        }
    };
    for (int x = 0; x < w; ++x) {
        for (int b = 0; b < 3; ++b) {
            trySeed(x, b, kSeedThresh);
            trySeed(x, h - 1 - b, kSeedThresh);
            if (hasContext && b == 0) {
                if (padT >= 4 && outFingerMask[static_cast<size_t>(padT - 2) * pw + (padL + x)]) {
                    trySeed(x, 0, 1.10f);
                }
                if (padB >= 4 && outFingerMask[static_cast<size_t>(padT + h + 1) * pw + (padL + x)]) {
                    trySeed(x, h - 1, 1.10f);
                }
            }
        }
    }
    for (int y = 0; y < h; ++y) {
        for (int b = 0; b < 3; ++b) {
            trySeed(b, y, kSeedThresh);
            trySeed(w - 1 - b, y, kSeedThresh);
            if (hasContext && b == 0) {
                if (padL >= 4 && outFingerMask[static_cast<size_t>(padT + y) * pw + (padL - 2)]) {
                    trySeed(0, y, 1.10f);
                }
                if (padR >= 4 && outFingerMask[static_cast<size_t>(padT + y) * pw + (padL + w + 1)]) {
                    trySeed(w - 1, y, 1.10f);
                }
            }
        }
    }

    size_t head = 0;
    while (head < q.size()) {
        int cur = q[head++];
        int cx = cur % w;
        int cy = cur / w;
        for (int d = 0; d < 4; ++d) {
            int nx = cx + dx4[d];
            int ny = cy + dy4[d];
            if (nx < 0 || nx >= w || ny < 0 || ny >= h) continue;
            size_t nIdx = static_cast<size_t>(ny) * w + nx;
            if (!candMask[nIdx] && smoothScore[nIdx] >= kGrowThresh) {
                candMask[nIdx] = 1;
                q.push_back(static_cast<int>(nIdx));
            }
        }
    }

    // Morphological open (removes thin border lines) + gentle close (fills shiny fingernails/rings)
    std::vector<uint8_t> tmpM, cleanM, gentleM;
    binaryMorphErode(candMask, tmpM, w, h, 2);
    binaryMorphDilate(tmpM, cleanM, w, h, 2);
    binaryMorphDilate(cleanM, tmpM, w, h, 3);
    binaryMorphErode(tmpM, cleanM, w, h, 3);

    if (hasContext) {
        binaryMorphErode(candMask, tmpM, w, h, 1);
        binaryMorphDilate(tmpM, gentleM, w, h, 1);
        binaryMorphDilate(gentleM, tmpM, w, h, 2);
        binaryMorphErode(tmpM, gentleM, w, h, 2);
    }

    // Filter connected components by geometry, border-attachment ratio, boundary sharpness,
    // and warm-skin/opaque-occlusion evidence:
    //  - Pass 1: standard legacy detection (bit-identical when hasContext == false)
    //  - Pass 2 (hasContext only): rescues small/shallow edge fingertips backed by a verified
    //    localized outside-crop finger body across the crop border.
    std::vector<uint8_t> acceptedMask(n, 0);
    std::vector<int> comp;
    int regionCount = 0;
    const int minDim = std::min(w, h);
    const size_t minArea = std::max<size_t>(90, static_cast<size_t>(0.0020f * n));
    const size_t maxArea = static_cast<size_t>(0.18f * n);

    auto runComponentPass = [&](const std::vector<uint8_t>& maskIn, bool isContextRescuePass) {
        std::vector<uint8_t> vis(n, 0);
        for (int y = 0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                size_t idx = static_cast<size_t>(y) * w + x;
                if (!maskIn[idx] || vis[idx]) continue;
                comp.clear();
                q.clear();
                q.push_back(static_cast<int>(idx));
                vis[idx] = 1;
                int minX = x, maxX = x, minY = y, maxY = y;
                int touchL = 0, touchR = 0, touchT = 0, touchB = 0;
                int edgeL = 0, edgeR = 0, edgeT = 0, edgeB = 0;
                double sumL = 0.0, sumDL = 0.0, sumA = 0.0, sumB = 0.0;
                double contourGradSum = 0.0;
                int contourGradCnt = 0;
                int interiorTextLikeCnt = 0;
                bool alreadyAccepted = false;

                size_t qhIdx = 0;
                while (qhIdx < q.size()) {
                    int c = q[qhIdx++];
                    if (acceptedMask[c]) alreadyAccepted = true;
                    comp.push_back(c);
                    int cx = c % w;
                    int cy = c / w;
                    minX = std::min(minX, cx); maxX = std::max(maxX, cx);
                    minY = std::min(minY, cy); maxY = std::max(maxY, cy);
                    bool onBorder = false;
                    if (cx <= 2) { ++touchL; onBorder = true; if (cx == 0) ++edgeL; }
                    if (cx >= w - 3) { ++touchR; onBorder = true; if (cx == w - 1) ++edgeR; }
                    if (cy <= 2) { ++touchT; onBorder = true; if (cy == 0) ++edgeT; }
                    if (cy >= h - 3) { ++touchB; onBorder = true; if (cy == h - 1) ++edgeB; }

                    sumL += labL[c];
                    sumDL += dLPlane[c];
                    sumA += labA[c];
                    sumB += labB[c];
                    if (!onBorder && (textFreeL[c] - labL[c]) > 14.0f && grad[c] > 10.0f) {
                        ++interiorTextLikeCnt;
                    }

                    bool isInteriorBoundary = false;
                    for (int d = 0; d < 4; ++d) {
                        int nx = cx + dx4[d];
                        int ny = cy + dy4[d];
                        if (nx < 0 || nx >= w || ny < 0 || ny >= h) continue;
                        size_t nIdx = static_cast<size_t>(ny) * w + nx;
                        if (!maskIn[nIdx]) {
                            isInteriorBoundary = true;
                        } else if (!vis[nIdx]) {
                            vis[nIdx] = 1;
                            q.push_back(static_cast<int>(nIdx));
                        }
                    }
                    if (isInteriorBoundary && !onBorder) {
                        // Use perceptual CIELAB color gradient (L + chroma) so light/brown skin sitting on
                        // a neutral cast shadow still exhibits a strong, crisp physical boundary!
                        float maxG = grad[c];
                        for (int dy = -1; dy <= 1; ++dy) {
                            int yy = clampi(cy + dy, 1, h - 2);
                            for (int dx = -1; dx <= 1; ++dx) {
                                int xx = clampi(cx + dx, 1, w - 2);
                                size_t p = static_cast<size_t>(yy) * w + xx;
                                float ga = 0.5f * std::hypot(labA[p + 1] - labA[p - 1], labA[p + w] - labA[p - w]);
                                float gb = 0.5f * std::hypot(labB[p + 1] - labB[p - 1], labB[p + w] - labB[p - w]);
                                float cg = std::hypot(grad[p], 0.65f * ga, 0.65f * gb);
                                maxG = std::max(maxG, cg);
                            }
                        }
                        contourGradSum += maxG;
                        ++contourGradCnt;
                    }
                }

                if (isContextRescuePass && alreadyAccepted) continue;
                const int borderContact = touchL + touchR + touchT + touchB;
                if (borderContact == 0) continue;
                if (comp.size() > maxArea) continue;

                int bw = maxX - minX + 1;
                int bh = maxY - minY + 1;
                int depth = 0;
                int span = 1;
                int primaryEdgeLen = 0;
                int maxTouch = std::max({touchL, touchR, touchT, touchB});
                if (maxTouch == touchL) { depth = maxX + 1; span = bh; primaryEdgeLen = std::max(edgeL, touchL / 3); }
                else if (maxTouch == touchR) { depth = w - minX; span = bh; primaryEdgeLen = std::max(edgeR, touchR / 3); }
                else if (maxTouch == touchT) { depth = maxY + 1; span = bw; primaryEdgeLen = std::max(edgeT, touchT / 3); }
                else { depth = h - minY; span = bw; primaryEdgeLen = std::max(edgeB, touchB / 3); }

                const float aspectSpanDepth = static_cast<float>(span) / std::max(1, depth);
                const float contactRatio = static_cast<float>(primaryEdgeLen) / std::max(1, span);
                const float interiorTextFrac = static_cast<float>(interiorTextLikeCnt) / static_cast<float>(comp.size());

                if (span > static_cast<int>(0.35f * minDim) && contactRatio < 0.42f) continue;
                if (bw > static_cast<int>(0.65f * w) && contactRatio < 0.58f) continue;
                if (interiorTextFrac > 0.028f && span > static_cast<int>(0.30f * minDim)) continue;

                const float invCnt = 1.0f / static_cast<float>(comp.size());
                const float meanL = static_cast<float>(sumL * invCnt);
                const float meanDL = static_cast<float>(sumDL * invCnt);
                const float meanA = static_cast<float>(sumA * invCnt);
                const float meanB = static_cast<float>(sumB * invCnt);
                const float meanDA = meanA - bgA;
                const float meanDB = meanB - bgB;
                const float meanWarmC = std::hypot(std::max(0.0f, meanDA), std::max(0.0f, meanDB));
                const float meanContourGrad = (contourGradCnt > 0)
                    ? static_cast<float>(contourGradSum / contourGradCnt)
                    : 0.0f;

                if (!isContextRescuePass) {
                    // Pass 1: Standard legacy detection (keeps minHorizDepth = max(15, 0.042*minDim)
                    // strictly unchanged so shallow horizontal fingers are rescued ONLY when backed
                    // by verified outside-crop context in Pass 2).
                    if (comp.size() < minArea) continue;
                    if (depth < std::max(11, static_cast<int>(0.030f * minDim))) continue;
                    if (aspectSpanDepth > 14.5f) continue;

                    if (aspectSpanDepth > 4.2f) {
                        const bool strongHorizontalFinger =
                            contactRatio >= 0.60f &&
                            depth >= std::max(15, static_cast<int>(0.042f * minDim)) &&
                            ((meanWarmC >= 6.5f && meanDL <= -16.0f && meanContourGrad >= 2.8f) ||
                             (meanDL <= -24.0f && meanContourGrad >= 5.5f));
                        if (!strongHorizontalFinger) continue;
                    }

                    const bool warmFingerLike =
                        (meanWarmC >= 4.5f && meanDL <= -10.0f && meanContourGrad >= 3.2f) ||
                        (meanWarmC >= 8.5f && meanDL <= -18.0f && meanContourGrad >= 2.2f) ||
                        (meanWarmC >= 9.0f && meanDL <= -6.0f && meanContourGrad >= 3.0f);
                    const bool sharpDarkOccluder =
                        (meanDL <= -25.0f && meanContourGrad >= 5.5f &&
                         depth >= static_cast<int>(0.042f * minDim) && aspectSpanDepth <= 4.5f);
                    if (!warmFingerLike && !sharpDarkOccluder) {
                        continue;
                    }

                    for (int c : comp) acceptedMask[c] = 1;
                    ++regionCount;
                } else {
                    // Pass 2: Outside-context rescue pass for small/shallow edge fingertips.
                    if (comp.size() < 60) continue;
                    if (depth < 6) continue;
                    if (aspectSpanDepth > 10.0f) continue;
                    const int edgeTotalLen = (maxTouch == touchL || maxTouch == touchR) ? h : w;
                    if (span > static_cast<int>(0.45f * edgeTotalLen)) continue;

                    // Exclude pure desk-colored spine-corner triangles.
                    if (hasGlobalDesk) {
                        float dLD = meanL - globalDeskL;
                        float dAD = meanA - globalDeskA;
                        float dBD = meanB - globalDeskB;
                        float dED = std::sqrt(dLD * dLD + 1.5f * (dAD * dAD + dBD * dBD));
                        if (dED < 10.5f && dLD > -6.5f && dAD < 3.5f) continue;
                    }

                    const bool tipWarmOrDark =
                        (meanWarmC >= 5.0f && meanDL <= -14.0f && meanContourGrad >= 2.8f) ||
                        (meanDL <= -25.0f && meanContourGrad >= 4.5f);
                    if (!tipWarmOrDark) continue;

                    OutsideSupport os = measureOutsideContinuation(comp, meanL, meanA, meanB);
                    if (!os.verified) continue;
                    if (static_cast<size_t>(comp.size() + os.area) < minArea) continue;
                    if (os.area > static_cast<int>(0.08f * pn)) continue;

                    for (int c : comp) acceptedMask[c] = 1;
                    ++regionCount;
                }
            }
        }
    };

    runComponentPass(cleanM, false);
    if (hasContext) {
        runComponentPass(gentleM, true);
    }

    // 3. Smart text-barrier-constrained geodesic finger mask expansion:
    //    Expands generously over fingertip contours & cast-shadow halos in open/margin directions
    //    while halting strictly BEFORE printed text, punctuation, underlines, and diacritics!
    std::vector<uint8_t> finalMask = acceptedMask;
    std::vector<uint8_t> textInkMask(n, 0);
    if (regionCount > 0) {
        std::vector<uint8_t> invAcc(n);
        for (size_t i = 0; i < n; ++i) invAcc[i] = acceptedMask[i] ? 0 : 1;
        std::vector<float> sqDistFromFinger;
        computeSquaredEdtInside(invAcc, w, h, sqDistFromFinger);

        // 3a. Identify fingertip rim & dark contact-shadow pixels directly attached to acceptedMask
        //     through continuous darkness (dist <= 3.5px, stopping immediately at clean bright paper).
        //     Excluding this narrow physically-attached dark rim from text detection guarantees that
        //     a fingertip's own nail shadow or contact crease is NEVER mistaken for printed text,
        //     while any real printed letter separated by even 1px of bright paper stays 100% intact!
        std::vector<uint8_t> attachedDarkRim(n, 0);
        q.clear();
        for (size_t i = 0; i < n; ++i) {
            if (acceptedMask[i]) {
                attachedDarkRim[i] = 1;
                q.push_back(static_cast<int>(i));
            }
        }
        constexpr float kRimMaxSq = 12.25f; // 3.5 mask px
        size_t rimHead = 0;
        while (rimHead < q.size()) {
            int c = q[rimHead++];
            int cx = c % w;
            int cy = c / w;
            for (int d = 0; d < 4; ++d) {
                int nx = cx + dx4[d];
                int ny = cy + dy4[d];
                if (nx < 0 || nx >= w || ny < 0 || ny >= h) continue;
                size_t nIdx = static_cast<size_t>(ny) * w + nx;
                if (attachedDarkRim[nIdx] || sqDistFromFinger[nIdx] > kRimMaxSq) continue;
                float nPlaneL = pC0 + pC1 * (nx * invWf) + pC2 * (ny * invHf);
                if (labL[nIdx] < nPlaneL - 8.0f) {
                    attachedDarkRim[nIdx] = 1;
                    q.push_back(static_cast<int>(nIdx));
                }
            }
        }

        // 3b. Detect genuine printed ink strictly outside the finger core & attached contact rim.
        //     Morphological black-hat (close4L - labL) isolates thin-to-bold glyphs, punctuation,
        //     underlines, and Devanagari strokes/diacritics cleanly above faint reverse-side
        //     page show-through (~3-7 L*).
        std::vector<float> close4L;
        morphClose2D(labL, close4L, w, h, 4);

        for (int y = 0; y < h; ++y) {
            const float vy = y * invHf;
            for (int x = 0; x < w; ++x) {
                size_t i = static_cast<size_t>(y) * w + x;
                if (attachedDarkRim[i]) continue;
                float planeL = pC0 + pC1 * (x * invWf) + pC2 * vy;
                float blackHat = close4L[i] - labL[i];
                float dropFromPlane = planeL - labL[i];
                bool isStrokeInk =
                    (blackHat >= 11.5f && (grad[i] >= 3.8f || blackHat >= 16.5f) && dropFromPlane >= 9.0f);
                // Protect solid/wide neutral printed graphics & banners away from the fingertip rim
                float dA = labA[i] - bgA;
                float dB = labB[i] - bgB;
                float warmC = std::hypot(std::max(0.0f, dA), std::max(0.0f, dB));
                bool isSharpGraphicEdge =
                    (sqDistFromFinger[i] > 25.0f && grad[i] >= 8.5f && dropFromPlane >= 15.0f && warmC < 6.0f);
                if (isStrokeInk || isSharpGraphicEdge) {
                    textInkMask[i] = 1;
                }
            }
        }

        // Protective safety buffer (~2 mask px = ~14 full-res px) around every printed glyph so
        // the 5px full-res inpaint feather and quadratic paper fit never nibble serifs, bullets,
        // or Devanagari diacritics. Always allow covering acceptedMask and attachedDarkRim
        // (while still honoring a strict 1-mask-px ~7 full-res px guard around any touching glyph!).
        const int textPad = clampi(static_cast<int>(std::round(0.0055f * minDim)), 2, 3);
        std::vector<uint8_t> textStopZone, tightTextGuard;
        binaryMorphDilate(textInkMask, textStopZone, w, h, textPad);
        binaryMorphDilate(textInkMask, tightTextGuard, w, h, 1);
        for (size_t i = 0; i < n; ++i) {
            if (acceptedMask[i]) {
                textStopZone[i] = 0;
            } else if (attachedDarkRim[i] && !tightTextGuard[i]) {
                textStopZone[i] = 0;
            }
        }

        // 3b. Geodesic multi-stage expansion strictly blocked by textStopZone:
        //     Stage 1: Guaranteed fingertip contour & tight contact-shadow margin (`baseExpandPx`,
        //              ~6-9 mask px) in every non-text direction so no dark rim crescent remains.
        //     Stage 2: Adaptive cast-shadow penumbra extension out to `shadowExpandPx` (~11-16px)
        //              only across visibly shadowed/warm margin paper (bounded so it never runs
        //              down curved book spines).
        const int baseExpandPx = clampi(static_cast<int>(std::round(0.020f * minDim)), 6, 9);
        const int shadowExpandPx = clampi(static_cast<int>(std::round(0.038f * minDim)), 11, 16);
        const float maxBaseSq = static_cast<float>(baseExpandPx * baseExpandPx);
        const float maxShadowSq = static_cast<float>(shadowExpandPx * shadowExpandPx);
        const int maxBaseGeoSteps = static_cast<int>(std::ceil(baseExpandPx * 1.45f));

        std::vector<int> geoDist(n, -1);
        q.clear();
        for (size_t i = 0; i < n; ++i) {
            if (acceptedMask[i]) {
                geoDist[i] = 0;
                q.push_back(static_cast<int>(i));
            }
        }
        size_t expHead = 0;
        while (expHead < q.size()) {
            int c = q[expHead++];
            int dCur = geoDist[c];
            if (dCur >= maxBaseGeoSteps) continue;
            int cx = c % w;
            int cy = c / w;
            for (int d = 0; d < 4; ++d) {
                int nx = cx + dx4[d];
                int ny = cy + dy4[d];
                if (nx < 0 || nx >= w || ny < 0 || ny >= h) continue;
                size_t nIdx = static_cast<size_t>(ny) * w + nx;
                if (geoDist[nIdx] >= 0 || textStopZone[nIdx]) continue;
                if (sqDistFromFinger[nIdx] > maxBaseSq) continue;
                geoDist[nIdx] = dCur + 1;
                finalMask[nIdx] = 1;
                q.push_back(static_cast<int>(nIdx));
            }
        }

        // Stage 2: Smooth cast-shadow penumbra extension strictly outside textStopZone
        q.clear();
        for (size_t i = 0; i < n; ++i) {
            if (finalMask[i]) q.push_back(static_cast<int>(i));
        }
        size_t shHead = 0;
        while (shHead < q.size()) {
            int c = q[shHead++];
            int cx = c % w;
            int cy = c / w;
            for (int d = 0; d < 4; ++d) {
                int nx = cx + dx4[d];
                int ny = cy + dy4[d];
                if (nx < 0 || nx >= w || ny < 0 || ny >= h) continue;
                size_t nIdx = static_cast<size_t>(ny) * w + nx;
                if (finalMask[nIdx] || textStopZone[nIdx]) continue;
                if (sqDistFromFinger[nIdx] > maxShadowSq) continue;
                float dA = labA[nIdx] - bgA;
                float dB = labB[nIdx] - bgB;
                float warmC = std::hypot(std::max(0.0f, dA), std::max(0.0f, dB));
                bool isCastShadow = (dLPlane[nIdx] < -8.0f && grad[nIdx] < 5.5f) ||
                                    (dLPlane[nIdx] < -5.0f && warmC > 3.5f && grad[nIdx] < 6.5f);
                if (isCastShadow) {
                    finalMask[nIdx] = 1;
                    q.push_back(static_cast<int>(nIdx));
                }
            }
        }

        // Stage 3: Gentle contour closing strictly clamped outside textStopZone so small concave
        //          notches smooth cleanly without ever touching printed text.
        binaryMorphDilate(finalMask, tmpM, w, h, 2);
        binaryMorphErode(tmpM, cleanM, w, h, 2);
        for (size_t i = 0; i < n; ++i) {
            if (cleanM[i] && !textStopZone[i]) {
                finalMask[i] = 1;
            }
        }
    }

    // 4. Text-overlap detector: warn only when genuine printed ink is directly touching (<=2px)
    //    the final mask perimeter (not when smart expansion cleanly stopped at the text buffer).
    int textPerimeterHits = 0;
    int perimeterPixels = 0;
    if (regionCount > 0) {
        std::vector<uint8_t> dilBand;
        binaryMorphDilate(finalMask, dilBand, w, h, 2);
        for (size_t i = 0; i < n; ++i) {
            if (dilBand[i] && !finalMask[i]) {
                ++perimeterPixels;
                if (textInkMask[i]) {
                    ++textPerimeterHits;
                }
            }
        }
    }
    const bool overlapsText = (perimeterPixels > 16) &&
                              (static_cast<float>(textPerimeterHits) / perimeterPixels > 0.045f);

    // 5. Write mask into outMaskBmp (ALPHA_8) with clean bilinear upsampling
    const int mw = outMaskBmp.width();
    const int mh = outMaskBmp.height();
    std::vector<float> fMask(n);
    for (size_t i = 0; i < n; ++i) fMask[i] = finalMask[i] ? 255.0f : 0.0f;

    for (int y = 0; y < mh; ++y) {
        float sy = (y + 0.5f) * (static_cast<float>(h) / mh) - 0.5f;
        uint8_t* mRow = outMaskBmp.rowPtr(y);
        for (int x = 0; x < mw; ++x) {
            float sx = (x + 0.5f) * (static_cast<float>(w) / mw) - 0.5f;
            float v = sampleFloatBilinear(fMask.data(), w, h, sx, sy);
            mRow[x] = (v >= 127.5f) ? 255 : 0;
        }
    }

    outRegionCount = regionCount;
    outOverlapsText = overlapsText ? 1 : 0;
    return true;
}

bool inpaintFingerRoi(
    const BitmapGuard& bmp,
    const BitmapGuard& maskBmp,
    int methodOrdinal
) {
    if (!bmp.isValidRgba() || !maskBmp.isValidAlpha8()) return false;

    const int W = bmp.width();
    const int H = bmp.height();
    const int mw = maskBmp.width();
    const int mh = maskBmp.height();

    // Find connected components in maskBmp space so we process each finger ROI locally at native res!
    std::vector<uint8_t> vis(static_cast<size_t>(mw) * mh, 0);
    struct RoiBox { int x0, y0, x1, y1; };
    std::vector<RoiBox> rois;
    std::vector<int> q;
    const int dx4[4] = {-1, 1, 0, 0};
    const int dy4[4] = {0, 0, -1, 1};

    for (int y = 0; y < mh; ++y) {
        const uint8_t* mRow = maskBmp.rowPtr(y);
        for (int x = 0; x < mw; ++x) {
            if (mRow[x] < 128 || vis[y * mw + x]) continue;
            q.clear();
            q.push_back(y * mw + x);
            vis[y * mw + x] = 1;
            int minX = x, maxX = x, minY = y, maxY = y;
            size_t head = 0;
            while (head < q.size()) {
                int c = q[head++];
                int cx = c % mw;
                int cy = c / mw;
                minX = std::min(minX, cx); maxX = std::max(maxX, cx);
                minY = std::min(minY, cy); maxY = std::max(maxY, cy);
                for (int d = 0; d < 4; ++d) {
                    int nx = cx + dx4[d];
                    int ny = cy + dy4[d];
                    if (nx < 0 || nx >= mw || ny < 0 || ny >= mh) continue;
                    size_t nIdx = static_cast<size_t>(ny) * mw + nx;
                    if (!vis[nIdx] && maskBmp.rowPtr(ny)[nx] >= 128) {
                        vis[nIdx] = 1;
                        q.push_back(static_cast<int>(nIdx));
                    }
                }
            }
            // Map bbox to native bitmap coordinates + context margin
            int nx0 = static_cast<int>(std::floor(minX * (static_cast<float>(W) / mw)));
            int ny0 = static_cast<int>(std::floor(minY * (static_cast<float>(H) / mh)));
            int nx1 = static_cast<int>(std::ceil((maxX + 1) * (static_cast<float>(W) / mw)));
            int ny1 = static_cast<int>(std::ceil((maxY + 1) * (static_cast<float>(H) / mh)));
            int pad = clampi(std::max(nx1 - nx0, ny1 - ny0) / 2, 48, 128);
            RoiBox box{
                std::max(0, nx0 - pad),
                std::max(0, ny0 - pad),
                std::min(W, nx1 + pad),
                std::min(H, ny1 + pad)
            };
            if (box.x1 - box.x0 >= 8 && box.y1 - box.y0 >= 8) {
                rois.push_back(box);
            }
        }
    }

    if (rois.empty()) return true;

    for (const auto& box : rois) {
        const int rw = box.x1 - box.x0;
        const int rh = box.y1 - box.y0;
        const size_t rn = static_cast<size_t>(rw) * rh;

        std::vector<uint8_t> roiRgb(rn * 3);
        std::vector<uint8_t> roiMask(rn, 0);
        std::vector<float> roiLuma(rn);
        int maskedCount = 0;

        for (int y = 0; y < rh; ++y) {
            const uint8_t* srcRow = bmp.rowPtr(box.y0 + y);
            int my = clampi(static_cast<int>(((box.y0 + y) + 0.5f) * (static_cast<float>(mh) / H)), 0, mh - 1);
            const uint8_t* mRow = maskBmp.rowPtr(my);
            for (int x = 0; x < rw; ++x) {
                const uint8_t* sp = srcRow + (box.x0 + x) * 4;
                size_t idx = static_cast<size_t>(y) * rw + x;
                roiRgb[idx * 3 + 0] = sp[0];
                roiRgb[idx * 3 + 1] = sp[1];
                roiRgb[idx * 3 + 2] = sp[2];
                roiLuma[idx] = rgbToLuma(sp[0], sp[1], sp[2]);

                int mx = clampi(static_cast<int>(((box.x0 + x) + 0.5f) * (static_cast<float>(mw) / W)), 0, mw - 1);
                if (mRow[mx] >= 128) {
                    roiMask[idx] = 1;
                    ++maskedCount;
                }
            }
        }
        if (maskedCount == 0) continue;

        // Classify clean non-ink known paper pixels inside ROI (high percentile luminance & low gradient)
        std::vector<float> knownLuma;
        knownLuma.reserve(rn);
        for (size_t i = 0; i < rn; ++i) {
            if (!roiMask[i]) knownLuma.push_back(roiLuma[i]);
        }
        if (knownLuma.size() < 16) continue;
        // Selection (O(n)) returns exactly the element a full sort would place at this index.
        const size_t p70Idx = static_cast<size_t>(0.70f * (knownLuma.size() - 1));
        std::nth_element(knownLuma.begin(), knownLuma.begin() + p70Idx, knownLuma.end());
        float paperLumaRef = knownLuma[p70Idx];

        std::vector<uint8_t> nonInk(rn, 0);
        std::vector<uint8_t> textGlyphMask(rn, 0);
        for (int y = 1; y < rh - 1; ++y) {
            for (int x = 1; x < rw - 1; ++x) {
                size_t idx = static_cast<size_t>(y) * rw + x;
                if (roiMask[idx]) continue;
                float gx = std::fabs(roiLuma[idx + 1] - roiLuma[idx - 1]);
                float gy = std::fabs(roiLuma[idx + rw] - roiLuma[idx - rw]);
                float g = std::hypot(gx, gy);
                const uint8_t* rp = roiRgb.data() + idx * 3;
                int rgbSpread = std::max({rp[0], rp[1], rp[2]}) - std::min({rp[0], rp[1], rp[2]});
                bool isDarkOrDesk = (roiLuma[idx] < paperLumaRef - 22.0f) ||
                                    (rgbSpread > 36 && roiLuma[idx] < paperLumaRef - 10.0f);
                if (!isDarkOrDesk && g < 20.0f) {
                    nonInk[idx] = 1;
                }
                // Exclude dark text glyphs AND dark cast-shadow penumbra/desk pixels from exemplar source patches
                // (while preserving soft ruled lines so Ruled/Texture Fill can continue them seamlessly!)
                bool isThinHorizontalRule = (gy > 2.2f * gx) && (roiLuma[idx] > paperLumaRef - 65.0f);
                if (isDarkOrDesk && !isThinHorizontalRule) {
                    textGlyphMask[idx] = 1;
                }
            }
        }
        // Dilate text glyph exclusion slightly so exemplar patches don't clip partial letters
        if (methodOrdinal >= 1) {
            std::vector<uint8_t> dilTxt;
            binaryMorphDilate(textGlyphMask, dilTxt, rw, rh, 3);
            textGlyphMask.swap(dilTxt);
        }

        // Compute quadratic paper illumination surface + matched micro-grain
        float sigR = 1.8f, sigG = 1.8f, sigB = 1.8f;
        QuadSurface surf = fitQuadraticPaperSurface(roiRgb, roiMask, nonInk, rw, rh, sigR, sigG, sigB);

        // Compute inside distance transform for 5px feathered alpha blending
        std::vector<float> sqDistIn;
        computeSquaredEdtInside(roiMask, rw, rh, sqDistIn);

        std::vector<float> outR(rn), outG(rn), outB(rn);
        const float invHalfW = 2.0f / std::max(1, rw);
        const float invHalfH = 2.0f / std::max(1, rh);

        if (methodOrdinal == 0) {
            // Mode 0: FAST_PAPER_FILL — weighted 2D quadratic surface + matched micro-grain
            for (int y = 0; y < rh; ++y) {
                float ny = y * invHalfH - 1.0f;
                for (int x = 0; x < rw; ++x) {
                    size_t idx = static_cast<size_t>(y) * rw + x;
                    if (!roiMask[idx]) {
                        outR[idx] = roiRgb[idx * 3 + 0];
                        outG[idx] = roiRgb[idx * 3 + 1];
                        outB[idx] = roiRgb[idx * 3 + 2];
                    } else {
                        float nx = x * invHalfW - 1.0f;
                        float sr, sg, sb;
                        surf.eval(nx, ny, sr, sg, sb);
                        // Correlated luminance grain + gentle chroma grain
                        float gL = hashNoise(box.x0 + x, box.y0 + y, 17u);
                        outR[idx] = clampf(sr + gL * sigR * 0.85f, 0.0f, 255.0f);
                        outG[idx] = clampf(sg + gL * sigG * 0.85f, 0.0f, 255.0f);
                        outB[idx] = clampf(sb + gL * sigB * 0.85f, 0.0f, 255.0f);
                    }
                }
            }
        } else {
            // Mode 1 (RULED_TEXTURE_FILL) & Mode 2 (SMART_HYBRID_FILL)
            // If ROI exceeds 384px, synthesize texture on <= 384px grid while keeping native-res surface!
            const int maxSynDim = (methodOrdinal == 2) ? 384 : 320;
            const int maxRoiDim = std::max(rw, rh);
            const float synScale = (maxRoiDim > maxSynDim) ? (static_cast<float>(maxSynDim) / maxRoiDim) : 1.0f;
            const int sw = std::max(24, static_cast<int>(std::round(rw * synScale)));
            const int sh = std::max(24, static_cast<int>(std::round(rh * synScale)));
            const size_t sn = static_cast<size_t>(sw) * sh;

            std::vector<float> synR(sn), synG(sn), synB(sn);
            std::vector<uint8_t> synMask(sn, 0), synTxt(sn, 0);
            const float invHalfSW = 2.0f / std::max(1, sw);
            const float invHalfSH = 2.0f / std::max(1, sh);

            for (int y = 0; y < sh; ++y) {
                int ry = clampi(static_cast<int>((y + 0.5f) * (static_cast<float>(rh) / sh)), 0, rh - 1);
                float ny = y * invHalfSH - 1.0f;
                for (int x = 0; x < sw; ++x) {
                    int rx = clampi(static_cast<int>((x + 0.5f) * (static_cast<float>(rw) / sw)), 0, rw - 1);
                    size_t rIdx = static_cast<size_t>(ry) * rw + rx;
                    size_t sIdx = static_cast<size_t>(y) * sw + x;
                    synMask[sIdx] = roiMask[rIdx];
                    synTxt[sIdx] = textGlyphMask[rIdx];
                    if (methodOrdinal == 2) {
                        // Illumination-decomposed residual centered at 128 so lighting gradients never create patch seams!
                        float nx = x * invHalfSW - 1.0f;
                        float sr, sg, sb;
                        surf.eval(nx, ny, sr, sg, sb);
                        synR[sIdx] = clampf(128.0f + (roiRgb[rIdx * 3 + 0] - sr), 0.0f, 255.0f);
                        synG[sIdx] = clampf(128.0f + (roiRgb[rIdx * 3 + 1] - sg), 0.0f, 255.0f);
                        synB[sIdx] = clampf(128.0f + (roiRgb[rIdx * 3 + 2] - sb), 0.0f, 255.0f);
                    } else {
                        synR[sIdx] = roiRgb[rIdx * 3 + 0];
                        synG[sIdx] = roiRgb[rIdx * 3 + 1];
                        synB[sIdx] = roiRgb[rIdx * 3 + 2];
                    }
                }
            }

            if (methodOrdinal == 2 && std::min(sw, sh) >= 64) {
                // Coarse-to-fine: run coarse 1/2-scale guidance first, then refine at full synthesis scale
                const int cw = std::max(16, sw / 2);
                const int ch = std::max(16, sh / 2);
                const size_t cn = static_cast<size_t>(cw) * ch;
                std::vector<float> cR(cn), cG(cn), cB(cn);
                std::vector<uint8_t> cMask(cn, 0), cTxt(cn, 0);
                for (int y = 0; y < ch; ++y) {
                    int sy = std::min(y * 2, sh - 1);
                    for (int x = 0; x < cw; ++x) {
                        int sx = std::min(x * 2, sw - 1);
                        size_t ci = static_cast<size_t>(y) * cw + x;
                        size_t si = static_cast<size_t>(sy) * sw + sx;
                        cR[ci] = synR[si]; cG[ci] = synG[si]; cB[ci] = synB[si];
                        cMask[ci] = synMask[si]; cTxt[ci] = synTxt[si];
                    }
                }
                runExemplarInpaintLab(cR, cG, cB, cMask, cTxt, cw, ch, 3);
                // Seed fine scale & refine via fine-scale exemplar pass
                std::vector<float> fineR = synR, fineG = synG, fineB = synB;
                runExemplarInpaintLab(fineR, fineG, fineB, synMask, synTxt, sw, sh, 4);
                // Blend 35% coarse structure + 65% fine exemplar detail
                for (int y = 0; y < sh; ++y) {
                    float cy = (y + 0.5f) * (static_cast<float>(ch) / sh) - 0.5f;
                    for (int x = 0; x < sw; ++x) {
                        size_t si = static_cast<size_t>(y) * sw + x;
                        if (synMask[si]) {
                            float cx = (x + 0.5f) * (static_cast<float>(cw) / sw) - 0.5f;
                            float cr = sampleFloatBilinear(cR.data(), cw, ch, cx, cy);
                            float cg = sampleFloatBilinear(cG.data(), cw, ch, cx, cy);
                            float cb = sampleFloatBilinear(cB.data(), cw, ch, cx, cy);
                            synR[si] = 0.35f * cr + 0.65f * fineR[si];
                            synG[si] = 0.35f * cg + 0.65f * fineG[si];
                            synB[si] = 0.35f * cb + 0.65f * fineB[si];
                        }
                    }
                }
            } else {
                runExemplarInpaintLab(synR, synG, synB, synMask, synTxt, sw, sh, 4);
            }

            // Recombine back to native ROI resolution
            for (int y = 0; y < rh; ++y) {
                float sy = (y + 0.5f) * (static_cast<float>(sh) / rh) - 0.5f;
                float ny = y * invHalfH - 1.0f;
                for (int x = 0; x < rw; ++x) {
                    size_t idx = static_cast<size_t>(y) * rw + x;
                    if (!roiMask[idx]) {
                        outR[idx] = roiRgb[idx * 3 + 0];
                        outG[idx] = roiRgb[idx * 3 + 1];
                        outB[idx] = roiRgb[idx * 3 + 2];
                    } else {
                        float sx = (x + 0.5f) * (static_cast<float>(sw) / rw) - 0.5f;
                        float rV = sampleFloatBilinear(synR.data(), sw, sh, sx, sy);
                        float gV = sampleFloatBilinear(synG.data(), sw, sh, sx, sy);
                        float bV = sampleFloatBilinear(synB.data(), sw, sh, sx, sy);
                        if (methodOrdinal == 2) {
                            float nx = x * invHalfW - 1.0f;
                            float sr, sg, sb;
                            surf.eval(nx, ny, sr, sg, sb);
                            float gL = hashNoise(box.x0 + x, box.y0 + y, 43u) * 0.55f;
                            outR[idx] = clampf(sr + (rV - 128.0f) + gL * sigR, 0.0f, 255.0f);
                            outG[idx] = clampf(sg + (gV - 128.0f) + gL * sigG, 0.0f, 255.0f);
                            outB[idx] = clampf(sb + (bV - 128.0f) + gL * sigB, 0.0f, 255.0f);
                        } else {
                            float gL = hashNoise(box.x0 + x, box.y0 + y, 31u) * 0.45f;
                            outR[idx] = clampf(rV + gL * sigR, 0.0f, 255.0f);
                            outG[idx] = clampf(gV + gL * sigG, 0.0f, 255.0f);
                            outB[idx] = clampf(bV + gL * sigB, 0.0f, 255.0f);
                        }
                    }
                }
            }
        }

        // Write back into native-res bitmap with 5px feathered distance-transform alpha blend
        constexpr float kFeatherPx = 5.0f;
        for (int y = 0; y < rh; ++y) {
            uint8_t* dstRow = bmp.rowPtr(box.y0 + y);
            for (int x = 0; x < rw; ++x) {
                size_t idx = static_cast<size_t>(y) * rw + x;
                if (!roiMask[idx]) continue;
                float dist = std::sqrt(sqDistIn[idx]);
                float alpha = smoothstep(0.0f, kFeatherPx, dist);
                uint8_t* dp = dstRow + (box.x0 + x) * 4;
                dp[0] = clampu8(dp[0] * (1.0f - alpha) + outR[idx] * alpha);
                dp[1] = clampu8(dp[1] * (1.0f - alpha) + outG[idx] * alpha);
                dp[2] = clampu8(dp[2] * (1.0f - alpha) + outB[idx] * alpha);
                dp[3] = 255;
            }
        }
    }

    return true;
}

bool applyDocumentFilter(
    const BitmapGuard& srcBmp,
    const BitmapGuard& dstBmp,
    int filterOrdinal,
    float intensity,
    float contrast,
    float brightness,
    bool deshadowEnabled
) {
    if (!srcBmp.isValidRgba() || !dstBmp.isValidRgba()) return false;
    if (srcBmp.width() != dstBmp.width() || srcBmp.height() != dstBmp.height()) return false;

    const int W = srcBmp.width();
    const int H = srcBmp.height();
    intensity = clampf(intensity, 0.0f, 1.0f);
    contrast = clampf(contrast, -1.0f, 1.0f);
    brightness = clampf(brightness, -1.0f, 1.0f);

    // Full-resolution per-pixel passes below are row-independent: they run on all cores in
    // 32-row chunks with exactly the serial per-pixel arithmetic (bit-identical output).
    constexpr int kRowChunk = 32;

    // 0: ORIGINAL without deshadow — direct fast pass
    if (filterOrdinal == 0 && !deshadowEnabled) {
        parallelForChunks(H, kRowChunk, kMaxPixelThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            const uint8_t* sRow = srcBmp.rowPtr(y);
            uint8_t* dRow = dstBmp.rowPtr(y);
            for (int x = 0; x < W; ++x) {
                const uint8_t* sp = sRow + x * 4;
                finalizePixel(sp[0], sp[1], sp[2], sp[0], sp[1], sp[2], intensity, contrast, brightness, dRow + x * 4);
            }
        }
        });
        return true;
    }

    const int effectiveOrdinal = (filterOrdinal == 0 && deshadowEnabled) ? 9 : filterOrdinal;
    const bool runWaterFilling = deshadowEnabled || (effectiveOrdinal == 8) || (effectiveOrdinal == 9);

    // Single 1/5-res downsample used both for optional Jung Water-Filling and global paper/ink anchors.
    const int dw = std::max(24, W / 5);
    const int dh = std::max(24, H / 5);
    const size_t dn = static_cast<size_t>(dw) * dh;
    std::vector<float> dR, dG, dB;
    downsampleRgbPlanes(srcBmp, dw, dh, dR, dG, dB);
    const float dScaleX = static_cast<float>(dw) / W;
    const float dScaleY = static_cast<float>(dh) / H;

    // Compute 1/5-res Jung Water-Filling illumination surface ONLY when deshadow is requested
    // The three channel surfaces and the PhotoMask are independent pure functions of the 1/5-res
    // planes, so they are computed concurrently (identical results to running them in sequence).
    std::vector<float> wfR, wfG, wfB;
    float refPeak = 240.0f;
    // Compute PhotoMask only for filters that protect embedded photos (MAGIC_COLOR, DEEP_DESHADOW, PURE_DESHADOW)
    std::vector<float> photoMask;
    const bool needPhotoMask = (effectiveOrdinal == 2 || effectiveOrdinal == 8 || effectiveOrdinal == 9);
    if (runWaterFilling) {
        computeWaterFillingIlluminationRgb(dR, dG, dB, dw, dh, 48, wfR, wfG, wfB, needPhotoMask, photoMask);
        protectPrintedRegions(dR, dG, dB, dw, dh, wfR, wfG, wfB);
    } else if (needPhotoMask) {
        computePhotoMaskQuarter(dR, dG, dB, dw, dh, photoMask);
    }
    if (runWaterFilling) {
        std::vector<float> gCopy = wfG;
        size_t p90Idx = static_cast<size_t>(0.90f * (dn - 1));
        std::nth_element(gCopy.begin(), gCopy.begin() + p90Idx, gCopy.end());
        refPeak = std::max(140.0f, gCopy[p90Idx]);
    }

    // Global percentile white-balance / contrast anchors (used when deshadow is OFF)
    float wpR = 248.0f, wpG = 248.0f, wpB = 248.0f;
    float y96 = 245.0f;
    float blackAnchor = 0.0f;
    if (!runWaterFilling && (effectiveOrdinal == 1 || effectiveOrdinal == 2 || effectiveOrdinal == 3 || effectiveOrdinal == 6)) {
        std::vector<float> dY(dn);
        for (size_t i = 0; i < dn; ++i) {
            dY[i] = 0.299f * dR[i] + 0.587f * dG[i] + 0.114f * dB[i];
        }
        std::vector<float> ySorted = dY;
        size_t p96Idx = static_cast<size_t>(0.96f * (dn - 1));
        size_t p02Idx = static_cast<size_t>(0.02f * (dn - 1));
        std::nth_element(ySorted.begin(), ySorted.begin() + p96Idx, ySorted.end());
        y96 = ySorted[p96Idx];
        std::nth_element(ySorted.begin(), ySorted.begin() + p02Idx, ySorted.begin() + p96Idx);
        float y02 = ySorted[p02Idx];

        double sumR = 0.0, sumG = 0.0, sumB = 0.0;
        int cnt = 0;
        for (size_t i = 0; i < dn; ++i) {
            if (dY[i] >= y96) {
                sumR += dR[i];
                sumG += dG[i];
                sumB += dB[i];
                ++cnt;
            }
        }
        if (cnt > 0) {
            wpR = std::max(110.0f, static_cast<float>(sumR / cnt));
            wpG = std::max(110.0f, static_cast<float>(sumG / cnt));
            wpB = std::max(110.0f, static_cast<float>(sumB / cnt));
        }
        y96 = std::max(110.0f, y96);
        blackAnchor = (y02 < 115.0f && (y96 - y02) > 55.0f) ? clampf(y02 * 0.75f, 0.0f, 42.0f) : 0.0f;
    }

    // 4 (SMOOTH_BW) & 5 (ARCHIVAL_1BIT_BW): O(1)-RAM sliding-column-sum Sauvola/NICK
    if (effectiveOrdinal == 4 || effectiveOrdinal == 5) {
        std::vector<float> bgField;
        int bw = dw, bh = dh;
        float bScaleX = dScaleX, bScaleY = dScaleY;
        if (runWaterFilling) {
            bgField.resize(dn);
            for (size_t i = 0; i < dn; ++i) {
                bgField[i] = 0.299f * wfR[i] + 0.587f * wfG[i] + 0.114f * wfB[i];
            }
        } else {
            bw = std::max(24, W / 4);
            bh = std::max(24, H / 4);
            bScaleX = static_cast<float>(bw) / W;
            bScaleY = static_cast<float>(bh) / H;
            std::vector<float> qR, qG, qB;
            downsampleRgbPlanes(srcBmp, bw, bh, qR, qG, qB);
            const size_t qn = static_cast<size_t>(bw) * bh;
            std::vector<float> qY(qn), closedY;
            for (size_t i = 0; i < qn; ++i) {
                qY[i] = 0.299f * qR[i] + 0.587f * qG[i] + 0.114f * qB[i];
            }
            int cRad = clampi(std::max(bw, bh) / 38, 6, 18);
            morphClose2D(qY, closedY, bw, bh, cRad);
            boxBlur2D(closedY, bgField, bw, bh, 3);
        }

        const int r = clampi(std::min(W, H) / 64, 9, 24);
        const int ringRows = 2 * r + 2;
        std::vector<uint8_t> ringBuf(static_cast<size_t>(ringRows) * W);
        std::vector<uint64_t> colSum(static_cast<size_t>(W), 0);
        std::vector<uint64_t> colSq(static_cast<size_t>(W), 0);

        auto fillNormRow = [&](int y) {
            uint8_t* dst = ringBuf.data() + static_cast<size_t>(y % ringRows) * W;
            const uint8_t* sRow = srcBmp.rowPtr(y);
            float by = (y + 0.5f) * bScaleY - 0.5f;
            for (int x = 0; x < W; ++x) {
                const uint8_t* sp = sRow + x * 4;
                float luma = rgbToLuma(sp[0], sp[1], sp[2]);
                float bx = (x + 0.5f) * bScaleX - 0.5f;
                float bg = std::max(28.0f, sampleFloatBilinear(bgField.data(), bw, bh, bx, by));
                dst[x] = clampu8(luma * (250.0f / bg));
            }
        };

        int initEnd = std::min(r, H - 1);
        for (int y = 0; y <= initEnd; ++y) {
            fillNormRow(y);
            const uint8_t* row = ringBuf.data() + static_cast<size_t>(y % ringRows) * W;
            for (int x = 0; x < W; ++x) {
                uint64_t v = row[x];
                colSum[x] += v;
                colSq[x] += v * v;
            }
        }

        std::vector<uint8_t> binPrev, binCur, binNext;
        if (effectiveOrdinal == 5) {
            binPrev.assign(W, 255);
            binCur.assign(W, 255);
            binNext.assign(W, 255);
        }

        for (int y = 0; y < H; ++y) {
            int yTop = std::max(0, y - r);
            int yBot = std::min(H - 1, y + r);
            int winH = yBot - yTop + 1;

            const uint8_t* curNormRow = ringBuf.data() + static_cast<size_t>(y % ringRows) * W;
            const uint8_t* sRow = srcBmp.rowPtr(y);
            uint8_t* dRow = dstBmp.rowPtr(y);

            uint64_t winSum = 0, winSq = 0;
            int xInitEnd = std::min(r, W - 1);
            for (int x = 0; x <= xInitEnd; ++x) {
                winSum += colSum[x];
                winSq += colSq[x];
            }

            for (int x = 0; x < W; ++x) {
                int xLeft = std::max(0, x - r);
                int xRight = std::min(W - 1, x + r);
                double area = static_cast<double>((xRight - xLeft + 1) * winH);
                double mean = winSum / area;
                double var = std::max(0.0, winSq / area - mean * mean);
                double sd = std::sqrt(var);

                double tSauvola = mean * (1.0 + 0.24 * (sd / 128.0 - 1.0));
                double thresh = std::min(tSauvola, 224.0);
                float val = static_cast<float>(curNormRow[x]);
                bool isSolidDark = (val < 62.0f && sd < 14.0);

                if (effectiveOrdinal == 4) {
                    float bwOut;
                    if (isSolidDark) {
                        bwOut = val * 0.35f;
                    } else {
                        float band = std::max(12.0f, static_cast<float>(0.32 * sd + 8.0));
                        bwOut = 255.0f * smoothstep(static_cast<float>(thresh) - band,
                                                    static_cast<float>(thresh) + band * 0.65f, val);
                    }
                    const uint8_t* sp = sRow + x * 4;
                    finalizePixel(sp[0], sp[1], sp[2], bwOut, bwOut, bwOut, intensity, contrast, brightness, dRow + x * 4);
                } else {
                    binNext[x] = (isSolidDark || val < thresh) ? 0 : 255;
                }

                int addX = x + r + 1;
                if (addX < W) {
                    winSum += colSum[addX];
                    winSq += colSq[addX];
                }
                int remX = x - r;
                if (remX >= 0) {
                    winSum -= colSum[remX];
                    winSq -= colSq[remX];
                }
            }

            if (effectiveOrdinal == 5) {
                if (y >= 1) {
                    const uint8_t* sPrev = srcBmp.rowPtr(y - 1);
                    uint8_t* dPrev = dstBmp.rowPtr(y - 1);
                    for (int x = 0; x < W; ++x) {
                        uint8_t v = binCur[x];
                        if (v == 0 && x > 0 && x < W - 1) {
                            int blackNeighbors =
                                (binPrev[x - 1] == 0) + (binPrev[x] == 0) + (binPrev[x + 1] == 0) +
                                (binCur[x - 1] == 0)  +                     (binCur[x + 1] == 0)  +
                                (binNext[x - 1] == 0) + (binNext[x] == 0) + (binNext[x + 1] == 0);
                            if (blackNeighbors == 0) v = 255;
                        }
                        const uint8_t* sp = sPrev + x * 4;
                        finalizePixel(sp[0], sp[1], sp[2], v, v, v, intensity, contrast, brightness, dPrev + x * 4);
                    }
                }
                binPrev.swap(binCur);
                binCur.swap(binNext);
            }

            int remY = y - r;
            if (remY >= 0) {
                const uint8_t* rRow = ringBuf.data() + static_cast<size_t>(remY % ringRows) * W;
                for (int x = 0; x < W; ++x) {
                    uint64_t v = rRow[x];
                    colSum[x] -= v;
                    colSq[x] -= v * v;
                }
            }
            int addY = y + r + 1;
            if (addY < H) {
                fillNormRow(addY);
                const uint8_t* aRow = ringBuf.data() + static_cast<size_t>(addY % ringRows) * W;
                for (int x = 0; x < W; ++x) {
                    uint64_t v = aRow[x];
                    colSum[x] += v;
                    colSq[x] += v * v;
                }
            }
        }
        if (effectiveOrdinal == 5 && H >= 1) {
            const uint8_t* sLast = srcBmp.rowPtr(H - 1);
            uint8_t* dLast = dstBmp.rowPtr(H - 1);
            for (int x = 0; x < W; ++x) {
                uint8_t v = binCur[x];
                const uint8_t* sp = sLast + x * 4;
                finalizePixel(sp[0], sp[1], sp[2], v, v, v, intensity, contrast, brightness, dLast + x * 4);
            }
        }
        return true;
    }

    // 7: BLACKBOARD — adaptive handler
    if (effectiveOrdinal == 7) {
        std::vector<float> dLuma(dn);
        for (size_t i = 0; i < dn; ++i) {
            dLuma[i] = 0.299f * dR[i] + 0.587f * dG[i] + 0.114f * dB[i];
        }
        std::vector<float> sortedL = dLuma;
        std::nth_element(sortedL.begin(), sortedL.begin() + dn / 2, sortedL.end());
        const float medianLuma = sortedL[dn / 2];

        if (medianLuma < 130.0f) {
            // True dark chalkboard/blackboard -> white printable paper with dark/colored chalk ink
            int oRad = clampi(std::max(dw, dh) / 28, 6, 18);
            std::vector<float> bgR, bgG, bgB, sR, sG, sB;
            morphOpen2D(dR, bgR, dw, dh, oRad);
            morphOpen2D(dG, bgG, dw, dh, oRad);
            morphOpen2D(dB, bgB, dw, dh, oRad);
            boxBlur2D(bgR, sR, dw, dh, 2);
            boxBlur2D(bgG, sG, dw, dh, 2);
            boxBlur2D(bgB, sB, dw, dh, 2);

            std::vector<float> posRes(dn);
            for (size_t i = 0; i < dn; ++i) {
                float dY = 0.299f * std::max(0.0f, dR[i] - sR[i]) +
                           0.587f * std::max(0.0f, dG[i] - sG[i]) +
                           0.114f * std::max(0.0f, dB[i] - sB[i]);
                posRes[i] = dY;
            }
            size_t p98Idx = static_cast<size_t>(0.98f * (dn - 1));
            std::nth_element(posRes.begin(), posRes.begin() + p98Idx, posRes.end());
            const float gain = clampf(210.0f / std::max(40.0f, posRes[p98Idx]), 1.25f, 3.2f);

            parallelForChunks(H, kRowChunk, kMaxPixelThreads, [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y) {
                float by = (y + 0.5f) * dScaleY - 0.5f;
                const uint8_t* sRow = srcBmp.rowPtr(y);
                uint8_t* dRow = dstBmp.rowPtr(y);
                for (int x = 0; x < W; ++x) {
                    float bx = (x + 0.5f) * dScaleX - 0.5f;
                    const uint8_t* sp = sRow + x * 4;
                    float br = sampleFloatBilinear(sR.data(), dw, dh, bx, by);
                    float bg = sampleFloatBilinear(sG.data(), dw, dh, bx, by);
                    float bb = sampleFloatBilinear(sB.data(), dw, dh, bx, by);

                    float cR = std::max(0.0f, (sp[0] - br) * gain);
                    float cG = std::max(0.0f, (sp[1] - bg) * gain);
                    float cB = std::max(0.0f, (sp[2] - bb) * gain);

                    float L, a, b;
                    rgbToLab(clampu8(cR), clampu8(cG), clampu8(cB), L, a, b);
                    float chalkStrength = smoothstep(10.0f, 36.0f, L);
                    float L_inv = 100.0f - L * (0.25f + 0.72f * chalkStrength);
                    float a_out = a * 1.25f * chalkStrength;
                    float b_out = b * 1.25f * chalkStrength;
                    uint8_t r8, g8, b8;
                    labToRgb(clampf(L_inv, 0.0f, 100.0f), a_out, b_out, r8, g8, b8);
                    finalizePixel(sp[0], sp[1], sp[2], r8, g8, b8, intensity, contrast, brightness, dRow + x * 4);
                }
            }
            });
        } else {
            // Light paper document -> clean dark-slate board with crisp bright ink.
            // Uses single-pass Water-Filling when deshadowEnabled, otherwise 1/4-res adaptive closing.
            std::vector<float> sR, sG, sB;
            int bw = dw, bh = dh;
            float bScaleX = dScaleX, bScaleY = dScaleY;
            const float* bgPtrR = nullptr;
            const float* bgPtrG = nullptr;
            const float* bgPtrB = nullptr;
            if (runWaterFilling) {
                bgPtrR = wfR.data();
                bgPtrG = wfG.data();
                bgPtrB = wfB.data();
            } else {
                bw = std::max(24, W / 4);
                bh = std::max(24, H / 4);
                bScaleX = static_cast<float>(bw) / W;
                bScaleY = static_cast<float>(bh) / H;
                std::vector<float> qR, qG, qB, bgR, bgG, bgB;
                downsampleRgbPlanes(srcBmp, bw, bh, qR, qG, qB);
                int cRad = clampi(std::max(bw, bh) / 34, 8, 20);
                morphClose2D(qR, bgR, bw, bh, cRad);
                morphClose2D(qG, bgG, bw, bh, cRad);
                morphClose2D(qB, bgB, bw, bh, cRad);
                boxBlur2D(bgR, sR, bw, bh, 3);
                boxBlur2D(bgG, sG, bw, bh, 3);
                boxBlur2D(bgB, sB, bw, bh, 3);
                bgPtrR = sR.data();
                bgPtrG = sG.data();
                bgPtrB = sB.data();
            }

            parallelForChunks(H, kRowChunk, kMaxPixelThreads, [&](int yBegin, int yEnd) {
            for (int y = yBegin; y < yEnd; ++y) {
                float by = (y + 0.5f) * bScaleY - 0.5f;
                const uint8_t* sRow = srcBmp.rowPtr(y);
                uint8_t* dRow = dstBmp.rowPtr(y);
                for (int x = 0; x < W; ++x) {
                    float bx = (x + 0.5f) * bScaleX - 0.5f;
                    const uint8_t* sp = sRow + x * 4;
                    float br = std::max(24.0f, sampleFloatBilinear(bgPtrR, bw, bh, bx, by));
                    float bg = std::max(24.0f, sampleFloatBilinear(bgPtrG, bw, bh, bx, by));
                    float bb = std::max(24.0f, sampleFloatBilinear(bgPtrB, bw, bh, bx, by));

                    float nr = clampf(sp[0] * (252.0f / br), 0.0f, 255.0f);
                    float ng = clampf(sp[1] * (252.0f / bg), 0.0f, 255.0f);
                    float nb = clampf(sp[2] * (252.0f / bb), 0.0f, 255.0f);

                    float L, a, b;
                    rgbToLab(clampu8(nr), clampu8(ng), clampu8(nb), L, a, b);
                    float inkWeight = 1.0f - smoothstep(68.0f, 90.0f, L);
                    float L_board = 14.0f + (100.0f - L) * 0.86f * inkWeight;
                    float chroma = std::hypot(a, b);
                    float a_out = (inkWeight > 0.15f && chroma > 8.0f) ? (a * 1.15f * inkWeight) : (-1.0f * (1.0f - inkWeight));
                    float b_out = (inkWeight > 0.15f && chroma > 8.0f) ? (b * 1.15f * inkWeight) : (-2.5f * (1.0f - inkWeight));
                    uint8_t r8, g8, b8;
                    labToRgb(clampf(L_board, 10.0f, 98.0f), a_out, b_out, r8, g8, b8);
                    finalizePixel(sp[0], sp[1], sp[2], r8, g8, b8, intensity, contrast, brightness, dRow + x * 4);
                }
            }
            });
        }
        return true;
    }

    // 8 (DEEP_DESHADOW) & 9 (PURE_DESHADOW composable pass): single-pass Jung Water-Filling
    if (effectiveOrdinal == 8 || effectiveOrdinal == 9) {
        const bool isPurePrepass = (effectiveOrdinal == 9);
        const float targetLevel = isPurePrepass ? std::min(244.0f, refPeak) : 250.0f;

        parallelForChunks(H, kRowChunk, kMaxPixelThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            float dy = (y + 0.5f) * dScaleY - 0.5f;
            const uint8_t* sRow = srcBmp.rowPtr(y);
            uint8_t* dRow = dstBmp.rowPtr(y);
            for (int x = 0; x < W; ++x) {
                float dx = (x + 0.5f) * dScaleX - 0.5f;
                const uint8_t* sp = sRow + x * 4;

                float sr = std::max(24.0f, sampleFloatBilinear(wfR.data(), dw, dh, dx, dy));
                float sg = std::max(24.0f, sampleFloatBilinear(wfG.data(), dw, dh, dx, dy));
                float sb = std::max(24.0f, sampleFloatBilinear(wfB.data(), dw, dh, dx, dy));
                float pm = sampleFloatBilinear(photoMask.data(), dw, dh, dx, dy);

                float nr = clampf(sp[0] * (targetLevel / sr), 0.0f, 255.0f);
                float ng = clampf(sp[1] * (targetLevel / sg), 0.0f, 255.0f);
                float nb = clampf(sp[2] * (targetLevel / sb), 0.0f, 255.0f);

                float shadowDepth = clampf(1.0f - (sg / refPeak), 0.0f, 1.0f);
                float docWeight = 1.0f - pm;
                if (isPurePrepass) {
                    float blend = clampf((0.20f + 0.80f * smoothstep(0.04f, 0.35f, shadowDepth)) * docWeight, 0.0f, 1.0f);
                    float fr = sp[0] + (nr - sp[0]) * blend;
                    float fg = sp[1] + (ng - sp[1]) * blend;
                    float fb = sp[2] + (nb - sp[2]) * blend;
                    finalizePixel(sp[0], sp[1], sp[2], fr, fg, fb, intensity, contrast, brightness, dRow + x * 4);
                } else {
                    float L, a, b;
                    rgbToLab(clampu8(nr), clampu8(ng), clampu8(nb), L, a, b);
                    float whiteLift = smoothstep(76.0f, 94.0f, L);
                    float L_out = L + (100.0f - L) * whiteLift * 0.92f * docWeight;
                    float inkPull = 1.0f - smoothstep(12.0f, 64.0f, L);
                    L_out -= inkPull * 10.0f * docWeight;
                    float chroma = std::hypot(a, b);
                    float chromaFactor = (L > 72.0f && chroma < 14.0f)
                        ? (1.0f - (0.70f + 0.25f * shadowDepth) * docWeight)
                        : (1.0f + 0.20f * docWeight);
                    uint8_t r8, g8, b8;
                    labToRgb(clampf(L_out, 0.0f, 100.0f), a * chromaFactor, b * chromaFactor, r8, g8, b8);
                    finalizePixel(sp[0], sp[1], sp[2], r8, g8, b8, intensity, contrast, brightness, dRow + x * 4);
                }
            }
        }
        });
        return true;
    }

    // Remaining filters (1=AUTO_CLEAN, 2=MAGIC_COLOR, 3=SOFT_GRAYSCALE, 6=WHITEBOARD):
    // - When deshadowEnabled == false: clean global white-balance / percentile tone curves (NO morphClose2D!)
    // - When deshadowEnabled == true: single-pass Jung Water-Filling illumination normalization BEFORE filter tone mapping!
    const bool useSharpen = (effectiveOrdinal == 2 || effectiveOrdinal == 6);

    // One white-balanced row for the 3x3 sharpening window. MAGIC_COLOR (target 252) and WHITEBOARD
    // (target 254) recompute exactly these br/bg/bb and nr/ng/nb values per pixel in the main loop,
    // so the row keeps them and the main loop reads them back instead of re-sampling the
    // illumination surface (same expressions, same inputs -> identical floats).
    struct NormRow {
        std::vector<float> luma, br, bg, bb, nr, ng, nb;
        void resize(int w) {
            const size_t n = static_cast<size_t>(w);
            luma.resize(n); br.resize(n); bg.resize(n); bb.resize(n);
            nr.resize(n); ng.resize(n); nb.resize(n);
        }
    };

    auto fillLumaRow = [&](int y, NormRow& out) {
        int yc = clampi(y, 0, H - 1);
        float dy = (yc + 0.5f) * dScaleY - 0.5f;
        const uint8_t* sRow = srcBmp.rowPtr(yc);
        const float target = (effectiveOrdinal == 6) ? 254.0f : 252.0f;
        for (int x = 0; x < W; ++x) {
            const uint8_t* sp = sRow + x * 4;
            float br, bg, bb;
            if (runWaterFilling) {
                float dx = (x + 0.5f) * dScaleX - 0.5f;
                br = std::max(24.0f, sampleFloatBilinear(wfR.data(), dw, dh, dx, dy));
                bg = std::max(24.0f, sampleFloatBilinear(wfG.data(), dw, dh, dx, dy));
                bb = std::max(24.0f, sampleFloatBilinear(wfB.data(), dw, dh, dx, dy));
            } else {
                br = wpR;
                bg = wpG;
                bb = wpB;
            }
            float nr = clampf(sp[0] * (target / br), 0.0f, 255.0f);
            float ng = clampf(sp[1] * (target / bg), 0.0f, 255.0f);
            float nb = clampf(sp[2] * (target / bb), 0.0f, 255.0f);
            out.luma[x] = rgbToLuma(clampu8(nr), clampu8(ng), clampu8(nb));
            out.br[x] = br;
            out.bg[x] = bg;
            out.bb[x] = bb;
            out.nr[x] = nr;
            out.ng[x] = ng;
            out.nb[x] = nb;
        }
    };

    const float autoScaleR = 250.0f / std::max(80.0f, wpR - blackAnchor);
    const float autoScaleG = 250.0f / std::max(80.0f, wpG - blackAnchor);
    const float autoScaleB = 250.0f / std::max(80.0f, wpB - blackAnchor);
    const float grayScale = 252.0f / std::max(80.0f, y96 - blackAnchor);

#if !defined(__ANDROID__)
    if (DesktopToneHook hook = desktopToneHook()) {
        DesktopToneParams tp{
            srcBmp.rowPtr(0), dstBmp.rowPtr(0), W, H,
            static_cast<int>(srcBmp.stride()), static_cast<int>(dstBmp.stride()),
            effectiveOrdinal, runWaterFilling,
            runWaterFilling ? wfR.data() : nullptr, runWaterFilling ? wfG.data() : nullptr,
            runWaterFilling ? wfB.data() : nullptr, photoMask.empty() ? nullptr : photoMask.data(),
            dw, dh, dScaleX, dScaleY, wpR, wpG, wpB, blackAnchor,
            autoScaleR, autoScaleG, autoScaleB, grayScale, intensity, contrast, brightness,
        };
        if (hook(tp)) return true;
    }
#endif

    // Each chunk primes its own 3-row window (rows yBegin-1 and yBegin, clamped exactly like the
    // serial y = 0 start), so every output row sees the same prev/cur/next rows as a serial pass.
    parallelForChunks(H, kRowChunk, kMaxPixelThreads, [&](int yBegin, int yEnd) {
    NormRow rowA, rowB, rowC;
    NormRow* rowPrev = &rowA;
    NormRow* rowCur = &rowB;
    NormRow* rowNext = &rowC;
    if (useSharpen) {
        rowA.resize(W);
        rowB.resize(W);
        rowC.resize(W);
        fillLumaRow(yBegin - 1, *rowPrev);
        fillLumaRow(yBegin, *rowCur);
    }

    for (int y = yBegin; y < yEnd; ++y) {
        if (useSharpen) {
            fillLumaRow(y + 1, *rowNext);
        }
        const float* rowLumaPrev = rowPrev->luma.data();
        const float* rowLumaCur = rowCur->luma.data();
        const float* rowLumaNext = rowNext->luma.data();
        float dy = (y + 0.5f) * dScaleY - 0.5f;
        const uint8_t* sRow = srcBmp.rowPtr(y);
        uint8_t* dRow = dstBmp.rowPtr(y);

        for (int x = 0; x < W; ++x) {
            float dx = (x + 0.5f) * dScaleX - 0.5f;
            const uint8_t* sp = sRow + x * 4;

            float br = wpR, bg = wpG, bb = wpB;
            if (useSharpen) {
                br = rowCur->br[x];
                bg = rowCur->bg[x];
                bb = rowCur->bb[x];
            } else if (runWaterFilling) {
                br = std::max(24.0f, sampleFloatBilinear(wfR.data(), dw, dh, dx, dy));
                bg = std::max(24.0f, sampleFloatBilinear(wfG.data(), dw, dh, dx, dy));
                bb = std::max(24.0f, sampleFloatBilinear(wfB.data(), dw, dh, dx, dy));
            }

            if (effectiveOrdinal == 1) {
                // AUTO_CLEAN: global white-balance + percentile stretch when deshadow OFF;
                // Water-Filling shadow-flattened normalization when deshadow ON.
                float fr, fg, fb;
                if (runWaterFilling) {
                    float nr = clampf(sp[0] * (248.0f / br), 0.0f, 255.0f);
                    float ng = clampf(sp[1] * (248.0f / bg), 0.0f, 255.0f);
                    float nb = clampf(sp[2] * (248.0f / bb), 0.0f, 255.0f);
                    fr = clampf(sp[0] * 0.15f + nr * 0.85f, 0.0f, 255.0f);
                    fg = clampf(sp[1] * 0.15f + ng * 0.85f, 0.0f, 255.0f);
                    fb = clampf(sp[2] * 0.15f + nb * 0.85f, 0.0f, 255.0f);
                } else {
                    float nr = clampf((sp[0] - blackAnchor) * autoScaleR, 0.0f, 255.0f);
                    float ng = clampf((sp[1] - blackAnchor) * autoScaleG, 0.0f, 255.0f);
                    float nb = clampf((sp[2] - blackAnchor) * autoScaleB, 0.0f, 255.0f);
                    fr = clampf(sp[0] * 0.20f + nr * 0.80f, 0.0f, 255.0f);
                    fg = clampf(sp[1] * 0.20f + ng * 0.80f, 0.0f, 255.0f);
                    fb = clampf(sp[2] * 0.20f + nb * 0.80f, 0.0f, 255.0f);
                }
                float l = 0.299f * fr + 0.587f * fg + 0.114f * fb;
                float lift = smoothstep(205.0f, 248.0f, l) * 0.52f;
                fr += (255.0f - fr) * lift;
                fg += (255.0f - fg) * lift;
                fb += (255.0f - fb) * lift;
                finalizePixel(sp[0], sp[1], sp[2], fr, fg, fb, intensity, contrast, brightness, dRow + x * 4);
            } else if (effectiveOrdinal == 3) {
                // SOFT_GRAYSCALE: global percentile luminance curve when deshadow OFF;
                // Water-Filling shadow flattening + grayscale when deshadow ON.
                float ySrc = rgbToLuma(sp[0], sp[1], sp[2]);
                float yn;
                if (runWaterFilling) {
                    float yBg = std::max(24.0f, 0.299f * br + 0.587f * bg + 0.114f * bb);
                    yn = clampf(ySrc * (252.0f / yBg), 0.0f, 255.0f);
                } else {
                    yn = clampf((ySrc - blackAnchor) * grayScale, 0.0f, 255.0f);
                }
                float whiteLift = smoothstep(192.0f, 242.0f, yn);
                float outY = yn + (255.0f - yn) * whiteLift * 0.88f;
                float inkPull = 1.0f - smoothstep(24.0f, 150.0f, yn);
                outY = clampf(outY - inkPull * 18.0f, 0.0f, 255.0f);
                finalizePixel(sp[0], sp[1], sp[2], outY, outY, outY, intensity, contrast, brightness, dRow + x * 4);
            } else if (effectiveOrdinal == 2) {
                // MAGIC_COLOR: global white-point + bleed-through shoulder + CIELAB chroma/ink crispness
                // when deshadow OFF; single-pass Water-Filling illumination flattening first when deshadow ON!
                // nr/ng/nb == clampf(sp * (252 / b*), 0, 255), computed once by fillLumaRow for this row.
                float nr = rowCur->nr[x];
                float ng = rowCur->ng[x];
                float nb = rowCur->nb[x];
                float pm = sampleFloatBilinear(photoMask.data(), dw, dh, dx, dy);
                float docWeight = 1.0f - pm;

                float rMix = nr * docWeight + clampf(sp[0] * (242.0f / std::max(80.0f, br)), 0.0f, 255.0f) * pm;
                float gMix = ng * docWeight + clampf(sp[1] * (242.0f / std::max(80.0f, bg)), 0.0f, 255.0f) * pm;
                float bMix = nb * docWeight + clampf(sp[2] * (242.0f / std::max(80.0f, bb)), 0.0f, 255.0f) * pm;

                float L, a, b;
                rgbToLab(clampu8(rMix), clampu8(gMix), clampu8(bMix), L, a, b);

                int xm = std::max(0, x - 1), xp = std::min(W - 1, x + 1);
                float blurLuma = (rowLumaPrev[xm] + rowLumaPrev[x] + rowLumaPrev[xp] +
                                  rowLumaCur[xm]  + rowLumaCur[x]  + rowLumaCur[xp]  +
                                  rowLumaNext[xm] + rowLumaNext[x] + rowLumaNext[xp]) * (1.0f / 9.0f);
                float hp = rowLumaCur[x] - blurLuma;
                float edgeMask = smoothstep(6.0f, 20.0f, std::fabs(hp));
                L = clampf(L + hp * 0.14f * edgeMask * docWeight, 0.0f, 100.0f);

                if (!runWaterFilling) {
                    // Gentle global midtone/paper lift without local shadow division (keeps real cast shadows
                    // distinct until Deshadow is toggled ON, while crisply brightening dim paper).
                    float tL = clampf(L / 100.0f, 0.0f, 1.0f);
                    float lRaised = 100.0f * std::pow(tL, 0.70f);
                    L += (lRaised - L) * smoothstep(24.0f, 54.0f, L) * docWeight;
                }

                float whiteKnee = smoothstep(75.0f, 94.0f, L);
                float L_out = L + (100.0f - L) * whiteKnee * 0.96f * docWeight;
                float darkKnee = 1.0f - smoothstep(10.0f, 64.0f, L);
                L_out -= darkKnee * 13.0f * docWeight;

                float chroma = std::hypot(a, b);
                float paperNeutral = whiteKnee * (1.0f - smoothstep(8.0f, 18.0f, chroma));
                float chromaGain = (1.0f - paperNeutral * 0.90f * docWeight) *
                                   (1.0f + 0.25f * smoothstep(10.0f, 26.0f, chroma) * docWeight);
                uint8_t r8, g8, b8;
                labToRgb(clampf(L_out, 0.0f, 100.0f), a * chromaGain, b * chromaGain, r8, g8, b8);
                finalizePixel(sp[0], sp[1], sp[2], r8, g8, b8, intensity, contrast, brightness, dRow + x * 4);
            } else {
                // 6: WHITEBOARD — global white-point + DoG marker pop when deshadow OFF;
                // Water-Filling glare/shadow removal + marker pop when deshadow ON.
                // nr/ng/nb == clampf(sp * (254 / b*), 0, 255), computed once by fillLumaRow for this row.
                float nr = rowCur->nr[x];
                float ng = rowCur->ng[x];
                float nb = rowCur->nb[x];

                int xm = std::max(0, x - 1), xp = std::min(W - 1, x + 1);
                float localMean = (rowLumaPrev[xm] + rowLumaPrev[x] + rowLumaPrev[xp] +
                                   rowLumaCur[xm]  + rowLumaCur[x]  + rowLumaCur[xp]  +
                                   rowLumaNext[xm] + rowLumaNext[x] + rowLumaNext[xp]) * (1.0f / 9.0f);
                float strokeDip = std::max(0.0f, localMean - rowLumaCur[x]);

                float L, a, b;
                rgbToLab(clampu8(nr), clampu8(ng), clampu8(nb), L, a, b);
                float chroma = std::hypot(a, b);
                float isBoard = smoothstep(74.0f, 92.0f, L) * (1.0f - smoothstep(9.0f, 20.0f, chroma));
                float L_out = L + (100.0f - L) * isBoard * 0.96f;
                L_out -= strokeDip * 0.45f;
                if (chroma > 10.0f || L < 75.0f) {
                    L_out -= (1.0f - smoothstep(20.0f, 82.0f, L)) * 16.0f;
                }
                float markerGain = (1.0f - isBoard * 0.95f) * 1.38f;
                uint8_t r8, g8, b8;
                labToRgb(clampf(L_out, 0.0f, 100.0f), a * markerGain, b * markerGain, r8, g8, b8);
                finalizePixel(sp[0], sp[1], sp[2], r8, g8, b8, intensity, contrast, brightness, dRow + x * 4);
            }
        }

        if (useSharpen) {
            NormRow* recycled = rowPrev;
            rowPrev = rowCur;
            rowCur = rowNext;
            rowNext = recycled;
        }
    }
    });

    return true;
}

} // namespace yaps
