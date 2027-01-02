#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <atomic>
#include <climits>
#include <cmath>
#include <cstdio>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <unordered_set>
#include <vector>
#include <fstream>
#include <sched.h>
#include <sys/resource.h>
#include <unistd.h>
#include <stdlib.h>

#include "llama.h"
#if defined(__has_include)
#  if __has_include("ggml-backend.h")
#    include "ggml-backend.h"
#    define BLUEOCEAN_HAS_GGML_BACKEND 1
#  endif
#endif
#if defined(__has_include)
#  if __has_include("ggml-cpu.h")
#    include "ggml-cpu.h"
#    define BLUEOCEAN_HAS_GGML_THREADPOOL 1
#  endif
#endif

#define LOG_TAG "BlueOceanJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {
constexpr jint CAP_FLASH_ATTN         = 1 << 1;
constexpr jint CAP_KV_Q8_0            = 1 << 2;
constexpr jint CAP_GBNF_GRAMMAR       = 1 << 3;
constexpr jint CAP_LORA_ADAPTERS      = 1 << 4;
constexpr jint CAP_EMBEDDINGS         = 1 << 5;
constexpr jint CAP_REPEAT_PENALTY     = 1 << 6;
constexpr jint CAP_BIG_CORE_AFFINITY  = 1 << 7;
constexpr jint CAP_OPENCL_GPU         = 1 << 10;
constexpr jint CAP_HEXAGON_NPU        = 1 << 11;

std::mutex g_mutex;
llama_model * g_model = nullptr;
llama_context * g_ctx = nullptr;
#ifdef BLUEOCEAN_HAS_GGML_THREADPOOL
ggml_threadpool * g_threadpool_decode = nullptr;
ggml_threadpool * g_threadpool_batch = nullptr;
#endif
std::vector<llama_token> g_kv_tokens;
std::unordered_set<llama_adapter_lora *> g_loaded_loras;
std::atomic<uint64_t> g_active_gen_id{0};
std::atomic<uint64_t> g_cancel_gen_id{0};
bool g_backend_initialized = false;
std::atomic<int> g_last_kv_prefix_hits{0};
std::atomic<int> g_active_gpu_layers{0};

struct SamplerGuard {
    llama_sampler * ptr = nullptr;
    ~SamplerGuard() {
        if (ptr != nullptr) {
            llama_sampler_free(ptr);
        }
    }
};

struct BatchGuard {
    llama_batch batch{};
    bool active = false;
    explicit BatchGuard(int32_t nTokens) : batch(llama_batch_init(nTokens, 0, 1)), active(true) {}
    ~BatchGuard() {
        if (active) {
            llama_batch_free(batch);
        }
    }
};

// Zero-RAM prompt-lookup / n-gram speculative drafter: scans recent KV history for the trailing
// 3-token n-gram and drafts up to maxDraft non-EOG continuation tokens in < 5 microseconds.
int find_ngram_draft(const std::vector<llama_token> & history,
                     llama_token lastToken,
                     const llama_vocab * vocab,
                     llama_token * outDraft,
                     int maxDraft) {
    const size_t n = history.size();
    if (n < 8 || maxDraft <= 0) return 0;
    const llama_token t0 = history[n - 2];
    const llama_token t1 = history[n - 1];
    const llama_token t2 = lastToken;
    const size_t scanStart = (n > 1024) ? (n - 1024) : 0;
    for (size_t i = n - 3; i > scanStart; --i) {
        if (history[i - 1] == t0 && history[i] == t1 && history[i + 1] == t2) {
            int count = 0;
            for (int k = 0; k < maxDraft && (i + 2 + static_cast<size_t>(k)) < n; ++k) {
                const llama_token cand = history[i + 2 + static_cast<size_t>(k)];
                if (llama_vocab_is_eog(vocab, cand)) break;
                outDraft[count++] = cand;
            }
            if (count > 0) return count;
        }
    }
    return 0;
}

void free_locked() {
    g_kv_tokens.clear();
    g_last_kv_prefix_hits.store(0, std::memory_order_release);
    g_active_gpu_layers.store(0, std::memory_order_release);
    if (g_ctx != nullptr) {
        llama_set_adapters_lora(g_ctx, nullptr, 0, nullptr);
#ifdef BLUEOCEAN_HAS_GGML_THREADPOOL
        llama_detach_threadpool(g_ctx);
#endif
        llama_free(g_ctx);
        g_ctx = nullptr;
    }
#ifdef BLUEOCEAN_HAS_GGML_THREADPOOL
    if (g_threadpool_decode != nullptr) {
        ggml_threadpool_free(g_threadpool_decode);
        g_threadpool_decode = nullptr;
    }
    if (g_threadpool_batch != nullptr) {
        ggml_threadpool_free(g_threadpool_batch);
        g_threadpool_batch = nullptr;
    }
#endif
    for (llama_adapter_lora * adapter : g_loaded_loras) {
        if (adapter != nullptr) {
            llama_adapter_lora_free(adapter);
        }
    }
    g_loaded_loras.clear();
    if (g_model != nullptr) {
        llama_model_free(g_model);
        g_model = nullptr;
    }
}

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

bool emit_utf8_bytes(JNIEnv * env, jobject callbackObj, jmethodID onTokenBytesMethod,
                     const char * data, size_t len) {
    if (len == 0) return true;
    jbyteArray arr = env->NewByteArray(static_cast<jsize>(len));
    if (arr == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return false;
    }
    env->SetByteArrayRegion(arr, 0, static_cast<jsize>(len),
                            reinterpret_cast<const jbyte *>(data));
    env->CallVoidMethod(callbackObj, onTokenBytesMethod, arr);
    env->DeleteLocalRef(arr);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        return false;
    }
    return true;
}

bool is_cancelled(uint64_t myGenId) {
    return g_cancel_gen_id.load(std::memory_order_acquire) >= myGenId;
}

// Pin inference thread to Snapdragon Prime + Performance big cores (never LITTLE efficiency cores)
// by scanning /sys/devices/system/cpu/cpu*/cpufreq/cpuinfo_max_freq.
struct CoreTopology {
    std::vector<int> rankedCpus;
    int nonLittleCount = 4;
    int totalCount = 8;
};

