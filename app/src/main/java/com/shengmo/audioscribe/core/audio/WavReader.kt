package com.shengmo.audioscribe.core.audio

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile

/** 面向用户的音频格式/解码错误。message 直接展示给用户。 */
class AudioFormatException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * 纯 Kotlin 的 WAV 读写（不依赖 Android），用于：
 *  - 支持 PCM 8/16/24/32 bit、IEEE float 32/64 bit、WAVE_FORMAT_EXTENSIBLE；
 *  - 流式分块读取，避免长音频整段进内存；
 *  - 写入 16k 单声道 PCM16 WAV（解码+重采样后的中间文件）。
 */
object WavReader {
    const val SAMPLE_RATE_16K = 16000

    data class Info(
        val sampleRate: Int,
        val channels: Int,
        val bitsPerSample: Int,
        val audioFormat: Int,
        val dataOffset: Long,
        val dataBytes: Long,
    ) {
        val bytesPerSample: Int get() = bitsPerSample / 8
        val bytesPerFrame: Int get() = channels * bytesPerSample
        val totalFrames: Long get() = if (bytesPerFrame > 0) dataBytes / bytesPerFrame else 0L
        val durationMs: Long
            get() = if (sampleRate > 0) totalFrames * 1000L / sampleRate else 0L
    }

    private class Fmt(val format: Int, val channels: Int, val sampleRate: Int, val bits: Int)

