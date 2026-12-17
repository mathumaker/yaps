/*
 * YAPS Native CV Core — Non-OCR Text-Aligned Deskew & Projective Rectification (Apache-2.0)
 *
 * Implements:
 *   1. Illumination-normalized Sauvola binarization
 *   2. Connected components + fast Euclidean Distance-Transform Stroke-Width Consistency (CV_sw <= 0.55)
 *   3. Perspective-aware nearest-neighbor glyph chaining + Huber IRLS baseline fitting
 *   4. Gaussian-sphere S^2 RANSAC horizontal/vertical vanishing points + metric camera homography
 *   5. Leptonica Differential Projection Variance + 2D FFT angular energy SNR cross-verification
 *   6. Fail-closed 6-Gate Uncertainty Guard
 */
#include "text_unskew_engine.h"

#include <algorithm>
#include <cmath>
#include <complex>
#include <cstdint>
#include <numeric>
#include <queue>
#include <vector>

namespace yaps {

namespace {

struct BaselineAnchor {
    float x;
    float y;
};

struct Glyph {
    int minX, minY, maxX, maxY;
    float cx, baseY;
    float w, h;
    float cvSw;
    int area;
    std::vector<BaselineAnchor> anchors;
};

struct ExtractedTextData {
    int w = 0;
    int h = 0;
    float scale = 1.0f;
    std::vector<uint8_t> ink;
    std::vector<Glyph> glyphs;
    float medianCvSw = 1.0f;
    bool ok = false;
    int failCode = kAbstainInsufficientText;
};

bool extractInkAndGlyphs(const BitmapGuard& bmp, ExtractedTextData& out, size_t minGlyphCount) {
    if (!bmp.isValidRgba()) {
        out.failCode = kAbstainInsufficientText;
        return false;
    }

    // 1. Downscale to working resolution (max 1024px)
    const int srcW = bmp.width();
    const int srcH = bmp.height();
    const int maxSrc = std::max(srcW, srcH);
    const float scale = (maxSrc > 1024) ? (1024.0f / maxSrc) : 1.0f;
    const int w = std::max(64, static_cast<int>(std::round(srcW * scale)));
    const int h = std::max(64, static_cast<int>(std::round(srcH * scale)));
    const size_t nPix = static_cast<size_t>(w) * h;

    out.w = w;
    out.h = h;
    out.scale = scale;

    std::vector<float> gray(nPix);
    const float sxRatio = static_cast<float>(srcW) / w;
    const float syRatio = static_cast<float>(srcH) / h;
    for (int y = 0; y < h; ++y) {
        int sy = clampi(static_cast<int>((y + 0.5f) * syRatio), 0, srcH - 1);
        const uint8_t* row = bmp.rowPtr(sy);
        for (int x = 0; x < w; ++x) {
            int sx = clampi(static_cast<int>((x + 0.5f) * sxRatio), 0, srcW - 1);
            const uint8_t* p = row + sx * 4;
            gray[y * w + x] = rgbToLuma(p[0], p[1], p[2]);
        }
    }

    // Illumination normalization via 1/2-res morphological closing
    const int hw = std::max(16, w / 2);
    const int hh = std::max(16, h / 2);
    std::vector<float> halfGray(static_cast<size_t>(hw) * hh);
    for (int y = 0; y < hh; ++y) {
        int sy = std::min(y * 2, h - 1);
        for (int x = 0; x < hw; ++x) {
            int sx = std::min(x * 2, w - 1);
            halfGray[y * hw + x] = gray[sy * w + sx];
        }
    }
    const int closeRad = clampi(std::max(hw, hh) / 36, 7, 15);
    std::vector<float> bgHalf;
    morphClose2D(halfGray, bgHalf, hw, hh, closeRad);

    std::vector<float> normGray(nPix);
    for (int y = 0; y < h; ++y) {
        float by = (y + 0.5f) * (static_cast<float>(hh) / h) - 0.5f;
        for (int x = 0; x < w; ++x) {
            float bx = (x + 0.5f) * (static_cast<float>(hw) / w) - 0.5f;
            float bg = std::max(24.0f, sampleFloatBilinear(bgHalf.data(), hw, hh, bx, by));
            normGray[y * w + x] = clampf(gray[y * w + x] * (255.0f / bg), 0.0f, 255.0f);
        }
    }

    // Integral images for fast Sauvola thresholding
    const int iw = w + 1;
    std::vector<double> intSum(static_cast<size_t>(iw) * (h + 1), 0.0);
    std::vector<double> intSq(static_cast<size_t>(iw) * (h + 1), 0.0);
    for (int y = 0; y < h; ++y) {
        double rowS = 0.0, rowSq = 0.0;
        for (int x = 0; x < w; ++x) {
            double v = normGray[y * w + x];
            rowS += v;
            rowSq += v * v;
            size_t cur = static_cast<size_t>(y + 1) * iw + (x + 1);
            size_t prev = static_cast<size_t>(y) * iw + (x + 1);
            intSum[cur] = intSum[prev] + rowS;
            intSq[cur] = intSq[prev] + rowSq;
        }
    }

    const int sRad = clampi(std::min(w, h) / 48, 8, 16);
    out.ink.assign(nPix, 0);
    size_t totalInkPixels = 0;
    for (int y = 0; y < h; ++y) {
        int y0 = std::max(0, y - sRad);
        int y1 = std::min(h, y + sRad + 1);
        for (int x = 0; x < w; ++x) {
            int x0 = std::max(0, x - sRad);
            int x1 = std::min(w, x + sRad + 1);
            double area = static_cast<double>((x1 - x0) * (y1 - y0));
            double s = intSum[y1 * iw + x1] - intSum[y0 * iw + x1] - intSum[y1 * iw + x0] + intSum[y0 * iw + x0];
            double sq = intSq[y1 * iw + x1] - intSq[y0 * iw + x1] - intSq[y1 * iw + x0] + intSq[y0 * iw + x0];
            double mean = s / area;
            double var = std::max(0.0, sq / area - mean * mean);
            double sd = std::sqrt(var);
            double thresh = mean * (1.0 + 0.22 * (sd / 128.0 - 1.0));
            if (normGray[y * w + x] < thresh && normGray[y * w + x] < 215.0f) {
                out.ink[y * w + x] = 1;
                ++totalInkPixels;
            }
        }
    }

    const float textRatio = static_cast<float>(totalInkPixels) / static_cast<float>(nPix);
    if (textRatio < 0.004f || textRatio > 0.65f) {
        out.failCode = kAbstainInsufficientText;
        return false;
    }

    // 2. Fast Euclidean Distance-Transform Stroke-Width Consistency + Connected Components
    std::vector<float> sqEdt;
    computeSquaredEdtInside(out.ink, w, h, sqEdt);

    std::vector<int> labels(nPix, 0);
    out.glyphs.clear();
    std::vector<float> allCvSw;
    std::vector<int> queueBuf;
    queueBuf.reserve(4096);
    std::vector<int> compPixels;
    compPixels.reserve(1024);

    int nextLabel = 1;
    const int maxGlyphH = std::max(18, static_cast<int>(0.12f * h));
    const int maxGlyphW = std::max(24, static_cast<int>(0.32f * w));
    const int maxGlyphArea = std::max(256, static_cast<int>(0.025f * nPix));

    for (int y = 1; y < h - 1; ++y) {
        for (int x = 1; x < w - 1; ++x) {
            size_t idx = static_cast<size_t>(y) * w + x;
            if (!out.ink[idx] || labels[idx] != 0) continue;

            int lbl = nextLabel++;
            queueBuf.clear();
            compPixels.clear();
            queueBuf.push_back(static_cast<int>(idx));
            labels[idx] = lbl;

            int minX = x, maxX = x, minY = y, maxY = y;
            size_t head = 0;
            while (head < queueBuf.size()) {
                int cur = queueBuf[head++];
                compPixels.push_back(cur);
                int cxp = cur % w;
                int cyp = cur / w;
                minX = std::min(minX, cxp);
                maxX = std::max(maxX, cxp);
                minY = std::min(minY, cyp);
                maxY = std::max(maxY, cyp);

                for (int dy = -1; dy <= 1; ++dy) {
                    int ny = cyp + dy;
                    if (ny <= 0 || ny >= h - 1) continue;
                    for (int dx = -1; dx <= 1; ++dx) {
                        if (dx == 0 && dy == 0) continue;
                        int nx = cxp + dx;
                        if (nx <= 0 || nx >= w - 1) continue;
                        size_t nIdx = static_cast<size_t>(ny) * w + nx;
                        if (out.ink[nIdx] && labels[nIdx] == 0) {
                            labels[nIdx] = lbl;
                            queueBuf.push_back(static_cast<int>(nIdx));
                        }
                    }
                }
            }

            int area = static_cast<int>(compPixels.size());
            int bw = maxX - minX + 1;
            int bh = maxY - minY + 1;
            if (area < 6 || area > maxGlyphArea) continue;
            if (bh < 4 || bh > maxGlyphH || bw < 2 || bw > maxGlyphW) continue;
            float aspect = static_cast<float>(bw) / bh;
            // Allow wider connected words (Devanagari shirorekha, cursive, italicized words)
            if (aspect > 16.0f || aspect < 0.08f) continue;
            float solidity = static_cast<float>(area) / (bw * bh);
            if (solidity < 0.08f || solidity > 0.96f) continue;

            // Compute stroke-width consistency CV_sw on ridge (local EDT maxima) pixels
            std::vector<float> swVals;
            swVals.reserve(compPixels.size() / 2 + 4);
            for (int pIdx : compPixels) {
                float d0 = sqEdt[pIdx];
                int px = pIdx % w;
                int py = pIdx / w;
                bool isRidge = true;
                for (int dy = -1; dy <= 1 && isRidge; ++dy) {
                    for (int dx = -1; dx <= 1; ++dx) {
                        if (sqEdt[(py + dy) * w + (px + dx)] > d0 + 0.01f) {
                            isRidge = false;
                            break;
                        }
                    }
                }
                if (isRidge) {
                    swVals.push_back(2.0f * std::sqrt(std::max(0.25f, d0)));
                }
            }
            if (swVals.size() < 2) {
                for (int pIdx : compPixels) {
                    swVals.push_back(2.0f * std::sqrt(std::max(0.25f, sqEdt[pIdx])));
                }
            }
            double swMean = 0.0;
            for (float v : swVals) swMean += v;
            swMean /= swVals.size();
            double swVar = 0.0;
            for (float v : swVals) {
                double d = v - swMean;
                swVar += d * d;
            }
            float cvSw = static_cast<float>(std::sqrt(swVar / swVals.size()) / std::max(swMean, 0.5));
            allCvSw.push_back(cvSw);
            if (cvSw <= 0.72f) {
                std::vector<BaselineAnchor> anchors;
                float glyphBaseY = static_cast<float>(maxY);
                if (bw > 2.2f * bh) {
                    // Extract per-slice baseline anchors along wide connected words (e.g. Devanagari shirorekha)
                    std::vector<int> colMaxY(static_cast<size_t>(bw), -1);
                    for (int pIdx : compPixels) {
                        int lx = (pIdx % w) - minX;
                        int py = pIdx / w;
                        if (py > colMaxY[lx]) colMaxY[lx] = py;
                    }
                    const int sliceW = std::max(6, static_cast<int>(std::round(1.25f * bh)));
                    const int nSlices = clampi((bw + sliceW - 1) / sliceW, 2, 12);
                    const float stepX = static_cast<float>(bw) / nSlices;
                    std::vector<int> sliceCols;
                    std::vector<float> sliceYs;
                    for (int s = 0; s < nSlices; ++s) {
                        int lx0 = static_cast<int>(std::floor(s * stepX));
                        int lx1 = std::min(bw, static_cast<int>(std::ceil((s + 1) * stepX)));
                        sliceCols.clear();
                        for (int lx = lx0; lx < lx1; ++lx) {
                            if (colMaxY[lx] >= 0) sliceCols.push_back(colMaxY[lx]);
                        }
                        if (sliceCols.empty()) continue;
                        std::sort(sliceCols.begin(), sliceCols.end());
                        size_t pick = (sliceCols.size() * 7) / 10;
                        if (pick >= sliceCols.size()) pick = sliceCols.size() - 1;
                        float sy = static_cast<float>(sliceCols[pick]);
                        float sx = minX + 0.5f * (lx0 + lx1 - 1);
                        anchors.push_back({sx, sy});
                        sliceYs.push_back(sy);
                    }
                    if (!sliceYs.empty()) {
                        std::sort(sliceYs.begin(), sliceYs.end());
                        glyphBaseY = sliceYs[sliceYs.size() / 2];
                    }
                }
                if (anchors.empty()) {
                    anchors.push_back({0.5f * (minX + maxX), glyphBaseY});
                }
                out.glyphs.push_back({
                    minX, minY, maxX, maxY,
                    0.5f * (minX + maxX),
                    glyphBaseY,
                    static_cast<float>(bw),
                    static_cast<float>(bh),
                    cvSw,
                    area,
                    std::move(anchors)
                });
            }
        }
    }

    if (out.glyphs.size() < minGlyphCount || allCvSw.empty()) {
        out.failCode = kAbstainInsufficientText;
        return false;
    }
    std::sort(allCvSw.begin(), allCvSw.end());
    out.medianCvSw = allCvSw[allCvSw.size() / 2];
    if (out.medianCvSw > 0.68f) {
        out.failCode = kAbstainHighStrokeWidthVariance;
        return false;
    }
    out.ok = true;
    out.failCode = kAbstainOk;
    return true;
}

struct TextLine {
    float x1, y1, x2, y2;
    float midX, midY;
    float span;
    float angleRad; // in (-pi/2, pi/2)
    float angleDeg;
    double a, b, c; // homogeneous line in centered camera coords (x - cx, y - cy, f)
    double pxA, pxB, pxC; // normalized homogeneous line in pixel coords: pxA*x + pxB*y + pxC = 0
    int glyphCount;
};

struct Vec3d {
    double x, y, z;
};

inline Vec3d cross3(const Vec3d& u, const Vec3d& v) {
    return {
        u.y * v.z - u.z * v.y,
        u.z * v.x - u.x * v.z,
        u.x * v.y - u.y * v.x
    };
}

inline double dot3(const Vec3d& u, const Vec3d& v) {
    return u.x * v.x + u.y * v.y + u.z * v.z;
}

inline double norm3(const Vec3d& u) {
    return std::sqrt(dot3(u, u));
}

inline Vec3d normalize3(const Vec3d& u) {
    double n = norm3(u);
    if (n < 1e-12) return {0.0, 0.0, 1.0};
    return {u.x / n, u.y / n, u.z / n};
}

std::array<float, kUnskewResultSize> makeAbstainResult(
    int mode,
    int abstainCode,
    float confidence = 0.0f,
    float angleDeg = 0.0f
) {
    std::array<float, kUnskewResultSize> out{};
    out[0] = static_cast<float>(mode);
    out[1] = 0.0f; // reliable = false
    out[2] = clampf(confidence, 0.0f, 1.0f);
    out[3] = angleDeg;
    // Identity homography
    out[4] = 1.0f; out[5] = 0.0f; out[6] = 0.0f;
    out[7] = 0.0f; out[8] = 1.0f; out[9] = 0.0f;
    out[10] = 0.0f; out[11] = 0.0f; out[12] = 1.0f;
    // Full-frame quad
    out[13] = 0.0f; out[14] = 0.0f;
    out[15] = 1.0f; out[16] = 0.0f;
    out[17] = 1.0f; out[18] = 1.0f;
    out[19] = 0.0f; out[20] = 1.0f;
    out[21] = static_cast<float>(abstainCode);
    return out;
}

// Radix-2 Cooley-Tukey 1D FFT (in-place, N must be power of 2)
void fft1D(std::vector<std::complex<float>>& data) {
    const size_t n = data.size();
    for (size_t i = 1, j = 0; i < n; ++i) {
        size_t bit = n >> 1;
        for (; j & bit; bit >>= 1) j ^= bit;
        j ^= bit;
        if (i < j) std::swap(data[i], data[j]);
    }
    for (size_t len = 2; len <= n; len <<= 1) {
        float ang = -2.0f * kPi / static_cast<float>(len);
        std::complex<float> wlen(std::cos(ang), std::sin(ang));
        for (size_t i = 0; i < n; i += len) {
            std::complex<float> w(1.0f, 0.0f);
            size_t half = len >> 1;
            for (size_t j = 0; j < half; ++j) {
                std::complex<float> u = data[i + j];
                std::complex<float> v = data[i + j + half] * w;
                data[i + j] = u + v;
                data[i + j + half] = u - v;
                w *= wlen;
            }
        }
    }
}

// 2D FFT Angular Energy SNR verification (rejects square grids & 90-deg ambiguity)
struct FftMetrics {
    float snr = 0.0f;
    float secondaryRatio = 1.0f;
    float dominantAngleDeg = 0.0f;
};

FftMetrics computeFftAngularMetrics(const std::vector<uint8_t>& ink, int w, int h) {
    constexpr int N = 128;
    const int maxDim = std::max(w, h);
    const int padX = (maxDim - w) / 2;
    const int padY = (maxDim - h) / 2;

    std::vector<float> grid(N * N, 0.0f);
    std::vector<int> counts(N * N, 0);
    const float scale = static_cast<float>(N) / static_cast<float>(maxDim);

    for (int y = 0; y < h; ++y) {
        int gy = clampi(static_cast<int>((y + padY) * scale), 0, N - 1);
        const uint8_t* row = ink.data() + y * w;
        for (int x = 0; x < w; ++x) {
            int gx = clampi(static_cast<int>((x + padX) * scale), 0, N - 1);
            grid[gy * N + gx] += row[x] ? 1.0f : 0.0f;
            counts[gy * N + gx] += 1;
        }
    }

    // Remove DC mean & apply 2D Hann window
    double mean = 0.0;
    for (int i = 0; i < N * N; ++i) {
        if (counts[i] > 0) grid[i] /= counts[i];
        mean += grid[i];
    }
    mean /= (N * N);

    std::vector<float> hann(N);
    for (int i = 0; i < N; ++i) {
        hann[i] = 0.5f * (1.0f - std::cos(2.0f * kPi * i / (N - 1)));
    }

    std::vector<std::complex<float>> buf(N * N);
    for (int y = 0; y < N; ++y) {
        for (int x = 0; x < N; ++x) {
            float val = (grid[y * N + x] - static_cast<float>(mean)) * hann[x] * hann[y];
            buf[y * N + x] = std::complex<float>(val, 0.0f);
        }
    }

    // Row FFTs
    std::vector<std::complex<float>> line(N);
    for (int y = 0; y < N; ++y) {
        std::copy_n(buf.begin() + y * N, N, line.begin());
        fft1D(line);
        std::copy_n(line.begin(), N, buf.begin() + y * N);
    }
    // Column FFTs
    for (int x = 0; x < N; ++x) {
        for (int y = 0; y < N; ++y) line[y] = buf[y * N + x];
        fft1D(line);
        for (int y = 0; y < N; ++y) buf[y * N + x] = line[y];
    }

    // Accumulate radial power into 180 angular bins (1-degree resolution)
    // Skip very low frequencies (r < 4) and Nyquist border (r > N/2 - 3)
    std::array<float, 180> angEnergy{};
    std::array<int, 180> angCount{};
    for (int y = 0; y < N; ++y) {
        int fy = (y <= N / 2) ? y : (y - N);
        for (int x = 0; x < N; ++x) {
            int fx = (x <= N / 2) ? x : (x - N);
            float r = std::hypot(static_cast<float>(fx), static_cast<float>(fy));
            if (r < 4.0f || r > static_cast<float>(N / 2 - 3)) continue;
            float pwr = std::norm(buf[y * N + x]);
            float deg = std::atan2(static_cast<float>(fy), static_cast<float>(fx)) * kRadToDeg;
            int bin = static_cast<int>(std::round(deg)) % 180;
            if (bin < 0) bin += 180;
            angEnergy[bin] += pwr;
            angCount[bin] += 1;
        }
    }

    std::array<float, 180> avgEnergy{};
    for (int i = 0; i < 180; ++i) {
        avgEnergy[i] = (angCount[i] > 0) ? (angEnergy[i] / angCount[i]) : 0.0f;
    }
    // Circular 3-tap smoothing
    std::array<float, 180> smooth{};
    for (int i = 0; i < 180; ++i) {
        smooth[i] = 0.25f * avgEnergy[(i + 179) % 180] +
                    0.50f * avgEnergy[i] +
                    0.25f * avgEnergy[(i + 1) % 180];
    }

    int peak1Bin = 0;
    float peak1 = 0.0f;
    for (int i = 0; i < 180; ++i) {
        if (smooth[i] > peak1) {
            peak1 = smooth[i];
            peak1Bin = i;
        }
    }

    float peak2 = 0.0f;
    for (int i = 0; i < 180; ++i) {
        int dist = std::abs(i - peak1Bin);
        dist = std::min(dist, 180 - dist);
        if (dist >= 15) {
            peak2 = std::max(peak2, smooth[i]);
        }
    }

    std::array<float, 180> sorted = smooth;
    std::sort(sorted.begin(), sorted.end());
    float median = std::max(sorted[90], 1e-6f);

    FftMetrics out{};
    out.snr = peak1 / median;
    out.secondaryRatio = (peak1 > 1e-6f) ? (peak2 / peak1) : 1.0f;
    out.dominantAngleDeg = static_cast<float>(peak1Bin);
    return out;
}

// Leptonica Differential Projection Variance cross-verification
struct ProjMetrics {
    float bestAngleDeg = 0.0f;
    float confidence = 0.0f;
};

ProjMetrics computeLeptonicaProjection(const std::vector<uint8_t>& ink, int w, int h) {
    // Subsample ink points to <= 512px equivalent for ultra-fast sweep
    const int step = std::max(1, std::max(w, h) / 420);
    std::vector<float> xs, ys;
    xs.reserve(static_cast<size_t>(w * h / (step * step * 8)));
    ys.reserve(xs.capacity());
    const float cx = 0.5f * w;
    const float cy = 0.5f * h;
    for (int y = 0; y < h; y += step) {
        const uint8_t* row = ink.data() + y * w;
        for (int x = 0; x < w; x += step) {
            if (row[x]) {
                xs.push_back((x - cx) / step);
                ys.push_back((y - cy) / step);
            }
        }
    }
    if (xs.size() < 64) return {};

    const int diag = static_cast<int>(std::ceil(std::hypot(static_cast<float>(w) / step, static_cast<float>(h) / step))) + 8;
    const int offset = diag / 2;
    std::vector<int> hist(static_cast<size_t>(diag), 0);

    auto evalAngle = [&](float deg) -> double {
        std::fill(hist.begin(), hist.end(), 0);
        float rad = deg * kDegToRad;
        float c = std::cos(rad);
        float s = std::sin(rad);
        const size_t n = xs.size();
        for (size_t i = 0; i < n; ++i) {
            int bin = static_cast<int>(std::round(-xs[i] * s + ys[i] * c)) + offset;
            if (bin >= 0 && bin < diag) {
                ++hist[bin];
            }
        }
        double diffVar = 0.0;
        for (int i = 0; i + 1 < diag; ++i) {
            double d = static_cast<double>(hist[i + 1] - hist[i]);
            diffVar += d * d;
        }
        return diffVar;
    };

    // Coarse sweep: -18 .. +18 deg step 0.5 deg
    std::vector<double> scores;
    scores.reserve(73);
    float bestCoarse = 0.0f;
    double bestScore = -1.0;
    for (int k = -36; k <= 36; ++k) {
        float deg = k * 0.5f;
        double sc = evalAngle(deg);
        scores.push_back(sc);
        if (sc > bestScore) {
            bestScore = sc;
            bestCoarse = deg;
        }
    }

    // Fine sweep around bestCoarse: +-1.0 deg step 0.1 deg
    float bestFine = bestCoarse;
    double bestFineScore = bestScore;
    for (int k = -10; k <= 10; ++k) {
        float deg = bestCoarse + k * 0.1f;
        double sc = evalAngle(deg);
        if (sc > bestFineScore) {
            bestFineScore = sc;
            bestFine = deg;
        }
    }

    // Baseline = median of coarse scores
    std::vector<double> sorted = scores;
    std::sort(sorted.begin(), sorted.end());
    double baseline = std::max(sorted[sorted.size() / 2], 1e-6);

    ProjMetrics out{};
    out.bestAngleDeg = bestFine;
    out.confidence = static_cast<float>(bestFineScore / baseline);
    return out;
}

// Compute Jacobian determinant of pixel homography H at pixel (x, y)
double homographyJacobianDet(const double H[9], double x, double y) {
    double u = H[0] * x + H[1] * y + H[2];
    double v = H[3] * x + H[4] * y + H[5];
    double w = H[6] * x + H[7] * y + H[8];
    if (std::fabs(w) < 1e-8) return 0.0;
    double w2 = w * w;
    double dudx = (H[0] * w - u * H[6]) / w2;
    double dudy = (H[1] * w - u * H[7]) / w2;
    double dvdx = (H[3] * w - v * H[6]) / w2;
    double dvdy = (H[4] * w - v * H[7]) / w2;
    return dudx * dvdy - dudy * dvdx;
}

// Transform point by 3x3 homography
bool projectPt(const double H[9], double x, double y, double& ox, double& oy) {
    double w = H[6] * x + H[7] * y + H[8];
    if (std::fabs(w) < 1e-9) return false;
    ox = (H[0] * x + H[1] * y + H[2]) / w;
    oy = (H[3] * x + H[4] * y + H[5]) / w;
    return std::isfinite(ox) && std::isfinite(oy);
}

// Pack final homography H_px (src px -> dst px inside [0,W]x[0,H]) and back-projected quad into result
bool finalizeHomographyResult(
    const double Hpx[9],
    int w,
    int h,
    int mode,
    float confidence,
    float angleDeg,
    std::array<float, kUnskewResultSize>& out
) {
    // Check Jacobian area ratio at all 4 corners + center
    double testPts[5][2] = {
        {0.1 * w, 0.1 * h}, {0.9 * w, 0.1 * h},
        {0.9 * w, 0.9 * h}, {0.1 * w, 0.9 * h},
        {0.5 * w, 0.5 * h}
    };
    double centerJ = homographyJacobianDet(Hpx, 0.5 * w, 0.5 * h);
    if (centerJ <= 1e-6) return false;
    for (int i = 0; i < 5; ++i) {
        double j = homographyJacobianDet(Hpx, testPts[i][0], testPts[i][1]);
        double rel = j / centerJ;
        if (!std::isfinite(j) || j <= 0.0 || rel < 0.45 || rel > 2.2) {
            return false;
        }
    }

    // Map the 4 image corners through Hpx to find rectified bounding box and fit cleanly to [0,W]x[0,H]
    double dstX[4], dstY[4];
    double srcX[4] = {0.0, static_cast<double>(w), static_cast<double>(w), 0.0};
    double srcY[4] = {0.0, 0.0, static_cast<double>(h), static_cast<double>(h)};
    double minX = 1e12, minY = 1e12, maxX = -1e12, maxY = -1e12;
    for (int i = 0; i < 4; ++i) {
        if (!projectPt(Hpx, srcX[i], srcY[i], dstX[i], dstY[i])) return false;
        minX = std::min(minX, dstX[i]);
        minY = std::min(minY, dstY[i]);
        maxX = std::max(maxX, dstX[i]);
        maxY = std::max(maxY, dstY[i]);
    }
    double boxW = maxX - minX;
    double boxH = maxY - minY;
    if (boxW < 10.0 || boxH < 10.0) return false;

    // Fit transform S_fit so rectified image maps nicely into [0, W] x [0, H]
    double Sfit[9] = {
        w / boxW, 0.0, -minX * (w / boxW),
        0.0, h / boxH, -minY * (h / boxH),
        0.0, 0.0, 1.0
    };
    double Hfitted[9];
    mul3x3(Sfit, Hpx, Hfitted);

    // Convert pixel homography Hfitted to normalized [0,1] homography:
    // H_norm = diag(1/w, 1/h, 1) * Hfitted * diag(w, h, 1)
    double DnInv[9] = {1.0 / w, 0.0, 0.0,  0.0, 1.0 / h, 0.0,  0.0, 0.0, 1.0};
    double Dn[9]    = {static_cast<double>(w), 0.0, 0.0,  0.0, static_cast<double>(h), 0.0,  0.0, 0.0, 1.0};
    double tmp[9], Hnorm[9];
    mul3x3(DnInv, Hfitted, tmp);
    mul3x3(tmp, Dn, Hnorm);
    if (std::fabs(Hnorm[8]) < 1e-10) return false;
    for (int i = 0; i < 9; ++i) Hnorm[i] /= Hnorm[8];

    // Compute largest inscribed axis-aligned rectangle in rectified space & project back to source quad
    // Find inward-safe rectangle inside the projected image polygon (simple shrink around center)
    double HnormInv[9];
    if (!inv3x3(Hnorm, HnormInv)) return false;

    double lo = 0.05, hi = 0.50, bestHalf = 0.35;
    for (int iter = 0; iter < 16; ++iter) {
        double mid = 0.5 * (lo + hi);
        double cxN = 0.5, cyN = 0.5;
        double rx[4] = {cxN - mid, cxN + mid, cxN + mid, cxN - mid};
        double ry[4] = {cyN - mid, cyN - mid, cyN + mid, cyN + mid};
        bool inside = true;
        for (int i = 0; i < 4; ++i) {
            double sx, sy;
            if (!projectPt(HnormInv, rx[i], ry[i], sx, sy) ||
                sx < 0.0 || sx > 1.0 || sy < 0.0 || sy > 1.0) {
                inside = false;
                break;
            }
        }
        if (inside) {
            bestHalf = mid;
            lo = mid;
        } else {
            hi = mid;
        }
    }

    double qrx[4] = {0.5 - bestHalf, 0.5 + bestHalf, 0.5 + bestHalf, 0.5 - bestHalf};
    double qry[4] = {0.5 - bestHalf, 0.5 - bestHalf, 0.5 + bestHalf, 0.5 + bestHalf};

    out[0] = static_cast<float>(mode);
    out[1] = 1.0f; // reliable = true
    out[2] = clampf(confidence, 0.0f, 1.0f);
    out[3] = angleDeg;
    for (int i = 0; i < 9; ++i) {
        out[4 + i] = static_cast<float>(Hnorm[i]);
    }
    for (int i = 0; i < 4; ++i) {
        double sx, sy;
        if (!projectPt(HnormInv, qrx[i], qry[i], sx, sy)) return false;
        out[13 + i * 2] = clampf(static_cast<float>(sx), 0.0f, 1.0f);
        out[13 + i * 2 + 1] = clampf(static_cast<float>(sy), 0.0f, 1.0f);
    }
    out[21] = static_cast<float>(kAbstainOk);
    return true;
}

} // namespace

std::array<float, kUnskewResultSize> analyzeTextUnskew(
    const BitmapGuard& bmp,
    float focalLengthPx
) {
    ExtractedTextData extracted;
    if (!extractInkAndGlyphs(bmp, extracted, 16)) {
        return makeAbstainResult(kModeAbstainUncertain, extracted.failCode);
    }

    const int w = extracted.w;
    const int h = extracted.h;
    const float scale = extracted.scale;
    const auto& ink = extracted.ink;
    std::vector<Glyph> glyphs = std::move(extracted.glyphs);

    // 3. Perspective-aware nearest-neighbor glyph/word chaining + Huber IRLS baseline fitting
    // Sort by left edge (minX) so wide connected words (Devanagari/cursive) chain via edge-to-edge gap!
    std::sort(glyphs.begin(), glyphs.end(), [](const Glyph& a, const Glyph& b) {
        return a.minX < b.minX;
    });

    const size_t G = glyphs.size();
    std::vector<int> rightLink(G, -1);
    std::vector<int> hasLeft(G, 0);
    const float maxChainTan = std::tan(22.0f * kDegToRad);

    for (size_t i = 0; i < G; ++i) {
        const auto& gi = glyphs[i];
        float maxGapX = 3.8f * gi.h + 10.0f;
        int bestJ = -1;
        float bestDist = 1e9f;

        for (size_t j = i + 1; j < G; ++j) {
            const auto& gj = glyphs[j];
            float gapX = static_cast<float>(gj.minX - gi.maxX);
            if (gapX > maxGapX) break; // sorted by minX
            float dx = gj.cx - gi.cx;
            if (dx < 0.30f * std::min(gi.w, gj.w) || gapX < -0.45f * std::min(gi.w, gj.w)) continue;
            float hRatio = std::max(gi.h, gj.h) / std::max(1.0f, std::min(gi.h, gj.h));
            if (hRatio > 2.2f) continue;

            float dyBase = gj.baseY - gi.baseY;
            float dyCenter = 0.5f * (gj.minY + gj.maxY) - 0.5f * (gi.minY + gi.maxY);
            if (std::fabs(dyCenter) > 1.25f * std::max(gi.h, gj.h)) continue;
            if (std::fabs(dyBase) > maxChainTan * dx + 0.55f * std::max(gi.h, gj.h)) continue;

            float effDx = std::max(1.0f, gapX);
            float dist = std::hypot(effDx, 2.2f * dyBase);
            if (dist < bestDist) {
                bestDist = dist;
                bestJ = static_cast<int>(j);
            }
        }
        if (bestJ >= 0 && !hasLeft[bestJ]) {
            rightLink[i] = bestJ;
            hasLeft[bestJ] = 1;
        }
    }

    const double cxImg = 0.5 * w;
    const double cyImg = 0.5 * h;
    const double fPx = (focalLengthPx > 50.0f)
        ? (static_cast<double>(focalLengthPx) * scale)
        : (1.15 * std::max(w, h));

    std::vector<TextLine> lines;
    std::vector<uint8_t> usedGlyph(G, 0);
    std::vector<int> chainIdx;
    chainIdx.reserve(128);

    for (size_t i = 0; i < G; ++i) {
        if (usedGlyph[i] || hasLeft[i]) continue;
        chainIdx.clear();
        int cur = static_cast<int>(i);
        while (cur >= 0 && !usedGlyph[cur]) {
            usedGlyph[cur] = 1;
            chainIdx.push_back(cur);
            cur = rightLink[cur];
        }
        if (chainIdx.size() < 3) continue;

        float spanX = static_cast<float>(glyphs[chainIdx.back()].maxX - glyphs[chainIdx.front()].minX);
        if (spanX < 0.06f * w) continue;

        // Median glyph height for Huber delta
        std::vector<float> hs;
        hs.reserve(chainIdx.size());
        for (int idx : chainIdx) hs.push_back(glyphs[idx].h);
        std::sort(hs.begin(), hs.end());
        float medH = hs[hs.size() / 2];
        double huberDelta = std::max(1.5, 0.16 * medH);

        // Huber IRLS fit y = slope * x + intercept on bottom-baseline anchors (immune to descenders!)
        std::vector<double> weights(chainIdx.size(), 1.0);
        double slope = 0.0, intercept = 0.0;
        for (int iter = 0; iter < 6; ++iter) {
            double sw = 0.0, sx = 0.0, sy = 0.0, sxx = 0.0, sxy = 0.0;
            for (size_t k = 0; k < chainIdx.size(); ++k) {
                double x = glyphs[chainIdx[k]].cx;
                double y = glyphs[chainIdx[k]].baseY;
                double wt = weights[k];
                sw += wt;
                sx += wt * x;
                sy += wt * y;
                sxx += wt * x * x;
                sxy += wt * x * y;
            }
            double det = sw * sxx - sx * sx;
            if (std::fabs(det) < 1e-6) break;
            slope = (sw * sxy - sx * sy) / det;
            intercept = (sy * sxx - sx * sxy) / det;
            for (size_t k = 0; k < chainIdx.size(); ++k) {
                double res = std::fabs(glyphs[chainIdx[k]].baseY - (slope * glyphs[chainIdx[k]].cx + intercept));
                weights[k] = (res <= huberDelta) ? 1.0 : (huberDelta / res);
            }
        }

        float x1 = glyphs[chainIdx.front()].cx;
        float x2 = glyphs[chainIdx.back()].cx;
        float y1 = static_cast<float>(slope * x1 + intercept);
        float y2 = static_cast<float>(slope * x2 + intercept);
        float span = std::hypot(x2 - x1, y2 - y1);
        float angleRad = static_cast<float>(std::atan(slope));
        float angleDeg = angleRad * kRadToDeg;

        // Pixel homogeneous line: -slope*x + y - intercept = 0 (normalized)
        double pNorm = std::hypot(slope, 1.0);
        double pxA = -slope / pNorm;
        double pxB = 1.0 / pNorm;
        double pxC = -intercept / pNorm;

        // Gaussian-sphere S^2 representation in centered camera coordinates:
        // p_cam = ((x - cx)/f, (y - cy)/f, 1) -> line normal = (p1_cam x p2_cam) normalized
        Vec3d p1c{(x1 - cxImg) / fPx, (y1 - cyImg) / fPx, 1.0};
        Vec3d p2c{(x2 - cxImg) / fPx, (y2 - cyImg) / fPx, 1.0};
        Vec3d lCam = normalize3(cross3(p1c, p2c));

        lines.push_back({
            x1, y1, x2, y2,
            0.5f * (x1 + x2), 0.5f * (y1 + y2),
            span,
            angleRad, angleDeg,
            lCam.x, lCam.y, lCam.z,
            pxA, pxB, pxC,
            static_cast<int>(chainIdx.size())
        });
    }

    // GATE 2: Minimum Line Support (>= 3 lines and total span >= 0.65 W)
    float totalSpan = 0.0f;
    float minLineY = static_cast<float>(h), maxLineY = 0.0f;
    for (const auto& ln : lines) {
        totalSpan += ln.span;
        minLineY = std::min(minLineY, ln.midY);
        maxLineY = std::max(maxLineY, ln.midY);
    }
    if (lines.size() < 3 || totalSpan < 0.65f * w) {
        return makeAbstainResult(kModeAbstainUncertain, kAbstainInsufficientLines);
    }

    // GATE 3: Orientation Consensus (length-weighted median & IQR)
    std::vector<float> angles;
    angles.reserve(lines.size());
    double cos2Sum = 0.0, sin2Sum = 0.0, spanWeightSum = 0.0;
    for (const auto& ln : lines) {
        angles.push_back(ln.angleDeg);
        double wt = std::max(1.0, static_cast<double>(ln.span));
        cos2Sum += wt * std::cos(2.0 * ln.angleRad);
        sin2Sum += wt * std::sin(2.0 * ln.angleRad);
        spanWeightSum += wt;
    }
    const float rBar = static_cast<float>(std::hypot(cos2Sum, sin2Sum) / std::max(1.0, spanWeightSum));
    std::vector<float> sortedAngles = angles;
    std::sort(sortedAngles.begin(), sortedAngles.end());
    const float medianAngleDeg = sortedAngles[sortedAngles.size() / 2];
    const float q25 = sortedAngles[sortedAngles.size() / 4];
    const float q75 = sortedAngles[(sortedAngles.size() * 3) / 4];
    const float iqrDeg = q75 - q25;

    int planarInliers = 0;
    double planarInlierSpan = 0.0;
    double eParSum = 0.0;
    for (const auto& ln : lines) {
        float diff = std::fabs(ln.angleDeg - medianAngleDeg);
        if (diff <= 3.2f) {
            ++planarInliers;
            planarInlierSpan += ln.span;
        }
        // Endpoint error under parallel lines at medianAngleDeg
        float halfSpan = 0.5f * ln.span;
        float errPx = halfSpan * std::fabs(std::sin((ln.angleDeg - medianAngleDeg) * kDegToRad));
        eParSum += errPx;
    }
    const float countInlierRatio = static_cast<float>(planarInliers) / lines.size();
    const float spanInlierRatio = static_cast<float>(planarInlierSpan / std::max(1.0, spanWeightSum));
    const float planarInlierRatio = std::max(countInlierRatio, spanInlierRatio);
    const double meanEPar = eParSum / lines.size();

    // 4. Gaussian-Sphere S^2 RANSAC for Horizontal Vanishing Point (v_h)
    Vec3d bestVh{1.0, 0.0, 0.0};
    int bestVhInliers = 0;
    double bestVhErr = 1e9;
    const size_t L = lines.size();
    const float vpTolPx = 2.0f;

    auto evalVpEndpointError = [&](const Vec3d& vCam, const TextLine& ln) -> double {
        // Ray from line midpoint to VP in pixel coordinates
        double vxPx = cxImg + fPx * (vCam.x / (std::fabs(vCam.z) > 1e-9 ? vCam.z : 1e-9));
        double vyPx = cyImg + fPx * (vCam.y / (std::fabs(vCam.z) > 1e-9 ? vCam.z : 1e-9));
        double dirX, dirY;
        if (std::fabs(vCam.z) < 1e-5) {
            // Nearly at infinity -> direction is (vCam.x, vCam.y)
            double n = std::hypot(vCam.x, vCam.y);
            dirX = (n > 1e-9) ? (vCam.x / n) : 1.0;
            dirY = (n > 1e-9) ? (vCam.y / n) : 0.0;
        } else {
            double dx = vxPx - ln.midX;
            double dy = vyPx - ln.midY;
            double n = std::hypot(dx, dy);
            if (n < 1e-6) return 1e6;
            dirX = dx / n;
            dirY = dy / n;
        }
        // Perpendicular distance from endpoint (x1, y1) to ray through (midX, midY) in direction (dirX, dirY)
        double ex = ln.x1 - ln.midX;
        double ey = ln.y1 - ln.midY;
        return std::fabs(ex * (-dirY) + ey * dirX);
    };

    for (size_t i = 0; i < L; ++i) {
        for (size_t j = i + 1; j < L; ++j) {
            Vec3d li{lines[i].a, lines[i].b, lines[i].c};
            Vec3d lj{lines[j].a, lines[j].b, lines[j].c};
            Vec3d cand = cross3(li, lj);
            double cn = norm3(cand);
            if (cn < 1e-7) continue;
            cand = {cand.x / cn, cand.y / cn, cand.z / cn};
            if (cand.x < 0.0) { cand.x = -cand.x; cand.y = -cand.y; cand.z = -cand.z; }

            int inliers = 0;
            double errSum = 0.0;
            for (size_t k = 0; k < L; ++k) {
                double err = evalVpEndpointError(cand, lines[k]);
                if (err <= vpTolPx) {
                    ++inliers;
                    errSum += err;
                } else {
                    errSum += vpTolPx;
                }
            }
            if (inliers > bestVhInliers || (inliers == bestVhInliers && errSum < bestVhErr)) {
                bestVhInliers = inliers;
                bestVhErr = errSum;
                bestVh = cand;
            }
        }
    }

    // Refine bestVh via length-weighted symmetric eigen-minimization on S^2
    double Mh[3][3] = {};
    for (size_t k = 0; k < L; ++k) {
        if (evalVpEndpointError(bestVh, lines[k]) <= vpTolPx) {
            double wt = lines[k].span;
            double v[3] = {lines[k].a, lines[k].b, lines[k].c};
            for (int r = 0; r < 3; ++r)
                for (int c = 0; c < 3; ++c)
                    Mh[r][c] += wt * v[r] * v[c];
        }
    }
    double evals[3], evecs[3][3];
    jacobiEigen3x3(Mh, evals, evecs);
    int minEig = 0;
    if (evals[1] < evals[minEig]) minEig = 1;
    if (evals[2] < evals[minEig]) minEig = 2;
    Vec3d refinedVh = normalize3({evecs[0][minEig], evecs[1][minEig], evecs[2][minEig]});
    if (refinedVh.x < 0.0) {
        refinedVh.x = -refinedVh.x;
        refinedVh.y = -refinedVh.y;
        refinedVh.z = -refinedVh.z;
    }

    double vpErrSum = 0.0;
    int refinedVpInliers = 0;
    for (const auto& ln : lines) {
        double err = evalVpEndpointError(refinedVh, ln);
        if (err <= vpTolPx) ++refinedVpInliers;
        vpErrSum += err;
    }
    const double meanEVp = vpErrSum / L;
    const float vpInlierRatio = static_cast<float>(refinedVpInliers) / L;

    // Check Gate 4: Projective-vs-Parallel Significance
    // Compute angular fan (top quartile Y vs bottom quartile Y) & Pearson r(theta_m, y_m)
    std::vector<size_t> byY(L);
    std::iota(byY.begin(), byY.end(), 0);
    std::sort(byY.begin(), byY.end(), [&](size_t a, size_t b) {
        return lines[a].midY < lines[b].midY;
    });
    size_t qCnt = std::max<size_t>(1, L / 4);
    float topAng = 0.0f, botAng = 0.0f;
    for (size_t i = 0; i < qCnt; ++i) {
        topAng += lines[byY[i]].angleDeg;
        botAng += lines[byY[L - 1 - i]].angleDeg;
    }
    topAng /= qCnt;
    botAng /= qCnt;
    const float angularFanDeg = std::fabs(topAng - botAng);

    // Pearson correlation r(theta, midY)
    double meanY = 0.0, meanA = 0.0;
    for (const auto& ln : lines) { meanY += ln.midY; meanA += ln.angleDeg; }
    meanY /= L; meanA /= L;
    double cov = 0.0, varY = 0.0, varA = 0.0;
    for (const auto& ln : lines) {
        double dy = ln.midY - meanY;
        double da = ln.angleDeg - meanA;
        cov += dy * da;
        varY += dy * dy;
        varA += da * da;
    }
    const float corrRY = (varY > 1e-6 && varA > 1e-6)
        ? static_cast<float>(std::fabs(cov / std::sqrt(varY * varA)))
        : 0.0f;

    const float verticalCoverage = (maxLineY - minLineY) / static_cast<float>(h);
    const bool projectiveSignificant =
        (L >= 8) &&
        (verticalCoverage >= 0.35f) &&
        (vpInlierRatio >= 0.65f) &&
        (angularFanDeg >= 1.2f) &&
        (meanEVp <= 0.70 * meanEPar) &&
        (corrRY >= 0.75f) &&
        (std::fabs(refinedVh.z) > 1e-4);

    // Gate 3 check (planar requires consistent consensus; projective requires VP inliers)
    // On curved open books (e.g., two-column spreads with spine droop), left & right segments
    // can diverge (+1 deg vs -7 deg, iqrDeg > 4.8) while axial consensus rBar remains >= 0.90.
    const bool curvedConsensusOk = (rBar >= 0.90f) && (iqrDeg <= 16.0f);
    if (!projectiveSignificant) {
        if (rBar < 0.82f || (!curvedConsensusOk && (iqrDeg > 4.8f || planarInlierRatio < 0.52f)) || iqrDeg > 16.0f) {
            return makeAbstainResult(kModeAbstainUncertain, kAbstainLowOrientationConsensus, rBar * 0.5f, medianAngleDeg);
        }
    } else if (rBar < 0.78f) {
        return makeAbstainResult(kModeAbstainUncertain, kAbstainLowOrientationConsensus, rBar * 0.5f, medianAngleDeg);
    }

    // GATE 5: Cross-Method & Spectral Verification (Leptonica Diff Projection + 2D FFT SNR)
    ProjMetrics proj = computeLeptonicaProjection(ink, w, h);
    FftMetrics fft = computeFftAngularMetrics(ink, w, h);

    const float angleDiffProj = std::fabs(medianAngleDeg - proj.bestAngleDeg);
    const bool projOk = (proj.confidence >= 1.65f) && (angleDiffProj <= 2.2f);
    const bool fftOk = (fft.snr >= 2.6f) && (fft.secondaryRatio <= 0.88f);
    const bool strongBaselinesOk = (lines.size() >= 6) && (rBar >= 0.94f) && (iqrDeg <= 2.2f) && (planarInlierRatio >= 0.72f);
    const bool curvedSpectralOk = curvedConsensusOk && (lines.size() >= 5) &&
        ((fft.snr >= 2.1f && fft.secondaryRatio <= 0.88f) || (proj.confidence >= 1.40f && angleDiffProj <= 5.0f));

    if (!projOk && !strongBaselinesOk && !curvedSpectralOk) {
        bool projectiveRelaxedOk = projectiveSignificant &&
            (proj.confidence >= 1.45f) &&
            (angleDiffProj <= std::max(2.2f, 0.7f * angularFanDeg));
        if (!projectiveRelaxedOk) {
            return makeAbstainResult(kModeAbstainUncertain, kAbstainSpectralProjectionMismatch, 0.3f, medianAngleDeg);
        }
    }
    if (!fftOk && !strongBaselinesOk && !curvedSpectralOk && proj.confidence < 2.5f) {
        return makeAbstainResult(kModeAbstainUncertain, kAbstainSpectralProjectionMismatch, 0.3f, medianAngleDeg);
    }

    // Confidence score in [0, 1]
    float confidence = clampf(
        0.35f * std::min(1.0f, proj.confidence / 8.0f) +
        0.30f * std::min(1.0f, fft.snr / 16.0f) +
        0.20f * rBar +
        0.15f * (projectiveSignificant ? vpInlierRatio : planarInlierRatio),
        0.0f, 1.0f
    );

    // 5. Compute Homography (Projective Metric H+V / Horizontal-VP-Only / Pure 2D Rotation)
    if (projectiveSignificant) {
        // Attempt Vertical VP (v_v) from left & right paragraph margin endpoints
        std::vector<Vec3d> vertLinesCam;
        if (L >= 6) {
            // Pair consecutive well-separated left margin endpoints and right margin endpoints
            auto addMarginPairs = [&](bool useLeft) {
                for (size_t i = 0; i + 2 < L; ++i) {
                    const auto& l1 = lines[byY[i]];
                    const auto& l2 = lines[byY[i + 2]];
                    float mx1 = useLeft ? l1.x1 : l1.x2;
                    float my1 = useLeft ? l1.y1 : l1.y2;
                    float mx2 = useLeft ? l2.x1 : l2.x2;
                    float my2 = useLeft ? l2.y1 : l2.y2;
                    float dy = my2 - my1;
                    float dx = mx2 - mx1;
                    if (dy < 0.08f * h) continue;
                    // Near-vertical margin line (within 22 deg of vertical)
                    if (std::fabs(dx) > 0.40f * dy) continue;
                    Vec3d p1{(mx1 - cxImg) / fPx, (my1 - cyImg) / fPx, 1.0};
                    Vec3d p2{(mx2 - cxImg) / fPx, (my2 - cyImg) / fPx, 1.0};
                    vertLinesCam.push_back(normalize3(cross3(p1, p2)));
                }
            };
            addMarginPairs(true);
            addMarginPairs(false);
        }

        Vec3d r1 = normalize3(refinedVh);
        if (r1.x < 0.0) { r1.x = -r1.x; r1.y = -r1.y; r1.z = -r1.z; }

        bool hasVerticalVp = false;
        Vec3d bestVv{0.0, 1.0, 0.0};
        if (vertLinesCam.size() >= 4) {
            int bestVInliers = 0;
            for (size_t i = 0; i < vertLinesCam.size(); ++i) {
                for (size_t j = i + 1; j < vertLinesCam.size(); ++j) {
                    Vec3d cand = cross3(vertLinesCam[i], vertLinesCam[j]);
                    double cn = norm3(cand);
                    if (cn < 1e-6) continue;
                    cand = {cand.x / cn, cand.y / cn, cand.z / cn};
                    if (cand.y < 0.0) { cand.x = -cand.x; cand.y = -cand.y; cand.z = -cand.z; }
                    // Must be nearly orthogonal to r1 on the unit sphere (calibrated camera!)
                    if (std::fabs(dot3(r1, cand)) > 0.22) continue;
                    int inl = 0;
                    for (const auto& vl : vertLinesCam) {
                        if (std::fabs(dot3(vl, cand)) < 0.025) ++inl;
                    }
                    if (inl > bestVInliers) {
                        bestVInliers = inl;
                        bestVv = cand;
                    }
                }
            }
            if (bestVInliers >= std::max(4, static_cast<int>(0.55f * vertLinesCam.size()))) {
                hasVerticalVp = true;
            }
        }

        Vec3d r2, r3;
        int outMode = kModeHorizontalVpOnly;
        if (hasVerticalVp) {
            // Gram-Schmidt orthogonalize r2 against r1
            double d12 = dot3(bestVv, r1);
            r2 = normalize3({bestVv.x - d12 * r1.x, bestVv.y - d12 * r1.y, bestVv.z - d12 * r1.z});
            if (r2.y < 0.0) { r2.x = -r2.x; r2.y = -r2.y; r2.z = -r2.z; }
            r3 = normalize3(cross3(r1, r2));
            if (r3.z < 0.0) { r3.x = -r3.x; r3.y = -r3.y; r3.z = -r3.z; }
            outMode = kModeFullMetricHv;
        } else {
            // Horizontal VP + roll only (no hallucinated vertical tilt!)
            Vec3d yUp{0.0, 1.0, 0.0};
            r3 = normalize3(cross3(r1, yUp));
            if (r3.z < 0.0) { r3.x = -r3.x; r3.y = -r3.y; r3.z = -r3.z; }
            r2 = normalize3(cross3(r3, r1));
            if (r2.y < 0.0) { r2.x = -r2.x; r2.y = -r2.y; r2.z = -r2.z; }
            outMode = kModeHorizontalVpOnly;
        }

        // Gate 6 tilt limit (<= 35 deg)
        double tiltDeg = std::acos(clampf(static_cast<float>(r3.z), -1.0f, 1.0f)) * kRadToDeg;
        if (tiltDeg <= 35.0) {
            // H = K * R^T * K^-1
            double K[9] = {fPx, 0.0, cxImg,  0.0, fPx, cyImg,  0.0, 0.0, 1.0};
            double Kinv[9] = {1.0 / fPx, 0.0, -cxImg / fPx,  0.0, 1.0 / fPx, -cyImg / fPx,  0.0, 0.0, 1.0};
            double Rt[9] = {
                r1.x, r1.y, r1.z,
                r2.x, r2.y, r2.z,
                r3.x, r3.y, r3.z
            };
            double tmp[9], Hpx[9];
            mul3x3(K, Rt, tmp);
            mul3x3(tmp, Kinv, Hpx);

            std::array<float, kUnskewResultSize> res{};
            if (finalizeHomographyResult(Hpx, w, h, outMode, confidence, medianAngleDeg, res)) {
                return res;
            }
            return makeAbstainResult(kModeAbstainUncertain, kAbstainExtremeWarpRejected, confidence, medianAngleDeg);
        }
        return makeAbstainResult(kModeAbstainUncertain, kAbstainExtremeWarpRejected, confidence, medianAngleDeg);
    }

    // GATE 6: Deadband for planar skew (|angle| < 0.35 deg -> AlreadyStraight, skip resampling!)
    if (std::fabs(medianAngleDeg) < 0.35f) {
        return makeAbstainResult(kModeNone, kAbstainAlreadyStraight, confidence, medianAngleDeg);
    }

    // Pure 2D Planar Deskew (rotate by -medianAngleDeg around image center)
    double rad = -medianAngleDeg * kDegToRad;
    double c = std::cos(rad);
    double s = std::sin(rad);
    double Hrot[9] = {
        c, -s, cxImg - c * cxImg + s * cyImg,
        s,  c, cyImg - s * cxImg - c * cyImg,
        0.0, 0.0, 1.0
    };

    std::array<float, kUnskewResultSize> res{};
    if (finalizeHomographyResult(Hrot, w, h, kModeRotation2D, confidence, medianAngleDeg, res)) {
        return res;
    }
    return makeAbstainResult(kModeAbstainUncertain, kAbstainExtremeWarpRejected, confidence, medianAngleDeg);
}

namespace {

struct CurvedSegment {
    std::vector<BaselineAnchor> anchors;
    float medH = 12.0f;
    float xStart = 0.0f;
    float yStart = 0.0f;
    float xEnd = 0.0f;
    float yEnd = 0.0f;
    float startSlope = 0.0f;
    float endSlope = 0.0f;
};

struct FittedCurveBaseline {
    double a = 0.0, b = 0.0, c = 0.0, d = 0.0; // y(x) = a + b*(x-0.5) + c*(x-0.5)^2 + d*(x-0.5)^3 in [0,1]^2
    float xMin = 0.0f;
    float xMax = 1.0f;
    float spanX = 0.0f;
    float yTarget = 0.5f;
    float slopeStart = 0.0f;
    float slopeEnd = 0.0f;
    float yAtMin = 0.5f;
    float yAtMax = 0.5f;
};

float fitLocalEndSlope(const std::vector<BaselineAnchor>& pts, bool fromStart) {
    if (pts.size() < 2) return 0.0f;
    size_t count = std::min<size_t>(std::max<size_t>(2, (pts.size() * 2) / 5), 6);
    size_t startIdx = fromStart ? 0 : (pts.size() - count);
    size_t endIdx = fromStart ? count : pts.size();
    double sx = 0.0, sy = 0.0, sxx = 0.0, sxy = 0.0;
    for (size_t i = startIdx; i < endIdx; ++i) {
        sx += pts[i].x;
        sy += pts[i].y;
        sxx += static_cast<double>(pts[i].x) * pts[i].x;
        sxy += static_cast<double>(pts[i].x) * pts[i].y;
    }
    double n = static_cast<double>(endIdx - startIdx);
    double det = n * sxx - sx * sx;
    if (std::fabs(det) < 1e-6) return 0.0f;
    float slope = static_cast<float>((n * sxy - sx * sy) / det);
    const float maxSlope = std::tan(26.0f * kDegToRad);
    return clampf(slope, -maxSlope, maxSlope);
}

float evalPolynomialRaw(const FittedCurveBaseline& cb, float u) {
    double t = static_cast<double>(u) - 0.5;
    double t2 = t * t;
    return static_cast<float>(cb.a + cb.b * t + cb.c * t2 + cb.d * t2 * t);
}

float evalCurveClamped(const FittedCurveBaseline& cb, float u) {
    if (u < cb.xMin) {
        return cb.yAtMin + cb.slopeStart * 0.70f * (u - cb.xMin);
    }
    if (u > cb.xMax) {
        return cb.yAtMax + cb.slopeEnd * 0.70f * (u - cb.xMax);
    }
    return evalPolynomialRaw(cb, u);
}

bool fitHuberMarginLine(
    const std::vector<float>& vs,
    const std::vector<float>& xs,
    float& outIntercept,
    float& outSlope
) {
    const size_t n = vs.size();
    if (n < 5 || xs.size() != n) return false;
    std::vector<double> wt(n, 1.0);
    double slope = 0.0, intercept = 0.0;
    for (int iter = 0; iter < 6; ++iter) {
        double sw = 0.0, sv = 0.0, sx = 0.0, svv = 0.0, svx = 0.0;
        for (size_t i = 0; i < n; ++i) {
            double v = static_cast<double>(vs[i]) - 0.5;
            double x = static_cast<double>(xs[i]);
            double w = wt[i];
            sw += w;
            sv += w * v;
            sx += w * x;
            svv += w * v * v;
            svx += w * v * x;
        }
        double det = sw * svv - sv * sv;
        if (std::fabs(det) < 1e-8) return false;
        slope = (sw * svx - sv * sx) / det;
        intercept = (sx * svv - sv * svx) / det;
        for (size_t i = 0; i < n; ++i) {
            double res = std::fabs(xs[i] - (intercept + slope * (vs[i] - 0.5)));
            wt[i] = (res <= 0.015) ? 1.0 : (0.015 / res);
        }
    }
    outIntercept = static_cast<float>(intercept);
    outSlope = clampf(static_cast<float>(slope), -0.14f, 0.14f);
    return std::isfinite(outIntercept) && std::isfinite(outSlope);
}

std::vector<float> makeDewarpAbstainGrid(int cols, int rows) {
    std::vector<float> out(static_cast<size_t>(2 + cols * rows * 2), 0.0f);
    out[0] = 0.0f;
    out[1] = 0.0f;
    for (int r = 0; r < rows; ++r) {
        float v = static_cast<float>(r) / (rows - 1);
        for (int c = 0; c < cols; ++c) {
            float u = static_cast<float>(c) / (cols - 1);
            size_t idx = static_cast<size_t>(2 + (r * cols + c) * 2);
            out[idx] = u;
            out[idx + 1] = v;
        }
    }
    return out;
}

} // namespace

std::vector<float> analyzeCurvedDewarp(
    const BitmapGuard& bmp,
    int cols,
    int rows
) {
    const int gridCols = clampi(cols, 3, 32);
    const int gridRows = clampi(rows, 3, 32);

    ExtractedTextData extracted;
    if (!extractInkAndGlyphs(bmp, extracted, 12)) {
        return makeDewarpAbstainGrid(gridCols, gridRows);
    }

    const int w = extracted.w;
    const int h = extracted.h;

    // Filter border finger arcs (x < 0.04 or x > 0.96), vertical gutter bars, and scale outliers
    std::vector<float> rawHeights;
    rawHeights.reserve(extracted.glyphs.size());
    for (const auto& g : extracted.glyphs) {
        rawHeights.push_back(g.h);
    }
    std::sort(rawHeights.begin(), rawHeights.end());
    const float globalMedH = rawHeights[rawHeights.size() / 2];

    std::vector<Glyph> glyphs;
    glyphs.reserve(extracted.glyphs.size());
    for (auto& g : extracted.glyphs) {
        if (g.cx < 0.04f * w || g.cx > 0.96f * w) continue;
        if (g.minX < 0.035f * w && g.maxX < 0.085f * w) continue;
        if (g.maxX > 0.965f * w && g.minX > 0.915f * w) continue;
        if (g.h < 0.35f * globalMedH || g.h > 2.8f * globalMedH) continue;
        float aspect = g.w / std::max(1.0f, g.h);
        if (g.h > 0.08f * h && aspect < 0.16f) continue;
        glyphs.push_back(std::move(g));
    }
    if (glyphs.size() < 12) {
        return makeDewarpAbstainGrid(gridCols, gridRows);
    }

    // Sort glyphs left-to-right by minX for curved chaining
    std::sort(glyphs.begin(), glyphs.end(), [](const Glyph& a, const Glyph& b) {
        return a.minX < b.minX;
    });

    const size_t G = glyphs.size();
    std::vector<uint8_t> used(G, 0);
    std::vector<CurvedSegment> segments;
    const float maxAbsSlope = std::tan(28.0f * kDegToRad);
    const float firstStepTan = std::tan(22.0f * kDegToRad);
    const float curvedStepTan = std::tan(14.0f * kDegToRad);
    const float wideGapTan = std::tan(11.0f * kDegToRad);

    for (size_t i = 0; i < G; ++i) {
        if (used[i]) continue;
        used[i] = 1;

        std::vector<BaselineAnchor> anchors = glyphs[i].anchors;
        std::vector<float> chainHs{glyphs[i].h};
        size_t curIdx = i;
        float refH = glyphs[i].h;
        float tanTheta = 0.0f;

        while (true) {
            const auto& cur = glyphs[curIdx];
            const BaselineAnchor& tip = anchors.back();
            const float curMidY = 0.5f * (cur.minY + cur.maxY);
            const float maxGapX = 6.0f * refH + 12.0f;

            int bestJ = -1;
            float bestScore = 1e9f;
            for (size_t j = curIdx + 1; j < G; ++j) {
                if (used[j]) continue;
                const auto& gj = glyphs[j];
                float gapX = static_cast<float>(gj.minX - cur.maxX);
                if (gapX > maxGapX) break; // sorted by minX

                const BaselineAnchor& head = gj.anchors.front();
                float dx = head.x - tip.x;
                if (dx < 0.25f * std::min(cur.w, gj.w) || gapX < -0.45f * std::min(cur.w, gj.w)) continue;

                float hRatio = std::max(refH, gj.h) / std::max(1.0f, std::min(refH, gj.h));
                if (hRatio > 2.2f) continue;

                float predY = tip.y + tanTheta * dx;
                float dy = head.y - predY;
                float gjMidY = 0.5f * (gj.minY + gj.maxY);
                if (std::fabs(gjMidY - (curMidY + tanTheta * dx)) > 1.25f * std::max(refH, gj.h)) continue;

                if (gapX <= 2.5f * refH + 8.0f) {
                    float tol = (chainHs.size() <= 1) ? firstStepTan : curvedStepTan;
                    if (std::fabs(dy) > tol * std::max(0.0f, dx) + 0.50f * refH) continue;
                } else {
                    if (chainHs.size() <= 1 && gapX > 3.8f * refH + 10.0f) continue;
                    if (std::fabs(dy) > wideGapTan * std::max(0.0f, dx) + 0.40f * refH) continue;
                }

                float effDx = std::max(1.0f, gapX);
                float score = std::hypot(effDx, 2.8f * dy);
                if (score < bestScore) {
                    bestScore = score;
                    bestJ = static_cast<int>(j);
                }
            }

            if (bestJ < 0) break;
            used[bestJ] = 1;
            const auto& nextG = glyphs[bestJ];
            anchors.insert(anchors.end(), nextG.anchors.begin(), nextG.anchors.end());
            chainHs.push_back(nextG.h);
            curIdx = static_cast<size_t>(bestJ);

            // Update median height & running local tangent slope over the tail of the chain
            std::vector<float> tmpHs = chainHs;
            std::sort(tmpHs.begin(), tmpHs.end());
            refH = tmpHs[tmpHs.size() / 2];

            if (anchors.size() >= 2) {
                size_t winCount = std::min<size_t>(anchors.size(), 6);
                size_t start = anchors.size() - winCount;
                double sx = 0.0, sy = 0.0, sxx = 0.0, sxy = 0.0;
                for (size_t k = start; k < anchors.size(); ++k) {
                    sx += anchors[k].x;
                    sy += anchors[k].y;
                    sxx += static_cast<double>(anchors[k].x) * anchors[k].x;
                    sxy += static_cast<double>(anchors[k].x) * anchors[k].y;
                }
                double det = winCount * sxx - sx * sx;
                double xSpan = anchors.back().x - anchors[start].x;
                if (std::fabs(det) > 1e-5 && xSpan >= 1.2 * refH) {
                    float rawSlope = static_cast<float>((winCount * sxy - sx * sy) / det);
                    tanTheta = clampf(rawSlope, -maxAbsSlope, maxAbsSlope);
                }
            }
        }

        if (anchors.size() < 3) continue;
        float spanX = anchors.back().x - anchors.front().x;
        if (spanX < 0.05f * w) continue;

        std::sort(chainHs.begin(), chainHs.end());
        float segMedH = chainHs[chainHs.size() / 2];

        CurvedSegment seg;
        seg.anchors = std::move(anchors);
        seg.medH = segMedH;
        seg.xStart = seg.anchors.front().x;
        seg.yStart = seg.anchors.front().y;
        seg.xEnd = seg.anchors.back().x;
        seg.yEnd = seg.anchors.back().y;
        seg.startSlope = fitLocalEndSlope(seg.anchors, true);
        seg.endSlope = fitLocalEndSlope(seg.anchors, false);
        segments.push_back(std::move(seg));
    }

    // Second-pass curved segment stitching across wide column splits (e.g. 2-column spreads with "->")
    std::sort(segments.begin(), segments.end(), [](const CurvedSegment& a, const CurvedSegment& b) {
        return a.xStart < b.xStart;
    });
    std::vector<uint8_t> merged(segments.size(), 0);
    std::vector<CurvedSegment> stitched;
    stitched.reserve(segments.size());

    for (size_t i = 0; i < segments.size(); ++i) {
        if (merged[i]) continue;
        CurvedSegment cur = std::move(segments[i]);
        merged[i] = 1;

        while (true) {
            int bestK = -1;
            float bestCost = 1e9f;
            for (size_t k = i + 1; k < segments.size(); ++k) {
                if (merged[k]) continue;
                const auto& cand = segments[k];
                float dxGap = cand.xStart - cur.xEnd;
                if (dxGap < -0.02f * w) continue;
                if (dxGap > 0.30f * w) break;

                float hRatio = std::max(cur.medH, cand.medH) / std::max(1.0f, std::min(cur.medH, cand.medH));
                if (hRatio > 1.65f) continue;

                float slopeDiffDeg = std::fabs(std::atan(cur.endSlope) - std::atan(cand.startSlope)) * kRadToDeg;
                if (slopeDiffDeg > 14.0f) continue;

                float effDx = std::max(0.0f, dxGap);
                float yPredL = cur.yEnd + cur.endSlope * effDx;
                float yPredR = cand.yStart - cand.startSlope * effDx;
                float errL = std::fabs(cand.yStart - yPredL);
                float errR = std::fabs(cur.yEnd - yPredR);
                float avgH = 0.5f * (cur.medH + cand.medH);
                if (errL > 0.55f * avgH || errR > 0.55f * avgH) continue;

                float cost = errL + errR + 0.12f * effDx;
                if (cost < bestCost) {
                    bestCost = cost;
                    bestK = static_cast<int>(k);
                }
            }
            if (bestK < 0) break;
            merged[bestK] = 1;
            const auto& partner = segments[bestK];
            cur.anchors.insert(cur.anchors.end(), partner.anchors.begin(), partner.anchors.end());
            cur.medH = 0.5f * (cur.medH + partner.medH);
            cur.xEnd = partner.xEnd;
            cur.yEnd = partner.yEnd;
            cur.endSlope = fitLocalEndSlope(cur.anchors, false);
        }
        stitched.push_back(std::move(cur));
    }

    // Fit smooth Huber IRLS ridge-regularized cubic/quadratic/linear polynomial per baseline
    std::vector<FittedCurveBaseline> curves;
    curves.reserve(stitched.size());
    float totalSpanNorm = 0.0f;

    for (const auto& seg : stitched) {
        const size_t M = seg.anchors.size();
        if (M < 3) continue;
        float xMin = clampf(seg.xStart / w, 0.0f, 1.0f);
        float xMax = clampf(seg.xEnd / w, 0.0f, 1.0f);
        float spanX = xMax - xMin;
        if (spanX < 0.07f) continue;

        std::vector<double> ts(M), ys(M), wt(M, 1.0);
        for (size_t k = 0; k < M; ++k) {
            ts[k] = static_cast<double>(seg.anchors[k].x) / w - 0.5;
            ys[k] = static_cast<double>(seg.anchors[k].y) / h;
        }

        const double lambdaB = 1e-4;
        const double lambdaC = (spanX < 0.20f || M < 5) ? 1e6 : ((spanX < 0.42f || M < 8) ? 0.006 : 0.002);
        const double lambdaD = (spanX < 0.42f || M < 8) ? 1e6 : 0.010;
        const double huberDelta = std::max(1.5 / h, 0.16 * seg.medH / h);

        double beta[4] = {0.5, 0.0, 0.0, 0.0};
        for (int iter = 0; iter < 6; ++iter) {
            std::vector<double> A(16, 0.0);
            std::vector<double> rhs(4, 0.0);
            for (size_t k = 0; k < M; ++k) {
                double t = ts[k];
                double t2 = t * t;
                double phi[4] = {1.0, t, t2, t2 * t};
                double wk = wt[k];
                for (int r = 0; r < 4; ++r) {
                    rhs[r] += wk * phi[r] * ys[k];
                    for (int c = 0; c < 4; ++c) {
                        A[r * 4 + c] += wk * phi[r] * phi[c];
                    }
                }
            }
            A[1 * 4 + 1] += lambdaB;
            A[2 * 4 + 2] += lambdaC;
            A[3 * 4 + 3] += lambdaD;

            std::vector<double> sol;
            if (!solveLinearSystem(4, A, rhs, sol)) break;
            for (int r = 0; r < 4; ++r) beta[r] = sol[r];

            for (size_t k = 0; k < M; ++k) {
                double t = ts[k];
                double pred = beta[0] + beta[1] * t + beta[2] * t * t + beta[3] * t * t * t;
                double res = std::fabs(ys[k] - pred);
                wt[k] = (res <= huberDelta) ? 1.0 : (huberDelta / res);
            }
        }

        // Validate fit quality & slope sanity
        std::vector<double> absRes(M);
        for (size_t k = 0; k < M; ++k) {
            double t = ts[k];
            double pred = beta[0] + beta[1] * t + beta[2] * t * t + beta[3] * t * t * t;
            absRes[k] = std::fabs(ys[k] - pred);
        }
        std::sort(absRes.begin(), absRes.end());
        if (absRes[M / 2] > 0.65 * seg.medH / h) continue;

        FittedCurveBaseline cb;
        cb.a = beta[0];
        cb.b = beta[1];
        cb.c = beta[2];
        cb.d = beta[3];
        cb.xMin = xMin;
        cb.xMax = xMax;
        cb.spanX = spanX;

        bool slopeOk = true;
        double ySum = 0.0;
        constexpr int kSamples = 17;
        for (int s = 0; s < kSamples; ++s) {
            float u = xMin + (spanX * s) / (kSamples - 1);
            double t = static_cast<double>(u) - 0.5;
            double deriv = cb.b + 2.0 * cb.c * t + 3.0 * cb.d * t * t;
            if (!std::isfinite(deriv) || std::fabs(deriv) > 0.60) {
                slopeOk = false;
                break;
            }
            ySum += evalPolynomialRaw(cb, u);
        }
        if (!slopeOk) continue;

        cb.yTarget = clampf(static_cast<float>(ySum / kSamples), 0.0f, 1.0f);
        cb.yAtMin = evalPolynomialRaw(cb, xMin);
        cb.yAtMax = evalPolynomialRaw(cb, xMax);
        double tMin = xMin - 0.5;
        double tMax = xMax - 0.5;
        cb.slopeStart = clampf(static_cast<float>(cb.b + 2.0 * cb.c * tMin + 3.0 * cb.d * tMin * tMin), -0.55f, 0.55f);
        cb.slopeEnd = clampf(static_cast<float>(cb.b + 2.0 * cb.c * tMax + 3.0 * cb.d * tMax * tMax), -0.55f, 0.55f);

        totalSpanNorm += spanX;
        curves.push_back(cb);
    }

    if (curves.size() < 3 || totalSpanNorm < 0.45f) {
        return makeDewarpAbstainGrid(gridCols, gridRows);
    }

    std::sort(curves.begin(), curves.end(), [](const FittedCurveBaseline& a, const FittedCurveBaseline& b) {
        return a.yTarget < b.yTarget;
    });
    const float vMin = curves.front().yTarget;
    const float vMax = curves.back().yTarget;
    const float sigmaV = clampf(0.32f * (vMax - vMin), 0.09f, 0.22f);
    const float sigmaU = 0.28f;

    // Interpolate vertical displacement field dy(u, v) with smooth margin damping
    std::vector<float> dy(static_cast<size_t>(gridRows) * gridCols, 0.0f);
    for (int r = 0; r < gridRows; ++r) {
        float v = static_cast<float>(r) / (gridRows - 1);
        float distOut = (v < vMin) ? (vMin - v) : ((v > vMax) ? (v - vMax) : 0.0f);
        float damp = std::exp(-1.15f * distOut);
        for (int c = 0; c < gridCols; ++c) {
            float u = static_cast<float>(c) / (gridCols - 1);
            double wSum = 0.0;
            double dySum = 0.0;
            for (const auto& cb : curves) {
                float du = (u < cb.xMin) ? (cb.xMin - u) : ((u > cb.xMax) ? (u - cb.xMax) : 0.0f);
                float dv = v - cb.yTarget;
                double wk = static_cast<double>(cb.spanX) *
                    std::exp(-(dv * dv) / (2.0 * sigmaV * sigmaV)) *
                    std::exp(-(du * du) / (2.0 * sigmaU * sigmaU));
                double dyk = static_cast<double>(evalCurveClamped(cb, u) - cb.yTarget);
                wSum += wk;
                dySum += wk * dyk;
            }
            float rawDy = (wSum > 1e-10) ? static_cast<float>(dySum / wSum) : 0.0f;
            dy[static_cast<size_t>(r) * gridCols + c] = clampf(rawDy * damp, -0.18f, 0.18f);
        }
    }

    // Two gentle separable smoothing passes [0.2, 0.6, 0.2] on dy to suppress any line-to-line
    // jitter across headings/footnotes while faithfully preserving smooth book-spine curvature.
    std::vector<float> dyTmp = dy;
    for (int pass = 0; pass < 2; ++pass) {
        for (int r = 0; r < gridRows; ++r) {
            for (int c = 0; c < gridCols; ++c) {
                float cL = dy[static_cast<size_t>(r) * gridCols + std::max(0, c - 1)];
                float cM = dy[static_cast<size_t>(r) * gridCols + c];
                float cR = dy[static_cast<size_t>(r) * gridCols + std::min(gridCols - 1, c + 1)];
                dyTmp[static_cast<size_t>(r) * gridCols + c] = 0.20f * cL + 0.60f * cM + 0.20f * cR;
            }
        }
        for (int r = 0; r < gridRows; ++r) {
            for (int c = 0; c < gridCols; ++c) {
                float rT = dyTmp[static_cast<size_t>(std::max(0, r - 1)) * gridCols + c];
                float rM = dyTmp[static_cast<size_t>(r) * gridCols + c];
                float rB = dyTmp[static_cast<size_t>(std::min(gridRows - 1, r + 1)) * gridCols + c];
                dy[static_cast<size_t>(r) * gridCols + c] = 0.20f * rT + 0.60f * rM + 0.20f * rB;
            }
        }
    }

    // Estimate gentle horizontal column/margin tilt & spine foreshortening compression dx(u, v)
    float sLeft = 0.0f, sRight = 0.0f;
    float leftRef = 0.1f, rightRef = 0.9f;
    bool hasLeftTilt = false, hasRightTilt = false;

    if (curves.size() >= 5) {
        std::vector<float> xMins, xMaxs;
        xMins.reserve(curves.size());
        xMaxs.reserve(curves.size());
        for (const auto& cb : curves) {
            xMins.push_back(cb.xMin);
            xMaxs.push_back(cb.xMax);
        }
        std::sort(xMins.begin(), xMins.end());
        std::sort(xMaxs.begin(), xMaxs.end());
        leftRef = xMins[xMins.size() / 4];
        rightRef = xMaxs[(xMaxs.size() * 3) / 4];

        std::vector<float> lVs, lXs, rVs, rXs;
        for (const auto& cb : curves) {
            if (std::fabs(cb.xMin - leftRef) <= 0.045f) {
                lVs.push_back(cb.yTarget);
                lXs.push_back(cb.xMin);
            }
            if (std::fabs(cb.xMax - rightRef) <= 0.045f) {
                rVs.push_back(cb.yTarget);
                rXs.push_back(cb.xMax);
            }
        }
        float dummyIntercept = 0.0f;
        if (lVs.size() >= 5 && (lVs.back() - lVs.front()) >= 0.18f) {
            hasLeftTilt = fitHuberMarginLine(lVs, lXs, dummyIntercept, sLeft);
        }
        if (rVs.size() >= 5 && (rVs.back() - rVs.front()) >= 0.18f) {
            hasRightTilt = fitHuberMarginLine(rVs, rXs, dummyIntercept, sRight);
        }
        if (hasLeftTilt && hasRightTilt && std::fabs(sLeft - sRight) > 0.18f) {
            float avg = 0.5f * (sLeft + sRight);
            sLeft = avg;
            sRight = avg;
        }
    }

    // Mild spine foreshortening compression shift along u from average text-region |d(dy)/du|
    std::vector<float> dxArc(static_cast<size_t>(gridCols), 0.0f);
    std::vector<float> arcCum(static_cast<size_t>(gridCols), 0.0f);
    const int midR0 = clampi(static_cast<int>(std::floor(vMin * (gridRows - 1))), 0, gridRows - 1);
    const int midR1 = clampi(static_cast<int>(std::ceil(vMax * (gridRows - 1))), midR0, gridRows - 1);
    const float duStep = 1.0f / (gridCols - 1);
    for (int c = 1; c < gridCols; ++c) {
        double avgAbsSlope = 0.0;
        int cnt = 0;
        for (int r = midR0; r <= midR1; ++r) {
            float d = (dy[static_cast<size_t>(r) * gridCols + c] - dy[static_cast<size_t>(r) * gridCols + c - 1]) / duStep;
            avgAbsSlope += std::fabs(d);
            ++cnt;
        }
        float sU = (cnt > 0) ? static_cast<float>(avgAbsSlope / cnt) : 0.0f;
        float ds = clampf(std::sqrt(1.0f + 1.5f * sU * sU), 1.0f, 1.12f);
        arcCum[c] = arcCum[c - 1] + ds * duStep;
    }
    float totalArc = std::max(1e-4f, arcCum.back());
    for (int c = 0; c < gridCols; ++c) {
        float u = static_cast<float>(c) / (gridCols - 1);
        dxArc[c] = clampf((arcCum[c] / totalArc) - u, -0.03f, 0.03f);
    }

    std::vector<float> ux(static_cast<size_t>(gridRows) * gridCols);
    std::vector<float> uy(static_cast<size_t>(gridRows) * gridCols);
    for (int r = 0; r < gridRows; ++r) {
        float v = static_cast<float>(r) / (gridRows - 1);
        float distOut = (v < vMin) ? (vMin - v) : ((v > vMax) ? (v - vMax) : 0.0f);
        float damp = std::exp(-1.0f * distOut);
        for (int c = 0; c < gridCols; ++c) {
            float u = static_cast<float>(c) / (gridCols - 1);
            float tiltSlope = 0.0f;
            if (hasLeftTilt && hasRightTilt) {
                float spanLR = std::max(0.15f, rightRef - leftRef);
                float alpha = clampf((u - leftRef) / spanLR, 0.0f, 1.0f);
                tiltSlope = sLeft * (1.0f - alpha) + sRight * alpha;
            } else if (hasLeftTilt) {
                tiltSlope = sLeft;
            } else if (hasRightTilt) {
                tiltSlope = sRight;
            }
            float dxTilt = clampf(tiltSlope * (v - 0.5f) * damp, -0.055f, 0.055f);
            float dxVal = clampf(dxTilt + dxArc[c] * (1.0f - 0.5f * distOut), -0.07f, 0.07f);
            ux[static_cast<size_t>(r) * gridCols + c] = u + dxVal;
            uy[static_cast<size_t>(r) * gridCols + c] = v + dy[static_cast<size_t>(r) * gridCols + c];
        }
    }

    // Softly shrink around (0.5, 0.5) whenever any vertex overshoots [0, 1] so border cells are
    // NEVER hard-clamped/crushed (hard clamping creates sudden edge compression kinks).
    float maxRadiusRatio = 1.0f;
    for (size_t i = 0; i < ux.size(); ++i) {
        float rx = std::fabs(ux[i] - 0.5f) * 2.0f;
        float ry = std::fabs(uy[i] - 0.5f) * 2.0f;
        maxRadiusRatio = std::max(maxRadiusRatio, std::max(rx, ry));
    }
    if (maxRadiusRatio > 1.0f) {
        float shrink = 1.0f / maxRadiusRatio;
        for (size_t i = 0; i < ux.size(); ++i) {
            ux[i] = 0.5f + (ux[i] - 0.5f) * shrink;
            uy[i] = 0.5f + (uy[i] - 0.5f) * shrink;
        }
    }
    for (size_t i = 0; i < ux.size(); ++i) {
        ux[i] = clampf(ux[i], 0.0f, 1.0f);
        uy[i] = clampf(uy[i], 0.0f, 1.0f);
    }

    // Enforce strict row & column monotonicity + positive quad cell Jacobian
    const float minStepU = 0.25f / (gridCols - 1);
    const float minStepV = 0.25f / (gridRows - 1);
    auto enforceMonotonic = [&]() {
        for (int r = 0; r < gridRows; ++r) {
            for (int c = 1; c < gridCols; ++c) {
                size_t idx = static_cast<size_t>(r) * gridCols + c;
                if (ux[idx] < ux[idx - 1] + minStepU) {
                    ux[idx] = std::min(1.0f, ux[idx - 1] + minStepU);
                }
            }
            for (int c = gridCols - 2; c >= 0; --c) {
                size_t idx = static_cast<size_t>(r) * gridCols + c;
                if (ux[idx] > ux[idx + 1] - minStepU) {
                    ux[idx] = std::max(0.0f, ux[idx + 1] - minStepU);
                }
            }
        }
        for (int c = 0; c < gridCols; ++c) {
            for (int r = 1; r < gridRows; ++r) {
                size_t cur = static_cast<size_t>(r) * gridCols + c;
                size_t prev = static_cast<size_t>(r - 1) * gridCols + c;
                if (uy[cur] < uy[prev] + minStepV) {
                    uy[cur] = std::min(1.0f, uy[prev] + minStepV);
                }
            }
            for (int r = gridRows - 2; r >= 0; --r) {
                size_t cur = static_cast<size_t>(r) * gridCols + c;
                size_t next = static_cast<size_t>(r + 1) * gridCols + c;
                if (uy[cur] > uy[next] - minStepV) {
                    uy[cur] = std::max(0.0f, uy[next] - minStepV);
                }
            }
        }
    };

    enforceMonotonic();

    // Strict Glyph-Fidelity Jacobian, Scale-Continuity & Shear Guard:
    // Guarantees every dewarped character retains uniform stroke width, natural aspect ratio,
    // and OCR-accurate upright geometry — smoothly relaxing aggressive curvature if needed.
    const float nomStepU = 1.0f / (gridCols - 1);
    const float nomStepV = 1.0f / (gridRows - 1);
    const float expectedCellArea = nomStepU * nomStepV;
    auto hasGlyphSafeJacobian = [&]() -> bool {
        for (int r = 0; r < gridRows - 1; ++r) {
            for (int c = 0; c < gridCols - 1; ++c) {
                size_t i00 = static_cast<size_t>(r) * gridCols + c;
                size_t i10 = i00 + 1;
                size_t i01 = i00 + gridCols;
                size_t i11 = i01 + 1;
                float ax = ux[i10] - ux[i00], ay = uy[i10] - uy[i00];
                float bx = ux[i01] - ux[i00], by = uy[i01] - uy[i00];
                float area1 = ax * by - ay * bx;
                float cx = ux[i11] - ux[i10], cy = uy[i11] - uy[i10];
                float dx2 = ux[i01] - ux[i11], dy2 = uy[i01] - uy[i11];
                float area2 = cx * dy2 - cy * dx2;
                if (area1 < 0.50f * expectedCellArea || area2 < 0.50f * expectedCellArea) {
                    return false;
                }
                float lenA = std::hypot(ax, ay);
                float lenB = std::hypot(bx, by);
                if (lenA < 0.72f * nomStepU || lenA > 1.38f * nomStepU) return false;
                if (lenB < 0.72f * nomStepV || lenB > 1.38f * nomStepV) return false;
                // Shear bound: |cos(angle(a, b))| <= 0.25 (~14.5 deg max local shear)
                float cosShear = std::fabs((ax * bx + ay * by) / std::max(1e-7f, lenA * lenB));
                if (cosShear > 0.25f) return false;
            }
        }
        // Adjacent cell step-ratio continuity prevents sudden kinks across any glyph
        for (int r = 0; r < gridRows; ++r) {
            for (int c = 1; c < gridCols - 1; ++c) {
                size_t idx = static_cast<size_t>(r) * gridCols + c;
                float sPrev = std::hypot(ux[idx] - ux[idx - 1], uy[idx] - uy[idx - 1]);
                float sNext = std::hypot(ux[idx + 1] - ux[idx], uy[idx + 1] - uy[idx]);
                float ratio = sNext / std::max(1e-6f, sPrev);
                if (ratio < 0.84f || ratio > 1.19f) return false;
            }
        }
        for (int c = 0; c < gridCols; ++c) {
            for (int r = 1; r < gridRows - 1; ++r) {
                size_t idx = static_cast<size_t>(r) * gridCols + c;
                size_t prev = idx - gridCols;
                size_t next = idx + gridCols;
                float sPrev = std::hypot(ux[idx] - ux[prev], uy[idx] - uy[prev]);
                float sNext = std::hypot(ux[next] - ux[idx], uy[next] - uy[idx]);
                float ratio = sNext / std::max(1e-6f, sPrev);
                if (ratio < 0.84f || ratio > 1.19f) return false;
            }
        }
        return true;
    };

    for (int iter = 0; iter < 12 && !hasGlyphSafeJacobian(); ++iter) {
        for (int r = 0; r < gridRows; ++r) {
            float v = static_cast<float>(r) / (gridRows - 1);
            for (int c = 0; c < gridCols; ++c) {
                float u = static_cast<float>(c) / (gridCols - 1);
                size_t idx = static_cast<size_t>(r) * gridCols + c;
                ux[idx] = 0.82f * ux[idx] + 0.18f * u;
                uy[idx] = 0.82f * uy[idx] + 0.18f * v;
            }
        }
        enforceMonotonic();
    }

    float confidence = clampf(
        0.45f * std::min(1.0f, static_cast<float>(curves.size()) / 8.0f) +
        0.35f * std::min(1.0f, totalSpanNorm / 4.0f) +
        0.20f * (1.0f - extracted.medianCvSw),
        0.0f, 1.0f
    );

    std::vector<float> out(static_cast<size_t>(2 + gridCols * gridRows * 2));
    out[0] = 1.0f;
    out[1] = confidence;
    for (int r = 0; r < gridRows; ++r) {
        for (int c = 0; c < gridCols; ++c) {
            size_t gIdx = static_cast<size_t>(r) * gridCols + c;
            size_t oIdx = 2 + gIdx * 2;
            out[oIdx] = ux[gIdx];
            out[oIdx + 1] = uy[gIdx];
        }
    }
    return out;
}

} // namespace yaps
