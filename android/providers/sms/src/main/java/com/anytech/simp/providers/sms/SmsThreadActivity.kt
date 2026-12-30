package com.anytech.simp.providers.sms

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Telephony
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.anytech.simp.core.GatewayRuntime
import com.anytech.simp.core.SetupAlerts
import com.anytech.simp.core.SimpContactLookup
import com.anytech.simp.core.SimpUiTokens
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * In-app SMS thread view anchored on Google Messages M3E (screen #6 of the design board)
 * styled with SIMP DayNight stone tokens and persistent compact gateway status chrome at the top.
 */
class SmsThreadActivity : AppCompatActivity() {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var palette: SimpUiTokens.Palette

    private var threadId: Long = -1L
    private var address: String = ""
    private var displayName: String? = null
    private var showCallAction: Boolean = false

    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var messagesRecycler: RecyclerView
    private lateinit var composerInput: EditText
    private lateinit var simBadge: TextView

    private val adapter = BubbleAdapter()
    private var sims: List<LocalSmsSender.SimOption> = emptyList()
    private var selectedSimIndex = 0
    private val pendingLocalEcho = ArrayList<LocalSmsRepository.SmsItem>()

    private val incomingSmsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Telephony.Sms.Intents.SMS_RECEIVED_ACTION) {
                main.postDelayed({ reloadMessages() }, 600L)
            }
        }
    }
    private val statusTick = object : Runnable {
        override fun run() {
            renderStatus()
            main.postDelayed(this, 2500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportRequestWindowFeature(Window.FEATURE_NO_TITLE)
        palette = SimpUiTokens.of(this)
        window.statusBarColor = palette.background
        window.navigationBarColor = if (palette.isDark) palette.card else palette.muted

        threadId = intent.getLongExtra(EXTRA_THREAD_ID, -1L)
        address = intent.getStringExtra(EXTRA_ADDRESS).orEmpty().trim()
        displayName = intent.getStringExtra(EXTRA_DISPLAY_NAME)?.takeIf { it.isNotBlank() }
            ?: SimpContactLookup.lookupDisplayName(this, address)
        showCallAction = intent.getBooleanExtra(EXTRA_HAS_CALLS, false)

        if (address.isEmpty()) {
            finish()
            return
        }

        sims = LocalSmsSender.activeSims(this)
        setContentView(buildContentView())
        renderSimBadge()
        reloadMessages()
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(Telephony.Sms.Intents.SMS_RECEIVED_ACTION)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(incomingSmsReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(incomingSmsReceiver, filter)
        }
        main.post(statusTick)
        reloadMessages()
    }

    override fun onPause() {
        main.removeCallbacks(statusTick)
        try { unregisterReceiver(incomingSmsReceiver) } catch (_: Exception) {}
        super.onPause()
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_SEND_SMS) {
            sims = LocalSmsSender.activeSims(this)
            renderSimBadge()
        }
    }

    private fun d(v: Float): Int = SimpUiTokens.dp(this, v)

    private fun buildContentView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(palette.background)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        // Compact persistent gateway status bar
        val statusBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(16f), d(8f), d(16f), d(8f))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, d(36f))
        }
        statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(d(8f), d(8f)).apply { marginEnd = d(8f) }
        }
        statusText = TextView(this).apply {
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(palette.foreground)
        }
        statusBar.addView(statusDot)
        statusBar.addView(statusText)
        root.addView(statusBar)
        root.addView(
            View(this).apply {
                setBackgroundColor(palette.border)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, d(1f))
            },
        )

        // Chat header (Back + Avatar + Name/Number + Call button)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(8f), d(6f), d(10f), d(8f))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, d(56f))
        }
        val backBtn = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(d(40f), d(40f))
            isClickable = true
            isFocusable = true
            contentDescription = "Back"
            setOnClickListener { finish() }
        }
        backBtn.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_sms_back)
                setColorFilter(palette.foreground)
                layoutParams = FrameLayout.LayoutParams(d(20f), d(20f), Gravity.CENTER)
            },
        )
        header.addView(backBtn)

        val formatted = SimpContactLookup.formatNumber(address)
        val title = displayName ?: formatted
        val avColors = SimpUiTokens.avatarColors(this, title)
        header.addView(
            TextView(this).apply {
                text = SimpUiTokens.avatarInitial(displayName, address)
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(avColors.fg)
                gravity = Gravity.CENTER
                background = SimpUiTokens.roundedBg(avColors.bg, d(999f).toFloat())
                layoutParams = LinearLayout.LayoutParams(d(36f), d(36f)).apply { marginStart = d(4f) }
            },
        )

        val nameCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = d(10f)
                marginEnd = d(8f)
            }
        }
        nameCol.addView(
            TextView(this).apply {
                text = title
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(palette.foreground)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
        )
        if (displayName != null) {
            nameCol.addView(
                TextView(this).apply {
                    text = formatted
                    textSize = 12f
                    setTextColor(palette.mutedForeground)
                    maxLines = 1
                },
            )
        }
        header.addView(nameCol)

        if (showCallAction) {
            val callBtn = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(d(40f), d(40f))
                isClickable = true
                isFocusable = true
                contentDescription = "Call $title"
                setOnClickListener {
                    try {
                        startActivity(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", address, null)))
                    } catch (_: Exception) {
                        Toast.makeText(this@SmsThreadActivity, "Unable to open dialer", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            callBtn.addView(
                ImageView(this).apply {
                    setImageResource(R.drawable.ic_sms_phone)
                    setColorFilter(palette.foreground)
                    layoutParams = FrameLayout.LayoutParams(d(19f), d(19f), Gravity.CENTER)
                },
            )
            header.addView(callBtn)
        }
        root.addView(header)

        // Rounded M3E chat canvas
        val canvasFill = if (palette.isDark) palette.card else palette.muted
        val canvas = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = SimpUiTokens.topRoundedBg(canvasFill, d(24f).toFloat(), palette.cardRing, d(1f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }

        messagesRecycler = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@SmsThreadActivity).apply { stackFromEnd = true }
            adapter = this@SmsThreadActivity.adapter
            clipToPadding = false
            setPadding(d(12f), d(12f), d(12f), d(8f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        canvas.addView(messagesRecycler)

        // Composer bar
        val composerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(12f), d(8f), d(12f), d(12f))
        }
        val inputPill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = SimpUiTokens.roundedBg(palette.background, d(999f).toFloat(), palette.border, d(1f))
            setPadding(d(14f), d(4f), d(8f), d(4f))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = d(8f)
            }
        }
        composerInput = EditText(this).apply {
            hint = "Text message"
            setHintTextColor(palette.mutedForeground)
            setTextColor(palette.foreground)
            textSize = 14.5f
            background = null
            maxLines = 4
            minHeight = d(38f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        inputPill.addView(composerInput)

        simBadge = TextView(this).apply {
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(palette.mutedForeground)
            background = SimpUiTokens.roundedBg(palette.muted, d(999f).toFloat())
            setPadding(d(8f), d(3f), d(8f), d(3f))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (sims.size > 1) {
                    selectedSimIndex = (selectedSimIndex + 1) % sims.size
                    renderSimBadge()
                }
            }
        }
        inputPill.addView(simBadge)
        composerRow.addView(inputPill)

        val sendBtn = FrameLayout(this).apply {
            background = SimpUiTokens.roundedBg(palette.primary, d(999f).toFloat())
            isClickable = true
            isFocusable = true
            contentDescription = "Send SMS"
            layoutParams = LinearLayout.LayoutParams(d(44f), d(44f))
            setOnClickListener { sendCurrentMessage() }
        }
        sendBtn.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_sms_send)
                setColorFilter(palette.primaryForeground)
                layoutParams = FrameLayout.LayoutParams(d(18f), d(18f), Gravity.CENTER)
            },
        )
        composerRow.addView(sendBtn)
        canvas.addView(composerRow)
        root.addView(canvas)
        return root
    }

    private fun renderSimBadge() {
        if (sims.isEmpty()) {
            simBadge.visibility = View.GONE
            return
        }
        val current = sims[selectedSimIndex]
        simBadge.text = if (sims.size > 1) "${current.label} ▾" else current.label
        simBadge.visibility = View.VISIBLE
    }

    private fun renderStatus() {
        val alerts = SetupAlerts.active()
        val online = GatewayRuntime.get(this).isOnline()
        val (dotColor, label) = when {
            alerts.isNotEmpty() -> palette.statusWarn to "SIMP · Needs attention"
            online -> palette.statusOk to "SIMP · Online"
            else -> palette.statusWarn to "SIMP · Gateway"
        }
        statusDot.background = SimpUiTokens.roundedBg(dotColor, d(999f).toFloat())
        statusText.text = label
    }

    private fun sendCurrentMessage() {
        val text = composerInput.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        if (!LocalSmsSender.hasSendSms(this)) {
            requestPermissions(arrayOf(Manifest.permission.SEND_SMS, Manifest.permission.READ_PHONE_STATE), REQ_SEND_SMS)
            Toast.makeText(this, "Allow SMS permission to send messages", Toast.LENGTH_SHORT).show()
            return
        }
        val subId = sims.getOrNull(selectedSimIndex)?.subId
        val result = LocalSmsSender.send(this, address, text, subId)
        if (result.isSuccess) {
            composerInput.setText("")
            pendingLocalEcho.add(
                LocalSmsRepository.SmsItem(
                    id = -System.currentTimeMillis(),
                    address = address,
                    body = text,
                    dateMs = System.currentTimeMillis(),
                    outgoing = true,
                    failed = false,
                    subId = subId ?: -1,
                ),
            )
            reloadMessages()
            main.postDelayed({ reloadMessages() }, 1200L)
        } else {
            Toast.makeText(this, "Send failed: ${result.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun reloadMessages() {
        io.execute {
            val loaded = LocalSmsRepository.loadMessages(this, threadId, address)
            main.post {
                // Drop optimistic echo once the OS writes the sent SMS to content://sms/sent
                val persistedOutBodies = loaded.filter { it.outgoing }.map { it.body to (it.dateMs / 10_000L) }.toSet()
                pendingLocalEcho.removeAll { echo ->
                    persistedOutBodies.any { (b, bucket) -> b == echo.body && kotlin.math.abs(bucket - echo.dateMs / 10_000L) <= 2 }
                }
                val combined = (loaded + pendingLocalEcho).sortedBy { it.dateMs }
                adapter.submit(combined)
                if (combined.isNotEmpty()) {
                    messagesRecycler.scrollToPosition(combined.size - 1)
                }
            }
        }
    }

    private inner class BubbleAdapter : RecyclerView.Adapter<BubbleAdapter.Holder>() {
        private var items: List<LocalSmsRepository.SmsItem> = emptyList()

        fun submit(newItems: List<LocalSmsRepository.SmsItem>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val col = LinearLayout(this@SmsThreadActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT,
                )
            }
            return Holder(col)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            val prev = items.getOrNull(position - 1)
            val showTimestamp = prev == null || (item.dateMs - prev.dateMs) > 15 * 60 * 1000L
            holder.col.removeAllViews()

            if (showTimestamp) {
                holder.col.addView(
                    TextView(this@SmsThreadActivity).apply {
                        text = SimpleDateFormat("MMM d · HH:mm", Locale.getDefault()).format(Date(item.dateMs))
                        textSize = 11f
                        setTextColor(palette.mutedForeground)
                        gravity = Gravity.CENTER
                        setPadding(0, d(10f), 0, d(6f))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        )
                    },
                )
            }

            val bubbleWrap = LinearLayout(this@SmsThreadActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = if (item.outgoing) Gravity.END else Gravity.START
                setPadding(0, d(2f), 0, d(2f))
            }

            val maxW = (resources.displayMetrics.widthPixels * 0.76f).toInt()
            if (item.imageUri != null) {
                val img = ImageView(this@SmsThreadActivity).apply {
                    adjustViewBounds = true
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    maxWidth = maxW
                    maxHeight = d(240f)
                    background = SimpUiTokens.roundedBg(palette.muted, d(16f).toFloat())
                    clipToOutline = true
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = if (item.body.isNotEmpty()) d(4f) else 0 }
                }
                bubbleWrap.addView(img)
                loadMmsThumbnail(item.imageUri, img)
            }
            if (item.body.isNotEmpty()) {
                val bubble = TextView(this@SmsThreadActivity).apply {
                    text = item.body
                    textSize = 14f
                    maxWidth = maxW
                    setPadding(d(14f), d(9f), d(14f), d(9f))
                    if (item.outgoing) {
                        setTextColor(palette.primaryForeground)
                        background = SimpUiTokens.roundedBg(
                            fill = if (item.failed) palette.destructive else palette.primary,
                            radiusPx = d(18f).toFloat(),
                        )
                    } else {
                        setTextColor(palette.foreground)
                        val inFill = if (palette.isDark) palette.muted else palette.background
                        val inStroke = if (palette.isDark) Color.TRANSPARENT else palette.border
                        val strokePx = if (palette.isDark) 0 else d(1f)
                        background = SimpUiTokens.roundedBg(inFill, d(18f).toFloat(), inStroke, strokePx)
                    }
                }
                bubbleWrap.addView(bubble)
            }

            if (item.failed) {
                bubbleWrap.addView(
                    TextView(this@SmsThreadActivity).apply {
                        text = "Failed to send"
                        textSize = 10.5f
                        setTextColor(palette.destructive)
                        setPadding(d(4f), d(2f), d(4f), 0)
                    },
                )
            }
            holder.col.addView(bubbleWrap)
        }

        inner class Holder(val col: LinearLayout) : RecyclerView.ViewHolder(col)
    }

    private fun loadMmsThumbnail(uri: Uri, target: ImageView) {
        io.execute {
            val bmp: Bitmap? = try {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
                var sample = 1
                while (opts.outWidth / sample > 720 || opts.outHeight / sample > 720) sample *= 2
                val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, decodeOpts) }
            } catch (_: Exception) {
                null
            }
            if (bmp != null) {
                main.post { target.setImageBitmap(bmp) }
            }
        }
    }

    companion object {
        const val EXTRA_THREAD_ID = "thread_id"
        const val EXTRA_ADDRESS = "address"
        const val EXTRA_DISPLAY_NAME = "display_name"
        const val EXTRA_HAS_CALLS = "has_calls"
        private const val REQ_SEND_SMS = 7302
    }
}
