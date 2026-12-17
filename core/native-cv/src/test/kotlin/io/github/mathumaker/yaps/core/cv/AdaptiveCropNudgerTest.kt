/*
 * YAPS — AdaptiveCropNudger Unit Tests (Apache-2.0)
 *
 * Verifies:
 *   - Per-parity (even/odd) isolation on open-book scans (Tier 1 candidate re-select + Tier 2 damped edge nudge)
 *   - RAW sensor coordinate invariance across accelerometer 180-degree flips
 *   - Silence (0 nudges) on noisy, micro-tweak, high-variance, and outward-expanding edits
 *   - Protection of manualEdited, dewarpMesh != null, PENDING, alreadyNudged, dismissed parity, and earlier pages
 *   - Tier 1 8-degree edge tilt guard (rejects diagonal candidates) & non-violated edge guard
 *   - Tier 2 strict anomaly gate (requires BOTH frame-rail contact AND span excess) + perspective tilt preservation
 *   - Accepted-page outer bound calibration & zero feedback loop from auto-nudged pages
 */
package io.github.mathumaker.yaps.core.cv

import com.google.common.truth.Truth.assertThat
import io.github.mathumaker.yaps.core.model.AsyncStageStatus
import io.github.mathumaker.yaps.core.model.CandidateColorToken
import io.github.mathumaker.yaps.core.model.CandidateSource
import io.github.mathumaker.yaps.core.model.CropCandidate
import io.github.mathumaker.yaps.core.model.CropData
import io.github.mathumaker.yaps.core.model.DewarpEngineMode
import io.github.mathumaker.yaps.core.model.DewarpMeshData
import io.github.mathumaker.yaps.core.model.NormalizedPoint
import io.github.mathumaker.yaps.core.model.NormalizedQuad
import io.github.mathumaker.yaps.core.model.PageEntry
import org.junit.Test
import kotlin.math.abs

class AdaptiveCropNudgerTest {

    private fun rectQuad(l: Float, r: Float, t: Float = 0.08f, b: Float = 0.92f): NormalizedQuad =
        NormalizedQuad(
            topLeft = NormalizedPoint(l, t),
            topRight = NormalizedPoint(r, t),
            bottomRight = NormalizedPoint(r, b),
            bottomLeft = NormalizedPoint(l, b),
        )

    private fun cand(id: String, quad: NormalizedQuad, conf: Float = 0.9f): CropCandidate =
        CropCandidate(
            id = id,
            source = CandidateSource.MULTI_CHANNEL_PRIMARY,
            colorToken = CandidateColorToken.CANDIDATE_CYAN,
            confidence = conf,
            quad = quad,
            label = id,
        )

    private fun makePage(
        index: Int,
        cands: List<CropCandidate>,
        activeCandidateId: String? = cands.firstOrNull()?.id,
        customQuad: NormalizedQuad? = null,
        manualEdited: Boolean = false,
        status: AsyncStageStatus = AsyncStageStatus.READY,
        dewarpMesh: DewarpMeshData? = null,
        rotationDegrees: Int = 0,
    ): PageEntry = PageEntry(
        pageId = "p$index",
        order = index,
        sourceFile = "source/p$index.jpg",
        rotationDegrees = rotationDegrees,
        crop = CropData(
            status = status,
            activeCandidateId = activeCandidateId,
            candidates = cands,
            dewarpMesh = dewarpMesh,
            customQuad = customQuad,
            manualEdited = manualEdited,
        ),
    )

