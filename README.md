# 声墨 ShengMo

离线音频转写 Android 应用：选音频文件 → 解码并重采样为 16kHz 单声道 → Silero VAD 切句 →（自动时）LID 判语种 → SenseVoice-Small int8 逐段识别 → 标点二次切分并分配时间轴 → 输出 SRT / TXT → 保存历史 → 可编辑、复制、分享、导出。**默认离线引擎下音频与识别文本全程留在本机，转写不需要网络；另提供可选的「API 转写」在线引擎（需用户自行配置接口与密钥，使用时会联网上传音频）。**

提供两种 APK：**完整版**（内置约 340MB 模型，装好即离线可用）与**空壳版**（不含模型，APK 约 37MB，首次使用时在「引擎与模型 → 模型」里从本仓库 `models-v1` Release 下载模型并校验 sha256）。

- 应用名：**声墨**
- 包名：`com.shengmo.audioscribe`
- 目标机型：红米 K70（骁龙 8 Gen 2 / 12GB / arm64-v8a），`minSdk 26`、`targetSdk 35`，APK 只含 `arm64-v8a`
- 技术栈：Kotlin 2.0.21 + Jetpack Compose (Material3) + Navigation + Room + Coroutines/StateFlow，推理统一走 sherpa-onnx 1.12.34 官方 AAR（含 Qwen3-ASR 支持）

---

## 1. 功能一览

| 页面 | 内容 |
| --- | --- |
| 首页 / 转写 | 选择音频（wav / mp3 / m4a / aac / flac / ogg）、语言四选一（自动 / 中文 / 英文 / 日语）、当前引擎、开始转写、进度与 ETA、取消、实时预览；结果页只保留 3 个按钮（复制 / 导出为 TXT / 导出为 SRT，点哪个只导出对应格式），分段预览逐条编辑 |
| 历史 | Room 数据库记录每次转写（成功 / 失败），查看 SRT/TXT、复制、分享、导出、删除 |
| 引擎与模型 | 一级界面三张独立卡片：「引擎」「模型」「API 转写」，右侧标注已就绪/未就绪（API 为已配置/未配置）；点「引擎」进引擎列表（内置 SenseVoice / Whisper + 用户添加的引擎 + 「API 转写」选项，点选即设为默认，可「添加引擎」）；「添加引擎」页可从推荐目录添加 Qwen3-ASR，或导入本地引擎配置 `.json`（支持 Paraformer / Zipformer 等多种架构）；点「模型」进当前引擎的模型列表（下载 / 取消 / 校验 / 重新释放 / 删除 / 设为默认 / 导入本地 `.onnx`）及辅助模型（VAD / LID）；API 模式下模型页显示「无需本地模型」 |
| API 转写（引擎与模型 → 一级第三张卡） | 独立在线选项：配置 OpenAI 兼容 `/audio/transcriptions` 或通义千问 Qwen3-ASR（OpenAI 兼容 chat）接口（Base URL、API Key、模型、协议）；预设一键填充（通义千问 Qwen3-ASR / OpenAI Whisper / Groq Whisper / 硅基流动 SenseVoice / 自定义）；测试连接、设为当前引擎；可保存多个配置并切换 / 编辑 / 删除；密钥掩码显示 |
| 设置 | 线程数（2/3）、SRT 每句字数（25/30/35）、输出文件夹（系统文件夹选择器选择并持久保存，默认 `Download/ShengMo`）、存储占用、校验默认模型、清理临时文件、关于与开源许可 |
| 运行日志 | 实时查看、按级别筛选、自动滚动、复制全部、导出 TXT（默认存到与转写结果相同的输出文件夹，失败回退 SAF 另存）、分享、清空 |

### 转写流程

```
选音频 → 复制到 cache → WAV: WavReader 流式读取 / 其他: MediaExtractor + MediaCodec 解码
      → 多声道混为单声道 → StreamingResampler（Kaiser 窗 sinc 低通 + 多相有理数重采样，44.1k→16k 为 160/441）
      → 16k 单声道 PCM16 WAV → Silero VAD（threshold 0.5，min_silence / min_speech 0.25s，max_speech 30s）流式切段
      → 语言=自动：取前几段语音（≤20s）拼接 → Whisper tiny int8 LID 判语种（非中/英/日退回中文）
      → 逐段送入引擎（默认 SenseVoice int8，use_itn=true，numThreads 默认 3）
      → SubtitleBuilder：时间轴优先级 = 引擎时间戳 → VAD 分段 → 标点二次切线性分时
      → SubtitleFormats 生成 SRT（HH:MM:SS,mmm，单调不重叠不超时长）与 TXT（每句一行）
      → Room 历史（同时保存 SRT 与 TXT 文本）
      → 结果页点「导出为 TXT」只写 TXT / 点「导出为 SRT」只写 SRT → 输出文件夹（默认 Download/ShengMo，可在设置中自选并持久生效）
```

**可选 API 分支**（默认引擎设为「API 转写」时，本地引擎路径完全不受影响）：解码 + 重采样 + Silero VAD 仍然在本机完成；语种=自动时不跑本地 LID，交给服务端识别；逐 VAD 段（≤30 秒）编码为 16kHz 单声道 WAV 上传：
- OpenAI 兼容 `/audio/transcriptions`：multipart 上传，优先 `response_format=verbose_json` 取句级时间戳（`TimeSource.ENGINE`），服务不支持时自动降级 `json`（按 VAD 段对齐）；
- 通义千问 Qwen3-ASR-Flash：OpenAI 兼容 `chat/completions`，`input_audio.data` 为 `data:audio/wav;base64,…`（单段 ≤30 秒，满足官方 ≤5 分钟 / 10MB 限制），无时间戳按 VAD 段对齐；
- 之后同样进入 `SubtitleBuilder`、Room 历史、结果页编辑与单格式导出，行为与本地引擎一致。

