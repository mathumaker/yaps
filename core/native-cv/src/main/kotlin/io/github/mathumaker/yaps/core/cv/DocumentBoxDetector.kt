/*
 * YAPS — 2-Stage Multi-Candidate Smart Document Box Detector (Apache-2.0)
 *
 * Stage 1: Fast real-time preview outline (<12 ms) feeding OneEuroCornerSmoother.
 * Stage 2: 3-Stream Multi-Candidate Smart Boxer:
 *   - Stream A: Multi-channel OpenCV Lab / RGB / Luv with text-suppression closing
 *   - Stream B: Native EDLines structural line-pair intersection quads
 *   - Stream C: RETR_TREE hierarchical nested inner boxes (receipts, IDs, framed cards)
 *   + High-res opposite-polarity edge-snap refinement
 *   + Sutherland-Hodgman exact convex Polygon-IoU Quad-NMS -> top 4 distinct colored CropCandidates!
 */
package io.github.mathumaker.yaps.core.cv

import android.graphics.Bitmap
import io.github.mathumaker.yaps.core.model.CandidateColorToken
import io.github.mathumaker.yaps.core.model.CandidateSource
import io.github.mathumaker.yaps.core.model.CropCandidate
import io.github.mathumaker.yaps.core.model.NormalizedPoint
import io.github.mathumaker.yaps.core.model.NormalizedQuad
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfInt
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class PreviewDetectionResult(
    val quad: NormalizedQuad?,
    val presenceScore: Float,
)

@Singleton
class DocumentBoxDetector @Inject constructor() {

    private data class ScoredRawQuad(
        val quad: NormalizedQuad,
        val source: CandidateSource,
        val score: Float,
    )

