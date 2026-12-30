package com.shengmo.audioscribe.domain

import com.shengmo.audioscribe.core.Lang
import com.shengmo.audioscribe.core.Segment

/** 一次转写的最终结果（也用于编辑后回写）。 */
data class TranscribeResult(
    val historyId: Long,
    val fileName: String,
    val lang: Lang,
    val effectiveLang: Lang?,
    val engineId: String,
    val engineName: String,
    val durationMs: Long,
    val elapsedMs: Long,
    val segments: List<Segment>,
    val srtText: String,
    val txtText: String,
    val format: String,
    val audioSizeBytes: Long,
    /** 用户在结果页手动导出的记录（如 `TXT · 下载/ShengMo/xxx.txt`），未导出时为空。 */
    val savedFiles: List<String> = emptyList(),
    /** 最近一次导出失败的提示，成功导出或未出错时为空。 */
    val exportMessage: String = "",
)

/** 界面观察的转写状态（进程内单例，配置变更/切页不丢）。 */
sealed interface TranscribeState {
    data object Idle : TranscribeState
    data class Running(
        val stage: String,
        val progress: Float,
        val etaMs: Long? = null,
        val partial: List<Segment> = emptyList(),
        val fileName: String = "",
    ) : TranscribeState

    data class Done(val result: TranscribeResult) : TranscribeState
    data class Error(val message: String) : TranscribeState
    data object Cancelled : TranscribeState
}
