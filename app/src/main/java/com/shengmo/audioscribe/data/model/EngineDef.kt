package com.shengmo.audioscribe.data.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * 可插拔识别引擎定义。
 *
 * 一个引擎 = 一种 sherpa-onnx 模型架构（[kind]）+ 一组模型文件（[files]）。
 *  - 内置引擎（SenseVoice / Whisper）在代码里登记，不动；
 *  - 推荐引擎写在 assets/engine_catalog.json（如 Qwen3-ASR），用户点「添加」后落到 filesDir/engines；
 *  - 以后的新引擎只要写一份同样格式的 JSON（本地导入或随版本更新目录）即可加入，不必改主流程。
 *
 * 后台的模型下载 / 校验 / 删除复用 ModelManager：引擎 id 即模型 id（[toModelSpec]）。
 */
data class EngineDef(
    val id: String,
    val name: String,
    val modelName: String,
    /** sherpa-onnx 离线识别架构：sensevoice / whisper / qwen3 / paraformer / transducer / ... */
    val kind: String,
    val tagline: String,
    val description: String,
    val languages: List<String>,
    val supportsTimestamps: Boolean,
    /** builtin（随包）/ catalog（来自推荐目录）/ added（用户添加或本地导入） */
    val source: String,
    val files: List<ModelFileSpec>,
) {
    val totalBytes: Long get() = files.sumOf { if (it.sizeBytes > 0) it.sizeBytes else 0L }

    /** 引擎页/日志里的展示名。 */
    val displayName: String
        get() = if (modelName.isBlank() || modelName == name) name else "$name（$modelName）"

    /** 该引擎对应的模型规格：id 与引擎 id 相同，便于 ModelManager 统一管理下载与校验。 */
    fun toModelSpec(): ModelSpec = ModelSpec(
        id = id,
        name = modelName.ifBlank { name },
        type = "asr",
        engine = kind,
        languages = languages.ifEmpty { listOf("*") },
        description = description,
        sizeBytes = totalBytes,
        sha256 = "",
        downloadUrl = null,
        relativePath = "engines/$id",
        isDefault = false,
        minSdk = 26,
        bundled = false,
        files = files,
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("modelName", modelName)
        put("kind", kind)
        put("tagline", tagline)
        put("description", description)
        put("languages", JSONArray(languages))
        put("supportsTimestamps", supportsTimestamps)
        put("files", JSONArray().apply {
            for (f in files) {
                put(JSONObject().apply {
                    put("name", f.name)
                    put("sizeBytes", f.sizeBytes)
                    put("sha256", f.sha256)
                    f.url?.let { put("url", it) }
                })
            }
        })
    }
}

/** 支持的引擎架构及说明（添加引擎页的“支持的类型”提示与校验共用）。 */
object EngineKinds {
    val SUPPORTED: List<String> = listOf(
        "sensevoice",
        "whisper",
        "qwen3",
        "paraformer",
        "transducer",
        "zipformer-ctc",
        "wenet-ctc",
        "nemo-ctc",
        "moonshine",
        "fireredasr",
        "dolphin",
    )

    val LABELS: Map<String, String> = linkedMapOf(
        "sensevoice" to "SenseVoice",
        "whisper" to "Whisper",
        "qwen3" to "Qwen3-ASR",
        "paraformer" to "Paraformer",
        "transducer" to "Zipformer/Transducer",
        "zipformer-ctc" to "Zipformer CTC",
        "wenet-ctc" to "WeNet CTC",
        "nemo-ctc" to "NeMo CTC",
        "moonshine" to "Moonshine",
        "fireredasr" to "FireRedASR",
        "dolphin" to "Dolphin",
    )

    /** 各架构需要的模型文件（用于提示与校验错误文案）。 */
    val REQUIRED_FILES: Map<String, String> = mapOf(
        "sensevoice" to "model.int8.onnx（或 model.onnx）+ tokens.txt",
        "whisper" to "encoder(.int8).onnx + decoder(.int8).onnx + tokens.txt",
        "qwen3" to "conv_frontend.onnx + encoder.int8.onnx + decoder.int8.onnx + tokenizer/（vocab.json、merges.txt、tokenizer_config.json）",
        "paraformer" to "model(.int8).onnx + tokens.txt",
        "transducer" to "encoder.onnx + decoder.onnx + joiner.onnx + tokens.txt",
        "zipformer-ctc" to "model(.int8).onnx + tokens.txt",
        "wenet-ctc" to "model.onnx + tokens.txt",
        "nemo-ctc" to "model.onnx + tokens.txt",
        "moonshine" to "preprocessor.onnx + encoder.onnx + decoder（uncached/cached 或 merged）.onnx",
        "fireredasr" to "encoder.onnx + decoder.onnx + tokens.txt",
        "dolphin" to "model.onnx + tokens.txt",
    )
}

