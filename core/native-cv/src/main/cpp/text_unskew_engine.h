/*
 * YAPS Native CV Core — Non-OCR Text-Aligned Deskew & Projective Rectification (Apache-2.0)
 *
 * Output layout (22 floats):
 *   [0]      mode        (0=NONE, 1=ROTATION_2D, 2=HORIZONTAL_VP_ONLY, 3=FULL_METRIC_HV, 4=ABSTAIN_UNCERTAIN)
 *   [1]      reliable    (0.0f or 1.0f)
 *   [2]      confidence  (0.0f .. 1.0f)
 *   [3]      angleDeg    (detected skew in degrees; positive = counter-clockwise / downward-right baseline)
 *   [4..12]  h0..h8      (row-major 3x3 homography mapping normalized [0,1] source -> rectified [0,1])
 *   [13..20] qx0..qy3    (4 normalized quad corners TL, TR, BR, BL in source [0,1] coordinates)
 *   [21]     abstainCode (0=OK, 1=INSUFFICIENT_TEXT, 2=HIGH_SW_VARIANCE, 3=INSUFFICIENT_LINES,
 *                         4=LOW_CONSENSUS, 5=SPECTRAL_PROJ_MISMATCH, 6=ALREADY_STRAIGHT, 7=EXTREME_WARP)
 */
#pragma once

#include "native_common.h"
#include <array>
#include <vector>

namespace yaps {

constexpr int kUnskewResultSize = 22;

enum UnskewModeCode : int {
    kModeNone = 0,
    kModeRotation2D = 1,
    kModeHorizontalVpOnly = 2,
    kModeFullMetricHv = 3,
    kModeAbstainUncertain = 4,
};

enum UnskewAbstainCode : int {
    kAbstainOk = 0,
    kAbstainInsufficientText = 1,
    kAbstainHighStrokeWidthVariance = 2,
    kAbstainInsufficientLines = 3,
    kAbstainLowOrientationConsensus = 4,
    kAbstainSpectralProjectionMismatch = 5,
    kAbstainAlreadyStraight = 6,
    kAbstainExtremeWarpRejected = 7,
};

std::array<float, kUnskewResultSize> analyzeTextUnskew(
    const BitmapGuard& bmp,
    float focalLengthPx
);

/**
 * Curved-baseline polynomial spline mesh estimator for open book / curled document pages.
 * Output layout (2 + cols * rows * 2 floats):
 *   [0]      reliable   (0.0f or 1.0f)
 *   [1]      confidence (0.0f .. 1.0f)
 *   [2..]    cols * rows interleaved (ux, uy) in upright bitmap normalized [0, 1]^2 space.
 */
std::vector<float> analyzeCurvedDewarp(
    const BitmapGuard& bmp,
    int cols,
    int rows
);

} // namespace yaps
