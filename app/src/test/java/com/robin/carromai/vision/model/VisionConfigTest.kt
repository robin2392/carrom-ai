package com.robin.carromai.vision.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class VisionConfigTest {

    @Test
    fun `defaults are the documented bring-up values`() {
        val config = VisionConfig()

        assertEquals(720, config.analysisMaxEdgePx)
        assertEquals(740.0, config.boardReferenceMm, 0.0)
        assertEquals(32.0, config.coinDiameterMm, 0.0)
        assertEquals(41.0, config.strikerDiameterMm, 0.0)
        assertNull(config.crop)
    }

    @Test
    fun `the board reference is configurable, not assumed`() {
        val config = VisionConfig(boardReferenceMm = 700.0)

        assertEquals(700.0, config.boardReferenceMm, 0.0)
    }

    @Test
    fun `coin size in the capture follows the board occupancy`() {
        val config = VisionConfig()

        // 1272 px of board x (32 mm coin / 740 mm board)
        assertEquals(55.0, config.expectedCoinPxInCapture(1272), 0.01)
        // A board that only spans 1000 px gives a smaller coin, which is the whole point.
        assertEquals(43.24, config.expectedCoinPxInCapture(1000), 0.01)
    }

    @Test
    fun `coin size in analysis follows the frame scale`() {
        val config = VisionConfig(analysisMaxEdgePx = 720)

        // 1000 px board, scaled by 720/2772.
        assertEquals(11.23, config.expectedCoinPxInAnalysis(1000, 2772), 0.01)
        // At full resolution the captured size is unchanged.
        val fullResolution = VisionConfig(analysisMaxEdgePx = 2772)
        assertEquals(43.24, fullResolution.expectedCoinPxInAnalysis(1000, 2772), 0.01)
    }

    @Test
    fun `invalid values are rejected`() {
        assertThrows(IllegalArgumentException::class.java) { VisionConfig(analysisMaxEdgePx = 0) }
        assertThrows(IllegalArgumentException::class.java) { VisionConfig(boardReferenceMm = 0.0) }
        assertThrows(IllegalArgumentException::class.java) { VisionConfig(coinDiameterMm = -1.0) }
        assertThrows(IllegalArgumentException::class.java) { VisionConfig(logEveryFrames = 0) }
    }

    @Test
    fun `a crop can be configured`() {
        val config = VisionConfig(crop = Roi(10, 20, 100, 200))

        assertEquals(Roi(10, 20, 100, 200), config.crop)
    }
}
