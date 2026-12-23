package io.github.dancingmadkefka.panewidget

import android.content.Context
import android.content.SharedPreferences
import java.io.File

/** Connection settings, customization, last snapshot and refresh status. */
object UsageRepo {
    private const val PREFS = "pane"
    private const val KEY_URLS = "urls"
    private const val KEY_TOKEN = "token"
    private const val KEY_ENDPOINT = "endpoint"
    private const val KEY_FETCHED_AT = "fetchedAt"
    private const val KEY_LAST_ATTEMPT = "lastAttempt"
    private const val KEY_LAST_ERROR = "lastError"
    private const val KEY_SHOW_USED = "showUsed"
    private const val KEY_WIDGET_CONFIG = "widgetConfig"

    data class State(
        val configured: Boolean,
        val snapshot: Snapshot?,
        /** URL that served [snapshot]. */
        val endpoint: String?,
        val lastError: String?,
        val lastAttempt: Long,
        val config: WidgetConfig = WidgetConfig(),
    ) {
        /** The latest attempt failed after (or without) the snapshot on hand. */
        val failed: Boolean get() = lastError != null && lastAttempt > (snapshot?.fetchedAt ?: 0)
    }

    private fun prefs(ctx: Context): SharedPreferences = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun cacheFile(ctx: Context) = File(ctx.filesDir, "usage.json")

    fun connection(ctx: Context): Connection {
        val p = prefs(ctx)
        val urls = p.getString(KEY_URLS, null)?.lines()?.filter { it.isNotBlank() } ?: emptyList()
        return Connection(urls, p.getString(KEY_TOKEN, null) ?: "")
    }

    /** Stores new settings and forgets status that belonged to the old ones. */
    fun saveConnection(ctx: Context, conn: Connection) {
        prefs(ctx).edit()
            .putString(KEY_URLS, conn.urls.joinToString("\n"))
            .putString(KEY_TOKEN, conn.token)
            .remove(KEY_ENDPOINT)
            .remove(KEY_LAST_ERROR)
            .remove(KEY_LAST_ATTEMPT)
            .apply()
    }

    fun widgetConfig(ctx: Context): WidgetConfig =
        WidgetConfig.fromJson(prefs(ctx).getString(KEY_WIDGET_CONFIG, null))

    fun saveWidgetConfig(ctx: Context, config: WidgetConfig) {
        prefs(ctx).edit().putString(KEY_WIDGET_CONFIG, config.toJson()).apply()
    }

    fun load(ctx: Context): State {
        val p = prefs(ctx)
        val f = cacheFile(ctx)
        val snap = if (f.exists()) runCatching {
            parseUsage(f.readText(), p.getLong(KEY_FETCHED_AT, f.lastModified()))
        }.getOrNull() else null
        return State(
            configured = connection(ctx).isConfigured,
            snapshot = snap,
            endpoint = p.getString(KEY_ENDPOINT, null),
            lastError = p.getString(KEY_LAST_ERROR, null),
            lastAttempt = p.getLong(KEY_LAST_ATTEMPT, 0),
            config = widgetConfig(ctx),
        )
    }

    fun showUsed(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_SHOW_USED, false)

    fun setShowUsed(ctx: Context, showUsed: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_SHOW_USED, showUsed).apply()
    }

    fun toggleShowUsed(ctx: Context) {
        val p = prefs(ctx)
        p.edit().putBoolean(KEY_SHOW_USED, !p.getBoolean(KEY_SHOW_USED, false)).apply()
    }

    /** Fetches once and saves the result or the error. Blocking. */
    fun refresh(ctx: Context) {
        val conn = connection(ctx)
        if (!conn.isConfigured) return
        val p = prefs(ctx)
        val now = System.currentTimeMillis()
        val attempt = fetchFirst(conn.urls, p.getString(KEY_ENDPOINT, null)) { fetchUsage(it, conn.token, now) }
        val result = attempt.result
        if (result is FetchResult.Ok) {
            // Write-then-rename so a reader never sees a half-written cache.
            val tmp = File(ctx.filesDir, "usage.json.tmp")
            tmp.writeText(result.body)
            tmp.renameTo(cacheFile(ctx))
            p.edit()
                .putString(KEY_ENDPOINT, attempt.url)
                .putLong(KEY_FETCHED_AT, now)
                .putLong(KEY_LAST_ATTEMPT, now)
                .remove(KEY_LAST_ERROR)
                .apply()
        } else {
            p.edit().putString(KEY_LAST_ERROR, result.message).putLong(KEY_LAST_ATTEMPT, now).apply()
        }
    }
}
