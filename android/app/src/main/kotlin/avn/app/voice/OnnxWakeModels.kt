package avn.app.voice

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.res.AssetManager
import avn.app.voice.OpenWakeWordPipeline.Companion.MEL_BINS
import avn.app.voice.OpenWakeWordPipeline.Companion.MEL_WINDOW
import java.nio.FloatBuffer

/**
 * openWakeWord's models on the ONNX Runtime the app already ships (TD-002). The files are never in Git: they reach the
 * assets with `scripts/fetch_models.py --android` once `models/manifest.json` lists them (it does not yet: the phrase
 * model has to be trained first). The constructor throws if one is missing or broken, and
 * [RealWakeWord] turns that into a status.
 *
 * One thread each: the models are tiny and run all day, so battery matters more than speed.
 */
class OnnxWakeModels(assets: AssetManager, config: WakeWordConfig) : WakeModels {
    private val env = OrtEnvironment.getEnvironment()
    private val open = mutableListOf<OrtSession>()
    private val mel: OrtSession
    private val embedding: OrtSession
    private val phrase: OrtSession
    override val featureFrames: Int

    init {
        try {
            mel = session(assets, config.melspectrogramModel)
            embedding = session(assets, config.embeddingModel)
            phrase = session(assets, config.phraseModel)
            // [batch, embeddings, 96]
            val shape = (phrase.inputInfo.values.first().info as TensorInfo).shape
            require(shape.size == 3 && shape[1] > 0) { "not an openWakeWord phrase model" }
            featureFrames = shape[1].toInt()
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    override fun melspectrogram(samples: FloatArray): Array<FloatArray> {
        val flat = run(mel, FloatBuffer.wrap(samples), longArrayOf(1, samples.size.toLong()))
        return Array(flat.size / MEL_BINS) { flat.copyOfRange(it * MEL_BINS, (it + 1) * MEL_BINS) }
    }

    override fun embed(window: List<FloatArray>): FloatArray =
        run(embedding, flatten(window), longArrayOf(1, MEL_WINDOW.toLong(), MEL_BINS.toLong(), 1))

    override fun score(features: List<FloatArray>): Float =
        run(phrase, flatten(features), longArrayOf(1, features.size.toLong(), features[0].size.toLong())).first()

    override fun close() {
        open.forEach { runCatching { it.close() } }
        open.clear()
    }

    private fun session(assets: AssetManager, file: String): OrtSession {
        val bytes = assets.open(file).use { it.readBytes() }
        return OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(1)
            options.setInterOpNumThreads(1)
            env.createSession(bytes, options).also { open += it }
        }
    }

    private fun run(session: OrtSession, input: FloatBuffer, shape: LongArray): FloatArray =
        OnnxTensor.createTensor(env, input, shape).use { tensor ->
            session.run(mapOf(session.inputNames.first() to tensor)).use { result ->
                val out = (result[0] as OnnxTensor).floatBuffer
                FloatArray(out.remaining()).also(out::get)
            }
        }

    private fun flatten(rows: List<FloatArray>): FloatBuffer {
        val buffer = FloatBuffer.allocate(rows.sumOf { it.size })
        rows.forEach(buffer::put)
        buffer.rewind()
        return buffer
    }
}
