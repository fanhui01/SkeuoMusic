package com.skeuo.music.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.net.Uri
import android.os.Handler
import android.os.SystemClock
import android.provider.Settings
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.skeuo.music.R
import com.skeuo.music.api.Api
import com.skeuo.music.api.Likes
import com.skeuo.music.player.LyricStore
import com.skeuo.music.player.Player
import com.skeuo.music.player.UsbDac
import com.skeuo.music.util.AudioInfo
import com.skeuo.music.util.BugLog
import com.skeuo.music.util.Images
import com.skeuo.music.util.Prefs
import com.skeuo.music.util.Tasks
import com.skeuo.music.util.UsbAudio
import com.skeuo.music.util.dp
import com.skeuo.music.util.mmss
import com.skeuo.music.util.pic
import com.skeuo.music.util.sp
import com.skeuo.music.util.toast
import kotlin.math.min

/**
 * 唱机页（极致拟物，参照 bookcrafter.xyz 的银灰 Aqua 风）：
 *  · 拖动唱片 → 快进/倒退；轻点唱片 → 播放/暂停
 *  · LCD 两侧机械键切歌
 *  · 下方白瓷纸面歌词，当前行 Aqua 高亮并自动居中
 */
@SuppressLint("ViewConstructor") // 代码构造，无 XML 布局
class PlayerPage(private val host: MainActivity) : LinearLayout(host), SkeuoPage, TurntableView.Listener {

    private val deck = DeckFrame(host)
    private val turntable = TurntableView(host)
    private val lcd = LcdView(host)
    private val heart = HeartButton(host)
    private val lyrics = LyricsView(host)
    private val tip = TextView(host)
    private val wheel = QualityWheel(host)
    private val fmtMain = TextView(host)
    private val fmtSub = TextView(host)
    private val usbBtn = SkeuButton(host)
    private val modeBtn = SkeuButton(host)
    private val hiRes = HiResBadge(host)

    private val handler = Handler(Looper.getMainLooper())
    private var lastCover = ""
    private var lastId = -1L
    private var scrubbing = false
    private var scrubDegPerSec = 0f
    private var lrcFor = -1L
    private var audioInfo: AudioInfo.Info? = null
    private var probedUrl = ""
    private var usbName = ""
    private var usbPresent = false
    private var usbKnown = false
    private var usbCheckedAt = 0L
    private var pendingReadyToast = false

    /** 断流检测：播放中位置长时间不动 = USB 输出被系统暂停 */
    private var lastPosMs = -1L
    private var posStuckAt = 0L
    private var tipStall = false

    /** 当前 tip 上显示的是不是"允许后台运行"，用来在用户放行后准确收掉它 */
    private var bgTip = false
    private var bgCheckedAt = 0L


    private val watcher: (Int, String) -> Unit = { ev, msg ->
        when (ev) {
            Player.EV_ERROR -> {
                tipStall = false
                bgTip = false
                tip.setOnClickListener(null)
                tip.isClickable = false
                tip.setTextColor(0xFFC0392B.toInt())
                tip.text = msg
                tip.visibility = VISIBLE
                refresh()
            }
            Player.EV_READY -> {
                if (pendingReadyToast) {
                    pendingReadyToast = false
                    val dev = UsbAudio.device(host)
                    val n = dev?.let { UsbAudio.name(it) } ?: context.getString(R.string.pp_local_output)
                    if (Player.exclusiveActive) {
                        toast(
                            context.getString(
                                if (Player.uacActive) R.string.pp_exclusive_uac_toast
                                else R.string.pp_exclusive_aaudio_toast,
                                n
                            )
                        )
                    } else {
                        // 常见原因：设备还被系统混音器占着。重新插拔后会自动重试
                        toast(context.getString(R.string.pp_exclusive_failed_toast, n))
                    }
                }
                refreshBgTip()
                renderStrip()
            }
            else -> { hideTip(); refresh() }
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            try {
                // 不依赖 Player.playing：即使播放器状态回调延迟，时间也照常走字
                if (!scrubbing) refreshTime()
                // 播到 70% 时预取下一首直链（内部有闸门，250ms 调一次也不会重复请求）
                Player.prefetchNextIfNeeded()
                // 从系统设置回来后的一两秒内把"允许后台运行"的提示收掉。
                // 查白名单要走 Binder，1.5 秒一次足够，不必跟着 250ms 的走字节奏问。
                val now = SystemClock.uptimeMillis()
                if (now - bgCheckedAt > 1500L) {
                    bgCheckedAt = now
                    refreshBgTip()
                }
            } catch (t: Throwable) {
                // 任何异常都不能让计时循环断掉
            } finally {
                // 播放时 250ms 让歌词与进度跟手；暂停时降到 1s，少一次无意义重绘
                handler.postDelayed(this, if (Player.playing) 250L else 1000L)
            }
        }
    }


    init {
        orientation = VERTICAL
        // 自绘控件没有文字节点，给读屏软件一个稳定的语义
        turntable.contentDescription = context.getString(R.string.pp_turntable_desc)
        lcd.contentDescription = context.getString(R.string.pp_lcd_desc)
        lyrics.contentDescription = context.getString(R.string.pp_lyrics_desc)
        buildDeckOnce()
        buildSkeuo()
    }

