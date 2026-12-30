package com.anytech.simp.providers.voice

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.provider.ContactsContract
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.anytech.simp.core.AppTabContract
import com.anytech.simp.core.SimpContactLookup
import com.anytech.simp.core.SimpUiTokens
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Calls tab controller hosted inside MainActivity when :providers:voice is compiled in.
 * Renders Recents (Call History with filter chips, date headers, inline row actions) and the
 * slide-up Keypad sheet (live T9 matches from CallLog + Contacts, 3x4 tonal pill keys, Call & SMS).
 */
internal class CallsTabController(
    private val activity: Activity,
    private val navigator: AppTabContract.Navigator,
) : AppTabContract.TabController {

    private enum class Filter { ALL, MISSED, INCOMING, OUTGOING }

    private data class CallRow(
        val id: Long,
        val number: String,
        val displayName: String?,
        val type: Int,
        val dateMs: Long,
        val durationSec: Long,
    )

    private sealed class ListItem {
        data class Header(val title: String) : ListItem()
        data class Entry(val row: CallRow) : ListItem()
    }

    private data class T9Match(
        val displayName: String,
        val phoneNumber: String,
        val normalizedDigits: String,
        val t9Name: String,
    )

    private val palette = SimpUiTokens.of(activity)
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private val rootView: FrameLayout
    private lateinit var searchInput: EditText
    private lateinit var recentsRecycler: RecyclerView
    private lateinit var permissionCard: LinearLayout
    private lateinit var emptyView: TextView
    private lateinit var keypadFab: LinearLayout
    private lateinit var keypadOverlay: LinearLayout
    private lateinit var keypadNumberText: TextView
    private lateinit var keypadBackspace: View
    private lateinit var keypadMatchesRecycler: RecyclerView
    private lateinit var simChip: TextView

    private val filterViews = LinkedHashMap<Filter, TextView>()
    private var activeFilter = Filter.ALL
    private var searchQuery = ""
    private var expandedCallId: Long = -1L
    private var keypadVisible = false
    private val dialBuffer = StringBuilder()

    private var allCalls: List<CallRow> = emptyList()
    private var allContacts: List<SimpContactLookup.ContactEntry> = emptyList()
    private var selectedAccountIndex = 0
    private var phoneAccounts: List<Pair<String, PhoneAccountHandle>> = emptyList()

    private val recentsAdapter = RecentsAdapter()
    private val matchesAdapter = MatchesAdapter()
    private var toneGenerator: ToneGenerator? = null

    init {
        rootView = buildRoot()
        refreshPhoneAccounts()
        reloadData()
    }

    override fun getView(): View = rootView

    override fun onTabSelected() {
        clearMissedCallNotification()
        reloadData()
    }

    override fun onResume() {
        refreshPhoneAccounts()
        reloadData()
    }

    override fun onDestroy() {
        try { toneGenerator?.release() } catch (_: Exception) {}
        toneGenerator = null
        io.shutdownNow()
    }

    override fun onBackPressed(): Boolean {
        if (keypadVisible) {
            setKeypadVisible(false)
            return true
        }
        return false
    }

    override fun headerBadge(): String? =
        phoneAccounts.getOrNull(selectedAccountIndex)?.first

    override fun handleAction(action: String, value: String?, label: String?) {
        when (action) {
            AppTabContract.ACTION_DIAL -> {
                if (!value.isNullOrBlank()) {
                    dialBuffer.setLength(0)
                    dialBuffer.append(value.trim())
                    renderDialBuffer()
                }
                setKeypadVisible(true)
            }
            AppTabContract.ACTION_FILTER_MISSED -> {
                setKeypadVisible(false)
                selectFilter(Filter.MISSED)
                clearMissedCallNotification()
            }
        }
    }

    override fun onPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode == REQ_CALL_LOG || requestCode == REQ_CALL_PHONE) {
            SimpContactLookup.clearCache()
            reloadData()
        }
    }

    private fun d(v: Float): Int = SimpUiTokens.dp(activity, v)

    private fun buildRoot(): FrameLayout {
        val frame = FrameLayout(activity).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(palette.background)
        }

        // Base Recents screen
        val recentsColumn = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        // Search pill + overflow
        val searchWrap = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(14f), d(10f), d(14f), d(6f))
        }
        val searchFill = if (palette.isDark) palette.card else palette.muted
        val searchPill = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = SimpUiTokens.roundedBg(searchFill, d(999f).toFloat(), palette.border, d(1f))
            setPadding(d(14f), 0, d(6f), 0)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, d(42f))
        }
        searchPill.addView(
            ImageView(activity).apply {
                setImageResource(R.drawable.ic_voice_search)
                setColorFilter(palette.mutedForeground)
                layoutParams = LinearLayout.LayoutParams(d(17f), d(17f))
            },
        )
        searchInput = EditText(activity).apply {
            hint = "Search calls & contacts"
            setHintTextColor(palette.mutedForeground)
            setTextColor(palette.foreground)
            textSize = 14f
            background = null
            isSingleLine = true
            setPadding(d(10f), 0, d(6f), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    searchQuery = s?.toString()?.trim().orEmpty()
                    renderRecents()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        searchPill.addView(searchInput)
        val overflowBtn = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(d(34f), d(34f))
            isClickable = true
            isFocusable = true
            contentDescription = "Call options"
            setOnClickListener { showOverflowMenu(it) }
        }
        overflowBtn.addView(
            ImageView(activity).apply {
                setImageResource(R.drawable.ic_voice_dots_vertical)
                setColorFilter(palette.mutedForeground)
                layoutParams = FrameLayout.LayoutParams(d(18f), d(18f), Gravity.CENTER)
            },
        )
        searchPill.addView(overflowBtn)
        searchWrap.addView(searchPill)
        recentsColumn.addView(searchWrap)

        // Filter chips (All, Missed, In, Out)
        val chipScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(d(14f), d(2f), d(14f), d(8f))
            clipToPadding = false
        }
        val chipRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val chipSpecs = listOf(
            Filter.ALL to "All",
            Filter.MISSED to "Missed",
            Filter.INCOMING to "In",
            Filter.OUTGOING to "Out",
        )
        for ((filter, label) in chipSpecs) {
            val chip = TextView(activity).apply {
                text = label
                textSize = 12.5f
                setPadding(d(14f), d(6f), d(14f), d(6f))
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = d(8f) }
                setOnClickListener { selectFilter(filter) }
            }
            filterViews[filter] = chip
            chipRow.addView(chip)
        }
        chipScroll.addView(chipRow)
        recentsColumn.addView(chipScroll)
        styleFilterChips()

        // Permission opt-in card (shown cleanly when READ_CALL_LOG is not yet granted)
        permissionCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = SimpUiTokens.roundedBg(palette.card, d(20f).toFloat(), palette.cardRing, d(1f))
            setPadding(d(18f), d(16f), d(18f), d(16f))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(d(14f), d(8f), d(14f), d(8f)) }
        }
        permissionCard.addView(
            TextView(activity).apply {
                text = "Allow call history access"
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(palette.foreground)
            },
        )
        permissionCard.addView(
            TextView(activity).apply {
                text = "Show recent calls here. Optional — you can still dial from the keypad without granting call log access."
                textSize = 13f
                setTextColor(palette.mutedForeground)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = d(4f) }
            },
        )
        val allowBtn = TextView(activity).apply {
            text = "Allow call history"
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(palette.primaryForeground)
            background = SimpUiTokens.roundedBg(palette.primary, d(999f).toFloat())
            setPadding(d(16f), d(9f), d(16f), d(9f))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = d(12f) }
            setOnClickListener {
                val perms = mutableListOf(Manifest.permission.READ_CALL_LOG, Manifest.permission.WRITE_CALL_LOG)
                if (!SimpContactLookup.hasReadContacts(activity)) perms.add(Manifest.permission.READ_CONTACTS)
                navigator.requestTabPermissions(AppTabContract.TAB_CALLS, perms.toTypedArray(), REQ_CALL_LOG)
            }
        }
        permissionCard.addView(allowBtn)
        recentsColumn.addView(permissionCard)

        emptyView = TextView(activity).apply {
            text = "No recent calls"
            textSize = 14f
            setTextColor(palette.mutedForeground)
            gravity = Gravity.CENTER
            setPadding(d(24f), d(40f), d(24f), d(24f))
            visibility = View.GONE
        }
        recentsColumn.addView(emptyView)

        recentsRecycler = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity)
            adapter = recentsAdapter
            clipToPadding = false
            setPadding(0, 0, 0, d(88f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        recentsColumn.addView(recentsRecycler)
        frame.addView(recentsColumn)

        // Bottom-right Keypad FAB (M3E 16dp rounded rectangle)
        keypadFab = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = SimpUiTokens.roundedBg(palette.primary, d(16f).toFloat())
            elevation = d(6f).toFloat()
            setPadding(d(16f), 0, d(18f), 0)
            isClickable = true
            isFocusable = true
            contentDescription = "Open keypad"
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                d(52f),
                Gravity.BOTTOM or Gravity.END,
            ).apply { setMargins(0, 0, d(16f), d(16f)) }
            setOnClickListener { setKeypadVisible(true) }
        }
        keypadFab.addView(
            ImageView(activity).apply {
                setImageResource(R.drawable.ic_voice_keypad)
                setColorFilter(palette.primaryForeground)
                layoutParams = LinearLayout.LayoutParams(d(19f), d(19f))
            },
        )
        keypadFab.addView(
            TextView(activity).apply {
                text = "Keypad"
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(palette.primaryForeground)
                setPadding(d(8f), 0, 0, 0)
            },
        )
        frame.addView(keypadFab)

        // Keypad overlay (Screen #5: live T9 matches above + rounded keypad sheet below)
        keypadOverlay = buildKeypadOverlay()
        keypadOverlay.visibility = View.GONE
        frame.addView(keypadOverlay)

        return frame
    }

    private fun buildKeypadOverlay(): LinearLayout {
        val overlay = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.background)
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        // Top T9 match list
        val matchesHeader = TextView(activity).apply {
            text = "Matches"
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(palette.mutedForeground)
            setPadding(d(16f), d(10f), d(16f), d(4f))
        }
        overlay.addView(matchesHeader)

        keypadMatchesRecycler = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity)
            adapter = matchesAdapter
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        overlay.addView(keypadMatchesRecycler)

        // Elevated rounded Keypad sheet
        val sheetFill = if (palette.isDark) palette.card else palette.muted
        val sheet = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = SimpUiTokens.topRoundedBg(sheetFill, d(24f).toFloat(), palette.cardRing, d(1f))
            setPadding(d(16f), d(10f), d(16f), d(14f))
        }

        // Number display row + backspace
        val displayRow = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                d(48f),
            )
        }
        keypadNumberText = TextView(activity).apply {
            textSize = 26f
            setTextColor(palette.foreground)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            setPadding(d(42f), 0, d(42f), 0)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        displayRow.addView(keypadNumberText)

        keypadBackspace = FrameLayout(activity).apply {
            isClickable = true
            isFocusable = true
            contentDescription = "Backspace"
            visibility = View.INVISIBLE
            layoutParams = FrameLayout.LayoutParams(d(40f), d(40f), Gravity.END or Gravity.CENTER_VERTICAL)
            setOnClickListener {
                if (dialBuffer.isNotEmpty()) {
                    dialBuffer.deleteCharAt(dialBuffer.length - 1)
                    renderDialBuffer()
                }
            }
            setOnLongClickListener {
                dialBuffer.setLength(0)
                renderDialBuffer()
                true
            }
        }
        (keypadBackspace as FrameLayout).addView(
            ImageView(activity).apply {
                setImageResource(R.drawable.ic_voice_backspace)
                setColorFilter(palette.mutedForeground)
                layoutParams = FrameLayout.LayoutParams(d(20f), d(20f), Gravity.CENTER)
            },
        )
        displayRow.addView(keypadBackspace)
        sheet.addView(displayRow)

        // Hairline separator
        sheet.addView(
            View(activity).apply {
                setBackgroundColor(palette.border)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, d(1f)).apply {
                    topMargin = d(4f)
                    bottomMargin = d(10f)
                }
            },
        )

        // 3x4 tonal pill digit grid (4 weighted rows for exact centered alignment)
        val grid = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val keys = listOf(
            Triple("1", "∞", ToneGenerator.TONE_DTMF_1),
            Triple("2", "ABC", ToneGenerator.TONE_DTMF_2),
            Triple("3", "DEF", ToneGenerator.TONE_DTMF_3),
            Triple("4", "GHI", ToneGenerator.TONE_DTMF_4),
            Triple("5", "JKL", ToneGenerator.TONE_DTMF_5),
            Triple("6", "MNO", ToneGenerator.TONE_DTMF_6),
            Triple("7", "PQRS", ToneGenerator.TONE_DTMF_7),
            Triple("8", "TUV", ToneGenerator.TONE_DTMF_8),
            Triple("9", "WXYZ", ToneGenerator.TONE_DTMF_9),
            Triple("*", "", ToneGenerator.TONE_DTMF_S),
            Triple("0", "+", ToneGenerator.TONE_DTMF_0),
            Triple("#", "", ToneGenerator.TONE_DTMF_P),
        )
        val keyFill = if (palette.isDark) palette.muted else palette.background
        val keyStroke = if (palette.isDark) Color.TRANSPARENT else palette.border
        val keyStrokePx = if (palette.isDark) 0 else d(1f)
        for (rowIdx in 0 until 4) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            }
            for (colIdx in 0 until 3) {
                val (digit, letters, tone) = keys[rowIdx * 3 + colIdx]
                val key = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    background = SimpUiTokens.roundedBg(keyFill, d(28f).toFloat(), keyStroke, keyStrokePx)
                    isClickable = true
                    isFocusable = true
                    contentDescription = digit
                    layoutParams = LinearLayout.LayoutParams(0, d(54f), 1f).apply {
                        setMargins(d(5f), d(4f), d(5f), d(4f))
                    }
                    setOnClickListener {
                        it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        playDialTone(tone)
                        dialBuffer.append(digit)
                        renderDialBuffer()
                    }
                    if (digit == "0") {
                        setOnLongClickListener {
                            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            dialBuffer.append("+")
                            renderDialBuffer()
                            true
                        }
                    }
                }
                key.addView(
                    TextView(activity).apply {
                        text = digit
                        textSize = 23f
                        gravity = Gravity.CENTER
                        setTextColor(palette.foreground)
                        setTypeface(typeface, Typeface.BOLD)
                    },
                )
                if (letters.isNotEmpty()) {
                    key.addView(
                        TextView(activity).apply {
                            text = letters
                            textSize = 9.5f
                            gravity = Gravity.CENTER
                            letterSpacing = 0.08f
                            setTextColor(palette.mutedForeground)
                        },
                    )
                }
                row.addView(key)
            }
            grid.addView(row)
        }
        sheet.addView(grid)

        // Multi-SIM selector chip (only visible when >1 SIM)
        simChip = TextView(activity).apply {
            textSize = 12f
            setTextColor(palette.mutedForeground)
            background = SimpUiTokens.roundedBg(palette.inputFill, d(999f).toFloat(), palette.border, d(1f))
            setPadding(d(12f), d(4f), d(12f), d(4f))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = d(8f)
            }
            setOnClickListener {
                if (phoneAccounts.size > 1) {
                    selectedAccountIndex = (selectedAccountIndex + 1) % phoneAccounts.size
                    renderSimChip()
                }
            }
        }
        sheet.addView(simChip)

        // Bottom action row: [SMS]   [ Green Call Pill ]   [Hide Keypad]
        val callRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = d(10f) }
        }

        val smsCircle = FrameLayout(activity).apply {
            background = SimpUiTokens.roundedBg(keyFill, d(999f).toFloat(), palette.border, d(1f))
            isClickable = true
            isFocusable = true
            contentDescription = "Send SMS"
            visibility = if (navigator.hasTab(AppTabContract.TAB_MESSAGES)) View.VISIBLE else View.INVISIBLE
            layoutParams = LinearLayout.LayoutParams(d(50f), d(50f)).apply { marginEnd = d(14f) }
            setOnClickListener {
                val number = dialBuffer.toString().trim()
                if (number.isEmpty()) {
                    Toast.makeText(activity, "Enter a number to message", Toast.LENGTH_SHORT).show()
                } else {
                    setKeypadVisible(false)
                    navigator.openMessages(number, SimpContactLookup.lookupDisplayName(activity, number))
                }
            }
        }
        smsCircle.addView(
            ImageView(activity).apply {
                setImageResource(R.drawable.ic_voice_message)
                setColorFilter(palette.foreground)
                layoutParams = FrameLayout.LayoutParams(d(20f), d(20f), Gravity.CENTER)
            },
        )
        callRow.addView(smsCircle)

        val callPill = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = SimpUiTokens.roundedBg(palette.callGreen, d(999f).toFloat())
            setPadding(d(28f), 0, d(30f), 0)
            isClickable = true
            isFocusable = true
            contentDescription = "Call"
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, d(52f))
            setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                val target = dialBuffer.toString().trim()
                if (target.isEmpty()) {
                    // Redial last outgoing number into display (Google Phone muscle memory)
                    val last = allCalls.firstOrNull { c -> c.number.isNotBlank() }?.number
                    if (last != null) {
                        dialBuffer.append(last)
                        renderDialBuffer()
                    }
                } else {
                    placeCall(target)
                }
            }
        }
        callPill.addView(
            ImageView(activity).apply {
                setImageResource(R.drawable.ic_voice_phone)
                setColorFilter(palette.callGreenForeground)
                layoutParams = LinearLayout.LayoutParams(d(19f), d(19f))
            },
        )
        callPill.addView(
            TextView(activity).apply {
                text = "Call"
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(palette.callGreenForeground)
                setPadding(d(8f), 0, 0, 0)
            },
        )
        callRow.addView(callPill)

        val hideCircle = FrameLayout(activity).apply {
            background = SimpUiTokens.roundedBg(keyFill, d(999f).toFloat(), palette.border, d(1f))
            isClickable = true
            isFocusable = true
            contentDescription = "Hide keypad"
            layoutParams = LinearLayout.LayoutParams(d(50f), d(50f)).apply { marginStart = d(14f) }
            setOnClickListener { setKeypadVisible(false) }
        }
        hideCircle.addView(
            ImageView(activity).apply {
                setImageResource(R.drawable.ic_voice_chevron_down)
                setColorFilter(palette.foreground)
                layoutParams = FrameLayout.LayoutParams(d(20f), d(20f), Gravity.CENTER)
            },
        )
        callRow.addView(hideCircle)

        sheet.addView(callRow)
        overlay.addView(sheet)
        return overlay
    }

    private fun setKeypadVisible(visible: Boolean) {
        keypadVisible = visible
        keypadOverlay.visibility = if (visible) View.VISIBLE else View.GONE
        keypadFab.visibility = if (visible) View.GONE else View.VISIBLE
        if (visible) {
            renderDialBuffer()
            renderSimChip()
        }
    }

    private fun renderDialBuffer() {
        val raw = dialBuffer.toString()
        keypadNumberText.text = if (raw.isEmpty()) "" else SimpContactLookup.formatNumber(raw)
        keypadBackspace.visibility = if (raw.isEmpty()) View.INVISIBLE else View.VISIBLE
        renderT9Matches()
    }

    private fun selectFilter(filter: Filter) {
        activeFilter = filter
        styleFilterChips()
        renderRecents()
    }

    private fun styleFilterChips() {
        for ((filter, chip) in filterViews) {
            val active = filter == activeFilter
            if (active) {
                chip.background = SimpUiTokens.roundedBg(palette.primary, d(10f).toFloat())
                chip.setTextColor(palette.primaryForeground)
                chip.setTypeface(null, Typeface.BOLD)
            } else {
                chip.background = SimpUiTokens.roundedBg(Color.TRANSPARENT, d(10f).toFloat(), palette.border, d(1f))
                chip.setTextColor(palette.mutedForeground)
                chip.setTypeface(null, Typeface.NORMAL)
            }
        }
    }

    private fun hasCallLogPermission(): Boolean =
        ContextCompat.checkSelfPermission(activity, Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED

    private fun hasWriteCallLogPermission(): Boolean =
        ContextCompat.checkSelfPermission(activity, Manifest.permission.WRITE_CALL_LOG) == PackageManager.PERMISSION_GRANTED

    private fun reloadData() {
        val canReadLog = hasCallLogPermission()
        permissionCard.visibility = if (canReadLog) View.GONE else View.VISIBLE
        io.execute {
            val calls = if (canReadLog) queryCallLog() else emptyList()
            val contacts = SimpContactLookup.loadPhoneContacts(activity)
            main.post {
                allCalls = calls
                allContacts = contacts
                renderRecents()
                renderT9Matches()
            }
        }
    }

    private fun queryCallLog(): List<CallRow> {
        val out = ArrayList<CallRow>()
        val projection = arrayOf(
            CallLog.Calls._ID,
            CallLog.Calls.NUMBER,
            CallLog.Calls.CACHED_NAME,
            CallLog.Calls.TYPE,
            CallLog.Calls.DATE,
            CallLog.Calls.DURATION,
        )
        try {
            activity.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                null,
                null,
                "${CallLog.Calls.DATE} DESC",
            )?.use { cursor ->
                while (cursor.moveToNext() && out.size < 200) {
                    val id = cursor.getLong(0)
                    val number = cursor.getString(1)?.trim().orEmpty()
                    val cached = cursor.getString(2)?.trim()?.takeIf { it.isNotEmpty() }
                    val resolved = cached ?: SimpContactLookup.lookupDisplayName(activity, number)
                    val type = cursor.getInt(3)
                    val dateMs = cursor.getLong(4)
                    val duration = cursor.getLong(5)
                    out.add(CallRow(id, number, resolved, type, dateMs, duration))
                }
            }
        } catch (_: Exception) {
            return emptyList()
        }
        return out
    }

    private fun renderRecents() {
        val q = searchQuery.lowercase(Locale.ROOT)
        val filtered = allCalls.filter { row ->
            val filterOk = when (activeFilter) {
                Filter.ALL -> true
                Filter.MISSED -> row.type == CallLog.Calls.MISSED_TYPE || row.type == CallLog.Calls.REJECTED_TYPE
                Filter.INCOMING -> row.type == CallLog.Calls.INCOMING_TYPE
                Filter.OUTGOING -> row.type == CallLog.Calls.OUTGOING_TYPE
            }
            if (!filterOk) return@filter false
            if (q.isEmpty()) return@filter true
            row.number.lowercase(Locale.ROOT).contains(q) ||
                row.displayName?.lowercase(Locale.ROOT)?.contains(q) == true
        }

        val items = ArrayList<ListItem>()
        var lastBucket: String? = null
        for (row in filtered) {
            val bucket = dayBucket(row.dateMs)
            if (bucket != lastBucket) {
                items.add(ListItem.Header(bucket))
                lastBucket = bucket
            }
            items.add(ListItem.Entry(row))
        }
        recentsAdapter.submit(items)
        emptyView.visibility = if (hasCallLogPermission() && items.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun renderT9Matches() {
        val queryDigits = SimpContactLookup.normalizeDigits(dialBuffer.toString())
        val seen = HashSet<String>()
        val pool = ArrayList<T9Match>()

        for (c in allContacts) {
            if (c.normalizedDigits.isEmpty() || !seen.add(c.normalizedDigits)) continue
            pool.add(T9Match(c.displayName, c.phoneNumber, c.normalizedDigits, SimpContactLookup.toT9Digits(c.displayName)))
        }
        for (r in allCalls) {
            val digits = SimpContactLookup.normalizeDigits(r.number)
            if (digits.isEmpty() || !seen.add(digits)) continue
            val name = r.displayName ?: SimpContactLookup.formatNumber(r.number)
            pool.add(T9Match(name, r.number, digits, SimpContactLookup.toT9Digits(name)))
        }

        val matches = if (queryDigits.isEmpty()) {
            pool.take(4)
        } else {
            pool.filter { it.normalizedDigits.contains(queryDigits) || it.t9Name.contains(queryDigits) }.take(8)
        }
        matchesAdapter.submit(matches)
    }

    private fun refreshPhoneAccounts() {
        val out = ArrayList<Pair<String, PhoneAccountHandle>>()
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            phoneAccounts = emptyList()
            renderSimChip()
            return
        }
        try {
            val telecom = activity.getSystemService(TelecomManager::class.java)
            val accounts = telecom?.callCapablePhoneAccounts.orEmpty()
            val subMgr = activity.getSystemService(SubscriptionManager::class.java)
            val subs = subMgr?.activeSubscriptionInfoList.orEmpty()
            accounts.forEachIndexed { idx, handle ->
                val sub = subs.getOrNull(idx)
                val label = if (sub != null) "SIM ${sub.simSlotIndex + 1}" else "SIM ${idx + 1}"
                out.add(label to handle)
            }
        } catch (_: Exception) {}
        phoneAccounts = out
        if (selectedAccountIndex >= phoneAccounts.size) selectedAccountIndex = 0
        renderSimChip()
    }

    private fun renderSimChip() {
        if (!::simChip.isInitialized) return
        if (phoneAccounts.size > 1) {
            simChip.text = "${phoneAccounts[selectedAccountIndex].first} ▾"
            simChip.visibility = View.VISIBLE
        } else {
            simChip.visibility = View.GONE
        }
    }

    fun placeCall(number: String) {
        val trimmed = number.trim()
        if (trimmed.isEmpty()) return
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            navigator.requestTabPermissions(
                AppTabContract.TAB_CALLS,
                arrayOf(Manifest.permission.CALL_PHONE, Manifest.permission.READ_PHONE_STATE),
                REQ_CALL_PHONE,
            )
            Toast.makeText(activity, "Allow phone permission to place calls", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val telecom = activity.getSystemService(TelecomManager::class.java)
            val extras = Bundle()
            phoneAccounts.getOrNull(selectedAccountIndex)?.second?.let {
                extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, it)
            }
            telecom?.placeCall(Uri.fromParts(PhoneAccount.SCHEME_TEL, trimmed, null), extras)
        } catch (e: Exception) {
            Toast.makeText(activity, "Unable to place call: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    @SuppressLint("MissingPermission")
    private fun clearMissedCallNotification() {
        try {
            activity.getSystemService(NotificationManager::class.java)?.cancel(MissedCallReceiver.MISSED_NOTIFICATION_ID)
            if (VoiceSetup.isDialer(activity)) {
                activity.getSystemService(TelecomManager::class.java)?.cancelMissedCallsNotification()
            }
        } catch (_: Exception) {}
    }

    private fun showOverflowMenu(anchor: View) {
        val menu = PopupMenu(activity, anchor)
        if (hasWriteCallLogPermission()) {
            menu.menu.add(0, 1, 0, "Clear call history")
        }
        menu.menu.add(0, 2, 1, "Voice settings")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    io.execute {
                        try { activity.contentResolver.delete(CallLog.Calls.CONTENT_URI, null, null) } catch (_: Exception) {}
                        main.post {
                            Toast.makeText(activity, "Call history cleared", Toast.LENGTH_SHORT).show()
                            reloadData()
                        }
                    }
                    true
                }
                2 -> {
                    activity.startActivity(Intent(activity, VoiceSettingsActivity::class.java))
                    true
                }
                else -> false
            }
        }
        menu.show()
    }

    private fun playDialTone(tone: Int) {
        try {
            if (toneGenerator == null) toneGenerator = ToneGenerator(AudioManager.STREAM_DTMF, 55)
            toneGenerator?.startTone(tone, 80)
        } catch (_: Exception) {}
    }

    private fun dayBucket(dateMs: Long): String {
        val cal = Calendar.getInstance()
        val todayYear = cal.get(Calendar.YEAR)
        val todayDay = cal.get(Calendar.DAY_OF_YEAR)
        cal.timeInMillis = dateMs
        val year = cal.get(Calendar.YEAR)
        val day = cal.get(Calendar.DAY_OF_YEAR)
        return when {
            year == todayYear && day == todayDay -> "Today"
            year == todayYear && day == todayDay - 1 -> "Yesterday"
            else -> "Older"
        }
    }

    private fun formatTime(dateMs: Long): String {
        val bucket = dayBucket(dateMs)
        val pattern = if (bucket == "Today" || bucket == "Yesterday") "HH:mm" else "MMM d, HH:mm"
        return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(dateMs))
    }

    private fun formatShortDuration(sec: Long): String {
        if (sec <= 0L) return ""
        val m = sec / 60
        val s = sec % 60
        return if (m > 0) "${m}m ${s}s" else "${s}s"
    }

    private inner class RecentsAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var items: List<ListItem> = emptyList()

        fun submit(newItems: List<ListItem>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int): Int = if (items[position] is ListItem.Header) 0 else 1

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return if (viewType == 0) {
                val tv = TextView(activity).apply {
                    textSize = 12f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(palette.mutedForeground)
                    setPadding(d(16f), d(10f), d(16f), d(4f))
                    layoutParams = RecyclerView.LayoutParams(
                        RecyclerView.LayoutParams.MATCH_PARENT,
                        RecyclerView.LayoutParams.WRAP_CONTENT,
                    )
                }
                object : RecyclerView.ViewHolder(tv) {}
            } else {
                CallEntryHolder(buildCallEntryView())
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val item = items[position]) {
                is ListItem.Header -> (holder.itemView as TextView).text = item.title
                is ListItem.Entry -> (holder as CallEntryHolder).bind(item.row)
            }
        }
    }

    private fun buildCallEntryView(): LinearLayout {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = RecyclerView.LayoutParams(
                RecyclerView.LayoutParams.MATCH_PARENT,
                RecyclerView.LayoutParams.WRAP_CONTENT,
            )
        }
    }

    private inner class CallEntryHolder(private val wrapper: LinearLayout) : RecyclerView.ViewHolder(wrapper) {
        fun bind(row: CallRow) {
            wrapper.removeAllViews()
            val expanded = row.id == expandedCallId
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                if (expanded) {
                    background = SimpUiTokens.roundedBg(palette.card, d(18f).toFloat(), palette.cardRing, d(1f))
                    setPadding(d(12f), d(10f), d(12f), d(10f))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { setMargins(d(12f), d(3f), d(12f), d(3f)) }
                } else {
                    setPadding(d(14f), d(9f), d(14f), d(9f))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    )
                }
            }

            val topRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    expandedCallId = if (expandedCallId == row.id) -1L else row.id
                    recentsAdapter.notifyDataSetChanged()
                }
            }

            val formatted = SimpContactLookup.formatNumber(row.number).ifEmpty { "Unknown" }
            val title = row.displayName ?: formatted
            val avColors = SimpUiTokens.avatarColors(activity, title)
            val avatar = TextView(activity).apply {
                text = SimpUiTokens.avatarInitial(row.displayName, row.number)
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(avColors.fg)
                gravity = Gravity.CENTER
                background = SimpUiTokens.roundedBg(avColors.bg, d(999f).toFloat())
                layoutParams = LinearLayout.LayoutParams(d(40f), d(40f))
            }
            topRow.addView(avatar)

            val infoCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = d(12f)
                    marginEnd = d(8f)
                }
            }
            val missed = row.type == CallLog.Calls.MISSED_TYPE || row.type == CallLog.Calls.REJECTED_TYPE
            infoCol.addView(
                TextView(activity).apply {
                    text = title
                    textSize = 14.5f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(if (missed) palette.destructive else palette.foreground)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )

            val metaRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = d(2f) }
            }
            val (arrowRes, typeLabel) = when (row.type) {
                CallLog.Calls.OUTGOING_TYPE -> R.drawable.ic_voice_arrow_out to "Outgoing"
                CallLog.Calls.INCOMING_TYPE -> R.drawable.ic_voice_arrow_in to "Incoming"
                CallLog.Calls.REJECTED_TYPE -> R.drawable.ic_voice_arrow_missed to "Declined"
                else -> R.drawable.ic_voice_arrow_missed to "Missed"
            }
            val metaColor = if (missed) palette.destructive else palette.mutedForeground
            metaRow.addView(
                ImageView(activity).apply {
                    setImageResource(arrowRes)
                    setColorFilter(metaColor)
                    layoutParams = LinearLayout.LayoutParams(d(12f), d(12f)).apply { marginEnd = d(5f) }
                },
            )
            val dur = formatShortDuration(row.durationSec)
            val metaText = buildString {
                append(typeLabel)
                if (dur.isNotEmpty() && !missed) append(" · ").append(dur)
                append(" · ").append(formatTime(row.dateMs))
            }
            metaRow.addView(
                TextView(activity).apply {
                    text = metaText
                    textSize = 12f
                    setTextColor(metaColor)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            infoCol.addView(metaRow)
            topRow.addView(infoCol)

            val callBtn = FrameLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(d(40f), d(40f))
                isClickable = true
                isFocusable = true
                contentDescription = "Call $title"
                setOnClickListener { placeCall(row.number) }
            }
            callBtn.addView(
                ImageView(activity).apply {
                    setImageResource(R.drawable.ic_voice_phone)
                    setColorFilter(palette.foreground)
                    alpha = 0.85f
                    layoutParams = FrameLayout.LayoutParams(d(18f), d(18f), Gravity.CENTER)
                },
            )
            topRow.addView(callBtn)
            card.addView(topRow)

            if (expanded) {
                card.addView(
                    View(activity).apply {
                        setBackgroundColor(palette.border)
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, d(1f)).apply {
                            topMargin = d(9f)
                            bottomMargin = d(7f)
                        }
                    },
                )
                val actions = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                }
                if (navigator.hasTab(AppTabContract.TAB_MESSAGES)) {
                    actions.addView(inlineAction(R.drawable.ic_voice_message, "Message") {
                        navigator.openMessages(row.number, row.displayName)
                    })
                }
                actions.addView(inlineAction(R.drawable.ic_voice_copy, "Copy") {
                    val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Phone number", row.number))
                    Toast.makeText(activity, "Copied", Toast.LENGTH_SHORT).show()
                })
                actions.addView(inlineAction(R.drawable.ic_voice_user_plus, "Contact") {
                    try {
                        val intent = Intent(
                            ContactsContract.Intents.SHOW_OR_CREATE_CONTACT,
                            Uri.fromParts("tel", row.number, null),
                        )
                        activity.startActivity(intent)
                    } catch (_: Exception) {
                        Toast.makeText(activity, "No Contacts app available", Toast.LENGTH_SHORT).show()
                    }
                })
                if (hasWriteCallLogPermission()) {
                    actions.addView(inlineAction(R.drawable.ic_voice_trash, "Delete") {
                        io.execute {
                            try {
                                activity.contentResolver.delete(
                                    CallLog.Calls.CONTENT_URI,
                                    "${CallLog.Calls._ID} = ?",
                                    arrayOf(row.id.toString()),
                                )
                            } catch (_: Exception) {}
                            main.post {
                                expandedCallId = -1L
                                reloadData()
                            }
                        }
                    })
                }
                card.addView(actions)
            }

            wrapper.addView(card)
        }

        private fun inlineAction(iconRes: Int, label: String, onClick: () -> Unit): LinearLayout {
            return LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setPadding(d(4f), d(4f), d(4f), d(4f))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { onClick() }
                addView(
                    ImageView(activity).apply {
                        setImageResource(iconRes)
                        setColorFilter(palette.mutedForeground)
                        layoutParams = LinearLayout.LayoutParams(d(16f), d(16f))
                    },
                )
                addView(
                    TextView(activity).apply {
                        text = label
                        textSize = 11f
                        setTextColor(palette.mutedForeground)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply { topMargin = d(3f) }
                    },
                )
            }
        }
    }

    private inner class MatchesAdapter : RecyclerView.Adapter<MatchesAdapter.Holder>() {
        private var items: List<T9Match> = emptyList()

        fun submit(newItems: List<T9Match>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(d(14f), d(8f), d(14f), d(8f))
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT,
                )
            }
            return Holder(row)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            holder.row.removeAllViews()
            holder.row.setOnClickListener {
                dialBuffer.setLength(0)
                dialBuffer.append(item.phoneNumber)
                renderDialBuffer()
            }
            val avColors = SimpUiTokens.avatarColors(activity, item.displayName)
            holder.row.addView(
                TextView(activity).apply {
                    text = SimpUiTokens.avatarInitial(item.displayName, item.phoneNumber)
                    textSize = 14f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(avColors.fg)
                    gravity = Gravity.CENTER
                    background = SimpUiTokens.roundedBg(avColors.bg, d(999f).toFloat())
                    layoutParams = LinearLayout.LayoutParams(d(38f), d(38f))
                },
            )
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = d(12f)
                }
            }
            col.addView(
                TextView(activity).apply {
                    text = item.displayName
                    textSize = 14f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(palette.foreground)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            col.addView(
                TextView(activity).apply {
                    text = SimpContactLookup.formatNumber(item.phoneNumber)
                    textSize = 12f
                    setTextColor(palette.mutedForeground)
                },
            )
            holder.row.addView(col)
            val callBtn = FrameLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(d(38f), d(38f))
                isClickable = true
                isFocusable = true
                setOnClickListener { placeCall(item.phoneNumber) }
            }
            callBtn.addView(
                ImageView(activity).apply {
                    setImageResource(R.drawable.ic_voice_phone)
                    setColorFilter(palette.foreground)
                    alpha = 0.85f
                    layoutParams = FrameLayout.LayoutParams(d(17f), d(17f), Gravity.CENTER)
                },
            )
            holder.row.addView(callBtn)
        }

        inner class Holder(val row: LinearLayout) : RecyclerView.ViewHolder(row)
    }

    companion object {
        private const val REQ_CALL_LOG = 7201
        private const val REQ_CALL_PHONE = 7202
    }
}
