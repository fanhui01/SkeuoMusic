# 拟物音乐（SkeuoMusic）

一个**极简体积**的第三方网易云音乐安卓客户端，Snow Leopard 式银灰拟物风（参照 bookcrafter.xyz）。
调用网易云官方 Web 接口，只保留四个核心功能：**听歌、搜索、登录、看评论**。

最终 APK：**169 KB**（已签名，`拟物音乐-v2.7.apk`），除自带的一支 16KB 原生库外无任何第三方依赖。
排障版：`拟物音乐-v2.7-debug.apk`（包名 `com.skeuo.music.debug`，可与正式版并存，内置日志面板）。

![唱机](preview/6_整机.png)

## 6.0.0（工程债清零：播放恢复、异步释放、下载续传、原生健壮性）

按 6.0 计划：发布/真机复验不做，无障碍不做，其余工程债全量落地；同时补了 5.7 方案里未完成的性能项。

### 播放状态

- 新增 `PlaybackStore`：`filesDir/playback.json` 原子保存队列（最多 200 首，含当前曲目窗口）、index、posMs、mode、quality；`.tmp` + `fsync` + rename。
- `Player.restore(ctx)`：冷启动/服务重建时恢复队列、当前曲、模式、音质与断点；**保持暂停**，不建输出、不抢焦点；按播放从断点 `prepare`。
- 保存时机：暂停、切歌、顺序播完、单曲重播、seek、落针、stop/clearQueue、输出丢失、焦点丢失、prepare、gapless 切歌，以及前台服务每 5 秒心跳；1 秒内同位置合并，写盘走独立 daemon 线程。
- `App.onCreate` 在 Prefs 归一化后调用 `Player.restore`；`PlaybackService.onCreate` 幂等再调一次，`onDestroy` 强制保存。

### 线程与启动

- `PcmEngine.release()` 不再在主线程 `join(140)`：abort → interrupt → 交给单线程 `pcm-teardown`，等旧解码线程退出后统一 `closeSink`；新引擎在独占打开前最多等 600ms 旧收尾完成。
- `LocalLibrary` 增加后台 `loadAsync()` 与 `addOnLoaded/removeOnLoaded`：`App.onCreate` 不再同步解析 `library.json`，完成后在主线程通知已创建的「我的」/搜索页（仅本地模式重铺，避免打断在线歌单详情）。

### 下载

- `Http.download` 支持 `append/keepPartial`：`Range: bytes=<existing>-`，206 追加、200 忽略 Range 截断重下，结束按总长度对账；取消删除半截，失败可保留 `tmp` 供续传。
- `Download.cancel(id)`：移出队列/清理进度并打断在途传输；`enqueue` 去重并处理取消后重入队。
- `downloadOne` 传输失败最多重试 2 次（200ms/600ms，可取消打断），重试间续传；成功/失败/取消清理 `.part/.tag`。
- `cleanupStale()`：后台清理 cacheDir 下超过 24h 或不在队列中的 `dl-*.part/tag`；`App.onCreate` 清扫线程调用。

### 原生 USB

- `drain_inflight` 区分干净/超时：worker flush 失败置 failed，不置 flushDone、不继续提交；`nativeClose` join 后复核在飞数，只有确认全部回收才释放 Sink（否则宁可泄漏，避免 DMA UAF）。
- `nativeWrite` 校验 off/size/ArrayLength、64 位防溢出、`GetByteArrayRegion` 后检查 JNI 异常。
- 条件变量改用 `CLOCK_MONOTONIC`（attr 失败回退 REALTIME）；EAGAIN 轮询自适应 200µs/2ms。
- 新增 `nativeMaxPackets()`，Kotlin `npkts` 上限从原生取值（32 兜底），JNI 符号 35 个。

### 安全与网络

- `CookieCipher`：AndroidKeyStore AES/GCM（`enc:v1:` + base64(iv+ct)），Keystore 不可用/旧设备自动回退明文；旧明文首次读取迁移为密文；`Prefs.cookie` 加解密结果内存缓存，避免每次 API 都跑 Keystore。
- `saveSession/logout/mergeCookies` 走加密原子写；logout 清空 csrf 相关 Prefs 键；`Api.csrf()` 发现 Cookie 缺 `__csrf` 时补写，避免换会话后 301。
- `Tasks`：新增 `Job`（cancel）、`submit(timeoutMs)`（超时丢弃结果并回调 `TimeoutException`）、`cancelAll()`；原 `then` 保持签名。

### 性能

- 唱盘盘体/音槽预渲染为 Bitmap（按尺寸缓存、detach 回收），每帧只 `drawBitmap` + 旋转；flat 预览保留原绘制。
- 歌词去掉整卡 `saveLayer` + `DST_OUT`：按行距上下边缘的距离乘 alpha，视觉等价、省离屏层与 GPU 带宽。
- `LcdView` 页眉规格（`44.1/24 FLAC`）保留；专辑页 320dp 紧凑封面/按钮适配。

### 字符串资源化与 lint 收口

- 431 条用户可见文案抽到 7 个资源文件（`strings_widgets/settings/pages/login/player/util/api.xml`），按钮、Toast、通知、对话框、contentDescription、错误提示、空/加载态与模板文案全部走 `getString` 占位符；注释、日志、协议/内部键保留原样。
- lint 清零：61 处 `DrawAllocation` 改为字段复用/尺寸变化缓存（无整段压制）、19 处 `SetTextI18n` 随资源化消除、13 处 `ViewConstructor` 对纯代码构造 View 加局部说明、6 处 `ClickableViewAccessibility` 补 `performClick`、7 处 `ObsoleteSdkInt` 移除（含 `mipmap-anydpi-v26` 合并为 `mipmap-anydpi`）、新增 `fullBackupContent` 备份规则、ARM-only 的 ChromeOS ABI 检查在 `lint.xml` 说明豁免；`lintDebug` 输出 `No issues found.`。
- 构建脚本：`kotlinOptions` 迁移到 `kotlin { compilerOptions }`（AGP 9 内置 Kotlin 兼容写法）。

### AGP 9 / Gradle 9 / Kotlin 2.5 评估

- 当前环境离线（所有 Maven/Gradle 域名不可达），本地缓存只有 AGP 8.13.2 / KGP 2.2.21 / Gradle 8.13，无法下载并验证 AGP 9 / Gradle 9 / Kotlin 2.5.0；为保持可构建的 6.0.0 交付，未直接改版本号。
- 已完成 `compilerOptions` 前置迁移并写入迁移步骤 `docs/AGP9-MIGRATION.md`，联网后可照此升级验证。

### 验证

- JVM 测试 **279 / 279** 通过（新增 PlaybackStore 6、PrefsCookie 8、Tasks 5、VisualMatrix 扩到 8）。
- `lintDebug` **0 errors / 0 warnings / 0 hints（No issues found.）**；release 三包正常；主包 ≈412 KB；JNI 35 个符号。
- 未做：真机 USB 复验、正式签名/AAB、完整无障碍、AGP 9/Gradle 9/Kotlin 2.5 实际升级（离线阻塞）。

### 6.0.0 修订（独占暂停恢复 + 纸白纤维纸面 + 歌单解除 1000 首上限）

**独占播放：暂停后第一下播放被吞的排查与修复**

对暂停/恢复全链路排查后，定位并修掉了几处会导致"点两次才能播"的竞态：

- `PcmEngine.play()` 在输出尚未建好（首播 / 切独占重建中）时，原来会误判为"输出已释放"并触发 `onFail` 拆掉引擎；现在只要解码线程还活着就保持 `playing=true`，由解码线程建好输出后直接开播。只有线程确实已退出才报输出已释放。
- `Player.startPcm` 的 `onReady` 原本按创建时的 `play` 参数暂停引擎，会覆盖用户在输出就绪前按下的播放；改为检查引擎当前 `isPlaying`，用户已点播放时不再按回去。
- AAudio 独占恢复：`requestPause` 异步迁移期间调用 `requestStart` 会返回 `INVALID_STATE` 且返回值被忽略；原生层现在等待 `PAUSING→PAUSED`（最多 50ms）并记录错误，Kotlin 侧失败后 60ms 再补一次 `start`。
- UAC 恢复：`nativePause(false)` 先广播环形缓冲条件变量，避免写线程继续睡到下一次 10ms 超时；`PcmEngine.play()` 先 `usbSink.resume()` 再启动 `KeepAlive`，让声音先恢复。
- 输出看门狗：暂停/恢复时清空 `lastFramesSeen/lastFramesAt/lastWatchAt/nudgedAt`，不再拿暂停前的旧时间戳在恢复瞬间补发一次 pause/resume。
- 音频焦点：重新申请焦点后 600ms 内的迟到瞬时失焦回调忽略（此前会立刻把刚恢复的播放再暂停），并在用户播放分支清掉 `pausedByFocus`。

**纸白主题：从纯白改为暖象牙纤维纸面**

- 纸底 `PAPER` 由 `#FFFFFF` 改为暖象牙 `#F1EBDD`，卡片/铭牌 `SURFACE #F8F3E8`、凹槽 `SUNKEN #E9E1D1`、纸边 `HAIRLINE #DDD2BE` / `STROKE #D2C5AF`，保留对比度自动校正。
- 页面底纹：256px 无缝平铺的 `paperTile`（低频云斑 + 细颗粒 + 300 条低透明短纤维 + 纸浆杂点），`steelPlate` 在纸白下返回 `BitmapDrawable`；卡片/铭牌用同系列「纸面」BitmapShader 叠出略亮的独立纸张，并补顶边暖白高光。
- 标题栏/底部页签在纸白主题下透出宿主纸纹，只保留发丝线；凹槽改为更深的暖色内嵌，设置页也改用纸纹背景。
- 新增 `PaperThemeTest`（色温/层次/底纹亮度差）与 `PaperTexturePreviewTest`（Robolectric NATIVE 出图 `/tmp/skeuo-preview/paper/4_纸纹_唱机.png`、`5_纸纹_设置.png`）；`PcmResumeTest` 覆盖初始化中播放、无输出失败、看门狗重置。

**歌单解除 1000 首上限**

- 网易云 `playlist/detail` 的 `tracks` 只返回前 1000 首，但 `trackIds` 是完整的。`Api.playlistDetail()` 现在在 `trackIds.size > tracks.size` 时，按每批 500 首查 `song/detail` 补齐剩余曲目，并按 `trackIds` 原始顺序合并；补齐失败时保留首屏 1000 首，不让整个歌单变空。
- 批量详情通道：`/weapi/v3/song/detail`（`c` 参数）优先，失败回退明文 `/api/v3/song/detail`，最后按 100 首一批退回老版 `/api/song/detail?ids=[...]`；`maxLevelOf` 同时识别 v3 的 `hr/sq/h` 与旧版 `hrMusic/sqMusic/hMusic`。
- `Likes.likedIds()` 兜底只取 `trackIds`，显式 `full = false` 不拉全量详情。
- 登录页打开大歌单时标题实时显示「载入中 X/Y」进度，完成后显示完整曲目数；`PlaylistMergeTest` 5 例覆盖 >1000 合并、分批、乱序返回、补齐失败兜底与不可用曲目跳过。

### 验证（修订后）

- JVM 测试 **290 / 290** 通过（debug + release）；`lintDebug` 仍为 `No issues found.`。
- release 三包正常；主包 ≈418 KB、universal ≈530 KB；JNI 35 个符号、16 KB 对齐、debug 签名。

## 5.7.0（设计系统冻结与内容页统一）

按 5.7 视觉方案动工：不重排主布局，先把组件状态、空/错态、登录方式和仪表信息收进同一套系统。

### 组件状态

- `SkeuButton` 支持真正的禁用态：`setEnabled(false)` 整体降至 42% 透明度、禁用点击/读屏点击；`performClick` 与触摸都检查 `isEnabled`。
- `StatusRow` 增加 `Tone`：NORMAL / OK / WARN / ERROR；右侧值按状态取 `TEXT_PRIMARY / OK_TEXT / WARN_TEXT / DANGER_TEXT`，标签 12sp、值 12.5sp 改用 sp。
- 设置页 5 行状态卡接入 Tone：UAC/AAudio 通道 OK、回退 WARN；未重采样 OK、重采样 WARN；后台已放行 OK、受限制 WARN。
- `HintView` 改走 `Skin.TEXT_SECONDARY/TEXT_TERTIARY`，深色主题不再用固定灰；`SkeletonView` 增深色底盘，并尊重系统“移除动画”。
- `QualityWheel` 内容描述带当前档位，读屏/键盘触发顺序切到下一档；`TabButton` 补 `performClick`。

### 唱机仪表

- `LcdView` 新增 `spec` 页眉规格：与 codec 合并显示为 `44.1/24 FLAC` 这类紧凑读数；`PlayerPage` 从探测到的音频规格写入，未知时不填假数据。
- 质量拨轮吸附动画走 `Motion.duration()`；系统关闭动画时直接落位。

### 内容页

- **专辑页**：封面 64→88dp，背后露出半张手绘黑胶（盘体/音槽/中心孔，随主题切色）；头部增加圆形“播放整张”主按钮；标题 15sp、信息 12sp；空/错态用 `HintView` 浮层，可点击重试；空专辑不再显示旧曲或可播放按钮。
- **搜索页**：失败态“检索失败，点此重试”，点击重新 `go()`；成功/空/本地/清空都禁用重试点击；hint 色按主题取可读色；输入框/间距走 Design Token。
- **评论页**：失败态隐藏骨架并可点击 `reload(true)` 重试；加载/空/成功/无歌曲时不可点；标题 14sp 走 Type Token。
- **登录页**：改成“扫码 / 手机号 / Cookie”三段式切换，同一屏只显示一种方式；切走扫码停止轮询，切回时按 unikey 状态重新 newQr/poll；二维码补 contentDescription；`finishLogin/logout` 的代次清理保持不变。

### 验证

- 新增 `VisualMatrixTest` 4 条：320dp 紧凑屏、深色唱机页、深色设置页、平板重排；截图写入 `/tmp/skeuo-preview/matrix/`。
- JVM 测试 **256 / 256** 通过；`lintDebug` 0 errors；release 三包正常；主包 ≈376 KB。
- 仍未验证：真机 USB 链路、真实深色/大字号/折叠屏观感。

## 5.6.0（视觉打磨：设计 Token、深色材质、唱机铭牌、信息架构）

5.5.0 解决“能看清、窄屏不裁切”；5.6.0 把散落的字号/间距/圆角/阴影收成系统，并把唱机页的“仪表感”补回来。
10 条视觉工作流全部落地，零第三方 UI 库，主包只增加约 3 KB。

### 设计系统

- 新增 `ui/Design.kt`：`Space`（4/8/12/16/24/32）、`Radius`（6/10/14/18/PILL）、`Type`（11/12/14/15/20/28）、`Elevation`（1/2/3.5）。
- `SkeuButton` 的 `textSizeSp` 从 dp 改为 sp，系统字体放大终于对按钮生效；按钮默认圆角/字号改用 Token。
- 设置页分组标题改为 12sp + 0.06 字距 + 三级文字色，组间 24dp、组内 8dp；同级 caption 从 7 条降到 4 条。
- 列表/评论字号改走 `Design.Type`，评论正文 13.5→14sp，歌单副标题 11.5→12sp。

### 颜色与材质

- 新增 WCAG 对比度计算与派生色：
  - `Skin.ACTION`：强调色作为可点文字，自动压暗/提亮到 SURFACE 上 ≥ 4.5:1；
  - `Skin.DANGER_TEXT`：危险文字固定用播放红并保证 4.5:1，不再跟随用户选蓝；
  - `Skin.OK/WARN`：唱机规格条的成功/重采样状态灯；
  - 三套主题 × 六个强调色全部通过 4.5:1 测试（最小 4.5003）。
- 深色材质新增 `RAISED/SUNKEN/DARK_RIM`：卡片用抬起面 + 顶边冷高光 + 底部环境影，按钮加 1px 顶边高光和阴影，不再是纯色块。
- 深色评论名、选中歌名、搜索高亮、歌单红心文字改用可读色。

### 唱机页 / LCD / 封面

- 规格条新增 **LOCK / SRC / USB / AA** 前缀：UAC 且源/输出采样率与位深一致显示绿色 LOCK；不一致显示琥珀 SRC；规格条主行跟随状态变色。
- 唱盘封面 180ms 淡入；无封面时盘心显示歌名首字，连首字都没有时显示音符，不再是一块空白白圆。
- LCD 扫描线透明度略降，屏幕底边加一条玻璃反光，保留点阵/玻璃斜反光/分段进度。
- 图标线宽收敛为 `.10s / .12s / .14s` 三档，导航、状态、强调动作各用一档。

### 页面与启动

- 页面转场加轻微纸页层次：拖动时按位移缩到 0.988，Tab 进场 0.994→1，翻页 0.992→1；所有入口无条件复位 scale，不残留。
- `Motion` 支持系统“移除动画”：`ANIMATOR_DURATION_SCALE<=0` 时按压/进场/回弹直接落终态，页面转场时长 0。
- Android 12+ 启动页使用拟物底色 + 黑胶图标；`values-night` 启动底色改深，避免夜间闪灰白；自适应图标补一道克制的唱臂和轴心。

### 验证

- 252 个 JVM 测试全过（新增 DesignTokenTest 6 条、SkinContrastTest 2 条）。
- `lintDebug` 0 errors；release 三包正常；主包 ≈373 KB。
- 仍未验证：真机 USB 链路、真实深色/大字号/折叠屏观感。

## 5.5.0（源码审查更新：平台合规、数据安全、直出可靠性、深色可读性）

5.4.3 是一次“把已知坑补完”的维护版；5.5.0 则按 8 个并行审查线程（USB / 播放 / UI / 网络 / 存储 / 构建 / 架构）逐文件过了一遍，
只做有代码证据、可回归的改动，不引入任何第三方依赖。

### 平台与发布

- **targetSdk 36 / compileSdk 36**：Google Play 2026-08-31 起要求 API 36；AGP 8.7.3 → **8.13.2**，Kotlin 2.0.21 → **2.2.21**，Gradle 8.9 → **8.13**。
- **返回键迁移**：API 33+ 注册 `OnBackInvokedDispatcher`，26–32 保留 `onBackPressed`；target 36 下不再出现“返回键完全没反应”。
- **edge-to-edge**：系统栏图标明暗跟随 `Skin.dark`，横屏刘海 `safeInsetLeft/Right` 也纳入 padding。
- **明文流量收口**：移除全局 `usesCleartextTraffic=true`，改为 `network_security_config`，仅放行网易云媒体域；API 仍全程 HTTPS。
- **R8/JNI**：改用 `-keepclasseswithmembernames ... { native <methods>; }` 统一保留 34 个 JNI 入口，不再整类 keep。
- **原生硬化**：`-fvisibility=hidden`、`-z relro -z now`；16 KB 页对齐保持。
- **CI**：从 `test assembleRelease` 改为 `lintDebug test assembleRelease`，加缓存、最小权限、报告上传。
- **合规**：补 `THIRD_PARTY_NOTICES.md`（ALAC Apache-2.0、stb/minimp3/dr_wav、Kotlin stdlib）。

### USB UAC 直出

- **P0：`USBDEVFS_CONNECT` 用法错误**。原来 `ioctl(fd, USBDEVFS_CONNECT, 0)` 在 usbfs 顶层无 handler，返回 `ENOTTY`，
  退出独占后内核 `snd-usb-audio` 从未真正绑回；改为 `USBDEVFS_IOCTL{ ifno, CONNECT }`，对 AS/AC 接口逐个重绑。
- **包长按整帧校验**：44.1k/24bit HS 的理论包长 5.5125 帧，native 会周期性发 6 帧；`need` 改为 `ceil(fpp) × 帧字节`，
  端点只有 34 字节时不再接受、静默少 9.3% 采样（听感整体偏低）。
- **反馈端点宽度按协议**：UAC2 固定 4 字节 16.16、UAC1 固定 3 字节 10.14；描述符不一致时关闭反馈，退回吞吐自校准，
  不再按错误宽度解码成 4 倍/0.25 倍速度。
- **切 alt 后回读采样率**：UAC2 `setInterface` 后再次 `GET_CUR`，被设备复位到 48k 时重设一次，仍不一致则回退，避免变调。
- **GET_RANGE 不完整时降级**：严格速率过滤选不出 alt 时，去掉过滤再试一轮，由 `setRate` 回读兜底。
- **缺 `bNrChannels` 的 alt 直接丢弃**：不再默认 2 声道，避免 2 声道帧喂给 6 声道端点导致速度×3。
- **UAC2 bmControls 按 bit0+bit1 判定**：`01` 只读、`11` 读写；不再对只读时钟发 SET。
- **UAC1 wIndex 回退同时切 recipient**：`0x22/0xA2` → `0x21/0xA1`，需要该回退的固件不再 STALL。
- **native 断言**：`maxPacketBytes / frameBytes < ceil(spp0)` 时 `nativeOpen` 直接失败，由上层回退，而不是静默丢帧。

### 播放可靠性与数据安全

- **输出端 3 秒无进展看门狗**：AudioTrack/AAudio/UAC 的 `write()` 持续返回 0 时抛错触发 `onFail`，
  修掉“播放键亮着、进度冻结、永不回退”的假活状态。
