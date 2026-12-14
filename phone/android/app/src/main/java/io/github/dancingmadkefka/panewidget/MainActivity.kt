package io.github.dancingmadkefka.panewidget

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import java.text.DateFormat
import java.util.Date
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/**
 * Connection settings plus a live preview of the panel. Extras "w" and "h" (dp) preview a
 * specific widget size instead of filling the screen.
 */
class MainActivity : Activity() {
    private lateinit var pal: Palette
    private lateinit var image: ImageView
    private lateinit var urlsField: EditText
    private lateinit var tokenField: EditText
    private lateinit var status: TextView
    private var wDp = 0f
    private var hDp = 0f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dark = isNightMode()
        pal = if (dark) Palette.DARK else Palette.LIGHT
        window.decorView.setBackgroundColor(pal.background)
        if (!dark) {
            val light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(light, light)
        }

        image = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER
            setOnClickListener { UsageRepo.toggleShowUsed(this@MainActivity); draw() }
        }
        val conn = UsageRepo.connection(this)
        urlsField = field(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
        ).apply {
            minLines = 2
            maxLines = 4
            gravity = Gravity.TOP or Gravity.START
            setHint(R.string.urls_hint)
            setText(conn.urls.joinToString("\n"))
        }
        // No setSingleLine(): it swaps the password mask for its own transformation.
        tokenField = field(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
            setText(conn.token)
        }
        status = label(13f, pal.muted).apply { gravity = Gravity.CENTER_VERTICAL }

        val settings = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(pal.card, pal.border, 12f)
            setPadding(dp(16), dp(14), dp(16), dp(16))
            addView(label(11f, pal.muted, bold = true).apply {
                setText(R.string.connection_title)
                isAllCaps = true
                letterSpacing = 0.08f
            })
            addView(label(13f, pal.secondary).apply { setText(R.string.connection_help) }, spaced(6))
            addView(label(12f, pal.secondary, bold = true).apply { setText(R.string.urls_label) }, spaced(14))
            addView(urlsField, spaced(6))
            addView(label(12f, pal.muted).apply { setText(R.string.urls_help) }, spaced(4))
            addView(label(12f, pal.secondary, bold = true).apply { setText(R.string.token_label) }, spaced(12))
            addView(tokenField, spaced(6))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(status, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(button(R.string.save, primary = true) { save() }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
            }, spaced(14))
        }

        val pinSupported = getSystemService(AppWidgetManager::class.java).isRequestPinAppWidgetSupported
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(button(R.string.refresh, primary = false) { refresh() }, LinearLayout.LayoutParams(0, -2, 1f))
            if (pinSupported) {
                addView(button(R.string.add_widget, primary = false) { pinWidget() },
                    LinearLayout.LayoutParams(0, -2, 2f).apply { marginStart = dp(8) })
            }
        }
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(12))
            addView(actions, LinearLayout.LayoutParams(-1, -2))
            addView(settings, spaced(12))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pal.background)
            addView(FrameLayout(this@MainActivity).apply { addView(image) }, LinearLayout.LayoutParams(-1, 0, 1f))
            // The only unweighted child, so it is measured first and the preview gets what is left.
            // With the keyboard up the preview shrinks away and the controls scroll.
            addView(ScrollView(this@MainActivity).apply { addView(controls) }, LinearLayout.LayoutParams(-1, -2))
        }
        // targetSdk 35 is edge-to-edge and no longer resizes for the keyboard, so pad for both.
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(root)

        wDp = intent.getFloatExtra("w", 0f)
        hDp = intent.getFloatExtra("h", 0f)
        image.addOnLayoutChangeListener { _: View, l, t, r, b, ol, ot, or_, ob ->
            if (r - l != or_ - ol || b - t != ob - ot) draw()
        }
        showState(UsageRepo.load(this))
        if (conn.isConfigured) refresh()
    }

    private fun save() {
        val parsed = parseUrlList(urlsField.text.toString())
        if (parsed.invalid.isNotEmpty()) {
            setStatus(getString(R.string.status_invalid_url, parsed.invalid.first()), pal.destructive)
            return
        }
        val conn = Connection(parsed.urls, tokenField.text.toString().trim())
        urlsField.setText(conn.urls.joinToString("\n"))
        UsageRepo.saveConnection(this, conn)
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(window.decorView.windowToken, 0)
        currentFocus?.clearFocus()
        // Redraw first so a widget in the setup state stops sending taps here.
        PaneWidget.redrawAll(applicationContext)
        draw()
        when {
            conn.isConfigured -> refresh()
            conn.urls.isEmpty() && conn.token.isEmpty() -> showState(UsageRepo.load(this))
            else -> setStatus(getString(R.string.status_incomplete), pal.warning)
        }
    }

    private fun refresh() {
        if (!UsageRepo.connection(this).isConfigured) {
            showState(UsageRepo.load(this))
            return
        }
        setStatus(getString(R.string.status_checking), pal.muted)
        thread {
            UsageRepo.refresh(applicationContext)
            PaneWidget.redrawAll(applicationContext)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                showState(UsageRepo.load(this))
                draw()
            }
        }
    }

    private fun showState(state: UsageRepo.State) {
        val snap = state.snapshot
        when {
            !state.configured -> setStatus(getString(R.string.status_not_connected), pal.muted)
            state.failed -> setStatus(state.lastError!!, pal.destructive)
            snap != null -> {
                val via = state.endpoint?.let { Uri.parse(it).authority } ?: "?"
                val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(snap.fetchedAt))
                setStatus(getString(R.string.status_connected, via, time), pal.signal)
            }
            else -> setStatus(getString(R.string.status_checking), pal.muted)
        }
    }

    private fun setStatus(text: String, color: Int) {
        status.text = text
        status.setTextColor(color)
    }

    private fun pinWidget() {
        getSystemService(AppWidgetManager::class.java)
            .requestPinAppWidget(ComponentName(this, PaneWidget::class.java), null, null)
    }

    private fun draw() {
        if (image.width == 0) return
        val dm = resources.displayMetrics
        val w = if (wDp > 0) wDp else image.width / dm.density
        val h = if (hDp > 0) hDp else image.height / dm.density
        image.setImageBitmap(
            Renderer.render(w, h, dm.density, UsageRepo.load(this), UsageRepo.showUsed(this), isNightMode(), System.currentTimeMillis())
        )
    }

    // ---- view helpers --------------------------------------------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    private fun spaced(topDp: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(topDp) }

    private fun rounded(fill: Int, stroke: Int?, radiusDp: Float) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = radiusDp * resources.displayMetrics.density
        if (stroke != null) setStroke(dp(1), stroke)
    }

    private fun label(sizeSp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        if (bold) typeface = Typeface.create(Typeface.DEFAULT, 600, false)
    }

    private fun field(type: Int) = EditText(this).apply {
        inputType = type
        typeface = Typeface.MONOSPACE
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(pal.foreground)
        setHintTextColor(pal.muted)
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), rounded(pal.surface, pal.signal, 8f))
            addState(intArrayOf(), rounded(pal.surface, pal.border, 8f))
        }
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    private fun button(text: Int, primary: Boolean, onClick: () -> Unit) = Button(this).apply {
        setText(text)
        isAllCaps = false
        stateListAnimator = null
        minHeight = dp(44)
        minimumHeight = dp(44)
        setPadding(dp(16), 0, dp(16), 0)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        setTextColor(if (primary) pal.ink else pal.foreground)
        val shape: Drawable = if (primary) rounded(pal.tint, null, 10f) else rounded(pal.card, pal.border, 10f)
        val ripple = ColorUtils.setAlphaComponent(pal.foreground, 40)
        background = RippleDrawable(ColorStateList.valueOf(ripple), shape, null)
        setOnClickListener { onClick() }
    }
}
