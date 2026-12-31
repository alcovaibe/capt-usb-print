package com.cryonum.captusbprint

import android.content.Context
import android.widget.Button
import android.widget.LinearLayout

internal class SheetChoices(context: Context) : LinearLayout(context) {
    var selectedItemPosition = 0
        private set
    var changed: (Int) -> Unit = {}

    init {
        listOf(1, 2, 4, 8).forEachIndexed { index, count ->
            addView(Button(context).apply {
                text = count.toString()
                contentDescription = context.getString(R.string.rd_per_sheet) + " " + count
                setOnClickListener { if (this@SheetChoices.isEnabled) setSelection(index) }
            }, LayoutParams(0, -2, 1f).apply { if (index > 0) marginStart = CaptUi.dp(context, 4) })
        }
        setSelection(0)
    }

    fun setSelection(position: Int) {
        require(position in 0..3)
        val different = position != selectedItemPosition
        selectedItemPosition = position
        for (i in 0 until childCount) {
            val button = getChildAt(i) as Button
            button.isSelected = i == position
            CaptUi.button(button, primary = button.isSelected)
            button.setPadding(0, CaptUi.dp(context, 8), 0, CaptUi.dp(context, 8))
        }
        if (different) changed(position)
    }
}
