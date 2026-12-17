// PC-only JPEG decode/encode through libjpeg-turbo's TurboJPEG API. Normally linked statically
// (YAPS_TURBOJPEG_STATIC: libjpeg-turbo 3.1.2 built with NASM SIMD, see build-libjpeg-turbo.ps1);
// otherwise loaded at runtime (turbojpeg.dll next to yaps_native.dll, or the path in
// YAPS_TURBOJPEG). YAPS_TURBOJPEG=0 disables both. OpenCV's bundled libjpeg-turbo (openpnp 4.9)
// is built WITHOUT SIMD (~110 ms for a 12.6 MP page); the SIMD build decodes the same pixels about
// 3x faster: libjpeg-turbo's SIMD islow IDCT, h2v2 fancy upsampling and YCbCr->RGB are bit-exact
// with its C code, which is what Android's BitmapFactory / BitmapRegionDecoder run (proven by
// PcMatrixTest / PcParityTest). Output goes straight to RGBA in the bitmap buffer (no BGR pass).
#include <jni.h>
#include <windows.h>

#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#if defined(YAPS_TURBOJPEG_STATIC)
// libturbojpeg.a (plain C ABI, no DLL decoration in a static build).
extern "C" {
void* tjInitDecompress(void);
int tjDecompressHeader3(void*, const unsigned char*, unsigned long, int*, int*, int*, int*);
int tjDecompress2(void*, const unsigned char*, unsigned long, unsigned char*, int, int, int, int, int);
int tjDestroy(void*);
void* tjInitCompress(void);
unsigned long tjBufSize(int, int, int);
int tjCompress2(void*, const unsigned char*, int, int, int, int, unsigned char**, unsigned long*, int, int, int);
}
#endif

