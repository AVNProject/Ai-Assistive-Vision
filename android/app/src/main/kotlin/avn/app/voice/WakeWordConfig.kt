package avn.app.voice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/** Numbers and model files for [RealWakeWord], from `config/wakeword.json` (PROPOSED until WS11-07/08). */
data class WakeWordConfig(
    /** Sensitivity: a frame scoring at least this counts. Lower = fewer misses, more false wakes. */
    val threshold: Float = 0.5f,
    /** Frames in a row (80 ms each) that must reach [threshold]. More = fewer false wakes, slower. */
    val patienceFrames: Int = 1,
    /** One spoken phrase scores high for several frames; no second wake inside this time. */
    val cooldownMs: Long = 2_000,
    val pollMs: Long = 40,
    /** Wait before trying again after the mic was busy or inference failed. */
    val retryMs: Long = 5_000,
    val melspectrogramModel: String = "wakeword_melspectrogram.onnx",
    val embeddingModel: String = "wakeword_embedding.onnx",
    val phraseModel: String = "wakeword_phrase.onnx"
) {
    init {
        require(threshold > 0f && threshold <= 1f) { "threshold must be in (0, 1]" }
        require(patienceFrames >= 1) { "patienceFrames must be at least 1" }
        require(cooldownMs >= 0 && pollMs > 0 && retryMs > 0) { "times must be positive" }
    }

    companion object {
        /** Defaults when the resource is missing or bad: a config error must not take the voice away. */
        fun load(resourcePath: String = "/config/wakeword.json"): WakeWordConfig {
            val text = WakeWordConfig::class.java.getResourceAsStream(resourcePath)
                ?.bufferedReader()
                ?.use { it.readText() }
                ?: return WakeWordConfig()
            return runCatching { parse(text) }.getOrDefault(WakeWordConfig())
        }

        fun parse(json: String): WakeWordConfig {
            val root = Json.parseToJsonElement(json).jsonObject
            fun value(key: String) = root.getValue(key).jsonPrimitive
            return WakeWordConfig(
                threshold = value("threshold").float,
                patienceFrames = value("patienceFrames").int,
                cooldownMs = value("cooldownMs").long,
                pollMs = value("pollMs").long,
                retryMs = value("retryMs").long,
                melspectrogramModel = value("melspectrogramModel").content,
                embeddingModel = value("embeddingModel").content,
                phraseModel = value("phraseModel").content
            )
        }
    }
}
