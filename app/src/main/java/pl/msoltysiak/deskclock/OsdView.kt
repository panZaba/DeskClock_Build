package pl.msoltysiak.deskclock

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import kotlin.math.max
import kotlin.math.min

/**
 * Duży komunikat na środku ekranu po poleceniu z pilota/klawiatury: ikona + krótki tekst,
 * białe na prawie czarnej plakietce, widoczny 1 s. Ma być czytelny z kilku metrów.
 * Ikony są rysowane wektorowo (bez emoji — na Androidzie 7 wyglądają różnie, a Bluetooth nie ma emoji).
 */
class OsdView(context: Context) : View(context) {
    enum class Icon { NONE, VOLUME_UP, VOLUME_DOWN, RADIO, BLUETOOTH, HEART, PHOTO, SLEEP, REFRESH }

    private var icon = Icon.NONE
    private var label = ""

    private val pBadge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xD9000000.toInt() }
    private val pText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.LEFT
    }
    private val pStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val pFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val pHeart = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF4D5E.toInt()
        style = Paint.Style.FILL
    }
    private val badge = RectF()
    private val oval = RectF()
    private val path = Path()
    private val hideRunnable = Runnable {
        animate().alpha(0f).setDuration(FADE_MS).withEndAction { visibility = GONE }.start()
    }

    init {
        visibility = GONE
        isClickable = false
        isFocusable = false
    }

    fun show(icon: Icon, text: String = "") {
        this.icon = icon
        this.label = text
        removeCallbacks(hideRunnable)
        animate().cancel()
        alpha = 1f
        visibility = VISIBLE
        invalidate()
        postDelayed(hideRunnable, VISIBLE_MS)
    }

    fun hideNow() {
        removeCallbacks(hideRunnable)
        animate().cancel()
        visibility = GONE
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w < 2f || h < 2f || (icon == Icon.NONE && label.isEmpty())) return

        // Wysokość liter ~26% krótszego boku; całość nie szerzej niż 90% ekranu.
        var size = min(w, h) * 0.26f
        fun totalWidth(s: Float): Float {
            pText.textSize = s
            val textW = if (label.isEmpty()) 0f else pText.measureText(label)
            val iconW = if (icon == Icon.NONE) 0f else s * 0.95f
            val gap = if (textW > 0f && iconW > 0f) s * 0.22f else 0f
            return s * 0.45f * 2f + iconW + gap + textW
        }
        val needed = totalWidth(size)
        if (needed > w * 0.9f) size *= w * 0.9f / needed
        val total = totalWidth(size)
        pText.textSize = size

        val badgeH = size * 1.35f
        badge.set((w - total) / 2f, (h - badgeH) / 2f, (w + total) / 2f, (h + badgeH) / 2f)
        c.drawRoundRect(badge, size * 0.28f, size * 0.28f, pBadge)

        var x = badge.left + size * 0.45f
        if (icon != Icon.NONE) {
            val iconSize = size * 0.95f
            drawIcon(c, icon, x, badge.centerY() - iconSize / 2f, iconSize)
            x += iconSize + if (label.isNotEmpty()) size * 0.22f else 0f
        }
        if (label.isNotEmpty()) {
            val fm = pText.fontMetrics
            val baseline = badge.centerY() - (fm.ascent + fm.descent) / 2f
            c.drawText(label, x, baseline, pText)
        }
    }

    /** Ikony w siatce 24×24, skalowane do [size]. */
    private fun drawIcon(c: Canvas, which: Icon, left: Float, top: Float, size: Float) {
        val u = size / 24f
        fun X(v: Float) = left + v * u
        fun Y(v: Float) = top + v * u
        pStroke.strokeWidth = max(2f, 2.4f * u)
        when (which) {
            Icon.VOLUME_UP, Icon.VOLUME_DOWN -> {
                path.reset()
                path.moveTo(X(3f), Y(9f)); path.lineTo(X(7f), Y(9f)); path.lineTo(X(12f), Y(4.5f))
                path.lineTo(X(12f), Y(19.5f)); path.lineTo(X(7f), Y(15f)); path.lineTo(X(3f), Y(15f)); path.close()
                c.drawPath(path, pFill)
                oval.set(X(11f), Y(8f), X(19f), Y(16f))
                c.drawArc(oval, -50f, 100f, false, pStroke)
                if (which == Icon.VOLUME_UP) {
                    oval.set(X(8f), Y(3.5f), X(23f), Y(20.5f))
                    c.drawArc(oval, -50f, 100f, false, pStroke)
                }
            }
            Icon.RADIO -> {
                oval.set(X(2.5f), Y(8f), X(21.5f), Y(20.5f))
                c.drawRoundRect(oval, 2f * u, 2f * u, pStroke)
                c.drawLine(X(7f), Y(8f), X(16.5f), Y(3.5f), pStroke)
                c.drawCircle(X(15.5f), Y(14.2f), 2.6f * u, pStroke)
                c.drawLine(X(6f), Y(12.5f), X(10f), Y(12.5f), pStroke)
                c.drawLine(X(6f), Y(16f), X(10f), Y(16f), pStroke)
            }
            Icon.BLUETOOTH -> {
                path.reset()
                path.moveTo(X(6.5f), Y(7f)); path.lineTo(X(17f), Y(16.5f)); path.lineTo(X(12f), Y(21f))
                path.lineTo(X(12f), Y(3f)); path.lineTo(X(17f), Y(7.5f)); path.lineTo(X(6.5f), Y(17f))
                c.drawPath(path, pStroke)
            }
            Icon.HEART -> {
                path.reset()
                path.moveTo(X(12f), Y(21f))
                path.cubicTo(X(1.5f), Y(14f), X(2f), Y(4f), X(7.8f), Y(4f))
                path.cubicTo(X(10f), Y(4f), X(11.3f), Y(5.4f), X(12f), Y(6.9f))
                path.cubicTo(X(12.7f), Y(5.4f), X(14f), Y(4f), X(16.2f), Y(4f))
                path.cubicTo(X(22f), Y(4f), X(22.5f), Y(14f), X(12f), Y(21f))
                path.close()
                c.drawPath(path, pHeart)
            }
            Icon.PHOTO -> {
                oval.set(X(2.5f), Y(4.5f), X(21.5f), Y(19.5f))
                c.drawRoundRect(oval, 2f * u, 2f * u, pStroke)
                c.drawCircle(X(8.5f), Y(9.5f), 1.8f * u, pFill)
                path.reset()
                path.moveTo(X(21f), Y(15.5f)); path.lineTo(X(15.5f), Y(10.5f)); path.lineTo(X(7f), Y(19f))
                c.drawPath(path, pStroke)
            }
            Icon.SLEEP -> {
                c.drawCircle(X(12f), Y(12f), 8.8f * u, pStroke)
                path.reset()
                path.moveTo(X(12f), Y(7f)); path.lineTo(X(12f), Y(12f)); path.lineTo(X(15.5f), Y(14.2f))
                c.drawPath(path, pStroke)
            }
            Icon.REFRESH -> {
                oval.set(X(4f), Y(4f), X(20f), Y(20f))
                c.drawArc(oval, 0f, 300f, false, pStroke)
                // Grot na końcu łuku (kąt -60°), skierowany zgodnie z ruchem wskazówek zegara.
                path.reset()
                path.moveTo(X(19.0f), Y(6.8f)); path.lineTo(X(14.2f), Y(8.0f)); path.lineTo(X(17.4f), Y(1.9f))
                path.close()
                c.drawPath(path, pFill)
            }
            Icon.NONE -> Unit
        }
    }

    companion object {
        private const val VISIBLE_MS = 1_000L
        private const val FADE_MS = 150L
    }
}
