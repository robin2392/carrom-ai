package com.robin.carromai.vision.objects

import com.robin.carromai.vision.board.BoardPoint
import kotlin.math.sqrt

/**
 * Turns per-frame object detections into a board state that is not shaken by one noisy frame.
 *
 * The philosophy is the board filter's, scaled down: an object only counts as
 * [TrackState.CONFIRMED] after it has been seen in [ObjectParams.confirmHits] consecutive frames, and
 * nothing is ever forwarded from an earlier frame - an object missing from *this* detection is absent
 * from the state, so a coin that rolled away cannot leave a ghost behind.
 *
 * Matching is positional and cheap: nearest centre within [ObjectParams.matchDistance] board units,
 * each previous object used at most once. That is enough for the one thing tracking is needed for here
 * - "is this the same coin as last frame" - and it is bounded (one list of the previous frame, no
 * history, no growth).
 *
 * ### Two things outlive a frame, deliberately
 * - **The coin-side reference.** A new frame's measurement is blended into the old one
 *   ([ObjectParams.referenceBlend]) instead of replacing it, so a frame with two coins cannot snap the
 *   sides to a new pair of colours.
 * - **A matched object's type.** The first live session measured the same blue-grey coins reported as
 *   `white` in one frame and `black` in the next. A fresh classification now has to disagree with the
 *   held type in [ObjectParams.typeFlipVotes] *consecutive* frames before it is adopted; the vote
 *   counter falls on agreement, so an alternating (flapping) classification never flips at all, while
 *   a genuine change - a coin skin swap, a piece leaving in a new role - is adopted within two frames.
 * Nothing else is remembered: an object missing from this frame is absent from the state.
 *
 * Pure Kotlin, JVM-tested (`ObjectStabilityTest`).
 */
internal class ObjectStability(private val params: ObjectParams = ObjectParams()) {

    private var previous: List<DetectedObject> = emptyList()
    private var reference: PieceClassifier.CoinReference? = null

    /**
     * Applies the filter to one frame's objects and returns them with [DetectedObject.track] and
     * [DetectedObject.hits] set. Ids are carried over from the matching previous object where there
     * is one, so the debug overlay and logs stay stable across frames.
     */
    fun update(
        objects: List<DetectedObject>,
        reference: PieceClassifier.CoinReference? = null,
    ): List<DetectedObject> {
        // Persist the coin sides as long as this board is being tracked; a frame with one coin cannot
        // re-derive them, but it can still use them. A new measurement is blended in rather than
        // replacing the old one, so a sparse frame cannot re-seed the sides from a single hue.
        if (reference != null) {
            val held = this.reference
            this.reference = if (held == null) reference else blend(held, reference)
        }

        val used = BooleanArray(previous.size)
        val result = ArrayList<DetectedObject>(objects.size)

        for (object0 in objects) {
            var bestIndex = -1
            var bestDistance = Double.MAX_VALUE
            for (index in previous.indices) {
                if (used[index]) continue
                val candidate = previous[index]
                val distance = distance(object0.center, candidate.center)
                if (distance <= params.matchDistance && distance < bestDistance) {
                    bestDistance = distance
                    bestIndex = index
                }
            }
            if (bestIndex >= 0) {
                used[bestIndex] = true
                val previousObject = previous[bestIndex]
                val hits = previousObject.hits + 1
                val held = holdType(previousObject, object0)
                result.add(
                    object0.copy(
                        id = previousObject.id,
                        hits = hits,
                        type = held.type,
                        classificationConfidence = held.confidence,
                        typeVotes = held.votes,
                        track = if (hits >= params.confirmHits) TrackState.CONFIRMED else TrackState.TENTATIVE,
                    ),
                )
            } else {
                result.add(
                    object0.copy(
                        hits = 1,
                        track = if (params.confirmHits <= 1) TrackState.CONFIRMED else TrackState.TENTATIVE,
                    ),
                )
            }
        }

        previous = result
        return result
    }

    /** What a matched track should report as its type, and with which confidence. */
    private data class Held(val type: ObjectType, val confidence: Double, val votes: Int)

    /**
     * Applies the type hysteresis: a single disagreeing frame is not enough to relabel a coin.
     *
     * The held type's own confidence is kept while it is held, because the evidence for it has not
     * been refuted - it has merely been contradicted once. Gaining a type (`UNKNOWN` -> coin) needs no
     * hysteresis at all: that is knowledge arriving, not a contradiction.
     */
    private fun holdType(previous: DetectedObject, fresh: DetectedObject): Held {
        if (previous.type == fresh.type) {
            return Held(fresh.type, fresh.classificationConfidence, 0)
        }
        if (previous.type == ObjectType.UNKNOWN) {
            return Held(fresh.type, fresh.classificationConfidence, 0)
        }
        val votes = previous.typeVotes + 1
        if (votes >= params.typeFlipVotes) {
            return Held(fresh.type, fresh.classificationConfidence, 0)
        }
        return Held(previous.type, previous.classificationConfidence, votes)
    }

    /** Blends a fresh coin-side measurement into the held one. */
    private fun blend(
        held: PieceClassifier.CoinReference,
        fresh: PieceClassifier.CoinReference,
    ): PieceClassifier.CoinReference {
        val keep = params.referenceBlend
        fun mix(a: Triple<Double, Double, Double>, b: Triple<Double, Double, Double>) = Triple(
            a.first * keep + b.first * (1 - keep),
            a.second * keep + b.second * (1 - keep),
            a.third * keep + b.third * (1 - keep),
        )
        return PieceClassifier.CoinReference(
            whiteBgr = mix(held.whiteBgr, fresh.whiteBgr),
            blackBgr = mix(held.blackBgr, fresh.blackBgr),
        )
    }

    /** True when the object is close enough to a previously seen object to be "the same object". */
    fun isSameObject(a: DetectedObject, b: DetectedObject): Boolean =
        distance(a.center, b.center) <= params.matchDistance

    /** The coin sides last seen, or null before any frame established them. */
    fun coinReference(): PieceClassifier.CoinReference? = reference

    /** Forgets the tracked objects; the next frame starts every object as new. */
    fun reset() {
        previous = emptyList()
        reference = null
    }

    private fun distance(a: BoardPoint, b: BoardPoint): Double {
        val dx = a.x - b.x
        val dy = a.y - b.y
        return sqrt(dx * dx + dy * dy)
    }
}
