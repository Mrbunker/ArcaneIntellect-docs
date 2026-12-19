# 本地 AI 功能技术方案

> 范围：全本地推理（翻译 + 语音识别）、模型按需下载与设备优选推荐、自动翻译 Feed 标题 / 详情页标题与文件名 / ASR 产出内容。
> 状态：设计稿 v2（已按 2026-12-19 评审意见修订） · 日期：2026-12-19
> 代码基线：`main`，包名 `com.arcaneintellect.app`，minSdk 28 / targetSdk 36，v0.5.7

---

## 0. 决策摘要

| # | 决策项 | 结论 |
|---|---|---|
| D1 | 推理位置 | **全部本地**。除下载模型外，AI 功能不产生任何网络请求；音频与文本不出设备 |
| D2 | 翻译运行时 | **llama.cpp（≥ b12343，含 `qwen35` / `hunyuan-dense` 支持，M0 锁定 commit）+ GGUF 多模型目录**：`Qwen3.5-0.8B Q4_0`（官方 ggml-org，563MB，默认）/ `Qwen3.5-0.8B Q8_0`（834MB）/ `Qwen3.5-2B UD-Q4_K_XL`（Unsloth，1.34GB，高质量）/ `Qwen3.5-4B Q4_K_M`（官方，3.03GB，16GB 旗舰专属）/ `Qwen3-0.6B`、`Qwen3-1.7B`（轻量 / 兼容回退）/ `Hy-MT3-1.8B Q4_K_M`（腾讯混元专用翻译模型，1.35GB，日语短句质量优先推荐），详见 §4.1 |
| D3 | 语音识别运行时 | **sherpa-onnx + SenseVoice-Small int8（默认，约 229MB）+ Dolphin Base CTC int8（约 105MB，超轻量备选）+ Silero VAD（629KB，随 APK）** |
| D4 | 模型分发 | **不随 APK**。内置模型目录 + 应用内下载（主源 + 国内镜像，可断点续传、SHA-256 校验，链接固定 revision），翻译模型支持本地 GGUF 导入；下载源见 §4.1.1 |
| D5 | 设备优选推荐 | 数据驱动的规则评分（总内存、位数、低内存标记），**不跑 benchmark**；模型清单自带内存门槛，规则可随目录数据调整 |
| D6 | 自动翻译范围 | ① Feed 流作品标题；② 详情页标题；③ 详情页文件名；④ 播放器顶栏标题与曲目列表；⑤ 已有字幕文件（LRC/VTT/SRT/ASS/内嵌）的逐行翻译；⑥ ASR 产出的内容。标题与文件名可**一键切回原文**；目标语言仅简体中文（`zh-Hans`） |
| D7 | 显示与存储分离 | 译文存独立 AI 缓存（`filesDir/ai/`），**不改写** `WorkMetaStore` / `TrackTreeStore` / `Track` / `LyricsStore` 等原始数据；仅在显示层做映射 |
| D8 | 引擎隔离 | 推理跑在 **`:ai` 独立进程**（Service + AIDL）。native 崩溃 / 大内存分配不会拖垮播放器，系统也可单独回收 |
| D9 | 调度 | 单通道串行、可见优先、短文本批处理；热/内存不足时自动降级；应用启动不加载模型 |
| D10 | 兼容性 | 仅 `arm64-v8a`；无新增运行时权限；非 AI 功能完全不依赖本模块（模型未安装时行为与现版本一致） |
| D11 | 自动识别无字幕曲目 | 设置项**默认关**；**任一 ASR 模型下载安装完成时自动打开**（用户手动关闭过则不再自动打开）。只对正在播放的曲目触发 |

---

## 1. 目标与非目标

### 1.1 目标

1. 用户不配置任何 Key、不联网也能使用翻译与语音识别。
2. 用户在设置里**自选**要下载的模型；应用按设备性能给出「首推 / 可流畅 / 可用偏慢 / 不可用」的明确标注与默认排序。
3. Feed 标题、详情页标题、详情页文件名、播放器顶栏与曲目列表在有译文时自动显示译文；用户可一键切回原文；已有字幕文件的台词逐行自动翻译；无译文/无模型时退回原文，不阻塞界面。
4. 没有字幕文件的曲目，可用本地 ASR 生成带时间轴的字幕，生成后自动翻译，直接进入现有字幕页 / 悬浮窗字幕 / 播放页字幕链路；下载 ASR 模型后「自动识别无字幕曲目」默认自动打开。
5. 现有播放、字幕解析、缓存、隐私模式等行为不回归；冷启动耗时不受影响。

### 1.2 本期不做（预留）

- 作品简介、社团名、声优名的翻译（标签与声优在现有字典中已有 `zh` 字段，见 `Tag.displayName` / `NamedItem.displayName`）。
- 简体中文之外的目标语言（繁体、英文等；数据结构保留 `targetLang` 字段）。
- 整部作品的批量预翻 / 批量 ASR（长时间满载会降频发热，默认不做）。
- 云端 API、在线模型、账号配额、译文同步。
- 实时边播边识别（流式同传）。
- ASR 模型（多文件 ONNX）的本地导入（v1 仅翻译模型支持本地 GGUF 导入）。
- 模型热更新（目录先内置在 APK 中；`AiModelCatalog` 的格式预留将来从服务端拉取的能力）。
- 32 位设备与模拟器运行 native 引擎（AI 功能整体不可用，界面给出说明）。

---

## 2. 技术选型

### 2.1 运行时与模型

| 能力 | 运行时 | 模型 | 量化 / 体积 | 说明 |
|---|---|---|---|---|
| 翻译（默认） | llama.cpp（自编 JNI，arm64；≥ b12343） | `Qwen3.5-0.8B` | Q4_0 GGUF，563MB（另有 Q8_0 834MB） | 官方 ggml-org 转换；8 Gen 2 预计 30–50 tok/s |
| 翻译（高质量） | 同上 | `Qwen3.5-2B` | UD-Q4_K_XL GGUF，1.34GB | Unsloth 动态量化；8 Gen 2 约 10–16 tok/s |
| 翻译（旗舰） | 同上 | `Qwen3.5-4B` | Q4_K_M GGUF，3.03GB | 官方 ggml-org；16GB 旗舰专属，约 5–8 tok/s |
| 翻译（轻量/兼容） | 同上 | `Qwen3-0.6B` / `Qwen3-1.7B` | Q4_0 429MB / Q4_K_M 1.28GB | 老机超轻量 / `qwen35` 回退 |
| 翻译（专用/质量优先） | 同上 | `Hy-MT3-1.8B`（腾讯混元，`hunyuan-dense` 架构） | Q4_K_M GGUF，1.35GB | 102 语种专用翻译；日语短句回归 8/12 通过（Qwen3.5-0.8B 为 1/12），12GB+ 设备推荐 |
| 语音识别（默认） | sherpa-onnx（离线识别器 + VAD） | `SenseVoice-Small` | int8 ONNX 239MB + `tokens.txt` 316KB | 中/英/日/韩/粤，带 token 时间戳；老机 RTF 约 0.06 |
| 语音识别（轻量） | 同上 | `Dolphin Base CTC` | int8 ONNX 104MB + `tokens.txt` 505KB | 40+ 语种、含日语与中文方言；超轻量备选 |

**为什么用 Qwen3.5 而不是 Qwen3**：Qwen3.5-0.8B / 2B / 4B 是同尺寸的下一代模型（Apache-2.0），采用混合 Gated DeltaNet + attention 架构，只有 1/4 层保留增长的 KV 缓存，2B / 4B 的 KV 开销远低于 Qwen3-1.7B；WMT24++ 多语翻译基准 0.8B→2B→4B 逐级提升（官方卡：27.2 / 45.8 / 66.6，思考模式口径），足够覆盖「小而快 → 高质量 → 旗舰」三档。**待验证**：`qwen35` 架构需 llama.cpp 支持（第三方实测提示需 `b12343` 或更新，M0 锁定一个具体版本 commit 并实测 0.8B/2B/4B 三个文件）。**回退**：若固定版本不支持 `qwen35` 或速度不达标，把 `qwen3.5-*` 标灰，默认切到 `Qwen3-1.7B Q4_K_M`（官方 ggml-org，1.28GB），代码不变，只换 `AiModelCatalog` 配置。

**为什么加 Hy-MT3**：Hy-MT3 是腾讯混元第三代多语翻译模型（`hunyuan-dense` 架构，102 语种，Apache-2.0），作为**专用翻译模型**与通用小模型并存。仓库 `evaluation/` 的 12 条日语短句（Tatoeba，CC BY 2.0 FR）回归显示：Hy-MT3-1.8B Q4_K_M 通过 8/12，Qwen3.5-0.8B Q4_0 仅 1/12（后者多次错译施受关系、量词与否定）。因此 12GB+ 设备的翻译质量优先推荐 Hy-MT3，求快仍用 Qwen3.5-0.8B。Hy-MT3 走**单段翻译提示词**（`AiPrompt.hyMtUserPrompt` / `parseHyMt`，`top_p=0.6`），标题不套本地短语规则而由模型整体翻译；其余模型沿用编号批量的字幕提示词。该模型已在 Android 11 arm64 模拟器上用随库 `.so` 完成 `nativeLoad/nativeGenerate/nativeFree` 兼容性验证（见任务仓库 `BUILD-INFO.txt`），小样本结果仅供版本回归，真机耗时与准确率待单独测量。

**为什么 ASR 不用 Qwen 系**：Qwen3-ASR 0.6B 的 ONNX int8 包约 1.9GB、RTF 约 0.5 以上，体积与耗时都不适合手机端；SenseVoice 在 1/8 体积下 RTF 约 0.06 且自带时间戳，是端侧离线字幕的事实选择。

**为什么翻译用 llama.cpp 而不是 LiteRT / ONNX GenAI**：GGUF 生态与 Qwen3.5 官方量化最全、社区验证最多；运行时只做一件事（文本生成），接口稳定；`llama_chat_apply_template` 可直接读取 GGUF 内嵌对话模板。

### 2.2 关键约束：Qwen3.5 的 thinking 模式必须关闭

Qwen3.5 仍带思考模式（0.8B 默认关，2B 默认开），开启时 2B 会对简单问题思考数千 token。移动端必须显式关闭：

- 调用模板时传 `enable_thinking=false`（llama.cpp 的 `chat_template_kwargs` 等价参数），并在提示末尾追加 `/no_think` 作为双保险；
- 解析输出前剥掉可能残留的 `<think>…</think>`；若剥完为空则视为失败重试。

### 2.3 许可