    /**
     * 唱盘区内部（红心 / 金标 / 唱盘本体）**只装一次**。
     *
     * 横竖屏切换时 [buildSkeuo] 会 removeAllViews 再重新挂容器，如果这些也放进去重建，
     * `addView` 会因为子 View 已有 parent 而抛异常；而且重建 turntable 会把正在转动的
     * 唱针状态丢掉。
     */
    private fun buildDeckOnce() {
        turntable.listener = this
        turntable.positionProvider = { Player.position.toLong() }
        heart.onClick = { toggleLike() }
        deck.addView(heart, FrameLayout.LayoutParams(dp(38f), dp(38f)).apply {
            gravity = Gravity.TOP or Gravity.START
            leftMargin = dp(6f)
            topMargin = dp(6f)
        })
        // Hi-Res 金标：贴在唱盘区右下角（官方方标，32dp 见方）
        deck.addView(hiRes, FrameLayout.LayoutParams(dp(32f), dp(32f)).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            rightMargin = dp(8f)
            bottomMargin = dp(4f)
        })
        hiRes.visibility = View.GONE
        deck.addView(
            turntable,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.CENTER }
        )
        // 抽纸动画里唱片会向上滑出：把叠加件提到最上层，避免盖住红心/专辑键/金标
        heart.bringToFront()
        hiRes.bringToFront()
        // 金标贴着唱盘本体放（见 DeckFrame），不贴容器边缘。
        // 红心**不**交给 DeckFrame：它在 v5.6/5.7 里被推到盘外对角线上，
        // 用户要的是 v5.5 那个"唱盘区左上角"的位置——横竖屏都居左，
        // 所以让它走 FrameLayout 的 gravity，别再被 place() 挪动。
        deck.platter = turntable
        deck.badgeTopStart = null
        deck.badgeBottomEnd = hiRes
    }

    private var paperView: FrameLayout? = null

    /** 歌词纸面也**只建一次**：重建会把 LyricsView 的行缓存和滚动位置一起丢掉 */
    private fun paper(): FrameLayout = paperView ?: FrameLayout(host).apply {
        // 圆角跟 LCD 的塑料边框一致（Skin.LCD_RADIUS_DP），两块屏幕同一套倒角
        background = Skin.card(host, Skin.LCD_RADIUS_DP)
        val inner = FrameLayout(host).apply { setPadding(dp(2f), dp(2f), dp(2f), dp(2f)) }
        addView(
            inner,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        lyrics.onSeekLine = { ms -> Player.seek(ms.toInt()) }
        inner.addView(
            lyrics,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        paperView = this
    }

    private var stripBox: View? = null

    /** 控制条同样只建一次（里面是复用的成员控件，重复 addView 会撞 parent） */
    private fun strip(): View = stripBox ?: buildStrip().also { stripBox = it }

    /**
     * 搭页面骨架。**可重复调用**：横竖屏切换时靠它重新排布。
     *
     * 竖屏：唱盘 / LCD / 控制条 / 歌词 自上而下堆叠。
     * 横屏：左（唱盘 + 控制条）+ 右（LCD / 歌词），两栏都伸到页面底 ——
     *       像一台真的器材面板。控制条横跨整屏会浪费右半边（歌词下面一大块空）。
     *       竖屏那套在横屏下会把唱盘压成一条，歌词完全没地方。
     */
    private fun buildSkeuo() {
        removeAllViews()
        // removeAllViews 只摘掉直接子 View。横屏时 deck / lcd 挂在中间的左右栏容器里，
        // 那个容器被丢弃后它们的 parent 仍是它 —— 再 addView 就会抛
        // "The specified child already has a parent"。必须显式摘干净。
        detach(deck)
        detach(lcd)
        detach(tip)
        paperView?.let { detach(it) }
        stripBox?.let { detach(it) }
        val cfg = resources.configuration
        val wide = cfg.orientation == Configuration.ORIENTATION_LANDSCAPE
        orientation = VERTICAL
        // 页边距：纸面 20dp（留白），灰蓝 12dp（金属面板本来就厚）
        val margin = if (Skin.aqua) 12f else 20f
        setPadding(dp(margin), dp(14f), dp(margin), dp(12f))
        // 唱片直接坐在页面背景上：不再铺矩形底板，也就没有了那块"遮罩"
        deck.setPadding(0, 0, 0, 0)
        turntable.maxSizeDp = deckCapDp(cfg, wide)

        tip.apply {
            textSize = 12f
            setTextColor(0xFFC0392B.toInt())
            visibility = GONE
        }

        // 横屏：唱盘圆心对齐银色规格条的中心线（拨轮占了行首，按容器居中会偏右）。
        // 竖屏不给目标值，保持容器居中。
        deck.specCenterX = if (wide) ({ deck.width / 2f - dp(9f) }) else ({ -1f })

        if (wide) {
            // 横屏 = 左右两栏，各自伸到页面底：
            //   左栏 = 唱盘 + 控制条（控制条只在左栏下方，不再横跨整屏——
            //          横跨的话它右半边全空着，歌词下面就是一大块"无人区"）
            //   右栏 = LCD 上 / 歌词下，底边与左栏控制条底对齐
            val row = LinearLayout(host).apply { orientation = HORIZONTAL }
            val left = LinearLayout(host).apply { orientation = VERTICAL }
            left.addView(
                deck,
                LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            )
            left.addView(
                strip(),
                LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(64f)).apply { topMargin = dp(8f) }
            )
            // LCD 高度给足 78dp（与竖屏同规格），内容按固定 dp 排到约 65dp，
            // 高度不够就会把分段进度条裁掉——那是 62dp 时代的老毛病。
            val right = LinearLayout(host).apply { orientation = VERTICAL }
            right.addView(
                lcd,
                LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(78f))
            )
            right.addView(
                paper(),
                LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(10f) }
            )
            row.addView(
                left,
                LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            )
            row.addView(
                right,
                LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { marginStart = dp(12f) }
            )
            addView(row, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        } else {
            addView(
                deck,
                LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
            // 只剩一块 LCD：切歌交给唱片滑动，不再有独立按钮
            addView(
                lcd,
                LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(78f)).apply { topMargin = dp(12f) }
            )
            // 控制条：音质拨轮 · 实时规格 · USB 独占
            addView(
                strip(),
                LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(66f)).apply { topMargin = dp(8f) }
            )
            addView(
                paper(),
                LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(12f) }
            )
        }
        addView(
            tip,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(6f) }
        )
        // LCD 的归属（横屏进控制条 / 竖屏留在唱盘下方）要等骨架搭好才能定
        applyStripLayout()
    }

    private fun detach(v: View) {
        (v.parent as? ViewGroup)?.removeView(v)
    }

    /**
     * 唱盘直径。
     *
     * 竖屏看"屏宽 × 比例"，矮屏收一档，保证下方歌词不被挤掉；
     * 横屏看**左栏可用高度**（扣掉 LCD、底部控制条、上下两条栏和内边距），
     * 否则按屏宽算出来的直径会把唱盘顶出可视区。
     */
    private fun deckCapDp(cfg: Configuration, wide: Boolean): Float {
        val hDp = cfg.screenHeightDp
        if (wide) {
            // 只是首帧兜底值：真值由 DeckFrame.onMeasure 按左栏实测尺寸定。
            // 这里别卡太死，否则首帧唱盘会先小一下再跳大。
            // 控制条从 72dp 回到 56dp（LCD 已回右栏，控制条只放拨轮/规格/圆键），这里跟着改
            val avail = hDp - 40 - 46 - 56 - 8 - 26      // 导航栏 / 标签栏 / 控制条 / 边距
            return min(360f, avail.toFloat()).coerceAtLeast(120f)
        }
        val ratio = if (Skin.aqua) {
            when {
                hDp < 660 -> 0.50f
                hDp < 740 -> 0.60f
                else -> 0.70f
            }
        } else {
            when {
                hDp < 660 -> 0.62f
                hDp < 740 -> 0.70f
                else -> 0.78f
            }
        }
        return min(if (Skin.aqua) 286f else 320f, cfg.screenWidthDp * ratio)
    }

    override fun onConfigChanged() {
        // buildSkeuo 收尾时已经调过 applyStripLayout（LCD 归属跟着骨架走）
        buildSkeuo()
        renderStrip()
        refresh()
    }





    /** 播放模式循环：顺序 → 随机 → 单曲 */
    private fun cyclePlayMode() {
        val m = Player.cycleMode()
        modeBtn.icon = modeIcon(m)
        modeBtn.invalidate()
        toast(
            context.getString(
                when (m) {
                    0 -> R.string.pp_mode_order
                    1 -> R.string.pp_mode_shuffle
                    else -> R.string.pp_mode_repeat
                }
            )
        )
    }

    /* ---------- 控制条 ---------- */

    private fun buildStrip(): View {
        val row = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        wheel.index = Prefs.quality
        wheel.onPick = { q ->
            val eff = q.coerceAtMost(Player.maxLevel)
            Player.setQuality(eff, host)
            toast(QualityWheel.name(eff))
            probeFormat()
            refreshBadge()
        }
        row.addView(wheel, LayoutParams(dp(66f), dp(62f)))

        val plate = LinearLayout(host).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            background = Skin.groove(host, 9f)
            setPadding(dp(10f), dp(2f), dp(10f), dp(2f))
        }
        fmtMain.apply {
            // 规格牌主行是这块仪表上唯一的大字：固定 12sp，不随状态改字号；
            // 状态只靠颜色（锁定 / 重采样 / 普通）区分。
            textSize = Design.Type.BODY_S
            setTextColor(Skin.MONO_GREY)
            typeface = android.graphics.Typeface.MONOSPACE
            isSingleLine = true
            // 窄横屏左栏放不下 196dp 定宽规格条时必须省略，而不是直接裁掉
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        fmtSub.apply {
            // 副行是仪表铭牌（编码 / 码率 / 链路），保持 9sp 小字，不跟着主行放大
            textSize = 9f
            setTextColor(Skin.TEXT_TERTIARY)
            typeface = android.graphics.Typeface.MONOSPACE
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        plate.addView(fmtMain)
        plate.addView(fmtSub)
        // v5.5 原样：规格条 weight=1 吃掉剩余宽度，两个圆键自然被顶到行尾。
        // 中间不要再加弹性占位——它会把规格条砍掉一半宽，"44.1 kHz / 24 bit"
        // 直接被截成 "44.1 kHz / :"（v5.7~v5.9 的回归）。
        row.addView(plate, LinearLayout.LayoutParams(0, dp(44f), 1f).apply {
            marginStart = dp(8f)
            marginEnd = dp(8f)
        })

        modeBtn.apply {
            text = ""
            icon = modeIcon(Player.mode)
            iconSizeDp = 18f
            circle = true
            onClick = { cyclePlayMode() }
        }
        row.addView(modeBtn, LayoutParams(dp(38f), dp(38f)).apply { marginEnd = dp(6f) })

        usbBtn.apply {
            text = ""
            icon = Icons.USB
            iconSizeDp = 18f
            circle = true
            onClick = { toggleBitPerfect() }
        }
        row.addView(usbBtn, LayoutParams(dp(40f), dp(40f)))

        applyStripLayout()
        renderStrip()
        return row
    }

    private val plate: LinearLayout
        get() = fmtMain.parent as? LinearLayout ?: LinearLayout(host)

    /**
     * 控制条的横竖屏排布：规格条宽度 + 两个圆键的落点。
     *
     * 规格条两个方向都用 weight=1：横屏左栏在 640dp 设备上只有约 314dp，
     * 拨轮 66 + 定宽 196 + 两个圆键 84 会直接溢出，USB/模式键被裁到屏幕外。
     * 让规格条吃剩余宽度，文本用 ellipsize 兜底，窄屏也点得到两个键。
     */
    private fun applyStripLayout() {
        val lp = plate.layoutParams as? LinearLayout.LayoutParams ?: return
        lp.width = 0
        lp.weight = 1f
        lp.marginStart = dp(8f)
        lp.marginEnd = dp(8f)
        plate.layoutParams = lp
    }

    /** 规格牌：真实采样率 / 位深 + 编码与码率 + USB 状态 */
    private fun renderStrip() {
        // 源流规格（探测所得）与直出通道实际输出规格：
        // 两者一致且确实走 UAC 才叫“锁定”；不一致说明链路里还有一层在重采样。
        val audio = audioInfo
        val src = Player.sourceInfo ?: audio
        val info = Player.outputInfo
        val perfect = Player.uacActive && src != null && info != null &&
            src.sampleRate == info.sampleRate && src.bits == info.bits
        val resampling = src != null && info != null &&
            (src.sampleRate != info.sampleRate || src.bits != info.bits)

        fmtMain.text = if (audio != null) context.getString(R.string.pp_spec_main_format, audio.rateText, audio.bitsText)
                       else context.getString(R.string.pp_spec_main_unknown)
        fmtMain.setTextColor(
            when {
                perfect -> Skin.OK_TEXT
                resampling -> Skin.WARN_TEXT
                else -> Skin.MONO_GREY
            }
        )
        val st = Player.stream
        val noCodec = context.getString(R.string.pp_no_codec)
        val codec = audio?.codec ?: st?.type?.uppercase().orEmpty().ifEmpty { noCodec }
        val br = st?.br ?: 0
        val dot = context.getString(R.string.pp_sep_dot)
        fmtSub.text = buildString {
            // 前缀就是链路结论：锁定 > 重采样 > UAC > AAudio，都没占上就保持原来的纯铭牌
            when {
                perfect -> append(context.getString(R.string.pp_chain_lock)).append(dot)
                resampling -> append(context.getString(R.string.pp_chain_src)).append(dot)
                Player.uacActive -> append(context.getString(R.string.pp_chain_usb)).append(dot)
                Player.exclusiveActive -> append(context.getString(R.string.pp_chain_aa)).append(dot)
            }
            append(codec)
            if (br > 0) {
                append(dot).append(
                    if (br >= 1000) context.getString(R.string.pp_bitrate_k, br / 1000)
                    else context.getString(R.string.pp_bitrate_bps, br)
                )
            }
            if (Player.bitPerfect) {
                // 直出时显示插入的解码器名字；没接就用"直出"
                append(dot).append(usbName.ifEmpty { context.getString(R.string.pp_direct_output) })
                if (Player.uacActive) append(context.getString(R.string.pp_status_exclusive))
                else if (!Player.exclusiveActive && Player.outputInfo != null) append(context.getString(R.string.pp_status_shared))
                val out = Player.outputInfo
                if (out != null && src != null && out.sampleRate != src.sampleRate) {
                    append(context.getString(R.string.pp_sep_arrow)).append(AudioInfo.fmtRate(out.sampleRate))
                }
            }
        }
        usbBtn.primary = Player.bitPerfect
        usbBtn.invalidate()
        if (codec != noCodec) lcd.codec = codec
        // LCD 页眉的小规格："44.1/24"；没有探测到时留空，不写假数据
        lcd.spec = if (audio != null) {
            val bits = if (audio.bits > 0) audio.bits.toString() else context.getString(R.string.pp_spec_dash)
            context.getString(R.string.pp_lcd_spec_format, compactRate(audio.sampleRate), bits)
        } else ""
    }

    private fun compactRate(rate: Int): String =
        if (rate <= 0) context.getString(R.string.pp_spec_dash)
        else if (rate % 1000 == 0) (rate / 1000).toString()
        else String.format(java.util.Locale.US, "%.1f", rate / 1000.0)

    /** 换歌 / 换音质就重新探测一次流规格 */
    private fun modeIcon(m: Int): Int = when (m) {
        0 -> Icons.ORDER
        1 -> Icons.SHUFFLE
        else -> Icons.REPEAT
    }

    private fun openAlbum() {
        val cur = Player.current()
        // 纯本地模式：长按唱片直接进曲库里那张专辑，不走 albumId 联网取数
        if (cur?.isLocal == true) {
            val a = com.skeuo.music.util.LocalLibrary.albumOf(cur.albumKey)
            if (a == null) {
                toast(context.getString(R.string.pp_no_album_info))
                return
            }
            host.showAlbumLocal(a)
            return
        }
        val id = Player.detail?.albumId?.takeIf { it > 0 }
            ?: cur?.albumId?.takeIf { it > 0 }
            ?: 0L
        if (id <= 0L) {
            toast(context.getString(R.string.pp_no_album_info))
            return
        }
        host.showAlbum(id)
    }

    /** USB 热插拔：拔出时自动退出直出 */
    private fun checkUsb() {
        val now = SystemClock.uptimeMillis()
        if (now - usbCheckedAt < 1200L) return
        usbCheckedAt = now

        // 用 USB 枚举判断在位：接管接口后 AudioManager 可能把该输出设备摘掉，
        // 用 getDevices 会把"正在独占"误判成"已拔出"，从而把直出关掉。
        val mgr = host.getSystemService(android.content.Context.USB_SERVICE) as? android.hardware.usb.UsbManager
        val dev = mgr?.let { UsbDac.findDac(it) }
        val present = dev != null

        if (usbPresent && !present) {
            // 拔掉解码器后绝不能悄悄切到扬声器继续放：冻结位置并暂停
            val wasPlaying = Player.playing
            Player.handleOutputLost(host)
            toast(
                context.getString(
                    if (wasPlaying) R.string.pp_usb_disconnected_paused
                    else R.string.pp_usb_disconnected
                )
            )
        }

        // 重新插上：先确认权限，再重建独占（插拔后系统会回收上一次的 USB 授权）
        if (usbKnown && !usbPresent && present && (Player.bitPerfect || Player.directLost)) {
            pendingReadyToast = true
            if (UsbDac.hasPermission(host)) {
                Player.reopenOutput(host)
                toast(context.getString(R.string.pp_usb_reconnected))
            } else {
                UsbDac.ensure(host) { d ->
                    if (d != null) {
                        Player.reopenOutput(host)
                        toast(context.getString(R.string.pp_usb_reconnected))
                    } else {
                        toast(context.getString(R.string.pp_usb_permission_cancelled))
                    }
                }
            }
        }
        usbPresent = present
        usbKnown = true
        usbName = dev?.productName?.toString()?.ifEmpty { context.getString(R.string.pp_usb_dac_default) }
            ?: UsbAudio.device(host)?.let { UsbAudio.name(it) } ?: ""
        renderStrip()
    }

    private fun probeFormat() {
        val st = Player.stream ?: return
        if (st.url == probedUrl) return
        val url = st.url
        probedUrl = url
        audioInfo = null
        Player.sourceInfo = null
        renderStrip()
        Tasks.then(
            work = { AudioInfo.probe(url) },
            // 快速切歌时旧请求可能晚到，不能把上一首的规格贴到新歌上
            ok = { info ->
                if (probedUrl == url) {
                    audioInfo = info
                    Player.sourceInfo = info
                    renderStrip()
                }
            },
            fail = { if (probedUrl == url) renderStrip() }
        )
    }

    /** 一键切换 bit-perfect 直出（接了 USB DAC 就钉到它上面） */
    private fun toggleBitPerfect() {
        if (!Player.bitPerfect) {
            // 先拿 USB 权限：拿到后才可能用自带 UAC 驱动接管声卡
            UsbDac.ensure(host) { dev ->
                pendingReadyToast = true
                Player.setBitPerfect(true, host)
                toast(
                    if (dev != null) context.getString(
                        R.string.pp_taking_over_usb_dac,
                        dev.productName.toString().ifEmpty { context.getString(R.string.pp_usb_dac_default) }
                    )
                    else context.getString(R.string.pp_switching_exclusive_no_usb)
                )
                renderStrip()
                refreshBadge()
            }
        } else {
            Player.setBitPerfect(false, host)
            toast(context.getString(R.string.pp_direct_output_off))
            renderStrip()
            refreshBadge()
        }
    }

    /** Hi-Res 金标：选中 Hi-Res 且这条流确实是无损时才亮 */
    private fun refreshBadge() {
        val st = Player.stream
        val lossless = st == null || st.type.contains("flac", true) || st.br >= 900_000
        val ok = Prefs.quality == 3 && Player.maxLevel == 3 && lossless
        hiRes.visibility = if (ok) View.VISIBLE else View.GONE
    }

    /* ---------- 唱片直控 ---------- */

    override fun onScrubStart() {
        scrubbing = true
        scrubDegPerSec = 0f
        // 之前手动上下翻过歌词时，歌词会进入 3 秒"手动浏览"窗口、不跟进度走。
        // 用户这时开始拖唱盘，意图很明确：立刻恢复自动跟随。
        lyrics.resumeFollow()
        // 像 DJ 用手按住唱片：音乐停，但针还在槽里，先出声的是表面噪声
        Player.beginScrub(host)
        // 元数据时长兜底：刚切歌时 MediaPlayer.duration 可能还是 0
        val d = Player.duration.takeIf { it > 0 } ?: (Player.current()?.duration?.toInt() ?: 0)
        turntable.durationMs = d.coerceAtLeast(1).toLong()
    }

    override fun onScrubSpin(degPerSec: Float) {
        scrubDegPerSec = degPerSec
    }

    override fun onScrubTo(ms: Long) {
        // 爆豆密度由手指转速决定：擦得快就密集，慢慢挪就零星几声
        Player.scrubTo(ms.toInt(), scrubDegPerSec)
        refreshTime(ms)
    }

    override fun onScrubEnd(ms: Long) {
        scrubbing = false
        // 松手落针：回到手上的位置，原来在播就接着播
        Player.endScrub(host, ms.toInt())
        // 必须用指尖位置刷新：seek 是异步的，此刻 Player.position 还是"落针前"的旧值，
        // 直接 refreshTime() 会让歌词和进度条先跳回旧位置，等下一个 tick 才纠正回来。
        if (ms >= 0) refreshTime(ms) else refreshTime()
    }

    override fun onTap() {
        Player.toggle(host)
    }

    /** 长按唱片 = 进当前这首歌的专辑页（原来是左下角一枚专辑键，遮挡唱盘又难按） */
    override fun onLongPress() {
        openAlbum()
    }

    override fun onSwitch(dir: Int) {
        if (dir > 0) Player.next(host) else Player.prev(host)
    }

    /** 红心：需要登录 */
    private fun toggleLike() {
        val song = Player.current()
        if (song == null) {
            bgTip = false
            tip.text = context.getString(R.string.pp_play_song_first)
            tip.visibility = VISIBLE
            return
        }
        if (!Prefs.logged) {
            toast(context.getString(R.string.pp_login_required_like))
            host.show(3)
            return
        }
        if (!Likes.loaded) {
            Likes.ensure()
            toast(context.getString(R.string.pp_syncing_likes))
            return
        }
        Likes.toggle(song.id) { ok ->
            heart.liked = Likes.isLiked(song.id)
            if (ok) heart.popBeat() else toast(context.getString(R.string.pp_like_failed))
        }
    }

    /* ---------- 生命周期 ---------- */

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        loadLyrics()
        refresh()
    }

    override fun onShow() {
        Player.watch(watcher)
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        turntable.resumeSpin()
        // 上次没拿到歌词（lrcFor 被重置成 -1）时，进页面重试一次
        loadLyrics(force = lrcFor <= 0)
        refresh()
        // 从系统"允许后台运行"页面回来时，提示要立刻消失
        bgCheckedAt = SystemClock.uptimeMillis()
        refreshBgTip()
    }

    override fun onHide() {
        Player.unwatch(watcher)
        handler.removeCallbacks(ticker)
        turntable.pauseSpin()
        // 页面被切走时窗口未必派发 ACTION_CANCEL；不主动收尾会让
        // Player.scrubbing 永久为 true，回来后再 beginScrub 直接被挡掉。
        if (scrubbing) {
            scrubbing = false
            scrubDegPerSec = 0f
            Player.endScrub(host, -1)
            lyrics.resumeFollow()
        }
    }

    /* ---------- 刷新 ---------- */

    private fun loadLyrics(force: Boolean = false) {
        val song = Player.current() ?: return
        if (!force && song.id == lrcFor) return
        lrcFor = song.id
        val mine = song.id
        lyrics.emptyHint = context.getString(R.string.pp_lyrics_loading)
        lyrics.emptySub = ""
        lyrics.lines = emptyList()
        // 请求本身交给 LyricStore：Player 切歌时已经发过一次（后台也发），
        // 这里通常是直接命中缓存；失败/空结果时 [force] 允许重进页面再试。
        LyricStore.ensure(mine, force = force) { st ->
            if (mine != lrcFor) return@ensure
            when (st) {
                is LyricStore.State.Ready -> {
                    lyrics.emptyHint = ""
                    lyrics.emptySub = ""
                    lyrics.lines = st.lines
                    // 页面可见时优先校验一次当前行，避免沿用切歌前的旧行
                    lyrics.resumeFollow()
                }
                LyricStore.State.Empty -> {
                    lyrics.emptyHint = context.getString(R.string.pp_lyrics_empty)
                    lyrics.emptySub = context.getString(R.string.pp_lyrics_empty_sub)
                    lyrics.lines = emptyList()
                    // 不锁死：下次进页面 / 切回来还能再试一次
                    lrcFor = -1
                }
                LyricStore.State.Failed -> {
                    lyrics.emptyHint = context.getString(R.string.pp_lyrics_failed)
                    lyrics.emptySub = context.getString(R.string.pp_lyrics_failed_sub)
                    lyrics.lines = emptyList()
                    lrcFor = -1
                }
                LyricStore.State.Loading -> Unit
            }
        }
    }

    private fun refresh() {
        val song = Player.current()
        if (song == null) {
            lcd.title = context.getString(R.string.pp_standby)
            lcd.artist = ""
            lcd.track = 0
            lcd.position = 0
            lcd.total = 0
            lcd.playing = false
        } else {
            lcd.title = song.name
            lcd.artist = song.artist
            // 专辑内序号优先（专辑第 2 首 → TRACK 02），拿不到才退回队列位置
            lcd.track = Player.detail?.trackNo?.takeIf { it > 0 } ?: (Player.index + 1)
            lcd.playing = Player.playing
        }
        turntable.spin(Player.playing)
        // 没有封面时盘心显示当前歌名首字（绘制与淡入都在 TurntableView 内部）
        turntable.placeholder = song?.name?.firstOrNull()?.toString().orEmpty()
        val id = song?.id ?: -1L
        if (id != lastId) {
            lastId = id
            lastCover = ""
            loadLyrics()
        }
        // 封面：优先歌曲自带的图，其次专辑详情里的图；空则清空，避免残留上一首
        val raw = song?.pic?.takeIf { it.isNotEmpty() }
            ?: Player.detail?.albumPic?.takeIf { it.isNotEmpty() }
            ?: ""
        val coverUrl = pic(raw, 600)
        if (coverUrl != lastCover) {
            lastCover = coverUrl
            // 先清掉旧封面：新图是异步来的，不清会在抽纸动画里看到上一首的封面。
            turntable.cover = null
            if (coverUrl.isNotEmpty()) {
                val forId = song?.id ?: -1L
                Images.get(coverUrl, 600) { bmp ->
                    // 快速切歌时，旧请求的回调不能覆盖新封面
                    if (Player.current()?.id == forId) turntable.cover = bmp
                }
            }
        }
        refreshTime()
    }

    /** 播放中位置却长时间不动：说明 USB 传输停了（多半是后台被冻结） */
    private fun detectStall(ms: Long) {
        if (scrubbing) return
        // 只有直出通道会被系统冻结；MediaPlayer/网络缓冲造成的停顿不能误报成 USB 故障
        if (!Player.bitPerfect) {
            if (tipStall) hideStallTip()
            lastPosMs = ms
            posStuckAt = 0L
            return
        }
        val now = SystemClock.uptimeMillis()
        if (!Player.playing) {
            posStuckAt = 0L
            lastPosMs = ms
            if (tipStall) hideStallTip()
            return
        }
        if (ms == lastPosMs) {
            if (posStuckAt == 0L) posStuckAt = now
            else if (now - posStuckAt > 1200L && !tipStall) showStallTip()
        } else {
            posStuckAt = 0L
            lastPosMs = ms
            if (tipStall) hideStallTip()
        }
    }

    private fun showStallTip() {
        tipStall = true
        bgTip = false
        tip.setOnClickListener(null)
        tip.isClickable = false
        tip.setTextColor(0xFF8A6D3B.toInt())
        tip.text = context.getString(R.string.pp_usb_paused_stall)
        tip.visibility = VISIBLE
    }

    private fun hideStallTip() {
        tipStall = false
        hideTip()
    }

    /** UAC 直出时若还没加入电池优化白名单，给个可点击的提示 */
    private fun refreshBgTip() {
        val need = Player.bitPerfect && Player.uacActive && BugLog.isBatteryRestricted()
        if (!need) {
            if (bgTip) {
                bgTip = false
                if (tip.visibility == VISIBLE) tip.visibility = GONE
            }
            return
        }
        if (bgTip) return                 // 已经在提示，不必每轮重设一遍文本
        if (tip.visibility == VISIBLE) return   // 别的提示（错误 / 卡顿）正占着，不抢
        bgTip = true
        tipStall = false
        tip.setTextColor(0xFF8A6D3B.toInt())
        tip.text = context.getString(R.string.pp_bg_frozen_tip)
        tip.isClickable = true
        tip.setOnClickListener { openPowerSettings() }
        tip.visibility = VISIBLE
    }

    /** 收起 tip（任何来源的提示都走这里，顺手把"后台提示"的标记清掉） */
    private fun hideTip() {
        bgTip = false
        if (tip.visibility == VISIBLE) tip.visibility = GONE
    }

    @SuppressLint("BatteryLife") // 产品必需：UAC 直出需引导用户放行电池优化（非 Play 分发）
    private fun openPowerSettings() {
        val pkg = "package:" + host.packageName
        try {
            host.startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse(pkg))
            )
        } catch (t: Throwable) {
            try {
                host.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse(pkg))
                )
            } catch (e: Throwable) {
                toast(context.getString(R.string.pp_bg_permission_toast))
            }
        }
    }

    private fun refreshTime(msOverride: Long = -1L) {
        val song = Player.current()
        if (song == null) {
            // 待机文案由 refresh() 统一设置，这里别覆盖
            return
        }
        val ms = if (msOverride >= 0) msOverride else Player.position.toLong()
        detectStall(ms)
        val d = Player.duration
        // MediaPlayer 还没 prepared 时用歌曲元数据兜底，总时长不会一直显示 --:--
        val total = if (d > 0) d.toLong() else song.duration
        lcd.position = ms
        lcd.total = total
        // 唱臂随音槽由外向内移动（真机就是这样，只是慢得几乎看不出）
        turntable.setProgress(ms, total)
        lcd.playing = Player.playing
        lyrics.progress(ms)
        probeFormat()
        checkUsb()
        val maxLv = Player.maxLevel
        if (wheel.maxIndex != maxLv) wheel.maxIndex = maxLv
        val eff = Prefs.quality.coerceAtMost(maxLv)
        if (wheel.index != eff) wheel.index = eff
        // 本地文件音质由文件本身决定，拨轮无意义：锁掉并置灰（仍显示文件档位）
        val isLocal = song?.isLocal == true
        if (wheel.locked != isLocal) wheel.locked = isLocal
        refreshBadge()
        val liked = Likes.isLiked(song.id)
        if (heart.liked != liked) heart.liked = liked
    }
}

