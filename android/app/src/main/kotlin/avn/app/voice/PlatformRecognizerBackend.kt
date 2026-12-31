package avn.app.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/**
 * The only class that touches `SpeechRecognizer` (WS12-04). The platform requires the main thread, so every call is
 * posted there. On-device recognition is used when the phone has it (API 31+); otherwise the platform recognizer,
 * with "prefer offline" set. If that recognizer uses the network, the consent text must say so (WS-12 privacy).
 */
class PlatformRecognizerBackend(private val context: Context, private val log: VoiceLog = silentVoiceLog) :
    RecognizerBackend {
    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null

    override val isAvailable: Boolean
        get() = SpeechRecognizer.isOnDeviceRecognitionAvailable(context) ||
            SpeechRecognizer.isRecognitionAvailable(context)

    override fun start(language: String, callback: RecognizerCallback) {
        main.post {
            try {
                val onDevice = SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
                val created = if (onDevice) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                } else {
                    SpeechRecognizer.createSpeechRecognizer(context)
                }
                log("stt", "session_open", mapOf("on_device" to onDevice))
                created.setRecognitionListener(Listener(callback))
                created.startListening(intent(language))
                recognizer = created
            } catch (e: RuntimeException) {
                log("stt", "start_failed", mapOf("error" to e.javaClass.simpleName))
                callback.onError(RecognizerErrors.CLIENT)
            }
        }
    }

    override fun release() {
        main.post {
            val current = recognizer ?: return@post
            recognizer = null
            runCatching { current.cancel() }
            current.destroy()
        }
    }

    private fun intent(language: String) = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, MAX_RESULTS)
    }

    private class Listener(private val callback: RecognizerCallback) : RecognitionListener {
        override fun onResults(results: Bundle?) {
            val texts = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val scores = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)?.toList().orEmpty()
            callback.onFinal(texts, scores)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                ?.let(callback::onPartial)
        }

        override fun onError(error: Int) = callback.onError(error)

        override fun onReadyForSpeech(params: Bundle?) = Unit

        override fun onBeginningOfSpeech() = Unit

        override fun onRmsChanged(rmsdB: Float) = Unit

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() = Unit

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    private companion object {
        const val MAX_RESULTS = 3
    }
}
