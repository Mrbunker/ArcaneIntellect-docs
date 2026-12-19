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

#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <sstream>
#include <string>
#include <vector>

#include "sherpa-onnx/c-api/c-api.h"

#define LOG_TAG "AiNative"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

constexpr int kSampleRate = 16000;
constexpr int kWindowSize = 512; // Silero VAD 窗口（32ms）

std::mutex g_mutex;                       // 同一时刻只有一次识别
std::atomic<bool> g_cancel{false};        // 取消标志（nativeCancelTranscribe 置位）

// 当前回调的全局引用（识别期间有效；结束时释放）
JavaVM * g_vm = nullptr;
jobject g_callback = nullptr;
jmethodID g_onProgress = nullptr;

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
    JNIEnv * env = nullptr;
    int last = -1;

    void report(int percent) {
        if (env == nullptr || g_callback == nullptr || g_onProgress == nullptr) return;
        int p = std::max(0, std::min(99, percent));
        if (p <= last) return;
        if (p - last < 2 && p != 99) return;
        last = p;
        env->CallVoidMethod(g_callback, g_onProgress, p);
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
};

// 读取 16bit LE 单声道 PCM → float（-1..1）；失败返回空
std::vector<float> readPcm16(const std::string & path) {
    std::vector<float> samples;
    FILE * fp = std::fopen(path.c_str(), "rb");
    if (fp == nullptr) return samples;
    std::fseek(fp, 0, SEEK_END);
    const long size = std::ftell(fp);
    std::fseek(fp, 0, SEEK_SET);
    if (size < 2) {
        std::fclose(fp);
        return samples;
    }
    const size_t n = static_cast<size_t>(size / 2);
    std::vector<int16_t> raw(n);
    const size_t got = std::fread(raw.data(), sizeof(int16_t), n, fp);
    std::fclose(fp);
    samples.resize(got);
    for (size_t i = 0; i < got; ++i) {
        samples[i] = static_cast<float>(raw[i]) / 32768.0f;
    }
    return samples;
}

SherpaOnnxOfflineRecognizer * createRecognizer(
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
    return const_cast<SherpaOnnxOfflineRecognizer *>(rec);
}

// 识别一段语音，返回清洗前的原始文本（去掉头尾空白）
std::string recognize(
        SherpaOnnxOfflineRecognizer * rec, const float * samples, int n, int sampleOffset) {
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

    std::vector<float> samples = readPcm16(pcmPath);
    if (samples.empty()) return "ERROR:音频解码结果为空";
    const int total = static_cast<int>(samples.size());

    // 绑定进度回调全局引用
    if (callback != nullptr) {
        jclass cls = env->GetObjectClass(callback);
        g_onProgress = env->GetMethodID(cls, "onProgress", "(I)V");
        g_callback = env->NewGlobalRef(callback);
        env->DeleteLocalRef(cls);
    }

    Progress progress;
    progress.env = env;

    std::string error;
    SherpaOnnxOfflineRecognizer * rec = createRecognizer(modelDir, modelType, error);
    if (rec == nullptr) {
        if (g_callback != nullptr) { env->DeleteGlobalRef(g_callback); g_callback = nullptr; }
        g_onProgress = nullptr;
        return "ERROR:" + (error.empty() ? std::string("无法初始化语音识别") : error);
    }

    std::ostringstream tsv;

    auto emitSegment = [&](const float * segSamples, int segLen, int startSample) {
        if (segLen <= 0) return;
        if (g_cancel.load()) return;
        const std::string text = recognize(rec, segSamples, segLen, startSample);
        if (text.empty()) return;
        const long long startMs = 1000LL * startSample / kSampleRate;
        const long long endMs = 1000LL * (startSample + segLen) / kSampleRate;
        tsv << startMs << '\t' << endMs << '\t' << text << '\n';
    };

    std::vector<float> vadSamples; // 仅在有 VAD 时使用（整段读取的小文件，最长 20s/段）

    if (vadPath.empty()) {
        // 无 VAD：整段识别（长音频由模型自行处理；接口上限约 30s 较稳）
        constexpr int kChunk = kSampleRate * 25; // 25 秒一段
        for (int off = 0; off < total && !g_cancel.load(); off += kChunk) {
            const int n = std::min(kChunk, total - off);
            emitSegment(samples.data() + off, n, off);
            progress.report(static_cast<int>(10 + 89LL * (off + n) / total));
        }
    } else {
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

        const SherpaOnnxVoiceActivityDetector * vad =
                SherpaOnnxCreateVoiceActivityDetector(&vc, 60.0f);
        if (vad == nullptr) {
            // VAD 模型损坏：退回整段识别
            constexpr int kChunk = kSampleRate * 25;
            for (int off = 0; off < total && !g_cancel.load(); off += kChunk) {
                const int n = std::min(kChunk, total - off);
                emitSegment(samples.data() + off, n, off);
            }
        } else {
            auto drain = [&]() {
                while (!g_cancel.load() && !SherpaOnnxVoiceActivityDetectorEmpty(vad)) {
                    const SherpaOnnxSpeechSegment * seg =
                            SherpaOnnxVoiceActivityDetectorFront(vad);
                    if (seg != nullptr) {
                        emitSegment(seg->samples, seg->n, seg->start);
                        SherpaOnnxDestroySpeechSegment(seg);
                    }
                    SherpaOnnxVoiceActivityDetectorPop(vad);
                }
            };
            for (int off = 0; off < total && !g_cancel.load(); off += kWindowSize) {
                const int n = std::min(kWindowSize, total - off);
                SherpaOnnxVoiceActivityDetectorAcceptWaveform(vad, samples.data() + off, n);
                drain();
                progress.report(static_cast<int>(10 + 89LL * (off + n) / total));
            }
            if (!g_cancel.load()) {
                SherpaOnnxVoiceActivityDetectorFlush(vad);
                drain();
            }
            SherpaOnnxDestroyVoiceActivityDetector(vad);
        }
    }

    SherpaOnnxDestroyOfflineRecognizer(rec);
    if (g_callback != nullptr) {
        env->DeleteGlobalRef(g_callback);
        g_callback = nullptr;
    }
    g_onProgress = nullptr;
    (void)vadSamples;

    if (g_cancel.load()) return "ERROR:已取消";
    progress.report(99);
    const std::string out = tsv.str();
    if (out.empty()) return "";
    return out;
}

} // namespace

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM * vm, void * /*reserved*/) {
    g_vm = vm;
    return JNI_VERSION_1_6;
}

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
