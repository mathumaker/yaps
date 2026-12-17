/*
 * YAPS Native CV Core — JNI Entry Points for io.github.mathumaker.yaps.core.cv.NativeCvBridge (Apache-2.0)
 */
#include <jni.h>
#include <vector>

#include "ccitt_mrc_engine.h"
#include "content_isolation_engine.h"
#include "inpaint_filter_engine.h"
#include "line_snap_engine.h"
#include "mesh_warp_engine.h"
#include "native_common.h"
#include "text_unskew_engine.h"

using namespace yaps;

extern "C" {

JNIEXPORT jfloatArray JNICALL
Java_io_github_mathumaker_yaps_core_cv_NativeCvBridge_nativeExtractSnapLines(
    JNIEnv* env,
    jobject /* thiz */,
    jobject bitmap,
    jint workMaxDim,
    jfloat minLengthRatio
) {
    BitmapGuard bmp(env, bitmap);
    std::vector<float> segs = extractSnapLines(bmp, workMaxDim, minLengthRatio);
    jfloatArray out = env->NewFloatArray(static_cast<jsize>(segs.size()));
    if (out && !segs.empty()) {
        env->SetFloatArrayRegion(out, 0, static_cast<jsize>(segs.size()), segs.data());
    }
    return out;
}

JNIEXPORT jfloatArray JNICALL
Java_io_github_mathumaker_yaps_core_cv_NativeCvBridge_nativeExtractGradientField(
    JNIEnv* env,
    jobject /* thiz */,
    jobject bitmap,
    jint fieldMaxDim,
    jintArray outDims
) {
    BitmapGuard bmp(env, bitmap);
    int w = 0, h = 0;
    std::vector<float> field = extractGradientField(bmp, fieldMaxDim, w, h);
    if (outDims && env->GetArrayLength(outDims) >= 2) {
        jint dims[2] = {w, h};
        env->SetIntArrayRegion(outDims, 0, 2, dims);
    }
    jfloatArray out = env->NewFloatArray(static_cast<jsize>(field.size()));
    if (out && !field.empty()) {
        env->SetFloatArrayRegion(out, 0, static_cast<jsize>(field.size()), field.data());
    }
    return out;
}

JNIEXPORT jfloatArray JNICALL
Java_io_github_mathumaker_yaps_core_cv_NativeCvBridge_nativeRefineEdgeSnap(
    JNIEnv* env,
    jobject /* thiz */,
    jobject bitmap,
    jfloatArray quadNorm,
    jfloat searchBandRatio,
    jint samplesPerEdge
) {
    std::array<float, 8> q{0.0f, 0.0f, 1.0f, 0.0f, 1.0f, 1.0f, 0.0f, 1.0f};
    if (quadNorm && env->GetArrayLength(quadNorm) >= 8) {
        env->GetFloatArrayRegion(quadNorm, 0, 8, q.data());
    }
    BitmapGuard bmp(env, bitmap);
    std::array<float, 8> refined = refineEdgeSnap(bmp, q, searchBandRatio, samplesPerEdge);
    jfloatArray out = env->NewFloatArray(8);
    if (out) {
        env->SetFloatArrayRegion(out, 0, 8, refined.data());
    }
    return out;
}

JNIEXPORT jfloatArray JNICALL
Java_io_github_mathumaker_yaps_core_cv_NativeCvBridge_nativeAnalyzeTextUnskew(
    JNIEnv* env,
    jobject /* thiz */,
    jobject bitmap,
    jfloat focalLengthPx
) {
    BitmapGuard bmp(env, bitmap);
    std::array<float, kUnskewResultSize> res = analyzeTextUnskew(bmp, focalLengthPx);
    jfloatArray out = env->NewFloatArray(kUnskewResultSize);
    if (out) {
        env->SetFloatArrayRegion(out, 0, kUnskewResultSize, res.data());
    }
    return out;
}

JNIEXPORT jfloatArray JNICALL
Java_io_github_mathumaker_yaps_core_cv_NativeCvBridge_nativeAnalyzeCurvedDewarp(
    JNIEnv* env,
    jobject /* thiz */,
    jobject bitmap,
    jint cols,
    jint rows
) {
    BitmapGuard bmp(env, bitmap);
    std::vector<float> res = analyzeCurvedDewarp(bmp, cols, rows);
    jfloatArray out = env->NewFloatArray(static_cast<jsize>(res.size()));
    if (out && !res.empty()) {
        env->SetFloatArrayRegion(out, 0, static_cast<jsize>(res.size()), res.data());
    }
    return out;
}

JNIEXPORT jboolean JNICALL
Java_io_github_mathumaker_yaps_core_cv_NativeCvBridge_nativeWarpBitmapWithMesh(
    JNIEnv* env,
    jobject /* thiz */,
    jobject srcBitmap,
    jobject dstBitmap,
    jint cols,
    jint rows,
    jfloatArray pointsInterleaved,
    jfloat u0,
    jfloat v0,
    jfloat u1,
    jfloat v1,
    jfloat topBendX,
    jfloat topBendY,
    jfloat bottomBendX,
    jfloat bottomBendY,
    jfloat leftBendX,
    jfloat leftBendY,
    jfloat rightBendX,
    jfloat rightBendY,
    jfloat linearScale
) {
    if (!pointsInterleaved || cols < 2 || rows < 2) return JNI_FALSE;
    const jsize expected = static_cast<jsize>(cols * rows * 2);
    if (env->GetArrayLength(pointsInterleaved) < expected) return JNI_FALSE;

    jfloat* pts = env->GetFloatArrayElements(pointsInterleaved, nullptr);
    if (!pts) return JNI_FALSE;

    BitmapGuard src(env, srcBitmap);
    BitmapGuard dst(env, dstBitmap);
    bool ok = warpBitmapWithMeshExact(
        src,
        dst,
        cols,
        rows,
        pts,
        u0,
        v0,
        u1,
        v1,
        topBendX,
        topBendY,
        bottomBendX,
        bottomBendY,
        leftBendX,
        leftBendY,
        rightBendX,
        rightBendY,
        linearScale
    );
    env->ReleaseFloatArrayElements(pointsInterleaved, pts, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_io_github_mathumaker_yaps_core_cv_NativeCvBridge_nativeDetectFingers(
    JNIEnv* env,
    jobject /* thiz */,
    jobject bitmap,
    jobject outMaskBitmap,
    jintArray outStats
) {
    BitmapGuard bmp(env, bitmap);
    BitmapGuard maskBmp(env, outMaskBitmap);
    int regionCount = 0;
    int overlapsText = 0;
    bool ok = detectFingers(bmp, maskBmp, regionCount, overlapsText);
    if (outStats && env->GetArrayLength(outStats) >= 2) {
        jint stats[2] = {regionCount, overlapsText};
        env->SetIntArrayRegion(outStats, 0, 2, stats);
    }
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_io_github_mathumaker_yaps_core_cv_NativeCvBridge_nativeDetectFingersWithContext(
    JNIEnv* env,
    jobject /* thiz */,
    jobject paddedBitmap,
    jint innerX,
    jint innerY,
    jint innerW,
    jint innerH,
    jobject outMaskBitmap,
    jintArray outStats
) {
    BitmapGuard bmp(env, paddedBitmap);
    BitmapGuard maskBmp(env, outMaskBitmap);
    int regionCount = 0;
    int overlapsText = 0;
    bool ok = detectFingersWithContext(
        bmp,
        static_cast<int>(innerX),
        static_cast<int>(innerY),
        static_cast<int>(innerW),
        static_cast<int>(innerH),
        maskBmp,
        regionCount,
        overlapsText
    );
    if (outStats && env->GetArrayLength(outStats) >= 2) {
        jint stats[2] = {regionCount, overlapsText};
        env->SetIntArrayRegion(outStats, 0, 2, stats);
    }
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_io_github_mathumaker_yaps_core_cv_NativeCvBridge_nativeIsolateContent(
    JNIEnv* env,
    jobject /* thiz */,
    jobject bitmap,
    jobject outMaskBitmap,
    jintArray outStats
) {
    BitmapGuard bmp(env, bitmap);
    BitmapGuard maskBmp(env, outMaskBitmap);
    int stats[3] = {0, 0, 0};
    bool ok = isolatePageContent(bmp, maskBmp, stats);
    if (outStats && env->GetArrayLength(outStats) >= 3) {
        jint js[3] = {stats[0], stats[1], stats[2]};
        env->SetIntArrayRegion(outStats, 0, 3, js);
    }
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_io_github_mathumaker_yaps_core_cv_NativeCvBridge_nativeInpaintFingerRoi(
    JNIEnv* env,
    jobject /* thiz */,
    jobject bitmap,
    jobject maskBitmap,
    jint methodOrdinal
) {
    BitmapGuard bmp(env, bitmap);
    BitmapGuard maskBmp(env, maskBitmap);
    bool ok = inpaintFingerRoi(bmp, maskBmp, methodOrdinal);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_io_github_mathumaker_yaps_core_cv_NativeCvBridge_nativeApplyFilter(
    JNIEnv* env,
    jobject /* thiz */,
    jobject srcBitmap,
    jobject dstBitmap,
    jint filterOrdinal,
    jfloat intensity,
    jfloat contrast,
    jfloat brightness,
    jboolean deshadowEnabled
) {
    BitmapGuard src(env, srcBitmap);
    BitmapGuard dst(env, dstBitmap);
    bool ok = applyDocumentFilter(
        src,
        dst,
        filterOrdinal,
        intensity,
        contrast,
        brightness,
        deshadowEnabled == JNI_TRUE
    );
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jbyteArray JNICALL
Java_io_github_mathumaker_yaps_core_cv_NativeCvBridge_nativeEncodeCcittGroup4(
    JNIEnv* env,
    jobject /* thiz */,
    jbyteArray packed1BitMask,
    jint width,
    jint height,
    jboolean emitEofb
) {
    if (!packed1BitMask) return env->NewByteArray(0);
    jsize len = env->GetArrayLength(packed1BitMask);
    jbyte* raw = env->GetByteArrayElements(packed1BitMask, nullptr);
    if (!raw) return env->NewByteArray(0);

    std::vector<uint8_t> encoded = encodeCcittGroup4(
        reinterpret_cast<const uint8_t*>(raw),
        static_cast<size_t>(len),
        width,
        height,
        emitEofb == JNI_TRUE
    );
    env->ReleaseByteArrayElements(packed1BitMask, raw, JNI_ABORT);

    jbyteArray out = env->NewByteArray(static_cast<jsize>(encoded.size()));
    if (out && !encoded.empty()) {
        env->SetByteArrayRegion(
            out, 0, static_cast<jsize>(encoded.size()),
            reinterpret_cast<const jbyte*>(encoded.data())
        );
    }
    return out;
}

JNIEXPORT jboolean JNICALL
Java_io_github_mathumaker_yaps_core_cv_NativeCvBridge_nativeSegmentMrc3Layer(
    JNIEnv* env,
    jobject /* thiz */,
    jobject bitmap,
    jbyteArray outMaskPacked,
    jobject outBgBitmap,
    jobject outFgBitmap,
    jintArray outStats
) {
    if (!outMaskPacked) return JNI_FALSE;
    BitmapGuard src(env, bitmap);
    BitmapGuard bg(env, outBgBitmap);
    BitmapGuard fg(env, outFgBitmap);

    jsize cap = env->GetArrayLength(outMaskPacked);
    std::vector<uint8_t> maskBuf(static_cast<size_t>(cap), 0);
    MrcStats stats{};
    bool ok = segmentMrc3Layer(src, maskBuf.data(), maskBuf.size(), bg, fg, stats);
    if (ok && cap > 0) {
        env->SetByteArrayRegion(
            outMaskPacked, 0, cap,
            reinterpret_cast<const jbyte*>(maskBuf.data())
        );
    }
    if (outStats && env->GetArrayLength(outStats) >= 4) {
        jint s[4] = {
            stats.inkPixelCount,
            stats.isMonochromeInk,
            stats.photoAreaPercent,
            stats.meanInkRgb
        };
        env->SetIntArrayRegion(outStats, 0, 4, s);
    }
    return ok ? JNI_TRUE : JNI_FALSE;
}

} // extern "C"
