# SkeuoMusic · 唱机

> 一台装进口袋的 Snow Leopard 唱机 —— 第三方网易云音乐 Android 客户端。

![Kotlin](https://img.shields.io/badge/Kotlin-2.2-7F52FF?logo=kotlin&logoColor=white)
![Android](https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-3DDC84?logo=android&logoColor=white)
![License](https://img.shields.io/badge/License-MIT-blue)
![APK](https://img.shields.io/badge/APK-~418%20KB-brightgreen)

**SkeuoMusic（唱机）** 是一个从零手写的第三方网易云音乐安卓客户端：银灰拟物 UI、真实唱盘手势、
自研 FLAC 解码，以及一套直接接管 USB DAC 的 **UAC bit-perfect 直出通道**。

除一支小体积自研原生库（`libskeuoaa.so`，约 300 KB）与 Kotlin 标准库外，**零第三方运行时依赖**：
没有 OkHttp / Retrofit、没有 Glide / Coil、没有 Compose、没有 AndroidX UI，全部界面用 Canvas 与原生 View 绘制。
Release 主包（arm64-v8a）约 **412 KB**，已开启 R8 full mode、资源收缩与 16 KB 页对齐。

## 预览

| 唱机（浅色） | 唱机（深色） |
|---|---|
| ![唱机](docs/screenshots/player.png) | ![唱机深色](docs/screenshots/player_dark.png) |

| 深色设置 | 平板布局 |
|---|---|
| ![深色设置](docs/screenshots/settings_dark.png) | ![平板](docs/screenshots/player_tablet.png) |

| 专辑页 | 纸白（纤维纸面） |
|---|---|
| ![专辑](docs/screenshots/album.png) | ![纸白](docs/screenshots/paper.png) |

> 截图由 Robolectric 在 JVM 上直接渲染真实 View 树得到（`UiPreviewTest` / `VisualMatrixTest`），
> 不是后期合成的效果图。

## 特性

### 唱机与手势

- **整机就是唱机**：轻点唱片 = 播放/暂停；上下滑 / 左右滑 = 切歌（纸页抽动动画）；拖动唱针 = 擦洗进度。
- **擦洗时放真实音乐**：正转正放、反转倒放，速度跟手；直出 / 独占通道同样出声。
- **机械细节**：唱针随音槽由外圈移到内圈，暂停抬臂、播放落针，转盘带惯性启停；唱盘盘体与音槽预渲染为 Bitmap。
- **多尺寸适配**：320dp 紧凑屏、常规竖屏、横屏双栏、平板都重新排布；支持深色模式与「减少动效」。
- **三套皮肤**：银灰金属 + 绿屏（默认）、灰蓝 Aqua、纸白 + 黑胶（暖象牙纤维纸面，平铺云斑与短纤维纹理）；强调色可切换并自动保证对比度。
- **系统级控制**：锁屏 / 通知栏媒体控制、耳机拔出暂停、来电与音频焦点处理、后台播放前台服务。

### 音频与 Bit-perfect 直出

- **自研 FLAC 解码**：24bit 全程不降位，零间隙切歌；支持歌词与内嵌标签。
- **UAC 独占直出**：`claimInterface(force)` 接管 USB 解码器 → isochronous URB 直推 PCM，
  绕开 AudioFlinger 与系统重采样。8 个 URB 在飞、600 ms 环形缓冲、速率自校准，
  回退链 **UAC → AAudio 独占 → AudioTrack** 全程静默降级。
- **USB 直出软件音量**：绕开系统音频栈后仍可在 App 内以 0.1% 步进衰减 PCM；100% 时不参与运算，保持 bit-perfect。
- **格式覆盖**：FLAC / ALAC / MP3 / WAV / Vorbis 等；系统 MediaCodec 解不了的由内置解码器兜底。
- **离线缓存**：音频 FLAC 落盘（保留天数 / 容量上限 / 在用保护）、歌词先磁盘后网络，断网也能看词听缓存。
- **状态栏歌词**：Flyme 状态栏歌词，可开关。

### 曲库与内容

- **搜索即播**、账号歌单、每日推荐（与官方 App「默认推荐」同源）、热评分页。
- **评论与专辑**：评论首字徽章、专辑页手绘黑胶、曲目序号与封面。
- **登录**：扫码（内置自研二维码编码器）/ 手机号 + 密码 / Cookie 粘贴。
- **纯本地曲库**：SAF 选择文件夹，自建索引持久化，支持同目录 `.lrc` 与内嵌歌词；提供「纯本地模式」，断网也能用。
- **播放状态恢复**：队列（最多 200 首）、当前曲、进度、播放模式与音质落盘；冷启动恢复为暂停，点播放从断点续播。
- **下载**：后台串行下载到 `Music/唱机/<专辑名>/`（FLAC 原格式）；支持取消、重试、HTTP Range 断点续传与残留清理。
- **播放模式**：顺序 / 随机 / 单曲循环（原地无缝重播）。

### 工程

- **零第三方运行时依赖**，Kotlin 2.2 + 原生 C++。
- **应用体积**：Release 主包 ≈ 418 KB（arm64-v8a），universal ≈ 530 KB。
- **安全**：Cookie 使用 AndroidKeyStore AES-GCM 加密存储（旧明文自动迁移，Keystore 不可用时回退明文）；
  请求日志脱敏；备份规则显式排除全部域。
- **资源化**：431 条用户可见文案已全部抽到 `res/values/strings_*.xml`，无硬编码界面文本。
- **质量门禁**：290 个 JVM / Robolectric 测试通过，`lintDebug` 为 `No issues found.`。
- **16 KB 页对齐**：原生库显式 `-Wl,-z,max-page-size=16384`，兼容 Android 15+ 16 KB 页设备。

已刻意砍掉：歌单管理、私信、动态、云盘、MV……只保留听歌真正需要的东西。

## 下载与安装

- 推荐从 [Releases](../../releases) 下载 `SkeuoMusic-6.0.0-arm64-v8a.apk`（2017 年后的设备基本都是 64 位）。
- 32 位老设备或不确定架构时使用 `SkeuoMusic-6.0.0-universal.apk`。
- 仓库 `dist/` 也保留了当前版本 APK 与 `SHA256SUMS.txt`。

> **签名说明**：仓库内附带的 APK 使用 **debug 证书** 签发，仅用于功能验证与侧载体验。
> 正式分发请用你自己的 `keystore.jks` 重新构建（见下方「签名」）。`versionName=6.0.0`，`versionCode=84`。

## 自行构建

### 环境要求

| 项 | 版本 |
|---|---|
| JDK | 17+ |
| Android SDK | platform 36、build-tools 36.0.0 |
| NDK | 26.1.10909125 |
| CMake | 3.22.1 |
| Gradle / AGP / Kotlin | 8.13（wrapper）/ 8.13.2 / 2.2.21 |

```bash
git clone https://github.com/<you>/SkeuoMusic.git
cd SkeuoMusic

export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk

./gradlew test                  # 290 个 JVM / Robolectric 测试
./gradlew lintDebug             # 0 errors, 0 warnings
./gradlew assembleRelease       # 三份 Release APK
```

产物在 `app/build/outputs/apk/release/`：

| 产物 | 说明 |
|---|---|
| `app-arm64-v8a-release.apk` | 主包，只带 64 位原生库（≈ 418 KB） |
| `app-universal-release.apk` | 通用包，arm64-v8a + armeabi-v7a（≈ 530 KB） |
| `app-armeabi-v7a-release.apk` | 纯 32 位包，一般不需要 |

`test` 中的 `UiPreviewTest` / `VisualMatrixTest` 会把真实渲染截图写到 `/tmp/skeuo-preview/`，方便检查不同尺寸与深色主题。

### 签名

发布签名从项目根目录的 `signing.properties` 或环境变量读取（两者都已在 `.gitignore` / 环境变量中隔离，不会入库）：

```properties
storePassword=***
keyAlias=skeuo
keyPassword=***
```

```bash
export SKEUO_STORE_PASSWORD=***
export SKEUO_KEY_ALIAS=skeuo
export SKEUO_KEY_PASSWORD=***
```

并把 `keystore.jks` 放到项目根目录。找不到密钥时自动回退 debug 签名，保证 clone 下来即可构建。
**请长期备份 `keystore.jks`**：换签名后老用户无法覆盖升级。

## 项目结构

```
SkeuoMusic/
├── app/
│   ├── src/main/java/com/skeuo/music/
│   │   ├── App.kt / ui/        纯代码拟物 UI（Skin / Widgets / 各页面），无 XML 布局
│   │   ├── api/                网易云 WEAPI（AES×2 + RSA）与 /api/ 降级、模型解析
│   │   ├── player/             Player · PcmEngine · UsbDac · AaOut · Flac · LyricStore
│   │   │                       PlaybackStore · PlaybackService · AudioCache …
│   │   ├── util/               Download · LocalLibrary · Prefs · CookieCipher · Qr · BugLog …
│   │   └── cpp/                usbdac.cpp（iso URB 直推）· aaudio_out.cpp · 内置解码器
│   ├── src/main/res/           字符串资源（values/strings_*.xml）、图标、主题
│   └── src/test/               290 个 JVM / Robolectric 测试与截图矩阵
├── docs/
│   ├── HISTORY.md              版本迭代与缺陷修复记录
│   ├── DESIGN-5.7.md           视觉设计规范（银盐唱机）
│   ├── AGP9-MIGRATION.md       AGP 9 / Gradle 9 / Kotlin 2.5 迁移评估
│   └── screenshots/            README 截图
├── dist/                       当前版本 APK 与 SHA256SUMS.txt
├── tools/alac_regression/      ALAC 回归工具
└── THIRD_PARTY_NOTICES.md      第三方组件许可说明
```

### 架构速览

- **播放链路**：`Player` 负责队列、播放模式、音频焦点与状态落盘；`PcmEngine` 用 MediaCodec 或内置解码器把音频解成 PCM，
  按路由交给 `UsbDac`（UAC 独占）、`AaOut`（AAudio 独占）或 `AudioTrack`（共享回退）。
- **状态持久化**：`PlaybackStore` 以 `.tmp + fsync + rename` 原子写入 `filesDir/playback.json`；写盘在独立 daemon 线程合并去重。
- **线程模型**：`PcmEngine.release()` 不在主线程 join；收尾任务由单线程 `pcm-teardown` 排队，新引擎在打开独占输出前最多等待 600 ms。
- **曲库**：`LocalLibrary` 在后台线程加载与扫描，通过监听回调通知主线程刷新已创建页面。
- **下载**：后台单队列串行；`Http.download` 支持 `Range` 206 续传、206/200 对账与取消清理。
- **原生 USB**：`usbdac.cpp` 使用 `CLOCK_MONOTONIC` 条件变量、非阻塞 REAPURB 与自适应轮询；drain 超时宁可泄漏 Sink 也不提前释放，避免内核 DMA 写入已释放内存。
- **UI**：`Skin` 提供三套主题 Token 与对比度保障；`Widgets.kt` 自绘唱盘、LCD、歌词、按钮、滑块、导航条等，所有绘制热路径对象均预分配或按尺寸缓存。

更多设计细节与迭代史见 [docs/HISTORY.md](docs/HISTORY.md)，视觉规范见 [docs/DESIGN-5.7.md](docs/DESIGN-5.7.md)。

## 已知限制与路线图

- **真机 USB 矩阵**尚未完成：UAC1/UAC2 × 44.1/48/96/192 kHz × 反馈/无反馈 × 热拔插 × 16 KB 页设备，需要真实硬件验证。
- **正式签名 / AAB** 未包含在仓库中；`dist/` 内为 debug 签名包。
- **无障碍**目前仅完成基础 `performClick` 补齐，未做完整 AccessibilityNodeInfo 与 TalkBack 适配。
- **AGP 9 / Gradle 9 / Kotlin 2.5** 尚未实际升级（构建脚本已改用 `compilerOptions`，迁移步骤见 [docs/AGP9-MIGRATION.md](docs/AGP9-MIGRATION.md)）。
- 歌词与封面来自网易云接口，仅作界面展示；请支持正版音乐。

## 免责声明

- 本项目**仅供学习与技术研究**，接口来自网易云音乐网页版（非官方公开 API），不存储、不上传任何用户数据。
- 本项目不提供任何盗版音源或破解付费内容的功能；音乐内容的版权归网易云音乐及版权方所有。
- 使用本项目产生的任何问题由使用者自行承担；如有侵权请联系删除。

## License

[MIT](LICENSE) © 2026 SkeuoMusic contributors

原生库包含的第三方组件（Apple ALAC decoder、stb_vorbis、minimp3、dr_wav）许可见
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。Kotlin 标准库遵循 Apache License 2.0。
