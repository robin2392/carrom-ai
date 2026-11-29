package com.robin.carromai.vision.physics

import com.robin.carromai.vision.board.BoardPoint
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * A deterministic 2D disc-collision simulator for the rectified carrom board.
 *
 * ### Why a simulator, and not line geometry
 * The M5 planner answers "can a straight corridor reach the pocket". That question cannot express a
 * combination, a rail rebound or a cannon, because in those shots a disc's direction changes at an
 * impact. S1 is the physical substrate for those families: given positions, radii, velocities and
 * constants, it integrates the motion and reports what actually collided, in what order, and where
 * everything came to rest.
 *
 * ### The model, stated honestly
 * - **Discs** are circles in board coordinates with their own radius; the default model gives coins
 *   and the striker equal mass, because their real masses are not measured here. Different radii are
 *   modelled, but the mass ratio is 1 until S9 measures it.
 * - **Impacts** transfer momentum along the line of centres with normal restitution
 *   [PhysicsParams.restitutionDisc]; there is no spin, no tangential friction impulse and therefore
 *   no throw. That makes a cut's outcome slightly optimistic, which is why the result carries
 *   [SimulationStop] and the planner must treat it as a prediction, not a measurement.
 * - **Rails** are the four limits of the unit square, reflected with
 *   [PhysicsParams.restitutionRail]. The real board's pocket mouths interrupt those rails; they are
 *   modelled as capture circles instead ([PhysicsBoard]), which is an approximation.
 * - **Rolling** is constant deceleration along the heading ([PhysicsParams.rollingDeceleration]).
 *   Applied once per tick, i.e. semi-implicitly; the position error per tick is below a hundredth of
 *   a coin radius at the default step, and the model is at least honest about being a model.
 * - **Pockets** capture continuously: a disc's path is tested against each capture circle before the
 *   rails, so a disc heading into a corner drops rather than bouncing off the rail behind the mouth.
 *
 * ### Determinism and bounds
 * The engine is event-driven inside fixed ticks: within each tick the earliest physically possible
 * impact is solved analytically (quadratic in time, no tunnelling at the default step), and all
 * impacts within [PhysicsParams.eventTimeEpsilon] of it are resolved **together**, so a symmetric
 * two-coin split stays symmetric instead of depending on iteration order. Identical inputs and
 * constants always produce identical events, positions and velocities.
 *
 * It never runs unbounded: [PhysicsParams.timeStepSeconds], [PhysicsParams.timeLimitSeconds] and
 * [PhysicsParams.maxEvents] cap the work, and a non-finite state stops the run with
 * [SimulationStop.UNSTABLE] rather than returning nonsense.
 *
 * Pure Kotlin, JVM-tested in `ShotSimulatorTest`.
 */
internal object ShotSimulator {

    /**
     * Strikes [striker] along [direction] at [power] (0..1).
     *
     * Power is a planner-scale number, not a force: [PhysicsParams.strikeSpeed] maps it to a speed
     * with a **linear, uncalibrated** mapping. The returned disc is an input to [simulate].
     */
    fun strike(
        striker: SimDisc,
        direction: BoardPoint,
        power: Double,
        params: PhysicsParams = PhysicsParams(),
    ): SimDisc = striker.movingTo(params.strikeVelocity(direction, power))

