# Livesub · 实时字幕翻译

一个很小的安卓 App：捕获手机里正在播放的视频、直播的声音，实时翻译，把译文显示成浮在屏幕上的字幕。
不用改视频 App，任何能放出声音的 App（直播、短视频、网课、视频通话回放……）都可以用。

> An Android app that captures the audio playing on your phone and shows live translated subtitles in a floating overlay.
> Runs fully on-device (SenseVoice + Hy-MT3 via llama.cpp), or with Google Gemini / Alibaba Qwen live translation using your own API key.

- **两条路线**：📱 本地（不用 Key、不花钱、可断网）和 ☁️ 云端 AI（更准，用自己的 API Key）。
- **原文 + 译文成对显示**，正在说的半句先用蓝字显示，说完后换成整句正式译文。
- **目标语言**：简体中文、繁體中文、English、Dansk；视频语言自动识别（也可指定韩、日、英、中）。
- **字幕外观可调**：字号、背景（可完全透明）、文字颜色、是否显示原文；翻译中修改立即生效。字幕条可拖动、可调大小，每块屏幕（旋转、折叠屏）各记一份位置。
- **中英双语界面**：手机语言是中文时显示中文，其他语言显示英文（日志只写中文）。
- **0 依赖的小 App**：平台原生界面，只用 OkHttp 一个库；APK 约 20 MB（大部分是语音识别和翻译引擎）。

## 下载安装

到本仓库的 [Releases](../../releases/latest) 下载最新正式版的 `Livesub-版本号.apk`，在手机上打开安装即可。标着“测试版”的 `build-编号` 是每次改动自动打的包，功能可能还没在真机上验证。新版本可以直接覆盖安装，设置和已下载的模型都会保留。

要求：Android 10 及以上；本地识别和本地翻译只支持 64 位 ARM 手机（近几年的手机基本都是）。

## 翻译方式

| 方式 | 要什么 | 特点 |
| --- | --- | --- |
| 📱 **本地**（默认） | 下载一次模型（约 1.3 GB） | 识别和翻译都在手机上；不联网、不花钱，声音不离开手机。支持韩、日、中、英、粤语 |
| ☁️ **Gemini** | Google AI Studio 的 Key | 延迟最低，70 多种语言；需要能访问 Google |
| ☁️ **Gemini + 通义千问** | 两个 Key | 蓝字跟着说话走（Gemini），整句译文更准（通义千问） |
| ☁️ **通义千问**（国内可用） | 阿里云百炼的 Key + 一个本地识别模型 | 不经过 Google，中国大陆可直接用 |

### 📱 本地

