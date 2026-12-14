package io.github.dancingmadkefka.panewidget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Sets the connection from a computer instead of typing it on the phone. Extras: "urls" (same
 * format as the app's address field) and "token"; an extra that is left out keeps its saved
 * value. Guarded by the DUMP permission, so only adb shell can send it. The token is never logged.
 */
class ProvisionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val saved = UsageRepo.connection(context)
        val urls = intent.getStringExtra("urls")?.let { input ->
            val parsed = parseUrlList(input)
            if (parsed.invalid.isNotEmpty()) {
                report(Log.WARN, "rejected: not an address: ${parsed.invalid.joinToString()}")
                return
            }
            parsed.urls
        } ?: saved.urls
        val token = intent.getStringExtra("token")?.trim() ?: saved.token
        val conn = Connection(urls, token)
        UsageRepo.saveConnection(context, conn)
        PaneWidget.redrawAll(context)
        if (conn.isConfigured) PaneWidget.refreshNow(context)

        val summary = "saved ${urls.size} address(es) [${urls.joinToString()}], token ${if (token.isEmpty()) "missing" else "set"}"
        report(Log.INFO, summary)
    }

    /** `am broadcast` prints the result data, so the adb caller sees what happened. */
    private fun report(priority: Int, message: String) {
        Log.println(priority, TAG, message)
        resultData = message
    }

    private companion object {
        const val TAG = "PaneProvision"
    }
}
