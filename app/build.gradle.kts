plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// GitHub Actions 每次构建自动递增版本号，可以直接覆盖安装
val buildNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1

android {
    namespace = "app.livesub"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.livesub"
        minSdk = 29          // Android 10：系统声音捕获（AudioPlaybackCapture）的最低版本
        targetSdk = 34
        versionCode = buildNumber
        versionName = "1.0.$buildNumber"
    }

    // 正式签名：密钥不放在仓库里。GitHub Actions 从加密的 Secrets 解出 keystore，
    // 通过环境变量传进来；本地没有这些变量时，release 版不签名（只用于检查能否编译）。
    val releaseStore = System.getenv("LIVESUB_KEYSTORE")
    val releasePassword = System.getenv("LIVESUB_KEYSTORE_PASSWORD")
    val hasReleaseKey = !releaseStore.isNullOrBlank() && !releasePassword.isNullOrBlank()

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = file(releaseStore!!)
                storePassword = releasePassword
                keyAlias = "livesub"
                keyPassword = releasePassword
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            if (hasReleaseKey) signingConfig = signingConfigs.getByName("release")
        }
    }

    // release 构建默认会跑 lint 并在警告上失败；这个小项目不需要
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
