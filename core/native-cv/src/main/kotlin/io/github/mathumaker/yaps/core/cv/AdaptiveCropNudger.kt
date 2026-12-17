/*
 * YAPS — Left/Right-Aware Per-Parity Adaptive Crop Nudger (Apache-2.0)
 *
 * Pure Kotlin (shared by Android and :desktop:engine) conservative geometry prior engine:
 *   1. Operates strictly in RAW sensor normalized [0, 1]^2 coordinates so accidental
 *      accelerometer 180-degree display flips never confuse left vs right book edges.
 *   2. Learns per-parity (`pageIndex % 2`) edge priors from the user's manual crop edits
 *      and calibrates safe outer bounds + expected page width/height from already-reviewed
 *      unedited pages of the same parity.
 *   3. Strict consistency gate: requires >= 2 consistent inward edits on the same edge
 *      (|delta| >= 0.025, >= 85% same inward sign, |medianDelta| >= 0.035, robust MAD std <= 0.045).
 *      Stays 100% silent on noisy/random micro-tweaks and never expands outward into desk.
 *   4. Two-tier conservative application ONLY on remaining unedited READY flat-crop pages
 *      (`pageIndex > triggerPageIndex`, `!manualEdited`, `dewarpMesh == null`):
 *        - Tier 1 (Candidate Re-Selection): switches to an existing CV-verified candidate
 *          in `candidates[1..3]` when `c0` violates the prior and the alternate candidate
 *          matches `c0`'s edge tilt within 8 deg, keeps non-violated edges within 0.06,
 *          and moves violated edge(s) >= 0.025 closer without overshooting > 0.07.
 *        - Tier 2 (Anomaly-Gated Edge Nudge): only when the violated edge is BOTH glued to a
 *          frame rail (< 0.03 / > 0.97) AND the page span exceeds the learned envelope
 *          (`spanExcess > 0`), applies a damped (0.80x, capped <= 0.14) inward shift while
 *          preserving corner perspective tilt.
 */
package io.github.mathumaker.yaps.core.cv

import io.github.mathumaker.yaps.core.model.AsyncStageStatus
import io.github.mathumaker.yaps.core.model.CropCandidate
import io.github.mathumaker.yaps.core.model.CropData
import io.github.mathumaker.yaps.core.model.NormalizedPoint
import io.github.mathumaker.yaps.core.model.NormalizedQuad
import io.github.mathumaker.yaps.core.model.PageEntry
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min

object AdaptiveCropNudger {

    const val EDGE_LEFT = 0
    const val EDGE_RIGHT = 1
    const val EDGE_TOP = 2
    const val EDGE_BOTTOM = 3

    const val MIN_SIGNIFICANT_EDITS = 2
    private const val MIN_EDIT_DELTA = 0.025
    private const val MIN_SIGN_CONSISTENCY = 0.85
    private const val MIN_MEDIAN_DELTA = 0.035
    private const val MAX_TARGET_STD = 0.045
    private const val MIN_TARGET_STD = 0.015
    private const val MIN_SPAN_STD = 0.025
    private const val MAD_TO_STD = 1.4826

    private const val RAIL_LOW_THRESHOLD = 0.03
    private const val RAIL_HIGH_THRESHOLD = 0.97
    private const val BEYOND_ACCEPTED_MARGIN = 0.015
    private const val TIER1_MIN_GAP = 0.035
    private const val TIER2_MIN_GAP = 0.04
    private const val TIER1_MAX_NON_VIOLATED_DRIFT = 0.06
    private const val TIER1_MAX_TILT_DIFF_DEG = 8.0
    private const val TIER1_MIN_ERR_REDUCTION = 0.025
    private const val TIER1_MAX_OVERSHOOT = 0.07
    private const val TIER1_MAX_VIOLATED_REGRESSION = 0.03
    private const val TIER2_DAMPING = 0.80
    private const val TIER2_MAX_SHIFT = 0.14
    private const val MIN_NUDGED_AREA = 0.05f
    private const val MIN_EFFECTIVE_CORNER_MOVE = 0.01f

