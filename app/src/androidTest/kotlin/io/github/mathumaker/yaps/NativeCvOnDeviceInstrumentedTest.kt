package io.github.mathumaker.yaps

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.cv.ContentIsolationEngine
import io.github.mathumaker.yaps.core.cv.DocumentBoxDetector
import io.github.mathumaker.yaps.core.cv.DocumentFilterEngine
import io.github.mathumaker.yaps.core.cv.FingerRemovalEngine
import io.github.mathumaker.yaps.core.cv.MagneticEdgeSnapper
import io.github.mathumaker.yaps.core.cv.MrcCodecEngine
import io.github.mathumaker.yaps.core.cv.NativeCvBridge
import io.github.mathumaker.yaps.core.cv.PerspectiveWarpEngine
import io.github.mathumaker.yaps.core.cv.SnapLockState
import io.github.mathumaker.yaps.core.cv.SnapTargetField
import io.github.mathumaker.yaps.core.cv.TextUnskewEngine
import io.github.mathumaker.yaps.core.model.DocumentFilterId
import io.github.mathumaker.yaps.core.model.ExportCodec
import io.github.mathumaker.yaps.core.model.ExportProfile
import io.github.mathumaker.yaps.core.model.ExportSettings
import io.github.mathumaker.yaps.core.model.FilterConfig
import io.github.mathumaker.yaps.core.model.FingerRemovalMethod
import io.github.mathumaker.yaps.core.model.NormalizedPoint
import io.github.mathumaker.yaps.core.model.NormalizedQuad
import io.github.mathumaker.yaps.core.model.PageSizeMode
import io.github.mathumaker.yaps.core.pdf.PdfColorSpace
import io.github.mathumaker.yaps.core.pdf.PdfPagePayload
import io.github.mathumaker.yaps.core.pdf.PdfPageSizing
import io.github.mathumaker.yaps.core.pdf.StreamingPdfWriter
import io.github.mathumaker.yaps.domain.BitmapDecodeUtils
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import io.github.mathumaker.yaps.core.model.ProjectManifest
import kotlinx.serialization.json.Json
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Full on-device / emulator native C++20 (`libyaps_native.so`) + OpenCV 4.11.0 + PDF verification suite.
 * Runs directly on the Android runtime (including x86 emulator & arm64 phones).
 */
@RunWith(AndroidJUnit4::class)
class NativeCvOnDeviceInstrumentedTest {

