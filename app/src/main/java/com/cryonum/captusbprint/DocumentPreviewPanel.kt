package com.cryonum.captusbprint

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlin.math.roundToInt

/** Display-only card. The preview never submits print or USB commands. */
internal class DocumentPreviewPanel(context: Context) : LinearLayout(context) {
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private val inkColor = context.getColor(R.color.ui_ink)
    private val muted = context.getColor(R.color.ui_muted)
    private val image = ImageView(context).apply {
        adjustViewBounds = true
        scaleType = ImageView.ScaleType.FIT_CENTER
        setBackgroundColor(Color.WHITE)
        contentDescription = context.getString(R.string.preview_content)
    }
    private val spinner = ProgressBar(context)
    private val state = TextView(context).apply {
        textSize = 14f
        setTextColor(muted)
        gravity = Gravity.CENTER
    }
    private val previous = Button(context).apply {
        text = "‹"
        contentDescription = context.getString(R.string.preview_previous)
    }
    private val next = Button(context).apply {
        text = "›"
        contentDescription = context.getString(R.string.preview_next)
    }
    private val page = TextView(context).apply {
        textSize = 15f
        setTextColor(this@DocumentPreviewPanel.inkColor)
        gravity = Gravity.CENTER
    }
    private val canvas = FrameLayout(context)
    private var displayed: Bitmap? = null
    private var expanded = false
    private val expand = Button(context).apply {
        setText(R.string.ui_preview_expand)
        CaptUi.button(this, flat = true)
        visibility = View.GONE
    }
    private val navigation = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    var onPrevious: () -> Unit = {}
    var onNext: () -> Unit = {}

    init {
        orientation = VERTICAL
        visibility = View.GONE
        setPadding(dp(14), dp(14), dp(14), dp(12))
        background = GradientDrawable().apply {
            setColor(context.getColor(R.color.ui_surface))
            cornerRadius = dp(8).toFloat()
        }
        addView(TextView(context).apply {
            setText(R.string.preview_title)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(this@DocumentPreviewPanel.inkColor)
            letterSpacing = 0f
        })
        addView(TextView(context).apply {
            setText(R.string.preview_local)
            textSize = 12f
            setTextColor(muted)
            setPadding(0, dp(4), 0, dp(12))
        })
        canvas.apply {
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                setColor(context.getColor(R.color.ui_background))
                cornerRadius = dp(4).toFloat()
            }
        }
        image.elevation = 0f
        canvas.addView(image, FrameLayout.LayoutParams(-1, dp(220), Gravity.CENTER))
        canvas.addView(spinner, FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER))
        canvas.addView(state, FrameLayout.LayoutParams(-1, -2,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(12) })
        addView(canvas, LayoutParams(-1, dp(240)))
        addView(expand, LayoutParams(-1, -2))
        expand.setOnClickListener {
            expanded = !expanded
            expand.setText(if (expanded) R.string.ui_preview_collapse else R.string.ui_preview_expand)
            resizePreview()
        }
        canvas.addOnLayoutChangeListener { _, l, _, r, _, oldL, _, oldR, _ ->
            if (r - l != oldR - oldL) fitImage()
        }
        previous.setOnClickListener { onPrevious() }
        next.setOnClickListener { onNext() }
        navigation.addView(previous, LayoutParams(0, -2, 1f))
        navigation.addView(page, LayoutParams(0, -2, 2f))
        navigation.addView(next, LayoutParams(0, -2, 1f))
        addView(navigation)
        setLoading()
    }

    fun showDocument() { visibility = View.VISIBLE }

    fun setLoading() {
        expand.visibility = View.GONE
        spinner.visibility = View.VISIBLE
        state.setText(R.string.preview_loading)
        state.visibility = View.VISIBLE
        image.visibility = View.INVISIBLE
        previous.isEnabled = false
        next.isEnabled = false
    }

    fun showBitmap(bitmap: Bitmap, position: Int, total: Int, sheetLabel: String? = null) {
        displayed = bitmap
        resizePreview()
        expand.visibility = View.VISIBLE
        image.setImageBitmap(bitmap)
        image.visibility = View.VISIBLE
        spinner.visibility = View.GONE
        state.visibility = View.GONE
        navigation.visibility = if (total > 1 || sheetLabel != null) View.VISIBLE else View.GONE
        page.text = sheetLabel ?: context.getString(R.string.preview_page, position + 1, total)
        previous.contentDescription = context.getString(if (sheetLabel == null) R.string.preview_previous else R.string.document_preview_sheet_previous)
        next.contentDescription = context.getString(if (sheetLabel == null) R.string.preview_next else R.string.document_preview_sheet_next)
        previous.isEnabled = position > 0
        next.isEnabled = position < total - 1
    }

    private fun resizePreview() {
        val height = dp(if (expanded) 420 else 220)
        canvas.layoutParams = LayoutParams(-1, height + dp(20))
        fitImage()
    }

    private fun fitImage() {
        val bitmap = displayed ?: return
        if (bitmap.isRecycled) return
        val available = if (canvas.width > 0) canvas.width - canvas.paddingLeft - canvas.paddingRight
            else resources.displayMetrics.widthPixels - dp(82)
        val maxWidth = minOf(available.coerceAtLeast(1), dp(500))
        val maxHeight = dp(if (expanded) 420 else 220)
        val factor = minOf(maxWidth.toFloat() / bitmap.width, maxHeight.toFloat() / bitmap.height)
        image.layoutParams = FrameLayout.LayoutParams(
            (bitmap.width * factor).roundToInt().coerceAtLeast(1),
            (bitmap.height * factor).roundToInt().coerceAtLeast(1), Gravity.CENTER)
    }

    fun showError(message: String) {
        clearImage()
        image.visibility = View.INVISIBLE
        spinner.visibility = View.GONE
        state.text = message
        state.visibility = View.VISIBLE
        previous.isEnabled = false
        next.isEnabled = false
    }

    fun clearImage() {
        displayed = null
        expand.visibility = View.GONE
        image.setImageDrawable(null)
    }
}

