/*
 * yaps-desktop: GPU (OpenCL) version of applyDocumentFilter's full-resolution tone pass for
 * AUTO_CLEAN (1), MAGIC_COLOR (2), SOFT_GRAYSCALE (3) and WHITEBOARD (6).
 *
 * The kernel re-states the CPU loop (inpaint_filter_engine.cpp, "Remaining filters") operation by
 * operation: same expression order, FP_CONTRACT OFF (no FMA), correctly rounded division, the
 * same msun cbrtf, the same table-driven powf (tables shared with fast_math.cpp) and the same
 * double-precision hypotf. PcParityTest compares every pixel against the phone engine.
 *
 * OpenCL.dll is loaded at runtime (shipped with the GPU driver, no SDK). Any failure, or
 * YAPS_GPU=0, leaves the hook returning false and the CPU path runs.
 */
#include "native_common.h"

#include <windows.h>

#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <mutex>
#include <unordered_map>
#include <cstring>
#include <string>
#include <vector>

extern "C" const double* yaps_pow_table(int which);

namespace {

typedef int cl_int;
typedef unsigned int cl_uint;
typedef unsigned long long cl_bitfield;
typedef struct _p* cl_platform_id;
typedef struct _d* cl_device_id;
typedef struct _c* cl_context;
typedef struct _q* cl_command_queue;
typedef struct _m* cl_mem;
typedef struct _pr* cl_program;
typedef struct _k* cl_kernel;
typedef struct _e* cl_event;

constexpr cl_bitfield CL_DEVICE_TYPE_GPU = 1u << 2;
constexpr cl_uint CL_DEVICE_NAME = 0x102B;
constexpr cl_uint CL_DEVICE_EXTENSIONS = 0x1030;
constexpr cl_uint CL_PROGRAM_BUILD_LOG = 0x1183;
constexpr cl_bitfield CL_MEM_WRITE_ONLY = 1u << 1;
constexpr cl_bitfield CL_MEM_READ_ONLY = 1u << 2;
constexpr cl_bitfield CL_MEM_COPY_HOST_PTR = 1u << 5;
constexpr cl_uint CL_TRUE = 1;
constexpr cl_uint CL_FALSE = 0;
constexpr cl_int CL_COMPLETE = 0;

#define YAPS_CL_FN(ret, name, args) typedef ret(__stdcall* PFN_##name) args; PFN_##name p##name = nullptr;
YAPS_CL_FN(cl_int, clGetPlatformIDs, (cl_uint, cl_platform_id*, cl_uint*))
YAPS_CL_FN(cl_int, clGetDeviceIDs, (cl_platform_id, cl_bitfield, cl_uint, cl_device_id*, cl_uint*))
YAPS_CL_FN(cl_int, clGetDeviceInfo, (cl_device_id, cl_uint, size_t, void*, size_t*))
YAPS_CL_FN(cl_context, clCreateContext, (const intptr_t*, cl_uint, const cl_device_id*, void*, void*, cl_int*))
YAPS_CL_FN(cl_command_queue, clCreateCommandQueue, (cl_context, cl_device_id, cl_bitfield, cl_int*))
YAPS_CL_FN(cl_program, clCreateProgramWithSource, (cl_context, cl_uint, const char**, const size_t*, cl_int*))
YAPS_CL_FN(cl_int, clBuildProgram, (cl_program, cl_uint, const cl_device_id*, const char*, void*, void*))
YAPS_CL_FN(cl_int, clGetProgramBuildInfo, (cl_program, cl_device_id, cl_uint, size_t, void*, size_t*))
YAPS_CL_FN(cl_kernel, clCreateKernel, (cl_program, const char*, cl_int*))
YAPS_CL_FN(cl_mem, clCreateBuffer, (cl_context, cl_bitfield, size_t, void*, cl_int*))
YAPS_CL_FN(cl_int, clReleaseMemObject, (cl_mem))
YAPS_CL_FN(cl_int, clSetKernelArg, (cl_kernel, cl_uint, size_t, const void*))
YAPS_CL_FN(cl_int, clEnqueueNDRangeKernel, (cl_command_queue, cl_kernel, cl_uint, const size_t*, const size_t*, const size_t*, cl_uint, const cl_event*, cl_event*))
YAPS_CL_FN(cl_int, clEnqueueReadBuffer, (cl_command_queue, cl_mem, cl_uint, size_t, size_t, void*, cl_uint, const cl_event*, cl_event*))
YAPS_CL_FN(cl_int, clFinish, (cl_command_queue))
YAPS_CL_FN(void*, clEnqueueMapBuffer, (cl_command_queue, cl_mem, cl_uint, cl_bitfield, size_t, size_t, cl_uint, const cl_event*, cl_event*, cl_int*))
YAPS_CL_FN(cl_int, clEnqueueUnmapMemObject, (cl_command_queue, cl_mem, void*, cl_uint, const cl_event*, cl_event*))
YAPS_CL_FN(cl_int, clFlush, (cl_command_queue))
YAPS_CL_FN(cl_int, clReleaseEvent, (cl_event))
YAPS_CL_FN(cl_int, clSetEventCallback, (cl_event, cl_int, void(__stdcall*)(cl_event, cl_int, void*), void*))
YAPS_CL_FN(cl_int, clEnqueueWriteBuffer, (cl_command_queue, cl_mem, cl_uint, size_t, size_t, const void*, cl_uint, const cl_event*, cl_event*))

const char* kKernel = R"CL(
#pragma OPENCL EXTENSION cl_khr_fp64 : enable
#pragma OPENCL FP_CONTRACT OFF

inline float clampf_(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }
inline float maxf_(float a, float b) { return (a < b) ? b : a; }
inline uchar clampu8_(float v) { if (v <= 0.0f) return 0; if (v >= 255.0f) return 255; return (uchar)(v + 0.5f); }
inline float smooth_(float e0, float e1, float x) {
    float t = clampf_((x - e0) / maxf_(1e-5f, e1 - e0), 0.0f, 1.0f);
    return t * t * (3.0f - 2.0f * t);
}
inline float luma_(uchar r, uchar g, uchar b) { return 0.299f * r + 0.587f * g + 0.114f * b; }

float sampleB(__global const float* d, int w, int h, float x, float y) {
    x = clampf_(x, 0.0f, (float)(w - 1));
    y = clampf_(y, 0.0f, (float)(h - 1));
    int x0 = (int)x;
    int y0 = (int)y;
    int x1 = min(x0 + 1, w - 1);
    int y1 = min(y0 + 1, h - 1);
    float fx = x - x0;
    float fy = y - y0;
    float v00 = d[y0 * w + x0];
    float v10 = d[y0 * w + x1];
    float v01 = d[y1 * w + x0];
    float v11 = d[y1 * w + x1];
    return (v00 * (1.0f - fx) + v10 * fx) * (1.0f - fy) + (v01 * (1.0f - fx) + v11 * fx) * fy;
}

float msun_cbrtf(float x) {
    const uint B1 = 709958130u, B2 = 642849266u;
    uint hx = as_uint(x);
    uint sign = hx & 0x80000000u;
    hx ^= sign;
    if (hx >= 0x7f800000u) return x + x;
    float t;
    if (hx < 0x00800000u) {
        if (hx == 0) return x;
        t = as_float(0x4b800000u);
        t *= x;
        uint high = as_uint(t);
        t = as_float(sign | ((high & 0x7fffffffu) / 3u + B2));
    } else {
        t = as_float(sign | (hx / 3u + B1));
    }
    double T = t;
    double r = T * T * T;
    T = T * ((double)x + x + r) / (x + r + r);
    r = T * T * T;
    T = T * ((double)x + x + r) / (x + r + r);
    return (float)T;
}

#define KLN2 0.6931471805599453094172321214581766
#define KINVLN2 1.4426950408889634073599246810018921

double log2F(double x, __constant double* invc, __constant double* log2c) {
    ulong u = as_ulong(x);
    int e = (int)((u >> 52) & 0x7FF) - 1023;
    int i = (int)((u >> 46) & 63);
    double m = as_double((u & 0x000FFFFFFFFFFFFFUL) | 0x3FF0000000000000UL);
    double r = m * invc[i] - 1.0;
    double p = -1.0 / 8.0;
    p = p * r + 1.0 / 7.0;
    p = p * r - 1.0 / 6.0;
    p = p * r + 1.0 / 5.0;
    p = p * r - 1.0 / 4.0;
    p = p * r + 1.0 / 3.0;
    p = p * r - 1.0 / 2.0;
    p = p * r + 1.0;
    return (double)e + log2c[i] + (p * r) * KINVLN2;
}

double exp2F(double t, __constant double* exp2j) {
    double k = (t * 64.0 + 0x1.8p52) - 0x1.8p52;
    double f = t - k * (1.0 / 64.0);
    int ki = (int)k;
    int j = ki & 63;
    int n = (ki - j) / 64;
    double r = f * KLN2;
    double p = 1.0 / 5040.0;
    p = p * r + 1.0 / 720.0;
    p = p * r + 1.0 / 120.0;
    p = p * r + 1.0 / 24.0;
    p = p * r + 1.0 / 6.0;
    p = p * r + 0.5;
    p = p * r + 1.0;
    p = p * r + 1.0;
    int h = n / 2;
    return exp2j[j] * p * as_double((ulong)(h + 1023) << 52) * as_double((ulong)(n - h + 1023) << 52);
}

/* powf for 0 <= x, y > 0 finite (all tone-pass calls), same result as fast_math.cpp powf. */
float powPos(float x, float y, __constant double* invc, __constant double* log2c, __constant double* exp2j) {
    if (x == 0.0f) return 0.0f;
    if (x == 1.0f) return 1.0f;
    double t = (double)y * log2F((double)x, invc, log2c);
    return (float)exp2F(t, exp2j);
}

float hypotf_(float a, float b) { double x = a; double y = b; return (float)sqrt(x * x + y * y); }

float labF_(float t) {
    const float kDelta3 = 0.008856451679035631f;
    const float kFactor = 7.787037037037037f;
    const float kOffset = 16.0f / 116.0f;
    return (t > kDelta3) ? msun_cbrtf(t) : (kFactor * t + kOffset);
}

float labInvF_(float t) {
    const float kDelta = 6.0f / 29.0f;
    const float kDelta2x3 = 3.0f * kDelta * kDelta;
    const float kOffset = 4.0f / 29.0f;
    return (t > kDelta) ? (t * t * t) : (kDelta2x3 * (t - kOffset));
}

void rgbToLab_(uchar r, uchar g, uchar b, __constant float* lut, float* L, float* A, float* B) {
    float rl = lut[r];
    float gl = lut[g];
    float bl = lut[b];
    float x = (0.4124564f * rl + 0.3575761f * gl + 0.1804375f * bl) / 0.95047f;
    float y = (0.2126729f * rl + 0.7151522f * gl + 0.0721750f * bl);
    float z = (0.0193339f * rl + 0.1191920f * gl + 0.9503041f * bl) / 1.08883f;
    float fx = labF_(x);
    float fy = labF_(y);
    float fz = labF_(z);
    *L = 116.0f * fy - 16.0f;
    *A = 500.0f * (fx - fy);
    *B = 200.0f * (fy - fz);
}

/* rgbToLab_ of an 8-bit colour from the 16.7M-entry table built by buildLabLut (same function, same
   GPU, so identical values); useLut 0 computes it directly. */
inline void labOf(uchar r, uchar g, uchar b, __constant float* lut, __global const float* labLut, int useLut,
                  float* L, float* A, float* B) {
    if (useLut) {
        size_t i = (((size_t)r << 16) | ((size_t)g << 8) | (size_t)b) * 3;
        *L = labLut[i];
        *A = labLut[i + 1];
        *B = labLut[i + 2];
    } else {
        rgbToLab_(r, g, b, lut, L, A, B);
    }
}

__kernel void buildLabLut(__constant float* lut, __global float* out) {
    const int id = get_global_id(0);
    if (id >= (1 << 24)) return;
    float L, A, B;
    rgbToLab_((uchar)(id >> 16), (uchar)((id >> 8) & 255), (uchar)(id & 255), lut, &L, &A, &B);
    out[(size_t)id * 3] = L;
    out[(size_t)id * 3 + 1] = A;
    out[(size_t)id * 3 + 2] = B;
}

uchar linToSrgb(float c, __constant double* invc, __constant double* log2c, __constant double* exp2j) {
    c = clampf_(c, 0.0f, 1.0f);
    float s = (c <= 0.0031308f) ? (12.92f * c) : (1.055f * powPos(c, 1.0f / 2.4f, invc, log2c, exp2j) - 0.055f);
    return clampu8_(s * 255.0f);
}

void labToRgb_(float L, float a, float bb, __constant double* invc, __constant double* log2c, __constant double* exp2j,
               uchar* r, uchar* g, uchar* b) {
    float fy = (L + 16.0f) / 116.0f;
    float fx = fy + a / 500.0f;
    float fz = fy - bb / 200.0f;
    float x = 0.95047f * labInvF_(fx);
    float y = labInvF_(fy);
    float z = 1.08883f * labInvF_(fz);
    float rl =  3.2404542f * x - 1.5371385f * y - 0.4985314f * z;
    float gl = -0.9692660f * x + 1.8760108f * y + 0.0415560f * z;
    float bl =  0.0556434f * x - 0.2040259f * y + 1.0572252f * z;
    *r = linToSrgb(rl, invc, log2c, exp2j);
    *g = linToSrgb(gl, invc, log2c, exp2j);
    *b = linToSrgb(bl, invc, log2c, exp2j);
}

/* fillLumaRow for one pixel (row clamped like the CPU's yc). */
float normPixel(__global const uchar* src, int srcStride, int W, int H, int x, int y, int runWF, float target,
                __global const float* wfR, __global const float* wfG, __global const float* wfB, int dw, int dh,
                float dScaleX, float dScaleY, float wpR, float wpG, float wpB,
                float* br, float* bg, float* bb, float* nr, float* ng, float* nb) {
    int yc = clamp(y, 0, H - 1);
    float dy = (yc + 0.5f) * dScaleY - 0.5f;
    __global const uchar* sp = src + (size_t)yc * srcStride + (size_t)x * 4;
    if (runWF) {
        float dx = (x + 0.5f) * dScaleX - 0.5f;
        *br = maxf_(24.0f, sampleB(wfR, dw, dh, dx, dy));
        *bg = maxf_(24.0f, sampleB(wfG, dw, dh, dx, dy));
        *bb = maxf_(24.0f, sampleB(wfB, dw, dh, dx, dy));
    } else {
        *br = wpR; *bg = wpG; *bb = wpB;
    }
    *nr = clampf_(sp[0] * (target / *br), 0.0f, 255.0f);
    *ng = clampf_(sp[1] * (target / *bg), 0.0f, 255.0f);
    *nb = clampf_(sp[2] * (target / *bb), 0.0f, 255.0f);
    return luma_(clampu8_(*nr), clampu8_(*ng), clampu8_(*nb));
}

float lumaAt(__global const uchar* src, int srcStride, int W, int H, int x, int y, int runWF, float target,
             __global const float* wfR, __global const float* wfG, __global const float* wfB, int dw, int dh,
             float dScaleX, float dScaleY, float wpR, float wpG, float wpB) {
    float a, b, c, d, e, f;
    return normPixel(src, srcStride, W, H, x, y, runWF, target, wfR, wfG, wfB, dw, dh, dScaleX, dScaleY, wpR, wpG, wpB,
                     &a, &b, &c, &d, &e, &f);
}

void finalize_(uchar oR, uchar oG, uchar oB, float fR, float fG, float fB, float intensity, int adjust, float cScale,
               float bOff, __global uchar* out) {
    float r = oR + (fR - oR) * intensity;
    float g = oG + (fG - oG) * intensity;
    float b = oB + (fB - oB) * intensity;
    if (adjust) {
        r = (r - 127.5f) * cScale + 127.5f + bOff;
        g = (g - 127.5f) * cScale + 127.5f + bOff;
        b = (b - 127.5f) * cScale + 127.5f + bOff;
    }
    out[0] = clampu8_(r);
    out[1] = clampu8_(g);
    out[2] = clampu8_(b);
    out[3] = 255;
}

__kernel void tone(__global const uchar* src, __global uchar* dst, int W, int H, int srcStride, int dstStride,
                   int ord, int runWF, __global const float* wfR, __global const float* wfG, __global const float* wfB,
                   __global const float* pmask, int dw, int dh, __constant float* P, __constant float* lut,
                   __constant double* invc, __constant double* log2c, __constant double* exp2j,
                   __global const float* labLut, int useLut) {
    const int x = get_global_id(0);
    const int y = get_global_id(1);
    if (x >= W || y >= H) return;
    const float dScaleX = P[0], dScaleY = P[1], wpR = P[2], wpG = P[3], wpB = P[4], blackAnchor = P[5];
    const float autoR = P[6], autoG = P[7], autoB = P[8], grayScale = P[9], intensity = P[10];
    const int adjust = P[11] != 0.0f;
    const float cScale = P[12], bOff = P[13];

    float dx = (x + 0.5f) * dScaleX - 0.5f;
    float dy = (y + 0.5f) * dScaleY - 0.5f;
    __global const uchar* sp = src + (size_t)y * srcStride + (size_t)x * 4;
    __global uchar* out = dst + (size_t)y * dstStride + (size_t)x * 4;

    if (ord == 1 || ord == 3) {
        float br = wpR, bg = wpG, bb = wpB;
        if (runWF) {
            br = maxf_(24.0f, sampleB(wfR, dw, dh, dx, dy));
            bg = maxf_(24.0f, sampleB(wfG, dw, dh, dx, dy));
            bb = maxf_(24.0f, sampleB(wfB, dw, dh, dx, dy));
        }
        if (ord == 1) {
            float fr, fg, fb;
            if (runWF) {
                float nr = clampf_(sp[0] * (248.0f / br), 0.0f, 255.0f);
                float ng = clampf_(sp[1] * (248.0f / bg), 0.0f, 255.0f);
                float nb = clampf_(sp[2] * (248.0f / bb), 0.0f, 255.0f);
                fr = clampf_(sp[0] * 0.15f + nr * 0.85f, 0.0f, 255.0f);
                fg = clampf_(sp[1] * 0.15f + ng * 0.85f, 0.0f, 255.0f);
                fb = clampf_(sp[2] * 0.15f + nb * 0.85f, 0.0f, 255.0f);
            } else {
                float nr = clampf_((sp[0] - blackAnchor) * autoR, 0.0f, 255.0f);
                float ng = clampf_((sp[1] - blackAnchor) * autoG, 0.0f, 255.0f);
                float nb = clampf_((sp[2] - blackAnchor) * autoB, 0.0f, 255.0f);
                fr = clampf_(sp[0] * 0.20f + nr * 0.80f, 0.0f, 255.0f);
                fg = clampf_(sp[1] * 0.20f + ng * 0.80f, 0.0f, 255.0f);
                fb = clampf_(sp[2] * 0.20f + nb * 0.80f, 0.0f, 255.0f);
            }
            float l = 0.299f * fr + 0.587f * fg + 0.114f * fb;
            float lift = smooth_(205.0f, 248.0f, l) * 0.52f;
            fr += (255.0f - fr) * lift;
            fg += (255.0f - fg) * lift;
            fb += (255.0f - fb) * lift;
            finalize_(sp[0], sp[1], sp[2], fr, fg, fb, intensity, adjust, cScale, bOff, out);
        } else {
            float ySrc = luma_(sp[0], sp[1], sp[2]);
            float yn;
            if (runWF) {
                float yBg = maxf_(24.0f, 0.299f * br + 0.587f * bg + 0.114f * bb);
                yn = clampf_(ySrc * (252.0f / yBg), 0.0f, 255.0f);
            } else {
                yn = clampf_((ySrc - blackAnchor) * grayScale, 0.0f, 255.0f);
            }
            float whiteLift = smooth_(192.0f, 242.0f, yn);
            float outY = yn + (255.0f - yn) * whiteLift * 0.88f;
            float inkPull = 1.0f - smooth_(24.0f, 150.0f, yn);
            outY = clampf_(outY - inkPull * 18.0f, 0.0f, 255.0f);
            finalize_(sp[0], sp[1], sp[2], outY, outY, outY, intensity, adjust, cScale, bOff, out);
        }
        return;
    }

    // 2 MAGIC_COLOR, 6 WHITEBOARD: 3x3 window of white-balanced lumas (fillLumaRow).
    const float target = (ord == 6) ? 254.0f : 252.0f;
    float br, bg, bb, nr, ng, nb;
    const float lc = normPixel(src, srcStride, W, H, x, y, runWF, target, wfR, wfG, wfB, dw, dh, dScaleX, dScaleY,
                               wpR, wpG, wpB, &br, &bg, &bb, &nr, &ng, &nb);
    const int xm = max(0, x - 1), xp = min(W - 1, x + 1);
#define LA(xx, yy) lumaAt(src, srcStride, W, H, xx, yy, runWF, target, wfR, wfG, wfB, dw, dh, dScaleX, dScaleY, wpR, wpG, wpB)
    const float pM = LA(xm, y - 1), pC = LA(x, y - 1), pP = LA(xp, y - 1);
    const float cM = LA(xm, y), cP = LA(xp, y);
    const float nM = LA(xm, y + 1), nC = LA(x, y + 1), nP = LA(xp, y + 1);
#undef LA
    const float win = (pM + pC + pP + cM + lc + cP + nM + nC + nP) * (1.0f / 9.0f);

    if (ord == 2) {
        float pm = sampleB(pmask, dw, dh, dx, dy);
        float docWeight = 1.0f - pm;
        float rMix = nr * docWeight + clampf_(sp[0] * (242.0f / maxf_(80.0f, br)), 0.0f, 255.0f) * pm;
        float gMix = ng * docWeight + clampf_(sp[1] * (242.0f / maxf_(80.0f, bg)), 0.0f, 255.0f) * pm;
        float bMix = nb * docWeight + clampf_(sp[2] * (242.0f / maxf_(80.0f, bb)), 0.0f, 255.0f) * pm;
        float L, a, b;
        labOf(clampu8_(rMix), clampu8_(gMix), clampu8_(bMix), lut, labLut, useLut, &L, &a, &b);
        float hp = lc - win;
        float edgeMask = smooth_(6.0f, 20.0f, fabs(hp));
        L = clampf_(L + hp * 0.14f * edgeMask * docWeight, 0.0f, 100.0f);
        if (!runWF) {
            float tL = clampf_(L / 100.0f, 0.0f, 1.0f);
            float lRaised = 100.0f * powPos(tL, 0.70f, invc, log2c, exp2j);
            L += (lRaised - L) * smooth_(24.0f, 54.0f, L) * docWeight;
        }
        float whiteKnee = smooth_(75.0f, 94.0f, L);
        float L_out = L + (100.0f - L) * whiteKnee * 0.96f * docWeight;
        float darkKnee = 1.0f - smooth_(10.0f, 64.0f, L);
        L_out -= darkKnee * 13.0f * docWeight;
        float chroma = hypotf_(a, b);
        float paperNeutral = whiteKnee * (1.0f - smooth_(8.0f, 18.0f, chroma));
        float chromaGain = (1.0f - paperNeutral * 0.90f * docWeight) *
                           (1.0f + 0.25f * smooth_(10.0f, 26.0f, chroma) * docWeight);
        uchar r8, g8, b8;
        labToRgb_(clampf_(L_out, 0.0f, 100.0f), a * chromaGain, b * chromaGain, invc, log2c, exp2j, &r8, &g8, &b8);
        finalize_(sp[0], sp[1], sp[2], r8, g8, b8, intensity, adjust, cScale, bOff, out);
    } else {
        float strokeDip = maxf_(0.0f, win - lc);
        float L, a, b;
        labOf(clampu8_(nr), clampu8_(ng), clampu8_(nb), lut, labLut, useLut, &L, &a, &b);
        float chroma = hypotf_(a, b);
        float isBoard = smooth_(74.0f, 92.0f, L) * (1.0f - smooth_(9.0f, 20.0f, chroma));
        float L_out = L + (100.0f - L) * isBoard * 0.96f;
        L_out -= strokeDip * 0.45f;
        if (chroma > 10.0f || L < 75.0f) {
            L_out -= (1.0f - smooth_(20.0f, 82.0f, L)) * 16.0f;
        }
        float markerGain = (1.0f - isBoard * 0.95f) * 1.38f;
        uchar r8, g8, b8;
        labToRgb_(clampf_(L_out, 0.0f, 100.0f), a * markerGain, b * markerGain, invc, log2c, exp2j, &r8, &g8, &b8);
        finalize_(sp[0], sp[1], sp[2], r8, g8, b8, intensity, adjust, cScale, bOff, out);
    }
}

/* ---- warpBitmapWithMeshExact steps 4-5 (mesh_warp_engine.cpp), same arithmetic ---- */
__kernel void blurH(__global const uchar* src, int srcStride, int sw, int sh, __constant float* kw, int radius,
                    __global float* tmp) {
    const int x = get_global_id(0);
    const int y = get_global_id(1);
    if (x >= sw || y >= sh) return;
    __global const uchar* row = src + (size_t)y * srcStride;
    float r = 0.0f, g = 0.0f, b = 0.0f;
    for (int k = -radius; k <= radius; ++k) {
        int sx = clamp(x + k, 0, sw - 1);
        __global const uchar* p = row + sx * 4;
        float wk = kw[k + radius];
        r += p[0] * wk;
        g += p[1] * wk;
        b += p[2] * wk;
    }
    size_t o = ((size_t)y * sw + x) * 3;
    tmp[o] = r; tmp[o + 1] = g; tmp[o + 2] = b;
}

__kernel void blurV(__global const float* tmp, int sw, int sh, __constant float* kw, int radius, __global uchar* out) {
    const int x = get_global_id(0);
    const int y = get_global_id(1);
    if (x >= sw || y >= sh) return;
    float r = 0.0f, g = 0.0f, b = 0.0f;
    for (int k = -radius; k <= radius; ++k) {
        int sy = clamp(y + k, 0, sh - 1);
        __global const float* p = tmp + ((size_t)sy * sw + x) * 3;
        float wk = kw[k + radius];
        r += p[0] * wk;
        g += p[1] * wk;
        b += p[2] * wk;
    }
    __global uchar* d = out + ((size_t)y * sw + x) * 4;
    d[0] = clampu8_(r); d[1] = clampu8_(g); d[2] = clampu8_(b); d[3] = 255;
}

inline void crW(float t, float* w) {
    const float t2 = t * t;
    const float t3 = t2 * t;
    w[0] = 0.5f * (-t + 2.0f * t2 - t3);
    w[1] = 0.5f * (2.0f - 5.0f * t2 + 3.0f * t3);
    w[2] = 0.5f * (t + 4.0f * t2 - 3.0f * t3);
    w[3] = 0.5f * (-t2 + t3);
}

__kernel void meshWarp(__global const uchar* srcData, int srcStride, int sw, int sh, __global uchar* dst, int dstStride,
                       int outW, int outH, __global const float* interX, __global const float* interY,
                       __global const int* yBase, __global const float* yW, __global const float* luT,
                       __global const float* bumpT, __constant float* M) {
    const int x = get_global_id(0);
    const int y = get_global_id(1);
    if (x >= outW || y >= outH) return;
    const int hasBend = M[0] != 0.0f;
    const int useBilinear = M[1] != 0.0f;
    const float maxSrcX = M[2], maxSrcY = M[3], invH = M[4];
    const float topBendX = M[5], topBendY = M[6], bottomBendX = M[7], bottomBendY = M[8];
    const float leftBendX = M[9], leftBendY = M[10], rightBendX = M[11], rightBendY = M[12];
    const int b = yBase[y];
    const float wy0 = yW[y * 4], wy1 = yW[y * 4 + 1], wy2 = yW[y * 4 + 2], wy3 = yW[y * 4 + 3];
    __global const float* rX0 = interX + (size_t)b * outW;
    __global const float* rX1 = rX0 + outW;
    __global const float* rX2 = rX1 + outW;
    __global const float* rX3 = rX2 + outW;
    __global const float* rY0 = interY + (size_t)b * outW;
    __global const float* rY1 = rY0 + outW;
    __global const float* rY2 = rY1 + outW;
    __global const float* rY3 = rY2 + outW;
    float nx = rX0[x] * wy0 + rX1[x] * wy1 + rX2[x] * wy2 + rX3[x] * wy3;
    float ny = rY0[x] * wy0 + rY1[x] * wy1 + rY2[x] * wy2 + rY3[x] * wy3;
    if (hasBend) {
        const float lv = clampf_((float)y * invH, 0.0f, 1.0f);
        const float bumpV = 4.0f * lv * (1.0f - lv);
        const float tbX = (1.0f - lv) * topBendX + lv * bottomBendX;
        const float tbY = (1.0f - lv) * topBendY + lv * bottomBendY;
        const float lu = luT[x];
        const float bU = bumpT[x];
        nx += bU * tbX + bumpV * ((1.0f - lu) * leftBendX + lu * rightBendX);
        ny += bU * tbY + bumpV * ((1.0f - lu) * leftBendY + lu * rightBendY);
    }
    const float px = clampf_(nx, 0.0f, 1.0f) * maxSrcX;
    const float py = clampf_(ny, 0.0f, 1.0f) * maxSrcY;
    __global uchar* d = dst + (size_t)y * dstStride + (size_t)x * 4;
    if (useBilinear) {
        const float cx = clampf_(px, 0.0f, (float)(sw - 1));
        const float cy = clampf_(py, 0.0f, (float)(sh - 1));
        const int x0 = (int)cx;
        const int y0 = (int)cy;
        const int x1 = min(x0 + 1, sw - 1);
        const int y1 = min(y0 + 1, sh - 1);
        const float fx = cx - (float)x0;
        const float fy = cy - (float)y0;
        __global const uchar* row0 = srcData + (size_t)y0 * srcStride;
        __global const uchar* row1 = srcData + (size_t)y1 * srcStride;
        __global const uchar* p00 = row0 + x0 * 4;
        __global const uchar* p10 = row0 + x1 * 4;
        __global const uchar* p01 = row1 + x0 * 4;
        __global const uchar* p11 = row1 + x1 * 4;
        const float w00 = (1.0f - fx) * (1.0f - fy);
        const float w10 = fx * (1.0f - fy);
        const float w01 = (1.0f - fx) * fy;
        const float w11 = fx * fy;
        d[0] = clampu8_(p00[0] * w00 + p10[0] * w10 + p01[0] * w01 + p11[0] * w11);
        d[1] = clampu8_(p00[1] * w00 + p10[1] * w10 + p01[1] * w01 + p11[1] * w11);
        d[2] = clampu8_(p00[2] * w00 + p10[2] * w10 + p01[2] * w01 + p11[2] * w11);
        d[3] = 255;
        return;
    }
    const float cx = clampf_(px, 0.0f, (float)(sw - 1));
    const float cy = clampf_(py, 0.0f, (float)(sh - 1));
    const int ix = (int)cx;
    const int iy = (int)cy;
    const float fx = cx - (float)ix;
    const float fy = cy - (float)iy;
    float wx[4], wy[4];
    crW(fx, wx);
    crW(fy, wy);
    const int xs0 = clamp(ix - 1, 0, sw - 1), xs1 = clamp(ix, 0, sw - 1);
    const int xs2 = clamp(ix + 1, 0, sw - 1), xs3 = clamp(ix + 2, 0, sw - 1);
    float accR = 0.0f, accG = 0.0f, accB = 0.0f;
    for (int dy = 0; dy < 4; ++dy) {
        const int yy = clamp(iy - 1 + dy, 0, sh - 1);
        __global const uchar* row = srcData + (size_t)yy * srcStride;
        __global const uchar* q0 = row + xs0 * 4;
        __global const uchar* q1 = row + xs1 * 4;
        __global const uchar* q2 = row + xs2 * 4;
        __global const uchar* q3 = row + xs3 * 4;
        const float wyj = wy[dy];
        accR += (q0[0] * wx[0] + q1[0] * wx[1] + q2[0] * wx[2] + q3[0] * wx[3]) * wyj;
        accG += (q0[1] * wx[0] + q1[1] * wx[1] + q2[1] * wx[2] + q3[1] * wx[3]) * wyj;
        accB += (q0[2] * wx[0] + q1[2] * wx[1] + q2[2] * wx[2] + q3[2] * wx[3]) * wyj;
    }
    d[0] = clampu8_(accR); d[1] = clampu8_(accG); d[2] = clampu8_(accB); d[3] = 255;
}

/* ---- segmentMrc3Layer step 2 (ccitt_mrc_engine.cpp): normalized luma + Sauvola mask ---- */
__kernel void mrcNorm(__global const uchar* src, int srcStride, int W, int H, __global const float* bgL, int qw, int qh,
                      float scaleX, float scaleY, __global uchar* norm) {
    const int x = get_global_id(0);
    const int y = get_global_id(1);
    if (x >= W || y >= H) return;
    __global const uchar* sp = src + (size_t)y * srcStride + (size_t)x * 4;
    float by = (y + 0.5f) * scaleY - 0.5f;
    float luma = luma_(sp[0], sp[1], sp[2]);
    float bx = (x + 0.5f) * scaleX - 0.5f;
    float bg = maxf_(28.0f, sampleB(bgL, qw, qh, bx, by));
    norm[(size_t)y * W + x] = clampu8_(luma * (250.0f / bg));
}

__kernel void mrcColSum(__global const uchar* norm, int W, int H, int r, __global uint* cs, __global uint* cq) {
    const int x = get_global_id(0);
    const int y = get_global_id(1);
    if (x >= W || y >= H) return;
    const int y0 = max(0, y - r), y1 = min(H - 1, y + r);
    uint s = 0, q = 0;
    for (int yy = y0; yy <= y1; ++yy) {
        uint v = norm[(size_t)yy * W + x];
        s += v;
        q += v * v;
    }
    cs[(size_t)y * W + x] = s;
    cq[(size_t)y * W + x] = q;
}

__kernel void mrcMask(__global const uchar* norm, __global const uint* cs, __global const uint* cq, int W, int H, int r,
                      __global const float* pmask, int qw, int qh, float scaleX, float scaleY, __global uchar* mask) {
    const int x = get_global_id(0);
    const int y = get_global_id(1);
    if (x >= W || y >= H) return;
    const int xLeft = max(0, x - r), xRight = min(W - 1, x + r);
    ulong winSum = 0, winSq = 0;
    for (int xx = xLeft; xx <= xRight; ++xx) {
        winSum += cs[(size_t)y * W + xx];
        winSq += cq[(size_t)y * W + xx];
    }
    const int yTop = max(0, y - r), yBot = min(H - 1, y + r);
    const int winH = yBot - yTop + 1;
    double area = (double)((xRight - xLeft + 1) * winH);
    double mean = (double)winSum / area;
    double v = (double)winSq / area - mean * mean;
    double var = (0.0 < v) ? v : 0.0;
    double sd = sqrt(var);
    double t = mean * (1.0 + 0.24 * (sd / 128.0 - 1.0));
    double thresh = (218.0 < t) ? 218.0 : t;
    float val = (float)norm[(size_t)y * W + x];
    float by = (y + 0.5f) * scaleY - 0.5f;
    float bx = (x + 0.5f) * scaleX - 0.5f;
    float pm = sampleB(pmask, qw, qh, bx, by);
    int isSolidDark = (val < 60.0f && sd < 14.0);
    mask[(size_t)y * W + x] = (pm < 0.45f && (isSolidDark || val < thresh)) ? 1 : 0;
}




/* ---- OpenCV GaussianBlur (8U fixed point, BORDER_REPLICATE) + warpPerspective (fixed-point remap,
 *      BORDER_REPLICATE) + Core.rotate, replicated bit-exactly for PerspectiveWarpEngine's quad path ---- */
__kernel void qGaussH(__global const uchar* src, int srcStride, int W, int H, __constant int* k, int ksz,
                      __global ushort* tmp) {
    const int x = get_global_id(0);
    const int y = get_global_id(1);
    if (x >= W || y >= H) return;
    const int r = ksz / 2;
    __global const uchar* row = src + (size_t)y * srcStride;
    for (int c = 0; c < 4; ++c) {
        uint s = 0;
        for (int i = 0; i < ksz; ++i) {
            int xx = clamp(x + i - r, 0, W - 1);
            s += (uint)k[i] * row[xx * 4 + c];
        }
        tmp[((size_t)y * W + x) * 4 + c] = (ushort)s;   /* ufixedpoint16: kernel units 1/256 */
    }
}

__kernel void qGaussV(__global const ushort* tmp, int W, int H, __constant int* k, int ksz, __global uchar* dst) {
    const int x = get_global_id(0);
    const int y = get_global_id(1);
    if (x >= W || y >= H) return;
    const int r = ksz / 2;
    for (int c = 0; c < 4; ++c) {
        uint s = 0;
        for (int j = 0; j < ksz; ++j) {
            int yy = clamp(y + j - r, 0, H - 1);
            s += (uint)k[j] * tmp[((size_t)yy * W + x) * 4 + c];
        }
        uint v = (s + 32768u) >> 16;                      /* ufixedpoint32 -> uint8, round half up */
        dst[((size_t)y * W + x) * 4 + c] = (uchar)min(v, 255u);
    }
}

__kernel void qWarp(__global const uchar* src, int srcStride, int sw, int sh, __global uchar* dst, int outW, int outH,
                    int bw0, int rot, __constant double* M, int cubic, __constant short* tab) {
    const int c = get_global_id(0);
    const int r = get_global_id(1);
    if (c >= outW || r >= outH) return;
    /* WarpPerspectiveInvoker: blocks of bw0 columns; X0/Y0/W0 from the block origin, then + M*x1. */
    const int xs = (c / bw0) * bw0;
    const int x1 = c - xs;
    const double X0 = M[0] * (double)xs + M[1] * (double)r + M[2];
    const double Y0 = M[3] * (double)xs + M[4] * (double)r + M[5];
    const double W0 = M[6] * (double)xs + M[7] * (double)r + M[8];
    double Wd = W0 + M[6] * (double)x1;
    Wd = (Wd != 0.0) ? 32.0 / Wd : 0.0;
    double fX = (X0 + M[0] * (double)x1) * Wd;
    double fY = (Y0 + M[3] * (double)x1) * Wd;
    fX = fmax(-2147483648.0, fmin(2147483647.0, fX));
    fY = fmax(-2147483648.0, fmin(2147483647.0, fY));
    const int X = (int)rint(fX);
    const int Y = (int)rint(fY);
    const int sx = clamp(X >> 5, -32768, 32767);
    const int sy = clamp(Y >> 5, -32768, 32767);
    const int alpha = (Y & 31) * 32 + (X & 31);
    int dr, dc, dW;
    if (rot == 90) { dr = c; dc = outH - 1 - r; dW = outH; }
    else if (rot == 180) { dr = outH - 1 - r; dc = outW - 1 - c; dW = outW; }
    else if (rot == 270) { dr = outW - 1 - c; dc = r; dW = outH; }
    else { dr = r; dc = c; dW = outW; }
    __global uchar* out = dst + ((size_t)dr * dW + dc) * 4;
    if (!cubic) {
        __constant short* w = tab + alpha * 4;
        const int x0 = clamp(sx, 0, sw - 1), xa = clamp(sx + 1, 0, sw - 1);
        const int y0 = clamp(sy, 0, sh - 1), ya = clamp(sy + 1, 0, sh - 1);
        __global const uchar* r0 = src + (size_t)y0 * srcStride;
        __global const uchar* r1 = src + (size_t)ya * srcStride;
        for (int k = 0; k < 4; ++k) {
            int sum = r0[x0 * 4 + k] * w[0] + r0[xa * 4 + k] * w[1] + r1[x0 * 4 + k] * w[2] + r1[xa * 4 + k] * w[3];
            out[k] = (uchar)clamp((sum + 16384) >> 15, 0, 255);
        }
    } else {
        __constant short* w = tab + alpha * 16;
        int xi[4], yi[4];
        for (int i = 0; i < 4; ++i) {
            xi[i] = clamp(sx - 1 + i, 0, sw - 1);
            yi[i] = clamp(sy - 1 + i, 0, sh - 1);
        }
        for (int k = 0; k < 4; ++k) {
            int sum = 0;
            for (int i = 0; i < 4; ++i) {
                __global const uchar* row = src + (size_t)yi[i] * srcStride;
                sum += row[xi[0] * 4 + k] * w[i * 4 + 0] + row[xi[1] * 4 + k] * w[i * 4 + 1] +
                       row[xi[2] * 4 + k] * w[i * 4 + 2] + row[xi[3] * 4 + k] * w[i * 4 + 3];
            }
            out[k] = (uchar)clamp((sum + 16384) >> 15, 0, 255);
        }
    }
}

/* ---- segmentMrc3Layer step 1 (buildMrcPhotoMask), same arithmetic and operation order ---- */
inline float smoothstepMrc_(float e0, float e1, float x) {
    float t = clampf_((x - e0) / maxf_(1e-5f, e1 - e0), 0.0f, 1.0f);
    return t * t * (3.0f - 2.0f * t);
}

__kernel void mrcPhotoSample(__global const uchar* src, int srcStride, int W, int H, int qw, int qh, float sx, float sy,
                             __constant float* lut, __global float* qLuma, __global float* qChroma, __global float* qMid,
                             __global const float* labLut, int useLut) {
    const int x = get_global_id(0);
    const int y = get_global_id(1);
    if (x >= qw || y >= qh) return;
    int py = clamp((int)((y + 0.5f) * sy), 0, H - 1);
    int px = clamp((int)((x + 0.5f) * sx), 0, W - 1);
    __global const uchar* p = src + (size_t)py * srcStride + (size_t)px * 4;
    size_t idx = (size_t)y * qw + x;
    qLuma[idx] = luma_(p[0], p[1], p[2]);
    float L, A, B;
    labOf(p[0], p[1], p[2], lut, labLut, useLut, &L, &A, &B);
    float c = hypotf_(A, B);
    qChroma[idx] = smoothstepMrc_(16.0f, 34.0f, c);
    qMid[idx] = (L > 18.0f && L < 76.0f) ? 1.0f : 0.0f;
}

/* Separable sliding max (isMax) / min over [i-r, i+r] clipped, r = max(1, radius): rows (dir 0) or columns. */
__kernel void morph1D(__global const float* src, __global float* dst, int w, int h, int radius, int isMax, int dir) {
    const int x = get_global_id(0);
    const int y = get_global_id(1);
    if (x >= w || y >= h) return;
    const int r = max(1, radius);
    const int len = dir ? h : w;
    const int i = dir ? y : x;
    const int a = max(0, i - r), b = min(len - 1, i + r);
    float m = dir ? src[(size_t)a * w + x] : src[(size_t)y * w + a];
    for (int k = a + 1; k <= b; ++k) {
        float v = dir ? src[(size_t)k * w + x] : src[(size_t)y * w + k];
        m = isMax ? ((v > m) ? v : m) : ((v < m) ? v : m);
    }
    dst[(size_t)y * w + x] = m;
}

/* boxBlur2D's running double sum, one work item per row (dir 0) or column: same add/subtract order. */
__kernel void boxRun(__global const float* src, __global float* dst, int w, int h, int radius, int dir) {
    const int line = get_global_id(0);
    const int lines = dir ? w : h;
    if (line >= lines) return;
    const int len = dir ? h : w;
    const size_t step = dir ? (size_t)w : 1;
    __global const float* s = src + (dir ? (size_t)line : (size_t)line * w);
    __global float* d = dst + (dir ? (size_t)line : (size_t)line * w);
    double acc = 0.0;
    int count = 0;
    for (int i = 0; i <= min(radius, len - 1); ++i) {
        acc += s[i * step];
        ++count;
    }
    for (int i = 0; i < len; ++i) {
        d[i * step] = (float)(acc / count);
        int add = i + radius + 1;
        if (add < len) {
            acc += s[add * step];
            ++count;
        }
        int rem = i - radius;
        if (rem >= 0) {
            acc -= s[rem * step];
            --count;
        }
    }
}

__kernel void mrcPhotoCombine(__global const float* cDens, __global const float* mDens, __global float* rawPm, int n,
                              __global int* photoCount) {
    const int i = get_global_id(0);
    if (i >= n) return;
    float cScore = smoothstepMrc_(0.38f, 0.72f, cDens[i]);
    float mScore = smoothstepMrc_(0.62f, 0.86f, mDens[i]) * smoothstepMrc_(0.10f, 0.28f, cDens[i] + 0.12f * mDens[i]);
    float m2 = mScore * 0.85f;
    float v = (cScore < m2) ? m2 : cScore;
    rawPm[i] = v;
    if (v > 0.5f) atomic_inc(photoCount);
}

/* ---- segmentMrc3Layer commit pass (ccitt_mrc_engine.cpp), mask resident on the GPU ---- */
inline uchar maskAt(__global const uchar* m, int W, int H, int x, int y) {
    return (y < 0 || y >= H) ? 0 : m[(size_t)y * W + x];   /* rows outside = the CPU's zeros row */
}

/* 1px isolated-pixel despeckle, exactly like the CPU (only for 0 < x < W-1). */
inline int inkAt(__global const uchar* m, int W, int H, int x, int y) {
    int isInk = m[(size_t)y * W + x];
    if (isInk && x > 0 && x < W - 1) {
        int nb = maskAt(m, W, H, x - 1, y - 1) + maskAt(m, W, H, x, y - 1) + maskAt(m, W, H, x + 1, y - 1) +
                 maskAt(m, W, H, x - 1, y) + maskAt(m, W, H, x + 1, y) +
                 maskAt(m, W, H, x - 1, y + 1) + maskAt(m, W, H, x, y + 1) + maskAt(m, W, H, x + 1, y + 1);
        if (nb == 0) isInk = 0;
    }
    return isInk;
}

inline int nearInkAt(__global const uchar* m, int W, int H, int x, int y, int isInk) {
    if (isInk) return 1;
    int x0 = max(0, x - 2), x1 = min(W - 1, x + 2);
    for (int xx = x0; xx <= x1; ++xx) {
        if (maskAt(m, W, H, xx, y - 1) || maskAt(m, W, H, xx, y) || maskAt(m, W, H, xx, y + 1)) return 1;
    }
    return 0;
}

/* One work-item per packed byte: 1-bit mask + per-row ink count, neutral count, R/G/B sums. */
__kernel void mrcPack(__global const uchar* m, __global const uchar* src, int srcStride, int W, int H,
                      __constant float* lut, __global uchar* packed, __global int* rowStats,
                      __global const float* labLut, int useLut) {
    const int bx = get_global_id(0);
    const int y = get_global_id(1);
    const int rowBytes = (W + 7) / 8;
    if (bx >= rowBytes || y >= H) return;
    uchar byte = 0;
    int ink = 0, neutral = 0, sr = 0, sg = 0, sb = 0;
    for (int k = 0; k < 8; ++k) {
        const int x = bx * 8 + k;
        if (x >= W) break;
        if (inkAt(m, W, H, x, y)) {
            __global const uchar* sp = src + (size_t)y * srcStride + (size_t)x * 4;
            byte |= (uchar)(0x80u >> k);
            ++ink;
            sr += sp[0]; sg += sp[1]; sb += sp[2];
            float L, A, B;
            labOf(sp[0], sp[1], sp[2], lut, labLut, useLut, &L, &A, &B);
            if (hypotf_(A, B) < 12.0f && L < 68.0f) ++neutral;
        }
    }
    packed[(size_t)y * rowBytes + bx] = byte;
    if (ink) {
        __global int* rs = rowStats + (size_t)y * 5;
        atomic_add(rs + 0, ink);
        atomic_add(rs + 1, neutral);
        atomic_add(rs + 2, sr);
        atomic_add(rs + 3, sg);
        atomic_add(rs + 4, sb);
    }
}

inline int cellOf(int p, float ratio, int n) { return clamp((int)((p + 0.5f) * ratio), 0, n - 1); }

/*
 * One work-item per background (mode 0: pixels NOT near ink) or foreground (mode 1: ink pixels)
 * cell: sums R, G, B and the pixel count of the cell's pixels (same row/column -> cell mapping as
 * the CPU's bgRowOf / bgx). Integer sums, so the order does not matter.
 */
__kernel void mrcCells(__global const uchar* m, __global const uchar* src, int srcStride, int W, int H,
                       int cw, int ch, int mode, __global ushort4* out) {
    const int cx = get_global_id(0);
    const int cy = get_global_id(1);
    if (cx >= cw || cy >= ch) return;
    const float ry = (float)ch / H;
    const float rx = (float)cw / W;
    int y = max(0, (int)((float)cy * ((float)H / ch)) - 3);
    while (y < H && cellOf(y, ry, ch) < cy) ++y;
    int xStart = max(0, (int)((float)cx * ((float)W / cw)) - 3);
    while (xStart < W && cellOf(xStart, rx, cw) < cx) ++xStart;
    uint sr = 0, sg = 0, sb = 0, n = 0;
    for (; y < H && cellOf(y, ry, ch) == cy; ++y) {
        for (int x = xStart; x < W && cellOf(x, rx, cw) == cx; ++x) {
            int isInk = inkAt(m, W, H, x, y);
            int take = mode ? isInk : !nearInkAt(m, W, H, x, y, isInk);
            if (take) {
                __global const uchar* sp = src + (size_t)y * srcStride + (size_t)x * 4;
                sr += sp[0]; sg += sp[1]; sb += sp[2]; ++n;
            }
        }
    }
    out[(size_t)cy * cw + cx] = (ushort4)((ushort)sr, (ushort)sg, (ushort)sb, (ushort)n);
}

/* ---- computeWaterFillingIlluminationRgb stage 2 (waterFillUpdateRow), same arithmetic ---- */
inline float wfWeight(float nb, float wp) {
    float d = fabs(nb - wp);
    return 1.0f / (1.0f + (d * d) / 450.0f);
}

__kernel void waterFill(__global const float* water, __global float* nextW, __global const float* localEnv,
                        __global const float* hSurf, int w, int h) {
    const int x = get_global_id(0);
    const int y = get_global_id(1);
    if (x >= w || y >= h) return;
    const float eta = 0.22f;
    const float localPour = 0.14f;
    int ym = max(0, y - 1);
    int yp = min(h - 1, y + 1);
    int xm = max(0, x - 1);
    int xp = min(w - 1, x + 1);
    size_t idx = (size_t)y * w + x;
    float wp = water[idx];
    float e = localEnv[idx] - wp;
    float pouring = localPour * ((0.0f < e) ? e : 0.0f);
    float wL = water[y * w + xm];
    float wR = water[y * w + xp];
    float wU = water[ym * w + x];
    float wD = water[yp * w + x];
    float gL = wfWeight(wL, wp), gR = wfWeight(wR, wp), gU = wfWeight(wU, wp), gD = wfWeight(wD, wp);
    float flow = eta * (gL * (wL - wp) + gR * (wR - wp) + gU * (wU - wp) + gD * (wD - wp));
    float cand = wp + pouring + flow;
    nextW[idx] = clampf_(cand, hSurf[idx], localEnv[idx]);
}
)CL";