转写跑在 `TranscriptionService`（`foregroundServiceType="mediaProcessing|dataSync"` + 通知渠道 `sm_transcription`），切到后台/锁屏也会继续，通知栏展示阶段、百分比、剩余时间与取消按钮。任务执行在进程级 `TranscribeRunner` 里，前台服务只负责保活与通知：即使系统拒绝进入前台，转写也会在应用内继续，不会闪退。

### 运行日志（排障通道）

- 纯 Kotlin `SmLog`：内存环形缓冲 2000 条 + 文件 `filesDir/logs/shengmo.log`（512KB × 4 轮转），行格式
  `yyyy-MM-dd HH:mm:ss.SSS  LEVEL  [Tag] message`，异常堆栈缩进 4 空格；同时镜像到 logcat（tag `SM/xxx`）；自动捕获未捕获异常（CRASH + 堆栈）。
- **崩溃必留证据**：`LogBootProvider`（ContentProvider）在 `Application.onCreate` 之前就初始化日志并安装全局未捕获异常处理器；崩溃时先同步落盘 `filesDir/logs/crash-last.txt`（`fd.sync()`），下次启动时由 `SmLogAndroid.onAppStarted()` 读回并写入日志（同时读 `ApplicationExitInfo` 兜底 native 崩溃 / ANR）。
- **重启不丢上次日志**：启动时把上次运行（含轮转文件）的日志尾部载入内存环，日志页用 `──── 以上为上次运行的日志，以下为本次运行 ────` 分隔；若上次异常退出，日志页顶部显示红色提示条。
- 导出 TXT 结构：头部（导出时间、设备信息、当前引擎、日志文件、本次运行统计、补充说明）→【日志正文】→【导出统计】。
- 入口：设置 → 运行日志。真机复现问题后，点「复制全部」或「导出 TXT」即可把日志发给开发者分析；「导出 TXT」默认保存到与转写结果相同的输出文件夹（设置中选定/默认 `Download/ShengMo`）。

### v1.0.1 修复说明（2026-12-29）

v1.0 在 Android 16（红米 K70，targetSdk 35）点「开始转写」必闪退的根因与修复：

- **根因**：v1.0 用 `ServiceCompat.startForeground(..., FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)`；androidx.core 1.15.0 的 `ServiceCompat$Api34Impl` 会把类型按 `0x40000FFF` 掩码过滤，`mediaProcessing`（`1 shl 13 = 0x2000`）被掩成 `0`（type none）；Android 16 对 targetSdk 35 禁止 FGS type none，主线程抛 `InvalidForegroundServiceTypeException: Starting FGS with type none ... has been prohibited` → 进程退出。
- **修复**：
  1. API 35+ 直接调用平台三参 `Service.startForeground(id, notif, 1 shl 13)`（绕开 ServiceCompat 掩码）；API 34 用 `dataSync`；逐级 `try/catch` 降级，全部失败也只是没有前台通知，转写继续；
  2. 前台服务只做保活 + 通知，任务改由 `TranscribeRunner`（`SupervisorJob + Dispatchers.Default`）执行；`onStartCommand` 整体 `try/catch`，并实现 `onTimeout(startId, fgsType)` 在系统回收前台时取消任务；
  3. 首页启动服务失败、或 2.5 秒内服务未把任务交给 Runner 时，自动降级为应用内直接执行；
  4. 日志：最早初始化（ContentProvider）、`crash-last.txt` 同步落盘、启动时恢复上次日志与崩溃堆栈（`ApplicationExitInfo` 兜底 native/ANR）、日志页顶部崩溃提示条（详见上一节）。
- 验证：JVM 单测 29 个全部通过（新增 4 个日志恢复/崩溃落盘用例）；真机 m4a / mp3 复测需安装 v1.0.1 确认。

### v1.1.0 更新说明（2026-12-29）

- **结果页精简为 3 个按钮**：`复制` / `导出为 TXT` / `导出为 SRT`。去掉了复制 TXT/SRT、分享 TXT/SRT、再次导出、查看日志等多余按钮；转写完成不再自动写文件，点哪个按钮只导出对应格式（点「导出为 TXT」只写 txt，点「导出为 SRT」只写 srt）。
- **首页去掉「输出 SRT / 输出 TXT」开关**（不再自动双导出，开关无意义）；`TranscribeRequest/Result` 移除 `srtEnabled / txtEnabled / exportDir`。
- **输出文件夹由用户决定**：设置 → 输出文件夹 → 「选择文件夹」调用系统文件夹选择器（SAF `ACTION_OPEN_DOCUMENT_TREE`），`takePersistableUriPermission` 持久化授权，重启后仍生效直到用户更改或点「恢复默认」。
- **默认输出文件夹**：未选择时写入系统公共下载目录下的 `ShengMo` 文件夹（`Download/ShengMo`，Android 10+ 用 MediaStore 自动建目录无需权限；Android 8/9 走 `WRITE_EXTERNAL_STORAGE`（maxSdkVersion 28）并在导出时动态申请）。同名文件自动追加 `_2`、`_3`。
- 历史页的导出也统一走 `OutputFolder`；结果页显示当前输出文件夹与已导出记录。
- 真机确认：v1.0.1 日志显示 Android 16 上 m4a 解码 4.9s、VAD 45 段、识别 46 条、总耗时 15.2s，前台服务 `mediaProcessing(0x2000)` 进入成功，无崩溃。

### v1.2.0 更新说明（2026-12-29）

