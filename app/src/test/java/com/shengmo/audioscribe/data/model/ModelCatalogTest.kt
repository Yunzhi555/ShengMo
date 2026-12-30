package com.shengmo.audioscribe.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelCatalogTest {

    private val sample = """
    {
      "schemaVersion": 1,
      "models": [
        {
          "id": "sensevoice-int8",
          "name": "SenseVoice-Small int8",
          "type": "asr",
          "engine": "sensevoice",
          "languages": ["zh", "en", "ja"],
          "description": "默认语音识别模型",
          "sizeBytes": 239233841,
          "sha256": "c71f",
          "downloadUrl": null,
          "relativePath": "sensevoice",
          "isDefault": true,
          "minSdk": 26,
          "bundled": true,
          "files": [
            {"name": "model.int8.onnx", "sizeBytes": 239233841, "sha256": "c71f", "assetPath": "models/sensevoice/model.int8.onnx"},
            {"name": "tokens.txt", "sizeBytes": 315894, "sha256": "f449", "assetPath": "models/sensevoice/tokens.txt"}
          ]
        },
        {
          "id": "whisper-small-int8",
          "name": "Whisper small int8",
          "type": "asr",
          "engine": "whisper",
          "languages": ["zh", "en", "ja"],
          "description": "可选语音识别模型",
          "sizeBytes": 375485327,
          "sha256": "abc",
          "downloadUrl": "https://example.invalid/small.tar.bz2",
          "relativePath": "whisper-small",
          "isDefault": false,
          "minSdk": 26,
          "bundled": false,
          "files": [
            {"name": "encoder.int8.onnx", "sizeBytes": 112442483, "sha256": "4cbe", "url": "https://example.invalid/encoder.int8.onnx"},
            {"name": "decoder.int8.onnx", "sizeBytes": 262226114, "sha256": "acad", "url": "https://example.invalid/decoder.int8.onnx"},
            {"name": "tokens.txt", "sizeBytes": 816730, "sha256": "b34b", "url": "https://example.invalid/tokens.txt"}
          ]
        }
      ]
    }
    """.trimIndent()

    @Test
    fun parse_reads_all_fields() {
        val models = ModelCatalog.parse(sample)
        assertEquals(2, models.size)

        val sv = models[0]
        assertEquals("sensevoice-int8", sv.id)
        assertEquals("asr", sv.type)
        assertTrue(sv.isAsr)
        assertFalse(sv.isAux)
        assertTrue(sv.bundled)
        assertTrue(sv.isDefault)
        assertEquals(listOf("zh", "en", "ja"), sv.languages)
        assertEquals(2, sv.files.size)
        assertEquals("model.int8.onnx", sv.files[0].name)
        assertEquals("models/sensevoice/model.int8.onnx", sv.files[0].assetPath)
        // totalBytes 取各文件大小之和
        assertEquals(239233841L + 315894L, sv.totalBytes)

        val wh = models[1]
        assertEquals("whisper-small-int8", wh.id)
        assertFalse(wh.bundled)
        assertFalse(wh.isDefault)
        assertNotNull(wh.downloadUrl)
        assertEquals(3, wh.files.size)
        assertNotNull(wh.files[0].url)
        assertEquals(375485327L, wh.totalBytes)
    }

    @Test
    fun parse_handles_missing_optional_fields() {
        val json = """{"models":[{"id":"vad","name":"Silero VAD","type":"vad","engine":"vad","languages":[],"description":"d","sizeBytes":100,"sha256":"x","relativePath":"vad","files":[{"name":"silero_vad.onnx","sizeBytes":100,"sha256":"x"}]}]}"""
        val models = ModelCatalog.parse(json)
        assertEquals(1, models.size)
        val m = models[0]
        assertTrue(m.isAux)
        assertFalse(m.isAsr)
        assertFalse(m.isDefault)
        assertFalse(m.bundled)
        assertEquals(100L, m.totalBytes)
        assertEquals(26, m.minSdk)
    }

    @Test
    fun bundled_models_json_has_required_defaults() {
        val json = javaClass.classLoader!!.getResourceAsStream("models.json")?.bufferedReader()?.use { it.readText() }
            ?: return // 单元测试环境未拷贝 assets 时跳过
        val models = ModelCatalog.parse(json)
        val ids = models.map { it.id }
        assertTrue(ids.contains("sensevoice-int8"))
        assertTrue(ids.contains("silero-vad"))
        assertTrue(ids.contains("whisper-small-int8"))
        val sv = models.first { it.id == "sensevoice-int8" }
        assertTrue(sv.bundled && sv.isDefault)
        assertTrue(sv.files.all { !it.assetPath.isNullOrBlank() })
        // 内置默认模型不应依赖下载
        assertTrue(sv.files.all { it.url == null })
    }
}