struct Gpu {
    bool ok = false;
    cl_program prog = nullptr;
    cl_device_id dev = nullptr;
    cl_context ctx = nullptr;
    cl_command_queue queue = nullptr;
    cl_kernel kernel = nullptr;
    cl_kernel kBlurH = nullptr, kBlurV = nullptr, kWarp = nullptr;
    cl_kernel kNorm = nullptr, kColSum = nullptr, kMask = nullptr;
    cl_mem lut = nullptr, invc = nullptr, log2c = nullptr, exp2j = nullptr;
    cl_mem labLut = nullptr;   // 2^24 x (L, a, b) floats, built once (see labTable)
    cl_mem dummy = nullptr;
    bool labTried = false;
    std::mutex mutex;
};

Gpu& gpu() {
    static Gpu g;
    return g;
}

bool initGpu(Gpu& g) {
    const char* env = std::getenv("YAPS_GPU");
    if (env && env[0] == '0') return false;
    HMODULE h = LoadLibraryA("OpenCL.dll");
    if (!h) return false;
#define YAPS_CL_LOAD(name) p##name = reinterpret_cast<PFN_##name>(reinterpret_cast<void*>(GetProcAddress(h, #name))); if (!p##name) return false;
    YAPS_CL_LOAD(clGetPlatformIDs) YAPS_CL_LOAD(clGetDeviceIDs) YAPS_CL_LOAD(clGetDeviceInfo)
    YAPS_CL_LOAD(clCreateContext) YAPS_CL_LOAD(clCreateCommandQueue) YAPS_CL_LOAD(clCreateProgramWithSource)
    YAPS_CL_LOAD(clBuildProgram) YAPS_CL_LOAD(clGetProgramBuildInfo) YAPS_CL_LOAD(clCreateKernel)
    YAPS_CL_LOAD(clCreateBuffer) YAPS_CL_LOAD(clReleaseMemObject) YAPS_CL_LOAD(clSetKernelArg)
    YAPS_CL_LOAD(clEnqueueNDRangeKernel) YAPS_CL_LOAD(clEnqueueReadBuffer) YAPS_CL_LOAD(clFinish)
    YAPS_CL_LOAD(clFlush) YAPS_CL_LOAD(clReleaseEvent) YAPS_CL_LOAD(clSetEventCallback) YAPS_CL_LOAD(clEnqueueWriteBuffer)
    YAPS_CL_LOAD(clEnqueueMapBuffer) YAPS_CL_LOAD(clEnqueueUnmapMemObject)
#undef YAPS_CL_LOAD
    cl_platform_id plats[8];
    cl_uint np = 0;
    if (pclGetPlatformIDs(8, plats, &np) != 0 || np == 0) return false;
    cl_device_id dev = nullptr;
    for (cl_uint i = 0; i < np && !dev; ++i) {
        cl_device_id d = nullptr;
        if (pclGetDeviceIDs(plats[i], CL_DEVICE_TYPE_GPU, 1, &d, nullptr) != 0 || !d) continue;
        char ext[8192] = {};
        pclGetDeviceInfo(d, CL_DEVICE_EXTENSIONS, sizeof ext, ext, nullptr);
        if (std::string(ext).find("cl_khr_fp64") != std::string::npos) dev = d; // exact powf/cbrtf need doubles
    }
    if (!dev) return false;
    cl_int err = 0;
    g.ctx = pclCreateContext(nullptr, 1, &dev, nullptr, nullptr, &err);
    if (err || !g.ctx) return false;
    g.queue = pclCreateCommandQueue(g.ctx, dev, 0, &err);
    if (err || !g.queue) return false;
    cl_program prog = pclCreateProgramWithSource(g.ctx, 1, &kKernel, nullptr, &err);
    if (err || !prog) return false;
    err = pclBuildProgram(prog, 1, &dev, "-cl-fp32-correctly-rounded-divide-sqrt", nullptr, nullptr);
    if (err) {
        char log[16384] = {};
        pclGetProgramBuildInfo(prog, dev, CL_PROGRAM_BUILD_LOG, sizeof log, log, nullptr);
        std::fprintf(stderr, "yaps GPU: kernel build failed (%d), using CPU\n%s\n", err, log);
        return false;
    }
    g.prog = prog;
    g.dev = dev;
    g.kernel = pclCreateKernel(prog, "tone", &err);
    if (err || !g.kernel) return false;
    g.kBlurH = pclCreateKernel(prog, "blurH", &err);
    g.kBlurV = pclCreateKernel(prog, "blurV", &err);
    g.kWarp = pclCreateKernel(prog, "meshWarp", &err);
    if (!g.kBlurH || !g.kBlurV || !g.kWarp) return false;
    g.kNorm = pclCreateKernel(prog, "mrcNorm", &err);
    g.kColSum = pclCreateKernel(prog, "mrcColSum", &err);
    g.kMask = pclCreateKernel(prog, "mrcMask", &err);
    if (!g.kNorm || !g.kColSum || !g.kMask) return false;
    const auto& lut = yaps::srgbToLinearLut();
    g.lut = pclCreateBuffer(g.ctx, CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR, 256 * sizeof(float), const_cast<float*>(lut.data()), &err);
    g.invc = pclCreateBuffer(g.ctx, CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR, 64 * sizeof(double), const_cast<double*>(yaps_pow_table(0)), &err);
    g.log2c = pclCreateBuffer(g.ctx, CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR, 64 * sizeof(double), const_cast<double*>(yaps_pow_table(1)), &err);
    g.exp2j = pclCreateBuffer(g.ctx, CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR, 64 * sizeof(double), const_cast<double*>(yaps_pow_table(2)), &err);
    if (!g.lut || !g.invc || !g.log2c || !g.exp2j) return false;
    char name[256] = {};
    pclGetDeviceInfo(dev, CL_DEVICE_NAME, sizeof name, name, nullptr);
    std::fprintf(stderr, "yaps GPU: tone pass + mesh warp on %s\n", name);
    return true;
}

