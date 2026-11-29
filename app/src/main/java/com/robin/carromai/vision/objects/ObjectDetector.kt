package com.robin.carromai.vision.objects

import com.robin.carromai.vision.board.BoardDetection
import com.robin.carromai.vision.board.BoardPoint
import com.robin.carromai.vision.board.Pocket
import com.robin.carromai.vision.screen.PlayerSide
import com.robin.carromai.vision.screen.PlayerSideDetector
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.max
import java.util.Locale

/**
 * Finds the coins, the queen and the striker on a detected board.
 *
 * ### Where it runs
 * On the **rectified playable surface**: the detected board's four corners define a perspective
 * transform, the captured frame is warped through it into a square (`warpSize` x `warpSize`, the same
 * size the board detector's own preview uses), and everything below happens in that square. A coin at
 * board position (0.5, 0.5) is at the warp's centre whatever the board's screen position, scale or
 * orientation - there is no screen coordinate anywhere in this class.
 *
 * ### How a piece is found
 * 1. **Background.** The wood is the frame's dominant colour, so the per-channel median of a
 *    subsampled copy *is* the board's colour. No wood colour is hardcoded and no per-game profile is
 *    needed.
 * 2. **Mask.** A pixel belongs to a piece when its BGR distance from that median exceeds
 *    [ObjectParams.backgroundDistance]. Printed lines are thin and never survive the next step.
 * 3. **Split.** [ObjectSplitter] turns the mask into individual discs using the distance transform,
 *    so two touching coins become two discs instead of one long blob.
 * 4. **Reject.** Discs whose radius is outside the coin range (this is what removes the printed
 *    corner rings, the centre circle and the aiming dots) and discs sitting in a pocket are dropped.
 * 5. **Name.** [PieceClassifier] decides the side, the queen and the striker from this frame's own
 *    colours.
 *
 * ### Ownership
 * The caller's `rgba` Mat is only read. The BGR warp, the mask and the distance transform are created
 * and released here, in `finally`.
 */
internal class ObjectDetector(private val params: ObjectParams = ObjectParams()) {

    /** One frame's worth of detection: the discs, plus the coin sides they imply. */
    class Frame(
        val objects: List<DetectedObject>,
        val reference: PieceClassifier.CoinReference?,
        /** Disc candidates before the pocket/radius filters, for diagnostics. */
        val candidates: Int,
        /** Share of the warp covered by the piece mask, 0..1. */
        val maskRatio: Double,
        /** The warp's own background colour, for diagnostics. */
        val backgroundBgr: Triple<Double, Double, Double>?,
        val failure: String? = null,
        /** True when the frame held far too much "board" to be a carrom board in play. */
        val incomplete: Boolean = false,
        /** Discs found on an incomplete frame: reported as "seen but not trusted", never as "none". */
        val partial: List<DetectedObject> = emptyList(),
        /** Discs identified as the board's own printing and excluded from the pieces. */
        val markings: Int = 0,
        /** Strikers recovered from a turn glow that had made their component too large to accept. */
        val recovered: Int = 0,
        /** Components handed to glow recovery because they were larger than any piece may be. */
        val glowCandidates: Int = 0,
        /** Largest such component's radius, as a fraction of the board side; 0 when none. */
        val glowMaxRadius: Double = 0.0,
        /** Centre of the largest oversized component, in board units; (0,0) when none. */
        val glowMaxX: Double = 0.0,
        val glowMaxY: Double = 0.0,
        /** The bottom-baseline striker scan: what it searched and what it refused (M4.5). */
        val baseline: BaselineStriker.Scan = BaselineStriker.Scan.NONE,
        /** Every disc candidate this frame produced, accepted or rejected, with the reason. */
        val discCandidates: List<DiscCandidate> = emptyList(),
        /** The accent each coin group wears, measured from this warp. */
        val accents: CoinAccents = CoinAccents.NONE,
        /** Components past even the glow ceiling (diagnostics: a blob far too big to accept). */
        val tooBig: Int = 0,
        val tooBigMaxRadius: Double = 0.0,
        val tooBigMaxX: Double = 0.0,
        val tooBigMaxY: Double = 0.0,
    ) {

        val success: Boolean
            get() = failure == null
    }

