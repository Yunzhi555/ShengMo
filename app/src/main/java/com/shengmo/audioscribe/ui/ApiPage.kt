package com.shengmo.audioscribe.ui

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.shengmo.audioscribe.data.ApiPresets
import com.shengmo.audioscribe.data.ApiProfile
import com.shengmo.audioscribe.data.ApiProtocols
import com.shengmo.audioscribe.data.ApiSettings
import com.shengmo.audioscribe.ui.theme.SmColors

/**
 * 二级页：API 转写配置管理。
 * 展示当前启用的 API 配置（可测试连接 / 设为当前引擎），以及全部配置（切换、编辑、删除）。
 */
@Composable
internal fun ApiPage(
    vm: ModelsViewModel,
    onBack: () -> Unit,
    onAdd: () -> Unit,
    onEdit: (ApiProfile) -> Unit,
) {
    val profiles by vm.apiProfiles.collectAsStateWithLifecycle()
    val activeId by vm.apiActiveId.collectAsStateWithLifecycle()
    val configured by vm.apiConfigured.collectAsStateWithLifecycle()
    val test by vm.apiTest.collectAsStateWithLifecycle()
    val defaultEngineId by vm.defaultEngineId.collectAsStateWithLifecycle()
    val active = profiles.firstOrNull { it.id == activeId } ?: profiles.firstOrNull()
    var pendingDelete by remember { mutableStateOf<ApiProfile?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(top = 8.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PageHeader(
            title = "API 转写",
            subtitle = "联网调用语音识别接口；只有使用 API 引擎转写时才会上传音频",
            onBack = onBack,
        )

        if (active == null) {
            SectionCard(
                title = "还没有 API 配置",
                subtitle = "添加一个 OpenAI 兼容或通义千问 Qwen3-ASR 的配置后即可使用",
            ) {
                PrimaryButton(
                    text = "添加 API 配置",
                    onClick = onAdd,
                    modifier = Modifier.fillMaxWidth(),
                    icon = Icons.Default.Add,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "示例：通义千问 Qwen3-ASR-Flash（阿里云百炼）、OpenAI Whisper、Groq Whisper、硅基流动 SenseVoice，或任意 OpenAI 兼容的 /audio/transcriptions 接口。",
                    style = MaterialTheme.typography.bodySmall,
                    color = SmColors.TextFaint,
                )
            }
        } else {
            val testingThis = test?.profileId == active.id && test?.testing == true
            SectionCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("当前 API 配置", style = MaterialTheme.typography.labelMedium, color = SmColors.TextSecondary)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            active.name.ifBlank { active.model },
                            style = MaterialTheme.typography.titleMedium,
                            color = SmColors.TextPrimary,
                        )
                    }
                    if (configured) {
                        Pill("已配置", SmColors.Success, SmColors.Success.copy(alpha = 0.14f))
                    } else {
                        Pill("未配置", SmColors.Warning, SmColors.Warning.copy(alpha = 0.14f))
                    }
                }
                Spacer(Modifier.height(8.dp))
                KeyValueRow("协议", active.protocolLabel)
                KeyValueRow("接口", active.baseUrl)
                KeyValueRow("模型", active.model)
                KeyValueRow("密钥", active.maskedKey)
                if (active.validationError() != null) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "配置不完整：${active.validationError()}",
                        style = MaterialTheme.typography.bodySmall,
                        color = SmColors.Warning,
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (defaultEngineId == ApiSettings.ENGINE_ID) {
                        Pill("当前引擎", SmColors.Primary, SmColors.Primary.copy(alpha = 0.16f))
                    } else {
                        PrimaryButton(
                            text = "设为当前引擎",
                            onClick = { vm.useApiAsEngine() },
                            enabled = configured,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    SecondaryButton(
                        text = if (testingThis) "测试中…" else "测试连接",
                        onClick = { vm.testApi(active, active.id) },
                        enabled = active.isUsable() && !testingThis,
                        contentColor = SmColors.Secondary,
                        modifier = if (defaultEngineId == ApiSettings.ENGINE_ID) Modifier else Modifier.weight(1f),
                    )
                }
                TestStateLine(test, active.id)
                Spacer(Modifier.height(8.dp))
                Text(
                    "设为当前引擎后，首页点「开始转写」会按 VAD 段（每段 ≤30 秒）把音频发送到上面的接口，再由本机整理时间轴并写入历史/导出文件。",
                    style = MaterialTheme.typography.bodySmall,
                    color = SmColors.TextFaint,
                )
            }

            Text(
                "我的 API 配置（${profiles.size}）",
                style = MaterialTheme.typography.labelMedium,
                color = SmColors.TextSecondary,
                modifier = Modifier.padding(top = 4.dp),
            )
            for (p in profiles) {
                val isActive = p.id == active.id
                val testingProfile = test?.profileId == p.id && test?.testing == true
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = if (isActive) SmColors.Primary.copy(alpha = 0.08f) else SmColors.Surface,
                    border = BorderStroke(1.dp, if (isActive) SmColors.Primary.copy(alpha = 0.7f) else SmColors.Border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    p.name.ifBlank { p.model },
                                    style = MaterialTheme.typography.titleSmall,
                                    color = SmColors.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    "${p.protocolShortLabel} · ${p.model}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = SmColors.TextSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (isActive) {
                                Pill("当前", SmColors.Primary, SmColors.Primary.copy(alpha = 0.16f))
                            } else {
                                SecondaryButton(
                                    text = "设为当前",
                                    onClick = { vm.setActiveApi(p.id) },
                                    enabled = !testingProfile,
                                )
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            p.baseUrl,
                            style = MaterialTheme.typography.bodySmall,
                            color = SmColors.TextFaint,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        TestStateLine(test, p.id)
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SecondaryButton(text = "编辑", onClick = { onEdit(p) }, contentColor = SmColors.Secondary)
                            SecondaryButton(text = "删除", onClick = { pendingDelete = p }, contentColor = SmColors.Error)
                        }
                    }
                }
            }

            SecondaryButton(
                text = "添加 API 配置",
                onClick = onAdd,
                modifier = Modifier.fillMaxWidth(),
                icon = Icons.Default.Add,
            )
        }

        Text(
            "支持两类接口：① OpenAI 兼容的 /audio/transcriptions（OpenAI Whisper、Groq、硅基流动、自建 whisper.cpp 等）；" +
                "② 通义千问 Qwen3-ASR-Flash（OpenAI 兼容 chat/completions，input_audio 使用 base64 Data URI）。" +
                "每段音频（≤30 秒）发一次请求，失败自动重试 2 次；401/404/429 等错误会直接给出中文原因。\n" +
                "API Key 只保存在本机应用私有目录（不参与备份/同步）；音频只会在使用 API 引擎转写时发送到你填写的接口。切换回 SenseVoice/Whisper 等本地引擎即完全离线。",
            style = MaterialTheme.typography.bodySmall,
            color = SmColors.TextFaint,
        )
    }

    pendingDelete?.let { p ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            containerColor = SmColors.SurfaceHigh,
            titleContentColor = SmColors.TextPrimary,
            textContentColor = SmColors.TextSecondary,
            title = { Text("删除 API 配置？") },
            text = { Text("将删除「${p.name.ifBlank { p.model }}」及其 API Key。若它正在作为当前引擎且没有其他可用配置，引擎会自动切回 SenseVoice。") },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    vm.deleteApi(p.id)
                }) { Text("删除", color = SmColors.Error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("取消", color = SmColors.TextSecondary) }
            },
        )
    }
}