- **Gapless 源泄漏**：`decodeFlac` 用 `try/finally` 关闭当前 `FlacSource`；tee 在 `inputStream` 失败时也关闭 `.part`。
- **离线播放缓存**：取直链失败 / 接口回空时，从 `AudioCache` 按音质从高到低找已落盘文件直接播放，断网不再对着已缓存歌干瞪眼。
- **网络错误不再永久拉黑 MediaPlayer**：`-1004/-110/-1007` 只回退当前这首，不写 `mediaUnusable*`，一次弱网不会改掉以后所有歌的路线。
- **下载 Android 8/9 必修**：`cacheDir → 公共 Music` 不再 `renameTo`（跨挂载点必 EXDEV），改为目标目录 `.part` 流式复制 + `fsync` + 长度校验 + 成功后删旧 + `MediaScanner` 通知。
- **下载完整性**：`Http.download` 只接受 200，校验 `Content-Length` 与实际字节数，截断文件不再入库；MediaStore 改为“先写新文件、成功后再删旧条目”，失败不丢旧副本。
- **索引不被失败查询清空**：MediaStore cursor 为 null / 目录不可读时返回失败而不是空列表；`clearAll` 失败返回 -1 且不清索引。
- **本地曲库索引迁到 `filesDir`**：清缓存不再清掉纯本地曲库的 id / 匹配 / 歌词；旧的 `cacheDir` 索引启动时自动迁移。
- **登录态原子写**：`saveSession` / `logout` 单次 `edit()`；`mergeCookies` 加锁并支持服务端空值删除，减少并发 Set-Cookie 丢登录。
- **日志线程安全**：`SimpleDateFormat` 改 `ThreadLocal`，`log()` 整体兜底；日志文件 8MB 轮转、分享/复制只带最近 4000 行。

### 设计 / 交互

- **深色主题可读性**：SkeuButton、导航键、Tab、红心、歌词、评论正文全部改走 `Skin.TEXT_*` / `Skin.accent`；深色下不再出现“深底深字”。
- **窄横屏控制条**：640dp 横屏左栏只有约 314dp，原“拨轮 66 + 定宽 196 + 两圆键 84”必然溢出；规格条改 `weight=1` + ellipsize，控制条 56→64dp，USB/模式键不再被裁。
- **慢点按不再无响应**：唱盘 350–620ms 松手原来落进长按与轻点的空档；现在只要长按未触发、位移在 slop 内就按轻点处理。
- **切歌封面先清空**：URL 变化立即清旧封面，异步新图到达前不会在抽纸动画里看到上一首封面；封面请求 300→600px。
- **独占状态灯说真话**：绿灯改看 `uacActive || exclusiveActive`，回退 AudioTrack 时显示“独占已请求 · 当前回退”，不再一直亮绿。
- **清空下载二次确认**：第一次点只进入“确认?”态，3 秒内再点才删；删除失败会明确提示且不清索引。
- **设置页后台限制**：新增“后台”状态行和电池优化入口，UAC 被冻结时不用去唱机页等临时提示。
- **无障碍**：唱盘/LCD/歌词/音量滑块补 `contentDescription`；音量 ± 键补语义。

### 网络 / 歌词

- **`urls` 空 data 继续降级**：v1 端点 200 但 `data` 为空时不再当成“无版权”，继续走老 weapi / legacy。
- **JSON null 过滤**：`optString` 把 JSON null 变成字面量 `"null"` 的问题统一在 `str()` / `lyricOf()` 里挡掉。
- **YRC 括号歌词**：字文本改为两个时间标签之间的整段内容，`(Live)` 不再被截断。
- **本地 LRC 编码**：先 UTF-8，出现替换字符回退 GB18030，并去掉 BOM；老中文歌词不再乱码。
- **歌词磁盘 LRU**：读命中刷新 mtime，常听歌不被“最久没听”误删；清缓存同时清 lrc / img。
- **状态栏歌词**：`begin` 先清 lines 再写 songId；当前行二分查找；Flyme 判定缓存，300ms ticker 不再线性扫全表。

### 验证

- `./gradlew lintDebug test assembleRelease` 全过；244 个 JVM 测试（新增 UAC2 反馈宽度 / 缺 AS General / 时钟控制位、YRC 括号、窄横屏、日志并发）。
- 34 个 JNI 符号导出；`libskeuoaa.so` LOAD 段 16 KB 对齐；release 三包正常产出。
- **仍未验证**：真机 USB 行为（claim/setInterface/control transfer/URB、关独占后驱动重绑）、真实弱网与离线缓存命中。这些只能在硬件上确认。

## v6.5（歌词取不到的真因：weapi 端点已死，兜底用的 lv=1 只覆盖四成歌）

现象是"有些歌明明有歌词，App 里却是空的，而且不是固定的那几首"。
两份同时段的日志给出了关键对照：同一版本、同一分钟，赵雷那批全空，
安溥《最好的时光》正常 36 行——**跟歌有关，跟网络和缓存都无关**。

拿 10 首歌逐条打接口，三件事一起露出来了：

| 通道 | 结果 |
|---|---|
| `weapi /weapi/song/lyric` | **HTTP 200 + body 0 字节**，连有词的歌也空 → 端点整体不可用 |
| `/api/song/lyric?lv=-1&…&yv=-1` | **10/10 有内容**，标准 LRC ＋ 逐字 yrc，正文最全 |
| `/api/song/lyric?lv=1&kv=1` | 只有 2/10 有内容（老格式，赵雷那批全 0） |

而代码里的顺序恰好是 **weapi 优先、`lv=1` 兜底**：weapi 抛"空 body"，掉到 `lv=1`，
四成的歌在这里也被判成"真没歌词"，于是显示"暂无歌词"。

**改法**：`lv=-1` 升为主通道（标准 LRC，现有 `Lrc`/`Yrc` 直接能吃），
`lv=1` 和 weapi 降为兜底。`/api/song/lyric/v1` 虽然 100% 有内容，但返回的是
**JSON-LRC**（`{"t":0,"c":[{"tx":"…"}]}`），解析器吃不了，暂时不用。

**顺带加了通道级日志**（只在歌词路径打）：
`weapi` / `legacy` 各加 `tag` 参数，记录 `http` / `body` 字节数 / `code`，
空 body 单独一行 `EMPTY body`。以后"某首歌没词"能直接看出是端点、参数还是解析的问题，
不用再靠猜。日志形如：

```
[lrc] id=447926067 chan=lv-1 http=200 body=1024B
[lrc] id=447926067 chan=lv-1 code=200 ok
[lrc] id=447926067 chan=lv-1 -> lrc=795B yrc=4396B
[lrc] id=447926067 net lrc=35行(795B) yrc=31行(4396B) -> 31行
```

## v6.4（歌词落盘：缓存了歌，断网也能看词 ＋ 金标 32dp）

歌词一直只活在内存里（LRU 12），断网就没了。于是"缓存了音频的歌"离线只有歌名，
和"缓存"这两个字对不上——缓存解决的只是"能听"，没解决"能看"。

**① 磁盘层**

`LyricStore` 里加 `cacheDir/lrc/<id>.json`，存 **lrc / yrc 原文**（不是解析后的行）：
选源策略以后改了不用洗缓存。写 `.tmp` 再 rename，进程被杀不会留半截 JSON；
读到坏文件直接删掉，下次联网重来。

取词顺序改成**先磁盘后网络**：磁盘命中就完全不联网（离线唯一来源，在线也省一次请求）。
只落"解析出内容"的结果——`纯音乐，请欣赏` 这类占位不写盘，否则"没词"会被固化成永久结论。

淘汰按条数（800 首，约 10 MB），独立于音频那套"天数 / 容量"：两者体积差两个数量级，
混在一起只会让策略变复杂。目录跟音频同在 `cacheDir` 下，清缓存一起走，不留孤儿。

**② 老缓存回填**

升级上来的用户手里可能已经有几十上百首缓存，但它们的歌词从没落过盘。
`App.onCreate` 的清扫线程里补 12 首（`LyricStore.prefetch`），走独立单线程，
不碰 `NowPlaying` / `inflight`，不占 `Tasks` 那 4 个位置。

**③ 断网时不再挂线程**

`Api` 里的 `HttpURLConnection` 没设超时（默认无限）。离线时每首歌的歌词请求都会
一直挂着，`Tasks` 池只有 4 个线程，很快被占满，封面和列表一起卡。现在磁盘未命中
且无网络时直接抛 `IOException("offline")`，立刻收工。

**④ Hi-Res 金标 36dp → 32dp**

实测 96px @3x（36dp 是 108px）。金标挂在容器右下角、由 `place()` 的 clamp 约束，
所以变小只会向**右下角**内缩，左上角几乎不动（925→926 px），不会更压唱盘。

## v6.3（歌词：后台切歌状态栏不更新 + 部分歌明明有歌词却显示"暂无"）

三个独立成因，都出在"歌词由谁负责加载"这件事上。

**① 后台自动切歌，状态栏歌词卡在歌名**

歌词原来由 `PlayerPage` 自己请求——只有播放页**可见**时才会跑。后台切歌没人
请求，`NowPlaying` 还停在上一首，`StatusBarLyric.currentLine()` 里
`NowPlaying.songId != song.id` 直接返回 null，通知 ticker 就兜底成 `song.name`。

更常见的一条路径是 gapless：`onGaplessSwitch()` 只换 index 和直链，
**不经过 `prepare()`**，连"切歌"这个动作都没有。

改法：新增 `LyricStore`（请求 / 解析 / 缓存 / 重试），`Player.prepare()` 与
`onGaplessSwitch()` 都调 `ensure(id)`，与页面可见性彻底解耦；
`NowPlaying.begin(id)` 只在**真换歌**时清空（同一首重建输出不清，否则切 USB 会闪一下）。

**② 有些歌明明有歌词，界面却是"暂无歌词"**

- 请求失败后 `lrcFor` 被锁死，同一页面生命周期内永不重试——一次网络抖动就永久空白。
  现在失败只做 20 秒冷却，进页面 / 切回来都会再试。
- weapi 回 200 但 lrc、yrc 都是空串时，原来不会降级；现在空结果也再试
  `/api/song/lyric?lv=1`（实际遇到过这种歌，老接口能拿到）。
- yrc 有时只做了副歌，原来"有 yrc 就整段替换 lrc"，主歌会凭空消失。
  现在按行数比选源：yrc 不少于 lrc 的 85% 才用。

**③ 顺手**：状态栏歌词跳过开头的"作词 : xxx"制作人员行——前奏期间停在歌名，
比循环滚动制作名单自然。

新增 8 条单测（213 全绿）：yrc/lrc 选源、纯音乐占位、空行不影响比例、
NowPlaying 换歌才清空。

## v6.2（LCD 播放/暂停图标语义反转 + Hi-Res 官方标统一）

两处纯观感改动，不碰播放链路。

- **LCD 小图标改成"画按下后会发生什么"**：正在播放显示两竖条（按下去＝暂停），
  暂停时显示三角（按下去＝播放）。此前画的是"当前状态"，和图标本身的动作语义相反。
- **Hi-Res 金标两套皮肤统一成官方标**：原来灰蓝主题画"金色贴纸"、纸白主题画
  "扁平金印"，两套自绘变体的字距和层次都不像官方认证标。现在统一用同一枚
  `res/drawable-nodpi/hires_badge.png`（192×192），`HiResBadge` 只做等比缩放 + 居中，
  不裁圆角也不描边 —— 标自带金框，任何加工都会让它不像官方标。
- 金标尺寸从 62×26（横向长条）改为 **36×36 见方**；`DeckFrame.place()` 增加
  `extraOut` 参数，金标额外外推 9dp —— 方标的角在 45° 方向投影比长条短，
  不外推就会压到盘沿。

## v6.1（拖动落针后进度/歌词"加速追赶"——位置源头的限幅器问题）

日志 `skeuo-log-20261029-230628` 现场：松手落针到 105938，界面却先从
1:45.9 闪回 0:06.9，然后以约 **4.5 倍速爬了 31.9 秒**才追上真实位置。

根因不在歌词控件（v5.5 那次改的是 `LyricsView` 的 >1500ms 吸附），
而在**位置源头** `ProgressGate`：

- `Player.endScrub()` 只把目标塞进 `PcmEngine.pendingSeek`，真正 seek 由
  解码线程稍后执行（实测 **350ms**）；
- 这 350ms 里后端报的还是"落针前"的旧位置 6885，而 `accept()` 在
  `anchorMs < 0` 时会把它**当成新锚点**；
- seek 完成后 live=106338，差值 9.7 万毫秒触发 `MAX_RATE=1.5x` 限速，
  按实际读取间隔折算就是 4.5 倍速 → 爬 32 秒。
- 顺带解释了歌词吸附为什么一直没生效：`Player.position` 每帧只前进几百毫秒，
  永远够不到 1500ms 阈值。

改法：

- `ProgressGate.reset(expected)`：带期望位置。后端没跳到目标之前一律返回目标值，
  **不建立锚点**（既不闪回、也不爬行）；到达（差 ≤ 2s）即直接接上。
- 只等"后端还没走到目标"（`v < expect - 2s`）这一种情况；后端读数反而超过
  目标一大截时不等，避免换歌从断点续播时被目标值钉住。
- 兜底 `lastTargetMs`：等超时（10s）后才到达目标，仍识别为合法瞬移一次跳到位。
- `Player` 里 11 处 `gate.reset()` 全部带上期望位置（seek / endScrub /
  beginScrub / 换输出 / onReady / 断点续播 / 网络中断）。

新增 3 条测试（205 全绿）：复刻日志时序的
`scrub_release_does_not_fall_back_then_crawling`、超时后才到达的
`late_seek_arrival_jumps_instead_of_crawling`、跑飞仍被限幅。

## v6.0.1（缓存可见性：为什么界面上一直不更新）

用户反馈"缓存数据不更新"。查下来是三个原因叠在一起，都不是写入坏了：

- **设置页只在构建时读一次**：设置页是常驻页面，切走再回来不重建，
  数字永远停在第一次扫到的值。`onShow` 补一次刷新，`ticker` 每 5 秒再扫一次。
- **写入只发生在 FLAC 自解码那条路**：音质选标准/较高（mp3）时走 MediaPlayer，
  拿不到字节流，缓存必然是 0 首。界面上直接写清楚"当前音质是有损，不落盘"，
  并把缓存目录一起显示出来。
- **读取此前只在自解码路径**：现在 `playUrlMedia` 也先 `AudioCache.hit()`，
  命中就 `setDataSource(本地路径)`——独占听过一遍的歌，切回普通模式也不用重下。

新增 `FlacCacheE2ETest`（3 条）：本机 HTTP 喂真 FLAC，断言播完确实落盘、
断网后能命中、seek 走本地字节。这样"到底有没有写"不再靠看界面猜。

## v6.0（新增：音频落盘缓存，三参数）

只服务 FLAC 自解码 / 独占这条路径（`FlacSource` 在读到字节流时顺手 tee 一份），
MediaPlayer 与 MediaCodec 拿不到字节流，不接入。

- **`AudioCache`**：`cacheDir/audio/<songId>-q<quality>.flac`；写 `.part` →
  长度与 `Content-Length` 一致才 `rename` 提交；命中只认 `.flac`，永远读不到半截文件。
  拿不到长度（分块传输）就不缓存。
- **三个参数**：保留天数 `Prefs.cacheDays`（0 = 不按时间淘汰，**不是**关缓存）、
  容量上限 `Prefs.cacheMaxMb`（软上限）、在用保护 `pinned`（当前曲 / 无缝切换后的新曲）。
- **冲突裁决**（`planEvict`，纯函数可测）：保护优先 → 先时间后容量（容量按剔除后重算）
  → 容量降不下来就停在超限，不删正在播的那首。
- **接入**：`Player.startPcm` 换手保护 key；`onGaplessSwitch` 跟着换；
  `FlacSource` 命中后直接读本地（seek 也走本地 `channel.position`，不再依赖服务器 206）。
- **一致性**：读失败 / 解码截断时 `discardCache()`，避免 `reopen` 反复命中同一个坏文件。
- **清扫**：冷启动后台一次 + 每 4 次 commit 抽查容量；关总开关则清空（保留正在播的）。
- 设置页新增"缓存"卡片：开关 / 保留档位（不限·1·3·7·30 天）/ 容量档位（512M–4G）/ 占用与清空。

## v5.9.1（横屏唱盘对齐规格条；歌词圆角跟 LCD 一致）

- **横屏唱盘往左挪**：唱盘原先按左栏居中，但控制条从行首排（拨轮占 66dp），
  银色规格条整体偏左，唱盘看着就"没对齐"。现在给 `DeckFrame` 一条目标竖线
  `specCenterX`，横屏时圆心落到规格条中心（66 + 8 + 196/2 = 172dp）上；
  竖屏仍然按容器居中（回调返回 -1）。目标值按 dp 算，**不依赖规格条是否
  已布局**——左栏里 deck 排在控制条之前，onLayout 时规格条还在 0 位。
- **歌词纸面圆角 = LCD 圆角**：抽 `Skin.LCD_RADIUS_DP = 11f`，`LcdView`
  的塑料边框与歌词卡共用，不再一处 11dp、一处 2dp。

## v5.9（用户反馈二连修：竖屏规格条内容缺失；横屏歌词下方一大块空）

只动横屏 + 删一处竖屏回归，竖屏其余与 v5.5 保持完全一致。

### 1. 竖屏规格条被截断（v5.7 引入的回归）

现象：规格条显示 `44.1 kHz / :`，"24 bit" 没了。根因：v5.7 在控制条中间加了
**弹性占位（spacer）**，且竖屏也设为 VISIBLE——规格条的 weight=1 只分到一半
剩余宽度，文字放不下。v5.5 根本没有 spacer（规格条吃满剩余宽度，圆键自然被
顶到行尾）。**删掉 spacer**，竖屏控制条恢复 v5.5 原样。

### 2. 横屏重排：控制条只在左栏，右栏伸到页面底

现象：歌词下面还有一大块空。根因：控制条**横跨整屏**，它的右半边（LCD 搬走
之后）全空着，而右栏歌词只能长到控制条上沿。改为左右两栏、各自伸到页面底：

- **左栏** = 唱盘（weight=1）+ 控制条 56dp（拨轮 · 规格定宽 196dp · 模式 · USB）
- **右栏** = LCD 78dp 上 / 歌词 weight=1 下，底边与左栏控制条底对齐
- LCD 高度 78dp（与竖屏同规格）：内容按固定 dp 排到约 65dp（分段进度条底线），
  62dp 会裁、78dp 完整；宽度对齐歌词（同吃栏宽），内容一项不减，无需缩字。
- `applyStripLayout` 删掉"横屏把 LCD 塞进控制条"的分支（v5.8 遗留），
  LCD 归属由 `buildSkeuo` 一处决定：竖屏在唱盘下、横屏在右栏顶。

测试新增 `landscapeColumnsShareBottomEdge`（左右两栏底边齐平、歌词高度 > LCD）。

## v5.8（致命：切到 FLAC 后彻底播不出；横屏布局重排）

### 1. P0：切到无损（24bit FLAC）后连点 4 次播放都是"输出中断"

**日志现场**（魅族 20 / Android 16）：

```
02:50:08.866  playUrl type=mp3  br=320000   mediaOk=true
02:50:08.928  media fail what=-38            ← 62ms 就报错
02:50:09.010  PCM 起来 out=s16/2ch written=13131   ← 正常
02:50:09.122  mediaPlayer unusable: remembered for this device
02:50:13.876  切音质到 q=2（flac 1517777）startAt=4760
02:50:14.169  [flac] output=AudioTrack 44100Hz 2ch float=true
02:50:14.531  pcm fail: AudioTrack 输出中断   head=0 written=0
02:50:15~20   重试 3 次，全部同样的 float、同样的 written=0
02:50:21 起    playing=0 dur=0，彻底卡死
```

两个独立的坑叠在一起：

**坑 A：`mediaUnusable` 的判据是反的（v5.7 引入）**

`onReady` 里写的是「共享 PCM **成功** ⇒ MediaPlayer 不可用」。这个推论不成立——
PCM 能响只说明自解码通道通，推不出系统解码器坏了。后果是**一首 mp3 踩坑就把
FLAC 一起拉黑**：第二首 `mediaOk=false`，系统解码器连一次机会都没有，
而 FLAC 恰恰是它最稳的格式。

**坑 B：float AudioTrack "建得起来、写不进去"**

`PcmEngine` 里 `srcBits > 16 → preferFloat = true`。这台机器上
`getMinBufferSize` 对 float 给正常值、`AudioTrack.Builder.build()` 不抛、
`getState()` 也是 `STATE_INITIALIZED`，**只有 `write()` 无条件返回负值**。
于是 24bit 源必然 `written=0` → 立刻报"输出中断"，重试多少次都一样。
（mp3 那次侥幸活下来，是因为它对 float 的 `getMinBufferSize` 返回了异常值，
被降级到了 s16。）

**修法（5 条）**

1. `mediaUnusable` **只能由 MediaPlayer 自己报错/超时置位**，删掉"PCM 成功就拉黑"；
   并且**按音源类别分开记**（`Prefs.mediaUnusableLossy` / `...Lossless`）——
   解不了 mp3 与解不了 24bit FLAC 是两件事。MediaPlayer 真出声了会清除对应类别，
   结论可以自愈（换 ROM / 系统更新不必清数据）。
2. `openTrack` 建好 float track 后 `probeWritable()` 先写一撮静音探一下：
   写不进去就当场降级到 16bit，别等解码线程里才发现。
