package com.skeuo.music.player

import com.skeuo.music.util.BugLog
import java.io.EOFException
import java.io.InputStream

/**
 * 极简 FLAC 解码器（纯 Kotlin，无第三方依赖、无 JNI）。
 *
 * 为什么要有它：Android 平台的 FLAC 解码器默认吐 16bit PCM，
 * 24bit 音源在解码这一步就被砍掉低 8 位，后面的独占输出再高也救不回来。
 * 这里自己按 RFC 9639 / FLAC 格式规范解，样本保持原始位深（8/16/24/32），
 * 交给 [PcmFormat] 直接打包成 S24_3 / S32 / float，才算真正的 bit-perfect。
 *
 * 只覆盖音频：STREAMINFO / SEEKTABLE 解析，帧头、子帧（CONSTANT / VERBATIM /
 * FIXED / LPC）、Rice 残差、立体声去相关。VORBIS_COMMENT、PICTURE 等元数据直接跳过。
 */
class FlacDecoder(input: InputStream, preset: StreamInfo? = null) {

    data class SeekPoint(val sample: Long, val offset: Long)

    /** 流级信息：首帧解析一次，之后 seek 重建解码器时直接复用 */
    data class StreamInfo(
        val sampleRate: Int,
        val channels: Int,
        val bitsPerSample: Int,
        val totalSamples: Long,
        val maxBlockSize: Int,
        val seekTable: List<SeekPoint>,
        /** 第一帧相对文件开头的字节偏移：SEEKTABLE 的 offset 是相对它、不是绝对位置 */
        val audioStart: Long = 0L
    )

    private val `in` = if (input is java.io.BufferedInputStream) input else java.io.BufferedInputStream(input, 64 * 1024)
    private val bits = BitReader(`in`)

    val info: StreamInfo = preset ?: parseStreamInfo()

    val sampleRate: Int get() = info.sampleRate
    val channels: Int get() = info.channels
    val bitsPerSample: Int get() = info.bitsPerSample
    val totalSamples: Long get() = info.totalSamples
    val maxBlockSize: Int get() = info.maxBlockSize
    val seekTable: List<SeekPoint> get() = info.seekTable

    /** 已经解出的样本数（每声道）。seek 后由调用方回填到 target */
    var decodedSamples: Long = 0L

    /** 最近一次读取失败的异常；正常读到结尾就是 null */
    val readError: Throwable? get() = bits.error

    /** 当前帧的块大小 */
    var blockSize: Int = 0
        private set

    private fun parseStreamInfo(): StreamInfo {
        val magic = ByteArray(4)
        var n = 0
        while (n < 4) {
            val r = `in`.read(magic, n, 4 - n)
            if (r <= 0) throw EOFException("不是 FLAC 流")
            n += r
        }
        if (String(magic, Charsets.ISO_8859_1) != "fLaC") throw IllegalStateException("不是 FLAC 流")

        var sr = 0
        var ch = 0
        var bps = 0
        var total = 0L
        var maxBlock = 4608
        val seeks = ArrayList<SeekPoint>()
        var audioStart = 4L

        var last = false
        while (!last) {
            val header = `in`.read()
            if (header < 0) throw EOFException("元数据被截断")
            last = header and 0x80 != 0
            val type = header and 0x7F
            val len = readUInt24()
            val body = ByteArray(len)
            var off = 0
            while (off < len) {
                val r = `in`.read(body, off, len - off)
                if (r <= 0) throw EOFException("元数据被截断")
                off += r
            }
            when (type) {
                TYPE_STREAMINFO -> {
                    if (len < 34) throw IllegalStateException("STREAMINFO 长度异常")
                    val minBlock = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
                    maxBlock = ((body[2].toInt() and 0xFF) shl 8) or (body[3].toInt() and 0xFF)
                    sr = ((body[10].toInt() and 0xFF) shl 12) or
                        ((body[11].toInt() and 0xFF) shl 4) or
                        ((body[12].toInt() and 0xF0) ushr 4)
                    ch = ((body[12].toInt() and 0x0E) ushr 1) + 1
                    bps = (((body[12].toInt() and 0x01) shl 4) or ((body[13].toInt() and 0xF0) ushr 4)) + 1
                    total = ((body[13].toLong() and 0x0F) shl 32) or
                        ((body[14].toLong() and 0xFF) shl 24) or
                        ((body[15].toLong() and 0xFF) shl 16) or
                        ((body[16].toLong() and 0xFF) shl 8) or
                        (body[17].toLong() and 0xFF)
                    if (minBlock > maxBlock || maxBlock <= 0) maxBlock = 4608
                }
                TYPE_SEEKTABLE -> {
                    var p = 0
                    while (p + 18 <= len) {
                        val sp = readLongBE(body, p)
                        val o = readLongBE(body, p + 8)
                        val frames = ((body[p + 16].toInt() and 0xFF) shl 8) or (body[p + 17].toInt() and 0xFF)
                        // 0xFFFFFFFFFFFFFFFF 是占位点，跳过
                        if (sp >= 0 && frames > 0 && o > 0) seeks.add(SeekPoint(sp, o))
                        p += 18
                    }
                }
                else -> Unit // VORBIS_COMMENT / PICTURE / PADDING 一律跳过
            }
            // 4 字节块头 + 块体；循环结束时正好是第一帧的偏移
            audioStart += 4L + len
        }
        if (sr <= 0) throw IllegalStateException("STREAMINFO 缺失")
        return StreamInfo(
            sampleRate = sr,
            channels = ch,
            bitsPerSample = bps,
            totalSamples = total,
            maxBlockSize = maxBlock.coerceIn(16, 65535),
            seekTable = seeks.sortedBy { it.sample },
            audioStart = audioStart
        )
    }

