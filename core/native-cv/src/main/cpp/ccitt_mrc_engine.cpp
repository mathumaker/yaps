/*
 * YAPS Native CV Core — Exact ITU-T T.6 CCITT Group 4 & 3-Layer MRC Engine (Apache-2.0)
 */
#include "ccitt_mrc_engine.h"

#include <mutex>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <vector>

namespace yaps {

namespace {

struct HuffCode {
    uint16_t bits;
    uint8_t len;
};

// ITU-T Rec. T.4 / T.6 White Terminating Codes (0..63)
constexpr HuffCode kWhiteTerm[64] = {
    {0x35, 8}, {0x07, 6}, {0x07, 4}, {0x08, 4}, {0x0B, 4}, {0x0C, 4}, {0x0E, 4}, {0x0F, 4},
    {0x13, 5}, {0x14, 5}, {0x07, 5}, {0x08, 5}, {0x08, 6}, {0x03, 6}, {0x34, 6}, {0x35, 6},
    {0x2A, 6}, {0x2B, 6}, {0x27, 7}, {0x0C, 7}, {0x08, 7}, {0x17, 7}, {0x03, 7}, {0x04, 7},
    {0x28, 7}, {0x2B, 7}, {0x13, 7}, {0x24, 7}, {0x18, 7}, {0x02, 8}, {0x03, 8}, {0x1A, 8},
    {0x1B, 8}, {0x12, 8}, {0x13, 8}, {0x14, 8}, {0x15, 8}, {0x16, 8}, {0x17, 8}, {0x28, 8},
    {0x29, 8}, {0x2A, 8}, {0x2B, 8}, {0x2C, 8}, {0x2D, 8}, {0x04, 8}, {0x05, 8}, {0x0A, 8},
    {0x0B, 8}, {0x52, 8}, {0x53, 8}, {0x54, 8}, {0x55, 8}, {0x24, 8}, {0x25, 8}, {0x58, 8},
    {0x59, 8}, {0x5A, 8}, {0x5B, 8}, {0x4A, 8}, {0x4B, 8}, {0x32, 8}, {0x33, 8}, {0x34, 8}
};

// ITU-T Rec. T.4 / T.6 White Make-Up Codes (index 0 = 64, ..., index 26 = 1728)
constexpr HuffCode kWhiteMakeUp[27] = {
    {0x1B, 5}, {0x12, 5}, {0x17, 6}, {0x37, 7}, {0x36, 8}, {0x37, 8}, {0x64, 8}, {0x65, 8},
    {0x68, 8}, {0x67, 8}, {0xCC, 9}, {0xCD, 9}, {0xD2, 9}, {0xD3, 9}, {0xD4, 9}, {0xD5, 9},
    {0xD6, 9}, {0xD7, 9}, {0xD8, 9}, {0xD9, 9}, {0xDA, 9}, {0xDB, 9}, {0x98, 9}, {0x99, 9},
    {0x9A, 9}, {0x18, 6}, {0x9B, 9}
};

// ITU-T Rec. T.4 / T.6 Black Terminating Codes (0..63)
constexpr HuffCode kBlackTerm[64] = {
    {0x37, 10}, {0x02, 3},  {0x03, 2},  {0x02, 2},  {0x03, 3},  {0x03, 4},  {0x02, 4},  {0x03, 5},
    {0x05, 6},  {0x04, 6},  {0x04, 7},  {0x05, 7},  {0x07, 7},  {0x04, 8},  {0x07, 8},  {0x18, 9},
    {0x17, 10}, {0x18, 10}, {0x08, 10}, {0x67, 11}, {0x68, 11}, {0x6C, 11}, {0x37, 11}, {0x28, 11},
    {0x17, 11}, {0x18, 11}, {0xCA, 12}, {0xCB, 12}, {0xCC, 12}, {0xCD, 12}, {0x68, 12}, {0x69, 12},
    {0x6A, 12}, {0x6B, 12}, {0xD2, 12}, {0xD3, 12}, {0xD4, 12}, {0xD5, 12}, {0xD6, 12}, {0xD7, 12},
    {0x6C, 12}, {0x6D, 12}, {0xDA, 12}, {0xDB, 12}, {0x54, 12}, {0x55, 12}, {0x56, 12}, {0x57, 12},
    {0x64, 12}, {0x65, 12}, {0x52, 12}, {0x53, 12}, {0x24, 12}, {0x37, 12}, {0x38, 12}, {0x27, 12},
    {0x28, 12}, {0x58, 12}, {0x59, 12}, {0x2B, 12}, {0x2C, 12}, {0x5A, 12}, {0x66, 12}, {0x67, 12}
};

// ITU-T Rec. T.4 / T.6 Black Make-Up Codes (index 0 = 64, ..., index 26 = 1728)
constexpr HuffCode kBlackMakeUp[27] = {
    {0x0F, 10}, {0xC8, 12}, {0xC9, 12}, {0x5B, 12}, {0x33, 12}, {0x34, 12}, {0x35, 12}, {0x6C, 13},
    {0x6D, 13}, {0x4A, 13}, {0x4B, 13}, {0x4C, 13}, {0x4D, 13}, {0x72, 13}, {0x73, 13}, {0x74, 13},
    {0x75, 13}, {0x76, 13}, {0x77, 13}, {0x52, 13}, {0x53, 13}, {0x54, 13}, {0x55, 13}, {0x5A, 13},
    {0x5B, 13}, {0x64, 13}, {0x65, 13}
};

// Extended Make-Up Codes shared by White and Black (index 0 = 1792, ..., index 12 = 2560)
constexpr HuffCode kExtendedMakeUp[13] = {
    {0x08, 11}, {0x0C, 11}, {0x0D, 11}, {0x12, 12}, {0x13, 12}, {0x14, 12}, {0x15, 12},
    {0x16, 12}, {0x17, 12}, {0x1C, 12}, {0x1D, 12}, {0x1E, 12}, {0x1F, 12}
};

class BitWriter {
public:
    explicit BitWriter(size_t reserveBytes) {
        buf_.reserve(reserveBytes);
    }