/** Lazily initialises the GPU under g.mutex (caller holds it). */
bool ensureGpu(Gpu& g) {
    static bool tried = false;
    if (!tried) {
        tried = true;
        g.ok = initGpu(g);
    }
    return g.ok;
}

/**
 * Each worker thread gets its own command queue and kernel objects (clSetKernelArg is the only
 * OpenCL call that is not thread-safe on a shared kernel), so pages overlap transfers and kernels
 * on the GPU instead of queueing behind one lock.
 */
struct ThreadCl {
    cl_command_queue queue = nullptr;
    cl_kernel kernel = nullptr, kBlurH = nullptr, kBlurV = nullptr, kWarp = nullptr;
    cl_kernel kNorm = nullptr, kColSum = nullptr, kMask = nullptr, kWater = nullptr;
    cl_kernel kQGaussH = nullptr, kQGaussV = nullptr, kQWarp = nullptr;
    cl_kernel kPack = nullptr, kCells = nullptr;
    cl_kernel kPhotoSample = nullptr, kMorph = nullptr, kBox = nullptr, kPhotoCombine = nullptr;
    std::vector<cl_mem> bufs;   // per-thread reusable device buffers, indexed by Slot
    std::vector<size_t> caps;
    bool ok = false;
};

ThreadCl* threadCl(Gpu& g) {
    {
        std::lock_guard<std::mutex> lock(g.mutex);
        if (!ensureGpu(g)) return nullptr;
    }
    thread_local ThreadCl t;
    thread_local bool made = false;
    if (!made) {
        made = true;
        cl_int err = 0;
        t.queue = pclCreateCommandQueue(g.ctx, g.dev, 0, &err);
        t.kernel = pclCreateKernel(g.prog, "tone", &err);
        t.kBlurH = pclCreateKernel(g.prog, "blurH", &err);
        t.kBlurV = pclCreateKernel(g.prog, "blurV", &err);
        t.kWarp = pclCreateKernel(g.prog, "meshWarp", &err);
        t.kNorm = pclCreateKernel(g.prog, "mrcNorm", &err);
        t.kColSum = pclCreateKernel(g.prog, "mrcColSum", &err);
        t.kMask = pclCreateKernel(g.prog, "mrcMask", &err);
        t.kWater = pclCreateKernel(g.prog, "waterFill", &err);
        t.kPack = pclCreateKernel(g.prog, "mrcPack", &err);
        t.kCells = pclCreateKernel(g.prog, "mrcCells", &err);
        t.kPhotoSample = pclCreateKernel(g.prog, "mrcPhotoSample", &err);
        t.kMorph = pclCreateKernel(g.prog, "morph1D", &err);
        t.kBox = pclCreateKernel(g.prog, "boxRun", &err);
        t.kPhotoCombine = pclCreateKernel(g.prog, "mrcPhotoCombine", &err);
        t.kQGaussH = pclCreateKernel(g.prog, "qGaussH", &err);
        t.kQGaussV = pclCreateKernel(g.prog, "qGaussV", &err);
        t.kQWarp = pclCreateKernel(g.prog, "qWarp", &err);
        t.ok = t.queue && t.kernel && t.kBlurH && t.kBlurV && t.kWarp && t.kNorm && t.kColSum && t.kMask && t.kWater &&
               t.kPack && t.kCells && t.kPhotoSample && t.kMorph && t.kBox && t.kPhotoCombine &&
               t.kQGaussH && t.kQGaussV && t.kQWarp;
    }
    return t.ok ? &t : nullptr;
}

