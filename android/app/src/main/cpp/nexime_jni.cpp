#include <jni.h>

#include "pinyin_segment.hpp"
#if NEXIME_JNI_FULL_ENGINE
#include "llama_engine.hpp"
#endif

#include <atomic>
#include <climits>
#include <cstdint>
#include <exception>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <utility>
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
 * Converts a Java `jstring` (UTF-16) into standard well-formed UTF-8 `std::string`.
 * - Uses `GetStringRegion` (no heap allocation inside a `GetStringCritical` GC-pinning section).
 * - Replaces any unpaired UTF-16 high/low surrogate (such as a split surrogate at boundary
 *   of `InputConnection.getTextBeforeCursor(96, 0)`) with `U+FFFD` instead of ill-formed CESU-8.
 */
std::string jstring_to_utf8(JNIEnv *env, jstring jstr) {
    if (!env || !jstr || env->ExceptionCheck()) return {};
    const jsize len16 = env->GetStringLength(jstr);
    if (env->ExceptionCheck() || len16 <= 0) return {};

    std::vector<jchar> buf(static_cast<size_t>(len16));
    env->GetStringRegion(jstr, 0, len16, buf.data());
    if (env->ExceptionCheck()) {
        return {};
    }

    std::string out;
    out.reserve(static_cast<size_t>(len16) * 3);
    for (size_t i = 0; i < buf.size(); ++i) {
        uint32_t cp = buf[i];
        if (cp >= 0xD800u && cp <= 0xDBFFu) {
            if (i + 1 < buf.size()) {
                const uint32_t low = buf[i + 1];
                if (low >= 0xDC00u && low <= 0xDFFFu) {
                    cp = 0x10000u + (((cp - 0xD800u) << 10) | (low - 0xDC00u));
                    ++i;
                } else {
                    cp = 0xFFFDu;
                }
            } else {
                cp = 0xFFFDu;
            }
        } else if (cp >= 0xDC00u && cp <= 0xDFFFu) {
            cp = 0xFFFDu;
        }

        if (cp < 0x80u) {
            out.push_back(static_cast<char>(cp));
        } else if (cp < 0x800u) {
            out.push_back(static_cast<char>(0xC0u | (cp >> 6)));
            out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        } else if (cp < 0x10000u) {
            out.push_back(static_cast<char>(0xE0u | (cp >> 12)));
            out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
            out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        } else {
            out.push_back(static_cast<char>(0xF0u | (cp >> 18)));
            out.push_back(static_cast<char>(0x80u | ((cp >> 12) & 0x3Fu)));
            out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
            out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
        }
    }
    return out;
}

/**
 * Converts a standard UTF-8 `std::string` into a Java `jstring` via validated UTF-16 code units.
 * Enforces Unicode Standard Table 3-7 well-formedness (continuation bytes, no overlongs,
 * no UTF-8 surrogates `U+D800..U+DFFF`, `cp <= U+10FFFF`) and replaces maximal invalid
 * subparts with `U+FFFD` so partial byte-level BPE outputs can never corrupt UTF-16 surrogates.
 */
