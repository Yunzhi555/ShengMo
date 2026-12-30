package com.shengmo.audioscribe.core.asr

import com.k2fsa.sherpa.onnx.SpokenLanguageIdentification
import com.k2fsa.sherpa.onnx.SpokenLanguageIdentificationConfig
import com.k2fsa.sherpa.onnx.SpokenLanguageIdentificationWhisperConfig
import com.shengmo.audioscribe.log.SmLog
import java.io.File

/**
 * sherpa-onnx 语种识别（Whisper tiny int8）。仅“自动”模式使用；手动锁定语言时直接跳过。
 * 注意 1.12.14 AAR 的方法是 createStream() / compute(stream)，没有 Python 的 compute(samples) 形式。
 */
class LidDetector(private val modelDir: File, numThreads: Int = 1) : AutoCloseable {

    private val sli: SpokenLanguageIdentification

    init {
        val encoder = ModelFiles.onnx(modelDir, "encoder.int8.onnx", listOf("encoder"))
        val decoder = ModelFiles.onnx(modelDir, "decoder.int8.onnx", listOf("decoder"))
        if (!encoder.exists() || !decoder.exists()) {
            throw IllegalStateException("语种识别模型文件缺失：${modelDir.absolutePath}")
        }
        val config = SpokenLanguageIdentificationConfig(
            whisper = SpokenLanguageIdentificationWhisperConfig(
                encoder = encoder.absolutePath,
                decoder = decoder.absolutePath,
                tailPaddings = 1000,
            ),
            numThreads = numThreads,
            debug = false,
            provider = "cpu",
        )
        sli = SpokenLanguageIdentification(config = config)
    }

    /** @return 形如 "zh-CN"/"en"/"ja" 的语种代码；失败时返回 null。 */
    fun detect(samples16kMono: FloatArray): String? {
        if (samples16kMono.isEmpty()) return null
        val t0 = System.currentTimeMillis()
        val stream = sli.createStream()
        return try {
            stream.acceptWaveform(samples16kMono, 16000)
            val lang = sli.compute(stream)
            SmLog.i("Lid", "语种识别结果：$lang，输入 ${samples16kMono.size * 1000 / 16000} ms，耗时 ${System.currentTimeMillis() - t0} ms")
            lang
        } catch (t: Throwable) {
            SmLog.e("Lid", "语种识别失败，将退回自动模式", t)
            null
        } finally {
            runCatching { stream.release() }
        }
    }

    override fun close() {
        runCatching { sli.release() }
    }
}