    enum class NudgeTier {
        CANDIDATE_RESELECT,
        EDGE_NUDGE,
    }

    data class EdgePrior(
        val edgeIndex: Int,
        /** +1 for inward LEFT/TOP, -1 for inward RIGHT/BOTTOM. */
        val direction: Int,
        val targetMedian: Double,
        val targetStd: Double,
        val deltaMedian: Double,
        val significantEdits: Int,
        val railFraction: Double,
        val safeAcceptedOuter: Double,
        val medianWidth: Double,
        val stdWidth: Double,
        val medianHeight: Double,
        val stdHeight: Double,
    )

    data class PlannedPageNudge(
        val pageId: String,
        val pageIndex: Int,
        val parity: Int,
        val tier: NudgeTier,
        val updatedCrop: CropData,
        val selectedCandidateId: String?,
        val nudgedQuad: NormalizedQuad,
    )

    data class NudgePlan(
        val parity: Int,
        val edgePriors: Map<Int, EdgePrior>,
        val nudges: List<PlannedPageNudge>,
    )

    private data class EditSample(
        val c0Edges: DoubleArray,
        val gtEdges: DoubleArray,
    )

    private data class EdgeViolation(
        val signedGap: Double,
        val prior: EdgePrior,
    )

    /**
     * Learns the per-parity geometry prior from [activePages] for `triggerPageIndex % 2` and
     * computes conservative crop adjustments for remaining unedited pages (`index > triggerPageIndex`).
     *
     * @param activePages Ordered active pages of the scan (0-based list index defines parity).
     * @param triggerPageIndex 0-based index in [activePages] of the page the user just edited.
     * @param alreadyNudgedPageIds Pages previously adjusted by this nudger (excluded from both
     *   training and re-nudging so auto-nudges never feed back into the prior).
     * @param dismissedParities Parities for which the user tapped Undo in this session.
     * @param minSamples Minimum number of consistent inward edits required on an edge.
     */
    fun computeNudges(
        activePages: List<PageEntry>,
        triggerPageIndex: Int,
        alreadyNudgedPageIds: Set<String> = emptySet(),
        dismissedParities: Set<Int> = emptySet(),
        minSamples: Int = MIN_SIGNIFICANT_EDITS,
    ): NudgePlan {
        if (triggerPageIndex !in activePages.indices) {
            return NudgePlan(parity = 0, edgePriors = emptyMap(), nudges = emptyList())
        }
        val parity = triggerPageIndex % 2
        if (parity in dismissedParities) {
            return NudgePlan(parity = parity, edgePriors = emptyMap(), nudges = emptyList())
        }

        val edits = mutableListOf<EditSample>()
        val acceptedEdges = mutableListOf<DoubleArray>()

        for (idx in activePages.indices) {
            if (idx % 2 != parity) continue
            val page = activePages[idx]
            if (page.pageId in alreadyNudgedPageIds) continue
            val crop = page.crop
            if (crop.candidates.isEmpty()) continue
            if (crop.dewarpMesh?.isValid() == true) continue

            val c0 = crop.candidates.first()
            val c0Edges = edgesOfQuad(c0.quad)

            val userEditedQuad: NormalizedQuad? = when {
                crop.manualEdited && crop.customQuad != null -> crop.customQuad
                !crop.manualEdited &&
                    crop.activeCandidateId != null &&
                    crop.activeCandidateId != c0.id &&
                    crop.activeCandidateId != CropData.TEXT_UNSKEW_CANDIDATE_ID -> {
                    crop.candidates.firstOrNull { it.id == crop.activeCandidateId }?.quad
                }
                else -> null
            }

            if (userEditedQuad != null) {
                edits.add(EditSample(c0Edges = c0Edges, gtEdges = edgesOfQuad(userEditedQuad)))
            } else if (
                idx <= triggerPageIndex &&
                crop.status == AsyncStageStatus.READY &&
                !crop.manualEdited &&
                (crop.activeCandidateId == null || crop.activeCandidateId == c0.id)
            ) {
                acceptedEdges.add(c0Edges)
            }
        }

        val priors = fitEdgePriors(edits = edits, acceptedEdges = acceptedEdges, minSamples = minSamples)
        if (priors.isEmpty()) {
            return NudgePlan(parity = parity, edgePriors = emptyMap(), nudges = emptyList())
        }

        val planned = mutableListOf<PlannedPageNudge>()
        for (idx in (triggerPageIndex + 1) until activePages.size) {
            if (idx % 2 != parity) continue
            val page = activePages[idx]
            if (!isEligibleTarget(page, alreadyNudgedPageIds)) continue
            val nudge = planForPage(page = page, pageIndex = idx, parity = parity, priors = priors)
            if (nudge != null) {
                planned.add(nudge)
            }
        }

        return NudgePlan(
            parity = parity,
            edgePriors = priors,
            nudges = planned,
        )
    }

