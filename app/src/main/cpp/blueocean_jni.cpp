#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"

#define LOG_TAG "BlueOceanJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {
std::mutex g_mutex;
llama_model * g_model = nullptr;
llama_context * g_ctx = nullptr;
std::vector<llama_token> g_kv_tokens;
std::atomic<bool> g_cancel{false};
bool g_backend_initialized = false;
int g_last_kv_prefix_hits = 0;

void free_locked() {
    g_kv_tokens.clear();
    g_last_kv_prefix_hits = 0;
    if (g_ctx != nullptr) {
        llama_free(g_ctx);
        g_ctx = nullptr;
    }
    if (g_model != nullptr) {
        llama_model_free(g_model);
        g_model = nullptr;
    }
}

// Returns the number of complete, valid UTF-8 bytes at the front of `buf`.
// Any trailing incomplete multibyte sequence stays in `buf` for the next token.
size_t complete_utf8_prefix_len(const std::string & buf) {
    const size_t len = buf.size();
    size_t i = 0;
    while (i < len) {
        unsigned char c = static_cast<unsigned char>(buf[i]);
        size_t need = 1;
        if ((c & 0x80) == 0x00) {
            need = 1;
        } else if ((c & 0xE0) == 0xC0) {
            need = 2;
        } else if ((c & 0xF0) == 0xE0) {
            need = 3;
        } else if ((c & 0xF8) == 0xF0) {
            need = 4;
        } else {
            // Stray continuation or invalid byte: advance 1 to avoid deadlock.
            i += 1;
            continue;
        }
        if (i + need > len) {
            break;
        }
        i += need;
    }
    return i;
}

void emit_utf8_bytes(JNIEnv * env, jobject callbackObj, jmethodID onTokenBytesMethod,
                     const char * data, size_t len) {
    if (len == 0) return;
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(len));
    if (arr == nullptr) return;
    env->SetByteArrayRegion(arr, 0, static_cast<jsize>(len),
                            reinterpret_cast<const jbyte *>(data));
    env->CallVoidMethod(callbackObj, onTokenBytesMethod, arr);
    env->DeleteLocalRef(arr);
}
} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeInitBackend(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_backend_initialized) {
        llama_backend_init();
        g_backend_initialized = true;
        LOGI("llama.cpp backend initialized: %s", llama_print_system_info());
    }
}

JNIEXPORT jstring JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeGetSystemInfo(JNIEnv * env, jobject) {
    return env->NewStringUTF(llama_print_system_info());
}

JNIEXPORT jint JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeGetLastKvPrefixHits(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    return g_last_kv_prefix_hits;
}

JNIEXPORT jboolean JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeLoadModel(
        JNIEnv * env,
        jobject,
        jstring jModelPath,
        jint nCtx,
        jint nThreads,
        jint nBatch,
        jboolean useMmap) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_backend_initialized) {
        llama_backend_init();
        g_backend_initialized = true;
    }

    free_locked();

    const char * pathChars = env->GetStringUTFChars(jModelPath, nullptr);
    if (pathChars == nullptr) {
        return JNI_FALSE;
    }
    std::string modelPath(pathChars);
    env->ReleaseStringUTFChars(jModelPath, pathChars);

    llama_model_params mparams = llama_model_default_params();
    // Never use LLAMA_LOAD_MODE_MLOCK on non-root Android (Samsung One UI lmkd hazard)
    mparams.load_mode = (useMmap == JNI_TRUE) ? LLAMA_LOAD_MODE_MMAP : LLAMA_LOAD_MODE_NONE;

    LOGI("Loading GGUF model: %s (load_mode=%d, n_ctx=%d, threads=%d)",
         modelPath.c_str(), static_cast<int>(mparams.load_mode), nCtx, nThreads);

    g_model = llama_model_load_from_file(modelPath.c_str(), mparams);
    if (g_model == nullptr && mparams.load_mode == LLAMA_LOAD_MODE_MMAP) {
        LOGI("mmap load failed; retrying with LLAMA_LOAD_MODE_NONE");
        mparams.load_mode = LLAMA_LOAD_MODE_NONE;
        g_model = llama_model_load_from_file(modelPath.c_str(), mparams);
    }
    if (g_model == nullptr) {
        LOGE("Failed to load model: %s", modelPath.c_str());
        return JNI_FALSE;
    }

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = static_cast<uint32_t>(nCtx > 512 ? nCtx : 2048);
    cparams.n_batch = static_cast<uint32_t>(nBatch > 64 ? nBatch : 512);
    cparams.n_threads = nThreads > 0 ? nThreads : 4;
    cparams.n_threads_batch = cparams.n_threads;

    g_ctx = llama_init_from_model(g_model, cparams);
    if (g_ctx == nullptr) {
        LOGE("Failed to create llama_context");
        free_locked();
        return JNI_FALSE;
    }

    LOGI("Model loaded cleanly into native memory");
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeUnloadModel(JNIEnv *, jobject) {
    g_cancel.store(true);
    std::lock_guard<std::mutex> lock(g_mutex);
    free_locked();
    LOGI("Model unloaded");
}

JNIEXPORT void JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeCancelGeneration(JNIEnv *, jobject) {
    g_cancel.store(true);
}