| 组件 | 许可 | 处置 |
|---|---|---|
| Qwen3.5-0.8B / 2B / 4B、Qwen3-0.6B / 1.7B | Apache-2.0 | 模型下载确认弹窗展示许可名与链接；`assets/licenses/` 补声明 |
| Hy-MT3-1.8B GGUF（腾讯混元） | Apache-2.0（官方 GGUF 仓库 `tencent/Hy-MT3-1.8B-GGUF` @ `02969629` 标注） | 同上；设置页署名「腾讯混元」，下载弹窗展示仓库 LICENSE.txt 链接 |
| Dolphin Base | Apache-2.0 | 同上 |
| Unsloth Qwen3.5-2B 量化 | Apache-2.0（跟随基础模型） | 注明量化方 Unsloth 与基础模型 |
| SenseVoice-Small | 以所下载仓库的 LICENSE 为准（HF 仓库 LICENSE 仅 71 字节，M0 下载时核对；如为 FunASR Model License 则保留署名与声明） | 保留模型名与版权声明，`assets/licenses/LICENSE-SenseVoice.txt` |
| sherpa-onnx / onnxruntime | Apache-2.0 / MIT | 同上 |
| llama.cpp | MIT | 同上 |
| Silero VAD | 发布页许可（需核对后落文案，通常为 MIT） | 随包 assets 内需附带许可文本与出处 |

---

## 3. 总体架构

### 3.1 分层

```
┌──────────────────────────── UI 层（Compose / View）────────────────────────────┐
│ AiSettingsScreen   标题/文件名显示解析   字幕空态「AI 生成字幕」   原/译 切换   │
└───────────────▲────────────────────────────────────────────▲──────────────────┘
                │ StateFlow（revision / 状态）                 │ 请求
┌───────────────┴────────────────────────────────────────────┴──────────────────┐
│ 应用数据层 data/ai                                                             │
│  AiPrefs · AiDeviceProfile · AiModelCatalog · AiModelStore/Downloader          │
│  AiTextStore（标题/文件名译文）  AiLyricsStore（ASR 字幕）  AiLyricsTextStore（字幕译文） │
│  AiTranslateScheduler（去重/批量/优先级/重试）  AiAsrCoordinator（进度/取消）  │
│  AiAudioDecoder（MediaCodec → 16k PCM）  AiLang/AiPrompt（纯函数）             │
└───────────────┬───────────────────────────────────────────────────────────────┘
                │ AiEngineClient（绑定 + AIDL，序列化调用）
┌───────────────▼───────────────────────── :ai 进程 ────────────────────────────┐
│  AiEngineService：模型生命周期（加载/卸载）、单通道执行队列、热状态、取消      │
│  LlamaBridge（JNI）── libllama.so        SherpaBridge（JNI）── libsherpa-*.so │
└───────────────────────────────────────────────────────────────────────────────┘
```

数据流：

```mermaid
flowchart LR
    subgraph 翻译
        A[WorkCard / 详情页 / FileTreeRow<br/>可见即入队] --> B[AiTranslateScheduler<br/>去重 · 批处理]
        B --> C[AiEngineClient] --> D[":ai · LlamaBridge · Qwen3.5"]
        D --> E[AiTextStore / AiLyricsTextStore]
        E --> F[显示解析器<br/>译文/原文]
    end
    subgraph ASR
        G[字幕空态 · 用户点击<br/>或自动模式] --> H[AiAudioDecoder<br/>本地/缓存/远程 → 16k PCM]
        H --> I[AiEngineClient] --> J[":ai · SherpaBridge<br/>VAD + SenseVoice"]
        J --> K[AiLyricsStore<br/>原始行 + 时间戳]
        K --> L[AiTranslateScheduler 翻译每行]
        L --> K
        K --> M[LyricsLoader 兜底<br/>字幕页 / 悬浮窗]
    end
```

### 3.2 进程模型

- 新增 `AiEngineService`，`android:process=":ai"`，`exported=false`。主进程通过 `bindService` 获取 `IAiEngine` 代理；**模型权重只存在于 `:ai` 进程**，播放器进程内存不受影响。
- 两个进程同属一个 uid，文件系统互通：主进程把解码好的 PCM 写到 `cacheDir/ai/pcm/<hash>.pcm`，把路径交给 `:ai` 读取即可，无需传大数组。
- `:ai` 内所有推理串行执行（单线程执行器 + 互斥）；Binder 线程池并发进来也只排队。同一时刻只允许一个翻译模型 + 一个 ASR 模型驻留；切换翻译模型先释放旧的。
- 首次调用会有一次进程拉起 + `dlopen` 的数百毫秒开销；在「进入 AI 设置页 / 播放器打开」时提前 `bind`（不加载模型）即可掩盖。
- 若首版求快可先做同进程实现：`AiEngine` 接口按跨进程边界设计（只传路径、字符串、基本类型），后续平移到 `:ai` 时调用点不变。

`IAiEngine` 接口（`app/src/main/aidl/com/arcaneintellect/app/data/ai/IAiEngine.aidl`）：

```aidl
interface IAiEngine {
    // 翻译：同步返回，与入参等长；失败/跳过项用 "" 占位（调用方保留原文）。
    // 首次调用自动加载 modelId；线程安全（内部串行）。
    String[] translate(String modelId, String targetLang, String[] items);

    // 语音识别：异步。pcmPath 为 16kHz / 16bit / mono 原始 PCM。返回 jobId（>0）。
    int startTranscribe(String modelId, String pcmPath);
    // 轮询：{"state":"running|done|error","progress":0..100,"message":"",
    //        "lines":[[startMs,"text"],...]} ；lines 为已完成的部分结果，done 后为全量
    String pollTranscribe(int jobId);
    void cancelTranscribe(int jobId);

    // 释放指定模型；空串释放全部（内存回收）
    void release(String modelId);
}
```

### 3.3 新增 / 改动文件清单

**新增：**

| 路径 | 职责 |
|---|---|
| `data/ai/AiModelCatalog.kt` | 内置模型清单（`AiModelSpec` / `AiModelFile`），纯数据 |
| `data/ai/AiModelStore.kt` | 安装状态、目录布局、校验、删除、本地导入 |
| `data/ai/AiModelDownloader.kt` | 下载（Range 续传）、进度、取消、Wi-Fi 策略 |
| `data/ai/AiDeviceProfile.kt` | 设备信息采集 + 分档 + 模型适配标签/排序（纯函数可测） |
| `data/ai/AiPrefs.kt` | AI 总开关、显示原文开关、自动翻译标题与文件名、自动翻译字幕、自动识别（含 `autoAsrUserOff` 标记）、仅 Wi-Fi 自动识别、Wi-Fi 下载、目标语言（固定 `zh-Hans`） |
| `data/ai/AiTextStore.kt` | 标题/文件名译文缓存（磁盘 + 内存快照 + `revision`） |
| `data/ai/AiLyricsStore.kt` | ASR 字幕（原始行 + 时间戳）持久化与增量更新 |
| `data/ai/AiLyricsTextStore.kt` | 字幕译文缓存（已有字幕文件与 ASR 字幕共用，按行索引 + 原文校验，磁盘 + `revision`） |
| `data/ai/AiTranslateScheduler.kt` | 翻译队列：去重、批处理窗口、优先级、重试、失败冷却 |
| `data/ai/AiAsrCoordinator.kt` | ASR 流程编排：取音频 → 解码 → 识别 → 落库 → 翻译，状态机/进度/取消 |
| `data/ai/AiAudioDecoder.kt` | `MediaExtractor` + `MediaCodec` → 16k mono PCM；远程先下临时文件 |
| `data/ai/AiLang.kt` | `needsTranslation()` 等语言判断纯函数 |
| `data/ai/AiPrompt.kt` | 批量翻译 prompt 构建、输出解析、术语/规则（纯函数） |
| `data/ai/engine/AiEngineClient.kt` | Service 绑定、AIDL 封装、协程桥接、空闲释放 |
| `data/ai/engine/AiEngineService.kt` | `:ai` 进程内的服务实现与队列 |
| `data/ai/engine/LlamaBridge.kt` / `SherpaBridge.kt` | JNI 声明与薄封装 |
| `app/src/main/aidl/.../IAiEngine.aidl` | 跨进程接口 |
| `app/src/main/jniLibs/arm64-v8a/*.so` | 预编译 native 库（见 §10） |
| `ui/screen/settings/AiSettingsScreen.kt` | AI 设置页（模型管理、推荐、开关、存储、许可） |
| `ui/component/AiTitle.kt` | `rememberAiWorkTitle` / `rememberAiNodeName` 等显示解析 Composable |
| `assets/licenses/LICENSE-Qwen3.txt` 等 | 新模型与运行时的许可文本 |
| `tools/native/`（脚本 + README） | 记录 llama.cpp / sherpa-onnx 固定版本与 `.so` 构建方法 |

**改动：**

| 文件 | 改动 |
|---|---|
| `ArcaneIntellectApplication.kt` | 仅 `AiPrefs.init(this)`、`AiModelStore.init(this)`、`AiEngineClient.attach(this)`（轻量）；**不加载模型** |
| `ui/component/WorkCard.kt` | `WorkCard.displayTitle`、`WorkRowCard` 的标题改走解析器；`LaunchedEffect(work.id, work.title)` 触发入队 |
| `ui/component/FileTree.kt` | `FileTreeRow` 名称改走解析器（保留原扩展名）；可见行入队 |
| `ui/screen/detail/DetailScreen.kt` | 标题/副标题走解析器；标题行增加「原/译」切换按钮；「播放列表 / 文件树」两个 tab 的分组名与文件名都走解析器 |
| `ui/screen/player/PlayerScreen.kt` | 顶栏标题、播放列表行、文件树行与曲目列表名走解析器；防社死 masking 优先于译文 |
| `ui/screen/lyrics/LyricsPreviewScreen.kt` | 无字幕占位态增加「用本地 AI 识别字幕」按钮/进度；订阅 `AiLyricsStore.revision` / `AiLyricsTextStore.revision` 刷新；已有字幕时按可见行请求翻译、显示 AI 译文 |
| `player/LyricsOverlay.kt` | AI 字幕或 AI 译文就绪后重新载入当前字幕；订阅 `AiLyricsTextStore.revision` 做当前行 ±N 行翻译入队与刷新（无按钮） |
| `data/lyrics/LyricsLoader.kt` | 文件字幕为 `None` 时兜底读取 AI 字幕（`sourceTitle = "AI 识别"`）；新增单曲失效接口 |
| `ui/screen/settings/SettingsScreen.kt` | 设置主页新增「本地 AI」入口卡（图标 `ic_ai_fluent.xml`，新矢量） |
| `ui/navigation/AppNavigation.kt` | 新增 `Routes.SETTINGS_AI = "settings/ai"` 及 composable |
| `data/cache/CacheManager.kt` | 新增 `Kind.AI_TEXT`、`Kind.AI_LYRICS`（统计与清除；模型目录不在此列） |
| `AndroidManifest.xml` | 注册 `.data.ai.engine.AiEngineService`（`process=":ai"`、`exported=false`） |
| `app/build.gradle.kts` + `libs.versions.toml` | `ndk.abiFilters += "arm64-v8a"`（见 §10）；`packaging.jniLibs`；如需 `buildFeatures.aidl = true` |
| `proguard-rules.pro` | JNI 类与方法 keep：`-keepclasseswithmembernames class * { native <methods>; }` 及桥接类 |
| `app/src/test/...` | 新增 §12 所列单测 |

**明确不改**：`Models.kt` 的 `Work` / `Track` 字段、`WorkMetaStore`、`TrackTreeStore`、`AudioController` 的播放链路、`LyricsStore` 现有文件格式、`TagDictionary` 等。

