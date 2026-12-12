#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <iomanip>
#include <math.h>
#include <string>
#include <unordered_map>
#include <mutex>
#include <sstream>
#include <vector>
#include <unistd.h>
#include <cstdarg>
#include <cstdint>
#include <cstring>
#include "llama.h"
#include "ggml-backend.h"

#define TAG "AiAgentLocal.llama-android"
#define LOGi(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGe(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

// Verbose, per-token tracing. It fires once per prompt token and once per
// generated token — hundreds of log/JNI calls per reply on the hot path — so it
// is compiled out of release builds (NDEBUG). The __VA_ARGS__ are not evaluated
// in release, so any string-building in the arguments is skipped too.
#ifdef NDEBUG
#define LOGv(...) ((void) 0)
#else
#define LOGv(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#endif

#ifndef LLAMA_ANDROID_SOURCE_SHA256
#error "LLAMA_ANDROID_SOURCE_SHA256 is set by CMakeLists.txt; build through it"
#endif

/**
 * This file's own SHA-256, as CMake hashed it. PrebuiltAarAbiTest finds it in the committed .so, so
 * an edit here that was never rebuilt into the AAR fails a test instead of shipping as a no-op.
 */
static const char SOURCE_STAMP[] = "llama-android-source-sha256:" LLAMA_ANDROID_SOURCE_SHA256;

static std::unordered_map<llama_batch *, int> g_batch_n_tokens;
static std::vector<std::string> g_stop_strings;
static std::string g_generated_text;
static std::atomic<bool> g_stop_requested(false);
static std::mutex g_globals_mutex;

/**
 * Raises a Java exception, tolerating a FindClass that cannot resolve the name, since ThrowNew on a
 * null jclass is undefined behaviour. Callers still own their resources: release them first, because
 * only Release/Delete/Exception calls are legal once an exception is pending.
 *
 * @param env the calling thread's JNI environment
 * @param class_name JNI name of the exception to raise, e.g. "java/lang/IllegalStateException"
 * @param message the exception message
 */
static void throw_java(JNIEnv *env, const char *class_name, const char *message) {
    jclass exception_class = env->FindClass(class_name);
    if (!exception_class) {
        LOGe("jni: cannot raise %s (\"%s\"): class not found", class_name, message);
        return;
    }
    env->ThrowNew(exception_class, message);
    env->DeleteLocalRef(exception_class);
}

/**
 * The token capacity a batch was allocated with, recorded by new_batch(). llama_batch itself only
 * carries n_tokens (how full it is), not how large it is, so the map is the only record.
 *
 * @param batch a batch created by new_batch()
 * @return its capacity in tokens, or 0 if it was not created here
 */
static size_t batch_capacity_of(llama_batch *batch) {
    std::lock_guard<std::mutex> lock(g_globals_mutex);
    auto it = g_batch_n_tokens.find(batch);
    return it == g_batch_n_tokens.end() ? 0 : (size_t) std::max(0, it->second);
}

/**
 * Tokenizes [text] with the public API alone, so this file needs nothing from llama.cpp's "common"
 * library, whose names change between releases.
 *
 * @param add_special whether to add the model's leading special tokens (BOS)
 * @param parse_special whether control tokens written as text, e.g. `<|im_start|>`, become tokens
 */
static std::vector<llama_token> tokenize(const llama_vocab *vocab, const std::string &text,
                                         bool add_special, bool parse_special) {
    std::vector<llama_token> tokens(text.size() + 2);
    int32_t n = llama_tokenize(vocab, text.data(), (int32_t) text.size(), tokens.data(),
                               (int32_t) tokens.size(), add_special, parse_special);
    if (n < 0) {
        tokens.resize((size_t) -n);
        n = llama_tokenize(vocab, text.data(), (int32_t) text.size(), tokens.data(),
                           (int32_t) tokens.size(), add_special, parse_special);
    }
    tokens.resize((size_t) std::max(n, 0));
    return tokens;
}

/** The text of one token, control tokens included. */
static std::string token_to_piece(const llama_vocab *vocab, llama_token token) {
    std::string piece(32, '\0');
    int32_t n = llama_token_to_piece(vocab, token, &piece[0], (int32_t) piece.size(), 0, true);
    if (n < 0) {
        piece.resize((size_t) -n);
        n = llama_token_to_piece(vocab, token, &piece[0], (int32_t) piece.size(), 0, true);
    }
    piece.resize((size_t) std::max(n, 0));
    return piece;
}

static void batch_clear(llama_batch &batch) {
    batch.n_tokens = 0;
}

/** Appends one token to a batch made by new_batch(). */
static void batch_add(llama_batch &batch, llama_token token, llama_pos pos, bool logits,
                      llama_seq_id seq = 0) {
    batch.token[batch.n_tokens] = token;
    batch.pos[batch.n_tokens] = pos;
    batch.n_seq_id[batch.n_tokens] = 1;
    batch.seq_id[batch.n_tokens][0] = seq;
    batch.logits[batch.n_tokens] = logits;
    batch.n_tokens++;
}

bool is_valid_utf8(const char *string) {
    if (!string) {
        return true;
    }

    const unsigned char *bytes = (const unsigned char *) string;
    int num;

    while (*bytes != 0x00) {
        if ((*bytes & 0x80) == 0x00) {
            // U+0000 to U+007F
            num = 1;
        } else if ((*bytes & 0xE0) == 0xC0) {
            // U+0080 to U+07FF
            num = 2;
        } else if ((*bytes & 0xF0) == 0xE0) {
            // U+0800 to U+FFFF
            num = 3;
        } else if ((*bytes & 0xF8) == 0xF0) {
            // U+10000 to U+10FFFF
            num = 4;
        } else {
            return false;
        }

        bytes += 1;
        for (int i = 1; i < num; ++i) {
            if ((*bytes & 0xC0) != 0x80) {
                return false;
            }
            bytes += 1;
        }
    }

    return true;
}

static JavaVM *g_jvm = nullptr;
static jclass g_llama_android_class = nullptr;
static jmethodID g_log_from_native_method = nullptr;
static std::atomic<int> g_n_threads(-1);
static std::atomic<int> g_n_threads_batch(-1);
/** The prompt-reading thread count the loaded context was created with. */
static std::atomic<int> g_read_threads(1);
static std::atomic<float> g_temperature(0.7f);
static std::atomic<float> g_top_p(0.9f);
static std::atomic<int> g_top_k(40);
/**
 * Context used when the caller passes a non-positive one; mirrors ContextSizePolicy's floor. Only a
 * guard against a bad argument — the size is chosen in Kotlin and passed to new_context per load.
 */
static constexpr int DEFAULT_N_CTX = 4096;
static std::atomic<bool> g_kv_cache_reuse(true);
static std::vector<llama_token> g_cached_tokens;

/** The token that spells each single byte, by the byte's value. */
struct ByteTokens {
    const llama_vocab *vocab = nullptr;
    llama_token token[256];
    /** Whether every byte text is made of has a token, so that asking about them all settles what may come next. */
    bool complete = false;
};

static ByteTokens g_byte_tokens;

/**
 * Drops both the KV cache and the record of what it held, after a prefill that did not complete.
 * Leaving either behind would have the next turn reuse a prefix the cache no longer matches.
 *
 * @param context the context whose memory to clear
 */
static void forget_cached_prefix(llama_context *context) {
    llama_memory_clear(llama_get_memory(context), true);
    std::lock_guard<std::mutex> lock(g_globals_mutex);
    g_cached_tokens.clear();
}

// Converts standard UTF-8 to UTF-16. NewStringUTF() is unusable here because it
// expects modified UTF-8 (CESU-8), so 4-byte sequences such as emoji would mangle.
// Invalid bytes become '?' so a truncated sequence cannot corrupt the remainder.
// @param text NUL-terminated UTF-8, may be null
// @return a new local reference to the converted string
static jstring new_jstring_utf8(JNIEnv *env, const char *text) {
    if (!text) {
        return env->NewStringUTF("");
    }

    const auto *bytes = reinterpret_cast<const unsigned char *>(text);
    std::u16string u16;
    u16.reserve(strlen(text));

    while (*bytes != 0x00) {
        uint32_t cp;
        int num;

        if ((bytes[0] & 0x80) == 0x00) {
            // U+0000 to U+007F
            cp = bytes[0];
            num = 1;
        } else if ((bytes[0] & 0xE0) == 0xC0) {
            // U+0080 to U+07FF
            cp = bytes[0] & 0x1Fu;
            num = 2;
        } else if ((bytes[0] & 0xF0) == 0xE0) {
            // U+0800 to U+FFFF
            cp = bytes[0] & 0x0Fu;
            num = 3;
        } else if ((bytes[0] & 0xF8) == 0xF0) {
            // U+10000 to U+10FFFF
            cp = bytes[0] & 0x07u;
            num = 4;
        } else {
            u16.push_back(u'?');
            bytes += 1;
            continue;
        }

        bool ok = true;
        for (int i = 1; i < num; ++i) {
            if ((bytes[i] & 0xC0) != 0x80) {
                // Resync here; this also covers the terminator, so we never overrun.
                ok = false;
                num = i;
                break;
            }
            cp = (cp << 6) | (bytes[i] & 0x3Fu);
        }

        if (!ok || cp > 0x10FFFF || (cp >= 0xD800 && cp <= 0xDFFF)) {
            u16.push_back(u'?');
            bytes += num;
            continue;
        }

        if (cp <= 0xFFFF) {
            u16.push_back(static_cast<char16_t>(cp));
        } else {
            // Split an astral code point into a UTF-16 surrogate pair.
            cp -= 0x10000;
            u16.push_back(static_cast<char16_t>(0xD800 + (cp >> 10)));
            u16.push_back(static_cast<char16_t>(0xDC00 + (cp & 0x3FFu)));
        }
        bytes += num;
    }

    return env->NewString(reinterpret_cast<const jchar *>(u16.data()),
                          static_cast<jsize>(u16.size()));
}

extern "C"
JNIEXPORT void JNICALL
Java_android_llama_cpp_LLamaAndroid_native_1configureThreads(JNIEnv *, jclass, jint n_threads,
                                                     jint n_threads_batch) {
    g_n_threads.store(n_threads);
    g_n_threads_batch.store(n_threads_batch);
}

extern "C"
JNIEXPORT void JNICALL
Java_android_llama_cpp_LLamaAndroid_native_1configureSampling(JNIEnv *, jclass, jfloat temperature,
                                                      jfloat top_p, jint top_k) {
    float validated_temperature = temperature;
    if (validated_temperature < 0.0f) {
        validated_temperature = 0.0f;
    } else if (validated_temperature > 5.0f) {
        validated_temperature = 5.0f;
    }

    float validated_top_p = top_p;
    if (validated_top_p < 0.0f) {
        validated_top_p = 0.0f;
    } else if (validated_top_p > 1.0f) {
        validated_top_p = 1.0f;
    }

    int validated_top_k = top_k < 0 ? 0 : top_k;

    g_temperature.store(validated_temperature);
    g_top_p.store(validated_top_p);
    g_top_k.store(validated_top_k);
}

