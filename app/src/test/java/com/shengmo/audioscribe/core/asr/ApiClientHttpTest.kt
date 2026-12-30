package com.shengmo.audioscribe.core.asr

import com.shengmo.audioscribe.core.Lang
import com.shengmo.audioscribe.data.ApiProfile
import com.shengmo.audioscribe.data.ApiProtocols
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Base64

/**
 * 用极简本机 HTTP 服务模拟 OpenAI 兼容 / Qwen3-ASR 接口，验证真实 HTTP 路径：
 * 请求头、multipart/JSON 请求体、响应解析、降级与错误映射（不访问外网）。
 */
class ApiClientHttpTest {

    /** 只支持 Content-Length 请求体的最小 HTTP/1.1 服务，够测试用。 */
    private class MiniHttpServer {
        data class Request(val method: String, val path: String, val headers: Map<String, String>, val body: ByteArray)
        data class Response(val code: Int, val body: String)

        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = socket.localPort
        @Volatile
        private var running = true
        @Volatile
        var handler: (Request) -> Response = { Response(404, "{}") }

        fun start() {
            Thread {
                while (running) {
                    val s = try {
                        socket.accept()
                    } catch (_: Exception) {
                        break
                    }
                    Thread {
                        try {
                            s.use { conn ->
                                conn.soTimeout = 5000
                                val input = conn.getInputStream().buffered()
                                val requestLine = readLine(input) ?: return@use
                                val parts = requestLine.split(" ")
                                val method = parts.getOrElse(0) { "" }
                                val path = parts.getOrElse(1) { "" }
                                val headers = HashMap<String, String>()
                                while (true) {
                                    val line = readLine(input) ?: break
                                    if (line.isEmpty()) break
                                    val idx = line.indexOf(':')
                                    if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                                }
                                val len = headers["content-length"]?.toIntOrNull() ?: 0
                                val body = ByteArray(len)
                                var read = 0
                                while (read < len) {
                                    val n = input.read(body, read, len - read)
                                    if (n < 0) break
                                    read += n
                                }
                                val resp = handler(Request(method, path, headers, body.copyOf(read)))
                                val respBytes = resp.body.toByteArray(Charsets.UTF_8)
                                val head = "HTTP/1.1 ${resp.code} ${if (resp.code in 200..299) "OK" else "ERROR"}\r\n" +
                                    "Content-Type: application/json; charset=utf-8\r\n" +
                                    "Content-Length: ${respBytes.size}\r\n" +
                                    "Connection: close\r\n\r\n"
                                val out = conn.getOutputStream()
                                out.write(head.toByteArray(Charsets.US_ASCII))
                                out.write(respBytes)
                                out.flush()
                            }
                        } catch (_: Exception) {
                        }
                    }.apply { isDaemon = true; start() }
                }
            }.apply { isDaemon = true; start() }
        }

