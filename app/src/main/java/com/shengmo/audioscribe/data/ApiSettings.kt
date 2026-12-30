package com.shengmo.audioscribe.data

import android.content.Context
import android.content.SharedPreferences
import com.shengmo.audioscribe.log.SmLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * 在线 API 引擎的协议类型与地址规则（纯 Kotlin，可单测）。
 *
 *  - openai：OpenAI 兼容的 `/audio/transcriptions`（multipart 上传 wav；Whisper 家族、SiliconFlow、
 *    Groq、自建 whisper.cpp server 等均兼容；支持 verbose_json 时会拿到句级时间戳）；
 *  - qwen-asr：通义千问 Qwen3-ASR-Flash 的 OpenAI 兼容 `chat/completions` 接口
 *    （input_audio 传 base64 data URI，单次 ≤ 5 分钟且 base64 ≤ 10MB，本应用按 VAD 段逐段发送）。
 */
object ApiProtocols {
    const val OPENAI = "openai"
    const val QWEN_ASR = "qwen-asr"

    val ALL: List<String> = listOf(QWEN_ASR, OPENAI)

    /** 界面上展示的协议全称。 */
    fun label(protocol: String): String = when (protocol) {
        QWEN_ASR -> "通义千问 Qwen3-ASR（OpenAI 兼容 chat）"
        OPENAI -> "OpenAI 兼容转写接口（/audio/transcriptions）"
        else -> protocol
    }

    /** 概览/列表里用的短标签。 */
    fun shortLabel(protocol: String): String = when (protocol) {
        QWEN_ASR -> "通义千问 Qwen3-ASR"
        OPENAI -> "OpenAI 兼容"
        else -> protocol
    }

    fun isSupported(protocol: String): Boolean = protocol in ALL

    /** 去掉首尾空白与末尾斜杠；允许用户直接粘贴完整端点（含 /audio/transcriptions 或 /chat/completions）。 */
    fun normalizeBaseUrl(baseUrl: String): String = baseUrl.trim().trimEnd('/')

    fun endpointOf(baseUrl: String, protocol: String): String {
        val b = normalizeBaseUrl(baseUrl)
        if (b.isEmpty()) return ""
        if (b.endsWith("/audio/transcriptions") || b.endsWith("/chat/completions")) return b
        return when (protocol) {
            QWEN_ASR -> "$b/chat/completions"
            else -> "$b/audio/transcriptions"
        }
    }

    /** 只接受 http/https 且带主机名的地址。 */
    fun isValidHttpUrl(value: String): Boolean {
        val s = value.trim()
        if (!s.startsWith("http://") && !s.startsWith("https://")) return false
        return runCatching {
            val uri = java.net.URI(s)
            (uri.scheme == "http" || uri.scheme == "https") && !uri.host.isNullOrBlank()
        }.getOrDefault(false)
    }

    /** 界面展示用的密钥掩码：保留前 4 位与后 4 位。 */
    fun maskKey(key: String): String {
        val k = key.trim()
        return when {
            k.isEmpty() -> "未填写"
            k.length <= 8 -> "•".repeat(k.length)
            else -> "${k.take(4)}••••••${k.takeLast(4)}"
        }
    }
}

/** 一条 API 转写配置。密钥只保存在本机应用私有 SharedPreferences 里（不做云端同步）。 */
data class ApiProfile(
    val id: String,
    val name: String,
    val protocol: String = ApiProtocols.QWEN_ASR,
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
    val enableItn: Boolean = true,
) {
    val protocolLabel: String get() = ApiProtocols.label(protocol)
    val protocolShortLabel: String get() = ApiProtocols.shortLabel(protocol)
    val maskedKey: String get() = ApiProtocols.maskKey(apiKey)

    /** 保存前校验；返回 null 表示可用，否则为中文原因。 */
    fun validationError(): String? {
        if (!ApiProtocols.isSupported(protocol)) return "不支持的接口协议：$protocol"
        if (!ApiProtocols.isValidHttpUrl(baseUrl)) return "请填写正确的接口地址（Base URL，以 http:// 或 https:// 开头）"
        if (apiKey.isBlank()) return "请填写 API Key"
        if (apiKey.any { it == '\n' || it == '\r' }) return "API Key 不能包含换行"
        if (model.isBlank()) return "请填写模型名称"
        if (model.any { it == '\n' || it == '\r' }) return "模型名称不能包含换行"
        return null
    }

    fun isUsable(): Boolean = validationError() == null

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("protocol", protocol)
        put("baseUrl", baseUrl)
        put("apiKey", apiKey)
        put("model", model)
        put("enableItn", enableItn)
    }
}