/**
 * Transfer modes. Measured on a 143-page book scan (6 pages in flight, discrete GPU): with per-thread buffer slots
 * (slotBuffer), non-blocking uploads + one blocking final read are fastest (9.3 s, 43 s CPU).
 * Event waits (a completion callback + Win32 event, YAPS_GPU_EVENT_WAIT=1) keep threads out of
 * NVIDIA's context lock while waiting, which helped before buffers were reused, but the driver's
 * callback thread then spins (~60 ms CPU per page). YAPS_GPU_BLOCKING_UPLOAD=1 forces blocking writes.
 */
bool envFlag(const char* name) {
    const char* e = std::getenv(name);
    return e && e[0] == '1';
}

bool envFlagOff(const char* name) {
    const char* e = std::getenv(name);
    return e && e[0] == '0';
}

bool blockingTransfers() {
    static const bool b = envFlag("YAPS_GPU_BLOCKING_UPLOAD");
    return b;
}

bool eventWaits() {
    static const bool b = envFlag("YAPS_GPU_EVENT_WAIT");
    return b;
}

void __stdcall onTransferComplete(cl_event, cl_int, void* user) { SetEvent(static_cast<HANDLE>(user)); }

/** Reads [bytes] of [buf] into [dst] after everything queued before it; returns 0 on success. */
cl_int readAndWait(cl_command_queue q, cl_mem buf, size_t bytes, void* dst) {
    if (!eventWaits()) return pclEnqueueReadBuffer(q, buf, CL_TRUE, 0, bytes, dst, 0, nullptr, nullptr);
    thread_local HANDLE done = CreateEventA(nullptr, FALSE, FALSE, nullptr);
    if (!done) return pclEnqueueReadBuffer(q, buf, CL_TRUE, 0, bytes, dst, 0, nullptr, nullptr);
    cl_event ev = nullptr;
    cl_int rc = pclEnqueueReadBuffer(q, buf, CL_FALSE, 0, bytes, dst, 0, nullptr, &ev);
    if (rc != 0 || !ev) return rc != 0 ? rc : -1;
    ResetEvent(done);
    if (pclSetEventCallback(ev, CL_COMPLETE, &onTransferComplete, done) == 0) {
        pclFlush(q);
        WaitForSingleObject(done, INFINITE);
    }
    pclReleaseEvent(ev);
    return pclFinish(q);  // already drained: returns at once, and reports any failed command
}

