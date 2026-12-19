# 日语短段落离线翻译回归

本组含 12 个独立条目，每条两至三句话。日语原句及 Tatoeba 上标注的所有者见 [ja-zh.tsv](ja-zh.tsv)。保留每条原文和标点，中文参考译意和检查点由本项目撰写。原文使用 [CC BY 2.0 FR](https://creativecommons.org/licenses/by/2.0/fr/) 许可。将每行的 `tatoeba_id` 代入 `https://tatoeba.org/ja/sentences/show/<id>` 可查看原始条目。

## 评阅方法

把每个条目整体交给模型，使用同一份来源和检查点。逐项核对施受关系、否定、动作顺序、数量和请求语气，允许自然的同义译法。覆盖检查点且语义准确记为「通过」，有局部歧义或额外含义记为「偏差」，缺少主要信息记为「漏译」，关键事实翻反或仍输出日文记为「错译」。

[逐条结果](results.tsv) 保留本次原始输出与人工判定。Hy-MT3 1.8B Q4_K_M 通过 8/12，Qwen3.5 0.8B Q4_0 通过 1/12。两者都错译了筷子的量词和道谢的方向。每个模型只跑一轮，原生采样未固定种子。公开语料可能出现在训练数据中，小样本结果仅供版本回归使用。

## 复跑

从仓库根目录执行。使用 Kotlin 2.2.10、JDK 21 和与运行主机架构匹配的 JNI 库。本次为 macOS arm64，CPU 4 线程，llama.cpp 版本见根目录 BUILD-INFO.txt。主机库由该版本的 libllama 和本仓库 jni/llama_bridge.cpp 编译为 libai_engine.dylib，并链接同架构的 libllama。本机测试只需要 llama 桥接层。模型文件按 AiModelCatalog 中固定版本和 SHA-256 校验。

```sh
ai=module/kotlin/com/arcaneintellect/app/data/ai
kotlinc "$ai/AiModelCatalog.kt" "$ai/AiPrompt.kt" "$ai/AiLang.kt" \
  "$ai/engine/LlamaBridge.kt" evaluation/Replay.kt -include-runtime -d replay.jar

java -Djava.library.path="$JNI_DIR" -jar replay.jar \
  hy-mt3-1.8b-q4 "$HY_MT3_GGUF" evaluation/ja-zh.tsv > hy-mt3.tsv
java -Djava.library.path="$JNI_DIR" -jar replay.jar \
  qwen3.5-0.8b-q4 "$QWEN_GGUF" evaluation/ja-zh.tsv > qwen.tsv
```

回放使用生产代码中的提示、解析器和 JNI。Qwen 每个条目单独走一个编号的字幕请求，解析失败时走单句重试；为便于同一权重复用句柄，回放中 Qwen 上下文固定为 3072。Hy-MT3 按官方单段模板使用 2048 上下文。空输出字段表示没有得到可用译文。新的采样输出按同样的检查点重新评阅。
