package com.robin.carromai.vision.objects

import kotlin.math.abs

/**
 * Whose striker a detected striker is, from board-relative geometry only.
 *
 * ### The evidence
 * Carrom Pool places the striker on the player's base line, and the player's side is the bottom of
 * the board. Measured on real frames: the opponent's striker rested at `y = 0.21` and the player's at
 * `y = 0.84` of the rectified board, both within a few hundredths of the painted base line, while the
 * coin field sits between `y = 0.15` and `y = 0.85`.
 *
 * ### What this deliberately does not do
 * - It never uses the screen: the board wrap has already removed scale, position and rotation, so
 *   `y = 0.21` means the same thing in portrait, landscape and every resolution.
 * - It never promotes a coin. It is only asked about an object the classifier already called
 *   [ObjectType.STRIKER].
 * - It never guesses. A striker that stopped in mid-board after a shot has no owner, because both
 *   players' strikers can end up anywhere; the answer is [ObjectOwner.UNKNOWN], not the side of the
 *   board it happens to be nearer.
 * - It does not read the turn indicator. No UI layer exists yet, so turn text is not evidence here.
 *
 * Pure Kotlin, unit-tested in `StrikerOwnershipTest`.
 */
internal object StrikerOwnership {

    /** An owner and how strongly the position supports it. */
    data class Assignment(val owner: ObjectOwner, val confidence: Double)

    /** Ownership of nothing: used when no striker was detected. */
    val NONE = Assignment(ObjectOwner.NONE, 0.0)

    /**
     * Assigns [striker] to a side.
     *
     * A position only counts when the striker is inside the blunt part of the baseline span
     * ([ObjectParams.baselineEdgeMargin] from either side): a striker tucked into the corner is not
     * on the baseline, whatever its `y` says.
     */
    fun assign(
        striker: DetectedObject?,
        params: ObjectParams = ObjectParams(),
        side: com.robin.carromai.vision.screen.PlayerSide = com.robin.carromai.vision.screen.PlayerSide.BOTTOM,
    ): Assignment {
        if (striker == null) return NONE
        val center = striker.center
        if (side == com.robin.carromai.vision.screen.PlayerSide.UNKNOWN) {
            return Assignment(ObjectOwner.UNKNOWN, LOW_CONFIDENCE)
        }
        if (side.onBaseline(center, params.baselineInset, params.baselineBand, params.baselineEdgeMargin)) {
            return Assignment(ObjectOwner.MINE, distanceConfidence(center, side, params))
        }
        val other = side.opposite
        if (other.onBaseline(center, params.baselineInset, params.baselineBand, params.baselineEdgeMargin)) {
            return Assignment(ObjectOwner.OPPONENT, distanceConfidence(center, other, params))
        }
        return Assignment(ObjectOwner.UNKNOWN, LOW_CONFIDENCE)
    }

    /** 1.0 on the painted line, falling to [LOW_CONFIDENCE] at the edge of the band. */
    private fun distanceConfidence(
        center: com.robin.carromai.vision.board.BoardPoint,
        baseline: com.robin.carromai.vision.screen.PlayerSide,
        params: ObjectParams,
    ): Double {
        val line = when (baseline) {
            com.robin.carromai.vision.screen.PlayerSide.TOP,
            com.robin.carromai.vision.screen.PlayerSide.LEFT -> params.baselineInset
            com.robin.carromai.vision.screen.PlayerSide.BOTTOM,
            com.robin.carromai.vision.screen.PlayerSide.RIGHT -> 1.0 - params.baselineInset
            com.robin.carromai.vision.screen.PlayerSide.UNKNOWN -> return LOW_CONFIDENCE
        }
        val fixed = if (baseline.horizontal) center.y else center.x
        return confidence(abs(fixed - line), params)
    }

    /** 1.0 on the painted line, falling to [LOW_CONFIDENCE] at the edge of the band. */
    private fun confidence(distance: Double, params: ObjectParams): Double {
        val share = (distance / params.baselineBand).coerceIn(0.0, 1.0)
        return (MAX_CONFIDENCE - (MAX_CONFIDENCE - LOW_CONFIDENCE) * share).coerceIn(LOW_CONFIDENCE, MAX_CONFIDENCE)
    }

    /** Applies [assign] to every object, leaving non-strikers untouched. */
    fun apply(
        objects: List<DetectedObject>,
        params: ObjectParams = ObjectParams(),
        side: com.robin.carromai.vision.screen.PlayerSide = com.robin.carromai.vision.screen.PlayerSide.BOTTOM,
    ): List<DetectedObject> =
        objects.map { object0 ->
            if (object0.type != ObjectType.STRIKER) {
                object0.copy(owner = ObjectOwner.NONE, ownerConfidence = 0.0)
            } else {
                val assignment = assign(object0, params, side)
                object0.copy(owner = assignment.owner, ownerConfidence = assignment.confidence)
            }
        }

    private const val MAX_CONFIDENCE = 0.95
    private const val LOW_CONFIDENCE = 0.35
}
