package com.robin.carromai.vision.objects

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.robin.carromai.vision.board.BoardDetection
import java.util.Locale

/**
 * Draws the object result onto the rectified board, the same picture the debug card already shows for
 * the board.
 *
 * Each type gets its own colour and its own circle, so a white coin, a black coin, the queen, the
 * striker and an uncertain piece are told apart at a glance, with the radius actually used for the
 * board coordinates and the two confidences in the label.
 *
 * Cost: one bitmap per published snapshot (the same cadence the board card already uses), built from a
 * bitmap that is produced anyway. Nothing is rendered while the app screen is hidden.
 */
internal object ObjectDebug {

    /** Long edge of the annotated rectified preview. */
    private const val PREVIEW_PX = 384

    private const val COLOR_WHITE_COIN = 0xFFFFFFFF.toInt()
    private const val COLOR_BLACK_COIN = 0xFF40C4FF.toInt()
    private const val COLOR_QUEEN = 0xFFFF1744.toInt()
    private const val COLOR_STRIKER = 0xFFFFD600.toInt()
    private const val COLOR_UNKNOWN = 0xFFE040FB.toInt()
    private const val COLOR_REJECTED = 0xFFFF6D00.toInt()
    private const val COLOR_LABEL = 0xFF101010.toInt()

    /** Short forms for the candidate reasons, so a label fits beside its disc. */
    private fun shortReason(reason: String): String = when {
        reason.contains("printing") -> "print"
        reason.contains("larger") -> "big"
        reason.contains("pocket") -> "pocket"
        reason.contains("playable board") -> "off-board"
        reason.contains("below") || reason.contains("small") -> "small"
        reason.contains("fill") || reason.contains("disc") -> "shape"
        reason.isEmpty() -> ""
        else -> reason.take(10)
    }

    /** Draws every object on a scaled copy of [rectified]; returns null when there is nothing to draw. */
    fun annotate(rectified: Bitmap, report: ObjectReport): Bitmap? {
        val width = PREVIEW_PX
        val height = (rectified.height * (width.toDouble() / rectified.width)).toInt().coerceAtLeast(1)
        val target = try {
            Bitmap.createScaledBitmap(rectified, width, height, true)
        } catch (e: RuntimeException) {
            return null
        }
        if (target === rectified) {
            return null
        }

        val canvas = Canvas(target)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        for (object0 in report.objects) {
            val color = when (object0.type) {
                ObjectType.WHITE_COIN -> COLOR_WHITE_COIN
                ObjectType.BLACK_COIN -> COLOR_BLACK_COIN
                ObjectType.QUEEN -> COLOR_QUEEN
                ObjectType.STRIKER -> COLOR_STRIKER
                ObjectType.UNKNOWN -> COLOR_UNKNOWN
            }
            val cx = (object0.center.x * target.width).toFloat()
            val cy = (object0.center.y * target.height).toFloat()
            // Normalized radius is a fraction of the board side, i.e. of the preview's width.
            val radius = (object0.radius * target.width).toFloat()

            paint.style = Paint.Style.STROKE
            paint.color = color
            paint.strokeWidth = if (object0.track == TrackState.CONFIRMED) 2.5f else 1.5f
            canvas.drawCircle(cx, cy, radius, paint)

            paint.style = Paint.Style.FILL
            canvas.drawCircle(cx, cy, 2.5f, paint)

            // Every accepted disc carries its **candidate id**, so a panel line ("disc #7") can be
            // found on the picture. The queen, the striker and an uncertain coin also carry their
            // role; a striker carries its owner (M for the player's baseline, O for the opponent's).
            val role = when (object0.type) {
                ObjectType.QUEEN -> "Q"
                ObjectType.STRIKER -> when (object0.owner) {
                    ObjectOwner.MINE -> "M"
                    ObjectOwner.OPPONENT -> "O"
                    else -> "S?"
                }
                ObjectType.UNKNOWN -> "?"
                else -> ""
            }
            val label = "#${object0.id}$role"
            paint.textSize = 14f
            paint.setShadowLayer(3f, 1f, 1f, Color.BLACK)
            canvas.drawText(label, cx + radius + 2f, cy - radius, paint)
            paint.clearShadowLayer()
        }

        // Rejected candidates, with the stage that refused them. Drawing them is what makes
        // "34 raw, 4 accepted" checkable against the frame instead of a number to be trusted.
        for (candidate in report.discCandidates.filterNot { it.accepted }) {
            val cx = (candidate.center.x * target.width).toFloat()
            val cy = (candidate.center.y * target.height).toFloat()
            val radius = (candidate.radius * target.width).toFloat().coerceAtLeast(2f)
            paint.style = Paint.Style.STROKE
            paint.color = COLOR_REJECTED
            paint.strokeWidth = 1.5f
            canvas.drawCircle(cx, cy, radius, paint)
            val reason = shortReason(candidate.reason)
            paint.style = Paint.Style.FILL
            paint.textSize = 12f
            paint.setShadowLayer(3f, 1f, 1f, Color.BLACK)
            canvas.drawText(
                if (reason.isEmpty()) "#${candidate.id}" else "#${candidate.id} $reason",
                cx + radius + 1f,
                cy + 4f,
                paint,
            )
            paint.clearShadowLayer()
        }

        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        paint.textSize = 15f
        paint.setShadowLayer(3f, 1f, 1f, Color.BLACK)
        val caption = String.format(
            Locale.ROOT,
            "w%d b%d q%d s%d ?%d m%d  conf %.2f",
            report.whiteCount,
            report.blackCount,
            if (report.queenFound) 1 else 0,
            if (report.strikerFound) 1 else 0,
            report.unknownCount,
            report.markings,
            report.confidence,
        )
        canvas.drawText(caption, 8f, target.height - 8f, paint)
        paint.clearShadowLayer()

        return target
    }

