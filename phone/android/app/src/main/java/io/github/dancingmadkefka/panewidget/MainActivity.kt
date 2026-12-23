package io.github.dancingmadkefka.panewidget

import android.app.Activity
import android.app.AlertDialog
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
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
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
 * Live widget preview, burn-rate & display settings, per-provider customization,
 * and collapsible connection settings. Extras "w" and "h" (dp) override preview size.
 */
class MainActivity : Activity() {
    private enum class PreviewPreset(val label: String, val wDp: Float?, val hDp: Float?) {
        WIDGET("Widget", null, null),
        TALL("Tall", 380f, 430f),
        MED("Med", 380f, 300f),
        SHORT("Short", 380f, 195f),
    }

    private lateinit var pal: Palette
    private lateinit var previewImage: ImageView
    private lateinit var fitBadge: TextView
    private lateinit var presetRow: LinearLayout
    private lateinit var displayCard: LinearLayout
    private lateinit var providersCard: LinearLayout
    private lateinit var connectionBody: LinearLayout
    private lateinit var connectionSummary: TextView
    private lateinit var urlsField: EditText
    private lateinit var tokenField: EditText
    private lateinit var status: TextView

    private var extraW = 0f
    private var extraH = 0f
    private var preset = PreviewPreset.WIDGET
    private var connectionExpanded = false
    private var latestState: UsageRepo.State? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dark = isNightMode()
        pal = if (dark) Palette.DARK else Palette.LIGHT
        window.decorView.setBackgroundColor(pal.background)
        if (!dark) {
            val light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(light, light)
        }

        extraW = intent.getFloatExtra("w", 0f)
        extraH = intent.getFloatExtra("h", 0f)

        val initialState = UsageRepo.load(this)
        latestState = initialState
        connectionExpanded = !initialState.configured || initialState.failed

        previewImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setOnClickListener {
                UsageRepo.toggleShowUsed(this@MainActivity)
                PaneWidget.redrawAll(applicationContext)
                rebuildDisplayCard()
                drawPreview()
            }
        }
        fitBadge = label(11f, pal.muted, bold = true).apply {
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }
        presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val previewFrame = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pal.background)
            setPadding(dp(12), dp(8), dp(12), dp(6))
            addView(
                LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(presetRow, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(fitBadge, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
                },
                LinearLayout.LayoutParams(-1, -2),
            )
            addView(
                FrameLayout(this@MainActivity).apply {
                    addView(previewImage, FrameLayout.LayoutParams(-1, dp(292), Gravity.CENTER))
                },
                LinearLayout.LayoutParams(-1, dp(298)).apply { topMargin = dp(6) },
            )
        }

        displayCard = cardContainer()
        providersCard = cardContainer()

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
        tokenField = field(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
            setText(conn.token)
        }
        status = label(12.5f, pal.muted).apply { gravity = Gravity.CENTER_VERTICAL }
        connectionSummary = label(12f, pal.muted)

        connectionBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (connectionExpanded) View.VISIBLE else View.GONE
            addView(label(12.5f, pal.secondary).apply { setText(R.string.connection_help) }, spaced(8))
            addView(label(11.5f, pal.secondary, bold = true).apply { setText(R.string.urls_label) }, spaced(12))
            addView(urlsField, spaced(6))
            addView(label(11.5f, pal.muted).apply { setText(R.string.urls_help) }, spaced(4))
            addView(label(11.5f, pal.secondary, bold = true).apply { setText(R.string.token_label) }, spaced(10))
            addView(tokenField, spaced(6))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(status, LinearLayout.LayoutParams(0, -2, 1f))
                addView(button(R.string.save, primary = true) { saveConnection() },
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
            }, spaced(12))
        }

        val connectionCard = cardContainer().apply {
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setOnClickListener {
                    connectionExpanded = !connectionExpanded
                    connectionBody.visibility = if (connectionExpanded) View.VISIBLE else View.GONE
                    updateConnectionSummary(latestState ?: UsageRepo.load(this@MainActivity))
                }
                addView(sectionTitle("Connection"), LinearLayout.LayoutParams(0, -2, 1f))
                addView(connectionSummary, LinearLayout.LayoutParams(-2, -2))
            })
            addView(connectionBody)
        }

        val pinSupported = getSystemService(AppWidgetManager::class.java).isRequestPinAppWidgetSupported
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(button(R.string.refresh, primary = false) { refresh() }, LinearLayout.LayoutParams(0, -2, 1f))
            if (pinSupported) {
                addView(button(R.string.add_widget, primary = false) { pinWidget() },
                    LinearLayout.LayoutParams(0, -2, 1.8f).apply { marginStart = dp(8) })
            }
        }

        val scrollContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(16))
            addView(actions, LinearLayout.LayoutParams(-1, -2))
            addView(displayCard, spaced(10))
            addView(providersCard, spaced(10))
            addView(connectionCard, spaced(10))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pal.background)
            addView(previewFrame, LinearLayout.LayoutParams(-1, -2))
            addView(ScrollView(this@MainActivity).apply { addView(scrollContent) }, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(root)

        previewImage.addOnLayoutChangeListener { _: View, l, t, r, b, ol, ot, or_, ob ->
            if (r - l != or_ - ol || b - t != ob - ot) drawPreview()
        }

        rebuildAll(initialState)
        if (conn.isConfigured) refresh()
    }

    private fun currentPreviewSize(): Pair<Float, Float> {
        if (extraW > 0f && extraH > 0f) return extraW to extraH
        val p = preset
        if (p.wDp != null && p.hDp != null) return p.wDp to p.hDp
        val placed = PaneWidget.currentWidgetSizeDp(this)
        if (placed != null) return placed.width.coerceAtLeast(150f) to placed.height.coerceAtLeast(90f)
        return 380f to 430f
    }

    private fun rebuildAll(state: UsageRepo.State) {
        latestState = state
        rebuildPresetRow()
        rebuildDisplayCard()
        rebuildProvidersCard()
        showState(state)
        drawPreview()
    }

    private fun updateConfig(transform: (WidgetConfig) -> WidgetConfig) {
        val next = transform(UsageRepo.widgetConfig(this))
        UsageRepo.saveWidgetConfig(this, next)
        val state = UsageRepo.load(this)
        latestState = state
        PaneWidget.redrawAll(applicationContext)
        rebuildDisplayCard()
        rebuildProvidersCard()
        drawPreview()
    }

    private fun rebuildPresetRow() {
        presetRow.removeAllViews()
        for (p in PreviewPreset.entries) {
            presetRow.addView(
                chip(p.label, active = preset == p) {
                    preset = p
                    rebuildPresetRow()
                    drawPreview()
                },
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(5) },
            )
        }
    }

    private fun rebuildDisplayCard() {
        val state = latestState ?: UsageRepo.load(this)
        val cfg = state.config
        val showUsed = UsageRepo.showUsed(this)

        displayCard.removeAllViews()
        displayCard.addView(sectionTitle("Estimate & display"))

        // Burn-rate span selector.
        displayCard.addView(label(11.5f, pal.secondary, bold = true).apply { text = "Forecast from" }, spaced(10))
        val spanRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (span in RateSpan.entries) {
            spanRow.addView(
                chip(span.label, active = cfg.rateSpan == span) {
                    updateConfig { it.copy(rateSpan = span) }
                },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = if (span != RateSpan.entries.last()) dp(4) else 0 },
            )
        }
        displayCard.addView(spanRow, spaced(6))

        val spanHelp = when (cfg.rateSpan) {
            RateSpan.SMART -> "Uses the last 3 days, 24 hours or 6 hours, depending on how far off the reset is. Goes quiet when an account is no longer in use."
            RateSpan.H6 -> "Your pace over the last 6 hours."
            RateSpan.H24 -> "Your pace over the last 24 hours."
            RateSpan.D3 -> "Your pace over the last 3 days."
            RateSpan.WINDOW -> "The average since each limit last reset."
        }
        displayCard.addView(label(11.5f, pal.muted).apply { text = spanHelp }, spaced(4))

        val meters = state.snapshot?.providers.orEmpty().flatMap { it.lines }.filterIsInstance<Progress>()
        if (cfg.rateSpan != RateSpan.WINDOW && meters.isNotEmpty() && meters.none { cfg.rateSpan.id in it.burnRates }) {
            displayCard.addView(label(11f, pal.chartBlue).apply {
                text = "Pane on the PC doesn't have enough history for this yet, so cards show (avg)."
            }, spaced(3))
        }

        // Columns selector.
        displayCard.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(label(11.5f, pal.secondary, bold = true).apply { text = "Columns" },
                LinearLayout.LayoutParams(0, -2, 1f))
            for (mode in GridMode.entries) {
                addView(
                    chip(mode.label, active = cfg.gridMode == mode) {
                        updateConfig { it.copy(gridMode = mode) }
                    },
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(4) },
                )
            }
        }, spaced(12))

        // Toggle row: used vs left, hide empty weekly capacity.
        displayCard.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(
                chip(if (showUsed) "Showing: % used" else "Showing: % left", active = showUsed) {
                    UsageRepo.toggleShowUsed(this@MainActivity)
                    PaneWidget.redrawAll(applicationContext)
                    rebuildDisplayCard()
                    drawPreview()
                },
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) },
            )
            addView(
                chip(if (cfg.hideEmptyCapacity) "Empty capacity: hidden" else "Empty capacity: shown",
                    active = cfg.hideEmptyCapacity) {
                    updateConfig { it.copy(hideEmptyCapacity = !it.hideEmptyCapacity) }
                },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
        }, spaced(10))
    }

    private fun rebuildProvidersCard() {
        val state = latestState ?: UsageRepo.load(this)
        val cfg = state.config
        val snap = state.snapshot
        val all = snap?.let { cfg.ordered(displayItems(it)) } ?: emptyList()

        providersCard.removeAllViews()
        providersCard.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(sectionTitle("Providers"), LinearLayout.LayoutParams(0, -2, 1f))
            if (cfg.providers.isNotEmpty() || cfg.order.isNotEmpty()) {
                addView(chip("Reset", active = false) {
                    updateConfig {
                        it.copy(order = emptyList(), providers = emptyMap())
                    }
                })
            }
        })
        providersCard.addView(label(11.5f, pal.muted).apply {
            text = "Tap a name to change it. Reorder, hide, or reshape each card. Last chip cycles width (Auto / Wide / Half) when using 2 columns."
        }, spaced(4))

        if (all.isEmpty()) {
            providersCard.addView(label(12.5f, pal.secondary).apply {
                text = if (state.configured) "Refresh to load providers." else "Connect to Pane to customize providers."
            }, spaced(10))
            return
        }

        val allIds = all.map { it.provider.id }
        for ((idx, item) in all.withIndex()) {
            val p = item.provider
            val layout = cfg.layoutFor(p.id)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(pal.surface, pal.border, 9f)
                setPadding(dp(10), dp(8), dp(10), dp(8))
            }

            // Title + summary + reorder buttons.
            val titleText = buildString {
                append(p.name)
                cfg.accountName(p)?.let { append(" · $it") } ?: item.number?.let { append(" $it") }
            }
            val top = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val info = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    contentDescription = "Rename $titleText"
                    setOnClickListener { editNickname(p, cfg) }
                    addView(label(13f, if (layout.detail == CardDetail.HIDDEN) pal.muted else pal.foreground, bold = true).apply {
                        text = titleText
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    addView(label(11f, if (p.status != "ok") pal.warning else pal.muted).apply {
                        text = if (layout.detail == CardDetail.HIDDEN) "Hidden" else providerSummary(p)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                }
                addView(info, LinearLayout.LayoutParams(0, -2, 1f))
                addView(miniArrow("↑", enabled = idx > 0) {
                    updateConfig { it.move(allIds, p.id, -1) }
                }, LinearLayout.LayoutParams(dp(34), dp(30)).apply { marginStart = dp(4) })
                addView(miniArrow("↓", enabled = idx < all.lastIndex) {
                    updateConfig { it.move(allIds, p.id, +1) }
                }, LinearLayout.LayoutParams(dp(34), dp(30)).apply { marginStart = dp(4) })
            }
            row.addView(top)

            // Detail chips + span toggle.
            val controls = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                for (d in CardDetail.entries) {
                    addView(
                        chip(d.label, active = layout.detail == d, compact = true) {
                            updateConfig { it.withProvider(p.id, layout.copy(detail = d)) }
                        },
                        LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(3) },
                    )
                }
                val nextSpan = when (layout.span) {
                    CardSpan.AUTO -> CardSpan.WIDE
                    CardSpan.WIDE -> CardSpan.HALF
                    CardSpan.HALF -> CardSpan.AUTO
                }
                val spanBtn = chip(
                    text = layout.span.label,
                    active = layout.span != CardSpan.AUTO,
                    compact = true,
                    accent = pal.chartBlue,
                ) {
                    updateConfig { it.withProvider(p.id, layout.copy(span = nextSpan)) }
                }
                spanBtn.isEnabled = layout.detail != CardDetail.HIDDEN
                spanBtn.alpha = if (spanBtn.isEnabled) 1f else 0.4f
                addView(spanBtn, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(3) })
            }
            row.addView(controls, spaced(7))
            providersCard.addView(row, spaced(7))
        }
    }

    private fun editNickname(p: Provider, cfg: WidgetConfig) {
        val theme = if (isNightMode()) android.R.style.Theme_DeviceDefault_Dialog_Alert
            else android.R.style.Theme_DeviceDefault_Light_Dialog_Alert
        val builder = AlertDialog.Builder(this, theme)
        val input = EditText(builder.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            filters = arrayOf(InputFilter.LengthFilter(WidgetConfig.MAX_NICKNAME))
            hint = shortAccount(p.account) ?: "Name"
            setText(cfg.nicknames[p.id].orEmpty())
            setSelection(text.length)
        }
        val frame = FrameLayout(builder.context).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(input)
        }
        builder.setTitle("Name for ${p.name}")
            .setMessage("Shown next to the provider. Leave empty for the automatic name.")
            .setView(frame)
            .setPositiveButton(R.string.save) { _, _ ->
                updateConfig { it.withNickname(p.id, input.text.toString()) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun saveConnection() {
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
        PaneWidget.redrawAll(applicationContext)
        val state = UsageRepo.load(this)
        rebuildAll(state)
        when {
            conn.isConfigured -> refresh()
            conn.urls.isEmpty() && conn.token.isEmpty() -> showState(state)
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
                rebuildAll(UsageRepo.load(this))
            }
        }
    }

    private fun showState(state: UsageRepo.State) {
        when {
            !state.configured -> setStatus(getString(R.string.status_not_connected), pal.muted)
            state.failed -> setStatus(state.lastError!!, pal.destructive)
            state.snapshot != null -> {
                val via = state.endpoint?.let { Uri.parse(it).authority } ?: "?"
                val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(state.snapshot.fetchedAt))
                setStatus(getString(R.string.status_connected, via, time), pal.signal)
            }
            else -> setStatus(getString(R.string.status_checking), pal.muted)
        }
        updateConnectionSummary(state)
    }

    private fun updateConnectionSummary(state: UsageRepo.State) {
        val chevron = if (connectionExpanded) "▲" else "▼"
        val text = when {
            !state.configured -> "Setup needed $chevron"
            state.failed -> "Error $chevron"
            else -> "Connected $chevron"
        }
        connectionSummary.text = text
        connectionSummary.setTextColor(
            when {
                !state.configured || state.failed -> pal.warning
                else -> pal.signal
            }
        )
    }

    private fun setStatus(text: String, color: Int) {
        status.text = text
        status.setTextColor(color)
    }

    private fun pinWidget() {
        getSystemService(AppWidgetManager::class.java)
            .requestPinAppWidget(ComponentName(this, PaneWidget::class.java), null, null)
    }

    private fun drawPreview() {
        val state = latestState ?: UsageRepo.load(this)
        val dm = resources.displayMetrics
        val (w, h) = currentPreviewSize()
        val showUsed = UsageRepo.showUsed(this)
        val now = System.currentTimeMillis()
        previewImage.setImageBitmap(
            Renderer.render(w, h, dm.density, state, showUsed, isNightMode(), now, cornerDp = 16f)
        )
        val fit = Renderer.measure(w, h, dm.density, state, showUsed, now)
        if (!state.configured || state.snapshot == null) {
            fitBadge.text = "${w.roundToInt()}×${h.roundToInt()}"
            fitBadge.setTextColor(pal.muted)
            fitBadge.background = rounded(pal.track, null, 6f)
        } else if (fit.hiddenCount == 0) {
            fitBadge.text = "Fits · ${w.roundToInt()}×${h.roundToInt()}"
            fitBadge.setTextColor(pal.signal)
            fitBadge.background = rounded(pal.tint, null, 6f)
        } else {
            fitBadge.text = "Clips ${fit.hiddenCount} · ${w.roundToInt()}×${h.roundToInt()}"
            fitBadge.setTextColor(pal.warning)
            fitBadge.background = rounded(ColorUtils.blendARGB(pal.card, pal.warnFill, 0.22f), null, 6f)
        }
    }

    // ---- view helpers --------------------------------------------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    private fun spaced(topDp: Int) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(topDp) }

    private fun cardContainer() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(pal.card, pal.border, 12f)
        setPadding(dp(14), dp(12), dp(14), dp(14))
    }

    private fun sectionTitle(title: String) = label(11f, pal.muted, bold = true).apply {
        text = title
        isAllCaps = true
        letterSpacing = 0.08f
    }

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

    private fun chip(
        text: String, active: Boolean, compact: Boolean = false,
        accent: Int? = null, onClick: () -> Unit,
    ) = TextView(this).apply {
        this.text = text
        gravity = Gravity.CENTER
        maxLines = 1
        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 11f else 11.5f)
        typeface = Typeface.create(Typeface.DEFAULT, if (active) 700 else 500, false)
        val fg = when {
            active && accent != null -> accent
            active -> pal.ink
            else -> pal.secondary
        }
        val bg = when {
            active && accent != null -> ColorUtils.blendARGB(pal.card, accent, 0.22f)
            active -> pal.tint
            else -> pal.track
        }
        val border = if (active) (accent ?: pal.signal) else null
        setTextColor(fg)
        setPadding(dp(if (compact) 6 else 9), dp(if (compact) 5 else 6), dp(if (compact) 6 else 9), dp(if (compact) 5 else 6))
        val shape = rounded(bg, border, 7f)
        val ripple = ColorUtils.setAlphaComponent(pal.foreground, 35)
        background = RippleDrawable(ColorStateList.valueOf(ripple), shape, null)
        setOnClickListener { onClick() }
    }

    private fun miniArrow(glyph: String, enabled: Boolean, onClick: () -> Unit) = TextView(this).apply {
        text = glyph
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = Typeface.create(Typeface.DEFAULT, 700, false)
        setTextColor(if (enabled) pal.foreground else pal.muted)
        alpha = if (enabled) 1f else 0.35f
        isEnabled = enabled
        val shape = rounded(pal.track, pal.border, 7f)
        val ripple = ColorUtils.setAlphaComponent(pal.foreground, 35)
        background = RippleDrawable(ColorStateList.valueOf(ripple), shape, null)
        if (enabled) setOnClickListener { onClick() }
    }

    private fun field(type: Int) = EditText(this).apply {
        inputType = type
        typeface = Typeface.MONOSPACE
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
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
        minHeight = dp(42)
        minimumHeight = dp(42)
        setPadding(dp(14), 0, dp(14), 0)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        setTextColor(if (primary) pal.ink else pal.foreground)
        val shape: Drawable = if (primary) rounded(pal.tint, null, 10f) else rounded(pal.card, pal.border, 10f)
        val ripple = ColorUtils.setAlphaComponent(pal.foreground, 40)
        background = RippleDrawable(ColorStateList.valueOf(ripple), shape, null)
        setOnClickListener { onClick() }
    }
}
