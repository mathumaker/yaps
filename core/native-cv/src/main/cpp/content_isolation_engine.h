/*
 * YAPS Native CV — Isolate Content: keep what the page says, remove everything around it (Apache-2.0)
 */
#pragma once

#include "native_common.h"

namespace yaps {

// Grows the page's content (text, tables, photos, coloured boxes, drawings) outward from the
// page centre, stops at what is not the page (fingers, binding shadows, desk, the facing page's
// rim, punch holes) and writes the INVERSE - everything that should be removed - as 0/255 into
// outMaskBmp (ALPHA_8, any size; the page is analysed at <= 1024 px).
//   outStats[0] = kept area in permille of the page, outStats[1] = content blocks kept,
//   outStats[2] = finger/edge regions found.
// Returns false (and an empty mask) when nothing reliable was found: removing nothing is the safe
// answer for a blank page.
bool isolatePageContent(const BitmapGuard& bmp, const BitmapGuard& outMaskBmp, int outStats[3]);

} // namespace yaps
