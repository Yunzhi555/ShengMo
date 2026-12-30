package com.shengmo.audioscribe.ui

import android.Manifest
import android.app.Application
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import com.shengmo.audioscribe.domain.OutputFolder
import com.shengmo.audioscribe.log.SmLog
import com.shengmo.audioscribe.log.SmLogAndroid
import com.shengmo.audioscribe.log.SmLogEntry
import com.shengmo.audioscribe.log.SmLogLevel
import com.shengmo.audioscribe.ui.theme.MonoStyle
import com.shengmo.audioscribe.ui.theme.SmColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LogViewModel(app: Application) : AndroidViewModel(app) {
    private val _entries = MutableStateFlow<List<SmLogEntry>>(emptyList())
    val entries: StateFlow<List<SmLogEntry>> = _entries

    private val _filter = MutableStateFlow(0)
    val filter: StateFlow<Int> = _filter

    private val _stats = MutableStateFlow(Triple(0, 0, 0L)) // 总条数, 错误数, 文件总字节
    val stats: StateFlow<Triple<Int, Int, Long>> = _stats

    fun setFilter(index: Int) {
        _filter.value = index
        refresh()
    }

    fun refresh() {
        val min = when (_filter.value) {
            1 -> SmLogLevel.INFO
            2 -> SmLogLevel.WARN
            3 -> SmLogLevel.ERROR
            else -> null
        }
        _entries.value = SmLog.snapshot(min, 800)
        _stats.value = Triple(SmLog.entryCount(), SmLog.levelCounts()[SmLogLevel.ERROR] ?: 0, SmLog.totalFileBytes())
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LogScreen(
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
    vm: LogViewModel = viewModel(),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val entries by vm.entries.collectAsStateWithLifecycle()
    val filter by vm.filter.collectAsStateWithLifecycle()
    val stats by vm.stats.collectAsStateWithLifecycle()
    val crashSummary by SmLogAndroid.lastCrashSummary.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    var showClear by remember { mutableStateOf(false) }
    var autoScroll by remember { mutableStateOf(true) }

    // 定时刷新（0.8s），让日志“活”起来
    androidx.compose.runtime.LaunchedEffect(Unit) {
        while (isActive) {
            vm.refresh()
            delay(800)
        }
    }
    androidx.compose.runtime.LaunchedEffect(entries.size, autoScroll) {
        if (autoScroll && entries.isNotEmpty()) {
            runCatching { listState.scrollToItem(entries.size - 1) }
        }
    }

    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri != null) {
            scope.launch {
                val res = withContext(Dispatchers.IO) { runCatching { SmLogAndroid.exportToUri(context, uri) } }
                snackbar.showSnackbar(res.fold({ "日志已另存为 TXT（${formatBytesHuman(it)}）" }, { "保存失败：${it.message ?: "未知错误"}" }))
            }
        }
    }

    // 导出 TXT：默认与转写结果使用同一个输出文件夹（设置 → 输出文件夹；未选时为 下载/ShengMo）
    val exportLogTxt: () -> Unit = {
        scope.launch {
            val name = SmLogAndroid.exportFileName()
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val text = SmLogAndroid.buildExportText(context)
                    OutputFolder.saveText(context, name, "text/plain", text)
                }
            }
            res.onSuccess { saved ->
                snackbar.showSnackbar("日志已导出：${saved.location}")
            }.onFailure { t ->
                SmLog.e("SmLog", "日志导出失败", t)
                snackbar.showSnackbar("导出失败：${t.message ?: t.javaClass.simpleName}")
                // 输出文件夹不可用时退回系统「另存为」选择器
                runCatching { saver.launch(name) }
            }
        }
    }
    // Android 8/9 写公共下载目录需要存储权限：授权后再导出
    val storagePerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            exportLogTxt()
        } else {
            scope.launch { snackbar.showSnackbar("未授予存储权限，无法保存到公共下载目录；可在「设置 → 输出文件夹」选择其他文件夹") }
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp).padding(top = 14.dp)) {
        // 顶部标题栏
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(Icons.Default.ArrowBack, contentDescription = "返回", tint = SmColors.TextPrimary)
            }
            Column(modifier = Modifier.weight(1f)) {
                Text("运行日志", style = MaterialTheme.typography.titleLarge, color = SmColors.TextPrimary)
                Text(
                    "本次共 ${stats.first} 条 · 错误 ${stats.second} 条 · 文件 ${formatBytesHuman(stats.third)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = SmColors.TextFaint,
                )
            }
        }

        Spacer(Modifier.height(8.dp))

        // 上次运行异常退出提示（崩溃信息已自动写入下面日志）
        val summary = crashSummary
        if (summary != null) {
            Surface(
                shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
                color = SmColors.Error.copy(alpha = 0.12f),
                border = BorderStroke(1.dp, SmColors.Error.copy(alpha = 0.5f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("上次运行异常退出", style = MaterialTheme.typography.labelLarge, color = SmColors.Error)
                        Text(
                            "$summary。堆栈已记录在下方日志中，可导出 TXT 反馈。",
                            style = MaterialTheme.typography.labelSmall,
                            color = SmColors.TextSecondary,
                        )
                    }
                    TextButton(onClick = { SmLogAndroid.dismissCrashSummary() }) {
                        Text("知道了", color = SmColors.TextSecondary)
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }

        // 级别筛选
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val labels = listOf("全部", "信息+", "警告+", "仅错误")
            for ((i, label) in labels.withIndex()) {
                val sel = filter == i
                Surface(
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(50),
                    color = if (sel) SmColors.Primary.copy(alpha = 0.16f) else SmColors.SurfaceHigh,
                    border = BorderStroke(1.dp, if (sel) SmColors.Primary else SmColors.Border),
                    modifier = Modifier.clickable { vm.setFilter(i) },
                ) {
                    Text(
                        label,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (sel) SmColors.Primary else SmColors.TextSecondary,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            Surface(
                shape = androidx.compose.foundation.shape.RoundedCornerShape(50),
                color = if (autoScroll) SmColors.Primary.copy(alpha = 0.16f) else SmColors.SurfaceHigh,
                border = BorderStroke(1.dp, if (autoScroll) SmColors.Primary else SmColors.Border),
                modifier = Modifier.clickable { autoScroll = !autoScroll },
            ) {
                Text(
                    if (autoScroll) "自动滚动" else "已暂停滚动",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (autoScroll) SmColors.Primary else SmColors.TextSecondary,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }

        Spacer(Modifier.height(8.dp))

        // 操作按钮
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SecondaryButton(text = "复制全部", onClick = {
                val n = SmLogAndroid.copyAll(context)
                scope.launch { snackbar.showSnackbar("已复制运行日志到剪贴板（$n 字符）") }
            })
            SecondaryButton(text = "导出 TXT", onClick = {
                if (OutputFolder.needsLegacyStoragePermission(context)) {
                    storagePerm.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                } else {
                    exportLogTxt()
                }
            })
            SecondaryButton(text = "分享", onClick = {
                scope.launch {
                    val ok = SmLogAndroid.shareLog(context)
                    if (!ok) snackbar.showSnackbar("无法调起分享，请改用「复制全部」或「导出 TXT」")
                }
            }, contentColor = SmColors.Secondary)
            SecondaryButton(text = "清空", onClick = { showClear = true }, contentColor = SmColors.Error)
        }

        Spacer(Modifier.height(8.dp))

        // 日志正文
        Surface(
            modifier = Modifier.fillMaxWidth().weight(1f),
            shape = androidx.compose.foundation.shape.RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp),
            color = SmColors.Surface,
            border = BorderStroke(1.dp, SmColors.Border),
        ) {
            if (entries.isEmpty()) {
                EmptyHint(if (filter == 0) "暂无日志" else "当前筛选条件下没有日志")
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 8.dp),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 20.dp),
                ) {
                    itemsIndexed(entries) { _, e ->
                        Text(
                            text = formatEntry(e),
                            style = MonoStyle,
                            color = when (e.level) {
                                SmLogLevel.DEBUG -> SmColors.TextFaint
                                SmLogLevel.INFO -> SmColors.TextPrimary
                                SmLogLevel.WARN -> SmColors.Warning
                                SmLogLevel.ERROR -> SmColors.Error
                            },
                            modifier = Modifier.padding(vertical = 1.5.dp),
                        )
                    }
                }
            }
        }
    }

    if (showClear) {
        AlertDialog(
            onDismissRequest = { showClear = false },
            containerColor = SmColors.SurfaceHigh,
            title = { Text("清空运行日志？", color = SmColors.TextPrimary, style = MaterialTheme.typography.titleMedium) },
            text = { Text("将删除内存与文件中已记录的全部日志，且不可恢复。如果是要反馈问题，建议先导出 TXT 再清空。", style = MaterialTheme.typography.bodySmall, color = SmColors.TextSecondary) },
            confirmButton = {
                TextButton(onClick = {
                    showClear = false
                    SmLog.clear()
                    vm.refresh()
                    scope.launch { snackbar.showSnackbar("运行日志已清空") }
                }) { Text("清空", color = SmColors.Error) }
            },
            dismissButton = { TextButton(onClick = { showClear = false }) { Text("取消", color = SmColors.TextSecondary) } },
        )
    }
}

private fun formatEntry(e: SmLogEntry): String {
    val sb = StringBuilder()
    sb.append(SmLog.formatTime(e.timeMs))
    sb.append("  ")
    sb.append(e.level.label)
    sb.append("  [")
    sb.append(e.tag)
    sb.append("] ")
    sb.append(e.message)
    val tr = e.throwableText
    if (!tr.isNullOrBlank()) {
        for (line in tr.trim().split('\n')) {
            sb.append('\n').append("    ").append(line)
        }
    }
    return sb.toString()
}
