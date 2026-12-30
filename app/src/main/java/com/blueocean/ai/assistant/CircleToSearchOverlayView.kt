package com.blueocean.ai.assistant

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import kotlin.math.max
import kotlin.math.min

/**
 * Gemini-style full-screen Circle to Search canvas overlay:
 * - Renders the captured screen bitmap (when available) behind a subtle pelagic scrim
 * - Draws a glowing cyan-sapphire lasso/circle trail as the user circles or taps any element
 * - Computes the screen-space bounding box on release and passes it back for spatial text + web search
 */
class CircleToSearchOverlayView(
    context: Context,
    private val onRegionSelected: (RectF) -> Unit,
    private val onCancel: () -> Unit
) : View(context) {

    private var screenshotBitmap: Bitmap? = null
    private val strokePath = Path()
    private val boundsRect = RectF()
    private var hasStroke = false
    private var startX = 0f
    private var startY = 0f

    private fun dp(v: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics
    )

    private val scrimPaint = Paint().apply {
        color = Color.argb(120, 4, 12, 28)
        style = Paint.Style.FILL
    }

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 56, 189, 248)
        style = Paint.Style.STROKE
        strokeWidth = dp(12f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        maskFilter = BlurMaskFilter(dp(8f), BlurMaskFilter.Blur.NORMAL)
    }

    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#E0F2FE")
        style = Paint.Style.STROKE
        strokeWidth = dp(3.5f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val hintBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(225, 8, 22, 46)
        style = Paint.Style.FILL
    }

    private val hintBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 56, 189, 248)
        style = Paint.Style.STROKE
        strokeWidth = dp(1.2f)
    }

    private val hintTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(13.5f)
        textAlign = Paint.Align.CENTER
    }

    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null)
        isClickable = true
        isFocusable = true
    }

    fun setScreenshot(bitmap: Bitmap?) {
        screenshotBitmap = bitmap
        invalidate()
    }

    fun resetSelection() {
        strokePath.reset()
        boundsRect.setEmpty()
        hasStroke = false
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = screenshotBitmap
        if (bmp != null && !bmp.isRecycled) {
            val dst = Rect(0, 0, width, height)
            canvas.drawBitmap(bmp, null, dst, null)
        }
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)

        // Top floating instruction pill
        val pillW = min(width * 0.86f, dp(320f))
        val pillH = dp(40f)
        val left = (width - pillW) * 0.5f
        val top = dp(48f)
        val pillRect = RectF(left, top, left + pillW, top + pillH)
        canvas.drawRoundRect(pillRect, pillH * 0.5f, pillH * 0.5f, hintBgPaint)
        canvas.drawRoundRect(pillRect, pillH * 0.5f, pillH * 0.5f, hintBorderPaint)
        val textY = top + pillH * 0.5f - (hintTextPaint.descent() + hintTextPaint.ascent()) * 0.5f
        canvas.drawText("Circle or tap anything on screen", width * 0.5f, textY, hintTextPaint)

        if (hasStroke) {
            canvas.drawPath(strokePath, glowPaint)
            canvas.drawPath(strokePath, corePaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val x = event.x
        val y = event.y
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Tap on top pill cancels Circle to Search
                if (y < dp(105f)) {
                    resetSelection()
                    onCancel()
                    return true
                }
                strokePath.reset()
                strokePath.moveTo(x, y)
                startX = x
                startY = y
                boundsRect.set(x, y, x, y)
                hasStroke = true
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                strokePath.lineTo(x, y)
                boundsRect.left = min(boundsRect.left, x)
                boundsRect.top = min(boundsRect.top, y)
                boundsRect.right = max(boundsRect.right, x)
                boundsRect.bottom = max(boundsRect.bottom, y)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val pad = dp(26f)
                if (boundsRect.width() < pad && boundsRect.height() < pad) {
                    // Treat short tap as a targeted region around tap point
                    boundsRect.set(startX - pad, startY - pad, startX + pad, startY + pad)
                } else {
                    boundsRect.inset(-dp(8f), -dp(8f))
                }
                val selected = RectF(boundsRect)
                resetSelection()
                onRegionSelected(selected)
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
