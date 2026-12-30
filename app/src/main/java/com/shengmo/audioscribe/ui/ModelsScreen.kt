package com.shengmo.audioscribe.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.shengmo.audioscribe.core.asr.ApiClient
import com.shengmo.audioscribe.core.asr.EngineRegistry
import com.shengmo.audioscribe.data.ApiProfile
import com.shengmo.audioscribe.data.ApiProtocols
import com.shengmo.audioscribe.data.ApiSettings
import com.shengmo.audioscribe.data.model.EngineDef
import com.shengmo.audioscribe.data.model.EngineKinds
import com.shengmo.audioscribe.data.model.EngineStore
import com.shengmo.audioscribe.data.model.ImportedModel
import com.shengmo.audioscribe.data.model.ModelManager
import com.shengmo.audioscribe.data.model.ModelPhase
import com.shengmo.audioscribe.data.model.ModelSpec
import com.shengmo.audioscribe.data.model.ModelState
import com.shengmo.audioscribe.log.SmLog
import com.shengmo.audioscribe.ui.theme.SmColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val PAGE_OVERVIEW = 0
private const val PAGE_ENGINES = 1
private const val PAGE_MODELS = 2
private const val PAGE_ADD_ENGINE = 3
private const val PAGE_API = 4
private const val PAGE_API_EDIT = 5

/** API 测试连接的界面状态（profileId 对应配置 id 或新建表单占位 id）。 */
data class ApiTestState(
    val profileId: String,
    val testing: Boolean,
    val ok: Boolean = false,
    val message: String = "",
)

/** 引擎 id → 展示名（引擎列表/首页顶部用，不含「默认/可选」等括号说明）。 */
private fun engineTitleOf(engineId: String): String = EngineRegistry.engineTitleOf(engineId)

/** 当前引擎是否可用：API 引擎看 API 配置，内置/已添加引擎看模型状态，本地导入引擎看目录里是否有非空模型文件。 */
private fun isEngineReady(engineId: String, states: Map<String, ModelState>, apiConfigured: Boolean = ApiSettings.isConfigured()): Boolean {
    if (engineId == ApiSettings.ENGINE_ID) return apiConfigured
    if (engineId.startsWith("import-")) {
        val dir = ModelManager.resolveEngineDir(engineId) ?: return false
        return runCatching {
            dir.isDirectory && dir.listFiles()?.any { it.isFile && it.length() > 0 } == true
        }.getOrDefault(false)
    }
    return states[engineId]?.phase == ModelPhase.READY
}

class ModelsViewModel(app: Application) : AndroidViewModel(app) {
    private val appCtx: Context = app.applicationContext

    val states = ModelManager.states
    val imported = ModelManager.imported
    val addedEngines = EngineStore.added
    val catalog = EngineStore.catalog
    val defaultEngineId = com.shengmo.audioscribe.data.AppSettings.defaultEngineId
    val apiProfiles = ApiSettings.profiles
    val apiActiveId = ApiSettings.activeId
    val apiConfigured = ApiSettings.configured

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val events = _events

    private val _apiTest = kotlinx.coroutines.flow.MutableStateFlow<ApiTestState?>(null)
    val apiTest = _apiTest

    fun download(id: String) {
        SmLog.i("Models", "用户请求下载模型 $id")
        ModelManager.startDownload(id)
        _events.tryEmit("开始下载，可切到后台，进度显示在卡片上")
    }

    fun cancelDownload(id: String) {
        ModelManager.cancelDownload(id)
        _events.tryEmit("已取消下载")
    }

    fun deleteModel(id: String) {
        ModelManager.deleteModel(id)
        _events.tryEmit("已删除模型文件：$id")
    }

    fun restoreBundled(id: String) {
        val spec = ModelManager.specById(id)
        if (spec != null && !ModelManager.isAssetBacked(spec)) {
            // 空壳版安装包里没有模型文件：直接走下载
            download(id)
            return
        }
        SmLog.i("Models", "用户请求恢复内置模型 $id")
        ModelManager.restoreBundled(id)
        _events.tryEmit("正在从安装包重新释放…")
    }

    fun verify(id: String) {
        viewModelScope.launch {
            _events.tryEmit("正在校验 $id 的 sha256…")
            val ok = ModelManager.verifyModel(id)
            _events.tryEmit(if (ok) "校验通过：$id 文件完整" else "校验失败：$id 文件缺失或已损坏，请重新下载/恢复")
        }
    }

