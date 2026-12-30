package com.shengmo.audioscribe.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.shengmo.audioscribe.core.Lang
import com.shengmo.audioscribe.core.audio.AudioMeta
import com.shengmo.audioscribe.core.audio.AudioProbe
import com.shengmo.audioscribe.core.subtitle.SubtitleFormats
import com.shengmo.audioscribe.data.ApiSettings
import com.shengmo.audioscribe.data.AppSettings
import com.shengmo.audioscribe.data.db.HistoryRepository
import com.shengmo.audioscribe.data.model.ModelManager
import com.shengmo.audioscribe.data.model.ModelPhase
import com.shengmo.audioscribe.domain.OutputFolder
import com.shengmo.audioscribe.domain.OutputNames
import com.shengmo.audioscribe.domain.TranscribeRequest
import com.shengmo.audioscribe.domain.TranscribeState
import com.shengmo.audioscribe.domain.TranscribeUseCase
import com.shengmo.audioscribe.log.SmLog
import com.shengmo.audioscribe.service.TranscribeRunner
import com.shengmo.audioscribe.service.TranscriptionService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SelectedAudio(val uri: Uri, val meta: AudioMeta)

class HomeViewModel(app: Application) : AndroidViewModel(app) {
    private val appCtx: Context = app.applicationContext

    private val _selected = MutableStateFlow<SelectedAudio?>(null)
    val selected: StateFlow<SelectedAudio?> = _selected

    private val _probing = MutableStateFlow(false)
    val probing: StateFlow<Boolean> = _probing

    private val _lang = MutableStateFlow(AppSettings.lang.value)
    val lang: StateFlow<Lang> = _lang

    private val _starting = MutableStateFlow(false)
    val starting: StateFlow<Boolean> = _starting

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val events: SharedFlow<String> = _events

    val state: StateFlow<TranscribeState> = TranscribeUseCase.state

    init {
        viewModelScope.launch {
            TranscribeUseCase.state.collect { st ->
                if (st !is TranscribeState.Running) _starting.value = false
            }
        }
    }

    private fun notify(msg: String) {
        _events.tryEmit(msg)
    }

