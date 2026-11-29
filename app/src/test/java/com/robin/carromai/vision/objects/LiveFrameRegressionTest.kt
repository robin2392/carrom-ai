package com.robin.carromai.vision.objects

import com.robin.carromai.vision.board.BoardPoint
import com.robin.carromai.vision.board.Pocket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regressions taken from the first live session's failing frame.
 *
 * `app/build/report/m4-live/raw/10.png` (a late-game board with two coins left) produced
 * `objects: 10 total (white=2 black=8 ...)`: every one of the eight amber board decorations was
 * counted as a black coin, and - with only two coins on the board - the darkest decoration became the
 * dark side's colour prototype. The positions below are what the detector actually reported for those
 * eight discs on the device; the decoration colour is the amber measured from the same frame.
 */
class LiveFrameRegressionTest {

    private val params = ObjectParams()

    private fun disc(index: Int, x: Double, y: Double, b: Double, g: Double, r: Double) = PieceSample(
        index = index,
        centerX = x,
        centerY = y,
        radius = 0.0235,
        meanB = b,
        meanG = g,
        meanR = r,
        fillRatio = 0.96,
    )

    /** The eight decoration positions reported on `raw/10.png`, in reading order. */
    private val measuredDecorationPositions = listOf(
        0.23 to 0.15,
        0.78 to 0.16,
        0.16 to 0.22,
        0.85 to 0.22,
        0.16 to 0.76,
        0.84 to 0.77,
        0.22 to 0.84,
        0.77 to 0.84,
    )

    private fun liveBoard(): List<PieceSample> {
        val amber = measuredDecorationPositions.mapIndexed { index, (x, y) ->
            disc(index, x, y, 8.0, 117.0, 222.0)
        }
        // The two coins that were really on the board in that frame: one of the pale striped side and
        // one of the blue-grey side.
        val coins = listOf(
            disc(8, 0.40, 0.36, 205.0, 222.0, 212.0),
            disc(9, 0.58, 0.52, 120.0, 96.0, 74.0),
        )
        return amber + coins
    }

    @Test
    fun `the frame that reported black=8 now reports the decorations as printing`() {
        val markings = BoardMarkings.find(liveBoard(), params)

        assertEquals(8, markings.found)
        assertTrue(markings.indices.containsAll((0..7).toSet()))
        assertFalse(markings.indices.contains(8))
        assertFalse(markings.indices.contains(9))
    }

    @Test
    fun `the two real coins keep opposite sides once the printing is removed`() {
        val board = liveBoard()
        val markings = BoardMarkings.find(board, params)
        val pieces = board
            .filterNot { markings.indices.contains(it.index) }
            .mapIndexed { index, sample -> sample.copy(index = index) }

        val classified = PieceClassifier.classify(pieces, params)

        assertEquals(2, classified.size)
        assertEquals(0, classified.count { it.type == ObjectType.UNKNOWN })
        assertEquals(1, classified.count { it.type == ObjectType.WHITE_COIN })
        assertEquals(1, classified.count { it.type == ObjectType.BLACK_COIN })
    }

    @Test
    fun `the corner false positive is a disc centred on the playable boundary`() {
        // Reported as `black(1.00, 0.00)` on `raw/02.png` / `raw/03.png`: its centre is the corner
        // itself, so half of the disc lies outside the board.
        val onBoundary = BoardPoint(1.0, 0.0)
        val radius = 0.024

        assertFalse(ObjectGeometry.insideBoard(onBoundary, radius * 0.5))
        // A coin resting against the frame is still inside, and must keep being reported.
        assertTrue(ObjectGeometry.insideBoard(BoardPoint(0.97, 0.5), radius * 0.5))
    }

    @Test
    fun `a coin resting on the pocket lip is not excluded while the hole is`() {
        val detector = ObjectDetector(params)
        val pocket = Pocket(center = BoardPoint(0.045, 0.045), radius = 0.045, confidence = 0.9)
        // Coin of radius 0.024 exactly touching the hole: centre at pocketRadius + coinRadius.
        val lip = BoardPoint(0.045 + 0.045 + 0.024, 0.045)

        assertTrue(detector.pocketConflicts(pocket.center, pocket))
        assertFalse(detector.pocketConflicts(lip, pocket))
    }
}
