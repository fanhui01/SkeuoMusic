plugins {
    // AGP 8.13 是最后一个 8.x 稳定线：支持 compileSdk 36，同时保持
    // Gradle 8.x / 现有 DSL 不变，升级风险远低于 AGP 9。
    id("com.android.application") version "8.13.2" apply false
    id("org.jetbrains.kotlin.android") version "2.2.21" apply false
}
