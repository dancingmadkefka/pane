package io.github.dancingmadkefka.panewidget

import org.json.JSONException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Outcome of one GET /v1/usage. */
sealed interface FetchResult {
    class Ok(val body: String, val snapshot: Snapshot) : FetchResult
    data class HttpError(val code: Int) : FetchResult
    data object Unreachable : FetchResult
    data object BadResponse : FetchResult

    /**
     * True when the server answered for itself, so the other configured URLs (which point at
     * the same PC by another route) would give the same answer.
     */
    val isFinal: Boolean get() = this is Ok || (this is HttpError && code in FINAL_CODES)

    /** Short text for the widget's top bar and the app's status line. */
    val message: String?
        get() = when (this) {
            is Ok -> null
            is HttpError -> when (code) {
                401 -> "Token rejected"
                502, 503 -> "Pane unavailable"
                else -> "HTTP $code"
            }
            Unreachable -> "PC unreachable"
            BadResponse -> "Unexpected response"
        }
}

// 401: wrong token. 502/503: the listener is up but Pane cannot serve usage.
private val FINAL_CODES = setOf(401, 502, 503)

/** Classifies a completed HTTP exchange. Parsing up front keeps a bad body out of the cache. */
fun interpretResponse(code: Int, body: String?, now: Long): FetchResult {
    if (code != HttpURLConnection.HTTP_OK) return FetchResult.HttpError(code)
    if (body == null) return FetchResult.BadResponse
    return try {
        FetchResult.Ok(body, parseUsage(body, now))
    } catch (e: JSONException) {
        FetchResult.BadResponse
    }
}

fun fetchUsage(url: String, token: String, now: Long): FetchResult {
    val conn = try {
        URL(url).openConnection() as HttpURLConnection
    } catch (e: IOException) {
        return FetchResult.Unreachable
    }
    return try {
        // Short connect timeout: an unreachable LAN address should fall through to the VPN one quickly.
        conn.connectTimeout = 2500
        conn.readTimeout = 8000
        conn.setRequestProperty("Authorization", "Bearer $token")
        conn.setRequestProperty("Accept", "application/json")
        val code = conn.responseCode
        val body = if (code == HttpURLConnection.HTTP_OK) conn.inputStream.bufferedReader().use { it.readText() } else null
        interpretResponse(code, body, now)
    } catch (e: IOException) {
        FetchResult.Unreachable
    } finally {
        conn.disconnect()
    }
}

/** The URL that produced [result]; null when there was nothing to try. */
data class Attempt(val url: String?, val result: FetchResult)

/**
 * Tries [urls] in order, starting with [preferred] (the last one that answered) when it is
 * still configured, until one succeeds or gives a final answer. When none does, the result
 * that says the most wins: a server's own error beats a later timeout on another route.
 */
fun fetchFirst(
    urls: List<String>,
    preferred: String?,
    fetch: (String) -> FetchResult,
): Attempt {
    val ordered = (listOfNotNull(preferred?.takeIf { it in urls }) + urls).distinct()
    var best = Attempt(null, FetchResult.Unreachable)
    for (url in ordered) {
        val attempt = Attempt(url, fetch(url))
        if (attempt.result.isFinal) return attempt
        if (best.url == null || best.result == FetchResult.Unreachable) best = attempt
    }
    return best
}
