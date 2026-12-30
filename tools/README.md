# tools/ —— 电脑端辅助脚本（不会打进 APK）

| 文件 | 作用 |
| --- | --- |
| `fetch_models.sh` | 把默认三件套（SenseVoice int8 / Silero VAD / Whisper tiny LID）下载到 `app/src/main/assets/models/` 并校验 sha256；`--with-whisper` 额外下载可选 Whisper small |
| `reference_pipeline.py` | 用 sherpa-onnx 官方 Python 包跑与 App 相同的模型和参数（VAD 0.5/0.25/0.25、SenseVoice use_itn=True、LID tiny），输出参考分段 JSON / SRT / TXT，用来和真机结果对照 |
| `requirements.txt` | Python 依赖（`sherpa-onnx`、`numpy`） |

## 1. 下载模型

```bash
bash tools/fetch_models.sh
# 可选：再下 Whisper small int8（约 358MB）
bash tools/fetch_models.sh --with-whisper
```

## 2. 运行对照脚本

```bash
pip install -r tools/requirements.txt
# 输入必须是 16kHz 单声道 PCM16 WAV（App 转写前会解码重采样成这个格式）
python3 tools/reference_pipeline.py --wav sample16k.wav --lang auto --out-dir tools/out
```

参数：

| 参数 | 默认 | 说明 |
| --- | --- | --- |
| `--wav` | 必填 | 16k 单声道 PCM16 WAV；其他格式先 `ffmpeg -i in.mp3 -ar 16000 -ac 1 -c:a pcm_s16le in.wav` |
| `--models` | `app/src/main/assets/models` | 模型根目录 |
| `--engine` | `sensevoice` | `sensevoice` / `whisper`（whisper 需先有 `whisper-small/` 模型） |
| `--lang` | `auto` | `auto` / `zh` / `en` / `ja` |
| `--max-chars` | 30 | SRT 每句最大字数，对应 App 设置的 25/30/35 |
| `--threads` | 3 | 推理线程数 |
| `--out-dir` | `tools/out` | 输出目录：`<name>.reference.srt/.txt/.json` |

## 3. 怎么和真机结果对照

1. 在 App 里对同一段音频转写（先用相同语言设置与 SRT 字数），导出 SRT/TXT。
2. 用电脑对同一段音频的 16k 单声道 WAV 跑 `reference_pipeline.py`。
3. 对比：
   - **VAD 段数 / 起止时间**：与 `reference.json` 的 `vadSegments` 对比（App 日志 `[VAD]` 行也会打印段数与总时长）。
   - **每段文本**：对比 `rawSegments` 与 App 日志 `[Asr]` 行。
   - **SRT 条目**：对比 `cues` 与 App 导出的 SRT；切分规则（强标点 > 弱标点 > 空格 > 硬切，按字数线性分时）与 `SubtitleBuilder` 保持一致。

> 注意：Python 包与 App 内 AAR 版本/封装不同（例如 AAR 1.12.14 的 Whisper 没有 token 时间戳开关），因此只用于对照"识别内容与时间轴是否合理"，不要求逐字节一致。