- **引擎与模型页改为两级结构**（`ModelsScreen` 内部三态：概览 / 引擎列表 / 模型列表，二级页支持系统返回键回到概览）：
  - 第一屏只有两张卡：「引擎」显示当前引擎（如 SenseVoice）与简短说明，「模型」显示当前模型（如 SenseVoice-Small int8）；右侧标注「已就绪 / 未就绪」，一眼看清当前用什么、能不能用。未就绪时额外给出提示条。
  - 点「引擎」→ 引擎列表：SenseVoice（默认内置）、Whisper（可选，需下载）以及本地导入的引擎；**点选即设为默认**并返回第一屏，若模型未就绪会提示去模型页下载/释放。
  - 点「模型」→ 当前引擎的模型列表：下载 / 取消下载 / 校验完整性 / 重新释放 / 删除 / 设为默认引擎；下方是辅助模型（Silero VAD、语种识别 LID）与「导入本地模型」（导入、设为默认、删除）。
  - 第一屏不再铺开下载、校验、导入等操作按钮。
- **日志导出 TXT 默认存到输出文件夹**：日志页「导出 TXT」改走 `OutputFolder.saveText`，与转写结果使用同一个输出文件夹（设置中选择的文件夹，未选时为 `Download/ShengMo`），文件名仍为 `声墨日志-yyyyMMdd-HHmmss.txt`；输出文件夹不可用时先提示失败原因，再回退系统「另存为」选择器。Android 8/9 写公共下载目录前会先申请存储权限。
- 版本 `versionCode 4 / versionName 1.2.0`。

### v1.3.0 更新说明（2026-12-29）

- **引擎页支持自主添加引擎**：
  - 引擎列表新增「添加引擎」按钮 → 进入「添加引擎」页：
    - **推荐引擎**：内置目录 `assets/engine_catalog.json`，当前提供 **Qwen3-ASR 0.6B int8**（约 941 MB，ModelScope 逐个文件下载，支持断点续传与逐文件 sha256 校验，6 个文件哈希与官方发布归档逐字节一致）；点「添加引擎」后登记到引擎列表，再进「模型」页下载即可。
    - **从本地导入引擎配置**：选择一份 `.json`（单个引擎对象或 `{"engines":[...]}` 多条），即可把以后出现的其他引擎加入列表；页面内有示例格式与支持架构说明。
  - 已添加的引擎出现在引擎列表「已添加的引擎」分区，点选即设为默认；卡片上有「移除引擎」（二次确认，同时删除已下载模型；若正在使用则切回 SenseVoice）。
  - 添加引擎的模型规格自动登记进 `ModelManager`，因此下载 / 取消 / 校验 / 删除 / 设为默认 / 查询状态全部复用原有流程。
- **运行时升级到 sherpa-onnx 1.12.34**（1.12.14 → 1.12.34，官方 Android AAR 直接替换；新增 Qwen3-ASR、Fun-ASR Nano、FireRedASR CTC 等离线模型支持；AAR 内 4 个 `.so` 的 LOAD 段对齐均为 `0x4000`）。
- **Qwen3-ASR 引擎接入**：`Qwen3Engine` 使用 `OfflineQwen3AsrModelConfig`（conv_frontend + encoder.int8 + decoder.int8 + tokenizer 目录），**128 维 Mel 特征**（与 SenseVoice/Whisper 的 80 维不同），`max_new_tokens=256` 防长段截断；Qwen3 自动判语种、无句级时间戳，字幕沿用 VAD 分段。
- **通用架构引擎**：`GenericOfflineEngine` 按 `kind` 构造 Paraformer / Transducer(Zipformer) / Zipformer CTC / WeNet CTC / NeMo CTC / Moonshine / FireRedASR / Dolphin 的 sherpa-onnx 配置，用户添加的这类模型无需改代码即可转写；`EngineFiles` 统一校验各架构所需文件（模型/词表/分词器）。
- 引擎配置 JSON 校验（`EngineJson`）：id 格式、kind 白名单、files 非空、相对路径安全（禁止 `..`/绝对路径）、URL 必须 http(s)、sha256 必须 64 位十六进制。
- 版本 `versionCode 5 / versionName 1.3.0`。

### v1.4.0 更新说明（2026-12-29）

- **「引擎与模型」一级界面新增第三个独立选项「API 转写」**：与「引擎」「模型」并列，右侧显示「已配置 / 未配置」；点进去是二级「API 转写」页：
  - 当前 API 配置卡：协议、接口地址、模型、密钥掩码（前 4 位 + 后 4 位），「设为当前引擎」「测试连接」，并显示测试结果；
  - 「我的 API 配置」列表：设为当前 / 编辑 / 删除（删除当前且无其他可用配置时自动切回 SenseVoice）；
  - 「添加 API 配置」→ 三级编辑页：预设一键填充（通义千问 Qwen3-ASR、OpenAI Whisper、Groq Whisper、硅基流动 SenseVoice、自定义）、协议切换、Base URL、API Key（可切换显示/隐藏）、模型名称、测试连接、保存；新增配置保存后自动成为当前 API 配置。
  - 引擎列表中同样加入「API 转写」卡片（点选即设为默认引擎，未配置时只提示不切换）；默认引擎为 API 时，首页「当前引擎」显示 `API · <配置名>` 与已配置/未配置状态，模型页显示「无需本地模型」。
