package com.skeuo.music.player

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.util.Log
import com.skeuo.music.util.BugLog
import java.io.File
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.math.ceil

/**
 * USB Audio Class 直出（自带 UAC 驱动的最小实现）。
 *
 * 思路：
 *  1. 解析配置描述符里的 UAC1 / UAC2 音频流接口，挑出支持当前采样率与位深的 alt setting；
 *  2. `claimInterface(force = true)` 把内核的 snd-usb-audio 从接口上解绑，
 *     再 `setInterface(alt)` 打开流式接口 —— 这一步成功，其它 App 就再也拿不到这块声卡；
 *  3. 用 class-specific control transfer 设置采样率（UAC1 走 endpoint，UAC2 走 clock source）；
 *  4. 把 usbfs 的 fd 交给原生层，用 isochronous URB 直接推 PCM。
 *
 * 任何一步失败都返回 null，由上层回退到 AAudio / AudioTrack，不会没声音。
 */
object UsbDac {

    private const val TAG = "SkeuoUsb"
    private val lock = Any()

    init {
        // nativeOpen/nativeSpeed 和 AaOut 在同一个库里。以前只有 AaOut 的 init
        // 加载它，冷启动第一首会先调 UsbDac 的 native 方法 → UnsatisfiedLinkError，
        // 静默回退 AAudio。loadLibrary 幂等，谁先用到谁加载。
        runCatching { System.loadLibrary("skeuoaa") }
    }

    interface Sink {
        val channels: Int

        /** 目标 PCM 编码：[PcmFormat.ENC_16] / [PcmFormat.ENC_24] / [PcmFormat.ENC_32] */
        val enc: Int
        val framesPlayed: Long

        /** 原生层运行时计数（帧数 / 校准 / 欠载），排障日志用 */
        val stats: String

        /** 会话还活着（原生层没报致命错误）。判断"DAC 还在不在"要用它，别只看对象非空 */
        val alive: Boolean

        /** 设备名，日志与 UI 用 */
        val deviceName: String

        fun start()
        fun write(data: ByteArray, off: Int, size: Int): Int
        fun pause()
        fun resume()
        fun flush()

        /**
         * 让阻塞中的 write 立刻返回（不释放句柄）。
         * close() 内部会先 abort 再拿写锁，避免主线程被一次最长 200ms 的写入拖住。
         */
        fun abort()
        fun close()
    }

    internal class AltInfo(
        val num: Int,
        val alt: Int,
        val epOut: Int,
        /** 端点每包容量（已按 wMaxPacketSize 的 bit12:11 乘上 high-bandwidth 倍数） */
        val epMax: Int,
        val interval: Int,
        val subslot: Int,
        val bitRes: Int,
        val channels: Int,
        val rates: List<IntRange>,
        /** 反馈端点地址（0 = 设备是 synchronous/adaptive，不需要反馈） */
        val fbEp: Int = 0,
        /** 反馈端点包长：3（UAC1 10.14）或 4（UAC2 16.16） */
        val fbBytes: Int = 0
    )

    internal class Parsed(
        val uac2: Boolean,
        val clockId: Int,
        val acNum: Int,
        val alts: List<AltInfo>,
        /** UAC2 的 clock selector（0 = 没有）。真正生效的时钟源由它选，不一定等于 clockId */
        val clockSel: Int = 0,
        /** clock source 的 bmControls bit0：1 表示采样率可写 */
        val clockWritable: Boolean = true
    )

    private class Session(
        private val conn: UsbDeviceConnection,
        private val dev: UsbDevice,
        private val asIface: UsbInterface,
        private val alt0: UsbInterface?,
        private val acIface: UsbInterface?,
        private val handle: Long,
        override val channels: Int,
        override val enc: Int
    ) : Sink {

        @Volatile private var closed = false
        // 读写锁：写线程拿着读锁做最长 200ms 的 nativeWrite，主线程读进度只需并发的
        // 读锁，不再排在整段写后面；关闭拿写锁，保证 native 句柄不会在调用中被 free。
        private val life = ReentrantReadWriteLock()
        // 句柄生命周期的互斥：abort() 不能拿 life（否则打不断正在写的线程），
        // 但它和"free 句柄"必须互斥，否则并发 close 时可能对已释放的指针发 ioctl。
        private val ctl = Any()

        override val deviceName: String
            get() = try { dev.deviceName } catch (t: Throwable) { "" }

        /**
         * 会话是否还活着。
         *
         * 只看 `active != null` 是不够的：拔线之后 worker 会因为 ioctl 失败退出，
         * 但 Session 对象还在，`isActive` 会一直为真，导致上层把"设备已经没了"当成"还在独占"。
         */
        override val alive: Boolean
            get() = life.read {
                if (closed) false
                else try { nativeHealthy(handle) != 0 } catch (t: Throwable) { false }
            }

        override val framesPlayed: Long
            get() = life.read {
                if (closed) 0L else try { nativeFramesPlayed(handle) } catch (t: Throwable) { 0L }
            }

        override val stats: String
            get() = life.read {
                try { if (closed) "usb=closed" else nativeStats(handle) } catch (t: Throwable) { "usb=err" }
            }

        override fun start() {
            life.read { if (!closed) nativeStart(handle) }
        }

        override fun write(data: ByteArray, off: Int, size: Int): Int = life.read {
            if (closed) -1 else try { nativeWrite(handle, data, off, size) } catch (t: Throwable) { -1 }
        }

        override fun pause() {
            life.read { if (!closed) nativePause(handle, true) }
        }

        override fun resume() {
            life.read { if (!closed) nativePause(handle, false) }
        }

        override fun flush() {
            life.read { if (!closed) nativeFlush(handle) }
        }

        /**
         * 让正在阻塞的 write 立刻返回。
         *
         * 不拿 life 锁：目的就是打断持锁的那次 write。只置标志，不碰句柄。
         * 但要拿 ctl：可能同时有另一个线程正在 close() 里 free 这个句柄。
         */
        override fun abort() {
            synchronized(ctl) {
                if (closed) return
                try { nativeAbort(handle) } catch (t: Throwable) { }
            }
        }

        /**
         * 关闭会话。
         *
         * 必须串行化：旧通道的解码线程在 finally 里关一次，新通道 open() 里的
         * closeQuietly() 也可能再关一次；两个线程同时进来会把 native 句柄 free 两遍。
         */
        override fun close() {
            // 先打断阻塞中的写，否则下面拿写锁要白等一次 200ms 的超时
            abort()
            val first = life.write {
                if (closed) return@write false
                synchronized(ctl) {
                    if (closed) return@synchronized false
                    closed = true
                    try { nativeClose(handle) } catch (t: Throwable) { }
                    try { asIface.let { conn.setInterface(alt0 ?: it) } } catch (t: Throwable) { }
                    try { conn.releaseInterface(asIface) } catch (t: Throwable) { }
                    acIface?.let { try { conn.releaseInterface(it) } catch (t: Throwable) { } }
                    // force claim 把内核驱动解绑了，release 并不会自动绑回去。
                    // 必须通过 USBDEVFS_IOCTL 带 ifno 调 CONNECT；直接
                    // ioctl(fd, USBDEVFS_CONNECT, 0) 在 usbfs 顶层没有 handler，返回 ENOTTY。
                    try { nativeReconnect(conn.fileDescriptor, asIface.id) } catch (t: Throwable) { }
                    acIface?.let {
                        try { nativeReconnect(conn.fileDescriptor, it.id) } catch (t: Throwable) { }
                    }
                    try { conn.close() } catch (t: Throwable) { }
                    true
                }
            }
            if (!first) return
            if (active === this) active = null
            closedAt = android.os.SystemClock.elapsedRealtime()
            Log.i(TAG, "session closed (${dev.deviceName})")
        }
    }

