package com.robin.carromai.vision.board

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * The reversible mapping between the captured frame and normalized board coordinates.
 *
 * A synthetic board with a known perspective is the fixture: the transform must send the unit
 * square's corners exactly onto the detected playable corners, and back, for a hundred sample points
 * inside the board.
 */
class HomographyTest {

    private val perspectiveBoard = BoardQuad(
        topLeft = BoardPoint(120.0, 80.0),
        topRight = BoardPoint(700.0, 140.0),
        bottomRight = BoardPoint(640.0, 760.0),
        bottomLeft = BoardPoint(90.0, 690.0),
    )

    @Test
    fun `the unit square maps onto the quad's corners`() {
        val transform = Homography.squareToQuad(perspectiveBoard)!!

        assertPoint(BoardPoint(120.0, 80.0), transform.map(BoardPoint(0.0, 0.0))!!)
        assertPoint(BoardPoint(700.0, 140.0), transform.map(BoardPoint(1.0, 0.0))!!)
        assertPoint(BoardPoint(640.0, 760.0), transform.map(BoardPoint(1.0, 1.0))!!)
        assertPoint(BoardPoint(90.0, 690.0), transform.map(BoardPoint(0.0, 1.0))!!)
    }

    @Test
    fun `screen to board coordinates are normalized inside the playable surface`() {
        val boardToScreen = Homography.squareToQuad(perspectiveBoard)!!
        val screenToBoard = boardToScreen.inverse()!!

        // The quad's own centre maps to (about) the middle of the board square. The projective
        // centre of a foreshortened quad is not exactly its centroid, hence the tolerance.
        val centre = screenToBoard.map(perspectiveBoard.centroid)!!
        assertPoint(BoardPoint(0.5, 0.5), centre, tolerance = 0.03)
    }

    @Test
    fun `the mapping is reversible for a grid of points`() {
        val boardToScreen = Homography.squareToQuad(perspectiveBoard)!!
        val screenToBoard = boardToScreen.inverse()!!

        for (u in 0..10) {
            for (v in 0..10) {
                val board = BoardPoint(u / 10.0, v / 10.0)
                val screen = boardToScreen.map(board)!!
                val back = screenToBoard.map(screen)!!
                assertEquals("u=$u v=$v", board.x, back.x, 1e-6)
                assertEquals("u=$u v=$v", board.y, back.y, 1e-6)
            }
        }
    }

    @Test
    fun `a round trip through the captured frame stays sub-pixel`() {
        val boardToScreen = Homography.squareToQuad(perspectiveBoard)!!
        val screenToBoard = boardToScreen.inverse()!!

        val detection = BoardDetection(
            outer = perspectiveBoard.insetTowardsCentre(0.05),
            playable = perspectiveBoard,
            playableSource = PlayableSource.INNER_BOUNDARY,
            confidence = 0.8,
            pockets = BoardPockets(),
            detectionWidth = 800,
            detectionHeight = 800,
            warpSize = 512,
            screenToBoard = screenToBoard,
            boardToScreen = boardToScreen,
            detectNanos = 1_000_000L,
            candidateCount = 1,
        )

        assertTrue("round trip ${detection.roundTripError()} px", detection.roundTripError() < 1e-6)
    }

    @Test
    fun `board coordinates map to rectified pixels`() {
        val boardToScreen = Homography.squareToQuad(perspectiveBoard)!!
        val detection = BoardDetection(
            outer = perspectiveBoard,
            playable = perspectiveBoard,
            playableSource = PlayableSource.INNER_BOUNDARY,
            confidence = 0.8,
            pockets = BoardPockets(),
            detectionWidth = 800,
            detectionHeight = 800,
            warpSize = 512,
            screenToBoard = boardToScreen.inverse()!!,
            boardToScreen = boardToScreen,
            detectNanos = 0L,
            candidateCount = 1,
        )

        val centre = detection.normalizedToRectified(0.5, 0.75)
        assertEquals(256.0, centre.x, 1e-9)
        assertEquals(384.0, centre.y, 1e-9)

        // And the same point is the centre of the playable surface on screen.
        val screen = detection.normalizedToScreen(0.5, 0.5)!!
        assertPoint(BoardPoint(0.5, 0.5), detection.screenToNormalized(screen)!!, tolerance = 1e-9)
    }

    @Test
    fun `an axis-aligned board keeps a pure affine mapping`() {
        val square = BoardQuad(
            BoardPoint(100.0, 200.0),
            BoardPoint(500.0, 200.0),
            BoardPoint(500.0, 600.0),
            BoardPoint(100.0, 600.0),
        )

        val transform = Homography.squareToQuad(square)!!
        val coefficients = transform.coefficients()

        assertEquals("no perspective term for a parallelogram", 0.0, coefficients[6], 1e-12)
        assertEquals(0.0, coefficients[7], 1e-12)
        assertPoint(BoardPoint(300.0, 400.0), transform.map(BoardPoint(0.5, 0.5))!!)
    }

    @Test
    fun `a degenerate quad has no transform`() {
        val flat = BoardQuad(
            BoardPoint(100.0, 100.0),
            BoardPoint(200.0, 100.0),
            BoardPoint(300.0, 100.0),
            BoardPoint(100.0, 100.0),
        )

        assertNull(Homography.squareToQuad(flat))
    }

    @Test
    fun `a singular transform has no inverse`() {
        val singular = Homography(doubleArrayOf(1.0, 2.0, 3.0, 2.0, 4.0, 6.0, 0.0, 0.0, 1.0))

        assertNull(singular.inverse())
    }

    @Test
    fun `the identity maps every point to itself`() {
        val identity = Homography.identity()

        assertPoint(BoardPoint(12.5, 40.25), identity.map(BoardPoint(12.5, 40.25))!!)
        assertNotNull(identity.inverse())
    }

    @Test
    fun `quad to quad maps one board onto another`() {
        val target = BoardQuad(
            BoardPoint(0.0, 0.0),
            BoardPoint(512.0, 0.0),
            BoardPoint(512.0, 512.0),
            BoardPoint(0.0, 512.0),
        )
        val transform = Homography.quadToQuad(perspectiveBoard, target)!!

        assertPoint(BoardPoint(0.0, 0.0), transform.map(perspectiveBoard.topLeft)!!, tolerance = 1e-6)
        assertPoint(BoardPoint(512.0, 512.0), transform.map(perspectiveBoard.bottomRight)!!, tolerance = 1e-6)
    }

    private fun assertPoint(expected: BoardPoint, actual: BoardPoint, tolerance: Double = 1e-6) {
        assertTrue(
            "expected $expected, got $actual",
            abs(expected.x - actual.x) <= tolerance && abs(expected.y - actual.y) <= tolerance,
        )
    }
}
