package com.guardianshield.child.util

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** Peças visuais das telas escuras (bloqueio, Meu tempo, Personalizar, menus). */
object Ui {
    const val BG = "#0C0A09"
    const val CARD = "#1C1917"
    const val MENU = "#27242B"
    const val MUTED = "#A8A29E"
    const val DANGER = "#E11D48"

    fun dp(c: Context, v: Number): Int = (v.toFloat() * c.resources.displayMetrics.density).toInt()

    fun accent(c: Context): Int = GuardianPrefs.themeColors(c).first

    fun col(hex: String): Int = Color.parseColor(hex)

    fun shape(c: Context, color: Int, radius: Number, stroke: Int = 0, strokeWidth: Number = 1) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(c, radius).toFloat()
            if (stroke != 0) setStroke(dp(c, strokeWidth), stroke)
        }

    fun ripple(c: Context, color: Int, radius: Number, stroke: Int = 0) =
        RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), shape(c, color, radius, stroke), shape(c, Color.WHITE, radius))

    fun lp(w: Int = ViewGroup.LayoutParams.MATCH_PARENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT, weight: Float = 0f) =
        LinearLayout.LayoutParams(w, h, weight)

    const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT

    fun <T : View> T.margins(c: Context, left: Number = 0, top: Number = 0, right: Number = 0, bottom: Number = 0): T {
        val p = (layoutParams as? LinearLayout.LayoutParams) ?: lp()
        p.setMargins(dp(c, left), dp(c, top), dp(c, right), dp(c, bottom))
        layoutParams = p
        return this
    }

    fun text(c: Context, value: CharSequence, size: Float, color: Int = Color.WHITE, bold: Boolean = false, center: Boolean = false) =
        TextView(c).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            if (center) gravity = Gravity.CENTER
            layoutParams = lp()
        }

    fun icon(c: Context, res: Int, tint: Int, size: Number = 20) = ImageView(c).apply {
        setImageResource(res)
        setColorFilter(tint)
        layoutParams = lp(dp(c, size), dp(c, size))
    }

    fun column(c: Context) = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; layoutParams = lp() }

    fun row(c: Context) = LinearLayout(c).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = lp()
    }

    /** Botão centralizado, com ícone opcional. */
    fun button(c: Context, label: String, iconRes: Int = 0, bg: Int = 0x0DFFFFFF, stroke: Int = 0x1FFFFFFF,
               color: Int = Color.WHITE, onClick: () -> Unit) = row(c).apply {
        gravity = Gravity.CENTER
        minimumHeight = dp(c, 52)
        setPadding(dp(c, 16), dp(c, 9), dp(c, 16), dp(c, 9))
        background = ripple(c, bg, 18, stroke)
        isClickable = true
        isFocusable = true
        contentDescription = label
        if (iconRes != 0) addView(icon(c, iconRes, color).margins(c, right = 10))
        addView(text(c, label, 15.5f, color, bold = true, center = true).apply { layoutParams = lp(WRAP) })
        setOnClickListener { onClick() }
    }

    /** Linha com ícone, título e explicação (opções de desbloqueio, tarefas, ajustes). */
    fun option(c: Context, iconRes: Int, title: String, sub: String?, bg: Int = 0x0DFFFFFF,
               stroke: Int = 0x1FFFFFFF, trailing: View? = null, onClick: (() -> Unit)? = null) = row(c).apply {
        minimumHeight = dp(c, 62)
        setPadding(dp(c, 16), dp(c, 11), dp(c, 16), dp(c, 11))
        background = if (onClick != null) ripple(c, bg, 18, stroke) else shape(c, bg, 18, stroke)
        if (iconRes != 0) addView(icon(c, iconRes, accent(c), 24).margins(c, right = 14))
        addView(column(c).apply {
            layoutParams = lp(0, weight = 1f)
            addView(text(c, title, 15f, bold = true))
            if (sub != null) addView(text(c, sub, 12.5f, col(MUTED)))
        })
        if (trailing != null) addView(trailing)
        if (onClick != null) {
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }
}
