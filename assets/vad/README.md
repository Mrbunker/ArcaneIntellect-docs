# assets/vad

`silero_vad.onnx` 是随 APK 打包的 Silero VAD 模型（16kHz 版，约 629KB），由
`tools/native/fetch_vad.sh` 下载，**不随模型目录下载、不参与模型校验**。

- 来源：`https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx`
- 使用方：`data/ai/engine/AiEngineService.kt` 首次识别时解压到 `filesDir/ai/vad/silero_vad.onnx`
  并把路径传给 `SherpaBridge.nativeTranscribe`

> 当前状态：文件尚未提交入库（见 `docs/ai-local-design.md` §10 M0 待办）。
> 缺失时 `AiEngineService` 会自动退化为「不切段、整段识别」，语音识别仍可用，只是长音频逐行
> 时间轴不够细。补齐方式：`bash tools/native/fetch_vad.sh`，核对 SHA-256 后提交
> `silero_vad.onnx` 与 `silero_vad.onnx.sha256`。

许可与署名见 `../licenses/AI-THIRD-PARTY.md`。
