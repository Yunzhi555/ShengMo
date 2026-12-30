package com.shengmo.audioscribe.core.asr

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.shengmo.audioscribe.core.Lang
import com.shengmo.audioscribe.core.Segment
import com.shengmo.audioscribe.core.TimeSource
import com.shengmo.audioscribe.core.audio.WavReader
import com.shengmo.audioscribe.log.SmLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * SenseVoice-Small int8 引擎（sherpa-onnx OfflineRecognizer）。
 *  - 非流式整段识别；useInverseTextNormalization=true 输出标点 + 数字规范化；
 *  - 不提供可靠句级时间戳，返回单条 VAD 段（Section 3 的 VAD 时间轴路径）；
 *  - 切换语言时重建 recognizer（同一时间只缓存一种语言的实例）。
 */
class SenseVoiceEngine(
    private val modelDir: File,
    override val id: String = "sensevoice-int8",
    override val displayName: String = "SenseVoice-Small int8（默认）",
) : AsrEngine {

    override val supportedLanguages: List<Lang> = listOf(Lang.AUTO, Lang.ZH, Lang.EN, Lang.JA)
    override val supportsTimestamps: Boolean = false
    override val needsNetwork: Boolean = false

    private var recognizer: OfflineRecognizer? = null
    private var loadedLang: Lang? = null
    private var threads: Int = 3
    private var contextRef: Context? = null

    override fun modelSizeBytes(): Long = 239_233_841L

    override suspend fun load(context: Context, modelDir: File, numThreads: Int) {
        withContext(Dispatchers.IO) {
            contextRef = context.applicationContext
            threads = numThreads.coerceIn(1, 4)
            ensureRecognizer(Lang.AUTO)
        }
    }

    @Synchronized
    private fun ensureRecognizer(lang: Lang): OfflineRecognizer {
        val existing = recognizer
        if (existing != null && loadedLang == lang) return existing
        existing?.let { runCatching { it.release() } }
        recognizer = null
        val modelFile = ModelFiles.onnx(modelDir, "model.int8.onnx", listOf("model", "sense"), exclude = listOf("encoder", "decoder"))
        val tokensFile = ModelFiles.tokens(modelDir)
        if (!modelFile.exists() || !tokensFile.exists()) {
            throw IllegalStateException("SenseVoice 模型文件缺失：${modelDir.absolutePath}（需要 model.int8.onnx 与 tokens.txt）")
        }
        val t0 = System.currentTimeMillis()
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = modelFile.absolutePath,
                    language = lang.senseVoiceCode,
                    useInverseTextNormalization = true,
                ),
                tokens = tokensFile.absolutePath,
                numThreads = threads,
                debug = false,
                provider = "cpu",
            ),
            decodingMethod = "greedy_search",
        )
        val rec = OfflineRecognizer(config = config)
        recognizer = rec
        loadedLang = lang
        SmLog.i("Asr", "SenseVoice 加载成功：lang=${lang.label}，numThreads=$threads，耗时 ${System.currentTimeMillis() - t0} ms")
        return rec
    }

    override suspend fun transcribe(audio16kMonoWav: File, lang: Lang): List<Segment> {
        val samples = WavReader.readMono16k(audio16kMonoWav)
        return transcribeSamples(samples, lang)
    }

    override suspend fun transcribeSamples(samples: FloatArray, lang: Lang, sampleRate: Int): List<Segment> =
        withContext(Dispatchers.Default) {
            if (samples.isEmpty()) return@withContext emptyList()
            val rec = ensureRecognizer(lang)
            val t0 = System.nanoTime()
            val stream = rec.createStream()
            try {
                stream.acceptWaveform(samples, sampleRate)
                rec.decode(stream)
                val result = rec.getResult(stream)
                val text = result.text.trim()
                val durationMs = samples.size * 1000L / sampleRate
                val costMs = (System.nanoTime() - t0) / 1_000_000
                val langOut = result.lang
                SmLog.d("Asr", "SenseVoice 识别完成：${samples.size * 1000 / sampleRate} ms 音频，${text.length} 字，耗时 $costMs ms，lang=$langOut")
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
            loadedLang = null
        }
    }

    override fun isLoaded(): Boolean = recognizer != null
}
