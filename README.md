# Livesub（实时字幕翻译）

一个很小的安卓 App：捕获手机里正在播放的视频/直播声音，实时发给同声传译模型，把译文显示成浮在屏幕上的字幕。源语言自动识别，默认翻译成简体中文。

翻译方式分两条路线：

### 📱 本地（不用 Key，新装默认）

识别和翻译都在手机上：不用注册、不用 Key、不花钱，模型下载一次以后断网也能用，声音不会发到任何服务器。

- 识别：**SenseVoice Small**（经 sherpa-onnx 运行，伪流式，说话时约每 0.5 秒刷新），支持韩、日、中、英、粤语。
- 翻译：腾讯混元 **Hy-MT3 1.8B** 的直播字幕微调版 **StreamRevise**（Q4_K_M 量化，约 1.1 GB），经 [llama.cpp](https://github.com/ggml-org/llama.cpp) 在 CPU 上运行。「正在说」的半句用 StreamRevise 的流式提示反复翻译（参考上一版译文，尽量沿用已显示的开头；只翻最新的一版），一句说完后用普通提示整句重新翻译，原文和译文成对显示在上面。正式译文优先。骁龙 8 Elite 实测：加载约 1.4 秒，整句翻译约 0.3 秒，占内存约 0.7 GB。
- 两个模型合计约 1.3 GB，在首页一个按钮下载；huggingface.co 连不上时自动改用国内镜像 hf-mirror.com。断了自动接着下，下完核对 SHA-256。
- 单次翻译有时限（正式 15 秒、临时 6 秒），超时就中止，不卡住后面的句子；最近几次临时译文的中位用时超过 2.5 秒时，说明手机算不过来，自动停掉临时译文，只出正式译文。

### ☁️ 云端 AI（要自己的 API Key，Gemini 和阿里各自保存）

- **Google Gemini**：Live Translate（`gemini-3.5-live-translate-preview`），70 多种语言。「视频语言」只作为原文识别的语言提示，翻译的源语言总是自动识别。
- **通义千问（国内可用）**：不经过 Google，中国大陆可以直接用。通义千问同传（`qwen3.8-livetranslate-flash-realtime`，也可选 `qwen3.5`）给出成对的原文和译文；地域可选中国大陆（北京）或国际（新加坡），Key 要和地域对应。「正在说」一行由手机上的本地模型识别（经 [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) 运行），不联网、几乎没有延迟，也少了一路上传。可选三个模型：**SenseVoice Small**（阿里开源，中日韩英粤，约 230 MB，推荐）整段识别，配合语音检测（Silero VAD）做伪流式，说话时约每 0.5 秒刷新一次，韩语实测比 Nemotron 准得多、抗背景音；**Nemotron 3.5 ASR Streaming 0.6B**（NVIDIA，26 种语言，约 650 MB）真流式逐字出。另有 **Qwen3-ASR 0.6B**（阿里开源，约 940 MB）供对比：同样伪流式，放歌时不容易乱认，但慢十倍以上。模型在「翻译服务与 Key」里从 huggingface.co 下载：断了自动接着下，下完核对 SHA-256。只支持 64 位 ARM 手机。
- **Gemini + 通义千问**：同时连两家。最下面蓝色的「正在说」和临时译文来自 Gemini Live Translate，大约每秒更新一次，几乎跟着说话走；通义千问同传一句说完后给出更准的原文和译文，成对显示在上面，对应的蓝字随即去掉（按字数大致对齐；Gemini 的一段跨在两句之间时按句末或按比例切开，避免已经正式显示的半句在蓝字里重复）。需要两个 Key。Gemini 接口只能回传语音（App 不播放），下载流量较大。

通义千问那一路超过 90 秒没收到服务器消息、当下又正好安静时（例如视频暂停），会趁安静主动换一条新连接，免得开始说话时连接已经“假死”。断线或换连接时，录到的声音会先存着（最多约 4–5 秒），连上后补发。网络慢时按网速逐块发送，连接里最多排约 2 秒的声音，宁可丢掉一点旧声音，也不让字幕越拖越晚；连续 10 秒追不上就换一条新连接。

用阿里的两种方式时，声音先在手机上压缩成 Opus（约 24 kbps）再上传，流量约为原始声音的十分之一，跨境线路慢时也传得动。服务器不接受时自动改回原始 PCM。

## 运行日志

「权限与帮助」里还可以打开「保存测试录音」（默认关闭）：每次开始翻译时把前 5 分钟送去识别的声音存成 WAV（约 10 MB，只留最近 2 段），可以导出，用真实直播声音对比不同识别模型。

设置页「权限与帮助」里可以打开「保存运行日志」（默认打开）。每次开始翻译新建一个日志文件，只保留最近 10 个，不含 API Key。
「导出最近一次日志」会把文件复制到手机的 下载/Livesub 文件夹并弹出分享菜单。日志记录连接过程和断线原因、原文和译文片段、服务器的提示和报错、每 10 秒的声音电平。

## 下载

每次推送到 `main`，GitHub Actions 会自动编译，并在 **Releases** 里发布一个新的 `Livesub-编号.apk`。用手机打开本仓库的 Releases 页面，点最新的 APK 下载安装即可。新版本可以直接覆盖安装。

签名密钥不在仓库里：构建时从仓库的 Actions Secrets（`KEYSTORE_BASE64`、`KEYSTORE_PASSWORD`）读取。密钥备份由作者自己保管，丢了以后发的新版本就不能覆盖安装旧版本。

## 使用

1. 用「本地」：在首页点「下载」，等模型下完（约 1.3 GB，建议连 Wi-Fi）即可，跳过第 2 步。
   用「云端 AI」：申请 API Key：Gemini 在 [Google AI Studio](https://aistudio.google.com/apikey)；通义千问在 [阿里云百炼](https://bailian.console.aliyun.com/)（北京）或 [Model Studio 国际站](https://modelstudio.console.alibabacloud.com/)（新加坡）。
2. 在首页选云端服务，到「翻译服务与 Key」里粘贴 Key。在首页和「字幕外观」里选目标语言、字号、背景（可完全透明）和文字颜色。
3. 点「开始翻译」，依次允许：悬浮窗、录音、通知、录屏（「共享整个屏幕」或「共享一个应用」都可以；只共享一个应用时，换别的 App 可能要重新开始）。
4. 切到视频 App 播放。拖动字幕条可移动位置，拖动右下角 ◢ 可调整大小，点 ✕ 或通知栏「停止」结束。

小米/红米手机：在「应用设置 → 省电策略」里选「无限制」，否则后台可能被系统杀掉。

## 限制

- 需要 Android 10 及以上。
- 本地识别和翻译会多耗电、让手机变热，长时间使用建议插电；本地翻译每 30 秒在日志里记一次正式/临时译文的次数和中位用时。只支持 64 位 ARM 手机。本地识别日志里每 10 秒记一次识别占用（10 秒声音用了几秒算完），算不过来时会丢掉旧声音并记下来。
- 有版权保护（DRM）的视频，以及主动禁止录音的 App，抓不到声音。
- 用云端 AI 时，视频声音会实时发送给所选服务（Google 或阿里云）；API Key 明文保存在手机本地。
- 流量较大：上传音频约 40 KB/秒（阿里的两种方式压缩后约 4 KB/秒）；用 Gemini 时服务器还会回传译文语音（App 不播放，但接口目前只能这样设置）约 60 KB/秒，合计每小时大约几百 MB，建议连 Wi-Fi 使用。
- Gemini Live Translate 目前是预览版，接口和额度可能变化。翻译设置只有目标语言一项，不能加提示词或指定风格；只用 Gemini 时，App 会把单独成段的语气词（“嗯”“那个，”）去掉。
- 项目开通了预付费计费时，余额用完所有 Key 都会停用（App 会提示）；想用免费额度，请用没有绑定计费的项目的 Key。

## 代码结构

| 文件 | 作用 |
| --- | --- |
| `MainActivity.kt` | 设置界面、申请权限、发起录屏授权 |
| `CaptureService.kt` | 前台服务：捕获系统声音，降采样到 16 kHz，送给所选翻译服务 |
| `Translator.kt` | 翻译服务的共同接口 |
| `GeminiLiveClient.kt` | Gemini 同传连接、断线重连、约 9 分钟自动换连接（带会话续接，保留上下文）、错误提示 |
| `QwenLiveClient.kt` | 通义千问同传连接、断线重连、错误提示（两种混合模式都用） |
| `HybridClient.kt` | 通义千问 + 本地原文：同传出正式译文，本地模型出蓝字 |
| `LiveTranslator.kt` | 临时译文：对「正在说」的半句话反复做文字翻译 |
| `LocalAsrClient.kt` | 本地原文：在手机上用 Nemotron 流式识别 |
| `SenseVoiceAsrClient.kt` | 本地原文：SenseVoice 或 Qwen3-ASR + 语音检测做伪流式识别 |
| `KoreanText.kt` | 修正 SenseVoice 韩语输出里多出来的空格；去掉混进来的日文假名和汉字；过滤唱歌、背景声被误认出来的零碎文字 |
| `AutoGain.kt` | 本地识别前把过小的声音放大 |
| `WavRecorder.kt` | 测试录音：把前 5 分钟的声音存成 WAV |
| `LocalAsrModel.kt` | 本地模型（识别：SenseVoice、Nemotron、Qwen3-ASR；翻译：Hy-MT3 StreamRevise）的文件清单和下载（断点续传、国内镜像） |
| `LocalClient.kt` | 全本地：SenseVoice 识别 + 本地翻译，接到字幕上 |
| `LocalTranslator.kt` | 本地翻译：正式译文排队优先、临时译文只翻最新、超时中止、慢手机自动停用临时译文、提示词 |
| `LlamaNative.kt`、`cpp/llama_jni.cpp` | llama.cpp 的 JNI 接口：加载模型、复用上一次的提示缓存、可中止的贪心生成 |
| `com/k2fsa/sherpa/onnx/` | sherpa-onnx 1.13.3 的 Kotlin 接口（原样拷贝） |
| `assets/silero_vad.onnx` | Silero 语音检测模型（约 630 KB） |
| `AudioBacklog.kt` | 断线期间暂存音频，按网速逐块发送并控制延迟 |
| `AliAudio.kt` | 阿里两种连接共用的上传：Opus / PCM 自动选择、小发送缓冲、测量服务器落后多少 |
| `OpusEncoder.kt` | 用手机自带的编码器把声音压成 Opus |
| `OggOpus.kt` | 把 Opus 数据包封装成 Ogg 流 |
| `TlsCheck.kt` | 加密连接被拦截（证书不被信任）时给出说明，并在日志里记下证书签发者 |
| `LogStore.kt` | 运行日志（后台写入、隐去 API Key、只留最近 10 个） |
| `SubtitleOverlay.kt` | 悬浮字幕条 |
| `LineBuffer.kt` | 把逐字返回的文字拼成“上一句 + 当前句”；一句结束后等下一句开始再换行 |
| `GeminiHybridClient.kt` | 混合模式：Gemini 出蓝字、通义千问出正式译文；蓝字和正式原文按字数对齐 |
| `LiveTail.kt` | 算出「正在说」里还没被正式译文覆盖的部分 |

## 第三方组件

- [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) 1.13.3（Apache-2.0）：`app/src/main/jniLibs/arm64-v8a/libsherpa-onnx-jni.so` 和 Kotlin 接口。库文件取自 [EyeOpener-Translator](https://github.com/zt-Fang/EyeOpener-Translator)（Apache-2.0）仓库中同版本的官方 Android 构建。
- [llama.cpp](https://github.com/ggml-org/llama.cpp) b13019（MIT）：构建时由 CMake 从 GitHub 取源码编译（`app/src/main/cpp/CMakeLists.txt`），按手机 CPU 自动选用对应指令集的版本。
- 翻译模型 [Hy-MT3 1.8B](https://huggingface.co/tencent)（腾讯混元，按其模型许可使用）的直播字幕微调版 [StreamRevise GGUF](https://huggingface.co/febilly/Hy-MT3-1.8B-StreamRevise-GGUF)。不随 App 分发，由用户在 App 内下载。
- [ONNX Runtime](https://github.com/microsoft/onnxruntime)（MIT）：`libonnxruntime.so`。
- [Silero VAD](https://github.com/snakers4/silero-vad)（MIT）：`app/src/main/assets/silero_vad.onnx`，取自 EyeOpener-Translator 仓库。
- 识别模型 [SenseVoice Small](https://github.com/FunAudioLLM/SenseVoice)（FunASR 模型许可），使用 sherpa-onnx 作者导出的 [int8 版本](https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17)。不随 App 分发，由用户在 App 内下载。
- 识别模型 [Qwen3-ASR 0.6B](https://github.com/QwenLM/Qwen3-ASR)（Apache-2.0），使用 sherpa-onnx 作者导出的 [int8 版本](https://huggingface.co/csukuangfj2/sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25)。不随 App 分发，由用户在 App 内下载。
- 识别模型 [NVIDIA Nemotron 3.5 ASR Streaming 0.6B](https://huggingface.co/nvidia/nemotron-3.5-asr-streaming-0.6b)（OpenMDW-1.1），使用 sherpa-onnx 作者导出的 [int8 版本](https://huggingface.co/csukuangfj2/sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-320ms-int8-2026-06-11)。不随 App 分发，由用户在 App 内下载。

## 许可

Livesub 自己的代码按 [GNU GPL v3](LICENSE)（GPL-3.0-only）发布：可以自由使用、修改和再分发，但分发修改后的版本时必须同样以 GPL-3.0 公开源码。上面列出的第三方组件和模型各自沿用原来的许可。
