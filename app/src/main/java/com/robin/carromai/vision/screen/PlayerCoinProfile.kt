package com.robin.carromai.vision.screen

import com.robin.carromai.vision.objects.CoinColour
import com.robin.carromai.vision.objects.CoinPalette
import com.robin.carromai.vision.objects.DiscOwner
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * What the player says their coins and the opponent's coins look like, and the visual evidence that
 * backs it up.
 *
 * ### The description is a hint, not a classifier
 * `"white and green"` says which colour families must be present, not which pixels are coins. The
 * actual classification compares every detected disc's measured [CoinPalette] against the parsed
 * families, and against any [VisualSample] the player has pinned. That is why a description alone can
 * be wrong on a striped skin while the same description plus one pinned sample is decisive.
 *
 * ### Priority, highest first
 * 1. user-confirmed visual samples ([mySamples] / [opponentSamples]);
 * 2. the written descriptions;
 * 3. the HUD puck icons, which [PlayerColorMapping] falls back to only when this profile says nothing.
 *
 * A coin whose best score is not clearly above the other player's stays [DiscOwner.UNKNOWN]. Nothing
 * here invents ownership to make a plan.
 */
internal data class PlayerCoinProfile(
    val myDescription: String = "",
    val opponentDescription: String = "",
    val mySamples: List<VisualSample> = emptyList(),
    val opponentSamples: List<VisualSample> = emptyList(),
    /** Bumped on every change, for logging and persistence. */
    val version: Int = 0,
    /**
     * Bumped only when the profile is cleared from outside the fields.
     *
     * The panel keys its editable text on this, never on [version]: a field must not be re-seeded by
     * the value its own keystrokes are producing, or a late recomposition can overwrite newer text.
     */
    val resetToken: Int = 0,
) {

    val myColours: Set<CoinColour>
        get() = CoinDescription.parse(myDescription).colours

    val opponentColours: Set<CoinColour>
        get() = CoinDescription.parse(opponentDescription).colours

    /** True when the profile says anything at all; the HUD is used otherwise. */
    val configured: Boolean
        get() = myColours.isNotEmpty() || opponentColours.isNotEmpty() ||
            mySamples.isNotEmpty() || opponentSamples.isNotEmpty()

    val calibrated: Boolean
        get() = mySamples.isNotEmpty() && opponentSamples.isNotEmpty()

    /** Human-readable problems with this configuration, shown in the panel. */
    val validation: List<String>
        get() {
            val lines = ArrayList<String>(3)
            if (!configured) {
                lines.add("Automatic: ownership follows the HUD puck icons.")
                return lines
            }
            if (myColours.isEmpty() && mySamples.isEmpty()) {
                lines.add("My coins: no description or sample - your coins stay unknown.")
            }
            if (opponentColours.isEmpty() && opponentSamples.isEmpty()) {
                lines.add("Opponent coins: no description or sample - coins that are not yours stay unknown.")
            }
            if (myColours.isNotEmpty() && myColours == opponentColours && !calibrated) {
                lines.add(
                    "Both descriptions name ${myColours.joinToString(" and ") { it.label }}: " +
                        "they cannot tell the two players apart. Add a visual sample for each side.",
                )
            } else if (myColours.isNotEmpty() && opponentColours.isNotEmpty()) {
                val shared = myColours intersect opponentColours
                if (shared.isNotEmpty()) {
                    lines.add(
                        "Both descriptions contain ${shared.joinToString(", ") { it.label }}: " +
                            "only the colours they do not share decide ownership.",
                    )
                }
            }
            if (mySamples.isNotEmpty() && opponentSamples.isNotEmpty()) {
                val overlap = mySamples.maxOf { mine ->
                    opponentSamples.maxOf { theirs -> sampleScore(theirs, mine.palette) }
                }
                if (overlap >= SAMPLE_OVERLAP_WARN) {
                    lines.add(
                        "My and opponent samples look the same (${(overlap * 100).toInt()}%): " +
                            "pin a clearly different disc for each side.",
                    )
                }
            }
            if (!calibrated) {
                lines.add("Colour descriptions are matched by palette. Pin a disc below for certainty.")
            }
            return lines
        }

    /**
     * Classifies one disc from the palette measured on it.
     *
     * [fallback] is the legacy relative-group answer (the HUD path). It is used only when this
     * profile is not configured, so a text profile always outranks a brightness group reading.
     */
    fun classify(palette: CoinPalette, fallback: DiscOwner = DiscOwner.UNKNOWN): Verdict {
        if (!configured) {
            return Verdict(fallback, 0.0, "profile not configured")
        }
        if (!palette.measured) {
            return Verdict(DiscOwner.UNKNOWN, 0.0, "no palette measured for this disc")
        }

        val mySample = bestSample(mySamples, palette)
        val opponentSample = bestSample(opponentSamples, palette)
        val descriptionsDiffer = myColours != opponentColours
        val myDescription = if (descriptionsDiffer) descriptionScore(myColours, palette) else 0.0
        val opponentDescription = if (descriptionsDiffer) descriptionScore(opponentColours, palette) else 0.0

        val myScore = maxOf(mySample, myDescription)
        val opponentScore = maxOf(opponentSample, opponentDescription)
        if (myScore <= 0.0 && opponentScore <= 0.0) {
            return Verdict(
                DiscOwner.UNKNOWN,
                0.0,
                if (myColours.isNotEmpty() && myColours == opponentColours) {
                    "descriptions are identical and no sample matched"
                } else {
                    "no profile matched ${palette.describe()}"
                },
            )
        }

        val best = maxOf(myScore, opponentScore)
        val other = minOf(myScore, opponentScore)
        val evidence = buildString {
            append(palette.describe())
            append("; desc ")
            append(String.format(Locale.ROOT, "%.2f/%.2f", myDescription, opponentDescription))
            append("; sample ")
            append(String.format(Locale.ROOT, "%.2f/%.2f", mySample, opponentSample))
        }
        if (best < MIN_MATCH) {
            return Verdict(DiscOwner.UNKNOWN, best, "$evidence; below the match floor")
        }
        if (best - other < MIN_MARGIN) {
            return Verdict(DiscOwner.UNKNOWN, best, "$evidence; both sides fit equally")
        }
        val owner = if (myScore >= opponentScore) DiscOwner.MINE else DiscOwner.OPPONENT
        return Verdict(owner, best.coerceIn(0.0, 1.0), evidence)
    }

    /**
     * How well a *description* fits a measured palette, 0..1.
     *
     * The mean of the per-colour coverage says "most of what was asked for is there"; the weakest
     * colour says "**all** of it is there". Blending the two is what keeps `white and green` from
     * matching a plain white coin: its green coverage drags the weakest term to nearly zero.
     */
    fun descriptionScore(colours: Set<CoinColour>, palette: CoinPalette): Double {
        if (colours.isEmpty() || !palette.measured) return 0.0
        val coverage = colours.map { colour ->
            (effectiveShare(colour, palette) / expectedShare(colour)).coerceIn(0.0, 1.0)
        }
        val mean = coverage.average()
        val weakest = coverage.min()
        // Specificity: a description that names one colour must not fully match a disc whose other
        // half is unexplained. This is what separates "white" from "white and green" on a striped
        // coin that contains both.
        val described = colours.sumOf { effectiveShare(it, palette) }.coerceIn(0.0, 1.0)
        val specificity = 0.60 + 0.40 * described
        return ((0.55 * mean + 0.45 * weakest) * specificity).coerceIn(0.0, 1.0)
    }

    /**
     * The share of a colour a description should use, with neighbouring families folded in.
     *
     * Lighting changes brightness, not hue: a white coin in shadow measures as grey, and a black coin
     * under a highlight keeps some grey in it. Folding the grey share into white and black (and a
     * little white/black into grey) is what makes the same description work across a lit and a shaded
     * frame without pretending grey **is** white.
     */
    private fun effectiveShare(colour: CoinColour, palette: CoinPalette): Double = when (colour) {
        CoinColour.WHITE -> palette.share(CoinColour.WHITE) + whiteFromGrey(palette) * palette.share(CoinColour.GREY)
        CoinColour.BLACK ->
            palette.share(CoinColour.BLACK) + (1.0 - whiteFromGrey(palette)) * palette.share(CoinColour.GREY)
        CoinColour.GREY -> palette.share(CoinColour.GREY) +
            0.35 * palette.share(CoinColour.WHITE) +
            0.25 * palette.share(CoinColour.BLACK)
        else -> palette.share(colour)
    }

    /**
     * How much of a disc's grey belongs with white rather than black, 0..1.
     *
     * A grey pixel is only ambiguous because its brightness was thrown away with its hue. When the
     * palette recorded that brightness (every live frame does), grey at or above [GREY_WHITE_LUMINANCE]
     * counts as shadowed white and grey at or below [GREY_BLACK_LUMINANCE] as lifted black, with a
     * straight ramp between. Without that measurement - hand-built palettes, older samples - it falls
     * back to the previous symmetric 0.55 split.
     *
     * This is what stops "white" scoring 0.75 on a black coin: its dark grey is no longer half white.
     */
    private fun whiteFromGrey(palette: CoinPalette): Double {
        if (!palette.greyBrightnessKnown) return LEGACY_GREY_WHITE
        val ramp = ((palette.greyLuminance - GREY_BLACK_LUMINANCE) /
            (GREY_WHITE_LUMINANCE - GREY_BLACK_LUMINANCE)).coerceIn(0.0, 1.0)
        return ramp
    }

    /** How closely a pinned sample's colour signature matches this disc, 0..1. */
    fun sampleScore(sample: VisualSample, palette: CoinPalette): Double {
        if (!palette.measured || !sample.palette.measured) return 0.0
        val distance = sqrt(
            (sample.meanB - palette.meanB()) * (sample.meanB - palette.meanB()) +
                (sample.meanG - palette.meanG()) * (sample.meanG - palette.meanG()) +
                (sample.meanR - palette.meanR()) * (sample.meanR - palette.meanR()),
        )
        val colour = (1.0 - distance / SAMPLE_COLOUR_RANGE).coerceIn(0.0, 1.0)
        var paletteDistance = 0.0
        CoinColour.entries.forEach { colourFamily ->
            paletteDistance += abs(sample.palette.share(colourFamily) - palette.share(colourFamily))
        }
        val composition = (1.0 - paletteDistance / 2.0).coerceIn(0.0, 1.0)
        return (0.45 * colour + 0.55 * composition).coerceIn(0.0, 1.0)
    }

    private fun bestSample(samples: List<VisualSample>, palette: CoinPalette): Double =
        samples.maxOfOrNull { sampleScore(it, palette) } ?: 0.0

    /** The profile as the panel prints it. */
    fun describe(): String = String.format(
        Locale.ROOT,
        "profile: my=\"%s\" (%d samples) opponent=\"%s\" (%d samples) v%d%s",
        myDescription.ifBlank { "-" },
        mySamples.size,
        opponentDescription.ifBlank { "-" },
        opponentSamples.size,
        version,
        if (calibrated) " calibrated" else "",
    )

    companion object {
        val NONE = PlayerCoinProfile()

        /** Below this best score a disc is not called for either player. */
        const val MIN_MATCH = 0.55

        /** How far ahead one player's score must be before the disc is assigned. */
        const val MIN_MARGIN = 0.10

        /** BGR distance at which two discs count as entirely different colours. */
        private const val SAMPLE_COLOUR_RANGE = 160.0

        /** Sample-to-sample similarity that means the two sides were pinned the same disc colour. */
        const val SAMPLE_OVERLAP_WARN = 0.90

        /** Luminance at or below which a grey pixel is lifted black. */
        private const val GREY_BLACK_LUMINANCE = 95.0

        /** Luminance at or above which a grey pixel is shadowed white. */
        private const val GREY_WHITE_LUMINANCE = 150.0

        /** Split used when a palette does not carry grey brightness (older persisted samples). */
        private const val LEGACY_GREY_WHITE = 0.55

        /**
         * Share of a disc a colour must cover for a description containing it to be fully satisfied.
         *
         * A white coin is mostly white; a striped one is roughly half white and half accent. These are
         * deliberately modest floors, not measured "correct" values: they only have to separate
         * "this colour is part of the design" from "a few rim pixels happened to be that hue".
         */
        fun expectedShare(colour: CoinColour): Double = when (colour) {
            CoinColour.WHITE -> 0.25
            CoinColour.BLACK -> 0.20
            CoinColour.GREY -> 0.22
            else -> 0.12
        }
    }
}

