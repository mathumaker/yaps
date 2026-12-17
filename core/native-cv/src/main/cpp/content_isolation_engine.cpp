/*
 * YAPS Native CV — Isolate Content (Apache-2.0)
 *
 * Instead of hunting for what to delete (fingers), find what to KEEP and remove the rest:
 *  1. ink: thin dark or coloured strokes (black-hat against the text-free paper), weak strokes
 *     only when they touch strong ones (faint table rules yes, show-through no);
 *  2. "thick" regions: text-free areas darker than the local paper or of another colour - photos,
 *     colour boxes, banners, but also fingers, binding shadows and the desk;
 *  3. thick regions that enter from the crop edge and look like skin/shadow (smooth, no print,
 *     warm or neutral, small or shallow) are occluders; the rest is content;
 *  4. content blocks are accepted by growing from the page centre through free paper (never
 *     across an occluder) up to a paragraph-gap reach; punch holes, dust and page-rim lines are
 *     never accepted;
 *  5. kept = convex envelope of the accepted content minus the occluders (with their shadow rim),
 *     holes filled, padded; the mask is its inverse.
 * Tuned on 360 real book pages against 230 hand-edited masks.
 */
#include "content_isolation_engine.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <deque>
#include <limits>
#include <numeric>
#include <vector>

