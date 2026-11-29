package com.robin.carromai.vision.objects

import com.robin.carromai.vision.board.BoardReport
import com.robin.carromai.vision.board.BoardState
import java.util.Locale

/** What the object stage knows about the board right now. */
internal enum class ObjectStatus {
    /** No stable board, so there is nowhere to look for coins. */
    NO_BOARD,

    /** The board is still being acquired; any object list would be premature. */
    BOARD_UNSTABLE,

    /** Objects were detected on a stable board. */
    READY,

    /** A stable board, but nothing that looks like a piece is on it (for example a menu overlay). */
    EMPTY,

    /** The object stage itself failed; see [ObjectReport.reason]. */
    FAILED,

    /**
     * A board was found, but what is on it is impossible for a carrom board in play: far too many
     * pieces, or most of the surface covered. Typically "the board" is artwork - a splash screen or a
     * menu - and the honest answer is that this frame says nothing about a game.
     */
    INCOMPLETE,
}

/**
 * One frame's object detection result, already in board coordinates.
 *
 * Counts are derived from the detected objects, never from an expected arrangement: there is no
 * assumption anywhere that a carrom board holds 18 coins. A board with 3 coins reports 3.
 */
internal class ObjectReport(
    val status: ObjectStatus,
    val objects: List<DetectedObject>,
    /** The single queen, when one was identified. */
    val queen: DetectedObject?,
    /** The single striker, when one was identified. */
    val striker: DetectedObject?,
    /** Objects whose colour did not clearly belong to either side. */
    val unknown: List<DetectedObject>,
    /** Coin sides this frame established, carried to the next frame so small boards still classify. */
    val reference: PieceClassifier.CoinReference?,
    val candidateCount: Int,
    val maskRatio: Double,
    val detectNanos: Long,
    val reason: String? = null,
    /** The striker standing on the player's (bottom) baseline, when ownership was established. */
    val myStriker: DetectedObject? = null,
    /** The striker standing on the opponent's (top) baseline, when ownership was established. */
    val opponentStriker: DetectedObject? = null,
    /** Discs identified as the board's own printed decoration and excluded from the pieces. */
    val markings: Int = 0,
    /** Which game mode this state is interpreted under; unknown until something establishes it. */
    val mode: GameMode = GameMode.UNKNOWN,
    /** Components too large for a piece that were offered to glow-aware striker recovery. */
    val glowCandidates: Int = 0,
    /** Radius of the largest such component, as a fraction of the board side. */
    val glowMaxRadius: Double = 0.0,
    /** Centre of the largest such component, in board units. */
    val glowMaxX: Double = 0.0,
    val glowMaxY: Double = 0.0,
    /**
     * The bottom-baseline striker scan: what it searched, and what it refused.
     *
     * [myStriker] is filled from this scan's result, so a "no striker" frame shows why: the band it
     * looked in and the candidates it rejected.
     */
    val baselineNotes: List<String> = emptyList(),
    val baselineCandidates: Int = 0,
    /** The baseline scan's per-candidate verdicts (centre, radius, fill, why it was refused). */
    val strikerCandidates: List<BaselineStriker.Candidate> = emptyList(),
    /**
     * Every disc candidate this frame produced, accepted or rejected, with the stage that decided it.
     *
     * `candidateCount` is how many components reached the piece tests; this list keeps the ones that
     * were dropped on the way, so "no coins" and "coins segmented then refused" cannot look alike.
     */
    val discCandidates: List<DiscCandidate> = emptyList(),
    /** The accent each coin group wears, measured from this frame's warp (see [CoinAccents]). */
    val accents: CoinAccents = CoinAccents.NONE,
    /** Components past even the glow ceiling (diagnostics only). */
    val tooBig: Int = 0,
    val tooBigMaxRadius: Double = 0.0,
    val tooBigMaxX: Double = 0.0,
    val tooBigMaxY: Double = 0.0,
    /**
     * Discs the object stage actually found on an [ObjectStatus.INCOMPLETE] frame, kept for diagnosis.
     *
     * [objects] stays empty so the rest of the app treats the frame as unusable, but "5 discs were
     * seen on a board the pipeline refused" and "no discs were seen" are different answers, and the
     * acceptance run showed the second being reported for the first.
     */
    val partial: List<DetectedObject> = emptyList(),
) {

    /** Whose striker the detected striker is, or [ObjectOwner.NONE] when there is no striker. */
    val strikerOwner: ObjectOwner
        get() = striker?.owner ?: ObjectOwner.NONE

    val whiteCount: Int
        get() = objects.count { it.type == ObjectType.WHITE_COIN }

    val blackCount: Int
        get() = objects.count { it.type == ObjectType.BLACK_COIN }

    val unknownCount: Int
        get() = unknown.size

    val confirmedCount: Int
        get() = objects.count { it.track == TrackState.CONFIRMED }

    /**
     * Overall confidence: the mean of every object's detection x classification confidence, 0 when
     * there is nothing to report. It deliberately stays low when the pieces are ambiguous, even if
     * the board itself is perfect - the two confidences answer different questions.
     */
    val confidence: Double
        get() {
            if (objects.isEmpty()) return 0.0
            val sum = objects.sumOf { it.detectionConfidence * it.classificationConfidence }
            return sum / objects.size
        }

    /** True when the queen is somewhere on the board. */
    val queenFound: Boolean
        get() = queen != null

    /** True when the striker is somewhere on the board. */
    val strikerFound: Boolean
        get() = striker != null

    /**
     * Why the user's striker is missing, in the scan's own words.
     *
     * Null when a striker was found. The panel prints this instead of a bare "striker not found": a
     * refusal is only useful if it says which discs the baseline band saw and which test refused them.
     */
    val strikerFailure: String?
        get() {
            if (myStriker != null) return null
            val records = strikerCandidates
            if (records.isEmpty()) {
                return baselineNotes.lastOrNull() ?: "striker not scanned this frame"
            }
            return records.joinToString("; ") { it.describe() }
        }

    /** What happened to the frame's disc candidates, for the panel and the log. */
    val candidateSummary: String
        get() = CandidateSummary.line(discCandidates)

    fun describe(): String {
        if (status != ObjectStatus.READY && status != ObjectStatus.EMPTY) {
            return "objects: %s%s".format(
                Locale.ROOT,
                status.name.lowercase(Locale.ROOT),
                reason?.let { " ($it)" } ?: "",
            )
        }
        return buildString {
            append(
                String.format(
                    Locale.ROOT,
                    "objects: %d total (white=%d black=%d queen=%s striker=%s%s unknown=%d marks=%d glow=%d/max%.3f huge=%d",
                    objects.size,
                    whiteCount,
                    blackCount,
                    queen?.let { String.format(Locale.ROOT, "(%.2f,%.2f)", it.center.x, it.center.y) } ?: "none",
                    striker?.let { String.format(Locale.ROOT, "(%.2f,%.2f) r=%.3f", it.center.x, it.center.y, it.radius) } ?: "none",
                    if (striker != null) " [" + strikerOwner.label() + "]" else "",
                    unknownCount,
                    markings,
                    glowCandidates,
                    glowMaxRadius,
                    tooBig,
                ),
            )
            append(" ").append(accents.describe())
            if (baselineNotes.isNotEmpty()) append(" baseline: ").append(baselineNotes.joinToString("; "))
            if (discCandidates.isNotEmpty()) append(" ").append(candidateSummary)
            append(
                String.format(
                    Locale.ROOT,
                    " mode=%s conf=%.2f t=%.1fms)",
                    mode.label(),
                    confidence,
                    detectNanos / 1_000_000.0,
                ),
            )
            append(" ")
            append(objects.joinToString(" ") { String.format(Locale.ROOT, "%s(%.2f,%.2f)", it.type.label(), it.center.x, it.center.y) })
        }
    }

    override fun toString(): String = describe()
}

/**
 * The whole board state for one frame: the board it was measured on and the objects standing on it.
 *
 * This is the compact structure a later milestone consumes. It never contains a `Mat` or a `Bitmap`,
 * so it can be logged, stored or handed to another thread without a lifetime question.
 */
internal class MatchState(
    val board: BoardReport?,
    val objects: ObjectReport?,
    /** Board + object detection time for this frame, in nanoseconds. */
    val totalNanos: Long,
    /** The game mode this state is interpreted under; [GameMode.UNKNOWN] until established. */
    val mode: GameMode = objects?.mode ?: GameMode.UNKNOWN,
) {

    /** True when there is a stable board *and* a usable object list. */
    val isReadyForAnalysis: Boolean
        get() = board?.state == BoardState.STABLE &&
            (objects?.status == ObjectStatus.READY || objects?.status == ObjectStatus.EMPTY)

    fun describe(): String = buildString {
        append(board?.let { "board ${it.state.name.lowercase(Locale.ROOT)} conf=${"%.2f".format(it.confidence)}" } ?: "board none")
        append(" | ")
        append(objects?.describe() ?: "objects: skipped")
        append(" | ")
        append("%.1fms".format(totalNanos / 1_000_000.0))
    }

    override fun toString(): String = describe()
}