- **新增可插拔在线引擎（默认仍为离线 SenseVoice，离线主链路不变）**：
  - `ApiAsrEngine` 实现 `AsrEngine` 接口，复用现有 VAD 切段 / 逐段识别 / 字幕整理 / 历史 / 导出流程：每个 VAD 段（≤30 秒）由 `ApiClient` 编码为 16k 单声道 WAV 上传，返回文本或句级时间戳，时间轴优先级保持「引擎时间戳 → VAD 分段 → 标点线性分时」。
  - **协议一：OpenAI 兼容 `/audio/transcriptions`**（OpenAI / Groq / 硅基流动 / 自建 whisper.cpp 等）：multipart/form-data；先请求 `verbose_json` 取 `segments` 句级时间戳，服务返回 400/422 提示不支持 `response_format` 时自动降级为 `json`；服务不接受 `language` 参数时自动去掉重试。
  - **协议二：通义千问 Qwen3-ASR-Flash**（OpenAI 兼容 `chat/completions`）：`messages[0].content[0]` 为 `input_audio`，值 `data:audio/wav;base64,…`，`asr_options.enable_itn=true`、指定语种时带 `language`；单段 ≤30 秒，满足官方单次 ≤5 分钟、base64 ≤10MB 限制。
  - **网络与错误处理**（纯 `HttpURLConnection` + `org.json`，未引入第三方库）：连接超时 15s、读取超时 180s；网络异常与 429/5xx 指数退避重试 2 次（1.2s、3s），4xx 不重试；401/403/404/413/429/5xx 以及超时 / 域名解析失败 / 连接失败 / SSL 错误均给出中文提示，并附带服务端返回的 `error.message`；取消转写会立即断开正在等待的请求。特别处理了 JDK 的 401 行为：不使用 `setFixedLengthStreamingMode`，避免 `HttpRetryException` 导致读不到错误响应体。
  - **语种**：API 模式且语言=自动时不跑本地 LID，由服务端自动识别；选中文/英文/日语时传入 `language=zh/en/ja`。
  - **密钥存储**：配置（含 API Key）保存在 `SharedPreferences("sm_api")` 应用私有目录；界面只显示掩码；`allowBackup=false` 不参与备份/云同步；删除配置即清除。仅在使用 API 引擎转写或点击「测试连接」时联网，切回本地引擎即完全离线。
- 版本 `versionCode 6 / versionName 1.4.0`。

### v1.4.1 更新说明（2026-12-30）

- **新增空壳版构建**：`tools/build_shell_apk.sh` 会把 `app/src/main/assets/models` 暂时移出，再加 `-PshengmoShell=true` 构建，产出的 APK 不包含约 340MB 模型（实测约 37MB），构建结束后自动还原模型目录。
- **空壳版可按需下载内置模型**：`models.json` 为默认三件套的每个文件补了 `url`（指向本仓库 `models-v1` Release 的模型文件，并保留原 sha256/大小校验）；`ModelManager` 新增 `hasBundledAssets()` / `isAssetBacked()`：
  - 启动时若安装包不含模型资产，`ensureBundledReleased()` 直接跳过（不再报「缺少内置资源路径」错误）；
  - 模型卡片对空壳版显示「下载（xxxMB）」，点击后逐文件 HTTP 下载（支持断点续传 / 取消 / sha256 校验），下载完成即可离线转写；
  - `restoreBundled()` 在无内置资产时自动转为下载；已下载的内置模型支持「校验完整性 / 删除」。
- 版本 `versionCode 7 / versionName 1.4.1`；空壳版为 `1.4.1-shell`（同签名、同 versionCode，可与完整版互相覆盖安装）。

---

## 2. 构建

### 2.1 环境

| 项 | 版本 |
| --- | --- |
| JDK | 17（Android Studio 自带即可） |
| Gradle | 8.11.1（仓库自带 wrapper） |
| Android Gradle Plugin | 8.7.3 |
| Kotlin | 2.0.21（Compose 编译器插件同版本） |
| compileSdk / targetSdk / minSdk | 35 / 35 / 26 |
| ABI | 仅 `arm64-v8a` |

> Kotlin 用 2.0.21 而不是 2.1.x：Room 2.6.1 的 kapt 注解处理器依赖 kotlinx-metadata-jvm 2.0.0，遇到 Kotlin 2.1 的元数据会报
> `Provided Metadata instance has version 2.1.0, while maximum supported version is 2.0.0`。
> 若以后升级 Room 到 2.7+，可同步升 Kotlin。

### 2.2 准备模型

默认三件套（约 340MB）**不会提交进 git**（但已上传到本仓库 `models-v1` Release，供空壳版按需下载）（SenseVoice 单文件 239MB，超过 GitHub 普通仓库 100MB 限制）：

```bash
bash tools/fetch_models.sh                 # 下载 SenseVoice int8 + Silero VAD + Whisper tiny LID 并校验 sha256
bash tools/fetch_models.sh --with-whisper  # 可选：再下 Whisper small int8（约 358MB）
```

脚本把文件放到 `app/src/main/assets/models/`；如果拿到的是交付压缩包，这个目录里已经有现成文件，可跳过下载。

### 2.3 构建命令

```bash
# 单元测试（56 个 JVM 用例：重采样抗混叠 / 字幕切分 / 模型清单 / 日志与崩溃恢复 / 导出命名 / 引擎配置解析 / API 请求响应与本机 HTTP 往返）
./gradlew :app:testDebugUnitTest

# 完整版 Release APK（内置模型；使用仓库内 signing/shengmo-release.jks + keystore.properties 签名）
./gradlew :app:assembleRelease
# 产物：app/build/outputs/apk/release/app-release.apk（约 363MB）

# 空壳版 Release APK（不打包内置模型，约 37MB；构建脚本会自动还原模型目录）
bash tools/build_shell_apk.sh
OUT_APK=/path/ShengMo-v1.4.1-shell.apk bash tools/build_shell_apk.sh   # 可选：同时复制到指定路径
```

空壳版安装后，首次打开需在 Wi-Fi 下进入「引擎与模型 → 模型」，依次点「下载」获取 SenseVoice（约 228MB）、Silero VAD（约 0.6MB）、语种识别模型（约 98MB）；下载地址为 `https://github.com/Yunzhi555/ShengMo/releases/download/models-v1/...`，下载完成后仍是完全离线运行。

