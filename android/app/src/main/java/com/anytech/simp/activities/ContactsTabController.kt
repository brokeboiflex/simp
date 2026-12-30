package com.anytech.simp.activities

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.text.Editable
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
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.anytech.simp.R
import com.anytech.simp.core.AppTabContract
import com.anytech.simp.core.SimpContactLookup
import com.anytech.simp.core.SimpUiTokens
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Contacts tab hosted in MainActivity when either voice or sms is compiled in.
 * Anchored on Google Contacts M3E (Favorites + A-Z grouped rounded containers, 1-tap Message & Call
 * buttons gated by compiled features, '+' FAB delegating to Android ContactsContract Insert).
 */
class ContactsTabController(
    private val activity: Activity,
    private val navigator: AppTabContract.Navigator,
) : AppTabContract.TabController {

    private data class GroupSection(
        val title: String,
        val contacts: List<SimpContactLookup.ContactEntry>,
    )

    private val palette = SimpUiTokens.of(activity)
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    private val rootView: FrameLayout
    private lateinit var permissionCard: LinearLayout
    private lateinit var emptyView: TextView
    private lateinit var recycler: RecyclerView

    private val adapter = GroupAdapter()
    private var allContacts: List<SimpContactLookup.ContactEntry> = emptyList()
    private var searchQuery = ""

    init {
        rootView = buildRoot()
        reloadContacts()
    }

    override fun getView(): View = rootView

    override fun onTabSelected() = reloadContacts()

    override fun onResume() = reloadContacts()

    override fun onDestroy() {
        io.shutdownNow()
    }

    override fun headerBadge(): String? =
        if (allContacts.isNotEmpty()) allContacts.size.toString() else null

    override fun onPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode == REQ_READ_CONTACTS) {
            SimpContactLookup.clearCache()
            reloadContacts()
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
                setImageResource(R.drawable.ic_tabler_search)
                setColorFilter(palette.mutedForeground)
                layoutParams = LinearLayout.LayoutParams(d(17f), d(17f))
            },
        )
        searchPill.addView(
            EditText(activity).apply {
                hint = "Search contacts"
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
                        renderGroups()
                    }
                    override fun afterTextChanged(s: Editable?) {}
                })
            },
        )
        searchWrap.addView(searchPill)
        col.addView(searchWrap)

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
                text = "Allow contacts access"
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(palette.foreground)
            },
        )
        permissionCard.addView(
            TextView(activity).apply {
                text = "Browse your phone's shared contacts here for 1-tap calling, messaging, and caller ID."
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
                text = "Allow contacts"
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
                        AppTabContract.TAB_CONTACTS,
                        arrayOf(Manifest.permission.READ_CONTACTS),
                        REQ_READ_CONTACTS,
                    )
                }
            },
        )
        col.addView(permissionCard)

        emptyView = TextView(activity).apply {
            text = "No contacts found"
            textSize = 14f
            setTextColor(palette.mutedForeground)
            gravity = Gravity.CENTER
            setPadding(d(24f), d(40f), d(24f), d(24f))
            visibility = View.GONE
        }
        col.addView(emptyView)

        recycler = RecyclerView(activity).apply {
            layoutManager = LinearLayoutManager(activity)
            adapter = this@ContactsTabController.adapter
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

        // Bottom-right '+' FAB (M3E rounded-square) launching Android's shared Contacts insert flow
        val addFab = FrameLayout(activity).apply {
            background = SimpUiTokens.roundedBg(palette.primary, d(16f).toFloat())
            elevation = d(6f).toFloat()
            isClickable = true
            isFocusable = true
            contentDescription = "Add contact"
            layoutParams = FrameLayout.LayoutParams(d(52f), d(52f), Gravity.BOTTOM or Gravity.END).apply {
                setMargins(0, 0, d(16f), d(16f))
            }
            setOnClickListener {
                try {
                    val intent = Intent(ContactsContract.Intents.Insert.ACTION).apply {
                        type = ContactsContract.RawContacts.CONTENT_TYPE
                    }
                    activity.startActivity(intent)
                } catch (_: Exception) {
                    Toast.makeText(activity, "No Contacts app available", Toast.LENGTH_SHORT).show()
                }
            }
        }
        addFab.addView(
            ImageView(activity).apply {
                setImageResource(R.drawable.ic_tabler_plus)
                setColorFilter(palette.primaryForeground)
                layoutParams = FrameLayout.LayoutParams(d(22f), d(22f), Gravity.CENTER)
            },
        )
        frame.addView(addFab)
        return frame
    }

    private fun reloadContacts() {
        val allowed = SimpContactLookup.hasReadContacts(activity)
        permissionCard.visibility = if (allowed) View.GONE else View.VISIBLE
        if (!allowed) {
            allContacts = emptyList()
            renderGroups()
            return
        }
        io.execute {
            val loaded = SimpContactLookup.loadPhoneContacts(activity)
            main.post {
                allContacts = loaded
                renderGroups()
            }
        }
    }

    private fun renderGroups() {
        val q = searchQuery.lowercase(Locale.ROOT)
        val filtered = if (q.isEmpty()) allContacts else allContacts.filter {
            it.displayName.lowercase(Locale.ROOT).contains(q) ||
                it.phoneNumber.lowercase(Locale.ROOT).contains(q) ||
                it.normalizedDigits.contains(q)
        }

        val sections = ArrayList<GroupSection>()
        val favorites = filtered.filter { it.starred }
        if (favorites.isNotEmpty()) {
            sections.add(GroupSection("★ Favorites", favorites))
        }
        val byLetter = LinkedHashMap<String, MutableList<SimpContactLookup.ContactEntry>>()
        for (c in filtered) {
            val first = c.displayName.trim().firstOrNull { it.isLetter() }?.uppercaseChar()?.toString() ?: "#"
            byLetter.getOrPut(first) { ArrayList() }.add(c)
        }
        for ((letter, list) in byLetter) {
            sections.add(GroupSection(letter, list))
        }
        adapter.submit(sections)
        emptyView.visibility = if (SimpContactLookup.hasReadContacts(activity) && sections.isEmpty()) View.VISIBLE else View.GONE
    }

    private inner class GroupAdapter : RecyclerView.Adapter<GroupAdapter.Holder>() {
        private var sections: List<GroupSection> = emptyList()

        fun submit(newSections: List<GroupSection>) {
            sections = newSections
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = sections.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT,
                )
            }
            return Holder(col)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val section = sections[position]
            holder.col.removeAllViews()

            holder.col.addView(
                TextView(activity).apply {
                    text = section.title
                    textSize = 12f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(palette.mutedForeground)
                    setPadding(d(16f), d(8f), d(16f), d(4f))
                },
            )

            val cardFill = if (palette.isDark) palette.card else palette.muted
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = SimpUiTokens.roundedBg(cardFill, d(18f).toFloat(), palette.cardRing, d(1f))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { setMargins(d(12f), d(2f), d(12f), d(6f)) }
            }

            section.contacts.forEachIndexed { idx, contact ->
                if (idx > 0) {
                    card.addView(
                        View(activity).apply {
                            setBackgroundColor(palette.border)
                            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, d(1f))
                        },
                    )
                }
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(d(12f), d(9f), d(10f), d(9f))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        try {
                            val lookupUri = ContactsContract.Contacts.getLookupUri(contact.contactId, contact.lookupKey)
                            if (lookupUri != null) {
                                activity.startActivity(Intent(Intent.ACTION_VIEW, lookupUri))
                            }
                        } catch (_: Exception) {
                            if (navigator.hasTab(AppTabContract.TAB_CALLS)) navigator.openDialer(contact.phoneNumber)
                        }
                    }
                }

                val avColors = SimpUiTokens.avatarColors(activity, contact.displayName)
                row.addView(
                    TextView(activity).apply {
                        text = SimpUiTokens.avatarInitial(contact.displayName, contact.phoneNumber)
                        textSize = 15f
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(avColors.fg)
                        gravity = Gravity.CENTER
                        background = SimpUiTokens.roundedBg(avColors.bg, d(999f).toFloat())
                        layoutParams = LinearLayout.LayoutParams(d(40f), d(40f))
                    },
                )

                val info = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = d(12f)
                        marginEnd = d(6f)
                    }
                }
                info.addView(
                    TextView(activity).apply {
                        text = contact.displayName
                        textSize = 14.5f
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(palette.foreground)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                )
                info.addView(
                    TextView(activity).apply {
                        text = SimpContactLookup.formatNumber(contact.phoneNumber)
                        textSize = 12f
                        setTextColor(palette.mutedForeground)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    },
                )
                row.addView(info)

                if (navigator.hasTab(AppTabContract.TAB_MESSAGES)) {
                    val msgBtn = FrameLayout(activity).apply {
                        layoutParams = LinearLayout.LayoutParams(d(38f), d(38f))
                        isClickable = true
                        isFocusable = true
                        contentDescription = "Message ${contact.displayName}"
                        setOnClickListener { navigator.openMessages(contact.phoneNumber, contact.displayName) }
                    }
                    msgBtn.addView(
                        ImageView(activity).apply {
                            setImageResource(R.drawable.ic_tabler_message)
                            setColorFilter(palette.foreground)
                            alpha = 0.85f
                            layoutParams = FrameLayout.LayoutParams(d(17f), d(17f), Gravity.CENTER)
                        },
                    )
                    row.addView(msgBtn)
                }

                if (navigator.hasTab(AppTabContract.TAB_CALLS)) {
                    val callBtn = FrameLayout(activity).apply {
                        layoutParams = LinearLayout.LayoutParams(d(38f), d(38f))
                        isClickable = true
                        isFocusable = true
                        contentDescription = "Call ${contact.displayName}"
                        setOnClickListener { navigator.placeCall(contact.phoneNumber) }
                    }
                    callBtn.addView(
                        ImageView(activity).apply {
                            setImageResource(R.drawable.ic_tabler_phone)
                            setColorFilter(palette.foreground)
                            alpha = 0.85f
                            layoutParams = FrameLayout.LayoutParams(d(17f), d(17f), Gravity.CENTER)
                        },
                    )
                    row.addView(callBtn)
                }

                card.addView(row)
            }
            holder.col.addView(card)
        }

        inner class Holder(val col: LinearLayout) : RecyclerView.ViewHolder(col)
    }

    companion object {
        private const val REQ_READ_CONTACTS = 7401
    }
}
