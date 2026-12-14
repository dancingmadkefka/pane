package io.github.dancingmadkefka.panewidget

import java.net.URI
import java.net.URISyntaxException

/** Port of Pane's "Share usage on local network" listener. */
const val DEFAULT_PORT = 6737
const val USAGE_PATH = "/v1/usage"

/** Where to fetch usage from: [urls] are tried in order with the same bearer [token]. */
data class Connection(val urls: List<String>, val token: String) {
    val isConfigured: Boolean get() = urls.isNotEmpty() && token.isNotEmpty()
}

/** Result of reading the address field: normalised URLs, plus entries that could not be read. */
data class UrlList(val urls: List<String>, val invalid: List<String>)

/**
 * Splits user input on line breaks, commas or spaces and normalises each entry.
 * Duplicates are dropped; order is kept because it is the order endpoints are tried in.
 */
fun parseUrlList(input: String): UrlList {
    val urls = LinkedHashSet<String>()
    val invalid = ArrayList<String>()
    for (entry in input.split(Regex("[,\\s]+"))) {
        if (entry.isEmpty()) continue
        val url = normaliseUrl(entry)
        if (url != null) urls += url else invalid += entry
    }
    return UrlList(urls.toList(), invalid)
}

/**
 * Turns "host", "host:port" or a full URL into a usage URL, or null if it is not one.
 *
 * A missing scheme means http, and a missing port on http means [DEFAULT_PORT], because Pane
 * serves plain HTTP on that port. An empty path means [USAGE_PATH]. IPv6 needs brackets.
 */
fun normaliseUrl(entry: String): String? {
    val raw = entry.trim()
    if (raw.isEmpty()) return null
    val withScheme = if ("://" in raw) raw else "http://$raw"
    val uri = try {
        URI(withScheme)
    } catch (e: URISyntaxException) {
        return null
    }
    val scheme = uri.scheme?.lowercase()
    if (scheme != "http" && scheme != "https") return null
    // URI leaves host null when the authority is not a valid server name (for example "a b" or "x_y").
    val host = uri.host ?: return null
    val port = when {
        uri.port != -1 -> uri.port
        scheme == "http" -> DEFAULT_PORT
        else -> -1
    }
    val path = uri.rawPath.takeUnless { it.isNullOrEmpty() || it == "/" } ?: USAGE_PATH
    return buildString {
        append(scheme).append("://").append(host)
        if (port != -1) append(':').append(port)
        append(path)
        uri.rawQuery?.let { append('?').append(it) }
    }
}