---

## 4. 模型管理

### 4.1 模型清单（`AiModelCatalog`）

```kotlin
enum class AiModelKind { TRANSLATION, ASR }
enum class AsrModelType { SENSE_VOICE, DOLPHIN }   // 决定 SherpaBridge 用哪种配置（M3 先接 SENSE_VOICE）

data class AiModelFile(
    val name: String,        // 保存到模型目录的相对文件名，如 "model.gguf"
    val sizeBytes: Long,
    val sha256: String,      // 取自 HF LFS 元数据；tokens.txt 等小文件在 M1 计算后写入
    val urls: List<String>   // 主源在前，镜像在后；HF 链接固定 revision（commit hash），避免上游更新导致校验失败
)

data class AiModelSpec(
    val id: String,                   // "qwen3.5-0.8b-q4"
    val kind: AiModelKind,
    val asrType: AsrModelType? = null,
    val name: String,                 // "Qwen3.5 0.8B · Q4_0"
    val summary: String,              // 一句话说明（体积/定位/速度）
    val version: Int,                 // 清单变更 +1，旧安装视为失效
    val files: List<AiModelFile>,
    val minRamGb: Int,                // 低于此值禁止下载（BLOCKED）
    val recommendedRamGb: Int,        // 达到即为可流畅运行；介于两者为「可用偏慢」
    val isDefault: Boolean = false,   // 每类仅一个：标「推荐」并置顶
    val licenseName: String,
    val licenseUrl: String,
    val promptVersion: Int = 0        // 仅翻译模型：译文缓存失效用
)
```

**翻译模型**（llama.cpp / GGUF，安装为 `model.gguf`；只取纯文本权重，不下载 `mmproj-*.gguf` 视觉文件）：

| id | 模型 · 量化 | 文件大小 | minRam / recRam | 定位 |
|---|---|---|---|---|
| `qwen3.5-0.8b-q4` | Qwen3.5-0.8B Q4_0（ggml-org 官方转换） | 563,036,064 B（约 563MB） | 6 / 8GB | **默认推荐**；8 Gen 2 约 30–50 tok/s |
| `qwen3.5-0.8b-q8` | Qwen3.5-0.8B Q8_0（同上） | 833,590,240 B（约 834MB） | 8 / 12GB | 小模型高保真版，质量略好、速度略慢 |
| `qwen3.5-2b-ud-q4` | Qwen3.5-2B UD-Q4_K_XL（Unsloth 动态量化） | 1,339,752,704 B（约 1.34GB） | 8 / 12GB | **高质量推荐**；8 Gen 2 约 10–16 tok/s，整首 30 行约 45–55s |
| `qwen3.5-4b-q4` | Qwen3.5-4B Q4_K_M（ggml-org 官方转换） | 3,032,091,584 B（约 3.03GB） | 16 / 16GB | **16GB 旗舰专属 · 极致质量**；8 Gen 2 约 5–8 tok/s，一首字幕 2–3 分钟，UI 标注「很慢，仅建议离线高质量场景」 |
| `qwen3-0.6b-q4` | Qwen3-0.6B Q4_0（ggml-org） | 428,970,080 B（约 429MB） | 4 / 6GB | **超轻量 / 老机**；质量有限但最快，必须 `/no_think` |
| `qwen3-1.7b-q4` | Qwen3-1.7B Q4_K_M（ggml-org） | 1,282,439,264 B（约 1.28GB） | 8 / 12GB | **旧架构兼容回退**（`qwen35` 不可用时的替代），质量介于 0.8B 与 2B 之间 |
| `hy-mt3-1.8b-q4` | Hy-MT3-1.8B Q4_K_M（腾讯混元，`hunyuan-dense`） | 1,348,432,160 B（约 1.35GB） | 8 / 12GB | **专用翻译 · 质量优先推荐**；日语短句回归 8/12，单段提示词 + `top_p=0.6`，12GB+ 设备优先 |

**ASR 模型**（sherpa-onnx / ONNX；Silero VAD 随 APK 内置，不单独下载）：

| id | 模型 | 文件大小 | minRam / recRam | 定位 |
|---|---|---|---|---|
| `sensevoice-small-int8` | SenseVoice-Small int8 | `model.int8.onnx` 239,233,841 B（约 228MB）+ `tokens.txt` 315,894 B | 4 / 6GB | **默认推荐**；中英日韩粤 + 音频事件，带 token 时间戳 |
| `dolphin-base-int8` | Dolphin Base CTC int8（40+ 语种 / 中文方言，含日语） | `model.int8.onnx` 103,729,802 B（约 99MB）+ `tokens.txt` 504,662 B | 4 / 6GB | **超轻量备选**；约为 SenseVoice 的 43% 体积，识别质量以 M3 真机实测为准 |

- `isDefault` 决定「推荐」角标与排序，每类唯一。上表字节数、SHA-256 均来自 2026-12-19 Hugging Face API 的 LFS 元数据（见 §4.1.1），`tokens.txt` 等非 LFS 小文件的 SHA-256 在 M1 落目录常量时计算。
- 许可：Qwen3.5 / Qwen3 / Hy-MT3 / Dolphin 为 Apache-2.0；SenseVoice 以下载仓库 LICENSE 为准（FunASR 模型许可，保留署名，随 `assets/licenses/` 附带）。
- Hy-MT3 走独立提示词分支：`AiTranslateScheduler.translateWithModel` 对 `hy-mt3-1.8b-q4` 用 `hyMtUserPrompt` 单段翻译、逐条生成（`AiEngineService` 采样 `top_p=0.6`），标题不套本地短语规则（模型整体翻译更准）；其余模型沿用编号批量字幕提示词。
- 回退：M0 若固定版本 llama.cpp 不支持 `qwen35`，把 `qwen3.5-*` 标灰提示「当前版本暂不支持」，默认改为 `qwen3-1.7b-q4`，不删条目。
- 首页/详情页的普通用户只看到「推荐 / 高质量 / 16GB 旗舰专属 / 超轻量」四档标签，不出现参数黑话；`qwen3-1.7b-q4` 标注「兼容备选」。

#### 4.1.1 下载源（2026-12-19 已核对）

源策略：每个文件 2–3 个 URL（主源 → 国内镜像 → 备用），下载器按序尝试。HF 主源与 hf-mirror 都**固定 `revision`（commit hash）**，SHA-256 取 LFS 元数据，上游更新不会改变校验值；`hf-mirror.com` 已验证可按同路径访问 HF（含 API 与 `resolve/<revision>/<file>`）。Qwen 官方未发布 Qwen3.5 的 GGUF 仓库（`Qwen/Qwen3.5-0.8B-GGUF` 不存在），官方源是 llama.cpp 团队的 `ggml-org`；`ggml-org/Qwen3.5-2B-GGUF` 也不存在，2B 用 Unsloth 的动态量化。

**翻译模型**（HF 主源 + `hf-mirror.com` 同路径镜像；单文件直链，无需解压）

| 模型 | HF 仓库 @ revision | 文件 | SHA-256（LFS） |
|---|---|---|---|
| Qwen3.5-0.8B Q4_0 | `ggml-org/Qwen3.5-0.8B-GGUF` @ `1c0b5292de5ccd62235595d1557c0d70d46c3d9d` | `Qwen3.5-0.8B-Q4_0.gguf` | `57d1997790d1744fba5b40a7317df71ea5e2acee28c47e78f0cce39c0703f8cf` |
| Qwen3.5-0.8B Q8_0 | 同上 | `Qwen3.5-0.8B-Q8_0.gguf` | `49738991d8d1441056f9048043a518bf61ff8c83bb51eed9b621358f7797da30` |
| Qwen3.5-4B Q4_K_M | `ggml-org/Qwen3.5-4B-GGUF` @ `8d43d974efc48399cb58957ad49c8b26bf5a109c` | `Qwen3.5-4B-Q4_K_M.gguf` | `217002fa8008ef4fc6d548353a3aebef055a96e6ff8e0e2c0953ef8254a89c14` |
| Qwen3-0.6B Q4_0 | `ggml-org/Qwen3-0.6B-GGUF` @ `afe8ad3577aa22500b3cd1c880f153b3b0e1cae8` | `Qwen3-0.6B-Q4_0.gguf` | `da2572f16c06133561ce56accaa822216f2391ef4d37fba427801cd6736417d4` |
| Qwen3-1.7B Q4_K_M | `ggml-org/Qwen3-1.7B-GGUF` @ `daeb8e2d528a760970442092f6bf1e55c3b659eb` | `Qwen3-1.7B-Q4_K_M.gguf` | `d2387ca2dbfee2ffabce7120d3770dadca0b293052bc2f0e138fdc940d9bc7b5` |
| Qwen3.5-2B UD-Q4_K_XL | `unsloth/Qwen3.5-2B-GGUF` @ `f6d5376be1edb4d416d56da11e5397a961aca8ae` | `Qwen3.5-2B-UD-Q4_K_XL.gguf` | `0af96165ea615bea39a04118d63f0b6d35908aea850ee4a51aa6151d851b8b35` |
| Hy-MT3-1.8B Q4_K_M | `tencent/Hy-MT3-1.8B-GGUF` @ `02969629feae5b30a9c084179517a5de188f8862` | `Hy-MT3-1.8B-Q4_K_M.gguf` | `bae6e591103654ff43ef0de7d1492f6e6df1f955505f6bb2cc52e86fc399a942` |

URL 模板：`https://huggingface.co/<repo>/resolve/<revision>/<file>`（镜像：`https://hf-mirror.com/<repo>/resolve/<revision>/<file>`）。
例：`https://huggingface.co/ggml-org/Qwen3.5-0.8B-GGUF/resolve/1c0b5292de5ccd62235595d1557c0d70d46c3d9d/Qwen3.5-0.8B-Q4_0.gguf`
Unsloth 仓库的第三源（ModelScope / gitcode hf_mirrors 转存）在 M1 核实直链与哈希一致后再补入目录。

**ASR 模型**（ModelScope 主源，国内直连；huggingface.co / hf-mirror.com 备源；GitHub release 兜底）

| 模型 | ModelScope 仓库（已核实） | HF 仓库 @ revision | 文件与 SHA-256 |
|---|---|---|---|
| SenseVoice-Small int8 | `pengzhendong/sherpa-onnx-sense-voice-zh-en-ja-ko-yue` | `csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17` @ `2365baeacb507f821a0c8120fcee3d484dba7a07` | `model.int8.onnx` → `c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51`；`tokens.txt`（SHA-256 于 M1 计算） |
| Dolphin Base int8 | `csukuangfj/sherpa-onnx-dolphin-base-ctc-multi-lang-int8-2025-04-02` | `csukuangfj/sherpa-onnx-dolphin-base-ctc-multi-lang-int8-2025-04-02` @ `1f3a53d0ecf658f8b0974e2cfde368eee40732fa` | `model.int8.onnx` → `a3aa46c97f3f60f135ff949793cb05fabe7a0b3c484dc2e3cc699d354ee11b76`；`tokens.txt`（SHA-256 于 M1 计算） |

