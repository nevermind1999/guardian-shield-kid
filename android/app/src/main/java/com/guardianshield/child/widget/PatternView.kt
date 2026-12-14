package com.guardianshield.child.widget

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

/** Grade 3x3 de desenhar padrão. Devolve os pontos tocados como "14789" (1 = canto de cima à esquerda). */
@SuppressLint("ViewConstructor")
class PatternView(context: Context, private val accent: Int, private val onDone: (String) -> Unit) : View(context) {
    private val picked = mutableListOf<Int>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private var fingerX = -1f
    private var fingerY = -1f

    private fun cell() = min(width, height) / 3f
    private fun cx(i: Int) = cell() * (i % 3) + cell() / 2
    private fun cy(i: Int) = cell() * (i / 3) + cell() / 2

    override fun onDraw(canvas: Canvas) {
        if (picked.isNotEmpty()) {
            val path = Path()
            picked.forEachIndexed { n, i -> if (n == 0) path.moveTo(cx(i), cy(i)) else path.lineTo(cx(i), cy(i)) }
            if (fingerX >= 0) path.lineTo(fingerX, fingerY)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 5 * density
            paint.strokeCap = Paint.Cap.ROUND
            paint.strokeJoin = Paint.Join.ROUND
            paint.color = accent
            paint.alpha = 200
            canvas.drawPath(path, paint)
        }
        paint.style = Paint.Style.FILL
        for (i in 0..8) {
            val on = i in picked
            paint.color = if (on) accent else 0x8CFFFFFF.toInt()
            canvas.drawCircle(cx(i), cy(i), (if (on) 13 else 8) * density, paint)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                picked.clear()
                add(event.x, event.y)
            }
            MotionEvent.ACTION_MOVE -> add(event.x, event.y)
            MotionEvent.ACTION_UP -> {
                fingerX = -1f
                val result = picked.joinToString("") { (it + 1).toString() }
                invalidate()
                if (result.isNotEmpty()) postDelayed({ picked.clear(); invalidate(); onDone(result) }, 120)
            }
            MotionEvent.ACTION_CANCEL -> { picked.clear(); fingerX = -1f; invalidate() }
        }
        return true
    }

    private fun add(x: Float, y: Float) {
        fingerX = x
        fingerY = y
        for (i in 0..8) {
            if (i !in picked && hypot(x - cx(i), y - cy(i)) < cell() * 0.32f) {
                picked.add(i)
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            }
        }
        invalidate()
    }
}
