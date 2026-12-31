package com.guardianshield.child.widget

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.os.Build
import android.util.AttributeSet
import android.util.Log
import android.view.View
import androidx.appcompat.widget.AppCompatImageView
import com.guardianshield.child.R

/**
 * Mascote em 3D. Anima no Android 9 ou mais novo; antes disso, ou com as animações do
 * sistema desligadas, mostra a figura parada. Só gasta processamento enquanto está na tela.
 * Enfeite: o leitor de tela pula.
 */
class MascotView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : AppCompatImageView(context, attrs) {
    var clip: Clip? = null
        private set

    init {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        scaleType = ScaleType.FIT_CENTER
    }

    constructor(context: Context, clip: Clip) : this(context) { show(clip) }

    fun show(next: Clip) {
        if (next == clip) return
        clip = next
        val moving = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && ValueAnimator.areAnimatorsEnabled() && try {
            val drawable = ImageDecoder.decodeDrawable(ImageDecoder.createSource(resources, next.moving))
            setImageDrawable(drawable)
            (drawable as? AnimatedImageDrawable)?.start()
            true
        } catch (e: Exception) {
            Log.w("GuardianShield", "Mascote sem animação: ${e.message}")
            false
        }
        if (!moving) setImageResource(next.still)
    }

    enum class Clip(val moving: Int, val still: Int) {
        OLA(R.raw.m_ola, R.drawable.m_ola),
        PAUSA(R.raw.m_pausa, R.drawable.m_pausa),
        DORMINDO(R.raw.m_dormindo, R.drawable.m_dormindo),
        ESTUDANDO(R.raw.m_estudando, R.drawable.m_estudando),
        PENSANDO(R.raw.m_pensando, R.drawable.m_pensando),
        COMEMORANDO(R.raw.m_comemorando, R.drawable.m_comemorando),
        GANHOU(R.raw.m_ganhou, R.drawable.m_ganhou),
        OPS(R.raw.m_ops, R.drawable.m_ops),
        TOCANDO(R.raw.m_tocando, R.drawable.m_tocando),
        TEMPO(R.raw.m_tempo, R.drawable.m_tempo),
        PARADO(R.raw.m_parado, R.drawable.m_parado),
        PROTEGENDO(R.raw.m_protegendo, R.drawable.m_protegendo)
    }
}
