package vn.nguyenban.nbwebmap.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.webrtc.VideoTrack
import vn.nguyenban.nbwebmap.model.AppConstants
import vn.nguyenban.nbwebmap.rtc.LivePeer

class ViewerViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx = app.applicationContext

    var viewerName by mutableStateOf(AppConstants.getViewerName(ctx))
    var message by mutableStateOf("Dán link hoặc ID phòng để xem.")
    var stats by mutableStateOf("Chưa có dữ liệu đường truyền")
    var connected by mutableStateOf(false)
    var hasFrame by mutableStateOf(false)
    var pipActive by mutableStateOf(false)
    var currentVideoTrack by mutableStateOf<VideoTrack?>(null)
        private set

    private var peer: LivePeer? = null
    private var leaveURL: String? = null
    private var accessToken: String = ""
    private var attemptId: Long = 0L

    fun connect(link: String, password: String, name: String, forceRelay: Boolean = false) {
        stop()
        val myAttempt = ++attemptId

        val trimmedName = name.trim().ifEmpty { "Đồng đội" }
        viewerName = trimmedName
        AppConstants.saveViewerName(ctx, trimmedName)

        val trimmed = link.trim()
        if (trimmed.isEmpty()) {
            message = "Vui lòng nhập ID hoặc Link phòng."
            return
        }

        var origin = AppConstants.DEFAULT_SERVER
        var roomID = ""
        var secret = ""

        if (trimmed.lowercase().startsWith("http://") || trimmed.lowercase().startsWith("https://")) {
            val uri = runCatching { android.net.Uri.parse(trimmed) }.getOrNull()
            if (uri == null || uri.host.isNullOrEmpty()) {
                message = "Link phòng không hợp lệ."
                return
            }
            origin = "${uri.scheme}://${uri.authority}"
            uri.fragment?.split(".")?.let { parts ->
                if (parts.isNotEmpty()) roomID = parts[0].uppercase()
                if (parts.size >= 2) secret = parts[1]
            }
        } else {
            val raw = trimmed.removePrefix("#")
            val parts = raw.split(".")
            if (parts.isNotEmpty()) roomID = parts[0].uppercase()
            if (parts.size >= 2) secret = parts[1]
        }

        if (roomID.length !in 4..16) {
            message = "ID phòng phải gồm 5 số/chữ."
            return
        }

        message = "Đang vào phòng $roomID..."
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val reqBuilder = Request.Builder()
                        .url("$origin/api/rooms/$roomID/access")
                        .post(
                            JSONObject().put("password", password).toString()
                                .toRequestBody("application/json; charset=utf-8".toMediaType())
                        )
                    if (secret.isNotEmpty()) reqBuilder.header("Authorization", "Bearer $secret")
                    LivePeer.longHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        resp.code to (resp.body?.string() ?: "")
                    }
                }.getOrNull()
            }
            if (myAttempt != attemptId) return@launch
            if (result == null) {
                message = "Không thể kết nối máy chủ."
                return@launch
            }
            val (code, body) = result
            val token = if (code == 200) runCatching { JSONObject(body).optString("token") }.getOrNull() else null
            if (code != 200 || token.isNullOrEmpty()) {
                message = when (code) {
                    403 -> "Sai mật khẩu phòng."
                    404 -> "Phòng không tồn tại hoặc đã đóng."
                    else -> "Lỗi vào phòng (HTTP $code)."
                }
                return@launch
            }

            connected = true
            accessToken = token
            leaveURL = "$origin/api/rooms/$roomID/rtc"

            val p = LivePeer(
                context = ctx,
                server = origin,
                roomID = roomID,
                credential = token,
                publisher = false,
                viewerName = trimmedName,
                forceRelay = forceRelay
            ).apply {
                onStatus = { text ->
                    viewModelScope.launch {
                        if (attemptId == myAttempt) message = text
                    }
                }
                onStats = { text ->
                    viewModelScope.launch {
                        if (attemptId == myAttempt) stats = text
                    }
                }
                onEnded = {
                    viewModelScope.launch {
                        if (attemptId == myAttempt) {
                            stop()
                            message = "Phòng đã kết thúc."
                        }
                    }
                }
                onTrack = { vt ->
                    viewModelScope.launch {
                        if (attemptId == myAttempt) {
                            currentVideoTrack = vt
                            hasFrame = true
                        }
                    }
                }
            }
            peer = p
            p.start()
        }
    }

    fun rename(newName: String) {
        val trimmed = newName.trim().take(20)
        if (trimmed.isEmpty()) return
        viewerName = trimmed
        AppConstants.saveViewerName(ctx, trimmed)
        peer?.rename(trimmed)
        message = "Đã đổi tên: $trimmed"
    }

    fun markFirstFrameRendered() {
        if (!hasFrame) hasFrame = true
    }

    fun stop() {
        attemptId++
        connected = false
        hasFrame = false
        currentVideoTrack = null
        peer?.stop()
        peer = null

        val url = leaveURL
        val token = accessToken
        leaveURL = null
        accessToken = ""
        if (url != null && token.isNotEmpty()) {
            viewModelScope.launch(Dispatchers.IO) {
                runCatching {
                    val req = Request.Builder()
                        .url(url)
                        .post("""{"op":"leave"}""".toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .header("Authorization", "Bearer $token")
                        .build()
                    LivePeer.httpClient.newCall(req).execute().close()
                }
            }
        }
        stats = "Chưa có dữ liệu đường truyền"
    }

    override fun onCleared() {
        stop()
        super.onCleared()
    }
}
