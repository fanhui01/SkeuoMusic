# SkeuoMusic 6.0.0 更新报告

日期：2026-12-15  
基线：`SkeuoMusic-5.4.3-源码.zip`（versionCode 80 / versionName 5.4.3）  
产物：`dist/SkeuoMusic-6.0.0-arm64-v8a.apk`、`dist/SkeuoMusic-6.0.0-universal.apk`

## 一句话结论

5.5.0 先按 8 条审查线修掉了 **USB 驱动重绑 P0、Android 8/9 下载必失败 P0、输出假活 P0**，完成 targetSdk 36 与数据安全；5.6.0 再把 10 条视觉工作流全部落地：设计 Token、强调色对比度、深色材质、图标线宽、唱机铭牌、LCD 玻璃、设置分组、评论首字徽章、启动页/图标、页面转场与减少动效。零第三方运行时依赖的约束保持不变。

## 6.0.0 工程债清零（本次新增）

| 工作流 | 落地 |
|---|---|
| 播放恢复 | PlaybackStore 落盘队列/下标/进度/模式/音质；冷启动恢复为暂停，按播放从断点续播 |
| 异步释放 | PcmEngine 退出/切歌不再主线程 join；单线程 teardown，新引擎独占打开前最多等 600ms |
| 启动 | LocalLibrary 后台 loadAsync + 监听；App 不再主线程解析 library.json |
| 下载 | cancel / 最多 2 次重试 / Range 206 续传 / 半截保留 / 24h 临时文件清扫 |
| 原生 | drain 超时不释放防 UAF；nativeWrite 边界+异常检查；MONOTONIC 条件变量；自适应轮询；nativeMaxPackets |
| 网络/安全 | Keystore AES-GCM Cookie（回退明文+迁移+内存缓存）；csrf 补写；Tasks Job/cancel/超时/cancelAll |
| 性能 | 唱盘盘体预渲染 Bitmap；歌词去 saveLayer/DST_OUT；专辑 320dp 紧凑适配 |
| 字符串 | 431 条用户可见文案抽到 7 个资源文件（Widgets/设置/内容页/登录/播放器/util/API），全量 `getString` 占位符 |
| lint 收口 | 61 DrawAllocation 真修（字段复用/尺寸缓存）、19 SetTextI18n、13 ViewConstructor、6 ClickableViewAccessibility、7 ObsoleteSdkInt、备份规则/ChromeOS/BatteryLife/TypographyDashes 全部清零（`No issues found.`） |
| 构建脚本 | `kotlinOptions` → `kotlin { compilerOptions }`；AGP 9 / Gradle 9 / Kotlin 2.5 迁移因离线无法下载构件，步骤见 `docs/AGP9-MIGRATION.md` |
| 测试 | PlaybackStore 6、PrefsCookie 8、Tasks 5、VisualMatrix 8、PcmResume 3、PaperTheme 2、PaperTexture 1 |
| 修订（6.0.0） | 独占暂停恢复竞态修复（初始化中播放/onReady/AAudio PAUSING/UAC 唤醒/看门狗/焦点迟到回调）；纸白改为暖象牙纤维纸面 + 卡片纸纹 Shader；歌单 >1000 首按完整 trackIds 分批补齐 song/detail 并按原顺序合并 |

## 5.7.0 设计系统冻结

| 工作流 | 落地 |
|---|---|
| 组件状态 | SkeuButton 禁用态；StatusRow Tone（NORMAL/OK/WARN/ERROR）+ sp；HintView/Skeleton 深色与减少动效 |
| 唱机仪表 | LcdView `spec` 页眉规格（如 `44.1/24 FLAC`）；QualityWheel 档位语义与键盘切换；TabButton performClick |
| 专辑页 | 封面 88dp + 背后手绘黑胶 + 播放整张圆键；空/错态 HintView 可点击重试 |
| 搜索 / 评论 | 失败态“点此重试”，加载/空/成功均禁用重试；hint 色随主题 |
| 登录页 | 扫码 / 手机号 / Cookie 三段式，切走停止轮询、切回恢复 |
| 回归测试 | VisualMatrixTest：320dp、深色唱机、深色设置、平板重排，截图 `/tmp/skeuo-preview/matrix/` |

