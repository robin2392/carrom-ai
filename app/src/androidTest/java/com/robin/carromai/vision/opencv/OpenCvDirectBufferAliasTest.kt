package com.robin.carromai.vision.opencv

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import java.nio.ByteBuffer

/**
 * Native proof of the contract `OpenCvFrameProcessor` relies on: a `Mat` built from a **direct**
 * `ByteBuffer` reads exactly the bytes of that buffer (with the given row stride) and shares its
 * memory instead of copying it.
 *
 * The JVM tests cannot answer this - it is a native binding question - and the production path
 * depends on the answer in two ways:
 *
 * - if the wrap copied, every analysed frame would silently duplicate a full-resolution frame
 *   (~14 MB at 1272x2772) and the "zero-copy wrap" claim in the processor's documentation would be
 *   false;
 * - if the wrap ignored `step`, every row after the first would be read from the wrong offset, which
 *   is exactly the sort of bug that still produces plausible-looking statistics.
 *
 * Aliasing is proven the only way it can be: by writing through one view and reading through the
 * other, in both directions. A copy would fail both writes and pass the plain readback, so all three
 * tests are needed together.
 */
@RunWith(AndroidJUnit4::class)
class OpenCvDirectBufferAliasTest {

    @Test
    fun wrapReadsTheSameBytesAsTheBuffer() {
        val width = 8
        val height = 4
        val step = width * BYTES_PER_PIXEL
        val buffer = patterned(step * height)

        val mat = Mat(height, width, CvType.CV_8UC4, buffer, step.toLong())
        try {
            assertEquals(width, mat.cols())
            assertEquals(height, mat.rows())
            assertEquals(4, mat.channels())
            assertEquals(4, mat.elemSize().toInt())

            // Four corners, all four channels: a wrong step or a wrong element size shows up here.
            for ((x, y) in corners(width, height)) {
                val probe = ByteArray(4)
                mat.get(y, x, probe)
                for (channel in 0 until 4) {
                    assertEquals(
                        "channel $channel at ($x,$y)",
                        buffer.get(y * step + x * BYTES_PER_PIXEL + channel).toInt() and 0xFF,
                        probe[channel].toInt() and 0xFF,
                    )
                }
            }
        } finally {
            mat.release()
        }
    }

    @Test
    fun wrapHonoursAPaddedRowStride() {
        val width = 8
        val height = 4
        val step = width * BYTES_PER_PIXEL + 8 // 8 bytes of padding per row
        val buffer = patterned(step * height)

        val mat = Mat(height, width, CvType.CV_8UC4, buffer, step.toLong())
        try {
            assertEquals(step.toLong(), mat.step1(0))
            for (y in 0 until height) {
                val probe = ByteArray(4)
                mat.get(y, width - 1, probe)
                val offset = y * step + (width - 1) * BYTES_PER_PIXEL
                for (channel in 0 until 4) {
                    assertEquals(
                        "last pixel of row $y, channel $channel",
                        buffer.get(offset + channel).toInt() and 0xFF,
                        probe[channel].toInt() and 0xFF,
                    )
                }
            }
        } finally {
            mat.release()
        }
    }

    @Test
    fun wrapAliasesTheBufferInBothDirections() {
        val width = 8
        val height = 4
        val step = width * BYTES_PER_PIXEL
        val buffer = ByteBuffer.allocateDirect(step * height) // zero filled

        val mat = Mat(height, width, CvType.CV_8UC4, buffer, step.toLong())
        var matToBuffer = false
        var bufferToMat = false
        try {
            // Mat -> buffer: a write through the Mat must appear in the lease's bytes.
            mat.put(0, 0, byteArrayOf(11, 22, 33, 44))
            matToBuffer = buffer.get(0).toInt() == 11 &&
                buffer.get(1).toInt() == 22 &&
                buffer.get(2).toInt() == 33 &&
                buffer.get(3).toInt() == 44

            // Buffer -> Mat: a write into the lease must be visible through the Mat.
            buffer.put(0, 200.toByte())
            val probe = ByteArray(4)
            mat.get(0, 0, probe)
            bufferToMat = (probe[0].toInt() and 0xFF) == 200
        } finally {
            mat.release()
        }

        Log.i(
            TAG,
            "OpenCV ${Core.VERSION} direct-buffer wrap: matToBuffer=$matToBuffer " +
                "bufferToMat=$bufferToMat -> ${if (matToBuffer && bufferToMat) "ALIASED" else "COPIED"}",
        )
        assertTrue("a write through the Mat was not visible in the buffer", matToBuffer)
        assertTrue("a write into the buffer was not visible through the Mat", bufferToMat)
    }

    @Test
    fun releaseLeavesNothingBehind() {
        val width = 8
        val height = 4
        val step = width * BYTES_PER_PIXEL
        val buffer = patterned(step * height)

        val mat = Mat(height, width, CvType.CV_8UC4, buffer, step.toLong())
        mat.release()
        assertTrue("a released wrapping Mat should be empty", mat.empty())

        // The buffer is the pool's memory, not OpenCV's: it must still be fully usable afterwards.
        assertEquals(step * height, buffer.capacity())
        assertEquals((0 * 7 + 3).toByte(), buffer.get(0))
    }

    private fun patterned(bytes: Int): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(bytes)
        for (index in 0 until bytes) {
            buffer.put(index, (index * 7 + 3).toByte())
        }
        return buffer
    }

    private fun corners(width: Int, height: Int): List<Pair<Int, Int>> = listOf(
        0 to 0,
        (width - 1) to 0,
        0 to (height - 1),
        (width - 1) to (height - 1),
    )

    private companion object {
        private const val TAG = "OpenCvAliasTest"
        private const val BYTES_PER_PIXEL = 4

        @BeforeClass
        @JvmStatic
        fun loadOpenCv() {
            assertTrue("opencv_java4 did not load on this device", OpenCVLoader.initLocal())
            Log.i(TAG, "opencv_java4 loaded, version ${Core.VERSION}")
        }
    }
}
