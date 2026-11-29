package com.robin.carromai.vision.screen

import java.util.Locale

/** The two places a player's profile can be on a Carrom Pool screen. */
internal enum class PlayerSlot {
    TOP_LEFT,
    TOP_RIGHT,
    ;

    val other: PlayerSlot
        get() = if (this == TOP_LEFT) TOP_RIGHT else TOP_LEFT

    fun label(): String = if (this == TOP_LEFT) "top-left" else "top-right"
}

/**
 * One player's HUD as this frame measured it.
 *
 * [highlighted] is a **screen** fact ("this profile plate looks gold-highlighted"), not an
 * ownership fact: which slot is *the user* is decided by [UserSlotResolver], and which player is
 * *active* by [TurnDetector]. Keeping the three apart is what stops a gold plate from silently
 * becoming "it is my turn".
 */
internal data class PlayerHud(
    val slot: PlayerSlot,
    val plate: ScreenRect,
    val goldShare: Double,
    val brightShare: Double,
    val highlighted: Boolean,
    val highlightConfidence: Double,
    /**
     * This player's **puck icon**: the game's own statement of which coin side they own.
     *
     * This, not the turn, is what links a board coin group to a player (see [PlayerColorMapping]).
     * It is part of the HUD reading because it sits in the same plate.
     */
    val puck: PuckIconReading = PuckIconReading.UNKNOWN,
) {
    fun describe(): String = String.format(
        Locale.ROOT,
        "%s plate=%s gold=%.1f%% bright=%.1f%% %s(%.2f) %s",
        slot.label(),
        plate.describe(),
        goldShare * 100,
        brightShare * 100,
        if (highlighted) "HIGHLIGHTED" else "plain",
        highlightConfidence,
        puck.describe(),
    )
}

/** Whose turn the HUD says it is. [UNKNOWN] is a first-class answer. */
internal enum class ActiveTurn {
    USER,
    OPPONENT,
    UNKNOWN,
    ;

    fun label(): String = when (this) {
        USER -> "USER"
        OPPONENT -> "OPPONENT"
        UNKNOWN -> "UNKNOWN"
    }
}

/**
 * What the turn banner says, as far as the pixels support it.
 *
 * The banner is drawn text, and this milestone deliberately does **not** read text: no OCR runs on
 * any frame. What is measured is whether a line of white ink is present in the banner band
 * ([LINE_PRESENT]) and whether the band is empty. [YOUR_TURN] and [OPPONENT_TURN] exist so a future
 * reader (or a test, or a caller that already knows) can supply a real reading and have it combined
 * with the other evidence by the same rules; the production probe never invents one.
 */
internal enum class TurnTextSignal {
    /** A text line is in the banner band, but what it says is not known. */
    LINE_PRESENT,

    /** Nothing readable in the banner band. */
    NONE,

    /** A reader that knows the string reports the user's turn. */
    YOUR_TURN,

    /** A reader that knows the string reports the opponent's turn. */
    OPPONENT_TURN,
    ;

    val isReading: Boolean
        get() = this == YOUR_TURN || this == OPPONENT_TURN

    fun label(): String = when (this) {
        LINE_PRESENT -> "line"
        NONE -> "none"
        YOUR_TURN -> "your-turn"
        OPPONENT_TURN -> "opponent-turn"
    }
}

/** How the slider looked this frame: the one HUD element that is only live while the player may shoot. */
internal data class SliderHud(
    val rect: ScreenRect,
    val brightShare: Double,
    val live: Boolean,
    val confidence: Double,
) {
    fun describe(): String = String.format(
        Locale.ROOT,
        "slider bright=%.1f%% %s(%.2f)",
        brightShare * 100,
        if (live) "LIVE" else "dim",
        confidence,
    )
}

/**
 * The turn verdict, with the evidence that produced it.
 *
 * [confidence] is the confidence of the *chosen* answer; for [ActiveTurn.UNKNOWN] it is how strongly
 * the evidence says "cannot tell" (0 when the signals simply contradict each other, higher when
 * nothing usable was found at all).
 */
