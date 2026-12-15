@file:Suppress("DEPRECATION")

package pl.msoltysiak.deskclock

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LightingColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

class FcItem(val day: String, val kind: WeatherKind, val temps: String)

/**
 * Warstwa treści oparta na zapisywalnym układzie prostokątów. Współrzędne 0..1 odnoszą
 * się do bezpiecznego obszaru po uwzględnieniu marginesu i wycięcia aparatu.
 */
open class ClockFaceView(context: Context) : View(context) {
    var dateText = ""
    var timeText = "--:--"
    var ampmText = ""
    var ssidText = ""
    var updateText = "--:--"
    var updateWarn = false
    var refreshing = false
    var pressureText = ""
    var minText = ""
    var maxText = ""
    var tempText = ""
    var tempValue: Double? = null
    var calText = ""
    var warningText = ""
    var warningColor = 0xFFFFD54F.toInt()
    var calendarFontPercent = 78
    var warningFontPercent = 78
    var kind: WeatherKind? = null
    var isDay = true
    var showIcon = true
    var showWifiName = true
    var radioPlaying = false
    /**
     * Tekst „RDS” (♪ tytuł albo nazwa stacji). Pusty = pole daty pokazuje wyłącznie datę.
     * Niepusty = pole daty przez 5 s pokazuje datę, potem tytuł (przewijany, gdy się nie mieści).
     */
    var rdsText = ""
        set(value) {
            if (field == value) return
            field = value
            if (value.isEmpty()) rdsPhaseStart = 0L
            invalidate()
        }
    /** Edytor pokazuje pozycję radia także wtedy, gdy element jest wyłączony. */
    var showHiddenRadioInEditor = false
    var forecast: List<FcItem> = emptyList()
    var forecastDays = 3
    var shiftX = 0f
    var shiftY = 0f
    val safe = Rect()
    var iconOpacity = 0.55f
    var iconDim = 0.2f
    var iconSet = "photo"
    var edgePercent = 4
    var avoidCamera = false
    var outlinePx = 0f
    var outlineColor = Color.BLACK
    var tempColors = false
    var textColor = 0xFFEAF0FF.toInt()
    var layout: ClockLayout = ClockLayout.default()
        set(value) { field = value; invalidate() }

    var globalFontKey: String = FontCatalog.CURRENT
        set(value) {
            field = value
            applyTypeface(FontCatalog.resolve(context, value))
            invalidate()
        }

    /** Rzeczywisty obszar dotyku zegara, razem z ochroną przed wypalaniem. */
    val clockRect = RectF()
    private val updateBadgeRect = RectF()

