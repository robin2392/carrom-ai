package com.robin.carromai.vision.screen

import com.robin.carromai.vision.board.BoardPoint
import com.robin.carromai.vision.objects.CoinColour
import com.robin.carromai.vision.objects.CoinPalette
import com.robin.carromai.vision.objects.DetectedObject
import com.robin.carromai.vision.objects.DiscOwner
import com.robin.carromai.vision.objects.ObjectOwner
import com.robin.carromai.vision.objects.ObjectReport
import com.robin.carromai.vision.objects.ObjectStatus
import com.robin.carromai.vision.objects.ObjectType
import com.robin.carromai.overlay.ShotText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The written coin profile: parsing, palette matching, sample priority and the honesty rules.
 *
 * The point of every test here is the same: the text the player types is *evidence*, never a magic
 * classifier. A disc that does not clearly fit stays UNKNOWN instead of being assigned to make a plan.
 */
class PlayerCoinProfileTest {

    private fun palette(vararg shares: Pair<CoinColour, Double>): CoinPalette = CoinPalette(
        fractions = shares.toMap(),
        samples = 400,
    )

    private fun paletteWithGrey(luminance: Double, vararg shares: Pair<CoinColour, Double>): CoinPalette =
        CoinPalette(
            fractions = shares.toMap(),
            samples = 400,
            greyLuminance = luminance,
        )

    private val whiteGreen = palette(
        CoinColour.WHITE to 0.52,
        CoinColour.GREEN to 0.31,
        CoinColour.GREY to 0.17,
    )

    private val pureWhite = palette(CoinColour.WHITE to 0.88, CoinColour.GREY to 0.12)

    private val violet = palette(
        CoinColour.PURPLE to 0.72,
        CoinColour.WHITE to 0.13,
        CoinColour.BLUE to 0.15,
    )

    private val boardAmber = palette(
        CoinColour.ORANGE to 0.62,
        CoinColour.YELLOW to 0.24,
        CoinColour.GREY to 0.14,
    )

    // --- Parsing ----------------------------------------------------------------------------

    @Test
    fun `natural colour descriptions parse into families`() {
        assertEquals(setOf(CoinColour.WHITE), CoinDescription.parse("white").colours)
        assertEquals(
            setOf(CoinColour.WHITE, CoinColour.GREEN),
            CoinDescription.parse("white with green stripes").colours,
        )
        assertEquals(
            setOf(CoinColour.WHITE, CoinColour.GREEN),
            CoinDescription.parse("Green and white").colours,
        )
        assertEquals(
            setOf(CoinColour.RED, CoinColour.BLACK, CoinColour.BLUE),
            CoinDescription.parse("black, red and dark blue").colours,
        )
        // Pattern words are not unknown colours and not invented ones.
        assertTrue(CoinDescription.parse("white with green stripes").unknownWords.isEmpty())
        assertEquals(listOf("metallic"), CoinDescription.parse("metallic white").unknownWords)
    }

    // --- One colour per player --------------------------------------------------------------

    @Test
    fun `a white-only profile claims white coins and not violet ones`() {
        val profile = PlayerCoinProfile(myDescription = "white")

        assertEquals(DiscOwner.MINE, profile.classify(pureWhite).owner)
        assertEquals(DiscOwner.UNKNOWN, profile.classify(violet).owner)
        // The violet coin is not the user's, but with no opponent description it is not invented for
        // the opponent either.
        assertNotEquals(DiscOwner.OPPONENT, profile.classify(violet).owner)
    }

    // --- Stripes and several colours --------------------------------------------------------

    @Test
    fun `white and green matches a striped coin and rejects a plain one`() {
        val profile = PlayerCoinProfile(myDescription = "white and green")

        assertEquals(DiscOwner.MINE, profile.classify(whiteGreen).owner)
        assertEquals("a plain white coin lacks the green half", DiscOwner.UNKNOWN, profile.classify(pureWhite).owner)
    }

    @Test
    fun `a player may be described with three colours`() {
        val profile = PlayerCoinProfile(myDescription = "white, green and blue")
        val tricolour = palette(
            CoinColour.WHITE to 0.40,
            CoinColour.GREEN to 0.28,
            CoinColour.BLUE to 0.22,
            CoinColour.GREY to 0.10,
        )

        assertEquals(DiscOwner.MINE, profile.classify(tricolour).owner)
        assertTrue(profile.classify(tricolour).confidence > 0.6)
    }

    @Test
    fun `two different descriptions separate the two players`() {
        val profile = PlayerCoinProfile(
            myDescription = "white and green",
            opponentDescription = "violet",
        )

        assertEquals(DiscOwner.MINE, profile.classify(whiteGreen).owner)
        assertEquals(DiscOwner.OPPONENT, profile.classify(violet).owner)
        assertEquals(DiscOwner.UNKNOWN, profile.classify(boardAmber).owner)
    }

    // --- Grey is folded by brightness, not split evenly --------------------------------------

