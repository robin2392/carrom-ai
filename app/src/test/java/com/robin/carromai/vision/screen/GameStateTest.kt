package com.robin.carromai.vision.screen

import com.robin.carromai.vision.board.BoardPoint
import com.robin.carromai.vision.objects.DetectedObject
import com.robin.carromai.vision.objects.GameMode
import com.robin.carromai.vision.objects.ObjectOwner
import com.robin.carromai.vision.objects.ObjectReport
import com.robin.carromai.vision.objects.ObjectStatus
import com.robin.carromai.vision.objects.ObjectType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/**
 * The unified state: one frame, screen + board + objects, with UNKNOWN carried honestly.
 */
class GameStateTest {

    private fun obj(
        id: Int,
        type: ObjectType,
        x: Double,
        y: Double,
        owner: ObjectOwner = ObjectOwner.NONE,
        radius: Double = 0.024,
    ): DetectedObject = DetectedObject(
        id = id,
        type = type,
        center = BoardPoint(x, y),
        radius = radius,
        detectionConfidence = 0.95,
        classificationConfidence = 0.9,
        owner = owner,
    )

    private val myStriker = obj(0, ObjectType.STRIKER, 0.5, 0.84, ObjectOwner.MINE, 0.033)
    private val opponentStriker = obj(1, ObjectType.STRIKER, 0.5, 0.21, ObjectOwner.OPPONENT, 0.033)
    private val queen = obj(2, ObjectType.QUEEN, 0.5, 0.5)

    private fun report(
        objects: List<DetectedObject>,
        queen: DetectedObject? = null,
        striker: DetectedObject? = null,
        status: ObjectStatus = ObjectStatus.READY,
        mode: GameMode = GameMode.UNKNOWN,
    ): ObjectReport = ObjectReport(
        status = status,
        objects = objects,
        queen = queen,
        striker = striker,
        unknown = objects.filter { it.type == ObjectType.UNKNOWN },
        reference = null,
        candidateCount = objects.size,
        maskRatio = 0.04,
        detectNanos = 1_000_000L,
        myStriker = objects.firstOrNull { it.owner == ObjectOwner.MINE },
        opponentStriker = objects.firstOrNull { it.owner == ObjectOwner.OPPONENT },
        mode = mode,
    )

