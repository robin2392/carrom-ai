package com.robin.carromai.vision.objects

import java.util.Locale

/**
 * What a detected disc is, as far as the image evidence supports it.
 *
 * The two coin sides are named **white** and **black** because that is what they are in carrom and in
 * the game's default skin - but the classification never tests for those colours. Carrom Pool sells
 * coin skins (the measured frames show violet coins against white-with-green-striped coins), so the
 * two sides are identified *relative to each other*: the brighter coin group is `WHITE_COIN`, the
 * darker one `BLACK_COIN`. [UNKNOWN] is a real answer, not a failure: it means a disc was detected
 * but its colour did not clearly belong to either side.
 */
internal enum class ObjectType {
    WHITE_COIN,
    BLACK_COIN,
    QUEEN,
    STRIKER,
    UNKNOWN,
    ;

    val isCoin: Boolean
        get() = this == WHITE_COIN || this == BLACK_COIN

    fun label(): String = when (this) {
        WHITE_COIN -> "white"
        BLACK_COIN -> "black"
        QUEEN -> "queen"
        STRIKER -> "striker"
        UNKNOWN -> "unknown"
    }
}

/**
 * Whose striker a detected striker is, when the board evidence says so.
 *
 * Ownership is a *board-relative* fact, never a screen one: the player's side is the bottom of the
 * rectified board (`y = 1`), the opponent's the top (`y = 0`), whatever the capture orientation is
 * (the warp already undoes rotation). [UNKNOWN] is the normal answer for a striker that stopped in
 * mid-board after a shot - it is still a striker, just not standing on either baseline.
 */
internal enum class ObjectOwner {
    /** Not a striker, or no ownership question applies. */
    NONE,
    MINE,
    OPPONENT,
    UNKNOWN,
    ;

    fun label(): String = when (this) {
        NONE -> "-"
        MINE -> "mine"
        OPPONENT -> "opponent"
        UNKNOWN -> "owner?"
    }
}

/**
 * Which Carrom Pool family mode the board belongs to.
 *
 * Only [CARROM] has been observed on a real device. [DISC_POOL] and [FREESTYLE] are modelled but
 * **not validated**: nothing in this codebase guesses a mode from pixels, because the two other
 * modes have never been captured, and a wrong mode silently changes the rules a later milestone
 * would apply. An unknown mode is the honest default.
 */
internal enum class GameMode {
    CARROM,
    DISC_POOL,
    FREESTYLE,
    UNKNOWN,
    ;

    fun label(): String = when (this) {
        CARROM -> "carrom"
        DISC_POOL -> "disc-pool"
        FREESTYLE -> "freestyle"
        UNKNOWN -> "mode?"
    }
}

/**
 * How much the temporal filter trusts one object in the current frame.
 *
 * [TENTATIVE] objects are reported (they are real image evidence) but a consumer that acts on the
 * board should prefer [CONFIRMED] ones. Nothing is ever carried over from an older frame: an object
 * missing from the current detection is simply absent.
 */
internal enum class TrackState {
    TENTATIVE,
    CONFIRMED,
}

/**
 * One detected disc, in **board coordinates**: `center` is the normalized centre in the playable
 * surface's 0..1 square, `radius` is a fraction of the playable side.
 *
 * Detection confidence (is this really a disc, at this position and size) and classification
 * confidence (is it really that colour/role) are kept apart on purpose - a perfectly detected disc
 * whose colour is ambiguous is a high-confidence *object* with an uncertain *type*.
 */