也可以在 Android Studio 中直接打开仓库根目录，选择 `app` 运行。`settings.gradle.kts` 已配置阿里云/腾讯镜像优先、官方仓库兜底，网络畅通时可直接删掉镜像行。

### 2.4 签名与密钥（⚠️ 请先读）

按你的要求，签名 keystore、密码与 `keystore.properties` **一起放进了仓库**，方便你随时重签：

| 项 | 值 |
| --- | --- |
| Keystore | `signing/shengmo-release.jks`（PKCS12） |
| Alias | `shengmo` |
| 算法 | RSA 2048 / SHA256withRSA |
| 有效期 | 10000 天 |
| 证书 DN | `CN=ShengMo, OU=ShengMo, O=ShengMo, L=Beijing, ST=Beijing, C=CN` |
| 证书 SHA-256 指纹 | `3D:DB:37:45:8B:93:D2:55:87:12:A2:75:F2:78:15:54:2B:5F:6A:00:75:72:B5:C9:7F:EC:29:EC:72:C2:7A:09` |
| 密码 | 见 `keystore.properties`（`storePassword` 与 `keyPassword` 相同，24 位随机字母数字） |

> **⚠️ 风险提示（这是你本人明确要求的做法，这里如实说明后果）**
> 1. 仓库里同时有 keystore 和明文密码 = 任何拿到仓库的人都能签出与你完全相同的 APK，也能伪造"官方升级包"。**强烈建议把 GitHub 仓库设为 Private**，不要公开。
> 2. 一旦仓库泄露或被公开：应立即更换新 keystore 并提高 `versionCode`；注意换签名后旧版本无法覆盖安装（需卸载重装），且旧签名下的历史版本不再受新签名保护。
> 3. 建议把 `keystore.properties` 里的密码另存一份到你的密码管理器——仓库丢失或删库时，没有密码就无法再用这个 keystore 签名。
> 4. 如果以后想改成"keystore 不进仓库"：把 `signing/` 和 `keystore.properties` 加入 `.gitignore`，并从 git 历史中清理（如 `git filter-repo`），然后换新 keystore。

---

## 3. 模型说明

| id | 类型 | 是否内置 | 体积 | 来源 / sha256 |
| --- | --- | --- | --- | --- |
| `sensevoice-int8` | ASR（默认引擎） | ✅ 随 APK | 228.2 MB + tokens 0.3 MB | sherpa-onnx 官方 `sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17`，`c71f0ce0…2cd51` |
| `silero-vad` | VAD | ✅ 随 APK | 0.6 MB | `silero_vad.onnx`，`9e2449e1…1fd6` |
| `lid-whisper-tiny-int8` | 语种识别（LID） | ✅ 随 APK | 12.3 MB + 85.7 MB | HuggingFace `csukuangfj/sherpa-onnx-whisper-tiny` 的 int8 encoder/decoder |
| `whisper-small-int8` | ASR（可选） | ❌ 应用内下载 | 107.2 MB + 250.1 MB + 0.8 MB | HuggingFace `csukuangfj/sherpa-onnx-whisper-small`，支持 Range 续传、取消、sha256 校验 |
| `qwen3-asr-0.6b-int8` | ASR（推荐引擎，需用户添加） | ❌ 添加后在应用内下载 | 44.1 + 182.5 + 755.9 + 2.8 MB（合计约 941 MB） | `assets/engine_catalog.json`；ModelScope `zengshuishui/Qwen3-ASR-onnx`（sha256 与官方归档 `sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25.tar.bz2` 逐文件一致），标注为 `kind=qwen3` |

- 首次启动时 `ModelManager.ensureBundledReleased()` 把内置三件套从 assets 流式复制到 `filesDir/models/`（`.part` → 校验大小与 sha256 → rename），完成前首页引擎状态显示「释放中 xx%」，释放完成后即可离线使用。
- **LID 体积说明**：需求文档写"LID 约 30MB"，但 sherpa-onnx 官方语种识别只提供 Whisper tiny/base/small/medium 系列，最小的 tiny int8 为 encoder 12.3MB + decoder 85.7MB ≈ 98MB，这里选了最小的 tiny int8。
- **Whisper 时间戳说明**：sherpa-onnx 1.12.34 的 `OfflineWhisperModelConfig` 新增了 `enableTokenTimestamps`/`enableSegmentTimestamps` 字段，当前实现沿用默认值；若 `getResult` 返回的 tokens/timestamps 为空，`WhisperEngine` 会自动退回 VAD 分段（`TimeSource.VAD`），不影响 SRT 生成。
- 模型清单在 `app/src/main/assets/models.json`；推荐引擎目录在 `app/src/main/assets/engine_catalog.json`。
- **新增引擎有两条路**：① 架构已在支持列表内（Paraformer / Zipformer / Moonshine / FireRedASR 等）→ 用户直接「添加引擎 → 导入引擎配置 `.json`」，不改代码；② 全新架构 → 写一个 `AsrEngine` 实现（参照 `Qwen3Engine`）并在 `EngineRegistry.create` 加一个分支，再在 `engine_catalog.json` 登记。

---

## 4. 工程结构

