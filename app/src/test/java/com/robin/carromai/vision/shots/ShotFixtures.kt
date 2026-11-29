package com.robin.carromai.vision.shots

import com.robin.carromai.vision.board.BoardCorner
import com.robin.carromai.vision.board.BoardPoint
import com.robin.carromai.vision.objects.DiscOwner
import com.robin.carromai.vision.objects.GameMode
import com.robin.carromai.vision.objects.ObjectType
import com.robin.carromai.vision.screen.PlanningBlocker
import com.robin.carromai.vision.screen.PuckColour

/**
 * Small, explicit board fixtures for the M5 tests.
 *
 * Everything is in board coordinates (the playable surface is the unit square), so a test can state
 * the geometry it means - "a coin in the middle and the bottom-left pocket" - and assert numbers a
 * human can check by hand.
 */
internal object ShotFixtures {

    fun pocket(
        corner: BoardCorner,
        inset: Double = 0.05,
        radius: Double = 0.04,
        confidence: Double = 0.8,
    ): ShotPocket = ShotPocket(
        corner = corner,
        center = BoardPoint(
            corner.normalized.x + corner.inwardX * inset,
            corner.normalized.y + corner.inwardY * inset,
        ),
        radius = radius,
        confidence = confidence,
    )

    fun allPockets(): List<ShotPocket> = BoardCorner.entries.map { pocket(it) }

    fun coin(
        id: Int,
        x: Double,
        y: Double,
        type: ObjectType = ObjectType.WHITE_COIN,
        radius: Double = 0.024,
        owner: DiscOwner = DiscOwner.UNKNOWN,
    ): ShotDisc = ShotDisc(
        id = id,
        type = type,
        center = BoardPoint(x, y),
        radius = radius,
        owner = owner,
        group = PuckColour.of(type),
    )

    fun queen(id: Int = 90, x: Double = 0.5, y: Double = 0.45, radius: Double = 0.026): ShotDisc =
        ShotDisc(
            id = id,
            type = ObjectType.QUEEN,
            center = BoardPoint(x, y),
            radius = radius,
            owner = DiscOwner.QUEEN,
            group = PuckColour.QUEEN,
        )

    fun strikerDisc(
        id: Int = 99,
        x: Double = 0.84,
        y: Double = 0.84,
        radius: Double = 0.033,
    ): ShotDisc = ShotDisc(id = id, type = ObjectType.STRIKER, center = BoardPoint(x, y), radius = radius)

    fun inputs(
        coins: List<ShotDisc> = listOf(coin(1, 0.5, 0.5)),
        queen: ShotDisc? = null,
        pockets: List<ShotPocket> = allPockets(),
        striker: ShotDisc? = strikerDisc(),
        strikerSideY: Double = 0.84,
        userColour: PuckColour = PuckColour.UNKNOWN,
        mode: GameMode = GameMode.CARROM,
        blockers: List<PlanningBlocker> = emptyList(),
    ): ShotInputs = ShotInputs(
        striker = striker,
        strikerSideY = strikerSideY,
        coins = coins,
        queen = queen,
        pockets = pockets,
        userColour = userColour,
        mode = mode,
        blockers = blockers,
    )

    /** A hand-built solution, for scoring tests that must not depend on the solver. */
    fun solution(
        coinId: Int = 1,
        type: ObjectType = ObjectType.WHITE_COIN,
        corner: BoardCorner = BoardCorner.TOP_LEFT,
        cutDegrees: Double = 0.0,
        approachDegrees: Double = 5.0,
        margin: Double = 0.05,
        strikerTravel: Double = 0.4,
        coinTravel: Double = 0.6,
        power: Double = 0.5,
        owner: DiscOwner = DiscOwner.UNKNOWN,
        strikerRadius: Double = 0.033,
    ): AimSolution = AimSolution(
        coinId = coinId,
        coinType = type,
        owner = owner,
        strikerRadius = strikerRadius,
        pocket = pocket(corner),
        striker = BoardPoint(0.5, 0.84),
        aim = BoardPoint(0.0, -1.0),
        contact = BoardPoint(0.5, 0.4),
        cutDegrees = cutDegrees,
        approachDegrees = approachDegrees,
        incomingMargin = margin,
        outgoingMargin = margin,
        strikerTravel = strikerTravel,
        coinTravel = coinTravel,
        power = power,
    )
}
