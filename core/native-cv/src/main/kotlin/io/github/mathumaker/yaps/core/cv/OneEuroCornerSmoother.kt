/*
 * YAPS — One-Euro Temporal Corner Smoother (Apache-2.0)
 * Clean-room implementation of Casiez et al. (CHI 2012) with cyclic corner matching and 25% jump reset.
 */
package io.github.mathumaker.yaps.core.cv

import io.github.mathumaker.yaps.core.model.NormalizedPoint
import io.github.mathumaker.yaps.core.model.NormalizedQuad
import kotlin.math.PI
import kotlin.math.abs

class OneEuroCornerSmoother(
    private val minCutoffHz: Float = 1.2f,
    private val beta: Float = 10.0f,
    private val dCutoffHz: Float = 1.0f,
    private val jumpResetThreshold: Float = 0.25f,
) {
    private class ScalarOneEuro(
        private val minCutoff: Float,
        private val beta: Float,
        private val dCutoff: Float,
    ) {
        private var initialized = false
        private var prevX = 0f
        private var prevDx = 0f

        fun reset() {
            initialized = false
            prevX = 0f
            prevDx = 0f
        }

        fun filter(x: Float, dtSeconds: Float): Float {
            if (!initialized || dtSeconds <= 1e-6f) {
                initialized = true
                prevX = x
                prevDx = 0f
                return x
            }
            val rawDx = (x - prevX) / dtSeconds
            val alphaD = smoothingFactor(dtSeconds, dCutoff)
            val filteredDx = prevDx + alphaD * (rawDx - prevDx)
            val cutoff = minCutoff + beta * abs(filteredDx)
            val alpha = smoothingFactor(dtSeconds, cutoff)
            val filteredX = prevX + alpha * (x - prevX)
            prevX = filteredX
            prevDx = filteredDx
            return filteredX
        }

        private fun smoothingFactor(dt: Float, cutoff: Float): Float {
            val r = (2.0 * PI * cutoff * dt).toFloat()
            return r / (r + 1f)
        }
    }

    private val filters = Array(8) { ScalarOneEuro(minCutoffHz, beta, dCutoffHz) }
    private var lastOutput: NormalizedQuad? = null
    private var lastTimestampNs: Long = -1L

    fun reset() {
        for (f in filters) f.reset()
        lastOutput = null
        lastTimestampNs = -1L
    }

    /**
     * Smooths a new preview detection quad at [timestampNs].
     * Passing `null` resets tracking cleanly so re-appearance snaps without lag.
     */
    fun update(quad: NormalizedQuad?, timestampNs: Long): NormalizedQuad? {
        if (quad == null) {
            reset()
            return null
        }
        val dtSec = if (lastTimestampNs < 0L) {
            1f / 30f
        } else {
            ((timestampNs - lastTimestampNs).coerceAtLeast(1_000_000L)) / 1_000_000_000f
        }
        lastTimestampNs = timestampNs
        return updateWithDeltaSeconds(quad, dtSec)
    }

    /**
     * Smooths [quad] given explicit elapsed time [dtSeconds].
     */
    fun updateWithDeltaSeconds(quad: NormalizedQuad, dtSeconds: Float): NormalizedQuad {
        val prev = lastOutput
        if (prev == null) {
            val canonical = quad.canonicalOrdered().clamped()
            return seedAndEmit(canonical)
        }

        // Cyclic corner matching prevents label flips near 45-degree document rotation
        val aligned = matchCyclicToPrevious(prev, quad.clamped())

        // 25% jump reset: instant snap when user moves rapidly to a new page/document
        val prevPts = prev.asList()
        val currPts = aligned.asList()
        var sumDist = 0f
        var maxDist = 0f
        for (i in 0 until 4) {
            val d = prevPts[i].distanceTo(currPts[i])
            sumDist += d
            if (d > maxDist) maxDist = d
        }
        val meanDist = sumDist * 0.25f
        if (meanDist >= jumpResetThreshold || maxDist >= jumpResetThreshold * 1.6f) {
            return seedAndEmit(aligned.canonicalOrdered().clamped())
        }

        val dt = dtSeconds.coerceIn(1e-4f, 0.5f)
        val outPts = Array(4) { i ->
            val fx = filters[i * 2].filter(currPts[i].x, dt)
            val fy = filters[i * 2 + 1].filter(currPts[i].y, dt)
            NormalizedPoint(fx, fy).clamped()
        }
        val smoothed = NormalizedQuad(outPts[0], outPts[1], outPts[2], outPts[3])
        val result = if (smoothed.isConvex()) smoothed else aligned
        lastOutput = result
        return result
    }

    private fun seedAndEmit(quad: NormalizedQuad): NormalizedQuad {
        val pts = quad.asList()
        for (i in 0 until 4) {
            filters[i * 2].reset()
            filters[i * 2 + 1].reset()
            filters[i * 2].filter(pts[i].x, 0f)
            filters[i * 2 + 1].filter(pts[i].y, 0f)
        }
        lastOutput = quad
        return quad
    }

    companion object {
        /**
         * Selects the cyclic corner rotation of [candidate] minimizing total corner Euclidean
         * distance to [reference], preventing corner-index permutations near 45-degree tilt.
         */
        fun matchCyclicToPrevious(
            reference: NormalizedQuad,
            candidate: NormalizedQuad,
        ): NormalizedQuad {
            val ref = reference.asList()
            val cand = candidate.asList()
            val candRev = cand.reversed()

            var bestCost = Float.MAX_VALUE
            var bestList = cand

            for (shift in 0 until 4) {
                var costFwd = 0f
                var costRev = 0f
                for (i in 0 until 4) {
                    costFwd += ref[i].distanceTo(cand[(i + shift) % 4])
                    costRev += ref[i].distanceTo(candRev[(i + shift) % 4])
                }
                if (costFwd < bestCost) {
                    bestCost = costFwd
                    bestList = List(4) { cand[(it + shift) % 4] }
                }
                if (costRev < bestCost) {
                    bestCost = costRev
                    bestList = List(4) { candRev[(it + shift) % 4] }
                }
            }
            return NormalizedQuad(bestList[0], bestList[1], bestList[2], bestList[3])
        }
    }
}
