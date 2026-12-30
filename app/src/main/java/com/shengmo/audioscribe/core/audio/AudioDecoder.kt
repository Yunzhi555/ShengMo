package com.shengmo.audioscribe.core.audio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.shengmo.audioscribe.log.SmLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

data class AudioMeta(
    val displayName: String,
    val sizeBytes: Long,
    val durationMs: Long,
    /** 展示用格式名，如 MP3 / WAV / M4A */
    val format: String,
    val extension: String,
    val supported: Boolean,
    val unsupportedReason: String? = null,
)

data class DecodeResult(
    val wavFile: File,
    val durationMs: Long,
    val sourceSampleRate: Int,
    val sourceChannels: Int,
    val format: String,
    val outputSamples: Long,
    val decodeMs: Long,
)

/**
 * 音频探测与转码：
 * 只接受 wav / mp3 / m4a / aac / flac / ogg；wma 等一律在入口处友好拒绝，不进入解码器。
 * 解码后统一转成 16k 单声道 PCM16 WAV 临时文件（先低通再降采样的 StreamingResampler，流式写入，长音频不 OOM）。
 */
object AudioSupport {
    val SUPPORTED_EXTENSIONS = setOf("wav", "mp3", "m4a", "aac", "flac", "ogg")
    const val UNSUPPORTED_HINT = "仅支持 wav / mp3 / m4a / aac / flac / ogg"

    fun extensionOf(name: String): String = name.substringAfterLast('.', "").lowercase(Locale.US)

    fun isSupportedName(name: String): Boolean = extensionOf(name) in SUPPORTED_EXTENSIONS

    fun unsupportedMessage(name: String): String {
        val ext = extensionOf(name)
        return if (ext.isBlank()) {
            "无法识别音频格式：$UNSUPPORTED_HINT"
        } else {
            "不支持的音频格式：.$ext（$UNSUPPORTED_HINT）"
        }
    }
}

object AudioProbe {

    fun probe(context: Context, uri: Uri, displayName: String? = null): AudioMeta {
        val resolver = context.contentResolver
        var name = displayName ?: "audio"
        var size = 0L
        if (displayName == null) {
            runCatching {
                resolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val n = c.getString(0)
                        if (!n.isNullOrBlank()) name = n
                        size = c.getLong(1)
                    }
                }
            }
        }
        if (size <= 0L) {
            runCatching {
                resolver.openAssetFileDescriptor(uri, "r")?.use { fd ->
                    if (fd.length > 0) size = fd.length
                }
            }
        }
        val ext = AudioSupport.extensionOf(name)
        val supported = ext in AudioSupport.SUPPORTED_EXTENSIONS
        var durationMs = 0L
        var mime = ""
        if (supported) {
            runCatching {
                val ex = MediaExtractor()
                try {
                    ex.setDataSource(context, uri, null)
                    for (i in 0 until ex.trackCount) {
                        val f = ex.getTrackFormat(i)
                        val m = f.getString(MediaFormat.KEY_MIME) ?: continue
                        if (m.startsWith("audio/")) {
                            mime = m
                            if (f.containsKey(MediaFormat.KEY_DURATION)) {
                                durationMs = f.getLong(MediaFormat.KEY_DURATION) / 1000L
                            }
                            break
                        }
                    }
                } finally {
                    runCatching { ex.release() }
                }
            }
            if (durationMs <= 0L) {
                runCatching {
                    val mmr = MediaMetadataRetriever()
                    try {
                        mmr.setDataSource(context, uri)
                        durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    } finally {
                        runCatching { mmr.release() }
                    }
                }
            }
        }
        val format = ext.uppercase(Locale.US).ifBlank { "未知" }
        return AudioMeta(
            displayName = name,
            sizeBytes = size,
            durationMs = durationMs,
            format = format,
            extension = ext,
            supported = supported,
            unsupportedReason = if (supported) null else AudioSupport.unsupportedMessage(name),
        )
    }
}

object AudioDecoder {