    /** Detail lines for the debug card, one per object group. */
    fun lines(report: ObjectReport, board: BoardDetection?): List<String> {
        val lines = ArrayList<String>(6)
        if (board == null) {
            lines.add("no board: objects skipped")
            return lines
        }
        lines.add(report.describe())
        report.reference?.let {
            lines.add(
                String.format(
                    Locale.ROOT,
                    "coin sides: white L=%.0f black L=%.0f (from this frame)",
                    it.whiteLuminance,
                    it.blackLuminance,
                ),
            )
        }
        report.queen?.let {
            lines.add(
                String.format(
                    Locale.ROOT,
                    "queen at (%.3f,%.3f) r=%.3f det=%.2f cls=%.2f",
                    it.center.x,
                    it.center.y,
                    it.radius,
                    it.detectionConfidence,
                    it.classificationConfidence,
                ),
            )
        }
        report.striker?.let {
            lines.add(
                String.format(
                    Locale.ROOT,
                    "striker at (%.3f,%.3f) r=%.3f det=%.2f cls=%.2f owner=%s (%.2f)",
                    it.center.x,
                    it.center.y,
                    it.radius,
                    it.detectionConfidence,
                    it.classificationConfidence,
                    it.owner.label(),
                    it.ownerConfidence,
                ),
            )
        }
        if (report.markings > 0) {
            lines.add("board decorations excluded: ${report.markings} (painted discs, never coins)")
        }
        lines.add("game mode: ${report.mode.label()}")
        if (report.unknownCount > 0) {
            lines.add("uncertain pieces: ${report.unknownCount} (colour did not match either side)")
        }
        if (report.discCandidates.isNotEmpty()) {
            lines.add(report.candidateSummary)
            report.discCandidates.filterNot { it.accepted }.take(8).forEach { lines.add(it.describe()) }
        }
        report.objects.take(6).forEach { lines.add(it.toString()) }
        return lines
    }
}
