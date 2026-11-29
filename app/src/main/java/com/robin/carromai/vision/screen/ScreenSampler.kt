package com.robin.carromai.vision.screen

import java.nio.ByteBuffer

/**
 * A rectangle in **screen** coordinates: normalized 0..1 over the whole captured frame, `(0,0)`
 * top-left, `(1,1)` bottom-right.
 *
 * Screen coordinates, not board coordinates: this is the layer that understands the parts of the
 * game screen *around* the board (profile plates, score chips, the striker slider, the turn
 * banner), so it cannot use the board's own square. Everything is normalized, so the same layout
 * description works at every resolution.
 */
internal data class ScreenRect(
    val left: Double,
    val top: Double,
    val right: Double,
    val bottom: Double,
) {

    init {
        require(right >= left) { "right must not be left of left" }
        require(bottom >= top) { "bottom must not be above top" }
    }

    val width: Double
        get() = right - left

    val height: Double
        get() = bottom - top

    val isEmpty: Boolean
        get() = width <= 0.0 || height <= 0.0

    val centerX: Double
        get() = (left + right) / 2.0

    val centerY: Double
        get() = (top + bottom) / 2.0

    /** The part of this rectangle inside [other]; empty when the two do not overlap. */
    fun intersect(other: ScreenRect): ScreenRect {
        val x0 = maxOf(left, other.left)
        val y0 = maxOf(top, other.top)
        val x1 = minOf(right, other.right)
        val y1 = minOf(bottom, other.bottom)
        return if (x1 <= x0 || y1 <= y0) EMPTY else ScreenRect(x0, y0, x1, y1)
    }

    /** This rectangle moved so that its mirror image sits where it did (left <-> right). */
    fun mirrored(): ScreenRect = ScreenRect(1.0 - right, top, 1.0 - left, bottom)

    /** This rectangle grown by [fraction] of its own size on every side, clipped to the screen. */
    fun grown(fraction: Double): ScreenRect = ScreenRect(
        left = (left - width * fraction).coerceIn(0.0, 1.0),
        top = (top - height * fraction).coerceIn(0.0, 1.0),
        right = (right + width * fraction).coerceIn(0.0, 1.0),
        bottom = (bottom + height * fraction).coerceIn(0.0, 1.0),
    )

    fun describe(): String = "%.3f,%.3f..%.3f,%.3f".format(java.util.Locale.ROOT, left, top, right, bottom)

    companion object {
        val FULL = ScreenRect(0.0, 0.0, 1.0, 1.0)
        val EMPTY = ScreenRect(0.0, 0.0, 0.0, 0.0)

        fun of(left: Double, top: Double, width: Double, height: Double): ScreenRect =
            ScreenRect(left, top, left + width, top + height)
    }
}

/**
 * What a sampled rectangle contained, as counts rather than means, so a caller can ask "how much of
 * this region is gold?" without the sampler knowing what gold is used for.
 *
 * The predicates are in [HudColour] and are deliberately coarse: they answer *which family* a pixel
 * belongs to (the game's gold/yellow highlight, white text ink, a bright fill), never a precise
 * colour. Everything downstream works on shares, so the answer degrades gracefully with a different
 * skin or a slightly different palette.
 */
internal data class RectSample(
    val samples: Int,
    val meanR: Double,
    val meanG: Double,
    val meanB: Double,
    val gold: Int,
    val whiteInk: Int,
    val bright: Int,
    /** Pixels carrying a green accent: the stripe of a green/white puck icon, or a green coin stripe. */
    val green: Int = 0,
    /** Pixels carrying a red/crimson accent: the red puck icon's colour, or a red coin artwork. */
    val red: Int = 0,
) {

    val goldShare: Double
        get() = share(gold)

    val whiteInkShare: Double
        get() = share(whiteInk)

    val greenShare: Double
        get() = share(green)

    val redShare: Double
        get() = share(red)

    val brightShare: Double
        get() = share(bright)

    /** Perceptual brightness of the region's mean colour, 0..255. */
    val luminance: Double
        get() = 0.299 * meanR + 0.587 * meanG + 0.114 * meanB

    private fun share(count: Int): Double = if (samples <= 0) 0.0 else count.toDouble() / samples

    companion object {
        val EMPTY = RectSample(0, 0.0, 0.0, 0.0, 0, 0, 0, 0, 0)
    }
}

/** The colour families the HUD is made of, as pixel predicates. */
internal object HudColour {

    /**
     * The game's gold/yellow: the highlight plate behind the active player's profile, the turn
     * banner's accent, and the striker's glow.
     *
     * Measured on real Carrom Pool frames, the highlight plate and the striker's glow sit around RGB
     * (232, 190, 74) / (250, 205, 60): red well above blue, green between them, and **very little
     * blue**. The blue ceiling is what makes this usable inside the rectified board at all: the board's
     * own lit wood measures about (215, 180, 140), which clears a loose `b <= 140` test and once made
     * the glow scan lock onto half the board. 110 keeps every measured gold while refusing the wood,
     * and the `r - b`/`g - b` floors keep it away from the game's dark red backdrop.
     */
    fun isGold(r: Int, g: Int, b: Int): Boolean =
        r >= 150 && g >= 100 && b <= 110 && (r - b) >= 90 && (g - b) >= 55

