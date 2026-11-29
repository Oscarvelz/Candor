package com.oscarvelz.candor

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.SeekBar
import android.widget.TextView

/**
 * Candor design language: fine gold line work on near black, following the
 * app icon (a gold eraser on black). Cards with a 1dp border, no shadows,
 * tonal steps background -> sunken -> card -> raised.
 */
object Pal {
    val bg = Color.parseColor("#100F13")
    val bgDeep = Color.parseColor("#0B0A0E")
    val card = Color.parseColor("#1B1A21")
    val raised = Color.parseColor("#23222B")
    val sunken = Color.parseColor("#17161C")
    val border = Color.parseColor("#3AD4AF37")
    val borderQuiet = Color.parseColor("#26E3C878")
    val text = Color.parseColor("#F2EEE3")
    val textSecondary = Color.parseColor("#A79F8D")
    val textDisabled = Color.parseColor("#6B6659")
    val accent = Color.parseColor("#D4AF37")
    val accentBright = Color.parseColor("#E3C878")
    val accentSoft = Color.parseColor("#2ED4AF37")
    val accentPressed = Color.parseColor("#B8912B")
    val trackOff = Color.parseColor("#3A383F")
    val danger = Color.parseColor("#C96A5E")
    val maskRed = Color.parseColor("#E5484D")
}

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
fun Context.dpf(v: Float): Float = v * resources.displayMetrics.density

fun Context.cardBg(fill: Int, border: Int, radiusDp: Int = 20): GradientDrawable =
    GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        setStroke(dp(1), border)
    }

fun View.padAll(l: Int, t: Int, r: Int, b: Int) {
    setPadding(context.dp(l), context.dp(t), context.dp(r), context.dp(b))
}

fun TextView.tTitle() { setTextColor(Pal.text); textSize = 24f; setTypeface(typeface, android.graphics.Typeface.BOLD) }
fun TextView.tCardTitle() { setTextColor(Pal.text); textSize = 16f; setTypeface(typeface, android.graphics.Typeface.BOLD) }
fun TextView.tBody() { setTextColor(Pal.text); textSize = 14f }
fun TextView.tSecondary() { setTextColor(Pal.textSecondary); textSize = 13f }
fun TextView.tSection() {
    setTextColor(Pal.accentBright); textSize = 11f
    setTypeface(typeface, android.graphics.Typeface.BOLD); letterSpacing = 0.18f
}

fun SeekBar.tintSeek() {
    progressTintList = ColorStateList.valueOf(Pal.accent)
    progressBackgroundTintList = ColorStateList.valueOf(Pal.trackOff)
    thumbTintList = ColorStateList.valueOf(Pal.accentBright)
}

/** A tappable chip: selected = accent-soft ground + accent border + bright text. */
fun TextView.styleChip(selected: Boolean) {
    background = context.cardBg(if (selected) Pal.accentSoft else Pal.sunken, if (selected) Pal.accent else Pal.borderQuiet, 12)
    setTextColor(if (selected) Pal.accentBright else Pal.textSecondary)
    textSize = 13f
    gravity = Gravity.CENTER
    setPadding(context.dp(10), context.dp(9), context.dp(10), context.dp(9))
}

/** The filled gold action button. */
fun TextView.styleGoldButton() {
    background = GradientDrawable().apply {
        setColor(Pal.accent); cornerRadius = context.dp(14).toFloat()
    }
    setTextColor(Color.parseColor("#141318"))
    textSize = 15f
    setTypeface(typeface, android.graphics.Typeface.BOLD)
    gravity = Gravity.CENTER
    setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(12))
}

/** The quiet outlined button. */
fun TextView.styleGhostButton() {
    background = context.cardBg(Pal.sunken, Pal.borderQuiet, 14)
    setTextColor(Pal.text)
    textSize = 14f
    gravity = Gravity.CENTER
    setPadding(context.dp(14), context.dp(11), context.dp(14), context.dp(11))
}
