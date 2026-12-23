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

/** Layout fit summary so the customization screen can tell the user if cards fit. */
data class FitInfo(val visibleCount: Int, val hiddenCount: Int, val contentDp: Float, val areaDp: Float)

/** Draws the widget panel into a bitmap. Safe to call from several threads at once. */
object Renderer {
    /** Height of the top bar in dp; the refresh/open tap targets in widget.xml match it. */
    const val TOP_DP = 36f

    /** Renders the panel; [cornerDp] rounds the outer corners to match the launcher's widgets. */
    fun render(
        widthDp: Float, heightDp: Float, density: Float,
        state: UsageRepo.State, showUsed: Boolean, dark: Boolean, nowMs: Long,
        cornerDp: Float = 0f,
    ): Bitmap {
        val pal = if (dark) Palette.DARK else Palette.LIGHT
        val bmp = Panel(density, pal, showUsed, nowMs, state.config)
            .draw(widthDp, heightDp, state)
        if (cornerDp <= 0f) return bmp
        val r = cornerDp * density
        val out = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
        Canvas(out).drawRoundRect(RectF(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat()), r, r, paint)
        bmp.recycle()
        return out
    }

    /** Measures how the current config fits into [widthDp] x [heightDp]. */
    fun measure(
        widthDp: Float, heightDp: Float, density: Float,
        state: UsageRepo.State, showUsed: Boolean, nowMs: Long,
    ): FitInfo {
        val panel = Panel(density, Palette.DARK, showUsed, nowMs, state.config)
        return panel.measure(widthDp, heightDp, state)
    }
}

private const val PAD = 8f
private const val GAP = 7f
private const val HEAD_FULL = 27f
private const val HEAD_COMPACT = 23f
private const val BODY_TOP = 3f
private const val BODY_BOTTOM = 6f
private const val CARD_RADIUS = 12f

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

private class LabeledLine(val line: Line, val displayLabel: String)

private class Placed(val item: DisplayItem, val detail: CardDetail, val x: Float, val y: Float, val w: Float, val h: Float)