    private fun isEligibleTarget(page: PageEntry, alreadyNudgedPageIds: Set<String>): Boolean {
        if (page.isDeleted) return false
        if (page.pageId in alreadyNudgedPageIds) return false
        val crop = page.crop
        if (crop.manualEdited) return false
        if (crop.status != AsyncStageStatus.READY) return false
        if (crop.dewarpMesh != null) return false
        if (crop.candidates.isEmpty()) return false
        val c0Id = crop.candidates.first().id
        if (crop.activeCandidateId != null && crop.activeCandidateId != c0Id) return false
        return true
    }

    private fun fitEdgePriors(
        edits: List<EditSample>,
        acceptedEdges: List<DoubleArray>,
        minSamples: Int,
    ): Map<Int, EdgePrior> {
        if (edits.size < minSamples) return emptyMap()

        val goodWidths = ArrayList<Double>(edits.size + acceptedEdges.size)
        val goodHeights = ArrayList<Double>(edits.size + acceptedEdges.size)
        for (e in edits) {
            goodWidths.add(e.gtEdges[EDGE_RIGHT] - e.gtEdges[EDGE_LEFT])
            goodHeights.add(e.gtEdges[EDGE_BOTTOM] - e.gtEdges[EDGE_TOP])
        }
        for (a in acceptedEdges) {
            goodWidths.add(a[EDGE_RIGHT] - a[EDGE_LEFT])
            goodHeights.add(a[EDGE_BOTTOM] - a[EDGE_TOP])
        }
        val medW = median(goodWidths)
        val stdW = max(MIN_SPAN_STD, mad(goodWidths, medW) * MAD_TO_STD)
        val medH = median(goodHeights)
        val stdH = max(MIN_SPAN_STD, mad(goodHeights, medH) * MAD_TO_STD)

        val priors = LinkedHashMap<Int, EdgePrior>()
        for (ei in 0 until 4) {
            val sigDeltas = mutableListOf<Double>()
            val sigTargets = mutableListOf<Double>()
            val sigC0 = mutableListOf<Double>()
            for (e in edits) {
                val delta = e.gtEdges[ei] - e.c0Edges[ei]
                if (abs(delta) >= MIN_EDIT_DELTA) {
                    sigDeltas.add(delta)
                    sigTargets.add(e.gtEdges[ei])
                    sigC0.add(e.c0Edges[ei])
                }
            }
            val nSig = sigDeltas.size
            if (nSig < minSamples) continue

            val posFrac = sigDeltas.count { it > 0.0 }.toDouble() / nSig
            val negFrac = sigDeltas.count { it < 0.0 }.toDouble() / nSig
            if (max(posFrac, negFrac) < MIN_SIGN_CONSISTENCY) continue
            val direction = if (posFrac >= MIN_SIGN_CONSISTENCY) 1 else -1

            // Strictly inward-only (L/T move +, R/B move -) so we never expand into desk.
            val isInward = ((ei == EDGE_LEFT || ei == EDGE_TOP) && direction > 0) ||
                ((ei == EDGE_RIGHT || ei == EDGE_BOTTOM) && direction < 0)
            if (!isInward) continue

            val dMed = median(sigDeltas)
            if (abs(dMed) < MIN_MEDIAN_DELTA) continue

            val gMed = median(sigTargets)
            val gStd = max(MIN_TARGET_STD, mad(sigTargets, gMed) * MAD_TO_STD)
            if (gStd > MAX_TARGET_STD) continue

            val railFrac = sigC0.count { isOnRail(ei, it) }.toDouble() / nSig
            val safeOuter = if (acceptedEdges.isNotEmpty()) {
                val accVals = acceptedEdges.map { it[ei] }
                if (ei == EDGE_LEFT || ei == EDGE_TOP) {
                    percentile(accVals, 0.10)
                } else {
                    percentile(accVals, 0.90)
                }
            } else {
                if (ei == EDGE_LEFT || ei == EDGE_TOP) {
                    gMed - 2.0 * gStd
                } else {
                    gMed + 2.0 * gStd
                }
            }

            priors[ei] = EdgePrior(
                edgeIndex = ei,
                direction = direction,
                targetMedian = gMed,
                targetStd = gStd,
                deltaMedian = dMed,
                significantEdits = nSig,
                railFraction = railFrac,
                safeAcceptedOuter = safeOuter,
                medianWidth = medW,
                stdWidth = stdW,
                medianHeight = medH,
                stdHeight = stdH,
            )
        }
        return priors
    }

