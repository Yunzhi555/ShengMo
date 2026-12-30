package com.shengmo.audioscribe.core

/** 时间轴来源：引擎自带时间戳 > VAD 分段 > 标点二次切线性分时。 */
enum class TimeSource { ENGINE, VAD, SPLIT }

/** 一条字幕段（时间单位为毫秒）。 */
data class Segment(
    val startMs: Long,
    val endMs: Long,
    val text: String,
    val timeSource: TimeSource = TimeSource.VAD,
)
