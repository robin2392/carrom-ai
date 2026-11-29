package com.robin.carromai.vision.board

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Corner ordering, quadrilateral validation and geometric scoring.
 *
 * The candidates fed in here are exactly what `BoardDetector` hands over after `approxPolyDP`: four
 * unordered points in an arbitrary winding. That makes these tests the deterministic core of
 * detection - whether a candidate is a believable board - independent of any image.
 */
class BoardGeometryTest {

    private val params = BoardParams()

    private fun quad(
        left: Double = 100.0,
        top: Double = 100.0,
        right: Double = 500.0,
        bottom: Double = 500.0,
    ) = BoardQuad(
        topLeft = BoardPoint(left, top),
        topRight = BoardPoint(right, top),
        bottomRight = BoardPoint(right, bottom),
        bottomLeft = BoardPoint(left, bottom),
    )

    // --- ordering ------------------------------------------------------------------------------

    @Test
    fun `corners are ordered top-left top-right bottom-right bottom-left`() {
        // Deliberately scrambled and wound counter-clockwise, as a contour can be.
        val points = listOf(
            BoardPoint(500.0, 500.0),
            BoardPoint(100.0, 100.0),
            BoardPoint(100.0, 500.0),
            BoardPoint(500.0, 100.0),
        )

        val ordered = QuadGeometry.order(points)!!

        assertEquals(BoardPoint(100.0, 100.0), ordered.topLeft)
        assertEquals(BoardPoint(500.0, 100.0), ordered.topRight)
        assertEquals(BoardPoint(500.0, 500.0), ordered.bottomRight)
        assertEquals(BoardPoint(100.0, 500.0), ordered.bottomLeft)
    }

    @Test
    fun `a rotated and perspective-skewed board is still ordered correctly`() {
        // A board turned about 15 degrees, with the top edge nearer the camera.
        val points = listOf(
            BoardPoint(230.0, 120.0),
            BoardPoint(690.0, 210.0),
            BoardPoint(620.0, 600.0),
            BoardPoint(150.0, 540.0),
        )

        val ordered = QuadGeometry.order(points)!!

        assertEquals(BoardPoint(230.0, 120.0), ordered.topLeft)
        assertEquals(BoardPoint(690.0, 210.0), ordered.topRight)
        assertEquals(BoardPoint(620.0, 600.0), ordered.bottomRight)
        assertEquals(BoardPoint(150.0, 540.0), ordered.bottomLeft)
        assertTrue("the windings must stay consistent", QuadGeometry.isConvex(ordered))
    }

    @Test
    fun `three or five points are not a quadrilateral`() {
        assertNull(QuadGeometry.order(listOf(BoardPoint(0.0, 0.0), BoardPoint(1.0, 0.0), BoardPoint(0.0, 1.0))))
        assertNull(
            QuadGeometry.order(
                listOf(
                    BoardPoint(0.0, 0.0), BoardPoint(1.0, 0.0), BoardPoint(1.0, 1.0),
                    BoardPoint(0.0, 1.0), BoardPoint(0.5, 1.5),
                ),
            ),
        )
    }

    @Test
    fun `a duplicated corner cannot be ordered`() {
        // A contour whose two vertices collapsed: one point would play two roles, so the order is
        // ambiguous and the candidate is refused rather than guessed.
        val points = listOf(
            BoardPoint(100.0, 100.0),
            BoardPoint(100.0, 100.0),
            BoardPoint(500.0, 100.0),
            BoardPoint(500.0, 500.0),
        )

        assertNull("a collapsed corner has no unique ordering", QuadGeometry.order(points))
    }

    @Test
    fun `a self-intersecting candidate is refused`() {
        // A bow-tie with non-zero shoelace area, so it is refused for its shape and not for being
        // flat: the two crossing sides are detected, and no score is ever computed for it.
        val bowTie = BoardQuad(
            topLeft = BoardPoint(0.0, 0.0),
            topRight = BoardPoint(300.0, 0.0),
            bottomRight = BoardPoint(100.0, 200.0),
            bottomLeft = BoardPoint(300.0, 300.0),
        )

        assertTrue(QuadGeometry.isSelfIntersecting(bowTie))
        assertTrue("the quad must not be reported as convex", !QuadGeometry.isConvex(bowTie))
        assertNotNull(QuadGeometry.rejection(bowTie, 800, 800, params))
    }