    fun setDefaultEngine(engineId: String) {
        if (engineId == ApiSettings.ENGINE_ID) {
            val p = ApiSettings.activeProfile()
            if (p == null || !p.isUsable()) {
                _events.tryEmit("尚未配置可用的 API 转写，请先到「API 转写」填写接口地址、API Key 与模型")
                return
            }
            com.shengmo.audioscribe.data.AppSettings.setDefaultEngineId(engineId)
            SmLog.i("Models", "默认引擎切换为 API 转写：${p.name}")
            _events.tryEmit("当前引擎已切换为：API · ${p.name}（${p.model}）")
            return
        }
        com.shengmo.audioscribe.data.AppSettings.setDefaultEngineId(engineId)
        SmLog.i("Models", "默认引擎切换为 $engineId")
        val ready = if (engineId.startsWith("import-")) {
            runCatching {
                val dir = ModelManager.resolveEngineDir(engineId)
                dir != null && dir.isDirectory && dir.listFiles()?.any { it.isFile && it.length() > 0 } == true
            }.getOrDefault(false)
        } else {
            ModelManager.isReady(engineId)
        }
        val title = engineTitleOf(engineId)
        _events.tryEmit(
            if (ready) "当前引擎已切换为：$title"
            else "当前引擎已切换为：$title（模型未就绪，请到「模型」中下载或重新释放）"
        )
    }

    /** 从推荐引擎目录添加（如 Qwen3-ASR）。 */
    fun addEngineFromCatalog(id: String) {
        EngineStore.addFromCatalog(id)
            .onSuccess { _events.tryEmit("已添加引擎：${it.name}，请到「模型」页下载模型（${formatBytesHuman(it.totalBytes)}）") }
            .onFailure { _events.tryEmit("添加失败：${it.message ?: "未知错误"}") }
    }

    /** 从本地 JSON 文件导入引擎配置（单个或 {"engines":[...]}）。 */
    fun addEngineFromUri(uri: Uri) {
        viewModelScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    appCtx.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                }.getOrNull()
            }
            if (text.isNullOrBlank()) {
                _events.tryEmit("读取配置文件失败（文件为空或无法访问）")
                return@launch
            }
            EngineStore.addFromJson(text)
                .onSuccess { list -> _events.tryEmit("已添加引擎：${list.joinToString("、") { it.name }}，请到「模型」页下载模型") }
                .onFailure { _events.tryEmit("添加失败：${it.message ?: "配置格式不正确"}") }
        }
    }

    fun removeEngine(id: String) {
        val name = EngineStore.defOf(id)?.name ?: id
        if (EngineStore.remove(id)) {
            _events.tryEmit("已移除引擎：$name（模型文件一并删除）")
        } else {
            _events.tryEmit("内置引擎不能移除")
        }
    }

    fun importFile(uri: Uri) {
        val name = queryDisplayName(uri)
        viewModelScope.launch {
            val result = ModelManager.importModelFromUri(uri, name)
            _events.tryEmit(if (result != null) "已导入：$result" else "导入失败，请到「运行日志」查看原因")
        }
    }

    fun deleteImported(m: ImportedModel) {
        ModelManager.deleteImported(m)
        _events.tryEmit("已删除导入的 ${m.displayName}")
    }

    // ------------------------------------------------------------------ API 转写配置

    fun toast(msg: String) {
        _events.tryEmit(msg)
    }

    fun saveApiProfile(profile: ApiProfile): Result<ApiProfile> {
        val res = ApiSettings.save(profile)
        res.onSuccess { _events.tryEmit("已保存 API 配置：${it.name}（${it.protocolShortLabel} · ${it.model}）") }
            .onFailure { _events.tryEmit("保存失败：${it.message ?: "未知错误"}") }
        return res
    }

    fun setActiveApi(id: String) {
        if (ApiSettings.setActive(id)) {
            val p = ApiSettings.activeProfile()
            val suffix = if (com.shengmo.audioscribe.data.AppSettings.defaultEngineId.value == ApiSettings.ENGINE_ID) "（当前引擎同步使用）" else ""
            _events.tryEmit("当前 API 配置已切换为：${p?.name ?: id}$suffix")
        }
    }

    fun deleteApi(id: String) {
        val name = ApiSettings.profiles.value.firstOrNull { it.id == id }?.name ?: id
        val wasEngine = com.shengmo.audioscribe.data.AppSettings.defaultEngineId.value == ApiSettings.ENGINE_ID
        if (!ApiSettings.delete(id)) {
            _events.tryEmit("未找到该 API 配置")
            return
        }
        if (wasEngine && !ApiSettings.isConfigured()) {
            com.shengmo.audioscribe.data.AppSettings.setDefaultEngineId(EngineStore.BUILTIN_ENGINE_ID)
            _events.tryEmit("已删除 API 配置「$name」；没有可用的 API 配置，引擎已切回 SenseVoice")
        } else {
            _events.tryEmit("已删除 API 配置「$name」")
        }
    }

    fun useApiAsEngine() {
        val p = ApiSettings.activeProfile()
        if (p == null || !p.isUsable()) {
            _events.tryEmit("当前 API 配置不完整，请先补全并保存")
            return
        }
        com.shengmo.audioscribe.data.AppSettings.setDefaultEngineId(ApiSettings.ENGINE_ID)
        SmLog.i("Models", "默认引擎切换为 API 转写：${p.name}")
        _events.tryEmit("当前引擎已切换为：API · ${p.name}")
    }

    fun testApi(profile: ApiProfile, profileId: String = profile.id) {
        SmLog.i(
            "Api",
            "测试连接：${profile.name}（${profile.protocolShortLabel} · ${profile.model}），端点=${ApiProtocols.endpointOf(profile.baseUrl, profile.protocol)}"
        )
        viewModelScope.launch {
            _apiTest.value = ApiTestState(profileId, true, false, "正在测试连接（上传约 1 秒测试音）…")
            val r = ApiClient.test(profile)
            _apiTest.value = r.fold(
                onSuccess = { ApiTestState(profileId, false, true, it) },
                onFailure = { ApiTestState(profileId, false, false, "测试失败：${it.message ?: "未知错误"}") },
            )
        }
    }

    fun clearApiTest() {
        _apiTest.value = null
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        appCtx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()
}

