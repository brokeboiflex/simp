package com.anytech.simp.providers.voice

import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telecom.CallAudioState
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.Window
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.anytech.simp.core.SimpContactLookup
import com.anytech.simp.core.SimpUiTokens

/**
 * Full-screen lockscreen-safe Incoming & Active Call UI for SIMP (:providers:voice).
 * Visual design anchored on Google Phone M3E (dual large Decline/Answer buttons on incoming;
 * elevated bottom sheet with circle-to-rounded-square morphing controls + wide End pill on active)
 * styled with SIMP's DayNight stone tokens.
 */
class GatewayCallActivity : AppCompatActivity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var engine: VoiceEngine
    private lateinit var palette: SimpUiTokens.Palette

    private lateinit var topMetaText: TextView
    private lateinit var gatewayBadge: TextView
    private lateinit var callerNameText: TextView
    private lateinit var callerNumberText: TextView
    private lateinit var avatarView: TextView

    private lateinit var incomingControls: LinearLayout
    private lateinit var activeSheet: LinearLayout
    private lateinit var dtmfPanel: LinearLayout
    private lateinit var dtmfDigitsText: TextView

    private lateinit var keypadBtn: ActionToggle
    private lateinit var muteBtn: ActionToggle
    private lateinit var speakerBtn: ActionToggle
    private lateinit var holdBtn: ActionToggle

    private var dtmfOpen = false
    private var lastSnapshot: VoiceEngine.CallUiSnapshot? = null
    private var previewSnapshot: VoiceEngine.CallUiSnapshot? = null
    private val dtmfBuffer = StringBuilder()

    private class ActionToggle(
        val root: LinearLayout,
        val box: FrameLayout,
        val icon: ImageView,
        val label: TextView,
    )

    private val uiListener: (VoiceEngine.CallUiSnapshot) -> Unit = { snap ->
        main.post { applySnapshot(snap) }
    }

    private val timerTick = object : Runnable {
        override fun run() {
            val snap = previewSnapshot ?: lastSnapshot
            if (snap != null && snap.active && snap.state == "active" && snap.connectedAtMs > 0L) {
                val secs = ((System.currentTimeMillis() - snap.connectedAtMs) / 1000L).coerceAtLeast(0L)
                topMetaText.text = formatDuration(secs)
            }
            main.postDelayed(this, 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportRequestWindowFeature(Window.FEATURE_NO_TITLE)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        engine = VoiceEngine.get(this)
        palette = SimpUiTokens.of(this)
        window.statusBarColor = palette.background
        window.navigationBarColor = palette.background

        setContentView(buildContentView())

        if (BuildConfig.DEBUG) {
            val previewMode = intent?.getStringExtra(EXTRA_DEBUG_PREVIEW)
            if (previewMode != null) {
                previewSnapshot = buildPreviewSnapshot(previewMode)
                applySnapshot(previewSnapshot!!)
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (BuildConfig.DEBUG) {
            val previewMode = intent.getStringExtra(EXTRA_DEBUG_PREVIEW)
            if (previewMode != null) {
                previewSnapshot = buildPreviewSnapshot(previewMode)
                applySnapshot(previewSnapshot!!)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (previewSnapshot == null) {
            engine.addUiListener(uiListener)
        }
        main.post(timerTick)
    }

    override fun onStop() {
        main.removeCallbacks(timerTick)
        if (previewSnapshot == null) {
            engine.removeUiListener(uiListener)
        }
        super.onStop()
    }

    private fun buildContentView(): View {
        val d = { v: Float -> SimpUiTokens.dp(this, v) }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.background)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        // Upper identity area
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(d(24f), d(40f), d(24f), d(16f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }

        topMetaText = TextView(this).apply {
            textSize = 14f
            setTextColor(palette.mutedForeground)
            gravity = Gravity.CENTER
            text = "Calling…"
        }
        hero.addView(topMetaText)

        gatewayBadge = TextView(this).apply {
            textSize = 12f
            setTextColor(palette.statusOk)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(d(12f), d(5f), d(12f), d(5f))
            background = SimpUiTokens.roundedBg(
                fill = Color.argb(28, Color.red(palette.statusOk), Color.green(palette.statusOk), Color.blue(palette.statusOk)),
                radiusPx = d(999f).toFloat(),
                strokeColor = Color.argb(72, Color.red(palette.statusOk), Color.green(palette.statusOk), Color.blue(palette.statusOk)),
                strokePx = d(1f),
            )
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = d(10f) }
        }
        hero.addView(gatewayBadge)

        callerNameText = TextView(this).apply {
            textSize = 30f
            setTextColor(palette.foreground)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = d(18f) }
        }
        hero.addView(callerNameText)

        callerNumberText = TextView(this).apply {
            textSize = 15f
            setTextColor(palette.mutedForeground)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = d(6f) }
        }
        hero.addView(callerNumberText)

        avatarView = TextView(this).apply {
            textSize = 46f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(d(120f), d(120f)).apply { topMargin = d(36f) }
        }
        hero.addView(avatarView)

        root.addView(hero)

        // Incoming controls: dual large red/green circular Decline & Answer buttons
        incomingControls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(d(40f), d(16f), d(40f), d(54f))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val declineBtn = buildIncomingCircle(
            iconRes = R.drawable.ic_voice_phone_off,
            labelText = "Decline",
            fill = palette.declineRed,
            fg = palette.declineRedForeground,
        ) {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (previewSnapshot != null) finish() else engine.localHangup()
        }
        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        val answerBtn = buildIncomingCircle(
            iconRes = R.drawable.ic_voice_phone,
            labelText = "Answer",
            fill = palette.callGreen,
            fg = palette.callGreenForeground,
        ) {
            it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (previewSnapshot != null) {
                previewSnapshot = previewSnapshot!!.copy(state = "active", connectedAtMs = System.currentTimeMillis())
                applySnapshot(previewSnapshot!!)
            } else {
                engine.localAnswer()
            }
        }
        incomingControls.addView(declineBtn)
        incomingControls.addView(spacer)
        incomingControls.addView(answerBtn)
        root.addView(incomingControls)

        // Active call elevated bottom sheet
        val sheetFill = if (palette.isDark) palette.card else palette.muted
        activeSheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = SimpUiTokens.topRoundedBg(sheetFill, d(28f).toFloat(), palette.cardRing, d(1f))
            setPadding(d(20f), d(24f), d(20f), d(34f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        // Expandable in-call DTMF keypad panel
        dtmfPanel = buildInCallDtmfPanel()
        dtmfPanel.visibility = View.GONE
        activeSheet.addView(dtmfPanel)

        // 4 M3E controls row (Keypad, Mute, Speaker, Hold)
        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        keypadBtn = buildActionToggle(R.drawable.ic_voice_keypad, "Keypad") {
            dtmfOpen = !dtmfOpen
            dtmfPanel.visibility = if (dtmfOpen) View.VISIBLE else View.GONE
            avatarView.visibility = if (dtmfOpen) View.GONE else View.VISIBLE
            styleToggle(keypadBtn, dtmfOpen)
        }
        muteBtn = buildActionToggle(R.drawable.ic_voice_mic_off, "Mute") {
            val current = previewSnapshot ?: lastSnapshot ?: return@buildActionToggle
            if (previewSnapshot != null) {
                previewSnapshot = current.copy(isMuted = !current.isMuted)
                applySnapshot(previewSnapshot!!)
            } else {
                engine.localSetMuted(!current.isMuted)
            }
        }
        speakerBtn = buildActionToggle(R.drawable.ic_voice_speaker, "Speaker") {
            val current = previewSnapshot ?: lastSnapshot ?: return@buildActionToggle
            val nextRoute = if (current.audioRoute == CallAudioState.ROUTE_SPEAKER) {
                if ((current.supportedRouteMask and CallAudioState.ROUTE_BLUETOOTH) != 0) CallAudioState.ROUTE_BLUETOOTH
                else if ((current.supportedRouteMask and CallAudioState.ROUTE_WIRED_HEADSET) != 0) CallAudioState.ROUTE_WIRED_HEADSET
                else CallAudioState.ROUTE_EARPIECE
            } else {
                CallAudioState.ROUTE_SPEAKER
            }
            if (previewSnapshot != null) {
                previewSnapshot = current.copy(audioRoute = nextRoute)
                applySnapshot(previewSnapshot!!)
            } else {
                engine.localSetAudioRoute(nextRoute)
            }
        }
        holdBtn = buildActionToggle(R.drawable.ic_voice_pause, "Hold") {
            val current = previewSnapshot ?: lastSnapshot ?: return@buildActionToggle
            if (previewSnapshot != null) {
                previewSnapshot = current.copy(isOnHold = !current.isOnHold, state = if (current.isOnHold) "active" else "holding")
                applySnapshot(previewSnapshot!!)
            } else {
                engine.localToggleHold()
            }
        }
        listOf(keypadBtn, muteBtn, speakerBtn, holdBtn).forEach { actionsRow.addView(it.root) }
        activeSheet.addView(actionsRow)

        // Wide coral-red pill End call button
        val endBtn = FrameLayout(this).apply {
            background = SimpUiTokens.roundedBg(palette.declineRed, d(999f).toFloat())
            isClickable = true
            isFocusable = true
            contentDescription = "End call"
            layoutParams = LinearLayout.LayoutParams(d(156f), d(60f)).apply { topMargin = d(26f) }
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                if (previewSnapshot != null) finish() else engine.localHangup()
            }
        }
        endBtn.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_voice_phone_off)
                setColorFilter(palette.declineRedForeground)
                layoutParams = FrameLayout.LayoutParams(d(28f), d(28f), Gravity.CENTER)
            },
        )
        activeSheet.addView(endBtn)
        root.addView(activeSheet)
        return root
    }

    private fun buildIncomingCircle(
        iconRes: Int,
        labelText: String,
        fill: Int,
        fg: Int,
        onClick: (View) -> Unit,
    ): LinearLayout {
        val d = { v: Float -> SimpUiTokens.dp(this, v) }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isClickable = true
            isFocusable = true
            contentDescription = labelText
            setOnClickListener(onClick)
        }
        val circle = FrameLayout(this).apply {
            background = SimpUiTokens.roundedBg(fill, d(999f).toFloat())
            layoutParams = LinearLayout.LayoutParams(d(74f), d(74f))
        }
        circle.addView(
            ImageView(this).apply {
                setImageResource(iconRes)
                setColorFilter(fg)
                layoutParams = FrameLayout.LayoutParams(d(28f), d(28f), Gravity.CENTER)
            },
        )
        wrap.addView(circle)
        wrap.addView(
            TextView(this).apply {
                text = labelText
                textSize = 13.5f
                setTextColor(palette.foreground)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = d(10f) }
            },
        )
        return wrap
    }

    private fun buildActionToggle(iconRes: Int, labelText: String, onClick: () -> Unit): ActionToggle {
        val d = { v: Float -> SimpUiTokens.dp(this, v) }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isClickable = true
            isFocusable = true
            contentDescription = labelText
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onClick()
            }
        }
        val box = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(d(58f), d(58f))
        }
        val icon = ImageView(this).apply {
            setImageResource(iconRes)
            layoutParams = FrameLayout.LayoutParams(d(22f), d(22f), Gravity.CENTER)
        }
        box.addView(icon)
        val label = TextView(this).apply {
            text = labelText
            textSize = 12f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = d(7f) }
        }
        col.addView(box)
        col.addView(label)
        val toggle = ActionToggle(col, box, icon, label)
        styleToggle(toggle, false)
        return toggle
    }

    private fun styleToggle(toggle: ActionToggle, active: Boolean, enabled: Boolean = true) {
        val d = { v: Float -> SimpUiTokens.dp(this, v) }
        toggle.root.isEnabled = enabled
        toggle.root.alpha = if (enabled) 1f else 0.42f
        if (active) {
            // Google Phone M3E morph: circle (29dp) -> rounded-square (16dp) with high-contrast primary fill
            toggle.box.background = SimpUiTokens.roundedBg(palette.primary, d(16f).toFloat())
            toggle.icon.setColorFilter(palette.primaryForeground)
            toggle.label.setTextColor(palette.foreground)
        } else {
            val idleFill = if (palette.isDark) palette.muted else palette.background
            val stroke = if (palette.isDark) Color.TRANSPARENT else palette.border
            val strokePx = if (palette.isDark) 0 else d(1f)
            toggle.box.background = SimpUiTokens.roundedBg(idleFill, d(29f).toFloat(), stroke, strokePx)
            toggle.icon.setColorFilter(palette.foreground)
            toggle.label.setTextColor(palette.mutedForeground)
        }
    }

    private fun buildInCallDtmfPanel(): LinearLayout {
        val d = { v: Float -> SimpUiTokens.dp(this, v) }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = d(16f) }
        }
        dtmfDigitsText = TextView(this).apply {
            textSize = 22f
            setTextColor(palette.foreground)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            setPadding(d(8f), d(2f), d(8f), d(10f))
        }
        container.addView(dtmfDigitsText)

        val grid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val keys = listOf(
            "1" to "", "2" to "ABC", "3" to "DEF",
            "4" to "GHI", "5" to "JKL", "6" to "MNO",
            "7" to "PQRS", "8" to "TUV", "9" to "WXYZ",
            "*" to "", "0" to "+", "#" to "",
        )
        val keyFill = if (palette.isDark) palette.muted else palette.background
        val keyStroke = if (palette.isDark) Color.TRANSPARENT else palette.border
        val keyStrokePx = if (palette.isDark) 0 else d(1f)
        for (rowIdx in 0 until 4) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            }
            for (colIdx in 0 until 3) {
                val (digit, letters) = keys[rowIdx * 3 + colIdx]
                val key = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    background = SimpUiTokens.roundedBg(keyFill, d(24f).toFloat(), keyStroke, keyStrokePx)
                    isClickable = true
                    isFocusable = true
                    layoutParams = LinearLayout.LayoutParams(0, d(48f), 1f).apply {
                        setMargins(d(4f), d(4f), d(4f), d(4f))
                    }
                    setOnClickListener {
                        it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        dtmfBuffer.append(digit)
                        dtmfDigitsText.text = dtmfBuffer.toString()
                        if (previewSnapshot == null) engine.localPlayDtmf(digit[0])
                    }
                }
                key.addView(
                    TextView(this).apply {
                        text = digit
                        textSize = 20f
                        gravity = Gravity.CENTER
                        setTextColor(palette.foreground)
                        setTypeface(typeface, Typeface.BOLD)
                    },
                )
                if (letters.isNotEmpty()) {
                    key.addView(
                        TextView(this).apply {
                            text = letters
                            textSize = 9f
                            gravity = Gravity.CENTER
                            setTextColor(palette.mutedForeground)
                        },
                    )
                }
                row.addView(key)
            }
            grid.addView(row)
        }
        container.addView(grid)
        return container
    }

    private fun applySnapshot(snap: VoiceEngine.CallUiSnapshot) {
        lastSnapshot = snap
        if (!snap.active) {
            if (previewSnapshot == null) finish()
            return
        }
        val formatted = SimpContactLookup.formatNumber(snap.number).ifEmpty { "Unknown" }
        val resolvedName = SimpContactLookup.lookupDisplayName(this, snap.number)
        callerNameText.text = resolvedName ?: formatted
        callerNumberText.text = if (resolvedName != null) formatted else ""
        callerNumberText.visibility = if (resolvedName != null) View.VISIBLE else View.GONE

        val avColors = SimpUiTokens.avatarColors(this, resolvedName ?: formatted)
        avatarView.text = SimpUiTokens.avatarInitial(resolvedName, snap.number)
        avatarView.setTextColor(avColors.fg)
        avatarView.background = SimpUiTokens.roundedBg(avColors.bg, SimpUiTokens.dp(this, 999f).toFloat())

        if (snap.isGatewayOwned) {
            val modeLabel = if (snap.mode == "sip") "Gateway · SIP" else "Gateway · Raw PCM"
            gatewayBadge.text = modeLabel
            gatewayBadge.visibility = View.VISIBLE
        } else {
            gatewayBadge.visibility = View.GONE
        }

        val ringing = snap.state == "ringing"
        incomingControls.visibility = if (ringing) View.VISIBLE else View.GONE
        activeSheet.visibility = if (ringing) View.GONE else View.VISIBLE
        window.navigationBarColor = if (ringing) palette.background else if (palette.isDark) palette.card else palette.muted

        topMetaText.text = when (snap.state) {
            "ringing" -> "Incoming call"
            "dialing" -> "Calling…"
            "holding" -> "On hold"
            "active" -> {
                val secs = if (snap.connectedAtMs > 0L) ((System.currentTimeMillis() - snap.connectedAtMs) / 1000L).coerceAtLeast(0L) else 0L
                formatDuration(secs)
            }
            else -> "Ending…"
        }

        styleToggle(keypadBtn, dtmfOpen, enabled = !ringing)
        styleToggle(muteBtn, snap.isMuted, enabled = !ringing)
        val speakerOn = snap.audioRoute == CallAudioState.ROUTE_SPEAKER
        speakerBtn.label.text = when (snap.audioRoute) {
            CallAudioState.ROUTE_BLUETOOTH -> "Bluetooth"
            CallAudioState.ROUTE_WIRED_HEADSET -> "Headset"
            else -> "Speaker"
        }
        styleToggle(speakerBtn, speakerOn, enabled = !ringing)
        styleToggle(holdBtn, snap.isOnHold, enabled = !ringing && snap.canHold)
    }

    private fun formatDuration(totalSeconds: Long): String {
        val hours = totalSeconds / 3600
        val mins = (totalSeconds % 3600) / 60
        val secs = totalSeconds % 60
        return if (hours > 0) String.format("%d:%02d:%02d", hours, mins, secs)
        else String.format("%02d:%02d", mins, secs)
    }

    private fun buildPreviewSnapshot(mode: String): VoiceEngine.CallUiSnapshot {
        val incoming = mode.equals("incoming", ignoreCase = true)
        return VoiceEngine.CallUiSnapshot(
            active = true,
            state = if (incoming) "ringing" else "active",
            direction = if (incoming) "incoming" else "outgoing",
            number = "+15550101234",
            connectedAtMs = System.currentTimeMillis() - 29_000L,
            isMuted = !incoming,
            audioRoute = CallAudioState.ROUTE_EARPIECE,
            supportedRouteMask = CallAudioState.ROUTE_EARPIECE or CallAudioState.ROUTE_SPEAKER,
            isOnHold = false,
            isGatewayOwned = !incoming,
            mode = if (incoming) "local" else "raw",
            canHold = true,
        )
    }

    companion object {
        const val EXTRA_DEBUG_PREVIEW = "com.anytech.simp.extra.DEBUG_CALL_PREVIEW"
    }
}
