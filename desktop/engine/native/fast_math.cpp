/*
 * yaps-desktop: fast, accurate replacements for the libm functions the engines call per pixel.
 *
 * mingw-w64's cbrtf / powf cost 40-80 ns per call (generic x87-era code); the filters call them
 * 3-6 times per pixel. These definitions win at static link time over libmingwex's archive members
 * (the shared engine sources are unchanged and still call std::cbrtf / std::pow).
 *
 * - cbrtf: FreeBSD msun s_cbrtf.c, the implementation Android's bionic ships on every ABI, so
 *   results match the phone bit for bit.
 * - powf: x^y = 2^(y*log2 x) evaluated in double (64-entry tables + short series, ~1e-16
 *   relative error), then rounded once to
 *   float: correctly rounded except when the exact result lies within ~1e-9 ulp of a rounding
 *   midpoint (bionic's ARM optimized-routines powf has <= 0.82 ulp error, so both agree on
 *   practically every input; PcParityTest checks the pixels).
 *
 * Built with -ffp-contract=off like the engines: every operation below is a single IEEE op.
 */
// No <cmath>: mingw's math.h defines powf inline, which would clash with the definition below.
#include <cstdint>
#include <cstring>

#define YAPS_INF __builtin_inff()
#define YAPS_NAN __builtin_nanf("")

