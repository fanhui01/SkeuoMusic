# AGP 9 / Gradle 9 / Kotlin 2.5 迁移评估（6.0.0）

## 结论

**尚未迁移，当前仍是 AGP 8.13.2 / Gradle 8.13 / Kotlin 2.2.21。**
原因：本次执行环境完全离线（`dl.google.com`、`repo.maven.apache.org`、`services.gradle.org`、
`maven.aliyun.com` 均无法解析/连接），本机 Gradle 缓存只有 AGP 8.13.2、Kotlin Gradle Plugin
2.2.21、Gradle 8.13。AGP 9、Gradle 9、Kotlin 2.5.0 的构件都不在本地，无法下载、编译和验证；
在无法验证的情况下改版本号会直接让构建不可用，因此保留可构建的 6.0.0 配置。

已完成的前置兼容改动（在 AGP 8.13.2 / Kotlin 2.2.21 上验证通过）：

- `app/build.gradle.kts`：`android { kotlinOptions { ... } }` → `kotlin { compilerOptions { ... } }`
  （Kotlin 2.x 新 DSL，也是 AGP 9 内置 Kotlin 的写法）。
- `namespace` / `compileSdk` / `targetSdk` / `buildFeatures.buildConfig` / `packaging` 均已符合 AGP 9 要求。
- `android.nonTransitiveRClass=true` 已开启；未使用 kapt/KSP/Compose/其他 Kotlin 编译器插件，
  无内置 Kotlin 迁移的额外阻塞项。

## 联网后的迁移步骤

1. **Gradle Wrapper → 9.1.0 或更高稳定版**
   - AGP 9.0 最低要求 Gradle 9.1.0；同时更新 `gradle/wrapper/gradle-wrapper.properties` 的
     `distributionUrl` 与 `distributionSha256Sum`。
   - `./gradlew wrapper --gradle-version 9.1.0 --distribution-type bin` 生成校验和。
2. **AGP → 9.0.x 稳定版**
   - 根 `build.gradle.kts`：`com.android.application` 版本改为 9.x。
   - **移除** `id("org.jetbrains.kotlin.android")`（AGP 9 内置 Kotlin，默认开启）。
   - 在根 `plugins` 或 `buildscript` 中声明 `org.jetbrains.kotlin:kotlin-gradle-plugin` 版本以锁定 KGP
     （AGP 9.0 默认自带 2.2.10，可对齐到所需版本；Kotlin 2.5.0 已于 2026-12-02 发布，
     但需确认与所装 AGP 9.x 的兼容矩阵，AGP 9.5 的默认 KGP 才到 2.4.x 线）。
3. **Kotlin 2.5.0**
   - `app/build.gradle.kts` 中 `kotlin-stdlib` 与 KGP 版本对齐到 2.5.0（或 AGP 9 内置版本），
     保留现有 `kotlin { compilerOptions { ... } }` 配置。
   - 检查 Robolectric 4.14.1 / ASM / 测试 JVM 对 Kotlin 2.5 class 文件的支持；必要时升级测试依赖。
4. **验收**
   - `./gradlew clean lintDebug test assembleRelease`
   - 确认 lint 0 问题、debug/release 测试 279 通过、三包产物、JNI 35、16 KB 对齐与 debug 签名不变。
   - 若 AGP 9 新 DSL 对 `splits`/`packaging` 有变更，按编译错误逐项调整并记录到本文件。
