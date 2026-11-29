package com.robin.carromai.vision.board

import kotlin.math.hypot

/**
 * A read-only 8-bit image, viewed as samples.
 *
 * The pocket locator reads pixels through this interface rather than through `Mat`, so the whole
 * localization rule is unit-tested on the JVM with a plain array, and the device path just adapts a
 * warped `Mat` to it.
 */
internal interface GraySampler {
    val width: Int
    val height: Int

    /** Unsigned sample at ([x], [y]); the caller guarantees the coordinates are inside the image. */
    fun sample(x: Int, y: Int): Int
}

/** [GraySampler] over a plain byte array, packed at [width] bytes per row. */
internal class ByteGraySampler(
    override val width: Int,
    override val height: Int,
    private val pixels: ByteArray,
) : GraySampler {

    init {
        require(pixels.size >= width * height) {
            "array holds ${pixels.size} bytes, ${width * height} required"
        }
    }

    override fun sample(x: Int, y: Int): Int = pixels[y * width + x].toInt() and 0xFF
}

/**
 * Finds the four corner pockets inside a rectified (top-down) board image.
 *
 * ### Why the rectified image
 * Pockets live at the corners of the playable surface, so in *board* coordinates they are always in
 * the same place regardless of how the board is rotated or foreshortened on screen. Searching the
 * already-warped square makes the rule orientation-independent by construction, needs no
 * perspective-aware circle fitting, and reuses the warp the milestone computes anyway.
 *
 * ### What is actually measured, and why only inwards
 * A candidate is a centre and a radius. The score is the **darkness contrast** between the disc and
 * the surface just outside it, multiplied by how uniform the disc is. Both are sampled over the
 * **inward quarter** of the circle - the arc that points at the middle of the board - for two
 * reasons:
 *
 * - a corner pocket's outward arc runs off the playable surface (over the frame), so it says nothing
 *   about the pocket being a hole in the wood;
 * - comparing the whole ring lets an unrelated bright patch *behind* a dark area look like a pocket,
 *   which is exactly the false positive the inverted-disc test catches.
 *
 * The inward arc is always real wood, so "darker than the wood just inside me" is the physical
 * statement that a pocket is a hole.
 *
 * The comparison is made at **two** inward radii (`1.5r` and `2.5r`) and the **weaker** of the two
 * counts. One ring alone is not enough: a dark corner next to a bright round object also satisfies
 * "darker than the pixels immediately inside me", which is exactly what the inverted-disc fixture
 * produces. Pockets are darker than the wood further in as well, and that is what the second arc
 * checks. A printed corner line, a shadow or a plain wooden corner scores about zero and is reported
 * as "not found" instead of being fabricated at the corner.
 *
 * The search is a small fixed grid (centres and radii) with a fixed number of samples, so its cost is
 * constant and bounded - no gradients, no iteration until convergence.
 *
 * Plain Kotlin, JVM-tested (`PocketLocatorTest`).
 */
internal object PocketLocator {

    /** Localizes all four pockets; entries stay null when the image does not support one. */
    fun locateAll(sampler: GraySampler, params: BoardParams): BoardPockets = BoardPockets(
        topLeft = locate(sampler, BoardCorner.TOP_LEFT, params),
        topRight = locate(sampler, BoardCorner.TOP_RIGHT, params),
        bottomRight = locate(sampler, BoardCorner.BOTTOM_RIGHT, params),
        bottomLeft = locate(sampler, BoardCorner.BOTTOM_LEFT, params),
    )

