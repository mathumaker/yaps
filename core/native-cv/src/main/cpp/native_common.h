/*
 * YAPS Native CV Core — Common Utilities (Apache-2.0)
 * Zero external header dependencies: NDK jnigraphics, log, m, z + C++20 STL only.
 */
#pragma once

#if defined(__ANDROID__)
#include <android/bitmap.h>
#include <android/log.h>
#else
// yaps-desktop (PC Link): the JVM-side android.graphics.Bitmap shim keeps its pixels in a direct
// ByteBuffer with the same layout as an Android bitmap (RGBA_8888 or A_8, row stride in bytes).
#include <cstdint>
enum { ANDROID_BITMAP_RESULT_SUCCESS = 0 };
enum { ANDROID_BITMAP_FORMAT_NONE = 0, ANDROID_BITMAP_FORMAT_RGBA_8888 = 1, ANDROID_BITMAP_FORMAT_A_8 = 8 };
struct AndroidBitmapInfo {
    uint32_t width;
    uint32_t height;
    uint32_t stride;
    int32_t format;
    uint32_t flags;
};
#endif
#include <jni.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <deque>
#include <limits>
#include <numeric>
#include <thread>
#include <vector>

namespace yaps {

// Runs fn(begin, end) over [0, count) in contiguous chunks of `chunk` items, pulled dynamically
// by up to `maxThreads` threads (the calling thread included), so fast big cores take more work
// than little cores on big.LITTLE phones. Every item is processed exactly once by exactly the
// same code as a serial loop, so results are bit-identical to the single-threaded path as long
// as fn(begin, end) only writes items in [begin, end).
inline int plannedParallelWorkers(int count, int chunk, int maxThreads) {
    if (count <= 0) return 1;
    chunk = std::max(1, chunk);
    const int numChunks = (count + chunk - 1) / chunk;
    const unsigned int hw = std::thread::hardware_concurrency();
    return std::max(1, std::min(std::min(maxThreads, static_cast<int>(hw == 0 ? 1u : hw)), numChunks));
}

// Same as parallelForChunks, but fn(worker, begin, end) also receives a stable worker index in
// [0, plannedParallelWorkers(count, chunk, maxThreads)) for per-worker scratch buffers.
template <typename Fn>
inline void parallelForChunksIndexed(int count, int chunk, int maxThreads, Fn&& fn) {
    if (count <= 0) return;
    chunk = std::max(1, chunk);
    const int numChunks = (count + chunk - 1) / chunk;
    const int threads = plannedParallelWorkers(count, chunk, maxThreads);
    if (threads <= 1) {
        fn(0, 0, count);
        return;
    }
    std::atomic<int> next{0};
    auto worker = [&](int workerIndex) {
        while (true) {
            const int c = next.fetch_add(1, std::memory_order_relaxed);
            if (c >= numChunks) break;
            const int b = c * chunk;
            fn(workerIndex, b, std::min(count, b + chunk));
        }
    };
    std::vector<std::thread> pool;
    pool.reserve(static_cast<size_t>(threads - 1));
    for (int t = 1; t < threads; ++t) pool.emplace_back(worker, t);
    worker(0);
    for (auto& th : pool) th.join();
}

template <typename Fn>
inline void parallelForChunks(int count, int chunk, int maxThreads, Fn&& fn) {
    parallelForChunksIndexed(count, chunk, maxThreads, [&](int, int b, int e) { fn(b, e); });
}

// Upper bound on worker threads for full-resolution per-pixel passes (8-core phones get 8).
constexpr int kMaxPixelThreads = 8;

constexpr float kPi = 3.14159265358979323846f;
constexpr float kDegToRad = kPi / 180.0f;
constexpr float kRadToDeg = 180.0f / kPi;

inline float clampf(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

inline int clampi(int v, int lo, int hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

inline uint8_t clampu8(float v) {
    if (v <= 0.0f) return 0;
    if (v >= 255.0f) return 255;
    return static_cast<uint8_t>(v + 0.5f);
}

inline uint8_t clampu8i(int v) {
    if (v <= 0) return 0;
    if (v >= 255) return 255;
    return static_cast<uint8_t>(v);
}

inline float rgbToLuma(uint8_t r, uint8_t g, uint8_t b) {
    return 0.299f * r + 0.587f * g + 0.114f * b;
}

// RAII wrapper for AndroidBitmap pixel locking with stride safety.
struct BitmapGuard {
    JNIEnv* env = nullptr;
    jobject bitmap = nullptr;
    AndroidBitmapInfo info{};
    void* pixels = nullptr;
    bool locked = false;

#if defined(__ANDROID__)
    BitmapGuard(JNIEnv* e, jobject bmp) : env(e), bitmap(bmp) {
        if (!env || !bitmap) return;
        if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
            return;
        }
        if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) {
            pixels = nullptr;
            return;
        }
        locked = (pixels != nullptr);
    }

    ~BitmapGuard() {
        if (locked && env && bitmap) {
            AndroidBitmap_unlockPixels(env, bitmap);
        }
    }
#else
    BitmapGuard(JNIEnv* e, jobject bmp) : env(e), bitmap(bmp) {
        if (!env || !bitmap) return;
        jclass cls = env->GetObjectClass(bitmap);
        jfieldID fBuf = env->GetFieldID(cls, "jniPixels", "Ljava/nio/ByteBuffer;");
        jfieldID fW = env->GetFieldID(cls, "jniWidth", "I");
        jfieldID fH = env->GetFieldID(cls, "jniHeight", "I");
        jfieldID fS = env->GetFieldID(cls, "jniStride", "I");
        jfieldID fF = env->GetFieldID(cls, "jniFormat", "I");
        if (!fBuf || !fW || !fH || !fS || !fF) {
            env->ExceptionClear();
            env->DeleteLocalRef(cls);
            return;
        }
        jobject buf = env->GetObjectField(bitmap, fBuf);
        info.width = static_cast<uint32_t>(env->GetIntField(bitmap, fW));
        info.height = static_cast<uint32_t>(env->GetIntField(bitmap, fH));
        info.stride = static_cast<uint32_t>(env->GetIntField(bitmap, fS));
        info.format = env->GetIntField(bitmap, fF);
        info.flags = 0;
        pixels = buf ? env->GetDirectBufferAddress(buf) : nullptr;
        if (buf) env->DeleteLocalRef(buf);
        env->DeleteLocalRef(cls);
        locked = (pixels != nullptr);
    }

    ~BitmapGuard() = default;
#endif

    BitmapGuard(const BitmapGuard&) = delete;
    BitmapGuard& operator=(const BitmapGuard&) = delete;

    bool isValidRgba() const {
        return locked && info.format == ANDROID_BITMAP_FORMAT_RGBA_8888 &&
               info.width > 0 && info.height > 0;
    }

    bool isValidAlpha8() const {
        return locked && info.format == ANDROID_BITMAP_FORMAT_A_8 &&
               info.width > 0 && info.height > 0;
    }

    int width() const { return static_cast<int>(info.width); }
    int height() const { return static_cast<int>(info.height); }
    size_t stride() const { return static_cast<size_t>(info.stride); }

    uint8_t* rowPtr(int y) const {
        return static_cast<uint8_t*>(pixels) + static_cast<size_t>(y) * stride();
    }
};

#if !defined(__ANDROID__)
// yaps-desktop only: lets the PC offload the full-resolution tone pass of applyDocumentFilter
// (AUTO_CLEAN, MAGIC_COLOR, SOFT_GRAYSCALE, WHITEBOARD) to the GPU with identical arithmetic.
// Nothing registers a hook on Android; returning false keeps the CPU path.
struct DesktopToneParams {
    const uint8_t* src;
    uint8_t* dst;
    int W, H;
    int srcStride, dstStride;
    int ordinal;
    bool runWaterFilling;
    const float* wfR;
    const float* wfG;
    const float* wfB;
    const float* photoMask;
    int dw, dh;
    float dScaleX, dScaleY;
    float wpR, wpG, wpB, blackAnchor;
    float autoScaleR, autoScaleG, autoScaleB, grayScale;
    float intensity, contrast, brightness;
};
using DesktopToneHook = bool (*)(const DesktopToneParams&);
// yaps-desktop only: GPU version of warpBitmapWithMeshExact's prefilter + resampling (steps 4-5).
struct DesktopMeshWarpParams {
    const uint8_t* src;
    int srcStride, sw, sh;
    uint8_t* dst;
    int dstStride, outW, outH;
    const float* interX;   // pRows x outW
    const float* interY;
    int pRows;
    const int* yBase;      // outH
    const float* yW;       // outH x 4
    float linearScale;
    float topBendX, topBendY, bottomBendX, bottomBendY, leftBendX, leftBendY, rightBendX, rightBendY;
};
using DesktopMeshWarpHook = bool (*)(const DesktopMeshWarpParams&);
inline DesktopMeshWarpHook& desktopMeshWarpHook() {
    static DesktopMeshWarpHook hook = nullptr;
    return hook;
}
// yaps-desktop only: GPU version of segmentMrc3Layer's normalized-luma + Sauvola text mask.
struct DesktopMrcMaskParams {
    const uint8_t* src;
    int srcStride, W, H;
    const float* bgLuma;
    const float* photoMask;
    int qw, qh;
    float scaleX, scaleY;
    int radius;
    uint8_t* mask;  // W x H, 0/1
};
using DesktopMrcMaskHook = bool (*)(const DesktopMrcMaskParams&);
inline DesktopMrcMaskHook& desktopMrcMaskHook() {
    static DesktopMrcMaskHook hook = nullptr;
    return hook;
}
// yaps-desktop only: GPU version of segmentMrc3Layer steps 1 + 2 + the commit pass (photo mask and
// illumination field when bgLuma/photoMask are null, text mask, 1-bit packing, ink statistics,
// background/foreground cell sums) with every intermediate kept on the GPU. Sums are integers and
// every float/double operation runs in the CPU's order, so the results are bit-identical.
struct DesktopMrcCommitParams {
    const uint8_t* src;
    int srcStride, W, H;
    const float* bgLuma;
    const float* photoMask;
    int qw, qh;
    float scaleX, scaleY;
    int radius;
    int bgW, bgH, fgW, fgH;
    uint8_t* packed;                 // rowBytes x H, zero-initialised by the caller
    double* bgSum[3];                // bgW x bgH, zero-initialised
    int* bgCnt;
    double* fgSum[3];                // fgW x fgH, zero-initialised
    int* fgCnt;
    int64_t inkCount, neutralInkCount;  // written by the hook
    double inkSum[3];
    int photoAreaPercent;               // written when bgLuma == nullptr (the hook also runs step 1)
};
using DesktopMrcCommitHook = bool (*)(DesktopMrcCommitParams&);
inline DesktopMrcCommitHook& desktopMrcCommitHook() {
    static DesktopMrcCommitHook hook = nullptr;
    return hook;
}
// yaps-desktop only: GPU version of the Water-Filling Jacobi iterations (3 channels at once).
struct DesktopWaterFillParams {
    int w, h, iterations;
    const float* localEnv[3];
    const float* hSurf[3];
    const float* init[3];   // buf[c][0]
    float* out[3];          // buf[c][iterations & 1], receives the final state
};
using DesktopWaterFillHook = bool (*)(const DesktopWaterFillParams&);
inline DesktopWaterFillHook& desktopWaterFillHook() {
    static DesktopWaterFillHook hook = nullptr;
    return hook;
}
inline DesktopToneHook& desktopToneHook() {
    static DesktopToneHook hook = nullptr;
    return hook;
}
#endif

// Fast sRGB <-> CIE Lab (D65) with LUTs
inline const std::array<float, 256>& srgbToLinearLut() {
    static const std::array<float, 256> lut = []() {
        std::array<float, 256> table{};
        for (int i = 0; i < 256; ++i) {
            float c = i / 255.0f;
            table[i] = (c <= 0.04045f) ? (c / 12.92f) : std::pow((c + 0.055f) / 1.055f, 2.4f);
        }
        return table;
    }();
    return lut;
}

inline uint8_t linearToSrgbU8(float c) {
    c = clampf(c, 0.0f, 1.0f);
    float s = (c <= 0.0031308f) ? (12.92f * c) : (1.055f * std::pow(c, 1.0f / 2.4f) - 0.055f);
    return clampu8(s * 255.0f);
}

inline float labF(float t) {
    constexpr float kDelta3 = 0.008856451679035631f; // (6/29)^3
    constexpr float kFactor = 7.787037037037037f;    // 1 / (3 * (6/29)^2)
    constexpr float kOffset = 16.0f / 116.0f;
    return (t > kDelta3) ? std::cbrtf(t) : (kFactor * t + kOffset);
}

inline float labInvF(float t) {
    constexpr float kDelta = 6.0f / 29.0f;
    constexpr float kDelta2x3 = 3.0f * kDelta * kDelta;
    constexpr float kOffset = 4.0f / 29.0f;
    return (t > kDelta) ? (t * t * t) : (kDelta2x3 * (t - kOffset));
}

inline void rgbToLab(uint8_t r, uint8_t g, uint8_t b, float& L, float& a, float& bb) {
    const auto& lut = srgbToLinearLut();
    float rl = lut[r];
    float gl = lut[g];
    float bl = lut[b];
    // D65 sRGB -> XYZ normalized by reference white (0.95047, 1.00000, 1.08883)
    float x = (0.4124564f * rl + 0.3575761f * gl + 0.1804375f * bl) / 0.95047f;
    float y = (0.2126729f * rl + 0.7151522f * gl + 0.0721750f * bl);
    float z = (0.0193339f * rl + 0.1191920f * gl + 0.9503041f * bl) / 1.08883f;
    float fx = labF(x);
    float fy = labF(y);
    float fz = labF(z);
    L = 116.0f * fy - 16.0f;
    a = 500.0f * (fx - fy);
    bb = 200.0f * (fy - fz);
}

inline void labToRgb(float L, float a, float bb, uint8_t& r, uint8_t& g, uint8_t& b) {
    float fy = (L + 16.0f) / 116.0f;
    float fx = fy + a / 500.0f;
    float fz = fy - bb / 200.0f;
    float x = 0.95047f * labInvF(fx);
    float y = labInvF(fy);
    float z = 1.08883f * labInvF(fz);
    float rl =  3.2404542f * x - 1.5371385f * y - 0.4985314f * z;
    float gl = -0.9692660f * x + 1.8760108f * y + 0.0415560f * z;
    float bl =  0.0556434f * x - 0.2040259f * y + 1.0572252f * z;
    r = linearToSrgbU8(rl);
    g = linearToSrgbU8(gl);
    b = linearToSrgbU8(bl);
}

// Bilinear RGB sample from RGBA_8888 bitmap
inline void sampleRgbaBilinear(
    const BitmapGuard& bmp,
    float x,
    float y,
    float& r,
    float& g,
    float& b
) {
    const int w = bmp.width();
    const int h = bmp.height();
    x = clampf(x, 0.0f, static_cast<float>(w - 1));
    y = clampf(y, 0.0f, static_cast<float>(h - 1));
    const int x0 = static_cast<int>(x);
    const int y0 = static_cast<int>(y);
    const int x1 = std::min(x0 + 1, w - 1);
    const int y1 = std::min(y0 + 1, h - 1);
    const float fx = x - x0;
    const float fy = y - y0;

    const uint8_t* row0 = bmp.rowPtr(y0);
    const uint8_t* row1 = bmp.rowPtr(y1);
    const uint8_t* p00 = row0 + x0 * 4;
    const uint8_t* p10 = row0 + x1 * 4;
    const uint8_t* p01 = row1 + x0 * 4;
    const uint8_t* p11 = row1 + x1 * 4;

    const float w00 = (1.0f - fx) * (1.0f - fy);
    const float w10 = fx * (1.0f - fy);
    const float w01 = (1.0f - fx) * fy;
    const float w11 = fx * fy;

    r = p00[0] * w00 + p10[0] * w10 + p01[0] * w01 + p11[0] * w11;
    g = p00[1] * w00 + p10[1] * w10 + p01[1] * w01 + p11[1] * w11;
    b = p00[2] * w00 + p10[2] * w10 + p01[2] * w01 + p11[2] * w11;
}

inline float sampleFloatBilinear(const float* data, int w, int h, float x, float y) {
    x = clampf(x, 0.0f, static_cast<float>(w - 1));
    y = clampf(y, 0.0f, static_cast<float>(h - 1));
    int x0 = static_cast<int>(x);
    int y0 = static_cast<int>(y);
    int x1 = std::min(x0 + 1, w - 1);
    int y1 = std::min(y0 + 1, h - 1);
    float fx = x - x0;
    float fy = y - y0;
    float v00 = data[y0 * w + x0];
    float v10 = data[y0 * w + x1];
    float v01 = data[y1 * w + x0];
    float v11 = data[y1 * w + x1];
    return (v00 * (1.0f - fx) + v10 * fx) * (1.0f - fy) +
           (v01 * (1.0f - fx) + v11 * fx) * fy;
}

// O(1) per-pixel separable sliding-window max/min morphological filter via monotonic deque
inline void morphFilter1DMax(const float* src, float* dst, int len, int stride, int radius) {
    std::vector<int> dq(static_cast<size_t>(len));
    int head = 0, tail = 0;
    int r = std::max(1, radius);
    int nextPush = 0;
    for (int i = 0; i < len; ++i) {
        int winRight = std::min(len - 1, i + r);
        while (nextPush <= winRight) {
            float v = src[nextPush * stride];
            while (tail > head && src[dq[tail - 1] * stride] <= v) {
                --tail;
            }
            dq[tail++] = nextPush++;
        }
        int winLeft = i - r;
        while (head < tail && dq[head] < winLeft) {
            ++head;
        }
        dst[i * stride] = src[dq[head] * stride];
    }
}

inline void morphFilter1DMin(const float* src, float* dst, int len, int stride, int radius) {
    std::vector<int> dq(static_cast<size_t>(len));
    int head = 0, tail = 0;
    int r = std::max(1, radius);
    int nextPush = 0;
    for (int i = 0; i < len; ++i) {
        int winRight = std::min(len - 1, i + r);
        while (nextPush <= winRight) {
            float v = src[nextPush * stride];
            while (tail > head && src[dq[tail - 1] * stride] >= v) {
                --tail;
            }
            dq[tail++] = nextPush++;
        }
        int winLeft = i - r;
        while (head < tail && dq[head] < winLeft) {
            ++head;
        }
        dst[i * stride] = src[dq[head] * stride];
    }
}

inline void morphDilate2D(const std::vector<float>& src, std::vector<float>& dst, int w, int h, int radius) {
    std::vector<float> tmp(static_cast<size_t>(w) * h);
    dst.resize(static_cast<size_t>(w) * h);
    for (int y = 0; y < h; ++y) {
        morphFilter1DMax(src.data() + y * w, tmp.data() + y * w, w, 1, radius);
    }
    for (int x = 0; x < w; ++x) {
        morphFilter1DMax(tmp.data() + x, dst.data() + x, h, w, radius);
    }
}

inline void morphErode2D(const std::vector<float>& src, std::vector<float>& dst, int w, int h, int radius) {
    std::vector<float> tmp(static_cast<size_t>(w) * h);
    dst.resize(static_cast<size_t>(w) * h);
    for (int y = 0; y < h; ++y) {
        morphFilter1DMin(src.data() + y * w, tmp.data() + y * w, w, 1, radius);
    }
    for (int x = 0; x < w; ++x) {
        morphFilter1DMin(tmp.data() + x, dst.data() + x, h, w, radius);
    }
}

inline void morphClose2D(const std::vector<float>& src, std::vector<float>& dst, int w, int h, int radius) {
    std::vector<float> dilated;
    morphDilate2D(src, dilated, w, h, radius);
    morphErode2D(dilated, dst, w, h, radius);
}

inline void morphOpen2D(const std::vector<float>& src, std::vector<float>& dst, int w, int h, int radius) {
    std::vector<float> eroded;
    morphErode2D(src, eroded, w, h, radius);
    morphDilate2D(eroded, dst, w, h, radius);
}

// Fast O(1) separable box blur
inline void boxBlur2D(const std::vector<float>& src, std::vector<float>& dst, int w, int h, int radius) {
    if (radius <= 0) {
        dst = src;
        return;
    }
    std::vector<float> tmp(static_cast<size_t>(w) * h);
    dst.resize(static_cast<size_t>(w) * h);

    // Horizontal pass
    for (int y = 0; y < h; ++y) {
        const float* srow = src.data() + y * w;
        float* drow = tmp.data() + y * w;
        double acc = 0.0;
        int count = 0;
        for (int x = 0; x <= std::min(radius, w - 1); ++x) {
            acc += srow[x];
            ++count;
        }
        for (int x = 0; x < w; ++x) {
            drow[x] = static_cast<float>(acc / count);
            int rightAdd = x + radius + 1;
            if (rightAdd < w) {
                acc += srow[rightAdd];
                ++count;
            }
            int leftRem = x - radius;
            if (leftRem >= 0) {
                acc -= srow[leftRem];
                --count;
            }
        }
    }

    // Vertical pass
    for (int x = 0; x < w; ++x) {
        double acc = 0.0;
        int count = 0;
        for (int y = 0; y <= std::min(radius, h - 1); ++y) {
            acc += tmp[y * w + x];
            ++count;
        }
        for (int y = 0; y < h; ++y) {
            dst[y * w + x] = static_cast<float>(acc / count);
            int botAdd = y + radius + 1;
            if (botAdd < h) {
                acc += tmp[botAdd * w + x];
                ++count;
            }
            int topRem = y - radius;
            if (topRem >= 0) {
                acc -= tmp[topRem * w + x];
                --count;
            }
        }
    }
}

// Exact O(W*H) Felzenszwalb-Huttenlocher 2D squared Euclidean Distance Transform.
// Input binary mask: computes squared distance from each pixel with mask != 0 to nearest mask == 0 pixel.
inline void edt1D(const float* f, float* d, int n, std::vector<int>& v, std::vector<float>& z) {
    int k = 0;
    v[0] = 0;
    z[0] = -1e20f;
    z[1] = 1e20f;
    for (int q = 1; q < n; ++q) {
        float s = ((f[q] + static_cast<float>(q * q)) - (f[v[k]] + static_cast<float>(v[k] * v[k]))) /
                  (2.0f * (q - v[k]));
        while (s <= z[k] && k > 0) {
            --k;
            s = ((f[q] + static_cast<float>(q * q)) - (f[v[k]] + static_cast<float>(v[k] * v[k]))) /
                (2.0f * (q - v[k]));
        }
        ++k;
        v[k] = q;
        z[k] = s;
        z[k + 1] = 1e20f;
    }
    k = 0;
    for (int q = 0; q < n; ++q) {
        while (z[k + 1] < static_cast<float>(q)) {
            ++k;
        }
        float diff = static_cast<float>(q - v[k]);
        d[q] = diff * diff + f[v[k]];
    }
}

inline void computeSquaredEdtInside(const std::vector<uint8_t>& mask, int w, int h, std::vector<float>& outSqDist) {
    constexpr float kInf = 1e12f;
    const size_t n = static_cast<size_t>(w) * h;
    outSqDist.resize(n);
    std::vector<float> tmp(n);
    int maxDim = std::max(w, h);
    std::vector<float> f(maxDim), d(maxDim);
    std::vector<int> v(maxDim);
    std::vector<float> z(maxDim + 1);

    // Along columns
    for (int x = 0; x < w; ++x) {
        for (int y = 0; y < h; ++y) {
            f[y] = (mask[y * w + x] == 0) ? 0.0f : kInf;
        }
        edt1D(f.data(), d.data(), h, v, z);
        for (int y = 0; y < h; ++y) {
            tmp[y * w + x] = d[y];
        }
    }
    // Along rows
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            f[x] = tmp[y * w + x];
        }
        edt1D(f.data(), d.data(), w, v, z);
        for (int x = 0; x < w; ++x) {
            outSqDist[y * w + x] = d[x];
        }
    }
}

