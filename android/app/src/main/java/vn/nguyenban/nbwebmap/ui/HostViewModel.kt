package vn.nguyenban.nbwebmap.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import vn.nguyenban.nbwebmap.model.AppConstants
import vn.nguyenban.nbwebmap.model.BroadcastConfig
import vn.nguyenban.nbwebmap.model.Crop
import vn.nguyenban.nbwebmap.model.Room
import vn.nguyenban.nbwebmap.rtc.LivePeer

class HostViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx = app.applicationContext
    private val announcer = VoiceAnnouncer(ctx)

    var server by mutableStateOf(AppConstants.getServer(ctx))
    var password by mutableStateOf("")
    var crop by mutableStateOf(AppConstants.getCrop(ctx))
    var previewBitmap by mutableStateOf<Bitmap?>(null)
    var room by mutableStateOf<Room?>(null)
    var fps by mutableStateOf(15.0)
    var quality by mutableStateOf(0.7)
    var message by mutableStateOf("")
    var working by mutableStateOf(false)
    var status by mutableStateOf("Chưa phát")
    var isPublisherLive by mutableStateOf(false)
    var viewersCount by mutableStateOf(0)
    var maxViewers by mutableStateOf(6)
    var viewerNames by mutableStateOf<List<String>>(emptyList())

    private var announcedKeys = emptySet<String>()
    private var statusWs: WebSocket? = null
    @Volatile
    private var statusWsConnected = false
    private var lastWsAttemptMs = 0L
    private var statusFailures = 0

    init {
        val saved = AppConstants.readConfig(ctx)
        if (saved != null && saved.enabled) {
            room = saved.room
            server = saved.server
            crop = saved.crop
            fps = saved.fps.coerceIn(8.0, 15.0)
            quality = saved.quality
            connectStatusWS()
        }
        prewarmServer()
        viewModelScope.launch {
            while (isActive) {
                refreshStatus()
                delay(2000L)
            }
        }
    }

    private fun prewarmServer() {
        val base = server.trim().trimEnd('/').ifBlank { AppConstants.DEFAULT_SERVER }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder().url("$base/health").get().build()
                LivePeer.longHttpClient.newCall(req).execute().close()
            }
        }
    }

    fun resetCrop() {
        crop = Crop()
        saveLocal()
        message = "Đã đặt lại vị trí bản đồ chuẩn Liên Quân Mobile."
    }

    fun updateCrop(newCrop: Crop) {
        crop = newCrop
        saveLocal()
    }

    fun loadScreenshot(uri: Uri) {
        viewModelScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                runCatching {
                    ctx.contentResolver.openInputStream(uri)?.use { stream ->
                        BitmapFactory.decodeStream(stream)
                    }
                }.getOrNull()
            } ?: return@launch
            previewBitmap = bmp
            val aspect = if (bmp.height > 0) bmp.width.toDouble() / bmp.height.toDouble() else 2.165
            crop = Crop(
                x = 0.055,
                y = 0.002,
                width = 0.144,
                height = 0.311,
                referenceAspect = if (aspect > 1.2) aspect else 2.165,
                rotate180 = false,
                version = 3
            )
            saveLocal()
            message = "Đã nhận diện chuẩn vị trí bản đồ Liên Quân Mobile từ ảnh game!"
        }
    }

    fun createRoom() {
        if (working) return
        if (room != null) {
            message = "Đang có phòng mở. Bấm Dừng Phát trước khi tạo phòng mới."
            return
        }
        viewModelScope.launch {
            working = true
            message = ""
            val hintJob = launch {
                delay(2500L)
                if (working && room == null) {
                    message = "Đang đánh thức máy chủ, vui lòng chờ (tối đa 30-50s lần đầu)..."
                }
            }
            try {
                val base = server.trim().trimEnd('/').ifBlank { AppConstants.DEFAULT_SERVER }
                server = base
                AppConstants.saveServer(ctx, base)

                val deviceId = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) ?: "android-app"
                val payload = JSONObject().apply {
                    put("password", password)
                    put("deviceId", deviceId)
                    put("crop", crop.toJson())
                    put("fps", fps)
                    put("quality", quality)
                }
                val result = withContext(Dispatchers.IO) {
                    val req = Request.Builder()
                        .url("$base/api/rooms")
                        .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .header("Authorization", "Bearer ${AppConstants.DEFAULT_ADMIN_KEY}")
                        .header("X-Device-ID", deviceId)
                        .build()
                    LivePeer.longHttpClient.newCall(req).execute().use { resp ->
                        val body = resp.body?.string() ?: ""
                        resp.code to body
                    }
                }
                val (code, body) = result
                if (code == 401) {
                    message = "Khóa tạo phòng không chính xác hoặc đã hết hạn."
                    return@launch
                }
                if (code != 201) {
                    message = "Không tạo được phòng (mã lỗi $code)."
                    return@launch
                }
                val created = Room.fromJson(JSONObject(body))
                room = created
                saveLocal()
                message = ""
                connectStatusWS()
            } catch (t: Throwable) {
                val raw = t.localizedMessage ?: ""
                message = if (t is java.net.SocketTimeoutException || raw.contains("timeout", ignoreCase = true)) {
                    "Máy chủ đang khởi động chậm hoặc mạng yếu. Vui lòng bấm TẠO PHÒNG lại."
                } else {
                    "Lỗi kết nối máy chủ: ${raw.ifBlank { t.javaClass.simpleName }}"
                }
            } finally {
                hintJob.cancel()
                working = false
            }
        }
    }

    fun closeRoom() {
        val r = room ?: return
        if (working) return
        viewModelScope.launch {
            working = true
            disconnectStatusWS()
            AppConstants.readConfig(ctx)?.let {
                AppConstants.saveConfig(ctx, it.copy(enabled = false))
            }
            val code = withContext(Dispatchers.IO) {
                runCatching {
                    val req = Request.Builder()
                        .url("${server.trimEnd('/')}/api/rooms/${r.id}")
                        .delete()
                        .header("Authorization", "Bearer ${r.publishToken}")
                        .build()
                    LivePeer.httpClient.newCall(req).execute().use { it.code }
                }.getOrDefault(0)
            }
            room = null
            isPublisherLive = false
            viewersCount = 0
            viewerNames = emptyList()
            announcedKeys = emptySet()
            status = "Chưa phát"
            message = if (code == 204 || code == 404) {
                "Đã dừng phát và đóng phòng thành công."
            } else {
                "Đã đóng phòng cục bộ."
            }
            working = false
        }
    }

    private fun saveLocal() {
        AppConstants.saveCrop(ctx, crop)
        AppConstants.saveServer(ctx, server)
        room?.let { r ->
            AppConstants.saveConfig(ctx, BroadcastConfig(server, r, crop, fps, quality, enabled = true))
        }
    }

    private fun connectStatusWS() {
        val r = room ?: return
        if (statusWs != null) return
        lastWsAttemptMs = System.currentTimeMillis()
        val base = server.trimEnd('/')
        val wsBase = when {
            base.startsWith("https://") -> "wss://" + base.removePrefix("https://")
            base.startsWith("http://") -> "ws://" + base.removePrefix("http://")
            else -> base
        }
        val req = Request.Builder()
            .url("$wsBase/ws/rooms/${r.id}?role=status")
            .header("Authorization", "Bearer ${r.publishToken}")
            .build()
        statusWs = LivePeer.httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (statusWs === webSocket) statusWsConnected = true
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (statusWs !== webSocket) return
                val obj = runCatching { JSONObject(text) }.getOrNull() ?: return
                val type = obj.optString("type")
                viewModelScope.launch {
                    if (type == "status") {
                        obj.optJSONObject("data")?.let { applyStatus(it) }
                    } else if (type == "closed") {
                        isPublisherLive = false
                        viewersCount = 0
                        viewerNames = emptyList()
                        announcedKeys = emptySet()
                        status = "Phòng đã hết hạn • Bấm DỪNG PHÁT rồi tạo lại"
                        disconnectStatusWS()
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (statusWs === webSocket) {
                    statusWsConnected = false
                    statusWs = null
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (statusWs === webSocket) {
                    statusWsConnected = false
                    statusWs = null
                }
            }
        })
    }

    private fun disconnectStatusWS() {
        statusWsConnected = false
        statusWs?.close(1000, null)
        statusWs = null
    }

    private suspend fun refreshStatus() {
        val r = room
        if (r == null) {
            disconnectStatusWS()
            return
        }
        if (statusWs == null && System.currentTimeMillis() - lastWsAttemptMs >= 5000L) {
            connectStatusWS()
        }
        if (statusWsConnected) return

        val resp = withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder()
                    .url("${server.trimEnd('/')}/api/rooms/${r.id}/status")
                    .get()
                    .header("Authorization", "Bearer ${r.publishToken}")
                    .build()
                LivePeer.httpClient.newCall(req).execute().use { res ->
                    res.code to (res.body?.string() ?: "")
                }
            }.getOrNull()
        }
        if (resp == null) {
            statusFailures++
            if (statusFailures >= 3) {
                isPublisherLive = false
                status = "Đang kết nối lại máy chủ..."
            }
            return
        }
        val (code, body) = resp
        if (code == 404 || code == 401) {
            isPublisherLive = false
            viewersCount = 0
            viewerNames = emptyList()
            announcedKeys = emptySet()
            status = "Phòng đã hết hạn • Bấm DỪNG PHÁT rồi tạo lại"
            return
        }
        if (code == 200) {
            runCatching { JSONObject(body) }.getOrNull()?.let { applyStatus(it) }
        }
    }

    private fun applyStatus(v: JSONObject) {
        statusFailures = 0
        val viewers = v.optInt("viewers", 0)
        val live = v.optInt("liveViewers", 0)
        val pubOnline = v.optBoolean("publisherOnline", false)
        val maxV = v.optInt("maxViewers", 6)
        maxViewers = maxV
        viewersCount = viewers

        val arr = v.optJSONArray("viewerList")
        if (arr != null) {
            val keys = HashSet<String>()
            val names = ArrayList<String>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val name = item.optString("name", "")
                val slot = item.optInt("slot", -1)
                if (name.isNotEmpty()) {
                    names.add(name)
                    val key = "$slot:$name"
                    keys.add(key)
                    if (key !in announcedKeys) {
                        announcer.speakJoined(name)
                    }
                }
            }
            announcedKeys = keys
            viewerNames = names
        } else {
            viewerNames = emptyList()
            announcedKeys = emptySet()
        }

        isPublisherLive = pubOnline
        status = when {
            live > 0 -> "Đang phát trực tiếp • $live/$maxV người xem"
            pubOnline -> if (viewers > 0) "Đang truyền hình ảnh • $viewers/$maxV người xem" else "Đang phát sóng • Chờ người xem"
            else -> if (viewers > 0) "Chờ máy phát • Có $viewers/$maxV người xem" else "Chờ tín hiệu máy phát"
        }
    }

    override fun onCleared() {
        disconnectStatusWS()
        announcer.shutdown()
        super.onCleared()
    }
}