URL 模板：ModelScope `https://www.modelscope.cn/models/<repo>/resolve/master/<file>`；HF `https://huggingface.co/<repo>/resolve/<revision>/<file>`；镜像 `https://hf-mirror.com/<repo>/resolve/<revision>/<file>`。兜底：GitHub `https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/<模型目录>.tar.bz2`（仅作人工下载/核对，App 内不下载 tar.bz2，避免引入 bzip2 解压依赖）。
M1 必须对每个直链做一次真实 `HEAD/GET Range` 实测（尤其 ModelScope 直链与模型文件名），结果写入目录常量；下载器单测用临时文件造假数据，不依赖外网。

**VAD**：`silero_vad.onnx`（k2-fsa 导出 16kHz 版，约 629KB）**随 APK 放入 `assets/vad/`**，不进入模型目录、不需要下载；来源 `https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx`，许可与署名写入 `assets/licenses/`。

**其他来源结论**
- 日语专精的 ReazonSpeech Zipformer 暂不纳入：官方只发 `.tar.bz2`（Android 无内置 bzip2，需额外解压库），HF 无官方单文件仓库、镜像仅社区转存。若 M0 实测 SenseVoice 日语不达标，再以单文件源单独评估。
- Whisper / Qwen3-ASR：体积或日语效果不及 SenseVoice，不纳入首批。
- 目录先硬编码在 APK（离线可用）；`version` 字段与将来远端下发兼容。

### 4.2 存储布局

```
filesDir/ai/
  models/<modelId>/                 # 用户数据：不随「清除缓存」被删，只能在 AI 设置页删除
    model.gguf | model.int8.onnx | tokens.txt
    installed.json                  # { id, version, installedAt, files:[{name,size,sha256}] }
    *.part                          # 下载中的临时文件（续传用）
  cache/
    text/<hostKey>/<workKey>.json   # 每个作品一份：标题 + 文件名的译文
    lyrics/<hostKey>/<workKey>__<trackHash>.json  # 每个曲目一份：已有字幕文件（及 ASR 字幕）的逐行译文
    pcm/<trackHash>.pcm             # ASR 解码临时文件（任务结束/取消即删）
  lyrics/<workKey>__<trackHash>.json  # AI 生成的字幕（原始行 + 时间戳）
```

- `hostKey`：对 `AppPrefs.host` 取短哈希（避免 URL 字符做文件名）；`workKey` 与 `LyricsStore` 一致：优先 `sourceId`（RJ 号），否则 `w<workId>`；`trackHash` 取 `track.path` 的 SHA-256 前 16 字节（与 `LyricsStore` 命名法一致）。ASR 生成字幕的存储路径不含 `hostKey`（现有 `LyricsStore` 也不含）。
- 所有 JSON 写入走「写 `.tmp` → `rename`」，与 `CacheFiles` / `LyricsStore` 一致；解析失败按空处理，不崩溃。
- 存储位置选 `filesDir` 而非 `cacheDir`：译文与 ASR 结果重算代价高，不能被系统清缓存误删；「清除 AI 缓存」由设置页显式提供（并注册进 `CacheManager`）。模型目录属于用户主动下载的数据，类似已下载作品，不进 `CacheManager` 清单。

### 4.3 下载、校验、导入、删除

- **下载**：`AiModelDownloader` 独立实现（不复用面向作品的 `DownloadManager`，后者绑定 `DownloadManifest` / 作品目录语义）。逐个文件：`Range: bytes=<已下载>-` 续传到 `.part` → 全部完成后校验文件大小与 SHA-256 → 重命名为正式文件 → 全部通过后最后写 `installed.json` 作为「安装完成」标志。
- **前置检查**：剩余空间 ≥ 所需大小 + 200MB；不满足则拒绝并提示。下载默认仅 Wi-Fi（`AiPrefs.wifiOnlyModelDownload`，默认开）；移动网络下需用户确认。
- **生命周期**：下载协程挂在应用级作用域；不新增前台服务（避免新增 `FOREGROUND_SERVICE_DATA_SYNC` 权限）。离开应用后进程可能被系统挂起/杀死，重新进入继续下载（`.part` 续传）。离开页面不取消，AI 设置页和模型行显示进度。
- **取消 / 删除**：取消保留 `.part` 供续传；删除整个 `<modelId>/` 目录并释放引擎（若已加载）。删除模型后**已生成的译文与 ASR 字幕保留**（是已有成果），只是不再产生新内容。
- **本地导入**（v1 仅翻译模型）：AI 设置页「从文件导入 GGUF」→ 系统文件选择器（SAF）选 `.gguf` 文件 → 校验文件头（GGUF magic `GGUF`）、大小上限（≤ 4GB）与能否被当前 llama.cpp 解析模型头（读取 `general.architecture`，不支持的架构直接拒绝并提示）→ 流式复制到 `models/imported-<hash>/model.gguf`，写 `installed.json`（`sha256` 按复制过程计算，`id = "imported-<hash 前 8 位>"`）。导入模型在列表中单独显示为「本地导入」，不可从目录更新，只能删除；译文缓存按 `modelId` 天然隔离。ASR 模型是多文件 ONNX，导入易出错，v1 不做。
- **状态机**：`NOT_INSTALLED → DOWNLOADING(progress) → VERIFYING → INSTALLED`；异常：`FAILED(message)`、`PAUSED`。安装状态以 `installed.json` 与清单 `version` 是否一致为准（不一致视为未安装，提示重新下载）；`imported-*` 无版本校验。

### 4.4 引擎加载前的资源检查

`:ai` 加载模型前（`AiEngineClient` 侧也先做一次预检）：

- 空闲内存 `ActivityManager.MemoryInfo.availMem` ≥ 权重文件大小 × 1.3 + 256MB（0.8B Q4_0 约需 1.0GB，0.8B Q8_0 约 1.4GB，2B 约需 2GB，4B 约需 4GB；Qwen3.5 混合架构 KV 缓存小，4K 上下文时 2B 整机约 1.5–2.2GB）；不满足则拒绝并提示「内存不足，建议关闭后台应用或换用更小模型」。Silero VAD（629KB）从 `assets/vad/` 读取，不参与模型目录校验。
- 加载失败（OOM / 文件损坏 / 版本不支持）→ 返回错误码，标记该模型本轮不可用，界面提示重新下载或换模型；**不重试循环**。

---

## 5. 设备性能评估与优选推荐

### 5.1 采集项（`AiDeviceProfile`，进程内懒加载一次）

| 项 | 来源 | 用途 |
|---|---|---|
| 总内存 `totalRamBytes` | `ActivityManager.MemoryInfo.totalMem` | 分档主依据；展示用「标称容量」`effectiveRamGb = floor(totalRamBytes / 1e9 + 0.8)`（系统会预留约 0.4–0.8GB，8GB 机实测总内存约 7.5–7.7GB，加回 0.8 后取整还原为标称 8GB） |
| `isLowRam` | `ActivityManager.isLowRamDevice` | 直接判 UNSUPPORTED |
| CPU 核数 | `Runtime.availableProcessors()` | 仅展示/兜底判断 |
| ABI 列表 | `Build.SUPPORTED_ABIS` | 是否含 `arm64-v8a` |
| SoC 名 | `Build.SOC_MODEL`（API 31+），否则 `Build.HARDWARE` | 评估卡展示（不参与评分） |
| 可用存储 | `StatFs(filesDir).availableBytes` | 下载前动态检查（不缓存） |

### 5.2 分档与适配标签（纯函数，可单测）

```kotlin
enum class DeviceTier { HIGH, MID, LOW, UNSUPPORTED }
enum class ModelFit { PRIMARY, GOOD, USABLE, BLOCKED }
```

设备分档（`ram = effectiveRamGb`，标称 GB）：

| 档位 | 条件 |
|---|---|
| `UNSUPPORTED` | 不含 `arm64-v8a`，或 `isLowRam`，或 `ram < 6` |
| `LOW` | `ram` 6–8（不含） |
| `MID` | `ram` 8–12（不含） |
| `HIGH` | `ram` ≥ 12（12 / 16GB 均为 HIGH；16GB 才能解锁 4B 模型，见 `fit`） |

> 分档只看内存与位数，不用 SoC 白名单：模型体积与 KV 缓存是硬门槛，而同档 SoC 间速度差约 1.5–2 倍，不足以改变「能不能用」的结论。`socModel` 仅用于界面展示，避免维护一份会过期的机型表。

模型适配标签（`fit(spec, profile)`）：

| 条件 | 标签 | 界面文案 |
|---|---|---|
| 不满足 `arm64` 或 `ram < minRamGb` | `BLOCKED` | 「内存不足，不可用（需要 ≥ X GB）」且不可下载 |
| `ram ≥ recommendedRamGb` 且 `spec.isDefault` | `PRIMARY` | 「推荐」 |
| `ram ≥ recommendedRamGb` 的其余模型 | `GOOD` | 「可流畅运行」 |
| `minRamGb ≤ ram < recommendedRamGb` | `USABLE` | 「可用 · 速度较慢」 |

排序：`PRIMARY > GOOD > USABLE > BLOCKED`；同标签按体积升序。翻译模型与 ASR 模型**分开两类**展示，各自 `isDefault` 的那个模型在 `ram ≥ recommendedRamGb` 时得 PRIMARY。

### 5.3 示例（骁龙 8 Gen 2 / 16GB，即 HIGH）

- 设备评估卡：「高性能设备 · 16GB 内存 · 8 核 · 骁龙 8 Gen 2」。
- 翻译模型排序：`Qwen3.5 0.8B Q4_0` = **推荐**；`Qwen3.5 2B` = 可流畅运行（约 1.34GB，较慢）；`Qwen3.5 4B` = 可流畅运行（16GB 解锁，标注「很慢·仅离线高质量」）；`Qwen3.5 0.8B Q8_0` = 可流畅运行；`Qwen3 1.7B` = 可流畅运行（兼容备选）；`Qwen3 0.6B` = 可流畅运行（超轻量）。
- 语音识别：`SenseVoice-Small` = **推荐**；`Dolphin Base` = 可流畅运行（超轻量备选）。
- 6GB 设备（LOW）：默认 `0.8B` = 可用 · 速度较慢；`0.6B` = 可流畅运行（超轻量）；`0.8B Q8_0` / `2B` / `1.7B` / `4B` 置灰；ASR 默认推荐，Dolphin 可用。
- 8GB 设备（MID）：`0.8B` 推荐；`0.8B Q8_0`、`2B`、`1.7B` = 可用 · 速度较慢（提示整首字幕可能要 1 分钟以上）；`4B` 置灰（需要 16GB）；ASR 推荐。
- 12GB 设备（HIGH）：`0.8B` 推荐；`2B` / `0.8B Q8_0` / `1.7B` = 可流畅；`4B` 置灰（需要 16GB）。

用户始终可以下载任意「非 BLOCKED」模型；推荐只影响排序与角标，不影响自由选择。

---

## 6. 翻译管线

### 6.1 翻译对象与优先级