        private fun readLine(input: InputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) return if (sb.isEmpty()) null else sb.toString()
                if (c == '\n'.code) {
                    if (sb.endsWith("\r")) sb.setLength(sb.length - 1)
                    return sb.toString()
                }
                sb.append(c.toChar())
            }
        }

        fun stop() {
            running = false
            runCatching { socket.close() }
        }
    }

    private lateinit var server: MiniHttpServer
    private var port: Int = 0

    @Before
    fun setUp() {
        server = MiniHttpServer()
        server.start()
        port = server.port
    }

    @After
    fun tearDown() {
        server.stop()
    }

    private fun wav(ms: Long = 1000L): ByteArray = ApiClient.pcmToWav(FloatArray((16 * ms).toInt()), 16000)

    @Test
    fun openai_multipart_roundtrip_parses_segments_and_sends_auth() = runBlocking {
        var seenAuth = ""
        var seenBody = ""
        server.handler = { req ->
            if (req.path != "/v1/audio/transcriptions") {
                MiniHttpServer.Response(404, "{}")
            } else {
                seenAuth = req.headers["authorization"] ?: ""
                seenBody = req.body.toString(Charsets.ISO_8859_1)
                MiniHttpServer.Response(
                    200,
                    """{"text":"你好世界","segments":[{"start":0.0,"end":0.8,"text":"你好"},{"start":0.9,"end":1.8,"text":"世界"}]}""",
                )
            }
        }
        val p = ApiProfile("p", "mock", ApiProtocols.OPENAI, "http://127.0.0.1:$port/v1", "sk-local", "whisper-1")
        val segs = ApiClient.transcribe(p, wav(2000), 2000L, Lang.ZH)
        assertEquals(2, segs.size)
        assertEquals("你好", segs[0].text)
        assertEquals(0L, segs[0].startMs)
        assertEquals(800L, segs[0].endMs)
        assertEquals("世界", segs[1].text)
        assertEquals(900L, segs[1].startMs)
        assertEquals(1800L, segs[1].endMs)

        assertEquals("Bearer sk-local", seenAuth)
        assertTrue(seenBody.contains("name=\"model\"\r\n\r\nwhisper-1\r\n"))
        assertTrue(seenBody.contains("name=\"response_format\"\r\n\r\nverbose_json\r\n"))
        assertTrue(seenBody.contains("name=\"language\"\r\n\r\nzh\r\n"))
        assertTrue(seenBody.contains("name=\"file\"; filename=\"audio.wav\"\r\nContent-Type: audio/wav\r\n\r\nRIFF"))
    }

    @Test
    fun openai_downgrades_to_json_when_verbose_json_is_rejected() = runBlocking {
        val formats = ArrayList<String>()
        server.handler = { req ->
            if (req.path != "/v1/audio/transcriptions") {
                MiniHttpServer.Response(404, "{}")
            } else {
                val body = req.body.toString(Charsets.ISO_8859_1)
                val fmt = if (body.contains("name=\"response_format\"\r\n\r\nverbose_json")) "verbose_json" else "other"
                formats.add(fmt)
                if (fmt == "verbose_json") {
                    MiniHttpServer.Response(400, """{"error":{"message":"response_format verbose_json is not supported for this model"}}""")
                } else {
                    MiniHttpServer.Response(200, """{"text":"回退成功"}""")
                }
            }
        }
        val p = ApiProfile("p", "mock", ApiProtocols.OPENAI, "http://127.0.0.1:$port/v1", "sk-local", "sensevoice")
        val segs = ApiClient.transcribe(p, wav(500), 500L, Lang.AUTO)
        assertEquals(listOf("verbose_json", "other"), formats)
        assertEquals("回退成功", segs.single().text)
        assertEquals(0L, segs.single().startMs)
        assertEquals(500L, segs.single().endMs)
    }

    @Test
    fun qwen_chat_request_roundtrip_sends_base64_wav() = runBlocking {
        var bodyJson: JSONObject? = null
        server.handler = { req ->
            if (req.path != "/compatible-mode/v1/chat/completions") {
                MiniHttpServer.Response(404, "{}")
            } else {
                bodyJson = JSONObject(req.body.toString(Charsets.UTF_8))
                MiniHttpServer.Response(200, """{"choices":[{"message":{"role":"assistant","content":"测试文本"}}]}""")
            }
        }
        val p = ApiProfile(
            "p", "mock", ApiProtocols.QWEN_ASR,
            "http://127.0.0.1:$port/compatible-mode/v1/", "sk-q", "qwen3-asr-flash",
        )
        val original = wav(400)
        val segs = ApiClient.transcribe(p, original, 400L, Lang.AUTO)
        assertEquals("测试文本", segs.single().text)
        assertEquals(400L, segs.single().endMs)

        val b = bodyJson!!
        assertEquals("qwen3-asr-flash", b.getString("model"))
        assertTrue(!b.getBoolean("stream"))
        val content = b.getJSONArray("messages").getJSONObject(0).getJSONArray("content").getJSONObject(0)
        assertEquals("input_audio", content.getString("type"))
        val data = content.getJSONObject("input_audio").getString("data")
        assertTrue(data.startsWith("data:audio/wav;base64,"))
        val decoded = Base64.getDecoder().decode(data.substringAfter(","))
        assertTrue(decoded.contentEquals(original))
        // 自动语种时不传 language
        assertTrue(!b.getJSONObject("asr_options").has("language"))
    }

    @Test
    fun unauthorized_error_is_reported_without_retry() = runBlocking {
        var hits = 0
        server.handler = { req ->
            hits++
            MiniHttpServer.Response(401, """{"error":{"message":"Incorrect API key provided"}}""")
        }
        val p = ApiProfile("p", "mock", ApiProtocols.OPENAI, "http://127.0.0.1:$port/v1", "sk-bad", "whisper-1")
        try {
            ApiClient.transcribe(p, wav(200), 200L, Lang.AUTO)
            fail("应当抛出 ApiException")
        } catch (e: ApiException) {
            val m = e.message ?: ""
            assertTrue("actual=$m", m.contains("API Key 无效"))
            assertTrue("actual=$m", m.contains("Incorrect API key provided"))
        }
        assertEquals("hits=$hits", 1, hits)
    }

    @Test
    fun server_error_is_retried_then_reported() = runBlocking {
        var hits = 0
        server.handler = { _ ->
            hits++
            MiniHttpServer.Response(500, """{"error":{"message":"internal error"}}""")
        }
        val p = ApiProfile(
            "p", "mock", ApiProtocols.QWEN_ASR,
            "http://127.0.0.1:$port/compatible-mode/v1", "sk-q", "qwen3-asr-flash",
        )
        try {
            ApiClient.transcribe(p, wav(200), 200L, Lang.AUTO)
            fail("应当抛出 ApiException")
        } catch (e: ApiException) {
            assertTrue(e.message!!.contains("服务端错误"))
            assertTrue(e.message!!.contains("internal error"))
        }
        assertEquals(3, hits) // 首次 + 2 次重试
    }

    @Test
    fun api_test_uses_one_second_audio_and_reports_success() = runBlocking {
        var uploadedBytes = 0
        server.handler = { req ->
            uploadedBytes = req.body.size
            MiniHttpServer.Response(200, """{"text":"ok"}""")
        }
        val p = ApiProfile("p", "mock", ApiProtocols.OPENAI, "http://127.0.0.1:$port/v1", "sk-local", "whisper-1")
        val r = ApiClient.test(p)
        assertTrue(r.isSuccess)
        assertTrue(r.getOrThrow().contains("连接成功"))
        // 1 秒 16k 单声道 PCM16 = 32000 字节 + 44 字节头 + multipart 字段
        assertTrue("uploadedBytes=$uploadedBytes", uploadedBytes in 32_000..35_000)
    }
}