@Composable
fun ModelsScreen(snackbar: SnackbarHostState, vm: ModelsViewModel = viewModel()) {
    val states by vm.states.collectAsStateWithLifecycle()
    val imported by vm.imported.collectAsStateWithLifecycle()
    val addedEngines by vm.addedEngines.collectAsStateWithLifecycle()
    val catalog by vm.catalog.collectAsStateWithLifecycle()
    val defaultEngineId by vm.defaultEngineId.collectAsStateWithLifecycle()
    val apiProfiles by vm.apiProfiles.collectAsStateWithLifecycle()
    val apiActiveId by vm.apiActiveId.collectAsStateWithLifecycle()
    val apiConfigured by vm.apiConfigured.collectAsStateWithLifecycle()
    var page by rememberSaveable { mutableIntStateOf(PAGE_OVERVIEW) }
    var editingApiId by rememberSaveable { mutableStateOf<String?>(null) }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.importFile(uri)
    }
    val engineConfigPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.addEngineFromUri(uri)
    }

    LaunchedEffect(Unit) {
        vm.events.collect { snackbar.showSnackbar(it) }
    }

    // 二级/三级页面按系统返回键回到上一级（添加引擎 → 引擎列表 → 概览；编辑 API → API 页 → 概览）
    BackHandler(enabled = page != PAGE_OVERVIEW) {
        page = when (page) {
            PAGE_ADD_ENGINE -> PAGE_ENGINES
            PAGE_API_EDIT -> PAGE_API
            else -> PAGE_OVERVIEW
        }
    }

    when (page) {
        PAGE_ENGINES -> EngineListPage(
            states = states,
            imported = imported,
            added = addedEngines,
            defaultEngineId = defaultEngineId,
            apiConfigured = apiConfigured,
            onBack = { page = PAGE_OVERVIEW },
            onSelect = { id ->
                vm.setDefaultEngine(id)
                // API 未配置时 setDefaultEngine 只提示不切换，停留在引擎列表
                if (id != ApiSettings.ENGINE_ID || apiConfigured) page = PAGE_OVERVIEW
            },
            onRemove = { vm.removeEngine(it) },
            onAddEngine = { page = PAGE_ADD_ENGINE },
        )
        PAGE_API -> ApiPage(
            vm = vm,
            onBack = { page = PAGE_OVERVIEW },
            onAdd = {
                editingApiId = null
                page = PAGE_API_EDIT
            },
            onEdit = {
                editingApiId = it.id
                page = PAGE_API_EDIT
            },
        )
        PAGE_API_EDIT -> key(editingApiId ?: "new-api") {
            ApiEditPage(
                vm = vm,
                editing = editingApiId?.let { id -> apiProfiles.firstOrNull { it.id == id } },
                onBack = { page = PAGE_API },
                onSaved = { page = PAGE_API },
            )
        }
        PAGE_MODELS -> ModelListPage(
            states = states,
            imported = imported,
            defaultEngineId = defaultEngineId,
            onBack = { page = PAGE_OVERVIEW },
            onPickImport = { filePicker.launch(arrayOf("*/*")) },
            vm = vm,
        )
        PAGE_ADD_ENGINE -> AddEnginePage(
            catalog = catalog,
            added = addedEngines,
            onBack = { page = PAGE_ENGINES },
            onAddCatalog = { vm.addEngineFromCatalog(it) },
            onPickFile = { engineConfigPicker.launch(arrayOf("*/*")) },
        )
        else -> OverviewPage(
            states = states,
            imported = imported,
            defaultEngineId = defaultEngineId,
            apiProfile = apiProfiles.firstOrNull { it.id == apiActiveId } ?: apiProfiles.firstOrNull(),
            apiConfigured = apiConfigured,
            onOpenEngines = { page = PAGE_ENGINES },
            onOpenModels = { page = PAGE_MODELS },
            onOpenApi = { page = PAGE_API },
        )
    }
}

// --------------------------------------------------------------------------- 第一屏：概览