extern "C"
JNIEXPORT void JNICALL
Java_android_llama_cpp_LLamaAndroid_native_1configureKvCacheReuse(JNIEnv *, jclass, jboolean enabled) {
    g_kv_cache_reuse.store(enabled == JNI_TRUE);
}

template<typename JVM>
static auto attach_current_thread_impl(JVM *jvm, JNIEnv **env, int)
-> decltype(jvm->AttachCurrentThread(env, nullptr), jint{}) {
    // Header has the JNIEnv** signature
    return jvm->AttachCurrentThread(env, nullptr);
}

template<typename JVM>
static jint attach_current_thread_impl(JVM *jvm, JNIEnv **env, long) {
    // Fallback for headers that want void** (e.g., Flox)
    void *venv = nullptr;
    jint r = jvm->AttachCurrentThread(&venv, nullptr);
    *env = reinterpret_cast<JNIEnv *>(venv);
    return r;
}

static inline jint attach_current_thread(JavaVM *jvm, JNIEnv **env) {
    return attach_current_thread_impl(jvm, env, 0);
}

void log_to_kotlin_bridge(ggml_log_level level, const char *message) {
    if (!g_jvm || !g_llama_android_class || !g_log_from_native_method) {
        __android_log_print(ANDROID_LOG_DEBUG, "llama.cpp", "%s", message);
        return;
    }

    JNIEnv *env = nullptr;
    bool did_attach_thread = false;

    jint get_env_result = g_jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
    if (get_env_result == JNI_EDETACHED) {
        if (attach_current_thread(g_jvm, &env) != JNI_OK || !env) {
            __android_log_print(ANDROID_LOG_ERROR, TAG, "AttachCurrentThread failed");
            return;
        }
        did_attach_thread = true;
    } else if (get_env_result != JNI_OK) {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "GetEnv failed");
        return;
    }

    jstring jni_message = new_jstring_utf8(env, message);
    if (jni_message == nullptr) {
        // Handle potential out-of-memory error
        if (did_attach_thread) {
            g_jvm->DetachCurrentThread();
        }
        return;
    }

    env->CallStaticVoidMethod(g_llama_android_class, g_log_from_native_method, (jint) level,
                              jni_message);
    env->DeleteLocalRef(jni_message);

    // ✨ THE FIX: Only detach the thread if we were the ones who attached it.
    // In the case of the Llm-RunLoop, we will NOT detach it.
    if (did_attach_thread) {
        g_jvm->DetachCurrentThread();
    }
}

void log_info_to_kt(const char *fmt, ...) {
    char buffer[1024];
    va_list args;
    va_start(args, fmt);
    vsnprintf(buffer, sizeof(buffer), fmt, args);
    va_end(args);

    log_to_kotlin_bridge((ggml_log_level) 4, buffer);
}

static void slf4j_log_callback(ggml_log_level level, const char *fmt, void *data) {
    log_to_kotlin_bridge(level, fmt);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    g_jvm = vm;
    JNIEnv *env;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return -1;
    }

    jclass local_class = env->FindClass("android/llama/cpp/LLamaAndroid");
    if (!local_class) return -1;
    g_llama_android_class = (jclass) env->NewGlobalRef(local_class);

    g_log_from_native_method = env->GetStaticMethodID(g_llama_android_class, "logFromNative",
                                                      "(ILjava/lang/String;)V");
    if (!g_log_from_native_method) return -1;

    // Also the reference that keeps the linker from discarding the stamp; names the build in a report.
    LOGi("jni: loaded, %s", SOURCE_STAMP);

    return JNI_VERSION_1_6;
}

extern "C"
JNIEXPORT jlong JNICALL
Java_android_llama_cpp_LLamaAndroid_load_1model(JNIEnv *env, jobject, jstring filename) {
    llama_model_params model_params = llama_model_default_params();

    auto path_to_model = env->GetStringUTFChars(filename, 0);
    LOGi("model: loading from %s", path_to_model);

    auto model = llama_model_load_from_file(path_to_model, model_params);
    env->ReleaseStringUTFChars(filename, path_to_model);

    if (!model) {
        LOGe("model: load_model() failed");
        throw_java(env, "java/lang/IllegalStateException", "load_model() failed");
        return 0;
    }

    return reinterpret_cast<jlong>(model);
}

extern "C"
JNIEXPORT void JNICALL
Java_android_llama_cpp_LLamaAndroid_free_1model(JNIEnv *, jobject, jlong model) {
    llama_model_free(reinterpret_cast<llama_model *>(model));
    // The next model's vocabulary can land at the same address.
    g_byte_tokens.vocab = nullptr;
}

/**
 * Backstops a context size Kotlin chose: a misparsed header must not ask for more than the model
 * was trained for, and a non-positive argument falls back to the default. Never clamps below
 * DEFAULT_N_CTX, the context a 2048-trained model always got, so no prompt that fit regresses.
 *
 * @param requested the context asked for, in tokens
 * @param trained_ctx what the model was trained for, or 0 when it does not say
 * @param which which size is being clamped, so two clamps in one load read as two in the log
 * @return the context to configure, never above trained_ctx unless that is below DEFAULT_N_CTX
 */
static int clamp_context(int requested, int trained_ctx, const char *which) {
    int clamped = requested > 0 ? requested : DEFAULT_N_CTX;
    const int ceiling = std::max(trained_ctx, DEFAULT_N_CTX);
    if (trained_ctx > 0 && clamped > ceiling) {
        LOGi("context: %s n_ctx %d exceeds the model's trained %d; clamping to %d", which, clamped,
             trained_ctx, ceiling);
        clamped = ceiling;
    }
    return clamped;
}

extern "C"
JNIEXPORT jlong JNICALL
Java_android_llama_cpp_LLamaAndroid_new_1context(JNIEnv *env, jobject, jlong jmodel, jint jn_ctx,
                                                 jboolean jquantize_kv, jint jfallback_n_ctx) {
    auto model = reinterpret_cast<llama_model *>(jmodel);

    if (!model) {
        LOGe("context: model cannot be null");
        throw_java(env, "java/lang/IllegalArgumentException", "Model cannot be null");
        return 0;
    }

    int default_threads = std::max(1, std::min(8, (int) sysconf(_SC_NPROCESSORS_ONLN) - 2));
    int n_threads = g_n_threads.load();
    if (n_threads <= 0) {
        n_threads = default_threads;
    }
    int n_threads_batch = g_n_threads_batch.load();
    if (n_threads_batch <= 0) {
        n_threads_batch = n_threads;
    }
    LOGi("context: using %d threads (batch=%d)", n_threads, n_threads_batch);

    llama_context_params ctx_params = llama_context_default_params();

    const int trained_ctx = llama_model_n_ctx_train(model);
    const int requested_ctx = clamp_context(jn_ctx, trained_ctx, "requested");
    const bool quantize_kv = jquantize_kv == JNI_TRUE;

    // AUTO rather than ENABLED: it is AUTO that makes llama.cpp validate a quantized cache against
    // the model's head width and refuse it by returning null. ENABLED skips that check and aborts
    // inside ggml instead, taking the IDE down with it.
    ctx_params.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_AUTO;
    if (quantize_kv) {
        // A quantized V cache is only defined with flash attention, which AUTO may still refuse.
        ctx_params.type_k = GGML_TYPE_Q8_0;
        ctx_params.type_v = GGML_TYPE_Q8_0;
    }

    ctx_params.n_ctx = requested_ctx;
    ctx_params.n_threads = n_threads;
    ctx_params.n_threads_batch = n_threads_batch;
    g_read_threads.store(n_threads_batch);

    // The request, not the outcome: whether AUTO resolved to on is llama.cpp's own line to log,
    // under the AiAgentLocal.llama.cpp tag, since no public getter exposes cparams.flash_attn.
    LOGi("Creating context: n_ctx = %d (model trained for %d), kv cache = %s, flash attention = %s",
         requested_ctx, trained_ctx, quantize_kv ? "q8_0" : "f16",
         llama_flash_attn_type_name(ctx_params.flash_attn_type));

    llama_context *context = llama_init_from_model(model, ctx_params);
    bool quantized_in_use = quantize_kv;

    // Two unrelated failures land here and want opposite retries: a refused quantized cache is not
    // a shortage and keeps its long context, while a shortage is answered only by fewer bytes.
    if (!context && quantize_kv) {
        // Only the cache type moves: AUTO was the default before this PR and downgrades itself on
        // an f16 cache, so disabling it would make a refused model slower than it is on main.
        // Sized by Kotlin against f16, and clamped here so a load that never retries logs no clamp.
        const int fallback_ctx = clamp_context(jfallback_n_ctx, trained_ctx, "fallback");
        LOGe("Context creation failed; retrying at f16 with n_ctx %d", fallback_ctx);
        ctx_params.type_k = GGML_TYPE_F16;
        ctx_params.type_v = GGML_TYPE_F16;
        ctx_params.n_ctx = fallback_ctx;
        context = llama_init_from_model(model, ctx_params);
        quantized_in_use = false;
    }

    // The only retry that shrinks the allocation, back to the context every load got before this
    // was sized per device; the f16 retry above cannot, costing per token what it saved in tokens.
    // Guarded on size alone: at the same n_ctx nothing left to change makes the attempt cheaper.
    // n_ctx is unsigned; every value compared here is a clamped positive.
    const int current_ctx = (int) ctx_params.n_ctx;
    const int floor_ctx = std::min(current_ctx, DEFAULT_N_CTX);
    if (!context && floor_ctx < current_ctx) {
        LOGe("Context creation failed; retrying at the n_ctx %d floor with f16", floor_ctx);
        ctx_params.type_k = GGML_TYPE_F16;
        ctx_params.type_v = GGML_TYPE_F16;
        ctx_params.n_ctx = floor_ctx;
        context = llama_init_from_model(model, ctx_params);
        quantized_in_use = false;
    }

    if (!context) {
        LOGe("context: llama_new_context_with_model() returned null");
        throw_java(env, "java/lang/IllegalStateException",
                   "llama_new_context_with_model() returned null)");
        return 0;
    }

    // n_ctx and the cache type now vary per model and device, so a wrong one is invisible in a
    // report without this.
    LOGi("Context created: n_ctx = %u (requested %d, model trained for %d), n_batch = %u, kv cache = %s",
         llama_n_ctx(context), requested_ctx, trained_ctx, llama_n_batch(context),
         quantized_in_use ? "q8_0" : "f16");

    // A fresh context has an empty KV cache, so the prefix record must start empty too.
    {
        std::lock_guard<std::mutex> lock(g_globals_mutex);
        g_cached_tokens.clear();
    }

    return reinterpret_cast<jlong>(context);
}

