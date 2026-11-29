package com.robin.carromai.vision.screen

import com.robin.carromai.vision.board.BoardDetection
import com.robin.carromai.vision.board.BoardPoint
import com.robin.carromai.vision.board.BoardPockets
import com.robin.carromai.vision.board.BoardQuad
import com.robin.carromai.vision.board.Homography
import com.robin.carromai.vision.board.PlayableSource
import com.robin.carromai.vision.objects.BaselineStriker
import com.robin.carromai.vision.objects.ObjectParams
import com.robin.carromai.vision.shots.ShotGeometry
import com.robin.carromai.vision.shots.ShotParams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The player's baseline is derived, not assumed.
 *
 * Every case builds a board quad in **screen** coordinates and paints one dark striker-sized disc on
 * the baseline under test, then asks the real detector and the real baseline scan where the player's
 * side and striker are.
 */
class PlayerSideTest {

    private val params = ObjectParams()

    /** A board whose [side] edge is the one nearest the bottom of the screen. */
    private fun detection(side: PlayerSide): BoardDetection {
        val playable = when (side) {
            PlayerSide.BOTTOM -> BoardQuad(
                BoardPoint(100.0, 100.0),
                BoardPoint(500.0, 100.0),
                BoardPoint(500.0, 500.0),
                BoardPoint(100.0, 500.0),
            )
            PlayerSide.RIGHT -> BoardQuad(
                BoardPoint(100.0, 100.0),
                BoardPoint(100.0, 500.0),
                BoardPoint(500.0, 500.0),
                BoardPoint(500.0, 100.0),
            )
            PlayerSide.TOP -> BoardQuad(
                BoardPoint(100.0, 500.0),
                BoardPoint(500.0, 500.0),
                BoardPoint(500.0, 100.0),
                BoardPoint(100.0, 100.0),
            )
            PlayerSide.LEFT -> BoardQuad(
                BoardPoint(500.0, 100.0),
                BoardPoint(100.0, 100.0),
                BoardPoint(100.0, 500.0),
                BoardPoint(500.0, 500.0),
            )
            PlayerSide.UNKNOWN -> BoardQuad(
                BoardPoint(100.0, 100.0),
                BoardPoint(500.0, 100.0),
                BoardPoint(500.0, 500.0),
                BoardPoint(100.0, 500.0),
            )
        }
        val outer = BoardQuad(
            BoardPoint(80.0, 80.0),
            BoardPoint(520.0, 80.0),
            BoardPoint(520.0, 520.0),
            BoardPoint(80.0, 520.0),
        )
        val boardToScreen = Homography.squareToQuad(playable)!!
        return BoardDetection(
            outer = outer,
            playable = playable,
            playableSource = PlayableSource.INNER_BOUNDARY,
            confidence = 0.9,
            pockets = BoardPockets(),
            detectionWidth = 600,
            detectionHeight = 600,
            warpSize = 200,
            screenToBoard = boardToScreen.inverse()!!,
            boardToScreen = boardToScreen,
            detectNanos = 1_000_000L,
            candidateCount = 1,
        )
    }

    // --- Side detection ---------------------------------------------------------------------

    @Test
    fun `every baseline is named from a striker standing on it`() {
        val onSide = mapOf(
            PlayerSide.BOTTOM to BoardPoint(0.50, 0.84),
            PlayerSide.TOP to BoardPoint(0.50, 0.16),
            PlayerSide.LEFT to BoardPoint(0.16, 0.50),
            PlayerSide.RIGHT to BoardPoint(0.84, 0.50),
        )
        onSide.forEach { (side, point) ->
            val evidence = PlayerSideDetector.resolve(
                strikers = listOf(point),
                detection = detection(PlayerSide.BOTTOM),
            )
            assertEquals("striker at $point", side, evidence.side)
        }
    }

    @Test
    fun `two occupied baselines are ambiguous, not guessed`() {
        val evidence = PlayerSideDetector.resolve(
            strikers = listOf(BoardPoint(0.5, 0.84), BoardPoint(0.5, 0.16)),
            detection = detection(PlayerSide.BOTTOM),
        )

        assertEquals(PlayerSide.UNKNOWN, evidence.side)
        assertTrue(evidence.evidence.first().contains("cannot be told apart"))
    }

    @Test
    fun `a mid-board striker does not name a side`() {
        val evidence = PlayerSideDetector.resolve(
            strikers = listOf(BoardPoint(0.5, 0.5)),
            detection = null,
            layout = null,
        )

        assertEquals(PlayerSide.UNKNOWN, evidence.side)
    }