## 5.6.0 视觉增量

| # | 工作流 | 落地 |
|---|---|---|
| 1 | 设计 Token | `ui/Design.kt`：Space/Radius/Type/Elevation；`SkeuButton` 字号从 dp 修正为 sp |
| 2 | 强调色可读性 | `Skin.ACTION` / `DANGER_TEXT` 自动保证 SURFACE 上 4.5:1；3 主题 × 6 强调色全过 |
| 3 | 深色材质 | `RAISED/SUNKEN/DARK_RIM`；卡片/按钮加顶边冷高光、底部环境影 |
| 4 | 图标规范 | 线宽收敛为 .10s/.12s/.14s 三档 |
| 5 | 唱机铭牌 | LOCK/SRC/USB/AA 状态前缀 + 颜色；源/输出规格对比更直观 |
| 6 | 封面/占位 | 封面 180ms 淡入；无封面显示歌名首字，再退回音符 |
| 7 | 设置信息架构 | 7 条同级 caption → 4 组（外观 / 曲库与存储 / 播放与输出 / 独占与音量） |
| 8 | 列表评论 | 无头像时按用户名生成低饱和首字徽章；字号走 Type Token |
| 9 | 启动页/图标 | Android 12+ 拟物底色启动页、夜间底色、唱片+唱臂自适应图标 |
| 10 | 动效 | 拖动/切页轻微纸页缩放；`ANIMATOR_DURATION_SCALE<=0` 时全部落终态 |

## 一、平台与发布

| 项 | 5.4.3 | 5.5.0 |
|---|---|---|
| compileSdk / targetSdk | 35 / 35 | **36 / 36** |
| AGP / Gradle / Kotlin | 8.7.3 / 8.9 / 2.0.21 | **8.13.2 / 8.13 / 2.2.21** |
| 返回键 | `onBackPressed` | API 33+ `OnBackInvokedDispatcher`，26–32 保留旧入口 |
| 明文流量 | 全局允许 | `network_security_config` 仅放行网易云媒体域 |
| CI | `test assembleRelease` | `lintDebug test assembleRelease` + 缓存/最小权限 |
| 原生硬化 | 16 KB 对齐 | 追加 `-fvisibility=hidden`、`-z relro -z now` |
| JNI | 整类 keep | `native <methods>` 统一保留，34 个符号全导出 |

## 二、修复的关键缺陷

### P0

1. **USB 退出独占后内核驱动没有真正重绑**
   - 旧：`ioctl(fd, USBDEVFS_CONNECT, 0)`，usbfs 顶层没有该 handler，返回 `ENOTTY`。
   - 新：`USBDEVFS_IOCTL { ifno, USBDEVFS_CONNECT }`，对 AS/AC 接口逐个重绑；失败路径也补。
   - 影响：关闭直出后 DAC 不再“从系统里消失”，AAudio/AudioTrack 回退能找到设备。

2. **Android 8/9 下载必失败 / 重下先删旧文件**
   - 旧：`cacheDir` 的临时文件 `renameTo` 公共 `Music/`，跨挂载点返回 `EXDEV`；且先删旧文件。
   - 新：在目标目录写 `.part` → `fsync` → 长度校验 → 成功后才删旧 → `rename` → `MediaScanner` 通知。
   - 影响：8/9 能正常入库；失败保留旧副本。

3. **输出端“建得起来但一个字节都不收”时永久无声**
   - 旧：`write()` 返回 0 时无限 2ms 重试，`onFail` 永不触发。
   - 新：UAC/AAudio/AudioTrack 三条写循环统一 3 秒无进展看门狗，抛错走回退链。

### P1 / 数据安全

