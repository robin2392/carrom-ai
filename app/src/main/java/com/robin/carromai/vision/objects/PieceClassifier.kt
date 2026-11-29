package com.robin.carromai.vision.objects

import kotlin.math.abs

/**
 * Names the discs the splitter found: which side each coin plays for, which one is the queen, which
 * one is the striker.
 *
 * ### No absolute colours
 * Carrom Pool sells coin skins, and the measured frames do not show black and white coins at all:
 * one side is violet, the other is white with a green band. A classifier looking for "dark" and
 * "light" fixed at some threshold would fail on the next skin, so the two coin sides are found
 * **inside the frame**: the coins' luminances are split into two groups, and the brighter group is
 * reported as `WHITE_COIN`, the darker as `BLACK_COIN`. The naming is conventional; the decision is
 * relative and skin-independent, and it works on the classic black/white board for the same reason.
 *
 * ### Queen
 * The queen is the *one disc whose colour no coin shares* and which is clearly red: the queen in the
 * target game is a crimson disc among violet and white ones. Position is never consulted - the queen
 * is found wherever it is, including in a corner pocket region or inside the cluster.
 *
 * ### Striker
 * Size alone is not evidence: a partially occluded coin can look large, and a skin can change the
 * striker's size. The striker therefore needs **both** a radius clearly above the coin reference
 * **and** a colour that neither coin side uses; only the size evidence gives a low-confidence striker
 * rather than a confident one, and the StrikerType decision is visible in the classification
 * confidence. The striker is additionally required to be unique in the frame.
 *
 * Pure Kotlin: no OpenCV, no Android. See `PieceClassifierTest`.
 */
internal object PieceClassifier {

    /** A sample with its assigned type. */
    data class Classified(
        val sample: PieceSample,
        val type: ObjectType,
        /** 0..1: how firmly the type was chosen. */
        val confidence: Double,
    )

    /**
     * The two coin sides as last seen, so a frame with very few coins can still name them.
     *
     * Without this, a board with a single remaining coin could only be called `UNKNOWN`, because one
     * luminance value cannot be split into two groups. The reference is temporal context, not a
     * hardcoded colour: it is measured from the board and only survives as long as the board does.
     */
    data class CoinReference(
        val whiteBgr: Triple<Double, Double, Double>,
        val blackBgr: Triple<Double, Double, Double>,
    ) {
        val whiteLuminance: Double
            get() = 0.114 * whiteBgr.first + 0.587 * whiteBgr.second + 0.299 * whiteBgr.third

        val blackLuminance: Double
            get() = 0.114 * blackBgr.first + 0.587 * blackBgr.second + 0.299 * blackBgr.third

        val midLuminance: Double
            get() = (whiteLuminance + blackLuminance) / 2.0

        /** The reference as a sample, so the classifier can measure colour distance against it. */
        fun whiteSample(): PieceSample = sample(whiteBgr)

        fun blackSample(): PieceSample = sample(blackBgr)

        private fun sample(colour: Triple<Double, Double, Double>) = PieceSample(
            index = -1,
            centerX = 0.0,
            centerY = 0.0,
            radius = 0.0,
            meanB = colour.first,
            meanG = colour.second,
            meanR = colour.third,
            fillRatio = 1.0,
        )

        companion object {
            /** Two grey sides, for tests and for a reference that never saw a colour. */
            fun fromLuminance(white: Double, black: Double): CoinReference = CoinReference(
                whiteBgr = Triple(white, white, white),
                blackBgr = Triple(black, black, black),
            )
        }
    }

    /**
     * Classifies [samples] (all from one frame, in warp pixels) and reports the coin reference the
     * frame itself supports, or null when it had too little evidence for one.
     */
    fun classify(
        samples: List<PieceSample>,
        params: ObjectParams,
        reference: CoinReference? = null,
    ): List<Classified> {
        return analyse(samples, params, reference).pieces
    }