```
app/src/main/java/com/shengmo/audioscribe/
├── ShengMoApp.kt              Application：日志 → 设置 → 模型初始化 → 后台释放内置模型
├── MainActivity.kt            单 Activity + Compose
├── core/
│   ├── Lang.kt / Segment.kt   语言枚举、分段与时间来源
│   ├── audio/                 WavReader / WavWriter16k、StreamingResampler、AudioDecoder(+AudioProbe)
│   ├── vad/SileroVad.kt       sherpa-onnx Vad 封装（按 1.12.34 AAR 真实签名）
│   ├── asr/                   AsrEngine 接口、SenseVoiceEngine、WhisperEngine、Qwen3Engine、GenericOfflineEngine、EngineFiles（各架构模型文件校验）、LidDetector、ModelFiles、EngineRegistry/EngineCache、ApiClient（OpenAI 兼容 / Qwen3-ASR 客户端）、ApiAsrEngine（在线引擎）
│   └── subtitle/              SubtitleBuilder（切分 + 线性分时 + 归一化）、SubtitleFormats（SRT/TXT）
├── data/
│   ├── AppSettings.kt         线程数 / SRT 字数 / 默认引擎 / 导出位置 / 语言
│   ├── ApiSettings.kt         API 配置（协议 / 预设 / 校验 / 掩码 / SharedPreferences 持久化）
│   ├── db/AppDatabase.kt      Room 历史表 + HistoryRepository
│   └── model/                 ModelCatalog（清单解析 + 导入扫描）、ModelManager（释放/下载/校验/导入/登记外部引擎）、EngineDef（引擎定义+JSON 校验）、EngineStore（内置/推荐/已添加引擎）
├── domain/
│   ├── TranscribeUseCase.kt   转写编排 + 状态机（Idle/Running/Done/Error/Cancelled）
│   ├── TranscribeState.kt     TranscribeRequest / TranscribeResult / TranscribeState
│   ├── OutputFolder.kt        输出文件夹（SAF 自选目录持久化 / 默认 Download/ShengMo）与落盘
│   └── OutputNames.kt         导出文件名纯逻辑（清洗 / 时间戳命名 / 重名追加 _2）
├── log/                       SmLog（纯 Kotlin 日志核心/崩溃落盘/上次日志恢复）、SmLogAndroid（logcat/设备信息/异常退出检测/剪贴板/导出/分享）、LogBootProvider（最早初始化）
├── service/                   TranscribeRunner（进程级任务执行器，全部异常兜底）、TranscriptionService（前台保活 + 通知，按 API 分级选择 FGS 类型）
└── ui/                        theme、AppNav、HomeScreen(+ViewModel)、HistoryScreen、ModelsScreen、ApiPage（API 配置/编辑页）、SettingsScreen、LogScreen、Components
app/src/test/java/...          56 个 JVM 单测
app/src/main/assets/           models.json + engine_catalog.json + models/（模型二进制，不入库）
tools/                         fetch_models.sh（下载模型）、build_shell_apk.sh（空壳版构建）、reference_pipeline.py（Python 对照脚本，不进 APK）
signing/ + keystore.properties Release 签名（按你的要求入库）
```

### 关键实现约定

- **时间轴优先级**：`TimeSource.ENGINE`（Whisper token 时间戳）→ `TimeSource.VAD`（Silero 段边界）→ `TimeSource.SPLIT`（超长句在标点处二次切分后按字数线性分时）。`SubtitleBuilder.normalize` 统一保证：按时间排序、`start ≥ 上一句 end`、`end > start`、不越过下一句起点、不越过音频总时长。
- **重采样**：有理数多相（L/M，如 44.1k→16k = 160/441），Kaiser(β=9) 窗 sinc 低通（截止 `0.5·min(1, out/in)·0.82`），192 抽头按相位预计算系数表，流式分块只保留窗口内输入；单测断言 9k/10k/12k/15k/20k 输入相对输入电平衰减 ≤ -40dB（实测约 -100dB 量级）。
- **16KB 页对齐**：AGP 8.7.3 + `useLegacyPackaging=false`，AAR 内 `libonnxruntime4j_jni.so`（仅 4KB 对齐且未被引用）在 packaging 中 exclude；其余 4 个 `.so` 的 LOAD 段对齐均为 `0x4000`。
- **前台服务**：`FOREGROUND_SERVICE_MEDIA_PROCESSING` + `FOREGROUND_SERVICE_DATA_SYNC` 权限，`foregroundServiceType="mediaProcessing|dataSync"`；API 35+ **直接调用平台三参 `startForeground(id, notif, 1 shl 13)`**（`ServiceCompat` 1.15.0 的 `Api34Impl` 会按 `0x40000FFF` 掩码把 `0x2000` 抹成 0 → Android 16 抛 `InvalidForegroundServiceTypeException`），API 34 用 `dataSync`，逐级降级不崩溃；通知渠道 `sm_transcription`（IMPORTANCE_LOW，静音）。
- **输出文件夹**：`OutputFolder` 默认写 `Download/ShengMo`（MediaStore `RELATIVE_PATH=Download/ShengMo/`）；用户自选时保存 SAF tree uri 并 `takePersistableUriPermission`，导出用 `DocumentsContract.createDocument` 在该目录创建文件；授权失效/目录被删时给出「请到设置重新选择」的提示而不是崩溃。
- **可插拔引擎**：引擎 id 即模型 id（`EngineDef.toModelSpec()`，`relativePath=engines/<id>`），所以用户添加的引擎直接复用 `ModelManager` 的下载/续传/校验/删除与 `ModelStore` 状态；`EngineRegistry` 按 `kind` 选择实现（sensevoice / whisper / qwen3 走专用类，其余走 `GenericOfflineEngine`）。添加的引擎定义存放在 `filesDir/engines/<id>.json`，下次启动自动载入并重新登记。
- **API 引擎**：不占用模型目录、不注册 `ModelSpec`；`EngineRegistry` 对 `api` 走独立分支（校验 API 配置、创建 `ApiAsrEngine`），`TranscribeUseCase` 在模型检查/语种/引擎加载/阶段文案处按 `isApi` 分支，后续字幕整理与历史复用同一路径；`ApiAsrEngine.isLoaded()` 恒为 false，保证每次任务按最新配置创建。
- **发布包未开启 R8**：体积由 340MB 模型决定，关闭混淆避免无法真机验证的反射问题；`proguard-rules.pro` 已保留 sherpa-onnx/JNI 的 keep 规则，需要时把 `isMinifyEnabled` 改成 `true` 即可。

