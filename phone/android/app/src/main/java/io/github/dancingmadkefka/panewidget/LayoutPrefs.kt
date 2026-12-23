package io.github.dancingmadkefka.panewidget

import org.json.JSONArray
import org.json.JSONObject

/** Per-provider card detail level. */
enum class CardDetail(val id: String, val label: String) {
    FULL("full", "Full"),
    COMPACT("compact", "Compact"),
    MINIMAL("minimal", "Minimal"),
    HIDDEN("hidden", "Hide");

    companion object {
        fun fromId(id: String?): CardDetail = entries.firstOrNull { it.id == id } ?: FULL
    }
}

/** Per-provider column span when the widget uses two columns. */
enum class CardSpan(val id: String, val label: String) {
    AUTO("auto", "Auto"),
    HALF("half", "Half"),
    WIDE("wide", "Wide");

    companion object {
        fun fromId(id: String?): CardSpan = entries.firstOrNull { it.id == id } ?: AUTO
    }
}

/** Global grid column override. */
enum class GridMode(val id: String, val label: String) {
    AUTO("auto", "Auto"),
    ONE("1", "1 col"),
    TWO("2", "2 col");

    companion object {
        fun fromId(id: String?): GridMode = entries.firstOrNull { it.id == id } ?: AUTO
    }
}

data class ProviderLayout(
    val detail: CardDetail = CardDetail.FULL,
    val span: CardSpan = CardSpan.AUTO,
)

/** Persistent customization for the phone widget and its live preview. */
data class WidgetConfig(
    val order: List<String> = emptyList(),
    val providers: Map<String, ProviderLayout> = emptyMap(),
    val rateSpan: RateSpan = RateSpan.SMART,
    val gridMode: GridMode = GridMode.AUTO,
    val hideEmptyCapacity: Boolean = true,
    /** Account names the user chose, by provider id. */
    val nicknames: Map<String, String> = emptyMap(),
) {
    /** What to call this card's account: the nickname, else a short form of the login. */
    fun accountName(p: Provider): String? = nicknames[p.id] ?: shortAccount(p.account)

    /** A blank [name] goes back to the automatic one. */
    fun withNickname(id: String, name: String): WidgetConfig {
        val clean = name.trim().take(MAX_NICKNAME)
        return copy(nicknames = if (clean.isEmpty()) nicknames - id else nicknames + (id to clean))
    }

    fun layoutFor(id: String): ProviderLayout = providers[id] ?: ProviderLayout()

    fun ordered(items: List<DisplayItem>): List<DisplayItem> {
        if (order.isEmpty()) return items
        val rank = order.withIndex().associate { (i, id) -> id to i }
        return items.withIndex().sortedWith(
            compareBy<IndexedValue<DisplayItem>> { rank[it.value.provider.id] ?: Int.MAX_VALUE }
                .thenBy { it.index }
        ).map { it.value }
    }

    fun visible(items: List<DisplayItem>): List<DisplayItem> =
        ordered(items).filter { layoutFor(it.provider.id).detail != CardDetail.HIDDEN }

    fun withProvider(id: String, layout: ProviderLayout): WidgetConfig {
        val next = HashMap(providers)
        if (layout == ProviderLayout()) next.remove(id) else next[id] = layout
        return copy(providers = next)
    }

    fun move(allIds: List<String>, id: String, delta: Int): WidgetConfig {
        val merged = ArrayList<String>()
        for (existing in order) if (existing in allIds && existing !in merged) merged += existing
        for (candidate in allIds) if (candidate !in merged) merged += candidate
        val idx = merged.indexOf(id)
        if (idx < 0) return this
        val target = (idx + delta).coerceIn(0, merged.lastIndex)
        if (target == idx) return this
        merged.removeAt(idx)
        merged.add(target, id)
        return copy(order = merged)
    }

    fun toJson(): String = JSONObject().apply {
        put("order", JSONArray(order))
        put("rateSpan", rateSpan.id)
        put("gridMode", gridMode.id)
        put("hideEmptyCapacity", hideEmptyCapacity)
        val prov = JSONObject()
        for ((id, cfg) in providers) {
            prov.put(id, JSONObject().apply {
                put("detail", cfg.detail.id)
                put("span", cfg.span.id)
            })
        }
        put("providers", prov)
        put("nicknames", JSONObject(nicknames))
    }.toString()

    companion object {
        const val MAX_NICKNAME = 16

        fun fromJson(raw: String?): WidgetConfig {
            if (raw.isNullOrBlank()) return WidgetConfig()
            return runCatching {
                val o = JSONObject(raw)
                val orderArr = o.optJSONArray("order") ?: JSONArray()
                val order = buildList {
                    for (i in 0 until orderArr.length()) {
                        val s = orderArr.optString(i)
                        if (s.isNotEmpty() && !contains(s)) add(s)
                    }
                }
                val provObj = o.optJSONObject("providers") ?: JSONObject()
                val providers = HashMap<String, ProviderLayout>()
                for (id in provObj.keys()) {
                    val p = provObj.optJSONObject(id) ?: continue
                    val layout = ProviderLayout(
                        detail = CardDetail.fromId(if (p.isNull("detail")) null else p.optString("detail", "")),
                        span = CardSpan.fromId(if (p.isNull("span")) null else p.optString("span", "")),
                    )
                    if (layout != ProviderLayout()) providers[id] = layout
                }
                val names = o.optJSONObject("nicknames") ?: JSONObject()
                WidgetConfig(
                    order = order,
                    providers = providers,
                    rateSpan = RateSpan.fromId(if (o.isNull("rateSpan")) null else o.optString("rateSpan", "")),
                    gridMode = GridMode.fromId(if (o.isNull("gridMode")) null else o.optString("gridMode", "")),
                    hideEmptyCapacity = o.optBoolean("hideEmptyCapacity", true),
                    nicknames = names.keys().asSequence().associateWith { names.optString(it) }.filterValues { it.isNotBlank() },
                )
            }.getOrElse { WidgetConfig() }
        }
    }
}