extern "C"
JNIEXPORT void JNICALL
Java_android_llama_cpp_LLamaAndroid_free_1context(JNIEnv *, jobject, jlong context) {
    llama_free(reinterpret_cast<llama_context *>(context));

    // g_cached_tokens outlives the context it describes; left stale, the next completion_init()
    // reuses a prefix this now-empty cache doesn't have and decodes from a truncated context.
    std::lock_guard<std::mutex> lock(g_globals_mutex);
    g_cached_tokens.clear();
}

extern "C"
JNIEXPORT void JNICALL
Java_android_llama_cpp_LLamaAndroid_backend_1free(JNIEnv *, jobject) {
    llama_backend_free();
}

extern "C"
JNIEXPORT void JNICALL
Java_android_llama_cpp_LLamaAndroid_log_1to_1android(JNIEnv *, jobject) {
    llama_log_set(slf4j_log_callback, NULL);
}

extern "C"
JNIEXPORT jstring JNICALL
Java_android_llama_cpp_LLamaAndroid_bench_1model(
        JNIEnv *env,
        jobject,
        jlong context_pointer,
        jlong model_pointer,
        jlong batch_pointer,
        jint pp,
        jint tg,
        jint pl,
        jint nr
) {
    auto pp_avg = 0.0;
    auto tg_avg = 0.0;
    auto pp_std = 0.0;
    auto tg_std = 0.0;

    const auto context = reinterpret_cast<llama_context *>(context_pointer);
    const auto model = reinterpret_cast<llama_model *>(model_pointer);
    const auto batch = reinterpret_cast<llama_batch *>(batch_pointer);

    const int n_ctx = llama_n_ctx(context);

    LOGi("bench: n_ctx = %d", n_ctx);

    int i, j;
    int nri;
    for (nri = 0; nri < nr; nri++) {
        LOGi("bench: prompt processing (pp)");

        batch_clear(*batch);

        const int n_tokens = pp;
        for (i = 0; i < n_tokens; i++) {
            batch_add(*batch, 0, i, false);
        }

        batch->logits[batch->n_tokens - 1] = true;
        llama_memory_clear(llama_get_memory(context), false);

        const auto t_pp_start = ggml_time_us();
        if (llama_decode(context, *batch) != 0) {
            LOGi("bench: llama_decode() failed during prompt processing");
        }
        const auto t_pp_end = ggml_time_us();

        // bench text generation

        LOGi("bench: text generation (tg)");

        llama_memory_clear(llama_get_memory(context), false);
        const auto t_tg_start = ggml_time_us();
        for (i = 0; i < tg; i++) {

            batch_clear(*batch);
            for (j = 0; j < pl; j++) {
                batch_add(*batch, 0, i, true, j);
            }

            LOGi("bench: llama_decode() text generation: %d", i);
            if (llama_decode(context, *batch) != 0) {
                LOGi("bench: llama_decode() failed during text generation");
            }
        }

        const auto t_tg_end = ggml_time_us();

        llama_memory_clear(llama_get_memory(context), false);

        const auto t_pp = double(t_pp_end - t_pp_start) / 1000000.0;
        const auto t_tg = double(t_tg_end - t_tg_start) / 1000000.0;

        const auto speed_pp = double(pp) / t_pp;
        const auto speed_tg = double(pl * tg) / t_tg;

        pp_avg += speed_pp;
        tg_avg += speed_tg;

        pp_std += speed_pp * speed_pp;
        tg_std += speed_tg * speed_tg;

        LOGi("bench: pp %f t/s, tg %f t/s", speed_pp, speed_tg);
    }

    pp_avg /= double(nr);
    tg_avg /= double(nr);

    if (nr > 1) {
        pp_std = sqrt(pp_std / double(nr - 1) - pp_avg * pp_avg * double(nr) / double(nr - 1));
        tg_std = sqrt(tg_std / double(nr - 1) - tg_avg * tg_avg * double(nr) / double(nr - 1));
    } else {
        pp_std = 0;
        tg_std = 0;
    }

    char model_desc[128];
    llama_model_desc(model, model_desc, sizeof(model_desc));

    const auto model_size = double(llama_model_size(model)) / 1024.0 / 1024.0 / 1024.0;
    const auto model_n_params = double(llama_model_n_params(model)) / 1e9;

    const auto backend = "(Android)";

    std::stringstream result;
    result << std::setprecision(2);
    result << "| model | size | params | backend | test | t/s |\n";
    result << "| --- | --- | --- | --- | --- | --- |\n";
    result << "| " << model_desc << " | " << model_size << "GiB | " << model_n_params << "B | "
           << backend << " | pp " << pp << " | " << pp_avg << " ± " << pp_std << " |\n";
    result << "| " << model_desc << " | " << model_size << "GiB | " << model_n_params << "B | "
           << backend << " | tg " << tg << " | " << tg_avg << " ± " << tg_std << " |\n";

    return new_jstring_utf8(env, result.str().c_str());
}

extern "C"
JNIEXPORT jlong JNICALL
Java_android_llama_cpp_LLamaAndroid_new_1batch(JNIEnv *, jobject, jint n_tokens, jint embd,
                                               jint n_seq_max) {

    // Source: Copy of llama.cpp:llama_batch_init but heap-allocated.

    llama_batch *batch = new llama_batch{
            0,
            nullptr,
            nullptr,
            nullptr,
            nullptr,
            nullptr,
            nullptr,
    };

    if (embd) {
        batch->embd = (float *) malloc(sizeof(float) * n_tokens * embd);
    } else {
        batch->token = (llama_token *) malloc(sizeof(llama_token) * n_tokens);
    }

    batch->pos = (llama_pos *) malloc(sizeof(llama_pos) * n_tokens);
    batch->n_seq_id = (int32_t *) malloc(sizeof(int32_t) * n_tokens);
    batch->seq_id = (llama_seq_id **) malloc(sizeof(llama_seq_id *) * n_tokens);
    for (int i = 0; i < n_tokens; ++i) {
        batch->seq_id[i] = (llama_seq_id *) malloc(sizeof(llama_seq_id) * n_seq_max);
    }
    batch->logits = (int8_t *) malloc(sizeof(int8_t) * n_tokens);

    {
        std::lock_guard<std::mutex> lock(g_globals_mutex);
        g_batch_n_tokens[batch] = n_tokens;
    }
    return reinterpret_cast<jlong>(batch);
}

extern "C"
JNIEXPORT void JNICALL
Java_android_llama_cpp_LLamaAndroid_free_1batch(JNIEnv *, jobject, jlong batch_pointer) {
    const auto batch = reinterpret_cast<llama_batch *>(batch_pointer);
    if (!batch) return;

    free(batch->token);
    free(batch->embd);
    free(batch->pos);
    free(batch->n_seq_id);
    if (batch->seq_id) {
        std::lock_guard<std::mutex> lock(g_globals_mutex);
        auto it = g_batch_n_tokens.find(batch);
        if (it != g_batch_n_tokens.end()) {
            for (int i = 0; i < it->second; ++i) {
                free(batch->seq_id[i]);
            }
            g_batch_n_tokens.erase(it);
        }
    }
    free(batch->seq_id);
    free(batch->logits);
    delete batch;
}

extern "C"
JNIEXPORT jlong JNICALL
Java_android_llama_cpp_LLamaAndroid_new_1sampler(JNIEnv *, jobject, jlong model_pointer) {
    const auto vocab = llama_model_get_vocab(reinterpret_cast<llama_model *>(model_pointer));
    auto sparams = llama_sampler_chain_default_params();
    sparams.no_perf = true;
    llama_sampler *smpl = llama_sampler_chain_init(sparams);

    // The last n tokens to consider for the repetition penalty.
    // -1 means use the entire context size. 64 is a common default.
    int32_t penalty_last_n = 64;

    // The penalty value. 1.0 means no penalty. 1.1 is a good start.
    float penalty_repeat = 1.1f;

    // The following two penalties are disabled (set to 0.0) but are required
    // by the function signature.
    float penalty_freq = 0.0f;
    float penalty_present = 0.0f;

    // **THE FIX:** Add the penalties sampler to the chain.
    llama_sampler_chain_add(smpl, llama_sampler_init_penalties(
            llama_vocab_n_tokens(vocab),
            penalty_last_n,
            penalty_repeat,
            penalty_freq,
            penalty_present
    ));

    const float temperature = g_temperature.load();
    const float top_p = g_top_p.load();
    const int top_k = g_top_k.load();

    if (temperature > 0.0f) {
        if (top_k > 0) {
            llama_sampler_chain_add(smpl, llama_sampler_init_top_k(top_k));
        }
        if (top_p > 0.0f && top_p < 1.0f) {
            llama_sampler_chain_add(smpl, llama_sampler_init_top_p(top_p, 1));
        }
        llama_sampler_chain_add(smpl, llama_sampler_init_temp(temperature));
        const auto seed = static_cast<uint32_t>(
                std::chrono::steady_clock::now().time_since_epoch().count()
        );
        llama_sampler_chain_add(smpl, llama_sampler_init_dist(seed));
    } else {
        // The chain must end with a sampler that actually selects a token.
        // Greedy is the simplest (always picks the most likely token).
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());
    }

    return reinterpret_cast<jlong>(smpl);
}

extern "C"
JNIEXPORT void JNICALL
Java_android_llama_cpp_LLamaAndroid_free_1sampler(JNIEnv *, jobject, jlong sampler_pointer) {
    llama_sampler_free(reinterpret_cast<llama_sampler *>(sampler_pointer));
}

/**
 * The CPU backend variants the build ships, best first (ADFA-6757), in the order of the score ggml
 * gives each: a variant refuses a phone that lacks one of its features, so the first that loads is
 * the best this phone can run. The ARMv8.0 build runs on every arm64 phone. Must match the variants
 * the build packages, which PrebuiltAarAbiTest pins.
 */
static const char * const CPU_VARIANTS[] = {
    "libggml-cpu-android_armv8.6_1.so",  // + int8 matrix multiply
    "libggml-cpu-android_armv8.2_2.so",  // + fp16 arithmetic
    "libggml-cpu-android_armv8.2_1.so",  // dot-product
    "libggml-cpu-android_armv8.0_1.so",  // every arm64 phone
};

/**
 * Loads the CPU backend variant that suits this phone.
 *
 * Each variant reports a score for the phone it is running on, and ggml refuses one that scores zero,
 * so trying them best first stops at the best supported. Loaded by bare name, not from a directory:
 * the linker then searches wherever this library came from, which is a real directory when the IDE's
 * plugin loader extracted it and the inside of an APK when it was not (a device test). Without this
 * call there is no CPU backend at all, because none is linked in.
 *
 * Runs once: the run loop calls backend_init every time a loop is created, and a second load would
 * register the backend twice.
 */
