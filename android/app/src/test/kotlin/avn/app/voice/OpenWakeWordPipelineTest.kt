package avn.app.voice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The same small formulas as `scripts/wakeword_spike/make_parity_fixture.py`, in place of the real networks. */
private class ToyModels(override val featureFrames: Int) : WakeModels {
    val melInputs = mutableListOf<Int>()

    override fun melspectrogram(samples: FloatArray): Array<FloatArray> {
        melInputs += samples.size
        val count = (samples.size + 159) / 160 - 3
        return Array(count) { frame ->
            var sum = 0.0
            for (i in frame * 160 until (frame + 1) * 160) sum += samples[i]
            FloatArray(32) { bin -> (sum / 160 * (bin + 1) / 32).toFloat() }
        }
    }

    override fun embed(window: List<FloatArray>): FloatArray {
        assertEquals(76, window.size)
        return FloatArray(96) { (window[it % 76].average() + window[75][it % 32]).toFloat() }
    }

    override fun score(features: List<FloatArray>): Float {
        assertEquals(featureFrames, features.size)
        var sum = 0.0
        features.forEachIndexed { t, row -> row.forEachIndexed { d, v -> sum += v.toDouble() * (t + 1) * (d % 7 + 1) } }
        return (sum / (features.size * 96) / 1000).toFloat()
    }
}

class OpenWakeWordPipelineTest {
    private val fixture = Json.parseToJsonElement(
        checkNotNull(javaClass.getResource("/wakeword/parity.json")).readText()
    ).jsonObject
    private val expected = fixture.getValue("scores").jsonArray.map { it.jsonPrimitive.float }
    private val warmUp = ShortArray(64_000) { ((it * 31) % 2_000 - 1_000).toShort() }
    private val audio = ShortArray(expected.size * 1_280) {
        ((it * 7_919L + (it / 700) * 104_729L) % 6_001 - 3_000 + (it / 5_000) * 150).toInt().toShort()
    }

    private fun models() = ToyModels(fixture.getValue("featureFrames").jsonPrimitive.int)

    private fun OpenWakeWordPipeline.scores() =
        expected.indices.map { process(audio.copyOfRange(it * 1_280, (it + 1) * 1_280)) }

    @Test
    fun scoresMatchThePythonLibraryFrameByFrame() {
        val scores = OpenWakeWordPipeline(models(), warmUp).scores()
        assertTrue("the fixture must be able to tell frames apart", expected.distinct().size > 30)
        expected.zip(scores).forEachIndexed { i, (want, got) -> assertEquals("frame $i", want, got, 2e-4f) }
    }

    @Test
    fun theMelModelGetsEachFrameWithThirtyMsBeforeIt() {
        val models = models()
        val pipeline = OpenWakeWordPipeline(models, warmUp)
        models.melInputs.clear()
        repeat(3) { pipeline.process(ShortArray(1_280)) }
        assertEquals(listOf(1_280, 1_760, 1_760), models.melInputs)
    }

    @Test
    fun resetForgetsTheAudioBeforeIt() {
        val pipeline = OpenWakeWordPipeline(models(), warmUp)
        val first = pipeline.scores()
        assertNotEquals(first.last(), pipeline.process(audio.copyOf(1_280)))
        pipeline.reset()
        assertEquals(first, pipeline.scores())
    }

    @Test
    fun theDefaultWarmUpIsLongEnoughForLargePhraseModels() {
        val pipeline = OpenWakeWordPipeline(ToyModels(featureFrames = 40))
        repeat(5) { assertEquals(0f, pipeline.process(ShortArray(1_280)), 0f) }
    }
}

class WakeWordConfigTest {
    @Test
    fun theShippedFileParsesAndMatchesTheDefaults() {
        val text = checkNotNull(javaClass.getResource("/config/wakeword.json")).readText()
        assertEquals(WakeWordConfig(), WakeWordConfig.parse(text))
        assertEquals(WakeWordConfig(), WakeWordConfig.load())
    }

    @Test
    fun aMissingFileOrABadValueFallsBackToTheDefaults() {
        assertEquals(WakeWordConfig(), WakeWordConfig.load("/config/none.json"))
        listOf(0f, 1.1f).forEach { assertTrue(runCatching { WakeWordConfig(threshold = it) }.isFailure) }
        assertFalse(runCatching { WakeWordConfig(patienceFrames = 0) }.isSuccess)
    }
}
