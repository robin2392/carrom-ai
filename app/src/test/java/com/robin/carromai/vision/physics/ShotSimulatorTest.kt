package com.robin.carromai.vision.physics

import com.robin.carromai.vision.board.BoardPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

/**
 * The S1 simulator contract: the physics the later shot families will be built on.
 *
 * Every scenario is stated with hand-checkable numbers - a disc at x = 0.30 moving at 1 board/s for
 * 0.16 s meets a coin 0.04 away - so a failure points at the engine, not at the fixture.
 */
class ShotSimulatorTest {

    private val r = 0.02

    private fun disc(
        id: Int,
        x: Double,
        y: Double,
        vx: Double = 0.0,
        vy: Double = 0.0,
        role: DiscRole = DiscRole.MY_COIN,
        radius: Double = r,
    ): SimDisc = SimDisc(id, role, BoardPoint(x, y), radius, BoardPoint(vx, vy))

    /** No friction, no losses: the idealized limit the physics tests compare against. */
    private fun ideal(timeLimit: Double = 1.0, maxEvents: Int = 400) = PhysicsParams(
        restitutionDisc = 1.0,
        restitutionRail = 1.0,
        rollingDeceleration = 0.0,
        timeLimitSeconds = timeLimit,
        maxEvents = maxEvents,
    )

    @Test
    fun `an ideal disc coasts the distance speed times time`() {
        val result = ShotSimulator.simulate(
            listOf(disc(1, 0.2, 0.5, vx = 1.0)),
            ideal(timeLimit = 0.5),
        )

        assertEquals(SimulationStop.TIME_LIMIT, result.stop)
        assertEquals(0.7, result.finalOf(1)!!.center.x, 1e-6)
        assertEquals(1.0, result.finalOf(1)!!.speed, 1e-9)
        assertEquals(0, result.collisionCount)
    }

    @Test
    fun `rolling deceleration stops a disc at v squared over two a`() {
        val params = PhysicsParams(rollingDeceleration = 2.0, timeLimitSeconds = 3.0)

        val result = ShotSimulator.simulate(listOf(disc(1, 0.3, 0.5, vx = 1.0)), params)

        val final = result.finalOf(1)!!
        assertEquals(SimulationStop.ALL_STOPPED, result.stop)
        assertEquals(0.0, final.speed, 1e-12)
        // v^2 / 2a = 0.25 of travel; the tick scheme loses half a tick's worth (0.002), hence 0.005.
        assertEquals(0.55, final.center.x, 0.005)
    }

    @Test
    fun `a full-ball elastic hit stops the striker and starts the coin`() {
        val result = ShotSimulator.simulate(
            listOf(disc(1, 0.30, 0.5, vx = 1.0, role = DiscRole.STRIKER), disc(2, 0.50, 0.5)),
            ideal(timeLimit = 0.2),
        )

        assertEquals(1, result.collisionCount)
        assertEquals(0.0, result.finalOf(1)!!.speed, 1e-6)
        assertEquals(1.0, result.finalOf(2)!!.velocity.x, 1e-6)
        // Momentum and energy both survive an equal-mass elastic head-on impact.
        val before = 0.5 * 1.0
        val after = 0.5 * (result.finalOf(1)!!.speed * result.finalOf(1)!!.speed) +
            0.5 * (result.finalOf(2)!!.speed * result.finalOf(2)!!.speed)
        assertEquals(before, after, 1e-6)
    }

    @Test
    fun `restitution 0_5 splits the speeds as equal-mass theory says`() {
        val params = PhysicsParams(
            restitutionDisc = 0.5,
            restitutionRail = 1.0,
            rollingDeceleration = 0.0,
            timeLimitSeconds = 0.2,
        )

        val result = ShotSimulator.simulate(
            listOf(disc(1, 0.30, 0.5, vx = 1.0, role = DiscRole.STRIKER), disc(2, 0.50, 0.5)),
            params,
        )

        assertEquals(0.25, result.finalOf(1)!!.velocity.x, 1e-6)
        assertEquals(0.75, result.finalOf(2)!!.velocity.x, 1e-6)
    }

