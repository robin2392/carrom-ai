package com.robin.carromai.vision.screen

import com.robin.carromai.vision.board.BoardPoint
import com.robin.carromai.vision.objects.CoinAccent
import com.robin.carromai.vision.objects.CoinAccents
import com.robin.carromai.vision.objects.DetectedObject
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

/**
 * The colour-mapping model.
 *
 * The point of these tests is that the model refuses to invent ownership: seeing both coin groups
 * proves the board has two sides, not whose they are, and no amount of turn alternation changes that.
 */
class PlayerColorMappingTest {

    private fun coin(id: Int, type: ObjectType, x: Double = 0.5, y: Double = 0.5): DetectedObject =
        DetectedObject(
            id = id,
            type = type,
            center = BoardPoint(x, y),
            radius = 0.024,
            detectionConfidence = 0.95,
            classificationConfidence = 0.93,
        )

    private fun report(objects: List<DetectedObject>, queen: DetectedObject? = null): ObjectReport =
        ObjectReport(
            status = if (objects.isEmpty()) ObjectStatus.EMPTY else ObjectStatus.READY,
            objects = objects,
            queen = queen,
            striker = null,
            unknown = objects.filter { it.type == ObjectType.UNKNOWN },
            reference = null,
            candidateCount = objects.size,
            maskRatio = 0.05,
            detectNanos = 1_000_000L,
        )

    private val bothGroups = report(
        listOf(
            coin(0, ObjectType.WHITE_COIN, 0.3, 0.3),
            coin(1, ObjectType.WHITE_COIN, 0.4, 0.3),
            coin(2, ObjectType.BLACK_COIN, 0.6, 0.3),
        ),
    )

    @Test
    fun `both groups visible is not ownership`() {
        val mapping = PlayerColorMapping.derive(bothGroups)
        assertFalse(mapping.established)
        assertEquals(PuckColour.UNKNOWN, mapping.userColour)
        assertEquals(MappingSource.NONE, mapping.source)
        assertEquals(0.0, mapping.confidence, 1e-9)
        assertTrue(mapping.evidence.any { it.contains("on board: 2 brighter-group, 1 darker-group") })
    }

    @Test
    fun `only one group visible is reported as such`() {
        val oneGroup = report(listOf(coin(0, ObjectType.WHITE_COIN, 0.3, 0.3)))
        val mapping = PlayerColorMapping.derive(oneGroup)
        assertFalse(mapping.established)
        assertTrue(mapping.evidence.any { it.contains("only one group") })
    }

    @Test
    fun `the queen is never assigned to a player`() {
        val queen = coin(9, ObjectType.QUEEN, 0.5, 0.5)
        val mapping = PlayerColorMapping.derive(report(bothGroups.objects, queen))
        assertFalse(mapping.established)
        assertEquals(PuckColour.QUEEN, PuckColour.of(ObjectType.QUEEN))
        assertTrue(mapping.userColour != PuckColour.QUEEN && mapping.opponentColour != PuckColour.QUEEN)
    }

    @Test
    fun `an explicit source establishes the mapping`() {
        val mapping = PlayerColorMapping.derive(
            objects = bothGroups,
            source = MappingSource.EXPLICIT,
            explicitUser = PuckColour.BRIGHTER_GROUP,
            explicitOpponent = PuckColour.DARKER_GROUP,
        )
        assertTrue(mapping.established)
        assertEquals(PuckColour.BRIGHTER_GROUP, mapping.userColour)
        assertEquals(MappingSource.EXPLICIT, mapping.source)
        assertTrue(mapping.confidence > 0.5)
    }

    @Test
    fun `a declared source without colours is still unknown`() {
        val mapping = PlayerColorMapping.derive(bothGroups, source = MappingSource.EXPLICIT)
        assertFalse(mapping.established)
    }

    @Test
    fun `an established mapping survives alternating turns`() {
        val established = PlayerColorMapping.derive(
            bothGroups,
            MappingSource.EXPLICIT,
            PuckColour.BRIGHTER_GROUP,
            PuckColour.DARKER_GROUP,
        )
        // Same board, next frame (the other player's turn): nothing about the mapping may change.
        val next = PlayerColorMapping.retain(established, PlayerColorMapping.derive(bothGroups))
        assertEquals(established.userColour, next.userColour)
        assertEquals(established.opponentColour, next.opponentColour)
        assertSame(established, next)
    }

    @Test
    fun `an unestablished mapping stays unestablished`() {
        val held = PlayerColorMapping.retain(PlayerColorMapping.UNKNOWN, PlayerColorMapping.derive(bothGroups))
        assertFalse(held.established)
    }

