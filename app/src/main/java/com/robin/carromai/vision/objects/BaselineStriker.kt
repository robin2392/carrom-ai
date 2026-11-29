package com.robin.carromai.vision.objects

import com.robin.carromai.vision.board.BoardPoint
import java.util.Locale

/**
 * Finds the player's striker on the **bottom baseline only**.
 *
 * ### Why this exists instead of the general object path
 * The striker is the one piece a shot is played from, and in the target game it stands on the
 * player's baseline before every shot. That makes its position a *given*, not a search problem: there
 * is no need to look for a striker anywhere else on the board for the user's own piece, and no need to
 * decide whose striker it is - a validated disc inside the bottom baseline band is the user's.
 *
 * It also sidesteps the failure the M4.4 live probe measured. With the turn glow, the halo merges with
 * the disc into one component larger than any piece may be, and the halo itself is close enough to the
 * wood's colour that the piece mask often never sees it at all. Here the glow is simply not part of
 * the question: the striker artwork is **dark** (navy/silver, luminance far under 110 on every frame
 * measured) while the halo and the wood are both far brighter, so a dark mask inside a small band finds
 * the disc whether or not anything is glowing around it.
 *
 * ### Every candidate is reported, accepted or not
 * The acceptance defect was a panel that said only "striker not found" while a striker was visibly on
 * the baseline. A refusal without a reason is not diagnosable, so each striker-sized dark disc the
 * band produced is recorded with its centre, radius, fill and verdict ([Candidate]), and the scan's
 * [Scan.notes] carry the same information into the object report. The panel prints them.
 *
 * ### What it refuses
 * - **Coins.** A piece is only a candidate when its distance-transform radius is clearly above the coin
 *   radius this same frame measured ([ObjectParams.strikerRadiusRatio]), and inside the striker's own
 *   band. An ordinary coin near the baseline therefore cannot become the user's striker - it is too
 *   small, and the rejection is recorded as [Verdict.TOO_SMALL].
 * - **Ambiguity.** Two striker-sized dark discs in the band is not a striker to guess between; the scan
 *   reports the ambiguity and returns nothing.
 * - **Anything outside the band.** The rival's striker and a striker that stopped mid-board after a
 *   shot are not this function's business.
 *
 * Pure Kotlin over the rectified board's BGR bytes; unit-tested in `BaselineStrikerTest`.
 */
internal object BaselineStriker {

    /** Why a striker-sized dark disc the band produced was or was not accepted. */
    enum class Verdict {
        ACCEPTED,
        TOO_SMALL,
        TOO_LARGE,
        NOT_A_DISC,
        AMBIGUOUS,
        ;

        fun label(): String = when (this) {
            ACCEPTED -> "accepted"
            TOO_SMALL -> "rejected: below the striker floor"
            TOO_LARGE -> "rejected: above the striker ceiling"
            NOT_A_DISC -> "rejected: dark shape is not a disc"
            AMBIGUOUS -> "rejected: ambiguous"
        }
    }

    /**
     * One candidate the baseline band produced, in **board** coordinates.
     *
     * [fill] is how much of the disc's own circle was dark (a disc is near 1, a smear is not);
     * [radius] is the inscribed radius as a fraction of the board side.
     */
    data class Candidate(
        val center: BoardPoint,
        val radius: Double,
        val fill: Double,
        val confidence: Double,
        val verdict: Verdict,
        val note: String,
    ) {

        val accepted: Boolean
            get() = verdict == Verdict.ACCEPTED

        fun describe(): String = String.format(
            Locale.ROOT,
            "(%.3f,%.3f) r=%.3f fill=%.2f conf=%.2f %s%s",
            center.x,
            center.y,
            radius,
            fill,
            confidence,
            verdict.label(),
            if (note.isEmpty()) "" else " ($note)",
        )
    }

    /** A validated striker, in **board** coordinates (centre) and as a fraction of the board side. */
    data class Found(
        val center: BoardPoint,
        val radius: Double,
        val confidence: Double,
        /** Share of the disc's own area that was dark; a clean disc is near 1. */
        val fill: Double,
    ) {

        fun describe(): String = String.format(
            Locale.ROOT,
            "striker (%.3f,%.3f) r=%.3f fill=%.2f conf=%.2f",
            center.x,
            center.y,
            radius,
            fill,
            confidence,
        )
    }