jstring utf8_to_jstring(JNIEnv *env, const std::string &utf8) {
    if (!env || env->ExceptionCheck()) return nullptr;
    if (utf8.empty()) {
        const jchar emptyChar = 0;
        return env->NewString(&emptyChar, 0);
    }

    std::vector<jchar> u16;
    u16.reserve(utf8.size());
    size_t i = 0;
    const size_t n = utf8.size();
    while (i < n) {
        uint32_t cp = 0xFFFDu;
        const unsigned char b0 = static_cast<unsigned char>(utf8[i]);
        if (b0 < 0x80u) {
            cp = b0;
            i += 1;
        } else if (b0 >= 0xC2u && b0 <= 0xDFu) {
            if (i + 1 < n) {
                const unsigned char b1 = static_cast<unsigned char>(utf8[i + 1]);
                if ((b1 & 0xC0u) == 0x80u) {
                    cp = ((static_cast<uint32_t>(b0 & 0x1Fu)) << 6) |
                         static_cast<uint32_t>(b1 & 0x3Fu);
                    i += 2;
                } else {
                    i += 1;
                }
            } else {
                i += 1;
            }
        } else if (b0 >= 0xE0u && b0 <= 0xEFu) {
            if (i + 1 < n) {
                const unsigned char b1 = static_cast<unsigned char>(utf8[i + 1]);
                const bool b1Valid =
                    (b0 == 0xE0u) ? (b1 >= 0xA0u && b1 <= 0xBFu) :
                    (b0 == 0xEDu) ? (b1 >= 0x80u && b1 <= 0x9Fu) :
                                    ((b1 & 0xC0u) == 0x80u);
                if (!b1Valid) {
                    i += 1;
                } else if (i + 2 < n) {
                    const unsigned char b2 = static_cast<unsigned char>(utf8[i + 2]);
                    if ((b2 & 0xC0u) == 0x80u) {
                        cp = ((static_cast<uint32_t>(b0 & 0x0Fu)) << 12) |
                             ((static_cast<uint32_t>(b1 & 0x3Fu)) << 6) |
                             static_cast<uint32_t>(b2 & 0x3Fu);
                        i += 3;
                    } else {
                        i += 2;
                    }
                } else {
                    i += 2;
                }
            } else {
                i += 1;
            }
        } else if (b0 >= 0xF0u && b0 <= 0xF4u) {
            if (i + 1 < n) {
                const unsigned char b1 = static_cast<unsigned char>(utf8[i + 1]);
                const bool b1Valid =
                    (b0 == 0xF0u) ? (b1 >= 0x90u && b1 <= 0xBFu) :
                    (b0 == 0xF4u) ? (b1 >= 0x80u && b1 <= 0x8Fu) :
                                    ((b1 & 0xC0u) == 0x80u);
                if (!b1Valid) {
                    i += 1;
                } else if (i + 2 >= n) {
                    i += 2;
                } else {
                    const unsigned char b2 = static_cast<unsigned char>(utf8[i + 2]);
                    if ((b2 & 0xC0u) != 0x80u) {
                        i += 2;
                    } else if (i + 3 >= n) {
                        i += 3;
                    } else {
                        const unsigned char b3 = static_cast<unsigned char>(utf8[i + 3]);
                        if ((b3 & 0xC0u) == 0x80u) {
                            cp = ((static_cast<uint32_t>(b0 & 0x07u)) << 18) |
                                 ((static_cast<uint32_t>(b1 & 0x3Fu)) << 12) |
                                 ((static_cast<uint32_t>(b2 & 0x3Fu)) << 6) |
                                 static_cast<uint32_t>(b3 & 0x3Fu);
                            i += 4;
                        } else {
                            i += 3;
                        }
                    }
                }
            } else {
                i += 1;
            }
        } else {
            i += 1;
        }

        if (cp <= 0xFFFFu) {
            u16.push_back(static_cast<jchar>(cp));
        } else {
            cp -= 0x10000u;
            u16.push_back(static_cast<jchar>(0xD800u | (cp >> 10)));
            u16.push_back(static_cast<jchar>(0xDC00u | (cp & 0x3FFu)));
        }
    }

    if (u16.size() > static_cast<size_t>(INT_MAX)) {
        return nullptr;
    }
    return env->NewString(u16.data(), static_cast<jsize>(u16.size()));
}