/**
 * Per-thread device buffers, reused across pages. clReleaseMemObject synchronises inside NVIDIA's
 * driver (12-15 ms per page under the context lock), so buffers are kept and only regrown (with
 * 1/8 headroom for page-size jitter). Hooks share the slots: they run one after another per thread.
 */
enum Slot : int {
    S_SRC, S_DST, S_T0, S_T1, S_T2, S_T3, S_T4, S_T5, S_T6,
    S_P0, S_P1, S_P2, S_P3, S_P4, S_P5, S_P6, S_P7, S_P8, S_P9, S_P10, S_P11,
    S_K0, S_K1, S_K2, S_K3, S_K4, S_K5, S_COUNT
};

cl_mem slotBuffer(Gpu& g, ThreadCl* t, int slot, size_t bytes) {
    if (t->bufs.size() < S_COUNT) {
        t->bufs.resize(S_COUNT, nullptr);
        t->caps.resize(S_COUNT, 0);
    }
    bytes = std::max<size_t>(bytes, 64);
    if (t->bufs[slot] && t->caps[slot] >= bytes) return t->bufs[slot];
    if (t->bufs[slot]) {
        pclFinish(t->queue);  // the old buffer may still be in use by queued commands
        pclReleaseMemObject(t->bufs[slot]);
        t->bufs[slot] = nullptr;
        t->caps[slot] = 0;
    }
    const size_t cap = bytes + bytes / 8;
    cl_int err = 0;
    cl_mem m = pclCreateBuffer(g.ctx, 0, cap, nullptr, &err);
    if (err != 0 || !m) return nullptr;
    t->bufs[slot] = m;
    t->caps[slot] = cap;
    return m;
}

/** slotBuffer + a non-blocking upload of [bytes] from [host] (host must stay valid until the hook's final wait). */
cl_mem slotUpload(Gpu& g, ThreadCl* t, int slot, const void* host, size_t bytes) {
    cl_mem m = slotBuffer(g, t, slot, bytes);
    if (!m) return nullptr;
    const cl_uint blocking = blockingTransfers() ? CL_TRUE : CL_FALSE;
    if (pclEnqueueWriteBuffer(t->queue, m, blocking, 0, bytes, host, 0, nullptr, nullptr) != 0) return nullptr;
    return m;
}

/**
 * The 192 MB RGB -> Lab table, built once on the GPU with rgbToLab_ itself (so lookups equal the
 * computed values bit for bit). Removes three exact cbrtf replicas (six FP64 divisions, ~1/64
 * speed on GeForce) per pixel from the tone pass and the MRC kernels. YAPS_GPU_LABLUT=0 disables.
 */
cl_mem labTable(Gpu& g, ThreadCl* t, int* useLut) {
    std::lock_guard<std::mutex> lock(g.mutex);
    if (!g.dummy) {
        cl_int err = 0;
        float zero = 0.0f;
        g.dummy = pclCreateBuffer(g.ctx, CL_MEM_READ_ONLY | CL_MEM_COPY_HOST_PTR, sizeof zero, &zero, &err);
    }
    if (!g.labTried) {
        g.labTried = true;
        if (!envFlagOff("YAPS_GPU_LABLUT")) {
            cl_int err = 0;
            cl_mem m = pclCreateBuffer(g.ctx, 0, (static_cast<size_t>(1) << 24) * 3 * sizeof(float), nullptr, &err);
            cl_kernel k = m ? pclCreateKernel(g.prog, "buildLabLut", &err) : nullptr;
            bool ok = m && k;
            if (ok) {
                pclSetKernelArg(k, 0, sizeof(cl_mem), &g.lut);
                pclSetKernelArg(k, 1, sizeof(cl_mem), &m);
                const size_t gsz = static_cast<size_t>(1) << 24, lsz = 256;
                ok = pclEnqueueNDRangeKernel(t->queue, k, 1, nullptr, &gsz, &lsz, 0, nullptr, nullptr) == 0 &&
                     pclFinish(t->queue) == 0;
            }
            if (ok) {
                g.labLut = m;
            } else if (m) {
                pclReleaseMemObject(m);
            }
        }
    }
    *useLut = g.labLut ? 1 : 0;
    return g.labLut ? g.labLut : g.dummy;
}

bool gpuTone(const yaps::DesktopToneParams& p) {
    if (p.ordinal != 1 && p.ordinal != 2 && p.ordinal != 3 && p.ordinal != 6) return false;
    if (p.ordinal == 2 && !p.photoMask) return false;
    if (p.runWaterFilling && (!p.wfR || !p.wfG || !p.wfB)) return false;
    Gpu& g = gpu();
    ThreadCl* t = threadCl(g);
    if (!t) return false;

    const size_t srcBytes = static_cast<size_t>(p.srcStride) * p.H;
    const size_t dstBytes = static_cast<size_t>(p.dstStride) * p.H;
    const size_t planeBytes = static_cast<size_t>(p.dw) * p.dh * sizeof(float);
    float dummy = 0.0f;
    auto mk = [&](int slot, const float* data) {
        return data ? slotUpload(g, t, slot, data, planeBytes) : slotUpload(g, t, slot, &dummy, sizeof(float));
    };
    const bool adjust = std::fabs(p.contrast) > 1e-4f || std::fabs(p.brightness) > 1e-4f;
    float params[14] = {
        p.dScaleX, p.dScaleY, p.wpR, p.wpG, p.wpB, p.blackAnchor, p.autoScaleR, p.autoScaleG, p.autoScaleB,
        p.grayScale, p.intensity, adjust ? 1.0f : 0.0f,
        adjust ? std::pow(2.0f, p.contrast * 0.9f) : 1.0f, adjust ? p.brightness * 64.0f : 0.0f,
    };
    cl_mem bSrc = slotUpload(g, t, S_SRC, p.src, srcBytes);
    cl_mem bDst = slotBuffer(g, t, S_DST, dstBytes);
    cl_mem bR = mk(S_P0, p.runWaterFilling ? p.wfR : nullptr);
    cl_mem bG = mk(S_P1, p.runWaterFilling ? p.wfG : nullptr);
    cl_mem bB = mk(S_P2, p.runWaterFilling ? p.wfB : nullptr);
    cl_mem bPm = mk(S_P3, p.photoMask);
    cl_mem bP = slotUpload(g, t, S_K0, params, sizeof params);
    bool done = false;
    if (bSrc && bDst && bR && bG && bB && bPm && bP) {
        const int runWF = p.runWaterFilling ? 1 : 0;
        cl_uint a = 0;
        pclSetKernelArg(t->kernel, a++, sizeof(cl_mem), &bSrc);
        pclSetKernelArg(t->kernel, a++, sizeof(cl_mem), &bDst);
        pclSetKernelArg(t->kernel, a++, sizeof(int), &p.W);
        pclSetKernelArg(t->kernel, a++, sizeof(int), &p.H);
        pclSetKernelArg(t->kernel, a++, sizeof(int), &p.srcStride);
        pclSetKernelArg(t->kernel, a++, sizeof(int), &p.dstStride);
        pclSetKernelArg(t->kernel, a++, sizeof(int), &p.ordinal);
        pclSetKernelArg(t->kernel, a++, sizeof(int), &runWF);
        pclSetKernelArg(t->kernel, a++, sizeof(cl_mem), &bR);
        pclSetKernelArg(t->kernel, a++, sizeof(cl_mem), &bG);
        pclSetKernelArg(t->kernel, a++, sizeof(cl_mem), &bB);
        pclSetKernelArg(t->kernel, a++, sizeof(cl_mem), &bPm);
        pclSetKernelArg(t->kernel, a++, sizeof(int), &p.dw);
        pclSetKernelArg(t->kernel, a++, sizeof(int), &p.dh);
        pclSetKernelArg(t->kernel, a++, sizeof(cl_mem), &bP);
        pclSetKernelArg(t->kernel, a++, sizeof(cl_mem), &g.lut);
        pclSetKernelArg(t->kernel, a++, sizeof(cl_mem), &g.invc);
        pclSetKernelArg(t->kernel, a++, sizeof(cl_mem), &g.log2c);
        pclSetKernelArg(t->kernel, a++, sizeof(cl_mem), &g.exp2j);
        int useLut = 0;
        cl_mem lab = labTable(g, t, &useLut);
        pclSetKernelArg(t->kernel, a++, sizeof(cl_mem), &lab);
        pclSetKernelArg(t->kernel, a++, sizeof(int), &useLut);
        const size_t global[2] = {(static_cast<size_t>(p.W) + 15) / 16 * 16, (static_cast<size_t>(p.H) + 15) / 16 * 16};
        const size_t local[2] = {16, 16};
        if (pclEnqueueNDRangeKernel(t->queue, t->kernel, 2, nullptr, global, local, 0, nullptr, nullptr) == 0 &&
            readAndWait(t->queue, bDst, dstBytes, p.dst) == 0) {
            done = true;
        }
    }
    if (!done) pclFinish(t->queue);  // queued uploads read host memory until they finish
    if (!done) std::fprintf(stderr, "yaps GPU: tone pass failed, CPU fallback\n");
    return done;
}

bool gpuMeshWarp(const yaps::DesktopMeshWarpParams& p) {
    using yaps::clampf;
    using yaps::clampi;
    // Same parameter derivation as warpBitmapWithMeshExact / gaussianBlurRgba.
    const bool needBlur = p.linearScale < 0.82f;
    const bool useBilinear = (p.linearScale < 0.70f);
    float kw[13] = {};
    int radius = 0;
    if (needBlur) {
        const float sigma = clampf(0.46f / std::max(0.10f, p.linearScale), 0.4f, 2.2f);
        radius = clampi(static_cast<int>(std::ceil(sigma * 2.5f)), 1, 6);
        float sum = 0.0f;
        const float inv2Sig2 = 1.0f / (2.0f * sigma * sigma);
        for (int k = -radius; k <= radius; ++k) {
            float v = std::exp(-static_cast<float>(k * k) * inv2Sig2);
            kw[k + radius] = v;
            sum += v;
        }
        for (int k = 0; k < 2 * radius + 1; ++k) kw[k] /= sum;
    }
    const bool hasBend =
        std::fabs(p.topBendX) > 1e-6f || std::fabs(p.topBendY) > 1e-6f ||
        std::fabs(p.bottomBendX) > 1e-6f || std::fabs(p.bottomBendY) > 1e-6f ||
        std::fabs(p.leftBendX) > 1e-6f || std::fabs(p.leftBendY) > 1e-6f ||
        std::fabs(p.rightBendX) > 1e-6f || std::fabs(p.rightBendY) > 1e-6f;
    std::vector<float> luT(1, 0.0f), bumpT(1, 0.0f);
    if (hasBend) {
        luT.assign(static_cast<size_t>(p.outW), 0.0f);
        bumpT.assign(static_cast<size_t>(p.outW), 0.0f);
        const float invW = (p.outW <= 1) ? 0.0f : (1.0f / static_cast<float>(p.outW - 1));
        for (int x = 0; x < p.outW; ++x) {
            const float lu = clampf(static_cast<float>(x) * invW, 0.0f, 1.0f);
            luT[static_cast<size_t>(x)] = lu;
            bumpT[static_cast<size_t>(x)] = 4.0f * lu * (1.0f - lu);
        }
    }
    const float maxSrcX = static_cast<float>(std::max(0, p.sw - 1));
    const float maxSrcY = static_cast<float>(std::max(0, p.sh - 1));
    const float invH = (p.outH <= 1) ? 0.0f : (1.0f / static_cast<float>(p.outH - 1));
    float M[13] = {hasBend ? 1.0f : 0.0f, useBilinear ? 1.0f : 0.0f, maxSrcX, maxSrcY, invH,
                   p.topBendX, p.topBendY, p.bottomBendX, p.bottomBendY, p.leftBendX, p.leftBendY,
                   p.rightBendX, p.rightBendY};

    Gpu& g = gpu();
    ThreadCl* t = threadCl(g);
    if (!t) return false;
    const size_t srcBytes = static_cast<size_t>(p.srcStride) * p.sh;
    const size_t px = static_cast<size_t>(p.sw) * p.sh;
    cl_mem bSrc = slotUpload(g, t, S_SRC, p.src, srcBytes);
    cl_mem bTmp = needBlur ? slotBuffer(g, t, S_T0, px * 3 * sizeof(float)) : nullptr;
    cl_mem bBlur = needBlur ? slotBuffer(g, t, S_T1, px * 4) : nullptr;
    cl_mem bKw = slotUpload(g, t, S_K0, kw, sizeof kw);
    cl_mem bIX = slotUpload(g, t, S_P0, p.interX, static_cast<size_t>(p.pRows) * p.outW * sizeof(float));
    cl_mem bIY = slotUpload(g, t, S_P1, p.interY, static_cast<size_t>(p.pRows) * p.outW * sizeof(float));
    cl_mem bYB = slotUpload(g, t, S_K1, p.yBase, static_cast<size_t>(p.outH) * sizeof(int));
    cl_mem bYW = slotUpload(g, t, S_K2, p.yW, static_cast<size_t>(p.outH) * 4 * sizeof(float));
    cl_mem bLu = slotUpload(g, t, S_K3, luT.data(), luT.size() * sizeof(float));
    cl_mem bBu = slotUpload(g, t, S_K4, bumpT.data(), bumpT.size() * sizeof(float));
    cl_mem bM = slotUpload(g, t, S_K5, M, sizeof M);
    const size_t dstBytes = static_cast<size_t>(p.dstStride) * p.outH;
    cl_mem bDst = slotBuffer(g, t, S_DST, dstBytes);
    bool done = false;
    const bool allocated = bSrc && bKw && bIX && bIY && bYB && bYW && bLu && bBu && bM && bDst && (!needBlur || (bTmp && bBlur));
    if (allocated) {
        const size_t local[2] = {16, 16};
        const size_t gSrc[2] = {(static_cast<size_t>(p.sw) + 15) / 16 * 16, (static_cast<size_t>(p.sh) + 15) / 16 * 16};
        bool ok = true;
        cl_mem warpSrc = bSrc;
        int warpStride = p.srcStride;
        if (needBlur) {
            cl_uint a = 0;
            pclSetKernelArg(t->kBlurH, a++, sizeof(cl_mem), &bSrc);
            pclSetKernelArg(t->kBlurH, a++, sizeof(int), &p.srcStride);
            pclSetKernelArg(t->kBlurH, a++, sizeof(int), &p.sw);
            pclSetKernelArg(t->kBlurH, a++, sizeof(int), &p.sh);
            pclSetKernelArg(t->kBlurH, a++, sizeof(cl_mem), &bKw);
            pclSetKernelArg(t->kBlurH, a++, sizeof(int), &radius);
            pclSetKernelArg(t->kBlurH, a++, sizeof(cl_mem), &bTmp);
            ok = ok && pclEnqueueNDRangeKernel(t->queue, t->kBlurH, 2, nullptr, gSrc, local, 0, nullptr, nullptr) == 0;
            a = 0;
            pclSetKernelArg(t->kBlurV, a++, sizeof(cl_mem), &bTmp);
            pclSetKernelArg(t->kBlurV, a++, sizeof(int), &p.sw);
            pclSetKernelArg(t->kBlurV, a++, sizeof(int), &p.sh);
            pclSetKernelArg(t->kBlurV, a++, sizeof(cl_mem), &bKw);
            pclSetKernelArg(t->kBlurV, a++, sizeof(int), &radius);
            pclSetKernelArg(t->kBlurV, a++, sizeof(cl_mem), &bBlur);
            ok = ok && pclEnqueueNDRangeKernel(t->queue, t->kBlurV, 2, nullptr, gSrc, local, 0, nullptr, nullptr) == 0;
            warpSrc = bBlur;
            warpStride = p.sw * 4;
        }
        cl_uint a = 0;
        pclSetKernelArg(t->kWarp, a++, sizeof(cl_mem), &warpSrc);
        pclSetKernelArg(t->kWarp, a++, sizeof(int), &warpStride);
        pclSetKernelArg(t->kWarp, a++, sizeof(int), &p.sw);
        pclSetKernelArg(t->kWarp, a++, sizeof(int), &p.sh);
        pclSetKernelArg(t->kWarp, a++, sizeof(cl_mem), &bDst);
        pclSetKernelArg(t->kWarp, a++, sizeof(int), &p.dstStride);
        pclSetKernelArg(t->kWarp, a++, sizeof(int), &p.outW);
        pclSetKernelArg(t->kWarp, a++, sizeof(int), &p.outH);
        pclSetKernelArg(t->kWarp, a++, sizeof(cl_mem), &bIX);
        pclSetKernelArg(t->kWarp, a++, sizeof(cl_mem), &bIY);
        pclSetKernelArg(t->kWarp, a++, sizeof(cl_mem), &bYB);
        pclSetKernelArg(t->kWarp, a++, sizeof(cl_mem), &bYW);
        pclSetKernelArg(t->kWarp, a++, sizeof(cl_mem), &bLu);
        pclSetKernelArg(t->kWarp, a++, sizeof(cl_mem), &bBu);
        pclSetKernelArg(t->kWarp, a++, sizeof(cl_mem), &bM);
        const size_t gOut[2] = {(static_cast<size_t>(p.outW) + 15) / 16 * 16, (static_cast<size_t>(p.outH) + 15) / 16 * 16};
        ok = ok && pclEnqueueNDRangeKernel(t->queue, t->kWarp, 2, nullptr, gOut, local, 0, nullptr, nullptr) == 0;
        ok = ok && readAndWait(t->queue, bDst, dstBytes, p.dst) == 0;
        done = ok;
    }
    if (!done) pclFinish(t->queue);
    if (!done) std::fprintf(stderr, "yaps GPU: mesh warp failed, CPU fallback\n");
    return done;
}

