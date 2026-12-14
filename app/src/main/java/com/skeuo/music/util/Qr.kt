package com.skeuo.music.util

/**
 * 极简 QR 码编码器（ISO/IEC 18004）。
 * 只实现字节模式 + L/M 两级纠错 + 1~10 版本，够用即可：
 * 登录二维码内容约 60 字节，版本 4-M 即可容纳。
 * 相比引入 zxing（约 200KB dex），这份实现几乎不占体积。
 * 不依赖任何 Android API，可直接在 JVM 上单元测试。
 */
object Qr {

    enum class Level(val fmt: Int) { L(1), M(0) }

    class Matrix(val size: Int) {
        val bits = BooleanArray(size * size)
        operator fun get(x: Int, y: Int): Boolean = bits[y * size + x]
        operator fun set(x: Int, y: Int, v: Boolean) { bits[y * size + x] = v }
    }

    /** 版本 -> [总码字, 每块纠错码字, 第1组块数, 第1组数据码字, 第2组块数, 第2组数据码字] */
    private val L_SPECS = arrayOf(
        intArrayOf(26, 7, 1, 19, 0, 0),
        intArrayOf(44, 10, 1, 34, 0, 0),
        intArrayOf(70, 15, 1, 55, 0, 0),
        intArrayOf(100, 20, 1, 80, 0, 0),
        intArrayOf(134, 26, 1, 108, 0, 0),
        intArrayOf(172, 18, 2, 68, 0, 0),
        intArrayOf(196, 20, 2, 78, 0, 0),
        intArrayOf(242, 24, 2, 97, 0, 0),
        intArrayOf(292, 30, 2, 116, 0, 0),
        intArrayOf(346, 18, 2, 68, 2, 69)
    )
    private val M_SPECS = arrayOf(
        intArrayOf(26, 10, 1, 16, 0, 0),
        intArrayOf(44, 16, 1, 28, 0, 0),
        intArrayOf(70, 26, 1, 44, 0, 0),
        intArrayOf(100, 18, 2, 32, 0, 0),
        intArrayOf(134, 24, 2, 43, 0, 0),
        intArrayOf(172, 16, 4, 27, 0, 0),
        intArrayOf(196, 18, 4, 31, 0, 0),
        intArrayOf(242, 22, 2, 38, 2, 39),
        intArrayOf(292, 22, 3, 36, 2, 37),
        intArrayOf(346, 26, 4, 43, 1, 44)
    )
    private val ALIGN_MID = intArrayOf(22, 24, 26, 28)  // 版本 7~10 的中间校正点

    fun encode(text: String, level: Level = Level.M): Matrix {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val version = pickVersion(bytes.size, level)
        val spec = if (level == Level.L) L_SPECS[version - 1] else M_SPECS[version - 1]
        val dataTotal = spec[2] * spec[3] + spec[4] * spec[5]
        val countBits = if (version < 10) 8 else 16

        // ---- 1. 位流：模式指示 + 长度 + 数据 + 结束符 + 补齐 ----
        val bb = BitBuffer()
        bb.append(4, 4)
        bb.append(bytes.size, countBits)
        for (b in bytes) bb.append(b.toInt() and 0xFF, 8)
        val maxBits = dataTotal * 8
        val term = if (maxBits - bb.length < 4) maxBits - bb.length else 4
        bb.append(0, term)
        while (bb.length % 8 != 0) bb.append(0, 1)
        var ec = true
        while (bb.length < maxBits) {
            bb.append(if (ec) 0xEC else 0x11, 8)
            ec = !ec
        }
        val codewords = bb.toBytes()

        // ---- 2. 分组 + Reed-Solomon ----
        val blocks1 = spec[2]
        val blocks2 = spec[4]
        val data1 = spec[3]
        val data2 = spec[5]
        val eccLen = spec[1]
        val blockCount = blocks1 + blocks2
        val dataBlocks = Array(blockCount) { i ->
            val len = if (i < blocks1) data1 else data2
            val off = if (i < blocks1) i * data1 else blocks1 * data1 + (i - blocks1) * data2
            codewords.copyOfRange(off, off + len)
        }
        val divisor = rsDivisor(eccLen)
        val eccBlocks = Array(blockCount) { rsRemainder(dataBlocks[it], divisor) }

        val finalWords = ArrayList<Int>(spec[0])
        var maxData = kotlin.math.max(data1, data2)
        if (data2 > maxData) maxData = data2
        for (i in 0 until maxData) for (b in 0 until blockCount) if (i < dataBlocks[b].size) finalWords.add(dataBlocks[b][i].toInt() and 0xFF)
        for (i in 0 until eccLen) for (b in 0 until blockCount) finalWords.add(eccBlocks[b][i].toInt() and 0xFF)

        val bitStream = BitBuffer()
        for (w in finalWords) bitStream.append(w, 8)
        val data = bitStream.toBytes()
        // 版本 2~6 尾部多余的模块位保持留白（等价于填 0），不计入数据位长度
        val dataBitsCount = finalWords.size * 8

        // ---- 3. 矩阵布局 ----
        val size = version * 4 + 17
        val modules = BooleanArray(size * size)
        val fn = BooleanArray(size * size)
        render(size, version, level, modules, fn, data, dataBitsCount)
        return Matrix(size).apply { for (i in modules.indices) bits[i] = modules[i] }
    }