CoreTopology detect_core_topology() {
    static const CoreTopology cached = []() {
        struct CoreFreq { int cpu; long freq; };
        std::vector<CoreFreq> cores;
        long ncpus = sysconf(_SC_NPROCESSORS_CONF);
        if (ncpus <= 0 || ncpus > 64) ncpus = 8;
        long maxFreq = 0;
        for (int i = 0; i < static_cast<int>(ncpus); ++i) {
            std::string onlinePath = "/sys/devices/system/cpu/cpu" + std::to_string(i) + "/online";
            std::ifstream of(onlinePath);
            if (of.is_open()) {
                int isOnline = 1;
                of >> isOnline;
                if (isOnline == 0) continue;
            }
            std::string path = "/sys/devices/system/cpu/cpu" + std::to_string(i) + "/cpufreq/cpuinfo_max_freq";
            std::ifstream f(path);
            long freq = 0;
            if (f.is_open()) {
                f >> freq;
            }
            if (freq > maxFreq) maxFreq = freq;
            cores.push_back({i, freq});
        }
        if (cores.empty()) {
            for (int i = 0; i < static_cast<int>(ncpus); ++i) {
                cores.push_back({i, 0});
            }
        }
        std::sort(cores.begin(), cores.end(), [](const CoreFreq & a, const CoreFreq & b) {
            if (a.freq != b.freq) return a.freq > b.freq;
            return a.cpu > b.cpu;
        });
        CoreTopology topo;
        topo.totalCount = static_cast<int>(cores.size());
        int nonLittle = 0;
        for (const auto & c : cores) {
            topo.rankedCpus.push_back(c.cpu);
            // Exclude LITTLE cores (~2.27 GHz = 68.8% of 3.30 GHz on 8 Gen 3) while keeping 8 Elite Perf cores (~81%)
            if (maxFreq <= 0 || c.freq >= (maxFreq * 72) / 100) {
                nonLittle++;
            }
        }
        topo.nonLittleCount = std::max(2, std::min(nonLittle, topo.totalCount));
        return topo;
    }();
    return cached;
}

void pin_to_performance_cores(int desiredThreads) {
    const CoreTopology topo = detect_core_topology();
    int keep = std::max(2, std::min(desiredThreads, static_cast<int>(topo.rankedCpus.size())));
    cpu_set_t mask;
    CPU_ZERO(&mask);
    for (int i = 0; i < keep; ++i) {
        CPU_SET(topo.rankedCpus[i], &mask);
    }
    sched_setaffinity(0, sizeof(mask), &mask);
    setpriority(PRIO_PROCESS, static_cast<id_t>(gettid()), -8);
}


bool has_runtime_gpu_device() {
#if defined(BLUEOCEAN_HAS_GGML_BACKEND)
    const size_t n = ggml_backend_dev_count();
    for (size_t i = 0; i < n; ++i) {
        ggml_backend_dev_t dev = ggml_backend_dev_get(i);
        if (dev != nullptr) {
            const enum ggml_backend_dev_type t = ggml_backend_dev_type(dev);
            if (t == GGML_BACKEND_DEVICE_TYPE_GPU || t == GGML_BACKEND_DEVICE_TYPE_IGPU || t == GGML_BACKEND_DEVICE_TYPE_ACCEL) {
                LOGI("Runtime accelerator detected: %s (%s)", ggml_backend_dev_name(dev), ggml_backend_dev_description(dev));
                return true;
            }
        }
    }
    return false;
#else
    return llama_supports_gpu_offload();
#endif
}