    @Test
    fun consistentEvenParityBookScan_nudgesOnlyRemainingEvenPagesLeavingOddUntouched() {
        val railSpread = rectQuad(l = 0.005f, r = 0.855f)
        val cleanSingle = rectQuad(l = 0.120f, r = 0.855f)
        val tiltedRailSpread = NormalizedQuad(
            topLeft = NormalizedPoint(0.016f, 0.08f),
            topRight = NormalizedPoint(0.855f, 0.08f),
            bottomRight = NormalizedPoint(0.855f, 0.92f),
            bottomLeft = NormalizedPoint(0.002f, 0.92f),
        ) // mean L = 0.009 (< 0.03), tilt dx = -0.014, W = 0.846
        val alreadyGood = rectQuad(l = 0.125f, r = 0.855f)

        val pages = listOf(
            // Parity 0 edits (indices 0 & 2)
            makePage(0, listOf(cand("c0", railSpread)), customQuad = rectQuad(0.118f, 0.855f), manualEdited = true),
            // Parity 1 unedited pages (must never be touched!)
            makePage(1, listOf(cand("c0", rectQuad(0.14f, 0.90f)))),
            makePage(2, listOf(cand("c0", railSpread)), customQuad = rectQuad(0.122f, 0.855f), manualEdited = true),
            makePage(3, listOf(cand("c0", railSpread), cand("c1", cleanSingle))),
            // Index 4 (parity 0): Tier 1 candidate re-select should pick c1!
            makePage(4, listOf(cand("c0", railSpread), cand("c1", cleanSingle))),
            // Index 5 (parity 1): rail-glued too, but opposite parity -> MUST stay untouched!
            makePage(5, listOf(cand("c0", railSpread), cand("c1", cleanSingle))),
            // Index 6 (parity 0): no alternate candidate, rail-glued + wide -> Tier 2 edge nudge!
            makePage(6, listOf(cand("c0", tiltedRailSpread))),
            // Index 7 (parity 1): rail-glued, opposite parity -> untouched
            makePage(7, listOf(cand("c0", tiltedRailSpread))),
            // Index 8 (parity 0): already good single-page crop -> MUST stay untouched!
            makePage(8, listOf(cand("c0", alreadyGood))),
            makePage(9, listOf(cand("c0", rectQuad(0.14f, 0.90f)))),
        )

        val plan = AdaptiveCropNudger.computeNudges(activePages = pages, triggerPageIndex = 2)

        assertThat(plan.parity).isEqualTo(0)
        assertThat(plan.edgePriors.keys).containsExactly(AdaptiveCropNudger.EDGE_LEFT)
        assertThat(plan.nudges.map { it.pageId }).containsExactly("p4", "p6").inOrder()

        // Verify Tier 1 (p4): switches candidate cleanly with manualEdited = false
        val p4Nudge = plan.nudges[0]
        assertThat(p4Nudge.tier).isEqualTo(AdaptiveCropNudger.NudgeTier.CANDIDATE_RESELECT)
        assertThat(p4Nudge.selectedCandidateId).isEqualTo("c1")
        assertThat(p4Nudge.updatedCrop.manualEdited).isFalse()
        assertThat(p4Nudge.updatedCrop.activeCandidateId).isEqualTo("c1")
        assertThat(p4Nudge.updatedCrop.resolvedActiveQuad()).isEqualTo(cleanSingle)

        // Verify Tier 2 (p6): damped 0.80x inward shift preserving left-edge perspective tilt
        val p6Nudge = plan.nudges[1]
        assertThat(p6Nudge.tier).isEqualTo(AdaptiveCropNudger.NudgeTier.EDGE_NUDGE)
        assertThat(p6Nudge.selectedCandidateId).isNull()
        assertThat(p6Nudge.updatedCrop.resolvedActiveQuad()).isEqualTo(p6Nudge.nudgedQuad)
        // Expected shift: targetMed = 0.120, curL = 0.009, gap = 0.111, damped = 0.80 * 0.111 = 0.0888
        val expectedShift = 0.80f * (0.120f - 0.009f)
        assertThat(p6Nudge.nudgedQuad.topLeft.x).isWithin(1e-3f).of(0.016f + expectedShift)
        assertThat(p6Nudge.nudgedQuad.bottomLeft.x).isWithin(1e-3f).of(0.002f + expectedShift)
        // Perspective tilt (topLeft.x - bottomLeft.x = 0.014) preserved verbatim!
        val origTilt = tiltedRailSpread.topLeft.x - tiltedRailSpread.bottomLeft.x
        val newTilt = p6Nudge.nudgedQuad.topLeft.x - p6Nudge.nudgedQuad.bottomLeft.x
        assertThat(newTilt).isWithin(1e-4f).of(origTilt)
        // Non-violated right edge untouched!
        assertThat(p6Nudge.nudgedQuad.topRight.x).isWithin(1e-4f).of(0.855f)
        assertThat(p6Nudge.nudgedQuad.bottomRight.x).isWithin(1e-4f).of(0.855f)
    }

