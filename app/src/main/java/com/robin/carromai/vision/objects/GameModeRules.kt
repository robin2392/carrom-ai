package com.robin.carromai.vision.objects

/**
 * What each supported game mode is allowed to look like, and how a board is checked against it.
 *
 * ### Only one mode is measured
 * Every number below for [GameMode.CARROM] comes from real Carrom Pool frames (a full opening board
 * of 19 coins plus the queen, thinning to 2 coins), and [ModeExpectation.validated] says so. The other
 * two modes - Disc Pool and Freestyle - are **modelled but unvalidated**: they have never been
 * captured, so their expectations are permissive and [expectation] marks them
 * `validated = false`. A validator that pretended to know their object counts would be inventing
 * rules the game may not have.
 *
 * ### No mode is inferred from pixels
 * Nothing here guesses a mode. [GameMode.UNKNOWN] is the default everywhere because a wrong mode
 * changes the rules a later milestone applies (how many coins are expected, whether a queen exists,
 * how sides are scored), and a silent misclassification is worse than "we do not know yet".
 *
 * Pure Kotlin, unit-tested in `GameModeTest`.
 */
internal object GameModeRules {

    /**
     * The object layout a mode permits.
     *
     * [maxCoins] counts **coin-like pieces only**: the queen is separate, and the strikers are never
     * coins. [queenExpected] is `null` when the mode's queen rule is not established - not `false`,
     * which would assert that the mode has no queen.
     */
    data class ModeExpectation(
        val mode: GameMode,
        val maxCoins: Int,
        val sides: Int,
        val queenExpected: Boolean?,
        val validated: Boolean,
        val note: String,
    )

    /** How a board state stands against its mode's expectations. */
    enum class ModeCheck {
        /** Consistent with the mode's measured layout. */
        CONSISTENT,

        /** The board cannot belong to that mode (too many coins, a third side, and so on). */
        INCONSISTENT,

        /** The mode itself is unknown or unvalidated: nothing can be concluded. */
        UNCHECKED,
    }

    /** The expectation for [mode]. Unvalidated modes are permissive and say so. */
    fun expectation(mode: GameMode): ModeExpectation = when (mode) {
        GameMode.CARROM -> ModeExpectation(
            mode = mode,
            // 9 white + 9 black, plus the one spare the game can show during a shot.
            maxCoins = 19,
            sides = 2,
            queenExpected = null,
            validated = true,
            note = "measured: 19 coins, two sides, one queen, one striker per side",
        )
        GameMode.DISC_POOL -> ModeExpectation(
            mode = mode,
            maxCoins = 19,
            sides = 2,
            queenExpected = null,
            validated = false,
            note = "not captured on a device; layout assumed to follow carrom",
        )
        GameMode.FREESTYLE -> ModeExpectation(
            mode = mode,
            maxCoins = 19,
            sides = 2,
            queenExpected = null,
            validated = false,
            note = "not captured on a device; house rules may change counts",
        )
        GameMode.UNKNOWN -> ModeExpectation(
            mode = mode,
            maxCoins = 19,
            sides = 2,
            queenExpected = null,
            validated = false,
            note = "mode not established; no layout claim is made",
        )
    }

    /**
     * Checks [report] against [mode].
     *
     * An unknown or unvalidated mode is [ModeCheck.UNCHECKED]: the detector still reports what it saw,
     * it just does not pretend to judge it against rules nobody has verified.
     */
    fun check(mode: GameMode, report: ObjectReport): ModeCheck {
        val expectation = expectation(mode)
        if (!expectation.validated || mode == GameMode.UNKNOWN) return ModeCheck.UNCHECKED
        // +2 covers the two strikers, which are never coins.
        if (report.objects.size > expectation.maxCoins + 2) return ModeCheck.INCONSISTENT
        if (report.whiteCount + report.blackCount > expectation.maxCoins) return ModeCheck.INCONSISTENT
        return ModeCheck.CONSISTENT
    }
}
