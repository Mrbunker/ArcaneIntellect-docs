# ArcaneIntellect 本地 AI 原生库构建任务

> 目标：为 Android App「ArcaneIntellect」（`com.arcaneintellect.app`）编译本地 AI 推理原生库
> `libai_engine.so`，并把产物提交回本仓库，供主工程放入 `app/src/main/jniLibs/arm64-v8a/`。

## 背景

主工程的 Kotlin/Compose 代码、单元测试（1034 个全绿）、Debug APK 构建均已通过。
唯一缺少的是 **原生推理库**：`LlamaBridge.kt` / `SherpaBridge.kt` 通过 JNI 调用
`libai_engine.so`。当前缺库时 App 正常编译运行，但 AI 翻译 / ASR 请求会优雅降级为不可用。

本仓库包含：
- `jni/llama_bridge.cpp` — llama.cpp JNI 薄封装（翻译）
- `jni/sherpa_bridge.cpp` — sherpa-onnx JNI 薄封装（语音识别）
- `jni/CMakeLists.txt` — 把它们与三方静态库链成 `libai_engine.so`
- `reference/` — Kotlin 侧接口定义（`LlamaBridge.kt` / `SherpaBridge.kt` / `AiEngineService.kt`），**JNI 签名与返回值契约以此为准**
- `fetch_vad.sh` — Silero VAD 模型下载脚本（已在 Windows 端下载成功，文件可直接用）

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
6. `build.sh` 是通用模板，**未适配上述预下载/环境变量路径**，建议另一台机器按本 README 手写 cmake 命令，或先修改 `build.sh` 再跑。

## 任务步骤

### 1. 准备源码
```bash
git clone https://github.com/ggml-org/llama.cpp.git && cd llama.cpp && git checkout 3ba1ce0 && cd ..
git clone --depth 1 --branch v1.12.14 https://github.com/k2-fsa/sherpa-onnx.git
# 若 shallow clone 拿不到指定 commit，用完整 clone 后 checkout：
# git clone https://github.com/k2-fsa/sherpa-onnx.git && cd sherpa-onnx && git checkout 26aa2fa && cd ..
```
下载 onnxruntime 静态包：`https://github.com/csukuangfj/onnxruntime-libs/releases/download/v1.17.1/onnxruntime-android-arm64-v8a-static_lib-1.17.1.zip`

### 2. 编译 llama.cpp 静态库
```bash
cmake -S llama.cpp -B build/llama -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE=$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-28 -DANDROID_STL=c++_shared \
  -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF \
  -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF -DLLAMA_BUILD_TOOLS=OFF -DLLAMA_BUILD_SERVER=OFF
cmake --build build/llama --target libllama.a -j2
```

### 3. 编译 sherpa-onnx C API 静态库
先预下载依赖到 `~/Downloads/`（文件名规则见 `cmake/<dep>.cmake`），然后：
```bash
export SHERPA_ONNXRUNTIME_LIB_DIR=/path/to/ort-static/lib
export SHERPA_ONNXRUNTIME_INCLUDE_DIR=/path/to/ort-static/include
cmake -S sherpa-onnx -B build/sherpa -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE=$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 -DANDROID_STL=c++_shared \
  -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF \
  -DSHERPA_ONNX_ENABLE_PYTHON=OFF -DSHERPA_ONNX_ENABLE_TESTS=OFF -DSHERPA_ONNX_ENABLE_CHECK=OFF \
  -DSHERPA_ONNX_ENABLE_PORTAUDIO=OFF -DSHERPA_ONNX_ENABLE_WEBSOCKET=OFF \
  -DSHERPA_ONNX_ENABLE_C_API=ON -DSHERPA_ONNX_ENABLE_JNI=OFF \
  -DSHERPA_ONNX_ENABLE_SPEAKER_DIARIZATION=OFF \
  -DSHERPA_ONNX_USE_PRE_INSTALLED_ONNXRUNTIME_IF_AVAILABLE=ON
cmake --build build/sherpa --target sherpa-onnx-c-api -j2
```

### 4. 编译 libai_engine.so
本仓库 `jni/CMakeLists.txt` 需要传入 `LLAMA_SRC` / `LLAMA_BUILD_DIR` / `SHERPA_SRC` / `SHERPA_BUILD_DIR`：
```bash
cmake -S jni -B build/engine -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE=$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-28 -DANDROID_STL=c++_shared \
  -DCMAKE_BUILD_TYPE=Release \
  -DLLAMA_SRC=/path/to/llama.cpp -DLLAMA_BUILD_DIR=/path/to/build/llama \
  -DSHERPA_SRC=/path/to/sherpa-onnx -DSHERPA_BUILD_DIR=/path/to/build/sherpa
cmake --build build/engine -j2
```
产物：`build/engine/libai_engine.so`。若 JNI 代码因上游 API 字段变化编译失败，以**锁定版本的头文件**为准修正 `jni/*.cpp`，JNI 函数名与返回格式不能变（见 `reference/`）。

### 5. 提交产物
把 `libai_engine.so`（以及链入的 `libc++_shared.so`，若有）放到本仓库 `out/arm64-v8a/`，并提交：
- `out/arm64-v8a/libai_engine.so`
- `BUILD-INFO.txt`：记录 llama.cpp commit、sherpa-onnx tag、onnxruntime 版本、NDK 版本、每个 `.so` 的大小与 SHA-256

### 6. 真机验证（M0，可选但强烈建议）
用一台 arm64 Android 真机（骁龙 8 Gen 2 最佳）验证：
- `LlamaBridge.available == true`
- 下载 `Qwen3.5-0.8B Q4_0` 后短批翻译 < 3s、输出不含 `<think>`
- `SenseVoice-Small int8` 对 5 分钟日语音频返回带时间戳的 TSV

## 验收标准（完成定义）

- [ ] `out/arm64-v8a/libai_engine.so` 已提交，SHA-256 记录在 `BUILD-INFO.txt`
- [ ] 用 `llvm-readelf -Ws libai_engine.so` 能查到 5 个 JNI 符号：
      `Java_com_arcaneintellect_app_data_ai_engine_LlamaBridge_nativeLoad/nativeGenerate/nativeFree`、
      `Java_com_arcaneintellect_app_data_ai_engine_SherpaBridge_nativeTranscribe/nativeCancelTranscribe`
- [ ] 主工程把 `.so` 放入 `app/src/main/jniLibs/arm64-v8a/` 后，`assembleDebug` 仍 BUILD SUCCESSFUL
- [ ] （可选）真机 AI 功能可用

## 备注

- Silero VAD 模型 `silero_vad.onnx`（643,854 字节，SHA-256 `9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6`）已在 Windows 端下载并放入主工程 `app/src/main/assets/vad/`，**另一台机器无需处理 VAD**。
- 模型权重（GGUF / ONNX）不随 APK 分发，由 App 内按需下载，无需在本任务处理。
产物只需提交回本仓库即可；主工程集成由我（任务发起方）完成。
