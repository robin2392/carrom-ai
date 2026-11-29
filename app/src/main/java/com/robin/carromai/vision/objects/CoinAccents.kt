package com.robin.carromai.vision.objects

import com.robin.carromai.vision.screen.HudColour
import java.util.Locale

/**
 * The colour accent a coin group wears, in the same two families the HUD puck icons use.
 *
 * The board layer already tells the two coin groups apart *by brightness* (`WHITE_COIN` = brighter,
 * `BLACK_COIN` = darker), which says nothing about who owns them. This measures a second, independent
 * property of each group - is its artwork green, or red/orange? - so the HUD's green/red puck icons can
 * be matched to a group. It is evidence measured from the frame, never a fixed "white is the user".
 */
internal enum class CoinAccent {
    GREEN,
    RED,
    NEUTRAL,
    ;

    fun label(): String = when (this) {
        GREEN -> "green"
        RED -> "red"
        NEUTRAL -> "neutral"
    }
}

/** Both groups' accents, with the shares they were decided from. */
internal data class CoinAccents(
    val brighter: CoinAccent = CoinAccent.NEUTRAL,
    val darker: CoinAccent = CoinAccent.NEUTRAL,
    val brighterGreen: Double = 0.0,
    val brighterRed: Double = 0.0,
    val darkerGreen: Double = 0.0,
    val darkerRed: Double = 0.0,
    /** Coin objects that were actually sampled. */
    val coins: Int = 0,
) {

    /** True when the two groups wear different, identifiable accents - the minimum for a mapping. */
    val distinguishable: Boolean
        get() = coins > 0 &&
            brighter != CoinAccent.NEUTRAL &&
            darker != CoinAccent.NEUTRAL &&
            brighter != darker

    fun describe(): String = String.format(
        Locale.ROOT,
        "coin accents: brighter=%s (g%.0f%% r%.0f%%) darker=%s (g%.0f%% r%.0f%%) n=%d",
        brighter.label(),
        brighterGreen * 100,
        brighterRed * 100,
        darker.label(),
        darkerGreen * 100,
        darkerRed * 100,
        coins,
    )

    companion object {
        val NONE = CoinAccents()
    }
}

/**
 * Measures each coin group's accent from the rectified board.
 *
 * Every coin's inner disc is sampled and its pixels counted against the two accent predicates. The
 * share is taken over *all* sampled pixels of the group, so a striped coin (half white, half accent)
 * reports roughly the share of its accent half; the decision only needs one group to lead on green and
 * the other on red, and both groups to be identifiable at all.
 *
 * Pure Kotlin over the warp's BGR bytes, unit-tested in `CoinAccentsTest`.
 */
internal object CoinAccentsReader {

    /** Smallest share of a group's pixels that has to carry an accent. */
    const val MIN_SHARE = 0.05

    /** How far one accent must lead the other within a group. */
    const val MIN_MARGIN = 0.03

    fun measure(width: Int, height: Int, bgr: ByteArray, objects: List<DetectedObject>): CoinAccents {
        if (width <= 0 || height <= 0 || bgr.size < width * height * 3) return CoinAccents.NONE

        val bright = objects.filter { it.type == ObjectType.WHITE_COIN }
        val dark = objects.filter { it.type == ObjectType.BLACK_COIN }
        if (bright.isEmpty() || dark.isEmpty()) return CoinAccents(coins = bright.size + dark.size)

        val (brightGreen, brightRed, brightSamples) = tally(width, height, bgr, bright)
        val (darkGreen, darkRed, darkSamples) = tally(width, height, bgr, dark)
        if (brightSamples == 0 || darkSamples == 0) return CoinAccents(coins = bright.size + dark.size)

        return CoinAccents(
            brighter = accentOf(brightGreen, brightRed),
            darker = accentOf(darkGreen, darkRed),
            brighterGreen = brightGreen,
            brighterRed = brightRed,
            darkerGreen = darkGreen,
            darkerRed = darkRed,
            coins = bright.size + dark.size,
        )
    }

    /** Green share, red share and sample count over one group's coin discs. */
    private fun tally(
        width: Int,
        height: Int,
        bgr: ByteArray,
        group: List<DetectedObject>,
    ): Triple<Double, Double, Int> {
        var samples = 0
        var green = 0
        var red = 0
        for (coin in group) {
            val radius = coin.radius * width * 0.80
            val cx = coin.center.x * width
            val cy = coin.center.y * height
            val x0 = (cx - radius).toInt().coerceIn(0, width - 1)
            val x1 = (cx + radius).toInt().coerceIn(x0 + 1, width)
            val y0 = (cy - radius).toInt().coerceIn(0, height - 1)
            val y1 = (cy + radius).toInt().coerceIn(y0 + 1, height)
            for (y in y0 until y1) {
                for (x in x0 until x1) {
                    val dx = x - cx
                    val dy = y - cy
                    if (dx * dx + dy * dy > radius * radius) continue
                    val offset = (y * width + x) * 3
                    if (offset + 2 >= bgr.size) continue
                    val b = bgr[offset].toInt() and 0xFF
                    val g = bgr[offset + 1].toInt() and 0xFF
                    val r = bgr[offset + 2].toInt() and 0xFF
                    samples++
                    if (HudColour.isGreenAccent(r, g, b)) green++
                    if (HudColour.isRedAccent(r, g, b)) red++
                }
            }
        }
        if (samples == 0) return Triple(0.0, 0.0, 0)
        return Triple(green.toDouble() / samples, red.toDouble() / samples, samples)
    }

    private fun accentOf(green: Double, red: Double): CoinAccent = when {
        green >= MIN_SHARE && green - red >= MIN_MARGIN -> CoinAccent.GREEN
        red >= MIN_SHARE && red - green >= MIN_MARGIN -> CoinAccent.RED
        else -> CoinAccent.NEUTRAL
    }
}