/** A parsed coin description: the colour families named, and the words that were not understood. */
internal data class CoinDescription(
    val colours: Set<CoinColour>,
    val unknownWords: List<String>,
) {
    companion object {
        /**
         * Parses free text into colour families.
         *
         * Words are matched case-insensitively against [CoinColour.WORDS]; everything else is
         * remembered in [unknownWords] rather than guessed at. Pattern words ("with", "stripes") and
         * punctuation fall out naturally because only known colour words are kept.
         */
        fun parse(text: String): CoinDescription {
            val colours = LinkedHashSet<CoinColour>()
            val unknown = LinkedHashSet<String>()
            text.lowercase(Locale.ROOT)
                .split(Regex("[^a-z]+"))
                .filter { it.isNotBlank() }
                .forEach { word ->
                    val colour = CoinColour.WORDS[word]
                    if (colour != null) colours.add(colour) else if (!IGNORED.contains(word)) unknown.add(word)
                }
            return CoinDescription(colours, unknown.toList())
        }

        /** Connective and pattern words that carry no colour and must not be reported as unknown. */
        private val IGNORED = setOf(
            "and", "with", "of", "the", "a", "an", "or",
            "stripe", "stripes", "striped", "band", "bands", "banded",
            "spot", "spots", "dot", "dots", "pattern", "patterned",
            "coin", "coins", "disc", "discs", "side", "colour", "color", "plain",
            "shade", "shades", "bright", "brighter", "dark", "darker", "light", "lighter",
        )
    }
}

