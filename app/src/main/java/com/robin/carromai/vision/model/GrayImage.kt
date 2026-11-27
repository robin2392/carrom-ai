package com.robin.carromai.vision.model

import java.nio.ByteBuffer

/**
 * One 8-bit single-channel image: the analysis representation.
 *
 * ### Why grayscale and not a `Bitmap`
 * Carrom detection works on edges, thresholds and circles, none of which need colour, and one
 * 8-bit plane is a quarter of the `RGBA_8888` frame. More importantly it is cheap enough to keep a
 * small pool of reusable buffers, so the analysis path allocates nothing per frame - a 1272x2772
 * RGBA frame is 14.2 MB and allocating that (or an `IntArray` of the same size) once per frame
 * would dominate both latency and battery.
 *
 * ### Colour is not lost
 * This type is **derived** from the frame, never a replacement for it: the original preview
 * `Bitmap` stays alive under `CapturePreview`'s ownership contract and travels with every frame
 * (`AnalysisFrame.colour`), so black / white / queen classification can read colour later without
 * changing this pipeline.
 *
 * ### Stride
 * [stride] is the distance between the starts of two rows and may exceed [width]: GPU-produced
 * planes routinely pad rows (the device reports `rowStride = 5120` for a 1272-pixel RGBA row, 32
 * bytes of padding). Every reader and writer here addresses pixels as `y * stride + x` and never
 * assumes `stride == width`, so a padded source and a padded destination both work.
 *
 * Plain Kotlin on purpose (`java.nio` only), so padding, bounds and sampling rules are unit-tested
 * on the JVM exactly like `FrameConverter` is.
 */
internal class GrayImage(
    val width: Int,
    val height: Int,
    val stride: Int,
    val buffer: ByteBuffer,
) {

    init {
        require(width > 0 && height > 0) { "image must be positive, was ${width}x$height" }
        require(stride >= width) { "stride $stride cannot hold a row of $width pixels" }
        require(buffer.capacity().toLong() >= stride.toLong() * height) {
            "buffer holds ${buffer.capacity()} bytes, ${stride.toLong() * height} required"
        }
    }

    /** Bytes occupied by the image including row padding. */
    val byteCount: Int
        get() = stride * height

    /** Byte offset of the first pixel of row [y]. */
    fun rowOffset(y: Int): Int = y * stride

    /** Byte offset of pixel ([x], [y]). */
    fun offset(x: Int, y: Int): Int = y * stride + x

    /** Unsigned sample at ([x], [y]), 0..255. */
    fun sample(x: Int, y: Int): Int = buffer.get(offset(x, y)).toInt() and 0xFF

    /** Writes [value] (0..255, taken modulo 256) at ([x], [y]). */
    fun put(x: Int, y: Int, value: Int) {
        buffer.put(offset(x, y), value.toByte())
    }

    override fun toString(): String = "GrayImage(${width}x$height, stride=$stride)"
}
