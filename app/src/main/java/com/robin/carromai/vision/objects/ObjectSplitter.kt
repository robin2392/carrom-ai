package com.robin.carromai.vision.objects

import java.util.Locale
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Turns a binary "not wood" mask into individual discs, including touching and overlapping ones.
 *
 * ### Why a component alone is never a piece
 * Coins touch constantly - the opening arrangement puts them against each other, and after a shot two
 * coins often end up flush or overlapping. A connected component would then be reported as one huge
 * coin, which is the failure this milestone must not have. So the mask is split first, and a piece is
 * only accepted if it survives the disc tests.
 *
 * ### How the split works
 * 1. **Distance transform.** For every mask pixel, the distance to the nearest background pixel
 *    (two-pass chamfer with 1 / sqrt(2) weights). A disc's transform peaks at its centre and dips
 *    where two discs meet.
 * 2. **Cores.** Mask pixels whose distance is at least `coreRadiusRatio * minRadius` are grouped into
 *    connected cores - one per disc, because the bridge between two touching discs is thinner than
 *    that threshold. Thin printed lines, rings and the aiming dots never form a core at all.
 * 3. **Geodesic flood.** A breadth-first flood starts from every core at once and spreads through the
 *    mask; each pixel joins the core that reaches it first. That is a watershed without the
 *    watershed: the boundary between two touching coins follows the narrow bridge between them.
 * 4. **Overlap refinement.** Two discs that overlap *badly* share one core, so their group's area
 *    exceeds the area of the circle its own radius implies - impossible for a single disc. Such a
 *    group is split again from a higher core threshold (measured from that group's own peak), down to
 *    a bounded depth. This is what turns two half-overlapping coins into two coins instead of one
 *    monster.
 * 5. **Disc tests.** A group's radius is its distance-transform peak (the true radius of a disc,
 *    unlike `sqrt(area/pi)`, which shrinks when a neighbour cuts into it); its fill ratio must be
 *    between [ObjectParams.minFillRatio] and [ObjectParams.maxFillRatio] - the upper bound is what
 *    refuses an elongated smear that no radius could explain.
 *
 * All of this is plain Kotlin over byte arrays, so the rules are unit-tested directly
 * (`ObjectSplitterTest`) with masks drawn by the test: no camera, no native code, no randomness.
 */
internal object ObjectSplitter {

    /** One disc-shaped group of mask pixels, in **warp pixels**. */
    data class Cluster(
        val centerX: Double,
        val centerY: Double,
        /** Reported radius in pixels: the inscribed radius, or the area radius for a holey disc. */
        val radiusPx: Double,
        /** The largest circle that fits inside the group, in pixels. */
        val inscribedRadiusPx: Double,
        /** Mask pixels assigned to this cluster. */
        val area: Int,
        val meanB: Double,
        val meanG: Double,
        val meanR: Double,
        /** Area / (pi r^2): 1 for a clean disc, below [ObjectParams.minFillRatio] for a smear. */
        val fillRatio: Double,
    )

    /**
     * Splits [mask] (`0` = background, non-zero = piece) into discs.
     *
     * @param mask width*height bytes, row-major.
     * @param bgr width*height*3 bytes of the warp, sampled for each disc's mean colour.
     */
    fun split(
        width: Int,
        height: Int,
        mask: ByteArray,
        bgr: ByteArray,
        params: ObjectParams,
    ): List<Cluster> = splitWithOversized(width, height, mask, bgr, params).clusters

    /**
     * The discs a frame produced, plus the components that were **too large to be a piece** but small
     * enough to be a glowing striker.
     *
     * Those components are kept out of [clusters] (so nothing downstream ever sees a coin-sized thing
     * with a striker-sized halo as an ordinary object) and handed over separately, because only
     * [StrikerGlowRecovery] - which knows how to separate a disc from its glow - may accept one.
     */
    data class Split(
        val clusters: List<Cluster>,
        /** Components in the glow range: possible highlighted strikers, nothing else. */
        val oversized: List<Cluster>,
        /** Every other component past [ObjectParams.maxRadius], for diagnostics only. */
        val tooBig: List<Cluster> = emptyList(),
        /**
         * Components the splitter itself refused, with the reason.
         *
         * Kept so a frame that produced "no coins" can show whether anything was segmented at all and
         * which test refused it. Without this, a discarded coin and a coin that was never seen look
         * identical in every diagnostic.
         */
        val rejected: List<Rejected> = emptyList(),
    )

