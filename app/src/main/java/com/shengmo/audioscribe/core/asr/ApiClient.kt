package com.shengmo.audioscribe.core.asr

import com.shengmo.audioscribe.core.Lang
import com.shengmo.audioscribe.core.Segment
import com.shengmo.audioscribe.core.TimeSource
import com.shengmo.audioscribe.data.ApiProfile
import com.shengmo.audioscribe.data.ApiProtocols
import com.shengmo.audioscribe.log.SmLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.Base64
import javax.net.ssl.SSLException

/** API 调用失败（消息已整理成中文，可直接展示给用户）。 */
class ApiException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * 在线 API 转写客户端（不依赖第三方网络库，使用 HttpURLConnection + org.json）。
 *
 * 两种协议：
 *  - openai：POST {baseUrl}/audio/transcriptions，multipart 上传 16k 单声道 WAV，
 *    优先 response_format=verbose_json 拿句级时间戳；服务不支持时自动降级为 json；
 *  - qwen-asr：POST {baseUrl}/chat/completions，input_audio 传 data:audio/wav;base64,…，
 *    无时间戳，返回单段文本（时间轴由外层 VAD 分段决定）。
 *
 * 每个 VAD 段（≤30 秒）发一次请求：既满足 Qwen3-ASR 单次 ≤5 分钟 / 10MB 的限制，
 * 也让字幕时间轴天然对齐 VAD 段；失败按指数退避重试（仅网络错误 / 429 / 5xx），
 * 4xx 直接给出可读原因。取消协程时会断开当前连接。
 */
object ApiClient {
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 180_000
    private const val MAX_ATTEMPTS = 3
    private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024

    data class HttpResponse(val code: Int, val body: String)

    // ------------------------------------------------------------------ 对外入口

    /**
     * 对一段 16k 单声道音频（wavBytes 为完整 WAV 文件）做识别，返回相对该段起点的时间分段。
     * 供 [ApiAsrEngine] 调用；阻塞网络操作在 IO 调度器执行。
     */
    suspend fun transcribe(profile: ApiProfile, wavBytes: ByteArray, durationMs: Long, lang: Lang): List<Segment> {
        val t0 = System.currentTimeMillis()
        val endpoint = ApiProtocols.endpointOf(profile.baseUrl, profile.protocol)
        SmLog.i(
            "Api",
            "开始调用：${profile.name}（${profile.protocolShortLabel} · ${profile.model}），音频 ${wavBytes.size} 字节 / ${durationMs} ms，语种=${lang.label}，端点=$endpoint"
        )
        val segs = withContext(Dispatchers.IO) {
            when (profile.protocol) {
                ApiProtocols.QWEN_ASR -> transcribeQwen(profile, wavBytes, durationMs, lang)
                else -> transcribeOpenAi(profile, wavBytes, durationMs, lang)
            }
        }
        SmLog.i("Api", "调用完成：${segs.size} 条、${segs.sumOf { it.text.length }} 字，耗时 ${System.currentTimeMillis() - t0} ms")
        return segs
    }

    /** 用 1 秒测试音验证地址、密钥与模型是否可用。 */
    suspend fun test(profile: ApiProfile): Result<String> {
        return try {
            val err = profile.validationError()
            if (err != null) return Result.failure(ApiException(err))
            val n = 16000
            val samples = FloatArray(n) { i ->
                val fade = minOf(1.0, i / 400.0, (n - 1 - i) / 400.0).coerceAtLeast(0.0)
                (Math.sin(2.0 * Math.PI * 440.0 * i / 16000.0) * 0.25 * fade).toFloat()
            }
            val wav = pcmToWav(samples, 16000)
            val segs = transcribe(profile, wav, 1000L, Lang.AUTO)
            val chars = segs.sumOf { it.text.length }
            Result.success("连接成功：接口可用，模型返回 $chars 个字符（本次测试消耗约 1 秒音频）")
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            Result.failure(e)
        } catch (t: Throwable) {
            Result.failure(ApiException(mapException(t, profile.baseUrl).message ?: "连接失败", t))
        }
    }

