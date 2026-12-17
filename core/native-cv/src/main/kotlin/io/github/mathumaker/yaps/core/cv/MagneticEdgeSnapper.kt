/*
 * YAPS — Microsoft 365-Style Magnetic Edge Snapper (Apache-2.0)
 *
 * Dual-layer snap field (EDLines + Oriented Gradient Fallback), dp-normalized asymmetric hysteresis
 * (11dp capture / 22dp release), speed damping (>750 dp/s), 90ms re-lock cooldown, 0.12x elastic
 * breakaway tension, adjacent-rail homogeneous line intersection, strict convexity guard, and
 * explicit corner-drag snap-OFF contract.
 */
package io.github.mathumaker.yaps.core.cv

import android.graphics.Bitmap
import io.github.mathumaker.yaps.core.model.CropCandidate
import io.github.mathumaker.yaps.core.model.NormalizedPoint
import io.github.mathumaker.yaps.core.model.NormalizedQuad
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

enum class SnapSegmentSource {
    EDLINES,
    IMAGE_BORDER,
    CANDIDATE_EDGE,
    GRADIENT_PEAK,
}

data class SnapLineSegment(
    val id: Int,
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val nx: Float,
    val ny: Float,
    val strength: Float,
    val source: SnapSegmentSource = SnapSegmentSource.EDLINES,
) {
    val length: Float = hypot(x2 - x1, y2 - y1)
    val tx: Float = if (length > 1e-6f) (x2 - x1) / length else 1f
    val ty: Float = if (length > 1e-6f) (y2 - y1) / length else 0f
    val rho: Float = nx * x1 + ny * y1

    fun signedDistanceTo(p: NormalizedPoint): Float = nx * p.x + ny * p.y - rho

    fun projectParam(p: NormalizedPoint): Float = (p.x - x1) * tx + (p.y - y1) * ty
}

data class OrientedGradientField(
    val width: Int,
    val height: Int,
    val gradXY: FloatArray,
) {
    fun sampleAlignedEnergy(xNorm: Float, yNorm: Float, nx: Float, ny: Float): Float {
        if (width <= 1 || height <= 1 || gradXY.size < width * height * 2) return 0f
        val x = (xNorm * (width - 1)).coerceIn(0f, (width - 1).toFloat())
        val y = (yNorm * (height - 1)).coerceIn(0f, (height - 1).toFloat())
        val x0 = x.toInt()
        val y0 = y.toInt()
        val x1 = min(x0 + 1, width - 1)
        val y1 = min(y0 + 1, height - 1)
        val fx = x - x0
        val fy = y - y0

        fun read(ix: Int, iy: Int, c: Int): Float = gradXY[(iy * width + ix) * 2 + c]
        val gx = (read(x0, y0, 0) * (1f - fx) + read(x1, y0, 0) * fx) * (1f - fy) +
            (read(x0, y1, 0) * (1f - fx) + read(x1, y1, 0) * fx) * fy
        val gy = (read(x0, y0, 1) * (1f - fx) + read(x1, y0, 1) * fx) * (1f - fy) +
            (read(x0, y1, 1) * (1f - fx) + read(x1, y1, 1) * fx) * fy
        return abs(gx * nx + gy * ny)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is OrientedGradientField) return false
        return width == other.width && height == other.height && gradXY.contentEquals(other.gradXY)
    }

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + gradXY.contentHashCode()
        return result
    }
}

