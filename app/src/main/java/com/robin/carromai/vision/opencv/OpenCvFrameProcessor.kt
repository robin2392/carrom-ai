package com.robin.carromai.vision.opencv

import android.graphics.Bitmap
import com.robin.carromai.vision.board.BoardDebug
import com.robin.carromai.vision.board.BoardDetector
import com.robin.carromai.vision.board.BoardParams
import com.robin.carromai.vision.board.BoardReport
import com.robin.carromai.vision.board.BoardStability
import com.robin.carromai.vision.board.BoardState
import com.robin.carromai.vision.objects.MatchState
import com.robin.carromai.vision.objects.ObjectDebug
import com.robin.carromai.vision.objects.ObjectDetector
import com.robin.carromai.vision.objects.ObjectParams
import com.robin.carromai.vision.objects.ObjectReport
import com.robin.carromai.vision.objects.ObjectStability
import com.robin.carromai.vision.objects.ObjectOwner
import com.robin.carromai.vision.objects.ObjectStatus
import com.robin.carromai.vision.objects.ObjectType
import com.robin.carromai.vision.preprocess.ArgbGrayConverter
import com.robin.carromai.vision.screen.AnalyzeRequest
import com.robin.carromai.vision.screen.FullScreenAnalyzer
import com.robin.carromai.vision.screen.GameState
import com.robin.carromai.vision.screen.MatchConfig
import com.robin.carromai.vision.screen.PlayerColorMapping
import com.robin.carromai.vision.screen.ScreenDebug
import com.robin.carromai.vision.screen.ScreenState
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import java.nio.ByteBuffer
import java.util.Locale

/**
 * The first OpenCV stage: one RGBA frame in, validated statistics out.
 *
 * ### Input and ownership
 * The input is the `RgbaLease.buffer` the raw drain is holding, packed at `width * 4` bytes per row.
 * It is **wrapped**, not copied: `Mat(rows, cols, CV_8UC4, buffer, step)` points at the lease's
 * memory, and every `Mat` created here is released in the `finally` before this function returns, so
 * the lease is never read after the drain's own release and the lease's memory is never freed by
 * OpenCV. Nothing survives the call: no full-resolution image is retained in the result.
 *
 * ### Pipeline (all on `carrom-vision`)
 * 1. validate size/stride/format ([RgbaFrameValidation]) before OpenCV sees anything;
 * 2. wrap the RGBA bytes and prove the wrap by reading four pixels back;
 * 3. `cvtColor` RGBA -> gray at full resolution;
 * 4. `resize` to the analysis size (`INTER_AREA`, never upscaled);
 * 5. `GaussianBlur`, `Canny`;
 * 6. statistics (mean/stddev, edge count and ratio) plus a parity probe against the app's own luma
 *    definition;
 * 7. board detection (M3) on a higher-resolution gray image derived from the same wrap: the full
 *    board geometry, the playable surface, the perspective rectification and the four pockets, all
 *    released again before the call returns.
 *
 * Every stage is timed; nothing is logged per frame except the periodic [OpenCvMetrics.summary].
 *
 * ### Failure policy
 * Validation failures, a missing native library, a wrap mismatch and any OpenCV exception all come
 * back as a failed [OpenCvFrameResult] with a reason. Nothing throws out of [process], because the
 * caller is the vision thread's drain and one bad frame must not end the frame stream. Errors that
 * are not `Exception` are contained the same way - an `UnsatisfiedLinkError` here means "OpenCV is
 * unavailable", not "the app should die".
 */
