package com.shengmo.audioscribe.core.asr

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineQwen3AsrModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.shengmo.audioscribe.core.Lang
import com.shengmo.audioscribe.core.Segment
import com.shengmo.audioscribe.core.TimeSource
import com.shengmo.audioscribe.core.audio.WavReader
import com.shengmo.audioscribe.log.SmLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Qwen3-ASR（sherpa-onnx 1.12.34+ 的 OfflineQwen3AsrModelConfig）。
 *  - 模型：conv_frontend.onnx + encoder.int8.onnx + decoder.int8.onnx + tokenizer/ 目录；
 *  - Qwen3-ASR 自动判语种（界面所选语言不参与提示词），不提供句级时间戳 → 沿用 VAD 段（TimeSource.VAD）；
 *  - 生成上限放宽到 256 token，避免 30 秒长段被默认 128 截断。
 */
class Qwen3Engine(
    private val modelDir: File,
    override val id: String,
    override val displayName: String = "Qwen3-ASR",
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
        EngineFiles.validate("qwen3", modelDir)
        val conv = EngineFiles.convFrontend(modelDir)
        val encoder = EngineFiles.encoder(modelDir)
        val decoder = EngineFiles.decoder(modelDir)
        val tokDir = EngineFiles.tokenizerDir(modelDir)
            ?: throw IllegalStateException("Qwen3-ASR 缺少 tokenizer 目录：${modelDir.absolutePath}/tokenizer")
        val t0 = System.currentTimeMillis()
        // Qwen3-ASR 音频前端使用 128 维 Mel 特征（与 SenseVoice/Whisper 的 80 维不同）
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 128),
            modelConfig = OfflineModelConfig(
                qwen3Asr = OfflineQwen3AsrModelConfig(
                    convFrontend = conv.absolutePath,
                    encoder = encoder.absolutePath,
                    decoder = decoder.absolutePath,
                    tokenizer = tokDir.absolutePath,
                    maxTotalLen = 512,
                    maxNewTokens = 256,
                    temperature = 1e-6f,
                    topP = 0.8f,
                    seed = 42,
                ),
                tokens = "",
                numThreads = threads,
                debug = false,
                provider = "cpu",
            ),
            decodingMethod = "greedy_search",
        )
        val rec = OfflineRecognizer(config = config)
        recognizer = rec
        SmLog.i("Asr", "Qwen3-ASR 加载成功：numThreads=$threads，耗时 ${System.currentTimeMillis() - t0} ms，目录=${modelDir.absolutePath}")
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
                val text = cleanText(result.text)
                val durationMs = samples.size * 1000L / sampleRate
                val costMs = (System.nanoTime() - t0) / 1_000_000
                SmLog.d("Asr", "Qwen3-ASR 识别完成：${samples.size * 1000 / sampleRate} ms 音频，${text.length} 字，耗时 $costMs ms")
                if (text.isEmpty()) emptyList()
                else listOf(Segment(0L, durationMs, text, TimeSource.VAD))
            } finally {
                runCatching { stream.release() }
            }
        }

    /** 去掉可能残留的协议标记（如 language Chinese<asr_text>）与特殊 token。 */
    private fun cleanText(raw: String): String {
        var t = raw.trim()
        val idx = t.indexOf("<asr_text>")
        if (idx >= 0) t = t.substring(idx + "<asr_text>".length)
        t = t.replace(Regex("""<\|[^|]*\|>"""), "")
        return t.trim()
    }

    override fun unload() {
        synchronized(this) {
            runCatching { recognizer?.release() }
            recognizer = null
        }
    }

    override fun isLoaded(): Boolean = recognizer != null
}