/**
 * 唱盘容器。
 *
 * 红心 / Hi-Res 金标原来按 FrameLayout 的 gravity 贴在**容器**四角。
 * 横屏时左栏比唱盘宽得多（唱盘受高度限制），角标就飘在两块空地上，
 * 看着像放错了位置。这里改成在 onLayout 里按**唱盘本体**的实际边界摆放，
 * 无论唱盘多大、容器多宽，角标都咬在唱盘边缘那一圈上。
 */
private class DeckFrame(context: android.content.Context) : FrameLayout(context) {
    var platter: TurntableView? = null
    var badgeTopStart: View? = null
    var badgeBottomEnd: View? = null

    /**
     * 唱盘水平居中的目标 x（相对本容器左边，px）。返回 <= 0 表示按容器居中。
     *
     * 横屏要"相对规格条居中"：银色规格条在控制条里偏左（拨轮占了行首），
     * 唱盘如果按容器居中，看起来就偏右。给它一条竖线，唱盘圆心落到这条线上。
     */
    var specCenterX: () -> Float = { -1f }

    /**
     * 唱盘直径在这里定，而不是在页面里按屏幕参数推算。
     *
     * 横屏时左栏是 MATCH_PARENT，高度 spec 是 EXACTLY —— 于是「左栏短边」就是
     * 唱盘能吃到的最大边长，直接用它当上限，唱盘必然填满这一栏。
     * 竖屏 deck 是 WRAP_CONTENT（高度由唱盘决定），spec 是 AT_MOST，
     * 所以只认 EXACTLY：竖屏继续走 PlayerPage.deckCapDp 的按屏宽比例。
     *
     * 放在 onMeasure 里而不是「布局完再 requestLayout 修正」：后者要靠第二趟
     * 测量才生效，而子 View 的 spec 没变时框架会跳过重测量，改不动。
     */
    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val w = android.view.View.MeasureSpec.getSize(wSpec)
        val h = android.view.View.MeasureSpec.getSize(hSpec)
        if (w > 0 && h > 0 &&
            android.view.View.MeasureSpec.getMode(hSpec) == android.view.View.MeasureSpec.EXACTLY
        ) {
            platter?.maxSizeDp = min(w, h) / resources.displayMetrics.density
        }
        super.onMeasure(wSpec, hSpec)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val p = platter ?: return
        if (p.width <= 0 || p.height <= 0) return
        alignToSpec(p)
        // 唱盘是正方形 View，盘面是它的内切圆
        val cx = p.left + p.width / 2f
        val cy = p.top + p.height / 2f
        val rad = min(p.width, p.height) / 2f
        place(badgeTopStart, cx, cy, rad, -1, -1)
        // 金标换成 36dp 的方标后，角在 45° 方向上的投影比原来的长条短，
        // 不额外外推就会压到盘沿，所以多让出 9dp
        place(badgeBottomEnd, cx, cy, rad, 1, 1, dp(9f).toFloat())
    }

    /**
     * 把唱盘水平挪到 [specCenterX] 这条竖线上（横屏"相对规格条居中"）。
     *
     * 目标值是按 dp 定出来的（拨轮宽 + 间距 + 规格条一半），**不依赖**规格条
     * 此刻是否已经布局完 —— 左栏里 deck 排在控制条之前，onLayout 时规格条
     * 还停在 0 位。所以这里只做一次子 View 的 layout，不动 measure。
     */
    private fun alignToSpec(p: TurntableView) {
        val target = specCenterX()
        if (target <= 0f) return
        val maxLeft = (width - paddingRight - p.width).coerceAtLeast(0)
        val x0 = (target - p.width / 2f + 0.5f).toInt().coerceIn(0, maxLeft)
        if (p.left != x0) p.layout(x0, p.top, x0 + p.width, p.bottom)
    }

    /**
     * 把角标摆到**盘面之外**：沿 45° 对角线推到半径以外；推不出去（竖屏没有留白）
     * 就夹回容器可见区，退化成贴着盘角。
     *
     * v5.6 是按唱盘方框的**角**摆的 —— 唱盘一放大，红心和金标就正压在唱片、
     * 甚至压在唱臂上。角标属于"面板上的零件"，不该盖住盘面。
     */
    private fun place(v: View?, cx: Float, cy: Float, rad: Float, sx: Int, sy: Int, extraOut: Float = 0f) {
        if (v == null || v.visibility == GONE) return
        if (v.width <= 0 || v.height <= 0) return
        val want = rad + maxOf(v.width, v.height) / 2f + extraOut   // 整枚角标都在盘外
        val k = 0.7071f                                  // 1/√2：沿对角线分解
        val pad = dp(2f).toFloat()
        val mx = (cx + sx * want * k).coerceIn(
            paddingLeft + pad + v.width / 2f,
            (width - paddingRight - pad - v.width / 2f)
        )
        val my = (cy + sy * want * k).coerceIn(
            paddingTop + pad + v.height / 2f,
            (height - paddingBottom - pad - v.height / 2f)
        )
        val x0 = (mx - v.width / 2f + 0.5f).toInt()
        val y0 = (my - v.height / 2f + 0.5f).toInt()
        v.layout(x0, y0, x0 + v.width, y0 + v.height)
    }
}