namespace yaps {
namespace {

using Mask = std::vector<uint8_t>;
using Plane = std::vector<float>;

// Sliding max/min of one row over the window [x - r, x + r] clamped to the row (van Herk /
// Gil-Werman: block prefix/suffix extremes, no branches in the hot loop). pad/pre/suf are scratch.
void slidingExtreme(const float* src, float* dst, int w, int r, bool isMax,
                    std::vector<float>& pad, std::vector<float>& pre, std::vector<float>& suf) {
    if (r <= 0) { std::copy(src, src + w, dst); return; }
    const float fill = isMax ? -std::numeric_limits<float>::infinity() : std::numeric_limits<float>::infinity();
    const int blk = 2 * r + 1;
    const int len = ((w + 2 * r + blk - 1) / blk) * blk;
    pad.assign(static_cast<size_t>(len), fill);
    std::copy(src, src + w, pad.begin() + r);
    pre.resize(static_cast<size_t>(len));
    suf.resize(static_cast<size_t>(len));
    for (int b = 0; b < len; b += blk) {
        pre[static_cast<size_t>(b)] = pad[static_cast<size_t>(b)];
        for (int i = b + 1; i < b + blk; ++i) {
            const float a = pre[static_cast<size_t>(i) - 1], v = pad[static_cast<size_t>(i)];
            pre[static_cast<size_t>(i)] = isMax ? std::max(a, v) : std::min(a, v);
        }
        suf[static_cast<size_t>(b) + blk - 1] = pad[static_cast<size_t>(b) + blk - 1];
        for (int i = b + blk - 2; i >= b; --i) {
            const float a = suf[static_cast<size_t>(i) + 1], v = pad[static_cast<size_t>(i)];
            suf[static_cast<size_t>(i)] = isMax ? std::max(a, v) : std::min(a, v);
        }
    }
    // padded window of output x is [x, x + 2r]
    for (int x = 0; x < w; ++x) {
        const float a = suf[static_cast<size_t>(x)], b = pre[static_cast<size_t>(x) + 2 * r];
        dst[x] = isMax ? std::max(a, b) : std::min(a, b);
    }
}

// Grayscale dilation (isMax) / erosion with a disk of radius r: per output row, the extreme of
// the rows y+dy each taken over a half-width of round(sqrt(r^2 - dy^2)). Row bands run on all
// cores, each with its own ring of row extremes (identical output for any thread count).
void grayDisk(const Plane& src, Plane& dst, int w, int h, int r, bool isMax) {
    dst.resize(src.size());
    std::vector<int> hw(static_cast<size_t>(2 * r + 1));
    for (int dy = -r; dy <= r; ++dy) {
        hw[static_cast<size_t>(dy + r)] = static_cast<int>(std::floor(std::sqrt(static_cast<float>(r * r - dy * dy)) + 0.5f));
    }
    const int ring = 2 * r + 1;
    parallelForChunks(h, 48, kMaxPixelThreads, [&](int yBegin, int yEnd) {
        std::vector<float> pad, pre, suf;
        std::vector<std::vector<float>> ringRows(static_cast<size_t>(r + 1) * ring);
        std::vector<int> ringKey(static_cast<size_t>(r + 1) * ring, -1);
        auto rowExtreme = [&](int yy, int k) -> const float* {
            const size_t slot = static_cast<size_t>(k) * ring + static_cast<size_t>(yy % ring);
            if (ringKey[slot] != yy) {
                auto& buf = ringRows[slot];
                buf.resize(static_cast<size_t>(w));
                slidingExtreme(src.data() + static_cast<size_t>(yy) * w, buf.data(), w, k, isMax, pad, pre, suf);
                ringKey[slot] = yy;
            }
            return ringRows[slot].data();
        };
        for (int y = yBegin; y < yEnd; ++y) {
            float* out = dst.data() + static_cast<size_t>(y) * w;
            bool first = true;
            for (int dy = -r; dy <= r; ++dy) {
                const int yy = y + dy;
                if (yy < 0 || yy >= h) continue;
                const float* row = rowExtreme(yy, hw[static_cast<size_t>(dy + r)]);
                if (first) {
                    std::copy(row, row + w, out);
                    first = false;
                } else if (isMax) {
                    for (int x = 0; x < w; ++x) out[x] = std::max(out[x], row[x]);
                } else {
                    for (int x = 0; x < w; ++x) out[x] = std::min(out[x], row[x]);
                }
            }
        }
    });
}

// Square (2r+1)^2 max/min, separable, same clamped windows as native_common's morphDilate2D /
// morphErode2D, rows and (transposed) columns on all cores.
void graySquare(const Plane& src, Plane& dst, int w, int h, int r, bool isMax) {
    r = std::max(1, r);
    Plane rows(src.size()), t(src.size()), tcols(src.size());
    parallelForChunks(h, 32, kMaxPixelThreads, [&](int yBegin, int yEnd) {
        std::vector<float> pad, pre, suf;
        for (int y = yBegin; y < yEnd; ++y) {
            slidingExtreme(src.data() + static_cast<size_t>(y) * w, rows.data() + static_cast<size_t>(y) * w, w, r, isMax, pad, pre, suf);
        }
    });
    for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) t[static_cast<size_t>(x) * h + y] = rows[static_cast<size_t>(y) * w + x];
    parallelForChunks(w, 32, kMaxPixelThreads, [&](int xBegin, int xEnd) {
        std::vector<float> pad, pre, suf;
        for (int x = xBegin; x < xEnd; ++x) {
            slidingExtreme(t.data() + static_cast<size_t>(x) * h, tcols.data() + static_cast<size_t>(x) * h, h, r, isMax, pad, pre, suf);
        }
    });
    dst.resize(src.size());
    for (int y = 0; y < h; ++y) for (int x = 0; x < w; ++x) dst[static_cast<size_t>(y) * w + x] = tcols[static_cast<size_t>(x) * h + y];
}

void grayCloseDisk(const Plane& src, Plane& dst, int w, int h, int r) {
    Plane tmp;
    grayDisk(src, tmp, w, h, r, true);
    grayDisk(tmp, dst, w, h, r, false);
}

void grayOpenDisk(const Plane& src, Plane& dst, int w, int h, int r) {
    Plane tmp;
    grayDisk(src, tmp, w, h, r, false);
    grayDisk(tmp, dst, w, h, r, true);
}

// Squared-distance threshold that matches an OpenCV elliptic kernel of radius r closely.
inline float diskLimit(int r) {
    return r <= 1 ? static_cast<float>(r * r) : static_cast<float>(r * r + r);
}

// Binary disk dilation / erosion: the disk is every offset with dx^2 + dy^2 <= diskLimit(r)
// (the same set an exact Euclidean distance threshold gives). Per output row, rows y+dy are
// tested over |dx| <= floor(sqrt(lim - dy^2)) with prefix counts; erosion treats pixels beyond
// the image as set. Row bands run on all cores.
Mask binDisk(const Mask& m, int w, int h, int r, bool dilate) {
    if (r <= 0) return m;
    const float lim = diskLimit(r);
    const int ry = static_cast<int>(std::floor(std::sqrt(lim)));
    std::vector<int> hw(static_cast<size_t>(2 * ry + 1));
    for (int dy = -ry; dy <= ry; ++dy) {
        hw[static_cast<size_t>(dy + ry)] = static_cast<int>(std::floor(std::sqrt(lim - static_cast<float>(dy * dy)) + 1e-4f));
    }
    // prefix counts of every row, once
    std::vector<int> pre(static_cast<size_t>(w + 1) * h);
    parallelForChunks(h, 64, kMaxPixelThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            int* p = pre.data() + static_cast<size_t>(y) * (w + 1);
            p[0] = 0;
            const uint8_t* row = m.data() + static_cast<size_t>(y) * w;
            for (int x = 0; x < w; ++x) p[x + 1] = p[x] + (row[x] ? 1 : 0);
        }
    });
    Mask out(m.size());
    parallelForChunks(h, 32, kMaxPixelThreads, [&](int yBegin, int yEnd) {
        for (int y = yBegin; y < yEnd; ++y) {
            uint8_t* o = out.data() + static_cast<size_t>(y) * w;
            std::fill(o, o + w, static_cast<uint8_t>(dilate ? 0 : 1));
            for (int dy = -ry; dy <= ry; ++dy) {
                const int yy = y + dy;
                if (yy < 0 || yy >= h) continue;
                const int k = hw[static_cast<size_t>(dy + ry)];
                const int* p = pre.data() + static_cast<size_t>(yy) * (w + 1);
                for (int x = 0; x < w; ++x) {
                    const int a = std::max(0, x - k), b = std::min(w - 1, x + k);
                    const int s = p[b + 1] - p[a];
                    if (dilate) o[x] |= (s > 0); else o[x] &= (s == b - a + 1);
                }
            }
        }
    });
    return out;
}

