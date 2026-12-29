package com.roman.obdcompanion

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import kotlin.math.min

/**
 * Verified vehicle data on a top-down light-blue Kona illustration
 * (v1.10.0, Roman's request, like the cluster tyre-pressure screen):
 * TPMS at the four wheels (order validated against the cluster
 * 2026-12-28), outside temperature above the car, cabin temperature
 * inside it, oil temperature in the engine bay, fuel + odometer
 * below. Drawn in code, no assets. Physical left/right are the car's
 * (driver side left), matching the cluster, not RTL-mirrored.
 */
class CarStatusView(ctx: Context) : View(ctx) {

    /** FL, FR, RR, RL — same order as Tpms.decode. */
    var wheels: List<TpmsWheel>? = null
    var fuelText: String = "—"
    var odometerText: String = "—"
    var rangeText: String? = null
    var oilText: String = "—"
    var insideText: String = "—"
    var outsideText: String = "—"
    /** Last-known values while disconnected: drawn dimmed. */
    var stale: Boolean = false
    /** Change highlighting (v1.11.0): key -> color for values that
     *  just changed (wheel0..3, oil, inside, outside, fuel). */
    var highlight: Map<String, Int> = emptyMap()
    var textMain: Int = Color.parseColor("#14323A")
    var textSub: Int = Color.parseColor("#47636A")
    var accent: Int = Color.parseColor("#0A5C5C")

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val textPlain = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun dp(v: Float) = v * resources.displayMetrics.density

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        val alpha = if (stale) 150 else 255

        // Car geometry: front up, centered, room at the sides for
        // wheel values and above/below for temperature/fuel lines.
        val carW = min(w * 0.40f, dp(190f))
        val carH = min(h * 0.72f, carW * 2.05f)
        val cx = w / 2f
        val top = h * 0.13f
        val left = cx - carW / 2f
        val right = cx + carW / 2f
        val bottom = top + carH
        val u = carW / 100f // unit: 1% of car width

