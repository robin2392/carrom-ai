package com.robin.carromai.vision.screen

import android.util.Log
import com.robin.carromai.vision.objects.DiscOwnership
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * What one user-triggered analysis produced, and **which frame** it describes.
 *
 * A result is the answer to exactly one request: [sequenceId] names the request, and
 * [frameTimestampNanos] is the timestamp of the captured frame the whole state was built from. The
 * panel prints both, so a displayed plan can always be traced to the frame it came from instead of
 * looking like a property of "now".
 */
internal class AnalysisResult(
    val game: GameState,
    /** `System.nanoTime()` when Analyze was tapped. */
    val requestedAtNanos: Long,
    /** `System.nanoTime()` when the frame was analysed. */
    val producedAtNanos: Long,
    /** Monotonic request id; 1 for the first tap after the process started. */
    val sequenceId: Long = 0L,
) {

    val readiness: ShotReadiness
        get() = game.readiness

    /** The captured frame's own timestamp: the authority for what this result describes. */
    val frameTimestampNanos: Long
        get() = game.frameTimestampNanos

    /** How long the request waited for its frame, in milliseconds. */
    val latencyMs: Double
        get() = (producedAtNanos - requestedAtNanos) / 1_000_000.0

    /** How old the analysed frame already was when the result was published. */
    val frameAgeMs: Double
        get() = ((producedAtNanos - frameTimestampNanos) / 1_000_000.0).coerceAtLeast(0.0)

    fun describe(): String = String.format(
        Locale.ROOT,
        "analyse#%d %s waited %.0fms frameAge %.0fms | %s",
        sequenceId,
        readiness.describe(),
        latencyMs,
        frameAgeMs,
        game.describe(),
    )
}

/**
 * The **Analyze** trigger: one tap, one captured frame, one answer.
 *
 * ### Request identity
 * Every tap takes the next [sequenceId] and records the frame deadline for *that* request. A frame
 * may only publish while its own request is still the pending one, so a superseded request can never
 * overwrite a newer result - the live acceptance run needed this: a panel showed numbers that
 * belonged to a different frame than the request it appeared to answer.
 *
 * ### One frame, both halves
 * The frame that answers the request is the frame the capture pipeline already holds: board geometry,
 * pieces, the HUD and the striker scan all come from that one buffer, in one pass, on the vision
 * thread. [AnalysisResult.frameTimestampNanos] is carried from that frame, and [publish] logs it.
 *
 * ### Threading
 * [request] comes from the UI thread; [offer] and [publish] run on the vision thread. A flag plus a
 * `StateFlow` keeps that safe without a lock: at most one result is kept, and it is replaced by the
 * next tap.
 */
internal object AnalyzeRequest {

    private const val TAG = "AnalyzeRequest"

    /**
     * Request identity lives in [AnalysisSequence]: sequence ids, the retry window and the rule that a
     * superseded request can never answer. This object only adapts it to Android logging and to the
     * `StateFlow` the panel collects.
     */
    private val sequence = AnalysisSequence()
    private val state = MutableStateFlow<AnalysisResult?>(null)

    /** Anyone may ask; the next readable frame answers, or the last one before the window closes. */
    fun request(): Long {
        val id = sequence.request()
        Log.i(TAG, "Analyse request #$id")
        return id
    }

    val isPending: Boolean
        get() = sequence.pending != AnalysisSequence.NONE

    /** The latest result, for the diagnostics card. Null until the first tap. */
    val result: StateFlow<AnalysisResult?>
        get() = state

    /**
     * Offers one fully analysed frame to a pending request.
     *
     * A readable frame answers immediately. An unreadable one is skipped while the retry window is
     * open, so a single tap is not wasted on a board that was still being fitted; when the window
     * closes, the next frame answers even if it is blocked, and the panel says exactly what was wrong.
     */
    internal fun offer(game: GameState) {
        val answer = sequence.answer(game.readiness.canPlan) ?: return
        publish(game, answer.requestedAtNanos, answer.sequenceId)
    }

    /** Publishes the frame that answered request [sequenceId]. */
    internal fun publish(game: GameState, requestedAtNanos: Long, sequenceId: Long = 0L) {
        val result = AnalysisResult(
            game = game,
            requestedAtNanos = requestedAtNanos,
            producedAtNanos = System.nanoTime(),
            sequenceId = sequenceId,
        )
        state.value = result
        Log.i(
            TAG,
            String.format(
                Locale.ROOT,
                "Analyse result #%d published: frame@%d age=%.0fms latency=%.0fms ready=%s discs=%d",
                sequenceId,
                result.frameTimestampNanos,
                result.frameAgeMs,
                result.latencyMs,
                game.readiness.canPlan,
                game.ownedDiscs.size,
            ),
        )
        // Who owns what, resolved per disc: the acceptance run's "best" plan was for the opponent's
        // coin, and this line is what makes that visible without a screenshot.
        Log.i(TAG, DiscOwnership.describe(game.ownedDiscs, game.playerColorMapping))

        // The evidence a blocked frame needs: what the striker scan saw, what became of every disc
        // candidate, and each disc's brightness group and resolved owner - all stamped with the same
        // request id and frame timestamp as the result above.
        val report = game.objects
        val striker = game.myStriker
        Log.i(
            TAG,
            String.format(
                Locale.ROOT,
                "Analyse discs #%d frame@%d: %s | striker=%s | consistent=%s",
                sequenceId,
                result.frameTimestampNanos,
                report?.candidateSummary ?: "no candidate record",
                striker?.let { String.format(Locale.ROOT, "(%.3f,%.3f) r=%.3f %s", it.center.x, it.center.y, it.radius, it.owner.label()) }
                    ?: ("missing: " + (report?.strikerFailure ?: "not scanned")),
                game.ownershipConsistent,
            ),
        )
        game.ownedDiscs.take(MAX_LOGGED_DISCS).forEach { disc ->
            Log.i(TAG, "disc #$sequenceId frame@${result.frameTimestampNanos} ${disc.describe()}")
        }
        // The candidates that never became discs: the record that makes "no coins" checkable.
        report?.discCandidates.orEmpty().filterNot { it.accepted }.take(MAX_LOGGED_REJECTS).forEach { candidate ->
            Log.i(TAG, "rejected #$sequenceId frame@${result.frameTimestampNanos} ${candidate.describe()}")
        }
    }

    /** Keeps one analysis's diagnostic log bounded; a full board is 20 discs. */
    private const val MAX_LOGGED_DISCS = 24

    /** Keeps the rejected-candidate log bounded on a frame the object stage found implausible. */
    private const val MAX_LOGGED_REJECTS = 8

    /** Forgets the pending request and the last result (a capture session ended). */
    fun clear() {
        sequence.clear()
        state.value = null
        Log.i(TAG, "Analysis state cleared (capture ended)")
    }
}
