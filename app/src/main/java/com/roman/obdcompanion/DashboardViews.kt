package com.roman.obdcompanion

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import kotlin.math.min

/**
 * Dashboard illustrations drawn in code (v1.11.0, Roman: fuel tank
 * with %/liters/missing/km-remaining, battery with voltage and
 * charging). No assets, same style as CarStatusView. Values are
 * set by MainActivity; stale (last-known) draws dimmed.
 */
class FuelTankView(ctx: Context) : View(ctx) {
    /** 0..100, null = unknown. */
    var pct: Double? = null
    var stale: Boolean = false
    var textMain: Int = Color.parseColor("#14323A")
    var accent: Int = Color.parseColor("#0A5C5C")

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private fun dp(v: Float) = v * resources.displayMetrics.density

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        val alpha = if (stale) 150 else 255
        val tankW = min(w * 0.62f, dp(150f))
        val tankH = min(h * 0.78f, dp(120f))
        val left = (w - tankW) / 2f
        val top = (h - tankH) / 2f + dp(6f)
        val right = left + tankW
        val bottom = top + tankH
        val r = dp(14f)
        // Filler neck + cap.
        fill.color = Color.parseColor("#5FA8C6"); fill.alpha = alpha
        canvas.drawRoundRect(RectF(right - dp(34f), top - dp(14f),
            right - dp(10f), top + dp(4f)), dp(4f), dp(4f), fill)
        fill.color = Color.parseColor("#2E4A56")
        canvas.drawRoundRect(RectF(right - dp(38f), top - dp(20f),
            right - dp(6f), top - dp(12f)), dp(3f), dp(3f), fill)
        // Tank shell.
        fill.color = Color.parseColor("#DCEEF5"); fill.alpha = alpha
        canvas.drawRoundRect(RectF(left, top, right, bottom), r, r, fill)
        // Fuel fill from the bottom, clipped to the shell.
        val p = pct?.coerceIn(0.0, 100.0)
        if (p != null && p > 0) {
            val levelTop = bottom - (tankH * (p / 100.0)).toFloat()
            canvas.save()
            val clip = android.graphics.Path().apply {
                addRoundRect(RectF(left, top, right, bottom), r, r,
                    android.graphics.Path.Direction.CW)
            }
            canvas.clipPath(clip)
            fill.color = when {
                p < 15 -> Color.parseColor("#D9534F")
                p < 30 -> Color.parseColor("#E8A33D")
                else -> Color.parseColor("#2E9E6B")
            }
            fill.alpha = alpha
            canvas.drawRect(left, levelTop, right, bottom, fill)
            // Surface highlight.
            fill.color = Color.argb(70, 255, 255, 255)
            canvas.drawRect(left, levelTop, right, levelTop + dp(3f), fill)
            canvas.restore()
        }
        stroke.color = Color.parseColor("#4E93B4")
        stroke.strokeWidth = dp(2f); stroke.alpha = alpha
        canvas.drawRoundRect(RectF(left, top, right, bottom), r, r, stroke)
        // Quarter ticks on the side.
        stroke.strokeWidth = dp(1.5f)
        for (q in 1..3) {
            val y = bottom - tankH * q / 4f
            canvas.drawLine(right - dp(12f), y, right - dp(4f), y, stroke)
        }
        // Percent in the middle.
        text.textSize = dp(24f); text.color = textMain; text.alpha = alpha
        canvas.drawText(p?.let { "%.0f%%".format(it) } ?: "—",
            w / 2f, (top + bottom) / 2f + dp(8f), text)
    }
}

class BatteryView(ctx: Context) : View(ctx) {
    var voltage: Double? = null
    var charging: Boolean = false
    var stale: Boolean = false
    var textMain: Int = Color.parseColor("#14323A")

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private fun dp(v: Float) = v * resources.displayMetrics.density

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        val alpha = if (stale) 150 else 255
        val batW = min(w * 0.72f, dp(170f))
        val batH = min(h * 0.58f, dp(86f))
        val left = (w - batW) / 2f
        val top = (h - batH) / 2f + dp(8f)
        val right = left + batW
        val bottom = top + batH
        val r = dp(10f)
        // Terminals: - on the left, + on the right.
        fill.color = Color.parseColor("#2E4A56"); fill.alpha = alpha
        canvas.drawRoundRect(RectF(left + dp(14f), top - dp(12f),
            left + dp(38f), top + dp(2f)), dp(3f), dp(3f), fill)
        canvas.drawRoundRect(RectF(right - dp(38f), top - dp(12f),
            right - dp(14f), top + dp(2f)), dp(3f), dp(3f), fill)
        text.textSize = dp(16f); text.color = textMain; text.alpha = alpha
        canvas.drawText("−", left + dp(26f), top - dp(16f), text)
        canvas.drawText("+", right - dp(26f), top - dp(16f), text)
        // Case.
        fill.color = Color.parseColor("#33424A"); fill.alpha = alpha
        canvas.drawRoundRect(RectF(left, top, right, bottom), r, r, fill)
        // Charge level inside.
        val frac = DashboardLogic.batteryFill(voltage)
        if (frac != null && frac > 0) {
            val inner = RectF(left + dp(6f), top + dp(6f),
                right - dp(6f), bottom - dp(6f))
            canvas.save()
            val clip = android.graphics.Path().apply {
                addRoundRect(inner, dp(6f), dp(6f),
                    android.graphics.Path.Direction.CW)
            }
            canvas.clipPath(clip)
            fill.color = when {
                charging -> Color.parseColor("#2E9E6B")
                frac < 0.25 -> Color.parseColor("#D9534F")
                frac < 0.55 -> Color.parseColor("#E8A33D")
                else -> Color.parseColor("#5FA8C6")
            }
            fill.alpha = alpha
            canvas.drawRect(inner.left, inner.top,
                inner.left + inner.width() * frac.toFloat(),
                inner.bottom, fill)
            canvas.restore()
        }
        stroke.color = Color.parseColor("#1E2A30")
        stroke.strokeWidth = dp(2f); stroke.alpha = alpha
        canvas.drawRoundRect(RectF(left, top, right, bottom), r, r, stroke)
        // Voltage / lightning in the middle.
        text.textSize = dp(22f); text.color = Color.WHITE; text.alpha = alpha
        val label = voltage?.let { "%.1fV".format(it) } ?: "—"
        canvas.drawText(if (charging) "⚡ $label" else label,
            w / 2f, (top + bottom) / 2f + dp(8f), text)
    }
}
