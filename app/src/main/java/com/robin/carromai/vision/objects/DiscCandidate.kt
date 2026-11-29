package com.robin.carromai.vision.objects

import com.robin.carromai.vision.board.BoardPoint
import java.util.Locale

/** Which stage of the object pipeline a candidate came from. */
internal enum class CandidateStage {
    /** The splitter refused the component before any board test. */
    SPLIT,

    /** The component's centre is not a position on the playable board. */
    BOARD,

    /** The component sits inside a pocket. */
    POCKET,

    /** The board's own printed decoration, recognised by its colour and its symmetry. */
    MARKING,

    /** A component larger than any piece: offered to glow-aware striker recovery. */
    OVERSIZED,

    /** The classifier named it. */
    CLASSIFIED,
    ;

    fun label(): String = when (this) {
        SPLIT -> "split"
        BOARD -> "board"
        POCKET -> "pocket"
        MARKING -> "marking"
        OVERSIZED -> "oversized"
        CLASSIFIED -> "classified"
    }
}

/**
 * One disc candidate from one frame, accepted or rejected, with the reason.
 *
 * ### Why this exists
 * The acceptance defect was a panel reporting "1 disc detected, mine 0, opponent 0, unknown 0" while
 * several discs were visible. Nothing in the pipeline kept the *rejected* candidates, so there was no
 * way to tell "the coins were never segmented" apart from "they were segmented and thrown away as
 * too small / in a pocket / printed decoration". A candidate that is dropped is still evidence, and
 * this record carries it: where it was, how big, how round, how bright, what it was called, and the
 * exact stage that refused it.
 *
 * [luminance] is the measured piece brightness (0..255), which is what the BRIGHTER/DARKER mapping is
 * resolved against - so a diagnostic can show the group the classifier named *and* the number behind
 * it.
 */
internal data class DiscCandidate(
    val id: Int,
    val center: BoardPoint,
    val radius: Double,
    val area: Int,
    /** Area / (pi r^2): 1 for a clean disc, lower for a cut one. */
    val fill: Double,
    /** Mean perceptual brightness of the piece, 0..255. */
    val luminance: Double,
    val stage: CandidateStage,
    /** What the classifier called it, when it got that far. */
    val type: ObjectType?,
    val confidence: Double,
    val accepted: Boolean,
    val reason: String,
) {

    fun describe(): String = String.format(
        Locale.ROOT,
        "#%d (%.3f,%.3f) r=%.3f area=%d fill=%.2f L=%.0f %s type=%s conf=%.2f %s%s",
        id,
        center.x,
        center.y,
        radius,
        area,
        fill,
        luminance,
        stage.label(),
        type?.label() ?: "-",
        confidence,
        if (accepted) "accepted" else "rejected",
        if (reason.isEmpty()) "" else " ($reason)",
    )

    override fun toString(): String = describe()
}

/**
 * Counts the candidates of one frame by outcome, so the panel can say what happened to the discs the
 * frame held without printing every record.
 */
internal object CandidateSummary {

    /**
     * Every rejection reason group, not just the busiest few.
     *
     * The line used to print at most four groups, so a frame whose counts did not add up ("24 raw,
     * 3 accepted, 21 rejected" followed by reasons covering only 17) hid exactly the group that
     * explained the missing coins. The groups are few - the splitter and the stages below it produce
     * a handful of distinct reasons - and each one costs a few words, so all of them are shown.
     */
    fun line(candidates: List<DiscCandidate>): String {
        if (candidates.isEmpty()) return "candidates: none recorded"
        val accepted = candidates.count { it.accepted }
        val rejected = candidates.size - accepted
        val reasons = candidates
            .filterNot { it.accepted }
            .groupingBy { it.reason.ifEmpty { it.stage.label() } }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .joinToString(", ") { "${it.key} x${it.value}" }
        return String.format(
            Locale.ROOT,
            "candidates: %d raw, %d accepted, %d rejected%s",
            candidates.size,
            accepted,
            rejected,
            if (reasons.isEmpty()) "" else " [$reasons]",
        )
    }
}
