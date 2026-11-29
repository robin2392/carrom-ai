package com.robin.carromai.vision.board

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.opencv.android.OpenCVLoader
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.abs

/**
 * The OpenCV half of board detection, on **synthetic** images, on the device.
 *
 * The JVM tests prove the geometry, validation, pocket rule and temporal filter. They cannot run the
 * detector itself: the OpenCV AAR ships Android natives only (arm64-v8a / x86_64), so `Canny`,
 * `findContours` and `warpPerspective` need a device or emulator. That is why these fixtures live in
 * `androidTest`: they are deterministic, drawn here, and they exercise the production path -
 * `BoardDetector.detect(grayMat)` - with no device screen involved.
 *
 * Synthetic images prove the algorithm handles a board-shaped board; they say nothing about how the
 * target game renders its board. That is what the physical verification measures, separately.
 */
@RunWith(AndroidJUnit4::class)
class BoardDetectorSyntheticTest {

    companion object {
        private val params = BoardParams()
        private val detector = BoardDetector(params)

        /** Outer frame thickness, as a fraction of the board's side. */
        private const val FRAME_FRACTION = 0.05
        private const val POCKET_FRACTION = 0.025

        @JvmStatic
        @BeforeClass
        fun loadOpenCv() {
            assertTrue("OpenCV must load for these tests", OpenCVLoader.initLocal())
        }
    }

    /** A drawn board plus the geometry it was drawn from. The caller releases [image]. */
    private class Fixture(
        val image: Mat,
        val outer: BoardQuad,
        val inner: BoardQuad,
        val pockets: List<BoardPoint>,
    )

    /**
     * A board the way a game draws one: light wooden surface, darker outer frame, a strong inner
     * frame line, four dark corner pockets, and a dark screen background around it.
     *
     * The board is placed as a square occupying 70 % of the frame's short side, so the same fixture
     * works for portrait, landscape and square frames.
     */
    private fun fixture(
        width: Int = 800,
        height: Int = 800,
        innerInset: Double = 30.0,
        pockets: Boolean = true,
        woodLevel: Double = 205.0,
        backgroundLevel: Double = 35.0,
    ): Fixture {
        val side = minOf(width, height) * 0.70
        val left = (width - side) / 2.0
        val top = (height - side) / 2.0
        val right = left + side
        val bottom = top + side

        val outer = BoardQuad(
            BoardPoint(left, top),
            BoardPoint(right, top),
            BoardPoint(right, bottom),
            BoardPoint(left, bottom),
        )
        val inner = BoardQuad(
            BoardPoint(left + innerInset, top + innerInset),
            BoardPoint(right - innerInset, top + innerInset),
            BoardPoint(right - innerInset, bottom - innerInset),
            BoardPoint(left + innerInset, bottom - innerInset),
        )
        val pocketRadius = side * POCKET_FRACTION
        val inset = innerInset + pocketRadius * 1.6
        val pocketCentres = listOf(
            BoardPoint(left + inset, top + inset),
            BoardPoint(right - inset, top + inset),
            BoardPoint(right - inset, bottom - inset),
            BoardPoint(left + inset, bottom - inset),
        )

        val image = Mat(height, width, CvType.CV_8UC1, Scalar(backgroundLevel))
        // Outer frame.
        Imgproc.rectangle(
            image,
            Point(outer.topLeft.x, outer.topLeft.y),
            Point(outer.bottomRight.x, outer.bottomRight.y),
            Scalar(woodLevel * 0.55),
            -1,
        )
        // Playable wood.
        Imgproc.rectangle(
            image,
            Point(inner.topLeft.x, inner.topLeft.y),
            Point(inner.bottomRight.x, inner.bottomRight.y),
            Scalar(woodLevel),
            -1,
        )
        // Inner frame line: the boundary the playable surface is detected from.
        Imgproc.rectangle(
            image,
            Point(inner.topLeft.x, inner.topLeft.y),
            Point(inner.bottomRight.x, inner.bottomRight.y),
            Scalar(55.0),
            3,
        )
        if (pockets) {
            for (centre in pocketCentres) {
                Imgproc.circle(image, Point(centre.x, centre.y), pocketRadius.toInt(), Scalar(22.0), -1)
            }
        }
        return Fixture(image, outer, inner, pocketCentres)
    }