// Gaussian elimination with partial pivoting for small dense systems A*x = b (A is n*n row-major).
inline bool solveLinearSystem(int n, std::vector<double>& A, std::vector<double>& b, std::vector<double>& x) {
    x.assign(static_cast<size_t>(n), 0.0);
    for (int col = 0; col < n; ++col) {
        int pivot = col;
        double maxAbs = std::fabs(A[col * n + col]);
        for (int row = col + 1; row < n; ++row) {
            double v = std::fabs(A[row * n + col]);
            if (v > maxAbs) {
                maxAbs = v;
                pivot = row;
            }
        }
        if (maxAbs < 1e-12) return false;
        if (pivot != col) {
            for (int k = col; k < n; ++k) {
                std::swap(A[col * n + k], A[pivot * n + k]);
            }
            std::swap(b[col], b[pivot]);
        }
        double diag = A[col * n + col];
        for (int row = col + 1; row < n; ++row) {
            double factor = A[row * n + col] / diag;
            A[row * n + col] = 0.0;
            for (int k = col + 1; k < n; ++k) {
                A[row * n + k] -= factor * A[col * n + k];
            }
            b[row] -= factor * b[col];
        }
    }
    for (int row = n - 1; row >= 0; --row) {
        double sum = b[row];
        for (int k = row + 1; k < n; ++k) {
            sum -= A[row * n + k] * x[k];
        }
        x[row] = sum / A[row * n + row];
    }
    return true;
}