@Composable
private fun OverviewPage(
    states: Map<String, ModelState>,
    imported: List<ImportedModel>,
    defaultEngineId: String,
    apiProfile: ApiProfile?,
    apiConfigured: Boolean,
    onOpenEngines: () -> Unit,
    onOpenModels: () -> Unit,
    onOpenApi: () -> Unit,
) {
    val isApi = defaultEngineId == ApiSettings.ENGINE_ID
    val def = EngineStore.defOf(defaultEngineId)
    val engineTitle = engineTitleOf(defaultEngineId)
    val spec = ModelManager.specById(defaultEngineId)
    val importedCur = imported.firstOrNull { it.engineId == defaultEngineId }
    val modelTitle = when {
        isApi -> "无需本地模型"
        spec != null -> spec.name
        def != null -> def.modelName
        importedCur != null -> "本地导入 · ${importedCur.dirName.substringAfterLast('/')}"
        else -> defaultEngineId
    }
    val ready = isEngineReady(defaultEngineId, states, apiConfigured)
    val engineSubtitle = when {
        isApi -> apiProfile?.let { "联网调用 · ${it.name.ifBlank { it.model }} · ${it.model}" } ?: "联网调用 · 尚未配置 API"
        def != null -> def.tagline
        defaultEngineId.startsWith("import-") -> "本地导入的引擎"
        else -> "当前使用的转写引擎"
    }
    val modelSubtitle = when {
        isApi -> "API 模式下模型由服务端提供"
        spec != null -> "体积 ${formatBytesHuman(spec.totalBytes)} · 支持 ${spec.languages.joinToString("/")}"
        importedCur != null -> "${importedCur.typeLabel} · ${formatBytesHuman(importedCur.sizeBytes)}"
        else -> ""
    }
    val apiTitle = apiProfile?.let { it.name.ifBlank { it.model } } ?: "未配置"
    val apiSubtitle = apiProfile?.let { "${it.protocolShortLabel} · ${it.model} · 音频将上传到该接口" }
        ?: "添加接口地址、API Key 与模型，联网转写"

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(top = 18.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column {
            Text("引擎与模型", style = MaterialTheme.typography.headlineSmall, color = SmColors.TextPrimary)
            Spacer(Modifier.height(2.dp))
            Text("当前正在使用的内容；点击进入可切换或维护", style = MaterialTheme.typography.bodySmall, color = SmColors.TextSecondary)
        }

        OverviewItem(
            label = "引擎",
            title = engineTitle,
            subtitle = engineSubtitle,
            ready = ready,
            onClick = onOpenEngines,
        )

        OverviewItem(
            label = "模型",
            title = modelTitle,
            subtitle = modelSubtitle,
            ready = ready,
            onClick = onOpenModels,
        )

        OverviewItem(
            label = "API 转写",
            title = apiTitle,
            subtitle = apiSubtitle,
            ready = apiConfigured,
            readyText = "已配置",
            unreadyText = "未配置",
            onClick = onOpenApi,
        )

        if (isApi && !apiConfigured) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = SmColors.Warning.copy(alpha = 0.12f),
                border = BorderStroke(1.dp, SmColors.Warning.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    "尚未配置可用的 API：点「API 转写」填写接口地址、API Key 与模型后再开始转写。",
                    style = MaterialTheme.typography.bodySmall,
                    color = SmColors.Warning,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                )
            }
        } else if (!isApi && !ready) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = SmColors.Warning.copy(alpha = 0.12f),
                border = BorderStroke(1.dp, SmColors.Warning.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    "当前模型未就绪：点「模型」进入列表下载或重新释放后再开始转写。",
                    style = MaterialTheme.typography.bodySmall,
                    color = SmColors.Warning,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                )
            }
        }

        Text(
            "说明：「引擎」与「模型」对应本地模型文件（离线转写）；「API 转写」是独立的在线选项（联网上传音频）。下载、校验、重新释放、删除、切换默认和导入本地模型，都在点进去后的第二级页面里。",
            style = MaterialTheme.typography.bodySmall,
            color = SmColors.TextFaint,
        )
    }
}

@Composable
private fun OverviewItem(
    label: String,
    title: String,
    subtitle: String,
    ready: Boolean,
    readyText: String = "已就绪",
    unreadyText: String = "未就绪",
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = SmColors.Surface,
        border = BorderStroke(1.dp, SmColors.Border),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.labelMedium, color = SmColors.TextSecondary)
                Spacer(Modifier.height(4.dp))
                Text(
                    title,
                    style = MaterialTheme.typography.titleLarge,
                    color = SmColors.TextPrimary,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle.isNotBlank()) {
                    Spacer(Modifier.height(3.dp))
                    Text(subtitle, style = MaterialTheme.typography.bodySmall, color = SmColors.TextFaint, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            Spacer(Modifier.width(10.dp))
            ReadyPill(ready, readyText, unreadyText)
            Icon(Icons.Default.KeyboardArrowRight, contentDescription = "进入", tint = SmColors.TextFaint)
        }
    }
}

@Composable
private fun ReadyPill(ready: Boolean, readyText: String = "已就绪", unreadyText: String = "未就绪") {
    if (ready) {
        Pill(readyText, SmColors.Success, SmColors.Success.copy(alpha = 0.14f))
    } else {
        Pill(unreadyText, SmColors.Warning, SmColors.Warning.copy(alpha = 0.14f))
    }
}

