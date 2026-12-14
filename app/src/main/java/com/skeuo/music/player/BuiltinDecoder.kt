package com.skeuo.music.player

/**
 * 内置解码器（JNI）：系统解码器解不了时兜底。
 *
 * 只做一件事——把压缩音频解成 **float PCM**，采样率/声道/位深由调用方读取后
 * 交给 PcmEngine 的现有输出通道（USB 独占 / AAudio / AudioTrack）。绝不自己碰输出。
 *
 * 两种打开方式（底层实现不同，不要混用）：
 *  - [openFile] + [decodeStream]：整文件流式。mp3 / wav / ogg-vorbis 自己会 demux。
 *  - [openAlac] + [decodeAlacFrame]：逐帧。ALAC 封在 MP4 里，demux 交给系统
 *    MediaExtractor，这里只按 Apple ALACDecoder 的契约逐帧解。
 */
object BuiltinDecoder {

    /**
     * 内置解码失败信息统一前缀。
     *
     * Player 的 onFail 据此判断"这是内置解码器自己解不了"，从而**不再回退
     * MediaPlayer**——对 ALAC 这类流，系统 MediaPlayer 同样报 -38，回退只会
     * 重演一遍失败链（Released state → -38 → fallback → …），徒增等待。
     */
    const val FAIL_TAG = "内置解码失败:"

    private var loaded = false

    val available: Boolean get() = loaded

    init {
        loaded = try {
            System.loadLibrary("skeuoaa") // 与 AaOut 同一个 so
            true
        } catch (t: Throwable) {
            // 不在 catch 里调 android.util.Log：Robolectric 无 native 时 loadLibrary
            // 必失败，若这里再抛，整个 object 初始化都会挂（纯 JVM 单测也依赖本对象）
            false
        }
    }

    /** 整文件种类：0=mp3 1=vorbis 2=wav */
    const val KIND_MP3 = 0
    const val KIND_VORBIS = 1
    const val KIND_WAV = 2

    /** 从文件描述符打开整文件流（调用方负责 dup/关闭；native 内部 fdopen 一份） */
    external fun openFile(fd: Int, kind: Int): Long

    /** 用 ALAC magic cookie（csd-0）创建逐帧解码器 */
    external fun openAlac(cookie: ByteArray): Long

    external fun sampleRate(h: Long): Int
    external fun channels(h: Long): Int
    /** 位深（ALAC 从 cookie 读；有损固定 16） */
    external fun bitsPerSample(h: Long): Int
    /** 总采样帧数，未知返回 -1 */
    external fun totalSamples(h: Long): Long

    /** 流式解码：写入交错 float PCM 到 out，返回写入的"帧"数；-1=结束，-2=错误 */
    external fun decodeStream(h: Long, out: FloatArray): Int

    /** ALAC 逐帧解码：frame 是去掉 4 字节长度前缀后的裸 ALAC 帧 */
    external fun decodeAlacFrame(h: Long, frame: ByteArray, len: Int, out: FloatArray): Int

    external fun close(h: Long)

    /**
     * mime 是否启用内置解码兜底。
     *
     * 当前只启用 ALAC：它是 m4a 无损的真实痛点，且绝大多数 Android 机型没有
     * 系统解码器。MP3/Vorbis/WAV 的系统解码覆盖率极高，沿用成熟的系统路径更稳，
     * 内置实现虽已编译进 so，但不在启用名单里，避免让无法真机验证的路径影响正常播放。
     */
    fun supportsMime(mime: String?): Boolean {
        if (mime.isNullOrEmpty()) return false
        return mime.lowercase().contains("alac")
    }
}