    @Test
    fun `a striker in the corner overlap of two bands is one striker on the player's edge`() {
        // Measured on the reported live board: the striker was parked at X=0.225 on the bottom line,
        // which is also inside the left band (|0.225 - 0.20| = 0.025 <= 0.09). Counting *bands* called
        // that two occupied baselines and refused to plan; it is one striker standing near the corner.
        val evidence = PlayerSideDetector.resolve(
            strikers = listOf(BoardPoint(0.225, 0.840)),
            detection = detection(PlayerSide.BOTTOM),
        )

        assertEquals(PlayerSide.BOTTOM, evidence.side)
        assertTrue(evidence.evidence.first(), evidence.evidence.first().contains("corner"))
        assertTrue("tie-break confidence", evidence.confidence <= 0.80)
    }

    @Test
    fun `a corner striker with no board still names no side`() {
        val evidence = PlayerSideDetector.resolve(
            strikers = listOf(BoardPoint(0.225, 0.840)),
            detection = null,
            layout = null,
        )

        assertEquals(PlayerSide.UNKNOWN, evidence.side)
        assertTrue(evidence.evidence.first(), evidence.evidence.first().contains("overlap"))
    }

    @Test
    fun `two strikers in the same corner overlap are still one baseline`() {
        // Both discs sit in the bottom/left overlap, so they cannot name two different baselines.
        val evidence = PlayerSideDetector.resolve(
            strikers = listOf(BoardPoint(0.225, 0.840), BoardPoint(0.235, 0.850)),
            detection = detection(PlayerSide.BOTTOM),
        )

        assertEquals(PlayerSide.BOTTOM, evidence.side)
    }

    @Test
    fun `no board and no layout means no side`() {
        val evidence = PlayerSideDetector.resolve(strikers = emptyList())

        assertEquals(PlayerSide.UNKNOWN, evidence.side)
        assertTrue(evidence.evidence.first().contains("no board"))
    }

    // --- Baseline scan on all four sides ----------------------------------------------------

    /** A 200x200 white warp with one dark striker-sized disc painted on [side]'s baseline. */
    private fun warpWithStriker(side: PlayerSide): ByteArray {
        val size = 200
        val bytes = ByteArray(size * size * 3) { 210.toByte() }
        val (cx, cy) = when (side) {
            PlayerSide.BOTTOM -> 100 to 160
            PlayerSide.TOP -> 100 to 40
            PlayerSide.LEFT -> 40 to 100
            PlayerSide.RIGHT -> 160 to 100
            PlayerSide.UNKNOWN -> 100 to 100
        }
        val radius = 7
        for (y in 0 until size) {
            for (x in 0 until size) {
                val dx = x - cx
                val dy = y - cy
                if (dx * dx + dy * dy > radius * radius) continue
                val offset = (y * size + x) * 3
                bytes[offset] = 30
                bytes[offset + 1] = 30
                bytes[offset + 2] = 30
            }
        }
        return bytes
    }

    @Test
    fun `the striker is found on the baseline it stands on`() {
        val coinRadius = 0.024
        PlayerSide.entries
            .filter { it != PlayerSide.UNKNOWN }
            .forEach { side ->
                val scan = BaselineStriker.find(
                    width = 200,
                    height = 200,
                    bgr = warpWithStriker(side),
                    coinRadius = coinRadius,
                    params = params,
                    side = side,
                )
                assertNotNull("$side: ${scan.summary()}", scan.found)
                assertEquals("scan reports its side", side, scan.side)
                val center = scan.found!!.center
                when (side) {
                    PlayerSide.BOTTOM -> assertEquals(0.80, center.y, 0.02)
                    PlayerSide.TOP -> assertEquals(0.20, center.y, 0.02)
                    PlayerSide.LEFT -> assertEquals(0.20, center.x, 0.02)
                    PlayerSide.RIGHT -> assertEquals(0.80, center.x, 0.02)
                    PlayerSide.UNKNOWN -> Unit
                }
            }
    }

    @Test
    fun `a striker-sized disc on another baseline is not this side's striker`() {
        // A disc on the top baseline, searched from the bottom: its band holds no dark pixel at all.
        val scan = BaselineStriker.find(
            width = 200,
            height = 200,
            bgr = warpWithStriker(PlayerSide.TOP),
            coinRadius = 0.024,
            params = params,
            side = PlayerSide.BOTTOM,
        )

        assertNull(scan.found)
        assertTrue(scan.notes.any { it.contains("no dark pixels") })
    }

