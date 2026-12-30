package com.shengmo.audioscribe.core.asr

import com.shengmo.audioscribe.core.Lang
import com.shengmo.audioscribe.core.TimeSource
import com.shengmo.audioscribe.data.ApiProfile
import com.shengmo.audioscribe.data.ApiProfiles
import com.shengmo.audioscribe.data.ApiProtocols
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ApiClientTest {

    private fun profile(
        protocol: String = ApiProtocols.QWEN_ASR,
        baseUrl: String = "https://dashscope.aliyuncs.com/compatible-mode/v1",
        apiKey: String = "sk-test-12345678",
        model: String = "qwen3-asr-flash",
    ) = ApiProfile(id = "p1", name = "测试", protocol = protocol, baseUrl = baseUrl, apiKey = apiKey, model = model)

    @Test
    fun endpoint_appends_protocol_path_and_keeps_full_endpoint() {
        assertEquals(
            "https://api.openai.com/v1/audio/transcriptions",
            ApiProtocols.endpointOf("https://api.openai.com/v1/", ApiProtocols.OPENAI),
        )
        assertEquals(
            "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions",
            ApiProtocols.endpointOf("  https://dashscope.aliyuncs.com/compatible-mode/v1///  ", ApiProtocols.QWEN_ASR),
        )
        // 用户直接粘贴完整端点时原样使用，不重复拼接
        assertEquals(
            "https://my.host/v1/audio/transcriptions",
            ApiProtocols.endpointOf("https://my.host/v1/audio/transcriptions", ApiProtocols.OPENAI),
        )
        assertEquals(
            "https://my.host/v1/chat/completions",
            ApiProtocols.endpointOf("https://my.host/v1/chat/completions", ApiProtocols.QWEN_ASR),
        )
        assertEquals("", ApiProtocols.endpointOf("   ", ApiProtocols.OPENAI))
    }

    @Test
    fun url_validation_accepts_http_and_https_only() {
        assertTrue(ApiProtocols.isValidHttpUrl("https://api.openai.com/v1"))
        assertTrue(ApiProtocols.isValidHttpUrl("http://192.168.1.5:8080/v1"))
        assertFalse(ApiProtocols.isValidHttpUrl("api.openai.com/v1"))
        assertFalse(ApiProtocols.isValidHttpUrl("ftp://example.com/v1"))
        assertFalse(ApiProtocols.isValidHttpUrl("https://"))
        assertFalse(ApiProtocols.isValidHttpUrl(""))
    }

    @Test
    fun key_mask_hides_middle_of_long_keys() {
        assertEquals("未填写", ApiProtocols.maskKey(""))
        assertEquals("••••", ApiProtocols.maskKey("abcd"))
        assertEquals("sk-t••••••5678", ApiProtocols.maskKey("sk-test-12345678"))
    }

    @Test
    fun profile_validation_rejects_missing_or_bad_fields() {
        assertNull(profile().validationError())

        assertNotNull(profile(protocol = "unknown").validationError())
        assertNotNull(profile(baseUrl = "api.openai.com").validationError())
        assertNotNull(profile(apiKey = "  ").validationError())
        assertNotNull(profile(model = "").validationError())
        assertNotNull(profile(apiKey = "sk-abc\nX-Evil: 1").validationError())
        assertNotNull(profile(model = "qwen\nInjected").validationError())

        // 合法配置即使 key 较短也通过；超长 key 不做上限限制
        assertNull(profile(apiKey = "k").validationError())
    }

    @Test
    fun profile_json_round_trips_and_skips_invalid_entries() {
        val a = profile()
        val b = ApiProfile(
            id = "p2",
            name = "OpenAI Whisper",
            protocol = ApiProtocols.OPENAI,
            baseUrl = "https://api.openai.com/v1/",
            apiKey = "sk-xyz",
            model = "whisper-1",
            enableItn = false,
        )
        val json = ApiProfiles.serialize(listOf(a, b))
        val parsed = ApiProfiles.parseList(json)
        assertEquals(2, parsed.size)
        assertEquals(a, parsed[0])
        // baseUrl 末尾斜杠被规范化
        assertEquals("https://api.openai.com/v1", parsed[1].baseUrl)
        assertEquals(ApiProtocols.OPENAI, parsed[1].protocol)
        assertFalse(parsed[1].enableItn)

        // 损坏 JSON / 缺 id / 重复 id 时安全跳过
        assertTrue(ApiProfiles.parseList("not json").isEmpty())
        assertTrue(ApiProfiles.parseList(null).isEmpty())
        val dirty = """[
            {"id":"dup","name":"A","protocol":"openai","baseUrl":"https://a.com/v1","apiKey":"k","model":"m"},
            {"id":"dup","name":"B","protocol":"openai","baseUrl":"https://b.com/v1","apiKey":"k","model":"m"},
            {"name":"无 id","protocol":"openai","baseUrl":"https://c.com/v1","apiKey":"k","model":"m"},
            {"id":"bad-proto","name":"C","protocol":"weird","baseUrl":"https://d.com/v1","apiKey":"k","model":"m"}
        ]""".trimIndent()
        val cleaned = ApiProfiles.parseList(dirty)
        assertEquals(2, cleaned.size)
        assertEquals("A", cleaned[0].name)
        assertEquals("bad-proto", cleaned[1].id)
        // 不认识的协议回退到 qwen-asr，保证仍可编辑修正
        assertEquals(ApiProtocols.QWEN_ASR, cleaned[1].protocol)
    }

    @Test
    fun pcm_to_wav_builds_valid_pcm16_mono_header_and_samples() {
        val samples = floatArrayOf(-1f, 0f, 1f, 0.5f)
        val wav = ApiClient.pcmToWav(samples, 16000)
        assertEquals(44 + samples.size * 2, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
        fun le16(o: Int) = (wav[o].toInt() and 0xFF) or ((wav[o + 1].toInt() and 0xFF) shl 8)
        fun le32(o: Int) = (wav[o].toInt() and 0xFF) or ((wav[o + 1].toInt() and 0xFF) shl 8) or
            ((wav[o + 2].toInt() and 0xFF) shl 16) or ((wav[o + 3].toInt() and 0xFF) shl 24)
        assertEquals(36 + samples.size * 2, le32(4))
        assertEquals(16, le32(16))
        assertEquals(1, le16(20)) // PCM
        assertEquals(1, le16(22)) // mono
        assertEquals(16000, le32(24))
        assertEquals(32000, le32(28)) // byte rate
        assertEquals(2, le16(32))
        assertEquals(16, le16(34))
        assertEquals(samples.size * 2, le32(40))
        // 采样：-1 → -32767（0x8001），0 → 0，1 → 32767（0x7FFF），0.5 → 16383
        assertEquals(-32767, le16(44).toShort().toInt())
        assertEquals(0, le16(46).toShort().toInt())
        assertEquals(32767, le16(48).toShort().toInt())
        assertEquals(16383, le16(50).toShort().toInt())
    }

    @Test
    fun openai_response_with_segments_keeps_engine_timestamps() {
        val body = """
            {
              "task": "transcribe",
              "text": "你好世界",
              "segments": [
                {"id": 0, "start": 0.0, "end": 1.25, "text": " 你好"},
                {"id": 1, "start": 1.3, "end": 2.9, "text": "世界 "},
                {"id": 2, "start": 2.95, "end": 3.0, "text": "  "}
              ]
            }
        """.trimIndent()
        val segs = ApiClient.parseOpenAiResponse(body, 3000L)
        assertEquals(2, segs.size)
        assertEquals(0L, segs[0].startMs)
        assertEquals(1250L, segs[0].endMs)
        assertEquals("你好", segs[0].text)
        assertEquals(TimeSource.ENGINE, segs[0].timeSource)
        assertEquals(1300L, segs[1].startMs)
        assertEquals(2900L, segs[1].endMs)
        assertEquals("世界", segs[1].text)
    }

    @Test
    fun openai_response_without_segments_falls_back_to_single_vad_segment() {
        val segs = ApiClient.parseOpenAiResponse("""{"text":"  只有文本  "}""", 4200L)
        assertEquals(1, segs.size)
        assertEquals(0L, segs[0].startMs)
        assertEquals(4200L, segs[0].endMs)
        assertEquals("只有文本", segs[0].text)
        assertEquals(TimeSource.VAD, segs[0].timeSource)

        // 某些兼容服务直接返回纯文本
        val plain = ApiClient.parseOpenAiResponse("  hello world  ", 1000L)
        assertEquals(1, plain.size)
        assertEquals("hello world", plain[0].text)

        assertTrue(ApiClient.parseOpenAiResponse("""{"text":""}""", 1000L).isEmpty())
        assertTrue(ApiClient.parseOpenAiResponse("   ", 1000L).isEmpty())
    }

    @Test
    fun openai_segments_are_clamped_and_out_of_range_ones_skipped() {
        val body = """
            {"text":"x","segments":[
              {"start": 2.5, "end": 9.0, "text": "越界"},
              {"start": 5.0, "end": 6.0, "text": "超出音频"},
              {"start": 1.0, "end": 1.0, "text": "零时长"}
            ]}
        """.trimIndent()
        val segs = ApiClient.parseOpenAiResponse(body, 3000L)
        // 第一条裁剪到音频末尾；start 超出音频的段被跳过；零时长段至少扩展 1ms
        assertEquals(2, segs.size)
        assertEquals(2500L, segs[0].startMs)
        assertEquals(3000L, segs[0].endMs)
        assertEquals("越界", segs[0].text)
        assertEquals(1000L, segs[1].startMs)
        assertEquals(1001L, segs[1].endMs)
        assertEquals("零时长", segs[1].text)
    }

    @Test
    fun qwen_response_parses_string_array_and_object_content() {
        assertEquals(
            "你好，世界",
            ApiClient.parseQwenText("""{"choices":[{"message":{"role":"assistant","content":" 你好，世界 "}}]}"""),
        )
        assertEquals(
            "你好世界",
            ApiClient.parseQwenText("""{"choices":[{"message":{"content":[{"text":"你好"},{"text":"世界"}]}}]}"""),
        )
        assertEquals(
            "对象文本",
            ApiClient.parseQwenText("""{"choices":[{"message":{"content":{"text":"对象文本"}}}]}"""),
        )
        assertEquals("", ApiClient.parseQwenText("""{"choices":[]}"""))
        assertEquals("", ApiClient.parseQwenText("not json"))
        assertEquals("", ApiClient.parseQwenText(""))
    }

    @Test
    fun error_message_maps_status_codes_and_extracts_detail() {
        val m401 = ApiClient.errorMessage(401, """{"error":{"message":"Incorrect API key provided","type":"invalid_request_error"}}""")
        assertTrue(m401.contains("API Key 无效"))
        assertTrue(m401.contains("Incorrect API key provided"))

        val m404 = ApiClient.errorMessage(404, """{"error":{"message":"model not found"}}""")
        assertTrue(m404.contains("HTTP 404"))
        assertTrue(m404.contains("model not found"))

        val m429 = ApiClient.errorMessage(429, """{"message":"rate limit exceeded"}""")
        assertTrue(m429.contains("请求过于频繁"))
        assertTrue(m429.contains("rate limit exceeded"))

        val m500 = ApiClient.errorMessage(503, "<html>Service Unavailable</html>")
        assertTrue(m500.contains("服务端错误"))
        assertTrue(m500.contains("Service Unavailable"))

        val m302 = ApiClient.errorMessage(302, "")
        assertTrue(m302.contains("重定向"))

        // 超长错误信息截断到 200 字内
        val long = ApiClient.errorMessage(400, "x".repeat(500))
        assertTrue(long.length < 260)
    }

    @Test
    fun qwen_body_contains_input_audio_and_optional_language() {
        val p = profile()
        val body = JSONObject(ApiClient.buildQwenBody(p, "data:audio/wav;base64,AAAA", Lang.ZH))
        assertEquals("qwen3-asr-flash", body.getString("model"))
        assertFalse(body.getBoolean("stream"))
        val msg = body.getJSONArray("messages").getJSONObject(0)
        assertEquals("user", msg.getString("role"))
        val content = msg.getJSONArray("content").getJSONObject(0)
        assertEquals("input_audio", content.getString("type"))
        assertEquals("data:audio/wav;base64,AAAA", content.getJSONObject("input_audio").getString("data"))
        val asr = body.getJSONObject("asr_options")
        assertTrue(asr.getBoolean("enable_itn"))
        assertEquals("zh", asr.getString("language"))

        // 自动语种时不传 language，由服务端识别
        val auto = JSONObject(ApiClient.buildQwenBody(p, "data:audio/wav;base64,AAAA", Lang.AUTO))
        assertFalse(auto.getJSONObject("asr_options").has("language"))

        // 日语使用 ja
        val ja = JSONObject(ApiClient.buildQwenBody(p, "data:audio/wav;base64,AAAA", Lang.JA))
        assertEquals("ja", ja.getJSONObject("asr_options").getString("language"))
    }

    @Test
    fun openai_multipart_contains_fields_file_and_optional_language() {
        val p = profile(protocol = ApiProtocols.OPENAI, model = "whisper-1")
        val wav = "WAVDATA".toByteArray(Charsets.US_ASCII)
        val (ct, body) = ApiClient.buildOpenAiMultipart(p, wav, "verbose_json", "zh")
        assertTrue(ct.startsWith("multipart/form-data; boundary="))
        val boundary = ct.substringAfter("boundary=")
        val text = String(body, Charsets.ISO_8859_1)
        assertTrue(text.contains("name=\"model\"\r\n\r\nwhisper-1\r\n"))
        assertTrue(text.contains("name=\"response_format\"\r\n\r\nverbose_json\r\n"))
        assertTrue(text.contains("name=\"language\"\r\n\r\nzh\r\n"))
        assertTrue(text.contains("name=\"file\"; filename=\"audio.wav\"\r\nContent-Type: audio/wav\r\n\r\nWAVDATA\r\n"))
        assertTrue(text.endsWith("--$boundary--\r\n"))

        // 不传语种时没有 language 字段
        val (_, bodyNoLang) = ApiClient.buildOpenAiMultipart(p, wav, "json", null)
        assertFalse(String(bodyNoLang, Charsets.ISO_8859_1).contains("name=\"language\""))
    }
}