/** 引擎定义 JSON 的解析与校验（纯 Kotlin，可单测）。 */
object EngineJson {
    private val ID_REGEX = Regex("^[a-z][a-z0-9][a-z0-9._-]{0,47}$")
    private val SAFE_NAME = Regex("^[A-Za-z0-9._\\-/\\u4e00-\\u9fff]+$")

    /** 解析单条引擎定义；失败返回带中文原因的 Result.failure。 */
    fun parseOne(o: JSONObject, source: String): Result<EngineDef> {
        return runCatching {
            val id = o.optString("id", "").trim()
            if (id.isEmpty()) throw IllegalArgumentException("缺少 id")
            if (!ID_REGEX.matches(id)) {
                throw IllegalArgumentException("id 只能用小写字母、数字、点、下划线、连字符，且以小写字母开头（2–48 位）：$id")
            }
            val name = o.optString("name", "").trim()
            if (name.isEmpty()) throw IllegalArgumentException("缺少 name（引擎名称）")
            val kind = o.optString("kind", "").trim()
            if (kind !in EngineKinds.SUPPORTED) {
                throw IllegalArgumentException("不支持的 kind：$kind（支持：${EngineKinds.SUPPORTED.joinToString("、")}）")
            }
            val filesArr = o.optJSONArray("files") ?: JSONArray()
            if (filesArr.length() == 0) throw IllegalArgumentException("缺少 files（至少一个模型文件）")
            val files = ArrayList<ModelFileSpec>(filesArr.length())
            for (i in 0 until filesArr.length()) {
                val f = filesArr.optJSONObject(i) ?: throw IllegalArgumentException("files[$i] 不是对象")
                val fname = f.optString("name", "").trim()
                if (fname.isEmpty()) throw IllegalArgumentException("files[$i] 缺少 name")
                if (fname.startsWith("/") || fname.contains("..") || fname.contains("\\") || !SAFE_NAME.matches(fname)) {
                    throw IllegalArgumentException("files[$i].name 只能是相对路径（如 model.onnx / tokenizer/vocab.json）：$fname")
                }
                val url = f.optString("url", "").trim()
                if (url.isEmpty()) throw IllegalArgumentException("files[$i]（$fname）缺少下载地址 url")
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    throw IllegalArgumentException("files[$i]（$fname）的 url 必须以 http:// 或 https:// 开头")
                }
                val sha = f.optString("sha256", "").trim().lowercase()
                if (sha.isNotEmpty() && !Regex("^[0-9a-f]{64}$").matches(sha)) {
                    throw IllegalArgumentException("files[$i]（$fname）的 sha256 应为 64 位十六进制")
                }
                files.add(
                    ModelFileSpec(
                        name = fname,
                        sizeBytes = f.optLong("sizeBytes", 0L).coerceAtLeast(0L),
                        sha256 = sha,
                        url = url,
                        assetPath = null,
                    )
                )
            }
            val langsArr = o.optJSONArray("languages") ?: JSONArray()
            val languages = ArrayList<String>(langsArr.length())
            for (j in 0 until langsArr.length()) {
                val l = langsArr.optString(j, "").trim()
                if (l.isNotEmpty()) languages.add(l)
            }
            EngineDef(
                id = id,
                name = name,
                modelName = o.optString("modelName", "").trim().ifEmpty { name },
                kind = kind,
                tagline = o.optString("tagline", "").trim(),
                description = o.optString("description", "").trim(),
                languages = languages,
                supportsTimestamps = o.optBoolean("supportsTimestamps", false),
                source = source,
                files = files,
            )
        }
    }

    /** 解析 {"engines":[...]} 形式的目录。 */
    fun parseList(json: String, source: String): List<EngineDef> {
        val root = JSONObject(json)
        val arr = root.optJSONArray("engines") ?: return emptyList()
        val out = ArrayList<EngineDef>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            parseOne(o, source).onSuccess { out.add(it) }
        }
        return out
    }

    /**
     * 解析导入的引擎配置：可以是单个引擎对象，也可以是 {"engines":[...]}（多条一起导入）。
     * 任一失败都给出带编号的具体原因。
     */
    fun parseDefinition(text: String, source: String = "added"): Result<List<EngineDef>> {
        return runCatching {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) throw IllegalArgumentException("文件内容为空")
            val root = JSONObject(trimmed)
            val arr = root.optJSONArray("engines")
            val items: List<JSONObject> = if (arr != null) {
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            } else {
                listOf(root)
            }
            if (items.isEmpty()) throw IllegalArgumentException("没有找到引擎定义")
            val out = ArrayList<EngineDef>(items.size)
            for ((idx, o) in items.withIndex()) {
                val r = parseOne(o, source)
                val def = r.getOrElse { throw IllegalArgumentException("第 ${idx + 1} 条：${it.message}") }
                if (out.any { it.id == def.id }) throw IllegalArgumentException("文件中重复的 id：${def.id}")
                out.add(def)
            }
            out
        }
    }
}
