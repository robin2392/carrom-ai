package com.robin.carromai.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Deterministic tests for [DrainGate] — the revision 5 contract in
 * `M2.3.3-ARCHITECTURE-PROPOSAL.md` §18.2.
 *
 * Every test is expressed with latches and barriers; nothing waits on a sleep or on wall-clock
 * scheduling, so a failure means a broken guarantee rather than a slow machine. The one timing
 * element is a bounded `await` used as a deadlock detector, which can only produce a false failure
 * on a machine that cannot schedule two threads within several seconds.
 */
class DrainGateTest {

    // --- lifecycle ---------------------------------------------------------

    @Test
    fun initialStateIsActiveWithNoCallbacks() {
        val gate = DrainGate()

        assertEquals(DrainGate.State.ACTIVE, gate.state)
        assertEquals(0, gate.pendingCallbacks)
        assertFalse(gate.isDrained)
        assertFalse(gate.postFailed)
    }

    @Test
    fun completeBeforeAnyRequestIsRefused() {
        val gate = DrainGate()
        val fired = AtomicInteger()

        assertFalse("completion cannot precede a request", gate.complete())

        assertEquals(DrainGate.State.ACTIVE, gate.state)
        assertEquals(0, fired.get())
    }

    @Test
    fun firstRequestTransitionsToDrainRequestedWithoutInvoking() {
        val gate = DrainGate()
        val fired = AtomicInteger()

        val immediate = gate.request { fired.incrementAndGet() }

        assertFalse("a first request is registered, never acknowledged", immediate)
        assertEquals(DrainGate.State.DRAIN_REQUESTED, gate.state)
        assertEquals(1, gate.pendingCallbacks)
        assertEquals(0, fired.get())
        assertFalse(gate.isDrained)
    }

    @Test
    fun tenRepeatedRequestsAreDrainedExactlyOnceEachOnlyAfterTheTransition() {
        val gate = DrainGate()
        val requests = 10
        val fired = (0 until requests).map { AtomicInteger() }
        val stateWhenInvoked = CopyOnWriteArrayList<DrainGate.State>()

        repeat(requests) { index ->
            gate.request {
                fired[index].incrementAndGet()
                stateWhenInvoked += gate.state
            }
        }

        assertEquals(DrainGate.State.DRAIN_REQUESTED, gate.state)
        assertEquals(requests, gate.pendingCallbacks)
        assertEquals("not one of the ten may run before DRAINED", 0, fired.sumOf { it.get() })
        assertEquals(0, stateWhenInvoked.size)

        assertTrue(gate.complete())

        assertEquals(DrainGate.State.DRAINED, gate.state)
        assertEquals(requests, fired.sumOf { it.get() })
        assertTrue("every one of the ten runs exactly once", fired.all { it.get() == 1 })
        assertEquals(requests, stateWhenInvoked.size)
        assertEquals(
            "each callback must observe DRAINED, never DRAIN_REQUESTED",
            List(requests) { DrainGate.State.DRAINED },
            stateWhenInvoked.toList(),
        )
    }

    @Test
    fun completeReleasesEveryCallbackExactlyOnce() {
        val gate = DrainGate()
        val first = AtomicInteger()
        val second = AtomicInteger()
        val third = AtomicInteger()

        gate.request { first.incrementAndGet() }
        gate.request { second.incrementAndGet() }
        gate.request { third.incrementAndGet() }

        assertTrue(gate.complete())

        assertEquals(DrainGate.State.DRAINED, gate.state)
        assertTrue(gate.isDrained)
        assertEquals(0, gate.pendingCallbacks)
        assertEquals(1, first.get())
        assertEquals(1, second.get())
        assertEquals(1, third.get())

        assertFalse("second completion is a no-op", gate.complete())
        assertEquals(1, first.get())
        assertEquals(1, second.get())
        assertEquals(1, third.get())
    }

    /** Deterministic ordering 1 — the request registers first, so it is drained by the completion. */
    @Test
    fun orderingOneRequestRegisteredBeforeCompletion() {
        val gate = DrainGate()
        val fired = AtomicInteger()
        val stateWhenInvoked = AtomicReference<DrainGate.State>()

        val immediate = gate.request {
            fired.incrementAndGet()
            stateWhenInvoked.set(gate.state)
        }

        assertFalse("registered, not acknowledged", immediate)
        assertEquals(DrainGate.State.DRAIN_REQUESTED, gate.state)
        assertEquals(0, fired.get())
        assertEquals(1, gate.pendingCallbacks)

        assertTrue(gate.complete())

        assertEquals("drained by the completion, exactly once", 1, fired.get())
        assertEquals(DrainGate.State.DRAINED, stateWhenInvoked.get())
        assertEquals(0, gate.pendingCallbacks)
    }

