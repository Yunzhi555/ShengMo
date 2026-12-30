package com.shengmo.audioscribe.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineJsonTest {

    private fun resource(name: String): String =
        javaClass.classLoader!!.getResourceAsStream(name)!!.bufferedReader(Charsets.UTF_8).use { it.readText() }

    @Test
    fun catalog_contains_qwen3_with_expected_files() {
        val defs = EngineJson.parseList(resource("engine_catalog.json"), "catalog")
        assertEquals(1, defs.size)
        val q = defs[0]
        assertEquals("qwen3-asr-0.6b-int8", q.id)
        assertEquals("qwen3", q.kind)
        assertEquals("Qwen3-ASR", q.name)
        assertEquals(6, q.files.size)
        assertEquals(987_015_347L, q.totalBytes)
        assertTrue(q.files.all { it.url?.startsWith("https://") == true && it.sha256.length == 64 })
        assertTrue(q.files.any { it.name == "tokenizer/vocab.json" })
        // 转换成模型规格后，id 与引擎 id 一致，便于 ModelManager 复用
        val spec = q.toModelSpec()
        assertEquals(q.id, spec.id)
        assertEquals("asr", spec.type)
        assertEquals("qwen3", spec.engine)
        assertEquals("engines/qwen3-asr-0.6b-int8", spec.relativePath)
        assertTrue(!spec.bundled)
    }

    @Test
    fun custom_engine_single_object_parses_with_defaults() {
        val json = """
            {
              "id": "my-paraformer",
              "name": "Paraformer",
              "kind": "paraformer",
              "files": [
                {"name": "model.int8.onnx", "url": "https://example.com/model.int8.onnx"},
                {"name": "tokens.txt", "url": "https://example.com/tokens.txt", "sha256": "${"A".repeat(64)}"}
              ]
            }
        """.trimIndent()
        val def = EngineJson.parseDefinition(json).getOrThrow().single()
        assertEquals("my-paraformer", def.id)
        assertEquals("Paraformer", def.modelName) // 未写 modelName 时回退到 name
        assertTrue(def.languages.isEmpty())
        assertEquals(0L, def.totalBytes)
        assertEquals("a".repeat(64), def.files[1].sha256)
    }

    @Test
    fun multiple_engines_in_one_file_are_parsed() {
        val json = """
            {"engines": [
              {"id": "eng-a", "name": "A", "kind": "paraformer", "files": [{"name": "model.onnx", "url": "https://e.com/a.onnx"}]},
              {"id": "eng-b", "name": "B", "kind": "zipformer-ctc", "files": [{"name": "model.int8.onnx", "url": "https://e.com/b.onnx"}]}
            ]}
        """.trimIndent()
        val defs = EngineJson.parseDefinition(json).getOrThrow()
        assertEquals(listOf("eng-a", "eng-b"), defs.map { it.id })
    }

    @Test
    fun invalid_definitions_are_rejected_with_reason() {
        fun fail(json: String): String =
            EngineJson.parseDefinition(json).exceptionOrNull()?.message ?: error("应该失败")

        val base = """"files":[{"name":"m.onnx","url":"https://e.com/m.onnx"}]"""
        fun check(json: String, expect: String) {
            val msg = fail(json)
            assertTrue(msg, msg.contains(expect))
        }
        check("""{"id":"x1","name":"X","kind":"unknown",$base}""", "不支持的 kind")
        check("""{"id":"x1","name":"X","kind":"paraformer","files":[]}""", "缺少 files")
        check("""{"id":"Bad ID","name":"X","kind":"paraformer",$base}""", "id 只能")
        check("""{"id":"x1","name":"X","kind":"paraformer","files":[{"name":"m.onnx"}]}""", "缺少下载地址")
        check("""{"id":"x1","name":"X","kind":"paraformer","files":[{"name":"../evil.onnx","url":"https://e.com/m"}]}""", "相对路径")
        check("""{"id":"x1","name":"X","kind":"paraformer","files":[{"name":"m.onnx","url":"ftp://e.com/m"}]}""", "http")
    }
}