    private fun planForPage(
        page: PageEntry,
        pageIndex: Int,
        parity: Int,
        priors: Map<Int, EdgePrior>,
    ): PlannedPageNudge? {
        val candidates = page.crop.candidates
        val c0 = candidates.first()
        val c0Quad = c0.quad.canonicalOrdered()
        val c0Edges = edgesOfQuad(c0Quad)
        val curW = c0Edges[EDGE_RIGHT] - c0Edges[EDGE_LEFT]
        val curH = c0Edges[EDGE_BOTTOM] - c0Edges[EDGE_TOP]

        val violatedT1 = LinkedHashMap<Int, EdgeViolation>()
        val violatedT2 = LinkedHashMap<Int, EdgeViolation>()

        for ((ei, pr) in priors) {
            val signedGap = (pr.targetMedian - c0Edges[ei]) * pr.direction
            val onRail = isOnRail(ei, c0Edges[ei])
            val spanExcess = if (ei == EDGE_LEFT || ei == EDGE_RIGHT) {
                curW - (pr.medianWidth + 1.5 * pr.stdWidth)
            } else {
                curH - (pr.medianHeight + 1.5 * pr.stdHeight)
            }
            val beyondSafeOuter = (pr.safeAcceptedOuter - c0Edges[ei]) * pr.direction > BEYOND_ACCEPTED_MARGIN

            if (signedGap >= max(TIER1_MIN_GAP, 1.5 * pr.targetStd) &&
                (onRail || beyondSafeOuter || spanExcess > 0.0)
            ) {
                violatedT1[ei] = EdgeViolation(signedGap = signedGap, prior = pr)
            }

            if (onRail && spanExcess > 0.0 && signedGap >= TIER2_MIN_GAP) {
                violatedT2[ei] = EdgeViolation(signedGap = signedGap, prior = pr)
            }
        }

        // Tier 1: Candidate Re-Selection (CV-verified real image edges).
        if (violatedT1.isNotEmpty() && candidates.size > 1) {
            val bestCand = selectBestCandidate(
                c0 = c0,
                c0Quad = c0Quad,
                c0Edges = c0Edges,
                candidates = candidates,
                violatedT1 = violatedT1,
            )
            if (bestCand != null) {
                val updatedCrop = page.crop.copy(
                    activeCandidateId = bestCand.id,
                    customQuad = null,
                    manualEdited = false,
                    dewarpMesh = null,
                )
                return PlannedPageNudge(
                    pageId = page.pageId,
                    pageIndex = pageIndex,
                    parity = parity,
                    tier = NudgeTier.CANDIDATE_RESELECT,
                    updatedCrop = updatedCrop,
                    selectedCandidateId = bestCand.id,
                    nudgedQuad = bestCand.quad,
                )
            }
        }

        // Tier 2: Strict anomaly-gated edge nudge (BOTH onRail AND spanExcess > 0).
        if (violatedT2.isNotEmpty()) {
            var newL: Double? = null
            var newR: Double? = null
            var newT: Double? = null
            var newB: Double? = null
            for ((ei, v) in violatedT2) {
                val shift = min(v.signedGap * TIER2_DAMPING, TIER2_MAX_SHIFT) * v.prior.direction
                val target = c0Edges[ei] + shift
                when (ei) {
                    EDGE_LEFT -> newL = target
                    EDGE_RIGHT -> newR = target
                    EDGE_TOP -> newT = target
                    EDGE_BOTTOM -> newB = target
                }
            }
            val nudged = nudgeQuadEdges(c0Quad, newL, newR, newT, newB)
            if (nudged != null && nudged.maxCornerDistanceTo(c0Quad) >= MIN_EFFECTIVE_CORNER_MOVE) {
                val updatedCrop = page.crop.copy(
                    customQuad = nudged,
                    manualEdited = true,
                    dewarpMesh = null,
                )
                return PlannedPageNudge(
                    pageId = page.pageId,
                    pageIndex = pageIndex,
                    parity = parity,
                    tier = NudgeTier.EDGE_NUDGE,
                    updatedCrop = updatedCrop,
                    selectedCandidateId = null,
                    nudgedQuad = nudged,
                )
            }
        }

        return null
    }