    /**
     * 解下一帧，把交错样本写进 [out]（长度至少 maxBlockSize * channels）。
     * 返回本帧每声道的样本数；流结束返回 -1。
     *
     * 帧与帧之间是字节对齐的，[BitReader] 在这里天然停在字节边界上。
     */
    fun nextFrame(out: IntArray): Int {
        var fails = 0
        while (true) {
            if (!seekSync()) return -1
            try {
                val n = decodeFrameBody(out)
                decodedSamples += n
                return n
            } catch (t: Throwable) {
                // 帧头对上了但帧体坏了（网络截断 / 不是帧边界）：退一格重新找同步
                if (t is EOFException) return -1
                bits.alignToByte()
                // 损坏的流里可能连续命中"长得像帧头"的字节。不设上限会一直在原地
                // 重扫、白吃 CPU；超过阈值就交还给上层按播放失败处理。
                if (++fails > 512) throw IllegalStateException("连续坏帧过多")
            }
        }
    }

    /* ---------------- 帧 ---------------- */

    private fun decodeFrameBody(out: IntArray): Int {
        // sync(14) + reserved(1) + blocking(1)
        val sync = bits.readBits(15)
        if (sync != 0x7FFC) throw IllegalStateException("sync")
        val blocking = bits.readBits(1)
        val bsCode = bits.readBits(4)
        val srCode = bits.readBits(4)
        val chCode = bits.readBits(4)
        val ssCode = bits.readBits(3)
        bits.readBits(1) // reserved

        bits.readUtf8Number() // 帧号或起始样本号，定位用不上，跳过

        val bs = when (bsCode) {
            0 -> throw IllegalStateException("block size 0")
            1 -> 192
            in 2..5 -> 576 shl (bsCode - 2)
            6 -> bits.readBits(8) + 1
            7 -> bits.readBits(16) + 1
            else -> 256 shl (bsCode - 8)
        }
        // 调用方的缓冲区按 STREAMINFO 的 maxBlockSize 分配。损坏/伪造的流如果声明
        // 更小的块、帧里却给出更大的值，不拦住就会写穿数组（native 崩溃，无法捕获）。
        if (bs > maxBlockSize) throw IllegalStateException("块大小超出声明")

        when (srCode) {
            12 -> bits.readBits(8)
            13, 14 -> bits.readBits(16)
            else -> Unit
        }
        bits.readBits(8) // CRC-8，暂不校验

        val chn = when (chCode) {
            in 0..7 -> chCode + 1
            8, 9, 10 -> 2
            else -> throw IllegalStateException("声道分配非法")
        }
        if (chn > channels || bs * chn > out.size) throw IllegalStateException("帧尺寸异常")

        val bps = when (ssCode) {
            0 -> bitsPerSample
            1 -> 8
            2 -> 12
            4 -> 16
            5 -> 20
            6 -> 24
            7 -> 32
            else -> throw IllegalStateException("位深非法")
        }
        // 子帧：独立声道各解各的；立体声去相关的三种模式解完再还原
        for (i in 0 until chn) {
            val subBps = if (chCode == 8 && i == 1) bps + 1
            else if (chCode == 9 && i == 0) bps + 1
            else if (chCode == 10 && i == 1) bps + 1
            else bps
            decodeSubframe(subBps, bs, out, i, chn)
        }

        when (chCode) {
            8 -> for (i in 0 until bs) out[i * 2 + 1] = out[i * 2] - out[i * 2 + 1]      // left/side
            9 -> for (i in 0 until bs) out[i * 2] = out[i * 2 + 1] + out[i * 2]          // right/side
            10 -> for (i in 0 until bs) {                                              // mid/side
                val side = out[i * 2 + 1]
                var mid = out[i * 2] shl 1
                mid = mid or (side and 1)
                out[i * 2] = (mid + side) shr 1
                out[i * 2 + 1] = (mid - side) shr 1
            }
        }

        bits.readBits(16) // 帧 CRC-16
        blockSize = bs
        return bs
    }