    /** Integrates one strike to rest, a time limit, or an event limit. */
    fun simulate(
        discs: List<SimDisc>,
        params: PhysicsParams = PhysicsParams(),
        board: PhysicsBoard = PhysicsBoard.EMPTY,
    ): SimulationResult {
        require(discs.isNotEmpty()) { "a simulation needs at least one disc" }
        require(discs.map { it.id }.toSet().size == discs.size) { "disc ids must be unique so events can name them" }
        require(discs.all { it.center.isFinite() && it.velocity.isFinite() }) { "discs must start in a finite state" }

        // Sorted by id so that every loop, and therefore every tie-break, is independent of the
        // order the caller happened to list the discs in.
        val bodies = discs.sortedBy { it.id }.map { Body(it) }
        val byId = bodies.associateBy { it.id }
        val tracks = LinkedHashMap<Int, MutableList<BoardPoint>>()
        bodies.forEach { tracks[it.id] = mutableListOf(it.point()) }
        val events = ArrayList<CollisionEvent>(16)
        val pocketed = ArrayList<Int>(4)

        // Detection can hand over discs that overlap by a pixel or two. Pushing them apart once, in
        // id order, is deterministic and stops an overlap from producing an endless impact at t = 0.
        separateInitialOverlaps(bodies, params)

        var time = 0.0
        var ticks = 0
        val stop: SimulationStop

        while (true) {
            if (bodies.none { it.active && it.speed() > params.minSpeed }) {
                stop = SimulationStop.ALL_STOPPED
                break
            }
            if (events.size >= params.maxEvents) {
                stop = SimulationStop.EVENT_LIMIT
                break
            }
            val left = params.timeLimitSeconds - time
            if (left <= TIME_EPSILON) {
                stop = SimulationStop.TIME_LIMIT
                break
            }

            val step = min(params.timeStepSeconds, left)
            var remaining = step
            var guard = 0
            while (remaining > TIME_EPSILON && guard < MAX_EVENTS_PER_TICK && events.size < params.maxEvents) {
                val group = earliestGroup(bodies, board, remaining, params)
                if (group.isEmpty()) break
                val advanceBy = group[0].time
                if (advanceBy > 0.0) {
                    advance(bodies, advanceBy)
                    remaining -= advanceBy
                    time += advanceBy
                }
                applyGroup(group, byId, board, params, events, pocketed, time, tracks)
                guard++
            }
            if (remaining > TIME_EPSILON) {
                advance(bodies, remaining)
                time += remaining
            }
            applyFriction(bodies, params, step)
            ticks++

            if (bodies.any { !it.finite() }) {
                stop = SimulationStop.UNSTABLE
                break
            }
        }

        // A pocketed disc keeps the position it dropped at, with zero velocity: its last observed
        // state is the pocket, and reporting it as still moving would be wrong.
        bodies.forEach { body -> tracks[body.id]?.add(body.point()) }
        val finals = bodies.map { it.snapshot() }
        return SimulationResult(
            initial = discs,
            finalDiscs = finals,
            events = events.toList(),
            tracks = tracks.mapValues { it.value.toList() },
            pocketed = pocketed.toList(),
            ticks = ticks,
            duration = time,
            stop = stop,
        )
    }

    // --- Candidates and their ordering -------------------------------------------------------

    /** One impact that is about to happen, with everything needed to resolve it. */
    private class Pending(
        val kind: CollisionKind,
        val time: Double,
        val aId: Int,
        val bId: Int = -1,
        val pocketIndex: Int = -1,
        val normal: BoardPoint = BoardPoint(0.0, 0.0),
    )

    /**
     * The events at the earliest instant, all of them.
     *
     * Returning the whole simultaneous set is what makes a symmetric break deterministic: the
     * striker is resolved against both coins in the same instant instead of one after the other.
     */
    private fun earliestGroup(
        bodies: List<Body>,
        board: PhysicsBoard,
        remaining: Double,
        params: PhysicsParams,
    ): List<Pending> {
        val candidates = ArrayList<Pending>(8)
        for (body in bodies) {
            if (!body.active) continue
            addRailCandidates(body, remaining, candidates)
            addPocketCandidates(body, board, remaining, params, candidates)
        }
        for (i in 0 until bodies.size - 1) {
            val a = bodies[i]
            if (!a.active) continue
            for (j in i + 1 until bodies.size) {
                val b = bodies[j]
                if (!b.active) continue
                addDiscCandidate(a, b, remaining, candidates)
            }
        }
        if (candidates.isEmpty()) return emptyList()
        var earliest = Double.POSITIVE_INFINITY
        for (candidate in candidates) earliest = min(earliest, candidate.time)
        val simultaneous = candidates.filter { it.time <= earliest + params.eventTimeEpsilon }
        return simultaneous.sortedWith(PENDING_ORDER)
    }

    private fun addRailCandidates(body: Body, remaining: Double, out: MutableList<Pending>) {
        val low = body.radius
        val high = 1.0 - body.radius
        // x: normal points inwards from the wall that was hit.
        if (body.vx < 0.0) {
            val t = if (body.x <= low) 0.0 else (body.x - low) / -body.vx
            if (t <= remaining) out.add(Pending(CollisionKind.RAIL, t, body.id, normal = BoardPoint(1.0, 0.0)))
        } else if (body.vx > 0.0) {
            val t = if (body.x >= high) 0.0 else (high - body.x) / body.vx
            if (t <= remaining) out.add(Pending(CollisionKind.RAIL, t, body.id, normal = BoardPoint(-1.0, 0.0)))
        }
        if (body.vy < 0.0) {
            val t = if (body.y <= low) 0.0 else (body.y - low) / -body.vy
            if (t <= remaining) out.add(Pending(CollisionKind.RAIL, t, body.id, normal = BoardPoint(0.0, 1.0)))
        } else if (body.vy > 0.0) {
            val t = if (body.y >= high) 0.0 else (high - body.y) / body.vy
            if (t <= remaining) out.add(Pending(CollisionKind.RAIL, t, body.id, normal = BoardPoint(0.0, -1.0)))
        }
    }