    fun parse(file: File): Info {
        if (!file.exists()) throw AudioFormatException("音频文件不存在")
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            if (len < 12) throw AudioFormatException("文件太小，不是有效的 WAV")
            val riff = ByteArray(12)
            if (raf.read(riff) < 12) throw AudioFormatException("无法读取 WAV 文件头")
            if (String(riff, 0, 4, Charsets.US_ASCII) != "RIFF" ||
                String(riff, 8, 4, Charsets.US_ASCII) != "WAVE"
            ) throw AudioFormatException("不是有效的 WAV 文件")

            var fmt: Fmt? = null
            while (raf.filePointer + 8 <= len) {
                val hdr = ByteArray(8)
                if (raf.read(hdr) < 8) break
                val id = String(hdr, 0, 4, Charsets.US_ASCII)
                val size = le32(hdr, 4).toLong() and 0xFFFFFFFFL
                val dataStart = raf.filePointer
                if (id == "fmt ") {
                    val n = minOf(size, 40L).toInt()
                    if (n < 16) throw AudioFormatException("WAV fmt 块损坏")
                    val b = ByteArray(n)
                    raf.readFully(b)
                    var format = le16(b, 0)
                    val channels = le16(b, 2)
                    val rate = le32(b, 4)
                    val bits = le16(b, 14)
                    if (format == 0xFFFE && b.size >= 26) format = le16(b, 24)
                    if (channels <= 0 || rate <= 0 || bits <= 0) throw AudioFormatException("WAV 参数无效")
                    fmt = Fmt(format, channels, rate, bits)
                } else if (id == "data") {
                    val f = fmt ?: throw AudioFormatException("WAV 缺少 fmt 块")
                    val remaining = len - dataStart
                    val dataBytes = when {
                        size == 0L || size == 0xFFFFFFFFL -> remaining
                        size > remaining -> remaining
                        else -> size
                    }
                    return Info(f.sampleRate, f.channels, f.bits, f.format, dataStart, dataBytes)
                }
                val next = dataStart + size + (size and 1L)
                if (next <= dataStart) break
                raf.seek(minOf(next, len))
            }
            throw AudioFormatException("WAV 缺少 data 块")
        }
    }

    /** 流式读取为单声道浮点块（-1..1）。chunkFrames 为每块帧数。 */
    fun readChunks(
        file: File,
        info: Info = parse(file),
        chunkFrames: Int = 8192,
        onChunk: (FloatArray) -> Unit,
    ) {
        if (info.audioFormat != 1 && info.audioFormat != 3) {
            throw AudioFormatException("不支持的 WAV 编码（format=${info.audioFormat}），请转成 PCM/float WAV 或 mp3/m4a/aac/flac/ogg")
        }
        if (info.bitsPerSample !in intArrayOf(8, 16, 24, 32, 64)) {
            throw AudioFormatException("不支持的 WAV 位深：${info.bitsPerSample} bit")
        }
        if (info.audioFormat == 1 && info.bitsPerSample == 64) {
            throw AudioFormatException("不支持的 WAV 编码组合（PCM 64bit）")
        }
        val frameBytes = info.bytesPerFrame
        val totalFrames = info.totalFrames
        if (totalFrames <= 0L) return
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(info.dataOffset)
            var framesLeft = totalFrames
            val maxBytes = chunkFrames * frameBytes
            while (framesLeft > 0) {
                val frames = minOf(framesLeft, chunkFrames.toLong()).toInt()
                val bytesToRead = frames * frameBytes
                val buf = ByteArray(minOf(maxBytes, bytesToRead))
                var read = 0
                while (read < bytesToRead) {
                    val n = raf.read(buf, read, bytesToRead - read)
                    if (n < 0) break
                    read += n
                }
                val gotFrames = read / frameBytes
                if (gotFrames <= 0) break
                onChunk(decodeMono(buf, read, info))
                framesLeft -= gotFrames
            }
        }
    }

    /** 读取前 maxSamples 个单声道采样（用于 LID 取样、测试）。 */
    fun readPrefix(file: File, maxSamples: Int, info: Info = parse(file)): FloatArray {
        val out = ArrayList<FloatArray>()
        var total = 0
        val frameBytes = info.bytesPerFrame
        val totalFrames = info.totalFrames
        if (totalFrames <= 0L || maxSamples <= 0) return FloatArray(0)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(info.dataOffset)
            var framesLeft = minOf(totalFrames, maxSamples.toLong())
            while (framesLeft > 0) {
                val frames = minOf(framesLeft, 8192L).toInt()
                val bytesToRead = frames * frameBytes
                val buf = ByteArray(bytesToRead)
                var read = 0
                while (read < bytesToRead) {
                    val n = raf.read(buf, read, bytesToRead - read)
                    if (n < 0) break
                    read += n
                }
                val got = read / frameBytes
                if (got <= 0) break
                val chunk = decodeMono(buf, read, info)
                out.add(chunk)
                total += chunk.size
                framesLeft -= got
            }
        }
        val result = FloatArray(total)
        var pos = 0
        for (c in out) {
            System.arraycopy(c, 0, result, pos, c.size)
            pos += c.size
        }
        return result
    }

    /** 读取整个 16k 单声道 WAV 为 FloatArray（用于引擎 File 接口与测试）。 */
    fun readMono16k(file: File): FloatArray {
        val info = parse(file)
        if (info.sampleRate != SAMPLE_RATE_16K || info.channels != 1) {
            throw IllegalArgumentException("需要 16k 单声道 WAV，实际为 ${info.sampleRate}Hz/${info.channels}ch")
        }
        val frames = info.totalFrames
        if (frames <= 0L) return FloatArray(0)
        val result = FloatArray(frames.toInt())
        var pos = 0
        readChunks(file, info, 8192) { chunk ->
            val n = minOf(chunk.size, result.size - pos)
            if (n > 0) {
                System.arraycopy(chunk, 0, result, pos, n)
                pos += n
            }
        }
        return if (pos == result.size) result else result.copyOf(pos)
    }

    private fun decodeMono(data: ByteArray, length: Int, info: Info): FloatArray {
        val bps = info.bytesPerSample
        val ch = info.channels
        val frameBytes = ch * bps
        val frames = length / frameBytes
        val out = FloatArray(frames)
        for (f in 0 until frames) {
            var sum = 0f
            val base = f * frameBytes
            for (c in 0 until ch) {
                val o = base + c * bps
                sum += when (info.audioFormat) {
                    1 -> when (bps) {
                        1 -> ((data[o].toInt() and 0xFF) - 128) / 128f
                        2 -> (((data[o].toInt() and 0xFF) or (data[o + 1].toInt() shl 8)).toShort()) / 32768f
                        3 -> {
                            val v = (data[o].toInt() and 0xFF) or
                                ((data[o + 1].toInt() and 0xFF) shl 8) or
                                (data[o + 2].toInt() shl 16)
                            v / 8388608f
                        }
                        4 -> {
                            val v = (data[o].toInt() and 0xFF) or
                                ((data[o + 1].toInt() and 0xFF) shl 8) or
                                ((data[o + 2].toInt() and 0xFF) shl 16) or
                                (data[o + 3].toInt() shl 24)
                            v / 2147483648f
                        }
                        else -> throw AudioFormatException("不支持的 WAV 位深：${info.bitsPerSample} bit")
                    }
                    3 -> when (bps) {
                        4 -> {
                            val bits = (data[o].toInt() and 0xFF) or
                                ((data[o + 1].toInt() and 0xFF) shl 8) or
                                ((data[o + 2].toInt() and 0xFF) shl 16) or
                                (data[o + 3].toInt() shl 24)
                            Float.fromBits(bits)
                        }
                        8 -> {
                            var bits = 0L
                            for (k in 7 downTo 0) bits = (bits shl 8) or (data[o + k].toLong() and 0xFF)
                            Double.fromBits(bits).toFloat()
                        }
                        else -> throw AudioFormatException("不支持的 WAV 浮点位深：${info.bitsPerSample} bit")
                    }
                    else -> throw AudioFormatException("不支持的 WAV 编码（format=${info.audioFormat}）")
                }
            }
            out[f] = (sum / ch).coerceIn(-1f, 1f)
        }
        return out
    }

    private fun le16(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

    private fun le32(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)
}

