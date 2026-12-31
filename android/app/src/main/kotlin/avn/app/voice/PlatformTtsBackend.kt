package avn.app.voice

import android.content.Context
import android.media.AudioAttributes
import android.os.VibrationEffect
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import avn.contracts.Level
import avn.contracts.SpeechRequest
import java.util.Locale

/**
 * The only class in the app that touches `TextToSpeech` (WS13-02). [AndroidTtsEngine] holds the rules;
 * this adapter only forwards. English for the demo (WS-12/13); a missing English voice falls back to the
 * engine's default voice and is logged, it does not fail init.
 */
class PlatformTtsBackend(
    private val context: Context,
    private val log: VoiceLog = silentVoiceLog,
    private val locale: Locale = Locale.US
) : TtsBackend {
    private var tts: TextToSpeech? = null

    override fun init(listener: TtsBackendListener, onReady: (Boolean) -> Unit) {
        try {
            lateinit var engine: TextToSpeech
            engine = TextToSpeech(context) { status ->
                val ok = status == TextToSpeech.SUCCESS
                if (ok) configure(engine, listener)
                onReady(ok)
            }
            tts = engine
        } catch (e: RuntimeException) {
            log("tts", "init_threw", mapOf("error" to e.javaClass.simpleName))
            onReady(false)
        }
    }

    private fun configure(engine: TextToSpeech, listener: TtsBackendListener) {
        engine.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        val language = engine.setLanguage(locale)
        if (language == TextToSpeech.LANG_MISSING_DATA || language == TextToSpeech.LANG_NOT_SUPPORTED) {
            log("tts", "language_missing", mapOf("locale" to locale.toLanguageTag()))
        }
        engine.setOnUtteranceProgressListener(
            object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String) = listener.onStart(utteranceId)

                override fun onDone(utteranceId: String) = listener.onDone(utteranceId)

                @Deprecated("Required override on older API levels")
                override fun onError(utteranceId: String) = listener.onError(utteranceId)

                override fun onError(utteranceId: String, errorCode: Int) = listener.onError(utteranceId)

                // Our own stop() already reported the interruption; nothing to add here.
                override fun onStop(utteranceId: String, interrupted: Boolean) = Unit
            }
        )
    }

    override fun speak(text: String, utteranceId: String, flush: Boolean): Boolean {
        val engine = tts ?: return false
        val mode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        return engine.speak(text, mode, null, utteranceId) == TextToSpeech.SUCCESS
    }

    override fun stop() {
        tts?.stop()
    }

    override fun shutdown() {
        tts?.shutdown()
        tts = null
    }
}

/** [NoTtsFallback] on the phone: one pulse, three for Critical. */
class VibrationNoTtsFallback(private val context: Context, private val log: VoiceLog = silentVoiceLog) :
    NoTtsFallback {
    override fun signal(request: SpeechRequest) {
        log("tts", "fallback_vibrate", mapOf("utterance" to request.utteranceId, "level" to request.level))
        try {
            val vibrator = context.getSystemService(VibratorManager::class.java)?.defaultVibrator ?: return
            val effect = if (request.level == Level.CRITICAL) {
                VibrationEffect.createWaveform(longArrayOf(0, 300, 150, 300, 150, 300), -1)
            } else {
                VibrationEffect.createOneShot(PULSE_MS, VibrationEffect.DEFAULT_AMPLITUDE)
            }
            vibrator.vibrate(effect)
        } catch (e: SecurityException) {
            log("tts", "fallback_vibrate_failed", mapOf("error" to e.javaClass.simpleName))
        }
    }

    private companion object {
        const val PULSE_MS = 200L
    }
}
