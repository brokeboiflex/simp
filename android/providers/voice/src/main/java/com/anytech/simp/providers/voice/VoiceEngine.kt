package com.anytech.simp.providers.voice

import android.Manifest
import android.app.role.RoleManager
import android.content.*
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.*
import android.telecom.*
import android.telephony.*
import androidx.core.content.ContextCompat
import com.google.gson.*
import com.anytech.simp.core.GatewayRuntime
import com.anytech.simp.privileged.BrokerConnection
import com.anytech.simp.privileged.PrivilegedRuntime
import com.anytech.simp.providers.voice.vendor.sip.*
import java.net.DatagramSocket
import java.util.UUID
import java.util.concurrent.*
import rikka.shizuku.Shizuku

/** All call transitions run on the main looper; media and networking never do. */
class VoiceEngine private constructor(private val context: Context) {
    companion object {
        @Volatile private var singleton: VoiceEngine? = null
        @JvmStatic fun get(context: Context): VoiceEngine = singleton ?: synchronized(this) {
            singleton ?: VoiceEngine(context.applicationContext).also { singleton = it }
        }
    }
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    val prefs = context.getSharedPreferences("simp_voice", Context.MODE_PRIVATE)
    private val telecom = context.getSystemService(TelecomManager::class.java)
    private val broker = BrokerConnection(context) { main.post { refresh() } }
    private var host: GatewayRuntime? = null
    private var granted = false
    private var running = false
    private var sip: SipClient? = null
    private var sipStarting = false
    private var sipGeneration = 0
    private var status = "Voice disabled"
    private var shizukuIssue: ShizukuGuide.Issue? = null
    private val shizukuGuide = ShizukuGuide(context)
    private var preflight = JsonObject()
    private val bindReceived = Shizuku.OnBinderReceivedListener { main.post { refresh() } }
    private val bindDied = Shizuku.OnBinderDeadListener { main.post {
        if (!VoiceSetup.builtinBrokerRunning(context)) {
            broker.close(); preflight = JsonObject(); end("Privileged audio broker stopped")
        }
        refresh()
    } }
    private val permission = Shizuku.OnRequestPermissionResultListener { _, _ -> main.post { refresh() } }
    private val privilegedChanged = Runnable { main.post {
        if (!VoiceSetup.privilegedReady(context)) {
            broker.close(); preflight = JsonObject(); end("Privileged audio broker stopped")
        }
        refresh()
    } }
    private var service: GatewayInCallService? = null
    @Volatile private var session: Session? = null
    private val pendingCancelTracker = PreAttachOutgoingCancelTracker()
    private var mediaStarting = false
    private var networkCallbackRegistered = false
    private val healthLoop = object : Runnable { override fun run() { if (running) { refresh(); main.postDelayed(this, 15000) } } }
    // A returning network gets a fresh SIP client at once instead of waiting out
    // the outage's backoff. A registered client or an active call is left alone.
    private val networkReturned = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { main.post {
            if (running && session == null && !sipStarting && sip?.registered != true && prefs.contains("sip")) { SipClient.resetBackoff(); stopSip(); refresh() }
        } }
    }
    private data class Session(val id: String = UUID.randomUUID().toString(), val direction: String, val number: String,
        var mode: String, var cell: Call? = null, var sipCall: SipCall? = null, var rtp: DatagramSocket? = null,
        var media: CallMedia? = null, var sipTarget: String? = null, var state: String = "dialing", var owned: Boolean = true,
        var previousMuted: Boolean? = null, var mediaActive: Boolean = false, var connectedAtMs: Long = 0L)

    data class CallUiSnapshot(
        val active: Boolean,
        val state: String,
        val direction: String,
        val number: String,
        val connectedAtMs: Long,
        val isMuted: Boolean,
        val audioRoute: Int,
        val supportedRouteMask: Int,
        val isOnHold: Boolean,
        val isGatewayOwned: Boolean,
        val mode: String,
        val canHold: Boolean,
    )

    private val uiListeners = CopyOnWriteArraySet<(CallUiSnapshot) -> Unit>()

    fun addUiListener(listener: (CallUiSnapshot) -> Unit) {
        uiListeners.add(listener)
        main.post { listener(callUiSnapshot()) }
    }

    fun removeUiListener(listener: (CallUiSnapshot) -> Unit) {
        uiListeners.remove(listener)
    }

    private fun notifyUi() {
        if (uiListeners.isEmpty()) return
        val snap = buildUiSnapshot()
        for (l in uiListeners) {
            try { l(snap) } catch (_: Exception) {}
        }
    }

    private fun buildUiSnapshot(): CallUiSnapshot {
        val current = session
        val audio = service?.callAudioState
        val muted = audio?.isMuted == true
        val route = audio?.route ?: CallAudioState.ROUTE_EARPIECE
        val supported = audio?.supportedRouteMask ?: (CallAudioState.ROUTE_EARPIECE or CallAudioState.ROUTE_SPEAKER)
        if (current == null) {
            return CallUiSnapshot(
                active = false, state = "idle", direction = "outgoing", number = "",
                connectedAtMs = 0L, isMuted = muted, audioRoute = route, supportedRouteMask = supported,
                isOnHold = false, isGatewayOwned = false, mode = "local", canHold = false,
            )
        }
        val cellState = current.cell?.state
        val uiState = when (cellState) {
            Call.STATE_RINGING -> "ringing"
            Call.STATE_DIALING, Call.STATE_CONNECTING -> "dialing"
            Call.STATE_HOLDING -> "holding"
            Call.STATE_ACTIVE -> "active"
            Call.STATE_DISCONNECTING, Call.STATE_DISCONNECTED -> "ended"
            else -> current.state
        }
        val caps = current.cell?.details?.callCapabilities ?: 0
        val canHold = (caps and Call.Details.CAPABILITY_HOLD) != 0 || cellState == Call.STATE_HOLDING
        return CallUiSnapshot(
            active = true,
            state = uiState,
            direction = current.direction,
            number = current.number,
            connectedAtMs = current.connectedAtMs,
            isMuted = muted,
            audioRoute = route,
            supportedRouteMask = supported,
            isOnHold = cellState == Call.STATE_HOLDING,
            isGatewayOwned = current.owned,
            mode = current.mode,
            canHold = canHold,
        )
    }

    fun callUiSnapshot(): CallUiSnapshot = onMain { buildUiSnapshot() }

    fun audioStateChanged() = onMain { notifyUi() }
    private fun <T> onMain(action: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return action()
        val task = FutureTask(Callable(action)); main.post(task); return task.get(10, TimeUnit.SECONDS)
    }
    fun start(host: GatewayRuntime) = onMain {
        this.host = host
        if (!running) {
            running = true
            PrivilegedRuntime.get(context).addListener(privilegedChanged)
            PrivilegedRuntime.get(context).ensureStartedAsync()
            Shizuku.addBinderReceivedListenerSticky(bindReceived); Shizuku.addBinderDeadListener(bindDied)
            Shizuku.addRequestPermissionResultListener(permission); main.post(healthLoop)
            if (!networkCallbackRegistered) {
                try {
                    val cm = context.getSystemService(ConnectivityManager::class.java)
                    if (cm != null) {
                        cm.registerDefaultNetworkCallback(networkReturned)
                        networkCallbackRegistered = true
                    }
                } catch (_: Exception) {
                }
            }
        }
    }
    fun grants(granted: Boolean) = onMain {
        this.granted = granted
        if (!granted) { end("Voice grant or control connection unavailable"); stopSip() }
        refresh()
    }
    fun enabled() = prefs.getBoolean("enabled", false)
    fun setEnabled(value: Boolean) = onMain {
        prefs.edit().putBoolean("enabled", value).apply()
        if (!value) { end("Voice disabled"); stopSip(); broker.close() }
        refresh()
    }
    private fun localReady(): Boolean {
        shizukuIssue = null
        try {
        if (Build.VERSION.SDK_INT < 30) { status = "Voice requires Android 11+"; return false }
        if (!enabled()) { status = "Voice disabled"; return false }
        if (telecom.defaultDialerPackage != context.packageName) { status = "Select SIMP as the default phone app"; return false }
        if (context.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED || context.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            status = "Grant phone permissions"; return false
        }
        if (!VoiceSetup.builtinBrokerRunning(context)) {
            val runtime = PrivilegedRuntime.get(context)
            runtime.ensureStartedAsync()
            if (VoiceSetup.shizukuRunning()) {
                val ver = try { Shizuku.getVersion() } catch (_: Throwable) { 0 }
                if (ver < 13) {
                    shizukuIssue = ShizukuGuide.Issue.OUTDATED
                    status = "Set up SIMP privileged access (or update Shizuku to 13+)"
                    return false
                }
                if (!VoiceSetup.shizukuAllowed()) {
                    shizukuIssue = ShizukuGuide.Issue.UNAUTHORIZED
                    status = "Set up SIMP privileged access or allow SIMP in Shizuku"
                    return false
                }
            } else {
                shizukuIssue = if (runtime.isPaired()) ShizukuGuide.Issue.STOPPED else ShizukuGuide.Issue.MISSING
                status = if (runtime.isPaired()) {
                    "Start SIMP privileged access (or connect to Wi-Fi for auto-start)"
                } else {
                    "Set up privileged access in SIMP (one-time Wireless debugging pairing)"
                }
                return false
            }
        }
        broker.bind()
        if (broker.get() == null) { if (broker.failed()) shizukuIssue = ShizukuGuide.Issue.BROKER; status = broker.status; return false }
        try { preflight = JsonParser.parseString(broker.get()!!.preflight()).asJsonObject }
        catch (_: Exception) { shizukuIssue = ShizukuGuide.Issue.BROKER; status = "Privileged audio broker unavailable"; return false }
        if (!preflight.get("supported").asBoolean) { status = "Vendor audio policy has no usable telephony RX/TX pair"; return false }
        status = "Audio preflight passed; real-call verification required"
        return true
        } catch (_: Exception) { status = "Voice prerequisites unavailable; check privileged access and phone permissions"; return false }
    }
    private fun refresh() {
        if (!running) return
        val ready = localReady()
        shizukuGuide.update(shizukuIssue)
        if (!ready) { if (session != null) end(status); stopSip(); return }
        if (!granted) { status = "Waiting for server voice grant and connection"; return }
        if (sip == null && !sipStarting && prefs.contains("sip")) startSip()
    }
    fun health(): JsonObject = onMain {
        JsonObject().apply {
            addProperty("enabled", enabled()); addProperty("status", status)
            addProperty("shizuku", VoiceSetup.builtinBrokerRunning(context) || VoiceSetup.shizukuRunning())
            addProperty("privilegedReady", VoiceSetup.privilegedReady(context))
            addProperty("dialer", telecom.defaultDialerPackage == context.packageName)
            addProperty("sipRegistered", sip?.registered == true); add("audio", preflight.deepCopy())
            session?.let { addProperty("callId", it.id); addProperty("callState", it.state) }
        }
    }
    private fun startSip() {
        val config = JsonParser.parseString(prefs.getString("sip", "{}")).asJsonObject
        val generation = ++sipGeneration; sipStarting = true
        io.execute {
            var client: SipClient? = null
            try {
                val cm = context.getSystemService(ConnectivityManager::class.java)
                val network = cm.activeNetwork ?: error("No network")
                val ip = cm.getLinkProperties(network)?.linkAddresses?.firstOrNull { it.address is java.net.Inet4Address && !it.address.isLoopbackAddress }?.address?.hostAddress ?: error("IPv4 network required for SIP")
                SipBuilder.codecMode = "both"
                client = SipClient(config.get("username").asString, config.get("password").asString, config.get("host").asString,
                    config.get("port")?.asInt ?: 5061, ip, 5060, network, ip, true, true)
                val endpoint = client
                client.listener = object : SipClient.Listener {
                    override fun onRegistered() { main.post { if (sip === endpoint) status = "SIP registered; ready for calls" } }
                    override fun onRegistrationFailed() { main.post { if (sip === endpoint) status = "SIP registration failed; check PBX TLS and credentials" } }
                    override fun onIncomingCall(call: SipCall) { main.post {
                        if (sip !== endpoint || !enabled() || !granted || session != null || !localReady()) { call.reject(480, "Gateway unavailable"); return@post }
                        if (!call.srtpActive) { call.reject(488, "SRTP required"); return@post }
                        try {
                            val number = call.gsmForwardNumber ?: call.originalInvite?.dialedNumber ?: error("Missing cellular target")
                            val current = newOutgoing(number, "sip", config.get("simNumber")?.asInt)
                            current.sipCall = call; current.rtp = DatagramSocket(0); listen(current, call)
                        } catch (_: Exception) { call.reject(403, "Cellular target unavailable"); end("Could not place cellular call") }
                    } }
                    override fun onCallTerminated(call: SipCall) { main.post { if (session?.sipCall === call) end(null) } }
                }
                main.post {
                    if (generation == sipGeneration && running && granted && enabled()) { sip = endpoint; sipStarting = false }
                    else io.execute { endpoint.stop() }
                }
                client.start()
            } catch (_: Exception) {
                client?.stop()
                main.post { if (generation == sipGeneration) { sip = null; sipStarting = false; status = "SIP connection failed; check network and configuration" } }
            }
        }
    }
    private fun stopSip() { sipGeneration++; sipStarting = false; val client = sip; sip = null; if (client != null) io.execute { client.stop() } }
    fun saveConfiguration(params: JsonObject) = onMain {
        check(session == null) { "Wait until the active call ends before changing SIP" }
        for (key in listOf("host", "username", "password", "inboundNumber")) require(params.get(key)?.asString?.let { it.isNotBlank() && it.length <= 256 && !it.contains('\r') && !it.contains('\n') } == true) { "Invalid SIP $key" }
        require(params.get("host").asString.matches(Regex("[a-zA-Z0-9.-]+"))) { "Use a PBX hostname" }
        for (key in listOf("username", "inboundNumber")) require(params.get(key).asString.matches(Regex("[a-zA-Z0-9+_.-]+"))) { "Invalid SIP $key" }
        require((params.get("port")?.asInt ?: 5061) in 1..65535) { "Invalid SIP port" }
        require((params.get("simNumber")?.asInt ?: 1) in 1..8) { "Invalid SIM slot" }
        check(prefs.edit().putString("sip", params.toString()).commit()) { "Could not save SIP configuration" }
        stopSip(); refresh()
    }
    fun execute(type: String, params: JsonObject): JsonObject = onMain {
        if (type == "voice.preflight") { refresh(); return@onMain health() }
        check(granted && enabled()) { "Enable voice locally and grant voice on the server" }
        when (type) {
            "voice.configure" -> {
                saveConfiguration(params)
                JsonObject().apply { addProperty("configured", true) }
            }
            "voice.dial" -> {
                check(localReady()) { status }
                val mode = params.get("mode").asString; require(mode == "sip" || mode == "raw")
                if (mode == "raw") check(host?.hasControlConnection() == true) { "Raw audio requires an active control WebSocket" }
                if (mode == "sip") check(sip?.registered == true) { "SIP is not registered" }
                val current = newOutgoing(params.get("number").asString, mode, params.get("simNumber")?.asInt)
                current.sipTarget = params.get("sipTarget")?.asString
                JsonObject().apply { addProperty("callId", current.id) }
            }
            "voice.answer" -> {
                val current = requireSession(params); check(current.cell?.state == Call.STATE_RINGING) { "Call is not ringing" }
                check(localReady()) { status }; require(params.get("mode").asString == "raw")
                check(host?.hasControlConnection() == true) { "Raw audio requires an active control WebSocket" }
                // Explicit raw answer takes ownership from a still-ringing PBX leg.
                val sipLeg = current.sipCall; current.sipCall = null
                sipLeg?.listener = null; sipLeg?.hangup(); current.rtp?.close(); current.rtp = null
                current.mode = "raw"; current.owned = true; current.cell!!.answer(VideoProfile.STATE_AUDIO_ONLY)
                JsonObject().apply { addProperty("callId", current.id) }
            }
            "voice.hangup" -> { requireSession(params); end(null); JsonObject().apply { addProperty("ended", true) } }
            "voice.dtmf" -> {
                val current = requireSession(params); check(current.cell?.state == Call.STATE_ACTIVE) { "Call is not active" }
                digit(current, params.get("digit").asString.single(), 160); JsonObject().apply { addProperty("sent", true) }
            }
            else -> error("Unknown voice command")
        }
    }
    private fun requireSession(params: JsonObject): Session {
        val current = session ?: error("No active call"); require(current.id == params.get("callId").asString) { "Stale call id" }; return current
    }
    private fun isEmergencyDialNumber(tm: TelephonyManager?, number: String): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tm?.isEmergencyNumber(number) == true
        } else {
            @Suppress("DEPRECATION")
            PhoneNumberUtils.isEmergencyNumber(number)
        }

    private fun newOutgoing(number: String, mode: String, sim: Int?): Session {
        check(
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        ) { "Grant phone permissions" }
        val alreadyInCall = try {
            telecom.isInCall
        } catch (se: SecurityException) {
            throw IllegalStateException("Grant phone permissions", se)
        }
        check(session == null && !alreadyInCall) { "Phone already has a call" }
        require(number.matches(Regex("\\+[1-9][0-9]{6,14}"))) { "Use an international phone number" }
        val tm = context.getSystemService(TelephonyManager::class.java)
        require(!isEmergencyDialNumber(tm, number)) { "Emergency calls cannot be routed remotely" }
        val selected = sim ?: if (prefs.contains("sip")) JsonParser.parseString(prefs.getString("sip", "{}")).asJsonObject.get("simNumber")?.asInt else null
        val accounts = try {
            telecom.callCapablePhoneAccounts
        } catch (se: SecurityException) {
            throw IllegalStateException("Grant phone permissions", se)
        }
        val handle = if (selected == null) {
            try {
                telecom.getDefaultOutgoingPhoneAccount(PhoneAccount.SCHEME_TEL) ?: accounts.singleOrNull()
            } catch (se: SecurityException) {
                throw IllegalStateException("Grant phone permissions", se)
            }
        } else {
            val manager = context.getSystemService(SubscriptionManager::class.java)
            val activeSubs = try {
                manager?.activeSubscriptionInfoList
            } catch (se: SecurityException) {
                throw IllegalStateException("Grant phone permissions", se)
            }
            accounts.firstOrNull { account ->
                val subscription = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val scopedTm = tm?.createForPhoneAccountHandle(account)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        scopedTm?.subscriptionId
                    } else {
                        account.id?.toIntOrNull()
                    }
                } else {
                    account.id?.toIntOrNull()
                }
                subscription != null &&
                    activeSubs?.any { it.subscriptionId == subscription && it.simSlotIndex == selected - 1 } == true
            }
        }
        check(handle != null) { "Select an available SIM; the default phone account is ambiguous" }
        val current = Session(direction = "outgoing", number = number, mode = mode); session = current
        try {
            telecom.placeCall(Uri.fromParts("tel", number, null), Bundle().apply { putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle) })
            emit(current, "dialing"); timeout(current); return current
        } catch (e: SecurityException) {
            session = null; throw IllegalStateException("Grant phone permissions", e)
        } catch (e: Exception) {
            session = null; throw e
        }
    }
    fun attached(service: GatewayInCallService, call: Call) = onMain {
        this.service = service
        val incoming = if (Build.VERSION.SDK_INT >= 29) call.details.callDirection == Call.Details.DIRECTION_INCOMING else call.state == Call.STATE_RINGING
        var current = session
        if (current?.cell != null && current.cell !== call) { if (enabled() && granted) call.reject(false, null); return@onMain }
        if (pendingCancelTracker.interceptOnAttach(hasActiveSession = current != null, incoming = incoming) {
                try { call.disconnect() } catch (_: Exception) {}
            }
        ) {
            return@onMain
        }
        if (current == null) {
            current = Session(direction = if (incoming) "incoming" else "outgoing", number = call.details.handle?.schemeSpecificPart ?: "unknown", mode = "raw", cell = call, owned = incoming && enabled() && granted)
            session = current
            if (incoming) {
                emit(current, "ringing"); timeout(current)
                if (enabled() && granted && sip?.registered == true && localReady()) {
                    current.mode = "sip"; originateSip(current)
                }
            }
        } else current.cell = call
        val owned = current
        call.registerCallback(object : Call.Callback() {
            override fun onStateChanged(call: Call, state: Int) { if (session === owned) stateChanged(owned, state) }
            override fun onDetailsChanged(call: Call, details: Call.Details) { if (session === owned) stateChanged(owned, call.state) }
        }, main)
        stateChanged(owned, call.state)
    }
    fun removed(call: Call) = onMain { if (session?.cell === call) end(null) }
    fun serviceGone() = onMain { service = null; end("Android call service disconnected") }
    private fun stateChanged(current: Session, state: Int) {
        if (state == Call.STATE_DISCONNECTED) { end(null); return }
        if (state == Call.STATE_ACTIVE && current.connectedAtMs == 0L) {
            current.connectedAtMs = System.currentTimeMillis()
        }
        if (state == Call.STATE_HOLDING) {
            current.state = "holding"
            notifyUi()
            return
        }
        if (state != Call.STATE_ACTIVE) {
            notifyUi()
            return
        }
        if (!current.owned) { current.state = "active"; notifyUi(); return }
        if (!enabled() || !granted) { notifyUi(); return }
        if (current.mode == "sip") {
            if (current.sipCall == null) prepareSipAudio(current) { originateSip(current) }
            else if (current.sipCall!!.direction == SipCall.Direction.INBOUND && current.sipCall!!.state != SipCall.State.ANSWERED) {
                prepareSipAudio(current) { current.sipCall!!.accept(current.rtp!!.localPort); startMedia(current) }
            } else startMedia(current)
        } else startMedia(current)
        notifyUi()
    }
    private fun createMedia(current: Session): CallMedia {
        val audio = broker.get() ?: error("Privileged audio broker stopped")
        // Save Telecom mute before early preparation changes the physical mic.
        current.previousMuted = service?.callAudioState?.isMuted
        return CallMedia(audio) { reason -> main.post { if (session === current) end(reason) } }
            .also { current.media = it }
    }
    private fun prepareSipAudio(current: Session, ready: () -> Unit) {
        if (mediaStarting) return
        if (current.media != null) { ready(); return }
        val media = try { createMedia(current) } catch (e: Exception) { end(e.message); return }
        mediaStarting = true
        io.execute {
            try {
                media.prepareSipAudio()
                main.post {
                    if (session === current) {
                        mediaStarting = false
                        if (current.cell?.state == Call.STATE_ACTIVE && enabled() && granted) ready()
                    }
                }
            } catch (e: Exception) {
                media.close()
                main.post { if (session === current) { current.media = null; end(e.message ?: "Audio failed") } }
            }
        }
    }
    private fun originateSip(current: Session) {
        try {
            val client = sip ?: error("SIP unavailable"); check(client.registered) { "SIP not registered" }
            val config = JsonParser.parseString(prefs.getString("sip", "{}")).asJsonObject
            val target = current.sipTarget ?: config.get("inboundNumber").asString
            require(target.matches(Regex("[a-zA-Z0-9+_.-]+"))) { "Invalid SIP target" }
            current.rtp = DatagramSocket(0)
            val call = client.makeCall(target, current.rtp!!.localPort, current.number.takeIf { it.matches(Regex("\\+?[0-9]+")) })
            current.sipCall = call; listen(current, call)
        } catch (e: Exception) { end(e.message) }
    }
    private fun listen(current: Session, call: SipCall) {
        call.listener = object : SipCall.Listener {
            override fun onCallAnswered(call: SipCall) { main.post {
                if (session !== current) return@post
                if (!call.srtpActive) { end("PBX declined required SRTP"); return@post }
                if (current.cell?.state == Call.STATE_RINGING) current.cell!!.answer(VideoProfile.STATE_AUDIO_ONLY)
                else startMedia(current)
            } }
            override fun onRtpReady(call: SipCall, remoteRtpAddr: String, remoteRtpPort: Int, payloadType: Int) { main.post { if (session === current) startMedia(current) } }
            override fun onCallTerminated(call: SipCall) { main.post { if (session === current) end(null) } }
            override fun onDtmf(call: SipCall, digit: Char, durationMs: Int) { main.post { if (session === current) digit(current, digit, durationMs) } }
        }
        if (call.state == SipCall.State.ANSWERED) call.listener!!.onCallAnswered(call)
    }
    private fun startMedia(current: Session) {
        if (session !== current || current.cell?.state != Call.STATE_ACTIVE || current.mediaActive || mediaStarting) return
        if (current.mode == "sip" && current.sipCall?.state != SipCall.State.ANSWERED) return
        mediaStarting = true
        val start = Runnable { main.post {
            if (session !== current || !enabled() || !granted) return@post
            val media = try { current.media ?: createMedia(current) } catch (e: Exception) { end(e.message); return@post }
            io.execute {
                try {
                    if (current.mode == "raw") media.startRaw(requireNotNull(host), current.id)
                    else media.startSip(requireNotNull(current.sipCall), requireNotNull(current.rtp)) { digit, duration -> main.post { if (session === current) digit(current, digit, duration) } }
                    main.post {
                        if (session === current) {
                            mediaStarting = false
                            current.mediaActive = true
                            if (current.mode != "raw") emit(current, "active")
                        }
                    }
                } catch (e: Exception) {
                    media.close(); main.post {
                        if (session === current) { mediaStarting = false; current.media = null; end(e.message ?: "Audio failed") }
                    }
                }
            }
        } }
        // The server authorizes raw streams only after it durably stores the active event.
        if (current.mode == "raw") emit(current, "active", start) else start.run()
    }
    private fun digit(current: Session, digit: Char, duration: Int) {
        if (current.cell?.state != Call.STATE_ACTIVE || digit !in "0123456789*#ABCD") return
        current.cell!!.playDtmfTone(digit)
        main.postDelayed({ if (session === current) current.cell?.stopDtmfTone() }, duration.coerceIn(80, 3000).toLong())
    }
    private fun timeout(current: Session) { main.postDelayed({ if (session === current && current.owned && !current.mediaActive) end("Call setup timed out") }, 60000) }
    private fun emit(current: Session, state: String, acknowledged: Runnable? = null) {
        current.state = state
        if (!current.owned || !granted) return
        val data = JsonObject().apply { addProperty("callId", current.id); addProperty("state", state); addProperty("direction", current.direction); addProperty("number", current.number); addProperty("mode", current.mode) }
        host?.event("voice.call", data, acknowledged)
    }
    private fun end(reason: String?) {
        val current = session ?: return
        if (!current.owned && reason != null) return
        pendingCancelTracker.recordIfUnattachedOwnedOutgoing(
            owned = current.owned,
            direction = current.direction,
            hasAttachedCall = current.cell != null,
        )
        session = null; mediaStarting = false
        current.sipCall?.listener = null
        if (current.sipCall?.direction == SipCall.Direction.INBOUND && current.sipCall?.state != SipCall.State.ANSWERED) current.sipCall?.reject(480, "Cellular call ended") else current.sipCall?.hangup()
        current.cell?.let { if (it.state == Call.STATE_RINGING) it.reject(false, null) else if (it.state != Call.STATE_DISCONNECTED) it.disconnect() }
        // The Telecom UI can restore mute even if the shell broker died abruptly.
        current.previousMuted?.let { try { service?.setMuted(it) } catch (_: Exception) {} }
        current.rtp?.close(); val media = current.media; if (media != null) io.execute { media.close() }
        emit(current, if (reason == null) "ended" else "failed"); if (reason != null) status = reason
        notifyUi()
    }
    /**
     * Human answered locally on the handset: detach any gateway SIP/raw ownership so the
     * user gets normal handset audio instead of the gateway taking over the microphone.
     */
    fun localAnswer() = onMain {
        val current = session ?: return@onMain
        if (current.owned) {
            val sipLeg = current.sipCall
            current.sipCall = null
            sipLeg?.listener = null
            try { sipLeg?.hangup() } catch (_: Exception) {}
            try { current.rtp?.close() } catch (_: Exception) {}
            current.rtp = null
            emit(current, "ended")
            current.owned = false
            current.mode = "local"
        }
        current.cell?.answer(VideoProfile.STATE_AUDIO_ONLY)
        notifyUi()
    }
    fun localHangup() = onMain { end(null) }
    fun localSetMuted(muted: Boolean) = onMain {
        try { service?.setMuted(muted) } catch (_: Exception) {}
        notifyUi()
    }
    fun localSetAudioRoute(route: Int) = onMain {
        try { service?.setAudioRoute(route) } catch (_: Exception) {}
        notifyUi()
    }
    fun localToggleHold() = onMain {
        val cell = session?.cell ?: return@onMain
        try {
            if (cell.state == Call.STATE_HOLDING) cell.unhold()
            else if (cell.state == Call.STATE_ACTIVE) cell.hold()
        } catch (_: Exception) {}
        notifyUi()
    }
    fun localPlayDtmf(ch: Char) = onMain {
        val current = session ?: return@onMain
        digit(current, ch, 160)
    }
    fun callLabel(): String = onMain { session?.let { "${it.number}\n${it.state}" } ?: "No active call" }
    fun stop() = onMain {
        running = false; granted = false; main.removeCallbacks(healthLoop); end("Gateway stopped"); stopSip(); broker.close(); shizukuGuide.update(null)
        if (networkCallbackRegistered) {
            try { context.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(networkReturned) } catch (_: Exception) {}
            networkCallbackRegistered = false
        }
        PrivilegedRuntime.get(context).removeListener(privilegedChanged)
        Shizuku.removeBinderReceivedListener(bindReceived); Shizuku.removeBinderDeadListener(bindDied); Shizuku.removeRequestPermissionResultListener(permission)
    }
}

