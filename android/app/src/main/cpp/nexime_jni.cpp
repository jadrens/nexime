#include <jni.h>

#include "pinyin_segment.hpp"
#if NEXIME_JNI_FULL_ENGINE
#include "llama_engine.hpp"
#endif

#include <atomic>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

#if defined(__ANDROID__)
#include <android/log.h>
#define NEXIME_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "NeximeJNI", __VA_ARGS__)
#define NEXIME_LOGW(...) __android_log_print(ANDROID_LOG_WARN, "NeximeJNI", __VA_ARGS__)
#define NEXIME_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "NeximeJNI", __VA_ARGS__)
#else
#include <cstdio>
#define NEXIME_LOGI(...) do { std::fprintf(stderr, "[NeximeJNI INFO] " __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#define NEXIME_LOGW(...) do { std::fprintf(stderr, "[NeximeJNI WARN] " __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#define NEXIME_LOGE(...) do { std::fprintf(stderr, "[NeximeJNI ERROR] " __VA_ARGS__); std::fprintf(stderr, "\n"); } while (0)
#endif

namespace {

/**
 * Converts a Java `jstring` (UTF-16) into standard UTF-8 `std::string`
 * (avoiding JNI Modified UTF-8 surrogate pair corruption on emoji / CJK Ext-B).
 */
std::string jstring_to_utf8(JNIEnv *env, jstring jstr) {
    if (!jstr) return {};
    const jsize len16 = env->GetStringLength(jstr);
    if (len16 <= 0) return {};
    const jchar *chars = env->GetStringCritical(jstr, nullptr);
    if (!chars) return {};

    std::string out;
    out.reserve(static_cast<size_t>(len16) * 3);
    for (jsize i = 0; i < len16; ++i) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < len16) {
            const uint32_t low = chars[i + 1];
            if (low >= 0xDC00 && low <= 0xDFFF) {
                cp = 0x10000 + (((cp - 0xD800) << 10) | (low - 0xDC00));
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
    env->ReleaseStringCritical(jstr, chars);
    return out;
}

/**
 * Converts a standard UTF-8 `std::string` into a Java `jstring` via UTF-16 code units.
 */
jstring utf8_to_jstring(JNIEnv *env, const std::string &utf8) {
    if (utf8.empty()) {
        return env->NewStringUTF("");
    }
    std::vector<jchar> u16;
    u16.reserve(utf8.size());
    size_t i = 0;
    const size_t n = utf8.size();
    while (i < n) {
        uint32_t cp = 0;
        const unsigned char b0 = static_cast<unsigned char>(utf8[i]);
        if (b0 < 0x80) {
            cp = b0;
            i += 1;
        } else if ((b0 >> 5) == 0x6 && i + 1 < n) {
            cp = ((b0 & 0x1F) << 6) | (static_cast<unsigned char>(utf8[i + 1]) & 0x3F);
            i += 2;
        } else if ((b0 >> 4) == 0xE && i + 2 < n) {
            cp = ((b0 & 0x0F) << 12) |
                 ((static_cast<unsigned char>(utf8[i + 1]) & 0x3F) << 6) |
                 (static_cast<unsigned char>(utf8[i + 2]) & 0x3F);
            i += 3;
        } else if ((b0 >> 3) == 0x1E && i + 3 < n) {
            cp = ((b0 & 0x07) << 18) |
                 ((static_cast<unsigned char>(utf8[i + 1]) & 0x3F) << 12) |
                 ((static_cast<unsigned char>(utf8[i + 2]) & 0x3F) << 6) |
                 (static_cast<unsigned char>(utf8[i + 3]) & 0x3F);
            i += 4;
        } else {
            cp = 0xFFFD;
            i += 1;
        }

        if (cp <= 0xFFFF) {
            u16.push_back(static_cast<jchar>(cp));
        } else {
            cp -= 0x10000;
            u16.push_back(static_cast<jchar>(0xD800 | (cp >> 10)));
            u16.push_back(static_cast<jchar>(0xDC00 | (cp & 0x3FF)));
        }
    }
    return env->NewString(u16.data(), static_cast<jsize>(u16.size()));
}

jobjectArray vector_to_jstring_array(JNIEnv *env, const std::vector<std::string> &items) {
    jclass strCls = env->FindClass("java/lang/String");
    if (!strCls) return nullptr;
    jstring emptyStr = env->NewStringUTF("");
    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(items.size()), strCls, emptyStr);
    env->DeleteLocalRef(emptyStr);
    if (!arr) {
        env->DeleteLocalRef(strCls);
        return nullptr;
    }
    for (size_t i = 0; i < items.size(); ++i) {
        jstring elem = utf8_to_jstring(env, items[i]);
        env->SetObjectArrayElement(arr, static_cast<jsize>(i), elem);
        env->DeleteLocalRef(elem);
    }
    env->DeleteLocalRef(strCls);
    return arr;
}

jobject make_predict_response(
    JNIEnv *env,
    bool ok,
    const std::vector<std::string> &candidates,
    const std::vector<std::string> &segments,
    double latency_ms,
    const std::string &error
) {
    jclass respCls = env->FindClass("dev/nexime/ime/NativePredictResponse");
    if (!respCls) return nullptr;

    jmethodID ctor = env->GetMethodID(
        respCls,
        "<init>",
        "(Z[Ljava/lang/String;[Ljava/lang/String;DLjava/lang/String;)V"
    );
    if (!ctor) {
        env->DeleteLocalRef(respCls);
        return nullptr;
    }

    jobjectArray jCands = vector_to_jstring_array(env, candidates);
    jobjectArray jSegs = vector_to_jstring_array(env, segments);
    jstring jErr = utf8_to_jstring(env, error);

    jobject obj = env->NewObject(
        respCls,
        ctor,
        ok ? JNI_TRUE : JNI_FALSE,
        jCands,
        jSegs,
        static_cast<jdouble>(latency_ms),
        jErr
    );

    if (jCands) env->DeleteLocalRef(jCands);
    if (jSegs) env->DeleteLocalRef(jSegs);
    if (jErr) env->DeleteLocalRef(jErr);
    env->DeleteLocalRef(respCls);
    return obj;
}

struct NeximeJniHolder {
    std::atomic<uint64_t> cancel_epoch{0};
#if NEXIME_JNI_FULL_ENGINE
    qwen_pinyin::LlamaPinyinEngine engine;
#else
    std::atomic<bool> sleeping{true};
#endif
};

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_dev_nexime_ime_NativeEngineBridge_nativeInit(
    JNIEnv *env,
    jobject /*thiz*/,
    jstring jModelPath,
    jstring jLexiconPath,
    jstring jTypoGraphPath,
    jint nThreads,
    jint nGpuLayers,
    jint numBeams,
    jint nCtx,
    jint idleSleepSec,
    jboolean lazyLoad
) {
    auto holder = std::make_unique<NeximeJniHolder>();
    const std::string modelPath = jstring_to_utf8(env, jModelPath);
    const std::string lexiconPath = jstring_to_utf8(env, jLexiconPath);
    const std::string typoGraphPath = jstring_to_utf8(env, jTypoGraphPath);

#if NEXIME_JNI_FULL_ENGINE
    qwen_pinyin::EngineConfig cfg;
    cfg.model_path = modelPath;
    cfg.lexicon_path = lexiconPath;
    cfg.typo_graph_path = typoGraphPath;
    cfg.n_threads = static_cast<int>(nThreads);
    cfg.n_gpu_layers = static_cast<int>(nGpuLayers);
    cfg.num_beams = static_cast<int>(numBeams);
    cfg.n_ctx = static_cast<int>(nCtx);
    cfg.idle_sleep_sec = static_cast<int>(idleSleepSec);
    cfg.lazy_load = (lazyLoad == JNI_TRUE);

    if (!holder->engine.init(cfg)) {
        NEXIME_LOGW(
            "LlamaPinyinEngine::init failed (model=%s, lexicon=%s); Phase-0 SQLite fallback stays active",
            modelPath.c_str(),
            lexiconPath.c_str()
        );
        return 0;
    }

    NEXIME_LOGI(
        "Initialized LlamaPinyinEngine (threads=%d, gpu_layers=%d, lazy_load=%d)",
        cfg.n_threads,
        cfg.n_gpu_layers,
        cfg.lazy_load ? 1 : 0
    );
#else
    (void)nThreads;
    (void)nGpuLayers;
    (void)numBeams;
    (void)nCtx;
    (void)idleSleepSec;
    (void)lazyLoad;
    NEXIME_LOGI(
        "Initialized NeximeJniHolder in lightweight stub mode (model=%s, lexicon=%s)",
        modelPath.c_str(),
        lexiconPath.c_str()
    );
#endif

    return reinterpret_cast<jlong>(holder.release());
}

JNIEXPORT jobject JNICALL
Java_dev_nexime_ime_NativeEngineBridge_nativePredict(
    JNIEnv *env,
    jobject /*thiz*/,
    jlong enginePtr,
    jstring jCtx,
    jstring jPyRaw,
    jint topK,
    jboolean useHybrid,
    jboolean typoTolerant
) {
    if (enginePtr == 0) return nullptr;
    auto *holder = reinterpret_cast<NeximeJniHolder *>(enginePtr);

    const std::string ctx = qwen_pinyin::utf8_tail(jstring_to_utf8(env, jCtx), 96);
    const std::string pyRaw = jstring_to_utf8(env, jPyRaw);

#if NEXIME_JNI_FULL_ENGINE
    const uint64_t request_epoch = holder->cancel_epoch.load(std::memory_order_acquire);

    qwen_pinyin::PredictOptions opts;
    opts.ctx = ctx;
    opts.py_raw = pyRaw;
    opts.top_k = static_cast<int>(topK);
    opts.use_hybrid = (useHybrid == JNI_TRUE);
    opts.typo_tolerant = (typoTolerant == JNI_TRUE);
    opts.should_cancel = [holder, request_epoch]() -> bool {
        return holder->cancel_epoch.load(std::memory_order_relaxed) != request_epoch;
    };

    qwen_pinyin::PredictResult res = holder->engine.predict(opts);
    return make_predict_response(env, res.ok, res.candidates, res.segments, res.latency_ms, res.error);
#else
    (void)topK;
    (void)useHybrid;
    (void)typoTolerant;
    const auto parsed = qwen_pinyin::parse_py_input(pyRaw);
    return make_predict_response(
        env,
        false,
        {},
        parsed.chunks,
        0.0,
        "NEXIME_JNI_FULL_ENGINE=0 (stub build)"
    );
#endif
}

JNIEXPORT void JNICALL
Java_dev_nexime_ime_NativeEngineBridge_nativeCancelCurrent(
    JNIEnv * /*env*/,
    jobject /*thiz*/,
    jlong enginePtr
) {
    if (enginePtr == 0) return;
    auto *holder = reinterpret_cast<NeximeJniHolder *>(enginePtr);
    holder->cancel_epoch.fetch_add(1, std::memory_order_release);
}

JNIEXPORT jboolean JNICALL
Java_dev_nexime_ime_NativeEngineBridge_nativeWarmup(
    JNIEnv * /*env*/,
    jobject /*thiz*/,
    jlong enginePtr
) {
    if (enginePtr == 0) return JNI_FALSE;
    auto *holder = reinterpret_cast<NeximeJniHolder *>(enginePtr);
#if NEXIME_JNI_FULL_ENGINE
    return holder->engine.wakeup() ? JNI_TRUE : JNI_FALSE;
#else
    holder->sleeping.store(false, std::memory_order_release);
    return JNI_TRUE;
#endif
}

JNIEXPORT jboolean JNICALL
Java_dev_nexime_ime_NativeEngineBridge_nativeSleep(
    JNIEnv * /*env*/,
    jobject /*thiz*/,
    jlong enginePtr
) {
    if (enginePtr == 0) return JNI_FALSE;
    auto *holder = reinterpret_cast<NeximeJniHolder *>(enginePtr);
    holder->cancel_epoch.fetch_add(1, std::memory_order_release);
#if NEXIME_JNI_FULL_ENGINE
    return holder->engine.sleep_now() ? JNI_TRUE : JNI_FALSE;
#else
    holder->sleeping.store(true, std::memory_order_release);
    return JNI_TRUE;
#endif
}

JNIEXPORT jboolean JNICALL
Java_dev_nexime_ime_NativeEngineBridge_nativeIsSleeping(
    JNIEnv * /*env*/,
    jobject /*thiz*/,
    jlong enginePtr
) {
    if (enginePtr == 0) return JNI_TRUE;
    auto *holder = reinterpret_cast<NeximeJniHolder *>(enginePtr);
#if NEXIME_JNI_FULL_ENGINE
    return holder->engine.is_sleeping() ? JNI_TRUE : JNI_FALSE;
#else
    return holder->sleeping.load(std::memory_order_acquire) ? JNI_TRUE : JNI_FALSE;
#endif
}

JNIEXPORT void JNICALL
Java_dev_nexime_ime_NativeEngineBridge_nativeRelease(
    JNIEnv * /*env*/,
    jobject /*thiz*/,
    jlong enginePtr
) {
    if (enginePtr == 0) return;
    auto *holder = reinterpret_cast<NeximeJniHolder *>(enginePtr);
    holder->cancel_epoch.fetch_add(1, std::memory_order_release);
    delete holder;
}

} // extern "C"