    /** A component that did not survive the disc tests, in warp pixels, with the test that refused it. */
    data class Rejected(
        val centerX: Double,
        val centerY: Double,
        val radiusPx: Double,
        val area: Int,
        val fillRatio: Double,
        val reason: String,
    )

    fun splitWithOversized(
        width: Int,
        height: Int,
        mask: ByteArray,
        bgr: ByteArray,
        params: ObjectParams,
    ): Split {
        if (width <= 0 || height <= 0) return Split(emptyList(), emptyList())
        val pixels = width * height
        if (mask.size < pixels) return Split(emptyList(), emptyList())

        val distance = distanceTransform(width, height, mask)
        val segmenter = Segmenter(width, height, mask, distance, params)
        segmenter.run()

        val count = segmenter.groupCount
        if (count == 0) return Split(emptyList(), emptyList())

        // One pass over the segmented image: geometry per group.
        val areas = IntArray(count)
        val peak = DoubleArray(count)
        val peakX = DoubleArray(count) { -1.0 }
        val peakY = DoubleArray(count) { -1.0 }
        for (pixel in 0 until pixels) {
            val label = segmenter.finalLabels[pixel]
            if (label < 0) continue
            areas[label]++
            if (distance[pixel] > peak[label]) {
                peak[label] = distance[pixel]
                // The centre is the inscribed circle's centre, not the pixel centroid: a striker with
                // the aiming arrow merged into its group keeps its own centre this way, where a
                // centroid would be dragged along the arrow.
                peakX[label] = (pixel % width).toDouble()
                peakY[label] = (pixel / width).toDouble()
            }
        }

        val centersX = DoubleArray(count) { if (areas[it] > 0) peakX[it] else -1.0 }
        val centersY = DoubleArray(count) { if (areas[it] > 0) peakY[it] else -1.0 }

        // Colour is sampled from the inner part of each disc, so the dark rim a coin's artwork draws
        // does not dominate its own colour.
        val sumB = DoubleArray(count)
        val sumG = DoubleArray(count)
        val sumR = DoubleArray(count)
        val colourCount = IntArray(count)
        val limitSquared = DoubleArray(count) {
            val limit = max(peak[it] * params.colourSampleRatio, 1.0)
            limit * limit
        }
        for (pixel in 0 until pixels) {
            val label = segmenter.finalLabels[pixel]
            if (label < 0) continue
            val dx = pixel % width - centersX[label]
            val dy = pixel / width - centersY[label]
            if (dx * dx + dy * dy > limitSquared[label]) continue
            val offset = pixel * 3
            if (offset + 2 >= bgr.size) continue
            sumB[label] += bgr[offset].toInt() and 0xFF
            sumG[label] += bgr[offset + 1].toInt() and 0xFF
            sumR[label] += bgr[offset + 2].toInt() and 0xFF
            colourCount[label]++
        }

        val minRadiusPx = params.minRadius * width
        val maxRadiusPx = params.maxRadius * width
        // The halo a turn glow adds is about 1.5x the striker's own radius; the ceiling is the outer
        // bound of a glow that could still contain a real striker.
        val glowCeilingPx = maxRadiusPx * params.glowRadiusFactor
        val clusters = ArrayList<Cluster>(count)
        val oversized = ArrayList<Cluster>(2)
        val tooBig = ArrayList<Cluster>(2)
        val rejected = ArrayList<Rejected>(4)
        for (label in 0 until count) {
            val area = areas[label]
            if (area <= 0) continue
            val inscribed = peak[label]
            val inscribedFill = area / (PI * inscribed * inscribed)
            // A group with more area than its inscribed circle can explain is a disc whose middle is
            // not solid (the queen's artwork) or one with something attached (the aiming arrow); its
            // own area then measures it better than the inscribed circle does.
            var radius = inscribed
            var fill = inscribedFill
            if (inscribedFill > params.areaRadiusFillThreshold) {
                radius = sqrt(area / PI)
                fill = area / (PI * radius * radius)
            }
            if (radius < minRadiusPx) {
                reject(rejected, centersX[label], centersY[label], radius, area, inscribedFill, "below min radius")
                continue
            }
            // A component bigger than any piece is never a coin, so the disc-fill tests - which exist
            // to refuse a smear *as a piece* - do not apply to it. It is handed over instead, and
            // StrikerGlowRecovery applies its own, stricter tests (a dark disc of striker size inside
            // a gold halo) before anything can come of it. A glow with star flares legitimately
            // fails the fill test, which is exactly why the test cannot be allowed to drop it here.
            val oversizedCandidate = radius > maxRadiusPx && radius <= glowCeilingPx
            if (!oversizedCandidate && (inscribedFill < params.minFillRatio || inscribedFill > params.maxFillRatio)) {
                reject(
                    rejected,
                    centersX[label],
                    centersY[label],
                    radius,
                    area,
                    inscribedFill,
                    "fill %.2f outside %.2f..%.2f".format(
                        Locale.ROOT,
                        inscribedFill,
                        params.minFillRatio,
                        params.maxFillRatio,
                    ),
                )
                continue
            }
            val samples = max(colourCount[label], 1)
            val cluster = Cluster(
                    centerX = centersX[label],
                    centerY = centersY[label],
                    radiusPx = radius,
                    inscribedRadiusPx = inscribed,
                    area = area,
                    meanB = sumB[label] / samples,
                    meanG = sumG[label] / samples,
                    meanR = sumR[label] / samples,
                    fillRatio = fill,
                )
            if (radius > maxRadiusPx) {
                // Too big for a coin or a plain striker: a candidate only for glow recovery.
                if (oversizedCandidate) {
                    oversized.add(cluster)
                } else {
                    tooBig.add(cluster)
                    reject(rejected, cluster.centerX, cluster.centerY, radius, area, fill, "too large for a piece")
                }
                continue
            }
            clusters.add(cluster)
        }
        return Split(clusters, oversized, tooBig, rejected)
    }

