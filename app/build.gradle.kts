plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// GitHub Actions 每次构建自动递增版本号（versionCode），可以直接覆盖安装。
// 正式版由打包流程传入 LIVESUB_VERSION（例如 1.0.0）；平时推送的测试版叫 dev.编号
val buildNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
val releaseVersion = System.getenv("LIVESUB_VERSION")?.takeIf { it.isNotBlank() }

android {
    namespace = "app.livesub"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.livesub"
        minSdk = 29          // Android 10：系统声音捕获（AudioPlaybackCapture）的最低版本
        targetSdk = 35
        versionCode = buildNumber
        versionName = releaseVersion ?: "dev.$buildNumber"

        // 本地识别（sherpa-onnx）和本地翻译（llama.cpp）都只有 64 位 ARM 版本
        ndk { abiFilters += "arm64-v8a" }

        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DCMAKE_BUILD_TYPE=Release",
                    "-DBUILD_SHARED_LIBS=ON",
                    "-DLLAMA_BUILD_COMMON=OFF",
                    "-DLLAMA_BUILD_TESTS=OFF",
                    "-DLLAMA_BUILD_EXAMPLES=OFF",
                    "-DLLAMA_BUILD_TOOLS=OFF",
                    "-DLLAMA_BUILD_SERVER=OFF",
                    "-DLLAMA_CURL=OFF",
                    "-DLLAMA_OPENSSL=OFF",
                    // 为不同代的 ARM 处理器各编一个计算库，运行时挑手机支持的最快的那个
                    "-DGGML_NATIVE=OFF",
                    "-DGGML_BACKEND_DL=ON",
                    "-DGGML_CPU_ALL_VARIANTS=ON",
                    "-DGGML_LLAMAFILE=OFF",
                    "-DGGML_CPU_KLEIDIAI=OFF",
                )
                // 本地构建可以指向已经下载好的 llama.cpp 源码，不用每次重新下载
                System.getenv("LLAMA_CPP_DIR")?.let { arguments += "-DFETCHCONTENT_SOURCE_DIR_LLAMA_CPP=$it" }
                // 设了 LIVESUB_CCACHE（GitHub Actions 里）且装了 ccache，就用它缓存编译结果：
                // llama.cpp 没变时不用每次重编（整个编一遍要好几分钟）
                val hasCcache = System.getenv("PATH").orEmpty().split(File.pathSeparator).any { File(it, "ccache").canExecute() }
                if (System.getenv("LIVESUB_CCACHE") != null && hasCcache) {
                    arguments += listOf(
                        "-DCMAKE_C_COMPILER_LAUNCHER=ccache",
                        "-DCMAKE_CXX_COMPILER_LAUNCHER=ccache",
                        "-DGGML_CCACHE=OFF",
                    )
                }
                cppFlags += "-O3"
            }
        }
    }

    ndkVersion = "28.2.13676358"

    externalNativeBuild {
        cmake { path("src/main/cpp/CMakeLists.txt") }
    }

    // 安装时把 .so 解压出来：llama.cpp 要在 nativeLibraryDir 里挑选适合这台手机的计算库
    packaging {
        jniLibs { useLegacyPackaging = true }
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

    // 单元测试（app/src/test）只测不依赖手机的逻辑：用到的安卓接口返回默认值，不报错
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
}