    inline void writeBits(uint32_t code, int len) {
        acc_ = (acc_ << len) | (code & ((1u << len) - 1u));
        bits_ += len;
        while (bits_ >= 8) {
            bits_ -= 8;
            buf_.push_back(static_cast<uint8_t>((acc_ >> bits_) & 0xFFu));
        }
    }

    inline void writeRun(int runLen, bool isBlack) {
        while (runLen >= 2560) {
            writeBits(kExtendedMakeUp[12].bits, kExtendedMakeUp[12].len);
            runLen -= 2560;
        }
        if (runLen >= 1792) {
            int idx = (runLen - 1792) / 64;
            writeBits(kExtendedMakeUp[idx].bits, kExtendedMakeUp[idx].len);
            runLen -= (1792 + idx * 64);
        } else if (runLen >= 64) {
            int idx = (runLen / 64) - 1;
            const HuffCode& mc = isBlack ? kBlackMakeUp[idx] : kWhiteMakeUp[idx];
            writeBits(mc.bits, mc.len);
            runLen -= (idx + 1) * 64;
        }
        const HuffCode& tc = isBlack ? kBlackTerm[runLen] : kWhiteTerm[runLen];
        writeBits(tc.bits, tc.len);
    }

    std::vector<uint8_t> finish() {
        if (bits_ > 0) {
            buf_.push_back(static_cast<uint8_t>((acc_ << (8 - bits_)) & 0xFFu));
            bits_ = 0;
            acc_ = 0;
        }
        return std::move(buf_);
    }

private:
    std::vector<uint8_t> buf_;
    uint32_t acc_ = 0;
    int bits_ = 0;
};

inline float smoothstepMrc(float e0, float e1, float x) {
    float t = clampf((x - e0) / std::max(1e-5f, e1 - e0), 0.0f, 1.0f);
    return t * t * (3.0f - 2.0f * t);
}

// Fast 1/4-res PhotoMask for MRC (excludes embedded continuous-tone photos from 1-bit text stencil)
void buildMrcPhotoMask(
    const BitmapGuard& bmp,
    int qw,
    int qh,
    std::vector<float>& outPhotoMask,
    std::vector<float>& outBgLuma,
    int& outPhotoAreaPercent
) {
    const int srcW = bmp.width();
    const int srcH = bmp.height();
    const size_t qn = static_cast<size_t>(qw) * qh;
    std::vector<float> qLuma(qn), qChroma(qn), qMid(qn);

    const float sx = static_cast<float>(srcW) / qw;
    const float sy = static_cast<float>(srcH) / qh;
    for (int y = 0; y < qh; ++y) {
        int py = clampi(static_cast<int>((y + 0.5f) * sy), 0, srcH - 1);
        const uint8_t* row = bmp.rowPtr(py);
        for (int x = 0; x < qw; ++x) {
            int px = clampi(static_cast<int>((x + 0.5f) * sx), 0, srcW - 1);
            const uint8_t* p = row + px * 4;
            size_t idx = static_cast<size_t>(y) * qw + x;
            qLuma[idx] = rgbToLuma(p[0], p[1], p[2]);
            float L, a, b;
            rgbToLab(p[0], p[1], p[2], L, a, b);
            float c = std::hypot(a, b);
            qChroma[idx] = smoothstepMrc(16.0f, 34.0f, c);
            qMid[idx] = (L > 18.0f && L < 76.0f) ? 1.0f : 0.0f;
        }
    }

    // Illumination field for Sauvola normalization
    int closeRad = clampi(std::max(qw, qh) / 36, 6, 18);
    std::vector<float> bgRaw;
    morphClose2D(qLuma, bgRaw, qw, qh, closeRad);
    boxBlur2D(bgRaw, outBgLuma, qw, qh, 3);

    int rad = clampi(std::min(qw, qh) / 26, 4, 14);
    std::vector<float> cDens, mDens;
    boxBlur2D(qChroma, cDens, qw, qh, rad);
    boxBlur2D(qMid, mDens, qw, qh, rad);

    std::vector<float> rawPm(qn);
    size_t photoCount = 0;
    for (size_t i = 0; i < qn; ++i) {
        float cScore = smoothstepMrc(0.38f, 0.72f, cDens[i]);
        float mScore = smoothstepMrc(0.62f, 0.86f, mDens[i]) * smoothstepMrc(0.10f, 0.28f, cDens[i] + 0.12f * mDens[i]);
        rawPm[i] = std::max(cScore, mScore * 0.85f);
        if (rawPm[i] > 0.5f) ++photoCount;
    }
    boxBlur2D(rawPm, outPhotoMask, qw, qh, std::max(2, rad / 2));
    outPhotoAreaPercent = static_cast<int>(std::round(100.0 * photoCount / std::max<size_t>(1, qn)));
}

// Fast 2-pass exact Manhattan-Chamfer Voronoi propagation from known cells across empty cells
void voronoiDilateRgb(
    std::vector<float>& r,
    std::vector<float>& g,
    std::vector<float>& b,
    const std::vector<uint8_t>& valid,
    int w,
    int h
) {
    const size_t n = static_cast<size_t>(w) * h;
    constexpr int kInf = 10000000;
    std::vector<int> dist(n, kInf);
    std::vector<int> srcIdx(n, -1);

    for (size_t i = 0; i < n; ++i) {
        if (valid[i]) {
            dist[i] = 0;
            srcIdx[i] = static_cast<int>(i);
        }
    }

    auto relax = [&](int cur, int nb, int stepCost) {
        int nd = dist[nb] + stepCost;
        if (nd < dist[cur]) {
            dist[cur] = nd;
            srcIdx[cur] = srcIdx[nb];
        }
    };

    // Forward pass (top-left to bottom-right)
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            int i = y * w + x;
            if (dist[i] == 0) continue;
            if (x > 0) relax(i, i - 1, 2);
            if (y > 0) relax(i, i - w, 2);
            if (x > 0 && y > 0) relax(i, i - w - 1, 3);
            if (x + 1 < w && y > 0) relax(i, i - w + 1, 3);
        }
    }
    // Backward pass (bottom-right to top-left)
    for (int y = h - 1; y >= 0; --y) {
        for (int x = w - 1; x >= 0; --x) {
            int i = y * w + x;
            if (dist[i] == 0) continue;
            if (x + 1 < w) relax(i, i + 1, 2);
            if (y + 1 < h) relax(i, i + w, 2);
            if (x + 1 < w && y + 1 < h) relax(i, i + w + 1, 3);
            if (x > 0 && y + 1 < h) relax(i, i + w - 1, 3);
        }
    }

