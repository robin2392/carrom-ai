package com.robin.carromai.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The Step 8 contract in isolation: a stopped engine is kept exactly as long as its thread is alive.
 *
 * Every test uses a real `Thread` the test itself parks and ends, so "termination proven" is the same
 * observation production uses (`Thread.isAlive`), not a timing guess.
 */
class RetiredEnginesTest {

    @Test
    fun `an engine whose thread is still alive is retained`() {
        val engine = Any()
        val worker = ParkedThread("live")
        val retired = RetiredEngines<Any>()

        try {
            assertTrue("a live thread must force retention", retired.retire(engine, worker.thread))
            assertEquals(1, retired.size)
            assertSame(engine, retired.retained().single())
        } finally {
            worker.terminate()
        }
    }

    @Test
    fun `an engine whose thread already terminated is released immediately`() {
        val worker = ParkedThread("finished")
        worker.terminate()

        val retired = RetiredEngines<Any>()
        val retained = retired.retire(Any(), worker.thread)

        assertFalse("a dead thread proves the engine is inert", retained)
        assertEquals("nothing may be retained", 0, retired.size)
    }

    @Test
    fun `an engine that never started a thread retains nothing`() {
        val retired = RetiredEngines<Any>()

        assertFalse(retired.retire(Any(), thread = null))
        assertEquals(0, retired.size)
    }

    @Test
    fun `prune releases only the engines whose threads have terminated`() {
        val first = Any()
        val second = Any()
        val firstThread = ParkedThread("first")
        val secondThread = ParkedThread("second")
        val retired = RetiredEngines<Any>()

        try {
            retired.retire(first, firstThread.thread)
            retired.retire(second, secondThread.thread)
            assertEquals(2, retired.size)

            firstThread.terminate()

            assertEquals("only the terminated engine may be released", 1, retired.prune())
            assertEquals(1, retired.size)
            assertSame("the live engine must still be held", second, retired.retained().single())
        } finally {
            firstThread.terminate()
            secondThread.terminate()
        }
    }

    @Test
    fun `prune keeps an engine while its thread is still alive`() {
        val engine = Any()
        val worker = ParkedThread("still-running")
        val retired = RetiredEngines<Any>()

        try {
            retired.retire(engine, worker.thread)

            assertEquals("a live thread is never pruned", 0, retired.prune())
            assertEquals(0, retired.prune())
            assertEquals(1, retired.size)
            assertSame(engine, retired.retained().single())
        } finally {
            worker.terminate()
        }
    }

    @Test
    fun `repeated stop and start cycles retain every engine until its own thread dies`() {
        val firstThread = ParkedThread("cycle-1")
        val secondThread = ParkedThread("cycle-2")
        val firstEngine = Any()
        val secondEngine = Any()
        val retired = RetiredEngines<Any>()

        try {
            // stop → start → stop: the second stop must not lose the first engine's reference.
            retired.retire(firstEngine, firstThread.thread)
            retired.retire(secondEngine, secondThread.thread)
            assertEquals(2, retired.size)

            firstThread.terminate()

            assertEquals(1, retired.prune())
            assertSame(secondEngine, retired.retained().single())

            secondThread.terminate()

            assertEquals(1, retired.prune())
            assertEquals("all engines released once all threads are proven dead", 0, retired.size)
            assertTrue(retired.retained().isEmpty())
        } finally {
            firstThread.terminate()
            secondThread.terminate()
        }
    }

    @Test
    fun `retire and prune from several threads never lose a live engine`() {
        val live = ParkedThread("live")
        val retired = RetiredEngines<Int>()
        val engines = 200

        try {
            val threads = (0 until 4).map { worker ->
                Thread {
                    repeat(engines / 4) { index ->
                        retired.retire(worker * engines + index, live.thread)
                        retired.prune()
                    }
                }.apply { start() }
            }
            threads.forEach { it.join(5_000) }

            assertEquals("no live engine may be dropped", engines, retired.size)
            assertEquals(0, retired.prune())

            live.terminate()

            assertEquals(engines, retired.prune())
            assertEquals(0, retired.size)
        } finally {
            live.terminate()
        }
    }

    /** A daemon thread parked on a latch, so its lifetime is the test's decision, not the clock's. */
    private class ParkedThread(name: String) {
        private val running = CountDownLatch(1)
        private val exit = CountDownLatch(1)

        val thread = Thread(
            {
                running.countDown()
                exit.await()
            },
            "retired-$name",
        )

        init {
            thread.isDaemon = true
            thread.start()
            assertTrue("worker did not start", running.await(5, TimeUnit.SECONDS))
        }

        /** Ends the worker and waits for it to actually be dead, so `isAlive` is deterministic. */
        fun terminate() {
            exit.countDown()
            thread.join(5_000)
            assertFalse("worker did not terminate", thread.isAlive)
        }
    }
}
