package com.skeuo.music.player

import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * 解码器 PCM → 输出流 PCM 的格式转换（纯函数，便于单测）。
 *
 * 为什么必须有这一层：
 *  - MediaCodec 解 FLAC 高解析时，输出可能是 **24bit packed**（3 字节/采样）或 32bit，
 *    而 AAudio / AudioTrack 只接受 I16 或 FLOAT，USB DAC 则可能要 S24_3 / S32；
 *  - 若把 24bit 字节直接当 I16 送出去，采样被错位解读，听感就是极强的白噪声。
 *
 * 统一策略：先解成归一化浮点（-1..1），再写目标格式。
 *
 * 声道数不一致时：
 *  - 目标声道 > 源声道：多出来的声道填静音（不能复制最后一个声道）；
 *  - 目标声道 < 源声道（最多降到 2）：**必须下混**，不能只取前两声道——
 *    5.1 的人声在中置，直接丢掉等于"人声消失"。
 */
object PcmFormat {

    const val ENC_16 = 2
    const val ENC_8 = 3
    const val ENC_FLOAT = 4
    const val ENC_24 = 21      // ENCODING_PCM_24BIT_PACKED / USB S24_3LE
    const val ENC_32 = 22      // ENCODING_PCM_32BIT / USB S32_LE

    /** -3dB，ITU-R BS.775 下混用的系数 */
    private const val M = 0.70710678f

    fun normalize(enc: Int): Int = when (enc) {
        ENC_FLOAT, ENC_8, ENC_24, ENC_32 -> enc
        else -> ENC_16
    }

    fun bytesOf(enc: Int): Int = when (enc) {
        ENC_8 -> 1
        ENC_FLOAT, ENC_32 -> 4
        ENC_24 -> 3
        else -> 2
    }

    /** 位深 → 内部编码常量 */
    fun encForBits(bits: Int): Int = when {
        bits <= 8 -> ENC_8
        bits <= 16 -> ENC_16
        bits <= 24 -> ENC_24
        else -> ENC_32
    }

    fun bitsOf(enc: Int): Int = when (enc) {
        ENC_8 -> 8
        ENC_FLOAT, ENC_32 -> 32
        ENC_24 -> 24
        else -> 16
    }

    /**
     * 软件音量档位（千分之一，1000 = 满）→ 线性增益。
     *
     * UAC 独占绕开了 AudioFlinger，系统音量对这条通道完全不起作用，
     * 只能在这里对 PCM 做数字衰减。两条设计约束：
     *
     *  1. **满档必须精确等于 1.0**，好让 [packSamples] / [convert] 走原来的
     *     直通/纯整数移位路径 —— 不动音量时依然是 bit-perfect，一个比特都不碰；
     *  2. 走 **dB 曲线**而不是线性百分比：听感均匀，且低端可精细调。
     *     线性百分比下 0~50% 会挤掉绝大部分可听变化，实际没法用。
     */
    fun gainOf(permille: Int): Float {
        val v = permille.coerceIn(0, 1000)
        if (v >= 1000) return 1f                  // 0 dB：完全旁路
        if (v <= 0) return 0f                     // 拖到底就是静音，不要留 -60dB 的底噪
        val db = VOLUME_DB_FLOOR * (1.0 - v / 1000.0)
        return Math.pow(10.0, db / 20.0).toFloat()
    }

    /** 档位 → 衰减量（dB），仅用于界面显示 */
    fun dbOf(permille: Int): Double {
        val v = permille.coerceIn(0, 1000)
        return if (v >= 1000) 0.0 else VOLUME_DB_FLOOR * (1.0 - v / 1000.0)
    }

    /** 最低档对应的衰减：拖到底之前还有 60dB 可用，日常微调大多落在 -20dB 以内 */
    const val VOLUME_DB_FLOOR = -60.0
    const val VOLUME_MAX = 1000

    /* ---------------- 下混矩阵 ---------------- */