internal data class TurnDecision(
    val turn: ActiveTurn,
    val confidence: Double,
    val evidence: List<String>,
) {
    fun describe(): String = String.format(
        Locale.ROOT,
        "turn %s (%.2f) [%s]",
        turn.label(),
        confidence,
        evidence.joinToString("; "),
    )
}

/**
 * Decides whose turn it is from the HUD, and refuses to guess.
 *
 * ### Signals, in the order they are trusted
 * 1. **Profile highlight.** Exactly one plate carrying the game's gold highlight is strong evidence
 *    for that slot. Both highlighted, or neither, is not evidence for anything.
 * 2. **Turn banner text.** Only used when it is an actual reading ([TurnTextSignal.isReading]).
 *    A line merely being present is recorded but does not choose a player - both players' turn
 *    messages appear in the same place.
 * 3. **Slider state.** The striker slider is only live while the player may shoot, so a live slider
 *    is a (weaker) signal for the user. A dim slider is deliberately *not* a signal for the
 *    opponent: the captured builds paint the track just as bright during the opponent's turn.
 *
 * ### What it refuses
 * - **Never the striker glow.** A glowing striker follows the active player, but the same glow is
 *   what makes the striker hard to detect, so it is exactly the wrong thing to build ownership on.
 * - **Never a tie-break.** Two signals that disagree produce [ActiveTurn.UNKNOWN], not the louder
 *   one. The confidence of a disagreement is low on purpose.
 *
 * Pure Kotlin and unit-tested in `TurnDetectionTest`.
 */
internal object TurnDetector {

