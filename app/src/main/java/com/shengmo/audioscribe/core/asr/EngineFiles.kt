package com.shengmo.audioscribe.core.asr

import com.shengmo.audioscribe.data.model.EngineKinds
import java.io.File

/**
 * 各引擎架构需要的模型文件定位与完整性校验。
 * 文件名优先标准名（int8 优先），找不到时按关键字兜底（兼容用户本地导入的原始命名）。
 */
object EngineFiles {

    fun convFrontend(dir: File): File =
        ModelFiles.onnxAny(dir, listOf("conv_frontend.onnx"), listOf("conv_frontend", "conv"), listOf("encoder", "decoder"))

    fun encoder(dir: File): File =
        ModelFiles.onnxAny(dir, listOf("encoder.int8.onnx", "encoder.onnx"), listOf("encoder"), listOf("decoder"))

    fun decoder(dir: File): File =
        ModelFiles.onnxAny(dir, listOf("decoder.int8.onnx", "decoder.onnx"), listOf("decoder"), listOf("encoder"))

    fun joiner(dir: File): File =
        ModelFiles.onnxAny(dir, listOf("joiner.int8.onnx", "joiner.onnx"), listOf("joiner"))

    fun preprocessor(dir: File): File =
        ModelFiles.onnxAny(dir, listOf("preprocessor.onnx"), listOf("preprocess"))

    fun uncachedDecoder(dir: File): File =
        ModelFiles.onnxAny(dir, listOf("uncached_decoder.onnx"), listOf("uncached"))

    fun cachedDecoder(dir: File): File =
        ModelFiles.onnxAny(dir, listOf("cached_decoder.onnx"), listOf("cached"))

    fun mergedDecoder(dir: File): File =
        ModelFiles.onnxAny(dir, listOf("merged_decoder.onnx"), listOf("merged"))

    fun model(dir: File): File =
        ModelFiles.onnxAny(dir, listOf("model.int8.onnx", "model.onnx"), listOf("model"), listOf("encoder", "decoder", "joiner", "conv"))

    fun tokens(dir: File): File = ModelFiles.tokens(dir)

    /** Qwen3 tokenizer 目录：模型目录下的 tokenizer/，或任意含 vocab.json 的子目录。 */
    fun tokenizerDir(dir: File): File? {
        val direct = File(dir, "tokenizer")
        if (direct.isDirectory && (File(direct, "vocab.json").exists() || File(direct, "tokenizer_config.json").exists())) return direct
        return dir.listFiles()?.firstOrNull { sub ->
            sub.isDirectory && (File(sub, "vocab.json").exists() || File(sub, "tokenizer_config.json").exists())
        }
    }

    fun hasTokenizer(dir: File): Boolean = tokenizerDir(dir) != null

    /** 校验模型目录是否满足该引擎架构；不满足时抛出带中文说明的 IllegalStateException。 */
    fun validate(kind: String, dir: File) {
        if (!dir.isDirectory) {
            throw IllegalStateException("模型目录不存在：${dir.absolutePath}，请到「引擎与模型」页重新准备模型")
        }
        val required = EngineKinds.REQUIRED_FILES[kind] ?: "未知引擎类型"
        fun need(f: File, label: String) {
            if (!f.exists()) {
                throw IllegalStateException("模型文件不完整：缺少 $label（需要 $required），请到「引擎与模型」页重新下载或校验")
            }
        }
        when (kind) {
            "sensevoice" -> {
                need(model(dir), "model.int8.onnx（或 model.onnx）")
                need(tokens(dir), "tokens.txt")
            }
            "whisper" -> {
                need(encoder(dir), "encoder(.int8).onnx")
                need(decoder(dir), "decoder(.int8).onnx")
                need(tokens(dir), "tokens.txt")
            }
            "qwen3" -> {
                need(convFrontend(dir), "conv_frontend.onnx")
                need(encoder(dir), "encoder.int8.onnx")
                need(decoder(dir), "decoder.int8.onnx")
                if (!hasTokenizer(dir)) need(File(dir, "tokenizer"), "tokenizer 目录（vocab.json / merges.txt / tokenizer_config.json）")
            }
            "paraformer", "zipformer-ctc", "wenet-ctc", "nemo-ctc", "dolphin" -> {
                need(model(dir), "model(.int8).onnx")
                need(tokens(dir), "tokens.txt")
            }
            "transducer" -> {
                need(encoder(dir), "encoder.onnx")
                need(decoder(dir), "decoder.onnx")
                need(joiner(dir), "joiner.onnx")
                need(tokens(dir), "tokens.txt")
            }
            "moonshine" -> {
                need(preprocessor(dir), "preprocessor.onnx")
                need(encoder(dir), "encoder.onnx")
                if (!uncachedDecoder(dir).exists() || !cachedDecoder(dir).exists()) {
                    need(mergedDecoder(dir), "decoder（uncached + cached 或 merged）")
                }
                need(tokens(dir), "tokens.txt")
            }
            "fireredasr" -> {
                need(encoder(dir), "encoder.onnx")
                need(decoder(dir), "decoder.onnx")
                need(tokens(dir), "tokens.txt")
            }
            else -> throw IllegalStateException("不支持的引擎类型：$kind")
        }
    }
}
