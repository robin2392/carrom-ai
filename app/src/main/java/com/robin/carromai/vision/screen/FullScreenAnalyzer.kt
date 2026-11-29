package com.robin.carromai.vision.screen

import java.nio.ByteBuffer
import java.util.Locale

/**
 * Everything the screen (rather than the board) says about the match this frame, already decided.
 *
 * It holds no pixels: measurements, verdicts and the evidence behind them, so it can be logged,
 * stored or handed to another thread. [layout] is carried so a debug overlay can draw exactly the
 * regions that were measured.
 */
internal class ScreenState(
    val layout: ScreenLayout,
    val topLeft: PlayerHud,
    val topRight: PlayerHud,
    val userSlot: PlayerSlot,
    val userSlotSource: UserSlotSource,
    val userSlotConfidence: Double,
    val turn: TurnDecision,
    val turnText: TurnTextSignal,
    val slider: SliderHud,
    /** Time spent measuring the HUD regions, in nanoseconds. */
    val analyzeNanos: Long,
) {

    /** The player HUD for a slot. */
    fun player(slot: PlayerSlot): PlayerHud = if (slot == PlayerSlot.TOP_LEFT) topLeft else topRight

    /** The opponent's slot, given the user's. */
    val opponentSlot: PlayerSlot
        get() = userSlot.other

    fun describe(): String = buildString {
        append(String.format(Locale.ROOT, "screen %dx%d %s", layout.screenWidth, layout.screenHeight, if (layout.aspectSupported) "layout-ok" else "layout-unexpected"))
        append(" | user=").append(userSlot.label()).append(" (").append(userSlotSource.label()).append(String.format(Locale.ROOT, " %.2f)", userSlotConfidence))
        append(" | ").append(turn.describe())
        append(" | ").append(topLeft.describe())
        append(" | ").append(topRight.describe())
        append(" | ").append(slider.describe())
        append(" | banner=").append(turnText.label())
        append(String.format(Locale.ROOT, " | t=%.2fms", analyzeNanos / 1_000_000.0))
    }

    override fun toString(): String = describe()
}

/**
 * Reads the match HUD out of one frame's pixels.
 *
 * ### What it looks at
 * Only the regions [ScreenLayout] names: the two profile plates above the board, the striker-slider
 * track and the turn-banner band. The board itself is never re-read here - M3/M4 already have it -
 * and nothing is warped, copied or re-captured: [SamplerFactory] hands it the same RGBA buffer the
 * frame was validated from.
 *
 * ### Cost
 * Four small rectangle scans at most a few thousand pixels each, on the capture thread's own frame.
 * Measured on the target device it is well under a millisecond, against ~45 ms for the board and
 * ~85 ms for the objects, so the HUD layer does not change the frame budget.
 *
 * ### What it does not do
 * No OCR, no template matching, no per-frame allocation of images. A name is not read; a score is
 * not read; a banner is not read. Those would need an OCR stage, which is exactly what the
 * milestone forbids on every frame.
 */
