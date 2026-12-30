package com.shengmo.audioscribe.core.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin

/**
 * 重采样器验收单测（对应需求）：重采样必须先低通再降采样，
 * 输入中高于 8kHz 的成分（降采样到 16k 后本会混叠进通带）能量必须被压到 ≤ -40dB。
 */
class StreamingResamplerTest {

    private fun sine(freq: Double, sampleRate: Int, seconds: Double, amp: Double = 0.8): FloatArray {
        val n = (sampleRate * seconds).toInt()
        return FloatArray(n) { i -> (amp * sin(2.0 * PI * freq * i / sampleRate)).toFloat() }
    }

    /** 均方根电平（dBFS）。 */
    private fun rmsDb(x: FloatArray, from: Int = 0, to: Int = x.size): Double {
        var sum = 0.0
        for (i in from until to) sum += x[i].toDouble() * x[i]
        val ms = sum / (to - from).coerceAtLeast(1)
        return 10.0 * log10(ms.coerceAtLeast(1e-24))
    }

    private fun middle(x: FloatArray, skipFrac: Double = 0.15): Pair<Int, Int> {
        val skip = (x.size * skipFrac).toInt().coerceAtLeast(0)
        return skip to (x.size - skip).coerceAtLeast(skip + 1)
    }

    @Test
    fun passband_1k_preserved_at_44k_and_48k() {
        for (inRate in intArrayOf(44100, 48000)) {
            val input = sine(1000.0, inRate, 1.0)
            val output = StreamingResampler.resample(input, inRate, 16000)
            val (is0, is1) = middle(input)
            val (os0, os1) = middle(output)
            val gain = rmsDb(output, os0, os1) - rmsDb(input, is0, is1)
            assertTrue("inRate=$inRate 1kHz 通带增益应接近 0dB，实际 $gain dB", abs(gain) < 0.3)
        }
    }

    /**
     * 需求单测：>8kHz 能量 ≤ -40dB。
     * 用 0.8 幅度正弦（约 -4.4dBFS）作为输入，比较输出与输入的均方根电平差（衰减量）。
     */
    @Test
    fun stopband_above_8k_attenuated_at_least_40db() {
        val inputRates = intArrayOf(44100, 48000)
        // 44100 的奈奎斯特频率是 22050，测试频率需低于它
        val stopFreqs = doubleArrayOf(9000.0, 10000.0, 12000.0, 15000.0, 20000.0)
        for (inRate in inputRates) {
            for (freq in stopFreqs) {
                if (freq >= inRate / 2.0 - 500) continue
                val input = sine(freq, inRate, 1.0)
                val output = StreamingResampler.resample(input, inRate, 16000)
                val (is0, is1) = middle(input)
                val (os0, os1) = middle(output)
                val attenuation = rmsDb(output, os0, os1) - rmsDb(input, is0, is1)
                assertTrue(
                    "inRate=$inRate 输入 ${freq.toInt()}Hz 时衰减仅 $attenuation dB（要求 ≤ -40dB）",
                    attenuation <= -40.0
                )
                // 绝对电平也应在 -40dBFS 以下（输入 0.8 幅度约 -4.4dBFS，衰减 40dB 后 ≤ -44dBFS）
                assertTrue(
                    "inRate=$inRate 输入 ${freq.toInt()}Hz 时输出绝对电平 ${rmsDb(output, os0, os1)} dBFS 过高",
                    rmsDb(output, os0, os1) <= -40.0
                )
            }
        }
    }

    @Test
    fun output_length_matches_ratio() {
        for (inRate in intArrayOf(44100, 48000, 22050, 8000, 32000)) {
            val input = sine(440.0, inRate, 1.0)
            val output = StreamingResampler.resample(input, inRate, 16000)
            val expected = input.size.toDouble() * 16000.0 / inRate
            assertTrue(
                "inRate=$inRate 输出长度 ${output.size} 与期望 $expected 偏差过大",
                abs(output.size - expected) <= 64.0
            )
        }
    }

    @Test
    fun chunked_streaming_equals_single_shot() {
        val inRate = 44100
        val input = sine(1000.0, inRate, 0.5)
        val single = StreamingResampler.resample(input, inRate, 16000)

        val chunks = ArrayList<Float>()
        val resampler = StreamingResampler(inRate, 16000)
        var pos = 0
        while (pos < input.size) {
            val n = minOf(1234, input.size - pos)
            resampler.feed(input, pos, n) { arr, count ->
                for (i in 0 until count) chunks.add(arr[i])
            }
            pos += n
        }
        resampler.flush { arr, count ->
            for (i in 0 until count) chunks.add(arr[i])
        }
        val chunked = chunks.toFloatArray()

        assertTrue("分块与单次输出长度应一致：${single.size} vs ${chunked.size}", abs(single.size - chunked.size) <= 1)
        val n = minOf(single.size, chunked.size)
        var maxDiff = 0.0
        for (i in 0 until n) {
            val d = abs(single[i].toDouble() - chunked[i].toDouble())
            if (d > maxDiff) maxDiff = d
        }
        assertTrue("分块与单次输出最大差异 $maxDiff 过大", maxDiff < 1e-4)
    }

    @Test
    fun sixteen_k_input_keeps_passband_and_length() {
        val input = sine(1000.0, 16000, 1.0)
        val output = StreamingResampler.resample(input, 16000, 16000)
        val expected = input.size
        assertEquals("16k→16k 输出长度应保持", expected.toDouble(), output.size.toDouble(), 2.0)
        val (is0, is1) = middle(input)
        val (os0, os1) = middle(output)
        val gain = rmsDb(output, os0, os1) - rmsDb(input, is0, is1)
        assertTrue("16k→16k 1kHz 增益 $gain dB 偏差过大", abs(gain) < 0.3)
    }

    @Test
    fun resampler_exposes_rational_ratio() {
        val r = StreamingResampler(44100, 16000)
        assertEquals(160, r.L)
        assertEquals(441, r.M)
        assertEquals(44100 * 160 / 441, 16000)
        // 32000 → 16000 应为 1/2
        val r2 = StreamingResampler(32000, 16000)
        assertEquals(1, r2.L)
        assertEquals(2, r2.M)
        assertEquals(192, r.tapsPerPhase)
        // 统计口径：inputSamples / outputSamples 与实际输出一致
        val input = sine(500.0, 44100, 0.25)
        val r3 = StreamingResampler(44100, 16000)
        val sink = ArrayList<Float>()
        r3.feed(input, 0, input.size) { arr, count -> for (i in 0 until count) sink.add(arr[i]) }
        r3.flush { arr, count -> for (i in 0 until count) sink.add(arr[i]) }
        assertEquals(input.size.toLong(), r3.inputSamples)
        assertEquals(sink.size.toLong(), r3.outputSamples)
        assertTrue("输出采样数 ${sink.size} 与理论值偏差过大", abs(sink.size.toDouble() - input.size.toDouble() * 160.0 / 441.0) <= 64.0)
    }
}
