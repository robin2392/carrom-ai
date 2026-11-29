package com.robin.carromai.capture

import java.util.concurrent.atomic.AtomicLong

/**
 * The drain lifecycle of a single-use resource (in M2.3.3: a `FrameReader` and its capture thread),
 * and the completion callbacks that must not run until that resource is truly finished.
 *
 * ### Why this type exists
 * A "release" that only *posts* its cleanup cannot tell the caller when the cleanup happened. Any
 * caller that frees memory on the strength of "release returned" can free it while a callback is
 * still using it. The gate replaces that guess with an explicit state and an acknowledgement that is
 * only ever produced after the cleanup has completed.
 *
 * ### States
 * - [State.ACTIVE] — the resource is live; work may run.
 * - [State.DRAIN_REQUESTED] — a drain has been requested; no new work may start; the drain has not
 *   completed. Callers that arrive here are **registered**, never acknowledged.
 * - [State.DRAINED] — the reader's destructive cleanup has completed and **no frame callback can
 *   still execute**, so no capture resource can be reached again. The registered acknowledgement
 *   callbacks are released for invocation from here. Terminal.
 *
 * `DRAINED` is deliberately *not* defined as "the cleanup runnable returned": a runnable cannot
 * observe its own return. It is defined by what it guarantees, and [complete] is only called by the
 * party that has finished the destructive work.
 *
 * ### What `DRAINED` means — and what it does not
 * `DRAINED` means all of the following:
 * 1. every destructive capture-resource cleanup operation has completed (listener detached, reader
 *    closed, capture surface released, preview buffer cleared, capture looper asked to quit);
 * 2. no **frame** callback can still execute or touch those resources — `released` is true and the
 *    listener is gone, so `handleImage` cannot start a new one and the looper cannot run one;
 * 3. the registered acknowledgement callbacks are released for invocation, exactly once each;
 * 4. acknowledgement ordering is **unspecified**: any ack may run before, after or during any other;
 * 5. an ack released inline by a later [request] may run concurrently with, and overlap, an ack that
 *    a previous [complete] is still executing. That overlap is legal, not a defect: see the
 *    "Callback failures" and "Threading" sections.
 *
 * `DRAINED` does **not** mean any of the following, and no caller may infer them:
 * - that all acknowledgement callbacks have finished. They have only been *released*; this class
 *   keeps no record of when they return, and never waits for them ([request] has no completion
 *   channel for that, by design);
 * - that the sink's pool borrow has been released. The borrow ends in the sink's phase-B
 *   `deallocate()`, which the acknowledgement only *posts* to the main handler;
 * - that the underlying pool is safe to dispose. Pool disposal also requires the final decode to
 *   have returned its lease, which is the engine's business, not this gate's.
 *
 * **`DRAINED` authorises the sink's phase-B borrow release. It is a necessary precondition for pool
 * disposal, never sufficient proof of pool disposal safety.**
 *
 * ### The acknowledgement callback contract
 * A registered callback is a *notification*, and the gate cannot police what it does; the
 * surrounding design therefore requires every callback to be:
 * - **non-blocking** — it must not wait, sleep, join or take a lock another thread may hold;
 * - **free of capture resources** — it must not touch the `ImageReader`, the surface or the
 *   `FrameReader`; by `DRAINED` they are closed, and reaching for them is a use-after-close bug;
 * - **free of pool disposal** — it must not free, close, retire or replace the pool;
 * - **a single hand-off** — the only intended work is posting the sink's phase-B `deallocate()` to
 *   the main-thread handler.
 *
 * A callback that blocks delays that post, and therefore delays the end of the borrow; it cannot
 * corrupt memory, but it can wedge the capture looper during shutdown.
 *
 * ### Threading
 * - Any thread may call [request], [onPostFailed] or [complete]; all state lives behind one lock.
 * - Callbacks are invoked **outside** the lock, so a callback may re-enter the gate (or call into
 *   anything else) without deadlocking.
 * - Every callback runs exactly once: a callback is only ever held by the pending list, the list is
 *   swapped out atomically by [complete], and a caller arriving after `DRAINED` is released inline.
 * - No thread ever waits for another thread here. There is no timeout and no watchdog: deciding that
 *   a drain can never complete is the caller's business, and a gate that stays
 *   [State.DRAIN_REQUESTED] forever is the correct representation of "termination not proven".
 *
 * ### Callback failures
 * A drain callback observes the shutdown; it is not part of the cleanup. A throwing callback must
 * therefore not be able to break the shutdown it is only watching. Every callback is invoked inside
 * its own `try`/`catch` for [Exception], so one ordinary failure cannot stop the others, and **no
 * ordinary callback exception escapes** [complete] or the inline [request] path. That matters because
 * [complete] runs on whichever thread finished the cleanup — in M2.3.3 the capture `HandlerThread`,
 * where an escaping exception would kill that thread and, under Android's default handler, the
 * process, in the middle of a shutdown.
 *
 * Fatal JVM [Error]s are deliberately **not** caught. `OutOfMemoryError`, `StackOverflowError` or a
 * failed class/thread invariant mean the process can no longer be trusted to finish a shutdown, so
 * swallowing one would hide a state the gate itself may be running in. An error therefore propagates
 * out of [complete] or the inline [request] to the caller, ending the remaining callbacks' turn; the
 * gate has already reached [State.DRAINED] by then, because the transition precedes invocation.
 *
 * Failures are recorded rather than thrown, and they are **delivered**, because recording alone is
 * not reliable: a caller that reads [drainFailures] once after [complete] returns can read it before a
 * concurrent [request] caller, which observed `DRAINED` and ran its callback inline, has recorded its
 * own failure — that failure would then stay in the list and never be reported by anyone. The gate
 * therefore pushes each failure to an optional central reporter ([onCallbackFailure]) at the moment
 * it is recorded, on the thread that encountered it, outside the gate's lock. That delivery cannot be
 * missed, whatever the interleaving.
 *
 * Logging policy stays with the layer that owns the log tag: in M2.3.3 `CaptureSession` passes a
 * reporter that emits `Log.e(TAG, "drain callback failed", failure)`, once per failure. Every
 * registered callback there is a single `post` to its main handler, so a callback failure is a
 * programming error in the sink, not a runtime condition worth retrying.
 *
 * **Reporter failure policy.** A reporter is diagnostic code on a shutdown path, so it is never
 * allowed to break the shutdown: an `Exception` thrown by the reporter is swallowed, counted in
 * [reporterFailureCount], and the next failure is still recorded and still delivered. Errors are not
 * caught, for the same reason callback `Error`s are not — a fatal error is not a diagnostic problem.
 * The callback failure itself is already preserved in [drainFailures] before delivery is attempted,
 * so a broken reporter costs log lines, never information.
 *
 * ### Never-started resource
 * When the resource never had a thread to wait for (the `captureHandler == null` branch), the caller
 * runs both steps itself, on its own thread, in this order:
 *
 * 1. `request { ... }` — required, because [complete] from [State.ACTIVE] is refused: completion
 *    cannot precede a request, and a never-started drain still has to register its callbacks;
 * 2. `complete()` — immediately after, with no posting and no waiting, which releases the callbacks
 *    inline on the caller and moves the gate to [State.DRAINED].
 *
 * The exactly-once rule is unchanged: a caller arriving between the two steps is registered and
 * drained by step 2, and a caller after step 2 is answered inline.
 *
 * ### Non-goals
 * The gate does not know about loops, threads or Android. Proving that a capture thread has
 * terminated (for example by observing `Thread.isAlive` go false after `Handler.post` returned
 * `false`) happens in the caller; the gate records that fact via [onPostFailed] and refuses to treat
 * it as completion.
 *
 * Plain Kotlin on purpose, so every rule above is unit-tested on the JVM.
 */