    @Test
    fun detectsAnAxisAlignedBoardWithAllFourCornersOrdered() {
        val fixture = fixture()
        try {
            val attempt = detector.detect(fixture.image)
            val detection = requireNotNull(attempt.detection) { "no board: ${attempt.rejection}" }

            assertTrue("confidence ${detection.confidence}", detection.confidence > params.minConfidence)
            val tolerance = fixture.outer.width * 0.04
            assertNear(fixture.outer.topLeft, detection.outer.topLeft, tolerance)
            assertNear(fixture.outer.topRight, detection.outer.topRight, tolerance)
            assertNear(fixture.outer.bottomRight, detection.outer.bottomRight, tolerance)
            assertNear(fixture.outer.bottomLeft, detection.outer.bottomLeft, tolerance)

            assertTrue(
                "playable must be smaller than the outer board",
                detection.playable.area < detection.outer.area,
            )
            assertEquals(PlayableSource.INNER_BOUNDARY, detection.playableSource)
            val ratio = detection.playable.area / detection.outer.area
            assertTrue("playable area ratio $ratio", ratio in 0.7..0.97)
            assertTrue("round trip ${detection.roundTripError()}", detection.roundTripError() < 1.0)
        } finally {
            fixture.image.release()
        }
    }

    @Test
    fun detectsTheFourCornerPocketsOnTheRectifiedBoard() {
        val fixture = fixture()
        try {
            val detection = requireNotNull(detector.detect(fixture.image).detection)

            assertEquals(
                "pockets: ${detection.pockets.describe()}",
                4,
                detection.pockets.found,
            )
            assertTrue(detection.pockets.topLeft!!.center.x < 0.2 && detection.pockets.topLeft!!.center.y < 0.2)
            assertTrue(detection.pockets.topRight!!.center.x > 0.8 && detection.pockets.topRight!!.center.y < 0.2)
            assertTrue(detection.pockets.bottomRight!!.center.x > 0.8 && detection.pockets.bottomRight!!.center.y > 0.8)
            assertTrue(detection.pockets.bottomLeft!!.center.x < 0.2 && detection.pockets.bottomLeft!!.center.y > 0.8)
        } finally {
            fixture.image.release()
        }
    }

    @Test
    fun detectsAPerspectiveDistortedBoardAndOrdersItsCorners() {
        val flat = fixture()
        val warped = Mat()
        val source = MatOfPoint2f(
            Point(flat.outer.topLeft.x, flat.outer.topLeft.y),
            Point(flat.outer.topRight.x, flat.outer.topRight.y),
            Point(flat.outer.bottomRight.x, flat.outer.bottomRight.y),
            Point(flat.outer.bottomLeft.x, flat.outer.bottomLeft.y),
        )
        val target = MatOfPoint2f(
            Point(170.0, 120.0),
            Point(660.0, 175.0),
            Point(610.0, 690.0),
            Point(215.0, 630.0),
        )
        val transform = Imgproc.getPerspectiveTransform(source, target)
        try {
            Imgproc.warpPerspective(
                flat.image,
                warped,
                transform,
                Size(800.0, 800.0),
                Imgproc.INTER_LINEAR,
                Core.BORDER_REPLICATE,
            )

            val detection = requireNotNull(detector.detect(warped).detection) { "no board in the tilted frame" }

            val tolerance = 35.0
            assertNear(BoardPoint(170.0, 120.0), detection.outer.topLeft, tolerance)
            assertNear(BoardPoint(660.0, 175.0), detection.outer.topRight, tolerance)
            assertNear(BoardPoint(610.0, 690.0), detection.outer.bottomRight, tolerance)
            assertNear(BoardPoint(215.0, 630.0), detection.outer.bottomLeft, tolerance)

            // Board coordinates stay consistent under perspective: the playable centre maps near 0.5.
            val centre = detection.screenToNormalized(detection.playable.centroid)!!
            assertTrue("centre mapped to $centre", centre.x in 0.3..0.7 && centre.y in 0.3..0.7)
        } finally {
            transform.release()
            target.release()
            source.release()
            warped.release()
            flat.image.release()
        }
    }