bool gpuMrcMask(const yaps::DesktopMrcMaskParams& p) {
    if (!p.bgLuma || !p.photoMask || p.radius * 2 + 1 > 45) return false; // uint32 window sums need <= 45x45
    Gpu& g = gpu();
    ThreadCl* t = threadCl(g);
    if (!t) return false;
    const size_t npx = static_cast<size_t>(p.W) * p.H;
    const size_t qBytes = static_cast<size_t>(p.qw) * p.qh * sizeof(float);
    cl_mem bSrc = slotUpload(g, t, S_SRC, p.src, static_cast<size_t>(p.srcStride) * p.H);
    cl_mem bBg = slotUpload(g, t, S_P0, p.bgLuma, qBytes);
    cl_mem bPm = slotUpload(g, t, S_P1, p.photoMask, qBytes);
    cl_mem bNorm = slotBuffer(g, t, S_T0, npx);
    cl_mem bCs = slotBuffer(g, t, S_T1, npx * sizeof(cl_uint));
    cl_mem bCq = slotBuffer(g, t, S_T2, npx * sizeof(cl_uint));
    cl_mem bMask = slotBuffer(g, t, S_T3, npx);
    bool done = false;
    if (bSrc && bBg && bPm && bNorm && bCs && bCq && bMask) {
        const size_t local[2] = {16, 16};
        const size_t gl[2] = {(static_cast<size_t>(p.W) + 15) / 16 * 16, (static_cast<size_t>(p.H) + 15) / 16 * 16};
        cl_uint a = 0;
        pclSetKernelArg(t->kNorm, a++, sizeof(cl_mem), &bSrc);
        pclSetKernelArg(t->kNorm, a++, sizeof(int), &p.srcStride);
        pclSetKernelArg(t->kNorm, a++, sizeof(int), &p.W);
        pclSetKernelArg(t->kNorm, a++, sizeof(int), &p.H);
        pclSetKernelArg(t->kNorm, a++, sizeof(cl_mem), &bBg);
        pclSetKernelArg(t->kNorm, a++, sizeof(int), &p.qw);
        pclSetKernelArg(t->kNorm, a++, sizeof(int), &p.qh);
        pclSetKernelArg(t->kNorm, a++, sizeof(float), &p.scaleX);
        pclSetKernelArg(t->kNorm, a++, sizeof(float), &p.scaleY);
        pclSetKernelArg(t->kNorm, a++, sizeof(cl_mem), &bNorm);
        bool ok = pclEnqueueNDRangeKernel(t->queue, t->kNorm, 2, nullptr, gl, local, 0, nullptr, nullptr) == 0;
        a = 0;
        pclSetKernelArg(t->kColSum, a++, sizeof(cl_mem), &bNorm);
        pclSetKernelArg(t->kColSum, a++, sizeof(int), &p.W);
        pclSetKernelArg(t->kColSum, a++, sizeof(int), &p.H);
        pclSetKernelArg(t->kColSum, a++, sizeof(int), &p.radius);
        pclSetKernelArg(t->kColSum, a++, sizeof(cl_mem), &bCs);
        pclSetKernelArg(t->kColSum, a++, sizeof(cl_mem), &bCq);
        ok = ok && pclEnqueueNDRangeKernel(t->queue, t->kColSum, 2, nullptr, gl, local, 0, nullptr, nullptr) == 0;
        a = 0;
        pclSetKernelArg(t->kMask, a++, sizeof(cl_mem), &bNorm);
        pclSetKernelArg(t->kMask, a++, sizeof(cl_mem), &bCs);
        pclSetKernelArg(t->kMask, a++, sizeof(cl_mem), &bCq);
        pclSetKernelArg(t->kMask, a++, sizeof(int), &p.W);
        pclSetKernelArg(t->kMask, a++, sizeof(int), &p.H);
        pclSetKernelArg(t->kMask, a++, sizeof(int), &p.radius);
        pclSetKernelArg(t->kMask, a++, sizeof(cl_mem), &bPm);
        pclSetKernelArg(t->kMask, a++, sizeof(int), &p.qw);
        pclSetKernelArg(t->kMask, a++, sizeof(int), &p.qh);
        pclSetKernelArg(t->kMask, a++, sizeof(float), &p.scaleX);
        pclSetKernelArg(t->kMask, a++, sizeof(float), &p.scaleY);
        pclSetKernelArg(t->kMask, a++, sizeof(cl_mem), &bMask);
        ok = ok && pclEnqueueNDRangeKernel(t->queue, t->kMask, 2, nullptr, gl, local, 0, nullptr, nullptr) == 0;
        ok = ok && readAndWait(t->queue, bMask, npx, p.mask) == 0;
        done = ok;
    }
    if (!done) pclFinish(t->queue);
    if (!done) std::fprintf(stderr, "yaps GPU: MRC mask failed, CPU fallback\n");
    return done;
}


/** Enqueues mrcNorm -> mrcColSum -> mrcMask into bMask (device). */
bool enqueueMrcMask(Gpu& g, ThreadCl* t, cl_mem bSrc, cl_mem bBg, cl_mem bPm, cl_mem bNorm, cl_mem bCs, cl_mem bCq,
                    cl_mem bMask, int srcStride, int W, int H, int qw, int qh, float scaleX, float scaleY, int radius) {
    const size_t local[2] = {16, 16};
    const size_t gl[2] = {(static_cast<size_t>(W) + 15) / 16 * 16, (static_cast<size_t>(H) + 15) / 16 * 16};
    cl_uint a = 0;
    pclSetKernelArg(t->kNorm, a++, sizeof(cl_mem), &bSrc);
    pclSetKernelArg(t->kNorm, a++, sizeof(int), &srcStride);
    pclSetKernelArg(t->kNorm, a++, sizeof(int), &W);
    pclSetKernelArg(t->kNorm, a++, sizeof(int), &H);
    pclSetKernelArg(t->kNorm, a++, sizeof(cl_mem), &bBg);
    pclSetKernelArg(t->kNorm, a++, sizeof(int), &qw);
    pclSetKernelArg(t->kNorm, a++, sizeof(int), &qh);
    pclSetKernelArg(t->kNorm, a++, sizeof(float), &scaleX);
    pclSetKernelArg(t->kNorm, a++, sizeof(float), &scaleY);
    pclSetKernelArg(t->kNorm, a++, sizeof(cl_mem), &bNorm);
    bool ok = pclEnqueueNDRangeKernel(t->queue, t->kNorm, 2, nullptr, gl, local, 0, nullptr, nullptr) == 0;
    a = 0;
    pclSetKernelArg(t->kColSum, a++, sizeof(cl_mem), &bNorm);
    pclSetKernelArg(t->kColSum, a++, sizeof(int), &W);
    pclSetKernelArg(t->kColSum, a++, sizeof(int), &H);
    pclSetKernelArg(t->kColSum, a++, sizeof(int), &radius);
    pclSetKernelArg(t->kColSum, a++, sizeof(cl_mem), &bCs);
    pclSetKernelArg(t->kColSum, a++, sizeof(cl_mem), &bCq);
    ok = ok && pclEnqueueNDRangeKernel(t->queue, t->kColSum, 2, nullptr, gl, local, 0, nullptr, nullptr) == 0;
    a = 0;
    pclSetKernelArg(t->kMask, a++, sizeof(cl_mem), &bNorm);
    pclSetKernelArg(t->kMask, a++, sizeof(cl_mem), &bCs);
    pclSetKernelArg(t->kMask, a++, sizeof(cl_mem), &bCq);
    pclSetKernelArg(t->kMask, a++, sizeof(int), &W);
    pclSetKernelArg(t->kMask, a++, sizeof(int), &H);
    pclSetKernelArg(t->kMask, a++, sizeof(int), &radius);
    pclSetKernelArg(t->kMask, a++, sizeof(cl_mem), &bPm);
    pclSetKernelArg(t->kMask, a++, sizeof(int), &qw);
    pclSetKernelArg(t->kMask, a++, sizeof(int), &qh);
    pclSetKernelArg(t->kMask, a++, sizeof(float), &scaleX);
    pclSetKernelArg(t->kMask, a++, sizeof(float), &scaleY);
    pclSetKernelArg(t->kMask, a++, sizeof(cl_mem), &bMask);
    ok = ok && pclEnqueueNDRangeKernel(t->queue, t->kMask, 2, nullptr, gl, local, 0, nullptr, nullptr) == 0;
    return ok;
}

/** Largest number of source pixels any row/column maps to (cells must fit ushort sums). */
int maxCellSpan(int n, int cells) {
    int best = 0, run = 0, prev = -1;
    const float ratio = static_cast<float>(cells) / n;
    for (int p = 0; p < n; ++p) {
        int c = yaps::clampi(static_cast<int>((p + 0.5f) * ratio), 0, cells - 1);
        run = (c == prev) ? run + 1 : 1;
        prev = c;
        best = std::max(best, run);
    }
    return best;
}


/** boxBlur2D on device buffers: rows into tmp, then columns into dst (radius > 0). */
bool enqueueBoxBlur(ThreadCl* t, cl_mem src, cl_mem tmp, cl_mem dst, int w, int h, int radius) {
    const size_t local = 64;
    bool ok = true;
    for (int dir = 0; dir < 2 && ok; ++dir) {
        cl_mem in = dir ? tmp : src;
        cl_mem out = dir ? dst : tmp;
        cl_uint a = 0;
        pclSetKernelArg(t->kBox, a++, sizeof(cl_mem), &in);
        pclSetKernelArg(t->kBox, a++, sizeof(cl_mem), &out);
        pclSetKernelArg(t->kBox, a++, sizeof(int), &w);
        pclSetKernelArg(t->kBox, a++, sizeof(int), &h);
        pclSetKernelArg(t->kBox, a++, sizeof(int), &radius);
        pclSetKernelArg(t->kBox, a++, sizeof(int), &dir);
        const size_t global = (static_cast<size_t>(dir ? w : h) + local - 1) / local * local;
        ok = pclEnqueueNDRangeKernel(t->queue, t->kBox, 1, nullptr, &global, &local, 0, nullptr, nullptr) == 0;
    }
    return ok;
}

bool enqueueMorph(ThreadCl* t, cl_mem src, cl_mem dst, int w, int h, int radius, int isMax, int dir) {
    const size_t local[2] = {16, 16};
    const size_t gl[2] = {(static_cast<size_t>(w) + 15) / 16 * 16, (static_cast<size_t>(h) + 15) / 16 * 16};
    cl_uint a = 0;
    pclSetKernelArg(t->kMorph, a++, sizeof(cl_mem), &src);
    pclSetKernelArg(t->kMorph, a++, sizeof(cl_mem), &dst);
    pclSetKernelArg(t->kMorph, a++, sizeof(int), &w);
    pclSetKernelArg(t->kMorph, a++, sizeof(int), &h);
    pclSetKernelArg(t->kMorph, a++, sizeof(int), &radius);
    pclSetKernelArg(t->kMorph, a++, sizeof(int), &isMax);
    pclSetKernelArg(t->kMorph, a++, sizeof(int), &dir);
    return pclEnqueueNDRangeKernel(t->queue, t->kMorph, 2, nullptr, gl, local, 0, nullptr, nullptr) == 0;
}

/**
 * buildMrcPhotoMask on the GPU from the resident source: fills bBgLuma / bPhotoMask (qw x qh floats)
 * and the photo pixel count. Same parameters and operation order as the CPU version.
 */
