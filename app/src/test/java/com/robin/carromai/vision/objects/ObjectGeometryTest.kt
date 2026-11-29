package com.robin.carromai.vision.objects

import com.robin.carromai.vision.board.BoardPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The coordinate rules: a piece's position is a fraction of the playable surface, never a screen pixel,
 * and a disc reported twice must collapse to one object.
 */
class ObjectGeometryTest {

    private fun object0(
        id: Int,
        x: Double,
        y: Double,
        radius: Double = 0.024,
        confidence: Double = 0.9,
    ) = DetectedObject(
        id = id,
        type = ObjectType.WHITE_COIN,
        center = BoardPoint(x, y),
        radius = radius,
        detectionConfidence = confidence,
        classificationConfidence = 0.9,
    )

    @Test
    fun `warp pixels map to the unit square`() {
        assertEquals(BoardPoint(0.0, 0.0), ObjectGeometry.normalize(0.0, 0.0, 512))
        assertEquals(BoardPoint(0.5, 0.5), ObjectGeometry.normalize(256.0, 256.0, 512))
        assertEquals(BoardPoint(1.0, 1.0), ObjectGeometry.normalize(512.0, 512.0, 512))
    }

    @Test
    fun `normalized coordinates map back to the same pixels`() {
        val (x, y) = ObjectGeometry.toWarp(BoardPoint(0.25, 0.75), 512)

        assertEquals(128.0, x, 1e-9)
        assertEquals(384.0, y, 1e-9)
    }

    @Test
    fun `the same board position gives the same normalized coordinates at any board size`() {
        // A coin a quarter of the way across a small warp and a large one.
        val small = ObjectGeometry.normalize(128.0, 128.0, 512)
        val large = ObjectGeometry.normalize(256.0, 256.0, 1024)

        assertEquals(small.x, large.x, 1e-9)
        assertEquals(small.y, large.y, 1e-9)
    }

    @Test
    fun `a coin fully inside the board is inside`() {
        assertTrue(ObjectGeometry.insideBoard(BoardPoint(0.5, 0.5), radius = 0.024))
    }

    @Test
    fun `a coin hanging over the edge is outside`() {
        assertFalse(ObjectGeometry.insideBoard(BoardPoint(0.01, 0.5), radius = 0.024))
        assertFalse(ObjectGeometry.insideBoard(BoardPoint(0.5, 0.99), radius = 0.024))
    }

    @Test
    fun `distance is measured in board units`() {
        assertEquals(0.5, ObjectGeometry.distance(BoardPoint(0.0, 0.0), BoardPoint(0.5, 0.0)), 1e-9)
    }

    @Test
    fun `a disc reported twice collapses to the better evidenced one`() {
        val weaker = object0(id = 0, x = 0.500, y = 0.500, confidence = 0.5)
        val stronger = object0(id = 1, x = 0.505, y = 0.500, confidence = 0.95)

        val deduped = ObjectGeometry.dedupe(listOf(weaker, stronger))

        assertEquals(1, deduped.size)
        assertEquals(0.95, deduped.first().detectionConfidence, 1e-9)
    }

    @Test
    fun `coins that touch are not duplicates`() {
        // Centres two radii apart: physically touching, still two coins.
        val left = object0(id = 0, x = 0.40, y = 0.5)
        val right = object0(id = 1, x = 0.448, y = 0.5)

        assertEquals(2, ObjectGeometry.dedupe(listOf(left, right)).size)
    }

    @Test
    fun `deduplicated objects are renumbered in reading order`() {
        val objects = listOf(
            object0(id = 5, x = 0.5, y = 0.7),
            object0(id = 6, x = 0.5, y = 0.3),
            object0(id = 7, x = 0.2, y = 0.3),
        )

        val deduped = ObjectGeometry.dedupe(objects)

        assertEquals(listOf(0, 1, 2), deduped.map { it.id })
        assertEquals(0.3, deduped[0].center.y, 1e-9)
        assertEquals(0.2, deduped[0].center.x, 1e-9)
    }
}
