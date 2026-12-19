import com.arcaneintellect.app.data.ai.AiModelCatalog
import com.arcaneintellect.app.data.ai.AiPrompt
import com.arcaneintellect.app.data.ai.AiPromptItem
import com.arcaneintellect.app.data.ai.AiPromptMode
import com.arcaneintellect.app.data.ai.engine.LlamaBridge
import java.io.File

// Each entry is submitted as one subtitle item, with its full two or three sentences.
fun main(args: Array<String>) {
    require(args.size == 3) { "Usage: ReplayKt MODEL_ID MODEL.gguf ja-zh.tsv" }
    val (id, weights, cases) = args
    require(id in setOf(AiModelCatalog.HY_MT3_ID, "qwen3.5-0.8b-q4"))
    check(LlamaBridge.available) { "Set java.library.path to the host JNI library directory" }
    val dedicated = id == AiModelCatalog.HY_MT3_ID
    val handle = LlamaBridge.nativeLoad(weights, if (dedicated) 2048 else 3072, 4)
    check(handle != 0L) { "Cannot load $weights" }
    try {
        println("tatoeba_id\toutput")
        for (line in File(cases).readLines().drop(1)) {
            val (caseId, _, src) = line.split('\t')
            val dst = if (dedicated) {
                val raw = LlamaBridge.nativeGenerate(handle, "", AiPrompt.hyMtUserPrompt(src), 512, 0.7f, 0.6f, 20, 1.05f)
                AiPrompt.parseHyMt(raw, src)
            } else {
                val items = listOf(AiPromptItem(1, src))
                val raw = LlamaBridge.nativeGenerate(handle, AiPrompt.systemPrompt(AiPromptMode.LYRICS),
                    AiPrompt.userPrompt(items), AiPrompt.maxTokensFor(items), 0.25f, 0.8f, 20, 1.05f)
                AiPrompt.parseRows(raw, setOf(1), mapOf(1 to src))[1] ?: run {
                    val retry = LlamaBridge.nativeGenerate(handle, AiPrompt.SINGLE_SYSTEM,
                        AiPrompt.singleUserPrompt(src), 512, 0.1f, 0.8f, 20, 1.05f)
                    AiPrompt.parseSingle(retry, src)
                }
            }
            val out = dst.orEmpty().replace("\n", "\\n").replace("\t", "\\t").replace("\r", "\\r")
            println("$caseId\t$out")
        }
    } finally {
        LlamaBridge.nativeFree(handle)
    }
}