    @Test
    fun accelerometer180FlippedPages_stayConsistentInRawSensorSpace() {
        val railSpread = rectQuad(l = 0.005f, r = 0.860f)
        val singlePage = rectQuad(l = 0.125f, r = 0.860f)

        val pages = listOf(
            // Even pages alternate rot=0 and rot=180, yet RAW sensor edge L is consistently 0.005 -> 0.125
            makePage(0, listOf(cand("c0", railSpread)), customQuad = singlePage, manualEdited = true, rotationDegrees = 0),
            makePage(1, listOf(cand("c0", rectQuad(0.14f, 0.90f))), rotationDegrees = 0),
            makePage(2, listOf(cand("c0", railSpread)), customQuad = singlePage, manualEdited = true, rotationDegrees = 180),
            makePage(3, listOf(cand("c0", rectQuad(0.14f, 0.90f))), rotationDegrees = 180),
            makePage(4, listOf(cand("c0", railSpread), cand("c1", singlePage)), rotationDegrees = 180),
            makePage(5, listOf(cand("c0", rectQuad(0.14f, 0.90f))), rotationDegrees = 0),
            makePage(6, listOf(cand("c0", railSpread)), rotationDegrees = 0),
        )

        val plan = AdaptiveCropNudger.computeNudges(activePages = pages, triggerPageIndex = 2)
        assertThat(plan.nudges.map { it.pageId }).containsExactly("p4", "p6").inOrder()
        assertThat(plan.nudges[0].tier).isEqualTo(AdaptiveCropNudger.NudgeTier.CANDIDATE_RESELECT)
        assertThat(plan.nudges[1].tier).isEqualTo(AdaptiveCropNudger.NudgeTier.EDGE_NUDGE)
    }

