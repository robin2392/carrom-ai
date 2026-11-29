package com.robin.carromai.vision.screen

import com.robin.carromai.vision.board.BoardDetection
import com.robin.carromai.vision.board.BoardPoint

/**
 * Which edge of the rectified board the **local player** shoots from.
 *
 * ### Why this is not "always the bottom"
 * The board warp preserves the screen's orientation: `(0,0)` is the playable surface's top-left *on
 * the screen*, `y = 1` its bottom. So the local player's baseline is the board edge that lies nearest
 * the bottom of the device - and if the game (or the device orientation) ever presents the board
 * rotated, that edge is a different member of this enum. Hard-coding `BOTTOM` is what produced
 * `Place striker at X=0.94 on bottom baseline` while the striker was plainly on the right edge.
 *
 * ### Evidence, in order
 * 1. **A striker standing on a baseline.** The local player's striker is the piece the game placed on
 *    their baseline for them to shoot from, so a striker that is *on* exactly one of the four
 *    baselines is direct evidence for that side. Two baselines with strikers is the only honest
 *    answer: UNKNOWN.
 * 2. **The board edge nearest the screen bottom, confirmed by the striker slider.** When no striker is
 *    on a baseline yet (the panel is blocked for exactly that reason), the edge nearest the slider is
 *    the best available evidence, and the confidence says so.
 *
 * The side is never decided by where a stray striker stopped mid-board: only baseline membership
 * counts, and a mid-board striker belongs to no side.
 */
internal enum class PlayerSide {
    TOP,
    RIGHT,
    BOTTOM,
    LEFT,
    UNKNOWN,
    ;

    val opposite: PlayerSide
        get() = when (this) {
            TOP -> BOTTOM
            BOTTOM -> TOP
            LEFT -> RIGHT
            RIGHT -> LEFT
            UNKNOWN -> UNKNOWN
        }

    /** True for the two baselines that run left-to-right (the striker varies in X). */
    val horizontal: Boolean
        get() = this == TOP || this == BOTTOM

    fun label(): String = when (this) {
        TOP -> "top"
        RIGHT -> "right"
        BOTTOM -> "bottom"
        LEFT -> "left"
        UNKNOWN -> "unknown"
    }

    /**
     * True when [center] lies inside this side's legal baseline band.
     *
     * [inset] is the baseline's distance from its own edge, [band] the half-height of the region the
     * game may place a striker in, and [margin] the clearance from the two perpendicular rails. A
     * striker parked in a corner therefore belongs to no baseline.
     */
    fun onBaseline(center: BoardPoint, inset: Double, band: Double, margin: Double): Boolean {
        val variableInside = if (horizontal) {
            center.x >= margin && center.x <= 1.0 - margin
        } else {
            center.y >= margin && center.y <= 1.0 - margin
        }
        if (!variableInside) return false
        val fixed = if (horizontal) center.y else center.x
        val line = when (this) {
            BOTTOM -> 1.0 - inset
            TOP -> inset
            LEFT -> inset
            RIGHT -> 1.0 - inset
            UNKNOWN -> return false
        }
        return kotlin.math.abs(fixed - line) <= band
    }
}

/** What the side detector concluded, and the measurements behind it. */
internal data class SideEvidence(
    val side: PlayerSide,
    val confidence: Double,
    val evidence: List<String>,
) {

    fun describe(): String = String.format(
        java.util.Locale.ROOT,
        "player side=%s (%.2f) [%s]",
        side.label(),
        confidence,
        evidence.joinToString("; "),
    )

    companion object {
        val UNKNOWN = SideEvidence(
            PlayerSide.UNKNOWN,
            0.0,
            listOf("no board: the player's baseline edge is unknown"),
        )
    }
}

/**
 * Derives the local player's baseline from the board's screen-space quad, optionally confirmed by the
 * HUD slider. All the arithmetic is pure and JVM-tested in `PlayerSideTest`.
 */
internal object PlayerSideDetector {

    /** A board whose two lowest edges are this close (share of the quad's diagonal) is ambiguous. */
    const val MIN_MARGIN = 0.02

