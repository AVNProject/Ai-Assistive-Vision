package avn.app.voice

import java.util.concurrent.atomic.AtomicInteger

/** A mic that is silent until [phrase] is on. About 10 times faster than real time. */
class RoomSource : PcmSource {
    @Volatile var phrase = false

    @Volatile var busy = false

    @Volatile var broken = false

    @Volatile var isOpen = false
    val opens = AtomicInteger()

    override fun open(): Boolean {
        if (busy) return false
        opens.incrementAndGet()
        isOpen = true
        return true
    }

    override fun read(buffer: ShortArray): Int {
        Thread.sleep(1)
        if (broken) {
            broken = false
            return -3
        }
        buffer.fill(if (phrase) 1_000 else 0)
        return buffer.size
    }

    override fun close() {
        isOpen = false
    }
}

/** "Hears" the phrase whenever the newest audio is loud. */
class LoudnessModels : WakeModels {
    override val featureFrames = 4
    val scored = AtomicInteger()

    @Volatile var failures = 0

    override fun melspectrogram(samples: FloatArray): Array<FloatArray> {
        val frames = (samples.size + 159) / 160 - 3
        return Array(frames) { f -> FloatArray(32) { samples[(f + 1) * 160 - 1] } }
    }

    override fun embed(window: List<FloatArray>) = window.last()

    override fun score(features: List<FloatArray>): Float {
        scored.incrementAndGet()
        if (failures > 0) {
            failures--
            error("inference")
        }
        return if (features.last()[0] > 50) 0.9f else 0.1f
    }
}
