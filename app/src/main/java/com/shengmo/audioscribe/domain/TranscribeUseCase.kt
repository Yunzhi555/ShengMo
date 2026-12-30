package com.shengmo.audioscribe.domain

import android.content.Context
import android.net.Uri
import com.k2fsa.sherpa.onnx.SpeechSegment
import com.shengmo.audioscribe.core.Lang
import com.shengmo.audioscribe.core.Segment
import com.shengmo.audioscribe.core.TimeSource
import com.shengmo.audioscribe.core.asr.EngineCache
import com.shengmo.audioscribe.core.asr.EngineRegistry
import com.shengmo.audioscribe.core.asr.LidDetector
import com.shengmo.audioscribe.core.asr.ModelFiles
import com.shengmo.audioscribe.core.audio.AudioDecoder
import com.shengmo.audioscribe.core.audio.AudioFormatException
import com.shengmo.audioscribe.core.audio.WavReader
import com.shengmo.audioscribe.core.subtitle.SubtitleBuilder
import com.shengmo.audioscribe.core.subtitle.SubtitleFormats
import com.shengmo.audioscribe.core.vad.SileroVad
import com.shengmo.audioscribe.data.ApiSettings
import com.shengmo.audioscribe.data.db.HistoryEntity
import com.shengmo.audioscribe.data.db.HistoryRepository
import com.shengmo.audioscribe.data.model.ModelManager
import com.shengmo.audioscribe.log.SmLog
import com.shengmo.audioscribe.log.SmLogAndroid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import kotlin.math.min

/** 一次转写请求（前台服务通过 Intent 传递后还原成它）。 */
data class TranscribeRequest(
    val uri: Uri,
    val fileName: String,
    val sizeBytes: Long,
    val lang: Lang,
    val engineId: String,
    val srtChars: Int,
    val threads: Int,
)

/** 业务流程可预期的错误（直接展示给用户，不需要附带堆栈）。 */
class TranscribeException(message: String, cause: Throwable? = null) : Exception(message, cause)

sealed interface TranscribeOutcome {
    data class Success(val result: TranscribeResult) : TranscribeOutcome
    data class Failure(val message: String) : TranscribeOutcome
    data object Cancelled : TranscribeOutcome
}

/**
 * 转写主流程编排（离线）：
 *   解码重采样(16k 单声道 PCM16) → Silero VAD 切段 → [自动时] LID 判语种 →
 *   逐段 SenseVoice/Whisper 识别 → 引擎时间戳优先 / VAD 分段 / 标点二次切线性分时 →
 *   生成 SRT+TXT → 写入导出文件 → 记录 Room 历史。
 *
 * 状态放在进程内单例 [state] 里，Activity 重建/切页都能继续观察；任务本身跑在前台服务里。
 */
object TranscribeUseCase {

    const val SAMPLE_RATE = 16000
    private const val VAD_MODEL_ID = "silero-vad"
    private const val LID_MODEL_ID = "lid-whisper-tiny-int8"
    private const val PREVIEW_LIMIT = 80
    private const val LID_MAX_SECONDS = 20
    private const val LID_MIN_SAMPLES = 8000 // 至少 0.5s 才尝试判语种

    private val _state = MutableStateFlow<TranscribeState>(TranscribeState.Idle)
    val state: StateFlow<TranscribeState> = _state

    /** 任务结束（完成/失败/取消）后回到空闲，仅清 UI 状态。 */
    fun reset() {
        if (_state.value !is TranscribeState.Running) _state.value = TranscribeState.Idle
    }

    /** 编辑字幕/重新导出后，把更新过的结果回写到界面状态（仅当当前处于完成态）。 */
    fun updateResult(result: TranscribeResult) {
        if (_state.value is TranscribeState.Done) _state.value = TranscribeState.Done(result)
    }

    /**
     * 强制设置状态：供 [com.shengmo.audioscribe.service.TranscribeRunner] 在取消或未预期异常兜底时使用。
     * 已经完成的结果不会被取消/错误覆盖。
     */
    fun forceState(state: TranscribeState) {
        val cur = _state.value
        if (cur is TranscribeState.Done && state !is TranscribeState.Done) return
        _state.value = state
        SmLog.i("Transcribe", "状态被设为 ${state.javaClass.simpleName}${(state as? TranscribeState.Error)?.let { "：${it.message}" } ?: ""}")
    }