    /** One scan's outcome, including why it produced nothing (shown on the debug card and panel). */
    data class Scan(
        val found: Found?,
        val candidates: Int,
        val notes: List<String>,
        /** Every striker-sized dark disc the band produced, with its verdict. */
        val records: List<Candidate> = emptyList(),
        /** The minimum radius a disc needed this frame, as a fraction of the board side. */
        val sizeFloor: Double = 0.0,
        /** The coin radius the floor was derived from, or null when the frame had no disc to measure. */
        val coinReference: Double? = null,
        /** The player's baseline this scan searched. */
        val side: com.robin.carromai.vision.screen.PlayerSide = com.robin.carromai.vision.screen.PlayerSide.BOTTOM,
    ) {

        /** One line: what was found, or the reason nothing was. */
        fun summary(): String = when {
            found != null -> found.describe()
            records.isNotEmpty() -> records.joinToString("; ") { it.describe() }
            else -> notes.lastOrNull() ?: "no striker"
        }

        companion object {
            val NONE = Scan(found = null, candidates = 0, notes = listOf("baseline not scanned"))
        }
    }

    /**
     * The coin radius this frame supports, from every disc that is neither the striker nor the queen.
     *
     * Named coins **and** discs whose colour could not be named are both coins for this purpose. Using
     * only the named ones was the defect: on a frame where every coin was `UNKNOWN` the reference was
     * null, the striker floor fell back to a fixed 0.025 of the board side, and a coin of 0.026 next to
     * the striker became a second "striker-sized" disc - so the scan refused to choose and the user's
     * striker was reported missing on a board where it was plainly visible.
     */
    fun coinRadiusOf(radii: List<Double>): Double? {
        val sorted = radii.filter { it.isFinite() && it > 0.0 }.sorted()
        if (sorted.isEmpty()) return null
        return sorted[sorted.size / 2]
    }

