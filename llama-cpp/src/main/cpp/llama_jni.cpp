#include <jni.h>
#include <algorithm>
#include <atomic>
#include <cstdlib>
#include <limits>
#include <memory>
#include <mutex>
#include <sstream>
#include <string>
#include <unordered_map>
#include <vector>

#include "llama.h"
#include "ggml-backend.h"
#include "build-info.h"
#include "jni_util.h"
#include "json.h"
#include "chat.h"
#include "sampling.h"
#include "gguf.h"
#include <nlohmann/json.hpp>

#include <android/log.h>
#include <chrono>

#define JNI_LOG(...) __android_log_print(ANDROID_LOG_INFO, "LLAMAJNI", __VA_ARGS__)

static double nowMs() {
    using namespace std::chrono;
    return duration<double, std::milli>(steady_clock::now().time_since_epoch()).count();
}

// Per-layer KV head counts cannot be read back once a model is loaded: llama.cpp keeps
// array-typed keys out of the metadata map it exposes (llama_model_base::load_hparams
// skips them) and llama_model_n_head_kv reports layer 0, which on hybrid models (LFM2.5
// and relatives) is a convolution layer with 0 heads. A 0 there reads as unreadable
// metadata, and ContextPlanner then falls back to its smallest rung - a context too small
// for a real agent prompt, so every generation fails with "prompt does not fit the
// context". Read the array out of the GGUF with the public gguf API while the path is
// still at hand, and cache the result per loaded model.
static std::mutex g_perLayerKvMutex;
static std::unordered_map<llama_model *, int> g_perLayerKvHeads;

// Ceiling of the per-layer average (rounded up so KV-size estimates stay conservative),
// or 0 when the metadata declares no usable per-layer array.
static int perLayerKvHeads(const gguf_context *ctx, int nLayers) {
    if (nLayers <= 0) {
        return 0;
    }
    int result = 0;
    const int64_t archId = gguf_find_key(ctx, "general.architecture");
    if (archId >= 0 && gguf_get_kv_type(ctx, archId) == GGUF_TYPE_STRING) {
        const std::string key = std::string(gguf_get_val_str(ctx, archId)) + ".attention.head_count_kv";
        const int64_t id = gguf_find_key(ctx, key.c_str());
        // gguf_get_arr_data asserts on an array of strings, and a failed assert aborts the
        // process, so such a file is turned away before it is read.
        if (id >= 0 && gguf_get_kv_type(ctx, id) == GGUF_TYPE_ARRAY &&
            gguf_get_arr_type(ctx, id) != GGUF_TYPE_STRING) {
            const enum gguf_type at = gguf_get_arr_type(ctx, id);
            const int64_t n = static_cast<int64_t>(gguf_get_arr_n(ctx, id));
            const void *data = gguf_get_arr_data(ctx, id);
            if (data != nullptr && n > 0) {
                long long sum = 0;
                int counted = 0;
                for (int64_t i = 0; i < n; ++i) {
                    long long v = 0;
                    if (at == GGUF_TYPE_INT32) {
                        v = static_cast<const int32_t *>(data)[i];
                    } else if (at == GGUF_TYPE_UINT32) {
                        v = static_cast<long long>(static_cast<const uint32_t *>(data)[i]);
                    } else if (at == GGUF_TYPE_INT64) {
                        v = static_cast<const int64_t *>(data)[i];
                    } else {
                        break;
                    }
                    sum += v;
                    counted += 1;
                }
                if (counted > 0 && sum > 0) {
                    result = static_cast<int>((sum + nLayers - 1) / nLayers);
                }
            }
        }
    }
    return result;
}

// perLayerKvHeads for the GGUF at path, or 0 when it cannot be read.
static int readPerLayerKvHeads(const std::string &path, int nLayers) {
    if (nLayers <= 0) {
        return 0;
    }
    gguf_init_params params = { /*.no_alloc =*/ true, /*.ctx =*/ nullptr };
    gguf_context *ctx = gguf_init_from_file(path.c_str(), params);
    if (ctx == nullptr) {
        return 0;
    }
    const int result = perLayerKvHeads(ctx, nLayers);
    gguf_free(ctx);
    return result;
}

// llama.cpp is built with GGML_BACKEND_DL (llama-cpp/build.gradle.kts), so no compute backend
// is linked into any library here: the CPU backend ships as one libggml-cpu-<tier>.so per
// instruction-set tier, and nothing is registered until ggml_backend_load_* runs.
// llama_backend_init() does not do that, and a model load with no backend registered fails.
// ggml's default search path (the executable's directory and the working
// directory) is /system/bin and / inside an app, so Kotlin passes the app's own
// nativeLibraryDir in. Registration is process-wide and must happen once - a second
// load_all would register the same backend again - so it and every read of the registry
// here go through this lock.
static std::mutex g_backendMutex;

static bool backendsRegistered() {
    std::lock_guard<std::mutex> lock(g_backendMutex);
    return ggml_backend_reg_count() > 0;
}