    /** Deterministic ordering 2 — the completion already happened, so the request is answered inline. */
    @Test
    fun orderingTwoCompletionBeforeRequestIsAcknowledgedInline() {
        val gate = DrainGate()
        gate.request { }
        assertTrue("the drain completes before any later caller arrives", gate.complete())
        assertEquals(DrainGate.State.DRAINED, gate.state)

        val fired = AtomicInteger()
        val stateWhenInvoked = AtomicReference<DrainGate.State>()
        val threadWhenInvoked = AtomicReference<String>()

        val immediate = gate.request {
            fired.incrementAndGet()
            stateWhenInvoked.set(gate.state)
            threadWhenInvoked.set(Thread.currentThread().name)
        }

        assertTrue("an already-drained gate answers inline", immediate)
        assertEquals("the callback ran before request() returned", 1, fired.get())
        assertEquals(DrainGate.State.DRAINED, stateWhenInvoked.get())
        assertEquals(Thread.currentThread().name, threadWhenInvoked.get())
        assertEquals("nothing is left registered", 0, gate.pendingCallbacks)
    }

    // --- concurrency -------------------------------------------------------

    @Test
    fun concurrentRequestsAreAllRegisteredBeforeCompletion() {
        val gate = DrainGate()
        val requesters = 8
        val start = CyclicBarrier(requesters)
        val registered = CountDownLatch(requesters)
        val fired = AtomicInteger()

        val threads = (1..requesters).map { index ->
            daemonThread("requester-$index") {
                start.await()
                gate.request { fired.incrementAndGet() }
                registered.countDown()
            }
        }

        threads.forEach { it.start() }
        awaitOrFail(registered, "all requesters to register")
        threads.forEach { it.join() }

        assertEquals(0, fired.get())
        assertEquals(requesters, gate.pendingCallbacks)

        assertTrue(gate.complete())
        assertEquals(requesters, fired.get())

        threads.forEach { it.join() }
        assertEquals("no double delivery", requesters, fired.get())
    }

    /**
     * Contention test, retained from the audit but **not** evidence of both orderings: the barrier
     * only makes the two threads meet, and the scheduler may hand the race to the same thread every
     * iteration. `orderingOneRequestRegisteredBeforeCompletion` and
     * `orderingTwoCompletionBeforeRequestIsAcknowledgedInline` pin each ordering deterministically;
     * this test only asserts the invariant that must hold whichever way the race falls.
     */
    @Test
    fun requestRacingCompletionNeverLosesOrDuplicatesACallback() {
        val iterations = 200
        val inlineAcks = AtomicInteger()
        val registeredAcks = AtomicInteger()

        repeat(iterations) { iteration ->
            val gate = DrainGate()
            val fired = AtomicInteger()

            // Force DRAIN_REQUESTED first, so the race is genuinely "request vs completion".
            gate.request { }

            val start = CyclicBarrier(2)
            val racer = daemonThread("racer-$iteration") {
                start.await()
                val immediate = gate.request { fired.incrementAndGet() }
                if (immediate) inlineAcks.incrementAndGet() else registeredAcks.incrementAndGet()
            }
            val completer = daemonThread("completer-$iteration") {
                start.await()
                gate.complete()
            }

            racer.start()
            completer.start()
            racer.join()
            completer.join()

            // Whichever order they landed in, the drain is complete and the racer ran exactly once:
            // before DRAINED it was registered and drained, after DRAINED it was acknowledged inline.
            assertTrue("gate must end drained", gate.isDrained)
            assertEquals("callback must run exactly once (iteration $iteration)", 1, fired.get())
            assertEquals(0, gate.pendingCallbacks)
        }

        // Both paths are reachable, but the barrier does not force a particular split, so this is a
        // reachability observation for the report, not an assertion about scheduling.
        println("race outcomes: inline=$inlineAcks registered=$registeredAcks of $iterations")
        assertEquals(iterations, inlineAcks.get() + registeredAcks.get())
    }

    // --- never started, post failure, and re-entrancy ----------------------