    /**
     * @param bgr width*height*3 bytes of the rectified board.
     * @param coinRadius the coin radius this frame measured, as a fraction of the board side, or null
     *   when the frame had no coin to measure against.
     */
    fun find(
        width: Int,
        height: Int,
        bgr: ByteArray,
        coinRadius: Double?,
        params: ObjectParams = ObjectParams(),
        /** The local player's baseline; defaults to the bottom so existing callers stay valid. */
        side: com.robin.carromai.vision.screen.PlayerSide = com.robin.carromai.vision.screen.PlayerSide.BOTTOM,
    ): Scan {
        if (width <= 0 || height <= 0 || bgr.size < width * height * 3) {
            return Scan(null, 0, listOf("bad frame"), side = side)
        }

        val boardSide = minOf(width, height)
        // The baseline band is derived from the player's side, not assumed to be the bottom edge:
        // for a left/right baseline the same band is transposed onto the other axis.
        val (left, top, right, bottom) = bandOf(width, height, side, params)

        val bandWidth = right - left
        val bandHeight = bottom - top
        val band = String.format(
            Locale.ROOT,
            "%s band x=%.2f..%.2f y=%.2f..%.2f",
            side.label(),
            left.toDouble() / width,
            right.toDouble() / width,
            top.toDouble() / height,
            bottom.toDouble() / height,
        )

        // The striker disc is dark; the glow, the wood and the printed rings are not.
        val dark = ByteArray(bandWidth * bandHeight)
        var darkCount = 0
        for (y in 0 until bandHeight) {
            val row = (top + y) * width
            for (x in 0 until bandWidth) {
                val offset = (row + left + x) * 3
                val b = bgr[offset].toInt() and 0xFF
                val g = bgr[offset + 1].toInt() and 0xFF
                val r = bgr[offset + 2].toInt() and 0xFF
                val luminance = 0.114 * b + 0.587 * g + 0.299 * r
                if (luminance <= params.glowDiscMaxLuminance) {
                    dark[y * bandWidth + x] = 1
                    darkCount++
                }
            }
        }

        // A striker disc is bigger than a coin in the same frame. This is the whole coin-vs-striker
        // test, and it is relative to the frame's own coins, so a differently scaled board still works.
        val sizeFloor = maxOf(
            params.strikerDiscMinRadius,
            if (coinRadius != null) coinRadius * params.strikerRadiusRatio else 0.0,
        )
        val sizes = String.format(
            Locale.ROOT,
            "%s floor r=%.3f (coin r=%s x %.2f)",
            side.label(),
            sizeFloor,
            coinRadius?.let { String.format(Locale.ROOT, "%.3f", it) } ?: "none",
            params.strikerRadiusRatio,
        )

        if (side == com.robin.carromai.vision.screen.PlayerSide.UNKNOWN) {
            return Scan(
                null,
                0,
                listOf("player's baseline side is unknown: no baseline band to search"),
                side = side,
            )
        }

        if (darkCount == 0) {
            return Scan(
                null,
                0,
                listOf(band, sizes, "no dark pixels: no striker on the baseline"),
                sizeFloor = sizeFloor,
                coinReference = coinRadius,
                side = side,
            )
        }

        // The striker's artwork has a light compass needle through it, which splits the dark area into
        // fragments and drops the distance transform's peak far below the disc's true radius. Closing
        // the mask bridges those thin bright lines; a coin's centre is already solid, so this changes
        // nothing about coin rejection (that is a size test, further below).
        val shape = closed(dark, bandWidth, bandHeight, CLOSE_RADIUS)

        val minPx = sizeFloor * boardSide
        val maxPx = params.strikerDiscMaxRadius * boardSide

        val distance = ObjectSplitter.distanceTransform(bandWidth, bandHeight, shape)

        // Peaks, strongest first, with non-maximum suppression: one disc yields one candidate.
        val order = distance.indices.sortedByDescending { distance[it] }
        val peaks = ArrayList<Int>(3)
        val records = ArrayList<Candidate>(4)
        var strongestBelowFloor = -1
        var largestAboveCeiling = -1
        for (index in order) {
            val radius = distance[index]
            if (radius < minPx) {
                // Sorted descending: this is the strongest peak that is still too small.
                if (strongestBelowFloor < 0 && radius > 0.0) strongestBelowFloor = index
                break
            }
            if (radius > maxPx) {
                if (largestAboveCeiling < 0) largestAboveCeiling = index
                continue
            }
            val px = (index % bandWidth).toDouble()
            val py = (index / bandWidth).toDouble()
            val tooClose = peaks.any { kept ->
                val kx = (kept % bandWidth).toDouble()
                val ky = (kept / bandWidth).toDouble()
                val dx = px - kx
                val dy = py - ky
                dx * dx + dy * dy < (0.9 * radius) * (0.9 * radius)
            }
            if (tooClose) continue
            peaks.add(index)
            if (peaks.size >= 4) break
        }

        // The two size refusals are recorded too: "a disc was there but it was 0.022 wide" and "a disc
        // was there but it was 0.051 wide" are the answers a person needs, and neither was ever shown.
        if (largestAboveCeiling >= 0) {
            val r = distance[largestAboveCeiling]
            records.add(
                Candidate(
                    center = BoardPoint(
                        (left + largestAboveCeiling % bandWidth).toDouble() / width,
                        (top + largestAboveCeiling / bandWidth).toDouble() / height,
                    ),
                    radius = r / boardSide,
                    fill = 1.0,
                    confidence = 0.0,
                    verdict = Verdict.TOO_LARGE,
                    note = String.format(Locale.ROOT, "ceiling %.3f", params.strikerDiscMaxRadius),
                ),
            )
        }
        if (strongestBelowFloor >= 0) {
            val r = distance[strongestBelowFloor]
            records.add(
                Candidate(
                    center = BoardPoint(
                        (left + strongestBelowFloor % bandWidth).toDouble() / width,
                        (top + strongestBelowFloor / bandWidth).toDouble() / height,
                    ),
                    radius = r / boardSide,
                    fill = 1.0,
                    confidence = 0.0,
                    verdict = Verdict.TOO_SMALL,
                    note = String.format(Locale.ROOT, "floor %.3f", sizeFloor),
                ),
            )
        }

        if (peaks.isEmpty()) {
            return Scan(
                null,
                0,
                listOf(
                    band,
                    sizes,
                    "no dark disc of striker size (r %.3f..%.3f)".format(
                        Locale.ROOT,
                        minPx / boardSide,
                        params.strikerDiscMaxRadius,
                    ),
                ),
                records = records,
                sizeFloor = sizeFloor,
                coinReference = coinRadius,
                side = side,
            )
        }

        val bandMid = (minPx + maxPx) / 2.0
        val spread = ((maxPx - minPx) / 2.0).coerceAtLeast(1.0)
        val accepted = ArrayList<Candidate>(2)
        for (index in peaks) {
            val radius = distance[index]
            val cx = (left + index % bandWidth).toDouble()
            val cy = (top + index / bandWidth).toDouble()
            // A disc fills its own circle. A dark smear or a merged pair does not.
            val fill = fillRatio(shape, bandWidth, bandHeight, index % bandWidth, index / bandWidth, radius)
            val sizeFit = (1.0 - Math.abs(radius - bandMid) / spread).coerceIn(0.0, 1.0)
            val confidence = (0.45 + 0.30 * fill.coerceIn(0.0, 1.0) + 0.20 * sizeFit).coerceIn(0.0, 0.92)
            val candidate = Candidate(
                center = BoardPoint(cx / width, cy / height),
                radius = radius / boardSide,
                fill = fill,
                confidence = confidence,
                verdict = if (fill < MIN_FILL) Verdict.NOT_A_DISC else Verdict.ACCEPTED,
                note = if (fill < MIN_FILL) String.format(Locale.ROOT, "fill %.2f < %.2f", fill, MIN_FILL) else "",
            )
            records.add(candidate)
            if (candidate.accepted) accepted.add(candidate)
        }

        if (accepted.isEmpty()) {
            return Scan(
                null,
                records.count { it.verdict == Verdict.NOT_A_DISC },
                listOf(band, sizes, "${records.count { it.verdict == Verdict.NOT_A_DISC }} dark shape(s) were not discs"),
                records = records,
                sizeFloor = sizeFloor,
                coinReference = coinRadius,
                side = side,
            )
        }
        if (accepted.size > 1) {
            // An honestly ambiguous baseline: two striker-sized discs and nothing that says which one
            // the player will shoot. Both are named in the report so the panel can show them.
            val ambiguous = records.map {
                if (it.accepted) it.copy(verdict = Verdict.AMBIGUOUS, note = "one of ${accepted.size} discs") else it
            }
            return Scan(
                null,
                accepted.size,
                listOf(band, sizes, "${accepted.size} striker-sized discs on the baseline: not guessing which"),
                records = ambiguous,
                sizeFloor = sizeFloor,
                coinReference = coinRadius,
                side = side,
            )
        }

        val best = accepted.first()
        return Scan(
            found = Found(
                center = best.center,
                radius = best.radius,
                confidence = best.confidence,
                fill = best.fill,
            ),
            candidates = 1,
            notes = listOf(band, sizes, "found ${best.describe()}"),
            records = records,
            sizeFloor = sizeFloor,
            coinReference = coinRadius,
            side = side,
        )
    }