| 对象 | 触发时机 | 缓存位置 | 优先级 |
|---|---|---|---|
| 作品标题（Feed / 搜索 / 收藏 / 下载 / 详情 / 播放器） | `WorkCard`、`WorkRowCard`、详情标题进入组合 | `cache/text/<hostKey>/<workKey>.json` 的 `title` | 高（可见即入队） |
| 文件名 / 文件夹名（详情页文件树、播放列表 tab 分组名、播放页文件树与曲目行） | `FileTreeRow`、播放列表行、曲目行进入组合（`flattenVisibleTree` 只产可见行） | 同一 JSON 的 `names[path]`（文件夹用其自身 `path`） | 高 |
| 已有字幕文件（LRC/VTT/SRT/ASS/内嵌）的逐行台词 | 字幕页打开（全部行可见）/ 播放器字幕浮层（当前行 ±4 行）；见 §6.6 | `cache/lyrics/<hostKey>/<workKey>__<trackHash>.json` 的 `entries[行索引]` | 当前行及邻近行 = 高；字幕页打开后的其余行 = 后台 |
| ASR 字幕行 | ASR 完成后自动翻译（§7.5） | 同一 `cache/lyrics/...` 文件（`entries[行索引]`） | 用户任务（在 ASR 之后） |

- 只翻译「需要翻译」的文本：`AiLang.needsTranslation(text)` = 含假名（`[ぁ-んァ-ヶー]`）→ true；纯 CJK 汉字（无假名，通常是中文或日文汉字标题）→ false；纯 ASCII/数字/符号 → false。避免去翻中文标题和 `【...】`、`♪` 之类。
- 作品标题先经 `stripEditionPrefix()` 去掉 `【简体中文版】` 等语言版本前缀再翻译；译文不再带前缀。切回原文时同样展示 `stripEditionPrefix(work.title)`（与现有 `WorkCard` 行为一致）。
- 不翻译标签、声优、社团名（已有字典本地化）；不改 `Work.title` 等原始字段。

### 6.2 批处理请求（`AiPrompt` 纯函数）

短文本（标题/文件名）单条调用一次模型不划算（每次都要 prefill 提示词），必须**批量**：

- 队列收集 150–300ms 窗口内的同类型任务，最多 **8–12 条**或累计 **约 400 字符**，合并为一次 `translate`。
- 输入格式：每行 `编号|原文`（文件名只取去掉扩展名后的主体；扩展名由显示层用原文件的扩展名补回，不进模型）。
- 系统提示（固定前缀，利于复用与测试）：

```
你是日译中翻译器，把日本音声作品的标题、文件名翻译成自然、口语化的简体中文。
规则：
1. 只输出译文，不要解释，不要增删内容。
2. 输入若干行「编号|原文」，输出必须保持相同编号与行数，格式「编号|译文」。
3. 文件名中的序号、下划线、括号【】、♪ 等符号与拟声词保留原有结构。
4. 若某行不是日文或无需翻译，原样输出。
```

- 采样参数：`temperature 0.2–0.3`、`top_p 0.8`、`top_k 20`、`repeat_penalty 1.05`；`n_ctx 2048`（批量字幕可到 3072）；`n_threads = min(4, 大核数)`；`n_predict` 上限按批长度设（防跑飞）。
- **Hy-MT3 专用分支**：`hy-mt3-1.8b-q4` 不走上述编号批量格式，而是每条源文本单独一次 `generate`，用 `AiPrompt.hyMtUserPrompt`（「将以下文本翻译为简体中文，只输出翻译结果，不额外解释」）、空 system、`maxTokens 512`、`n_ctx 2048`、`temperature 0.7`、`top_p 0.6`；输出经 `AiPrompt.parseHyMt` 清洗（剥 `<think>`、去回显）。标题翻译对它禁用本地短语规则（`allowPhraseRules=false`），由模型整体翻译。
- 输出解析：按行匹配 `^\s*(\d+)\s*[|｜:：.、]\s*(.+)$`；校验编号集合与条数。
  - 按编号写回有效译文，忽略多余编号。
  - 缺失、空白或近似回显的行各自用单句提示重试一次（`temperature 0.1`）。仍失败时保留原文并进入 10 分钟冷却。
- 清洗：去掉行首尾空白、去掉模型可能加的 `「」` 外层包裹（仅当原文没有时）、剥掉 `<think>` 段；译文为空视同失败。
- 不做参数：不追求逐字直译；不注入作品级术语表（v1 简化，后续可把已本地化的标签/社团名作为术语参考拼入提示）。

### 6.3 译文缓存与失效

单个作品缓存文件（`cache/text/<hostKey>/<workKey>.json`）：

```json
{
  "v": 1,
  "modelId": "qwen3.5-0.8b-q4",
  "promptVersion": 1,
  "targetLang": "zh-Hans",
  "workId": 1712000,
  "sourceId": "RJ01234567",
  "title": { "src": "【简体中文版】催眠導入～囁き～", "dst": "催眠导入～耳语～" },
  "names": {
    "01_本編": { "src": "01_本編", "dst": "01_正篇" },
    "01_本編/01_導入.mp3": { "src": "01_導入.mp3", "dst": "01_导入" }
  }
}
```

- **条目级失效**：`src != 当前原文` → 该条视为未翻译并重新入队（例如服务端改了标题、文件树换了版本）。
- **记录级失效**：`modelId` / `promptVersion` / `targetLang` 与当前不一致 → 整个文件视为失效，用当前配置重翻并覆盖；`workId`/`sourceId` 用于定位。
- `names` 的 `dst` 为去掉扩展名后的译文；显示时 `dst + fileNameSuffixOf(node.title)`（复用 `FileNameText`，扩展名永远可见）。文件夹无扩展名。
- 内存索引：`AiTextStore` 惰性加载（首次访问某作品时读盘），维护
  `titles: Map<TitleKey, String>`、`names: Map<NameKey, String>`，以及 `revision: StateFlow<Long>`（任何写入自增）。Compose 侧读 `revision` 后同步查表（O(1)），只有受影响的条目重组。
- 容量控制：单 host 上限 2000 个作品记录 / 12MB，超出按最近访问时间淘汰整文件；`CacheManager` 新增 `Kind.AI_TEXT`，设置页可一键清空。
- 读取失败/损坏 → 当作无缓存；下次翻译自然重写。

### 6.4 显示层接入

所有展示统一走 `ui/component/AiTitle.kt` 的解析函数，保持「**无译文显示原文，有译文按开关显示译文**」：

```kotlin
@Composable fun rememberAiWorkTitle(work: Work): String
@Composable fun rememberAiNodeName(node: Track): String
```

解析规则：

1. 若 `AiPrefs.enabled == false`、或 `showOriginalTitles == true`、或没有可用译文 → 原文（标题过 `stripEditionPrefix`）。
2. 否则显示译文；文件名 = 译文主体 + 原扩展名。
3. **防社死优先**：播放器里 `PrivacyPrefs` 的 masking 生效时仍显示 `maskTitle`，不使用译文（译文也是标题信息）；系统通知 / 锁屏 / MediaSession 元数据保持原逻辑不动。
4. 未安装翻译模型 / 模型加载中：显示原文，不转圈、不占位。

接入点：

- `WorkCard.displayTitle`（Feed、搜索、收藏、下载等所有用到 `WorkCard` 的页面自动生效）与 `WorkRowCard` 的标题。
- `DetailScreen`：标题与副标题（RJ 号保持原样）；文件树经 `FileTreeRow → FileNameText` 自动生效；「播放列表」tab 的分组名来自 `SmartPlaylist.folderName`，按同一份文件夹译文显示（「根目录」不翻）；`FileTreeRow` 的 Toast/报错文案仍用原名（避免用户核对文件名时对不上）。
- `PlayerScreen`：顶栏标题（`state.workTitle`）与防社死 masking 互斥；播放列表 tab、文件树 tab（复用 `FileTreeRow`）与曲目队列行（`FileNameText(name = track.title)`）共用同一解析器。
- 触发入队：在 `WorkCard` / `WorkRowCard` / `FileTreeRow` / 播放列表分组行 / 详情标题内 `LaunchedEffect(key)` 调 `AiTranslateScheduler.requestTitle(work)` / `requestName(work, node)`；调度器内部去重（缓存命中、已入队、失败冷却中均直接返回）。只有被组合出来的可见项会触发，天然实现「可见优先」。

### 6.5 原文 / 译文切换

- 全局偏好 `AiPrefs.showOriginalTitles: StateFlow<Boolean>`（默认 `false`，即能译就译）。
- 入口：详情页标题行右侧一个小按钮，文案在「译 / 原」间切换（`contentDescription` 写清「显示原文 / 显示译文」）；AI 设置页有同名开关。两处同一状态。
- 切到「原文」时：所有标题/文件名立即显示原文，AI 字幕译文同时隐藏；**暂停新的自动翻译入队**（标题与字幕均在途批次跑完，缓存保留），节省电量；切回「译文」时自动恢复入队，已缓存的立即显示，未缓存的再翻。
- 没有安装任何翻译模型时按钮不显示（全部显示原文），设置入口仍可下载模型。

### 6.6 已有字幕文件的逐行翻译

范围：`LyricsLoader` 已成功加载的字幕（同名 LRC/VTT/SRT/ASS、内嵌）。**不改写字幕文件与 `LyricsStore`**；文件自带 `translation` 的行不覆盖（原文字幕自带译文优先）。只处理 `AiLang.needsTranslation(original) == true` 的行，纯中文行、`♪`、`【喘息】`、纯符号行跳过。

- **显示与合并**：`LyricsOverlay` / `LyricsPreviewScreen` 渲染每行时取有效译文
  `effectiveTranslation = line.translation.ifBlank { AiLyricsTextStore.get(trackKey, index, line.original) }`；
  有则沿用现有译文副行样式，无则只显示原文。`get` 校验缓存条目的 `src == 当前行原文`，字幕文件被替换后不会错位显示旧译文。
- **请求时机**：
  - 播放器字幕浮层显示字幕时：当前行及前后各 4 行入队 `INTERACTIVE`（仅 `needsTranslation` 且无有效译文/缓存的行）；随播放推进窗口滑动，新进入窗口的行入队。
  - 字幕预览页（`LyricsPreviewScreen`）打开时：当前窗口行同上，其余未译行按 `BACKGROUND` 整首入队（单曲 30 行量级，0.8B 约 15–30 秒补齐）。
  - 字幕页关闭、退出播放器后不再新入队；`showOriginalTitles == true` 或 AI 总开关关闭时不入队（在途批次跑完即停）。
  - 独立开关 `自动翻译字幕`（默认开）：关闭后不自动请求、也不显示 AI 字幕译文（文件自带译文仍显示）。
- **批处理**：`AiPrompt` 增加字幕模式：每次 8–12 行、每行 `编号|原文`，保留上下文（逐行单翻对口语台词效果明显更差）；提示词说明「把每行字幕翻译为自然、口语化的简体中文，保持编号与行数，拟声词/语气词传达语气」；逐行解析、失败行单独重试与失败冷却同 §6.2。
- **缓存格式**（`cache/lyrics/<hostKey>/<workKey>__<trackHash>.json`）：

