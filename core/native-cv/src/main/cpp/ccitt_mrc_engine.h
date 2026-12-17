/*
 * YAPS Native CV Core — Exact ITU-T T.6 CCITT Group 4 & 3-Layer MRC Engine (Apache-2.0)
 */
#pragma once

#include "native_common.h"
#include <cstdint>
#include <vector>

namespace yaps {

// Encodes packed 1-bit MSB-first bitmap ((width+7)/8 bytes/row, bit 1 = black ink, bit 0 = white paper)
// into exact ITU-T T.6 CCITT Group 4 compressed bitstream.
std::vector<uint8_t> encodeCcittGroup4(
    const uint8_t* packed1BitMask,
    size_t packedSize,
    int width,
    int height,
    bool emitEofb
);

struct MrcStats {
    int inkPixelCount = 0;
    int isMonochromeInk = 0; // 1 if >= 98% of ink pixels are neutral dark (C* < 12) -> 2-layer /ImageMask true
    int photoAreaPercent = 0;
    int meanInkRgb = 0;
};

// Segments full-res enhanced RGBA scan into:
//   1. 1-bit MSB-first packed text mask (PhotoMask-excluded, bit 1 = ink, bit 0 = paper)
//   2. Text-erased downsampled background RGBA bitmap (zero gray text halos)
//   3. Voronoi-dilated downsampled foreground RGBA bitmap (zero JPEG ringing)
bool segmentMrc3Layer(
    const BitmapGuard& srcBmp,
    uint8_t* outMaskPacked,
    size_t outMaskCapacity,
    const BitmapGuard& outBgBmp,
    const BitmapGuard& outFgBmp,
    MrcStats& outStats
);

} // namespace yaps
