package io.github.dancingmadkefka.panewidget

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

sealed interface Line {
    val label: String
}

data class Progress(
    override val label: String,
    val used: Double,
    val limit: Double,
    val resetsAt: Long?,
    val periodMs: Long?,
    /** Recent burn rates measured by Pane, keyed by [RateSpan.id]. */
    val burnRates: Map<String, Burn> = emptyMap(),
) : Line {
    /** Used share of the limit, 0..100. */
    val usedPct: Double get() = if (limit > 0) (used / limit * 100).coerceIn(0.0, 100.0) else 0.0
}

/** Usage rate over the last [span] ("1h", "6h", "24h", "3d"); [hours] is the history it covers. */
data class Burn(val span: String, val percentPerHour: Double, val hours: Double, val idle: Boolean)

data class TextLine(override val label: String, val value: String) : Line

data class Provider(
    val id: String,
    val family: String,
    val name: String,
    val account: String?,
    val plan: String?,
    val status: String,
    val stale: Boolean,
    val lines: List<Line>,
)

data class Snapshot(val providers: List<Provider>, val fetchedAt: Long)

// Android's org.json returns the string "null" from optString() for JSON null, the reference
// library returns the fallback. Every nullable string goes through here so both behave alike.
private fun JSONObject.optStr(key: String): String? =
    if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }

private fun parseInstant(s: String?): Long? =
    s?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }

private fun parseBurnRates(o: JSONObject?): Map<String, Burn> = buildMap {
    for (key in o?.keys() ?: return@buildMap) {
        val b = o.optJSONObject(key) ?: continue
        val rate = b.optDouble("percentPerHour", Double.NaN)
        val hours = b.optDouble("hours", Double.NaN)
        if (rate.isNaN() || hours.isNaN()) continue
        put(key, Burn(b.optStr("span") ?: key, rate, hours, b.optBoolean("idle", false)))
    }
}

/**
 * Parses the JSON array served at /v1/usage.
 *
 * @throws org.json.JSONException when the body is not an array of provider objects.
 */
fun parseUsage(json: String, fetchedAt: Long): Snapshot {
    val arr = JSONArray(json)
    val out = ArrayList<Provider>(arr.length())
    for (i in 0 until arr.length()) {
        val o = arr.getJSONObject(i)
        val id = o.optStr("providerId") ?: ""
        val display = o.optStr("displayName") ?: id
        // "Codex — name@example.com": the card shows the name, plus the mailbox part as the account.
        val dash = display.indexOf(" — ")
        val name = if (dash >= 0) display.substring(0, dash) else display
        val account = if (dash >= 0) display.substring(dash + 3).substringBefore('@') else null
        val lines = ArrayList<Line>()
        val ls = o.optJSONArray("lines") ?: JSONArray()
        for (j in 0 until ls.length()) {
            val l = ls.getJSONObject(j)
            val label = l.optStr("label") ?: ""
            when (l.optStr("type")) {
                "progress" -> lines += Progress(
                    label = label,
                    used = l.optDouble("used", 0.0).let { if (it.isNaN()) 0.0 else it },
                    limit = l.optDouble("limit", 100.0).let { if (it.isNaN()) 100.0 else it },
                    resetsAt = parseInstant(l.optStr("resetsAt")),
                    periodMs = if (l.isNull("periodDurationMs")) null else l.optLong("periodDurationMs"),
                    burnRates = parseBurnRates(l.optJSONObject("burnRates")),
                )
                "text" -> l.optStr("value")?.let { lines += TextLine(label, it) }
            }
        }
        out += Provider(
            id = id,
            // Multi-account providers have ids like "codex@2"; icons and numbering go by family.
            family = id.substringBefore('@'),
            name = name,
            account = account,
            plan = o.optStr("plan"),
            status = o.optStr("status") ?: "ok",
            stale = o.optBoolean("stale", false),
            lines = lines,
        )
    }
    return Snapshot(out, fetchedAt)
}