    /**
     * 子帧。数据按声道交错写入 out：out[i * chn + ch]。
     * wasted bits 的处理顺序很关键：先按 (位深 - wasted) 解码，最后整体左移回去。
     */
    private fun decodeSubframe(bpsIn: Int, bs: Int, out: IntArray, ch: Int, chn: Int) {
        bits.readBits(1) // 必须是 0
        val type = bits.readBits(6)
        var wasted = 0
        if (bits.readBits(1) == 1) wasted = bits.readUnary() + 1
        val bps = bpsIn - wasted
        if (bps <= 0 || bps > 32) throw IllegalStateException("子帧位深非法")
        when {
            type == 0 -> {                                  // CONSTANT
                val v = bits.readSigned(bps)
                for (i in 0 until bs) out[i * chn + ch] = v
            }
            type == 1 -> {                                  // VERBATIM
                for (i in 0 until bs) out[i * chn + ch] = bits.readSigned(bps)
            }
            type in 8..12 -> {                              // FIXED，阶数 = type - 8
                val order = type - 8
                for (i in 0 until order) out[i * chn + ch] = bits.readSigned(bps)
                decodeResidual(bs, order, out, ch, chn)
                fixedRestore(order, bs, out, ch, chn)
            }
            type >= 32 -> {                                 // LPC，阶数 = (type & 31) + 1
                val order = (type and 0x1F) + 1
                for (i in 0 until order) out[i * chn + ch] = bits.readSigned(bps)
                val precision = bits.readBits(4) + 1
                if (precision == 16) throw IllegalStateException("LPC 精度非法")
                val shift = bits.readSigned(5)
                val coef = IntArray(order) { bits.readSigned(precision) }
                decodeResidual(bs, order, out, ch, chn)
                lpcRestore(coef, order, shift, bs, out, ch, chn)
            }
            else -> throw IllegalStateException("子帧类型非法 $type")
        }

        if (wasted > 0) for (i in 0 until bs) out[i * chn + ch] = out[i * chn + ch] shl wasted
    }

    private fun fixedRestore(order: Int, bs: Int, out: IntArray, ch: Int, chn: Int) {
        // 32bit 源靠近满量程时，`2 * x` / `3 * x` 在 Int 里会溢出；统一用 Long 累加再饱和回 Int。
        // 16/24bit 路径多出的开销可以忽略（ARM64 上 64 位整数运算与 32 位同速）。
        when (order) {
            0 -> Unit
            1 -> for (i in 1 until bs) {
                val k = i * chn + ch
                out[k] = sat(out[k].toLong() + out[k - chn])
            }
            2 -> for (i in 2 until bs) {
                val k = i * chn + ch
                out[k] = sat(out[k].toLong() + 2L * out[k - chn] - out[k - 2 * chn])
            }
            3 -> for (i in 3 until bs) {
                val k = i * chn + ch
                out[k] = sat(out[k].toLong() + 3L * out[k - chn] - 3L * out[k - 2 * chn] + out[k - 3 * chn])
            }
            4 -> for (i in 4 until bs) {
                val k = i * chn + ch
                out[k] = sat(
                    out[k].toLong() + 4L * out[k - chn] - 6L * out[k - 2 * chn] +
                        4L * out[k - 3 * chn] - out[k - 4 * chn]
                )
            }
            else -> throw IllegalStateException("FIXED 阶数非法")
        }
    }

