/*
 * YAPS Native CV Core — Exact Full-Resolution Separable Bicubic Mesh Warp Engine (Apache-2.0)
 *
 * Eliminates periodic coordinate-map ripples caused by upsampling coarse coordinate grids with
 * OpenCV INTER_CUBIC (Keys A = -0.75, which violates linear ramp precision and induces +/-1.28px
 * sinusoidal waves and 0.76x..1.49x local scale oscillation across every glyph).
 *
 * Instead, this engine evaluates the exact C1 2D Bicubic Catmull-Rom (A = -0.5) surface
 * (including C1 outward tangent extrapolation for cropUv outside [0, 1] and smooth Coons-patch
 * edge bends) directly at native output pixel resolution in O(rows * outW + outH * outW) time
 * with zero multi-megabyte mapX/mapY Mat allocations, and resamples the source image with
 * ringing-free Catmull-Rom (A = -0.5) bicubic interpolation (or Gaussian-prefiltered bilinear
 * when downscaling below 0.75x).
 */
#pragma once

#include "native_common.h"

namespace yaps {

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
);

} // namespace yaps
