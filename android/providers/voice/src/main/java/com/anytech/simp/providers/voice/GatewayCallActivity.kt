package com.anytech.simp.providers.voice

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.*
import android.widget.*
import androidx.core.content.ContextCompat

/** Required local dialer surface while SIMP holds Android's dialer role. */
class GatewayCallActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var engine: VoiceEngine
    private lateinit var label: TextView
    private lateinit var numberInput: EditText
    private val refresh = object : Runnable { override fun run() { label.text = engine.callLabel(); main.postDelayed(this, 500) } }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); engine = VoiceEngine.get(this)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        val box = stack(this)
        setContentView(box)
        label = TextView(this).apply { textSize = 24f }; box.addView(label)
        box.addView(Button(this).apply { text = "Answer"; setOnClickListener { engine.localAnswer() } })
        box.addView(Button(this).apply { text = "Hang up"; setOnClickListener { engine.localHangup() } })
        numberInput = EditText(this).apply {
            hint = "Phone number"
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            setText(intent?.data?.schemeSpecificPart.orEmpty())
        }
        box.addView(numberInput)
        box.addView(Button(this).apply { text = "Call"; setOnClickListener {
            if (ContextCompat.checkSelfPermission(this@GatewayCallActivity, Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this@GatewayCallActivity, "Grant phone permissions before dialing", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            try {
                getSystemService(android.telecom.TelecomManager::class.java)
                    ?.placeCall(Uri.fromParts("tel", numberInput.text.toString(), null), Bundle())
            } catch (_: SecurityException) {
                Toast.makeText(this@GatewayCallActivity, "Grant phone permissions before dialing", Toast.LENGTH_LONG).show()
            } catch (_: Exception) {
                Toast.makeText(this@GatewayCallActivity, "Grant phone permissions before dialing", Toast.LENGTH_LONG).show()
            }
        } })
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.data?.schemeSpecificPart?.let { numberInput.setText(it) }
    }
    override fun onResume() { super.onResume(); main.post(refresh) }
    override fun onPause() { main.removeCallbacks(refresh); super.onPause() }
}
