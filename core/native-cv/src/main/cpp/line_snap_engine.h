/*
 * YAPS Native CV Core — EDLines-Inspired Snap Extractor & Opposite-Polarity Edge Refiner (Apache-2.0)
 */
#pragma once

#include "native_common.h"
#include <vector>

namespace yaps {

// Returns packed 7 floats per segment: [x1, y1, x2, y2, nx, ny, strength] in normalized [0, 1] space.
std::vector<float> extractSnapLines(
    const BitmapGuard& bmp,
    int workMaxDim,
    float minLengthRatio
);

// Returns interleaved [gx, gy] normalized Scharr field of size outW * outH * 2.
std::vector<float> extractGradientField(
    const BitmapGuard& bmp,
    int fieldMaxDim,
    int& outW,
    int& outH
);

// High-res normal-strip Sobel edge refinement with opposite-polarity peak-pair filter
// (rejects thin printed form/table rules while locking cleanly onto paper step boundaries).
// Input/output: 8 floats [x0, y0, x1, y1, x2, y2, x3, y3] in normalized [0, 1] coordinates.
std::array<float, 8> refineEdgeSnap(
    const BitmapGuard& bmp,
    const std::array<float, 8>& quadNorm,
    float searchBandRatio,
    int samplesPerEdge
);

} // namespace yaps