3. PCM 失败**允许一次性回退 MediaPlayer**（原来是 `allowMediaFallback=false` 写死）；
   每轮 prepare 只回退一次，防止两条通道互相踢皮球。
4. MediaPlayer 首播报 -38（NuPlayer generic error，60ms 内就来）**先原样重建一次**：
   这更像首播竞态而不是"解不了"。
5. 同一个起播点连着失败两次 → 第三次退回 `startAt=0`（那个 seek 点本身可能有毒）。

### 2. UI：红心归位 + 横屏控制条重排

- **红心回到 v5.5 的位置**：唱盘区**左上角**，横竖屏都居左。v5.6/5.7 把它当角标
  沿盘面对角线推到盘外，不是用户要的。现在不再交给 `DeckFrame` 摆位，走 FrameLayout 的
  `Gravity.TOP|START`。Hi-Res 金标仍贴盘外右下角。
- **横屏两个圆键（USB / 播放模式）往左靠**：收掉弹性占位，它们紧跟着规格条排，
  不再孤零零挂在行尾。竖屏保持原位（一行本来就短，挤左边会跟拨轮打架）。
- **让出的右侧放一台完整版 LCD**：原先横屏右栏顶部那条 LCD 只有 62dp，
  点阵屏底部的分段进度条被裁掉了，看着就像"横屏的 LCD 没有进度条"。
  现在它进控制条右侧、拿满 **72dp**（控制条同步从 56dp 提到 72dp），进度条完整。
- **右栏整块还给歌词**：横屏本来就矮，省下那一条 LCD 全给歌词纸面。

### 验证

`OrientationTest` 改/增 4 条：`landscapeSplitsIntoTwoColumns`（右栏现在整块是歌词）、
`portraitLcdStaysAboveStrip`、`heartSitsTopStartInPortrait` / `...InLandscape`。
全量 **182 个测试通过**。Release 包 R8 + lintVital 通过，签名有效，
JNI 符号 25/25，`lib/*/libskeuoaa.so` 的 LOAD 段 16KB（0x4000）对齐。

## v5.7（致命：每次进去第一首歌无声；横屏角标与规格条）

### 1. P0：每次冷启动后的第一首歌没有声音

**现象**：独占关着时，进入 App 后播的第一首歌**完全没声音，但进度照走**；
再点一次、或播下一首就正常。

**根因**：`Player.mediaUnusable`（"这台设备的 MediaPlayer 放不出声"）只存在**内存**里。

- 进程启动时它是 false → 第一首必然走 MediaPlayer；
- 这台设备/ROM 上 MediaPlayer 不出声（代码里早就记过这个兼容问题），
  等报错或看门狗超时才回退到 MediaCodec + AudioTrack；
- 回退成功后 `onReady` 把它置 true → **本进程后续每首都直接走 PCM，一切正常**；
- 标记既不按歌重置、也不落盘 → **每个进程都要重交一次学费**。

**修法**：这是"设备兼容事实"，不是"本次播放状态"，必须跨进程保留。

- `Prefs.mediaUnusable` 落盘；`mediaUnusable` 的 getter 取 `内存 || Prefs`，
  setter 只记"坏"不记"好"（一次成功不足以证明以后都行）；
- `stop()` / `setBitPerfect()` 里置 false 只清内存副本，不推翻已落盘的结论；
- 看门狗 8s → **2.5s**：它是给"第一次踩坑"兜底的，8 秒干等看起来就是"点了没反应"。

> 副作用：一旦判定，后续起播都走共享 PCM（MediaCodec + AudioTrack）。
> 系统音量、路由与 MediaPlayer 一致，功能无损失；清除数据即恢复。

### 2. 横屏：角标不再压在唱片上

v5.6 把红心 / Hi-Res 金标按唱盘**方框的角**摆。唱盘放大后，它们正压在唱片、
甚至压在唱臂上。改成沿 45° 对角线推到**盘面（内切圆）之外**，
推不出去（竖屏没有留白）就夹回容器、退化成贴着盘角。

### 3. 横屏：规格条不再被拉成长条

那条显示采样率/位深的银色凹槽在控制条里是 `weight=1`。竖屏正好排满；
**横屏控制条横跨整屏**，`weight=1` 就把它拉成七八百 dp 的一条，中间只躺两行小字。

横屏改成定宽 196dp（够放 `192 kHz / 24 bit` + `FLAC 9216k`），
剩余空间交给弹性占位，两个圆键仍贴行尾。控制条只建一次，
所以 `onConfigChanged` 里也要重算，否则旋屏后宽度不跟着变。

### 验证

`OrientationTest` 新增/改写 3 条：`landscapeDeckFillsColumn`、
`badgesStayOffThePlatter`（角标中心必须在盘外、且不能被容器裁掉）、
`landscapeSpecPlateIsNotStretched`（横屏规格条 ≤ 220dp）。全量 179 个测试通过。

## v5.5（歌词大跳变瞬移吸附）

### 现象与真因

v5.4 修完两处「调进度歌词不走」后，实测仍有残余：seek 到远处，歌词**不会马上
到位，而是加速追过来**。这不是没跟上，而是滚动方式用错了场景——

`LyricsView` 的自动跟随是指数平滑：`center += (target - center) × (dt / 150ms)`。
对**相邻行**切换这是漂亮的滑动（行与行之间是滑过去的，不是跳过去）；
但 seek 后 `target` 与 `center` 隔着几千像素，指数收敛每帧只走剩余距离的
固定比例，视觉上就是「先慢、后快、最后飘到位」——看起来像歌词在追赶进度。

### 修法

`progress()` 检测到位置跳变 >1500ms 时，除清 `manualUntil` 外，同时把
`aligned` 置回 false：下一帧直接 `center = target` 吸附，一次到位。
相邻行的平滑滚动不受影响（小步进不会触发 1500ms 阈值）。

`LyricsFollowTest` 三个用例钉住行为：相邻行必须平滑、大跳变必须瞬移、
手动浏览窗口必须被 seek 清除。

## v5.4（横屏 / 平板适配；歌词跟随修复；去掉逐字特效）

### 1. 横屏与平板

`AndroidManifest` 里一直写着 `screenOrientation="portrait"`，而 `MainActivity` 里
**早就写好了 landscape 分支**（栏高压薄、限宽放宽、`contentHeightPx()`），
只是从来没有生效过——那几行是死代码。

放开的方式：

| 项 | 改动 |
|---|---|
| 方向 | `portrait` → **`fullUser`**（尊重系统自动旋转开关；锁竖屏的用户不会被强行转） |
| 重建 | 声明 `configChanges=orientation\|screenSize\|screenLayout\|smallestScreenSize\|keyboardHidden\|uiMode` |
| 通知 | `onConfigurationChanged` 里遍历页面调 `SkeuoPage.onConfigChanged()` |

为什么必须 `configChanges`：旋转时 Activity 重建会走一遍 `onDestroy/onCreate`，
页面 View 树全丢、UAC 独占会话要重新 prepare（用户听到一次断音），
专辑页这种依赖 `albumId` 的页面还会被迫退回唱机页。

**唱机页横屏重排：**

```
竖屏                          横屏
┌──────────┐                ┌────────┬──────────┐
│   唱盘    │                │        │   LCD    │
├──────────┤                │  唱盘   ├──────────┤
│   LCD    │                │        │  歌词纸面 │
├──────────┤                ├────────┴──────────┤
│  控制条   │                │      控制条        │
├──────────┤                └───────────────────┘
│  歌词纸面 │
└──────────┘
```

横屏把控制条横跨底部（宽度够，拨轮 + 规格 + 两个圆键排一行很自然），
上部左唱盘、右 LCD + 歌词。

唱盘直径也跟着改：竖屏是「屏宽 × 0.78」，横屏改用**左栏可用高度**
（`hDp - 导航栏 - 标签栏 - 控制条 - 边距`）。按屏宽算会把唱盘顶出可视区。

平板限宽：560 → **720**（竖屏）/ **980**（横屏），判定用 `smallestScreenWidthDp >= 600`。

**重构的坑（被单测抓到）：**

`buildSkeuo()` 要能重复调用，所以把「容器内容」拆成只建一次的部分
（`buildDeckOnce()` / `paper()` / `strip()`）。第一版直接重排会崩：

```
IllegalStateException: The specified child already has a parent.
```

`removeAllViews()` 只摘**直接**子 View。横屏时 `deck` / `lcd` 挂在中间的左右栏容器里，
那个容器被丢弃后它们的 `parent` 仍然指向它，再 `addView` 就炸。
修法是新增 `detach(v)` 显式摘干净。

`OrientationTest` 五个用例锁住这个行为：竖屏堆叠、横屏双栏、平板竖屏、
以及**两种方向下各连续重排 3 次**。

### 2. 调进度时歌词不跟随

两个独立成因，都修了：

**a) 松手后跳回旧位置**

```kotlin
override fun onScrubEnd(ms: Long) {
    Player.endScrub(host, ms.toInt())
    refreshTime()      // ← 读 Player.position
}
```

seek 是异步的。这一瞬间 `Player.position` 还是落针**前**的旧值，
于是歌词和进度条先跳回去，要等下一个 tick（250ms / 暂停时 1s）才纠正。
改成 `refreshTime(ms)`：用指尖松开时的位置，本来就比 `Player.position` 准。

**b) 手动翻歌词后的 3 秒窗口**

`LyricsView` 在用户上下拖动歌词时会设 `manualUntil = now + 3000`，
这 3 秒内当前行不跟随进度（设计如此，否则手一松就被拽回去）。
但用户紧接着去拖唱盘时，这个窗口还开着——表现就是「歌词钉住了」。

现在两处兜底：

- 新增 `LyricsView.resumeFollow()`，`onScrubStart()` 里调用（拖进度 = 明确要跟随）；
- `progress()` 检测到位置大幅跳变（> 1.5 秒）也自动清掉窗口，
  覆盖点歌词跳播、seek 后重建等场景。

### 3. 去掉逐字歌词特效

原来当前行会垫一层同字号灰字，再用 `clipRect` 把「已唱」部分裁出来叠成亮色。
中文逐字推进像打字机，裁切边界在高 DPI 上还有毛刺，观感并不好。

现在统一按整行处理：**放大加粗 + 190ms 淡入 + 从 0.975 浮到 1**（这套过渡本来就有，
只是以前被逐字分支绕过了）。顺带删掉 `curDim`——每换一行少构建一个 `StaticLayout`。

逐字数据（`Lrc.Line.words`）仍然照常解析，只是不再参与渲染；
以后想做回来不用动解析层。

体积：182 → **183 KB**。

## v5.3（UAC 独占的软件音量：高精度 dB 音量条）

v5.2 修好 P0 之后独占能建立了，但立刻暴露下一个问题：**独占之后系统音量失效**。
UAC 直出绕开了 AudioFlinger，音量键 / 系统音量条对这条通道**完全不起作用**；
没有硬件音量旋钮的 DAC（绝大多数小尾巴）此时根本没法调音量——只能靠拔出来调。

### 为什么只能做软件音量

这条通道上没有任何音量控制点：

| 位置 | 独占时是否可用 |
|---|---|
| 系统音量（AudioFlinger） | ❌ 已被绕开 |
| AudioTrack.setVolume | ❌ 没有 AudioTrack |
| UAC Feature Unit 的音量控制 | ⚠️ 规范上有，但大量 DAC 没实现，
或只支持很粗的档位，而且要在 claim 之后再发 class-specific 请求，兼容性极差 |
| **对 PCM 做数字衰减** | ✅ 唯一稳定可控的做法 |

所以这一版在 `PcmFormat` 的转换层做数字衰减——它是所有 PCM 通往 DAC 的必经之路。

### 满档必须精确等于 1.0（bit-perfect 的底线）

`packSamples` / `convert` 本来就有直通优化：同声道同编码时直接 `arraycopy`，
24bit 源配 S24_3 时是**纯整数字节重排、零浮点**。一旦为了音量去做乘法，
这份"零转换"就不成立了。

所以 `gainOf(1000)` 必须**精确返回 `1f`**，两个转换函数都靠 `gain == 1f` 判断是否走原路径：

```kotlin
if (srcCh == dstCh && enc == out && gain == 1f) {   // 满档：逐字节原样
    System.arraycopy(src, 0, dst, 0, need)
    return need
}
val ag = gain != 1f                                   // 一旦衰减才进入运算路径
```

`PcmFormatTest.fullVolumeIsUnityGain` 把这个约束钉死了。

### 走 dB 曲线，不走线性百分比

线性百分比下，0~50% 会挤掉绝大部分可听变化，实际没法用（50% 听起来还是"很响"）。
改成线性 dB：档位 0..1000（千分之一），`dB = -60 × (1 - v/1000)`。

| 档位 | 增益 | dB |
|---|---|---|
| 1000 | 1.0（旁路） | 0 |
| 500 | 0.0316 | −30 |
| 100 | 0.001 | −54 |
| 0 | 0（真静音） | — |

千分之一档位 = 0.06 dB 一档，低端可以非常细地微调——这是"高精度"的实际含义。
拖到底单独判成**真静音（gain = 0）**，不留 −60dB 的底噪。

### 精度怎么保证

- **整数域（FLAC 自解路径）**：`(raw * gain.toDouble()).roundToInt()`。
  24bit 样本在 Double 里可精确表示，舍入只发生在最后一步——数字音量不可避免的那一次量化。
  不用 Float：24bit 尾数刚好卡在 Float 的 24 位精度边界上，乘法后会多一次舍入。
- **浮点域（MediaCodec 路径）**：样本本来就是 Float，直接乘，精度与源一致。
- 衰减放在**下混限幅之后**：下混已把 L/R 压回 ±1，再乘 ≤1 的增益不会二次越界。

### 只在这条通道生效

```kotlin
private fun outGain(): Float =
    if (usbSink != null) PcmFormat.gainOf(Prefs.usbVolume) else 1f
```

AAudio / AudioTrack / MediaPlayer 都还在系统音频栈里，音量交给系统。
如果这里也叠一层软件衰减，两边会互相打架——音量条拉满也到不了 0 dB 的响度。

每次转换都重新读 `Prefs.usbVolume`（带一个档位缓存，只在值变化时重算 `pow`），
所以**拖音量条即时生效，不需要重建输出**。

### 界面

`SkeuSlider`——自绘拟物滑块（凹槽 + 金属滑块带中缝），没引系统 SeekBar：
这个 App 全部自绘，Material 的 SeekBar 在这套界面里很突兀，而且它的步进不好精确控制。

- 拖动按 0.5% 量化（`stepDrag = 5`），避免手指抖动产生锯齿；
- 两侧 `−` / `+` 按钮走 `nudge(±1)`，0.1% 精度，绕开拖动量化；
- 数值回显 `87.5% · −1.16 dB`，满档额外标 `· 原样`；
- 在 ScrollView 里必须 `requestDisallowInterceptTouchEvent(true)`，否则横向拖动会被判成滚动；
- 只在 `Player.uacActive` 时可用（1s ticker 跟随），非独占时置灰并提示"音量由系统控制"。

体积代价：release 主包 180 KB → **182 KB**。

## v5.2（P0：USB 独占在所有 UAC2 声卡上静默回退）

### 1. UAC2 描述符解析：声道数与子槽读反了（P0）

`parse()` 把 UAC2 的 Class-Specific AS Format Type I 当成 **7 字节**
（`bNrChannels` / `bSubslotSize` / `bBitResolution` 在 offset 4/5/6），并且要求 `len >= 7`。

真实 UAC2 设备这个描述符**固定 6 字节**，而且**没有声道数字段**：

```
0 bLength(6)  1 bDescriptorType(0x24)  2 bDescriptorSubtype(0x02)
3 bFormatType  4 bSubslotSize  5 bBitResolution
```

声道数在 **AS General**（subtype 1，16 字节）的 **offset 10**（`bNrChannels`）。

于是真实设备的 6 字节描述符被整段跳过 → `curFormats` 为空 → `flush()` 产不出任何
alt → `parse()` 返回 null → `open()` 返回 null → **每一块 UAC2 声卡都静默回退
AAudio / AudioTrack**，界面上看不出原因，只会显示"共享"。

已按 `include/linux/usb/audio-v2.h` 的两个结构体改正：

| | 声道数 | 子槽 / 有效位 |
|---|---|---|
| UAC1 | Format Type I offset 4（8+3n 字节） | offset 5 / 6 |
| UAC2 | **AS General offset 10**（16 字节） | **Format Type I offset 4 / 5（6 字节）** |

单测 `UacParseTest` 里那个"UAC2 是 7 字节"的用例同步改成规范形态，并补了一条
按真实设备形态（IAD + AC + Clock Source + Input/Output Terminal + Feature Unit +
两个 alt + CS endpoint）构造的回归用例。

### 2. UAC2 的类请求码

UAC2 的 `bRequest` 是**控制选择器本身**（`UAC2_CS_CUR=0x01` / `UAC2_CS_RANGE=0x02`），
GET/SET 由 `bmRequestType` 的方向位区分；UAC1 用的是 `GET_CUR=0x81` 那套独立编码。
`GET_CUR` 回读原本写死了 UAC1 的 `0x81`，现在按规范取 `0x01`，并对只认旧码的固件
保留 `0x81` / `0x82` 兜底（`readRateAny` / `readRanges` 两个码都试一遍）。

### 3. 全速端点的 bInterval 被当成指数展开

`packetMs()` 对 FS 端点也算 `2^(bInterval-1)`，而 USB 规范里 FS 等时端点的
`bInterval` **单位就是毫秒**。碰上 `bInterval > 2` 的全速声卡，包长被算成 2/4/8 倍，
`pick()` 里的"端点装不下"判据会把它跳掉 → 同样回退。现在 FS 直接用毫秒值。

### 4. 其它本轮修掉的

| 文件 | 问题 |
|---|---|
| `cpp/usbdac.cpp` | `fill_urb()` 消费完环形缓冲从不 `broadcast`，写线程只能靠 10ms 超时自己醒，写入被切成一段一段 |
| `Flac.kt` | `content://` 打开的 `ParcelFileDescriptor` 从不关闭，每次 seek / 断流重连泄漏一个 FD |
| `Player.kt` | `try { mp?.stop(); mp?.release() }` 写在一个 try 里：`stop()` 抛异常时 `release()` 被跳过，native 播放器泄漏（3 处） |
| `Player.kt` | 直出失败回退 MediaPlayer 时 `pendingSeek` 已被 `startPcm` 清成 -1，断点只存在于 `startAtHint` 里却没被用于 seek → 从 0:00 重播 |
| `PcmEngine.kt` | `sampleRate` / `durationMs` / `baseMs` / `headAtBase` 由解码线程写、界面线程读却没有 `@Volatile`，主线程可能一直拿着 `sampleRate == 0`（进度条卡死），64 位的 `headAtBase` 在 32 位进程上还会撕裂 |
| `Download.kt` | 查询失败（`query()` 返回 null）会把 `index` 整体清空，已下载的歌瞬间全部显示成"未下载" |
| `SettingsPage.kt` | 「清空」在 UI 线程同步做 MediaStore 批量 delete / 递归删目录，上百首直接 ANR |
| `MainActivity.kt` | 「下载整张」在需要存储授权时只把 `songs.first()` 传下去，8/9 上只下一首 |
| `AlbumPage.kt` | 晚到的响应在"用户已离开本页"分支里 return，`skeleton.hide()` 被跳过 → 骨架屏永久停在"正在载入…" |
| `Crypto.kt` | weapi 会话密钥用 `java.util.Random`（48 位 LCG，种子来自 nanoTime）生成，可预测；改用 `SecureRandom` |
| `UiSmokeTest.kt` | `assertTrue(… \|\| true)` 恒真，绘制冒烟测试永远不会失败 |

## v5.0 正式版（断流不再跳歌 / 预取修补 / 指示灯不再被裁）

从 alpha 转正。这一版只修 bug，没有新功能。

### 断流被当成"播完"，导致没播完就切歌

三个环节叠在一起：

1. `BitReader.fill()` 把 `SocketTimeoutException`、`Connection reset` 等 I/O 异常
   统统 `catch` 成 -1，和"文件真的读完了"完全同义；
2. `decodeFlac()` 把 `nextFrame` 的 -1 一律当作结束；
3. 此时如果已经预取到下一首（`armed`），就在同一个输出上**无缝换源**——
   剩下的音频直接丢弃，用户听到的是"没播完突然跳到下一首"。

现在 `BitReader` 单独记录 `error`，`FlacSource` 暴露 `readError` / `decodedSamples` /
`reopen(sample)`：

```
读失败 → 用 Range 从已解出的样本位置重连（SEEKTABLE 锚点 + 逐帧解码，样本级精确）
       → 最多连续 3 次，成功读到一帧就清零
       → 三次都失败：停在断点、置为暂停、提示"网络中断，已暂停（点播放重试）"
```

关键点是**不再切歌**：网络断了跟"这首歌结束"是两件事。`Player.onFail` 也加了
单独分支——网络中断既不做设备回退，也不回退 MediaPlayer（同一个 URL 只会再断一次）。

### 预取的两个漏

- **缓存命中不 arm**：`if (cachedUrl(...) != null) return` 直接返回，引擎手里的
  `armed` 一直是空的。同一首歌第二次播（来回切歌、歌单里重复出现）就永远接不上。
  现在缓存命中也会 `armNext`；