static void load_cpu_backend() {
    static std::once_flag loaded;
    std::call_once(loaded, [] {
        for (const char * variant : CPU_VARIANTS) {
            if (ggml_backend_load(variant) != nullptr) {
                LOGi("backends: loaded CPU variant %s", variant);
                return;
            }
            // ggml logs that it failed but not why; dlerror still holds the reason, or is null when
            // the variant loaded and declined this CPU.
            const char * reason = dlerror();
            if (reason != nullptr) LOGe("backends: %s did not load: %s", variant, reason);
        }
        LOGe("backends: no CPU variant loaded; generation will fail");
    });
}

extern "C"
JNIEXPORT void JNICALL
Java_android_llama_cpp_LLamaAndroid_backend_1init(JNIEnv *, jobject, jboolean numa) {
    load_cpu_backend();
    llama_backend_init();
}

extern "C"
JNIEXPORT jstring JNICALL
Java_android_llama_cpp_LLamaAndroid_system_1info(JNIEnv *env, jobject) {
    return new_jstring_utf8(env, llama_print_system_info());
}

/** How many of the model's first choices are checked one at a time before the whole vocabulary is. */
static constexpr int GRAMMAR_SINGLE_CHECKS = 8;

/** The repetition penalty of a constrained reply: how many of its last tokens it covers, and its strength. */
static constexpr size_t PENALTY_LAST_TOKENS = 64;
static constexpr float PENALTY_REPEAT = 1.1f;

/** The shortest run of tokens that must repeat earlier text before what followed it is guessed. */
static constexpr size_t DRAFT_MIN_MATCH = 2;

/** Longer repeats than this are not told apart; it bounds the search for one. */
static constexpr size_t DRAFT_MAX_MATCH = 24;

/** The most tokens a decode is planned with: the token just picked and the guesses after it. */
static constexpr size_t DECODE_MAX_TOKENS = 24;

/** The most tokens guessed ahead per decode; 0 turns guessing off. Set by native_configureDraft. */
static std::atomic<int> g_draft_max((int) DECODE_MAX_TOKENS - 1);

/** What one reply cost, logged when it ends and read back through completion_stats(). */
struct GenerationStats {
    int64_t prefill_us = 0;
    int64_t sample_us = 0;
    int64_t decode_us = 0;
    int32_t prompt_tokens = 0;
    int32_t reused_tokens = 0;
    int32_t generated = 0;
    int32_t decodes = 0;
    int32_t drafted = 0;
    int32_t accepted = 0;
    int32_t grammar_rejects = 0;
    int32_t grammar_full_masks = 0;
    int32_t forced = 0;
};

/**
 * The reply being written, from completion_init() to completion_finish(). Only the run-loop thread
 * touches it.
 */
struct Generation {
    /** Constrains the reply; null when the reply is free text. Owned. */
    llama_sampler *grammar = nullptr;
    /** The load-time sampler a free-text reply is sampled with. Not owned. */
    llama_sampler *plain = nullptr;
    /** The last tokens of a constrained reply, the ones its repetition penalty applies to. */
    std::vector<llama_token> recent;
    /** The logits a constrained reply's next token is picked from, after the repetition penalty. */
    std::vector<float> scores;
    std::vector<llama_token_data> candidates;
    /** Bytes of a character whose remaining bytes are in a token not yet sampled. */
    std::string pending;
    int max_tokens = 0;
    /** Which output of the last decode holds the next token's logits; -1 is the last one. */
    int32_t logits_index = -1;
    /**
     * Guessed tokens that the last decode already processed after the confirmed ones, so that a
     * token the model then picks needs no decode of its own if it was guessed right.
     */
    std::vector<llama_token> draft;
    /**
     * How many of [draft], from its start, spell text the grammar leaves no choice about. The model
     * still picks each one, since it may split that text into tokens another way.
     */
    size_t draft_forced = 0;
    /** How many of [draft] after the forced ones are guesses; any after them only fill the decode up. */
    size_t draft_guessed = 0;
    /**
     * Set when the grammar ends with the forced tokens in [draft]. Nothing is left to choose, so
     * neither they nor the token before them were decoded: they are written as they are, and the
     * next prompt read takes them in.
     */
    bool ending = false;
    /** How many of [draft] the model has confirmed so far. */
    size_t draft_confirmed = 0;
    /** Where in the last decode's batch the token before [draft] sits. */
    int32_t draft_base = 0;
    /** How long the repeat behind [draft] was, and which draft_kind() the guess is. */
    size_t draft_match = 0;
    int draft_kind = 0;
    GenerationStats stats;
};

static Generation g_generation;

/**
 * How guesses have fared since the library loaded, which decides how far ahead the next one goes.
 *
 * Guesses are told apart by how long the repeat behind them was, and by whether the guess before
 * began right: a reply alternates between stretches that copy its context, where one right guess
 * predicts the next, and stretches of new text, where a short repeat is a coincidence.
 */
struct DraftRecord {
    /** Indexed by the repeat's length, then by DraftKind. */
    float first_tried[DRAFT_MAX_MATCH + 1][4] = {};
    float first_right[DRAFT_MAX_MATCH + 1][4] = {};
    float later_tried[DRAFT_MAX_MATCH + 1][4] = {};
    float later_right[DRAFT_MAX_MATCH + 1][4] = {};
    bool last_began_right = false;
};

/**
 * Which of four kinds a guess is: whether the guess before it began right, and whether the text it
 * repeats was followed by the same words twice.
 */
static int draft_kind(bool after_hit, bool agreed) {
    return (after_hit ? 1 : 0) + (agreed ? 2 : 0);
}

static DraftRecord g_draft_record;

/**
 * What a decode costs on this phone with this model, learned while it runs.
 *
 * Kept per number of tokens in the decode because the cost is not a line. The engine multiplies
 * tokens against the weights four at a time and any left over one by one, so a decode of four
 * costs about what a decode of three does, and one of two nearly twice a decode of one. Kept as
 * multiples of a one-token decode, so that a phone that has heated up, which slows every decode
 * alike, does not age what was learned while it was cool.
 */
struct DecodeCost {
    /** A decode of one token, averaged over recent ones. */
    double single_us = 0;
    /** Indexed by the tokens in a decode; 0 until a decode of that size has been timed. */
    double multiple[DECODE_MAX_TOKENS + 1] = {};
    /** One token's share of a long prompt read, which is what a guess sent along with one costs. */
    double read_token_us = 0;
};

static DecodeCost g_decode_cost;

/** A read token's cost as a share of a one-token decode; the phone this was developed on, until measured. */
static double read_token_share() {
    const DecodeCost &cost = g_decode_cost;
    return (cost.read_token_us > 0 && cost.single_us > 0) ? cost.read_token_us / cost.single_us : 0.3;
}

/**
 * What a decode of [tokens] costs, in one-token decodes.
 *
 * ponytail: a size not timed yet gets the cost measured on the phone this was developed on (a
 * Pixel 9 Pro, Q4_K weights), where every four tokens cost 1.6 decodes and each one left over
 * 0.72, scaled by how far the nearest timed size is from that. A size the estimate makes look bad
 * is never tried, so it is never corrected; time each size once after a model loads if phones turn
 * up where the shape differs.
 */
static double decode_multiple(size_t tokens) {
    if (tokens <= 1) return 1.0;
    const auto estimate = [](size_t n) { return 0.28 + 1.6 * (double) (n / 4) + 0.72 * (double) (n % 4); };
    if (tokens > DECODE_MAX_TOKENS) return estimate(tokens);
    const double *timed = g_decode_cost.multiple;
    for (size_t away = 0; away < DECODE_MAX_TOKENS; away++) {
        for (const size_t near : {tokens > away ? tokens - away : 0, tokens + away}) {
            if (near >= 2 && near <= DECODE_MAX_TOKENS && timed[near] > 0) {
                return estimate(tokens) * timed[near] / estimate(near);
            }
        }
    }
    return estimate(tokens);
}

static void record_decode_cost(int32_t tokens, int64_t elapsed_us) {
    DecodeCost &cost = g_decode_cost;
    if (tokens == 1) {
        cost.single_us = cost.single_us == 0 ? (double) elapsed_us : 0.8 * cost.single_us + 0.2 * (double) elapsed_us;
    } else if (cost.single_us > 0 && tokens <= (int32_t) DECODE_MAX_TOKENS) {
        const double multiple = (double) elapsed_us / cost.single_us;
        double &timed = cost.multiple[tokens];
        timed = timed == 0 ? multiple : 0.8 * timed + 0.2 * multiple;
    }
}

/** How likely a guess is to begin right before anything has been observed: longer repeats, likelier. */
static float first_token_odds(size_t match, int kind) {
    const float prior = (float) match / (float) (match + 2);
    const auto &r = g_draft_record;
    return (r.first_right[match][kind] + 2 * prior) / (r.first_tried[match][kind] + 2);
}

/** How likely each further token of a guess is to be right, given the ones before it were. */
static float later_token_odds(size_t match, int kind) {
    const auto &r = g_draft_record;
    return (r.later_right[match][kind] + 4 * 0.9f) / (r.later_tried[match][kind] + 4);
}

/**
 * How many tokens of a guess are worth sending along with a prompt read. Each costs its share of
 * the read and saves a decode of its own only if it and every token before it turn out right, so
 * the guess is extended only while those odds beat the ratio of the two costs.
 */
static size_t worthwhile_with_read(size_t match, int kind, size_t limit) {
    const double break_even = read_token_share();
    double odds = first_token_odds(match, kind);
    size_t length = 0;
    while (length < limit && odds > break_even) {
        length++;
        odds *= later_token_odds(match, kind);
    }
    return length;
}

/**
 * How many tokens to decode after the token just picked: the number at which the decode is
 * expected to settle the most tokens for the time it takes, 0 when none beats decoding that token
 * alone. The times are the ones measured, so the sizes the engine runs cheaply win over the ones
 * just short of them.
 *
 * @param guessed how many tokens the guess has
 * @param limit the most tokens to decode after the picked one and the forced ones
 * @param forced how many tokens of forced text follow the picked one; they are decoded with it
 *   whatever this returns, and counted as right
 * @return up to [limit], so possibly more than [guessed]: a decode that is cheaper with a token
 *   more is worth filling up, even with a token that cannot be right
 */
