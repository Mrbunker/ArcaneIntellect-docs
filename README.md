# ArcaneIntellect 本地 AI 模块任务仓库

> 定位：本仓库是「本地 AI 模块」的自包含任务包，包含 **JNI 原生源码 + Kotlin 模块源码 + AIDL + 单测 + 设计稿**。
当前交付包含 Qwen3.5 非思考模式、翻译回显校验、流式语音识别、新版分页 AIDL，以及 Hy-MT3 1.8B 专用离线翻译模型（含 `evaluation/` 日语短句回归评测）。主工程集成时将 `module/kotlin/`、`module/aidl/`、`module/test/` 分别覆盖到 `app/src/main/java/`、`app/src/main/aidl/`、`app/src/test/java/`，并将 `out/arm64-v8a/` 放到 `app/src/main/jniLibs/arm64-v8a/`。测试所用主工程提交、模型和产物哈希见 [BUILD-INFO.txt](BUILD-INFO.txt)。

> **待另一台机器检查**：Hy-MT3 的 Kotlin 支持已同步并集成（主工程 `5a5d452`，1065 单测通过），但其评测跑在 macOS 主机 dylib 上，**尚未在随库的 Android `libai_engine.so`（llama.cpp 3ba1ce0）上验证能否加载 Hy-MT3 GGUF**。请用现有 `.so` 验证 `nativeLoad/nativeGenerate`；若 llama.cpp 版本不含 Hy-MT3 架构支持，需重编译 `.so` 并更新 `BUILD-INFO.txt` 与 `out/arm64-v8a/`。详见 BUILD-INFO.txt 的 CHECK REQUEST 段。

## 背景

主工程的 Kotlin/Compose 代码、单元测试（1034 个全绿）、Debug APK 构建均已通过，
`libai_engine.so` 也已成功编译并集成过一次（`f038681`）。但真机验证发现
**翻译结果「日文+中文混杂」**：根因是 GGUF 内嵌的 Qwen3.5 chat template 没有
`enable_thinking` 分支，模型进入 `<think>` 思考模式，用日文分析吃光 maxTokens，
译文只剩半截。

- **JNI 侧修复**（已在本仓库 `jni/llama_bridge.cpp`，commit `59540ed`）：在 assistant 轮开头补空 think 块 `<think>\n\n</think>\n\n`，强制跳过思考。
- **Kotlin 侧修复**（在本仓库 `module/kotlin/`，主工程已同步）：移除 `/no_think` 后缀（被模型当成待翻译文本）、提高 maxTokens 下限到 256。

本次在该修复基础上重新编译，并用真实权重核对了提示词和翻译回显。

## 仓库结构

- `jni/` — JNI 源码（`llama_bridge.cpp` / `sherpa_bridge.cpp` / `CMakeLists.txt`），**以此为准编译 .so**
- `module/kotlin/` — AI 模块 Kotlin 源码（18 + 4 个文件，含 engine 子目录）
- `module/aidl/` — `IAiEngine.aidl`（主进程 ↔ `:ai` 进程契约）
- `module/test/` — AI 模块单测（13 个测试类）
- `docs/ai-local-design.md` — 设计稿（v3）
- `assets/` — VAD 模型说明与第三方许可
- `reference/` — 旧版 Kotlin 接口快照（已被 `module/kotlin/` 取代，仅留档）
- `fetch_vad.sh` — VAD 下载脚本（VAD 已入库，无需执行）
- `out/arm64-v8a/` — 已编译的 Android 原生库

## 环境与版本（已实测确定）

| 组件 | 版本 | 备注 |
|---|---|---|
| NDK | r26.3（r27 也可以） | `ANDROID_STL=c++_shared`，ABI `arm64-v8a` |
| llama.cpp | **b12343**，commit `3ba1ce0` | 已确认包含 `qwen35` 架构支持 |
| sherpa-onnx | **v1.12.14**，commit `26aa2fa` | C API：`SherpaOnnxCreateOfflineRecognizer` / VAD API |
| onnxruntime | **1.17.1 Android arm64 静态库** | `onnxruntime-android-arm64-v8a-static_lib-1.17.1.zip`，从 csukuangfj/onnxruntime-libs release 下载 |
| CMake | ≥ 3.19（实测 3.31.6） | SDK 自带 3.18.1 太旧，必须升级 |
| Ninja | 任意新版（实测 1.12.1） | |
| JDK | 17/21 | 仅当要跑主工程测试时需要 |

## 已踩过的坑（Windows 端实测，供参考，另一台机器可能不同）

1. **llama.cpp 编译成功**：`cmake --build ... --target libllama.a`，产物 `src/libllama.a`。GGML 静态库一起产出。
2. **sherpa-onnx 的 FetchContent 依赖**：需要预下载 kissfft / kaldi-decoder / kaldifst / cppinyin / cppjieba / cargs / asio / eigen / hclust-cpp 到 `~/Downloads/` 或构建目录，脚本会自动识别本地归档（文件名规则见上游各 `cmake/<dep>.cmake`）。
3. **onnxruntime 的坑**：sherpa-onnx 顶层 CMake 在 `ANDROID` 平台下 `FetchContent` 会自动下载 onnxruntime，但其 `cmake/onnxruntime.cmake` 只支持 Linux/macOS/Windows。必须：
   - 设置 `SHERPA_ONNX_USE_PRE_INSTALLED_ONNXRUNTIME_IF_AVAILABLE=ON`
   - 设置环境变量 `SHERPA_ONNXRUNTIME_LIB_DIR=<静态包>/lib`、`SHERPA_ONNXRUNTIME_INCLUDE_DIR=<静态包>/include`
