package io.github.dancingmadkefka.panewidget

import kotlin.math.max
import kotlin.math.roundToInt

private const val HOUR_MS = 3_600_000L

/** What a forecast is based on. The ids are the keys of Pane's `burnRates`. */
enum class RateSpan(val id: String, val label: String) {
    SMART("smart", "Smart"),
    H6("6h", "6h"),
    H24("24h", "24h"),
    D3("3d", "3d"),
    WINDOW("window", "Avg");

    companion object {
        fun fromId(id: String?): RateSpan = entries.firstOrNull { it.id == id } ?: SMART
    }
}

enum class PaceTone { NORMAL, CALM, WARNING, DANGER }

/**
 * Forecast for one meter. [note] is the readable form for full cards, [shortNote] fits
 * tighter rows, and [tick] is the elapsed share of the window (0..100), or null when the
 * window is too young.
 */
data class Estimate(val note: String, val shortNote: String, val tone: PaceTone, val tick: Double?)

/**
 * Projects [l] to its reset, as computePace does in Pane's src/main.ts: from the recent burn
 * rate Pane measured over [span], or from the average since the window began.
 */
fun estimatePace(l: Progress, now: Long, span: RateSpan = RateSpan.SMART): Estimate {
    val used = l.usedPct
    val left = 100.0 - used
    if (left < 0.5) return Estimate("Limit reached", "Limit", PaceTone.DANGER, null)

    val resets = l.resetsAt
    val period = l.periodMs
    if (resets == null || period == null || period <= 0L) return Estimate("", "", PaceTone.NORMAL, null)

    val remain = max(0L, resets - now)
    val elapsed = period - remain
    val frac = elapsed.toDouble() / period
    // Projections from the first minutes of a window swing wildly; say nothing until it settles.
    val settled = frac >= 0.05 && elapsed >= 5 * 60_000L
    val tick = if (settled) (frac * 100.0).coerceIn(0.0, 100.0) else null
    val avgPerMs = if (settled && used >= 5.0) used / elapsed else null
    val avgEta = avgPerMs?.let { (left / it).toLong() }?.takeIf { now + it < resets - 60_000L }

    val burn = l.burnRates[span.id]?.takeIf { remain > 0L }
    if (burn != null && burn.idle) {
        if (avgEta == null) return Estimate("", "", PaceTone.NORMAL, tick)
        val idle = "Idle ${fmtCompactDuration((burn.hours * HOUR_MS).toLong())}"
        return Estimate("$idle · avg ${fmtCompactDuration(avgEta)}", idle, PaceTone.CALM, tick)
    }

    val perMs = burn?.let { it.percentPerHour / HOUR_MS } ?: avgPerMs
        ?: return Estimate("", "", PaceTone.NORMAL, tick)
    val tag = burn?.span ?: "avg"
    val projected = used + perMs * remain
    if (projected >= 100.0) {
        val eta = (left / perMs).toLong()
        // Running out within the last minute of the window is not worth a countdown.
        if (now + eta >= resets - 60_000L) return Estimate("🔥", "🔥", PaceTone.DANGER, tick)
        return Estimate("🔥 ${fmtDuration(eta)} ($tag)", "🔥${fmtCompactDuration(eta)}", PaceTone.DANGER, tick)
    }
    if (projected >= 90.0) {
        val spare = max(1, (100.0 - projected).roundToInt())
        return Estimate("~$spare% spare ($tag)", "~$spare%", PaceTone.WARNING, tick)
    }
    return Estimate("", "", PaceTone.NORMAL, tick)
}

/** Compact duration for tight layouts: "1d14h", "3h05m", "17m". */
fun fmtCompactDuration(ms: Long): String = fmtDuration(ms).replace(" ", "")
