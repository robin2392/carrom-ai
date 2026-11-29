package com.robin.carromai.vision.objects

import com.robin.carromai.vision.board.BoardPoint
import com.robin.carromai.vision.screen.MappingSource
import com.robin.carromai.vision.screen.PlayerColorMapping
import com.robin.carromai.vision.screen.PuckColour
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Resolved ownership, per disc: the fix for the acceptance defect where the planner recommended the
 * opponent's coin. Ownership is decided **for each disc** from the manual configuration, not from the
 * classifier's relative colour name.
 */
class DiscOwnershipTest {

    private fun manual(user: PuckColour, opponent: PuckColour = user.other): PlayerColorMapping =
        PlayerColorMapping(user, opponent, MappingSource.MANUAL, 0.95, listOf("test"))

    private fun disc(id: Int, type: ObjectType): DetectedObject = DetectedObject(
        id = id,
        type = type,
        center = BoardPoint(0.4 + id * 0.05, 0.5),
        radius = 0.024,
        detectionConfidence = 0.95,
        classificationConfidence = 0.9,
    )

    @Test
    fun `brighter is mine and darker is the opponent's`() {
        val discs = DiscOwnership.resolve(
            listOf(disc(1, ObjectType.WHITE_COIN), disc(2, ObjectType.BLACK_COIN)),
            manual(PuckColour.BRIGHTER_GROUP),
        )

        assertEquals(DiscOwner.MINE, discs[0].owner)
        assertEquals(DiscOwner.OPPONENT, discs[1].owner)
    }

    @Test
    fun `the configuration can name the darker group as mine`() {
        val discs = DiscOwnership.resolve(
            listOf(disc(1, ObjectType.WHITE_COIN), disc(2, ObjectType.BLACK_COIN)),
            manual(PuckColour.DARKER_GROUP),
        )

        assertEquals(DiscOwner.OPPONENT, discs[0].owner)
        assertEquals(DiscOwner.MINE, discs[1].owner)
    }

    @Test
    fun `an unestablished mapping leaves every coin unknown, never mine`() {
        val discs = DiscOwnership.resolve(
            listOf(disc(1, ObjectType.WHITE_COIN), disc(2, ObjectType.BLACK_COIN)),
            PlayerColorMapping.UNKNOWN,
        )

        assertTrue(discs.all { it.owner == DiscOwner.UNKNOWN })
    }

    @Test
    fun `the queen is its own owner whoever owns the coins`() {
        val discs = DiscOwnership.resolve(
            listOf(disc(1, ObjectType.QUEEN), disc(2, ObjectType.WHITE_COIN)),
            manual(PuckColour.BRIGHTER_GROUP),
        )

        assertEquals(DiscOwner.QUEEN, discs[0].owner)
        assertEquals(PuckColour.QUEEN, discs[0].group)
        assertEquals(DiscOwner.MINE, discs[1].owner)
    }

    @Test
    fun `a striker is not a target and resolves to unknown`() {
        val discs = DiscOwnership.resolve(listOf(disc(1, ObjectType.STRIKER)), manual(PuckColour.BRIGHTER_GROUP))

        assertEquals(DiscOwner.UNKNOWN, discs.single().owner)
    }

    @Test
    fun `the diagnostic line reports the resolved counts and the source`() {
        val mapping = manual(PuckColour.BRIGHTER_GROUP)
        val discs = DiscOwnership.resolve(
            listOf(
                disc(1, ObjectType.WHITE_COIN),
                disc(2, ObjectType.BLACK_COIN),
                disc(3, ObjectType.QUEEN),
                disc(4, ObjectType.UNKNOWN),
            ),
            mapping,
        )

        val line = DiscOwnership.describe(discs, mapping)

        assertTrue(line, line.contains("mine=1"))
        assertTrue(line, line.contains("opponent=1"))
        assertTrue(line, line.contains("queen=1"))
        assertTrue(line, line.contains("unknown=1"))
        assertTrue(line, line.contains("source=manual-colors") || line.contains("source=MANUAL") || line.contains("manual"))
        assertTrue(DiscOwnership.isManual(mapping))
    }

    @Test
    fun `a measured mapping is not reported as manual`() {
        val measured = PlayerColorMapping(
            PuckColour.BRIGHTER_GROUP,
            PuckColour.DARKER_GROUP,
            MappingSource.EXPLICIT,
            0.8,
            listOf("test"),
        )

        assertFalse(DiscOwnership.isManual(measured))
        assertEquals(
            DiscOwner.MINE,
            DiscOwnership.resolve(listOf(disc(1, ObjectType.WHITE_COIN)), measured).single().owner,
        )
    }
}
