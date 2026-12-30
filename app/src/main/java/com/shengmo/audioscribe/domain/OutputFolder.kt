package com.shengmo.audioscribe.domain

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import com.shengmo.audioscribe.log.SmLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.IOException

/**
 * 输出文件夹管理：
 *  - 默认：系统公共下载目录下的 `ShengMo` 文件夹（`Download/ShengMo`）；
 *  - 用户可在「设置 → 输出文件夹」中用系统文件夹选择器（SAF）指定任意文件夹，
 *    授权会持久化保存（takePersistableUriPermission），一直生效到用户更改或恢复默认；
 *  - 只负责保存文件，是否导出由用户在结果页点击「导出为 TXT / 导出为 SRT」决定。
 */
object OutputFolder {

    const val DEFAULT_FOLDER_NAME = "ShengMo"
    const val DEFAULT_LABEL = "下载/$DEFAULT_FOLDER_NAME"

    private const val PREFS = "sm_output"
    private const val KEY_TREE_URI = "tree_uri"
    private const val KEY_TREE_NAME = "tree_name"

    private val _label = MutableStateFlow(DEFAULT_LABEL)

    /** 当前输出位置的界面描述：默认「下载/ShengMo」，或用户选择的文件夹名/路径。 */
    val label: StateFlow<String> = _label

    private val _treeUri = MutableStateFlow<String?>(null)

    /** 用户选定文件夹的 tree uri 字符串；null 表示使用默认「下载/ShengMo」。 */
    val treeUri: StateFlow<String?> = _treeUri

    @Volatile
    private var appContext: Context? = null

