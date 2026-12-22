package avn.app.voice

import avn.contracts.EventType
import avn.contracts.Source
import avn.contracts.SpeechCandidate
import avn.engine.EngineInput

/**
 * WS13-06 (AVN-166): what happens to speech when the headset comes and goes.
 *
 * Routing itself is the platform's: `TextToSpeech` plays on the headset while one is connected and moves to the
 * phone speaker by itself when it disconnects, so alerts keep sounding. This policy adds what the platform does not:
 * - On disconnect: one vibration, then one short spoken notice through the engine, so the user knows speech now
 *   comes from the phone (it may be heard by people nearby).
 * - Told once: Bluetooth headsets can drop and come back within seconds; repeated disconnects inside
 *   [noticeCooldownMs] vibrate but do not repeat the sentence.
 * - The first value seen is the starting state, not a change: starting without a headset says nothing.
 *
 * Fed by [avn.app.core.device.HeadsetMonitor] through `AppState.headsetConnected`.
 */
class HeadsetSpeechPolicy(
    private val engine: EngineInput,
    private val vibrate: () -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val noticeCooldownMs: Long = DEFAULT_NOTICE_COOLDOWN_MS,
    private val log: VoiceLog = silentVoiceLog
) {
    private val lock = Any()
    private var connected: Boolean? = null
    private var lastNoticeAtMs: Long? = null

    fun onHeadsetChanged(nowConnected: Boolean) {
        val speakNotice: Boolean
        synchronized(lock) {
            val before = connected
            connected = nowConnected
            if (before == null || before == nowConnected) return
            log("headset", if (nowConnected) "connected" else "disconnected", emptyMap())
            if (nowConnected) return
            val now = clock()
            val last = lastNoticeAtMs
            speakNotice = last == null || now - last >= noticeCooldownMs
            if (speakNotice) lastNoticeAtMs = now
        }
        vibrate()
        if (speakNotice) {
            engine.submit(
                SpeechCandidate(
                    text = DISCONNECTED,
                    source = Source.SYSTEM,
                    type = EventType.SYSTEM_NOTICE,
                    timeSensitive = true
                )
            )
        }
    }

    companion object {
        const val DISCONNECTED = "Headset disconnected. Speaking through the phone."
        const val DEFAULT_NOTICE_COOLDOWN_MS = 30_000L
    }
}
