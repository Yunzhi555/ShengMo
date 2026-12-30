package com.shengmo.audioscribe.core.asr

import android.content.Context
import com.shengmo.audioscribe.core.Lang
import com.shengmo.audioscribe.core.Segment
import java.io.File

/**
 * 引擎抽象层：UI 与转写编排只依赖本接口，不依赖具体实现。
 * 以后新增引擎 = 实现本接口 + 在 models.json 加一条，不改主流程。
 */
interface AsrEngine {
    val id: String
    val displayName: String
    val supportedLanguages: List<Lang>
    /** 是否自带句级/词级时间戳。true 时 SRT 时间优先用引擎时间戳（如 Whisper）。 */
    val supportsTimestamps: Boolean
    /** 是否需要联网才能工作（转写本身永远离线，仅下载模型例外）。 */
    val needsNetwork: Boolean

    /** 模型体积（字节，用于界面展示）。 */
    fun modelSizeBytes(): Long

    /** 加载模型（在后台协程调用）。 */
    suspend fun load(context: Context, modelDir: File, numThreads: Int)

    /**
     * 对一份 16k 单声道 WAV 文件做识别，返回带绝对时间的分段列表。
     * （接口契约；内部热路径使用 transcribeSamples 避免反复写临时文件。）
     */
    suspend fun transcribe(audio16kMonoWav: File, lang: Lang): List<Segment>

    /**
     * 对一段 16k 单声道采样做识别。返回值时间相对这段音频起点（毫秒）。
     *  - 引擎自带时间戳：返回多条 Segment（timeSource=ENGINE）
     *  - 无时间戳：返回单条 Segment(0, durationMs, text, timeSource=VAD)
     */
    suspend fun transcribeSamples(samples: FloatArray, lang: Lang, sampleRate: Int = 16000): List<Segment>

    fun unload()

    fun isLoaded(): Boolean
}