    @Test
    fun noisyMicroHighVarianceAndOutwardEdits_produceZeroNudges() {
        val railSpread = rectQuad(l = 0.005f, r = 0.860f)
        val single = rectQuad(l = 0.120f, r = 0.860f)

        // 1. Mixed-sign noisy edits -> 0 nudges
        val mixedPages = listOf(
            makePage(0, listOf(cand("c0", rectQuad(0.08f, 0.92f))), customQuad = rectQuad(0.14f, 0.92f), manualEdited = true),
            makePage(1, listOf(cand("c0", rectQuad(0.10f, 0.90f)))),
            makePage(2, listOf(cand("c0", rectQuad(0.12f, 0.92f))), customQuad = rectQuad(0.06f, 0.92f), manualEdited = true),
            makePage(3, listOf(cand("c0", rectQuad(0.10f, 0.90f)))),
            makePage(4, listOf(cand("c0", rectQuad(0.08f, 0.92f))), customQuad = rectQuad(0.14f, 0.92f), manualEdited = true),
            makePage(5, listOf(cand("c0", rectQuad(0.10f, 0.90f)))),
            makePage(6, listOf(cand("c0", railSpread), cand("c1", single))),
        )
        assertThat(AdaptiveCropNudger.computeNudges(mixedPages, triggerPageIndex = 4).nudges).isEmpty()

        // 2. Tiny micro-tweaks (|delta| < 0.025) -> 0 nudges
        val microPages = listOf(
            makePage(0, listOf(cand("c0", rectQuad(0.10f, 0.90f))), customQuad = rectQuad(0.118f, 0.90f), manualEdited = true),
            makePage(1, listOf(cand("c0", rectQuad(0.10f, 0.90f)))),
            makePage(2, listOf(cand("c0", rectQuad(0.10f, 0.90f))), customQuad = rectQuad(0.120f, 0.90f), manualEdited = true),
            makePage(3, listOf(cand("c0", rectQuad(0.10f, 0.90f)))),
            makePage(4, listOf(cand("c0", railSpread), cand("c1", single))),
        )
        assertThat(AdaptiveCropNudger.computeNudges(microPages, triggerPageIndex = 2).nudges).isEmpty()

        // 3. High target variance (targetStd > 0.045) -> 0 nudges
        val highVarPages = listOf(
            makePage(0, listOf(cand("c0", railSpread)), customQuad = rectQuad(0.06f, 0.86f), manualEdited = true),
            makePage(1, listOf(cand("c0", rectQuad(0.10f, 0.90f)))),
            makePage(2, listOf(cand("c0", railSpread)), customQuad = rectQuad(0.24f, 0.86f), manualEdited = true),
            makePage(3, listOf(cand("c0", rectQuad(0.10f, 0.90f)))),
            makePage(4, listOf(cand("c0", railSpread), cand("c1", single))),
        )
        assertThat(AdaptiveCropNudger.computeNudges(highVarPages, triggerPageIndex = 2).nudges).isEmpty()

        // 4. Outward expansion (L moving left, R moving right) -> NEVER auto-expands into desk!
        val outwardPages = listOf(
            makePage(0, listOf(cand("c0", rectQuad(0.18f, 0.85f))), customQuad = rectQuad(0.05f, 0.85f), manualEdited = true),
            makePage(1, listOf(cand("c0", rectQuad(0.10f, 0.90f)))),
            makePage(2, listOf(cand("c0", rectQuad(0.18f, 0.85f))), customQuad = rectQuad(0.06f, 0.85f), manualEdited = true),
            makePage(3, listOf(cand("c0", rectQuad(0.10f, 0.90f)))),
            makePage(4, listOf(cand("c0", rectQuad(0.18f, 0.85f)), cand("c1", rectQuad(0.055f, 0.85f)))),
        )
        assertThat(AdaptiveCropNudger.computeNudges(outwardPages, triggerPageIndex = 2).nudges).isEmpty()
    }

    @Test
    fun neverTouchesManualEditedDewarpedPendingEarlierAlreadyNudgedOrDismissedPages() {
        val railSpread = rectQuad(l = 0.005f, r = 0.855f)
        val cleanSingle = rectQuad(l = 0.120f, r = 0.855f)
        val mesh = DewarpMeshData.fromQuad(cleanSingle, mode = DewarpEngineMode.CLASSICAL_SPLINE)

        val pages = listOf(
            // Index 0 (earlier than triggerPageIndex=4, unedited rail-glued) -> MUST NOT be touched!
            makePage(0, listOf(cand("c0", railSpread), cand("c1", cleanSingle))),
            makePage(1, listOf(cand("c0", rectQuad(0.12f, 0.88f)))),
            // Index 2 & 4: training edits
            makePage(2, listOf(cand("c0", railSpread)), customQuad = cleanSingle, manualEdited = true),
            makePage(3, listOf(cand("c0", rectQuad(0.12f, 0.88f)))),
            makePage(4, listOf(cand("c0", railSpread)), customQuad = cleanSingle, manualEdited = true),
            makePage(5, listOf(cand("c0", rectQuad(0.12f, 0.88f)))),
            // Index 6: already manually edited -> skip
            makePage(6, listOf(cand("c0", railSpread), cand("c1", cleanSingle)), customQuad = rectQuad(0.04f, 0.855f), manualEdited = true),
            makePage(7, listOf(cand("c0", rectQuad(0.12f, 0.88f)))),
            // Index 8: has DewarpMesh -> skip
            makePage(8, listOf(cand("c0", railSpread), cand("c1", cleanSingle)), dewarpMesh = mesh),
            makePage(9, listOf(cand("c0", rectQuad(0.12f, 0.88f)))),
            // Index 10: still PENDING boxing -> skip
            makePage(10, listOf(cand("c0", railSpread), cand("c1", cleanSingle)), status = AsyncStageStatus.PENDING),
            makePage(11, listOf(cand("c0", rectQuad(0.12f, 0.88f)))),
            // Index 12: already nudged -> skip when passed in alreadyNudgedPageIds
            makePage(12, listOf(cand("c0", railSpread), cand("c1", cleanSingle))),
            makePage(13, listOf(cand("c0", rectQuad(0.12f, 0.88f)))),
            // Index 14: clean eligible target -> ONLY this one should be nudged!
            makePage(14, listOf(cand("c0", railSpread), cand("c1", cleanSingle))),
        )

        val plan = AdaptiveCropNudger.computeNudges(
            activePages = pages,
            triggerPageIndex = 4,
            alreadyNudgedPageIds = setOf("p12"),
        )
        assertThat(plan.nudges.map { it.pageId }).containsExactly("p14")

        // When parity 0 is dismissed (after Undo), even p14 is NOT nudged!
        val dismissedPlan = AdaptiveCropNudger.computeNudges(
            activePages = pages,
            triggerPageIndex = 4,
            dismissedParities = setOf(0),
        )
        assertThat(dismissedPlan.nudges).isEmpty()
    }