static size_t worthwhile_draft_length(size_t match, int kind, size_t guessed, size_t limit,
                                      size_t forced) {
    if (guessed == 0 && forced == 0) return 0;
    double odds = guessed == 0 ? 0 : first_token_odds(match, kind);
    double settled = 1.0 + (double) forced;
    double best_rate = settled / decode_multiple(forced + 1);
    size_t best = 0;
    for (size_t length = 1; length <= limit; length++) {
        if (length <= guessed) {
            settled += odds;
            odds *= later_token_odds(match, kind);
        }
        const double rate = settled / decode_multiple(forced + length + 1);
        if (rate > best_rate) {
            best_rate = rate;
            best = length;
        }
    }
    return best;
}

/**
 * Adds the outcome of the current guess to the record.
 *
 * @param refuted whether the model picked a different token than the guess's next one; false when
 *   the guess ran out or the reply ended first
 */
static void record_draft_outcome(bool refuted) {
    auto &g = g_generation;
    if (g.draft.empty()) return;
    auto &r = g_draft_record;
    const size_t right = std::min(g.draft_confirmed - std::min(g.draft_confirmed, g.draft_forced),
                                  g.draft_guessed);
    const bool reached = g.draft_confirmed >= g.draft_forced;
    const size_t tried = right + ((refuted && reached && right < g.draft_guessed) ? 1 : 0);
    LOGv("draft: match=%zu kind=%d length=%zu forced=%zu confirmed=%zu right=%zu refuted=%d",
         g.draft_match, g.draft_kind, g.draft.size(), g.draft_forced, g.draft_confirmed, right,
         (int) refuted);
    if (tried == 0) return;
    r.first_tried[g.draft_match][g.draft_kind] += 1;
    if (right >= 1) {
        r.first_right[g.draft_match][g.draft_kind] += 1;
        r.later_tried[g.draft_match][g.draft_kind] += (float) (tried - 1);
        r.later_right[g.draft_match][g.draft_kind] += (float) (right - 1);
    }
    r.last_began_right = right >= 1;
}

static void free_generation_samplers() {
    if (g_generation.grammar != nullptr) llama_sampler_free(g_generation.grammar);
    g_generation.grammar = nullptr;
    g_generation.plain = nullptr;
}

/**
 * Whether the grammar, in its current state, lets [token] come next. Asks about that one token
 * instead of the whole vocabulary, which is what makes checking the model's choice cheap.
 */
static bool grammar_allows(llama_sampler *grammar, llama_token token) {
    llama_token_data one = {token, 0.0f, 0.0f};
    llama_token_data_array single = {&one, 1, -1, false};
    llama_sampler_apply(grammar, &single);
    return !std::isinf(one.logit);
}

/** The first candidate with the highest logit, as the greedy sampler picks it. */
static size_t best_candidate(const std::vector<llama_token_data> &candidates) {
    size_t best = 0;
    for (size_t i = 1; i < candidates.size(); i++) {
        if (candidates[i].logit > candidates[best].logit) best = i;
    }
    return best;
}

/** The first token with the highest score. */
static size_t best_score(const std::vector<float> &scores) {
    return (size_t) (std::max_element(scores.begin(), scores.end()) - scores.begin());
}

/**
 * Picks the next token of a grammar-constrained reply: the most likely token the grammar allows,
 * after the repetition penalty. The same token a `grammar -> penalties -> greedy` sampler chain
 * picks, found without that chain's cost.
 *
 * The chain asks the grammar about every token in the vocabulary, for every token written, and that
 * walk over some 150,000 token texts took about as long as a third of the model's own work. Nearly
 * always the model's first choice is already valid, so the grammar is asked about that one token,
 * then the next best if it was refused, and only about all of them when several in a row were.
 *
 * The penalty is the chain's too, worked out for the few tokens it can move instead of looked up
 * for every token in the vocabulary.
 */
static llama_token sample_constrained(llama_context *context, const llama_vocab *vocab) {
    auto &g = g_generation;
    const float *logits = llama_get_logits_ith(context, g.logits_index);
    const size_t n_vocab = (size_t) llama_vocab_n_tokens(vocab);

    g.scores.assign(logits, logits + n_vocab);
    for (const llama_token token : g.recent) {
        const float logit = logits[token];
        g.scores[(size_t) token] = logit <= 0 ? logit * PENALTY_REPEAT : logit / PENALTY_REPEAT;
    }

    size_t best = best_score(g.scores);
    bool allowed = false;
    for (int check = 0; check < GRAMMAR_SINGLE_CHECKS; check++) {
        allowed = grammar_allows(g.grammar, (llama_token) best);
        if (allowed) break;
        g.stats.grammar_rejects++;
        g.scores[best] = -INFINITY;
        best = best_score(g.scores);
    }
    if (!allowed) {
        g.stats.grammar_full_masks++;
        g.candidates.resize(n_vocab);
        for (size_t id = 0; id < n_vocab; id++) {
            g.candidates[id] = llama_token_data{(llama_token) id, g.scores[id], 0.0f};
        }
        llama_token_data_array all = {g.candidates.data(), g.candidates.size(), -1, false};
        llama_sampler_apply(g.grammar, &all);
        best = best_candidate(g.candidates);
    }

    const llama_token token = (llama_token) best;
    llama_sampler_accept(g.grammar, token);
    g.recent.push_back(token);
    if (g.recent.size() > PENALTY_LAST_TOKENS) g.recent.erase(g.recent.begin());
    return token;
}

/** Picks the next token of the reply from the logits the last decode left for it. */
static llama_token sample_next(llama_context *context, const llama_vocab *vocab) {
    auto &g = g_generation;
    if (g.ending) return g.draft[g.draft_confirmed];
    if (g.grammar != nullptr) return sample_constrained(context, vocab);
    return llama_sampler_sample(g.plain, context, g.logits_index);
}

/** The most tokens of dropped context kept to guess from; see g_draft_memory. */
static constexpr size_t DRAFT_MEMORY_TOKENS = 4096;

/**
 * Context the KV cache dropped when a prompt departed from it: the turns of an earlier conversation,
 * or of the one a saved prompt state came from. Guesses are drawn from it when the prompt itself
 * gives no lead, which is how the first reply of a conversation can still be guessed to open the
 * way replies before it did. Guarded by g_globals_mutex.
 */
static std::vector<llama_token> g_draft_memory;

/** Where the ending of a token sequence appeared in some text, and how much of it. */
struct Repeat {
    size_t length = 0;
    /** The index in the text just past the repeat, where what followed it begins. */
    size_t end = 0;
    /** The same for the occurrence before that one that repeats as much, 0 when there is none. */
    size_t earlier_end = 0;
};

/**
 * Finds where the ending of [history] appears in [text] at or before [last_end], preferring the
 * longest repeat and, between equally long ones, the latest.
 */
static Repeat find_repeat(const std::vector<llama_token> &text, size_t last_end,
                          const std::vector<llama_token> &history) {
    Repeat best;
    const size_t n = history.size();
    for (size_t end = last_end; end >= 1; end--) {
        if (text[end - 1] != history[n - 1]) continue;
        size_t length = 1;
        while (length < DRAFT_MAX_MATCH && length < end && length < n
               && text[end - 1 - length] == history[n - 1 - length]) {
            length++;
        }
        if (length > best.length) {
            best = {length, end, 0};
        } else if (length == best.length && best.earlier_end == 0) {
            best.earlier_end = end;
            // Nothing found from here on could change either.
            if (length == DRAFT_MAX_MATCH) break;
        }
    }
    return best;
}

/**
 * Guesses the tokens that follow [history] by finding where its ending last appeared, earlier in it
 * or in [memory], and taking what came next there. A reply repeats its context constantly: the
 * envelope of a tool call, a tool's name and argument names, a path a tool result listed, code
 * being edited.
 *
 * @param history every token so far, the prompt and the reply
 * @param memory earlier context to fall back on; used only where it repeats more of the ending
 * @param limit the most tokens to guess
 * @param draft receives the guess; left empty when the ending appears nowhere
 * @param agreed set when the ending appeared twice and the guess is what followed it both times
 * @return how many tokens of the ending repeated, 0 when there is no guess
 */
static size_t guess_continuation(const std::vector<llama_token> &history,
                                 const std::vector<llama_token> &memory, size_t limit,
                                 std::vector<llama_token> &draft, bool &agreed) {
    draft.clear();
    agreed = false;
    const size_t n = history.size();
    if (limit == 0 || n <= DRAFT_MIN_MATCH) return 0;

    const std::vector<llama_token> *source = &history;
    Repeat best = find_repeat(history, n - 1, history);
    if (memory.size() > 1) {
        const Repeat remembered = find_repeat(memory, memory.size() - 1, history);
        if (remembered.length > best.length) {
            best = remembered;
            source = &memory;
        }
    }
    if (best.length < DRAFT_MIN_MATCH) return 0;

    // Where the same words were followed by different ones before, they will be again: a template
    // sentence repeats up to the point it was written for, and the guess stops there.
    agreed = best.earlier_end != 0;
    for (size_t i = 0; best.end + i < source->size() && draft.size() < limit; i++) {
        const llama_token token = (*source)[best.end + i];
        if (agreed && (*source)[best.earlier_end + i] != token) break;
        draft.push_back(token);
    }
    return draft.empty() ? 0 : best.length;
}

/**
 * Cuts [draft] at the first token the reply could not contain: one that ends the reply, or one the
 * grammar would refuse where it stands. Decoding past it would be work thrown away for certain.
 */
static void keep_plausible(const llama_vocab *vocab, std::vector<llama_token> &draft) {
    llama_sampler *grammar = g_generation.grammar == nullptr
            ? nullptr : llama_sampler_clone(g_generation.grammar);
    size_t kept = 0;
    for (; kept < draft.size(); kept++) {
        const llama_token token = draft[kept];
        if (llama_vocab_is_eog(vocab, token) || llama_vocab_is_control(vocab, token)) break;
        if (grammar != nullptr) {
            if (!grammar_allows(grammar, token)) break;
            llama_sampler_accept(grammar, token);
        }
    }
    draft.resize(kept);
    if (grammar != nullptr) llama_sampler_free(grammar);
}

/** The most bytes of forced text looked for at once, which is more than a decode has room for. */
static constexpr size_t FORCED_MAX_BYTES = 64;

static const ByteTokens &byte_tokens_of(const llama_vocab *vocab) {
    ByteTokens &bytes = g_byte_tokens;
    if (bytes.vocab == vocab) return bytes;
    std::fill(std::begin(bytes.token), std::end(bytes.token), LLAMA_TOKEN_NULL);
    const int n_vocab = llama_vocab_n_tokens(vocab);
    for (llama_token id = 0; id < n_vocab; id++) {
        if (llama_vocab_is_control(vocab, id)) continue;
        const std::string piece = token_to_piece(vocab, id);
        if (piece.size() != 1) continue;
        llama_token &slot = bytes.token[(unsigned char) piece[0]];
        if (slot == LLAMA_TOKEN_NULL) slot = id;
    }
    bytes.complete = true;
    for (int byte = 1; byte < 256; byte++) {
        const bool in_text = byte == '\t' || byte == '\n' || byte == '\r' || (byte >= 0x20 && byte < 0x7F)
                || (byte >= 0x80 && byte <= 0xF4 && byte != 0xC0 && byte != 0xC1);
        if (in_text && bytes.token[byte] == LLAMA_TOKEN_NULL) bytes.complete = false;
    }
    bytes.vocab = vocab;
    return bytes;
}

