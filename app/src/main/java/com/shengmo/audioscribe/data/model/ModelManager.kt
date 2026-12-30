package com.shengmo.audioscribe.data.model

import android.content.Context
import android.net.Uri
import com.shengmo.audioscribe.log.SmLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

enum class ModelPhase { NOT_INSTALLED, RELEASING, DOWNLOADING, READY, CORRUPT, ERROR }

data class ModelState(
    val spec: ModelSpec,
    val phase: ModelPhase,
    val progress: Float = 0f,
    val message: String? = null,
    val installedBytes: Long = 0L,
)

/**
 * 模型管理：
 *  - 出厂默认三件套（SenseVoice int8 / Silero VAD / LID）随 APK 放在 assets，首次启动流式释放到
 *    filesDir/models/<相对路径>/，逐文件做大小 + sha256 校验；之后离线可用；
 *  - 额外模型（Whisper small）按 models.json 的 url 下载，支持 Range 断点续传、取消、sha256 校验；
 *  - 删除、恢复内置模型、校验、导入本地 .onnx。
 */
object ModelManager {
    private const val PREFS = "sm_models"
    private const val KEY_BUNDLED_RELEASED = "bundled_released_v1"

    @Volatile
    private var appContext: Context? = null

    /** 安装包内是否带有内置模型资产：完整版 true，空壳版 false。 */
    @Volatile
    private var bundledAssetsInApk: Boolean? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloadJobs = ConcurrentHashMap<String, Job>()

    @Volatile
    var catalog: List<ModelSpec> = emptyList()
        private set

    private val _states = MutableStateFlow<Map<String, ModelState>>(emptyMap())
    val states: StateFlow<Map<String, ModelState>> = _states