    fun detect(
        rgba: Mat,
        board: BoardDetection,
        reference: PieceClassifier.CoinReference? = null,
        /** Hands the fresh colour warp to a debug renderer while it is still valid. */
        onWarp: ((Mat) -> Unit)? = null,
    ): Frame {
        val size = board.warpSize
        var warp: Mat? = null
        var bgr: Mat? = null

        try {
            if (size <= 0) return empty(size, reference, "no warp size")
            val warped = warpRgba(rgba, board) ?: return empty(size, reference, "warp failed")
            warp = warped
            onWarp?.invoke(warped)

            bgr = Mat()
            Imgproc.cvtColor(warped, bgr, Imgproc.COLOR_RGBA2BGR)
            val pixels = size * size
            val bgrBytes = ByteArray(pixels * 3)
            bgr.get(0, 0, bgrBytes)



            val masked = PieceMask.build(size, size, bgrBytes, params)
            val background = masked.backgroundBgr
            val split = ObjectSplitter.splitWithOversized(
                width = size,
                height = size,
                mask = masked.mask,
                bgr = bgrBytes,
                params = params,
            )
            val clusters = split.clusters

            // A piece has to be a position on the board: a disc sitting on the frame's own outer corner
            // (a trim highlight, or the pocket's dark rendering) is neither a coin nor usable as one.
            // Half the radius of slack keeps a coin that rests against the frame while refusing a disc
            // whose centre is on the boundary itself.
            val kept = clusters.filter { cluster ->
                val radius = cluster.radiusPx / size
                ObjectGeometry.insideBoard(
                    BoardPoint(cluster.centerX / size, cluster.centerY / size),
                    radius * 0.5,
                ) && !inPocket(cluster, board, size)
            }

            val found = kept.mapIndexed { index, cluster ->
                PieceSample(
                    index = index,
                    centerX = cluster.centerX / size,
                    centerY = cluster.centerY / size,
                    radius = cluster.radiusPx / size,
                    meanB = cluster.meanB,
                    meanG = cluster.meanG,
                    meanR = cluster.meanR,
                    fillRatio = cluster.fillRatio,
                    inscribedRadius = cluster.inscribedRadiusPx / size,
                )
            }

            // Board furniture is removed *before* the classifier sees the frame: the painted discs must
            // neither be counted as coins nor become one of the two side prototypes, which is exactly
            // how eight amber decorations once turned into "black=8" on a two-coin board.
            val markings = BoardMarkings.find(found, params)
            val real = if (markings.indices.isEmpty()) {
                found
            } else {
                found
                    .filterNot { markings.indices.contains(it.index) }
                    .mapIndexed { index, sample -> sample.copy(index = index) }
            }
            val samples = real

            // Implausible detections are reported as such: a carrom board holds at most 19 coins, the
            // queen and the striker, so hundreds of "pieces" mean the board is not a board in play.
            val implausible = kept.size > params.maxPlausiblePieces ||
                masked.coverage > params.maxMaskCoverage

            val analysis = PieceClassifier.analyse(samples, params, reference)
            val classified = analysis.pieces.mapIndexed { index, piece ->
                DetectedObject(
                    id = index,
                    type = piece.type,
                    center = BoardPoint(piece.sample.centerX, piece.sample.centerY),
                    radius = piece.sample.radius,
                    detectionConfidence = detectionConfidence(piece.sample),
                    classificationConfidence = piece.confidence,
                    colourB = piece.sample.meanB,
                    colourG = piece.sample.meanG,
                    colourR = piece.sample.meanR,
                    // Measured here, on the same warp the piece came from: the evidence a text coin
                    // profile is matched against. Only the inner disc is sampled.
                    palette = CoinPaletteReader.measure(
                        width = size,
                        height = size,
                        bgr = bgrBytes,
                        centerX = piece.sample.centerX,
                        centerY = piece.sample.centerY,
                        radius = piece.sample.radius,
                    ),
                )
            }

            // M4.4: a striker wearing the turn glow is bigger than any piece may be, so the splitter
            // hands its component over instead of dropping it, and only the glow-aware recovery may
            // accept it - as a striker, never as a coin.
            val recovered = recoverStrikers(split.oversized, size, bgrBytes, board, params)

            // Which baseline the local player shoots from. A striker standing on exactly one
            // baseline is direct evidence; without one, the board edge nearest the screen bottom (and
            // its slider) is used, with the lower confidence that deserves. See [PlayerSideDetector].
            val playerSide = PlayerSideDetector.resolve(
                strikers = (classified + recovered)
                    .filter { it.type == ObjectType.STRIKER }
                    .map { it.center },
                detection = board,
                inset = params.baselineInset,
                band = params.baselineBand,
                margin = params.baselineEdgeMargin,
            ).side

            val withRecovered = StrikerOwnership.apply(
                ObjectGeometry.dedupe(classified + recovered),
                params,
                playerSide,
            )

            // M4.5: the user's striker is looked for on the bottom baseline only, by its dark disc,
            // with the glow out of the question entirely. See [BaselineStriker].
            //
            // The striker floor is relative to **every** disc this frame found - the named coins and
            // the discs the classifier could not name alike. Deriving it only from named coins made
            // the floor a fixed 0.025 on a frame whose coins were all UNKNOWN, and a 0.026 coin beside
            // the striker then looked striker-sized: the scan saw two "strikers" and refused, which is
            // exactly the frame the user reported as "striker not found".
            val coinReference = BaselineStriker.coinRadiusOf(
                analysis.pieces
                    .filter { it.type != ObjectType.STRIKER && it.type != ObjectType.QUEEN }
                    .map { it.sample.radius },
            )
            val baseline = BaselineStriker.find(
                width = size,
                height = size,
                bgr = bgrBytes,
                coinRadius = coinReference,
                params = params,
                side = playerSide,
            )
            val placement = placeUserStriker(withRecovered, baseline, playerSide, params)
            val objects = placement.objects
            val discCandidates = discCandidates(
                split = split,
                kept = kept,
                markingIndices = markings.indices,
                analysis = analysis,
                recovered = recovered,
                size = size,
            )

            // The independent half of ownership: which colour family each coin group wears, so the
            // HUD's puck icons can be matched to a group (the turn is never part of that).
            val accents = CoinAccentsReader.measure(size, size, bgrBytes, objects)

            return Frame(
                objects = if (implausible) emptyList() else objects,
                partial = if (implausible) objects else emptyList(),
                reference = if (implausible) reference else analysis.reference,
                candidates = clusters.size,
                maskRatio = masked.coverage,
                backgroundBgr = Triple(
                    background[0].toDouble(),
                    background[1].toDouble(),
                    background[2].toDouble(),
                ),
                incomplete = implausible,
                markings = markings.found,
                recovered = recovered.size,
                glowCandidates = split.oversized.size,
                glowMaxRadius = split.oversized.maxOfOrNull { it.radiusPx }?.div(size) ?: 0.0,
                glowMaxX = split.oversized.maxByOrNull { it.radiusPx }?.centerX?.div(size) ?: 0.0,
                glowMaxY = split.oversized.maxByOrNull { it.radiusPx }?.centerY?.div(size) ?: 0.0,
                accents = accents,
                tooBig = split.tooBig.size,
                tooBigMaxRadius = split.tooBig.maxOfOrNull { it.radiusPx }?.div(size) ?: 0.0,
                tooBigMaxX = split.tooBig.maxByOrNull { it.radiusPx }?.centerX?.div(size) ?: 0.0,
                tooBigMaxY = split.tooBig.maxByOrNull { it.radiusPx }?.centerY?.div(size) ?: 0.0,
                baseline = placement.scan,
                discCandidates = discCandidates,
            )
        } catch (e: Exception) {
            return empty(size, reference, e.message ?: e.javaClass.simpleName)
        } catch (e: Throwable) {
            return empty(size, reference, "${e.javaClass.simpleName}: ${e.message}")
        } finally {
            bgr?.release()
            warp?.release()
        }
    }

