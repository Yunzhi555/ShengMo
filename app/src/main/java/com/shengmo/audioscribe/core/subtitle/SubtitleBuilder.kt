package com.shengmo.audioscribe.core.subtitle

import com.shengmo.audioscribe.core.Segment
import com.shengmo.audioscribe.core.TimeSource
import kotlin.math.roundToLong

/**
 * 把“原始分段”（来自引擎时间戳或 VAD 分段）整理成最终字幕条目：
 *
 * 时间优先级：引擎时间戳 → VAD 分段 → 标点二次切线性分时。
 *  - 若上游给的是引擎自带时间戳（ENGINE），保留其边界，仅在超长时按标点二次切并线性分时；
 *  - 若上游是 VAD 分段（VAD），段内若超过 maxCharsPerCue 字，先按标点（。！？!?；;，,、）切分，
 *    没有标点则按 maxCharsPerCue 硬切；切出的每片时间按字符数在段内线性分配；
 *  - 最终保证：全部条目按时间排序、单调递增、互不重叠、不越过音频总时长。
 */
object SubtitleBuilder {

    data class Config(
        val maxCharsPerCue: Int = 30,
        val minCharsPerCue: Int = 25,
        val minCueDurationMs: Long = 120L,
    ) {
        init {
            require(maxCharsPerCue in 10..120) { "maxCharsPerCue 不合理: $maxCharsPerCue" }
        }
    }

    private val STRONG_PUNCT = charArrayOf('。', '！', '？', '!', '?', '；', ';', '.')
    private val WEAK_PUNCT = charArrayOf('，', ',', '、', '：', ':')
    private val ALL_PUNCT = STRONG_PUNCT + WEAK_PUNCT

    fun build(
        raw: List<Segment>,
        config: Config = Config(),
        audioDurationMs: Long = 0L,
    ): List<Segment> {
        val sorted = raw.sortedBy { it.startMs }
        val result = ArrayList<Segment>(sorted.size * 2 + 4)
        for (seg in sorted) {
            val text = cleanText(seg.text)
            if (text.isEmpty()) continue
            var start = seg.startMs.coerceAtLeast(0L)
            if (audioDurationMs > 0L) start = start.coerceAtMost(audioDurationMs)
            var end = seg.endMs.coerceAtLeast(start)
            if (audioDurationMs > 0L) end = end.coerceAtMost(audioDurationMs)
            if (end - start < config.minCueDurationMs) {
                end = (start + config.minCueDurationMs).let { if (audioDurationMs > 0L) it.coerceAtMost(audioDurationMs) else it }
            }
            if (end <= start) {
                // 音频已到末尾且没有时长可用，跳过
                continue
            }
            if (text.length <= config.maxCharsPerCue) {
                result.add(Segment(start, end, text, seg.timeSource))
            } else {
                val pieces = splitText(text, config.maxCharsPerCue)
                if (pieces.size <= 1) {
                    result.add(Segment(start, end, text, seg.timeSource))
                } else {
                    val totalChars = pieces.sumOf { it.length }.toDouble().coerceAtLeast(1.0)
                    var cum = 0
                    var prevEnd = start
                    for ((i, piece) in pieces.withIndex()) {
                        cum += piece.length
                        val boundary = if (i == pieces.lastIndex) {
                            end
                        } else {
                            start + ((end - start) * (cum / totalChars)).roundToLong()
                        }
                        val s = prevEnd
                        val e = boundary.coerceIn(s + 1, end)
                        result.add(Segment(s, e, piece, TimeSource.SPLIT))
                        prevEnd = e
                    }
                }
            }
        }
        return normalize(result, config, audioDurationMs)
    }

    /** 去掉首尾空白与零宽字符，压缩连续空白（保留句内正常空格）。 */
    fun cleanText(text: String): String {
        val sb = StringBuilder(text.length)
        var lastSpace = false
        for (ch in text) {
            if (ch == '\uFEFF' || ch == '\u200B' || ch == '\u200C' || ch == '\u200D') continue
            if (ch.isWhitespace()) {
                if (!lastSpace) sb.append(' ')
                lastSpace = true
            } else {
                sb.append(ch)
                lastSpace = false
            }
        }
        return sb.toString().trim()
    }

    /**
     * 按标点把超长文本切成不超过 maxChars 的片段：
     * 优先在强标点后切，其次弱标点；都找不到时按 maxChars 硬切。
     * 标点跟随前一片，不会产生只有标点的片段。
     */
    fun splitText(text: String, maxChars: Int): List<String> {
        val src = text.trim()
        if (src.length <= maxChars) return listOf(src)
        val out = ArrayList<String>()
        var offset = 0
        while (offset < src.length) {
            val remaining = src.length - offset
            if (remaining <= maxChars) {
                val tail = src.substring(offset).trim()
                if (tail.isNotEmpty()) out.add(tail)
                break
            }
            val windowEnd = offset + maxChars
            var cut = -1
            // 优先强标点
            for (i in windowEnd - 1 downTo offset + 1) {
                if (src[i] in STRONG_PUNCT && i + 1 < src.length && !src[i + 1].isWhitespacePunct()) {
                    cut = i + 1
                    break
                }
            }
            if (cut < 0) {
                for (i in windowEnd - 1 downTo offset + 1) {
                    if (src[i] in WEAK_PUNCT) {
                        cut = i + 1
                        break
                    }
                }
            }
            if (cut < 0) {
                // 无标点：尽量在空格处断，避免切断英文单词
                for (i in windowEnd downTo offset + 1) {
                    if (src[i - 1] == ' ') {
                        cut = i
                        break
                    }
                }
            }
            if (cut < 0 || cut <= offset) {
                cut = windowEnd.coerceAtMost(src.length)
                // 避免把代理对切开
                if (cut < src.length && cut > offset && src[cut - 1].isHighSurrogate()) cut -= 1
            }
            val piece = src.substring(offset, cut).trim()
            if (piece.isNotEmpty()) out.add(piece)
            offset = cut
            while (offset < src.length && src[offset] == ' ') offset++
        }
        return out
    }

    private fun Char.isWhitespacePunct(): Boolean = this == ' ' || this == '\t'

    /** 全局收尾：排序、去重叠、保证 start<end、限制总时长。 */
    private fun normalize(items: List<Segment>, config: Config, audioDurationMs: Long): List<Segment> {
        if (items.isEmpty()) return emptyList()
        val sorted = items.sortedBy { it.startMs }
        val out = ArrayList<Segment>(sorted.size)
        var prevEnd = 0L
        for (i in sorted.indices) {
            val cur = sorted[i]
            var start = cur.startMs.coerceAtLeast(prevEnd).coerceAtLeast(0L)
            var end = cur.endMs.coerceAtLeast(start + 1L)
            val nextStart = if (i + 1 < sorted.size) sorted[i + 1].startMs else Long.MAX_VALUE
            if (end > nextStart && nextStart > start) end = nextStart
            if (audioDurationMs > 0L) {
                if (start >= audioDurationMs) continue
                if (end > audioDurationMs) end = audioDurationMs
            }
            if (end <= start) {
                end = start + minOf(config.minCueDurationMs, 1L) + 1L
                if (audioDurationMs > 0L && end > audioDurationMs) end = audioDurationMs
                if (end <= start) continue
            }
            out.add(cur.copy(startMs = start, endMs = end))
            prevEnd = end
        }
        return out
    }
}
