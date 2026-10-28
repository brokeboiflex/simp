package com.vernu.sms.providers.voice

import android.app.Activity
import android.os.*
import android.widget.*
import android.content.Intent
import android.net.Uri

/** Required local dialer surface while SIMP holds Android's dialer role. */
class GatewayCallActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var engine: VoiceEngine
    private lateinit var label: TextView
    private val refresh = object : Runnable { override fun run() { label.text = engine.callLabel(); main.postDelayed(this, 500) } }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); engine = VoiceEngine.get(this)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 32, 32, 32) }
        setContentView(box)
        label = TextView(this).apply { textSize = 24f }; box.addView(label)
        box.addView(Button(this).apply { text = "Answer"; setOnClickListener { engine.localAnswer() } })
        box.addView(Button(this).apply { text = "Hang up"; setOnClickListener { engine.localHangup() } })
        val number = EditText(this).apply { hint = "Phone number"; inputType = android.text.InputType.TYPE_CLASS_PHONE; setText(intent.data?.schemeSpecificPart.orEmpty()) }; box.addView(number)
        box.addView(Button(this).apply { text = "Call"; setOnClickListener {
            try { getSystemService(android.telecom.TelecomManager::class.java).placeCall(Uri.fromParts("tel", number.text.toString(), null), Bundle()) }
            catch (e: Exception) { Toast.makeText(this@GatewayCallActivity, "Grant phone permissions before dialing", Toast.LENGTH_LONG).show() }
        } })
    }
    override fun onResume() { super.onResume(); main.post(refresh) }
    override fun onPause() { main.removeCallbacks(refresh); super.onPause() }
}