    /** The object list after the baseline scan, plus the scan actually used (its notes included). */
    private class Placement(val objects: List<DetectedObject>, val scan: BaselineStriker.Scan)

    /**
     * Puts the bottom-baseline scan in charge of the user's striker.
     *
     * Any striker the object path placed inside that band is dropped: near the baseline the only
     * striker is the player's, the scan measures it against this frame's own coin size, and the object
     * path has no equally direct test - which is exactly how an ordinary coin beside the baseline used
     * to be promoted to "striker". The scan's own disc is added with [ObjectOwner.MINE] because the band
     * *is* the user's baseline; nothing is assumed about the opponent's side.
     */
    private fun placeUserStriker(
        objects: List<DetectedObject>,
        scan: BaselineStriker.Scan,
        side: PlayerSide,
        params: ObjectParams,
    ): Placement {
        fun inPlayerBand(object0: DetectedObject): Boolean =
            object0.type == ObjectType.STRIKER &&
                side.onBaseline(object0.center, params.baselineInset, params.baselineBand, params.baselineEdgeMargin)
        val inBand = objects.filter { inPlayerBand(it) }
        val outsideBand = objects.filterNot { inPlayerBand(it) }
        val found = scan.found
        if (found == null) {
            // The scan produced no disc-shaped candidate at all. The object stage may still have
            // recovered this exact striker from its glow - it applies a gold-ring test the scan does
            // not have, and measured its own radius - so a unique in-band striker is kept rather than
            // discarded. Dropping it unconditionally is how a striker that was detected became
            // "striker not found": the panel then had no striker even though the object list had one.
            //
            // A scan that *did* see candidates but refused them (a coin below the floor, two
            // striker-sized discs) is respected: those reasons are reported instead of a guess.
            val unique = inBand.singleOrNull()?.takeIf { it.owner == ObjectOwner.MINE }
            if (unique != null && scan.records.isEmpty()) {
                val note = String.format(
                    Locale.ROOT,
                    "%s baseline scan found no dark disc; kept the striker the object stage recovered at (%.3f,%.3f) r=%.3f",
                    side.label(),
                    unique.center.x,
                    unique.center.y,
                    unique.radius,
                )
                return Placement(
                    ObjectGeometry.dedupe(outsideBand + unique),
                    scan.copy(notes = scan.notes + note),
                )
            }
            return Placement(outsideBand, scan)
        }
        val striker = DetectedObject(
            id = 0,
            type = ObjectType.STRIKER,
            center = found.center,
            radius = found.radius,
            detectionConfidence = (0.90 + 0.05 * found.fill).coerceAtMost(0.97),
            classificationConfidence = found.confidence,
            owner = ObjectOwner.MINE,
            ownerConfidence = found.confidence,
        )
        return Placement(ObjectGeometry.dedupe(outsideBand + striker), scan)
    }