    /** 饱和到 Int：坏流或 32bit 满量程样本都不会让结果回绕成反相噪声 */
    private fun sat(v: Long): Int = when {
        v > Int.MAX_VALUE -> Int.MAX_VALUE
        v < Int.MIN_VALUE -> Int.MIN_VALUE
        else -> v.toInt()
    }

    /** LPC 还原：预测值用 Long 累加（24bit × 15bit 系数 × 32 阶会溢出 Int） */
    private fun lpcRestore(coef: IntArray, order: Int, shift: Int, bs: Int, out: IntArray, ch: Int, chn: Int) {
        for (i in order until bs) {
            val k = i * chn + ch
            var sum = 0L
            for (j in 0 until order) sum += coef[j].toLong() * out[k - (j + 1) * chn]
            // qlp_shift 是 5bit **有符号**：负数表示左移。
            // 直接 `sum shr shift` 在 Kotlin 里会按 shift & 31 处理，负值变成大正数，结果全错。
            out[k] = sat(out[k].toLong() + if (shift >= 0) sum shr shift else sum shl -shift)
        }
    }

    /** Rice 残差：2bit 方法 + 4bit 分区阶数，逐分区参数（全 1 = 裸位深 escape） */
    private fun decodeResidual(bs: Int, order: Int, out: IntArray, ch: Int, chn: Int) {
        val method = bits.readBits(2)
        if (method > 1) throw IllegalStateException("残差编码非法")
        val paramBits = if (method == 0) 4 else 5
        val escape = if (method == 0) 0x0F else 0x1F
        val partitionOrder = bits.readBits(4)
        val partitions = 1 shl partitionOrder
        val perPartition = bs shr partitionOrder
        if (perPartition shl partitionOrder != bs) throw IllegalStateException("分区不整除")
        // 残差从第 order 个样本开始写：前面的位置是 warmup，被覆盖就会整体前移 order 个样本
        var idx = order
        for (p in 0 until partitions) {
            val n = if (p == 0) perPartition - order else perPartition
            if (n < 0) throw IllegalStateException("分区块小于阶数")
            val param = bits.readBits(paramBits)
            if (param == escape) {
                val raw = bits.readBits(5)
                for (i in 0 until n) out[(idx + i) * chn + ch] = bits.readSigned(raw)
            } else {
                for (i in 0 until n) out[(idx + i) * chn + ch] = readRice(param)
            }
            idx += n
        }
    }

    /** Rice 编码值 → 有符号残差（zigzag） */
    private fun readRice(param: Int): Int {
        // 32bit 源的参数可达 30，`q shl param` 会超出 Int；用 Long 组装后再按位截断
        val q = bits.readUnary().toLong()
        val r = if (param > 0) bits.readBits(param).toLong() else 0L
        val v = (q shl param) or r
        return ((v ushr 1) xor -(v and 1L)).toInt()
    }

    /** 找下一个帧同步：0xFF 后跟 0xF8~0xFB（14bit sync + 保留位 + 阻塞策略） */
    private fun seekSync(): Boolean {
        bits.alignToByte()
        var prev = -1
        while (true) {
            val b = bits.readByte()
            if (b < 0) return false
            if (prev == 0xFF && (b and 0xFC) == 0xF8) {
                // 两个字节退回给解码器：栈式回退，读出顺序仍是 0xFF、b
                bits.pushBack(b)
                bits.pushBack(0xFF)
                return true
            }
            prev = b
        }
    }

    private fun readUInt24(): Int {
        val a = `in`.read()
        val b = `in`.read()
        val c = `in`.read()
        if (a < 0 || b < 0 || c < 0) throw EOFException("元数据长度被截断")
        return (a shl 16) or (b shl 8) or c
    }

    private fun readLongBE(b: ByteArray, off: Int): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (b[off + i].toLong() and 0xFF)
        return v
    }

    private companion object {
        const val TYPE_STREAMINFO = 0
        const val TYPE_SEEKTABLE = 3
    }
}

/**
 * 大端位读取器。
 *
 * 用 Long 做位缓冲（最多一次读 32 位），并在内部维护 64KB 的字节缓冲，
 * 避免对底层流做逐字节 read。支持一字节回退，用于帧同步扫描。
 */
internal class BitReader(private val src: InputStream) {

    private val buf = ByteArray(64 * 1024)
    private var pos = 0
    private var lim = 0
    private var bitBuf = 0L
    private var bitCnt = 0

