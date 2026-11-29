package com.robin.carromai.vision.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The layout rules: where the HUD regions are, at any resolution, and when the frame is a layout the
 * rules were validated against.
 */
class ScreenLayoutTest {

    @Test
    fun `the band is anchored on the board's top edge when a board is known`() {
        val layout = ScreenLayout.derive(1272, 2772, boardPlayableTop = 0.274)
        assertTrue(layout.boardAnchored)
        // 0.274 * 0.92 = 0.252: the plates end just above the board.
        assertEquals(0.274 * 0.92, layout.hudBand.bottom, 1e-6)
        assertTrue(layout.hudBand.bottom < 0.274)
    }

    @Test
    fun `without a board the band falls back to a conservative share`() {
        val layout = ScreenLayout.derive(1272, 2772, boardPlayableTop = null)
        assertFalse(layout.boardAnchored)
        assertEquals(0.30 * 0.66, layout.hudBand.bottom, 1e-6)
    }

    @Test
    fun `an absurd board top cannot make the plates cover the screen`() {
        val layout = ScreenLayout.derive(1080, 2340, boardPlayableTop = 0.95)
        assertTrue(layout.hudBand.bottom <= 0.30 + 1e-9)
    }

    @Test
    fun `the two plates are mirror images and never overlap`() {
        val layout = ScreenLayout.derive(1272, 2772, boardPlayableTop = 0.28)
        assertEquals(1.0 - layout.leftPlayerPlate.left, layout.rightPlayerPlate.right, 1e-9)
        assertEquals(layout.leftPlayerPlate.width, layout.rightPlayerPlate.width, 1e-9)
        assertTrue(layout.leftPlayerPlate.right < layout.rightPlayerPlate.left)
    }

    @Test
    fun `the same normalized layout is produced at different resolutions`() {
        val small = ScreenLayout.derive(588, 1280, boardPlayableTop = 0.277)
        val large = ScreenLayout.derive(1272, 2772, boardPlayableTop = 0.274)
        assertEquals(small.leftPlayerPlate.right, large.leftPlayerPlate.right, 1e-6)
        assertEquals(small.sliderTrack.top, large.sliderTrack.top, 1e-6)
        assertEquals(small.turnTextBand.bottom, large.turnTextBand.bottom, 1e-6)
    }

    @Test
    fun `the supported aspect band accepts both real layouts and refuses landscape`() {
        assertTrue(ScreenLayout.derive(588, 1280).aspectSupported)
        assertTrue(ScreenLayout.derive(1272, 2772).aspectSupported)
        assertFalse(ScreenLayout.derive(2772, 1272).aspectSupported)
    }

    @Test
    fun `slider and banner bands sit below the board and inside the screen`() {
        val layout = ScreenLayout.derive(1272, 2772, boardPlayableTop = 0.28)
        assertTrue(layout.sliderTrack.top > 0.6)
        assertTrue(layout.turnTextBand.top >= layout.sliderTrack.bottom)
        assertTrue(layout.turnTextBand.bottom <= 1.0)
        assertTrue(layout.sliderTrack.left < layout.sliderTrack.right)
    }

    @Test
    fun `params reject nonsense`() {
        val bad = listOf<() -> Unit>(
            { ScreenParams(hudTop = 0.5) },
            { ScreenParams(highlightGoldShare = 2.0) },
            { ScreenParams(sliderLeft = 0.9, sliderRight = 0.2) },
            { ScreenParams(minAspect = 0.8, maxAspect = 0.2) },
        )
        bad.forEach { maker ->
            var threw = false
            try {
                maker()
            } catch (e: IllegalArgumentException) {
                threw = true
            }
            assertTrue("expected validation to refuse an impossible params value", threw)
        }
    }
}
