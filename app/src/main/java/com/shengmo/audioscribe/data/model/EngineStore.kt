package com.shengmo.audioscribe.data.model

import android.content.Context
import com.shengmo.audioscribe.data.AppSettings
import com.shengmo.audioscribe.log.SmLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * 引擎仓库：内置引擎 + 推荐引擎目录（assets/engine_catalog.json）+ 用户添加的引擎（filesDir/engines 目录下的 JSON）。
 *
 * 添加引擎 = 把一份 EngineDef 存成 JSON + 把它的模型规格登记到 ModelManager。
 * 这样模型下载 / 校验 / 删除 / 设为默认全部复用现有流程，后续新增引擎不需要改转写主流程。
 */
object EngineStore {
    private const val CATALOG_ASSET = "engine_catalog.json"
    private const val ENGINE_DIR = "engines"
    const val BUILTIN_ENGINE_ID = "sensevoice-int8"

    @Volatile
    private var appContext: Context? = null

    private val _added = MutableStateFlow<List<EngineDef>>(emptyList())
    /** 用户已添加（含本地导入配置）的引擎。 */
    val added: StateFlow<List<EngineDef>> = _added

    private val _catalog = MutableStateFlow<List<EngineDef>>(emptyList())
    /** 推荐引擎目录（点「添加引擎」时可选的引擎）。 */
    val catalog: StateFlow<List<EngineDef>> = _catalog

