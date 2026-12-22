package vn.nguyenban.nbwebmap.rtc

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import vn.nguyenban.nbwebmap.model.ICEEntry
import vn.nguyenban.nbwebmap.model.SignalState
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class LivePeer(
    context: Context,
    server: String,
    roomID: String,
    private val credential: String,
    val publisher: Boolean,
    viewerName: String = "",
    val slot: Int? = null,
    private val fps: Int = 15,
    private val maxBitrate: Int = 450_000,
    private val forceRelay: Boolean = false
) {
    companion object {
        private val initLock = Any()
        @Volatile
        private var eglBaseInstance: EglBase? = null
        @Volatile
        private var factoryInstance: PeerConnectionFactory? = null

        private val sourceLock = Any()
        private var sharedSource: VideoSource? = null
        private var lastTimestampNs: Long = 0L

        val httpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build()
        }

        val longHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(25, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(25, TimeUnit.SECONDS)
                .callTimeout(70, TimeUnit.SECONDS)
                .build()
        }

        fun getEglBase(): EglBase {
            eglBaseInstance?.let { return it }
            synchronized(initLock) {
                return eglBaseInstance ?: EglBase.create().also { eglBaseInstance = it }
            }
        }

        fun getFactory(context: Context): PeerConnectionFactory {
            factoryInstance?.let { return it }
            synchronized(initLock) {
                factoryInstance?.let { return it }
                val appCtx = context.applicationContext
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(appCtx)
                        .createInitializationOptions()
                )
                val egl = getEglBase()
                val encoder = DefaultVideoEncoderFactory(egl.eglBaseContext, true, true)
                val decoder = DefaultVideoDecoderFactory(egl.eglBaseContext)
                return PeerConnectionFactory.builder()
                    .setVideoEncoderFactory(encoder)
                    .setVideoDecoderFactory(decoder)
                    .createPeerConnectionFactory()
                    .also { factoryInstance = it }
            }
        }

        fun pushFrame(buffer: VideoFrame.Buffer, rotation: Int, timeNs: Long) {
            val (src, safeNs) = synchronized(sourceLock) {
                val s = sharedSource
                if (s == null) {
                    null to 0L
                } else {
                    val nextNs = maxOf(timeNs, lastTimestampNs + 1_000_000L)
                    lastTimestampNs = nextNs
                    s to nextNs
                }
            }
            if (src == null) {
                buffer.release()
                return
            }
            val frame = VideoFrame(buffer, rotation, safeNs)
            src.capturerObserver.onFrameCaptured(frame)
            frame.release()
        }

        fun resetSharedSource() {
            synchronized(sourceLock) {
                sharedSource?.dispose()
                sharedSource = null
                lastTimestampNs = 0L
            }
        }

        fun reorderSDPCodecs(sdp: String, preferVP8: Boolean): String {
            val lines = sdp.split(Regex("\\r?\\n"))
            val codecs = HashMap<String, String>()
            val apt = HashMap<String, String>()
            for (line in lines) {
                val trimmed = line.trim()
                if (trimmed.startsWith("a=rtpmap:")) {
                    val rest = trimmed.removePrefix("a=rtpmap:")
                    val sp = rest.indexOf(' ')
                    if (sp > 0) {
                        val pt = rest.substring(0, sp)
                        val name = rest.substring(sp + 1).substringBefore('/').uppercase()
                        codecs[pt] = name
                    }
                } else if (trimmed.startsWith("a=fmtp:")) {
                    val rest = trimmed.removePrefix("a=fmtp:")
                    val sp = rest.indexOf(' ')
                    if (sp > 0) {
                        val rtxPT = rest.substring(0, sp)
                        for (param in rest.substring(sp + 1).split(';')) {
                            val kv = param.trim().split('=')
                            if (kv.size == 2 && kv[0] == "apt") {
                                apt[rtxPT] = kv[1]
                            }
                        }
                    }
                }
            }
            val targetNames = if (preferVP8) setOf("VP8", "VP9") else setOf("H264")
            val targetPTs = HashSet<String>()
            for ((pt, name) in codecs) {
                if (name in targetNames) {
                    targetPTs.add(pt)
                    for ((rtxPT, basePT) in apt) {
                        if (basePT == pt) targetPTs.add(rtxPT)
                    }
                }
            }
            if (targetPTs.isEmpty()) return sdp
            val out = ArrayList<String>(lines.size)
            for (raw in lines) {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) continue
                if (trimmed.startsWith("m=video ")) {
                    val parts = trimmed.split(' ')
                    if (parts.size > 3) {
                        val header = parts.subList(0, 3)
                        val pts = parts.subList(3, parts.size)
                        val preferred = pts.filter { it in targetPTs }
                        val rest = pts.filter { it !in targetPTs }
                        out.add((header + preferred + rest).joinToString(" "))
                        continue
                    }
                }
                out.add(trimmed)
            }
            return out.joinToString("\r\n") + "\r\n"
        }
    }

    private val appContext = context.applicationContext
    private val slotValue = slot ?: 0
    private val endpoint: String = buildString {
        append(server.trimEnd('/'))
        append("/api/rooms/").append(roomID).append("/rtc")
        if (slot != null) append("?slot=").append(slot)
    }
    private val wsEndpoint: String = buildString {
        val base = server.trimEnd('/')
        val wsBase = when {
            base.startsWith("https://") -> "wss://" + base.removePrefix("https://")
            base.startsWith("http://") -> "ws://" + base.removePrefix("http://")
            else -> base
        }
        append(wsBase).append("/ws/rooms/").append(roomID).append("?role=rtc")
        if (slot != null) append("&slot=").append(slot)
    }

    var onStatus: ((String) -> Unit)? = null
    var onTrack: ((VideoTrack) -> Unit)? = null
    var onEnded: (() -> Unit)? = null
    var onStats: ((String) -> Unit)? = null

    @Volatile
    var hasActiveViewer: Boolean = false
        private set

    @Volatile
    var viewerName: String = viewerName.trim()
        private set

    private val queue = Executors.newSingleThreadScheduledExecutor()
    private var timerFuture: ScheduledFuture<*>? = null
    private var stopped = false
    private var epoch = -1
    private var lastState: SignalState? = null
    private var remoteReady = false
    private var negotiating = false
    private var candidateIndex = 0
    private var pollBusy = false
    private var initialOperation: String? = null
    private var signalSuccessMs = System.currentTimeMillis()
    private var stateStartedMs = System.currentTimeMillis()
    private var lastResetMs = 0L
    private var lastStatsMs = 0L
    private var lastPollMs = 0L
    private var badSinceMs = 0L
    private var relayAvailable = false

    private var pc: PeerConnection? = null
    private var track: VideoTrack? = null
    private var sender: RtpSender? = null

    private var ws: WebSocket? = null
    private var wsConnected = false
    private var lastWsPingMs = 0L
    private var lastWsAttemptMs = 0L

    private val operations = ArrayDeque<JSONObject>()
    private var posting = false

    fun start() {
        queue.execute {
            if (stopped || timerFuture != null) return@execute
            initialOperation = if (publisher) "reset" else "join"
            connectWebSocket()
            timerFuture = queue.scheduleAtFixedRate({ tick() }, 400L, 1000L, TimeUnit.MILLISECONDS)
        }
    }

    fun rename(newName: String) {
        val trimmed = newName.trim().take(20)
        if (trimmed.isEmpty()) return
        queue.execute {
            if (stopped) return@execute
            viewerName = trimmed
            send(JSONObject().apply {
                put("op", "rename")
                put("name", trimmed)
            })
        }
    }

    fun stop() {
        queue.execute { shutdown() }
    }

    private fun shutdown() {
        if (stopped) return
        stopped = true
        hasActiveViewer = false
        timerFuture?.cancel(false)
        timerFuture = null
        wsConnected = false
        ws?.close(1000, null)
        ws = null
        closePeer()
        operations.clear()
        queue.shutdown()
    }

    private fun closePeer() {
        try {
            pc?.dispose()
        } catch (_: Throwable) {}
        pc = null
        track = null
        sender = null
    }

    private fun report(text: String) {
        onStatus?.invoke(text)
    }

    private fun connectWebSocket() {
        if (stopped || ws != null) return
        lastWsAttemptMs = System.currentTimeMillis()
        val req = Request.Builder()
            .url(wsEndpoint)
            .header("Authorization", "Bearer $credential")
            .build()
        var currentSocket: WebSocket? = null
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                queue.execute {
                    if (stopped || ws !== webSocket) return@execute
                    wsConnected = true
                    lastWsPingMs = System.currentTimeMillis()
                    initialOperation?.let { op ->
                        val payload = JSONObject().put("op", op)
                        if (op == "join" && viewerName.isNotEmpty()) payload.put("name", viewerName)
                        webSocket.send(payload.toString())
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                queue.execute {
                    if (stopped || ws !== webSocket) return@execute
                    handleWebSocketText(text)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                queue.execute { dropWebSocket(webSocket) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                queue.execute { dropWebSocket(webSocket) }
            }
        }
        currentSocket = httpClient.newWebSocket(req, listener)
        ws = currentSocket
    }

    private fun dropWebSocket(socket: WebSocket?) {
        if (socket == null || ws !== socket) return
        ws = null
        wsConnected = false
        try { socket.cancel() } catch (_: Throwable) {}
    }

    private fun handleWebSocketText(text: String) {
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: return
        when (obj.optString("type")) {
            "pong" -> signalSuccessMs = System.currentTimeMillis()
            "closed" -> {
                report("Phòng đã đóng hoặc quyền kết nối hết hạn.")
                shutdown()
                onEnded?.invoke()
            }
            "error" -> {
                val status = obj.optInt("status", 400)
                if (status == 401 || status == 404) {
                    report("Phòng đã đóng hoặc quyền kết nối hết hạn.")
                    shutdown()
                    onEnded?.invoke()
                } else if (status == 409 && !publisher) {
                    initialOperation = "join"
                    ws?.let { sock ->
                        val d = JSONObject().put("op", "join")
                        if (viewerName.isNotEmpty()) d.put("name", viewerName)
                        sock.send(d.toString())
                    }
                }
            }
            "state" -> {
                val data = obj.optJSONObject("data") ?: return
                val state = runCatching { SignalState.fromJson(data) }.getOrNull() ?: return
                initialOperation = null
                signalSuccessMs = System.currentTimeMillis()
                relayAvailable = state.relayAvailable
                hasActiveViewer = state.viewer
                apply(state)
            }
        }
    }

    private fun checkICEHealth() {
        val now = System.currentTimeMillis()
        val peer = pc ?: return
        val iceState = peer.iceConnectionState()
        if (publisher && hasActiveViewer) {
            val isFailed = iceState == PeerConnection.IceConnectionState.FAILED
            val isDisconnected = iceState == PeerConnection.IceConnectionState.DISCONNECTED
            val waitingTooLong =
                iceState != PeerConnection.IceConnectionState.CONNECTED &&
                iceState != PeerConnection.IceConnectionState.COMPLETED &&
                now - stateStartedMs > 25_000L
            if (isFailed || isDisconnected || waitingTooLong) {
                if (badSinceMs == 0L) badSinceMs = now
                val badDuration = now - badSinceMs
                val shouldReset = (isFailed && badDuration > 6_000L) ||
                    (isDisconnected && badDuration > 14_000L) ||
                    (waitingTooLong && badDuration > 12_000L)
                if (shouldReset && now - lastResetMs > 18_000L) {
                    lastResetMs = now
                    badSinceMs = 0L
                    initialOperation = "reset"
                    if (wsConnected) {
                        ws?.send(JSONObject().put("op", "reset").toString())
                    }
                    report(if (relayAvailable) "Đang kết nối lại đường truyền…" else "Đang thử lại kết nối…")
                }
            } else if (iceState == PeerConnection.IceConnectionState.CONNECTED ||
                iceState == PeerConnection.IceConnectionState.COMPLETED
            ) {
                badSinceMs = 0L
            }
        } else if (!publisher) {
            if (iceState == PeerConnection.IceConnectionState.FAILED) {
                if (badSinceMs == 0L) badSinceMs = now
                if (now - badSinceMs > 8_000L && now - lastResetMs > 15_000L) {
                    lastResetMs = now
                    badSinceMs = 0L
                    initialOperation = "join"
                    if (wsConnected) {
                        val d = JSONObject().put("op", "join")
                        if (viewerName.isNotEmpty()) d.put("name", viewerName)
                        ws?.send(d.toString())
                    }
                    report("Đang kết nối lại luồng video...")
                }
            } else if (iceState == PeerConnection.IceConnectionState.CONNECTED ||
                iceState == PeerConnection.IceConnectionState.COMPLETED
            ) {
                badSinceMs = 0L
            }
        }
    }

    private fun tick() {
        if (stopped) return
        val now = System.currentTimeMillis()
        if (!publisher && now - lastStatsMs > 3000L) {
            lastStatsMs = now
            readStats()
        }
        checkICEHealth()

        if (wsConnected && ws != null) {
            val op = initialOperation
            if (op != null) {
                val d = JSONObject().put("op", op)
                if (op == "join" && viewerName.isNotEmpty()) d.put("name", viewerName)
                ws?.send(d.toString())
            } else if (now - lastWsPingMs >= 10_000L) {
                lastWsPingMs = now
                ws?.send(JSONObject().put("op", "ping").toString())
            }
            if (now - signalSuccessMs > 38_000L) {
                dropWebSocket(ws)
            }
            return
        }

        if (ws == null && now - lastWsAttemptMs >= 8000L) {
            connectWebSocket()
        }

        val ice = pc?.iceConnectionState()
        val peerConnected = ice == PeerConnection.IceConnectionState.CONNECTED ||
            ice == PeerConnection.IceConnectionState.COMPLETED
        if (!peerConnected && now - signalSuccessMs > 20_000L) {
            report("Đang kết nối lại máy chủ...")
            initialOperation = if (publisher) "reset" else "join"
        }

        flushOperations()
        if (pollBusy) return

        val desiredInterval = if (initialOperation != null || (hasActiveViewer && !peerConnected)) 1000L else 3000L
        if (now - lastPollMs < desiredInterval) return
        lastPollMs = now
        pollBusy = true

        val op = initialOperation
        val payload = if (op != null) {
            JSONObject().put("op", op).apply {
                if (op == "join" && viewerName.isNotEmpty()) put("name", viewerName)
            }
        } else null

        request(payload) { code, body ->
            pollBusy = false
            if (code == 401 || code == 404) {
                report("Phòng đã đóng hoặc quyền kết nối hết hạn.")
                shutdown()
                onEnded?.invoke()
                return@request
            }
            val obj = if (code == 200 && body != null) runCatching { JSONObject(body) }.getOrNull() else null
            val state = obj?.let { runCatching { SignalState.fromJson(it) }.getOrNull() }
            if (state == null) {
                if (code == 409 && !publisher) {
                    initialOperation = "join"
                    report("Phòng đang có người xem, hoặc đang ghép nối lại.")
                } else {
                    report("Đang nối lại máy chủ…")
                }
                return@request
            }
            initialOperation = null
            signalSuccessMs = System.currentTimeMillis()
            relayAvailable = state.relayAvailable
            hasActiveViewer = state.viewer
            apply(state)
        }
    }

    private fun request(payload: JSONObject?, completion: (Int, String?) -> Unit) {
        val builder = Request.Builder()
            .url(endpoint)
            .header("Authorization", "Bearer $credential")
        if (payload != null) {
            builder.post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
        } else {
            builder.get()
        }
        httpClient.newCall(builder.build()).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                queue.execute { if (!stopped) completion(0, null) }
            }

            override fun onResponse(call: okhttp3.Call, response: Response) {
                val code = response.code
                val text = response.body?.string()
                response.close()
                queue.execute { if (!stopped) completion(code, text) }
            }
        })
    }

    private fun send(payload: JSONObject) {
        if (wsConnected) {
            val sock = ws
            if (sock != null && sock.send(payload.toString())) return
        }
        if (operations.size >= 100) {
            report("Quá nhiều tín hiệu; hãy kết nối lại.")
            return
        }
        operations.addLast(payload)
        flushOperations()
    }

    private fun flushOperations() {
        if (posting || operations.isEmpty() || stopped) return
        posting = true
        val first = operations.first()
        request(first) { code, _ ->
            posting = false
            if (first.has("epoch") && first.optInt("epoch") != epoch) {
                flushOperations()
                return@request
            }
            if (code == 200 || code == 409 || code == 400 || code == 403 || code == 429) {
                if (operations.isNotEmpty()) operations.removeFirst()
                if (code != 200) report("Đang đồng bộ phiên (HTTP $code)")
            }
            if (code == 401 || code == 404) {
                shutdown()
                onEnded?.invoke()
                return@request
            }
            if (code == 200) flushOperations()
        }
    }

    private fun drainCandidates(state: SignalState, peer: PeerConnection) {
        if (!remoteReady || state.epoch != epoch) return
        while (candidateIndex < state.candidates.size) {
            val c = state.candidates[candidateIndex++]
            peer.addIceCandidate(IceCandidate(c.sdpMid ?: "", c.sdpMLineIndex, c.sdp))
        }
    }

    private fun apply(state: SignalState) {
        if (state.epoch != epoch) {
            closePeer()
            epoch = state.epoch
            lastState = null
            remoteReady = false
            negotiating = false
            candidateIndex = 0
            operations.clear()
            stateStartedMs = System.currentTimeMillis()
            if (state.viewer) buildPeer(state.iceServers)
        } else if (state.viewer && pc == null) {
            buildPeer(state.iceServers)
        }
        lastState = state
        if (!state.viewer) {
            report("Đã ghép nối • Chờ người xem mở link")
            return
        }
        val peer = pc ?: return
        if (publisher) {
            if (state.offer == null && !negotiating) {
                val local = peer.localDescription?.description
                if (local != null) {
                    send(JSONObject().apply {
                        put("op", "offer")
                        put("epoch", epoch)
                        put("sdp", reorderSDPCodecs(local, preferVP8 = true))
                    })
                } else {
                    makeLocalDescription(offer = true, peer = peer)
                }
            }
            if (state.answer != null && !remoteReady && !negotiating) {
                setRemote(state.answer, SessionDescription.Type.ANSWER, peer)
            }
        } else if (state.offer != null && !remoteReady && !negotiating) {
            setRemote(reorderSDPCodecs(state.offer, preferVP8 = true), SessionDescription.Type.OFFER, peer)
        }
        drainCandidates(state, peer)
    }

    private fun buildPeer(entries: List<ICEEntry>) {
        val rtcServers = entries.map { e ->
            PeerConnection.IceServer.builder(e.urls).apply {
                if (!e.username.isNullOrEmpty()) setUsername(e.username)
                if (!e.credential.isNullOrEmpty()) setPassword(e.credential)
            }.createIceServer()
        }
        val config = PeerConnection.RTCConfiguration(rtcServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            iceTransportsType = if (forceRelay) PeerConnection.IceTransportsType.RELAY else PeerConnection.IceTransportsType.ALL
        }
        val factory = getFactory(appContext)
        val created = factory.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                queue.execute {
                    val peer = pc ?: return@execute
                    if (stopped) return@execute
                    when (newState) {
                        PeerConnection.IceConnectionState.CONNECTED,
                        PeerConnection.IceConnectionState.COMPLETED -> {
                            report("Video trực tiếp đã kết nối")
                            badSinceMs = 0L
                            signalSuccessMs = System.currentTimeMillis()
                        }
                        PeerConnection.IceConnectionState.FAILED ->
                            report(if (relayAvailable) "Mất kết nối, đang khôi phục…" else "Không xuyên được mạng. Cần TURN hoặc đổi mạng.")
                        PeerConnection.IceConnectionState.DISCONNECTED ->
                            report("Đường truyền gián đoạn, đang khôi phục…")
                        else -> {}
                    }
                    // Keep compiler happy if needed
                    peer.iceConnectionState()
                }
            }
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidate(candidate: IceCandidate?) {
                candidate ?: return
                queue.execute {
                    if (pc == null || stopped) return@execute
                    send(JSONObject().apply {
                        put("op", "candidate")
                        put("epoch", epoch)
                        put("candidate", JSONObject().apply {
                            put("sdp", candidate.sdp)
                            put("sdpMLineIndex", candidate.sdpMLineIndex)
                            put("sdpMid", candidate.sdpMid ?: JSONObject.NULL)
                        })
                    })
                }
            }
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(dc: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
                val vt = receiver?.track() as? VideoTrack ?: return
                onTrack?.invoke(vt)
            }
            override fun onTrack(transceiver: RtpTransceiver?) {
                val vt = transceiver?.receiver?.track() as? VideoTrack ?: return
                onTrack?.invoke(vt)
            }
        })
        if (created == null) {
            report("Không tạo được WebRTC.")
            return
        }
        pc = created
        if (publisher) {
            val src = synchronized(sourceLock) {
                // Real-time video pacer (isScreencast=false) avoids freezing FPS during keyframe bursts
                sharedSource ?: factory.createVideoSource(false).also { sharedSource = it }
            }
            val video = factory.createVideoTrack("nb-map-video-$slotValue", src)
            track = video
            sender = created.addTrack(video, listOf("nb-map"))
            tuneSender()
        }
        report("Đang kết nối video trực tiếp…")
    }

    private fun tuneSender() {
        val s = sender ?: return
        val params = s.parameters
        for (enc in params.encodings) {
            enc.maxBitrateBps = maxBitrate
            enc.maxFramerate = fps
        }
        s.parameters = params
    }

    private fun makeLocalDescription(offer: Boolean, peer: PeerConnection) {
        negotiating = true
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", if (publisher) "false" else "true"))
        }
        val observer = object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription) {
                queue.execute {
                    if (pc !== peer || stopped) return@execute
                    peer.setLocalDescription(object : SdpObserver {
                        override fun onCreateSuccess(p0: SessionDescription?) {}
                        override fun onSetSuccess() {
                            queue.execute {
                                if (pc !== peer || stopped) return@execute
                                negotiating = false
                                tuneSender()
                                val finalSDP = if (publisher && offer) reorderSDPCodecs(sdp.description, preferVP8 = true) else sdp.description
                                send(JSONObject().apply {
                                    put("op", if (offer) "offer" else "answer")
                                    put("epoch", epoch)
                                    put("sdp", finalSDP)
                                })
                            }
                        }
                        override fun onCreateFailure(err: String?) {}
                        override fun onSetFailure(err: String?) {
                            queue.execute {
                                if (pc !== peer || stopped) return@execute
                                negotiating = false
                                report("Lỗi thiết lập video cục bộ.")
                            }
                        }
                    }, sdp)
                }
            }
            override fun onSetSuccess() {}
            override fun onCreateFailure(err: String?) {
                queue.execute {
                    if (pc !== peer || stopped) return@execute
                    negotiating = false
                    report("Không tạo được mô tả video.")
                }
            }
            override fun onSetFailure(err: String?) {}
        }
        if (offer) peer.createOffer(observer, constraints) else peer.createAnswer(observer, constraints)
    }

    private fun setRemote(sdp: String, type: SessionDescription.Type, peer: PeerConnection) {
        negotiating = true
        peer.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(p0: SessionDescription?) {}
            override fun onSetSuccess() {
                queue.execute {
                    if (pc !== peer || stopped) return@execute
                    negotiating = false
                    remoteReady = true
                    lastState?.let { drainCandidates(it, peer) }
                    if (!publisher) {
                        makeLocalDescription(offer = false, peer = peer)
                    }
                }
            }
            override fun onCreateFailure(err: String?) {}
            override fun onSetFailure(err: String?) {
                queue.execute {
                    if (pc !== peer || stopped) return@execute
                    negotiating = false
                    report("Lỗi thương lượng video từ máy bên kia.")
                }
            }
        }, SessionDescription(type, sdp))
    }

    private fun readStats() {
        val peer = pc ?: return
        peer.getStats { report ->
            queue.execute {
                if (pc !== peer || stopped) return@execute
                val values = report.statsMap.values
                val media = values.firstOrNull { s ->
                    s.type == (if (publisher) "outbound-rtp" else "inbound-rtp") &&
                        (s.members["kind"] == "video" || s.members["mediaType"] == "video")
                }
                val fpsVal = (media?.members?.get("framesPerSecond") as? Number)?.toInt() ?: 0
                val pair = values.firstOrNull { s ->
                    s.type == "candidate-pair" &&
                        (s.members["nominated"] as? Boolean) == true &&
                        s.members["state"] == "succeeded"
                }
                val rtt = (pair?.members?.get("currentRoundTripTime") as? Number)?.toDouble()
                val localId = pair?.members?.get("localCandidateId") as? String
                val remoteId = pair?.members?.get("remoteCandidateId") as? String
                val relay = listOfNotNull(localId, remoteId).any { id ->
                    report.statsMap[id]?.members?.get("candidateType") == "relay"
                }
                val delay = if (rtt != null) "${(rtt * 1000).toInt()} ms RTT" else "RTT —"
                onStats?.invoke("$fpsVal fps • $delay • ${if (relay) "TURN" else "P2P"}")
            }
        }
    }
}