    @Test
    fun `dark grey belongs to a black coin not to a white description`() {
        // Measured on the live board: a black coin is 65% grey at luminance 65, 34% black.
        val blackDisc = paletteWithGrey(
            65.0,
            CoinColour.GREY to 0.65,
            CoinColour.BLACK to 0.34,
        )
        val profile = PlayerCoinProfile(myDescription = "white", opponentDescription = "black")

        val verdict = profile.classify(blackDisc)

        assertEquals(verdict.evidence, DiscOwner.OPPONENT, verdict.owner)
        assertTrue(verdict.evidence, verdict.confidence > 0.8)
        assertEquals(0.0, profile.descriptionScore(setOf(CoinColour.WHITE), blackDisc), 1e-6)
    }

    @Test
    fun `shadowed white still matches white when its grey is bright`() {
        val shadowedWhite = paletteWithGrey(
            165.0,
            CoinColour.WHITE to 0.40,
            CoinColour.GREY to 0.60,
        )
        val profile = PlayerCoinProfile(myDescription = "white", opponentDescription = "black")

        assertEquals(DiscOwner.MINE, profile.classify(shadowedWhite).owner)
    }

    @Test
    fun `grey brightness survives a saved sample`() {
        val sample = VisualSample.of(
            paletteWithGrey(65.0, CoinColour.GREY to 0.65, CoinColour.BLACK to 0.34),
            "#4",
        )

        val decoded = VisualSample.decode(sample.encode())

        assertEquals(65.0, decoded!!.palette.greyLuminance, 0.001)
        assertEquals(sample.encode(), decoded.encode())
    }

    @Test
    fun `samples pinned to both sides from the same disc colour warn about the overlap`() {
        val same = paletteWithGrey(65.0, CoinColour.GREY to 0.65, CoinColour.BLACK to 0.34)
        val profile = PlayerCoinProfile(
            mySamples = listOf(VisualSample.of(same, "#1")),
            opponentSamples = listOf(VisualSample.of(same, "#2")),
        )

        assertTrue(
            profile.validation.toString(),
            profile.validation.any { it.contains("samples look the same") },
        )
    }

    // --- Conflicting configurations ---------------------------------------------------------

    @Test
    fun `identical descriptions cannot tell the players apart`() {
        val profile = PlayerCoinProfile(myDescription = "white", opponentDescription = "white")

        assertTrue(profile.validation.any { it.contains("cannot tell the two players apart") })
        assertEquals(DiscOwner.UNKNOWN, profile.classify(pureWhite).owner)
    }

    @Test
    fun `overlapping descriptions report the shared colour and still separate on the rest`() {
        val profile = PlayerCoinProfile(myDescription = "white", opponentDescription = "white and green")

        assertTrue(profile.validation.any { it.contains("Both descriptions contain white") })
        assertEquals(DiscOwner.MINE, profile.classify(pureWhite).owner)
        assertEquals(DiscOwner.OPPONENT, profile.classify(whiteGreen).owner)
    }

    @Test
    fun `empty descriptions mean automatic mode`() {
        val profile = PlayerCoinProfile()

        assertFalse(profile.configured)
        assertEquals(DiscOwner.MINE, profile.classify(whiteGreen, fallback = DiscOwner.MINE).owner)
        assertEquals(DiscOwner.OPPONENT, profile.classify(violet, fallback = DiscOwner.OPPONENT).owner)
        assertTrue(profile.validation.first().startsWith("Automatic"))
    }

    @Test
    fun `one side missing warns that the other coins stay unknown`() {
        val profile = PlayerCoinProfile(myDescription = "white")

        assertTrue(profile.validation.any { it.contains("Opponent coins: no description") })
    }

    // --- Samples outrank descriptions -------------------------------------------------------

    @Test
    fun `a pinned sample decides an otherwise identical description`() {
        val profile = PlayerCoinProfile(
            myDescription = "white",
            opponentDescription = "white",
            mySamples = listOf(VisualSample.of(whiteGreen, "#3")),
            opponentSamples = listOf(VisualSample.of(violet, "#7")),
        )

        assertTrue(profile.calibrated)
        assertEquals(DiscOwner.MINE, profile.classify(whiteGreen).owner)
        assertEquals(DiscOwner.OPPONENT, profile.classify(violet).owner)
    }

    @Test
    fun `a sample outranks a contradictory description`() {
        // The player described their coins wrongly, then pinned the right disc.
        val profile = PlayerCoinProfile(
            myDescription = "violet",
            mySamples = listOf(VisualSample.of(whiteGreen, "#2")),
        )

        assertEquals(DiscOwner.MINE, profile.classify(whiteGreen).owner)
    }

    @Test
    fun `samples pinned to both players that overlap establish nothing`() {
        val profile = PlayerCoinProfile(
            mySamples = listOf(VisualSample.of(violet, "#1")),
            opponentSamples = listOf(VisualSample.of(violet, "#2")),
        )

        assertEquals(DiscOwner.UNKNOWN, profile.classify(violet).owner)
    }