```json
{
  "v": 1,
  "modelId": "qwen3.5-0.8b-q4",
  "promptVersion": 1,
  "targetLang": "zh-Hans",
  "srcVersion": "<全部原行拼接后的哈希>",
  "entries": {
    "3": { "src": "……", "dst": "……" },
    "4": { "src": "……", "dst": "……" }
  }
}
```

- **失效**：条目级 `src != 当前行原文` → 该条重翻；记录级 `modelId` / `promptVersion` / `targetLang` 不一致 → 整文件视为失效；`srcVersion` 变化（行数/顺序变化）时以逐条 `src` 校验兜底，不整文件丢弃。
- **刷新与统计**：`AiLyricsTextStore.revision` 变化后只重组受影响行，译文逐行出现，不阻塞原文渲染；目录占用计入 `CacheManager`（可一键清空，之后按需重翻）。
- ASR 生成的字幕走同一缓存与显示路径（§7.5 直接写入 `AiLyricsTextStore`），两类字幕的译文只有一套存储与一套显示逻辑。

---

## 7. 语音识别（ASR）与生成字幕

### 7.1 触发策略

- **手动（主路径）**：字幕页无字幕占位态（`LyricsPreviewScreen` 的 `LyricsLoad.None` 分支）新增按钮「用本地 AI 识别字幕」。ASR 模型未安装时按钮变为「下载语音识别模型 →」跳转 AI 设置页；AI 总开关关闭时按钮不显示。
- **自动（默认关，下载模型后自动打开）**：AI 设置页「自动识别无字幕曲目」。初始默认关；**任一 ASR 模型安装完成时自动置为开**（若用户手动关闭过则记 `autoAsrUserOff = true`，之后安装模型不再自动打开，直到用户手动打开）。开启后：播放开始且 `LyricsLoader` 判定该曲目为 `None`、AI 总开关开、ASR 模型就绪时，以 BACKGROUND 优先级自动入队。只对当前正在播放的曲目触发，不遍历整部作品；自动任务受 §8.4 的电量/Wi-Fi/温控门槛约束，不满足时等条件满足再触发（同一曲目本次播放内只尝试一次，条件变化后可重试）。
- 已有字幕文件（LRC/VTT/SRT/ASS 或内嵌）的曲目不触发 ASR：文件字幕优先，不做覆盖。同一曲目已生成过 AI 字幕的，直接命中缓存。

### 7.2 音频获取与解码（`AiAudioDecoder`）

音频来源按优先级解析（与 `AudioController` 一致）：

1. 已下载本地文件：`DownloadSources.localFileFor(workId, track.path)`（直接读本地）。
2. 已完整缓存的音频：`AudioController.cacheStore.completeFile(AudioCacheStore.idFor(url))`，其中 `url = track.mediaStreamUrl`（与播放器同一 URL）。
3. 远程：`track.mediaStreamUrl`（为空时 `AsmrOneApi.streamUrl(track.hash)` 兜底，鉴权方式沿用播放器 / API 配置）。先下载到 `cacheDir/ai/src/<hash>.tmp`（进度回调、可取消），再走解码；**不直接流式解码远程流**（`MediaExtractor` 需要可 seek 的输入）。

解码链路：

```
源文件 → MediaExtractor（选第一条 audio track）
      → MediaCodec 解码（按设备支持的输出采样率/声道）
      → 下混为单声道（多声道取平均）→ 重采样到 16kHz（线性插值即可满足语音识别）
      → 16-bit little-endian PCM 顺序写入 cacheDir/ai/pcm/<hash>.pcm
```

- 边解边写，内存中只保留单个缓冲块（约 20–30 秒窗口），30 分钟音频的 PCM 约 57MB，任务结束后在 `finally` 删除。
- 源格式不支持（设备缺少对应解码器、文件损坏、视频轨）→ 明确报错「该音频暂不支持本地识别」。
- 只处理音频曲目；`TrackKind` 为视频/图片/文本的节点不提供 ASR。

### 7.3 识别、分段与时间轴（`SherpaBridge`）

- 配置：`OfflineRecognizer`（SenseVoice 模型 + `tokens.txt`，`useInverseTextNormalization=1`，语言自动或按文本判断日语）+ Silero VAD（阈值 0.5，最小静音 0.25s，最小语音 0.25s，单段上限 15–20s，窗口 512 采样）。
- 以 512 采样（32ms）为步长喂 VAD；检测到完整语音段 → 送入 SenseVoice 解码 → 取 `text` 与 token 时间戳（若模型未返回 token 时间戳，则以 VAD 段起点作行起点），加回段起始偏移。
- 清洗：去掉 SenseVoice 输出的 `<|ja|>`、`<|NEUTRAL|>`、`<|Speech|>` 等特殊标签；去首尾空白。

**分段合并为字幕行**（纯函数 `AiLyricsMerge`，可单测）：

1. 丢弃去标点后长度 < 2 的段（纯噪声 / 呼吸）。
2. 每段内按句末标点（`。！？!?…`）或相邻 token 间隔 > 1.2s 或累计超过约 32 字切行。
3. 每行 `startMs` = 该行首 token 的时间戳（相对整曲 0 点，向上取到 ms）。
4. 结果按 `startMs` 升序；合并相邻完全重复的行；最多保留 500 行。

### 7.4 与现有字幕链路整合

- 新增 `AiLyricsStore`（`filesDir/ai/lyrics/<workKey>__<trackHash>.json`）：

```json
{
  "v": 1,
  "modelId": "sensevoice-small-int8",
  "createdAt": 1790000000000,
  "workId": 1712000,
  "sourceId": "RJ01234567",
  "trackPath": "01_本編/01_導入.mp3",
  "lines": [ { "startMs": 1200, "original": "…" } ]
}
```

- 这里只存识别出的原始行与时间戳；译文存在 §6.6 的 `AiLyricsTextStore`，键为 `(workKey, trackHash, 行索引)` 并校验 `src == original`，因此与已有字幕文件共用同一套译文缓存、失效与显示逻辑。

- `LyricsLoader.load()` 的兜底顺序：**文件字幕（同名 LRC/VTT/SRT/ASS、内嵌）→ 磁盘字幕缓存（`LyricsStore`）→ `AiLyricsStore` → `None`**。命中 AI 字幕时返回 `LyricsLoad.Ready(lines, sourceTitle = "AI 识别", untimed = false)`，继续走原有内存 LRU 缓存。文件字幕一旦出现（用户后续补了 LRC），自动优先于 AI 结果。
- 生成/更新后刷新：`AiLyricsStore` / `AiLyricsTextStore` 每次写入自增 `revision`；`AiLyricsStore` 写入新字幕时调用新接口 `LyricsLoader.forgetTrack(workId, trackPath)`（或标记失效）。
  - `LyricsPreviewScreen.PlayerLyrics`：订阅两个 `revision`，变化时重跑一次 `LyricsLoader.load`（已缓存则直接取 `cached` 后刷新），实现「字幕逐段出现、译文逐行补齐」。
  - `LyricsOverlay`：当前字幕为空且 `revision` 变化时，重新用 `LyricsLoader.cached/load` 取一次；无按钮、不打扰。
- 字幕页原有「无字幕」占位文案与 `LyricsLoad.Failed` 逻辑保留；AI 失败不写入缓存，占位态可重试。

### 7.5 ASR 结果的翻译

- ASR 完成后，`AiAsrCoordinator` 把 `lines` 中的 `original` 过滤 `needsTranslation` 后按 8–10 行一批交给 `AiTranslateScheduler`（任务类型 `TRANSLATE_LYRICS`，模型为当前翻译模型）。
- 每批译完：按行索引写入 `AiLyricsTextStore`（`src = original`，原子落盘，`revision++` → 界面刷新）。失败的行不写缓存（保留原文显示），不阻塞其他行。
- 翻译模型未安装 / AI 总开关关闭 / `自动翻译字幕` 关闭：只生成原文字幕，不翻译。
- 整首翻译完约 15–40 秒（8 Gen 2 / 0.8B，30 行量级）；期间字幕先以原文可用。

### 7.6 状态机、进度与取消

```
IDLE → DECODING(进度) → RECOGNIZING(进度) → TRANSLATING(行进度) → DONE
                        ↘ ERROR(message)（可重试或关闭）
任意阶段 → CANCELLED（用户取消 / 切歌？不自动取消，见下）
```

- 每个曲目一个状态，`AiAsrCoordinator.states: StateFlow<Map<TrackKey, AsrState>>`；字幕页按 `workId + trackPath` 读取并展示（占位态里显示「正在识别… 43%」「正在翻译… 12/30」；完成后由 `LyricsLoader` 接管）。
- 取消：用户点取消 → 取消解码/轮询、调 `cancelTranscribe`、删除 PCM 与远程临时文件；已生成的行如果已完整落盘则保留？——**取消时丢弃本次未完成的半成品**，避免留下时间轴不完整的字幕。
- 切歌不自动取消正在进行的识别（用户主动发起的任务应做完）；同曲目重复触发被去重。

---

## 8. 调度、性能与温控

### 8.1 单通道调度

- 全局只有一个重推理通道：所有翻译、ASR 经 `AiEngineClient` 进入 `:ai` 的单线程执行器，ASR 与翻译**不并行**（避免争抢大核导致双双变慢、发热翻倍）。
- 优先级（高 → 低）：
  1. `INTERACTIVE`：可见标题 / 文件名的短批翻译，以及当前字幕行 ±4 行的翻译（每批 1–3 秒级）；
  2. `USER`：用户点击的 ASR 任务（长任务，约 300ms 轮询一次 `pollTranscribe`；期间新到的 INTERACTIVE 任务排队等待，最多等一次任务完成）；
  3. `BACKGROUND`：自动 ASR、字幕页整首剩余行的翻译、切回「译文」后的补翻、重试。
- 调度器在每个「工作单元」（一批翻译 / 一次 ASR）完成后重新按优先级取下一个；同类任务先入先出。
- 去重：`inFlight` 集合 + 缓存命中 + 失败冷却表，避免列表滚动重复入队。

### 8.2 线程与上下文

| 连接 | 取值 | 原因 |
|---|---|---|
| `n_threads` | `min(4, 大核数)`；热状态为 MODERATE 时降到 2 | 8 Gen 2 小核参与反而拖慢 prefill；2 线程显著降低发热 |
| `n_ctx` | 2048（字幕批量 3072） | KV 缓存与首 token 延迟的平衡 |
| `n_batch` | 512 | prefill 吞吐 |
| 线程亲和 | 首版交给系统调度；后续可在 JNI 里 `sched_setaffinity` 绑大核（调优项，不阻塞首版） | — |

### 8.3 模型生命周期

- 懒加载：首次真正有任务时才在 `:ai` 加载；加载耗时（0.8B 约 0.5–1.5s，2B 约 2–4s）算在第一次任务里，界面不额外转圈。
- 驻留：应用前台期间保持已加载模型；「AI 设置页 / 播放器打开」时提前 `bind` 服务但不加载。
- 卸载：应用退后台（`onTrimMemory(TRIM_MEMORY_UI_HIDDEN)` 或进程 `onStop` 后 60 秒）且无运行中 ASR → `release("")`；或空闲 5 分钟无任务 → 释放翻译模型；内存压力回调 `onTrimMemory(RUNNING_LOW)` 立即释放翻译模型（若 ASR 在跑保留 ASR）。
- 模型切换：加载 2B 前先释放 0.8B，反之亦然；同一时刻只驻留一个翻译模型。

