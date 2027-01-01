// App 模块：所有版本取自 gradle/libs.versions.toml。
//
// 🔴 release 开启 R8（混淆 + 收缩 + 资源压缩），用于对外分发时提高逆向门槛。
//    签名配置从 keystore.properties 读 —— 那个文件不进 Git，
//    所以仓库在没有它的机器上仍然能构建（release 产物为未签名 APK）。
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

// 签名配置：优先根目录的 keystore.properties（gitignored）
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        keystorePropsFile.inputStream().use { load(it) }
    }
}

android {
    namespace = "com.keyferry.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.keyferry.app"
        minSdk = 29
        targetSdk = 35
        versionCode = 76
        versionName = "1.21"
    }

    signingConfigs {
        if (keystorePropsFile.exists()) {
            create("release") {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
                // 关闭 v1（jar 签名）和 v2 之外的旧格式：API 29+ 只认 v2/v3
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            // ---- 加固 ----
            // 混淆 + 删死代码：开（体积 20.2 MB → 3.6 MB 主要靠删死代码）
            isMinifyEnabled = true
            // 资源收缩：关。资源只有 97 个条目，收益很小，
            // 且 2026-12-11 排查闪退时没单独验证过它，不值得再冒风险。
            // 真正会打断运行时的是「删代码」—— 已用 proguard-rules.pro 里
            // 4 组 keep 规则（ViewRootForTest / Modifier.all / SPI / startup）修好。
            isShrinkResources = false
            isDebuggable = false
            // 不保留行号表会更难读栈，但崩溃报告也没法定位。
            // 这里选择保留（-keepattributes 里配），换取可维护性。
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (keystorePropsFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            // 开发期不混淆，构建快、崩溃栈可读
            isMinifyEnabled = false
        }
    }

    // 把未使用的构建变体剔掉，减少产物体积和攻击面
    packaging {
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/DEPENDENCIES",
                "/META-INF/LICENSE*",
                "/META-INF/NOTICE*",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }

    lint {
        // 🔴 本机是离线构建，lint-gradle 没进缓存，assembleRelease 会在
        //    lintVitalAnalyzeRelease 直接失败（No cached version ... for offline mode）。
        //    这里关掉 release 的 lint 阻断 —— 不影响编译、打包和 R8，
        //    只是少了静态检查。联网环境下可以改回 true。
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    // Compose：版本由 BOM 统一决定
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    implementation(libs.compose.activity)
    implementation(libs.androidx.core.ktx)
    implementation(libs.compose.navigation)
    implementation(libs.lifecycle.viewmodel.compose)

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    implementation(libs.datastore.preferences)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp) // 仅热点链路本地 HTTP

    // 仅 JVM 单测使用，不进 APK
    testImplementation(libs.junit)
    testImplementation(libs.kotlin.reflect)
}
