package com.shengmo.audioscribe.core.subtitle

import com.shengmo.audioscribe.core.Segment
import com.shengmo.audioscribe.core.TimeSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleBuilderTest {

    @Test
    fun short_segment_keeps_times_and_source() {
        val raw = listOf(Segment(1000, 2600, "你好，世界。", TimeSource.VAD))
        val out = SubtitleBuilder.build(raw, SubtitleBuilder.Config(maxCharsPerCue = 30), 10_000)
        assertEquals(1, out.size)
        assertEquals(1000, out[0].startMs)
        assertEquals(2600, out[0].endMs)
        assertEquals("你好，世界。", out[0].text)
        assertEquals(TimeSource.VAD, out[0].timeSource)
    }

    @Test
    fun engine_timestamps_are_kept_when_within_limit() {
        val raw = listOf(
            Segment(500, 1200, "first sentence.", TimeSource.ENGINE),
            Segment(1300, 2500, "second sentence.", TimeSource.ENGINE),
        )
        val out = SubtitleBuilder.build(raw, SubtitleBuilder.Config(maxCharsPerCue = 30), 5000)
        assertEquals(2, out.size)
        assertTrue(out.all { it.timeSource == TimeSource.ENGINE })
        assertEquals(500, out[0].startMs)
        assertEquals(2500, out[1].endMs)
    }

    @Test
    fun long_text_is_split_at_punctuation_and_time_allocated_linearly() {
        val text = "今天天气非常好。我们一起去公园散步吧！然后回家吃晚饭，晚上再一起看一部电影。"
        val raw = listOf(Segment(0, 6000, text, TimeSource.VAD))
        val cfg = SubtitleBuilder.Config(maxCharsPerCue = 25)
        val out = SubtitleBuilder.build(raw, cfg, 6000)

        assertTrue("超长文本应被切成多片，实际 ${out.size}", out.size >= 2)
        for (seg in out) {
            assertTrue("每片字数 ${seg.text.length} 不应超过 25：${seg.text}", seg.text.length <= 25)
            assertTrue("切分片的时间来源应为 SPLIT", seg.timeSource == TimeSource.SPLIT)
        }
        // 拼接后与原文一致（允许切分点两侧空白被 trim）
        assertEquals(text.replace(" ", ""), out.joinToString("") { it.text }.replace(" ", ""))

        // 时间连续、单调、无重叠、不超总时长
        var prevEnd = 0L
        for (seg in out) {
            assertTrue("start 应 >= 上一片 end", seg.startMs >= prevEnd)
            assertTrue("end 应 > start", seg.endMs > seg.startMs)
            prevEnd = seg.endMs
        }
        assertEquals(6000L, out.last().endMs)
        assertEquals(0L, out.first().startMs)

        // 线性分时：每片时长 / 总时长 与 字数占比 基本一致（允许 1ms 取整误差）
        val totalChars = out.sumOf { it.text.length }
        for (seg in out) {
            val durRatio = (seg.endMs - seg.startMs).toDouble() / 6000.0
            val charRatio = seg.text.length.toDouble() / totalChars
            assertTrue(
                "片长占比 $durRatio 与字数占比 $charRatio 偏差过大：${seg.text}",
                kotlin.math.abs(durRatio - charRatio) < 0.02
            )
        }
    }

    @Test
    fun no_punctuation_falls_back_to_hard_cut() {
        val text = "啊".repeat(80)
        val out = SubtitleBuilder.build(listOf(Segment(0, 8000, text, TimeSource.VAD)), SubtitleBuilder.Config(maxCharsPerCue = 30), 8000)
        assertEquals(3, out.size)
        assertEquals(30, out[0].text.length)
        assertEquals(30, out[1].text.length)
        assertEquals(20, out[2].text.length)
        assertEquals(8000L, out.last().endMs)
    }

    @Test
    fun overlapping_and_out_of_order_input_is_normalized() {
        val raw = listOf(
            Segment(3000, 4500, "后一条", TimeSource.VAD),
            Segment(1000, 3500, "前一条", TimeSource.VAD),
            Segment(9000, 12000, "越过音频末尾", TimeSource.VAD),
        )
        val out = SubtitleBuilder.build(raw, SubtitleBuilder.Config(maxCharsPerCue = 30), 10_000)
        assertEquals(3, out.size)
        assertEquals("前一条", out[0].text)
        var prevEnd = 0L
        for (seg in out) {
            assertTrue(seg.startMs >= prevEnd)
            assertTrue(seg.endMs > seg.startMs)
            assertTrue("end ${seg.endMs} 不应越过音频时长 10000", seg.endMs <= 10_000)
            prevEnd = seg.endMs
        }
    }

    @Test
    fun empty_text_segments_are_dropped() {
        val out = SubtitleBuilder.build(
            listOf(Segment(0, 1000, "   ", TimeSource.VAD), Segment(1000, 2000, "保留", TimeSource.VAD)),
            SubtitleBuilder.Config(maxCharsPerCue = 30),
            3000,
        )
        assertEquals(1, out.size)
        assertEquals("保留", out[0].text)
    }

    @Test
    fun srt_output_is_valid_and_monotonic() {
        val segments = listOf(
            Segment(0, 1500, "第一句", TimeSource.VAD),
            Segment(1500, 3723, "第二句", TimeSource.VAD),
            Segment(3_723_456, 3_725_000, "第三句", TimeSource.ENGINE),
        )
        val srt = SubtitleFormats.toSrt(segments)
        val blocks = srt.trim().split("\n\n")
        assertEquals(3, blocks.size)
        assertEquals("1", blocks[0].lines()[0])
        assertEquals("00:00:00,000 --> 00:00:01,500", blocks[0].lines()[1])
        assertEquals("第一句", blocks[0].lines()[2])
        assertEquals("00:00:01,500 --> 00:00:03,723", blocks[1].lines()[1])
        assertEquals("2", blocks[1].lines()[0])
        assertEquals("01:02:03,456 --> 01:02:05,000", blocks[2].lines()[1])

        // 时间戳单调递增、互不重叠
        var prevEnd = -1L
        for (seg in segments) {
            assertTrue(seg.startMs >= prevEnd)
            assertTrue(seg.endMs > seg.startMs)
            prevEnd = seg.endMs
        }
        // 文本非空且不包含空块
        assertFalse(srt.contains("\n\n\n"))
    }

    @Test
    fun txt_output_is_one_sentence_per_line() {
        val txt = SubtitleFormats.toTxt(
            listOf(Segment(0, 1000, "第一句。", TimeSource.VAD), Segment(1000, 2000, "Second line.", TimeSource.VAD))
        )
        assertEquals("第一句。\nSecond line.\n", txt)
    }

    @Test
    fun clean_text_removes_zero_width_and_collapses_spaces() {
        val s = SubtitleBuilder.cleanText("  \uFEFF你\u200B好   世界\u200D  ")
        assertEquals("你好 世界", s)
    }
}