    fun pick(uri: Uri) {
        viewModelScope.launch {
            _probing.value = true
            try {
                runCatching {
                    appCtx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val meta = withContext(Dispatchers.IO) { AudioProbe.probe(appCtx, uri) }
                _selected.value = SelectedAudio(uri, meta)
                SmLog.i("Home", "已选择音频：${meta.displayName}，${meta.sizeBytes} 字节，${meta.durationMs} ms，格式=${meta.format}，支持=${meta.supported}")
                if (!meta.supported) {
                    notify(meta.unsupportedReason ?: "不支持的音频格式")
                } else if (meta.durationMs <= 0) {
                    notify("未能读取到音频时长，文件可能已损坏，仍可尝试开始转写")
                }
            } catch (t: Throwable) {
                SmLog.e("Home", "读取所选音频失败", t)
                notify("无法读取该文件：${t.message ?: t.javaClass.simpleName}")
            } finally {
                _probing.value = false
            }
        }
    }

    fun clearSelected() {
        _selected.value = null
    }

    fun setLang(l: Lang) {
        _lang.value = l
        AppSettings.setLang(l)
    }

    /** 检查并开始转写：返回是否已提交给服务。 */
    fun start(): Boolean {
        if (state.value is TranscribeState.Running || _starting.value) return false
        val sel = _selected.value ?: run {
            notify("请先选择音频文件")
            return false
        }
        if (!sel.meta.supported) {
            notify(sel.meta.unsupportedReason ?: "不支持的音频格式")
            return false
        }
        val engineId = AppSettings.defaultEngineId.value
        if (engineId == ApiSettings.ENGINE_ID) {
            // API 引擎不需要本地模型，改校验 API 配置是否完整
            val api = ApiSettings.activeProfile()
            if (api == null || !api.isUsable()) {
                notify("尚未配置可用的 API 转写，请到「引擎与模型 → API 转写」填写接口地址、API Key 与模型")
                return false
            }
        } else {
            val engineDir = ModelManager.resolveEngineDir(engineId)
            if (engineDir == null || !engineDir.isDirectory) {
                notify("当前引擎模型尚未就绪，请到「引擎与模型」页检查")
                return false
            }
            val st = ModelManager.stateOf(engineId)
            if (st != null && st.phase != ModelPhase.READY) {
                val hint = when (st.phase) {
                    ModelPhase.RELEASING -> "内置模型正在释放（${(st.progress * 100).toInt()}%），请稍候再开始"
                    ModelPhase.DOWNLOADING -> "模型正在下载（${(st.progress * 100).toInt()}%），请等下载完成后再开始"
                    ModelPhase.NOT_INSTALLED -> "当前引擎模型未安装，请先到「引擎与模型」页下载"
                    ModelPhase.CORRUPT -> "当前引擎模型校验失败，请到「引擎与模型」页重新下载或校验"
                    ModelPhase.ERROR -> "当前引擎模型状态异常：${st.message ?: "未知错误"}"
                    ModelPhase.READY -> ""
                }
                notify(hint)
                return false
            }
        }
        val req = TranscribeRequest(
            uri = sel.uri,
            fileName = sel.meta.displayName,
            sizeBytes = sel.meta.sizeBytes,
            lang = _lang.value,
            engineId = engineId,
            srtChars = AppSettings.srtChars.value,
            threads = AppSettings.threads.value,
        )
        _starting.value = true
        val prevState = state.value
        return try {
            // 优先走前台服务（长时间转写不被系统回收，通知栏有进度）；服务起不来时下面的兜底会改为应用内直接执行
            TranscriptionService.start(appCtx, req)
            // 兜底：若服务未能在 2.5 秒内把任务交给 Runner（例如被系统拦截/未进入前台被停止），这里直接在应用内执行
            viewModelScope.launch {
                delay(2_500)
                val now = state.value
                if (_starting.value && !TranscribeRunner.isRunning() && now !is TranscribeState.Running && now === prevState) {
                    SmLog.w("Home", "前台服务未在 2.5 秒内启动转写，降级为应用内直接执行")
                    if (!submitToRunner(req)) _starting.value = false
                }
            }
            true
        } catch (t: Throwable) {
            SmLog.e("Home", "启动转写前台服务失败，降级为应用内直接执行", t)
            if (submitToRunner(req)) {
                true
            } else {
                _starting.value = false
                false
            }
        }
    }

    /** 绕过前台服务，直接在应用内由 TranscribeRunner 执行（降级路径）。 */
    private fun submitToRunner(req: TranscribeRequest): Boolean {
        val ok = TranscribeRunner.submit(appCtx, req)
        if (!ok) {
            SmLog.w("Home", "降级执行也未能启动任务（Runner 已有任务在跑）")
            notify("转写任务未能启动，请查看运行日志")
        }
        return ok
    }

    fun cancel() {
        // 先通知服务（移除前台通知），再直接取消 Runner 里的任务，两条路径都保证取消生效
        TranscriptionService.cancel(appCtx)
        TranscribeRunner.cancel()
        if (!TranscribeRunner.isRunning()) {
            val cur = state.value
            if (cur is TranscribeState.Running) TranscribeUseCase.forceState(TranscribeState.Cancelled)
        }
    }

    fun dismissResult() {
        TranscribeUseCase.reset()
    }

    /** 编辑某条字幕文本：同步重算 SRT/TXT、更新界面并回写历史库。 */
    fun editSegment(index: Int, newText: String) {
        val cur = state.value as? TranscribeState.Done ?: return
        val res = cur.result
        if (index !in res.segments.indices) return
        val cleaned = newText.trim()
        if (cleaned.isEmpty()) {
            notify("字幕内容不能为空")
            return
        }
        if (cleaned == res.segments[index].text) return
        val segs = res.segments.toMutableList()
        segs[index] = segs[index].copy(text = cleaned)
        val srt = SubtitleFormats.toSrt(segs)
        val txt = SubtitleFormats.toTxt(segs)
        val updated = res.copy(segments = segs, srtText = srt, txtText = txt)
        TranscribeUseCase.updateResult(updated)
        notify("第 ${index + 1} 条已修改")
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val e = HistoryRepository.findById(appCtx, res.historyId) ?: return@runCatching
                HistoryRepository.update(appCtx, e.copy(srtText = srt, txtText = txt, cueCount = segs.size))
                SmLog.i("Home", "编辑已回写历史 id=${res.historyId}，第 ${index + 1} 条")
            }.onFailure { SmLog.e("Home", "回写历史失败", it) }
        }
    }

    /** 复制文本到剪贴板。 */
    fun copyText(text: String, label: String) {
        try {
            val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("声墨 $label", text))
            notify("已复制 $label（${text.length} 字符）")
            SmLog.i("Home", "已复制 $label 到剪贴板")
        } catch (t: Throwable) {
            SmLog.e("Home", "复制失败", t)
            notify("复制失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    /**
     * 导出结果：ext = "txt" 只导出 TXT，ext = "srt" 只导出 SRT，保存到当前输出文件夹
     * （设置中选择的文件夹；未选择则为 下载/ShengMo）。
     */
    fun export(ext: String) {
        val cur = state.value as? TranscribeState.Done ?: return
        val res = cur.result
        val upper = ext.uppercase()
        val text = if (ext == "srt") res.srtText else res.txtText
        if (text.isBlank()) {
            notify("没有可导出的 $upper 内容")
            return
        }
        viewModelScope.launch {
            val out = withContext(Dispatchers.IO) {
                runCatching {
                    val name = OutputNames.exportName(res.fileName, ext)
                    val mime = if (ext == "srt") "application/x-subrip" else "text/plain"
                    OutputFolder.saveText(appCtx, name, mime, text)
                }
            }
            out.onSuccess { saved ->
                SmLog.i("Home", "已导出 $upper：${saved.location}（${saved.bytes} 字节）")
                // 以当前最新结果为准拼接，避免连续点击 TXT / SRT 时后一次覆盖前一次的记录
                val latest = (state.value as? TranscribeState.Done)?.result ?: res
                val entry = "$upper · ${saved.location}"
                TranscribeUseCase.updateResult(
                    latest.copy(savedFiles = (latest.savedFiles + entry).distinct(), exportMessage = "")
                )
                notify("已导出 $upper：${saved.location}")
            }.onFailure { t ->
                SmLog.e("Home", "$upper 导出失败", t)
                val msg = t.message ?: t.javaClass.simpleName
                val latest = (state.value as? TranscribeState.Done)?.result ?: res
                TranscribeUseCase.updateResult(latest.copy(exportMessage = "$upper 导出失败：$msg"))
                notify("导出失败：$msg")
            }
        }
    }
}