- **下载完整性**：只接受 HTTP 200，校验 `Content-Length`，截断文件不入库。
- **MediaStore 两阶段提交**：先写新文件、发布、再删旧、最后改正式名；任何一步失败至少保留一份可播放文件。
- **索引不被失败查询清空**：cursor 为 null / 目录不可读返回失败；`clearAll` 失败返回 -1 且不清索引。
- **本地曲库索引迁到 `filesDir`**：清缓存不再清掉本地库 id / 匹配 / 歌词；旧索引自动迁移。
- **单曲元数据读取失败保留旧条目**：不再用文件名覆盖标题/歌手/封面/歌词；任一子目录读取失败则整次扫描失败，保留旧库。
- **登录态原子写**：`saveSession` / `logout` 单次 `edit()`；Cookie 合并加锁并支持空值删除。
- **日志线程安全**：`SimpleDateFormat` 改 `ThreadLocal`，`log()` 全兜底；日志文件 8 MB 轮转。

### USB 细节

- 包长按 `ceil(fpp)` 个完整帧校验，44.1k/24bit 不再因 34 字节端点少 9.3% 采样。
- UAC2 反馈固定 4 字节、UAC1 固定 3 字节；描述符不一致时关闭反馈。
- UAC2 `setInterface` 后回读采样率，被复位到 48k 时重设。
- `GET_RANGE` 不完整时去掉速率过滤再试一轮。
- 缺 `bNrChannels` 的 alt 直接丢弃，不再默认 2 声道。
- UAC2 `bmControls` 按 bit0+bit1 判定只读/读写。
- UAC1 wIndex 回退时同时切换 recipient（`0x21/0xA1`）。

### 播放 / 缓存

- `decodeFlac` 用 `try/finally` 关闭当前 `FlacSource`，gapless/停止/失败不再漏 HTTP 连接和 `.part`。
- tee 在 `inputStream` 打开失败时也关闭，避免 key 永久卡在 `writing`。
- 直链失败时从 `AudioCache` 按音质从高到低找已落盘文件播放；断网可听已缓存歌。
- 网络类 MediaPlayer 错误（-1004/-110/-1007）不再永久拉黑设备；看门狗超时也不写黑名单。
- 本地下载的 MP3 不再被当成 FLAC 送进自解码器（按真实扩展名标 type）。
- 停止播放时解除缓存 pin，清缓存能真正删掉最后一首。
- Float→整数满量程改为 2^(n-1)，24bit/16bit 负半轴不再差 1 LSB。

## 三、设计 / 交互

- **深色主题**：SkeuButton、导航键、Tab、红心、歌词、评论正文全部走 `Skin.TEXT_*` / `Skin.accent`；系统栏图标明暗跟随皮肤。
- **窄横屏**：640dp 横屏左栏仅约 314dp，原“66 + 196 + 84”必然溢出；规格条改 `weight=1` + ellipsize，控制条 56→64dp，USB/模式键不再被裁。
- **慢点按**：唱盘 350–620ms 松手落入长按与轻点的空档；现在只要长按未触发、位移在 slop 内就按轻点处理。
- **封面**：URL 变化立即清旧封面，异步新图到达前不会显示上一首；请求 300→600px。
- **独占状态灯**：改看 `uacActive || exclusiveActive`，回退 AudioTrack 时显示“已请求 · 回退中”，不再一直亮绿。
- **清空下载**：第一次点进入“确认?”态，3 秒内再点才删；失败明确提示。
- **后台限制**：设置页新增“后台”状态行 + 电池优化入口，UAC 被冻结时不用去唱机页等提示。
- **无障碍**：唱盘/LCD/歌词/音量滑块补 `contentDescription`，红心/唱盘补 `performClick`。

## 四、网络 / 歌词