    /**
     * 解码 [uri] 为 16k 单声道 PCM16 WAV。
     * @param onProgress (0..1, 阶段文案)
     */
    suspend fun decodeToWav16k(
        context: Context,
        uri: Uri,
        displayName: String,
        outWav: File,
        onProgress: (Float, String) -> Unit,
    ): DecodeResult = withContext(Dispatchers.Default) {
        val t0 = System.currentTimeMillis()
        val job = currentCoroutineContext()[Job]
        val ext = AudioSupport.extensionOf(displayName)
        if (ext !in AudioSupport.SUPPORTED_EXTENSIONS) {
            throw AudioFormatException(AudioSupport.unsupportedMessage(displayName))
        }
        SmLog.i("Audio", "开始解码：$displayName（.$ext）")
        val tmpDir = File(context.cacheDir, "decode").apply { mkdirs() }
        val src = File(tmpDir, "src_${System.currentTimeMillis()}.$ext")
        var writer: WavWriter16k? = null
        try {
            // 先落一份本地临时文件，MediaExtractor / WAV 解析都走文件路径，避免 provider 不支持随机读
            val total = copyToFile(context, uri, src) { copied ->
                if (totalHint > 0) onProgress((copied.toFloat() / totalHint * 0.05f).coerceIn(0f, 0.05f), "读取音频文件…")
            }
            SmLog.d("Audio", "临时文件已就绪：${SmLog.formatBytes(total)}")

            val meta = probeDecodedSource(src, displayName)
            val w = WavWriter16k(outWav)
            writer = w
            when (ext) {
                "wav" -> decodeWav(src, w, onProgress, job)
                else -> decodeWithMediaCodec(src, w, meta, onProgress, job)
            }
            writer.close()
            writer = null
            val outInfo = WavReader.parse(outWav)
            val duration = outInfo.durationMs
            val cost = System.currentTimeMillis() - t0
            SmLog.i(
                "Audio",
                "解码+重采样完成：${meta.sampleRate}Hz/${meta.channels}ch -> 16000Hz/1ch PCM16，时长 ${"%.2f".format(duration / 1000.0)}s，" +
                    "输出 ${SmLog.formatBytes(outWav.length())}（${outInfo.totalFrames} 采样），耗时 $cost ms"
            )
            DecodeResult(outWav, duration, meta.sampleRate, meta.channels, ext.uppercase(Locale.US), outInfo.totalFrames, cost)
        } catch (t: Throwable) {
            SmLog.e("Audio", "解码失败：$displayName", t)
            runCatching { writer?.close() }
            runCatching { outWav.delete() }
            when (t) {
                is AudioFormatException -> throw t
                is CancellationException -> throw t
                else -> throw AudioFormatException("无法解码该音频文件（${t.javaClass.simpleName}: ${t.message ?: "未知错误"}），请尝试转为 wav/mp3 后重试", t)
            }
        } finally {
            runCatching { src.delete() }
        }
    }

    private var totalHint: Long = -1L

