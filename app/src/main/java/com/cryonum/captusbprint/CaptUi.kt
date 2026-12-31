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

    fun surface(context: Context, colorId: Int = R.color.ui_surface, radius: Int = 16) =
        GradientDrawable().apply {
            setColor(color(context, colorId)); cornerRadius = dp(context, radius).toFloat()
        }

    fun button(button: Button, primary: Boolean = false, flat: Boolean = false, icon: Int? = null,
               selected: Boolean = false) {
        val c = button.context
        val ink = color(c, when {
            primary -> R.color.ui_on_primary
            selected -> R.color.ui_on_selected
            else -> R.color.ui_primary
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
            cornerRadius = dp(c, 16).toFloat()
            if (!primary && !flat && !selected) setStroke(dp(c, 1), color(c, R.color.ui_divider))
            setColor(ColorStateList(states, intArrayOf(color(c, R.color.ui_paper), if (flat) Color.TRANSPARENT else color(c, fill))))
        }
        button.backgroundTintList = null
        button.background = RippleDrawable(ColorStateList.valueOf(ink and 0x00ffffff or 0x24000000), background, null)
        button.setTextColor(ColorStateList(states, intArrayOf(muted, ink)))
        button.stateListAnimator = null
        button.elevation = 0f
        button.setAllCaps(false)
        button.setSingleLine(false)
        button.ellipsize = null
        button.textSize = 16f
        button.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        button.minWidth = dp(c, 48)
        button.minimumWidth = dp(c, 48)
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
                setText(title); textSize = 24f; isAccessibilityHeading = true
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

    fun column(c: Context) = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }

    fun card(c: Context, fill: Int = R.color.ui_surface, edge: Int = R.color.ui_divider) =
        column(c).apply {
            background = surface(c, fill).apply { setStroke(dp(c, 1), color(c, edge)) }
            setPadding(dp(c, 16), dp(c, 12), dp(c, 16), dp(c, 12))
        }

    fun gap(c: Context, top: Int = 8) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(c, top) }

    fun label(c: Context, value: CharSequence, icon: Int = 0, tone: Int = R.color.ui_ink,
              small: Boolean = false, bold: Boolean = false) = TextView(c).apply {
        text = value
        textSize = if (small) 14f else 16f
        setTextColor(color(c, tone))
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(0, dp(c, 4), 0, dp(c, 4))
        gravity = Gravity.CENTER_VERTICAL
        if (icon != 0) {
            setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
            compoundDrawableTintList = ColorStateList.valueOf(color(c, tone))
            compoundDrawablePadding = dp(c, 8)
        }
    }

    fun icon(c: Context, res: Int, description: Int, click: () -> Unit) = ImageButton(c).apply {
        setImageResource(res)
        imageTintList = ColorStateList.valueOf(color(c, R.color.ui_ink))
        contentDescription = c.getString(description)
        val attr = android.util.TypedValue()
        c.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, attr, true)
        setBackgroundResource(attr.resourceId)
        minimumHeight = dp(c, 48)
        minimumWidth = dp(c, 48)
        layoutParams = LinearLayout.LayoutParams(dp(c, 48), dp(c, 48))
        setOnClickListener { click() }
    }

    fun action(c: Context, title: Int, primary: Boolean = false, icon: Int? = null,
               click: () -> Unit) = Button(c).apply {
        setText(title)
        button(this, primary = primary, icon = icon)
        setOnClickListener { click() }
    }

    fun row(b: Button, icon: Int = 0, arrow: Int = R.drawable.ui_ic_next) {
        val c = b.context
        button(b, flat = true)
        b.setTextColor(color(c, R.color.ui_ink))
        b.setPadding(0, dp(c, 12), 0, dp(c, 12))
        b.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, arrow, 0)
        b.compoundDrawableTintList = ColorStateList.valueOf(color(c, R.color.ui_primary))
        b.compoundDrawablePadding = dp(c, 8)
    }

    fun fold(parent: LinearLayout, title: Int, content: View, opened: Boolean = false): Button {
        val c = parent.context
        val control = Button(c).apply { setText(title) }
        fun show(open: Boolean) {
            content.visibility = if (open) View.VISIBLE else View.GONE
            row(control, arrow = if (open) R.drawable.ui_ic_down else R.drawable.ui_ic_next)
            control.isSelected = open
            androidx.core.view.ViewCompat.setStateDescription(control, c.getString(
                if (open) R.string.rd_expanded else R.string.rd_collapsed))
        }
        control.setOnClickListener { show(content.visibility != View.VISIBLE) }
        parent.addView(control)
        parent.addView(content)
        show(opened)
        return control
    }

    fun copies(c: Context, field: android.widget.EditText) = LinearLayout(c).apply {
        gravity = Gravity.CENTER_VERTICAL
        val caption = label(c, c.getString(R.string.rd_copies))
        if (c.resources.configuration.fontScale > 1.3f || c.resources.configuration.screenWidthDp < 350) {
            orientation = LinearLayout.VERTICAL
            addView(caption)
        } else addView(caption, LinearLayout.LayoutParams(0, -2, 1f))
        val controls = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL }
        fun step(delta: Int) {
            if (field.isEnabled) field.setText(((field.text.toString().toIntOrNull()?.coerceIn(1,20) ?: 1)
                + delta).coerceIn(1,20).toString())
        }
        controls.addView(icon(c, R.drawable.ui_ic_minus, R.string.rd_less) { step(-1) })
        field.gravity = Gravity.CENTER
        field.contentDescription = caption.text
        field.minimumHeight = dp(c, 48)
        controls.addView(field, LinearLayout.LayoutParams(dp(c, 64), -2))
        controls.addView(icon(c, R.drawable.ui_ic_plus, R.string.rd_more_copies) { step(1) })
        addView(controls, LinearLayout.LayoutParams(-2, -2))
    }
}