### 8.4 温控与电量

- `PowerManager.getCurrentThermalStatus()`（API 29+；minSdk 28 上 API 28 直接视为 NONE）：
  - `≥ THERMAL_STATUS_MODERATE`（3）：暂停 `BACKGROUND` 第 3 级任务（自动 ASR、补翻、重试），线程降到 2；`USER`（用户点击的 ASR）与当前可见翻译继续；
  - `≥ THERMAL_STATUS_SEVERE`（4）：取消 BACKGROUND，暂停进行中的 USER ASR（状态变为「因温度暂停，稍后可继续」），线程降到 2；
  - 回到 NONE/LIGHT 后恢复调度。
- 自动 ASR 门槛（只约束自动模式，用户手动点击不受限）：正在播放该曲目；电量 ≥ 20% 且非省电模式（充电中不受电量门槛限制）；`仅 Wi-Fi 自动识别` 默认开时需 Wi-Fi 连接；热状态 < `SEVERE`。不满足时暂缓，条件满足后重试；只针对当前曲目，SenseVoice 解编码 + 识别一首 5 分钟曲目约 10–20 秒 CPU 时间，耗电可忽略。
- 完全不做整部作品批量预翻：由「可见/在播才触发」的调度语义保证。
- 前台用户操作（点击识别、当前可见标题翻译）不受电量门槛限制，只受内存与 `SEVERE` 温控限制。

### 8.5 与现有启动 / 播放的关系

- 不在 `Application.onCreate` 中加载模型、绑定服务之外的重操作；`AiPrefs.init` 只是读 SharedPreferences。
- 播放器 / 字幕链路在 AI 模块未启用、模型未装、任务失败时行为与现在完全一致。
- `MainActivity` 现有的 `LyricsLoader.prefetch` 不需要改：它走到 `None` 之后，`LyricsLoader` 自己兜底 `AiLyricsStore`（磁盘小文件，IO 上读）。

---

## 9. 错误处理与降级矩阵

| 场景 | 行为 |
|---|---|
| 下载失败 / 断网 | 保留 `.part`，状态 `FAILED`，可重试；不自动无限重试 |
| SHA-256 / 大小不匹配 | 删除该文件重新下载；连续两次失败标记模型下载失败并提示换源/重试 |
| 空间不足 | 下载前预检拒绝；下载中空间耗尽则暂停并提示 |
| 模型加载失败（OOM / 损坏 / 版本不符） | 返回错误码，标记本轮不可用，提示「重新下载或换更小模型」；不阻塞其他功能 |
| `:ai` 进程崩溃 / binder 断开 | `AiEngineClient` 置为未绑定，正在进行的任务标失败、释放引用；下次请求时重新绑定；主进程与播放不受影响 |
| 翻译输出格式错乱 / 条数不符 | 重试一次 → 单条重试 → 保留原文 + 失败冷却 |
| 翻译超时（单批 > 约 20 秒） | 取消该批，标记失败，保留原文 |
| ASR 音频源不可用（无地址、下载失败） | 占位态显示原因，可重试 |
| 音频格式不支持 / 解码器缺失 | 提示「该音频暂不支持本地识别」 |
| ASR 未识别出任何有效内容 | 不写入 `AiLyricsStore`，占位态提示「未识别到可用的语音内容」 |
| 热保护触发 | 见 §8.4；界面在字幕占位态显示暂停原因 |
| 应用被杀 / 进程重启 | 翻译缓存与 AI 字幕已落盘可恢复；进行中的 ASR 与下载不恢复自动执行（下载靠 `.part` 手动续传）；下次进入重新触发 |

对外原则：AI 模块**任何失败都不影响播放器和现有功能**，所有入口调用都包在 runCatching/协程异常处理里，主线程不做文件 IO 与模型调用。

---

## 10. 原生构建、包体与 CI

- **ABI**：`ndk.abiFilters += "arm64-v8a"`。加入了 arm64 native 库之后，32 位设备将无法安装（minSdk 28 的存量里占比极小，且这些设备也跑不动模型）；x86_64 模拟器同样不装 native，AI 页面显示「当前设备不支持」。
- **交付形式：预编译 `.so` 入库 + 可复现构建脚本**（2026-12-19 已确认采用）
  - `app/src/main/jniLibs/arm64-v8a/` 放两个产物：`libai_engine.so`（自写 JNI 薄封装 + 静态链 llama.cpp + sherpa-onnx，或分开的 `libllama.so` / `libsherpa-onnx-*.so`）——**体积预估合计 +15–25MB**（llama.cpp arm64 约 2–4MB；sherpa-onnx + onnxruntime 约 12–20MB，以实际码为准；R8 不影响 native）。
  - 版本固定：`tools/native/README.md` 记录 llama.cpp commit（需包含 `qwen35` 支持，≥ b12343，M0 锁定）、sherpa-onnx 版本、编译命令（NDK r27、`-O3 -DNDEBUG -fvisibility=hidden -Wl,--gc-sections`、`ANDROID_STL=c++_shared` 等）；`tools/native/build.sh` 可复现产物并输出 SHA-256；新增 CI 可选 job 校验仓库内 `.so` 与脚本重编产物的哈希（不阻塞日常构建，因为日常构建不需要 NDK）。
  - 选预编译入库而不是 CMake 现编：保持本工程「Gradle 缓存齐全即可离线构建」的性质，CI 不需要装 NDK、不拉外网源码；代价是仓库多十几 MB 二进制（一次性）。
  - 被否决的备选：sherpa-onnx 走 Maven AAR（首构建需联网）+ llama.cpp 用 CMake ExternalProject 固定 commit（构建时联网）——都会破坏完全离线构建，不采用。
- **JNI 边界尽可能窄**：只暴露 5 个函数（prepare / generate / cancel / transcribe 轮询所需 / release），Kotlin 侧 `LlamaBridge`、`SherpaBridge` 做类型安全的薄封装；其余逻辑（提示拼接、解析、分段、重采样）全在 Kotlin，能用 JVM 单测覆盖。
- **ProGuard/R8**：`proguard-rules.pro` 增加
  ```
  -keepclasseswithmembernames class * { native <methods>; }
  -keep class com.arcaneintellect.app.data.ai.engine.** { *; }
  ```
  AIDL 生成的 `Stub` / `Proxy` 需要保留（AGP 默认规则通常已覆盖，若裁剪异常再显式 keep）。
- **CI**：现有 `android.yml` 不变即可（无 NDK 需求）；可选增加一步「APK 体积上限检查」或 native 库清单校验。

---

## 11. 设置页与交互

### 11.1 入口

`SettingsScreen` 的入口网格新增「本地 AI」卡（标题「本地 AI」，描述随状态变化：「已就绪 · 翻译 + 识别」「未下载模型」「已关闭」），图标新增 `ic_ai_fluent.xml`（与现有 Fluent 矢量图标风格一致）。导航新增 `Routes.SETTINGS_AI`。

### 11.2 `AiSettingsScreen` 结构（`SettingsScaffold` + `FlatSection` / `FlatRow`）

1. **总开关**：`本地 AI`（关掉后：全部显示原文、不触发 ASR、不排队；模型保留）。
2. **设备评估卡**（只读）：档位 + 内存/核数/SoC 展示 + 一句推荐文案。
3. **翻译模型**：
   - 每项：名称、体积、适配角标（推荐 / 可流畅运行 / 可用·速度较慢 / 内存不足）、状态。
   - 操作：下载（进度条、取消/暂停、失败重试）、删除（确认弹窗，说明「译文缓存保留」）、列表底部「从文件导入 GGUF…」（仅翻译模型，§4.3）。
   - 下载前弹确认：模型名、体积、许可名 + 链接、「下载即表示同意许可」。
   - **安装完成（下载或导入）时**：按 §7.1 规则自动把「自动识别无字幕曲目」置为开（仅 ASR 模型）。
4. **语音识别模型**：同上（首推 SenseVoice；不提供导入入口）。
5. **翻译显示**：
   - `总是显示原文` 开关（与详情页「原/译」按钮同一状态；开启时标题/文件名/AI 字幕译文都隐藏并暂停自动入队）；
   - `自动翻译标题与文件名`（默认开；关闭后不自动请求，不显示 AI 译文）；
   - `自动翻译字幕`（默认开；作用于已有字幕文件与 ASR 字幕的逐行译文）；
   - 目标语言：简体中文（`zh-Hans`，v1 仅支持此一项，固定展示不可切换）。
6. **语音识别**：
   - `自动识别无字幕曲目`（默认关；下载/导入任一 ASR 模型安装完成后自动打开；用户手动关闭后不再自动打开）；
   - `仅 Wi-Fi 下自动识别`（默认开，仅在上项开启时可见）。
7. **存储**：
   - 已下载模型占用（合计+明细，点击管理同上）；
   - AI 译文缓存（标题/文件名 + 字幕）占用 + 「清除译文缓存」；AI 字幕占用 + 「清除 AI 字幕」；
   - 说明：模型不随系统清缓存删除，卸载 App 才会清空。
8. **开源许可**：Qwen3.5 / Qwen3 / Hy-MT3（腾讯混元）/ Dolphin / SenseVoice / sherpa-onnx / onnxruntime / llama.cpp / Silero VAD 的许可名、链接、署名文本（或并入关于页）。

### 11.3 其它界面

- **详情页标题行**：标题 + 右侧小按钮「原/译」（仅在有翻译模型且 AI 开启时出现）；点击切换全局 `showOriginalTitles`。顶部大标题 `work.sourceId ?: title` 中的 RJ 号不翻译，副标题 `work.title` 走译文。
- **Feed / 列表**：无额外控件；译文到达后卡片标题原地替换（无布局跳动之外的侵入感）。
- **字幕页**：`LyricsPreviewScreen` 的 `LyricsLoad.None` 占位态增加按钮与进度文案（见 §7.1、§7.6）。
- **反馈**：翻译失败不弹 Toast（静默保留原文）；用户主动点击的 ASR 失败才用现有 Toast/占位提示告知。

---

## 12. 测试计划

### 12.1 JVM 单测（`app/src/test`，沿用现有风格）

