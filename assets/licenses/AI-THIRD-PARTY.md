# 本地 AI 第三方组件与模型许可

本 App 的「本地 AI」功能不内置任何模型权重；模型由用户在设置页按需下载（或从本地导入）。
以下为运行时组件与可选模型清单的许可说明，完整许可文本以各项目仓库为准。

## 原生运行时（随 APK 打包）

| 组件 | 许可 | 出处 |
|---|---|---|
| llama.cpp | MIT | https://github.com/ggml-org/llama.cpp |
| sherpa-onnx | Apache-2.0 | https://github.com/k2-fsa/sherpa-onnx |
| onnxruntime（sherpa-onnx 内置） | MIT | https://github.com/microsoft/onnxruntime |
| Silero VAD | 见模型发布页（通常为 MIT） | https://github.com/snakers4/silero-vad ；导出文件来自 k2-fsa sherpa-onnx asr-models 发布页 |

> 随包 `assets/vad/silero_vad.onnx` 使用前请按上述发布页核对许可文本并在此处补充署名。

## 翻译模型（GGUF，用户按需下载）

| 模型 | 上游仓库 | 许可 |
|---|---|---|
| Qwen3.5 0.8B（Q4_0 / Q8_0） | `ggml-org/Qwen3.5-0.8B-GGUF` | Apache-2.0 |
| Hy-MT3 1.8B（Q4_K_M，腾讯混元专用翻译模型） | `tencent/Hy-MT3-1.8B-GGUF` | Apache-2.0 |
| Qwen3.5 2B（UD-Q4_K_XL） | `unsloth/Qwen3.5-2B-GGUF` | Apache-2.0 |
| Qwen3.5 4B（Q4_K_M） | `ggml-org/Qwen3.5-4B-GGUF` | Apache-2.0 |
| Qwen3 0.6B（Q4_0） | `ggml-org/Qwen3-0.6B-GGUF` | Apache-2.0 |
| Qwen3 1.7B（Q4_K_M） | `ggml-org/Qwen3-1.7B-GGUF` | Apache-2.0 |

Apache-2.0 全文：https://www.apache.org/licenses/LICENSE-2.0

## 语音识别模型（ONNX，用户按需下载）

| 模型 | 上游仓库 | 许可 |
|---|---|---|
| SenseVoice-Small int8 | `csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17` / ModelScope `pengzhendong/sherpa-onnx-sense-voice-zh-en-ja-ko-yue` | FunASR Model License（以模型仓库 LICENSE 为准） |
| Dolphin Base CTC int8 | `csukuangfj/sherpa-onnx-dolphin-base-ctc-multi-lang-int8-2025-04-02` | Apache-2.0 |

## 用户本地导入的 GGUF

本地导入的模型来自用户设备，来源与许可由用户自行确认；App 不提供其下载与更新。