data class SnapTargetField(
    val segments: List<SnapLineSegment>,
    val gradientField: OrientedGradientField? = null,
) {
    companion object {
        val EMPTY = SnapTargetField(emptyList(), null)

        fun buildFromBitmap(
            bitmap: Bitmap,
            candidates: List<CropCandidate> = emptyList(),
            workMaxDim: Int = 512,
            fieldMaxDim: Int = 256,
        ): SnapTargetField {
            val segments = mutableListOf<SnapLineSegment>()
            var nextId = 1

            // Inject the 4 image frame borders with high confidence
            val borders = listOf(
                floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f),
                floatArrayOf(1f, 0f, 1f, 1f, -1f, 0f),
                floatArrayOf(1f, 1f, 0f, 1f, 0f, -1f),
                floatArrayOf(0f, 1f, 0f, 0f, 1f, 0f),
            )
            for (b in borders) {
                segments.add(
                    SnapLineSegment(
                        id = nextId++,
                        x1 = b[0], y1 = b[1], x2 = b[2], y2 = b[3],
                        nx = b[4], ny = b[5],
                        strength = 0.96f,
                        source = SnapSegmentSource.IMAGE_BORDER,
                    )
                )
            }

            // Inject Stage 2 candidate quad edges
            for (cand in candidates.take(4)) {
                val pts = cand.quad.asList()
                for (i in 0 until 4) {
                    val a = pts[i]
                    val b = pts[(i + 1) % 4]
                    val len = a.distanceTo(b)
                    if (len < 0.05f) continue
                    val nx = -(b.y - a.y) / len
                    val ny = (b.x - a.x) / len
                    segments.add(
                        SnapLineSegment(
                            id = nextId++,
                            x1 = a.x, y1 = a.y, x2 = b.x, y2 = b.y,
                            nx = nx, ny = ny,
                            strength = (0.86f + 0.10f * cand.confidence).coerceIn(0.8f, 0.96f),
                            source = SnapSegmentSource.CANDIDATE_EDGE,
                        )
                    )
                }
            }

            var gradField: OrientedGradientField? = null
            if (NativeCvBridge.ensureInitialized()) {
                val raw = NativeCvBridge.nativeExtractSnapLines(bitmap, workMaxDim, 0.08f)
                // Wave 8: drop EDLines that only exist because of printed text rows / rules, and take
                // the fallback gradient field from the text-suppressed image (falls back to native).
                val textFree = if (NativeCvBridge.isOpenCvAvailable) {
                    runCatching {
                        val rgba = org.opencv.core.Mat()
                        try {
                            org.opencv.android.Utils.bitmapToMat(bitmap, rgba)
                            PageQuadDetector().analyzeSnapTargets(rgba, raw, fieldMaxDim)
                        } finally {
                            rgba.release()
                        }
                    }.getOrNull()
                } else {
                    null
                }
                var idx = 0
                while (idx + 6 < raw.size) {
                    if (textFree != null && !textFree.keep[idx / 7]) {
                        idx += 7
                        continue
                    }
                    segments.add(
                        SnapLineSegment(
                            id = nextId++,
                            x1 = raw[idx],
                            y1 = raw[idx + 1],
                            x2 = raw[idx + 2],
                            y2 = raw[idx + 3],
                            nx = raw[idx + 4],
                            ny = raw[idx + 5],
                            strength = raw[idx + 6],
                            source = SnapSegmentSource.EDLINES,
                        )
                    )
                    idx += 7
                }

                if (textFree != null) {
                    gradField = OrientedGradientField(textFree.fieldWidth, textFree.fieldHeight, textFree.gradientField)
                } else {
                    val dims = IntArray(2)
                    val rawGrad = NativeCvBridge.nativeExtractGradientField(bitmap, fieldMaxDim, dims)
                    if (dims[0] > 0 && dims[1] > 0 && rawGrad.size >= dims[0] * dims[1] * 2) {
                        gradField = OrientedGradientField(dims[0], dims[1], rawGrad)
                    }
                }
            }

            return SnapTargetField(segments = segments, gradientField = gradField)
        }
    }
}

