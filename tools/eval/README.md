# 本地识别模型对比（离线评测）

在电脑上用录好的测试音频对比几种本地识别模型，输出错误率、术语命中和速度。
以后换模型、改断句参数都可以拿同一批音频复跑，结果能直接比较。

**音频、参考文本、术语表都是直播内容，只放在 `data/`（已被 git 忽略），不要提交进仓库。**
仓库里只有代码和格式示例。

## 准备

```sh
python3 -m venv .venv && .venv/bin/pip install -r requirements.txt
```

模型放在同一个目录下（`--models` 指向它），文件夹名固定：

| 文件夹 | 来源（Hugging Face） | 要的文件 |
|---|---|---|
| `sensevoice/` | csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17 | model.int8.onnx, tokens.txt |
| `nemotron/` | csukuangfj2/sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-320ms-int8-2026-06-11 | encoder/decoder/joiner.int8.onnx, tokens.txt |
| `zipko-off/` | k2-fsa/sherpa-onnx-zipformer-korean-2024-06-24 | encoder/joiner-epoch-99-avg-1.int8.onnx, decoder-epoch-99-avg-1.onnx, tokens.txt, bpe.model |
| `zipko-str/` | k2-fsa/sherpa-onnx-streaming-zipformer-korean-2024-06-16 | 同上 |
| `silero_vad.onnx` | sherpa-onnx 的 asr-models release | |

## 测试数据

1. 在 App 里打开“保存测试录音”和日志，用通义千问或 Gemini + 通义千问模式看一段直播，导出 WAV 和日志。
2. 从日志生成参考文本（千问边听边出的原文拼起来）：
   ```sh
   python3 make_ref_from_log.py livesub-xxx.log.txt > data/xxx.ref.txt
   ```
   参考文本是千问的识别结果，不是人工校对的，所以算出来的是“和千问的差异率”。
3. 照 `manifest.example.json` 写 `data/manifest.json`；术语表 `terms.txt` 一行一个词，同时用作热词。

## 运行

```sh
.venv/bin/python run_eval.py --manifest data/manifest.json --models ~/models \
    --groups sensevoice,nemotron,nemotron+hw,zipko-off,zipko-str
```

可选的组：`sensevoice`、`zipko-off`、`zipko-off+hw`、`zipko-str`、`zipko-str+hw`、`nemotron`、`nemotron+hw`。
`+hw` 表示开热词（改用 modified_beam_search），权重用 `--hotwords-score` 调，默认 1.5。

结果写到 `out/<run_id>.csv`，每个组的识别全文写到 `out/<run_id>-<组>-<条目>.txt`。

## 指标

**比较模型以 `cer_norm` 为准。** `cer_raw` 只作诊断：它会奖励和参照（千问）一样的空格习惯，
比如 Nemotron 的 raw 比 SenseVoice 低，norm 反而高。参照不是人工校对的，这些数字是“和千问的分歧率”，
只能用来给模型排序，不能当成准确率。

| 列 | 含义 |
|---|---|
| `cer_norm` | 去掉所有空格、标点、符号后，按字算的差异率 |
| `cer_raw` | 只合并多余空格的差异率（诊断用） |
| `ref_chars` / `hyp_chars` | 参照和识别结果的字数（去空格标点后）。识别结果明显偏少说明大段没认出来 |
| `missed_sent` | 漏句：参照里的句子有不到 20% 的字在识别结果里有对应位置 |
| `terms` | 术语命中：按对齐位置逐次判断，识别结果对应位置正好是这个词才算 |
| `term_fp` | 术语误插：识别结果里出现、但不在参照对应位置的次数 |
| `rtf` | 识别耗时 ÷ 音频时长（只能横向比，不代表手机速度） |
| `model_sha` / `params` | 模型文件和参数（含语言、热词表）的哈希 |

样本小时要注意：术语只出现十几次时，差几个命中在统计上分不出高下，至少攒到 50 次再下结论。
参照本身也会错（比如把“애니 분들”听成“f. any 분들”），这时识别对了反而算误插，看 `term_fp` 时要对照原文。

加 `--fix` 会把每个结果再套一遍 `postfix.py` 的替换规则，多出 `<组>+fix` 行，
每次替换写进 `out/<run_id>-<组>+fix-<条目>.log`（规则、替换前后、前后 20 字）。

## 切段方式

离线模型（`sensevoice`、`zipko-off`）按 App 的方式切段：自动增益、Silero VAD、前留 0.4 秒、超过 12 秒在最近 3 秒最安静处切开。
流式模型（`nemotron`、`zipko-str`）用和 App 一样的断句规则（停 1.2 秒 / 2 秒无话 / 15 秒）。
App 里对 SenseVoice 结果做的空格修正和噪声过滤这里没做。

术语表可以有 `#` 注释行；传给 sherpa-onnx 的热词文件是去掉注释后另写的一份。
