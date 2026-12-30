package com.shengmo.audioscribe.log

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SmLogTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var logDir: File

    @Before
    fun setUp() {
        logDir = File(tmp.root, "logs")
        SmLog.init(logDir, console = false, ringCapacity = 200, maxFileBytes = 64 * 1024, maxBackups = 2)
        SmLog.setInfo(mapOf("应用" to "声墨 测试", "设备" to "JUnit"))
    }

    @After
    fun tearDown() {
        SmLog.close()
    }

    @Test
    fun writes_entries_with_expected_line_format() {
        SmLog.d("Unit", "debug message")
        SmLog.i("Unit", "info message")
        SmLog.w("Unit", "warn message")
        SmLog.e("Unit", "error message", IllegalStateException("boom"))

        val snap = SmLog.snapshot(null, 100)
        assertEquals(4, snap.size)
        assertEquals(SmLogLevel.DEBUG, snap[0].level)
        assertEquals("Unit", snap[0].tag)
        assertEquals("error message", snap[3].message)
        assertTrue("异常文本应包含类名", snap[3].throwableText?.contains("IllegalStateException") == true)

        SmLog.flush()
        val text = SmLog.activeLogFile()!!.readText(Charsets.UTF_8)
        val lines = text.lines().filter { it.matches(Regex("^\\d{4}-.*")) }
        assertTrue("至少 4 行日志，实际 ${lines.size} 行", lines.size >= 4)
        // 行格式：yyyy-MM-dd HH:mm:ss.SSS  LEVEL  [Tag] message
        val regex = Regex("^\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3}  (DEBUG|INFO |WARN |ERROR)  \\[[^\\]]+] .+$")
        for (line in lines) {
            assertTrue("日志行格式不符：$line", regex.matches(line))
        }
        assertTrue(lines.any { it.contains("INFO   [Unit] info message") })
        assertTrue(lines.any { it.contains("ERROR  [Unit] error message") })
    }

    @Test
    fun snapshot_filters_by_min_level_and_limit() {
        for (i in 0 until 20) SmLog.d("T", "d$i")
        for (i in 0 until 5) SmLog.w("T", "w$i")
        SmLog.e("T", "e0")

        assertEquals(26, SmLog.snapshot(null, 100).size)
        assertEquals(6, SmLog.snapshot(SmLogLevel.WARN, 100).size)
        assertEquals(1, SmLog.snapshot(SmLogLevel.ERROR, 100).size)
        val tail = SmLog.snapshot(null, 3)
        assertEquals(3, tail.size)
        assertEquals("e0", tail.last().message)
    }

    @Test
    fun export_text_has_header_body_and_stats() {
        SmLog.i("Unit", "导出测试日志 A")
        SmLog.w("Unit", "导出测试日志 B")
        val text = SmLog.buildExportText(extraNote = "用户备注：复现步骤 1-2-3")

        assertTrue(text.contains("声墨 ShengMo · 运行日志导出"))
        assertTrue("导出头部应包含设备信息键值", Regex("(?m)^应用\\s+: 声墨 测试\\s*$").containsMatchIn(text))
        assertTrue(text.contains("补充说明 : 用户备注：复现步骤 1-2-3"))
        assertTrue(text.contains("【日志正文】"))
        assertTrue(text.contains("导出测试日志 A"))
        assertTrue(text.contains("导出测试日志 B"))
        assertTrue(text.contains("【导出统计】"))
        assertTrue(text.contains("正文条目数"))
        assertTrue(text.contains("日志格式 : v"))
    }

    @Test
    fun file_rotation_keeps_backups_and_limits_size() {
        // 重新用较小的上限初始化：每条约 90 字节，写 300 条足以触发多次轮转
        SmLog.init(logDir, console = false, ringCapacity = 200, maxFileBytes = 4096, maxBackups = 2)
        for (i in 0 until 300) {
            SmLog.i("Rotate", "轮转测试第 $i 条日志，填充内容 " + "x".repeat(40))
        }
        SmLog.flush()
        val files = logDir.listFiles()?.filter { it.name.startsWith("shengmo") && it.name.endsWith(".log") } ?: emptyList()
        assertTrue("应存在当前日志与备份，实际=${files.map { it.name }}", files.size in 2..3)
        val active = SmLog.activeLogFile()
        assertNotNull(active)
        assertTrue("当前日志不应超过上限太多（含单条超长容差）", active!!.length() <= 4096 + 512)
        assertTrue("轮转后仍能查到最近一条", SmLog.snapshot(null, 10).any { it.message.contains("第 299 条") })
    }

    @Test
    fun clear_removes_old_entries() {
        SmLog.i("T", "before clear")
        assertEquals(1, SmLog.snapshot(null, 10).size)
        SmLog.clear()
        SmLog.flush()
        val snap = SmLog.snapshot(null, 100)
        assertTrue("清空后应只剩清空记录", snap.none { it.message == "before clear" })
        val files = logDir.listFiles()?.filter { it.name.startsWith("shengmo") && it.name.endsWith(".log") } ?: emptyList()
        assertTrue("清空后备份文件应被删除", files.size <= 1)
    }

    @Test
    fun write_export_creates_utf8_file() {
        SmLog.i("T", "写文件测试")
        val out = File(tmp.root, "out/export.txt")
        SmLog.writeExport(out)
        assertTrue(out.exists())
        val text = out.readText(Charsets.UTF_8)
        assertTrue(text.contains("写文件测试"))
        assertTrue(text.startsWith("======"))
    }

    @Test
    fun timed_records_elapsed_and_exceptions() {
        val r = SmLog.timed("Perf", "模拟耗时") { Thread.sleep(15); 42 }
        assertEquals(42, r)
        assertTrue(SmLog.snapshot(null, 50).any { it.tag == "Perf" && it.message.contains("模拟耗时") })
        val failed = runCatching { SmLog.timed("Perf", "会抛异常") { throw IllegalStateException("x") } }
        assertTrue(failed.isFailure)
        assertTrue(SmLog.snapshot(SmLogLevel.WARN, 50).any { it.message.contains("会抛异常") })
    }

    @Test
    fun log_detail_round_trips_through_file_and_previous_ring() {
        val detail = "thread=main\njava.lang.RuntimeException: 模拟崩溃\n\tat com.shengmo.A.b(A.kt:1)\n\tat android.app.ActivityThread.main(ActivityThread.java:1)"
        SmLog.logDetail(SmLogLevel.ERROR, "Crash", "上次崩溃详情", detail)
        SmLog.flush()
        val text = SmLog.activeLogFile()!!.readText(Charsets.UTF_8)
        assertTrue("详情应写入文件", text.contains("上次崩溃详情"))
        assertTrue("详情多行应缩进 4 空格", text.contains("\n    thread=main\n"))

        // 模拟进程重启：重新 init（内存环清空）→ loadPreviousIntoRing 应把文件里的详情解析回来
        SmLog.init(logDir, console = false, ringCapacity = 200, maxFileBytes = 64 * 1024, maxBackups = 2)
        assertEquals(0, SmLog.snapshot(null, 10).size)
        SmLog.loadPreviousIntoRing(100)
        val e = SmLog.snapshot(null, 100).firstOrNull { it.tag == "Crash" && it.message == "上次崩溃详情" }
        assertNotNull("重启后应能从文件恢复详情条目", e)
        assertEquals("详情内容应原样恢复", detail, e!!.throwableText)
    }

    @Test
    fun load_previous_logs_into_ring_after_restart() {
        SmLog.i("Old", "上一次运行的普通日志")
        SmLog.e("Old", "上一次运行的错误", IllegalStateException("old-boom"))
        SmLog.flush()

        SmLog.init(logDir, console = false, ringCapacity = 200, maxFileBytes = 64 * 1024, maxBackups = 2)
        assertEquals("重新 init 后内存环为空", 0, SmLog.snapshot(null, 10).size)
        SmLog.loadPreviousIntoRing(100)
        val snap = SmLog.snapshot(null, 200)
        assertTrue("应恢复上次运行的 INFO 日志", snap.any { it.tag == "Old" && it.message == "上一次运行的普通日志" })
        assertTrue("应恢复上次运行的错误堆栈", snap.any { it.tag == "Old" && it.throwableText?.contains("old-boom") == true })
        assertTrue("应有“以上为上次运行的日志”分隔条", snap.any { it.message.contains("以上为上次运行的日志") })

        // 新会话日志应排在分隔条之后（不能被再次 load 覆盖）
        SmLog.i("New", "本次运行的日志")
        val snap2 = SmLog.snapshot(null, 200)
        assertTrue(snap2.last().tag == "New")
    }

    @Test
    fun durable_crash_file_round_trip() {
        assertEquals("没有崩溃文件时返回 null", null, SmLog.takeDurableCrash())
        val crashFile = File(logDir, SmLog.CRASH_FILE_NAME)
        crashFile.writeText("1767000000123\nthread=main\njava.lang.RuntimeException: boom\n\tat A.b(A.kt:1)", Charsets.UTF_8)

        val got = SmLog.takeDurableCrash()
        assertNotNull("应读到崩溃落盘文件", got)
        assertEquals(1767000000123L, got!!.first)
        assertTrue(got.second.contains("java.lang.RuntimeException: boom"))
        assertTrue("读取后应删除崩溃文件", !crashFile.exists())
        assertEquals("再次读取应为 null", null, SmLog.takeDurableCrash())
    }

    @Test
    fun clear_also_removes_crash_file() {
        val crashFile = File(logDir, SmLog.CRASH_FILE_NAME)
        crashFile.writeText("1\nx", Charsets.UTF_8)
        SmLog.clear()
        assertTrue("清空日志时崩溃落盘文件也应删除", !crashFile.exists())
    }
}
