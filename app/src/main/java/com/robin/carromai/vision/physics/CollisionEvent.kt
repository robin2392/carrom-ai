package com.robin.carromai.vision.physics

import com.robin.carromai.vision.board.BoardPoint
import java.util.Locale

/** What kind of physical event happened at one simulated instant. */
internal enum class CollisionKind {
    /** A disc entered a pocket and left the table. */
    POCKET,

    /** Two discs touched. */
    DISC_DISC,

    /** A disc touched a rail and was reflected. */
    RAIL,
}

/**
 * One simulated event: the collision sequence the planner and the overlay will narrate.
 *
 * [time] is seconds from the strike, [order] the event's position in the sequence. [normal] points
 * from the second body (or the rail) towards the first, and [approachSpeed] is the closing speed
 * before the impulse - a real physical quantity, not a score.
 */
internal class CollisionEvent(
    val order: Int,
    val time: Double,
    val kind: CollisionKind,
    /** First disc: the one whose motion is described by [normal]. */
    val discId: Int,
    /** Second disc for [CollisionKind.DISC_DISC], otherwise -1. */
    val otherDiscId: Int = -1,
    /** Index into [PhysicsBoard.pockets] for [CollisionKind.POCKET], otherwise -1. */
    val pocketIndex: Int = -1,
    val point: BoardPoint = BoardPoint(0.0, 0.0),
    val normal: BoardPoint = BoardPoint(0.0, 0.0),
    val approachSpeed: Double = 0.0,
) {

    fun describe(): String = String.format(
        Locale.ROOT,
        "#%d t=%.3fs %s disc=%d%s%s at (%.3f,%.3f) closing %.2f",
        order,
        time,
        kind.name.lowercase(Locale.ROOT),
        discId,
        if (otherDiscId >= 0) " other=$otherDiscId" else "",
        if (pocketIndex >= 0) " pocket=$pocketIndex" else "",
        point.x,
        point.y,
        approachSpeed,
    )

    override fun toString(): String = describe()
}

/** Why the simulation stopped. Never inferred: the engine states it. */
internal enum class SimulationStop {
    /** Every disc came to rest. The normal, trustworthy end of a shot. */
    ALL_STOPPED,

    /** The time limit was reached with discs still moving. */
    TIME_LIMIT,

    /** The event limit was reached; the sequence is truncated, so later outcomes are unknown. */
    EVENT_LIMIT,

    /** A position or velocity became non-finite: the result must not be used. */
    UNSTABLE,
    ;
}

/**
 * The simulator's answer for one strike.
 *
 * It distinguishes what was **given** ([initial]), what was **simulated** ([finalDiscs], [tracks]),
 * and what physically **happened** ([events], [pocketed]): a caller must never present a simulated
 * position as an observed one. [truncated] is true whenever [stop] means the sequence is incomplete,
 * so a strategy layer can penalise a prediction it did not see the end of.
 */
internal class SimulationResult(
    val initial: List<SimDisc>,
    val finalDiscs: List<SimDisc>,
    val events: List<CollisionEvent>,
    /** Per-disc polyline through the simulated events, starting at the strike position. */
    val tracks: Map<Int, List<BoardPoint>>,
    /** Ids of the discs that dropped, in the order they dropped. */
    val pocketed: List<Int>,
    val ticks: Int,
    val duration: Double,
    val stop: SimulationStop,
) {

    /** Number of disc-disc impacts, i.e. the length of the collision chain. */
    val collisionCount: Int
        get() = events.count { it.kind == CollisionKind.DISC_DISC }

    /** True when the simulation ended before the discs came to rest. */
    val truncated: Boolean
        get() = stop == SimulationStop.TIME_LIMIT || stop == SimulationStop.EVENT_LIMIT || stop == SimulationStop.UNSTABLE

    /** True when the result can be used at all. */
    val usable: Boolean
        get() = stop != SimulationStop.UNSTABLE

    fun finalOf(id: Int): SimDisc? = finalDiscs.firstOrNull { it.id == id }

    fun pocketedAt(id: Int): Double? = events
        .firstOrNull { it.kind == CollisionKind.POCKET && it.discId == id }
        ?.time

    fun trackOf(id: Int): List<BoardPoint> = tracks[id].orEmpty()

    override fun toString(): String = String.format(
        Locale.ROOT,
        "simulation %s after %.2fs (%d ticks, %d events, collision depth %d, pocketed %s)",
        stop.name.lowercase(Locale.ROOT),
        duration,
        ticks,
        events.size,
        collisionCount,
        pocketed.joinToString(","),
    )
}