bool enqueueMrcPhotoMask(Gpu& g, ThreadCl* t, cl_mem bSrc, int srcStride, int W, int H, int qw, int qh,
                         cl_mem bBgLuma, cl_mem bPhotoMask, cl_mem bPhotoCount, std::vector<cl_mem>& temps) {
    const size_t qn = static_cast<size_t>(qw) * qh;
    int nextSlot = S_P2;
    auto plane = [&]() { cl_mem m = slotBuffer(g, t, nextSlot++, qn * sizeof(float)); temps.push_back(m); return m; };
    cl_mem qLuma = plane(), qChroma = plane(), qMid = plane(), a = plane(), b = plane(), cDens = plane(), mDens = plane();
    for (cl_mem m : temps) if (!m) return false;
    const float sx = static_cast<float>(W) / qw;
    const float sy = static_cast<float>(H) / qh;
    const size_t local[2] = {16, 16};
    const size_t gq[2] = {(static_cast<size_t>(qw) + 15) / 16 * 16, (static_cast<size_t>(qh) + 15) / 16 * 16};
    cl_uint k = 0;
    pclSetKernelArg(t->kPhotoSample, k++, sizeof(cl_mem), &bSrc);
    pclSetKernelArg(t->kPhotoSample, k++, sizeof(int), &srcStride);
    pclSetKernelArg(t->kPhotoSample, k++, sizeof(int), &W);
    pclSetKernelArg(t->kPhotoSample, k++, sizeof(int), &H);
    pclSetKernelArg(t->kPhotoSample, k++, sizeof(int), &qw);
    pclSetKernelArg(t->kPhotoSample, k++, sizeof(int), &qh);
    pclSetKernelArg(t->kPhotoSample, k++, sizeof(float), &sx);
    pclSetKernelArg(t->kPhotoSample, k++, sizeof(float), &sy);
    pclSetKernelArg(t->kPhotoSample, k++, sizeof(cl_mem), &g.lut);
    pclSetKernelArg(t->kPhotoSample, k++, sizeof(cl_mem), &qLuma);
    pclSetKernelArg(t->kPhotoSample, k++, sizeof(cl_mem), &qChroma);
    pclSetKernelArg(t->kPhotoSample, k++, sizeof(cl_mem), &qMid);
    int useLutS = 0;
    cl_mem labS = labTable(g, t, &useLutS);
    pclSetKernelArg(t->kPhotoSample, k++, sizeof(cl_mem), &labS);
    pclSetKernelArg(t->kPhotoSample, k++, sizeof(int), &useLutS);
    bool ok = pclEnqueueNDRangeKernel(t->queue, t->kPhotoSample, 2, nullptr, gq, local, 0, nullptr, nullptr) == 0;

    // Illumination field: morphClose2D (dilate rows+cols, erode rows+cols) then boxBlur2D(3).
    const int closeRad = yaps::clampi(std::max(qw, qh) / 36, 6, 18);
    ok = ok && enqueueMorph(t, qLuma, a, qw, qh, closeRad, 1, 0) && enqueueMorph(t, a, b, qw, qh, closeRad, 1, 1) &&
         enqueueMorph(t, b, a, qw, qh, closeRad, 0, 0) && enqueueMorph(t, a, b, qw, qh, closeRad, 0, 1);
    ok = ok && enqueueBoxBlur(t, b, a, bBgLuma, qw, qh, 3);

    const int rad = yaps::clampi(std::min(qw, qh) / 26, 4, 14);
    ok = ok && enqueueBoxBlur(t, qChroma, a, cDens, qw, qh, rad) && enqueueBoxBlur(t, qMid, a, mDens, qw, qh, rad);
    const int n = static_cast<int>(qn);
    k = 0;
    pclSetKernelArg(t->kPhotoCombine, k++, sizeof(cl_mem), &cDens);
    pclSetKernelArg(t->kPhotoCombine, k++, sizeof(cl_mem), &mDens);
    pclSetKernelArg(t->kPhotoCombine, k++, sizeof(cl_mem), &b);
    pclSetKernelArg(t->kPhotoCombine, k++, sizeof(int), &n);
    pclSetKernelArg(t->kPhotoCombine, k++, sizeof(cl_mem), &bPhotoCount);
    const size_t l1 = 256, g1 = (qn + 255) / 256 * 256;
    ok = ok && pclEnqueueNDRangeKernel(t->queue, t->kPhotoCombine, 1, nullptr, &g1, &l1, 0, nullptr, nullptr) == 0;
    ok = ok && enqueueBoxBlur(t, b, a, bPhotoMask, qw, qh, std::max(2, rad / 2));
    return ok;
}

bool gpuMrcCommit(yaps::DesktopMrcCommitParams& p) {
    if (p.radius * 2 + 1 > 45) return false;  // uint32 window sums need <= 45x45
    const bool gpuPhoto = !p.bgLuma || !p.photoMask;  // step 1 on the GPU too
    if (p.W <= 2 || p.H <= 2 || p.bgW <= 0 || p.bgH <= 0 || p.fgW <= 0 || p.fgH <= 0) return false;
    // ushort cell sums: span_x * span_y * 255 must stay below 65536.
    if (maxCellSpan(p.W, p.bgW) * maxCellSpan(p.H, p.bgH) > 256 || maxCellSpan(p.W, p.fgW) * maxCellSpan(p.H, p.fgH) > 256) {
        return false;
    }
    Gpu& g = gpu();
    ThreadCl* t = threadCl(g);
    if (!t) return false;
    const size_t npx = static_cast<size_t>(p.W) * p.H;
    const size_t qBytes = static_cast<size_t>(p.qw) * p.qh * sizeof(float);
    const int rowBytes = (p.W + 7) / 8;
    const size_t packedBytes = static_cast<size_t>(rowBytes) * p.H;
    const size_t bgN = static_cast<size_t>(p.bgW) * p.bgH, fgN = static_cast<size_t>(p.fgW) * p.fgH;
    std::vector<cl_int> rowStats(static_cast<size_t>(p.H) * 5, 0);
    cl_mem bSrc = slotUpload(g, t, S_SRC, p.src, static_cast<size_t>(p.srcStride) * p.H);
    cl_mem bBg = gpuPhoto ? slotBuffer(g, t, S_P0, qBytes) : slotUpload(g, t, S_P0, p.bgLuma, qBytes);
    cl_mem bPm = gpuPhoto ? slotBuffer(g, t, S_P1, qBytes) : slotUpload(g, t, S_P1, p.photoMask, qBytes);
    cl_int photoCount = 0;
    cl_mem bPhotoCount = slotUpload(g, t, S_K0, &photoCount, sizeof(cl_int));
    std::vector<cl_mem> photoTemps;
    cl_mem bNorm = slotBuffer(g, t, S_T0, npx);
    cl_mem bCs = slotBuffer(g, t, S_T1, npx * sizeof(cl_uint));
    cl_mem bCq = slotBuffer(g, t, S_T2, npx * sizeof(cl_uint));
    cl_mem bMask = slotBuffer(g, t, S_T3, npx);
    cl_mem bPacked = slotBuffer(g, t, S_T4, packedBytes);
    cl_mem bRows = slotUpload(g, t, S_K1, rowStats.data(), rowStats.size() * sizeof(cl_int));
    cl_mem bBgCells = slotBuffer(g, t, S_T5, bgN * 4 * sizeof(uint16_t));
    cl_mem bFgCells = slotBuffer(g, t, S_T6, fgN * 4 * sizeof(uint16_t));
    std::vector<uint8_t> packed(packedBytes);
    std::vector<uint16_t> bgCells(bgN * 4), fgCells(fgN * 4);
    bool done = false;
    if (bSrc && bBg && bPm && bPhotoCount && bNorm && bCs && bCq && bMask && bPacked && bRows && bBgCells && bFgCells) {
        bool ok = !gpuPhoto || enqueueMrcPhotoMask(g, t, bSrc, p.srcStride, p.W, p.H, p.qw, p.qh, bBg, bPm, bPhotoCount, photoTemps);
        ok = ok && enqueueMrcMask(g, t, bSrc, bBg, bPm, bNorm, bCs, bCq, bMask, p.srcStride, p.W, p.H, p.qw, p.qh,
                                 p.scaleX, p.scaleY, p.radius);
        const size_t local[2] = {16, 16};
        cl_uint a = 0;
        pclSetKernelArg(t->kPack, a++, sizeof(cl_mem), &bMask);
        pclSetKernelArg(t->kPack, a++, sizeof(cl_mem), &bSrc);
        pclSetKernelArg(t->kPack, a++, sizeof(int), &p.srcStride);
        pclSetKernelArg(t->kPack, a++, sizeof(int), &p.W);
        pclSetKernelArg(t->kPack, a++, sizeof(int), &p.H);
        pclSetKernelArg(t->kPack, a++, sizeof(cl_mem), &g.lut);
        pclSetKernelArg(t->kPack, a++, sizeof(cl_mem), &bPacked);
        pclSetKernelArg(t->kPack, a++, sizeof(cl_mem), &bRows);
        int useLutP = 0;
        cl_mem labP = labTable(g, t, &useLutP);
        pclSetKernelArg(t->kPack, a++, sizeof(cl_mem), &labP);
        pclSetKernelArg(t->kPack, a++, sizeof(int), &useLutP);
        const size_t gPack[2] = {(static_cast<size_t>(rowBytes) + 15) / 16 * 16, (static_cast<size_t>(p.H) + 15) / 16 * 16};
        ok = ok && pclEnqueueNDRangeKernel(t->queue, t->kPack, 2, nullptr, gPack, local, 0, nullptr, nullptr) == 0;
        for (int mode = 0; mode < 2 && ok; ++mode) {
            const int cw = mode ? p.fgW : p.bgW, ch = mode ? p.fgH : p.bgH;
            cl_mem out = mode ? bFgCells : bBgCells;
            a = 0;
            pclSetKernelArg(t->kCells, a++, sizeof(cl_mem), &bMask);
            pclSetKernelArg(t->kCells, a++, sizeof(cl_mem), &bSrc);
            pclSetKernelArg(t->kCells, a++, sizeof(int), &p.srcStride);
            pclSetKernelArg(t->kCells, a++, sizeof(int), &p.W);
            pclSetKernelArg(t->kCells, a++, sizeof(int), &p.H);
            pclSetKernelArg(t->kCells, a++, sizeof(int), &cw);
            pclSetKernelArg(t->kCells, a++, sizeof(int), &ch);
            pclSetKernelArg(t->kCells, a++, sizeof(int), &mode);
            pclSetKernelArg(t->kCells, a++, sizeof(cl_mem), &out);
            const size_t gCells[2] = {(static_cast<size_t>(cw) + 15) / 16 * 16, (static_cast<size_t>(ch) + 15) / 16 * 16};
            ok = pclEnqueueNDRangeKernel(t->queue, t->kCells, 2, nullptr, gCells, local, 0, nullptr, nullptr) == 0;
        }
        ok = ok && readAndWait(t->queue, bPacked, packedBytes, packed.data()) == 0;
        ok = ok && readAndWait(t->queue, bRows, rowStats.size() * sizeof(cl_int), rowStats.data()) == 0;
        ok = ok && readAndWait(t->queue, bBgCells, bgCells.size() * sizeof(uint16_t), bgCells.data()) == 0;
        ok = ok && readAndWait(t->queue, bFgCells, fgCells.size() * sizeof(uint16_t), fgCells.data()) == 0;
        if (gpuPhoto) {
            ok = ok && readAndWait(t->queue, bPhotoCount, sizeof(cl_int), &photoCount) == 0;
        }
        done = ok;
    }
    if (!done) pclFinish(t->queue);
    if (!done) {
        std::fprintf(stderr, "yaps GPU: MRC commit failed, CPU fallback\n");
        return false;  // outputs untouched: the CPU path starts from clean accumulators
    }
    std::memcpy(p.packed, packed.data(), packedBytes);
    if (gpuPhoto) {
        const size_t qn = static_cast<size_t>(p.qw) * p.qh;
        p.photoAreaPercent = static_cast<int>(std::round(100.0 * photoCount / std::max<size_t>(1, qn)));
    }
    int64_t ink = 0, neutral = 0, sr = 0, sg = 0, sb = 0;
    for (int y = 0; y < p.H; ++y) {
        const cl_int* rs = rowStats.data() + static_cast<size_t>(y) * 5;
        ink += rs[0]; neutral += rs[1]; sr += rs[2]; sg += rs[3]; sb += rs[4];
    }
    p.inkCount = ink;
    p.neutralInkCount = neutral;
    p.inkSum[0] = static_cast<double>(sr);
    p.inkSum[1] = static_cast<double>(sg);
    p.inkSum[2] = static_cast<double>(sb);
    for (size_t i = 0; i < bgN; ++i) {
        p.bgSum[0][i] = bgCells[i * 4 + 0];
        p.bgSum[1][i] = bgCells[i * 4 + 1];
        p.bgSum[2][i] = bgCells[i * 4 + 2];
        p.bgCnt[i] = bgCells[i * 4 + 3];
    }
    for (size_t i = 0; i < fgN; ++i) {
        p.fgSum[0][i] = fgCells[i * 4 + 0];
        p.fgSum[1][i] = fgCells[i * 4 + 1];
        p.fgSum[2][i] = fgCells[i * 4 + 2];
        p.fgCnt[i] = fgCells[i * 4 + 3];
    }
    return true;
}

bool gpuWaterFill(const yaps::DesktopWaterFillParams& p) {
    Gpu& g = gpu();
    ThreadCl* t = threadCl(g);
    if (!t) return false;
    const size_t bytes = static_cast<size_t>(p.w) * p.h * sizeof(float);
    cl_mem env[3] = {}, hs[3] = {}, a[3] = {}, b[3] = {};
    bool ok = true;
    for (int c = 0; c < 3; ++c) {
        env[c] = slotUpload(g, t, S_P0 + c, p.localEnv[c], bytes);
        hs[c] = slotUpload(g, t, S_P3 + c, p.hSurf[c], bytes);
        a[c] = slotUpload(g, t, S_P6 + c, p.init[c], bytes);
        b[c] = slotBuffer(g, t, S_P9 + c, bytes);
        ok = ok && env[c] && hs[c] && a[c] && b[c];
    }
    if (ok) {
        const size_t local[2] = {16, 16};
        const size_t gl[2] = {(static_cast<size_t>(p.w) + 15) / 16 * 16, (static_cast<size_t>(p.h) + 15) / 16 * 16};
        for (int iter = 0; iter < p.iterations && ok; ++iter) {
            for (int c = 0; c < 3 && ok; ++c) {
                cl_mem rd = (iter & 1) ? b[c] : a[c];
                cl_mem wr = (iter & 1) ? a[c] : b[c];
                pclSetKernelArg(t->kWater, 0, sizeof(cl_mem), &rd);
                pclSetKernelArg(t->kWater, 1, sizeof(cl_mem), &wr);
                pclSetKernelArg(t->kWater, 2, sizeof(cl_mem), &env[c]);
                pclSetKernelArg(t->kWater, 3, sizeof(cl_mem), &hs[c]);
                pclSetKernelArg(t->kWater, 4, sizeof(int), &p.w);
                pclSetKernelArg(t->kWater, 5, sizeof(int), &p.h);
                ok = pclEnqueueNDRangeKernel(t->queue, t->kWater, 2, nullptr, gl, local, 0, nullptr, nullptr) == 0;
            }
        }
        for (int c = 0; c < 3 && ok; ++c) {
            cl_mem fin = (p.iterations & 1) ? b[c] : a[c];
            ok = readAndWait(t->queue, fin, bytes, p.out[c]) == 0;
        }
    }
    if (!ok) pclFinish(t->queue);
    if (!ok) std::fprintf(stderr, "yaps GPU: water-filling failed, CPU fallback\n");
    return ok;
}


