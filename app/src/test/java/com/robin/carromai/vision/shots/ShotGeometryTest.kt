package com.robin.carromai.vision.shots

import com.robin.carromai.vision.board.BoardCorner
import com.robin.carromai.vision.board.BoardPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ghost-ball geometry and baseline placement, checked against numbers that can be derived by hand.
 *
 * These are the arithmetic foundations of M5: if the contact point or the cut angle is wrong, every
 * plan above them is wrong in a way no UI test would explain.
 */
class ShotGeometryTest {

    private val strikerRadius = 0.033
    private val coinRadius = 0.024

    @Test
    fun `unit vector is normalised and refuses coincident points`() {
        val unit = ShotGeometry.unit(BoardPoint(0.0, 0.0), BoardPoint(0.0, 3.0))

        assertNotNull(unit)
        assertEquals(0.0, unit!!.x, 1e-9)
        assertEquals(1.0, unit.y, 1e-9)
        assertNull(ShotGeometry.unit(BoardPoint(0.4, 0.4), BoardPoint(0.4, 0.4)))
    }

    @Test
    fun `ghost contact sits one coin plus one striker radius short of the coin`() {
        val coin = ShotFixtures.coin(1, 0.5, 0.5)
        val pocket = ShotFixtures.pocket(BoardCorner.BOTTOM_RIGHT)

        val contact = ShotGeometry.ghostContact(coin, strikerRadius, pocket)

        assertNotNull(contact)
        // Direction to the pocket is (1,1)/sqrt(2); the reach is 0.024 + 0.033 = 0.057.
        val offset = 0.057 / kotlin.math.sqrt(2.0)
        assertEquals(0.5 - offset, contact!!.x, 1e-9)
        assertEquals(0.5 - offset, contact.y, 1e-9)
        assertEquals(
            0.024 + strikerRadius,
            contact.distanceTo(coin.center),
            1e-9,
        )
    }

    @Test
    fun `cut angle is zero along the coin line and ninety across it`() {
        val along = BoardPoint(0.0, -1.0)

        assertEquals(0.0, ShotGeometry.cutDegrees(along, along), 1e-9)
        assertEquals(90.0, ShotGeometry.cutDegrees(BoardPoint(1.0, 0.0), along), 1e-9)
        assertEquals(
            45.0,
            ShotGeometry.cutDegrees(BoardPoint(1.0, -1.0), along),
            1e-6,
        )
    }

    @Test
    fun `legal baseline uses the measured y only inside the band`() {
        val params = ShotParams()

        // Measured player striker at y = 0.84: inside 0.71..0.89, so it is used as is.
        assertEquals(0.84, ShotGeometry.legalBaselineY(0.84, params), 1e-9)
        // A striker that stopped mid-board is not a placement line: fall back to the nominal baseline.
        assertEquals(0.80, ShotGeometry.legalBaselineY(0.50, params), 1e-9)
        assertEquals(0.80, ShotGeometry.legalBaselineY(null, params), 1e-9)
        // The band edge is inclusive.
        assertEquals(0.71, ShotGeometry.legalBaselineY(0.71, params), 1e-9)
        // One step below the band is a different line: the nominal baseline.
        assertEquals(0.80, ShotGeometry.legalBaselineY(0.70, params), 1e-9)
    }

    @Test
    fun `placement for a straight shot lands on the coin-to-pocket line`() {
        val coin = ShotFixtures.coin(1, 0.5, 0.5)
        val pocket = ShotFixtures.pocket(BoardCorner.TOP_LEFT)
        val contact = ShotGeometry.ghostContact(coin, strikerRadius, pocket)!!
        val direction = ShotGeometry.unit(coin.center, pocket.center)!!

        val placement = ShotGeometry.strikerPlacement(
            contact = contact,
            coinDirection = direction,
            baselineY = 0.84,
            minX = 0.06,
            maxX = 0.94,
        )

        val aim = ShotGeometry.unit(placement, contact)!!
        assertEquals(0.84, placement.y, 1e-9)
        // The ideal x is 0.5 + (0.84 - contact.y) on this symmetric line, and the cut is zero.
        assertEquals(0.840, placement.x, 1e-3)
        assertEquals(0.0, ShotGeometry.cutDegrees(aim, direction), 1e-6)
    }

    @Test
    fun `placement is clamped to the legal baseline span`() {
        val coin = ShotFixtures.coin(1, 0.9, 0.6)
        val pocket = ShotFixtures.pocket(BoardCorner.TOP_LEFT)
        val contact = ShotGeometry.ghostContact(coin, strikerRadius, pocket)!!
        val direction = ShotGeometry.unit(coin.center, pocket.center)!!

        val placement = ShotGeometry.strikerPlacement(contact, direction, 0.84, 0.06, 0.94)

        // The ideal line would need the striker beyond the rail; it is clamped, not extrapolated.
        assertEquals(0.94, placement.x, 1e-9)
        assertEquals(0.84, placement.y, 1e-9)
    }

    @Test
    fun `a coin closer to the player than its pocket cannot be hit straight down`() {
        val coin = ShotFixtures.coin(1, 0.5, 0.6)
        val pocket = ShotFixtures.pocket(BoardCorner.BOTTOM_LEFT)
        val contact = ShotGeometry.ghostContact(coin, strikerRadius, pocket)!!
        val direction = ShotGeometry.unit(coin.center, pocket.center)!!

        // The coin travels downwards, so a straight hit would need a striker *above* the contact
        // point, which the bottom baseline cannot reach.
        assertEquals(1.0, direction.y / kotlin.math.abs(direction.y), 1e-9)
        assertTrue(contact.y < 0.84)
        val placement = ShotGeometry.strikerPlacement(contact, direction, 0.84, 0.06, 0.94)
        val aim = ShotGeometry.unit(placement, contact)!!
        assertTrue(ShotGeometry.cutDegrees(aim, direction) > 75.0)
    }

    @Test
    fun `approach angle measures against the corner diagonal`() {
        val pocket = ShotFixtures.pocket(BoardCorner.TOP_LEFT)
        val diagonal = ShotGeometry.unit(BoardPoint(0.0, 0.0), BoardPoint(0.5, 0.5))!!

        assertEquals(0.0, ShotGeometry.approachDegrees(pocket, diagonal), 1e-9)
        // Straight up the board is 45 degrees off a 45-degree diagonal.
        assertEquals(45.0, ShotGeometry.approachDegrees(pocket, BoardPoint(0.0, -1.0)), 1e-6)
    }

    @Test
    fun `inside board accounts for the disc radius`() {
        assertTrue(ShotGeometry.insideBoard(BoardPoint(0.5, 0.5), coinRadius))
        assertFalse(ShotGeometry.insideBoard(BoardPoint(0.02, 0.5), coinRadius))
        assertFalse(ShotGeometry.insideBoard(BoardPoint(0.5, 0.995), coinRadius))
        assertEquals(0.024, ShotGeometry.worse(0.024, 0.4), 1e-9)
    }
}
