# Livesub（实时字幕翻译）

一个很小的安卓 App：捕获手机里正在播放的视频/直播声音，实时发给 Google Gemini Live Translate（`gemini-3.5-live-translate-preview`），把译文显示成浮在屏幕上的字幕。源语言自动识别（韩语、日语、英语等 70 多种），默认翻译成简体中文。

## 两种模式

| | 标准模式 | 快速模式 |
| --- | --- | --- |
| 模型 | `gemini-3.5-live-translate-preview`（同声传译） | `gemini-3.5-transcribe-live`（实时识别）+ `gemini-3.5-flash-lite`（文字翻译） |
| 语言 | 自动识别 | 需要选视频里说的语言 |
| 延迟 | 约 3 秒 | 更快；只显示当前一句，边听边翻、边纠正（带上一版译文，尽量少改动） |
| 流量 | 较大（服务器会回传译音） | 小（只有文字） |
| 免费额度 | 有 | 都有；翻译请求较频繁，碰到限速会自动放慢刷新 |
| 模型繁忙时 | — | 文字翻译自动换用 `gemini-3.1-flash-lite`、`gemini-2.5-flash-lite`，5 分钟后试回主模型 |

## 运行日志

设置页「权限与帮助」里可以打开「保存运行日志」（默认打开）。每次开始翻译新建一个日志文件，只保留最近 10 个，不含 API Key。
「导出最近一次日志」会把文件复制到手机的 下载/Livesub 文件夹并弹出分享菜单。日志记录连接过程、识别结果、每次翻译的模型/耗时/报错、每 10 秒的声音电平。

## 下载

每次推送到 `main`，GitHub Actions 会自动编译，并在 **Releases** 里发布一个新的 `LiveSub-编号.apk`。用手机打开本仓库的 Releases 页面，点最新的 APK 下载安装即可。新版本可以直接覆盖安装。

## 使用

1. 在 [Google AI Studio](https://aistudio.google.com/apikey) 申请 Gemini API Key。
2. 打开 App，粘贴 Key，选目标语言和字号。
3. 点「开始翻译」，依次允许：悬浮窗、录音、通知、录屏（选「整个屏幕」）。
4. 切到视频 App 播放。拖动字幕条可移动位置，点 ✕ 或通知栏「停止」结束。

小米/红米手机：在「应用设置 → 省电策略」里选「无限制」，否则后台可能被系统杀掉。

## 限制

- 需要 Android 10 及以上。
- 有版权保护（DRM）的视频，以及主动禁止录音的 App，抓不到声音。
- 翻译期间视频声音会实时发送给 Google；API Key 明文保存在手机本地。
- 流量较大：上传音频约 40 KB/秒，服务器还会回传译文语音（App 不播放，但接口目前只能这样设置）约 60 KB/秒，合计每小时大约几百 MB，建议连 Wi-Fi 使用。
- Gemini Live Translate 目前是预览版，接口和额度可能变化。

## 代码结构

| 文件 | 作用 |
| --- | --- |
| `MainActivity.kt` | 设置界面、申请权限、发起录屏授权 |
| `CaptureService.kt` | 前台服务：捕获系统声音，降采样到 16 kHz，送给 Gemini |
| `GeminiLiveClient.kt` | WebSocket 连接（同传或识别）、断线重连、约 9 分钟自动换连接 |
| `FastSubtitler.kt` | 快速模式：定稿句优先翻译、半句先出粗译、限速时自动放慢 |
| `TextTranslator.kt` | 调用 Gemini 文字模型翻译，带前几句上下文；模型繁忙时自动换备用模型 |
| `LogStore.kt` | 运行日志（后台写入、隐去 API Key、只留最近 10 个） |
| `SubtitleOverlay.kt` | 悬浮字幕条 |
| `LineBuffer.kt` | 把逐字返回的文字拼成句子 |
