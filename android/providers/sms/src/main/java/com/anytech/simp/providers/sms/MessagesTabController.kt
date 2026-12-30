package com.anytech.simp.providers.sms

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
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
 * Messages tab controller hosted inside MainActivity when :providers:sms is compiled in.
 * Non-default & opt-in: reads SMS/MMS threads with READ_SMS, opens SmsThreadActivity to read/reply.
 */
internal class MessagesTabController(
    private val activity: Activity,
    private val navigator: AppTabContract.Navigator,
) : AppTabContract.TabController {

    private val palette = SimpUiTokens.of(activity)
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private val rootView: FrameLayout
    private lateinit var permissionCard: LinearLayout
    private lateinit var emptyView: TextView
    private lateinit var recycler: RecyclerView

    private val adapter = ThreadAdapter()
    private var allThreads: List<LocalSmsRepository.ThreadSummary> = emptyList()
    private var searchQuery = ""

    init {
        rootView = buildRoot()
        reloadThreads()
    }

    override fun getView(): View = rootView

    override fun onTabSelected() = reloadThreads()

    override fun onResume() = reloadThreads()

    override fun onDestroy() {
        io.shutdownNow()
    }

    override fun headerBadge(): String? =
        LocalSmsSender.activeSims(activity).firstOrNull()?.label

    override fun handleAction(action: String, value: String?, label: String?) {
        if (action == AppTabContract.ACTION_OPEN_THREAD && !value.isNullOrBlank()) {
            val matching = allThreads.firstOrNull {
                SimpContactLookup.normalizeDigits(it.address).endsWith(
                    SimpContactLookup.normalizeDigits(value).takeLast(7),
                ) && SimpContactLookup.normalizeDigits(value).isNotEmpty()
            }
            openThread(matching?.threadId ?: -1L, value, label ?: matching?.displayName)
        }
    }

    override fun onPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode == REQ_READ_SMS) {
            SimpContactLookup.clearCache()
            reloadThreads()
        }
    }

    private fun d(v: Float): Int = SimpUiTokens.dp(activity, v)

    private fun buildRoot(): FrameLayout {
        val frame = FrameLayout(activity).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setBackgroundColor(palette.background)
        }

        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        // Search pill
        val searchWrap = LinearLayout(activity).apply {
            setPadding(d(14f), d(10f), d(14f), d(6f))
        }
        val searchFill = if (palette.isDark) palette.card else palette.muted
        val searchPill = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = SimpUiTokens.roundedBg(searchFill, d(999f).toFloat(), palette.border, d(1f))
            setPadding(d(14f), 0, d(14f), 0)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, d(42f))
        }
        searchPill.addView(
            ImageView(activity).apply {
                setImageResource(R.drawable.ic_sms_search)
                setColorFilter(palette.mutedForeground)
                layoutParams = LinearLayout.LayoutParams(d(17f), d(17f))
            },
        )
        searchPill.addView(
            EditText(activity).apply {
                hint = "Search messages"
                setHintTextColor(palette.mutedForeground)
                setTextColor(palette.foreground)
                textSize = 14f
                background = null
                isSingleLine = true
                setPadding(d(10f), 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                        searchQuery = s?.toString()?.trim().orEmpty()
                        renderList()
                    }
                    override fun afterTextChanged(s: Editable?) {}
                })
            },
        )
        searchWrap.addView(searchPill)
        col.addView(searchWrap)

        col.addView(
            TextView(activity).apply {
                text = "Conversations"
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(palette.mutedForeground)
                setPadding(d(16f), d(6f), d(16f), d(4f))
            },
        )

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
                text = "Allow SMS access"
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(palette.foreground)
            },
        )
        permissionCard.addView(
            TextView(activity).apply {
                text = "Read and reply to text threads directly in SIMP without changing your default SMS app."
                textSize = 13f
                setTextColor(palette.mutedForeground)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = d(4f) }
            },
        )
        permissionCard.addView(
            TextView(activity).apply {
                text = "Allow SMS access"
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
                    navigator.requestTabPermissions(
                        AppTabContract.TAB_MESSAGES,
                        arrayOf(Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS),
                        REQ_READ_SMS,
                    )
                }
            },
        )
        col.addView(permissionCard)

        emptyView = TextView(activity).apply {
            text = "No messages"
            textSize = 14f
            setTextColor(palette.mutedForeground)
            gravity = Gravity.CENTER
            setPadding(d(24f), d(40f), d(24f), d(24f))
            visibility = View.GONE
        }
        col.addView(emptyView)

        recycler = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity)
            adapter = this@MessagesTabController.adapter
            clipToPadding = false
            setPadding(0, 0, 0, d(88f))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        col.addView(recycler)
        frame.addView(col)

        // Bottom-right New SMS FAB
        val composeFab = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = SimpUiTokens.roundedBg(palette.primary, d(16f).toFloat())
            elevation = d(6f).toFloat()
            setPadding(d(16f), 0, d(18f), 0)
            isClickable = true
            isFocusable = true
            contentDescription = "New SMS"
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                d(52f),
                Gravity.BOTTOM or Gravity.END,
            ).apply { setMargins(0, 0, d(16f), d(16f)) }
            setOnClickListener { promptNewConversation() }
        }
        composeFab.addView(
            ImageView(activity).apply {
                setImageResource(R.drawable.ic_sms_compose)
                setColorFilter(palette.primaryForeground)
                layoutParams = LinearLayout.LayoutParams(d(18f), d(18f))
            },
        )
        composeFab.addView(
            TextView(activity).apply {
                text = "New SMS"
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(palette.primaryForeground)
                setPadding(d(8f), 0, 0, 0)
            },
        )
        frame.addView(composeFab)
        return frame
    }

    private fun promptNewConversation() {
        val input = EditText(activity).apply {
            hint = "Phone number (e.g. +15550101234)"
            inputType = InputType.TYPE_CLASS_PHONE
            setPadding(d(20f), d(14f), d(20f), d(14f))
        }
        AlertDialog.Builder(activity)
            .setTitle("New message")
            .setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Open") { _, _ ->
                val num = input.text?.toString()?.trim().orEmpty()
                if (num.isNotEmpty()) {
                    openThread(-1L, num, SimpContactLookup.lookupDisplayName(activity, num))
                }
            }
            .show()
    }

    private fun openThread(threadId: Long, address: String, displayName: String?) {
        val intent = Intent(activity, SmsThreadActivity::class.java)
            .putExtra(SmsThreadActivity.EXTRA_THREAD_ID, threadId)
            .putExtra(SmsThreadActivity.EXTRA_ADDRESS, address)
            .putExtra(SmsThreadActivity.EXTRA_DISPLAY_NAME, displayName)
            .putExtra(SmsThreadActivity.EXTRA_HAS_CALLS, navigator.hasTab(AppTabContract.TAB_CALLS))
        activity.startActivity(intent)
    }

    private fun reloadThreads() {
        val allowed = LocalSmsRepository.hasReadSms(activity)
        permissionCard.visibility = if (allowed) View.GONE else View.VISIBLE
        if (!allowed) {
            allThreads = emptyList()
            renderList()
            return
        }
        io.execute {
            val loaded = LocalSmsRepository.loadThreads(activity)
            main.post {
                allThreads = loaded
                renderList()
            }
        }
    }

    private fun renderList() {
        val q = searchQuery.lowercase(Locale.ROOT)
        val filtered = if (q.isEmpty()) allThreads else allThreads.filter {
            it.address.lowercase(Locale.ROOT).contains(q) ||
                it.displayName?.lowercase(Locale.ROOT)?.contains(q) == true ||
                it.snippet.lowercase(Locale.ROOT).contains(q)
        }
        adapter.submit(filtered)
        emptyView.visibility = if (LocalSmsRepository.hasReadSms(activity) && filtered.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun formatThreadTime(dateMs: Long): String {
        val cal = Calendar.getInstance()
        val y = cal.get(Calendar.YEAR)
        val day = cal.get(Calendar.DAY_OF_YEAR)
        cal.timeInMillis = dateMs
        return when {
            cal.get(Calendar.YEAR) == y && cal.get(Calendar.DAY_OF_YEAR) == day ->
                SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(dateMs))
            cal.get(Calendar.YEAR) == y && cal.get(Calendar.DAY_OF_YEAR) == day - 1 -> "Yesterday"
            else -> SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(dateMs))
        }
    }

    private inner class ThreadAdapter : RecyclerView.Adapter<ThreadAdapter.Holder>() {
        private var items: List<LocalSmsRepository.ThreadSummary> = emptyList()

        fun submit(newItems: List<LocalSmsRepository.ThreadSummary>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(d(14f), d(10f), d(14f), d(10f))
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
            holder.row.setOnClickListener { openThread(item.threadId, item.address, item.displayName) }

            val title = item.displayName ?: SimpContactLookup.formatNumber(item.address)
            val avColors = SimpUiTokens.avatarColors(activity, title)
            holder.row.addView(
                TextView(activity).apply {
                    text = SimpUiTokens.avatarInitial(item.displayName, item.address)
                    textSize = 15f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(avColors.fg)
                    gravity = Gravity.CENTER
                    background = SimpUiTokens.roundedBg(avColors.bg, d(999f).toFloat())
                    layoutParams = LinearLayout.LayoutParams(d(42f), d(42f))
                },
            )

            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = d(12f)
                    marginEnd = d(10f)
                }
            }
            col.addView(
                TextView(activity).apply {
                    text = title
                    textSize = 14.5f
                    setTypeface(typeface, if (item.unread) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(palette.foreground)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                },
            )
            val preview = if (item.outgoing) "You: ${item.snippet}" else item.snippet
            col.addView(
                TextView(activity).apply {
                    text = preview
                    textSize = 12.5f
                    setTextColor(if (item.unread) palette.foreground else palette.mutedForeground)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = d(2f) }
                },
            )
            holder.row.addView(col)

            holder.row.addView(
                TextView(activity).apply {
                    text = formatThreadTime(item.dateMs)
                    textSize = 11.5f
                    setTypeface(typeface, if (item.unread) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(if (item.unread) palette.foreground else palette.mutedForeground)
                },
            )
        }

        inner class Holder(val row: LinearLayout) : RecyclerView.ViewHolder(row)
    }

    companion object {
        private const val REQ_READ_SMS = 7301
    }
}
