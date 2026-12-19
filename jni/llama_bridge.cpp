// llama.cpp JNI 薄封装（对应 app/src/main/java/.../data/ai/engine/LlamaBridge.kt）。
//
// 契约：
//   nativeLoad(modelPath, nCtx, nThreads) -> handle(>0) / 0
//   nativeGenerate(handle, system, user, maxTokens, temperature, topP, topK, repeatPenalty) -> String（失败为空串）
//   nativeFree(handle)
//
// 设计稿 §8.2 / §10：只做「加载 / 对话模板 → 生成 / 释放」三件事；
// 提示词拼接、解析、剥离 <think>、重试都在 Kotlin 侧完成。
// 编译依赖：llama.cpp（≥ b12343，含 qwen35 架构）+ common。

#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"

namespace {

std::mutex g_mutex; // 同一时刻只允许一个加载/生成/释放操作

struct LlamaSession {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    const llama_vocab * vocab = nullptr;
    int n_ctx = 2048;
    int n_threads = 2;
    int n_batch = 512;
};

// ─────────────────────────── JNI 字符串工具 ───────────────────────────
// 标准 UTF-8 → UTF-16（JNI NewStringUTF 用的是 Modified UTF-8，4 字节字符会被截断，
// 译文里有 emoji / 生僻字时用它更稳妥）。

jstring toJString(JNIEnv * env, const std::string & utf8) {
    std::vector<jchar> out;
    out.reserve(utf8.size());
    const auto * s = reinterpret_cast<const unsigned char *>(utf8.data());
    size_t i = 0, n = utf8.size();
    while (i < n) {
        unsigned char c = s[i];
        uint32_t cp = 0;
        if (c < 0x80) {
            cp = c;
            i += 1;
        } else if ((c >> 5) == 0x6 && i + 1 < n) {
            cp = ((c & 0x1F) << 6) | (s[i + 1] & 0x3F);
            i += 2;
        } else if ((c >> 4) == 0xE && i + 2 < n) {
            cp = ((c & 0x0F) << 12) | ((s[i + 1] & 0x3F) << 6) | (s[i + 2] & 0x3F);
            i += 3;
        } else if ((c >> 3) == 0x1E && i + 3 < n) {
            cp = ((c & 0x07) << 18) | ((s[i + 1] & 0x3F) << 12) |
                 ((s[i + 2] & 0x3F) << 6) | (s[i + 3] & 0x3F);
            i += 4;
        } else {
            cp = 0xFFFD;
            i += 1;
        }
        if (cp <= 0xFFFF) {
            out.push_back(static_cast<jchar>(cp));
        } else {
            cp -= 0x10000;
            out.push_back(static_cast<jchar>(0xD800 + (cp >> 10)));
            out.push_back(static_cast<jchar>(0xDC00 + (cp & 0x3FF)));
        }
    }
    return env->NewString(out.data(), static_cast<jsize>(out.size()));
}

std::string fromJString(JNIEnv * env, jstring jstr) {
    if (jstr == nullptr) return {};
    const jsize len = env->GetStringLength(jstr);
    if (len <= 0) return {};
    const jchar * chars = env->GetStringChars(jstr, nullptr);
    if (chars == nullptr) return {};
    std::string out;
    out.reserve(static_cast<size_t>(len) * 3);
    for (jsize i = 0; i < len; ++i) {
        uint32_t cp = chars[i];
        // 代理对 → 4 字节 UTF-8
        if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < len) {
            uint32_t lo = chars[i + 1];
            if (lo >= 0xDC00 && lo <= 0xDFFF) {
                cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
                ++i;
            }
        }
        if (cp < 0x80) {
            out.push_back(static_cast<char>(cp));
        } else if (cp < 0x800) {
            out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else if (cp < 0x10000) {
            out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else {
            out.push_back(static_cast<char>(0xF0 | (cp >> 18)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        }
    }
    env->ReleaseStringChars(jstr, chars);
    return out;
}

void freeSession(LlamaSession * s) {
    if (s == nullptr) return;
    if (s->ctx != nullptr) {
        llama_free(s->ctx);
        s->ctx = nullptr;
    }
    if (s->model != nullptr) {
        llama_model_free(s->model);
        s->model = nullptr;
    }
    delete s;
}

} // namespace

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM * /*vm*/, void * /*reserved*/) {
    // 后端初始化幂等，放这里保证第一次 nativeLoad 之前已就绪
    llama_backend_init();
    return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL JNI_OnUnload(JavaVM * /*vm*/, void * /*reserved*/) {
    llama_backend_free();
}

JNIEXPORT jlong JNICALL
Java_com_arcaneintellect_app_data_ai_engine_LlamaBridge_nativeLoad(
        JNIEnv * env, jobject /*thiz*/, jstring modelPath, jint nCtx, jint nThreads) {
    if (modelPath == nullptr) return 0;
    const std::string path = fromJString(env, modelPath);
    if (path.empty()) return 0;

    std::lock_guard<std::mutex> lock(g_mutex);

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;

    llama_model * model = llama_model_load_from_file(path.c_str(), mparams);
    if (model == nullptr) return 0;

    const int ctxLen = nCtx < 512 ? 2048 : (nCtx > 8192 ? 8192 : static_cast<int>(nCtx));
    const int threads = nThreads < 1 ? 2 : (nThreads > 8 ? 8 : static_cast<int>(nThreads));

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = static_cast<uint32_t>(ctxLen);
    cparams.n_batch = 512;
    cparams.n_ubatch = 512;
    cparams.n_threads = threads;
    cparams.n_threads_batch = threads;
    cparams.embeddings = false;

    llama_context * ctx = llama_init_from_model(model, cparams);
    if (ctx == nullptr) {
        llama_model_free(model);
        return 0;
    }

    auto * session = new LlamaSession();
    session->model = model;
    session->ctx = ctx;
    session->vocab = llama_model_get_vocab(model);
    session->n_ctx = ctxLen;
    session->n_threads = threads;
    session->n_batch = 512;
    return reinterpret_cast<jlong>(session);
}

JNIEXPORT jstring JNICALL
Java_com_arcaneintellect_app_data_ai_engine_LlamaBridge_nativeGenerate(
        JNIEnv * env, jobject /*thiz*/, jlong handle, jstring jSystem, jstring jUser,
        jint maxTokens, jfloat temperature, jfloat topP, jint topK, jfloat repeatPenalty) {
    auto * session = reinterpret_cast<LlamaSession *>(handle);
    if (session == nullptr || session->ctx == nullptr || session->vocab == nullptr) {
        return toJString(env, "");
    }
    const std::string system = fromJString(env, jSystem);
    const std::string user = fromJString(env, jUser);
    if (user.empty()) return toJString(env, "");

    const int genLimit = maxTokens < 16 ? 16 : (maxTokens > 2048 ? 2048 : static_cast<int>(maxTokens));
    const float temp = temperature < 0.f ? 0.f : (temperature > 1.5f ? 1.5f : static_cast<float>(temperature));
    const float topPc = topP <= 0.f ? 0.8f : (topP > 1.f ? 1.f : static_cast<float>(topP));
    const int topKc = topK <= 0 ? 20 : static_cast<int>(topK);
    const float penalty = repeatPenalty < 1.f ? 1.05f : static_cast<float>(repeatPenalty);

    std::lock_guard<std::mutex> lock(g_mutex);
    std::string result;

    // 1. 套用 GGUF 内嵌对话模板（模板缺失时 llama_chat_apply_template 回退 ChatML）
    const char * tmpl = llama_model_chat_template(session->model, nullptr);
    llama_chat_message messages[2];
    messages[0].role = "system";
    messages[0].content = system.c_str();
    messages[1].role = "user";
    messages[1].content = user.c_str();
    const int n_messages = system.empty() ? 1 : 2;
    const llama_chat_message * first = system.empty() ? &messages[1] : &messages[0];

    std::vector<char> promptBuf(static_cast<size_t>(system.size() + user.size()) * 2 + 1024);
    int promptLen = llama_chat_apply_template(
            tmpl, first, n_messages, true, promptBuf.data(), static_cast<int>(promptBuf.size()));
    if (promptLen > static_cast<int>(promptBuf.size())) {
        promptBuf.resize(static_cast<size_t>(promptLen) + 16);
        promptLen = llama_chat_apply_template(
                tmpl, first, n_messages, true, promptBuf.data(), static_cast<int>(promptBuf.size()));
    }
    if (promptLen <= 0) {
        // 兜底：简单 ChatML 拼接
        std::string raw;
        if (!system.empty()) raw += "<|im_start|>system\n" + system + "<|im_end|>\n";
        raw += "<|im_start|>user\n" + user + "<|im_end|>\n<|im_start|>assistant\n";
        promptBuf.assign(raw.begin(), raw.end());
        promptLen = static_cast<int>(raw.size());
    }
    std::string prompt(promptBuf.data(), static_cast<size_t>(promptLen));

    // Qwen3 / Qwen3.5 非思考模式强制：部分 GGUF 内嵌的是旧版 chat template，
    // 没有 enable_thinking 分支，会在 assistant 轮直接进入 <think> 思考，
    // 用日文分析吃光 maxTokens，译文只剩半截 → 界面表现为「日文+中文混杂」。
    // 这里统一在 assistant 轮开头补一个空 think 块，强制跳过思考直接输出译文。
    // Inspect only the assistant prefix. Source text may contain literal think tags.
    const std::string marker = "<|im_start|>assistant";
    const auto turn = prompt.rfind(marker);
    char arch[64] = {};
    llama_model_meta_val_str(session->model, "general.architecture", arch, sizeof(arch));
    if (std::strncmp(arch, "qwen3", 5) == 0 && turn != std::string::npos) {
        const auto tail = prompt.find_first_not_of(" \t\r\n", turn + marker.size());
        if (tail == std::string::npos) {
            prompt += "<think>\n\n</think>\n\n";
        } else if (prompt.compare(tail, 7, "<think>") == 0 &&
                   prompt.find_first_not_of(" \t\r\n", tail + 7) == std::string::npos) {
            prompt.resize(tail);
            prompt += "<think>\n\n</think>\n\n";
        }
    }

    // 2. 分词（add_special=true 让模板里的 BOS 由分词器补）
    const int n_tokens_neg = -llama_tokenize(
            session->vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
            nullptr, 0, true, true);
    if (n_tokens_neg <= 0) return toJString(env, "");
    std::vector<llama_token> tokens(static_cast<size_t>(n_tokens_neg));
    const int n_tok = llama_tokenize(
            session->vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
            tokens.data(), static_cast<int32_t>(tokens.size()), true, true);
    if (n_tok <= 0) return toJString(env, "");
    tokens.resize(static_cast<size_t>(n_tok));

    // 3. 长度保护：提示 + 生成上限不超过 n_ctx；提示过长时从左侧截断（保留末尾指令）
    // Keep the full instructions and source text. Generation uses the remaining context.
    if (tokens.size() >= static_cast<size_t>(session->n_ctx)) return toJString(env, "");

    // Each translation starts an independent conversation, even when reusing the model.
    llama_memory_clear(llama_get_memory(session->ctx), true);

    // 4. prefill：按 n_batch 分块喂入
    for (size_t off = 0; off < tokens.size(); off += static_cast<size_t>(session->n_batch)) {
        const int chunk = static_cast<int>(
                std::min<size_t>(static_cast<size_t>(session->n_batch), tokens.size() - off));
        llama_batch batch = llama_batch_get_one(tokens.data() + off, chunk);
        if (llama_decode(session->ctx, batch) != 0) {
            return toJString(env, "");
        }
    }

    // 5. 采样链：重复惩罚 → top_k → top_p → 温度 → 分布采样
    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    sparams.no_perf = true;
    llama_sampler * chain = llama_sampler_chain_init(sparams);
    llama_sampler_chain_add(chain, llama_sampler_init_penalties(
            llama_vocab_n_tokens(session->vocab), 64, penalty, 0.0f, 0.0f));
    llama_sampler_chain_add(chain, llama_sampler_init_top_k(topKc));
    llama_sampler_chain_add(chain, llama_sampler_init_top_p(topPc, 1));
    llama_sampler_chain_add(chain, llama_sampler_init_temp(temp));
    llama_sampler_chain_add(chain, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    // 6. 逐 token 生成
    int generated = 0;
    int n_past = static_cast<int>(tokens.size());
    std::vector<char> piece(256);
    while (generated < genLimit && n_past < session->n_ctx) {
        llama_token id = llama_sampler_sample(chain, session->ctx, -1);
        if (llama_vocab_is_eog(session->vocab, id)) break;
        int pieceLen = llama_token_to_piece(
                session->vocab, id, piece.data(), static_cast<int32_t>(piece.size()), 0, true);
        if (pieceLen < 0) {
            piece.resize(static_cast<size_t>(-pieceLen));
            pieceLen = llama_token_to_piece(session->vocab, id, piece.data(), -pieceLen, 0, true);
        }
        if (pieceLen > 0) result.append(piece.data(), static_cast<size_t>(pieceLen));

        llama_batch batch = llama_batch_get_one(&id, 1);
        if (llama_decode(session->ctx, batch) != 0) break;
        ++generated;
        ++n_past;
    }
    llama_sampler_free(chain);
    return toJString(env, result);
}

JNIEXPORT void JNICALL
Java_com_arcaneintellect_app_data_ai_engine_LlamaBridge_nativeFree(
        JNIEnv * /*env*/, jobject /*thiz*/, jlong handle) {
    if (handle == 0) return;
    std::lock_guard<std::mutex> lock(g_mutex);
    freeSession(reinterpret_cast<LlamaSession *>(handle));
}

} // extern "C"