jobjectArray vector_to_jstring_array(JNIEnv *env, const std::vector<std::string> &items) {
    if (!env || env->ExceptionCheck()) return nullptr;
    if (items.size() > static_cast<size_t>(INT_MAX)) return nullptr;

    jclass strCls = env->FindClass("java/lang/String");
    if (!strCls || env->ExceptionCheck()) {
        if (strCls) env->DeleteLocalRef(strCls);
        return nullptr;
    }

    const jchar emptyChar = 0;
    jstring emptyStr = env->NewString(&emptyChar, 0);
    if (!emptyStr || env->ExceptionCheck()) {
        if (emptyStr) env->DeleteLocalRef(emptyStr);
        env->DeleteLocalRef(strCls);
        return nullptr;
    }

    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(items.size()), strCls, emptyStr);
    env->DeleteLocalRef(emptyStr);
    if (!arr || env->ExceptionCheck()) {
        if (arr) env->DeleteLocalRef(arr);
        env->DeleteLocalRef(strCls);
        return nullptr;
    }

    for (size_t i = 0; i < items.size(); ++i) {
        jstring elem = utf8_to_jstring(env, items[i]);
        if (!elem || env->ExceptionCheck()) {
            if (elem) env->DeleteLocalRef(elem);
            env->DeleteLocalRef(arr);
            env->DeleteLocalRef(strCls);
            return nullptr;
        }
        env->SetObjectArrayElement(arr, static_cast<jsize>(i), elem);
        env->DeleteLocalRef(elem);
        if (env->ExceptionCheck()) {
            env->DeleteLocalRef(arr);
            env->DeleteLocalRef(strCls);
            return nullptr;
        }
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
    if (!env || env->ExceptionCheck()) return nullptr;

    jclass respCls = env->FindClass("dev/nexime/ime/NativePredictResponse");
    if (!respCls || env->ExceptionCheck()) {
        if (respCls) env->DeleteLocalRef(respCls);
        return nullptr;
    }

    jmethodID ctor = env->GetMethodID(
        respCls,
        "<init>",
        "(Z[Ljava/lang/String;[Ljava/lang/String;DLjava/lang/String;)V"
    );
    if (!ctor || env->ExceptionCheck()) {
        env->DeleteLocalRef(respCls);
        return nullptr;
    }

    jobjectArray jCands = vector_to_jstring_array(env, candidates);
    if (!jCands || env->ExceptionCheck()) {
        if (jCands) env->DeleteLocalRef(jCands);
        env->DeleteLocalRef(respCls);
        return nullptr;
    }

    jobjectArray jSegs = vector_to_jstring_array(env, segments);
    if (!jSegs || env->ExceptionCheck()) {
        if (jSegs) env->DeleteLocalRef(jSegs);
        env->DeleteLocalRef(jCands);
        env->DeleteLocalRef(respCls);
        return nullptr;
    }

    jstring jErr = utf8_to_jstring(env, error);
    if (!jErr || env->ExceptionCheck()) {
        if (jErr) env->DeleteLocalRef(jErr);
        env->DeleteLocalRef(jSegs);
        env->DeleteLocalRef(jCands);
        env->DeleteLocalRef(respCls);
        return nullptr;
    }

    jobject obj = env->NewObject(
        respCls,
        ctor,
        ok ? JNI_TRUE : JNI_FALSE,
        jCands,
        jSegs,
        static_cast<jdouble>(latency_ms),
        jErr
    );

    env->DeleteLocalRef(jErr);
    env->DeleteLocalRef(jSegs);
    env->DeleteLocalRef(jCands);
    env->DeleteLocalRef(respCls);

    if (!obj || env->ExceptionCheck()) {
        if (obj) env->DeleteLocalRef(obj);
        return nullptr;
    }
    return obj;
}

struct NeximeJniHolder {
    std::atomic<uint64_t> cancel_epoch{0};
    std::atomic<bool> released{false};
#if NEXIME_JNI_FULL_ENGINE
    qwen_pinyin::LlamaPinyinEngine engine;
#else
    std::atomic<bool> sleeping{true};
#endif
};

struct HolderRegistry {
    std::mutex mu;
    std::mutex init_mu;
    std::unordered_map<jlong, std::shared_ptr<NeximeJniHolder>> map;
    std::atomic<jlong> next_id{1};
};

HolderRegistry &get_registry() {
    // Heap-allocated singleton avoids static destruction order races with background threads.
    static HolderRegistry *reg = new HolderRegistry();
    return *reg;
}

jlong register_holder(std::shared_ptr<NeximeJniHolder> holder) {
    auto &reg = get_registry();
    jlong id = reg.next_id.fetch_add(1, std::memory_order_relaxed);
    while (id <= 0) {
        id = reg.next_id.fetch_add(1, std::memory_order_relaxed);
    }
    std::lock_guard<std::mutex> lock(reg.mu);
    reg.map.emplace(id, std::move(holder));
    return id;
}

std::shared_ptr<NeximeJniHolder> lookup_holder(jlong handle) {
    if (handle <= 0) return nullptr;
    auto &reg = get_registry();
    std::lock_guard<std::mutex> lock(reg.mu);
    auto it = reg.map.find(handle);
    if (it == reg.map.end()) return nullptr;
    return it->second;
}

std::shared_ptr<NeximeJniHolder> take_holder(jlong handle) {
    if (handle <= 0) return nullptr;
    auto &reg = get_registry();
    std::lock_guard<std::mutex> lock(reg.mu);
    auto it = reg.map.find(handle);
    if (it == reg.map.end()) return nullptr;
    std::shared_ptr<NeximeJniHolder> out = std::move(it->second);
    reg.map.erase(it);
    return out;
}

