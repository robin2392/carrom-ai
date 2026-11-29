package com.robin.carromai.vision.shots

import com.robin.carromai.vision.board.BoardPoint
import com.robin.carromai.vision.objects.DiscOwner
import com.robin.carromai.vision.objects.ObjectType
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot

/** Why one (coin, pocket) combination was refused. Never shown as a plan. */
internal enum class ShotRejection(val text: String) {
    /** The coin is already on the pocket's mouth; there is no travel direction left to aim at. */
    COIN_ON_POCKET("the coin already sits on the pocket"),

    /** The measured pocket is smaller than the coin, so the shot cannot drop. */
    POCKET_TOO_SMALL("the coin does not fit the pocket"),

    /** The ghost/contact point lies outside the playable surface. */
    NO_CONTACT_POINT("the contact point is off the playable surface"),

    /** There is no striker to aim from at all. */
    NO_STRIKER("there is no striker to aim from"),

    /** Striker and contact point coincide: there is no direction. */
    ZERO_LENGTH("striker and contact point coincide"),

    /** The cut is too thin to transfer usable speed. */
    CUT_TOO_THIN("the cut angle is too thin"),

    /** A piece or the rail obstructs the striker's or the coin's corridor. */
    PATH_BLOCKED("a piece blocks the path"),

    /** The coin would have to graze the rail to enter: mouth geometry is not modelled. */
    APPROACH_TOO_FLAT("the coin would graze the rail into the pocket"),
    ;

    fun label(): String = text
}

/** A refused candidate, with the numbers that refused it so the decision is inspectable. */
internal class AimRejection(
    val coinId: Int,
    val coinType: ObjectType,
    val pocket: ShotPocket,
    val reason: ShotRejection,
    val value: Double = 0.0,
) {

    fun describe(): String = String.format(
        Locale.ROOT,
        "%s(%d)->%s: %s (%.3f)",
        coinType.label(),
        coinId,
        pocket.corner.label,
        reason.label(),
        value,
    )

    override fun toString(): String = describe()
}

/** One solvable candidate: everything the scorer needs, and nothing the UI has to recompute. */
internal data class AimSolution(
    val coinId: Int,
    val coinType: ObjectType,
    /** Resolved ownership of the target, carried from [ShotDisc.owner]. */
    val owner: DiscOwner = DiscOwner.UNKNOWN,
    val strikerRadius: Double = 0.0,
    val pocket: ShotPocket,
    val striker: BoardPoint,
    val aim: BoardPoint,
    val contact: BoardPoint,
    val cutDegrees: Double,
    val approachDegrees: Double,
    val incomingMargin: Double,
    val outgoingMargin: Double,
    val strikerTravel: Double,
    val coinTravel: Double,
    /** Estimated, relative power (0..1). Uncalibrated until real shots are recorded. */
    val power: Double,
) {

    /** The free gap that decides the shot: the worse of the two corridors. */
    val margin: Double
        get() = minOf(incomingMargin, outgoingMargin)

    fun describe(): String = String.format(
        Locale.ROOT,
        "%s(%d)->%s striker(%.3f,%.3f) cut %.1fdeg approach %.1fdeg margins %.3f/%.3f power %.2f",
        coinType.label(),
        coinId,
        pocket.corner.label,
        striker.x,
        striker.y,
        cutDegrees,
        approachDegrees,
        incomingMargin,
        outgoingMargin,
        power,
    )
}

/** The solver's answer for one (coin, pocket) pair. */
internal sealed class AimOutcome {

    class Solved(val solution: AimSolution) : AimOutcome()

    class Refused(val rejection: AimRejection) : AimOutcome()
}

/**
 * Solves one (target coin, pocket) pair into a striker placement and an aim vector.
 *
 * ### The order of the checks, and why
 * 1. **Can this coin go in that pocket at all** - not already on the mouth, fits the mouth.
 * 2. **Is the entry plausible** - the approach-angle test, the one explicitly approximate rule.
 * 3. **Where must the striker be** - ghost contact, then the baseline placement that makes the shot
 *    straight ([ShotGeometry.strikerPlacement]), clamped to the legal span. A shot is refused only
 *    *after* the best legal placement has been tried, so "the striker happens to be badly placed"
 *    never becomes "no shot exists".
 * 4. **Is the cut playable** - `cutDegrees <= maxCutDegrees`.
 * 5. **Are both corridors free** - striker to contact, coin to pocket, independently
 *    ([PathClearance]).
 *
 * Everything refused is returned as an [AimRejection] carrying its value, so the panel can say *why*
 * (a 82° cut, a blocker id, an off-board contact) instead of a bare "no shot".
 *
 * Pure Kotlin, JVM-tested in `AimSolverTest`.
 */
internal object AimSolver {