    /** Records a refused component, bounded so a pathological mask cannot grow the diagnostics. */
    private fun reject(
        into: MutableList<Rejected>,
        centerX: Double,
        centerY: Double,
        radiusPx: Double,
        area: Int,
        fillRatio: Double,
        reason: String,
    ) {
        if (into.size >= MAX_REJECTED) return
        into.add(Rejected(centerX, centerY, radiusPx, area, fillRatio, reason))
    }

    /** How many refused components one frame keeps for diagnostics. */
    private const val MAX_REJECTED = 32

    /**
     * Recursive core/flood segmentation over a region, writing final group ids into one image.
     *
     * The recursion exists only for overlaps; it is bounded by [MAX_REFINEMENT_DEPTH] and by a
     * threshold that must actually increase, so a pathological mask cannot make it loop.
     */
    private class Segmenter(
        private val width: Int,
        private val height: Int,
        private val mask: ByteArray,
        private val distance: DoubleArray,
        private val params: ObjectParams,
    ) {

        private val pixels = width * height

        /** Group id per pixel, -1 for background. */
        val finalLabels = IntArray(pixels) { -1 }

        var groupCount: Int = 0
            private set

        fun run() {
            val threshold = params.coreRadiusRatio * params.minRadius * width
            segment(regionLabels = null, regionId = 0, threshold = threshold, depth = 0)
        }

        private fun segment(regionLabels: IntArray?, regionId: Int, threshold: Double, depth: Int) {
            val inRegion = { pixel: Int ->
                (regionLabels == null || regionLabels[pixel] == regionId) &&
                    (mask[pixel].toInt() and 0xFF) != 0
            }

            // 1. cores: connected groups of pixels far enough from the background to be a disc middle.
            val coreLabels = IntArray(pixels)
            val queue = IntArray(pixels)
            var coreCount = 0
            val corePeak = ArrayList<Double>(8)

            for (start in 0 until pixels) {
                if (coreLabels[start] != 0) continue
                if (distance[start] < threshold) continue
                if (!inRegion(start)) continue
                coreCount++
                var head = 0
                var tail = 0
                queue[tail++] = start
                coreLabels[start] = coreCount
                var peak = 0.0
                while (head < tail) {
                    val pixel = queue[head++]
                    if (distance[pixel] > peak) peak = distance[pixel]
                    val x = pixel % width
                    val y = pixel / width
                    for (dy in -1..1) {
                        val ny = y + dy
                        if (ny < 0 || ny >= height) continue
                        val row = ny * width
                        for (dx in -1..1) {
                            if (dx == 0 && dy == 0) continue
                            val nx = x + dx
                            if (nx < 0 || nx >= width) continue
                            val next = row + nx
                            if (coreLabels[next] != 0) continue
                            if (distance[next] < threshold) continue
                            if (!inRegion(next)) continue
                            coreLabels[next] = coreCount
                            queue[tail++] = next
                        }
                    }
                }
                corePeak.add(peak)
            }
            if (coreCount == 0) return

            // 2. flood the region from every core at once, keeping the core labels.
            val labels = coreLabels.copyOf()
            var head = 0
            var tail = 0
            for (pixel in 0 until pixels) {
                if (labels[pixel] != 0) {
                    queue[tail++] = pixel
                }
            }
            while (head < tail) {
                val pixel = queue[head++]
                val x = pixel % width
                val y = pixel / width
                val label = labels[pixel]
                for (dy in -1..1) {
                    val ny = y + dy
                    if (ny < 0 || ny >= height) continue
                    val row = ny * width
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val nx = x + dx
                        if (nx < 0 || nx >= width) continue
                        val next = row + nx
                        if (labels[next] != 0) continue
                        if (!inRegion(next)) continue
                        labels[next] = label
                        queue[tail++] = next
                    }
                }
            }

            // 3. per-group area and peak, with overlap refinement.
            val groupAreas = IntArray(coreCount + 1)
            val groupPeaks = DoubleArray(coreCount + 1)
            for (index in 1..coreCount) groupPeaks[index] = corePeak[index - 1]
            for (pixel in 0 until pixels) {
                val label = labels[pixel]
                if (label == 0) continue
                groupAreas[label]++
                if (distance[pixel] > groupPeaks[label]) groupPeaks[label] = distance[pixel]
            }

            for (id in 1..coreCount) {
                val area = groupAreas[id]
                if (area <= 0) continue
                val peak = groupPeaks[id]
                val discArea = PI * peak * peak
                val looksLikeTwo = area > discArea * params.overlapAreaFactor

                if (looksLikeTwo && depth < MAX_REFINEMENT_DEPTH) {
                    val before = groupCount
                    val finer = max(threshold, peak * REFINEMENT_THRESHOLD_RATIO)
                    if (finer > threshold * 1.05) {
                        segment(regionLabels = labels, regionId = id, threshold = finer, depth = depth + 1)
                        if (groupCount > before) continue
                    }
                }
                for (pixel in 0 until pixels) {
                    if (labels[pixel] == id) finalLabels[pixel] = groupCount
                }
                groupCount++
            }
        }
    }

    /**
     * Distance from every foreground pixel to the nearest background pixel, in pixels, by the
     * two-pass 3-4 chamfer with Euclidean weights.
     *
     * Accurate to about 2% for disc radii at this size - far below the tolerance the radius filters
     * use - and deterministic, which is what the tests need.
     */
    fun distanceTransform(width: Int, height: Int, mask: ByteArray): DoubleArray {
        val pixels = width * height
        val infinity = 1e9
        val distance = DoubleArray(pixels) {
            if ((mask[it].toInt() and 0xFF) == 0) 0.0 else infinity
        }
        val diagonal = sqrt(2.0)

        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                val index = row + x
                var best = distance[index]
                if (best == 0.0) continue
                if (x > 0) best = minOf(best, distance[index - 1] + 1.0)
                if (y > 0) {
                    best = minOf(best, distance[index - width] + 1.0)
                    if (x > 0) best = minOf(best, distance[index - width - 1] + diagonal)
                    if (x < width - 1) best = minOf(best, distance[index - width + 1] + diagonal)
                }
                distance[index] = best
            }
        }
        for (y in height - 1 downTo 0) {
            val row = y * width
            for (x in width - 1 downTo 0) {
                val index = row + x
                var best = distance[index]
                if (best == 0.0) continue
                if (x < width - 1) best = minOf(best, distance[index + 1] + 1.0)
                if (y < height - 1) {
                    best = minOf(best, distance[index + width] + 1.0)
                    if (x < width - 1) best = minOf(best, distance[index + width + 1] + diagonal)
                    if (x > 0) best = minOf(best, distance[index + width - 1] + diagonal)
                }
                distance[index] = best
            }
        }
        return distance
    }

    /** Circularity of a group: `area / (pi r^2)`, 1 for a disc. */
    fun fillRatio(area: Int, radiusPx: Double): Double =
        if (radiusPx <= 0.0) 0.0 else area / (PI * radiusPx * radiusPx)

    /** Radius implied by an area alone; used by tests to compare against the transform's peak. */
    fun areaRadius(area: Int): Double = sqrt(max(area, 0) / PI)

    /** How many times a group may be re-split for overlaps. */
    private const val MAX_REFINEMENT_DEPTH = 3

    /** A refinement must raise the core threshold to this share of the group's own peak. */
    private const val REFINEMENT_THRESHOLD_RATIO = 0.75
}
