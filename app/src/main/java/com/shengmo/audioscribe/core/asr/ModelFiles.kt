package com.shengmo.audioscribe.core.asr

import java.io.File

/**
 * 模型文件定位：优先标准文件名；导入的本地模型可能沿用原始文件名（如 sensevoice.onnx），
 * 此时按关键字兜底匹配，保证“导入模型”也能被引擎加载。
 */
object ModelFiles {

    fun onnx(dir: File, canonical: String, keywords: List<String>, exclude: List<String> = emptyList()): File {
        val exact = File(dir, canonical)
        if (exact.exists()) return exact
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".onnx", ignoreCase = true) }
            ?.sortedBy { it.name.length } ?: emptyList()
        return files.firstOrNull { f ->
            val n = f.name.lowercase()
            keywords.any { n.contains(it.lowercase()) } && exclude.none { n.contains(it.lowercase()) }
        } ?: exact
    }

    fun tokens(dir: File): File {
        val exact = File(dir, "tokens.txt")
        if (exact.exists()) return exact
        return dir.listFiles()?.filter { it.isFile && it.name.endsWith(".txt", true) && it.name.contains("token", true) }
            ?.sortedBy { it.name }?.firstOrNull() ?: exact
    }

    fun hasAnyOnnx(dir: File): Boolean =
        dir.listFiles()?.any { it.isFile && it.name.endsWith(".onnx", true) } == true

    /** 依次尝试多个标准文件名，找不到再按关键字兜底（优先 int8，其次普通）。 */
    fun onnxAny(dir: File, names: List<String>, keywords: List<String>, exclude: List<String> = emptyList()): File {
        for (n in names) {
            val f = File(dir, n)
            if (f.exists()) return f
        }
        val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".onnx", ignoreCase = true) }
            ?.filter { f ->
                val n = f.name.lowercase()
                keywords.any { n.contains(it.lowercase()) } && exclude.none { n.contains(it.lowercase()) }
            }?.sortedWith(compareBy({ if (it.name.lowercase().contains("int8")) 0 else 1 }, { it.name.length }))
            ?: emptyList()
        return files.firstOrNull() ?: File(dir, names.firstOrNull() ?: "model.onnx")
    }
}