    /** 帧同步扫描时要把刚读出的字节退回去，用一个小栈更直观 */
    private val back = IntArray(4)
    private var backCnt = 0

    /**
     * 最近一次读失败的异常（null = 正常 EOF）。
     *
     * 这里必须把两种"读不到"分开：流真的读完了（read 返回 -1）和网络断了
     * （超时、连接重置）。以前两者都返回 -1，上层就把断流当成"这首歌播完了"，
     * 预取到的下一首会被无缝接上——用户听到的就是"没播完就切歌"。
     */
    @Volatile
    var error: Throwable? = null
        private set

    private fun fill(): Boolean {
        if (pos < lim) return true
        val n = try {
            src.read(buf, 0, buf.size)
        } catch (t: Throwable) {
            error = t
            -1
        }
        if (n <= 0) return false
        pos = 0
        lim = n
        return true
    }

    fun readBits(n: Int): Int {
        if (n == 0) return 0
        while (bitCnt < n) {
            val b = nextByte()
            if (b < 0) throw EOFException()
            bitBuf = (bitBuf shl 8) or b.toLong()
            bitCnt += 8
        }
        bitCnt -= n
        return ((bitBuf ushr bitCnt) and ((1L shl n) - 1)).toInt()
    }

    fun readSigned(n: Int): Int {
        if (n == 0) return 0
        val v = readBits(n)
        return if (n == 32) v else (v shl (32 - n)) shr (32 - n)
    }

    fun readUnary(): Int {
        var c = 0
        while (true) {
            if (bitCnt == 0) {
                val b = nextByte()
                if (b < 0) throw EOFException()
                bitBuf = b.toLong()
                bitCnt = 8
            }
            bitCnt--
            if ((bitBuf ushr bitCnt) and 1L == 1L) return c
            c++
        }
    }

    fun readUtf8Number(): Long {
        val b0 = readBits(8)
        if (b0 and 0x80 == 0) return b0.toLong()
        val extra: Int
        var v: Long
        when {
            b0 and 0xE0 == 0xC0 -> { extra = 1; v = (b0 and 0x1F).toLong() }
            b0 and 0xF0 == 0xE0 -> { extra = 2; v = (b0 and 0x0F).toLong() }
            b0 and 0xF8 == 0xF0 -> { extra = 3; v = (b0 and 0x07).toLong() }
            b0 and 0xFC == 0xF8 -> { extra = 4; v = (b0 and 0x03).toLong() }
            b0 and 0xFE == 0xFC -> { extra = 5; v = (b0 and 0x01).toLong() }
            b0 == 0xFE -> { extra = 6; v = 0L }
            else -> throw IllegalStateException("UTF8 帧号非法")
        }
        repeat(extra) { v = (v shl 6) or (readBits(8) and 0x3F).toLong() }
        return v
    }

    /** 丢掉不足一字节的尾巴，让下一次读取从字节边界开始 */
    fun alignToByte() {
        val drop = bitCnt % 8
        if (drop > 0) {
            bitCnt -= drop
            bitBuf = bitBuf ushr drop
        }
    }

    fun readByte(): Int {
        alignToByte()
        if (bitCnt >= 8) {
            bitCnt -= 8
            return ((bitBuf ushr bitCnt) and 0xFF).toInt()
        }
        return nextByte()
    }

    fun pushBack(b: Int) {
        if (backCnt < back.size) back[backCnt++] = b and 0xFF
    }

    private fun nextByte(): Int {
        if (backCnt > 0) return back[--backCnt]
        if (!fill()) return -1
        return buf[pos++].toInt() and 0xFF
    }
}

/**
 * FLAC 播放源：连网 + 探测 + seek。
 *
 * seek 优先用 SEEKTABLE 的 (sample, byte offset) 直接 Range 跳到最近锚点，
 * 再从那里逐帧解码到目标（帧内偏移交给 [frameOffset]）。
 * 服务器不支持 Range、或者文件压根没有 SEEKTABLE 时，老老实实从头上顺序解码。
 */
