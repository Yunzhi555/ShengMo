package com.shengmo.audioscribe.core.asr

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.shengmo.audioscribe.core.Lang
import com.shengmo.audioscribe.core.Segment
import com.shengmo.audioscribe.core.TimeSource
import com.shengmo.audioscribe.core.audio.WavReader
import com.shengmo.audioscribe.log.SmLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Whisper（sherpa-onnx）适配器，可选兜底引擎。
 * 自带 token 时间戳：按句末标点把 token 分组，用 token 时间戳作为字幕起止时间（ENGINE），
 * 从而满足“引擎时间戳优先于 VAD 分段”。时间戳缺失时退回单条 VAD 段。
 */
class WhisperEngine(
    private val modelDir: File,
    override val id: String = "whisper-small-int8",
    override val displayName: String = "Whisper small int8（可选）",
) : AsrEngine {

    override val supportedLanguages: List<Lang> = listOf(Lang.AUTO, Lang.ZH, Lang.EN, Lang.JA)
    override val supportsTimestamps: Boolean = true
    override val needsNetwork: Boolean = false

    private var recognizer: OfflineRecognizer? = null
    private var loadedLang: Lang? = null
    private var threads: Int = 3

    override fun modelSizeBytes(): Long = 375_485_327L

    override suspend fun load(context: Context, modelDir: File, numThreads: Int) {
        withContext(Dispatchers.IO) {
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
        val encoder = ModelFiles.onnx(modelDir, "encoder.int8.onnx", listOf("encoder"))
        val decoder = ModelFiles.onnx(modelDir, "decoder.int8.onnx", listOf("decoder"))
        val tokens = ModelFiles.tokens(modelDir)
        if (!encoder.exists() || !decoder.exists() || !tokens.exists()) {
            throw IllegalStateException("Whisper 模型文件缺失：${modelDir.absolutePath}（需要 encoder.int8.onnx、decoder.int8.onnx、tokens.txt）")
        }
        val t0 = System.currentTimeMillis()
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = OfflineModelConfig(
                whisper = OfflineWhisperModelConfig(
                    encoder = encoder.absolutePath,
                    decoder = decoder.absolutePath,
                    language = lang.whisperCode.ifEmpty { "auto" },
                    task = "transcribe",
                    tailPaddings = 1000,
                ),
                tokens = tokens.absolutePath,
                numThreads = threads,
                debug = false,
                provider = "cpu",
            ),
            decodingMethod = "greedy_search",
        )
        val rec = OfflineRecognizer(config = config)
        recognizer = rec
        loadedLang = lang
        SmLog.i("Asr", "Whisper 加载成功：lang=${lang.label}，numThreads=$threads，耗时 ${System.currentTimeMillis() - t0} ms")
        return rec
    }

    override suspend fun transcribe(audio16kMonoWav: File, lang: Lang): List<Segment> {
        return transcribeSamples(WavReader.readMono16k(audio16kMonoWav), lang)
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
                val durationMs = samples.size * 1000L / sampleRate
                val costMs = (System.nanoTime() - t0) / 1_000_000
                val text = result.text.trim()
                val segments = buildSegments(text, result.tokens, result.timestamps, durationMs)
                SmLog.d(
                    "Asr",
                    "Whisper 识别完成：${samples.size * 1000 / sampleRate} ms 音频，${text.length} 字，${segments.size} 段，" +
                        "耗时 $costMs ms，时间戳=${if (segments.firstOrNull()?.timeSource == TimeSource.ENGINE) "引擎" else "VAD兜底"}"
                )
                segments
            } finally {
                runCatching { stream.release() }
            }
        }

    /** 用 token 时间戳 + 句末标点生成带引擎时间戳的分段。 */
    private fun buildSegments(
        fullText: String,
        tokens: Array<String>,
        timestamps: FloatArray,
        durationMs: Long,
    ): List<Segment> {
        if (fullText.isEmpty()) return emptyList()
        val fallback = listOf(Segment(0L, durationMs, normalizeText(fullText), TimeSource.VAD))
        if (tokens.isEmpty() || timestamps.size != tokens.size) return fallback

        data class Group(var startMs: Long, var endMs: Long, val text: StringBuilder)

        val groups = ArrayList<Group>()
        var cur: Group? = null
        for (i in tokens.indices) {
            val raw = tokens[i]
            if (raw.isEmpty() || raw.startsWith("<|")) continue
            val tsMs = (timestamps[i] * 1000f).toLong().coerceIn(0L, durationMs)
            val g = cur ?: Group(tsMs, tsMs, StringBuilder()).also { cur = it }
            g.text.append(raw)
            g.endMs = tsMs
            val trimmed = raw.trimEnd()
            if (trimmed.isNotEmpty() && trimmed.last() in STRONG_END && g.text.length >= 2) {
                groups.add(g)
                cur = null
            }
        }
        cur?.let { if (it.text.isNotBlank()) groups.add(it) }
        if (groups.isEmpty()) return fallback

        val out = ArrayList<Segment>(groups.size)
        for (i in groups.indices) {
            val g = groups[i]
            val start = g.startMs.coerceIn(0L, durationMs)
            val nextStart = if (i + 1 < groups.size) groups[i + 1].startMs else durationMs
            val end = nextStart.coerceAtLeast(start + 1L).coerceAtMost(durationMs)
            val text = normalizeText(g.text.toString())
            if (text.isNotEmpty()) {
                out.add(Segment(start, end.coerceAtLeast(start + 1L).coerceAtMost(durationMs.coerceAtLeast(start + 1L)), text, TimeSource.ENGINE))
            }
        }
        return out.ifEmpty { fallback }
    }

    private fun normalizeText(s: String): String {
        var t = s.replace(Regex("""\s+"""), " ").trim()
        // 去掉 CJK 字符之间多余的空格
        t = t.replace(Regex("""(?<=[\u4e00-\u9fff\u3040-\u30ff])\s+(?=[\u4e00-\u9fff\u3040-\u30ff])"""), "")
        // 标点前的空格
        t = t.replace(Regex("""\s+([，。！？、；：,.!?;:])"""), "$1")
        return t.trim()
    }

    override fun unload() {
        synchronized(this) {
            runCatching { recognizer?.release() }
            recognizer = null
            loadedLang = null
        }
    }

    override fun isLoaded(): Boolean = recognizer != null

    companion object {
        private val STRONG_END = charArrayOf('。', '！', '？', '.', '!', '?')
    }
}