    @Test
    fun neverStartedDrainCompletesInlineOnTheCallingThread() {
        // The documented never-started sequence (DrainGate kdoc, "Never-started resource"):
        //   1. request { ... } — required: completion cannot precede a request;
        //   2. complete()      — immediately after, on the same thread: nothing posted, nothing awaited.
        // This models FrameReader's `captureHandler == null` branch.
        val gate = DrainGate()
        val fired = AtomicInteger()
        val threadName = AtomicReference<String>()

        assertFalse("step 2 without step 1 is refused", gate.complete())
        assertEquals(DrainGate.State.ACTIVE, gate.state)

        gate.request {
            fired.incrementAndGet()
            threadName.set(Thread.currentThread().name)
        }
        assertEquals("registration does not acknowledge", 0, fired.get())

        assertTrue(gate.complete())

        assertEquals(1, fired.get())
        assertEquals(Thread.currentThread().name, threadName.get())
        assertEquals(DrainGate.State.DRAINED, gate.state)
        assertTrue(gate.drainFailures.isEmpty())
    }

    @Test
    fun postFailureDoesNotAcknowledgeOrComplete() {
        val gate = DrainGate()
        val fired = AtomicInteger()

        gate.request { fired.incrementAndGet() }

        val stateAfterFailure = gate.onPostFailed()

        assertEquals(DrainGate.State.DRAIN_REQUESTED, stateAfterFailure)
        assertTrue(gate.postFailed)
        assertEquals("a failed post is not proof of completion", 0, fired.get())
        assertEquals(1, gate.pendingCallbacks)
        assertFalse(gate.isDrained)

        // Termination proven by the caller, much later: only now may the drain complete.
        assertTrue(gate.complete())
        assertEquals(1, fired.get())
        assertEquals(DrainGate.State.DRAINED, gate.state)
    }

    @Test
    fun postFailureKeepsLaterRequestsRegistered() {
        val gate = DrainGate()
        val first = AtomicInteger()
        val second = AtomicInteger()

        gate.request { first.incrementAndGet() }
        gate.onPostFailed()
        gate.request { second.incrementAndGet() }

        assertEquals(0, first.get())
        assertEquals(0, second.get())
        assertEquals(2, gate.pendingCallbacks)

        gate.onPostFailed()
        assertTrue(gate.postFailed)
        assertEquals("recording the failure twice changes nothing", 0, first.get())

        assertTrue(gate.complete())
        assertEquals(1, first.get())
        assertEquals(1, second.get())
    }

    @Test
    fun latePostFailureAfterDrainedCannotCorruptTerminalDiagnostics() {
        val gate = DrainGate()
        val fired = AtomicInteger()

        gate.request { fired.incrementAndGet() }
        assertTrue(gate.complete())
        assertEquals(DrainGate.State.DRAINED, gate.state)
        assertFalse("a clean drain is not in doubt", gate.postFailed)

        val stateAfterLateReport = gate.onPostFailed()

        assertEquals(
            "a late report must not move a terminal gate",
            DrainGate.State.DRAINED,
            stateAfterLateReport,
        )
        assertFalse(
            "a late report must not fabricate doubt about a completed drain",
            gate.postFailed,
        )
        assertEquals(1, fired.get())
        assertEquals(0, gate.pendingCallbacks)

        // Still terminal, still consistent, and no second completion is possible.
        assertFalse(gate.complete())
        assertTrue(gate.isDrained)
        assertEquals(1, fired.get())
    }

    @Test
    fun callbackRunsOutsideTheLockAndMayReenterTheGate() {
        val gate = DrainGate()
        val sameThreadReentries = AtomicInteger()
        val otherThreadReentries = AtomicInteger()
        val otherThreadFinished = CountDownLatch(1)
        val otherThreadError = AtomicReference<Throwable>()

        gate.request {
            // Same thread: the state is already DRAINED, so completing again is a no-op and a new
            // request is answered inline. Neither may deadlock or disturb the drain.
            gate.complete()
            gate.request { sameThreadReentries.incrementAndGet() }

            // Different thread: this would block forever if the gate held its lock across the
            // callback, which is exactly what the test is looking for.
            daemonThread("reentrant-callback") {
                try {
                    gate.request { otherThreadReentries.incrementAndGet() }
                } catch (t: Throwable) {
                    otherThreadError.set(t)
                } finally {
                    otherThreadFinished.countDown()
                }
            }.start()
        }

        assertTrue(gate.complete())

        assertTrue(
            "a callback must not hold the gate's lock (it would block another thread)",
            otherThreadFinished.await(5, TimeUnit.SECONDS),
        )
        otherThreadError.get()?.let { throw AssertionError("re-entrant thread failed", it) }

        assertEquals("the same-thread re-entry is answered inline", 1, sameThreadReentries.get())
        assertEquals("another thread can re-enter while callbacks run", 1, otherThreadReentries.get())
        assertEquals(DrainGate.State.DRAINED, gate.state)
    }