/**
 * Tokenizes [text] the way a model writes it under a grammar: a marker with a token of its own,
 * such as `<tool_call>`, is spelled out in ordinary tokens. The model is asked for every token, so
 * a different spelling than its own costs a decode and never changes the reply.
 *
 * ponytail: a model that does write the marker's own token refuses this spelling once a reply.
 * Pick the spelling from what the model confirmed before if such a model is to gain from this.
 */
static std::vector<llama_token> tokenize_spelled(const llama_vocab *vocab, const std::string &text) {
    std::vector<llama_token> tokens = tokenize(vocab, text, false, false);
    size_t offset = 0;
    for (const llama_token token : tokens) {
        const int marker = LLAMA_TOKEN_ATTR_USER_DEFINED | LLAMA_TOKEN_ATTR_CONTROL | LLAMA_TOKEN_ATTR_UNKNOWN;
        if (llama_vocab_get_attr(vocab, token) & marker) {
            // Cut after the marker's first byte, which is what keeps the tokenizer from seeing it whole.
            tokens = tokenize(vocab, text.substr(0, offset + 1), false, false);
            const std::vector<llama_token> rest = tokenize_spelled(vocab, text.substr(offset + 1));
            tokens.insert(tokens.end(), rest.begin(), rest.end());
            return tokens;
        }
        offset += token_to_piece(vocab, token).size();
    }
    return tokens;
}

/**
 * The text the grammar leaves no choice about from where it stands: a tool call's envelope, an
 * argument's name, the rest of a tool's name once its first letters are written. Found by asking a
 * copy of the grammar which single bytes may come next, for as long as only one may.
 *
 * A byte the vocabulary has no token of its own for cannot be asked about, so the text may be less
 * forced than it looks. That costs a refused guess at worst, since the model is asked for every
 * token of it. Only [ends] is taken on the grammar's word, so it is set only where every byte that
 * text is made of could be asked about.
 *
 * ponytail: a control character other than tab and newline is not counted among those bytes, so a
 * grammar that allowed one where the reply may also end would lose it.
 *
 * @param ends set when the grammar is complete after the text, so the reply can only stop there
 */
static std::string forced_text(const llama_vocab *vocab, bool &ends) {
    ends = false;
    std::string text;
    const ByteTokens &bytes = byte_tokens_of(vocab);

    const llama_token end = llama_vocab_eos(vocab) != LLAMA_TOKEN_NULL
            ? llama_vocab_eos(vocab) : llama_vocab_eot(vocab);
    if (end == LLAMA_TOKEN_NULL) return text;

    std::vector<llama_token_data> asked;
    llama_sampler *grammar = llama_sampler_clone(g_generation.grammar);
    while (text.size() < FORCED_MAX_BYTES) {
        asked.clear();
        asked.push_back({end, 0.0f, 0.0f});
        for (int byte = 1; byte < 256; byte++) {
            if (bytes.token[byte] != LLAMA_TOKEN_NULL) asked.push_back({bytes.token[byte], 0.0f, 0.0f});
        }
        llama_token_data_array all = {asked.data(), asked.size(), -1, false};
        llama_sampler_apply(grammar, &all);
        // A reply that may stop here has a choice left even when only one byte may follow.
        const bool may_end = !std::isinf(asked[0].logit);
        llama_token only = LLAMA_TOKEN_NULL;
        int allowed = 0;
        for (size_t i = 1; i < asked.size(); i++) {
            if (std::isinf(asked[i].logit)) continue;
            only = asked[i].id;
            allowed++;
        }
        if (allowed != 1 || may_end) {
            ends = allowed == 0 && may_end && bytes.complete;
            break;
        }
        llama_sampler_accept(grammar, only);
        text += token_to_piece(vocab, only);
    }
    llama_sampler_free(grammar);
    // A character the grammar forces only the first bytes of is the model's to write.
    while (!text.empty() && !is_valid_utf8(text.c_str())) {
        text.pop_back();
        ends = false;
    }
    return text;
}

/**
 * Whether tokens can be taken back out of the context's memory once decoded. A model with recurrent
 * layers keeps one running state, not one entry per token, so nothing can be decoded on a guess
 * with it and its cache is reusable only by a prompt that extends it.
 */
static bool can_roll_back(const llama_context *context) {
    const llama_model *model = llama_get_model(context);
    return !llama_model_is_recurrent(model) && !llama_model_is_hybrid(model);
}

/**
 * Removes from the KV cache the guessed tokens the model did not confirm, which sit after the
 * confirmed ones.
 */
static void drop_unconfirmed(llama_context *context, bool refuted) {
    auto &g = g_generation;
    record_draft_outcome(refuted);
    if (g.draft_confirmed < g.draft.size()) {
        size_t confirmed;
        {
            std::lock_guard<std::mutex> lock(g_globals_mutex);
            confirmed = g_cached_tokens.size();
        }
        llama_memory_seq_rm(llama_get_memory(context), 0, (llama_pos) confirmed, -1);
    }
    g.draft.clear();
    g.draft_confirmed = 0;
    g.draft_forced = 0;
    g.ending = false;
}

/**
 * Fills [draft] with the tokens to decode ahead of the model's own picks: first the text the
 * grammar forces after [history], which the model can only split into tokens another way, then a
 * guess at what follows it. Sized to what the context and the reply's token limit still have room
 * for.
 *
 * @param with_read whether the tokens ride along with a prompt read instead of a decode of their own
 */
static void prepare_draft(llama_context *context, const llama_vocab *vocab,
                          const std::vector<llama_token> &history, std::vector<llama_token> &draft,
                          bool with_read) {
    auto &g = g_generation;
    const int room_in_context = (int) llama_n_ctx(context) - (int) history.size();
    const int room_in_reply = g.max_tokens - g.stats.generated;
    const int limit = can_roll_back(context)
                      ? std::min({g_draft_max.load(), room_in_context, room_in_reply}) : 0;
    draft.clear();
    g.draft_guessed = 0;
    g.draft_forced = 0;
    g.ending = false;
    if (limit <= 0) return;

    bool ends = false;
    if (g.grammar != nullptr) {
        draft = tokenize_spelled(vocab, forced_text(vocab, ends));
        const size_t whole = draft.size();
        draft.resize(std::min(whole, (size_t) limit));
        // A tokenizer that adds to the text it is given, a leading space say, is caught here.
        keep_plausible(vocab, draft);
        ends = ends && draft.size() == whole;
        // One forced token alone is the seam before the model's next choice, and the model writes
        // the two as one token: `_file`, not `_` then `file`.
        if (!ends && draft.size() == 1) draft.clear();
    }
    g.draft_forced = draft.size();
    if (ends) {
        g.ending = !with_read;
        return;
    }

    std::vector<llama_token> guess;
    bool agreed = false;
    {
        std::vector<llama_token> extended;
        if (!draft.empty()) {
            extended = history;
            extended.insert(extended.end(), draft.begin(), draft.end());
        }
        std::lock_guard<std::mutex> lock(g_globals_mutex);
        g.draft_match = guess_continuation(draft.empty() ? history : extended, g_draft_memory,
                                           (size_t) limit - draft.size(), guess, agreed);
    }
    g.draft_kind = draft_kind(g_draft_record.last_began_right, agreed);
    draft.insert(draft.end(), guess.begin(), guess.end());
    // Cut to what the reply could contain first: the length is then chosen among decodes that can
    // really be made.
    keep_plausible(vocab, draft);
    g.draft_forced = std::min(g.draft_forced, draft.size());
    const size_t guessed = draft.size() - g.draft_forced;
    if (with_read) {
        draft.resize(g.draft_forced + worthwhile_with_read(g.draft_match, g.draft_kind, guessed));
        g.draft_guessed = draft.size() - g.draft_forced;
        return;
    }
    if (draft.empty()) return;
    // A longer decode than the forced tokens and the guess is filled up with the last of them,
    // which only has to occupy the place.
    const size_t after = worthwhile_draft_length(g.draft_match, g.draft_kind, guessed,
                                                 (size_t) limit - g.draft_forced, g.draft_forced);
    draft.resize(g.draft_forced + after, draft.back());
    g.draft_guessed = std::min(guessed, after);
}

/**
 * Makes [token], which the model just picked, part of the context, leaving logits for the token
 * after it.
 *
 * If the last decode had guessed this token, it is in the context already and costs nothing here.
 * Otherwise it is decoded now, together with a fresh guess at the tokens after it: decoding several
 * tokens at once costs far less than decoding them one by one, so every guess the model goes on to
 * confirm is a token it did not have to wait a full decode for. A wrong guess changes nothing in
 * the reply, since each token is still picked from the model's own logits; it only wastes the
 * share of the decode that was spent on it.
 *
 * @return false when the decode failed
 */
static bool feed(llama_context *context, llama_batch *batch, const llama_vocab *vocab,
                 llama_token token) {
    auto &g = g_generation;

    if (g.draft_confirmed < g.draft.size() && g.draft[g.draft_confirmed] == token) {
        if (g.draft_confirmed < g.draft_forced) g.stats.forced++; else g.stats.accepted++;
        g.draft_confirmed++;
        if (g.ending) return true;
        g.logits_index = g.draft_base + (int32_t) g.draft_confirmed;
        std::lock_guard<std::mutex> lock(g_globals_mutex);
        g_cached_tokens.push_back(token);
        return true;
    }

    drop_unconfirmed(context, g.draft_confirmed < g.draft.size());

    std::vector<llama_token> history;
    {
        std::lock_guard<std::mutex> lock(g_globals_mutex);
        history = g_cached_tokens;
    }
    const llama_pos position = (llama_pos) history.size();
    history.push_back(token);
    prepare_draft(context, vocab, history, g.draft, false);
    if (g.ending) return true;

    batch_clear(*batch);
    batch_add(*batch, token, position, true);
    for (size_t i = 0; i < g.draft.size(); i++) {
        batch_add(*batch, g.draft[i], position + 1 + (llama_pos) i, true);
    }

    const int64_t started = ggml_time_us();
    const int32_t status = llama_decode(context, *batch);
    const int64_t elapsed = ggml_time_us() - started;
    g.stats.decode_us += elapsed;
    g.stats.decodes++;
    record_decode_cost(batch->n_tokens, elapsed);
    if (status != 0) {
        LOGe("generate: llama_decode() failed with %d", status);
        llama_memory_seq_rm(llama_get_memory(context), 0, position, -1);
        g.draft.clear();
        return false;
    }

    g.stats.drafted += (int32_t) g.draft.size();
    g.draft_base = 0;
    g.logits_index = 0;
    std::lock_guard<std::mutex> lock(g_globals_mutex);
    g_cached_tokens.push_back(token);
    return true;
}