    // ------------------------------------------------------------------ 协议实现

    private suspend fun transcribeOpenAi(profile: ApiProfile, wavBytes: ByteArray, durationMs: Long, lang: Lang): List<Segment> {
        var format = "verbose_json"
        var withLang = lang != Lang.AUTO
        val endpoint = ApiProtocols.endpointOf(profile.baseUrl, profile.protocol)
        var round = 0
        while (round < 3) {
            round++
            val (contentType, body) = buildOpenAiMultipart(profile, wavBytes, format, if (withLang) lang.whisperCode else null)
            val res = postWithRetry(endpoint, profile.apiKey, contentType, body)
            if (res.code in 200..299) {
                if (format != "verbose_json") SmLog.i("Api", "该服务不支持 verbose_json，已按 json 格式解析（无句级时间戳）")
                return parseOpenAiResponse(res.body, durationMs)
            }
            val lower = res.body.lowercase()
            if (format == "verbose_json" && (res.code == 400 || res.code == 422) &&
                (lower.contains("response_format") || lower.contains("verbose_json"))
            ) {
                SmLog.w("Api", "服务不支持 response_format=verbose_json，降级为 json 重试")
                format = "json"
                continue
            }
            if (withLang && (res.code == 400 || res.code == 422) && lower.contains("language")) {
                SmLog.w("Api", "服务不接受 language 参数，去掉后重试")
                withLang = false
                continue
            }
            throw ApiException(errorMessage(res.code, res.body))
        }
        throw ApiException("API 请求失败（响应格式协商未通过）")
    }

    private suspend fun transcribeQwen(profile: ApiProfile, wavBytes: ByteArray, durationMs: Long, lang: Lang): List<Segment> {
        val dataUri = "data:audio/wav;base64," + Base64.getEncoder().encodeToString(wavBytes)
        val body = buildQwenBody(profile, dataUri, lang).toByteArray(Charsets.UTF_8)
        val endpoint = ApiProtocols.endpointOf(profile.baseUrl, profile.protocol)
        val res = postWithRetry(endpoint, profile.apiKey, "application/json; charset=utf-8", body)
        if (res.code !in 200..299) throw ApiException(errorMessage(res.code, res.body))
        val text = parseQwenText(res.body)
        return if (text.isBlank()) emptyList() else listOf(Segment(0L, durationMs.coerceAtLeast(1L), text, TimeSource.VAD))
    }

    // ------------------------------------------------------------------ 请求构造（可单测）

    /** 构造 OpenAI 兼容 /audio/transcriptions 的 multipart/form-data 请求体。 */
    internal fun buildOpenAiMultipart(
        profile: ApiProfile,
        wavBytes: ByteArray,
        responseFormat: String,
        language: String?,
    ): Pair<String, ByteArray> {
        val boundary = "----ShengMoBoundary" + System.nanoTime().toString(16)
        val out = ByteArrayOutputStream(wavBytes.size + 1024)
        fun text(s: String) = out.write(s.toByteArray(Charsets.UTF_8))
        text("--$boundary\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\n${profile.model}\r\n")
        text("--$boundary\r\nContent-Disposition: form-data; name=\"response_format\"\r\n\r\n$responseFormat\r\n")
        if (!language.isNullOrBlank()) {
            text("--$boundary\r\nContent-Disposition: form-data; name=\"language\"\r\n\r\n$language\r\n")
        }
        text("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"audio.wav\"\r\nContent-Type: audio/wav\r\n\r\n")
        out.write(wavBytes)
        text("\r\n--$boundary--\r\n")
        return "multipart/form-data; boundary=$boundary" to out.toByteArray()
    }

