package avn.app.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder

/**
 * WS11-04: [PcmSource] on `AudioRecord`, 16 kHz mono PCM16, `VOICE_RECOGNITION` input (no AGC tuned for calls).
 *
 * Headset mic vs phone mic: a wired, USB or Bluetooth headset mic is preferred when one is connected; otherwise the
 * phone's built-in mic. Bluetooth headset audio needs SCO to be started for the mic to carry voice, which belongs to
 * the audio routing work (WS13-06); until then a Bluetooth mic is only preferred, not forced.
 */
class AudioRecordSource(private val context: Context, private val log: VoiceLog = silentVoiceLog) : PcmSource {
    private var record: AudioRecord? = null

    @SuppressLint("MissingPermission") // PermissionManager asks first; a SecurityException is still caught below.
    override fun open(): Boolean {
        if (record != null) return true
        val minBytes = AudioRecord.getMinBufferSize(CAPTURE_SAMPLE_RATE, CHANNEL, ENCODING)
        if (minBytes <= 0) {
            log("audio", "unsupported_format", mapOf("code" to minBytes))
            return false
        }
        return try {
            val created = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                CAPTURE_SAMPLE_RATE,
                CHANNEL,
                ENCODING,
                minBytes * BUFFER_FACTOR
            )
            if (created.state != AudioRecord.STATE_INITIALIZED) {
                created.release()
                log("audio", "record_not_initialized", emptyMap())
                return false
            }
            preferredInput()?.let { device ->
                created.setPreferredDevice(device)
                log("audio", "preferred_input", mapOf("type" to device.type))
            }
            created.startRecording()
            if (created.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                // Another app holds the mic.
                created.release()
                log("audio", "mic_busy", emptyMap())
                return false
            }
            record = created
            true
        } catch (e: SecurityException) {
            log("audio", "no_permission", emptyMap())
            false
        } catch (e: IllegalStateException) {
            log("audio", "open_failed", mapOf("error" to e.javaClass.simpleName))
            false
        }
    }

    override fun read(buffer: ShortArray): Int = record?.read(buffer, 0, buffer.size) ?: -1

    override fun close() {
        val current = record ?: return
        record = null
        runCatching { current.stop() }
        current.release()
    }

    private fun preferredInput(): AudioDeviceInfo? {
        val manager = context.getSystemService(AudioManager::class.java) ?: return null
        val inputs = manager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        return HEADSET_INPUTS.firstNotNullOfOrNull { type -> inputs.firstOrNull { it.type == type } }
    }

    private companion object {
        const val CHANNEL = AudioFormat.CHANNEL_IN_MONO
        const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        const val BUFFER_FACTOR = 4

        /** Most preferred first. */
        val HEADSET_INPUTS = listOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET
        )
    }
}