    /** Classification plus the coin reference extracted from this frame. */
    fun analyse(
        samples: List<PieceSample>,
        params: ObjectParams,
        reference: CoinReference? = null,
    ): Result {
        if (samples.isEmpty()) return Result(emptyList(), null)

        var striker: PieceSample? = null
        val remaining = ArrayList<PieceSample>(samples.size)

        // --- Striker: the one disc clearly larger than the coin reference. ---
        // Size is taken from the *inscribed* radius: a coin that swallowed a printed line reports a
        // large area but still inscribes a coin-sized circle, so it cannot become the striker.
        val radii = samples.map { it.inscribedRadius }.sorted()
        val coinRadius = quantile(radii, 0.75)
        val largest = samples.maxByOrNull { it.inscribedRadius }
        if (largest != null && coinRadius > 0.0 &&
            largest.inscribedRadius >= coinRadius * params.strikerRadiusRatio
        ) {
            // Unique: no other disc may be nearly as large, or the frame is just zoomed in.
            val runnerUp = samples.filter { it !== largest }.maxOfOrNull { it.inscribedRadius } ?: 0.0
            if (runnerUp < largest.inscribedRadius * 0.92) {
                striker = largest
            }
        }

        for (sample in samples) {
            if (sample !== striker) remaining.add(sample)
        }

        // --- Queen: the reddest disc that no coin side could explain. ---
        // "Red" means most of the piece's colour spread is red, not merely that it has a red channel:
        // the gold striker is redder than violet coins by channel difference yet is not the queen.
        val queenCandidates = remaining.filter {
            it.chroma >= params.minChroma &&
                it.redness >= params.queenRedness &&
                it.redness / it.chroma >= params.queenRedRatio
        }
        // A red-looking disc that six others share is a printed decoration, not the queen: she is the
        // one piece of her colour on the board.
        val queen = queenCandidates
            .filter { candidate ->
                remaining.count { other ->
                    other !== candidate &&
                        candidate.colourDistanceTo(other) <= params.queenColourDuplicateDistance
                } < params.queenColourDuplicateCount
            }
            .maxByOrNull { it.redness }
        val coins = remaining.filter { it !== queen }

        val classified = ArrayList<Classified>(samples.size)

        // --- Coins: two sides, seeded from the brightest and darkest pieces. ---
        // Seeding by extremes rather than splitting the brightness histogram is what keeps the board's
        // own painted discs out of the coin sides: they are mid-brightness, so they belong to neither
        // extreme, and once they are tested against the two side colours they come back uncertain.
        // A luminance split would happily lump them in with the dark coins and drag that side's colour
        // prototype towards amber - which is exactly what happened on a real frame before this.
        val brightest = coins.maxByOrNull { it.luminance }
        val darkest = coins.minByOrNull { it.luminance }
        val sidesDistinct = brightest != null && darkest != null &&
            brightest.colourDistanceTo(darkest) >= params.ambiguousColourDistance

        val whitePrototype: PieceSample?
        val blackPrototype: PieceSample?
        if (sidesDistinct) {
            whitePrototype = brightest
            blackPrototype = darkest
        } else {
            // One colour of piece, or one piece: fall back to the sides from previous frames.
            whitePrototype = reference?.whiteSample()
            blackPrototype = reference?.blackSample()
        }

        for (coin in coins) {
            val white = whitePrototype
            val black = blackPrototype
            if (white == null || black == null) {
                classified.add(Classified(coin, ObjectType.UNKNOWN, 0.40))
                continue
            }
            val toWhite = coin.colourDistanceTo(white)
            val toBlack = coin.colourDistanceTo(black)
            val nearest = minOf(toWhite, toBlack)
            val other = maxOf(toWhite, toBlack)
            val margin = (other - nearest) / maxOf(other, 1.0)
            val confidence = confidenceFromMargin(margin)
            if (nearest > params.ambiguousColourDistance) {
                // Detected as a disc, named as neither side: an uncertain object, not a guess.
                classified.add(Classified(coin, ObjectType.UNKNOWN, (confidence - 0.2).coerceAtLeast(0.25)))
                continue
            }
            val type = if (toWhite <= toBlack) ObjectType.WHITE_COIN else ObjectType.BLACK_COIN
            classified.add(Classified(coin, type, confidence))
        }

        if (queen != null) {
            val redMargin = (queen.redness - params.queenRedness) / params.queenRedness
            val chromaMargin = (queen.redness / queen.chroma - params.queenRedRatio) * 2.0
            classified.add(
                Classified(
                    sample = queen,
                    type = ObjectType.QUEEN,
                    confidence = clamp01(0.55 + 0.35 * redMargin + 0.10 * chromaMargin)
                        .coerceAtMost(0.95),
                ),
            )
        }

        if (striker != null) {
            val sizeEvidence =
                ((striker.inscribedRadius / coinRadius) - params.strikerRadiusRatio) /
                    maxOf(params.strikerRadiusRatio * 0.5, 0.01)
            val coinColours = coins.map { it.luminance }
            val nearestCoinDistance = if (coinColours.isEmpty()) {
                params.strikerColourDistance
            } else {
                coins.map { coin -> striker.colourDistanceTo(coin) }.minOrNull()
                    ?: params.strikerColourDistance
            }
            val colourEvidence =
                (nearestCoinDistance / maxOf(params.strikerColourDistance, 1.0)).coerceIn(0.0, 1.0)
            // Colour is the stronger half of the evidence: size can be faked by an overlap, colour
            // cannot. A size-only striker is reported with low confidence, never silently dropped.
            val confidence = clamp01(0.35 + 0.30 * sizeEvidence.coerceIn(0.0, 1.0) + 0.35 * colourEvidence)
            classified.add(Classified(striker, ObjectType.STRIKER, confidence))
        }

        // The reference a later, sparser frame can lean on: the two side colours as luminance.
        val newReference = if (sidesDistinct && whitePrototype != null && blackPrototype != null) {
            CoinReference(
                whiteBgr = Triple(whitePrototype.meanB, whitePrototype.meanG, whitePrototype.meanR),
                blackBgr = Triple(blackPrototype.meanB, blackPrototype.meanG, blackPrototype.meanR),
            )
        } else {
            reference
        }

        return Result(classified.sortedBy { it.sample.index }, newReference)
    }

