package avn.app.voice

import android.media.AudioManager
import android.media.ToneGenerator

/** A short sound that is not speech, so the engine's one-speaker rule does not apply to it. */
fun interface Earcon {
    fun play()
}

/** "I'm listening": one short beep on the media stream, which plays on the headset when there is one (WS11-05). */
class ToneEarcon(private val log: VoiceLog = silentVoiceLog) : Earcon {
    private val tone: ToneGenerator? by lazy {
        // The platform throws when it has no audio track left; the wake must still work.
        runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, VOLUME) }
            .onFailure { log("wakeword", "earcon_unavailable", mapOf("error" to it.javaClass.simpleName)) }
            .getOrNull()
    }

    override fun play() {
        tone?.startTone(ToneGenerator.TONE_PROP_ACK, DURATION_MS)
    }

    private companion object {
        const val VOLUME = 80
        const val DURATION_MS = 120
    }
}