    private fun addPocketCandidates(
        body: Body,
        board: PhysicsBoard,
        remaining: Double,
        params: PhysicsParams,
        out: MutableList<Pending>,
    ) {
        if (board.pockets.isEmpty()) return
        for ((index, pocket) in board.pockets.withIndex()) {
            // A disc that cannot fit the measured mouth cannot drop into it.
            if (body.radius > pocket.radius) continue
            val capture = board.captureRadius(pocket, params)
            if (capture <= 0.0) continue
            val dx = body.x - pocket.center.x
            val dy = body.y - pocket.center.y
            val c = dx * dx + dy * dy - capture * capture
            if (c <= 0.0) {
                out.add(Pending(CollisionKind.POCKET, 0.0, body.id, pocketIndex = index))
                continue
            }
            val speedSquared = body.vx * body.vx + body.vy * body.vy
            if (speedSquared <= SPEED_EPSILON) continue
            val b = 2.0 * (dx * body.vx + dy * body.vy)
            if (b >= 0.0) continue // moving away from the mouth
            val discriminant = b * b - 4.0 * speedSquared * c
            if (discriminant < 0.0) continue
            val t = (-b - sqrt(discriminant)) / (2.0 * speedSquared)
            if (t in 0.0..remaining) {
                out.add(Pending(CollisionKind.POCKET, t, body.id, pocketIndex = index))
            }
        }
    }

    private fun addDiscCandidate(a: Body, b: Body, remaining: Double, out: MutableList<Pending>) {
        val px = a.x - b.x
        val py = a.y - b.y
        val vx = a.vx - b.vx
        val vy = a.vy - b.vy
        val reach = a.radius + b.radius
        val c = px * px + py * py - reach * reach
        if (c <= 0.0) {
            // Already touching: only an approaching pair is an event, otherwise they are separating.
            if (px * vx + py * vy < 0.0) out.add(Pending(CollisionKind.DISC_DISC, 0.0, a.id, b.id))
            return
        }
        val quadratic = vx * vx + vy * vy
        if (quadratic <= SPEED_EPSILON) return
        val bCoef = 2.0 * (px * vx + py * vy)
        if (bCoef >= 0.0) return
        val discriminant = bCoef * bCoef - 4.0 * quadratic * c
        if (discriminant < 0.0) return
        val t = (-bCoef - sqrt(discriminant)) / (2.0 * quadratic)
        if (t in 0.0..remaining) out.add(Pending(CollisionKind.DISC_DISC, t, a.id, b.id))
    }

    // --- Applying events --------------------------------------------------------------------