Mask binDilate(const Mask& m, int w, int h, int r) { return binDisk(m, w, h, r, true); }

Mask binErode(const Mask& m, int w, int h, int r) { return binDisk(m, w, h, r, false); }

Mask binOpen(const Mask& m, int w, int h, int r) { return binDilate(binErode(m, w, h, r), w, h, r); }

// Binary closing with a (2*rx+1) x (2*ry+1) rectangle (separable window counts).
Mask binCloseRect(const Mask& m, int w, int h, int rx, int ry) {
    auto pass = [&](const Mask& src, bool dilate) {
        Mask tmp(src.size()), out(src.size());
        std::vector<int> pre(static_cast<size_t>(std::max(w, h)) + 1);
        for (int y = 0; y < h; ++y) {
            pre[0] = 0;
            for (int x = 0; x < w; ++x) pre[static_cast<size_t>(x) + 1] = pre[static_cast<size_t>(x)] + src[static_cast<size_t>(y) * w + x];
            for (int x = 0; x < w; ++x) {
                const int a = std::max(0, x - rx), b = std::min(w - 1, x + rx);
                const int s = pre[static_cast<size_t>(b) + 1] - pre[static_cast<size_t>(a)];
                tmp[static_cast<size_t>(y) * w + x] = dilate ? (s > 0) : (s == b - a + 1);
            }
        }
        for (int x = 0; x < w; ++x) {
            pre[0] = 0;
            for (int y = 0; y < h; ++y) pre[static_cast<size_t>(y) + 1] = pre[static_cast<size_t>(y)] + tmp[static_cast<size_t>(y) * w + x];
            for (int y = 0; y < h; ++y) {
                const int a = std::max(0, y - ry), b = std::min(h - 1, y + ry);
                const int s = pre[static_cast<size_t>(b) + 1] - pre[static_cast<size_t>(a)];
                out[static_cast<size_t>(y) * w + x] = dilate ? (s > 0) : (s == b - a + 1);
            }
        }
        return out;
    };
    return pass(pass(m, true), false);
}

// Connected components (union-find), labels 1..count, 0 = background.
int labelComponents(const Mask& m, int w, int h, bool eight, std::vector<int>& labels) {
    labels.assign(m.size(), 0);
    std::vector<int> parent(1, 0);
    auto find = [&](int a) {
        while (parent[static_cast<size_t>(a)] != a) {
            parent[static_cast<size_t>(a)] = parent[static_cast<size_t>(parent[static_cast<size_t>(a)])];
            a = parent[static_cast<size_t>(a)];
        }
        return a;
    };
    auto unite = [&](int a, int b) {
        a = find(a);
        b = find(b);
        if (a != b) parent[static_cast<size_t>(std::max(a, b))] = std::min(a, b);
    };
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            const size_t i = static_cast<size_t>(y) * w + x;
            if (!m[i]) continue;
            int best = 0;
            auto consider = [&](int nx, int ny) {
                if (nx < 0 || nx >= w || ny < 0) return;
                const int l = labels[static_cast<size_t>(ny) * w + nx];
                if (!l) return;
                if (!best) best = l; else unite(best, l);
            };
            consider(x - 1, y);
            consider(x, y - 1);
            if (eight) {
                consider(x - 1, y - 1);
                consider(x + 1, y - 1);
            }
            if (!best) {
                best = static_cast<int>(parent.size());
                parent.push_back(best);
            }
            labels[i] = best;
        }
    }
    std::vector<int> remap(parent.size(), 0);
    int count = 0;
    for (size_t l = 1; l < parent.size(); ++l) {
        const int root = find(static_cast<int>(l));
        if (!remap[static_cast<size_t>(root)]) remap[static_cast<size_t>(root)] = ++count;
        remap[l] = remap[static_cast<size_t>(root)];
    }
    for (auto& l : labels) if (l) l = remap[static_cast<size_t>(l)];
    return count;
}

struct CompStats {
    int area = 0;
    int x0 = 1 << 30, y0 = 1 << 30, x1 = -1, y1 = -1;
};

std::vector<CompStats> componentStats(const std::vector<int>& labels, int count, int w, int h) {
    std::vector<CompStats> st(static_cast<size_t>(count) + 1);
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            const int l = labels[static_cast<size_t>(y) * w + x];
            if (!l) continue;
            auto& s = st[static_cast<size_t>(l)];
            ++s.area;
            s.x0 = std::min(s.x0, x); s.x1 = std::max(s.x1, x);
            s.y0 = std::min(s.y0, y); s.y1 = std::max(s.y1, y);
        }
    }
    return st;
}

float percentile(std::vector<float> v, float q) {
    if (v.empty()) return 0.0f;
    const size_t k = static_cast<size_t>(q * (v.size() - 1));
    std::nth_element(v.begin(), v.begin() + static_cast<std::ptrdiff_t>(k), v.end());
    return v[k];
}