    @Test
    fun throwingCallbacksOnTheCompletePathAreRecordedAndNeverEscape() {
        val gate = DrainGate()
        val thirdRan = AtomicInteger()
        val fourthRan = AtomicInteger()
        val boom = IllegalStateException("consumer bug")
        val otherBoom = IllegalArgumentException("second consumer bug")

        gate.request { throw boom }
        gate.request { throw otherBoom }
        gate.request { thirdRan.incrementAndGet() }
        gate.request { fourthRan.incrementAndGet() }

        // complete() normally runs on the capture HandlerThread: it must not throw there, or the
        // shutdown thread (and on Android the process) dies mid-teardown.
        val completed = try {
            gate.complete()
        } catch (t: Throwable) {
            throw AssertionError("no callback exception may escape complete()", t)
        }

        assertTrue("the transition itself still succeeded", completed)
        assertEquals("a failure must not starve the callbacks behind it", 1, thirdRan.get())
        assertEquals(1, fourthRan.get())
        assertEquals(DrainGate.State.DRAINED, gate.state)
        assertEquals(0, gate.pendingCallbacks)

        val recorded = gate.drainFailures
        assertEquals("every failure is preserved for the integration layer to log", 2, recorded.size)
        assertSame(boom, recorded[0])
        assertSame(otherBoom, recorded[1])
    }

    @Test
    fun throwingCallbackOnTheInlineRequestPathIsRecordedAndNeverEscapes() {
        val gate = DrainGate()
        gate.request { }
        assertTrue(gate.complete())
        assertTrue(gate.drainFailures.isEmpty())

        val boom = IllegalStateException("inline consumer bug")
        val immediate = try {
            gate.request { throw boom }
        } catch (t: Throwable) {
            throw AssertionError("no callback exception may escape request()", t)
        }

        assertTrue("the acknowledgement already happened", immediate)
        assertEquals(DrainGate.State.DRAINED, gate.state)
        assertEquals(1, gate.drainFailures.size)
        assertSame(boom, gate.drainFailures[0])
        assertEquals(0, gate.pendingCallbacks)
    }

    @Test
    fun fatalErrorOnTheCompletePathIsNotSwallowed() {
        val gate = DrainGate()
        val fatal = OutOfMemoryError("fatal")
        val afterError = AtomicInteger()

        gate.request { throw fatal }
        gate.request { afterError.incrementAndGet() }

        val thrown = try {
            gate.complete()
            null
        } catch (t: Throwable) {
            t
        }

        assertSame("a fatal Error must not be recorded and swallowed", fatal, thrown)
        assertEquals(
            "the transition precedes invocation, so the gate is drained either way",
            DrainGate.State.DRAINED,
            gate.state,
        )
        assertTrue("an Error is not ordinary diagnostics", gate.drainFailures.isEmpty())
        assertEquals(
            "propagating the Error ends the remaining callbacks' turn, as documented",
            0,
            afterError.get(),
        )
        assertEquals(0, gate.pendingCallbacks)
    }

    @Test
    fun fatalErrorOnTheInlineRequestPathIsNotSwallowed() {
        val gate = DrainGate()
        gate.request { }
        assertTrue(gate.complete())

        val fatal = OutOfMemoryError("fatal")
        val thrown = try {
            gate.request { throw fatal }
            null
        } catch (t: Throwable) {
            t
        }

        assertSame("a fatal Error must not be swallowed by the inline path", fatal, thrown)
        assertEquals(DrainGate.State.DRAINED, gate.state)
        assertTrue(gate.drainFailures.isEmpty())
        assertEquals(0, gate.pendingCallbacks)
    }

    // --- acknowledgement overlap and central failure reporting -------------

