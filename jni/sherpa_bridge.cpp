// sherpa-onnx JNI 薄封装（对应 app/src/main/java/.../data/ai/engine/SherpaBridge.kt）。
//
// 契约：
//   nativeTranscribe(modelDir, pcmPath, modelType, vadPath, callback) -> TSV / "ERROR:..."
//     - modelType: 0 = SenseVoice（model.int8.onnx + tokens.txt），1 = Dolphin Base CTC
//     - pcmPath: 16kHz / 单声道 / 16bit LE 裸 PCM（由 Kotlin 侧 AiAudioDecoder 产出）
//     - vadPath: Silero VAD onnx；为空时整段送入识别器
//     - 返回每行 `startMs\tendMs\ttext`；失败返回 `ERROR:中文原因`
//   nativeCancelTranscribe()：从任意线程置取消标志，识别在下一个窗口/段边界退出
//
// 编译依赖：sherpa-onnx C API（含 SenseVoice、Dolphin、Silero VAD）。
// 版本升级时若结构体字段变化，以锁定版本 sherpa-onnx/c-api/c-api.h 为准。

#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <memory>
#include <limits>
#include <mutex>
#include <sstream>
#include <string>
#include <vector>

#include "sherpa-onnx/c-api/c-api.h"

namespace {

constexpr int kSampleRate = 16000;
constexpr int kWindowSize = 512; // Silero VAD 窗口（32ms）

std::mutex g_mutex;                       // 同一时刻只有一次识别
std::atomic<bool> g_cancel{false};        // 取消标志（nativeCancelTranscribe 置位）

// JNI UTF-8 → UTF-16 输出（避免 Modified UTF-8 截断 4 字节字符）
jstring toJString(JNIEnv * env, const std::string & utf8) {
    std::vector<jchar> out;
    out.reserve(utf8.size());
    const auto * s = reinterpret_cast<const unsigned char *>(utf8.data());
    size_t i = 0, n = utf8.size();
    while (i < n) {
        unsigned char c = s[i];
        uint32_t cp = 0;
        if (c < 0x80) {
            cp = c; i += 1;
        } else if ((c >> 5) == 0x6 && i + 1 < n) {
            cp = ((c & 0x1F) << 6) | (s[i + 1] & 0x3F); i += 2;
        } else if ((c >> 4) == 0xE && i + 2 < n) {
            cp = ((c & 0x0F) << 12) | ((s[i + 1] & 0x3F) << 6) | (s[i + 2] & 0x3F); i += 3;
        } else if ((c >> 3) == 0x1E && i + 3 < n) {
            cp = ((c & 0x07) << 18) | ((s[i + 1] & 0x3F) << 12) |
                 ((s[i + 2] & 0x3F) << 6) | (s[i + 3] & 0x3F); i += 4;
        } else {
            cp = 0xFFFD; i += 1;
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

std::string jstringToUtf8(JNIEnv * env, jstring s) { return fromJString(env, s); }

// 进度回报（0..99），节流到约每 2% 一次
struct Progress {
    JNIEnv * env;
    jobject callback;
    jmethodID method;
    int last = -2;

    void report(int percent) {
        if (callback == nullptr || method == nullptr) return;
        int p = std::max(0, std::min(99, percent));
        if (p <= last) return;
        if (p - last < 2 && p != 99) return;
        last = p;
        env->CallVoidMethod(callback, method, p);
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
};

const SherpaOnnxOfflineRecognizer * createRecognizer(
        const std::string & modelDir, int modelType, std::string & error) {
    SherpaOnnxOfflineRecognizerConfig config;
    std::memset(&config, 0, sizeof(config));
    config.feat_config.sample_rate = kSampleRate;
    config.feat_config.feature_dim = 80;
    config.decoding_method = "greedy_search";

    const std::string modelPath = modelDir + "/model.int8.onnx";
    const std::string tokensPath = modelDir + "/tokens.txt";
    if (modelType == 0) {
        // SenseVoice：语言自动（空串），启用逆文本正则化（数字 / 标点）
        config.model_config.sense_voice.model = modelPath.c_str();
        config.model_config.sense_voice.language = "";
        config.model_config.sense_voice.use_itn = 1;
    } else {
        // Dolphin Base CTC
        config.model_config.dolphin.model = modelPath.c_str();
    }
    config.model_config.tokens = tokensPath.c_str();
    config.model_config.num_threads = 2;
    config.model_config.provider = "cpu";
    config.model_config.debug = 0;

    const SherpaOnnxOfflineRecognizer * rec = SherpaOnnxCreateOfflineRecognizer(&config);
    if (rec == nullptr) {
        error = "无法加载语音识别模型（请确认模型文件完整且设备为 arm64）";
    }
    return rec;
}

// 识别一段语音，返回清洗前的原始文本（去掉头尾空白）
std::string recognize(
        const SherpaOnnxOfflineRecognizer * rec, const float * samples, int n) {
    const SherpaOnnxOfflineStream * stream = SherpaOnnxCreateOfflineStream(rec);
    if (stream == nullptr) return {};
    SherpaOnnxAcceptWaveformOffline(stream, kSampleRate, samples, n);
    SherpaOnnxDecodeOfflineStream(rec, stream);
    const SherpaOnnxOfflineRecognizerResult * result = SherpaOnnxGetOfflineStreamResult(stream);
    std::string text;
    if (result != nullptr && result->text != nullptr) {
        text = result->text;
        while (!text.empty() && (text.front() == ' ' || text.front() == '\t')) text.erase(text.begin());
        while (!text.empty() && (text.back() == ' ' || text.back() == '\n' || text.back() == '\r')) text.pop_back();
    }
    if (result != nullptr) SherpaOnnxDestroyOfflineRecognizerResult(result);
    SherpaOnnxDestroyOfflineStream(stream);
    return text;
}

std::string transcribeInternal(
        JNIEnv * env, const std::string & modelDir, const std::string & pcmPath,
        int modelType, const std::string & vadPath, jobject callback) {
    // 参数校验
    FILE * probe = std::fopen((modelDir + "/model.int8.onnx").c_str(), "rb");
    if (probe == nullptr) return "ERROR:语音识别模型文件缺失，请重新下载";
    std::fclose(probe);

    std::unique_ptr<FILE, decltype(&std::fclose)> pcm(std::fopen(pcmPath.c_str(), "rb"), std::fclose);
    if (!pcm || std::fseek(pcm.get(), 0, SEEK_END) != 0) return "ERROR:无法读取音频";
    const long bytes = std::ftell(pcm.get());
    if (bytes < 2 || bytes % 2 != 0) return "ERROR:音频解码结果无效";
    const long total = bytes / 2;
    if (total > std::numeric_limits<int>::max()) return "ERROR:音频过长";
    std::rewind(pcm.get());

    jmethodID method = nullptr;
    if (callback) {
        jclass cls = env->GetObjectClass(callback);
        method = env->GetMethodID(cls, "onProgress", "(I)V");
        env->DeleteLocalRef(cls);
        if (!method) return {};
    }
    Progress progress{env, callback, method};
    progress.report(0);
    if (g_cancel.load()) return "ERROR:已取消";
    std::string error;
    std::unique_ptr<const SherpaOnnxOfflineRecognizer, decltype(&SherpaOnnxDestroyOfflineRecognizer)>
            rec(createRecognizer(modelDir, modelType, error), SherpaOnnxDestroyOfflineRecognizer);
    if (!rec) return "ERROR:" + error;

    std::ostringstream tsv;

    auto emitSegment = [&](const float * segSamples, int segLen, int startSample) {
        if (segLen <= 0) return;
        if (g_cancel.load()) return;
        const std::string text = recognize(rec.get(), segSamples, segLen);
        if (text.empty()) return;
        const long long startMs = 1000LL * startSample / kSampleRate;
        const long long endMs = 1000LL * (startSample + segLen) / kSampleRate;
        tsv << startMs << '\t' << endMs << '\t' << text << '\n';
    };

    std::unique_ptr<const SherpaOnnxVoiceActivityDetector, decltype(&SherpaOnnxDestroyVoiceActivityDetector)>
            vad(nullptr, SherpaOnnxDestroyVoiceActivityDetector);
    if (!vadPath.empty()) {
        SherpaOnnxVadModelConfig vc;
        std::memset(&vc, 0, sizeof(vc));
        vc.silero_vad.model = vadPath.c_str();
        vc.silero_vad.threshold = 0.5f;
        vc.silero_vad.min_silence_duration = 0.25f;
        vc.silero_vad.min_speech_duration = 0.25f;
        vc.silero_vad.max_speech_duration = 20.0f;
        vc.silero_vad.window_size = kWindowSize;
        vc.sample_rate = kSampleRate;
        vc.num_threads = 1;
        vc.provider = "cpu";
        vc.debug = 0;

        vad.reset(SherpaOnnxCreateVoiceActivityDetector(&vc, 60.0f));
    }
    auto drain = [&]() {
        while (!g_cancel.load() && !SherpaOnnxVoiceActivityDetectorEmpty(vad.get())) {
            std::unique_ptr<const SherpaOnnxSpeechSegment, decltype(&SherpaOnnxDestroySpeechSegment)>
                    seg(SherpaOnnxVoiceActivityDetectorFront(vad.get()), SherpaOnnxDestroySpeechSegment);
            if (seg) emitSegment(seg->samples, seg->n, seg->start);
            SherpaOnnxVoiceActivityDetectorPop(vad.get());
        }
    };

    const int chunk = vad ? kWindowSize : kSampleRate * 25;
    std::vector<int16_t> raw(chunk);
    std::vector<float> samples(chunk);
    for (long offset = 0; offset < total && !g_cancel.load(); ) {
        const int n = static_cast<int>(std::min<long>(chunk, total - offset));
        if (std::fread(raw.data(), sizeof(int16_t), n, pcm.get()) != static_cast<size_t>(n))
            return "ERROR:音频读取中断";
        for (int i = 0; i < n; ++i) samples[i] = raw[i] / 32768.0f;
        if (vad) {
            SherpaOnnxVoiceActivityDetectorAcceptWaveform(vad.get(), samples.data(), n);
            drain();
        } else {
            emitSegment(samples.data(), n, static_cast<int>(offset));
        }
        offset += n;
        progress.report(static_cast<int>(10 + 89LL * offset / total));
    }
    if (vad && !g_cancel.load()) {
        SherpaOnnxVoiceActivityDetectorFlush(vad.get());
        drain();
    }

    if (g_cancel.load()) return "ERROR:已取消";
    progress.report(99);
    const std::string out = tsv.str();
    if (out.empty()) return "";
    return out;
}

} // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_arcaneintellect_app_data_ai_engine_SherpaBridge_nativeTranscribe(
        JNIEnv * env, jobject /*thiz*/, jstring jModelDir, jstring jPcmPath,
        jint modelType, jstring jVadPath, jobject callback) {
    const std::string modelDir = jstringToUtf8(env, jModelDir);
    const std::string pcmPath = jstringToUtf8(env, jPcmPath);
    const std::string vadPath = jstringToUtf8(env, jVadPath);
    if (modelDir.empty() || pcmPath.empty()) return toJString(env, "ERROR:参数不完整");

    std::lock_guard<std::mutex> lock(g_mutex);
    g_cancel.store(false);

    std::string result;
    try {
        result = transcribeInternal(
                env, modelDir, pcmPath, static_cast<int>(modelType), vadPath, callback);
    } catch (const std::exception & e) {
        result = std::string("ERROR:") + e.what();
    } catch (...) {
        result = "ERROR:识别过程出现异常";
    }
    return toJString(env, result);
}

JNIEXPORT void JNICALL
Java_com_arcaneintellect_app_data_ai_engine_SherpaBridge_nativeCancelTranscribe(
        JNIEnv * /*env*/, jobject /*thiz*/) {
    g_cancel.store(true);
}

} // extern "C"
