package com.robin.carromai.vision.board

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The temporal filter: one bad frame must never look like a board, and one rotation must never be
 * mistaken for a board that moved.
 *
 * The fixtures are plain detections - quads and transforms with no image behind them - because the
 * filter's whole job is comparing geometry over time.
 */
class BoardStabilityTest {

    private val params = BoardParams(stableFrames = 3, maxCornerJump = 0.20, failureResetFrames = 3)

    /** The evidence a board in play carries: all four pockets. */
    private fun fourPockets(): BoardPockets = BoardPockets(
        topLeft = Pocket(BoardPoint(0.04, 0.04), 0.04, 0.8),
        topRight = Pocket(BoardPoint(0.96, 0.04), 0.04, 0.8),
        bottomRight = Pocket(BoardPoint(0.96, 0.96), 0.04, 0.8),
        bottomLeft = Pocket(BoardPoint(0.04, 0.96), 0.04, 0.8),
    )

    private fun detection(
        offset: Double = 0.0,
        confidence: Double = 0.8,
        width: Int = 600,
        height: Int = 800,
        pockets: BoardPockets = fourPockets(),
        size: Double = 400.0,
    ): BoardDetection {
        val outer = BoardQuad(
            topLeft = BoardPoint(100.0 + offset, 100.0 + offset),
            topRight = BoardPoint(100.0 + size + offset, 100.0 + offset),
            bottomRight = BoardPoint(100.0 + size + offset, 100.0 + size + offset),
            bottomLeft = BoardPoint(100.0 + offset, 100.0 + size + offset),
        )
        val playable = outer.insetTowardsCentre(0.06)
        val boardToScreen = Homography.squareToQuad(playable)!!
        return BoardDetection(
            outer = outer,
            playable = playable,
            playableSource = PlayableSource.INNER_BOUNDARY,
            confidence = confidence,
            pockets = pockets,
            detectionWidth = width,
            detectionHeight = height,
            warpSize = 512,
            screenToBoard = boardToScreen.inverse()!!,
            boardToScreen = boardToScreen,
            detectNanos = 1_000_000L,
            candidateCount = 3,
        )
    }

    @Test
    fun `a single detection is reported but not trusted`() {
        val stability = BoardStability(params)

        val report = stability.update(detection(), 600, 800)

        assertEquals(BoardState.UNSTABLE, report.state)
        assertFalse(report.stable)
        assertEquals(1, report.streak)
        assertTrue("the detection itself is still available", report.detection != null)
        assertTrue(report.reason!!.contains("more consistent"))
    }

    @Test
    fun `three consistent detections become stable`() {
        val stability = BoardStability(params)

        stability.update(detection(), 600, 800)
        stability.update(detection(), 600, 800)
        val report = stability.update(detection(), 600, 800)

        assertEquals(BoardState.STABLE, report.state)
        assertTrue(report.stable)
        assertEquals(3, report.streak)
        assertNull(report.reason)
        assertEquals(0.8, report.confidence, 1e-9)
    }

    @Test
    fun `a sudden corner displacement is rejected and the previous board kept`() {
        val stability = BoardStability(params)
        val good = detection()
        repeat(3) { stability.update(good, 600, 800) }

        // 200 px on a 566 px board: far beyond the 20 % jump limit.
        val report = stability.update(detection(offset = 200.0), 600, 800)

        assertEquals(BoardState.UNSTABLE, report.state)
        assertFalse(report.stable)
        assertEquals("the streak must restart", 0, report.streak)
        assertTrue(report.reason!!.contains("corner jump"))
        assertSame("the last believable board is kept", good, report.detection)
        assertEquals(1, report.rejected)
    }

    @Test
    fun `a board that really moved is adopted instead of deadlocking the filter`() {
        val stability = BoardStability(params)
        repeat(3) { stability.update(detection(), 600, 800) }

        // The game moved its board: every frame now disagrees with the remembered geometry. After
        // the newcomer shows up `stableFrames` times it must become the board - otherwise the
        // filter could never recover, which is exactly what a real browser game did on the device.
        val moved = detection(offset = 200.0)
        stability.update(moved, 600, 800)
        stability.update(moved, 600, 800)
        val report = stability.update(moved, 600, 800)

        assertEquals(BoardState.STABLE, report.state)
        assertTrue(report.stable)
        assertSame("the new geometry is the board now", moved, report.detection)
    }

    @Test
    fun `a different outlier each frame never becomes the board`() {
        val stability = BoardStability(params)
        repeat(3) { stability.update(detection(), 600, 800) }
        val good = detection()
        repeat(3) { stability.update(good, 600, 800) }

        // Three jumps to three different places: no repeated geometry, so nothing is adopted.
        stability.update(detection(offset = 200.0), 600, 800)
        stability.update(detection(offset = -200.0), 600, 800)
        val report = stability.update(detection(offset = 120.0), 600, 800)

        assertEquals(BoardState.UNSTABLE, report.state)
        assertTrue(report.reason!!.contains("corner jump"))
    }

    @Test
    fun `a board with only two visible pockets is never stable`() {
        val stability = BoardStability(params)
        // A store page's promotional board artwork: a good quadrilateral at a good confidence, but
        // only the two front pockets are visible. That is recognition evidence missing, not noise.
        val promo = detection(
            pockets = BoardPockets(
                bottomRight = Pocket(BoardPoint(0.96, 0.88), 0.04, 0.7),
                bottomLeft = Pocket(BoardPoint(0.02, 0.96), 0.04, 0.7),
            ),
        )

        repeat(3) { stability.update(promo, 600, 800) }
        val report = stability.update(promo, 600, 800)

        assertEquals(BoardState.UNSTABLE, report.state)
        assertFalse(report.stable)
        assertTrue(report.reason!!.contains("pockets visible"))
    }

