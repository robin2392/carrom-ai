package com.robin.carromai.vision.board

import java.util.Locale

/**
 * A 3x3 projective transform, written by hand so the mapping is reversible and testable on the JVM.
 *
 * OpenCV computes the pixel warp (`getPerspectiveTransform` + `warpPerspective`), but every *point*
 * conversion the app performs - a detector result back to screen pixels, a board coordinate to the
 * captured frame, a pocket centre to the UI - goes through this class. That keeps the two directions
 * in one place, exactly invertible, and provable without native code.
 *
 * ### Conventions
 * Points are column vectors `[x, y, 1]`, the matrix is stored row-major in a 9-element array, and
 * the result is divided by the third component (the projective step). [map] returns null when that
 * divisor vanishes (a point on the horizon line, which has no image), so callers never see `NaN`.
 *
 * `squareToQuad` maps the unit square to a quad with `(0,0)` -> `topLeft`, `(1,0)` -> `topRight`,
 * `(1,1)` -> `bottomRight`, `(0,1)` -> `bottomLeft`; that is the same corner convention
 * [BoardQuad] uses, so board coordinates and the warp agree by construction.
 *
 * Plain Kotlin, JVM-tested (`HomographyTest`).
 */
internal class Homography(private val m: DoubleArray) {

    init {
        require(m.size == 9) { "a homography needs 9 coefficients, got ${m.size}" }
    }

    /** Row-major copy of the coefficients, for diagnostics and tests. */
    fun coefficients(): DoubleArray = m.copyOf()

    val isFinite: Boolean
        get() = m.all { it.isFinite() }

    /** Maps one point through the transform; null when the projective divisor is zero. */
    fun map(point: BoardPoint): BoardPoint? {
        val w = m[6] * point.x + m[7] * point.y + m[8]
        if (kotlin.math.abs(w) < DETERMINANT_EPSILON || !w.isFinite()) return null

        val x = (m[0] * point.x + m[1] * point.y + m[2]) / w
        val y = (m[3] * point.x + m[4] * point.y + m[5]) / w
        val mapped = BoardPoint(x, y)
        return if (mapped.isFinite()) mapped else null
    }

    /**
     * The inverse transform, or null when this one is singular (a degenerate quad).
     *
     * Computed by the adjugate: for a 3x3 matrix `A^-1 = adj(A) / det(A)`, scaled so the last
     * coefficient is 1 when it is not zero.
     */
    fun inverse(): Homography? {
        val a = m[0]; val b = m[1]; val c = m[2]
        val d = m[3]; val e = m[4]; val f = m[5]
        val g = m[6]; val h = m[7]; val i = m[8]

        val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
        if (!det.isFinite() || kotlin.math.abs(det) < DETERMINANT_EPSILON) return null

        val adjugate = doubleArrayOf(
            e * i - f * h, c * h - b * i, b * f - c * e,
            f * g - d * i, a * i - c * g, c * d - a * f,
            d * h - e * g, b * g - a * h, a * e - b * d,
        )

        // Normalise so that the last coefficient is 1: the same transform, readable in logs.
        val scale = adjugate[8]
        if (kotlin.math.abs(scale) > DETERMINANT_EPSILON) {
            for (index in adjugate.indices) adjugate[index] /= scale
        }
        val result = Homography(adjugate)
        return if (result.isFinite) result else null
    }

    /** Largest difference between mapping through this transform as-is and with the inverse. */
    fun roundTripError(point: BoardPoint): Double? {
        val forward = map(point) ?: return null
        val back = inverse()?.map(forward) ?: return null
        return back.distanceTo(point)
    }

    override fun toString(): String = String.format(
        Locale.ROOT,
        "Homography[%.4f %.4f %.2f; %.4f %.4f %.2f; %.6f %.6f %.4f]",
        m[0], m[1], m[2], m[3], m[4], m[5], m[6], m[7], m[8],
    )

    companion object {
        private const val DETERMINANT_EPSILON = 1e-12

        /** The identity transform. */
        fun identity(): Homography = Homography(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0))

        /**
         * Maps the unit square onto [quad] (Heckbert's square-to-quad construction).
         *
         * @return null when the quad is degenerate, so a bad candidate can never produce a transform
         *   that silently divides by zero.
         */
        fun squareToQuad(quad: BoardQuad): Homography? {
            val p0 = quad.topLeft
            val p1 = quad.topRight
            val p2 = quad.bottomRight
            val p3 = quad.bottomLeft

            val sx = p0.x - p1.x + p2.x - p3.x
            val sy = p0.y - p1.y + p2.y - p3.y

            // A parallelogram (no perspective term) is the common case and must not divide by zero.
            if (kotlin.math.abs(sx) < DETERMINANT_EPSILON && kotlin.math.abs(sy) < DETERMINANT_EPSILON) {
                return Homography(
                    doubleArrayOf(
                        p1.x - p0.x, p3.x - p0.x, p0.x,
                        p1.y - p0.y, p3.y - p0.y, p0.y,
                        0.0, 0.0, 1.0,
                    ),
                )
            }

            val dx1 = p1.x - p2.x
            val dx2 = p3.x - p2.x
            val dx3 = p0.x - p1.x + p2.x - p3.x
            val dy1 = p1.y - p2.y
            val dy2 = p3.y - p2.y
            val dy3 = p0.y - p1.y + p2.y - p3.y

            val det = dx1 * dy2 - dx2 * dy1
            if (!det.isFinite() || kotlin.math.abs(det) < DETERMINANT_EPSILON) return null

            val a13 = (dx3 * dy2 - dx2 * dy3) / det
            val a23 = (dx1 * dy3 - dx3 * dy1) / det

            val result = Homography(
                doubleArrayOf(
                    p1.x - p0.x + a13 * p1.x, p3.x - p0.x + a23 * p3.x, p0.x,
                    p1.y - p0.y + a13 * p1.y, p3.y - p0.y + a23 * p3.y, p0.y,
                    a13, a23, 1.0,
                ),
            )
            return if (result.isFinite) result else null
        }

        /** Maps one quad onto another, via the unit square. Null when either side is degenerate. */
        fun quadToQuad(from: BoardQuad, to: BoardQuad): Homography? {
            val forward = squareToQuad(to) ?: return null
            val inverseFrom = squareToQuad(from)?.inverse() ?: return null
            return forward.multiply(inverseFrom)
        }
    }

    /** Matrix product `this * other`, both row-major 3x3. */
    fun multiply(other: Homography): Homography {
        val a = m
        val b = other.m
        val out = DoubleArray(9)
        for (row in 0 until 3) {
            for (col in 0 until 3) {
                var sum = 0.0
                for (k in 0 until 3) sum += a[row * 3 + k] * b[k * 3 + col]
                out[row * 3 + col] = sum
            }
        }
        return Homography(out)
    }
}
