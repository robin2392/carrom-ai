package com.robin.carromai.vision.objects

import com.robin.carromai.vision.board.BoardPoint
import com.robin.carromai.vision.screen.MappingSource
import com.robin.carromai.vision.screen.PlayerColorMapping
import com.robin.carromai.vision.screen.PuckColour
import java.util.Locale

/**
 * Who a detected disc belongs to, **resolved for that disc**.
 *
 * This is deliberately not a screen-level answer. `PlayerColorMapping` says which colour group is the
 * user's; [DiscOwner] says who *this disc* is. Everything downstream - the panel's counts, the
 * planner's target priority, the plan's labels - reads the same per-disc answer, which is what stops
 * an opponent's coin from being presented as the user's target.
 */
internal enum class DiscOwner {
    MINE,
    OPPONENT,

    /** The queen is nobody's coin. */
    QUEEN,

    /** A disc the frame saw but whose owner could not be established. */
    UNKNOWN,
    ;

    fun label(): String = when (this) {
        MINE -> "mine"
        OPPONENT -> "opponent"
        QUEEN -> "queen"
        UNKNOWN -> "unknown"
    }
}

/**
 * One detected disc with its ownership resolved, keeping the vision result it came from.
 *
 * [type] and [group] are the *vision* facts (relative colour groups); [owner] is the resolved one.
 * Both are kept so a later diagnosis can tell "the classifier said black" apart from "we decided this
 * black disc is the opponent's".
 */
internal data class OwnedDisc(
    val id: Int,
    val type: ObjectType,
    /** The relative colour group the classifier named, or null for the queen/striker. */
    val group: PuckColour?,
    val owner: DiscOwner,
    val center: BoardPoint,
    val radius: Double,
    val detectionConfidence: Double,
    val classificationConfidence: Double,
    /** Measured piece brightness (0..255): the number the BRIGHTER/DARKER group is resolved from. */
    val luminance: Double = 0.0,
    /** The disc's measured colour composition, when it was sampled. */
    val palette: CoinPalette = CoinPalette.EMPTY,
    /** Why this owner was chosen - or why none could be. */
    val ownerReason: String = "",
) {

    fun describe(): String = String.format(
        Locale.ROOT,
        "%s#%d[%s](%.3f,%.3f r=%.3f L=%.0f group=%s cls=%.2f %s)%s",
        owner.label(),
        id,
        type.label(),
        center.x,
        center.y,
        radius,
        luminance,
        group?.label() ?: "-",
        classificationConfidence,
        palette.describe(),
        if (ownerReason.isEmpty()) "" else " via $ownerReason",
    )

    override fun toString(): String = describe()
}

/**
 * The single ownership resolution used by the whole app.
 *
 * ### The rule
 * - a queen is [DiscOwner.QUEEN], whoever owns the other coins;
 * - a coin's group comes from the classifier (`WHITE_COIN` = brighter group, `BLACK_COIN` = darker),
 *   and it is the user's only when that group is the user's group in [PlayerColorMapping];
 * - when ownership was not established, **every coin stays [DiscOwner.UNKNOWN]** - a coin is never
 *   defaulted to "mine" because the frame happened to be analysed;
 * - the mapping's own source is respected, so a manual configuration (which
 *   [PlayerColorMapping.derive] already applies ahead of any HUD reading) is what this uses too.
 *
 * ### Why this is not in the planner
 * The panel's counts and the planner's inputs must be the same numbers. Resolving here, once, means
 * there is one list both read instead of two derivations that can disagree.
 */
internal object DiscOwnership {

    fun resolve(
        objects: List<DetectedObject>,
        mapping: PlayerColorMapping,
    ): List<OwnedDisc> = objects.map { resolve(it, mapping) }

