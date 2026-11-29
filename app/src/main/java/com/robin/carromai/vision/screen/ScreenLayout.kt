package com.robin.carromai.vision.screen

import java.util.Locale

/**
 * Tunables of full-screen understanding, in one place and validated.
 *
 * Every number here is a **share of the screen**, never a pixel count, so the same layout works on
 * any resolution. They were measured on two real Carrom Pool layouts that share the game's 0.46
 * screen aspect but not its UI scale (one 588x1280 capture, one 1272x2772 device capture): the
 * profile plates sit above the board, the striker slider under it, the turn banner at the very
 * bottom. Because the two layouts *do* differ in UI scale, nothing here is trusted blindly - see
 * [ScreenLayout.derive] - and a frame whose aspect is far from the supported band is reported as an
 * unsupported layout instead of being forced through these numbers.
 */
internal data class ScreenParams(
    /** Top of the player-UI band, as a share of screen height. */
    val hudTop: Double = 0.004,
    /**
     * Tallest the player-UI band may get, as a share of screen height.
     *
     * The band is the space between the top of the screen and the board, so it is clamped: an
     * extreme value (no board detected, or a board filling the screen) must not make the profile
     * plates cover half the frame.
     */
    val hudMaxHeight: Double = 0.30,
    /** Width of the left/right player plate, as a share of screen width, measured from its edge. */
    val playerPlateWidth: Double = 0.34,
    /** Gold share of a plate above which that player's profile looks highlighted. */
    val highlightGoldShare: Double = 0.10,
    /** Gold share advantage one plate needs over the other before the highlight is called one-sided. */
    val highlightGoldMargin: Double = 0.05,
    /** Striker-slider track, as shares of the screen. */
    val sliderLeft: Double = 0.18,
    val sliderRight: Double = 0.84,
    val sliderTop: Double = 0.845,
    val sliderBottom: Double = 0.915,
    /** Bright share of the slider track above which the slider looks live (the player may shoot). */
    val sliderLiveBrightShare: Double = 0.35,
    /** Turn-banner band, as shares of the screen: the line above the bottom buttons. */
    val turnTextLeft: Double = 0.12,
    val turnTextRight: Double = 0.88,
    val turnTextTop: Double = 0.925,
    val turnTextBottom: Double = 0.995,
    /** White-ink share of the banner band above which a text line is considered present. */
    val turnTextInkShare: Double = 0.035,
    /**
     * The player's **puck icon**, as shares of the player plate: the small coin glyph the game draws
     * beside the score, telling which side of the board that player owns.
     *
     * Measured on two layouts (a 588x1280 reference capture and 1272x2772 device captures, both
     * 0.459 aspect): the icon sits in the plate's lower third, a little in from the screen edge, and
     * is mirrored for the right-hand player. As a share of plate width the left icon spans
     * 0.18..0.50 and the right one 0.50..0.82; as a share of plate height it spans 0.52..0.86. The
     * band is generous on purpose - locating an icon this small is a colour question, not a geometry
     * one, and the score text next to it carries no accent colour.
     */
    val puckLeftStart: Double = 0.18,
    val puckLeftEnd: Double = 0.50,
    val puckTop: Double = 0.52,
    val puckBottom: Double = 0.86,
    /**
     * Screen aspects (width / height) the layout above is known to describe.
     *
     * Both real layouts measured are 0.459. The band is deliberately wide enough for a tablet-ish
     * 0.5 and a tall 0.42 phone, and narrow enough that a landscape frame (1.7+) is refused rather
     * than silently mis-read.
     */
    val minAspect: Double = 0.38,
    val maxAspect: Double = 0.56,
) {

    init {
        require(hudTop >= 0.0 && hudTop < 0.2) { "hudTop must be near the top of the screen" }
        require(hudMaxHeight > 0.05 && hudMaxHeight < 0.6) { "hudMaxHeight must be a band" }
        require(playerPlateWidth > 0.05 && playerPlateWidth < 0.5) { "playerPlateWidth must be a plate" }
        require(highlightGoldShare in 0.0..1.0) { "highlightGoldShare must be a share" }
        require(highlightGoldMargin >= 0.0) { "highlightGoldMargin cannot be negative" }
        require(sliderLeft >= 0.0 && sliderRight <= 1.0 && sliderLeft < sliderRight) { "slider band must be inside the screen" }
        require(sliderTop >= 0.0 && sliderBottom <= 1.0 && sliderTop < sliderBottom) { "slider rows must be inside the screen" }
        require(sliderLiveBrightShare in 0.0..1.0) { "sliderLiveBrightShare must be a share" }
        require(turnTextLeft >= 0.0 && turnTextRight <= 1.0 && turnTextLeft < turnTextRight) { "turn text band must be inside the screen" }
        require(turnTextTop >= 0.0 && turnTextBottom <= 1.0 && turnTextTop < turnTextBottom) { "turn text rows must be inside the screen" }
        require(turnTextInkShare in 0.0..1.0) { "turnTextInkShare must be a share" }
        require(puckLeftStart >= 0.0 && puckLeftEnd <= 1.0 && puckLeftStart < puckLeftEnd) { "puck band must be inside the plate" }
        require(puckTop >= 0.0 && puckBottom <= 1.0 && puckTop < puckBottom) { "puck rows must be inside the plate" }
        require(minAspect > 0.0 && minAspect < maxAspect) { "aspect band must be ordered" }
    }
}