/** ApiProfile 列表的 JSON 存取（纯 Kotlin，可单测）。 */
object ApiProfiles {
    fun parseList(json: String?): List<ApiProfile> {
        if (json.isNullOrBlank()) return emptyList()
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val out = ArrayList<ApiProfile>(arr.length())
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id", "").trim()
            if (id.isEmpty() || !seen.add(id)) continue
            val protocol = o.optString("protocol", ApiProtocols.QWEN_ASR).let {
                if (ApiProtocols.isSupported(it)) it else ApiProtocols.QWEN_ASR
            }
            out.add(
                ApiProfile(
                    id = id,
                    name = o.optString("name", "").trim(),
                    protocol = protocol,
                    baseUrl = ApiProtocols.normalizeBaseUrl(o.optString("baseUrl", "")),
                    apiKey = o.optString("apiKey", "").trim(),
                    model = o.optString("model", "").trim(),
                    enableItn = o.optBoolean("enableItn", true),
                )
            )
        }
        return out
    }

    fun serialize(list: List<ApiProfile>): String {
        val arr = JSONArray()
        for (p in list) arr.put(p.toJson())
        return arr.toString()
    }
}

/** 新增 API 配置时的一键预设（选择后填充协议、Base URL 与模型，仍可修改）。 */
data class ApiPreset(
    val key: String,
    val label: String,
    val name: String,
    val protocol: String,
    val baseUrl: String,
    val model: String,
    val hint: String = "",
)

object ApiPresets {
    val ALL: List<ApiPreset> = listOf(
        ApiPreset(
            key = "qwen",
            label = "通义千问 Qwen3-ASR",
            name = "通义千问 Qwen3-ASR",
            protocol = ApiProtocols.QWEN_ASR,
            baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
            model = "qwen3-asr-flash",
            hint = "阿里云百炼控制台获取 API Key；单次 ≤5 分钟、10MB，本应用按 VAD 段逐段上传（每段 ≤30 秒）。",
        ),
        ApiPreset(
            key = "openai",
            label = "OpenAI Whisper",
            name = "OpenAI Whisper",
            protocol = ApiProtocols.OPENAI,
            baseUrl = "https://api.openai.com/v1",
            model = "whisper-1",
            hint = "OpenAI 平台 API Key；支持 verbose_json 句级时间戳。",
        ),
        ApiPreset(
            key = "groq",
            label = "Groq Whisper",
            name = "Groq Whisper",
            protocol = ApiProtocols.OPENAI,
            baseUrl = "https://api.groq.com/openai/v1",
            model = "whisper-large-v3-turbo",
            hint = "Groq 控制台 API Key；速度较快，支持 verbose_json 句级时间戳。",
        ),
        ApiPreset(
            key = "siliconflow",
            label = "硅基流动 SenseVoice",
            name = "硅基流动 SenseVoice",
            protocol = ApiProtocols.OPENAI,
            baseUrl = "https://api.siliconflow.cn/v1",
            model = "FunAudioLLM/SenseVoiceSmall",
            hint = "硅基流动控制台 API Key；无句级时间戳，按 VAD 段对齐。",
        ),
        ApiPreset(
            key = "custom",
            label = "自定义",
            name = "",
            protocol = ApiProtocols.OPENAI,
            baseUrl = "",
            model = "",
            hint = "填写任意兼容接口；Base URL 需包含版本路径（如 https://host/v1）。",
        ),
    )

    fun of(key: String): ApiPreset? = ALL.firstOrNull { it.key == key }
}

/**
 * API 转写配置仓库：配置列表 + 当前启用配置，持久化到 SharedPreferences("sm_api")。
 *
 * 说明：密钥按明文保存在应用私有目录（未 root 设备上其他应用无法读取），不上传、不参与备份
 * （Manifest 已 allowBackup=false）；如设备借给他人，可在「API 转写」页删除配置。
 */
