package com.robin.carromai.vision.objects

import kotlin.math.sqrt

/**
 * Decides which pixels of the rectified board belong to a piece, using the board's **own** colour as
 * the reference.
 *
 * ### Why chroma, not brightness
 * The first attempt compared every pixel with the board's median colour and thresholded the distance.
 * On a real frame that mask covered the whole board: the wood's vignetting, grain and the game's
 * aiming overlay move the brightness by more than a coin's contrast in places, so no single distance
 * works everywhere. A *chromaticity* comparison survives all of that, because those effects are
 * mostly multiplicative - they change how bright the wood is, not what colour it is:
 *
 * - wood measured on a real frame: BGR (115, 150, 206) -> chromaticity (0.244, 0.318, 0.437)
 * - violet coin (166, 53, 96) -> (0.527, 0.168, 0.305), distance 0.35
 * - queen (45, 41, 218) -> (0.148, 0.135, 0.715), distance 0.40
 * - striker in the aiming shadow (25, 133, 131) -> (0.087, 0.461, 0.454), distance 0.21
 * - printed line / trim, the board's own ink: distance ~0.03-0.07
 *
 * The same wood under the aiming overlay keeps its chromaticity, which is exactly why the striker -
 * invisible to a brightness threshold - is found here.
 *
 * Very dark pixels have no meaningful hue (dividing by a small sum amplifies noise), so they are
 * treated as pieces directly; that is how a black coin is caught on a board whose ink is dark.
 *
 * After thresholding, a separable open removes everything thinner than [ObjectParams.openRadius]:
 * the printed lines, the grain and the aiming dots. Painted board furniture (the 8 decorative discs
 * this game draws near its corners) is *not* removed here - it is a genuine disc, and it is excluded
 * by its size further down the pipeline.
 *
 * Pure Kotlin over byte arrays, unit-tested in `PieceMaskTest`.
 */
internal object PieceMask {

    /** The mask, plus how much of the board it covers (for diagnostics). */
    data class Result(val mask: ByteArray, val coverage: Double, val backgroundBgr: IntArray)

    /**
     * The board's own colour: the per-channel median over a subsampled copy. A median, not a mean,
     * because pieces can cover a large share of the surface while the wood remains the largest single
     * colour.
     */
    fun background(bgr: ByteArray, pixels: Int, step: Int = 4): IntArray {
        if (pixels <= 0) return intArrayOf(0, 0, 0)
        val stride = pixels / step + 1
        val blue = IntArray(stride)
        val green = IntArray(stride)
        val red = IntArray(stride)
        var count = 0
        var pixel = 0
        while (pixel < pixels && count < stride) {
            val offset = pixel * 3
            if (offset + 2 < bgr.size) {
                blue[count] = bgr[offset].toInt() and 0xFF
                green[count] = bgr[offset + 1].toInt() and 0xFF
                red[count] = bgr[offset + 2].toInt() and 0xFF
                count++
            }
            pixel += step
        }
        if (count == 0) return intArrayOf(0, 0, 0)
        blue.sort(0, count)
        green.sort(0, count)
        red.sort(0, count)
        val middle = count / 2
        return intArrayOf(blue[middle], green[middle], red[middle])
    }

