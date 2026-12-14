package com.skeuo.music.player

import android.util.Log

/**
 * AAudio 独占输出的 JNI 封装。
 *
 * 用 [open] 以 SHARING_MODE_EXCLUSIVE + 原生采样率打开一条 MMAP 独占流：
 * 这条流不经过 AudioFlinger 的混音器，因此不会被重采样（SRC），
 * 也把该输出设备从系统混音里"占住"——设备端其它 App 的媒体会因此被路由到别处（通常是外放）。
 *
 * 若设备/HAL 不支持独占，[open] 返回 0（或回读 sharing 为共享），上层会回退到 AudioTrack。
 */
object AaOut {

    private var loaded = false

    val available: Boolean get() = loaded

    init {
        loaded = try {
            System.loadLibrary("skeuoaa")
            true
        } catch (t: Throwable) {
            Log.w("SkeuoAa", "loadLibrary failed: ${t.message}")
            false
        }
    }

    /** 返回句柄（0 = 失败）；[bufferFrames] 为 0 时由系统决定 */
    external fun open(deviceId: Int, rate: Int, channels: Int, isFloat: Boolean, bufferFrames: Int): Long

    external fun sampleRate(h: Long): Int
    external fun channels(h: Long): Int
    external fun isFloat(h: Long): Int

    /** 0 = 独占成功，1 = 只拿到共享，-1 = 无效 */
    external fun sharing(h: Long): Int

    /** 实际落到的输出设备 id（用于校验有没有被路由到别的设备） */
    external fun deviceId(h: Long): Int

    /** 实际性能模式（12 = LOW_LATENCY，11 = POWER_SAVING，10 = NONE） */
    external fun performanceMode(h: Long): Int

    external fun start(h: Long): Int
    external fun pause(h: Long): Int
    external fun flush(h: Long): Int

    /** 阻塞写入，返回实际写入字节数（<0 为错误） */
    external fun write(h: Long, data: ByteArray, off: Int, size: Int): Int

    external fun framesRead(h: Long): Long
    external fun close(h: Long)
}
