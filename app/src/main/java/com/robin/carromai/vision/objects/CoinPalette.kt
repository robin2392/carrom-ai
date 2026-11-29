package com.robin.carromai.vision.objects

import java.util.Locale

/**
 * The colour families a carrom coin can be described with.
 *
 * These are **perceptual families**, not fixed RGB values: every rule behind them uses channel
 * relations and a brightness band, so a skin that paints its "green" teal or its "red" crimson still
 * falls in the right family. A player's description (`white and green`) is parsed into a set of these,
 * and each detected disc's measured palette is compared against that set.
 */
internal enum class CoinColour(val label: String) {
    WHITE("white"),
    BLACK("black"),
    GREY("grey"),
    RED("red"),
    GREEN("green"),
    BLUE("blue"),
    YELLOW("yellow"),
    ORANGE("orange"),
    PURPLE("purple"),
    ;

    companion object {
        /**
         * Words a player may type, mapped onto one family.
         *
         * Deliberately generous: "silver" is a light grey, "navy" a blue, "violet" a purple. Words
         * that describe a *pattern* rather than a colour ("stripes", "with", "and") are not colours
         * and are ignored by the parser instead of being invented into one.
         */
        val WORDS: Map<String, CoinColour> = buildMap {
            put("white", WHITE)
            put("light", WHITE)
            put("ivory", WHITE)
            put("cream", WHITE)
            put("black", BLACK)
            put("dark", BLACK)
            put("grey", GREY)
            put("gray", GREY)
            put("silver", GREY)
            put("steel", GREY)
            put("red", RED)
            put("crimson", RED)
            put("maroon", RED)
            put("green", GREEN)
            put("emerald", GREEN)
            put("teal", GREEN)
            put("blue", BLUE)
            put("navy", BLUE)
            put("azure", BLUE)
            put("yellow", YELLOW)
            put("gold", YELLOW)
            put("golden", YELLOW)
            put("orange", ORANGE)
            put("amber", ORANGE)
            put("purple", PURPLE)
            put("violet", PURPLE)
            put("lilac", PURPLE)
            put("magenta", PURPLE)
        }
    }
}

/**
 * A disc's measured colour composition: the share of its interior that each [CoinColour] family
 * covers.
 *
 * ### Why a palette rather than a mean colour
 * A white-and-green striped coin has a mean colour that is a muddy pale green - the same mean a plain
 * khaki coin could have. Two *regions* with different colours are invisible to an average but obvious
 * in a palette, and stripes are exactly the pattern the target game's skins use. A palette therefore
 * answers "is there enough white **and** enough green here", which is what a written description
 * actually says.
 *
 * Measured over the disc's inner area only ([CoinPaletteReader.INNER] of the radius), so the rim's
 * antialiasing against the wood cannot tint it.
 */
internal data class CoinPalette(
    val fractions: Map<CoinColour, Double> = emptyMap(),
    /** Pixels actually sampled; 0 means "no colour was measured", never "all colours 0". */
    val samples: Int = 0,
    /**
     * Mean luminance (0..255) of the pixels classified GREY, or 0 when it was not recorded.
     *
     * Grey alone cannot say whether it is a white coin in shadow or a black coin under a highlight.
     * Its brightness can: on the live board a black coin measures ~65 and a white one ~220. Profile
     * matching uses this to fold grey into white or black instead of giving every grey pixel to both.
     */
    val greyLuminance: Double = 0.0,
) {

    val measured: Boolean
        get() = samples > 0

    /** True when [greyLuminance] carries a real measurement rather than the default. */
    val greyBrightnessKnown: Boolean
        get() = measured && greyLuminance > 0.0

    fun share(colour: CoinColour): Double = fractions[colour] ?: 0.0

    /** The family covering the largest share, or null when nothing was measured. */
    val dominant: CoinColour?
        get() = if (!measured) null else fractions.maxByOrNull { it.value }?.key

    /** "white 52%, green 31%" - the two or three families that actually describe the disc. */
    fun describe(): String {
        if (!measured) return "no colour measured"
        val top = fractions.entries
            .filter { it.value >= MIN_REPORTED_SHARE }
            .sortedByDescending { it.value }
            .take(3)
            .joinToString(", ") { String.format(Locale.ROOT, "%s %.0f%%", it.key.label, it.value * 100) }
        return top.ifEmpty { "no dominant colour" }
    }

    /** The palette as one line of numbers, for persistence and logging. */
    fun encode(): String = String.format(
        Locale.ROOT,
        "%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.4f,%.1f",
        share(CoinColour.WHITE),
        share(CoinColour.BLACK),
        share(CoinColour.GREY),
        share(CoinColour.RED),
        share(CoinColour.GREEN),
        share(CoinColour.BLUE),
        share(CoinColour.YELLOW),
        share(CoinColour.ORANGE),
        share(CoinColour.PURPLE),
        greyLuminance,
    )

    companion object {
        val EMPTY = CoinPalette()

        /** Families below this share are not worth printing in a diagnostics line. */
        private const val MIN_REPORTED_SHARE = 0.05

        /** Decodes [encode]'s output, or returns [EMPTY] for anything malformed. */
        fun decode(text: String, samples: Int = 1): CoinPalette {
            val values = text.split(',').mapNotNull { it.trim().toDoubleOrNull() }
            // Nine values is a palette saved before grey brightness was recorded; keep reading it.
            if (values.size != CoinColour.entries.size && values.size != CoinColour.entries.size + 1) {
                return EMPTY
            }
            return CoinPalette(
                fractions = CoinColour.entries.mapIndexed { index, colour -> colour to values[index] }.toMap(),
                samples = samples,
                greyLuminance = values.getOrElse(CoinColour.entries.size) { 0.0 },
            )
        }
    }
}

