package com.example.screentranslator

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import kotlin.math.max
import kotlin.math.min

data class TranslationBox(
    val rect: Rect,
    val text: String
)

class OverlayView(context: Context) : View(context) {

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(244, 14, 14, 22)
        style = Paint.Style.FILL
    }

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
    }

    private var boxes: List<TranslationBox> = emptyList()

    init {
        isClickable = false
        isLongClickable = false
        isFocusable = false
        isFocusableInTouchMode = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    // Никогда не перехватываем касания внутри самого View
    override fun onTouchEvent(event: MotionEvent?): Boolean = false

    fun setBoxes(newBoxes: List<TranslationBox>) {
        boxes = newBoxes
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (boxes.isEmpty() || width <= 0 || height <= 0) return

        val padX = dp(5f).toInt()
        val padY = dp(2f).toInt()
        val corner = dp(6f)
        val minW = dp(40f).toInt()
        val rectF = RectF()

        for (item in boxes) {
            val orig = item.rect
            val safeLeft = max(0, min(orig.left, width - minW))
            val maxAvailW = max(minW, width - safeLeft)
            val targetW = min(maxAvailW, max(orig.width(), (orig.width() * 1.18f).toInt()))
            val textW = max(24, targetW - padX * 2)

            var fontSize = min(sp(20f), max(sp(11f), orig.height() * 0.55f))
            val minFontSize = sp(9f)
            var layout = buildLayout(item.text, textW, fontSize)

            while (fontSize > minFontSize && layout.height > orig.height() * 1.3f) {
                fontSize -= sp(1f)
                layout = buildLayout(item.text, textW, fontSize)
            }

            var maxLineW = 0f
            for (i in 0 until layout.lineCount) {
                maxLineW = max(maxLineW, layout.getLineWidth(i))
            }

            val boxW = min(maxAvailW, max(orig.width(), maxLineW.toInt() + 1 + padX * 2))
            val boxH = max(orig.height(), layout.height + padY * 2)
            val drawLeft = max(0, min(safeLeft, width - boxW))
            val drawTop = max(0, min(orig.top, height - boxH))

            rectF.set(
                drawLeft.toFloat(),
                drawTop.toFloat(),
                (drawLeft + boxW).toFloat(),
                (drawTop + boxH).toFloat()
            )
            canvas.drawRoundRect(rectF, corner, corner, bgPaint)

            canvas.save()
            val textOffsetY = drawTop + padY + max(0f, (boxH - padY * 2 - layout.height) / 2f)
            canvas.translate((drawLeft + padX).toFloat(), textOffsetY)
            layout.draw(canvas)
            canvas.restore()
        }
    }

    private fun buildLayout(text: String, widthPx: Int, sizePx: Float): StaticLayout {
        textPaint.textSize = sizePx
        return StaticLayout.Builder.obtain(text, 0, text.length, textPaint, widthPx)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .build()
    }

    private fun dp(value: Float): Float {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)
    }

    private fun sp(value: Float): Float {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)
    }
}
