package com.shengmo.audioscribe.log

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.StatFs
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * SmLog 的 Android 适配层：
 *  - 初始化日志目录（filesDir/logs）并镜像到 logcat（tag=SM/xxx）；
 *  - 采集设备/系统/应用信息作为导出头部；
 *  - 复制到剪贴板、SAF 另存、文本分享（默认导出到与转写结果相同的输出文件夹由 ui/LogScreen 调用 OutputFolder 完成）。
 */
object SmLogAndroid {
    private const val CLIP_LABEL = "声墨运行日志"
    /** 剪贴板/分享走 Binder，文本过大会 TransactionTooLarge，超过此字节数只保留尾部并在开头说明。 */
    private const val MAX_BINDER_TEXT_BYTES = 300_000

    private const val PREFS = "sm_log_state"
    private const val KEY_LAST_EXIT_TS = "last_exit_ts"

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var extraEngineInfo: String = ""

    @Volatile
    private var initialized: Boolean = false

    private val _lastCrashSummary = MutableStateFlow<String?>(null)

    /** 上次运行异常退出的一句话摘要（日志页顶部提示用），正常启动时为 null。 */
    val lastCrashSummary: StateFlow<String?> = _lastCrashSummary

    fun dismissCrashSummary() {
        _lastCrashSummary.value = null
    }

    /**
     * 初始化日志（幂等）。由 LogBootProvider 在 Application.onCreate 之前最先调用一次，
     * 保证之后任何地方（含 Application 自身、Service、协程）崩溃都能被记录下来。
     */
    fun init(context: Context) {
        synchronized(this) {
            if (initialized) return
            val app = context.applicationContext ?: context
            appContext = app
            val logDir = File(app.filesDir, "logs")
            SmLog.init(logDir, console = false)
            SmLog.setSink { level, tag, text ->
                val priority = when (level) {
                    SmLogLevel.DEBUG -> Log.DEBUG
                    SmLogLevel.INFO -> Log.INFO
                    SmLogLevel.WARN -> Log.WARN
                    SmLogLevel.ERROR -> Log.ERROR
                }
                val logTag = "SM/$tag".take(23)
                runCatching {
                    for (line in text.split('\n').take(32)) {
                        Log.println(priority, logTag, line)
                    }
                }
            }
            SmLog.setInfo(collectDeviceInfo(app))
            SmLog.installUncaughtHandler()
            // 本次会话还没有写入任何行：把上次运行的日志尾部载入内存环，崩溃后重启仍能在日志页看到
            runCatching { SmLog.loadPreviousIntoRing(400) }
                .onFailure { SmLog.w("SmLog", "载入上次运行日志失败：${it.message}") }
            SmLog.i("SmLog", "日志系统就绪，目录=${logDir.absolutePath}")
            initialized = true
        }
    }

    /** Application.onCreate 里调用：标记新会话，并检查上次运行是否异常退出（Java/native 崩溃、ANR 等）。 */
    fun onAppStarted(context: Context) {
        if (!initialized) init(context)
        val app = context.applicationContext ?: context
        SmLog.i("Session", "──── 本次启动（新会话）────")
        runCatching { detectLastAbnormalExit(app) }
            .onFailure { SmLog.e("Crash", "检测上次异常退出失败", it) }
    }