    @Test
    fun tier1TiltGuardRejectsDiagonalCandidateAndSelectsCleanAlternative() {
        val railSpread = rectQuad(l = 0.005f, r = 0.860f)
        val target = rectQuad(l = 0.130f, r = 0.860f)
        // Diagonal candidate: mean L = 0.130 (exact match!), but left edge runs (0.24, 0.08) -> (0.02, 0.92),
        // tilt angle = atan2(0.84, -0.22) => ~14.7 deg off vertical (> 8 deg limit)!
        val diagonalCand = NormalizedQuad(
            topLeft = NormalizedPoint(0.24f, 0.08f),
            topRight = NormalizedPoint(0.86f, 0.08f),
            bottomRight = NormalizedPoint(0.86f, 0.92f),
            bottomLeft = NormalizedPoint(0.02f, 0.92f),
        )
        // Clean candidate: slightly less close (mean L = 0.115), tilt ~1.4 deg (<= 8 deg)
        val cleanCand = NormalizedQuad(
            topLeft = NormalizedPoint(0.125f, 0.08f),
            topRight = NormalizedPoint(0.86f, 0.08f),
            bottomRight = NormalizedPoint(0.86f, 0.92f),
            bottomLeft = NormalizedPoint(0.105f, 0.92f),
        )

        assertThat(AdaptiveCropNudger.maxEdgeTiltDiffDeg(railSpread, diagonalCand)).isGreaterThan(8.0)
        assertThat(AdaptiveCropNudger.maxEdgeTiltDiffDeg(railSpread, cleanCand)).isLessThan(8.0)

        val pages = listOf(
            makePage(0, listOf(cand("c0", railSpread)), customQuad = target, manualEdited = true),
            makePage(1, listOf(cand("c0", rectQuad(0.12f, 0.88f)))),
            makePage(2, listOf(cand("c0", railSpread)), customQuad = target, manualEdited = true),
            makePage(3, listOf(cand("c0", rectQuad(0.12f, 0.88f)))),
            // p4 has diagonal c1 + clean c2 -> MUST skip diagonal c1 and pick clean c2!
            makePage(4, listOf(cand("c0", railSpread), cand("c1_diag", diagonalCand), cand("c2_clean", cleanCand))),
            makePage(5, listOf(cand("c0", rectQuad(0.12f, 0.88f)))),
            // p6 is off-rail (0.04) with ONLY diagonal c1 -> diagonal rejected AND off-rail blocks Tier 2 -> untouched!
            makePage(6, listOf(cand("c0", rectQuad(0.045f, 0.860f)), cand("c1_diag", diagonalCand))),
        )

        val plan = AdaptiveCropNudger.computeNudges(activePages = pages, triggerPageIndex = 2)
        assertThat(plan.nudges.map { it.pageId }).containsExactly("p4")
        assertThat(plan.nudges[0].tier).isEqualTo(AdaptiveCropNudger.NudgeTier.CANDIDATE_RESELECT)
        assertThat(plan.nudges[0].selectedCandidateId).isEqualTo("c2_clean")
    }