/**
 * Tracks gateway-initiated outgoing calls canceled via `end(...)` before Android Telecom
 * asynchronously binds `GatewayInCallService.onCallAdded` -> `VoiceEngine.attached(...)`, so the
 * late-attaching Telecom `Call` is immediately disconnected while genuine manual outgoing calls
 * placed in the phone UI remain untouched.
 */
internal class PreAttachOutgoingCancelTracker(
    private val ttlMs: Long = 15_000L,
    private val clockMs: () -> Long = defaultMonotonicClockMs(),
) {
    private val pendingCanceledOutgoingDeadlines = ArrayDeque<Long>()

    fun recordIfUnattachedOwnedOutgoing(owned: Boolean, direction: String, hasAttachedCall: Boolean) {
        val nowMs = clockMs()
        pruneExpired(nowMs)
        if (owned && direction == "outgoing" && !hasAttachedCall) {
            pendingCanceledOutgoingDeadlines.addLast(nowMs + ttlMs)
        }
    }

    fun interceptOnAttach(
        hasActiveSession: Boolean,
        incoming: Boolean,
        disconnectCall: () -> Unit,
    ): Boolean {
        val nowMs = clockMs()
        pruneExpired(nowMs)
        if (!hasActiveSession && !incoming && pendingCanceledOutgoingDeadlines.isNotEmpty()) {
            pendingCanceledOutgoingDeadlines.removeFirst()
            disconnectCall()
            return true
        }
        return false
    }

    fun pendingCount(): Int {
        pruneExpired(clockMs())
        return pendingCanceledOutgoingDeadlines.size
    }

    private fun pruneExpired(nowMs: Long) {
        while (pendingCanceledOutgoingDeadlines.isNotEmpty() &&
            nowMs >= pendingCanceledOutgoingDeadlines.first()
        ) {
            pendingCanceledOutgoingDeadlines.removeFirst()
        }
    }

    companion object {
        fun defaultMonotonicClockMs(): () -> Long {
            val originNs = System.nanoTime()
            return { (System.nanoTime() - originNs) / 1_000_000L }
        }
    }
}
