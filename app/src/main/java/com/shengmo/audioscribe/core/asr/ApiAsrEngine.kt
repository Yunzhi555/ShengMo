package com.shengmo.audioscribe.core.asr

import android.content.Context
import com.shengmo.audioscribe.core.Lang
import com.shengmo.audioscribe.core.Segment
import com.shengmo.audioscribe.core.audio.WavReader
import com.shengmo.audioscribe.data.ApiProfile
import com.shengmo.audioscribe.data.ApiProtocols
import com.shengmo.audioscribe.data.ApiSettings
import com.shengmo.audioscribe.log.SmLog
import java.io.File

/**
 * 在线 API 引擎：把每个 VAD 段（16k 单声道采样）编码成 WAV 后调用用户配置的 API。
 *
 *  - 复用 [AsrEngine] 接口，因此转写主流程（VAD 切段、逐段识别、字幕整理、历史记录）完全不变；
 *  - 无本地模型文件（modelSizeBytes = 0），needsNetwork = true；
 *  - OpenAI 兼容协议返回 verbose_json 时带句级时间戳（ENGINE），否则按 VAD 段对齐；
 *  - isLoaded 恒为 false：每次新任务按最新的 API 配置创建，避免缓存旧密钥/旧模型名。
 */
class ApiAsrEngine(
    private val profile: ApiProfile,
    override val id: String = ApiSettings.ENGINE_ID,
    override val displayName: String = "API · ${profile.name.ifBlank { profile.model }}",
) : AsrEngine {

    override val supportedLanguages: List<Lang> = listOf(Lang.AUTO, Lang.ZH, Lang.EN, Lang.JA)
    override val supportsTimestamps: Boolean = profile.protocol == ApiProtocols.OPENAI
    override val needsNetwork: Boolean = true

    override fun modelSizeBytes(): Long = 0L

    override suspend fun load(context: Context, modelDir: File, numThreads: Int) {
        SmLog.i("Api", "API 引擎就绪：${profile.name}（${profile.protocolShortLabel} · ${profile.model}）")
    }

    override suspend fun transcribe(audio16kMonoWav: File, lang: Lang): List<Segment> {
        if (!audio16kMonoWav.exists()) return emptyList()
        val samples = WavReader.readMono16k(audio16kMonoWav)
        return ApiClient.transcribe(profile, audio16kMonoWav.readBytes(), samples.size * 1000L / 16000, lang)
    }

    override suspend fun transcribeSamples(samples: FloatArray, lang: Lang, sampleRate: Int): List<Segment> {
        if (samples.isEmpty()) return emptyList()
        val wav = ApiClient.pcmToWav(samples, sampleRate)
        val durationMs = samples.size * 1000L / sampleRate
        return ApiClient.transcribe(profile, wav, durationMs, lang)
    }

    override fun unload() {
        // 无本地资源需要释放；HTTP 连接随每次请求结束关闭
    }

    /** 恒为 false：EngineCache 每次都会用当前 ApiSettings 的配置重新创建，配置改动立即生效。 */
    override fun isLoaded(): Boolean = false
}