    @Test
    fun `a known-good board is accepted`() {
        val board = quad()

        assertNull(QuadGeometry.rejection(board, 800, 800, params))
        assertTrue(QuadGeometry.score(board, 800, 800, params) > params.minConfidence)
    }

    // --- playable alignment --------------------------------------------------------------------

    @Test
    fun `a playable surface parallel to the frame counts as aligned`() {
        val outer = quad(left = 100.0, top = 100.0, right = 700.0, bottom = 700.0)
        val inner = outer.insetTowardsCentre(0.08)

        assertTrue(QuadGeometry.isAligned(outer, inner, params.maxPlayableRotationDeg))
    }

    @Test
    fun `a playable surface rotated against the frame is rejected`() {
        // A quad that is ~6 deg off the frame, like the one a real browser game produced: it looked
        // like an inner boundary but is a different printed feature.
        val outer = quad(left = 100.0, top = 100.0, right = 700.0, bottom = 700.0)
        val inner = BoardQuad(
            topLeft = BoardPoint(160.0, 120.0),
            topRight = BoardPoint(660.0, 170.0),
            bottomRight = BoardPoint(640.0, 660.0),
            bottomLeft = BoardPoint(140.0, 620.0),
        )

        val angle = QuadGeometry.sideAngleDegrees(outer, inner)
        assertTrue("angle was $angle", angle > params.maxPlayableRotationDeg)
        assertFalse(QuadGeometry.isAligned(outer, inner, params.maxPlayableRotationDeg))
    }

    // --- validation ----------------------------------------------------------------------------

    @Test
    fun `a tiny candidate is rejected as too small`() {
        val tiny = quad(left = 380.0, top = 380.0, right = 400.0, bottom = 400.0)

        assertEquals(BoardRejection.TOO_SMALL, QuadGeometry.rejection(tiny, 800, 800, params))
    }

    @Test
    fun `an implausible side ratio is rejected`() {
        // 700 x 60: a strip, not a board.
        val strip = quad(left = 50.0, top = 300.0, right = 750.0, bottom = 360.0)

        assertEquals(BoardRejection.IMPLAUSIBLE_ASPECT, QuadGeometry.rejection(strip, 800, 800, params))
    }

    @Test
    fun `corners outside the frame are rejected`() {
        val outside = quad(left = -80.0, top = 100.0, right = 500.0, bottom = 500.0)

        assertEquals(BoardRejection.OUT_OF_BOUNDS, QuadGeometry.rejection(outside, 800, 800, params))
    }

    @Test
    fun `a corner just outside the edge is tolerated within the bounds tolerance`() {
        // 2 px outside an 800 px frame is 0.25 %, inside the 2 % tolerance.
        val slightly = quad(left = -2.0, top = 100.0, right = 500.0, bottom = 500.0)

        assertNull(QuadGeometry.rejection(slightly, 800, 800, params))
    }

    @Test
    fun `a degenerate quad is rejected before any scoring`() {
        val line = BoardQuad(
            topLeft = BoardPoint(100.0, 100.0),
            topRight = BoardPoint(300.0, 100.0),
            bottomRight = BoardPoint(500.0, 100.0),
            bottomLeft = BoardPoint(100.0, 100.0),
        )

        assertNotNull(QuadGeometry.rejection(line, 800, 800, params))
        assertEquals(0.0, line.area, 1e-9)
    }

    @Test
    fun `a portrait frame rejects a landscape-shaped board`() {
        // 700 x 300 inside a 400 x 900 portrait frame: the ratio is fine, but it cannot fit.
        val wide = quad(left = -150.0, top = 100.0, right = 550.0, bottom = 400.0)

        assertEquals(BoardRejection.OUT_OF_BOUNDS, QuadGeometry.rejection(wide, 400, 900, params))
    }

    @Test
    fun `a quad clipped by the frame edge is rejected as not a board`() {
        // Three corners sit on the frame border: the contour followed the frame, not the board. This
        // is the shape a captured frame produced while the game re-laid itself out.
        val clipped = BoardQuad(
            topLeft = BoardPoint(0.0, 0.0),
            topRight = BoardPoint(550.0, 0.0),
            bottomRight = BoardPoint(550.0, 960.0),
            bottomLeft = BoardPoint(0.0, 494.0),
        )

        assertEquals(
            BoardRejection.CLIPPED_AT_BORDER,
            QuadGeometry.rejection(clipped, 551, 1200, params),
        )
    }