- **档位用错对象**：`minOf(Prefs.quality, maxLevel)` 里的 `maxLevel` 是**当前歌**的，
  拿它去请求下一首，遇到不支持该档位的歌会返回空，预取白做。改成下一首自己的
  `maxLevel`。

`armNext` 也加了同 id 去重，避免 250ms 的 ticker 反复赋值。

### 独占指示灯被裁

设置页状态卡的绿灯，光晕半径是 `r*2.1 ≈ 8.8dp`，而圆心只放在 `6.2dp` 处，
左边近 3dp 超出 View 边界被裁掉，看起来像被切了一刀。圆心改为
`r * 2.1 + 1dp`，光晕完整落在卡片内。

## v5.1（USB 独占返工：不再变调 / 不再断流 / 退出后声卡会回来）

这一版只动 UAC 直出那条链路，逐条对着"听感能感知"的问题改。

### 1. 设不上采样率不再假装成功

`setRate()` 里 `SET_CUR` 失败是直接 `return true` 的，于是设备留在默认 48k，
我们继续推 44.1k 的帧——**变调 8.8%**，而且 UAC2 的 `GET_CUR` 校验只在
`SET_CUR` 成功后才做，等于最该校验的路径没校验。

现在：SET 之后无条件 `GET_CUR` 回读比对，不一致就返回 false 让上层回退；
UAC1 回读用真正成功的那个 `wIndex`（以前回退到接口号后，校验还在用 endpoint 号）。

### 2. 校准不再把包长顶出端点容量

`apply_calibration()` 的上限是 `spp0 * 8`，而 `spp0` 正好是"一个包能装多少采样"。
Linux 的 `usb_submit_urb()` 对 ISO URB 是**逐包**校验 `length > wMaxPacketSize → -EMSGSIZE`，
一旦越界整条 URB 被拒、`failed=1`、worker 退出——用户看到的就是"突然断流"。
历史日志里反复出现的"6.5 倍速狂放"也是同一处：限幅挡住了堆越界，没挡住物理上发不出去。

现在上限改成 `min(spp0*8, 端点容量)`，`nativeOpen` 多传一个 `maxPacketBytes`；
`submit_urb` 遇到 `EMSGSIZE/EOVERFLOW/EINVAL` 时退回理论值重试一次，不再直接判死。

### 3. 真反馈端点（这才是 bit-perfect 的前提）

`parse()` 早就解析了同步端点的反馈端点，但 `curFb` 只被赋值、从未被读取。
绝大多数 DAC 的 OUT 端点是 asynchronous，规范要求主机按反馈端点回报的速率发送；
以前靠"改每包采样数"来追，本质是在包边界丢/补样本——那是自适应重采样，不是原样透传。

现在：反馈端点进 `AltInfo`（地址 + 3/4 字节），原生层单开一条 iso IN URB 读它
（UAC1 = 10.14，UAC2 = 16.16），低通后直接作为每包采样数；有反馈值时
吞吐量自校准整套停用，只在 synchronous/adaptive 设备上作为兜底。

### 4. 多声道落到立体声要做下混

5.1 音源遇到只给立体声 alt 的 DAC，`packSamples()` 只取前两声道、
C/LFE/SL/SR 直接丢弃且不混入——**人声（中置）几乎消失**。
现在按 ITU-R BS.775 的 -3dB 规则下混（LFE 丢弃），整数与浮点两条转换路径都覆盖，
新增 `PcmDownmixTest` 锁住这个行为。

### 5. 退出独占后把内核驱动绑回去

`claimInterface(force = true)` 会 `usb_driver_release_interface()` 掉 snd-usb-audio，
而 `releaseInterface` **不会**自动 probe 回去——ALSA card 在被 disconnect 那一刻
就已经从系统里消失了。表现是：关掉直出/退出 App 之后这块 DAC 在系统音频里"凭空不见"，
必须拔插一次。失败的 `open()` 也一样会把声卡留在这种状态。

现在关闭路径和失败路径都会先 `USBDEVFS_CONNECT`（新增 `nativeReconnect`）再关 fd；
权限不足时失败属于可接受降级，只影响退出后的恢复体验。

### 6. "DAC 还在不在"不再被麦克风骗到

5.0 给 `findDevice` 加了"优先挑带等时 OUT 端点的设备"，但保留了"任意音频类设备"的兜底，
而这个函数同时被当成"设备是否在位"的判据：

- 拔掉 DAC、旁边还插着 USB 麦克风时它仍返回非空 → 不暂停、不冻结位置；
- `ACTION_AUDIO_BECOMING_NOISY` 被直接 `return` 掉 → **拔耳机时音乐从外放喷出来**；
- `isActive` 只在 `Session.close()` 里清，链路死了也一直为 true，这个抑制是永久的。

现在拆成 `findDac()`（严格，带等时 OUT）和 `findAnyAudio()`（只用于提示），
三处"在位判定"全部改用 `findDac()`；`isActive` 改成 `active?.alive == true`
（接上一直没被调用的 `nativeHealthy`）。

### 7. 其它

- `wMaxPacketSize` 的 bit12:11 是 high-bandwidth 的事务数，只取低 11 位会把
  2/3 事务端点容量少算一半/三分之二，高码率多声道 alt 被 `pick()` 误判"装不下"；
- 每个 iso 包的 `actual_length / status` 现在会被统计（`short=` / `pkterr=`），
  溢出/欠载第一次变得可见——以前只看 URB 的 `status`，而它在 iso 传输里经常是 0；
- `nativeFlush` 只清环形缓冲、不清在飞的 8 个 URB（最多 32ms 旧音频），
  seek 之后会先听到一段旧位置；现在交给 worker 丢弃并重新提交；
- UAC2 的采样率在 clock source 的 `GET_RANGE` 里，描述符里没有；多时钟设备还要先问
  Clock Selector 当前选的是谁，并检查 `bmControls` bit0（只读时钟不要硬设）；
- 提交 URB 的线程从 1ms 轮询改成 100µs 自适应，并尝试 `setpriority(AUDIO)`；
- `KeepAlive` 的静音占位流钉到内置扬声器（默认路由指向的是已经被摘掉的 USB 卡，
  轻则 HAL 反复重试，重则把设备 reset 掉），并且只由"开它的那条引擎"关闭；
- 关流前先 `nativeAbort()` 打断阻塞中的写，主线程不用再白等一次 200ms 超时；
- `speedCache` 加锁且每次 open 清空（拔插后 devnum 会复用）；`npkts` 上限与
  `MAX_PKTS` 对齐；`fill_urb` 全 0 包长补一个最小包；
- **去掉 `USB_DEVICE_ATTACHED` 过滤器**：`class="1"` 会让插上任何 USB 音频设备
  （麦克风、USB-C 耳机都算）就自动拉起 App 并自动授权，配合"重新插上自动重建独占"
  等于静默抢走声卡。现在只在用户点"独占"时申请一次权限。

## v5.0-alpha15（feat 曲目的专辑艺术家；状态栏歌词开关与撞车修复）

### ALBUMARTIST 只写专辑主艺人

`陈奕迅 feat. 王菲` 这类合作曲目，两个标签的语义不同：

| 标签 | 写什么 |
|---|---|
| ARTIST | 完整两组人（谁唱的） |
| ALBUMARTIST | **只写专辑的主艺人** |

之前两栏都写 `song.artist`，于是播放器把"陈奕迅 feat. 王菲"当成另一张专辑的艺术家，
整张专在资料库里被拆成好几份。

现在优先取专辑详情的 `artist`（和年份一起缓存，整张下载只查一次）；
拿不到时退化为从歌曲艺人里取第一个：`A feat. B` / `A/B` / `A & B` / `A、B` / `A, B`
都会切成 `A`。切分规则抽到 `util/Artists.kt`，有独立测试。

### 状态栏歌词开关

设置页「播放」分组新增一行：开 / 关。下方标注"仅魅族（Flyme）手机可用"，
非魅族设备会额外提示"当前设备不是魅族，打开也不会显示"。

切换后立刻让通知重建一次——关掉要把已挂的歌词摘掉，打开要让通知重新带上
Flyme 的"常显 ticker"标志。

### 撞车：暂停后歌词常驻

Flyme 的状态栏歌词是**通知级 flag**（`FLAG_ALWAYS_SHOW_TICKER`）+ ticker 文本。
之前只要构建过通知就无脑挂上这个 flag，而暂停时通知仍在（前台服务不会消失），
于是最后一行歌词被永久钉在状态栏上，切到别的播放器就和它的歌词叠在一起。

现在：

```kotlin
val lyricOn = flyme && Prefs.lyricBar && Player.playing
if (lyricOn) { setTicker(当前行) ; flags |= FLAG_ALWAYS_SHOW_TICKER }
else if (flyme) { setTicker(null) }   // 暂停/关闭：不挂 flag，并清掉 ticker
```

`sync()` 在暂停时本来就会重建通知，所以撤销是即时的：暂停 → 歌词消失 →
别的播放器正常显示自己的歌词；恢复播放 → 歌词回来。

## v5.0-alpha14（MP3 也打标签、专辑年份、整专下载的状态刷新）

### MP3 也写 ID3

之前只有 FLAC 写 Vorbis Comment，mp3 兜底下来的文件是"裸"的：
第三方播放器读不到标题/歌手，系统音乐库也只能按文件名猜。现在补上 **ID3v2.3**：

| 帧 | 内容 |
|---|---|
| TIT2 / TPE1 / TALB / TPE2 | 标题 / 歌手 / 专辑 / 专辑艺术家 |
| TRCK | 专辑内序号 |
| TYER | 年份 |
| USLT | 歌词 |
| APIC | 封面（type 3） |

选 v2.3 而不是 v2.4：v2.4 允许 UTF-8，但不少国产播放器对它的帧长编码
（syncsafe）支持不全，中文会变乱码；v2.3 + UTF-16 兼容性最好。

同时会**删掉文件末尾的 ID3v1**——很多播放器优先读 128 字节的 v1，
留着它就会一直显示上一次的旧信息。

### 专辑年份

`Song` 只有 `albumId`，年份要从专辑详情取 `publishTime`。整张下载时同一专辑
本来会被问 12 次，所以按 `albumId` 缓存（命中即不再请求）。时间戳固定按东八区取年份——
用 UTC 会把 1 月 1 日 00:00 发行的专辑算成上一年。

FLAC 写 `DATE`，MP3 写 `TYER`。

### 整专下载的状态

两个原因导致"下完了图标不变"：

1. **匹配不上**：文件名改版后靠标签匹配，但 mp3 之前没标签，
   MediaStore 的 TITLE 是文件名（"歌名-歌手"），永远不等于歌名。
   现在 `same()` 先比**文件名**（`歌名-歌手`），比标签更可靠；
2. **索引没刷新**：原来只在整队列跑完时重建索引。现在每首完成就重建一次并通知界面，
   列表上的下载键会逐个从进度环变成对勾。

`MainActivity` 注册了 `Download.onChange`，递归刷新当前页所有 `ListView`，
不用手动切页。

## v5.0-alpha13（文件名改为"歌名-歌手"，标签与封面内嵌进 FLAC）

### 文件名

`<id>-<歌名>-<歌手>.flac` → **`<歌名>-<歌手>.flac`**。id 前缀是内部索引用的，
在文件管理器里既碍眼又会被其它播放器当成歌名的一部分。

副作用是"这首歌下没下过"不能再靠文件名前缀判断，改成按 **TITLE + ARTIST** 匹配
（这两个值现在写在标签里，系统扫描后会进 MediaStore）。旧版本带 `id-` 前缀的文件
会先剥掉前缀再比一次，升级后不会集体变成"未下载"。

### 内嵌标签

下载完成后重写 FLAC 的元数据区：

```
fLaC
  STREAMINFO      原样保留
  VORBIS_COMMENT  新建：TITLE / ARTIST / ALBUM / ALBUMARTIST / TRACKNUMBER
                        / UNSYNCEDLYRICS / LYRICS / ENCODER
  PICTURE         新建：封面（type 3 = 正面，600×600 JPEG）
  SEEKTABLE …     原样保留
  音频帧           逐字节照搬
```

要点：

- **音频一位不动**：只重写元数据区，音频帧用流式 copy 搬运，不整文件读进内存；
- **SEEKTABLE 必须保留**：里面存的是相对音频起点的偏移，元数据变长不影响它；
- 歌词同时写 `UNSYNCEDLYRICS`（Vorbis 规范名）和 `LYRICS`（国产播放器常读的那个）；
- 封面按 URL 缓存，整张专辑只下一次图；
- 任何一步失败都退回原文件——标签是锦上添花，不能因为它让歌下不来。

### 验证

`FlacTagsTest` 四例：

1. 写完标签后 PCM **逐样本与源文件完全一致**（这是关键：长度字段写错一个字节，
   整首歌就废了）；
2. 重复写标签是替换而不是叠加；
3. 除注释/封面/填充外的块（STREAMINFO、SEEKTABLE…）一一保留；
4. 非 FLAC 输入被拒绝且不留半截文件。

另外用 ffprobe 交叉验证过产物：`codec_name=flac`、`sample_rate=96000`、
`bits_per_raw_sample=24` 与源一致，`TAG:TITLE/ARTIST/ALBUM/track/UNSYNCEDLYRICS`
全部可读，封面被识别为 attached picture。

## v5.0-alpha12（修"保存到音乐目录失败"；调试版可导出 Cookie）

### 根因：RELATIVE_PATH 少了 `Music/` 前缀

`MediaStore.Audio` 集合的 primary directory 就是 `Music`。往 `RELATIVE_PATH` 里写
"唱机/专辑"（没有 `Music/`）时，MediaProvider 会判定"主目录非法"并抛
`IllegalArgumentException`，异常被外层 `catch` 吞成 `false`，最终只表现为
"保存到音乐目录失败"。查询条件用的是 `Music/唱机/%`，所以即使写进去也查不到——
两处本来就不一致。

现在拼接为 `Music/唱机/<专辑>`，写入与查询统一。

顺带给 `insert` 与输出流写入分别加了独立 try 和日志，
下次再有存储侧问题，LOG 里能直接看到异常类名与消息。

### 调试版：复制 Cookie

`LogPanel` 新增「复制 Cookie」按钮（仅 debug 包挂载），把当前登录 Cookie
复制到剪贴板并显示字符数，便于开发者拿到真实账号环境复现接口问题。

**这是登录凭据**：只应发给可信的开发者，排查完退出登录即可让旧 Cookie 失效。

## v5.0-alpha11（修"点下载直接失败"）

### 根因：从 `song.maxLevel` 起步，第一档就是 mp3

`maxLevel` 是**接口声明的最高音源**，不是"能拿到的 FLAC 档位"：

| 情况 | maxLevel | 旧代码请求的 level | 返回 |
|---|---|---|---|
| 只有 320k mp3 的歌 | 1 | `exhigh` | mp3 |
| 有无损的歌 | 2 | `lossless` | flac |
| 有 Hi-Res 的歌 | 3 | `hires` | flac |

旧代码 `var level = minOf(3, song.maxLevel)`，接着"拿到 url 就 break"，
然后 `if (!isFlac) return false` —— 一首 320k 的歌在**第一个请求**就被判死，
连降级都没走。表现就是点一下立刻弹"下载失败"。

`maxLevelOf()` 还有一条 `else -> 0`：接口没给音质字段时返回 0，
而 `if (song.maxLevel > 0)` 又把它当"未知"去请求 3 档——同一份数据两种相反解释。

### 修复

**从 3 档往 0 档逐级试，优先 FLAC**，不再参考 `maxLevel`：

- 某一档返回 flac 就用它；
- 返回 mp3 就记下最高的那一份继续往下找；
- 同一 URL 不重复请求（很多歌各档位回的是同一首 mp3）；
- 整圈都没有 FLAC，才用 mp3 兜底，**且文件名后缀是 `.mp3`、MIME 是 `audio/mpeg`**，
  不会把 mp3 改名成 `.flac` 骗人，同时 toast 说明"无无损音源"。

### 会员预检放宽

原来下载前先查 `vipType`，等于 0 就直接拒。但 `vipType` 接口结构一变
（或字段缺失）就会读到 0，会员被误拒。现在**先取流**，取不到再回头查会员：
真没权限的话服务端本来就返回空 url，本地预检只会帮倒忙。

`Api.vipType()` 拿不到 `profile` 时改返回 -1（未知）而不是 0。

### 失败原因具体化

不再统一弹"下载失败"，而是分开说：

| 原因 | 提示 |
|---|---|
| 取不到任何音源 | 「该曲目暂无可下载音源」/「仅会员可下载」 |
| 传输中断、链接过期 | 「网络中断或链接已过期」 |
| CDN 返回 HTML | 「服务器返回的不是音频文件」 |
| MediaStore 写入失败 | 「保存到音乐目录失败」 |

每一步都写了 `BugLog`（前缀 `download`），调试版 LOG 面板能看到
`level=3 -> flac http://...`、`文件头不对 size=...` 这类记录。

## v5.0-alpha10（下载改到公共音乐库、按专辑分类、行内下载键）

### 落盘位置：私有目录 → 公共音乐库

原来存在 `Android/data/<包名>/files/Music/唱机/`，卸载即丢、别的 App 也看不见。
现在改成 `Music/唱机/<专辑名>/`：

- Android 10+ 走 MediaStore（`RELATIVE_PATH`），**不需要任何权限**，写完 `IS_PENDING=0`
  让系统正常扫描，文件会出现在系统音乐 App 里；
- Android 8/9 直接写公共目录，需要 `WRITE_EXTERNAL_STORAGE`（清单里 `maxSdkVersion=28`，
  只在真正点下载时才申请，不在启动时打扰）。

按专辑建子目录，是为了在文件管理器 / 车载 U 盘里也能按专辑找歌。
同 id 的旧条目在写入前先删掉，避免重复下载后音乐库里出现两条同名。

**播放**：`FlacSource` 新增 `content://` 分支——Android 10+ 拿不到绝对路径，
用 `ContentResolver.openFileDescriptor` + `channel.position(offset)` 做精确 seek，
不能用 `InputStream.skip`（有些 provider 只保证"不多于"目标值）。

### 下载改成行内按钮

长按整行下载太隐蔽，也会和"长按进专辑"之类的手势打架。现在每首歌右侧有一枚下载键：

| 状态 | 样子 |
|---|---|
| 未下载 | 向下箭头 + 托盘 |
| 下载中 | 环形进度弧（进度未知时匀速转动） |
| 已下载 | 对勾 |

点它只下载、不播放——子 View 消费了点击，行的点击事件收不到。
下载中每 300ms 自取一次进度，且只在"看得见且确实在下载"时才跑计时器。

### 整单下载

专辑页头部、歌单详情页标题行各加一枚「下载」按钮，一次把整张/整个歌单入队
（已下载的会跳过）。

### 其它

- 下载期间持有 `PARTIAL_WAKE_LOCK`（30 分钟上限），切后台不会被冻结成干等；
- 先落到 `cacheDir` 的临时文件，验过 `fLaC` 文件头才真正入库——
  MediaStore 一旦插入就会进音乐库，半截文件被扫进去比下载失败更难收拾；
- 设置页「下载」分组显示数量/占用/落盘位置，可一键清空（同时删 MediaStore 条目）。

### 顺手修掉的测试环境问题

预览测试里列表一直是空白：`styleList` 的首屏淡入把 `alpha` 从 0 起动画，
而 Robolectric 没有推进属性动画的帧，截图就停在第一帧。现在渲染前推完 16 帧（约 256ms），
截图才是动画结束后的真实样子。

## v5.0-alpha9（连续暂停修复 + 下载功能）

### 连续播放/暂停：两处问题

1. **暂停瞬间位置未知时会"没冻住"**
   `pause()` 直接写 `frozenMs = positionMs`，而输出刚建/刚切歌时 `positionMs` 是 -1。
   -1 在语义上等于"未冻结"，恢复后位置改按输出帧数重新推算，听感就是跳了几十毫秒。
   现在只有拿到有效位置才冻结。

2. **输出已释放时按播放会"假播放"**
   `play()` 依次尝试 UAC / AAudio / AudioTrack，三者都没了就直接返回，
   但 `playing` 已经置 true——界面显示在播、实际没声音。
   现在这种情况下把 `playing` 收回并回调 `onFail`，让上层重建输出。

### 下载（FLAC 直存）

**入口**：任意歌曲列表行**长按**即下载。歌单行不是 `Song`，自动不响应。

**门槛**：仅会员。登录成功后顺手查一次 `vipType` 缓存在本地；下载前后台再确认一次，
避免"会员信息还没拉到就被拒"。

**格式**：直接存原始 FLAC，不做 ncm 加密。

- 取流从 Hi-Res 逐级降级到 SQ/HQ；
- 拿到的类型不是 FLAC 就**判失败**，不会把 mp3 改名成 `.flac`；
- 落盘前验文件头 `fLaC`——CDN 偶尔会 200 返回一段 HTML，不验就会存下个打不开的"歌"。

**位置**：`Android/data/<包名>/files/Music/唱机/<歌曲id>-<标题>-<歌手>.flac`。
私有目录不需要存储权限，卸载随应用清掉；id 前缀让"这首歌下没下过"只靠一次目录遍历判断，
不维护索引文件（索引坏了比文件坏了更难恢复）。

**播放**：`prepare()` 先查本地文件，命中就把 URL 换成绝对路径——
`FlacSource` 新增本地分支（`FileInputStream` + skip 到 SEEKTABLE 偏移），
所以下载过的歌完全不走网络，seek 也照常。

