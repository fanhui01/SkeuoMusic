package com.skeuo.music.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.skeuo.music.BuildConfig
import com.skeuo.music.R
import com.skeuo.music.player.Player
import com.skeuo.music.util.Prefs
import com.skeuo.music.util.BugLog
import com.skeuo.music.util.toast
import com.skeuo.music.util.UsbAudio
import com.skeuo.music.util.dp
import com.skeuo.music.util.sp
import kotlin.math.min

/**
 * 设置页：外观 / 曲库与存储 / 播放与输出 / 独占与音量，四组从上到下。
 *
 * 三套皮肤共用同一套网格：行高 52dp、左右边距 16dp、图标一律 20dp、
 * 值一律右对齐。只换画法，不换位置——所以切换主题时页面不会"跳"。
 */
@SuppressLint("ViewConstructor") // 纯代码构造，无布局 XML
class SettingsPage(private val host: MainActivity) : LinearLayout(host), SkeuoPage {

    private val handler = Handler(Looper.getMainLooper())

    /* 必须在 init 之前创建：init 里就会构建状态区 */
    private val rows = ArrayList<StatusRow>(4)
    private var head: StatusHead? = null

    /* 同上：构建睡眠定时那一行时就要往里塞按钮 */
    private val sleepButtons = ArrayList<SkeuButton>()
    private val sleepMins = intArrayOf(0, 30, 60, 90)

    /* 状态栏歌词：开 / 关 */
    private val lyricButtons = ArrayList<SkeuButton>()
    private var lyricHint: TextView? = null

    /* 缓存：总开关 / 保留天数 / 容量上限，三组按钮各自维护选中态 */
    private val cacheToggleButtons = ArrayList<SkeuButton>()
    private val cacheDayButtons = ArrayList<SkeuButton>()
    private val cacheCapButtons = ArrayList<SkeuButton>()
    private val cacheDayValues = intArrayOf(0, 1, 3, 7, 30)
    private val cacheCapValues = intArrayOf(512, 1024, 2048, 4096)
    private var cacheStatus: StatusRow? = null
    private var cacheHint: TextView? = null

    /* 纯本地模式：开关 / 曲库状态 */
    private val localToggleButtons = ArrayList<SkeuButton>()
    private var localStatus: StatusRow? = null
    private var localHint: TextView? = null

    /** 统一图标尺寸：页面上所有图标都是这个大小 */
    private val iconSize = 20f

    private val ticker = object : Runnable {
        override fun run() {
            refreshStatus()
            // 缓存占用要跟着播放"动"起来：每 5 秒扫一次目录就够了。
            // 每秒扫等于每秒 stat 一遍目录，纯属浪费电量。
            if (++cacheTick % 5 == 0) refreshCache()
            handler.postDelayed(this, 1000)
        }
    }

    private var cacheTick = 0

