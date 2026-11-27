package com.robin.carromai.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch

class PreviewSessionGateTest {

    @Test
    fun `the first session is open and token zero never is`() {
        val gate = PreviewSessionGate()

        assertFalse("no session has been opened yet", gate.isOpen(0L))

        val session = gate.open()

        assertEquals(1L, session)
        assertTrue(gate.isOpen(session))
    }

    @Test
    fun `opening a new session invalidates the previous one`() {
        val gate = PreviewSessionGate()

        val first = gate.open()
        val second = gate.open()

        assertFalse(gate.isOpen(first))
        assertTrue(gate.isOpen(second))
    }

    @Test
    fun `closing the current session invalidates it`() {
        val gate = PreviewSessionGate()
        val session = gate.open()

        assertTrue(gate.close(session))
        assertFalse(gate.isOpen(session))
    }

    @Test
    fun `closing is not repeatable`() {
        val gate = PreviewSessionGate()
        val session = gate.open()

        assertTrue(gate.close(session))
        assertFalse("a second close must not retire the next session", gate.close(session))
    }

    @Test
    fun `a late stop from an old session leaves the new one open`() {
        val gate = PreviewSessionGate()
        val old = gate.open()
        val new = gate.open()

        assertFalse(gate.close(old))
        assertTrue(gate.isOpen(new))
    }

    @Test
    fun `a session opened after a close gets a fresh token`() {
        val gate = PreviewSessionGate()
        val first = gate.open()
        gate.close(first)

        val second = gate.open()

        assertFalse(gate.isOpen(first))
        assertTrue(gate.isOpen(second))
        assertTrue("tokens must never repeat", second > first)
    }

    @Test
    fun `concurrent opens produce distinct tokens and leave exactly one open`() {
        val gate = PreviewSessionGate()
        val threadCount = 4
        val start = CountDownLatch(1)
        val done = CountDownLatch(threadCount)
        val tokens = java.util.Collections.synchronizedList(mutableListOf<Long>())

        repeat(threadCount) {
            Thread {
                start.await()
                tokens.add(gate.open())
                done.countDown()
            }.start()
        }

        start.countDown()
        done.await()

        assertEquals(threadCount, tokens.toSet().size)
        assertEquals(1, tokens.count { gate.isOpen(it) })
    }
}
