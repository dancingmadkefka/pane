package io.github.dancingmadkefka.panewidget

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.PathParser
import java.text.DateFormat
import java.util.Date
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Draws the widget panel into a bitmap. Safe to call from several threads at once. */
object Renderer {
    /** Height of the top bar in dp; the refresh tap target in widget.xml matches it. */
    const val TOP_DP = 36f

    /** Renders the panel; [cornerDp] rounds the outer corners to match the launcher's widgets. */
    fun render(
        widthDp: Float, heightDp: Float, density: Float,
        state: UsageRepo.State, showUsed: Boolean, dark: Boolean, nowMs: Long,
        cornerDp: Float = 0f,
    ): Bitmap {
        val pal = if (dark) Palette.DARK else Palette.LIGHT
        val bmp = Panel(density, pal, showUsed, nowMs).draw(widthDp, heightDp, state)
        if (cornerDp <= 0f) return bmp
        // Paint the panel through an anti-aliased rounded rectangle; the corners stay transparent.
        val r = cornerDp * density
        val out = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
        Canvas(out).drawRoundRect(RectF(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat()), r, r, paint)
        bmp.recycle()
        return out
    }
}

private const val PAD = 8f
private const val GAP = 7f
private const val HEAD = 27f
private const val BODY_TOP = 3f
private const val BODY_BOTTOM = 5f
private const val ROW = 20f

private val REGULAR = Typeface.create(Typeface.DEFAULT, 400, false)
private val MEDIUM = Typeface.create(Typeface.DEFAULT, 500, false)
private val SEMIBOLD = Typeface.create(Typeface.DEFAULT, 600, false)
private val BOLD = Typeface.create(Typeface.DEFAULT, 700, false)

/** Parsed provider icon paths, built once; draws copy them, so sharing across threads is safe. */
private val ICON_PATHS: Map<String, List<Pair<Path, Int?>>> by lazy {
    PROVIDER_ICONS.mapValues { (_, spec) ->
        spec.paths.mapNotNull { ip ->
            runCatching { PathParser.createPathFromPathData(ip.d) }.getOrNull()?.let { it to ip.color }
        }
    }
}

/**
 * One render pass. Holds the settings that every drawing helper needs, so nothing about a
 * render is shared between threads.
 */
