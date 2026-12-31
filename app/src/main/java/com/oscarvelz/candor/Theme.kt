package com.oscarvelz.candor

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.widget.SeekBar
import android.widget.TextView

/**
 * Candor design language: an editor's desk at night. Warm near-black
 * grounds in tonal steps (deep -> bg -> sunken -> card -> raised),
 * champagne-gold hairlines after the app icon (a gold eraser on black),
 * a serif voice for titles and a quiet sans for every control. No
 * shadows; depth comes from tone and 1dp lines. Every tappable surface
 * answers the finger with a gold ripple.
 */
object Pal {
    val bgDeep = Color.parseColor("#09080B")
    val bg = Color.parseColor("#0E0D11")
    val sunken = Color.parseColor("#141317")
    val card = Color.parseColor("#19181D")
    val raised = Color.parseColor("#222027")
    val border = Color.parseColor("#47D6B25E")        // gold hairline, 28%
    val borderQuiet = Color.parseColor("#1FEAD9B0")   // warm hairline, 12%
    val text = Color.parseColor("#F4EFE4")
    val textSecondary = Color.parseColor("#A39B8A")
    val textDisabled = Color.parseColor("#645F55")
    val accent = Color.parseColor("#D6B25E")          // champagne gold
    val accentBright = Color.parseColor("#EBD39A")
    val accentSoft = Color.parseColor("#26D6B25E")
    val accentPressed = Color.parseColor("#B8933F")
    val onAccent = Color.parseColor("#17130A")
    val ripple = Color.parseColor("#33EBD39A")
    val scrim = Color.parseColor("#CC09080B")
    val trackOff = Color.parseColor("#2E2C33")
    val danger = Color.parseColor("#C96A5E")
    val maskRed = Color.parseColor("#E5484D")
}

/** Two voices: a serif for titles (the editorial voice), a sans for controls. */
object Type {
    val display: Typeface = Typeface.create("serif", Typeface.NORMAL)
    val ui: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    val uiMedium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
}

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
fun Context.dpf(v: Float): Float = v * resources.displayMetrics.density

fun Context.cardBg(fill: Int, border: Int, radiusDp: Int = 20): GradientDrawable =
    GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        setStroke(dp(1), border)
    }

private fun Context.rippleMask(radiusDp: Int): GradientDrawable =
    GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(radiusDp).toFloat() }

/** A card ground that answers touch with a gold ripple clipped to its shape. */
fun Context.pressBg(fill: Int, border: Int, radiusDp: Int = 20): Drawable =
    RippleDrawable(ColorStateList.valueOf(Pal.ripple), cardBg(fill, border, radiusDp), rippleMask(radiusDp))

/** Bare ripple for icons that sit on a card already (no ground of their own). */
fun Context.pressBare(radiusDp: Int = 12): Drawable =
    RippleDrawable(ColorStateList.valueOf(Pal.ripple), null, rippleMask(radiusDp))

/** Status and navigation bars take the app's own ground, not the system default. */
fun Activity.dressWindow(barColor: Int = Pal.bg) {
    window.statusBarColor = barColor
    window.navigationBarColor = barColor
}

fun View.padAll(l: Int, t: Int, r: Int, b: Int) {
    setPadding(context.dp(l), context.dp(t), context.dp(r), context.dp(b))
}

fun TextView.tDisplay(size: Float = 32f) { setTextColor(Pal.text); textSize = size; typeface = Type.display }
fun TextView.tTitle() { setTextColor(Pal.text); textSize = 24f; typeface = Type.display }
fun TextView.tPanelTitle() { setTextColor(Pal.text); textSize = 21f; typeface = Type.display }
fun TextView.tCardTitle() { setTextColor(Pal.text); textSize = 15.5f; typeface = Type.uiMedium }
fun TextView.tBody() { setTextColor(Pal.text); textSize = 14f; typeface = Type.ui }
fun TextView.tSecondary() { setTextColor(Pal.textSecondary); textSize = 13f; typeface = Type.ui; setLineSpacing(0f, 1.15f) }
fun TextView.tSection() {
    setTextColor(Pal.accent); textSize = 10.5f
    typeface = Type.uiMedium; letterSpacing = 0.22f
}

fun SeekBar.tintSeek() {
    progressTintList = ColorStateList.valueOf(Pal.accent)
    progressBackgroundTintList = ColorStateList.valueOf(Pal.trackOff)
    thumbTintList = ColorStateList.valueOf(Pal.accentBright)
}

/** A tappable chip: selected = gold-soft ground + gold hairline + bright text. */
fun TextView.styleChip(selected: Boolean) {
    background = context.pressBg(if (selected) Pal.accentSoft else Pal.sunken, if (selected) Pal.accent else Pal.borderQuiet, 12)
    setTextColor(if (selected) Pal.accentBright else Pal.textSecondary)
    textSize = 13f
    typeface = if (selected) Type.uiMedium else Type.ui
    gravity = Gravity.CENTER
    minHeight = context.dp(44)
    setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
}

/** The filled gold action button: a soft vertical sheen, dark ink. */
fun TextView.styleGoldButton() {
    val fill = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Pal.accentBright, Pal.accent)).apply {
        cornerRadius = context.dp(14).toFloat()
    }
    background = RippleDrawable(ColorStateList.valueOf(Color.parseColor("#40000000")), fill, null)
    setTextColor(Pal.onAccent)
    textSize = 15f
    typeface = Type.uiMedium
    letterSpacing = 0.02f
    gravity = Gravity.CENTER
    minHeight = context.dp(46)
    setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(12))
}

/** The quiet outlined button. */
fun TextView.styleGhostButton() {
    background = context.pressBg(Pal.sunken, Pal.borderQuiet, 14)
    setTextColor(Pal.text)
    textSize = 14f
    typeface = Type.ui
    gravity = Gravity.CENTER
    minHeight = context.dp(46)
    setPadding(context.dp(14), context.dp(11), context.dp(14), context.dp(11))
}

/** Lay a row of buttons out flush: equal weights, a gap between, none after the last. */
fun Context.flushRow(row: android.widget.LinearLayout, gapDp: Int = 8) {
    for (i in 0 until row.childCount) {
        val lp = row.getChildAt(i).layoutParams as? android.widget.LinearLayout.LayoutParams ?: continue
        lp.rightMargin = if (i < row.childCount - 1) dp(gapDp) else 0
        lp.leftMargin = 0
    }
}