void advance_cancel_epoch(NeximeJniHolder &holder, jlong minEpoch) {
    if (minEpoch <= 0) {
        holder.cancel_epoch.fetch_add(1, std::memory_order_acq_rel);
        return;
    }
    const uint64_t target = static_cast<uint64_t>(minEpoch);
    uint64_t cur = holder.cancel_epoch.load(std::memory_order_relaxed);
    while (cur < target &&
           !holder.cancel_epoch.compare_exchange_weak(
               cur, target, std::memory_order_acq_rel, std::memory_order_relaxed)) {
    }
}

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
    jboolean lazyLoad,
    jlong initialEpoch
) {
    try {
        auto holder = std::make_shared<NeximeJniHolder>();
        if (initialEpoch > 0) {
            holder->cancel_epoch.store(static_cast<uint64_t>(initialEpoch), std::memory_order_relaxed);
        }

        const std::string modelPath = jstring_to_utf8(env, jModelPath);
        const std::string lexiconPath = jstring_to_utf8(env, jLexiconPath);
        const std::string typoGraphPath = jstring_to_utf8(env, jTypoGraphPath);
        if (env && env->ExceptionCheck()) {
            return 0;
        }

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

        {
            std::lock_guard<std::mutex> initLock(get_registry().init_mu);
            if (!holder->engine.init(cfg)) {
                NEXIME_LOGW(
                    "LlamaPinyinEngine::init failed (model=%s, lexicon=%s); Phase-0 SQLite fallback stays active",
                    modelPath.c_str(),
                    lexiconPath.c_str()
                );
                return 0;
            }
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

        return register_holder(std::move(holder));
    } catch (const std::exception &e) {
        NEXIME_LOGE("JNI exception in nativeInit: %s", e.what());
        return 0;
    } catch (...) {
        NEXIME_LOGE("Unknown C++ exception in nativeInit");
        return 0;
    }
}

JNIEXPORT jobject JNICALL
Java_dev_nexime_ime_NativeEngineBridge_nativePredict(
    JNIEnv *env,
    jobject /*thiz*/,
    jlong enginePtr,
    jstring jCtx,
    jstring jPyRaw,
    jstring jScheme,
    jint topK,
    jboolean useHybrid,
    jboolean typoTolerant,
    jlong expectedEpoch
) {
    try {
        auto holder = lookup_holder(enginePtr);
        if (!holder || holder->released.load(std::memory_order_acquire)) {
            return nullptr;
        }
        const uint64_t expEpoch = static_cast<uint64_t>(expectedEpoch < 0 ? 0 : expectedEpoch);
        if (holder->cancel_epoch.load(std::memory_order_acquire) != expEpoch) {
            return nullptr;
        }

        const std::string ctx = qwen_pinyin::utf8_tail(jstring_to_utf8(env, jCtx), 140);
        const std::string pyRaw = jstring_to_utf8(env, jPyRaw);
        const std::string scheme = jstring_to_utf8(env, jScheme);
        if (!env || env->ExceptionCheck()) {
            return nullptr;
        }

        if (holder->released.load(std::memory_order_acquire) ||
            holder->cancel_epoch.load(std::memory_order_acquire) != expEpoch) {
            return nullptr;
        }

#if NEXIME_JNI_FULL_ENGINE
        qwen_pinyin::PredictOptions opts;
        opts.ctx = ctx;
        opts.py_raw = pyRaw;
        opts.scheme = scheme.empty() ? "quanpin" : scheme;
        opts.top_k = static_cast<int>(topK);
        opts.use_hybrid = (useHybrid == JNI_TRUE);
        opts.typo_tolerant = (typoTolerant == JNI_TRUE);
        opts.should_cancel = [holder, expEpoch]() -> bool {
            return holder->released.load(std::memory_order_acquire) ||
                   holder->cancel_epoch.load(std::memory_order_acquire) != expEpoch;
        };

        qwen_pinyin::PredictResult res = holder->engine.predict(opts);
        if (holder->released.load(std::memory_order_acquire) ||
            holder->cancel_epoch.load(std::memory_order_acquire) != expEpoch) {
            return nullptr;
        }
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
    } catch (const std::exception &e) {
        NEXIME_LOGE("JNI exception in nativePredict: %s", e.what());
        return nullptr;
    } catch (...) {
        NEXIME_LOGE("Unknown C++ exception in nativePredict");
        return nullptr;
    }
}

JNIEXPORT void JNICALL
Java_dev_nexime_ime_NativeEngineBridge_nativeCancelCurrent(
    JNIEnv * /*env*/,
    jobject /*thiz*/,
    jlong enginePtr,
    jlong minEpoch
) {
    try {
        auto holder = lookup_holder(enginePtr);
        if (!holder) return;
        advance_cancel_epoch(*holder, minEpoch);
    } catch (const std::exception &e) {
        NEXIME_LOGE("JNI exception in nativeCancelCurrent: %s", e.what());
    } catch (...) {
        NEXIME_LOGE("Unknown C++ exception in nativeCancelCurrent");
    }
}

JNIEXPORT jboolean JNICALL
Java_dev_nexime_ime_NativeEngineBridge_nativeWarmup(
    JNIEnv * /*env*/,
    jobject /*thiz*/,
    jlong enginePtr,
    jlong expectedEpoch
) {
    try {
        auto holder = lookup_holder(enginePtr);
        if (!holder || holder->released.load(std::memory_order_acquire)) {
            return JNI_FALSE;
        }
        const uint64_t expEpoch = static_cast<uint64_t>(expectedEpoch < 0 ? 0 : expectedEpoch);
        if (holder->cancel_epoch.load(std::memory_order_acquire) != expEpoch) {
            return JNI_FALSE;
        }
#if NEXIME_JNI_FULL_ENGINE
        const bool ok = holder->engine.wakeup();
        if (holder->released.load(std::memory_order_acquire)) {
            holder->engine.sleep_now();
            return JNI_FALSE;
        }
        return ok ? JNI_TRUE : JNI_FALSE;
#else
        holder->sleeping.store(false, std::memory_order_release);
        return JNI_TRUE;
#endif
    } catch (const std::exception &e) {
        NEXIME_LOGE("JNI exception in nativeWarmup: %s", e.what());
        return JNI_FALSE;
    } catch (...) {
        NEXIME_LOGE("Unknown C++ exception in nativeWarmup");
        return JNI_FALSE;
    }
}

JNIEXPORT jboolean JNICALL
Java_dev_nexime_ime_NativeEngineBridge_nativeSleep(
    JNIEnv * /*env*/,
    jobject /*thiz*/,
    jlong enginePtr,
    jlong minEpoch
) {
    try {
        auto holder = lookup_holder(enginePtr);
        if (!holder) return JNI_FALSE;
        advance_cancel_epoch(*holder, minEpoch);
#if NEXIME_JNI_FULL_ENGINE
        return holder->engine.sleep_now() ? JNI_TRUE : JNI_FALSE;
#else
        holder->sleeping.store(true, std::memory_order_release);
        return JNI_TRUE;
#endif
    } catch (const std::exception &e) {
        NEXIME_LOGE("JNI exception in nativeSleep: %s", e.what());
        return JNI_FALSE;
    } catch (...) {
        NEXIME_LOGE("Unknown C++ exception in nativeSleep");
        return JNI_FALSE;
    }
}

JNIEXPORT jboolean JNICALL
Java_dev_nexime_ime_NativeEngineBridge_nativeIsSleeping(
    JNIEnv * /*env*/,
    jobject /*thiz*/,
    jlong enginePtr
) {
    try {
        auto holder = lookup_holder(enginePtr);
        if (!holder || holder->released.load(std::memory_order_acquire)) {
            return JNI_TRUE;
        }
#if NEXIME_JNI_FULL_ENGINE
        return holder->engine.is_sleeping() ? JNI_TRUE : JNI_FALSE;
#else
        return holder->sleeping.load(std::memory_order_acquire) ? JNI_TRUE : JNI_FALSE;
#endif
    } catch (const std::exception &e) {
        NEXIME_LOGE("JNI exception in nativeIsSleeping: %s", e.what());
        return JNI_TRUE;
    } catch (...) {
        NEXIME_LOGE("Unknown C++ exception in nativeIsSleeping");
        return JNI_TRUE;
    }
}

JNIEXPORT void JNICALL
Java_dev_nexime_ime_NativeEngineBridge_nativeRelease(
    JNIEnv * /*env*/,
    jobject /*thiz*/,
    jlong enginePtr
) {
    try {
        auto holder = take_holder(enginePtr);
        if (!holder) return;

        holder->released.store(true, std::memory_order_release);
        holder->cancel_epoch.fetch_add(1, std::memory_order_acq_rel);

        bool destroySync = (holder.use_count() == 1);
#if NEXIME_JNI_FULL_ENGINE
        if (!holder->engine.is_sleeping()) {
            destroySync = false;
        }
#endif
        if (destroySync) {
            holder.reset();
        } else {
            try {
                std::thread([h = std::move(holder)]() mutable {
                    h.reset();
                }).detach();
            } catch (...) {
                holder.reset();
            }
        }
    } catch (const std::exception &e) {
        NEXIME_LOGE("JNI exception in nativeRelease: %s", e.what());
    } catch (...) {
        NEXIME_LOGE("Unknown C++ exception in nativeRelease");
    }
}

} // extern "C"