    private fun selectBestCandidate(
        c0: CropCandidate,
        c0Quad: NormalizedQuad,
        c0Edges: DoubleArray,
        candidates: List<CropCandidate>,
        violatedT1: Map<Int, EdgeViolation>,
    ): CropCandidate? {
        var bestCand: CropCandidate? = null
        var bestGain = 0.0
        val limit = min(4, candidates.size)
        for (ci in 1 until limit) {
            val cand = candidates[ci]
            if (cand.id == c0.id) continue
            val candQuad = cand.quad.canonicalOrdered()
            if (!candQuad.isConvex() || candQuad.area() < MIN_NUDGED_AREA) continue
            if (maxEdgeTiltDiffDeg(c0Quad, candQuad) > TIER1_MAX_TILT_DIFF_DEG) continue

            val ce = edgesOfQuad(candQuad)
            var nonViolatedOk = true
            for (ei in 0 until 4) {
                if (ei !in violatedT1 && abs(ce[ei] - c0Edges[ei]) > TIER1_MAX_NON_VIOLATED_DRIFT) {
                    nonViolatedOk = false
                    break
                }
            }
            if (!nonViolatedOk) continue

            var gain = 0.0
            var violatedOk = true
            for ((ei, v) in violatedT1) {
                val pr = v.prior
                val oldErr = abs(c0Edges[ei] - pr.targetMedian)
                val newErr = abs(ce[ei] - pr.targetMedian)
                val overshoot = (ce[ei] - pr.targetMedian) * pr.direction
                if (overshoot >= TIER1_MAX_OVERSHOOT || newErr > oldErr + TIER1_MAX_VIOLATED_REGRESSION) {
                    violatedOk = false
                    break
                }
                if (newErr < oldErr - TIER1_MIN_ERR_REDUCTION) {
                    gain += (oldErr - newErr)
                }
            }
            if (violatedOk && gain > bestGain) {
                bestGain = gain
                bestCand = cand
            }
        }
        return bestCand
    }