    /**
     * The search rectangle for one side, in band pixels.
     *
     * The baseline's distance from its own edge is [ObjectParams.baselineInset] and the band's half
     * height is [ObjectParams.baselineBand] - the same numbers ownership uses, so the scan and the
     * ownership test can never disagree about where a baseline is.
     */
    private fun bandOf(
        width: Int,
        height: Int,
        side: com.robin.carromai.vision.screen.PlayerSide,
        params: ObjectParams,
    ): IntArray {
        val marginX = (params.baselineEdgeMargin * width).toInt().coerceIn(0, width - 2)
        val marginY = (params.baselineEdgeMargin * height).toInt().coerceIn(0, height - 2)
        return when (side) {
            com.robin.carromai.vision.screen.PlayerSide.BOTTOM -> intArrayOf(
                marginX,
                ((1.0 - params.baselineInset - params.baselineBand) * height).toInt().coerceIn(0, height - 2),
                width - marginX,
                ((1.0 - params.baselineInset + params.baselineBand) * height).toInt().coerceIn(2, height),
            )
            com.robin.carromai.vision.screen.PlayerSide.TOP -> intArrayOf(
                marginX,
                ((params.baselineInset - params.baselineBand) * height).toInt().coerceIn(0, height - 2),
                width - marginX,
                ((params.baselineInset + params.baselineBand) * height).toInt().coerceIn(2, height),
            )
            com.robin.carromai.vision.screen.PlayerSide.LEFT -> intArrayOf(
                ((params.baselineInset - params.baselineBand) * width).toInt().coerceIn(0, width - 2),
                marginY,
                ((params.baselineInset + params.baselineBand) * width).toInt().coerceIn(2, width),
                height - marginY,
            )
            com.robin.carromai.vision.screen.PlayerSide.RIGHT -> intArrayOf(
                ((1.0 - params.baselineInset - params.baselineBand) * width).toInt().coerceIn(0, width - 2),
                marginY,
                ((1.0 - params.baselineInset + params.baselineBand) * width).toInt().coerceIn(2, width),
                height - marginY,
            )
            com.robin.carromai.vision.screen.PlayerSide.UNKNOWN -> intArrayOf(0, 0, 1, 1)
        }
    }