bool load_model_internal(const std::string & modelPath,
                         int nCtx,
                         int nThreads,
                         int nBatch,
                         bool useMmap,
                         int nGpuLayers,
                         bool flashAttn,
                         int kvCacheType) {
    if (!g_backend_initialized) {
        llama_backend_init();
        g_backend_initialized = true;
    }

    free_locked();

    llama_model_params mparams = llama_model_default_params();
    // Never use mlock on non-root Android (Samsung One UI lmkd hazard)
    mparams.load_mode = useMmap ? LLAMA_LOAD_MODE_MMAP : LLAMA_LOAD_MODE_NONE;
#if defined(GGML_USE_OPENCL) || defined(GGML_USE_HEXAGON)
    const bool runtimeGpuAvailable = has_runtime_gpu_device();
    mparams.n_gpu_layers = (runtimeGpuAvailable && nGpuLayers > 0) ? nGpuLayers : 0;
    if (!runtimeGpuAvailable && nGpuLayers > 0) {
        LOGI("No runtime OpenCL GPU device found; running on full-speed ARM64 CPU");
    }
#else
    (void)nGpuLayers;
    mparams.n_gpu_layers = 0;
#endif

    LOGI("Loading GGUF model: %s (mmap=%d, n_ctx=%d, threads=%d, gpu_layers=%d, fa=%d, kv=%d)",
         modelPath.c_str(), useMmap ? 1 : 0, nCtx, nThreads, mparams.n_gpu_layers,
         flashAttn ? 1 : 0, kvCacheType);

    g_model = llama_model_load_from_file(modelPath.c_str(), mparams);
    if (g_model == nullptr && mparams.n_gpu_layers > 0 && mparams.load_mode == LLAMA_LOAD_MODE_MMAP) {
        LOGI("OpenCL GPU offload + mmap failed; retrying without mmap");
        mparams.load_mode = LLAMA_LOAD_MODE_NONE;
        g_model = llama_model_load_from_file(modelPath.c_str(), mparams);
    }
    if (g_model == nullptr && mparams.n_gpu_layers > 0) {
        LOGI("OpenCL GPU offload load failed; falling back to ARM64 CPU");
        mparams.n_gpu_layers = 0;
        mparams.load_mode = useMmap ? LLAMA_LOAD_MODE_MMAP : LLAMA_LOAD_MODE_NONE;
        g_model = llama_model_load_from_file(modelPath.c_str(), mparams);
    }
    if (g_model == nullptr && mparams.load_mode == LLAMA_LOAD_MODE_MMAP) {
        LOGI("CPU mmap load failed; retrying without mmap");
        mparams.load_mode = LLAMA_LOAD_MODE_NONE;
        g_model = llama_model_load_from_file(modelPath.c_str(), mparams);
    }
    if (g_model == nullptr) {
        LOGE("Failed to load model: %s", modelPath.c_str());
        return false;
    }

    const CoreTopology topo = detect_core_topology();
    const int maxDecode = std::max(2, topo.nonLittleCount);
    const int decodeThreads = std::max(2, std::min(nThreads > 0 ? nThreads : 6, maxDecode));
    const int batchThreads = std::max(decodeThreads, topo.nonLittleCount);

    auto configure_cparams = [&](bool gpuOffloadActive, int activeKvType) {
        llama_context_params cp = llama_context_default_params();
        cp.n_ctx = static_cast<uint32_t>(nCtx > 512 ? nCtx : 2048);
        cp.n_batch = static_cast<uint32_t>(nBatch > 64 ? nBatch : 512);
        cp.n_ubatch = gpuOffloadActive ? std::min<uint32_t>(cp.n_batch, 512u) : std::min<uint32_t>(cp.n_batch, 256u);
        cp.n_threads = decodeThreads;
        cp.n_threads_batch = batchThreads;
        cp.offload_kqv = gpuOffloadActive;
        cp.op_offload = gpuOffloadActive;
        // Keep full SWA history inside context cap so llama_memory_seq_rm never silently wipes Gemma-4 KV prefix cache.
        cp.swa_full = true;
        if (gpuOffloadActive) {
            // Upstream llama.cpp OPENCL.md: disable FlashAttn for Gemma 4 on Adreno OpenCL
            // and cap context to 4096 so non-FA attention scratch + F16 KV never exceeds Adreno alloc limits.
            cp.n_ctx = std::min<uint32_t>(cp.n_ctx, 4096u);
            cp.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_DISABLED;
            cp.type_k = GGML_TYPE_F16;
            cp.type_v = GGML_TYPE_F16;
        } else {
            bool enableFa = flashAttn || activeKvType > 0;
            cp.flash_attn_type = enableFa ? LLAMA_FLASH_ATTN_TYPE_ENABLED : LLAMA_FLASH_ATTN_TYPE_AUTO;
            if (activeKvType == 1) {
                cp.type_k = GGML_TYPE_Q8_0;
                cp.type_v = GGML_TYPE_Q8_0;
            } else if (activeKvType == 2) {
                cp.type_k = GGML_TYPE_Q4_0;
                cp.type_v = GGML_TYPE_Q4_0;
            }
        }
        return cp;
    };

    bool gpuOffloadActive = (mparams.n_gpu_layers > 0);
    llama_context_params cparams = configure_cparams(gpuOffloadActive, kvCacheType);
    pin_to_performance_cores(cparams.n_threads);

    g_ctx = llama_init_from_model(g_model, cparams);
    if (g_ctx == nullptr && gpuOffloadActive) {
        LOGE("OpenCL context creation failed (allocation/driver limit); falling back to ARM64 CPU");
        llama_model_free(g_model);
        g_model = nullptr;
        mparams.n_gpu_layers = 0;
        mparams.load_mode = useMmap ? LLAMA_LOAD_MODE_MMAP : LLAMA_LOAD_MODE_NONE;
        g_model = llama_model_load_from_file(modelPath.c_str(), mparams);
        if (g_model == nullptr) {
            return false;
        }
        gpuOffloadActive = false;
        cparams = configure_cparams(false, kvCacheType);
        g_ctx = llama_init_from_model(g_model, cparams);
    }
    if (g_ctx == nullptr && kvCacheType > 0) {
        LOGI("Quantized KV context failed; retrying with F16 KV cache");
        cparams = configure_cparams(gpuOffloadActive, 0);
        g_ctx = llama_init_from_model(g_model, cparams);
    }
    if (g_ctx == nullptr) {
        LOGE("Failed to create llama_context");
        free_locked();
        return false;
    }

#ifdef BLUEOCEAN_HAS_GGML_THREADPOOL
    ggml_threadpool_params tppDecode = ggml_threadpool_params_default(decodeThreads);
    std::memset(tppDecode.cpumask, 0, sizeof(tppDecode.cpumask));
    for (int i = 0; i < decodeThreads && i < static_cast<int>(topo.rankedCpus.size()); ++i) {
        int cpu = topo.rankedCpus[i];
        if (cpu >= 0 && cpu < GGML_MAX_N_THREADS) tppDecode.cpumask[cpu] = true;
    }
    // Pin decode workers tightly with aggressive polling to eliminate Snapdragon 8 Elite Oryon cross-cluster stalls.
    tppDecode.strict_cpu = true;
    tppDecode.poll = 100;
    tppDecode.prio = GGML_SCHED_PRIO_NORMAL;
    g_threadpool_decode = ggml_threadpool_new(&tppDecode);

    ggml_threadpool_params tppBatch = ggml_threadpool_params_default(batchThreads);
    std::memset(tppBatch.cpumask, 0, sizeof(tppBatch.cpumask));
    for (int i = 0; i < batchThreads && i < static_cast<int>(topo.rankedCpus.size()); ++i) {
        int cpu = topo.rankedCpus[i];
        if (cpu >= 0 && cpu < GGML_MAX_N_THREADS) tppBatch.cpumask[cpu] = true;
    }
    tppBatch.strict_cpu = false;
    tppBatch.poll = 50;
    tppBatch.prio = GGML_SCHED_PRIO_NORMAL;
    g_threadpool_batch = ggml_threadpool_new(&tppBatch);

    if (g_threadpool_decode != nullptr && g_threadpool_batch != nullptr) {
        llama_attach_threadpool(g_ctx, g_threadpool_decode, g_threadpool_batch);
    } else {
        if (g_threadpool_decode) {
            ggml_threadpool_free(g_threadpool_decode);
            g_threadpool_decode = nullptr;
        }
        if (g_threadpool_batch) {
            ggml_threadpool_free(g_threadpool_batch);
            g_threadpool_batch = nullptr;
        }
    }
#endif

    g_active_gpu_layers.store(mparams.n_gpu_layers, std::memory_order_release);
    LOGI("Model loaded cleanly (gpu_layers=%d, decode_threads=%d, batch_threads=%d, n_ubatch=%u)",
         mparams.n_gpu_layers, decodeThreads, batchThreads, cparams.n_ubatch);
    return true;
}

