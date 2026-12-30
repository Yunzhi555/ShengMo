package com.shengmo.audioscribe.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.shengmo.audioscribe.data.db.HistoryEntity
import com.shengmo.audioscribe.data.db.HistoryRepository
import com.shengmo.audioscribe.domain.OutputFolder
import com.shengmo.audioscribe.domain.OutputNames
import com.shengmo.audioscribe.log.SmLog
import com.shengmo.audioscribe.ui.theme.SmColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HistoryViewModel(app: Application) : AndroidViewModel(app) {
    private val appCtx: Context = app.applicationContext

    val items: StateFlow<List<HistoryEntity>> = HistoryRepository.observe(app)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val events = _events

    fun delete(e: HistoryEntity) {
        viewModelScope.launch {
            runCatching { withContextIo { HistoryRepository.delete(appCtx, e) } }
                .onSuccess {
                    SmLog.i("History", "删除历史记录 id=${e.id}（${e.fileName}）")
                    _events.tryEmit("已删除「${e.fileName}」")
                }
                .onFailure {
                    SmLog.e("History", "删除历史失败", it)
                    _events.tryEmit("删除失败：${it.message ?: "未知错误"}")
                }
        }
    }

    fun export(e: HistoryEntity, ext: String) {
        val text = if (ext == "srt") e.srtText else e.txtText
        if (text.isBlank()) {
            _events.tryEmit("该记录没有 ${ext.uppercase()} 内容（可能是失败记录）")
            return
        }
        viewModelScope.launch {
            runCatching {
                withContextIo {
                    val name = OutputNames.exportName(e.fileName, ext)
                    val mime = if (ext == "srt") "application/x-subrip" else "text/plain"
                    OutputFolder.saveText(appCtx, name, mime, text)
                }
            }.onSuccess {
                SmLog.i("History", "历史记录已导出 ${ext.uppercase()}：${it.location}")
                _events.tryEmit("已导出 ${ext.uppercase()}：${it.location}")
            }
                .onFailure {
                    SmLog.e("History", "历史记录导出失败", it)
                    _events.tryEmit("导出失败：${it.message ?: "未知错误"}")
                }
        }
    }

    fun copy(text: String, label: String) {
        runCatching {
            val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("声墨 $label", text))
        }.onSuccess { _events.tryEmit("已复制 $label（${text.length} 字符）") }
            .onFailure { _events.tryEmit("复制失败：${it.message ?: "未知错误"}") }
    }

    fun share(text: String, subject: String) {
        runCatching {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, subject)
                putExtra(Intent.EXTRA_TEXT, text)
            }
            appCtx.startActivity(Intent.createChooser(intent, "分享 $subject").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { _events.tryEmit("分享失败：${it.message ?: "未知错误"}") }
    }

    private suspend fun <T> withContextIo(block: suspend () -> T): T = kotlinx.coroutines.withContext(Dispatchers.IO) { block() }
}

@Composable
fun HistoryScreen(snackbar: SnackbarHostState, vm: HistoryViewModel = viewModel()) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val items by vm.items.collectAsStateWithLifecycle()
    var detail by remember { mutableStateOf<HistoryEntity?>(null) }

    // Android 8/9 写公共下载目录需要存储权限：授权后再执行刚才要点的导出
    var pendingExport by remember { mutableStateOf<Pair<HistoryEntity, String>?>(null) }
    val storagePerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val p = pendingExport
        pendingExport = null
        if (granted && p != null) {
            vm.export(p.first, p.second)
        } else if (!granted) {
            scope.launch {
                snackbar.showSnackbar("未授予存储权限，无法保存到公共下载目录；可在「设置 → 输出文件夹」选择其他文件夹")
            }
        }
    }
    val doExport: (HistoryEntity, String) -> Unit = { entity, ext ->
        if (OutputFolder.needsLegacyStoragePermission(context)) {
            pendingExport = entity to ext
            storagePerm.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            vm.export(entity, ext)
        }
    }

    LaunchedEffect(Unit) {
        vm.events.collect { snackbar.showSnackbar(it) }
    }

    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp).padding(top = 18.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("历史记录", style = MaterialTheme.typography.headlineSmall, color = SmColors.TextPrimary)
                Spacer(Modifier.height(2.dp))
                Text("共 ${items.size} 条 · 保存在本机数据库，卸载应用会一并清除", style = MaterialTheme.typography.bodySmall, color = SmColors.TextSecondary)
            }
        }
        Spacer(Modifier.height(12.dp))
        if (items.isEmpty()) {
            EmptyHint("还没有转写记录\n去「首页」选一段音频开始吧")
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 24.dp),
            ) {
                items(items, key = { it.id }) { e ->
                    HistoryCard(entity = e, onClick = { detail = e }, onDelete = { vm.delete(e) })
                }
            }
        }
    }

    detail?.let { e ->
        HistoryDetailDialog(
            entity = e,
            onDismiss = { detail = null },
            onCopy = { vm.copy(it.first, it.second) },
            onShare = { vm.share(it.first, it.second) },
            onExport = { ext -> doExport(e, ext) },
            onDelete = {
                vm.delete(e)
                detail = null
            },
        )
    }
}

