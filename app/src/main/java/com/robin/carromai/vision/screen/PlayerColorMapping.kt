package com.robin.carromai.vision.screen

import com.robin.carromai.vision.objects.CoinAccent
import com.robin.carromai.vision.objects.CoinAccents
import com.robin.carromai.vision.objects.ObjectReport
import com.robin.carromai.vision.objects.ObjectType
import java.util.Locale

/**
 * Which of the board's two coin groups belongs to which player.
 *
 * ### The evidence: the HUD puck icon
 * The board layer splits the pieces into two groups **relative to each other**
 * (`ObjectType.WHITE_COIN` = the brighter group, `BLACK_COIN` = the darker one), which says nothing
 * about ownership. The game states ownership itself, in the small puck icon it draws beside each
 * player's score: on the captured builds one player's icon is a green/white puck and the other's is a
 * silver/red one. So ownership is established by *matching colours* - the icon's accent family against
 * each board group's accent family ([CoinAccents]) - which needs no names, no counter and no turn.
 *
 * What deliberately does not establish it: the score under a profile (match points), the count beside
 * it (coin balance), or whose turn it is (players alternate; their colours do not).
 *
 * Until both icons are read *and* the two board groups wear two different accents, the mapping stays
 * [UNKNOWN] and nothing is invented.
 *
 * ### What it must never do
 * - Never derive the mapping from whose turn it is. Players alternate turns; their colours do not
 *   change. A test pins this: a turn change with unchanged pieces leaves the mapping untouched.
 * - Never flip within a match. [PlayerColorMapping.retain] keeps the previous mapping unless the
 *   evidence source actually changed.
 */
internal enum class PuckColour {
    /** The brighter coin group on the board (green/white striped on the captured builds). */
    BRIGHTER_GROUP,

    /** The darker coin group on the board (red/yellow striped on the captured builds). */
    DARKER_GROUP,

    /** The queen. Never owned by a player. */
    QUEEN,

    /** Not established. */
    UNKNOWN,
    ;

    /** The other coin group, when this one is one of them. */
    val other: PuckColour
        get() = when (this) {
            BRIGHTER_GROUP -> DARKER_GROUP
            DARKER_GROUP -> BRIGHTER_GROUP
            QUEEN, UNKNOWN -> UNKNOWN
        }

    fun label(): String = when (this) {
        BRIGHTER_GROUP -> "brighter-group"
        DARKER_GROUP -> "darker-group"
        QUEEN -> "queen"
        UNKNOWN -> "unknown"
    }

    companion object {
        /** The model's name for a detected piece's side. */
        fun of(type: ObjectType): PuckColour = when (type) {
            ObjectType.WHITE_COIN -> BRIGHTER_GROUP
            ObjectType.BLACK_COIN -> DARKER_GROUP
            ObjectType.QUEEN -> QUEEN
            else -> UNKNOWN
        }
    }
}

/** Where a colour mapping came from, so an inherited mapping is never mistaken for a measured one. */
internal enum class MappingSource {
    /** No evidence: both sides are unknown. */
    NONE,

    /** Supplied by a caller that knows (a future account/settings binding). */
    EXPLICIT,

    /** Established by an observed game-state transition (a potted piece changing a count). */
    OBSERVED_TRANSITION,

    /** Established by matching the HUD puck icons to the board coin groups' accents. */
    HUD_ICON,

    /** Set by the player in the assistant panel; always wins over a reading. */
    MANUAL,

    /** Established by the player's own coin description or pinned visual samples. */
    PROFILE,
    ;

    fun label(): String = when (this) {
        NONE -> "none"
        EXPLICIT -> "explicit"
        OBSERVED_TRANSITION -> "observed"
        HUD_ICON -> "hud-icon"
        MANUAL -> "manual"
        PROFILE -> "profile"
    }
}

