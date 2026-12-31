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
import kotlin.math.roundToInt

data class CropRect(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int
)

/**
 * Gemini-style full-screen Circle to Search canvas overlay:
 * - Renders the captured screen bitmap (when available) behind a subtle pelagic scrim
 * - Draws a glowing cyan-sapphire lasso/circle trail as the user circles or taps any element
 * - Computes the exact bitmap crop and screen-space bounding box on release
 */
class CircleToSearchOverlayView(
    context: Context,
    private val onRegionSelected: (RectF, Bitmap?) -> Unit,
    private val onCancel: () -> Unit
) : View(context) {

    companion object {
        /** Pure unit-testable mapping from view-space selection bounds to clamped bitmap pixel coordinates. */
        fun computeBitmapCropRect(
            boundsLeft: Float,
            boundsTop: Float,
            boundsRight: Float,
            boundsBottom: Float,
            viewWidth: Int,
            viewHeight: Int,
            bmpWidth: Int,
            bmpHeight: Int
        ): CropRect? {
            if (viewWidth <= 0 || viewHeight <= 0 || bmpWidth <= 0 || bmpHeight <= 0) return null
            val scaleX = bmpWidth.toFloat() / viewWidth.toFloat()
            val scaleY = bmpHeight.toFloat() / viewHeight.toFloat()
            val l = (boundsLeft * scaleX).roundToInt().coerceIn(0, bmpWidth - 1)
            val t = (boundsTop * scaleY).roundToInt().coerceIn(0, bmpHeight - 1)
            val r = (boundsRight * scaleX).roundToInt().coerceIn(l + 1, bmpWidth)
            val b = (boundsBottom * scaleY).roundToInt().coerceIn(t + 1, bmpHeight)
            val w = (r - l).coerceAtLeast(1)
            val h = (b - t).coerceAtLeast(1)
            return CropRect(l, t, w, h)
        }
    }

    private var screenshotBitmap: Bitmap? = null
    private val strokePath = Path()
    private val boundsRect = RectF()
    private var hasStroke = false
    private val cancelPillRect = RectF()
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
        // Hardware-accelerated glow strokes (no CPU software layer jank)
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

    private fun cropSelectedRegion(region: RectF): Bitmap? {
        val bmp = screenshotBitmap ?: return null
        if (bmp.isRecycled) return null
        val crop = computeBitmapCropRect(
            region.left, region.top, region.right, region.bottom,
            width, height, bmp.width, bmp.height
        ) ?: return null
        return runCatching {
            val softBmp = if (bmp.config == Bitmap.Config.HARDWARE) {
                bmp.copy(Bitmap.Config.ARGB_8888, false) ?: return null
            } else {
                bmp
            }
            val cropped = Bitmap.createBitmap(softBmp, crop.left, crop.top, crop.width, crop.height)
            // Downscale large crops to <= 720px max edge for fast thumbnail & visual search sharing
            val maxEdge = max(cropped.width, cropped.height)
            if (maxEdge > 720) {
                val ratio = 720f / maxEdge.toFloat()
                Bitmap.createScaledBitmap(
                    cropped,
                    (cropped.width * ratio).roundToInt().coerceAtLeast(1),
                    (cropped.height * ratio).roundToInt().coerceAtLeast(1),
                    true
                )
            } else {
                cropped
            }
        }.getOrNull()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = screenshotBitmap
        if (bmp != null && !bmp.isRecycled) {
            val dst = Rect(0, 0, width, height)
            canvas.drawBitmap(bmp, null, dst, null)
        }
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)

        val pillW = min(width * 0.86f, dp(320f))
        val pillH = dp(40f)
        val left = (width - pillW) * 0.5f
        val top = dp(58f)
        val pillRect = RectF(left, top, left + pillW, top + pillH)
        cancelPillRect.set(pillRect)
        canvas.drawRoundRect(pillRect, pillH * 0.5f, pillH * 0.5f, hintBgPaint)
        canvas.drawRoundRect(pillRect, pillH * 0.5f, pillH * 0.5f, hintBorderPaint)
        val textY = top + pillH * 0.5f - (hintTextPaint.descent() + hintTextPaint.ascent()) * 0.5f
        canvas.drawText("Circle or tap anything on screen · Tap here to cancel", width * 0.5f, textY, hintTextPaint)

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
                if (cancelPillRect.contains(x, y)) {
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
            MotionEvent.ACTION_CANCEL -> {
                resetSelection()
                return true
            }
            MotionEvent.ACTION_UP -> {
                val pad = dp(26f)
                if (boundsRect.width() < pad && boundsRect.height() < pad) {
                    boundsRect.set(startX - pad, startY - pad, startX + pad, startY + pad)
                } else {
                    boundsRect.inset(-dp(8f), -dp(8f))
                }
                val selected = RectF(boundsRect)
                val cropped = cropSelectedRegion(selected)
                val loc = IntArray(2)
                getLocationOnScreen(loc)
                val screenRegion = RectF(selected).apply {
                    offset(loc[0].toFloat(), loc[1].toFloat())
                }
                resetSelection()
                onRegionSelected(screenRegion, cropped)
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
