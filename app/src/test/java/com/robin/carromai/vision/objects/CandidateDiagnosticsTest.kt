package com.robin.carromai.vision.objects

import com.robin.carromai.vision.board.BoardPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The per-candidate diagnostic record.
 *
 * The acceptance defect could not be diagnosed from the panel: it said "1 disc detected, mine 0,
 * opponent 0, unknown 0" on a board with several discs, and there was no record of the candidates that
 * had been dropped. These tests pin the record's contents, its summary, and the fact that a refused
 * striker is reported with the test that refused it rather than a bare "not found".
 */
class CandidateDiagnosticsTest {

    private fun candidate(
        id: Int = 0,
        accepted: Boolean = true,
        stage: CandidateStage = CandidateStage.CLASSIFIED,
        type: ObjectType? = ObjectType.BLACK_COIN,
        reason: String = "",
    ): DiscCandidate = DiscCandidate(
        id = id,
        center = BoardPoint(0.46, 0.81),
        radius = 0.024,
        area = 440,
        fill = 1.03,
        luminance = 78.0,
        stage = stage,
        type = type,
        confidence = 0.72,
        accepted = accepted,
        reason = reason,
    )

    @Test
    fun `a candidate record names position, size, brightness, stage and verdict`() {
        val line = candidate().describe()

        assertTrue(line, line.contains("(0.460,0.810)"))
        assertTrue(line, line.contains("r=0.024"))
        assertTrue(line, line.contains("area=440"))
        assertTrue(line, line.contains("fill=1.03"))
        assertTrue(line, line.contains("L=78"))
        assertTrue(line, line.contains("classified"))
        assertTrue(line, line.contains("type=black"))
        assertTrue(line, line.contains("accepted"))
    }

    @Test
    fun `a rejected candidate carries the stage and the exact reason`() {
        val line = candidate(
            accepted = false,
            stage = CandidateStage.SPLIT,
            type = null,
            reason = "below min radius",
        ).describe()

        assertTrue(line, line.contains("split"))
        assertTrue(line, line.contains("rejected"))
        assertTrue(line, line.contains("below min radius"))
    }

    @Test
    fun `the summary counts raw, accepted and rejected with reasons`() {
        val line = CandidateSummary.line(
            listOf(
                candidate(id = 0),
                candidate(id = 1, accepted = false, stage = CandidateStage.SPLIT, reason = "below min radius"),
                candidate(id = 2, accepted = false, stage = CandidateStage.POCKET, reason = "inside a pocket"),
                candidate(id = 3, accepted = false, stage = CandidateStage.SPLIT, reason = "below min radius"),
            ),
        )

        assertTrue(line, line.contains("4 raw"))
        assertTrue(line, line.contains("1 accepted"))
        assertTrue(line, line.contains("3 rejected"))
        assertTrue(line, line.contains("below min radius x2"))
    }

    @Test
    fun `an empty candidate record says so instead of claiming zero discs`() {
        assertEquals("candidates: none recorded", CandidateSummary.line(emptyList()))
    }

    @Test
    fun `every rejection reason is shown, so the counts always reconcile`() {
        // The reported frame said "24 raw, 3 accepted, 21 rejected" and then listed four groups that
        // covered only 17 records: the group holding the missing coins was never printed. A summary
        // that does not add up is worse than no summary, so no group is dropped.
        val line = CandidateSummary.line(
            listOf(
                candidate(id = 0),
                candidate(id = 1, accepted = false, stage = CandidateStage.MARKING, reason = "board printing"),
                candidate(id = 2, accepted = false, stage = CandidateStage.OVERSIZED, reason = "larger than any piece"),
                candidate(id = 3, accepted = false, stage = CandidateStage.SPLIT, reason = "below min radius"),
                candidate(id = 4, accepted = false, stage = CandidateStage.SPLIT, reason = "fill 2.31 outside 0.55..2.00"),
                candidate(id = 5, accepted = false, stage = CandidateStage.SPLIT, reason = "fill 6.36 outside 0.55..2.00"),
                candidate(id = 6, accepted = false, stage = CandidateStage.POCKET, reason = "inside a pocket"),
                candidate(id = 7, accepted = false, stage = CandidateStage.BOARD, reason = "centre is not on the playable board"),
            ),
        )

        assertTrue(line, line.contains("8 raw"))
        assertTrue(line, line.contains("7 rejected"))
        listOf(
            "board printing x1",
            "larger than any piece x1",
            "below min radius x1",
            "fill 2.31 outside 0.55..2.00 x1",
            "fill 6.36 outside 0.55..2.00 x1",
            "inside a pocket x1",
            "centre is not on the playable board x1",
        ).forEach { reason -> assertTrue("missing $reason in: $line", line.contains(reason)) }
    }

    @Test
    fun `a missing striker reports the scan's refused candidates`() {
        val record = BaselineStriker.Candidate(
            center = BoardPoint(0.46, 0.81),
            radius = 0.024,
            fill = 1.0,
            confidence = 0.0,
            verdict = BaselineStriker.Verdict.TOO_SMALL,
            note = "floor 0.026",
        )
        val report = ObjectReport(
            status = ObjectStatus.READY,
            objects = emptyList(),
            queen = null,
            striker = null,
            unknown = emptyList(),
            reference = null,
            candidateCount = 1,
            maskRatio = 0.05,
            detectNanos = 1_000_000L,
            strikerCandidates = listOf(record),
        )

        val failure = report.strikerFailure

        assertTrue(failure!!, failure.contains("below the striker floor"))
        assertTrue(failure, failure.contains("(0.460,0.810)"))
        assertNull(report.myStriker)
    }

    @Test
    fun `a missing striker with no candidates reports the scan's own note`() {
        val report = ObjectReport(
            status = ObjectStatus.READY,
            objects = emptyList(),
            queen = null,
            striker = null,
            unknown = emptyList(),
            reference = null,
            candidateCount = 0,
            maskRatio = 0.0,
            detectNanos = 1_000_000L,
            baselineNotes = listOf("band x=0.06..0.94 y=0.71..0.89", "no dark pixels: no striker on the baseline"),
        )

        assertEquals("no dark pixels: no striker on the baseline", report.strikerFailure)
    }

    @Test
    fun `an incomplete frame keeps its candidate diagnostics`() {
        val seen = DetectedObject(
            id = 0,
            type = ObjectType.UNKNOWN,
            center = BoardPoint(0.5, 0.5),
            radius = 0.024,
            detectionConfidence = 0.8,
            classificationConfidence = 0.4,
        )
        val report = ObjectReport(
            status = ObjectStatus.INCOMPLETE,
            objects = emptyList(),
            queen = null,
            striker = null,
            unknown = emptyList(),
            reference = null,
            candidateCount = 2,
            maskRatio = 0.9,
            detectNanos = 1_000_000L,
            partial = listOf(seen),
            discCandidates = listOf(candidate(accepted = false, stage = CandidateStage.SPLIT, reason = "below min radius")),
        )

        assertEquals(1, report.partial.size)
        assertEquals(1, report.discCandidates.size)
        assertFalse(report.candidateSummary.contains("none recorded"))
        assertTrue(report.describe(), report.describe().contains("incomplete"))
    }
}