    /**
     * 多声道 → 立体声的下混权重（每声道对 L / R 的增益）。
     *
     * 声道顺序按 FLAC / WAV 的标准布局：
     *  3 = FL FR FC
     *  4 = FL FR BL BR
     *  5 = FL FR FC BL BR
     *  6 = FL FR FC LFE SL SR
     *  7 = FL FR FC LFE BC SL SR
     *  8 = FL FR FC LFE BL BR SL SR
     *
     * LFE 不并入主声道（下混里丢掉是标准做法，硬加会糊掉低频）；
     * 返回 null 表示没有对应布局，调用方退回"只取前两声道"。
     */
    private fun matrix(srcCh: Int): Array<FloatArray>? = when (srcCh) {
        3 -> arrayOf(
            floatArrayOf(1f, 0f, M),
            floatArrayOf(0f, 1f, M)
        )
        4 -> arrayOf(
            floatArrayOf(1f, 0f, M, 0f),
            floatArrayOf(0f, 1f, 0f, M)
        )
        5 -> arrayOf(
            floatArrayOf(1f, 0f, M, M, 0f),
            floatArrayOf(0f, 1f, M, 0f, M)
        )
        6 -> arrayOf(
            floatArrayOf(1f, 0f, M, 0f, M, 0f),
            floatArrayOf(0f, 1f, M, 0f, 0f, M)
        )
        7 -> arrayOf(
            floatArrayOf(1f, 0f, M, 0f, M, M, 0f),
            floatArrayOf(0f, 1f, M, 0f, M, 0f, M)
        )
        8 -> arrayOf(
            floatArrayOf(1f, 0f, M, 0f, M, 0f, M, 0f),
            floatArrayOf(0f, 1f, M, 0f, 0f, M, 0f, M)
        )
        else -> null
    }

    private fun clampLong(v: Double, bits: Int): Int {
        val hi = (1L shl (bits - 1)) - 1L
        val lo = -(1L shl (bits - 1))
        val r = Math.round(v)
        return when {
            r > hi -> hi.toInt()
            r < lo -> lo.toInt()
            else -> r.toInt()
        }
    }

    /* ---------------- 整数样本打包 ---------------- */

    /**
     * 整数样本（原位深）→ 目标输出格式的字节流。
     *
     * FLAC 自己解出来的就是整数样本，这里直接打包成 S16 / S24_3 / S32 / F32：
     * 24bit 源配 S24 输出时基本只是字节重排，不经过浮点，天然无损。
     *
     * 目标声道少于源声道（且目标 ≤ 2）时按 [matrix] 下混；否则多出的声道填静音。
     */
    fun packSamples(
        src: IntArray, from: Int, frames: Int, srcCh: Int, srcBits: Int,
        dstCh: Int, dstEnc: Int, dst: ByteArray, gain: Float = 1f
    ): Int {
        if (frames <= 0 || srcCh <= 0 || dstCh <= 0) return 0
        val bytes = bytesOf(dstEnc)
        if (dst.size < frames * dstCh * bytes) return 0
        // 满档 = 不碰样本：24bit 源配 S24 输出时仍是纯字节重排，零浮点、零舍入
        val ag = gain != 1f
        val g = gain.toDouble()
        val down = dstCh < srcCh && dstCh <= 2
        val mat = if (down) matrix(srcCh) else null
        val mix = IntArray(2)
        var o = 0
        for (i in 0 until frames) {
            val base = (from + i) * srcCh
            if (down) {
                if (mat != null) {
                    var l = 0.0
                    var r = 0.0
                    for (c in 0 until srcCh) {
                        val v = src[base + c]
                        l += v * mat[0][c]
                        r += v * mat[1][c]
                    }
                    mix[0] = clampLong(if (ag) l * g else l, srcBits)
                    mix[1] = clampLong(if (ag) r * g else r, srcBits)
                } else {
                    // 没有对应布局表：退化为只取前两声道（单声道源则复制）
                    mix[0] = src[base]
                    mix[1] = if (srcCh > 1) src[base + 1] else src[base]
                    if (ag) {
                        mix[0] = (mix[0] * g).roundToInt()
                        mix[1] = (mix[1] * g).roundToInt()
                    }
                }
                if (dstCh == 1) {
                    mix[0] = ((mix[0].toLong() + mix[1].toLong()) / 2L).toInt()
                }
                for (c in 0 until dstCh) o = put(dst, o, mix[c], srcBits, dstEnc)
            } else {
                for (c in 0 until dstCh) {
                    // 超出源声道的输出声道必须静音：复制最后一个源声道会把
                    // 右声道灌进中置/低音/环绕，和 convert 的规则也不一致
                    val raw = when {
                        c < srcCh -> src[base + c]
                        srcCh == 1 -> src[base]
                        else -> 0
                    }
                    // 整数域衰减用 Double 乘再四舍五入：24bit 样本在 Double 里可精确表示，
                    // 舍入只发生在最后一步（数字音量不可避免的一次量化）
                    val s = if (ag) (raw * g).roundToInt() else raw
                    o = put(dst, o, s, srcBits, dstEnc)
                }
            }
        }
        return o
    }