class FlacSource private constructor(
    private val url: String,
    private val headers: Map<String, String>,
    /** 落盘缓存的 key（songId + 音质档）；null 表示这条流不缓存 */
    private val cacheKey: String? = null
) : AutoCloseable {

    private var conn: java.net.HttpURLConnection? = null
    private var stream: InputStream? = null
    private var skipBuf: IntArray? = null
    /** content:// 打开的 ParcelFileDescriptor：必须自己关，关 FileInputStream 不管它 */
    private var pfd: android.os.ParcelFileDescriptor? = null

    lateinit var decoder: FlacDecoder
        private set

    /** 当前帧从第几个样本开始有效：seek 落在帧中间时，前面这些要丢掉 */
    var frameOffset: Int = 0
        private set

    /** seek 时已经把目标帧解出来了，先存着，交给下一次 nextFrame 直接返回 */
    private var primed = -1
    private var primedOffset = 0

    val info: FlacDecoder.StreamInfo get() = decoder.info

    /** 已经解出的样本数，断流重连时用它作为续传位置 */
    val decodedSamples: Long get() = decoder.decodedSamples

    /** 非 null 表示上一帧读失败（网络层），而不是正常播完 */
    val readError: Throwable? get() = decoder.readError

    /**
     * 断流后从指定样本位置重连（Range 续传）。
     *
     * seekToSample 会用 SEEKTABLE 跳到最近锚点再逐帧解码到目标，
     * 所以续传是**样本级精确**的，不会重放也不会漏一段。
     */
    fun reopen(sample: Long): Boolean = try {
        seekToSample(sample.coerceAtLeast(0L))
        true
    } catch (t: Throwable) {
        BugLog.log("flac", "reopen fail: ${t.message}")
        false
    }

    companion object {
        /** 探测并打开；不是 FLAC 或打不开返回 null，调用方回退 MediaCodec */
        fun open(
            url: String,
            headers: Map<String, String>,
            cacheKey: String? = null
        ): FlacSource? {
            val s = FlacSource(url, headers, cacheKey)
            return try {
                s.connect(0L, null)
                s
            } catch (t: Throwable) {
                s.close()
                null
            }
        }
    }

    /** 本地文件路径（null 表示网络流）：下载过的歌直接读盘，不再走 HTTP */
    private val localPath: String? =
        if (url.startsWith("http://", true) || url.startsWith("https://", true)) null
        else url

    private fun connect(offset: Long, preset: FlacDecoder.StreamInfo?) {
        closeStream()
        val lp = localPath
        if (lp != null) {
            connectLocal(lp, offset, preset)
            return
        }
        // 整首已缓存：直接读盘。这条分支同时解决了 seek——本地文件按字节偏移定位，
        // 不再为一次拖动重新走 HTTP Range，也不受服务器不支持 206 的限制。
        val cached = AudioCache.hit(cacheKey)
        if (cached != null) {
            connectLocal(cached.absolutePath, offset, preset)
            return
        }
        val c = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 12_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", com.skeuo.music.api.Http.UA)
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            if (offset > 0) setRequestProperty("Range", "bytes=$offset-")
        }
        c.connect()
        val code = c.responseCode
        if (code !in 200..299) throw IllegalStateException("HTTP $code")
        // 忽略 Range 的服务器会回 200 并从文件头开始，此时按 preset 跳过 fLaC 头会错位
        if (offset > 0 && code != 206) throw IllegalStateException("不支持 Range")
        conn = c
        // 只有从头顺序读才落盘：seek 之后是"中间一段"，拼到 .part 里只会拼出坏文件。
        // 拿不到 Content-Length（分块传输）也不缓存——没有预期长度就判断不了写完没写完。
        val tee = if (offset == 0L && cacheKey != null) {
            AudioCache.tee(cacheKey, c.contentLength.toLong())
        } else {
            null
        }
        val raw: InputStream = try {
            c.inputStream
        } catch (t: Throwable) {
            // tee 已经把 .part 登记成 writing；此处若直接抛，key 永远不再缓存
            try { tee?.close() } catch (x: Throwable) { }
            throw t
        }
        val st: InputStream = if (tee != null) TeeStream(raw, tee) else raw
        stream = st
        decoder = FlacDecoder(st, preset)
        frameOffset = 0
        primed = -1
    }

    /** 本地文件分支：下载下来的歌（content:// 或绝对路径）与缓存命中共用 */
    private fun connectLocal(path: String, offset: Long, preset: FlacDecoder.StreamInfo?) {
        // 下载下来的 FLAC 存在公共音乐库里：Android 10+ 拿到的是 content://，
        // 8/9 是绝对路径。两种都用 FileInputStream + channel.position 做精确 seek，
        // 不能用 InputStream.skip —— 有些 provider 的 skip 只保证"不多于"目标值。
        val ins: java.io.FileInputStream = if (path.startsWith("content:")) {
            val resolver = com.skeuo.music.App.ctx.contentResolver
            // 每次 connect()（seek / 断流重连都会走）都会新开一个 pfd，
            // 不持有并关闭它就一路泄漏到进程 FD 上限（1024），之后所有文件操作全崩
            val fd = resolver.openFileDescriptor(android.net.Uri.parse(path), "r")
                ?: throw java.io.FileNotFoundException(path)
            pfd = fd
            java.io.FileInputStream(fd.fileDescriptor)
        } else {
            val p = if (path.startsWith("file:")) android.net.Uri.parse(path).path ?: path else path
            val f = java.io.File(p)
            if (!f.exists() || f.length() <= 0) throw java.io.FileNotFoundException(p)
            java.io.FileInputStream(f)
        }
        if (offset > 0) {
            try { ins.channel.position(offset) } catch (t: Throwable) { }
        }
        val st = java.io.BufferedInputStream(ins, 64 * 1024)
        stream = st
        decoder = FlacDecoder(st, preset)
        frameOffset = 0
        primed = -1
    }

    /** 读网络的同时把字节抄进缓存文件；close 时由 [AudioCache.Tee] 决定提交还是丢弃 */
    private class TeeStream(
        private val src: InputStream,
        private val tee: AudioCache.Tee
    ) : InputStream() {
        override fun read(): Int {
            val b = src.read()
            if (b >= 0) tee.write(b)
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = src.read(b, off, len)
            if (n > 0) tee.write(b, off, n)
            return n
        }

        override fun available(): Int = try { src.available() } catch (t: Throwable) { 0 }

        override fun close() {
            try { src.close() } finally { try { tee.close() } catch (t: Throwable) { } }
        }
    }

    fun nextFrame(out: IntArray): Int {
        if (primed >= 0) {
            val n = primed
            val buf = skipBuf
            if (buf != null) System.arraycopy(buf, 0, out, 0, n * info.channels)
            frameOffset = primedOffset
            primed = -1
            primedOffset = 0
            return n
        }
        frameOffset = 0
        return decoder.nextFrame(out)
    }

    /** 精确定位到某个样本（每声道） */
    fun seekToSample(target: Long) {
        val preset = info
        var pos = 0L
        val sp = preset.seekTable.lastOrNull { it.sample <= target }
        val ok = try {
            if (sp != null && sp.offset > 0) {
                // SEEKTABLE 的 offset 相对第一帧，文件里要加上元数据长度
                connect(preset.audioStart + sp.offset, preset)
                pos = sp.sample
                true
            } else {
                connect(0L, null)
                true
            }
        } catch (t: Throwable) {
            try { connect(0L, null) } catch (e: Throwable) { throw e }
            false
        }
        if (!ok) pos = 0L

        val need = preset.maxBlockSize * preset.channels
        var buf = skipBuf
        if (buf == null || buf.size < need) {
            buf = IntArray(need)
            skipBuf = buf
        }
        primed = -1
        while (true) {
            val n = decoder.nextFrame(buf)
            if (n < 0) break
            if (pos + n > target) {
                // 这一帧已经解出来了，别再读一次：留着让 nextFrame 直接返回
                primed = n
                primedOffset = (target - pos).toInt().coerceIn(0, n)
                break
            }
            pos += n
        }
        decoder.decodedSamples = target
    }

    /**
     * 读失败 / 解码截断时把这份缓存判死。
     *
     * 不删的话，[reopen] 会重新命中同一个坏文件，三次重试全撞在同一块坏数据上，
     * 用户看到的是"这首永远播不完"。删掉后重连会走网络，至少能自愈一次。
     */
    fun discardCache() {
        val k = cacheKey ?: return
        try {
            if (AudioCache.fileOf(k).delete()) BugLog.log("cache", "discard $k")
        } catch (t: Throwable) {
        }
    }

    private fun closeStream() {
        // 先关流（它也持有同一个 fd），再关 pfd；顺序反了会在某些 ROM 上打到已回收的 fd
        try { stream?.close() } catch (t: Throwable) { }
        try { conn?.disconnect() } catch (t: Throwable) { }
        try { pfd?.close() } catch (t: Throwable) { }
        stream = null
        conn = null
        pfd = null
    }

    override fun close() = closeStream()
}