**管理**：设置页「下载」分组显示已下载数量与占用，可一键清空。

新增 `FlacLocalTest` 三例：本地文件打开并解码、seek 到第 1 秒能拿到实音、不存在的路径返回 null。

### 还没做

- 下载进度条 / 队列可视化（现在只有"已加入下载"和失败提示）；
- 专辑页、歌单详情页的"整张下载"入口；
- 下载列表页（查看/单曲删除/重下）。

## v5.0-alpha8（Gapless 覆盖 mp3/aac、输出看门狗、后台预取）

### mp3/aac 也能无缝

FLAC 那条路是"换输入、输出不动"。MediaCodec 不可能做到零间隙（解码器必须重开），
但可以只重开解码器——输出流、USB 采样率、AAudio 句柄全都不动：

- 结束分支里先尝试 `switchMediaSource()`：新开 extractor + decoder，比对采样率/声道；
- 一致才停掉旧的、把字段换成新的，重置进度基准并回调 `onSwitch`；
- 不一致或打开失败就返回 null，走常规 `prepare()`（一次正常间隙）。

间隙从"整条链路重建 + 重新请求直链"的 200~500ms 降到几十毫秒。

### 输出看门狗

解码线程在写、输出端"已播帧数"三秒不动，基本只有一种可能：UAC 端点被系统挂起。
现在每 500ms 采样一次，停滞超过 3 秒就 `pause/resume` 轻推端点（最多 10 秒一次），
日志里能看到 `watchdog: output stalled ...ms, nudge`。

刻意不在引擎里重建输出：重建要重新协商采样率，可能把好不容易拿到的独占弄丢，
那一步交给上层（`onFail` / 用户切歌）更可控。

### 后台也预取

原来预取挂在播放页的 250ms 计时器上，锁屏后就停了——后台连播等于没有 gapless。
现在前台服务的 5 秒心跳里也会调一次，后台一样能提前备好下一首。

### 两项说明

| 原计划 | 结论 |
|---|---|
| 格式不匹配时"提前一拍"重建输出 | UAC 独占同一时刻只能持有一个 sink，无法并行开新输出；提前探测格式也不能改变"必须等上一首播完才能重开"的事实。已放弃，改为走常规 prepare |
| UAC 断线自动重连 | 已在 `PlayerPage.checkUsb()` 实现（拔插检测 + 权限重申请 + `reopenOutput`），本轮核对无缺口，未改动 |

## v5.0-alpha7（歌词不闪了；Gapless 第一阶段）

### 歌词高亮闪烁

逐字歌词第一版用 `growth >= 1` 做分界：入场动画期间画"整行亮色"，动画一到 1 就切成
"灰底 + 只亮已唱部分"。切换那一帧，刚亮起来的整行突然变灰，看起来就是闪一下。

现在两种状态共用同一套绘制：一开始就铺灰底 + 擦亮已唱部分，入场只作用在透明度上，
分界点消失。代价是逐字行没有缩放入场（缩放与裁剪混用会错位），但静止前的观感更连贯。

### Gapless：在同一个输出上换源

引擎新增 `armNext(NextTrack)`：上层在直链预取成功后把下一首交进来，引擎只在
**上一首最后一个样本写完之后**才去打开它。提前打开会白占连接，太晚打开又会出现空隙。

换源的条件是采样率与声道数完全一致——否则输出端要重新协商，那就不叫无缝了，
此时丢给上层走常规 `prepare()`，接受一次正常间隙。

换源后引擎自己重置进度基准（`baseMs / headAtBase / framesWritten`），
并通过 `onSwitch(songId)` 通知 Player 把队列下标移过去；Player **不调 prepare**，
只 `emit(EV_QUEUE/EV_STATE)`，歌词、通知、界面跟着事件刷新。

覆盖范围：FLAC 自解码路径（网易云主力音源）。mp3/aac 仍走 MediaCodec，下一轮补齐。

### 引擎健壮性

| 问题 | 处理 |
|---|---|
| 旧线程还在写 UAC 时新引擎去 claim 声卡，独占会莫名退成共享 | `release()` 里给旧线程 140ms 退出窗口，线程真退出了才 `closeSink()` |
| 预取的直链放置过久会过期，打开失败再回退很脏 | `NextTrack` 带时间戳，超过 8 分钟直接丢弃，走常规流程 |
| 损坏/伪造的流声明小 `maxBlockSize`、帧里给更大块，会写穿调用方数组 | 帧头解析后校验 `bs <= maxBlockSize`，超出直接判坏帧 |

### 下一轮（引擎方向）

- mp3/aac 路径的 gapless（MediaCodec 侧换源）；
- 格式不匹配时"提前一拍"重建输出：在最后一个数据块到达前就把新输出开好；
- 播放看门狗：位置停滞超过 N 秒自动重建输出（现在只提示，不恢复）；
- UAC 断线（设备消失后又插回）自动重连。

## v5.0-alpha6（撤掉双击、直链预取、逐字歌词）

### 双击收藏：删了

alpha5 用 150ms 时间窗区分单击与双击，但这 150ms 会压在**每一次**播放/暂停上——
实际用起来的感受就是"点下去要等一下才响"，比双击收藏本身的价值大得多。
整段逻辑连同 `onDoubleTap` 回调一起移除，单击恢复即时响应。

### 跨曲预取

播到 70% 时后台把下一首的直链取回来，切歌时不再等那一次接口往返（200~500ms）。

- 只换 URL，不建解码器：不占音频资源，也不在后台偷偷解码；
- 缓存按「歌曲 id + 档位」存，8 分钟过期（直链实际有效期约 20 分钟，取保守值）；
- 切档位立即作废整张缓存，避免拿着旧规格的 URL 去播；
- 预取失败静默，切歌时照常现取，用户无感；
- 单曲循环 / 队列末尾不预取。

### 逐字歌词

`/weapi/song/lyric` 带上 `yv=-1` 后会多返回一份 `yrc`，格式是
`[起始,行时长](字起始,字时长,0)字…`。有它就用逐字，没有自动退回整行 LRC。

绘制上不是"每帧重建 Spannable"（那会一直触发文字排版），而是：

1. 当前行预先建两份同字号同字重的 layout——强调色一份、"未唱"灰色一份；
2. 每帧先铺灰色整行，再按已唱字数取 `getPrimaryHorizontal` 的 x，`clipRect` 到该位置
   后把强调色那层画上去。

所以高亮是"擦"过去的，字宽变化、标点挤压都不会错位。只在单行歌词上启用：
多行时 `getPrimaryHorizontal` 返回的是当前行内的 x，跨行裁切会错位，这时退回整行高亮。

新增 `YrcTest`：字时间、缺字行、脏数据、乱序、绝对时间五例。

### 仍未做

离线缓存、Gapless 双引擎、深色模式、平板双栏、播放页横屏布局、应用图标重绘。

## v5.0-alpha5（睡眠定时 / 双击收藏 / 空态图形 / 解码 fuzz）

### 睡眠定时器

设置页新增「播放」分组：关 / 30 / 60 / 90 分钟。到点只暂停，不退出前台服务
——第二天还能从通知栏继续。计时用 `elapsedRealtime`，改系统时间不影响。

### 双击唱片收藏

与单击"播放/暂停"共用同一块区域，用 **150ms 时间窗**区分：第一击先挂起，
期间没有第二击才当单击。这样双击不会顺带把歌暂停一下（"先 toggle 再抵消"的方案做不到）。

单击因此多了 150ms 延迟，低于点击响应的感知阈值；上下滑切歌原本就有，未改动。

### 空状态图形

`HintView` 按文案自动配一枚淡色图标（搜索 / 评论 / 专辑 / 歌单 / 失败重试），
有图标时上方多留 18dp，没有（"没有更多了"这类）自动收紧。

### 输出路由

「设备」行原来在没走 USB 直出时只写"未连接"，等于没信息。现在报真实路由
（蓝牙设备名 / 耳机 / 扬声器）。

蓝牙**编码**（LDAC / aptX）在第三方应用上读不到——`getBluetoothCodecStatus`
是 `@SystemApi`，需要系统权限，所以这项没有实现。

### 解码器 fuzz

新增 `FlacFuzzTest` 四例：截断到 1/4、1/2、3/4 仍能解出前段；随机篡改 16 处字节
不卡死；纯垃圾数据被快速拒绝；带合法文件头的全零流在有限步内结束。
每个用例都带超时——解码器真正的失败形态是帧同步原地打转，而不是抛异常。

### 未做与原因

| 项目 | 原因 |
|---|---|
| ReplayGain / 响度归一化 | 网易云接口不返回增益字段；流媒体没法像本地文件那样先扫全曲峰值 |
| 音频焦点 duck | UAC 直出没有软件音量，duck 只能填零，等价于暂停；现有"暂停 + 自动恢复"已是正确行为 |
| 跨曲预取 / 离线缓存 / Gapless / 逐字歌词 / 深色模式 / 平板双栏 / 横屏播放页 / 应用图标 | 均涉及播放核心或整套皮肤，需要真机验证，留到下一轮 |

## v5.0-alpha4（骨架屏 / 歌词过渡 / 多声道 / 大屏适配）

### 骨架屏

搜索、评论、歌单、歌单详情、专辑五个加载点，在"列表还空着"时先铺几行占位行：
左侧方块 + 两条文字条，行高 58dp 与真实行对齐，数据到达切过去不会跳高度。
呼吸用时间函数自驱动（0.82~1.0，1.8 秒一轮），比扫光渐变省一层离屏绘制。

翻页不铺骨架——上面已经有内容，再铺会闪。

### 列表首屏淡入

数据首次落到列表时整体淡入 + 上浮 6dp。之前是"啪"地出现一整屏。

### 歌词当前行过渡

当前行本来就是 16.5sp + 粗体，但换行时是同一位置直接换 layout，看起来是"啪"地变粗。
现在 190ms 内：普通字号的旧行淡出、放大加粗的新行淡入并从 0.975 浮到 1。

首次确定当前行（刚进页面）不做过渡，直接是加粗态——否则第一帧会像"没高亮"。

### 播放页版式

删掉专辑键后，Hi-Res 金标孤零零挂在唱盘右下角。现在和红心并排放在上方角标区，
两个角标成组，唱盘区域干净了；歌词卡片与底栏的间距 8dp → 12dp。

### 主题切换

`recreate()` 会闪一下。现在先让当前内容淡到 0.82 并轻微内缩（90ms），
新窗口再从 0 淡回 1，变成一次连贯的"换肤"。

### 横屏 / 平板

- 横屏时上下两条栏压薄：标题栏 48 → 40、Tab 56 → 46，把纵向空间让给内容；
- 内容限宽横屏 680dp（竖屏仍 560dp），避免横向被挤成中间一条；
- 旋转后重新计算，不只是启动时判断一次。

### 多声道 / 32bit

- 输出不再强制压成 2 声道：FLAC 的 1~8 声道按源声道数走，
  AudioTrack 按 1/2/4/6/8 映射到 MONO / STEREO / QUAD / 5POINT1 / 7POINT1_SURROUND，
  没有标准布局的 3/5/7 声道才下混；
- UAC 直出按设备声明的最大声道数协商，5.1 解码器可以拿到 6 声道 alt；
- 32bit 源：定点与 LPC 还原改用 Long 累加再饱和回 Int，Rice 参数也用 Long 组装，
  避免满量程样本回绕成反相噪声。

验证用 ffmpeg 生成 24bit/48k 的 5.1 FLAC，六声道逐字节比对通过；
另有 6 声道打包用例，确保输出链路不会偷偷只取前两声道。
（32bit FLAC 这版 ffmpeg 的 flac 编码器最高只到 24bit，样本造不出来，
只能做防御性处理，未做位精确验证。）

## v5.0-alpha3（触觉一致性 / 边缘渐隐 / 聚焦反馈）

### 触觉

标题栏的返回键一直是"哑"的：外观和金属圆键一样，按下去却没有震动。根因是触觉反馈
只写在 `SkeuButton` 和 `TabButton` 里，标题栏的键是另一套自绘实现，漏了。

现在统一走 `Motion.tick()`：返回 / 右侧动作键、金属按钮、Tab、红心、音质拨轮、唱盘，
全部同一记 CLOCK_TICK；设置页的主题卡与颜色点也补上了（顺带加了按压缩放，
颜色点 0.90、主题卡 0.978，幅度按控件尺寸区分）。

### 列表边缘渐隐

卡片里的列表滚到边缘时，内容会硬生生被卡片边界切断。现在上下各有一条 14dp 的渐变：

- 只在"这一侧还有没看完的内容"时淡入，滚到顶 / 底就淡出；
- 用 `OnPreDraw` 观测首末可见项，**不占用 `OnScrollListener`**——评论页和搜索页
  用它做触底分页，抢过来会把分页弄坏；
- 渐变层挂在卡片内边距里，不遮圆角。

### 搜索框聚焦描边

点进搜索框原本只有光标在闪。现在凹槽会淡入一圈强调色描边（画在 foreground 上，
不挡内容、不参与布局），失焦再淡出。

### 版式

- 设置页的版本号从"跟在内容后面"改成贴底固定：内容不满一屏时它原本会浮在半空；
- 从搜索 / 歌单 / 专辑点歌回唱机页，改成带方向的推入过渡，不再是硬切。

### 无障碍

自绘控件没有文字节点，读屏软件此前只能读出"未标记的按钮"。`Icons.label()` 给 20 种
图标配了中文名，Tab、标题栏左右键、圆形图标按钮、红心（"喜欢"/"取消喜欢"）都补上了
`contentDescription`。

## v5.0-alpha2（修切页位移残留；动效与细节统一）

### 修复：手势拖动后改 Tab 切回，整页偏移

「我的」左滑到一半松手前改用底部 Tab 切走，回来时列表整体左移、封面被裁掉一半。

根因不在列表，而在页面容器：横滑拖动写的是 `page.translationX`，中途切页时旧页
只是 `GONE`，位移仍留在 View 上；下次 `show()` 直接 `VISIBLE`，就带着那次拖动量出现。

`show()` 现在是无条件复位入口：无论进场动画走哪条路径，先把目标页的
`translationX / alpha` 归零并 `cancel()` 未完成的动画；被隐藏的页面同样在隐藏瞬间归位。
这样"页面静止时就该在 0 位"成了不变式，任何调用方都不会再踩。

新增 `PageTransitionTest` 三例锁住这个不变式（含"隐藏时也归位"）。

### 动效统一

新增 `ui/Motion.kt` 收敛节奏：点按 80ms、常规 150ms、页面 210ms、大位移 260ms，
曲线统一为"快出慢收"，回弹单列一条带轻微过冲。

| 位置 | 之前 | 现在 |
|---|---|---|
| 底部 Tab 切页 | 硬切 | 按方向推入 12dp + 淡入，重复点当前 Tab 只回弹 |
| 标题文字 | 直接换字 | 上浮 3dp（只在标题真的变化时；刻意不做透明，动画被打断也不会让标题发虚） |
| 金属按钮 | 只有明暗 | 叠一层 4% 的按压缩放，松手带轻微回弹 |
| 列表行 | 无按下反馈 | 整行淡色覆盖（系统 selector 原本被行背景遮住）|
| 我的页三区域切换 | 硬切 | 从隐藏变可见时淡入 + 上浮 7dp |
| 专辑页 | 硬切 | 从右侧推入 16dp |
| "正在…"状态 | 静态文字 | 文字上方三点呼吸，仅在可见且加载时驱动 |

### 视觉细节

- 分割线两端内缩 16dp，不再从卡片边缘一路顶到另一边；
- 列表关闭系统 overscroll 光晕（拟物界面里那圈蓝/灰拉伸很出戏）；
- 按压色跟随主题（灰蓝用深蓝、纸白用淡黑），并收进 2dp 内边距避开卡片圆角。

### 稳定性

- `Http`：GET 失败自动重试一次（退避 250ms）；读超时 15s → 20s（大文件首字节更慢）；
- `Images`：内存缓存由写死 4MB 改为堆的 1/8（4~24MB），1080p 下列表滚动不再反复解码；
  接 `onTrimMemory / onLowMemory`，系统吃紧时主动让出位图；
- `Flac`：连续坏帧超过 512 次直接判失败，避免损坏流里反复重扫空转 CPU。

## v5.0-alpha1（自研 FLAC 解码，真正的 24bit 直出）

这一版不再依赖平台解码器：**FLAC 自己解**。

### 为什么

v4.7 请求了 `KEY_PCM_ENCODING = FLOAT`，但那只在解码器愿意配合时有效。
平台 FLAC 解码器的默认输出就是 16bit，24bit 音源的低 8 位在解码那一步就没了；
输出端开再高也只是补零。要彻底解决，只能自己按位深解。

### 做了什么

`player/Flac.kt` 是一个纯 Kotlin 的 FLAC 解码器（约 700 行，无 JNI、无第三方库）：

- STREAMINFO / SEEKTABLE 解析，其余元数据跳过；
- 帧头（含 UTF-8 帧号、可变块大小、采样率扩展）；
- 子帧：CONSTANT / VERBATIM / FIXED（0~4 阶）/ LPC（1~32 阶，含负 shift）；
- Rice 残差（4bit / 5bit 参数、分区、escape）；
- 立体声去相关（left/side、right/side、mid/side）；
- 帧同步重扫：网络截断或坏帧能自己找回来。

输出的样本是**原始位深**（8/16/24/32 的整数），配合 `PcmFormat.packSamples` 直接打包：

| 源 | 输出 | 转换 |
|---|---|---|
| 24bit | UAC S24_3 | 零转换，只重排字节 |
| 24bit | AAudio / AudioTrack | float，保精度 |
| 16bit | S16 | 零转换 |
| 其它 | 高位截断 / 左移对齐 | 见 `packSamples` |

### 播放链路

`PcmEngine.loop()` 先探测 URL 是不是 FLAC（读 4 字节 magic）：

- 是 → 走 `decodeFlac()`：每帧解出整数样本 → 按输出格式打包 → 写进已有的
  UAC / AAudio / AudioTrack 通道，位置仍用输出端已播帧数推算，进度条与 seek 通用；
- 不是（mp3 / aac）→ 原样走 MediaCodec，16bit 对这些有损格式没有任何损失。

seek 优先用 SEEKTABLE 的 `(sample, byte offset)` 直接 Range 跳锚点，再逐帧定位到样本；
服务器不支持 Range 或没有 seektable 时回退为从头顺序解码。

### 正确性怎么保证

用 ffmpeg 生成三组样本（16bit/44.1k 立体声、24bit/96k 立体声、24bit/48k 单声道），
再把 ffmpeg 解出的 s32le PCM 当参考，**逐字节比对**：`FlacDecodeTest` 3 例全过。

调试期抓到的两个真 bug，都留了回归：

1. 残差从第 0 个样本开始写，覆盖了 warmup，整段前移 `order` 个样本——
   静音段完全看不出来，一进信号就爆；
2. LPC 的 `qlp_shift` 是 **5bit 有符号**，负值表示左移；Kotlin 的 `shr` 会对移位量取模，
   直接算必错。

`FlacSourceTest` 另外覆盖了 HTTP 拉流与 seek：起一个支持 Range 的本地服务，
验证 seek 到指定样本后第一个样本与参考 PCM 完全一致（含连续多次 seek）。

### 性能

JVM 上 96k/24bit 立体声解码约 **400× 实时**；手机上（AArch64 + R8）留足余量，
解码不会成为瓶颈。

### 已知边界

- 只自解 FLAC。APE / WAV 等其它无损格式仍走平台解码器（网易云基本不下发这两种）；
- 多声道 FLAC（5.1）会按前两声道输出（本机输出链路本来就是立体声优先）；
- 没有 SEEKTABLE 的流，长距离 seek 需要顺序解码到目标点，会有可感知的等待。

## v4.7 修复（24bit 音源被降到 16bit）

**现象**：设置页「重采样」显示 `24 bit → 16 bit`，Hi-Res 音源实际只走到 16bit。

**根因在解码这一步，不在输出端**：`MediaCodec.configure()` 时没有请求 PCM 编码，
平台解码器（尤其 FLAC）默认吐 **16bit** PCM。24bit 音源的低 8 位在解码时就被丢了，
后面 UAC 就算开成 S24_3 / S32，也只是把 16bit 补零抬回去——数据已经没了。

还有一条隐藏的连锁反应：`preferHigh` 是拿"解码器输出位深"判的（`srcBits > 16`）：
解码器只给 16bit → `preferHigh = false` → USB 也只去协商 16bit 的 alt setting。
两个 16bit 叠在一起，看起来就像"整条链路都只能 16bit"。

**修复**：

- 配置解码器时请求 `KEY_PCM_ENCODING = ENCODING_PCM_FLOAT`：浮点输出至少保住
  24bit 的全部精度；不认这个键的解码器会在 `configure` 抛异常，自动退回 16bit
  再配一次（最坏等于原行为，不会因此放不出声）；
- 拿到 float 后 `preferHigh` 自然为真，USB 优先协商 S24_3 / S32，AAudio 走 float；
- `postReady` 回报的位深从"源位深"改为**输出链路实际位深**（`outBytes * 8`），
  这样设置页「输出」与「重采样」两行说的才是同一件事。