/**
 * 三级页：添加 / 编辑 API 配置。
 * 新建时可从预设（Qwen3-ASR / OpenAI / Groq / 硅基流动 / 自定义）一键填充，仍可逐项修改。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ApiEditPage(
    vm: ModelsViewModel,
    editing: ApiProfile?,
    onBack: () -> Unit,
    onSaved: () -> Unit,
) {
    val test by vm.apiTest.collectAsStateWithLifecycle()
    var presetKey by rememberSaveable { mutableStateOf(if (editing == null) ApiPresets.ALL.first().key else "custom") }
    var name by rememberSaveable { mutableStateOf(editing?.name ?: "") }
    var protocol by rememberSaveable { mutableStateOf(editing?.protocol ?: ApiProtocols.QWEN_ASR) }
    var baseUrl by rememberSaveable { mutableStateOf(editing?.baseUrl ?: "") }
    var apiKey by rememberSaveable { mutableStateOf(editing?.apiKey ?: "") }
    var model by rememberSaveable { mutableStateOf(editing?.model ?: "") }
    var showKey by rememberSaveable { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    // 新建表单用固定占位 id 关联测试状态；编辑时沿用该配置 id
    val formId = editing?.id ?: "new-api-form"
    val testing = test?.profileId == formId && test?.testing == true
    val profile = ApiProfile(
        id = formId,
        name = name.trim(),
        protocol = protocol,
        baseUrl = baseUrl.trim(),
        apiKey = apiKey.trim(),
        model = model.trim(),
    )

    LaunchedEffect(Unit) { vm.clearApiTest() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
            .padding(top = 8.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PageHeader(
            title = if (editing == null) "添加 API 配置" else "编辑 API 配置",
            subtitle = "保存后可在「API 转写」里测试连接并设为当前引擎",
            onBack = onBack,
        )

        if (editing == null) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("快速填充（可选）", style = MaterialTheme.typography.labelMedium, color = SmColors.TextSecondary)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (p in ApiPresets.ALL) {
                        val sel = p.key == presetKey
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = if (sel) SmColors.Primary.copy(alpha = 0.16f) else SmColors.SurfaceHigh,
                            border = BorderStroke(1.dp, if (sel) SmColors.Primary else SmColors.Border),
                            modifier = Modifier.clickable {
                                presetKey = p.key
                                error = null
                                if (p.key != "custom") {
                                    name = p.name
                                    protocol = p.protocol
                                    baseUrl = p.baseUrl
                                    model = p.model
                                } else {
                                    protocol = ApiProtocols.OPENAI
                                    baseUrl = ""
                                    model = ""
                                }
                            },
                        ) {
                            Text(
                                p.label,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (sel) SmColors.Primary else SmColors.TextSecondary,
                                fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            )
                        }
                    }
                }
                ApiPresets.of(presetKey)?.let { p ->
                    if (p.hint.isNotBlank()) {
                        Text(p.hint, style = MaterialTheme.typography.bodySmall, color = SmColors.TextFaint)
                    }
                }
            }
        }

        SectionCard {
            FieldLabel("名称（显示在引擎列表与历史记录里）")
            ApiTextField(
                value = name,
                onValueChange = { name = it; error = null },
                placeholder = "例如：通义千问 Qwen3-ASR",
            )
            Spacer(Modifier.height(10.dp))

            FieldLabel("接口协议")
            ChipGroup(
                options = ApiProtocols.ALL,
                selected = protocol,
                label = { ApiProtocols.shortLabel(it) },
                onSelect = { protocol = it; error = null },
            )
            Spacer(Modifier.height(10.dp))

            FieldLabel("接口地址（Base URL）")
            ApiTextField(
                value = baseUrl,
                onValueChange = { baseUrl = it; error = null },
                placeholder = "https://…/v1",
                singleLine = true,
            )
            Spacer(Modifier.height(10.dp))

            FieldLabel("API Key")
            ApiTextField(
                value = apiKey,
                onValueChange = { apiKey = it; error = null },
                placeholder = "sk-…",
                singleLine = true,
                visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                trailing = {
                    TextButton(onClick = { showKey = !showKey }) {
                        Text(if (showKey) "隐藏" else "显示", style = MaterialTheme.typography.labelMedium, color = SmColors.Secondary)
                    }
                },
            )
            Spacer(Modifier.height(10.dp))

            FieldLabel("模型名称")
            ApiTextField(
                value = model,
                onValueChange = { model = it; error = null },
                placeholder = "例如：qwen3-asr-flash / whisper-1",
                singleLine = true,
            )
            Spacer(Modifier.height(8.dp))
            Text(protocolHint(protocol), style = MaterialTheme.typography.bodySmall, color = SmColors.TextFaint)
        }

        if (error != null) {
            Text(error!!, style = MaterialTheme.typography.bodySmall, color = SmColors.Error)
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PrimaryButton(
                text = "保存",
                onClick = {
                    // 新建时生成唯一 id（formId 只用于关联测试状态，不能作为保存的 id）
                    val toSave = if (editing == null) {
                        profile.copy(id = "api-" + System.currentTimeMillis().toString(36) + "-" + (System.nanoTime() and 0xFFFF).toString(36))
                    } else {
                        profile
                    }
                    val err = toSave.validationError()
                    if (err != null) {
                        error = err
                    } else {
                        vm.saveApiProfile(toSave).onSuccess { onSaved() }
                            .onFailure { error = it.message ?: "保存失败" }
                    }
                },
                modifier = Modifier.weight(1f),
            )
            SecondaryButton(
                text = if (testing) "测试中…" else "测试连接",
                enabled = !testing,
                onClick = {
                    val err = profile.validationError()
                    error = err
                    if (err == null) vm.testApi(profile, formId)
                },
                contentColor = SmColors.Secondary,
                modifier = Modifier.weight(1f),
            )
        }
        TestStateLine(test, formId)

        Text(
            "API Key 只保存在本机应用私有目录，不参与云同步或系统备份；删除该配置即一并清除。保存后建议点「测试连接」确认地址、密钥与模型都可用（会发送约 1 秒测试音，产生极少费用）。",
            style = MaterialTheme.typography.bodySmall,
            color = SmColors.TextFaint,
        )
    }
}

// --------------------------------------------------------------------------- 小组件

@Composable
private fun FieldLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = SmColors.TextSecondary,
        modifier = Modifier.padding(bottom = 5.dp),
    )
}

@Composable
private fun ApiTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    singleLine: Boolean = true,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    trailing: (@Composable () -> Unit)? = null,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = Modifier.fillMaxWidth(),
        singleLine = singleLine,
        placeholder = { Text(placeholder, style = MaterialTheme.typography.bodyLarge, color = SmColors.TextFaint) },
        textStyle = MaterialTheme.typography.bodyLarge,
        visualTransformation = visualTransformation,
        trailingIcon = trailing,
        shape = RoundedCornerShape(12.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = SmColors.TextPrimary,
            unfocusedTextColor = SmColors.TextPrimary,
            focusedBorderColor = SmColors.Primary,
            unfocusedBorderColor = SmColors.Border,
            cursorColor = SmColors.Primary,
            focusedContainerColor = SmColors.SurfaceHigh,
            unfocusedContainerColor = SmColors.SurfaceHigh,
        ),
    )
}

@Composable
private fun TestStateLine(test: ApiTestState?, profileId: String) {
    if (test == null || test.profileId != profileId) return
    Spacer(Modifier.height(6.dp))
    val color = when {
        test.testing -> SmColors.TextSecondary
        test.ok -> SmColors.Success
        else -> SmColors.Error
    }
    Text(test.message, style = MaterialTheme.typography.bodySmall, color = color)
}

private fun protocolHint(protocol: String): String = when (protocol) {
    ApiProtocols.QWEN_ASR ->
        "通义千问 Qwen3-ASR-Flash：OpenAI 兼容 chat/completions，音频以 base64 Data URI 传入；单次 ≤5 分钟、base64 后 ≤10MB。" +
            "本应用按 VAD 段逐段上传（每段 ≤30 秒），无句级时间戳，字幕按 VAD 段对齐。" +
            "API Key 在阿里云百炼控制台获取；如控制台给出的接口地址带业务空间 ID（形如 https://<空间ID>.cn-beijing.maas.aliyuncs.com/compatible-mode/v1），请整段替换 Base URL。"
    ApiProtocols.OPENAI ->
        "OpenAI 兼容 /audio/transcriptions：multipart 上传 16k 单声道 WAV。Whisper 家族会返回 verbose_json 句级时间戳；" +
            "服务不支持 verbose_json 时自动回退为 json（按 VAD 段对齐）。Base URL 需带版本路径（如 https://api.openai.com/v1），也可直接填完整端点。"
    else -> ""
}