4. **NNAPI 头文件冲突**：`ANDROID_PLATFORM=android-28` 时 `session.cc` 会 `#include "nnapi_provider_factory.h"`。若把 onnxruntime Android 动态包里的 `headers/` 整个加进 include 路径，会与静态包的 `onnxruntime_c_api.h` 重复定义。Windows 端尝试 `ANDROID_PLATFORM=android-26` 规避（此时条件 `__ANDROID_API__ >= 27` 不成立，不需要该头文件）。**另一台机器若内存充足可尝试只提取单个 `nnapi_provider_factory.h` 并打补丁，或直接用 API 26 保持与 Windows 端一致。**
5. **内存不足**：14GB 机器 `-j 8` 会 OOM（clang 进程挂起，对象文件数停滞）。建议 `-j 2` 或 `-j 1`。
6. **Qwen3.5 思考模式（本次修复的问题）**：部分 GGUF 内嵌旧版 chat template（无 `enable_thinking` 分支），模型在 assistant 轮直接进入 `<think>` 思考，用日文分析吃光 maxTokens，译文只剩半截 → 界面「日文+中文混杂」。`jni/llama_bridge.cpp` 已在 prompt 末尾强制补空 think 块（`59540ed`）；Kotlin 侧同步移除了 `/no_think` 并提高 maxTokens（见 `module/kotlin/.../AiEngineService.kt` 与 `AiPrompt.kt`）。**务必用最新 JNI 源码重编译，不要用旧版产物。**

## 任务步骤

### 1. 准备源码
```bash
git clone https://github.com/ggml-org/llama.cpp.git && cd llama.cpp && git checkout 3ba1ce0 && cd ..
git clone --depth 1 --branch v1.12.14 https://github.com/k2-fsa/sherpa-onnx.git
# 若 shallow clone 拿不到指定 commit，用完整 clone 后 checkout：
# git clone https://github.com/k2-fsa/sherpa-onnx.git && cd sherpa-onnx && git checkout 26aa2fa && cd ..
```
下载 onnxruntime 静态包：`https://github.com/csukuangfj/onnxruntime-libs/releases/download/v1.17.1/onnxruntime-android-arm64-v8a-static_lib-1.17.1.zip`

### 2–4. 编译 Android arm64 Release 原生库

从本仓库根目录运行。设定 `ANDROID_NDK_HOME`、`LLAMA_SRC`、`SHERPA_SRC` 和 `ORT_ROOT` 为 NDK、两个上游源码目录和解压后包含 `include/`、`lib/` 的 ONNX Runtime 目录的绝对路径。CMake 通过上游 target 构建并链接静态依赖。

```bash
export SHERPA_ONNXRUNTIME_INCLUDE_DIR="$ORT_ROOT/include"
export SHERPA_ONNXRUNTIME_LIB_DIR="$ORT_ROOT/lib"
cmake -S jni -B build/engine -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 -DANDROID_STL=c++_shared \
  -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF \
  -DGGML_NATIVE=OFF -DGGML_OPENMP=OFF -DGGML_CPU_ARM_ARCH=armv8-a \
  -DLLAMA_SRC="$LLAMA_SRC" -DSHERPA_SRC="$SHERPA_SRC"
cmake --build build/engine --target ai_engine -j2
```

产物为 `build/engine/libai_engine.so`。发布时使用同一 NDK 的 `llvm-strip --strip-unneeded` 处理该库，并随包放入该 NDK 的 arm64 `libc++_shared.so`。

### 5. 提交产物（本次任务核心）
把新编译的 `libai_engine.so`（以及链入的 `libc++_shared.so`）覆盖到 `out/arm64-v8a/`，并提交：
- `out/arm64-v8a/libai_engine.so`（think 修复版，替换旧产物）
- `BUILD-INFO.txt`：更新 SHA-256 / 大小，并注明「Qwen3.5 非思考模式修复已包含」

### 6. 真机验证（M0，可选但强烈建议）
用一台 arm64 Android 真机（骁龙 8 Gen 2 最佳）验证：
- 下载 `Qwen3.5-0.8B Q4_0`，翻译日文标题 → **输出应为纯简体中文，不再出现日文混杂**
- 短批翻译 < 3s、输出不含 `<think>`
- `SenseVoice-Small int8` 对 5 分钟日语音频返回带时间戳的 TSV

## 验收标准（完成定义）

- [x] `out/arm64-v8a/libai_engine.so` 已更新为 **think 修复版**（包含 `59540ed` 的修复），SHA-256 记录在 `BUILD-INFO.txt`
- [x] `BUILD-INFO.txt` 注明 Qwen3.5 非思考模式修复已包含
- [x] 用 `llvm-readelf -Ws libai_engine.so` 能查到 5 个 JNI 符号：
      `Java_com_arcaneintellect_app_data_ai_engine_LlamaBridge_nativeLoad/nativeGenerate/nativeFree`、
      `Java_com_arcaneintellect_app_data_ai_engine_SherpaBridge_nativeTranscribe/nativeCancelTranscribe`
- [x] 主工程把新 `.so` 放入 `app/src/main/jniLibs/arm64-v8a/` 后，`assembleDebug` 仍 BUILD SUCCESSFUL
- [ ] （可选）真机翻译输出为纯简体中文，不再日文混杂

## 备注

- Silero VAD 模型（643,854 字节）已随主工程入库，无需重复下载。
- 模型权重（GGUF / ONNX）不随 APK 分发，由 App 内按需下载，无需在本任务处理。
- 主工程集成由任务发起方完成；本次已用临时主工程副本验证集成。
- 产物提交回本仓库即可；主工程集成由任务发起方完成。