    @Test
    fun `a board with a margin on every side is not treated as clipped`() {
        val board = quad(left = 60.0, top = 60.0, right = 740.0, bottom = 740.0)

        assertNull(QuadGeometry.rejection(board, 800, 800, params))
    }

    @Test
    fun `a board that fills the frame area is not accepted as a board`() {
        val whole = quad(left = 0.0, top = 0.0, right = 799.0, bottom = 799.0)

        // Area fraction 0.998 is above maxAreaFraction: that is the image, not a detected board.
        assertEquals(BoardRejection.DEGENERATE, QuadGeometry.rejection(whole, 800, 800, params))
    }

    // --- scoring and comparison ----------------------------------------------------------------

    @Test
    fun `a larger, squarer candidate scores higher than a smaller skewed one`() {
        val good = quad(left = 120.0, top = 110.0, right = 690.0, bottom = 700.0)
        val skewed = BoardQuad(
            topLeft = BoardPoint(200.0, 300.0),
            topRight = BoardPoint(500.0, 200.0),
            bottomRight = BoardPoint(560.0, 520.0),
            bottomLeft = BoardPoint(220.0, 560.0),
        )

        val goodScore = QuadGeometry.score(good, 800, 800, params)
        val skewedScore = QuadGeometry.score(skewed, 800, 800, params)

        assertTrue("good=$goodScore skewed=$skewedScore", goodScore > skewedScore)
        assertTrue(goodScore in 0.0..1.0)
        assertTrue(skewedScore in 0.0..1.0)
    }

    @Test
    fun `two identical boards deviate by nothing and a moved board deviates proportionally`() {
        val board = quad()
        val moved = BoardQuad(
            board.topLeft + BoardPoint(10.0, 0.0),
            board.topRight + BoardPoint(10.0, 0.0),
            board.bottomRight + BoardPoint(10.0, 0.0),
            board.bottomLeft + BoardPoint(10.0, 0.0),
        )

        assertEquals(0.0, QuadGeometry.cornerDeviation(board, board), 1e-9)
        val deviation = QuadGeometry.cornerDeviation(board, moved)
        val expected = 10.0 / kotlin.math.hypot(board.width, board.height)
        assertTrue(abs(deviation - expected) < 1e-6)
        assertTrue("10 px is far below the 20 % jump limit", deviation < params.maxCornerJump)
    }

    @Test
    fun `containment accepts an inset quad and rejects one crossing the border`() {
        val board = quad()
        val inner = board.insetTowardsCentre(0.1)
        val crossing = BoardQuad(
            topLeft = BoardPoint(50.0, 50.0),
            topRight = BoardPoint(450.0, 100.0),
            bottomRight = BoardPoint(450.0, 450.0),
            bottomLeft = BoardPoint(100.0, 450.0),
        )

        assertTrue(QuadGeometry.contains(board, inner))
        assertFalse(QuadGeometry.contains(board, crossing))
        assertTrue(QuadGeometry.containsPoint(board, BoardPoint(300.0, 300.0)))
        assertFalse(QuadGeometry.containsPoint(board, BoardPoint(600.0, 300.0)))
    }

    @Test
    fun `insetting shrinks the board without moving its centre`() {
        val board = quad()
        val inset = board.insetTowardsCentre(0.06)

        assertEquals(board.centroid.x, inset.centroid.x, 1e-9)
        assertEquals(board.centroid.y, inset.centroid.y, 1e-9)
        assertTrue(inset.area < board.area)
        assertTrue(
            "a 6 % inset keeps most of the area",
            inset.area / board.area > 0.8,
        )
        assertEquals(board.sideRatio, inset.sideRatio, 1e-9)
    }

    @Test
    fun `the unit quad is the board coordinate system`() {
        val unit = BoardQuad.UNIT

        assertEquals(BoardPoint(0.0, 0.0), unit.topLeft)
        assertEquals(BoardPoint(1.0, 0.0), unit.topRight)
        assertEquals(BoardPoint(1.0, 1.0), unit.bottomRight)
        assertEquals(BoardPoint(0.0, 1.0), unit.bottomLeft)
        assertEquals(1.0, unit.area, 1e-9)
    }
}
