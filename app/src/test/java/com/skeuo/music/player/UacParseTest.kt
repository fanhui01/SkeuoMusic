package com.skeuo.music.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * UAC 描述符解析。
 *
 * 没有真机也能验证的部分：从配置描述符里找到流式接口、alt setting、
 * 端点包长、UAC1/UAC2 的差别、位深与采样率范围。
 */
class UacParseTest {

    private fun bytes(vararg v: Int): ByteArray = ByteArray(v.size) { v[it].toByte() }

    private fun cat(vararg parts: ByteArray): ByteArray {
        var n = 0
        parts.forEach { n += it.size }
        val out = ByteArray(n)
        var o = 0
        parts.forEach { System.arraycopy(it, 0, out, o, it.size); o += it.size }
        return out
    }

    private fun config(body: ByteArray): ByteArray {
        val h = ByteArray(9)
        h[0] = 9; h[1] = 2
        val total = 9 + body.size
        h[2] = (total and 0xFF).toByte(); h[3] = ((total shr 8) and 0xFF).toByte()
        h[4] = 1; h[5] = 1; h[6] = 0; h[7] = 0x80.toByte(); h[8] = 0x32
        return cat(h, body)
    }

    private fun iface(num: Int, alt: Int, cls: Int, sub: Int, eps: Int) =
        bytes(9, 4, num, alt, eps, cls, sub, 0, 0)

    private fun endpoint(addr: Int, attr: Int, maxPacket: Int, interval: Int = 1) =
        bytes(9, 5, addr, attr, maxPacket and 0xFF, (maxPacket shr 8) and 0xFF, interval, 0, 0)

    @Test
    fun parsesUac1StreamingAlt() {
        val acHeader = bytes(9, 0x24, 1, 0x00, 0x01, 0x1B, 0x00, 0x01, 0x02)
        val asGeneral = bytes(7, 0x24, 1, 1, 0, 1, 0)
        // FORMAT_TYPE_I: 2ch / 3字节 / 24bit / 1 个固定采样率 44100
        val fmt = bytes(11, 0x24, 2, 1, 2, 3, 24, 1, 0x44, 0xAC, 0x00)
        val ep = endpoint(0x01, 0x0D, 270)   // iso async data out

        val raw = config(
            cat(
                iface(0, 0, 1, 1, 0), acHeader,
                iface(2, 0, 1, 2, 0),
                iface(2, 1, 1, 2, 1), asGeneral, fmt, ep
            )
        )
        val p = UsbDac.parse(raw)
        assertNotNull(p)
        assertFalse("UAC1", p!!.uac2)
        assertEquals(1, p.alts.size)
        val a = p.alts[0]
        assertEquals(2, a.num)
        assertEquals(1, a.alt)
        assertEquals(0x01, a.epOut)
        assertEquals(270, a.epMax)
        assertEquals(3, a.subslot)
        assertEquals(24, a.bitRes)
        assertEquals(2, a.channels)
        assertTrue("应识别 44.1k", a.rates.any { 44100 in it })
    }

    @Test
    fun parsesUac2WithClockSource() {
        val acHeader = bytes(9, 0x24, 1, 0x00, 0x02, 0x20, 0x00, 0x00, 0x00)
        val clock = bytes(8, 0x24, 10, 41, 0x01, 0x03, 0x00, 0x00)
        // AS General (UAC2, 16 字节)：**声道数在 offset 10 的 bNrChannels**
        val asGeneral = bytes(16, 0x24, 1, 1, 0, 1, 1, 0, 0, 0, 2, 0, 0, 0, 0, 0)
        // FORMAT_TYPE_I (UAC2 固定 **6** 字节): 4 字节子槽 / 24 有效位，没有声道数字段
        val fmt = bytes(6, 0x24, 2, 1, 4, 24)
        val ep = endpoint(0x01, 0x05, 24)       // iso async data out（HS 每微帧 24 字节）

        val raw = config(
            cat(
                iface(0, 0, 1, 1, 0), acHeader, clock,
                iface(2, 0, 1, 2, 0),
                iface(2, 1, 1, 2, 1), asGeneral, fmt, ep
            )
        )
        val p = UsbDac.parse(raw)
        assertNotNull(p)
        assertTrue("应识别 UAC2", p!!.uac2)
        assertEquals(41, p.clockId)
        assertEquals(1, p.alts.size)
        val a = p.alts[0]
        assertEquals("UAC2 的子槽在 Format Type I 的 offset 4", 4, a.subslot)
        assertEquals("UAC2 的有效位在 offset 5", 24, a.bitRes)
        assertEquals("声道数来自 AS General 的 bNrChannels", 2, a.channels)
        assertEquals(24, a.epMax)
    }

