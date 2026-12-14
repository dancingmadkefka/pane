package io.github.dancingmadkefka.panewidget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import java.io.File

/**
 * Development aid: renders the panel at the sizes in extra "sizes" ("380x430,380x210")
 * into the app's external files dir. Guarded by the DUMP permission, so only adb shell
 * can send it.
 */
class PreviewReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        Thread {
            try {
                if (intent.getBooleanExtra("refresh", false)) UsageRepo.refresh(context)
                val dir = context.getExternalFilesDir("preview") ?: return@Thread
                val dark = !intent.getBooleanExtra("light", false)
                val density = context.resources.displayMetrics.density
                for (spec in (intent.getStringExtra("sizes") ?: "380x430").split(',')) {
                    val (w, h) = spec.trim().split('x').map { it.toFloat() }
                    val bmp = Renderer.render(w, h, density, UsageRepo.load(context), UsageRepo.showUsed(context), dark, System.currentTimeMillis(), PaneWidget.cornerDp(context))
                    File(dir, "${spec.trim()}${if (dark) "" else "-light"}.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                }
            } finally {
                pending.finish()
            }
        }.start()
    }
}