// --------------------------------------------------------------------------- 第二屏：引擎列表

@Composable
private fun EngineListPage(
    states: Map<String, ModelState>,
    imported: List<ImportedModel>,
    added: List<EngineDef>,
    defaultEngineId: String,
    apiConfigured: Boolean,
    onBack: () -> Unit,
    onSelect: (String) -> Unit,
    onRemove: (String) -> Unit,
    onAddEngine: () -> Unit,
) {
    val importedEngines = imported.filter { it.engineId != null }
    var pendingRemove by remember { mutableStateOf<EngineDef?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(top = 8.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PageHeader(title = "引擎", subtitle = "点选即设为默认引擎", onBack = onBack)

        for (e in EngineStore.builtinDefs()) {
            val ready = isEngineReady(e.id, states, apiConfigured)
            val selected = defaultEngineId == e.id
            EngineCard(
                title = e.name,
                modelName = e.modelName,
                tagline = e.tagline,
                description = e.description,
                ready = ready,
                selected = selected,
                onClick = { if (!selected) onSelect(e.id) },
            )
        }

        val apiSelected = defaultEngineId == ApiSettings.ENGINE_ID
        val apiActive = ApiSettings.activeProfile()
        EngineCard(
            title = "API 转写",
            modelName = "在线接口",
            tagline = "联网调用 · 音频会上传至所配置的服务",
            description = if (apiActive != null) {
                "当前 API：${apiActive.name.ifBlank { apiActive.model }}（${apiActive.protocolShortLabel} · ${apiActive.model}）。可在「引擎与模型 → API 转写」中配置、测试或更换。"
            } else {
                "尚未配置 API。请先到「引擎与模型 → API 转写」填写接口地址、API Key 与模型，再设为默认引擎。"
            },
            ready = apiConfigured,
            selected = apiSelected,
            onClick = { if (!apiSelected) onSelect(ApiSettings.ENGINE_ID) },
        )

        if (added.isNotEmpty()) {
            Text("已添加的引擎", style = MaterialTheme.typography.labelMedium, color = SmColors.TextSecondary, modifier = Modifier.padding(top = 4.dp))
            for (e in added) {
                val ready = isEngineReady(e.id, states, apiConfigured)
                val selected = defaultEngineId == e.id
                EngineCard(
                    title = e.name,
                    modelName = e.modelName,
                    tagline = e.tagline,
                    description = e.description,
                    ready = ready,
                    selected = selected,
                    onClick = { if (!selected) onSelect(e.id) },
                    onRemove = { pendingRemove = e },
                )
            }
        }

        SecondaryButton(
            text = "添加引擎",
            onClick = onAddEngine,
            modifier = Modifier.fillMaxWidth(),
            icon = Icons.Default.Add,
        )

        if (importedEngines.isNotEmpty()) {
            Text("本地导入的引擎", style = MaterialTheme.typography.labelMedium, color = SmColors.TextSecondary, modifier = Modifier.padding(top = 4.dp))
            for (m in importedEngines) {
                val id = m.engineId ?: continue
                val selected = defaultEngineId == id
                EngineCard(
                    title = engineTitleOf(id),
                    modelName = m.dirName.substringAfterLast('/'),
                    tagline = "${m.typeLabel} · ${formatBytesHuman(m.sizeBytes)}",
                    description = "从本机导入的模型文件，保存在应用私有目录；可在「模型」页的「导入本地模型」中删除。",
                    ready = isEngineReady(id, states, apiConfigured),
                    selected = selected,
                    onClick = { if (!selected) onSelect(id) },
                )
            }
        }

        Text(
            "切换后立即生效，下一次转写使用新的引擎；当前正在进行的转写不受影响。点「添加引擎」可加入 Qwen3-ASR 等更多本地引擎，或导入自己的引擎配置；「API 转写」是联网选项，需要先配置接口。",
            style = MaterialTheme.typography.bodySmall,
            color = SmColors.TextFaint,
        )
    }

    pendingRemove?.let { def ->
        AlertDialog(
            onDismissRequest = { pendingRemove = null },
            title = { Text("移除引擎？") },
            text = { Text("将移除「${def.name}」及其已下载的模型文件；如果当前正在使用它，会切回 SenseVoice。") },
            confirmButton = {
                TextButton(onClick = {
                    pendingRemove = null
                    onRemove(def.id)
                }) { Text("移除", color = SmColors.Error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingRemove = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun EngineCard(
    title: String,
    modelName: String,
    tagline: String,
    description: String,
    ready: Boolean,
    selected: Boolean,
    onClick: () -> Unit,
    onRemove: (() -> Unit)? = null,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (selected) SmColors.Primary.copy(alpha = 0.10f) else SmColors.Surface,
        border = BorderStroke(1.dp, if (selected) SmColors.Primary else SmColors.Border),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() },
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, color = SmColors.TextPrimary)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "$modelName · $tagline",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (selected) SmColors.Primary else SmColors.TextSecondary,
                    )
                }
                Spacer(Modifier.width(8.dp))
                when {
                    selected -> Pill("使用中", SmColors.Primary, SmColors.Primary.copy(alpha = 0.16f))
                    ready -> Pill("已就绪", SmColors.Success, SmColors.Success.copy(alpha = 0.14f))
                    else -> Pill("未就绪", SmColors.Warning, SmColors.Warning.copy(alpha = 0.14f))
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(description, style = MaterialTheme.typography.bodySmall, color = SmColors.TextFaint)
            if (onRemove != null) {
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryButton(text = "移除引擎", onClick = onRemove, contentColor = SmColors.Error)
                }
            }
        }
    }
}

// --------------------------------------------------------------------------- 第二屏：添加引擎

@Composable
private fun AddEnginePage(
    catalog: List<EngineDef>,
    added: List<EngineDef>,
    onBack: () -> Unit,
    onAddCatalog: (String) -> Unit,
    onPickFile: () -> Unit,
) {
    var showSample by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(top = 8.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PageHeader(title = "添加引擎", subtitle = "选择推荐引擎，或导入自己的引擎配置", onBack = onBack)

        Text("推荐引擎", style = MaterialTheme.typography.labelMedium, color = SmColors.TextSecondary)
        if (catalog.isEmpty()) {
            Text("当前版本没有内置推荐引擎，可通过下方「导入引擎配置」添加。", style = MaterialTheme.typography.bodySmall, color = SmColors.TextFaint)
        } else {
            for (def in catalog) {
                val exists = added.any { it.id == def.id }
                SectionCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(def.name, style = MaterialTheme.typography.titleMedium, color = SmColors.TextPrimary)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "${def.modelName} · ${def.tagline}",
                                style = MaterialTheme.typography.bodySmall,
                                color = SmColors.TextSecondary,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        if (exists) Pill("已添加", SmColors.Success, SmColors.Success.copy(alpha = 0.14f))
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(def.description, style = MaterialTheme.typography.bodySmall, color = SmColors.TextSecondary)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "模型约 ${formatBytesHuman(def.totalBytes)} · 文件：${EngineKinds.REQUIRED_FILES[def.kind] ?: "-"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = SmColors.TextFaint,
                    )
                    Spacer(Modifier.height(10.dp))
                    if (exists) {
                        Text("已添加到引擎列表，可在「模型」页下载或删除模型。", style = MaterialTheme.typography.labelSmall, color = SmColors.TextFaint)
                    } else {
                        PrimaryButton(
                            text = "添加引擎",
                            onClick = { onAddCatalog(def.id) },
                            icon = Icons.Default.Add,
                        )
                    }
                }
            }
        }

        SectionCard(
            title = "从本地导入引擎配置",
            subtitle = "选择一个 .json 配置文件（单个引擎对象，或 {\"engines\":[...]} 多条），添加后在「模型」页下载模型",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PrimaryButton(
                    text = "选择引擎配置 .json",
                    onClick = onPickFile,
                    icon = Icons.Default.Add,
                    modifier = Modifier.weight(1f),
                )
                SecondaryButton(text = "查看示例", onClick = { showSample = true })
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "配置文件需要包含 id、name、kind、files（每个文件有 name、url，可选 sizeBytes、sha256）。" +
                    "kind 支持：" + EngineKinds.SUPPORTED.joinToString("、") + "。",
                style = MaterialTheme.typography.bodySmall,
                color = SmColors.TextFaint,
            )
        }

        Text(
            "说明：添加引擎只是登记定义，模型文件仍需先下载（或已下载）才能转写；所有模型均在本机运行，转写过程不联网。",
            style = MaterialTheme.typography.bodySmall,
            color = SmColors.TextFaint,
        )
    }

    if (showSample) {
        AlertDialog(
            onDismissRequest = { showSample = false },
            title = { Text("引擎配置示例") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        """
                        {
                          "id": "my-paraformer",
                          "name": "Paraformer",
                          "modelName": "Paraformer zh int8",
                          "kind": "paraformer",
                          "tagline": "自定义引擎",
                          "description": "说明文字",
                          "languages": ["zh", "en"],
                          "supportsTimestamps": false,
                          "files": [
                            {
                              "name": "model.int8.onnx",
                              "url": "https://example.com/model.int8.onnx",
                              "sizeBytes": 123456,
                              "sha256": "64位十六进制（可省略）"
                            },
                            {
                              "name": "tokens.txt",
                              "url": "https://example.com/tokens.txt"
                            }
                          ]
                        }
                        """.trimIndent(),
                        style = MaterialTheme.typography.labelSmall,
                        color = SmColors.TextSecondary,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showSample = false }) { Text("关闭") }
            },
        )
    }
}

