package com.robin.carromai.vision.objects

import kotlin.math.abs

/**
 * Finds the board's **printed** discs, so they are never counted as coins.
 *
 * ### The defect this fixes
 * On a real late-game frame with two coins left, the detector reported `white=2 black=8`. The eight
 * "black coins" were the game's eight amber board decorations: coin-sized discs painted near the
 * corners. They were not merely miscounted - with so few coins left, the darkest of them became the
 * dark-side colour prototype, which corrupted the classification of the real coins too.
 *
 * ### Why colour alone is not enough, and size is useless
 * The decorations measure 11.8-12.7 px in a 512 px warp: the same size as the smaller coin skins, so
 * the radius filter cannot refuse them. Their colour matches neither coin side - but the *next* skin
 * may be amber, and a rule "discs of this exact amber are printing" would then eat real coins.
 *
 * ### What identifies printing
 * Board furniture is **repeated, identical and distributed by the board's own symmetry**, and it sits
 * in the corner band. So a group is furniture only when all three hold:
 * 1. at least [ObjectParams.markingMinCount] discs share one colour (within
 *    [ObjectParams.markingColourTolerance]);
 * 2. every member sits at least [ObjectParams.markingCornerInset] from the board's centre on **both**
 *    axes - the measured furniture is at 0.15..0.35, the opening coin flower is inside 0.15;
 * 3. at least [ObjectParams.markingMinSymmetry] of them have a partner at the point reflected through
 *    the board's centre (measured: all eight do, which is what a printed pattern looks like and what
 *    a handful of leftover coins almost never does).
 *
 * All of this is board-relative: no screen coordinate, no fixed pixel, no game profile. Pure Kotlin,
 * unit-tested in `BoardMarkingsTest`.
 */
internal object BoardMarkings {

    /** The discs identified as printing, plus the colour they share. */
    data class Result(
        /** Indices of the [PieceSample]s that are board furniture, never pieces. */
        val indices: Set<Int>,
        /** Mean colour of the painted group, or null when nothing was identified. */
        val prototype: PieceSample?,
        /** Why the result is what it is, for logs. */
        val reason: String?,
    ) {
        val found: Int
            get() = indices.size
    }

    /**
     * Identifies furniture among [samples] (all from one frame, warp pixels).
     *
     * A frame with too few discs, or with no group meeting all three rules, returns an empty result:
     * the honest answer is "no printing seen", not a guess that could delete a real coin.
     */
    fun find(samples: List<PieceSample>, params: ObjectParams = ObjectParams()): Result {
        if (samples.size < params.markingMinCount) {
            return Result(emptySet(), null, "too few discs")
        }
        val inBand = samples.filter { inCornerBand(it, params) }
        if (inBand.size < params.markingMinCount) {
            return Result(emptySet(), null, "no corner band group")
        }

        // Groups of mutually colour-close discs, seeded in order so the result does not depend on a
        // random iteration order.
        val groups = ArrayList<MutableList<PieceSample>>()
        for (sample in inBand) {
            val host = groups.firstOrNull { group ->
                sample.colourDistanceTo(group[0]) <= params.markingColourTolerance
            }
            if (host == null) groups.add(mutableListOf(sample)) else host.add(sample)
        }

        var best: MutableList<PieceSample>? = null
        for (group in groups) {
            if (group.size < params.markingMinCount) continue
            if (symmetry(group, params) < params.markingMinSymmetry) continue
            if (best == null || group.size > best.size) best = group
        }
        val furniture = best ?: return Result(emptySet(), null, "no symmetric group")

        val prototype = PieceSample(
            index = -1,
            centerX = 0.0,
            centerY = 0.0,
            radius = 0.0,
            meanB = furniture.sumOf { it.meanB } / furniture.size,
            meanG = furniture.sumOf { it.meanG } / furniture.size,
            meanR = furniture.sumOf { it.meanR } / furniture.size,
            fillRatio = 1.0,
        )
        return Result(
            indices = furniture.map { it.index }.toSet(),
            prototype = prototype,
            reason = null,
        )
    }

    /** True when the disc sits in the corner band on both axes, i.e. away from the coin flower. */
    fun inCornerBand(sample: PieceSample, params: ObjectParams = ObjectParams()): Boolean =
        abs(sample.centerX - 0.5) >= params.markingCornerInset &&
            abs(sample.centerY - 0.5) >= params.markingCornerInset

    /**
     * Share of [group] that has a partner at its point reflected through the board's centre.
     *
     * Rotation is the right symmetry for a *printed* pattern: the game's furniture is drawn the same
     * in all four quadrants. It is not assumed to be exact - the tolerance is
     * [ObjectParams.markingSymmetryTolerance] board units, wider than the game's own alignment error
     * measured on the frames (under 0.01).
     */
    fun symmetry(group: List<PieceSample>, params: ObjectParams = ObjectParams()): Double {
        if (group.isEmpty()) return 0.0
        var partnered = 0
        for (sample in group) {
            val rx = 1.0 - sample.centerX
            val ry = 1.0 - sample.centerY
            val match = group.any { other ->
                other !== sample &&
                    abs(other.centerX - rx) <= params.markingSymmetryTolerance &&
                    abs(other.centerY - ry) <= params.markingSymmetryTolerance
            }
            if (match) partnered++
        }
        return partnered.toDouble() / group.size
    }
}
