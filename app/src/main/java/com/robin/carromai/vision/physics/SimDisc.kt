package com.robin.carromai.vision.physics

import com.robin.carromai.vision.board.BoardPoint
import java.util.Locale
import kotlin.math.hypot

/**
 * What a disc *is* physically, separate from what it means for the score.
 *
 * This is the collision role the strategy engine needs: an opponent's coin can be a legitimate
 * intermediate collision object while never being the coin the shot is trying to pocket. Ownership
 * is not encoded here beyond the role, because the role is what the simulator acts on.
 */
internal enum class DiscRole {
    STRIKER,
    MY_COIN,
    OPPONENT_COIN,
    QUEEN,
    UNKNOWN_COIN,
    ;

    /** True for every role that is a coin (i.e. not the striker). */
    val isCoin: Boolean
        get() = this != STRIKER

    fun label(): String = when (this) {
        STRIKER -> "striker"
        MY_COIN -> "my coin"
        OPPONENT_COIN -> "opponent coin"
        QUEEN -> "queen"
        UNKNOWN_COIN -> "unknown coin"
    }
}

/**
 * One disc handed to the simulator: identity, size, position and velocity, all in board units.
 *
 * [id] is the same stable id the vision layer assigned, so a simulated path can be attributed to the
 * disc a frame actually saw. Positions are **inputs**, never observations carried forward: the
 * simulator's final positions are predictions and must be presented as such.
 */
internal data class SimDisc(
    val id: Int,
    val role: DiscRole,
    val center: BoardPoint,
    val radius: Double,
    val velocity: BoardPoint = ZERO,
) {

    init {
        require(center.isFinite()) { "disc #$id needs a finite centre" }
        require(velocity.isFinite()) { "disc #$id needs a finite velocity" }
        require(radius > 0.0 && radius < 0.5) { "disc #$id radius must be a fraction of the board" }
    }

    /** Speed in board sides per second. */
    val speed: Double
        get() = hypot(velocity.x, velocity.y)

    /** The same disc with a new velocity. */
    fun movingTo(velocity: BoardPoint): SimDisc = copy(velocity = velocity)

    override fun toString(): String = String.format(
        Locale.ROOT,
        "%s#%d(%.3f,%.3f r=%.3f v=(%.2f,%.2f))",
        role.label(),
        id,
        center.x,
        center.y,
        radius,
        velocity.x,
        velocity.y,
    )

    companion object {
        val ZERO = BoardPoint(0.0, 0.0)
    }
}