/** One user-confirmed visual reference: the disc's colour signature. */
internal data class VisualSample(
    val meanB: Double,
    val meanG: Double,
    val meanR: Double,
    val palette: CoinPalette,
    /** Where it was pinned, for the panel ("disc #3"). */
    val label: String = "",
) {

    fun encode(): String = String.format(
        Locale.ROOT,
        "%.1f;%.1f;%.1f;%s",
        meanB,
        meanG,
        meanR,
        palette.encode(),
    )

    fun describe(): String = String.format(
        Locale.ROOT,
        "%s BGR(%.0f,%.0f,%.0f) %s",
        label.ifBlank { "sample" },
        meanB,
        meanG,
        meanR,
        palette.describe(),
    )

    companion object {
        /** Builds a sample from a measured palette; the label names the disc it came from. */
        fun of(palette: CoinPalette, label: String = ""): VisualSample = VisualSample(
            meanB = palette.meanB(),
            meanG = palette.meanG(),
            meanR = palette.meanR(),
            palette = palette,
            label = label,
        )

        fun decode(text: String): VisualSample? {
            val parts = text.split(';')
            if (parts.size != 4) return null
            val b = parts[0].toDoubleOrNull() ?: return null
            val g = parts[1].toDoubleOrNull() ?: return null
            val r = parts[2].toDoubleOrNull() ?: return null
            val palette = CoinPalette.decode(parts[3])
            if (!palette.measured) return null
            return VisualSample(b, g, r, palette)
        }
    }
}