    /**
     * P0 回归：真实 UAC2 声卡的描述符形态。
     *
     * UAC2 的 Format Type I 描述符固定 **6 字节**（bSubslotSize@4 / bBitResolution@5），
     * 没有 bNrChannels；声道数在 AS General（16 字节）的 offset 10。
     * 之前按"7 字节 + 声道数在 offset 4"解析，且要求 `len >= 7`，于是真实设备
     * 的 6 字节描述符被整段跳过 → alts 为空 → parse() 返回 null → 独占永远建不起来、
     * 所有 UAC2 声卡静默回退。
     */
    @Test
    fun parsesRealisticUac2Descriptor() {
        val iad = bytes(8, 0x0B, 0, 2, 1, 2, 0, 0)          // IAD：AC=0 / AS=1
        val acHeader = bytes(9, 0x24, 1, 0x00, 0x02, 0x00, 0x27, 0x00, 0x00)
        val clock = bytes(8, 0x24, 10, 0x29, 0x01, 0x03, 0x00, 0x00)
        val inTerm = bytes(17, 0x24, 2, 0x10, 0x01, 0x01, 0x00, 0x29, 2, 0, 0, 0, 0, 0, 0, 0, 0)
        val outTerm = bytes(12, 0x24, 3, 0x20, 0x01, 0x03, 0x00, 0x10, 0x00, 0, 0, 0)
        val feature = bytes(6, 0x24, 6, 0x30, 0x10, 0x00)

        // AS 接口 1：alt0（零带宽）+ alt1（16bit）+ alt2（24bit packed）
        val asAlt0 = iface(1, 0, 1, 2, 0)
        val gen16 = bytes(16, 0x24, 1, 0x20, 0, 1, 0x01, 0, 0, 0, 2, 0, 0, 0, 0, 0)
        val fmt16 = bytes(6, 0x24, 2, 1, 2, 16)
        val ep16 = endpoint(0x01, 0x0D, 32, 1)          // HS 125µs 微帧：44.1k/16/2 ≈ 23 字节
        val epDesc16 = bytes(8, 0x25, 1, 0, 0, 0, 0, 0) // CS endpoint，解析器应跳过

        val gen24 = bytes(16, 0x24, 1, 0x20, 0, 1, 0x01, 0, 0, 0, 2, 0, 0, 0, 0, 0)
        val fmt24 = bytes(6, 0x24, 2, 1, 3, 24)
        val ep24 = endpoint(0x01, 0x0D, 76, 1)          // 96k/24/2 ≈ 72 字节

        val raw = config(
            cat(
                iad,
                iface(0, 0, 1, 1, 0), acHeader, clock, inTerm, outTerm, feature,
                asAlt0,
                iface(1, 1, 1, 2, 1), gen16, fmt16, ep16, epDesc16,
                iface(1, 2, 1, 2, 1), gen24, fmt24, ep24
            )
        )
        val p = UsbDac.parse(raw)
        assertNotNull("真实形态的 UAC2 描述符必须能解析出流", p)
        assertTrue("应识别 UAC2", p!!.uac2)
        assertEquals("AC 接口号用于 wIndex", 0, p.acNum)
        assertEquals(0x29, p.clockId)
        assertEquals(2, p.alts.size)
        val a1 = p.alts[0]
        assertEquals(1, a1.num)
        assertEquals(1, a1.alt)
        assertEquals(0x01, a1.epOut)
        assertEquals(32, a1.epMax)
        assertEquals(2, a1.subslot)
        assertEquals(16, a1.bitRes)
        assertEquals(2, a1.channels)
        val a2 = p.alts[1]
        assertEquals(2, a2.alt)
        assertEquals(3, a2.subslot)
        assertEquals(24, a2.bitRes)
        assertEquals(76, a2.epMax)
        assertEquals(2, a2.channels)
    }