    private val _imported = MutableStateFlow<List<ImportedModel>>(emptyList())
    val imported: StateFlow<List<ImportedModel>> = _imported

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        catalog = ModelCatalog.load(app)
        refreshStates()
        scope.launch { SmLog.i("Model", "模型清单已加载：${catalog.joinToString { "${it.id}(${it.type})" }}") }
    }

    fun modelsRoot(): File = File(requireCtx().filesDir, "models")

    fun importDir(): File = File(modelsRoot(), "import")

    fun dirFor(spec: ModelSpec): File = File(modelsRoot(), spec.relativePath)

    fun specById(id: String): ModelSpec? = catalog.firstOrNull { it.id == id }

    /**
     * 安装包内是否随包带了内置模型（完整版）。
     * 空壳版 APK 不包含 assets/models，首次启动不自动释放，改由用户在模型页按需下载。
     */
    fun hasBundledAssets(): Boolean {
        bundledAssetsInApk?.let { return it }
        val ctx = appContext ?: return false
        val first = catalog.firstOrNull { it.bundled }?.files?.firstOrNull { !it.assetPath.isNullOrBlank() } ?: return false
        val exists = runCatching { ctx.assets.open(first.assetPath!!).use { true } }.getOrDefault(false)
        bundledAssetsInApk = exists
        return exists
    }

    /** 某个内置模型是否可以「从安装包释放」（空壳版为 false，只能下载）。 */
    fun isAssetBacked(spec: ModelSpec): Boolean = spec.bundled && hasBundledAssets()

    /**
     * 解析“默认引擎 id”对应的模型目录：
     *  - 普通模型 id（sensevoice-int8 / whisper-small-int8）
     *  - 本地导入：import-sensevoice:<相对路径> / import-whisper:<相对路径>
     */
    fun resolveEngineDir(engineId: String): File? {
        specById(engineId)?.let { return dirFor(it) }
        val sep = engineId.indexOf(':')
        if (sep > 0) {
            val key = engineId.substring(0, sep)
            val rel = engineId.substring(sep + 1)
            if (key == "import-sensevoice" || key == "import-whisper") {
                return File(modelsRoot(), rel)
            }
        }
        return null
    }

    /** 登记外部引擎（用户添加 / 推荐目录添加）的模型规格，使其可下载、校验、删除。 */
    @Synchronized
    fun registerSpecs(specs: List<ModelSpec>) {
        val known = catalog.map { it.id }.toSet()
        val extra = specs.filter { it.id !in known }
        if (extra.isEmpty()) return
        catalog = catalog + extra
        refreshStates()
        SmLog.i("Model", "已登记外部引擎模型：${extra.joinToString { "${it.id}(${it.engine})" }}")
    }

    /** 移除外部引擎：取消下载、删除模型目录并从状态表里移除（内置/辅助模型不受影响）。 */
    @Synchronized
    fun removeSpec(id: String) {
        val spec = specById(id) ?: return
        if (spec.bundled || spec.type != "asr" || id == "sensevoice-int8" || id == "whisper-small-int8") return
        downloadJobs[id]?.cancel()
        runCatching { dirFor(spec).deleteRecursively() }
        catalog = catalog.filterNot { it.id == id }
        _states.value = _states.value - id
        SmLog.w("Model", "已移除引擎模型：${spec.id}（目录已删除）")
    }

    fun isReady(id: String): Boolean = _states.value[id]?.phase == ModelPhase.READY

    fun stateOf(id: String): ModelState? = _states.value[id]

    fun refreshStates() {
        val ctx = appContext ?: return
        val next = HashMap<String, ModelState>()
        for (spec in catalog) {
            val cur = _states.value[spec.id]
            if (cur != null && (cur.phase == ModelPhase.RELEASING || cur.phase == ModelPhase.DOWNLOADING)) {
                next[spec.id] = cur
                continue
            }
            val dir = dirFor(spec)
            val complete = isComplete(spec, verifyHash = false)
            val phase = when {
                complete -> ModelPhase.READY
                dir.exists() && (dir.listFiles()?.isNotEmpty() == true) -> ModelPhase.CORRUPT
                else -> ModelPhase.NOT_INSTALLED
            }
            next[spec.id] = ModelState(spec, phase, installedBytes = if (complete) spec.totalBytes else 0L)
        }
        _states.value = next
        scanImported()
    }

    /** 首次启动释放默认三件套；force=true 用于“恢复内置模型”。空壳版不随包带模型，直接跳过。 */
    fun ensureBundledReleased(force: Boolean = false) {
        val ctx = appContext ?: return
        if (!hasBundledAssets()) {
            SmLog.i("Model", "安装包未内置模型（空壳版），跳过自动释放；可在「模型」页按需下载")
            return
        }
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // 即使上次已释放过，只要当前有内置模型不完整（被删/损坏），也要重新释放
        if (!force && prefs.getBoolean(KEY_BUNDLED_RELEASED, false) && catalog.filter { it.bundled }.all { isComplete(it, verifyHash = false) }) return
        scope.launch {
            try {
                for (spec in catalog.filter { it.bundled }) {
                    if (!force && isComplete(spec, verifyHash = false)) {
                        updateState(spec.id) { it.copy(phase = ModelPhase.READY, progress = 1f, installedBytes = spec.totalBytes) }
                        continue
                    }
                    releaseSpec(spec)
                }
                if (catalog.filter { it.bundled }.all { isComplete(it, verifyHash = false) }) {
                    prefs.edit().putBoolean(KEY_BUNDLED_RELEASED, true).apply()
                }
            } catch (t: Throwable) {
                SmLog.e("Model", "释放内置模型失败", t)
            }
        }
    }

    fun restoreBundled(id: String) {
        val spec = specById(id) ?: return
        if (!isAssetBacked(spec)) {
            // 空壳版安装包里没有模型文件 → 改为从网络下载
            SmLog.i("Model", "安装包内无内置模型 $id，改为下载")
            startDownload(id)
            return
        }
        scope.launch {
            runCatching { releaseSpec(spec) }.onFailure { SmLog.e("Model", "恢复内置模型失败：$id", it) }
        }
    }

    private suspend fun releaseSpec(spec: ModelSpec) = withContext(Dispatchers.IO) {
        val ctx = requireCtx()
        val dir = dirFor(spec)
        val t0 = System.currentTimeMillis()
        val total = spec.files.sumOf { it.sizeBytes }.coerceAtLeast(1L)
        var doneBytes = 0L
        var lastEmit = 0L
        updateState(spec.id) { it.copy(phase = ModelPhase.RELEASING, progress = 0f, message = null) }
        SmLog.i("Model", "开始释放内置模型 ${spec.id}，目标目录=${dir.absolutePath}，共 ${SmLog.formatBytes(total)}")
        try {
            if (!isAssetBacked(spec)) throw IOException("安装包未内置该模型（空壳版），请使用「下载」")
            if (!dir.exists()) dir.mkdirs()
            for (file in spec.files) {
                val assetPath = file.assetPath ?: throw IOException("模型 ${spec.id} 缺少内置资源路径")
                val target = File(dir, file.name)
                val part = File(dir, file.name + ".part")
                target.parentFile?.mkdirs()
                if (target.exists() && target.length() == file.sizeBytes && sha256(target) == file.sha256) {
                    doneBytes += file.sizeBytes
                    continue
                }
                if (target.exists()) target.delete()
                if (part.exists()) part.delete()
                ctx.assets.open(assetPath).use { input ->
                    FileOutputStream(part).use { out ->
                        val buf = ByteArray(256 * 1024)
                        var written = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            doneBytes += n
                            written += n
                            val now = System.currentTimeMillis()
                            if (now - lastEmit > 200L) {
                                lastEmit = now
                                val p = (doneBytes.toFloat() / total).coerceIn(0f, 0.99f)
                                updateState(spec.id) { it.copy(progress = p) }
                            }
                        }
                        out.flush()
                    }
                }
                if (part.length() != file.sizeBytes) {
                    throw IOException("释放 ${file.name} 大小不符：${part.length()} != ${file.sizeBytes}")
                }
                val digest = sha256(part)
                if (file.sha256.isNotBlank() && digest != file.sha256) {
                    throw IOException("释放 ${file.name} sha256 校验失败：$digest")
                }
                part.renameTo(target)
            }
            updateState(spec.id) {
                it.copy(phase = ModelPhase.READY, progress = 1f, message = null, installedBytes = spec.totalBytes)
            }
            SmLog.i("Model", "内置模型 ${spec.id} 释放完成，耗时 ${System.currentTimeMillis() - t0} ms，sha256 校验通过")
        } catch (t: Throwable) {
            runCatching { File(dir, spec.files.firstOrNull()?.name + ".part").delete() }
            updateState(spec.id) {
                it.copy(phase = ModelPhase.ERROR, message = t.message ?: t.javaClass.simpleName)
            }
            SmLog.e("Model", "释放内置模型失败：${spec.id}", t)
        }
    }

    suspend fun verifyModel(id: String): Boolean = withContext(Dispatchers.IO) {
        val spec = specById(id) ?: return@withContext false
        val t0 = System.currentTimeMillis()
        val ok = isComplete(spec, verifyHash = true)
        updateState(id) {
            it.copy(
                phase = if (ok) ModelPhase.READY else ModelPhase.CORRUPT,
                message = if (ok) null else "校验失败：文件缺失、大小或 sha256 不一致",
                installedBytes = if (ok) spec.totalBytes else it.installedBytes,
            )
        }
        SmLog.i("Model", "校验 ${spec.id} 结果=${if (ok) "通过" else "失败"}，耗时 ${System.currentTimeMillis() - t0} ms")
        ok
    }

    fun deleteModel(id: String) {
        val spec = specById(id) ?: return
        downloadJobs[id]?.cancel()
        scope.launch {
            val dir = dirFor(spec)
            val ok = runCatching { dir.deleteRecursively() }.getOrDefault(false)
            SmLog.w("Model", "删除模型 ${spec.id}，目录=${dir.absolutePath}，删除结果=$ok")
            updateState(id) {
                it.copy(phase = ModelPhase.NOT_INSTALLED, progress = 0f, installedBytes = 0L, message = null)
            }
        }
    }

    // ------------------------------------------------------------------ 下载

    fun startDownload(id: String) {
        val spec = specById(id) ?: return
        if (downloadJobs[id]?.isActive == true) return
        val job = scope.launch {
            try {
                downloadSpec(spec)
            } catch (ce: CancellationException) {
                updateState(id) {
                    it.copy(phase = ModelPhase.NOT_INSTALLED, progress = 0f, message = "已取消，已下载部分保留，可继续断点续传")
                }
                SmLog.i("Model", "下载已取消：${spec.id}")
                throw ce
            } catch (t: Throwable) {
                updateState(id) {
                    it.copy(phase = ModelPhase.ERROR, message = t.message ?: t.javaClass.simpleName)
                }
                SmLog.e("Model", "下载失败：${spec.id}", t)
            } finally {
                downloadJobs.remove(id)
            }
        }
        downloadJobs[id] = job
    }

    fun cancelDownload(id: String) {
        downloadJobs[id]?.cancel()
    }

    fun isDownloading(id: String): Boolean = downloadJobs[id]?.isActive == true

    private suspend fun downloadSpec(spec: ModelSpec) = withContext(Dispatchers.IO) {
        val dir = dirFor(spec)
        if (!dir.exists()) dir.mkdirs()
        val total = spec.files.sumOf { it.sizeBytes }.coerceAtLeast(1L)
        var doneBytes = 0L
        var lastEmit = 0L
        val t0 = System.currentTimeMillis()
        updateState(spec.id) { it.copy(phase = ModelPhase.DOWNLOADING, progress = 0f, message = null) }
        SmLog.i("Model", "开始下载 ${spec.id}，共 ${SmLog.formatBytes(total)}，目录=${dir.absolutePath}")

        fun emit(force: Boolean = false) {
            val now = System.currentTimeMillis()
            if (force || now - lastEmit > 200L) {
                lastEmit = now
                val p = (doneBytes.toFloat() / total).coerceIn(0f, 0.99f)
                updateState(spec.id) { it.copy(progress = p) }
            }
        }

        for (file in spec.files) {
            val url = file.url ?: spec.downloadUrl ?: throw IOException("模型 ${spec.id}/${file.name} 缺少下载地址")
            val target = File(dir, file.name)
            val part = File(dir, file.name + ".part")
            target.parentFile?.mkdirs()
            if (target.exists() && target.length() == file.sizeBytes && sha256(target) == file.sha256) {
                doneBytes += file.sizeBytes
                emit(true)
                continue
            }
            val existing = if (part.exists()) part.length() else 0L
            val startAt = if (file.sizeBytes > 0 && existing >= file.sizeBytes) {
                part.delete()
                0L
            } else existing
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                if (startAt > 0L) setRequestProperty("Range", "bytes=$startAt-")
            }
            try {
                val code = conn.responseCode
                val append = when {
                    code == HttpURLConnection.HTTP_PARTIAL && startAt > 0L -> true
                    code in 200..299 -> false
                    else -> throw IOException("下载失败 HTTP $code（${file.name}）")
                }
                doneBytes += if (append) startAt else 0L
                val contentLength = conn.contentLengthLong.takeIf { it > 0 } ?: (file.sizeBytes - (if (append) startAt else 0L))
                conn.inputStream.use { input ->
                    FileOutputStream(part, append).use { out ->
                        val buf = ByteArray(64 * 1024)
                        var written = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            written += n
                            doneBytes += n
                            emit()
                        }
                        out.flush()
                        SmLog.d("Model", "下载 ${file.name} 完成：${SmLog.formatBytes(written)} / 预期 ${SmLog.formatBytes(contentLength)}")
                    }
                }
            } finally {
                conn.disconnect()
            }
            if (file.sizeBytes > 0 && part.length() != file.sizeBytes) {
                throw IOException("${file.name} 大小不符：${part.length()} != ${file.sizeBytes}")
            }
            val digest = sha256(part)
            if (file.sha256.isNotBlank() && digest != file.sha256) {
                part.delete()
                throw IOException("${file.name} sha256 校验失败，已删除损坏文件")
            }
            if (target.exists()) target.delete()
            part.renameTo(target)
            doneBytes = doneBytes.coerceAtLeast(0L)
        }
        updateState(spec.id) {
            it.copy(phase = ModelPhase.READY, progress = 1f, message = null, installedBytes = spec.totalBytes)
        }
        SmLog.i("Model", "下载 ${spec.id} 完成并通过 sha256 校验，耗时 ${(System.currentTimeMillis() - t0) / 1000}s")
    }

    // ------------------------------------------------------------------ 导入/扫描

    suspend fun importModelFromUri(uri: Uri, displayName: String?): String? = withContext(Dispatchers.IO) {
        val ctx = requireCtx()
        return@withContext try {
            val name = sanitizeFileName(displayName ?: "model-${System.currentTimeMillis()}.onnx")
            val dir = importDir()
            if (!dir.exists()) dir.mkdirs()
            val target = File(dir, name)
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(target).use { out -> input.copyTo(out, 256 * 1024) }
            } ?: throw IOException("无法读取所选文件")
            SmLog.i("Model", "已导入本地模型文件：$name（${SmLog.formatBytes(target.length())}）")
            scanImported()
            name
        } catch (t: Throwable) {
            SmLog.e("Model", "导入本地模型失败", t)
            null
        }
    }

    fun scanImported() {
        runCatching { _imported.value = ImportedModel.scan(importDir()) }
            .onFailure { SmLog.e("Model", "扫描本地模型失败", it) }
    }

    fun deleteImported(model: ImportedModel) {
        scope.launch {
            val ok = runCatching { model.file.delete() }.getOrDefault(false)
            SmLog.w("Model", "删除本地导入模型 ${model.displayName}，结果=$ok")
            scanImported()
        }
    }

    // ------------------------------------------------------------------ 工具

    private fun isComplete(spec: ModelSpec, verifyHash: Boolean): Boolean {
        if (spec.files.isEmpty()) return false
        for (f in spec.files) {
            val target = File(dirFor(spec), f.name)
            if (!target.exists()) return false
            if (f.sizeBytes > 0 && target.length() != f.sizeBytes) return false
            if (verifyHash && f.sha256.isNotBlank()) {
                if (sha256(target) != f.sha256) return false
            }
        }
        return true
    }

    private fun updateState(id: String, transform: (ModelState) -> ModelState) {
        _states.update { map ->
            val spec = specById(id) ?: return@update map
            val cur = map[id] ?: ModelState(spec, ModelPhase.NOT_INSTALLED)
            map + (id to transform(cur))
        }
    }

    private fun sanitizeFileName(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = base.replace(Regex("[^A-Za-z0-9._\\-\\u4e00-\\u9fff]"), "_")
        return if (cleaned.isBlank()) "import-${System.currentTimeMillis()}.onnx" else cleaned
    }

    private fun requireCtx(): Context = appContext ?: throw IllegalStateException("ModelManager 未初始化")

    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(1024 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
