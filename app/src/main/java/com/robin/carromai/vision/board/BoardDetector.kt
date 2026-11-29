package com.robin.carromai.vision.board

import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfInt
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * Finds the carrom board in one gray frame with OpenCV, and rectifies its playable surface.
 *
 * ### Pipeline
 * ```
 * gray (detection scale)
 *   -> GaussianBlur                       noise out, edges stable
 *   -> Canny                              board frame, inner frame and pocket rims
 *   -> morphology close                   joins the dashes a printed frame line breaks into
 *   -> findContours (RETR_LIST)  ┐
 *   -> approxPolyDP -> quads     ├ candidate quadrilaterals
 *   -> Otsu mask (both polities) │  fallback: a board is usually one large bright/dark region
 *   -> findContours (EXTERNAL)   ┘
 *   -> QuadGeometry.validate + score      geometry, area, aspect, skew, bounds
 *   -> up to three hypotheses             each: playable surface inside it, rectified warp, pockets
 *   -> confidence = geometry * playable-source * pocket evidence
 *   -> best hypothesis becomes the detection
 * ```
 *
 * ### Why the pockets decide between hypotheses
 * The board's outer frame and its inner frame line are both strong quadrilaterals, so geometry alone
 * scores them the same and the detector would happily report the inner line as "the board" (this is
 * exactly what the first synthetic fixture showed: corners 30 px inside the real board). The image
 * itself distinguishes them: only the hypothesis whose playable surface really contains four corner
 * pockets is the board. Up to `MAX_HYPOTHESES` candidates are therefore analyzed - warp plus pocket
 * localization each - and pocket evidence is part of the confidence, with the larger quad winning
 * exact ties so the outer frame is preferred over the line inside it.
 *
 * ### Ownership
 * The input `Mat` belongs to the caller and is **never** modified or released here. Every `Mat`,
 * `MatOfPoint`, `MatOfPoint2f` and kernel created below is released in the `finally` before [detect]
 * returns, so nothing native outlives the call and no full-resolution image is cached. The only
 * retained result is [BoardAttempt]: numbers, points and two 3x3 matrices.
 *
 * ### Failure behaviour
 * No board is a normal answer ([BoardAttempt.detection] is null with a reason). Every OpenCV
 * exception is converted into a failed attempt too: the caller is the vision thread's drain, and one
 * unreadable frame must not end the frame stream.
 */
internal class BoardDetector(private val params: BoardParams = BoardParams()) {

