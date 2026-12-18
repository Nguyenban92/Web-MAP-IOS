package vn.nguyenban.nbwebmap.ui

import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale

class VoiceAnnouncer(context: Context) {
    private var tts: TextToSpeech? = null
    @Volatile
    private var ready = false
    private val pending = ArrayDeque<String>()

    init {
        val appCtx = context.applicationContext
        tts = TextToSpeech(appCtx) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val vi = Locale("vi", "VN")
                val res = tts?.setLanguage(vi)
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts?.language = Locale.US
                }
                tts?.setPitch(1.15f)
                tts?.setSpeechRate(0.95f)
                ready = true
                synchronized(pending) {
                    while (pending.isNotEmpty()) {
                        speakInternal(pending.removeFirst())
                    }
                }
            }
        }
    }

    fun speakJoined(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        val text = "$trimmed Lỏ đã vào phòng"
        if (!ready) {
            synchronized(pending) {
                if (pending.size < 6) pending.addLast(text)
            }
            return
        }
        speakInternal(text)
    }

    private fun speakInternal(text: String) {
        runCatching {
            tts?.speak(text, TextToSpeech.QUEUE_ADD, null, "join_${System.nanoTime()}")
        }
    }

    fun shutdown() {
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
        ready = false
    }
}