    /** 构造 Qwen3-ASR 的 chat/completions 请求体（OpenAI 兼容模式，input_audio 为 base64 Data URI）。 */
    internal fun buildQwenBody(profile: ApiProfile, dataUri: String, lang: Lang): String {
        val content = JSONArray().put(
            JSONObject()
                .put("type", "input_audio")
                .put("input_audio", JSONObject().put("data", dataUri))
        )
        val messages = JSONArray().put(JSONObject().put("role", "user").put("content", content))
        val asrOptions = JSONObject().put("enable_itn", profile.enableItn)
        if (lang != Lang.AUTO) asrOptions.put("language", lang.whisperCode)
        return JSONObject()
            .put("model", profile.model)
            .put("messages", messages)
            .put("stream", false)
            .put("asr_options", asrOptions)
            .toString()
    }

    // ------------------------------------------------------------------ 响应解析（可单测）

    /**
     * 解析 OpenAI 兼容响应：
     *  - `{"text":"...", "segments":[{"start":0.0,"end":1.2,"text":"..."}]}` → 使用 segments 句级时间戳；
     *  - 只有 `{"text":"..."}` 或纯文本 → 单段（时间由外层 VAD 段决定）。
     */
    fun parseOpenAiResponse(body: String, durationMs: Long): List<Segment> {
        val dur = durationMs.coerceAtLeast(1L)
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return emptyList()
        val root = runCatching { JSONObject(trimmed) }.getOrNull()
            ?: return listOf(Segment(0L, dur, trimmed, TimeSource.VAD))
        val text = root.optString("text", "").trim()
        val out = ArrayList<Segment>()
        val segs = root.optJSONArray("segments")
        if (segs != null) {
            for (i in 0 until segs.length()) {
                val s = segs.optJSONObject(i) ?: continue
                val t = s.optString("text", "").trim()
                if (t.isEmpty()) continue
                val startMs = (s.optDouble("start", 0.0) * 1000.0).toLong().coerceIn(0L, dur)
                val endRaw = (s.optDouble("end", 0.0) * 1000.0).toLong().coerceIn(0L, dur)
                val endMs = maxOf(endRaw, startMs + 1L).coerceAtMost(dur)
                if (endMs <= startMs) continue
                out.add(Segment(startMs, endMs, t, TimeSource.ENGINE))
            }
        }
        if (out.isNotEmpty()) return out
        return if (text.isEmpty()) emptyList() else listOf(Segment(0L, dur, text, TimeSource.VAD))
    }

    /**
     * 解析 Qwen3-ASR（OpenAI 兼容 chat）响应中的文本：
     * `choices[0].message.content` 可能是字符串、`[{"text":"..."}]` 数组或 `{"text":"..."}` 对象。
     */
    fun parseQwenText(body: String): String {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return ""
        val root = runCatching { JSONObject(trimmed) }.getOrNull() ?: return ""
        val choice = root.optJSONArray("choices")?.optJSONObject(0) ?: return ""
        val content = choice.optJSONObject("message")?.opt("content") ?: return ""
        return when (content) {
            is String -> content.trim()
            is JSONArray -> buildString {
                for (i in 0 until content.length()) {
                    when (val item = content.opt(i)) {
                        is String -> append(item)
                        is JSONObject -> append(item.optString("text", ""))
                    }
                }
            }.trim()
            is JSONObject -> content.optString("text", "").trim()
            else -> ""
        }
    }

    // ------------------------------------------------------------------ 错误文案（可单测）