    /** 已打开的会话（全局只有一个） */
    @Volatile
    private var active: Session? = null

    /** 最近一次**正常关闭**独占的时刻（elapsedRealtime） */
    @Volatile
    private var closedAt = 0L

    /** 有独占会话，且它还活着（拔线后 worker 已退出时返回 false） */
    val isActive: Boolean get() = active?.alive == true

    /**
     * 刚关掉独占的短暂窗口。
     *
     * 切歌 / 重建输出时会先 release 旧会话再 open 新的，中间有几百毫秒的空窗；
     * 而 AudioFlinger 正是在这段时间发现"USB 输出没了"（我们 force claim 摘的），
     * 会发 ACTION_AUDIO_BECOMING_NOISY。若此时只认 [isActive]，这条广播会被
     * 当成"用户拔了耳机"→ 直接暂停播放。
     */
    fun recentlyActive(ms: Long = 3000L): Boolean {
        val t = closedAt
        return t != 0L && android.os.SystemClock.elapsedRealtime() - t < ms
    }

    /* ---------------- 对外接口 ---------------- */

    /**
     * 尝试建立 UAC 直出。[rate] 为源采样率，[channels] 为源声道数。
     * 设备只提供更多声道时按设备的声道数输出，超出的源声道由 PcmFormat 补静音。
     * 返回 null 表示此设备/此格式不可用，调用方应回退。
     */
    fun open(ctx: Context, rate: Int, channels: Int, preferHigh: Boolean): Sink? {
        synchronized(lock) {
            closeQuietly()
            BugLog.log("usb", "open req ${rate}Hz ${channels}ch hi=$preferHigh")
            val mgr = ctx.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return null
            val dev = findDac(mgr) ?: run { BugLog.log("usb", "no device"); return null }
            if (!mgr.hasPermission(dev)) {
                Log.w(TAG, "no usb permission for ${dev.deviceName}")
                BugLog.log("usb", "no permission")
                return null
            }
            val conn = try { mgr.openDevice(dev) } catch (t: Throwable) { null } ?: return null
            // 优先问内核（最准）；老内核不支持这个 ioctl 时返回 0，再退回 sysfs / 包长推断
            val kernSpeed = try { nativeSpeed(conn.fileDescriptor) } catch (t: Throwable) { 0 }

            var asIface: UsbInterface? = null
            var alt0: UsbInterface? = null
            var acIface: UsbInterface? = null
            var handle = 0L
            var ok = false
            try {
                val raw = conn.rawDescriptors ?: return null
                val parsed = parse(raw) ?: run {
                    Log.w(TAG, "descriptor parse failed")
                    BugLog.log("usb", "descriptor parse failed")
                    return null
                }
                if (parsed.alts.isEmpty()) {
                    Log.w(TAG, "no audio streaming interface")
                    BugLog.log("usb", "no AS interface")
                    return null
                }
                // 每次 open 都重读速度：拔插后 devnum 会被复用，缓存会给出上一块设备的值
                synchronized(speedCache) { speedCache.clear() }
                // UAC2 的采样率不在描述符里，而在 clock source 的 GET_RANGE 里。
                // 不问这一下，pick() 就没法排除设备不支持的速率，只能靠 setRate 失败兜底。
                val clock0 = resolveClock(conn, parsed)
                val uac2Rates = if (parsed.uac2) readUac2Rates(conn, parsed, clock0) else emptyList()
                BugLog.log("usb", "desc uac2=${parsed.uac2} clock=${parsed.clockId} sel=${parsed.clockSel} " +
                    "curClock=$clock0 wr=${parsed.clockWritable} ac=${parsed.acNum} " +
                    "kernSpeed=$kernSpeed sysfsSpeed=${sysfsSpeed(dev)} alts=${parsed.alts.size} " +
                    "rates=${uac2Rates.size} " +
                    parsed.alts.take(6).joinToString(";") { a ->
                        "if${a.num}/${a.alt} epMax=${a.epMax} intv=${a.interval} " +
                            "sub=${a.subslot} bits=${a.bitRes} ch=${a.channels} fb=${a.fbEp}"
                    })
                val chosen = pick(parsed, dev, rate, channels, preferHigh, kernSpeed, uac2Rates)
                    ?: pick(parsed, dev, rate, 2, preferHigh, kernSpeed, uac2Rates)
                    ?: run {
                    Log.w(TAG, "no alt for ${rate}Hz, hi=$preferHigh")
                    BugLog.log("usb", "no alt for ${rate}Hz hi=$preferHigh")
                    return null
                }
                val enc = encFor(chosen, preferHigh) ?: run {
                    Log.w(TAG, "no pcm enc (subslot=${chosen.subslot} bits=${chosen.bitRes})")
                    BugLog.log("usb", "no pcm enc sub=${chosen.subslot} bits=${chosen.bitRes}")
                    return null
                }
                asIface = findIface(dev, chosen.num, chosen.alt)
                alt0 = findIface(dev, chosen.num, 0)
                acIface = findIface(dev, parsed.acNum, 0)
                if (asIface == null) {
                    Log.w(TAG, "UsbInterface not found ${chosen.num}/${chosen.alt}")
                    BugLog.log("usb", "interface not found ${chosen.num}/${chosen.alt}")
                    return null
                }

                // 关键：force claim 会把内核驱动从这些接口上解绑
                val claimed = try { conn.claimInterface(asIface, true) } catch (t: Throwable) { false }
                val acClaimed = if (acIface == null) true
                    else try { conn.claimInterface(acIface, true) } catch (t: Throwable) { false }
                Log.i(TAG, "claim=${claimed} iface=${chosen.num} alt=${chosen.alt} ac=$acClaimed")
                BugLog.log("usb", "claim=$claimed iface=${chosen.num} alt=${chosen.alt} ac=$acClaimed")
                // 拿不到接口就别往下走：没有 claim 时 usbfs 写端点会 EBUSY，
                // 否则只会得到“看起来打开成功、其实没声音”的假象
                if (!claimed) return null
                // AC 接口没抢到不算致命：控制传输本来就不要求持有接口，
                // 真正能不能设上速率由下面 setRate() 的回读校验决定。
                // （这里以前是直接放弃，会让一部分 DAC 白白丢掉 UAC2 路径）
                if (parsed.uac2 && acIface != null && !acClaimed) {
                    Log.w(TAG, "AC interface claim failed, rate control may be owned by kernel")
                    BugLog.log("usb", "ac claim failed (continue)")
                }

                if (parsed.uac2) {
                    // UAC2：采样率属于 clock source（AC 接口），先设再切流式 alt
                    val rateOk = setRate(conn, parsed, chosen, rate, clock0)
                    BugLog.log("usb", "setRate(uac2)=$rateOk clock=$clock0")
                    if (!rateOk) {
                        Log.w(TAG, "device rate mismatch, give up UAC")
                        BugLog.log("usb", "rate mismatch")
                        return null
                    }
                    if (!conn.setInterface(asIface)) {
                        Log.w(TAG, "setInterface failed")
                        BugLog.log("usb", "setInterface failed")
                        return null
                    }
                    // 部分设备在切 alt 时会把时钟复位到默认 48k。切完再回读一次，
                    // 不一致就重设一次；仍不一致则放弃，避免 44.1k 源被播成 48k。
                    val id = if (clock0 > 0) clock0 else parsed.clockId
                    val idx = (id shl 8) or parsed.acNum
                    val after = readRateAny(conn, 0xA1, idx, 4, REQ_UAC2_CUR, REQ_UAC2_CUR_LEGACY)
                    if (after != null && after != rate) {
                        BugLog.log("usb", "rate reset by setInterface: $after -> re-set $rate")
                        if (!setRate(conn, parsed, chosen, rate, clock0)) {
                            BugLog.log("usb", "re-set rate after setInterface failed")
                            return null
                        }
                    }
                } else {
                    // UAC1：采样率请求发给 endpoint，必须先进 alt
                    if (!conn.setInterface(asIface)) {
                        Log.w(TAG, "setInterface failed")
                        BugLog.log("usb", "setInterface failed")
                        return null
                    }
                    val rateOk = setRate(conn, parsed, chosen, rate, clock0)
                    BugLog.log("usb", "setRate(uac1)=$rateOk")
                    if (!rateOk) {
                        Log.w(TAG, "device rate mismatch, give up UAC")
                        BugLog.log("usb", "rate mismatch")
                        return null
                    }
                }

                val hs = isHighSpeed(dev, chosen, rate, kernSpeed)
                val bps = PcmFormat.bytesOf(enc)
                val packetMs = packetMs(chosen, hs)
                val spp = rate * packetMs / 1000.0
                // 包数上限以原生层 MAX_PKTS 为唯一来源，JNI 不可用时才回退编译期常量
                val maxPkts = try {
                    nativeMaxPackets().takeIf { it in 1..1024 } ?: MAX_PKTS
                } catch (t: Throwable) {
                    MAX_PKTS
                }
                val npkts = ((4.0 / packetMs).toInt()).coerceIn(1, maxPkts)   // 每个 URB 约 4ms
                BugLog.log("usb", "pick alt=${chosen.alt} ep=0x${chosen.epOut.toString(16)} " +
                    "epMax=${chosen.epMax} intv=${chosen.interval} hs=$hs pktMs=$packetMs " +
                    "spp=$spp npkts=$npkts bps=$bps ch=${chosen.channels} fb=0x${chosen.fbEp.toString(16)}")
                handle = nativeOpen(
                    conn.fileDescriptor, chosen.epOut, spp, rate,
                    chosen.channels, bps, npkts, chosen.epMax, chosen.fbEp, chosen.fbBytes
                )
                if (handle == 0L) {
                    Log.w(TAG, "nativeOpen failed")
                    BugLog.log("usb", "nativeOpen failed")
                    return null
                }
                val s = Session(conn, dev, asIface, alt0, acIface, handle, chosen.channels, enc)
                active = s
                ok = true
                Log.i(
                    TAG,
                    "UAC ready: ${dev.productName} ${rate}Hz ${bps * 8}bit hs=$hs speed=${sysfsSpeed(dev)} " +
                        "interval=${chosen.interval} epMax=${chosen.epMax} ep=0x${chosen.epOut.toString(16)}"
                )
                BugLog.log("usb", "ready ${dev.productName} ${rate}Hz ${bps * 8}bit hs=$hs " +
                    "kernSpeed=$kernSpeed sysfs=${sysfsSpeed(dev)} interval=${chosen.interval} epMax=${chosen.epMax}")
                return s
            } catch (t: Throwable) {
                Log.w(TAG, "open failed: ${t.message}")
                return null
            } finally {
                if (!ok) {
                    if (handle != 0L) try { nativeClose(handle) } catch (t: Throwable) { }
                    try { asIface?.let { conn.setInterface(alt0 ?: it) } } catch (t: Throwable) { }
                    try { asIface?.let { conn.releaseInterface(it) } } catch (t: Throwable) { }
                    try { acIface?.let { conn.releaseInterface(it) } } catch (t: Throwable) { }
                    // 失败路径同样要把驱动绑回去：一次失败的 open 也会让 DAC
                    // 从系统音频里消失，用户只会觉得"插着声卡但系统没声音"
                    try { asIface?.let { nativeReconnect(conn.fileDescriptor, it.id) } } catch (t: Throwable) { }
                    acIface?.let {
                        try { nativeReconnect(conn.fileDescriptor, it.id) } catch (t: Throwable) { }
                    }
                    try { conn.close() } catch (t: Throwable) { }
                }
            }
        }
    }

