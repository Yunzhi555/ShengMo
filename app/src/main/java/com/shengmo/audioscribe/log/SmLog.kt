package com.shengmo.audioscribe.log

import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * 日志级别。按 ordinal 递增：DEBUG < INFO < WARN < ERROR。
 */
enum class SmLogLevel(val label: String) {
    DEBUG("DEBUG"),
    INFO("INFO"),
    WARN("WARN"),
    ERROR("ERROR");

    companion object {
        fun fromLabel(label: String): SmLogLevel? = values().firstOrNull { it.label == label.trim() }
    }
}

/**
 * 一条内存日志（供日志页展示）。
 * [throwableText] 为异常堆栈原文（未缩进），展示时自行排版。
 */
data class SmLogEntry(
    val timeMs: Long,
    val level: SmLogLevel,
    val tag: String,
    val message: String,
    val throwableText: String? = null,
)

/**
 * 外部镜像出口（例如 Android logcat）。text 是已经排版好的完整文本块（含换行）。
 */
fun interface SmLogSink {
    fun onLine(level: SmLogLevel, tag: String, text: String)
}

/**
 * 声墨运行日志核心（纯 Kotlin，无任何 Android 依赖，JVM 上可直接跑测试）。
 *
 * 特性：
 *  - 线程安全：所有写入/轮转/导出都在同一把锁内完成；
 *  - 内存环形缓冲：默认保留最近 2000 条，供日志页实时展示；
 *  - 文件落盘：默认写 filesDir/logs/shengmo.log，单文件 512KB，最多 3 个历史文件轮转；
 *  - 崩溃捕获：installUncaughtHandler() 会把未捕获异常写进日志并 flush，再交还系统默认处理；
 *  - 导出：buildExportText() 生成带设备信息与统计的 TXT 全文；writeExport(file) 直接写文件。
 *
 * 行格式（固定，勿随意改，云端校验脚本按此解析）：
 *   2026-12-29 14:45:01.123  INFO   [Tag] 消息
 *   2026-12-29 14:45:01.123  ERROR  [Tag] 消息
 *       at com.xxx.Foo.bar(Foo.kt:12)      <- 续行固定 4 空格缩进
 */
object SmLog {

    /** 导出格式版本，解析脚本按此识别。 */
    const val FORMAT_VERSION = 1
    const val LOG_FILE_NAME = "shengmo.log"
    /** 崩溃处理器同步落盘的最近一次未捕获异常（启动时读取一次后删除）。 */
    const val CRASH_FILE_NAME = "crash-last.txt"

    private const val DEFAULT_RING_CAPACITY = 2000
    private const val DEFAULT_MAX_FILE_BYTES = 512L * 1024L
    private const val DEFAULT_MAX_BACKUPS = 3
    private const val MAX_MESSAGE_CHARS = 8000
    private const val MAX_THROWABLE_CHARS = 12000

    private val ENTRY_LINE_REGEX =
        Regex("""^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}  (DEBUG|INFO |WARN |ERROR)  \[[^\]]+] """)

    private val ENTRY_PARSE_REGEX =
        Regex("""^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3})  (DEBUG|INFO |WARN |ERROR)  \[([^\]]+)] ?(.*)$""")

    private val lock = Any()

