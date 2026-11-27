package com.robin.carromai.capture

/**
 * Ordered, run-once teardown for the resources of one capture session.
 *
 * Resources are registered as they are acquired and released in **reverse** order (last in, first
 * out). That single rule gives the ordering the capture pipeline needs: the `VirtualDisplay` is
 * created after the [FrameReader], so it is released *before* the reader whose surface it was
 * drawing into. No producer can touch a surface that is already gone.
 *
 * Every step runs at most once, so the notification's Stop action, the in-app Stop button, the
 * system's `onStop` callback and `onDestroy` can all call [releaseAll] without double-releasing
 * anything. Steps are also isolated from each other: a failing release is recorded in the
 * [Report] and the remaining steps still run, because one stuck resource must not strand the rest.
 *
 * A session that fails partway through startup is covered for free - only the resources that were
 * actually acquired have a step registered, so there is nothing to release for the rest.
 *
 * Plain Kotlin on purpose: the ordering and idempotence rules can then be unit-tested on the JVM,
 * where touching `android.*` would fail.
 */
internal class CaptureTeardown {

    private class Step(val name: String, val release: () -> Unit)

    /**
     * What [releaseAll] did, in execution order.
     *
     * @param released names of the steps that ran without throwing.
     * @param failures steps that threw, keyed by name, in execution order.
     */
    class Report(
        val released: List<String>,
        val failures: Map<String, Throwable>,
    ) {
        val isEmpty: Boolean
            get() = released.isEmpty() && failures.isEmpty()
    }

    private val steps = ArrayList<Step>()

    /** True once [releaseAll] has been called; later registrations are refused. */
    private var releasedOnce = false

    val isReleased: Boolean
        get() = synchronized(this) { releasedOnce }

    /** Number of registered steps that have not run yet. */
    val pendingCount: Int
        get() = synchronized(this) { steps.size }

    /**
     * Registers one release step. Call this immediately after the resource is acquired, so a
     * failure later in startup cannot leak it.
     *
     * @return false when the teardown has already run, in which case the caller owns the resource
     *   and must release it itself.
     */
    fun add(name: String, release: () -> Unit): Boolean = synchronized(this) {
        if (releasedOnce) return false
        steps += Step(name, release)
        true
    }

    /**
     * Runs every registered step once, newest first. Safe to call from any thread and any number of
     * times: the first call claims the work, later calls return an empty report.
     */
    fun releaseAll(): Report {
        val newestFirst: List<Step> = synchronized(this) {
            if (releasedOnce) return Report(emptyList(), emptyMap())
            releasedOnce = true
            // Detached under the lock so a concurrent add() cannot change the list mid-release.
            val copy = steps.asReversed().toList()
            steps.clear()
            copy
        }

        val released = ArrayList<String>(newestFirst.size)
        val failures = LinkedHashMap<String, Throwable>()

        for (step in newestFirst) {
            try {
                step.release()
                released += step.name
            } catch (e: RuntimeException) {
                failures[step.name] = e
            } catch (e: Throwable) {
                // An Error (or anything else unchecked) from one release must not strand the
                // remaining resources: record it and keep going.
                failures[step.name] = e
            }
        }

        return Report(released, failures)
    }
}