---

## 5. 验收对照

| # | 验收项 | 状态 | 依据 |
| --- | --- | --- | --- |
| 1 | 应用名「声墨」、包名 `com.shengmo.audioscribe`、minSdk 26 / targetSdk 35、仅 arm64-v8a | ✅ 已验证 | `aapt2 dump badging`：`application-label:'声墨'`、`package: name='com.shengmo.audioscribe' versionCode='6' versionName='1.4.0'`、`minSdkVersion:'26'`、`targetSdkVersion:'35'`、`native-code: 'arm64-v8a'` |
| 2 | 默认三件套随 APK，装好即离线 | ✅ 打包已验证 / 真机待验 | APK 内 `assets/models/{sensevoice,vad,lid}` 齐全；首次启动自动释放 + sha256 校验；转写路径无网络调用 |
| 3 | 支持 wav / mp3 / m4a / aac / flac / ogg，不支持的格式友好提示不崩溃 | ✅ 代码已实现 / 真机待验 | `AudioSupport.SUPPORTED_EXTENSIONS`；不支持扩展名在选文件时即提示并禁用「开始转写」；解码异常统一转 `AudioFormatException` 并展示 |
| 4 | 重采样先低通再降采样，>8kHz 能量 ≤ -40dB | ✅ 单测通过 | `StreamingResamplerTest.stopband_above_8k_attenuated_at_least_40db`（44.1k/48k × 9k~20kHz） |
| 5 | SRT 时间戳优先级：引擎 → VAD → 标点二次切线性分时 | ✅ 单测通过 | `SubtitleBuilderTest`：`engine_timestamps_are_kept_when_within_limit`、`long_text_is_split_at_punctuation_and_time_allocated_linearly` 等 |
| 6 | SRT 合法：单调递增、互不重叠、不超音频时长 | ✅ 单测通过 | `SubtitleBuilderTest.srt_output_is_valid_and_monotonic`、`overlapping_and_out_of_order_input_is_normalized` |
| 7 | native 库 16KB 页对齐 | ✅ 已验证 | `zipalign -c -P 16` 通过；`readelf -lW` 显示 5 个 `.so` 的 LOAD 段对齐均为 `0x4000` |
| 8 | 前台服务声明 `mediaProcessing` + NotificationChannel | ✅ 已验证 | `aapt2 dump xmltree`：`foregroundServiceType=0x2001`（mediaProcessing\|dataSync）；代码 `createChannel("sm_transcription")`，API 35+ 平台三参 `startForeground(..., 0x2000)` |
| 9 | 历史 / 编辑 / 复制 / 分享 / 导出 / 模型管理 | ✅ 代码已实现 / 真机待验 | 4 页面 + 日志子页；Room 历史；分段点击编辑并回写 SRT/TXT；引擎与模型两级结构（概览 / 引擎列表 / 模型列表 / API 配置页 / API 编辑页） |
| 10 | 运行日志可复制 / 导出 TXT（用于无 USB 时反馈排障） | ✅ 单测通过 / 真机待验 | `SmLogTest` 11 个用例（行格式、筛选、导出结构、轮转、清空、写文件、计时、多行详情往返、上次日志恢复、崩溃落盘往返、清空删除崩溃文件）；日志页「复制全部 / 导出 TXT（默认存到输出文件夹）/ 分享 / 清空」+ 上次崩溃提示条 |
| 11 | 结果页 3 按钮（复制 / 导出为 TXT / 导出为 SRT），点哪个只导对应格式；输出文件夹可自选并持久生效，默认 `Download/ShengMo` | ✅ 单测通过（命名逻辑）/ 真机待验 | `OutputNamesTest` 3 个用例；`HomeScreen` 结果页仅 3 按钮、`HomeViewModel.export(ext)` 单格式落盘；`SettingsScreen` 输出文件夹选择/恢复默认；`OutputFolder` 默认 MediaStore `Download/ShengMo/` + SAF 持久授权 |
| 12 | 引擎与模型页两级结构；日志导出 TXT 默认存到同一输出文件夹 | ✅ 代码已实现 / 真机待验 | `ModelsScreen` 概览（引擎 / 模型 + 已就绪/未就绪）→ 引擎列表（点选即默认）/ 模型列表（下载/校验/重新释放/删除/设为默认/导入）+ 辅助模型；`LogScreen` 导出 TXT 走 `OutputFolder.saveText` |
| 13 | 引擎页可自主添加引擎并选择（含 Qwen3-ASR 及以后的引擎） | ✅ 单测通过（配置解析）/ Qwen3 模型已在云端用 sherpa-onnx 1.12.34 验证 / 真机待验 | `EngineJsonTest` 4 个用例；`EngineStore` + `assets/engine_catalog.json`（Qwen3-ASR）；`ModelsScreen`「添加引擎」页（推荐引擎 / 本地 JSON 导入）；`Qwen3Engine` 128 维特征；Python 1.12.34 用同一模型目录识别 `fast1.wav`（11.4s）输出正常中文，`raokouling.wav`/`noise2.wav` 同样通过 |
| 14 | 引擎与模型一级界面新增「API 转写」独立选项：可配置并调用 API 转写（OpenAI 兼容 / 通义千问 Qwen3-ASR），支持测试连接、设为当前引擎、多配置管理 | ✅ 单测通过（含本机 HTTP 模拟的真实请求往返）/ 真实公网 API 需有效密钥真机验证 | `ApiClientTest` 13 例（端点拼接、URL 校验、掩码、配置校验与 JSON 往返、WAV 头、OpenAI 响应/时间戳裁剪、Qwen 响应、错误映射、请求体构造）；`ApiClientHttpTest` 6 例（本机 `MiniHttpServer` 验证 Authorization、multipart 字段、verbose_json 降级 json、Qwen base64 WAV 往返、401 不重试并带服务端原因、500 重试 3 次、测试连接 1 秒音频）；`ModelsScreen` 一级第三张卡 + `ApiPage`/`ApiEditPage` |
| 15 | 空壳版 APK（不含模型）可正常安装，按需从仓库下载内置模型 | ✅ 单测通过（下载地址/哈希清单）/ 真机待验 | `tools/build_shell_apk.sh`；空壳 APK 37,217,878 字节，`assets/models/` 条目 0，versionCode 7 / 1.4.1-shell；`models.json` 5 个内置文件均带 `models-v1` Release 下载地址；`ModelManager.hasBundledAssets()` / `isAssetBacked()`；`ModelCatalogTest` 56 例全部通过 |

