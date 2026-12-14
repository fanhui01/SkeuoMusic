import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 发布签名从 signing.properties / 环境变量读取，绝不把口令写进构建脚本。
// 找不到密钥时回退 debug 签名，保证 clone 下来就能构建。
val signingProps = Properties().apply {
    val f = rootProject.file("signing.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

fun signingValue(key: String, env: String): String? =
    signingProps.getProperty(key)?.takeIf { it.isNotBlank() } ?: System.getenv(env)

val releaseStorePass = signingValue("storePassword", "SKEUO_STORE_PASSWORD")
val releaseAlias = signingValue("keyAlias", "SKEUO_KEY_ALIAS") ?: "skeuo"
val releaseKeyPass = signingValue("keyPassword", "SKEUO_KEY_PASSWORD") ?: releaseStorePass
val keyFile = rootProject.file("keystore.jks")
val canSignRelease = keyFile.exists() && !releaseStorePass.isNullOrBlank()

android {
    namespace = "com.skeuo.music"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    ndkVersion = "26.1.10909125"

    defaultConfig {
        applicationId = "com.skeuo.music"
        minSdk = 26
        // Google Play 从 2026-08-31 起要求新包/更新 targetSdk ≥ 36。
        targetSdk = 36
        versionCode = 84
        versionName = "6.0.0"
        resourceConfigurations += listOf("zh")
        // AAudio 独占通道走原生，只构建主流两种 ABI
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
        // 按 ABI 拆包：主包只带 arm64-v8a（体积最小，2017 年后的设备基本都是
        // 64 位），universal 包两种 ABI 都带，给老设备兜底
        splits {
            abi {
                isEnable = true
                reset()
                include("arm64-v8a", "armeabi-v7a")
                isUniversalApk = true
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        create("releaseKey") {
            if (canSignRelease) {
                storeFile = keyFile
                storePassword = releaseStorePass
                keyAlias = releaseAlias
                keyPassword = releaseKeyPass
            }
        }
    }

    buildTypes {
        // 排障专用：与正式版并存安装（包名不同），内置日志面板
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            isMinifyEnabled = false
            resValue("string", "app_name", "唱机 调试")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = if (canSignRelease)
                signingConfigs.getByName("releaseKey") else signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        // 发布前必须过 lint：真正的错误会让构建失败，纯格式误报在 lint.xml 里豁免
        checkReleaseBuilds = true
        abortOnError = true
        lintConfig = file("lint.xml")
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all { it.systemProperty("robolectric.offline", "false") }
    }

    packaging {
        // so 参与压缩：这两个库很小，压完能再省十几 KB；安装时由系统解出
        jniLibs.useLegacyPackaging = true
        resources.excludes += setOf(
            "META-INF/*.version",
            "META-INF/version-control-info.textproto",
            "META-INF/*.md",
            "META-INF/LICENSE*",
            "META-INF/NOTICE*",
            "DebugProbesKt.bin",
            // Kotlin 元数据仅反射需要，本项目用不到，剔除可再省约 27KB
            "kotlin/**",
            "**/*.kotlin_builtins",
            "**/*.kotlin_metadata",
            "kotlin-tooling-metadata.json"
        )
    }

}

// Kotlin 2.x 新 DSL：替代已弃用的 android.kotlinOptions，也是 AGP 9 内置 Kotlin 的写法。
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        freeCompilerArgs.addAll(
            "-Xno-param-assertions",
            "-Xno-call-assertions",
            "-Xno-receiver-assertions"
        )
    }
}

dependencies {
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.2.21")
    testImplementation("junit:junit:4.13.2")
    // 仅测试用：在 JVM 上跑冒烟测试，不影响 APK 体积
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core:1.6.1")
}
