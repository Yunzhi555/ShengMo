package com.shengmo.audioscribe.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class OutputNamesTest {

    @Test
    fun export_name_uses_source_base_and_timestamp() {
        val cal = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 29, 18, 4, 34)
            set(Calendar.MILLISECOND, 0)
        }
        val name = OutputNames.exportName("3f.m4a", "txt", cal.timeInMillis)
        assertEquals("3f_1229-180434.txt", name)
        val srt = OutputNames.exportName("录音 2026.12.29.m4a", "srt", cal.timeInMillis)
        assertEquals("录音 2026.12.29_1229-180434.srt", srt)
    }

    @Test
    fun export_name_sanitizes_illegal_chars_and_falls_back() {
        val cal = Calendar.getInstance().apply {
            set(2026, Calendar.JANUARY, 2, 3, 4, 5)
            set(Calendar.MILLISECOND, 0)
        }
        val t = cal.timeInMillis
        assertEquals("a_b_c_0102-030405.txt", OutputNames.exportName("a/b:c.txt", "txt", t))
        assertTrue(OutputNames.exportName(".txt", "txt", t).startsWith("声墨_0102-030405"))
        assertEquals("声墨输出", OutputNames.sanitizeFileName("   "))
        assertEquals("abc", OutputNames.sanitizeFileName("abc..."))
    }

    @Test
    fun unique_name_appends_suffix_on_collision() {
        assertEquals("a.txt", OutputNames.uniqueName("a.txt", emptySet()))
        assertEquals("a.txt", OutputNames.uniqueName("a.txt", setOf("b.txt")))
        assertEquals("a_2.txt", OutputNames.uniqueName("a.txt", setOf("a.txt")))
        assertEquals("a_3.txt", OutputNames.uniqueName("a.txt", setOf("a.txt", "a_2.txt")))
        assertEquals("noext_2", OutputNames.uniqueName("noext", setOf("noext")))
        // 第二个点属于名字的一部分：优先在最后一个点前加后缀
        assertEquals("a.b_2.txt", OutputNames.uniqueName("a.b.txt", setOf("a.b.txt")))
        assertFalse(OutputNames.uniqueName("a.txt", setOf("a.txt")) in setOf("a.txt"))
    }
}
