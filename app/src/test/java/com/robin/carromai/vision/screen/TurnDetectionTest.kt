package com.robin.carromai.vision.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Turn detection: the rules that turn HUD measurements into USER / OPPONENT / UNKNOWN.
 *
 * The measurements are supplied directly, because the question here is the *decision*, not the
 * pixels (those are covered by `ScreenSamplerTest` and the real-device probe).
 */
class TurnDetectionTest {

    private fun plate(
        slot: PlayerSlot,
        gold: Double,
        threshold: Double = 0.10,
        rect: ScreenRect = ScreenRect.of(0.0, 0.0, 0.3, 0.2),
    ): PlayerHud = PlayerHud(
        slot = slot,
        plate = rect,
        goldShare = gold,
        brightShare = gold,
        highlighted = gold >= threshold,
        highlightConfidence = if (gold >= threshold) 0.9 else 0.2,
    )

    private fun slider(bright: Double, liveThreshold: Double = 0.35): SliderHud = SliderHud(
        rect = ScreenRect.of(0.2, 0.85, 0.6, 0.05),
        brightShare = bright,
        live = bright >= liveThreshold,
        confidence = 0.8,
    )

    private val userSlot = PlayerSlot.TOP_LEFT

    @Test
    fun `user profile highlighted means the user's turn`() {
        val decision = TurnDetector.decide(
            topLeft = plate(PlayerSlot.TOP_LEFT, gold = 0.45),
            topRight = plate(PlayerSlot.TOP_RIGHT, gold = 0.03),
            turnText = TurnTextSignal.NONE,
            slider = slider(0.0),
            userSlot = userSlot,
        )
        assertEquals(ActiveTurn.USER, decision.turn)
        assertTrue(decision.confidence >= 0.55)
    }

    @Test
    fun `opponent profile highlighted means the opponent's turn`() {
        val decision = TurnDetector.decide(
            topLeft = plate(PlayerSlot.TOP_LEFT, gold = 0.03),
            topRight = plate(PlayerSlot.TOP_RIGHT, gold = 0.44),
            turnText = TurnTextSignal.NONE,
            slider = slider(0.0),
            userSlot = userSlot,
        )
        assertEquals(ActiveTurn.OPPONENT, decision.turn)
    }

    @Test
    fun `an explicit right slot makes the same highlight the user's turn`() {
        val decision = TurnDetector.decide(
            topLeft = plate(PlayerSlot.TOP_LEFT, gold = 0.03),
            topRight = plate(PlayerSlot.TOP_RIGHT, gold = 0.44),
            turnText = TurnTextSignal.NONE,
            slider = slider(0.0),
            userSlot = PlayerSlot.TOP_RIGHT,
        )
        assertEquals(ActiveTurn.USER, decision.turn)
    }

    @Test
    fun `neither profile highlighted is unknown`() {
        val decision = TurnDetector.decide(
            topLeft = plate(PlayerSlot.TOP_LEFT, gold = 0.04),
            topRight = plate(PlayerSlot.TOP_RIGHT, gold = 0.03),
            turnText = TurnTextSignal.NONE,
            slider = slider(0.0),
            userSlot = userSlot,
        )
        assertEquals(ActiveTurn.UNKNOWN, decision.turn)
        assertTrue(decision.evidence.any { it.contains("no profile") })
    }

    @Test
    fun `both profiles highlighted is unknown, never a coin flip`() {
        val decision = TurnDetector.decide(
            topLeft = plate(PlayerSlot.TOP_LEFT, gold = 0.40),
            topRight = plate(PlayerSlot.TOP_RIGHT, gold = 0.41),
            turnText = TurnTextSignal.NONE,
            slider = slider(0.0),
            userSlot = userSlot,
        )
        assertEquals(ActiveTurn.UNKNOWN, decision.turn)
        assertTrue(decision.evidence.any { it.contains("both") })
    }