    /**
     * Detects the board in [source] (8-bit single channel, any size up to the caller's budget).
     *
     * @param onWarp optional callback invoked **before** the Mats are released, with the warped
     *   top-down board, so a renderer can copy it. The `Mat` is only valid during the call.
     */
    fun detect(
        source: Mat,
        onWarp: ((Mat, BoardDetection) -> Unit)? = null,
    ): BoardAttempt {
        val startNanos = System.nanoTime()
        val width = source.cols()
        val height = source.rows()
        if (width <= 0 || height <= 0) {
            return BoardAttempt(null, "empty detection image", 0, System.nanoTime() - startNanos, width, height)
        }

        var blurred: Mat? = null
        var edges: Mat? = null
        var closeKernel: Mat? = null
        var mask: Mat? = null
        var inverseMask: Mat? = null
        var bigKernel: Mat? = null
        var keptWarp: Mat? = null
        var hierarchy: Mat? = null

        val edgeContours = ArrayList<MatOfPoint>()
        val maskContours = ArrayList<MatOfPoint>()
        val inverseContours = ArrayList<MatOfPoint>()

        try {
            blurred = Mat()
            Imgproc.GaussianBlur(
                source,
                blurred,
                Size(params.blurKernelSize.toDouble(), params.blurKernelSize.toDouble()),
                0.0,
            )

            edges = Mat()
            Imgproc.Canny(
                blurred,
                edges,
                params.cannyLowThreshold,
                params.cannyHighThreshold,
                params.cannyApertureSize,
                false,
            )
            if (params.closeKernelSize > 1) {
                closeKernel = Imgproc.getStructuringElement(
                    Imgproc.MORPH_RECT,
                    Size(params.closeKernelSize.toDouble(), params.closeKernelSize.toDouble()),
                )
                Imgproc.morphologyEx(edges, edges, Imgproc.MORPH_CLOSE, closeKernel)
            }

            hierarchy = Mat()
            Imgproc.findContours(
                edges,
                edgeContours,
                hierarchy,
                Imgproc.RETR_LIST,
                Imgproc.CHAIN_APPROX_SIMPLE,
            )
            val candidates = ArrayList<BoardQuad>()
            collectQuads(edgeContours, candidates)
            val edgeCandidates = candidates.size

            // A game board is normally one large uniform region against a different background, which
            // Canny can miss when its frame is soft. Otsu gives that region directly.
            mask = Mat()
            Imgproc.threshold(blurred, mask, 0.0, 255.0, Imgproc.THRESH_BINARY + Imgproc.THRESH_OTSU)
            bigKernel = Imgproc.getStructuringElement(
                Imgproc.MORPH_RECT,
                Size(params.closeKernelSize * 3.0, params.closeKernelSize * 3.0),
            )
            Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_CLOSE, bigKernel)
            Imgproc.findContours(mask, maskContours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            collectQuads(maskContours, candidates)

            inverseMask = Mat()
            Core.bitwise_not(mask, inverseMask)
            Imgproc.findContours(
                inverseMask,
                inverseContours,
                hierarchy,
                Imgproc.RETR_EXTERNAL,
                Imgproc.CHAIN_APPROX_SIMPLE,
            )
            collectQuads(inverseContours, candidates)

            val hypotheses = rankedBoards(candidates, width, height)
            if (hypotheses.isEmpty()) {
                val reason = if (candidates.isEmpty()) {
                    "no quadrilateral candidate (edge candidates: $edgeCandidates)"
                } else {
                    "${candidates.size} candidate(s), none plausible"
                }
                return BoardAttempt(
                    detection = null,
                    rejection = reason,
                    candidateCount = candidates.size,
                    detectNanos = System.nanoTime() - startNanos,
                    detectionWidth = width,
                    detectionHeight = height,
                )
            }

            var best: BoardDetection? = null
            for ((outer, geometricScore) in hypotheses) {
                val inner = bestPlayable(outer, candidates)
                val playable = inner ?: if (params.fallbackInset <= 0.0) {
                    outer
                } else {
                    outer.insetTowardsCentre(params.fallbackInset)
                }
                val playableSource = if (inner != null) {
                    PlayableSource.INNER_BOUNDARY
                } else {
                    PlayableSource.OUTER_FALLBACK
                }

                val boardToScreen = Homography.squareToQuad(playable) ?: continue
                val screenToBoard = boardToScreen.inverse() ?: continue

                val warp = warpBoard(blurred, playable) ?: continue
                val pockets = pocketsOf(warp)

                // Four pockets are the strongest evidence that this quad really is the board; the
                // outer-vs-inner ambiguity is settled by preferring the larger quad on a tie.
                //
                // The weight is deliberately large (0.55 at none, 1.0 at all four): a bare
                // quadrilateral is not a carrom board. Cross-game measurement showed a browser
                // game's page background and a menu thumbnail both producing plausible quads, and a
                // board whose pockets cannot be seen at all has to fall out of "trustworthy" rather
                // than inherit most of the confidence from its shape.
                val pocketBonus = 0.55 + 0.45 * (pockets.found / 4.0)
                val confidence = (
                    geometricScore *
                        if (playableSource == PlayableSource.INNER_BOUNDARY) 1.0 else 0.92
                    ) * pocketBonus

                val detection = BoardDetection(
                    outer = outer,
                    playable = playable,
                    playableSource = playableSource,
                    confidence = confidence.coerceIn(0.0, 1.0),
                    pockets = pockets,
                    detectionWidth = width,
                    detectionHeight = height,
                    warpSize = params.warpSize,
                    screenToBoard = screenToBoard,
                    boardToScreen = boardToScreen,
                    detectNanos = System.nanoTime() - startNanos,
                    candidateCount = candidates.size,
                )

                val current = best
                val better = current == null ||
                    detection.confidence > current.confidence + TIE_EPSILON ||
                    (
                        kotlin.math.abs(detection.confidence - current.confidence) <= TIE_EPSILON &&
                            detection.outer.area > current.outer.area
                        )

                if (better) {
                    keptWarp?.release()
                    keptWarp = warp
                    best = detection
                } else {
                    warp.release()
                }
            }

            val detection = best
            if (detection == null) {
                return failure("no plausible playable surface", candidates.size, startNanos, width, height)
            }

            onWarp?.invoke(requireNotNull(keptWarp), detection)

            return BoardAttempt(
                detection = detection,
                rejection = null,
                candidateCount = candidates.size,
                detectNanos = detection.detectNanos,
                detectionWidth = width,
                detectionHeight = height,
            )
        } catch (e: Exception) {
            return failure(
                "detection failed: ${e.message ?: e.javaClass.simpleName}",
                edgeContours.size + maskContours.size + inverseContours.size,
                startNanos,
                width,
                height,
            )
        } catch (e: Throwable) {
            // UnsatisfiedLinkError and friends: report it, never crash the vision thread.
            return failure(
                "detection unavailable: ${e.javaClass.simpleName}: ${e.message}",
                edgeContours.size + maskContours.size + inverseContours.size,
                startNanos,
                width,
                height,
            )
        } finally {
            for (contour in edgeContours) contour.release()
            for (contour in maskContours) contour.release()
            for (contour in inverseContours) contour.release()
            hierarchy?.release()
            keptWarp?.release()
            bigKernel?.release()
            inverseMask?.release()
            mask?.release()
            closeKernel?.release()
            edges?.release()
            blurred?.release()
        }
    }