    @Test
    fun tier2StrictAnomalyGate_requiresBothOnRailAndSpanExcess() {
        val railWide = rectQuad(l = 0.005f, r = 0.860f) // W = 0.855
        val target = rectQuad(l = 0.130f, r = 0.860f)   // W = 0.730

        val pages = listOf(
            makePage(0, listOf(cand("c0", railWide)), customQuad = target, manualEdited = true),
            makePage(1, listOf(cand("c0", rectQuad(0.12f, 0.88f)))),
            makePage(2, listOf(cand("c0", railWide)), customQuad = target, manualEdited = true),
            makePage(3, listOf(cand("c0", rectQuad(0.12f, 0.88f)))),
            // p4: wide (W=0.815 > 0.730 + 1.5*0.025) & large gap (0.085), BUT NOT on rail (L=0.045 >= 0.03) -> skip Tier 2!
            makePage(4, listOf(cand("c0", rectQuad(l = 0.045f, r = 0.860f)))),
            makePage(5, listOf(cand("c0", rectQuad(0.12f, 0.88f)))),
            // p6: ON rail (L=0.010 < 0.03) & large gap (0.120), BUT NOT wide (W=0.720 <= medW + 1.5*stdW) -> skip Tier 2!
            makePage(6, listOf(cand("c0", rectQuad(l = 0.010f, r = 0.730f)))),
            makePage(7, listOf(cand("c0", rectQuad(0.12f, 0.88f)))),
            // p8: BOTH on rail (L=0.008 < 0.03) AND wide (W=0.852 > 0.7675) -> Tier 2 fires!
            makePage(8, listOf(cand("c0", rectQuad(l = 0.008f, r = 0.860f)))),
        )

        val plan = AdaptiveCropNudger.computeNudges(activePages = pages, triggerPageIndex = 2)
        assertThat(plan.nudges.map { it.pageId }).containsExactly("p8")
        assertThat(plan.nudges[0].tier).isEqualTo(AdaptiveCropNudger.NudgeTier.EDGE_NUDGE)
        // Check shift cap (<= 0.14) and damping (0.80 * (0.130 - 0.008) = 0.0976)
        val nudgedL = AdaptiveCropNudger.edgesOfQuad(plan.nudges[0].nudgedQuad)[AdaptiveCropNudger.EDGE_LEFT]
        assertThat(abs(nudgedL - (0.008 + 0.80 * 0.122))).isLessThan(1e-3)
    }

    @Test
    fun candidateSwitchEditsTeachPrior_andAlreadyNudgedPagesNeverFeedBack() {
        val railRight = rectQuad(l = 0.140f, r = 0.995f)
        val cleanRight = rectQuad(l = 0.140f, r = 0.860f)

        // User tapped candidate dot c1 (manualEdited = false!) on odd pages p1 and p3
        val pages = listOf(
            makePage(0, listOf(cand("c0", rectQuad(0.12f, 0.88f)))),
            makePage(1, listOf(cand("c0", railRight), cand("c1", cleanRight)), activeCandidateId = "c1"),
            makePage(2, listOf(cand("c0", rectQuad(0.12f, 0.88f)))),
            makePage(3, listOf(cand("c0", railRight), cand("c1", cleanRight)), activeCandidateId = "c1"),
            makePage(4, listOf(cand("c0", rectQuad(0.12f, 0.88f)))),
            makePage(5, listOf(cand("c0", railRight), cand("c1", cleanRight))),
        )

        val plan = AdaptiveCropNudger.computeNudges(activePages = pages, triggerPageIndex = 3)
        assertThat(plan.parity).isEqualTo(1)
        assertThat(plan.edgePriors.keys).containsExactly(AdaptiveCropNudger.EDGE_RIGHT)
        assertThat(plan.nudges.map { it.pageId }).containsExactly("p5")
        assertThat(plan.nudges[0].selectedCandidateId).isEqualTo("c1")

        // Now verify zero feedback loop: if p3 was actually auto-nudged (in alreadyNudgedPageIds),
        // only 1 real user edit (p1) remains -> below minSamples=2 -> ZERO nudges!
        val noFeedback = AdaptiveCropNudger.computeNudges(
            activePages = pages,
            triggerPageIndex = 3,
            alreadyNudgedPageIds = setOf("p3"),
        )
        assertThat(noFeedback.nudges).isEmpty()
    }