    std::vector<float> outR = r, outG = g, outB = b;
    for (size_t i = 0; i < n; ++i) {
        if (!valid[i] && srcIdx[i] >= 0) {
            int s = srcIdx[i];
            outR[i] = r[s];
            outG[i] = g[s];
            outB[i] = b[s];
        }
    }
    r.swap(outR);
    g.swap(outG);
    b.swap(outB);
}

} // namespace

std::vector<uint8_t> encodeCcittGroup4(
    const uint8_t* packed1BitMask,
    size_t packedSize,
    int width,
    int height,
    bool emitEofb
) {
    if (!packed1BitMask || width <= 0 || height <= 0) return {};
    const size_t rowBytes = static_cast<size_t>((width + 7) / 8);
    if (packedSize < rowBytes * static_cast<size_t>(height)) return {};

    BitWriter writer(std::max<size_t>(256, packedSize / 4));
    // Rows are handled as sorted lists of changing elements (positions where the colour differs
    // from the pixel on the left; the pixel left of x = 0 is white). The k-th change switches to
    // black for even k and to white for odd k. The searches below return exactly what the
    // pixel-by-pixel scans of T.6 (findNextChange / findFirstDiff) returned, so the bitstream is
    // identical, but a row costs O(changes) instead of several O(width) scans.
    std::vector<int> refChg, curChg;  // reference line starts all white (no changes)
    refChg.reserve(static_cast<size_t>(width) + 1);
    curChg.reserve(static_cast<size_t>(width) + 1);

    auto buildChanges = [width](const uint8_t* row, std::vector<int>& out) {
        out.clear();
        int c = 0;
        int x = 0;
        const int fullBytes = width / 8;
        for (int bi = 0; bi < fullBytes; ++bi, x += 8) {
            const uint8_t b = row[bi];
            if (b == (c ? 0xFFu : 0x00u)) continue;  // 8 pixels of the current colour
            for (int k = 0; k < 8; ++k) {
                const int v = (b >> (7 - k)) & 1;
                if (v != c) {
                    out.push_back(x + k);
                    c = v;
                }
            }
        }
        for (; x < width; ++x) {
            const int v = (row[x >> 3] >> (7 - (x & 7))) & 1;
            if (v != c) {
                out.push_back(x);
                c = v;
            }
        }
    };

    // First changing element at or after startX that switches TO targetColor (b1 in T.6 terms).
    auto findNextChange = [width](const std::vector<int>& chg, int startX, uint8_t targetColor) -> int {
        const int s = std::max(0, startX);
        size_t i = static_cast<size_t>(std::lower_bound(chg.begin(), chg.end(), s) - chg.begin());
        if (i < chg.size() && static_cast<uint8_t>((i % 2 == 0) ? 1 : 0) != targetColor) ++i;
        return (i < chg.size()) ? chg[i] : width;
    };

    // First position at or after startX whose colour differs from curColor.
    auto findFirstDiff = [width](const std::vector<int>& chg, int startX, uint8_t curColor) -> int {
        const int s = std::max(0, startX);
        if (s >= width) return width;
        auto it = std::upper_bound(chg.begin(), chg.end(), s);
        const size_t changesUpToS = static_cast<size_t>(it - chg.begin());
        const uint8_t colorAtS = static_cast<uint8_t>(changesUpToS % 2);
        if (colorAtS != curColor) return s;
        return (it != chg.end()) ? *it : width;
    };

    for (int y = 0; y < height; ++y) {
        buildChanges(packed1BitMask + static_cast<size_t>(y) * rowBytes, curChg);

        int a0 = -1;
        uint8_t a0Color = 0; // imaginary white just before x = 0

        while (a0 < width) {
            uint8_t oppColor = a0Color ^ 1u;
            int searchStart = (a0 < 0) ? 0 : (a0 + 1);

            int a1 = findFirstDiff(curChg, searchStart, a0Color);
            int b1 = findNextChange(refChg, searchStart, oppColor);
            int b2 = (b1 < width) ? findFirstDiff(refChg, b1 + 1, oppColor) : width;

            if (b2 < a1) {
                // Pass Mode: 0001 (4 bits), a0 moves to b2, color stays a0Color
                writer.writeBits(0x1u, 4);
                a0 = b2;
            } else {
                int diff = a1 - b1;
                if (diff >= -3 && diff <= 3) {
                    // Vertical Mode
                    switch (diff) {
                        case  0: writer.writeBits(0x1u, 1); break; // V(0):  1
                        case  1: writer.writeBits(0x3u, 3); break; // VR(1): 011
                        case  2: writer.writeBits(0x3u, 6); break; // VR(2): 000011
                        case  3: writer.writeBits(0x3u, 7); break; // VR(3): 0000011
                        case -1: writer.writeBits(0x2u, 3); break; // VL(1): 010
                        case -2: writer.writeBits(0x2u, 6); break; // VL(2): 000010
                        case -3: writer.writeBits(0x2u, 7); break; // VL(3): 0000010
                        default: break;
                    }
                    a0 = a1;
                    a0Color = oppColor;
                } else {
                    // Horizontal Mode: 001 (3 bits) + M(a0a1) + M(a1a2)
                    int a2 = (a1 < width) ? findFirstDiff(curChg, a1 + 1, oppColor) : width;
                    int run1 = a1 - (a0 < 0 ? 0 : a0);
                    int run2 = a2 - a1;
                    writer.writeBits(0x1u, 3);
                    writer.writeRun(run1, a0Color != 0);
                    writer.writeRun(run2, oppColor != 0);
                    a0 = a2;
                    // a0Color remains unchanged after 2 runs
                }
            }
        }

        refChg.swap(curChg);
    }

    if (emitEofb) {
        // Standard ITU-T T.6 24-bit End-Of-Facsimile-Block (EOFB): 000000000001 000000000001
        writer.writeBits(0x001u, 12);
        writer.writeBits(0x001u, 12);
    }

    return writer.finish();
}