- **识别**：[SenseVoice Small](https://github.com/FunAudioLLM/SenseVoice)，经 [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) 运行。它只能整段识别，所以配合语音检测（Silero VAD）做“伪流式”：说话时约每 0.5 秒把这一段重新识别一次；停顿 0.8 秒算一段说完；一段超过 12 秒就在最近 3 秒里最安静的地方切开。
- **翻译**：腾讯混元 Hy-MT3 1.8B 的直播字幕微调版 [StreamRevise](https://huggingface.co/febilly/Hy-MT3-1.8B-StreamRevise-GGUF)（Q4_K_M，约 1.1 GB），经 [llama.cpp](https://github.com/ggml-org/llama.cpp) 在 CPU 上运行。
  - 正在说的半句用流式提示反复翻译，参考上一版译文、尽量沿用已显示的开头，字幕不乱跳；原文开头被识别改掉时不再沿用旧译文。
  - 一段说完后整句重新翻译，原文和译文成对显示。正式译文优先：这时还在算的临时译文会立刻中止。
  - 单次翻译有时限（正式 15 秒、临时 6 秒）；手机算不过来时自动停掉临时译文，只出正式译文；正式译文最多积压 3 句，不让字幕越拖越晚。
  - 骁龙 8 Elite 实测：加载约 1.4 秒，整句翻译约 0.3 秒，占内存约 0.7 GB。
- **下载**：在首页一键下载两个模型。huggingface.co 连不上时自动改用国内镜像 hf-mirror.com；断了接着下，下完核对 SHA-256。

### ☁️ 云端 AI

- **Gemini**：[Live Translate](https://ai.google.dev/)（`gemini-3.5-live-translate-preview`）。约 9 分钟自动换一条连接，并带上会话续接，保留上下文。「视频语言」只作为识别提示，翻译的源语言总是自动识别。
- **通义千问**：通义千问同传（`qwen3.8-livetranslate-flash-realtime`，也可选 `qwen3.5`），地域可选中国大陆（北京）或国际（新加坡），Key 要和地域对应。蓝字由手机上的本地模型识别，不联网、几乎没有延迟。可选模型：
  - **SenseVoice Small**（约 230 MB，推荐）：伪流式，韩语准、抗背景音。
  - **Nemotron 3.5 ASR Streaming 0.6B**（约 650 MB）：真流式逐字出，26 种语言。
  - **Qwen3-ASR 0.6B**（约 940 MB）：放歌时不容易乱认，但慢十倍以上，供对比。
- **Gemini + 通义千问**：同时连两家。Gemini 出蓝字和临时译文（约每秒更新）；通义千问一句说完后给出更准的原文和译文，显示在上面，对应的蓝字按字数对齐后去掉（中文、日文按字切，韩文、英文按词切）。
- 选「繁體中文」时，通义千问的正式译文（接口只能出简体）在手机上转成繁体。

**网络不好时**：断线或换连接时录到的声音先存着（最多约 4–5 秒），连上后补发；网络慢时按网速逐块发送，连接里最多排约 2 秒的声音，宁可丢一点旧声音也不让字幕越拖越晚，连续 10 秒追不上就换连接。阿里的连接很久没消息、当下又正好安静时（比如视频暂停）会提前换一条，免得开始说话时连接已经“假死”。用阿里时声音先压成 Opus（约 24 kbps）再上传，流量约为原始声音的十分之一。

## 使用

1. **本地**：在首页点「下载」，等模型下完（约 1.3 GB，建议连 Wi-Fi）。
   **云端**：申请 API Key —— Gemini 在 [Google AI Studio](https://aistudio.google.com/apikey)；通义千问在 [阿里云百炼](https://bailian.console.aliyun.com/)（北京）或 [Model Studio 国际站](https://modelstudio.console.alibabacloud.com/)（新加坡），然后在「翻译服务与 Key」里粘贴。
2. 在首页选目标语言和视频语言，在「字幕外观」里调字号、背景和颜色。
3. 点「开始翻译」，依次允许：悬浮窗、录音、通知、录屏（「共享整个屏幕」或「共享一个应用」都可以；只共享一个应用时，换别的 App 可能要重新开始）。
4. 切到视频 App 播放。拖动字幕条移动位置，拖右下角 ◢ 调大小，点 ✕ 或通知栏「停止」结束。

**小米 / 红米**：在「应用设置 → 省电策略」里选「无限制」，否则后台可能被系统杀掉；悬浮窗权限在「应用设置 → 权限管理 → 其他权限 → 显示悬浮窗」。

## 隐私与流量

- **本地**：声音和文字都不离开手机。
- **云端**：视频声音会实时发送给所选服务（Google 或阿里云）。API Key 保存在手机本地（App 数据不参与系统备份），不会写进日志。
- **流量**：上传约 40 KB/秒（阿里压缩后约 4 KB/秒）；用 Gemini 时服务器还会回传译文语音（App 不播放，但接口目前只能这样设置）约 60 KB/秒，每小时合计几百 MB，建议连 Wi-Fi。

## 运行日志与测试录音

都在「权限与帮助」里：

- **保存运行日志**（默认打开）：每次开始翻译新建一个日志，只留最近 10 个、每个最多 8 MB。记录连接和断线原因、原文和译文片段、服务器报错、识别和翻译的耗时统计。「导出最近一次日志」会复制到 下载/Livesub 并弹出分享菜单。遇到问题时附上日志最容易定位。
- **保存测试录音**（默认关闭）：把每次前 5 分钟送去识别的声音存成 WAV（约 10 MB，只留最近 2 段），用来拿真实直播声音对比不同模型。

## 限制

- 有版权保护（DRM）的视频，以及主动禁止录音的 App，抓不到声音。
- 本地识别和翻译会多耗电、让手机变热，长时间使用建议插电。
- Gemini Live Translate 目前是预览版，接口和额度可能变化；翻译设置只有目标语言，不能加提示词。只用 Gemini 时，单独成段的语气词（“嗯”“那个，”）不显示。
- Google 项目开通了预付费计费时，余额用完该项目的 Key 都会停用（App 会提示）；想用免费额度，请用没有绑定计费的项目的 Key。

## 开发

需要 JDK 17、Android SDK（compileSdk 35）、NDK 28.2 和 Gradle 8.9 以上。

```sh
gradle assembleDebug          # 编译（第一次会从 GitHub 取 llama.cpp 源码并编译，要几分钟）
gradle testDebugUnitTest      # 单元测试（不需要手机）
```

- 已经有 llama.cpp 源码时，设环境变量 `LLAMA_CPP_DIR` 指向它，免得每次下载。
- 设了 `LIVESUB_CCACHE=1` 且装了 ccache 时，用 ccache 缓存编译结果（GitHub Actions 就是这样做的，llama.cpp 没变时构建快很多）。
- **界面文字**：英文在 `res/values/strings.xml`，中文在 `res/values-zh/strings.xml`，改一处记得两边都改。不持有 Context 的类用 `tr(R.string.x)` 取文字（`App.kt`）。
- targetSdk 35：安卓 15 起界面画到系统栏下面，`MainActivity.avoidSystemBars` 留出系统栏和输入法的位置。
- **发布**：每次推送到 `main`，GitHub Actions 编译签名版 APK，发布为测试版 `build-编号`（预发布）。发正式版：先写好 `release-notes/版本号.md`，再在 Actions 里手动运行「Build APK」并填版本号（如 `1.0.0`），会发布为 `v版本号` 并标为最新版。versionCode 每次构建递增，各版本之间都能直接覆盖安装。签名密钥不在仓库里，构建时从 Actions Secrets（`KEYSTORE_BASE64`、`KEYSTORE_PASSWORD`）读取；没有这两项时只能编译不签名的版本。

### 代码结构

全部代码在 `app/src/main/java/app/livesub/`：

| 文件 | 作用 |
| --- | --- |
| **界面与服务** | |
| `MainActivity.kt` | 设置界面（首页、翻译服务与 Key、字幕外观、权限与帮助）、申请权限、发起录屏授权、模型下载进度 |
| `CaptureService.kt` | 前台服务：捕获系统声音、降采样到 16 kHz、交给所选翻译方式；把回调转到主线程拼成字幕 |
| `SubtitleOverlay.kt` | 悬浮字幕条：拖动、缩放、按屏幕记住位置、状态圆点、几秒不碰就变淡 |
| `LineBuffer.kt` | 把逐字返回的文字拼成“上一句 + 当前句”，一句结束后等下一句开始再换行 |
| `Prefs.kt` | 所有设置 |
| `LogStore.kt` | 运行日志：后台写入、隐去 API Key、只留最近 10 个 |
| **翻译方式**（都实现 `Translator.kt` 的接口） | |
| `LocalClient.kt` | 📱 本地：SenseVoice 识别 + 本地翻译 |
| `GeminiLiveClient.kt` | Gemini 同传：连接、重连、约 9 分钟换连接（带会话续接）、错误提示 |
| `QwenLiveClient.kt` | 通义千问同传：连接、重连、安静时换连接、错误提示 |
| `HybridClient.kt` | 通义千问 + 本地识别出蓝字 + `LiveTranslator.kt` 出临时译文 |
| `GeminiHybridClient.kt` | Gemini 出蓝字、通义千问出正式译文；`GeminiLiveLine` 负责两路对齐 |
| `LiveTail.kt` | 算出「正在说」里还没被正式译文覆盖的部分（按词或按字） |
| **本地识别与翻译** | |
| `SenseVoiceAsrClient.kt` | SenseVoice / Qwen3-ASR + 语音检测做伪流式识别 |
| `LocalAsrClient.kt` | Nemotron 真流式识别 |
| `LocalAsrModel.kt` | 本地模型清单与下载（断点续传、国内镜像、SHA-256）；`AsrModelGate` 保证同一时间只加载一份识别模型 |
| `LocalTranslator.kt` | 本地翻译：正式译文优先、临时译文只翻最新、超时与中止、慢手机自动降级、提示词 |
| `LlamaNative.kt`、`cpp/llama_jni.cpp` | llama.cpp 的 JNI 接口：加载、复用上一次的提示缓存、可中止的生成 |
| `KoreanText.kt` | 修正 SenseVoice 韩语多出的空格，去掉混进来的假名和汉字，过滤背景声误认的零碎文字 |
| `AutoGain.kt` | 本地识别前把过小的声音放大 |
| **声音上传** | |
| `AudioBacklog.kt` | 断线时暂存声音；`AudioUplink` 按网速发送、发现上行卡住就换连接（两种云端连接共用） |
| `AliAudio.kt`、`OpusEncoder.kt`、`OggOpus.kt` | 阿里连接用的 Opus 压缩与 Ogg 封装，不行时自动改回 PCM |
| `IdleRefresh.kt` | 判断什么时候该趁安静换一条新连接 |
| `TlsCheck.kt` | 加密连接被拦截（证书不被信任）时给出说明 |
| `WavRecorder.kt` | 测试录音 |
| `Filler.kt` | 识别只有语气词的一段译文 |
| `com/k2fsa/sherpa/onnx/` | sherpa-onnx 1.13.3 的 Kotlin 接口（原样拷贝） |

单元测试在 `app/src/test/`，覆盖字幕对齐（中日韩英）、本地翻译的排队与中止、韩文清理。

## 第三方组件

- [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) 1.13.3（Apache-2.0）：`libsherpa-onnx-jni.so` 和 Kotlin 接口。库文件取自 [EyeOpener-Translator](https://github.com/zt-Fang/EyeOpener-Translator)（Apache-2.0）仓库中同版本的官方 Android 构建。
- [ONNX Runtime](https://github.com/microsoft/onnxruntime)（MIT）：`libonnxruntime.so`。
- [Silero VAD](https://github.com/snakers4/silero-vad)（MIT）：`assets/silero_vad.onnx`，取自 EyeOpener-Translator 仓库。
- [llama.cpp](https://github.com/ggml-org/llama.cpp) b13019（MIT）：构建时从 GitHub 取源码编译，运行时按手机 CPU 选用对应指令集的版本。
- [OkHttp](https://square.github.io/okhttp/) 4.12（Apache-2.0）。

以下模型不随 App 分发，由用户在 App 内下载，各自沿用原来的许可：

- 翻译：[Hy-MT3 1.8B](https://huggingface.co/tencent)（腾讯混元）的直播字幕微调版 [StreamRevise GGUF](https://huggingface.co/febilly/Hy-MT3-1.8B-StreamRevise-GGUF)。
- 识别：[SenseVoice Small](https://github.com/FunAudioLLM/SenseVoice)（FunASR 模型许可）、[Qwen3-ASR 0.6B](https://github.com/QwenLM/Qwen3-ASR)（Apache-2.0）、[NVIDIA Nemotron 3.5 ASR Streaming 0.6B](https://huggingface.co/nvidia/nemotron-3.5-asr-streaming-0.6b)（OpenMDW-1.1），均使用 sherpa-onnx 作者导出的 int8 版本（[SenseVoice](https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17)、[Qwen3-ASR](https://huggingface.co/csukuangfj2/sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25)、[Nemotron](https://huggingface.co/csukuangfj2/sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-320ms-int8-2026-06-11)）。

## 许可

Livesub 自己的代码按 [GNU GPL v3](LICENSE)（GPL-3.0-only）发布：可以自由使用、修改和再分发，但分发修改后的版本时必须同样以 GPL-3.0 公开源码。第三方组件和模型各自沿用原来的许可。