// --------------------------------------------------------------------------- 第二屏：模型列表

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelListPage(
    states: Map<String, ModelState>,
    imported: List<ImportedModel>,
    defaultEngineId: String,
    onBack: () -> Unit,
    onPickImport: () -> Unit,
    vm: ModelsViewModel,
) {
    val isApi = defaultEngineId == ApiSettings.ENGINE_ID
    val engineTitle = engineTitleOf(defaultEngineId)
    val engineModels = states.values
        .filter { it.spec.isAsr && it.spec.id == defaultEngineId }
    val auxModels = states.values
        .filter { it.spec.isAux }
        .sortedBy { it.spec.id }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(top = 8.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PageHeader(
            title = "模型",
            subtitle = if (isApi) "当前引擎：API 转写（无需本地模型）" else "当前引擎：$engineTitle",
            onBack = onBack,
        )

        if (isApi) {
            SectionCard(
                title = "当前为 API 转写",
                subtitle = "API 模式不需要本地引擎模型文件",
            ) {
                Text(
                    "识别在服务端完成，字幕由本机 VAD 分段与 API 返回的文本/时间戳生成。可回到上一级「引擎与模型 → API 转写」查看、测试或更换 API 配置；下方辅助模型仍用于本地人声检测与静音切段。",
                    style = MaterialTheme.typography.bodySmall,
                    color = SmColors.TextSecondary,
                )
            }
        } else if (engineModels.isNotEmpty()) {
            Text("当前引擎的模型", style = MaterialTheme.typography.labelMedium, color = SmColors.TextSecondary)
            for (st in engineModels) {
                ModelCard(
                    state = st,
                    isDefaultEngine = st.spec.id == defaultEngineId,
                    assetBacked = ModelManager.isAssetBacked(st.spec),
                    onDownload = { vm.download(st.spec.id) },
                    onCancel = { vm.cancelDownload(st.spec.id) },
                    onDelete = { vm.deleteModel(st.spec.id) },
                    onRestore = { vm.restoreBundled(st.spec.id) },
                    onVerify = { vm.verify(st.spec.id) },
                    onSetDefault = { vm.setDefaultEngine(st.spec.id) },
                )
            }
        } else {
            Text(
                "该引擎使用本地导入的模型，可在下方「导入本地模型」中管理。",
                style = MaterialTheme.typography.bodySmall,
                color = SmColors.TextFaint,
            )
        }

        if (auxModels.isNotEmpty()) {
            Text("辅助模型（人声检测 / 语种识别）", style = MaterialTheme.typography.labelMedium, color = SmColors.TextSecondary)
            for (st in auxModels) {
                ModelCard(
                    state = st,
                    isDefaultEngine = false,
                    assetBacked = ModelManager.isAssetBacked(st.spec),
                    onDownload = { vm.download(st.spec.id) },
                    onCancel = { vm.cancelDownload(st.spec.id) },
                    onDelete = { vm.deleteModel(st.spec.id) },
                    onRestore = { vm.restoreBundled(st.spec.id) },
                    onVerify = { vm.verify(st.spec.id) },
                    onSetDefault = {},
                )
            }
        }

        // 本地导入
        SectionCard(
            title = "导入本地模型",
            subtitle = "高级用法：把 .onnx 文件导入应用（SenseVoice 需同时导入同目录的 tokens.txt，Whisper 需 encoder + decoder + tokens）",
        ) {
            SecondaryButton(
                text = "选择 .onnx / tokens.txt 导入",
                onClick = onPickImport,
                modifier = Modifier.fillMaxWidth(),
                icon = Icons.Default.Add,
            )
            if (imported.isEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text("还没有导入任何本地模型。导入的文件保存在应用私有目录，不会上传。", style = MaterialTheme.typography.bodySmall, color = SmColors.TextFaint)
            } else {
                Spacer(Modifier.height(8.dp))
                for (m in imported) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(m.displayName, style = MaterialTheme.typography.bodyMedium, color = SmColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                "${m.typeLabel} · ${formatBytesHuman(m.sizeBytes)} · 目录 ${m.dirName.substringAfterLast('/')}" +
                                    if (m.engineId != null) " · 可作为引擎" else "",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (m.engineId != null) SmColors.Success else SmColors.TextFaint,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        val id = m.engineId
                        if (id != null) {
                            if (id == defaultEngineId) {
                                Pill("使用中", SmColors.Primary, SmColors.Primary.copy(alpha = 0.16f), modifier = Modifier.padding(horizontal = 4.dp))
                            } else {
                                SecondaryButton(text = "设为默认", onClick = { vm.setDefaultEngine(id) })
                            }
                            Spacer(Modifier.width(6.dp))
                        }
                        SecondaryButton(text = "删除", onClick = { vm.deleteImported(m) }, contentColor = SmColors.Error)
                    }
                }
            }
        }

        Text(
            "模型来源：sherpa-onnx 官方发布（SenseVoice-Small int8 2024-07-17 版、Silero VAD、Whisper tiny/small）；" +
                "完整版安装包已内置默认模型，空壳版首次使用时从本仓库的 models-v1 Release 下载并校验 sha256；" +
                "用户添加的引擎模型来自其配置文件里的下载地址。本地引擎转写不产生网络请求；使用「API 转写」时才会把音频上传到所配置的接口。",
            style = MaterialTheme.typography.bodySmall,
            color = SmColors.TextFaint,
        )
    }
}

