package com.shengmo.audioscribe.core.asr

import android.content.Context
import com.shengmo.audioscribe.data.ApiSettings
import com.shengmo.audioscribe.data.model.EngineStore
import com.shengmo.audioscribe.log.SmLog
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

object EngineRegistry {

    /** 是否在线 API 引擎（不需要本地模型文件，走 ApiClient）。 */
    fun isApi(engineId: String): Boolean = engineId == ApiSettings.ENGINE_ID

    /** 引擎 id → 架构类型（内置 / 用户添加 / 本地导入 / api）。 */
    fun kindOf(engineId: String): String =
        if (isApi(engineId)) "api"
        else EngineStore.defOf(engineId)?.kind ?: when {
            engineId.startsWith("import-whisper:") -> "whisper"
            engineId.startsWith("import-sensevoice:") -> "sensevoice"
            else -> "sensevoice"
        }

    fun isKnown(engineId: String): Boolean =
        isApi(engineId) || EngineStore.defOf(engineId) != null ||
            engineId.startsWith("import-sensevoice:") || engineId.startsWith("import-whisper:")

    fun engineTitleOf(engineId: String): String {
        if (isApi(engineId)) return "API 转写"
        val def = EngineStore.defOf(engineId)
        if (def != null && def.source != "builtin") return def.name
        return when {
            engineId == "sensevoice-int8" -> "SenseVoice"
            engineId == "whisper-small-int8" -> "Whisper"
            engineId.startsWith("import-sensevoice:") -> "SenseVoice（本地导入）"
            engineId.startsWith("import-whisper:") -> "Whisper（本地导入）"
            else -> def?.name ?: engineId
        }
    }

    fun displayNameOf(engineId: String): String {
        if (isApi(engineId)) {
            val p = ApiSettings.activeProfile()
            return if (p != null && p.isUsable()) "API · ${p.name.ifBlank { p.model }}" else "API 转写（未配置）"
        }
        val def = EngineStore.defOf(engineId)
        if (def != null && def.source != "builtin") return def.displayName
        return when {
            engineId == "sensevoice-int8" -> "SenseVoice-Small int8（默认）"
            engineId == "whisper-small-int8" -> "Whisper small int8（可选）"
            engineId.startsWith("import-sensevoice:") -> "SenseVoice（本地导入）"
            engineId.startsWith("import-whisper:") -> "Whisper（本地导入）"
            else -> def?.displayName ?: engineId
        }
    }

    /** 校验模型目录是否满足该引擎架构（转写前调用）；API 引擎改为校验配置是否完整。 */
    fun validate(engineId: String, modelDir: File) {
        if (isApi(engineId)) {
            val p = ApiSettings.activeProfile()
                ?: throw IllegalStateException("尚未配置 API 转写：请到「引擎与模型 → API 转写」填写接口地址、API Key 与模型")
            p.validationError()?.let { throw IllegalStateException("API 配置不完整：$it") }
            return
        }
        EngineFiles.validate(kindOf(engineId), modelDir)
    }

    fun create(engineId: String, modelDir: File): AsrEngine {
        val display = displayNameOf(engineId)
        val kind = kindOf(engineId)
        if (kind == "api") {
            val p = ApiSettings.activeProfile()
                ?: throw IllegalStateException("尚未配置 API 转写：请到「引擎与模型 → API 转写」填写接口地址、API Key 与模型")
            p.validationError()?.let { throw IllegalStateException("API 配置不完整：$it") }
            return ApiAsrEngine(p, id = engineId, displayName = display)
        }
        return when (kind) {
            "whisper" -> WhisperEngine(modelDir, id = engineId, displayName = display)
            "sensevoice" -> SenseVoiceEngine(modelDir, id = engineId, displayName = display)
            "qwen3" -> Qwen3Engine(modelDir, id = engineId, displayName = display)
            else -> GenericOfflineEngine(kind, modelDir, id = engineId, displayName = display)
        }
    }
}

/** 引擎单例缓存：同一模型 + 线程数下复用已加载的 recognizer，切换模型/线程数时先卸载旧引擎。 */
object EngineCache {
    private var cachedId: String? = null
    private var cachedDir: String? = null
    private var cachedThreads: Int = -1
    @Volatile
    private var cached: AsrEngine? = null
    private val obtainMutex = Mutex()

    fun current(): AsrEngine? = cached

    /** 串行化引擎切换（suspend 函数不能加 @Synchronized，用 Mutex 保证同一时刻只加载一个引擎）。 */
    suspend fun obtain(context: Context, engineId: String, modelDir: File, numThreads: Int): AsrEngine = obtainMutex.withLock {
        val dirKey = modelDir.absolutePath
        val old = cached
        if (old != null && cachedId == engineId && cachedDir == dirKey && cachedThreads == numThreads && old.isLoaded()) {
            return old
        }
        val t0 = System.currentTimeMillis()
        SmLog.i("Engine", "切换/加载引擎：$engineId（${EngineRegistry.kindOf(engineId)}），目录=$dirKey，threads=$numThreads")
        runCatching { old?.unload() }
        cached = null
        cachedId = null
        cachedDir = null
        val engine = EngineRegistry.create(engineId, modelDir)
        engine.load(context, modelDir, numThreads)
        cached = engine
        cachedId = engineId
        cachedDir = dirKey
        cachedThreads = numThreads
        SmLog.i("Engine", "引擎就绪：${engine.displayName}，耗时 ${System.currentTimeMillis() - t0} ms")
        engine
    }

    fun unloadAll() {
        runCatching { cached?.unload() }
        cached = null
        cachedId = null
        cachedDir = null
        cachedThreads = -1
    }
}