    @Test
    fun `agreeing banner text raises confidence`() {
        val without = TurnDetector.decide(
            topLeft = plate(PlayerSlot.TOP_LEFT, gold = 0.20),
            topRight = plate(PlayerSlot.TOP_RIGHT, gold = 0.03),
            turnText = TurnTextSignal.NONE,
            slider = slider(0.0),
            userSlot = userSlot,
        )
        val with = TurnDetector.decide(
            topLeft = plate(PlayerSlot.TOP_LEFT, gold = 0.20),
            topRight = plate(PlayerSlot.TOP_RIGHT, gold = 0.03),
            turnText = TurnTextSignal.YOUR_TURN,
            slider = slider(0.0),
            userSlot = userSlot,
        )
        assertEquals(ActiveTurn.USER, with.turn)
        assertTrue("${with.confidence} should exceed ${without.confidence}", with.confidence > without.confidence)
    }

    @Test
    fun `disagreeing banner text is unknown, not the louder signal`() {
        val decision = TurnDetector.decide(
            topLeft = plate(PlayerSlot.TOP_LEFT, gold = 0.45),
            topRight = plate(PlayerSlot.TOP_RIGHT, gold = 0.02),
            turnText = TurnTextSignal.OPPONENT_TURN,
            slider = slider(0.0),
            userSlot = userSlot,
        )
        assertEquals(ActiveTurn.UNKNOWN, decision.turn)
        assertTrue(decision.confidence <= 0.2)
        assertTrue(decision.evidence.any { it.contains("CONFLICT") })
    }

    @Test
    fun `a live slider while the opponent is highlighted is a conflict`() {
        val decision = TurnDetector.decide(
            topLeft = plate(PlayerSlot.TOP_LEFT, gold = 0.02),
            topRight = plate(PlayerSlot.TOP_RIGHT, gold = 0.45),
            turnText = TurnTextSignal.NONE,
            slider = slider(0.80),
            userSlot = userSlot,
        )
        assertEquals(ActiveTurn.UNKNOWN, decision.turn)
    }

    @Test
    fun `a live slider alone is a weak user signal`() {
        val decision = TurnDetector.decide(
            topLeft = plate(PlayerSlot.TOP_LEFT, gold = 0.02),
            topRight = plate(PlayerSlot.TOP_RIGHT, gold = 0.02),
            turnText = TurnTextSignal.NONE,
            slider = slider(0.80),
            userSlot = userSlot,
        )
        assertEquals(ActiveTurn.USER, decision.turn)
        assertTrue("slider-only confidence must stay low: ${decision.confidence}", decision.confidence <= 0.5)
    }

    @Test
    fun `an unread banner line is recorded but chooses nobody`() {
        val decision = TurnDetector.decide(
            topLeft = plate(PlayerSlot.TOP_LEFT, gold = 0.02),
            topRight = plate(PlayerSlot.TOP_RIGHT, gold = 0.02),
            turnText = TurnTextSignal.LINE_PRESENT,
            slider = slider(0.0),
            userSlot = userSlot,
        )
        assertEquals(ActiveTurn.UNKNOWN, decision.turn)
        assertTrue(decision.evidence.any { it.contains("banner line present") })
    }

    @Test
    fun `a partially obscured HUD (dark plates, no slider, no banner) is unknown`() {
        val decision = TurnDetector.decide(
            topLeft = plate(PlayerSlot.TOP_LEFT, gold = 0.0),
            topRight = plate(PlayerSlot.TOP_RIGHT, gold = 0.0),
            turnText = TurnTextSignal.NONE,
            slider = SliderHud(ScreenRect.of(0.2, 0.85, 0.6, 0.05), 0.0, false, 0.0),
            userSlot = userSlot,
        )
        assertEquals(ActiveTurn.UNKNOWN, decision.turn)
        assertTrue(decision.confidence >= 0.35)
    }

    @Test
    fun `the user slot comes from the layout convention unless overridden`() {
        val (conventional, source) = UserSlotResolver.resolve()
        assertEquals(PlayerSlot.TOP_LEFT, conventional)
        assertEquals(UserSlotSource.LAYOUT_CONVENTION, source)
        assertTrue(UserSlotResolver.CONVENTION_CONFIDENCE < 1.0)

        val (explicit, explicitSource) = UserSlotResolver.resolve(PlayerSlot.TOP_RIGHT)
        assertEquals(PlayerSlot.TOP_RIGHT, explicit)
        assertEquals(UserSlotSource.EXPLICIT, explicitSource)
    }
}