internal class OpenCvFrameProcessor(
    private val params: OpenCvParams = OpenCvParams(),
    private val runtime: OpenCvRuntime = AndroidOpenCv.runtime,
    private val metrics: OpenCvMetrics = OpenCvMetrics(),
    private val boardParams: BoardParams = BoardParams(),
    private val boardDetector: BoardDetector = BoardDetector(boardParams),
    private val boardStability: BoardStability = BoardStability(boardParams),
    private val objectParams: ObjectParams = ObjectParams(),
    private val objectDetector: ObjectDetector = ObjectDetector(objectParams),
    private val objectStability: ObjectStability = ObjectStability(objectParams),
    /** M4.4: the HUD layer, reading the same frame's pixels the board stages already hold. */
    private val screenAnalyzer: FullScreenAnalyzer = FullScreenAnalyzer(),
    private val onLog: (String) -> Unit = {},
) {

    /** True once this processor (and therefore the process) has used OpenCV successfully. */
    var isReady: Boolean = false
        private set

    /** Last board state logged, so transitions are reported once and steady state is quiet. */
    private var lastBoardState: BoardState? = null

    /** Last object summary logged, keyed on counts so a stationary board logs once. */
    private var lastObjectSummary: String? = null

    /** Last game summary logged, so the HUD logs on change rather than every frame. */
    private var lastGameSummary: String? = null

    /** The colour mapping this match established, if any; carried so it cannot flap between frames. */
    private var colorMapping: PlayerColorMapping? = null

    /** Frames handed to OpenCV so far; the periodic log is keyed on it. */
    val processed: Long
        get() = metrics.processedCount

    /**
     * Processes one packed RGBA frame.
     *
     * @param buffer the lease's bytes; **borrowed for the duration of the call only**.
     * @param frameIndex the capture counter, for logs.
     */
    fun process(
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        buffer: ByteBuffer,
        frameIndex: Long = -1L,
    ): OpenCvFrameResult {
        val startNanos = System.nanoTime()

        val problem = RgbaFrameValidation.problem(
            width = width,
            height = height,
            rowStride = rowStride,
            pixelStride = pixelStride,
            limit = buffer.limit().toLong(),
            capacity = buffer.capacity().toLong(),
        )
        if (problem != null) {
            metrics.onInvalid(problem)
            return failure(width, height, problem, startNanos)
        }

        if (!AndroidOpenCv.ensureLoaded()) {
            metrics.onUnavailable()
            return failure(width, height, "OpenCV unavailable: ${runtime.lastFailure}", startNanos)
        }

        val size = OpenCvGeometry.analysisSize(width, height, params.analysisMaxEdgePx)
            ?: return failure(width, height, "no analysis size for ${width}x$height", startNanos)

        // Every Mat has exactly one owner - this block - and is released in the finally below.
        var rgba: Mat? = null
        var gray: Mat? = null
        var small: Mat? = null
        var blurred: Mat? = null
        var edges: Mat? = null
        var meanMat: MatOfDouble? = null
        var stdDevMat: MatOfDouble? = null

        try {
            rgba = Mat(height, width, CvType.CV_8UC4, buffer, rowStride.toLong())

            val wrapProblem = verifyWrap(rgba, width, height, rowStride, buffer)
            if (wrapProblem != null) {
                metrics.onFailure(wrapProblem)
                onLog("OpenCV frame $frameIndex rejected: $wrapProblem")
                return failure(width, height, wrapProblem, startNanos)
            }

            val convertStart = System.nanoTime()
            gray = Mat()
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            val convertNanos = System.nanoTime() - convertStart

            val resizeStart = System.nanoTime()
            small = Mat()
            if (OpenCvGeometry.isUnscaled(width, height, params.analysisMaxEdgePx)) {
                gray.copyTo(small)
            } else {
                Imgproc.resize(
                    gray,
                    small,
                    Size(size.width.toDouble(), size.height.toDouble()),
                    0.0,
                    0.0,
                    Imgproc.INTER_AREA,
                )
            }
            val resizeNanos = System.nanoTime() - resizeStart

            val blurStart = System.nanoTime()
            blurred = Mat()
            if (params.blurKernelSize <= 1) {
                small.copyTo(blurred)
            } else {
                val side = params.blurKernelSize.toDouble()
                Imgproc.GaussianBlur(small, blurred, Size(side, side), params.blurSigma)
            }
            val blurNanos = System.nanoTime() - blurStart

            val cannyStart = System.nanoTime()
            edges = Mat()
            Imgproc.Canny(
                blurred,
                edges,
                params.cannyLowThreshold,
                params.cannyHighThreshold,
                params.cannyApertureSize,
                false,
            )
            val cannyNanos = System.nanoTime() - cannyStart

            meanMat = MatOfDouble()
            stdDevMat = MatOfDouble()
            Core.meanStdDev(small, meanMat, stdDevMat)
            val grayMean = meanMat.toArray().firstOrNull() ?: 0.0
            val grayStdDev = stdDevMat.toArray().firstOrNull() ?: 0.0

            val edgeCount = Core.countNonZero(edges)
            val pixels = small.rows().toLong() * small.cols()
            val edgeRatio = if (pixels <= 0L) 0.0 else edgeCount.toDouble() / pixels

            val parity = grayParity(gray, width, height, rowStride, buffer)

            // M3: the board, from the same frame, on its own resolution. Runs after the statistics
            // so a detection failure can never cost the stage timings that are already measured.
            val boardStart = System.nanoTime()
            val board = detectBoard(gray, width, height)
            val boardNanos = System.nanoTime() - boardStart

            // M4: the pieces, only on a board that is already locked, and from the same RGBA wrap the
            // gray image came from - no second capture, no copied frame, no second thread.
            val objectsStart = System.nanoTime()
            val objects = detectObjects(rgba, board)
            val objectsNanos = System.nanoTime() - objectsStart

            // M4.4: the rest of the screen - who is playing, whose turn, whose colours - from the
            // same RGBA bytes the stages above already validated. Cheap (a few HUD rectangles), and
            // it never touches the board geometry or the object list.
            val screen = analyzeScreen(
                buffer = buffer,
                width = width,
                height = height,
                rowStride = rowStride,
                board = board.report,
                debug = board.debug,
            )
            val game = GameState.from(
                screen = screen,
                board = board.report,
                objects = objects.report,
                previousMapping = colorMapping,
                frameTimestampNanos = startNanos,
                // The player's own coin-colour answer outranks the HUD reading, every frame. The
                // written description / pinned samples are the primary answer; the legacy group
                // selector is kept as a secondary one.
                manualColors = MatchConfig.colors.value,
                manualProfile = MatchConfig.profile.value,
            )
            colorMapping = game.playerColorMapping
            logGameTransition(game)

            // M4.5: if the user tapped Analyze, this frame is the answer. One frame, both halves -
            // board geometry, pieces, HUD and the striker scan all came from this buffer.
            // A tap is answered by the first frame of its window that is actually readable, so a
            // board caught mid-fit does not turn the whole tap into "Blocked".
            AnalyzeRequest.offer(game)

            val totalNanos = System.nanoTime() - startNanos
            isReady = true
            metrics.onProcessed(convertNanos, resizeNanos, blurNanos, cannyNanos, totalNanos, startNanos)
            // Reported per logged frame: the parity delta is a correctness signal, not a tuning knob.
            metrics.onStats(edgeRatio = edgeRatio, deltaVsSampler = parity)
            board.report?.let { report ->
                metrics.onBoard(
                    nanos = boardNanos,
                    state = report.state.name.lowercase(Locale.ROOT),
                    confidence = report.confidence,
                    success = report.detection != null,
                )
            }
            logIfDue(frameIndex)

            return OpenCvFrameResult(
                inputWidth = width,
                inputHeight = height,
                processedWidth = small.cols(),
                processedHeight = small.rows(),
                grayMean = grayMean,
                grayStdDev = grayStdDev,
                edgeCount = edgeCount,
                edgeRatio = edgeRatio,
                grayMaxDeltaVsSampler = parity,
                convertNanos = convertNanos,
                resizeNanos = resizeNanos,
                blurNanos = blurNanos,
                cannyNanos = cannyNanos,
                totalNanos = totalNanos,
                board = board.report,
                boardNanos = boardNanos,
                objects = objects.report,
                objectsNanos = objectsNanos,
                screen = screen,
                game = game,
                state = MatchState(board.report, objects.report, boardNanos + objectsNanos),
                failure = null,
            )
        } catch (e: Exception) {
            val reason = e.message ?: e.javaClass.simpleName
            metrics.onFailure(reason)
            onLog("OpenCV frame $frameIndex failed: $reason")
            return failure(width, height, reason, startNanos)
        } catch (e: Throwable) {
            // UnsatisfiedLinkError and friends: "OpenCV cannot work here", never "kill the app".
            val reason = "${e.javaClass.simpleName}: ${e.message}"
            metrics.onFailure(reason)
            onLog("OpenCV frame $frameIndex failed: $reason")
            return failure(width, height, reason, startNanos)
        } finally {
            // Deterministic release, reverse creation order. Releasing a wrapping Mat frees the
            // header only; the lease's memory belongs to the pool and is untouched.
            stdDevMat?.release()
            meanMat?.release()
            edges?.release()
            blurred?.release()
            small?.release()
            gray?.release()
            rgba?.release()
        }
    }

    /**
     * Proves the `ByteBuffer` really backs the `Mat`: four corner pixels are read back through
     * OpenCV and compared with the same bytes in the buffer.
     *
     * This is the guard against a wrap that silently copied (or stepped wrongly): in both cases the
     * values would disagree, and the frame is rejected instead of producing plausible-looking
     * statistics for the wrong pixels.
     */
    private fun verifyWrap(rgba: Mat, width: Int, height: Int, rowStride: Int, buffer: ByteBuffer): String? {
        if (rgba.rows() != height || rgba.cols() != width || rgba.channels() != 4) {
            return "wrapped Mat is ${rgba.cols()}x${rgba.rows()}x${rgba.channels()}, " +
                "expected ${width}x${height}x4"
        }
        if (rgba.elemSize().toInt() != 4) return "wrapped Mat has ${rgba.elemSize()} bytes per pixel"

        val probe = ByteArray(4)
        val corners = arrayOf(
            0 to 0,
            (width - 1) to 0,
            0 to (height - 1),
            (width - 1) to (height - 1),
        )
        for ((x, y) in corners) {
            rgba.get(y, x, probe)
            val offset = y * rowStride + x * 4
            for (channel in 0 until 4) {
                if (probe[channel] != buffer.get(offset + channel)) {
                    return "wrap mismatch at (${x},$y) channel $channel"
                }
            }
        }
        return null
    }

    /**
     * Largest difference between OpenCV's gray image and the app's own luma definition, over a
     * 5x5 grid of source pixels.
     *
     * Sampled rather than exhaustive: the point is to catch a wrong stride, a wrong colour order or
     * a silently copied buffer, not to re-verify `cvtColor` pixel by pixel on every frame.
     */
    private fun grayParity(
        gray: Mat,
        width: Int,
        height: Int,
        rowStride: Int,
        buffer: ByteBuffer,
    ): Int {
        val columns = 5
        val rows = 5
        val probe = ByteArray(1)
        var maxDelta = 0

        for (row in 0 until rows) {
            val y = if (rows == 1) 0 else (height - 1) * row / (rows - 1)
            for (column in 0 until columns) {
                val x = if (columns == 1) 0 else (width - 1) * column / (columns - 1)
                val offset = y * rowStride + x * 4
                val red = buffer.get(offset).toInt() and 0xFF
                val green = buffer.get(offset + 1).toInt() and 0xFF
                val blue = buffer.get(offset + 2).toInt() and 0xFF
                val reference = ArgbGrayConverter.grayOf((0xFF shl 24) or (red shl 16) or (green shl 8) or blue)

                gray.get(y, x, probe)
                val openCv = probe[0].toInt() and 0xFF
                val delta = kotlin.math.abs(openCv - reference)
                if (delta > maxDelta) maxDelta = delta
            }
        }
        return maxDelta
    }

    /**
     * Runs board detection on a higher-resolution copy of [gray] and feeds the temporal filter.
     *
     * The detection image is derived from the same `cvtColor` output the statistics stages used - no
     * second decode, no second frame pipeline - and is only resized when the frame is larger than
     * `boardParams.detectionMaxEdgePx`. The scaled Mat is released before returning.
     *
     * Detection never fails the frame: any exception is reported once and becomes a "no board"
     * attempt, so the existing statistics, metrics and lease handling are untouched.
     */
    private fun detectBoard(gray: Mat, width: Int, height: Int): BoardStage {
        val size = OpenCvGeometry.analysisSize(width, height, boardParams.detectionMaxEdgePx)
            ?: return BoardStage(null, false)

        var scaled: Mat? = null
        var renderDebug = false
        try {
            val input = if (size.width == width && size.height == height) {
                gray
            } else {
                val created = Mat()
                scaled = created
                Imgproc.resize(
                    gray,
                    created,
                    Size(size.width.toDouble(), size.height.toDouble()),
                    0.0,
                    0.0,
                    Imgproc.INTER_AREA,
                )
                created
            }

            renderDebug = BoardDebug.shouldPublish(boardParams.debugEveryMillis)
            var rectified: Bitmap? = null

            val attempt = boardDetector.detect(input) { warped, _ ->
                // Copied here, while the warp is still valid; the snapshot never holds a Mat.
                if (renderDebug) rectified = BoardDebug.toBitmap(warped)
            }

            val report = boardStability.update(attempt.detection, input.cols(), input.rows())
            if (renderDebug) BoardDebug.publish(input, rectified, attempt, report)
            logBoardTransition(report, attempt.toString())
            return BoardStage(report, renderDebug)
        } catch (e: Exception) {
            onLog("Board detection failed: ${e.message ?: e.javaClass.simpleName}")
            return BoardStage(boardStability.update(null, size.width, size.height), renderDebug)
        } catch (e: Throwable) {
            // An Error from native code must not take the vision thread down either.
            onLog("Board detection unavailable: ${e.javaClass.simpleName}: ${e.message}")
            return BoardStage(boardStability.update(null, size.width, size.height), renderDebug)
        } finally {
            scaled?.release()
        }
    }

    /**
     * Runs object detection on a locked board and feeds the temporal filter.
     *
     * Nothing runs before the board is [BoardState.STABLE]: object coordinates are board coordinates,
     * so without a board there is no coordinate system to put a coin in, and a guessed one would be
     * worse than an honest "no board yet". The colour warp comes from the caller's RGBA `Mat`, which is
     * read-only here and released by its owner - this function never keeps it.
     *
     * Object detection never fails a frame: an exception becomes an [ObjectStatus.FAILED] report.
     */
    private fun detectObjects(rgba: Mat, board: BoardStage): ObjectStage {
        val report = board.report
        val detection = report?.detection
        if (report == null || detection == null) {
            objectStability.reset()
            return reportStage(ObjectStatus.NO_BOARD, emptyList(), null, null, emptyList(), null, 0, 0.0, 0L, null, null)
        }
        if (report.state != BoardState.STABLE) {
            // The geometry may be about to change: drop the matches rather than matching new coins
            // onto a board that has moved under them.
            objectStability.reset()
            return reportStage(ObjectStatus.BOARD_UNSTABLE, emptyList(), null, null, emptyList(), null, 0, 0.0, 0L, report, null)
        }

        val start = System.nanoTime()
        var warp: Bitmap? = null
        val frame = objectDetector.detect(rgba, detection, objectStability.coinReference()) { warped ->
            // Copied while the warp is valid; the debug snapshot never holds a Mat.
            if (board.debug) warp = BoardDebug.toBitmap(warped)
        }
        val nanos = System.nanoTime() - start

        if (!frame.success) {
            metrics.onObjects(nanos, "failed", 0, 0.0)
            return reportStage(ObjectStatus.FAILED, emptyList(), null, null, emptyList(), null, 0, 0.0, nanos, report, frame.failure)
        }
        if (frame.incomplete) {
            // "The board" is artwork: hundreds of pieces is not a carrom board in play.
            objectStability.reset()
            metrics.onObjects(nanos, "incomplete", 0, 0.0)
            return reportStage(
                ObjectStatus.INCOMPLETE,
                emptyList(),
                null,
                null,
                emptyList(),
                null,
                frame.candidates,
                frame.maskRatio,
                nanos,
                report,
                "implausible: ${frame.candidates} candidates, mask ${(frame.maskRatio * 100).toInt()}%",
                partial = frame.partial,
                discCandidates = frame.discCandidates,
            )
        }

        val tracked = objectStability.update(frame.objects, frame.reference)
        val queen = tracked.firstOrNull { it.type == ObjectType.QUEEN }
        val striker = tracked.firstOrNull { it.type == ObjectType.STRIKER }
        val unknown = tracked.filter { it.type == ObjectType.UNKNOWN }
        val objectReport = ObjectReport(
            status = if (tracked.isEmpty()) ObjectStatus.EMPTY else ObjectStatus.READY,
            objects = tracked,
            queen = queen,
            striker = striker,
            unknown = unknown,
            reference = frame.reference ?: objectStability.coinReference(),
            candidateCount = frame.candidates,
            maskRatio = frame.maskRatio,
            detectNanos = nanos,
            myStriker = tracked.firstOrNull { it.type == ObjectType.STRIKER && it.owner == ObjectOwner.MINE },
            opponentStriker = tracked.firstOrNull { it.type == ObjectType.STRIKER && it.owner == ObjectOwner.OPPONENT },
            markings = frame.markings,
            glowCandidates = frame.glowCandidates,
            glowMaxRadius = frame.glowMaxRadius,
            glowMaxX = frame.glowMaxX,
            glowMaxY = frame.glowMaxY,
            tooBig = frame.tooBig,
            tooBigMaxRadius = frame.tooBigMaxRadius,
            tooBigMaxX = frame.tooBigMaxX,
            tooBigMaxY = frame.tooBigMaxY,
            baselineNotes = frame.baseline.notes,
            baselineCandidates = frame.baseline.candidates,
            strikerCandidates = frame.baseline.records,
            discCandidates = frame.discCandidates,
            accents = frame.accents,
        )

        metrics.onObjects(
            nanos = nanos,
            state = objectReport.status.name.lowercase(Locale.ROOT),
            count = tracked.size,
            confidence = objectReport.confidence,
        )
        logObjectTransition(objectReport)

        var annotated: Bitmap? = null
        if (board.debug) {
            annotated = warp?.let { ObjectDebug.annotate(it, objectReport) }
            BoardDebug.publishObjects(annotated, ObjectDebug.lines(objectReport, detection))
        }
        return ObjectStage(objectReport, annotated)
    }

    private fun reportStage(
        status: ObjectStatus,
        objects: List<com.robin.carromai.vision.objects.DetectedObject>,
        queen: com.robin.carromai.vision.objects.DetectedObject?,
        striker: com.robin.carromai.vision.objects.DetectedObject?,
        unknown: List<com.robin.carromai.vision.objects.DetectedObject>,
        reference: com.robin.carromai.vision.objects.PieceClassifier.CoinReference?,
        candidates: Int,
        maskRatio: Double,
        nanos: Long,
        board: BoardReport?,
        reason: String?,
        partial: List<com.robin.carromai.vision.objects.DetectedObject> = emptyList(),
        discCandidates: List<com.robin.carromai.vision.objects.DiscCandidate> = emptyList(),
    ): ObjectStage {
        val objectReport = ObjectReport(
            status = status,
            objects = objects,
            partial = partial,
            discCandidates = discCandidates,
            queen = queen,
            striker = striker,
            unknown = unknown,
            reference = reference,
            candidateCount = candidates,
            maskRatio = maskRatio,
            detectNanos = nanos,
            reason = reason,
        )
        if (status != ObjectStatus.NO_BOARD && status != ObjectStatus.BOARD_UNSTABLE) {
            metrics.onObjects(nanos, status.name.lowercase(Locale.ROOT), objects.size, objectReport.confidence)
        }
        logObjectTransition(objectReport)
        return ObjectStage(objectReport, null)
    }

    /** One line per change of the object summary, never per frame. */
    private fun logObjectTransition(report: ObjectReport) {
        val signature = buildString {
            append(report.status)
            append('|')
            append(report.whiteCount)
            append('/')
            append(report.blackCount)
            append('/')
            append(report.unknownCount)
            append(" q=")
            append(report.queenFound)
            append(" s=")
            append(report.strikerFound)
            append('/')
            append(report.strikerOwner)
            append(" m=")
            append(report.markings)
        }
        if (signature == lastObjectSummary) return
        lastObjectSummary = signature
        onLog(report.describe())
    }

    /** Board detection output plus whether this frame is allowed to render diagnostics. */
    private class BoardStage(val report: BoardReport?, val debug: Boolean)

    /** Object detection output plus the annotated board, when diagnostics are being rendered. */
    private class ObjectStage(val report: ObjectReport?, val annotated: Bitmap?)

    /**
     * Logs one line per *state change* - detected, rejected, lost - never per frame, so a stationary
     * board does not spam Logcat.
     */
    private fun logBoardTransition(report: BoardReport, attemptText: String) {
        if (report.state == lastBoardState) return
        lastBoardState = report.state

        val line = when (report.state) {
            BoardState.STABLE -> "Board detected: $attemptText"
            BoardState.UNSTABLE -> "Board not stable yet: $attemptText"
            BoardState.LOST -> "Board lost: ${report.reason ?: "no detection"}"
            BoardState.SEARCHING -> "Board search: $attemptText"
        }
        onLog(line)
    }

    /** One line per change of the game summary - turn, highlight, strikers - never per frame. */
    private fun logGameTransition(state: GameState) {
        val signature = buildString {
            append(state.activeTurn)
            append('|')
            append(state.userSlot)
            append('|')
            append(state.topLeftPlayer?.highlighted)
            append('/')
            append(state.topRightPlayer?.highlighted)
            append('|')
            append(state.screen?.turnText)
            append('|')
            append(state.myStriker != null)
            append('/')
            append(state.opponentStriker != null)
            append('|')
            append(state.readiness.canPlan)
            append('/')
            append(state.playerColorMapping.userColour)
        }
        if (signature == lastGameSummary) return
        lastGameSummary = signature
        onLog(ScreenDebug.logLine(state))
    }

    /**
     * Runs the HUD stage. Anything it throws is contained: full-screen understanding must never cost
     * a frame that board and object detection already produced.
     */
    private fun analyzeScreen(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        board: BoardReport?,
        debug: Boolean,
    ): ScreenState? {
        return try {
            // Board-relative anchoring: the plates live between the screen top and the board's top
            // edge, so the layout follows the game's own scale instead of a guessed screen fraction.
            val playableTop = board?.detection?.let { detection ->
                if (detection.detectionHeight <= 0) null else detection.playable.topLeft.y / detection.detectionHeight
            }
            val state = screenAnalyzer.analyze(buffer, width, height, rowStride, playableTop)
            if (debug) {
                val debugGame = gameForDebug(state)
                val lines = ScreenDebug.lines(debugGame)
                val frame = BoardDebug.toBitmap(Mat(height, width, CvType.CV_8UC4, buffer, rowStride.toLong()))
                val annotated = frame?.let { ScreenDebug.annotate(it, debugGame) }
                frame?.recycle()
                BoardDebug.publishScreen(annotated, lines)
            }
            state
        } catch (e: Exception) {
            onLog("Screen analysis failed: ${e.message ?: e.javaClass.simpleName}")
            null
        } catch (e: Throwable) {
            onLog("Screen analysis unavailable: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    /** A state for the debug card only: the game state is published once the whole frame is known. */
    private fun gameForDebug(screen: ScreenState): GameState =
        GameState.from(screen, null, null, colorMapping, System.nanoTime())

    private fun logIfDue(frameIndex: Long) {
        if (!metrics.shouldLog(metrics.processedCount, params.logEveryFrames)) return
        onLog(
            "OpenCV frame $frameIndex ${metrics.summary()} " +
                String.format(
                    Locale.ROOT,
                    "params[analysisMaxEdge=%d blur=%d canny=%.0f/%.0f]",
                    params.analysisMaxEdgePx,
                    params.blurKernelSize,
                    params.cannyLowThreshold,
                    params.cannyHighThreshold,
                ),
        )
    }

    private fun failure(width: Int, height: Int, reason: String, startNanos: Long) = OpenCvFrameResult(
        inputWidth = width,
        inputHeight = height,
        processedWidth = 0,
        processedHeight = 0,
        grayMean = 0.0,
        grayStdDev = 0.0,
        edgeCount = 0,
        edgeRatio = 0.0,
        grayMaxDeltaVsSampler = -1,
        convertNanos = 0L,
        resizeNanos = 0L,
        blurNanos = 0L,
        cannyNanos = 0L,
        totalNanos = System.nanoTime() - startNanos,
        board = null,
        boardNanos = 0L,
        failure = reason,
    )
}
