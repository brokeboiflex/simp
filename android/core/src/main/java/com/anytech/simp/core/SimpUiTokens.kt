package com.anytech.simp.core

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import androidx.annotation.AttrRes
import kotlin.math.abs

/**
 * Resolves SIMP DayNight stone tokens from theme attributes so provider modules (:providers:voice,
 * :providers:sms) and :app share identical light/dark colors and avatar palettes.
 */
object SimpUiTokens {
    data class Palette(
        val background: Int,
        val card: Int,
        val muted: Int,
        val foreground: Int,
        val mutedForeground: Int,
        val primary: Int,
        val primaryForeground: Int,
        val border: Int,
        val inputFill: Int,
        val cardRing: Int,
        val destructive: Int,
        val statusOk: Int,
        val statusWarn: Int,
        val callGreen: Int,
        val callGreenForeground: Int,
        val declineRed: Int,
        val declineRedForeground: Int,
        val isDark: Boolean,
    )

    data class AvatarColors(val bg: Int, val fg: Int)

    private val darkAvatars = listOf(
        AvatarColors(Color.parseColor("#4A251B"), Color.parseColor("#FED7AA")), // rust
        AvatarColors(Color.parseColor("#4A3519"), Color.parseColor("#FDE68A")), // amber
        AvatarColors(Color.parseColor("#1F3A2E"), Color.parseColor("#A7F3D0")), // sage
        AvatarColors(Color.parseColor("#263142"), Color.parseColor("#BFDBFE")), // slate
        AvatarColors(Color.parseColor("#3B3531"), Color.parseColor("#F5F5F4")), // stone
    )

    private val lightAvatars = listOf(
        AvatarColors(Color.parseColor("#FFEDD5"), Color.parseColor("#9A3412")), // rust
        AvatarColors(Color.parseColor("#FEF3C7"), Color.parseColor("#92400E")), // amber
        AvatarColors(Color.parseColor("#D1FAE5"), Color.parseColor("#065F46")), // sage
        AvatarColors(Color.parseColor("#DBEAFE"), Color.parseColor("#1E40AF")), // slate
        AvatarColors(Color.parseColor("#E7E5E4"), Color.parseColor("#1C1917")), // stone
    )

    @JvmStatic
    fun isDark(context: Context): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    @JvmStatic
    fun of(context: Context): Palette {
        val dark = isDark(context)
        return Palette(
            background = attrColor(context, R.attr.simpBackgroundColor, if (dark) 0xFF0C0A09.toInt() else 0xFFFFFFFF.toInt()),
            card = attrColor(context, R.attr.simpCardColor, if (dark) 0xFF1C1917.toInt() else 0xFFFFFFFF.toInt()),
            muted = attrColor(context, R.attr.simpMutedColor, if (dark) 0xFF292524.toInt() else 0xFFF5F5F4.toInt()),
            foreground = attrColor(context, R.attr.simpForegroundColor, if (dark) 0xFFFAFAF9.toInt() else 0xFF0C0A09.toInt()),
            mutedForeground = attrColor(context, R.attr.simpMutedForegroundColor, if (dark) 0xFFA6A09B.toInt() else 0xFF79716B.toInt()),
            primary = attrColor(context, R.attr.simpPrimaryColor, if (dark) 0xFFE7E5E4.toInt() else 0xFF1C1917.toInt()),
            primaryForeground = attrColor(context, R.attr.simpPrimaryForegroundColor, if (dark) 0xFF1C1917.toInt() else 0xFFFAFAF9.toInt()),
            border = attrColor(context, R.attr.simpBorderColor, if (dark) 0x1AFFFFFF else 0xFFE7E5E4.toInt()),
            inputFill = attrColor(context, R.attr.simpInputFillColor, if (dark) 0x0BFFFFFF else 0x4DE7E5E4),
            cardRing = attrColor(context, R.attr.simpCardRingColor, if (dark) 0x1AFAFAF9 else 0x1A0C0A09),
            destructive = attrColor(context, R.attr.simpDestructiveColor, if (dark) 0xFFFF6467.toInt() else 0xFFE7000B.toInt()),
            statusOk = attrColor(context, R.attr.simpStatusOkColor, if (dark) 0xFF05DF72.toInt() else 0xFF00A63E.toInt()),
            statusWarn = attrColor(context, R.attr.simpStatusWarnColor, if (dark) 0xFFFFB900.toInt() else 0xFFE17100.toInt()),
            callGreen = attrColor(context, R.attr.simpCallGreenColor, if (dark) 0xFF22C55E.toInt() else 0xFF16A34A.toInt()),
            callGreenForeground = attrColor(context, R.attr.simpCallGreenForegroundColor, if (dark) 0xFF052E16.toInt() else 0xFFFFFFFF.toInt()),
            declineRed = attrColor(context, R.attr.simpDeclineRedColor, if (dark) 0xFFEE5D56.toInt() else 0xFFDC2626.toInt()),
            declineRedForeground = attrColor(context, R.attr.simpDeclineRedForegroundColor, if (dark) 0xFF2A0808.toInt() else 0xFFFFFFFF.toInt()),
            isDark = dark,
        )
    }

    fun avatarColors(context: Context, key: String): AvatarColors {
        val list = if (isDark(context)) darkAvatars else lightAvatars
        val idx = abs(key.hashCode()) % list.size
        return list[idx]
    }

    fun avatarInitial(displayName: String?, number: String?): String {
        val trimmed = displayName?.trim().orEmpty()
        if (trimmed.isNotEmpty()) {
            val letter = trimmed.firstOrNull { it.isLetter() }
            if (letter != null) return letter.uppercaseChar().toString()
            return trimmed.first().uppercaseChar().toString()
        }
        val num = number?.trim().orEmpty()
        val alpha = num.firstOrNull { it.isLetter() }
        if (alpha != null) return alpha.uppercaseChar().toString()
        return num.firstOrNull { it.isDigit() }?.toString() ?: "#"
    }

    @JvmStatic
    fun dp(context: Context, value: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics).toInt()

    @JvmStatic
    @JvmOverloads
    fun roundedBg(fill: Int, radiusPx: Float, strokeColor: Int = Color.TRANSPARENT, strokePx: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fill)
            if (strokePx > 0) setStroke(strokePx, strokeColor)
        }

    fun topRoundedBg(fill: Int, radiusPx: Float, strokeColor: Int = Color.TRANSPARENT, strokePx: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = floatArrayOf(radiusPx, radiusPx, radiusPx, radiusPx, 0f, 0f, 0f, 0f)
            setColor(fill)
            if (strokePx > 0) setStroke(strokePx, strokeColor)
        }

    private fun attrColor(context: Context, @AttrRes attr: Int, fallback: Int): Int {
        val tv = TypedValue()
        return if (context.theme.resolveAttribute(attr, tv, true)) {
            if (tv.resourceId != 0) {
                try { context.getColor(tv.resourceId) } catch (_: Exception) { fallback }
            } else tv.data
        } else fallback
    }
}
