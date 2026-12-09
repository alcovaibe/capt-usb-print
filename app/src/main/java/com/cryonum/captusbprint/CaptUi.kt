package com.cryonum.captusbprint

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.Window
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.WindowCompat

/** Flat utility-style native controls shared by the print screens. No printing or update logic. */
internal object CaptUi {
    fun dp(context: Context, n: Int) = (n * context.resources.displayMetrics.density + .5f).toInt()
    fun color(context: Context, id: Int) = context.getColor(id)
    @Suppress("DEPRECATION")
    fun systemBars(window: Window, context: Context) {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        window.isNavigationBarContrastEnforced = false
        val dark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }

    fun surface(context: Context, colorId: Int = R.color.ui_surface, radius: Int = 8) =
        GradientDrawable().apply {
            setColor(color(context, colorId)); cornerRadius = dp(context, radius).toFloat()
        }

    fun button(button: Button, primary: Boolean = false, flat: Boolean = false, icon: Int? = null,
               selected: Boolean = false) {
        val c = button.context
        val ink = color(c, when {
            primary -> R.color.ui_on_primary
            selected -> R.color.ui_on_selected
            else -> R.color.ui_ink
        })
        val fill = when {
            primary -> R.color.ui_primary
            selected -> R.color.ui_selected
            flat -> R.color.ui_background
            else -> R.color.ui_surface
        }
        val muted = color(c, R.color.ui_muted)
        val states = arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf())
        val background = GradientDrawable().apply {
            cornerRadius = dp(c, 8).toFloat()
            setColor(ColorStateList(states, intArrayOf(color(c, R.color.ui_surface), color(c, fill))))
        }
        button.backgroundTintList = null
        button.background = RippleDrawable(ColorStateList.valueOf(ink and 0x00ffffff or 0x24000000), background, null)
        button.setTextColor(ColorStateList(states, intArrayOf(muted, ink)))
        button.stateListAnimator = null
        button.elevation = 0f
        button.setAllCaps(false)
        button.textSize = 14f
        button.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        button.minHeight = dp(c, 48)
        button.minimumHeight = dp(c, 48)
        button.setPadding(dp(c, 16), dp(c, 10), dp(c, 16), dp(c, 10))
        if (flat || selected) button.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        if (icon != null) {
            button.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
            button.compoundDrawableTintList = ColorStateList(states, intArrayOf(muted, ink))
            button.compoundDrawablePadding = dp(c, 12)
        }
    }

    fun title(activity: Activity, title: Int, back: Boolean = true): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(activity, 56)
            if (back) addView(ImageButton(activity).apply {
                setImageResource(R.drawable.ui_ic_back)
                imageTintList = ColorStateList.valueOf(color(activity, R.color.ui_ink))
                contentDescription = activity.getString(R.string.ui_back)
                val value = android.util.TypedValue()
                activity.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, value, true)
                setBackgroundResource(value.resourceId)
                setOnClickListener { activity.finish() }
            }, LinearLayout.LayoutParams(dp(activity, 48), dp(activity, 48)))
            addView(TextView(activity).apply {
                setText(title); textSize = 22f
                setTextColor(color(activity, R.color.ui_ink))
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }

    fun divider(layout: LinearLayout) {
        layout.addView(View(layout.context).apply {
            setBackgroundColor(color(layout.context, R.color.ui_divider))
        }, LinearLayout.LayoutParams(-1, dp(layout.context, 1)))
    }

    fun section(text: TextView) {
        text.textSize = 14f
        text.setTextColor(color(text.context, R.color.ui_muted))
        text.setPadding(0, dp(text.context, 16), 0, dp(text.context, 4))
    }
}