    /** 全速（FS）端点的 bInterval 单位就是毫秒，不能按 2^(n-1) 展开 */
    @Test
    fun fullSpeedIntervalIsMilliseconds() {
        // FS 等时端点：bInterval = 4 → 每 4ms 一个包（不是 8ms）
        val a = UsbDac.AltInfo(1, 1, 0x01, 200, 4, 2, 16, 2, emptyList())
        assertEquals(4.0, UsbDac.packetMs(a, false), 0.0)
        // HS：bInterval 是指数，2^(4-1) = 8 个 125µs 微帧 = 1ms
        assertEquals(1.0, UsbDac.packetMs(a, true), 0.0)
        // bInterval = 1 时两种速度都是 1 个基准周期（FS 1ms / HS 125µs）
        val b = UsbDac.AltInfo(1, 1, 0x01, 200, 1, 2, 16, 2, emptyList())
        assertEquals(1.0, UsbDac.packetMs(b, false), 0.0)
        assertEquals(0.125, UsbDac.packetMs(b, true), 0.0)
    }

    /**
     * 反馈端点 + wMaxPacketSize 的 high-bandwidth 倍数。
     *
     * bit12:11 = 2 表示每微帧 3 次事务，容量必须按 3 倍算：
     * 只取低 11 位会把 600 字节的端点当成 200 字节，高码率多声道 alt 会被
     * pick() 误判"装不下"而跳过。
     */
    @Test
    fun parsesFeedbackEndpointAndHighBandwidth() {
        val acHeader = bytes(9, 0x24, 1, 0x00, 0x01, 0x1B, 0x00, 0x01, 0x02)
        val asGeneral = bytes(7, 0x24, 1, 1, 0, 1, 0)
        val fmt = bytes(11, 0x24, 2, 1, 2, 3, 24, 1, 0x44, 0xAC, 0x00)
        val raw = config(
            cat(
                iface(0, 0, 1, 1, 0), acHeader,
                iface(2, 0, 1, 2, 0),
                iface(2, 1, 1, 2, 2), asGeneral, fmt,
                endpoint(0x01, 0x0D, (2 shl 11) or 200),   // iso async OUT，200 × 3 事务
                endpoint(0x82, 0x11, 3)                    // iso IN，usage=feedback，3 字节
            )
        )
        val p = UsbDac.parse(raw)
        assertNotNull(p)
        assertEquals(1, p!!.alts.size)
        val a = p.alts[0]
        assertEquals("high-bandwidth 要按事务数放大", 600, a.epMax)
        assertEquals(0x82, a.fbEp)
        assertEquals(3, a.fbBytes)
    }

    @Test
    fun noStreamingEndpointYieldsNull() {
        val acHeader = bytes(9, 0x24, 1, 0x00, 0x01, 0x1B, 0x00, 0x01, 0x02)
        val raw = config(cat(iface(0, 0, 1, 1, 0), acHeader, iface(2, 0, 1, 2, 0)))
        assertNull("只有 alt0、没有端点时不应产出可用流", UsbDac.parse(raw))
    }