internal class DrainGate(
    /**
     * Central failure reporter: receives every ordinary callback failure exactly once, on the thread
     * that encountered it, at the moment it is recorded and **outside** the gate's lock. Null when the
     * caller only wants the history.
     *
     * Delivery is a push, not a pull, precisely so that a failure recorded by a late inline [request]
     * caller — after [complete] has already returned — is still reported. A reporter that throws an
     * [Exception] has it swallowed and counted in [reporterFailureCount]; delivery of the next failure
     * is unaffected. A reporter must not block: it runs inside the callback's execution path.
     */
    private val onCallbackFailure: ((Exception) -> Unit)? = null,
) {

    /** Lifecycle states, in the only order they can occur. */
    enum class State {
        ACTIVE,
        DRAIN_REQUESTED,
        DRAINED,
    }

    private val lock = Any()

    /** Callbacks waiting for the drain. Only ever touched under [lock]. */
    private val callbacks = ArrayList<() -> Unit>(4)

    @Volatile
    var state: State = State.ACTIVE
        private set

    /**
     * True once a caller reported that its cleanup could not even be enqueued (for example
     * `Handler.post` returning `false`). The fact is recorded, **never** acted on: a failed post is
     * not proof that no callback is still running, so it can neither complete the drain nor release
     * the callbacks.
     */
    @Volatile
    var postFailed: Boolean = false
        private set

    /** Ordinary failures observed while invoking callbacks. Only ever touched under [lock]. */
    private val failures = ArrayList<Exception>(0)

    /**
     * Ordinary callback failures (`Exception`s) recorded during this drain, in recording order. Empty
     * when every callback returned normally. Fatal `Error`s never appear here: they escape instead.
     *
     * This is the **history**, not the delivery path: it is a thread-safe snapshot, useful to tests,
     * metrics and post-mortems, and safe to read at any time — including while callbacks are still
     * being released — but nothing should depend on reading it late and seeing everything. Reliable
     * delivery is [onCallbackFailure]. The list is never cleared.
     */
    val drainFailures: List<Exception>
        get() = synchronized(lock) { failures.toList() }

    /** Incremented from whichever threads observe a reporter failure; never read-modify-write. */
    private val reporterFailures = AtomicLong(0L)

    /**
     * How many times the central reporter itself failed with an `Exception`. Diagnostic only: each
     * such failure was swallowed so it could not interrupt callback delivery.
     *
     * Backed by an [AtomicLong] because reporters fail **concurrently** — two inline acknowledgements
     * on different threads can throw at the same instant — and a `@Volatile Long` would only make each
     * read and each write visible; the `++` itself is a read-modify-write that loses one of those two
     * increments.
     */
    val reporterFailureCount: Long
        get() = reporterFailures.get()

    /** Callbacks still waiting for the drain. For diagnostics and tests. */
    val pendingCallbacks: Int
        get() = synchronized(lock) { callbacks.size }

    val isDrained: Boolean
        get() = state == State.DRAINED

    /**
     * Requests the drain, or waits for the drain that is already in progress.
     *
     * - First call: `ACTIVE → DRAIN_REQUESTED`, callback registered, **not** invoked.
     * - Any call while `DRAIN_REQUESTED`: callback registered on the same drain, **not** invoked.
     * - Call after `DRAINED`: no drain is pending, so [onDrained] is invoked immediately on the
     *   calling thread — the completion has already happened.
     *
     * Never blocks and never invokes the callback while holding the lock. A callback that throws an
     * [Exception] on the immediate path is recorded in [drainFailures], delivered to
     * [onCallbackFailure], and swallowed — the acknowledgement has already happened, and the exception
     * must not reach a caller that may well be a `HandlerThread`. This includes the case where the
     * immediate path runs **after** [complete] has returned: the failure is still delivered, so no
     * caller has to read [drainFailures] at the right instant. A fatal [Error] is not caught and
     * propagates to the caller.
     *
     * @return true when the callback was acknowledged immediately (only possible once `DRAINED`);
     *   false when it was registered for a future completion.
     */
    fun request(onDrained: () -> Unit): Boolean {
        var immediate = false

        synchronized(lock) {
            when (state) {
                State.DRAINED -> immediate = true
                State.DRAIN_REQUESTED -> callbacks += onDrained
                State.ACTIVE -> {
                    state = State.DRAIN_REQUESTED
                    callbacks += onDrained
                }
            }
        }

        if (immediate) {
            try {
                onDrained()
            } catch (e: Exception) {
                recordFailure(e)
            }
        }
        return immediate
    }

    /**
     * Records that the cleanup message could not be enqueued. Idempotent, and deliberately does
     * **not** complete anything: until the caller can prove that nothing is still running on the
     * resource's thread, the drain stays pending and every callback stays registered.
     *
     * Ignored once the gate is [State.DRAINED]: a late report refers to a shutdown that already
     * finished, so writing it would falsify the terminal diagnostics (`postFailed` would read as if
     * the drain had been in doubt) without changing any outcome. Late calls therefore record nothing.
     *
     * @return the state after recording, so a caller can assert that nothing completed.
     */
    fun onPostFailed(): State {
        synchronized(lock) {
            if (state != State.DRAINED) postFailed = true
            return state
        }
    }

    /**
     * Completes the drain: `DRAIN_REQUESTED → DRAINED`, then invokes every registered callback once,
     * outside the lock.
     *
     * Only call this when the destructive capture-resource cleanup has actually finished (the reader
     * and surface are closed, or the thread has been proven dead). Calling it from [State.ACTIVE] is
     * refused — completion cannot precede a request — and calling it again after `DRAINED` is a no-op.
     *
     * Reaching `DRAINED` here authorises the sink's phase-B borrow release and nothing more: this
     * method does not wait for the callbacks it releases, and their completion is not part of the
     * state (see the class KDoc).
     *
     * A callback that throws an [Exception] does not prevent the others from running, and that
     * exception does not escape: it is recorded in [drainFailures] and delivered to
     * [onCallbackFailure]. Nothing ordinary is rethrown, because this method normally runs on the
     * capture `HandlerThread`, where an escaping exception would kill the shutdown thread mid-teardown
     * instead of merely mis-reporting one consumer. A fatal [Error] is not caught — see the class KDoc.
     *
     * @return true when this call performed the transition, false when there was nothing to complete.
     *   A callback failure never changes the answer: the transition itself succeeded.
     */
    fun complete(): Boolean {
        val pending: List<() -> Unit>

        synchronized(lock) {
            if (state != State.DRAIN_REQUESTED) return false
            state = State.DRAINED
            pending = callbacks.toList()
            callbacks.clear()
        }

        for (callback in pending) {
            try {
                callback()
            } catch (e: Exception) {
                recordFailure(e)
            }
        }

        return true
    }

    /**
     * Keeps one callback's ordinary failure for [drainFailures], then delivers it to the reporter.
     *
     * The append happens first, so the history contains the failure even when the reporter is absent,
     * broken, or itself throws. The lock is released before [deliverFailure] runs, so a reporter may
     * re-enter the gate (or do slow work) without deadlocking a callback, a completer or a late
     * requester.
     */
    private fun recordFailure(e: Exception) {
        synchronized(lock) { failures += e }
        deliverFailure(e)
    }

    /**
     * Pushes one failure to [onCallbackFailure] outside the lock, exactly once.
     *
     * Deliberately swallows the reporter's own `Exception` and counts it: a diagnostic sink that
     * throws must not cost the remaining callbacks their turn, must not lose the failure already in
     * [drainFailures], and must not escape into the capture looper. A fatal `Error` is not caught, so
     * a genuinely broken process still dies loudly.
     */
    private fun deliverFailure(e: Exception) {
        val reporter = onCallbackFailure ?: return
        try {
            reporter(e)
        } catch (ignored: Exception) {
            reporterFailures.incrementAndGet()
        }
    }

    override fun toString(): String = "DrainGate(state=$state, pending=$pendingCallbacks, postFailed=$postFailed)"
}