    /** Builds the piece mask for one board warp. */
    fun build(
        width: Int,
        height: Int,
        bgr: ByteArray,
        params: ObjectParams,
    ): Result {
        val pixels = width * height
        if (pixels <= 0 || bgr.size < pixels * 3) {
            return Result(ByteArray(0), 0.0, intArrayOf(0, 0, 0))
        }
        val background = background(bgr, pixels)
        val backgroundSum = (background[0] + background[1] + background[2]).coerceAtLeast(1)
        val woodB = background[0].toDouble() / backgroundSum
        val woodG = background[1].toDouble() / backgroundSum
        val woodR = background[2].toDouble() / backgroundSum

        val raw = ByteArray(pixels)
        var covered = 0
        val thresholdSquared = params.chromaticityDistance * params.chromaticityDistance

        for (pixel in 0 until pixels) {
            val offset = pixel * 3
            val b = bgr[offset].toInt() and 0xFF
            val g = bgr[offset + 1].toInt() and 0xFF
            val r = bgr[offset + 2].toInt() and 0xFF
            val sum = b + g + r
            val isPiece = if (sum < params.darkLevel * 3) {
                true
            } else {
                val cb = b.toDouble() / sum - woodB
                val cg = g.toDouble() / sum - woodG
                val cr = r.toDouble() / sum - woodR
                (cb * cb + cg * cg + cr * cr) >= thresholdSquared
            }
            if (isPiece) {
                raw[pixel] = 255.toByte()
                covered++
            }
        }

        val opened = if (params.openRadius > 0) {
            open(width, height, raw, params.openRadius)
        } else {
            raw
        }
        // Seal **after** opening, and only what the opening kept. Sealing first was measured to be
        // worse on the real board: bridging before the printed lines are removed glued a pale coin to
        // the amber decoration beside it, so the coin was lost inside one oversized component. The
        // fragments that were being refused are the ones that survived the opening, so those are the
        // ones to rejoin.
        val mask = if (params.sealRadius > 0) {
            seal(width, height, opened, params.sealRadius, maxHoleArea(width, params))
        } else {
            opened
        }
        var remaining = 0
        for (value in mask) {
            if (value.toInt() != 0) remaining++
        }
        return Result(mask, remaining.toDouble() / pixels, background)
    }

    /**
     * Rejoins the parts of one piece that its own low-contrast artwork cut apart.
     *
     * Two operations, both bounded so they cannot invent a piece:
     *
     * 1. **Closing** with [radius]: a gap up to `2 * radius` wide is bridged. This is what puts a pale
     *    coin's shaded rim back together with its body - the rim is close enough in hue to the lit wood
     *    that the chroma test can separate them, and each fragment then falls below the minimum radius
     *    and is refused. Closing never reaches past the mask's own outer boundary, so it cannot grow a
     *    coin.
     * 2. **Enclosed holes** no larger than [maxHoleArea] are filled: a coin whose middle the mask
     *    missed is still one disc. The area cap is what keeps a board-enclosing printed frame (or the
     *    warp's own border band) from being "filled" into the whole board - a hole bigger than a piece
     *    cannot be inside a piece.
     *
     * Measured on the reported frame, eleven components were refused as "below min radius" while the
     * four pale coins were on the board; on the same board re-read at full size those coins are one
     * component each. Sealing makes those two readings agree.
     */
    fun seal(width: Int, height: Int, mask: ByteArray, radius: Int, maxHoleArea: Int): ByteArray {
        if (width <= 0 || height <= 0 || mask.size < width * height) return mask
        val closed = if (radius > 0) {
            val dilated = dilateColumns(width, height, dilateRows(width, height, mask, radius), radius)
            erodeColumns(width, height, erodeRows(width, height, dilated, radius), radius)
        } else {
            mask
        }
        return fillHoles(width, height, closed, maxHoleArea)
    }

    /** Largest enclosed background region a single piece may contain, in pixels. */
    fun maxHoleArea(width: Int, params: ObjectParams): Int {
        val pieceRadius = params.maxRadius * width
        return (3.0 * Math.PI * pieceRadius * pieceRadius).toInt().coerceAtLeast(16)
    }

    /**
     * Fills the background regions that are fully enclosed by the mask and no larger than [maxArea].
     *
     * Floods the background from the image border; anything the flood cannot reach is enclosed. Its
     * size decides whether it is a coin's own missing middle ([maxArea] or less) or a hole the board
     * itself is standing in (the whole playable surface) - the latter is left alone.
     */
    fun fillHoles(width: Int, height: Int, mask: ByteArray, maxArea: Int): ByteArray {
        val pixels = width * height
        if (width <= 0 || height <= 0 || mask.size < pixels || maxArea <= 0) return mask
        val out = mask.copyOf()
        val outside = BooleanArray(pixels)
        val queue = IntArray(pixels)
        var head = 0
        var tail = 0

        fun reach(pixel: Int) {
            if (pixel < 0 || pixel >= pixels) return
            if (outside[pixel]) return
            if ((mask[pixel].toInt() and 0xFF) != 0) return
            outside[pixel] = true
            queue[tail++] = pixel
        }

        for (x in 0 until width) {
            reach(x)
            reach((height - 1) * width + x)
        }
        for (y in 0 until height) {
            reach(y * width)
            reach(y * width + width - 1)
        }
        while (head < tail) {
            val pixel = queue[head++]
            val x = pixel % width
            val y = pixel / width
            if (x > 0) reach(pixel - 1)
            if (x < width - 1) reach(pixel + 1)
            if (y > 0) reach(pixel - width)
            if (y < height - 1) reach(pixel + width)
        }

        // Each enclosed region is measured before it is filled, so an oversized one is simply left.
        for (start in 0 until pixels) {
            if (outside[start]) continue
            if ((mask[start].toInt() and 0xFF) != 0) continue
            outside[start] = true
            var regionHead = 0
            var regionTail = 0
            queue[regionTail++] = start
            while (regionHead < regionTail) {
                val pixel = queue[regionHead++]
                val x = pixel % width
                val y = pixel / width
                fun visit(next: Int) {
                    if (outside[next]) return
                    if ((mask[next].toInt() and 0xFF) != 0) return
                    outside[next] = true
                    queue[regionTail++] = next
                }
                if (x > 0) visit(pixel - 1)
                if (x < width - 1) visit(pixel + 1)
                if (y > 0) visit(pixel - width)
                if (y < height - 1) visit(pixel + width)
            }
            if (regionTail <= maxArea) {
                for (index in 0 until regionTail) out[queue[index]] = 255.toByte()
            }
        }
        return out
    }