    /** Also used for the slider comparison: closer than this (screen share) is "in front of". */
    const val SLIDER_MAX_DISTANCE = 0.35

    fun fromBoard(detection: BoardDetection?): SideEvidence {
        if (detection == null) return SideEvidence.UNKNOWN
        val corners = detection.playable.corners
        if (corners.size != 4) return SideEvidence.UNKNOWN

        // Edge index i joins corner i and corner i+1, in TL,TR,BR,BL order, and corresponds to the
        // board side: 0 = top, 1 = right, 2 = bottom, 3 = left.
        val midpointY = DoubleArray(4) { index ->
            val a = corners[index]
            val b = corners[(index + 1) % 4]
            (a.y + b.y) / 2.0
        }
        val sides = arrayOf(PlayerSide.TOP, PlayerSide.RIGHT, PlayerSide.BOTTOM, PlayerSide.LEFT)
        val ranked = (0 until 4).sortedByDescending { midpointY[it] }
        val best = ranked[0]
        val second = ranked[1]
        val diagonal = detection.playable.topLeft.distanceTo(detection.playable.bottomRight)
            .coerceAtLeast(1.0)
        val margin = (midpointY[best] - midpointY[second]) / diagonal
        if (margin < MIN_MARGIN) {
            return SideEvidence(
                PlayerSide.UNKNOWN,
                margin.coerceIn(0.0, 1.0),
                listOf(
                    String.format(
                        java.util.Locale.ROOT,
                        "board edges at the screen bottom are too close to call (%.1f%% of the diagonal)",
                        margin * 100,
                    ),
                ),
            )
        }
        return SideEvidence(
            side = sides[best],
            confidence = (0.55 + 3.0 * (margin - MIN_MARGIN)).coerceIn(0.55, 0.95),
            evidence = listOf(
                String.format(
                    java.util.Locale.ROOT,
                    "the board's %s edge is lowest on the screen (%.1f%% of the diagonal below %s)",
                    sides[best].label(),
                    margin * 100,
                    sides[second].label(),
                ),
            ),
        )
    }