    /**
     * Every disc candidate the frame produced, accepted or rejected, with the stage that decided it.
     *
     * This is the record the acceptance run was missing: "1 disc detected, mine 0, opponent 0,
     * unknown 0" is only diagnosable if the candidates that were dropped are still named. Nothing here
     * changes what is detected - it observes the same clusters, markings and classifications the
     * pipeline already used.
     */
    private fun discCandidates(
        split: ObjectSplitter.Split,
        kept: List<ObjectSplitter.Cluster>,
        markingIndices: Set<Int>,
        analysis: PieceClassifier.Result,
        recovered: List<DetectedObject>,
        size: Int,
    ): List<DiscCandidate> {
        val records = ArrayList<DiscCandidate>(kept.size + split.rejected.size + 2)
        var id = 0

        // Components the splitter refused before any board test: size and disc-fill failures.
        split.rejected.forEach { rejected ->
            records.add(
                DiscCandidate(
                    id = id++,
                    center = BoardPoint(rejected.centerX / size, rejected.centerY / size),
                    radius = rejected.radiusPx / size,
                    area = rejected.area,
                    fill = rejected.fillRatio,
                    luminance = 0.0,
                    stage = CandidateStage.SPLIT,
                    type = null,
                    confidence = 0.0,
                    accepted = false,
                    reason = rejected.reason,
                ),
            )
        }

        // Which kept component became which classified piece. Markings are removed and the samples
        // re-indexed, so the chain back to the cluster goes through the pre-filter index.
        val originalOfKept = kept.indices.filterNot { markingIndices.contains(it) }
        val byKeptIndex = HashMap<Int, PieceClassifier.Classified>(analysis.pieces.size)
        analysis.pieces.forEach { piece ->
            val source = originalOfKept.getOrNull(piece.sample.index) ?: return@forEach
            byKeptIndex[source] = piece
        }

        val keptIndexOf = HashMap<ObjectSplitter.Cluster, Int>(kept.size)
        kept.forEachIndexed { index, cluster -> keptIndexOf[cluster] = index }

        split.clusters.forEach { cluster ->
            val center = BoardPoint(cluster.centerX / size, cluster.centerY / size)
            val radius = cluster.radiusPx / size
            val luminance = 0.114 * cluster.meanB + 0.587 * cluster.meanG + 0.299 * cluster.meanR
            val index = keptIndexOf[cluster]
            if (index == null) {
                val outside = !ObjectGeometry.insideBoard(center, radius * 0.5)
                records.add(
                    DiscCandidate(
                        id = id++,
                        center = center,
                        radius = radius,
                        area = cluster.area,
                        fill = cluster.fillRatio,
                        luminance = luminance,
                        stage = if (outside) CandidateStage.BOARD else CandidateStage.POCKET,
                        type = null,
                        confidence = 0.0,
                        accepted = false,
                        reason = if (outside) {
                            "centre is not on the playable board"
                        } else {
                            "inside a pocket"
                        },
                    ),
                )
                return@forEach
            }
            val piece = byKeptIndex[index]
            val marking = markingIndices.contains(index)
            records.add(
                DiscCandidate(
                    id = id++,
                    center = center,
                    radius = radius,
                    area = cluster.area,
                    fill = cluster.fillRatio,
                    luminance = luminance,
                    stage = if (marking) CandidateStage.MARKING else CandidateStage.CLASSIFIED,
                    type = piece?.type,
                    confidence = piece?.confidence ?: 0.0,
                    accepted = piece != null && !marking,
                    reason = when {
                        marking -> "board printing (colour group + 180-degree symmetry)"
                        piece == null -> "not classified this frame"
                        else -> ""
                    },
                ),
            )
        }

        // Components larger than any piece: never coins, only glow-recovery candidates.
        split.oversized.forEach { cluster ->
            val centerX = cluster.centerX / size
            val centerY = cluster.centerY / size
            val back = recovered.any { Math.abs(it.center.x - centerX) < 0.02 && Math.abs(it.center.y - centerY) < 0.02 }
            records.add(
                DiscCandidate(
                    id = id++,
                    center = BoardPoint(centerX, centerY),
                    radius = cluster.radiusPx / size,
                    area = cluster.area,
                    fill = cluster.fillRatio,
                    luminance = 0.114 * cluster.meanB + 0.587 * cluster.meanG + 0.299 * cluster.meanR,
                    stage = CandidateStage.OVERSIZED,
                    type = if (back) ObjectType.STRIKER else null,
                    confidence = 0.0,
                    accepted = back,
                    reason = if (back) "recovered as a glowing striker" else "larger than any piece",
                ),
            )
        }
        return records
    }