- `urls` 的 v1 端点 200 但 `data` 为空时继续走 old weapi / legacy，不再误判“无版权”。
- JSON null 统一过滤，避免 `"null"` 进入 URL / 歌词。
- YRC 字文本按两个时间标签之间整段截取，`(Live)` 不再被截断。
- 本地 `.lrc` 先 UTF-8，出现替换字符回退 GB18030，并去 BOM。
- 歌词磁盘读命中刷新 mtime，常听歌不被 LRU 误删；清缓存同时清音频/歌词/图片。
- 状态栏歌词 `begin` 先清 lines 再写 songId；当前行二分；Flyme 判定缓存。

## 五、验证结果

```bash
export JAVA_HOME=.../jdk17
export ANDROID_HOME=.../android-sdk
./gradlew clean lintDebug test assembleRelease
```

| 项 | 结果 |
|---|---|
| `lintDebug` | ✅ 0 errors / 0 warnings / 0 hints（`No issues found.`） |
| JVM 测试（debug） | ✅ **290 / 290** |
| JVM 测试（release） | ✅ **290 / 290** |
| `assembleRelease` | ✅ arm64 / armeabi-v7a / universal 三包 |
| JNI 符号 | ✅ **35** 个 `Java_com_skeuo` 全导出 |
| 16 KB 页对齐 | ✅ LOAD 段 `Align = 0x4000` |
| zipalign | ✅ `-P 16` 校验通过 |
| 主包体积 | **≈418 KB**（arm64-v8a，压缩后） |
| 签名 | ⚠️ 当前环境无原始 `keystore.jks`，release 回退 **debug 证书**，仅用于测试安装 |

> 真机未验证：USB claim/setInterface/control transfer/URB、关独占后驱动重绑、弱网/离线缓存命中。这些只能在硬件上确认。

## 六、仍待处理 / 后续建议

1. **UAC 真机矩阵**：UAC1/UAC2 × 44.1/48/96/192 × 反馈/无反馈 × 热拔/复位 × 16 KB 页设备。
2. **发布签名**：把原始 `keystore.jks` 放回根目录并配置 `signing.properties`，否则老用户无法覆盖升级。
3. **AGP 9 / Gradle 9 / Kotlin 2.5 实际升级**：本次环境离线无法下载构件，已做 `compilerOptions` 前置迁移并给出 `docs/AGP9-MIGRATION.md` 步骤。
4. **完整无障碍**：6.0 计划中已明确放弃；本轮仅完成 lint 要求的 `performClick` 补齐。
5. **真机确认后**再考虑 UAC 12–16 URB、USBDEVFS_MMAP 等传输优化。
6. **多语言**：本轮已把 431 条用户可见文案资源化；其余日志/内部错误保持中文，如需英文界面可在资源文件基础上追加 `values-en`。

## 七、文件索引

- 平台/构建：`build.gradle.kts`、`app/build.gradle.kts`、`settings.gradle.kts`、`gradle/wrapper/*`、`.github/workflows/build.yml`
- 平台行为：`app/src/main/AndroidManifest.xml`、`res/xml/network_security_config.xml`、`res/xml/data_extraction_rules.xml`、`ui/MainActivity.kt`
- USB：`player/UsbDac.kt`、`cpp/usbdac.cpp`
- 播放：`player/PcmEngine.kt`、`Player.kt`、`PcmFormat.kt`、`Flac.kt`、`KeepAlive.kt`
- 存储：`util/Download.kt`、`LocalLibrary.kt`、`Prefs.kt`、`BugLog.kt`、`Images.kt`、`LyricStore.kt`
- UI：`ui/Widgets.kt`、`PlayerPage.kt`、`SettingsPage.kt`、`LoginPage.kt`、`Adapters.kt`
- 文档：`docs/HISTORY.md`（新增 5.6.0 / 5.5.0 条目）、`README.md`、`THIRD_PARTY_NOTICES.md`
- 测试：`player/UacParseTest.kt`、`ui/OrientationTest.kt`、`ui/DesignTokenTest.kt`、`ui/SkinContrastTest.kt`、`util/BugLogTest.kt`、`util/YrcTest.kt`、`player/PcmFormatTest.kt`