internal class FullScreenAnalyzer(
    private val params: ScreenParams = ScreenParams(),
    private val userSlotOverride: PlayerSlot? = null,
    private val samplerFactory: (ByteBuffer, Int, Int, Int) -> ScreenSampler = ::defaultSampler,
) {

    /** Analyses one packed RGBA frame. Never throws: a bad frame is an UNKNOWN screen, not a crash. */
    fun analyze(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        boardPlayableTop: Double? = null,
    ): ScreenState {
        val start = System.nanoTime()
        val layout = ScreenLayout.derive(width, height, boardPlayableTop, params)
        val sampler = try {
            samplerFactory(buffer, width, height, rowStride)
        } catch (e: RuntimeException) {
            return unknown(width, height, layout, start, "sampler: ${e.message ?: e.javaClass.simpleName}")
        }

        val (userSlot, slotSource) = UserSlotResolver.resolve(userSlotOverride)

        val leftSample = sampler.sample(layout.leftPlayerPlate)
        val rightSample = sampler.sample(layout.rightPlayerPlate)
        val left = plate(
            PlayerSlot.TOP_LEFT,
            layout.leftPlayerPlate,
            leftSample,
            PuckIconReader.read(sampler, layout.leftPuckBand),
        )
        val right = plate(
            PlayerSlot.TOP_RIGHT,
            layout.rightPlayerPlate,
            rightSample,
            PuckIconReader.read(sampler, layout.rightPuckBand),
        )

        val sliderSample = sampler.sample(layout.sliderTrack)
        val slider = slider(layout.sliderTrack, sliderSample)

        val textSample = sampler.sample(layout.turnTextBand)
        val turnText = if (textSample.whiteInkShare >= params.turnTextInkShare) {
            TurnTextSignal.LINE_PRESENT
        } else {
            TurnTextSignal.NONE
        }

        val turn = TurnDetector.decide(left, right, turnText, slider, userSlot)

        return ScreenState(
            layout = layout,
            topLeft = left,
            topRight = right,
            userSlot = userSlot,
            userSlotSource = slotSource,
            userSlotConfidence = if (slotSource == UserSlotSource.EXPLICIT) 1.0 else UserSlotResolver.CONVENTION_CONFIDENCE,
            turn = turn,
            turnText = turnText,
            slider = slider,
            analyzeNanos = System.nanoTime() - start,
        )
    }

    private fun plate(
        slot: PlayerSlot,
        rect: ScreenRect,
        sample: RectSample,
        puck: PuckIconReading,
    ): PlayerHud {
        val gold = sample.goldShare
        val highlighted = gold >= params.highlightGoldShare
        // Confidence that the plate is highlighted at all: rises from the threshold and saturates
        // quickly, because a real highlight plate covers a large part of the plate.
        val confidence = if (highlighted) {
            (0.5 + 2.5 * (gold - params.highlightGoldShare)).coerceIn(0.5, 0.95)
        } else {
            (gold / params.highlightGoldShare).coerceIn(0.0, 0.5)
        }
        return PlayerHud(
            slot = slot,
            plate = rect,
            goldShare = gold,
            brightShare = sample.brightShare,
            highlighted = highlighted,
            highlightConfidence = confidence,
            puck = puck,
        )
    }

    private fun slider(rect: ScreenRect, sample: RectSample): SliderHud {
        val bright = sample.brightShare
        val live = bright >= params.sliderLiveBrightShare
        // How firmly the track reads: far above the threshold is a live slider, far below is a dim one.
        val distance = (bright - params.sliderLiveBrightShare) / params.sliderLiveBrightShare
        val confidence = (0.5 + 1.5 * kotlin.math.abs(distance)).coerceIn(0.0, 0.9)
        return SliderHud(rect = rect, brightShare = bright, live = live, confidence = confidence)
    }

    private fun unknown(width: Int, height: Int, layout: ScreenLayout, startNanos: Long, reason: String): ScreenState {
        val placeholder = PlayerHud(PlayerSlot.TOP_LEFT, ScreenRect.EMPTY, 0.0, 0.0, false, 0.0)
        return ScreenState(
            layout = layout,
            topLeft = placeholder,
            topRight = placeholder.copy(slot = PlayerSlot.TOP_RIGHT),
            userSlot = UserSlotResolver.CONVENTION_SLOT,
            userSlotSource = UserSlotSource.LAYOUT_CONVENTION,
            userSlotConfidence = 0.0,
            turn = TurnDecision(ActiveTurn.UNKNOWN, 0.0, listOf(reason)),
            turnText = TurnTextSignal.NONE,
            slider = SliderHud(layout.sliderTrack, 0.0, false, 0.0),
            analyzeNanos = System.nanoTime() - startNanos,
        )
    }

    companion object {
        /** The production sampler: reads the capture's own RGBA bytes, no copy. */
        fun defaultSampler(buffer: ByteBuffer, width: Int, height: Int, rowStride: Int): ScreenSampler =
            RgbaScreenSampler(buffer, width, height, rowStride)
    }
}