    /**
     * Turns glow-inflated components into strikers, or nothing.
     *
     * Only [StrikerGlowRecovery] decides whether an oversized component really contains a striker
     * disc; this function only refuses the positions that cannot be a piece at all (centres on the
     * playable boundary, or inside a pocket), exactly like the ordinary path above.
     */
    private fun recoverStrikers(
        oversized: List<ObjectSplitter.Cluster>,
        size: Int,
        bgr: ByteArray,
        board: BoardDetection,
        params: ObjectParams,
    ): List<DetectedObject> {
        if (oversized.isEmpty()) return emptyList()
        return toStrikers(StrikerGlowRecovery.recover(size, size, bgr, oversized, params), size, board, params)
    }

    /** Turns recovery candidates into objects, refusing positions that cannot be a piece at all. */
    private fun toStrikers(
        candidates: List<StrikerGlowRecovery.Recovered>,
        size: Int,
        board: BoardDetection,
        params: ObjectParams,
    ): List<DetectedObject> = candidates.mapNotNull { candidate ->
            val center = BoardPoint(candidate.centerX / size, candidate.centerY / size)
            val radius = candidate.radiusPx / size
            if (!ObjectGeometry.insideBoard(center, radius * 0.5)) return@mapNotNull null
            if (board.pockets.items.any { pocket -> pocket != null && pocketConflicts(center, pocket) }) {
                return@mapNotNull null
            }
            DetectedObject(
                id = 0,
                type = ObjectType.STRIKER,
                center = center,
                radius = radius,
                // A recovered disc was measured from its own dark core: the geometry is solid, the
                // only soft part is that the glow had to be separated from it.
                detectionConfidence = (0.75 + 0.2 * candidate.confidence).coerceAtMost(0.95),
                classificationConfidence = candidate.confidence,
                colourB = 0.0,
                colourG = 0.0,
                colourR = 0.0,
            )
    }

