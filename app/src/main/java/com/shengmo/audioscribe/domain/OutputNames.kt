package com.shengmo.audioscribe.domain

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 导出文件名的纯 Kotlin 逻辑（不依赖 Android，可直接 JVM 单测）。
 */
object OutputNames {

    /** 去掉文件名里对文件系统不友好的字符，保留中文与常见符号。 */
    fun sanitizeFileName(name: String): String {
        val cleaned = name.map { ch ->
            when {
                ch in "\\/:*?\"<>|\n\r\t".toCharArray() -> '_'
                ch.code < 0x20 -> '_'
                else -> ch
            }
        }.joinToString("").trim().trimEnd('.')
        return cleaned.ifEmpty { "声墨输出" }.take(120)
    }

    /** 生成导出名：<原文件名去扩展名>_<MMdd-HHmmss>.<ext>，避免覆盖历史导出。 */
    fun exportName(sourceFileName: String, ext: String, nowMs: Long = System.currentTimeMillis()): String {
        val base = sourceFileName.substringBeforeLast('.', sourceFileName).ifBlank { "声墨" }
        val stamp = SimpleDateFormat("MMdd-HHmmss", Locale.US).format(Date(nowMs))
        return sanitizeFileName("${base}_$stamp.$ext")
    }

    /** 若 [fileName] 已存在于 [existing] 中，则追加 _2、_3… 直到不重名。 */
    fun uniqueName(fileName: String, existing: Set<String>): String {
        if (fileName !in existing) return fileName
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        var i = 2
        while (i < 10_000) {
            val candidate = "${base}_$i$ext"
            if (candidate !in existing) return candidate
            i++
        }
        return "${base}_${System.currentTimeMillis()}$ext"
    }
}
