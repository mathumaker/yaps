/*
 * YAPS Native CV Core — Exact Full-Resolution Separable Bicubic Mesh Warp Engine (Apache-2.0)
 */
#include "mesh_warp_engine.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <thread>
#include <vector>

namespace yaps {

namespace {

// Exact C1 Keys/Catmull-Rom cubic basis (A = -0.5): satisfies both partition of unity
// (sum w_i == 1) AND exact linear reproduction (sum (i-1)*w_i == t), guaranteeing ZERO
// periodic coordinate ripples and minimal overshoot on crisp dark text strokes.
inline void catmullRomWeights(float t, float w[4]) {
    const float t2 = t * t;
    const float t3 = t2 * t;
    w[0] = 0.5f * (-t + 2.0f * t2 - t3);
    w[1] = 0.5f * (2.0f - 5.0f * t2 + 3.0f * t3);
    w[2] = 0.5f * (t + 4.0f * t2 - 3.0f * t3);
    w[3] = 0.5f * (-t2 + t3);
}

struct AxisSample {
    int base;      // index in padded knot array [0 .. count-2] (uses base, base+1, base+2, base+3)
    float w[4];    // exact linear weights (including C1 outward boundary tangent extrapolation)
};

// Precomputes exact 1D separable weights for DewarpMeshData::evaluateBase along one axis.
// Padded knot array has length (count + 2), where padded[1..count] are knots [0..count-1],
// padded[0] = 2*knot[0] - knot[1], and padded[count+1] = 2*knot[count-1] - knot[count-2].
std::vector<AxisSample> buildAxisSamples(int outLen, int knotCount, float uv0, float uv1) {
    std::vector<AxisSample> out(static_cast<size_t>(outLen));
    const float span = uv1 - uv0;
    const float denom = (outLen <= 1) ? 1.0f : static_cast<float>(outLen - 1);
    const float cells = static_cast<float>(std::max(1, knotCount - 1));
    const int maxBase = std::max(0, knotCount - 2);

    for (int i = 0; i < outLen; ++i) {
        const float ti = (outLen <= 1) ? 0.0f : (static_cast<float>(i) / denom);
        const float uRaw = uv0 + ti * span;

        AxisSample sample{};
        if (uRaw < 0.0f) {
            // Exact analytical C1 Catmull-Rom tangent extrapolation at u = 0 (cell 0, t = 0):
            // value = padded[1], d/dt = 0.5 * (padded[2] - padded[0])
            const float dt = uRaw * cells;
            sample.base = 0;
            sample.w[0] = -0.5f * dt;
            sample.w[1] = 1.0f;
            sample.w[2] = 0.5f * dt;
            sample.w[3] = 0.0f;
        } else if (uRaw > 1.0f) {
            // Exact analytical C1 Catmull-Rom tangent extrapolation at u = 1 (cell maxBase, t = 1):
            // value = padded[maxBase+2], d/dt = 0.5 * (padded[maxBase+3] - padded[maxBase+1])
            const float dt = (uRaw - 1.0f) * cells;
            sample.base = maxBase;
            sample.w[0] = 0.0f;
            sample.w[1] = -0.5f * dt;
            sample.w[2] = 1.0f;
            sample.w[3] = 0.5f * dt;
        } else {
            const float f = uRaw * cells;
            const int i0 = clampi(static_cast<int>(std::floor(f)), 0, maxBase);
            const float t = clampf(f - static_cast<float>(i0), 0.0f, 1.0f);
            sample.base = i0;
            catmullRomWeights(t, sample.w);
        }
        out[static_cast<size_t>(i)] = sample;
    }
    return out;
}

// Separable Gaussian pre-filter on RGBA8 buffer when downscaling significantly (linearScale < 0.78).
void gaussianBlurRgba(
    const BitmapGuard& srcBmp,
    float sigma,
    std::vector<uint8_t>& outRgba
) {
    const int sw = srcBmp.width();
    const int sh = srcBmp.height();
    const int radius = clampi(static_cast<int>(std::ceil(sigma * 2.5f)), 1, 6);
    std::vector<float> kernel(static_cast<size_t>(2 * radius + 1));
    float sum = 0.0f;
    const float inv2Sig2 = 1.0f / (2.0f * sigma * sigma);
    for (int k = -radius; k <= radius; ++k) {
        float v = std::exp(-static_cast<float>(k * k) * inv2Sig2);
        kernel[static_cast<size_t>(k + radius)] = v;
        sum += v;
    }
    for (float& v : kernel) v /= sum;

    std::vector<float> tmp(static_cast<size_t>(sw) * sh * 3);
    // Both passes write only their own rows, so 32-row chunks run on all cores with exactly the
    // serial per-pixel arithmetic (bit-identical output).
    // Horizontal pass
    parallelForChunks(sh, 32, kMaxPixelThreads, [&](int yBegin, int yEnd) {
    for (int y = yBegin; y < yEnd; ++y) {
        const uint8_t* row = srcBmp.rowPtr(y);
        float* dstRow = tmp.data() + static_cast<size_t>(y) * sw * 3;
        for (int x = 0; x < sw; ++x) {
            float r = 0.0f, g = 0.0f, b = 0.0f;
            for (int k = -radius; k <= radius; ++k) {
                int sx = clampi(x + k, 0, sw - 1);
                const uint8_t* p = row + sx * 4;
                float wk = kernel[static_cast<size_t>(k + radius)];
                r += p[0] * wk;
                g += p[1] * wk;
                b += p[2] * wk;
            }
            dstRow[x * 3 + 0] = r;
            dstRow[x * 3 + 1] = g;
            dstRow[x * 3 + 2] = b;
        }
    }
    });

    // Vertical pass
    outRgba.resize(static_cast<size_t>(sw) * sh * 4);
    parallelForChunks(sh, 32, kMaxPixelThreads, [&](int yBegin, int yEnd) {
    for (int y = yBegin; y < yEnd; ++y) {
        uint8_t* dRow = outRgba.data() + static_cast<size_t>(y) * sw * 4;
        for (int x = 0; x < sw; ++x) {
            float r = 0.0f, g = 0.0f, b = 0.0f;
            for (int k = -radius; k <= radius; ++k) {
                int sy = clampi(y + k, 0, sh - 1);
                const float* p = tmp.data() + (static_cast<size_t>(sy) * sw + x) * 3;
                float wk = kernel[static_cast<size_t>(k + radius)];
                r += p[0] * wk;
                g += p[1] * wk;
                b += p[2] * wk;
            }
            dRow[x * 4 + 0] = clampu8(r);
            dRow[x * 4 + 1] = clampu8(g);
            dRow[x * 4 + 2] = clampu8(b);
            dRow[x * 4 + 3] = 255;
        }
    }
    });
}

inline void sampleRgbaBilinear(
    const uint8_t* srcBase,
    int strideBytes,
    int sw,
    int sh,
    float sx,
    float sy,
    uint8_t* dstPx
) {
    const float cx = clampf(sx, 0.0f, static_cast<float>(sw - 1));
    const float cy = clampf(sy, 0.0f, static_cast<float>(sh - 1));
    const int x0 = static_cast<int>(cx); // cx is clamped >= 0, so truncation == floor
    const int y0 = static_cast<int>(cy); // cy is clamped >= 0, so truncation == floor
    const int x1 = std::min(x0 + 1, sw - 1);
    const int y1 = std::min(y0 + 1, sh - 1);
    const float fx = cx - static_cast<float>(x0);
    const float fy = cy - static_cast<float>(y0);

    const uint8_t* row0 = srcBase + static_cast<size_t>(y0) * strideBytes;
    const uint8_t* row1 = srcBase + static_cast<size_t>(y1) * strideBytes;
    const uint8_t* p00 = row0 + x0 * 4;
    const uint8_t* p10 = row0 + x1 * 4;
    const uint8_t* p01 = row1 + x0 * 4;
    const uint8_t* p11 = row1 + x1 * 4;

    const float w00 = (1.0f - fx) * (1.0f - fy);
    const float w10 = fx * (1.0f - fy);
    const float w01 = (1.0f - fx) * fy;
    const float w11 = fx * fy;

    dstPx[0] = clampu8(p00[0] * w00 + p10[0] * w10 + p01[0] * w01 + p11[0] * w11);
    dstPx[1] = clampu8(p00[1] * w00 + p10[1] * w10 + p01[1] * w01 + p11[1] * w11);
    dstPx[2] = clampu8(p00[2] * w00 + p10[2] * w10 + p01[2] * w01 + p11[2] * w11);
    dstPx[3] = 255;
}

inline void sampleRgbaCatmullRom(
    const uint8_t* srcBase,
    int strideBytes,
    int sw,
    int sh,
    float sx,
    float sy,
    uint8_t* dstPx
) {
    const float cx = clampf(sx, 0.0f, static_cast<float>(sw - 1));
    const float cy = clampf(sy, 0.0f, static_cast<float>(sh - 1));
    const int ix = static_cast<int>(cx); // cx is clamped >= 0, so truncation == floor
    const int iy = static_cast<int>(cy); // cy is clamped >= 0, so truncation == floor
    const float fx = cx - static_cast<float>(ix);
    const float fy = cy - static_cast<float>(iy);

    float wx[4], wy[4];
    catmullRomWeights(fx, wx);
    catmullRomWeights(fy, wy);

    // Fast path for strictly interior pixels (avoids 16 clampi calls per pixel!)
    const bool interior = (ix >= 1 && ix + 2 < sw && iy >= 1 && iy + 2 < sh);
    float accR = 0.0f, accG = 0.0f, accB = 0.0f;

    if (interior) {
        for (int dy = 0; dy < 4; ++dy) {
            const uint8_t* row = srcBase + static_cast<size_t>(iy - 1 + dy) * strideBytes + (ix - 1) * 4;
            const float rRow = row[0] * wx[0] + row[4] * wx[1] + row[8] * wx[2] + row[12] * wx[3];
            const float gRow = row[1] * wx[0] + row[5] * wx[1] + row[9] * wx[2] + row[13] * wx[3];
            const float bRow = row[2] * wx[0] + row[6] * wx[1] + row[10] * wx[2] + row[14] * wx[3];
            const float wyj = wy[dy];
            accR += rRow * wyj;
            accG += gRow * wyj;
            accB += bRow * wyj;
        }
    } else {
        int xs[4] = {
            clampi(ix - 1, 0, sw - 1),
            clampi(ix, 0, sw - 1),
            clampi(ix + 1, 0, sw - 1),
            clampi(ix + 2, 0, sw - 1),
        };
        for (int dy = 0; dy < 4; ++dy) {
            const int yy = clampi(iy - 1 + dy, 0, sh - 1);
            const uint8_t* row = srcBase + static_cast<size_t>(yy) * strideBytes;
            const uint8_t* p0 = row + xs[0] * 4;
            const uint8_t* p1 = row + xs[1] * 4;
            const uint8_t* p2 = row + xs[2] * 4;
            const uint8_t* p3 = row + xs[3] * 4;
            const float wyj = wy[dy];
            accR += (p0[0] * wx[0] + p1[0] * wx[1] + p2[0] * wx[2] + p3[0] * wx[3]) * wyj;
            accG += (p0[1] * wx[0] + p1[1] * wx[1] + p2[1] * wx[2] + p3[1] * wx[3]) * wyj;
            accB += (p0[2] * wx[0] + p1[2] * wx[1] + p2[2] * wx[2] + p3[2] * wx[3]) * wyj;
        }
    }

    dstPx[0] = clampu8(accR);
    dstPx[1] = clampu8(accG);
    dstPx[2] = clampu8(accB);
    dstPx[3] = 255;
}

} // namespace

bool warpBitmapWithMeshExact(
    const BitmapGuard& srcBmp,
    const BitmapGuard& dstBmp,
    int cols,
    int rows,
    const float* pointsInterleaved,
    float u0,
    float v0,
    float u1,
    float v1,
    float topBendX,
    float topBendY,
    float bottomBendX,
    float bottomBendY,
    float leftBendX,
    float leftBendY,
    float rightBendX,
    float rightBendY,
    float linearScale
) {
    if (!srcBmp.isValidRgba() || !dstBmp.isValidRgba()) return false;
    if (!pointsInterleaved || cols < 2 || rows < 2) return false;

    const int sw = srcBmp.width();
    const int sh = srcBmp.height();
    const int outW = dstBmp.width();
    const int outH = dstBmp.height();
    if (sw <= 0 || sh <= 0 || outW <= 0 || outH <= 0) return false;

    // 1. Build padded knot grid (rows+2) x (cols+2) with linear ghost extrapolation matching DewarpMeshData
    const int pCols = cols + 2;
    const int pRows = rows + 2;
    std::vector<float> padX(static_cast<size_t>(pRows) * pCols);
    std::vector<float> padY(static_cast<size_t>(pRows) * pCols);

    for (int r = 0; r < rows; ++r) {
        for (int c = 0; c < cols; ++c) {
            const size_t srcIdx = static_cast<size_t>(r * cols + c) * 2;
            const size_t dstIdx = static_cast<size_t>(r + 1) * pCols + (c + 1);
            padX[dstIdx] = pointsInterleaved[srcIdx];
            padY[dstIdx] = pointsInterleaved[srcIdx + 1];
        }
        // Horizontal ghost knots (c = -1 and c = cols)
        const size_t rowOff = static_cast<size_t>(r + 1) * pCols;
        padX[rowOff + 0] = 2.0f * padX[rowOff + 1] - padX[rowOff + 2];
        padY[rowOff + 0] = 2.0f * padY[rowOff + 1] - padY[rowOff + 2];
        padX[rowOff + cols + 1] = 2.0f * padX[rowOff + cols] - padX[rowOff + cols - 1];
        padY[rowOff + cols + 1] = 2.0f * padY[rowOff + cols] - padY[rowOff + cols - 1];
    }
    // Vertical ghost rows (r = -1 and r = rows)
    for (int c = 0; c < pCols; ++c) {
        padX[0 * pCols + c] = 2.0f * padX[1 * pCols + c] - padX[2 * pCols + c];
        padY[0 * pCols + c] = 2.0f * padY[1 * pCols + c] - padY[2 * pCols + c];
        const size_t last = static_cast<size_t>(rows + 1) * pCols + c;
        const size_t prev1 = static_cast<size_t>(rows) * pCols + c;
        const size_t prev2 = static_cast<size_t>(rows - 1) * pCols + c;
        padX[last] = 2.0f * padX[prev1] - padX[prev2];
        padY[last] = 2.0f * padY[prev1] - padY[prev2];
    }

    // 2. Precompute exact 1D separable basis tables along X and Y (including outward tangent extrapolation!)
    const std::vector<AxisSample> xSamples = buildAxisSamples(outW, cols, u0, u1);
    const std::vector<AxisSample> ySamples = buildAxisSamples(outH, rows, v0, v1);

    // 3. Evaluate horizontal spline pass once -> interX/interY of shape (pRows x outW), fits in L2 cache!
    std::vector<float> interX(static_cast<size_t>(pRows) * outW);
    std::vector<float> interY(static_cast<size_t>(pRows) * outW);
    for (int pr = 0; pr < pRows; ++pr) {
        const float* pRowX = padX.data() + static_cast<size_t>(pr) * pCols;
        const float* pRowY = padY.data() + static_cast<size_t>(pr) * pCols;
        float* iRowX = interX.data() + static_cast<size_t>(pr) * outW;
        float* iRowY = interY.data() + static_cast<size_t>(pr) * outW;
        for (int x = 0; x < outW; ++x) {
            const AxisSample& sx = xSamples[static_cast<size_t>(x)];
            const int b = sx.base;
            iRowX[x] = pRowX[b] * sx.w[0] + pRowX[b + 1] * sx.w[1] +
                       pRowX[b + 2] * sx.w[2] + pRowX[b + 3] * sx.w[3];
            iRowY[x] = pRowY[b] * sx.w[0] + pRowY[b + 1] * sx.w[1] +
                       pRowY[b + 2] * sx.w[2] + pRowY[b + 3] * sx.w[3];
        }
    }

#if !defined(__ANDROID__)
    if (DesktopMeshWarpHook hook = desktopMeshWarpHook()) {
        std::vector<int> yBase(static_cast<size_t>(outH));
        std::vector<float> yW(static_cast<size_t>(outH) * 4);
        for (int y = 0; y < outH; ++y) {
            const AxisSample& a = ySamples[static_cast<size_t>(y)];
            yBase[static_cast<size_t>(y)] = a.base;
            for (int k = 0; k < 4; ++k) yW[static_cast<size_t>(y) * 4 + k] = a.w[k];
        }
        DesktopMeshWarpParams mp{
            srcBmp.rowPtr(0), static_cast<int>(srcBmp.stride()), sw, sh,
            dstBmp.rowPtr(0), static_cast<int>(dstBmp.stride()), outW, outH,
            interX.data(), interY.data(), pRows, yBase.data(), yW.data(), linearScale,
            topBendX, topBendY, bottomBendX, bottomBendY, leftBendX, leftBendY, rightBendX, rightBendY,
        };
        if (hook(mp)) return true;
    }
#endif

    // 4. Optional Gaussian anti-aliasing prefilter when significantly downscaling (linearScale < 0.78)
    std::vector<uint8_t> blurredRgba;
    const bool useBilinear = (linearScale < 0.70f);
    const uint8_t* srcData = srcBmp.rowPtr(0);
    int srcStride = srcBmp.stride();
    if (linearScale < 0.82f) {
        const float sigma = clampf(0.46f / std::max(0.10f, linearScale), 0.4f, 2.2f);
        gaussianBlurRgba(srcBmp, sigma, blurredRgba);
        srcData = blurredRgba.data();
        srcStride = sw * 4;
    }

    const bool hasBend =
        std::fabs(topBendX) > 1e-6f || std::fabs(topBendY) > 1e-6f ||
        std::fabs(bottomBendX) > 1e-6f || std::fabs(bottomBendY) > 1e-6f ||
        std::fabs(leftBendX) > 1e-6f || std::fabs(leftBendY) > 1e-6f ||
        std::fabs(rightBendX) > 1e-6f || std::fabs(rightBendY) > 1e-6f;

    std::vector<float> luTable;
    std::vector<float> bumpUTable;
    if (hasBend) {
        luTable.resize(static_cast<size_t>(outW));
        bumpUTable.resize(static_cast<size_t>(outW));
        const float invW = (outW <= 1) ? 0.0f : (1.0f / static_cast<float>(outW - 1));
        for (int x = 0; x < outW; ++x) {
            const float lu = clampf(static_cast<float>(x) * invW, 0.0f, 1.0f);
            luTable[static_cast<size_t>(x)] = lu;
            bumpUTable[static_cast<size_t>(x)] = 4.0f * lu * (1.0f - lu);
        }
    }

    const float maxSrcX = static_cast<float>(std::max(0, sw - 1));
    const float maxSrcY = static_cast<float>(std::max(0, sh - 1));
    const float invH = (outH <= 1) ? 0.0f : (1.0f / static_cast<float>(outH - 1));

    auto processRows = [&](int yStart, int yEnd) {
        for (int y = yStart; y < yEnd; ++y) {
            const AxisSample& sy = ySamples[static_cast<size_t>(y)];
            const float* rX0 = interX.data() + static_cast<size_t>(sy.base) * outW;
            const float* rX1 = rX0 + outW;
            const float* rX2 = rX1 + outW;
            const float* rX3 = rX2 + outW;
            const float* rY0 = interY.data() + static_cast<size_t>(sy.base) * outW;
            const float* rY1 = rY0 + outW;
            const float* rY2 = rY1 + outW;
            const float* rY3 = rY2 + outW;
            const float wy0 = sy.w[0];
            const float wy1 = sy.w[1];
            const float wy2 = sy.w[2];
            const float wy3 = sy.w[3];

            const float lv = hasBend ? clampf(static_cast<float>(y) * invH, 0.0f, 1.0f) : 0.0f;
            const float bumpV = hasBend ? (4.0f * lv * (1.0f - lv)) : 0.0f;
            const float tbX = hasBend ? ((1.0f - lv) * topBendX + lv * bottomBendX) : 0.0f;
            const float tbY = hasBend ? ((1.0f - lv) * topBendY + lv * bottomBendY) : 0.0f;

            uint8_t* dstRow = dstBmp.rowPtr(y);
            for (int x = 0; x < outW; ++x) {
                float nx = rX0[x] * wy0 + rX1[x] * wy1 + rX2[x] * wy2 + rX3[x] * wy3;
                float ny = rY0[x] * wy0 + rY1[x] * wy1 + rY2[x] * wy2 + rY3[x] * wy3;
                if (hasBend) {
                    const float lu = luTable[static_cast<size_t>(x)];
                    const float bU = bumpUTable[static_cast<size_t>(x)];
                    nx += bU * tbX + bumpV * ((1.0f - lu) * leftBendX + lu * rightBendX);
                    ny += bU * tbY + bumpV * ((1.0f - lu) * leftBendY + lu * rightBendY);
                }
                const float px = clampf(nx, 0.0f, 1.0f) * maxSrcX;
                const float py = clampf(ny, 0.0f, 1.0f) * maxSrcY;
                if (useBilinear) {
                    sampleRgbaBilinear(srcData, srcStride, sw, sh, px, py, dstRow + x * 4);
                } else {
                    sampleRgbaCatmullRom(srcData, srcStride, sw, sh, px, py, dstRow + x * 4);
                }
            }
        }
    };

    // 5. Parallelize across all CPU cores for large output bitmaps. Rows are independent, so
    // 32-row chunks pulled dynamically (big cores take more) give output identical to one thread.
    const size_t totalPixels = static_cast<size_t>(outW) * outH;
    if (totalPixels >= 500000u) {
        parallelForChunks(outH, 32, kMaxPixelThreads, processRows);
    } else {
        processRows(0, outH);
    }

    return true;
}

} // namespace yaps