    /**
     * Localizes one pocket near [corner].
     *
     * @return the best-scoring pocket above `params.minPocketContrast`, or null when the corner
     *   shows nothing pocket-like.
     */
    fun locate(sampler: GraySampler, corner: BoardCorner, params: BoardParams): Pocket? {
        if (sampler.width < MIN_SIDE_PX || sampler.height < MIN_SIDE_PX) return null

        // Expected centre: the corner pushed inwards, because a pocket is cut into the corner and its
        // centre sits about one radius inside the playable surface.
        val expected = expectedCentre(corner, params)
        // The board's typical surface brightness: a pocket must be darker than the wood, not just
        // darker than whatever happens to be next to it.
        val surfaceLevel = surfaceLevel(sampler)
        val step = params.pocketSearchRadius / SEARCH_STEPS
        val radiusStep = (params.maxPocketRadius - params.minPocketRadius) / (RADII - 1)

        var best: Pocket? = null

        for (dxIndex in -SEARCH_STEPS..SEARCH_STEPS) {
            for (dyIndex in -SEARCH_STEPS..SEARCH_STEPS) {
                val cx = expected.x + dxIndex * step * corner.inwardX
                val cy = expected.y + dyIndex * step * corner.inwardY

                for (radiusIndex in 0 until RADII) {
                    val radius = params.minPocketRadius + radiusIndex * radiusStep

                    // A pocket is a hole cut into the corner, so its centre sits inside the playable
                    // edge - never on the corner pixel itself, which is where a dark frame-line
                    // corner would score (a false positive the synthetic fixtures caught). A real
                    // pocket's centre is about one radius in; a quarter allows for a game that draws
                    // its pockets slightly closer to the corner.
                    val edgeMargin = radius * 0.25
                    if (cx < edgeMargin || cx > 1.0 - edgeMargin) continue
                    if (cy < edgeMargin || cy > 1.0 - edgeMargin) continue

                    val score = score(sampler, corner, cx, cy, radius, params, surfaceLevel) ?: continue
                    val confidence = (score / SATURATION_CONTRAST).coerceIn(0.0, 1.0)
                    if (score < params.minPocketContrast) continue

                    val candidate = Pocket(
                        center = BoardPoint(cx, cy),
                        radius = radius,
                        confidence = confidence,
                    )
                    if (best == null || candidate.confidence > best.confidence) best = candidate
                }
            }
        }
        return best
    }

    /**
     * Contrast score for one candidate, or null when the sampled arc leaves the image.
     *
     * The disc is sampled inside `0.55 * radius` (away from the anti-aliased rim) and the surround on
     * `1.5 * radius`, both over the inward quarter for [corner], so the surround really is the wood
     * just inside the pocket.
     */
    internal fun score(
        sampler: GraySampler,
        corner: BoardCorner,
        centreX: Double,
        centreY: Double,
        radius: Double,
        params: BoardParams,
        surfaceLevel: Double = surfaceLevel(sampler),
    ): Double? {
        val width = sampler.width
        val radiusPx = radius * width
        if (radiusPx < MIN_RADIUS_PX) return null

        val arc = inwardArc(corner)
        val discSum = sampleArc(
            sampler,
            centreX * width,
            centreY * sampler.height,
            radiusPx * DISC_SCALE,
            arc,
            DISC_SAMPLES,
        ) ?: return null
        val nearSurround = sampleArc(
            sampler,
            centreX * width,
            centreY * sampler.height,
            radiusPx * NEAR_SCALE,
            arc,
            RING_SAMPLES,
        ) ?: return null
        val farSurround = sampleArc(
            sampler,
            centreX * width,
            centreY * sampler.height,
            radiusPx * FAR_SCALE,
            arc,
            RING_SAMPLES,
        ) ?: return null

        val discMean = discSum.mean
        // The weaker of three comparisons decides: a hole is darker than the wood at both inward
        // distances *and* darker than the board's own surface level. The last one is what rules out
        // a dark corner that merely sits next to something bright.
        val contrast = minOf(
            (nearSurround.mean - discMean) / 255.0,
            (farSurround.mean - discMean) / 255.0,
            (surfaceLevel - discMean) / 255.0,
        )
        if (contrast <= 0.0) return 0.0

        // A pocket is fairly uniform inside; a printed line crossing the disc is not.
        val spread = kotlin.math.sqrt(discSum.variance)
        val uniformity = (1.0 - (spread / UNIFORMITY_SCALE)).coerceIn(0.0, 1.0)

        return contrast * uniformity
    }

