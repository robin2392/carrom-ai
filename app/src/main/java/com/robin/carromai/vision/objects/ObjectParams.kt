package com.robin.carromai.vision.objects

/**
 * Every tunable of object detection, in one place, validated on construction.
 *
 * The size numbers come from measuring the target game: in a rectified 512 px board, a Carrom Pool
 * coin is ~12.4 px in radius (0.024 of the board side) and the striker ~17 px (0.033), i.e. 1.35x the
 * coin radius. The ranges are deliberately wider than the measurement so a slightly different board
 * size or skin still fits, but narrow enough that the printed corner circles (0.03-0.05 of the board
 * but *ring-shaped*, so their filled-disc test fails) and the centre circle are not accepted.
 */
internal data class ObjectParams(
    /**
     * Smallest and largest accepted piece radius, as a fraction of the playable side.
     *
     * Measured on real Carrom Pool frames (512 px warp of the playable square) across two skins: coins
     * 12.0-14.0 px (0.023-0.027), the striker 15.8-18.8 px (0.031-0.037). The band is deliberately
     * wide enough for the smaller classic-skin coins, because the eight amber discs the game paints
     * near its corners measure 11.8-12.7 px - *the same size as those coins* - so size cannot be used
     * to refuse them. They are refused by colour instead: they match neither coin side and are
     * reported as uncertain objects rather than being counted as coins.
     */
    val minRadius: Double = 0.016,
    val maxRadius: Double = 0.048,
    /**
     * Distance in chromaticity (after dividing each pixel by its own channel sum) from the board's own
     * colour at which a pixel counts as a piece.
     *
     * Chromaticity, not brightness: the wood's vignetting, grain and the game's aiming overlay change
     * how bright the wood is but not what colour it is. Measured on a real frame, pieces sit 0.19-0.40
     * away from the wood while the printed ink stays within 0.07. 0.07 is used because the classic
     * silver coin sits at 0.12 and must not be lost to the opening; the grain that this admits is
     * removed by the opening and then by the radius filters.
     */
    val chromaticityDistance: Double = 0.07,
    /**
     * Channel sum below which a pixel is too dark to have a meaningful hue and counts as a piece.
     *
     * This is what catches a black coin: a black disc has no chroma to compare, but it is dark, and a
     * carrom board's own ink is *dark brown*, which still has a hue.
     */
    val darkLevel: Int = 30,
    /**
     * Radius, in warp pixels, of the opening that removes everything thinner than a piece: the printed
     * lines, the wood grain and the aiming dots. Two pixels is enough at 512 px and leaves a coin
     * (radius 14) untouched.
     */
    val openRadius: Int = 2,
    /**
     * How thin a gap inside one piece may be and still be sealed, in warp pixels.
     *
     * A pale coin's shaded rim is close in hue to the lit wood, so the chroma test can break its own
     * mask into a rim ring plus a smaller inner disc. Each of those pieces is **not** a coin, and on a
     * live frame eleven such fragments were refused as "below min radius" while the coins themselves
     * were on the board. Sealing closes gaps up to `2 * sealRadius` and fills an enclosed hole that is
     * no bigger than a piece, so one disc measures as one disc. Two coins standing apart are separated
     * by more than this, and two coins that touch were already one component and are split again by
     * [ObjectSplitter]'s distance transform. 0 disables sealing.
     */
    val sealRadius: Int = 2,
    /**
     * Radius floor for the distance-transform core, as a fraction of [minRadius].
     *
     * Two touching coins still have two separate distance-transform cores this tall; the bridge
     * between them is thinner. This is what splits a touching pair instead of turning it into one
     * long "coin".
     */
    val coreRadiusRatio: Double = 0.75,
    /** Minimum filled-circle ratio (area / pi r^2) for a cluster to be a disc rather than a smear. */
    val minFillRatio: Double = 0.55,
    /**
     * Maximum filled-circle ratio: above this the group cannot be one disc at all.
     *
     * A disc is ~1.0; a half-covered coin is ~0.7-0.9. Anything well above 1.0 has more pixels than
     * the circle its own radius implies - two overlapping coins, or an elongated shape such as the
     * aiming arrow.
     */
    val maxFillRatio: Double = 2.00,
    /**
     * Above this fill ratio the group's area, not its inscribed circle, gives the better radius.
     *
     * A coin whose artwork leaves a gap inside it (the queen in the target game) inscribes a smaller
     * circle than its true radius, while its area stays right; a half-merged pair shows the same
     * symptom. Below the threshold the inscribed radius is the honest measurement.
     */
    val areaRadiusFillThreshold: Double = 1.30,
    /**
     * Area, in multiples of `pi r^2` from the group's own peak radius, above which the group must be
     * more than one disc and is refined into its cores.
     */
    val overlapAreaFactor: Double = 1.20,
    /** Radius agreement (distance-transform radius vs area radius) below which confidence drops. */
    val radiusAgreementFloor: Double = 0.75,
    /**
     * A piece this much larger than the coin reference is a striker candidate.
     *
     * Measured with the *inscribed* radius on real frames: coins 13.7-14.0 px, the striker 15.8 px, so
     * 1.10 separates them (1.18, which the first measurement suggested, was based on a striker's
     * inflated area radius and rejected the real striker). The uniqueness test plus the colour evidence
     * keep a merged coin from being promoted instead.
     */
    val strikerRadiusRatio: Double = 1.10,
    /**
     * How far past [maxRadius] a component may be and still be a candidate for glow recovery.
     *
     * Measured in M4.3: the highlighted striker's component is 0.053 of the board side against a
     * 0.048 ceiling, i.e. 1.10x, while the striker disc inside it is 0.0315. The live probe then showed
     * the merged blob is bigger still than the first estimate: the flares and the halo together put it
     * well past 0.084, so the ceiling is 2.5x (0.12) - still far below a coin field, and the recovery's
     * own disc band (0.026-0.046) is what actually decides a striker.
     */
    val glowRadiusFactor: Double = 2.5,
    /** Share of the ring around a recovered disc that must be gold before the glow is believed. */
    val glowMinShare: Double = 0.20,
    /**
     * Brightness ceiling for the dark disc inside a glow.
     *
     * The striker artwork is dark navy/silver (luma well under 100 on real frames) while the glow and
     * the wood are both far above it; 110 separates them with margin on every frame measured.
     */
    val glowDiscMaxLuminance: Double = 110.0,
    /**
     * Smallest and largest striker-disc radius, as a fraction of the board side.
     *
     * Measured on the rectified board of the live captures: the striker disc is 0.033 and the coin
     * 0.023-0.027. The floor is deliberately below the striker so the *relative* floor against this
     * frame's own coins ([strikerRadiusRatio]) is what rejects a coin, not a fixed number that would
     * break on a differently scaled board.
     */
    val strikerDiscMinRadius: Double = 0.025,
    val strikerDiscMaxRadius: Double = 0.046,
    /** Colour distance from both coin groups a striker candidate needs for full confidence. */
    val strikerColourDistance: Double = 40.0,
    /** How red a piece must be (R - (G+B)/2, 0..255) before it can be the queen. */
    val queenRedness: Double = 35.0,
    /**
     * Share of a piece's colour spread that must be red for it to be the queen.
     *
     * This is what separates the crimson queen from the gold striker: both are "red" by channel
     * difference, but the striker is orange, so most of its spread is not red. Measured on real
     * frames, the queen is ~0.98, the gold striker ~0.6 and the board's amber printing ~0.75.
     *
     * 0.78 keeps the queen (0.98) clear of both while refusing the *orange puck skins* that sit at
     * ~0.71: a full side of orange pieces must not crown one of itself as the queen.
     */
    val queenRedRatio: Double = 0.78,
    /**
     * A queen candidate with a piece this close in colour is not the queen.
     *
     * The game's painted corner discs are a warm amber that clears the red test, and there are eight of
     * them; a real queen is **unique** in her colour on the board. A tolerance of one duplicate would
     * let a pair of orange pucks crown one of themselves, so no duplicate is allowed.
     */
    val queenColourDuplicateDistance: Double = 40.0,
    val queenColourDuplicateCount: Int = 1,
    /** Minimum chroma for a piece to be coloured at all; below this it is a grey disc. */
    val minChroma: Double = 12.0,
    /**
     * Colour distance from both coin prototypes above which a coin's colour is treated as ambiguous
     * (`UNKNOWN`) rather than forced into a side.
     *
     * Measured: one side's own coins differ by up to ~70 between a glossy highlight and a shaded rim
     * (the classic silver coins span 195-255), while the board's painted discs sit 200-230 away from
     * every coin colour. 90 admits a side's own variation and still refuses the printing.
     */
    val ambiguousColourDistance: Double = 90.0,
    /** Radius, as a fraction of the board side, of the region sampled for a piece's mean colour. */
    val colourSampleRatio: Double = 0.55,
    /**
     * How many discs must share a colour before that group can be board furniture.
     *
     * The target game paints eight amber discs near the corners; a group of four is the smallest
     * that can still be recognised when overlap hides half of them.
     */
    val markingMinCount: Int = 4,
    /**
     * Colour distance within which two discs belong to the same painted group, in BGR units.
     *
     * Measured on the amber discs: they differ by under 20 between their lit and shaded halves, while
     * a coin is 200+ away from them. 50 keeps one group while never merging a skin with the printing.
     */
    val markingColourTolerance: Double = 50.0,
    /**
     * How far from the board's centre, on **both** axes, a painted disc sits, in board units.
     *
     * Measured on the amber furniture: every one of the eight sits at |dx| = 0.16..0.35 and
     * |dy| = 0.15..0.35 from the centre. The coin flower of the opening arrangement is inside 0.15,
     * so this band is what keeps furniture detection away from the actual coins.
     */
    val markingCornerInset: Double = 0.14,
    /** Share of a colour group that must have a 180-degree partner for it to be printed furniture. */
    val markingMinSymmetry: Double = 0.5,
    /** Position tolerance, in board units, for the 180-degree partner test. */
    val markingSymmetryTolerance: Double = 0.035,
    /**
     * Board-relative height of a baseline, as a fraction of the playable side.
     *
     * Measured on real frames: the opponent's striker rests at y = 0.21 and the player's at y = 0.84
     * of the rectified board, i.e. 0.21 and 0.16 in from their own edge. 0.20 splits the difference
     * and the band below covers both.
     */
    val baselineInset: Double = 0.20,
    /** How far from a baseline, in board units, a striker may sit and still be called owned. */
    val baselineBand: Double = 0.09,
    /** How far from the left/right edge a blunt baseline position must be to count as on it. */
    val baselineEdgeMargin: Double = 0.06,
    /**
     * Disagreeing frames needed before a tracked object's type is allowed to change.
     *
     * This is the fix for the side flapping measured on the blue-grey skin, where the same coins were
     * `white` in one frame and `black` the next. The counter rises on disagreement and falls on
     * agreement, so a persistent change flips within two frames while an alternating one never does.
     */
    val typeFlipVotes: Int = 2,
    /** Share of the previous coin-side reference kept when a new frame offers one (0..1). */
    val referenceBlend: Double = 0.6,
    /**
     * Most pieces a carrom board can hold, plus slack: 19 coins, the queen and the striker.
     *
     * More candidates than this means the "board" is not a board in play (a splash screen, artwork or
     * a menu), so the object stage reports an incomplete detection instead of a 200-object state.
     */
    val maxPlausiblePieces: Int = 40,
    /** Piece-mask coverage above which the frame cannot be a carrom board in play. */
    val maxMaskCoverage: Double = 0.30,
    /** Objects further apart than this (board units) are different objects across frames. */
    val matchDistance: Double = 0.045,
    /** Consecutive frames an object needs before it is [TrackState.CONFIRMED]. */
    val confirmHits: Int = 2,
) {

    init {
        require(minRadius > 0.0 && minRadius < maxRadius) { "minRadius must be below maxRadius" }
        require(maxRadius < 0.5) { "maxRadius must be a fraction of the board side" }
        require(chromaticityDistance > 0.0 && chromaticityDistance < 1.0) {
            "chromaticityDistance must be a small positive distance"
        }
        require(darkLevel in 0..255) { "darkLevel must be a channel level" }
        require(openRadius in 0..8) { "openRadius must be a small pixel radius" }
        require(sealRadius in 0..8) { "sealRadius must be a small pixel radius" }
        require(areaRadiusFillThreshold > 0.0) { "areaRadiusFillThreshold must be positive" }
        require(coreRadiusRatio in 0.1..1.0) { "coreRadiusRatio must be within (0,1]" }
        require(minFillRatio in 0.0..1.0) { "minFillRatio must be a ratio" }
        require(maxFillRatio > minFillRatio) { "maxFillRatio must be above minFillRatio" }
        require(overlapAreaFactor > 1.0) { "overlapAreaFactor must be above 1" }
        require(radiusAgreementFloor in 0.0..1.0) { "radiusAgreementFloor must be a ratio" }
        require(strikerRadiusRatio > 1.0) { "strikerRadiusRatio must be above 1" }
        require(glowRadiusFactor >= 1.0 && glowRadiusFactor < 3.0) { "glowRadiusFactor must be a modest multiple" }
        require(glowMinShare in 0.0..1.0) { "glowMinShare must be a share" }
        require(glowDiscMaxLuminance in 0.0..255.0) { "glowDiscMaxLuminance must be a level" }
        require(strikerDiscMinRadius > 0.0 && strikerDiscMinRadius < strikerDiscMaxRadius) {
            "striker disc radius band must be ordered"
        }
        require(strikerDiscMaxRadius < maxRadius) { "a recovered striker disc must fit inside maxRadius" }
        require(strikerColourDistance >= 0.0) { "strikerColourDistance cannot be negative" }
        require(queenRedness in 0.0..255.0) { "queenRedness must be a channel difference" }
        require(queenRedRatio in 0.0..1.0) { "queenRedRatio must be a ratio" }
        require(queenColourDuplicateCount >= 1) { "queenColourDuplicateCount must be positive" }
        require(minChroma in 0.0..255.0) { "minChroma must be a channel difference" }
        require(ambiguousColourDistance >= 0.0) { "ambiguousColourDistance cannot be negative" }
        require(colourSampleRatio in 0.1..1.0) { "colourSampleRatio must be within (0,1]" }
        require(markingMinCount >= 2) { "markingMinCount must be at least 2" }
        require(markingColourTolerance > 0.0) { "markingColourTolerance must be positive" }
        require(markingCornerInset > 0.0 && markingCornerInset < 0.45) {
            "markingCornerInset must be a small fraction of the board side"
        }
        require(markingMinSymmetry in 0.0..1.0) { "markingMinSymmetry must be a share" }
        require(markingSymmetryTolerance > 0.0 && markingSymmetryTolerance < 0.2) {
            "markingSymmetryTolerance must be a small distance"
        }
        require(baselineInset > 0.0 && baselineInset < 0.5) { "baselineInset must be a fraction" }
        require(baselineBand > 0.0 && baselineBand < 0.5) { "baselineBand must be a fraction" }
        require(baselineEdgeMargin in 0.0..0.45) { "baselineEdgeMargin must be a small fraction" }
        require(typeFlipVotes >= 1) { "typeFlipVotes must be positive" }
        require(referenceBlend in 0.0..1.0) { "referenceBlend must be a share" }
        require(maxPlausiblePieces in 20..200) { "maxPlausiblePieces must be a plausible count" }
        require(maxMaskCoverage in 0.05..1.0) { "maxMaskCoverage must be a ratio" }
        require(matchDistance > 0.0 && matchDistance < 0.5) { "matchDistance must be a small distance" }
        require(confirmHits >= 1) { "confirmHits must be positive" }
    }

    /** The coin radius the core threshold is built around, in pixels of a [warpSize] board. */
    fun expectedCoinRadiusPx(warpSize: Int): Double = warpSize * 0.024
}