/** 写入 16k 单声道 PCM16 WAV，支持流式追加，close 时回填长度字段。 */
class WavWriter16k(private val file: File) : Closeable {
    private val raf: RandomAccessFile
    private var dataBytes: Long = 0L

    init {
        file.parentFile?.mkdirs()
        raf = RandomAccessFile(file, "rw")
        raf.setLength(0)
        raf.write(header(0L))
    }

    fun write(samples: FloatArray, count: Int = samples.size) {
        if (count <= 0) return
        val buf = ByteArray(count * 2)
        for (i in 0 until count) {
            val s = (samples[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
            val v = s.toInt()
            buf[i * 2] = (v and 0xFF).toByte()
            buf[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        raf.write(buf)
        dataBytes += count * 2L
    }

    override fun close() {
        try {
            raf.seek(4)
            raf.write(le32((36L + dataBytes).toInt()))
            raf.seek(40)
            raf.write(le32(dataBytes.toInt()))
        } finally {
            raf.close()
        }
    }

    private fun header(dataBytes: Long): ByteArray {
        val h = ByteArray(44)
        fun putStr(offset: Int, s: String) {
            val b = s.toByteArray(Charsets.US_ASCII)
            System.arraycopy(b, 0, h, offset, minOf(b.size, 4))
        }
        fun putInt(offset: Int, v: Int) {
            h[offset] = (v and 0xFF).toByte()
            h[offset + 1] = ((v shr 8) and 0xFF).toByte()
            h[offset + 2] = ((v shr 16) and 0xFF).toByte()
            h[offset + 3] = ((v shr 24) and 0xFF).toByte()
        }
        fun putShort(offset: Int, v: Int) {
            h[offset] = (v and 0xFF).toByte()
            h[offset + 1] = ((v shr 8) and 0xFF).toByte()
        }
        putStr(0, "RIFF")
        putInt(4, (36 + dataBytes).toInt())
        putStr(8, "WAVE")
        putStr(12, "fmt ")
        putInt(16, 16)
        putShort(20, 1)
        putShort(22, 1)
        putInt(24, 16000)
        putInt(28, 16000 * 2)
        putShort(32, 2)
        putShort(34, 16)
        putStr(36, "data")
        putInt(40, dataBytes.toInt())
        return h
    }

    private fun le32(v: Int): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(), ((v shr 24) and 0xFF).toByte(),
    )
}