private class Panel(
    /** Display density: the canvas is scaled to dp, text paints carry px sizes. */
    private val d: Float,
    private val pal: Palette,
    private val showUsed: Boolean,
    private val now: Long,
) {
    private class Mode(val full: Boolean, val cols: Int, val showText: Boolean, val rows: Boolean = false)

    private class Placed(val item: DisplayItem, val col: Int, val y: Float, val h: Float, val colW: Float)

    private fun text(size: Float, face: Typeface, color: Int) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size * d
        typeface = face
        this.color = color
        fontFeatureSettings = "tnum"
    }

    private fun fill(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.FILL }

    private fun stroke(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f; this.color = color }

    fun draw(w: Float, h: Float, state: UsageRepo.State): Bitmap {
        val bmp = Bitmap.createBitmap((w * d).roundToInt().coerceAtLeast(1), (h * d).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val cv = Canvas(bmp)
        cv.scale(d, d) // draw in dp from here on; text sizes are pre-multiplied, so undo for text
        cv.drawRect(0f, 0f, w, h, fill(pal.background))

        val snap = state.snapshot?.takeIf { state.configured }
        val items = snap?.let { displayItems(it) } ?: emptyList()
        drawTopBar(cv, w, state, items)

        val areaTop = Renderer.TOP_DP + PAD
        val areaH = h - areaTop - PAD
        if (!state.configured) {
            drawSetupPrompt(cv, PAD, areaTop, w - 2 * PAD, areaH)
            return bmp
        }
        if (snap == null) {
            val msg = state.lastError ?: "Waiting for Pane…"
            drawText(cv, msg, PAD + 4, areaTop + 18, text(13f, MEDIUM, pal.secondary), w - 2 * PAD)
            return bmp
        }
        if (items.isEmpty()) {
            drawText(cv, "No providers signed in", PAD + 4, areaTop + 18, text(13f, MEDIUM, pal.secondary), w - 2 * PAD)
            return bmp
        }

        // Densest layout last: the first one whose content fits the widget wins.
        val modes = buildList {
            add(Mode(true, 1, true))
            if (w >= 300) add(Mode(true, 2, true))
            add(Mode(false, 1, true))
            if (w >= 300) add(Mode(false, 2, true))
            add(Mode(false, 1, false))
            if (w >= 300) add(Mode(false, 2, false))
            add(Mode(false, 1, false, rows = true))
        }
        var chosen = modes.last()
        for (m in modes) {
            val need = if (m.rows) rowsHeight(items.size) else pack(items, m, w).second
            if (need <= areaH) { chosen = m; break }
        }
        if (chosen.rows) {
            drawRows(cv, items, PAD, areaTop, w - 2 * PAD, areaH)
            return bmp
        }
        val (placed, _) = pack(items, chosen, w)
        var hidden = 0
        cv.save()
        cv.clipRect(0f, areaTop, w, h - PAD + 0.5f)
        for (pl in placed) {
            if (pl.y + pl.h > areaH + 0.5f) { hidden++; continue }
            drawCard(cv, pl.item, PAD + pl.col * (pl.colW + GAP), areaTop + pl.y, pl.colW, chosen)
        }
        cv.restore()
        if (hidden > 0) {
            val t = text(10.5f, SEMIBOLD, pal.muted)
            val label = "+$hidden more"
            cv.drawText(label, w - PAD - t.measureText(label) / d - 2, h - 3f, t.scaled())
        }
        return bmp
    }

    /** Masonry: each card drops into the shortest column. */
    private fun pack(items: List<DisplayItem>, m: Mode, w: Float): Pair<List<Placed>, Float> {
        val colW = (w - 2 * PAD - (m.cols - 1) * GAP) / m.cols
        val heights = FloatArray(m.cols)
        val out = ArrayList<Placed>()
        for (it in items) {
            val ch = cardHeight(it.provider, m)
            var col = 0
            for (c in 1 until m.cols) if (heights[c] < heights[col] - 0.5f) col = c
            out += Placed(it, col, heights[col], ch, colW)
            heights[col] += ch + GAP
        }
        return out to ((heights.maxOrNull() ?: 0f) - GAP).coerceAtLeast(0f)
    }

    private fun visibleLines(p: Provider, m: Mode): List<Line> {
        if (m.showText || p.lines.none { it is Progress }) {
            // Balance-only providers keep their first value even when text rows are trimmed.
            return if (m.showText) p.lines else p.lines.take(1)
        }
        return p.lines.filter { it is Progress }
    }

    private fun cardHeight(p: Provider, m: Mode): Float {
        var h = HEAD + 1 + BODY_TOP + BODY_BOTTOM
        if (p.status != "ok") h += 21f
        for (l in visibleLines(p, m)) h += lineHeight(l, m)
        if (p.status == "ok" && visibleLines(p, m).isEmpty()) h -= BODY_TOP + BODY_BOTTOM + 1
        return h
    }

    private fun lineHeight(l: Line, m: Mode): Float = when (l) {
        is Progress -> if (!m.full) 20f else if (pace(l, now).note.isEmpty() && resetText(l, now, false).isEmpty()) 30f else 42f
        is TextLine -> if (m.full) 22f else 18f
    }

    // ---- top bar -------------------------------------------------------

    private fun drawTopBar(cv: Canvas, w: Float, state: UsageRepo.State, items: List<DisplayItem>) {
        val top = Renderer.TOP_DP
        cv.drawRect(0f, 0f, w, top, fill(pal.surface))
        cv.drawRect(0f, top - 1, w, top, fill(pal.border))
        val brand = text(16f, BOLD, pal.foreground).apply { letterSpacing = -0.03f }
        // Logo glyph: two stacked panes in the signal colour.
        val lx = PAD + 4
        val ly = top / 2
        cv.drawRoundRect(RectF(lx, ly - 7, lx + 6, ly + 7), 1.6f, 1.6f, fill(pal.signal))
        cv.drawRoundRect(RectF(lx + 8, ly - 7, lx + 14, ly + 1), 1.6f, 1.6f, fill(pal.chartBlue))
        cv.drawRoundRect(RectF(lx + 8, ly + 3, lx + 14, ly + 7), 1.6f, 1.6f, fill(pal.muted))
        cv.drawText("Pane", lx + 20, ly + 5.5f, brand.scaled())

        // Status: dot + text, right aligned, refresh glyph at the far right.
        val failed = state.configured && state.failed
        val stale = items.any { it.provider.stale || it.provider.status != "ok" }
        val dotColor = when {
            !state.configured -> pal.muted
            failed -> pal.destructive
            stale -> pal.warning
            else -> pal.signal
        }
        val time = state.snapshot?.takeIf { state.configured }
            ?.let { DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(it.fetchedAt)) }
        val label = when {
            !state.configured -> "Not connected"
            failed && time != null -> "${state.lastError} · $time"
            failed -> state.lastError!!
            time != null -> time
            else -> "Connecting…"
        }
        val st = text(11.5f, MEDIUM, if (failed) pal.warning else pal.muted)
        val gx = w - PAD - 12
        if (state.configured) drawRefresh(cv, gx, ly)
        val maxText = w - (lx + 70) - 32
        val shown = TextUtils.ellipsize(label, st, maxText * d, TextUtils.TruncateAt.END).toString()
        val tw = st.measureText(shown) / d
        val tx = gx - 13 - tw
        cv.drawText(shown, tx, ly + 4, st.scaled())
        cv.drawCircle(tx - 7, ly, 3f, fill(dotColor))
    }

    private fun drawRefresh(cv: Canvas, cx: Float, cy: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 1.6f; color = pal.secondary; strokeCap = Paint.Cap.ROUND
        }
        val r = 5.5f
        cv.drawArc(RectF(cx - r, cy - r, cx + r, cy + r), -60f, 290f, false, p)
        // Arrow head at the arc's start.
        val a = Math.toRadians(-60.0)
        val ex = cx + r * Math.cos(a).toFloat()
        val ey = cy + r * Math.sin(a).toFloat()
        val head = Path().apply {
            moveTo(ex + 2.8f, ey - 1.4f); lineTo(ex, ey); lineTo(ex - 0.6f, ey - 3.2f)
        }
        cv.drawPath(head, p)
    }

    // ---- not configured ------------------------------------------------

    private fun drawSetupPrompt(cv: Canvas, x: Float, y: Float, w: Float, maxH: Float) {
        val inner = w - 24
        val title = text(13.5f, SEMIBOLD, pal.foreground)
        val body = text(12f, REGULAR, pal.secondary)
        val titleH = 18f
        val bodyLines = ((maxH - 12 - titleH - 6 - 12) / 16f).toInt()
        val layout = if (bodyLines > 0) {
            val s = "Copy the address and token from Pane → Settings → Share usage on local network."
            StaticLayout.Builder.obtain(s, 0, s.length, body, (inner * d).roundToInt().coerceAtLeast(1))
                .setMaxLines(bodyLines)
                .setEllipsize(TextUtils.TruncateAt.END)
                .build()
        } else null
        val bodyH = layout?.let { it.height / d + 6 } ?: 0f
        val h = min(maxH, 12 + titleH + bodyH + 12)
        cv.drawRoundRect(RectF(x, y, x + w, y + h), 12f, 12f, fill(pal.card))
        cv.drawRoundRect(RectF(x + 0.5f, y + 0.5f, x + w - 0.5f, y + h - 0.5f), 11.5f, 11.5f, stroke(pal.border))
        drawText(cv, "Open Pane to connect", x + 12, y + 12 + 13.5f, title, inner)
        if (layout != null) {
            cv.save()
            cv.translate(x + 12, y + 12 + titleH + 6)
            cv.scale(1 / d, 1 / d) // StaticLayout works in px
            layout.draw(cv)
            cv.restore()
        }
    }

    // ---- cards ---------------------------------------------------------

    private fun drawCard(cv: Canvas, item: DisplayItem, x: Float, y: Float, colW: Float, m: Mode) {
        val p = item.provider
        val h = cardHeight(p, m)
        val r = RectF(x, y, x + colW, y + h)
        cv.drawRoundRect(r, 12f, 12f, fill(pal.card))
        cv.drawRoundRect(RectF(x + 0.5f, y + 0.5f, x + colW - 0.5f, y + h - 0.5f), 11.5f, 11.5f, stroke(pal.border))

        // Header: icon, NAME, account, plan chip.
        val ix = x + 11
        val iy = y + HEAD / 2
        drawIcon(cv, p.family, ix, iy - 7, 14f, iconColor(p.family))
        val nameColor = if (p.status != "ok") pal.warning else pal.foreground
        val name = text(12f, BOLD, nameColor).apply { letterSpacing = 0.06f }
        val acct = text(11f, REGULAR, pal.muted)
        val plan = text(9.5f, SEMIBOLD, pal.muted).apply { letterSpacing = 0.02f }
        var right = x + colW - 10
        val nx = ix + 20
        val title = p.name.uppercase()
        val needName = name.measureText(title) / d
        p.plan?.let { pl ->
            val pt = pl.uppercase()
            val maxChip = min(colW * 0.36f, right - nx - needName - 6)
            if (maxChip < 30) return@let
            val txt = TextUtils.ellipsize(pt, plan, (maxChip - 10) * d, TextUtils.TruncateAt.END).toString()
            if (txt.isEmpty()) return@let
            val tw = plan.measureText(txt) / d
            val cr = RectF(right - tw - 10, iy - 7.5f, right, iy + 7.5f)
            cv.drawRoundRect(cr, 4.5f, 4.5f, fill(pal.track))
            cv.drawText(txt, cr.left + 5, iy + 3.4f, plan.scaled())
            right = cr.left - 6
        }
        val avail = right - nx
        val titleW = min(needName, avail)
        drawText(cv, title, nx, iy + 4.2f, name, avail)
        val suffix = buildString {
            if (item.number != null) append(" ${item.number}")
            if (p.account != null) append(" · ${p.account}")
        }
        if (suffix.isNotEmpty() && avail - titleW > 14) {
            drawText(cv, suffix, nx + titleW + 1, iy + 4.2f, acct, avail - titleW - 1)
        }

        var cy = y + HEAD
        val lines = visibleLines(p, m)
        if (lines.isEmpty() && p.status == "ok") return
        cv.drawRect(x + 1, cy, x + colW - 1, cy + 1, fill(pal.track))
        cy += 1 + BODY_TOP
        val ox = x + 12
        val iw = colW - 24
        if (p.status != "ok") {
            drawText(cv, statusLabel(p.status), ox, cy + 14, text(12f, MEDIUM, pal.warning), iw)
            cy += 21
        }
        for (l in lines) {
            when (l) {
                is Progress -> if (m.full) drawProgressFull(cv, l, ox, cy, iw, p.stale) else drawProgressCompact(cv, l, ox, cy, iw, p.stale)
                is TextLine -> drawTextLine(cv, l, ox, cy, iw, m.full)
            }
            cy += lineHeight(l, m)
        }
    }

    private fun iconColor(family: String): Int? = when (family) {
        "claude" -> Color.parseColor("#d77552")
        "antigravity" -> pal.chartBlue
        "codex" -> pal.ink
        else -> null
    }

    private fun drawIcon(cv: Canvas, family: String, x: Float, y: Float, size: Float, tint: Int?) {
        val spec = PROVIDER_ICONS[family]
        val paths = ICON_PATHS[family]
        if (spec == null || paths == null) {
            // Letter tile for providers without an icon (DeepSeek and friends).
            cv.drawRoundRect(RectF(x, y, x + size, y + size), 3.5f, 3.5f, fill(pal.track))
            val t = text(9.5f, BOLD, pal.secondary)
            val ch = family.take(1).uppercase()
            cv.drawText(ch, x + size / 2 - t.measureText(ch) / d / 2, y + size / 2 + 3.4f, t.scaled())
            return
        }
        val scale = size / max(spec.w, spec.h)
        val mx = Matrix().apply { setScale(scale, scale); postTranslate(x + (size - spec.w * scale) / 2, y + (size - spec.h * scale) / 2) }
        for ((path, color) in paths) {
            val pp = Path(path).apply { transform(mx) }
            cv.drawPath(pp, fill(tint ?: color ?: pal.secondary))
        }
    }

    private fun levelColor(used: Double): Int? = when (level(used)) {
        Level.CRITICAL -> pal.destructive
        Level.WARNING -> pal.warning
        Level.NORMAL -> null
    }

    private fun fillColor(used: Double): Int = when (level(used)) {
        Level.CRITICAL -> pal.destructive
        Level.WARNING -> pal.warnFill
        Level.NORMAL -> pal.signal
    }

    private fun drawBar(cv: Canvas, l: Progress, x: Float, cy: Float, w: Float, stale: Boolean, tick: Double?) {
        val used = l.usedPct
        val shown = if (showUsed) used else 100 - used
        val alpha = if (stale) 140 else 255
        val track = if (used >= 99.5) ColorUtils.blendARGB(pal.card, pal.destructive, 0.19f) else pal.track
        val h = 5f
        cv.drawRoundRect(RectF(x, cy - h / 2, x + w, cy + h / 2), h / 2, h / 2, fill(track).apply { this.alpha = alpha })
        val fw = (w * shown / 100).toFloat()
        if (fw > 0.5f) {
            cv.drawRoundRect(RectF(x, cy - h / 2, x + max(fw, h), cy + h / 2), h / 2, h / 2,
                fill(fillColor(used)).apply { this.alpha = alpha })
        }
        if (tick != null && tick > 1 && tick < 99) {
            val tx = x + (w * (if (showUsed) tick else 100 - tick) / 100).toFloat()
            cv.drawRect(tx - 0.75f, cy - 4.5f, tx + 0.75f, cy + 4.5f, fill(ColorUtils.setAlphaComponent(pal.foreground, 178)))
        }
    }

    private fun drawProgressFull(cv: Canvas, l: Progress, x: Float, y: Float, w: Float, stale: Boolean) {
        val pc = pace(l, now)
        val head = text(12.5f, BOLD, levelColor(l.usedPct) ?: pal.foreground)
        val hl = "${shownPct(l, showUsed)}% ${if (showUsed) "used" else "left"}"
        val hw = head.measureText(hl) / d
        drawText(cv, lineLabel(l), x, y + 14, text(12f, MEDIUM, pal.secondary), w - hw - 8)
        cv.drawText(hl, x + w - hw, y + 14, head.scaled())
        drawBar(cv, l, x, y + 22.5f, w, stale, pc.tick)
        val reset = resetText(l, now, false)
        if (pc.note.isNotEmpty() || reset.isNotEmpty()) {
            val rt = text(11f, REGULAR, pal.muted)
            val rw = rt.measureText(reset) / d
            if (reset.isNotEmpty()) cv.drawText(reset, x + w - rw, y + 37, rt.scaled())
            if (pc.note.isNotEmpty()) {
                val nt = text(11f, MEDIUM, if (pc.danger) pal.destructive else pal.warning)
                drawText(cv, pc.note, x, y + 37, nt, w - rw - 8)
            }
        }
    }

    private fun drawProgressCompact(cv: Canvas, l: Progress, x: Float, y: Float, w: Float, stale: Boolean) {
        val pc = pace(l, now)
        val base = y + 14
        val lt = text(11.5f, MEDIUM, pal.secondary)
        val pct = "${shownPct(l, showUsed)}%"
        val vt = text(12f, BOLD, levelColor(l.usedPct) ?: pal.foreground)
        val showReset = w >= 230
        val resetW = if (showReset) 46f else 0f
        val valueW = 34f
        val label = lineLabel(l)
        val labelW = min(max(lt.measureText(label) / d + 8, w * 0.32f), w - valueW - resetW - 4 - 36)
        drawText(cv, label, x, base, lt, labelW - 6)
        val barX = x + labelW
        val barW = w - labelW - valueW - resetW - 4
        drawBar(cv, l, barX, y + 10, barW, stale, pc.tick)
        val pw = vt.measureText(pct) / d
        cv.drawText(pct, barX + barW + 4 + valueW - pw, base, vt.scaled())
        if (showReset) {
            val r = if (pc.danger && pc.note.startsWith("🔥")) "🔥" else resetText(l, now, true)
            val rt = text(10.5f, REGULAR, if (pc.danger) pal.destructive else pal.muted)
            val rw = rt.measureText(r) / d
            cv.drawText(r, x + w - rw, base, rt.scaled())
        }
    }

    private fun drawTextLine(cv: Canvas, l: TextLine, x: Float, y: Float, w: Float, full: Boolean) {
        val base = y + if (full) 15f else 13f
        val vt = text(if (full) 12f else 11.5f, SEMIBOLD, if (l.value == "Inactive") pal.muted else pal.foreground)
        val vw = min(vt.measureText(l.value) / d, w * 0.62f)
        drawText(cv, l.value, x + w - vw, base, vt, vw + 0.5f)
        drawText(cv, lineLabel(l), x, base, text(if (full) 12f else 11.5f, MEDIUM, pal.secondary), w - vw - 8)
    }

    // ---- rows mode: one line per provider for short widgets ------------

    private fun rowsHeight(n: Int) = 6f + n * ROW

    private fun drawRows(cv: Canvas, items: List<DisplayItem>, x: Float, y: Float, w: Float, maxH: Float) {
        val fit = ((maxH - 6f) / ROW).toInt().coerceAtLeast(1)
        val shown = if (items.size > fit) items.take(fit - 1) else items
        val h = rowsHeight(shown.size + if (items.size > fit) 1 else 0)
        cv.drawRoundRect(RectF(x, y, x + w, y + h), 12f, 12f, fill(pal.card))
        cv.drawRoundRect(RectF(x + 0.5f, y + 0.5f, x + w - 0.5f, y + h - 0.5f), 11.5f, 11.5f, stroke(pal.border))
        val nameT = text(11f, BOLD, pal.foreground).apply { letterSpacing = 0.05f }
        val numT = text(10.5f, REGULAR, pal.muted)
        val nameW = min(118f, w * 0.34f)
        val meters = if (w >= 260) 2 else 1
        val meterArea = w - 12 - 20 - nameW - 8
        val slot = meterArea / meters
        var ry = y + 3f
        for ((i, it) in shown.withIndex()) {
            val p = it.provider
            if (i > 0) cv.drawRect(x + 10, ry, x + w - 10, ry + 1, fill(pal.track))
            val cy = ry + ROW / 2
            drawIcon(cv, p.family, x + 11, cy - 6.5f, 13f, iconColor(p.family))
            val title = p.name.uppercase()
            val tw = min(nameT.measureText(title) / d, nameW)
            val nc = if (p.status != "ok") text(11f, BOLD, pal.warning).apply { letterSpacing = 0.05f } else nameT
            drawText(cv, title, x + 30, cy + 3.8f, nc, nameW)
            if (it.number != null) drawText(cv, " ${it.number}", x + 30 + tw, cy + 3.8f, numT, 14f)
            val mx = x + 30 + nameW + 8
            val progress = p.lines.filterIsInstance<Progress>()
            if (p.status != "ok") {
                drawText(cv, "Unavailable", mx, cy + 3.8f, text(11f, MEDIUM, pal.warning), meterArea)
            } else if (progress.isEmpty()) {
                val v = p.lines.filterIsInstance<TextLine>().firstOrNull()?.value ?: ""
                val vt = text(11.5f, SEMIBOLD, pal.foreground)
                val vw = min(vt.measureText(v) / d, meterArea)
                drawText(cv, v, x + w - 12 - vw, cy + 3.8f, vt, vw + 0.5f)
            } else {
                for ((k, l) in progress.take(meters).withIndex()) {
                    val sx = mx + k * slot
                    val pct = "${shownPct(l, showUsed)}%"
                    val vt = text(11.5f, BOLD, levelColor(l.usedPct) ?: pal.foreground)
                    val pw = vt.measureText(pct) / d
                    val barW = slot - 34 - 8
                    drawBar(cv, l, sx, cy, barW, p.stale, pace(l, now).tick)
                    cv.drawText(pct, sx + slot - 8 - pw, cy + 4f, vt.scaled())
                }
            }
            ry += ROW
        }
        if (items.size > fit) {
            val t = text(10.5f, SEMIBOLD, pal.muted)
            drawText(cv, "+${items.size - shown.size} more", x + 30, ry + ROW / 2 + 3.6f, t, w - 40)
        }
    }

    // ---- text helpers --------------------------------------------------

    /** Text paints carry px sizes; the canvas is scaled to dp, so draw with a /d copy. */
    private fun TextPaint.scaled(): TextPaint = TextPaint(this).also { it.textSize = this.textSize / d }

    private fun drawText(cv: Canvas, s: String, x: Float, baseline: Float, p: TextPaint, maxW: Float) {
        if (maxW <= 4) return
        val t = TextUtils.ellipsize(s, p, maxW * d, TextUtils.TruncateAt.END).toString()
        cv.drawText(t, x, baseline, p.scaled())
    }
}