// 3x3 symmetric Jacobi eigendecomposition (returns eigenvectors as columns of V).
inline void jacobiEigen3x3(const double M[3][3], double evals[3], double V[3][3]) {
    double A[3][3];
    for (int i = 0; i < 3; ++i) {
        for (int j = 0; j < 3; ++j) {
            A[i][j] = M[i][j];
            V[i][j] = (i == j) ? 1.0 : 0.0;
        }
    }
    for (int iter = 0; iter < 32; ++iter) {
        int p = 0, q = 1;
        double maxOff = std::fabs(A[0][1]);
        if (std::fabs(A[0][2]) > maxOff) { p = 0; q = 2; maxOff = std::fabs(A[0][2]); }
        if (std::fabs(A[1][2]) > maxOff) { p = 1; q = 2; maxOff = std::fabs(A[1][2]); }
        if (maxOff < 1e-13) break;

        double app = A[p][p], aqq = A[q][q], apq = A[p][q];
        double tau = (aqq - app) / (2.0 * apq);
        double t = (tau >= 0.0)
            ? (1.0 / (tau + std::sqrt(1.0 + tau * tau)))
            : (-1.0 / (-tau + std::sqrt(1.0 + tau * tau)));
        double c = 1.0 / std::sqrt(1.0 + t * t);
        double s = t * c;

        A[p][p] = app - t * apq;
        A[q][q] = aqq + t * apq;
        A[p][q] = A[q][p] = 0.0;
        for (int r = 0; r < 3; ++r) {
            if (r != p && r != q) {
                double arp = A[r][p], arq = A[r][q];
                A[r][p] = A[p][r] = c * arp - s * arq;
                A[r][q] = A[q][r] = s * arp + c * arq;
            }
        }
        for (int r = 0; r < 3; ++r) {
            double vrp = V[r][p], vrq = V[r][q];
            V[r][p] = c * vrp - s * vrq;
            V[r][q] = s * vrp + c * vrq;
        }
    }
    evals[0] = A[0][0];
    evals[1] = A[1][1];
    evals[2] = A[2][2];
}