    /**
     * @param topLeft / [topRight] this frame's plate measurements.
     * @param turnText what the banner probe found (presence only in production).
     * @param slider the slider measurement.
     * @param userSlot which slot the user occupies, so "top-left is gold" can become "USER".
     */
    fun decide(
        topLeft: PlayerHud,
        topRight: PlayerHud,
        turnText: TurnTextSignal,
        slider: SliderHud,
        userSlot: PlayerSlot,
    ): TurnDecision {
        val evidence = ArrayList<String>(4)

        val highlightedSlot = when {
            topLeft.highlighted && !topRight.highlighted -> topLeft.slot
            topRight.highlighted && !topLeft.highlighted -> topRight.slot
            else -> null
        }
        if (topLeft.highlighted && topRight.highlighted) {
            evidence.add("both profiles highlighted")
        } else if (!topLeft.highlighted && !topRight.highlighted) {
            evidence.add("no profile highlighted")
        } else {
            evidence.add("profile ${highlightedSlot?.label()} highlighted")
        }

        var highlightTurn = ActiveTurn.UNKNOWN
        var highlightConfidence = 0.0
        if (highlightedSlot != null) {
            highlightTurn = if (highlightedSlot == userSlot) ActiveTurn.USER else ActiveTurn.OPPONENT
            val other = if (highlightedSlot == PlayerSlot.TOP_LEFT) topRight else topLeft
            val self = if (highlightedSlot == PlayerSlot.TOP_LEFT) topLeft else topRight
            // Confidence grows with how clearly one plate beats the other.
            val gap = (self.goldShare - other.goldShare).coerceAtLeast(0.0)
            highlightConfidence = (0.55 + 4.0 * gap).coerceIn(0.55, 0.95)
        }

        var textTurn = ActiveTurn.UNKNOWN
        var textConfidence = 0.0
        when (turnText) {
            TurnTextSignal.YOUR_TURN -> {
                textTurn = ActiveTurn.USER
                textConfidence = 0.80
            }
            TurnTextSignal.OPPONENT_TURN -> {
                textTurn = ActiveTurn.OPPONENT
                textConfidence = 0.80
            }
            TurnTextSignal.LINE_PRESENT -> evidence.add("banner line present (unread)")
            TurnTextSignal.NONE -> Unit
        }

        // One-sided on purpose: a live slider is evidence for the user, but a dim one is *not*
        // evidence for the opponent. On the captured builds the track reads equally bright during
        // the opponent's turn (the game keeps it painted), so treating "dim" as an opponent turn
        // would manufacture conflicts out of a signal that does not actually carry that meaning.
        val sliderTurn = if (slider.live) ActiveTurn.USER else ActiveTurn.UNKNOWN
        if (sliderTurn != ActiveTurn.UNKNOWN) {
            evidence.add("slider live (%.2f)".format(Locale.ROOT, slider.confidence))
        }

        // Agreement: the strongest signal wins, and agreement raises confidence.
        val primary = when {
            highlightTurn != ActiveTurn.UNKNOWN -> highlightTurn to highlightConfidence
            textTurn != ActiveTurn.UNKNOWN -> textTurn to textConfidence
            else -> ActiveTurn.UNKNOWN to 0.0
        }
        if (primary.first == ActiveTurn.UNKNOWN) {
            if (sliderTurn == ActiveTurn.UNKNOWN) {
                return TurnDecision(ActiveTurn.UNKNOWN, 0.4, evidence + "no usable HUD evidence")
            }
            evidence.add("slider only")
            return TurnDecision(sliderTurn, (slider.confidence * 0.5).coerceIn(0.15, 0.5), evidence)
        }

        // A reading that contradicts the highlight is a conflict, not a preference.
        if (textTurn != ActiveTurn.UNKNOWN && highlightTurn != ActiveTurn.UNKNOWN && textTurn != highlightTurn) {
            evidence.add("CONFLICT: banner says ${textTurn.label()}, highlight says ${highlightTurn.label()}")
            return TurnDecision(ActiveTurn.UNKNOWN, 0.1, evidence)
        }
        if (sliderTurn != ActiveTurn.UNKNOWN && sliderTurn != primary.first) {
            evidence.add("CONFLICT: slider says ${sliderTurn.label()}, HUD says ${primary.first.label()}")
            return TurnDecision(ActiveTurn.UNKNOWN, 0.1, evidence)
        }

        var confidence = primary.second
        if (textTurn == primary.first) confidence = (confidence + 0.15).coerceAtMost(0.98)
        if (sliderTurn == primary.first) confidence = (confidence + 0.10).coerceAtMost(0.98)
        return TurnDecision(primary.first, confidence, evidence)
    }
}

/**
 * Which screen slot is the user.
 *
 * ### The evidence
 * Carrom Pool draws the local player on the **left** and the opponent on the right in every
 * screenshot this project holds - two supplied reference captures and the nine captured frames of
 * the M4.3 live session (the left plate is always the account playing, the right one is the matched
 * opponent, which changed between matches while the left did not). That is a layout convention of
 * the game, not a fact derived from pixels, and it is reported as such
 * ([UserSlotSource.LAYOUT_CONVENTION]) with a confidence below 1 rather than presented as proof.
 *
 * Nothing in the image can establish it on its own without reading a name or an account id, which
 * this milestone does not do. A caller that knows better (a future account binding) can pass an
 * explicit slot and the source becomes [UserSlotSource.EXPLICIT].
 */
internal enum class UserSlotSource {
    LAYOUT_CONVENTION,
    EXPLICIT,
    ;

    fun label(): String = if (this == EXPLICIT) "explicit" else "layout-convention"
}

internal object UserSlotResolver {

    /** The slot Carrom Pool draws the local player in. */
    val CONVENTION_SLOT: PlayerSlot = PlayerSlot.TOP_LEFT

    /** How much the layout convention is trusted on its own. */
    const val CONVENTION_CONFIDENCE = 0.75

    fun resolve(explicit: PlayerSlot? = null): Pair<PlayerSlot, UserSlotSource> =
        if (explicit != null) explicit to UserSlotSource.EXPLICIT else CONVENTION_SLOT to UserSlotSource.LAYOUT_CONVENTION
}
