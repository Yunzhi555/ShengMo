package com.shengmo.audioscribe.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.shengmo.audioscribe.core.Lang
import com.shengmo.audioscribe.core.Segment
import com.shengmo.audioscribe.core.TimeSource
import com.shengmo.audioscribe.core.asr.EngineRegistry
import com.shengmo.audioscribe.core.subtitle.SubtitleFormats
import com.shengmo.audioscribe.data.ApiSettings
import com.shengmo.audioscribe.data.AppSettings
import com.shengmo.audioscribe.data.model.ModelManager
import com.shengmo.audioscribe.data.model.ModelPhase
import com.shengmo.audioscribe.domain.OutputFolder
import com.shengmo.audioscribe.domain.TranscribeResult
import com.shengmo.audioscribe.domain.TranscribeState
import com.shengmo.audioscribe.ui.theme.SmColors
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomeScreen(
    snackbar: androidx.compose.material3.SnackbarHostState,
    onOpenModels: () -> Unit,
    onOpenLog: () -> Unit,
    vm: HomeViewModel = androidx.lifecycle.viewmodel.compose.viewModel(),
) {
    val context = LocalContext.current
    val selected by vm.selected.collectAsStateWithLifecycle()
    val probing by vm.probing.collectAsStateWithLifecycle()
    val lang by vm.lang.collectAsStateWithLifecycle()
    val starting by vm.starting.collectAsStateWithLifecycle()
    val state by vm.state.collectAsStateWithLifecycle()
    val modelStates by ModelManager.states.collectAsStateWithLifecycle()
    val threads by AppSettings.threads.collectAsStateWithLifecycle()
    val srtChars by AppSettings.srtChars.collectAsStateWithLifecycle()
    val outLabel by OutputFolder.label.collectAsStateWithLifecycle()
    val defaultEngineId by AppSettings.defaultEngineId.collectAsStateWithLifecycle()
    val apiConfigured by ApiSettings.configured.collectAsStateWithLifecycle()
    val engineState = modelStates[defaultEngineId]
    val isApiEngine = defaultEngineId == ApiSettings.ENGINE_ID
    val scope = rememberCoroutineScope()

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.pick(uri)
    }
    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
        vm.start()
    }
    // Android 8/9 写公共下载目录需要存储权限：授权后再执行刚才要点的导出
    var pendingExport by remember { mutableStateOf<String?>(null) }
    val storagePerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val ext = pendingExport
        pendingExport = null
        if (granted && ext != null) {
            vm.export(ext)
        } else if (!granted) {
            scope.launch {
                snackbar.showSnackbar("未授予存储权限，无法保存到公共下载目录；可在「设置 → 输出文件夹」选择其他文件夹")
            }
        }
    }
    val doExport: (String) -> Unit = { ext ->
        if (OutputFolder.needsLegacyStoragePermission(context)) {
            pendingExport = ext
            storagePerm.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            vm.export(ext)
        }
    }

    LaunchedEffect(Unit) {
        vm.events.collect { msg -> snackbar.showSnackbar(msg) }
    }

    val busy = starting || state is TranscribeState.Running
    val askStart = {
        val needPerm = Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        if (needPerm) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS) else vm.start()
        Unit
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(top = 18.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ------------------------------------------------------------ 头部
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("声墨", style = MaterialTheme.typography.headlineMedium, color = SmColors.TextPrimary)
                Spacer(Modifier.height(2.dp))
                Text("离线音频转写 · 语音只在本机处理", style = MaterialTheme.typography.bodySmall, color = SmColors.TextSecondary)
            }
            Pill("完全离线", SmColors.Primary, SmColors.Primary.copy(alpha = 0.14f))
        }

        // ------------------------------------------------------------ 1. 选择音频
        SectionCard(title = "音频文件", subtitle = "支持 wav / mp3 / m4a / aac / flac / ogg，选中后解码为 16kHz 单声道") {
            val sel = selected
            if (sel == null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(SmColors.SurfaceHigh.copy(alpha = 0.6f), RoundedCornerShape(12.dp))
                        .padding(vertical = 22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (probing) {
                        CircularProgressIndicator(modifier = Modifier.size(26.dp), color = SmColors.Primary, strokeWidth = 2.5.dp)
                        Spacer(Modifier.height(10.dp))
                        Text("正在读取文件信息…", style = MaterialTheme.typography.bodySmall, color = SmColors.TextSecondary)
                    } else {
                        SecondaryButton(text = "选择音频文件", onClick = { picker.launch(arrayOf("audio/*")) }, icon = Icons.Default.Add)
                        Spacer(Modifier.height(8.dp))
                        Text("从手机存储 / 文件管理中选择音频，无需联网", style = MaterialTheme.typography.bodySmall, color = SmColors.TextFaint)
                    }
                }
            } else {
                val meta = sel.meta
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            meta.displayName,
                            style = MaterialTheme.typography.titleMedium,
                            color = SmColors.TextPrimary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        val fmt = if (meta.format.isBlank()) "?" else meta.format
                        Pill(fmt, SmColors.Secondary, SmColors.Secondary.copy(alpha = 0.14f))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        MetaItem("时长", if (meta.durationMs > 0) formatClock(meta.durationMs) else "未知")
                        MetaItem("大小", formatBytesHuman(meta.sizeBytes))
                        MetaItem("扩展名", ".${meta.extension.ifBlank { "?" }}")
                    }
                    if (!meta.supported) {
                        Surface(color = SmColors.Error.copy(alpha = 0.12f), shape = RoundedCornerShape(10.dp)) {
                            Text(
                                meta.unsupportedReason ?: "不支持该音频格式",
                                style = MaterialTheme.typography.bodySmall,
                                color = SmColors.Error,
                                modifier = Modifier.fillMaxWidth().padding(10.dp),
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SecondaryButton(text = "更换文件", onClick = { picker.launch(arrayOf("audio/*")) }, enabled = !busy)
                        SecondaryButton(text = "清除", onClick = { vm.clearSelected() }, enabled = !busy, contentColor = SmColors.TextSecondary)
                        if (probing) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp).align(Alignment.CenterVertically), color = SmColors.Primary, strokeWidth = 2.dp)
                        }
                    }
                }
            }
        }

        // ------------------------------------------------------------ 2. 识别语言
        SectionCard(title = "识别语言", subtitle = "自动：先用 LID 判断语种，再按判定结果识别") {
            ChipGroup(
                options = Lang.values().toList(),
                selected = lang,
                label = { it.label },
                onSelect = { vm.setLang(it) },
            )
            if (lang == Lang.AUTO) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "支持中文 / 英文 / 日语；若判定为其他语种会退回中文。手动指定语言可跳过 LID、稍微更快。",
                    style = MaterialTheme.typography.bodySmall,
                    color = SmColors.TextFaint,
                )
            }
        }

        // ------------------------------------------------------------ 3. 引擎与输出
        SectionCard {
            Row(
                modifier = Modifier.fillMaxWidth().clickable { onOpenModels() },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("当前引擎", style = MaterialTheme.typography.bodySmall, color = SmColors.TextSecondary)
                    Spacer(Modifier.height(2.dp))
                    Text(EngineRegistry.displayNameOf(defaultEngineId), style = MaterialTheme.typography.titleMedium, color = SmColors.TextPrimary)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        if (isApiEngine) "API 模式 · SRT 每句约 $srtChars 字 · 输出文件夹 $outLabel"
                        else "线程 $threads · SRT 每句约 $srtChars 字 · 输出文件夹 $outLabel",
                        style = MaterialTheme.typography.bodySmall,
                        color = SmColors.TextFaint,
                    )
                }
                if (isApiEngine) {
                    if (apiConfigured) {
                        Pill("已配置", SmColors.Success, SmColors.Success.copy(alpha = 0.14f))
                    } else {
                        Pill("未配置", SmColors.Warning, SmColors.Warning.copy(alpha = 0.14f))
                    }
                } else when (val ph = engineState?.phase) {
                    ModelPhase.READY -> Pill("就绪", SmColors.Success, SmColors.Success.copy(alpha = 0.14f))
                    ModelPhase.RELEASING -> Pill("释放中 ${(engineState!!.progress * 100).toInt()}%", SmColors.Warning, SmColors.Warning.copy(alpha = 0.14f))
                    ModelPhase.DOWNLOADING -> Pill("下载中 ${(engineState!!.progress * 100).toInt()}%", SmColors.Warning, SmColors.Warning.copy(alpha = 0.14f))
                    ModelPhase.CORRUPT -> Pill("校验失败", SmColors.Error, SmColors.Error.copy(alpha = 0.14f))
                    ModelPhase.ERROR -> Pill("异常", SmColors.Error, SmColors.Error.copy(alpha = 0.14f))
                    ModelPhase.NOT_INSTALLED -> Pill("未安装", SmColors.TextFaint, SmColors.SurfaceHighest)
                    null -> Pill("就绪", SmColors.Success, SmColors.Success.copy(alpha = 0.14f))
                }
            }
        }

        // ------------------------------------------------------------ 4. 状态区
        when (val st = state) {
            is TranscribeState.Running -> RunningCard(
                state = st,
                onCancel = { vm.cancel() },
            )
            is TranscribeState.Done -> ResultSection(
                result = st.result,
                outputFolder = outLabel,
                onCopy = { vm.copyText(st.result.txtText, "文本") },
                onExportTxt = { doExport("txt") },
                onExportSrt = { doExport("srt") },
                onEdit = { index, text -> vm.editSegment(index, text) },
                onNewTask = { vm.dismissResult() },
            )
            is TranscribeState.Error -> SectionCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Warning, contentDescription = null, tint = SmColors.Error, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("转写出错", style = MaterialTheme.typography.titleMedium, color = SmColors.Error)
                }
                Spacer(Modifier.height(8.dp))
                Text(st.message, style = MaterialTheme.typography.bodyMedium, color = SmColors.TextPrimary)
                Spacer(Modifier.height(12.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryButton(text = "重新开始", onClick = { vm.dismissResult() }, icon = Icons.Default.Refresh, modifier = Modifier.weight(1f))
                    SecondaryButton(text = "查看运行日志", onClick = onOpenLog, contentColor = SmColors.Secondary)
                }
                Spacer(Modifier.height(4.dp))
                Text("提示：失败原因与完整堆栈已写入运行日志，可导出后发给开发者排查。", style = MaterialTheme.typography.bodySmall, color = SmColors.TextFaint)
            }
            is TranscribeState.Cancelled -> SectionCard {
                Text("转写已取消", style = MaterialTheme.typography.titleMedium, color = SmColors.TextSecondary)
                Spacer(Modifier.height(6.dp))
                Text("已取消本次转写，未生成字幕文件。可以调整设置后重新开始。", style = MaterialTheme.typography.bodySmall, color = SmColors.TextFaint)
                Spacer(Modifier.height(12.dp))
                PrimaryButton(text = "重新开始", onClick = { vm.dismissResult() }, icon = Icons.Default.Refresh)
            }
            TranscribeState.Idle -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PrimaryButton(
                    text = if (busy) "正在准备…" else "开始转写",
                    onClick = askStart,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !busy && selected != null && selected!!.meta.supported,
                    icon = Icons.Default.PlayArrow,
                )
                Text(
                    "解码 → VAD 分句 → 逐段识别 → 生成字幕，全程在本机完成；" +
                        "进度会显示在通知栏，切到后台也会继续。",
                    style = MaterialTheme.typography.bodySmall,
                    color = SmColors.TextFaint,
                )
            }
        }
    }
}

