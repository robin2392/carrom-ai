package com.robin.carromai.vision.board

import java.util.Locale

/** The four board corners, in the one order everything else relies on. */
internal enum class BoardCorner(val label: String, val normalized: BoardPoint) {
    TOP_LEFT("top-left", BoardPoint(0.0, 0.0)),
    TOP_RIGHT("top-right", BoardPoint(1.0, 0.0)),
    BOTTOM_RIGHT("bottom-right", BoardPoint(1.0, 1.0)),
    BOTTOM_LEFT("bottom-left", BoardPoint(0.0, 1.0)),
    ;

    /**
     * x direction from this corner towards the **middle** of the playable surface: +1 on the left.
     *
     * Named for the inside on purpose: the pocket search moves inwards from the corner, and an
     * outward sign would put the whole search window outside the board.
     */
    val inwardX: Double
        get() = if (this == TOP_LEFT || this == BOTTOM_LEFT) 1.0 else -1.0

    /** y direction from this corner towards the middle of the playable surface: +1 on the top. */
    val inwardY: Double
        get() = if (this == TOP_LEFT || this == TOP_RIGHT) 1.0 else -1.0
}

/**
 * One localized pocket.
 *
 * [center] and [radius] are in **board** coordinates: the centre in the playable surface's
 * 0..1 square, the radius as a fraction of the playable side. That makes a pocket's description
 * independent of screen resolution, board scale and orientation - the same physical pocket reports
 * the same numbers in portrait and landscape.
 */
internal data class Pocket(
    val center: BoardPoint,
    val radius: Double,
    /** How strongly the image supports this pocket, 0..1. */
    val confidence: Double,
) {
    override fun toString(): String = String.format(
        Locale.ROOT,
        "Pocket(%.3f, %.3f r=%.3f c=%.2f)",
        center.x,
        center.y,
        radius,
        confidence,
    )
}

/**
 * The four corners' pockets. A pocket is **null when the image did not support one** - an honest
 * "not found" rather than a fabricated position at the expected corner.
 */
internal data class BoardPockets(
    val topLeft: Pocket? = null,
    val topRight: Pocket? = null,
    val bottomRight: Pocket? = null,
    val bottomLeft: Pocket? = null,
) {

    val items: List<Pocket?>
        get() = listOf(topLeft, topRight, bottomRight, bottomLeft)

    /** How many of the four pockets were localized. */
    val found: Int
        get() = items.count { it != null }

    fun describe(): String = String.format(
        Locale.ROOT,
        "pockets %d/4 [%s]",
        found,
        items.joinToString(" ") { it?.let { p -> String.format(Locale.ROOT, "(%.2f,%.2f)", p.center.x, p.center.y) } ?: "--" },
    )
}

/** Where the playable surface's boundary came from. */
internal enum class PlayableSource {
    /** A quadrilateral found inside the outer board that matches the inner frame line. */
    INNER_BOUNDARY,

    /**
     * No inner boundary was visible, so the playable surface falls back to the outer board itself
     * (only inset when [BoardParams.fallbackInset] is non-zero).
     */
    OUTER_FALLBACK,
}

/**
 * One successful board detection: both geometries kept separate, plus the reversible mapping.
 *
 * ### The three coordinate systems, and the two transforms between them
 * - **detection image**: pixels of the scaled gray image the detector ran on, `detectionWidth`
 *   x `detectionHeight`. The quads ([outer], [playable]) are in these pixels.
 * - **board**: normalized 0..1 over the playable surface, `(0,0)` top-left, `(1,1)` bottom-right, in
 *   the board's reading orientation. [screenToBoard] / [boardToScreen] convert between the first two.
 * - **rectified**: pixels of the square [warpSize] x [warpSize] top-down warp, i.e. board
 *   coordinates multiplied by [warpSize].
 *
 * Mapping is reversible in both directions through [screenToBoard] and [boardToScreen], and the pair
 * is validated at construction ([roundTripError]) so a bad transform is never handed out.
 */
internal class BoardDetection(
    /** The outer board (frame) in detection-image pixels. */
    val outer: BoardQuad,
    /** The playable surface in detection-image pixels, distinct from [outer]. */
    val playable: BoardQuad,
    val playableSource: PlayableSource,
    /** Combined geometric + image-evidence confidence, 0..1. */
    val confidence: Double,
    val pockets: BoardPockets,
    val detectionWidth: Int,
    val detectionHeight: Int,
    val warpSize: Int,
    /** detection image -> board (normalized playable). */
    val screenToBoard: Homography,
    /** board (normalized playable) -> detection image. */
    val boardToScreen: Homography,
    /** How long detection took, in nanoseconds. */
    val detectNanos: Long,
    /** Quadrilateral candidates examined, for diagnostics. */
    val candidateCount: Int,
) {

    /** Playable surface as seen by the perspective transform: always the unit square. */
    val normalizedCorners: BoardQuad
        get() = BoardQuad.UNIT

    /** Largest round-trip error over the four playable corners, in detection pixels. */
    fun roundTripError(): Double {
        var worst = 0.0
        for (corner in playable.corners) {
            val board = screenToBoard.map(corner) ?: return Double.POSITIVE_INFINITY
            val back = boardToScreen.map(board) ?: return Double.POSITIVE_INFINITY
            val error = back.distanceTo(corner)
            if (error > worst) worst = error
        }
        return worst
    }

    /** Detection pixels -> board coordinates, or null outside the transform's domain. */
    fun screenToNormalized(point: BoardPoint): BoardPoint? = screenToBoard.map(point)

    /** Board coordinates -> detection pixels. */
    fun normalizedToScreen(u: Double, v: Double): BoardPoint? =
        boardToScreen.map(BoardPoint(u, v))

    /** Board coordinates -> rectified (top-down) pixels. */
    fun normalizedToRectified(u: Double, v: Double): BoardPoint =
        BoardPoint(u * warpSize, v * warpSize)

    /** Mean playable side in detection pixels, for logging expected piece sizes later. */
    val playableSidePx: Double
        get() = (playable.width + playable.height) / 2.0

    fun describe(): String = String.format(
        Locale.ROOT,
        "board: conf=%.2f src=%s outer=%s playable=%s (%.0fpx) %s %s t=%.1fms cand=%d",
        confidence,
        if (playableSource == PlayableSource.INNER_BOUNDARY) "inner" else "outer",
        outer,
        playable,
        playableSidePx,
        pockets.describe(),
        String.format(Locale.ROOT, "rt=%.2fpx", roundTripError()),
        detectNanos / 1_000_000.0,
        candidateCount,
    )

    override fun toString(): String = describe()
}

/**
 * What one detection attempt produced: either a detection or the reason nothing was accepted.
 *
 * Both halves of the attempt are reported, because "no board" is a normal state (the game is not on
 * screen yet) and must be visible without pretending a detection happened.
 */
internal class BoardAttempt(
    val detection: BoardDetection?,
    val rejection: String?,
    val candidateCount: Int,
    val detectNanos: Long,
    val detectionWidth: Int,
    val detectionHeight: Int,
) {

    val success: Boolean
        get() = detection != null

    override fun toString(): String = if (detection != null) {
        detection.describe()
    } else {
        String.format(Locale.ROOT, "board: none (%s), cand=%d, t=%.1fms", rejection ?: "no candidate", candidateCount, detectNanos / 1_000_000.0)
    }
}