// Names of the registered backends ("CPU" for the CPU backend) as a String[], or nullptr with a
// Java exception pending if an allocation failed.
static jobjectArray registeredBackendNames(JNIEnv *env) {
    const size_t count = ggml_backend_reg_count();
    jclass stringClass = env->FindClass("java/lang/String");
    if (stringClass == nullptr) {
        return nullptr;
    }
    jobjectArray names = env->NewObjectArray(static_cast<jsize>(count), stringClass, nullptr);
    env->DeleteLocalRef(stringClass);
    if (names == nullptr) {
        return nullptr;
    }
    for (size_t i = 0; i < count; ++i) {
        jstring name = env->NewStringUTF(ggml_backend_reg_name(ggml_backend_reg_get(i)));
        if (name == nullptr) {
            return nullptr;
        }
        env->SetObjectArrayElement(names, static_cast<jsize>(i), name);
        env->DeleteLocalRef(name);
    }
    return names;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_me_rerere_llamacpp_LlamaCppJni_nativeLoadBackends(JNIEnv *env, jobject, jstring dirIn) {
    JNI_GUARD(env, nullptr, {
        std::lock_guard<std::mutex> lock(g_backendMutex);
        if (ggml_backend_reg_count() == 0) {
            const std::string dir = jstringToUtf8(env, dirIn);
            ggml_backend_load_all_from_path(dir.c_str());
            if (ggml_backend_reg_count() == 0) {
                const std::string message =
                    "no ggml backend could be loaded from " + dir +
                    ": the CPU backend ships as libggml-cpu-*.so next to libllamajni.so, so"
                    " those files must be packaged, extracted at install time"
                    " (useLegacyPackaging = true) and include a variant this CPU supports";
                throwJava(env, message.c_str());
                return nullptr;
            }
            llama_backend_init();
        }
        return registeredBackendNames(env);
    })
}

// The llama.cpp commit this library was built from, from common's generated build info:
// "unknown" when the build had no git to ask. Kotlin drops speeds learnt on another build.
extern "C" JNIEXPORT jstring JNICALL
Java_me_rerere_llamacpp_LlamaCppJni_nativeBuildCommit(JNIEnv *env, jobject) {
    JNI_GUARD(env, nullptr, {
        return env->NewStringUTF(llama_commit());
    })
}

extern "C" JNIEXPORT jstring JNICALL
Java_me_rerere_llamacpp_LlamaCppJni_nativeSystemInfo(JNIEnv *env, jobject) {
    JNI_GUARD(env, nullptr, {
        llama_backend_init();
        const std::string info = llama_print_system_info();
        return env->NewStringUTF(info.c_str());
    })
}

// Forwards llama.cpp's model-load progress to a LlamaCppJni.LoadProgressSink. llama.cpp calls
// this on the thread that called llama_model_load_from_file, once per tensor, so env is that
// thread's own and stays valid for the whole load. Only whole-percent steps cross into Kotlin,
// since a model has hundreds of tensors. A sink that throws stops the load, and its exception is
// the one the caller sees.
struct LoadProgressBridge {
    JNIEnv   *env            = nullptr;
    jobject   sink           = nullptr;
    jmethodID onLoadProgress = nullptr;
    int       lastPercent    = -1;
};

static bool forwardLoadProgress(float progress, void *data) {
    auto *bridge = static_cast<LoadProgressBridge *>(data);
    if (bridge->env->ExceptionCheck()) {
        return false;
    }
    const float fraction = std::min(1.0f, std::max(0.0f, progress));
    const int   percent  = static_cast<int>(fraction * 100.0f);
    if (percent == bridge->lastPercent) {
        return true;
    }
    bridge->lastPercent = percent;
    bridge->env->CallVoidMethod(bridge->sink, bridge->onLoadProgress, static_cast<jfloat>(fraction));
    return !bridge->env->ExceptionCheck();
}

// Shared by both load entry points; progressSink may be null.
static jlong loadModel(JNIEnv *env, jstring pathIn, jobject progressSink) {
    // Otherwise llama.cpp fails the load with a null model, which reads as a bad file.
    if (!backendsRegistered()) {
        throwJava(env, "no ggml backend is registered: call LlamaCppJni.loadBackends("
                       "applicationInfo.nativeLibraryDir) before loading a model");
        return 0L;
    }
    llama_backend_init();
    const std::string path = jstringToUtf8(env, pathIn);

    llama_model_params params = llama_model_default_params();
    // CPU only for now; the spec keeps GPU offload behind a CMake option.
    params.n_gpu_layers = 0;
    // Default params already select mmap; set it explicitly since the field this
    // used to be (a plain use_mmap bool) was replaced by this enum in b10228.
    params.load_mode = LLAMA_LOAD_MODE_MMAP;

    LoadProgressBridge bridge;
    if (progressSink != nullptr) {
        // Resolved by name at runtime, like TokenSink's methods; the keep rules keep it.
        jclass sinkCls = env->GetObjectClass(progressSink);
        bridge.onLoadProgress = env->GetMethodID(sinkCls, "onLoadProgress", "(F)V");
        env->DeleteLocalRef(sinkCls);
        if (bridge.onLoadProgress == nullptr) {
            // NoSuchMethodError is already pending.
            return 0L;
        }
        bridge.env  = env;
        bridge.sink = progressSink;
        params.progress_callback           = forwardLoadProgress;
        params.progress_callback_user_data = &bridge;
    }

    llama_model *model = llama_model_load_from_file(path.c_str(), params);
    if (env->ExceptionCheck()) {
        // The progress sink threw, which stopped the load: its exception is the one to surface.
        if (model != nullptr) {
            llama_model_free(model);
        }
        return 0L;
    }
    if (model == nullptr) {
        throwJava(env, ("failed to load model: " + path).c_str());
        return 0L;
    }

    // Recover per-layer KV head counts for hybrid models while the path is at hand -
    // see readPerLayerKvHeads for why they cannot be read back from the loaded model.
    if (llama_model_n_head_kv(model) <= 0) {
        const int recovered = readPerLayerKvHeads(path, llama_model_n_layer(model));
        if (recovered > 0) {
            std::lock_guard<std::mutex> lock(g_perLayerKvMutex);
            g_perLayerKvHeads[model] = recovered;
        }
    }
    return reinterpret_cast<jlong>(model);
}

extern "C" JNIEXPORT jlong JNICALL
Java_me_rerere_llamacpp_LlamaCppJni_nativeLoadModel(JNIEnv *env, jobject, jstring pathIn) {
    JNI_GUARD(env, 0L, {
        return loadModel(env, pathIn, nullptr);
    })
}

extern "C" JNIEXPORT jlong JNICALL
Java_me_rerere_llamacpp_LlamaCppJni_nativeLoadModelWithProgress(
        JNIEnv *env, jobject, jstring pathIn, jobject progressSink) {
    JNI_GUARD(env, 0L, {
        if (progressSink == nullptr) {
            throwJava(env, "load progress sink is null");
            return 0L;
        }
        return loadModel(env, pathIn, progressSink);
    })
}

// The chat template a model loaded from path would render with, picked the way
// common_chat_templates_init picks it for a loaded model: the default template, else the
// tool-use one, else "chatml" (which that function swaps for its built-in ChatML template).
// Reads the metadata only, never the weights. False when the metadata cannot be read at all.
static bool chatTemplateOf(const std::string &path, std::string &source) {
    gguf_init_params params = { /*.no_alloc =*/ true, /*.ctx =*/ nullptr };
    gguf_context *raw = gguf_init_from_file(path.c_str(), params);
    if (raw == nullptr) {
        return false;
    }
    const std::unique_ptr<gguf_context, void (*)(gguf_context *)> ctx(raw, &gguf_free);
    // A key that is absent, or not a plain string, counts as no template.
    const auto readString = [&ctx](const char *key) {
        const int64_t id = gguf_find_key(ctx.get(), key);
        if (id < 0 || gguf_get_kv_type(ctx.get(), id) != GGUF_TYPE_STRING) {
            return std::string();
        }
        return std::string(gguf_get_val_str(ctx.get(), id));
    };
    source = readString("tokenizer.chat_template");
    if (source.empty() || source == "chatml") {
        source = readString("tokenizer.chat_template.tool_use");
    }
    if (source.empty()) {
        source = "chatml";
    }
    return true;
}

// 1 when the GGUF at path has a chat template that can think, 0 when its template cannot, -1
// when the file or the template cannot be read. The template goes through the same
// common_chat_templates_apply call a chat request does, so it answers for the template this
// runtime will actually use.
static jint templateThinking(const std::string &path) {
    std::string source;
    if (!chatTemplateOf(path, source)) {
        JNI_LOG("TEMPLATE_THINKING: cannot read the metadata of %s", path.c_str());
        return -1;
    }
    try {
        const common_chat_templates_ptr tmpls = common_chat_templates_init(nullptr, source);
        return common_chat_templates_support_enable_thinking(tmpls.get()) ? 1 : 0;
    } catch (const std::exception &e) {
        JNI_LOG("TEMPLATE_THINKING: the chat template of %s cannot be used: %s", path.c_str(), e.what());
        return -1;
    } catch (...) {
        JNI_LOG("TEMPLATE_THINKING: the chat template of %s cannot be used", path.c_str());
        return -1;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_llamacpp_LlamaCppJni_nativeTemplateSupportsThinking(JNIEnv *env, jobject, jstring pathIn) {
    JNI_GUARD(env, -1, {
        return templateThinking(jstringToUtf8(env, pathIn));
    })
}

extern "C" JNIEXPORT void JNICALL
Java_me_rerere_llamacpp_LlamaCppJni_nativeFreeModel(JNIEnv *env, jobject, jlong handle) {
    JNI_GUARD_VOID(env, {
        if (handle == 0L) {
            return;
        }
        auto *model = reinterpret_cast<llama_model *>(handle);
        {
            std::lock_guard<std::mutex> lock(g_perLayerKvMutex);
            g_perLayerKvHeads.erase(model);
        }
        llama_model_free(model);
    })
}

// Reads one integer-valued metadata key, trying the architecture-prefixed name first.
// Only used for the head dimensions: llama.cpp exposes typed accessors for everything
// else this file needs (head_count_kv, head_count, sliding window).
static int metaInt(const llama_model *model, const std::string &suffix, int fallback) {
    char arch[128] = {0};
    llama_model_meta_val_str(model, "general.architecture", arch, sizeof(arch));

    char buf[128] = {0};
    const std::string key = std::string(arch) + "." + suffix;
    if (llama_model_meta_val_str(model, key.c_str(), buf, sizeof(buf)) > 0) {
        try {
            return std::stoi(buf);
        } catch (...) {
            return fallback;
        }
    }
    return fallback;
}

extern "C" JNIEXPORT jstring JNICALL
Java_me_rerere_llamacpp_LlamaCppJni_nativeModelInfo(JNIEnv *env, jobject, jlong handle) {
    JNI_GUARD(env, nullptr, {
        auto *model = reinterpret_cast<llama_model *>(handle);
        if (model == nullptr) {
            throwJava(env, "model handle is null");
            return nullptr;
        }

        const int nEmbd     = llama_model_n_embd(model);
        const int nLayers   = llama_model_n_layer(model);
        const int nCtxTrain = llama_model_n_ctx_train(model);
        int nHeadKv         = llama_model_n_head_kv(model);
        const int nHeadCnt  = llama_model_n_head(model);
        const int slidingWindow = llama_model_n_swa(model);

        // Hybrid models report 0 from the layer-0 accessor; recover the effective per-layer
        // average recorded at load time (see readPerLayerKvHeads). Left at 0 the metadata
        // reads as unreadable and ContextPlanner drops to its smallest rung, which cannot
        // hold an agent prompt at all.
        bool perLayerKv = false;
        if (nHeadKv <= 0) {
            std::lock_guard<std::mutex> lock(g_perLayerKvMutex);
            const auto it = g_perLayerKvHeads.find(model);
            if (it != g_perLayerKvHeads.end()) {
                nHeadKv = it->second;
                perLayerKv = true;
            }
        }

        // Head dims are declared on newer models and derivable on older ones. There is no
        // typed accessor for them, so read the metadata key directly. The nEmbd / nHeadCnt
        // fallback only holds without grouped-query attention (nHeadKv == nHeadCnt); with
        // GQA, such as Qwen3, Gemma 3, and several Llama derivatives, that ratio is simply
        // wrong. Leave a missing value as 0 there so isComplete catches it, rather than
        // handing the planner a plausible-looking but incorrect head dimension.
        int headK = metaInt(model, "attention.key_length", 0);
        int headV = metaInt(model, "attention.value_length", 0);
        if (headK == 0 && nHeadCnt > 0 && (nHeadKv == nHeadCnt || perLayerKv)) {
            headK = nEmbd / nHeadCnt;
        }
        if (headV == 0 && nHeadCnt > 0 && (nHeadKv == nHeadCnt || perLayerKv)) {
            headV = nEmbd / nHeadCnt;
        }

        const llama_vocab *vocab = llama_model_get_vocab(model);

        JNI_LOG("MODELINFO: layers=%d embd=%d headCnt=%d headKv=%d(perLayer=%d) headK=%d headV=%d ctxTrain=%d weights=%lld",
                nLayers, nEmbd, nHeadCnt, nHeadKv, perLayerKv ? 1 : 0, headK, headV, nCtxTrain,
                (long long) llama_model_size(model));

        std::ostringstream out;
        out << "{"
            << "\"n_layers\":"       << nLayers                        << ","
            << "\"n_embd\":"         << nEmbd                          << ","
            << "\"n_head_kv\":"      << nHeadKv                        << ","
            << "\"n_embd_head_k\":"  << headK                          << ","
            << "\"n_embd_head_v\":"  << headV                          << ","
            << "\"n_vocab\":"        << llama_vocab_n_tokens(vocab)    << ","
            << "\"n_ctx_train\":"    << nCtxTrain                      << ","
            << "\"sliding_window\":" << slidingWindow                  << ","
            << "\"weights_bytes\":"  << llama_model_size(model)
            << "}";
        return env->NewStringUTF(out.str().c_str());
    })
}

// One integer from a GGUF's metadata, whatever integer type the file stores it as, or fallback
// when the key is absent or holds anything else. With firstOfArray an array gives its first
// element: what llama.cpp reports for a per-layer key such as head_count (layer 0). Every typed
// gguf getter asserts on a type it does not expect, and a failed assert aborts the process, so
// the type is checked before any value is read.
static int64_t ggufInt(const gguf_context *ctx, const std::string &key, int64_t fallback,
                       bool firstOfArray) {
    const int64_t id = gguf_find_key(ctx, key.c_str());
    if (id < 0) {
        return fallback;
    }
    enum gguf_type type = gguf_get_kv_type(ctx, id);
    const void *data = nullptr;
    if (type == GGUF_TYPE_ARRAY) {
        if (!firstOfArray) {
            return fallback;
        }
        type = gguf_get_arr_type(ctx, id);
        if (type == GGUF_TYPE_STRING || type == GGUF_TYPE_ARRAY || gguf_get_arr_n(ctx, id) == 0) {
            return fallback;
        }
        data = gguf_get_arr_data(ctx, id);
    } else if (type != GGUF_TYPE_STRING) {
        data = gguf_get_val_data(ctx, id);
    }
    if (data == nullptr) {
        return fallback;
    }
    switch (type) {
        case GGUF_TYPE_UINT8:  return *static_cast<const uint8_t *>(data);
        case GGUF_TYPE_INT8:   return *static_cast<const int8_t *>(data);
        case GGUF_TYPE_UINT16: return *static_cast<const uint16_t *>(data);
        case GGUF_TYPE_INT16:  return *static_cast<const int16_t *>(data);
        case GGUF_TYPE_UINT32: return *static_cast<const uint32_t *>(data);
        case GGUF_TYPE_INT32:  return *static_cast<const int32_t *>(data);
        case GGUF_TYPE_UINT64: return static_cast<int64_t>(*static_cast<const uint64_t *>(data));
        case GGUF_TYPE_INT64:  return *static_cast<const int64_t *>(data);
        default:               return fallback;
    }
}

// What nativeModelInfo reports for a model, read from the GGUF at path without loading it: the
// metadata and the tensor list only, never the weights, and no backend needed. The same keys,
// the same per-layer recovery and the same head-dimension fallback, so a context planned from it
// is the one a load would plan. Empty when the file cannot be read.
static std::string fileModelInfo(const std::string &path) {
    gguf_init_params params = { /*.no_alloc =*/ true, /*.ctx =*/ nullptr };
    gguf_context *raw = gguf_init_from_file(path.c_str(), params);
    if (raw == nullptr) {
        return std::string();
    }
    const std::unique_ptr<gguf_context, void (*)(gguf_context *)> ctx(raw, &gguf_free);

    std::string arch;
    const int64_t archId = gguf_find_key(ctx.get(), "general.architecture");
    if (archId >= 0 && gguf_get_kv_type(ctx.get(), archId) == GGUF_TYPE_STRING) {
        arch = gguf_get_val_str(ctx.get(), archId);
    }
    const auto archInt = [&ctx, &arch](const char *suffix, int64_t fallback, bool firstOfArray) {
        return ggufInt(ctx.get(), arch + "." + suffix, fallback, firstOfArray);
    };

    // llama.cpp leaves the multi-token-prediction layers out of its layer count.
    const int64_t nLayers   = archInt("block_count", 0, false) - archInt("nextn_predict_layers", 0, false);
    const int64_t nEmbd     = archInt("embedding_length", 0, false);
    const int64_t nCtxTrain = archInt("context_length", 0, false);
    const int64_t nHeadCnt  = archInt("attention.head_count", 0, true);
    // Optional in llama.cpp, which then takes head_count.
    int64_t nHeadKv = archInt("attention.head_count_kv", nHeadCnt, true);
    // llama_model_n_swa reports no window for these two whatever the file says: the Phi-3 loader
    // turns sliding-window attention off, and DeepSeek V4's cache cannot use it.
    const int64_t slidingWindow = (arch == "phi3" || arch == "deepseek4")
            ? 0 : archInt("attention.sliding_window", 0, false);

    bool perLayerKv = false;
    if (nHeadKv <= 0) {
        const int recovered = perLayerKvHeads(ctx.get(), static_cast<int>(std::max<int64_t>(0, nLayers)));
        if (recovered > 0) {
            nHeadKv = recovered;
            perLayerKv = true;
        }
    }
    // nativeModelInfo reads these as plain numbers, so an array counts as absent here too.
    int64_t headK = archInt("attention.key_length", 0, false);
    int64_t headV = archInt("attention.value_length", 0, false);
    if (headK == 0 && nHeadCnt > 0 && (nHeadKv == nHeadCnt || perLayerKv)) {
        headK = nEmbd / nHeadCnt;
    }
    if (headV == 0 && nHeadCnt > 0 && (nHeadKv == nHeadCnt || perLayerKv)) {
        headV = nEmbd / nHeadCnt;
    }

    int64_t nVocab = 0;
    const int64_t tokensId = gguf_find_key(ctx.get(), "tokenizer.ggml.tokens");
    if (tokensId >= 0 && gguf_get_kv_type(ctx.get(), tokensId) == GGUF_TYPE_ARRAY) {
        nVocab = static_cast<int64_t>(gguf_get_arr_n(ctx.get(), tokensId));
    }

    // The bytes of every tensor, as the model loader adds them up for llama_model_size.
    uint64_t weightsBytes = 0;
    const int64_t nTensors = gguf_get_n_tensors(ctx.get());
    for (int64_t i = 0; i < nTensors; ++i) {
        weightsBytes += gguf_get_tensor_size(ctx.get(), i);
    }

    std::ostringstream out;
    out << "{"
        << "\"n_layers\":"       << nLayers       << ","
        << "\"n_embd\":"         << nEmbd         << ","
        << "\"n_head_kv\":"      << nHeadKv       << ","
        << "\"n_embd_head_k\":"  << headK         << ","
        << "\"n_embd_head_v\":"  << headV         << ","
        << "\"n_vocab\":"        << nVocab        << ","
        << "\"n_ctx_train\":"    << nCtxTrain     << ","
        << "\"sliding_window\":" << slidingWindow << ","
        << "\"weights_bytes\":"  << weightsBytes
        << "}";
    return out.str();
}

extern "C" JNIEXPORT jstring JNICALL
Java_me_rerere_llamacpp_LlamaCppJni_nativeReadModelInfo(JNIEnv *env, jobject, jstring pathIn) {
    JNI_GUARD(env, nullptr, {
        const std::string path = jstringToUtf8(env, pathIn);
        const std::string info = fileModelInfo(path);
        if (info.empty()) {
            JNI_LOG("READ_MODEL_INFO: cannot read the metadata of %s", path.c_str());
            return nullptr;
        }
        return env->NewStringUTF(info.c_str());
    })
}

// Emits the trigger type by name rather than the enum's positional ordinal
// (common_grammar_trigger_type has no explicit values), so a llama.cpp bump that inserts a new
// variant produces a visible lookup miss on the Kotlin side instead of silently relabelling
// every existing trigger.
static const char *grammarTriggerTypeName(common_grammar_trigger_type type) {
    switch (type) {
        case COMMON_GRAMMAR_TRIGGER_TYPE_TOKEN:        return "token";
        case COMMON_GRAMMAR_TRIGGER_TYPE_WORD:         return "word";
        case COMMON_GRAMMAR_TRIGGER_TYPE_PATTERN:      return "pattern";
        case COMMON_GRAMMAR_TRIGGER_TYPE_PATTERN_FULL: return "pattern_full";
    }
    return "unknown";
}

// The request's "reasoning_budget_tokens": how many tokens the thinking may run before the
// sampler closes it. -1 (no budget) when absent, not a whole number, or negative.
static int32_t requestedReasoningBudget(const common_json &request) {
    if (!request.contains("reasoning_budget_tokens")) {
        return -1;
    }
    const common_json &value = request.at("reasoning_budget_tokens");
    if (!value.is_number_integer()) {
        return -1;
    }
    const long long budget = value.get<long long>();
    if (budget < 0) {
        return -1;
    }
    return static_cast<int32_t>(std::min<long long>(budget, std::numeric_limits<int32_t>::max()));
}

// How many tokens prompt is, tokenized exactly as runGeneration tokenizes it (special tokens
// added and parsed), so its real size can be checked against the context before a long read.
// Given no buffer, llama_tokenize only counts: it returns minus the count. -1 when it cannot be
// counted.
static int32_t countPromptTokens(const llama_vocab *vocab, const std::string &prompt) {
    if (prompt.size() > static_cast<size_t>(std::numeric_limits<int32_t>::max())) {
        return -1;
    }
    const int32_t n = llama_tokenize(vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
                                     nullptr, 0, /*add_special*/ true, /*parse_special*/ true);
    if (n == std::numeric_limits<int32_t>::min()) {
        return -1;
    }
    return n < 0 ? -n : n;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_me_rerere_llamacpp_LlamaCppJni_nativeApplyTemplate(
        JNIEnv *env, jobject, jlong handle, jbyteArray requestIn) {
    JNI_GUARD(env, nullptr, {
        auto *model = reinterpret_cast<llama_model *>(handle);
        if (model == nullptr) {
            throwJava(env, "model handle is null");
            return nullptr;
        }

        // Carried as a byte[], not a jstring: GetStringUTFChars would hand back Modified UTF-8
        // (see jni_util.h), which common_json's parser (nlohmann under the hood, and just as
        // strict about UTF-8) rejects for any request containing a supplementary-plane
        // character, e.g. an emoji in a chat message.
        const std::string requestStr = byteArrayToUtf8(env, requestIn);
        const common_json request = common_json::parse(requestStr);
        const double t0 = nowMs();

        // Reads the Jinja template out of the GGUF itself. Passing "" does not fail on a
        // model with no stored template: common_chat_templates_init (common/chat.cpp) falls
        // back to a built-in ChatML template in that case rather than throwing. It only
        // throws if a template (fallback or the model's own) fails to parse, and that is
        // already turned into a Java exception by JNI_GUARD below.
        common_chat_templates_ptr tmpls = common_chat_templates_init(model, "");

        common_chat_templates_inputs inputs;
        inputs.messages = common_chat_msgs_parse_oaicompat(request.at("messages"));
        if (request.contains("tools") && !request.at("tools").is_null()) {
            inputs.tools = common_chat_tools_parse_oaicompat(request.at("tools"));
        }
        // Left at its default of "auto" the tool-call grammar permits zero calls, so the model
        // may always decline to call anything: chat.cpp derives both `min_calls` and whether
        // the grammar is lazy from this. "required" is the only way to make a tool call
        // actually obligatory.
        if (request.contains("tool_choice") && !request.at("tool_choice").is_null()) {
            inputs.tool_choice =
                    common_chat_tool_choice_parse_oaicompat(request.at("tool_choice").get<std::string>());
        }
        // Defaults to true, so a thinking model reasons unless the caller says otherwise. Set
        // false and the template writes an empty thinking block into the prompt itself, which
        // is how a caller skips straight to the answer.
        if (request.contains("enable_thinking") && !request.at("enable_thinking").is_null()) {
            inputs.enable_thinking = request.at("enable_thinking").get<bool>();
        }
        // Extra template variables, such as the "reasoning_effort" a Spark-X2.6 template reads.
        // Each value is carried as JSON text, the way llama.cpp's own server fills this map
        // (tools/server/server-common.cpp); a template ignores a variable it never reads.
        if (request.contains("chat_template_kwargs") && request.at("chat_template_kwargs").is_object()) {
            for (const auto &item : request.at("chat_template_kwargs").items()) {
                inputs.chat_template_kwargs[item.key()] = item.value().dump();
            }
        }
        inputs.add_generation_prompt = true;
        // use_jinja keeps its struct default (true), and so does enable_thinking unless the
        // request sets it: use_jinja is what makes tool declarations and thinking reach the
        // template at all, and a thinking model emits its own thinking block for
        // ChatDeltaTracker's reasoning_content to be split out of.
        //
        // Whether that thinking block is ever actually split out is decided here rather than
        // at parse time. common_chat_templates_apply evaluates
        // `inputs.reasoning_format != COMMON_REASONING_FORMAT_NONE` while it builds the parser
        // and bakes the answer into it (common/chat.cpp). The struct default is NONE, so left
        // alone the parser is built to leave thinking inline, reasoning_content is always
        // empty, and ChatDeltaTracker's reasoning channel is permanently dead. DEEPSEEK is
        // what llama.cpp's own server defaults to and is the variant that reports reasoning
        // separately in streaming deltas rather than inlining it.
        inputs.reasoning_format = COMMON_REASONING_FORMAT_DEEPSEEK;

        const common_chat_params params = common_chat_templates_apply(tmpls.get(), inputs);

        nlohmann::ordered_json out;
        out["prompt"]             = params.prompt;
        // The prompt's real size in tokens, so the provider can trim the history to the context
        // by count rather than by a bytes-per-token guess. Left out when it cannot be counted.
        const int32_t promptTokens = countPromptTokens(llama_model_get_vocab(model), params.prompt);
        if (promptTokens >= 0) {
            out["prompt_tokens"] = promptTokens;
        }
        out["grammar"]            = params.grammar;
        out["grammar_lazy"]       = params.grammar_lazy;
        out["additional_stops"]   = params.additional_stops;
        out["preserved_tokens"]   = params.preserved_tokens;
        out["thinking_start_tag"] = params.thinking_start_tag;
        out["thinking_end_tags"]  = params.thinking_end_tags;
        // Whether this model's template can think at all. The runtime reads it so a model that
        // cannot is not sent thinking settings on later requests.
        out["supports_thinking"]  = params.supports_thinking;
        // The thinking budget samplingFromApplied hands the sampler: only for a request that
        // thinks, on a template that can. -1 is no budget.
        out["reasoning_budget_tokens"] =
                (inputs.enable_thinking && params.supports_thinking) ? requestedReasoningBudget(request) : -1;
        out["format"]             = common_chat_format_name(params.format);
        out["generation_prompt"]  = params.generation_prompt;

        // The assistant's own sampling settings, carried through for samplingFromApplied. Only
        // a number is copied; an absent or non-numeric value leaves the key out, and the sampler
        // then keeps llama.cpp's defaults (temperature 0.8, top_p 0.95).
        if (request.contains("temperature") && request.at("temperature").is_number()) {
            out["temperature"] = request.at("temperature").get<double>();
        }
        if (request.contains("top_p") && request.at("top_p").is_number()) {
            out["top_p"] = request.at("top_p").get<double>();
        }

        // The parser the template layer built for this exact request, serialized. This is the
        // whole of what reading the response back needs: common_chat_parse does NOT dispatch on
        // "format" above, it parses with common_chat_parser_params::parser and quietly
        // substitutes a content-only parser when that is empty, which returns plausible text
        // with every tool call missing. "format" is still carried because the parse side uses
        // it to pick a mapper for two of the formats, but it is not a substitute for this.
        // The value is itself a JSON document (common_peg_arena::save dumps one), nested here
        // as a string exactly as llama.cpp's server carries it between the two halves.
        out["parser"]             = params.parser;

        // trigger.token (for a COMMON_GRAMMAR_TRIGGER_TYPE_TOKEN trigger) is not carried across:
        // every construction site in common/chat.cpp builds a "word" or "pattern" trigger today,
        // so nothing is lost, but a future "token" trigger would serialize with an empty value
        // and never fire.
        nlohmann::ordered_json triggers = nlohmann::ordered_json::array();
        for (const auto &trigger : params.grammar_triggers) {
            triggers.push_back({
                {"type",  grammarTriggerTypeName(trigger.type)},
                {"value", trigger.value},
            });
        }
        out["grammar_triggers"] = triggers;

        // Returned as a byte[], not a jstring: out.dump() is standard UTF-8, and NewStringUTF
        // requires Modified UTF-8, which does not allow the four-byte sequences a
        // supplementary-plane character in the rendered prompt would produce.
        jbyteArray rendered = utf8ToByteArray(env, out.dump());
        JNI_LOG("APPLY_TEMPLATE: %.1f ms (prompt=%zu bytes, %d tokens)", nowMs() - t0, params.prompt.size(), (int) promptTokens);
        return rendered;
    })
}

// ---------------------------------------------------------------------------
// Context lifecycle
// ---------------------------------------------------------------------------

static ggml_type cacheTypeFromId(const std::string &id) {
    if (id == "f16")  return GGML_TYPE_F16;
    if (id == "q8_0") return GGML_TYPE_Q8_0;
    // Deliberately not a silent fallback to f16. ContextPlanner sizes the context for the
    // cache type it picked, so substituting a different one hands back a context that does
    // not fit the budget the planner just proved it would fit.
    throw std::invalid_argument("unknown kv cache type: " + id);
}

// A llama_context together with the flag its abort callback reads.
//
// The flag cannot live on the generate stack. Cancelling is only interesting during a long
// prefill, and for the whole of that the generating thread is inside llama_decode and cannot
// poll anything itself, so the flag has to be writable from another thread while generation
// runs. Tying it to the context also settles the lifetime question: the callback's data
// pointer stays valid for exactly as long as the context it was installed on, because the
// same destructor drops both.
//
// Nothing here makes concurrent generation safe. llama_context is not thread-safe and the
// runtime serialises generation per loaded model; the only call that may cross threads is
// nativeCancelGeneration, which touches nothing but the atomic.
struct GenerationContext {
    llama_context    *ctx = nullptr;
    std::atomic<bool> cancelled{false};

    // What the KV cache holds for sequence 0, in position order: the prompt of the last
    // generation followed by the tokens it sampled. The next generation looks for the longest
    // shared prefix here and keeps those KV entries instead of re-evaluating the prompt from
    // scratch - the app rebuilds the whole assistant prompt (system text, tool schemas,
    // history) on every message, so a cleared cache costs thousands of prompt tokens before
    // the first sampled one (measured at ~10 minutes for a 6.6k-token prompt on a phone).
    // Cleared whenever the cache is dropped or a failure leaves part of a prompt unaccounted
    // for; appended to as tokens are decoded so it stays exact even through a cancel.
    std::vector<llama_token> cachedTokens;

    ~GenerationContext() {
        if (ctx != nullptr) {
            llama_free(ctx);
        }
    }
};

static bool abortIfCancelled(void *data) {
    auto *gen = static_cast<GenerationContext *>(data);
    return gen != nullptr && gen->cancelled.load(std::memory_order_relaxed);
}

extern "C" JNIEXPORT jlong JNICALL
Java_me_rerere_llamacpp_LlamaCppJni_nativeCreateContext(
        JNIEnv *env, jobject, jlong modelHandle, jint nCtx, jint nBatch, jint nUBatch,
        jstring cacheKIn, jstring cacheVIn, jint nThreads) {
    JNI_GUARD(env, 0L, {
        auto *model = reinterpret_cast<llama_model *>(modelHandle);
        if (model == nullptr) {
            throwJava(env, "model handle is null");
            return 0L;
        }
        if (nCtx <= 0 || nBatch <= 0 || nUBatch <= 0 || nThreads <= 0) {
            throwJava(env, "context, batch and thread sizes must all be positive");
            return 0L;
        }

        llama_context_params params = llama_context_default_params();
        params.n_ctx           = static_cast<uint32_t>(nCtx);
        params.n_batch         = static_cast<uint32_t>(nBatch);
        params.n_ubatch        = static_cast<uint32_t>(nUBatch);
        params.n_threads       = nThreads;
        params.n_threads_batch = nThreads;
        params.type_k          = cacheTypeFromId(jstringToUtf8(env, cacheKIn));
        params.type_v          = cacheTypeFromId(jstringToUtf8(env, cacheVIn));

        auto gen = std::make_unique<GenerationContext>();
        gen->ctx = llama_init_from_model(model, params);
        if (gen->ctx == nullptr) {
            throwJava(env, "failed to create context; the planned size may not fit memory");
            return 0L;
        }
        // Installed once for the context's whole life rather than around each generation:
        // there is then no window in which the callback holds a pointer to something already
        // gone, and no set/clear pair for a throwing path to leave half done.
        llama_set_abort_callback(gen->ctx, abortIfCancelled, gen.get());
        JNI_LOG("CTX done: n_ctx=%d n_batch=%d n_ubatch=%d threads=%d", nCtx, nBatch, nUBatch, nThreads);
        return reinterpret_cast<jlong>(gen.release());
    })
}

extern "C" JNIEXPORT void JNICALL
Java_me_rerere_llamacpp_LlamaCppJni_nativeFreeContext(JNIEnv *env, jobject, jlong handle) {
    JNI_GUARD_VOID(env, {
        if (handle == 0L) {
            return;
        }
        delete reinterpret_cast<GenerationContext *>(handle);
    })
}

extern "C" JNIEXPORT void JNICALL
Java_me_rerere_llamacpp_LlamaCppJni_nativeCancelGeneration(JNIEnv *env, jobject, jlong handle) {
    JNI_GUARD_VOID(env, {
        if (handle == 0L) {
            return;
        }
        reinterpret_cast<GenerationContext *>(handle)->cancelled.store(
                true, std::memory_order_relaxed);
    })
}

// Clears a stale cancel. The Kotlin runtime calls this under its lock before it decides to start
// a generation; nativeGenerate itself no longer clears the flag (see there).
extern "C" JNIEXPORT void JNICALL
Java_me_rerere_llamacpp_LlamaCppJni_nativeResetCancel(JNIEnv *env, jobject, jlong handle) {
    JNI_GUARD_VOID(env, {
        if (handle == 0L) {
            return;
        }
        reinterpret_cast<GenerationContext *>(handle)->cancelled.store(
                false, std::memory_order_relaxed);
    })
}

// ---------------------------------------------------------------------------
// Generation
// ---------------------------------------------------------------------------

// llama_token_to_piece writes into a caller-supplied buffer and returns the negated length it
// needed when the buffer was too small. Most pieces are a few bytes, but nothing in the API
// caps them, so the too-small answer has to be handled rather than assumed away.
static void appendPiece(const llama_vocab *vocab, llama_token id, std::string &out) {
    char buf[128];
    int32_t written = llama_token_to_piece(vocab, id, buf, sizeof(buf), 0, /*special*/ false);
    if (written >= 0) {
        out.append(buf, static_cast<size_t>(written));
        return;
    }
    std::vector<char> larger(static_cast<size_t>(-written));
    written = llama_token_to_piece(vocab, id, larger.data(),
                                   static_cast<int32_t>(larger.size()), 0, /*special*/ false);
    if (written < 0) {
        throw std::runtime_error("failed to render a token to text");
    }
    out.append(larger.data(), static_cast<size_t>(written));
}

// How many trailing bytes start a UTF-8 sequence that is not finished yet and so must be held
// back rather than handed over.
//
// A byte-level BPE vocabulary splits any character it has no whole token for into one token
// per byte, so a single generated token routinely carries half a character. Handing that half
// to Kotlin is not a transient glitch that the next piece repairs: each piece is decoded into
// its own String, so the half becomes a permanent replacement character and the other half
// becomes a second one.
static size_t incompleteUtf8Tail(const std::string &text) {
    const size_t size = text.size();
    for (size_t back = 1; back <= 4 && back <= size; ++back) {
        const auto lead = static_cast<unsigned char>(text[size - back]);
        if ((lead & 0xC0) == 0x80) {
            continue;  // a continuation byte: the sequence starts further back
        }
        size_t needed = 1;
        if ((lead & 0xE0) == 0xC0) {
            needed = 2;
        } else if ((lead & 0xF0) == 0xE0) {
            needed = 3;
        } else if ((lead & 0xF8) == 0xF0) {
            needed = 4;
        }
        // Fewer bytes present than the lead byte promises means unfinished. Everything else,
        // including a byte that is not a valid lead at all, passes straight through: holding
        // malformed bytes back forever would lose them outright, which is worse than showing
        // them once as a replacement character.
        return back < needed ? back : 0;
    }
    return 0;
}

// The inverse of grammarTriggerTypeName above. A switch is right here, unlike for the chat
// format names, because these strings are this file's own invention rather than llama.cpp's.
static common_grammar_trigger_type grammarTriggerTypeFromName(const std::string &name) {
    if (name == "token")        return COMMON_GRAMMAR_TRIGGER_TYPE_TOKEN;
    if (name == "word")         return COMMON_GRAMMAR_TRIGGER_TYPE_WORD;
    if (name == "pattern")      return COMMON_GRAMMAR_TRIGGER_TYPE_PATTERN;
    if (name == "pattern_full") return COMMON_GRAMMAR_TRIGGER_TYPE_PATTERN_FULL;
    throw std::invalid_argument("unknown grammar trigger type: " + name);
}

// Rebuilds sampling parameters from what nativeApplyTemplate produced, mirroring what
// llama.cpp's own server does with the same fields (tools/server/server-schema.cpp).
static common_params_sampling samplingFromApplied(const nlohmann::ordered_json &applied,
                                                  const llama_vocab            *vocab) {
    common_params_sampling sparams;

    const std::string grammar = applied.value("grammar", std::string());
    if (!grammar.empty()) {
        // Typed as a tool-call grammar because that is the only kind nativeApplyTemplate can
        // produce: it passes neither a json_schema nor a user grammar, so anything here came
        // from the template's tool declarations. The type is not decoration; it is what
        // decides whether the grammar sampler is advanced past the generation prompt already
        // sitting in the prompt (common/sampling.cpp).
        //
        // The empty case must leave the default-constructed value alone rather than build one:
        // common_grammar's two-argument constructor asserts on (type NONE, empty string), and
        // a GGML_ASSERT aborts the process rather than throwing something catchable.
        sparams.grammar = common_grammar(COMMON_GRAMMAR_TYPE_TOOL_CALLS, grammar);
    }
    sparams.grammar_lazy      = applied.value("grammar_lazy", false);
    sparams.generation_prompt = applied.value("generation_prompt", std::string());

    // The assistant's temperature and top-p, when it set them (nativeApplyTemplate copies them
    // in). Absent, the struct defaults stay: temp 0.8, top_p 0.95. The default sampler chain
    // already has a top-p and a temperature stage, so nothing else changes; a temperature of 0
    // or below makes the temperature stage keep only the likeliest token (greedy).
    if (applied.contains("temperature") && applied.at("temperature").is_number()) {
        sparams.temp = applied.at("temperature").get<float>();
    }
    if (applied.contains("top_p") && applied.at("top_p").is_number()) {
        sparams.top_p = applied.at("top_p").get<float>();
    }

    // Preserved tokens are resolved first: the trigger conversion below refuses a single-token
    // trigger word that is not in this set, exactly as the server does.
    if (applied.contains("preserved_tokens")) {
        for (const auto &entry : applied.at("preserved_tokens")) {
            const auto ids = common_tokenize(vocab, entry.get<std::string>(), false, true);
            if (ids.size() == 1) {
                sparams.preserved_tokens.insert(ids[0]);
            }
        }
    }

    if (applied.contains("grammar_triggers")) {
        for (const auto &entry : applied.at("grammar_triggers")) {
            common_grammar_trigger trigger;
            trigger.type  = grammarTriggerTypeFromName(entry.at("type").get<std::string>());
            trigger.value = entry.at("value").get<std::string>();
            if (trigger.type == COMMON_GRAMMAR_TRIGGER_TYPE_WORD) {
                const auto ids = common_tokenize(vocab, trigger.value, false, true);
                if (ids.size() == 1) {
                    // A trigger word that is exactly one token is matched by id instead, which
                    // is both cheaper and immune to the word tokenizing differently in
                    // context. This also fills in the trigger.token that the apply side cannot
                    // carry across, since it has no vocabulary to resolve it against.
                    if (sparams.preserved_tokens.count(ids[0]) == 0) {
                        throw std::runtime_error(
                                "grammar trigger word is not a preserved token: " + trigger.value);
                    }
                    trigger.type  = COMMON_GRAMMAR_TRIGGER_TYPE_TOKEN;
                    trigger.token = ids[0];
                }
            }
            sparams.grammar_triggers.push_back(std::move(trigger));
        }
    }

    if (sparams.grammar_lazy && sparams.grammar_triggers.empty()) {
        // A lazy grammar with no trigger never activates, so tool calling would run entirely
        // unconstrained while every visible sign said a grammar was in force. Fail loudly.
        throw std::runtime_error("lazy grammar has no triggers, so it would never activate");
    }

    // The thinking tags go to the sampler whenever the template reports an end tag, as the
    // server passes them (tools/server/server-common.cpp, server-schema.cpp). With a budget the
    // sampler forces the first end tag once the thinking has run that many tokens; without one
    // it still keeps a lazy tool grammar from firing on a trigger word inside the thinking. No
    // end tag, no budget: common_sampler_init only builds the budget sampler when it has both
    // a start and an end sequence.
    if (applied.contains("thinking_end_tags")) {
        for (const auto &entry : applied.at("thinking_end_tags")) {
            const std::string tag = entry.get<std::string>();
            if (!tag.empty()) {
                sparams.reasoning_budget_end.push_back(common_tokenize(vocab, tag, false, true));
            }
        }
    }
    const std::string startTag = applied.value("thinking_start_tag", std::string());
    if (!sparams.reasoning_budget_end.empty() && !startTag.empty()) {
        sparams.reasoning_budget_start  = common_tokenize(vocab, startTag, false, true);
        sparams.reasoning_budget_forced = sparams.reasoning_budget_end.front();
        sparams.reasoning_budget_tokens = applied.value("reasoning_budget_tokens", -1);
    } else {
        sparams.reasoning_budget_end.clear();
    }
    return sparams;
}

// The sampler's owner: every exit from runGeneration, including the throwing ones and a Kotlin
// sink that throws, runs the deleter.
using SamplerPtr = std::unique_ptr<common_sampler, void (*)(common_sampler *)>;

// How a generation ended, as nativeGenerate returns it. Kotlin's GenerationStop.fromNative reads
// these numbers, so the two lists change together.
static constexpr jint STOP_END_OF_REPLY = 0;  // the model ended its reply
static constexpr jint STOP_LENGTH       = 1;  // the token cap: the caller's, or the room left in the context
static constexpr jint STOP_STOPPED      = 2;  // the sink refused a token, a cancel arrived, or a failure

// What one generation cost, reported through TokenSink.onStats exactly once however
// runGeneration ends: a finished reply, a stop, a sink that threw, or a native failure. A Java
// exception already pending at that point (the sink's own, or the one a failure raised) is set
// aside for the call and raised again after it, since no other JNI call is legal while one is
// pending. Prompt time runs from the start of the prefill to its end, or to now if it never
// finished; decode time runs from the end of the prefill to now.
struct GenerationReport {
    JNIEnv   *env;
    jobject   sink;
    jmethodID onStats;
    int32_t   promptTokens   = 0;
    int32_t   reusedTokens   = 0;
    int32_t   decodedTokens  = 0;
    double    prefillStartMs = -1.0;
    double    decodeStartMs  = -1.0;

    GenerationReport(JNIEnv *env, jobject sink, jmethodID onStats)
        : env(env), sink(sink), onStats(onStats) {}
    GenerationReport(const GenerationReport &) = delete;
    GenerationReport &operator=(const GenerationReport &) = delete;

    ~GenerationReport() {
        const double endMs    = nowMs();
        const double promptMs = prefillStartMs < 0
                ? 0.0
                : (decodeStartMs < 0 ? endMs : decodeStartMs) - prefillStartMs;
        const double decodeMs = decodeStartMs < 0 ? 0.0 : endMs - decodeStartMs;

        jthrowable pending = env->ExceptionOccurred();
        if (pending != nullptr) {
            env->ExceptionClear();
        }
        env->CallVoidMethod(sink, onStats,
                            static_cast<jint>(promptTokens), static_cast<jint>(reusedTokens),
                            static_cast<jlong>(promptMs), static_cast<jint>(decodedTokens),
                            static_cast<jlong>(decodeMs));
        if (pending != nullptr) {
            if (env->ExceptionCheck()) {
                // The earlier exception is the one that says what went wrong; keep it.
                JNI_LOG("GEN stats: the sink threw while a failed generation was reported");
                env->ExceptionClear();
            }
            env->Throw(pending);
            env->DeleteLocalRef(pending);
        }
    }
};

// nativeGenerate's body, kept out of the JNI_GUARD macro so it can use any C++ syntax. Returns
// one of the STOP_ values; a failure raises a Java exception, and then the return value is never
// read.
static jint runGeneration(JNIEnv *env, jlong ctxHandle, jlong modelHandle, jbyteArray appliedIn,
                          jint maxTokens, jobject sink) {
    auto *gen   = reinterpret_cast<GenerationContext *>(ctxHandle);
    auto *model = reinterpret_cast<llama_model *>(modelHandle);
    if (gen == nullptr || gen->ctx == nullptr || model == nullptr) {
        throwJava(env, "context or model handle is null");
        return STOP_STOPPED;
    }
    if (sink == nullptr) {
        throwJava(env, "token sink is null");
        return STOP_STOPPED;
    }
    if (maxTokens <= 0) {
        throwJava(env, "maxTokens must be positive");
        return STOP_STOPPED;
    }

    llama_context     *ctx   = gen->ctx;
    const llama_vocab *vocab = llama_model_get_vocab(model);
    const double genT0 = nowMs();

    // Resolved by name at runtime (see the keep rules for TokenSink). Each lookup runs only if
    // the one before it succeeded: a failed GetMethodID has already raised NoSuchMethodError, and
    // no further lookup, nor a second exception, is allowed on top of a pending one.
    jclass    sinkCls    = env->GetObjectClass(sink);
    jmethodID onToken    = env->GetMethodID(sinkCls, "onToken", "([B)Z");
    jmethodID onProgress = onToken == nullptr ? nullptr : env->GetMethodID(sinkCls, "onProgress", "(II)V");
    jmethodID onStats    = onProgress == nullptr ? nullptr : env->GetMethodID(sinkCls, "onStats", "(IIJIJ)V");
    env->DeleteLocalRef(sinkCls);
    if (onStats == nullptr) {
        return STOP_STOPPED;
    }
    GenerationReport report(env, sink, onStats);

    const nlohmann::ordered_json applied =
            nlohmann::ordered_json::parse(byteArrayToUtf8(env, appliedIn));
    const std::string prompt = applied.at("prompt").get<std::string>();

    // The flag is NOT cleared here: a Stop that arrived after the Kotlin runtime took its
    // lock but before this point would be lost. The runtime clears a stale flag through
    // nativeResetCancel before it decides to start, under the same lock.

    std::vector<llama_token> tokens(prompt.size() + 64);
    int32_t nPrompt = llama_tokenize(
            vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
            tokens.data(), static_cast<int32_t>(tokens.size()),
            /*add_special*/ true, /*parse_special*/ true);
    if (nPrompt < 0) {
        tokens.resize(static_cast<size_t>(-nPrompt));
        nPrompt = llama_tokenize(
                vocab, prompt.c_str(), static_cast<int32_t>(prompt.size()),
                tokens.data(), static_cast<int32_t>(tokens.size()), true, true);
    }
    if (nPrompt <= 0) {
        throwJava(env, "prompt tokenization failed");
        return STOP_STOPPED;
    }
    tokens.resize(static_cast<size_t>(nPrompt));
    report.promptTokens = nPrompt;

    // The reply can only use the room the prompt leaves in the context. Allowed to run past it,
    // a long reply failed mid-sentence with "ran out of context while generating" and the whole
    // turn was lost; capped here, it ends as a length stop like one that reached the caller's own
    // cap. At least one token, so a prompt that leaves no room still goes to the prefill below,
    // which either fits it or reports that it does not fit.
    const int64_t room = static_cast<int64_t>(llama_n_ctx(ctx)) - nPrompt - 1;
    const jint    cap  = static_cast<jint>(std::max<int64_t>(1, std::min<int64_t>(maxTokens, room)));
    JNI_LOG("GEN start: nPrompt=%d n_ctx=%u n_batch=%d maxTokens=%d cap=%d", nPrompt, llama_n_ctx(ctx), (int) llama_n_batch(ctx), (int) maxTokens, (int) cap);

    // Built before the prefill, not after, so an unusable grammar costs nothing: the check
    // that a lazy grammar has triggers is cheap and the prefill it would otherwise follow
    // is the single most expensive thing here.
    common_params_sampling sparams = samplingFromApplied(applied, vocab);
    // common_sampler_init takes its params by non-const reference and may adjust them, so
    // sparams above is a mutable local rather than a temporary.
    SamplerPtr smpl(common_sampler_init(model, sparams), &common_sampler_free);
    if (!smpl) {
        throwJava(env, "failed to initialise the sampler");
        return STOP_STOPPED;
    }
    JNI_LOG("GEN opts: temp=%.2f top_k=%d top_p=%.2f grammar=%s triggers=%zu thinking_budget=%d", sparams.temp, (int) sparams.top_k, sparams.top_p, sparams.grammar.empty() ? "none" : "PRESENT", sparams.grammar_triggers.size(), (int) sparams.reasoning_budget_tokens);

    // The prompt already carries the whole history, and llama_batch_get_one continues where
    // the previous decode left off, so the cache must be trimmed back to whatever prefix
    // this prompt shares with the previous one before prefilling the rest. Dropping only
    // the unshared tail keeps the rest of the KV cache valid because those entries carry
    // the same tokens at the same positions the new prompt gives them.
    llama_memory_t mem = llama_get_memory(ctx);
    size_t common = 0;
    {
        const size_t n = std::min(gen->cachedTokens.size(), tokens.size());
        while (common < n && gen->cachedTokens[common] == tokens[common]) {
            ++common;
        }
    }
    // A fully shared prompt still needs one decode: the sampler reads logits produced by
    // this call, so re-evaluate the final shared token rather than reuse logits the
    // previous generation left behind.
    if (common > 0 && common == tokens.size()) {
        --common;
    }
    // Hybrid (attention + recurrent) memories cannot remove an arbitrary partial range:
    // seq_rm returns false WITHOUT mutating when the recurrent half cannot be trimmed,
    // and this call site previously ignored that result. The stale tail would then stay
    // in the cache while the new prompt is appended after it - silently wrong output
    // from the second turn on. Fall back to a full clear + re-prefill whenever partial
    // removal is unsupported.
    if (common == 0 || !llama_memory_seq_rm(mem, 0, static_cast<llama_pos>(common), -1)) {
        llama_memory_clear(mem, /*data*/ true);
        common = 0;
    }
    gen->cachedTokens.clear();
    report.reusedTokens = static_cast<int32_t>(common);

    // Prefill in n_batch-sized slices. Handing llama_decode more tokens than n_batch is not
    // an error return, it is GGML_ASSERT(n_tokens_all <= cparams.n_batch) in
    // llama_context::decode, which aborts the process; and any real chat prompt carrying a
    // system prompt and tool schemas is longer than the planner's batch. llama_batch_get_one
    // tracks positions itself, so consecutive calls continue the same sequence, and with a
    // null logits array only the final token of each slice is an output.
    const int32_t batchSize = static_cast<int32_t>(llama_n_batch(ctx));
    const double prefillT0 = nowMs();
    report.prefillStartMs = prefillT0;
    for (int32_t start = static_cast<int32_t>(common); start < nPrompt; start += batchSize) {
        // Checked before the first decode as well as between slices, so a cancel that
        // lands in the window between tokenizing and decoding is honoured instead of
        // being read only after a full prefill has already run.
        if (gen->cancelled.load(std::memory_order_relaxed)) {
            return STOP_STOPPED;
        }
        const int32_t count = std::min(batchSize, nPrompt - start);
        const int32_t rc = llama_decode(ctx, llama_batch_get_one(tokens.data() + start, count));
        if (rc != 0) {
            // A cancel that lands mid-decode comes back as rc 2 from the abort callback.
            // That is the caller getting what it asked for, not a failure.
            if (gen->cancelled.load(std::memory_order_relaxed)) {
                return STOP_STOPPED;
            }
            if (rc == 1) {
                // The token count is worth saying: the caller planned the context from the
                // model's metadata and a byte estimate of the prompt, so the useful
                // question when this fires is by how much that estimate was off.
                throwJava(env, ("prompt does not fit the context: " +
                                std::to_string(nPrompt) + " tokens").c_str());
            } else {
                throwJava(env, "failed to evaluate the prompt");
            }
            return STOP_STOPPED;
        }
        // A long prompt takes minutes to read and produces no token meanwhile; each slice is
        // the progress the caller's stall watchdog is fed from. done counts the prompt tokens
        // now in the cache, reused ones included.
        env->CallVoidMethod(sink, onProgress, static_cast<jint>(start + count), static_cast<jint>(nPrompt));
        if (env->ExceptionCheck()) {
            return STOP_STOPPED;
        }
    }
    report.decodeStartMs = nowMs();

    gen->cachedTokens.assign(tokens.begin(), tokens.end());
    JNI_LOG("PREFILL done: %d/%d eval in %.1f ms (%.1f t/s), reused %d", nPrompt - (int) common, nPrompt, nowMs() - prefillT0, (nowMs() - prefillT0) > 0 ? (nPrompt - (int) common) * 1000.0 / (nowMs() - prefillT0) : 0.0, (int) common);

    std::string pending;  // bytes held back because they are mid-character
    bool        stopped    = false;
    // Running out of the loop below means the cap ended the reply; every other way out says so.
    jint        stopReason = STOP_LENGTH;

    for (jint i = 0; i < cap; i++) {
        const llama_token id = common_sampler_sample(smpl.get(), ctx, -1);
        if (llama_vocab_is_eog(vocab, id)) {
            stopReason = STOP_END_OF_REPLY;
            break;
        }
        common_sampler_accept(smpl.get(), id, /*is_generated*/ true);
        report.decodedTokens = i + 1;

        appendPiece(vocab, id, pending);
        const size_t hold = incompleteUtf8Tail(pending);
        if (pending.size() > hold) {
            jbyteArray piece = utf8ToByteArray(env, pending.substr(0, pending.size() - hold));
            pending.erase(0, pending.size() - hold);
            if (piece == nullptr) {
                throwJava(env, "failed to allocate a token buffer");
                return STOP_STOPPED;
            }
            const jboolean keepGoing = env->CallBooleanMethod(sink, onToken, piece);
            env->DeleteLocalRef(piece);
            if (env->ExceptionCheck()) {
                // The sink threw. Its exception is the one the caller should see and no
                // further JNI call is legal while one is pending, so leave it there and
                // unwind; the sampler is still freed on the way out.
                return STOP_STOPPED;
            }
            if (keepGoing == JNI_FALSE) {
                stopped    = true;
                stopReason = STOP_STOPPED;
                break;
            }
        }

        if (gen->cancelled.load(std::memory_order_relaxed)) {
            stopped    = true;
            stopReason = STOP_STOPPED;
            break;
        }
        if (i + 1 >= cap) {
            // Nothing would ever be sampled from this decode, and it is the one most likely
            // to be the token that exhausts the KV cache. Skip it.
            break;
        }

        llama_token next = id;
        const double d0 = nowMs();
        const int32_t rc = llama_decode(ctx, llama_batch_get_one(&next, 1));
        if (i < 3 || (i % 8) == 7) {
            JNI_LOG("DEC i=%d decode=%.1fms elapsed=%.0fms", (int) i, nowMs() - d0, nowMs() - genT0);
        }
        if (rc != 0) {
            if (gen->cancelled.load(std::memory_order_relaxed)) {
                stopped    = true;
                stopReason = STOP_STOPPED;
                break;
            }
            throwJava(env, rc == 1
                    ? "ran out of context while generating"
                    : "failed to evaluate a generated token");
            return STOP_STOPPED;
        }
        // The KV entry this decode just wrote is the token itself; recording it keeps
        // cachedTokens a position-exact description of the cache even across a cancel.
        gen->cachedTokens.push_back(id);
    }

    JNI_LOG("GEN finished: tokens=%d stop=%d total=%.0fms", (int) report.decodedTokens, (int) stopReason, nowMs() - genT0);

    // Bytes can only be left here if generation ended mid-character, which hitting
    // the cap can do. They are handed over rather than dropped: an incomplete character
    // surfaces as a visible replacement character, whereas dropping it loses text with no
    // sign that anything went missing. Not flushed after a stop, since the caller has
    // already said it wants nothing more.
    if (!stopped && !pending.empty()) {
        jbyteArray tail = utf8ToByteArray(env, pending);
        if (tail != nullptr) {
            env->CallBooleanMethod(sink, onToken, tail);
            env->DeleteLocalRef(tail);
        }
    }
    return stopReason;
}

extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_llamacpp_LlamaCppJni_nativeGenerate(
        JNIEnv *env, jobject, jlong ctxHandle, jlong modelHandle, jbyteArray appliedIn,
        jint maxTokens, jobject sink) {
    JNI_GUARD(env, STOP_STOPPED, {
        return runGeneration(env, ctxHandle, modelHandle, appliedIn, maxTokens, sink);
    })
}

// The reverse of common_chat_format_name, derived from that function rather than hand-written,
// so a llama.cpp bump that renames or reorders a format produces a visible miss here instead of
// a switch that still compiles and now maps the wrong way. COMMON_CHAT_FORMAT_COUNT is the
// enum's own sentinel (common/chat.h).
static common_chat_format formatFromName(const std::string &name) {
    for (int i = 0; i < COMMON_CHAT_FORMAT_COUNT; ++i) {
        const auto format = static_cast<common_chat_format>(i);
        if (name == common_chat_format_name(format)) {
            return format;
        }
    }
    throw std::invalid_argument("unknown chat format: " + name);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_me_rerere_llamacpp_LlamaCppJni_nativeParseChat(
        JNIEnv *env, jobject, jbyteArray textIn, jboolean isPartial, jbyteArray appliedIn) {
    JNI_GUARD(env, nullptr, {
        // Both directions are bytes for the same reason nativeApplyTemplate's are: this is
        // model-generated text going in and text plus tool arguments coming back, and a jstring
        // would put Modified UTF-8 on a boundary that standard UTF-8 has to cross.
        const std::string            text    = byteArrayToUtf8(env, textIn);
        const nlohmann::ordered_json applied =
                nlohmann::ordered_json::parse(byteArrayToUtf8(env, appliedIn));

        common_chat_parser_params params;
        params.format            = formatFromName(applied.at("format").get<std::string>());
        // Prepended to the text before parsing, because most of the parsers the template layer
        // builds open by matching the generation prompt as a literal.
        params.generation_prompt = applied.value("generation_prompt", std::string());

        const std::string parser = applied.value("parser", std::string());
        if (parser.empty()) {
            // common_chat_parse substitutes a content-only parser for an empty one instead of
            // failing, so an applied-template blob that lost this field would keep returning
            // believable text with every tool call quietly gone. Refuse it here instead.
            throw std::runtime_error("applied template carries no parser");
        }
        params.parser.load(parser);

        const common_chat_msg msg = common_chat_parse(text, isPartial == JNI_TRUE, params);
        return utf8ToByteArray(env, msg.to_json_oaicompat().dump());
    })
}