int generate_stream_internal(JNIEnv * env,
                             const std::string & prompt,
                             int maxTokens,
                             float temperature,
                             float topP,
                             int topK,
                             float repeatPenalty,
                             int repeatLastN,
                             const std::string & grammarStr,
                             const std::string & grammarRoot,
                             jobject callbackObj,
                             int & outKvHits) {
    outKvHits = 0;
    if (g_model == nullptr || g_ctx == nullptr) {
        LOGE("generateStream called with no loaded model");
        return -1;
    }
    if (callbackObj == nullptr) {
        LOGE("generateStream called with null callback");
        return -2;
    }

    pin_to_performance_cores(static_cast<int>(llama_n_threads(g_ctx)));
    const uint64_t myGenId = g_active_gen_id.fetch_add(1, std::memory_order_acq_rel) + 1;

    jclass cbClass = env->GetObjectClass(callbackObj);
    if (cbClass == nullptr) return -3;
    jmethodID onTokenBytesMethod = env->GetMethodID(cbClass, "onTokenBytes", "([B)V");
    env->DeleteLocalRef(cbClass);
    if (onTokenBytesMethod == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        LOGE("TokenCallback.onTokenBytes([B)V not found");
        return -3;
    }

    const llama_vocab * vocab = llama_model_get_vocab(g_model);
    const bool addBos = llama_vocab_get_add_bos(vocab);
    const int nPromptRaw = llama_tokenize(vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
                                          nullptr, 0, addBos, true);
    if (nPromptRaw >= 0 || nPromptRaw == INT32_MIN) {
        LOGE("Tokenization length probe failed: %d", nPromptRaw);
        return -4;
    }
    const int nPromptEst = -nPromptRaw;

    std::vector<llama_token> tokens(static_cast<size_t>(nPromptEst));
    const int nTok = llama_tokenize(vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
                                    tokens.data(), static_cast<int32_t>(tokens.size()), addBos, true);
    if (nTok < 0) {
        LOGE("Tokenization buffer mismatch");
        return -5;
    }
    tokens.resize(static_cast<size_t>(nTok));
    if (tokens.empty()) {
        LOGE("Prompt tokenized to 0 tokens");
        return -4;
    }

    const uint32_t nCtx = llama_n_ctx(g_ctx);
    const size_t decodeReserve = std::min<size_t>(
        static_cast<size_t>(std::max(maxTokens, 64)),
        static_cast<size_t>(std::max<uint32_t>(64, nCtx / 4))
    );
    const size_t maxPromptTokens = nCtx > decodeReserve + 16 ? (nCtx - decodeReserve) : (nCtx / 2);

    // Preserve static system prefix while trimming oldest middle history turns on overflow
    if (tokens.size() > maxPromptTokens && maxPromptTokens > 128) {
        const size_t prefixKeep = std::min<size_t>(maxPromptTokens / 2, 1600);
        const size_t tailKeep = maxPromptTokens - prefixKeep;
        std::vector<llama_token> trimmed;
        trimmed.reserve(maxPromptTokens);
        trimmed.insert(trimmed.end(), tokens.begin(), tokens.begin() + static_cast<ptrdiff_t>(prefixKeep));
        trimmed.insert(trimmed.end(), tokens.end() - static_cast<ptrdiff_t>(tailKeep), tokens.end());
        tokens.swap(trimmed);
    }

    size_t lcp = 0;
    const size_t maxLcp = std::min(g_kv_tokens.size(), tokens.size());
    while (lcp < maxLcp && g_kv_tokens[lcp] == tokens[lcp]) {
        lcp++;
    }
    if (lcp == tokens.size() && lcp > 0) {
        lcp = tokens.size() - 1;
    }

    llama_memory_t mem = llama_get_memory(g_ctx);
    if (lcp == 0) {
        llama_memory_clear(mem, true);
        g_kv_tokens.clear();
    } else if (lcp < g_kv_tokens.size()) {
        if (!llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(lcp), -1)) {
            llama_memory_clear(mem, true);
            g_kv_tokens.clear();
            lcp = 0;
        } else {
            g_kv_tokens.resize(lcp);
        }
    }
    outKvHits = static_cast<int>(lcp);
    g_last_kv_prefix_hits.store(outKvHits, std::memory_order_release);
    LOGI("Prompt tokens=%zu, KV prefix hits=%zu, delta prefill=%zu",
         tokens.size(), lcp, tokens.size() - lcp);

    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    SamplerGuard samplerGuard{llama_sampler_chain_init(sparams)};
    llama_sampler * sampler = samplerGuard.ptr;
    if (sampler == nullptr) return -7;

    if (repeatPenalty > 1.001f && repeatLastN > 0) {
        llama_sampler_chain_add(
            sampler,
            llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), repeatLastN, repeatPenalty, 0.0f, 0.0f)
        );
    }
    if (!grammarStr.empty()) {
        const char * root = grammarRoot.empty() ? "root" : grammarRoot.c_str();
        llama_sampler * gSampler = llama_sampler_init_grammar(vocab, grammarStr.c_str(), root);
        if (gSampler != nullptr) {
            llama_sampler_chain_add(sampler, gSampler);
        } else {
            LOGE("Invalid GBNF grammar; falling back to unconstrained sampling");
        }
    }
    if (temperature <= 0.0f) {
        llama_sampler_chain_add(sampler, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(sampler, llama_sampler_init_top_k(topK > 0 ? topK : 40));
        llama_sampler_chain_add(sampler, llama_sampler_init_top_p(topP > 0.0f ? topP : 0.9f, 1));
        llama_sampler_chain_add(sampler, llama_sampler_init_temp(temperature));
        llama_sampler_chain_add(sampler, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));
    }

    const int32_t nBatch = std::max<int32_t>(1, static_cast<int32_t>(llama_n_batch(g_ctx)));
    for (size_t i = lcp; i < tokens.size(); i += static_cast<size_t>(nBatch)) {
        if (is_cancelled(myGenId)) {
            return 0;
        }
        int32_t chunk = static_cast<int32_t>(std::min<size_t>(static_cast<size_t>(nBatch), tokens.size() - i));
        llama_batch batch = llama_batch_get_one(tokens.data() + i, chunk);
        const int rc = llama_decode(g_ctx, batch);
        if (rc != 0) {
            LOGE("llama_decode failed during prefill at offset %zu (rc=%d)", i, rc);
            llama_memory_clear(mem, true);
            g_kv_tokens.clear();
            return rc > 0 ? -8 : -6;
        }
        g_kv_tokens.insert(g_kv_tokens.end(), tokens.begin() + static_cast<ptrdiff_t>(i),
                           tokens.begin() + static_cast<ptrdiff_t>(i + chunk));
    }

    int generated = 0;
    std::string utf8Buf;
    std::vector<char> pieceBuf(256);
    static const char * kStopSeqs[] = {
        "<turn|>", "<|im_end|>", "<|eot_id|>", "<end_of_turn>",
        "<|end_of_text|>", "<|endoftext|>", "<|turn>user", "<start_of_turn>user",
        "<|tool_response>", "<tool_response>"
    };
    static const char * kInclusiveStopSeqs[] = {
        "<tool_call|>", "</tool_call>", "<|tool_call_end|>"
    };

    auto find_earliest_stop = [&](const std::string & buf, size_t & outPos, size_t & outEmitEnd) -> bool {
        outPos = std::string::npos;
        outEmitEnd = std::string::npos;
        for (const char * seq : kStopSeqs) {
            size_t pos = buf.find(seq);
            if (pos != std::string::npos && (outPos == std::string::npos || pos < outPos)) {
                outPos = pos;
                outEmitEnd = pos;
            }
        }
        for (const char * seq : kInclusiveStopSeqs) {
            size_t pos = buf.find(seq);
            if (pos != std::string::npos && (outPos == std::string::npos || pos < outPos)) {
                outPos = pos;
                outEmitEnd = pos + std::strlen(seq);
            }
        }
        return outPos != std::string::npos;
    };

    auto longest_stop_prefix_suffix = [&](const std::string & buf) -> size_t {
        size_t best = 0;
        auto checkList = [&](const char * const * list, size_t count) {
            for (size_t idx = 0; idx < count; ++idx) {
                const char * seq = list[idx];
                const size_t slen = std::strlen(seq);
                const size_t maxCheck = std::min(slen - 1, buf.size());
                for (size_t k = maxCheck; k > best; --k) {
                    if (buf.compare(buf.size() - k, k, seq, k) == 0) {
                        best = k;
                        break;
                    }
                }
            }
        };
        checkList(kStopSeqs, sizeof(kStopSeqs) / sizeof(kStopSeqs[0]));
        checkList(kInclusiveStopSeqs, sizeof(kInclusiveStopSeqs) / sizeof(kInclusiveStopSeqs[0]));
        return best;
    };

    bool hitStringStop = false;
    bool callbackError = false;
    auto emit_token_piece = [&](llama_token tok) -> bool {
        int32_t n = llama_token_to_piece(vocab, tok, pieceBuf.data(),
                                         static_cast<int32_t>(pieceBuf.size()), 0, true);
        if (n < 0) {
            pieceBuf.resize(static_cast<size_t>(-n));
            n = llama_token_to_piece(vocab, tok, pieceBuf.data(),
                                     static_cast<int32_t>(pieceBuf.size()), 0, true);
        }
        if (n <= 0) return true;
        utf8Buf.append(pieceBuf.data(), static_cast<size_t>(n));
        size_t stopPos = std::string::npos;
        size_t emitEnd = std::string::npos;
        if (find_earliest_stop(utf8Buf, stopPos, emitEnd)) {
            if (emitEnd > 0) {
                size_t readyLen = complete_utf8_prefix_len(utf8Buf.substr(0, emitEnd));
                if (readyLen > 0) {
                    emit_utf8_bytes(env, callbackObj, onTokenBytesMethod, utf8Buf.data(), readyLen);
                }
            }
            utf8Buf.clear();
            hitStringStop = true;
            return false;
        }
        const size_t holdback = longest_stop_prefix_suffix(utf8Buf);
        const size_t avail = utf8Buf.size() > holdback ? (utf8Buf.size() - holdback) : 0;
        size_t readyLen = avail > 0 ? complete_utf8_prefix_len(utf8Buf.substr(0, avail)) : 0;
        if (readyLen > 0) {
            if (!emit_utf8_bytes(env, callbackObj, onTokenBytesMethod, utf8Buf.data(), readyLen)) {
                g_cancel_gen_id.store(myGenId, std::memory_order_release);
                callbackError = true;
                return false;
            }
            utf8Buf.erase(0, readyLen);
        }
        return true;
    };

    const bool allowSpeculative = grammarStr.empty();
    constexpr int kMaxDraft = 4;
    BatchGuard specBatchGuard(kMaxDraft + 1);
    bool hasPendingToken = false;
    llama_token pendingToken = 0;

    while (generated < maxTokens && !is_cancelled(myGenId)) {
        if (g_kv_tokens.size() >= nCtx - 4) {
            break;
        }
        llama_token nextToken = hasPendingToken ? pendingToken : llama_sampler_sample(sampler, g_ctx, -1);
        hasPendingToken = false;
        if (llama_vocab_is_eog(vocab, nextToken)) {
            break;
        }
        if (!emit_token_piece(nextToken)) {
            if (callbackError) return -9;
            break;
        }

        // Lossless zero-RAM prompt-lookup / n-gram speculative verification
        llama_token draftTokens[kMaxDraft];
        int nDraft = 0;
        const int maxDraftAllowed = std::min(kMaxDraft, maxTokens - generated - 1);
        if (allowSpeculative && maxDraftAllowed > 0 && (g_kv_tokens.size() + kMaxDraft + 2 < nCtx)) {
            nDraft = find_ngram_draft(g_kv_tokens, nextToken, vocab, draftTokens, maxDraftAllowed);
        }

        if (nDraft > 0) {
            const llama_pos basePos = static_cast<llama_pos>(g_kv_tokens.size());
            llama_batch & sb = specBatchGuard.batch;
            sb.n_tokens = nDraft + 1;
            sb.token[0] = nextToken;
            sb.pos[0] = basePos;
            sb.n_seq_id[0] = 1;
            sb.seq_id[0][0] = 0;
            sb.logits[0] = 1;
            for (int k = 0; k < nDraft; ++k) {
                sb.token[k + 1] = draftTokens[k];
                sb.pos[k + 1] = basePos + 1 + k;
                sb.n_seq_id[k + 1] = 1;
                sb.seq_id[k + 1][0] = 0;
                sb.logits[k + 1] = 1;
            }
            const int rc = llama_decode(g_ctx, sb);
            if (rc != 0) {
                LOGE("Speculative llama_decode failed at token %d (rc=%d)", generated, rc);
                llama_memory_clear(mem, true);
                g_kv_tokens.clear();
                if (generated == 0) return -6;
                break;
            }
            g_kv_tokens.push_back(nextToken);
            generated++;

            int accepted = 0;
            bool stopNow = false;
            auto rollbackDraftKv = [&]() {
                if (!llama_memory_seq_rm(mem, 0, basePos + 1 + accepted, -1)) {
                    llama_memory_clear(mem, true);
                    g_kv_tokens.clear();
                    return false;
                }
                return true;
            };

            for (int k = 0; k < nDraft; ++k) {
                if (generated >= maxTokens || is_cancelled(myGenId)) {
                    rollbackDraftKv();
                    stopNow = true;
                    break;
                }
                llama_token verified = llama_sampler_sample(sampler, g_ctx, k);
                if (verified == draftTokens[k]) {
                    accepted++;
                    g_kv_tokens.push_back(verified);
                    generated++;
                    if (!emit_token_piece(verified)) {
                        rollbackDraftKv();
                        if (callbackError) return -9;
                        stopNow = true;
                        break;
                    }
                } else {
                    // Roll back unaccepted draft KV entries and carry the exact sampled correction token
                    if (!rollbackDraftKv()) {
                        stopNow = true;
                    } else {
                        pendingToken = verified;
                        hasPendingToken = true;
                    }
                    break;
                }
            }
            if (stopNow) break;
            if (!hasPendingToken && accepted == nDraft) {
                // All K drafts accepted: sample bonus token from logits[nDraft]
                pendingToken = llama_sampler_sample(sampler, g_ctx, nDraft);
                hasPendingToken = true;
            }
        } else {
            llama_batch nextBatch = llama_batch_get_one(&nextToken, 1);
            const int rc = llama_decode(g_ctx, nextBatch);
            if (rc != 0) {
                LOGE("llama_decode failed at token %d (rc=%d)", generated, rc);
                llama_memory_clear(mem, true);
                g_kv_tokens.clear();
                if (generated == 0) return -6;
                break;
            }
            g_kv_tokens.push_back(nextToken);
            generated++;
        }
    }

    if (!hitStringStop && !utf8Buf.empty()) {
        size_t stopPos = std::string::npos;
        size_t emitEnd = std::string::npos;
        size_t emitCap = find_earliest_stop(utf8Buf, stopPos, emitEnd) ? emitEnd : utf8Buf.size();
        size_t safeLen = emitCap > 0 ? complete_utf8_prefix_len(utf8Buf.substr(0, emitCap)) : 0;
        if (safeLen > 0) {
            emit_utf8_bytes(env, callbackObj, onTokenBytesMethod, utf8Buf.data(), safeLen);
        }
    }

    return generated;
}

