package com.robin.carromai.vision.objects

import com.robin.carromai.vision.screen.HudColour

/**
 * Recovers a striker the turn glow made too big to be accepted.
 *
 * ### The failure this fixes (measured in M4.3)
 * While it is a player's turn, Carrom Pool wraps their striker in a bright amber glow with star
 * flares. Merged with the striker that component is ~0.053 of the board side, above
 * [ObjectParams.maxRadius] (0.048), so the whole disc was rejected - and the live session found the
 * striker missing in 6 of 7 frames where it was visibly on the baseline. Unglowed, the same striker
 * measures 0.031-0.037 and is detected normally.
 *
 * ### How the disc is separated from the glow
 * The glow is the brightest thing in the neighbourhood and it is gold; the striker disc is dark
 * (navy/silver artwork). So, inside the oversized component's own bounding box, this builds a
 * *dark* mask - the opposite predicate to the one that produced the component - and measures the
 * largest circle in it with the same distance transform [ObjectSplitter] uses. That yields the disc's
 * true centre and radius rather than a guess at "component minus a fixed halo".
 *
 * A candidate is only accepted when **all** of these hold:
 * 1. the component was already too big for a coin or a plain striker (the splitter only hands those
 *    over, so an ordinary coin can never reach this code);
 * 2. a dark disc of a plausible striker radius is inside it (1.05-1.9x a coin radius, and inside
 *    [ObjectParams]' striker band);
 * 3. the ring around that disc is actually gold (a glow, not two merged coins or a dark smear).
 *
 * Ownership is then decided by [StrikerOwnership] from the *disc's* position, exactly as for an
 * unglowed striker: bottom baseline = mine, top baseline = opponent, mid-board = unknown. Nothing
 * here assumes a glowing striker belongs to the user - both players' strikers glow on their turn.
 *
 * Pure Kotlin over byte arrays: unit-tested in `StrikerGlowRecoveryTest` with masks drawn by the
 * test, no device and no native code.
 */
internal object StrikerGlowRecovery {

    /** A recovered disc, in **warp pixels** (like an [ObjectSplitter.Cluster]). */
    data class Recovered(
        val centerX: Double,
        val centerY: Double,
        val radiusPx: Double,
        /** How much of the ring around the disc was gold, 0..1. */
        val glowShare: Double,
        /** 0..1 confidence that this is a glowing striker rather than a merged blob. */
        val confidence: Double,
    )

    /**
     * @param bgr width*height*3 bytes of the rectified board.
     * @param oversized components the splitter rejected for being larger than [ObjectParams.maxRadius].
     */
    fun recover(
        width: Int,
        height: Int,
        bgr: ByteArray,
        oversized: List<ObjectSplitter.Cluster>,
        params: ObjectParams = ObjectParams(),
    ): List<Recovered> {
        if (oversized.isEmpty() || width <= 0 || height <= 0) return emptyList()
        if (bgr.size < width * height * 3) return emptyList()

        val recovered = ArrayList<Recovered>(oversized.size)
        for (cluster in oversized) {
            val candidate = recoverOne(width, height, bgr, cluster.centerX, cluster.centerY, cluster.radiusPx, params)
                ?: continue
            recovered.add(candidate)
        }
        return recovered
    }