    /**
     * Ordered, convex quadrilaterals from [contours], appended to [into].
     *
     * Each contour is reduced to its convex hull first: a real board's outline is convex, but the edge
     * or mask it came from often carries a notch where a coin, a shadow or a corner highlight touches
     * the border. Without the hull, `approxPolyDP` keeps that notch as a fifth point and the board is
     * thrown away - exactly what the real captured frames did (a 264 k px² 5-point contour next to no
     * board candidate). The epsilon is then widened step by step until the hull reduces to four sides,
     * which keeps a genuine non-rectangular hull from being forced into a quad by one loose setting.
     */
    private fun collectQuads(contours: List<MatOfPoint>, into: MutableList<BoardQuad>) {
        val hullIndices = MatOfInt()
        var curve: MatOfPoint2f? = null
        var approx: MatOfPoint2f? = null
        try {
            for (contour in contours) {
                if (contour.total() < 4) continue
                val area = Imgproc.contourArea(contour)
                if (area <= MIN_CONTOUR_AREA) continue

                Imgproc.convexHull(contour, hullIndices, false)
                val source = contour.toArray()
                val indices = hullIndices.toArray()
                if (indices.size < 4) continue
                val hull = indices.map { source[it] }

                curve?.release()
                curve = MatOfPoint2f(*hull.toTypedArray())
                val perimeter = Imgproc.arcLength(requireNotNull(curve), true)
                if (perimeter <= 0.0) continue

                var points: Array<org.opencv.core.Point>? = null
                for (multiplier in EPSILON_STEPS) {
                    val epsilon = params.polygonEpsilonRatio * multiplier
                    approx?.release()
                    approx = MatOfPoint2f()
                    Imgproc.approxPolyDP(curve, approx, epsilon * perimeter, true)
                    if (requireNotNull(approx).total() == 4L) {
                        points = approx.toArray()
                        break
                    }
                }
                val corners = points ?: continue
                val quad = QuadGeometry.order(corners.map { BoardPoint(it.x, it.y) }) ?: continue
                into.add(quad)
            }
        } catch (e: RuntimeException) {
            // One unreadable contour must not lose the frame's other candidates.
        } finally {
            approx?.release()
            curve?.release()
            hullIndices.release()
        }
    }

    /**
     * The validated candidates that pass every geometric check, best first, at most
     * [MAX_HYPOTHESES] of them.
     */
    private fun rankedBoards(
        candidates: List<BoardQuad>,
        width: Int,
        height: Int,
    ): List<Pair<BoardQuad, Double>> {
        val scored = ArrayList<Pair<BoardQuad, Double>>()
        for (quad in candidates) {
            if (QuadGeometry.rejection(quad, width, height, params) != null) continue
            val score = QuadGeometry.score(quad, width, height, params)
            if (score < params.minConfidence) continue
            scored.add(quad to score)
        }
        scored.sortWith(
            compareByDescending<Pair<BoardQuad, Double>> { it.second }
                .thenByDescending { it.first.area },
        )

        // Near-duplicate quads (the same board traced twice) would only repeat work.
        val unique = ArrayList<Pair<BoardQuad, Double>>()
        for (entry in scored) {
            val duplicate = unique.any {
                QuadGeometry.cornerDeviation(it.first, entry.first) < DUPLICATE_DEVIATION
            }
            if (!duplicate) unique.add(entry)
            if (unique.size >= MAX_HYPOTHESES) break
        }
        return unique
    }

