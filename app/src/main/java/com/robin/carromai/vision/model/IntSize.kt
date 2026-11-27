package com.robin.carromai.vision.model

/**
 * Width and height in pixels.
 *
 * A type instead of a `Pair<Int, Int>` so a width can never be passed where a height is expected -
 * the classic bug when mapping between captured, analysis and board spaces. Plain Kotlin, so every
 * stage that uses it stays unit-testable on the JVM.
 */
internal data class IntSize(val width: Int, val height: Int) {

    init {
        require(width > 0 && height > 0) { "size must be positive, was ${width}x$height" }
    }

    /** The longer side, which is what an "analysis max edge" budget applies to. */
    val longEdge: Int
        get() = maxOf(width, height)

    /** Pixel count as a `Long`, so it cannot overflow on large frames. */
    val area: Long
        get() = width.toLong() * height

    override fun toString(): String = "${width}x$height"
}
