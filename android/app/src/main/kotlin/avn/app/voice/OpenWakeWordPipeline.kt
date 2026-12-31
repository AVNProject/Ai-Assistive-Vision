package avn.app.voice

import java.util.Random

/** The three models openWakeWord runs one after the other. [OnnxWakeModels] is the real one. */
interface WakeModels : AutoCloseable {
    /** How many embeddings the phrase model looks at (16 in most openWakeWord models, about 1.3 s). */
    val featureFrames: Int

    /** 16 kHz samples in 16-bit range to mel frames of [OpenWakeWordPipeline.MEL_BINS] values, one per 10 ms. */
    fun melspectrogram(samples: FloatArray): Array<FloatArray>

    /** [OpenWakeWordPipeline.MEL_WINDOW] mel frames to one speech embedding. */
    fun embed(window: List<FloatArray>): FloatArray

    /** The last [featureFrames] embeddings, oldest first, to 0..1. */
    fun score(features: List<FloatArray>): Float

    override fun close() {}
}

/**
 * openWakeWord's streaming loop (Apache-2.0, `openwakeword/utils.py` and `model.py`, 0.6.0) in Kotlin: every 80 ms of
 * audio gives 8 new mel frames, the newest 76 mel frames give one embedding, and the newest embeddings give a score.
 * `OpenWakeWordPipelineTest` checks it against scores produced by the Python library itself.
 *
 * Not thread safe: one loop owns it.
 */
class OpenWakeWordPipeline(private val models: WakeModels, warmUpAudio: ShortArray = quietNoise()) {
    /** Embeddings of quiet noise. The phrase model always gets a full window, also right after [reset]. */
    private val warmUp: List<FloatArray> = warmUpFeatures(warmUpAudio)
    private val mel = ArrayDeque<FloatArray>()
    private val features = ArrayDeque<FloatArray>()
    private var tail = FloatArray(0)
    private var frames = 0

    init {
        reset()
    }

    /** Forgets all audio heard so far, e.g. after a pause: old and new sound must not be joined. */
    fun reset() {
        mel.clear()
        repeat(MEL_WINDOW) { mel.addLast(FloatArray(MEL_BINS) { 1f }) }
        features.clear()
        features.addAll(warmUp)
        tail = FloatArray(0)
        frames = 0
    }

    /** Scores the next [FRAME_SAMPLES] samples. The first [IGNORED_FRAMES] after a reset are always 0. */
    fun process(chunk: ShortArray): Float {
        require(chunk.size == FRAME_SAMPLES) { "need exactly $FRAME_SAMPLES samples" }
        val audio = FloatArray(tail.size + chunk.size)
        tail.copyInto(audio)
        for (i in chunk.indices) audio[tail.size + i] = chunk[i].toFloat()
        // The next mel frames overlap this chunk's last 30 ms.
        tail = audio.copyOfRange(audio.size - OVERLAP_SAMPLES, audio.size)

        for (frame in models.melspectrogram(audio)) mel.addLast(scaled(frame))
        while (mel.size > MEL_WINDOW) mel.removeFirst()
        features.addLast(models.embed(mel.toList()))
        while (features.size > models.featureFrames) features.removeFirst()
        val score = models.score(features.toList())
        return if (frames++ < IGNORED_FRAMES) 0f else score
    }

    private fun warmUpFeatures(audio: ShortArray): List<FloatArray> {
        val frames = models.melspectrogram(FloatArray(audio.size) { audio[it].toFloat() }).map(::scaled)
        val windows = (0..frames.size - MEL_WINDOW step MEL_STEP).map { frames.subList(it, it + MEL_WINDOW) }
        val found = windows.takeLast(models.featureFrames).map(models::embed)
        check(found.size == models.featureFrames) { "warm-up audio is too short" }
        return found
    }

    /** openWakeWord's own scaling between its mel model and its embedding model. */
    private fun scaled(frame: FloatArray) = FloatArray(frame.size) { frame[it] / 10f + 2f }

    companion object {
        /** 80 ms at 16 kHz. */
        const val FRAME_SAMPLES = 1_280
        const val MEL_BINS = 32
        const val MEL_WINDOW = 76
        const val MEL_STEP = 8
        const val IGNORED_FRAMES = 5
        private const val OVERLAP_SAMPLES = 480

        /** 4 s of noise at the level openWakeWord uses; seeded, so every start behaves the same. */
        fun quietNoise(): ShortArray {
            val random = Random(0)
            return ShortArray(4 * CAPTURE_SAMPLE_RATE) { (random.nextInt(2_000) - 1_000).toShort() }
        }
    }
}