/**
 * Where the HUD is on this frame, in normalized screen coordinates.
 *
 * Derived once per frame from the screen size and, when a board is locked, from the board's own top
 * edge: the profile plates live in the space between the top of the screen and the board, so the
 * board detection M3 already does is what makes this layout independent of the game's UI scale.
 * Without a board the band falls back to a fixed share of the screen, and [boardAnchored] says so.
 */
internal data class ScreenLayout(
    val screenWidth: Int,
    val screenHeight: Int,
    /** The whole player-UI band above the board. */
    val hudBand: ScreenRect,
    /** Left player's plate: avatar, name and score chips. */
    val leftPlayerPlate: ScreenRect,
    /** Right player's plate. Never assumed to be the opponent - see [TurnDetector]. */
    val rightPlayerPlate: ScreenRect,
    /** The striker-position slider's track. */
    val sliderTrack: ScreenRect,
    /** The band the turn banner occupies. */
    val turnTextBand: ScreenRect,
    /** Where the left player's puck icon sits. */
    val leftPuckBand: ScreenRect = ScreenRect.EMPTY,
    /** Where the right player's puck icon sits (mirrored within the right plate). */
    val rightPuckBand: ScreenRect = ScreenRect.EMPTY,
    /** True when [hudBand] came from the board's top edge rather than a default share. */
    val boardAnchored: Boolean,
    /** True when the screen's aspect is one the layout was validated for. */
    val aspectSupported: Boolean,
) {

    val aspect: Double
        get() = screenWidth.toDouble() / screenHeight

    /** The puck-icon band of a slot. */
    fun puckBand(slot: PlayerSlot): ScreenRect =
        if (slot == PlayerSlot.TOP_LEFT) leftPuckBand else rightPuckBand

    fun describe(): String = String.format(
        Locale.ROOT,
        "screen %dx%d aspect=%.3f hud=%s (%s) left=%s right=%s slider=%s text=%s",
        screenWidth,
        screenHeight,
        aspect,
        hudBand.describe(),
        if (boardAnchored) "board-anchored" else "default",
        leftPlayerPlate.describe(),
        rightPlayerPlate.describe(),
        sliderTrack.describe(),
        turnTextBand.describe(),
    )

    companion object {

        /**
         * Builds the layout for a frame.
         *
         * @param boardPlayableTop top of the playable surface in normalized screen coordinates, when
         *   a board is locked; `null` otherwise.
         */
        fun derive(
            screenWidth: Int,
            screenHeight: Int,
            boardPlayableTop: Double? = null,
            params: ScreenParams = ScreenParams(),
        ): ScreenLayout {
            require(screenWidth > 0 && screenHeight > 0) { "layout needs a non-empty screen" }

            val aspect = screenWidth.toDouble() / screenHeight
            val supported = aspect in params.minAspect..params.maxAspect

            // The plates sit between the top of the screen and the board. Anchoring on the board is
            // what makes two different UI scales describe themselves correctly; without a board the
            // band falls back to a conservative share of the screen.
            val anchored = boardPlayableTop != null && boardPlayableTop > 0.08
            val bottom = if (anchored) {
                (boardPlayableTop!! * 0.92).coerceAtMost(params.hudMaxHeight)
            } else {
                params.hudMaxHeight * 0.66
            }
            val hud = ScreenRect(params.hudTop, params.hudTop, 1.0 - params.hudTop, bottom)

            val left = ScreenRect(
                left = 0.0,
                top = hud.top,
                right = params.playerPlateWidth,
                bottom = hud.bottom,
            )
            val right = ScreenRect(
                left = 1.0 - params.playerPlateWidth,
                top = hud.top,
                right = 1.0,
                bottom = hud.bottom,
            )

            return ScreenLayout(
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                hudBand = hud,
                leftPlayerPlate = left,
                rightPlayerPlate = right,
                sliderTrack = ScreenRect(params.sliderLeft, params.sliderTop, params.sliderRight, params.sliderBottom),
                turnTextBand = ScreenRect(params.turnTextLeft, params.turnTextTop, params.turnTextRight, params.turnTextBottom),
                leftPuckBand = puckBandOf(left, params.puckLeftStart, params.puckLeftEnd, params.puckTop, params.puckBottom),
                rightPuckBand = puckBandOf(
                    right,
                    1.0 - params.puckLeftEnd,
                    1.0 - params.puckLeftStart,
                    params.puckTop,
                    params.puckBottom,
                ),
                boardAnchored = anchored,
                aspectSupported = supported,
            )
        }

        /** A plate-relative band as screen coordinates. */
        private fun puckBandOf(
            plate: ScreenRect,
            start: Double,
            end: Double,
            top: Double,
            bottom: Double,
        ): ScreenRect = ScreenRect(
            left = plate.left + plate.width * start,
            top = plate.top + plate.height * top,
            right = plate.left + plate.width * end,
            bottom = plate.top + plate.height * bottom,
        )
    }
}