    /** Detection confidence for a disc: how completely the group fills the disc it claims to be. */
    private fun detectionConfidence(sample: PieceSample): Double =
        (0.35 + 0.65 * sample.fillRatio.coerceAtMost(1.0)).coerceIn(0.0, 1.0)

    /** True when the cluster's centre lies inside a detected pocket (or the pocket itself). */
    private fun inPocket(cluster: ObjectSplitter.Cluster, board: BoardDetection, warpSize: Int): Boolean {
        val center = BoardPoint(cluster.centerX / warpSize, cluster.centerY / warpSize)
        return board.pockets.items.any { pocket ->
            pocket != null && pocketConflicts(center, pocket)
        }
    }

    /**
     * A piece is "in the pocket" when it is inside 1.4x the pocket's radius of the pocket's centre.
     * A coin resting against a pocket is still outside that, which is intended: only the hole's own
     * disc is excluded, and a coin at the lip is a real board position.
     *
     * The corner false positive the first live session produced was **not** the hole: it was a disc
     * centred on the playable boundary itself (reported at `(1.00, 0.00)`), which the board-bounds test
     * in [detect] refuses. Widening this radius instead would have swallowed genuine coins at the lip.
     */
    internal fun pocketConflicts(center: BoardPoint, pocket: Pocket): Boolean {
        val dx = center.x - pocket.center.x
        val dy = center.y - pocket.center.y
        val limit = max(pocket.radius * 1.4, 0.03)
        return dx * dx + dy * dy <= limit * limit
    }

    /**
     * Warps the captured RGBA frame onto the board's playable square, exactly like the board preview.
     *
     * The board's quads are in **detection-image** pixels (the scaled gray image the board was found
     * in), while [rgba] is the full-resolution frame, so the quad is rescaled first. Without that the
     * warp would sample the wrong part of the frame whenever the capture is larger than the detection
     * image - which it always is.
     */
    private fun warpRgba(rgba: Mat, board: BoardDetection): Mat? {
        var sourcePoints: MatOfPoint2f? = null
        var targetPoints: MatOfPoint2f? = null
        var transform: Mat? = null
        try {
            val size = board.warpSize
            val playable = board.playable
            val scaleX = rgba.cols().toDouble() / board.detectionWidth
            val scaleY = rgba.rows().toDouble() / board.detectionHeight
            fun x(value: Double) = value * scaleX
            fun y(value: Double) = value * scaleY
            sourcePoints = MatOfPoint2f(
                Point(x(playable.topLeft.x), y(playable.topLeft.y)),
                Point(x(playable.topRight.x), y(playable.topRight.y)),
                Point(x(playable.bottomRight.x), y(playable.bottomRight.y)),
                Point(x(playable.bottomLeft.x), y(playable.bottomLeft.y)),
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
                rgba,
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

    private fun empty(size: Int, reference: PieceClassifier.CoinReference?, reason: String): Frame =
        Frame(
            objects = emptyList(),
            reference = reference,
            candidates = 0,
            maskRatio = 0.0,
            backgroundBgr = null,
            failure = reason,
        )

    /** One line per board state, printed by the processor when the object set changes. */
    fun describe(frame: Frame, board: BoardDetection, nanos: Long): String = String.format(
        Locale.ROOT,
        "objects: %d white=%d black=%d queen=%s striker=%s unknown=%d cand=%d mask=%.2f bg=(%.0f,%.0f,%.0f) t=%.1fms",
        frame.objects.size,
        frame.objects.count { it.type == ObjectType.WHITE_COIN },
        frame.objects.count { it.type == ObjectType.BLACK_COIN },
        frame.objects.firstOrNull { it.type == ObjectType.QUEEN }?.let { "%.2f".format(it.classificationConfidence) } ?: "none",
        frame.objects.firstOrNull { it.type == ObjectType.STRIKER }?.let { "%.2f".format(it.classificationConfidence) } ?: "none",
        frame.objects.count { it.type == ObjectType.UNKNOWN },
        frame.candidates,
        frame.maskRatio,
        frame.backgroundBgr?.first ?: 0.0,
        frame.backgroundBgr?.second ?: 0.0,
        frame.backgroundBgr?.third ?: 0.0,
        nanos / 1_000_000.0,
    )

    /** Radius of a piece in pixels of the rectified board, for the overlay. */
    fun radiusPx(object0: DetectedObject, board: BoardDetection): Double = object0.radius * board.warpSize
}