    /** Share of the disc's own area that is dark, 0..1. */
    private fun fillRatio(
        mask: ByteArray,
        width: Int,
        height: Int,
        cx: Int,
        cy: Int,
        radius: Double,
    ): Double {
        val limit = (radius * 0.92)
        val limitSq = limit * limit
        var inside = 0
        var dark = 0
        val x0 = (cx - limit).toInt().coerceAtLeast(0)
        val x1 = (cx + limit).toInt().coerceAtMost(width - 1)
        val y0 = (cy - limit).toInt().coerceAtLeast(0)
        val y1 = (cy + limit).toInt().coerceAtMost(height - 1)
        for (y in y0..y1) {
            for (x in x0..x1) {
                val dx = x - cx
                val dy = y - cy
                if (dx * dx + dy * dy > limitSq) continue
                inside++
                if (mask[y * width + x].toInt() != 0) dark++
            }
        }
        if (inside == 0) return 0.0
        return dark.toDouble() / inside
    }

    /** Fewest dark pixels inside the disc that still describe a disc rather than a smear. */
    private const val MIN_FILL = 0.55

    /** Radius, in band pixels, of the closing that bridges the striker's bright needle. */
    private const val CLOSE_RADIUS = 3

    /** Binary closing (dilate, then erode) with a box element, so thin bright lines are filled in. */
    private fun closed(mask: ByteArray, width: Int, height: Int, radius: Int): ByteArray {
        if (radius <= 0) return mask
        val horizontal = ByteArray(mask.size)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                var hit = false
                var k = -radius
                while (k <= radius) {
                    val xx = x + k
                    if (xx in 0 until width && mask[row + xx].toInt() != 0) {
                        hit = true
                        break
                    }
                    k++
                }
                if (hit) horizontal[row + x] = 1
            }
        }
        val dilated = ByteArray(mask.size)
        for (y in 0 until height) {
            for (x in 0 until width) {
                var hit = false
                var k = -radius
                while (k <= radius) {
                    val yy = y + k
                    if (yy in 0 until height && horizontal[yy * width + x].toInt() != 0) {
                        hit = true
                        break
                    }
                    k++
                }
                if (hit) dilated[y * width + x] = 1
            }
        }
        val eroded = ByteArray(mask.size)
        for (y in 0 until height) {
            for (x in 0 until width) {
                var all = true
                var k = -radius
                while (k <= radius) {
                    val yy = y + k
                    if (yy < 0 || yy >= height || dilated[yy * width + x].toInt() == 0) {
                        all = false
                        break
                    }
                    k++
                }
                if (all) eroded[y * width + x] = 1
            }
        }
        val result = ByteArray(mask.size)
        for (y in 0 until height) {
            for (x in 0 until width) {
                var all = true
                var k = -radius
                while (k <= radius) {
                    val xx = x + k
                    if (xx < 0 || xx >= width || eroded[y * width + xx].toInt() == 0) {
                        all = false
                        break
                    }
                    k++
                }
                if (all) result[y * width + x] = 1
            }
        }
        return result
    }
}
