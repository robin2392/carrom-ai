package com.robin.carromai.vision.shots

import com.robin.carromai.vision.board.BoardCorner
import com.robin.carromai.vision.objects.DiscOwner
import com.robin.carromai.vision.objects.ObjectType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Scoring: the weights are a design choice, so the tests pin the *ordering* they must produce, not a
 * brittle exact number.
 */
class ShotScorerTest {

    private val params = ShotParams()

    @Test
    fun `straightness falls off with the cut`() {
        assertEquals(1.0, ShotScorer.straightness(0.0), 1e-9)
        assertEquals(0.25, ShotScorer.straightness(60.0), 1e-9)
        assertEquals(0.0, ShotScorer.straightness(90.0), 1e-9)
    }

    @Test
    fun `clearance saturates and never goes negative`() {
        assertEquals(0.0, ShotScorer.clearanceFactor(-0.02, params), 1e-9)
        assertEquals(0.5, ShotScorer.clearanceFactor(0.025, params), 1e-9)
        assertEquals(1.0, ShotScorer.clearanceFactor(0.5, params), 1e-9)
    }

    @Test
    fun `own coins outrank neutral, queen and opponent coins`() {
        val mine = ShotScorer.priorityOf(DiscOwner.MINE)
        val neutral = ShotScorer.priorityOf(DiscOwner.UNKNOWN)
        val queen = ShotScorer.priorityOf(DiscOwner.QUEEN)
        val theirs = ShotScorer.priorityOf(DiscOwner.OPPONENT)

        assertTrue(mine > neutral)
        assertTrue(neutral > queen)
        assertTrue(queen > theirs)
    }

    @Test
    fun `a straight shot scores above an otherwise identical cut shot`() {
        val straight = ShotFixtures.solution(cutDegrees = 0.0)
        val cut = ShotFixtures.solution(cutDegrees = 60.0)

        assertTrue(ShotScorer.score(straight, params) > ShotScorer.score(cut, params))
    }

    @Test
    fun `clearance and pocket evidence move the score`() {
        val base = ShotScorer.score(ShotFixtures.solution(margin = 0.02), params)
        val roomy = ShotScorer.score(ShotFixtures.solution(margin = 0.10), params)

        assertTrue(roomy > base)
    }

    @Test
    fun `ranking prefers the player's own coin when the geometry is identical`() {
        val ranked = ShotScorer.rank(
            solutions = listOf(
                ShotFixtures.solution(coinId = 2, type = ObjectType.BLACK_COIN, owner = DiscOwner.OPPONENT),
                ShotFixtures.solution(coinId = 1, type = ObjectType.WHITE_COIN, owner = DiscOwner.MINE),
            ),
            params = params,
        )

        assertEquals(1, ranked.first().targetCoinId)
        assertEquals(DiscOwner.MINE, ranked.first().targetOwner)
        assertEquals(1.0, ShotScorer.priorityOf(ranked.first().targetOwner), 1e-9)
    }

    @Test
    fun `ranking is deterministic for the same board`() {
        val solutions = listOf(
            ShotFixtures.solution(coinId = 3, corner = BoardCorner.TOP_RIGHT),
            ShotFixtures.solution(coinId = 1, corner = BoardCorner.TOP_LEFT),
            ShotFixtures.solution(coinId = 2, corner = BoardCorner.BOTTOM_LEFT),
        )

        val forward = ShotScorer.rank(solutions, params).map { it.describe() }
        val reversed = ShotScorer.rank(solutions.reversed(), params).map { it.describe() }

        assertEquals(forward, reversed)
    }

    @Test
    fun `ranking returns at most three plans`() {
        val solutions = (1..5).map {
            ShotFixtures.solution(coinId = it, corner = BoardCorner.entries[(it - 1) % 4])
        }

        assertEquals(params.topPlans, ShotScorer.rank(solutions, params).size)
        assertEquals(3, params.topPlans)
    }

    @Test
    fun `a queen plan is flagged as needing a cover and says it is not enforced`() {
        val plan = ShotScorer.plan(ShotFixtures.solution(type = ObjectType.QUEEN), params)

        assertTrue(plan.queenCoverRequired)
        assertTrue(plan.notes.any { it.contains("cover") })
        assertTrue(plan.notes.any { it.contains("does not enforce") })
    }

    @Test
    fun `confidence is a bounded planning number, not a pot probability`() {
        val plan = ShotScorer.plan(ShotFixtures.solution(), params)

        assertTrue(plan.confidence in 0.0..1.0)
        assertTrue("confidence must not be presented as certainty", plan.confidence < 1.0)
        assertTrue(plan.score in 0.0..1.0)
    }

    @Test
    fun `power is carried through from the solver, not recomputed here`() {
        val plan = ShotScorer.plan(ShotFixtures.solution(power = 0.72), params)

        assertEquals(0.72, plan.power, 1e-9)
    }

    @Test
    fun `an opponent-coloured plan carries the opponent owner into the plan`() {
        val plan = ShotScorer.plan(
            ShotFixtures.solution(type = ObjectType.BLACK_COIN, owner = DiscOwner.OPPONENT),
            params,
        )

        assertEquals(DiscOwner.OPPONENT, plan.targetOwner)
        assertTrue(plan.notes.any { it.contains("opponent coin") })
    }
}