int warmup_prefix_internal(const std::string & prompt) {
    if (g_model == nullptr || g_ctx == nullptr || prompt.empty()) return 0;
    const uint64_t myGenId = g_active_gen_id.fetch_add(1, std::memory_order_acq_rel) + 1;
    const llama_vocab * vocab = llama_model_get_vocab(g_model);
    const bool addBos = llama_vocab_get_add_bos(vocab);
    const int nPromptRaw = llama_tokenize(vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
                                          nullptr, 0, addBos, true);
    if (nPromptRaw >= 0 || nPromptRaw == INT32_MIN) return 0;
    std::vector<llama_token> tokens(static_cast<size_t>(-nPromptRaw));
    const int nTok = llama_tokenize(vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
                                    tokens.data(), static_cast<int32_t>(tokens.size()), addBos, true);
    if (nTok <= 0) return 0;
    tokens.resize(static_cast<size_t>(nTok));

    const uint32_t nCtx = llama_n_ctx(g_ctx);
    if (tokens.size() >= nCtx - 64) {
        tokens.resize(nCtx > 128 ? (nCtx - 128) : nCtx / 2);
    }

    size_t lcp = 0;
    const size_t maxLcp = std::min(g_kv_tokens.size(), tokens.size());
    while (lcp < maxLcp && g_kv_tokens[lcp] == tokens[lcp]) lcp++;
    if (lcp == tokens.size()) {
        return static_cast<int>(tokens.size());
    }

    llama_memory_t mem = llama_get_memory(g_ctx);
    if (lcp == 0) {
        llama_memory_clear(mem, true);
        g_kv_tokens.clear();
    } else if (lcp < g_kv_tokens.size()) {
        if (!llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(lcp), -1)) {
            llama_memory_clear(mem, true);
            g_kv_tokens.clear();
            lcp = 0;
        } else {
            g_kv_tokens.resize(lcp);
        }
    }

    const int32_t nBatch = std::min<int32_t>(static_cast<int32_t>(llama_n_batch(g_ctx)), 128);
    for (size_t i = lcp; i < tokens.size(); i += static_cast<size_t>(nBatch)) {
        if (is_cancelled(myGenId)) return static_cast<int>(g_kv_tokens.size());
        int32_t chunk = static_cast<int32_t>(std::min<size_t>(static_cast<size_t>(nBatch), tokens.size() - i));
        llama_batch batch = llama_batch_get_one(tokens.data() + i, chunk);
        if (llama_decode(g_ctx, batch) != 0) {
            llama_memory_clear(mem, true);
            g_kv_tokens.clear();
            return -1;
        }
        g_kv_tokens.insert(g_kv_tokens.end(), tokens.begin() + static_cast<ptrdiff_t>(i),
                           tokens.begin() + static_cast<ptrdiff_t>(i + chunk));
    }
    LOGI("KV prefix warmed: %zu tokens cached", g_kv_tokens.size());
    return static_cast<int>(g_kv_tokens.size());
}
} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeSetCacheDir(JNIEnv * env, jobject, jstring jCacheDir) {
    if (jCacheDir == nullptr) return;
    const char * dirChars = env->GetStringUTFChars(jCacheDir, nullptr);
    if (dirChars == nullptr) return;
    if (dirChars[0] != '\0') {
        std::lock_guard<std::mutex> lock(g_mutex);
        setenv("GGML_OPENCL_KERNEL_CACHE_DIR", dirChars, 1);
        setenv("XDG_CACHE_HOME", dirChars, 0);
        LOGI("Configured OpenCL kernel cache dir: %s", dirChars);
    }
    env->ReleaseStringUTFChars(jCacheDir, dirChars);
}