    @Test
    fun `a three-disc line transfers the strike through the middle coin`() {
        val result = ShotSimulator.simulate(
            listOf(
                disc(1, 0.20, 0.5, vx = 1.0, role = DiscRole.STRIKER),
                disc(2, 0.40, 0.5),
                disc(3, 0.60, 0.5),
            ),
            ideal(timeLimit = 0.5),
        )

        assertEquals(2, result.collisionCount)
        assertEquals(0.0, result.finalOf(1)!!.speed, 1e-6)
        assertEquals(0.0, result.finalOf(2)!!.speed, 1e-6)
        assertEquals(1.0, result.finalOf(3)!!.speed, 1e-6)
        assertEquals(DiscRole.MY_COIN, result.finalOf(3)!!.role)
    }

    @Test
    fun `a symmetric break leaves symmetrically, whichever disc is resolved first`() {
        // The striker meets both coins at the same instant: centres 0.04 apart, offsets ±0.03.
        val result = ShotSimulator.simulate(
            listOf(
                disc(1, 0.50, 0.60, vy = -1.0, role = DiscRole.STRIKER),
                disc(2, 0.47, 0.50),
                disc(3, 0.53, 0.50),
            ),
            ideal(timeLimit = 0.1),
        )

        val left = result.finalOf(2)!!
        val right = result.finalOf(3)!!
        assertEquals(2, result.collisionCount)
        assertEquals(-right.velocity.x, left.velocity.x, 1e-6)
        assertEquals(right.velocity.y, left.velocity.y, 1e-6)
        assertTrue("both coins must leave forwards (up the board)", left.velocity.y < -0.4)
        assertTrue("the striker must give up most of its speed", result.finalOf(1)!!.speed < 0.2)
        assertEquals(hypot(left.velocity.x, left.velocity.y), hypot(right.velocity.x, right.velocity.y), 1e-6)
    }

    @Test
    fun `a rail reflects the normal component with the rail restitution`() {
        val params = PhysicsParams(
            restitutionDisc = 1.0,
            restitutionRail = 0.5,
            rollingDeceleration = 0.0,
            timeLimitSeconds = 0.6,
        )

        val result = ShotSimulator.simulate(listOf(disc(1, 0.5, 0.5, vx = 1.0)), params)

        assertEquals(1, result.events.count { it.kind == CollisionKind.RAIL })
        assertEquals(-0.5, result.finalOf(1)!!.velocity.x, 1e-6)
        // 0.48 s to the rail, then 0.12 s back at half speed.
        assertEquals(0.92, result.finalOf(1)!!.center.x, 1e-6)
        assertTrue(result.finalOf(1)!!.center.x <= 1.0 - r + 1e-9)
    }

    @Test
    fun `a disc entering a pocket is removed before it can reach the rail behind it`() {
        val board = PhysicsBoard.at(PhysicsPocket(BoardPoint(0.05, 0.05), radius = 0.04))
        val params = PhysicsParams(
            restitutionRail = 0.5,
            rollingDeceleration = 0.0,
            pocketCaptureFactor = 1.0,
            timeLimitSeconds = 1.0,
        )

        val result = ShotSimulator.simulate(
            listOf(disc(1, 0.50, 0.05, vx = -1.0)),
            params,
            board,
        )

        assertEquals(listOf(1), result.pocketed)
        assertEquals(SimulationStop.ALL_STOPPED, result.stop)
        assertEquals(0, result.events.count { it.kind == CollisionKind.RAIL })
        val pocketEvent = result.events.first { it.kind == CollisionKind.POCKET }
        assertEquals(0, pocketEvent.pocketIndex)
        assertEquals(0.41, pocketEvent.time, 1e-3)
        assertEquals(0.09, result.finalOf(1)!!.center.x, 0.005)
        assertEquals(0.0, result.finalOf(1)!!.speed, 1e-12)
    }

    @Test
    fun `a glancing hit sends the coin off the line of centres`() {
        val result = ShotSimulator.simulate(
            listOf(disc(1, 0.30, 0.50, vx = 1.0), disc(2, 0.50, 0.53)),
            ideal(timeLimit = 0.3),
        )

        val coin = result.finalOf(2)!!
        assertTrue("the coin must be pushed right", coin.velocity.x > 0.4)
        assertTrue("the coin must be pushed down, away from the line", coin.velocity.y > 0.4)
        assertTrue("the striker keeps some forward speed on a cut", result.finalOf(1)!!.velocity.x > 0.0)
    }