/**
 * Turns a sampled token into the text to hand back, holding bytes back until they complete a
 * character and cutting the reply at a stop string.
 *
 * @param stopped set when a stop string was reached; the returned text is what came before it
 */
static std::string take_text(const llama_vocab *vocab, llama_token token, bool &stopped) {
    auto &g = g_generation;
    stopped = false;
    g.pending += token_to_piece(vocab, token);
    if (!is_valid_utf8(g.pending.c_str())) return "";

    std::lock_guard<std::mutex> lock(g_globals_mutex);
    const size_t prior_length = g_generated_text.size();
    g_generated_text += g.pending;
    for (const auto &stop : g_stop_strings) {
        if (stop.empty() || g_generated_text.size() < stop.size()) continue;
        // A stop string that was complete before this token would have ended the reply already.
        const size_t from = prior_length > stop.size() ? prior_length - stop.size() : 0;
        const size_t at = g_generated_text.find(stop, from);
        if (at == std::string::npos) continue;

        LOGi("generate: stop string matched: %s", stop.c_str());
        std::string before = at > prior_length ? g.pending.substr(0, at - prior_length) : "";
        g_generated_text.resize(at);
        g.pending.clear();
        stopped = true;
        return before;
    }

    std::string text;
    text.swap(g.pending);
    return text;
}

/**
 * Splits [text] into tokens, keeping from the front every cached token that spells out the text
 * where it stands, and splitting only what follows them.
 *
 * Splitting the whole text afresh loses the cache at the model's first reply. The model writes
 * "<tool_call>" as four ordinary tokens, the tokenizer reads the same text back as one special
 * token, and a cache compared by token would read every reply again in the turn after it, along
 * with everything that followed. Where the text does depart from the cache, the token after the
 * last one kept starts there, which can split a word differently than a fresh split would have.
 *
 * ponytail: a model whose first token is not in the text (a BOS marker, or a tokenizer that adds a
 * leading space) keeps nothing here and is compared by token as before. Skip such a token in the
 * walk if one of those models is to gain from this.
 *
 * @param parse_special whether special tokens written out in [text] count as such; the cache is
 *   only kept when they do, since it may hold them
 */
static std::vector<llama_token> tokenize_keeping_cache(const llama_vocab *vocab, const char *text,
                                                       bool parse_special) {
    std::vector<llama_token> tokens;
    size_t offset = 0;
    if (parse_special && g_kv_cache_reuse.load()) {
        std::lock_guard<std::mutex> lock(g_globals_mutex);
        for (const llama_token token : g_cached_tokens) {
            const std::string piece = token_to_piece(vocab, token);
            if (piece.empty() || strncmp(text + offset, piece.c_str(), piece.size()) != 0) break;
            offset += piece.size();
            tokens.push_back(token);
        }
    }
    const auto rest = tokenize(vocab, text + offset, tokens.empty(), parse_special);
    tokens.insert(tokens.end(), rest.begin(), rest.end());
    return tokens;
}

/**
 * Starts a reply: reads the part of [jtext] the KV cache does not already hold, and sets up the
 * sampling that completion_loop() then draws on. completion_finish() must follow, whether or not
 * the reply completes.
 *
 * @param sampler_pointer the load-time sampler, used when [jgrammar] is null or does not parse
 * @param jgrammar a GBNF grammar the reply must match, entered at its "root" rule, or null
 * @return the prompt's length in tokens
 */
extern "C"
JNIEXPORT jint JNICALL
Java_android_llama_cpp_LLamaAndroid_completion_1init(
        JNIEnv *env,
        jobject,
        jlong context_pointer,
        jlong batch_pointer,
        jlong sampler_pointer,
        jstring jtext,
        jboolean format_chat,
        jint n_len,
        jobjectArray stop,
        jstring jgrammar) {

    {
        std::lock_guard<std::mutex> lock(g_globals_mutex);
        g_generated_text.clear();
        g_stop_requested.store(false);
        g_stop_strings.clear();
    }
    if (stop != nullptr) {
        int stop_count = env->GetArrayLength(stop);
        for (int i = 0; i < stop_count; i++) {
            auto jstr = (jstring) env->GetObjectArrayElement(stop, i);
            if (jstr) {
                const char *chars = env->GetStringUTFChars(jstr, nullptr);
                if (chars) {
                    {
                        std::lock_guard<std::mutex> lock(g_globals_mutex);
                        g_stop_strings.emplace_back(chars);
                    }
                    env->ReleaseStringUTFChars(jstr, chars);
                }
                env->DeleteLocalRef(jstr);
            }
        }
    }

    const auto context = reinterpret_cast<llama_context *>(context_pointer);
    const auto batch = reinterpret_cast<llama_batch *>(batch_pointer);
    const llama_vocab *vocab = llama_model_get_vocab(llama_get_model(context));

    auto &g = g_generation;
    free_generation_samplers();
    g.pending.clear();
    g.draft.clear();
    g.draft_confirmed = 0;
    g.draft_forced = 0;
    g.ending = false;
    g.recent.clear();
    g.logits_index = -1;
    g.max_tokens = n_len;
    g.stats = GenerationStats();
    g.plain = reinterpret_cast<llama_sampler *>(sampler_pointer);

    if (jgrammar != nullptr) {
        // NULL under memory pressure (pending OOM); clear the exception and write free text.
        const char *grammar_text = env->GetStringUTFChars(jgrammar, nullptr);
        if (grammar_text == nullptr) {
            if (env->ExceptionCheck()) env->ExceptionClear();
        } else {
            g.grammar = llama_sampler_init_grammar(vocab, grammar_text, "root");
            env->ReleaseStringUTFChars(jgrammar, grammar_text);
        }
        if (g.grammar == nullptr) {
            LOGe("generate: the grammar did not build; the reply is not constrained");
        }
    }

    const auto text = env->GetStringUTFChars(jtext, 0);
    bool parse_special = (format_chat == JNI_TRUE);
    const auto tokens_list = tokenize_keeping_cache(vocab, text, parse_special);

    int n_ctx = llama_n_ctx(context);
    size_t n_kv_req = tokens_list.size() + static_cast<size_t>(n_len);
    LOGi("prefill: n_len = %d, n_ctx = %d, n_kv_req = %zu", n_len, n_ctx, n_kv_req);

    if (n_kv_req > n_ctx) {
        LOGe("prefill: n_kv_req > n_ctx, the required KV cache size is not big enough");
        // Released before returning, as on every other exit from here: jtext is pinned until it is.
        env->ReleaseStringUTFChars(jtext, text);
        throw_java(env, "java/lang/IllegalArgumentException",
                   "Prompt is too long for the model's context size.");
        return 0;
    }

    for (auto id: tokens_list) {
        LOGv("prefill: token `%s` -> %d", token_to_piece(vocab, id).c_str(), id);
    }

    // Reuse the longest common prefix with the cached sequence so the unchanged prefix (system prompt) isn't re-prefilled.
    size_t lcp = 0;
    {
        std::lock_guard<std::mutex> lock(g_globals_mutex);
        if (g_kv_cache_reuse.load() && !g_cached_tokens.empty()) {
            const size_t maxlcp = std::min(g_cached_tokens.size(), tokens_list.size());
            while (lcp < maxlcp && g_cached_tokens[lcp] == tokens_list[lcp]) {
                lcp++;
            }
            if (lcp < maxlcp) {
                // Names what made the cache useless from here on, which is otherwise invisible.
                LOGi("prefill: cache holds %zu tokens but the prompt departs from it at %zu: "
                     "had `%s` (%d), now `%s` (%d)", g_cached_tokens.size(), lcp,
                     token_to_piece(vocab, g_cached_tokens[lcp]).c_str(), g_cached_tokens[lcp],
                     token_to_piece(vocab, tokens_list[lcp]).c_str(), tokens_list[lcp]);
            }
            // What the cache is about to drop stays on as text to guess from.
            g_draft_memory.insert(g_draft_memory.end(), g_cached_tokens.begin() + (long) lcp,
                                  g_cached_tokens.end());
            if (g_draft_memory.size() > DRAFT_MEMORY_TOKENS) {
                g_draft_memory.erase(g_draft_memory.begin(),
                                     g_draft_memory.end() - (long) DRAFT_MEMORY_TOKENS);
            }
        }
    }

    // Always leave at least one token to decode, so we get logits for the next token.
    if (lcp == tokens_list.size() && lcp > 0) {
        lcp--;
    }
    {
        std::lock_guard<std::mutex> lock(g_globals_mutex);
        if (lcp < g_cached_tokens.size() && !can_roll_back(context)) lcp = 0;
    }

    llama_memory_t mem = llama_get_memory(context);
    if (lcp == 0) {
        // Nothing reusable — full reset.
        llama_memory_clear(mem, true);
    } else {
        // Evict cached positions past the common prefix.
        llama_memory_seq_rm(mem, 0, (llama_pos) lcp, -1);
    }

    // Sliced: the batch's fixed capacity can now sit far below n_ctx, and overrunning it wrecks the heap.
    const size_t batch_capacity = batch_capacity_of(batch);
    const size_t chunk_limit = std::min<size_t>(batch_capacity, llama_n_batch(context));

    if (chunk_limit == 0) {
        // Not llama_n_batch(context): an untracked batch has an unknown allocation to overrun.
        LOGe("prefill: batch was not created by new_batch(), so its capacity is unknown");
        forget_cached_prefix(context);
        env->ReleaseStringUTFChars(jtext, text);
        throw_java(env, "java/lang/IllegalStateException",
                   "Batch capacity is unknown.");
        return 0;
    }

    const size_t prefill_tokens = tokens_list.size() - lcp;
    const size_t slices = (prefill_tokens + chunk_limit - 1) / chunk_limit;
    // The only direct evidence the chunked path ran rather than the old single-batch prefill.
    LOGi("prefill: %zu tokens (%zu reused from cache) in %zu slice(s) of at most %zu",
         prefill_tokens, lcp, slices, chunk_limit);

    const int generation_threads = llama_n_threads(context);
    llama_set_n_threads(context, generation_threads, g_read_threads.load());
    const int64_t started = ggml_time_us();
    for (size_t start = lcp; start < tokens_list.size(); start += chunk_limit) {
        const size_t end = std::min(start + chunk_limit, tokens_list.size());
        batch_clear(*batch);
        for (size_t i = start; i < end; i++) {
            batch_add(*batch, tokens_list[i], (llama_pos) i, false);
        }

        // Only the last prompt token needs logits; earlier slices just populate the KV cache.
        if (end == tokens_list.size() && batch->n_tokens > 0) {
            batch->logits[batch->n_tokens - 1] = true;
            g.draft_base = batch->n_tokens - 1;
            g.logits_index = g.draft_base;
            // The reply's first tokens are forced or guessed here, so that reading the prompt also
            // yields them: a reply nearly always opens the way the one before it did.
            prepare_draft(context, vocab, tokens_list, g.draft, true);
            g.draft.resize(std::min(g.draft.size(), chunk_limit - (size_t) batch->n_tokens));
            g.draft_forced = std::min(g.draft_forced, g.draft.size());
            g.draft_guessed = g.draft.size() - g.draft_forced;
            for (size_t i = 0; i < g.draft.size(); i++) {
                batch_add(*batch, g.draft[i], (llama_pos) (end + i), true);
            }
            g.stats.drafted += (int32_t) g.draft.size();
        }

        if (batch->n_tokens > 0 && llama_decode(context, *batch) != 0) {
            LOGe("prefill: llama_decode() failed for tokens %zu..%zu", start, end);
            forget_cached_prefix(context);
            env->ReleaseStringUTFChars(jtext, text);
            throw_java(env, "java/lang/IllegalStateException",
                       "Failed to process the prompt.");
            return 0;
        }
    }
    g.stats.prefill_us = ggml_time_us() - started;
    // The engine gives every decode of more than one token its prompt-reading thread count, which
    // takes in the slow cores. The few tokens of a guess wait on those cores more than they gain,
    // so the reply's decodes all run on the generation threads.
    llama_set_n_threads(context, generation_threads, generation_threads);
    g.stats.prompt_tokens = (int32_t) tokens_list.size();
    g.stats.reused_tokens = (int32_t) lcp;
    if (prefill_tokens >= 32) {
        g_decode_cost.read_token_us = (double) g.stats.prefill_us / (double) (prefill_tokens + g.draft.size());
    }

    // Recorded only after every slice decoded, so the record matches what the KV cache holds.
    {
        std::lock_guard<std::mutex> lock(g_globals_mutex);
        g_cached_tokens.assign(tokens_list.begin(), tokens_list.end());
    }

    env->ReleaseStringUTFChars(jtext, text);

    return (jint) tokens_list.size();
}