/* ---------- OpenCV-exact quad warp (PerspectiveWarpEngine.warpWithOpenCv on the GPU) ---------- */

/** OpenCV getGaussianKernelBitExact + getGaussianKernelFixedPoint_ED(fractionBits = 8). */
std::vector<int> gaussianKernelFixed8(int n, double sigma) {
    const double scale2X = -0.125 / (sigma * sigma);
    const int n2 = (n - 1) / 2;
    std::vector<double> values(static_cast<size_t>(n2) + 1);
    double sum = 0.0;
    for (int i = 0, x = 1 - n; i < n2; i++, x += 2) {
        double t = std::exp(static_cast<double>(x * x) * scale2X);
        values[i] = t;
        sum += t;
    }
    sum *= 2.0;
    sum += 1.0;
    if ((n & 1) == 0) sum += 1.0;
    const double mul1 = 1.0 / sum;
    std::vector<int> res(static_cast<size_t>(n));
    double err = 0.0;
    long long total = 0;
    for (int i = 0; i < n2; i++) {
        double adj = values[i] * mul1 * 256.0 + err;
        long long v0 = std::llrint(adj);
        err = adj - static_cast<double>(v0);
        res[i] = static_cast<int>(v0);
        res[n - 1 - i] = static_cast<int>(v0);
        total += v0;
    }
    res[n2] = static_cast<int>(256 - 2 * total);
    return res;
}

/** OpenCV initInterTab2D(fixpt): INTER_LINEAR (ksize 2) or INTER_CUBIC (ksize 4) short tables. */
std::vector<int16_t> interTab(bool cubic) {
    const int ksize = cubic ? 4 : 2;
    float tab1[32 * 4];
    const float scale = 1.f / 32;
    for (int i = 0; i < 32; i++) {
        float x = i * scale;
        float* c = tab1 + i * ksize;
        if (!cubic) {
            c[0] = 1.f - x;
            c[1] = x;
        } else {
            const float A = -0.75f;
            c[0] = ((A * (x + 1) - 5 * A) * (x + 1) + 8 * A) * (x + 1) - 4 * A;
            c[1] = ((A + 2) * x - (A + 3)) * x * x + 1;
            c[2] = ((A + 2) * (1 - x) - (A + 3)) * (1 - x) * (1 - x) + 1;
            c[3] = 1.f - c[0] - c[1] - c[2];
        }
    }
    std::vector<int16_t> out(static_cast<size_t>(1024) * ksize * ksize);
    for (int i = 0; i < 32; i++) {
        for (int j = 0; j < 32; j++) {
            int16_t* itab = out.data() + (static_cast<size_t>(i) * 32 + j) * ksize * ksize;
            int isum = 0;
            for (int k1 = 0; k1 < ksize; k1++) {
                float vy = tab1[i * ksize + k1];
                for (int k2 = 0; k2 < ksize; k2++) {
                    float v = vy * tab1[j * ksize + k2];
                    long q = std::lrintf(v * 32768);
                    q = std::min<long>(32767, std::max<long>(-32768, q));
                    itab[k1 * ksize + k2] = static_cast<int16_t>(q);
                    isum += static_cast<int>(q);
                }
            }
            if (isum != 32768) {
                int diff = isum - 32768;
                int ksize2 = ksize / 2, Mk1 = ksize2, Mk2 = ksize2, mk1 = ksize2, mk2 = ksize2;
                for (int k1 = ksize2; k1 < ksize2 + 2; k1++) {
                    for (int k2 = ksize2; k2 < ksize2 + 2; k2++) {
                        if (itab[k1 * ksize + k2] < itab[mk1 * ksize + mk2]) {
                            mk1 = k1, mk2 = k2;
                        } else if (itab[k1 * ksize + k2] > itab[Mk1 * ksize + Mk2]) {
                            Mk1 = k1, Mk2 = k2;
                        }
                    }
                }
                if (diff < 0) {
                    itab[Mk1 * ksize + Mk2] = static_cast<int16_t>(itab[Mk1 * ksize + Mk2] - diff);
                } else {
                    itab[mk1 * ksize + mk2] = static_cast<int16_t>(itab[mk1 * ksize + mk2] - diff);
                }
            }
        }
    }
    return out;
}

const std::vector<int16_t>& interTabCached(bool cubic) {
    static const std::vector<int16_t> lin = interTab(false);
    static const std::vector<int16_t> cub = interTab(true);
    return cubic ? cub : lin;
}

/**
 * GaussianBlur(ksize from sigma, BORDER_REPLICATE) when ksize > 1, warpPerspective with the INVERSE
 * matrix Minv (OpenCV's own invert()), fixed-point bilinear/bicubic, BORDER_REPLICATE, then a
 * quarter-turn rotation written straight into dst.
 */
bool gpuQuadWarp(const uint8_t* src, int srcStride, int sw, int sh, const double* Minv, int outW, int outH,
                 bool cubic, int ksize, double sigma, int rot, uint8_t* dst, size_t dstBytes) {
    Gpu& g = gpu();
    ThreadCl* t = threadCl(g);
    if (!t) return false;
    if (ksize > 31) return false;
    const size_t srcBytes = static_cast<size_t>(srcStride) * sh;
    const size_t px = static_cast<size_t>(sw) * sh;
    std::vector<int> kern = ksize > 1 ? gaussianKernelFixed8(ksize, sigma) : std::vector<int>(1, 256);
    const auto& tab = interTabCached(cubic);
    int bh0 = std::min(16, outH);
    const int bw0 = std::min(1024 / bh0, outW);
    double M[9];
    std::memcpy(M, Minv, sizeof M);
    cl_mem bSrc = slotUpload(g, t, S_SRC, src, srcBytes);
    cl_mem bK = slotUpload(g, t, S_K0, kern.data(), kern.size() * sizeof(int));
    cl_mem bTab = slotUpload(g, t, S_K1, tab.data(), tab.size() * sizeof(int16_t));
    cl_mem bM = slotUpload(g, t, S_K2, M, sizeof M);
    cl_mem bTmp = ksize > 1 ? slotBuffer(g, t, S_T0, px * 4 * sizeof(uint16_t)) : nullptr;
    cl_mem bBlur = ksize > 1 ? slotBuffer(g, t, S_T1, px * 4) : nullptr;
    cl_mem bDst = slotBuffer(g, t, S_DST, dstBytes);
    bool done = false;
    if (bSrc && bK && bTab && bM && bDst && (ksize <= 1 || (bTmp && bBlur))) {
        const size_t local[2] = {16, 16};
        const size_t gs[2] = {(static_cast<size_t>(sw) + 15) / 16 * 16, (static_cast<size_t>(sh) + 15) / 16 * 16};
        bool ok = true;
        cl_mem warpSrc = bSrc;
        int warpStride = srcStride;
        const int ksz = static_cast<int>(kern.size());
        if (ksize > 1) {
            cl_uint a = 0;
            pclSetKernelArg(t->kQGaussH, a++, sizeof(cl_mem), &bSrc);
            pclSetKernelArg(t->kQGaussH, a++, sizeof(int), &srcStride);
            pclSetKernelArg(t->kQGaussH, a++, sizeof(int), &sw);
            pclSetKernelArg(t->kQGaussH, a++, sizeof(int), &sh);
            pclSetKernelArg(t->kQGaussH, a++, sizeof(cl_mem), &bK);
            pclSetKernelArg(t->kQGaussH, a++, sizeof(int), &ksz);
            pclSetKernelArg(t->kQGaussH, a++, sizeof(cl_mem), &bTmp);
            ok = pclEnqueueNDRangeKernel(t->queue, t->kQGaussH, 2, nullptr, gs, local, 0, nullptr, nullptr) == 0;
            a = 0;
            pclSetKernelArg(t->kQGaussV, a++, sizeof(cl_mem), &bTmp);
            pclSetKernelArg(t->kQGaussV, a++, sizeof(int), &sw);
            pclSetKernelArg(t->kQGaussV, a++, sizeof(int), &sh);
            pclSetKernelArg(t->kQGaussV, a++, sizeof(cl_mem), &bK);
            pclSetKernelArg(t->kQGaussV, a++, sizeof(int), &ksz);
            pclSetKernelArg(t->kQGaussV, a++, sizeof(cl_mem), &bBlur);
            ok = ok && pclEnqueueNDRangeKernel(t->queue, t->kQGaussV, 2, nullptr, gs, local, 0, nullptr, nullptr) == 0;
            warpSrc = bBlur;
            warpStride = sw * 4;
        }
        const int cub = cubic ? 1 : 0;
        cl_uint a = 0;
        pclSetKernelArg(t->kQWarp, a++, sizeof(cl_mem), &warpSrc);
        pclSetKernelArg(t->kQWarp, a++, sizeof(int), &warpStride);
        pclSetKernelArg(t->kQWarp, a++, sizeof(int), &sw);
        pclSetKernelArg(t->kQWarp, a++, sizeof(int), &sh);
        pclSetKernelArg(t->kQWarp, a++, sizeof(cl_mem), &bDst);
        pclSetKernelArg(t->kQWarp, a++, sizeof(int), &outW);
        pclSetKernelArg(t->kQWarp, a++, sizeof(int), &outH);
        pclSetKernelArg(t->kQWarp, a++, sizeof(int), &bw0);
        pclSetKernelArg(t->kQWarp, a++, sizeof(int), &rot);
        pclSetKernelArg(t->kQWarp, a++, sizeof(cl_mem), &bM);
        pclSetKernelArg(t->kQWarp, a++, sizeof(int), &cub);
        pclSetKernelArg(t->kQWarp, a++, sizeof(cl_mem), &bTab);
        const size_t go[2] = {(static_cast<size_t>(outW) + 15) / 16 * 16, (static_cast<size_t>(outH) + 15) / 16 * 16};
        ok = ok && pclEnqueueNDRangeKernel(t->queue, t->kQWarp, 2, nullptr, go, local, 0, nullptr, nullptr) == 0;
        ok = ok && readAndWait(t->queue, bDst, dstBytes, dst) == 0;
        done = ok;
    }
    if (!done) pclFinish(t->queue);
    return done;
}

const bool kRegistered = (yaps::desktopToneHook() = &gpuTone, yaps::desktopMeshWarpHook() = &gpuMeshWarp,
                          yaps::desktopMrcMaskHook() = &gpuMrcMask, yaps::desktopWaterFillHook() = &gpuWaterFill,
                          yaps::desktopMrcCommitHook() = &gpuMrcCommit, true);

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL Java_io_github_mathumaker_yaps_desktop_engine_QuadWarpGpu_nativeWarp(
    JNIEnv* env, jclass, jobject srcBmp, jdoubleArray minv, jint outW, jint outH, jboolean cubic, jint ksize,
    jdouble sigma, jint rot, jobject dstBmp) {
    yaps::BitmapGuard src(env, srcBmp);
    yaps::BitmapGuard dst(env, dstBmp);
    if (!src.isValidRgba() || !dst.isValidRgba() || env->GetArrayLength(minv) != 9) return JNI_FALSE;
    const bool quarter = (rot == 90 || rot == 270);
    if (dst.width() != (quarter ? outH : outW) || dst.height() != (quarter ? outW : outH)) return JNI_FALSE;
    if (static_cast<int>(dst.stride()) != dst.width() * 4) return JNI_FALSE;
    double M[9];
    env->GetDoubleArrayRegion(minv, 0, 9, M);
    return gpuQuadWarp(src.rowPtr(0), static_cast<int>(src.stride()), src.width(), src.height(), M, outW, outH,
                       cubic == JNI_TRUE, ksize, sigma, rot, dst.rowPtr(0),
                       static_cast<size_t>(dst.stride()) * dst.height())
               ? JNI_TRUE
               : JNI_FALSE;
}

/** The 8-bit fixed-point Gaussian kernel (units of 1/256) this DLL uses, for tests. */
JNIEXPORT jintArray JNICALL Java_io_github_mathumaker_yaps_desktop_engine_QuadWarpGpu_nativeGaussKernel(
    JNIEnv* env, jclass, jint n, jdouble sigma) {
    std::vector<int> k = gaussianKernelFixed8(n, sigma);
    jintArray arr = env->NewIntArray(static_cast<jsize>(k.size()));
    env->SetIntArrayRegion(arr, 0, static_cast<jsize>(k.size()), reinterpret_cast<const jint*>(k.data()));
    return arr;
}

JNIEXPORT jboolean JNICALL Java_io_github_mathumaker_yaps_desktop_engine_QuadWarpGpu_nativeAvailable(JNIEnv*, jclass) {
    return threadCl(gpu()) ? JNI_TRUE : JNI_FALSE;
}

}  // extern "C"

/* ---- Pinned (page-locked) host memory for the Bitmap stand-in's pixel pool ----
 * NVIDIA copies pageable host memory through a staging buffer at roughly half the PCIe rate; with
 * every page moving ~110 MB to and from the GPU, the copy engine became the shared bottleneck.
 * Mapped CL_MEM_ALLOC_HOST_PTR buffers are page-locked, so clEnqueueRead/WriteBuffer DMA them
 * directly. The Java side (PixelPool) owns their lifetime and frees them explicitly. */
namespace {
std::mutex gPinnedMutex;
std::unordered_map<void*, cl_mem> gPinned;
}

extern "C" {

JNIEXPORT jobject JNICALL Java_io_github_mathumaker_yaps_desktop_engine_NativeMem_nativeAllocPinned(
    JNIEnv* env, jclass, jlong bytes) {
    Gpu& g = gpu();
    ThreadCl* t = threadCl(g);
    if (!t || bytes <= 0) return nullptr;
    cl_int err = 0;
    cl_mem m = pclCreateBuffer(g.ctx, 1u << 4 /* CL_MEM_ALLOC_HOST_PTR */, static_cast<size_t>(bytes), nullptr, &err);
    if (!m || err) return nullptr;
    void* p = pclEnqueueMapBuffer(t->queue, m, CL_TRUE, 1u | 2u /* READ | WRITE */, 0, static_cast<size_t>(bytes), 0,
                                  nullptr, nullptr, &err);
    if (!p || err) {
        pclReleaseMemObject(m);
        return nullptr;
    }
    {
        std::lock_guard<std::mutex> lock(gPinnedMutex);
        gPinned[p] = m;
    }
    return env->NewDirectByteBuffer(p, bytes);
}

JNIEXPORT void JNICALL Java_io_github_mathumaker_yaps_desktop_engine_NativeMem_nativeFreePinned(
    JNIEnv* env, jclass, jobject buf) {
    void* p = env->GetDirectBufferAddress(buf);
    if (!p) return;
    cl_mem m = nullptr;
    {
        std::lock_guard<std::mutex> lock(gPinnedMutex);
        auto it = gPinned.find(p);
        if (it == gPinned.end()) return;
        m = it->second;
        gPinned.erase(it);
    }
    ThreadCl* t = threadCl(gpu());
    if (t) {
        pclEnqueueUnmapMemObject(t->queue, m, p, 0, nullptr, nullptr);
        pclFinish(t->queue);
    }
    pclReleaseMemObject(m);
}

}  // extern "C"
