package com.skeuo.music.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.skeuo.music.R
import com.skeuo.music.ui.Icons
import com.skeuo.music.ui.MainActivity
import com.skeuo.music.util.Images
import com.skeuo.music.util.Prefs
import com.skeuo.music.util.Tasks
import com.skeuo.music.util.pic

/** 前台服务：维持后台播放 + 通知栏控制 + 锁屏媒体会话 */
class PlaybackService : Service() {

    companion object {
        private const val CH = "playback"
        private const val ID = 1
        const val A_SYNC = "com.skeuo.music.action.SYNC"
        const val A_TOGGLE = "com.skeuo.music.action.TOGGLE"
        const val A_NEXT = "com.skeuo.music.action.NEXT"
        const val A_PREV = "com.skeuo.music.action.PREV"
        const val A_STOP = "com.skeuo.music.action.STOP"
    }

    private var session: MediaSession? = null
    private var art: Bitmap? = null
    private var artUrl: String = ""
    /** 当前通知挂着的是哪首歌的封面：换歌必须立刻换图，不能等下载完 */
    private var artSongId = -1L
    /** 无封面时的占位图（深灰 + 音符），保证旧海报一定被覆盖 */
    private var fallback: Bitmap? = null

    /**
     * 播放期间每 5 秒刷新一次媒体会话。
     *
     * 系统（与国产 ROM）靠"是否存在活跃的媒体会话 / 音频输出"来判断要不要给后台豁免；
     * UAC 直出绕开了 AudioFlinger，所以这里必须持续把 PlaybackState 报成正在播放，
     * 否则 App 一进后台就被冻结，USB 传输直接停摆。
     */
    private val beat = Handler(Looper.getMainLooper())
    private val heartbeat = object : Runnable {
        override fun run() {
            try {
                if (Player.playing) {
                    Player.current()?.let { updateSession(it) }
                    // 后台也要预取：否则只有停在播放页时才有 gapless
                    Player.prefetchNextIfNeeded()
                    // 播放中每 5 秒落盘一次断点：进程被回收后最多丢 5 秒
                    Player.saveState()
                }
            } catch (t: Throwable) { }
            // 播放中才需要持续"报到"；暂停后拉长间隔，省电也不影响会话
            beat.postDelayed(this, if (Player.playing) 5000L else 20000L)
        }
    }

    /** 状态栏歌词：只在行变化时重发通知（系统有速率限制，天然满足） */
    private val lyricBeat = object : Runnable {
        override fun run() {
            try {
                val song = Player.current()
                if (song != null && Player.playing && Prefs.lyricBar && StatusBarLyric.isFlyme()) {
                    pushLyric(song)
                }
            } catch (t: Throwable) { }
            beat.postDelayed(this, if (Player.playing) 300L else 1500L)
        }
    }