/**
 * Writes the reply's next token.
 *
 * @return its text, empty while a character is still incomplete, or null when the reply is over
 */
extern "C"
JNIEXPORT jstring JNICALL
Java_android_llama_cpp_LLamaAndroid_completion_1loop(
        JNIEnv *env,
        jobject,
        jlong context_pointer,
        jlong batch_pointer
) {
    const auto context = reinterpret_cast<llama_context *>(context_pointer);
    const auto batch = reinterpret_cast<llama_batch *>(batch_pointer);
    const llama_vocab *vocab = llama_model_get_vocab(llama_get_model(context));
    auto &g = g_generation;

    if (g_stop_requested.load()) {
        return nullptr;
    }
    if (g.ending && g.draft_confirmed >= g.draft_forced) {
        return nullptr;
    }

    const int64_t started = ggml_time_us();
    const llama_token token = sample_next(context, vocab);
    g.stats.sample_us += ggml_time_us() - started;

    if (llama_vocab_is_eog(vocab, token) || g.stats.generated >= g.max_tokens) {
        return nullptr;
    }
    g.stats.generated++;

    bool stopped = false;
    const std::string text = take_text(vocab, token, stopped);
    if (stopped) {
        g_stop_requested.store(true);
        return new_jstring_utf8(env, text.c_str());
    }

    if (!feed(context, batch, vocab, token)) {
        return nullptr;
    }
    return new_jstring_utf8(env, text.c_str());
}

/**
 * Ends the reply completion_init() started: clears guessed tokens out of the KV cache, so that it
 * holds exactly the tokens recorded for the next prompt to reuse, and frees the reply's samplers.
 */
extern "C"
JNIEXPORT void JNICALL
Java_android_llama_cpp_LLamaAndroid_completion_1finish(JNIEnv *, jobject, jlong context_pointer) {
    const auto context = reinterpret_cast<llama_context *>(context_pointer);
    auto &g = g_generation;
    if (context != nullptr) drop_unconfirmed(context, false);
    free_generation_samplers();

    const GenerationStats &s = g.stats;
    LOGi("generate: prompt=%d reused=%d prefill_ms=%.1f tokens=%d sample_ms=%.1f decode_ms=%.1f "
         "decodes=%d drafted=%d accepted=%d forced=%d grammar_rejects=%d grammar_full_masks=%d "
         "single_ms=%.1f read_token_ms=%.1f x4=%.2f x8=%.2f x12=%.2f",
         s.prompt_tokens, s.reused_tokens, s.prefill_us / 1000.0, s.generated, s.sample_us / 1000.0,
         s.decode_us / 1000.0, s.decodes, s.drafted, s.accepted, s.forced, s.grammar_rejects,
         s.grammar_full_masks, g_decode_cost.single_us / 1000.0, g_decode_cost.read_token_us / 1000.0,
         decode_multiple(4), decode_multiple(8), decode_multiple(12));
}

/**
 * What the last reply cost, in the order LLamaAndroid.GenerationStats reads it: prefill, sampling
 * and decoding time in microseconds, then the token and decode counts.
 */
extern "C"
JNIEXPORT jlongArray JNICALL
Java_android_llama_cpp_LLamaAndroid_completion_1stats(JNIEnv *env, jobject) {
    const GenerationStats &s = g_generation.stats;
    const jlong values[] = {
            s.prefill_us, s.sample_us, s.decode_us, s.prompt_tokens, s.reused_tokens, s.generated,
            s.decodes, s.drafted, s.accepted, s.grammar_rejects, s.grammar_full_masks, s.forced,
    };
    const jsize count = sizeof(values) / sizeof(values[0]);
    jlongArray result = env->NewLongArray(count);
    if (result != nullptr) env->SetLongArrayRegion(result, 0, count, values);
    return result;
}

/**
 * Writes what the KV cache holds, and the tokens it holds it for, to [jpath]. A context created
 * later can then start from it with load_prompt_state() instead of reading the same prompt again,
 * which on a phone is most of the wait for a first reply.
 *
 * @return whether the file was written
 */
extern "C"
JNIEXPORT jboolean JNICALL
Java_android_llama_cpp_LLamaAndroid_save_1prompt_1state(JNIEnv *env, jobject, jlong context_pointer,
                                                        jstring jpath) {
    const auto context = reinterpret_cast<llama_context *>(context_pointer);
    std::vector<llama_token> tokens;
    {
        std::lock_guard<std::mutex> lock(g_globals_mutex);
        tokens = g_cached_tokens;
    }
    if (context == nullptr || tokens.empty()) return JNI_FALSE;
    const char *path = env->GetStringUTFChars(jpath, nullptr);
    if (path == nullptr) return JNI_FALSE;
    const size_t written = llama_state_seq_save_file(context, path, 0, tokens.data(), tokens.size());
    env->ReleaseStringUTFChars(jpath, path);
    return written > 0 ? JNI_TRUE : JNI_FALSE;
}

/**
 * Fills the KV cache from a file written by save_prompt_state(). The next prompt is then read only
 * from where it departs from the saved one, as it would be had this context read the saved one.
 *
 * The file must come from the same model and KV cache type: the engine refuses one whose layers
 * have another shape, but cannot tell two models of one shape apart.
 *
 * @return how many tokens the cache now holds, 0 when the file could not be used
 */
extern "C"
JNIEXPORT jint JNICALL
Java_android_llama_cpp_LLamaAndroid_load_1prompt_1state(JNIEnv *env, jobject, jlong context_pointer,
                                                        jstring jpath) {
    const auto context = reinterpret_cast<llama_context *>(context_pointer);
    if (context == nullptr) return 0;
    const char *path = env->GetStringUTFChars(jpath, nullptr);
    if (path == nullptr) return 0;
    std::vector<llama_token> tokens(llama_n_ctx(context));
    size_t count = 0;
    const size_t read = llama_state_seq_load_file(context, path, 0, tokens.data(), tokens.size(), &count);
    env->ReleaseStringUTFChars(jpath, path);

    std::lock_guard<std::mutex> lock(g_globals_mutex);
    if (read == 0) {
        // A file that failed part-way may have left cells behind that no token list describes.
        llama_memory_clear(llama_get_memory(context), true);
        g_cached_tokens.clear();
        return 0;
    }
    tokens.resize(count);
    g_cached_tokens = tokens;
    LOGi("prefill: started from %zu saved tokens", count);
    return (jint) count;
}

extern "C"
JNIEXPORT void JNICALL
Java_android_llama_cpp_LLamaAndroid_native_1configureDraft(JNIEnv *, jclass, jint max_tokens) {
    g_draft_max.store(std::clamp((int) max_tokens, 0, (int) DECODE_MAX_TOKENS - 1));
}

extern "C"
JNIEXPORT void JNICALL
Java_android_llama_cpp_LLamaAndroid_kv_1cache_1clear(JNIEnv *, jobject, jlong context) {
    llama_memory_clear(llama_get_memory(reinterpret_cast<llama_context *>(context)), true);
    std::lock_guard<std::mutex> lock(g_globals_mutex);
    g_cached_tokens.clear();
}


extern "C"
JNIEXPORT jint JNICALL
Java_android_llama_cpp_LLamaAndroid_model_1n_1ctx(
        JNIEnv *env,
        jobject /* this */,
        jlong context_ptr) {
    auto *context = reinterpret_cast<llama_context *>(context_ptr);
    if (!context) {
        return 0;
    }
    return llama_n_ctx(context);
}

extern "C" JNIEXPORT jintArray JNICALL
Java_android_llama_cpp_LLamaAndroid_tokenize(
        JNIEnv *env,
        jobject /* this */,
        jlong context_ptr,
        jstring text_to_tokenize,
        jboolean add_bos) {
    auto *context = reinterpret_cast<llama_context *>(context_ptr);
    if (!context) {
        return env->NewIntArray(0); // Return empty array if context is invalid
    }

    const char *text_chars = env->GetStringUTFChars(text_to_tokenize, nullptr);
    std::string text(text_chars);
    env->ReleaseStringUTFChars(text_to_tokenize, text_chars);

    bool parse_special = false;
    const std::vector<llama_token> tokens_list = tokenize(
            llama_model_get_vocab(llama_get_model(context)), text, add_bos, parse_special);

    jintArray result = env->NewIntArray(tokens_list.size());

    if (!tokens_list.empty()) {
        env->SetIntArrayRegion(result, 0, tokens_list.size(),
                               reinterpret_cast<const jint *>(tokens_list.data()));
    }

    return result;
}
