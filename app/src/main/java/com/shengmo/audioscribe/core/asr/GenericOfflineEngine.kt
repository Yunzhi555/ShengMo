package com.shengmo.audioscribe.core.asr

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineDolphinModelConfig
import com.k2fsa.sherpa.onnx.OfflineFireRedAsrModelConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineNemoEncDecCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineWenetCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineZipformerCtcModelConfig
import com.shengmo.audioscribe.core.Lang
import com.shengmo.audioscribe.core.Segment
import com.shengmo.audioscribe.core.TimeSource
import com.shengmo.audioscribe.core.audio.WavReader
import com.shengmo.audioscribe.log.SmLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 通用离线引擎：按 EngineDef.kind 构造对应的 sherpa-onnx 模型配置，
 * 让用户添加的引擎（Paraformer、Zipformer CTC、Moonshine、FireRedASR 等）无需改代码即可运行。
 * SenseVoice / Whisper / Qwen3 有专用实现（需要语言参数或专用 tokenizer），不走这里。
 */
class GenericOfflineEngine(
    private val kind: String,
    private val modelDir: File,
    override val id: String,
    override val displayName: String,
) : AsrEngine {

    override val supportedLanguages: List<Lang> = listOf(Lang.AUTO, Lang.ZH, Lang.EN, Lang.JA)
    override val supportsTimestamps: Boolean = false
    override val needsNetwork: Boolean = false

    private var recognizer: OfflineRecognizer? = null
    private var threads: Int = 3

    override fun modelSizeBytes(): Long =
        runCatching { modelDir.walkTopDown().filter { it.isFile }.sumOf { it.length() } }.getOrDefault(0L)

    override suspend fun load(context: Context, modelDir: File, numThreads: Int) {
        withContext(Dispatchers.IO) {
            threads = numThreads.coerceIn(1, 4)
            ensureRecognizer()
        }
    }

    @Synchronized
    private fun ensureRecognizer(): OfflineRecognizer {
        recognizer?.let { return it }
        EngineFiles.validate(kind, modelDir)
        val tokens = EngineFiles.tokens(modelDir).absolutePath
        val t0 = System.currentTimeMillis()

        fun base(): OfflineModelConfig = OfflineModelConfig(
            tokens = tokens,
            numThreads = threads,
            debug = false,
            provider = "cpu",
        )

        val modelConfig: OfflineModelConfig = when (kind) {
            "paraformer" -> base().copy(
                paraformer = OfflineParaformerModelConfig(model = EngineFiles.model(modelDir).absolutePath)
            )
            "transducer" -> base().copy(
                transducer = OfflineTransducerModelConfig(
                    encoder = EngineFiles.encoder(modelDir).absolutePath,
                    decoder = EngineFiles.decoder(modelDir).absolutePath,
                    joiner = EngineFiles.joiner(modelDir).absolutePath,
                )
            )
            "zipformer-ctc" -> base().copy(
                zipformerCtc = OfflineZipformerCtcModelConfig(model = EngineFiles.model(modelDir).absolutePath)
            )
            "wenet-ctc" -> base().copy(
                wenetCtc = OfflineWenetCtcModelConfig(model = EngineFiles.model(modelDir).absolutePath)
            )
            "nemo-ctc" -> base().copy(
                nemo = OfflineNemoEncDecCtcModelConfig(model = EngineFiles.model(modelDir).absolutePath)
            )
            "dolphin" -> base().copy(
                dolphin = OfflineDolphinModelConfig(model = EngineFiles.model(modelDir).absolutePath)
            )
            "fireredasr" -> base().copy(
                fireRedAsr = OfflineFireRedAsrModelConfig(
                    encoder = EngineFiles.encoder(modelDir).absolutePath,
                    decoder = EngineFiles.decoder(modelDir).absolutePath,
                )
            )
            "moonshine" -> {
                val pre = EngineFiles.preprocessor(modelDir).absolutePath
                val enc = EngineFiles.encoder(modelDir).absolutePath
                val uncached = EngineFiles.uncachedDecoder(modelDir)
                val cached = EngineFiles.cachedDecoder(modelDir)
                val moonshine = if (uncached.exists() && cached.exists()) {
                    OfflineMoonshineModelConfig(
                        preprocessor = pre,
                        encoder = enc,
                        uncachedDecoder = uncached.absolutePath,
                        cachedDecoder = cached.absolutePath,
                    )
                } else {
                    OfflineMoonshineModelConfig(
                        preprocessor = pre,
                        encoder = enc,
                        mergedDecoder = EngineFiles.mergedDecoder(modelDir).absolutePath,
                    )
                }
                base().copy(moonshine = moonshine)
            }
            else -> throw IllegalStateException("不支持的引擎类型：$kind")
        }
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = modelConfig,
            decodingMethod = "greedy_search",
        )
        val rec = OfflineRecognizer(config = config)
        recognizer = rec
        SmLog.i("Asr", "$displayName 加载成功（kind=$kind）：numThreads=$threads，耗时 ${System.currentTimeMillis() - t0} ms")
        return rec
    }

    override suspend fun transcribe(audio16kMonoWav: File, lang: Lang): List<Segment> {
        return transcribeSamples(WavReader.readMono16k(audio16kMonoWav), lang)
    }

    override suspend fun transcribeSamples(samples: FloatArray, lang: Lang, sampleRate: Int): List<Segment> =
        withContext(Dispatchers.Default) {
            if (samples.isEmpty()) return@withContext emptyList()
            val rec = ensureRecognizer()
            val t0 = System.nanoTime()
            val stream = rec.createStream()
            try {
                stream.acceptWaveform(samples, sampleRate)
                rec.decode(stream)
                val result = rec.getResult(stream)
                val text = result.text.trim()
                val durationMs = samples.size * 1000L / sampleRate
                val costMs = (System.nanoTime() - t0) / 1_000_000
                SmLog.d("Asr", "$displayName 识别完成（kind=$kind）：${samples.size * 1000 / sampleRate} ms 音频，${text.length} 字，耗时 $costMs ms")
                if (text.isEmpty()) emptyList()
                else listOf(Segment(0L, durationMs, text, TimeSource.VAD))
            } finally {
                runCatching { stream.release() }
            }
        }

    override fun unload() {
        synchronized(this) {
            runCatching { recognizer?.release() }
            recognizer = null
        }
    }

    override fun isLoaded(): Boolean = recognizer != null
}