private class Panel(
    private val d: Float,
    private val pal: Palette,
    private val showUsed: Boolean,
    private val now: Long,
    private val cfg: WidgetConfig,
) {
    private fun text(size: Float, face: Typeface, color: Int) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size * d
        typeface = face
        this.color = color
        fontFeatureSettings = "tnum"
    }

    private fun fill(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.FILL
    }

    private fun stroke(color: Int, width: Float = 1f) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = width
        this.color = color
    }

    private fun columnCount(w: Float): Int = when (cfg.gridMode) {
        GridMode.ONE -> 1
        GridMode.TWO -> if (w >= 260f) 2 else 1
        GridMode.AUTO -> if (w >= 300f) 2 else 1
    }

    fun measure(w: Float, h: Float, state: UsageRepo.State): FitInfo {
        val snap = state.snapshot?.takeIf { state.configured }
        val all = snap?.let { displayItems(it) } ?: emptyList()
        val items = cfg.visible(all)
        val areaH = (h - Renderer.TOP_DP - PAD - PAD).coerceAtLeast(1f)
        val (placed, totalH) = packFitting(items, w, areaH)
        val hidden = placed.count { it.y + it.h > areaH + 0.5f }
        return FitInfo(placed.size - hidden, hidden, totalH, areaH)
    }

    fun draw(w: Float, h: Float, state: UsageRepo.State): Bitmap {
        val bmp = Bitmap.createBitmap(
            (w * d).roundToInt().coerceAtLeast(1),
            (h * d).roundToInt().coerceAtLeast(1),
            Bitmap.Config.ARGB_8888,
        )
        val cv = Canvas(bmp)
        cv.scale(d, d)
        cv.drawRect(0f, 0f, w, h, fill(pal.background))

        val snap = state.snapshot?.takeIf { state.configured }
        val all = snap?.let { displayItems(it) } ?: emptyList()
        val items = cfg.visible(all)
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
        if (all.isEmpty()) {
            drawText(cv, "No providers signed in", PAD + 4, areaTop + 18, text(13f, MEDIUM, pal.secondary), w - 2 * PAD)
            return bmp
        }
        if (items.isEmpty()) {
            drawEmptyHiddenPrompt(cv, PAD, areaTop, w - 2 * PAD, areaH)
            return bmp
        }

        val (placed, _) = packFitting(items, w, areaH)
        var hidden = 0
        cv.save()
        cv.clipRect(0f, areaTop, w, h - PAD + 0.5f)
        for (pl in placed) {
            if (pl.y + pl.h > areaH + 0.5f) {
                hidden++
                continue
            }
            when (pl.detail) {
                CardDetail.FULL -> drawCardFull(cv, pl.item, pl.x, areaTop + pl.y, pl.w, pl.h)
                CardDetail.COMPACT -> drawCardCompact(cv, pl.item, pl.x, areaTop + pl.y, pl.w, pl.h)
                CardDetail.MINIMAL -> drawCardMinimal(cv, pl.item, pl.x, areaTop + pl.y, pl.w, pl.h)
                CardDetail.HIDDEN -> {}
            }
        }
        cv.restore()
        if (hidden > 0) {
            val pillT = text(10f, SEMIBOLD, pal.secondary)
            val label = "+$hidden hidden · tap Pane"
            val lw = pillT.measureText(label) / d
            val pw = lw + 12f
            val ph = 16f
            val px = w - PAD - pw
            val py = h - PAD - ph + 2f
            cv.drawRoundRect(RectF(px, py, px + pw, py + ph), ph / 2, ph / 2, fill(pal.surface))
            cv.drawRoundRect(RectF(px, py, px + pw, py + ph), ph / 2, ph / 2, stroke(pal.border))
            cv.drawText(label, px + 6f, py + 11.4f, pillT.scaled())
        }
        return bmp
    }

    /**
     * Tries the user's requested detail first. If cards overflow and some cards have no explicit
     * override, steps only those uncustomized cards down (FULL → COMPACT → MINIMAL) so small
     * widgets stay useful instead of leaving empty columns.
     */
    private fun packFitting(items: List<DisplayItem>, w: Float, areaH: Float): Pair<List<Placed>, Float> {
        val base = pack(items, w, null)
        if (base.second <= areaH + 0.5f) return base
        val hasUncustomized = items.any { it.provider.id !in cfg.providers }
        if (!hasUncustomized) return base
        val compact = pack(items, w, CardDetail.COMPACT)
        if (compact.second <= areaH + 0.5f) return compact
        val minimal = pack(items, w, CardDetail.MINIMAL)
        return when {
            minimal.second <= areaH + 0.5f -> minimal
            minimal.first.count { it.y + it.h <= areaH + 0.5f } >
                compact.first.count { it.y + it.h <= areaH + 0.5f } -> minimal
            else -> compact
        }
    }

    /** Masonry packer that respects each provider's detail level and column span. */
    private fun pack(
        items: List<DisplayItem>,
        w: Float,
        defaultFallback: CardDetail?,
    ): Pair<List<Placed>, Float> {
        val cols = columnCount(w)
        val fullW = w - 2 * PAD
        val colW = (fullW - (cols - 1) * GAP) / cols
        val heights = FloatArray(cols)
        val out = ArrayList<Placed>(items.size)
        for (it in items) {
            val layout = cfg.layoutFor(it.provider.id)
            val detail = if (defaultFallback != null && it.provider.id !in cfg.providers) {
                defaultFallback
            } else {
                layout.detail
            }
            val isWide = cols == 1 || layout.span == CardSpan.WIDE
            if (isWide) {
                val y = heights.maxOrNull() ?: 0f
                val h = cardHeight(it.provider, detail, fullW)
                out += Placed(it, detail, PAD, y, fullW, h)
                for (c in 0 until cols) heights[c] = y + h + GAP
            } else {
                var col = 0
                for (c in 1 until cols) if (heights[c] < heights[col] - 0.5f) col = c
                val y = heights[col]
                val h = cardHeight(it.provider, detail, colW)
                out += Placed(it, detail, PAD + col * (colW + GAP), y, colW, h)
                heights[col] += h + GAP
            }
        }
        val total = ((heights.maxOrNull() ?: 0f) - GAP).coerceAtLeast(0f)
        return out to total
    }

    // ---- line prep & measurement ---------------------------------------

    private fun labeledLines(p: Provider, detail: CardDetail): List<LabeledLine> {
        val filtered = filterProviderLines(p.lines, cfg.hideEmptyCapacity)
        val all = filtered.zip(lineDisplayLabels(filtered)) { line, label -> LabeledLine(line, label) }
        return when (detail) {
            CardDetail.FULL -> all
            CardDetail.COMPACT -> if (all.any { it.line is Progress }) {
                all.filter { it.line is Progress }
            } else {
                all.take(1)
            }
            CardDetail.MINIMAL, CardDetail.HIDDEN -> emptyList()
        }
    }

    private fun cardHeight(p: Provider, detail: CardDetail, cardW: Float): Float = when (detail) {
        CardDetail.MINIMAL -> if (cardW >= 270f) 30f else 38f
        CardDetail.COMPACT -> {
            val lines = labeledLines(p, detail)
            var h = HEAD_COMPACT + 1f + BODY_TOP + BODY_BOTTOM - 1f
            if (p.status != "ok") h += 19f
            for (il in lines) h += if (il.line is Progress) 20f else 17f
            if (p.status == "ok" && lines.isEmpty()) h = HEAD_COMPACT
            h
        }
        CardDetail.FULL -> {
            val lines = labeledLines(p, detail)
            val innerW = cardW - 24f
            var h = HEAD_FULL + 1f + BODY_TOP + BODY_BOTTOM
            if (p.status != "ok") h += 20f
            for (il in lines) {
                h += when (val l = il.line) {
                    is Progress -> progressFullHeight(l, innerW)
                    is TextLine -> 21f
                }
            }
            if (p.status == "ok" && lines.isEmpty()) h = HEAD_FULL
            h
        }
        CardDetail.HIDDEN -> 0f
    }

    private fun estimateFor(l: Progress): Estimate = estimatePace(l, now, cfg.rateSpan)

    /** Picks single-row or wrapped sub-row so ETA text is never clipped to "Limit in 1...". */
    private class SubRow(val note: String, val reset: String, val wrapped: Boolean, val tone: PaceTone)

    private fun subRow(l: Progress, w: Float): SubRow {
        val est = estimateFor(l)
        val resetLong = resetText(l, now, false)
        val resetShort = resetText(l, now, true)
        if (est.note.isEmpty() && resetLong.isEmpty()) return SubRow("", "", false, est.tone)
        if (est.note.isEmpty()) {
            val r = if (w >= 190f) resetLong else resetShort
            return SubRow("", r, false, est.tone)
        }
        val nt = text(10.5f, MEDIUM, toneColor(est.tone))
        val rt = text(10.5f, REGULAR, pal.muted)
        if (resetLong.isEmpty()) {
            val fits = nt.measureText(est.note) / d <= w
            return SubRow(if (fits) est.note else est.shortNote, "", false, est.tone)
        }
        // Prefer readable full note + long reset on one line when spacious.
        val noteW = nt.measureText(est.note) / d
        val resetLongW = rt.measureText(resetLong) / d
        if (w >= 215f && noteW + resetLongW + 10f <= w) {
            return SubRow(est.note, resetLong, false, est.tone)
        }
        // Next try full note + compact reset ("6d 6h") — keeps the estimate intact.
        val resetShortW = rt.measureText(resetShort) / d
        if (noteW + resetShortW + 8f <= w) {
            return SubRow(est.note, resetShort, false, est.tone)
        }
        // Next try short note + compact reset ("🔥1d14h" + "6d 6h").
        val shortW = nt.measureText(est.shortNote) / d
        if (est.shortNote.isNotEmpty() && shortW + resetShortW + 8f <= w) {
            return SubRow(est.shortNote, resetShort, false, est.tone)
        }
        // Still tight: give the estimate its own full-width line instead of ellipsizing it.
        return SubRow(est.note, resetLong, true, est.tone)
    }

    private fun progressFullHeight(l: Progress, innerW: Float): Float {
        val sr = subRow(l, innerW)
        return when {
            sr.note.isEmpty() && sr.reset.isEmpty() -> 31f
            sr.wrapped -> 55f
            else -> 43f
        }
    }

    // ---- top bar -------------------------------------------------------

    private fun drawTopBar(cv: Canvas, w: Float, state: UsageRepo.State, items: List<DisplayItem>) {
        val top = Renderer.TOP_DP
        cv.drawRect(0f, 0f, w, top, fill(pal.surface))
        cv.drawRect(0f, top - 1, w, top, fill(pal.border))

        val lx = PAD + 4
        val ly = top / 2
        cv.drawRoundRect(RectF(lx, ly - 7, lx + 6, ly + 7), 1.6f, 1.6f, fill(pal.signal))
        cv.drawRoundRect(RectF(lx + 8, ly - 7, lx + 14, ly + 1), 1.6f, 1.6f, fill(pal.chartBlue))
        cv.drawRoundRect(RectF(lx + 8, ly + 3, lx + 14, ly + 7), 1.6f, 1.6f, fill(pal.muted))
        val brand = text(15.5f, BOLD, pal.foreground).apply { letterSpacing = -0.03f }
        cv.drawText("Pane", lx + 20, ly + 5.2f, brand.scaled())
        var leftEnd = lx + 20 + brand.measureText("Pane") / d + 8f

        // Subtle pill badges showing active estimate span & used/left mode.
        if (state.configured && w >= 285f) {
            leftEnd = drawBadge(cv, cfg.rateSpan.label.uppercase(), leftEnd, ly, pal.track, pal.secondary) + 4f
            if (w >= 330f) {
                leftEnd = drawBadge(
                    cv, if (showUsed) "USED" else "LEFT", leftEnd, ly,
                    if (showUsed) pal.tint else pal.track,
                    if (showUsed) pal.ink else pal.muted,
                ) + 4f
            }
        }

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
        val st = text(11f, MEDIUM, if (failed) pal.warning else pal.muted)
        val gx = w - PAD - 12
        if (state.configured) drawRefresh(cv, gx, ly)
        val maxText = gx - 23f - leftEnd
        if (maxText > 24f) {
            val shown = TextUtils.ellipsize(label, st, maxText * d, TextUtils.TruncateAt.END).toString()
            val tw = st.measureText(shown) / d
            val tx = gx - 13 - tw
            cv.drawText(shown, tx, ly + 3.8f, st.scaled())
            cv.drawCircle(tx - 6.5f, ly, 2.8f, fill(dotColor))
        }
    }

    private fun drawBadge(cv: Canvas, textStr: String, x: Float, cy: Float, bg: Int, fg: Int): Float {
        val p = text(8.5f, BOLD, fg).apply { letterSpacing = 0.04f }
        val tw = p.measureText(textStr) / d
        val bw = tw + 8f
        val bh = 14f
        cv.drawRoundRect(RectF(x, cy - bh / 2, x + bw, cy + bh / 2), 4f, 4f, fill(bg))
        cv.drawText(textStr, x + 4f, cy + 3f, p.scaled())
        return x + bw
    }

    private fun drawRefresh(cv: Canvas, cx: Float, cy: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.6f
            color = pal.secondary
            strokeCap = Paint.Cap.ROUND
        }
        val r = 5.5f
        cv.drawArc(RectF(cx - r, cy - r, cx + r, cy + r), -60f, 290f, false, p)
        val a = Math.toRadians(-60.0)
        val ex = cx + r * Math.cos(a).toFloat()
        val ey = cy + r * Math.sin(a).toFloat()
        val head = Path().apply {
            moveTo(ex + 2.8f, ey - 1.4f); lineTo(ex, ey); lineTo(ex - 0.6f, ey - 3.2f)
        }
        cv.drawPath(head, p)
    }

    // ---- prompts -------------------------------------------------------

    private fun drawSetupPrompt(cv: Canvas, x: Float, y: Float, w: Float, maxH: Float) {
        drawInfoCard(
            cv, x, y, w, maxH,
            "Open Pane to connect",
            "Copy the address and token from Pane → Settings → Share usage on local network.",
        )
    }

    private fun drawEmptyHiddenPrompt(cv: Canvas, x: Float, y: Float, w: Float, maxH: Float) {
        drawInfoCard(
            cv, x, y, w, maxH,
            "All providers hidden",
            "Tap Pane in the top-left corner to show or customize providers.",
        )
    }

    private fun drawInfoCard(cv: Canvas, x: Float, y: Float, w: Float, maxH: Float, titleStr: String, bodyStr: String) {
        val inner = w - 24
        val title = text(13.5f, SEMIBOLD, pal.foreground)
        val body = text(12f, REGULAR, pal.secondary)
        val titleH = 18f
        val bodyLines = ((maxH - 12 - titleH - 6 - 12) / 16f).toInt()
        val layout = if (bodyLines > 0) {
            StaticLayout.Builder.obtain(bodyStr, 0, bodyStr.length, body, (inner * d).roundToInt().coerceAtLeast(1))
                .setMaxLines(bodyLines)
                .setEllipsize(TextUtils.TruncateAt.END)
                .build()
        } else null
        val bodyH = layout?.let { it.height / d + 6 } ?: 0f
        val h = min(maxH, 12 + titleH + bodyH + 12)
        cv.drawRoundRect(RectF(x, y, x + w, y + h), CARD_RADIUS, CARD_RADIUS, fill(pal.card))
        cv.drawRoundRect(RectF(x + 0.5f, y + 0.5f, x + w - 0.5f, y + h - 0.5f), CARD_RADIUS - 0.5f, CARD_RADIUS - 0.5f, stroke(pal.border))
        drawText(cv, titleStr, x + 12, y + 12 + 13.5f, title, inner)
        if (layout != null) {
            cv.save()
            cv.translate(x + 12, y + 12 + titleH + 6)
            cv.scale(1 / d, 1 / d)
            layout.draw(cv)
            cv.restore()
        }
    }

    // ---- card chrome & header ------------------------------------------

    private fun drawCardFrame(cv: Canvas, x: Float, y: Float, w: Float, h: Float, stale: Boolean, bad: Boolean) {
        val r = RectF(x, y, x + w, y + h)
        cv.drawRoundRect(r, CARD_RADIUS, CARD_RADIUS, fill(pal.card))
        val borderColor = when {
            bad -> ColorUtils.blendARGB(pal.border, pal.warning, 0.45f)
            stale -> ColorUtils.blendARGB(pal.border, pal.warning, 0.25f)
            else -> pal.border
        }
        cv.drawRoundRect(
            RectF(x + 0.5f, y + 0.5f, x + w - 0.5f, y + h - 0.5f),
            CARD_RADIUS - 0.5f, CARD_RADIUS - 0.5f,
            stroke(borderColor),
        )
    }

    private fun drawCardHeader(cv: Canvas, item: DisplayItem, x: Float, y: Float, colW: Float, headH: Float) {
        val p = item.provider
        val ix = x + 10.5f
        val iy = y + headH / 2
        val iconSize = if (headH >= HEAD_FULL) 14f else 12.5f
        drawIcon(cv, p.family, ix, iy - iconSize / 2, iconSize, iconColor(p.family))

        val nameColor = if (p.status != "ok") pal.warning else pal.foreground
        val nameT = text(if (headH >= HEAD_FULL) 11.5f else 10.5f, BOLD, nameColor).apply { letterSpacing = 0.05f }
        val acctT = text(10f, MEDIUM, pal.muted)
        val planT = text(8.8f, SEMIBOLD, pal.muted).apply { letterSpacing = 0.02f }

        var right = x + colW - 10f
        val nx = ix + iconSize + 6f
        val title = p.name.uppercase()
        val needName = nameT.measureText(title) / d

        val acctStr = shortAccount(p.account)
        val suffix = buildString {
            if (acctStr != null) append(" · $acctStr")
            else if (item.number != null) append(" ${item.number}")
        }
        val needSuffix = if (suffix.isNotEmpty()) acctT.measureText(suffix) / d else 0f

        // Only draw plan chip if the name + short account still stay legible.
        p.plan?.let { pl ->
            val pt = shortPlanLabel(pl)
            val maxChip = min(colW * 0.38f, right - nx - min(needName + needSuffix, colW * 0.54f) - 5f)
            if (maxChip >= 34f) {
                val txt = TextUtils.ellipsize(pt, planT, (maxChip - 9f) * d, TextUtils.TruncateAt.END).toString()
                if (txt.isNotEmpty()) {
                    val tw = planT.measureText(txt) / d
                    val cr = RectF(right - tw - 9f, iy - 6.8f, right, iy + 6.8f)
                    cv.drawRoundRect(cr, 4f, 4f, fill(pal.track))
                    cv.drawText(txt, cr.left + 4.5f, iy + 3.1f, planT.scaled())
                    right = cr.left - 5f
                }
            }
        }
        if (p.stale) {
            cv.drawCircle(right - 3f, iy, 2.5f, fill(pal.warning))
            right -= 9f
        }
        val avail = (right - nx).coerceAtLeast(0f)
        val titleW = min(needName, avail)
        drawText(cv, title, nx, iy + 3.9f, nameT, avail)
        if (suffix.isNotEmpty() && avail - titleW > 18f) {
            drawText(cv, suffix, nx + titleW, iy + 3.7f, acctT, avail - titleW)
        }
    }

    // ---- FULL card -----------------------------------------------------

    private fun drawCardFull(cv: Canvas, item: DisplayItem, x: Float, y: Float, colW: Float, h: Float) {
        val p = item.provider
        drawCardFrame(cv, x, y, colW, h, p.stale, p.status != "ok")
        drawCardHeader(cv, item, x, y, colW, HEAD_FULL)

        val lines = labeledLines(p, CardDetail.FULL)
        if (lines.isEmpty() && p.status == "ok") return
        var cy = y + HEAD_FULL
        cv.drawRect(x + 1, cy, x + colW - 1, cy + 1, fill(pal.track))
        cy += 1 + BODY_TOP
        val ox = x + 12
        val iw = colW - 24
        if (p.status != "ok") {
            drawText(cv, statusLabel(p.status), ox, cy + 13.5f, text(11.5f, MEDIUM, pal.warning), iw)
            cy += 20
        }
        for (il in lines) {
            when (val l = il.line) {
                is Progress -> {
                    val usedH = progressFullHeight(l, iw)
                    drawProgressFull(cv, il.displayLabel, l, ox, cy, iw, p.stale)
                    cy += usedH
                }
                is TextLine -> {
                    drawTextLine(cv, il.displayLabel, l, ox, cy, iw, full = true)
                    cy += 21f
                }
            }
        }
    }

    private fun drawProgressFull(
        cv: Canvas, label: String, l: Progress,
        x: Float, y: Float, w: Float, stale: Boolean,
    ) {
        val est = estimateFor(l)
        val pctVal = shownPct(l, showUsed)
        val headColor = levelColor(l.usedPct) ?: pal.foreground
        val headT = text(12.5f, BOLD, headColor)
        val hl = "$pctVal% ${if (showUsed) "used" else "left"}"
        val hw = headT.measureText(hl) / d
        drawText(cv, label, x, y + 13.5f, text(11.5f, MEDIUM, pal.secondary), w - hw - 6f)
        cv.drawText(hl, x + w - hw, y + 13.5f, headT.scaled())

        drawBar(cv, l, x, y + 22f, w, 5.5f, stale, est.tick)

        val sr = subRow(l, w)
        if (sr.note.isEmpty() && sr.reset.isEmpty()) return
        val rt = text(10.5f, REGULAR, pal.muted)
        val nt = text(10.5f, MEDIUM, toneColor(sr.tone))
        if (sr.wrapped) {
            drawText(cv, sr.note, x, y + 36.5f, nt, w)
            if (sr.reset.isNotEmpty()) {
                val rw = rt.measureText(sr.reset) / d
                cv.drawText(sr.reset, x + w - rw, y + 49f, rt.scaled())
            }
        } else {
            val rw = if (sr.reset.isNotEmpty()) rt.measureText(sr.reset) / d else 0f
            if (sr.reset.isNotEmpty()) cv.drawText(sr.reset, x + w - rw, y + 36.5f, rt.scaled())
            if (sr.note.isNotEmpty()) {
                drawText(cv, sr.note, x, y + 36.5f, nt, if (rw > 0f) w - rw - 6f else w)
            }
        }
    }

    // ---- COMPACT card --------------------------------------------------

    private fun drawCardCompact(cv: Canvas, item: DisplayItem, x: Float, y: Float, colW: Float, h: Float) {
        val p = item.provider
        drawCardFrame(cv, x, y, colW, h, p.stale, p.status != "ok")
        drawCardHeader(cv, item, x, y, colW, HEAD_COMPACT)

        val lines = labeledLines(p, CardDetail.COMPACT)
        if (lines.isEmpty() && p.status == "ok") return
        var cy = y + HEAD_COMPACT
        cv.drawRect(x + 1, cy, x + colW - 1, cy + 1, fill(pal.track))
        cy += 1 + BODY_TOP
        val ox = x + 10.5f
        val iw = colW - 21f
        if (p.status != "ok") {
            drawText(cv, statusLabel(p.status), ox, cy + 13f, text(11f, MEDIUM, pal.warning), iw)
            cy += 19
        }
        for (il in lines) {
            when (val l = il.line) {
                is Progress -> {
                    drawProgressCompact(cv, il.displayLabel, l, ox, cy, iw, p.stale)
                    cy += 20f
                }
                is TextLine -> {
                    drawTextLine(cv, il.displayLabel, l, ox, cy, iw, full = false)
                    cy += 17f
                }
            }
        }
    }

    private fun drawProgressCompact(
        cv: Canvas, label: String, l: Progress,
        x: Float, y: Float, w: Float, stale: Boolean,
    ) {
        val est = estimateFor(l)
        val base = y + 13.5f
        val lt = text(11f, MEDIUM, pal.secondary)
        val pct = "${shownPct(l, showUsed)}%"
        val vt = text(11.5f, BOLD, levelColor(l.usedPct) ?: pal.foreground)

        val showRight = w >= 200f
        val rightText = when {
            !showRight -> ""
            est.tone == PaceTone.DANGER && est.shortNote.isNotEmpty() -> est.shortNote
            est.tone == PaceTone.CALM && est.shortNote.isNotEmpty() -> est.shortNote
            else -> resetText(l, now, true)
        }
        val rt = text(9.8f, if (est.tone == PaceTone.DANGER || est.tone == PaceTone.CALM) MEDIUM else REGULAR,
            when {
                est.tone == PaceTone.DANGER && est.shortNote.isNotEmpty() -> pal.destructive
                est.tone == PaceTone.CALM && est.shortNote.isNotEmpty() -> pal.chartBlue
                else -> pal.muted
            })
        val rightW = if (showRight && rightText.isNotEmpty()) max(42f, rt.measureText(rightText) / d + 4f) else 0f
        val valueW = 31f
        val labelW = min(max(lt.measureText(label) / d + 7f, w * 0.28f), (w - valueW - rightW - 40f).coerceAtLeast(36f))
        drawText(cv, label, x, base, lt, labelW - 5f)
        val barX = x + labelW
        val barW = (w - labelW - valueW - rightW - 4f).coerceAtLeast(24f)
        drawBar(cv, l, barX, y + 9.5f, barW, 4.5f, stale, est.tick)
        val pw = vt.measureText(pct) / d
        cv.drawText(pct, barX + barW + 4f + valueW - pw, base, vt.scaled())
        if (showRight && rightText.isNotEmpty()) {
            val rw = rt.measureText(rightText) / d
            cv.drawText(rightText, x + w - rw, base, rt.scaled())
        }
    }

    // ---- MINIMAL card --------------------------------------------------

    private fun drawCardMinimal(cv: Canvas, item: DisplayItem, x: Float, y: Float, colW: Float, h: Float) {
        val p = item.provider
        drawCardFrame(cv, x, y, colW, h, p.stale, p.status != "ok")
        val l = headlineProgress(p)
        val nameStr = buildString {
            append(p.name.uppercase())
            shortAccount(p.account)?.let { append(" · $it") } ?: item.number?.let { append(" $it") }
        }
        val nameT = text(10.5f, BOLD, if (p.status != "ok") pal.warning else pal.foreground).apply { letterSpacing = 0.04f }

        if (colW >= 270f) {
            // Single sleek horizontal row.
            val cy = y + h / 2
            drawIcon(cv, p.family, x + 10.5f, cy - 6.5f, 13f, iconColor(p.family))
            val nameMax = min(132f, colW * 0.36f)
            drawText(cv, nameStr, x + 28f, cy + 3.6f, nameT, nameMax)
            val rx = x + 28f + nameMax + 8f
            val areaW = x + colW - 10.5f - rx
            if (p.status != "ok") {
                drawText(cv, statusLabel(p.status), rx, cy + 3.6f, text(11f, MEDIUM, pal.warning), areaW)
            } else if (l == null) {
                val v = filterProviderLines(p.lines, cfg.hideEmptyCapacity)
                    .filterIsInstance<TextLine>().firstOrNull()?.value ?: ""
                val vt = text(11.5f, SEMIBOLD, pal.foreground)
                val vw = min(vt.measureText(v) / d, areaW)
                drawText(cv, v, x + colW - 10.5f - vw, cy + 3.6f, vt, vw + 0.5f)
            } else {
                val est = estimateFor(l)
                val rightTag = if (est.shortNote.isNotEmpty() && (est.tone == PaceTone.DANGER || est.tone == PaceTone.CALM)) {
                    est.shortNote
                } else resetText(l, now, true)
                val rt = text(10f, if (est.tone == PaceTone.DANGER || est.tone == PaceTone.CALM) MEDIUM else REGULAR,
                    toneColor(est.tone))
                val rw = if (rightTag.isNotEmpty()) rt.measureText(rightTag) / d + 8f else 0f
                val pct = "${shownPct(l, showUsed)}%"
                val vt = text(11.5f, BOLD, levelColor(l.usedPct) ?: pal.foreground)
                val pw = 32f
                val barW = (areaW - pw - rw - 6f).coerceAtLeast(30f)
                drawBar(cv, l, rx, cy, barW, 4.5f, p.stale, est.tick)
                val actualPw = vt.measureText(pct) / d
                cv.drawText(pct, rx + barW + 4f + pw - actualPw, cy + 3.8f, vt.scaled())
                if (rightTag.isNotEmpty()) {
                    val actualRw = rt.measureText(rightTag) / d
                    cv.drawText(rightTag, x + colW - 10.5f - actualRw, cy + 3.6f, rt.scaled())
                }
            }
        } else {
            // Compact 2-row chip for half-width cards; one centred row without a meter.
            val topY = if (p.status == "ok" && l != null) y + 14.5f else y + h / 2 + 3.6f
            drawIcon(cv, p.family, x + 9.5f, topY - 9f, 12f, iconColor(p.family))
            if (p.status != "ok") {
                val st = text(10.5f, SEMIBOLD, pal.warning)
                val msg = statusLabel(p.status)
                val mw = min(st.measureText(msg) / d, colW * 0.45f)
                drawText(cv, msg, x + colW - 9.5f - mw, topY, st, mw + 0.5f)
                drawText(cv, nameStr, x + 25.5f, topY, nameT, colW - 25.5f - mw - 14f)
            } else if (l == null) {
                val v = filterProviderLines(p.lines, cfg.hideEmptyCapacity)
                    .filterIsInstance<TextLine>().firstOrNull()?.value ?: ""
                val vt = text(11f, SEMIBOLD, pal.foreground)
                val vw = min(vt.measureText(v) / d, colW * 0.48f)
                drawText(cv, v, x + colW - 9.5f - vw, topY, vt, vw + 0.5f)
                drawText(cv, nameStr, x + 25.5f, topY, nameT, colW - 25.5f - vw - 14f)
            } else {
                val est = estimateFor(l)
                val pct = "${shownPct(l, showUsed)}%"
                val vt = text(11.5f, BOLD, levelColor(l.usedPct) ?: pal.foreground)
                val pw = vt.measureText(pct) / d
                val dotExtra = if (est.tone == PaceTone.DANGER || est.tone == PaceTone.CALM) 8f else 0f
                if (dotExtra > 0f) {
                    cv.drawCircle(x + colW - 9.5f - pw - 4.5f, y + 10.8f, 2.4f, fill(toneColor(est.tone)))
                }
                cv.drawText(pct, x + colW - 9.5f - pw, topY, vt.scaled())
                drawText(cv, nameStr, x + 25.5f, topY, nameT, colW - 25.5f - pw - dotExtra - 14f)
                drawBar(cv, l, x + 9.5f, y + 26.5f, colW - 19f, 4f, p.stale, est.tick)
            }
        }
    }

    // ---- shared drawing helpers ----------------------------------------

    private fun drawTextLine(cv: Canvas, label: String, l: TextLine, x: Float, y: Float, w: Float, full: Boolean) {
        val base = y + if (full) 14.5f else 12.5f
        val vt = text(if (full) 11.5f else 11f, SEMIBOLD, if (l.value == "Inactive") pal.muted else pal.foreground)
        val lt = text(if (full) 11.5f else 11f, MEDIUM, pal.secondary)
        // Too tight for both: drop "· 3.57B tokens" rather than cut off label and value.
        val fits = (lt.measureText(label) + vt.measureText(l.value)) / d + 8f <= w
        val value = if (fits) l.value else l.value.substringBefore(" · ")
        val vw = min(vt.measureText(value) / d, w * 0.62f)
        drawText(cv, value, x + w - vw, base, vt, vw + 0.5f)
        drawText(cv, label, x, base, lt, w - vw - 8f)
    }

    private fun drawBar(
        cv: Canvas, l: Progress, x: Float, cy: Float, w: Float, h: Float, stale: Boolean, tick: Double?,
    ) {
        val used = l.usedPct
        val shown = if (showUsed) used else 100.0 - used
        val alpha = if (stale) 145 else 255
        val track = if (used >= 99.5) ColorUtils.blendARGB(pal.card, pal.destructive, 0.22f) else pal.track
        cv.drawRoundRect(RectF(x, cy - h / 2, x + w, cy + h / 2), h / 2, h / 2, fill(track).apply { this.alpha = alpha })
        val fw = (w * shown / 100.0).toFloat()
        if (fw > 0.5f) {
            cv.drawRoundRect(
                RectF(x, cy - h / 2, x + max(fw, h), cy + h / 2), h / 2, h / 2,
                fill(fillColor(used)).apply { this.alpha = alpha },
            )
        }
        if (tick != null && tick > 1.0 && tick < 99.0) {
            val tx = x + (w * (if (showUsed) tick else 100.0 - tick) / 100.0).toFloat()
            cv.drawRoundRect(
                RectF(tx - 0.8f, cy - h / 2 - 2f, tx + 0.8f, cy + h / 2 + 2f), 0.8f, 0.8f,
                fill(ColorUtils.setAlphaComponent(pal.foreground, 195)),
            )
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
            cv.drawRoundRect(RectF(x, y, x + size, y + size), 3.5f, 3.5f, fill(pal.track))
            val t = text(size * 0.65f, BOLD, pal.secondary)
            val ch = family.take(1).uppercase()
            cv.drawText(ch, x + size / 2 - t.measureText(ch) / d / 2, y + size / 2 + size * 0.23f, t.scaled())
            return
        }
        val scale = size / max(spec.w, spec.h)
        val mx = Matrix().apply {
            setScale(scale, scale)
            postTranslate(x + (size - spec.w * scale) / 2, y + (size - spec.h * scale) / 2)
        }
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

    private fun toneColor(tone: PaceTone): Int = when (tone) {
        PaceTone.DANGER -> pal.destructive
        PaceTone.WARNING -> pal.warning
        PaceTone.CALM -> pal.chartBlue
        PaceTone.NORMAL -> pal.muted
    }

    private fun TextPaint.scaled(): TextPaint = TextPaint(this).also { it.textSize = this.textSize / d }

    private fun drawText(cv: Canvas, s: String, x: Float, baseline: Float, p: TextPaint, maxW: Float) {
        if (maxW <= 4f) return
        val t = TextUtils.ellipsize(s, p, maxW * d, TextUtils.TruncateAt.END).toString()
        cv.drawText(t, x, baseline, p.scaled())
    }
}
