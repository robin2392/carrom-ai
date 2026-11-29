package com.robin.carromai.vision.objects

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.robin.carromai.vision.board.BoardDetection
import com.robin.carromai.vision.board.BoardDetector
import com.robin.carromai.vision.board.BoardParams
import com.robin.carromai.vision.board.BoardPoint
import com.robin.carromai.vision.board.BoardQuad
import com.robin.carromai.vision.board.BoardStability
import com.robin.carromai.vision.board.BoardState
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Size
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

/**
 * TEMPORARY M4.2 validation harness. Not part of the product: it exists so the live ADB screenshots
 * can be pushed through the *production* [BoardDetector] and [ObjectDetector] and the result written
 * back as annotated PNGs next to the log lines.
 *
 * Reads every `*.png` in `filesDir/m4live` (written by `adb shell run-as ... cat`), writes
 * `filesDir/m4live/out/<name>-board.png` (rectified board, what the debug card shows) and
 * `<name>-screen.png` (the screenshot with the detected board, pockets and pieces drawn on it).
 *
 * Two passes are logged:
 * - `PROBE` — every frame classified on its own, with no carried coin reference.
 * - `CHAIN` — the frames in order, carrying the coin reference forward exactly as
 *   `OpenCvFrameProcessor` does on a live stream.
 */
@RunWith(AndroidJUnit4::class)
class LiveFrameProbe {

    @Test
    fun probeLiveFrames() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dir = File(context.filesDir, "m4live")
        val out = File(dir, "out")
        out.mkdirs()
        val frames = dir.listFiles { f -> f.isFile && f.name.lowercase(Locale.ROOT).endsWith(".png") }
            ?.sortedBy { it.name }
            ?: emptyList()
        assertTrue("no screenshots in ${dir.absolutePath}", frames.isNotEmpty())

        val boardParams = BoardParams()
        val objectParams = ObjectParams()
        for (file in frames) {
            val result = try {
                analyse(file, out, boardParams, objectParams, null, "PROBE", suffix = "-isolated")
            } catch (e: Exception) {
                ProbeResult("ERROR ${e.javaClass.simpleName}: ${e.message}", null)
            }
            Log.i(TAG, "PROBE ${file.name} $result")
        }