    @Test
    fun acceptedPagesCalibrateSafeOuterEnvelope_andTier2CapsShiftAt014() {
        val railSpread = rectQuad(l = 0.005f, r = 0.860f)
        val editedSingle = rectQuad(l = 0.140f, r = 0.860f)
        // Accepted pages naturally have L around 0.095..0.110, W around 0.755..0.765
        val accepted1 = rectQuad(l = 0.095f, r = 0.860f)
        val accepted2 = rectQuad(l = 0.105f, r = 0.860f)
        // Remaining page p8 has L = 0.098 (inside accepted envelope, even though 0.042 away from targetMed=0.140!)
        // and even has a tighter c1 -> MUST stay untouched because safeAcceptedOuter protects it!
        val similarToAccepted = rectQuad(l = 0.098f, r = 0.860f)

        val pages = listOf(
            makePage(0, listOf(cand("c0", accepted1))),
            makePage(1, listOf(cand("c0", rectQuad(0.12f, 0.88f)))),
            makePage(2, listOf(cand("c0", accepted2))),
            makePage(3, listOf(cand("c0", rectQuad(0.12f, 0.88f)))),
            makePage(4, listOf(cand("c0", railSpread)), customQuad = editedSingle, manualEdited = true),
            makePage(5, listOf(cand("c0", rectQuad(0.12f, 0.88f)))),
            makePage(6, listOf(cand("c0", railSpread)), customQuad = editedSingle, manualEdited = true),
            makePage(7, listOf(cand("c0", rectQuad(0.12f, 0.88f)))),
            makePage(8, listOf(cand("c0", similarToAccepted), cand("c1", editedSingle))),
        )

        val plan = AdaptiveCropNudger.computeNudges(activePages = pages, triggerPageIndex = 6)
        assertThat(plan.edgePriors.keys).containsExactly(AdaptiveCropNudger.EDGE_LEFT)
        assertThat(plan.nudges).isEmpty()

        // Also test Tier 2 shift cap <= 0.14 when target is far inward (L: 0.005 -> 0.250, gap=0.245, 0.8*0.245=0.196 > 0.14)
        val deepTarget = rectQuad(l = 0.250f, r = 0.900f)
        val wideRail = rectQuad(l = 0.005f, r = 0.900f)
        val capPages = listOf(
            makePage(0, listOf(cand("c0", wideRail)), customQuad = deepTarget, manualEdited = true),
            makePage(1, listOf(cand("c0", rectQuad(0.12f, 0.88f)))),
            makePage(2, listOf(cand("c0", wideRail)), customQuad = deepTarget, manualEdited = true),
            makePage(3, listOf(cand("c0", rectQuad(0.12f, 0.88f)))),
            makePage(4, listOf(cand("c0", wideRail))),
        )
        val capPlan = AdaptiveCropNudger.computeNudges(activePages = capPages, triggerPageIndex = 2)
        assertThat(capPlan.nudges).hasSize(1)
        assertThat(capPlan.nudges[0].tier).isEqualTo(AdaptiveCropNudger.NudgeTier.EDGE_NUDGE)
        val nudgedL = AdaptiveCropNudger.edgesOfQuad(capPlan.nudges[0].nudgedQuad)[AdaptiveCropNudger.EDGE_LEFT]
        assertThat(abs(nudgedL - (0.005 + 0.14))).isLessThan(1e-3)
    }
}