    fun workDir(context: Context): File = File(context.applicationContext.filesDir, "work").apply { mkdirs() }

    fun wavFile(context: Context): File = File(workDir(context), "audio16k.wav")

    suspend fun run(context: Context, req: TranscribeRequest): TranscribeOutcome {
        val appCtx = context.applicationContext
        val job = currentCoroutineContext()[Job]
        val t0 = System.currentTimeMillis()
        val wavFile = wavFile(appCtx)
        var effectiveLang: Lang? = null
        SmLog.i("Transcribe", "========== 新任务开始 ==========")
        SmLog.i(
            "Transcribe",
            "输入：${req.fileName}（${SmLog.formatBytes(req.sizeBytes)}）｜语言=${req.lang.label}｜引擎=${req.engineId}" +
                "｜线程=${req.threads}｜SRT字数=${req.srtChars}"
        )

        fun emit(stage: String, progress: Float, etaMs: Long?, partial: List<Segment> = emptyList()) {
            _state.value = TranscribeState.Running(
                stage = stage,
                progress = progress.coerceIn(0f, 1f),
                etaMs = etaMs,
                partial = partial,
                fileName = req.fileName,
            )
        }

        try {
            val isApi = req.engineId == ApiSettings.ENGINE_ID
            emit(if (isApi) "检查 API 配置…" else "检查模型…", 0.01f, null)

            // ---------------------------------------------------------- 1. 引擎就绪检查（本地模型 / API 配置）
            val engineDir: File
            if (isApi) {
                val api = ApiSettings.activeProfile()
                    ?: throw TranscribeException("尚未配置 API 转写：请到「引擎与模型 → API 转写」填写接口地址、API Key 与模型")
                api.validationError()?.let { throw TranscribeException("API 配置不完整：$it") }
                engineDir = File(appCtx.filesDir, "api")
                SmLog.i("Transcribe", "API 模式：${api.name}（${api.protocolShortLabel} · ${api.model} · ${api.baseUrl}）")
            } else {
                val dir = ModelManager.resolveEngineDir(req.engineId)
                    ?: throw TranscribeException("找不到引擎「${EngineRegistry.displayNameOf(req.engineId)}」对应的模型目录，请到「引擎与模型」页重新选择引擎")
                validateEngineDir(req.engineId, dir)
                engineDir = dir
            }
            val vadSpec = ModelManager.specById(VAD_MODEL_ID)
                ?: throw TranscribeException("模型清单缺少 Silero VAD 条目（models.json 异常）")
            val vadDir = ModelManager.dirFor(vadSpec)
            val vadFile = ModelFiles.onnx(vadDir, "silero_vad.onnx", listOf("silero", "vad"))
            if (!vadFile.exists()) {
                throw TranscribeException("Silero VAD 模型未就绪，请到「引擎与模型」页恢复默认模型后重试")
            }
            if (isApi) {
                SmLog.i("Transcribe", "API 配置检查通过（VAD 仍需本地模型）：vad=${vadFile.absolutePath}")
            } else {
                SmLog.i("Transcribe", "模型检查通过：engineDir=${engineDir.absolutePath}，vad=${vadFile.absolutePath}")
            }

            // ---------------------------------------------------------- 2. 解码 + 重采样
            emit("解码音频…", 0.02f, null)
            val decode = try {
                AudioDecoder.decodeToWav16k(appCtx, req.uri, req.fileName, wavFile) { p, msg ->
                    emit("解码音频… $msg", 0.02f + p.coerceIn(0f, 1f) * 0.13f, null)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: AudioFormatException) {
                throw TranscribeException(e.message ?: "音频解码失败", e)
            }
            if (decode.durationMs <= 0L) throw TranscribeException("音频为空（时长 0 秒），无法转写")
            SmLog.i(
                "Transcribe",
                "解码完成：${decode.sourceSampleRate}Hz/${decode.sourceChannels}ch/${decode.format} → 16kHz 单声道 PCM16，" +
                    "时长 ${fmtSec(decode.durationMs)}，输出 ${decode.outputSamples} 采样，耗时 ${decode.decodeMs} ms"
            )

            // ---------------------------------------------------------- 3. VAD 切段
            emit("检测人声片段（VAD）…", 0.16f, null)
            val wavInfo = WavReader.parse(wavFile)
            val vadSegs = runVad(vadFile, wavFile, wavInfo, job) { p ->
                emit("检测人声片段（VAD ${(p * 100).toInt()}%）…", 0.16f + p * 0.14f, null)
            }
            if (vadSegs.isEmpty()) {
                throw TranscribeException("未检测到有效人声（音频可能是纯音乐、静音或音量过低），未生成字幕")
            }
            val totalSpeechMs = vadSegs.sumOf { it.samples.size.toLong() * 1000L / SAMPLE_RATE }.coerceAtLeast(1L)
            SmLog.i(
                "Transcribe",
                "VAD 完成：检出 ${vadSegs.size} 段人声，语音总时长 ${fmtSec(totalSpeechMs)}（占音频 ${"%.1f".format(Locale.US, totalSpeechMs * 100.0 / decode.durationMs)}%）"
            )

            // ---------------------------------------------------------- 4. 语种识别（仅自动）
            var lang = req.lang
            if (req.lang == Lang.AUTO && !isApi) {
                emit("识别语种…", 0.30f, null)
                lang = detectLanguage(appCtx, wavFile, wavInfo, vadSegs)
                effectiveLang = lang
                emit("识别语种… 判定为${lang.label}", 0.31f, null)
            } else if (req.lang == Lang.AUTO) {
                // API 模式：语种交给服务端自动识别（Whisper / Qwen3-ASR 均支持），不额外跑本地 LID
                effectiveLang = null
                emit("识别语种… 由 API 自动识别", 0.30f, null)
            } else {
                effectiveLang = req.lang
            }

            // ---------------------------------------------------------- 5. 加载引擎
            emit("加载识别引擎…", 0.31f, null)
            val engine = EngineCache.obtain(appCtx, req.engineId, engineDir, req.threads)
            SmLogAndroid.setEngineInfo(if (isApi) "${engine.displayName}（API 模式）" else "${engine.displayName}（线程 ${req.threads}）")
            SmLog.i("Transcribe", "使用引擎：${engine.displayName}，语种=${lang.label}，线程=${req.threads}")

            // ---------------------------------------------------------- 6. 逐段识别
            val raw = ArrayList<Segment>(vadSegs.size)
            val transcribeStart = System.currentTimeMillis()
            var doneSpeechMs = 0L
            var failedSegs = 0
            var emptySegs = 0
            for ((idx, vs) in vadSegs.withIndex()) {
                if (job != null && !job.isActive) throw CancellationException()
                val segStartMs = vs.start.toLong() * 1000L / SAMPLE_RATE
                val segDurMs = vs.samples.size.toLong() * 1000L / SAMPLE_RATE
                val clip = readPcm16(wavFile, wavInfo, vs.start.toLong(), vs.samples.size).let {
                    if (it.isNotEmpty()) it else vs.samples
                }
                try {
                    val out = engine.transcribeSamples(clip, lang)
                    var added = 0
                    for (s in out) {
                        val text = s.text.trim()
                        if (text.isEmpty()) continue
                        val absStart = (segStartMs + s.startMs).coerceIn(segStartMs, segStartMs + segDurMs)
                        val absEnd = (segStartMs + s.endMs).coerceIn(absStart + 1L, segStartMs + segDurMs)
                        raw.add(Segment(absStart, absEnd, text, s.timeSource))
                        added++
                    }
                    if (added == 0) emptySegs++
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    failedSegs++
                    SmLog.e("Transcribe", "第 ${idx + 1}/${vadSegs.size} 段识别异常（${segStartMs}ms 起，${segDurMs}ms 长），已跳过", t)
                }
                doneSpeechMs += segDurMs
                val frac = (doneSpeechMs.toFloat() / totalSpeechMs).coerceIn(0f, 1f)
                val elapsed = System.currentTimeMillis() - transcribeStart
                val eta = if (doneSpeechMs > 0 && doneSpeechMs < totalSpeechMs) {
                    (elapsed * (totalSpeechMs - doneSpeechMs) / doneSpeechMs).coerceAtLeast(0L)
                } else {
                    null
                }
                emit(
                    (if (isApi) "API 识别中" else "识别中") + " ${idx + 1}/${vadSegs.size} 段…",
                    0.32f + frac * 0.58f,
                    eta,
                    raw.takeLast(PREVIEW_LIMIT),
                )
            }
            if (failedSegs > 0) {
                SmLog.w("Transcribe", "本次有 $failedSegs 段识别异常被跳过，空文本段 $emptySegs 个")
            }
            if (raw.isEmpty()) {
                throw TranscribeException(
                    if (failedSegs > 0) "所有语音段识别均失败（$failedSegs 段异常），请到「设置 → 运行日志」导出日志排查，或尝试更换引擎/模型"
                    else "未识别出任何文字内容（引擎返回为空），请确认音频中有清晰人声"
                )
            }
            SmLog.i("Transcribe", "识别阶段完成：${raw.size} 条原始文本，耗时 ${System.currentTimeMillis() - transcribeStart} ms（人均实时率 ${"%.2f".format(Locale.US, (System.currentTimeMillis() - transcribeStart).toDouble() / decode.durationMs.coerceAtLeast(1L))}）")

            // ---------------------------------------------------------- 7. 字幕整理（切分 + 时间轴）
            emit("整理字幕与时间轴…", 0.91f, null, raw.takeLast(PREVIEW_LIMIT))
            val config = SubtitleBuilder.Config(
                maxCharsPerCue = req.srtChars,
                minCharsPerCue = (req.srtChars - 5).coerceAtLeast(10),
            )
            val segments = SubtitleBuilder.build(raw, config, decode.durationMs)
            if (segments.isEmpty()) throw TranscribeException("字幕整理后条目为空，请重试或更换引擎")
            val srcStat = TimeSource.values().joinToString(" / ") { ts -> "$ts=${segments.count { it.timeSource == ts }}" }
            SmLog.i(
                "Transcribe",
                "字幕整理完成：${raw.size} 条 → ${segments.size} 条（${srcStat}），每条字数 ${segments.minOf { it.text.length }}~${segments.maxOf { it.text.length }}，" +
                    "时间范围 ${segments.first().startMs}~${segments.last().endMs} ms，音频总长 ${decode.durationMs} ms"
            )
            if (segments.last().endMs > decode.durationMs) {
                SmLog.w("Transcribe", "字幕结束时间 ${segments.last().endMs} ms 超过音频时长 ${decode.durationMs} ms（已由整理器截断）")
            }

            // 两种格式都生成并随结果/历史保存；导出由用户在结果页点「导出为 TXT / 导出为 SRT」手动触发
            val srtText = SubtitleFormats.toSrt(segments)
            val txtText = SubtitleFormats.toTxt(segments)

            // ---------------------------------------------------------- 8. 历史记录
            emit("保存历史记录…", 0.96f, null, segments.takeLast(PREVIEW_LIMIT))
            val elapsed = System.currentTimeMillis() - t0
            val entity = HistoryEntity(
                fileName = req.fileName,
                language = lang.label,
                engineId = engine.id,
                engineName = engine.displayName,
                createdAt = System.currentTimeMillis(),
                durationMs = decode.durationMs,
                elapsedMs = elapsed,
                cueCount = segments.size,
                status = HistoryEntity.STATUS_DONE,
                srtText = srtText,
                txtText = txtText,
                errorMessage = "",
            )
            val historyId = HistoryRepository.insert(appCtx, entity)
            SmLog.i(
                "Transcribe",
                "任务完成：历史 id=$historyId，共 ${segments.size} 条字幕，总耗时 ${elapsed} ms（未自动导出，等待用户在结果页选择导出 TXT / SRT）"
            )

            val result = TranscribeResult(
                historyId = historyId,
                fileName = req.fileName,
                lang = req.lang,
                effectiveLang = effectiveLang,
                engineId = engine.id,
                engineName = engine.displayName,
                durationMs = decode.durationMs,
                elapsedMs = elapsed,
                segments = segments,
                srtText = srtText,
                txtText = txtText,
                format = decode.format,
                audioSizeBytes = req.sizeBytes,
            )
            _state.value = TranscribeState.Done(result)
            return TranscribeOutcome.Success(result)
        } catch (e: CancellationException) {
            SmLog.w("Transcribe", "任务被取消（已进行 ${System.currentTimeMillis() - t0} ms）")
            _state.value = TranscribeState.Cancelled
            throw e
        } catch (e: TranscribeException) {
            SmLog.e("Transcribe", "任务失败：${e.message}", e)
            fail(appCtx, req, e.message ?: "转写失败", t0)
            return TranscribeOutcome.Failure(e.message ?: "转写失败")
        } catch (t: Throwable) {
            val msg = when (t) {
                is OutOfMemoryError -> "内存不足：音频过长或模型过大，请关闭其他应用后重试，或改用更小的模型"
                else -> "转写失败：${t.message ?: t.javaClass.simpleName}"
            }
            SmLog.e("Transcribe", "任务异常终止：$msg", t)
            fail(appCtx, req, msg, t0)
            return TranscribeOutcome.Failure(msg)
        } finally {
            runCatching { if (wavFile.exists()) wavFile.delete() }
        }
    }

    private suspend fun fail(context: Context, req: TranscribeRequest, message: String, t0: Long) {
        runCatching {
            HistoryRepository.insert(
                context,
                HistoryEntity(
                    fileName = req.fileName,
                    language = req.lang.label,
                    engineId = req.engineId,
                    engineName = EngineRegistry.displayNameOf(req.engineId),
                    createdAt = System.currentTimeMillis(),
                    durationMs = 0L,
                    elapsedMs = System.currentTimeMillis() - t0,
                    cueCount = 0,
                    status = HistoryEntity.STATUS_FAILED,
                    srtText = "",
                    txtText = "",
                    errorMessage = message,
                ),
            )
        }.onFailure { SmLog.e("Transcribe", "写入失败历史出错", it) }
        _state.value = TranscribeState.Error(message)
    }

    // ------------------------------------------------------------------ 内部步骤

    private fun validateEngineDir(engineId: String, dir: File) {
        try {
            EngineRegistry.validate(engineId, dir)
        } catch (e: IllegalStateException) {
            throw TranscribeException(e.message ?: "模型文件不完整，请到「引擎与模型」页重新下载或校验", e)
        }
    }

    /** 流式喂 VAD，收集所有语音段；耗时与音频长度线性相关，不把整段音频读进内存。 */
    private suspend fun runVad(
        vadFile: File,
        wavFile: File,
        info: WavReader.Info,
        job: Job?,
        onProgress: (Float) -> Unit,
    ): List<SpeechSegment> {
        val out = ArrayList<SpeechSegment>()
        val t0 = System.currentTimeMillis()
        SileroVad(
            modelFile = vadFile,
            threshold = 0.5f,
            minSilenceSec = 0.25f,
            minSpeechSec = 0.25f,
            maxSpeechSec = 30f,
            numThreads = 1,
        ).use { vad ->
            var fed = 0L
            val total = info.totalFrames.coerceAtLeast(1L)
            var lastEmit = 0L
            WavReader.readChunks(wavFile, info, 4096) { chunk ->
                if (job != null && !job.isActive) throw CancellationException()
                vad.acceptWaveform(chunk)
                fed += chunk.size
                while (true) {
                    val seg = vad.popSegment() ?: break
                    out.add(seg)
                }
                val now = System.currentTimeMillis()
                if (now - lastEmit > 150L) {
                    lastEmit = now
                    onProgress((fed.toFloat() / total).coerceIn(0f, 1f))
                }
            }
            vad.flush()
            while (true) {
                val seg = vad.popSegment() ?: break
                out.add(seg)
            }
        }
        out.sortBy { it.start }
        SmLog.i("VAD", "Silero VAD 处理 ${info.totalFrames} 采样（${fmtSec(info.durationMs)}），检出 ${out.size} 段，耗时 ${System.currentTimeMillis() - t0} ms")
        return out
    }

    /** 自动语种：取前若干段语音（最多 20s）拼接后送入 Whisper tiny LID；失败退回中文。 */
    private suspend fun detectLanguage(context: Context, wavFile: File, info: WavReader.Info, vadSegs: List<SpeechSegment>): Lang {
        val lidSpec = ModelManager.specById(LID_MODEL_ID)
        if (lidSpec == null) {
            SmLog.w("Lid", "模型清单缺少语种识别模型，自动语言退回中文")
            return Lang.ZH
        }
        val lidDir = ModelManager.dirFor(lidSpec)
        val enc = ModelFiles.onnx(lidDir, "encoder.int8.onnx", listOf("encoder"))
        val dec = ModelFiles.onnx(lidDir, "decoder.int8.onnx", listOf("decoder"))
        if (!enc.exists() || !dec.exists()) {
            SmLog.w("Lid", "语种识别模型文件缺失（${lidDir.absolutePath}），自动语言退回中文")
            return Lang.ZH
        }
        // 拼接采样：优先取最长的几段，总长不超过 20s
        val maxSamples = LID_MAX_SECONDS * SAMPLE_RATE
        val picked = vadSegs.sortedByDescending { it.samples.size }.fold(ArrayList<SpeechSegment>()) { acc, s ->
            if (acc.size < 4 && acc.sumOf { it.samples.size } + s.samples.size <= maxSamples) acc.add(s)
            acc
        }.sortedBy { it.start }
        val total = min(maxSamples, picked.sumOf { it.samples.size })
        val buffer = FloatArray(total)
        var pos = 0
        for (s in picked) {
            val clip = readPcm16(wavFile, info, s.start.toLong(), s.samples.size).let { if (it.isNotEmpty()) it else s.samples }
            val n = min(clip.size, total - pos)
            if (n > 0) {
                System.arraycopy(clip, 0, buffer, pos, n)
                pos += n
            }
            if (pos >= total) break
        }
        if (pos < LID_MIN_SAMPLES) {
            SmLog.w("Lid", "有效语音样本仅 ${pos} 采样，太短无法可靠判语种，退回中文")
            return Lang.ZH
        }
        val t0 = System.currentTimeMillis()
        return try {
            LidDetector(lidDir, 1).use { detector ->
                val code = detector.detect(buffer.copyOf(pos))
                val lang = Lang.fromLidCode(code)
                if (lang == null) {
                    SmLog.w("Lid", "语种结果 $code 不在支持范围（中文/英文/日语），退回中文")
                    Lang.ZH
                } else {
                    SmLog.i("Lid", "自动语种判定：$code → ${lang.label}（样本 ${pos * 1000 / SAMPLE_RATE} ms，耗时 ${System.currentTimeMillis() - t0} ms）")
                    lang
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            SmLog.e("Lid", "语种识别异常，退回中文", t)
            Lang.ZH
        }
    }

    /** 从 16k 单声道 PCM16 WAV 中按采样区间读取音频（复用已写好的 WAV，不额外占内存）。 */
    private fun readPcm16(wavFile: File, info: WavReader.Info, startSample: Long, count: Int): FloatArray {
        if (info.bitsPerSample != 16 || info.channels != 1 || count <= 0) return FloatArray(0)
        val available = (info.totalFrames - startSample).coerceAtLeast(0L)
        val frames = min(count.toLong(), available).toInt()
        if (frames <= 0) return FloatArray(0)
        val bytes = ByteArray(frames * 2)
        RandomAccessFile(wavFile, "r").use { raf ->
            raf.seek(info.dataOffset + startSample * 2L)
            var read = 0
            while (read < bytes.size) {
                val n = raf.read(bytes, read, bytes.size - read)
                if (n < 0) break
                read += n
            }
            val n = read / 2
            val out = FloatArray(n)
            for (i in 0 until n) {
                val lo = bytes[i * 2].toInt() and 0xFF
                val hi = bytes[i * 2 + 1].toInt()
                out[i] = ((hi shl 8) or lo).toShort() / 32768f
            }
            return out
        }
    }

    private fun fmtSec(ms: Long): String = String.format(Locale.US, "%.1fs", ms / 1000.0)
}