    private fun pickVersion(len: Int, level: Level): Int {
        val specs = if (level == Level.L) L_SPECS else M_SPECS
        for (i in specs.indices) {
            val s = specs[i]
            val data = s[2] * s[3] + s[4] * s[5]
            val countBits = if (i + 1 < 10) 8 else 16
            if (4 + countBits + len * 8 <= data * 8) return i + 1
        }
        throw IllegalArgumentException("内容过长: $len")
    }

    private fun render(
        size: Int, version: Int, level: Level,
        modules: BooleanArray, fn: BooleanArray, data: ByteArray, dataBits: Int
    ) {
        fun set(x: Int, y: Int, dark: Boolean, isFn: Boolean) {
            if (x < 0 || y < 0 || x >= size || y >= size) return
            modules[y * size + x] = dark
            fn[y * size + x] = isFn
        }
        fun setFn(x: Int, y: Int, dark: Boolean) = set(x, y, dark, true)
        fun darkAt(x: Int, y: Int) = modules[y * size + x]

        // 定位/分隔符
        fun finder(cx: Int, cy: Int) {
            for (dy in -4..4) for (dx in -4..4) {
                val dist = kotlin.math.max(kotlin.math.abs(dx), kotlin.math.abs(dy))
                setFn(cx + dx, cy + dy, dist != 2 && dist != 4)
            }
        }
        // 时序
        for (i in 0 until size) { setFn(6, i, i % 2 == 0); setFn(i, 6, i % 2 == 0) }
        finder(3, 3)
        finder(size - 4, 3)
        finder(3, size - 4)

        // 校正图形
        if (version >= 2) {
            val centers = centersFor(version)
            for (i in centers.indices) for (j in centers.indices) {
                val skip = (i == 0 && j == 0) || (i == 0 && j == centers.lastIndex) || (i == centers.lastIndex && j == 0)
                if (skip) continue
                for (dy in -2..2) for (dx in -2..2)
                    setFn(centers[i] + dx, centers[j] + dy, kotlin.math.max(kotlin.math.abs(dx), kotlin.math.abs(dy)) != 1)
            }
        }

        fun formatBits(mask: Int) {
            val bits = (((level.fmt shl 3) or mask).let { d ->
                var rem = d
                repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
                ((d shl 10) or (rem and 0x3FF)) xor 0x5412
            })
            for (i in 0..5) setFn(8, i, bit(bits, i))
            setFn(8, 7, bit(bits, 6))
            setFn(8, 8, bit(bits, 7))
            setFn(7, 8, bit(bits, 8))
            for (i in 9 until 15) setFn(14 - i, 8, bit(bits, i))
            for (i in 0 until 8) setFn(size - 1 - i, 8, bit(bits, i))
            for (i in 8 until 15) setFn(8, size - 15 + i, bit(bits, i))
            setFn(8, size - 8, true)
        }

        if (version >= 7) {
            var rem = version
            repeat(12) { rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25) }
            val vbits = (version shl 12) or (rem and 0xFFF)
            for (i in 0 until 18) {
                val b = bit(vbits, i)
                val a = size - 11 + i % 3
                val c = i / 3
                setFn(a, c, b)
                setFn(c, a, b)
            }
        }

        formatBits(0)