    private fun recoverOne(
        width: Int,
        height: Int,
        bgr: ByteArray,
        centerX: Double,
        centerY: Double,
        reachPx: Double,
        params: ObjectParams,
    ): Recovered? {
        // The component is a glow + disc halo: its own radius is the outer glow. Search a little past
        // it so a disc sitting off-centre inside the halo is still fully covered.
        val reach = reachPx * 1.15
        val x0 = (centerX - reach).toInt().coerceIn(0, width - 1)
        val x1 = (centerX + reach).toInt().coerceIn(x0 + 1, width)
        val y0 = (centerY - reach).toInt().coerceIn(0, height - 1)
        val y1 = (centerY + reach).toInt().coerceIn(y0 + 1, height)
        val boxWidth = x1 - x0
        val boxHeight = y1 - y0
        if (boxWidth < 4 || boxHeight < 4) return null

        // The striker disc is the dark part of the component; the glow around it is not dark.
        val dark = ByteArray(boxWidth * boxHeight)
        var darkCount = 0
        for (y in 0 until boxHeight) {
            val row = (y0 + y) * width
            for (x in 0 until boxWidth) {
                val offset = (row + x0 + x) * 3
                val b = bgr[offset].toInt() and 0xFF
                val g = bgr[offset + 1].toInt() and 0xFF
                val r = bgr[offset + 2].toInt() and 0xFF
                val luminance = 0.114 * b + 0.587 * g + 0.299 * r
                if (luminance <= params.glowDiscMaxLuminance) {
                    dark[y * boxWidth + x] = 1
                    darkCount++
                }
            }
        }
        // A striker disc covers ~pi r^2; below a fifth of the coin's own area there is no disc here.
        val minDark = (Math.PI * Math.pow(params.minRadius * width, 2.0) * 0.5).toInt().coerceAtLeast(4)
        if (darkCount < minDark) return null

        val distance = ObjectSplitter.distanceTransform(boxWidth, boxHeight, dark)
        var peak = 0.0
        var peakX = -1
        var peakY = -1
        for (index in distance.indices) {
            if (distance[index] > peak) {
                peak = distance[index]
                peakX = index % boxWidth
                peakY = index / boxWidth
            }
        }
        if (peakX < 0) return null

        val radius = peak
        val minDisc = params.strikerDiscMinRadius * width
        val maxDisc = params.strikerDiscMaxRadius * width
        if (radius < minDisc || radius > maxDisc) return null

        val centerX = (x0 + peakX).toDouble()
        val centerY = (y0 + peakY).toDouble()

        // The glow must actually be there: sample the ring just outside the disc, inside the box.
        var ringSamples = 0
        var gold = 0
        val inner = radius * 1.05
        val outer = radius * 1.6
        var y = (centerY - outer).toInt()
        val yEnd = (centerY + outer).toInt()
        while (y <= yEnd) {
            if (y in y0 until y1) {
                var x = (centerX - outer).toInt()
                val xEnd = (centerX + outer).toInt()
                while (x <= xEnd) {
                    if (x in x0 until x1) {
                        val dx = x - centerX
                        val dy = y - centerY
                        val d = Math.sqrt(dx * dx + dy * dy)
                        if (d in inner..outer) {
                            val offset = (y * width + x) * 3
                            val b = bgr[offset].toInt() and 0xFF
                            val g = bgr[offset + 1].toInt() and 0xFF
                            val r = bgr[offset + 2].toInt() and 0xFF
                            ringSamples++
                            if (HudColour.isGlow(r, g, b)) gold++
                        }
                    }
                    x += 2
                }
            }
            y += 2
        }
        if (ringSamples < 16) return null
        val glowShare = gold.toDouble() / ringSamples
        if (glowShare < params.glowMinShare) return null

        // Confidence: a clear glow and a disc well inside the striker band.
        val bandMid = (params.strikerDiscMinRadius + params.strikerDiscMaxRadius) / 2.0 * width
        val bandSpread = ((params.strikerDiscMaxRadius - params.strikerDiscMinRadius) / 2.0 * width).coerceAtLeast(1.0)
        val sizeFit = (1.0 - Math.abs(radius - bandMid) / bandSpread).coerceIn(0.0, 1.0)
        val confidence = (0.40 + 0.40 * glowShare.coerceIn(0.0, 1.0) + 0.20 * sizeFit).coerceIn(0.0, 0.95)

        return Recovered(
            centerX = centerX,
            centerY = centerY,
            radiusPx = radius,
            glowShare = glowShare,
            confidence = confidence,
        )
    }
}
