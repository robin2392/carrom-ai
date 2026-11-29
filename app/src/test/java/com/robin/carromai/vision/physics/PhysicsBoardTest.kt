package com.robin.carromai.vision.physics

import com.robin.carromai.vision.board.BoardCorner
import com.robin.carromai.vision.board.BoardPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The board model: rails as the unit square's limits, pockets as measured capture circles.
 *
 * Every number is a board fraction, so each assertion can be checked against the geometry directly.
 */
class PhysicsBoardTest {

    private val params = PhysicsParams(pocketCaptureFactor = 1.0)

    @Test
    fun `a disc inside the capture circle drops`() {
        val board = PhysicsBoard.at(PhysicsPocket(BoardPoint(0.05, 0.05), radius = 0.04))

        val pocket = board.captureAt(BoardPoint(0.08, 0.05), discRadius = 0.02, params = params)

        assertNotNull(pocket)
        assertEquals(0.05, pocket!!.center.x, 1e-9)
    }

    @Test
    fun `a disc outside the capture circle stays on the table`() {
        val board = PhysicsBoard.at(PhysicsPocket(BoardPoint(0.05, 0.05), radius = 0.04))

        assertNull(board.captureAt(BoardPoint(0.12, 0.05), discRadius = 0.02, params = params))
        assertNull(board.captureAt(BoardPoint(0.05, 0.05), discRadius = 0.05, params = params))
    }

    @Test
    fun `the capture share shrinks the effective mouth`() {
        val board = PhysicsBoard.at(PhysicsPocket(BoardPoint(0.05, 0.05), radius = 0.04))
        val cautious = PhysicsParams(pocketCaptureFactor = 0.85)

        // 0.034 is exactly the cautious capture radius; 0.036 is past it.
        assertNotNull(board.captureAt(BoardPoint(0.05, 0.084), discRadius = 0.02, params = cautious))
        assertNull(board.captureAt(BoardPoint(0.05, 0.086), discRadius = 0.02, params = cautious))
    }

    @Test
    fun `the nearest overlapping pocket wins`() {
        val near = PhysicsPocket(BoardPoint(0.10, 0.05), radius = 0.06)
        val far = PhysicsPocket(BoardPoint(0.20, 0.05), radius = 0.06)
        val board = PhysicsBoard.at(far, near)

        val pocket = board.captureAt(BoardPoint(0.11, 0.05), discRadius = 0.02, params = params)

        assertEquals(0.10, pocket!!.center.x, 1e-9)
    }

    @Test
    fun `four corner pockets sit inside their corners and are labelled`() {
        val board = PhysicsBoard.fourCorners(inset = 0.04, radius = 0.042)

        assertEquals(4, board.pockets.size)
        assertEquals(BoardCorner.TOP_LEFT, board.pockets[0].corner)
        assertEquals(0.04, board.pockets[0].center.x, 1e-9)
        assertEquals(0.04, board.pockets[0].center.y, 1e-9)
        assertEquals(0.96, board.pockets[2].center.x, 1e-9)
        assertEquals("bottom-right", board.pockets[2].label())
    }

    @Test
    fun `an empty board captures nothing`() {
        assertNull(PhysicsBoard.EMPTY.captureAt(BoardPoint(0.0, 0.0), discRadius = 0.02, params = params))
        assertTrue(PhysicsBoard.EMPTY.pockets.isEmpty())
    }

    @Test
    fun `strike speed maps power linearly and is clamped`() {
        val defaults = PhysicsParams(minStrikeSpeed = 0.4, maxStrikeSpeed = 6.0)

        assertEquals(0.4, defaults.strikeSpeed(0.0), 1e-9)
        assertEquals(3.2, defaults.strikeSpeed(0.5), 1e-9)
        assertEquals(6.0, defaults.strikeSpeed(1.0), 1e-9)
        assertEquals(6.0, defaults.strikeSpeed(2.0), 1e-9)
        assertEquals(0.4, defaults.strikeSpeed(-1.0), 1e-9)
    }

    @Test
    fun `strike velocity keeps the direction and applies the speed`() {
        val velocity = PhysicsParams(minStrikeSpeed = 1.0, maxStrikeSpeed = 1.0)
            .strikeVelocity(BoardPoint(3.0, 4.0), power = 0.5)

        assertEquals(0.6, velocity.x, 1e-9)
        assertEquals(0.8, velocity.y, 1e-9)
        assertEquals(0.0, PhysicsParams().strikeVelocity(BoardPoint(0.0, 0.0), 0.5).x, 1e-9)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a negative deceleration is refused`() {
        PhysicsParams(rollingDeceleration = -1.0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a pocket radius of zero is refused`() {
        PhysicsPocket(BoardPoint(0.05, 0.05), radius = 0.0)
    }
}
