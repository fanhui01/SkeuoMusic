package com.skeuo.music.player

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream

/** 位读取器的边界行为：跨字节 unary、readBits 后残留、回退 */
class BitReaderTest {

    private fun reader(vararg b: Int) =
        BitReader(ByteArrayInputStream(ByteArray(b.size) { b[it].toByte() }))

    @Test
    fun unaryAcrossBytes() {
        // 0000_0000 0000_0000 1000_0000 → 前 17 位为 0，第 18 位是 1
        val br = reader(0x00, 0x00, 0x80)
        assertEquals(16, br.readUnary())
        assertEquals(0, br.readBits(7))
    }

    @Test
    fun unaryAfterPartialRead() {
        // 1010_0000 0000_0001
        val br = reader(0xA0, 0x01)
        assertEquals(0b101, br.readBits(3))   // 101
        assertEquals(12, br.readUnary())       // 12 个 0 后跟 1，正好读完整两个字节
    }

    @Test
    fun readBitsSpansThreeBytes() {
        val br = reader(0x12, 0x34, 0x56, 0x78)
        assertEquals(0x1234, br.readBits(16))
        assertEquals(0x5678, br.readBits(16))
    }

    @Test
    fun readSignedKeepsSign() {
        val br = reader(0xFF, 0xFF, 0xFF)
        assertEquals(-1, br.readSigned(24))
    }

    @Test
    fun alignDropsPartialByte() {
        // 读 3 位后对齐，应跳到第二个字节
        val br = reader(0xFF, 0x55)
        assertEquals(0b111, br.readBits(3))
        br.alignToByte()
        assertEquals(0x55, br.readByte())
    }

    @Test
    fun pushBackKeepsOrder() {
        val br = reader(0x00, 0x11, 0x22)
        assertEquals(0x00, br.readByte())
        assertEquals(0x11, br.readByte())
        br.pushBack(0x11)
        assertEquals(0x11, br.readByte())
        assertEquals(0x22, br.readByte())
    }
}
