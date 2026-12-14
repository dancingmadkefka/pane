package io.github.dancingmadkefka.panewidget

import kotlin.math.max
import kotlin.math.roundToInt

// Display rules shared by every layout. Android-free so they run as plain JVM unit tests.

/** A card to draw. [number] tells apart several accounts of one provider family ("Codex 2"). */
class DisplayItem(val provider: Provider, val number: Int?)

/** Providers worth a card: signed in, and either reporting lines or in a non-ok state. */
fun displayItems(s: Snapshot): List<DisplayItem> {
    val shown = s.providers.filter { it.status != "no_credentials" && (it.lines.isNotEmpty() || it.status != "ok") }
    val counts = shown.groupingBy { it.family }.eachCount()
    val seen = HashMap<String, Int>()
    return shown.map { p ->
        val n = if ((counts[p.family] ?: 0) > 1) (seen[p.family] ?: 0) + 1 else null
        if (n != null) seen[p.family] = n
        DisplayItem(p, n)
    }
}

/**
 * [note] is the line under the meter, [danger] colours it red, and [tick] is the elapsed share
 * of the window (0..100) for the meter's pace marker, or null when the window is too young.
 */
class Pace(val note: String, val danger: Boolean, val tick: Double?)

/** Port of computePace in Pane's src/main.ts, except that the tick is always shown. */
fun pace(l: Progress, now: Long): Pace {
    val used = l.usedPct
    val left = 100 - used
    if (left < 0.5) return Pace("Limit reached", true, null)
    val resets = l.resetsAt ?: return Pace("", false, null)
    val period = l.periodMs ?: return Pace("", false, null)
    val remain = max(0L, resets - now)
    val elapsed = period - remain
    val frac = elapsed.toDouble() / period
    // Projections from the first minutes of a window swing wildly; say nothing until it settles.
    if (frac < 0.05 || elapsed < 5 * 60_000) return Pace("", false, null)
    val tick = (frac * 100).coerceIn(0.0, 100.0)
    if (used < 5) return Pace("", false, tick)
    val projected = used / frac
    if (projected >= 100) {
        val runOut = now + (left * elapsed / used).toLong()
        // Running out within the last minute of the window is not worth a countdown.
        return if (runOut < resets - 60_000) Pace("🔥 Limit in ${fmtDuration(runOut - now)}", true, tick)
        else Pace("🔥", true, tick)
    }
    val spare = max(1, (100 - projected).roundToInt())
    if (projected >= 90) return Pace("~$spare% spare", false, tick)
    return Pace("", false, tick)
}

/** Reset countdown; [short] is the compact-row form. Empty when unknown or already past. */
fun resetText(l: Progress, now: Long, short: Boolean): String {
    val resets = l.resetsAt ?: return ""
    if (resets <= now) return ""
    val period = l.periodMs
    // Short rolling windows (5-hour limits) only start on first use. A full countdown on an
    // untouched window means the clock is not running yet.
    if (period != null && period <= 6 * 3_600_000L && l.usedPct <= 1) {
        val grace = max(60_000L, period / 100)
        if (resets - now >= period - grace) return if (short) "—" else "Not started"
    }
    val remain = resets - now
    if (remain < 60_000) return if (short) "<1m" else "Resets soon"
    return if (short) fmtDuration(remain) else "Resets in ${fmtDuration(remain)}"
}

/** "3d 4h", "2h 05m" or "17m", rounded to the minute and never below 1m. */
fun fmtDuration(ms: Long): String {
    val mins = max(1L, (ms / 60_000.0).roundToInt().toLong())
    val days = mins / 1440
    val hours = (mins % 1440) / 60
    val rem = mins % 60
    return when {
        days > 0 -> "${days}d ${hours}h"
        hours > 0 -> "${hours}h ${rem.toString().padStart(2, '0')}m"
        else -> "${rem}m"
    }
}

/** Some providers report internal identifiers as labels. */
fun lineLabel(l: Line): String = when (l.label) {
    "TOKENS_LIMIT" -> "Token limit"
    else -> l.label
}

/** Card message for a provider whose status is not "ok". */
fun statusLabel(status: String): String = when (status) {
    "error" -> "Unavailable"
    "auth_expired", "unauthorized" -> "Sign-in needed"
    else -> status.replace('_', ' ').replaceFirstChar { it.uppercase() }
}

/** Percentage the meter shows: used, or remaining as the tray shows by default. */
fun shownPct(l: Progress, showUsed: Boolean): Int =
    (if (showUsed) l.usedPct else 100 - l.usedPct).roundToInt()

enum class Level { NORMAL, WARNING, CRITICAL }

/** Thresholds match the tray: amber from 80% used, red from 90%. */
fun level(usedPct: Double): Level = when {
    usedPct >= 90 -> Level.CRITICAL
    usedPct >= 80 -> Level.WARNING
    else -> Level.NORMAL
}