        var carried: PieceClassifier.CoinReference? = null
        val tracker = ObjectStability(objectParams)
        for (file in frames) {
            val result = try {
                analyse(file, out, boardParams, objectParams, carried, "CHAIN", tracker = tracker)
            } catch (e: Exception) {
                ProbeResult("ERROR ${e.javaClass.simpleName}: ${e.message}", null)
            }
            carried = result.reference ?: carried
            Log.i(TAG, "CHAIN ${file.name} ${result.line}")
        }
    }

    private class ProbeResult(val line: String, val reference: PieceClassifier.CoinReference?) {
        override fun toString(): String = line
    }

    private fun analyse(
        file: File,
        out: File,
        boardParams: BoardParams,
        objectParams: ObjectParams,
        reference: PieceClassifier.CoinReference?,
        tag: String,
        writeOverlays: Boolean = true,
        suffix: String = "",
        tracker: ObjectStability? = null,
    ): ProbeResult {
        var bgr: Mat? = null
        var gray: Mat? = null
        var scaled: Mat? = null
        var rgba: Mat? = null
        try {
            bgr = Imgcodecs.imread(file.absolutePath, Imgcodecs.IMREAD_COLOR)
            if (bgr.empty()) return ProbeResult("unreadable", null)
            val width = bgr.cols()
            val height = bgr.rows()

            // Board detection at the production detection size, exactly like the frame processor.
            gray = Mat()
            Imgproc.cvtColor(bgr, gray, Imgproc.COLOR_BGR2GRAY)
            val maxEdge = boardParams.detectionMaxEdgePx
            val scale = minOf(1.0, maxEdge.toDouble() / maxOf(width, height))
            val detWidth = (width * scale).toInt().coerceAtLeast(1)
            val detHeight = (height * scale).toInt().coerceAtLeast(1)
            val input = if (detWidth == width && detHeight == height) {
                gray
            } else {
                scaled = Mat()
                Imgproc.resize(gray, scaled, Size(detWidth.toDouble(), detHeight.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
                scaled
            }

            val startBoard = System.nanoTime()
            val attempt = BoardDetector(boardParams).detect(input)
            val boardNanos = System.nanoTime() - startBoard
            val detection = attempt.detection
            if (detection == null) {
                if (writeOverlays) writeScreen(bgr, null, null, out, file.name, null, null, suffix)
                return ProbeResult("board=none (${attempt.rejection}) cand=${attempt.candidateCount} t=${boardNanos / 1_000_000}ms", null)
            }

            // Production semantics: the board must be seen repeatedly before objects are trusted.
            val stability = BoardStability(boardParams)
            var report = stability.update(detection, detWidth, detHeight)
            repeat(boardParams.stableFrames + 1) { report = stability.update(detection, detWidth, detHeight) }

            rgba = Mat()
            Imgproc.cvtColor(bgr, rgba, Imgproc.COLOR_BGR2RGBA)

            var boardBitmap: Bitmap? = null
            val startObjects = System.nanoTime()
            val frame = ObjectDetector(objectParams).detect(rgba, detection, reference) { warped ->
                val bitmap = Bitmap.createBitmap(warped.cols(), warped.rows(), Bitmap.Config.ARGB_8888)
                Utils.matToBitmap(warped, bitmap)
                boardBitmap = bitmap
            }
            val objectNanos = System.nanoTime() - startObjects

            // Warm cost: the same frame through the same detector again, so the first-call JIT and
            // OpenCV init of the process are not mistaken for the per-frame cost.
            val detector = ObjectDetector(objectParams)
            repeat(2) { detector.detect(rgba, detection, reference, null) }
            var warmNanos = 0L
            val warmRuns = 5
            repeat(warmRuns) {
                val started = System.nanoTime()
                detector.detect(rgba, detection, reference, null)
                warmNanos += System.nanoTime() - started
            }
            val warmMs = warmNanos / 1_000_000.0 / warmRuns

            val objects = frame.objects
            // Production runs every frame through the tracker: type hysteresis and confirm-by-hits.
            val tracked = tracker?.update(frame.objects, frame.reference) ?: frame.objects
            val objectReport = ObjectReport(
                status = when {
                    !frame.success -> ObjectStatus.FAILED
                    frame.incomplete -> ObjectStatus.INCOMPLETE
                    objects.isEmpty() -> ObjectStatus.EMPTY
                    else -> ObjectStatus.READY
                },
                objects = tracked,
                queen = tracked.firstOrNull { it.type == ObjectType.QUEEN },
                striker = tracked.firstOrNull { it.type == ObjectType.STRIKER },
                unknown = tracked.filter { it.type == ObjectType.UNKNOWN },
                reference = frame.reference,
                candidateCount = frame.candidates,
                maskRatio = frame.maskRatio,
                detectNanos = objectNanos,
                reason = frame.failure,
                myStriker = tracked.firstOrNull { it.owner == ObjectOwner.MINE },
                opponentStriker = tracked.firstOrNull { it.owner == ObjectOwner.OPPONENT },
                markings = frame.markings,
            )

            if (writeOverlays) {
                boardBitmap?.let { rectified ->
                    ObjectDebug.annotate(rectified, objectReport)?.let { annotated ->
                        save(annotated, File(out, "${file.nameWithoutExtension}$suffix-board.png"))
                        annotated.recycle()
                    }
                    rectified.recycle()
                }
                writeScreen(bgr, detection, objectReport, out, file.name, width, height, suffix)
            }

            val corners = detection.playable
            val pocketText = detection.pockets.items.joinToString("/") {
                it?.let { p -> String.format(Locale.ROOT, "(%.3f,%.3f r=%.3f)", p.center.x, p.center.y, p.radius) } ?: "-"
            }

            // The classifier's two seeds: the brightest and the darkest disc it was given. Their
            // colour distance is what decides whether a frame can name two coin sides at all.
            val samples = tracked.map { it.sample() }.sortedBy { it.luminance }
            val seedDistance = if (samples.size >= 2) {
                samples.last().colourDistanceTo(samples.first())
            } else {
                Double.NaN
            }

            val detail = tracked.joinToString(" ") { o ->
                String.format(
                    Locale.ROOT,
                    "%s#%d@(%.2f,%.2f)r%.3f d%.2f c%.2f %s %s bgr(%.0f,%.0f,%.0f) v%d",
                    o.type.label(),
                    o.id,
                    o.center.x,
                    o.center.y,
                    o.radius,
                    o.detectionConfidence,
                    o.classificationConfidence,
                    o.owner.label(),
                    o.track.name.lowercase(Locale.ROOT),
                    o.colourB,
                    o.colourG,
                    o.colourR,
                    o.typeVotes,
                )
            }

            val line = String.format(
                Locale.ROOT,
                "[%s] board state=%s conf=%.2f src=%s playable=(%.3f,%.3f)(%.3f,%.3f)(%.3f,%.3f)(%.3f,%.3f) pockets=%d %s | %s | seeds=%.1f | board=%.1fms objects=%.1fms warmObjects=%.1fms total=%.1fms | %s",
                tag,
                report.state,
                detection.confidence,
                detection.playableSource,
                corners.topLeft.x, corners.topLeft.y,
                corners.topRight.x, corners.topRight.y,
                corners.bottomRight.x, corners.bottomRight.y,
                corners.bottomLeft.x, corners.bottomLeft.y,
                detection.pockets.found,
                pocketText,
                objectReport.describe(),
                seedDistance,
                boardNanos / 1_000_000.0,
                objectNanos / 1_000_000.0,
                warmMs,
                (boardNanos + objectNanos) / 1_000_000.0,
                detail,
            )
            return ProbeResult(line, frame.reference ?: reference)
        } finally {
            rgba?.release()
            scaled?.release()
            gray?.release()
            bgr?.release()
        }
    }

    /** The screenshot with the playable surface, the pockets and every piece drawn on it. */
    private fun writeScreen(
        bgr: Mat,
        detection: BoardDetection?,
        objectReport: ObjectReport?,
        out: File,
        name: String,
        width: Int?,
        height: Int?,
        suffix: String = "",
    ) {
        val w = width ?: bgr.cols()
        val h = height ?: bgr.rows()
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val rgb = Mat()
        try {
            Imgproc.cvtColor(bgr, rgb, Imgproc.COLOR_BGR2RGB)
            Utils.matToBitmap(rgb, bitmap)
        } finally {
            rgb.release()
        }
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        if (detection == null) {
            paint.color = Color.RED
            paint.textSize = 48f
            canvas.drawText("NO BOARD", 40f, 120f, paint)
        } else {
            val sx = w.toDouble() / detection.detectionWidth
            val sy = h.toDouble() / detection.detectionHeight
            val quad = detection.playable
            val points = doubleArrayOf(
                quad.topLeft.x * sx, quad.topLeft.y * sy,
                quad.topRight.x * sx, quad.topRight.y * sy,
                quad.bottomRight.x * sx, quad.bottomRight.y * sy,
                quad.bottomLeft.x * sx, quad.bottomLeft.y * sy,
            )
            paint.style = Paint.Style.STROKE
            paint.color = Color.GREEN
            paint.strokeWidth = 3f
            for (i in 0 until 4) {
                val j = (i + 1) % 4
                canvas.drawLine(
                    points[i * 2].toFloat(), points[i * 2 + 1].toFloat(),
                    points[j * 2].toFloat(), points[j * 2 + 1].toFloat(),
                    paint,
                )
            }
            paint.color = Color.YELLOW
            for (pocket in detection.pockets.items) {
                pocket ?: continue
                val c = boardToScreen(pocket.center, detection, w, h)
                canvas.drawCircle(c[0].toFloat(), c[1].toFloat(), (pocket.radius * w).toFloat(), paint)
            }

            objectReport?.objects?.forEach { object0 ->
                val c = boardToScreen(object0.center, detection, w, h)
                paint.color = when (object0.type) {
                    ObjectType.WHITE_COIN -> Color.WHITE
                    ObjectType.BLACK_COIN -> Color.CYAN
                    ObjectType.QUEEN -> Color.RED
                    ObjectType.STRIKER -> Color.YELLOW
                    ObjectType.UNKNOWN -> Color.MAGENTA
                }
                canvas.drawCircle(c[0].toFloat(), c[1].toFloat(), (object0.radius * w).toFloat(), paint)
                val label = when (object0.type) {
                    ObjectType.QUEEN -> "Q"
                    ObjectType.STRIKER -> when (object0.owner) {
                        ObjectOwner.MINE -> "M"
                        ObjectOwner.OPPONENT -> "O"
                        else -> "S?"
                    }
                    ObjectType.UNKNOWN -> "?"
                    ObjectType.WHITE_COIN -> "w"
                    ObjectType.BLACK_COIN -> "b"
                }
                paint.style = Paint.Style.FILL
                paint.textSize = 34f
                canvas.drawText(label, c[0].toFloat(), c[1].toFloat() - 5f, paint)
                paint.style = Paint.Style.STROKE
            }

            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            paint.textSize = 40f
            canvas.drawText(
                objectReport?.describe()?.take(70) ?: "objects skipped",
                40f,
                h - 40f,
                paint,
            )
        }

        save(bitmap, File(out, "${File(name).nameWithoutExtension}$suffix-screen.png"))
        bitmap.recycle()
    }

    /** Board-normalized point to screenshot pixels, through the detected quad. */
    private fun boardToScreen(point: BoardPoint, detection: BoardDetection, w: Int, h: Int): DoubleArray {
        val sx = w.toDouble() / detection.detectionWidth
        val sy = h.toDouble() / detection.detectionHeight
        val quad = detection.playable
        var src: MatOfPoint2f? = null
        var dst: MatOfPoint2f? = null
        var transform: Mat? = null
        var probe: MatOfPoint2f? = null
        try {
            src = MatOfPoint2f(
                Point(0.0, 0.0),
                Point(1.0, 0.0),
                Point(1.0, 1.0),
                Point(0.0, 1.0),
            )
            dst = MatOfPoint2f(
                Point(quad.topLeft.x * sx, quad.topLeft.y * sy),
                Point(quad.topRight.x * sx, quad.topRight.y * sy),
                Point(quad.bottomRight.x * sx, quad.bottomRight.y * sy),
                Point(quad.bottomLeft.x * sx, quad.bottomLeft.y * sy),
            )
            transform = Imgproc.getPerspectiveTransform(src, dst)
            probe = MatOfPoint2f(Point(point.x, point.y))
            val mapped = MatOfPoint2f()
            Core.perspectiveTransform(probe, mapped, transform)
            val out = mapped.toArray()[0]
            mapped.release()
            return doubleArrayOf(out.x, out.y)
        } catch (e: RuntimeException) {
            return doubleArrayOf(point.x * w, point.y * h)
        } finally {
            probe?.release()
            transform?.release()
            dst?.release()
            src?.release()
        }
    }

    private fun save(bitmap: Bitmap, file: File) {
        FileOutputStream(file).use { stream ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
        }
    }

    private companion object {
        const val TAG = "LiveFrameProbe"

        @JvmStatic
        @BeforeClass
        fun loadOpenCv() {
            assertTrue("OpenCV must load for the probe", OpenCVLoader.initLocal())
        }
    }
}