@Composable
private fun HistoryCard(entity: HistoryEntity, onClick: () -> Unit, onDelete: () -> Unit) {
    val ok = entity.status == HistoryEntity.STATUS_DONE
    Surface(
        modifier = Modifier.fillMaxWidth().clickable { onClick() },
        shape = RoundedCornerShape(14.dp),
        color = SmColors.Surface,
        border = BorderStroke(1.dp, SmColors.Border),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    entity.fileName,
                    style = MaterialTheme.typography.titleSmall,
                    color = SmColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                if (ok) Pill("完成", SmColors.Success, SmColors.Success.copy(alpha = 0.14f))
                else Pill("失败", SmColors.Error, SmColors.Error.copy(alpha = 0.14f))
            }
            Spacer(Modifier.height(6.dp))
            Text(
                if (ok) "${entity.cueCount} 条字幕 · 音频 ${formatClock(entity.durationMs)} · 用时 ${formatMsDuration(entity.elapsedMs)}"
                else "错误：${entity.errorMessage.ifBlank { "未知原因" }}",
                style = MaterialTheme.typography.bodySmall,
                color = if (ok) SmColors.TextSecondary else SmColors.Error,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${formatDateTime(entity.createdAt)} · ${entity.language} · ${entity.engineName}",
                    style = MaterialTheme.typography.labelSmall,
                    color = SmColors.TextFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onDelete) {
                    Text("删除", style = MaterialTheme.typography.labelSmall, color = SmColors.TextFaint)
                }
            }
        }
    }
}

@Composable
private fun HistoryDetailDialog(
    entity: HistoryEntity,
    onDismiss: () -> Unit,
    onCopy: (Pair<String, String>) -> Unit,
    onShare: (Pair<String, String>) -> Unit,
    onExport: (String) -> Unit,
    onDelete: () -> Unit,
) {
    var tab by remember { mutableStateOf("txt") }
    val text = if (tab == "srt") entity.srtText else entity.txtText
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SmColors.SurfaceHigh,
        title = {
            Column {
                Text(entity.fileName, style = MaterialTheme.typography.titleMedium, color = SmColors.TextPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(4.dp))
                Text(
                    "${formatDateTime(entity.createdAt)} · ${entity.language} · ${entity.engineName} · ${entity.cueCount} 条",
                    style = MaterialTheme.typography.labelSmall,
                    color = SmColors.TextFaint,
                )
            }
        },
        text = {
            Column(modifier = Modifier.heightIn(max = 420.dp)) {
                if (entity.status != HistoryEntity.STATUS_DONE) {
                    Text("错误：${entity.errorMessage.ifBlank { "未知原因" }}", style = MaterialTheme.typography.bodySmall, color = SmColors.Error)
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SecondaryButton(
                            text = "TXT",
                            onClick = { tab = "txt" },
                            contentColor = if (tab == "txt") SmColors.Primary else SmColors.TextFaint,
                        )
                        SecondaryButton(
                            text = "SRT",
                            onClick = { tab = "srt" },
                            contentColor = if (tab == "srt") SmColors.Primary else SmColors.TextFaint,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Surface(color = SmColors.Bg, shape = RoundedCornerShape(8.dp)) {
                        Text(
                            text.ifBlank { "（空）" },
                            style = MaterialTheme.typography.bodySmall,
                            color = SmColors.TextSecondary,
                            modifier = Modifier.fillMaxWidth().heightIn(max = 240.dp).verticalScroll(rememberScrollState()).padding(10.dp),
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SecondaryButton(text = "复制", onClick = { onCopy(text to tab.uppercase()) })
                        SecondaryButton(text = "分享", onClick = { onShare(text to tab.uppercase()) }, contentColor = SmColors.Secondary)
                    }
                    Spacer(Modifier.height(4.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SecondaryButton(text = "导出 SRT", onClick = { onExport("srt") }, enabled = entity.srtText.isNotBlank())
                        SecondaryButton(text = "导出 TXT", onClick = { onExport("txt") }, enabled = entity.txtText.isNotBlank())
                    }
                }
                Spacer(Modifier.height(6.dp))
                HorizontalDivider(color = SmColors.Border)
                TextButton(onClick = onDelete) {
                    Text("删除这条记录", color = SmColors.Error, fontWeight = FontWeight.Medium)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭", color = SmColors.Primary) }
        },
    )
}

fun formatDateTime(ms: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ms))