    @Test
    fun `no board means no colour evidence`() {
        val mapping = PlayerColorMapping.derive(null)
        assertEquals(MappingSource.NONE, mapping.source)
        assertTrue(mapping.evidence.any { it.contains("no board") })
    }

    @Test
    fun `coin types map onto the two groups and the queen`() {
        assertEquals(PuckColour.BRIGHTER_GROUP, PuckColour.of(ObjectType.WHITE_COIN))
        assertEquals(PuckColour.DARKER_GROUP, PuckColour.of(ObjectType.BLACK_COIN))
        assertEquals(PuckColour.QUEEN, PuckColour.of(ObjectType.QUEEN))
        assertEquals(PuckColour.UNKNOWN, PuckColour.of(ObjectType.UNKNOWN))
        assertEquals(PuckColour.UNKNOWN, PuckColour.of(ObjectType.STRIKER))
    }

    @Test
    fun `the game state never reports remaining coins without an owned mapping`() {
        val state = GameState.from(screen = null, board = null, objects = bothGroups)
        assertFalse(state.playerColorMapping.established)
        assertNull(state.userRemainingCoins)
        assertNull(state.opponentRemainingCoins)
        assertNotNull(state.playerColorMapping)
    }

    private fun accents(brighter: CoinAccent, darker: CoinAccent): CoinAccents =
        CoinAccents(brighter, darker, 0.30, 0.02, 0.02, 0.30, coins = 4)

    @Test
    fun `the HUD puck icons establish ownership`() {
        val mapping = PlayerColorMapping.derive(
            objects = bothGroups,
            userPuck = PuckAccent.GREEN,
            opponentPuck = PuckAccent.RED,
            accents = accents(CoinAccent.GREEN, CoinAccent.RED),
        )
        assertTrue(mapping.established)
        assertEquals(PuckColour.BRIGHTER_GROUP, mapping.userColour)
        assertEquals(PuckColour.DARKER_GROUP, mapping.opponentColour)
        assertEquals(MappingSource.HUD_ICON, mapping.source)
    }

    @Test
    fun `icons naming the same group establish nothing`() {
        val mapping = PlayerColorMapping.derive(
            objects = bothGroups,
            userPuck = PuckAccent.GREEN,
            opponentPuck = PuckAccent.GREEN,
            accents = accents(CoinAccent.GREEN, CoinAccent.RED),
        )
        assertFalse(mapping.established)
        assertTrue(mapping.evidence.any { it.contains("same") || it.contains("tell the players apart") })
    }

    @Test
    fun `an icon whose colour no board group wears establishes nothing`() {
        val mapping = PlayerColorMapping.derive(
            objects = bothGroups,
            userPuck = PuckAccent.GREEN,
            opponentPuck = PuckAccent.RED,
            accents = accents(CoinAccent.NEUTRAL, CoinAccent.NEUTRAL),
        )
        assertFalse(mapping.established)
    }

    @Test
    fun `a manual answer beats the HUD reading`() {
        val mapping = PlayerColorMapping.derive(
            objects = bothGroups,
            userPuck = PuckAccent.GREEN,
            opponentPuck = PuckAccent.RED,
            accents = accents(CoinAccent.GREEN, CoinAccent.RED),
            manualUser = PuckColour.DARKER_GROUP,
        )
        assertTrue(mapping.established)
        assertEquals(PuckColour.DARKER_GROUP, mapping.userColour)
        assertEquals(PuckColour.BRIGHTER_GROUP, mapping.opponentColour)
        assertEquals(MappingSource.MANUAL, mapping.source)
    }

    @Test
    fun `manual colours carry into the game state and its counts`() {
        val state = GameState.from(
            screen = null,
            board = null,
            objects = bothGroups,
            manualColors = ManualColors(user = PuckColour.BRIGHTER_GROUP),
        )
        assertTrue(state.playerColorMapping.established)
        assertEquals(PuckColour.BRIGHTER_GROUP, state.userCoinColour)
        assertEquals(PuckColour.DARKER_GROUP, state.opponentCoinColour)
        assertEquals(2, state.userRemainingCoins)
        assertEquals(1, state.opponentRemainingCoins)
    }

    @Test
    fun `clearing the manual answer releases the mapping`() {
        val manual = PlayerColorMapping.derive(bothGroups, manualUser = PuckColour.BRIGHTER_GROUP)
        assertEquals(MappingSource.MANUAL, manual.source)
        val next = GameState.from(null, null, bothGroups, previousMapping = manual)
        assertFalse("a released manual answer must not stick", next.playerColorMapping.established)
        assertNull(next.userRemainingCoins)
    }
}