**怎么确认生效**：放一首 24bit 的歌，看设置页——「重采样」变 `未重采样`、
「输出」变 24 bit / 32 bit 即为修好；若仍是 `24 bit → 16 bit`，说明这台设备的
解码器不接受浮点输出，已经在 `BugLog` 里记了 `float pcm rejected`。

## v4.6 体验修正（手势收敛 / 长按进专辑 / 独占暂停不再卡）

### 横滑只保留「我的 ↔ 设置」

上一版把左右滑接成了全局切 Tab，实际用下来和页面自己的手势打架（列表横滑、
唱片切歌、搜索框拖光标），体验反而更差。这一版**只留一条**：

- 在「我的」页左滑 → 进设置；
- 在设置页右滑 → 回「我的」；
- 其它页面完全不接管，切 Tab 只走底部栏。

方向没有落脚点时（比如「我的」页继续往右滑）连拦截都不做，页面正常滚动。

### 长按唱片进专辑，去掉左下角的专辑键

那枚 38dp 的圆形键正压在唱盘左下角，既挡唱盘又难按准。删掉，改成**长按唱片**：

- 按住 620ms 不动 → 进当前歌曲的专辑页（带一次长按震动反馈）；
- 轻点仍是播放/暂停；
- 手指一移动（擦洗、抽纸切歌）立刻取消长按判定，不会误触；
- 长按生效后这一下完全让给长按，不会再补一次"播放/暂停"。

长按用主线程 Handler 调度（不是 `View.postDelayed`），不依赖 View 是否已挂到窗口。

### 独占播放：快速暂停/播放不再卡一下

原来一暂停就把**三样东西**全拆了：原生端点（`nativePause`）、CPU 唤醒锁、
静音占位流（`KeepAlive`）。而真实使用里"暂停一下马上又点播放"极其常见，
每次重建这些要几十到上百毫秒，听感上就是"点播放先顿一下"。

现在加了 **1.5 秒软暂停窗口**：

- 暂停时只让输出端静音（UAC 原生层会把每个 URB 填零，不产生 underrun 噪音），
  唤醒锁和占位流先留着；
- 窗口内恢复 = 只切一次原生 paused 标志，几乎零延迟；
- 超过 1.5 秒才真正放锁 + 停占位流，待机功耗不受影响；
- 解码线程暂停时的空转间隔从 40ms 收到 10ms，恢复播放不必再等一个长间隔。

回归测试：`RecordLongPressTest`（3 例：长按进专辑不误触发播放、轻点仍播放、
移动即取消长按），`GestureNavTest` 重写为 8 例（含"搜索/评论页不响应横滑"）。

## v4.5 交互打磨（翻页动画 / 方向反转 / 状态行 / 后台提示）

### 横滑改成右手习惯，并加了跟手动画

- 方向反过来：**左滑（从右往左）= 下一个**，右滑 = 上一个。右手单手握持时拇指的自然
  滑动方向就是"往左推"，正好对应翻到下一屏；
- 拖动时当前页跟着手指走：有落脚点时跟得紧（0.55），到头了给一层阻尼（0.16），
  拉不动的橡皮筋感；
- 松手：位移超过 16% 宽度才翻页，否则弹回原位；翻页时新页从手指离开的那一侧推入
  （210ms），不再是"唰"地硬切。

### 设置页：把没用的「缓冲」换成「重采样」

UAC 直出拿不到 AudioTrack 的缓冲帧数，这一行永远只写"由驱动决定"，等于没信息。
改成**源流规格 → 输出流规格**的对比：

| 情况 | 显示 |
|---|---|
| 96 kHz 进、96 kHz 出 | `未重采样` |
| 96 kHz 进、48 kHz 出 | `96 kHz → 48 kHz` |
| 位深不同 | `24 bit → 16 bit` |

开了独占却还在重采样，一眼就能看见。播放页 probe 到的源规格缓存进
`Player.sourceInfo`，设置页直接读，不额外发请求。

### 后台提示：允许之后自己消失

"后台可能被系统冻结 · 点此允许后台运行" 原来只在拿到输出的那一刻判断一次，
用户点进系统设置允许完回来，提示还挂在屏幕上。

现在 tip 有了明确归属（`bgTip` 标记）：

- ticker 每 1.5 秒回查一次白名单（Binder 调用，不必跟着 250ms 的走字节奏问）；
- 页面重新可见时立刻查一次——从系统设置返回时不用等；
- 放行后 1~2 秒内自动收起；没放行则保持；
- 错误 / 卡顿提示与它共用同一个 `tip`，各自进入时清掉对方的标记，互不覆盖。

## v4.4 交互简化（一个屏幕一个标题 + 横滑切页）

### 去掉重复的标题条

设置页原来有**两层「设置」**：顶部标题条一个，页面里又自绘了一套（带返回箭头）。
现在页面内的标题条整条删掉，返回统一摆到**标题条左上角**——顶部栏本来就是全 App
唯一的标题，二级页面不该再叠一层。

同一套规则也应用到专辑页与歌单详情：返回键从右上角移到左上角，右上角留给页面动作。

### 去掉「我的」页的设置键，改为横滑进入

- 右上角那枚齿轮删掉了，「我的」页顶部不再有任何悬浮按钮；
- **在「我的」页向右划 = 进设置**；设置页向左划回「我的」。

### 全局横滑切页

内容区加了统一的横向手势，方向与页面顺序严格对应：

| 手势 | 结果 |
|---|---|
| 右滑（手指由左往右） | 前进：唱片机 → 搜索 → 评论 → 我的 → 设置 |
| 左滑 | 后退，沿同一条路往回走 |

- 位移超过内容区宽度 15% 才算数，短划不误触；
- 横向意图要足够明确（超过 2 倍 touchSlop，且明显大于纵向位移）才接管，
  不和列表的纵向滚动抢事件；
- 切页时新页面按方向轻轻推入（180ms），避免硬切；
- **唱片机页不参与**：那块区域的横向手势属于唱片（切歌 / 擦洗），
  抢过来会直接毁掉唱机手感，所以 `current == 0` 时一律不拦截。

回归测试：`GestureNavTest`（6 例，含"唱片机不被抢手势"与"短划不切页"），
`ProfileFlowTest` 的返回键断言同步改为左上角。

## v4.3 修复（推荐理由显示成 null）

服务端对没有理由的歌返回的是 **JSON null**，而 `org.json` 的 `optString` 会把 `null`
转成字符串 `"null"`，于是列表里真的出现一行 `null 赵雷 · 无法长大`。

- 解析层先用 `isNull(key)` 判掉，再挡一层 `"null"` 字面量；`recommendReason` / `reason`
  两个字段走同一套判断；
- 排版层再兜一次：理由为空、全空格或 `null` 时，副行退化成普通的「歌手 · 专辑」；
- 新增 `DailyReasonTest`：`null` / 空串 / 空格 / `NULL` 四种输入都不许出现在副行里，
  同时保证正常理由仍原样保留。

## v4.2 修复（每日推荐与 App 对不上）+ 两枚图标重画

### 修复：每日推荐推的不是 App 里那一批

**现象**：每日推荐能打开，但歌和网易云 App「默认推荐」当天的对不上，
列表里也没有 App 那种"超 76% 人播放"的理由。

**根因**：接口选错了。原来走 `/weapi/v3/discovery/recommend/songs`，那是网页版的老链路，
返回的数据滞后，而且不带 `recommendReason`。官方 App（以及网页版"每日歌曲推荐"页）
用的是**明文** `POST /api/v3/discovery/recommend/songs`，响应在 `data.dailySongs` 里，
每首歌带 `recommendReason`。

**修复**：

- 主通道改走明文 v3 接口，带 `limit / offset / total / n` 与 csrf；
  WEAPI v3 → WEAPI v2 → 老版 GET 依次降级，接口抖动时仍能出歌；
- 解析 `recommendReason`（兼容 `reason` 字段），列表行里用强调色显示理由，
  信息层次和 App 一致：`超 76% 人播放　赵雷 · 无法长大`；
- 缓存按「每天 6:00」换批（原来按 0 点）——推荐是 6:00 更新的，凌晨 0~6 点
  不该把前一天的那批当成新的重新拉一遍。

### 观感：每日推荐封面图标重画

原来是一枚银色圆牌，放在方形封面位里四角露底，像贴纸。现在改成与歌单封面同圆角的
白瓷日历卡：顶上一道强调色条写「每日」，下面是大号日期数字，形状和其它封面完全一致。

### 观感：设置齿轮重画

原来是"圆环 + 八根放射线"，看着像太阳。现在用 8 齿实心轮廓（齿顶弧 / 齿根弧交替，
弧与弧之间自然连成齿侧）+ EVEN_ODD 挖出的中心孔，是一枚真正的齿轮，18dp 下也认得出。

## v4.1 更新（每日推荐 / 去掉唱机矩形底板 / 按钮统一 / 瘦身）

### 新增：歌单页置顶「每日推荐」

- 「我的」页歌单列表最上方固定一条**每日推荐**，点进去就是当天网易按账号口味推的那批歌，
  点歌即播；行尾用一枚带当天日期的银牌代替封面，副标题写「今日 N 首 · 每天更新」。
- 接口 `Api.recommendSongs()`：WEAPI `/weapi/v3/discovery/recommend/songs` 优先，
  依次降级到 v2 与老版 `/api/discovery/recommend/songs`（解析 `recommend` 数组）。
- 进页面时预取一次并缓存，点开详情秒开；缓存按自然日失效，过 0 点自动换新一批。
  换账号 / 退出登录都会清空缓存，不会串到上一个账号的推荐。

### 观感：播放页上半部分不再有矩形遮罩

- 灰蓝主题原先给唱机铺了一整块拉丝铝矩形底板（带圆角描边与四角一字螺丝），
  在钢灰背景上边界生硬，看着像一块盖在页面上的遮罩。现在两种主题都**不铺底板**，
  唱片直接坐在页面背景上，只保留唱盘自身的那层投影。
- 底板去掉后同步收紧了红心 / 专辑键 / Hi-Res 金标相对唱盘的边距，位置关系保持不变
  （原来多出来的 10dp 是底板内衬，不是留白）。

### 观感：设置键统一成圆形金属键并对齐

- 「我的」页右上角齿轮原先是一个只画图标的裸 `View`，和退出、刷新、播放模式、
  USB 直出这些键不是同一族控件。现改为同一枚 `SkeuButton`（圆形金属键）。
- 尺寸 44dp → 38dp，右边距 6dp → 14dp（内容区统一页边距），
  与下方退出键（同为 38dp 圆键）右边缘、中心线全部对齐。

### 体积

- 按 ABI 拆包：主包 `arm64-v8a` **≈140 KB**（4.0 的通用包是 ≈150 KB），
  另出 `universal` 包给 32 位老设备兜底。
- 原生库加 `-ffunction-sections -fdata-sections` + `-Wl,--gc-sections` /
  `--exclude-libs,ALL`；清掉 minSdk 26 下永不命中的 `mipmap-anydpi` 图标死资源。
- 收紧 Service 的 keep 规则：不再用 `{ *; }` 把整个类钉住（生命周期方法都是
  override，R8 会自动保留），成员得以正常裁剪与混淆。

## v3.1 修复（中途开 DAC 独占进度归零）+ 唱机手感

### 修复：播放中打开 DAC 独占，进度与歌词跳回 00:00

**现象**：音乐本身接着刚才的位置继续放，但 LCD 时间、进度条、歌词一起回到开头；
有时候等几十秒才慢慢"爬"回去，实际位置早就不对了。

**根因**不在解码，而在读取位置的那一层：

1. 切独占要把旧输出拆掉、再建新输出，这中间几百毫秒到一两秒 `pcm`/`mp` 都不存在，
   `position` 只能读到 0——界面拿到 0 就立刻归零，歌词跟着跳回首句；
2. 更致命的是限幅器（防后端计数跑飞）把这声 0 记成了"锚点"。新通道报回真实位置
   （比如 02:13）时，被判成"1 秒跳了 133 秒"，按 1.5 倍速压住，
   要一分多钟才能追上——看起来就是永久重置。

**修复**：

- `ProgressGate` 取代原来的锚点逻辑：拆输出期间用"上次已知位置"顶住，绝不再返回 0；
  后端真的从头计数时识别为"重建过"、重新锚定，而不是把界面钉死；
- `PcmEngine` 新增 `positionKnown`：解封装还没读到格式之前明确告诉上层"位置未知"，
  而不是谎报 0；MediaPlayer 同理，`prepared` 之前不参与读数；
- 换音质、开关直出、插拔 USB 重建输出、单曲重播全部走同一条路径。

回归测试：`ProgressGateTest`（5 例）+ `PcmPositionTest#position_is_unknown_before_format_is_known`。

### 新增：擦洗唱片时的实时音乐声

- 不再用合成噪声凑数：`JogReader` 直接解当前这首歌，按手转唱片的速度放出来，
  **正转正放、反转倒放**，快甩变调、慢慢蹭是低吼，和真机手转唱片一致。
- 实现是「解码到 5 秒窗口 + 变速读指针」：读指针按 `角速度 × 源采样率 / 输出采样率`
  推进，线性插值重采样；读到窗口边缘自动补数据，倒放把 1.5 秒历史吃光后自动往回
  重解一段（带 400ms 冷却，避免疯狂 seek）。
- 直出模式走同一条输出流（`PcmEngine`），**UAC / AAudio 独占时也听得到**；
  MediaPlayer 模式由 `JogAudio` 另开 10ms 块的低延迟音轨。解码器打不开时退回
  合成的表面噪声，至少不是静音。
- 33⅓ 转 = 200°/秒 = 原速 1.0，倍速限制在 ±4 倍。

### 改进：状态栏歌词不再带图标

- 既不要自定义 logo，也不要透明图占位：`ticker_icon` / `ticker_icon_switch` 两个 extras
  **一律不放**。Flyme 官方机制里"歌词左边的图标"是拿到 `ticker_icon` 才画的附加项，
  不放就不画，也就不会去取应用图标 / 通知小图标。

### 改进：唱针区域不再误触切歌

- 起手点落在唱针上时只做「擦洗 / 播放暂停」，不再把它当横滑切歌——
  唱臂移到盘面外侧后，横向一拨太容易被判成滑歌。

### 改进：唱针位置还原真实唱片机

- **落针/抬针**：播放时唱臂下沉、针尖压到盘面（回弹插值，落针有一下"顿"）；
  暂停时抬臂杆翘起、针尖离开盘面，盘面上的针影扩散变淡。
- **随槽内移**：唱臂位置由播放进度映射（外圈 → 内圈），真机四分钟才走几度，
  这里用 700ms 时间常数平滑，肉眼几乎察觉不到但确实在动；
  暂停时不做补间，点到哪停到哪。
- 新增配重锤、唱头壳体、针杆、升降杆等细节，抬臂时臂头朝轴心回收（透视）。

### 改进：切歌改为抽纸式（竖向）+ 动画重写

- **上滑 = 下一首，下滑 = 上一首**（左右滑照旧保留）。阈值 52dp，且要求竖向位移
  明显大于横向（`|dy| > |dx| × 1.2`），小幅抖动不会误触。
- 动画重写成"从盒子里抽纸"：当前这张沿手指方向抽出（轻微缩小 + 变淡 + 3.5° 倾斜），
  新的一张从反方向推进来；缓动用 `PathInterpolator(0.22, 1, 0.22, 1)`，
  抽出段 smoothstep（起手不顿挫）、推入段三次缓出（稳稳落位，不带回弹），全程 560ms。
- 回归测试：`swipeUpGoesNext` / `swipeDownGoesPrev` / `smallVerticalBounceIsNotASwitch`。

### 改进：动画

- 唱片改用**皮带传动**模型：起转约 0.35s、刹车约 0.9s，不再是"啪"地启停；
  叠 33⅓ 转的 wow & flutter（±0.4% / 0.55Hz + 7.3Hz 电机纹波）。
- 转速从 12 秒一圈提到约 2.6 秒一圈，接近真机又不至于看晕。
- 切歌改为带倾斜的甩出/滑入，位移用二次曲线、透明度最后才收。
- 静止时不再空转重绘（页面隐藏/暂停都会停帧）。

## 功能

| 功能 | 说明 |
|---|---|
| 听歌 | **全部手势落在唱片机上**：轻点唱片 = 播放/暂停（停在原地、唱臂抬起）；左右滑动唱片 = 上一首/下一首（唱片滑出滑入动画）；拖动唱针 = 擦洗进度（松手落针、自动继续）。锁屏/通知栏控制、耳机拔出暂停、来电自动暂停 |
| 我的歌单 | 登录后展示账号内全部歌单（含"我喜欢的音乐"），点开查看曲目、点歌即播；「返回」按钮与系统返回键均可回列表 |
| 红心 | 唱片机左上角金属红心指示灯，点亮即收藏到"我喜欢的音乐"，登录后自动同步红心状态 |
| 播放模式 | 顺序 / 随机 / **单曲循环**（真正原地重播，不切下一首） |
| 歌词 | 白瓷纸面歌词：页眉「歌词 · 序号」；当前行放大加粗 + Aqua 高亮带（左侧书签条），上下按距离渐隐羽化；长句自动换行；点任意一句跳到该处，拖动翻阅 3 秒后回位；**跟随播放进度实时滚动** |
| 专辑封面 | 唱片中心标签即封面（自动加载缓存），随唱片旋转 |
| 歌词交互 | 点击任意一句歌词直接跳到该时间点；拖动歌词可手动翻阅，3 秒后自动回到当前行 |
| 搜索 | 关键词搜歌，点击即播（整页结果作为队列），触底自动加载下一页 |
| 登录 | ① 网易云 App 扫码登录（自绘二维码，无需 zxing）② 手机号+密码 ③ 浏览器 Cookie 粘贴兜底 |
| 评论 | 跟随当前播放歌曲自动加载热门+最新评论，触底分页 |

已刻意砍掉：歌单管理、私信、动态、云盘、MV……一切多余的东西。

## 全面屏适配（v1.2）

- 主动启用 **edge-to-edge**：内容绘制到状态栏 / 手势条之下，再用 `WindowInsets` 动态让位
- 状态栏、导航栏全透明 + **深色系统图标**（`APPEARANCE_LIGHT_STATUS_BARS` / 兼容旧系统的 `SYSTEM_UI_FLAG_LIGHT_*`）
- 顶部标题栏高度 = 48dp + 状态栏 / 刘海 inset（`displayCutout.safeInsetTop`），底部 tab 让开手势条
- 键盘弹出时自动隐藏 TabBar，避免底部导航浮在键盘上；输入法 inset 参与布局，搜索框不会被遮挡
- 启动图标改为 **自适应图标**（`adaptive-icon` + 安全区前景），在圆形/方形/圆角遮罩下都不被裁切
- 平板 / 折叠屏（>560dp）内容自动限宽居中
- 拟物器件（LCD、机械键、Tab 标签）字号用 dp 固定，系统放大字体时不会撑破外壳；正文（歌词、列表、评论）用 sp 跟随系统字体设置

## 手势（v1.3）

| 操作 | 效果 |
|---|---|
| 轻点唱片（含中心标签） | 播放 / 暂停 |
| 左右滑动唱片 | 上一首 / 下一首（滑出→切歌→滑入，460ms） |
| 拖动唱针 | 擦洗进度：按下即暂停、唱针跟手、松手 seek 并从新位置继续；擦洗时放真实音乐（可倒放） |
| 点歌词某一句 | 跳到该句时间点 |
| 上下拖动歌词 | 手动翻阅，3 秒后自动回位 |

> 起手点落在唱针上时**只做擦洗/播放暂停**，不参与切歌判定——唱臂移到盘面外侧后，横拨很容易被误判成滑歌；切歌请从盘面起手。

## 视觉与交互细节

- 白瓷圆角卡片：列表、歌词、登录卡统一放在带阴影与描边的卡片上
- 歌词上下边缘渐隐（`DST_OUT` 擦除），不会出现硬裁切
- 擦洗唱片时自动暂停（像 DJ 按住唱片），松手后从新位置继续
- 唱片旋转改为自绘帧动画，擦洗/暂停后角度连续，不跳帧
- LCD 副行拆成「歌手 + 右侧时间」，避免每 500ms 刷新导致跑马灯抖动

## 体积是怎么压到 64KB 的

- **零第三方库**：网络用 `HttpURLConnection`，JSON 用内置 `org.json`，播放用 `MediaPlayer`，图片加载/磁盘缓存自己写了 ~100 行
- **无 AndroidX**：单 Activity + 自定义 View，列表用原生 `ListView`
- **零图片资源**：银灰拉丝 / 白瓷 / 拉丝铝全部由 value-noise 程序化生成（`Skin.kt`），唱片机底板带程序绘制的四角一字螺丝，图标是 Canvas 手绘路径，App 图标是一个矢量 XML
- **R8 全模式混淆 + 资源收缩**，并剔除 Kotlin 元数据（`kotlin/**`，省 ~27KB）
- 二维码是自己写的编码器（`Qr.kt`，仅字节模式 + L/M 级纠错 + 1~10 版本），比引 zxing 省 200KB+

## 接口与降级

全部请求直连官方 `music.163.com`：

- 优先走 **WEAPI**（AES-CBC×2 + RSA，`Crypto.kt`，纯 JDK 实现，无 BouncyCastle）
- WEAPI 不通时**自动降级**到旧版免加密 `/api/` 接口（搜索 / 榜单 / 播放直链 / 评论 / 扫码均已实测可用）
- 播放直链常为 `http://`，已开启 `usesCleartextTraffic`
- 无版权 / VIP 歌曲会明确提示"暂无版权或需 VIP"