    fun solve(
        inputs: ShotInputs,
        coin: ShotDisc,
        pocket: ShotPocket,
        params: ShotParams = ShotParams(),
    ): AimOutcome {
        val striker = inputs.striker
            ?: return AimOutcome.Refused(
                AimRejection(coin.id, coin.type, pocket, ShotRejection.NO_STRIKER),
            )

        // 1. Pocket feasibility.
        val toPocket = hypot(pocket.center.x - coin.center.x, pocket.center.y - coin.center.y)
        if (toPocket <= pocket.radius) {
            return AimOutcome.Refused(
                AimRejection(coin.id, coin.type, pocket, ShotRejection.COIN_ON_POCKET, toPocket),
            )
        }
        if (coin.radius > pocket.radius) {
            return AimOutcome.Refused(
                AimRejection(coin.id, coin.type, pocket, ShotRejection.POCKET_TOO_SMALL, coin.radius - pocket.radius),
            )
        }

        val direction = ShotGeometry.unit(coin.center, pocket.center)
            ?: return AimOutcome.Refused(
                AimRejection(coin.id, coin.type, pocket, ShotRejection.COIN_ON_POCKET, toPocket),
            )

        // 2. Entry plausibility (approximate, see ShotGeometry.approachDegrees).
        val approach = ShotGeometry.approachDegrees(pocket, direction)
        if (approach > params.maxApproachDegrees) {
            return AimOutcome.Refused(
                AimRejection(coin.id, coin.type, pocket, ShotRejection.APPROACH_TOO_FLAT, approach),
            )
        }

        // 3. Contact point and legal baseline placement.
        val contact = ShotGeometry.ghostContact(coin, striker.radius, pocket)
            ?: return AimOutcome.Refused(
                AimRejection(coin.id, coin.type, pocket, ShotRejection.ZERO_LENGTH, toPocket),
            )
        if (!ShotGeometry.insideBoard(contact, striker.radius, tolerance = 0.0)) {
            return AimOutcome.Refused(
                AimRejection(coin.id, coin.type, pocket, ShotRejection.NO_CONTACT_POINT, contact.y),
            )
        }

        val placement = ShotGeometry.strikerPlacement(
            contact = contact,
            coinDirection = direction,
            side = inputs.side,
            baseline = inputs.strikerSideY,
            minAlong = params.baselineMinX,
            maxAlong = params.baselineMaxX,
        )
        val aim = ShotGeometry.unit(placement, contact)
            ?: return AimOutcome.Refused(
                AimRejection(coin.id, coin.type, pocket, ShotRejection.ZERO_LENGTH, 0.0),
            )

        // 4. Cut angle at the placement the player can actually use.
        val cut = ShotGeometry.cutDegrees(aim, direction)
        if (cut > params.maxCutDegrees) {
            return AimOutcome.Refused(
                AimRejection(coin.id, coin.type, pocket, ShotRejection.CUT_TOO_THIN, cut),
            )
        }

        // 5. Two corridors, two questions.
        val incoming = PathClearance.incoming(
            striker = placement,
            contact = contact,
            strikerRadius = striker.radius,
            obstacles = inputs.obstaclesExcluding(coin.id).filter { it.id != striker.id },
        )
        if (incoming.blocked) {
            return AimOutcome.Refused(
                AimRejection(coin.id, coin.type, pocket, ShotRejection.PATH_BLOCKED, incoming.margin),
            )
        }

        val outgoing = PathClearance.corridor(
            start = coin.center,
            end = pocket.center,
            movingRadius = coin.radius,
            obstacles = inputs.obstaclesExcluding(coin.id),
        )
        if (outgoing.blocked) {
            return AimOutcome.Refused(
                AimRejection(coin.id, coin.type, pocket, ShotRejection.PATH_BLOCKED, outgoing.margin),
            )
        }

        val strikerTravel = hypot(contact.x - placement.x, contact.y - placement.y)
        val coinTravel = toPocket
        val power = ((strikerTravel + coinTravel) / params.powerReferenceTravel).coerceIn(0.0, 1.0)

        return AimOutcome.Solved(
            AimSolution(
                coinId = coin.id,
                coinType = coin.type,
                owner = coin.owner,
                strikerRadius = striker.radius,
                pocket = pocket,
                striker = placement,
                aim = aim,
                contact = contact,
                cutDegrees = cut,
                approachDegrees = approach,
                incomingMargin = incoming.margin,
                outgoingMargin = outgoing.margin,
                strikerTravel = strikerTravel,
                coinTravel = coinTravel,
                power = power,
            ),
        )
    }

    /**
     * Resolves every (target, pocket) pair for the **eligible** targets only; solutions first,
     * refusals kept for diagnostics. Eligibility is decided by the planner (ownership), never here.
     */
    fun solveAll(
        inputs: ShotInputs,
        targets: List<ShotDisc>,
        params: ShotParams = ShotParams(),
    ): Pair<List<AimSolution>, List<AimRejection>> {
        val solutions = ArrayList<AimSolution>(targets.size * inputs.pockets.size)
        val rejections = ArrayList<AimRejection>(targets.size * inputs.pockets.size)
        for (target in targets) {
            for (pocket in inputs.pockets) {
                when (val outcome = solve(inputs, target, pocket, params)) {
                    is AimOutcome.Solved -> solutions.add(outcome.solution)
                    is AimOutcome.Refused -> rejections.add(outcome.rejection)
                }
            }
        }
        return solutions to rejections
    }

    /** True when a vector is a usable unit aim (finite and non-zero). */
    internal fun isUsable(aim: BoardPoint): Boolean =
        aim.x.isFinite() && aim.y.isFinite() && abs(hypot(aim.x, aim.y) - 1.0) < 1e-6
}
