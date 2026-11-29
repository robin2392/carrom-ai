package com.robin.carromai.vision.screen

import java.util.Locale

/**
 * Which side of the board a player's **HUD puck icon** shows.
 *
 * Carrom Pool draws a small puck beside each player's score, and that glyph is the game's own
 * statement of which coins belong to that player: on the captured builds Robin's icon is a
 * green/white puck and Purna's is a silver/red one. Reading it is the only pixel evidence that ties a
 * *board group* to a *player* - a potted-piece transition would also do it, but only after a pot.
 *
 * [GREEN] and [RED] are colour *families*, not fixed RGB values, so another skin that paints its puck
 * teal or crimson still lands in the right family. [UNKNOWN] is a real answer: an icon that is not
 * there, is covered, or shows neither accent leaves ownership unestablished rather than guessed.
 */
internal enum class PuckAccent {
    GREEN,
    RED,
    UNKNOWN,
    ;

    fun label(): String = when (this) {
        GREEN -> "green"
        RED -> "red"
        UNKNOWN -> "unknown"
    }
}

/** What one player's puck icon band contained, and what was concluded from it. */
internal data class PuckIconReading(
    val accent: PuckAccent = PuckAccent.UNKNOWN,
    val greenShare: Double = 0.0,
    val redShare: Double = 0.0,
    /** Share of near-white pixels: the metallic body every puck icon has. */
    val whiteShare: Double = 0.0,
    /** 0..1: how firmly the accent was chosen; 0 when nothing was chosen. */
    val confidence: Double = 0.0,
    val evidence: List<String> = emptyList(),
) {

    val readable: Boolean
        get() = accent != PuckAccent.UNKNOWN

    fun describe(): String = String.format(
        Locale.ROOT,
        "puck %s (%.2f) green=%.1f%% red=%.1f%% ink=%.1f%%",
        accent.label(),
        confidence,
        greenShare * 100,
        redShare * 100,
        whiteShare * 100,
    )

    companion object {
        val UNKNOWN = PuckIconReading(evidence = listOf("puck icon not read"))
    }
}

/**
 * Reads a player's puck icon from the small band beside their score.
 *
 * ### Why the band, not a point
 * The icon is ~4 % of the screen width and its exact offset differs between the two UI scales this
 * project measured, so [ScreenLayout] gives a plate-relative band rather than a pixel. Inside that
 * band the accent counts do the work: the score digit is white (no accent) and the plate backdrop is
 * either the dark maroon (no accent under [HudColour.isRedAccent]'s `r - g >= 60` bar) or the gold
 * highlight (no accent either), so only the puck can produce a dominant accent.
 *
 * ### The rules
 * 1. A band with almost no near-white pixels holds no puck - the icon is metallic on every build
 *    measured - and is [PuckAccent.UNKNOWN] rather than "whatever colour is here".
 * 2. One accent must be present ([MIN_ACCENT_SHARE]) *and* clearly beat the other
 *    ([MIN_ACCENT_MARGIN]); a puck with both (a two-tone skin) chooses neither.
 * 3. Confidence rises with the winning share and never reaches 1: this is a small glyph, and the
 *    board-side accents it is matched against are measurements of their own.
 *
 * Pure Kotlin over a [ScreenSampler]; no OCR, no template matching. Tested in `PuckIconTest` on
 * hand-built HUD frames.
 */
internal object PuckIconReader {

    /**
     * Smallest share of the band an accent must occupy to be the icon's colour.
     *
     * Measured on the real captures: the user's green puck covers 2.7-4.7 % of the band and the
     * opponent's red section 4.9-7.3 %. 2 % keeps both while a single coloured patch elsewhere in the
     * band cannot reach it.
     */
    const val MIN_ACCENT_SHARE = 0.02

    /** How far one accent must lead the other before it is called the icon's colour. */
    const val MIN_ACCENT_MARGIN = 0.010

    /**
     * Smallest near-white share that means "there is a puck here at all".
     *
     * Deliberately tiny: the opponent's icon is a dark metallic disc whose body is grey, not white, and
     * measured only 0.3-0.6 % of the band above 200. What this floor really rejects is a band with no
     * icon at all - the score digit and the name are *outside* the band, so an empty band has none.
     */
    const val MIN_PUCK_INK = 0.004

    fun read(sampler: ScreenSampler, band: ScreenRect): PuckIconReading {
        val sample = sampler.sample(band)
        if (sample.samples == 0) {
            return PuckIconReading.UNKNOWN.copy(evidence = listOf("puck band is outside the frame"))
        }

        val green = sample.greenShare
        val red = sample.redShare
        val white = sample.whiteInkShare
        val measured = String.format(
            Locale.ROOT,
            "band green=%.1f%% red=%.1f%% ink=%.1f%%",
            green * 100,
            red * 100,
            white * 100,
        )

        if (white < MIN_PUCK_INK) {
            return PuckIconReading(
                accent = PuckAccent.UNKNOWN,
                greenShare = green,
                redShare = red,
                whiteShare = white,
                confidence = 0.0,
                evidence = listOf(measured, "no puck body beside the score"),
            )
        }

        val accent = when {
            green >= MIN_ACCENT_SHARE && green - red >= MIN_ACCENT_MARGIN -> PuckAccent.GREEN
            red >= MIN_ACCENT_SHARE && red - green >= MIN_ACCENT_MARGIN -> PuckAccent.RED
            else -> PuckAccent.UNKNOWN
        }
        if (accent == PuckAccent.UNKNOWN) {
            return PuckIconReading(
                accent = PuckAccent.UNKNOWN,
                greenShare = green,
                redShare = red,
                whiteShare = white,
                confidence = 0.0,
                evidence = listOf(measured, "no dominant puck colour"),
            )
        }

        val winning = if (accent == PuckAccent.GREEN) green else red
        val confidence = (0.55 + 2.0 * (winning - MIN_ACCENT_SHARE)).coerceIn(0.55, 0.90)
        return PuckIconReading(
            accent = accent,
            greenShare = green,
            redShare = red,
            whiteShare = white,
            confidence = confidence,
            evidence = listOf(measured),
        )
    }
}