    /**
     * 恢复上次运行的崩溃信息，两条互相兜底：
     *  1. 崩溃处理器同步落盘的 crash-last.txt（Java 未捕获异常，堆栈最完整）；
     *  2. ActivityManager.getHistoricalProcessExitInfo（API 30+）：能拿到 native 崩溃 tombstone、
     *     ANR trace、被信号杀死/低内存回收等 Java 层抓不到的原因。
     */
    @SuppressLint("NewApi")
    private fun detectLastAbnormalExit(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        var crashFileTs = -1L
        var summary: String? = null

        // 1) Java 未捕获异常落盘文件
        val durable = SmLog.takeDurableCrash()
        if (durable != null) {
            val (ts, detail) = durable
            crashFileTs = ts
            SmLog.logDetail(
                SmLogLevel.ERROR, "Crash",
                "检测到上次运行发生未捕获异常（落盘文件，时间 ${SmLog.formatTime(ts)}），堆栈如下",
                detail,
            )
            summary = "上次运行发生未捕获异常（${SmLog.formatTime(ts)}）"
        }

        // 2) 系统记录的进程退出原因
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val exits = runCatching { am?.getHistoricalProcessExitReasons(context.packageName, 0, 8) }
                .getOrNull().orEmpty()
            val stored = if (prefs.contains(KEY_LAST_EXIT_TS)) {
                prefs.getLong(KEY_LAST_EXIT_TS, 0L)
            } else {
                now - 24 * 3600_000L // 首次启用：只看最近 24 小时，避免翻出陈年记录
            }
            var newest = stored
            var reported = 0
            for (info in exits.sortedBy { it.timestamp }) {
                if (info.timestamp <= stored) continue
                if (info.timestamp > newest) newest = info.timestamp
                val reason = info.reason
                val isCrash = reason == ApplicationExitInfo.REASON_CRASH ||
                    reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
                    reason == ApplicationExitInfo.REASON_ANR ||
                    reason == ApplicationExitInfo.REASON_INITIALIZATION_FAILURE
                val isKilled = reason == ApplicationExitInfo.REASON_SIGNALED ||
                    reason == ApplicationExitInfo.REASON_LOW_MEMORY ||
                    reason == ApplicationExitInfo.REASON_DEPENDENCY_DIED
                if (!isCrash && !isKilled) continue
                // Java 崩溃已被落盘文件记录过，避免同一次崩溃报两遍
                if (crashFileTs > 0 && kotlin.math.abs(info.timestamp - crashFileTs) <= 15_000L) continue
                if (reported >= 3) continue
                reported++
                val label = exitReasonLabel(reason)
                val desc = buildString {
                    append("上次运行进程异常结束（系统记录）：原因=").append(label)
                    append("（reason=").append(reason).append("），时间=").append(SmLog.formatTime(info.timestamp))
                    val d = info.description
                    if (!d.isNullOrBlank()) append("，描述=").append(d)
                }
                if (isCrash) {
                    val trace = readExitTrace(info)
                    SmLog.logDetail(SmLogLevel.ERROR, "Crash", desc, trace)
                    if (summary == null) summary = "上次运行异常退出：$label（${SmLog.formatTime(info.timestamp)}）"
                } else {
                    SmLog.w("Crash", desc)
                    if (summary == null) summary = "上次运行被系统结束：$label（${SmLog.formatTime(info.timestamp)}）"
                }
            }
            prefs.edit().putLong(KEY_LAST_EXIT_TS, maxOf(newest, now)).apply()
        } else {
            prefs.edit().putLong(KEY_LAST_EXIT_TS, now).apply()
        }