    /** 写一个整数样本，返回新的偏移 */
    private fun put(dst: ByteArray, o: Int, s: Int, srcBits: Int, enc: Int): Int = when (enc) {
        ENC_16 -> {
            val shift = srcBits - 16
            val v = if (shift >= 0) s shr shift else s shl -shift
            dst[o] = v.toByte()
            dst[o + 1] = (v shr 8).toByte()
            o + 2
        }
        ENC_24 -> {
            val v = if (srcBits > 24) s shr (srcBits - 24) else s shl (24 - srcBits)
            dst[o] = v.toByte()
            dst[o + 1] = (v shr 8).toByte()
            dst[o + 2] = (v shr 16).toByte()
            o + 3
        }
        ENC_32 -> {
            val v = if (srcBits >= 32) s else s shl (32 - srcBits)
            dst[o] = v.toByte()
            dst[o + 1] = (v shr 8).toByte()
            dst[o + 2] = (v shr 16).toByte()
            dst[o + 3] = (v shr 24).toByte()
            o + 4
        }
        ENC_8 -> {
            val q = if (srcBits >= 8) s shr (srcBits - 8) else s shl (8 - srcBits)
            dst[o] = (q + 128).coerceIn(0, 255).toByte()
            o + 1
        }
        else -> {
            val scale = (1L shl (srcBits - 1)).toFloat()
            val b = java.lang.Float.floatToIntBits(s / scale)
            dst[o] = b.toByte()
            dst[o + 1] = (b shr 8).toByte()
            dst[o + 2] = (b shr 16).toByte()
            dst[o + 3] = (b shr 24).toByte()
            o + 4
        }
    }

    /** 转换后需要的字节数（源字节数不足一帧时返回 0） */
    fun convertedSize(size: Int, srcEnc: Int, srcCh: Int, dstEnc: Int, dstCh: Int): Int {
        val sFrame = bytesOf(srcEnc) * srcCh
        if (sFrame <= 0 || srcCh <= 0 || dstCh <= 0) return 0
        val frames = size / sFrame
        if (frames <= 0) return 0
        return frames * dstCh * bytesOf(dstEnc)
    }

    /**
     * 把 [size] 字节的源数据转成目标格式写入 [dst]，返回写入字节数。
     * 调用前先用 [convertedSize] 保证 [dst] 容量足够。
     */
    fun convert(
        src: ByteArray,
        size: Int,
        srcEnc: Int,
        srcCh: Int,
        dstEnc: Int,
        dstCh: Int,
        dst: ByteArray,
        gain: Float = 1f
    ): Int {
        val enc = normalize(srcEnc)
        val out = normalize(dstEnc)
        val sBytes = bytesOf(enc)
        val dBytes = bytesOf(out)
        val sFrame = sBytes * srcCh
        if (sFrame <= 0 || srcCh <= 0 || dstCh <= 0) return 0
        val frames = size / sFrame
        if (frames <= 0) return 0
        val dFrame = dBytes * dstCh
        val need = frames * dFrame
        if (dst.size < need) return 0

        // 直通：同声道、同编码、且不动音量。
        // 一旦要衰减就不能再 memcpy —— 但满档（gain == 1）时这里保住了零拷贝。
        if (srcCh == dstCh && enc == out && gain == 1f) {
            System.arraycopy(src, 0, dst, 0, need)
            return need
        }
        val ag = gain != 1f

        val down = dstCh < srcCh && dstCh <= 2
        val mat = if (down) matrix(srcCh) else null
        var si = 0
        var di = 0
        for (f in 0 until frames) {
            if (down) {
                var l = 0f
                var r = 0f
                if (mat != null) {
                    for (c in 0 until srcCh) {
                        val v = sampleAt(src, si + c * sBytes, enc)
                        l += v * mat[0][c]
                        r += v * mat[1][c]
                    }
                } else {
                    l = sampleAt(src, si, enc)
                    r = if (srcCh > 1) sampleAt(src, si + sBytes, enc) else l
                }
                // 下混是多路相加，可能超过满量程：硬限幅（否则 16/24bit 会回绕成反相噪声）
                if (l > 1f) l = 1f else if (l < -1f) l = -1f
                if (r > 1f) r = 1f else if (r < -1f) r = -1f
                // 衰减放在限幅之后：下混已经压回 ±1，再乘 ≤1 的增益不会二次越界
                if (ag) { l *= gain; r *= gain }
                if (dstCh == 1) {
                    di = putF(dst, di, (l + r) * 0.5f, out)
                } else {
                    di = putF(dst, di, l, out)
                    di = putF(dst, di, r, out)
                }
            } else {
                for (oc in 0 until dstCh) {
                    // 单声道源复制到各声道；多声道源只取前两声道，其余声道静音
                    // （把左声道复制到中置/环绕会明显跑声，不如留空）
                    val sc = if (oc < srcCh) oc else if (srcCh == 1) 0 else -1
                    val v = if (sc >= 0) sampleAt(src, si + sc * sBytes, enc) else 0f
                    di = putF(dst, di, if (ag) v * gain else v, out)
                }
            }
            si += sFrame
        }
        return need
    }