    @Synchronized
    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        // 1. 推荐目录
        _catalog.value = runCatching {
            val text = app.assets.open(CATALOG_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
            EngineJson.parseList(text, "catalog")
        }.onFailure { SmLog.w("Engine", "读取推荐引擎目录失败：${it.message}") }
            .getOrDefault(emptyList())

        // 2. 已添加的引擎（每个引擎一个 JSON）
        val dir = enginesDir()
        val loaded = ArrayList<EngineDef>()
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".json") } ?: emptyList()
        for (f in files.sortedBy { it.name }) {
            runCatching {
                val def = EngineJson.parseOne(org.json.JSONObject(f.readText(Charsets.UTF_8)), "added")
                    .getOrThrow()
                if (def.id in builtinIds()) {
                    SmLog.w("Engine", "忽略与内置引擎同名的配置文件：${f.name}")
                } else {
                    loaded.add(def)
                }
            }.onFailure { SmLog.w("Engine", "解析引擎配置失败 ${f.name}：${it.message}") }
        }
        _added.value = loaded
        if (loaded.isNotEmpty()) {
            ModelManager.registerSpecs(loaded.map { it.toModelSpec() })
        }
        SmLog.i(
            "Engine",
            "引擎仓库就绪：内置 ${builtinDefs().size} 个，推荐 ${_catalog.value.size} 个（${_catalog.value.joinToString { it.name }}），已添加 ${loaded.size} 个"
        )
    }

    fun enginesDir(): File = File(requireCtx().filesDir, ENGINE_DIR)

    fun builtinIds(): Set<String> = setOf("sensevoice-int8", "whisper-small-int8")

    /** 内置的两个引擎（随包提供，不可删除）。 */
    fun builtinDefs(): List<EngineDef> {
        val sv = ModelManager.specById("sensevoice-int8")
        val wh = ModelManager.specById("whisper-small-int8")
        return listOf(
            EngineDef(
                id = "sensevoice-int8",
                name = "SenseVoice",
                modelName = sv?.name ?: "SenseVoice-Small int8",
                kind = "sensevoice",
                tagline = "默认引擎 · 中/英/日/韩/粤 · 离线可用",
                description = "SenseVoice-Small int8（2024-07-17 版）：单模型覆盖中文、英文、日语、韩语、粤语，use_itn=true 输出标点与数字规范化。已内置在安装包中，无需下载。",
                languages = sv?.languages ?: listOf("zh", "en", "ja", "ko", "yue"),
                supportsTimestamps = false,
                source = "builtin",
                files = sv?.files ?: emptyList(),
            ),
            EngineDef(
                id = "whisper-small-int8",
                name = "Whisper",
                modelName = wh?.name ?: "Whisper small int8",
                kind = "whisper",
                tagline = "可选引擎 · 多语种 · 需下载模型",
                description = "Whisper small int8：多语种识别，自带 token 时间戳。需要先下载约 358 MB 的模型文件并校验通过后才能使用。",
                languages = wh?.languages ?: listOf("zh", "en", "ja", "ko", "ru", "fr", "de", "es"),
                supportsTimestamps = true,
                source = "builtin",
                files = wh?.files ?: emptyList(),
            ),
        )
    }

    fun all(): List<EngineDef> = builtinDefs() + _added.value

    fun defOf(id: String): EngineDef? = all().firstOrNull { it.id == id }

    fun catalogEntry(id: String): EngineDef? = _catalog.value.firstOrNull { it.id == id }

    fun isBuiltin(id: String): Boolean = id in builtinIds()

    fun isAdded(id: String): Boolean = _added.value.any { it.id == id }

    fun kindOf(id: String): String? = defOf(id)?.kind

    fun displayNameOf(id: String): String? = defOf(id)?.displayName

    /** 从推荐目录添加引擎（只登记定义，模型还需在「模型」页下载）。 */
    fun addFromCatalog(id: String): Result<EngineDef> {
        val def = catalogEntry(id) ?: return Result.failure(IllegalArgumentException("推荐目录里没有引擎：$id"))
        return add(def)
    }

    /** 从本地 JSON 文本添加一个或多个引擎定义；任意一条失败则整体不生效。 */
    @Synchronized
    fun addFromJson(text: String): Result<List<EngineDef>> {
        val parsed = EngineJson.parseDefinition(text, "added")
        val defs = parsed.getOrElse { return Result.failure(it) }
        for (def in defs) {
            if (isBuiltin(def.id)) {
                return Result.failure(IllegalArgumentException("id 与内置引擎冲突：${def.id}"))
            }
            if (isAdded(def.id)) {
                return Result.failure(IllegalArgumentException("引擎已存在：${def.id}（如要更新请先移除）"))
            }
        }
        val saved = ArrayList<EngineDef>()
        for (def in defs) {
            val r = persist(def)
            if (r.isFailure) {
                // 回滚本次已写入的配置
                for (s in saved) runCatching { File(enginesDir(), "${s.id}.json").delete() }
                return Result.failure(r.exceptionOrNull() ?: IllegalStateException("保存失败"))
            }
            saved.add(def)
        }
        _added.value = _added.value + saved
        ModelManager.registerSpecs(saved.map { it.toModelSpec() })
        SmLog.i("Engine", "已添加引擎：${saved.joinToString { "${it.name}(${it.id}/${it.kind})" }}")
        return Result.success(saved)
    }

    @Synchronized
    private fun add(def: EngineDef): Result<EngineDef> {
        if (isBuiltin(def.id)) return Result.failure(IllegalArgumentException("该引擎为内置引擎：${def.id}"))
        if (isAdded(def.id)) return Result.failure(IllegalArgumentException("引擎已存在：${def.id}"))
        val r = persist(def)
        if (r.isFailure) return Result.failure(r.exceptionOrNull() ?: IllegalStateException("保存失败"))
        _added.value = _added.value + def
        ModelManager.registerSpecs(listOf(def.toModelSpec()))
        SmLog.i("Engine", "已添加引擎：${def.name}（${def.id}，类型 ${def.kind}，模型 ${SmLog.formatBytes(def.totalBytes)}）")
        return Result.success(def)
    }

    private fun persist(def: EngineDef): Result<Unit> = runCatching {
        val dir = enginesDir()
        if (!dir.exists()) dir.mkdirs()
        File(dir, "${def.id}.json").writeText(def.toJson().toString(2), Charsets.UTF_8)
    }

    /** 移除用户添加的引擎：删配置、删模型目录；若正在使用则切回 SenseVoice。 */
    @Synchronized
    fun remove(id: String): Boolean {
        if (isBuiltin(id)) return false
        val def = _added.value.firstOrNull { it.id == id } ?: return false
        runCatching { File(enginesDir(), "$id.json").delete() }
        runCatching { ModelManager.removeSpec(id) }
        _added.value = _added.value.filterNot { it.id == id }
        if (AppSettings.defaultEngineId.value == id) {
            AppSettings.setDefaultEngineId(BUILTIN_ENGINE_ID)
            SmLog.w("Engine", "当前默认引擎被移除，已切回 SenseVoice")
        }
        SmLog.w("Engine", "已移除引擎：${def.name}（$id）")
        return true
    }

    private fun requireCtx(): Context = appContext ?: throw IllegalStateException("EngineStore 未初始化")
}