        // 数据填充
        var i = 0
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (vert in 0 until size) {
                for (j in 0..1) {
                    val x = right - j
                    val upward = ((right + 1) and 2) == 0
                    val y = if (upward) size - 1 - vert else vert
                    if (!fn[y * size + x] && i < dataBits) {
                        set(x, y, bit(data[i ushr 3].toInt() and 0xFF, 7 - (i and 7)), false)
                        i++
                    }
                }
            }
            right -= 2
        }
        if (i < dataBits) {
            throw IllegalStateException("debug: 可用模块不足 placed=$i need=$dataBits version=$version size=$size")
        }

        fun applyMask(mask: Int) {
            for (y in 0 until size) for (x in 0 until size) {
                if (fn[y * size + x]) continue
                val invert = when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> (x / 3 + y / 2) % 2 == 0
                    5 -> x * y % 2 + x * y % 3 == 0
                    6 -> (x * y % 2 + x * y % 3) % 2 == 0
                    else -> ((x + y) % 2 + x * y % 3) % 2 == 0
                }
                if (invert) modules[y * size + x] = !modules[y * size + x]
            }
        }

        fun penalty(): Int {
            var total = 0
            // 相邻同色
            for (y in 0 until size) {
                var run = 0
                var color = false
                val hist = IntArray(7)
                fun addHist(len: Int, isFirst: Boolean) {
                    var l = len
                    if (hist[0] == 0) l += size
                    for (k in 6 downTo 1) hist[k] = hist[k - 1]
                    hist[0] = l
                }
                for (x in 0 until size) {
                    val cur = modules[y * size + x]
                    if (cur == color) {
                        run++
                        if (run == 5) total += 3 else if (run > 5) total++
                    } else {
                        addHist(run, false)
                        if (!color) total += countPatterns(hist) * 40
                        color = cur
                        run = 1
                    }
                }
                if (color) { addHist(run, false); run = 0 }
                addHist(run + size, false)
                total += countPatterns(hist) * 40
            }
            for (x in 0 until size) {
                var run = 0
                var color = false
                val hist = IntArray(7)
                fun addHist(len: Int) {
                    var l = len
                    if (hist[0] == 0) l += size
                    for (k in 6 downTo 1) hist[k] = hist[k - 1]
                    hist[0] = l
                }
                for (y in 0 until size) {
                    val cur = modules[y * size + x]
                    if (cur == color) {
                        run++
                        if (run == 5) total += 3 else if (run > 5) total++
                    } else {
                        addHist(run)
                        if (!color) total += countPatterns(hist) * 40
                        color = cur
                        run = 1
                    }
                }
                if (color) { addHist(run); run = 0 }
                addHist(run + size)
                total += countPatterns(hist) * 40
            }
            // 2x2 同色块
            for (y in 0 until size - 1) for (x in 0 until size - 1) {
                val c = modules[y * size + x]
                if (c == modules[y * size + x + 1] && c == modules[(y + 1) * size + x] && c == modules[(y + 1) * size + x + 1]) total += 3
            }
            // 黑白比例
            var dark = 0
            for (m in modules) if (m) dark++
            val cell = size * size
            val k = (kotlin.math.abs(dark * 20 - cell * 10) + cell - 1) / cell - 1
            total += k * 10
            return total
        }

        var best = 0
        var bestScore = Int.MAX_VALUE
        for (m in 0 until 8) {
            formatBits(m)
            applyMask(m)
            val sc = penalty()
            if (sc < bestScore) { bestScore = sc; best = m }
            applyMask(m)
        }
        applyMask(best)
        formatBits(best)
    }

    private fun countPatterns(h: IntArray): Int {
        val n = h[1]
        val core = n > 0 && h[2] == n && h[3] == n * 3 && h[4] == n && h[5] == n
        return (if (core && h[0] >= n * 4 && h[6] >= n) 1 else 0) +
            (if (core && h[6] >= n * 4 && h[0] >= n) 1 else 0)
    }

    private fun centersFor(version: Int): IntArray {
        if (version < 2) return IntArray(0)
        val far = version * 4 + 10
        return if (version <= 6) intArrayOf(6, far) else {
            // 版本 7~10 的中间校正点（写死，避免查表下标出错）
            val mid = ALIGN_MID[version - 7]
            intArrayOf(6, mid, far)
        }
    }

    private fun bit(v: Int, i: Int): Boolean = ((v ushr i) and 1) != 0

    /* ---------- GF(256) 运算 ---------- */

    private fun multiply(x: Int, y: Int): Int {
        var z = 0
        for (i in 7 downTo 0) {
            z = (z shl 1) xor ((z ushr 7) * 0x11D)
            z = z xor ((y ushr i) and 1) * x
        }
        return z
    }

    private fun rsDivisor(degree: Int): IntArray {
        val res = IntArray(degree)
        res[degree - 1] = 1
        var root = 1
        for (i in 0 until degree) {
            for (j in res.indices) {
                res[j] = multiply(res[j], root)
                if (j + 1 < res.size) res[j] = res[j] xor res[j + 1]
            }
            root = multiply(root, 2)
        }
        return res
    }

    private fun rsRemainder(data: ByteArray, divisor: IntArray): IntArray {
        val res = IntArray(divisor.size)
        for (b in data) {
            val factor = (b.toInt() xor res[0]) and 0xFF
            for (i in 0 until res.size - 1) res[i] = res[i + 1]
            res[res.size - 1] = 0
            for (i in res.indices) res[i] = res[i] xor multiply(divisor[i], factor)
        }
        return res
    }

    private class BitBuffer {
        private val out = ArrayList<Int>()
        var length: Int = 0
            private set

        fun append(value: Int, bits: Int) {
            for (i in bits - 1 downTo 0) {
                out.add((value ushr i) and 1)
                length++
            }
        }

        fun toBytes(): ByteArray {
            require(length % 8 == 0) { "位流未对齐" }
            val res = ByteArray(length / 8)
            for (i in res.indices) {
                var b = 0
                for (j in 0 until 8) b = (b shl 1) or out[i * 8 + j]
                res[i] = b.toByte()
            }
            return res
        }
    }
}