    @Test
    fun lateInlineAcknowledgementMayRunWhileAnEarlierCallbackIsStillBlocked() {
        // The audited, documented-legal overlap: DRAINED is reached before the callbacks run, so a
        // late request is acknowledged inline even while an earlier acknowledgement is still executing.
        val gate = DrainGate()
        val insideFirst = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val completerFinished = CountDownLatch(1)

        gate.request {
            insideFirst.countDown()
            releaseFirst.await(5, TimeUnit.SECONDS)
        }

        daemonThread("completer") {
            gate.complete()
            completerFinished.countDown()
        }.start()

        awaitOrFail(insideFirst, "the registered callback to start")
        assertEquals("the transition happened before the callbacks ran", DrainGate.State.DRAINED, gate.state)
        assertEquals(0, gate.pendingCallbacks)

        val lateRan = AtomicInteger()
        val immediate = gate.request { lateRan.incrementAndGet() }

        assertTrue("a late request sees DRAINED and is acknowledged inline", immediate)
        assertEquals("it runs while the first callback is still blocked", 1, lateRan.get())
        assertEquals("the completer is still inside its callback", 1L, completerFinished.count)

        releaseFirst.countDown()
        awaitOrFail(completerFinished, "the completer to leave its callback")
        assertEquals(1, lateRan.get())
    }

    @Test
    fun reporterReceivesALateInlineFailureAfterCompleteHasReturned() {
        val reported = CopyOnWriteArrayList<Exception>()
        val reporterThread = AtomicReference<String>()
        val gate = DrainGate { failure ->
            reported += failure
            reporterThread.set(Thread.currentThread().name)
        }

        gate.request { }
        assertTrue(gate.complete())
        assertTrue("nothing has failed yet", reported.isEmpty())

        // Exactly the sequence the audit found: the caller of complete() has already returned and
        // would have read an empty list; the failure is nevertheless delivered.
        val boom = IllegalStateException("late inline consumer bug")
        assertTrue(gate.request { throw boom })

        assertEquals("the reporter is the delivery path, not the history list", 1, reported.size)
        assertSame(boom, reported[0])
        assertEquals("delivered on the thread that failed", Thread.currentThread().name, reporterThread.get())
        assertEquals(1, gate.drainFailures.size)
        assertEquals(0L, gate.reporterFailureCount)
    }

    @Test
    fun concurrentLateThrowersAreEachReportedExactlyOnce() {
        val reported = CopyOnWriteArrayList<Exception>()
        val gate = DrainGate { reported += it }

        gate.request { }
        assertTrue(gate.complete())

        val throwers = 8
        val start = CyclicBarrier(throwers)
        val failures = (0 until throwers).map { IllegalStateException("late boom-$it") }
        val threads = failures.mapIndexed { index, failure ->
            daemonThread("late-thrower-$index") {
                start.await()
                gate.request { throw failure }
            }
        }

        threads.forEach { it.start() }
        threads.forEach { it.join() }

        assertEquals("every failure reaches the reporter", throwers, reported.size)
        assertEquals("each exactly once, no duplicates", failures.toSet(), reported.toSet())
        assertEquals(throwers, gate.drainFailures.size)
        assertEquals(0L, gate.reporterFailureCount)
    }

    @Test
    fun reporterRunsOutsideTheGateLock() {
        val reentryFinished = CountDownLatch(1)
        val reentrantRequests = AtomicInteger()
        lateinit var gate: DrainGate

        gate = DrainGate { _ ->
            // If the gate held its lock around the reporter, this thread would block and the latch
            // would time out - a deadlock detector, not a timing assumption.
            daemonThread("reporter-reentry") {
                gate.request { reentrantRequests.incrementAndGet() }
                gate.onPostFailed()
                gate.pendingCallbacks
                reentryFinished.countDown()
            }.start()
            assertTrue(
                "the reporter must not hold the gate's lock",
                reentryFinished.await(5, TimeUnit.SECONDS),
            )
        }

        gate.request { }
        assertTrue(gate.complete())
        gate.request { throw IllegalStateException("boom") }

        assertEquals(1, reentrantRequests.get())
    }