data class MagneticSnapConfig(
    val captureRadiusDp: Float = 11f,
    val releaseRadiusDp: Float = 22f,
    val fastDragSpeedDpPerSec: Float = 750f,
    val captureAngleToleranceDeg: Float = 10f,
    val releaseAngleToleranceDeg: Float = 12f,
    val minLongitudinalOverlap: Float = 0.20f,
    val elasticPullFactor: Float = 0.12f,
    val relockCooldownMs: Long = 90L,
    val hapticDebounceMs: Long = 55L,
    val minEdgeLengthDp: Float = 24f,
    val minQuadAreaNorm: Float = 0.01f,
    val gradientPeakThreshold: Float = 0.24f,
)

enum class SnapLockState {
    FREE,
    LOCKED,
}

data class EdgeSnapUpdate(
    val quad: NormalizedQuad,
    val state: SnapLockState,
    val lockedSegmentId: Int?,
    val snappedSegment: SnapLineSegment?,
    val shouldTriggerHaptic: Boolean,
    val elasticOffsetNorm: Float,
    val snapEnabled: Boolean = true,
)

data class CornerDragUpdate(
    val quad: NormalizedQuad,
    val snapEnabled: Boolean = false,
    val accepted: Boolean,
)

class MagneticEdgeSnapper(
    private var field: SnapTargetField = SnapTargetField.EMPTY,
    val config: MagneticSnapConfig = MagneticSnapConfig(),
) {
    private data class HomoLine(val a: Double, val b: Double, val c: Double)

    private var activeEdgeIndex: Int = -1
    private var activeCornerIndex: Int = -1
    private var edgeRailPrev: HomoLine? = null
    private var edgeRailNext: HomoLine? = null
    private var initialEdgeNormalX: Float = 0f
    private var initialEdgeNormalY: Float = 1f
    private var initialQuad: NormalizedQuad? = null

    var snapEnabled: Boolean = true
        private set

    var lockState: SnapLockState = SnapLockState.FREE
        private set

    var lockedSegment: SnapLineSegment? = null
        private set

    private var cooldownSegmentId: Int = -1
    private var cooldownUntilMs: Long = 0L
    private var lastHapticMs: Long = Long.MIN_VALUE / 4
    private var lastTouchNorm: NormalizedPoint? = null
    private var lastTouchTimeMs: Long = -1L

    fun updateField(newField: SnapTargetField) {
        field = newField
        resetDrag()
    }

    fun resetDrag() {
        activeEdgeIndex = -1
        activeCornerIndex = -1
        edgeRailPrev = null
        edgeRailNext = null
        initialQuad = null
        lockState = SnapLockState.FREE
        lockedSegment = null
        lastTouchNorm = null
        lastTouchTimeMs = -1L
        snapEnabled = true
    }

    /**
     * Begins dragging a corner handle (0=TL, 1=TR, 2=BR, 3=BL).
     * Strictly enforces the Corner Drag Contract: snapping is immediately turned OFF!
     */
    fun beginCornerDrag(cornerIndex: Int, currentQuad: NormalizedQuad) {
        resetDrag()
        activeCornerIndex = cornerIndex.coerceIn(0, 3)
        initialQuad = currentQuad
        snapEnabled = false
    }

    /**
     * Drags the active corner directly to [targetNorm] with zero magnetic snapping,
     * preserving strict convexity, image bounds [0, 1], and minimum edge length.
     */
    fun dragCorner(
        currentQuad: NormalizedQuad,
        cornerIndex: Int,
        targetNorm: NormalizedPoint,
        viewportWidthDp: Float,
        viewportHeightDp: Float,
    ): CornerDragUpdate {
        snapEnabled = false
        lockState = SnapLockState.FREE
        lockedSegment = null

        val idx = cornerIndex.coerceIn(0, 3)
        val candidate = currentQuad.withCorner(idx, targetNorm.clamped())
        return if (isQuadValid(candidate, viewportWidthDp, viewportHeightDp)) {
            CornerDragUpdate(quad = candidate, snapEnabled = false, accepted = true)
        } else {
            CornerDragUpdate(quad = currentQuad, snapEnabled = false, accepted = false)
        }
    }

    /**
     * Begins dragging edge [edgeIndex] (0=Top, 1=Right, 2=Bottom, 3=Left).
     * Snapshots the two adjacent edge rails so perspective trapezoids stay aligned cleanly.
     */
    fun beginEdgeDrag(edgeIndex: Int, currentQuad: NormalizedQuad, timestampMs: Long = 0L) {
        resetDrag()
        val idx = edgeIndex.coerceIn(0, 3)
        activeEdgeIndex = idx
        initialQuad = currentQuad
        snapEnabled = true

        val pts = currentQuad.asList()
        val pPrev = pts[(idx + 3) % 4]
        val p0 = pts[idx]
        val p1 = pts[(idx + 1) % 4]
        val pNext = pts[(idx + 2) % 4]

        edgeRailPrev = lineFromPoints(pPrev, p0)
        edgeRailNext = lineFromPoints(p1, pNext)

        val len = p0.distanceTo(p1).coerceAtLeast(1e-5f)
        initialEdgeNormalX = -(p1.y - p0.y) / len
        initialEdgeNormalY = (p1.x - p0.x) / len
        lastTouchTimeMs = timestampMs
    }

    /**
     * Updates edge drag position using dp-normalized asymmetric hysteresis, speed damping,
     * 90ms cooldown, 0.12x elastic pull, and adjacent-rail homogeneous intersection.
     */
    fun dragEdge(
        currentQuad: NormalizedQuad,
        edgeIndex: Int,
        rawFingerNorm: NormalizedPoint,
        viewportWidthDp: Float,
        viewportHeightDp: Float,
        timestampMs: Long,
    ): EdgeSnapUpdate {
        val idx = edgeIndex.coerceIn(0, 3)
        if (activeEdgeIndex != idx || edgeRailPrev == null || edgeRailNext == null) {
            beginEdgeDrag(idx, currentQuad, timestampMs)
        }

        val finger = rawFingerNorm.clamped()
        val vpW = viewportWidthDp.coerceAtLeast(1f)
        val vpH = viewportHeightDp.coerceAtLeast(1f)

        // Instantaneous swipe speed in dp/s for speed-damped capture radius
        var speedDpPerSec = 0f
        val prevTouch = lastTouchNorm
        if (prevTouch != null && lastTouchTimeMs >= 0L && timestampMs > lastTouchTimeMs) {
            val dtSec = (timestampMs - lastTouchTimeMs) / 1000f
            val distDp = hypot((finger.x - prevTouch.x) * vpW, (finger.y - prevTouch.y) * vpH)
            speedDpPerSec = distDp / dtSec
        }
        lastTouchNorm = finger
        lastTouchTimeMs = timestampMs

        val effectiveCaptureDp = if (speedDpPerSec > config.fastDragSpeedDpPerSec) {
            config.captureRadiusDp * 0.5f
        } else {
            config.captureRadiusDp
        }

        val curPts = currentQuad.asList()
        val curA = curPts[idx]
        val curB = curPts[(idx + 1) % 4]

        var triggerHaptic = false
        var elasticOffsetNorm = 0f

        // 1. Evaluate Hysteresis State Machine
        if (lockState == SnapLockState.LOCKED) {
            val seg = lockedSegment
            if (seg == null) {
                lockState = SnapLockState.FREE
            } else {
                val signedDistNorm = seg.signedDistanceTo(finger)
                val distDp = perpendicularDp(signedDistNorm, seg.nx, seg.ny, vpW, vpH)
                val angDiff = angleDiffDeg(initialEdgeNormalX, initialEdgeNormalY, seg.nx, seg.ny)
                if (distDp > config.releaseRadiusDp || angDiff > config.releaseAngleToleranceDeg) {
                    // Breakaway! Transition LOCKED -> FREE and start 90ms cooldown on this segment ID
                    cooldownSegmentId = seg.id
                    cooldownUntilMs = timestampMs + config.relockCooldownMs
                    lockState = SnapLockState.FREE
                    lockedSegment = null
                } else {
                    elasticOffsetNorm = config.elasticPullFactor * signedDistNorm
                }
            }
        }

        if (lockState == SnapLockState.FREE) {
            val bestSeg = findBestDiscreteSnap(
                edgeA = curA,
                edgeB = curB,
                finger = finger,
                captureRadiusDp = effectiveCaptureDp,
                vpW = vpW,
                vpH = vpH,
                timestampMs = timestampMs,
            ) ?: findGradientPeakFallback(
                edgeA = curA,
                edgeB = curB,
                finger = finger,
                captureRadiusDp = effectiveCaptureDp,
                vpW = vpW,
                vpH = vpH,
            )

            if (bestSeg != null) {
                lockState = SnapLockState.LOCKED
                lockedSegment = bestSeg
                elasticOffsetNorm = config.elasticPullFactor * bestSeg.signedDistanceTo(finger)
                if (timestampMs - lastHapticMs >= config.hapticDebounceMs) {
                    triggerHaptic = true
                    lastHapticMs = timestampMs
                }
            }
        }

        // 2. Construct target homogeneous edge line
        val targetLine: HomoLine = if (lockState == SnapLockState.LOCKED && lockedSegment != null) {
            val seg = lockedSegment!!
            val elasticRho = seg.rho + elasticOffsetNorm
            HomoLine(seg.nx.toDouble(), seg.ny.toDouble(), -elasticRho.toDouble())
        } else {
            val freeRho = initialEdgeNormalX * finger.x + initialEdgeNormalY * finger.y
            HomoLine(initialEdgeNormalX.toDouble(), initialEdgeNormalY.toDouble(), -freeRho.toDouble())
        }

        // 3. Adjacent-rail homogeneous intersection: V_i = L_target x L_prev, V_{i+1} = L_target x L_next
        val railPrev = edgeRailPrev!!
        val railNext = edgeRailNext!!
        val newV0 = intersectHomo(targetLine, railPrev)
        val newV1 = intersectHomo(targetLine, railNext)

        val updatedQuad = if (newV0 != null && newV1 != null &&
            newV0.x in -1e-4f..1.0001f && newV0.y in -1e-4f..1.0001f &&
            newV1.x in -1e-4f..1.0001f && newV1.y in -1e-4f..1.0001f
        ) {
            val cand = currentQuad
                .withCorner(idx, newV0.clamped())
                .withCorner((idx + 1) % 4, newV1.clamped())
            if (isQuadValid(cand, vpW, vpH)) cand else currentQuad
        } else {
            // Try clamped binary interpolation from current edge line toward targetLine so rails stay exact
            clampAlongRails(currentQuad, idx, targetLine, railPrev, railNext, vpW, vpH)
        }

        return EdgeSnapUpdate(
            quad = updatedQuad,
            state = lockState,
            lockedSegmentId = lockedSegment?.id,
            snappedSegment = lockedSegment,
            shouldTriggerHaptic = triggerHaptic,
            elasticOffsetNorm = elasticOffsetNorm,
            snapEnabled = true,
        )
    }

    private fun findBestDiscreteSnap(
        edgeA: NormalizedPoint,
        edgeB: NormalizedPoint,
        finger: NormalizedPoint,
        captureRadiusDp: Float,
        vpW: Float,
        vpH: Float,
        timestampMs: Long,
    ): SnapLineSegment? {
        var best: SnapLineSegment? = null
        var bestScore = Float.NEGATIVE_INFINITY

        for (seg in field.segments) {
            if (seg.id == cooldownSegmentId && timestampMs < cooldownUntilMs) continue
            if (seg.length < 0.04f) continue

            // Angular tolerance against initial edge orientation
            val angDiff = angleDiffDeg(initialEdgeNormalX, initialEdgeNormalY, seg.nx, seg.ny)
            if (angDiff > config.captureAngleToleranceDeg) continue

            // Perpendicular dp distance from raw finger to segment line
            val signedDist = seg.signedDistanceTo(finger)
            val distDp = perpendicularDp(signedDist, seg.nx, seg.ny, vpW, vpH)
            if (distDp > captureRadiusDp) continue

            // Longitudinal overlap check (>= 20% of edge or segment)
            val overlap = computeLongitudinalOverlap(edgeA, edgeB, seg)
            if (overlap < config.minLongitudinalOverlap) continue

            val proximityScore = 1f - (distDp / captureRadiusDp).coerceIn(0f, 1f)
            val angleScore = 1f - (angDiff / config.captureAngleToleranceDeg).coerceIn(0f, 1f)
            val score = seg.strength * (0.55f * proximityScore + 0.25f * angleScore + 0.20f * overlap)
            if (score > bestScore) {
                bestScore = score
                best = seg
            }
        }
        return best
    }

    private fun findGradientPeakFallback(
        edgeA: NormalizedPoint,
        edgeB: NormalizedPoint,
        finger: NormalizedPoint,
        captureRadiusDp: Float,
        vpW: Float,
        vpH: Float,
    ): SnapLineSegment? {
        val gf = field.gradientField ?: return null
        val nx = initialEdgeNormalX
        val ny = initialEdgeNormalY
        val dpPerNorm = hypot(nx * vpW, ny * vpH).coerceAtLeast(1f)
        val radiusNorm = captureRadiusDp / dpPerNorm

        // Project finger shift onto edge midpoint so we sample around the dragged line
        val mid = NormalizedPoint((edgeA.x + edgeB.x) * 0.5f, (edgeA.y + edgeB.y) * 0.5f)
        val deltaFinger = (finger.x - mid.x) * nx + (finger.y - mid.y) * ny
        val baseAx = edgeA.x + deltaFinger * nx
        val baseAy = edgeA.y + deltaFinger * ny
        val baseBx = edgeB.x + deltaFinger * nx
        val baseBy = edgeB.y + deltaFinger * ny

        val steps = 15
        val sampleCount = 32
        var bestOffset = 0f
        var bestEnergy = 0f
        var energySum = 0f

        for (k in -steps..steps) {
            val offset = radiusNorm * (k.toFloat() / steps)
            var eAcc = 0f
            for (s in 0 until sampleCount) {
                val u = 0.08f + 0.84f * (s.toFloat() / (sampleCount - 1))
                val sx = baseAx + (baseBx - baseAx) * u + offset * nx
                val sy = baseAy + (baseBy - baseAy) * u + offset * ny
                eAcc += gf.sampleAlignedEnergy(sx, sy, nx, ny)
            }
            val avgE = eAcc / sampleCount
            energySum += avgE
            if (avgE > bestEnergy) {
                bestEnergy = avgE
                bestOffset = offset
            }
        }
        val meanEnergy = energySum / (2 * steps + 1)
        if (bestEnergy < config.gradientPeakThreshold || bestEnergy < meanEnergy * 1.45f) {
            return null
        }

        val sx1 = (baseAx + bestOffset * nx).coerceIn(0f, 1f)
        val sy1 = (baseAy + bestOffset * ny).coerceIn(0f, 1f)
        val sx2 = (baseBx + bestOffset * nx).coerceIn(0f, 1f)
        val sy2 = (baseBy + bestOffset * ny).coerceIn(0f, 1f)
        return SnapLineSegment(
            id = -1000 - activeEdgeIndex,
            x1 = sx1, y1 = sy1, x2 = sx2, y2 = sy2,
            nx = nx, ny = ny,
            strength = bestEnergy.coerceIn(0f, 1f),
            source = SnapSegmentSource.GRADIENT_PEAK,
        )
    }

    private fun clampAlongRails(
        currentQuad: NormalizedQuad,
        edgeIdx: Int,
        targetLine: HomoLine,
        railPrev: HomoLine,
        railNext: HomoLine,
        vpW: Float,
        vpH: Float,
    ): NormalizedQuad {
        val pts = currentQuad.asList()
        val curLine = lineFromPoints(pts[edgeIdx], pts[(edgeIdx + 1) % 4])
        var lo = 0.0
        var hi = 1.0
        var best = currentQuad
        for (iter in 0 until 12) {
            val mid = 0.5 * (lo + hi)
            val interp = HomoLine(
                a = curLine.a * (1.0 - mid) + targetLine.a * mid,
                b = curLine.b * (1.0 - mid) + targetLine.b * mid,
                c = curLine.c * (1.0 - mid) + targetLine.c * mid,
            )
            val v0 = intersectHomo(interp, railPrev)
            val v1 = intersectHomo(interp, railNext)
            val ok = v0 != null && v1 != null &&
                v0.x in 0f..1f && v0.y in 0f..1f &&
                v1.x in 0f..1f && v1.y in 0f..1f
            if (ok) {
                val cand = currentQuad.withCorner(edgeIdx, v0!!).withCorner((edgeIdx + 1) % 4, v1!!)
                if (isQuadValid(cand, vpW, vpH)) {
                    best = cand
                    lo = mid
                } else {
                    hi = mid
                }
            } else {
                hi = mid
            }
        }
        return best
    }

    private fun isQuadValid(quad: NormalizedQuad, vpW: Float, vpH: Float): Boolean {
        if (!quad.isConvex()) return false
        if (quad.area() < config.minQuadAreaNorm) return false
        val pts = quad.asList()
        for (i in 0 until 4) {
            val a = pts[i]
            val b = pts[(i + 1) % 4]
            val edgeDp = hypot((b.x - a.x) * vpW, (b.y - a.y) * vpH)
            if (edgeDp < config.minEdgeLengthDp) return false
        }
        return true
    }

    private fun computeLongitudinalOverlap(
        edgeA: NormalizedPoint,
        edgeB: NormalizedPoint,
        seg: SnapLineSegment,
    ): Float {
        val p1 = seg.projectParam(edgeA)
        val p2 = seg.projectParam(edgeB)
        val eMin = min(p1, p2)
        val eMax = max(p1, p2)
        val inter = (min(eMax, seg.length) - max(eMin, 0f)).coerceAtLeast(0f)
        val denom = min(seg.length, (eMax - eMin).coerceAtLeast(1e-5f)).coerceAtLeast(1e-5f)
        return (inter / denom).coerceIn(0f, 1f)
    }

    private fun perpendicularDp(
        signedDistNorm: Float,
        nx: Float,
        ny: Float,
        vpW: Float,
        vpH: Float,
    ): Float {
        val scale = hypot(nx * vpW, ny * vpH)
        return abs(signedDistNorm) * scale
    }

    private fun angleDiffDeg(nx1: Float, ny1: Float, nx2: Float, ny2: Float): Float {
        val dot = abs(nx1 * nx2 + ny1 * ny2).coerceIn(0f, 1f)
        return (acos(dot.toDouble()) * (180.0 / PI)).toFloat()
    }

    private fun lineFromPoints(a: NormalizedPoint, b: NormalizedPoint): HomoLine {
        val la = (a.y - b.y).toDouble()
        val lb = (b.x - a.x).toDouble()
        val lc = (a.x * b.y - b.x * a.y).toDouble()
        val norm = hypot(la, lb).coerceAtLeast(1e-9)
        return HomoLine(la / norm, lb / norm, lc / norm)
    }

    private fun intersectHomo(l1: HomoLine, l2: HomoLine): NormalizedPoint? {
        val det = l1.a * l2.b - l2.a * l1.b
        if (abs(det) < 1e-8) return null
        val x = (l1.b * l2.c - l2.b * l1.c) / det
        val y = (l2.a * l1.c - l1.a * l2.c) / det
        if (!x.isFinite() || !y.isFinite()) return null
        return NormalizedPoint(x.toFloat(), y.toFloat())
    }
}