    /**
     * The playable surface: the largest candidate strictly inside [outer] whose area ratio and shape
     * match an inner frame line, or null when the image shows none.
     */
    private fun bestPlayable(outer: BoardQuad, candidates: List<BoardQuad>): BoardQuad? {
        val outerArea = outer.area
        if (outerArea <= 0.0) return null

        var best: BoardQuad? = null
        var bestArea = 0.0

        for (quad in candidates) {
            if (quad === outer) continue
            val area = quad.area
            if (area <= bestArea) continue

            val ratio = area / outerArea
            if (ratio < params.minPlayableAreaRatio || ratio > params.maxPlayableAreaRatio) continue
            if (!QuadGeometry.contains(outer, quad)) continue

            val aspectDelta = quad.sideRatio / outer.sideRatio
            if (aspectDelta > params.playableAspectTolerance || aspectDelta < 1.0 / params.playableAspectTolerance) {
                continue
            }
            // The playing surface is printed parallel to the frame; an inner quad at an angle to it is
            // some other printed feature, not the playable area.
            if (!QuadGeometry.isAligned(outer, quad, params.maxPlayableRotationDeg)) continue

            best = quad
            bestArea = area
        }
        return best
    }

    /**
     * Rectifies [playable] onto a square [BoardParams.warpSize] image. The returned `Mat` is the
     * caller's to release; null when the warp could not be computed.
     */
    private fun warpBoard(blurred: Mat, playable: BoardQuad): Mat? {
        var sourcePoints: MatOfPoint2f? = null
        var targetPoints: MatOfPoint2f? = null
        var transform: Mat? = null
        try {
            val size = params.warpSize
            sourcePoints = MatOfPoint2f(
                Point(playable.topLeft.x, playable.topLeft.y),
                Point(playable.topRight.x, playable.topRight.y),
                Point(playable.bottomRight.x, playable.bottomRight.y),
                Point(playable.bottomLeft.x, playable.bottomLeft.y),
            )
            targetPoints = MatOfPoint2f(
                Point(0.0, 0.0),
                Point(size - 1.0, 0.0),
                Point(size - 1.0, size - 1.0),
                Point(0.0, size - 1.0),
            )
            transform = Imgproc.getPerspectiveTransform(sourcePoints, targetPoints)

            val warped = Mat()
            Imgproc.warpPerspective(
                blurred,
                warped,
                transform,
                Size(size.toDouble(), size.toDouble()),
                Imgproc.INTER_LINEAR,
                Core.BORDER_REPLICATE,
            )
            return warped
        } catch (e: RuntimeException) {
            return null
        } finally {
            transform?.release()
            targetPoints?.release()
            sourcePoints?.release()
        }
    }

    /** Localizes the four pockets on a rectified board. */
    private fun pocketsOf(warped: Mat): BoardPockets {
        val size = params.warpSize
        val pixels = ByteArray(size * size)
        warped.get(0, 0, pixels)
        return PocketLocator.locateAll(ByteGraySampler(size, size, pixels), params)
    }

    private fun failure(
        reason: String,
        candidates: Int,
        startNanos: Long,
        width: Int,
        height: Int,
    ) = BoardAttempt(
        detection = null,
        rejection = reason,
        candidateCount = candidates,
        detectNanos = System.nanoTime() - startNanos,
        detectionWidth = width,
        detectionHeight = height,
    )

    private companion object {
        /** Contours smaller than this in the detection image are never a board. */
        const val MIN_CONTOUR_AREA = 64.0

        /** How many candidates get the expensive playable/warp/pocket analysis. */
        const val MAX_HYPOTHESES = 3

        /** Two candidates closer than this are the same quad traced twice. */
        const val DUPLICATE_DEVIATION = 0.02

        /** Confidence difference below which the larger board wins. */
        const val TIE_EPSILON = 0.02

        /** Epsilon multipliers tried, in order, until a hull reduces to four sides. */
        val EPSILON_STEPS = doubleArrayOf(1.0, 1.5, 2.0, 2.5, 3.0, 4.0)
    }
}