int64_t cross(const std::pair<int, int>& o, const std::pair<int, int>& a, const std::pair<int, int>& b) {
    return static_cast<int64_t>(a.first - o.first) * (b.second - o.second) -
           static_cast<int64_t>(a.second - o.second) * (b.first - o.first);
}

// Fills the convex hull of all set pixels of m into out.
void fillConvexHullOf(const Mask& m, int w, int h, Mask& out) {
    out.assign(m.size(), 0);
    std::vector<std::pair<int, int>> pts;
    for (int y = 0; y < h; ++y) {
        int lo = -1, hi = -1;
        for (int x = 0; x < w; ++x) {
            if (m[static_cast<size_t>(y) * w + x]) {
                if (lo < 0) lo = x;
                hi = x;
            }
        }
        if (lo >= 0) {
            pts.emplace_back(lo, y);
            if (hi != lo) pts.emplace_back(hi, y);
        }
    }
    if (pts.empty()) return;
    std::sort(pts.begin(), pts.end());
    std::vector<std::pair<int, int>> hull(pts.size() * 2);
    size_t k = 0;
    for (const auto& p : pts) {
        while (k >= 2 && cross(hull[k - 2], hull[k - 1], p) <= 0) --k;
        hull[k++] = p;
    }
    for (size_t i = pts.size() - 1, t = k + 1; i-- > 0;) {
        const auto& p = pts[i];
        while (k >= t && cross(hull[k - 2], hull[k - 1], p) <= 0) --k;
        hull[k++] = p;
    }
    hull.resize(k > 1 ? k - 1 : k);
    if (hull.size() == 1) {
        out[static_cast<size_t>(hull[0].second) * w + hull[0].first] = 1;
        return;
    }
    int ymin = h, ymax = -1;
    for (const auto& p : hull) { ymin = std::min(ymin, p.second); ymax = std::max(ymax, p.second); }
    const size_t nv = hull.size();
    for (int y = ymin; y <= ymax; ++y) {
        float lo = 1e9f, hi = -1e9f;
        for (size_t i = 0; i < nv; ++i) {
            const auto& a = hull[i];
            const auto& b = hull[(i + 1) % nv];
            const int ya = a.second, yb = b.second;
            if ((y < std::min(ya, yb)) || (y > std::max(ya, yb))) continue;
            if (ya == yb) {
                lo = std::min(lo, static_cast<float>(std::min(a.first, b.first)));
                hi = std::max(hi, static_cast<float>(std::max(a.first, b.first)));
            } else {
                const float t = static_cast<float>(y - ya) / static_cast<float>(yb - ya);
                const float x = a.first + t * (b.first - a.first);
                lo = std::min(lo, x);
                hi = std::max(hi, x);
            }
        }
        if (hi < lo) continue;
        const int xa = std::max(0, static_cast<int>(std::floor(lo + 0.5f)));
        const int xb = std::min(w - 1, static_cast<int>(std::floor(hi + 0.5f)));
        for (int x = xa; x <= xb; ++x) out[static_cast<size_t>(y) * w + x] = 1;
    }
}

} // namespace