    private fun pushLyric(song: com.skeuo.music.api.Song) {
        val text = StatusBarLyric.currentLine() ?: return
        if (!StatusBarLyric.shouldPush(text)) return
        // 只更新 ticker：同 id 覆盖前台通知，Flyme 只取 ticker 刷状态栏歌词
        val n = build(song, null, text)
        n.flags = n.flags or StatusBarLyric.FLAG_ONLY_UPDATE_TICKER
        try {
            (getSystemService(NOTIFICATION_SERVICE) as? NotificationManager)?.notify(ID, n)
        } catch (t: Throwable) { }
    }

    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            // 接管/释放 USB 接口时系统也会发这条广播：本 App 确实占着 DAC，
            // 且设备仍在，才是误报。只插着 USB 麦克风（没有占用）时必须继续处理，
            // 否则拔耳机后音乐会从外放喷出来。
            val mgr = getSystemService(Context.USB_SERVICE) as? android.hardware.usb.UsbManager
            // recentlyActive：切歌/重建输出的空窗期里 AudioFlinger 也会发这条广播
            // （我们 force claim 把 USB 输出摘走了），那种情况不能当成"拔了耳机"去暂停
            if ((UsbDac.isActive || UsbDac.recentlyActive()) &&
                mgr != null && UsbDac.findDac(mgr) != null
            ) return
            // 3.5mm / 蓝牙 / USB 断开：暂停并退出直出，不切扬声器续播
            Player.handleOutputLost(this@PlaybackService)
        }
    }

    /** 正在执行"停止"：此时的 EV_STATE 不能再把服务拉起来 */
    private var stopping = false

    private val watcher: (Int, String) -> Unit = { ev, _ ->
        if (ev != Player.EV_ERROR && !stopping) sync()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // 服务被系统重建时恢复上次队列/断点；App 已调用过 restore 时幂等返回。
        // 恢复后保持暂停，不自动出声。
        Player.restore(this)
        ensureChannel()
        try {
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(noisy, filter, RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(noisy, filter)
            }
        } catch (t: Throwable) { }

        session = MediaSession(this, "skeuo").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { if (!Player.playing) Player.toggle(this@PlaybackService) }
                override fun onPause() { if (Player.playing) Player.toggle(this@PlaybackService) }
                override fun onSkipToNext() = Player.next(this@PlaybackService)
                override fun onSkipToPrevious() = Player.prev(this@PlaybackService)
                override fun onSeekTo(pos: Long) = Player.seek(pos.toInt())
                override fun onStop() { stop() }
            })
            setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
            setSessionActivity(
                PendingIntent.getActivity(
                    this@PlaybackService, 9,
                    Intent(this@PlaybackService, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            setActive(true)
        }

        Player.watch(watcher)
        sync()
        beat.postDelayed(heartbeat, 5000L)
        // 状态栏歌词是 Flyme 专属能力，其它机型不必每 300ms 唤醒主线程
        if (StatusBarLyric.isFlyme()) beat.postDelayed(lyricBeat, 800L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            A_TOGGLE -> Player.toggle(this)
            A_NEXT -> Player.next(this)
            A_PREV -> Player.prev(this)
            // 停止后立刻返回：再 sync 一次会把刚停掉的服务重新拉起来
            A_STOP -> {
                stop()
                return START_NOT_STICKY
            }
        }
        sync()
        return START_STICKY
    }

    override fun onDestroy() {
        try { Player.saveState(true) } catch (t: Throwable) { }
        beat.removeCallbacks(heartbeat)
        beat.removeCallbacks(lyricBeat)
        StatusBarLyric.reset()
        Player.unwatch(watcher)
        try { unregisterReceiver(noisy) } catch (t: Throwable) { }
        session?.release()
        session = null
        super.onDestroy()
    }

    private fun stop() {
        stopping = true
        try {
            // 这里绝不能触发 Player.sync()：那会 startForegroundService 把刚停掉的服务
            // 重新拉起来，通知也去不掉
            Player.pause(this, syncService = false)
            stopForeground(STOP_FOREGROUND_REMOVE)
        } finally {
            stopping = false
        }
        stopSelf()
    }

    private fun ensureChannel() {
        val ch = NotificationChannel(CH, getString(R.string.player_channel_playback), NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
    }

    private fun pi(action: String, code: Int): PendingIntent = PendingIntent.getService(
        this, code, Intent(this, PlaybackService::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun sync() {
        val song = Player.current()
        if (song == null) {
            // 必须先占位 startForeground，再退出，否则 startForegroundService 会抛
            // "did not then call Service.startForeground()"
            try {
                startForeground(ID, placeholder())
            } catch (t: Throwable) { }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        // 换歌先清掉上一首的海报：否则系统通知/锁屏会继续显示旧图
        if (song.id != artSongId) {
            artSongId = song.id
            art = null
            artUrl = ""
        }
        updateSession(song)
        try {
            startForeground(ID, build(song))
        } catch (t: Throwable) {
            // 无通知权限时静默降级：保持播放
        }
        loadArt(song)
    }

    /** 通知小图标必须是位图：矢量资源在部分系统上会导致 Bad notification 崩溃 */
    private val iconCache = HashMap<Int, Icon>(5)

    private fun icon(kind: Int, scale: Float = 0.9f): Icon = iconCache.getOrPut(kind) {
        // 状态栏图标按密度生成，避免在 xxhdpi 上过小/模糊
        val size = (resources.displayMetrics.density * 24f).toInt().coerceIn(48, 144)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        Icons.draw(c, p, kind, size / 2f, size / 2f, size * scale, Color.WHITE)
        Icon.createWithBitmap(bmp)
    }

    private fun smallIcon(): Icon = icon(Icons.NOTE, 0.88f)

    /** 占位通知：仅用于满足 startForegroundService 的 5 秒契约 */
    private fun placeholder(): Notification {
        val b = Notification.Builder(this, CH)
        return b.setSmallIcon(smallIcon())
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.player_notification_preparing))
            .setOngoing(true)
            .build()
    }

    private fun build(song: com.skeuo.music.api.Song): Notification = build(song, null, null)

    private fun build(
        song: com.skeuo.music.api.Song,
        reuse: Notification.Builder?,
        ticker: String?
    ): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val flyme = StatusBarLyric.isFlyme()
        val builder = reuse ?: Notification.Builder(this, CH)
        builder
            .setSmallIcon(smallIcon())
            .setContentTitle(song.name)
            .setContentText(song.artist)
            .setSubText(song.album)
            .setContentIntent(open)
            .setOngoing(Player.playing)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
        builder.setLargeIcon(art ?: fallbackArt())
        builder.addAction(
            Notification.Action.Builder(icon(Icons.PREV), getString(R.string.player_action_prev), pi(A_PREV, 2)).build()
        )
        builder.addAction(
            Notification.Action.Builder(
                icon(if (Player.playing) Icons.PAUSE else Icons.PLAY),
                if (Player.playing) getString(R.string.player_action_pause) else getString(R.string.player_action_play),
                pi(A_TOGGLE, 3)
            ).build()
        )
        builder.addAction(
            Notification.Action.Builder(icon(Icons.NEXT), getString(R.string.player_action_next), pi(A_NEXT, 4)).build()
        )
        builder.setStyle(
            Notification.MediaStyle()
                .setMediaSession(session?.sessionToken)
                .setShowActionsInCompactView(0, 1, 2)
        )
        // Flyme 状态栏歌词：ticker = 当前行歌词，通知打"一直显示 ticker"标志。
        // 官方机制里"歌词最左边的图标"是**只有给了 ticker_icon 才会画**的附加项：
        // 不给就不画，也就不会有任何占位（包括不会去取应用图标 / 通知小图标）。
        // 所以这里两个 extras 都不放——既不要自定义 logo，也不要透明图占位。
        // 只有"飞歌且正在播放"时才挂歌词。
        // 暂停后必须把 FLAG_ALWAYS_SHOW_TICKER 摘掉并清空 ticker——否则通知还在
        // （前台服务不会消失），Flyme 会一直把最后一行歌词钉在状态栏上，
        // 用户切到别的播放器时会和自己的歌词叠在一起。
        val lyricOn = flyme && Prefs.lyricBar && Player.playing
        if (lyricOn) {
            builder.setTicker(ticker ?: (StatusBarLyric.currentLine() ?: song.name))
            builder.extras.remove("ticker_icon")
            builder.extras.remove("ticker_icon_switch")
        } else if (flyme) {
            builder.setTicker(null)
        }
        val n = builder.build()
        if (lyricOn) n.flags = n.flags or StatusBarLyric.FLAG_ALWAYS_SHOW_TICKER
        return n
    }

    private fun updateSession(song: com.skeuo.music.api.Song) {
        val s = session ?: return
        // 锁屏媒体卡片读的是 MediaSession 的专辑图（不是通知 largeIcon），两者都要给
        val md = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, song.name)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, song.artist)
            .putString(MediaMetadata.METADATA_KEY_ALBUM, song.album)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, Player.duration.toLong())
        val uri = coverUrl(song)
        if (uri.isNotEmpty()) md.putString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI, uri)
        // 没有封面也要给占位，覆盖上一首留在系统里的图
        md.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art ?: fallbackArt())
        s.setMetadata(md.build())
        s.setPlaybackState(
            PlaybackState.Builder()
                .setState(
                    if (Player.playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    Player.position.toLong(), 1.0f
                )
                .setActions(
                    PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT
                        or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SEEK_TO
                )
                .build()
        )
    }

    /** 封面地址：歌曲自带的优先，没有就用详情里的专辑图（搜索接口常常缺 pic） */
    private fun coverUrl(song: com.skeuo.music.api.Song): String {
        val raw = song.pic.ifEmpty { Player.detail?.albumPic.orEmpty() }
        return pic(raw, 480)
    }

    /** 通知大图 + 媒体会话封面：异步取专辑封面，成功后刷新通知与会话 */
    private fun loadArt(song: com.skeuo.music.api.Song) {
        val url = coverUrl(song)
        if (url.isEmpty() || url == artUrl) return
        artUrl = url
        Images.get(url, 480) { bmp ->
            // 请求期间可能已经切歌：旧封面不能盖到新歌头上
            if (artUrl != url) return@get
            art = bmp
            Player.current()?.let { cur ->
                if (cur.id == artSongId) {
                    updateSession(cur)
                    sync()
                }
            }
        }
    }

    private fun fallbackArt(): Bitmap {
        fallback?.let { return it }
        val size = 480
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(0xFF1B1B1D.toInt())
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        Icons.draw(c, p, Icons.NOTE, size / 2f, size / 2f, size * 0.34f, 0x66FFFFFF)
        fallback = bmp
        return bmp
    }

}