    @Test
    fun `an unknown side refuses to scan instead of guessing the bottom`() {
        val scan = BaselineStriker.find(
            width = 200,
            height = 200,
            bgr = warpWithStriker(PlayerSide.BOTTOM),
            coinRadius = 0.024,
            params = params,
            side = PlayerSide.UNKNOWN,
        )

        assertNull(scan.found)
        assertTrue(scan.notes.any { it.contains("side is unknown") })
    }

    // --- Side-aware placement ---------------------------------------------------------------

    private val shotParams = ShotParams()

    @Test
    fun `placement constrains the correct coordinate on every baseline`() {
        val contact = BoardPoint(0.5, 0.4)

        val bottom = ShotGeometry.strikerPlacement(
            contact = contact,
            coinDirection = BoardPoint(0.0, -1.0),
            side = PlayerSide.BOTTOM,
            baseline = shotParams.baselineY,
            minAlong = shotParams.baselineMinX,
            maxAlong = shotParams.baselineMaxX,
        )
        assertEquals(0.80, bottom.y, 1e-9)
        assertEquals(0.5, bottom.x, 1e-9)

        val top = ShotGeometry.strikerPlacement(
            contact = BoardPoint(0.5, 0.6),
            coinDirection = BoardPoint(0.0, 1.0),
            side = PlayerSide.TOP,
            baseline = 0.20,
            minAlong = shotParams.baselineMinX,
            maxAlong = shotParams.baselineMaxX,
        )
        assertEquals(0.20, top.y, 1e-9)
        assertEquals(0.5, top.x, 1e-9)
    }

    @Test
    fun `a right baseline varies Y and fixes X`() {
        val placement = ShotGeometry.strikerPlacement(
            contact = BoardPoint(0.4, 0.5),
            coinDirection = BoardPoint(-1.0, 0.0),
            side = PlayerSide.RIGHT,
            baseline = 0.80,
            minAlong = shotParams.baselineMinX,
            maxAlong = shotParams.baselineMaxX,
        )

        assertEquals(0.80, placement.x, 1e-9)
        assertEquals(0.50, placement.y, 1e-9)
    }

    @Test
    fun `a left baseline varies Y and fixes X`() {
        val placement = ShotGeometry.strikerPlacement(
            contact = BoardPoint(0.6, 0.5),
            coinDirection = BoardPoint(1.0, 0.0),
            side = PlayerSide.LEFT,
            baseline = 0.20,
            minAlong = shotParams.baselineMinX,
            maxAlong = shotParams.baselineMaxX,
        )

        assertEquals(0.20, placement.x, 1e-9)
        assertEquals(0.50, placement.y, 1e-9)
    }

    @Test
    fun `the measured coordinate is trusted only on its own baseline`() {
        assertEquals(
            0.84,
            ShotGeometry.legalBaseline(0.84, PlayerSide.BOTTOM, shotParams),
            1e-9,
        )
        assertEquals(
            shotParams.baselineInset,
            ShotGeometry.legalBaseline(0.84, PlayerSide.TOP, shotParams),
            1e-9,
        )
        assertEquals(
            0.84,
            ShotGeometry.legalBaseline(0.84, PlayerSide.RIGHT, shotParams),
            1e-9,
        )
        assertEquals(
            shotParams.baselineInset,
            ShotGeometry.legalBaseline(0.84, PlayerSide.LEFT, shotParams),
            1e-9,
        )
    }

    @Test
    fun `a right baseline band contains the right baseline only`() {
        val onRight = BoardPoint(0.84, 0.5)
        val onBottom = BoardPoint(0.5, 0.84)

        assertTrue(PlayerSide.RIGHT.onBaseline(onRight, 0.20, 0.09, 0.06))
        assertTrue(!PlayerSide.RIGHT.onBaseline(onBottom, 0.20, 0.09, 0.06))
        assertTrue(PlayerSide.BOTTOM.onBaseline(onBottom, 0.20, 0.09, 0.06))
        assertTrue(PlayerSide.LEFT.onBaseline(BoardPoint(0.16, 0.5), 0.20, 0.09, 0.06))
        assertTrue(PlayerSide.TOP.onBaseline(BoardPoint(0.5, 0.16), 0.20, 0.09, 0.06))
    }
}
