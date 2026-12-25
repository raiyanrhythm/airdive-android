package com.airdive.agent.accessibility

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.Base64
import com.airdive.agent.model.UiNodeSnapshot
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * Scales captured screenshots for low latency/token usage and optionally paints
 * Set-of-Mark numbered badges on interactive UI elements.
 */
object SetOfMarkRenderer {

    fun encodeScreenshot(
        source: Bitmap,
        screenWidth: Int,
        screenHeight: Int,
        nodes: List<UiNodeSnapshot>,
        drawBadges: Boolean,
        maxDimension: Int,
        jpegQuality: Int
    ): String {
        val longest = max(source.width, source.height).coerceAtLeast(1)
        val scale = min(1f, maxDimension.toFloat() / longest.toFloat())
        val targetW = (source.width * scale).toInt().coerceAtLeast(1)
        val targetH = (source.height * scale).toInt().coerceAtLeast(1)

        val scaled = if (scale < 0.99f) {
            Bitmap.createScaledBitmap(source, targetW, targetH, true)
        } else {
            source.copy(Bitmap.Config.ARGB_8888, true)
        }

        val mutable = if (scaled.isMutable) scaled else {
            val copy = scaled.copy(Bitmap.Config.ARGB_8888, true)
            if (scaled !== source) scaled.recycle()
            copy
        }

        try {
            if (drawBadges && nodes.isNotEmpty() && screenWidth > 0 && screenHeight > 0) {
                paintBadges(mutable, screenWidth, screenHeight, nodes)
            }
            val out = ByteArrayOutputStream()
            mutable.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(40, 92), out)
            return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } finally {
            if (mutable !== source) {
                mutable.recycle()
            }
        }
    }

    private fun paintBadges(
        bitmap: Bitmap,
        screenWidth: Int,
        screenHeight: Int,
        nodes: List<UiNodeSnapshot>
    ) {
        val canvas = Canvas(bitmap)
        val sx = bitmap.width.toFloat() / screenWidth.toFloat()
        val sy = bitmap.height.toFloat() / screenHeight.toFloat()

        val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.argb(170, 56, 189, 248) // Cyan-400
        }
        val editableBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
            color = Color.argb(210, 167, 139, 250) // Violet-400
        }
        val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.argb(225, 11, 18, 33)
        }
        val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = (bitmap.width * 0.022f).coerceIn(13f, 20f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }

        val placed = mutableListOf<RectF>()
        for (node in nodes) {
            // Scrolling needs no target, and a list's badge would cover the one of its first row.
            if (!node.isClickable && !node.isEditable) continue
            val left = node.left * sx
            val top = node.top * sy
            val right = node.right * sx
            val bottom = node.bottom * sy
            if (right - left < 8f || bottom - top < 8f) continue

            canvas.drawRect(left, top, right, bottom, if (node.isEditable) editableBoxPaint else boxPaint)

            val label = node.id.toString()
            val textW = pillTextPaint.measureText(label)
            val textH = pillTextPaint.textSize
            val padX = 5f
            val padY = 3f
            val pillLeft = left.coerceIn(0f, (bitmap.width - textW - padX * 2).coerceAtLeast(0f))
            val pillTop = top.coerceIn(0f, (bitmap.height - textH - padY * 2).coerceAtLeast(0f))
            val pillRect = RectF(pillLeft, pillTop, pillLeft + textW + padX * 2, pillTop + textH + padY * 2)
            // A hidden number makes the AI tap the wrong thing, so slide past badges already there.
            while (placed.any { RectF.intersects(it, pillRect) } && pillRect.right + pillRect.width() < bitmap.width) {
                pillRect.offset(pillRect.width() + 2f, 0f)
            }
            placed.add(pillRect)

            canvas.drawRoundRect(pillRect, 4f, 4f, pillBgPaint)
            canvas.drawText(label, pillRect.left + padX, pillRect.top + textH, pillTextPaint)
        }
    }
}