    @Test
    fun `a sample round-trips through its persisted form`() {
        val original = VisualSample.of(whiteGreen, "#5")
        val decoded = VisualSample.decode(original.encode())

        assertEquals(original.encode(), decoded?.encode())
        assertTrue(decoded!!.palette.measured)
    }

    // --- Low confidence and unmeasured discs ------------------------------------------------

    @Test
    fun `a mostly unknown palette is not forced into a side`() {
        val profile = PlayerCoinProfile(myDescription = "white")
        val faint = palette(CoinColour.WHITE to 0.03, CoinColour.ORANGE to 0.97)

        val verdict = profile.classify(faint)

        assertEquals(DiscOwner.UNKNOWN, verdict.owner)
        assertTrue(verdict.evidence, verdict.evidence.contains("below the match floor"))
    }

    @Test
    fun `a disc with no measured palette stays unknown`() {
        val profile = PlayerCoinProfile(myDescription = "white")

        val verdict = profile.classify(CoinPalette.EMPTY)

        assertEquals(DiscOwner.UNKNOWN, verdict.owner)
        assertTrue(verdict.evidence.contains("no palette"))
    }

    @Test
    fun `board printing never matches a player description`() {
        val profile = PlayerCoinProfile(
            myDescription = "white and green",
            opponentDescription = "violet",
        )

        assertEquals(DiscOwner.UNKNOWN, profile.classify(boardAmber).owner)
    }

    // --- Ownership in the game state --------------------------------------------------------

    private fun coin(id: Int, type: ObjectType, palette: CoinPalette, x: Double = 0.5, y: Double = 0.5) =
        DetectedObject(
            id = id,
            type = type,
            center = BoardPoint(x, y),
            radius = 0.024,
            detectionConfidence = 0.95,
            classificationConfidence = 0.9,
            palette = palette,
        )

    private fun report(coins: List<DetectedObject>): ObjectReport {
        val striker = DetectedObject(
            id = 99,
            type = ObjectType.STRIKER,
            center = BoardPoint(0.5, 0.84),
            radius = 0.033,
            detectionConfidence = 0.95,
            classificationConfidence = 0.9,
            owner = ObjectOwner.MINE,
            ownerConfidence = 0.9,
        )
        return ObjectReport(
            status = ObjectStatus.READY,
            objects = coins + striker,
            queen = null,
            striker = striker,
            unknown = coins.filter { it.type == ObjectType.UNKNOWN },
            reference = null,
            candidateCount = coins.size + 1,
            maskRatio = 0.05,
            detectNanos = 1_000_000L,
            myStriker = striker,
        )
    }

    @Test
    fun `the profile resolves a disc the classifier could not name`() {
        val profile = PlayerCoinProfile(myDescription = "white and green", opponentDescription = "violet")
        val game = GameState.from(
            screen = null,
            board = null,
            objects = report(
                listOf(
                    coin(1, ObjectType.UNKNOWN, whiteGreen, 0.4, 0.4),
                    coin(2, ObjectType.UNKNOWN, violet, 0.6, 0.4),
                ),
            ),
            manualProfile = profile,
        )

        assertEquals(1, game.mineDiscs)
        assertEquals(1, game.opponentDiscs)
        assertEquals(0, game.unknownOwnerDiscs)
        assertTrue(game.ownershipConsistent)
        assertFalse(
            "a resolved disc is not an ambiguity: ${game.readiness.blockers}",
            game.readiness.blockers.contains(PlanningBlocker.COINS_AMBIGUOUS),
        )
    }

    @Test
    fun `the profile outranks the legacy brightness answer`() {
        val profile = PlayerCoinProfile(myDescription = "white and green", opponentDescription = "violet")
        val mapping = PlayerColorMapping.derive(
            objects = report(emptyList()),
            manualUser = PuckColour.DARKER_GROUP,
            profile = profile,
        )

        assertEquals(MappingSource.PROFILE, mapping.source)
        assertEquals(PuckColour.UNKNOWN, mapping.userColour)
        assertTrue(mapping.established)
        assertEquals(profile, mapping.profile)
    }

    @Test
    fun `an unresolvable profile disc is reported as ambiguous`() {
        val profile = PlayerCoinProfile(myDescription = "blue")
        val game = GameState.from(
            screen = null,
            board = null,
            objects = report(listOf(coin(1, ObjectType.WHITE_COIN, boardAmber))),
            manualProfile = profile,
        )

        assertEquals(1, game.unknownOwnerDiscs)
        assertTrue(game.readiness.blockers.contains(PlanningBlocker.COINS_AMBIGUOUS))
        assertTrue(game.ownedDiscs.first { it.id == 1 }.ownerReason.isNotEmpty())
    }

    @Test
    fun `the panel reports the profile and the side`() {
        val profile = PlayerCoinProfile(myDescription = "white and green", opponentDescription = "violet")
        val line = ShotText.profileLine(profile, PlayerSide.RIGHT)

        assertTrue(line, line.contains("My coins: white and green"))
        assertTrue(line, line.contains("opponent") || line.contains("Opponent: violet"))
        assertTrue(line, line.contains("side: right"))
    }
}