JNIEXPORT void JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeInitBackend(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_backend_initialized) {
#if defined(GGML_USE_OPENCL)
        setenv("GGML_OPENCL_PIN_DRIVER_CORES", "1", 1);
        setenv("GGML_OPENCL_ADRENO_USE_LARGE_BUFFER", "1", 1);
        setenv("GGML_OPENCL_ADRENO_XMEM_GEMM", "1", 0);
        setenv("GGML_OPENCL_FA_GMEM", "1", 0);
#endif
        llama_backend_init();
        g_backend_initialized = true;
        const char * info = llama_print_system_info();
        LOGI("llama.cpp backend initialized: %s", info ? info : "(unknown)");
    }
}

JNIEXPORT jint JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeGetCapabilities(JNIEnv *, jobject) {
    jint caps = CAP_FLASH_ATTN | CAP_KV_Q8_0 | CAP_GBNF_GRAMMAR |
                CAP_LORA_ADAPTERS | CAP_EMBEDDINGS | CAP_REPEAT_PENALTY | CAP_BIG_CORE_AFFINITY;
#if defined(GGML_USE_OPENCL)
    caps |= CAP_OPENCL_GPU;
#endif
#if defined(GGML_USE_HEXAGON)
    caps |= CAP_HEXAGON_NPU;
#endif
    return caps;
}

