package vn.nguyenban.nbwebmap.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.webrtc.JavaI420Buffer
import org.webrtc.VideoFrame
import vn.nguyenban.nbwebmap.MainActivity
import vn.nguyenban.nbwebmap.R
import vn.nguyenban.nbwebmap.model.AppConstants
import vn.nguyenban.nbwebmap.model.BroadcastConfig
import vn.nguyenban.nbwebmap.rtc.LivePeer
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class ScreenBroadcastService : Service() {
    companion object {
        const val ACTION_START = "vn.nguyenban.nbwebmap.START_BROADCAST"
        const val ACTION_STOP = "vn.nguyenban.nbwebmap.STOP_BROADCAST"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val CHANNEL_ID = "nb_broadcast_channel"
        private const val NOTIF_ID = 1001

        private val _isBroadcasting = MutableStateFlow(false)
        val isBroadcasting: StateFlow<Boolean> = _isBroadcasting
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var displayManager: DisplayManager? = null
    private var handlerThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private val lock = Any()
    @Volatile
    private var active = false
    private var config: BroadcastConfig? = null
    private var peers: List<LivePeer> = emptyList()

    private var capWidth = 0
    private var capHeight = 0
    private var capDpi = 320
    private var lastFrameNs = 0L
    private var lastHeartbeatNs = 0L
    private var lastI420: JavaI420Buffer? = null
    private var syncCounter = 0

    private val syncExecutor = Executors.newSingleThreadScheduledExecutor()
    private var syncFuture: ScheduledFuture<*>? = null
    private var rowScratch = ByteArray(0)

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY && active) {
                reconfigureVirtualDisplayIfNeeded()
            }
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stopBroadcast()
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopBroadcast()
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notification)
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        startBroadcast(resultCode, resultData)
        return START_NOT_STICKY
    }

    private fun startBroadcast(resultCode: Int, resultData: Intent) {
        stopBroadcast()
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mgr.getMediaProjection(resultCode, resultData)
        mediaProjection = proj

        val thread = HandlerThread("nb-screen-capture").apply { start() }
        handlerThread = thread
        val handler = Handler(thread.looper)
        bgHandler = handler

        proj.registerCallback(projectionCallback, handler)

        synchronized(lock) { active = true }
        _isBroadcasting.value = true

        setupVirtualDisplay(proj, handler)
        displayManager?.registerDisplayListener(displayListener, handler)

        val saved = AppConstants.readConfig(this)
        if (saved != null && saved.enabled && saved.crop.valid) {
            startWithConfig(saved)
        } else {
            requestServerAutoPair()
        }

        syncFuture = syncExecutor.scheduleAtFixedRate({ syncTick() }, 2L, 2L, TimeUnit.SECONDS)
    }

    private fun computeCaptureMetrics(): Triple<Int, Int, Int> {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        val display = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        @Suppress("DEPRECATION")
        display?.getRealMetrics(metrics)
        val rawW = if (metrics.widthPixels > 0) metrics.widthPixels else resources.displayMetrics.widthPixels
        val rawH = if (metrics.heightPixels > 0) metrics.heightPixels else resources.displayMetrics.heightPixels
        val dpi = if (metrics.densityDpi > 0) metrics.densityDpi else resources.displayMetrics.densityDpi
        // Cap long edge at 1280px to cut GPU/memory copy overhead by 4x-6x during gameplay
        val maxSide = max(rawW, rawH).toDouble()
        val scale = if (maxSide > 1280.0) 1280.0 / maxSide else 1.0
        val w = max(2, ((rawW * scale).roundToInt() / 2) * 2)
        val h = max(2, ((rawH * scale).roundToInt() / 2) * 2)
        return Triple(w, h, dpi)
    }

    private fun setupVirtualDisplay(proj: MediaProjection, handler: Handler) {
        val (w, h, dpi) = computeCaptureMetrics()
        capWidth = w
        capHeight = h
        capDpi = dpi
        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        reader.setOnImageAvailableListener({ r -> onImageAvailable(r) }, handler)
        imageReader = reader
        virtualDisplay = proj.createVirtualDisplay(
            "MaGiaoLiveMap",
            w,
            h,
            dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )
    }

    private fun reconfigureVirtualDisplayIfNeeded() {
        val vd = virtualDisplay ?: return
        val handler = bgHandler ?: return
        val (w, h, dpi) = computeCaptureMetrics()
        if (w == capWidth && h == capHeight) return
        capWidth = w
        capHeight = h
        capDpi = dpi
        val oldReader = imageReader
        val newReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        newReader.setOnImageAvailableListener({ r -> onImageAvailable(r) }, handler)
        imageReader = newReader
        vd.resize(w, h, dpi)
        vd.surface = newReader.surface
        oldReader?.setOnImageAvailableListener(null, null)
        oldReader?.close()
    }

    private fun startWithConfig(c: BroadcastConfig) {
        val builtPeers: List<LivePeer>
        synchronized(lock) {
            if (!active || config != null) return
            config = c
            val bitrate = (220_000 + c.quality * 280_000).toInt()
            val cappedFps = c.fps.toInt().coerceIn(8, 15)
            builtPeers = (0..5).map { slot ->
                LivePeer(
                    context = applicationContext,
                    server = c.server,
                    roomID = c.room.id,
                    credential = c.room.publishToken,
                    publisher = true,
                    slot = slot,
                    fps = cappedFps,
                    maxBitrate = bitrate
                ).apply {
                    onEnded = { handlePeerEnded(c.room.id) }
                }
            }
            peers = builtPeers
        }
        builtPeers.forEach { it.start() }
    }

    private fun switchRoom(c: BroadcastConfig) {
        val oldPeers: List<LivePeer>
        synchronized(lock) {
            if (!active) return
            oldPeers = peers
            peers = emptyList()
            config = null
        }
        oldPeers.forEach { it.stop() }
        LivePeer.resetSharedSource()
        startWithConfig(c)
    }

    private fun handlePeerEnded(roomID: String) {
        val oldPeers: List<LivePeer>
        synchronized(lock) {
            if (!active || config?.room?.id != roomID) return
            oldPeers = peers
            peers = emptyList()
            config = null
        }
        oldPeers.forEach { it.stop() }
        LivePeer.resetSharedSource()
        syncExecutor.schedule({ requestServerAutoPair() }, 1500L, TimeUnit.MILLISECONDS)
    }

    private fun requestServerAutoPair() {
        val server = AppConstants.getServer(this).trimEnd('/')
        val deviceId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: "android-broadcast"
        val reqBuilder = Request.Builder()
            .url("$server/api/broadcast/auto-pair")
            .post("{}".toRequestBody("application/json; charset=utf-8".toMediaType()))
            .header("Authorization", "Bearer ${AppConstants.DEFAULT_ADMIN_KEY}")
            .header("X-Device-ID", deviceId)
        AppConstants.readConfig(this)?.takeIf { it.enabled }?.let {
            reqBuilder.header("X-Room-ID", it.room.id)
        }
        runCatching {
            LivePeer.httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code != 200) return@use
                val body = resp.body?.string() ?: return@use
                val parsed = BroadcastConfig.fromJson(JSONObject(body))
                if (parsed.enabled && parsed.crop.valid) {
                    val existing = synchronized(lock) { config?.room?.id }
                    if (existing == null) startWithConfig(parsed)
                    else if (existing != parsed.room.id) switchRoom(parsed)
                }
            }
        }
    }

    private fun syncTick() {
        val snap = synchronized(lock) {
            if (!active) return
            val nowNs = System.nanoTime()
            val hasViewers = peers.any { it.hasActiveViewer }
            val hbBuf = if (config?.room?.id != null && hasViewers && lastI420 != null &&
                (nowNs - lastFrameNs > 1_500_000_000L) &&
                (nowNs - lastHeartbeatNs > 1_800_000_000L)
            ) {
                lastHeartbeatNs = nowNs
                lastI420?.also { it.retain() }
            } else null
            SyncSnapshot(config?.room?.id, hbBuf, nowNs)
        }
        if (snap.hbBuf != null) {
            val frame = VideoFrame(snap.hbBuf, 0, snap.nowNs)
            LivePeer.pushFrame(frame)
            frame.release()
        }
        if (snap.roomId == null) {
            requestServerAutoPair()
            return
        }
        syncCounter++
        if (syncCounter % 15 == 0) {
            requestServerAutoPair()
        }
    }

    private data class SyncSnapshot(
        val roomId: String?,
        val hbBuf: JavaI420Buffer?,
        val nowNs: Long
    )

    private fun targetFpsForThermal(baseFps: Double): Double {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            val thermal = pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
            if (thermal >= PowerManager.THERMAL_STATUS_SEVERE) return 8.0
            if (thermal >= PowerManager.THERMAL_STATUS_MODERATE) return 12.0
        }
        return baseFps.coerceIn(8.0, 15.0)
    }

    private fun onImageAvailable(reader: ImageReader) {
        val image: Image = try {
            reader.acquireLatestImage() ?: return
        } catch (_: Throwable) {
            return
        }
        try {
            val (c, currentPeers, isRunning) = synchronized(lock) {
                Triple(config, peers, active)
            }
            if (!isRunning || c == null) return
            if (currentPeers.none { it.hasActiveViewer }) return

            val nowNs = System.nanoTime()
            val targetFps = targetFpsForThermal(c.fps)
            val minDeltaNs = (0.92 * 1_000_000_000.0 / targetFps).toLong()
            if (nowNs - lastFrameNs < minDeltaNs) return

            val imgW = image.width
            val imgH = image.height
            if (imgW <= 20 || imgH <= 20) return

            val rawW = imgW * c.crop.width
            val rawH = imgH * c.crop.height
            val mapSide = min(rawW, rawH).toInt().coerceAtLeast(4)
            val cropX = (imgW * c.crop.x).toInt().coerceIn(0, imgW - mapSide)
            val cropY = (imgH * c.crop.y).toInt().coerceIn(0, imgH - mapSide)

            val targetSide = when {
                c.quality >= 0.85 -> 480
                c.quality >= 0.6 -> 384
                else -> 320
            }
            val outSide = max(2, ((min(mapSide, targetSide)) / 2) * 2)
            val i420 = encodeCroppedRgbaToI420(image, cropX, cropY, mapSide, outSide) ?: return

            synchronized(lock) {
                lastFrameNs = nowNs
                lastHeartbeatNs = nowNs
                lastI420?.release()
                i420.retain()
                lastI420 = i420
            }

            val frame = VideoFrame(i420, 0, nowNs)
            LivePeer.pushFrame(frame)
            frame.release()
        } finally {
            image.close()
        }
    }

    private fun encodeCroppedRgbaToI420(
        image: Image,
        cropX: Int,
        cropY: Int,
        mapSide: Int,
        outSide: Int
    ): JavaI420Buffer? {
        val plane = image.planes.firstOrNull() ?: return null
        val srcBuf = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (rowStride <= 0 || pixelStride < 4) return null

        if (rowScratch.size < rowStride) {
            rowScratch = ByteArray(rowStride)
        }

        val i420 = JavaI420Buffer.allocate(outSide, outSide)
        val yBuf = i420.dataY
        val uBuf = i420.dataU
        val vBuf = i420.dataV
        val yStride = i420.strideY
        val uStride = i420.strideU
        val vStride = i420.strideV

        val scale = mapSide.toFloat() / outSide.toFloat()
        for (dstY in 0 until outSide) {
            val srcY = (cropY + (dstY * scale).toInt()).coerceIn(0, image.height - 1)
            srcBuf.position(srcY * rowStride)
            val bytesToRead = min(rowStride, srcBuf.remaining())
            srcBuf.get(rowScratch, 0, bytesToRead)

            val yRowBase = dstY * yStride
            val isEvenRow = (dstY and 1) == 0
            val uvRow = dstY ushr 1
            val uRowBase = uvRow * uStride
            val vRowBase = uvRow * vStride

            for (dstX in 0 until outSide) {
                val srcX = (cropX + (dstX * scale).toInt()).coerceIn(0, image.width - 1)
                val pIdx = srcX * pixelStride
                if (pIdx + 2 >= bytesToRead) continue
                val r = rowScratch[pIdx].toInt() and 0xFF
                val g = rowScratch[pIdx + 1].toInt() and 0xFF
                val b = rowScratch[pIdx + 2].toInt() and 0xFF

                val yVal = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).coerceIn(0, 255)
                yBuf.put(yRowBase + dstX, yVal.toByte())

                if (isEvenRow && (dstX and 1) == 0) {
                    val uvCol = dstX ushr 1
                    val uVal = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(0, 255)
                    val vVal = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(0, 255)
                    uBuf.put(uRowBase + uvCol, uVal.toByte())
                    vBuf.put(vRowBase + uvCol, vVal.toByte())
                }
            }
        }
        return i420
    }

    private fun stopBroadcast() {
        syncFuture?.cancel(false)
        syncFuture = null

        val oldPeers: List<LivePeer>
        val oldBuf: JavaI420Buffer?
        synchronized(lock) {
            active = false
            oldPeers = peers
            peers = emptyList()
            config = null
            oldBuf = lastI420
            lastI420 = null
        }
        _isBroadcasting.value = false
        oldBuf?.release()
        oldPeers.forEach { it.stop() }
        LivePeer.resetSharedSource()

        runCatching { displayManager?.unregisterDisplayListener(displayListener) }
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.setOnImageAvailableListener(null, null); imageReader?.close() }
        imageReader = null
        runCatching { mediaProjection?.unregisterCallback(projectionCallback); mediaProjection?.stop() }
        mediaProjection = null
        runCatching { handlerThread?.quitSafely() }
        handlerThread = null
        bgHandler = null
    }

    override fun onDestroy() {
        stopBroadcast()
        syncExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Phát Radar Live Map",
            NotificationManager.IMPORTANCE_LOW
        )
        mgr.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Ma Giáo AOV - Đang phát Radar")
            .setContentText("Đang chia sẻ mini-map trực tiếp")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }
}