    fun resolve(detected: DetectedObject, mapping: PlayerColorMapping): OwnedDisc {
        if (detected.type == ObjectType.QUEEN) {
            return OwnedDisc(
                id = detected.id,
                type = detected.type,
                group = PuckColour.QUEEN,
                owner = DiscOwner.QUEEN,
                center = detected.center,
                radius = detected.radius,
                detectionConfidence = detected.detectionConfidence,
                classificationConfidence = detected.classificationConfidence,
                luminance = luminanceOf(detected),
                palette = detected.palette,
                ownerReason = "the queen is nobody's coin",
            )
        }

        // A striker's owner is decided by its baseline position ([StrikerOwnership]), not by a colour
        // group: the striker is neither coin group, and reporting it as "unknown" made the resolved
        // counts disagree with the report's own `myStriker`/`opponentStriker`.
        if (detected.type == ObjectType.STRIKER) {
            val owner = when (detected.owner) {
                ObjectOwner.MINE -> DiscOwner.MINE
                ObjectOwner.OPPONENT -> DiscOwner.OPPONENT
                ObjectOwner.NONE, ObjectOwner.UNKNOWN -> DiscOwner.UNKNOWN
            }
            return OwnedDisc(
                id = detected.id,
                type = detected.type,
                group = null,
                owner = owner,
                center = detected.center,
                radius = detected.radius,
                detectionConfidence = detected.detectionConfidence,
                classificationConfidence = detected.classificationConfidence,
                luminance = luminanceOf(detected),
                palette = detected.palette,
                ownerReason = "striker baseline",
            )
        }

        // --- A configured coin profile decides this disc from its own measured palette. ---
        if (mapping.profile.configured) {
            val verdict = mapping.profile.classify(detected.palette)
            return OwnedDisc(
                id = detected.id,
                type = detected.type,
                group = when (verdict.owner) {
                    DiscOwner.MINE -> mapping.userColour
                    DiscOwner.OPPONENT -> mapping.opponentColour
                    else -> PuckColour.UNKNOWN
                },
                owner = verdict.owner,
                center = detected.center,
                radius = detected.radius,
                detectionConfidence = detected.detectionConfidence,
                classificationConfidence = verdict.confidence,
                luminance = luminanceOf(detected),
                palette = detected.palette,
                ownerReason = verdict.evidence,
            )
        }

        // A named coin carries its group; a disc the classifier could not name carries UNKNOWN (not
        // null, which is the striker's "no group"); a striker is handled above.
        val group = when {
            detected.type.isCoin -> PuckColour.of(detected.type)
            detected.type == ObjectType.UNKNOWN -> PuckColour.UNKNOWN
            else -> null
        }
        val owner = when {
            group == null || group == PuckColour.UNKNOWN -> DiscOwner.UNKNOWN
            !mapping.established -> DiscOwner.UNKNOWN
            group == mapping.userColour -> DiscOwner.MINE
            group == mapping.opponentColour -> DiscOwner.OPPONENT
            else -> DiscOwner.UNKNOWN
        }

        return OwnedDisc(
            id = detected.id,
            type = detected.type,
            group = group,
            owner = owner,
            center = detected.center,
            radius = detected.radius,
            detectionConfidence = detected.detectionConfidence,
            classificationConfidence = detected.classificationConfidence,
            luminance = luminanceOf(detected),
            palette = detected.palette,
            ownerReason = when {
                group == null || group == PuckColour.UNKNOWN -> "the classifier named neither coin group"
                !mapping.established -> "coin ownership was not established"
                else -> "group ${group.label()} vs user ${mapping.userColour.label()}"
            },
        )
    }

    /** The piece's measured brightness, the quantity a BRIGHTER/DARKER group is resolved against. */
    fun luminanceOf(detected: DetectedObject): Double =
        0.114 * detected.colourB + 0.587 * detected.colourG + 0.299 * detected.colourR

    /**
     * One line for the diagnostics card and the log: the resolved counts plus where they came from.
     *
     * Coins and the striker are counted apart: the striker is the piece you shoot *from*, so including
     * it in "mine" would inflate the coin counts the panel reports. The invariant the panel relies on
     * is [coinsConsistent]: for the discs that can be targets, `mine + opponent + unknown + queen`
     * equals the number of discs described.
     */
    fun describe(discs: List<OwnedDisc>, mapping: PlayerColorMapping): String {
        val coins = discs.filter { it.type != ObjectType.STRIKER }
        val mine = coins.count { it.owner == DiscOwner.MINE }
        val theirs = coins.count { it.owner == DiscOwner.OPPONENT }
        val queens = coins.count { it.owner == DiscOwner.QUEEN }
        val unknown = coins.count { it.owner == DiscOwner.UNKNOWN }
        val striker = discs.firstOrNull { it.type == ObjectType.STRIKER }
        return String.format(
            Locale.ROOT,
            "ownership[%s]: coins mine=%d opponent=%d queen=%d unknown=%d total=%d striker=%s (user=%s, source=%s)",
            if (mapping.established) "resolved" else "unestablished",
            mine,
            theirs,
            queens,
            unknown,
            coins.size,
            striker?.let { it.owner.label() + "#" + it.id } ?: "none",
            mapping.userColour.label(),
            mapping.source.label(),
        )
    }

    /** True when every accepted non-striker disc has exactly one of the four ownership states. */
    fun coinsConsistent(discs: List<OwnedDisc>): Boolean {
        val coins = discs.filter { it.type != ObjectType.STRIKER }
        return coins.count { it.owner == DiscOwner.MINE } +
            coins.count { it.owner == DiscOwner.OPPONENT } +
            coins.count { it.owner == DiscOwner.QUEEN } +
            coins.count { it.owner == DiscOwner.UNKNOWN } == coins.size
    }

    /** True when the mapping came from the player's own configuration rather than a reading. */
    fun isManual(mapping: PlayerColorMapping): Boolean = mapping.source == MappingSource.MANUAL
}