    /**
     * Stage 1: Ultra-fast preview quad detector (~6-12 ms) operating at <= 256px.
     * Hides overlay (returns `quad = null`) when presenceScore < 0.55f or quad area < 8%.
     */
    fun detectFastPreviewQuad(bitmap: Bitmap): PreviewDetectionResult {
        if (!NativeCvBridge.ensureInitialized() || !NativeCvBridge.isOpenCvAvailable) {
            return PreviewDetectionResult(quad = null, presenceScore = 0f)
        }
        val rgba = Mat()
        val gray = Mat()
        try {
            Utils.bitmapToMat(bitmap, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            return detectPreviewFromGrayMat(gray)
        } finally {
            rgba.release()
            gray.release()
        }
    }

    /**
     * Stage 1 fast preview path directly from CameraX YUV_420_888 Y (luma) plane.
     */
    fun detectFastPreviewQuadFromLuma(
        yPlane: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int = width,
    ): PreviewDetectionResult {
        if (width <= 0 || height <= 0 || !NativeCvBridge.ensureInitialized() || !NativeCvBridge.isOpenCvAvailable) {
            return PreviewDetectionResult(quad = null, presenceScore = 0f)
        }
        val gray = Mat(height, width, CvType.CV_8UC1)
        try {
            if (rowStride == width && yPlane.size >= width * height) {
                gray.put(0, 0, yPlane, 0, width * height)
            } else {
                val packed = ByteArray(width * height)
                for (r in 0 until height) {
                    val srcOff = r * rowStride
                    if (srcOff + width <= yPlane.size) {
                        System.arraycopy(yPlane, srcOff, packed, r * width, width)
                    }
                }
                gray.put(0, 0, packed)
            }
            return detectPreviewFromGrayMat(gray)
        } finally {
            gray.release()
        }
    }

    private data class StructuralSeg(
        val x1: Float, val y1: Float, val x2: Float, val y2: Float,
        val tx: Float, val ty: Float,
        val angle: Float, val length: Float, val strength: Float,
        val a: Double, val b: Double, val c: Double,
    )

    private fun detectPreviewFromGrayMat(fullGray: Mat): PreviewDetectionResult {
        val maxDim = max(fullGray.cols(), fullGray.rows())
        val scale = if (maxDim > 300) 300.0 / maxDim else 1.0
        val w = max(48, (fullGray.cols() * scale).roundToInt())
        val h = max(48, (fullGray.rows() * scale).roundToInt())

        val small = Mat()
        val closed = Mat()
        val blurred = Mat()
        val edges = Mat()
        val otsu = Mat()
        val adapt = Mat()
        val gxMat = Mat()
        val gyMat = Mat()
        val linesMat = Mat()
        val closeK = ((0.022f * max(w, h)).roundToInt().coerceIn(5, 9)) or 1
        val closeKernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(closeK.toDouble(), closeK.toDouble()))
        val dilateKernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
        val contours = mutableListOf<MatOfPoint>()
        val hierarchy = Mat()
        val pool = mutableListOf<NormalizedQuad>()
        try {
            Imgproc.resize(fullGray, small, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            Imgproc.morphologyEx(small, closed, Imgproc.MORPH_CLOSE, closeKernel)
            Imgproc.GaussianBlur(closed, blurred, Size(5.0, 5.0), 0.0)

            // Precompute gradients & luma buffer for real-edge scoring
            Imgproc.Scharr(blurred, gxMat, CvType.CV_32F, 1, 0)
            Imgproc.Scharr(blurred, gyMat, CvType.CV_32F, 0, 1)

            // Pass 1: Adaptive Otsu + Canny contours (RETR_LIST finds open-book inner single pages too!)
            val otsuHigh = Imgproc.threshold(blurred, otsu, 0.0, 255.0, Imgproc.THRESH_BINARY or Imgproc.THRESH_OTSU)
            val highT = otsuHigh.coerceIn(40.0, 175.0)
            val lowT = (highT * 0.36).coerceAtLeast(14.0)
            Imgproc.Canny(blurred, edges, lowT, highT)
            Imgproc.dilate(edges, edges, dilateKernel)

            Imgproc.findContours(edges, contours, hierarchy, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
            contours.sortByDescending { Imgproc.contourArea(it) }
            for (c in contours.take(10)) {
                contourToValidQuad(c, w, h, minArea = 0.08f, maxArea = 0.985f, allowMinAreaRect = true)?.let(pool::add)
            }
            for (c in contours) c.release()
            contours.clear()

            // Pass 2: Otsu bright-paper regions (handles closed books & single sheets cleanly)
            Imgproc.findContours(otsu, contours, hierarchy, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
            contours.sortByDescending { Imgproc.contourArea(it) }
            for (c in contours.take(6)) {
                contourToValidQuad(c, w, h, minArea = 0.08f, maxArea = 0.985f, allowMinAreaRect = true)?.let(pool::add)
            }
            for (c in contours) c.release()
            contours.clear()

            // Pass 3: Adaptive Gaussian threshold splits open-book spreads along soft center spine gutter!
            val blockSize = ((min(w, h) / 11) or 1).coerceIn(15, 35)
            Imgproc.adaptiveThreshold(
                blurred,
                adapt,
                255.0,
                Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
                Imgproc.THRESH_BINARY,
                blockSize,
                5.0,
            )
            Imgproc.morphologyEx(adapt, adapt, Imgproc.MORPH_OPEN, dilateKernel)
            Imgproc.findContours(adapt, contours, hierarchy, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE)
            contours.sortByDescending { Imgproc.contourArea(it) }
            for (c in contours.take(8)) {
                contourToValidQuad(c, w, h, minArea = 0.09f, maxArea = 0.96f, allowMinAreaRect = true)?.let(pool::add)
            }

            // Pass 4: Fast HoughLinesP structural quads (excels on close-up open books near frame borders!)
            Imgproc.HoughLinesP(
                edges,
                linesMat,
                1.0,
                PI / 180.0,
                28,
                0.18 * min(w, h),
                0.07 * max(w, h),
            )
            if (linesMat.rows() >= 4) {
                val houghRaw = FloatArray(linesMat.rows() * 7)
                val rowData = IntArray(4)
                var outIdx = 0
                for (r in 0 until linesMat.rows()) {
                    linesMat.get(r, 0, rowData)
                    val x1 = rowData[0].toFloat() / w
                    val y1 = rowData[1].toFloat() / h
                    val x2 = rowData[2].toFloat() / w
                    val y2 = rowData[3].toFloat() / h
                    val len = hypot(x2 - x1, y2 - y1)
                    if (len < 0.14f) continue
                    houghRaw[outIdx] = x1
                    houghRaw[outIdx + 1] = y1
                    houghRaw[outIdx + 2] = x2
                    houghRaw[outIdx + 3] = y2
                    houghRaw[outIdx + 4] = -(y2 - y1) / len
                    houghRaw[outIdx + 5] = (x2 - x1) / len
                    houghRaw[outIdx + 6] = len.coerceIn(0.2f, 1.0f)
                    outIdx += 7
                }
                if (outIdx >= 28) {
                    val segs = parseStructuralSegments(houghRaw.copyOf(outIdx), minLen = 0.14f)
                    pool.addAll(buildStructuralQuadsFromParsed(segs, includeFrameRails = true, maxQuads = 16))
                }
            }

            if (pool.isEmpty()) {
                return PreviewDetectionResult(quad = null, presenceScore = 0f)
            }

            val gxBuf = FloatArray(w * h)
            val gyBuf = FloatArray(w * h)
            gxMat.get(0, 0, gxBuf)
            gyMat.get(0, 0, gyBuf)
            val lBuf = ByteArray(w * h)
            blurred.get(0, 0, lBuf)

            var bestQuad: NormalizedQuad? = null
            var bestScore = 0f

            for (q in pool) {
                val s = scoreCandidateQuad(
                    quad = q,
                    source = CandidateSource.MULTI_CHANNEL_PRIMARY,
                    gx = gxBuf,
                    gy = gyBuf,
                    labL = lBuf,
                    w = w,
                    h = h,
                )
                if (s > bestScore) {
                    bestScore = s
                    bestQuad = q
                }
            }

            return if (bestQuad != null && bestScore >= 0.44f) {
                PreviewDetectionResult(quad = bestQuad, presenceScore = bestScore)
            } else {
                PreviewDetectionResult(quad = null, presenceScore = bestScore)
            }
        } finally {
            small.release()
            closed.release()
            blurred.release()
            edges.release()
            otsu.release()
            adapt.release()
            gxMat.release()
            gyMat.release()
            linesMat.release()
            closeKernel.release()
            dilateKernel.release()
            hierarchy.release()
            for (c in contours) c.release()
        }
    }

    private val pageQuadDetector = PageQuadDetector()

    /**
     * Stage 2: returns up to [maxCandidates] (default 4) distinct colored [CropCandidate]s, best first.
     *
     * Primary path is [PageQuadDetector] (text-suppressed lines + paper-region proposals). When it
     * finds nothing (or OpenCV/JNI is unavailable) the legacy 3-stream boxer runs unchanged.
     */
    fun detectCandidates(
        bitmap: Bitmap,
        maxCandidates: Int = 4,
    ): List<CropCandidate> {
        NativeCvBridge.ensureInitialized()
        if (NativeCvBridge.isOpenCvAvailable) {
            val primary = runCatching { detectWithPageQuadDetector(bitmap, maxCandidates, refineEdges = true) }.getOrNull()
            if (!primary.isNullOrEmpty()) return primary
        }
        return detectCandidatesLegacy(bitmap, maxCandidates)
    }

    /**
     * [PageQuadDetector] candidates only (no legacy fallback); empty when nothing plausible is found.
     */
    fun detectWithPageQuadDetector(
        bitmap: Bitmap,
        maxCandidates: Int = 4,
        refineEdges: Boolean = false,
    ): List<CropCandidate> {
        val rgba = Mat()
        val detections = try {
            Utils.bitmapToMat(bitmap, rgba)
            pageQuadDetector.detect(rgba, maxResults = maxCandidates)
        } finally {
            rgba.release()
        }
        if (detections.isEmpty()) return emptyList()
        val list = detections.map { d ->
            CropCandidate(
                id = "",
                source = if (d.fromRegion) CandidateSource.MULTI_CHANNEL_PRIMARY else CandidateSource.EDLINES_STRUCTURAL,
                colorToken = CandidateColorToken.CANDIDATE_CYAN,
                confidence = d.confidence,
                quad = if (refineEdges && NativeCvBridge.ensureInitialized()) {
                    refineQuadWithNativeEdgeSnap(bitmap, d.quad.canonicalOrdered().clamped())
                } else {
                    d.quad.canonicalOrdered().clamped()
                },
            )
        }.toMutableList()
        if (list.size == 1 && list.size < maxCandidates && list.first().quad.area() < 0.78f &&
            list.none { it.quad.iouWith(NormalizedQuad.FULL_FRAME) > 0.85f }
        ) {
            list.add(fallbackFullFrameCandidate(confidence = 0.30f))
        }
        return list.take(maxCandidates).mapIndexed { index, cand ->
            val label = when {
                index == 0 -> "Document"
                cand.source == CandidateSource.FULL_FRAME -> "Full Page"
                else -> "Region ${index + 1}"
            }
            cand.copy(
                id = "cand_${index + 1}_${cand.source.name.lowercase()}",
                colorToken = CANDIDATE_PALETTE[index % CANDIDATE_PALETTE.size],
                label = label,
            )
        }
    }

    /**
     * Legacy 3-Stream Multi-Candidate Smart Boxing (pre-Wave 8). Kept intact as a fallback and
     * for A/B evaluation in instrumented tests.
     */
    fun detectCandidatesLegacy(
        bitmap: Bitmap,
        maxCandidates: Int = 4,
    ): List<CropCandidate> {
        val nativeReady = NativeCvBridge.ensureInitialized()
        if (!NativeCvBridge.isOpenCvAvailable) {
            return listOf(fallbackFullFrameCandidate())
        }

        val srcRgba = Mat()
        val workRgba = Mat()
        val workRgb = Mat()
        val workLab = Mat()
        val workLuv = Mat()
        val workGray = Mat()
        val gxMat = Mat()
        val gyMat = Mat()

        val rawPool = mutableListOf<ScoredRawQuad>()

        try {
            Utils.bitmapToMat(bitmap, srcRgba)
            val maxDim = max(srcRgba.cols(), srcRgba.rows())
            val scale = if (maxDim > 640) 640.0 / maxDim else 1.0
            val w = max(64, (srcRgba.cols() * scale).roundToInt())
            val h = max(64, (srcRgba.rows() * scale).roundToInt())

            Imgproc.resize(srcRgba, workRgba, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            Imgproc.cvtColor(workRgba, workRgb, Imgproc.COLOR_RGBA2RGB)
            Imgproc.cvtColor(workRgb, workLab, Imgproc.COLOR_RGB2Lab)
            Imgproc.cvtColor(workRgb, workLuv, Imgproc.COLOR_RGB2Luv)
            Imgproc.cvtColor(workRgb, workGray, Imgproc.COLOR_RGB2GRAY)

            // Precompute Scharr gradients on Lab-L for unified scale-invariant quad scoring
            val labChannels = mutableListOf<Mat>()
            Core.split(workLab, labChannels)
            val labL = labChannels[0]
            Imgproc.Scharr(labL, gxMat, CvType.CV_32F, 1, 0)
            Imgproc.Scharr(labL, gyMat, CvType.CV_32F, 0, 1)

            val closeK = ((0.015f * max(w, h)).roundToInt().coerceIn(5, 13)) or 1
            val closeKernel = Imgproc.getStructuringElement(
                Imgproc.MORPH_RECT,
                Size(closeK.toDouble(), closeK.toDouble()),
            )
            val dilateKernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))

            try {
                // --- STREAM A: Multi-channel Lab / RGB / Luv primary quads ---
                val rgbChannels = mutableListOf<Mat>()
                val luvChannels = mutableListOf<Mat>()
                Core.split(workRgb, rgbChannels)
                Core.split(workLuv, luvChannels)
                val channelsToScan = listOf(
                    labChannels[0], labChannels[1], labChannels[2],
                    rgbChannels[0], rgbChannels[1], rgbChannels[2],
                    luvChannels[0], luvChannels[1], luvChannels[2],
                )
                for (ch in channelsToScan) {
                    extractExternalChannelQuads(
                        channel = ch,
                        closeKernel = closeKernel,
                        dilateKernel = dilateKernel,
                        w = w,
                        h = h,
                        out = rawPool,
                    )
                }
                for (m in rgbChannels) m.release()
                for (m in luvChannels) m.release()

                // --- STREAM B: Native EDLines structural line-pair intersection quads ---
                // Shared with MagneticEdgeSnapper so drawn candidate boxes reflect actual snap edges!
                val snapSegs: List<StructuralSeg> = if (nativeReady) {
                    val rawLines = NativeCvBridge.nativeExtractSnapLines(bitmap, 512, 0.07f)
                    parseStructuralSegments(rawLines, minLen = 0.07f)
                } else {
                    emptyList()
                }
                if (snapSegs.isNotEmpty()) {
                    val structuralQuads = buildStructuralQuadsFromParsed(
                        segs = snapSegs,
                        includeFrameRails = false,
                        maxQuads = 40,
                    )
                    for (q in structuralQuads) {
                        rawPool.add(ScoredRawQuad(q, CandidateSource.EDLINES_STRUCTURAL, 0f))
                    }
                }

                // --- STREAM C: Hierarchical RETR_TREE nested inner boxes ---
                extractHierarchicalInnerQuads(
                    labL = labL,
                    workLab = workLab,
                    closeKernel = closeKernel,
                    w = w,
                    h = h,
                    out = rawPool,
                )

                // Combine Edge-Snapping & Box Prediction: snap contour quads onto detected EDLine edges!
                if (snapSegs.isNotEmpty()) {
                    val snappedContourQuads = mutableListOf<ScoredRawQuad>()
                    for (cand in rawPool) {
                        if (cand.source != CandidateSource.EDLINES_STRUCTURAL) {
                            val snapped = snapQuadToSegments(cand.quad, snapSegs)
                            if (snapped != null && snapped.maxCornerDistanceTo(cand.quad) > 0.004f) {
                                snappedContourQuads.add(ScoredRawQuad(snapped, cand.source, 0f))
                            }
                        }
                    }
                    rawPool.addAll(snappedContourQuads)
                }
            } finally {
                closeKernel.release()
                dilateKernel.release()
            }

            // Score every raw candidate with unified scale-invariant scoring S(Q)
            val gxBuf = FloatArray(w * h)
            val gyBuf = FloatArray(w * h)
            gxMat.get(0, 0, gxBuf)
            gyMat.get(0, 0, gyBuf)
            val lBuf = ByteArray(w * h)
            labL.get(0, 0, lBuf)
            for (m in labChannels) m.release()

            val allScored = rawPool.map { cand ->
                val s = scoreCandidateQuad(cand.quad, cand.source, gxBuf, gyBuf, lBuf, w, h)
                cand.copy(score = s)
            }
            val bestRawScore = allScored.maxOfOrNull { it.score } ?: 0f
            // Filter out wild low-confidence boxes so only genuinely edge-verified candidates survive!
            val minKeepScore = max(0.38f, bestRawScore * 0.72f)
            val scored = allScored.filter { it.score >= minKeepScore }

            // Sutherland-Hodgman Polygon-IoU Deduplication (Quad-NMS)
            val preRefine = deduplicateWithQuadNms(
                candidates = scored.map {
                    CropCandidate(
                        id = "",
                        source = it.source,
                        colorToken = CandidateColorToken.CANDIDATE_CYAN,
                        confidence = it.score,
                        quad = it.quad,
                    )
                },
                iouThreshold = 0.82f,
                minCornerDistance = 0.03f,
                maxResults = maxCandidates,
            )

            // High-res opposite-polarity edge-snap micro-refinement on surviving top candidates
            val refinedList = preRefine.map { cand ->
                val finalQuad = if (nativeReady && cand.source != CandidateSource.FULL_FRAME) {
                    refineQuadWithNativeEdgeSnap(bitmap, cand.quad)
                } else {
                    cand.quad
                }
                cand.copy(quad = finalQuad)
            }

            // Second lightweight NMS pass in case two candidates snapped onto the exact same boundary
            val deduped = deduplicateWithQuadNms(
                candidates = refinedList,
                iouThreshold = 0.85f,
                minCornerDistance = 0.025f,
                maxResults = maxCandidates,
            ).toMutableList()

            if (deduped.isEmpty()) {
                deduped.add(fallbackFullFrameCandidate())
            } else if (deduped.size < maxCandidates && deduped.none { it.quad.iouWith(NormalizedQuad.FULL_FRAME) > 0.85f }) {
                // Provide full-frame as an optional lowest-priority fallback only if room & distinct
                if (deduped.first().quad.area() < 0.78f && deduped.size == 1) {
                    deduped.add(fallbackFullFrameCandidate(confidence = 0.30f))
                }
            }

            return deduped.take(maxCandidates).mapIndexed { index, cand ->
                val token = CANDIDATE_PALETTE[index % CANDIDATE_PALETTE.size]
                val label = when {
                    index == 0 -> "Document"
                    cand.source == CandidateSource.HIERARCHICAL_INNER -> "Inner Box"
                    cand.source == CandidateSource.EDLINES_STRUCTURAL -> "Frame"
                    cand.source == CandidateSource.FULL_FRAME -> "Full Page"
                    else -> "Region ${index + 1}"
                }
                cand.copy(
                    id = "cand_${index + 1}_${cand.source.name.lowercase()}",
                    colorToken = token,
                    label = label,
                )
            }
        } finally {
            srcRgba.release()
            workRgba.release()
            workRgb.release()
            workLab.release()
            workLuv.release()
            workGray.release()
            gxMat.release()
            gyMat.release()
        }
    }

    private fun extractExternalChannelQuads(
        channel: Mat,
        closeKernel: Mat,
        dilateKernel: Mat,
        w: Int,
        h: Int,
        out: MutableList<ScoredRawQuad>,
    ) {
        val closed = Mat()
        val blurred = Mat()
        val edges = Mat()
        val otsu = Mat()
        val hierarchy = Mat()
        val contours = mutableListOf<MatOfPoint>()
        try {
            // Morphological closing suppresses interior printed text so page edges stay unbroken
            Imgproc.morphologyEx(channel, closed, Imgproc.MORPH_CLOSE, closeKernel)
            Imgproc.GaussianBlur(closed, blurred, Size(5.0, 5.0), 0.0)

            // Adaptive Canny based on channel Otsu threshold
            val otsuHigh = Imgproc.threshold(blurred, otsu, 0.0, 255.0, Imgproc.THRESH_BINARY or Imgproc.THRESH_OTSU)
            val highT = otsuHigh.coerceIn(45.0, 190.0)
            val lowT = (highT * 0.4).coerceAtLeast(18.0)
            Imgproc.Canny(blurred, edges, lowT, highT)
            Imgproc.dilate(edges, edges, dilateKernel)

            Imgproc.findContours(edges, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            contours.sortByDescending { Imgproc.contourArea(it) }
            for (c in contours.take(6)) {
                val q = contourToValidQuad(c, w, h, minArea = 0.04f, maxArea = 0.98f)
                if (q != null) {
                    out.add(ScoredRawQuad(q, CandidateSource.MULTI_CHANNEL_PRIMARY, 0f))
                }
            }
            for (c in contours) c.release()
            contours.clear()

            // Also scan Otsu binary mask directly (excels on solid bright paper against dark desk!)
            Imgproc.findContours(otsu, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            contours.sortByDescending { Imgproc.contourArea(it) }
            for (c in contours.take(4)) {
                val q = contourToValidQuad(c, w, h, minArea = 0.05f, maxArea = 0.97f)
                if (q != null) {
                    out.add(ScoredRawQuad(q, CandidateSource.MULTI_CHANNEL_PRIMARY, 0f))
                }
            }
        } finally {
            closed.release()
            blurred.release()
            edges.release()
            otsu.release()
            hierarchy.release()
            for (c in contours) c.release()
        }
    }

    private fun extractHierarchicalInnerQuads(
        labL: Mat,
        workLab: Mat,
        closeKernel: Mat,
        w: Int,
        h: Int,
        out: MutableList<ScoredRawQuad>,
    ) {
        val closed = Mat()
        val adapt = Mat()
        val borderMask = Mat()
        val hierarchy = Mat()
        val contours = mutableListOf<MatOfPoint>()
        try {
            Imgproc.morphologyEx(labL, closed, Imgproc.MORPH_CLOSE, closeKernel)
            val blockSize = ((min(w, h) / 14) or 1).coerceIn(15, 51)
            Imgproc.adaptiveThreshold(
                closed,
                adapt,
                255.0,
                Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
                Imgproc.THRESH_BINARY,
                blockSize,
                4.0,
            )

            // RETR_TREE preserves parent -> nested child contour hierarchy (inner receipts, IDs, boxes!)
            Imgproc.findContours(adapt, contours, hierarchy, Imgproc.RETR_TREE, Imgproc.CHAIN_APPROX_SIMPLE)
            if (contours.isNotEmpty() && hierarchy.cols() == contours.size) {
                val hierData = IntArray(contours.size * 4)
                hierarchy.get(0, 0, hierData)
                val imgArea = (w * h).toDouble()

                for (i in contours.indices) {
                    val area = Imgproc.contourArea(contours[i])
                    val areaNorm = (area / imgArea).toFloat()
                    if (areaNorm !in 0.04f..0.95f) continue

                    val parentIdx = hierData[i * 4 + 3]
                    val isNestedInner = if (parentIdx >= 0 && parentIdx < contours.size) {
                        val parentArea = Imgproc.contourArea(contours[parentIdx])
                        parentArea > 1e-3 && (area / parentArea) in 0.12..0.85
                    } else {
                        false
                    }

                    val q = contourToValidQuad(contours[i], w, h, minArea = 0.04f, maxArea = 0.95f) ?: continue
                    val src = if (isNestedInner) CandidateSource.HIERARCHICAL_INNER else CandidateSource.MULTI_CHANNEL_PRIMARY
                    out.add(ScoredRawQuad(q, src, 0f))
                }
            }
            for (c in contours) c.release()
            contours.clear()

            // Border-color-distance mask in Lab (isolates bright/colored document from desk background)
            val borderMean = sampleBorderLabMean(workLab)
            val diff = Mat()
            Core.absdiff(workLab, borderMean, diff)
            val chs = mutableListOf<Mat>()
            Core.split(diff, chs)
            val dist = Mat()
            Core.addWeighted(chs[0], 0.55, chs[1], 0.45, 0.0, dist)
            Core.addWeighted(dist, 1.0, chs[2], 0.45, 0.0, dist)
            Imgproc.threshold(dist, borderMask, 0.0, 255.0, Imgproc.THRESH_BINARY or Imgproc.THRESH_OTSU)
            Imgproc.morphologyEx(borderMask, borderMask, Imgproc.MORPH_CLOSE, closeKernel)
            Imgproc.findContours(borderMask, contours, hierarchy, Imgproc.RETR_TREE, Imgproc.CHAIN_APPROX_SIMPLE)
            contours.sortByDescending { Imgproc.contourArea(it) }
            for (c in contours.take(6)) {
                val q = contourToValidQuad(c, w, h, minArea = 0.05f, maxArea = 0.96f)
                if (q != null) {
                    out.add(ScoredRawQuad(q, CandidateSource.HIERARCHICAL_INNER, 0f))
                }
            }
            diff.release()
            dist.release()
            for (m in chs) m.release()
        } finally {
            closed.release()
            adapt.release()
            borderMask.release()
            hierarchy.release()
            for (c in contours) c.release()
        }
    }

    private fun sampleBorderLabMean(lab: Mat): Scalar {
        val w = lab.cols()
        val h = lab.rows()
        val strip = max(4, min(w, h) / 30)
        val top = Core.mean(lab.submat(0, strip, 0, w))
        val bot = Core.mean(lab.submat(h - strip, h, 0, w))
        val left = Core.mean(lab.submat(0, h, 0, strip))
        val right = Core.mean(lab.submat(0, h, w - strip, w))
        return Scalar(
            (top.`val`[0] + bot.`val`[0] + left.`val`[0] + right.`val`[0]) * 0.25,
            (top.`val`[1] + bot.`val`[1] + left.`val`[1] + right.`val`[1]) * 0.25,
            (top.`val`[2] + bot.`val`[2] + left.`val`[2] + right.`val`[2]) * 0.25,
        )
    }

    private fun parseStructuralSegments(raw: FloatArray, minLen: Float = 0.07f): List<StructuralSeg> {
        val segs = mutableListOf<StructuralSeg>()
        var idx = 0
        while (idx + 6 < raw.size) {
            val x1 = raw[idx]; val y1 = raw[idx + 1]
            val x2 = raw[idx + 2]; val y2 = raw[idx + 3]
            val strength = raw[idx + 6]
            val len = hypot(x2 - x1, y2 - y1)
            if (len >= minLen) {
                val tx = (x2 - x1) / len
                val ty = (y2 - y1) / len
                var ang = atan2((y2 - y1).toDouble(), (x2 - x1).toDouble()).toFloat()
                if (ang < 0f) ang += PI.toFloat()
                val la = (y1 - y2).toDouble()
                val lb = (x2 - x1).toDouble()
                val lc = (x1 * y2 - x2 * y1).toDouble()
                val n = hypot(la, lb).coerceAtLeast(1e-9)
                segs.add(StructuralSeg(x1, y1, x2, y2, tx, ty, ang, len, strength, la / n, lb / n, lc / n))
            }
            idx += 7
        }
        return segs
    }

    private fun segmentOverlapWithEdge(seg: StructuralSeg, a: NormalizedPoint, b: NormalizedPoint): Float {
        val edgeLen = a.distanceTo(b).coerceAtLeast(1e-5f)
        val p1 = (a.x - seg.x1) * seg.tx + (a.y - seg.y1) * seg.ty
        val p2 = (b.x - seg.x1) * seg.tx + (b.y - seg.y1) * seg.ty
        val eMin = min(p1, p2)
        val eMax = max(p1, p2)
        val inter = (min(eMax, seg.length) - max(eMin, 0f)).coerceAtLeast(0f)
        return (inter / edgeLen).coerceIn(0f, 1f)
    }

    private fun intersectStructuralLines(l1: StructuralSeg, l2: StructuralSeg): NormalizedPoint? {
        val det = l1.a * l2.b - l2.a * l1.b
        if (abs(det) < 1e-4) return null
        val x = (l1.b * l2.c - l2.b * l1.c) / det
        val y = (l2.a * l1.c - l1.a * l2.c) / det
        if (x !in -0.03..1.03 || y !in -0.03..1.03) return null
        return NormalizedPoint(x.toFloat().coerceIn(0f, 1f), y.toFloat().coerceIn(0f, 1f))
    }

    private fun buildStructuralQuadsFromParsed(
        segs: List<StructuralSeg>,
        includeFrameRails: Boolean = false,
        maxQuads: Int = 40,
    ): List<NormalizedQuad> {
        if (segs.size < 3) return emptyList()

        // Find dominant orientation via weighted 180-deg orientation histogram
        var cos2 = 0.0
        var sin2 = 0.0
        for (s in segs) {
            val wt = (s.length * s.strength).toDouble()
            cos2 += wt * cos(2.0 * s.angle)
            sin2 += wt * sin(2.0 * s.angle)
        }
        val domAngle = (0.5 * atan2(sin2, cos2)).toFloat().let { if (it < 0f) it + PI.toFloat() else it }

        val groupA = mutableListOf<StructuralSeg>()
        val groupB = mutableListOf<StructuralSeg>()
        val tolRad = (24.0 * PI / 180.0).toFloat()

        fun angDistPi(a: Float, b: Float): Float {
            var d = abs(a - b) % PI.toFloat()
            if (d > PI.toFloat() * 0.5f) d = PI.toFloat() - d
            return d
        }

        val orthoAngle = (domAngle + PI.toFloat() * 0.5f) % PI.toFloat()
        for (s in segs) {
            val dA = angDistPi(s.angle, domAngle)
            val dB = angDistPi(s.angle, orthoAngle)
            if (dA <= tolRad && dA <= dB) groupA.add(s)
            else if (dB <= tolRad) groupB.add(s)
        }

        // Deduplicate closely spaced parallel lines so double edges don't crowd out real page edges
        fun selectDistinct(list: List<StructuralSeg>, limit: Int): MutableList<StructuralSeg> {
            val sorted = list.sortedByDescending { it.length * it.strength }
            val kept = mutableListOf<StructuralSeg>()
            for (cand in sorted) {
                if (kept.size >= limit) break
                val mx = 0.5 * (cand.x1 + cand.x2)
                val my = 0.5 * (cand.y1 + cand.y2)
                val tooClose = kept.any { k ->
                    abs(k.a * mx + k.b * my + k.c) < 0.022 &&
                        angDistPi(k.angle, cand.angle) < (4.0 * PI / 180.0).toFloat()
                }
                if (!tooClose) kept.add(cand)
            }
            return kept
        }

        val topA = selectDistinct(groupA, 10)
        val topB = selectDistinct(groupB, 10)

        if (includeFrameRails) {
            val frameSegs = listOf(
                StructuralSeg(0f, 0f, 1f, 0f, 1f, 0f, 0f, 1f, 0.25f, 0.0, 1.0, 0.0),
                StructuralSeg(0f, 1f, 1f, 1f, 1f, 0f, 0f, 1f, 0.25f, 0.0, 1.0, -1.0),
                StructuralSeg(0f, 0f, 0f, 1f, 0f, 1f, (PI * 0.5).toFloat(), 1f, 0.25f, 1.0, 0.0, 0.0),
                StructuralSeg(1f, 0f, 1f, 1f, 0f, 1f, (PI * 0.5).toFloat(), 1f, 0.25f, 1.0, 0.0, -1.0),
            )
            for (fs in frameSegs) {
                if (angDistPi(fs.angle, domAngle) <= tolRad) topA.add(fs)
                else if (angDistPi(fs.angle, orthoAngle) <= tolRad) topB.add(fs)
            }
        }

        if (topA.size < 2 || topB.size < 2) return emptyList()

        val quads = mutableListOf<Pair<Float, NormalizedQuad>>()
        for (i in 0 until topA.size) {
            for (j in i + 1 until topA.size) {
                val a1 = topA[i]; val a2 = topA[j]
                val mid2X = 0.5 * (a2.x1 + a2.x2)
                val mid2Y = 0.5 * (a2.y1 + a2.y2)
                if (abs(a1.a * mid2X + a1.b * mid2Y + a1.c) < 0.14) continue

                for (k in 0 until topB.size) {
                    for (m in k + 1 until topB.size) {
                        val b1 = topB[k]; val b2 = topB[m]
                        val midB2X = 0.5 * (b2.x1 + b2.x2)
                        val midB2Y = 0.5 * (b2.y1 + b2.y2)
                        if (abs(b1.a * midB2X + b1.b * midB2Y + b1.c) < 0.14) continue

                        val p1 = intersectStructuralLines(a1, b1) ?: continue
                        val p2 = intersectStructuralLines(a1, b2) ?: continue
                        val p3 = intersectStructuralLines(a2, b2) ?: continue
                        val p4 = intersectStructuralLines(a2, b1) ?: continue

                        // CRITICAL: verify each of the 4 quad sides actually overlaps its generating segment!
                        // Eliminates wild infinite-ray intersections from desk pens/clutter outside the page.
                        val ovA1 = segmentOverlapWithEdge(a1, p1, p2)
                        val ovB2 = segmentOverlapWithEdge(b2, p2, p3)
                        val ovA2 = segmentOverlapWithEdge(a2, p3, p4)
                        val ovB1 = segmentOverlapWithEdge(b1, p4, p1)
                        val minOv = minOf(ovA1, ovB2, ovA2, ovB1)
                        val meanOv = (ovA1 + ovB2 + ovA2 + ovB1) * 0.25f
                        if (minOv < 0.22f || meanOv < 0.38f) continue

                        val q = NormalizedQuad(p1, p2, p3, p4).canonicalOrdered().clamped()
                        if (isValidDocumentQuad(q, minArea = 0.05f, maxArea = 0.98f)) {
                            val quality = meanOv * 0.6f + minOv * 0.4f
                            quads.add(quality to q)
                        }
                    }
                }
            }
        }
        return quads.sortedByDescending { it.first }.take(maxQuads).map { it.second }
    }

    /**
     * Snaps each side of a contour-derived quad onto matching EDLine segments (same lines used
     * by MagneticEdgeSnapper) via homogeneous line intersection so predicted boxes match snap edges.
     */
    private fun snapQuadToSegments(
        quad: NormalizedQuad,
        segs: List<StructuralSeg>,
    ): NormalizedQuad? {
        val pts = quad.asList()
        val lines = Array(4) { e ->
            val p0 = pts[e]
            val p1 = pts[(e + 1) % 4]
            val len = p0.distanceTo(p1).coerceAtLeast(1e-5f)
            val tx = (p1.x - p0.x) / len
            val ty = (p1.y - p0.y) / len
            var ang = atan2((p1.y - p0.y).toDouble(), (p1.x - p0.x).toDouble()).toFloat()
            if (ang < 0f) ang += PI.toFloat()
            val la = (p0.y - p1.y).toDouble()
            val lb = (p1.x - p0.x).toDouble()
            val lc = (p0.x * p1.y - p1.x * p0.y).toDouble()
            val n = hypot(la, lb).coerceAtLeast(1e-9)
            StructuralSeg(p0.x, p0.y, p1.x, p1.y, tx, ty, ang, len, 0.5f, la / n, lb / n, lc / n)
        }

        val maxAngRad = (9.0 * PI / 180.0).toFloat()
        var snappedAny = false
        for (e in 0 until 4) {
            val p0 = pts[e]
            val p1 = pts[(e + 1) % 4]
            val midX = 0.5 * (p0.x + p1.x)
            val midY = 0.5 * (p0.y + p1.y)
            val origLine = lines[e]

            var bestSeg: StructuralSeg? = null
            var bestScore = 0f
            for (seg in segs) {
                var dAng = abs(seg.angle - origLine.angle) % PI.toFloat()
                if (dAng > PI.toFloat() * 0.5f) dAng = PI.toFloat() - dAng
                if (dAng > maxAngRad) continue

                val distMid = abs(seg.a * midX + seg.b * midY + seg.c).toFloat()
                if (distMid > 0.038f) continue

                val ov = segmentOverlapWithEdge(seg, p0, p1)
                if (ov < 0.28f) continue

                val sc = seg.strength * ov * (1f - distMid / 0.045f)
                if (sc > bestScore) {
                    bestScore = sc
                    bestSeg = seg
                }
            }
            if (bestSeg != null) {
                lines[e] = bestSeg
                snappedAny = true
            }
        }
        if (!snappedAny) return null

        val c0 = intersectStructuralLines(lines[3], lines[0]) ?: return null
        val c1 = intersectStructuralLines(lines[0], lines[1]) ?: return null
        val c2 = intersectStructuralLines(lines[1], lines[2]) ?: return null
        val c3 = intersectStructuralLines(lines[2], lines[3]) ?: return null
        val snapped = NormalizedQuad(c0, c1, c2, c3).canonicalOrdered().clamped()
        return if (isValidDocumentQuad(snapped, minArea = 0.04f, maxArea = 0.985f)) snapped else null
    }

    private fun contourToValidQuad(
        contour: MatOfPoint,
        w: Int,
        h: Int,
        minArea: Float,
        maxArea: Float,
        allowMinAreaRect: Boolean = false,
    ): NormalizedQuad? {
        val imgArea = (w * h).toDouble()
        val area = Imgproc.contourArea(contour)
        if (area < imgArea * minArea * 0.85 || area > imgArea * maxArea) return null

        val hullIndices = MatOfInt()
        Imgproc.convexHull(contour, hullIndices)
        val pts = contour.toArray()
        val hullArr = hullIndices.toArray()
        hullIndices.release()
        val hullPts = Array(hullArr.size) { pts[hullArr[it]] }

        val curve = MatOfPoint2f(*hullPts)
        val peri = Imgproc.arcLength(curve, true)
        val approx = MatOfPoint2f()
        try {
            for (eps in doubleArrayOf(0.02, 0.03, 0.045, 0.06)) {
                Imgproc.approxPolyDP(curve, approx, eps * peri, true)
                val poly = approx.toArray()
                if (poly.size == 4) {
                    val q = NormalizedQuad(
                        NormalizedPoint((poly[0].x / w).toFloat(), (poly[0].y / h).toFloat()),
                        NormalizedPoint((poly[1].x / w).toFloat(), (poly[1].y / h).toFloat()),
                        NormalizedPoint((poly[2].x / w).toFloat(), (poly[2].y / h).toFloat()),
                        NormalizedPoint((poly[3].x / w).toFloat(), (poly[3].y / h).toFloat()),
                    ).canonicalOrdered().clamped()
                    if (isValidDocumentQuad(q, minArea = minArea, maxArea = maxArea)) {
                        return q
                    }
                }
            }
            if (allowMinAreaRect) {
                val rotRect = Imgproc.minAreaRect(curve)
                val rectArea = rotRect.size.width * rotRect.size.height
                if (rectArea > 1e-3 && (area / rectArea) >= 0.72) {
                    val boxPts = Array(4) { Point() }
                    rotRect.points(boxPts)
                    val q = NormalizedQuad(
                        NormalizedPoint((boxPts[0].x / w).toFloat(), (boxPts[0].y / h).toFloat()),
                        NormalizedPoint((boxPts[1].x / w).toFloat(), (boxPts[1].y / h).toFloat()),
                        NormalizedPoint((boxPts[2].x / w).toFloat(), (boxPts[2].y / h).toFloat()),
                        NormalizedPoint((boxPts[3].x / w).toFloat(), (boxPts[3].y / h).toFloat()),
                    ).canonicalOrdered().clamped()
                    if (isValidDocumentQuad(q, minArea = minArea, maxArea = maxArea)) {
                        return q
                    }
                }
            }
            return null
        } finally {
            curve.release()
            approx.release()
        }
    }

    private fun scoreCandidateQuad(
        quad: NormalizedQuad,
        source: CandidateSource,
        gx: FloatArray,
        gy: FloatArray,
        labL: ByteArray,
        w: Int,
        h: Int,
    ): Float {
        val pts = quad.asList()
        val cx = pts.sumOf { it.x.toDouble() }.toFloat() * 0.25f
        val cy = pts.sumOf { it.y.toDouble() }.toFloat() * 0.25f

        val edgeSupport = FloatArray(4)
        val edgeContrast = FloatArray(4)
        val samples = 28

        for (e in 0 until 4) {
            val a = pts[e]
            val b = pts[(e + 1) % 4]
            val dx = (b.x - a.x) * w
            val dy = (b.y - a.y) * h
            val len = hypot(dx, dy).coerceAtLeast(1f)
            var nx = -dy / len
            var ny = dx / len
            val midX = 0.5f * (a.x + b.x)
            val midY = 0.5f * (a.y + b.y)
            if ((midX - cx) * nx + (midY - cy) * ny < 0f) {
                nx = -nx
                ny = -ny
            }

            var alignedAcc = 0f
            var contrastAcc = 0f
            for (s in 0 until samples) {
                val u = 0.08f + 0.84f * (s.toFloat() / (samples - 1))
                val px = ((a.x + (b.x - a.x) * u) * (w - 1)).roundToInt().coerceIn(1, w - 2)
                val py = ((a.y + (b.y - a.y) * u) * (h - 1)).roundToInt().coerceIn(1, h - 2)

                // Best perpendicular-aligned gradient in +-2px band
                var bestG = 0f
                for (off in -2..2) {
                    val sx = (px + (off * nx).roundToInt()).coerceIn(0, w - 1)
                    val sy = (py + (off * ny).roundToInt()).coerceIn(0, h - 1)
                    val idx = sy * w + sx
                    val gVal = abs(gx[idx] * nx + gy[idx] * ny) / 255f
                    if (gVal > bestG) bestG = gVal
                }
                alignedAcc += min(1f, bestG)

                // Inside vs outside Lab-L margin contrast (6px band)
                val inX = (px - (6f * nx).roundToInt()).coerceIn(0, w - 1)
                val inY = (py - (6f * ny).roundToInt()).coerceIn(0, h - 1)
                val outX = (px + (6f * nx).roundToInt()).coerceIn(0, w - 1)
                val outY = (py + (6f * ny).roundToInt()).coerceIn(0, h - 1)
                val lIn = labL[inY * w + inX].toInt() and 0xFF
                val lOut = labL[outY * w + outX].toInt() and 0xFF
                contrastAcc += (abs(lIn - lOut) / 64f).coerceIn(0f, 1f)
            }
            edgeSupport[e] = alignedAcc / samples
            edgeContrast[e] = contrastAcc / samples
        }

        // Penalize edges artificially glued to the raw image boundary (e.g. desk/fabric running to frame edge)
        var borderEdgeCount = 0
        for (e in 0 until 4) {
            val a = pts[e]
            val b = pts[(e + 1) % 4]
            val onBorder = (a.x <= 0.012f && b.x <= 0.012f) ||
                (a.x >= 0.988f && b.x >= 0.988f) ||
                (a.y <= 0.012f && b.y <= 0.012f) ||
                (a.y >= 0.988f && b.y >= 0.988f)
            if (onBorder) {
                borderEdgeCount++
                edgeSupport[e] *= 0.45f
                edgeContrast[e] *= 0.45f
            }
        }

        // Sample interior brightness consistency (documents are typically brighter & cleaner than desk/clutter)
        var inSum = 0f
        var inSqSum = 0f
        var inCnt = 0
        for (gy in 1..4) {
            val v = gy / 5f
            val lx = pts[0].x + (pts[3].x - pts[0].x) * v
            val ly = pts[0].y + (pts[3].y - pts[0].y) * v
            val rx = pts[1].x + (pts[2].x - pts[1].x) * v
            val ry = pts[1].y + (pts[2].y - pts[1].y) * v
            for (gxIdx in 1..4) {
                val u = gxIdx / 5f
                val sx = ((lx + (rx - lx) * u) * (w - 1)).roundToInt().coerceIn(0, w - 1)
                val sy = ((ly + (ry - ly) * u) * (h - 1)).roundToInt().coerceIn(0, h - 1)
                val lVal = (labL[sy * w + sx].toInt() and 0xFF) / 255f
                inSum += lVal
                inSqSum += lVal * lVal
                inCnt++
            }
        }
        val inMean = if (inCnt > 0) inSum / inCnt else 0.5f
        val inStd = if (inCnt > 0) sqrt(max(0f, inSqSum / inCnt - inMean * inMean)) else 0.25f
        val paperUniformity = (0.55f * ((inMean - 0.25f) / 0.65f).coerceIn(0f, 1f) +
            0.45f * (1f - (inStd / 0.35f).coerceIn(0f, 1f)))

        // 0.55 * mean + 0.45 * min strongly penalizes 3-sided hallucinated boxes!
        val meanEdge = edgeSupport.average().toFloat()
        val minEdge = edgeSupport.minOrNull() ?: 0f
        val eEdge = 0.55f * meanEdge + 0.45f * minEdge

        val eContrast = 0.60f * edgeContrast.average().toFloat() + 0.40f * (edgeContrast.minOrNull() ?: 0f)
        val eGeom = geometryPlausibility(quad)
        val areaNorm = quad.area().coerceIn(0.05f, 0.95f)
        val areaPrior = (sqrt(areaNorm)).coerceIn(0.22f, 1f)
        // Gently prefer full-page sheets over small inner illustrations/frames as #1 while keeping inner frames as #2+
        val smallInnerPenalty = if (areaNorm < 0.20f) (0.20f - areaNorm) * 0.55f else 0f
        val borderPenalty = borderEdgeCount * 0.055f
        val sourceBonus = when (source) {
            CandidateSource.EDLINES_STRUCTURAL -> 0.05f
            CandidateSource.HIERARCHICAL_INNER -> 0.02f
            else -> 0f
        }

        return (0.37f * eEdge + 0.21f * eContrast + 0.17f * eGeom + 0.13f * paperUniformity + 0.12f * areaPrior + sourceBonus - borderPenalty - smallInnerPenalty)
            .coerceIn(0f, 1f)
    }

    private fun refineQuadWithNativeEdgeSnap(bitmap: Bitmap, quad: NormalizedQuad): NormalizedQuad {
        val pts = quad.asList()
        val input = floatArrayOf(
            pts[0].x, pts[0].y,
            pts[1].x, pts[1].y,
            pts[2].x, pts[2].y,
            pts[3].x, pts[3].y,
        )
        val out = NativeCvBridge.nativeRefineEdgeSnap(bitmap, input, 0.025f, 44)
        if (out.size < 8) return quad
        val refined = NormalizedQuad(
            NormalizedPoint(out[0], out[1]),
            NormalizedPoint(out[2], out[3]),
            NormalizedPoint(out[4], out[5]),
            NormalizedPoint(out[6], out[7]),
        ).canonicalOrdered().clamped()
        return if (isValidDocumentQuad(refined, minArea = 0.04f, maxArea = 0.99f)) refined else quad
    }

    private fun fallbackFullFrameCandidate(confidence: Float = 0.35f): CropCandidate = CropCandidate(
        id = "cand_full_frame",
        source = CandidateSource.FULL_FRAME,
        colorToken = CandidateColorToken.CANDIDATE_CYAN,
        confidence = confidence,
        quad = NormalizedQuad.DEFAULT_INSET,
        label = "Full Page",
    )

    companion object {
        private val CANDIDATE_PALETTE = listOf(
            CandidateColorToken.CANDIDATE_CYAN,
            CandidateColorToken.CANDIDATE_AMBER,
            CandidateColorToken.CANDIDATE_ROSE,
            CandidateColorToken.CANDIDATE_EMERALD,
        )

        fun isValidDocumentQuad(
            quad: NormalizedQuad,
            minArea: Float = 0.04f,
            maxArea: Float = 0.98f,
        ): Boolean {
            if (!quad.isConvex()) return false
            val area = quad.area()
            if (area < minArea || area > maxArea) return false
            val pts = quad.asList()
            for (i in 0 until 4) {
                val pPrev = pts[(i + 3) % 4]
                val pCur = pts[i]
                val pNext = pts[(i + 1) % 4]
                val v1x = pPrev.x - pCur.x; val v1y = pPrev.y - pCur.y
                val v2x = pNext.x - pCur.x; val v2y = pNext.y - pCur.y
                val l1 = hypot(v1x, v1y)
                val l2 = hypot(v2x, v2y)
                if (l1 < 0.06f || l2 < 0.06f) return false
                val cosAng = ((v1x * v2x + v1y * v2y) / (l1 * l2)).coerceIn(-1f, 1f)
                val deg = acos(cosAng.toDouble()) * (180.0 / PI)
                if (deg < 45.0 || deg > 135.0) return false
            }
            return true
        }

        fun geometryPlausibility(quad: NormalizedQuad): Float {
            val pts = quad.asList()
            var anglePenalty = 0f
            for (i in 0 until 4) {
                val pPrev = pts[(i + 3) % 4]
                val pCur = pts[i]
                val pNext = pts[(i + 1) % 4]
                val v1x = pPrev.x - pCur.x; val v1y = pPrev.y - pCur.y
                val v2x = pNext.x - pCur.x; val v2y = pNext.y - pCur.y
                val l1 = hypot(v1x, v1y).coerceAtLeast(1e-5f)
                val l2 = hypot(v2x, v2y).coerceAtLeast(1e-5f)
                val cosAng = ((v1x * v2x + v1y * v2y) / (l1 * l2)).coerceIn(-1f, 1f)
                val deg = (acos(cosAng.toDouble()) * (180.0 / PI)).toFloat()
                anglePenalty += abs(deg - 90f) / 45f
            }
            return (1f - anglePenalty * 0.25f).coerceIn(0f, 1f)
        }

        /**
         * Exact Sutherland-Hodgman Convex Polygon-IoU Non-Maximum Suppression (Quad-NMS).
         * Suppresses near-duplicate boxes (IoU > 0.82 or max corner distance < 0.03) while naturally
         * preserving nested inner boxes (IoU ~ 0.35-0.65) as distinct clickable candidates!
         */
        fun deduplicateWithQuadNms(
            candidates: List<CropCandidate>,
            iouThreshold: Float = 0.82f,
            minCornerDistance: Float = 0.03f,
            maxResults: Int = 4,
        ): List<CropCandidate> {
            val sorted = candidates.sortedByDescending { it.confidence }
            val kept = mutableListOf<CropCandidate>()
            for (cand in sorted) {
                if (kept.size >= maxResults) break
                val isDup = kept.any { existing ->
                    cand.quad.iouWith(existing.quad) > iouThreshold ||
                        cand.quad.maxCornerDistanceTo(existing.quad) < minCornerDistance
                }
                if (!isDup) {
                    kept.add(cand)
                }
            }
            return kept
        }
    }
}