    /**
     * The striker's **turn glow**: bright and warm, but not as saturated as the highlight plate.
     *
     * Measured on the rectified board of a live frame, the halo around a highlighted striker is a
     * near-white amber (around RGB 250, 225, 140) with saturated orange at its inner ring, while the
     * board's lit wood is about (215, 180, 140) - only a little darker and less warm. The two separate
     * on brightness first and warmth second: wood sits at luma ~186 with `r - b` ~75, the halo at luma
     * 220+ with `r - b` 100+. That is why the glow has its own predicate instead of reusing
     * [isGold]: the gold test that finds the HUD's highlight plate would either miss this halo or
     * accept the whole board.
     */
    fun isGlow(r: Int, g: Int, b: Int): Boolean {
        if (r < 230 || (r - b) < 80) return false
        val luma = 0.299 * r + 0.587 * g + 0.114 * b
        return luma >= 195.0
    }

    /** White text ink: the turn banner and player names. Deliberately strict, so dim UI is not ink. */
    fun isWhiteInk(r: Int, g: Int, b: Int): Boolean = r >= 200 && g >= 200 && b >= 200

    /** Anything clearly brighter than the game's dark red backdrop. */
    fun isBright(r: Int, g: Int, b: Int): Boolean = 0.299 * r + 0.587 * g + 0.114 * b >= 120

    /**
     * A **green** accent: the stripe of a green/white puck icon, or the green band of a coin skin.
     *
     * Measured on the HUD puck icon of a real device capture, the green ring is around RGB
     * (46, 142, 60): green far above both other channels. The board's wood is (215, 180, 140), where
     * green is *below* red, so wood can never satisfy this; white (the other half of the puck, and
     * the score text) has no channel gap at all.
     */
    fun isGreenAccent(r: Int, g: Int, b: Int): Boolean =
        g >= 70 && (g - r) >= 30 && (g - b) >= 20

    /**
     * A **red** accent: the crimson section of a puck icon, or a red/orange coin artwork.
     *
     * The bar is deliberately high on `r - g`. The game's backdrop is a dark maroon near
     * RGB (96, 30, 30) with `r - g` around 65, and the gold highlight is (232, 190, 74) with `r - g`
     * around 42 - both would pass a loose warm test. A crimson puck measures 120+ there, and the
     * orange coin skins of the captured builds 75-95, so 60 separates the artwork from the furniture.
     */
    fun isRedAccent(r: Int, g: Int, b: Int): Boolean =
        r >= 100 && (r - g) >= 60 && (r - b) >= 50
}

/**
 * Reads small rectangles out of a captured frame.
 *
 * The production implementation ([RgbaScreenSampler]) walks a subsampled grid over the packed RGBA
 * bytes the capture already holds - no Mat, no Bitmap, no copy of the frame - so asking the HUD a
 * question costs a few thousand byte reads. The interface exists so the rules above it can be
 * unit-tested on a hand-built frame with no device and no native library.
 */
internal interface ScreenSampler {
    val width: Int
    val height: Int

    fun sample(rect: ScreenRect): RectSample
}

/**
 * [ScreenSampler] over one packed RGBA frame (`width * 4` bytes per row, or [rowStride]).
 *
 * Only the requested rectangles are read, on a grid of at most [maxSamples] pixels, so the cost is
 * bounded by the HUD's size rather than the screen's: a profile plate is ~20k pixels of a 1272x2772
 * frame and is sampled at a few hundred points. Out-of-range reads are skipped rather than clamped,
 * so a rectangle that runs off the frame simply reports fewer samples.
 */
internal class RgbaScreenSampler(
    private val buffer: ByteBuffer,
    override val width: Int,
    override val height: Int,
    private val rowStride: Int = width * 4,
    private val maxSamples: Int = 1024,
) : ScreenSampler {

    init {
        require(width > 0 && height > 0) { "sampler needs a non-empty frame" }
        require(rowStride >= width * 4) { "row stride must hold a whole row" }
        require(maxSamples > 0) { "maxSamples must be positive" }
    }

    override fun sample(rect: ScreenRect): RectSample {
        if (rect.isEmpty) return RectSample.EMPTY

        val x0 = (rect.left * width).toInt().coerceIn(0, width - 1)
        val x1 = (rect.right * width).toInt().coerceIn(x0 + 1, width)
        val y0 = (rect.top * height).toInt().coerceIn(0, height - 1)
        val y1 = (rect.bottom * height).toInt().coerceIn(y0 + 1, height)

        val area = (x1 - x0).toLong() * (y1 - y0).toLong()
        val step = if (area <= maxSamples) 1 else kotlin.math.ceil(kotlin.math.sqrt(area.toDouble() / maxSamples)).toInt().coerceAtLeast(1)

        var samples = 0
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        var gold = 0
        var white = 0
        var bright = 0
        var green = 0
        var red = 0

        val limit = buffer.limit()
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                val offset = y * rowStride + x * 4
                if (offset + 2 < limit) {
                    val r = buffer.get(offset).toInt() and 0xFF
                    val g = buffer.get(offset + 1).toInt() and 0xFF
                    val b = buffer.get(offset + 2).toInt() and 0xFF
                    samples++
                    sumR += r
                    sumG += g
                    sumB += b
                    if (HudColour.isGold(r, g, b)) gold++
                    if (HudColour.isWhiteInk(r, g, b)) white++
                    if (HudColour.isBright(r, g, b)) bright++
                    if (HudColour.isGreenAccent(r, g, b)) green++
                    if (HudColour.isRedAccent(r, g, b)) red++
                }
                x += step
            }
            y += step
        }

        if (samples == 0) return RectSample.EMPTY
        return RectSample(
            samples = samples,
            meanR = sumR.toDouble() / samples,
            meanG = sumG.toDouble() / samples,
            meanB = sumB.toDouble() / samples,
            gold = gold,
            whiteInk = white,
            bright = bright,
            green = green,
            red = red,
        )
    }
}
