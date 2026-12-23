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

/** Disambiguates repeated labels within one provider (e.g. Z.ai's two TOKENS_LIMIT meters). */
fun lineDisplayLabels(lines: List<Line>): List<String> {
    val base = lines.map { lineLabel(it) }
    val counts = base.groupingBy { it }.eachCount()
    val seen = HashMap<String, Int>()
    return base.map { label ->
        if ((counts[label] ?: 0) <= 1) label
        else {
            val n = (seen[label] ?: 0) + 1
            seen[label] = n
            "$label $n"
        }
    }
}

/** True when a Weekly capacity row only says it is still collecting or loading. */
fun isEmptyCapacity(l: Line): Boolean {
    if (l !is TextLine) return false
    if (!l.label.equals("Weekly capacity", ignoreCase = true)) return false
    val v = l.value.trim().lowercase()
    return v.isEmpty() || v.startsWith("collecting") || v.startsWith("loading")
}

/** Filter lines according to user preference (e.g. hiding placeholder Weekly capacity rows). */
fun filterProviderLines(lines: List<Line>, hideEmptyCapacity: Boolean): List<Line> =
    if (hideEmptyCapacity) lines.filterNot { isEmptyCapacity(it) } else lines

/** Meter shown on Minimal cards: the fullest one, or the one resetting first when tied. */
fun headlineProgress(p: Provider): Progress? =
    p.lines.filterIsInstance<Progress>()
        .minWithOrNull(compareBy({ -it.usedPct }, { it.resetsAt ?: Long.MAX_VALUE }))

/** Short account tag for narrow card headers ("alex" from "alex.smith10"). */
fun shortAccount(account: String?): String? {
    val name = account?.trim().orEmpty()
    if (name.isEmpty()) return null
    return name.split('.', '_', '-', '+').first().trimEnd { it.isDigit() }.ifEmpty { name }.take(12)
}

/** Shortens verbose plan labels so header chips rarely ellipsize on half-width cards. */
fun shortPlanLabel(plan: String): String = when (plan.trim().lowercase()) {
    "pay as you go" -> "PAYG"
    "out of credit" -> "NO CREDIT"
    "glm coding lite" -> "GLM LITE"
    "glm coding pro" -> "GLM PRO"
    "glm coding max" -> "GLM MAX"
    else -> plan.uppercase()
}

/** Compact one-line summary for a provider row inside customization settings. */
fun providerSummary(p: Provider): String {
    if (p.status != "ok") return statusLabel(p.status)
    val head = headlineProgress(p)
    if (head != null) return "${head.usedPct.roundToInt()}% used · ${lineLabel(head)}"
    return p.lines.filterIsInstance<TextLine>().firstOrNull()?.let { "${lineLabel(it)}: ${it.value}" } ?: "No data"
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
