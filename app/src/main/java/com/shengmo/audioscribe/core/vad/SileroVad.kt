package com.shengmo.audioscribe.core.vad

import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeechSegment
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File

/**
 * Silero VAD 封装。
 *
 * sherpa-onnx 1.12.14 AAR 中 `Vad` 的真实方法（已用 javap 核对）：
 *   - acceptWaveform(samples: FloatArray)  送入 16k 单声道采样
 *   - flush()                              输入结束后调用，产出最后一段
 *   - empty(): Boolean / front(): SpeechSegment / pop()
 *   - SpeechSegment(start: Int, samples: FloatArray)：start 是从流起点算的采样点偏移
 * 注意：Kotlin API 没有 Python 的 is_ready/process/front_of；也没有无参构造函数，
 * 需用 `Vad(config = ...)`（assetManager 默认 null，走文件路径加载模型）。
 */
class SileroVad(
    modelFile: File,
    threshold: Float = 0.5f,
    minSilenceSec: Float = 0.25f,
    minSpeechSec: Float = 0.25f,
    maxSpeechSec: Float = 30f,
    numThreads: Int = 1,
) : AutoCloseable {

    private val vad: Vad

    init {
        if (!modelFile.exists()) throw IllegalStateException("VAD 模型不存在：${modelFile.absolutePath}")
        val config = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = modelFile.absolutePath,
                threshold = threshold,
                minSilenceDuration = minSilenceSec,
                minSpeechDuration = minSpeechSec,
                windowSize = 512,
                maxSpeechDuration = maxSpeechSec,
            ),
            sampleRate = SAMPLE_RATE,
            numThreads = numThreads,
            provider = "cpu",
            debug = false,
        )
        vad = Vad(config = config)
    }

    fun acceptWaveform(samples: FloatArray) {
        if (samples.isNotEmpty()) vad.acceptWaveform(samples)
    }

    fun flush() = vad.flush()

    fun empty(): Boolean = vad.empty()

    /** 取出一个已完成语音段（start 为采样点偏移），没有则返回 null。 */
    fun popSegment(): SpeechSegment? {
        if (vad.empty()) return null
        val seg = vad.front()
        vad.pop()
        return seg
    }

    fun reset() = vad.reset()

    override fun close() {
        runCatching { vad.release() }
    }

    companion object {
        const val SAMPLE_RATE = 16000
    }
}