    /** 非 2xx 响应的中文错误说明（附带服务端返回的简短原因）。 */
    fun errorMessage(code: Int, body: String): String {
        val base = when (code) {
            400 -> "请求参数有误（HTTP 400）"
            401 -> "API Key 无效或未授权（HTTP 401）"
            403 -> "没有访问权限或账户受限（HTTP 403）"
            404 -> "接口地址或模型名称不正确（HTTP 404），请检查 Base URL 与模型"
            413 -> "音频文件过大（HTTP 413）"
            422 -> "请求参数无法处理（HTTP 422）"
            429 -> "请求过于频繁或额度不足（HTTP 429），请稍后再试"
            in 300..399 -> "接口返回重定向（HTTP $code），请检查 Base URL（http/https 与路径）"
            in 500..599 -> "API 服务端错误（HTTP $code），请稍后重试"
            else -> "API 请求失败（HTTP $code）"
        }
        val detail = extractErrorDetail(body)
        return if (detail.isBlank()) base else "$base：$detail"
    }

    internal fun extractErrorDetail(body: String): String {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return ""
        val parsed = runCatching { JSONObject(trimmed) }.getOrNull()
        val raw = if (parsed == null) {
            trimmed
        } else {
            when (val err = parsed.opt("error")) {
                is JSONObject -> err.optString("message").ifBlank { err.optString("code") }
                is String -> err
                else -> parsed.optString("message").ifBlank { parsed.optString("msg") }.ifBlank { parsed.optString("detail") }
            }
        }
        return raw.trim().replace(Regex("\\s+"), " ").take(200)
    }

    // ------------------------------------------------------------------ WAV 编码（可单测）