bool segmentMrc3Layer(
    const BitmapGuard& srcBmp,
    uint8_t* outMaskPacked,
    size_t outMaskCapacity,
    const BitmapGuard& outBgBmp,
    const BitmapGuard& outFgBmp,
    MrcStats& outStats
) {
    outStats = MrcStats{};
    if (!srcBmp.isValidRgba() || !outBgBmp.isValidRgba() || !outFgBmp.isValidRgba() || !outMaskPacked) {
        return false;
    }

    const int W = srcBmp.width();
    const int H = srcBmp.height();
    const size_t rowBytes = static_cast<size_t>((W + 7) / 8);
    if (outMaskCapacity < rowBytes * static_cast<size_t>(H)) return false;
    std::memset(outMaskPacked, 0, rowBytes * static_cast<size_t>(H));

    // 1. 1/4-res PhotoMask + illumination field
    const int qw = std::max(24, W / 4);
    const int qh = std::max(24, H / 4);
    std::vector<float> photoMask, bgLuma;
    const float scaleX = static_cast<float>(qw) / W;
    const float scaleY = static_cast<float>(qh) / H;

    const int r = clampi(std::min(W, H) / 64, 9, 22);
    const size_t npx = static_cast<size_t>(W) * H;
    const int maskBand = std::max(64, (H + 2 * kMaxPixelThreads - 1) / (2 * kMaxPixelThreads));
    // Accumulators for downsampled Background (text-erased!) and Foreground (ink-only!) planes.
    // Every accumulator sums whole numbers (8-bit samples, counts) far below 2^53, so per-band
    // partial sums merged in any order equal the serial sums exactly.
    const int bgW = outBgBmp.width(), bgH = outBgBmp.height();
    const int fgW = outFgBmp.width(), fgH = outFgBmp.height();
    const size_t bgN = static_cast<size_t>(bgW) * bgH;
    const size_t fgN = static_cast<size_t>(fgW) * fgH;

    std::vector<double> bgSumR(bgN, 0.0), bgSumG(bgN, 0.0), bgSumB(bgN, 0.0);
    std::vector<int> bgCnt(bgN, 0);
    std::vector<double> fgSumR(fgN, 0.0), fgSumG(fgN, 0.0), fgSumB(fgN, 0.0);
    std::vector<int> fgCnt(fgN, 0);

    int64_t inkCount = 0;
    int64_t neutralInkCount = 0;
    double inkRTotal = 0.0, inkGTotal = 0.0, inkBTotal = 0.0;

    bool committed = false;  // desktop GPU did steps 1 + 2 + the commit pass
#if !defined(__ANDROID__)
    if (DesktopMrcCommitHook hook = desktopMrcCommitHook()) {
        DesktopMrcCommitParams cp{
            srcBmp.rowPtr(0), static_cast<int>(srcBmp.stride()), W, H, nullptr, nullptr,
            qw, qh, scaleX, scaleY, r, bgW, bgH, fgW, fgH, outMaskPacked,
            {bgSumR.data(), bgSumG.data(), bgSumB.data()}, bgCnt.data(),
            {fgSumR.data(), fgSumG.data(), fgSumB.data()}, fgCnt.data(),
            0, 0, {0.0, 0.0, 0.0}, 0,
        };
        committed = hook(cp);
        if (committed) {
            inkCount = cp.inkCount;
            neutralInkCount = cp.neutralInkCount;
            inkRTotal = cp.inkSum[0];
            inkGTotal = cp.inkSum[1];
            inkBTotal = cp.inkSum[2];
            outStats.photoAreaPercent = cp.photoAreaPercent;
        }
    }
#endif
    if (!committed) buildMrcPhotoMask(srcBmp, qw, qh, photoMask, bgLuma, outStats.photoAreaPercent);

    // 2. Sliding-column-sum Sauvola/NICK text mask (excluding PhotoMask).
    //    Row bands run on all cores. Every band keeps its own column sums, initialised for its
    //    first row exactly like the serial window: the sums are integers, so each pixel sees the
    //    same window sum and runs the same arithmetic as the serial pass (bit-identical mask).
    std::vector<uint8_t> mask(committed ? 0 : npx);
    bool maskDone = committed;
#if !defined(__ANDROID__)
    if (DesktopMrcMaskHook hook = maskDone ? nullptr : desktopMrcMaskHook()) {
        DesktopMrcMaskParams mp{
            srcBmp.rowPtr(0), static_cast<int>(srcBmp.stride()), W, H, bgLuma.data(), photoMask.data(),
            qw, qh, scaleX, scaleY, r, mask.data(),
        };
        maskDone = hook(mp);
    }
#endif
    if (!maskDone) {
    std::vector<uint8_t> norm(npx);

    parallelForChunks(H, 32, kMaxPixelThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            uint8_t* dst = norm.data() + static_cast<size_t>(y) * W;
            const uint8_t* sRow = srcBmp.rowPtr(y);
            float by = (y + 0.5f) * scaleY - 0.5f;
            for (int x = 0; x < W; ++x) {
                const uint8_t* sp = sRow + x * 4;
                float luma = rgbToLuma(sp[0], sp[1], sp[2]);
                float bx = (x + 0.5f) * scaleX - 0.5f;
                float bg = std::max(28.0f, sampleFloatBilinear(bgLuma.data(), qw, qh, bx, by));
                dst[x] = clampu8(luma * (250.0f / bg));
            }
        }
    });

    parallelForChunks(H, maskBand, kMaxPixelThreads, [&](int yBegin, int yEnd) {
        std::vector<uint64_t> colSum(static_cast<size_t>(W), 0);
        std::vector<uint64_t> colSq(static_cast<size_t>(W), 0);
        const int initTop = std::max(0, yBegin - r);
        const int initBot = std::min(H - 1, yBegin + r);
        for (int yy = initTop; yy <= initBot; ++yy) {
            const uint8_t* row = norm.data() + static_cast<size_t>(yy) * W;
            for (int x = 0; x < W; ++x) {
                uint64_t v = row[x];
                colSum[x] += v;
                colSq[x] += v * v;
            }
        }
        for (int y = yBegin; y < yEnd; ++y) {
            int yTop = std::max(0, y - r);
            int yBot = std::min(H - 1, y + r);
            int winH = yBot - yTop + 1;
            const uint8_t* curNormRow = norm.data() + static_cast<size_t>(y) * W;
            uint8_t* maskRow = mask.data() + static_cast<size_t>(y) * W;
            float by = (y + 0.5f) * scaleY - 0.5f;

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
                double thresh = std::min(mean * (1.0 + 0.24 * (sd / 128.0 - 1.0)), 218.0);
                float val = static_cast<float>(curNormRow[x]);

                float bx = (x + 0.5f) * scaleX - 0.5f;
                float pm = sampleFloatBilinear(photoMask.data(), qw, qh, bx, by);
                bool isSolidDark = (val < 60.0f && sd < 14.0);

                // Exclude PhotoMask pixels from 1-bit text mask!
                maskRow[x] = (pm < 0.45f && (isSolidDark || val < thresh)) ? 1 : 0;

                int addX = x + r + 1;
                if (addX < W) { winSum += colSum[addX]; winSq += colSq[addX]; }
                int remX = x - r;
                if (remX >= 0) { winSum -= colSum[remX]; winSq -= colSq[remX]; }
            }

            // Advance this band's vertical sliding column sums
            int remY = y - r;
            if (remY >= 0) {
                const uint8_t* rRow = norm.data() + static_cast<size_t>(remY) * W;
                for (int x = 0; x < W; ++x) {
                    uint64_t v = rRow[x];
                    colSum[x] -= v;
                    colSq[x] -= v * v;
                }
            }
            int addY = y + r + 1;
            if (addY < H) {
                const uint8_t* aRow = norm.data() + static_cast<size_t>(addY) * W;
                for (int x = 0; x < W; ++x) {
                    uint64_t v = aRow[x];
                    colSum[x] += v;
                    colSq[x] += v * v;
                }
            }
        }
    });
    } // !maskDone

    std::mutex mergeMutex;
    const std::vector<uint8_t> zeros(static_cast<size_t>(W), 0);
    auto bgRowOf = [&](int rowY) { return clampi(static_cast<int>((rowY + 0.5f) * (static_cast<float>(bgH) / H)), 0, bgH - 1); };
    auto fgRowOf = [&](int rowY) { return clampi(static_cast<int>((rowY + 0.5f) * (static_cast<float>(fgH) / H)), 0, fgH - 1); };

    if (!committed) parallelForChunks(H, maskBand, kMaxPixelThreads, [&](int yBegin, int yEnd) {
        const int bgRow0 = bgRowOf(yBegin), bgRow1 = bgRowOf(yEnd - 1);
        const int fgRow0 = fgRowOf(yBegin), fgRow1 = fgRowOf(yEnd - 1);
        const size_t bgSpan = static_cast<size_t>(bgRow1 - bgRow0 + 1) * bgW;
        const size_t fgSpan = static_cast<size_t>(fgRow1 - fgRow0 + 1) * fgW;
        std::vector<double> lbR(bgSpan, 0.0), lbG(bgSpan, 0.0), lbB(bgSpan, 0.0);
        std::vector<int> lbC(bgSpan, 0);
        std::vector<double> lfR(fgSpan, 0.0), lfG(fgSpan, 0.0), lfB(fgSpan, 0.0);
        std::vector<int> lfC(fgSpan, 0);
        int64_t lInk = 0, lNeutral = 0;
        double lR = 0.0, lG = 0.0, lB = 0.0;

        for (int rowY = yBegin; rowY < yEnd; ++rowY) {
            const uint8_t* rPrev = (rowY > 0) ? mask.data() + static_cast<size_t>(rowY - 1) * W : zeros.data();
            const uint8_t* rCur = mask.data() + static_cast<size_t>(rowY) * W;
            const uint8_t* rNext = (rowY + 1 < H) ? mask.data() + static_cast<size_t>(rowY + 1) * W : zeros.data();
            uint8_t* packRow = outMaskPacked + static_cast<size_t>(rowY) * rowBytes;
            const uint8_t* sRow = srcBmp.rowPtr(rowY);
            const int bgy = bgRowOf(rowY);
            const int fgy = fgRowOf(rowY);

            for (int x = 0; x < W; ++x) {
                uint8_t isInk = rCur[x];
                // 1px isolated-pixel despeckle
                if (isInk && x > 0 && x < W - 1) {
                    int nb = rPrev[x - 1] + rPrev[x] + rPrev[x + 1] +
                             rCur[x - 1]  +            rCur[x + 1]  +
                             rNext[x - 1] + rNext[x] + rNext[x + 1];
                    if (nb == 0) isInk = 0;
                }

                // Dilated ink check (2px radius horizontally/vertically) so background excludes gray anti-aliased text halos!
                bool nearInk = (isInk != 0);
                if (!nearInk) {
                    int x0 = std::max(0, x - 2), x1 = std::min(W - 1, x + 2);
                    for (int xx = x0; xx <= x1; ++xx) {
                        if (rPrev[xx] || rCur[xx] || rNext[xx]) {
                            nearInk = true;
                            break;
                        }
                    }
                }

                const uint8_t* sp = sRow + x * 4;
                if (isInk) {
                    packRow[x >> 3] |= static_cast<uint8_t>(0x80u >> (x & 7));
                    ++lInk;
                    lR += sp[0];
                    lG += sp[1];
                    lB += sp[2];

                    // Check chroma for monochrome-ink 2-layer optimization (C* < 12 & dark)
                    float L, a, b;
                    rgbToLab(sp[0], sp[1], sp[2], L, a, b);
                    if (std::hypot(a, b) < 12.0f && L < 68.0f) {
                        ++lNeutral;
                    }

                    int fgx = clampi(static_cast<int>((x + 0.5f) * (static_cast<float>(fgW) / W)), 0, fgW - 1);
                    size_t fIdx = static_cast<size_t>(fgy - fgRow0) * fgW + fgx;
                    lfR[fIdx] += sp[0];
                    lfG[fIdx] += sp[1];
                    lfB[fIdx] += sp[2];
                    lfC[fIdx] += 1;
                }
                if (!nearInk) {
                    int bgx = clampi(static_cast<int>((x + 0.5f) * (static_cast<float>(bgW) / W)), 0, bgW - 1);
                    size_t bIdx = static_cast<size_t>(bgy - bgRow0) * bgW + bgx;
                    lbR[bIdx] += sp[0];
                    lbG[bIdx] += sp[1];
                    lbB[bIdx] += sp[2];
                    lbC[bIdx] += 1;
                }
            }
        }

        std::lock_guard<std::mutex> lock(mergeMutex);
        inkCount += lInk;
        neutralInkCount += lNeutral;
        inkRTotal += lR;
        inkGTotal += lG;
        inkBTotal += lB;
        const size_t bgOff = static_cast<size_t>(bgRow0) * bgW;
        for (size_t i = 0; i < bgSpan; ++i) {
            bgSumR[bgOff + i] += lbR[i];
            bgSumG[bgOff + i] += lbG[i];
            bgSumB[bgOff + i] += lbB[i];
            bgCnt[bgOff + i] += lbC[i];
        }
        const size_t fgOff = static_cast<size_t>(fgRow0) * fgW;
        for (size_t i = 0; i < fgSpan; ++i) {
            fgSumR[fgOff + i] += lfR[i];
            fgSumG[fgOff + i] += lfG[i];
            fgSumB[fgOff + i] += lfB[i];
            fgCnt[fgOff + i] += lfC[i];
        }
    });

    // 3. Reconstruct text-erased Background bitmap (fill ink-covered blocks via Voronoi + smooth blur!)
    std::vector<float> bgR(bgN, 255.0f), bgG(bgN, 255.0f), bgB(bgN, 255.0f);
    std::vector<uint8_t> bgValid(bgN, 0);
    for (size_t i = 0; i < bgN; ++i) {
        if (bgCnt[i] > 0) {
            bgR[i] = static_cast<float>(bgSumR[i] / bgCnt[i]);
            bgG[i] = static_cast<float>(bgSumG[i] / bgCnt[i]);
            bgB[i] = static_cast<float>(bgSumB[i] / bgCnt[i]);
            bgValid[i] = 1;
        }
    }
    voronoiDilateRgb(bgR, bgG, bgB, bgValid, bgW, bgH);
    // Gentle 1px blur only on previously hole-filled pixels to remove any micro seam
    std::vector<float> bgRs, bgGs, bgBs;
    boxBlur2D(bgR, bgRs, bgW, bgH, 1);
    boxBlur2D(bgG, bgGs, bgW, bgH, 1);
    boxBlur2D(bgB, bgBs, bgW, bgH, 1);

    for (int y = 0; y < bgH; ++y) {
        uint8_t* row = outBgBmp.rowPtr(y);
        for (int x = 0; x < bgW; ++x) {
            size_t i = static_cast<size_t>(y) * bgW + x;
            uint8_t* p = row + x * 4;
            p[0] = clampu8(bgValid[i] ? bgR[i] : bgRs[i]);
            p[1] = clampu8(bgValid[i] ? bgG[i] : bgGs[i]);
            p[2] = clampu8(bgValid[i] ? bgB[i] : bgBs[i]);
            p[3] = 255;
        }
    }

    // 4. Reconstruct Voronoi-dilated Foreground bitmap (eliminates JPEG ringing around colored ink!)
    uint8_t meanInkR = (inkCount > 0) ? clampu8(static_cast<float>(inkRTotal / inkCount)) : 20;
    uint8_t meanInkG = (inkCount > 0) ? clampu8(static_cast<float>(inkGTotal / inkCount)) : 20;
    uint8_t meanInkB = (inkCount > 0) ? clampu8(static_cast<float>(inkBTotal / inkCount)) : 20;

    std::vector<float> fgR(fgN, static_cast<float>(meanInkR));
    std::vector<float> fgG(fgN, static_cast<float>(meanInkG));
    std::vector<float> fgB(fgN, static_cast<float>(meanInkB));
    std::vector<uint8_t> fgValid(fgN, 0);
    for (size_t i = 0; i < fgN; ++i) {
        if (fgCnt[i] > 0) {
            fgR[i] = static_cast<float>(fgSumR[i] / fgCnt[i]);
            fgG[i] = static_cast<float>(fgSumG[i] / fgCnt[i]);
            fgB[i] = static_cast<float>(fgSumB[i] / fgCnt[i]);
            fgValid[i] = 1;
        }
    }
    if (inkCount > 0) {
        voronoiDilateRgb(fgR, fgG, fgB, fgValid, fgW, fgH);
    }

    for (int y = 0; y < fgH; ++y) {
        uint8_t* row = outFgBmp.rowPtr(y);
        for (int x = 0; x < fgW; ++x) {
            size_t i = static_cast<size_t>(y) * fgW + x;
            uint8_t* p = row + x * 4;
            p[0] = clampu8(fgR[i]);
            p[1] = clampu8(fgG[i]);
            p[2] = clampu8(fgB[i]);
            p[3] = 255;
        }
    }

    outStats.inkPixelCount = static_cast<int>(std::min<int64_t>(inkCount, INT32_MAX));
    outStats.isMonochromeInk = (inkCount == 0 || (neutralInkCount * 100 >= inkCount * 98)) ? 1 : 0;
    outStats.meanInkRgb = (static_cast<int>(meanInkR) << 16) |
                          (static_cast<int>(meanInkG) << 8) |
                          static_cast<int>(meanInkB);
    return true;
}

} // namespace yaps