/** A profile's answer for one disc, with the evidence that produced it. */
internal data class Verdict(
    val owner: DiscOwner,
    val confidence: Double,
    val evidence: String,
) {
    companion object {
        val UNKNOWN = Verdict(DiscOwner.UNKNOWN, 0.0, "no verdict")
    }
}

/** The mean BGR of a measured palette's pixels, reconstructed from the family shares. */
internal fun CoinPalette.meanB(): Double = meanChannel(0)

internal fun CoinPalette.meanG(): Double = meanChannel(1)

internal fun CoinPalette.meanR(): Double = meanChannel(2)

/**
 * A family's representative channel level, weighted by its share.
 *
 * The palette keeps shares, not sums, so this is an approximation - but a stable one: two discs of
 * the same skin have the same shares, which is exactly what sample matching compares.
 */
private fun CoinPalette.meanChannel(channel: Int): Double {
    var total = 0.0
    CoinColour.entries.forEach { colour ->
        total += share(colour) * representative(colour)[channel]
    }
    return total
}

private fun representative(colour: CoinColour): DoubleArray = when (colour) {
    CoinColour.WHITE -> doubleArrayOf(225.0, 225.0, 225.0)
    CoinColour.BLACK -> doubleArrayOf(25.0, 25.0, 25.0)
    CoinColour.GREY -> doubleArrayOf(135.0, 135.0, 135.0)
    CoinColour.RED -> doubleArrayOf(45.0, 45.0, 205.0)
    CoinColour.GREEN -> doubleArrayOf(55.0, 175.0, 65.0)
    CoinColour.BLUE -> doubleArrayOf(200.0, 80.0, 45.0)
    CoinColour.YELLOW -> doubleArrayOf(70.0, 210.0, 225.0)
    CoinColour.ORANGE -> doubleArrayOf(40.0, 135.0, 230.0)
    CoinColour.PURPLE -> doubleArrayOf(175.0, 60.0, 120.0)
}
