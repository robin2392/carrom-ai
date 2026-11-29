package com.robin.carromai.vision.screen

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.robin.carromai.vision.opencv.OpenCvFrameProcessor
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * M4.4 real-device probe: runs the **production** pipeline over whole captured Carrom Pool screens.
 *
 * Every image in `files/m4live` is decoded to a packed RGBA buffer and handed to
 * [OpenCvFrameProcessor.process] - the same call the capture path makes - so board detection, object
 * detection, the full-screen layer and the unified [GameState] all run on one frame through their
 * real code, in their real order. Nothing here is reimplemented for the test.
 *
 * Output: one `PROBE` line per frame (the game state, verbatim), one `TIME` line with the three
 * stages' costs, and an annotated copy of each frame (HUD regions drawn) written to
 * `files/m4live/out/screen-<name>.png` for the report.
 *
 * The probe never injects input and never talks to the game: it reads captures taken by `adb`.
 */
class FullScreenProbe {

    private val tag = "FullScreenProbe"

    /** Filename fragment -> what a human saw on that frame (ground truth for the report). */
    private val labels = listOf(
        "s2-01" to "my-turn",
        "s2-02" to "my-turn",
        "s2-03" to "my-turn",
        "s2-04" to "opponent-turn",
        "s2-05" to "opponent-turn",
        "s2-06" to "opponent-turn",
        "s2-07" to "my-turn",
        "s2-08" to "my-turn",
        "s2-09" to "opponent-turn",
    )

    @Test
    fun runOverCapturedScreens() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(context.filesDir, "m4live")
        val outDir = File(dir, "out").apply { mkdirs() }
        val images = (dir.listFiles { file -> file.isFile && file.name.endsWith(".png") }?.sortedBy { it.name }
            ?: emptyList()) + (File(dir, "ref").let { ref ->
            if (!ref.isDirectory) emptyList() else
                ref.listFiles { file -> file.isFile && (file.name.endsWith(".png") || file.name.endsWith(".webp")) }
                    ?.sortedBy { it.name } ?: emptyList()
        })
        Log.i(tag, "images: ${images.size} in ${dir.absolutePath}")
        if (images.isEmpty()) {
            Log.i(tag, "PROBE: no images found; nothing to verify")
            return
        }

        val processor = OpenCvFrameProcessor(onLog = { Log.i(tag, "log: $it") })

        for (image in images) {
            val bitmap = BitmapFactory.decodeFile(image.absolutePath)
            if (bitmap == null) {
                Log.i(tag, "PROBE ${image.name}: decode failed")
                continue
            }
            val width = bitmap.width
            val height = bitmap.height
            val rowStride = width * 4
            val buffer = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
            bitmap.copyPixelsToBuffer(buffer)
            buffer.rewind()

            val label = labels.firstOrNull { image.name.startsWith(it.first) }?.second ?: "unlabelled"
            // M4.5: the tap is the trigger. Asking for an analysis here exercises the production
            // path - request, next processed frame, published result - without any UI.
            AnalyzeRequest.request()
            val started = System.nanoTime()
            val result = processor.process(
                width = width,
                height = height,
                rowStride = rowStride,
                pixelStride = 4,
                buffer = buffer,
                frameIndex = 0L,
            )
            val totalMs = (System.nanoTime() - started) / 1_000_000.0

            val game = result.game
            val screen = result.screen
            Log.i(
                tag,
                String.format(
                    Locale.ROOT,
                    "PROBE %s [%s] board=%s objects=%d/%d::%s",
                    image.name,
                    label,
                    result.board?.state?.name ?: "none",
                    result.objects?.whiteCount ?: 0,
                    result.objects?.blackCount ?: 0,
                    result.objects?.striker?.let { "striker(" + it.owner.label() + ")" } ?: "striker-none",
                ),
            )
            Log.i(tag, "PROBE ${image.name} game: ${game?.describe() ?: "none"}")
            Log.i(
                tag,
                String.format(
                    Locale.ROOT,
                    "TIME %s board=%.1fms objects=%.1fms screen=%.2fms total=%.1fms",
                    image.name,
                    result.boardNanos / 1_000_000.0,
                    result.objectsNanos / 1_000_000.0,
                    (screen?.analyzeNanos ?: 0L) / 1_000_000.0,
                    totalMs,
                ),
            )

            val published = AnalyzeRequest.result.value
            Log.i(
                tag,
                "ANALYSE ${image.name}: " + (published?.describe() ?: "NOT PUBLISHED"),
            )
            Log.i(
                tag,
                "ANALYSE ${image.name} blockers=" + (published?.readiness?.blockers?.joinToString(",") { it.label() } ?: "-") +
                    " warnings=" + (published?.readiness?.warnings?.size ?: -1),
            )

            if (screen != null && game != null) {
                val annotated = ScreenDebug.annotate(bitmap, game)
                if (annotated != null) {
                    val out = File(outDir, "screen-" + image.name)
                    FileOutputStream(out).use { stream ->
                        annotated.compress(Bitmap.CompressFormat.PNG, 90, stream)
                    }
                    annotated.recycle()
                }
                Log.i(
                    tag,
                    "PUCKS ${image.name} user=${game.userPlayer?.puck?.describe()} opponent=${game.opponentPlayer?.puck?.describe()}",
                )
                Log.i(
                    tag,
                    "HUD ${image.name} " + String.format(
                        Locale.ROOT,
                        "turn=%s(%.2f) user=%s L=%.1f%% R=%.1f%% slider=%.1f%% banner=%s layout=%s",
                        game.activeTurn,
                        game.activeTurnConfidence,
                        game.userSlot,
                        (game.topLeftPlayer?.goldShare ?: 0.0) * 100,
                        (game.topRightPlayer?.goldShare ?: 0.0) * 100,
                        (screen.slider.brightShare) * 100,
                        screen.turnText,
                        if (screen.layout.aspectSupported) "ok" else "unexpected",
                    ),
                )
            }
            bitmap.recycle()
        }
        Log.i(tag, "PROBE: done")
    }
}