object ApiSettings {
    /** 作为默认引擎写入 AppSettings.defaultEngineId 的特殊 id。 */
    const val ENGINE_ID = "api"

    private const val PREFS = "sm_api"
    private const val KEY_PROFILES = "profiles"
    private const val KEY_ACTIVE = "active_id"

    @Volatile
    private var prefs: SharedPreferences? = null

    private val _profiles = MutableStateFlow<List<ApiProfile>>(emptyList())
    val profiles: StateFlow<List<ApiProfile>> = _profiles

    private val _activeId = MutableStateFlow<String?>(null)
    val activeId: StateFlow<String?> = _activeId

    private val _configured = MutableStateFlow(false)
    /** 当前启用的配置是否完整可用（界面「已配置 / 未配置」）。 */
    val configured: StateFlow<Boolean> = _configured

    fun init(context: Context) {
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        _profiles.value = ApiProfiles.parseList(p.getString(KEY_PROFILES, null))
        val savedActive = p.getString(KEY_ACTIVE, null)
        _activeId.value = savedActive?.takeIf { id -> _profiles.value.any { it.id == id } }
            ?: _profiles.value.firstOrNull()?.id
        refreshDerived()
        SmLog.i("Api", "API 配置加载完成：共 ${_profiles.value.size} 个，当前=${activeProfile()?.name ?: "无"}，可用=${_configured.value}")
    }

    /** 当前启用的 API 配置（若 activeId 已失效则回退到列表第一个）。 */
    fun activeProfile(): ApiProfile? {
        val list = _profiles.value
        return list.firstOrNull { it.id == _activeId.value } ?: list.firstOrNull()
    }

    fun isConfigured(): Boolean = activeProfile()?.isUsable() == true

    /** 新增或更新一条配置；首次保存自动设为当前配置。 */
    @Synchronized
    fun save(profile: ApiProfile): Result<ApiProfile> {
        val fixed = profile.copy(
            name = profile.name.trim().ifEmpty { profile.model.trim().ifEmpty { "我的 API" } },
            baseUrl = ApiProtocols.normalizeBaseUrl(profile.baseUrl),
            apiKey = profile.apiKey.trim(),
            model = profile.model.trim(),
        )
        val err = fixed.validationError()
        if (err != null) return Result.failure(IllegalArgumentException(err))
        val list = _profiles.value.toMutableList()
        val idx = list.indexOfFirst { it.id == fixed.id }
        val isNew = idx < 0
        if (isNew) list.add(fixed) else list[idx] = fixed
        _profiles.value = list
        // 新增的配置自动设为「当前 API 配置」，用户保存后即可在 API 页直接测试/使用
        if (isNew) _activeId.value = fixed.id
        persist()
        SmLog.i("Api", "已保存 API 配置：${fixed.name}（${fixed.protocolLabel} / ${fixed.model} / ${fixed.baseUrl}），当前=${activeProfile()?.name}")
        return Result.success(fixed)
    }

    /** 删除一条配置；若删的是当前配置，自动切到剩余第一条（没有则置空）。 */
    @Synchronized
    fun delete(id: String): Boolean {
        val target = _profiles.value.firstOrNull { it.id == id } ?: return false
        val list = _profiles.value.filterNot { it.id == id }
        _profiles.value = list
        if (_activeId.value == id) {
            _activeId.value = list.firstOrNull()?.id
        }
        persist()
        SmLog.w("Api", "已删除 API 配置：${target.name}，剩余 ${list.size} 个")
        return true
    }

    @Synchronized
    fun setActive(id: String): Boolean {
        if (_profiles.value.none { it.id == id }) return false
        _activeId.value = id
        persist()
        SmLog.i("Api", "当前 API 配置切换为：${activeProfile()?.name}")
        return true
    }

    private fun persist() {
        prefs?.edit()
            ?.putString(KEY_PROFILES, ApiProfiles.serialize(_profiles.value))
            ?.putString(KEY_ACTIVE, _activeId.value)
            ?.apply()
        refreshDerived()
    }

    private fun refreshDerived() {
        _configured.value = isConfigured()
    }
}