    private suspend fun copyToFile(context: Context, uri: Uri, target: File, onBytes: (Long) -> Unit): Long {
        totalHint = -1L
        runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { fd -> if (fd.length > 0) totalHint = fd.length }
        }
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(target).use { out ->
                val buf = ByteArray(256 * 1024)
                var copied = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    copied += n
                    onBytes(copied)
                }
                out.flush()
                return copied
            }
        }
        throw AudioFormatException("无法读取所选音频文件（文件不存在或没有访问权限）")
    }

    private data class SourceMeta(val sampleRate: Int, val channels: Int, val durationUs: Long)

    private fun probeDecodedSource(src: File, displayName: String): SourceMeta {
        if (AudioSupport.extensionOf(displayName) == "wav") {
            val info = WavReader.parse(src)
            return SourceMeta(info.sampleRate, info.channels, info.durationMs * 1000L)
        }
        val ex = MediaExtractor()
        try {
            ex.setDataSource(src.absolutePath)
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    val rate = if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) f.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
                    val ch = if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0
                    val dur = if (f.containsKey(MediaFormat.KEY_DURATION)) f.getLong(MediaFormat.KEY_DURATION) else 0L
                    if (rate > 0 && ch > 0) return SourceMeta(rate, ch, dur)
                }
            }
        } catch (t: Throwable) {
            SmLog.w("Audio", "MediaExtractor 探测失败：${t.message}")
        } finally {
            runCatching { ex.release() }
        }
        throw AudioFormatException("无法识别音频轨道，文件可能已损坏或不是受支持的音频")
    }

    private fun decodeWav(src: File, writer: WavWriter16k, onProgress: (Float, String) -> Unit, job: Job?) {
        val info = WavReader.parse(src)
        if (info.audioFormat != 1 && info.audioFormat != 3) {
            throw AudioFormatException("不支持的 WAV 编码（format=${info.audioFormat}），请转换为 PCM WAV")
        }
        SmLog.i("Audio", "WAV 参数：${info.sampleRate}Hz/${info.channels}ch/${info.bitsPerSample}bit，时长 ${info.durationMs} ms")
        val resampler = StreamingResampler(info.sampleRate, 16000)
        val totalFrames = info.totalFrames.coerceAtLeast(1L)
        var processed = 0L
        var lastEmit = 0L
        WavReader.readChunks(src, info, 8192) { chunk ->
            if (job != null && !job.isActive) throw CancellationException()
            resampler.feed(chunk, 0, chunk.size) { arr, n -> writer.write(arr, n) }
            processed += chunk.size
            val now = System.currentTimeMillis()
            if (now - lastEmit > 120L) {
                lastEmit = now
                onProgress((processed.toFloat() / totalFrames * 0.15f).coerceIn(0f, 0.15f), "重采样中…")
            }
        }
        resampler.flush { arr, n -> writer.write(arr, n) }
        onProgress(0.15f, "重采样完成")
    }

    private fun decodeWithMediaCodec(
        src: File,
        writer: WavWriter16k,
        meta: SourceMeta,
        onProgress: (Float, String) -> Unit,
        job: Job?,
    ) {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(src.absolutePath)
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val m = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (m.startsWith("audio/")) {
                    track = i
                    format = f
                    break
                }
            }
            val fmt = format ?: throw AudioFormatException("未找到音频轨道")
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: throw AudioFormatException("音频编码未知")
            extractor.selectTrack(track)
            var outRate = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else meta.sampleRate
            var outChannels = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else meta.channels
            var pcmEncoding = if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) fmt.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
            var durationUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else meta.durationUs
            SmLog.i("Audio", "MediaCodec 解码：mime=$mime，${outRate}Hz/${outChannels}ch，pcmEncoding=$pcmEncoding，时长 ${durationUs / 1000} ms")
            if (outRate <= 0 || outChannels <= 0) throw AudioFormatException("音频参数异常（采样率或声道数为 0）")

            var resampler = StreamingResampler(outRate, 16000)
            val dec = try {
                MediaCodec.createDecoderByType(mime)
            } catch (t: Throwable) {
                throw AudioFormatException("当前设备缺少该音频的解码器（$mime），请转为 wav/mp3 后重试")
            }
            decoder = dec
            dec.configure(fmt, null, null, 0)
            dec.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var lastEmit = 0L
            var totalOutSamples = 0L
            while (!outputDone) {
                if (job != null && !job.isActive) throw CancellationException()
                if (!inputDone) {
                    val inIdx = dec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val ibuf = dec.getInputBuffer(inIdx)
                        if (ibuf != null) {
                            val size = extractor.readSampleData(ibuf, 0)
                            if (size < 0) {
                                dec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                dec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                }
                val outIdx = dec.dequeueOutputBuffer(info, 10_000)
                if (outIdx >= 0) {
                    val obuf = dec.getOutputBuffer(outIdx)
                    if (obuf != null && info.size > 0) {
                        obuf.position(info.offset)
                        obuf.limit(info.offset + info.size)
                        val mono = downmix(obuf, pcmEncoding, outChannels)
                        totalOutSamples += mono.size
                        resampler.feed(mono, 0, mono.size) { arr, n -> writer.write(arr, n) }
                        val now = System.currentTimeMillis()
                        if (now - lastEmit > 120L && durationUs > 0L) {
                            lastEmit = now
                            val p = (info.presentationTimeUs.toFloat() / durationUs).coerceIn(0f, 1f) * 0.15f
                            onProgress(p, "解码中…")
                        }
                    }
                    dec.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = dec.outputFormat
                    if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        pcmEncoding = of.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    }
                    val r = if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) of.getInteger(MediaFormat.KEY_SAMPLE_RATE) else outRate
                    val c = if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) of.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else outChannels
                    if (r != outRate || c != outChannels) {
                        SmLog.w("Audio", "解码输出参数变化：${outRate}Hz/${outChannels}ch -> ${r}Hz/${c}ch，重建重采样器")
                        resampler.flush { arr, n -> writer.write(arr, n) }
                        outRate = r
                        outChannels = c
                        if (outRate > 0 && outChannels > 0) resampler = StreamingResampler(outRate, 16000)
                    }
                    if (of.containsKey(MediaFormat.KEY_DURATION) && durationUs <= 0L) {
                        durationUs = of.getLong(MediaFormat.KEY_DURATION)
                    }
                }
            }
            resampler.flush { arr, n -> writer.write(arr, n) }
            SmLog.d("Audio", "MediaCodec 解码结束，输出 mono 采样约 $totalOutSamples 个，pcmEncoding=$pcmEncoding")
            dec.stop()
            dec.release()
            decoder = null
        } catch (t: Throwable) {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            throw t
        } finally {
            runCatching { extractor.release() }
        }
    }

    /** 把解码输出的 PCM（16bit/float/8bit，任意声道）混合为单声道 float。 */
    private fun downmix(buffer: ByteBuffer, encoding: Int, channels: Int): FloatArray {
        val dup = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        return when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val fb = dup.asFloatBuffer()
                val frames = fb.remaining() / channels
                val out = FloatArray(frames)
                for (f in 0 until frames) {
                    var s = 0f
                    for (c in 0 until channels) s += fb.get()
                    out[f] = (s / channels).coerceIn(-1f, 1f)
                }
                out
            }
            AudioFormat.ENCODING_PCM_8BIT -> {
                val frames = dup.remaining() / channels
                val out = FloatArray(frames)
                for (f in 0 until frames) {
                    var s = 0f
                    for (c in 0 until channels) s += ((dup.get().toInt() and 0xFF) - 128) / 128f
                    out[f] = (s / channels).coerceIn(-1f, 1f)
                }
                out
            }
            else -> {
                val sb = dup.asShortBuffer()
                val frames = sb.remaining() / channels
                val out = FloatArray(frames)
                for (f in 0 until frames) {
                    var s = 0f
                    for (c in 0 until channels) s += sb.get() / 32768f
                    out[f] = (s / channels).coerceIn(-1f, 1f)
                }
                out
            }
        }
    }
}
