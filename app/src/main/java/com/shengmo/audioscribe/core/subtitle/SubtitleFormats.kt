package com.shengmo.audioscribe.core.subtitle

import com.shengmo.audioscribe.core.Segment
import java.util.Locale

object SubtitleFormats {

    /** 生成 SRT：序号 + HH:MM:SS,mmm --> HH:MM:SS,mmm + 文本，空行分隔。 */
    fun toSrt(segments: List<Segment>): String {
        if (segments.isEmpty()) return ""
        val sb = StringBuilder(segments.size * 96)
        segments.forEachIndexed { index, seg ->
            sb.append(index + 1).append('\n')
            sb.append(formatTimestamp(seg.startMs)).append(" --> ").append(formatTimestamp(seg.endMs)).append('\n')
            sb.append(seg.text.trim()).append('\n')
            sb.append('\n')
        }
        return sb.toString().trimEnd('\n') + "\n"
    }

    /** 生成 TXT：每句一行。 */
    fun toTxt(segments: List<Segment>): String {
        if (segments.isEmpty()) return ""
        val sb = StringBuilder(segments.size * 48)
        for (seg in segments) {
            val t = seg.text.trim()
            if (t.isNotEmpty()) sb.append(t).append('\n')
        }
        return sb.toString()
    }

    fun formatTimestamp(ms: Long): String {
        val v = ms.coerceAtLeast(0L)
        val h = v / 3_600_000
        val m = (v % 3_600_000) / 60_000
        val s = (v % 60_000) / 1000
        val milli = v % 1000
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, milli)
    }

    /** 把 0.32s / 3.85s 这类毫秒值格式化成界面用的 [00:00:03.850] 样式。 */
    fun displayRange(startMs: Long, endMs: Long): String {
        return "[${formatTimestamp(startMs).replace(',', '.')} --> ${formatTimestamp(endMs).replace(',', '.')}]"
    }
}