    /**
     * Binary opening with a square structuring element, done separably (erode rows, erode columns,
     * dilate rows, dilate columns) so the cost is linear in the radius instead of quadratic.
     */
    fun open(width: Int, height: Int, mask: ByteArray, radius: Int): ByteArray {
        if (radius <= 0) return mask
        val erodedRows = erodeRows(width, height, mask, radius)
        val eroded = erodeColumns(width, height, erodedRows, radius)
        val dilatedRows = dilateRows(width, height, eroded, radius)
        return dilateColumns(width, height, dilatedRows, radius)
    }

    private fun erodeRows(width: Int, height: Int, source: ByteArray, radius: Int): ByteArray {
        val out = ByteArray(source.size)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                var keep = true
                val from = (x - radius).coerceAtLeast(0)
                val to = (x + radius).coerceAtMost(width - 1)
                for (nx in from..to) {
                    if (source[row + nx].toInt() == 0) {
                        keep = false
                        break
                    }
                }
                if (keep) out[row + x] = 255.toByte()
            }
        }
        return out
    }

    private fun erodeColumns(width: Int, height: Int, source: ByteArray, radius: Int): ByteArray {
        val out = ByteArray(source.size)
        for (y in 0 until height) {
            val from = (y - radius).coerceAtLeast(0)
            val to = (y + radius).coerceAtMost(height - 1)
            val row = y * width
            for (x in 0 until width) {
                var keep = true
                for (ny in from..to) {
                    if (source[ny * width + x].toInt() == 0) {
                        keep = false
                        break
                    }
                }
                if (keep) out[row + x] = 255.toByte()
            }
        }
        return out
    }

    private fun dilateRows(width: Int, height: Int, source: ByteArray, radius: Int): ByteArray {
        val out = ByteArray(source.size)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                var set = false
                val from = (x - radius).coerceAtLeast(0)
                val to = (x + radius).coerceAtMost(width - 1)
                for (nx in from..to) {
                    if (source[row + nx].toInt() != 0) {
                        set = true
                        break
                    }
                }
                if (set) out[row + x] = 255.toByte()
            }
        }
        return out
    }

    private fun dilateColumns(width: Int, height: Int, source: ByteArray, radius: Int): ByteArray {
        val out = ByteArray(source.size)
        for (y in 0 until height) {
            val from = (y - radius).coerceAtLeast(0)
            val to = (y + radius).coerceAtMost(height - 1)
            val row = y * width
            for (x in 0 until width) {
                var set = false
                for (ny in from..to) {
                    if (source[ny * width + x].toInt() != 0) {
                        set = true
                        break
                    }
                }
                if (set) out[row + x] = 255.toByte()
            }
        }
        return out
    }

    /** Euclidean distance between two BGR triples, for the trim/colour tests. */
    fun colourDistance(a: IntArray, b: IntArray): Double {
        val db = (a[0] - b[0]).toDouble()
        val dg = (a[1] - b[1]).toDouble()
        val dr = (a[2] - b[2]).toDouble()
        return sqrt(db * db + dg * dg + dr * dr)
    }
}
