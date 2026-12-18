package vn.nguyenban.nbwebmap.model

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

object AppConstants {
    const val DEFAULT_SERVER = "https://magiao-live-map-aov.onrender.com"
    const val DEFAULT_ADMIN_KEY = "MG-FvEw0o7qt-STgTZOUbWvbNpS"
    private const val PREFS = "nb_web_map_prefs"
    private const val KEY_VIEWER_NAME = "aov_viewer_name"
    private const val KEY_SERVER = "server"
    private const val KEY_CROP = "crop"
    private const val KEY_CONFIG = "broadcast_config"

    fun getViewerName(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_VIEWER_NAME, "") ?: ""

    fun saveViewerName(context: Context, name: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_VIEWER_NAME, name.trim())
            .apply()
    }

    fun getServer(context: Context): String {
        val s = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SERVER, "") ?: ""
        return s.ifBlank { DEFAULT_SERVER }
    }

    fun saveServer(context: Context, server: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_SERVER, server)
            .apply()
    }

    fun getCrop(context: Context): Crop {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_CROP, null) ?: return Crop()
        return runCatching {
            val c = Crop.fromJson(JSONObject(raw))
            if ((c.version ?: 1) >= 3 && c.width <= 0.18) c else Crop()
        }.getOrDefault(Crop())
    }

    fun saveCrop(context: Context, crop: Crop) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_CROP, crop.toJson().toString())
            .apply()
    }

    fun saveConfig(context: Context, config: BroadcastConfig?) {
        val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (config == null) edit.remove(KEY_CONFIG) else edit.putString(KEY_CONFIG, config.toJson().toString())
        edit.apply()
    }

    fun readConfig(context: Context): BroadcastConfig? {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_CONFIG, null) ?: return null
        return runCatching { BroadcastConfig.fromJson(JSONObject(raw)) }.getOrNull()
    }
}

data class Crop(
    val x: Double = 0.055,
    val y: Double = 0.002,
    val width: Double = 0.144,
    val height: Double = 0.311,
    val referenceAspect: Double = 2.165,
    val rotate180: Boolean? = false,
    val version: Int? = 3
) {
    val valid: Boolean
        get() = listOf(x, y, width, height, referenceAspect).all { it.isFinite() } &&
            x >= 0.0 && y >= 0.0 && width >= 0.02 && height >= 0.02 &&
            x + width <= 1.001 && y + height <= 1.001 && referenceAspect > 0.0

    fun toJson(): JSONObject = JSONObject().apply {
        put("x", x)
        put("y", y)
        put("width", width)
        put("height", height)
        put("referenceAspect", referenceAspect)
        put("rotate180", rotate180 ?: false)
        put("version", version ?: 3)
    }

    companion object {
        fun fromJson(obj: JSONObject): Crop = Crop(
            x = obj.optDouble("x", 0.055),
            y = obj.optDouble("y", 0.002),
            width = obj.optDouble("width", 0.144),
            height = obj.optDouble("height", 0.311),
            referenceAspect = obj.optDouble("referenceAspect", 2.165),
            rotate180 = if (obj.has("rotate180")) obj.optBoolean("rotate180", false) else false,
            version = if (obj.has("version")) obj.optInt("version", 3) else 3
        )
    }
}

data class Room(
    val id: String,
    val publishToken: String,
    val viewerURL: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("publishToken", publishToken)
        put("viewerURL", viewerURL)
    }

    companion object {
        fun fromJson(obj: JSONObject): Room = Room(
            id = obj.getString("id"),
            publishToken = obj.getString("publishToken"),
            viewerURL = obj.getString("viewerURL")
        )
    }
}

data class BroadcastConfig(
    val server: String,
    val room: Room,
    val crop: Crop,
    val fps: Double = 15.0,
    val quality: Double = 0.7,
    val enabled: Boolean = true
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("server", server)
        put("room", room.toJson())
        put("crop", crop.toJson())
        put("fps", fps)
        put("quality", quality)
        put("enabled", enabled)
    }

    companion object {
        fun fromJson(obj: JSONObject): BroadcastConfig = BroadcastConfig(
            server = obj.getString("server"),
            room = Room.fromJson(obj.getJSONObject("room")),
            crop = Crop.fromJson(obj.getJSONObject("crop")),
            fps = obj.optDouble("fps", 15.0),
            quality = obj.optDouble("quality", 0.7),
            enabled = obj.optBoolean("enabled", true)
        )
    }
}

data class ICEEntry(
    val urls: List<String>,
    val username: String?,
    val credential: String?
)

data class SignalCandidate(
    val sdp: String,
    val sdpMLineIndex: Int,
    val sdpMid: String?
)

data class SignalState(
    val slot: Int,
    val epoch: Int,
    val viewer: Boolean,
    val publisherOnline: Boolean,
    val offer: String?,
    val answer: String?,
    val candidates: List<SignalCandidate>,
    val iceServers: List<ICEEntry>,
    val relayAvailable: Boolean
) {
    companion object {
        fun fromJson(obj: JSONObject): SignalState {
            val candArr = obj.optJSONArray("candidates") ?: JSONArray()
            val cands = buildList {
                for (i in 0 until candArr.length()) {
                    val c = candArr.optJSONObject(i) ?: continue
                    add(
                        SignalCandidate(
                            sdp = c.optString("sdp"),
                            sdpMLineIndex = c.optInt("sdpMLineIndex", 0),
                            sdpMid = if (c.isNull("sdpMid")) null else c.optString("sdpMid")
                        )
                    )
                }
            }
            val iceArr = obj.optJSONArray("iceServers") ?: JSONArray()
            val ices = buildList {
                for (i in 0 until iceArr.length()) {
                    val e = iceArr.optJSONObject(i) ?: continue
                    val uArr = e.optJSONArray("urls")
                    val urls = buildList {
                        if (uArr != null) {
                            for (j in 0 until uArr.length()) {
                                val u = uArr.optString(j)
                                if (u.isNotBlank()) add(u)
                            }
                        } else {
                            val single = e.optString("urls")
                            if (single.isNotBlank()) add(single)
                        }
                    }
                    if (urls.isNotEmpty()) {
                        add(
                            ICEEntry(
                                urls = urls,
                                username = if (e.isNull("username")) null else e.optString("username"),
                                credential = if (e.isNull("credential")) null else e.optString("credential")
                            )
                        )
                    }
                }
            }
            return SignalState(
                slot = obj.optInt("slot", 0),
                epoch = obj.optInt("epoch", 0),
                viewer = obj.optBoolean("viewer", false),
                publisherOnline = obj.optBoolean("publisherOnline", false),
                offer = if (obj.isNull("offer")) null else obj.optString("offer"),
                answer = if (obj.isNull("answer")) null else obj.optString("answer"),
                candidates = cands,
                iceServers = ices,
                relayAvailable = obj.optBoolean("relayAvailable", false)
            )
        }
    }
}
