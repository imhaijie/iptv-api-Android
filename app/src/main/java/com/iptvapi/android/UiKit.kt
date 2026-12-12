package com.iptvapi.android

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Small programmatic UI kit (no AndroidX): dark 10-foot friendly widgets with
 * strong D-pad focus highlights for TV and compact spacing on phones.
 */
class Ui(val context: Context) {
    val tv: Boolean = run {
        val mode = context.getSystemService(Context.UI_MODE_SERVICE) as android.app.UiModeManager
        mode.currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
            context.packageManager.hasSystemFeature("android.software.leanback")
    }

    private val density = context.resources.displayMetrics.density
    private val scaled = context.resources.displayMetrics.scaledDensity

    fun dp(value: Int): Int = (value * density).toInt()

    /** Text size in sp with a floor for comfortable reading on a TV across the room. */
    fun sp(value: Float): Float = if (tv) value * 1.15f + 2f else value

    fun sizeSp(value: Float): Float = value * scaled

    private fun rounded(fill: Int, stroke: Int, strokeWidth: Int, radius: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(fill)
            if (strokeWidth > 0) setStroke(strokeWidth, stroke)
        }

    fun focusBackground(normal: Int, focused: Int, stroke: Int = 0): StateListDrawable {
        val radius = dp(8).toFloat()
        val drawable = StateListDrawable()
        drawable.addState(intArrayOf(android.R.attr.state_focused), rounded(focused, Color.WHITE, dp(2), radius))
        drawable.addState(intArrayOf(), rounded(normal, stroke, if (stroke != 0) dp(1) else 0, radius))
        return drawable
    }

    fun cardBackground(fill: Int, stroke: Int): android.graphics.drawable.Drawable =
        rounded(fill, stroke, dp(1), dp(12).toFloat())

    fun text(value: CharSequence, size: Float, color: Int, bold: Boolean = false, gravity: Int = Gravity.START): TextView =
        TextView(context).apply {
            text = value
            setTextColor(color)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (tv) size * 1.12f + 2f else size)
            if (bold) typeface = android.graphics.Typeface.DEFAULT_BOLD
            this.gravity = gravity
            setPadding(0, dp(2), 0, dp(2))
        }

    fun button(label: CharSequence, onClick: (View) -> Unit): Button = Button(context).apply {
        text = label
        isAllCaps = false
        isFocusable = true
        background = focusBackground(Color.parseColor("#1A222C"), Color.parseColor("#234A3B"), Color.parseColor("#2A3441"))
        setTextColor(Color.parseColor("#EEF4FA"))
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, sp(14f))
        stateListAnimator = null
        minHeight = dp(if (tv) 48 else 44)
        minWidth = dp(if (tv) 120 else 96)
        setPadding(dp(14), dp(6), dp(14), dp(6))
        setOnFocusChangeListener { v, hasFocus -> scale(v, hasFocus) }
        setOnClickListener(onClick)
    }

    /** Accent variant used for the primary action. */
    fun primaryButton(label: CharSequence, onClick: (View) -> Unit): Button {
        val button = button(label, onClick)
        button.background = focusBackground(Color.parseColor("#14663F"), Color.parseColor("#2EEA8B"), 0)
        button.setTextColor(Color.parseColor("#EEF4FA"))
        return button
    }

    fun scale(view: View, focused: Boolean) {
        if (!tv) return
        val target = if (focused) 1.06f else 1f
        view.animate().scaleX(target).scaleY(target).setDuration(120).start()
    }

    fun card(content: View): FrameLayout = FrameLayout(context).apply {
        background = cardBackground(Color.parseColor("#151B23"), Color.parseColor("#2A3441"))
        val pad = dp(if (tv) 18 else 12)
        setPadding(pad, pad, pad, pad)
        addView(content)
    }

    fun section(title: CharSequence): TextView = text(title, 13f, Color.parseColor("#8A98A8")).apply {
        setPadding(dp(4), dp(if (tv) 14 else 10), 0, dp(4))
    }

    fun column(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    fun row(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    fun chip(label: CharSequence): TextView = text(label, 12f, Color.parseColor("#8A98A8")).apply {
        background = cardBackground(Color.parseColor("#1A222C"), Color.parseColor("#2A3441"))
        setPadding(dp(12), dp(6), dp(12), dp(6))
    }

    fun scroll(content: View, topPadding: Int = if (tv) 20 else 10): android.widget.ScrollView =
        android.widget.ScrollView(context).apply {
            isFillViewport = true
            addView(content)
            setPadding(0, dp(topPadding), 0, dp(24))
            clipToPadding = false
        }

    fun divider(): View = View(context).apply {
        setBackgroundColor(Color.parseColor("#2A3441"))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply { topMargin = dp(8); bottomMargin = dp(8) }
    }

    fun tableRow(values: List<CharSequence>, colors: List<Int> = emptyList()): LinearLayout {
        val row = row()
        val weights = listOf(1.3f, 1f, 0.7f, 0.8f, 0.8f, 0.8f)
        values.forEachIndexed { index, value ->
            val cell = text(value, 12f, colors.getOrElse(index) { Color.parseColor("#EEF4FA") })
            cell.maxLines = 1
            cell.ellipsize = TextUtils.TruncateAt.END
            cell.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weights.getOrElse(index) { 1f })
            row.addView(cell)
        }
        row.setPadding(0, dp(4), 0, dp(4))
        return row
    }
}
