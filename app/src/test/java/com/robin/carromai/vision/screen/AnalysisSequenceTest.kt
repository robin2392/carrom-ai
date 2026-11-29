package com.robin.carromai.vision.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * One analysis request, one authoritative frame.
 *
 * The acceptance run showed a panel whose numbers belonged to a different frame than the request it
 * appeared to answer; these tests pin the identity rules that make that visible and impossible to
 * overwrite silently.
 */
class AnalysisSequenceTest {

    private var now = 1_000_000_000L

    private fun sequence(window: Long = 2_500_000_000L) = AnalysisSequence(window) { now }

    @Test
    fun `an answer names the request it answers and when it was asked`() {
        val sequence = sequence()
        val asked = sequence.request()

        val answer = sequence.answer(readable = true)!!

        assertEquals(asked, answer.sequenceId)
        assertEquals(now, answer.requestedAtNanos)
    }

    @Test
    fun `each request gets a new monotonic id`() {
        val sequence = sequence()

        assertEquals(1L, sequence.request())
        assertEquals(2L, sequence.request())
        assertEquals(3L, sequence.request())
        assertEquals(3L, sequence.last)
    }

    @Test
    fun `a superseded request can never answer`() {
        val sequence = sequence()
        sequence.request()
        val newer = sequence.request()

        val answer = sequence.answer(readable = true)!!

        assertEquals("the newest request must answer", newer, answer.sequenceId)
        assertNull("the older request is gone", sequence.answer(readable = true))
    }

    @Test
    fun `an unreadable frame is skipped while the window is open and taken when it closes`() {
        val sequence = sequence(window = 2_000_000_000L)
        sequence.request()

        now += 1_000_000_000L
        assertNull(sequence.answer(readable = false))

        now += 1_500_000_000L
        assertEquals(1L, sequence.answer(readable = false)?.sequenceId)
    }

    @Test
    fun `a readable frame answers immediately`() {
        val sequence = sequence()
        sequence.request()

        assertEquals(1L, sequence.answer(readable = true)?.sequenceId)
    }

    @Test
    fun `an ended capture cannot be answered by a later frame`() {
        val sequence = sequence()
        sequence.request()
        sequence.clear()

        assertNull(sequence.answer(readable = true))
        assertEquals(AnalysisSequence.NONE, sequence.pending)
    }

    @Test
    fun `only one frame answers one request`() {
        val sequence = sequence()
        sequence.request()

        assertEquals(1L, sequence.answer(readable = true)?.sequenceId)
        assertNull("a second frame must not replace the first result", sequence.answer(readable = true))
    }
}