/** A stable, per-match answer to "whose coins are these". */
internal data class PlayerColorMapping(
    val userColour: PuckColour,
    val opponentColour: PuckColour,
    val source: MappingSource,
    val confidence: Double,
    val evidence: List<String>,
    /**
     * The player's written coin description and pinned samples.
     *
     * When it is configured, ownership is resolved **per disc** from each disc's measured palette
     * (see [com.robin.carromai.vision.objects.DiscOwnership]); the relative brighter/darker groups
     * are then only a fallback name for a disc the profile left UNKNOWN.
     */
    val profile: PlayerCoinProfile = PlayerCoinProfile(),
) {

    val established: Boolean
        get() = profile.configured ||
            (userColour != PuckColour.UNKNOWN && opponentColour != PuckColour.UNKNOWN)

    fun describe(): String = String.format(
        Locale.ROOT,
        "ownership: user=%s opponent=%s (%.2f, %s) %s",
        userColour.label(),
        opponentColour.label(),
        confidence,
        source.label(),
        profile.describe(),
    )

    companion object {

        /** The honest default: nothing established. */
        val UNKNOWN = PlayerColorMapping(
            userColour = PuckColour.UNKNOWN,
            opponentColour = PuckColour.UNKNOWN,
            source = MappingSource.NONE,
            confidence = 0.0,
            evidence = listOf("no HUD puck icon read yet"),
        )

        /**
         * Builds the mapping from this frame's board.
         *
         * Both groups being present is *not* enough: it says the board has two sides, not whose they
         * are. The result is therefore [UNKNOWN] whenever [source] is [MappingSource.NONE], and the
         * evidence records what was seen so a later milestone can act on it.
         */
        fun derive(
            objects: ObjectReport?,
            source: MappingSource = MappingSource.NONE,
            explicitUser: PuckColour = PuckColour.UNKNOWN,
            explicitOpponent: PuckColour = PuckColour.UNKNOWN,
            userPuck: PuckAccent = PuckAccent.UNKNOWN,
            opponentPuck: PuckAccent = PuckAccent.UNKNOWN,
            accents: CoinAccents? = null,
            manualUser: PuckColour = PuckColour.UNKNOWN,
            manualOpponent: PuckColour = PuckColour.UNKNOWN,
            profile: PlayerCoinProfile = PlayerCoinProfile(),
        ): PlayerColorMapping {
            val evidence = ArrayList<String>(4).apply { addAll(evidenceFor(objects)) }

            // 1. The player's own coin profile: written descriptions and pinned visual samples outrank
            //    every measurement. Ownership is then decided per disc from its measured palette.
            if (profile.configured) {
                evidence.add(profile.describe())
                evidence.addAll(profile.validation)
                return PlayerColorMapping(
                    userColour = PuckColour.UNKNOWN,
                    opponentColour = PuckColour.UNKNOWN,
                    source = MappingSource.PROFILE,
                    confidence = when {
                        profile.calibrated -> 0.90
                        profile.mySamples.isNotEmpty() || profile.opponentSamples.isNotEmpty() -> 0.80
                        else -> 0.70
                    },
                    evidence = evidence,
                    profile = profile,
                )
            }

            // 2. A manual setting is the player's own answer, so it is used instead of any reading.
            fromManual(manualUser, manualOpponent, evidence)?.let { return it }

            if (source != MappingSource.NONE && explicitUser != PuckColour.UNKNOWN && explicitOpponent != PuckColour.UNKNOWN) {
                return PlayerColorMapping(explicitUser, explicitOpponent, source, if (source == MappingSource.EXPLICIT) 0.9 else 0.7, evidence)
            }

            evidence.add("puck icons: user=${userPuck.label()} opponent=${opponentPuck.label()}")
            fromIcons(userPuck, opponentPuck, accents, evidence)?.let { return it }

            return PlayerColorMapping(
                userColour = PuckColour.UNKNOWN,
                opponentColour = PuckColour.UNKNOWN,
                source = MappingSource.NONE,
                confidence = 0.0,
                evidence = evidence,
            )
        }

        /**
         * The player's configured colours, or null when they have not configured any.
         *
         * Naming one side names both, because a board has exactly two coin groups. Naming the *same*
         * group twice is a contradiction, and it is reported as unknown rather than silently resolved
         * by the HUD: the player has said something impossible, so nothing should be invented on top.
         */
        private fun fromManual(
            user: PuckColour,
            opponent: PuckColour,
            evidence: MutableList<String>,
        ): PlayerColorMapping? {
            if (user == PuckColour.UNKNOWN && opponent == PuckColour.UNKNOWN) return null
            if (user != PuckColour.UNKNOWN && opponent != PuckColour.UNKNOWN && user == opponent) {
                evidence.add("manual colours name the same group ($user)")
                return PlayerColorMapping(PuckColour.UNKNOWN, PuckColour.UNKNOWN, MappingSource.MANUAL, 0.0, evidence)
            }
            val userGroup = if (user != PuckColour.UNKNOWN) user else opponent.other
            val opponentGroup = if (opponent != PuckColour.UNKNOWN) opponent else user.other
            if (userGroup == PuckColour.UNKNOWN || opponentGroup == PuckColour.UNKNOWN) {
                evidence.add("manual colours are not a coin group")
                return null
            }
            evidence.add("manual: user=${userGroup.label()} opponent=${opponentGroup.label()}")
            return PlayerColorMapping(
                userColour = userGroup,
                opponentColour = opponentGroup,
                source = MappingSource.MANUAL,
                confidence = if (user != PuckColour.UNKNOWN && opponent != PuckColour.UNKNOWN) 0.95 else 0.85,
                evidence = evidence,
            )
        }

        /**
         * Matches the two icons to the two board groups, or explains why it cannot.
         *
         * Both icons must be readable and different, the board must show two groups wearing two
         * different accents, and each icon's accent must name exactly one of them. Anything less is
         * `UNKNOWN`: two icons of the same colour prove nothing, and one green group with two green
         * icons proves nothing either.
         */
        private fun fromIcons(
            userPuck: PuckAccent,
            opponentPuck: PuckAccent,
            accents: CoinAccents?,
            evidence: MutableList<String>,
        ): PlayerColorMapping? {
            if (userPuck == PuckAccent.UNKNOWN || opponentPuck == PuckAccent.UNKNOWN) {
                evidence.add("both puck icons are needed to name a side")
                return null
            }
            if (userPuck == opponentPuck) {
                evidence.add("both icons show ${userPuck.label()}: they cannot tell the players apart")
                return null
            }
            if (accents == null || !accents.distinguishable) {
                evidence.add(accents?.describe() ?: "board coin accents: not measured")
                evidence.add("the icons cannot be matched to a coin group this frame")
                return null
            }
            evidence.add(accents.describe())

            val userGroup = groupOf(userPuck, accents)
            val opponentGroup = groupOf(opponentPuck, accents)
            if (userGroup == null || opponentGroup == null || userGroup == opponentGroup) {
                evidence.add("the icon colours do not name two different board groups")
                return null
            }
            return PlayerColorMapping(
                userColour = userGroup,
                opponentColour = opponentGroup,
                source = MappingSource.HUD_ICON,
                // Two independent measurements (icon + board) must agree; neither is pixel-exact.
                confidence = 0.80,
                evidence = evidence,
            )
        }

        /** The board group wearing [accent], or null when neither group does. */
        private fun groupOf(accent: PuckAccent, accents: CoinAccents): PuckColour? = when (accent) {
            PuckAccent.GREEN -> when {
                accents.brighter == CoinAccent.GREEN -> PuckColour.BRIGHTER_GROUP
                accents.darker == CoinAccent.GREEN -> PuckColour.DARKER_GROUP
                else -> null
            }
            PuckAccent.RED -> when {
                accents.brighter == CoinAccent.RED -> PuckColour.BRIGHTER_GROUP
                accents.darker == CoinAccent.RED -> PuckColour.DARKER_GROUP
                else -> null
            }
            PuckAccent.UNKNOWN -> null
        }

        /** Keeps a mapping through a frame that has no better evidence, so it cannot flap. */
        fun retain(previous: PlayerColorMapping?, fresh: PlayerColorMapping): PlayerColorMapping {
            if (fresh.established) return fresh
            val held = previous ?: return fresh
            return if (held.established) held else fresh
        }

        /** What the board shows, in the terms that establish ownership. */
        private fun evidenceFor(objects: ObjectReport?): List<String> {
            if (objects == null) return listOf("no board: coin groups not observed")
            val bright = objects.whiteCount
            val dark = objects.blackCount
            val lines = ArrayList<String>(2)
            lines.add("on board: $bright brighter-group, $dark darker-group")
            if (bright == 0 || dark == 0) lines.add("only one group visible: one accent cannot be matched")
            return lines
        }
    }
}