> 云端环境无法连接真机，因此第 2、3、9、10 项的"真机运行"需要你在红米 K70 上安装 APK 后确认；若发现问题，请用「设置 → 运行日志 → 导出 TXT」把日志发回，可按日志里的阶段与堆栈直接定位。

---

## 6. 上传到 GitHub

仓库内 `.gitignore` 已忽略 `build/`、`.gradle/`、`local.properties`、模型二进制（`app/src/main/assets/models/`）与 `tools/out/`；**按你的要求保留** `signing/shengmo-release.jks` 与 `keystore.properties` 入库。

仓库地址：<https://github.com/Yunzhi555/ShengMo>（`main` 分支）。

已发布的 Release：
- [`v1.4.1`](https://github.com/Yunzhi555/ShengMo/releases/tag/v1.4.1)：空壳版 APK（`ShengMo-v1.4.1-shell.apk`，约 37MB）与完整版 APK（`ShengMo-v1.4.1-release.apk`）
- [`models-v1`](https://github.com/Yunzhi555/ShengMo/releases/tag/models-v1)：空壳版按需下载的默认三件套模型文件（约 343MB）

```bash
git clone https://github.com/Yunzhi555/ShengMo.git
cd ShengMo
bash tools/fetch_models.sh      # 下载并校验默认三件套（约 340MB）
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleRelease
```

- **建议在 GitHub 仓库设置里选择 Private**（原因见 2.4 风险提示：仓库内含签名 keystore 与明文密码）。
- 仓库内不含模型二进制与 APK（体积超过 GitHub 限制）；克隆后先执行 `tools/fetch_models.sh`，APK 自行构建或从发布页下载。
- 如果 `git push` 提示文件过大：检查是否误提交了 `app/src/main/assets/models/`（`git rm -r --cached app/src/main/assets/models` 后重新提交）。

---

## 7. 已知限制与备注

1. **LID 模型体积** 98MB（Whisper tiny int8），大于需求文档的"约 30MB"，原因见第 3 节。
2. **Whisper 可选模型** 在部分音频上可能没有 token 时间戳（AAR 限制），此时自动退回 VAD 分段；SenseVoice 默认引擎始终使用 VAD 分段 + 标点切分。
3. **首次启动** 需要把 340MB 内置模型从 APK 复制到应用私有目录，视闪存速度约需数秒到十几秒，期间首页引擎状态显示「释放中 xx%」。
4. **APK 体积约 358MB**，主要来自内置模型（SenseVoice 228MB + LID 98MB）与 sherpa-onnx 原生库（约 25MB）。
5. **Python 对照脚本** `tools/reference_pipeline.py` 使用 sherpa-onnx 官方 Python 包（当前 2.x），与 App 内 AAR 1.12.34 的封装略有差异，仅用于对照识别内容与时间轴是否合理，不要求逐字节一致。
6. **`extractNativeLibs=false`** 由 AGP 根据 `useLegacyPackaging=false` 自动写入清单，无需在 `AndroidManifest.xml` 手写。
7. **API 转写按 VAD 段逐段请求**（每段 ≤30 秒）：时间轴能对齐 VAD 段、也满足 Qwen3-ASR 的单次限制，但长音频会产生较多次请求（约每小时 100+ 次），受服务商限流与计费影响；后续如需更快可在 `ApiClient` 内合并多段为 ≤5 分钟的大块（会牺牲部分 VAD 边界精度）。
8. **API 模式下音频会上传到所配置的第三方接口**，请确认隐私要求；API Key 以明文保存在应用私有 `SharedPreferences("sm_api")`（未 root 设备上其他应用无法读取，不参与备份），不提供加密存储。
9. **空壳版首次使用需联网下载模型**（约 343MB，来自本仓库 `models-v1` Release）；下载完成后完全离线。空壳版与完整版同签名、同 versionCode，可互相覆盖安装；整机/应用数据清除后需重新下载。
10. **通义千问 Qwen3-ASR 预设地址**为 `https://dashscope.aliyuncs.com/compatible-mode/v1`；若控制台给出带业务空间 ID 的专属域名（`https://<空间ID>.cn-beijing.maas.aliyuncs.com/compatible-mode/v1`），在编辑页整段替换 Base URL 即可。

---

## 8. 许可

本仓库代码以 Apache-2.0 发布（见 `LICENSE`，可按你的需要替换）。使用的第三方组件：sherpa-onnx（Apache-2.0）、SenseVoice（MIT）、Silero VAD（MIT）、Whisper（MIT）、AndroidX/Compose/Room（Apache-2.0）、Kotlin/kotlinx.coroutines（Apache-2.0）。