inline void mul3x3(const double A[9], const double B[9], double C[9]) {
    for (int r = 0; r < 3; ++r) {
        for (int c = 0; c < 3; ++c) {
            C[r * 3 + c] = A[r * 3 + 0] * B[0 * 3 + c] +
                           A[r * 3 + 1] * B[1 * 3 + c] +
                           A[r * 3 + 2] * B[2 * 3 + c];
        }
    }
}

inline bool inv3x3(const double m[9], double inv[9]) {
    double c00 =  (m[4] * m[8] - m[5] * m[7]);
    double c01 = -(m[3] * m[8] - m[5] * m[6]);
    double c02 =  (m[3] * m[7] - m[4] * m[6]);
    double det = m[0] * c00 + m[1] * c01 + m[2] * c02;
    if (std::fabs(det) < 1e-14) return false;
    double invDet = 1.0 / det;
    inv[0] = c00 * invDet;
    inv[1] = -(m[1] * m[8] - m[2] * m[7]) * invDet;
    inv[2] =  (m[1] * m[5] - m[2] * m[4]) * invDet;
    inv[3] = c01 * invDet;
    inv[4] =  (m[0] * m[8] - m[2] * m[6]) * invDet;
    inv[5] = -(m[0] * m[5] - m[2] * m[3]) * invDet;
    inv[6] = c02 * invDet;
    inv[7] = -(m[0] * m[7] - m[1] * m[6]) * invDet;
    inv[8] =  (m[0] * m[4] - m[1] * m[3]) * invDet;
    return true;
}

} // namespace yaps
