package com.robin.carromai.vision.board

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.opencv.android.Utils
import org.opencv.core.Mat
import java.util.Locale

/**
 * The diagnostics view of board detection: what was found, drawn on the frame it was found in.
 *
 * This reuses the app's existing debug mechanism (a process-wide flow the activity screen collects,
 * exactly like `CapturePreview.frame`) rather than adding a new screen: the activity shows one card
 * with the annotated detection image and a short summary. It draws nothing into the floating
 * assistant bubble, and it never runs while the app screen is hidden
 * ([com.robin.carromai.capture.CapturePreview.uiVisible] gates it).
 *
 * ### Cost
 * Two small bitmaps per published snapshot - the annotated detection image (about 640 px long edge)
 * and the rectified board (512x512) - rebuilt at most every `params.debugEveryMillis`. At 1 FPS
 * analysis that is roughly one snapshot per two frames while the screen is visible, and none at all
 * while it is not.
 *
 * ### Ownership
 * The bitmaps are created here and handed to the flow; nothing recycles them, because Compose may
 * still be drawing the previous one. The snapshot is replaced, not mutated.
 */
internal object BoardDebug {

    /** One rendered diagnostics frame. */
    data class Snapshot(
        /** The detection image with the board, corners and pockets drawn on it. */
        val overlay: Bitmap,
        /** The rectified (top-down) playable surface, or null when no board was warped. */
        val rectified: Bitmap?,
        /** One-line state for the card's title. */
        val title: String,
        /** Detail lines: corners, pockets, transform, timing. */
        val lines: List<String>,
        /** The rectified board with coins, queen and striker drawn on it, when objects ran (M4). */
        val objects: Bitmap? = null,
        /** Object detail lines: counts, queen, striker, per-object confidences. */
        val objectLines: List<String> = emptyList(),
        /** The full frame with the measured HUD regions drawn on it (M4.4). */
        val screen: Bitmap? = null,
        /** HUD detail lines: active player, slots, plates, colours, strikers. */
        val screenLines: List<String> = emptyList(),
    )

    private val _snapshot = MutableStateFlow<Snapshot?>(null)

    /** The latest snapshot, or null when nothing has been published yet. */
    val snapshot: StateFlow<Snapshot?> = _snapshot.asStateFlow()

    /** Set from the activity's visibility; when false nothing is rendered at all. */
    @Volatile
    var enabled: Boolean = false

    @Volatile
    private var lastPublishNanos: Long = 0L

    /** True when [publish] would do work now: enabled, UI visible, and the interval has passed. */
    fun shouldPublish(everyMillis: Long): Boolean {
        if (!enabled) return false
        val now = System.nanoTime()
        val last = lastPublishNanos
        if (last != 0L && now - last < everyMillis * 1_000_000L) return false
        lastPublishNanos = now
        return true
    }

