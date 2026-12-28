package com.kazumaproject.markdownhelperkeyboard.lemino

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import kotlin.math.min

/**
 * VoiceBubble 本体の浮遊バブル（BubbleCanvasView）と同じデザイン・状態表現を
 * キーボード上部バー用のコンパクトな円形ボタンとして描画する View。
 *
 * - 待機中: 青→紫グラデーション + 白いロボット顔アイコン
 * - 録音中: 赤グラデーション + 声量パルス + 白いロボット顔アイコン
 * - 処理中: ティール→青グラデーション + 白い "..."
 */
class LeminoVoiceBubbleIconView(context: Context) : View(context) {

    enum class VisualState {
        IDLE,
        RECORDING,
        PROCESSING,
    }

    private var state: VisualState = VisualState.IDLE
    private var level: Float = 0f

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillIconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private var cachedKey: Int = -1
    private var cachedW: Float = -1f
    private var cachedH: Float = -1f
    private var cachedGradient: LinearGradient? = null

    private fun getGradient(key: Int, w: Float, h: Float, startColor: Int, endColor: Int): LinearGradient {
        val existing = cachedGradient
        if (existing != null && cachedKey == key && cachedW == w && cachedH == h) {
            return existing
        }
        return LinearGradient(0f, 0f, w, h, startColor, endColor, Shader.TileMode.CLAMP).also {
            cachedKey = key
            cachedW = w
            cachedH = h
            cachedGradient = it
        }
    }

    fun updateState(nextState: VisualState, amplitude: Int = 0) {
        state = nextState
        level = if (nextState == VisualState.RECORDING) {
            (amplitude / 16000f).coerceIn(0f, 1f)
        } else {
            0f
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val r = min(w, h) / 2f - 2f
        if (r <= 0f) return

        when (state) {
            VisualState.RECORDING -> {
                bgPaint.shader = getGradient(1, w, h, COLOR_REC_START, COLOR_REC_END)
                canvas.drawCircle(cx, cy, r * (0.90f + level * 0.10f), bgPaint)
            }

            VisualState.PROCESSING -> {
                bgPaint.shader = getGradient(2, w, h, COLOR_PROC_START, COLOR_PROC_END)
                canvas.drawCircle(cx, cy, r, bgPaint)
            }

            VisualState.IDLE -> {
                bgPaint.shader = getGradient(3, w, h, COLOR_IDLE_START, COLOR_IDLE_END)
                canvas.drawCircle(cx, cy, r, bgPaint)
            }
        }

        if (state == VisualState.PROCESSING) {
            textPaint.textSize = w * 0.30f
            canvas.drawText("...", cx, cy + textPaint.textSize * 0.30f, textPaint)
            return
        }

        // VoiceBubble と同じロボット顔アイコン
        iconPaint.strokeWidth = (w * 0.068f).coerceAtLeast(1.8f)
        val s = w * 0.24f
        canvas.drawLine(cx, cy - s * 1.1f, cx, cy - s * 0.65f, iconPaint)
        canvas.drawCircle(cx, cy - s * 1.18f, s * 0.14f, fillIconPaint)
        val rect = RectF(cx - s * 0.95f, cy - s * 0.65f, cx + s * 0.95f, cy + s * 0.78f)
        canvas.drawRoundRect(rect, s * 0.38f, s * 0.38f, iconPaint)
        canvas.drawCircle(cx - s * 0.34f, cy + s * 0.02f, s * 0.15f, fillIconPaint)
        canvas.drawCircle(cx + s * 0.34f, cy + s * 0.02f, s * 0.15f, fillIconPaint)
        canvas.drawLine(cx - s * 0.3f, cy + s * 0.44f, cx + s * 0.3f, cy + s * 0.44f, iconPaint)
    }

    companion object {
        private val COLOR_IDLE_START = Color.parseColor("#2563EB")
        private val COLOR_IDLE_END = Color.parseColor("#7C3AED")
        private val COLOR_REC_START = Color.parseColor("#EF4444")
        private val COLOR_REC_END = Color.parseColor("#DC2626")
        private val COLOR_PROC_START = Color.parseColor("#0F766E")
        private val COLOR_PROC_END = Color.parseColor("#0284C7")
    }
}