    private val dateTimeFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    }

    private var dir: File? = null
    private var writer: BufferedWriter? = null
    private var activeFile: File? = null
    private var activeBytes: Long = 0L
    private var maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES
    private var maxBackups: Int = DEFAULT_MAX_BACKUPS

    private val ring = ArrayDeque<SmLogEntry>()
    private var ringCapacity: Int = DEFAULT_RING_CAPACITY

    private val levelCounts = IntArray(SmLogLevel.values().size)
    private var totalWritten: Int = 0

    private val info = LinkedHashMap<String, String>()
    private var sink: SmLogSink? = null
    private var console: Boolean = true

    @Volatile
    private var initialized: Boolean = false

    @Volatile
    private var sessionStartMs: Long = 0L

    // ---------------------------------------------------------------- 初始化

    /**
     * 初始化日志系统，可重复调用（会关闭旧文件并重新指向 [dir]）。
     * 目录里已有日志会继续追加，不丢失上次运行的记录。
     */
    fun init(
        dir: File,
        console: Boolean = true,
        ringCapacity: Int = DEFAULT_RING_CAPACITY,
        maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
        maxBackups: Int = DEFAULT_MAX_BACKUPS,
    ) {
        synchronized(lock) {
            closeWriterLocked()
            this.dir = dir
            this.console = console
            this.ringCapacity = ringCapacity.coerceAtLeast(64)
            this.maxFileBytes = maxFileBytes.coerceAtLeast(1024L)
            this.maxBackups = maxBackups.coerceAtLeast(0)

            runCatching { if (!dir.exists()) dir.mkdirs() }

            val f = File(dir, LOG_FILE_NAME)
            activeFile = f
            activeBytes = if (f.exists()) f.length() else 0L
            if (activeBytes >= this.maxFileBytes && activeBytes > 0L) {
                rotateLocked()
            } else {
                openWriterLocked()
            }

            ring.clear()
            totalWritten = 0
            levelCounts.fill(0)
            sessionStartMs = System.currentTimeMillis()
            initialized = true
        }
    }

    fun isInitialized(): Boolean = initialized

    /** 设置导出头部信息（覆盖式，按传入顺序展示）。Android 侧传设备/应用信息。 */
    fun setInfo(map: Map<String, String>) {
        synchronized(lock) {
            info.clear()
            info.putAll(map)
        }
    }

    /** 更新/追加单条头部信息（例如切换引擎后刷新“当前引擎”）。 */
    fun putInfo(key: String, value: String) {
        synchronized(lock) {
            info[key] = value
        }
    }

    fun setSink(sink: SmLogSink?) {
        synchronized(lock) { this.sink = sink }
    }

    // ---------------------------------------------------------------- 写日志

    fun d(tag: String, message: String) = log(SmLogLevel.DEBUG, tag, message, null)

    fun i(tag: String, message: String) = log(SmLogLevel.INFO, tag, message, null)

    fun w(tag: String, message: String) = log(SmLogLevel.WARN, tag, message, null)

    fun e(tag: String, message: String, tr: Throwable? = null) =
        log(SmLogLevel.ERROR, tag, message, tr)

    fun log(level: SmLogLevel, tag: String, message: String, tr: Throwable? = null) {
        val safeTag = sanitizeTag(tag)
        val safeMsg = clamp(sanitizeMessage(message), MAX_MESSAGE_CHARS)
        val throwableText = tr?.let { clamp(stackTraceOf(it), MAX_THROWABLE_CHARS) }
        writeEntry(SmLogEntry(System.currentTimeMillis(), level, safeTag, safeMsg, throwableText))
    }

    /**
     * 记录一条带“附加详情文本”的日志（原样多行文本，如 native 崩溃 tombstone、ANR trace、
     * 上次运行崩溃的堆栈文件）。详情在纯文本里按 4 空格续行缩进展示。
     */
    fun logDetail(level: SmLogLevel, tag: String, message: String, detail: String?) {
        val safeTag = sanitizeTag(tag)
        val safeMsg = clamp(sanitizeMessage(message), MAX_MESSAGE_CHARS)
        val safeDetail = detail?.takeIf { it.isNotBlank() }?.let {
            clamp(it.replace("\r\n", "\n").trimEnd('\n'), MAX_THROWABLE_CHARS)
        }
        writeEntry(SmLogEntry(System.currentTimeMillis(), level, safeTag, safeMsg, safeDetail))
    }

    private fun writeEntry(entry: SmLogEntry) {
        val level = entry.level
        val safeTag = entry.tag
        val text = formatEntry(entry)

        synchronized(lock) {
            ring.addLast(entry)
            while (ring.size > ringCapacity) ring.removeFirst()
            levelCounts[level.ordinal]++
            totalWritten++

            sink?.let { s ->
                runCatching { s.onLine(level, safeTag, text) }
            }
            if (console) {
                println(text)
            }

            val w = writer
            if (w != null) {
                val lineBytes = text.toByteArray(Charsets.UTF_8).size + 1
                if (activeBytes > 0L && activeBytes + lineBytes > maxFileBytes) {
                    rotateLocked()
                }
                val w2 = writer
                if (w2 != null) {
                    try {
                        w2.write(text)
                        w2.write("\n")
                        w2.flush()
                        activeBytes += lineBytes
                    } catch (_: Throwable) {
                        // 写文件失败不能影响业务，直接停用文件日志，内存日志仍可用
                        closeWriterLocked()
                        writer = null
                    }
                }
            }
        }
    }

    /** 计时执行一段逻辑：成功记 INFO（耗时），失败记 ERROR（含堆栈）后原样抛出。 */
    inline fun <T> timed(tag: String, label: String, block: () -> T): T {
        val start = System.nanoTime()
        return try {
            val result = block()
            i(tag, "$label 完成，耗时 ${(System.nanoTime() - start) / 1_000_000} ms")
            result
        } catch (t: Throwable) {
            e(tag, "$label 失败，耗时 ${(System.nanoTime() - start) / 1_000_000} ms，错误=${t.javaClass.simpleName}: ${t.message}", t)
            throw t
        }
    }

    // ---------------------------------------------------------------- 读取与查询

    /**
     * 取内存日志快照。 [minLevel] 为最低级别（含），null 表示全部；[limit] 只取末尾 N 条。
     */
    fun snapshot(minLevel: SmLogLevel? = null, limit: Int = 600): List<SmLogEntry> {
        synchronized(lock) {
            val filtered = if (minLevel == null) {
                ring.toList()
            } else {
                ring.filter { it.level.ordinal >= minLevel.ordinal }
            }
            val from = (filtered.size - limit).coerceAtLeast(0)
            return filtered.subList(from, filtered.size).toList()
        }
    }

    /** 本次运行（自 init 起）记录的日志总条数。 */
    fun entryCount(): Int = synchronized(lock) { totalWritten }

    fun levelCounts(): Map<SmLogLevel, Int> = synchronized(lock) {
        SmLogLevel.values().associateWith { levelCounts[it.ordinal] }
    }

    fun sessionStartMs(): Long = sessionStartMs

    /** 当前正在写的日志文件（未初始化时为 null）。 */
    fun activeLogFile(): File? = synchronized(lock) { activeFile }

    /** 全部日志文件（含轮转备份）总字节数。 */
    fun totalFileBytes(): Long = synchronized(lock) {
        listLogFilesLocked().sumOf { it.length() }
    }

    // ---------------------------------------------------------------- 导出

    /**
     * 生成完整导出文本：头部（导出时间/设备信息/当前引擎/日志文件/本次运行统计）
     * + 日志正文（按时间顺序拼接所有轮转文件与当前文件）+ 尾部统计。
     *
     * @param title 导出的标题行
     * @param extraNote 追加到头部的补充说明（可为 null）
     */
    fun buildExportText(
        title: String = "声墨 ShengMo · 运行日志导出",
        extraNote: String? = null,
    ): String {
        val sb = StringBuilder(64 * 1024)
        synchronized(lock) {
            runCatching { writer?.flush() }

            val files = listLogFilesLocked()
            val totalBytes = files.sumOf { it.length() }
            val counts = SmLogLevel.values().joinToString(" / ") { "${it.label} ${levelCounts[it.ordinal]}" }

            sb.append("============================================================\n")
            sb.append(title).append('\n')
            sb.append("============================================================\n")
            sb.append("日志格式 : v").append(FORMAT_VERSION).append("（声墨运行日志，可直接文本打开）\n")
            sb.append("导出时间 : ").append(formatTime(System.currentTimeMillis())).append('\n')
            for ((k, v) in info) {
                sb.append(padKey(k)).append(": ").append(v).append('\n')
            }
            val logPath = activeFile?.absolutePath ?: "（未启用文件日志）"
            sb.append("日志文件 : ").append(logPath)
                .append("（当前 ").append(formatBytes(activeBytes))
                .append("，共 ").append(files.size).append(" 个文件 ")
                .append(formatBytes(totalBytes)).append("）\n")
            sb.append("本次运行 : ").append(
                if (sessionStartMs > 0L) formatTime(sessionStartMs) else "（未开始）"
            ).append(" 起，记录 ").append(totalWritten).append(" 条（").append(counts).append("）\n")
            if (!extraNote.isNullOrBlank()) {
                sb.append("补充说明 : ").append(extraNote.trim().replace("\n", "\n           ")).append('\n')
            }

            sb.append("------------------------------------------------------------\n")
            sb.append("【日志正文】\n")

            val body = StringBuilder()
            for (f in files) {
                val text = readTextFile(f)
                if (text.isNotEmpty()) {
                    body.append(text)
                    if (!text.endsWith("\n")) body.append('\n')
                }
            }
            if (body.isEmpty()) {
                // 文件日志不可用时退回内存日志，保证永远有内容可导出
                for (entry in ring) {
                    body.append(formatEntry(entry)).append('\n')
                }
            }
            if (body.isEmpty()) {
                body.append("（暂无日志）\n")
            }
            sb.append(body)

            sb.append("------------------------------------------------------------\n")
            sb.append("【导出统计】\n")
            sb.append("正文条目数 : ").append(countLogLines(body)).append('\n')
            sb.append("本次运行   : ").append(totalWritten).append(" 条（").append(counts).append("）\n")
            sb.append("日志文件数 : ").append(files.size).append(" 个（").append(formatBytes(totalBytes)).append("）\n")
            sb.append("导出字符数 : ").append(sb.length).append('\n')
            sb.append("============================================================\n")
        }
        return sb.toString()
    }

    /**
     * 把导出文本直接写入 [file]（UTF-8 无 BOM）。返回写入的文件。
     * 注意：写入完成后才记录“已导出”日志，所以该条不会出现在本次导出的文本里。
     */
    fun writeExport(file: File): File {
        val text = buildExportText()
        runCatching { file.parentFile?.mkdirs() }
        file.writeText(text, Charsets.UTF_8)
        i("SmLog", "日志已导出：${file.name}（${formatBytes(file.length())}）")
        return file
    }

    /** 清空全部日志文件与内存日志，随后写入一条“已清空”记录。 */
    fun clear() {
        synchronized(lock) {
            closeWriterLocked()
            val d = dir
            if (d != null) {
                runCatching {
                    d.listFiles()?.forEach { f ->
                        if (isLogFileName(f.name) || f.name == CRASH_FILE_NAME) f.delete()
                    }
                }
            }
            ring.clear()
            totalWritten = 0
            levelCounts.fill(0)
            activeBytes = 0L
            if (d != null) {
                activeFile = File(d, LOG_FILE_NAME)
                openWriterLocked()
            }
            sessionStartMs = System.currentTimeMillis()
        }
        i("SmLog", "日志已清空")
    }

    fun flush() {
        synchronized(lock) {
            runCatching { writer?.flush() }
        }
    }

    fun close() {
        synchronized(lock) {
            closeWriterLocked()
            initialized = false
        }
    }

    // ---------------------------------------------------------------- 崩溃捕获

    /**
     * 安装全局未捕获异常处理器：记录 CRASH 日志并落盘，然后交还给系统原有处理器
     * （Android 上就是让进程按正常流程崩溃，不改变崩溃表现，只是多留一份证据）。
     */
    fun installUncaughtHandler() {
        val current = Thread.getDefaultUncaughtExceptionHandler()
        if (current is SmCrashHandler) return
        Thread.setDefaultUncaughtExceptionHandler(SmCrashHandler(current))
    }

    private class SmCrashHandler(
        private val previous: Thread.UncaughtExceptionHandler?,
    ) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(t: Thread, e: Throwable) {
            try {
                val ts = System.currentTimeMillis()
                // 1) 先同步落盘一份崩溃文件（fd.sync，保证进程被杀也不丢）
                writeDurableCrash(ts, "thread=${t.name}\n" + stackTraceOf(e))
                // 2) 再写入常规日志（文件 + 内存环 + logcat 镜像）
                log(SmLogLevel.ERROR, "Crash", "未捕获异常，线程=${t.name}，进程即将退出", e)
                flush()
            } catch (_: Throwable) {
                // 崩溃路径里再出错就放弃
            }
            if (previous != null && previous !== this) {
                previous.uncaughtException(t, e)
            }
        }
    }

    // ---------------------------------------------------------------- 上次会话日志 / 崩溃恢复

    /**
     * 把上一次运行（含轮转备份）的日志尾部解析回内存环，排在当前会话日志之前。
     * 用于崩溃/被杀后重启时，日志页仍能看到上次运行的记录与堆栈。
     * 必须在本次会话写入第一条日志之前调用，否则会把本次日志也读进来。
     */
    fun loadPreviousIntoRing(maxEntries: Int = 400) {
        synchronized(lock) {
            val files = listLogFilesLocked()
            if (files.isEmpty()) return
            val tailLines = ArrayDeque<String>()
            val maxBytes = 256 * 1024
            var bytes = 0
            var stop = false
            for (f in files.asReversed()) {
                if (stop) break
                val text = readTextFile(f)
                if (text.isEmpty()) continue
                val lines = text.split('\n')
                for (i in lines.indices.reversed()) {
                    val line = lines[i]
                    if (line.isEmpty()) continue
                    tailLines.addFirst(line)
                    bytes += line.length + 1
                    if (bytes > maxBytes) {
                        stop = true
                        break
                    }
                }
            }
            if (tailLines.isEmpty()) return
            val parsed = ArrayList<SmLogEntry>()
            var curTime = 0L
            var curLevel = SmLogLevel.INFO
            var curTag = ""
            var curMsg = ""
            val detail = StringBuilder()
            var hasCur = false
            fun flushCur() {
                if (!hasCur) return
                parsed.add(
                    SmLogEntry(
                        curTime, curLevel, curTag, curMsg,
                        if (detail.isEmpty()) null else detail.toString().trimEnd('\n'),
                    )
                )
                detail.setLength(0)
                hasCur = false
            }
            val fmt = dateTimeFormat.get()!!
            for (line in tailLines) {
                val m = ENTRY_PARSE_REGEX.find(line)
                if (m != null) {
                    flushCur()
                    val ts = runCatching { fmt.parse(m.groupValues[1])?.time ?: 0L }.getOrDefault(0L)
                    curTime = ts
                    curLevel = SmLogLevel.fromLabel(m.groupValues[2].trim()) ?: SmLogLevel.INFO
                    curTag = m.groupValues[3]
                    curMsg = m.groupValues[4]
                    hasCur = true
                } else if (hasCur && line.startsWith("    ")) {
                    detail.append(line.removePrefix("    ")).append('\n')
                } else if (hasCur) {
                    // 无法识别的行（例如被截断的行）并入上一条的详情，尽量不丢信息
                    detail.append(line).append('\n')
                }
            }
            flushCur()
            if (parsed.isEmpty()) return
            val tail = if (parsed.size > maxEntries) parsed.subList(parsed.size - maxEntries, parsed.size) else parsed
            val merged = ArrayList<SmLogEntry>(tail.size + ring.size + 1)
            merged.addAll(tail)
            merged.add(
                SmLogEntry(
                    System.currentTimeMillis(), SmLogLevel.INFO, "Session",
                    "──── 以上为上次运行的日志，以下为本次运行 ────",
                )
            )
            merged.addAll(ring)
            ring.clear()
            ring.addAll(merged.takeLast(ringCapacity))
        }
    }

    /** 崩溃处理器同步落盘（FileDescriptor.sync），进程立刻死亡也不会丢。 */
    private fun writeDurableCrash(ts: Long, detail: String) {
        val d = dir ?: return
        runCatching {
            if (!d.exists()) d.mkdirs()
            val f = File(d, CRASH_FILE_NAME)
            FileOutputStream(f, false).use { out ->
                out.write((ts.toString() + "\n" + detail).toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
        }
    }

    /**
     * 取走并删除崩溃落盘文件（上次运行未捕获异常）。返回 (时间戳, 详情) 或 null。
     * 正常情况下与 ApplicationExitInfo 互为兜底。
     */
    fun takeDurableCrash(): Pair<Long, String>? {
        synchronized(lock) {
            val d = dir ?: return null
            val f = File(d, CRASH_FILE_NAME)
            if (!f.exists()) return null
            val raw = runCatching { f.readText(Charsets.UTF_8) }.getOrNull()
            runCatching { f.delete() }
            if (raw.isNullOrBlank()) return null
            val nl = raw.indexOf('\n')
            val ts = raw.substring(0, if (nl >= 0) nl else raw.length).trim().toLongOrNull() ?: 0L
            val detail = if (nl >= 0) raw.substring(nl + 1) else raw
            return ts to detail
        }
    }

    // ---------------------------------------------------------------- 格式化工具

    fun formatTime(ms: Long): String = dateTimeFormat.get()!!.format(Date(ms))

    fun formatBytes(bytes: Long): String {
        if (bytes < 0) return "0 B"
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    fun memorySummary(): String {
        val rt = Runtime.getRuntime()
        val used = rt.totalMemory() - rt.freeMemory()
        return "堆内存 已用 ${formatBytes(used)} / 已分配 ${formatBytes(rt.totalMemory())} / 上限 ${formatBytes(rt.maxMemory())}"
    }

    private fun formatEntry(e: SmLogEntry): String {
        val sb = StringBuilder(160)
        sb.append(formatTime(e.timeMs)).append("  ")
        sb.append(e.level.label.padEnd(5, ' ')).append("  [").append(e.tag).append("] ")
        sb.append(e.message.replace("\n", "\n    "))
        if (!e.throwableText.isNullOrEmpty()) {
            sb.append('\n')
            for (line in e.throwableText.split('\n')) {
                sb.append("    ").append(line).append('\n')
            }
            // 去掉末尾多余换行，保证整条日志以一个换行收尾
            sb.setLength(sb.length - 1)
        }
        return sb.toString()
    }

    private fun padKey(key: String): String {
        var width = 0
        for (ch in key) width += if (ch.code > 127) 2 else 1
        val target = 10
        return key + " ".repeat((target - width).coerceAtLeast(1))
    }

    private fun sanitizeTag(tag: String): String {
        val t = tag.trim().replace(Regex("""\s+"""), "_").replace("]", ")").replace("[", "(")
        return if (t.isEmpty()) "App" else t.take(24)
    }

    private fun sanitizeMessage(message: String): String {
        return message.replace("\r\n", "\n").replace('\r', '\n')
            .replace("\u0000", "")
            .trimEnd('\n')
    }

    private fun clamp(s: String, max: Int): String {
        if (s.length <= max) return s
        return s.substring(0, max) + "…(已截断，原长度 ${s.length})"
    }

    private fun stackTraceOf(t: Throwable): String {
        val sw = StringWriter()
        val pw = PrintWriter(sw)
        t.printStackTrace(pw)
        pw.flush()
        return sw.toString().replace("\r\n", "\n").trimEnd('\n')
    }

    private fun countLogLines(text: CharSequence): Int {
        var count = 0
        var start = 0
        val len = text.length
        while (start < len) {
            var end = start
            while (end < len && text[end] != '\n') end++
            if (ENTRY_LINE_REGEX.containsMatchIn(text.subSequence(start, end))) count++
            start = end + 1
        }
        return count
    }

    // ---------------------------------------------------------------- 文件管理（均需持锁调用）

    private fun isLogFileName(name: String): Boolean =
        name == LOG_FILE_NAME || (name.startsWith("shengmo.") && name.endsWith(".log"))

    /** 按时间从旧到新返回全部日志文件：shengmo.N.log ... shengmo.1.log, shengmo.log */
    private fun listLogFilesLocked(): List<File> {
        val d = dir ?: return emptyList()
        val backups = runCatching {
            d.listFiles()?.filter { it.isFile && it.name.startsWith("shengmo.") && it.name.endsWith(".log") }
                ?.sortedByDescending { it.name.substringAfter("shengmo.").substringBefore('.').toIntOrNull() ?: 0 }
                ?: emptyList()
        }.getOrElse { emptyList() }
        val result = ArrayList<File>(backups.size + 1)
        result.addAll(backups)
        val active = File(d, LOG_FILE_NAME)
        if (active.exists()) result.add(active)
        return result
    }

    private fun readTextFile(f: File): String = runCatching {
        if (!f.exists() || f.length() == 0L) "" else f.readText(Charsets.UTF_8)
    }.getOrElse { "" }

    private fun openWriterLocked() {
        val f = activeFile ?: return
        runCatching { f.parentFile?.mkdirs() }
        runCatching {
            writer = BufferedWriter(
                OutputStreamWriter(FileOutputStream(f, true), Charsets.UTF_8),
                16 * 1024,
            )
            writer?.flush()
        }.onFailure {
            writer = null
        }
    }

    private fun closeWriterLocked() {
        val w = writer
        writer = null
        if (w != null) {
            runCatching { w.flush() }
            runCatching { w.close() }
        }
    }

    /** 轮转：shengmo.2.log -> shengmo.3.log ...，shengmo.log -> shengmo.1.log，然后新建 shengmo.log。 */
    private fun rotateLocked() {
        val d = dir ?: return
        closeWriterLocked()
        runCatching {
            for (i in maxBackups - 1 downTo 1) {
                val src = File(d, "shengmo.$i.log")
                val dst = File(d, "shengmo.${i + 1}.log")
                if (src.exists()) {
                    dst.delete()
                    src.renameTo(dst)
                }
            }
            val cur = File(d, LOG_FILE_NAME)
            if (maxBackups > 0 && cur.exists()) {
                val dst = File(d, "shengmo.1.log")
                dst.delete()
                cur.renameTo(dst)
            } else if (cur.exists()) {
                cur.delete()
            }
        }
        activeFile = File(d, LOG_FILE_NAME)
        activeBytes = 0L
        openWriterLocked()
    }
}