    @Test
    fun detectsTheBoardInPortraitAndLandscapeFrames() {
        for ((width, height) in listOf(600 to 1200, 1200 to 600)) {
            val fixture = fixture(width = width, height = height, innerInset = 22.0)
            try {
                val detection = requireNotNull(detector.detect(fixture.image).detection) {
                    "no board in ${width}x$height"
                }
                assertEquals(width, detection.detectionWidth)
                assertEquals(height, detection.detectionHeight)

                // The same physical corner reports the same board coordinate in both orientations.
                val corner = detection.screenToNormalized(detection.playable.topLeft)!!
                assertNear(BoardPoint(0.0, 0.0), corner, 0.08)
                val opposite = detection.screenToNormalized(detection.playable.bottomRight)!!
                assertNear(BoardPoint(1.0, 1.0), opposite, 0.08)
            } finally {
                fixture.image.release()
            }
        }
    }

    @Test
    fun aFrameWithoutABoardReportsNoDetection() {
        val image = Mat(800, 800, CvType.CV_8UC1, Scalar(90.0))
        try {
            for (index in 0 until 40) {
                Imgproc.circle(
                    image,
                    Point(50.0 + (index % 8) * 90.0, 60.0 + (index / 8) * 140.0),
                    12,
                    Scalar(140.0),
                    2,
                )
            }
            Imgproc.line(image, Point(40.0, 700.0), Point(760.0, 620.0), Scalar(200.0), 3)

            val attempt = detector.detect(image)

            assertNull("a textured frame must not become a board: ${attempt.detection}", attempt.detection)
            assertNotNull("the reason must be reported", attempt.rejection)
        } finally {
            image.release()
        }
    }

    @Test
    fun aBoardWithoutVisiblePocketsReportsTheOnesItCanProve() {
        val fixture = fixture(pockets = false)
        try {
            val attempt = detector.detect(fixture.image)
            val detection = attempt.detection

            if (detection != null) {
                // No drawn pocket: whatever is reported must not claim four confident pockets on a
                // plain wooden corner.
                assertTrue(
                    "found ${detection.pockets.found} pockets on a pocket-less board: " +
                        detection.pockets.items.joinToString(" | "),
                    detection.pockets.found <= 2,
                )
            }
        } finally {
            fixture.image.release()
        }
    }

    @Test
    fun aLowContrastBoardIsEitherDetectedOrRejectedWithAReason() {
        // Weak contrast: same geometry, wood only 20 levels above the background.
        val fixture = fixture(woodLevel = 130.0, backgroundLevel = 110.0, pockets = false)
        try {
            val attempt = detector.detect(fixture.image)
            val detection = attempt.detection
            if (detection == null) {
                assertNotNull("a rejection must carry a reason", attempt.rejection)
            } else {
                assertTrue("confidence ${detection.confidence} must stay a probability", detection.confidence in 0.0..1.0)
            }
        } finally {
            fixture.image.release()
        }
    }

    @Test
    fun theKotlinHomographyAgreesWithOpenCv() {
        val fixture = fixture()
        try {
            val detection = requireNotNull(detector.detect(fixture.image).detection)

            val source = MatOfPoint2f(*detection.playable.corners.map { Point(it.x, it.y) }.toTypedArray())
            val target = MatOfPoint2f(
                Point(0.0, 0.0),
                Point(511.0, 0.0),
                Point(511.0, 511.0),
                Point(0.0, 511.0),
            )
            val openCvTransform = Imgproc.getPerspectiveTransform(source, target)
            val probe = Mat(1, 1, CvType.CV_32FC2, Scalar(0.0))

            try {
                for (board in listOf(BoardPoint(0.25, 0.25), BoardPoint(0.5, 0.5), BoardPoint(0.75, 0.4))) {
                    val screen = detection.normalizedToScreen(board.x, board.y)!!
                    probe.put(0, 0, screen.x, screen.y)
                    Core.perspectiveTransform(probe, probe, openCvTransform)
                    val openCv = probe.get(0, 0)

                    assertEquals("x at $board", board.x * 511.0, openCv[0], 1.0)
                    assertEquals("y at $board", board.y * 511.0, openCv[1], 1.0)
                }
            } finally {
                probe.release()
                openCvTransform.release()
                target.release()
                source.release()
            }
        } finally {
            fixture.image.release()
        }
    }

    private fun assertNear(expected: BoardPoint, actual: BoardPoint, tolerance: Double) {
        assertTrue(
            "expected $expected, got $actual (tolerance $tolerance)",
            abs(expected.x - actual.x) <= tolerance && abs(expected.y - actual.y) <= tolerance,
        )
    }
}
