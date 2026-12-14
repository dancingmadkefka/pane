package io.github.dancingmadkefka.panewidget

import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class ParseUsageTest {
    private val sample = """
        [
          {
            "providerId": "claude",
            "displayName": "Claude",
            "plan": "Max",
            "lines": [
              {"type": "progress", "label": "Session", "used": 42.5, "limit": 100,
               "format": {"kind": "percent"}, "resetsAt": "2026-12-14T15:00:00Z",
               "periodDurationMs": 18000000, "color": null},
              {"type": "progress", "label": "Weekly", "used": 12, "limit": 100,
               "format": {"kind": "percent"}, "resetsAt": null, "periodDurationMs": null, "color": null}
            ],
            "fetchedAt": "2026-12-14T12:00:00Z",
            "status": "ok",
            "stale": false
          },
          {
            "providerId": "codex@2",
            "displayName": "Codex — someone@example.com",
            "plan": null,
            "lines": [
              {"type": "progress", "label": "TOKENS_LIMIT", "used": null, "limit": 100,
               "format": {"kind": "percent"}, "resetsAt": "2026-12-20T00:00:00Z", "color": null},
              {"type": "text", "label": "Credits", "value": "3 available", "subtitle": null,
               "resetsAt": null, "color": null},
              {"type": "text", "label": "Empty", "value": null, "subtitle": null, "color": null}
            ],
            "status": "ok",
            "stale": true
          },
          {
            "providerId": "gemini",
            "displayName": "Gemini",
            "plan": null,
            "lines": [],
            "status": "no_credentials",
            "stale": false
          }
        ]
    """.trimIndent()

    private val snap = parseUsage(sample, 1234L)

    @Test fun keepsProviderOrderAndFetchTime() {
        assertEquals(listOf("claude", "codex@2", "gemini"), snap.providers.map { it.id })
        assertEquals(1234L, snap.fetchedAt)
    }

    @Test fun progressLineWithWindow() {
        val p = snap.providers[0]
        assertEquals("Claude", p.name)
        assertNull(p.account)
        assertEquals("Max", p.plan)
        assertEquals("ok", p.status)
        assertFalse(p.stale)
        val session = p.lines[0] as Progress
        assertEquals("Session", session.label)
        assertEquals(42.5, session.usedPct, 1e-9)
        assertEquals(Instant.parse("2026-12-14T15:00:00Z").toEpochMilli(), session.resetsAt)
        assertEquals(18_000_000L, session.periodMs)
    }

    @Test fun progressLineWithoutWindow() {
        val weekly = snap.providers[0].lines[1] as Progress
        assertNull(weekly.resetsAt)
        assertNull(weekly.periodMs)
        assertEquals(12.0, weekly.usedPct, 1e-9)
    }

    @Test fun accountSuffixIsSplitFromTheName() {
        val codex = snap.providers[1]
        assertEquals("Codex", codex.name)
        assertEquals("someone", codex.account)
        assertEquals("codex", codex.family)
        assertNull(codex.plan)
        assertTrue(codex.stale)
    }

    @Test fun nullUsedCountsAsZeroAndMissingPeriodIsNull() {
        val line = snap.providers[1].lines[0] as Progress
        assertEquals(0.0, line.usedPct, 1e-9)
        assertNull(line.periodMs)
    }

    @Test fun textLinesKeepValuesAndDropNulls() {
        val lines = snap.providers[1].lines
        assertEquals(2, lines.size)
        assertEquals(TextLine("Credits", "3 available"), lines[1])
    }

    @Test fun noCredentialsProviderIsParsedButNotDisplayed() {
        assertEquals("no_credentials", snap.providers[2].status)
        assertEquals(listOf("claude", "codex@2"), displayItems(snap).map { it.provider.id })
    }

    @Test fun usedPercentIsClampedAndScaledByLimit() {
        assertEquals(50.0, Progress("x", 5.0, 10.0, null, null).usedPct, 1e-9)
        assertEquals(100.0, Progress("x", 150.0, 100.0, null, null).usedPct, 1e-9)
        assertEquals(0.0, Progress("x", 5.0, 0.0, null, null).usedPct, 1e-9)
    }

    @Test fun missingFieldsFallBack() {
        val p = parseUsage("""[{"providerId": "kimi"}]""", 0).providers.single()
        assertEquals("kimi", p.name)
        assertEquals("ok", p.status)
        assertTrue(p.lines.isEmpty())
    }

    @Test(expected = JSONException::class)
    fun objectInsteadOfArrayIsRejected() {
        parseUsage("""{"error": "nope"}""", 0)
    }
}