internal data class DetectedObject(
    /** Stable within one frame; used by the debug overlay and for matching in tests. */
    val id: Int,
    val type: ObjectType,
    val center: com.robin.carromai.vision.board.BoardPoint,
    val radius: Double,
    /** 0..1: circularity, radius agreement and colour contrast of this candidate. */
    val detectionConfidence: Double,
    /** 0..1: how firmly the type was chosen. */
    val classificationConfidence: Double,
    val track: TrackState = TrackState.TENTATIVE,
    /** Consecutive frames this object has been matched in, including this one. */
    val hits: Int = 1,
    /** Who owns this striker; [ObjectOwner.NONE] for anything that is not a striker. */
    val owner: ObjectOwner = ObjectOwner.NONE,
    /** 0..1: how firmly the owner was established from the baseline position. */
    val ownerConfidence: Double = 0.0,
    /** Mean BGR of the piece as measured, kept so the tracker can compare sides across frames. */
    val colourB: Double = 0.0,
    val colourG: Double = 0.0,
    val colourR: Double = 0.0,
    /**
     * The disc's measured colour composition: the evidence a text coin profile is matched against.
     *
     * Empty when the piece was not sampled (a striker recovered from a glow, or a test fixture), in
     * which case a profile leaves it [DiscOwner.UNKNOWN] rather than guessing.
     */
    val palette: CoinPalette = CoinPalette.EMPTY,
    /**
     * Hysteresis counter for [type]: how many consecutive frames this track's fresh classification
     * has disagreed with the type held. A single disagreeing frame never flips the type.
     */
    val typeVotes: Int = 0,
) {

    /** The same object as a [PieceSample], so colour rules can be applied to tracked objects. */
    fun sample(): PieceSample = PieceSample(
        index = id,
        centerX = center.x,
        centerY = center.y,
        radius = radius,
        meanB = colourB,
        meanG = colourG,
        meanR = colourR,
        fillRatio = 1.0,
    )

    override fun toString(): String = String.format(
        Locale.ROOT,
        "%s(%d)%s at (%.3f,%.3f) r=%.3f det=%.2f cls=%.2f %s x%d",
        type.label(),
        id,
        if (type == ObjectType.STRIKER) "[" + owner.label() + "]" else "",
        center.x,
        center.y,
        radius,
        detectionConfidence,
        classificationConfidence,
        track.name.lowercase(Locale.ROOT),
        hits,
    )
}

/** A piece as measured from the image, before any naming: the input of [PieceClassifier]. */
internal data class PieceSample(
    val index: Int,
    val centerX: Double,
    val centerY: Double,
    val radius: Double,
    val meanB: Double,
    val meanG: Double,
    val meanR: Double,
    /** Cluster area / (pi r^2); ~1 for a clean disc, lower when the disc is cut by an overlap. */
    val fillRatio: Double,
    /**
     * The radius of the largest circle that fits inside the group, before any area correction.
     *
     * [radius] is the honest size to *report*; this is the honest size to *compare*, because it cannot
     * be inflated by something the group swallowed (a coin merged with a printed line reports a large
     * area radius, but its inscribed radius is still a coin's).
     */
    val inscribedRadius: Double = radius,
) {

    /** Perceptual brightness, 0..255 (the same weights OpenCV uses for gray). */
    val luminance: Double
        get() = 0.114 * meanB + 0.587 * meanG + 0.299 * meanR

    /** How red the piece is compared with its own green and blue, 0..255-ish. */
    val redness: Double
        get() = meanR - (meanG + meanB) / 2.0

    /** Saturation-like spread of the three channels: a grey disc is near 0. */
    val chroma: Double
        get() = maxOf(meanR, meanG, meanB) - minOf(meanR, meanG, meanB)

    fun colourDistanceTo(other: PieceSample): Double = colourDistance(
        meanB,
        meanG,
        meanR,
        other.meanB,
        other.meanG,
        other.meanR,
    )

    companion object {
        fun colourDistance(
            b1: Double,
            g1: Double,
            r1: Double,
            b2: Double,
            g2: Double,
            r2: Double,
        ): Double = kotlin.math.sqrt(
            (b1 - b2) * (b1 - b2) + (g1 - g2) * (g1 - g2) + (r1 - r2) * (r1 - r2),
        )
    }
}