/**
 * Measures a disc's palette from the rectified board's BGR bytes.
 *
 * ### The colour rules
 * Every pixel is assigned to **at most one** family, in a fixed order, so the shares always sum to 1:
 *
 * - near-white and near-black first (high brightness with little spread, or almost no brightness);
 * - greys next (little spread but mid brightness): silver coin bodies, not coloured artwork;
 * - then hue families by channel dominance: green, blue, purple, yellow, orange, red.
 *
 * Purple is tested before red because violet coin artwork has a strong red channel *and* a stronger
 * blue one - testing red first would call the game's violet coins red.
 *
 * Pure Kotlin over a byte array, unit-tested in `CoinPaletteTest`.
 */
internal object CoinPaletteReader {

    /** Share of the reported radius that is sampled: the inner disc, away from the rim. */
    const val INNER = 0.72

    fun measure(
        width: Int,
        height: Int,
        bgr: ByteArray,
        centerX: Double,
        centerY: Double,
        radius: Double,
        step: Int = 1,
    ): CoinPalette {
        if (width <= 0 || height <= 0 || bgr.size < width * height * 3) return CoinPalette.EMPTY
        val cx = centerX * width
        val cy = centerY * height
        // Radius is a fraction of the playable side, which is the warp's width for a square warp.
        val r = radius * minOf(width, height) * INNER
        if (!cx.isFinite() || !cy.isFinite() || !r.isFinite() || r < 1.5) return CoinPalette.EMPTY

        val counts = IntArray(CoinColour.entries.size)
        var samples = 0
        var greyLuminance = 0.0
        var greyPixels = 0
        val x0 = (cx - r).toInt().coerceAtLeast(0)
        val x1 = (cx + r).toInt().coerceAtMost(width - 1)
        val y0 = (cy - r).toInt().coerceAtLeast(0)
        val y1 = (cy + r).toInt().coerceAtMost(height - 1)
        val limitSq = r * r
        val stride = step.coerceAtLeast(1)
        for (y in y0..y1 step stride) {
            for (x in x0..x1 step stride) {
                val dx = x - cx
                val dy = y - cy
                if (dx * dx + dy * dy > limitSq) continue
                val offset = (y * width + x) * 3
                if (offset + 2 >= bgr.size) continue
                val b = bgr[offset].toInt() and 0xFF
                val g = bgr[offset + 1].toInt() and 0xFF
                val rChannel = bgr[offset + 2].toInt() and 0xFF
                val family = familyOf(b, g, rChannel)
                counts[family.ordinal]++
                if (family == CoinColour.GREY) {
                    greyLuminance += 0.114 * b + 0.587 * g + 0.299 * rChannel
                    greyPixels++
                }
                samples++
            }
        }
        if (samples == 0) return CoinPalette.EMPTY
        return CoinPalette(
            fractions = CoinColour.entries.mapIndexed { index, colour ->
                colour to counts[index].toDouble() / samples
            }.toMap(),
            samples = samples,
            greyLuminance = if (greyPixels > 0) greyLuminance / greyPixels else 0.0,
        )
    }

    /** The one family a BGR pixel belongs to. */
    fun familyOf(b: Int, g: Int, r: Int): CoinColour {
        val max = maxOf(b, g, r)
        val min = minOf(b, g, r)
        val spread = max - min
        val luminance = 0.114 * b + 0.587 * g + 0.299 * r
        return when {
            luminance >= 178.0 && spread <= 55 -> CoinColour.WHITE
            luminance <= 52.0 -> CoinColour.BLACK
            spread <= 36 -> CoinColour.GREY
            // Violet/magenta: both red and blue lead green and there is real blue. Tested before green
            // and blue because the game's violet coins have b = 166 and r = 96, which would otherwise
            // be called plain blue.
            b >= 80 && b - g >= 25 && r - g >= 20 -> CoinColour.PURPLE
            g - r >= 18 && g - b >= 12 -> CoinColour.GREEN
            b - r >= 22 && b - g >= 12 -> CoinColour.BLUE
            r >= 110 && g >= 100 && b + 35 <= g && kotlin.math.abs(r - g) <= 60 -> CoinColour.YELLOW
            r - g >= 22 && g - b >= 22 && r - b >= 70 -> CoinColour.ORANGE
            r - g >= 38 && r - b >= 38 -> CoinColour.RED
            else -> CoinColour.GREY
        }
    }
}
