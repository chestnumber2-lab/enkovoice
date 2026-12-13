package com.voicetranslate.enko

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.AttributeSet
import android.view.View
import kotlin.math.max
import kotlin.math.min

/**
 * Draws the English translation on top of each detected Korean text block,
 * like Google Lens. Boxes are given in image pixels and mapped to the view
 * using either "fill" (centre-crop, same as the live camera preview) or
 * "fit" (whole image visible, used for gallery photos).
 */
class TranslationOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    data class Block(val box: Rect, val korean: String)

    private var blocks: List<Block> = emptyList()
    private var imageWidth = 0
    private var imageHeight = 0

    /** true = centre-crop mapping (camera), false = fit-centre mapping (gallery). */
    var fillMode = true

    /** When false, the translations are hidden so the original text is visible. */
    var showTranslations = true
        set(value) { field = value; invalidate() }

    /** Returns the English for a Korean block, or null while it is still being translated. */
    var lookup: (String) -> String? = { null }

    private val density = resources.displayMetrics.density
    private val minText = 9f * density
    private val maxText = 26f * density
    private val pad = 4f * density

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(238, 250, 250, 250)
    }
    private val pendingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 30, 91, 184)
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(17, 17, 17)
    }

    fun setResults(newBlocks: List<Block>, width: Int, height: Int) {
        blocks = newBlocks
        imageWidth = width
        imageHeight = height
        invalidate()
    }

    fun clear() {
        blocks = emptyList()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (imageWidth == 0 || imageHeight == 0 || blocks.isEmpty()) return

        val sx = width.toFloat() / imageWidth
        val sy = height.toFloat() / imageHeight
        val scale = if (fillMode) max(sx, sy) else min(sx, sy)
        val dx = (width - imageWidth * scale) / 2f
        val dy = (height - imageHeight * scale) / 2f

        for (block in blocks) {
            val r = RectF(
                block.box.left * scale + dx,
                block.box.top * scale + dy,
                block.box.right * scale + dx,
                block.box.bottom * scale + dy
            )
            val english = lookup(block.korean)
            if (english == null || !showTranslations) {
                // Outline only: shows where Korean was found (translation pending or hidden).
                canvas.drawRoundRect(r, 6f * density, 6f * density, pendingPaint)
                continue
            }
            drawTranslation(canvas, r, english)
        }
    }

    private fun drawTranslation(canvas: Canvas, box: RectF, text: String) {
        val boxWidth = max(box.width(), 70f * density)
        val innerWidth = (boxWidth - 2 * pad).toInt().coerceAtLeast(1)

        // Start with a size that suits the box height, then shrink until the text fits.
        var size = (box.height() * 0.6f).coerceIn(minText, maxText)
        var layout = makeLayout(text, size, innerWidth)
        while (layout.height > box.height() - 2 * pad && size > minText) {
            size = max(minText, size * 0.9f)
            layout = makeLayout(text, size, innerWidth)
        }

        // If it still doesn't fit, let the label grow downwards.
        val bg = RectF(
            box.left,
            box.top,
            box.left + boxWidth,
            max(box.bottom, box.top + layout.height + 2 * pad)
        )
        canvas.drawRoundRect(bg, 6f * density, 6f * density, bgPaint)
        canvas.save()
        canvas.translate(bg.left + pad, bg.top + pad)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun makeLayout(text: String, size: Float, width: Int): StaticLayout {
        textPaint.textSize = size
        return StaticLayout.Builder.obtain(text, 0, text.length, textPaint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .build()
    }
}