        if (summary != null) _lastCrashSummary.value = summary
    }

    @SuppressLint("NewApi")
    private fun readExitTrace(info: ApplicationExitInfo): String? = runCatching {
        info.traceInputStream?.use { ins ->
            val bytes = ins.readBytes()
            val text = String(bytes, Charsets.UTF_8).trim()
            when {
                text.isEmpty() -> null
                text.length > 12000 -> text.take(12000) + "\n…（已截断）"
                else -> text
            }
        }
    }.getOrNull()

    @SuppressLint("NewApi")
    private fun exitReasonLabel(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_CRASH -> "Java 崩溃"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "Native 崩溃"
        ApplicationExitInfo.REASON_ANR -> "ANR（应用无响应）"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "初始化失败"
        ApplicationExitInfo.REASON_SIGNALED -> "被信号终止"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "内存不足被系统回收"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "依赖进程退出"
        ApplicationExitInfo.REASON_EXIT_SELF -> "主动退出"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "用户结束"
        ApplicationExitInfo.REASON_USER_STOPPED -> "用户强行停止"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "权限变更"
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "包状态变更"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "应用更新"
        ApplicationExitInfo.REASON_OTHER -> "其他"
        else -> "未知($reason)"
    }

    fun collectDeviceInfo(context: Context): Map<String, String> {
        val info = LinkedHashMap<String, String>()
        val pkg = context.packageName
        var versionName = "?"
        var versionCode = 0L
        try {
            val pi = context.packageManager.getPackageInfo(pkg, 0)
            versionName = pi.versionName ?: "?"
            versionCode = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
        } catch (_: Throwable) {
        }
        info["应用"] = "声墨 ShengMo $versionName (versionCode $versionCode)"
        info["包名"] = pkg
        info["设备"] = "${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})"
        info["系统"] = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        info["ABI"] = Build.SUPPORTED_ABIS.joinToString(", ")
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            info["内存"] = "可用 ${SmLog.formatBytes(mi.availMem)} / 总计 ${SmLog.formatBytes(mi.totalMem)}"
        } catch (_: Throwable) {
        }
        info["运行内存"] = SmLog.memorySummary()
        try {
            val sf = StatFs(context.filesDir.absolutePath)
            info["存储"] = "可用 ${SmLog.formatBytes(sf.availableBytes)} / 总计 ${SmLog.formatBytes(sf.totalBytes)}"
        } catch (_: Throwable) {
        }
        info["当前引擎"] = if (extraEngineInfo.isBlank()) "（未选择）" else extraEngineInfo
        return info
    }

    /** 转写/切换引擎时更新导出头部的“当前引擎”一行。 */
    fun setEngineInfo(text: String) {
        extraEngineInfo = text
        appContext?.let { SmLog.putInfo("当前引擎", text) }
    }

    fun refreshDynamicInfo() {
        appContext?.let {
            SmLog.putInfo("运行内存", SmLog.memorySummary())
        }
    }

    fun buildExportText(context: Context? = appContext): String {
        refreshDynamicInfo()
        val pkg = context?.packageName
        val note = if (pkg.isNullOrBlank()) null else null
        return SmLog.buildExportText(extraNote = note)
    }

    /** 复制全部日志到剪贴板（超过 Binder 上限时只保留末尾并注明）。返回实际复制的字符数。 */
    fun copyAll(context: Context): Int {
        val full = buildExportText(context)
        val text = limitForBinder(full)
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, text))
        SmLog.i("SmLog", "日志已复制到剪贴板，${text.length} 字符（完整 ${full.length} 字符）")
        return text.length
    }

    fun exportFileName(): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        return "声墨日志-$stamp.txt"
    }

    /** SAF 另存（ACTION_CREATE_DOCUMENT 返回的 uri）。 */
    @Throws(IOException::class)
    fun exportToUri(context: Context, uri: Uri): Long {
        val text = buildExportText(context)
        val bytes = text.toByteArray(Charsets.UTF_8)
        val out = context.contentResolver.openOutputStream(uri, "wt")
            ?: throw IOException("无法打开输出文件")
        out.use {
            it.write(bytes)
            it.flush()
        }
        SmLog.i("SmLog", "日志已另存为 TXT：${SmLog.formatBytes(bytes.size.toLong())}，目标=$uri")
        return bytes.size.toLong()
    }

    /** 系统分享面板分享日志文本（过大时截取末尾并在开头说明）。 */
    fun shareLog(context: Context, fullText: String = buildExportText(context)): Boolean {
        val text = limitForBinder(fullText)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "声墨运行日志")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        return try {
            context.startActivity(Intent.createChooser(intent, "分享运行日志").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            SmLog.i("SmLog", "已调起日志分享，${text.length} 字符")
            true
        } catch (t: Throwable) {
            SmLog.e("SmLog", "分享日志失败", t)
            false
        }
    }

    private fun limitForBinder(text: String): String {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size <= MAX_BINDER_TEXT_BYTES) return text
        val tail = String(bytes, bytes.size - MAX_BINDER_TEXT_BYTES, MAX_BINDER_TEXT_BYTES, Charsets.UTF_8)
        val nl = tail.indexOf('\n')
        val cut = if (nl >= 0) tail.substring(nl + 1) else tail
        return "…（完整日志共 ${SmLog.formatBytes(bytes.size.toLong())}，剪贴板/分享仅保留末尾约 ${SmLog.formatBytes(MAX_BINDER_TEXT_BYTES.toLong())}；完整内容请用「导出 TXT」）\n$cut"
    }
}