    /**
     * The inward quarter of the circle, in radians: the arc pointing at the board's middle.
     *
     * `0` is +x and `pi/2` is +y (down), so the four corners get the four quarters in order.
     */
    internal fun inwardArc(corner: BoardCorner): ClosedFloatingPointRange<Double> {
        val start = when (corner) {
            BoardCorner.TOP_LEFT -> 0.0
            BoardCorner.TOP_RIGHT -> Math.PI / 2.0
            BoardCorner.BOTTOM_RIGHT -> Math.PI
            BoardCorner.BOTTOM_LEFT -> 3.0 * Math.PI / 2.0
        }
        return start..(start + Math.PI / 2.0)
    }

    /**
     * The board's typical brightness: the median of a coarse grid of samples.
     *
     * The median, not the mean, because the pockets themselves are dark and must not drag the
     * reference down; a grid, not every pixel, because the reference only has to be representative.
     */
    fun surfaceLevel(sampler: GraySampler): Double {
        val columns = SURFACE_GRID
        val rows = SURFACE_GRID
        if (sampler.width <= 0 || sampler.height <= 0) return 0.0

        val samples = IntArray(columns * rows)
        var index = 0
        for (row in 0 until rows) {
            val y = ((row + 0.5) * sampler.height / rows).toInt().coerceIn(0, sampler.height - 1)
            for (column in 0 until columns) {
                val x = ((column + 0.5) * sampler.width / columns).toInt().coerceIn(0, sampler.width - 1)
                samples[index++] = sampler.sample(x, y)
            }
        }
        samples.sort()
        return samples[samples.size / 2].toDouble()
    }

    /** Expected normalized centre of [corner]'s pocket. */
    fun expectedCentre(corner: BoardCorner, params: BoardParams): BoardPoint {
        val inset = params.pocketExpectedInset
        return BoardPoint(
            x = corner.normalized.x + corner.inwardX * inset,
            y = corner.normalized.y + corner.inwardY * inset,
        )
    }

    private class ArcStats(val mean: Double, val variance: Double)

    /** Mean and variance of [count] samples along [arc], or null when any sample leaves the image. */
    private fun sampleArc(
        sampler: GraySampler,
        centreX: Double,
        centreY: Double,
        radiusPx: Double,
        arc: ClosedFloatingPointRange<Double>,
        count: Int,
    ): ArcStats? {
        var sum = 0.0
        var sumSquares = 0.0
        val span = arc.endInclusive - arc.start
        for (index in 0 until count) {
            // Half-step offset, so the arc's endpoints (the board edges for a corner pocket) are not
            // sampled exactly on the border pixel.
            val fraction = (index + 0.5) / count
            val angle = arc.start + span * fraction
            val x = (centreX + radiusPx * kotlin.math.cos(angle)).toInt()
            val y = (centreY + radiusPx * kotlin.math.sin(angle)).toInt()
            if (x < 0 || y < 0 || x >= sampler.width || y >= sampler.height) return null
            val value = sampler.sample(x, y).toDouble()
            sum += value
            sumSquares += value * value
        }
        val mean = sum / count
        return ArcStats(mean, (sumSquares / count) - mean * mean)
    }

    /** Centre search: +/- this many steps of `pocketSearchRadius / SEARCH_STEPS`. */
    private const val SEARCH_STEPS = 4
    /** Discrete radii tried per centre. */
    private const val RADII = 5
    /** Samples taken along the disc arc. */
    private const val DISC_SAMPLES = 20
    /** Samples taken along the surrounding arc. */
    private const val RING_SAMPLES = 24
    /** Disc sampling radius, as a fraction of the pocket radius. */
    private const val DISC_SCALE = 0.55
    /** Near surround sampling radius, as a fraction of the pocket radius. */
    private const val NEAR_SCALE = 1.5
    /** Far surround sampling radius, as a fraction of the pocket radius. */
    private const val FAR_SCALE = 2.5
    /** Contrast at which confidence reaches 1.0. */
    private const val SATURATION_CONTRAST = 0.35
    /** Disc spread (0..255) at which uniformity reaches zero. */
    private const val UNIFORMITY_SCALE = 48.0
    /** Smallest image side this locator will search. */
    private const val MIN_SIDE_PX = 32
    /** Smallest radius, in pixels, that can be scored meaningfully. */
    private const val MIN_RADIUS_PX = 1.5
    /** Grid used for the board's surface-level reference (both axes). */
    private const val SURFACE_GRID = 21
}