    /** A synthetic 200x430 frame: gold plate top-left, dark right plate, bright slider, no banner. */
    private fun syntheticFrame(): ByteBuffer {
        val width = 200
        val height = 430
        val buffer = ByteBuffer.allocate(width * height * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val fx = x.toDouble() / width
                val fy = y.toDouble() / height
                val colour = when {
                    fy < 0.25 && fx < 0.34 -> intArrayOf(232, 190, 74)
                    fy in 0.845..0.915 && fx in 0.18..0.84 -> intArrayOf(215, 215, 215)
                    else -> intArrayOf(60, 20, 10)
                }
                val offset = (y * width + x) * 4
                buffer.put(offset, colour[0].toByte())
                buffer.put(offset + 1, colour[1].toByte())
                buffer.put(offset + 2, colour[2].toByte())
                buffer.put(offset + 3, 0xFF.toByte())
            }
        }
        return buffer
    }

    private fun screenState(frame: ByteBuffer = syntheticFrame()): ScreenState =
        FullScreenAnalyzer().analyze(frame, 200, 430, 200 * 4, boardPlayableTop = 0.28)

    @Test
    fun `screen and board results are joined into one state for the same frame`() {
        val screen = screenState()
        val objects = report(listOf(myStriker, queen), queen = queen, striker = myStriker)
        val stamp = 123_456_789L
        val state = GameState.from(screen, null, objects, frameTimestampNanos = stamp)

        assertSame(screen, state.screen)
        assertSame(objects, state.objects)
        assertEquals(stamp, state.frameTimestampNanos)
        assertEquals(ObjectType.QUEEN, state.objects?.queen?.type)
    }

    @Test
    fun `the user's slot and the highlighted plate produce a turn`() {
        val state = GameState.from(screenState(), null, report(listOf(queen), queen))
        assertEquals(PlayerSlot.TOP_LEFT, state.userSlot)
        assertEquals(ActiveTurn.USER, state.activeTurn)
        assertTrue(state.activeTurnConfidence > 0.5)
        assertTrue(state.turnKnown)
    }

    @Test
    fun `without a screen the turn is unknown, not defaulted`() {
        val state = GameState.from(null, null, report(listOf(queen), queen))
        assertEquals(ActiveTurn.UNKNOWN, state.activeTurn)
        assertEquals(0.0, state.activeTurnConfidence, 1e-9)
        assertNull(state.topLeftPlayer)
        assertFalse(state.turnKnown)
    }

    @Test
    fun `strikers come from the object report's own ownership`() {
        val objects = report(listOf(myStriker, opponentStriker, queen), queen = queen, striker = myStriker)
        val state = GameState.from(null, null, objects)
        assertNotNull(state.myStriker)
        assertNotNull(state.opponentStriker)
        assertEquals(ObjectOwner.MINE, state.myStriker?.owner)
        assertEquals(ObjectOwner.OPPONENT, state.opponentStriker?.owner)
        assertEquals(0.84, state.myStriker!!.center.y, 1e-9)
        assertEquals(0.21, state.opponentStriker!!.center.y, 1e-9)
    }

    @Test
    fun `a mid-board striker is carried as ambiguous, never as owned`() {
        val ambiguous = obj(0, ObjectType.STRIKER, 0.84, 0.46, ObjectOwner.UNKNOWN, 0.035)
        val state = GameState.from(null, null, report(listOf(ambiguous, queen), queen = queen, striker = ambiguous))
        assertNull(state.myStriker)
        assertNull(state.opponentStriker)
        assertEquals(1, state.ambiguousObjects.size)
        assertFalse(state.ambiguousObjects.isEmpty())
    }

    @Test
    fun `queen state distinguishes on-board, not-visible and unknown`() {
        val onBoard = GameState.from(null, null, report(listOf(queen), queen))
        assertEquals(QueenState.ON_BOARD, onBoard.queenState)

        val notVisible = GameState.from(null, null, report(listOf(myStriker), null, myStriker))
        assertEquals(QueenState.NOT_VISIBLE, notVisible.queenState)

        val unknown = GameState.from(null, null, report(emptyList(), status = ObjectStatus.NO_BOARD))
        assertEquals(QueenState.UNKNOWN, unknown.queenState)
        val nothing = GameState.from(null, null, null)
        assertEquals(QueenState.UNKNOWN, nothing.queenState)
    }

    @Test
    fun `an empty board with no objects still reports the mode it was read under`() {
        val state = GameState.from(null, null, report(emptyList(), status = ObjectStatus.EMPTY, mode = GameMode.CARROM))
        assertEquals(GameMode.CARROM, state.gameMode)
        assertEquals(ObjectStatus.EMPTY, state.objects?.status)
    }

    @Test
    fun `overall confidence falls as evidence disappears`() {
        val full = GameState.from(screenState(), null, report(listOf(myStriker, queen), queen, myStriker))
        val noTurn = GameState.from(null, null, report(listOf(myStriker, queen), queen, myStriker))
        val nothing = GameState.from(null, null, null)

        assertTrue(full.overallConfidence > noTurn.overallConfidence)
        assertTrue(noTurn.overallConfidence > nothing.overallConfidence)
        assertEquals(0.0, nothing.overallConfidence, 1e-9)
    }

    @Test
    fun `unknown propagates rather than inventing counts`() {
        val state = GameState.from(null, null, report(listOf(queen), queen))
        assertNull(state.userRemainingCoins)
        assertNull(state.opponentRemainingCoins)
        assertEquals(PuckColour.UNKNOWN, state.playerColorMapping.userColour)
        assertFalse(state.playerColorMapping.established)
    }
}
