package com.robin.carromai.vision.shots

import com.robin.carromai.vision.board.BoardCorner
import com.robin.carromai.vision.board.BoardPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

/**
 * The solver's contract: a legal baseline placement, a playable cut, and two independent corridors.
 *
 * Each test is one rule. A refusal test asserts the *reason*, because "no shot" without a reason is
 * exactly what M5 must never show.
 */
class AimSolverTest {

    private val params = ShotParams()

    private fun solved(inputs: ShotInputs, coin: ShotDisc, corner: BoardCorner): AimSolution {
        val outcome = AimSolver.solve(inputs, coin, ShotFixtures.pocket(corner), params)
        assertTrue("expected a solution for $coin towards $corner, got $outcome", outcome is AimOutcome.Solved)
        return (outcome as AimOutcome.Solved).solution
    }

    private fun refused(inputs: ShotInputs, coin: ShotDisc, corner: BoardCorner): AimRejection {
        val outcome = AimSolver.solve(inputs, coin, ShotFixtures.pocket(corner), params)
        assertTrue("expected a refusal for $coin towards $corner, got $outcome", outcome is AimOutcome.Refused)
        return (outcome as AimOutcome.Refused).rejection
    }

    @Test
    fun `a clear coin in front of the baseline is solved as a straight shot`() {
        val inputs = ShotFixtures.inputs(coins = listOf(ShotFixtures.coin(1, 0.5, 0.5)))

        val solution = solved(inputs, ShotFixtures.coin(1, 0.5, 0.5), BoardCorner.TOP_LEFT)

        assertEquals(0.0, solution.cutDegrees, 1e-6)
        assertEquals(0.84, solution.striker.y, 1e-9)
        assertEquals(0.840, solution.striker.x, 1e-3)
        assertEquals(1.0, hypot(solution.aim.x, solution.aim.y), 1e-9)
        assertTrue(solution.incomingMargin > 0.0)
        assertTrue(solution.outgoingMargin > 0.0)
        assertTrue(solution.power > 0.0 && solution.power <= 1.0)
    }

    @Test
    fun `the striker is never placed off the baseline`() {
        val inputs = ShotFixtures.inputs(coins = listOf(ShotFixtures.coin(1, 0.2, 0.4)))

        val solution = solved(inputs, ShotFixtures.coin(1, 0.2, 0.4), BoardCorner.TOP_RIGHT)

        assertEquals(inputs.strikerSideY, solution.striker.y, 1e-12)
        assertTrue(solution.striker.x >= params.baselineMinX - 1e-12)
        assertTrue(solution.striker.x <= params.baselineMaxX + 1e-12)
    }

    @Test
    fun `a coin already on the pocket mouth is refused`() {
        val coin = ShotFixtures.coin(1, 0.06, 0.06)
        val inputs = ShotFixtures.inputs(coins = listOf(coin))

        val rejection = refused(inputs, coin, BoardCorner.TOP_LEFT)

        assertEquals(ShotRejection.COIN_ON_POCKET, rejection.reason)
    }

    @Test
    fun `a pocket smaller than the coin is refused`() {
        val coin = ShotFixtures.coin(1, 0.5, 0.5, radius = 0.05)
        val inputs = ShotFixtures.inputs(
            coins = listOf(coin),
            pockets = listOf(ShotFixtures.pocket(BoardCorner.TOP_LEFT, radius = 0.04)),
        )

        assertEquals(ShotRejection.POCKET_TOO_SMALL, refused(inputs, coin, BoardCorner.TOP_LEFT).reason)
    }

    @Test
    fun `a shot that would need the striker behind the coin is refused as too thin`() {
        // The coin sits on the player's own baseline; the only straight line to the top-left pocket
        // would require the striker above it, which the bottom baseline cannot reach.
        val coin = ShotFixtures.coin(1, 0.2, 0.9)
        val inputs = ShotFixtures.inputs(coins = listOf(coin))

        val rejection = refused(inputs, coin, BoardCorner.TOP_LEFT)

        assertEquals(ShotRejection.CUT_TOO_THIN, rejection.reason)
        assertTrue("cut was ${rejection.value}", rejection.value > params.maxCutDegrees)
    }

    @Test
    fun `a piece on the striker's path blocks the shot`() {
        val coin = ShotFixtures.coin(1, 0.5, 0.5)
        val blocker = ShotFixtures.coin(3, 0.69, 0.69)
        val inputs = ShotFixtures.inputs(coins = listOf(coin, blocker))

        val rejection = refused(inputs, coin, BoardCorner.TOP_LEFT)

        assertEquals(ShotRejection.PATH_BLOCKED, rejection.reason)
        assertTrue("margin was ${rejection.value}", rejection.value < 0.0)
    }

    @Test
    fun `the outgoing path is tested independently of the incoming path`() {
        // A cut shot: the striker comes in almost vertically at x ~ 0.94, while the coin travels
        // down-left. A blocker on the coin's line must refuse the shot even though the striker's
        // corridor is completely clear.
        val coin = ShotFixtures.coin(1, 0.9, 0.6)
        val blocker = ShotFixtures.coin(2, 0.475, 0.325)
        val inputs = ShotFixtures.inputs(coins = listOf(coin, blocker))

        val rejection = refused(inputs, coin, BoardCorner.TOP_LEFT)

        assertEquals(ShotRejection.PATH_BLOCKED, rejection.reason)
    }

    @Test
    fun `a contact point hanging off the board is refused`() {
        val coin = ShotFixtures.coin(1, 0.5, 0.02)
        val inputs = ShotFixtures.inputs(coins = listOf(coin))

        assertEquals(ShotRejection.NO_CONTACT_POINT, refused(inputs, coin, BoardCorner.TOP_LEFT).reason)
    }

    @Test
    fun `solveAll reports both solutions and every refusal`() {
        val coin = ShotFixtures.coin(1, 0.5, 0.5)
        val inputs = ShotFixtures.inputs(
            coins = listOf(coin),
            pockets = listOf(
                ShotFixtures.pocket(BoardCorner.TOP_LEFT),
                ShotFixtures.pocket(BoardCorner.TOP_RIGHT),
                // A tiny pocket cannot take a coin: it must produce a refusal, not a plan.
                ShotFixtures.pocket(BoardCorner.BOTTOM_LEFT, radius = 0.01),
            ),
        )

        val (solutions, rejections) = AimSolver.solveAll(inputs, inputs.coins, params)

        assertTrue(solutions.isNotEmpty())
        assertTrue(rejections.isNotEmpty())
        assertTrue(rejections.any { it.reason == ShotRejection.POCKET_TOO_SMALL })
        assertTrue(solutions.all { it.coinId == coin.id })
    }

    @Test
    fun `no striker means no candidate`() {
        val coin = ShotFixtures.coin(1, 0.5, 0.5)
        val inputs = ShotFixtures.inputs(coins = listOf(coin), striker = null)

        val rejection = refused(inputs, coin, BoardCorner.TOP_LEFT)

        assertEquals(ShotRejection.NO_STRIKER, rejection.reason)
    }

    @Test
    fun `a solver solution is a unit aim towards a point on the board`() {
        val inputs = ShotFixtures.inputs(coins = listOf(ShotFixtures.coin(1, 0.35, 0.45)))

        // A coin above the baseline aimed at a top pocket: the geometry a bottom-baseline striker
        // can actually play.
        val solution = solved(inputs, ShotFixtures.coin(1, 0.35, 0.45), BoardCorner.TOP_LEFT)

        assertTrue(AimSolver.isUsable(solution.aim))
        assertFalse("a shot must move the striker somewhere", solution.striker == solution.contact)
    }
}
