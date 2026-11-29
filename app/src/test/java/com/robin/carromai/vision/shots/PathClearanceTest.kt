package com.robin.carromai.vision.shots

import com.robin.carromai.vision.board.BoardPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Corridor clearance: the arithmetic that decides whether a shot is obstructed.
 *
 * The numbers are deliberate: a moving disc of radius `r` and an obstacle of radius `o` leave exactly
 * `distance - r - o` of free gap, so every assertion here is checkable with a ruler on paper.
 */
class PathClearanceTest {

    private val strikerRadius = 0.033
    private val coinRadius = 0.024

    @Test
    fun `distance to a segment is perpendicular inside and endpoint-based outside`() {
        val a = BoardPoint(0.0, 0.0)
        val b = BoardPoint(1.0, 0.0)

        assertEquals(0.2, PathClearance.distanceToSegment(BoardPoint(0.5, 0.2), a, b), 1e-9)
        // Beyond the end, the distance is to the endpoint, not to the infinite line.
        assertEquals(
            1.0,
            PathClearance.distanceToSegment(BoardPoint(-1.0, 0.0), a, b),
            1e-9,
        )
        // A degenerate segment is a point.
        assertEquals(
            0.5,
            PathClearance.distanceToSegment(BoardPoint(0.0, 0.5), a, a),
            1e-9,
        )
    }

    @Test
    fun `margin subtracts both radii from the centre distance`() {
        val coin = ShotFixtures.coin(3, 0.5, 0.2)

        val margin = PathClearance.margin(
            start = BoardPoint(0.0, 0.0),
            end = BoardPoint(1.0, 0.0),
            movingRadius = strikerRadius,
            obstacle = coin,
        )

        assertEquals(0.2 - coinRadius - strikerRadius, margin, 1e-9)
    }

    @Test
    fun `a piece on the line blocks the corridor and is named`() {
        val blocker = ShotFixtures.coin(7, 0.5, 0.1, radius = 0.03)

        val corridor = PathClearance.corridor(
            start = BoardPoint(0.0, 0.1),
            end = BoardPoint(1.0, 0.1),
            movingRadius = coinRadius,
            obstacles = listOf(ShotFixtures.coin(4, 0.5, 0.8), blocker),
        )

        assertTrue(corridor.blocked)
        assertEquals(-(0.03 + coinRadius), corridor.margin, 1e-9)
        assertEquals(7, corridor.blockerId)
        assertFalse(corridor.railLimited)
    }

    @Test
    fun `the worst obstacle wins, not the first`() {
        val corridor = PathClearance.corridor(
            start = BoardPoint(0.0, 0.5),
            end = BoardPoint(1.0, 0.5),
            movingRadius = coinRadius,
            obstacles = listOf(
                ShotFixtures.coin(1, 0.2, 0.55), // gap 0.05 - 0.048
                ShotFixtures.coin(2, 0.7, 0.52), // gap 0.02 - 0.048, negative
            ),
        )

        assertTrue(corridor.blocked)
        assertEquals(2, corridor.blockerId)
        assertEquals(0.02 - coinRadius - coinRadius, corridor.margin, 1e-9)
    }

    @Test
    fun `an empty corridor is infinite, never blocked`() {
        val corridor = PathClearance.corridor(
            start = BoardPoint(0.2, 0.2),
            end = BoardPoint(0.8, 0.8),
            movingRadius = coinRadius,
            obstacles = emptyList(),
        )

        assertFalse(corridor.blocked)
        assertNull(corridor.blockerId)
        assertTrue(corridor.margin.isInfinite())
    }

    @Test
    fun `rail margin measures the nearest edge`() {
        assertEquals(0.05 - coinRadius, PathClearance.railMargin(BoardPoint(0.05, 0.5), coinRadius), 1e-9)
        assertEquals(0.03 - coinRadius, PathClearance.railMargin(BoardPoint(0.5, 0.97), coinRadius), 1e-9)
    }

    @Test
    fun `incoming corridor is rail-limited when the striker cannot fit`() {
        val corridor = PathClearance.incoming(
            striker = BoardPoint(0.02, 0.84),
            contact = BoardPoint(0.5, 0.5),
            strikerRadius = strikerRadius,
            obstacles = emptyList(),
        )

        assertTrue(corridor.blocked)
        assertTrue(corridor.railLimited)
        assertNull("a rail is not a piece", corridor.blockerId)
        assertEquals(0.02 - strikerRadius, corridor.margin, 1e-9)
    }

    @Test
    fun `incoming corridor reports the piece that blocks it`() {
        val blocker = ShotFixtures.coin(5, 0.5, 0.7, radius = 0.024)

        val corridor = PathClearance.incoming(
            striker = BoardPoint(0.5, 0.84),
            contact = BoardPoint(0.5, 0.6),
            strikerRadius = strikerRadius,
            obstacles = listOf(blocker),
        )

        assertTrue(corridor.blocked)
        assertFalse(corridor.railLimited)
        assertEquals(5, corridor.blockerId)
    }
}