    /** [Classified] pieces plus the coin sides this frame established. */
    data class Result(
        val pieces: List<Classified>,
        val reference: CoinReference?,
    )

    /** Two luminance groups: the brighter is `WHITE_COIN`, the darker `BLACK_COIN`. */
    data class LuminanceSplit(val brighter: Double, val darker: Double) {
        val separation: Double
            get() = brighter - darker
    }

    /**
     * Splits [values] into a brighter and a darker group with two 1-D means, seeded from the extremes
     * and iterated to convergence.
     *
     * Returns null when the values cannot support two groups at all (fewer than two values). One value
     * is not a split - and the caller then falls back to the reference from previous frames rather
     * than inventing a second group for it.
     */
    fun splitLuminance(values: List<Double>, reference: CoinReference? = null): LuminanceSplit? {
        if (values.size < 2) return null
        var low = values.min()
        var high = values.max()
        if (high - low < 2.0) {
            // All coins essentially the same brightness: split around the reference if there is one,
            // otherwise this frame says nothing about sides.
            val mid = reference?.midLuminance ?: return null
            return LuminanceSplit(brighter = maxOf(high, mid + 0.5), darker = minOf(low, mid - 0.5))
        }
        var lowMean = low
        var highMean = high
        repeat(12) {
            val lowGroup = values.filter { abs(it - lowMean) <= abs(it - highMean) }
            val highGroup = values.filter { abs(it - lowMean) > abs(it - highMean) }
            if (lowGroup.isEmpty() || highGroup.isEmpty()) return LuminanceSplit(high, low)
            val newLow = lowGroup.average()
            val newHigh = highGroup.average()
            val stable = abs(newLow - lowMean) < 0.01 && abs(newHigh - highMean) < 0.01
            lowMean = newLow
            highMean = newHigh
            if (stable) return LuminanceSplit(maxOf(highMean, lowMean), minOf(highMean, lowMean))
        }
        return LuminanceSplit(maxOf(highMean, lowMean), minOf(highMean, lowMean))
    }

    /** Mean colour of a group of coins, or null when the group is empty. */
    private fun prototypeOf(group: List<PieceSample>): PieceSample? {
        if (group.isEmpty()) return null
        return PieceSample(
            index = -1,
            centerX = 0.0,
            centerY = 0.0,
            radius = 0.0,
            meanB = group.sumOf { it.meanB } / group.size,
            meanG = group.sumOf { it.meanG } / group.size,
            meanR = group.sumOf { it.meanR } / group.size,
            fillRatio = 1.0,
        )
    }

    /** Confidence from how far a coin's luminance sits from the midpoint between the two groups. */
    fun confidenceFromMargin(margin: Double): Double = clamp01(0.5 + 0.45 * margin)

    private fun clamp01(value: Double): Double = value.coerceIn(0.0, 1.0)

    private fun quantile(sorted: List<Double>, fraction: Double): Double {
        if (sorted.isEmpty()) return 0.0
        val position = ((sorted.size - 1) * fraction).coerceIn(0.0, sorted.size - 1.0)
        val lower = sorted[position.toInt()]
        val upper = sorted[minOf(position.toInt() + 1, sorted.size - 1)]
        val weight = position - position.toInt()
        return lower * (1 - weight) + upper * weight
    }
}