| 测试类 | 覆盖点 |
|---|---|
| `AiDeviceProfileTest` | `effectiveRamGb` 还原（totalMem 7.6GB→8、11.4→12、15.2→16、5.6→6、3.6→4）；`isLowRam`、无 arm64 → 分档正确；`fit()` 在 16GB 给出 0.8B Q4_0=PRIMARY、2B / 4B / 0.8B Q8_0 / 1.7B / 0.6B=GOOD（4B 的 min/rec 均为 16）；6GB 时 2B / Q8_0 / 1.7B / 4B=BLOCKED、0.6B=GOOD、0.8B=USABLE；12GB 时 4B=BLOCKED；排序稳定 |
| `AiModelCatalogTest` | 目录 id 唯一、每类 `isDefault` 恰一个、`sha256` 为 64 位 hex、URL 均为 https 且主源/镜像路径结构正确（HF 链接含 40 位 revision）、`recommendedRamGb ≥ minRamGb`、ASR 条目 `asrType != null`、翻译条目 `promptVersion > 0` |
| `AiModelStoreTest` | 目录布局、`installed.json` 版本不符视为未装、删除清理、临时目录与测试根目录可注入（仿 `LyricsStore.initForTest`） |
| `AiModelDownloaderTest`（纯逻辑部分） | 续传偏移计算、大小/哈希校验函数（用临时文件模拟）、主源 404/超时后按序切换镜像、已下载字节与 Content-Length 不一致判失败 |
| `AiLangTest` | 含假名→翻译；纯汉字/纯 ASCII/符号/空串→不翻译；中文+假名混排→翻译 |
| `AiPromptTest` | 输入拼装；输出解析：正常、缺行、多行、全角分隔符、带解释文字、`<think>` 包裹、空译文 → 判定与回退路径 |
| `AiTextStoreTest` | 读写往返、`src` 变化条目失效、`modelId`/`promptVersion`/`targetLang` 失效、`hostKey` 隔离、容量淘汰 |
| `AiLyricsTextStoreTest` | 按 `(workKey, trackHash, 行索引)` 读写；条目 `src` 与当前行不符 → 不返回且重翻；记录级 `modelId`/`promptVersion` 失效；`revision` 自增；ASR 字幕与文件字幕共用同一文件 |
| `AiTitleDisplayTest` | 解析器：AI 关/无译文/显示原文/有译文/防社死 masking 五种组合；`stripEditionPrefix` 前后一致；文件名「译文主体 + 原扩展名」 |
| `AiLyricsMergeTest` | 段→行切分（标点、停顿、超长）、时间戳单调、噪声段丢弃、去重、行数上限 |
| `AiPcmResampleTest` | 44.1k/48k 立体声 → 16k 单声道下混与重采样的长度/幅度关系（纯函数） |
| `LyricsLoaderAiFallbackTest` | 文件字幕优先于 AI；`None` 时读 `AiLyricsStore` 得 `Ready(sourceTitle="AI 识别")`；失效接口生效 |
| `AiPrefsTest` / Guard | 默认值（自动识别=关、Wi-Fi=开、显示原文=关、自动翻译字幕=开）；`onAsrModelInstalled()`：首次安装置开、用户手动关闭后不置开、用户手动打开保持；`SettingsScreen` 注册新路由/新入口的守卫测试（仿现有 `*GuardTest`） |
| `AiLyricsTranslationQueueTest` | 已有字幕：窗口行 INTERACTIVE、整首 BACKGROUND、`showOriginalTitles`/总开关关时不入队、已译/缓存行去重、文件自带 `translation` 不覆盖 |

### 12.2 真机矩阵（手测，不进 CI）

- 骁龙 8 Gen 2 / 16GB（HIGH，基准机）：0.8B 与 2B 的标题延迟、tok/s、ASR RTF、内存、温升与耗电。
- 8GB 中端机（MID）：0.8B 全流程、2B 是否可用。
- 6GB / 低端或 32 位设备（LOW/UNSUPPORTED）：推荐降级、按钮隐藏、说明文案。
- 场景：下载中断/续传/校验失败；删除模型；下载 ASR 模型后自动识别开关自动置开；导入本地 GGUF；已有字幕逐行翻译与缓存命中；无网络下全流程；`kill -9 :ai` 进程后恢复；来电话/切后台/锁屏；极端热状态模拟（`adb shell cmd thermalservice override-status`）。
- 测速记录：标题批量 10 条耗时、首 token 延迟、单曲 30 行翻译耗时、5 分钟曲目 ASR 解码+识别+翻译全流程耗时、峰值 RSS（`adb shell dumpsys meminfo`）、机身温度。

### 12.3 验收标准（8 Gen 2 / 16GB，0.8B + SenseVoice）

| 指标 | 目标 |
|---|---|
| 冷启动耗时 | 与非 AI 版本差 < 50ms（不加载模型） |
| 首批可见标题译文 | 模型就绪后，首屏前 6 个标题 p50 ≤ 3s，p95 ≤ 6s |
| 详情页标题 | 进入详情 ≤ 3s 内出译文（多数命中缓存/优先队列） |
| 可见文件名 | 每屏批量 6 个 ≤ 5s；缓存后切换零延迟 |
| 播放器顶栏与曲目列表 | 顶栏标题 ≤ 3s；当前曲目及其下 2 条 ≤ 5s |
| 原文/译文切换 | 立即生效（< 1 帧），无翻译请求卡顿 |
| 已有字幕翻译 | 当前行 ±4 行首屏 ≤ 4s；整首 30 行 ≤ 30s，译文逐行补齐不阻塞原文；再次打开走缓存 0ms |
| 单曲 5 分钟 ASR | 解码 + 识别 ≤ 25s（RTF ≤ 0.08 含解码余量），进度可见可取消 |
| ASR 字幕翻译 | 30 行 ≤ 30s，过程中原文先可用 |
| 内存 | `:ai` RSS：0.8B Q4_0 ≤ 1.2GB；0.8B Q8_0 ≤ 1.5GB；2B ≤ 2.4GB；4B ≤ 4.5GB；主进程峰值不因 AI 明显上升 |
| 崩溃 | 30 分钟持续使用无崩溃、无 ANR；`kill :ai` 后主进程与播放不崩 |
| 耗电 | 单曲完整识别+翻译 < 1% 电量；整屏标题翻译 < 0.2% |

---

## 13. 实施里程碑

| 阶段 | 内容 | 退出标准 |
|---|---|---|
| **M0 技术验证**（先做） | 锁定 llama.cpp commit（≥ b12343，需支持 `qwen35`）；真机跑通 Qwen3.5-0.8B Q4_0、Qwen3.5-2B UD-Q4_K_XL、SenseVoice-Small 最小 demo，并顺带测 Qwen3.5-4B / Dolphin / Qwen3-1.7B；确定 `.so` 产物与体积；对 §4.1.1 的所有直链做一次真实下载/HEAD 实测 | 模型在 8 Gen 2 上出正确结果；记录各模型 tok/s、RTF、RSS；直链状态与 Content-Length 与目录一致；选定 llama.cpp / sherpa-onnx 版本 |
| **M1 模型管理 + 评估** | `AiModelCatalog`（6 个翻译 + 2 个 ASR）/ `AiModelStore` / `AiModelDownloader` / `AiDeviceProfile` / `AiPrefs` / `AiSettingsScreen`（先不含推理）；写入全部 SHA-256（含 tokens.txt）；下载安装 ASR 模型后自动置开自动识别开关 | 能下载、校验、删除、导入 GGUF；镜像切换生效；推荐/排序/置灰符合 §5 示例；开关自动打开符合 §7.1 |
| **M2 翻译管线** | `:ai` Service + AIDL + LlamaBridge；`AiPrompt` / `AiTranslateScheduler` / `AiTextStore` / `AiLyricsTextStore`；接入 Feed 标题、详情标题、文件名与「原/译」开关、播放器顶栏与曲目列表、**已有字幕文件的逐行翻译**（§6.6） | 无模型时行为不变；有模型时标题/文件名/播放器与已有字幕自动翻译；单测全绿 |
| **M3 ASR + 字幕** | `AiAudioDecoder`、SherpaBridge（先 `SENSE_VOICE`）、`AiLyricsStore`、`AiAsrCoordinator`、`LyricsLoader` 兜底、字幕页空态按钮与进度、悬浮窗刷新、ASR 内容翻译（写入 `AiLyricsTextStore`） | 无字幕曲目可一键或自动生成带时间轴的双语字幕并播放同步 |
| **M4 收尾** | SherpaBridge 增加 `DOLPHIN` 分支；4B / 兼容备选等提示文案；温控/内存降级、失败弹窗、许可页、`tools/native` 文档、验收测量、README 补充 | 达到 §12.3 指标；过一遍真机矩阵 |

---

## 14. 风险与已确认事项

**风险**

1. **0.8B 译文质量**：日文口语/拟声/专有名词可能出现生硬或漏译；用批处理保持上下文 + 低温度缓解，但无法完全消除。2B / 4B 是兜底选项（更慢更大）。
2. **仓库体积**：入库 `.so` 使仓库一次性增加 15–25MB，后续每次升级 native 引擎还会增加几 MB；`.gitattributes` 标记二进制、`tools/native/README.md` 记录版本与哈希，避免无法追溯。
3. **低端机体验**：6GB 机上 0.8B 仅「可用偏慢」，若用户期望「秒出」需靠推荐文案提前管理预期（UI 明确标注「可用 · 速度较慢」）。
4. **Qwen3.5 架构支持**：llama.cpp 必须包含 `qwen35`（混合 Gated DeltaNet + attention）支持；M0 用 0.8B / 2B / 4B 实测，不通过则把 `qwen3.5-*` 标灰并回退 Qwen3-0.6B / 1.7B（仅改目录配置）。
5. **下载源可用性**：本次已核对仓库、文件、字节数与 LFS SHA-256，并确认 hf-mirror 可代理 HF、ModelScope 存在 ASR 镜像；但国内网络下各直链的实测速度与稳定性仍需 M0/M1 真机验证。每个文件固定 revision + 多镜像，某源失效只需改目录常量；最坏情况下用户可先手动下载再用「导入 GGUF」（翻译模型）兜底。
6. **ASR 音频来源成本**：未下载未缓存的曲目需要先完整下载才能解码，流量与耗时高于已缓存曲目；首版接受，后续可评估流式解码。
7. **`:ai` 进程复杂度**：AIDL、绑定生命周期、进程被杀恢复比同进程多一层；接口已按边界设计，若 M0 发现进度紧，可先同进程实现（调用点不变）。

**已确认（2026-12-19 评审，全部关闭）**

1. 目标语言只做简体中文（`zh-Hans`）；数据结构保留 `targetLang`，不提供切换入口。
2. 「自动识别无字幕曲目」默认关；任一 ASR 模型下载安装完成后自动打开；用户手动关闭过则不再自动打开。
3. 播放器顶栏标题与曲目列表一并显示译文（本期）。
4. 已有字幕文件的逐行翻译纳入本期（§6.6），复用同一翻译管线与 `AiLyricsTextStore`。
5. 模型目录：6 个翻译模型（Qwen3.5 0.8B Q4_0 默认 / Q8_0、2B UD-Q4_K_XL、4B Q4_K_M、Qwen3 0.6B / 1.7B）+ 2 个 ASR 模型（SenseVoice 默认、Dolphin 轻量），下载源与 SHA-256 见 §4.1.1；Silero VAD 随 APK。
6. 预编译 `.so` 提交进仓库，保持完全离线构建（§10）。
7. 保留「从文件导入 GGUF」入口（仅翻译模型，§4.3）。

**后续可选（不阻塞开工）**：日语专精 ASR（ReazonSpeech，需要单文件源）、目录远端下发与热更新、`qwen3.5-2b` 的 ModelScope 第三镜像、作品简介/社团名翻译。