# 拟物音乐（SkeuoMusic）→ **唱机 v3.0**

## v3.0（体积冲刺 + 状态栏歌词 logo 定稿）

| 项 | 说明 |
|---|---|
| **R8 混淆上线** | 移除 `-dontobfuscate`（此前为 JNI 按名绑定而禁用）；对两个 JNI 类（`UsbDac`/`AaOut`）加 keep 后全量混淆。dex 219KB → **207KB** |
| **原生库再压** | release 用 `-Oz` + `-fno-exceptions` + `-fno-rtti`（代码无异常/RTTI），arm64 so 19.7KB → **18.7KB** |
| **死代码清理** | 删除已无调用方的 `Api.playlist()` / `HOT_PLAYLIST`（待机改造后热歌榜不再入队） |
| **状态栏歌词 logo 定稿** | 不直接打包网易云的版权素材，改为自绘同风格：**黑胶圆底 + 白色单音符**（`preview/18_歌词logo.png`） |

---

## 历史（更名前的拟物音乐）

## v2.10 调整（按反馈微调图标）

- 启动图标**恢复 v2.8 版**（纯黑胶唱片 + 白标签 + 中心孔），去掉中间的音符；
- 状态栏歌词 logo 重绘为**单个音符**（网易云风格，白色，状态栏中由系统着色）。

## v2.9 更新（Flyme 状态栏歌词 / 锁屏封面 / 待机 / 更名"唱机"）

| 需求 | 实现 |
|---|---|
| **Flyme 状态栏歌词（logo+歌词）** | 按魅族官方机制（Salt Player 同款）：媒体通知 `setTicker(当前行歌词)` + Flyme 私有 flags `0x01000000`（一直显示）与 `0x02000000`（只更新歌词，防通知闪烁）+ extras `ticker_icon`（迷你黑胶 logo）/ `ticker_icon_switch=false`；行变化时同 id 重发（自带通知速率限制保护，≥600ms）。仅检测到 Flyme 时启用，其它系统行为不变。歌词行来自唱机页解析的共享状态 `NowPlaying` |
| **锁屏封面不更新** | 根因：锁屏媒体卡片读的是 **MediaSession 的专辑图**，而旧代码只更新了通知 largeIcon。现在 metadata 同时写入 `ALBUM_ART_URI`（480px 直链）与 `ALBUM_ART` 位图；顺带修复"加载完成时已切歌，旧封面盖到新歌头上"的竞态 |
| **待机** | 去掉"启动自动把热歌榜入队"的逻辑：无歌时播放界面显示"待机中"，点唱片提示去搜索，不再出现莫名自动入队/播放《我不难过》 |
| **更名 + 图标** | 应用名改为「**唱机**」（debug 版为「唱机 调试」）；重绘启动图标：拉丝铝底板 + 四角一字螺丝 + 带纹理的黑胶唱片 + 唱针臂 + Aqua 音符（`preview/17_图标.png`） |

## v2.8 修复（偶发"咯噔"：在飞余量仅 16ms）

来源：v2.7 日志（48kHz 歌曲实测）。所有计数器全绿——`under` 恒 160（零欠载）、`err=0`（零丢包）、
`stall=0`（零冻结）、`used` 始终 93%~100%（供数充足）、进度 1000ms/s——但耳朵仍有短暂小卡顿。
说明卡顿发生在计数器"视力"之外：**短于采样粒度、且不产生任何欠载记录**。

根因：在飞的 URB 只有 4 个 × 4ms = **16ms 余量**。USB 主机调度只要出现一次 >16ms 的毛刺
（后台线程、闪存 IO、其他中断），DAC 的等时包就会出现几十毫秒空洞——URB 照常完成、
计数一切正常，但耳朵听到了"咯噔"。500ms 窗口的 `iv` 平均值完全抹平了这种空洞。

| 措施 | 实现 |
|---|---|
| **在飞 URB 4 → 8** | 在飞余量 16ms → **32ms**，调度毛刺打穿 DAC 的概率成倍下降；代价仅 +32ms 延迟（无感） |
| **环形缓冲 150ms → 600ms** | 网络抖动 600ms 以内输出无感，并消掉开播瞬间的欠载 |
| **完成间隔取证** | native 记录 URB 完成的**最大间隔 `gap=`** 与超 2 倍时长次数，进 `nativeStats`。以后再有"咯噔"，一眼就能看到完成间隔曾被拉到多少 ms |
| **采样器移出主线程** | `BugLog` 采样改在 `HandlerThread("skeuo-log")` 上跑；主线程被冻结时也能尽量把现场采下来（之前断流期间一片空白就是这个原因） |

## v2.7 修复（后台/息屏断流：USB 传输停摆 3~8 秒）

来源：v2.6 日志（MEIZU 20 / Android 16）+ 用户补充：**亮屏挂后台和息屏都会断流，回到前台立刻恢复**。

v2.6 日志实测：74 秒内两次断流，8.22 秒只前进 87ms、URB 完成率 250/s → 2.7/s；
期间 `under=128`、`sil=705` 一动不动（缓冲满、设备完全没消费），且**主线程采样同步停摆** →
不是 USB 单独挂起，是**进程被系统冻结/降权**。

根因判断：UAC 直出绕开了 AudioFlinger，系统里**没有任何活跃音频输出**，
于是 Android / 国产 ROM 认为这个进程"没有在播放媒体"，一进后台就冻结它。

| 措施 | 实现 |
|---|---|
| **静音占位流**（核心） | 新增 `player/KeepAlive.kt`：UAC 直出成功时开一条音量 0、静态无限循环的 AudioTrack（只写一次 0.5 秒静音，CPU 开销≈0），让系统把本进程登记为"正在播放媒体"，获得后台豁免。切歌/停止/退出直出时关闭 |
| **媒体会话心跳** | `PlaybackService` 每 5 秒刷新一次 `PlaybackState`（STATE_PLAYING + 实时位置），保持"活跃媒体会话" |
| **电池优化白名单引导** | 检测到仍在被电池优化时，播放器页显示"点此允许后台运行"，一键跳 `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`（不支持则跳应用详情页） |
| **断流提示** | 播放中位置超过 1.2 秒不动 → 提示"USB 输出暂停中…"，恢复后自动消失 |
| **诊断字段** | 日志新增 `fg`（是否前台）/ `screen`（亮灭）/ `opt`（是否已加入电池优化白名单）/ `keep`（占位流是否开启）/ `wake`（唤醒锁是否持有）/ `fs`（`USBDEVFS_FORBID_SUSPEND` 是否被内核接受） |

> 若 v2.7 仍有断流，看日志里 `keep=1` 时 `fg=0` 那段：
> `opt=0` 说明没进白名单（按提示点一下即可）；`opt=1` 且 `keep=1` 仍断流，就是 ROM 自己的冻结策略，
> 需要到系统的"后台管理/自启动"里把本 App 加入白名单。

## v2.6 修复（卡顿→误校准→6.5 倍速狂跳；残余 4% 偏慢）

来源：v2.5 的 debug 日志。日志显示三件事——

1. **原有 8 倍速已修复**：`spp=5.513`、`hz≈44100`、`iv=1.00`，进度 500ms 涨 500ms，连续 19 秒完全正常；
2. **暂停已修复**：`pause(pcm) pos=113253` 之后 6.6 秒，位置与输出端帧计数两个数纹丝不动；
3. **仍会跳秒**：一次 USB 断流（锁屏/切后台，3.5 秒内只完成 60 个 URB，正常 250/秒）被自校准读成
   "设备慢 8 倍"，一步把 `spp` 从 5.513 放大到 **35.931**；传输恢复后立刻 **6127ms/秒** 狂跳
   （0.5 秒跳 3088ms），两级校准拉回后停在 5.284（理论 5.5125），**此后长期慢 4.2%**。

本轮按 A+B+C+D+E 全修：

| # | 措施 | 实现 |
|---|---|---|
| A | **卡死窗口识别** | `ivRatio`（完成的音频时长 ÷ 墙钟）< 0.4，或"缓冲满却只送出 <40%" → 判为传输卡死，整段丢弃不校准，并进入 2 个窗口的稳定期 |
| B | **限幅 + 两次确认** | 慢方向单步最多 ×1.5，快方向最多 ÷6；吞吐探测器也改为"连续两个窗口同方向"才动手（原来只要一个窗口） |
| C | **死区 ±3% + 精调回拉** | 稳定后把 `spp` 每窗口拉回理论值 25%（仅在偏离 <30% 时生效，避免把正确的 8 倍校准拉回错误值），抹掉残余的 −4.2% |
| D | **减少断流本身** | 直出通道持有 `PARTIAL_WAKE_LOCK`；`nativeOpen` 对 fd 下发 `USBDEVFS_FORBID_SUSPEND`（关闭时 `ALLOW_SUSPEND`） |
| E | **界面兜底** | `Player.position` 增加进度限幅：播放中每秒推进不超过 1.5 倍实时，seek/切歌会重置锚点，正常跳转不受影响 |

日志新增 `stall=` 与 `spp=实际/理论` 两个字段，下次排障一眼能看出是断了流还是校准在动。

## v2.5 修复（进度跳秒 / 暂停不停 / 内置日志）

### 1. 为什么 v2.4 的双保险没生效

三个独立问题叠在一起：

| 问题 | 说明 |
|---|---|
| **USB 速度永远读不到** | `/dev/bus/usb/001/002` 按 `/` 切分后，旧代码取下标 3、4，拿到的是 `"usb"` 和总线号，解析恒失败。于是每次都退回"按包长猜"，而很多声卡的 `epMax` 是按最高采样率申报的（数值偏大），HS 声卡被误判成 FS → 每包塞 1ms 音频却按 125µs 发 → **8 倍速** |
| **自校准从未执行** | 校准条件里带了 `urb->status == 0`。等时 URB 只要有包出错，`urb->status` 就是 `-EXDEV`，校准直接跳过；而且只校准一次，错了也不再纠正 |
| **暂停仍在累计进度** | 进度按 `actual_length` 累加。暂停时为了不断流会补静音，`actual_length` 照样是满的 → 声音停了、秒数继续涨 |

本轮修复：

- 修正 sysfs 解析（取路径最后两段 `bus/devnum`），能读到 `speed` 就以它为准；
- 校准改为**按窗口吞吐量**：每 900ms 用"实际送出的音频帧 / 实际耗时"算真实采样率，
  和源采样率偏差超过 ±12% 就按比例修正 `spp`，连续窗口反复校正直到稳定；
  不再依赖 `urb->status`，也不会只校准一次；
- 进度改为累计**真正从音频缓冲取到的帧数**（`audioFrames`），暂停/欠载补的静音不计入；
- 暂停瞬间在 Java 层再冻结一次位置（`Player.frozenPos` / `PcmEngine.frozenMs`），
  并在 seek、恢复播放、切歌时正确复位；
- 位置统一 clamp 到总时长，任何后端计数跑飞都不会把秒数甩到天上；
- 选 alt 时强制优先与描述符**声道数一致**（2 声道数据喂 6 声道 alt 会让帧长错位、速度成倍偏快）。

### 2. debug 版内置日志（手机用户不需要 adb）

正式版不挂载任何入口，日志函数直接短路，零开销。debug 版：

- 右下角 **LOG** 小圆键 → 调试日志面板；
- 「开始记录」后每 500ms 采样一次：`playing / pos / dur / backend / frozen`，
  以及直出通道的 `rate / src / out / head / written` 和原生层的
  `frames / spp / npkts / hz / under / urbs / err / 校准记录`；
- 复现后点「打点」做标记；「停止记录」后可**复制**、**分享**或「另存为…」；
- 记录同时落盘到 `Android/data/com.skeuo.music.debug/files/logs/`，崩溃栈也会写入。

> 面板里 `state` 两行最关键：正常时 `pos` 每秒涨 1000 左右；如果 `pos` 涨得飞快，
> 对比 `pcm.head` 与 `usb.frames` 就能判断是设备消费过快还是计数错了。

## v2.4 修复（UAC 8 倍速 / 循环暂停）

### 1. 独占时进度条飞快跳秒 + 杂音

根因：**URB 的包间隔与设备实际速率不匹配**。

判断 USB 是全速（1ms 一包）还是高速（125µs 一包）依赖 `/sys/bus/usb/devices/*/speed`；
部分系统上这个文件读不到，退回"按端点包长推断"时，遇到 maxPacket 报得比较大的 HS 声卡
就会误判为全速：每个包塞了 1ms 的音频，却按 125µs 发出去 → **数据量 8 倍** →
DAC 收到的是 8 倍速的流，听感就是飞快跳秒 + 噪声。

修复（双保险）：

- 原生层增加**运行时自校准**：记录每个 URB 的提交时刻与它携带的音频时长，
  回收时算比值。连续 8 个满包样本若比值 > 4（打得太快）就把 `spp` 除以 8、
  包数乘 8；若 < 0.25（打得太慢）则反向修正；正常（≈1）就锁定不再动。
- 进度改为按 URB 的 **actual_length** 累加（真正传输成功的字节），不再按请求长度虚报。
- 日志补上 `hs / speed / interval / epMax`，可直接看出判定是否命中。

### 2. 单曲循环仍然暂停

不是循环逻辑本身，而是**重建输出时的系统回调**：

- 切歌/重播会释放并重新接管 USB 接口，系统此时可能广播 `ACTION_AUDIO_BECOMING_NOISY`
  （"耳机被拔出"），`PlaybackService` 收到就 `Player.pause()`；
- 同一时刻也可能收到 `AUDIOFOCUS_LOSS_TRANSIENT`，而旧代码只在 GAIN 时恢复音量、**从不续播**，
  一旦被瞬时打断就永久停住。

修复：

- `Player` 增加 2.5 秒的"输出重建窗口"，窗口内的 `BECOMING_NOISY` 与瞬时焦点丢失一律忽略；
- 记录 `pausedByFocus`，收到 `AUDIOFOCUS_GAIN` 时自动续播（电话结束后也能恢复，而不是一直停着）；
- `replay()` 重新申请一次音频焦点，避免释放 USB 时焦点被永久夺走。

## v2.3 修复（UAC 不播 / 循环暂停 / 权限重复询问）

### 1. 显示"真独占"却不播放，自动跳下一首并循环

根因是一个条件漏了 `usbSink`：

```kotlin
// 旧代码：UAC 模式下 track == null 且 aa == 0，整段被跳过
if (buf != null && (track != null || aa != 0L)) writePcm(...)
```

于是解码器一路解到文件尾，**一帧都没写出去**，`EOS → drainAndFinish` 发现
`framesWritten == 0` 立刻触发 `onDone` → 切下一首 → 再次"瞬间播完" → 看起来就是无限跳歌。

修复：条件补上 `|| usbSink != null`。顺手修了两个会造成同类误判的点：

- **在位检测改用 USB 枚举**（`UsbManager.deviceList`）。接管接口后 `AudioManager.getDevices()`
  可能不再报告这块 USB 声卡，旧逻辑会误判为"已拔出"并关掉直出。
- 单曲循环的回绕加了校验：`seekTo(0)` 后检查 `sampleTime`，网络流 seek 失败时退回完整重开，
  不会卡在"到结尾但没声音"。

### 2. 单曲循环播完暂停

两层原因一起处理：

- `onTrackFinished()` 增加**显式 mode == 2 分支**，无论队列下标如何都走原地重播，绝不进入 `pause()`；
- 引擎侧回绕失败会走 `replay`（重开 extractor），不再停在歌尾。

另外把默认播放模式从"单曲循环"改为**顺序播放**——之前默认就是循环，
用户点一下模式键反而切成了顺序，播到最后一首自然就暂停了。

### 3. 每次重插 USB 都重新询问权限

Android 的 USB 授权在设备断开时会被系统回收，这是平台行为。这一版加了标准的
`USB_DEVICE_ATTACHED` 过滤器（`res/xml/usb_audio_filter.xml`，`class="1"`）：

- 插入声卡时由系统把该设备直接授权给本应用，不再弹 USB 权限框（首次可能弹一次"用哪个应用打开"）；
- 重新插入后 `checkUsb` 会先确认权限，再自动重建独占，不需要手动去点开关；
- `MainActivity` 设为 `singleTop`，避免插拔时叠出多个界面。

## v2.2 更新（自带 UAC 驱动 / 循环图标）

### 1. 真 USB 独占：不再依赖 AAudio

确认 AAudio 只能拿到共享后（设备 USB HAL 未开放 MMAP），这一版把整条 USB 音频链路自己接管了：

```
MediaExtractor → MediaCodec 解码 → PcmFormat 转 16/24/32bit
    → usbfs isochronous URB → USB DAC
```

实现要点（`player/UsbDac.kt` + `cpp/usbdac.cpp`）：

| 环节 | 做法 |
|---|---|
| 找设备 | 遍历 `UsbManager`，挑含 AUDIO（class 1）接口的设备 |
| 选流 | 解析 config descriptor：UAC1/UAC2、AC 接口、AS 各 alt、格式描述符（声道/子槽/位深/采样率）、ISO OUT 端点与包长 |
| 位深 | 16bit 源优先 16bit alt（真 bit-perfect）；24bit 源选 S24_3LE 或 S32_LE；格式自动换算 |
| 独占 | `claimInterface(force = true)` 解绑内核 snd-usb-audio，再 `setInterface(alt)` 占住流式接口 |
| 采样率 | UAC1 发给 endpoint（`SET_CUR 0x0100`），UAC2 发给 clock source（`(clockId<<8)\|iface`），并用 `GET_CUR` 回读校验 |
| 传输 | usbfs `USBDEVFS_SUBMITURB` × 4 个 URB；包长按 `bInterval` 精确调度（FS 1ms / HS 125µs 微帧），44.1k 用小数累加避免长期偏移 |
| 缓冲 | 约 150ms 环形缓冲，4 个 URB 常驻（≈16ms 在飞） |
| 失败 | 任意一步失败（无权限/解绑失败/alt 失败/采样率不符/submit 失败）都回退 AAudio → AudioTrack → MediaPlayer |

- 首次开启会弹系统的 USB 权限框（`PendingIntent` + 动态广播）
- 切歌 / 换音质会重开流并重设采样率；暂停时送静音保持链路；seek 清空环形缓冲
- 传输中途连续失败会抛错，上层自动回退 MediaPlayer，不会静音装死
- 规格牌：UAC 走通显示 `解码器名 独占`；仍共享则显示 `共享`

> **已知限制**：这一版没有实现异步 DAC 的 feedback endpoint（UAC1 10.14 / UAC2 16.16）。
> 对 async DAC，主机按标称速率发包，DAC 自己的时钟若偏差 50~100ppm，几分钟后可能有一次极短的
> 微跳。要彻底消除需要读 feedback 端点做闭环调速，属于下一轮可以补的部分。
>
> 另外，释放接口时内核驱动不一定立刻重新绑定（和那些"要求重新插拔"的播放器一样），
> 关闭独占后如果系统没声音，重插一次即可。

调试：`adb logcat -s SkeuoUsb SkeuoPcm`，会输出选中的 alt、速率、位深、包长与失败原因。

### 2. 单曲循环图标

去掉数字「1」，改成**循环箭头 + 中间一枚小唱片（环 + 中心孔）**，和整体唱机主题一致。

## v2.1 修复（单曲循环 / 24bit 噪声 / 独占）

### 1. 单曲循环会跑到下一首

根因：两个播完回调都写死了 `next(ctx)`，根本不看 `mode`：

```kotlin
setOnCompletionListener { if (queue.isNotEmpty()) next(ctx) }
PcmEngine(... onDone = { ... next(ctx) })
```

修复：

- 新增 `onTrackFinished()` + `nextIndexOnAuto()`：顺序模式到最后一首停、随机模式换一首、**单曲循环返回当前下标**；
- 直出通道在 EOS 处 `seekTo(0) + codec.flush()` 原地续播，**不重新请求直链、几乎无间隙**；
- MediaPlayer 通道直接开 `isLooping`，由系统做无缝循环；
- 播放中切换模式立即生效（直出用 `loopProvider` 实时读取，MediaPlayer 同步 `isLooping`）。

### 2. 部分歌曲有极强噪声

根因：解码器输出的位深被忽略。

| 解码器实际输出 | 旧代码的处理 | 结果 |
|---|---|---|
| 24bit packed（3 字节/采样） | 强制按 16bit 当帧长算 | 采样错位 → **白噪声** |
| 32bit int | 同上 | 同上 |
| float（高解析 FLAC） | 同上 | 同上 |
| 8bit | 同上 | 同上 |

现在所有 PCM 都先解成归一化浮点再写目标格式（`PcmFormat`）：

- 支持 8 / 16 / 24 packed / 32 / float 五种源；
- 目标流是 I16 就量化到 I16，是 float 就写 float32；
- 单声道自动复制成双声道，>2 声道取前两声道；
- 解码器中途 `INFO_OUTPUT_FORMAT_CHANGED`（采样率/声道/位深变化）会重建输出流，不再用错帧长；
- 写入循环处理了「写满返回 0」和暂停，不会丢半帧数据造成爆音。

### 3. USB 独占永远显示"共享"

根因是 **API 用错**：AAudio 的独占流只存在于 MMAP 低延迟通路，性能模式必须是 `LOW_LATENCY`。
之前用的是 `PERFORMANCE_MODE_NONE`，系统会**静默降级为共享流**（`AAudioStream_getSharingMode` 恒为 1），
所以无论在什么设备上、无论重插拔多少次，都只能拿到共享。

