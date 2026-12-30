package com.shengmo.audioscribe.core.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 有理数多相重采样：**先低通滤波，再降采样**（升采样同一套）。
 *
 * 实现要点：
 *  - 把输入/输出采样率之比化为 L/M；
 *  - 在输入采样率域设计 Kaiser 窗 sinc 低通核（192 抽头，Kaiser β=9，阻带约 80dB），
 *    截止频率 fc = 0.5 * min(1, outRate/inRate) * 0.82，例如 48k→16k 约 6.56kHz，
 *    8kHz 已在阻带内（测试断言 >8kHz 能量相对输入 ≤ -40dB）；
 *  - 输出第 n 个采样对应输入时刻 t = n*M/L = i0 + phase/L，
 *    取值 y[n] = Σ_k x[i0-k] * w(k + phase/L)，系数按相位预计算成 L×192 表，
 *    避免插零卷积的浪费；
 *  - 流式分块 feed，内部只保留最近 192 个输入采样，长音频不会整段进内存；
 *  - 输出长度 = ceil(totalIn * outRate / inRate)，末尾 flush() 补齐。
 */
class StreamingResampler(
    val inRate: Int,
    val outRate: Int = 16000,
    taps: Int = 0,
) {
    init {
        require(inRate > 0 && outRate > 0) { "采样率必须为正" }
    }

    private val sameRate: Boolean = inRate == outRate
    private val g: Int = gcd(inRate, outRate)
    /** 上采样因子 */
    val L: Int = outRate / g
    /** 下采样因子 */
    val M: Int = inRate / g
    /** 每个输出采样参与运算的输入抽头数 */
    val tapsPerPhase: Int = if (taps > 0) taps else DEFAULT_TAPS
    private val coef: FloatArray = if (sameRate) FloatArray(0) else designCoefficients(inRate, outRate, L, tapsPerPhase)

    private val t = tapsPerPhase
    private var buf = FloatArray(32768)
    private var head = 0
    private var len = 0
    private var bufStart = -t.toLong()
    private var totalIn = 0L
    private var nextOut = 0L
    private var totalOut = -1L
    private val outBuf = FloatArray(8192)
    private var outLen = 0

    init {
        // 预置 t 个零采样作为负下标填充（卷积分支无需判断边界）
        if (!sameRate) {
            len = t
        }
    }

    /** 已输入的总采样数 */
    val inputSamples: Long get() = totalIn

    /** 已输出的总采样数 */
    val outputSamples: Long get() = nextOut

    /**
     * 送入一块单声道浮点采样（[-1,1]），可重复调用。
     * sink 会在缓冲区满时被回调，array 从 0 开始共 count 个有效采样；回调返回后数组会被复用。
     */
    fun feed(input: FloatArray, offset: Int = 0, count: Int = input.size - offset, sink: (FloatArray, Int) -> Unit) {
        if (count <= 0) return
        if (sameRate) {
            if (offset == 0) {
                sink(input, count)
            } else {
                sink(input.copyOfRange(offset, offset + count), count)
            }
            totalIn += count
            nextOut += count
            return
        }
        ensureCapacity(count)
        System.arraycopy(input, offset, buf, head + len, count)
        len += count
        totalIn += count
        compute(sink, flushing = false)
    }

    /** 输入结束后调用，输出剩余的尾部采样。 */
    fun flush(sink: (FloatArray, Int) -> Unit) {
        if (sameRate) return
        totalOut = (totalIn * L + M - 1) / M
        compute(sink, flushing = true)
        if (outLen > 0) {
            sink(outBuf, outLen)
            outLen = 0
        }
    }

    private fun ensureCapacity(extra: Int) {
        if (head + len + extra <= buf.size) return
        if (len + extra <= buf.size) {
            System.arraycopy(buf, head, buf, 0, len)
            head = 0
            return
        }
        var newSize = buf.size * 2
        while (newSize < len + extra) newSize *= 2
        val nb = FloatArray(newSize)
        System.arraycopy(buf, head, nb, 0, len)
        buf = nb
        head = 0
    }

    private fun compute(sink: (FloatArray, Int) -> Unit, flushing: Boolean) {
        val l = L.toLong()
        val m = M.toLong()
        val kCount = t
        while (true) {
            val n = nextOut
            if (flushing && n >= totalOut) break
            val num = n * m
            val i0 = num / l
            if (!flushing) {
                val lastAvail = bufStart + len - 1
                if (i0 > lastAvail) break
            }
            val phase = (num % l).toInt()
            val posBase = head + (i0 - bufStart).toInt()
            val cbase = phase * kCount
            var acc = 0f
            var p = posBase
            var c = cbase
            for (k in 0 until kCount) {
                acc += buf[p] * coef[c]
                p--
                c++
            }
            outBuf[outLen++] = acc
            if (outLen == outBuf.size) {
                sink(outBuf, outLen)
                outLen = 0
            }
            nextOut++
        }
        // 丢掉不再会被用到的旧输入（保留 t 个采样窗口）
        val nextI0 = nextOut * m / l
        val keepFrom = max(-kCount.toLong(), nextI0 - (kCount - 1L))
        if (keepFrom > bufStart) {
            val drop = minOf(keepFrom - bufStart, len.toLong()).toInt()
            head += drop
            len -= drop
            bufStart += drop
            if (len == 0) head = 0
        }
    }

    companion object {
        const val DEFAULT_TAPS = 192
        private const val KAISER_BETA = 9.0
        private const val CUTOFF_SCALE = 0.82

        private fun gcd(a: Int, b: Int): Int {
            var x = a
            var y = b
            while (y != 0) {
                val r = x % y
                x = y
                y = r
            }
            return if (x == 0) 1 else x
        }

        private fun besselI0(x: Double): Double {
            var sum = 1.0
            var term = 1.0
            val half = x / 2.0
            var k = 1
            while (k < 80) {
                term *= (half / k) * (half / k)
                sum += term
                if (term < 1e-14 * sum) break
                k++
            }
            return sum
        }

        private fun designCoefficients(inRate: Int, outRate: Int, L: Int, taps: Int): FloatArray {
            val fc = 0.5 * min(1.0, outRate.toDouble() / inRate.toDouble()) * CUTOFF_SCALE
            val center = taps / 2.0
            val i0b = besselI0(KAISER_BETA)
            val coef = FloatArray(L * taps)
            var sum = 0.0
            for (p in 0 until L) {
                val delta = p.toDouble() / L
                val base = p * taps
                for (k in 0 until taps) {
                    val time = k + delta
                    val x = time - center
                    val sinc = if (abs(x) < 1e-9) 1.0 else sin(2.0 * PI * fc * x) / (2.0 * PI * fc * x)
                    val u = x / center
                    val win = if (u <= -1.0 || u >= 1.0) 0.0 else besselI0(KAISER_BETA * sqrt(1.0 - u * u)) / i0b
                    val v = 2.0 * fc * sinc * win
                    coef[base + k] = v.toFloat()
                    sum += v
                }
            }
            // 归一化：各相位平均直流增益为 1
            val norm = (sum / L).toFloat()
            if (norm != 0f) {
                for (i in coef.indices) coef[i] /= norm
            }
            return coef
        }

        /** 一次性重采样（测试/短音频用）。 */
        fun resample(input: FloatArray, inRate: Int, outRate: Int = 16000): FloatArray {
            if (inRate == outRate) return input.copyOf()
            val total = (input.size.toLong() * outRate + inRate - 1) / inRate
            if (total <= 0) return FloatArray(0)
            val out = FloatArray(total.toInt())
            var pos = 0
            fun emit(arr: FloatArray, n: Int) {
                val c = minOf(n, out.size - pos)
                if (c > 0) {
                    System.arraycopy(arr, 0, out, pos, c)
                    pos += c
                }
            }
            val r = StreamingResampler(inRate, outRate)
            r.feed(input, 0, input.size, ::emit)
            r.flush(::emit)
            return if (pos == out.size) out else out.copyOf(pos)
        }
    }
}