@Composable
private fun MetaItem(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall, color = SmColors.TextFaint)
        Text(value, style = MaterialTheme.typography.bodyMedium, color = SmColors.TextPrimary)
    }
}

@Composable
private fun RunningCard(state: TranscribeState.Running, onCancel: () -> Unit) {
    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), color = SmColors.Primary, strokeWidth = 2.dp)
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(state.stage, style = MaterialTheme.typography.titleSmall, color = SmColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (state.fileName.isNotBlank()) {
                    Text(state.fileName, style = MaterialTheme.typography.bodySmall, color = SmColors.TextFaint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Text("${(state.progress * 100).toInt()}%", style = MaterialTheme.typography.titleMedium, color = SmColors.Primary)
        }
        Spacer(Modifier.height(10.dp))
        LinearProgressIndicator(
            progress = { state.progress.coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth().height(6.dp),
            color = SmColors.Primary,
            trackColor = SmColors.SurfaceHighest,
        )
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (state.etaMs != null) "预计还需约 ${formatMsDuration(state.etaMs)}" else "正在处理…",
                style = MaterialTheme.typography.bodySmall,
                color = SmColors.TextSecondary,
                modifier = Modifier.weight(1f),
            )
            SecondaryButton(text = "取消", onClick = onCancel, contentColor = SmColors.Error)
        }
        if (state.partial.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            HorizontalDivider(color = SmColors.Border)
            Spacer(Modifier.height(8.dp))
            Text("实时预览（最近 ${state.partial.size} 条，完成前可能还会变动）", style = MaterialTheme.typography.labelSmall, color = SmColors.TextFaint)
            Spacer(Modifier.height(6.dp))
            for (seg in state.partial.takeLast(8)) {
                Text(
                    "${SubtitleFormats.displayRange(seg.startMs, seg.endMs)} ${seg.text}",
                    style = MaterialTheme.typography.bodySmall,
                    color = SmColors.TextSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(vertical = 2.dp),
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ResultSection(
    result: TranscribeResult,
    outputFolder: String,
    onCopy: () -> Unit,
    onExportTxt: () -> Unit,
    onExportSrt: () -> Unit,
    onEdit: (Int, String) -> Unit,
    onNewTask: () -> Unit,
) {
    var previewCount by rememberSaveable { mutableIntStateOf(60) }
    var editing by remember { mutableStateOf<Pair<Int, String>?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.CheckCircle, contentDescription = null, tint = SmColors.Success, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("转写完成", style = MaterialTheme.typography.titleMedium, color = SmColors.Success, modifier = Modifier.weight(1f))
                Pill("${result.segments.size} 条字幕", SmColors.Primary, SmColors.Primary.copy(alpha = 0.14f))
            }
            Spacer(Modifier.height(10.dp))
            KeyValueRow("文件", result.fileName)
            KeyValueRow("音频时长", formatClock(result.durationMs))
            KeyValueRow("转写用时", formatMsDuration(result.elapsedMs))
            KeyValueRow("引擎", result.engineName)
            KeyValueRow("语种", result.effectiveLang?.let { "${result.lang.label} → 判定为${it.label}" } ?: result.lang.label)
            KeyValueRow("输出文件夹", outputFolder, valueColor = SmColors.Primary)
            if (result.savedFiles.isNotEmpty()) {
                KeyValueRow("已导出", result.savedFiles.joinToString("\n"), valueColor = SmColors.Success)
            }
            if (result.exportMessage.isNotBlank()) {
                KeyValueRow("导出提示", result.exportMessage, valueColor = SmColors.Warning)
            }
            Spacer(Modifier.height(12.dp))
            // 只保留 3 个操作：复制 / 导出为 TXT / 导出为 SRT（点哪个只保存对应格式）
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                SecondaryButton(text = "复制", onClick = onCopy, modifier = Modifier.weight(1f))
                SecondaryButton(text = "导出为 TXT", onClick = onExportTxt, modifier = Modifier.weight(1f))
                SecondaryButton(text = "导出为 SRT", onClick = onExportSrt, modifier = Modifier.weight(1f))
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "导出只保存对应格式到「$outputFolder」；想换文件夹请到「设置 → 输出文件夹」。",
                style = MaterialTheme.typography.bodySmall,
                color = SmColors.TextFaint,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                "＋ 开始新的转写",
                style = MaterialTheme.typography.labelLarge.copy(textDecoration = TextDecoration.Underline),
                color = SmColors.Primary,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onNewTask() }
                    .padding(vertical = 8.dp),
            )
        }

        SectionCard(
            title = "分段预览",
            subtitle = "点击任意一条可编辑文字，修改会同步更新 SRT/TXT 与历史记录",
        ) {
            val shown = result.segments.take(previewCount)
            for ((i, seg) in shown.withIndex()) {
                CueRow(index = i, seg = seg, onClick = { editing = i to seg.text })
            }
            if (result.segments.size > shown.size) {
                Spacer(Modifier.height(4.dp))
                SecondaryButton(
                    text = "继续显示（已显示 ${shown.size}/${result.segments.size} 条）",
                    onClick = { previewCount = (previewCount + 100).coerceAtMost(result.segments.size) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    editing?.let { (idx, text) ->
        EditCueDialog(
            initial = text,
            index = idx,
            total = result.segments.size,
            onDismiss = { editing = null },
            onSave = { newText ->
                editing = null
                onEdit(idx, newText)
            },
        )
    }
}

@Composable
private fun CueRow(index: Int, seg: Segment, onClick: () -> Unit) {
    val tag = when (seg.timeSource) {
        TimeSource.ENGINE -> "引擎"
        TimeSource.VAD -> "VAD"
        TimeSource.SPLIT -> "切分"
    }
    val tagColor = when (seg.timeSource) {
        TimeSource.ENGINE -> SmColors.Success
        TimeSource.VAD -> SmColors.Secondary
        TimeSource.SPLIT -> SmColors.Warning
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(vertical = 7.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("#${index + 1}", style = MaterialTheme.typography.labelSmall, color = SmColors.TextFaint, modifier = Modifier.width(34.dp))
            Text(SubtitleFormats.displayRange(seg.startMs, seg.endMs), style = MaterialTheme.typography.labelSmall, color = SmColors.TextSecondary, modifier = Modifier.weight(1f))
            Pill(tag, tagColor, tagColor.copy(alpha = 0.12f))
        }
        Spacer(Modifier.height(3.dp))
        Text(seg.text, style = MaterialTheme.typography.bodyMedium, color = SmColors.TextPrimary, modifier = Modifier.padding(start = 34.dp))
        Spacer(Modifier.height(6.dp))
        HorizontalDivider(color = SmColors.SurfaceHighest)
    }
}

@Composable
private fun EditCueDialog(
    initial: String,
    index: Int,
    total: Int,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SmColors.SurfaceHigh,
        titleContentColor = SmColors.TextPrimary,
        textContentColor = SmColors.TextSecondary,
        title = { Text("编辑第 ${index + 1} / $total 条", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
                    textStyle = MaterialTheme.typography.bodyLarge,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = SmColors.TextPrimary,
                        unfocusedTextColor = SmColors.TextPrimary,
                        focusedBorderColor = SmColors.Primary,
                        unfocusedBorderColor = SmColors.Border,
                        cursorColor = SmColors.Primary,
                    ),
                )
                Spacer(Modifier.height(6.dp))
                Text("${text.trim().length} 字 · 时间轴保持不变，仅修改文本", style = MaterialTheme.typography.bodySmall, color = SmColors.TextFaint)
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(text) }) { Text("保存", color = SmColors.Primary) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消", color = SmColors.TextSecondary) }
        },
    )
}