    internal fun edgesOfQuad(quad: NormalizedQuad): DoubleArray {
        val c = quad.canonicalOrdered()
        val left = 0.5 * (c.topLeft.x + c.bottomLeft.x)
        val right = 0.5 * (c.topRight.x + c.bottomRight.x)
        val top = 0.5 * (c.topLeft.y + c.topRight.y)
        val bottom = 0.5 * (c.bottomLeft.y + c.bottomRight.y)
        return doubleArrayOf(left, right, top, bottom)
    }

    internal fun nudgeQuadEdges(
        quad: NormalizedQuad,
        newLeft: Double? = null,
        newRight: Double? = null,
        newTop: Double? = null,
        newBottom: Double? = null,
    ): NormalizedQuad? {
        val c = quad.canonicalOrdered()
        val cur = edgesOfQuad(c)
        val dL = if (newLeft != null) (newLeft - cur[EDGE_LEFT]).toFloat() else 0f
        val dR = if (newRight != null) (newRight - cur[EDGE_RIGHT]).toFloat() else 0f
        val dT = if (newTop != null) (newTop - cur[EDGE_TOP]).toFloat() else 0f
        val dB = if (newBottom != null) (newBottom - cur[EDGE_BOTTOM]).toFloat() else 0f
        val nudged = NormalizedQuad(
            topLeft = NormalizedPoint(c.topLeft.x + dL, c.topLeft.y + dT).clamped(),
            topRight = NormalizedPoint(c.topRight.x + dR, c.topRight.y + dT).clamped(),
            bottomRight = NormalizedPoint(c.bottomRight.x + dR, c.bottomRight.y + dB).clamped(),
            bottomLeft = NormalizedPoint(c.bottomLeft.x + dL, c.bottomLeft.y + dB).clamped(),
        )
        if (!nudged.isConvex() || nudged.area() < MIN_NUDGED_AREA) return null
        return nudged
    }

    internal fun maxEdgeTiltDiffDeg(a: NormalizedQuad, b: NormalizedQuad): Double {
        val ca = a.canonicalOrdered()
        val cb = b.canonicalOrdered()
        var worst = 0.0
        for (ei in 0 until 4) {
            val angA = edgeAngleRad(ca, ei)
            val angB = edgeAngleRad(cb, ei)
            var diff = abs(angA - angB) % PI
            if (diff > PI * 0.5) diff = PI - diff
            worst = max(worst, Math.toDegrees(diff))
        }
        return worst
    }

    private fun edgeAngleRad(c: NormalizedQuad, edgeIndex: Int): Double = when (edgeIndex) {
        EDGE_LEFT -> atan2((c.bottomLeft.y - c.topLeft.y).toDouble(), (c.bottomLeft.x - c.topLeft.x).toDouble())
        EDGE_RIGHT -> atan2((c.bottomRight.y - c.topRight.y).toDouble(), (c.bottomRight.x - c.topRight.x).toDouble())
        EDGE_TOP -> atan2((c.topRight.y - c.topLeft.y).toDouble(), (c.topRight.x - c.topLeft.x).toDouble())
        else -> atan2((c.bottomRight.y - c.bottomLeft.y).toDouble(), (c.bottomRight.x - c.bottomLeft.x).toDouble())
    }

    private fun isOnRail(edgeIndex: Int, value: Double): Boolean =
        if (edgeIndex == EDGE_LEFT || edgeIndex == EDGE_TOP) {
            value < RAIL_LOW_THRESHOLD
        } else {
            value > RAIL_HIGH_THRESHOLD
        }

    internal fun median(values: List<Double>): Double = percentile(values, 0.5)

    internal fun mad(values: List<Double>, med: Double): Double =
        median(values.map { abs(it - med) })

    /** Linear-interpolated percentile matching `numpy.percentile`. */
    internal fun percentile(values: List<Double>, fraction: Double): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        if (sorted.size == 1) return sorted[0]
        val pos = fraction.coerceIn(0.0, 1.0) * (sorted.size - 1)
        val lo = pos.toInt()
        val hi = min(lo + 1, sorted.size - 1)
        val frac = pos - lo
        return sorted[lo] * (1.0 - frac) + sorted[hi] * frac
    }
}