JNIEXPORT jint JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeGenerateStream(
        JNIEnv * env,
        jobject,
        jstring jPrompt,
        jint maxTokens,
        jfloat temperature,
        jfloat topP,
        jint topK,
        jobject callbackObj) {
    g_cancel.store(false);
    std::lock_guard<std::mutex> lock(g_mutex);

    if (g_model == nullptr || g_ctx == nullptr) {
        LOGE("nativeGenerateStream called with no loaded model");
        return -1;
    }

    const char * promptChars = env->GetStringUTFChars(jPrompt, nullptr);
    if (promptChars == nullptr) return -2;
    std::string prompt(promptChars);
    env->ReleaseStringUTFChars(jPrompt, promptChars);

    jclass cbClass = env->GetObjectClass(callbackObj);
    jmethodID onTokenBytesMethod = env->GetMethodID(cbClass, "onTokenBytes", "([B)V");
    if (onTokenBytesMethod == nullptr) {
        LOGE("TokenCallback.onTokenBytes([B)V not found");
        return -3;
    }

    const llama_vocab * vocab = llama_model_get_vocab(g_model);

    const int nPromptEst = -llama_tokenize(vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
                                           nullptr, 0, true, true);
    if (nPromptEst <= 0) {
        LOGE("Tokenization failed");
        return -4;
    }

    std::vector<llama_token> tokens(static_cast<size_t>(nPromptEst));
    if (llama_tokenize(vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
                       tokens.data(), static_cast<int32_t>(tokens.size()), true, true) < 0) {
        LOGE("Tokenization buffer mismatch");
        return -5;
    }

    const uint32_t nCtx = llama_n_ctx(g_ctx);
    if (tokens.size() >= nCtx - 64) {
        size_t keep = nCtx > 256 ? nCtx - 256 : 128;
        tokens.erase(tokens.begin(), tokens.end() - static_cast<ptrdiff_t>(keep));
    }

    // Longest Common Prefix (LCP) KV cache reuse: preserve static system prefix + shared history
    size_t lcp = 0;
    const size_t maxLcp = std::min(g_kv_tokens.size(), tokens.size());
    while (lcp < maxLcp && g_kv_tokens[lcp] == tokens[lcp]) {
        lcp++;
    }
    // Always evaluate at least the final prompt token so logits exist at index -1
    if (lcp == tokens.size() && lcp > 0) {
        lcp = tokens.size() - 1;
    }

    llama_memory_t mem = llama_get_memory(g_ctx);
    if (lcp == 0) {
        llama_memory_clear(mem, true);
        g_kv_tokens.clear();
    } else if (lcp < g_kv_tokens.size()) {
        if (!llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(lcp), -1)) {
            // Hybrid/recurrent models that disallow partial eviction safely fall back to full clear
            llama_memory_clear(mem, true);
            g_kv_tokens.clear();
            lcp = 0;
        } else {
            g_kv_tokens.resize(lcp);
        }
    }
    g_last_kv_prefix_hits = static_cast<int>(lcp);
    LOGI("Prompt tokens=%zu, KV prefix hits=%zu, delta prefill=%zu",
         tokens.size(), lcp, tokens.size() - lcp);

    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    llama_sampler * sampler = llama_sampler_chain_init(sparams);
    llama_sampler_chain_add(sampler, llama_sampler_init_top_k(topK > 0 ? topK : 40));
    llama_sampler_chain_add(sampler, llama_sampler_init_top_p(topP > 0.0f ? topP : 0.9f, 1));
    llama_sampler_chain_add(sampler, llama_sampler_init_temp(temperature >= 0.0f ? temperature : 0.6f));
    llama_sampler_chain_add(sampler, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

    // Prefill only delta tokens in chunks of n_batch
    const int32_t nBatch = static_cast<int32_t>(llama_n_batch(g_ctx));
    for (size_t i = lcp; i < tokens.size(); i += static_cast<size_t>(nBatch)) {
        if (g_cancel.load()) {
            llama_sampler_free(sampler);
            return 0;
        }
        int32_t chunk = static_cast<int32_t>(std::min<size_t>(static_cast<size_t>(nBatch), tokens.size() - i));
        llama_batch batch = llama_batch_get_one(tokens.data() + i, chunk);
        if (llama_decode(g_ctx, batch) != 0) {
            LOGE("llama_decode failed during prefill at offset %zu", i);
            llama_memory_clear(mem, true);
            g_kv_tokens.clear();
            llama_sampler_free(sampler);
            return -6;
        }
        g_kv_tokens.insert(g_kv_tokens.end(), tokens.begin() + static_cast<ptrdiff_t>(i),
                           tokens.begin() + static_cast<ptrdiff_t>(i + chunk));
    }

    int generated = 0;
    std::string utf8Buf;
    char pieceBuf[256];

    while (generated < maxTokens && !g_cancel.load()) {
        if (g_kv_tokens.size() >= nCtx - 4) {
            break;
        }
        llama_token nextToken = llama_sampler_sample(sampler, g_ctx, -1);
        if (llama_vocab_is_eog(vocab, nextToken)) {
            break;
        }

        int32_t n = llama_token_to_piece(vocab, nextToken, pieceBuf, sizeof(pieceBuf), 0, true);
        if (n > 0) {
            utf8Buf.append(pieceBuf, static_cast<size_t>(n));
            size_t readyLen = complete_utf8_prefix_len(utf8Buf);
            if (readyLen > 0) {
                emit_utf8_bytes(env, callbackObj, onTokenBytesMethod, utf8Buf.data(), readyLen);
                utf8Buf.erase(0, readyLen);
            }
        }

        llama_batch nextBatch = llama_batch_get_one(&nextToken, 1);
        if (llama_decode(g_ctx, nextBatch) != 0) {
            LOGE("llama_decode failed at token %d", generated);
            break;
        }
        g_kv_tokens.push_back(nextToken);
        generated++;
    }

    if (!utf8Buf.empty()) {
        emit_utf8_bytes(env, callbackObj, onTokenBytesMethod, utf8Buf.data(), utf8Buf.size());
    }

    llama_sampler_free(sampler);
    return generated;
}

} // extern "C"