    private fun putF(dst: ByteArray, o: Int, v: Float, enc: Int): Int = when (enc) {
        ENC_FLOAT -> {
            putInt(dst, o, java.lang.Float.floatToIntBits(v))
            o + 4
        }
        ENC_24 -> {
            // 满量程 = 2^23；+1.0 夹到 8388607，-1.0 到 -8388608
            val s = (v * 8388608f).roundToInt().coerceIn(-8388608, 8388607)
            dst[o] = (s and 0xFF).toByte()
            dst[o + 1] = ((s shr 8) and 0xFF).toByte()
            dst[o + 2] = ((s shr 16) and 0xFF).toByte()
            o + 3
        }
        ENC_32 -> {
            val s = (v.toDouble() * 2147483648.0).roundToLong()
                .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
            putInt(dst, o, s)
            o + 4
        }
        ENC_8 -> {
            dst[o] = (((v * 128f).roundToInt().coerceIn(-128, 127)) + 128).toByte()
            o + 1
        }
        else -> {
            val s = (v * 32768f).roundToInt().coerceIn(-32768, 32767)
            dst[o] = (s and 0xFF).toByte()
            dst[o + 1] = ((s shr 8) and 0xFF).toByte()
            o + 2
        }
    }

    /** 读一个采样并归一化到 -1..1（小端） */
    fun sampleAt(b: ByteArray, i: Int, enc: Int): Float = when (enc) {
        ENC_FLOAT -> java.lang.Float.intBitsToFloat(
            (b[i].toInt() and 0xFF) or
                ((b[i + 1].toInt() and 0xFF) shl 8) or
                ((b[i + 2].toInt() and 0xFF) shl 16) or
                ((b[i + 3].toInt() and 0xFF) shl 24)
        )
        ENC_24 -> {
            val raw = (b[i].toInt() and 0xFF) or
                ((b[i + 1].toInt() and 0xFF) shl 8) or
                ((b[i + 2].toInt() and 0xFF) shl 16)
            // 24bit 符号扩展到 32bit
            (((raw shl 8) shr 8).toFloat()) / 8388608f
        }
        ENC_32 -> {
            val raw = (b[i].toInt() and 0xFF) or
                ((b[i + 1].toInt() and 0xFF) shl 8) or
                ((b[i + 2].toInt() and 0xFF) shl 16) or
                ((b[i + 3].toInt() and 0xFF) shl 24)
            raw.toFloat() / 2147483648f
        }
        ENC_8 -> ((b[i].toInt() and 0xFF) - 128) / 128f
        else -> {
            val raw = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
            raw.toShort().toFloat() / 32768f
        }
    }

    private fun putInt(dst: ByteArray, i: Int, v: Int) {
        dst[i] = (v and 0xFF).toByte()
        dst[i + 1] = ((v shr 8) and 0xFF).toByte()
        dst[i + 2] = ((v shr 16) and 0xFF).toByte()
        dst[i + 3] = ((v shr 24) and 0xFF).toByte()
    }
}