修复：

- 原生改为 `AAUDIO_PERFORMANCE_MODE_LOW_LATENCY`（独占的前提）+ 原生采样率 + 定点设备；
- 开流后回读 `sharing / deviceId / sampleRate`，**只有三者都符合才认定独占**；
- 依次尝试 `float→I16`、`USB 设备→默认设备`、`源声道→立体声` 等组合，逐个校验；
- **重新插拔 USB 后自动重试**（`checkUsb` 检测到重新接入 → `reopenOutput`），不需要手动重开开关；
- 界面如实标注：拿到独占显示解码器名，只拿到共享则在后面加"共享"。

> 残留限制：AAudio 能否独占取决于 USB 音频 HAL 是否实现 MMAP。AOSP 的 USB HAL 多数只提供
> tinyalsa 写通路（不支持 MMAP），这时任何基于 AAudio/AudioTrack 的应用都拿不到硬件独占；
> UAPP / HiBy 这类"要求重新插拔"的播放器是自带 UAC 驱动、直接 `USBDEVFS` 拿设备，
> 属于另一套原生音频栈（约 1000+ 行、依赖真机调试）。本版已把 API 层的错误全部修掉，
> 并在 HAL 支持 MMAP 的设备上可以真正独占。

## v2.0 更新（真独占 / 封面 / 圆角）

**1. 封面不刷新（bug）**

三个原因一起修：
- 切到没有封面的歌时，旧封面不会被清掉 → 现在无图就置空
- 快速切歌时旧的下载回调会覆盖新封面 → 回调里校验"是否还是当前这首"
- 歌曲自带 `pic` 为空时没有兜底 → 用专辑详情里的 `albumPic` 补上

**2. 矩形遮罩**

根因是 `setShadowLayer` 的绘制空间不够：阴影需要「模糊半径 + Y 偏移」的余量，但很多控件把圆角矩形画到了 View 边界上，超出部分被裁掉，于是圆角卡片四周出现一圈**硬矩形暗边**。
逐个补齐留白：卡片 5→7dp、LCD 边框内缩 3dp、唱片投影 10→6dp、拨轮 2→4dp、按钮 3→4dp、Hi-Res 金标 1→3dp。现在阴影沿着圆角自然散开。

**3. 真独占（重点）**

新增原生 AAudio 通道（`app/src/main/cpp/aaudio_out.cpp`，约 8KB）：

```
MediaExtractor → MediaCodec 解码 → AAudio（SHARING_MODE_EXCLUSIVE）→ USB DAC
```

- **独占**：`AAUDIO_SHARING_MODE_EXCLUSIVE` + `PERFORMANCE_MODE_NONE`，走 MMAP 通路，不经过 AudioFlinger 混音器
- **绕过 SRC**：流直接用解码器的原生采样率（44.1 / 48 / 96 / 192 kHz），不做系统重采样
- **钉设备**：`AAudioStreamBuilder_setDeviceId(USB 设备 id)`，先按 USB 开，失败再退回默认设备
- **占用效果**：独占成立时这块 USB 声卡被本流占住，系统无法再为其它 App 打开它，它们的媒体会被音频策略改道到外放——也就是你要求的"其他 App 不走 USB"
- **如实上报**：开流后回读 `AAudioStream_getSharingMode`，只有真的拿到独占才在提示里说"真独占"；只拿到共享会显示"共享输出（设备不支持独占）"，规格牌也会标 `(共享)`
- **三级降级**：AAudio 独占 → AAudio 默认设备 → AudioTrack（`setPreferredDevice`）→ MediaPlayer，任何一步失败都不会没声音

> 需要说明：独占能否成立取决于设备/HAL 是否支持 MMAP 独占（绝大多数 8.0+ 机器支持主输出，USB 声卡视厂商而定）。这一版把"能不能独占"变成可验证的事实并如实显示，而不是假装成功。
>
> 因为 AAudio 是 Android 8.0 才有的 API，**minSdk 从 24 提到 26**。原生库只带 arm64-v8a / armeabi-v7a，APK 从 101KB 增到 127KB。

## v1.9 更新

**1. 直出时显示解码器名字**
规格牌原来的 `· BP` 换成当前 USB 解码器的 `productName`（如 `· FiiO K7`），没接设备时显示 `· 直出`；名字过长自动省略。

**2. 精确判断每首歌的最高音源**
用 `/api/song/detail` 返回的 `hrMusic / sqMusic / hMusic` 判断上限：有 `hrMusic` 才是 Hi-Res，只有 `sqMusic` 就是 SQ。
- 拨轮新增 `maxIndex`：超出上限的档位变成淡淡的影子、不可选、拖动会自动弹回
- 当前歌曲最高只有 SQ 时，HI-RES 那一档直接消失
- 金标也只在「选了 HI-RES + 这首歌真有 Hi-Res 音源 + 流确实是无损」三者同时成立时才亮

**3. 专辑页 + 专辑内序号**
- 唱片机左下角新增唱片图标键 → 打开专辑页：封面、专辑名、歌手、曲目列表，点任意一首即以整张专辑为队列播放
- 专辑页不属于底部 Tab，用导航栏右上角的返回箭头回唱片机
- 歌曲序号取 `/api/song/detail` 的 `no` 字段，LCD 的 `TRACK 02` 就是"专辑内第二首"，拿不到时才退回队列位置

**4. 去掉加载计数**
搜索页、评论页不再显示「已加载 N 条 / N 条评论」，只在空结果、到底、出错时给提示。

**5. USB 拔出自动退出直出**
每 1.2 秒检测一次输出设备；从「有」变成「没有」且正在直出时，自动关闭直出并提示「USB 解码器已断开」。

**6. 播放模式**
控制条新增模式键，点一下切换：顺序（播到最后一首停下）/ 随机（不重复当前曲）/ 循环（列表循环）。切歌、自动播完都遵循当前模式，选择持久化。

**7. 修复 Tab 高亮不跟随**
根因：`MainActivity.show()` 直接写 `tab.selected = index`，而 `TabBarView.selected` 只是个普通字段，没有触发 `refresh()`，所以只有点 Tab 时才会更新高亮。现在把它改成带 setter 的属性，赋值即重绘。

## v1.8 更新（Bit-perfect 直出 / 触感 / Hi-Res 金标）

**① Bit-perfect 直出通道**（`player/PcmEngine.kt`）

新增一条与 MediaPlayer 并行的解码直出链路：

```
MediaExtractor（网络流）
  → MediaCodec 解码
  → AudioTrack（原生采样率 + 解码器给的 PCM 编码）
```

- **不重采样**：AudioTrack 用解码器输出的采样率（44.1 / 48 / 96 / 192 kHz），不是系统默认的 48 kHz
- **不降位**：解码器输出 16bit 就按 16bit 送，输出 float 就按 32bit float 送（24bit 整数可被 float32 精确表示）
- **可钉设备**：`AudioTrack.setPreferredDevice(USB DAC)`，把输出直接送到这块声卡
- **独占焦点**：开启后其他 App 的媒体停止且不会被自动恢复
- **自动回退**：任何一步（建解码器 / 建 AudioTrack / 编码不支持）失败，立刻退回 MediaPlayer 并提示，不会没声音
- **状态桥接**：位置由 `playbackHeadPosition` 换算，seek 走 `extractor.seekTo + codec.flush + track.flush`，播完等缓冲排空再切下一首

开关就是规格牌右侧的 USB 键；规格牌会显示 `· BP`，若输出采样率与源不一致（说明被系统重采样）会追加 `→ 48 kHz` 之类的提示。

> 边界说明：Android 公开 API 无法证明"HAL 一定没重采样"，也没有 bit-perfect 的独占通道。这一版做到了应用层能做的一切：原生采样率、不降位、定点设备、独占焦点、并把实际输出规格如实显示出来。要绝对 bit-perfect 仍需自带 UAC 驱动（`UsbManager` 同步传输）+ 自带 FLAC 解码，属于另一个量级的工程。

**② 触感反馈**

用系统 `performHapticFeedback`（无需权限，尊重系统触感开关）：

| 位置 | 触感 |
|---|---|
| 音质拨轮每滚过一格 | `CLOCK_TICK` 机械咔哒 |
| 轻点唱片 / 左右滑动切歌 | `CLOCK_TICK` |
| 红心 | `KEYBOARD_TAP` |
| 底部 Tab / 所有金属按钮 | `CLOCK_TICK` |

**③ Hi-Res 金标**

选中 HI-RES 档且当前流确实是无损（FLAC 或 ≥900 kbps）时，唱片机铝板右下角出现一枚程序绘制的金色认证贴纸：`Hi-Res / AUDIO`，带金边、顶部高光与投影。切回低档位或遇到非无损流会自动隐藏。

## v1.7 更新（音质拨轮 / 实时规格 / USB 独占）

**歌词**：删掉卡片顶部的「歌词 …… 4 / 6」页眉，整块纸面只留给歌词，当前行靠字重 + Aqua 圆点定位。

**音质拨轮**（`QualityWheel`）：

- 凹陷金属槽里的四档鼓轮：`STD / HQ / SQ / HI-RES`，四个档位一屏可见
- 上下拖动滚动、松手自动吸附到最近档；轻点某档直接跳过去
- 中间档白字加粗 + 高亮带，两侧渐隐，左缘一道 Aqua 指示条
- 切换后按新档位重新取流，并从原位置继续播放（`Player.setQuality` → `prepare(startAt)`）
- 档位持久化到 `Prefs.quality`

接口映射：`standard / exhigh / lossless / hires`；旧接口兜底码率 `128k / 320k / 999k / 1.9M`。

**实时规格牌**：播放时显示**真实**的采样率与位深

- 采样率：`MediaExtractor` 读容器头
- 位深：无损 FLAC 直接解析文件头的 `STREAMINFO`（20bit 采样率 + 5bit 位深 + 3bit 声道都打包在第 10~17 字节），有损格式按解码 PCM 16bit 计
- 同时显示编码与码率（来自接口下发的 `type` / `br`），LCD 右上角的标签也会从 `MP3` 变成 `FLAC`
- 换歌 / 换音质自动重新探测（后台线程，不阻塞 UI）

**USB 独占**：

- 检测 `TYPE_USB_DEVICE / USB_HEADSET / USB_ACCESSORY` 输出设备，圆形 USB 键一键开关
- 开启后改用**独占音频焦点**（`AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE`），其他 App 的媒体会停下且不会被自动恢复；Toast 显示 DAC 名称与其支持的**最高采样率**
- 规格牌会追加 `· USB`

> 说明：Android 公开 API 无法把 `MediaPlayer` 钉死在某块 USB 声卡上，也没有 bit-perfect 的独占通道（真独占需要自带 UAC 驱动走 `UsbManager` 同步传输）。这里做的是"检测 + 独占焦点 + 真实规格显示"，属于系统允许范围内最接近的能力。

## v1.6 更新（控件去文字 / 歌词重构 / 复古 LCD）

**所有控件不再依赖文字，改用拟物图形：**

| 原控件 | 现在 |
|---|---|
| 导航栏「返回」胶囊按钮 | 圆形金属键 + 手绘左箭头（齿轮状倒角、按下有内陷阴影） |
| 底部 Tab「唱机 / 搜索 / 评论 / 我的」文字标签 | 纯图标，未选中做"凹刻"（白高光 + 深色字形），选中 Aqua 背光 + 下沉凹槽 |
| 评论页「刷新」文字按钮 | 圆形金属刷新键 |
| 「我的」页「退出」文字按钮 | 红面圆形电源键 |
| 「刷新二维码」长条按钮 | 二维码下方居中的圆形刷新键 |
| 「登录」文字按钮 | 全宽 Aqua 键 + 右箭头 |
| 「用 Cookie 登录」文字+图标 | 圆形/长条只留对勾图标 |

新增手绘图标：返回、前进、刷新、电源、对勾（全部 Canvas 路径，不引资源）。

**歌词界面重构（不再是"矩形文本框"）：**

- 去掉整行高亮色块 —— 任何全宽色块都会读成"输入框"；改为**只用排版层级**：当前句 17sp 加粗墨色，其余 14sp 冷灰按距离渐隐
- 当前句左侧一枚 Aqua 圆点作为"当前行"指示，不再是横贯全宽的条
- 卡片圆角 14dp → 22dp，页眉「歌词 …… 4 / 6」保留但更轻
- 修复一个真实渲染 bug：上下羽化用 `DST_OUT` 会连父容器的卡片底色一起擦掉（四角发黑），现改为**独立图层**内擦除

**绿色 LCD 重构为古早 MP3 / 录音笔点阵屏：**

- 深灰塑料边框（上亮下暗的倒角）+ 压进去的边框内阴影
- 淡橄榄绿 STN 屏：点阵网格 + 扫描线 + 玻璃斜反光 + 字迹轻微重影
- 版面完全照老机器：`TRACK 03` / 三格电平 / `MP3` 标签 / `周杰伦 - 晴天` 滚动歌名 / **分段方块进度条** / 数码时间 `01:23/04:29`
- 播放时显示三角，暂停时显示双竖线；歌名过长自动循环滚动
- 高度 62dp → 78dp，为三段式版面留出呼吸

## v1.5 更新

**歌词不再"冻住"**：旧实现的滚动循环只在"还没滚到位"时才继续请求下一帧，一旦停稳就不再重绘 ——
于是播放走到下一句时没有任何人触发重绘，画面永远停在上一句。现在：

- 页面计时器每 250ms 把播放位置 `progress(ms)` 推给歌词视图，位置一变就重绘；
- 视图自身还有一层兜底轮询（滚动中 60fps，静止 120ms 一次，长时间不动降到 700ms）；
- 页面隐藏 / App 退到后台时停止轮询（`onWindowVisibilityChanged`），不白耗电；
- 拖动唱针擦洗时，歌词也会跟着跳（`onScrubTo` → `progress`）。

**视觉重做**：

- 卡片顶部加页眉：左侧「歌词」，右侧「当前句 / 总句数」，中间一条向右渐隐的细线；
- 当前句 16.5sp 加粗墨色，托一条淡 Aqua 圆角高亮带，左缘一道 Aqua 书签条；
- 其余句 14sp 冷灰，按离中心的距离渐隐（最低 26% 不透明度）；
- 行距从 16dp 加到 18dp，整行上下羽化 26dp，不再硬裁切；
- 空态换成程序绘制的迷你黑胶：深色盘面 + 细纹 + 浅色标签 + 中心孔，配"暂无歌词 / 纯音乐"双行说明；
- 加载中、加载失败分别有独立文案；
- 卡片很矮（小屏 / 横屏）时，超长句自动不再放大，避免一句吃掉整屏。

## v1.4 修复

| 问题 | 原因 | 修复 |
|---|---|---|
| LCD 不读秒 | 按在唱针上时先置位"擦洗中"，而"轻点"分支只切播放、从不收尾，`scrubbing` 永久为 true，计时器从此不再刷新 | 按下唱针不再立即进入擦洗，转动超过 3° 才真正开始（`onScrubStart` 必然配一次 `onScrubEnd`）；计时循环改 `try/finally` 且不再依赖 `Player.playing`，异常也不会断 |
| LCD 文字不对齐 | 标题居中、副行左对齐、时间右对齐，三条基线各算各的 | 标题与副行统一左对齐；两行都用 `fontMetrics` 反推基线做视觉居中；时间右下角同一基线上右对齐 |
| 右上角账号名溢出 | 导航栏胶囊宽度固定 76dp，昵称按字数无限画 | 删掉右上角账号按钮（登录入口只在底部「我的」），仅歌单详情临时占用它显示"返回" |
| 标题文案 | —— | 首页标题「拟物唱机」→「唱片机」，待机文案同步改为「唱片机 · 待机」 |
| 顺带 | 危险态按钮在纯色降级下是白底白字 | `flatOr` 兜底色改用 `bot`（红），退出按钮可见 |
| 顺带 | 总时长在 prepared 前显示 `--:--` | 用歌曲元数据时长兜底 |

## v1.3 更新

- **账号歌单**：新增 `/api/user/playlist` 读取（含"我喜欢的音乐"），歌单详情读取 `trackIds` 用于红心判定；「我的」页从单一登录页升级为个人中心 + 歌单 + 详情三级
- **红心**：新增 `/weapi/like` 收藏接口（旧接口兜底），乐观更新 + 失败回滚；登录后从 `/api/likelist` 同步状态（失败则回退到"我喜欢的音乐"歌单的 trackIds）
- **暂停**：删掉所有播放按钮，轻点唱片即暂停/播放（唱片停转、唱臂抬起）
- **切歌**：由按钮改为**左右滑动唱片**，带滑出/滑入 + 淡出动画；起手在唱针上也会按横滑判定切歌
- **歌词**：改用 `StaticLayout` 自动换行，长句不再被省略号截断；按实际行高累加滚动，当前行字号更大
- 顺带修掉擦洗进度基准值为 0 的 bug（`baseMs` 之前未取当前播放位置）

## v1.2 修复的 Bug

| 问题 | 原因 | 修复 |
|---|---|---|
| 所有文字大 3 倍 | `TextView.textSize = sp(x)` 又乘了一次 density（setTextSize 默认按 sp 解释） | 统一改为直接传 sp 数值 |
| 图片偶发不显示 | 同一 URL 并发请求时，后续回调被直接丢弃 | 改为等待队列，全部回调派发 |
| 评论翻页错位/重复 | 把「热门评论」条数也算进了 offset | offset 按页大小递增 |
| 搜索结果计数错误 | 用「已加载 + 本页」当总数 | 改为「已加载 N 条」，并提前判定到底 |
| 键盘挡住搜索框、Tab 浮在键盘上 | edge-to-edge 后 `adjustResize` 失效 | 手动处理 IME inset，并隐藏 Tab |
| 后台切歌可能崩溃 | 后台 `startService` 受限 / `startForegroundService` 未在 5 秒内 `startForeground` | 改 `startForegroundService` + 占位通知兜底 |
| 来电不暂停 | 未处理音频焦点丢失 | API 26+ `AudioFocusRequest`，失焦暂停、可 duck |
| 拖动进度后时间闪回 | `seekTo` 异步完成前读到旧位置 | 记录 seek 目标并短暂以此为准 |
| 擦洗后唱片角度跳变 | ValueAnimator 暂停/恢复会覆盖角度 | 改为自绘旋转，角度连续 |
| LCD 跑马灯抖动 | 每 500ms 更新副行导致滚动重置 | 时间独立右侧绘制，副行只在变化时重置 |
| 登录页切走再回来不再轮询 | `onHide` 清了定时器 | `onShow` 恢复轮询 / 重新取码 |
| 通知图标可能崩 | 矢量资源作通知图标 | 按密度绘制位图 + 占位通知 |
| 状态栏遮挡 / 底部被手势条压住 | 硬编码 `status_bar_height` | 动态 insets（状态栏/刘海/手势条/IME） |

## 验证情况

- **二维码**：全版本（v1~v10）× L/M 两级共 76 例，经 OpenCV 与 zxing-cpp 双解码器全部解码通过（曾修复 v7+ 校正图形坐标偏移的 bug）
- **接口**：搜索 / 榜单 / 播放直链 / 评论 / 扫码取 key / 轮询 均实测返回预期 JSON 结构
- **UI**：Robolectric 冒烟测试在 JVM 上真实启动 Activity、构建并绘制全部四个页面与全部拟物控件，无异常（`preview/` 里的截图即来自该测试）
- **歌词**：LRC 解析支持 `[mm:ss.xx]` 与一行多时间标签，接口实测返回正确结构
- **多尺寸**：320 / 360 / 412 / 430dp 四种屏宽下渲染整机，无溢出、无遮挡（`preview/7~10`）

## 构建与运行

```bash
# 需要 JDK 17+ 和 Android SDK（platforms;android-35, build-tools;35.0.0）
export ANDROID_HOME=/path/to/sdk
./gradlew assembleRelease        # 产出 app/build/outputs/apk/release/app-release.apk
./gradlew assembleDebug          # 排障版（包名 .debug，可与正式版并存，内置日志面板）
./gradlew test                   # 单元测试 + Robolectric 冒烟测试
```

- 项目已内置 `keystore.jks`（口令 `******`）用于签名；**正式发布前请替换成自己的密钥**
- `minSdk 26`（Android 8.0+，AAudio 独占要求），`targetSdk 35`

## 工程结构

```
app/src/main/java/com/skeuo/music/
├── api/        Crypto(WEAPI加密) Http Api(业务接口+降级) Model
├── player/     Player(播放内核)  PlaybackService(前台服务+MediaSession)
├── ui/         Skin(程序化纹理) Widgets(拟物控件) 4个页面 Adapters
└── util/       Base(线程/工具) Images(图片缓存) Prefs Qr(二维码编码器)
```

## 已知限制

- VIP / 无版权歌曲无法播放（官方接口限制，登录后可改善）
- 手机号+密码登录可能触发官方风控（需要验证码），推荐用扫码或 Cookie 登录
- WEAPI 在部分机房 IP 上被限制（返回空），此时自动走旧接口通道；真机家用网络一般两者都可用
- 预览截图由 Robolectric 纯色降级模式渲染（无渐变），真机上白瓷卡片、拉丝金属与玻璃高光会完整呈现 Snow Leopard 质感
- 纯音乐 / 无歌词曲目显示"暂无歌词"
