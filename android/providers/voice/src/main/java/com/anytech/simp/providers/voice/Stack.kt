package com.anytech.simp.providers.voice

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.widget.LinearLayout

/** A vertical column with 16dp padding and 8dp gaps; the host app's theme styles the widgets in it. */
internal fun stack(context: Context): LinearLayout = LinearLayout(context).apply {
    val dp = context.resources.displayMetrics.density
    orientation = LinearLayout.VERTICAL
    setPadding((16 * dp).toInt(), (16 * dp).toInt(), (16 * dp).toInt(), (16 * dp).toInt())
    dividerDrawable = GradientDrawable().apply { setColor(Color.TRANSPARENT); setSize(0, (8 * dp).toInt()) }
    showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
}