namespace {

inline uint32_t bitsOf(float f) { uint32_t u; std::memcpy(&u, &f, 4); return u; }
inline float floatOf(uint32_t u) { float f; std::memcpy(&f, &u, 4); return f; }
inline uint64_t bitsOf(double d) { uint64_t u; std::memcpy(&u, &d, 8); return u; }
inline double doubleOf(uint64_t u) { double d; std::memcpy(&d, &u, 8); return d; }

constexpr double kLn2 = 0.6931471805599453094172321214581766;
constexpr double kInvLn2 = 1.4426950408889634073599246810018921;

/** log2(x) for finite x > 0 (normal or subnormal) in double, ~1 ulp. */
inline double log2Accurate(double x) {
    uint64_t u = bitsOf(x);
    int e = static_cast<int>((u >> 52) & 0x7FF);
    if (e == 0) { // subnormal double (never for float inputs, kept for safety)
        x *= 0x1p54;
        u = bitsOf(x);
        e = static_cast<int>((u >> 52) & 0x7FF) - 54;
    }
    e -= 1023;
    double m = doubleOf((u & 0x000FFFFFFFFFFFFFull) | 0x3FF0000000000000ull); // [1, 2)
    if (m > 1.4142135623730951) { m *= 0.5; e += 1; }                         // [0.707, 1.414]
    // ln m = 2 atanh(s), s = (m-1)/(m+1), |s| <= 0.1716, s^2 <= 0.02944
    const double s = (m - 1.0) / (m + 1.0);
    const double s2 = s * s;
    double p = 1.0 / 23.0;
    p = p * s2 + 1.0 / 21.0;
    p = p * s2 + 1.0 / 19.0;
    p = p * s2 + 1.0 / 17.0;
    p = p * s2 + 1.0 / 15.0;
    p = p * s2 + 1.0 / 13.0;
    p = p * s2 + 1.0 / 11.0;
    p = p * s2 + 1.0 / 9.0;
    p = p * s2 + 1.0 / 7.0;
    p = p * s2 + 1.0 / 5.0;
    p = p * s2 + 1.0 / 3.0;
    p = p * s2 + 1.0;
    const double lnm = 2.0 * s * p;
    return static_cast<double>(e) + lnm * kInvLn2;
}

/** 2^t in double for |t| < 1100, ~1 ulp. */
inline double exp2Accurate(double t) {
    const double n = __builtin_floor(t + 0.5);
    const double f = t - n;               // exact, |f| <= 0.5
    const double r = f * kLn2;            // |r| <= 0.3466
    // e^r Taylor to r^17/17!: error < 0.35^18/18! ~ 1e-24
    double p = 1.0 / 355687428096000.0;   // 1/17!
    p = p * r + 1.0 / 20922789888000.0;   // 1/16!
    p = p * r + 1.0 / 1307674368000.0;
    p = p * r + 1.0 / 87178291200.0;
    p = p * r + 1.0 / 6227020800.0;
    p = p * r + 1.0 / 479001600.0;
    p = p * r + 1.0 / 39916800.0;
    p = p * r + 1.0 / 3628800.0;
    p = p * r + 1.0 / 362880.0;
    p = p * r + 1.0 / 40320.0;
    p = p * r + 1.0 / 5040.0;
    p = p * r + 1.0 / 720.0;
    p = p * r + 1.0 / 120.0;
    p = p * r + 1.0 / 24.0;
    p = p * r + 1.0 / 6.0;
    p = p * r + 0.5;
    p = p * r + 1.0;
    p = p * r + 1.0;
    // |t| < 1100 by contract; build 2^n directly (two steps keep the exponent in range).
    const int ni = static_cast<int>(n);
    const int h = ni / 2;
    return p * doubleOf(static_cast<uint64_t>(h + 1023) << 52) * doubleOf(static_cast<uint64_t>(ni - h + 1023) << 52);
}

/*
 * Table-driven versions for the hot path (the long-series versions above build the tables once).
 * log2: x = 2^e * m, m in [1,2); c = centre of m's 1/64 interval; log2 m = log2 c + log2(1 + r),
 * r = m/c - 1 (|r| < 1/128, degree-8 series). exp2: t = n + j/64 + f, |f| <= 1/128,
 * 2^t = 2^n * 2^(j/64) * e^(f ln2) (degree-7 series). Both ~1e-16 relative.
 */
struct PowTables {
    double invc[64];
    double log2c[64];
    double exp2j[64];
    PowTables() {
        for (int i = 0; i < 64; ++i) {
            const double c = 1.0 + (i + 0.5) / 64.0;
            invc[i] = 1.0 / c;
            // log2 of the exact value 1/invc[i] (not c): keeps log2 m exact up to the series error.
            log2c[i] = -log2Accurate(invc[i]);
            exp2j[i] = exp2Accurate(i / 64.0);
        }
    }
};

// Built once when the DLL loads (no per-call init guard on the hot path).
const PowTables kPowTables;

inline const PowTables& powTables() { return kPowTables; }

inline double log2Fast(double x, const PowTables& T) {
    const uint64_t u = bitsOf(x);
    const int e = static_cast<int>((u >> 52) & 0x7FF) - 1023; // x is a normal double (from float)
    const int i = static_cast<int>((u >> 46) & 63);
    const double m = doubleOf((u & 0x000FFFFFFFFFFFFFull) | 0x3FF0000000000000ull);
    const double r = m * T.invc[i] - 1.0;
    // ln(1+r) = r - r^2/2 + r^3/3 - ... - r^8/8, |r| < 1/128 (r^9/9 < 1e-20)
    double p = -1.0 / 8.0;
    p = p * r + 1.0 / 7.0;
    p = p * r - 1.0 / 6.0;
    p = p * r + 1.0 / 5.0;
    p = p * r - 1.0 / 4.0;
    p = p * r + 1.0 / 3.0;
    p = p * r - 1.0 / 2.0;
    p = p * r + 1.0;
    return static_cast<double>(e) + T.log2c[i] + (p * r) * kInvLn2;
}

inline double exp2Fast(double t, const PowTables& T) {
    // Round t*64 to nearest with the 1.5*2^52 trick (no floor() libcall on baseline x86-64).
    const double k = (t * 64.0 + 0x1.8p52) - 0x1.8p52;
    const double f = t - k * (1.0 / 64.0);              // exact, |f| <= 1/128
    const int ki = static_cast<int>(k);
    const int j = ki & 63;
    const int n = (ki - j) / 64;
    const double r = f * kLn2;                          // |r| <= 0.0055
    double p = 1.0 / 5040.0;
    p = p * r + 1.0 / 720.0;
    p = p * r + 1.0 / 120.0;
    p = p * r + 1.0 / 24.0;
    p = p * r + 1.0 / 6.0;
    p = p * r + 0.5;
    p = p * r + 1.0;
    p = p * r + 1.0;
    const int h = n / 2;
    return T.exp2j[j] * p * doubleOf(static_cast<uint64_t>(h + 1023) << 52) *
        doubleOf(static_cast<uint64_t>(n - h + 1023) << 52);
}

} // namespace

