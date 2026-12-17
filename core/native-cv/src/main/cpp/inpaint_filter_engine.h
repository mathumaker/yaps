/*
 * YAPS Native CV Core — Finger Detection, Local ROI Inpainting & 9 Document Filters (Apache-2.0)
 */
#pragma once

#include "native_common.h"

namespace yaps {

// Skin-tone-agnostic CIELAB border-connected finger/occluder detector + cast-shadow penumbra halo
// + text-overlap warning detector. Writes 0..255 mask into outMaskBmp (ALPHA_8).
bool detectFingers(
    const BitmapGuard& bmp,
    const BitmapGuard& outMaskBmp,
    int& outRegionCount,
    int& outOverlapsText
);

// Outside-crop-context variant of detectFingers:
//   - paddedBmp: RGBA_8888 warped bitmap with surrounding outside-crop context pixels
//                (alpha >= 200 inside camera sensor bounds, alpha == 0 outside frame).
//   - innerX, innerY, innerW, innerH: exact inner crop rectangle inside paddedBmp.
//   - outMaskBmp: ALPHA_8 mask matching ONLY the inner crop rectangle.
// When innerX == 0 && innerY == 0 && innerW == paddedBmp.width() && innerH == paddedBmp.height(),
// behavior is 100% bit-identical to legacy detectFingers().
bool detectFingersWithContext(
    const BitmapGuard& paddedBmp,
    int innerX,
    int innerY,
    int innerW,
    int innerH,
    const BitmapGuard& outMaskBmp,
    int& outRegionCount,
    int& outOverlapsText
);

// Local native-resolution ROI finger inpainting (never downscales the full page):
//   methodOrdinal = 0: FAST_PAPER_FILL (weighted 2D quadratic surface + matched micro-grain + feather)
//   methodOrdinal = 1: RULED_TEXTURE_FILL (text-excluded CIELAB exemplar patch synthesis)
//   methodOrdinal = 2: SMART_HYBRID_FILL (multi-scale illumination-decomposed structure-guided hybrid)
bool inpaintFingerRoi(
    const BitmapGuard& bmp,
    const BitmapGuard& maskBmp,
    int methodOrdinal
);

// Applies one of the 9 YAPS document filters (plus optional single-pass Jung Water-Filling
// deshadow pre-normalization) directly on full-res RGBA buffers:
//   0=ORIGINAL, 1=AUTO_CLEAN, 2=MAGIC_COLOR, 3=SOFT_GRAYSCALE, 4=SMOOTH_BW,
//   5=ARCHIVAL_1BIT_BW, 6=WHITEBOARD, 7=BLACKBOARD, 8=DEEP_DESHADOW, 9=PURE_DESHADOW
bool applyDocumentFilter(
    const BitmapGuard& srcBmp,
    const BitmapGuard& dstBmp,
    int filterOrdinal,
    float intensity,
    float contrast,
    float brightness,
    bool deshadowEnabled = false
);

} // namespace yaps