bool isolatePageContent(const BitmapGuard& bmp, const BitmapGuard& outMaskBmp, int outStats[3]) {
    outStats[0] = outStats[1] = outStats[2] = 0;
    if (!bmp.isValidRgba() || !outMaskBmp.isValidAlpha8()) return false;
    const int mw = outMaskBmp.width(), mh = outMaskBmp.height();
    for (int y = 0; y < mh; ++y) std::fill(outMaskBmp.rowPtr(y), outMaskBmp.rowPtr(y) + mw, uint8_t{0});

    // ---- working image: long side <= 1024, area average -------------------------------------
    const int srcW = bmp.width(), srcH = bmp.height();
    const float scale = std::min(1.0f, 1024.0f / static_cast<float>(std::max(srcW, srcH)));
    const int w = std::max(32, static_cast<int>(std::lround(srcW * scale)));
    const int h = std::max(32, static_cast<int>(std::lround(srcH * scale)));
    const size_t n = static_cast<size_t>(w) * h;
    const int S = std::max(w, h);
    const float area = static_cast<float>(n);
    Plane L(n), A(n), B(n);
    {
        const float sx = static_cast<float>(srcW) / w, sy = static_cast<float>(srcH) / h;
        for (int y = 0; y < h; ++y) {
            const int ya = std::min(srcH - 1, static_cast<int>(y * sy));
            const int yb = std::max(ya + 1, std::min(srcH, static_cast<int>((y + 1) * sy)));
            for (int x = 0; x < w; ++x) {
                const int xa = std::min(srcW - 1, static_cast<int>(x * sx));
                const int xb = std::max(xa + 1, std::min(srcW, static_cast<int>((x + 1) * sx)));
                float r = 0, g = 0, b = 0;
                int c = 0;
                for (int yy = ya; yy < yb; ++yy) {
                    const uint8_t* row = bmp.rowPtr(yy);
                    for (int xx = xa; xx < xb; ++xx) {
                        r += row[xx * 4]; g += row[xx * 4 + 1]; b += row[xx * 4 + 2];
                        ++c;
                    }
                }
                const size_t i = static_cast<size_t>(y) * w + x;
                rgbToLab(clampu8(r / c), clampu8(g / c), clampu8(b / c), L[i], A[i], B[i]);
            }
        }
    }

    // ---- 1. ink --------------------------------------------------------------------------------
    const int rs = std::max(2, static_cast<int>(std::lround(S / 170.0f)));  // ~6 px: wipes strokes
    Plane bgL;
    grayCloseDisk(L, bgL, w, h, rs);
    Plane C(n), Cmin;
    for (size_t i = 0; i < n; ++i) C[i] = std::hypot(A[i], B[i]);
    grayOpenDisk(C, Cmin, w, h, rs);
    Mask ink(n), weak(n);
    for (size_t i = 0; i < n; ++i) {
        const float bh = bgL[i] - L[i];
        const bool strong = bh > std::max(14.0f, 0.22f * bgL[i]);
        const bool colour = (C[i] - Cmin[i]) > 18.0f && bh > 5.0f;  // red / blue print
        ink[i] = (strong || colour) ? 1 : 0;
        weak[i] = bh > std::max(7.0f, 0.10f * bgL[i]) ? 1 : 0;
    }

    // ---- 2. thick (text-free) regions unlike the paper -------------------------------------------
    float a0 = 0.0f, b0 = 0.0f;
    {
        const int cx0 = w / 4, cx1 = 3 * w / 4, cy0 = h / 4, cy1 = 3 * h / 4;
        std::vector<float> cen;
        cen.reserve(static_cast<size_t>(cx1 - cx0) * (cy1 - cy0));
        for (int y = cy0; y < cy1; ++y) for (int x = cx0; x < cx1; ++x) cen.push_back(bgL[static_cast<size_t>(y) * w + x]);
        const float paperL = percentile(cen, 0.80f);
        std::vector<float> as, bs;
        for (int y = cy0; y < cy1; ++y) {
            for (int x = cx0; x < cx1; ++x) {
                const size_t i = static_cast<size_t>(y) * w + x;
                if (bgL[i] > paperL - 8.0f) { as.push_back(A[i]); bs.push_back(B[i]); }
            }
        }
        a0 = percentile(as, 0.5f);
        b0 = percentile(bs, 0.5f);
    }
    Plane Ab, Bb;
    grayCloseDisk(A, Ab, w, h, rs);
    grayCloseDisk(B, Bb, w, h, rs);
    Plane ill, tmpP;
    {
        Plane dil;
        graySquare(bgL, dil, w, h, std::max(8, S / 40), true);
        graySquare(dil, tmpP, w, h, std::max(8, S / 40), false);
    }
    {
        const int br = std::max(1, static_cast<int>(std::lround(S / 60.0f - 0.5f)));
        Plane t2;
        boxBlur2D(tmpP, t2, w, h, br);
        boxBlur2D(t2, tmpP, w, h, br);
        boxBlur2D(tmpP, ill, w, h, br);
    }
    Mask thick(n);
    for (size_t i = 0; i < n; ++i) {
        const bool dark = bgL[i] < ill[i] - 12.0f;
        const bool chrom = std::hypot(Ab[i] - a0, Bb[i] - b0) > 10.0f;
        thick[i] = (dark || chrom) ? 1 : 0;
    }
    thick = binOpen(thick, w, h, std::max(1, rs / 2));
    thick = binOpen(thick, w, h, std::max(2, S / 120));  // cut thin bridges (photo <-> edge shadow)

    // ---- 3. occluders vs content among the thick regions -------------------------------------------
    Plane grad(n, 0.0f);
    for (int y = 0; y < h; ++y) {
        const int ym = std::max(0, y - 1), yp = std::min(h - 1, y + 1);
        for (int x = 0; x < w; ++x) {
            const int xm = std::max(0, x - 1), xp = std::min(w - 1, x + 1);
            auto at = [&](int xx, int yy) { return L[static_cast<size_t>(yy) * w + xx]; };
            const float gx = (at(xp, ym) + 2 * at(xp, y) + at(xp, yp)) - (at(xm, ym) + 2 * at(xm, y) + at(xm, yp));
            const float gy = (at(xm, yp) + 2 * at(x, yp) + at(xp, yp)) - (at(xm, ym) + 2 * at(x, ym) + at(xp, ym));
            grad[static_cast<size_t>(y) * w + x] = std::hypot(gx, gy);
        }
    }
    auto bdist = [&](int x, int y) { return std::min(std::min(x, w - 1 - x), std::min(y, h - 1 - y)); };
    std::vector<float> thickInsideSq;
    computeSquaredEdtInside(thick, w, h, thickInsideSq);  // "eroded by 3" = inside distance > 3
    std::vector<int> tl;
    const int nt = labelComponents(thick, w, h, true, tl);
    struct ThickInfo {
        int area = 0, contact = 0, depth = 0, erodedCount = 0, inkCount = 0;
        double gradSum = 0, aSum = 0, bSum = 0;
    };
    std::vector<ThickInfo> ti(static_cast<size_t>(nt) + 1);
    const int band = std::max(3, S / 100);
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            const size_t i = static_cast<size_t>(y) * w + x;
            const int l = tl[i];
            if (!l) continue;
            auto& t = ti[static_cast<size_t>(l)];
            ++t.area;
            const int bd = bdist(x, y);
            if (bd < band) ++t.contact;
            t.depth = std::max(t.depth, bd);
            if (thickInsideSq[i] > diskLimit(3)) { ++t.erodedCount; t.gradSum += grad[i]; }
            t.inkCount += ink[i];
            t.aSum += A[i];
            t.bSum += B[i];
        }
    }
    std::vector<uint8_t> cls(static_cast<size_t>(nt) + 1, 0);  // 0 ignore, 1 content, 2 occluder, 3 smooth-small
    for (int l = 1; l <= nt; ++l) {
        const auto& t = ti[static_cast<size_t>(l)];
        if (t.area < area * 0.0004f) continue;
        bool occ = false, smallSmooth = false;
        if (t.contact >= S / 50 && t.depth < S / 40.0f) {
            occ = true;  // slivers hugging the crop edge: page rim, facing page, desk
        } else if (t.area < area * 0.35f) {
            const float tex = t.erodedCount > 30 ? static_cast<float>(t.gradSum / t.erodedCount) : 0.0f;
            const float inkf = static_cast<float>(t.inkCount) / t.area;
            const float ma = static_cast<float>(t.aSum / t.area), mb = static_cast<float>(t.bSum / t.area);
            // skin, nails, sleeves and shadows are warm or neutral, smooth and carry no print
            const bool looksOccluder = !(ma < -4.0f || mb < -4.0f) && inkf < 0.05f && tex < 14.0f;
            if (looksOccluder) {
                if (t.contact >= S / 50 && (t.area < area * 0.045f || t.depth < S / 12.0f)) occ = true;
                else if (t.contact == 0 && t.area < area * 0.01f) smallSmooth = true;
            }
        }
        cls[static_cast<size_t>(l)] = occ ? 2 : (smallSmooth ? 3 : 1);
    }
    Mask occl(n, 0), keepThick(n, 0);
    for (size_t i = 0; i < n; ++i) {
        const uint8_t c = cls[static_cast<size_t>(tl[i])];
        if (c == 2) occl[i] = 1;
        else if (c == 1 || c == 3) keepThick[i] = 1;
    }
    {
        // fingertips split from their finger by the opening: smooth bits right next to an occluder
        const Mask near = binDilate(occl, w, h, std::max(3, S / 60));
        std::vector<uint8_t> promote(static_cast<size_t>(nt) + 1, 0);
        for (size_t i = 0; i < n; ++i) {
            if (cls[static_cast<size_t>(tl[i])] == 3 && near[i]) promote[static_cast<size_t>(tl[i])] = 1;
        }
        for (size_t i = 0; i < n; ++i) {
            if (promote[static_cast<size_t>(tl[i])]) { occl[i] = 1; keepThick[i] = 0; }
        }
    }
    int occluderRegions = 0;
    for (int l = 1; l <= nt; ++l) if (cls[static_cast<size_t>(l)] == 2) ++occluderRegions;

    // Grow occluders over their soft shadow rim (4-connected steps), never into printed strokes.
    {
        const Mask protect = binDilate(ink, w, h, 2);
        const int steps = std::max(2, S / 80);
        std::vector<int> dist(n, -1);
        std::deque<size_t> q;
        for (size_t i = 0; i < n; ++i) if (occl[i]) { dist[i] = 0; q.push_back(i); }
        while (!q.empty()) {
            const size_t i = q.front();
            q.pop_front();
            if (dist[i] >= steps) continue;
            const int x = static_cast<int>(i % w), y = static_cast<int>(i / w);
            const int nb[4][2] = {{x - 1, y}, {x + 1, y}, {x, y - 1}, {x, y + 1}};
            for (const auto& p : nb) {
                if (p[0] < 0 || p[0] >= w || p[1] < 0 || p[1] >= h) continue;
                const size_t j = static_cast<size_t>(p[1]) * w + p[0];
                if (dist[j] >= 0 || protect[j]) continue;
                dist[j] = dist[i] + 1;
                occl[j] = 1;
                q.push_back(j);
            }
        }
    }
    const Mask occlNear = binDilate(occl, w, h, 2);
    for (size_t i = 0; i < n; ++i) if (occlNear[i]) ink[i] = 0;

    // Weak strokes (faint table rules, light print) count when they touch strong ink (hysteresis).
    {
        Mask wk(n);
        for (size_t i = 0; i < n; ++i) wk[i] = ((weak[i] || ink[i]) && !occlNear[i]) ? 1 : 0;
        std::vector<int> wl;
        const int nw = labelComponents(wk, w, h, true, wl);
        std::vector<uint8_t> hasStrong(static_cast<size_t>(nw) + 1, 0);
        for (size_t i = 0; i < n; ++i) if (ink[i] && wl[i]) hasStrong[static_cast<size_t>(wl[i])] = 1;
        for (size_t i = 0; i < n; ++i) ink[i] = (wl[i] && hasStrong[static_cast<size_t>(wl[i])]) ? 1 : 0;
    }
    // The crop's own frame is never content.
    {
        const int fb = std::max(2, S / 250);
        for (int y = 0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                if (x < fb || y < fb || x >= w - fb || y >= h - fb) ink[static_cast<size_t>(y) * w + x] = 0;
            }
        }
    }

    // ---- 4. content blocks, accepted by growing from the centre ----------------------------------
    const int g = std::max(4, S / 90);
    const Mask blocks = binCloseRect(ink, w, h, g, g / 2);
    Mask cand(n);
    for (size_t i = 0; i < n; ++i) cand[i] = (blocks[i] || keepThick[i]) ? 1 : 0;
    std::vector<int> cl;
    const int nc = labelComponents(cand, w, h, true, cl);
    const auto cst = componentStats(cl, nc, w, h);
    std::vector<float> inkInsideSq;
    computeSquaredEdtInside(ink, w, h, inkInsideSq);
    std::vector<float> maxDt(static_cast<size_t>(nc) + 1, 0.0f);
    std::vector<int> inkCount(static_cast<size_t>(nc) + 1, 0);
    for (size_t i = 0; i < n; ++i) {
        const int l = cl[i];
        if (!l) continue;
        if (ink[i]) {
            ++inkCount[static_cast<size_t>(l)];
            maxDt[static_cast<size_t>(l)] = std::max(maxDt[static_cast<size_t>(l)], std::sqrt(inkInsideSq[i]));
        }
    }
    std::vector<uint8_t> ok(static_cast<size_t>(nc) + 1, 0);
    const int edge = std::max(4, S / 60), thin = std::max(3, S / 120);
    for (int l = 1; l <= nc; ++l) {
        const auto& s = cst[static_cast<size_t>(l)];
        if (s.area < std::max(12.0f, area * 0.00002f)) continue;
        const int bw = s.x1 - s.x0 + 1, bh = s.y1 - s.y0 + 1;
        const bool nearEdge = s.x0 < edge || s.y0 < edge || s.x0 + bw > w - edge || s.y0 + bh > h - edge;
        // thin lines hugging the crop edge = the physical page edge / facing page rim
        if (nearEdge && ((bh < thin && bw > 5 * bh) || (bw < thin && bh > 5 * bw))) continue;
        // solid round blobs (punch holes, dust, staples): glyph strokes are thin
        if (s.area < area * 0.0015f && maxDt[static_cast<size_t>(l)] > S / 300.0f &&
            inkCount[static_cast<size_t>(l)] > 0.5f * s.area) {
            continue;
        }
        ok[static_cast<size_t>(l)] = 1;
    }
    std::vector<uint8_t> acc(static_cast<size_t>(nc) + 1, 0);
    bool anySeed = false;
    for (int y = static_cast<int>(h * 0.3f); y < static_cast<int>(h * 0.7f); ++y) {
        for (int x = static_cast<int>(w * 0.3f); x < static_cast<int>(w * 0.7f); ++x) {
            const int l = cl[static_cast<size_t>(y) * w + x];
            if (l && ok[static_cast<size_t>(l)]) { acc[static_cast<size_t>(l)] = 1; anySeed = true; }
        }
    }
    if (!anySeed) {
        int best = 0;
        for (int l = 1; l <= nc; ++l) {
            if (ok[static_cast<size_t>(l)] && (!best || cst[static_cast<size_t>(l)].area > cst[static_cast<size_t>(best)].area)) best = l;
        }
        if (!best) return false;
        acc[static_cast<size_t>(best)] = 1;
    }
    // Geodesic growth (chamfer 5/7) through free paper: reaching an acceptable block within D
    // accepts it, and its pixels become new sources at distance 0.
    {
        const Mask blocked = binDilate(occl, w, h, std::max(2, S / 200));
        const int D = std::max(16, S / 8) * 5;
        std::vector<int> dist(n, std::numeric_limits<int>::max());
        std::vector<std::vector<size_t>> buckets(static_cast<size_t>(D) + 8);
        std::vector<std::vector<size_t>> members(static_cast<size_t>(nc) + 1);
        for (size_t i = 0; i < n; ++i) if (cl[i]) members[static_cast<size_t>(cl[i])].push_back(i);
        std::deque<size_t> zero;
        for (int l = 1; l <= nc; ++l) {
            if (!acc[static_cast<size_t>(l)]) continue;
            for (size_t i : members[static_cast<size_t>(l)]) { dist[i] = 0; zero.push_back(i); }
        }
        // Dijkstra over a bucket queue; distance-0 sources can be added at any time (newly
        // accepted blocks), so they live in their own FIFO processed first.
        int cur = 0;
        while (true) {
            size_t i;
            int di;
            if (!zero.empty()) {
                i = zero.front(); zero.pop_front(); di = 0;
                if (dist[i] != 0) continue;
            } else {
                while (cur <= D && buckets[static_cast<size_t>(cur)].empty()) ++cur;
                if (cur > D) break;
                i = buckets[static_cast<size_t>(cur)].back();
                buckets[static_cast<size_t>(cur)].pop_back();
                di = cur;
                if (dist[i] != di) continue;
            }
            const int l = cl[i];
            if (di > 0 && l && ok[static_cast<size_t>(l)] && !acc[static_cast<size_t>(l)]) {
                acc[static_cast<size_t>(l)] = 1;
                for (size_t j : members[static_cast<size_t>(l)]) { dist[j] = 0; zero.push_back(j); }
                cur = 0;
                continue;
            }
            const int x = static_cast<int>(i % w), y = static_cast<int>(i / w);
            for (int dy = -1; dy <= 1; ++dy) {
                for (int dx = -1; dx <= 1; ++dx) {
                    if (!dx && !dy) continue;
                    const int nx = x + dx, ny = y + dy;
                    if (nx < 0 || nx >= w || ny < 0 || ny >= h) continue;
                    const size_t j = static_cast<size_t>(ny) * w + nx;
                    if (blocked[j]) continue;
                    const int nd = di + ((dx && dy) ? 7 : 5);
                    if (nd > D || nd >= dist[j]) continue;
                    dist[j] = nd;
                    buckets[static_cast<size_t>(nd)].push_back(j);
                    if (nd < cur) cur = nd;
                }
            }
        }
    }
    Mask accm(n, 0);
    int keptBlocks = 0;
    for (int l = 1; l <= nc; ++l) if (acc[static_cast<size_t>(l)]) ++keptBlocks;
    for (size_t i = 0; i < n; ++i) if (cl[i] && acc[static_cast<size_t>(cl[i])]) accm[i] = 1;

    // ---- 5. kept region = convex envelope minus occluders, holes filled, padded --------------------
    Mask hull;
    fillConvexHullOf(accm, w, h, hull);
    const Mask occlPad = binDilate(occl, w, h, std::max(2, S / 150));
    for (size_t i = 0; i < n; ++i) if (occlPad[i]) hull[i] = 0;
    hull = binOpen(hull, w, h, 3);
    {
        // fill holes: background not 4-connected to the image border
        std::vector<uint8_t> seen(n, 0);
        std::deque<size_t> q;
        auto push = [&](int x, int y) {
            const size_t i = static_cast<size_t>(y) * w + x;
            if (!hull[i] && !seen[i]) { seen[i] = 1; q.push_back(i); }
        };
        for (int x = 0; x < w; ++x) { push(x, 0); push(x, h - 1); }
        for (int y = 0; y < h; ++y) { push(0, y); push(w - 1, y); }
        while (!q.empty()) {
            const size_t i = q.front();
            q.pop_front();
            const int x = static_cast<int>(i % w), y = static_cast<int>(i / w);
            if (x > 0) push(x - 1, y);
            if (x < w - 1) push(x + 1, y);
            if (y > 0) push(x, y - 1);
            if (y < h - 1) push(x, y + 1);
        }
        for (size_t i = 0; i < n; ++i) if (!hull[i] && !seen[i]) hull[i] = 1;
    }
    const Mask keep = binDilate(hull, w, h, std::max(2, S / 150));
    size_t keptPx = 0;
    for (size_t i = 0; i < n; ++i) keptPx += keep[i];
    const float keptFrac = static_cast<float>(keptPx) / area;
    outStats[1] = keptBlocks;
    outStats[2] = occluderRegions;
    // Almost nothing found (blank page, unreadable photo): removing nothing is the safe answer.
    if (keptFrac < 0.03f) return false;
    outStats[0] = static_cast<int>(std::lround(keptFrac * 1000.0f));

    // ---- output: removal mask at the mask's own size (majority vote) ------------------------------
    const float fx = static_cast<float>(w) / mw, fy = static_cast<float>(h) / mh;
    for (int y = 0; y < mh; ++y) {
        uint8_t* row = outMaskBmp.rowPtr(y);
        const int ya = std::min(h - 1, static_cast<int>(y * fy));
        const int yb = std::max(ya + 1, std::min(h, static_cast<int>(std::ceil((y + 1) * fy))));
        for (int x = 0; x < mw; ++x) {
            const int xa = std::min(w - 1, static_cast<int>(x * fx));
            const int xb = std::max(xa + 1, std::min(w, static_cast<int>(std::ceil((x + 1) * fx))));
            int rem = 0, tot = 0;
            for (int yy = ya; yy < yb; ++yy) {
                for (int xx = xa; xx < xb; ++xx) {
                    rem += keep[static_cast<size_t>(yy) * w + xx] ? 0 : 1;
                    ++tot;
                }
            }
            row[x] = (rem * 2 > tot) ? 255 : 0;
        }
    }
    return true;
}

} // namespace yaps
