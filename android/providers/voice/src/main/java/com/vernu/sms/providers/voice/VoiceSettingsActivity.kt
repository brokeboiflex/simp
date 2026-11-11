package com.vernu.sms.providers.voice

import android.Manifest
import android.app.Activity
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.*
import android.telecom.TelecomManager
import android.view.ViewGroup
import android.widget.*
import com.google.gson.JsonParser
import com.vernu.sms.core.GatewayRuntime
import rikka.shizuku.Shizuku

/** Explicit local consent. No silent role, appops, or permission changes. */
class VoiceSettingsActivity : Activity() {
    private lateinit var engine: VoiceEngine
    private lateinit var health: TextView
    private val main = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable { override fun run() {
        val state = engine.health()
        health.text = state.get("status").asString + "\nSIP registered: " + state.get("sipRegistered").asBoolean +
            "\nShizuku: " + state.get("shizuku").asBoolean + "\nDefault phone app: " + state.get("dialer").asBoolean
        main.postDelayed(this, 2000)
    } }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); title = "Voice gateway"
        engine = VoiceEngine.get(this)
        engine.start(GatewayRuntime.get(this))
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 24, 32, 32) }
        setContentView(ScrollView(this).apply { addView(box) })
        fun text(value: String) { box.addView(TextView(this).apply { text = value; textSize = 16f; setPadding(0, 12, 0, 12) }) }
        fun button(label: String, action: () -> Unit) { box.addView(Button(this).apply { text = label; setOnClickListener { try { action() } catch (e: Exception) { Toast.makeText(this@VoiceSettingsActivity, e.message, Toast.LENGTH_LONG).show() } } }) }
        text("Voice bridges real SIM calls to your PBX or raw audio client. Use a dedicated phone. Android 11+, working telephony RX/TX routes and Shizuku v13+ are required. A real call must confirm two-way audio.")
        box.addView(Switch(this).apply { text = "Enable voice gateway"; isChecked = engine.enabled(); setOnCheckedChangeListener { _, checked -> engine.setEnabled(checked); GatewayRuntime.get(this@VoiceSettingsActivity).connect() } })
        button("1. Grant phone permissions") { requestPermissions(arrayOf(Manifest.permission.CALL_PHONE, Manifest.permission.READ_PHONE_STATE, Manifest.permission.ANSWER_PHONE_CALLS, Manifest.permission.READ_PHONE_NUMBERS), 70) }
        button("2. Select default phone app") {
            check(Build.VERSION.SDK_INT >= 30) { "Voice requires Android 11 or newer" }
            if (Build.VERSION.SDK_INT >= 29) startActivityForResult(getSystemService(RoleManager::class.java).createRequestRoleIntent(RoleManager.ROLE_DIALER), 71)
            else startActivity(Intent(TelecomManager.ACTION_CHANGE_DEFAULT_DIALER).putExtra(TelecomManager.EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME, packageName))
        }
        button("3. Start and allow Shizuku") {
            if (!Shizuku.pingBinder()) { startActivity(ShizukuGuide.openIntent(this)); return@button }
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) Shizuku.requestPermission(72)
        }
        text("Shizuku stops on every reboot. If voice waits on it for a minute, SIMP shows an alert on its main screen and a notification: connect to Wi-Fi, open Shizuku and tap Start under wireless debugging. On Android 13+, Shizuku 13.6 can start itself on trusted Wi-Fi, but 13.6.0 crashes on some MediaTek phones, which need 13.5.4. Keep the phone powered and allow SIMP and Shizuku to run in the background in your vendor's battery settings.")
        val config = JsonParser.parseString(engine.prefs.getString("sip", "{}")).asJsonObject
        val fields = linkedMapOf<String, EditText>()
        for ((key, hint) in linkedMapOf("host" to "PBX hostname (TLS certificate must match)", "port" to "TLS port (5061)", "username" to "SIP username", "password" to "SIP password", "inboundNumber" to "PBX destination for incoming SIM calls", "simNumber" to "SIM slot (1-based, optional)")) {
            val field = EditText(this).apply {
                this.hint = hint; setSingleLine(true)
                inputType = when (key) { "password" -> android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD; "port", "simNumber" -> android.text.InputType.TYPE_CLASS_NUMBER; else -> android.text.InputType.TYPE_CLASS_TEXT }
                if (config.has(key)) setText(config.get(key).asString)
            }; fields[key] = field; box.addView(field)
        }
        button("Save SIP configuration") {
            val value = com.google.gson.JsonObject()
            for ((key, field) in fields) {
                val content = field.text.toString().let { if (key == "password") it else it.trim() }
                if (key in listOf("port", "simNumber")) { if (content.isNotEmpty()) value.addProperty(key, content.toInt()) }
                else value.addProperty(key, content)
            }
            engine.saveConfiguration(value)
            Toast.makeText(this, "Saved. TLS and SRTP are required on the PBX.", Toast.LENGTH_LONG).show()
        }
        health = TextView(this).apply { textSize = 16f; setPadding(0, 24, 0, 12) }; box.addView(health)
        button("Open system phone-app settings") { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
        text("SIP audio uses G.722 or G.711 and encrypted SRTP. Put the PBX on a reachable LAN/VPN, or configure its NAT and symmetric RTP. Raw audio uses the server's WSS connection. Emergency numbers are never routed remotely.")
    }
    override fun onResume() { super.onResume(); main.post(refresh) }
    override fun onPause() { main.removeCallbacks(refresh); super.onPause() }
}