    /** 把 [-1,1] 的浮点采样编码为 16-bit 单声道 PCM WAV（44 字节标准头）。 */
    fun pcmToWav(samples: FloatArray, sampleRate: Int): ByteArray {
        val dataBytes = samples.size * 2
        val out = ByteArray(44 + dataBytes)
        fun le16(offset: Int, v: Int) {
            out[offset] = (v and 0xFF).toByte()
            out[offset + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        fun le32(offset: Int, v: Int) {
            out[offset] = (v and 0xFF).toByte()
            out[offset + 1] = ((v ushr 8) and 0xFF).toByte()
            out[offset + 2] = ((v ushr 16) and 0xFF).toByte()
            out[offset + 3] = ((v ushr 24) and 0xFF).toByte()
        }
        "RIFF".toByteArray(Charsets.US_ASCII).copyInto(out, 0)
        le32(4, 36 + dataBytes)
        "WAVE".toByteArray(Charsets.US_ASCII).copyInto(out, 8)
        "fmt ".toByteArray(Charsets.US_ASCII).copyInto(out, 12)
        le32(16, 16)
        le16(20, 1) // PCM
        le16(22, 1) // 单声道
        le32(24, sampleRate)
        le32(28, sampleRate * 2) // 字节率
        le16(32, 2) // 块对齐
        le16(34, 16) // 位深
        "data".toByteArray(Charsets.US_ASCII).copyInto(out, 36)
        le32(40, dataBytes)
        var p = 44
        for (s in samples) {
            val clamped = if (s > 1f) 1f else if (s < -1f) -1f else s
            val v = (clamped * 32767f).toInt()
            out[p] = (v and 0xFF).toByte()
            out[p + 1] = ((v shr 8) and 0xFF).toByte()
            p += 2
        }
        return out
    }

    // ------------------------------------------------------------------ 网络层

    private suspend fun postWithRetry(url: String, apiKey: String, contentType: String, body: ByteArray): HttpResponse {
        var lastError: Throwable? = null
        for (attempt in 1..MAX_ATTEMPTS) {
            try {
                val res = post(url, apiKey, contentType, body)
                if ((res.code == 429 || res.code >= 500) && attempt < MAX_ATTEMPTS) {
                    val wait = if (attempt == 1) 1200L else 3000L
                    SmLog.w("Api", "HTTP ${res.code}，${wait} ms 后重试（第 $attempt 次失败）")
                    delay(wait)
                    continue
                }
                return res
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                lastError = e
                if (attempt < MAX_ATTEMPTS) {
                    SmLog.w("Api", "${e.message}，稍后重试（第 $attempt 次失败）")
                    delay(1500L * attempt)
                    continue
                }
                throw e
            } catch (t: Throwable) {
                lastError = t
                if (attempt < MAX_ATTEMPTS) {
                    SmLog.w("Api", "网络异常 ${t.javaClass.simpleName}: ${t.message}，稍后重试（第 $attempt 次失败）")
                    delay(1500L * attempt)
                    continue
                }
                throw mapException(t, url)
            }
        }
        throw mapException(lastError ?: IOException("未知网络错误"), url)
    }

    @OptIn(InternalCoroutinesApi::class)
    private suspend fun post(url: String, apiKey: String, contentType: String, body: ByteArray): HttpResponse =
        withContext(Dispatchers.IO) {
            val conn = URL(url).openConnection() as HttpURLConnection
            val job = currentCoroutineContext()[Job]
            // onCancelling=true：取消一开始就断开连接，打断阻塞中的读取（普通 invokeOnCompletion 要等任务结束才触发）
            val cancelHandle = job?.invokeOnCompletion(onCancelling = true) { cause ->
                if (cause != null) runCatching { conn.disconnect() }
            }
            try {
                conn.requestMethod = "POST"
                conn.connectTimeout = CONNECT_TIMEOUT_MS
                conn.readTimeout = READ_TIMEOUT_MS
                conn.doOutput = true
                conn.useCaches = false
                conn.setRequestProperty("Authorization", "Bearer ${apiKey.trim()}")
                conn.setRequestProperty("Content-Type", contentType)
                conn.setRequestProperty("Accept", "application/json")
                conn.setRequestProperty("User-Agent", "ShengMo")
                // 注意：不要用 setFixedLengthStreamingMode —— 在流式模式下收到 401 时 JDK 会抛
                // HttpRetryException 且 errorStream 为空，拿不到服务端返回的错误说明。
                // 单段音频 ≤1MB 左右，默认缓冲模式的内存开销可接受。
                conn.outputStream.use { it.write(body) }
                val code = conn.responseCode
                val stream = if (code in 200..299) {
                    conn.inputStream
                } else {
                    // JDK 的 HttpURLConnection 在部分错误码（如 401）下要等 inputStream 抛异常后才填充 errorStream，
                    // 这里先触发一次再取 errorStream，才能读到服务端返回的错误详情。
                    runCatching { conn.inputStream }.getOrNull() ?: conn.errorStream
                }
                val text = stream?.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total <= MAX_RESPONSE_BYTES) out.write(buf, 0, n)
                    }
                    out.toString("UTF-8")
                } ?: ""
                HttpResponse(code, text)
            } catch (e: CancellationException) {
                runCatching { conn.disconnect() }
                throw e
            } catch (t: Throwable) {
                runCatching { conn.disconnect() }
                // 若是协程取消触发的 disconnect（表现为 IOException），转回取消异常
                currentCoroutineContext().ensureActive()
                throw t
            } finally {
                cancelHandle?.dispose()
            }
        }

    /** 把网络层异常翻译成用户能看懂的中文提示。 */
    internal fun mapException(t: Throwable, url: String): ApiException {
        if (t is ApiException) return t
        val host = runCatching { URL(url).host }.getOrNull() ?: url
        val msg = when (t) {
            is SocketTimeoutException -> "API 请求超时（等待响应超过 ${READ_TIMEOUT_MS / 1000} 秒），请检查网络或稍后重试"
            is UnknownHostException -> "无法解析域名 $host，请检查网络连接或接口地址"
            is ConnectException -> "无法连接到 $host，请检查网络连接或接口地址"
            is SSLException -> "HTTPS 安全连接失败（$host）：${t.message ?: "证书或协议错误"}"
            is IOException -> "网络请求失败：${t.message ?: t.javaClass.simpleName}"
            else -> "API 请求异常：${t.message ?: t.javaClass.simpleName}"
        }
        return ApiException(msg, t)
    }
}