    /**
     * Resolves every event at one instant.
     *
     * Pockets first (a disc that drops is out of the table), then all disc-disc pairs with a short
     * sequential-impulse iteration, then rails. Disc pairs use a **target closing speed** based on the
     * approach speed at the start of the instant, so iterating many contacts does not invent energy.
     */
    private fun applyGroup(
        group: List<Pending>,
        byId: Map<Int, Body>,
        board: PhysicsBoard,
        params: PhysicsParams,
        events: MutableList<CollisionEvent>,
        pocketed: MutableList<Int>,
        time: Double,
        tracks: MutableMap<Int, MutableList<BoardPoint>>,
    ) {
        for (pending in group) {
            if (pending.kind != CollisionKind.POCKET) continue
            val body = byId[pending.aId] ?: continue
            if (!body.active) continue
            body.active = false
            body.vx = 0.0
            body.vy = 0.0
            pocketed.add(body.id)
            val pocket = board.pockets.getOrNull(pending.pocketIndex)
            record(
                events, tracks, time, CollisionKind.POCKET, body.id,
                otherDiscId = -1,
                pocketIndex = pending.pocketIndex,
                point = body.point(),
                normal = BoardPoint(0.0, 0.0),
                approachSpeed = body.trackSpeedBefore,
            )
            if (pocket != null) tracks[body.id]?.add(pocket.center)
        }

        // --- Disc-disc: one target closing speed per pair, iterated over the simultaneous set. ---
        class Impact(val a: Body, val b: Body, val normal: BoardPoint, val target: Double, val approach: Double, val point: BoardPoint)

        val impacts = ArrayList<Impact>(group.size)
        for (pending in group) {
            if (pending.kind != CollisionKind.DISC_DISC) continue
            val a = byId[pending.aId] ?: continue
            val b = byId[pending.bId] ?: continue
            if (!a.active || !b.active) continue
            val dx = a.x - b.x
            val dy = a.y - b.y
            val distance = hypot(dx, dy)
            val normal = if (distance > BoardPoint.EPSILON) {
                BoardPoint(dx / distance, dy / distance)
            } else {
                // Concentric discs have no line of centres; use the closing direction, which is at
                // least the physical direction of the impending separation.
                val rx = a.vx - b.vx
                val ry = a.vy - b.vy
                val length = hypot(rx, ry)
                if (length > BoardPoint.EPSILON) BoardPoint(rx / length, ry / length) else BoardPoint(1.0, 0.0)
            }
            val approach = -((a.vx - b.vx) * normal.x + (a.vy - b.vy) * normal.y)
            val target = max(0.0, params.restitutionDisc * approach)
            val point = BoardPoint(b.x + normal.x * b.radius, b.y + normal.y * b.radius)
            impacts.add(Impact(a, b, normal, target, approach, point))
        }
        repeat(IMPACT_ITERATIONS) {
            for (impact in impacts) {
                val a = impact.a
                val b = impact.b
                if (!a.active || !b.active) continue
                val vn = (a.vx - b.vx) * impact.normal.x + (a.vy - b.vy) * impact.normal.y
                if (vn >= impact.target) continue
                val delta = (impact.target - vn) / 2.0
                a.vx += impact.normal.x * delta
                a.vy += impact.normal.y * delta
                b.vx -= impact.normal.x * delta
                b.vy -= impact.normal.y * delta
            }
        }
        for (impact in impacts) {
            separate(impact.a, impact.b, params)
            settle(impact.a, params)
            settle(impact.b, params)
            record(
                events, tracks, time, CollisionKind.DISC_DISC, impact.a.id,
                otherDiscId = impact.b.id,
                pocketIndex = -1,
                point = impact.point,
                normal = impact.normal,
                approachSpeed = impact.approach,
            )
        }

        // --- Rails last: reflecting after the impulses is what makes a rail-assisted shot emerge. ---
        for (pending in group) {
            if (pending.kind != CollisionKind.RAIL) continue
            val body = byId[pending.aId] ?: continue
            if (!body.active) continue
            val normal = pending.normal
            if (normal.x != 0.0) {
                body.vx = -body.vx * params.restitutionRail
                body.x = if (normal.x > 0.0) body.radius else 1.0 - body.radius
            } else {
                body.vy = -body.vy * params.restitutionRail
                body.y = if (normal.y > 0.0) body.radius else 1.0 - body.radius
            }
            settle(body, params)
            record(
                events, tracks, time, CollisionKind.RAIL, body.id,
                otherDiscId = -1,
                pocketIndex = -1,
                point = body.point(),
                normal = normal,
                approachSpeed = body.trackSpeedBefore,
            )
        }
    }

    private fun record(
        events: MutableList<CollisionEvent>,
        tracks: MutableMap<Int, MutableList<BoardPoint>>,
        time: Double,
        kind: CollisionKind,
        discId: Int,
        otherDiscId: Int,
        pocketIndex: Int,
        point: BoardPoint,
        normal: BoardPoint,
        approachSpeed: Double,
    ) {
        events.add(
            CollisionEvent(
                order = events.size,
                time = time,
                kind = kind,
                discId = discId,
                otherDiscId = otherDiscId,
                pocketIndex = pocketIndex,
                point = point,
                normal = normal,
                approachSpeed = approachSpeed,
            ),
        )
        tracks[discId]?.add(point)
    }

    // --- Integration ------------------------------------------------------------------------

    private fun advance(bodies: List<Body>, seconds: Double) {
        for (body in bodies) {
            if (!body.active) continue
            body.trackSpeedBefore = body.speed()
            body.x += body.vx * seconds
            body.y += body.vy * seconds
        }
    }