    @Test
    fun `identical inputs produce identical events and positions`() {
        val discs = listOf(
            disc(1, 0.50, 0.80, vy = -3.0, role = DiscRole.STRIKER, radius = 0.033),
            disc(2, 0.50, 0.45),
            disc(3, 0.46, 0.44),
            disc(4, 0.56, 0.44),
            disc(5, 0.30, 0.60, role = DiscRole.OPPONENT_COIN),
        )
        val params = PhysicsParams(timeLimitSeconds = 4.0)

        val first = ShotSimulator.simulate(discs, params, PhysicsBoard.fourCorners())
        val second = ShotSimulator.simulate(discs, params, PhysicsBoard.fourCorners())

        assertEquals(first.events.map { it.describe() }, second.events.map { it.describe() })
        assertEquals(first.finalDiscs, second.finalDiscs)
        assertEquals(first.pocketed, second.pocketed)
        assertEquals(first.stop, second.stop)
    }

    @Test
    fun `a busy board stops at the event limit with a usable, finite result`() {
        val discs = (1..6).map { index ->
            disc(
                id = index,
                x = 0.2 + index * 0.1,
                y = 0.5,
                vx = if (index % 2 == 0) 2.5 else -2.5,
                vy = if (index % 3 == 0) 1.5 else -1.0,
                radius = 0.03,
            )
        }

        val result = ShotSimulator.simulate(discs, PhysicsParams(timeLimitSeconds = 2.0, maxEvents = 5))

        assertEquals(SimulationStop.EVENT_LIMIT, result.stop)
        assertTrue(result.truncated)
        assertTrue(result.usable)
        assertTrue(result.finalDiscs.all { it.center.isFinite() && it.velocity.isFinite() })
        assertEquals(5, result.events.size)
    }

    @Test
    fun `a pocketed disc is reported at rest inside the mouth`() {
        val board = PhysicsBoard.fourCorners()
        val params = PhysicsParams(rollingDeceleration = 0.0, timeLimitSeconds = 2.0)

        val result = ShotSimulator.simulate(
            listOf(disc(1, 0.045, 0.30, vy = -2.0)),
            params,
            board,
        )

        assertTrue(result.pocketed.contains(1))
        val final = result.finalOf(1)!!
        assertEquals(DiscRole.MY_COIN, final.role)
        assertEquals(0.0, final.speed, 1e-12)
        assertTrue(result.pocketedAt(1)!! > 0.0)
    }

    @Test
    fun `a disc too large for the measured mouth never drops`() {
        val board = PhysicsBoard.at(PhysicsPocket(BoardPoint(0.05, 0.05), radius = 0.04))
        val params = PhysicsParams(
            restitutionRail = 0.5,
            rollingDeceleration = 0.0,
            pocketCaptureFactor = 1.0,
            timeLimitSeconds = 1.0,
        )

        val result = ShotSimulator.simulate(
            listOf(disc(1, 0.5, 0.05, vx = -1.0, radius = 0.05)),
            params,
            board,
        )

        assertTrue(result.pocketed.isEmpty())
        assertEquals(1, result.events.count { it.kind == CollisionKind.RAIL })
    }

    @Test
    fun `strike velocity follows the uncalibrated power mapping`() {
        val striker = disc(1, 0.5, 0.84, role = DiscRole.STRIKER, radius = 0.033)
        val params = PhysicsParams(minStrikeSpeed = 0.4, maxStrikeSpeed = 6.0)

        val struck = ShotSimulator.strike(striker, BoardPoint(0.0, -1.0), power = 0.5, params = params)

        assertEquals(3.2, struck.speed, 1e-9)
        assertEquals(0.0, struck.velocity.x, 1e-12)
        assertEquals(-3.2, struck.velocity.y, 1e-9)
        assertFalse(params.calibrated)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `duplicate disc ids are refused`() {
        ShotSimulator.simulate(listOf(disc(1, 0.3, 0.5), disc(1, 0.5, 0.5)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `an empty board of discs is refused`() {
        ShotSimulator.simulate(emptyList())
    }
}