    data class Saved(
        val fileName: String,
        val location: String,
        val bytes: Long,
    )

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val uri = p.getString(KEY_TREE_URI, null)
        _treeUri.value = uri
        _label.value = if (uri == null) {
            DEFAULT_LABEL
        } else {
            p.getString(KEY_TREE_NAME, null)?.takeIf { it.isNotBlank() } ?: "已选择的文件夹"
        }
        SmLog.i("Export", "输出文件夹初始化：${_label.value}${if (uri == null) "（默认）" else "（用户选择）"}")
    }

    /** 是否使用了用户选择的文件夹（false = 默认 下载/ShengMo）。 */
    fun isCustom(): Boolean = _treeUri.value != null

    /** 记住用户选择的输出文件夹（persistable 授权，重启应用后仍有效直到用户更改）。 */
    fun setTree(context: Context, treeUri: Uri) {
        val app = context.applicationContext
        val resolver = app.contentResolver
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { resolver.takePersistableUriPermission(treeUri, flags) }
            .onFailure { SmLog.w("Export", "持久化文件夹授权失败（本次仍可用）：${it.javaClass.simpleName}: ${it.message}") }
        val name = folderDisplayName(app, treeUri)
        _treeUri.value = treeUri.toString()
        _label.value = name
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_TREE_URI, treeUri.toString())
            .putString(KEY_TREE_NAME, name)
            .apply()
        SmLog.i("Export", "输出文件夹已更改为：$name（$treeUri）")
    }

    /** 恢复默认输出文件夹：下载/ShengMo。 */
    fun clear(context: Context) {
        val app = context.applicationContext
        val old = _treeUri.value
        if (old != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching { app.contentResolver.releasePersistableUriPermission(Uri.parse(old), flags) }
                .onFailure { SmLog.w("Export", "释放文件夹授权失败（忽略）：${it.message}") }
        }
        _treeUri.value = null
        _label.value = DEFAULT_LABEL
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_TREE_URI)
            .remove(KEY_TREE_NAME)
            .apply()
        SmLog.i("Export", "输出文件夹已恢复默认：$DEFAULT_LABEL")
    }

    /** Android 8/9 写公共下载目录需要旧版存储权限（Android 10+ 通过 MediaStore 不需要）。 */
    fun needsLegacyStoragePermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED

    /**
     * 把文本保存到当前输出文件夹（用户选定目录 或 默认 下载/ShengMo）。
     * 只写这一份文件；文件名冲突时自动追加 _2、_3…。失败抛 IOException（可直接展示给用户）。
     */
    fun saveText(context: Context, fileName: String, mimeType: String, text: String): Saved {
        val app = context.applicationContext
        val bytes = text.toByteArray(Charsets.UTF_8)
        val safeName = OutputNames.sanitizeFileName(fileName)
        val tree = _treeUri.value
        return if (tree != null) {
            saveToTree(app, Uri.parse(tree), safeName, mimeType, bytes)
        } else {
            saveToDefaultDownloads(app, safeName, mimeType, bytes)
        }
    }

    // ------------------------------------------------------------------ SAF 用户目录

    private fun saveToTree(context: Context, treeUri: Uri, fileName: String, mimeType: String, bytes: ByteArray): Saved {
        val resolver = context.contentResolver
        val treeDocId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (t: Throwable) {
            throw IOException("输出文件夹地址无效，请到「设置 → 输出文件夹」重新选择", t)
        }
        try {
            // 列出该文件夹下已有文件名，避免重名
            val existing = HashSet<String>()
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocId)
            runCatching {
                resolver.query(
                    childrenUri,
                    arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                    null, null, null,
                )?.use { c ->
                    while (c.moveToNext()) c.getString(0)?.let { existing.add(it) }
                }
            }
            val finalName = OutputNames.uniqueName(fileName, existing)
            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
            val docUri = DocumentsContract.createDocument(resolver, parentDocUri, mimeType, finalName)
                ?: throw IOException("无法在所选文件夹创建文件，请到「设置 → 输出文件夹」重新选择")
            try {
                resolver.openOutputStream(docUri, "wt")?.use { out ->
                    out.write(bytes)
                    out.flush()
                } ?: throw IOException("无法打开输出文件")
            } catch (t: Throwable) {
                runCatching { DocumentsContract.deleteDocument(resolver, docUri) }
                throw if (t is IOException) t else IOException("写入所选文件夹失败：${t.message ?: t.javaClass.simpleName}", t)
            }
            val location = "${_label.value}/$finalName"
            SmLog.i("Export", "已写入所选文件夹：$location（${SmLog.formatBytes(bytes.size.toLong())}）")
            return Saved(finalName, location, bytes.size.toLong())
        } catch (t: Throwable) {
            SmLog.e("Export", "写入所选输出文件夹失败（${treeUri}）", t)
            throw when (t) {
                is IOException -> t
                else -> IOException("输出文件夹不可用（可能已被移动、删除或授权失效），请到「设置 → 输出文件夹」重新选择", t)
            }
        }
    }

    private fun folderDisplayName(context: Context, treeUri: Uri): String {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
        if (!docId.isNullOrBlank()) {
            val path = docId.substringAfter(':', docId).trim('/')
            if (path.isNotBlank()) return path
        }
        return runCatching {
            context.contentResolver.query(
                treeUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null, null, null,
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: "已选择的文件夹"
    }

    // ------------------------------------------------------------------ 默认 下载/ShengMo

    private fun saveToDefaultDownloads(context: Context, fileName: String, mimeType: String, bytes: ByteArray): Saved {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            // 末尾斜杠是 MediaStore 要求的写法；目录不存在时系统会自动创建
            val relPath = "${Environment.DIRECTORY_DOWNLOADS}/$DEFAULT_FOLDER_NAME/"
            val existing = existingDownloadNames(context, relPath)
            val finalName = OutputNames.uniqueName(fileName, existing)
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, finalName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, relPath)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("无法在 $DEFAULT_LABEL 创建文件")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    out.write(bytes)
                    out.flush()
                } ?: throw IOException("无法打开 $DEFAULT_LABEL 输出流")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            } catch (t: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw if (t is IOException) t else IOException("写入 $DEFAULT_LABEL 失败：${t.message ?: t.javaClass.simpleName}", t)
            }
            val location = "下载/$DEFAULT_FOLDER_NAME/$finalName"
            SmLog.i("Export", "已写入 $location（${SmLog.formatBytes(bytes.size.toLong())}）")
            return Saved(finalName, location, bytes.size.toLong())
        }

        // Android 8/9：直接写公共下载目录（需 WRITE_EXTERNAL_STORAGE 权限）
        if (needsLegacyStoragePermission(context)) {
            throw IOException("需要存储权限才能保存到公共下载目录，请重新点击导出并允许存储权限")
        }
        if (Environment.getExternalStorageState() != Environment.MEDIA_MOUNTED) {
            throw IOException("外部存储不可用，无法保存到 $DEFAULT_LABEL")
        }
        @Suppress("DEPRECATION")
        val base = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val dir = File(base, DEFAULT_FOLDER_NAME)
        if (!dir.exists() && !dir.mkdirs()) throw IOException("无法创建目录：${dir.absolutePath}")
        val existing = dir.list()?.toSet() ?: emptySet()
        val finalName = OutputNames.uniqueName(fileName, existing)
        val target = File(dir, finalName)
        try {
            target.outputStream().use { out ->
                out.write(bytes)
                out.flush()
            }
        } catch (t: Throwable) {
            throw IOException("写入 $DEFAULT_LABEL 失败：${t.message ?: t.javaClass.simpleName}", t)
        }
        val location = "下载/$DEFAULT_FOLDER_NAME/$finalName"
        SmLog.i("Export", "已写入 $location（${SmLog.formatBytes(bytes.size.toLong())}）")
        return Saved(finalName, location, bytes.size.toLong())
    }

    private fun existingDownloadNames(context: Context, relPath: String): Set<String> {
        val out = HashSet<String>()
        runCatching {
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Downloads.DISPLAY_NAME),
                MediaStore.Downloads.RELATIVE_PATH + "=?",
                arrayOf(relPath),
                null,
            )?.use { c ->
                while (c.moveToNext()) c.getString(0)?.let { out.add(it) }
            }
        }.onFailure { SmLog.w("Export", "查询 $DEFAULT_LABEL 已有文件失败（忽略）：${it.message}") }
        return out
    }
}