    init {
        orientation = VERTICAL
        background = if (Skin.aqua) Skin.steelPlate(host) else android.graphics.drawable.ColorDrawable(Skin.PAPER)
        setPadding(dp(16f), 0, dp(16f), 0)
        // 标题与返回都在顶部标题条上（NavBar），页面里直接进内容，不再叠第二层"设置"
        addView(buildScroll(), LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }

    /* ---------------- 骨架 ---------------- */

    private fun buildScroll(): View {
        val wrap = LinearLayout(host).apply { orientation = VERTICAL }
        val scroll = ScrollView(host).apply { isVerticalScrollBarEnabled = false }
        val col = LinearLayout(host).apply {
            orientation = VERTICAL
            setPadding(0, dp(10f), 0, dp(16f))
        }
        scroll.addView(col, ViewGroup.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // 外观：主题卡 / 跟随系统 / 强调色是同一件事的三层，共用一个分组标题。
        // 不再为强调色单开一条 caption——六个圆点自解释，多一条标题只会和主题平级抢注意力。
        col.addView(caption(context.getString(R.string.settings_caption_appearance)))
        col.addView(buildThemeRow(), LayoutParams(LayoutParams.MATCH_PARENT, dp(104f)))
        col.addView(buildFollowSystemRow(), LayoutParams(LayoutParams.MATCH_PARENT, dp(40f)))
        col.addView(buildAccentRow(), LayoutParams(LayoutParams.MATCH_PARENT, dp(52f)).apply {
            topMargin = dp(Design.Space.S)
        })

        // 曲库与存储：纯本地模式决定整个 App 的数据来源，放在这一组最前；
        // 下载 / 缓存都是它的下游，同组内不再各挂一条同级标题。
        col.addView(caption(context.getString(R.string.settings_caption_library_storage)))
        col.addView(buildLocalCard(), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        // 下载行自带"已下载"标签，够清楚了：删掉独立的"下载"caption，
        // 只用一点上间距和上面的本地模式卡分开。
        col.addView(buildDownloadRow(), LayoutParams(LayoutParams.MATCH_PARENT, dp(44f)).apply {
            topMargin = dp(10f)
        })
        // 明确的落盘位置：用户能直接在文件管理器/车载 U 盘里按专辑找到歌
        col.addView(TextView(host).apply {
            text = context.getString(R.string.settings_storage_hint)
            textSize = 10.5f
            setTextColor(Skin.TEXT_TERTIARY)
            setPadding(dp(2f), dp(4f), dp(2f), 0)
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        col.addView(buildCacheCard(), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(Design.Space.M)
        })

        // 播放与输出：睡眠定时与状态栏歌词都是"播放/输出"的附属开关。
        // 仍排在独占卡片之前：独占那五行属于排障信息，不该占着首屏。
        col.addView(caption(context.getString(R.string.settings_caption_playback_output)))
        col.addView(buildSleepRow(), LayoutParams(LayoutParams.MATCH_PARENT, dp(44f)))
        col.addView(buildLyricRow(), LayoutParams(LayoutParams.MATCH_PARENT, dp(44f)))
        lyricHint = TextView(host).apply {
            textSize = 10.5f
            setTextColor(Skin.TEXT_TERTIARY)
            setPadding(dp(2f), dp(4f), dp(2f), 0)
        }
        col.addView(lyricHint, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        refreshLyric()

        // 独占与音量：状态卡只报"现在走哪条路"，软件音量只对这条路生效，放一组才读得通
        col.addView(caption(context.getString(R.string.settings_caption_exclusive_volume)))
        col.addView(buildStatusCard(), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        col.addView(buildVolumeRow(), LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        wrap.addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        // 版本号固定贴底，而不是跟在内容后面：内容不满一屏时它会浮在半空，看着像没排完
        wrap.addView(TextView(host).apply {
            text = context.getString(R.string.settings_version_format, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
            textSize = 10.5f
            gravity = Gravity.CENTER
            setTextColor(Skin.TEXT_TERTIARY)
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8f)
            bottomMargin = dp(16f)
        })
        return wrap
    }

    /** 睡眠定时：关 / 30 / 60 / 90 分钟。选中档位用主按钮样式，一眼看出还开着 */
    private fun buildSleepRow(): View {
        val row = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // 和下面"状态栏歌词"同一套版式：左标签、右控件，避免只剩一排没头没脑的按钮
        row.addView(TextView(host).apply {
            text = context.getString(R.string.settings_sleep_timer)
            textSize = 12.5f
            setTextColor(Skin.TEXT_PRIMARY)
        }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        val labels = arrayOf(
            context.getString(R.string.settings_off),
            context.getString(R.string.settings_sleep_30),
            context.getString(R.string.settings_sleep_60),
            context.getString(R.string.settings_sleep_90)
        )
        labels.forEachIndexed { i, label ->
            val b = SkeuButton(host).apply {
                text = label
                textSizeSp = 12f
                radiusDp = 10f
                onClick = {
                    Player.setSleepTimer(sleepMins[i])
                    toast(
                        if (sleepMins[i] == 0) context.getString(R.string.settings_toast_sleep_cancelled)
                        else context.getString(R.string.settings_toast_sleep_minutes, sleepMins[i])
                    )
                    refreshSleep()
                }
            }
            sleepButtons.add(b)
            row.addView(b, LayoutParams(dp(42f), dp(30f)).apply {
                if (i > 0) marginStart = dp(8f)
            })
        }
        refreshSleep()
        return row
    }

    private lateinit var dlRow: StatusRow

    /** 下载：显示已下载数量与占用，右侧一键清空 */
    private fun buildDownloadRow(): View {
        val row = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        dlRow = StatusRow(host, context.getString(R.string.settings_downloaded_label))
        row.addView(dlRow, LayoutParams(0, dp(40f), 1f))
        val clear = SkeuButton(host).apply {
            text = context.getString(R.string.settings_clear)
            textSizeSp = 12f
            radiusDp = 10f
            danger = true
            var armed = false
            val reset = Runnable {
                armed = false
                text = context.getString(R.string.settings_clear)
                invalidate()
            }
            onClick = {
                // 误触一次就永久删掉公共 Music/唱机 里的全部文件，代价太大。
                // 第一次点只进入"确认"态，3 秒内再点一次才真的删。
                if (!armed) {
                    armed = true
                    text = context.getString(R.string.settings_confirm_question)
                    invalidate()
                    postDelayed(reset, 3000L)
                } else {
                    armed = false
                    removeCallbacks(reset)
                    text = context.getString(R.string.settings_clear)
                    invalidate()
                    // clearAll() 是 MediaStore 批量 delete（Q+）或递归删目录（8/9），
                    // 都是同步 IO：几十首以上就会卡住 UI 线程，上百首直接 ANR。走后台。
                    com.skeuo.music.util.Tasks.then(
                        work = { com.skeuo.music.util.Download.clearAll() },
                        ok = { n ->
                            if (n < 0) {
                                toast(context.getString(R.string.settings_toast_cleanup_failed_keep))
                            } else {
                                toast(
                                    if (n > 0) context.getString(R.string.settings_toast_cleared_files, n)
                                    else context.getString(R.string.settings_toast_no_files)
                                )
                            }
                            refreshDownload()
                        },
                        fail = { toast(context.getString(R.string.settings_toast_cleanup_failed)) }
                    )
                }
            }
        }
        row.addView(clear, LayoutParams(dp(62f), dp(34f)))
        refreshDownload()
        return row
    }

    private fun refreshDownload() {
        if (!::dlRow.isInitialized) return
        // 列表要在后台查（Android 10+ 是 ContentResolver 查询），别卡在 UI 线程上
        com.skeuo.music.util.Tasks.then(
            work = { com.skeuo.music.util.Download.list() },
            ok = { list ->
                if (!::dlRow.isInitialized) return@then
                val mb = list.sumOf { it.size } / (1024.0 * 1024.0)
                dlRow.value = if (list.isEmpty()) context.getString(R.string.settings_download_zero)
                else context.getString(
                    R.string.settings_download_summary,
                    list.size,
                    String.format(java.util.Locale.US, "%.1f", mb)
                )
            },
            fail = { }
        )
    }

    /**
     * 状态栏歌词开关。
     *
     * 走的是 Flyme 私有机制（媒体通知的 ticker + 私有 flags），系统级能力，
     * 其它机型没有对应通道，所以这里如实标注"仅魅族可用"，不做假开关。
     */
    /**
     * 纯本地模式卡片。
     *
     * 开关翻转会立刻走 MainActivity.onLocalModeChanged 清空播放队列，
     * 避免「我的」已换成专辑列表、唱机却还在播上一模式的在线歌。
     */
    private fun buildLocalCard(): View {
        val col = LinearLayout(host).apply {
            orientation = VERTICAL
            background = Skin.infoPlate(host, 14f)
            setPadding(dp(12f), dp(6f), dp(12f), dp(10f))
        }
        val head = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(host).apply {
            text = context.getString(R.string.settings_local_mode)
            textSize = 12.5f
            setTextColor(Skin.TEXT_PRIMARY)
        }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        listOf(context.getString(R.string.settings_on) to true, context.getString(R.string.settings_off) to false).forEachIndexed { i, (label, on) ->
            val b = SkeuButton(host).apply {
                text = label
                textSizeSp = 12f
                radiusDp = 10f
                onClick = {
                    if (Prefs.localMode != on) {
                        Prefs.localMode = on
                        host.onLocalModeChanged()
                        toast(if (on) context.getString(R.string.settings_toast_local_on) else context.getString(R.string.settings_toast_local_off))
                        if (on) {
                            if (Prefs.localRootUri.isEmpty()) {
                                toast(context.getString(R.string.settings_toast_pick_song_folder))
                                host.pickLocalFolder()
                            } else {
                                rescanLocal()
                            }
                        }
                        refreshLocal()
                    }
                }
            }
            localToggleButtons.add(b)
            head.addView(b, LayoutParams(dp(44f), dp(30f)).apply { if (i > 0) marginStart = dp(8f) })
        }
        col.addView(head, LayoutParams(LayoutParams.MATCH_PARENT, dp(44f)))

        val row = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(SkeuButton(host).apply {
            text = context.getString(R.string.settings_choose_folder)
            textSizeSp = 11.5f
            radiusDp = 9f
            onClick = { host.pickLocalFolder() }
        }, LayoutParams(0, dp(32f), 1f))
        row.addView(SkeuButton(host).apply {
            text = context.getString(R.string.settings_rescan)
            textSizeSp = 11.5f
            radiusDp = 9f
            onClick = { rescanLocal() }
        }, LayoutParams(0, dp(32f), 1f).apply { marginStart = dp(8f) })
        col.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, dp(36f)).apply { topMargin = dp(4f) })

        val st = StatusRow(host, context.getString(R.string.settings_local_library))
        localStatus = st
        col.addView(st, LayoutParams(LayoutParams.MATCH_PARENT, dp(40f)))
        localHint = TextView(host).apply {
            textSize = 10.5f
            setTextColor(Skin.TEXT_TERTIARY)
            setPadding(dp(2f), dp(4f), dp(2f), 0)
        }
        col.addView(localHint, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        refreshLocal()
        return col
    }

    private fun rescanLocal() {
        val raw = Prefs.localRootUri
        if (raw.isEmpty()) { toast(context.getString(R.string.settings_toast_choose_folder_first)); return }
        if (com.skeuo.music.util.LocalLibrary.isScanning()) return
        toast(context.getString(R.string.settings_toast_scanning))
        com.skeuo.music.util.LocalLibrary.scan(host, android.net.Uri.parse(raw)) { n, err ->
            if (n >= 0) toast(context.getString(R.string.settings_toast_local_scanned, n))
            else toast(
                context.getString(
                    R.string.settings_toast_scan_failed,
                    err ?: context.getString(R.string.settings_unknown_reason)
                )
            )
            refreshLocal()
            (host.page(3) as? LoginPage)?.refreshForMode()
        }
    }

    /** 公开给 Activity：选完文件夹 / 扫描完成后回刷状态 */
    fun refreshLocal() {
        val on = Prefs.localMode
        localToggleButtons.forEachIndexed { i, b -> b.primary = (i == 0) == on; b.invalidate() }
        val (albums, songs) = com.skeuo.music.util.LocalLibrary.count()
        localStatus?.value = if (albums == 0) context.getString(R.string.settings_not_scanned)
        else context.getString(R.string.settings_local_summary, albums, songs)
        localHint?.text = when {
            !on -> context.getString(R.string.settings_local_hint_off)
            Prefs.localRootUri.isEmpty() -> context.getString(R.string.settings_local_hint_no_folder)
            else -> context.getString(R.string.settings_local_hint_on)
        }
    }

    /**
     * 缓存卡片：一个总开关 + 两条淘汰规则 + 一行占用。
     *
     * 三条规则**各管一段、互不替代**，所以界面上直接把关系写出来：
     * 天数到 → 清；容量满 → 按"最久没听"清；正在播 / 已预取的不清。
     * 用户不需要自己去猜"两个都设了会怎样"。
     */
    private fun buildCacheCard(): View {
        val col = LinearLayout(host).apply { orientation = VERTICAL }

        // ① 总开关
        val head = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(TextView(host).apply {
            text = context.getString(R.string.settings_cache_to_device)
            textSize = 12.5f
            setTextColor(Skin.TEXT_PRIMARY)
        }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        listOf(context.getString(R.string.settings_on) to true, context.getString(R.string.settings_off) to false).forEachIndexed { i, (label, on) ->
            val b = SkeuButton(host).apply {
                text = label
                textSizeSp = 12f
                radiusDp = 10f
                onClick = {
                    Prefs.cacheEnabled = on
                    toast(if (on) context.getString(R.string.settings_toast_cache_on) else context.getString(R.string.settings_toast_cache_off))
                    // 关掉就把已下的清走：用户点"关"就是不想再让它占空间。
                    // 走后台——目录里可能上百个文件，同步删会卡 UI。
                    if (!on) {
                        com.skeuo.music.util.Tasks.then(
                            work = { com.skeuo.music.player.AudioCache.clearAll() },
                            ok = { n ->
                                if (n > 0) toast(context.getString(R.string.settings_toast_cache_cleared, n))
                                refreshCache()
                            },
                            fail = { refreshCache() }
                        )
                    }
                    refreshCache()
                }
            }
            cacheToggleButtons.add(b)
            head.addView(b, LayoutParams(dp(44f), dp(30f)).apply {
                if (i > 0) marginStart = dp(8f)
            })
        }
        col.addView(head, LayoutParams(LayoutParams.MATCH_PARENT, dp(44f)))

        // ② 保留天数（0 = 不限，只受容量约束；不是"关闭缓存"）
        col.addView(
            cacheChooser(
                context.getString(R.string.settings_keep_days),
                cacheDayValues.map {
                    if (it == 0) context.getString(R.string.settings_unlimited)
                    else context.getString(R.string.settings_days_format, it)
                },
                cacheDayButtons
            ) { idx ->
                Prefs.cacheDays = cacheDayValues[idx]
                toast(
                    if (cacheDayValues[idx] == 0) context.getString(R.string.settings_toast_cache_days_unlimited)
                    else context.getString(R.string.settings_toast_cache_days_expire, cacheDayValues[idx])
                )
                refreshCache()
            },
            LayoutParams(LayoutParams.MATCH_PARENT, dp(40f))
        )

        // ③ 容量上限
        col.addView(
            cacheChooser(
                context.getString(R.string.settings_capacity),
                cacheCapValues.map {
                    if (it >= 1024) context.getString(R.string.settings_capacity_g, it / 1024)
                    else context.getString(R.string.settings_capacity_m, it)
                },
                cacheCapButtons
            ) { idx ->
                Prefs.cacheMaxMb = cacheCapValues[idx]
                toast(context.getString(R.string.settings_toast_cache_max_mb, cacheCapValues[idx]))
                refreshCache()
            },
            LayoutParams(LayoutParams.MATCH_PARENT, dp(40f))
        )

        // ④ 占用 + 清空
        val tail = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val st = StatusRow(host, context.getString(R.string.settings_cached_label))
        cacheStatus = st
        tail.addView(st, LayoutParams(0, dp(40f), 1f))
        tail.addView(SkeuButton(host).apply {
            text = context.getString(R.string.settings_clear)
            textSizeSp = 12f
            radiusDp = 10f
            danger = true
            onClick = {
                com.skeuo.music.util.Tasks.then(
                    work = {
                        // 用户点"清空缓存"指的是整个 cacheDir 里能重建的东西：
                        // 音频、歌词、图片。只清音频会留下歌词和头像孤儿文件，
                        // 也会让"已清空"的提示与真实占用不符。
                        com.skeuo.music.player.AudioCache.clearAll() +
                            com.skeuo.music.player.LyricStore.clearDisk() +
                            runCatching {
                                com.skeuo.music.util.Images.clearDisk()
                                1
                            }.getOrDefault(0)
                    },
                    ok = { n ->
                        toast(
                            if (n > 0) context.getString(R.string.settings_toast_cache_cleared, n)
                            else context.getString(R.string.settings_toast_no_cache)
                        )
                        refreshCache()
                    },
                    fail = { toast(context.getString(R.string.settings_toast_cleanup_failed)) }
                )
            }
        }, LayoutParams(dp(62f), dp(34f)))
        col.addView(tail, LayoutParams(LayoutParams.MATCH_PARENT, dp(44f)))

        cacheHint = TextView(host).apply {
            textSize = 10.5f
            setTextColor(Skin.TEXT_TERTIARY)
            setPadding(dp(2f), dp(4f), dp(2f), 0)
        }
        col.addView(cacheHint, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        refreshCache()
        return col
    }

    /** 一行"标签 + 若干等宽档位按钮"，选中态由 [refreshCache] 统一刷 */
    private fun cacheChooser(
        label: String,
        labels: List<String>,
        buttons: MutableList<SkeuButton>,
        onPick: (Int) -> Unit
    ): View {
        val row = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(TextView(host).apply {
            text = label
            textSize = 12.5f
            setTextColor(Skin.TEXT_PRIMARY)
        }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        labels.forEachIndexed { i, text ->
            val b = SkeuButton(host).apply {
                this.text = text
                textSizeSp = 11.5f
                radiusDp = 10f
                onClick = {
                    // 缓存关着时点档位：顺手打开，别让用户改了个不生效的参数
                    if (!Prefs.cacheEnabled) {
                        Prefs.cacheEnabled = true
                        toast(context.getString(R.string.settings_toast_cache_on))
                    }
                    onPick(i)
                }
            }
            buttons.add(b)
            row.addView(b, LayoutParams(dp(48f), dp(28f)).apply {
                if (i > 0) marginStart = dp(6f)
            })
        }
        return row
    }

    private fun refreshCache() {
        val on = Prefs.cacheEnabled
        cacheToggleButtons.forEachIndexed { i, b ->
            b.primary = (i == 0) == on
            b.invalidate()
        }
        cacheDayButtons.forEachIndexed { i, b ->
            b.primary = Prefs.cacheDays == cacheDayValues[i]
            b.alpha = if (on) 1f else 0.45f
            b.invalidate()
        }
        cacheCapButtons.forEachIndexed { i, b ->
            b.primary = Prefs.cacheMaxMb == cacheCapValues[i]
            b.alpha = if (on) 1f else 0.45f
            b.invalidate()
        }
        // 把"为什么没缓存"直接写在页面上：最常见的原因不是坏了，而是当前音质是有损，
        // 走的是 MediaPlayer，拿不到字节流——那条路本来就不接缓存。
        val q = Prefs.quality
        val tip = when {
            !on -> context.getString(R.string.settings_cache_hint_off)
            q < 2 -> context.getString(R.string.settings_cache_hint_lossy, qualityName(q))
            else -> context.getString(R.string.settings_cache_hint_on, qualityName(q))
        }
        cacheHint?.text = buildString {
            append(context.getString(R.string.settings_cache_hint_rules))
            append("\n")
            append(tip)
            append("\n")
            val dir = java.io.File(com.skeuo.music.App.ctx.cacheDir, "audio").absolutePath
            append(context.getString(R.string.settings_cache_dir_hint, dir))
        }

        val st = cacheStatus ?: return
        if (!on) {
            st.value = context.getString(R.string.settings_cache_status_off)
            return
        }
        // 扫描目录要 stat 一遍，几十个文件而已，但还是在后台做，别占着 UI 线程
        com.skeuo.music.util.Tasks.then(
            work = {
                val n = com.skeuo.music.player.AudioCache.count()
                val mb = com.skeuo.music.player.AudioCache.bytes() / (1024.0 * 1024.0)
                n to mb
            },
            ok = { (n, mb) ->
                val cap = Prefs.cacheMaxMb
                val capText = if (cap >= 1024) context.getString(R.string.settings_capacity_gb, cap / 1024)
                else context.getString(R.string.settings_capacity_mb, cap)
                st.value = if (n == 0) context.getString(R.string.settings_cache_usage_zero, capText)
                else context.getString(
                    R.string.settings_cache_usage,
                    n,
                    String.format(java.util.Locale.US, "%.1f", mb),
                    capText
                )
            },
            fail = { st.value = context.getString(R.string.settings_dash) }
        )
    }

    private fun qualityName(q: Int): String = when (q) {
        0 -> context.getString(R.string.settings_quality_standard)
        1 -> context.getString(R.string.settings_quality_high)
        2 -> context.getString(R.string.settings_quality_lossless)
        else -> context.getString(R.string.settings_quality_hires)
    }

    private fun buildLyricRow(): View {
        val row = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(TextView(host).apply {
            text = context.getString(R.string.settings_lyric_bar)
            textSize = 12.5f
            setTextColor(Skin.TEXT_PRIMARY)
        }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        listOf(context.getString(R.string.settings_on) to true, context.getString(R.string.settings_off) to false).forEachIndexed { i, (label, on) ->
            val b = SkeuButton(host).apply {
                text = label
                textSizeSp = 12f
                radiusDp = 10f
                onClick = {
                    Prefs.lyricBar = on
                    refreshLyric()
                    // 立刻让通知重建一次：关掉要把已挂上的歌词摘掉，
                    // 打开要让通知重新带上 Flyme 的"常显 ticker"标志
                    if (com.skeuo.music.player.Player.current() != null) {
                        try {
                            host.startService(
                                android.content.Intent(host, com.skeuo.music.player.PlaybackService::class.java)
                            )
                        } catch (t: Throwable) {
                        }
                    }
                    toast(if (on) context.getString(R.string.settings_toast_lyric_on) else context.getString(R.string.settings_toast_lyric_off))
                }
            }
            lyricButtons.add(b)
            row.addView(b, LayoutParams(dp(44f), dp(30f)).apply {
                if (i > 0) marginStart = dp(8f)
            })
        }
        return row
    }

    private fun refreshLyric() {
        val on = Prefs.lyricBar
        lyricButtons.forEachIndexed { i, b ->
            b.primary = (i == 0) == on
            b.invalidate()
        }
        val flyme = com.skeuo.music.player.StatusBarLyric.isFlyme()
        lyricHint?.text = if (flyme) {
            context.getString(R.string.settings_lyric_hint_flyme)
        } else {
            context.getString(R.string.settings_lyric_hint_non_flyme)
        }
    }

    private fun refreshSleep() {
        val cur = Player.sleepMinutes
        sleepButtons.forEachIndexed { i, b ->
            b.primary = cur == sleepMins[i]
            b.invalidate()
        }
    }

    /**
     * 分组标题。
     *
     * 12sp + 0.06 字距，颜色退到三级文字：标题要比正文"轻"，
     * 靠上下 24 / 8 的间距分组，而不是靠字号和全大写去喊。
     * 中文标题只写词组（外观 / 曲库与存储），不加装饰性符号。
     */
    private fun caption(text: String): TextView = TextView(host).apply {
        this.text = text
        textSize = Design.Type.BODY_S
        letterSpacing = 0.06f
        setTextColor(Skin.TEXT_TERTIARY)
        setPadding(dp(2f), dp(Design.Space.XL), dp(2f), dp(Design.Space.S))
    }

    private fun divider(): View = object : View(host) {
        private val p = Paint()

        override fun onDraw(c: Canvas) {
            if (Skin.aqua) {
                p.color = 0x33000000
                c.drawRect(0f, 0f, width.toFloat(), dp(0.8f).toFloat(), p)
                p.color = 0x66FFFFFF
                c.drawRect(0f, dp(0.8f).toFloat(), width.toFloat(), dp(1.6f).toFloat(), p)
            } else {
                p.color = Skin.HAIRLINE
                c.drawRect(0f, 0f, width.toFloat(), dp(1f).toFloat(), p)
            }
        }
    }.apply { layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, dp(2f)) }

    /** 主题跟随系统深色：开则深色档由 UiMode 决定，三张卡的高亮也跟着变 */
    private fun buildFollowSystemRow(): View {
        val row = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(TextView(host).apply {
            text = context.getString(R.string.settings_follow_system_dark)
            textSize = 12.5f
            setTextColor(Skin.TEXT_PRIMARY)
        }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        val buttons = ArrayList<SkeuButton>()
        listOf(context.getString(R.string.settings_on) to true, context.getString(R.string.settings_off) to false).forEachIndexed { i, (label, on) ->
            val b = SkeuButton(host).apply {
                text = label
                textSizeSp = 12f
                radiusDp = 10f
                onClick = {
                    if (Prefs.themeFollowSystem != on) {
                        Prefs.themeFollowSystem = on
                        Skin.resetCache()
                        host.recreateWithFade()
                    }
                }
            }
            buttons.add(b)
            row.addView(b, LayoutParams(dp(44f), dp(30f)).apply { if (i > 0) marginStart = dp(8f) })
        }
        fun sync() {
            buttons[0].primary = Prefs.themeFollowSystem
            buttons[1].primary = !Prefs.themeFollowSystem
        }
        sync()
        return row
    }

    /* ---------------- 主题：三张等宽预览卡 ---------------- */

    private fun buildThemeRow(): View {
        val row = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        // 三套皮肤：拟物（灰蓝）、纸白、深色；深色下 LCD 用琥珀
        val items = arrayOf(
            Triple(
                Skin.THEME_AQUA,
                context.getString(R.string.settings_theme_aqua),
                context.getString(R.string.settings_theme_aqua_desc)
            ),
            Triple(
                Skin.THEME_PAPER,
                context.getString(R.string.settings_theme_paper),
                context.getString(R.string.settings_theme_paper_desc)
            ),
            Triple(
                Skin.THEME_DARK,
                context.getString(R.string.settings_theme_dark),
                context.getString(R.string.settings_theme_dark_desc)
            ),
        )
        items.forEachIndexed { i, (mode, name, _) ->
            row.addView(themeCard(mode, name), LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply {
                marginStart = if (i == 0) 0 else dp(10f)
            })
        }
        return row
    }

    private fun themeCard(mode: Int, name: String): View = object : View(host) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val r = RectF()
        private var previewShader: Shader? = null
        // 跟随系统时按实际生效的 mode 高亮，否则按手选档
        private val selected = Skin.mode == mode

        init {
            isClickable = true
            // 整块卡片是一枚"大按键"：按下轻微内缩，松手回弹
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        Motion.press(v, true, 0.978f)
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        Motion.press(v, false, 0.978f)
                        if (e.x >= 0f && e.y >= 0f && e.x <= v.width && e.y <= v.height) {
                            v.performClick()
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        Motion.press(v, false, 0.978f)
                        true
                    }
                    else -> true
                }
            }
            setOnClickListener {
                Motion.tick(this)
                if (Prefs.theme != mode) {
                    Skin.setTheme(mode)
                    host.recreateWithFade()
                }
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (mode == Skin.THEME_AQUA) {
                previewShader = android.graphics.LinearGradient(
                    0f, dp(1f).toFloat(), 0f, h.toFloat() - dp(24f),
                    intArrayOf(0xFFEDEEF0.toInt(), 0xFFD2D4D8.toInt(), 0xFFBBBDC2.toInt()),
                    floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
                )
            }
        }

        override fun onDraw(c: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val boxH = h - dp(24f)
            r.set(dp(1f).toFloat(), dp(1f).toFloat(), w - dp(1f).toFloat(), boxH)
            val rad = dp(if (Skin.aqua) 10f else 6f).toFloat()

            p.reset()
            p.isAntiAlias = true
            p.style = Paint.Style.FILL
            // 缩略图底色：直接给每张卡画它自己的"皮肤"
            when (mode) {
                Skin.THEME_AQUA -> {
                    if (UiFlags.flat) {
                        p.shader = null
                        p.color = 0xFFD2D4D8.toInt()
                    } else {
                        p.shader = previewShader
                    }
                    c.drawRoundRect(r, rad, rad, p)
                    p.shader = null
                    // 机身螺丝
                    p.color = 0xFF9EA2A8.toInt()
                    c.drawCircle(r.left + dp(7f).toFloat(), r.top + dp(7f).toFloat(), dp(1.2f).toFloat(), p)
                    c.drawCircle(r.right - dp(7f).toFloat(), r.top + dp(7f).toFloat(), dp(1.2f).toFloat(), p)
                }
                Skin.THEME_PAPER -> {
                    // 纸白：白底 + 一条 2dp 进度（灰轨 + 红填充），一眼能和灰蓝区分
                    p.color = 0xFFFFFFFF.toInt()
                    c.drawRoundRect(r, rad, rad, p)
                    val ty = r.bottom - dp(15f).toFloat()
                    p.color = 0xFFEDEDED.toInt()
                    c.drawRoundRect(
                        r.left + dp(10f).toFloat(), ty,
                        r.right - dp(10f).toFloat(), ty + dp(2f).toFloat(),
                        dp(1f).toFloat(), dp(1f).toFloat(), p
                    )
                    p.color = 0xFFE64040.toInt()
                    c.drawRoundRect(
                        r.left + dp(10f).toFloat(), ty,
                        r.left + dp(10f).toFloat() + (r.width() - dp(20f)) * 0.42f, ty + dp(2f).toFloat(),
                        dp(1f).toFloat(), dp(1f).toFloat(), p
                    )
                }
                Skin.THEME_DARK -> {
                    // 深色：炭黑底 + 琥珀进度条
                    p.color = 0xFF12151A.toInt()
                    c.drawRoundRect(r, rad, rad, p)
                    val ty = r.bottom - dp(15f).toFloat()
                    p.color = 0xFF2E333C.toInt()
                    c.drawRoundRect(
                        r.left + dp(10f).toFloat(), ty,
                        r.right - dp(10f).toFloat(), ty + dp(2f).toFloat(),
                        dp(1f).toFloat(), dp(1f).toFloat(), p
                    )
                    p.color = 0xFFFFB347.toInt()
                    c.drawRoundRect(
                        r.left + dp(10f).toFloat(), ty,
                        r.left + dp(10f).toFloat() + (r.width() - dp(20f)) * 0.42f, ty + dp(2f).toFloat(),
                        dp(1f).toFloat(), dp(1f).toFloat(), p
                    )
                }
            }

            // 小唱盘
            val cx = w / 2f
            val cy = r.top + (r.height() - dp(18f)) / 2f
            val rr = min(w, r.height()) * 0.24f
            when (mode) {
                Skin.THEME_AQUA -> {
                    p.color = 0xFFC7C9CD.toInt()
                    c.drawCircle(cx, cy, rr * 1.12f, p)
                    p.color = 0xFF141518.toInt()
                    c.drawCircle(cx, cy, rr, p)
                    p.color = 0xFF3B7DE0.toInt()
                    c.drawCircle(cx, cy, rr * 0.3f, p)
                }
                Skin.THEME_PAPER -> {
                    p.color = 0xFFF2F2F3.toInt()
                    c.drawCircle(cx, cy, rr * 1.12f, p)
                    p.color = 0xFF1B1B1D.toInt()
                    c.drawCircle(cx, cy, rr, p)
                    p.color = 0xFFE64040.toInt()
                    c.drawCircle(cx, cy, rr * 0.3f, p)
                }
                Skin.THEME_DARK -> {
                    p.color = 0xFF2E333C.toInt()
                    c.drawCircle(cx, cy, rr * 1.12f, p)
                    p.color = 0xFF0A0C0F.toInt()
                    c.drawCircle(cx, cy, rr, p)
                    p.color = 0xFFFFB347.toInt()
                    c.drawCircle(cx, cy, rr * 0.3f, p)
                }
            }

            // 描边：选中用强调色，未选中是发丝线
            p.style = Paint.Style.STROKE
            p.strokeWidth = dp(if (selected) 1.6f else 1f).toFloat()
            p.color = if (selected) Skin.accent else Skin.STROKE
            c.drawRoundRect(r, rad, rad, p)
            p.style = Paint.Style.FILL

            // 名称：两个字，居中在缩略图下方
            p.typeface = Typeface.DEFAULT
            p.textSize = dp(11f).toFloat()
            p.textAlign = Paint.Align.CENTER
            p.color = if (selected) Skin.accent else Skin.TEXT_SECONDARY
            c.drawText(name, cx, h - dp(5f).toFloat(), p)
            p.textAlign = Paint.Align.LEFT
        }
    }.apply { }

    /* ---------------- 强调色：一排等距圆点 ---------------- */

    private fun buildAccentRow(): View {
        val row = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        Accent.PRESETS.forEachIndexed { index, preset ->
            row.addView(accentDot(preset.color, index), LayoutParams(0, dp(44f), 1f))
        }
        return row
    }

    private fun accentDot(color: Int, index: Int): View = object : View(host) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private var dotShader: Shader? = null
        private val selected = Prefs.accent == index

        init {
            isClickable = true
            // 小圆钮按下去的幅度更大一点，手感才和它的尺寸匹配
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        Motion.press(v, true, 0.90f)
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        Motion.press(v, false, 0.90f)
                        if (e.x >= 0f && e.y >= 0f && e.x <= v.width && e.y <= v.height) {
                            v.performClick()
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        Motion.press(v, false, 0.90f)
                        true
                    }
                    else -> true
                }
            }
            setOnClickListener {
                Motion.tick(this)
                if (Prefs.accent != index) {
                    Skin.setAccent(index)
                    host.recreateWithFade()
                }
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (Skin.aqua) {
                val cx = w / 2f
                val cy = h / 2f
                val r = dp(13f).toFloat()
                dotShader = RadialGradient(
                    cx - r * 0.35f, cy - r * 0.4f, r * 1.7f,
                    intArrayOf(shade(color, -0.45f), color, shade(color, 0.35f)),
                    floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
                )
            }
        }

        override fun onDraw(c: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = dp(13f).toFloat()
            p.reset()
            p.isAntiAlias = true
            p.style = Paint.Style.FILL
            if (Skin.aqua) {
                // 拟物：金属圆钮
                p.setShadowLayer(dp(2.5f).toFloat(), 0f, dp(1.5f).toFloat(), 0x55000000.toInt())
                p.shader = dotShader
                c.drawCircle(cx, cy, r, p)
                p.shader = null
                p.clearShadowLayer()
                p.style = Paint.Style.STROKE
                p.strokeWidth = dp(1f).toFloat()
                p.color = 0x66000000
                c.drawCircle(cx, cy, r, p)
                p.style = Paint.Style.FILL
                if (selected) {
                    p.color = 0x55FFFFFF
                    c.drawCircle(cx - r * 0.3f, cy - r * 0.35f, r * 0.35f, p)
                }
            } else {
                p.color = color
                c.drawCircle(cx, cy, r, p)
            }

            if (selected) {
                // 选中：一圈外环 + 白色对勾，三套主题同一套记号
                p.style = Paint.Style.STROKE
                p.strokeWidth = dp(1.5f).toFloat()
                p.color = if (Skin.aqua) 0xCC000000.toInt() else color
                c.drawCircle(cx, cy, r + dp(4f).toFloat(), p)
                p.style = Paint.Style.FILL
                Icons.draw(c, p, Icons.CHECK, cx, cy, dp(13f).toFloat(), 0xFFFFFFFF.toInt())
            }
        }
    }

    /* ---------------- 独占状态：标签 + 右对齐的值，全部自绘 ---------------- */

    private fun buildStatusCard(): View {
        val box = LinearLayout(host).apply {
            orientation = VERTICAL
            if (Skin.aqua) {
                background = Skin.card(host, 12f)
                setPadding(dp(14f), dp(4f), dp(14f), dp(4f))
            } else {
                setPadding(dp(2f), 0, dp(2f), 0)
            }
        }

        val h = StatusHead(host)
        head = h
        box.addView(h, LayoutParams(LayoutParams.MATCH_PARENT, dp(48f)))
        box.addView(divider())

        val labels = arrayOf(
            context.getString(R.string.settings_label_channel),
            context.getString(R.string.settings_label_output),
            context.getString(R.string.settings_label_resample),
            context.getString(R.string.settings_label_device)
        )
        labels.forEachIndexed { i, label ->
            val row = StatusRow(host, label)
            rows.add(row)
            box.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, dp(40f)))
            box.addView(divider())
        }
        // 后台限制：UAC 直出没有系统音频流，国产 ROM 一冻结进程就断流。
        // 把状态和入口放在设置页，用户不用去唱机页等那条临时提示。
        val bgRow = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val bgStatus = StatusRow(host, context.getString(R.string.settings_label_background))
        rows.add(bgStatus)
        bgRow.addView(bgStatus, LayoutParams(0, dp(40f), 1f))
        bgRow.addView(SkeuButton(host).apply {
            text = context.getString(R.string.settings_action_settings)
            textSizeSp = 11f
            radiusDp = 9f
            onClick = {
                try {
                    host.startActivity(android.content.Intent(
                        android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
                    ))
                } catch (t: Throwable) {
                    toast(context.getString(R.string.settings_toast_battery_settings_failed))
                }
            }
        }, LayoutParams(dp(56f), dp(32f)))
        box.addView(bgRow, LayoutParams(LayoutParams.MATCH_PARENT, dp(40f)))
        return box
    }

    private fun refreshStatus() {
        if (rows.size < 5) return
        runCatching { refreshStatusInner() }
        refreshVolume()
    }

    /* ---------------- 软件音量（仅 UAC 独占可用） ---------------- */

    private lateinit var volSlider: SkeuSlider
    private lateinit var volValue: TextView
    private lateinit var volHint: TextView

    /**
     * UAC 独占的软件音量。
     *
     * 为什么必须有：UAC 直出把 AudioFlinger 整个绕开了，系统音量条对这条通道
     * **完全不起作用**。没有硬件音量旋钮的 DAC（绝大多数小尾巴）此时根本没法调音量。
     *
     * 为什么是"高精度"：走 dB 曲线 + 千分之一档位，低端可以 0.06dB 一档地微调；
     * 满档（0 dB）时不碰 PCM 任何一个比特，bit-perfect 不受影响。
     */
    private fun buildVolumeRow(): View {
        val box = LinearLayout(host).apply {
            orientation = VERTICAL
            setPadding(dp(2f), dp(10f), dp(2f), 0)
        }

        val titleRow = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(TextView(host).apply {
            text = context.getString(R.string.settings_software_volume)
            textSize = 12f
            setTextColor(Skin.TEXT_SECONDARY)
        }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        volValue = TextView(host).apply {
            textSize = 12.5f
            setTextColor(Skin.TEXT_PRIMARY)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.END
        }
        titleRow.addView(volValue, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        box.addView(titleRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val row = LinearLayout(host).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6f), 0, 0)
        }
        val minus = SkeuButton(host).apply {
            text = context.getString(R.string.settings_volume_minus)
            textSizeSp = 15f
            radiusDp = 8f
            contentDescription = context.getString(R.string.settings_volume_minus_desc)
            onClick = { volSlider.nudge(-1) }
        }
        val plus = SkeuButton(host).apply {
            text = context.getString(R.string.settings_volume_plus)
            textSizeSp = 15f
            radiusDp = 8f
            contentDescription = context.getString(R.string.settings_volume_plus_desc)
            onClick = { volSlider.nudge(1) }
        }
        row.addView(minus, LayoutParams(dp(30f), dp(30f)))
        volSlider = SkeuSlider(host).apply {
            max = com.skeuo.music.player.PcmFormat.VOLUME_MAX
            stepDrag = 5                      // 拖动 0.5%，配合 ±1 微调够精细了
            value = com.skeuo.music.util.Prefs.usbVolume
            contentDescription = context.getString(R.string.settings_volume_slider_desc)
            onValue = {
                com.skeuo.music.util.Prefs.usbVolume = it
                volValue.text = volText(it)
                contentDescription = context.getString(R.string.settings_volume_slider_desc_percent, it / 10)
            }
        }
        row.addView(volSlider, LayoutParams(0, dp(34f), 1f).apply {
            marginStart = dp(6f)
            marginEnd = dp(6f)
        })
        row.addView(plus, LayoutParams(dp(30f), dp(30f)))
        box.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        volHint = TextView(host).apply {
            textSize = 10.5f
            setTextColor(Skin.TEXT_TERTIARY)
            setPadding(0, dp(6f), 0, 0)
        }
        box.addView(volHint, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        refreshVolume()
        return box
    }

    private fun volText(v: Int): String = when {
        v >= com.skeuo.music.player.PcmFormat.VOLUME_MAX -> context.getString(R.string.settings_volume_full)
        v <= 0 -> context.getString(R.string.settings_volume_muted)
        else -> String.format(
            java.util.Locale.US, context.getString(R.string.settings_volume_db_format),
            v / 10.0, com.skeuo.music.player.PcmFormat.dbOf(v)
        )
    }

    private fun refreshVolume() {
        if (!::volSlider.isInitialized) return
        val on = Player.uacActive
        volSlider.isEnabled = on
        // 非独占时回显偏好值本身，别让界面显示成静音
        volSlider.value = com.skeuo.music.util.Prefs.usbVolume
        volValue.text = volText(volSlider.value)
        volHint.text = if (on) {
            context.getString(R.string.settings_volume_hint_active)
        } else {
            context.getString(R.string.settings_volume_hint_inactive)
        }
    }

    private fun refreshStatusInner() {
        val requested = Player.bitPerfect
        val active = Player.uacActive || Player.exclusiveActive
        // 绿灯表示"真的拿到了独占"，不是"用户想要独占"。
        // 回退到 AudioTrack 时 bitPerfect 仍为 true，旧写法会一直亮绿灯。
        head?.on = active
        head?.caption = when {
            active -> context.getString(R.string.settings_exclusive_on)
            requested -> context.getString(R.string.settings_exclusive_requested)
            else -> context.getString(R.string.settings_exclusive_off)
        }

        rows[0].value = when {
            Player.uacActive -> context.getString(R.string.settings_output_uac_exclusive)
            Player.exclusiveActive -> context.getString(R.string.settings_output_aaudio_exclusive)
            requested -> context.getString(R.string.settings_output_audiotrack_fallback)
            else -> context.getString(R.string.settings_output_shared)
        }
        rows[0].tone = when {
            Player.uacActive || Player.exclusiveActive -> StatusRow.Tone.OK
            requested -> StatusRow.Tone.WARN
            else -> StatusRow.Tone.NORMAL
        }
        val info = Player.outputInfo
        rows[1].value = if (info != null) {
            context.getString(R.string.settings_output_info_format, info.rateText, info.bitsText, info.channels)
        } else {
            context.getString(R.string.settings_dash)
        }
        rows[1].tone = StatusRow.Tone.NORMAL
        // 原来这行显示"缓冲"：UAC 直出拿不到 AudioTrack 的缓冲帧数，永远只写"由驱动决定"，
        // 等于没信息。改成源流 → 输出流的真实规格对比：开了直出却还在重采样，一眼就能看见。
        val src = Player.sourceInfo
        rows[2].value = when {
            src == null || info == null -> context.getString(R.string.settings_dash)
            src.sampleRate != info.sampleRate -> context.getString(R.string.settings_resample_arrow, src.rateText, info.rateText)
            src.bits != info.bits -> context.getString(R.string.settings_resample_arrow, src.bitsText, info.bitsText)
            else -> context.getString(R.string.settings_no_resample)
        }
        rows[2].tone = when {
            src == null || info == null -> StatusRow.Tone.NORMAL
            src.sampleRate != info.sampleRate || src.bits != info.bits -> StatusRow.Tone.WARN
            else -> StatusRow.Tone.OK
        }
        rows[3].value = if (Player.uacActive) {
            runCatching { UsbAudio.device(host)?.let { UsbAudio.name(it) } }.getOrNull()
                ?: context.getString(R.string.settings_usb_decoder)
        } else {
            // 没走直出时，这里原本只写"未连接"，等于什么都没说；
            // 改成报当前真实路由（蓝牙设备名 / 扬声器），一眼能看出声音去哪了
            routeName()
        }
        rows[3].tone = StatusRow.Tone.NORMAL
        val restricted = BugLog.isBatteryRestricted()
        rows[4].value = if (restricted) context.getString(R.string.settings_bg_restricted) else context.getString(R.string.settings_bg_allowed)
        rows[4].tone = if (restricted) StatusRow.Tone.WARN else StatusRow.Tone.OK
    }

    /**
     * 当前系统的媒体输出路由。
     *
     * 蓝牙**编码**（LDAC / aptX）属于系统权限，第三方应用读不到
     * （`getBluetoothCodecStatus` 是 @SystemApi），所以这里只报路由与设备名。
     */
    private fun routeName(): String {
        return try {
            val am = host.getSystemService(android.content.Context.AUDIO_SERVICE)
                as? android.media.AudioManager ?: return context.getString(R.string.settings_route_default)
            val devs = am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)
            val usb = devs.firstOrNull {
                it.type == android.media.AudioDeviceInfo.TYPE_USB_DEVICE ||
                    it.type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET
            }
            val bt = devs.firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
            val wired = devs.firstOrNull {
                it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET
            }
            when {
                usb != null -> context.getString(R.string.settings_route_usb, usb.productName)
                bt != null -> context.getString(R.string.settings_route_bluetooth, bt.productName)
                wired != null -> context.getString(R.string.settings_route_wired, wired.productName)
                else -> context.getString(R.string.settings_route_speaker)
            }
        } catch (t: Throwable) {
            context.getString(R.string.settings_route_default)
        }
    }

    override fun onShow() {
        refreshStatus()
        refreshDownload()
        // 页面是常驻的：切走再回来不会重建，不主动刷新就永远停在第一次读到的数字上
        refreshCache()
        refreshLocal()
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        host.setNavBack { host.show(3) }
    }

    override fun onHide() {
        handler.removeCallbacks(ticker)
    }
}

/* ---------------- 状态卡：标题行 + 四行键值 ---------------- */

/**
 * 状态卡顶部：一枚指示灯 + "独占已开启/关闭"。
 *
 * 开灯时给一层同色光晕，像面板上的 LED；关灯是哑灰，不抢注意力。
 */
class StatusHead(context: Context) : View(context) {

    var on: Boolean = false
        set(v) { if (field != v) { field = v; invalidate() } }

    var caption: String = ""
        set(v) { if (field != v) { field = v; invalidate() } }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(c: Canvas) {
        val h = height.toFloat()
        if (h <= 0f) return
        val cy = h / 2f
        p.reset()
        p.isAntiAlias = true
        val r = dp(4.2f).toFloat()
        // 圆心要留出光晕的半径：光晕是 r*2.1 ≈ 8.8dp，原来 cx 只有 6.2dp，
        // 左半边超出 View 边界被裁掉，指示灯看起来像被切了一刀。
        val cx = r * 2.1f + dp(1f)
        if (on) {
            p.color = 0x3034A853
            c.drawCircle(cx, cy, r * 2.1f, p)
            p.color = 0xFF2FA24E.toInt()
            p.setShadowLayer(dp(3f).toFloat(), 0f, 0f, 0x662FA24E.toInt())
        } else {
            p.color = 0xFFAEB2B8.toInt()
        }
        c.drawCircle(cx, cy, r, p)
        p.clearShadowLayer()

        p.color = if (on) Skin.TEXT_PRIMARY else Skin.TEXT_SECONDARY
        p.textSize = dp(13.5f).toFloat()
        p.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        p.textAlign = Paint.Align.LEFT
        val fm = p.fontMetrics
        c.drawText(caption, cx + r + dp(10f).toFloat(), cy - (fm.ascent + fm.descent) / 2f, p)
    }
}

/** 状态卡的一行：左标签（灰）+ 右值（等宽，右对齐，按 [Tone] 着色） */
@SuppressLint("ViewConstructor") // 纯代码构造，无布局 XML
class StatusRow(context: Context, private val label: String) : View(context) {

    /** 右侧值的语义状态色：正常 / 已达标 / 需注意 / 错误 */
    enum class Tone { NORMAL, OK, WARN, ERROR }

    var value: String = context.getString(R.string.settings_dash)
        set(v) { if (field != v) { field = v; invalidate() } }

    var tone: Tone = Tone.NORMAL
        set(v) { if (field != v) { field = v; invalidate() } }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f) return
        val cy = h / 2f
        p.reset()
        p.isAntiAlias = true

        p.textAlign = Paint.Align.LEFT
        p.textSize = context.sp(Design.Type.BODY_S)
        p.color = Skin.TEXT_SECONDARY
        var fm = p.fontMetrics
        c.drawText(label, dp(2f).toFloat(), cy - (fm.ascent + fm.descent) / 2f, p)

        p.textAlign = Paint.Align.RIGHT
        p.textSize = context.sp(12.5f)
        p.color = when (tone) {
            Tone.NORMAL -> Skin.TEXT_PRIMARY
            Tone.OK -> Skin.OK_TEXT
            Tone.WARN -> Skin.WARN_TEXT
            Tone.ERROR -> Skin.DANGER_TEXT
        }
        p.typeface = Typeface.MONOSPACE
        fm = p.fontMetrics
        c.drawText(value, w - dp(2f).toFloat(), cy - (fm.ascent + fm.descent) / 2f, p)
    }
}
