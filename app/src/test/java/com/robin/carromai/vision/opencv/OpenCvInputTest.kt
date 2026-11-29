package com.robin.carromai.vision.opencv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Input validation, geometry and configuration of the OpenCV stage - everything that decides *what*
 * gets processed, checked without a native library.
 */
class OpenCvInputTest {

    // --- RgbaFrameValidation ---------------------------------------------------------------------

    @Test
    fun `a packed RGBA lease is valid`() {
        assertNull(
            RgbaFrameValidation.problem(
                width = 1272,
                height = 2772,
                rowStride = 1272 * 4,
                pixelStride = 4,
                limit = 1272L * 4 * 2772,
                capacity = 1272L * 4 * 2772,
            ),
        )
    }

    @Test
    fun `a zero or negative size is rejected`() {
        assertNotNull(RgbaFrameValidation.problem(0, 10, 0, 4, 0, 0))
        assertNotNull(RgbaFrameValidation.problem(10, 0, 40, 4, 40, 40))
        assertNotNull(RgbaFrameValidation.problem(-2, 10, 0, 4, 0, 0))
    }

    @Test
    fun `a non-RGBA pixel stride is rejected`() {
        val problem = RgbaFrameValidation.problem(4, 4, 16, 3, 64, 64)

        assertNotNull(problem)
        assertTrue(problem!!.contains("pixelStride 3"))
    }

    @Test
    fun `a row stride that cannot hold a row is rejected`() {
        assertNotNull(RgbaFrameValidation.problem(4, 4, 12, 4, 64, 64))
    }

    @Test
    fun `a buffer shorter than the frame is rejected`() {
        val limitShort = RgbaFrameValidation.problem(4, 4, 16, 4, 60, 64)
        val capacityShort = RgbaFrameValidation.problem(4, 4, 16, 4, 64, 60)

        assertNotNull(limitShort)
        assertNotNull(capacityShort)
        assertTrue(capacityShort!!.contains("capacity 60"))
    }

    @Test
    fun `a padded row stride is accepted when the buffer holds the padding`() {
        // The lease is always packed, but the check must not reject a legal padded plane.
        assertNull(RgbaFrameValidation.problem(4, 4, 20, 4, 80, 80))
    }

    // --- OpenCvGeometry --------------------------------------------------------------------------

    @Test
    fun `the long edge is scaled to the ceiling`() {
        val size = OpenCvGeometry.analysisSize(1272, 2772, 720)!!

        assertEquals(331, size.width)
        assertEquals(720, size.height)
    }

    @Test
    fun `a landscape frame keeps its orientation`() {
        val size = OpenCvGeometry.analysisSize(2772, 1272, 720)!!

        assertEquals(720, size.width)
        assertEquals(331, size.height)
    }

    @Test
    fun `a frame that already fits is not upscaled`() {
        val size = OpenCvGeometry.analysisSize(100, 50, 720)!!

        assertEquals(100, size.width)
        assertEquals(50, size.height)
        assertTrue(OpenCvGeometry.isUnscaled(100, 50, 720))
        assertFalse(OpenCvGeometry.isUnscaled(1272, 2772, 720))
    }

    @Test
    fun `a square frame scales both edges`() {
        val size = OpenCvGeometry.analysisSize(2000, 2000, 500)!!

        assertEquals(500, size.width)
        assertEquals(500, size.height)
    }

    @Test
    fun `a degenerate frame has no analysis size`() {
        assertNull(OpenCvGeometry.analysisSize(0, 0, 720))
        assertNull(OpenCvGeometry.analysisSize(-5, 10, 720))
        assertFalse(OpenCvGeometry.isUnscaled(0, 0, 720))
    }

    @Test
    fun `a zero ceiling or a tiny frame never produces a zero size`() {
        assertEquals(1272, OpenCvGeometry.analysisSize(1272, 2772, 0)!!.width)
        assertEquals(1, OpenCvGeometry.analysisSize(1, 5000, 10)!!.width)
        assertEquals(10, OpenCvGeometry.analysisSize(1, 5000, 10)!!.height)
    }

    // --- OpenCvParams ----------------------------------------------------------------------------

    @Test
    fun `the default parameters are valid`() {
        val params = OpenCvParams()

        assertEquals(720, params.analysisMaxEdgePx)
        assertEquals(5, params.blurKernelSize)
        assertTrue(params.cannyHighThreshold > params.cannyLowThreshold)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `an even blur kernel is rejected`() {
        OpenCvParams(blurKernelSize = 4)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a zero blur kernel is rejected`() {
        OpenCvParams(blurKernelSize = 0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `canny thresholds must be ordered`() {
        OpenCvParams(cannyLowThreshold = 150.0, cannyHighThreshold = 100.0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `an unsupported canny aperture is rejected`() {
        OpenCvParams(cannyApertureSize = 4)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a negative blur sigma is rejected`() {
        OpenCvParams(blurSigma = -1.0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a non-positive analysis edge is rejected`() {
        OpenCvParams(analysisMaxEdgePx = 0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a non-positive log cadence is rejected`() {
        OpenCvParams(logEveryFrames = 0)
    }
}