JNIEXPORT void JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeUpdateThreads(
        JNIEnv *, jobject, jint nThreads, jint nThreadsBatch) {
    // Non-blocking try_to_lock: never stall UI or thermal callbacks while generation holds g_mutex
    std::unique_lock<std::mutex> lock(g_mutex, std::try_to_lock);
    if (!lock.owns_lock() || g_ctx == nullptr) return;
    if (g_active_gpu_layers.load(std::memory_order_acquire) > 0) return;
    const int t = std::max(2, static_cast<int>(nThreads));
    const int tb = std::max(t, static_cast<int>(nThreadsBatch));
    llama_set_n_threads(g_ctx, t, tb);
    pin_to_performance_cores(t);
}

JNIEXPORT jint JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeGetActiveGpuLayers(JNIEnv *, jobject) {
    return g_active_gpu_layers.load(std::memory_order_acquire);
}

JNIEXPORT jint JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeGetContextSize(JNIEnv *, jobject) {
    std::unique_lock<std::mutex> lock(g_mutex, std::try_to_lock);
    if (!lock.owns_lock() || g_ctx == nullptr) return 0;
    return static_cast<jint>(llama_n_ctx(g_ctx));
}

JNIEXPORT jstring JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeGetSystemInfo(JNIEnv * env, jobject) {
    const char * info = llama_print_system_info();
    return env->NewStringUTF(info ? info : "ARM64 Native Runtime");
}

JNIEXPORT jint JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeGetLastKvPrefixHits(JNIEnv *, jobject) {
    return g_last_kv_prefix_hits.load(std::memory_order_acquire);
}

JNIEXPORT jboolean JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeLoadModel(
        JNIEnv * env, jobject,
        jstring jModelPath, jint nCtx, jint nThreads, jint nBatch, jboolean useMmap) {
    if (jModelPath == nullptr) return JNI_FALSE;
    const char * pathChars = env->GetStringUTFChars(jModelPath, nullptr);
    if (pathChars == nullptr) return JNI_FALSE;
    std::string modelPath(pathChars);
    env->ReleaseStringUTFChars(jModelPath, pathChars);

    std::lock_guard<std::mutex> lock(g_mutex);
    return load_model_internal(modelPath, nCtx, nThreads, nBatch,
                               useMmap == JNI_TRUE, 0, true, 1) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeLoadModelEx(
        JNIEnv * env, jobject,
        jstring jModelPath, jint nCtx, jint nThreads, jint nBatch, jboolean useMmap,
        jint nGpuLayers, jboolean flashAttn, jint kvCacheType) {
    if (jModelPath == nullptr) return JNI_FALSE;
    const char * pathChars = env->GetStringUTFChars(jModelPath, nullptr);
    if (pathChars == nullptr) return JNI_FALSE;
    std::string modelPath(pathChars);
    env->ReleaseStringUTFChars(jModelPath, pathChars);

    std::lock_guard<std::mutex> lock(g_mutex);
    return load_model_internal(modelPath, nCtx, nThreads, nBatch,
                               useMmap == JNI_TRUE, nGpuLayers,
                               flashAttn == JNI_TRUE, kvCacheType) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeUnloadModel(JNIEnv *, jobject) {
    g_cancel_gen_id.store(g_active_gen_id.load(std::memory_order_acquire), std::memory_order_release);
    std::lock_guard<std::mutex> lock(g_mutex);
    free_locked();
    LOGI("Model unloaded");
}

JNIEXPORT void JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeCancelGeneration(JNIEnv *, jobject) {
    g_cancel_gen_id.store(g_active_gen_id.load(std::memory_order_acquire), std::memory_order_release);
}

JNIEXPORT jint JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeGenerateStream(
        JNIEnv * env, jobject,
        jstring jPrompt, jint maxTokens, jfloat temperature, jfloat topP, jint topK,
        jobject callbackObj) {
    if (jPrompt == nullptr || callbackObj == nullptr) return -2;
    const char * promptChars = env->GetStringUTFChars(jPrompt, nullptr);
    if (promptChars == nullptr) return -2;
    std::string prompt(promptChars);
    env->ReleaseStringUTFChars(jPrompt, promptChars);

    std::lock_guard<std::mutex> lock(g_mutex);
    int kvHits = 0;
    return generate_stream_internal(env, prompt, maxTokens, temperature, topP, topK,
                                    1.08f, 64, "", "root", callbackObj, kvHits);
}

JNIEXPORT jint JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeGenerateStreamEx(
        JNIEnv * env, jobject,
        jstring jPrompt, jint maxTokens, jfloat temperature, jfloat topP, jint topK,
        jfloat repeatPenalty, jint repeatLastN,
        jstring jGrammarStr, jstring jGrammarRoot,
        jobject callbackObj) {
    if (jPrompt == nullptr || callbackObj == nullptr) return -2;
    const char * promptChars = env->GetStringUTFChars(jPrompt, nullptr);
    if (promptChars == nullptr) return -2;
    std::string prompt(promptChars);
    env->ReleaseStringUTFChars(jPrompt, promptChars);

    std::string grammarStr;
    if (jGrammarStr != nullptr) {
        const char * gChars = env->GetStringUTFChars(jGrammarStr, nullptr);
        if (gChars != nullptr) {
            grammarStr.assign(gChars);
            env->ReleaseStringUTFChars(jGrammarStr, gChars);
        }
    }
    std::string grammarRoot = "root";
    if (jGrammarRoot != nullptr) {
        const char * rChars = env->GetStringUTFChars(jGrammarRoot, nullptr);
        if (rChars != nullptr) {
            grammarRoot.assign(rChars);
            env->ReleaseStringUTFChars(jGrammarRoot, rChars);
        }
    }

    std::lock_guard<std::mutex> lock(g_mutex);
    int kvHits = 0;
    return generate_stream_internal(env, prompt, maxTokens, temperature, topP, topK,
                                    repeatPenalty, repeatLastN, grammarStr, grammarRoot,
                                    callbackObj, kvHits);
}

JNIEXPORT jlong JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeLoadLoraAdapter(
        JNIEnv * env, jobject, jstring jAdapterPath) {
    if (jAdapterPath == nullptr) return 0;
    const char * pathChars = env->GetStringUTFChars(jAdapterPath, nullptr);
    if (pathChars == nullptr) return 0;
    std::string adapterPath(pathChars);
    env->ReleaseStringUTFChars(jAdapterPath, pathChars);

    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_model == nullptr) return 0;
    llama_adapter_lora * adapter = llama_adapter_lora_init(g_model, adapterPath.c_str());
    if (adapter == nullptr) {
        LOGE("Failed to load LoRA adapter: %s", adapterPath.c_str());
        return 0;
    }
    g_loaded_loras.insert(adapter);
    return reinterpret_cast<jlong>(adapter);
}

JNIEXPORT jboolean JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeSetLoraAdapter(
        JNIEnv *, jobject, jlong adapterHandle, jfloat scale) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_ctx == nullptr) return JNI_FALSE;
    llama_set_adapters_lora(g_ctx, nullptr, 0, nullptr);
    llama_memory_clear(llama_get_memory(g_ctx), true);
    g_kv_tokens.clear();
    if (adapterHandle == 0) return JNI_TRUE;
    auto * adapter = reinterpret_cast<llama_adapter_lora *>(adapterHandle);
    if (g_loaded_loras.find(adapter) == g_loaded_loras.end()) return JNI_FALSE;
    llama_adapter_lora * adapters[1] = { adapter };
    float scales[1] = { scale };
    return llama_set_adapters_lora(g_ctx, adapters, 1, scales) == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeClearLoraAdapters(JNIEnv *, jobject) {
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_ctx != nullptr) {
        llama_set_adapters_lora(g_ctx, nullptr, 0, nullptr);
        llama_memory_clear(llama_get_memory(g_ctx), true);
        g_kv_tokens.clear();
    }
}

