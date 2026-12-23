package io.github.dancingmadkefka.panewidget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayTest {
    private val now = 1_800_000_000_000L
    private val hour = 3_600_000L
    private val minute = 60_000L

    /** A window of [periodMs] with [elapsedMs] gone and [used]% used. */
    private fun line(used: Double, elapsedMs: Long, periodMs: Long = 5 * hour) =
        Progress("Session", used, 100.0, now + periodMs - elapsedMs, periodMs)

    // ---- pace ----------------------------------------------------------

    @Test fun limitReached() {
        val p = estimatePace(line(99.6, 2 * hour), now)
        assertEquals("Limit reached", p.note)
        assertEquals(PaceTone.DANGER, p.tone)
        assertNull(p.tick)
    }

    @Test fun projectedOverLimitShowsRunOutTime() {
        // 60% used after 2h of 5h: 30%/h, so the remaining 40% lasts 1h20m.
        val p = estimatePace(line(60.0, 2 * hour), now)
        assertEquals("🔥 1h 20m (avg)", p.note)
        assertEquals(PaceTone.DANGER, p.tone)
        assertEquals(40.0, p.tick!!, 1e-9)
    }

    @Test fun projectedJustOverLimitOmitsCountdown() {
        // Projects 100.1%: the limit would arrive within the window's last minute.
        val p = estimatePace(line(40.05, 2 * hour), now)
        assertEquals("🔥", p.note)
        assertEquals(PaceTone.DANGER, p.tone)
    }

    @Test fun closeToLimitShowsSpare() {
        // 38% after 2h of 5h projects 95%.
        val p = estimatePace(line(38.0, 2 * hour), now)
        assertEquals("~5% spare (avg)", p.note)
        assertTrue(p.tone != PaceTone.DANGER)
    }

    @Test fun spareNeverRoundsToZero() {
        // Projects 99.8%.
        assertEquals("~1% spare (avg)", estimatePace(line(39.92, 2 * hour), now).note)
    }

    @Test fun comfortablePaceSaysNothing() {
        val p = estimatePace(line(20.0, 2 * hour), now)
        assertEquals("", p.note)
        assertEquals(40.0, p.tick!!, 1e-9)
    }

    @Test fun underFivePercentIsCalmButKeepsTick() {
        // 4% after 20m would project far over 100%, but tiny usage is noise.
        val p = estimatePace(line(4.0, 20 * minute), now)
        assertEquals("", p.note)
        assertTrue(p.tone != PaceTone.DANGER)
        assertTrue(p.tick != null)
    }

    @Test fun earlyWindowHasNoTickOrNote() {
        // 4m into a 5h window: under 5 minutes elapsed.
        val young = estimatePace(line(50.0, 4 * minute), now)
        assertEquals("", young.note)
        assertNull(young.tick)
        // 6h into a 7-day window: over 5 minutes but under 5% of the window.
        val early = estimatePace(line(50.0, 6 * hour, 7 * 24 * hour), now)
        assertNull(early.tick)
    }

    @Test fun noWindowInfoMeansNoPace() {
        val p = estimatePace(Progress("Weekly", 50.0, 100.0, null, null), now)
        assertEquals("", p.note)
        assertNull(p.tick)
    }

    // ---- reset text ----------------------------------------------------

    @Test fun untouchedShortWindowIsNotStarted() {
        val l = line(0.0, 30_000)
        assertEquals("Not started", resetText(l, now, false))
        assertEquals("—", resetText(l, now, true))
    }

    @Test fun notStartedNeedsLowUsage() {
        assertEquals("Resets in 5h 00m", resetText(line(2.0, 30_000), now, false))
    }

    @Test fun notStartedEndsAfterGrace() {
        // Grace is 1% of 5h = 3 minutes.
        assertEquals("Not started", resetText(line(0.0, 3 * minute), now, false))
        assertEquals("Resets in 4h 57m", resetText(line(0.0, 3 * minute + 1), now, false))
    }

    @Test fun notStartedOnlyForWindowsUpToSixHours() {
        val weekly = line(0.0, 30_000, 7 * 24 * hour)
        assertEquals("Resets in 7d 0h", resetText(weekly, now, false))
    }

    @Test fun resetSoonAndPast() {
        val soon = Progress("x", 50.0, 100.0, now + 59_000, null)
        assertEquals("Resets soon", resetText(soon, now, false))
        assertEquals("<1m", resetText(soon, now, true))
        assertEquals("", resetText(Progress("x", 50.0, 100.0, now, null), now, false))
        assertEquals("", resetText(Progress("x", 50.0, 100.0, null, null), now, false))
    }

    // ---- durations -----------------------------------------------------

    @Test fun fmtDurationBoundaries() {
        assertEquals("1m", fmtDuration(0))
        assertEquals("1m", fmtDuration(89_999))
        assertEquals("2m", fmtDuration(90_000))
        assertEquals("59m", fmtDuration(59 * minute + 29_999))
        assertEquals("1h 00m", fmtDuration(59 * minute + 30_000))
        assertEquals("1h 05m", fmtDuration(hour + 5 * minute))
        assertEquals("23h 59m", fmtDuration(24 * hour - minute))
        assertEquals("1d 0h", fmtDuration(24 * hour))
        assertEquals("2d 3h", fmtDuration(51 * hour + 59 * minute))
    }

    // ---- labels and levels ---------------------------------------------

    @Test fun labels() {
        assertEquals("Token limit", lineLabel(TextLine("TOKENS_LIMIT", "x")))
        assertEquals("Weekly", lineLabel(TextLine("Weekly", "x")))
        assertEquals("Unavailable", statusLabel("error"))
        assertEquals("Sign-in needed", statusLabel("auth_expired"))
        assertEquals("Sign-in needed", statusLabel("unauthorized"))
        assertEquals("Rate limited", statusLabel("rate_limited"))
    }

    @Test fun shownPercentAndLevel() {
        val l = Progress("x", 80.4, 100.0, null, null)
        assertEquals(80, shownPct(l, showUsed = true))
        assertEquals(20, shownPct(l, showUsed = false))
        assertEquals(Level.NORMAL, level(79.9))
        assertEquals(Level.WARNING, level(80.0))
        assertEquals(Level.CRITICAL, level(90.0))
    }

    @Test fun displayItemsNumberRepeatedFamiliesOnly() {
        fun provider(id: String, status: String = "ok", lines: List<Line> = listOf(TextLine("a", "b"))) =
            Provider(id, id.substringBefore('@'), id, null, null, status, false, lines)
        val snap = Snapshot(
            listOf(
                provider("codex"), provider("claude"), provider("codex@2"),
                provider("empty", lines = emptyList()), provider("broken", status = "error", lines = emptyList()),
            ),
            0,
        )
        val items = displayItems(snap)
        assertEquals(listOf("codex", "claude", "codex@2", "broken"), items.map { it.provider.id })
        assertEquals(listOf(1, null, 2, null), items.map { it.number })
    }
}
