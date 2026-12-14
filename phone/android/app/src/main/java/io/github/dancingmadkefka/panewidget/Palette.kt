package io.github.dancingmadkefka.panewidget

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color

/** Rack-skin palette from Pane's src/rack.css (dark default, "lights up" light). */
data class Palette(
    val background: Int, val foreground: Int, val secondary: Int, val muted: Int,
    val card: Int, val border: Int, val track: Int, val surface: Int,
    val chartBlue: Int, val destructive: Int, val warning: Int, val signal: Int,
    val ink: Int, val tint: Int, val warnFill: Int,
) {
    companion object {
        private fun c(hex: String) = Color.parseColor(hex)
        val DARK = Palette(
            c("#10151e"), c("#eff4fc"), c("#d2dcec"), c("#9facbf"),
            c("#19212d"), c("#2b3748"), c("#263244"), c("#151c26"),
            c("#5eb9fa"), c("#ff837c"), c("#ffc06b"), c("#56d6ba"),
            c("#84e8d4"), c("#193e43"), c("#df972e"),
        )
        val LIGHT = Palette(
            c("#eef2f7"), c("#152335"), c("#35465a"), c("#5a6b80"),
            c("#ffffff"), c("#dbe2ea"), c("#e9eef5"), c("#f8fafd"),
            c("#246cca"), c("#c13c35"), c("#985706"), c("#0a9683"),
            c("#006c60"), c("#d9f3ed"), c("#df972e"),
        )
    }
}

fun Context.isNightMode(): Boolean =
    (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