    private val warnColor = 0xFFFFB25C.toInt()
    private var baseTypeface: Typeface = FontCatalog.resolve(context, FontCatalog.CURRENT)
    private val pTime = Paint(Paint.ANTI_ALIAS_FLAG).apply { setShadowLayer(6f, 0f, 0f, 0x66000000) }
    private val pTemp = Paint(Paint.ANTI_ALIAS_FLAG).apply { setShadowLayer(6f, 0f, 0f, 0x66000000) }
    private val pText = Paint(Paint.ANTI_ALIAS_FLAG).apply { setShadowLayer(4f, 0f, 0f, 0x66000000) }
    private val pFc = Paint(Paint.ANTI_ALIAS_FLAG).apply { setShadowLayer(4f, 0f, 0f, 0x66000000) }
    private val pCal = Paint(Paint.ANTI_ALIAS_FLAG).apply { setShadowLayer(4f, 0f, 0f, 0x66000000) }
    private val pWarning = Paint(Paint.ANTI_ALIAS_FLAG).apply { setShadowLayer(4f, 0f, 0f, 0x66000000) }
    private val pSmall = Paint(Paint.ANTI_ALIAS_FLAG).apply { setShadowLayer(3f, 0f, 0f, 0x66000000) }
    private val pStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
    }
    private val pIcon = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pUpdateBadge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xDDC65A16.toInt() }
    private val pUpdateBadgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val iconBounds = RectF()
    private val tmpRect = RectF()
    private val path = Path()
    private var calLast = ""
    private var calStart = 0L
    private var warningLast = ""
    private var warningStart = 0L
    private var rdsShowingTitle = false
    private var rdsPhaseStart = 0L
    private var rdsShown = ""

    companion object {
        /** O ile rozmiaru czcionki skracamy odstęp po '-' stojącym przed cyfrą. */
        private const val NEGATIVE_SIGN_GAP_REDUCTION_EM = 0.10f
        private const val RDS_DATE_MS = 5_000L
        private const val RDS_TITLE_STATIC_MS = 5_000L
        private const val RDS_SCROLL_PAUSE_MS = 1_500L
    }

    init { applyTypeface(baseTypeface) }

    private fun applyTypeface(typeface: Typeface) {
        baseTypeface = typeface
        pTime.typeface = typeface
        pTemp.typeface = typeface
        pText.typeface = typeface
        pFc.typeface = typeface
        pCal.typeface = typeface
        pWarning.typeface = typeface
        pSmall.typeface = typeface
    }

    private fun dimmed(c: Int) = (c and 0x00FFFFFF) or 0xCC000000.toInt()

    /** Bezpieczny obszar ekranu w pikselach, bez przesunięcia burn-in. */
    fun contentRectOnScreen(out: RectF = RectF()): RectF {
        val edgeX = width * edgePercent.coerceIn(0, 8) / 100f
        val edgeY = height * edgePercent.coerceIn(0, 8) / 100f
        val cutX = if (avoidCamera) max(safe.left, safe.right).toFloat() else 0f
        val cutY = if (avoidCamera) max(safe.top, safe.bottom).toFloat() else 0f
        out.set(edgeX + cutX, edgeY + cutY, width - edgeX - cutX, height - edgeY - cutY)
        return out
    }

    /** Prostokąt elementu na ekranie. Edytor korzysta z tej samej geometrii co zegar. */
    fun elementRectOnScreen(id: String, out: RectF = RectF(), includeShift: Boolean = true): RectF? {
        val item = layout.item(id) ?: return null
        val content = contentRectOnScreen(tmpRect)
        if (content.width() <= 0f || content.height() <= 0f) return null
        val dx = if (includeShift) shiftX else 0f
        val dy = if (includeShift) shiftY else 0f
        out.set(
            content.left + item.x * content.width() + dx,
            content.top + item.y * content.height() + dy,
            content.left + (item.x + item.width) * content.width() + dx,
            content.top + (item.y + item.height) * content.height() + dy
        )
        return out
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        clockRect.setEmpty()
        updateBadgeRect.setEmpty()
        val content = contentRectOnScreen(RectF())
        if (content.width() <= 1f || content.height() <= 1f) return

        layout.items.sortedWith(compareBy<LayoutItem> { it.z }.thenBy { LayoutElementId.ALL.indexOf(it.id) })
            .forEach { item ->
                if (!item.visible && !(showHiddenRadioInEditor && item.id == LayoutElementId.RADIO)) return@forEach
                if (item.id == LayoutElementId.FORECAST && forecastDays <= 0) return@forEach
                if (item.id == LayoutElementId.WARNING && warningText.isBlank()) return@forEach
                val r = elementRectOnScreen(item.id, RectF()) ?: return@forEach
                if (r.width() < 2f || r.height() < 2f) return@forEach
                when (item.id) {
                    LayoutElementId.WEATHER_ICON -> drawWeatherIcon(c, r, item)
                    LayoutElementId.CLOCK -> { clockRect.set(r); drawClock(c, r, item) }
                    LayoutElementId.DATE -> drawDateOrRds(c, r, item)
                    LayoutElementId.CALENDAR -> drawCalendar(c, r, item)
                    LayoutElementId.WARNING -> drawWarning(c, r, item)
                    LayoutElementId.MIN_MAX -> drawMinMax(c, r, item)
                    LayoutElementId.FORECAST -> drawForecast(c, r, item)
                    LayoutElementId.TEMPERATURE -> drawTemperature(c, r, item)
                    LayoutElementId.STATUS -> drawStatus(c, r, item)
                    LayoutElementId.PRESSURE -> drawFittedLine(c, pressureText, r, pSmall, dimmed(textColor), item)
                    LayoutElementId.RADIO -> if (RadioIcon.draw(c, r, item, textColor, radioPlaying)) postInvalidateDelayed(80L)
                }
            }
        if (UpdateManager.isUpdateAvailable(context)) drawUpdateBadge(c, content)
        if (refreshing) postInvalidateDelayed(40L)
    }

    /** Element najwyżej w warstwach pod punktem; niewidoczne ostrzeżenie nie przechwytuje dotyku. */
    fun topmostElementAt(x: Float, y: Float): String? = layout.items
        .asSequence()
        .filter { it.visible }
        .filter { it.id != LayoutElementId.WARNING || warningText.isNotBlank() }
        .filter { it.id != LayoutElementId.FORECAST || forecastDays > 0 }
        .sortedByDescending { it.z }
        .firstOrNull { elementRectOnScreen(it.id, RectF())?.contains(x, y) == true }
        ?.id

    /** Etykieta aktualizacji leży nad układem pól, więc ma własny obszar dotyku. */
    fun isUpdateBadgeAt(x: Float, y: Float): Boolean =
        UpdateManager.isUpdateAvailable(context) && updateBadgeRect.contains(x, y)

    private fun drawUpdateBadge(c: Canvas, content: RectF) {
        val density = resources.displayMetrics.density
        val text = context.getString(R.string.update_badge)
        pUpdateBadgeText.textSize = (12f * density).coerceAtMost(content.height() * 0.035f).coerceAtLeast(9f)
        val paddingX = 7f * density
        val paddingY = 4f * density
        val fm = pUpdateBadgeText.fontMetrics
        val width = pUpdateBadgeText.measureText(text) + paddingX * 2f
        val height = fm.descent - fm.ascent + paddingY * 2f
        val badge = RectF(content.right - width, content.top, content.right, content.top + height)
        updateBadgeRect.set(badge)
        c.drawRoundRect(badge, height * 0.28f, height * 0.28f, pUpdateBadge)
        val baseline = badge.centerY() - (fm.ascent + fm.descent) / 2f
        c.drawText(text, badge.centerX(), baseline, pUpdateBadgeText)
    }

    private fun drawClock(c: Canvas, r: RectF, item: LayoutItem) {
        if (timeText.isEmpty()) return
        pTime.typeface = baseTypeface
        pTime.textSize = 100f
        var digitW = 0f
        for (d in '0'..'9') digitW = max(digitW, pTime.measureText(d.toString()))
        val colonW = pTime.measureText(":") * 1.05f
        var unitsW = 0f
        timeText.forEach { unitsW += if (it == ':') colonW else digitW }
        val ampmUnits = if (ampmText.isNotEmpty()) max(18f, pTime.measureText(ampmText) * 0.24f) else 0f
        val fm = pTime.fontMetrics
        val sizeByW = r.width() * 0.96f / max(1f, unitsW + ampmUnits) * 100f
        val sizeByH = r.height() * 0.94f / max(1f, fm.descent - fm.ascent) * 100f
        val size = min(sizeByW, sizeByH).coerceAtLeast(1f)
        pTime.textSize = size
        pTime.color = textColor
        pTime.textAlign = Paint.Align.CENTER
        val dW = digitW * size / 100f
        val cW = colonW * size / 100f
        var total = 0f
        timeText.forEach { total += if (it == ':') cW else dW }
        val blockWidth = total + ampmUnits * size / 100f
        var x = alignedStart(r, blockWidth, item.horizontalAlign, 0f)
        val metrics = pTime.fontMetrics
        val baseline = inkBaseline(r, "0123456789", pTime, item.verticalAlign)
        timeText.forEach { ch ->
            val cell = if (ch == ':') cW else dW
            val yOff = if (ch == ':') -size * 0.025f else 0f
            val glyph = ch.toString()
            val glyphX = x + (cell - pTime.measureText(glyph)) / 2f
            drawOutlined(c, glyph, glyphX, baseline + yOff, pTime)
            x += cell
        }
        if (ampmText.isNotEmpty()) {
            pSmall.typeface = baseTypeface
            pSmall.textSize = size * 0.16f
            pSmall.textAlign = Paint.Align.LEFT
            pSmall.color = textColor
            c.drawText(ampmText, x, baseline + metrics.ascent * 0.68f, pSmall)
        }
    }

    private fun drawCalendar(c: Canvas, r: RectF, item: LayoutItem) {
        if (calText.isEmpty()) { calLast = ""; return }
        pCal.typeface = baseTypeface
        pCal.textSize = 100f
        val fm100 = pCal.fontMetrics
        pCal.textSize = (r.height() * calendarFontPercent.coerceIn(40, 100) / 100f /
            max(1f, fm100.descent - fm100.ascent) * 100f).coerceAtLeast(1f)
        pCal.color = textColor
        val avail = max(1f, r.width())
        val tw = pCal.measureText(calText)
        c.save(); c.clipRect(r)
        if (tw <= avail) {
            drawTextAtInkEdges(c, calText, r, pCal, item.horizontalAlign, item.verticalAlign)
            calLast = calText
        } else {
            pCal.textAlign = Paint.Align.LEFT
            val base = inkBaseline(r, calText, pCal, item.verticalAlign)
            val now = SystemClock.uptimeMillis()
            if (calText != calLast) { calLast = calText; calStart = now }
            val dist = tw - avail
            val speed = max(20f, r.height() * 0.9f)
            val scrollMs = max(1L, (dist / speed * 1000f).toLong())
            val pause = 2500L
            val cycle = pause * 2 + scrollMs
            val elapsed = (now - calStart) % cycle
            val off = when {
                elapsed < pause -> 0f
                elapsed < pause + scrollMs -> dist * (elapsed - pause).toFloat() / scrollMs.toFloat()
                else -> dist
            }
            val bounds = textBounds(calText, pCal)
            c.drawText(calText, r.left - bounds.left - off, base, pCal)
            postInvalidateDelayed(40L)
        }
        c.restore()
    }

    private fun drawWarning(c: Canvas, r: RectF, item: LayoutItem) {
        if (warningText.isEmpty()) { warningLast = ""; return }
        pWarning.typeface = baseTypeface
        pWarning.textSize = 100f
        val fm100 = pWarning.fontMetrics
        pWarning.textSize = (r.height() * warningFontPercent.coerceIn(40, 100) / 100f /
            max(1f, fm100.descent - fm100.ascent) * 100f).coerceAtLeast(1f)
        pWarning.color = warningColor
        val metrics = tightTextMetrics(warningText, pWarning)
        val textWidth = max(1f, metrics.right - metrics.left)
        // Ikona ma wysokość rzeczywistych wielkich liter/cyfr, a jej podstawa leży
        // dokładnie na tej samej linii bazowej co tekst.
        val iconSize = WarningTriangle.textHeight(pWarning)
        val gap = pWarning.textSize * 0.18f
        val naturalBlockWidth = iconSize + gap + textWidth
        val blockWidth = min(r.width(), naturalBlockWidth)
        val blockLeft = alignedStart(r, blockWidth, item.horizontalAlign, 0f)
        val base = inkBaseline(r, warningText, pWarning, item.verticalAlign)
        val icon = RectF(blockLeft, base - iconSize, blockLeft + iconSize, base)
        val textLeft = icon.right + gap
        val textRight = blockLeft + blockWidth
        val textAvailable = max(1f, textRight - textLeft)

        c.save()
        c.clipRect(r)
        WarningTriangle.draw(c, icon, warningColor)
        c.restore()

        c.save()
        c.clipRect(textLeft, r.top, textRight, r.bottom)
        if (textWidth <= textAvailable) {
            drawTightText(c, warningText, textLeft - metrics.left, base, pWarning)
            warningLast = warningText
        } else {
            val now = SystemClock.uptimeMillis()
            if (warningText != warningLast) { warningLast = warningText; warningStart = now }
            val dist = textWidth - textAvailable
            val speed = max(20f, r.height() * 0.9f)
            val scrollMs = max(1L, (dist / speed * 1000f).toLong())
            val pause = 2500L
            val cycle = pause * 2 + scrollMs
            val elapsed = (now - warningStart) % cycle
            val off = when {
                elapsed < pause -> 0f
                elapsed < pause + scrollMs -> dist * (elapsed - pause).toFloat() / scrollMs.toFloat()
                else -> dist
            }
            drawTightText(c, warningText, textLeft - metrics.left - off, base, pWarning)
            postInvalidateDelayed(40L)
        }
        c.restore()
    }

    private fun drawMinMax(c: Canvas, r: RectF, item: LayoutItem) {
        if (maxText.isEmpty() && minText.isEmpty()) return
        pText.typeface = baseTypeface
        pText.textSize = 100f
        val widest = max(tightAdvance(maxText, pText), tightAdvance(minText, pText)).coerceAtLeast(1f)
        val fm = pText.fontMetrics
        val size = min(r.width() * 0.90f / widest * 100f, r.height() * 0.88f / ((fm.descent - fm.ascent) * 2.05f) * 100f)
            .coerceAtLeast(1f)
        pText.textSize = size
        pText.color = textColor
        val metrics = pText.fontMetrics
        val textH = metrics.descent - metrics.ascent
        val lineH = textH * 1.04f
        val firstBounds = textBounds(maxText.ifEmpty { "0" }, pText)
        val secondBounds = textBounds(minText.ifEmpty { "0" }, pText)
        val inkTop = firstBounds.top.toFloat()
        val inkBottom = lineH + secondBounds.bottom
        val blockH = inkBottom - inkTop
        val blockTop = alignedBlockTop(r, blockH, item.verticalAlign, 0f)
        val firstBase = blockTop - inkTop
        c.save(); c.clipRect(r)
        pText.textAlign = Paint.Align.LEFT
        drawTightText(c, maxText, inkX(r, maxText, pText, item.horizontalAlign), firstBase, pText)
        drawTightText(c, minText, inkX(r, minText, pText, item.horizontalAlign), firstBase + lineH, pText)
        c.restore()
    }

    private fun drawForecast(c: Canvas, r: RectF, item: LayoutItem) {
        val count = forecastDays.coerceIn(0, 3)
        if (count == 0) return
        val colW = r.width() / count
        pFc.typeface = baseTypeface
        c.save(); c.clipRect(r)
        for (i in 0 until count) {
            val f = forecast.getOrNull(i) ?: continue
            val col = RectF(r.left + i * colW, r.top, r.left + (i + 1) * colW, r.bottom)
            pFc.textSize = 100f
            val iconAt100 = 92f
            val topW100 = pFc.measureText(f.day) + 16f + iconAt100
            val bottomW100 = tightAdvance(f.temps, pFc)
            val fm = pFc.fontMetrics
            val sizeByW = col.width() * 0.90f / max(topW100, bottomW100).coerceAtLeast(1f) * 100f
            val sizeByH = col.height() * 0.82f / ((fm.descent - fm.ascent) * 2.12f) * 100f
            val size = min(sizeByW, sizeByH).coerceAtLeast(1f)
            pFc.textSize = size
            pFc.color = textColor
            val metrics = pFc.fontMetrics
            val textH = metrics.descent - metrics.ascent
            val lineH = textH * 1.06f
            val dayBounds = textBounds(f.day, pFc)
            val tempBounds = textBounds(f.temps, pFc)
            val iconSize = size * 0.92f
            val iconCenterAtZero = (metrics.ascent + metrics.descent) / 2f
            val inkTop = min(dayBounds.top.toFloat(), iconCenterAtZero - iconSize / 2f)
            val inkBottom = max(iconCenterAtZero + iconSize / 2f, lineH + tempBounds.bottom)
            val blockH = inkBottom - inkTop
            val blockTop = alignedBlockTop(col, blockH, item.verticalAlign, 0f)
            val firstBase = blockTop - inkTop
            val secondBase = firstBase + lineH
            val dayW = pFc.measureText(f.day)
            val groupW = dayW + size * 0.16f + iconSize
            val pad = 0f
            val start = alignedStart(col, groupW, item.horizontalAlign, pad)
            pFc.textAlign = Paint.Align.LEFT
            c.drawText(f.day, start, firstBase, pFc)
            WeatherIcons.drawMono(c, f.kind, start + dayW + size * 0.16f + iconSize / 2f,
                firstBase + (metrics.ascent + metrics.descent) / 2f,
                iconSize, textColor)
            pFc.textAlign = Paint.Align.LEFT
            drawTightText(c, f.temps, inkX(col, f.temps, pFc, item.horizontalAlign), secondBase, pFc)
        }
        c.restore()
    }

    private fun drawTemperature(c: Canvas, r: RectF, item: LayoutItem) {
        if (tempText.isEmpty()) return
        val tv = tempValue
        val colored = tempColors && tv != null
        pTemp.typeface = if (colored) Typeface.create(baseTypeface, Typeface.BOLD) else baseTypeface
        pSmall.typeface = pTemp.typeface
        pTemp.textSize = 100f
        pSmall.textSize = 38f
        val numW100 = tightAdvance(tempText, pTemp)
        val markW100 = max(pSmall.measureText("°"), pSmall.measureText("C") * 0.8f)
        val totalW100 = numW100 + markW100 + 4f
        val fm = pTemp.fontMetrics
        val size = min(r.width() * 0.92f / totalW100 * 100f, r.height() * 0.90f / max(1f, fm.descent - fm.ascent) * 100f)
            .coerceAtLeast(1f)
        pTemp.textSize = size
        pTemp.color = if (colored && tv != null) TempColors.of(tv) else textColor
        pTemp.textAlign = Paint.Align.LEFT
        val numW = tightAdvance(tempText, pTemp)
        pSmall.typeface = pTemp.typeface
        pSmall.color = pTemp.color
        pSmall.textAlign = Paint.Align.LEFT
        pSmall.textSize = size * 0.38f
        val markW = max(pSmall.measureText("°"), pSmall.measureText("C") * 0.8f)
        val total = numW + markW + size * 0.04f
        val x = alignedStart(r, total, item.horizontalAlign, 0f)
        val base = inkBaseline(r, "-0123456789", pTemp, item.verticalAlign)
        c.save(); c.clipRect(r)
        drawOutlined(c, tempText, x, base, pTemp)
        val markX = x + numW + size * 0.04f
        pSmall.textSize = size * 0.38f
        c.drawText("°", markX, base + pTemp.fontMetrics.ascent * 0.47f, pSmall)
        pSmall.textSize = size * 0.20f
        c.drawText("C", markX, base + pTemp.fontMetrics.ascent * 0.18f, pSmall)
        c.restore()
        pTemp.typeface = baseTypeface
        pSmall.typeface = baseTypeface
    }

    private fun drawStatus(c: Canvas, r: RectF, item: LayoutItem) {
        val prefix = if (showWifiName) (ssidText.ifBlank { context.getString(R.string.wifi_generic) } + " | ") else ""
        val time = updateText.ifBlank { "--:--" }
        pSmall.typeface = baseTypeface
        pSmall.textSize = 100f
        val iconW100 = 88f
        val groupW100 = pSmall.measureText(prefix) + iconW100 + pSmall.measureText(time) + 8f
        val fm = pSmall.fontMetrics
        val size = min(r.width() * 0.94f / max(1f, groupW100) * 100f,
            r.height() * 0.80f / max(1f, fm.descent - fm.ascent) * 100f).coerceAtLeast(1f)
        pSmall.textSize = size
        val iconW = size * 0.88f
        val total = pSmall.measureText(prefix) + iconW + pSmall.measureText(time) + size * 0.08f
        var x = alignedStart(r, total, item.horizontalAlign, 0f)
        val base = inkBaseline(r, prefix + time, pSmall, item.verticalAlign)
        val statusBounds = textBounds(prefix + time, pSmall)
        val lineCenterY = base + (statusBounds.top + statusBounds.bottom) / 2f
        pSmall.textAlign = Paint.Align.LEFT
        pSmall.color = dimmed(textColor)
        c.save(); c.clipRect(r)
        c.drawText(prefix, x, base, pSmall)
        x += pSmall.measureText(prefix) + size * 0.04f
        val statusColor = if (updateWarn) warnColor else dimmed(textColor)
        drawRefresh(c, x, lineCenterY - iconW * 0.38f, iconW * 0.76f, statusColor)
        x += iconW
        pSmall.color = statusColor
        c.drawText(time, x, base, pSmall)
        c.restore()
    }

    private fun drawWeatherIcon(c: Canvas, r: RectF, item: LayoutItem) {
        val k = kind ?: return
        if (!showIcon || iconOpacity <= 0.01f) return
        val inner = RectF(r)
        val side = min(inner.width(), inner.height())
        val left = alignedStart(inner, side, item.horizontalAlign, 0f)
        val top = when (item.verticalAlign) {
            VerticalAlignment.TOP -> inner.top
            VerticalAlignment.BOTTOM -> inner.bottom - side
            else -> inner.centerY() - side / 2f
        }
        iconBounds.set(left, top, left + side, top + side)
        c.save(); c.clipRect(r)
        if (iconSet != "classic") {
            PhotoWeatherIcons.draw(context, c, k, isDay, iconBounds,
                (255f * iconOpacity).toInt().coerceIn(0, 255), iconDim)
        } else {
            pIcon.alpha = (255f * iconOpacity).toInt().coerceIn(0, 255)
            val value = (255f * (1f - iconDim)).toInt().coerceIn(0, 255)
            pIcon.colorFilter = if (iconDim > 0.001f) LightingColorFilter(Color.rgb(value, value, value), 0) else null
            val save = c.saveLayer(iconBounds, pIcon, Canvas.ALL_SAVE_FLAG)
            WeatherIcons.draw(c, k, isDay, iconBounds.centerX(), iconBounds.centerY(), side, 255)
            c.restoreToCount(save)
            pIcon.alpha = 255
            pIcon.colorFilter = null
        }
        c.restore()
    }

    /** Pole daty: bez RDS zawsze data; z RDS na zmianę 5 s daty i tytuł utworu. */
    private fun drawDateOrRds(c: Canvas, r: RectF, item: LayoutItem) {
        val rds = rdsText
        if (rds.isEmpty()) {
            rdsShowingTitle = false
            drawFittedLine(c, dateText, r, pText, textColor, item)
            return
        }
        val now = SystemClock.uptimeMillis()
        if (rdsPhaseStart == 0L) { rdsShowingTitle = false; rdsPhaseStart = now }
        if (!rdsShowingTitle) {
            val left = RDS_DATE_MS - (now - rdsPhaseStart)
            if (left > 0L) {
                drawFittedLine(c, dateText, r, pText, textColor, item)
                postInvalidateDelayed(left.coerceIn(40L, RDS_DATE_MS))
                return
            }
            rdsShowingTitle = true
            rdsPhaseStart = now
            rdsShown = rds
        }
        // Rozmiar jak dla daty, żeby tytuł nie „skakał” wielkością; zbyt długi tekst przewija się.
        pText.typeface = baseTypeface
        pText.textSize = fittedSize(dateText.ifEmpty { rdsShown }, r, pText)
        pText.color = textColor
        val avail = max(1f, r.width())
        val tw = pText.measureText(rdsShown)
        val elapsed = now - rdsPhaseStart
        if (tw <= avail) {
            if (elapsed >= RDS_TITLE_STATIC_MS) { switchRdsToDate(c, r, item, now); return }
            c.save(); c.clipRect(r)
            drawTextAtInkEdges(c, rdsShown, r, pText, item.horizontalAlign, item.verticalAlign)
            c.restore()
            postInvalidateDelayed((RDS_TITLE_STATIC_MS - elapsed).coerceIn(40L, RDS_TITLE_STATIC_MS))
            return
        }
        val dist = tw - avail
        val speed = max(20f, r.height() * 0.9f)
        val scrollMs = max(1L, (dist / speed * 1000f).toLong())
        val total = RDS_SCROLL_PAUSE_MS * 2 + scrollMs
        if (elapsed >= total) { switchRdsToDate(c, r, item, now); return }
        val off = when {
            elapsed < RDS_SCROLL_PAUSE_MS -> 0f
            elapsed < RDS_SCROLL_PAUSE_MS + scrollMs -> dist * (elapsed - RDS_SCROLL_PAUSE_MS).toFloat() / scrollMs.toFloat()
            else -> dist
        }
        c.save(); c.clipRect(r)
        pText.textAlign = Paint.Align.LEFT
        val base = inkBaseline(r, rdsShown, pText, item.verticalAlign)
        val bounds = textBounds(rdsShown, pText)
        c.drawText(rdsShown, r.left - bounds.left - off, base, pText)
        c.restore()
        postInvalidateDelayed(40L)
    }

    private fun switchRdsToDate(c: Canvas, r: RectF, item: LayoutItem, now: Long) {
        rdsShowingTitle = false
        rdsPhaseStart = now
        drawFittedLine(c, dateText, r, pText, textColor, item)
        postInvalidateDelayed(RDS_DATE_MS)
    }

    /** Ten sam rozmiar, jaki drawFittedLine nadaje danemu tekstowi w prostokącie. */
    private fun fittedSize(text: String, r: RectF, p: Paint): Float {
        p.textSize = 100f
        val fm = p.fontMetrics
        val width100 = tightAdvance(text, p).coerceAtLeast(1f)
        return min(r.width() * 0.92f / width100 * 100f,
            r.height() * 0.82f / max(1f, fm.descent - fm.ascent) * 100f).coerceAtLeast(1f)
    }

    private fun drawFittedLine(c: Canvas, text: String, r: RectF, p: Paint, color: Int, item: LayoutItem) {
        if (text.isEmpty()) return
        p.typeface = baseTypeface
        p.textSize = 100f
        val fm = p.fontMetrics
        val width100 = tightAdvance(text, p).coerceAtLeast(1f)
        val size = min(r.width() * 0.92f / width100 * 100f,
            r.height() * 0.82f / max(1f, fm.descent - fm.ascent) * 100f).coerceAtLeast(1f)
        p.textSize = size
        p.color = color
        c.save(); c.clipRect(r); drawTextAtInkEdges(c, text, r, p, item.horizontalAlign, item.verticalAlign); c.restore()
    }

    private data class TightPart(val text: String, val x: Float, val baselineOffset: Float)
    private data class TightTextMetrics(
        val advance: Float,
        val left: Float,
        val right: Float,
        val top: Float,
        val bottom: Float,
        val parts: List<TightPart>
    )

    /**
     * Dodatnie wartości i zwykłe teksty pozostają jednym przebiegiem Paint. Tylko sekwencja
     * "-cyfra" jest dzielona, dzięki czemu można skrócić przerwę i wyśrodkować kreskę względem cyfr.
     */
    private fun tightTextMetrics(text: String, paint: Paint): TightTextMetrics {
        val sample = text.ifEmpty { "Hg" }
        val hasNegativeSign = sample.indices.any { index ->
            index + 1 < sample.length && sample[index] == '-' && sample[index + 1].isDigit()
        }
        if (!hasNegativeSign) {
            val b = Rect().also { paint.getTextBounds(sample, 0, sample.length, it) }
            return TightTextMetrics(paint.measureText(sample), b.left.toFloat(), b.right.toFloat(),
                b.top.toFloat(), b.bottom.toFloat(), listOf(TightPart(sample, 0f, 0f)))
        }

        val digitBounds = Rect().also { paint.getTextBounds("0123456789", 0, 10, it) }
        val minusBounds = Rect().also { paint.getTextBounds("-", 0, 1, it) }
        val minusOffset = (digitBounds.top + digitBounds.bottom - minusBounds.top - minusBounds.bottom) / 2f
        val parts = ArrayList<TightPart>()
        var cursor = 0f
        var start = 0
        var left = Float.POSITIVE_INFINITY
        var right = Float.NEGATIVE_INFINITY
        var top = Float.POSITIVE_INFINITY
        var bottom = Float.NEGATIVE_INFINITY

        fun addPart(value: String, offset: Float) {
            if (value.isEmpty()) return
            val b = Rect().also { paint.getTextBounds(value, 0, value.length, it) }
            parts += TightPart(value, cursor, offset)
            left = min(left, cursor + b.left)
            right = max(right, cursor + b.right)
            top = min(top, b.top + offset)
            bottom = max(bottom, b.bottom + offset)
            cursor += paint.measureText(value)
        }

        var index = 0
        while (index < sample.length) {
            val isNegativeSign = index + 1 < sample.length && sample[index] == '-' && sample[index + 1].isDigit()
            if (!isNegativeSign) { index++; continue }
            addPart(sample.substring(start, index), 0f)
            addPart("-", minusOffset)
            cursor -= paint.textSize * NEGATIVE_SIGN_GAP_REDUCTION_EM
            index++
            start = index
        }
        addPart(sample.substring(start), 0f)
        return TightTextMetrics(cursor, left, right, top, bottom, parts)
    }

    private fun tightAdvance(text: String, paint: Paint): Float = tightTextMetrics(text, paint).advance

    private fun drawTightText(canvas: Canvas, text: String, x: Float, baseline: Float, paint: Paint) {
        paint.textAlign = Paint.Align.LEFT
        tightTextMetrics(text, paint).parts.forEach { part ->
            canvas.drawText(part.text, x + part.x, baseline + part.baselineOffset, paint)
        }
    }

    private fun textBounds(text: String, paint: Paint): Rect {
        val metrics = tightTextMetrics(text, paint)
        return Rect(
            kotlin.math.floor(metrics.left.toDouble()).toInt(),
            kotlin.math.floor(metrics.top.toDouble()).toInt(),
            kotlin.math.ceil(metrics.right.toDouble()).toInt(),
            kotlin.math.ceil(metrics.bottom.toDouble()).toInt()
        )
    }

    /** Bazowa linia liczona z rzeczywistych krawędzi znaków, bez luzu ascent/descent fontu. */
    private fun inkBaseline(r: RectF, text: String, paint: Paint, verticalAlign: String): Float {
        val b = textBounds(text, paint)
        return when (verticalAlign) {
            VerticalAlignment.TOP -> r.top - b.top
            VerticalAlignment.BOTTOM -> r.bottom - b.bottom
            else -> r.centerY() - (b.top + b.bottom) / 2f
        }
    }

    private fun drawTextAtInkEdges(
        canvas: Canvas,
        text: String,
        r: RectF,
        paint: Paint,
        horizontalAlign: String,
        verticalAlign: String
    ) {
        paint.textAlign = Paint.Align.LEFT
        val x = inkX(r, text, paint, horizontalAlign)
        drawTightText(canvas, text, x, inkBaseline(r, text, paint, verticalAlign), paint)
    }

    private fun inkX(r: RectF, text: String, paint: Paint, horizontalAlign: String): Float {
        val b = tightTextMetrics(text, paint)
        return when (horizontalAlign) {
            HorizontalAlignment.LEFT -> r.left - b.left
            HorizontalAlignment.RIGHT -> r.right - b.right
            else -> r.centerX() - (b.left + b.right) / 2f
        }
    }

    private fun alignedStart(r: RectF, width: Float, horizontalAlign: String, padding: Float): Float = when (horizontalAlign) {
        HorizontalAlignment.LEFT -> r.left + padding
        HorizontalAlignment.RIGHT -> r.right - padding - width
        else -> r.centerX() - width / 2f
    }

    private fun alignedBlockTop(r: RectF, blockHeight: Float, verticalAlign: String, padding: Float): Float =
        when (verticalAlign) {
            VerticalAlignment.TOP -> r.top + padding
            VerticalAlignment.BOTTOM -> r.bottom - padding - blockHeight
            else -> r.centerY() - blockHeight / 2f
        }

    private fun drawRefresh(c: Canvas, x: Float, y: Float, size: Float, color: Int) {
        val phase = if (refreshing) (System.currentTimeMillis() % 1000L) / 1000f * 360f else 0f
        pIcon.style = Paint.Style.STROKE
        pIcon.strokeCap = Paint.Cap.ROUND
        pIcon.strokeWidth = max(1.5f, size * 0.11f)
        pIcon.color = color
        val r = RectF(x, y, x + size, y + size)
        c.drawArc(r, phase + 30f, 250f, false, pIcon)
        val a = Math.toRadians((phase + 280f).toDouble())
        val ex = r.centerX() + cos(a).toFloat() * size / 2f
        val ey = r.centerY() + sin(a).toFloat() * size / 2f
        path.reset(); path.moveTo(ex, ey); path.lineTo(ex - size * 0.28f, ey - size * 0.05f)
        path.lineTo(ex - size * 0.08f, ey - size * 0.25f); path.close()
        pIcon.style = Paint.Style.FILL
        c.drawPath(path, pIcon)
    }

    private fun drawOutlined(c: Canvas, s: String, x: Float, y: Float, p: Paint) {
        if (s.isEmpty()) return
        if (outlinePx > 0f) {
            pStroke.typeface = p.typeface
            pStroke.textSize = p.textSize
            pStroke.textAlign = p.textAlign
            pStroke.strokeWidth = outlinePx * 2f
            pStroke.color = outlineColor
            drawTightText(c, s, x, y, pStroke)
        }
        drawTightText(c, s, x, y, p)
    }
}