    /** Converts a gray `Mat` to a bitmap for the rectified preview. Called on the vision thread. */
    fun toBitmap(mat: Mat): Bitmap? {
        if (mat.cols() <= 0 || mat.rows() <= 0) return null
        return try {
            val bitmap = Bitmap.createBitmap(mat.cols(), mat.rows(), Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(mat, bitmap)
            bitmap
        } catch (e: RuntimeException) {
            null
        } catch (e: Throwable) {
            // Utils touches native code; a broken conversion must not end the frame stream.
            null
        }
    }

    /**
     * Renders and publishes one snapshot. Called on the vision thread with Mats that are valid only
     * during the call; the returned snapshot holds bitmaps, never a `Mat`.
     */
    fun publish(
        detectionImage: Mat,
        rectified: Bitmap?,
        attempt: BoardAttempt,
        report: BoardReport,
    ) {
        val overlay = renderOverlay(detectionImage, report.detection) ?: return

        val stateLine = String.format(
            Locale.ROOT,
            "%s  conf=%.2f  %s",
            report.state,
            report.confidence,
            if (report.stable) "STABLE" else "not stable",
        )

        val lines = ArrayList<String>()
        lines.add(stateLine)
        report.reason?.let { lines.add("reason: $it") }

        val detection = report.detection
        if (detection != null) {
            val outer = detection.outer
            lines.add(
                String.format(
                    Locale.ROOT,
                    "outer TL%s TR%s BR%s BL%s",
                    outer.topLeft, outer.topRight, outer.bottomRight, outer.bottomLeft,
                ),
            )
            lines.add(
                String.format(
                    Locale.ROOT,
                    "playable (%s) side=%.0fpx  area ratio=%.2f",
                    if (detection.playableSource == PlayableSource.INNER_BOUNDARY) "inner line" else "outer board",
                    detection.playableSidePx,
                    detection.playable.area / outer.area.coerceAtLeast(1.0),
                ),
            )
            lines.add(detection.pockets.describe())
            lines.add(
                String.format(
                    Locale.ROOT,
                    "transform round-trip=%.2fpx  candidates=%d  t=%.1fms",
                    detection.roundTripError(),
                    detection.candidateCount,
                    detection.detectNanos / 1_000_000.0,
                ),
            )
        } else {
            lines.add(attempt.toString())
        }

        _snapshot.value = Snapshot(
            overlay = overlay,
            rectified = rectified,
            title = if (report.stable) "Board locked" else "Board detection",
            lines = lines,
        )
    }

    /**
     * Attaches this frame's object overlay to the snapshot already published for it.
     *
     * Object detection runs after the board stage, so the two are published separately rather than
     * rebuilding the board overlay once more; the snapshot is replaced, never mutated.
     */
    fun publishObjects(annotated: Bitmap?, lines: List<String>) {
        val current = _snapshot.value ?: return
        _snapshot.value = current.copy(objects = annotated, objectLines = lines)
    }

    /**
     * Attaches this frame's HUD overlay to the snapshot already published for it (M4.4).
     *
     * Published separately from the board and object stages for the same reason they are: the screen
     * stage runs last, and rebuilding the earlier overlays would cost more than it shows.
     */
    fun publishScreen(annotated: Bitmap?, lines: List<String>) {
        val current = _snapshot.value ?: return
        _snapshot.value = current.copy(screen = annotated, screenLines = lines)
    }

    /** Clears the card, e.g. when capture stops. */
    fun clear() {
        lastPublishNanos = 0L
        _snapshot.value = null
    }

    /**
     * Draws the outer board (green), the playable surface (cyan), the ordered corners (yellow with
     * labels) and the pocket centres (magenta) onto a copy of the detection image.
     */
    private fun renderOverlay(detectionImage: Mat, detection: BoardDetection?): Bitmap? {
        val source = toBitmap(detectionImage) ?: return null

        // Keep the card light: the annotated image is scaled to a comfortable preview size.
        val target = withLongEdge(source, RENDER_LONG_EDGE_PX)
        val scale = target.width.toDouble() / source.width
        val canvas = Canvas(target)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        canvas.drawBitmap(source, null, Rect(0, 0, target.width, target.height), paint)
        if (source !== target) source.recycle()

        if (detection != null) {
            fun drawQuad(quad: BoardQuad, color: Int, widthPx: Float) {
                paint.style = Paint.Style.STROKE
                paint.color = color
                paint.strokeWidth = widthPx
                val points = quad.corners.map { BoardPoint(it.x * scale, it.y * scale) }
                for (index in points.indices) {
                    val from = points[index]
                    val to = points[(index + 1) % points.size]
                    canvas.drawLine(from.x.toFloat(), from.y.toFloat(), to.x.toFloat(), to.y.toFloat(), paint)
                }
            }

            drawQuad(detection.outer, COLOR_OUTER, 3f)
            drawQuad(detection.playable, COLOR_PLAYABLE, 2f)

            paint.style = Paint.Style.FILL
            paint.color = COLOR_CORNER
            paint.textSize = (22.0 * scale.coerceAtLeast(0.6)).toFloat()
            val labels = listOf("TL", "TR", "BR", "BL")
            detection.outer.corners.forEachIndexed { index, corner ->
                canvas.drawCircle((corner.x * scale).toFloat(), (corner.y * scale).toFloat(), 5f, paint)
                canvas.drawText(labels[index], (corner.x * scale + 7).toFloat(), (corner.y * scale - 7).toFloat(), paint)
            }

            // Pocket centres, mapped from board coordinates back to detection pixels.
            detection.pockets.items.forEach { pocket ->
                if (pocket == null) return@forEach
                val centre = detection.normalizedToScreen(pocket.center.x, pocket.center.y) ?: return@forEach
                val radiusPx = (pocket.radius * detection.playableSidePx).toFloat()
                paint.style = Paint.Style.STROKE
                paint.color = COLOR_POCKET
                paint.strokeWidth = 2f
                canvas.drawCircle((centre.x * scale).toFloat(), (centre.y * scale).toFloat(), radiusPx * scale.toFloat(), paint)
                paint.style = Paint.Style.FILL
                canvas.drawCircle((centre.x * scale).toFloat(), (centre.y * scale).toFloat(), 3f, paint)
            }
        }

        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        paint.textSize = 20f
        paint.setShadowLayer(2f, 1f, 1f, Color.BLACK)
        val caption = if (detection == null) "no board" else "conf %.2f".format(detection.confidence)
        canvas.drawText(caption, 10f, target.height - 12f, paint)
        paint.clearShadowLayer()

        return target
    }

    /** A copy of [source] whose long edge is [longEdgePx], never upscaled. */
    private fun withLongEdge(source: Bitmap, longEdgePx: Int): Bitmap {
        val longest = maxOf(source.width, source.height)
        if (longest <= longEdgePx) {
            return Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888).also {
                Canvas(it).drawBitmap(source, 0f, 0f, null)
            }
        }
        val scale = longEdgePx.toDouble() / longest
        val width = (source.width * scale).toInt().coerceAtLeast(1)
        val height = (source.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, width, height, true)
    }

    /** Long edge of the annotated image in the card. */
    private const val RENDER_LONG_EDGE_PX = 640

    private const val COLOR_OUTER = 0xFF00E676.toInt()
    private const val COLOR_PLAYABLE = 0xFF00E5FF.toInt()
    private const val COLOR_CORNER = 0xFFFFEB3B.toInt()
    private const val COLOR_POCKET = 0xFFFF4081.toInt()
}