        drawOutsideTemp(canvas, cx, top - dp(14f), alpha)
        drawWheelsAndValues(canvas, left, right, top, bottom, u, alpha)
        drawBody(canvas, left, top, right, bottom, u)
        drawCabin(canvas, cx, top, carH, alpha)
        drawBottomLines(canvas, cx, bottom + dp(24f), alpha)
    }

    private fun drawOutsideTemp(canvas: Canvas, cx: Float, y: Float, alpha: Int) {
        text.textAlign = Paint.Align.CENTER
        text.textSize = dp(17f)
        text.color = highlight["outside"] ?: textMain; text.alpha = alpha
        canvas.drawText("חוץ  $outsideText", cx, y, text)
    }

    private fun drawWheelsAndValues(canvas: Canvas, left: Float, right: Float,
                                    top: Float, bottom: Float, u: Float, alpha: Int) {
        val carH = bottom - top
        val wheelW = 11f * u; val wheelH = carH * 0.135f
        val frontY = top + carH * 0.16f
        val rearY = top + carH * 0.72f
        // (wheel rect, label anchor x, align, wheel index)
        val spots = listOf(
            Triple(RectF(left - wheelW * 0.72f, frontY, left + wheelW * 0.28f, frontY + wheelH), true, 0),
            Triple(RectF(right - wheelW * 0.28f, frontY, right + wheelW * 0.72f, frontY + wheelH), false, 1),
            Triple(RectF(right - wheelW * 0.28f, rearY, right + wheelW * 0.72f, rearY + wheelH), false, 2),
            Triple(RectF(left - wheelW * 0.72f, rearY, left + wheelW * 0.28f, rearY + wheelH), true, 3)
        )
        for ((rect, isLeft, idx) in spots) {
            // Tire + hub.
            fill.color = Color.parseColor("#20262A"); fill.alpha = 255
            canvas.drawRoundRect(rect, 4f * u, 4f * u, fill)
            fill.color = Color.parseColor("#9FB3BA")
            canvas.drawRoundRect(RectF(rect.centerX() - 2.2f * u, rect.centerY() - wheelH * 0.22f,
                rect.centerX() + 2.2f * u, rect.centerY() + wheelH * 0.22f), 2f * u, 2f * u, fill)
            // Value beside the wheel, like the cluster screen.
            val wheel = wheels?.getOrNull(idx)
            val anchorX = if (isLeft) rect.left - dp(8f) else rect.right + dp(8f)
            val align = if (isLeft) Paint.Align.RIGHT else Paint.Align.LEFT
            text.textAlign = align; text.textSize = dp(21f)
            text.color = highlight["wheel$idx"] ?: textMain; text.alpha = alpha
            val psi = when {
                wheel == null -> "—"
                !wheel.hasValue -> "ישן"
                else -> "%.0f".format(wheel.psi)
            }
            canvas.drawText(psi, anchorX, rect.centerY() + dp(2f), text)
            textPlain.textAlign = align; textPlain.textSize = dp(12f)
            textPlain.color = textSub; textPlain.alpha = alpha
            val sub = when {
                wheel == null -> "PSI"
                !wheel.hasValue -> "אין נתון"
                wheel.sleeping -> "%.2f bar · %d° · ישן".format(wheel.bar, wheel.tempC)
                else -> "%.2f bar · %d°".format(wheel.bar, wheel.tempC)
            }
            canvas.drawText(sub, anchorX, rect.centerY() + dp(19f), textPlain)
            if (wheel != null && wheel.hasValue) {
                textPlain.textSize = dp(11f)
                canvas.drawText("PSI", anchorX, rect.centerY() - dp(16f), textPlain)
            }
        }
    }

    private fun drawBody(canvas: Canvas, left: Float, top: Float,
                         right: Float, bottom: Float, u: Float) {
        val carH = bottom - top
        // Shadow.
        fill.color = Color.argb(46, 0, 0, 0)
        canvas.drawRoundRect(RectF(left + 3f * u, top + 4f * u, right + 3f * u, bottom + 4f * u),
            26f * u, 26f * u, fill)
        // Body: light-blue Kona-like hatchback/SUV silhouette.
        val body = Path().apply {
            moveTo(left + 18f * u, top + carH * 0.015f)
            quadTo(left + 50f * u, top - carH * 0.012f, right - 18f * u, top + carH * 0.015f)
            quadTo(right - 2f * u, top + carH * 0.05f, right - 1f * u, top + carH * 0.16f)
            lineTo(right - 1f * u, top + carH * 0.84f)
            quadTo(right - 2f * u, top + carH * 0.96f, right - 16f * u, bottom - carH * 0.008f)
            quadTo(left + 50f * u, bottom + carH * 0.012f, left + 16f * u, bottom - carH * 0.008f)
            quadTo(left + 2f * u, top + carH * 0.96f, left + 1f * u, top + carH * 0.84f)
            lineTo(left + 1f * u, top + carH * 0.16f)
            quadTo(left + 2f * u, top + carH * 0.05f, left + 18f * u, top + carH * 0.015f)
            close()
        }
        fill.color = Color.parseColor("#7EC8E3"); fill.alpha = 255
        canvas.drawPath(body, fill)
        stroke.color = Color.parseColor("#4E93B4"); stroke.strokeWidth = 1.6f * u; stroke.alpha = 255
        canvas.drawPath(body, stroke)
        // Hood lines + grille + headlights.
        stroke.color = Color.parseColor("#5FA8C6"); stroke.strokeWidth = 1.1f * u
        canvas.drawLine(left + 16f * u, top + carH * 0.055f, left + 22f * u, top + carH * 0.20f, stroke)
        canvas.drawLine(right - 16f * u, top + carH * 0.055f, right - 22f * u, top + carH * 0.20f, stroke)
        fill.color = Color.parseColor("#2E4A56")
        canvas.drawRoundRect(RectF(left + 34f * u, top + carH * 0.018f, right - 34f * u,
            top + carH * 0.045f), 3f * u, 3f * u, fill)
        fill.color = Color.parseColor("#FFF3C4")
        canvas.drawRoundRect(RectF(left + 7f * u, top + carH * 0.030f, left + 24f * u,
            top + carH * 0.062f), 3f * u, 3f * u, fill)
        canvas.drawRoundRect(RectF(right - 24f * u, top + carH * 0.030f, right - 7f * u,
            top + carH * 0.062f), 3f * u, 3f * u, fill)
        // Mirrors.
        fill.color = Color.parseColor("#5FA8C6")
        canvas.drawRoundRect(RectF(left - 7f * u, top + carH * 0.295f, left + 3f * u,
            top + carH * 0.335f), 3f * u, 3f * u, fill)
        canvas.drawRoundRect(RectF(right - 3f * u, top + carH * 0.295f, right + 7f * u,
            top + carH * 0.335f), 3f * u, 3f * u, fill)
        // Glasshouse: windshield, roof, rear window.
        fill.color = Color.parseColor("#274B5C")
        val glass = Path().apply {
            moveTo(left + 15f * u, top + carH * 0.285f)
            quadTo(left + 50f * u, top + carH * 0.205f, right - 15f * u, top + carH * 0.285f)
            lineTo(right - 12f * u, top + carH * 0.70f)
            quadTo(left + 50f * u, top + carH * 0.775f, left + 12f * u, top + carH * 0.70f)
            close()
        }
        canvas.drawPath(glass, fill)
        fill.color = Color.parseColor("#8FD2EC")
        canvas.drawRoundRect(RectF(left + 17f * u, top + carH * 0.335f, right - 17f * u,
            top + carH * 0.655f), 12f * u, 12f * u, fill)
        // Roof rails.
        stroke.color = Color.parseColor("#4E93B4"); stroke.strokeWidth = 1.8f * u
        canvas.drawLine(left + 20f * u, top + carH * 0.35f, left + 20f * u, top + carH * 0.64f, stroke)
        canvas.drawLine(right - 20f * u, top + carH * 0.35f, right - 20f * u, top + carH * 0.64f, stroke)
        // Door shut lines + handles.
        stroke.color = Color.parseColor("#5FA8C6"); stroke.strokeWidth = 1.0f * u
        canvas.drawLine(left + 2f * u, top + carH * 0.52f, left + 11f * u, top + carH * 0.52f, stroke)
        canvas.drawLine(right - 11f * u, top + carH * 0.52f, right - 2f * u, top + carH * 0.52f, stroke)
        // Tail lights + rear bumper line.
        fill.color = Color.parseColor("#D9534F")
        canvas.drawRoundRect(RectF(left + 8f * u, bottom - carH * 0.052f, left + 26f * u,
            bottom - carH * 0.026f), 3f * u, 3f * u, fill)
        canvas.drawRoundRect(RectF(right - 26f * u, bottom - carH * 0.052f, right - 8f * u,
            bottom - carH * 0.026f), 3f * u, 3f * u, fill)
        // Wheel-arch cladding hints.
        stroke.color = Color.parseColor("#2E4A56"); stroke.strokeWidth = 2.4f * u
        canvas.drawArc(RectF(left - 2f * u, top + carH * 0.135f, left + 16f * u,
            top + carH * 0.325f), 90f, 180f, false, stroke)
        canvas.drawArc(RectF(right - 16f * u, top + carH * 0.135f, right + 2f * u,
            top + carH * 0.325f), 270f, 180f, false, stroke)
        canvas.drawArc(RectF(left - 2f * u, top + carH * 0.695f, left + 16f * u,
            top + carH * 0.885f), 90f, 180f, false, stroke)
        canvas.drawArc(RectF(right - 16f * u, top + carH * 0.695f, right + 2f * u,
            top + carH * 0.885f), 270f, 180f, false, stroke)
    }

    private fun drawCabin(canvas: Canvas, cx: Float, top: Float, carH: Float, alpha: Int) {
        // Oil temperature in the engine bay.
        text.textAlign = Paint.Align.CENTER
        text.textSize = dp(14f); text.color = Color.parseColor("#14404F"); text.alpha = alpha
        canvas.drawText("שמן מנוע", cx, top + carH * 0.125f, text)
        text.textSize = dp(18f)
        text.color = highlight["oil"] ?: Color.parseColor("#14404F")
        canvas.drawText(oilText, cx, top + carH * 0.125f + dp(21f), text)
        // Cabin temperature on the roof.
        text.color = Color.parseColor("#14404F")
        text.textSize = dp(14f)
        canvas.drawText("פנים", cx, top + carH * 0.465f, text)
        text.textSize = dp(22f)
        text.color = highlight["inside"] ?: Color.parseColor("#14404F")
        canvas.drawText(insideText, cx, top + carH * 0.465f + dp(26f), text)
    }

    private fun drawBottomLines(canvas: Canvas, cx: Float, y: Float, alpha: Int) {
        text.textAlign = Paint.Align.CENTER
        text.textSize = dp(17f)
        text.color = highlight["fuel"] ?: textMain; text.alpha = alpha
        val fuelLine = "דלק  $fuelText" + (rangeText?.let { "  ·  טווח $it" } ?: "")
        canvas.drawText(fuelLine, cx, y, text)
        textPlain.textAlign = Paint.Align.CENTER
        textPlain.textSize = dp(14f); textPlain.color = textSub; textPlain.alpha = alpha
        canvas.drawText(odometerText, cx, y + dp(22f), textPlain)
    }
}