@Composable
internal fun PageHeader(title: String, subtitle: String, onBack: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) {
            Icon(Icons.Default.ArrowBack, contentDescription = "返回", tint = SmColors.TextPrimary)
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.headlineSmall, color = SmColors.TextPrimary)
            Spacer(Modifier.height(2.dp))
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = SmColors.TextSecondary)
        }
    }
}

// --------------------------------------------------------------------------- 模型卡片

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelCard(
    state: ModelState,
    isDefaultEngine: Boolean,
    /** 安装包内是否带了该内置模型文件（空壳版为 false，只能下载） */
    assetBacked: Boolean,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
    onRestore: () -> Unit,
    onVerify: () -> Unit,
    onSetDefault: () -> Unit,
) {
    val spec: ModelSpec = state.spec
    val (label, color) = when (state.phase) {
        ModelPhase.READY -> "已就绪" to SmColors.Success
        ModelPhase.RELEASING -> "释放中 ${(state.progress * 100).toInt()}%" to SmColors.Warning
        ModelPhase.DOWNLOADING -> "下载中 ${(state.progress * 100).toInt()}%" to SmColors.Warning
        ModelPhase.NOT_INSTALLED -> "未安装" to SmColors.TextFaint
        ModelPhase.CORRUPT -> "文件损坏" to SmColors.Error
        ModelPhase.ERROR -> "异常" to SmColors.Error
    }
    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(spec.name, style = MaterialTheme.typography.titleMedium, color = SmColors.TextPrimary)
                Spacer(Modifier.height(3.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val typeLabel = when (spec.type) {
                        "asr" -> "语音识别"
                        "vad" -> "人声检测"
                        "lid" -> "语种识别"
                        else -> spec.type
                    }
                    Pill(typeLabel, SmColors.Secondary, SmColors.Secondary.copy(alpha = 0.14f))
                    if (spec.isDefault) Pill("默认内置", SmColors.TextSecondary, SmColors.SurfaceHighest)
                    if (spec.id == "sensevoice-int8") Pill("推荐", SmColors.Primary, SmColors.Primary.copy(alpha = 0.14f))
                    if (EngineStore.isAdded(spec.id)) Pill("用户添加", SmColors.Secondary, SmColors.Secondary.copy(alpha = 0.14f))
                }
            }
            Spacer(Modifier.width(8.dp))
            Pill(label, color, color.copy(alpha = 0.14f))
        }
        Spacer(Modifier.height(8.dp))
        Text(spec.description, style = MaterialTheme.typography.bodySmall, color = SmColors.TextSecondary)
        Spacer(Modifier.height(6.dp))
        Text(
            "体积 ${formatBytesHuman(spec.totalBytes)} · 支持语言 ${spec.languages.joinToString("/")}" +
                (if (spec.files.size > 1) " · ${spec.files.size} 个文件" else ""),
            style = MaterialTheme.typography.labelSmall,
            color = SmColors.TextFaint,
        )
        if (state.phase == ModelPhase.RELEASING || state.phase == ModelPhase.DOWNLOADING) {
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(
                progress = { state.progress.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().height(5.dp),
                color = SmColors.Primary,
                trackColor = SmColors.SurfaceHighest,
            )
            if (!state.message.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(state.message, style = MaterialTheme.typography.labelSmall, color = SmColors.TextFaint, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        if (state.phase == ModelPhase.ERROR && !state.message.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(state.message, style = MaterialTheme.typography.labelSmall, color = SmColors.Error, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.height(10.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (state.phase) {
                ModelPhase.READY -> {
                    if (spec.isAsr && !isDefaultEngine) {
                        PrimaryButton(text = "设为默认引擎", onClick = onSetDefault, container = SmColors.Primary)
                    }
                    SecondaryButton(text = "校验完整性", onClick = onVerify)
                    if (spec.bundled && assetBacked) {
                        SecondaryButton(text = "重新释放", onClick = onRestore, contentColor = SmColors.Secondary)
                    } else {
                        SecondaryButton(text = "删除", onClick = onDelete, contentColor = SmColors.Error)
                    }
                }
                ModelPhase.NOT_INSTALLED, ModelPhase.CORRUPT, ModelPhase.ERROR -> {
                    if (spec.bundled && assetBacked) {
                        PrimaryButton(text = "从安装包释放", onClick = onRestore)
                    } else {
                        PrimaryButton(text = "下载（${formatBytesHuman(spec.totalBytes)}）", onClick = onDownload)
                    }
                    if (spec.files.any { it.url != null }) {
                        SecondaryButton(text = "校验完整性", onClick = onVerify)
                    }
                }
                ModelPhase.RELEASING -> {
                    Text("正在从安装包复制并校验，请稍候…", style = MaterialTheme.typography.labelSmall, color = SmColors.TextFaint)
                }
                ModelPhase.DOWNLOADING -> {
                    SecondaryButton(text = "取消下载", onClick = onCancel, contentColor = SmColors.Error)
                }
            }
        }
    }
}