    @Test
    fun throwingReporterDoesNotInterruptCallbackDeliveryOrTheGate() {
        val reporterCalls = AtomicInteger()
        val gate = DrainGate { _ ->
            reporterCalls.incrementAndGet()
            throw IllegalStateException("reporter bug")
        }
        val firstSurvivor = AtomicInteger()
        val secondSurvivor = AtomicInteger()

        gate.request { throw IllegalStateException("callback a") }
        gate.request { firstSurvivor.incrementAndGet() }
        gate.request { throw IllegalStateException("callback c") }
        gate.request { secondSurvivor.incrementAndGet() }

        assertTrue("a broken reporter cannot change the transition", gate.complete())

        assertEquals("ordinary callbacks still get their turn", 1, firstSurvivor.get())
        assertEquals(1, secondSurvivor.get())
        assertEquals("both failures were still recorded", 2, gate.drainFailures.size)
        assertEquals("each failure was still offered to the reporter", 2, reporterCalls.get())
        assertEquals("the reporter's own failures are counted, not thrown", 2L, gate.reporterFailureCount)
        assertEquals(DrainGate.State.DRAINED, gate.state)

        // Inline path: a throwing reporter must not escape request() either.
        val inline = try {
            gate.request { throw IllegalStateException("late") }
        } catch (t: Throwable) {
            throw AssertionError("a reporter failure must not escape the inline path", t)
        }

        assertTrue(inline)
        assertEquals(3, reporterCalls.get())
        assertEquals(3L, gate.reporterFailureCount)
        assertEquals(3, gate.drainFailures.size)
        assertTrue("the gate is still usable", gate.isDrained)
    }

    @Test
    fun concurrentReporterFailuresAreCountedExactly() {
        // Repairs a lost-update bug: with a @Volatile Long and `++`, two reporters failing at the same
        // instant lose one increment. The barrier inside the reporter forces every thread into the
        // failure path simultaneously, so the counter is exercised under real contention.
        val reporters = 8
        val rounds = 25
        val reportersInFlight = CyclicBarrier(reporters)
        val reporterCalls = AtomicInteger()
        val gate = DrainGate { _ ->
            reporterCalls.incrementAndGet()
            // All `reporters` threads are inside the reporter before any throws: maximum overlap.
            reportersInFlight.await(5, TimeUnit.SECONDS)
            throw IllegalStateException("reporter bug")
        }

        gate.request { }
        assertTrue(gate.complete())

        repeat(rounds) { round ->
            val start = CyclicBarrier(reporters)
            val threads = (0 until reporters).map { index ->
                daemonThread("reporter-$round-$index") {
                    start.await()
                    gate.request { throw IllegalStateException("callback $round/$index") }
                }
            }

            threads.forEach { it.start() }
            threads.forEach { it.join() }
        }

        val expected = reporters.toLong() * rounds
        assertEquals("every callback failure reached the reporter exactly once", expected.toInt(), reporterCalls.get())
        assertEquals(
            "no reporter failure may be lost to a concurrent increment",
            expected,
            gate.reporterFailureCount,
        )
        assertEquals("and every callback failure is still in the history", expected.toInt(), gate.drainFailures.size)
        assertTrue(gate.isDrained)
    }

    @Test
    fun fatalErrorsAreNeitherRecordedNorReported() {
        val reported = CopyOnWriteArrayList<Exception>()
        val gate = DrainGate { reported += it }
        val fatal = OutOfMemoryError("fatal")

        gate.request { throw fatal }
        gate.request { }

        val thrown = try {
            gate.complete()
            null
        } catch (t: Throwable) {
            t
        }

        assertSame("the Error still escapes complete()", fatal, thrown)
        assertTrue("an Error is not ordinary diagnostics", gate.drainFailures.isEmpty())
        assertTrue("an Error is not an ordinary failure to report", reported.isEmpty())
        assertEquals(0L, gate.reporterFailureCount)

        // Inline path: identical policy.
        val inlineFatal = OutOfMemoryError("inline fatal")
        val inlineThrown = try {
            gate.request { throw inlineFatal }
            null
        } catch (t: Throwable) {
            t
        }

        assertSame(inlineFatal, inlineThrown)
        assertTrue(gate.drainFailures.isEmpty())
        assertTrue(reported.isEmpty())
        assertTrue(gate.isDrained)
    }

    // --- helpers -----------------------------------------------------------

    private fun awaitOrFail(latch: CountDownLatch, what: String) {
        if (!latch.await(5, TimeUnit.SECONDS)) fail("Timed out waiting for $what")
    }

    private fun daemonThread(name: String, body: () -> Unit): Thread =
        Thread({ body() }, name).apply { isDaemon = true }
}