    fun closeQuietly() {
        synchronized(lock) {
            try { active?.close() } catch (t: Throwable) { }
            active = null
        }
    }

    private var pendingReceiver: BroadcastReceiver? = null

    /** Activity 销毁时调用：权限弹窗被放弃时 Receiver 不能一直挂在已 finish 的页面上 */
    fun cancelPending(ctx: Context) {
        pendingReceiver?.let { try { ctx.unregisterReceiver(it) } catch (t: Throwable) { } }
        pendingReceiver = null
    }

    /** 申请 USB 权限（已授权时同步回调） */
    fun ensure(activity: Activity, cb: (UsbDevice?) -> Unit) {
        val mgr = activity.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return cb(null)
        val dev = findDac(mgr) ?: return cb(null)
        if (mgr.hasPermission(dev)) return cb(dev)

        cancelPending(activity)
        val action = activity.packageName + ".USB_PERMISSION"
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                if (i?.action != action) return
                try { activity.unregisterReceiver(this) } catch (t: Throwable) { }
                if (pendingReceiver === this) pendingReceiver = null
                // 页面已经走了就别再回调 UI
                if (activity.isFinishing || activity.isDestroyed) return
                cb(if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) dev else null)
            }
        }
        val filter = IntentFilter(action)
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                activity.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                activity.registerReceiver(receiver, filter)
            }
            pendingReceiver = receiver
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pi = PendingIntent.getBroadcast(
                activity, 0, Intent(action).setPackage(activity.packageName), flags
            )
            mgr.requestPermission(dev, pi)
        } catch (t: Throwable) {
            Log.w(TAG, "requestPermission failed: ${t.message}")
            try { activity.unregisterReceiver(receiver) } catch (e: Throwable) { }
            if (pendingReceiver === receiver) pendingReceiver = null
            cb(null)
        }
    }

    fun hasPermission(ctx: Context): Boolean {
        val mgr = ctx.getSystemService(Context.USB_SERVICE) as? UsbManager ?: return false
        val dev = findDac(mgr) ?: return false
        return try { mgr.hasPermission(dev) } catch (t: Throwable) { false }
    }

    /**
     * 找一块**能出声**的 USB 声卡：音频类接口里带等时 OUT 端点的设备。
     *
     * 这个函数被当成"独占目标"和"设备还在不在"的唯一判据，所以**不能有兜底**：
     * 以前只要"任意音频接口"就算，插着 USB 麦克风时会先选中麦克风（没有 OUT 端点），
     * 更糟的是拔掉 DAC 之后只要还插着麦克风，这里仍然返回非空，
     * 上层就会以为"DAC 还在"，既不暂停也不响应 ACTION_AUDIO_BECOMING_NOISY。
     */
    fun findDac(mgr: UsbManager): UsbDevice? = try {
        mgr.deviceList.values.firstOrNull { d ->
            (0 until d.interfaceCount).any { i ->
                val itf = d.getInterface(i)
                itf.interfaceClass == UsbConstants.USB_CLASS_AUDIO &&
                    (0 until itf.endpointCount).any { e ->
                        val ep = itf.getEndpoint(e)
                        ep.type == UsbConstants.USB_ENDPOINT_XFER_ISOC &&
                            ep.direction == UsbConstants.USB_DIR_OUT
                    }
            }
        }
    } catch (t: Throwable) {
        null
    }

    /** 任意 USB 音频类设备（麦克风/耳机也算）。只用于提示，不能用来判定 DAC 在位 */
    fun findAnyAudio(mgr: UsbManager): UsbDevice? = try {
        mgr.deviceList.values.firstOrNull { d ->
            (0 until d.interfaceCount).any {
                d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_AUDIO
            }
        }
    } catch (t: Throwable) {
        null
    }

    /* ---------------- 选流 ---------------- */

    private fun pick(
        p: Parsed, dev: UsbDevice, rate: Int, ch: Int, preferHigh: Boolean, kernSpeed: Int,
        uac2Rates: List<IntRange> = emptyList(), filterRates: Boolean = true
    ): AltInfo? {
        var best: AltInfo? = null
        var bestScore = -1
        for (a in p.alts) {
            if (a.epOut == 0 || a.epMax <= 0 || a.channels < ch) continue
            // UAC2 的速率列表在 clock source 里（GET_RANGE），描述符里没有
            val rates = if (a.rates.isNotEmpty()) a.rates else uac2Rates
            if (filterRates && rates.isNotEmpty() && rates.none { rate in it }) continue
            val enc = encFor(a, preferHigh) ?: continue
            val hs = isHighSpeed(dev, a, rate, kernSpeed)
            val fpp = packetSamples(a, rate, hs)
            // 按 alt 自己的声道数算包长：6 声道 alt 用 2 声道估算会低估端点容量。
            // 必须按 ceil(fpp) 个完整帧校验：native 侧按分数累加，会周期性发
            // 6 帧而不是 5.5 帧；用平均字节数 ceil(fpp*bytes) 会把 34 字节的
            // 端点误判为够用，实际 6 帧需要 36 字节，结果每包被硬限幅成 5 帧，
            // 长期少 9.3% 采样（44.1k 听起来整体偏低）。
            val need = ceil(fpp).toInt() * PcmFormat.bytesOf(enc) * a.channels
            if (a.epMax < need) continue
            // 声道数必须与描述符一致：用 2 声道数据去喂 6 声道 alt 会让帧长错位、
            // 播放速度直接翻几倍。所以"正好 2 声道"给一个压倒性加分。
            // 高解析源按精度优先；16bit 源优先走 16bit alt，保证真正的 bit-perfect
            var score = if (a.channels == ch) 5000 else 0
            score += if (!preferHigh && enc == PcmFormat.ENC_16) 1000
            else PcmFormat.bitsOf(enc)
            if (score > bestScore) {
                bestScore = score
                best = a
            }
        }
        // GET_RANGE 不完整的固件只报当前速率，严格过滤会把所有 alt 都排除。
        // 这种情况下退化成不过滤，由 setRate 的 GET_CUR 回读做最终校验。
        if (best == null && filterRates && uac2Rates.isNotEmpty()) {
            BugLog.log("usb", "rate filter excluded all alts, retry without filter")
            return pick(p, dev, rate, ch, preferHigh, kernSpeed, emptyList(), false)
        }
        return best
    }

    private fun encFor(a: AltInfo, preferHigh: Boolean): Int? = when {
        !preferHigh && a.subslot == 2 && a.bitRes >= 16 -> PcmFormat.ENC_16
        a.subslot == 3 && a.bitRes >= 24 -> PcmFormat.ENC_24
        a.subslot == 4 && a.bitRes >= 16 -> PcmFormat.ENC_32
        a.subslot == 2 && a.bitRes >= 16 -> PcmFormat.ENC_16
        else -> null
    }

    private fun findIface(dev: UsbDevice, num: Int, alt: Int): UsbInterface? = try {
        (0 until dev.interfaceCount)
            .map { dev.getInterface(it) }
            .firstOrNull { it.id == num && it.alternateSetting == alt }
    } catch (t: Throwable) {
        null
    }

    /* ---------------- 采样率控制 ---------------- */

    /** 读一个采样率控制（GET_CUR）。返回 null 表示设备不支持该控制 */
    private fun readRate(conn: UsbDeviceConnection, reqType: Int, idx: Int, len: Int, req: Int): Int? = try {
        val rb = ByteArray(len)
        val r = conn.controlTransfer(reqType, req, 0x0100, idx, rb, len, 800)
        if (r < len) null
        else {
            val v = if (len == 4) le32(rb) else le24(rb)
            if (v <= 0) null else v
        }
    } catch (t: Throwable) {
        null
    }

    /**
     * 依次尝试几个 bRequest，取第一个真正读回值的。
     *
     * UAC2 的 bRequest 是**控制选择器本身**（CUR=0x01 / RANGE=0x02），GET/SET 由
     * bmRequestType 的方向位区分；UAC1 用的是 GET_CUR=0x81 这一套独立编码。
     * 有固件两套都认（把 0x80 掩码掉），也有只认其中一套的，所以两个都试一遍。
     */
    private fun readRateAny(
        conn: UsbDeviceConnection, reqType: Int, idx: Int, len: Int, vararg reqs: Int
    ): Int? {
        for (r in reqs) readRate(conn, reqType, idx, len, r)?.let { return it }
        return null
    }

    /** UAC2 的 GET_CUR（规范值 0x01，旧固件兜底 0x81） */
    private const val REQ_UAC2_CUR = 0x01
    private const val REQ_UAC2_CUR_LEGACY = 0x81
    /** UAC2 的 GET_RANGE（规范值 0x02，旧固件兜底 0x82） */
    private const val REQ_UAC2_RANGE = 0x02
    private const val REQ_UAC2_RANGE_LEGACY = 0x82
    /** UAC1 的 GET_CUR */
    private const val REQ_UAC1_CUR = 0x81

    /**
     * 设置采样率。
     *
     * 关键点：**设不上就必须返回 false**。以前 SET_CUR 失败直接 `return true`，
     * 设备留在默认速率（多数是 48k）而我们继续推 44.1k 的帧 —— 听感就是变调 8.8%。
     * 现在无论 SET 成功与否，都用 GET_CUR 回读确认；设备根本不支持该控制时，
     * 只有"当前速率恰好就是目标速率"才放行。
     */
    private fun setRate(
        conn: UsbDeviceConnection, p: Parsed, a: AltInfo, rate: Int, clockId: Int
    ): Boolean {
        try {
            if (p.uac2) {
                val id = if (clockId > 0) clockId else p.clockId
                val idx = (id shl 8) or p.acNum
                var wrote = false
                if (p.clockWritable) {
                    val w = conn.controlTransfer(0x21, 0x01, 0x0100, idx, le32(rate), 4, 800)
                    wrote = w >= 0
                    if (!wrote) Log.w(TAG, "UAC2 SET_CUR failed: $w clock=$id")
                } else {
                    Log.w(TAG, "UAC2 clock $id is read-only, verify only")
                }
                val cur = readRateAny(conn, 0xA1, idx, 4, REQ_UAC2_CUR, REQ_UAC2_CUR_LEGACY)
                if (cur != null) {
                    if (cur != rate) {
                        Log.w(TAG, "UAC2 rate mismatch: $cur != $rate clock=$id")
                        return false
                    }
                    return true
                }
                return wrote
            } else {
                // UAC1：采样率请求发给 endpoint；少数固件把 wIndex 认成接口号
                val data = le24(rate)
                var idx = a.epOut
                var w = conn.controlTransfer(0x22, 0x01, 0x0100, idx, data, 3, 800)
                var reqType = 0xA2
                if (w < 0) {
                    // 回退到接口号时 recipient 也必须从 endpoint 换成 interface，
                    // 否则 bmRequestType 仍指向 EP，设备照样 STALL。
                    idx = a.num
                    reqType = 0xA1
                    w = conn.controlTransfer(0x21, 0x01, 0x0100, idx, data, 3, 800)
                }
                if (w < 0) Log.w(TAG, "UAC1 SET_CUR failed: $w")
                // 用真正成功的那个 wIndex 回读，不能还用 endpoint 号
                val cur = readRate(conn, reqType, idx, 3, REQ_UAC1_CUR)
                if (cur != null) {
                    if (cur != rate) {
                        Log.w(TAG, "UAC1 rate mismatch: $cur != $rate idx=$idx")
                        return false
                    }
                    return true
                }
                return w >= 0
            }
        } catch (t: Throwable) {
            Log.w(TAG, "setRate exception: ${t.message}")
            return false
        }
    }

    /**
     * 解析"当前真正生效的 clock source"。
     *
     * UAC2 的设备可能有两个时钟（USB 主机时钟 / S/PDIF 时钟），由 Clock Selector 选其一。
     * 往没被选中的那个时钟设速率是无效的，所以要先问 selector 当前选的是谁。
     */
    private fun resolveClock(conn: UsbDeviceConnection, p: Parsed): Int {
        if (!p.uac2 || p.clockSel == 0) return p.clockId
        return try {
            val rb = ByteArray(1)
            val idx = (p.clockSel shl 8) or p.acNum
            var r = conn.controlTransfer(0xA1, REQ_UAC2_CUR, 0x0100, idx, rb, 1, 800)
            var v = rb[0].toInt() and 0xFF
            if (r < 1 || v == 0) {
                // 只认 UAC1 旧码（0x81）的固件
                r = conn.controlTransfer(0xA1, REQ_UAC2_CUR_LEGACY, 0x0100, idx, rb, 1, 800)
                v = rb[0].toInt() and 0xFF
            }
            if (r >= 1 && v > 0) v else p.clockId
        } catch (t: Throwable) {
            p.clockId
        }
    }

    /**
     * UAC2 支持的采样率：GET_RANGE(CS_SAM_FREQ)。
     *
     * 描述符里没有速率信息（UAC1 才有 tSamFreq 列表），不问这一下 `pick()` 就
     * 完全无法排除设备不支持的速率。任何一步失败都返回空表 = 不过滤。
     */
    private fun readUac2Rates(
        conn: UsbDeviceConnection, p: Parsed, clockId: Int
    ): List<IntRange> {
        if (clockId <= 0) return emptyList()
        val idx = (clockId shl 8) or p.acNum
        for (req in intArrayOf(REQ_UAC2_RANGE, REQ_UAC2_RANGE_LEGACY)) {
            val got = readRanges(conn, idx, req)
            if (got.isNotEmpty()) return got
        }
        return emptyList()
    }

    /** 用指定的 bRequest 读一次 GET_RANGE，任何一步失败都返回空表 */
    private fun readRanges(conn: UsbDeviceConnection, idx: Int, req: Int): List<IntRange> {
        val empty = emptyList<IntRange>()
        return try {
            val head = ByteArray(2)
            val r = conn.controlTransfer(0xA1, req, 0x0100, idx, head, 2, 800)
            if (r < 2) return empty
            val n = (head[0].toInt() and 0xFF) or ((head[1].toInt() and 0xFF) shl 8)
            if (n <= 0 || n > 64) return empty
            val buf = ByteArray(2 + n * 12)
            val r2 = conn.controlTransfer(0xA1, req, 0x0100, idx, buf, buf.size, 800)
            if (r2 < 2 + n * 12) return empty
            val out = ArrayList<IntRange>(n)
            for (k in 0 until n) {
                val o = 2 + k * 12
                val min = le32(buf, o)
                val max = le32(buf, o + 4)
                if (min > 0 && max >= min) out.add(min..max)
            }
            out
        } catch (t: Throwable) {
            empty
        }
    }

    /* ---------------- 速度 ---------------- */

    /** USB 2.0 高速（480Mbps）以上，isochronous 包按 125µs 计 */
    /**
     * 一个 isochronous 包覆盖的时长（毫秒）。
     *
     * bInterval 在两种速度下**含义不同**，混用会把包长算成 2/4/8 倍：
     *  · 高速（HS）：bInterval 是指数，周期 = 2^(bInterval-1) 个 125µs 微帧；
     *  · 全速（FS）：bInterval **直接就是毫秒**（1..255），不能当指数展开。
     */
    internal fun packetMs(a: AltInfo, hs: Boolean): Double {
        if (!hs) return a.interval.coerceIn(1, 255).toDouble()
        val ticks = 1 shl ((a.interval - 1).coerceIn(0, 10))
        return ticks / 8.0
    }

    private fun packetSamples(a: AltInfo, rate: Int, hs: Boolean): Double =
        rate * packetMs(a, hs) / 1000.0

    private fun isHighSpeed(dev: UsbDevice, a: AltInfo, rate: Int, kernSpeed: Int): Boolean {
        // 内核枚举值：1 low / 2 full / 3 high / 5 super；
        // 少数内核返回 Mbps（12 / 480 / 5000），用 >6 区分
        if (kernSpeed > 0) return if (kernSpeed > 6) kernSpeed >= 480 else kernSpeed >= 3
        val speed = sysfsSpeed(dev)
        if (speed > 0) return speed > 12
        // 都读不到时按包长推断：FS 的一个包要装下 1ms 的真实帧长，
        // 装不下就只可能是高速的 125µs 微帧。用 subslot*channels 而不是
        // 固定 32bit 立体声，否则 96k/24bit 的全速 DAC 会被误判成高速。
        val needFs = ceil(rate / 1000.0 * a.subslot.coerceIn(2, 4) * a.channels).toInt()
        return a.epMax < needFs
    }

    /** deviceName → 速度（Mbps）。open() 里会清空，避免拔插后 devnum 复用读到旧值 */
    private val speedCache = HashMap<String, Int>()

    private fun sysfsSpeed(dev: UsbDevice): Int {
        val name = try { dev.deviceName } catch (t: Throwable) { null } ?: return 0
        synchronized(speedCache) { speedCache[name]?.let { return it } }
        // /dev/bus/usb/001/002 → 总线 001 / 设备号 002
        // （以前从下标 3、4 取，拿到的是 "usb" 和总线号，永远解析失败 → 高速设备被当成全速）
        val parts = name.trimEnd('/').split('/')
        if (parts.size < 2) return 0
        val num = parts[parts.size - 1].toIntOrNull() ?: return 0
        val bus = parts[parts.size - 2].toIntOrNull() ?: return 0
        val list = try { File("/sys/bus/usb/devices").listFiles() } catch (t: Throwable) { null } ?: return 0
        for (d in list) {
            val b = readInt(File(d, "busnum")) ?: continue
            val n = readInt(File(d, "devnum")) ?: continue
            if (b == bus && n == num) {
                val sp = readInt(File(d, "speed")) ?: 0
                if (sp > 0) synchronized(speedCache) { speedCache[name] = sp }
                return sp
            }
        }
        return 0
    }

    private fun readInt(f: File): Int? = try {
        if (!f.exists()) null else f.readText().trim().toDoubleOrNull()?.toInt()
    } catch (t: Throwable) {
        null
    }

    /* ---------------- 描述符解析 ---------------- */

    internal fun parse(raw: ByteArray): Parsed? {
        var uac2 = false
        var clockId = 0
        var clockSel = 0
        var clockWritable = true
        var acNum = 0
        var acSeen = false
        var curNum = -1
        var curAlt = 0
        var curCls = 0
        var curSub = 0
        var curCh = 0
        var curSubslot = 0
        var curBits = 0
        val curFormats = ArrayList<IntArray>()   // 同一 alt 下可能声明多组格式
        var curEpOut = 0
        var curEpMax = 0
        var curInterval = 1
        var curFb = 0
        var curFbMax = 0
        val curRates = ArrayList<IntRange>()
        val alts = ArrayList<AltInfo>()

        fun u24(o: Int): Int = (raw[o].toInt() and 0xFF) or
            ((raw[o + 1].toInt() and 0xFF) shl 8) or
            ((raw[o + 2].toInt() and 0xFF) shl 16)

        /**
         * wMaxPacketSize 的 bit 12:11 是 HS 的 "additional transactions per microframe"
         * （0/1/2 → 每微帧 1/2/3 次事务）。只取低 11 位会把 2 事务端点当成 1 事务，
         * 容量少算一半 → pick() 误判"装不下"而跳过可用的高码率 alt。
         */
        fun effMax(v: Int): Int {
            val base = v and 0x7FF
            val mult = (v shr 11) and 3
            return base * (1 + mult)
        }

        fun flush() {
            // 同一 alt 可能同时支持 16/24/32：取有效位最高的那组
            var bestSub = 0
            var bestBits = 0
            for (f in curFormats) {
                val sub = f[0]
                val bits = f[1]
                if (sub !in 2..4) continue
                if (minOf(bits, sub * 8) > minOf(bestBits, bestSub * 8)) {
                    bestSub = sub
                    bestBits = bits
                }
            }
            if (bestSub == 0 && curSubslot in 2..4) {
                bestSub = curSubslot
                bestBits = curBits
            }
            if (curCls == 1 && curSub == 2 && curEpOut != 0 && bestSub != 0) {
                if (curCh <= 0) {
                    // UAC2 的声道数只在 AS General 里；缺这段就不能猜 2 声道，
                    // 否则 2 声道帧会被喂给 6 声道端点，速度×3、声道全错位。
                    BugLog.log("usb", "skip alt ${curNum}/${curAlt}: no bNrChannels")
                } else {
                    val wantFb = if (uac2) 4 else 3
                    val declaredFb = curFbMax and 0x7FF
                    // UAC2 反馈固定 16.16（4 字节），UAC1 固定 10.14（3 字节）。
                    // 描述符与规范不一致时宁可关掉反馈（退回吞吐自校准），
                    // 也不能按错误宽度解码——那会让每包采样数偏 4 倍/0.25 倍。
                    val fbBytes = if (curFb != 0 && declaredFb == wantFb) wantFb else 0
                    if (curFb != 0 && fbBytes == 0) {
                        BugLog.log("usb", "feedback ep ${curFb} width=$declaredFb (want $wantFb), disabled")
                    }
                    alts.add(
                        AltInfo(
                            curNum, curAlt, curEpOut, effMax(curEpMax), curInterval,
                            bestSub, bestBits, curCh, ArrayList(curRates),
                            if (fbBytes != 0) curFb else 0, fbBytes
                        )
                    )
                }
            }
            curEpOut = 0
            curEpMax = 0
            curInterval = 1
            curFb = 0
            curFbMax = 0
            curSubslot = 0
            curBits = 0
            curCh = 0
            curFormats.clear()
            curRates.clear()
        }

        // 先单独扫一遍 AC 接口的 bcdADC：它决定后面 Format Type I 的字段布局。
        // 描述符顺序不是强制的，AC 接口排在 AS 后面时，单趟解析会把 UAC2 的格式
        // 描述符按 UAC1 读（offset 差 1 字节），声道数/位深会整体读错。
        run {
            var cls = 0
            var sub = 0
            var i = 0
            while (i + 2 <= raw.size) {
                val len = raw[i].toInt() and 0xFF
                if (len < 2 || i + len > raw.size) break
                when (raw[i + 1].toInt() and 0xFF) {
                    4 -> if (len >= 9) {
                        cls = raw[i + 5].toInt() and 0xFF
                        sub = raw[i + 6].toInt() and 0xFF
                    }
                    0x24 -> if (cls == 1 && sub == 1 && len >= 5 &&
                        (raw[i + 2].toInt() and 0xFF) == 1
                    ) {
                        val bcd = (raw[i + 3].toInt() and 0xFF) or
                            ((raw[i + 4].toInt() and 0xFF) shl 8)
                        if (bcd >= 0x0200) uac2 = true
                    }
                }
                i += len
            }
        }

        var i = 0
        while (i + 2 <= raw.size) {
            val len = raw[i].toInt() and 0xFF
            if (len < 2 || i + len > raw.size) break
            when (raw[i + 1].toInt() and 0xFF) {
                4 -> {
                    // 配置描述符固定 9 字节；描述符被截断时直接忽略，别越界读
                    if (len < 9) {
                        i += len
                        continue
                    }
                    flush()
                    curNum = raw[i + 2].toInt() and 0xFF
                    curAlt = raw[i + 3].toInt() and 0xFF
                    curCls = raw[i + 5].toInt() and 0xFF
                    curSub = raw[i + 6].toInt() and 0xFF
                    if (curCls == 1 && curSub == 1 && curAlt == 0 && !acSeen) {
                        acNum = curNum
                        acSeen = true
                    }
                }
                0x24 -> {
                    if (len < 3) {
                        i += len
                        continue
                    }
                    val sub = raw[i + 2].toInt() and 0xFF
                    if (curCls == 1 && curSub == 1) {
                        if (sub == 1 && len >= 5) {
                            val bcd = (raw[i + 3].toInt() and 0xFF) or ((raw[i + 4].toInt() and 0xFF) shl 8)
                            if (bcd >= 0x0200) uac2 = true
                        } else if (sub == 10 && len >= 6) {
                            // CLOCK_SOURCE: bClockID(3) bmAttributes(4) bmControls(5)
                            clockId = raw[i + 3].toInt() and 0xFF
                            // UAC2 bmControls: bit0 = read, bit1 = write；
                            // 01 = 只读，11 = 读写。只看 bit0 会把只读时钟当成可写。
                            clockWritable = (raw[i + 5].toInt() and 0x03) == 0x03
                        } else if (sub == 11 && len >= 4) {
                            // CLOCK_SELECTOR: 当前选中的时钟要通过 GET_CUR 问
                            clockSel = raw[i + 3].toInt() and 0xFF
                        }
                    } else if (curCls == 1 && curSub == 2) {
                        // UAC1 与 UAC2 的声道数位置**相反**，别混用：
                        //  · UAC2：声道数在 AS General（subtype 1，16 字节）的 offset 10
                        //    （bNrChannels），Format Type I 只有 6 字节、没有声道数字段；
                        //  · UAC1：AS General 只有 7 字节、没有声道数字段，声道数在
                        //    Format Type I 的 offset 4（8+3n 字节）。
                        if (sub == 1 && uac2 && len >= 11) {
                            // Class-Specific AS Interface Descriptor (UAC2):
                            // bLength(0)/type(1)/subtype(2)/bTerminalLink(3)/bmControls(4)/
                            // bFormatType(5)/bmFormats(6..9)/bNrChannels(10)/bmChannelConfig(11..14)/
                            // iChannelNames(15)
                            curCh = raw[i + 10].toInt() and 0xFF
                        } else if (sub == 2 && len >= 6 && (raw[i + 3].toInt() and 0xFF) == 1) {
                            if (uac2) {
                                // UAC2 Format Type I 固定 **6 字节**：
                                // bLength(0)/type(1)/subtype(2)/bFormatType(3)/
                                // bSubslotSize(4)/bBitResolution(5)
                                curSubslot = raw[i + 4].toInt() and 0xFF
                                curBits = raw[i + 5].toInt() and 0xFF
                                curFormats.add(intArrayOf(curSubslot, curBits))
                            } else if (len >= 8) {
                                curCh = raw[i + 4].toInt() and 0xFF
                                curSubslot = raw[i + 5].toInt() and 0xFF
                                curBits = raw[i + 6].toInt() and 0xFF
                                curFormats.add(intArrayOf(curSubslot, curBits))
                                val n = raw[i + 7].toInt() and 0xFF
                                if (n == 0 && len >= 14) {
                                    val min = u24(i + 8)
                                    val max = u24(i + 11)
                                    if (min > 0 && max >= min) curRates.add(min..max)
                                } else if (n in 1..20) {
                                    for (k in 0 until n) {
                                        val o = i + 8 + k * 3
                                        if (o + 3 <= i + len) {
                                            val f = u24(o)
                                            if (f > 0) curRates.add(f..f)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                5 -> {
                    // 端点描述符 7 字节（音频端点 9 字节）；不足就跳过
                    if (len < 7) {
                        i += len
                        continue
                    }
                    val addr = raw[i + 2].toInt() and 0xFF
                    val attr = raw[i + 3].toInt() and 0xFF
                    val maxP = (raw[i + 4].toInt() and 0xFF) or ((raw[i + 5].toInt() and 0xFF) shl 8)
                    val intv = if (len >= 7) raw[i + 6].toInt() and 0xFF else 1
                    val usage = (attr shr 4) and 3
                    if ((attr and 3) == 1) {
                        if ((addr and 0x80) == 0 && usage == 0) {
                            curEpOut = addr
                            curEpMax = maxP
                            curInterval = if (intv <= 0) 1 else intv
                        } else if ((addr and 0x80) != 0 && usage == 1) {
                            // 反馈端点：UAC1 是 3 字节 10.14，UAC2 是 4 字节 16.16
                            curFb = addr
                            curFbMax = maxP
                        }
                    }
                }
            }
            i += len
        }
        flush()
        if (alts.isEmpty()) return null
        return Parsed(uac2, clockId, acNum, alts, clockSel, clockWritable)
    }

    private fun le24(v: Int) = byteArrayOf(
        (v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(), ((v shr 16) and 0xFF).toByte()
    )

    private fun le32(v: Int) = byteArrayOf(
        (v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(), ((v shr 24) and 0xFF).toByte()
    )

    private fun le24(b: ByteArray, o: Int = 0): Int = (b[o].toInt() and 0xFF) or
        ((b[o + 1].toInt() and 0xFF) shl 8) or ((b[o + 2].toInt() and 0xFF) shl 16)

    private fun le32(b: ByteArray, o: Int = 0): Int = (b[o].toInt() and 0xFF) or
        ((b[o + 1].toInt() and 0xFF) shl 8) or ((b[o + 2].toInt() and 0xFF) shl 16) or
        ((b[o + 3].toInt() and 0xFF) shl 24)

    /* ---------------- native ---------------- */

    /**
     * 每个 URB 的包数上限兜底值：运行时优先用 [nativeMaxPackets]（对应
     * usbdac.cpp 的 MAX_PKTS），只有 JNI 调用失败时才回退到这里。
     */
    private const val MAX_PKTS = 32

    /** 原生层每个 URB 的最大包数（usbdac.cpp 的 MAX_PKTS），计算 npkts 的运行时上限 */
    external fun nativeMaxPackets(): Int

    external fun nativeOpen(
        fd: Int, ep: Int, samplesPerPacket: Double, rate: Int,
        channels: Int, bytesPerSample: Int, packetsPerUrb: Int,
        maxPacketBytes: Int, fbEp: Int, fbBytes: Int
    ): Long

    /** USBDEVFS_GET_SPEED：返回内核速度枚举（或 Mbps），不支持时 0 */
    external fun nativeSpeed(fd: Int): Int

    /** 通过 USBDEVFS_IOCTL 把内核驱动重新绑回指定接口（退出独占后恢复系统音频） */
    external fun nativeReconnect(fd: Int, iface: Int): Int

    external fun nativeStart(h: Long)
    external fun nativeWrite(h: Long, data: ByteArray, off: Int, size: Int): Int
    external fun nativePause(h: Long, paused: Boolean)
    external fun nativeFlush(h: Long)
    external fun nativeFramesPlayed(h: Long): Long
    external fun nativeHealthy(h: Long): Int
    external fun nativeStats(h: Long): String

    /** 置"关闭中"标志并唤醒阻塞中的 write；不释放句柄（释放由 nativeClose 做） */
    external fun nativeAbort(h: Long)
    external fun nativeClose(h: Long)
}