    /**
     * 劣质/半损坏的 USB DAC 会返回截断描述符。
     * 解析器必须安全返回 null，绝不能抛 ArrayIndexOutOfBounds（否则整条 USB 直出链路崩掉）。
     */
    @Test
    fun malformedDescriptorsAreRejectedSafely() {
        assertNull(UsbDac.parse(ByteArray(0)))
        assertNull(UsbDac.parse(bytes(2, 4)))                    // 配置描述符只剩 2 字节
        assertNull(UsbDac.parse(bytes(3, 5, 1)))                  // 端点描述符截断
        assertNull(UsbDac.parse(bytes(2, 0x24)))                  // CS 描述符没有子类型
        assertNull(UsbDac.parse(bytes(9, 4, 0, 0, 0)))            // 长度够但内容不足
        // 逐字节截断完整描述符：任意长度都不应该抛异常
        val acHeader = bytes(9, 0x24, 1, 0x00, 0x01, 0x1B, 0x00, 0x01, 0x02)
        val asGeneral = bytes(7, 0x24, 1, 1, 0, 1, 0)
        val fmt = bytes(11, 0x24, 2, 1, 2, 3, 24, 1, 0x44, 0xAC, 0x00)
        val full = config(
            cat(iface(0, 0, 1, 1, 0), acHeader, iface(2, 0, 1, 2, 0),
                iface(2, 1, 1, 2, 1), asGeneral, fmt, endpoint(0x01, 0x0D, 270))
        )
        for (n in 0 until full.size) {
            UsbDac.parse(full.copyOf(n))   // 只要求不崩
        }
    }

    @Test
    fun uac2FeedbackUsesFourBytes() {
        val acHeader = bytes(9, 0x24, 1, 0x00, 0x02, 0x20, 0x00, 0x00, 0x00)
        val clock = bytes(8, 0x24, 10, 41, 0x01, 0x03, 0x00, 0x00)
        val asGeneral = bytes(16, 0x24, 1, 1, 0, 1, 1, 0, 0, 0, 2, 0, 0, 0, 0, 0)
        val fmt = bytes(6, 0x24, 2, 1, 3, 24)
        val ep = endpoint(0x01, 0x05, 36)
        // isochronous feedback endpoint: IN + usage=1，UAC2 固定 4 字节 16.16
        val fb = bytes(7, 5, 0x81, 0x11, 4, 0, 1)
        val raw = config(
            cat(
                iface(0, 0, 1, 1, 0), acHeader, clock,
                iface(2, 0, 1, 2, 0),
                iface(2, 1, 1, 2, 1), asGeneral, fmt, ep, fb
            )
        )
        val p = UsbDac.parse(raw)
        assertNotNull(p)
        val a = p!!.alts[0]
        assertEquals(0x81, a.fbEp)
        assertEquals("UAC2 feedback 必须是 4 字节，不能按描述符低 11 位猜", 4, a.fbBytes)
    }

    @Test
    fun uac2WithoutAsGeneralIsRejected() {
        val acHeader = bytes(9, 0x24, 1, 0x00, 0x02, 0x20, 0x00, 0x00, 0x00)
        val clock = bytes(8, 0x24, 10, 41, 0x01, 0x03, 0x00, 0x00)
        val fmt = bytes(6, 0x24, 2, 1, 3, 24)
        val ep = endpoint(0x01, 0x05, 36)
        val raw = config(
            cat(
                iface(0, 0, 1, 1, 0), acHeader, clock,
                iface(2, 0, 1, 2, 0),
                // 故意不写 AS General：没有 bNrChannels 就不能默认 2 声道
                iface(2, 1, 1, 2, 1), fmt, ep
            )
        )
        assertNull("缺 bNrChannels 的 alt 必须丢弃，不能猜 2 声道", UsbDac.parse(raw))
    }

    @Test
    fun clockWritableNeedsBothControlBits() {
        val acHeader = bytes(9, 0x24, 1, 0x00, 0x02, 0x20, 0x00, 0x00, 0x00)
        val asGeneral = bytes(16, 0x24, 1, 1, 0, 1, 1, 0, 0, 0, 2, 0, 0, 0, 0, 0)
        val fmt = bytes(6, 0x24, 2, 1, 3, 24)
        val ep = endpoint(0x01, 0x05, 36)

        fun parseWith(controls: Int): UsbDac.Parsed? {
            val clock = bytes(8, 0x24, 10, 41, 0x01, controls, 0x00, 0x00)
            return UsbDac.parse(config(
                cat(
                    iface(0, 0, 1, 1, 0), acHeader, clock,
                    iface(2, 0, 1, 2, 0),
                    iface(2, 1, 1, 2, 1), asGeneral, fmt, ep
                )
            ))
        }

        assertFalse("01 = 只读", parseWith(0x01)!!.clockWritable)
        assertTrue("11 = 读写", parseWith(0x03)!!.clockWritable)
    }
}
