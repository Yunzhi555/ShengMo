package com.shengmo.audioscribe.ui

import android.app.Application
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import com.shengmo.audioscribe.BuildConfig
import com.shengmo.audioscribe.core.asr.EngineRegistry
import com.shengmo.audioscribe.data.AppSettings
import com.shengmo.audioscribe.data.model.ModelManager
import com.shengmo.audioscribe.domain.OutputFolder
import com.shengmo.audioscribe.domain.TranscribeUseCase
import com.shengmo.audioscribe.log.SmLog
import com.shengmo.audioscribe.ui.theme.SmColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class SettingsViewModel(app: Application) : AndroidViewModel(app) {
    private val appCtx = app.applicationContext

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val events = _events

    private val _storage = mutableStateOf(Triple(0L, 0L, 0L)) // 模型占用、日志占用、缓存占用
    val storage get() = _storage

    fun refreshStorage() {
        viewModelScope.launch {
            val (m, l, c) = withContext(Dispatchers.IO) {
                Triple(dirSize(ModelManager.modelsRoot()), dirSize(File(appCtx.filesDir, "logs")), dirSize(appCtx.cacheDir))
            }
            _storage.value = Triple(m, l, c)
        }
    }

    fun verifyDefaultEngine() {
        viewModelScope.launch {
            val id = AppSettings.defaultEngineId.value
            if (id == com.shengmo.audioscribe.data.ApiSettings.ENGINE_ID) {
                _events.tryEmit("当前是 API 转写，无需校验本地模型；可在「引擎与模型 → API 转写」中测试连接")
                return@launch
            }
            _events.tryEmit("正在校验 ${EngineRegistry.displayNameOf(id)} 的模型文件…")
            val ok = ModelManager.verifyModel(id)
            _events.tryEmit(if (ok) "校验通过：模型文件完整" else "校验失败：模型文件缺失或损坏，请到「引擎与模型」页重新下载/恢复")
        }
    }

    fun cleanTemp() {
        viewModelScope.launch {
            val freed = withContext(Dispatchers.IO) {
                var total = 0L
                for (dir in listOf(File(appCtx.cacheDir, "decode"), TranscribeUseCase.workDir(appCtx))) {
                    runCatching {
                        dir.listFiles()?.forEach { f -> total += f.length(); f.deleteRecursively() }
                    }
                }
                total
            }
            SmLog.i("Settings", "清理临时文件，释放 ${SmLog.formatBytes(freed)}")
            _events.tryEmit("已清理临时文件，释放 ${formatBytesHuman(freed)}")
            refreshStorage()
        }
    }

    private fun dirSize(dir: File?): Long {
        if (dir == null || !dir.exists()) return 0L
        return runCatching { dir.walkTopDown().filter { it.isFile }.sumOf { it.length() } }.getOrDefault(0L)
    }
}