    @Test
    fun `three visible pockets are enough to trust a real board`() {
        val stability = BoardStability(params)
        val partiallyCovered = detection(
            pockets = BoardPockets(
                topLeft = Pocket(BoardPoint(0.04, 0.04), 0.04, 0.8),
                topRight = Pocket(BoardPoint(0.96, 0.04), 0.04, 0.8),
                bottomRight = Pocket(BoardPoint(0.96, 0.96), 0.04, 0.8),
            ),
        )

        repeat(3) { stability.update(partiallyCovered, 600, 800) }
        val report = stability.update(partiallyCovered, 600, 800)

        assertEquals(BoardState.STABLE, report.state)
    }

    @Test
    fun `a low-confidence board is consistent but never stable`() {
        val stability = BoardStability(params)
        val weak = detection(confidence = 0.44)

        var report = stability.update(weak, 600, 800)
        report = stability.update(weak, 600, 800)
        report = stability.update(weak, 600, 800)

        assertEquals(BoardState.UNSTABLE, report.state)
        assertFalse(report.stable)
        assertTrue("the reason names the confidence", report.reason!!.contains("confidence 0.44"))
        assertTrue(
            "the detection stays available for diagnostics",
            report.detection != null,
        )
    }

    @Test
    fun `a thumbnail-shaped board is never stable`() {
        val stability = BoardStability(params)
        // 60x60 px in a 600x800 frame is 0.0075 of the frame: a game-list card, not a board in play.
        val tiny = detection(width = 600, height = 800, size = 60.0)

        repeat(3) { stability.update(tiny, 600, 800) }
        val report = stability.update(tiny, 600, 800)

        assertEquals(BoardState.UNSTABLE, report.state)
        assertTrue(report.reason!!.contains("covers"))
    }

    @Test
    fun `a small movement is accepted as the same board`() {
        val stability = BoardStability(params)
        repeat(3) { stability.update(detection(), 600, 800) }

        val report = stability.update(detection(offset = 12.0), 600, 800)

        assertEquals(BoardState.STABLE, report.state)
        assertEquals(4, report.streak)
    }

    @Test
    fun `a temporary miss keeps the board, a sustained one loses it`() {
        val stability = BoardStability(params)
        repeat(3) { stability.update(detection(), 600, 800) }

        val firstMiss = stability.update(null, 600, 800)
        assertEquals(BoardState.UNSTABLE, firstMiss.state)
        assertTrue("the board is still remembered", firstMiss.detection != null)
        assertTrue(firstMiss.reason!!.contains("no board"))

        stability.update(null, 600, 800)
        val lost = stability.update(null, 600, 800)

        assertEquals(BoardState.LOST, lost.state)
        assertNull("the remembered geometry is dropped", lost.detection)
        assertFalse(lost.stable)
    }

    @Test
    fun `recovering after a miss becomes stable again`() {
        val stability = BoardStability(params)
        repeat(3) { stability.update(detection(), 600, 800) }
        stability.update(null, 600, 800)

        stability.update(detection(), 600, 800)
        stability.update(detection(), 600, 800)
        val report = stability.update(detection(), 600, 800)

        assertEquals(BoardState.STABLE, report.state)
        // A single missed frame does not throw the streak away - the board was still there before
        // and after it - so the consistent detections keep counting up.
        assertEquals(6, report.streak)
    }

    @Test
    fun `a resolution change resets the history instead of rejecting a jump`() {
        val stability = BoardStability(params)
        repeat(3) { stability.update(detection(), 600, 800) }

        // Rotation: same board size in a transposed frame. The quads are not comparable, so the
        // filter must not treat this as a 200 px jump.
        val report = stability.update(detection(), 800, 600)

        assertEquals(BoardState.UNSTABLE, report.state)
        assertEquals("a rotation starts a new streak", 1, report.streak)
        assertNull("a reset is not a rejection", report.reason?.takeIf { it.contains("corner jump") })
    }

    @Test
    fun `the first ever attempt starts in searching`() {
        val stability = BoardStability(params)

        val report = stability.update(null, 600, 800)

        assertEquals(BoardState.SEARCHING, report.state)
        assertNull(report.detection)
        assertNull(report.reason?.takeIf { it.contains("lost") })
    }

    @Test
    fun `reset forgets the board immediately`() {
        val stability = BoardStability(params)
        repeat(3) { stability.update(detection(), 600, 800) }

        stability.reset("capture stopped")

        assertEquals(BoardState.SEARCHING, stability.report.state)
        assertNull(stability.report.detection)
        assertEquals("capture stopped", stability.report.reason)
        assertFalse(stability.report.stable)
    }

    @Test
    fun `the report exposes the current detection's pockets`() {
        val pocket = Pocket(BoardPoint(0.045, 0.045), 0.04, 0.7)
        val stability = BoardStability(params)

        val report = stability.update(detection(pockets = BoardPockets(topLeft = pocket)), 600, 800)

        assertEquals(1, report.pockets.found)
        assertEquals(0.045, report.pockets.topLeft!!.center.x, 1e-9)
    }

    @Test
    fun `a pocketless quadrilateral can never become stable`() {
        val stability = BoardStability(params)

        repeat(4) { stability.update(detection(pockets = BoardPockets()), 600, 800) }
        val report = stability.update(detection(pockets = BoardPockets()), 600, 800)

        assertEquals(BoardState.UNSTABLE, report.state)
        assertTrue(report.reason!!.contains("pockets visible"))
    }
}