    /**
     * Constant deceleration along the heading, applied once per tick.
     *
     * A disc below [PhysicsParams.minSpeed] is put exactly at rest, so "all stopped" is a real state
     * rather than an asymptote the loop can never reach.
     */
    private fun applyFriction(bodies: List<Body>, params: PhysicsParams, seconds: Double) {
        if (params.rollingDeceleration <= 0.0) return
        for (body in bodies) {
            if (!body.active) continue
            val speed = body.speed()
            if (speed <= 0.0) continue
            val reduced = speed - params.rollingDeceleration * seconds
            if (reduced <= params.minSpeed) {
                body.vx = 0.0
                body.vy = 0.0
            } else {
                val scale = reduced / speed
                body.vx *= scale
                body.vy *= scale
            }
        }
    }

    private fun settle(body: Body, params: PhysicsParams) {
        if (body.speed() <= params.minSpeed) {
            body.vx = 0.0
            body.vy = 0.0
        }
    }

    /** Pushes overlapping discs apart, in id order, before the first tick. */
    private fun separateInitialOverlaps(bodies: List<Body>, params: PhysicsParams) {
        repeat(OVERLAP_PASSES) {
            var moved = false
            for (i in 0 until bodies.size - 1) {
                val a = bodies[i]
                for (j in i + 1 until bodies.size) {
                    val b = bodies[j]
                    val dx = a.x - b.x
                    val dy = a.y - b.y
                    val distance = hypot(dx, dy)
                    val reach = a.radius + b.radius
                    if (distance >= reach - params.penetrationSlop) continue
                    val nx: Double
                    val ny: Double
                    if (distance > BoardPoint.EPSILON) {
                        nx = dx / distance
                        ny = dy / distance
                    } else {
                        nx = 1.0
                        ny = 0.0
                    }
                    val push = (reach - distance) / 2.0 + params.penetrationSlop
                    a.x += nx * push
                    a.y += ny * push
                    b.x -= nx * push
                    b.y -= ny * push
                    moved = true
                }
            }
            if (!moved) return
        }
    }

    private fun separate(a: Body, b: Body, params: PhysicsParams) {
        var dx = a.x - b.x
        var dy = a.y - b.y
        var distance = hypot(dx, dy)
        val reach = a.radius + b.radius
        if (distance >= reach) return
        if (distance <= BoardPoint.EPSILON) {
            dx = 1.0
            dy = 0.0
            distance = 1.0
        }
        val nx = dx / distance
        val ny = dy / distance
        val push = (reach - distance) / 2.0 + params.penetrationSlop
        a.x += nx * push
        a.y += ny * push
        b.x -= nx * push
        b.y -= ny * push
    }

    /** Mutable physics state for one disc. Never leaves the simulator. */
    private class Body(disc: SimDisc) {
        val id: Int = disc.id
        val role: DiscRole = disc.role
        val radius: Double = disc.radius
        var x: Double = disc.center.x
        var y: Double = disc.center.y
        var vx: Double = disc.velocity.x
        var vy: Double = disc.velocity.y
        var active: Boolean = true

        /** Speed at the instant before the current event, recorded for the event report. */
        var trackSpeedBefore: Double = disc.speed

        fun speed(): Double = hypot(vx, vy)

        fun point(): BoardPoint = BoardPoint(x, y)

        fun finite(): Boolean = x.isFinite() && y.isFinite() && vx.isFinite() && vy.isFinite()

        fun snapshot(): SimDisc = SimDisc(
            id = id,
            role = role,
            center = BoardPoint(x, y),
            radius = radius,
            velocity = if (active) BoardPoint(vx, vy) else BoardPoint(0.0, 0.0),
        )
    }

    /** Ordering for simultaneous candidates: a drop first, then disc impacts, then rails. */
    private val PENDING_ORDER: Comparator<Pending> =
        compareBy<Pending> { it.time }
            .thenBy { it.kind.ordinal }
            .thenBy { it.aId }
            .thenBy { it.bId }
            .thenBy { it.pocketIndex }

    /** Times below this are treated as "now"; it keeps the tick loop from idling. */
    private const val TIME_EPSILON = 1e-12

    /** Speeds squared below this are numerically at rest. */
    private const val SPEED_EPSILON = 1e-18

    /** Sequential-impulse passes for one simultaneous contact group. */
    private const val IMPACT_ITERATIONS = 8

    /** Hard guard against a chattering contact group inside a single tick. */
    private const val MAX_EVENTS_PER_TICK = 64

    /** Passes used to push detection-penetrating discs apart before simulating. */
    private const val OVERLAP_PASSES = 3
}