@Composable
fun SettingsScreen(
    snackbar: SnackbarHostState,
    onOpenLog: () -> Unit,
    vm: SettingsViewModel = viewModel(),
) {
    val context = LocalContext.current
    val threads by AppSettings.threads.collectAsStateWithLifecycle()
    val srtChars by AppSettings.srtChars.collectAsStateWithLifecycle()
    val folderLabel by OutputFolder.label.collectAsStateWithLifecycle()
    val folderTree by OutputFolder.treeUri.collectAsStateWithLifecycle()
    val storage by vm.storage
    var showLicense by remember { mutableStateOf(false) }
    var showClearLog by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            OutputFolder.setTree(context, uri)
            scope.launch { snackbar.showSnackbar("输出文件夹已设为：${OutputFolder.label.value}") }
        }
    }

    LaunchedEffect(Unit) {
        vm.events.collect { snackbar.showSnackbar(it) }
        vm.refreshStorage()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(top = 18.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column {
            Text("设置", style = MaterialTheme.typography.headlineSmall, color = SmColors.TextPrimary)
            Spacer(Modifier.height(2.dp))
            Text("转写参数、存储与诊断", style = MaterialTheme.typography.bodySmall, color = SmColors.TextSecondary)
        }

        SectionCard(title = "转写") {
            OptionRow(
                title = "识别线程数",
                subtitle = "默认 3 线程，在速度与发热之间取平衡；2 线程更省电但稍慢",
                options = listOf(2, 3),
                selected = threads,
                label = { "$it 线程" },
                onSelect = {
                    AppSettings.setThreads(it)
                    SmLog.i("Settings", "线程数改为 $it")
                },
            )
            OptionRow(
                title = "SRT 每句字数",
                subtitle = "超出后在标点处二次切分，时间按字数线性分配；TXT 不受影响",
                options = listOf(25, 30, 35),
                selected = srtChars,
                label = { "$it 字" },
                onSelect = {
                    AppSettings.setSrtChars(it)
                    SmLog.i("Settings", "SRT 每句字数改为 $it")
                },
            )
        }

        SectionCard(title = "输出文件夹") {
            Text(
                "在结果页点「导出为 TXT」或「导出为 SRT」时，文件会保存到这里。" +
                    "选定后一直作为输出文件夹使用，直到你再次更改；未选择时默认使用系统公共下载目录下的 ShengMo 文件夹。",
                style = MaterialTheme.typography.bodySmall,
                color = SmColors.TextSecondary,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "当前：$folderLabel",
                style = MaterialTheme.typography.bodyMedium,
                color = SmColors.Primary,
            )
            if (folderTree == null) {
                Text(
                    "（默认：系统下载 / ShengMo，首次导出时自动创建）",
                    style = MaterialTheme.typography.labelSmall,
                    color = SmColors.TextFaint,
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SecondaryButton(
                    text = "选择文件夹",
                    onClick = { folderPicker.launch(null) },
                    modifier = Modifier.weight(1f),
                )
                SecondaryButton(
                    text = "恢复默认",
                    onClick = {
                        OutputFolder.clear(context)
                        scope.launch { snackbar.showSnackbar("已恢复默认输出文件夹：${OutputFolder.DEFAULT_LABEL}") }
                    },
                    enabled = folderTree != null,
                    modifier = Modifier.weight(1f),
                    contentColor = SmColors.TextSecondary,
                )
            }
        }

        SectionCard(title = "存储与模型") {
            KeyValueRow("模型目录", ModelManager.modelsRoot().absolutePath)
            KeyValueRow("模型占用", formatBytesHuman(storage.first))
            KeyValueRow("日志占用", formatBytesHuman(storage.second))
            KeyValueRow("缓存占用", formatBytesHuman(storage.third))
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SecondaryButton(text = "校验默认模型", onClick = { vm.verifyDefaultEngine() }, modifier = Modifier.weight(1f))
                SecondaryButton(text = "清理临时文件", onClick = { vm.cleanTemp() }, modifier = Modifier.weight(1f), contentColor = SmColors.Secondary)
            }
        }

        SectionCard(
            title = "诊断与反馈",
            subtitle = "无法连接电脑时：在真机上复现问题后，把运行日志导出为 TXT 发给开发者即可排查",
        ) {
            SettingRow(
                title = "运行日志",
                subtitle = "查看实时日志 · 复制 · 导出 TXT（存到输出文件夹）· 分享",
                onClick = onOpenLog,
                trailing = { Text("打开 ›", style = MaterialTheme.typography.labelMedium, color = SmColors.Primary) },
            )
            SettingRow(
                title = "清空运行日志",
                subtitle = "删除应用内已保存的日志文件",
                onClick = { showClearLog = true },
            )
        }

        SectionCard(title = "关于") {
            KeyValueRow("应用", "声墨 ShengMo")
            KeyValueRow("版本", "${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）")
            KeyValueRow("包名", BuildConfig.APPLICATION_ID)
            Spacer(Modifier.height(6.dp))
            Text(
                "离线声明：音频解码、人声检测、语种识别、语音识别全部在本机完成，音频与识别文本不会离开设备。" +
                    "应用仅在您在「引擎与模型」页主动下载可选模型（Whisper）或导入本地模型时才使用网络/存储。",
                style = MaterialTheme.typography.bodySmall,
                color = SmColors.TextSecondary,
            )
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                SecondaryButton(text = "开源许可", onClick = { showLicense = true }, contentColor = SmColors.TextSecondary)
                Spacer(Modifier.width(8.dp))
                SecondaryButton(text = "刷新占用", onClick = { vm.refreshStorage() }, contentColor = SmColors.TextSecondary)
            }
        }
    }

    if (showLicense) {
        AlertDialog(
            onDismissRequest = { showLicense = false },
            containerColor = SmColors.SurfaceHigh,
            title = { Text("开源许可", color = SmColors.TextPrimary, style = MaterialTheme.typography.titleMedium) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        "本应用在以下开源项目基础上构建：\n\n" +
                            "· sherpa-onnx（Apache-2.0）—— 语音识别/VAD/语种识别推理框架\n" +
                            "· SenseVoice（MIT，阿里通义）—— 默认语音识别模型\n" +
                            "· Silero VAD（MIT）—— 人声活动检测模型\n" +
                            "· Whisper（MIT，OpenAI）—— 可选语音识别模型与语种识别模型\n" +
                            "· AndroidX / Jetpack Compose / Room（Apache-2.0）\n" +
                            "· Kotlin / kotlinx.coroutines（Apache-2.0）\n\n" +
                            "模型文件由 sherpa-onnx 官方发布页分发，应用内仅做本地加载与推理。",
                        style = MaterialTheme.typography.bodySmall,
                        color = SmColors.TextSecondary,
                    )
                }
            },
            confirmButton = { TextButton(onClick = { showLicense = false }) { Text("关闭", color = SmColors.Primary) } },
        )
    }

    if (showClearLog) {
        AlertDialog(
            onDismissRequest = { showClearLog = false },
            containerColor = SmColors.SurfaceHigh,
            title = { Text("清空运行日志？", color = SmColors.TextPrimary, style = MaterialTheme.typography.titleMedium) },
            text = { Text("将删除应用内已保存的全部日志（内存与文件）。清空后之前的排障信息无法恢复，如需保留请先到「运行日志」导出 TXT。", style = MaterialTheme.typography.bodySmall, color = SmColors.TextSecondary) },
            confirmButton = {
                TextButton(onClick = {
                    showClearLog = false
                    SmLog.clear()
                    vm.refreshStorage()
                    scope.launch { snackbar.showSnackbar("运行日志已清空") }
                }) { Text("清空", color = SmColors.Error) }
            },
            dismissButton = { TextButton(onClick = { showClearLog = false }) { Text("取消", color = SmColors.TextSecondary) } },
        )
    }
}

@Composable
private fun <T> OptionRow(
    title: String,
    subtitle: String,
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge, color = SmColors.TextPrimary)
        Spacer(Modifier.height(2.dp))
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = SmColors.TextSecondary)
        Spacer(Modifier.height(8.dp))
        ChipGroup(options = options, selected = selected, label = label, onSelect = onSelect)
    }
}