JNIEXPORT void JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeFreeLoraAdapter(
        JNIEnv *, jobject, jlong adapterHandle) {
    if (adapterHandle == 0) return;
    std::lock_guard<std::mutex> lock(g_mutex);
    auto * adapter = reinterpret_cast<llama_adapter_lora *>(adapterHandle);
    if (g_loaded_loras.erase(adapter) > 0) {
        if (g_ctx != nullptr) {
            llama_set_adapters_lora(g_ctx, nullptr, 0, nullptr);
            llama_memory_clear(llama_get_memory(g_ctx), true);
            g_kv_tokens.clear();
        }
        llama_adapter_lora_free(adapter);
    }
}

JNIEXPORT jint JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeWarmupPrefix(
        JNIEnv * env, jobject, jstring jPrompt) {
    if (jPrompt == nullptr) return 0;
    const char * promptChars = env->GetStringUTFChars(jPrompt, nullptr);
    if (promptChars == nullptr) return 0;
    std::string prompt(promptChars);
    env->ReleaseStringUTFChars(jPrompt, promptChars);

    std::lock_guard<std::mutex> lock(g_mutex);
    return warmup_prefix_internal(prompt);
}

JNIEXPORT jboolean JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeSaveKvState(
        JNIEnv * env, jobject, jstring jFilePath) {
    if (jFilePath == nullptr) return JNI_FALSE;
    const char * pathChars = env->GetStringUTFChars(jFilePath, nullptr);
    if (pathChars == nullptr) return JNI_FALSE;
    std::string filePath(pathChars);
    env->ReleaseStringUTFChars(jFilePath, pathChars);

    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_ctx == nullptr || g_kv_tokens.empty()) return JNI_FALSE;
    const std::string tmpPath = filePath + ".tmp";
    const size_t written = llama_state_seq_save_file(
        g_ctx,
        tmpPath.c_str(),
        0,
        g_kv_tokens.data(),
        g_kv_tokens.size()
    );
    if (written == 0 || std::rename(tmpPath.c_str(), filePath.c_str()) != 0) {
        std::remove(tmpPath.c_str());
        LOGW("Failed to save KV snapshot atomically: %s (written=%zu)", filePath.c_str(), written);
        return JNI_FALSE;
    }
    LOGI("Saved KV snapshot: %s (%zu bytes, %zu tokens)", filePath.c_str(), written, g_kv_tokens.size());
    return JNI_TRUE;
}

JNIEXPORT jint JNICALL
Java_com_blueocean_ai_engine_NativeLlamaBridge_nativeLoadKvState(
        JNIEnv * env, jobject, jstring jFilePath) {
    if (jFilePath == nullptr) return 0;
    const char * pathChars = env->GetStringUTFChars(jFilePath, nullptr);
    if (pathChars == nullptr) return 0;
    std::string filePath(pathChars);
    env->ReleaseStringUTFChars(jFilePath, pathChars);

    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_ctx == nullptr) return 0;
    const size_t capacity = static_cast<size_t>(llama_n_ctx(g_ctx));
    if (capacity == 0) return 0;

    llama_memory_t mem = llama_get_memory(g_ctx);
    if (mem != nullptr) {
        llama_memory_clear(mem, true);
    }
    g_kv_tokens.clear();
    g_last_kv_prefix_hits.store(0, std::memory_order_release);

    std::vector<llama_token> loadedTokens(capacity);
    size_t nLoaded = 0;
    const size_t readBytes = llama_state_seq_load_file(
        g_ctx,
        filePath.c_str(),
        0,
        loadedTokens.data(),
        loadedTokens.size(),
        &nLoaded
    );
    if (readBytes == 0 || nLoaded == 0) {
        if (mem != nullptr) {
            llama_memory_clear(mem, true);
        }
        g_kv_tokens.clear();
        g_last_kv_prefix_hits.store(0, std::memory_order_release);
        return 0;
    }
    loadedTokens.resize(nLoaded);
    g_kv_tokens = std::move(loadedTokens);
    g_last_kv_prefix_hits.store(static_cast<int>(nLoaded), std::memory_order_release);
    LOGI("Restored KV snapshot: %s (%zu bytes, %zu tokens)", filePath.c_str(), readBytes, nLoaded);
    return static_cast<jint>(nLoaded);
}
} // extern "C"
