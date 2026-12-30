package com.shengmo.audioscribe.data.model

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class ModelFileSpec(
    val name: String,
    val sizeBytes: Long,
    val sha256: String,
    val url: String? = null,
    val assetPath: String? = null,
)

data class ModelSpec(
    val id: String,
    val name: String,
    /** asr / vad / lid */
    val type: String,
    val engine: String,
    val languages: List<String>,
    val description: String,
    val sizeBytes: Long,
    val sha256: String,
    val downloadUrl: String?,
    /** 相对 filesDir/models 的存放目录名 */
    val relativePath: String,
    val isDefault: Boolean,
    val minSdk: Int,
    val bundled: Boolean,
    val files: List<ModelFileSpec>,
) {
    val isAsr: Boolean get() = type == "asr"
    val isAux: Boolean get() = type == "vad" || type == "lid"
    val totalBytes: Long get() = files.sumOf { it.sizeBytes }.let { if (it > 0) it else sizeBytes }
}

object ModelCatalog {

    fun load(context: Context): List<ModelSpec> {
        val text = context.assets.open("models.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        return parse(text)
    }

    fun parse(json: String): List<ModelSpec> {
        val root = JSONObject(json)
        val arr: JSONArray = root.optJSONArray("models") ?: return emptyList()
        val out = ArrayList<ModelSpec>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val filesArr = o.optJSONArray("files") ?: JSONArray()
            val files = ArrayList<ModelFileSpec>(filesArr.length())
            for (j in 0 until filesArr.length()) {
                val f = filesArr.getJSONObject(j)
                files.add(
                    ModelFileSpec(
                        name = f.getString("name"),
                        sizeBytes = f.optLong("sizeBytes", 0L),
                        sha256 = f.optString("sha256", ""),
                        url = f.optString("url", "").ifBlank { null },
                        assetPath = f.optString("assetPath", "").ifBlank { null },
                    )
                )
            }
            val langsArr = o.optJSONArray("languages") ?: JSONArray()
            val langs = ArrayList<String>(langsArr.length())
            for (j in 0 until langsArr.length()) langs.add(langsArr.optString(j))
            out.add(
                ModelSpec(
                    id = o.getString("id"),
                    name = o.optString("name", o.getString("id")),
                    type = o.optString("type", "asr"),
                    engine = o.optString("engine", ""),
                    languages = langs,
                    description = o.optString("description", ""),
                    sizeBytes = o.optLong("sizeBytes", 0L),
                    sha256 = o.optString("sha256", ""),
                    downloadUrl = o.optString("downloadUrl", "").ifBlank { null },
                    relativePath = o.optString("relativePath", o.getString("id")),
                    isDefault = o.optBoolean("isDefault", false),
                    minSdk = o.optInt("minSdk", 26),
                    bundled = o.optBoolean("bundled", false),
                    files = files,
                )
            )
        }
        return out
    }
}

/** 用户在“导入本地模型”里放进来/选择进来的文件（放在 filesDir/models/import/ 下）。 */
data class ImportedModel(
    val displayName: String,
    val file: File,
    val dirName: String,
    val sizeBytes: Long,
    /** 依据文件名猜测的类型，仅作识别展示 */
    val typeGuess: String,
    /** 可作为默认引擎的 id；无法构成完整模型时为 null */
    val engineId: String?,
) {
    val typeLabel: String
        get() = when (typeGuess) {
            "asr-sensevoice" -> "SenseVoice（本地导入）"
            "asr-whisper-encoder", "asr-whisper-decoder" -> "Whisper 分片（本地导入）"
            "vad" -> "VAD（本地导入）"
            else -> "未识别模型（本地导入）"
        }

    companion object {
        fun scan(importDir: File): List<ImportedModel> {
            if (!importDir.exists() || !importDir.isDirectory) return emptyList()
            val files = importDir.listFiles()?.filter { it.isFile && (it.name.endsWith(".onnx") || it.name.endsWith(".bin")) } ?: return emptyList()
            val out = ArrayList<ImportedModel>()
            for (f in files) {
                val parent = f.parentFile ?: importDir
                val rel = if (parent.absolutePath == importDir.absolutePath) "import" else "import/" + parent.name
                val siblings = parent.listFiles()?.filter { it.isFile } ?: emptyList()
                val names = siblings.map { it.name.lowercase() }
                val hasTokens = siblings.any { it.name.equals("tokens.txt", true) }
                val n = f.name.lowercase()
                var guess = "unknown"
                var engineId: String? = null
                if (n.contains("silero") || n.contains("vad")) {
                    guess = "vad"
                } else if (n.contains("sense")) {
                    guess = "asr-sensevoice"
                    if (hasTokens) engineId = "import-sensevoice:$rel"
                } else if (n.contains("encoder") && names.any { it.contains("decoder") }) {
                    guess = "asr-whisper-encoder"
                    if (hasTokens) engineId = "import-whisper:$rel"
                } else if (n.contains("decoder") && names.any { it.contains("encoder") }) {
                    guess = "asr-whisper-decoder"
                    if (hasTokens) engineId = "import-whisper:$rel"
                } else if (n == "model.int8.onnx" && hasTokens) {
                    guess = "asr-sensevoice"
                    engineId = "import-sensevoice:$rel"
                }
                out.add(
                    ImportedModel(
                        displayName = f.name,
                        file = f,
                        dirName = rel,
                        sizeBytes = f.length(),
                        typeGuess = guess,
                        engineId = engineId,
                    )
                )
            }
            return out.sortedBy { it.displayName.lowercase() }
        }
    }
}