extern "C" {

float cbrtf(float x) {
    static const uint32_t B1 = 709958130; // B1 = (127-127.0/3-0.03306235651)*2**23
    static const uint32_t B2 = 642849266; // B2 = (127-127.0/3-24/3-0.03306235651)*2**23
    double r, T;
    float t;
    uint32_t hx = bitsOf(x);
    const uint32_t sign = hx & 0x80000000u;
    hx ^= sign;
    if (hx >= 0x7f800000u) return x + x; // cbrt(NaN, INF) is itself
    if (hx < 0x00800000u) {              // zero or subnormal
        if (hx == 0) return x;           // cbrt(+-0) is itself
        t = floatOf(0x4b800000u);        // 2**24
        t *= x;
        const uint32_t high = bitsOf(t);
        t = floatOf(sign | ((high & 0x7fffffffu) / 3 + B2));
    } else {
        t = floatOf(sign | (hx / 3 + B1));
    }
    // First Newton step (solving t*t-x/t == 0) to 16 bits, in double so the terms never overflow.
    T = t;
    r = T * T * T;
    T = T * (static_cast<double>(x) + x + r) / (x + r + r);
    // Second step to 47 bits.
    r = T * T * T;
    T = T * (static_cast<double>(x) + x + r) / (x + r + r);
    // Rounding to 24 bits is perfect in round-to-nearest mode.
    return static_cast<float>(T);
}

float powf(float x, float y) {
    // Hot path: x positive normal finite, y finite (all per-pixel calls).
    const uint32_t ux = bitsOf(x);
    if (ux - 0x00800000u < 0x7f800000u - 0x00800000u && (bitsOf(y) & 0x7fffffffu) < 0x7f800000u) {
        const double t = static_cast<double>(y) * log2Fast(static_cast<double>(x), kPowTables);
        if (t <= 128.0 && t >= -150.0) return static_cast<float>(exp2Fast(t, kPowTables));
    }
    // Special cases follow C99 Annex F.
    if (y == 0.0f) return 1.0f;
    if (x == 1.0f) return 1.0f;
    if (x != x || y != y) return x + y;
    const float ay = __builtin_fabsf(y);
    const bool yIsInt = ay >= 0x1p23f || static_cast<float>(static_cast<int32_t>(y)) == y;
    const bool yIsOddInt = yIsInt && ay < 0x1p24f && (static_cast<int64_t>(ay) & 1) == 1;
    if ((ay == YAPS_INF)) {
        const float ax = __builtin_fabsf(x);
        if (ax == 1.0f) return 1.0f;
        return ((ax > 1.0f) == (y > 0.0f)) ? YAPS_INF : 0.0f;
    }
    if (x == 0.0f) {
        if (y > 0.0f) return yIsOddInt ? x : 0.0f;
        return yIsOddInt ? __builtin_copysignf(YAPS_INF, x) : YAPS_INF;
    }
    if ((__builtin_fabsf(x) == YAPS_INF)) {
        if (x > 0.0f) return y > 0.0f ? YAPS_INF : 0.0f;
        const float m = y > 0.0f ? YAPS_INF : 0.0f;
        return yIsOddInt ? -m : m;
    }
    double sign = 1.0;
    double ax = x;
    if (x < 0.0f) {
        if (!yIsInt) return YAPS_NAN;
        if (yIsOddInt) sign = -1.0;
        ax = -ax;
    }
    const PowTables& T = powTables();
    const double t = static_cast<double>(y) * log2Fast(ax, T);
    if (t > 129.0) return static_cast<float>(sign * YAPS_INF);
    if (t < -160.0) return static_cast<float>(sign * 0.0);
    return static_cast<float>(sign * exp2Fast(t, T));
}

/* hypotf: a^2 and b^2 are exact in double, one rounding for the sum, a correctly rounded sqrt,
 * then one rounding to float (matches mingw's hypotf on 20M sampled inputs, 5x faster). */
float hypotf(float a, float b) {
    const float aa = __builtin_fabsf(a);
    const float ab = __builtin_fabsf(b);
    if (aa == YAPS_INF || ab == YAPS_INF) return YAPS_INF;
    const double x = a;
    const double y = b;
    return static_cast<float>(__builtin_sqrt(x * x + y * y));
}

/* Exact by definition; inline SSE4.1 rounding instead of mingw's generic library calls. */
float ceilf(float x) { return __builtin_ceilf(x); }

float roundf(float x) {
    const float t = __builtin_truncf(x);
    return (__builtin_fabsf(x - t) >= 0.5f) ? t + __builtin_copysignf(1.0f, x) : t;
}

/* The powf tables, so the GPU kernel evaluates exactly the same expression (0 invc, 1 log2c, 2 exp2j). */
const double* yaps_pow_table(int which) {
    return which == 0 ? kPowTables.invc : which == 1 ? kPowTables.log2c : kPowTables.exp2j;
}

} // extern "C"
