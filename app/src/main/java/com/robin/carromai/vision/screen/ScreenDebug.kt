package com.robin.carromai.vision.screen

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.util.Locale

/**
 * Turns a [GameState] into the debug card's lines and an annotated full-screen frame.
 *
 * ### Explicit labels, never guesses
 * Every ownership-ish line says how sure it is and on what: `turn UNKNOWN (0.10)`, `user=top-left
 * (layout-convention 0.75)`, `puck colours user=unknown`. A highlighted plate is printed as
 * `HIGHLIGHTED`, never as "your turn"; a striker with no baseline is printed as `owner?`. The point
 * of the card is to see the evidence, including the evidence that is missing.
 *
 * ### Cost
 * One downscaled bitmap per published snapshot, at the same cadence the board card already uses
 * (`BoardDebug.shouldPublish`), so nothing new runs while the app screen is hidden.
 */
internal object ScreenDebug {

    private const val PREVIEW_PX = 384

    private const val COLOR_PLATE_ON = 0xFF00E676.toInt()
    private const val COLOR_PLATE_OFF = 0xFF90A4AE.toInt()
    private const val COLOR_SLIDER = 0xFF00E5FF.toInt()
    private const val COLOR_TEXT = 0xFFFFD600.toInt()

    /** Debug card lines, in the order a human reads them: identity, turn, colours, strikers. */
    fun lines(state: GameState): List<String> {
        val lines = ArrayList<String>(14)

        // M4.5: eligibility first, because that is what the product asks. The turn is printed below
        // as a diagnostic and never as a requirement.
        lines.add(
            "analysis: " + (if (state.canPlan) "READY for planning" else "BLOCKED by ${state.readiness.blockers.joinToString(", ") { it.label() }}")
        )
        state.readiness.warnings.forEach { lines.add("warning: $it") }

        val screen = state.screen
        lines.add("active player (diagnostic, never blocks): ${state.activeTurn.label()} (${"%.2f".format(Locale.ROOT, state.activeTurnConfidence)})")
        lines.add("user slot: ${state.userSlot.label()} | opponent slot: ${state.userSlot.other.label()}")

        if (screen != null) {
            screen.topLeft.let {
                lines.add("${it.slot.label()} plate: gold ${"%.1f".format(Locale.ROOT, it.goldShare * 100)}% ${if (it.highlighted) "HIGHLIGHTED" else "plain"} (${"%.2f".format(Locale.ROOT, it.highlightConfidence)})")
            }
            screen.topRight.let {
                lines.add("${it.slot.label()} plate: gold ${"%.1f".format(Locale.ROOT, it.goldShare * 100)}% ${if (it.highlighted) "HIGHLIGHTED" else "plain"} (${"%.2f".format(Locale.ROOT, it.highlightConfidence)})")
            }
            lines.add("turn banner: ${screen.turnText.label()} | ${screen.slider.describe()}")
            lines.add("puck icons: ${screen.player(state.userSlot).puck.describe()} | opponent ${screen.player(state.userSlot.other).puck.describe()}")
        } else {
            lines.add("screen: not analysed")
        }

        lines.add("user coin colour: ${state.userCoinColour.label()} | opponent: ${state.opponentCoinColour.label()} | source=${state.playerColorMapping.source.label()} (${"%.2f".format(Locale.ROOT, state.playerColorMapping.confidence)})")
        state.playerColorMapping.evidence.take(2).forEach { lines.add("colour evidence: $it") }
        lines.add("remaining coins: user=${state.userRemainingCoins ?: "unknown"} opponent=${state.opponentRemainingCoins ?: "unknown"}")
        lines.add("queen: ${state.queenState.label()} | mode: ${state.gameMode.label()}")
        lines.add("my striker: ${striker(state.myStriker)} screen=${state.myStrikerScreen?.let { "(%.0f,%.0f)".format(Locale.ROOT, it.x, it.y) } ?: "-"}")
        lines.add("opponent striker: ${striker(state.opponentStriker)}")
        lines.add("ambiguous objects: ${state.ambiguousObjects.size}")
        lines.add("overall confidence: ${"%.2f".format(Locale.ROOT, state.overallConfidence)}")
        return lines
    }

    private fun striker(obj: com.robin.carromai.vision.objects.DetectedObject?): String = obj?.let {
        String.format(Locale.ROOT, "(%.3f,%.3f) r=%.3f owner=%s", it.center.x, it.center.y, it.radius, it.owner.label())
    } ?: "none"

    /** One line for the log, keyed so a steady state logs once (see the processor). */
    fun logLine(state: GameState): String = String.format(
        Locale.ROOT,
        "game: plan=%s/%s turn=%s(%.2f) user=%s(%s) pucks=[%s|%s] colours=[%s|%s] strikers=[%s|%s] queen=%s overall=%.2f",
        if (state.canPlan) "ready" else "blocked",
        state.readiness.blockers.joinToString("+") { it.label() },
        state.activeTurn.label(),
        state.activeTurnConfidence,
        state.userSlot.label(),
        state.screen?.userSlotSource?.label() ?: "none",
        state.userPlayer?.puck?.accent?.label() ?: "-",
        state.opponentPlayer?.puck?.accent?.label() ?: "-",
        state.userCoinColour.label(),
        state.opponentCoinColour.label(),
        state.myStriker?.let { "mine" } ?: "-",
        state.opponentStriker?.let { "opponent" } ?: "-",
        state.queenState.label(),
        state.overallConfidence,
    )

    /**
     * Draws the measured HUD regions onto a downscaled copy of the full frame: plate rectangles in
     * green when highlighted / grey when not, the slider band in cyan, the banner band in amber.
     */
    fun annotate(frame: Bitmap, state: GameState): Bitmap? {
        val screen = state.screen ?: return null
        val width = PREVIEW_PX
        val height = (frame.height * (width.toDouble() / frame.width)).toInt().coerceAtLeast(1)
        val target = try {
            Bitmap.createScaledBitmap(frame, width, height, true)
        } catch (e: RuntimeException) {
            return null
        }
        if (target === frame) return null

        val canvas = Canvas(target)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f

        fun draw(rect: ScreenRect, color: Int) {
            paint.color = color
            canvas.drawRect(
                (rect.left * target.width).toFloat(),
                (rect.top * target.height).toFloat(),
                (rect.right * target.width).toFloat(),
                (rect.bottom * target.height).toFloat(),
                paint,
            )
        }

        draw(screen.layout.leftPlayerPlate, if (screen.topLeft.highlighted) COLOR_PLATE_ON else COLOR_PLATE_OFF)
        draw(screen.layout.rightPlayerPlate, if (screen.topRight.highlighted) COLOR_PLATE_ON else COLOR_PLATE_OFF)
        draw(screen.layout.sliderTrack, COLOR_SLIDER)
        draw(screen.layout.turnTextBand, COLOR_TEXT)

        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        paint.textSize = 13f
        paint.setShadowLayer(3f, 1f, 1f, Color.BLACK)
        canvas.drawText(
            "turn ${state.activeTurn.label()} | user ${state.userSlot.label()} | L %.0f%% R %.0f%%".format(
                Locale.ROOT,
                screen.topLeft.goldShare * 100,
                screen.topRight.goldShare * 100,
            ),
            6f,
            target.height - 8f,
            paint,
        )
        paint.clearShadowLayer()
        return target
    }
}