namespace {

using tjhandle = void*;
using InitDecompressFn = tjhandle (*)();
using DecompressHeader3Fn = int (*)(tjhandle, const unsigned char*, unsigned long, int*, int*, int*, int*);
using Decompress2Fn = int (*)(tjhandle, const unsigned char*, unsigned long, unsigned char*, int, int, int, int, int);
using DestroyFn = int (*)(tjhandle);
using InitCompressFn = tjhandle (*)();
using BufSizeFn = unsigned long (*)(int, int, int);
using Compress2Fn = int (*)(tjhandle, const unsigned char*, int, int, int, int, unsigned char**, unsigned long*, int, int, int);

constexpr int kTjpfRgba = 7;  // TJPF_RGBA
constexpr int kTjFlags = 0;   // accurate (islow) DCT + fancy upsampling: libjpeg's defaults, like Android
constexpr int kTjSamp420 = 2;           // TJSAMP_420
constexpr int kTjFlagNoRealloc = 1024;  // TJFLAG_NOREALLOC
constexpr int kTjFlagAccurateDct = 4096; // TJFLAG_ACCURATEDCT: islow FDCT (TurboJPEG's encoder default is ifast)

struct Tj {
    InitDecompressFn init = nullptr;
    DecompressHeader3Fn header = nullptr;
    Decompress2Fn decompress = nullptr;
    DestroyFn destroy = nullptr;
    InitCompressFn initCompress = nullptr;
    BufSizeFn bufSize = nullptr;
    Compress2Fn compress = nullptr;
    bool ok = false;
    bool encodeOk = false;
};

HMODULE loadTurboJpeg() {
    char env[MAX_PATH * 2];
    DWORD n = GetEnvironmentVariableA("YAPS_TURBOJPEG", env, sizeof(env));
    if (n > 0 && n < sizeof(env)) {
        if (std::strcmp(env, "0") == 0) return nullptr;  // explicit opt-out
        if (HMODULE h = LoadLibraryA(env)) return h;
    }
    // turbojpeg.dll next to yaps_native.dll
    HMODULE self = nullptr;
    if (GetModuleHandleExA(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                           reinterpret_cast<LPCSTR>(&loadTurboJpeg), &self)) {
        char path[MAX_PATH * 2];
        DWORD len = GetModuleFileNameA(self, path, sizeof(path));
        if (len > 0 && len < sizeof(path)) {
            std::string dir(path, len);
            size_t slash = dir.find_last_of("\\/");
            if (slash != std::string::npos) {
                std::string candidate = dir.substr(0, slash + 1) + "turbojpeg.dll";
                if (HMODULE h = LoadLibraryExA(candidate.c_str(), nullptr, LOAD_WITH_ALTERED_SEARCH_PATH)) return h;
            }
        }
    }
    return nullptr;
}

const Tj& tj() {
    static Tj t;
    static std::once_flag once;
    std::call_once(once, [] {
#if defined(YAPS_TURBOJPEG_STATIC)
        char env[8];
        DWORD n = GetEnvironmentVariableA("YAPS_TURBOJPEG", env, sizeof(env));
        if (!(n > 0 && n < sizeof(env) && std::strcmp(env, "0") == 0)) {
            t.init = &tjInitDecompress;
            t.header = &tjDecompressHeader3;
            t.decompress = &tjDecompress2;
            t.destroy = &tjDestroy;
            t.initCompress = &tjInitCompress;
            t.bufSize = &tjBufSize;
            t.compress = &tjCompress2;
            t.ok = t.encodeOk = true;
        }
        return;
#endif
        HMODULE h = loadTurboJpeg();
        if (!h) return;
        t.init = reinterpret_cast<InitDecompressFn>(GetProcAddress(h, "tjInitDecompress"));
        t.header = reinterpret_cast<DecompressHeader3Fn>(GetProcAddress(h, "tjDecompressHeader3"));
        t.decompress = reinterpret_cast<Decompress2Fn>(GetProcAddress(h, "tjDecompress2"));
        t.destroy = reinterpret_cast<DestroyFn>(GetProcAddress(h, "tjDestroy"));
        t.ok = t.init && t.header && t.decompress && t.destroy;
        t.initCompress = reinterpret_cast<InitCompressFn>(GetProcAddress(h, "tjInitCompress"));
        t.bufSize = reinterpret_cast<BufSizeFn>(GetProcAddress(h, "tjBufSize"));
        t.compress = reinterpret_cast<Compress2Fn>(GetProcAddress(h, "tjCompress2"));
        t.encodeOk = t.destroy && t.initCompress && t.bufSize && t.compress;
    });
    return t;
}

struct Handle {
    tjhandle h = nullptr;
    ~Handle() {
        if (h) tj().destroy(h);
    }
};

tjhandle threadHandle() {
    thread_local Handle handle;
    if (!handle.h) handle.h = tj().init();
    return handle.h;
}

tjhandle threadCompressHandle() {
    thread_local Handle handle;
    if (!handle.h) handle.h = tj().initCompress();
    return handle.h;
}

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL Java_io_github_mathumaker_yaps_desktop_engine_TurboJpeg_nativeAvailable(JNIEnv*, jclass) {
    return tj().ok ? JNI_TRUE : JNI_FALSE;
}

/** Writes {width, height} of the full-size image into outWh. */
JNIEXPORT jboolean JNICALL Java_io_github_mathumaker_yaps_desktop_engine_TurboJpeg_nativeHeader(
    JNIEnv* env, jclass, jbyteArray src, jint len, jintArray outWh) {
    if (!tj().ok) return JNI_FALSE;
    tjhandle h = threadHandle();
    if (!h) return JNI_FALSE;
    int w = 0, hgt = 0, ss = 0, cs = 0;
    auto* bytes = static_cast<unsigned char*>(env->GetPrimitiveArrayCritical(src, nullptr));
    if (!bytes) return JNI_FALSE;
    int rc = tj().header(h, bytes, static_cast<unsigned long>(len), &w, &hgt, &ss, &cs);
    env->ReleasePrimitiveArrayCritical(src, bytes, JNI_ABORT);
    if (rc != 0 || w <= 0 || hgt <= 0) return JNI_FALSE;
    jint wh[2] = {w, hgt};
    env->SetIntArrayRegion(outWh, 0, 2, wh);
    return JNI_TRUE;
}

/**
 * Decodes at 1/[scaleDenom] (libjpeg scaled IDCT, = Android inSampleSize) and copies the
 * [x0, y0, w, h] window of the scaled image into the RGBA direct buffer [dst] (row stride
 * [dstStride]). Returns 0 on success.
 */
JNIEXPORT jint JNICALL Java_io_github_mathumaker_yaps_desktop_engine_TurboJpeg_nativeDecode(
    JNIEnv* env, jclass, jbyteArray src, jint len, jint scaledW, jint scaledH, jint x0, jint y0, jint w, jint h,
    jobject dst, jint dstStride) {
    if (!tj().ok) return -1;
    tjhandle handle = threadHandle();
    if (!handle) return -2;
    auto* out = static_cast<uint8_t*>(env->GetDirectBufferAddress(dst));
    if (!out || x0 < 0 || y0 < 0 || w <= 0 || h <= 0 || x0 + w > scaledW || y0 + h > scaledH) return -3;

    const bool whole = (x0 == 0 && y0 == 0 && w == scaledW && h == scaledH);
    // Region decodes go through a per-thread scratch image that is reused across pages (a fresh
    // 50 MB allocation per page costs ~10 ms of page faults).
    thread_local std::vector<uint8_t> tmp;
    uint8_t* target = out;
    int pitch = dstStride;
    if (!whole) {
        const size_t need = static_cast<size_t>(scaledW) * scaledH * 4;
        if (tmp.size() < need) tmp.resize(need);
        target = tmp.data();
        pitch = scaledW * 4;
    }
    auto* bytes = static_cast<unsigned char*>(env->GetPrimitiveArrayCritical(src, nullptr));
    if (!bytes) return -4;
    // The requested size picks the scaling factor exactly like OpenCV's IMREAD_REDUCED_* (scale_denom).
    int rc = tj().decompress(handle, bytes, static_cast<unsigned long>(len), target, scaledW, pitch, scaledH,
                             kTjpfRgba, kTjFlags);
    env->ReleasePrimitiveArrayCritical(src, bytes, JNI_ABORT);
    if (rc != 0) return -5;
    if (!whole) {
        for (int y = 0; y < h; ++y) {
            std::memcpy(out + static_cast<size_t>(y) * dstStride,
                        tmp.data() + (static_cast<size_t>(y0 + y) * scaledW + x0) * 4,
                        static_cast<size_t>(w) * 4);
        }
    }
    return 0;
}

JNIEXPORT jboolean JNICALL Java_io_github_mathumaker_yaps_desktop_engine_TurboJpeg_nativeEncodeAvailable(JNIEnv*, jclass) {
    return tj().encodeOk ? JNI_TRUE : JNI_FALSE;
}

/**
 * Baseline JPEG of the RGBA buffer [src] (alpha ignored): 4:2:0, IJG quality tables, islow FDCT,
 * standard Huffman tables, JFIF header: the same stream libjpeg(-turbo) writes with its defaults
 * (what OpenCV imencode produced before). Returns null on failure.
 */
JNIEXPORT jbyteArray JNICALL Java_io_github_mathumaker_yaps_desktop_engine_TurboJpeg_nativeEncode(
    JNIEnv* env, jclass, jobject src, jint w, jint h, jint stride, jint quality) {
    if (!tj().encodeOk || w <= 0 || h <= 0) return nullptr;
    tjhandle handle = threadCompressHandle();
    auto* pixels = static_cast<const uint8_t*>(env->GetDirectBufferAddress(src));
    if (!handle || !pixels) return nullptr;
    thread_local std::vector<uint8_t> out;
    unsigned long cap = tj().bufSize(w, h, kTjSamp420);
    if (cap == 0 || cap == static_cast<unsigned long>(-1)) return nullptr;
    if (out.size() < cap) out.resize(cap);
    unsigned char* buf = out.data();
    unsigned long size = cap;
    int rc = tj().compress(handle, pixels, w, stride, h, kTjpfRgba, &buf, &size, kTjSamp420, quality,
                           kTjFlagNoRealloc | kTjFlagAccurateDct);
    if (rc != 0 || buf != out.data() || size == 0) return nullptr;
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(size));
    if (!arr) return nullptr;
    env->SetByteArrayRegion(arr, 0, static_cast<jsize>(size), reinterpret_cast<const jbyte*>(buf));
    return arr;
}

}  // extern "C"

extern "C" JNIEXPORT void JNICALL Java_io_github_mathumaker_yaps_desktop_engine_NativeMem_nativeZero(
    JNIEnv* env, jclass, jobject buf, jlong bytes) {
    void* p = env->GetDirectBufferAddress(buf);
    jlong cap = env->GetDirectBufferCapacity(buf);
    if (p && bytes > 0 && bytes <= cap) std::memset(p, 0, static_cast<size_t>(bytes));
}