    /**
     * Board evidence plus the HUD slider, when one was measured.
     *
     * The board edge nearest the **bottom of the screen** is the physical baseline the player shoots
     * from, so it stays decisive. The slider is independent confirmation: when it points at the same
     * edge the confidence rises, and when it points elsewhere the disagreement is reported instead of
     * being hidden.
     */
    fun resolve(
        strikers: List<BoardPoint>,
        detection: BoardDetection? = null,
        layout: ScreenLayout? = null,
        inset: Double = 0.20,
        band: Double = 0.09,
        margin: Double = 0.06,
    ): SideEvidence {
        if (strikers.isEmpty() && detection == null && layout == null) {
            return SideEvidence.UNKNOWN
        }

        // Which baselines each striker stands on. A striker parked in a corner is inside two bands
        // at once - the game lets it be placed anywhere along its line, including hard against the
        // corner pocket - and that is **one** striker on **one** baseline, not two strikers. Counting
        // bands instead of strikers is what reported "strikers stand on bottom, left baselines" and
        // refused to plan on a board where the striker was plainly on the player's bottom line.
        val bandsPerStriker = strikers
            .map { point ->
                point to PlayerSide.entries
                    .filter { it != PlayerSide.UNKNOWN }
                    .filter { side -> side.onBaseline(point, inset, band, margin) }
            }
            .filter { it.second.isNotEmpty() }
        val onBaselines = bandsPerStriker.flatMap { it.second }.distinct()
        when {
            onBaselines.size == 1 -> {
                val side = onBaselines.first()
                return SideEvidence(
                    side = side,
                    confidence = 0.88,
                    evidence = listOf(
                        String.format(
                            java.util.Locale.ROOT,
                            "a striker stands on the %s baseline, which is where the player shoots from",
                            side.label(),
                        ),
                    ),
                )
            }
            // Genuinely different baselines: some striker stands on a line the others do not, so the
            // discs disagree about where the player shoots from.
            onBaselines.size > 1 && !bandsPerStriker.all { it.second.toSet() == onBaselines.toSet() } ->
                return SideEvidence(
                side = PlayerSide.UNKNOWN,
                confidence = 0.0,
                evidence = listOf(
                    "strikers stand on " + onBaselines.joinToString(", ") { it.label() } +
                        " baselines: the player's side cannot be told apart",
                ),
            )
            // Every striker sits in the same two bands: a corner placement (one or more discs on one
            // baseline near the corner). Only the board can break that tie - the striker's own
            // coordinates are inside both bands by construction - so the edge nearest the screen
            // bottom decides, and the confidence says it was a tie-break.
            onBaselines.size > 1 -> {
                val point = bandsPerStriker.first().first
                val geometry = fromBoard(detection)
                val agreed = bandsPerStriker.first().second.filter { it == geometry.side }
                if (agreed.size == 1) {
                    return SideEvidence(
                        side = agreed.first(),
                        confidence = minOf(geometry.confidence, 0.80),
                        evidence = listOf(
                            String.format(
                                java.util.Locale.ROOT,
                                "a striker at (%.2f,%.2f) is inside the %s and %s baseline bands " +
                                    "(a corner placement, one striker); the board's %s edge faces the " +
                                    "player, so it stands on the %s baseline",
                                point.x,
                                point.y,
                                bandsPerStriker.first().second[0].label(),
                                bandsPerStriker.first().second[1].label(),
                                geometry.side.label(),
                                agreed.first().label(),
                            ),
                        ),
                    )
                }
                return SideEvidence(
                    side = PlayerSide.UNKNOWN,
                    confidence = 0.0,
                    evidence = listOf(
                        String.format(
                            java.util.Locale.ROOT,
                            "a striker at (%.2f,%.2f) sits where the %s and %s baseline bands " +
                                "overlap, and the board does not say which edge faces the player",
                            point.x,
                            point.y,
                            bandsPerStriker.first().second[0].label(),
                            bandsPerStriker.first().second[1].label(),
                        ),
                    ),
                )
            }
            else -> Unit
        }

        val board = fromBoard(detection)
        if (layout == null) {
            if (board.side == PlayerSide.UNKNOWN) return board
            return board.copy(
                confidence = (board.confidence * 0.7).coerceIn(0.0, 1.0),
                evidence = board.evidence + "no striker is on a baseline yet; this is the slider's side",
            )
        }

        val slider = BoardPoint(
            (layout.sliderTrack.left + layout.sliderTrack.right) / 2.0,
            (layout.sliderTrack.top + layout.sliderTrack.bottom) / 2.0,
        )
        val detection0 = detection ?: return board.copy(
            confidence = 0.40,
            evidence = listOf(
                String.format(
                    java.util.Locale.ROOT,
                    "no striker and no board; the slider at (%.2f,%.2f) implies the bottom edge",
                    slider.x,
                    slider.y,
                ),
            ),
        )

        val corners = detection0.playable.corners
        val width = detection0.detectionWidth.toDouble().coerceAtLeast(1.0)
        val height = detection0.detectionHeight.toDouble().coerceAtLeast(1.0)
        val midpoints = (0 until 4).map { index ->
            val a = corners[index]
            val b = corners[(index + 1) % 4]
            BoardPoint(
                ((a.x + b.x) / 2.0) / width,
                ((a.y + b.y) / 2.0) / height,
            )
        }
        val sides = arrayOf(PlayerSide.TOP, PlayerSide.RIGHT, PlayerSide.BOTTOM, PlayerSide.LEFT)
        val nearest = midpoints.indices.minByOrNull { midpoints[it].distanceTo(slider) } ?: 0
        val distance = midpoints[nearest].distanceTo(slider)
        if (distance > SLIDER_MAX_DISTANCE) {
            return SideEvidence.UNKNOWN
        }
        return SideEvidence(
            side = sides[nearest],
            confidence = 0.50,
            evidence = listOf(
                String.format(
                    java.util.Locale.ROOT,
                    "no striker is on a baseline; the slider is nearest the board's %s edge (%.2f)",
                    sides[nearest].label(),
                    distance,
                ),
            ),
        )
    }
}