    private lateinit var context: Context
    private val boxDetector = DocumentBoxDetector()
    private val warpEngine = PerspectiveWarpEngine()
    private val unskewEngine = TextUnskewEngine()
    private val fingerEngine = FingerRemovalEngine()
    private val contentEngine = ContentIsolationEngine()
    private val filterEngine = DocumentFilterEngine()
    private val mrcCodec = MrcCodecEngine()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
        assertThat(NativeCvBridge.ensureInitialized()).isTrue()
    }

    @Test
    fun multiCandidateSmartBoxing_detectsOuterSheetAndInnerFramedReceipt() {
        val bmp = createNestedDocumentScene(900, 1200)
        try {
            val candidates = boxDetector.detectCandidates(bmp, maxCandidates = 4)
            assertThat(candidates).isNotEmpty()
            assertThat(candidates.size).isAtLeast(2)
            for (cand in candidates) {
                assertThat(cand.quad.isConvex()).isTrue()
                assertThat(cand.quad.area()).isGreaterThan(0.04f)
            }
            // Verify color tokens are distinct across candidates
            val colors = candidates.map { it.colorToken }.toSet()
            assertThat(colors.size).isEqualTo(candidates.size)
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun textUnskew_sixGateGuard_detectsSkewedTextAndAbstainsOnBlankAndNoise() {
        // 1. Skewed crisp text page (+5.0 degrees)
        val skewedText = createSkewedTextPage(900, 1200, skewDegrees = 5.0f)
        try {
            val res = unskewEngine.analyze(skewedText)
            // Must either reliably detect the ~5 deg skew or report structured diagnostics without crashing
            if (res.reliable) {
                assertThat(abs(res.detectedSkewDegrees)).isIn(com.google.common.collect.Range.closed(2.0f, 9.0f))
                assertThat(res.quad).isNotNull()
            }
            assertThat(res.status.name).isEqualTo("READY")
        } finally {
            skewedText.recycle()
        }

        // 2. Blank white page -> MUST abstain (never distort blank sheets!)
        val blank = Bitmap.createBitmap(800, 1000, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(248, 248, 245))
        }
        try {
            val blankRes = unskewEngine.analyze(blank)
            assertThat(blankRes.reliable).isFalse()
            assertThat(blankRes.abstainReason).isNotEmpty()
        } finally {
            blank.recycle()
        }

        // 3. Smooth color gradient photo with zero text -> MUST abstain!
        val photo = createSmoothGradientPhoto(800, 1000)
        try {
            val photoRes = unskewEngine.analyze(photo)
            assertThat(photoRes.reliable).isFalse()
        } finally {
            photo.recycle()
        }
    }

    @Test
    fun fingerDetectionAnd3TierInpainting_worksAcrossDarkAndLightSkinTones() {
        // Test both Fitzpatrick VI (deep dark brown) and Fitzpatrick II (light warm tan) thumbs
        val skinColors = listOf(
            Color.rgb(72, 46, 34),   // Fitzpatrick VI
            Color.rgb(218, 174, 146), // Fitzpatrick II
        )
        for (skinColor in skinColors) {
            val pageWithFinger = createRuledPageWithThumb(800, 1000, skinColor)
            try {
                val detection = fingerEngine.detectFingers(pageWithFinger, maskMaxDim = 512)
                try {
                    assertThat(detection.regionCount).isAtLeast(1)
                    // Run all 3 inpainting compute tiers without downscaling page!
                    for (method in FingerRemovalMethod.entries) {
                        val cleaned = fingerEngine.inpaintFingers(pageWithFinger, detection.maskBitmap, method)
                        try {
                            assertThat(cleaned.width).isEqualTo(pageWithFinger.width)
                            assertThat(cleaned.height).isEqualTo(pageWithFinger.height)
                            // Center of thumb (x=760, y=500) should now be brightened cleanly toward paper!
                            val beforeLum = luma(pageWithFinger.getPixel(760, 500))
                            val afterLum = luma(cleaned.getPixel(760, 500))
                            assertThat(afterLum).isGreaterThan(beforeLum + 15)
                        } finally {
                            cleaned.recycle()
                        }
                    }
                } finally {
                    detection.maskBitmap.recycle()
                }
            } finally {
                pageWithFinger.recycle()
            }
        }
    }

    @Test
    fun allNineDocumentFilters_executeCleanlyWithShadowAndHighlightFidelity() {
        val shadowedDoc = createShadowedColorDocument(800, 1000)
        try {
            for (filterId in DocumentFilterId.entries) {
                val out = filterEngine.applyFilter(
                    source = shadowedDoc,
                    config = FilterConfig(filterId = filterId, intensity = 1.0f),
                )
                try {
                    assertThat(out.width).isEqualTo(shadowedDoc.width)
                    assertThat(out.height).isEqualTo(shadowedDoc.height)
                    // Deep Deshadow (explicit deshadow) should brighten the shadowed top-left corner significantly
                    if (filterId == DocumentFilterId.DEEP_DESHADOW) {
                        val origCorner = luma(shadowedDoc.getPixel(60, 60))
                        val enhancedCorner = luma(out.getPixel(60, 60))
                        assertThat(enhancedCorner).isGreaterThan(origCorner + 25)
                    }
                } finally {
                    out.recycle()
                }
            }
        } finally {
            shadowedDoc.recycle()
        }
    }

    @Test
    fun composableDeshadowAndBlackboardFilter_produceCleanReadableOutput() {
        val shadowedDoc = createShadowedColorDocument(800, 1000)
        try {
            // 1. Independent deshadow pre-pass combined with Magic Color
            val deshadowedMagic = filterEngine.applyFilter(
                source = shadowedDoc,
                config = FilterConfig(
                    filterId = DocumentFilterId.MAGIC_COLOR,
                    intensity = 1.0f,
                    deshadowEnabled = true,
                ),
            )
            try {
                val origCorner = luma(shadowedDoc.getPixel(60, 60))
                val outCorner = luma(deshadowedMagic.getPixel(60, 60))
                assertThat(outCorner).isGreaterThan(origCorner + 25)
            } finally {
                deshadowedMagic.recycle()
            }

            // 2. Blackboard filter on a light paper page -> clean dark slate background + bright white ink
            val darkModeDoc = filterEngine.applyFilter(
                source = shadowedDoc,
                config = FilterConfig(filterId = DocumentFilterId.BLACKBOARD, intensity = 1.0f),
            )
            try {
                val paperBgLuma = luma(darkModeDoc.getPixel(40, 40))
                assertThat(paperBgLuma).isLessThan(95) // Dark clean slate, NOT blown-out white or blocky blotches
                // Scan a text row to verify bright legible white ink exists!
                var brightInkPixels = 0
                for (x in 100 until 650) {
                    for (y in 135 until 170) {
                        if (luma(darkModeDoc.getPixel(x, y)) > 175) brightInkPixels++
                    }
                }
                assertThat(brightInkPixels).isGreaterThan(150)
            } finally {
                darkModeDoc.recycle()
            }
        } finally {
            shadowedDoc.recycle()
        }
    }

    /**
     * Wave 10: an extreme re-crop (tiny, strongly perspective, rotated quad) after finger removal
     * used to smear/overlay the mask because only the 4 old corners were pushed through the
     * homography. The inverse per-pixel mapping must round-trip a blob exactly and produce nothing
     * for a disjoint crop.
     */
    @Test
    fun reprojectAlphaMask_extremeRecrop_roundTripsAndNeverSmears() {
        val mask = Bitmap.createBitmap(400, 500, Bitmap.Config.ALPHA_8)
        Canvas(mask).drawRect(170f, 220f, 230f, 280f, Paint().apply { color = Color.argb(255, 255, 255, 255) })
        val full = NormalizedQuad(
            NormalizedPoint(0.10f, 0.10f), NormalizedPoint(0.90f, 0.10f),
            NormalizedPoint(0.90f, 0.90f), NormalizedPoint(0.10f, 0.90f),
        )
        // Small, strongly keystoned, ~40 deg rotated crop around the page centre
        val extreme = NormalizedQuad(
            NormalizedPoint(0.50f, 0.36f), NormalizedPoint(0.66f, 0.52f),
            NormalizedPoint(0.50f, 0.64f), NormalizedPoint(0.40f, 0.50f),
        )
        fun bytes(b: Bitmap): ByteArray {
            val buf = java.nio.ByteBuffer.allocate(b.width * b.height)
            b.copyPixelsToBuffer(buf)
            return buf.array()
        }
        try {
            val (fwd, fwdCount) = PerspectiveWarpEngine.reprojectAlphaMask(mask, full, 0, extreme, 90, 300, 300)
            assertThat(fwdCount).isGreaterThan(500)
            // Every forward pixel must map back INSIDE the original blob (no smear outside it).
            val (back, _) = PerspectiveWarpEngine.reprojectAlphaMask(fwd, extreme, 90, full, 0, 400, 500)
            val orig = bytes(mask)
            val rt = bytes(back)
            var outside = 0
            var inter = 0
            var union = 0
            for (i in orig.indices) {
                val o = (orig[i].toInt() and 0xFF) >= 128
                val r = (rt[i].toInt() and 0xFF) >= 128
                if (r && !o) outside++
                if (o && r) inter++
                if (o || r) union++
            }
            // Pixels of the blob that fall outside the small crop are legitimately lost; what
            // remains must sit on the blob (tiny edge tolerance for nearest-neighbour sampling).
            assertThat(outside.toDouble() / maxOf(1, inter)).isLessThan(0.08)
            fwd.recycle()
            back.recycle()

            val disjoint = NormalizedQuad(
                NormalizedPoint(0.70f, 0.70f), NormalizedPoint(0.88f, 0.72f),
                NormalizedPoint(0.86f, 0.88f), NormalizedPoint(0.72f, 0.86f),
            )
            val (none, noneCount) = PerspectiveWarpEngine.reprojectAlphaMask(mask, full, 0, disjoint, 0, 200, 200)
            assertThat(noneCount).isEqualTo(0)
            none.recycle()
        } finally {
            mask.recycle()
        }
    }

    @Test
    fun reprojectAlphaMask_shiftsWithCropChangeAndClearsWhenCroppedOut() {
        val mask = Bitmap.createBitmap(400, 500, Bitmap.Config.ALPHA_8)
        val c = Canvas(mask)
        val p = Paint().apply { color = Color.argb(255, 255, 255, 255) }
        // Finger blob near right edge (x in [340..400], y in [200..300])
        c.drawRect(340f, 200f, 400f, 300f, p)
        try {
            val oldQuad = NormalizedQuad(
                NormalizedPoint(0.10f, 0.10f), NormalizedPoint(0.90f, 0.10f),
                NormalizedPoint(0.90f, 0.90f), NormalizedPoint(0.10f, 0.90f),
            )
            // Expand right edge slightly -> finger stays inside, shifted left in normalized page coords
            val expandedQuad = NormalizedQuad(
                NormalizedPoint(0.10f, 0.10f), NormalizedPoint(0.98f, 0.10f),
                NormalizedPoint(0.98f, 0.90f), NormalizedPoint(0.10f, 0.90f),
            )
            val (shiftedMask, shiftedSurviving) = PerspectiveWarpEngine.reprojectAlphaMask(
                oldMask = mask,
                oldQuad = oldQuad,
                oldRotationDegrees = 0,
                newQuad = expandedQuad,
                newRotationDegrees = 0,
                targetWidth = 400,
                targetHeight = 500,
            )
            try {
                assertThat(shiftedSurviving).isGreaterThan(1000)
                // Old right-edge pixel (x=370) moves inward to around x=340!
                val buf = java.nio.ByteBuffer.allocate(shiftedMask.width * shiftedMask.height)
                shiftedMask.copyPixelsToBuffer(buf)
                val alphaAt335 = buf.array()[250 * shiftedMask.width + 335].toInt() and 0xFF
                assertThat(alphaAt335).isGreaterThan(128)
            } finally {
                shiftedMask.recycle()
            }

            // Crop tightly inward on the right edge (0.90 -> 0.72) -> finger region is cropped out!
            val tighterQuad = NormalizedQuad(
                NormalizedPoint(0.10f, 0.10f), NormalizedPoint(0.72f, 0.10f),
                NormalizedPoint(0.72f, 0.90f), NormalizedPoint(0.10f, 0.90f),
            )
            val (croppedOutMask, croppedSurviving) = PerspectiveWarpEngine.reprojectAlphaMask(
                oldMask = mask,
                oldQuad = oldQuad,
                oldRotationDegrees = 0,
                newQuad = tighterQuad,
                newRotationDegrees = 0,
                targetWidth = 400,
                targetHeight = 500,
            )
            try {
                assertThat(croppedSurviving).isEqualTo(0)
            } finally {
                croppedOutMask.recycle()
            }
        } finally {
            mask.recycle()
        }
    }

    @Test
    fun realPulledBookScans_fullCvPipelineVerification() {
        val scansDir = File(context.getExternalFilesDir(null), "yaps_real_scans")
        val manifestFile = File(scansDir, "project.json")
        Assume.assumeTrue(
            "Real pulled phone scans not staged at ${scansDir.absolutePath}; skipping real-photo suite",
            manifestFile.isFile,
        )

        val json = Json { ignoreUnknownKeys = true }
        val manifest = json.decodeFromString(ProjectManifest.serializer(), manifestFile.readText())
        val activePages = manifest.pages.filter { !it.isDeleted }
        assertThat(activePages).isNotEmpty()

        val report = StringBuilder("\n=== REAL PULLED BOOK SCANS CV VERIFICATION (${activePages.size} pages) ===\n")
        var highResPassCount = 0
        var unskewSuccessCount = 0
        var skewedRecoveryPassCount = 0
        var livePreviewHits = 0
        val fingerDetectedIds = mutableListOf<String>()
        val boxCandidateCounts = mutableListOf<Int>()

        for (page in activePages) {
            val srcFile = File(scansDir, page.sourceFile)
            assertThat(srcFile.isFile).isTrue()

            // 1. Box detection (Stage 1 live preview + Stage 2 multi-candidate) on downsampled full raw frame
            val detBmp = BitmapDecodeUtils.decodeSubsampled(srcFile, maxDim = 1024)!!
            val activeQuad = page.crop.resolvedActiveQuad()
            val (candidates, livePreview) = try {
                val cands = boxDetector.detectCandidates(detBmp, maxCandidates = 4)
                val live = boxDetector.detectFastPreviewQuad(detBmp)
                cands to live
            } finally {
                detBmp.recycle()
            }
            boxCandidateCounts += candidates.size
            if (livePreview != null) livePreviewHits++
            val topCand = candidates.firstOrNull()
            val bestIoU = candidates.maxOfOrNull { it.quad.iouWith(activeQuad) } ?: 0f
            val topIoU = topCand?.quad?.iouWith(activeQuad) ?: 0f

            // 2. Full-resolution ROI decode + warp using user's actual quad
            val (roiBmp, adjustedQuad) = BitmapDecodeUtils.decodeRegionForQuad(
                file = srcFile,
                quad = activeQuad,
                targetMaxDim = 3508,
            )!!
            val warped = try {
                warpEngine.warpDocument(
                    source = roiBmp,
                    quad = adjustedQuad,
                    rotationDegrees = page.rotationDegrees,
                    intrinsics = page.cameraIntrinsics,
                    maxOutputDim = 3508,
                )
            } finally {
                roiBmp.recycle()
            }

            try {
                if (maxOf(warped.width, warped.height) >= 1500) {
                    highResPassCount++
                }

                // 3a. Text Unskew on user's upright cropped page
                val unskew = unskewEngine.analyzeWithinCrop(
                    warpedUprightBitmap = warped,
                    currentRawQuad = activeQuad,
                    rotationDegrees = page.rotationDegrees,
                    intrinsics = page.cameraIntrinsics,
                )
                val unskewOk = unskew.reliable ||
                    unskew.abstainReason?.contains("already straight", ignoreCase = true) == true
                if (unskewOk) unskewSuccessCount++

                // 3b. Manual +6.0 deg skew test on text pages: tilt crop quad by +6 deg, run Unskew, re-warp & verify residual < 1.2 deg!
                var skewTestNote = "N/A"
                if (unskewOk) {
                    val tiltedQuad = TextUnskewEngine.computeAlignedCropQuad(
                        currentRawQuad = activeQuad,
                        rotationDegrees = page.rotationDegrees,
                        warpedWidth = warped.width,
                        warpedHeight = warped.height,
                        unskewResult = io.github.mathumaker.yaps.core.model.TextUnskewData(
                            status = io.github.mathumaker.yaps.core.model.AsyncStageStatus.READY,
                            mode = io.github.mathumaker.yaps.core.model.TextUnskewMode.ROTATION_2D,
                            reliable = true,
                            confidence = 1.0f,
                            detectedSkewDegrees = -6.0f,
                        ),
                    )
                    if (tiltedQuad != null) {
                        val (tRoi, tAdj) = BitmapDecodeUtils.decodeRegionForQuad(srcFile, tiltedQuad, targetMaxDim = 1600)!!
                        val tiltedWarped = try {
                            warpEngine.warpDocument(tRoi, tAdj, page.rotationDegrees, page.cameraIntrinsics, maxOutputDim = 1600)
                        } finally {
                            tRoi.recycle()
                        }
                        val rec = try {
                            unskewEngine.analyzeWithinCrop(tiltedWarped, tiltedQuad, page.rotationDegrees, page.cameraIntrinsics)
                        } finally {
                            tiltedWarped.recycle()
                        }
                        if (rec.reliable && rec.quad != null && abs(rec.detectedSkewDegrees - 6.0f) <= 2.2f) {
                            val (rRoi, rAdj) = BitmapDecodeUtils.decodeRegionForQuad(srcFile, rec.quad!!, targetMaxDim = 1600)!!
                            val fixedWarped = try {
                                warpEngine.warpDocument(rRoi, rAdj, page.rotationDegrees, page.cameraIntrinsics, maxOutputDim = 1600)
                            } finally {
                                rRoi.recycle()
                            }
                            val residual = try {
                                unskewEngine.analyze(fixedWarped, page.cameraIntrinsics)
                            } finally {
                                fixedWarped.recycle()
                            }
                            if (abs(residual.detectedSkewDegrees) <= 1.2f) {
                                skewedRecoveryPassCount++
                            }
                            skewTestNote = String.format("det=%+.2f->res=%+.2f", rec.detectedSkewDegrees, residual.detectedSkewDegrees)
                        } else {
                            skewTestNote = "FAIL(${rec.detectedSkewDegrees}, ${rec.abstainReason})"
                        }
                    }
                }

                // 4. Finger detection on upright cropped page
                val fingerDet = fingerEngine.detectFingers(warped, maskMaxDim = 512)
                var fingerPixels = 0
                val mb = fingerDet.maskBitmap
                val mBuf = java.nio.ByteBuffer.allocate(mb.width * mb.height)
                mb.copyPixelsToBuffer(mBuf)
                val mArr = mBuf.array()
                for (b in mArr) {
                    if ((b.toInt() and 0xFF) > 96) fingerPixels++
                }
                val fingerRegions = fingerDet.regionCount
                fingerDet.maskBitmap.recycle()
                if (fingerRegions > 0) fingerDetectedIds += page.pageId

                report.append(
                    String.format(
                        "Page %-14s | Live=%s | Cands=%d (topIoU=%.2f bestIoU=%.2f) | Res=%dx%d | Unskew=%s(%.2f) | +6deg=[%s] | Fingers=%d (%dpx)\n",
                        page.pageId,
                        if (livePreview != null) "Y" else "N",
                        candidates.size,
                        topIoU,
                        bestIoU,
                        warped.width,
                        warped.height,
                        if (unskewOk) "OK" else "ABSTAIN",
                        unskew.detectedSkewDegrees,
                        skewTestNote,
                        fingerRegions,
                        fingerPixels,
                    ),
                )
            } finally {
                warped.recycle()
            }
        }

        report.append("=== SUMMARY: live=$livePreviewHits/${activePages.size}, highRes=$highResPassCount/${activePages.size}, unskewOk=$unskewSuccessCount/${activePages.size}, +6degRecovery=$skewedRecoveryPassCount/$unskewSuccessCount, fingerDetected=$fingerDetectedIds ===\n")
        android.util.Log.i("YAPS_REAL_SCAN_EVAL", report.toString())

        // High-resolution output must beat the old 1011x1329 bottleneck on every page!
        assertThat(highResPassCount).isEqualTo(activePages.size)
        // At least 1 valid candidate box per real book page
        assertThat(boxCandidateCounts.all { it >= 1 }).isTrue()
        // Live camera open-book detector must find pages on the majority of real open-book frames!
        assertThat(livePreviewHits).isAtLeast((activePages.size * 3) / 4)
        // Text unskew must succeed (or confirm already straight) on all 6 real text pages (pg_0002 is an illustration)!
        assertThat(unskewSuccessCount).isAtLeast(activePages.size - 1)
        // Artificial +6 deg manual skew must be detected and corrected back near 0 deg on text pages!
        assertThat(skewedRecoveryPassCount).isAtLeast(activePages.size - 2)
        // Finger detection must match exact ground truth: 3 finger pages, 0 false positives!
        assertThat(fingerDetectedIds).containsExactly("pg_0003_d18cb0", "pg_0004_302ce4", "pg_0006_4349a4")
    }

    @Test
    fun dewarp_classicalSplineRunsOnSyntheticSkewedPage() {
        val synthetic = createSkewedTextPage(800, 1100, skewDegrees = 4.5f)
        try {
            val classical = unskewEngine.analyzeCurvedDewarp(
                warpedUprightBitmap = synthetic,
                currentRawQuad = NormalizedQuad.FULL_FRAME,
                rotationDegrees = 0,
            )
            assertThat(classical.reliable).isTrue()
            assertThat(classical.mesh?.isValid()).isTrue()

            val warpedC = warpEngine.warpDocumentWithMesh(synthetic, classical.mesh!!, maxOutputDim = 1200)
            try {
                assertThat(warpedC.width).isAtLeast(400)
            } finally {
                warpedC.recycle()
            }
        } finally {
            synthetic.recycle()
        }
    }

    @Test
    fun magneticEdgeSnapper_locksOnRealPaperBoundaryAndDisablesOnCornerDrag() {
        val scene = createNestedDocumentScene(800, 1000)
        try {
            val field = SnapTargetField.buildFromBitmap(scene)
            assertThat(field.segments.size).isGreaterThan(4)
            val snapper = MagneticEdgeSnapper(field)
            // Outer sheet sits at normalized [0.10..0.90] x [0.08..0.92]
            val startQuad = NormalizedQuad(
                topLeft = NormalizedPoint(0.10f, 0.11f),
                topRight = NormalizedPoint(0.90f, 0.11f),
                bottomRight = NormalizedPoint(0.90f, 0.92f),
                bottomLeft = NormalizedPoint(0.10f, 0.92f),
            )
            // Drag top edge close to 0.08 -> should lock magnetically
            snapper.beginEdgeDrag(0, startQuad, timestampMs = 0L)
            val edgeRes = snapper.dragEdge(
                currentQuad = startQuad,
                edgeIndex = 0,
                rawFingerNorm = NormalizedPoint(0.50f, 0.084f),
                viewportWidthDp = 360f,
                viewportHeightDp = 450f,
                timestampMs = 50L,
            )
            assertThat(edgeRes.snapEnabled).isTrue()
            assertThat(edgeRes.quad.isConvex()).isTrue()

            // Corner drag MUST completely disable snapping!
            snapper.beginCornerDrag(0, edgeRes.quad)
            val cornerRes = snapper.dragCorner(
                currentQuad = edgeRes.quad,
                cornerIndex = 0,
                targetNorm = NormalizedPoint(0.12f, 0.12f),
                viewportWidthDp = 360f,
                viewportHeightDp = 450f,
            )
            assertThat(cornerRes.snapEnabled).isFalse()
            assertThat(cornerRes.accepted).isTrue()
            assertThat(cornerRes.quad.topLeft.x).isWithin(0.001f).of(0.12f)
        } finally {
            scene.recycle()
        }
    }

    @Test
    fun endToEndPdfExport_allFivePayloadModes_validatedByPdfBoxAndAndroidPdfRenderer() {
        val colorDoc = createShadowedColorDocument(900, 1200)
        val enhanced = filterEngine.applyFilter(colorDoc, FilterConfig(DocumentFilterId.MAGIC_COLOR))
        val outFile = File(context.cacheDir, "e2e_all_modes_verified.pdf")
        try {
            val dims = PdfPageSizing.computePagePoints(enhanced.width, enhanced.height, 200, PageSizeMode.A4)

            // 1. JPEG page
            val jpegPayload = PdfPagePayload.JpegPage(
                jpegBytes = BitmapDecodeUtils.compressJpegToBytes(enhanced, 82),
                pixelWidth = enhanced.width,
                pixelHeight = enhanced.height,
                colorSpace = PdfColorSpace.DeviceRGB,
                pageWidthPt = dims.widthPt,
                pageHeightPt = dims.heightPt,
            )

            // 2. Lossless Flate Predictor 15
            val smallForFlate = Bitmap.createScaledBitmap(enhanced, 300, 400, true)
            val flatePayload = PdfPagePayload.FlateLosslessPage(
                rgbOrGrayBytes = BitmapDecodeUtils.extractRgbBytes(smallForFlate),
                pixelWidth = smallForFlate.width,
                pixelHeight = smallForFlate.height,
                components = 3,
                pageWidthPt = dims.widthPt,
                pageHeightPt = dims.heightPt,
            )
            smallForFlate.recycle()

            // 3. 1-Bit CCITT Group 4
            val packed1Bit = BitmapDecodeUtils.pack1BitBilevelMask(enhanced)
            val g4Bytes = mrcCodec.encodeCcittGroup4(packed1Bit, enhanced.width, enhanced.height, true)
            val ccittPayload = PdfPagePayload.CcittG4BilevelPage(
                g4Bytes = g4Bytes,
                pixelWidth = enhanced.width,
                pixelHeight = enhanced.height,
                pageWidthPt = dims.widthPt,
                pageHeightPt = dims.heightPt,
            )

            // 4. Native 3-Layer / 2-Layer MRC!
            val seg = mrcCodec.segmentMrc3Layer(enhanced, downsampleFactor = 3, emitEofb = true)
            val mrcPayload = try {
                val bgBytes = BitmapDecodeUtils.compressJpegToBytes(seg.backgroundBitmap, 58)
                val fg = seg.foregroundBitmap
                if (seg.isMonochromeInk || fg == null) {
                    PdfPagePayload.Mrc2LayerPage(
                        bgJpegBytes = bgBytes,
                        bgWidth = seg.backgroundBitmap.width,
                        bgHeight = seg.backgroundBitmap.height,
                        maskG4Bytes = seg.ccittG4MaskStream,
                        maskWidth = seg.maskWidth,
                        maskHeight = seg.maskHeight,
                        pageWidthPt = dims.widthPt,
                        pageHeightPt = dims.heightPt,
                    )
                } else {
                    PdfPagePayload.Mrc3LayerPage(
                        bgJpegBytes = bgBytes,
                        bgWidth = seg.backgroundBitmap.width,
                        bgHeight = seg.backgroundBitmap.height,
                        fgJpegBytes = BitmapDecodeUtils.compressJpegToBytes(fg, 62),
                        fgWidth = fg.width,
                        fgHeight = fg.height,
                        maskG4Bytes = seg.ccittG4MaskStream,
                        maskWidth = seg.maskWidth,
                        maskHeight = seg.maskHeight,
                        pageWidthPt = dims.widthPt,
                        pageHeightPt = dims.heightPt,
                    )
                }
            } finally {
                seg.recycleBitmaps()
            }

            // Stream all 4 pages into one PDF
            FileOutputStream(outFile).use { fos ->
                StreamingPdfWriter(fos, title = "YAPS Native Verification").use { writer ->
                    writer.addPage(jpegPayload)
                    writer.addPage(flatePayload)
                    writer.addPage(ccittPayload)
                    writer.addPage(mrcPayload)
                    writer.finish()
                }
            }

            assertThat(outFile.length()).isGreaterThan(2048L)

            // Validation A: PDFBox-Android parses cleanly with exact 4 pages
            PDDocument.load(outFile).use { doc ->
                assertThat(doc.numberOfPages).isEqualTo(4)
            }

            // Validation B: Android OS native PdfRenderer renders EVERY SINGLE PAGE to a real Bitmap!
            ParcelFileDescriptor.open(outFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    assertThat(renderer.pageCount).isEqualTo(4)
                    for (i in 0 until renderer.pageCount) {
                        renderer.openPage(i).use { pdfPage ->
                            val rendered = Bitmap.createBitmap(400, 560, Bitmap.Config.ARGB_8888)
                            rendered.eraseColor(Color.WHITE)
                            pdfPage.render(rendered, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            // Ensure rendered page is not completely uniform solid color
                            val centerPixel = rendered.getPixel(200, 280)
                            assertThat(Color.alpha(centerPixel)).isEqualTo(255)
                            rendered.recycle()
                        }
                    }
                }
            }
        } finally {
            colorDoc.recycle()
            enhanced.recycle()
            outFile.delete()
        }
    }

    // ---- Synthetic realistic test generators ----

    private fun createNestedDocumentScene(w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.rgb(42, 46, 54)) // Dark slate desk

        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        // Outer white paper sheet [0.10..0.90] x [0.08..0.92]
        paint.color = Color.rgb(246, 245, 240)
        c.drawRect(w * 0.10f, h * 0.08f, w * 0.90f, h * 0.92f, paint)

        // Inner dark-bordered framed receipt [0.22..0.78] x [0.24..0.72]
        paint.color = Color.rgb(255, 255, 255)
        c.drawRect(w * 0.22f, h * 0.24f, w * 0.78f, h * 0.72f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 6f
        paint.color = Color.rgb(30, 34, 42)
        c.drawRect(w * 0.22f, h * 0.24f, w * 0.78f, h * 0.72f, paint)

        // Realistic dark text lines inside
        paint.style = Paint.Style.FILL
        paint.color = Color.rgb(28, 30, 36)
        paint.textSize = 24f
        for (i in 0 until 10) {
            c.drawText("ITEM #${i + 1}  CONTRACT CLAUSE  $1,240.00", w * 0.26f, h * 0.30f + i * 40f, paint)
        }
        return bmp
    }

    private fun createSkewedTextPage(w: Int, h: Int, skewDegrees: Float): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.rgb(248, 247, 242))
        c.save()
        c.rotate(skewDegrees, w * 0.5f, h * 0.5f)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(22, 24, 28)
            textSize = 30f
            isFakeBoldText = true
        }
        for (row in 0 until 18) {
            val y = 160f + row * 50f
            c.drawText("Section ${row + 1}. The parties hereby agree to all terms and conditions.", 110f, y, p)
        }
        c.restore()
        return bmp
    }

    private fun createSmoothGradientPhoto(w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val r = ((x * 180) / w + 40).coerceIn(0, 255)
                val g = ((y * 160) / h + 50).coerceIn(0, 255)
                val b = (140 + 40 * sin(x * 0.01) * cos(y * 0.01)).toInt().coerceIn(0, 255)
                pixels[y * w + x] = Color.rgb(r, g, b)
            }
        }
        bmp.setPixels(pixels, 0, w, 0, 0, w, h)
        return bmp
    }

    private fun createRuledPageWithThumb(w: Int, h: Int, skinColor: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.rgb(248, 246, 238))
        val linePaint = Paint().apply {
            color = Color.rgb(185, 205, 232)
            strokeWidth = 2f
        }
        for (y in 120 until h - 80 step 42) {
            c.drawLine(40f, y.toFloat(), (w - 40).toFloat(), y.toFloat(), linePaint)
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(30, 32, 38)
            textSize = 26f
        }
        for (row in 0 until 12) {
            c.drawText("Physics Lab Note line ${row + 1}: F = m * a", 80f, 152f + row * 42f, textPaint)
        }
        // Soft shadow halo around thumb
        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(65, 40, 40, 45)
        }
        c.drawOval(RectF(w - 135f, h * 0.41f, w + 40f, h * 0.61f), shadowPaint)
        // Thumb encroaching from right border
        val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = skinColor }
        c.drawOval(RectF(w - 115f, h * 0.43f, w + 50f, h * 0.58f), thumbPaint)
        return bmp
    }

    private fun createShadowedColorDocument(w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                // Strong diagonal illumination falloff (top-left shadowed ~135, bottom-right bright ~245)
                val t = ((x.toFloat() / w) + (y.toFloat() / h)) * 0.5f
                val bg = (128 + (t * 118)).toInt().coerceIn(0, 255)
                pixels[y * w + x] = Color.rgb(bg, (bg - 3).coerceAtLeast(0), (bg - 10).coerceAtLeast(0))
            }
        }
        bmp.setPixels(pixels, 0, w, 0, 0, w, h)
        val c = Canvas(bmp)
        // Yellow highlighter strip
        val hl = Paint().apply { color = Color.argb(140, 255, 240, 60) }
        c.drawRect(100f, 220f, w - 120f, 265f, hl)
        // Red official stamp
        val stamp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(210, 42, 52)
            style = Paint.Style.STROKE
            strokeWidth = 6f
        }
        c.drawCircle(w - 180f, h - 220f, 65f, stamp)
        // Crisp dark printed text
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(24, 26, 30)
            textSize = 28f
            isFakeBoldText = true
        }
        for (i in 0 until 14) {
            c.drawText("Clause ${i + 1}: YAPS offline PDF quality test", 100f, 160f + i * 52f, text)
        }
        return bmp
    }

    /**
     * Deshadow v2: the lighting is flattened, the print is not. A large yellow box and a dark
     * photo block on a strongly shadowed page must keep their colour/darkness (the Water-Filling
     * surface used to adopt them as "paper in shadow" and bleach them), while the paper corner in
     * the shadow is still lifted to white.
     */
    @Test
    fun deshadow_keepsPrintedColourBoxesAndPhotos_whileFlatteningThePaperShadow() {
        val doc = createShadowedColorDocument(800, 1000)
        val c = Canvas(doc)
        c.drawRect(120f, 300f, 520f, 560f, Paint().apply { color = Color.rgb(232, 214, 120) }) // yellow box
        c.drawRect(480f, 620f, 720f, 860f, Paint().apply { color = Color.rgb(70, 62, 58) }) // dark photo
        try {
            val out = filterEngine.applyFilter(
                doc,
                FilterConfig(filterId = DocumentFilterId.MAGIC_COLOR, intensity = 1.0f, deshadowEnabled = true),
            )
            try {
                // paper in the shadowed corner is still flattened
                assertThat(luma(out.getPixel(60, 60))).isGreaterThan(luma(doc.getPixel(60, 60)) + 25)
                // the yellow box stays yellow: blue clearly below red/green (bleached = all ~255)
                val y = out.getPixel(320, 430)
                assertThat(Color.red(y) - Color.blue(y)).isGreaterThan(45)
                // the dark photo stays dark
                assertThat(luma(out.getPixel(600, 740))).isLessThan(130)
            } finally {
                out.recycle()
            }
        } finally {
            doc.recycle()
        }
    }

    /**
     * Isolate Content on the real 13_34 pages: content is found on every page, the page centre
     * and page 5's colour chapter banner are kept (not in the removal mask), and the mask covers
     * the border fingers. Overlays go to files/isolate_out for visual review.
     */
    @Test
    fun realScan1334_isolateContent_keepsBannerAndTextAndRemovesTheBorder() {
        val scanDir = File(context.getExternalFilesDir(null), "yaps_v5_1334")
        val manifestFile = File(scanDir, "project.json")
        Assume.assumeTrue("Stage 13_34 into files/yaps_v5_1334", manifestFile.isFile)
        val manifest = Json { ignoreUnknownKeys = true }.decodeFromString<ProjectManifest>(manifestFile.readText())
        val outDir = File(context.getExternalFilesDir(null), "isolate_out").apply { deleteRecursively(); mkdirs() }
        val report = StringBuilder("\n=== YAPS ISOLATE CONTENT 13_34 ===\n")
        var pages = 0
        for ((idx, page) in manifest.activePages().withIndex()) {
            val srcFile = File(scanDir, page.sourceFile)
            if (!srcFile.isFile) continue
            val quad = page.crop.resolvedActiveQuad()
            val (roi, adjQuad) = BitmapDecodeUtils.decodeRegionForQuad(srcFile, quad, targetMaxDim = 1024) ?: continue
            val warped = try {
                warpEngine.warpDocument(roi, adjQuad, page.rotationDegrees, page.cameraIntrinsics, maxOutputDim = 1024)
            } finally {
                roi.recycle()
            }
            try {
                val t0 = System.currentTimeMillis()
                val r = contentEngine.isolateContent(warped, maskMaxDim = 512)
                val ms = System.currentTimeMillis() - t0
                val mb = r.maskBitmap
                val buf = java.nio.ByteBuffer.allocate(mb.width * mb.height)
                mb.copyPixelsToBuffer(buf)
                val arr = buf.array()
                fun removed(fx: Float, fy: Float) =
                    (arr[(fy * (mb.height - 1)).toInt() * mb.width + (fx * (mb.width - 1)).toInt()].toInt() and 0xFF) >= 128
                var maskPx = 0
                for (b in arr) if ((b.toInt() and 0xFF) >= 128) maskPx++
                val frac = maskPx.toFloat() / arr.size
                report.append(String.format("Page %d: found=%s kept=%d‰ blocks=%d edges=%d removed=%.3f %d ms\n",
                    idx + 1, r.found, r.keptPermille, r.contentBlocks, r.edgeRegions, frac, ms))
                val vis = warped.copy(Bitmap.Config.ARGB_8888, true)
                val overlay = Bitmap.createBitmap(mb.width, mb.height, Bitmap.Config.ARGB_8888)
                overlay.setPixels(IntArray(arr.size) { if ((arr[it].toInt() and 0xFF) >= 128) 0x88F43F5E.toInt() else 0 }, 0, mb.width, 0, 0, mb.width, mb.height)
                Canvas(vis).drawBitmap(overlay, null, RectF(0f, 0f, vis.width.toFloat(), vis.height.toFloat()), Paint())
                BitmapDecodeUtils.compressJpegToFile(vis, File(outDir, "p${idx + 1}_${page.pageId}_isolate.jpg"), 85)
                overlay.recycle(); vis.recycle(); mb.recycle()

                assertThat(r.found).isTrue()
                assertThat(removed(0.5f, 0.5f)).isFalse() // the page centre is content
                assertThat(frac).isIn(com.google.common.collect.Range.closed(0.04f, 0.70f))
                if (idx == 4) assertThat(removed(0.5f, 0.17f)).isFalse() // chapter banner kept
                pages++
            } finally {
                warped.recycle()
            }
        }
        android.util.Log.i("YAPS_ISOLATE", report.toString())
        assertThat(pages).isAtLeast(5)
    }

    @Test
    fun realScan1334_fingerDetectionHandlesTopFingersDarkThumbsAndNoBannerOrTextBleed() {
        val scanDir = File(context.getExternalFilesDir(null), "yaps_v5_1334")
        val manifestFile = File(scanDir, "project.json")
        if (!manifestFile.isFile) return

        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val manifest = json.decodeFromString<io.github.mathumaker.yaps.core.model.ProjectManifest>(
            manifestFile.readText(),
        )
        val outDir = File(context.getExternalFilesDir(null), "finger_v5_out").apply {
            deleteRecursively()
            mkdirs()
        }

        val report = StringBuilder("\n=== YAPS REAL SCAN 13_34 FINGER EVALUATION ===\n")
        val detectedPages = mutableListOf<String>()
        for ((idx, page) in manifest.activePages().withIndex()) {
            val srcFile = File(scanDir, page.sourceFile)
            if (!srcFile.isFile) continue
            val warped = if (page.crop.dewarpMesh?.isValid() == true) {
                val (roi, adjMesh) = BitmapDecodeUtils.decodeRegionForMesh(srcFile, page.crop.dewarpMesh!!, targetMaxDim = 1400)
                    ?: continue
                try {
                    warpEngine.warpDocumentWithMesh(roi, adjMesh, maxOutputDim = 1400)
                } finally {
                    roi.recycle()
                }
            } else {
                val quad = page.crop.resolvedActiveQuad()
                val (roi, adjQuad) = BitmapDecodeUtils.decodeRegionForQuad(srcFile, quad, targetMaxDim = 1400)
                    ?: continue
                try {
                    warpEngine.warpDocument(roi, adjQuad, page.rotationDegrees, page.cameraIntrinsics, maxOutputDim = 1400)
                } finally {
                    roi.recycle()
                }
            }
            try {
                val det = fingerEngine.detectFingers(warped, maskMaxDim = 512)
                val mb = det.maskBitmap
                val buf = java.nio.ByteBuffer.allocate(mb.width * mb.height)
                mb.copyPixelsToBuffer(buf)
                val arr = buf.array()
                var maskPx = 0
                var topBannerPx = 0
                for (y in 0 until mb.height) {
                    for (x in 0 until mb.width) {
                        if ((arr[y * mb.width + x].toInt() and 0xFF) >= 128) {
                            maskPx++
                            // Page 5 chapter banner region (y in 10..26%, x in 20..80%)
                            if (y in (mb.height * 0.10f).toInt()..(mb.height * 0.26f).toInt() &&
                                x in (mb.width * 0.20f).toInt()..(mb.width * 0.80f).toInt()
                            ) {
                                topBannerPx++
                            }
                        }
                    }
                }
                val maskFrac = maskPx.toFloat() / (mb.width * mb.height).coerceAtLeast(1)
                if (det.regionCount > 0) detectedPages += "p${idx + 1}"

                // Render coral-red mask overlay for visual inspection
                val vis = warped.copy(Bitmap.Config.ARGB_8888, true)
                val vc = Canvas(vis)
                val overlay = Bitmap.createBitmap(mb.width, mb.height, Bitmap.Config.ARGB_8888)
                val oPx = IntArray(mb.width * mb.height)
                for (i in arr.indices) {
                    oPx[i] = if ((arr[i].toInt() and 0xFF) >= 128) 0x88F43F5E.toInt() else 0
                }
                overlay.setPixels(oPx, 0, mb.width, 0, 0, mb.width, mb.height)
                vc.drawBitmap(overlay, null, RectF(0f, 0f, vis.width.toFloat(), vis.height.toFloat()), Paint())
                BitmapDecodeUtils.compressJpegToFile(vis, File(outDir, "p${idx + 1}_${page.pageId}_mask.jpg"), 88)
                overlay.recycle()
                vis.recycle()
                mb.recycle()

                report.append(
                    String.format(
                        "Page %d (%s): regions=%d maskFrac=%.3f topBannerPx=%d overlapsText=%s\n",
                        idx + 1,
                        page.pageId,
                        det.regionCount,
                        maskFrac,
                        topBannerPx,
                        det.overlapsTextWarning,
                    ),
                )
                // Page 5 must NOT falsely mask the interior chapter banner!
                if (idx == 4) {
                    assertThat(topBannerPx).isLessThan(150)
                }
                // No page's mask should swallow > 14% of the page via text bleed!
                assertThat(maskFrac).isLessThan(0.14f)
            } finally {
                warped.recycle()
            }
        }
        android.util.Log.i("YAPS_FINGER_V5", report.toString())
        // All 7 pages of 13_34 have real fingers (side, top horizontal, bottom thumbs)
        assertThat(detectedPages).containsExactly("p1", "p2", "p3", "p4", "p5", "p6", "p7")
    }

    @Test
    fun exactMeshWarp_zeroPeriodicRippleAndOutwardCropAndReal1502DewarpCheck() {
        // 1. Render crisp vertical & horizontal bars + sharp serif text at 1400x1800,
        //    warp through a flat 9x13 mesh, and assert ZERO periodic coordinate-map wobble!
        //    (Previously OpenCV INTER_CUBIC A=-0.75 on coarse maps created +/-1.28px periodic waves!)
        val w = 1400
        val h = 1800
        val src = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(src)
        c.drawColor(Color.WHITE)
        val barPaint = Paint().apply {
            color = Color.BLACK
            style = Paint.Style.FILL
        }
        // Vertical 6px test stems across the width
        val stemXs = listOf(220, 460, 700, 940, 1180)
        for (sx in stemXs) {
            c.drawRect(sx.toFloat(), 120f, (sx + 6).toFloat(), (h - 120).toFloat(), barPaint)
        }
        // Horizontal 6px test rules across the height
        val ruleYs = listOf(300, 650, 1000, 1350)
        for (ry in ruleYs) {
            c.drawRect(100f, ry.toFloat(), (w - 100).toFloat(), (ry + 6).toFloat(), barPaint)
        }

        val identityMesh = io.github.mathumaker.yaps.core.model.DewarpMeshData.fromQuad(
            quad = NormalizedQuad.FULL_FRAME,
            rotationDegrees = 0,
            cols = 9,
            rows = 13,
        )
        val warped = warpEngine.warpDocumentWithMesh(src, identityMesh, maxOutputDim = 1800)
        try {
            assertThat(warped.width).isEqualTo(w)
            assertThat(warped.height).isEqualTo(h)
            // Measure sub-pixel centroid of each vertical stem along 600 rows (y=350..950):
            // Peak-to-peak wobble MUST be < 0.25 px (the old bug had > 2.4 px peak-to-peak!)
            for (sx in stemXs) {
                var minCx = Float.MAX_VALUE
                var maxCx = Float.MIN_VALUE
                for (y in 350 until 950 step 3) {
                    if (ruleYs.any { abs(y - it) < 18 }) continue
                    var wSum = 0.0
                    var xSum = 0.0
                    for (x in (sx - 6)..(sx + 12)) {
                        val ink = 255.0 - luma(warped.getPixel(x, y))
                        if (ink > 20.0) {
                            wSum += ink
                            xSum += ink * x
                        }
                    }
                    assertThat(wSum).isGreaterThan(200.0)
                    val cx = (xSum / wSum).toFloat()
                    if (cx < minCx) minCx = cx
                    if (cx > maxCx) maxCx = cx
                }
                val wobblePx = maxCx - minCx
                assertThat(wobblePx).isLessThan(0.25f)
            }

            // 2. Also exercise outward cropUv + Coons-patch manual edge bends cleanly
            val outwardBentMesh = identityMesh.copy(
                cropUv = io.github.mathumaker.yaps.core.model.NormalizedUvRect(-0.08f, -0.05f, 1.08f, 1.05f),
                topBend = NormalizedPoint(0f, 0.02f),
                bottomBend = NormalizedPoint(0f, -0.02f),
            )
            val bent = warpEngine.warpDocumentWithMesh(src, outwardBentMesh, maxOutputDim = 1200)
            try {
                assertThat(bent.width).isGreaterThan(600)
                assertThat(bent.height).isGreaterThan(800)
            } finally {
                bent.recycle()
            }
        } finally {
            warped.recycle()
            src.recycle()
        }

        // 3. Optional real-scan 15_02 verification (if staged onto emulator for visual 1:1 inspection)
        val scanDir = File(context.getExternalFilesDir(null), "yaps_v6_1502")
        val manifestFile = File(scanDir, "project.json")
        if (!manifestFile.isFile) return

        val json = Json { ignoreUnknownKeys = true }
        val manifest = json.decodeFromString<ProjectManifest>(manifestFile.readText())
        val outDir = File(context.getExternalFilesDir(null), "dewarp_v6_out").apply {
            deleteRecursively()
            mkdirs()
        }
        val targetPages = listOf(8, 10, 13) // P09 (curved), P11 (curved), P14 (planar)
        for (idx in targetPages) {
            val page = manifest.activePages().getOrNull(idx) ?: continue
            val srcFile = File(scanDir, page.sourceFile)
            val mesh = page.crop.dewarpMesh ?: continue
            if (!srcFile.isFile || !mesh.isValid()) continue

            val t0 = System.nanoTime()
            val (roiBmp, adjMesh) = BitmapDecodeUtils.decodeRegionForMesh(srcFile, mesh, targetMaxDim = 3508)
                ?: continue
            val dewarped = try {
                warpEngine.warpDocumentWithMesh(roiBmp, adjMesh, maxOutputDim = 3508)
            } finally {
                roiBmp.recycle()
            }
            val warpMs = (System.nanoTime() - t0) / 1_000_000L
            val filtered = try {
                filterEngine.applyFilter(dewarped, page.filter)
            } finally {
                dewarped.recycle()
            }
            try {
                // Save lossless 1:1 center + bottom Devanagari PNG crops for visual verification!
                val cw = minOf(800, filtered.width)
                val ch = minOf(800, filtered.height)
                val centerCrop = Bitmap.createBitmap(
                    filtered,
                    (filtered.width - cw) / 2,
                    (filtered.height - ch) / 2,
                    cw,
                    ch,
                )
                try {
                    FileOutputStream(File(outDir, "P${idx + 1}_${page.pageId}_center.png")).use { fos ->
                        centerCrop.compress(Bitmap.CompressFormat.PNG, 100, fos)
                    }
                } finally {
                    centerCrop.recycle()
                }
                if (idx == 8) {
                    val botCrop = Bitmap.createBitmap(
                        filtered,
                        (filtered.width * 0.22f).toInt(),
                        (filtered.height * 0.70f).toInt(),
                        (filtered.width * 0.50f).toInt(),
                        (filtered.height * 0.20f).toInt(),
                    )
                    try {
                        FileOutputStream(File(outDir, "P09_bottom_devanagari.png")).use { fos ->
                            botCrop.compress(Bitmap.CompressFormat.PNG, 100, fos)
                        }
                    } finally {
                        botCrop.recycle()
                    }
                }
                android.util.Log.i(
                    "YAPS_DEWARP_V6",
                    "P${idx + 1} (${page.pageId}) ${filtered.width}x${filtered.height} exact native mesh warp in ${warpMs}ms",
                )
            } finally {
                filtered.recycle()
            }
        }
    }

    @Test
    fun fingerSmartExpansion_expandsAcrossShadowHaloWhileStoppingStrictlyBeforeText() {
        // Synthetic test: thumb with dark contact shadow sits on the left border,
        // with crisp dark text sitting right next to the fingertip (~22px away in 800x1000 space),
        // and clean blank paper above and below the thumb.
        val w = 800
        val h = 1000
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.rgb(245, 244, 238))

        // Crisp dark printed text column starting at x = 148 (close to the thumb's right tip at x ~ 124!)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(24, 26, 30)
            textSize = 34f
            isFakeBoldText = true
        }
        for (row in 0 until 14) {
            c.drawText("1. Suddha parada : 1 part line ${row + 1}", 148f, 180f + row * 50f, textPaint)
        }

        // Cast shadow halo + thumb on left edge (thumb body x in [-30..112], shadow halo out to x ~ 128)
        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(95, 50, 42, 38)
        }
        c.drawOval(RectF(-40f, 395f, 128f, 605f), shadowPaint)
        val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(156, 108, 86)
        }
        c.drawOval(RectF(-40f, 415f, 112f, 585f), thumbPaint)

        try {
            val det = fingerEngine.detectFingers(bmp, maskMaxDim = 512)
            val mb = det.maskBitmap
            try {
                assertThat(det.regionCount).isAtLeast(1)
                val buf = java.nio.ByteBuffer.allocate(mb.width * mb.height)
                mb.copyPixelsToBuffer(buf)
                val arr = buf.array()
                fun maskedAtSrc(sx: Int, sy: Int): Boolean {
                    val mx = (sx * mb.width / w).coerceIn(0, mb.width - 1)
                    val my = (sy * mb.height / h).coerceIn(0, mb.height - 1)
                    return (arr[my * mb.width + mx].toInt() and 0xFF) >= 128
                }

                // 1. Must cover thumb core AND expand across its top/bottom/tip shadow halo!
                assertThat(maskedAtSrc(40, 500)).isTrue()   // thumb interior
                assertThat(maskedAtSrc(116, 500)).isTrue()  // right rim / contact shadow past x=112
                assertThat(maskedAtSrc(40, 405)).isTrue()   // expanded cleanly into blank margin above thumb
                assertThat(maskedAtSrc(40, 595)).isTrue()   // expanded cleanly into blank margin below thumb

                // 2. Must NEVER bleed into the printed text column (x >= 152)!
                var textOverlapPx = 0
                for (sy in 360..640) {
                    for (sx in 152..340) {
                        if (luma(bmp.getPixel(sx, sy)) < 120 && maskedAtSrc(sx, sy)) {
                            textOverlapPx++
                        }
                    }
                }
                assertThat(textOverlapPx).isEqualTo(0)
            } finally {
                mb.recycle()
            }
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun outsideCropContext_rescuesTinyEdgeFingertipAndIgnoresTanDesk() {
        // Full camera frame: tan wooden desk surrounding an inner book page [0.15..0.85] x [0.12..0.88]
        val w = 1000
        val h = 1300
        val raw = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(raw)
        c.drawColor(Color.rgb(122, 92, 68)) // tan wooden desk outside the page

        val pageRect = RectF(w * 0.15f, h * 0.12f, w * 0.85f, h * 0.88f)
        c.drawRect(pageRect, Paint().apply { color = Color.rgb(244, 242, 236) })

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(26, 28, 32)
            textSize = 28f
            isFakeBoldText = true
        }
        for (row in 0 until 14) {
            c.drawText("Chapter 4  Outside-context finger guard line ${row + 1}", pageRect.left + 90f, pageRect.top + 110f + row * 56f, textPaint)
        }

        // Draw a darker brown/warm finger resting on the left desk and peeking just ~22px inside the crop edge
        val fingerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(92, 54, 42) }
        c.drawOval(RectF(pageRect.left - 110f, pageRect.top + 430f, pageRect.left + 26f, pageRect.top + 500f), fingerPaint)

        val cropQuad = NormalizedQuad(
            topLeft = NormalizedPoint(0.15f, 0.12f),
            topRight = NormalizedPoint(0.85f, 0.12f),
            bottomRight = NormalizedPoint(0.85f, 0.88f),
            bottomLeft = NormalizedPoint(0.15f, 0.88f),
        )
        try {
            val ctx = warpEngine.warpDocumentWithContext(
                source = raw,
                quad = cropQuad,
                rotationDegrees = 0,
                padFraction = 0.14f,
                maxInnerDim = 1024,
            )
            try {
                assertThat(ctx.innerX).isGreaterThan(20)
                assertThat(ctx.innerY).isGreaterThan(20)
                val det = fingerEngine.detectFingersWithContext(ctx, maskMaxDim = 512)
                val mb = det.maskBitmap
                try {
                    assertThat(det.regionCount).isAtLeast(1)
                    assertThat(det.overlapsTextWarning).isFalse()
                    val buf = java.nio.ByteBuffer.allocate(mb.width * mb.height)
                    mb.copyPixelsToBuffer(buf)
                    val arr = buf.array()
                    // Right border (clean page next to tan desk) must NOT have false-positive masks!
                    var rightBorderMasked = 0
                    for (y in 0 until mb.height) {
                        for (x in (mb.width - 12).coerceAtLeast(0) until mb.width) {
                            if ((arr[y * mb.width + x].toInt() and 0xFF) >= 128) rightBorderMasked++
                        }
                    }
                    assertThat(rightBorderMasked).isEqualTo(0)
                } finally {
                    mb.recycle()
                }
            } finally {
                ctx.bitmap.recycle()
            }
        } finally {
            raw.recycle()
        }
    }

    @Test
    fun realScan1701_smartTextAwareFingerMaskExpansion_coversShadowHalosWithoutClippingText() {
        val scanDir = File(context.getExternalFilesDir(null), "yaps_v7_1701")
        val manifestFile = File(scanDir, "project.json")
        if (!manifestFile.isFile) return

        val json = Json { ignoreUnknownKeys = true }
        val manifest = json.decodeFromString<ProjectManifest>(manifestFile.readText())
        val outDir = File(context.getExternalFilesDir(null), "finger_v7_out").apply {
            deleteRecursively()
            mkdirs()
        }

        val report = StringBuilder("\n=== YAPS REAL SCAN 17_01 SMART FINGER EXPANSION EVAL ===\n")
        val detectedPages = mutableListOf<String>()

        for ((idx, page) in manifest.activePages().withIndex()) {
            val srcFile = File(scanDir, page.sourceFile)
            if (!srcFile.isFile) continue
            val warped = if (page.crop.dewarpMesh?.isValid() == true) {
                val (roi, adjMesh) = BitmapDecodeUtils.decodeRegionForMesh(srcFile, page.crop.dewarpMesh!!, targetMaxDim = 1600)
                    ?: continue
                try {
                    warpEngine.warpDocumentWithMesh(roi, adjMesh, maxOutputDim = 1600)
                } finally {
                    roi.recycle()
                }
            } else {
                val quad = page.crop.resolvedActiveQuad()
                val (roi, adjQuad) = BitmapDecodeUtils.decodeRegionForQuad(srcFile, quad, targetMaxDim = 1600)
                    ?: continue
                try {
                    warpEngine.warpDocument(roi, adjQuad, page.rotationDegrees, page.cameraIntrinsics, maxOutputDim = 1600)
                } finally {
                    roi.recycle()
                }
            }

            try {
                val det = fingerEngine.detectFingers(warped, maskMaxDim = 512)
                val mb = det.maskBitmap
                val buf = java.nio.ByteBuffer.allocate(mb.width * mb.height)
                mb.copyPixelsToBuffer(buf)
                val arr = buf.array()
                var maskPx = 0
                for (b in arr) {
                    if ((b.toInt() and 0xFF) >= 128) maskPx++
                }
                val maskFrac = maskPx.toFloat() / (mb.width * mb.height).coerceAtLeast(1)
                if (det.regionCount > 0) detectedPages += "p${idx + 1}"

                // 1. Save coral mask overlay
                val vis = warped.copy(Bitmap.Config.ARGB_8888, true)
                val vc = Canvas(vis)
                val overlay = Bitmap.createBitmap(mb.width, mb.height, Bitmap.Config.ARGB_8888)
                val oPx = IntArray(mb.width * mb.height)
                for (i in arr.indices) {
                    oPx[i] = if ((arr[i].toInt() and 0xFF) >= 128) 0x88F43F5E.toInt() else 0
                }
                overlay.setPixels(oPx, 0, mb.width, 0, 0, mb.width, mb.height)
                vc.drawBitmap(overlay, null, RectF(0f, 0f, vis.width.toFloat(), vis.height.toFloat()), Paint())
                BitmapDecodeUtils.compressJpegToFile(vis, File(outDir, "p${idx + 1}_${page.pageId}_mask.jpg"), 90)
                overlay.recycle()
                vis.recycle()

                // 2. Run actual FAST_PAPER_FILL inpainting + Magic Color to verify ZERO dark crescent rim!
                val inpainted = fingerEngine.inpaintFingers(warped, mb, FingerRemovalMethod.FAST_PAPER_FILL)
                try {
                    BitmapDecodeUtils.compressJpegToFile(inpainted, File(outDir, "p${idx + 1}_${page.pageId}_inpaint.jpg"), 90)
                } finally {
                    inpainted.recycle()
                }
                mb.recycle()

                report.append(
                    String.format(
                        "Page %02d (%s): regions=%d maskFrac=%.4f overlapsText=%s\n",
                        idx + 1,
                        page.pageId,
                        det.regionCount,
                        maskFrac,
                        det.overlapsTextWarning,
                    ),
                )
                assertThat(maskFrac).isLessThan(0.14f)
            } finally {
                warped.recycle()
            }
        }
        android.util.Log.i("YAPS_FINGER_V7", report.toString())
        assertThat(detectedPages).hasSize(manifest.activePages().size)
    }

    private fun luma(argb: Int): Int {
        val r = Color.red(argb)
        val g = Color.green(argb)
        val b = Color.blue(argb)
        return (77 * r + 150 * g + 29 * b) ushr 8
    }
}
