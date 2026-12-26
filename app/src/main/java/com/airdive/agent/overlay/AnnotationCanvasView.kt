package com.airdive.agent.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import com.airdive.agent.model.OverlayAnnotation
import kotlin.math.min
import kotlin.math.sin

/**
 * Full-screen, touch-passthrough overlay canvas that draws Skydive-style on-screen
 * pointers, element highlight boxes, floating notes, and animated tap ripples.
 */
class AnnotationCanvasView(context: Context) : View(context) {

    init {
        visibility = INVISIBLE
    }

    private var annotations: List<OverlayAnnotation> = emptyList()
    private var hiddenForCapture = false
    private val screenOrigin = IntArray(2)
    private val density = resources.displayMetrics.density

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
    }

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 9f * density
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(232, 10, 15, 28)
    }

    private val pillBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 13.5f * density
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    private val noteTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 14f * density
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }

    fun updateAnnotations(items: List<OverlayAnnotation>) {
        annotations = items
        updateVisibility()
        invalidate()
    }

    fun setHidden(hidden: Boolean) {
        hiddenForCapture = hidden
        updateVisibility()
    }

    /** A full-screen window with nothing on it still gets in the way of other apps, so take it away. */
    private fun updateVisibility() {
        visibility = if (hiddenForCapture || annotations.isEmpty()) INVISIBLE else VISIBLE
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (annotations.isEmpty()) return

        // Marks use display coordinates. This window may start below a status bar or camera cutout.
        getLocationOnScreen(screenOrigin)
        canvas.translate(-screenOrigin[0].toFloat(), -screenOrigin[1].toFloat())

        val now = SystemClock.uptimeMillis()
        var needsAnimation = false

        for (item in annotations) {
            when (item) {
                is OverlayAnnotation.HighlightBox -> {
                    drawHighlightBox(canvas, item, now)
                    needsAnimation = true
                }
                is OverlayAnnotation.PointerCallout -> {
                    drawPointer(canvas, item, now)
                    needsAnimation = true
                }
                is OverlayAnnotation.FloatingNote -> {
                    drawFloatingNote(canvas, item)
                }
                is OverlayAnnotation.TapRipple -> {
                    val ageMs = System.currentTimeMillis() - item.createdAtMs
                    if (ageMs in 0..750L) {
                        drawTapRipple(canvas, item, ageMs / 750f)
                        needsAnimation = true
                    }
                }
            }
        }

        if (needsAnimation) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawHighlightBox(canvas: Canvas, box: OverlayAnnotation.HighlightBox, now: Long) {
        val baseColor = parseColorSafe(box.colorHex, Color.parseColor("#38BDF8"))
        val pulse = (0.5f + 0.5f * sin(now / 260.0)).toFloat()
        val rect = RectF(box.leftPx, box.topPx, box.rightPx, box.bottomPx)
        val radius = 14f * density

        // Subtle tinted fill
        fillPaint.color = Color.argb((26 + 22 * pulse).toInt(), Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
        canvas.drawRoundRect(rect, radius, radius, fillPaint)

        // Outer soft glow
        glowPaint.color = Color.argb((65 + 45 * pulse).toInt(), Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
        canvas.drawRoundRect(rect, radius, radius, glowPaint)

        // Crisp border
        strokePaint.color = baseColor
        strokePaint.strokeWidth = 3f * density
        canvas.drawRoundRect(rect, radius, radius, strokePaint)

        if (box.label.isNotBlank()) {
            val labelY = if (rect.top > 48f * density) rect.top - 10f * density else rect.bottom + 34f * density
            drawCalloutPill(canvas, box.label, rect.centerX(), labelY, baseColor)
        }
    }

    private fun drawPointer(canvas: Canvas, pointer: OverlayAnnotation.PointerCallout, now: Long) {
        val baseColor = parseColorSafe(pointer.colorHex, Color.parseColor("#A78BFA"))
        val pulse = (0.5f + 0.5f * sin(now / 220.0)).toFloat()
        val cx = pointer.xPx
        val cy = pointer.yPx

        // Pulsing target ring
        strokePaint.color = Color.argb((120 + 110 * pulse).toInt(), Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
        strokePaint.strokeWidth = 2.5f * density
        canvas.drawCircle(cx, cy, (14f + 10f * pulse) * density, strokePaint)

        // Glowing dot
        fillPaint.color = baseColor
        canvas.drawCircle(cx, cy, 6f * density, fillPaint)

        // Stylized Skydive cursor arrow pointing to (cx, cy)
        val arrow = Path().apply {
            moveTo(cx, cy)
            lineTo(cx + 8f * density, cy + 28f * density)
            lineTo(cx + 15f * density, cy + 19f * density)
            lineTo(cx + 26f * density, cy + 18f * density)
            close()
        }
        fillPaint.color = baseColor
        canvas.drawPath(arrow, fillPaint)
        strokePaint.color = Color.WHITE
        strokePaint.strokeWidth = 1.8f * density
        canvas.drawPath(arrow, strokePaint)

        if (pointer.label.isNotBlank()) {
            drawCalloutPill(canvas, pointer.label, cx + 18f * density, cy + 48f * density, baseColor)
        }
    }

    private fun drawFloatingNote(canvas: Canvas, note: OverlayAnnotation.FloatingNote) {
        val accent = parseColorSafe(note.colorHex, Color.parseColor("#38BDF8"))
        val maxWidth = (width * 0.78f).coerceAtLeast(180f * density)
        val padH = 14f * density
        val padV = 11f * density
        val lines = wrapText(note.text, noteTextPaint, maxWidth - padH * 2).take(5)
        if (lines.isEmpty()) return

        val lineHeight = noteTextPaint.fontSpacing
        val textWidth = lines.maxOf { noteTextPaint.measureText(it) }
        val cardW = min(maxWidth, textWidth + padH * 2 + 8f * density)
        val cardH = lines.size * lineHeight + padV * 2

        val centerX = (note.xPx ?: (width * 0.5f)).coerceIn(cardW / 2f + 12f * density, (width - cardW / 2f - 12f * density).coerceAtLeast(cardW / 2f))
        val topY = (note.yPx ?: (height * 0.14f)).coerceIn(48f * density, (height - cardH - 120f * density).coerceAtLeast(48f * density))

        val rect = RectF(centerX - cardW / 2f, topY, centerX + cardW / 2f, topY + cardH)
        canvas.drawRoundRect(rect, 16f * density, 16f * density, pillBgPaint)

        pillBorderPaint.color = accent
        canvas.drawRoundRect(rect, 16f * density, 16f * density, pillBorderPaint)

        // Left accent bar
        fillPaint.color = accent
        canvas.drawRoundRect(
            RectF(rect.left + 6f * density, rect.top + 10f * density, rect.left + 9.5f * density, rect.bottom - 10f * density),
            2f * density,
            2f * density,
            fillPaint
        )

        var y = rect.top + padV - noteTextPaint.ascent()
        for (line in lines) {
            canvas.drawText(line, rect.left + padH + 6f * density, y, noteTextPaint)
            y += lineHeight
        }
    }

    private fun drawTapRipple(canvas: Canvas, ripple: OverlayAnnotation.TapRipple, progress: Float) {
        val alpha = ((1f - progress) * 230).toInt().coerceIn(0, 255)
        val radius = (12f + 36f * progress) * density
        strokePaint.color = Color.argb(alpha, 56, 189, 248)
        strokePaint.strokeWidth = 3f * density
        canvas.drawCircle(ripple.xPx, ripple.yPx, radius, strokePaint)

        fillPaint.color = Color.argb((alpha * 0.35f).toInt(), 56, 189, 248)
        canvas.drawCircle(ripple.xPx, ripple.yPx, radius * 0.55f, fillPaint)
    }

    private fun drawCalloutPill(canvas: Canvas, text: String, anchorX: Float, anchorY: Float, accent: Int) {
        val trimmed = text.take(44)
        val padH = 12f * density
        val padV = 7f * density
        val textW = textPaint.measureText(trimmed)
        val pillW = textW + padH * 2
        val pillH = textPaint.textSize + padV * 2

        val left = (anchorX - pillW / 2f).coerceIn(10f * density, (width - pillW - 10f * density).coerceAtLeast(10f * density))
        val top = (anchorY - pillH).coerceIn(36f * density, (height - pillH - 24f * density).coerceAtLeast(36f * density))
        val rect = RectF(left, top, left + pillW, top + pillH)

        canvas.drawRoundRect(rect, pillH / 2f, pillH / 2f, pillBgPaint)
        pillBorderPaint.color = accent
        canvas.drawRoundRect(rect, pillH / 2f, pillH / 2f, pillBorderPaint)
        canvas.drawText(trimmed, rect.left + padH, rect.top + padV - textPaint.ascent() * 0.85f, textPaint)
    }

    private fun wrapText(text: String, paint: Paint, maxWidth: Float): List<String> {
        val words = text.trim().split(Regex("\\s+"))
        if (words.isEmpty()) return emptyList()
        val lines = mutableListOf<String>()
        var current = StringBuilder()
        for (word in words) {
            val candidate = if (current.isEmpty()) word else "$current $word"
            if (paint.measureText(candidate) <= maxWidth) {
                current = StringBuilder(candidate)
            } else {
                if (current.isNotEmpty()) lines.add(current.toString())
                current = StringBuilder(word)
            }
        }
        if (current.isNotEmpty()) lines.add(current.toString())
        return lines
    }

    private fun parseColorSafe(hex: String, fallback: Int): Int =
        runCatching { Color.parseColor(hex) }.getOrDefault(fallback)
}
