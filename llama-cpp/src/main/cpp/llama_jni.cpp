#include <jni.h>
#include <algorithm>
#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <list>
#include <memory>
#include <mutex>
#include <sstream>
#include <string>
#include <vector>

#include "llama.h"
#include "llama-cpp.h"
#include "ggml-backend.h"
#include "ggml-cpu.h"
#include "build-info.h"
#include "jni_util.h"
#include "prompt_start.h"
#include "json.h"
#include "common.h"
#include "chat.h"
#include "fit.h"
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

// The parser the template layer built for one request, kept here from nativeApplyTemplate to
// nativeParseChat. llama.cpp no longer serializes a parser (common_peg_arena lost save and load
// after b11200), so the applied blob carries this entry's id in "parser" instead of the parser.
// The model is kept for its vocabulary: a reply is tokenized before it is parsed, because the
// parsers some templates get match special tokens such as <think> and <tool_call> by id and never
// in plain text: the Qwen3-Coder one (which LFM3's and Qwen3.5's templates get), Gemma 4's and
// gpt-oss's among them.
struct KeptParser {
    const llama_model        *model;
    common_chat_parser_params params;
};

// Most recently used last, and bounded, since nothing tells native code when Kotlin lets go of a
// blob: a reply being streamed parses on every token and so stays at the back, while the templates
// a prompt fit tried and dropped age out (a fit applies a few per request, and nothing applies one
// while a generation holds the Kotlin runtime). nativeFreeModel drops its model's entries under
// the same lock that a parse holds while it tokenizes, so the vocabulary is never freed under a
// parse.
static std::mutex g_parserMutex;
static std::list<std::pair<std::string, std::shared_ptr<const KeptParser>>> g_parsers;
static uint64_t g_parsersKept = 0;
static constexpr size_t KEPT_PARSERS_MAX = 8;

// Moves applied's parser into the registry and returns the id the blob carries for it.
static std::string keepParser(const llama_model *model, common_chat_params &applied) {
    auto kept = std::make_shared<KeptParser>();
    kept->model         = model;
    kept->params.format = applied.format;
    kept->params.parser = std::move(applied.parser);
    // Prepended to the reply before parsing, because most of the parsers the template layer builds
    // open by matching the generation prompt. Tokenized as llama.cpp's own chat session does it.
    kept->params.generation_prompt =
            common_chat_input_tokenize(llama_model_get_vocab(model), applied.generation_prompt);

    std::lock_guard<std::mutex> lock(g_parserMutex);
    std::string id = std::to_string(++g_parsersKept);
    g_parsers.emplace_back(id, std::move(kept));
    while (g_parsers.size() > KEPT_PARSERS_MAX) {
        g_parsers.pop_front();
    }
    return id;
}

static void dropParsersOf(const llama_model *model) {
    std::lock_guard<std::mutex> lock(g_parserMutex);
    g_parsers.remove_if([model](const auto &entry) { return entry.second->model == model; });
}

// Parses text with the parser kept under id, tokenized with that parser's model.
static common_chat_msg parseWithKeptParser(const std::string &id, const std::string &text, bool isPartial) {
    if (id.empty()) {
        // common_chat_parse substitutes a content-only parser for an empty one instead of
        // failing, so an applied-template blob that lost its parser would keep returning
        // believable text with every tool call quietly gone. Refuse it here instead.
        throw std::runtime_error("applied template carries no parser");
    }
    std::shared_ptr<const KeptParser> kept;
    common_chat_input input;
    {
        std::lock_guard<std::mutex> lock(g_parserMutex);
        const auto it = std::find_if(g_parsers.begin(), g_parsers.end(),
                                     [&id](const auto &entry) { return entry.first == id; });
        if (it == g_parsers.end()) {
            throw std::runtime_error(
                    "the parser of this applied template is gone (its model was unloaded, or "
                    "too many templates were applied since): apply the template again");
        }
        g_parsers.splice(g_parsers.end(), g_parsers, it);
        kept  = it->second;
        input = common_chat_input_tokenize(llama_model_get_vocab(kept->model), text);
    }
    return common_chat_parse(input, isPartial, kept->params);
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

// One of the CPU backend's own functions, by name. With GGML_BACKEND_DL the CPU backend is a
// library ggml opened at run time and nothing here links against it, so its threadpool calls are
// reached through its registry entry, as llama.cpp's common_threadpools does. Null when the CPU
// backend is not registered yet or does not export name.
template <typename Fn>
static Fn *cpuBackendFunction(const char *name) {
    std::lock_guard<std::mutex> lock(g_backendMutex);
    ggml_backend_dev_t dev = ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU);
    if (dev == nullptr) {
        return nullptr;
    }
    ggml_backend_reg_t reg = ggml_backend_dev_backend_reg(dev);
    if (reg == nullptr) {
        return nullptr;
    }
    return reinterpret_cast<Fn *>(ggml_backend_reg_get_proc_address(reg, name));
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

// The settings every model load uses. nativeMeasureMemory's dry run starts from the same ones, so
// the figure it measures is the one a load then takes: the weights the CPU backend repacks into
// its own layout (use_extra_bufts, on by default) count at their repacked size.
static llama_model_params productionModelParams() {
    llama_model_params params = llama_model_default_params();
    // CPU only for now; the spec keeps GPU offload behind a CMake option.
    params.n_gpu_layers = 0;
    // Default params already select mmap; set it explicitly since the field this
    // used to be (a plain use_mmap bool) was replaced by this enum in b10228.
    params.load_mode = LLAMA_LOAD_MODE_MMAP;
    return params;
}

// The settings every context is created with, shared with nativeMeasureMemory's dry run for the
// same reason as productionModelParams. fullWindow comes from windowKeptWhole.
static llama_context_params productionContextParams(bool fullWindow, int nCtx, int nBatch, int nUBatch,
                                                    ggml_type typeK, ggml_type typeV, int nThreads) {
    llama_context_params params = llama_context_default_params();
    params.n_ctx           = static_cast<uint32_t>(nCtx);
    params.n_batch         = static_cast<uint32_t>(nBatch);
    params.n_ubatch        = static_cast<uint32_t>(nUBatch);
    params.n_threads       = nThreads;
    params.n_threads_batch = nThreads;
    params.type_k          = typeK;
    params.type_v          = typeV;
    // A sliding-window layer reads only its last window, so its cache holds that window and one
    // batch instead of the whole context: Spark-X2.6's cache at 16K is then under a third of the
    // full-size one. The cells before the window are overwritten as the context fills, so a later
    // prompt that shares less than the cache holds starts from a checkpoint (PromptCheckpoints),
    // which nativeGenerate keeps for such a model. The dry run takes the same setting, so the
    // planner sizes the smaller cache.
    params.swa_full        = fullWindow;
    return params;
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

    llama_model_params params = productionModelParams();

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
        dropParsersOf(model);
        prompt_start::probeMemo().forget(llama_model_get_vocab(model));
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

// Whether model's window cache stays full-size, holding the whole context: for a model without a
// window it has no window cache and llama.cpp's default stands; with checkpoints off it stays
// whole, as before checkpoints, since nothing could save what a cache cut to its window would
// lose; for one whose window state could not fit the checkpoints' cap, PromptCheckpoints
// .keepsWindowWhole says so from the model's shape, for the same reason. The real context and the
// dry run both ask, so they agree. False with a Java exception pending when the policy could not
// be asked.
static bool windowKeptWhole(JNIEnv *env, const llama_model *model, bool checkpoints, bool &fullWindow) {
    const int32_t window = llama_model_n_swa(model);
    fullWindow = true;
    if (window <= 0 || !checkpoints) {
        return true;
    }
    jclass cls = env->FindClass("me/rerere/llamacpp/PromptCheckpoints");
    if (cls == nullptr) {
        return false;
    }
    const jmethodID keepsWhole = env->GetStaticMethodID(cls, "keepsWindowWholeForNative", "(IIIIIII)Z");
    if (keepsWhole == nullptr) {
        env->DeleteLocalRef(cls);
        return false;
    }
    const jboolean answer = env->CallStaticBooleanMethod(
            cls, keepsWhole, static_cast<jint>(window), static_cast<jint>(llama_model_n_layer(model)),
            static_cast<jint>(llama_model_n_embd(model)), static_cast<jint>(llama_model_n_head(model)),
            static_cast<jint>(llama_model_n_head_kv(model)),
            static_cast<jint>(metaInt(model, "attention.key_length", 0)),
            static_cast<jint>(metaInt(model, "attention.value_length", 0)));
    env->DeleteLocalRef(cls);
    if (env->ExceptionCheck()) {
        return false;
    }
    fullWindow = answer == JNI_TRUE;
    return true;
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
        const int nHeadKv   = llama_model_n_head_kv(model);
        const int nHeadCnt  = llama_model_n_head(model);
        const int slidingWindow = llama_model_n_swa(model);

        // Head dims are declared on newer models and derivable on older ones. There is no
        // typed accessor for them, so read the metadata key directly. The nEmbd / nHeadCnt
        // fallback only holds without grouped-query attention (nHeadKv == nHeadCnt); with
        // GQA, such as Qwen3, Gemma 3, and several Llama derivatives, that ratio is simply
        // wrong, so a missing value stays 0 there rather than a plausible-looking wrong one.
        int headK = metaInt(model, "attention.key_length", 0);
        int headV = metaInt(model, "attention.value_length", 0);
        if (headK == 0 && nHeadCnt > 0 && nHeadKv == nHeadCnt) {
            headK = nEmbd / nHeadCnt;
        }
        if (headV == 0 && nHeadCnt > 0 && nHeadKv == nHeadCnt) {
            headV = nEmbd / nHeadCnt;
        }

        const llama_vocab *vocab = llama_model_get_vocab(model);

        JNI_LOG("MODELINFO: layers=%d embd=%d headCnt=%d headKv=%d headK=%d headV=%d ctxTrain=%d weights=%lld",
                nLayers, nEmbd, nHeadCnt, nHeadKv, headK, headV, nCtxTrain,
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

// prompt in tokens, tokenized exactly as runGeneration tokenizes it (special tokens added and
// parsed), so its real size can be checked against the context before a long read. Empty when it
// cannot be tokenized.
static std::vector<llama_token> promptTokensOf(const llama_vocab *vocab, const std::string &prompt) {
    if (prompt.size() > static_cast<size_t>(std::numeric_limits<int32_t>::max() / 2)) {
        return {};
    }
    try {
        return common_tokenize(vocab, prompt, /*add_special*/ true, /*parse_special*/ true);
    } catch (const std::exception &e) {
        JNI_LOG("APPLY_TEMPLATE: the prompt could not be tokenized: %s", e.what());
        return {};
    }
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
            inputs.tool_choice = common_chat_tool_choice_parse_oaicompat(request.at("tool_choice"), inputs.tools);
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

        common_chat_params params = common_chat_templates_apply(tmpls.get(), inputs);
        // The rendered prompt comes in parts that mark which text came from the messages. Joined,
        // it is the prompt runGeneration tokenizes, with special tokens parsed throughout, the
        // messages' own text included.
        const std::string prompt = params.prompt.str();

        nlohmann::ordered_json out;
        out["prompt"]             = prompt;
        // The prompt's real size in tokens, so the provider can trim the history to the context
        // by count rather than by a bytes-per-token guess. Left out when it cannot be counted.
        const llama_vocab *vocab = llama_model_get_vocab(model);
        const std::vector<llama_token> promptIds = promptTokensOf(vocab, prompt);
        const int32_t promptTokens = promptIds.empty() ? -1 : static_cast<int32_t>(promptIds.size());
        if (promptTokens >= 0) {
            out["prompt_tokens"] = promptTokens;
        }
        // Where the part every chat of this assistant shares ends (sharedStartOf), and a checksum of
        // its tokens: the saved start a chat loads is keyed by them (PromptStarts), and the prompt is
        // checkpointed there. Only for a request that asks ("shared_start", a chat's): a helper's or
        // a speed test's pays no probe. 0 and no checksum otherwise, and for a prompt with no user
        // message.
        const double probeT0 = nowMs();
        std::string probeFailure;
        const bool wantsStart = request.contains("shared_start") && request.at("shared_start").is_boolean() &&
                                request.at("shared_start").get<bool>();
        const int32_t sharedStart = wantsStart
                ? prompt_start::sharedStartOf(tmpls.get(), inputs, vocab, promptIds, probeFailure)
                : 0;
        if (!probeFailure.empty()) {
            JNI_LOG("SHARED START: %s", probeFailure.c_str());
        }
        out["shared_start_tokens"] = sharedStart;
        if (sharedStart > 0) {
            out["shared_start_hash"] = prompt_start::startHashOf(promptIds, static_cast<size_t>(sharedStart));
        }
        const double probeMs = nowMs() - probeT0;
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

        // The sampling settings, the assistant's own or the model's defaults, carried through for
        // samplingFromApplied. Only a number is copied (top_k only a whole one); an absent or
        // non-numeric value leaves the key out, and the sampler then keeps llama.cpp's defaults
        // (temperature 0.8, top_p 0.95, top_k 40, repeat_penalty 1.0, which is off).
        if (request.contains("temperature") && request.at("temperature").is_number()) {
            out["temperature"] = request.at("temperature").get<double>();
        }
        if (request.contains("top_p") && request.at("top_p").is_number()) {
            out["top_p"] = request.at("top_p").get<double>();
        }
        if (request.contains("top_k") && request.at("top_k").is_number_integer()) {
            out["top_k"] = request.at("top_k").get<int32_t>();
        }
        if (request.contains("repeat_penalty") && request.at("repeat_penalty").is_number()) {
            out["repeat_penalty"] = request.at("repeat_penalty").get<double>();
        }

        // The text each message of this template starts with, by role, so nativeGenerate can find
        // where the first and the last user message start and checkpoint the prompt there
        // (PromptCheckpoints): a prompt with older turns trimmed or edited reads again from the
        // end of the system prompt, and an edit of the last message from that message on. Empty
        // for a template llama.cpp has no delimiters for, and the prompt is then checkpointed
        // near its end only.
        nlohmann::ordered_json delimiters = nlohmann::ordered_json::array();
        for (const auto &delimiter : params.message_delimiters.delimiters) {
            delimiters.push_back({
                {"role",      common_chat_role_to_string(delimiter.role)},
                {"delimiter", delimiter.delimiter},
            });
        }
        out["message_delimiters"] = delimiters;

        // The id of the parser the template layer built for this exact request, kept natively
        // (see KeptParser). That parser is the whole of what reading the response back needs:
        // common_chat_parse does NOT dispatch on "format" above, it parses with
        // common_chat_parser_params::parser and quietly substitutes a content-only parser when
        // that is empty, which returns plausible text with every tool call missing.
        out["parser"]             = keepParser(model, params);

        // trigger.token (for a COMMON_GRAMMAR_TRIGGER_TYPE_TOKEN trigger) is not carried across:
        // every construction site (common/chat-auto-parser-generator.cpp, common/parsers/) builds
        // a "word" or "pattern" trigger today, so nothing is lost, but a future "token" trigger
        // would serialize with an empty value and never fire.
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
        JNI_LOG("APPLY_TEMPLATE: %.1f ms (prompt=%zu bytes, %d tokens, shared start %d found in %.1f ms)",
                nowMs() - t0, prompt.size(), (int) promptTokens, (int) sharedStart, probeMs);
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

// A dry run of a load: the model at path and a context of nCtx tokens, made from the same
// settings loadModel and nativeCreateContext use but with no_alloc, so nothing is allocated and
// no weight is read. Returns, as JSON, what the load would hold in memory, summed over every
// buffer common_memory_breakdown_rows reports (the weights as loaded, repacked copies included;
// the cache; the compute buffers), and the facts the planner keys on. checkpointsIn is the same
// switch nativeCreateContext takes, since it decides the window cache's size. Null when the file
// does not load or the context cannot be made; the log says which.
//
// common_fit_measure runs the same dry run, but it swaps llama.cpp's process-wide logger for its
// duration, and a generation on another model may log meanwhile: this one leaves it alone.
extern "C" JNIEXPORT jstring JNICALL
Java_me_rerere_llamacpp_LlamaCppJni_nativeMeasureMemory(
        JNIEnv *env, jobject, jstring pathIn, jint nCtx, jint nBatch, jint nUBatch,
        jstring cacheKIn, jstring cacheVIn, jboolean checkpointsIn) {
    JNI_GUARD(env, nullptr, {
        if (!backendsRegistered()) {
            throwJava(env, "no ggml backend is registered: call LlamaCppJni.loadBackends("
                           "applicationInfo.nativeLibraryDir) before measuring a model");
            return nullptr;
        }
        if (nCtx <= 0 || nBatch <= 0 || nUBatch <= 0) {
            throwJava(env, "context and batch sizes must all be positive");
            return nullptr;
        }
        llama_backend_init();
        const std::string path = jstringToUtf8(env, pathIn);
        const ggml_type typeK = cacheTypeFromId(jstringToUtf8(env, cacheKIn));
        const ggml_type typeV = cacheTypeFromId(jstringToUtf8(env, cacheVIn));
        const double t0 = nowMs();

        llama_model_params mparams = productionModelParams();
        mparams.no_alloc = true;
        // The loader cannot map a file it does not read, so a dry run asks for no mapping, as
        // common_fit_measure does. The buffer types, and so the sizes, are the ones a mapped load
        // gets: the loader decides them before it looks at the load mode.
        mparams.load_mode = LLAMA_LOAD_MODE_NONE;
        const llama_model_ptr model(llama_model_load_from_file(path.c_str(), mparams));
        if (!model) {
            JNI_LOG("MEASURE: %s does not load", path.c_str());
            return nullptr;
        }
        bool fullWindow = true;
        if (!windowKeptWhole(env, model.get(), checkpointsIn == JNI_TRUE, fullWindow)) {
            return nullptr;
        }
        const llama_context_params cparams = productionContextParams(
                fullWindow, nCtx, nBatch, nUBatch, typeK, typeV, GGML_DEFAULT_N_THREADS);
        const llama_context_ptr ctx(llama_init_from_model(model.get(), cparams));
        if (!ctx) {
            JNI_LOG("MEASURE: %s takes no context of %d tokens with a %s cache", path.c_str(),
                    (int) nCtx, ggml_type_name(typeK));
            return nullptr;
        }

        size_t weights = 0;
        size_t cache   = 0;
        size_t compute = 0;
        for (const common_memory_breakdown_row &row : common_memory_breakdown_rows(ctx.get())) {
            weights += row.model;
            cache   += row.context;
            compute += row.compute;
        }
        char arch[128] = {0};
        llama_model_meta_val_str(model.get(), "general.architecture", arch, sizeof(arch));

        nlohmann::ordered_json out;
        out["n_ctx"]          = llama_n_ctx(ctx.get());
        out["weights_bytes"]  = weights;
        out["cache_bytes"]    = cache;
        out["compute_bytes"]  = compute;
        out["n_ctx_train"]    = llama_model_n_ctx_train(model.get());
        out["sliding_window"] = llama_model_n_swa(model.get());
        out["recurrent"]      = llama_model_is_recurrent(model.get()) || llama_model_is_hybrid(model.get());
        out["architecture"]   = std::string(arch);
        JNI_LOG("MEASURE: %s n_ctx=%d %s weights=%zu cache=%zu compute=%zu fullWindow=%d in %.0f ms", arch,
                (int) nCtx, ggml_type_name(typeK), weights, cache, compute, fullWindow ? 1 : 0, nowMs() - t0);
        return env->NewStringUTF(out.dump().c_str());
    })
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
    // for; appended to as prompt slices are read and tokens decoded, so it stays exact even
    // through a cancel. It never claims more than the cache holds; what the cache can still serve
    // of it, the next generation checks (PromptCheckpoints.reuse).
    std::vector<llama_token> cachedTokens;

    // Whether prompts are checkpointed: the cache cannot be cut back at any position, because it
    // has a recurrent part (common_context_can_seq_rm says FULL), or a sliding window whose cache
    // keeps only its last window. Asked once, when the context is made.
    bool usesCheckpoints = false;

    // The window a state may start inside of and still serve the token after it
    // (PromptCheckpoints.reuse): a plain sliding-window model's window, 0 where a recurrent part
    // means the state must end right before that token.
    int32_t nSwaReuse = 0;

    // The parts of the cache that cannot be cut back (a window's cells, a recurrent state), saved
    // at points of the prompts read, fewest tokens first. They live as long as the context, so an
    // unload, a model change and a new context all drop them, and they are dropped whenever the
    // cache is cleared.
    std::vector<common_prompt_checkpoint> checkpoints;

    // The settings that shape what the cache holds for each token, as nativeStateSettings reports
    // them: a saved prompt start is keyed by them, so a state saved under others is never loaded.
    std::string stateSettings;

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
        jstring cacheKIn, jstring cacheVIn, jint nThreads, jboolean checkpointsIn) {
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

        // With checkpoints off nothing is checkpointed and a window's cache holds the whole
        // context: the behaviour before checkpoints, for a model they do not suit.
        const bool checkpoints = checkpointsIn == JNI_TRUE;
        bool fullWindow = true;
        if (!windowKeptWhole(env, model, checkpoints, fullWindow)) {
            return 0L;
        }
        const llama_context_params params = productionContextParams(
                fullWindow, nCtx, nBatch, nUBatch,
                cacheTypeFromId(jstringToUtf8(env, cacheKIn)),
                cacheTypeFromId(jstringToUtf8(env, cacheVIn)),
                nThreads);

        auto gen = std::make_unique<GenerationContext>();
        gen->ctx = llama_init_from_model(model, params);
        if (gen->ctx == nullptr) {
            throwJava(env, "failed to create context; the planned size may not fit memory");
            return 0L;
        }
        // Asked once, here: the check decodes two tokens and clears the cache. It runs before a
        // threadpool is attached, on ggml's own threads, which leave the calling thread's
        // placement alone (see nativeCreateThreadpool). RS (a recurrent state with rollback
        // snapshots) never comes back here, since no context asks for snapshots; llama.cpp's
        // server checkpoints it as well. A window cache kept full-size is cut anywhere.
        const common_context_seq_rm_type seqRm = common_context_can_seq_rm(gen->ctx);
        const int32_t window = llama_model_n_swa(model);
        gen->usesCheckpoints = checkpoints &&
                               (seqRm == COMMON_CONTEXT_SEQ_RM_TYPE_FULL ||
                                seqRm == COMMON_CONTEXT_SEQ_RM_TYPE_RS ||
                                (seqRm == COMMON_CONTEXT_SEQ_RM_TYPE_PART && window > 0 && !fullWindow));
        gen->nSwaReuse = llama_model_is_recurrent(model) || llama_model_is_hybrid(model) ? 0 : window;
        // The context's size is left out: a sequence's saved cells load into any cache that has room
        // for them (llama_kv_cache::state_read_data places them by the cache's own size and refuses
        // more than it holds), so a start saved at one planned size serves the others. What the
        // size does decide is the side of the trained context a long-context RoPE's factors come from
        // (llama_model::get_rope_factors: n_ctx_seq above rope.scaling.original_context_length takes
        // the long ones), which the cached keys were rotated with: that side is kept. The
        // flash-attention mode is the one asked for: llama.cpp resolves it from the model, the
        // backend and these same settings, and exposes no way to read the result back; one that came
        // out otherwise lays V out otherwise, which a load refuses cleanly.
        const int32_t ropeOriginal = metaInt(model, "rope.scaling.original_context_length", llama_model_n_ctx_train(model));
        std::ostringstream settings;
        settings << "rope_ctx=" << (static_cast<int64_t>(llama_n_ctx_seq(gen->ctx)) > ropeOriginal ? "long" : "short")
                 << ";type_k=" << ggml_type_name(params.type_k)
                 << ";type_v=" << ggml_type_name(params.type_v) << ";swa_full=" << (params.swa_full ? 1 : 0)
                 << ";flash_attn=" << llama_flash_attn_type_name(params.flash_attn_type)
                 << ";n_seq=" << llama_n_seq_max(gen->ctx);
        gen->stateSettings = settings.str();
        // Installed once for the context's whole life rather than around each generation:
        // there is then no window in which the callback holds a pointer to something already
        // gone, and no set/clear pair for a throwing path to leave half done.
        llama_set_abort_callback(gen->ctx, abortIfCancelled, gen.get());
        JNI_LOG("CTX done: n_ctx=%d n_batch=%d n_ubatch=%d threads=%d window=%d fullWindow=%d checkpoints=%d",
                nCtx, nBatch, nUBatch, nThreads, (int) window, fullWindow ? 1 : 0, gen->usesCheckpoints ? 1 : 0);
        return reinterpret_cast<jlong>(gen.release());
    })
}

// The settings the context at handle was made with that shape its cache's contents (GenerationContext
// .stateSettings), for a saved prompt start's key.
extern "C" JNIEXPORT jstring JNICALL
Java_me_rerere_llamacpp_LlamaCppJni_nativeStateSettings(JNIEnv *env, jobject, jlong handle) {
    JNI_GUARD(env, nullptr, {
        auto *gen = reinterpret_cast<GenerationContext *>(handle);
        if (gen == nullptr) {
            throwJava(env, "context handle is null");
            return nullptr;
        }
        return env->NewStringUTF(gen->stateSettings.c_str());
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

// For tests: cuts the last byte off every checkpoint the context keeps, so the next prompt that
// starts from one finds it damaged, as a state that no longer loads would be, and reads the whole
// prompt instead. Returns how many it cut. Never while a generation runs on the context.
extern "C" JNIEXPORT jint JNICALL
Java_me_rerere_llamacpp_LlamaCppJni_nativeDamageCheckpoints(JNIEnv *env, jobject, jlong handle) {
    JNI_GUARD(env, 0, {
        auto *gen = reinterpret_cast<GenerationContext *>(handle);
        if (gen == nullptr) {
            throwJava(env, "context handle is null");
            return 0;
        }
        jint damaged = 0;
        for (common_prompt_checkpoint &checkpoint : gen->checkpoints) {
            if (checkpoint.data_tgt.size() > 1) {
                checkpoint.data_tgt.resize(checkpoint.data_tgt.size() - 1);
                ++damaged;
            }
        }
        return damaged;
    })
}

// ---------------------------------------------------------------------------
// Threadpool
// ---------------------------------------------------------------------------

// A ggml threadpool of nThreads, or 0 when the CPU backend offers none. Without one, ggml makes
// and joins a set of threads for every graph it computes, which is every token. With cores, each
// thread is pinned to one of them in turn (strict_cpu), the thread that computes after the pool's
// own.
//
// Created paused. ggml applies the pool's placement to the thread that runs a graph when a paused
// pool resumes, which the next graph compute does by itself; a pool created running pins the
// thread that creates it instead. So the pool takes the generation thread the runtime keeps for
// it, never a caller's. ggml_threadpool_resume is not among the CPU backend's exported functions
// and is not needed for that reason.
extern "C" JNIEXPORT jlong JNICALL
Java_me_rerere_llamacpp_LlamaCppJni_nativeCreateThreadpool(
        JNIEnv *env, jobject, jint nThreads, jintArray coresIn) {
    JNI_GUARD(env, 0L, {
        if (nThreads <= 0) {
            throwJava(env, "a threadpool needs at least one thread");
            return 0L;
        }
        auto *create = cpuBackendFunction<decltype(ggml_threadpool_new)>("ggml_threadpool_new");
        if (create == nullptr) {
            JNI_LOG("THREADPOOL: the CPU backend offers no threadpool");
            return 0L;
        }
        const jsize count = coresIn == nullptr ? 0 : env->GetArrayLength(coresIn);
        std::vector<jint> cores(static_cast<size_t>(count));
        if (count > 0) {
            env->GetIntArrayRegion(coresIn, 0, count, cores.data());
        }

        ggml_threadpool_params params = ggml_threadpool_params_default(nThreads);
        int masked = 0;
        for (const jint core : cores) {
            if (core >= 0 && core < GGML_MAX_N_THREADS && !params.cpumask[core]) {
                params.cpumask[core] = true;
                masked += 1;
            }
        }
        params.strict_cpu = masked > 0;
        params.paused     = true;
        ggml_threadpool *pool = create(&params);
        JNI_LOG("THREADPOOL: %d threads on %d cores: %s", (int) nThreads, masked, pool != nullptr ? "made" : "failed");
        return reinterpret_cast<jlong>(pool);
    })
}

// Hands the pool from nativeCreateThreadpool to the context for every graph it computes, prompt
// reading and replies alike. Free the context before the pool.
extern "C" JNIEXPORT void JNICALL
Java_me_rerere_llamacpp_LlamaCppJni_nativeAttachThreadpool(JNIEnv *env, jobject, jlong ctxHandle, jlong poolHandle) {
    JNI_GUARD_VOID(env, {
        auto *gen = reinterpret_cast<GenerationContext *>(ctxHandle);
        if (gen == nullptr || gen->ctx == nullptr || poolHandle == 0L) {
            throwJava(env, "context or threadpool handle is null");
            return;
        }
        llama_attach_threadpool(gen->ctx, reinterpret_cast<ggml_threadpool *>(poolHandle), nullptr);
    })
}

// Puts the pool's threads to sleep until the next graph wakes them. Between graphs they otherwise
// poll for work for a while: during a reply that keeps its tokens coming fast, between replies it
// only burns the battery. Only between generations: never while a graph runs on the pool.
extern "C" JNIEXPORT void JNICALL
Java_me_rerere_llamacpp_LlamaCppJni_nativePauseThreadpool(JNIEnv *env, jobject, jlong poolHandle) {
    JNI_GUARD_VOID(env, {
        if (poolHandle == 0L) {
            return;
        }
        auto *pause = cpuBackendFunction<decltype(ggml_threadpool_pause)>("ggml_threadpool_pause");
        if (pause != nullptr) {
            pause(reinterpret_cast<ggml_threadpool *>(poolHandle));
        }
    })
}

// Joins the pool's threads and frees it. Safe with 0.
extern "C" JNIEXPORT void JNICALL
Java_me_rerere_llamacpp_LlamaCppJni_nativeFreeThreadpool(JNIEnv *env, jobject, jlong poolHandle) {
    JNI_GUARD_VOID(env, {
        if (poolHandle == 0L) {
            return;
        }
        auto *release = cpuBackendFunction<decltype(ggml_threadpool_free)>("ggml_threadpool_free");
        if (release != nullptr) {
            release(reinterpret_cast<ggml_threadpool *>(poolHandle));
        }
    })
}

// ---------------------------------------------------------------------------
// Generation
// ---------------------------------------------------------------------------

// llama_token_to_piece writes into a caller-supplied buffer and returns the negated length it
// needed when the buffer was too small. Most pieces are a few bytes, but nothing in the API
// caps them, so the too-small answer has to be handled rather than assumed away.
//
// special renders a CONTROL token as its text instead of nothing. The caller asks for it for the
// template's preserved tokens, as llama.cpp's server does (accept_special_token): a GGUF that
// stores its think or tool-call tags as CONTROL tokens (LFM2.5's <|tool_call_start|>, gpt-oss's
// <|channel|>) otherwise lost them, so its thinking never closed and its tool calls never parsed.
// Tags stored as USER_DEFINED render the same either way.
static void appendPiece(const llama_vocab *vocab, llama_token id, bool special, std::string &out) {
    char buf[128];
    int32_t written = llama_token_to_piece(vocab, id, buf, sizeof(buf), 0, special);
    if (written >= 0) {
        out.append(buf, static_cast<size_t>(written));
        return;
    }
    std::vector<char> larger(static_cast<size_t>(-written));
    written = llama_token_to_piece(vocab, id, larger.data(),
                                   static_cast<int32_t>(larger.size()), 0, special);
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

    // The sampling settings the request carried (nativeApplyTemplate copies them in): the
    // assistant's temperature and top-p, and the model's own defaults for what the assistant left
    // unset. Absent, the struct defaults stay: temp 0.8, top_p 0.95, top_k 40, repeat penalty 1.0
    // (off). The default sampler chain already has a stage for each, so nothing else changes; a
    // temperature of 0 or below keeps only the likeliest token (greedy), a top_k of 0 or below
    // turns that stage off.
    if (applied.contains("temperature") && applied.at("temperature").is_number()) {
        sparams.temp = applied.at("temperature").get<float>();
    }
    if (applied.contains("top_p") && applied.at("top_p").is_number()) {
        sparams.top_p = applied.at("top_p").get<float>();
    }
    if (applied.contains("top_k") && applied.at("top_k").is_number_integer()) {
        sparams.top_k = applied.at("top_k").get<int32_t>();
    }
    if (applied.contains("repeat_penalty") && applied.at("repeat_penalty").is_number()) {
        sparams.penalty_repeat = applied.at("repeat_penalty").get<float>();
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
// finished, less the time a saved start took to write meanwhile (TokenSink.onPromptStart reports
// that, and a load before the prefill, apart); decode time runs from the end of the prefill to now.
struct GenerationReport {
    JNIEnv   *env;
    jobject   sink;
    jmethodID onStats;
    int32_t   promptTokens   = 0;
    int32_t   reusedTokens   = 0;
    int32_t   decodedTokens  = 0;
    double    prefillStartMs = -1.0;
    double    decodeStartMs  = -1.0;
    double    savingMs       = 0.0;

    GenerationReport(JNIEnv *env, jobject sink, jmethodID onStats)
        : env(env), sink(sink), onStats(onStats) {}
    GenerationReport(const GenerationReport &) = delete;
    GenerationReport &operator=(const GenerationReport &) = delete;

    ~GenerationReport() {
        const double endMs    = nowMs();
        const double promptMs = prefillStartMs < 0
                ? 0.0
                : std::max(0.0, (decodeStartMs < 0 ? endMs : decodeStartMs) - prefillStartMs - savingMs);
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

// ---------------------------------------------------------------------------
// Checkpoints
// ---------------------------------------------------------------------------

// The checkpoint decisions, made by Kotlin's PromptCheckpoints: which saved state a prompt starts
// from, where it is checkpointed, and what makes room for a new checkpoint. They are pure functions
// there, tested on the JVM; this side keeps the states and does what it is told. Resolved by name
// for each generation, on its thread; the keep rules keep the class.
struct CheckpointPolicy {
    JNIEnv   *env       = nullptr;
    jclass    cls       = nullptr;
    jmethodID reuse     = nullptr;
    jmethodID positions = nullptr;
    jmethodID evictions = nullptr;

    // False with NoClassDefFoundError or NoSuchMethodError pending. Each lookup runs only if the
    // one before it succeeded, as no JNI call is allowed on top of a pending exception.
    bool resolve(JNIEnv *jni) {
        env = jni;
        cls = env->FindClass("me/rerere/llamacpp/PromptCheckpoints");
        if (cls == nullptr) {
            return false;
        }
        reuse = env->GetStaticMethodID(cls, "reuseForNative", "(IIII[I)[I");
        if (reuse == nullptr) {
            return false;
        }
        positions = env->GetStaticMethodID(cls, "positionsForNative", "(IIIIII[I)[I");
        if (positions == nullptr) {
            return false;
        }
        evictions = env->GetStaticMethodID(cls, "evictionsForNative", "([I[JIJ)[I");
        return evictions != nullptr;
    }
};

// The checkpoints as PromptCheckpoints reads them: token count, first and last position of each in
// turn. Null with OutOfMemoryError pending when the array cannot be made.
static jintArray checkpointTriples(JNIEnv *env, const std::vector<common_prompt_checkpoint> &checkpoints) {
    std::vector<jint> flat;
    flat.reserve(checkpoints.size() * 3);
    for (const common_prompt_checkpoint &checkpoint : checkpoints) {
        flat.push_back(static_cast<jint>(checkpoint.n_tokens));
        flat.push_back(static_cast<jint>(checkpoint.pos_min));
        flat.push_back(static_cast<jint>(checkpoint.pos_max));
    }
    jintArray out = env->NewIntArray(static_cast<jsize>(flat.size()));
    if (out != nullptr && !flat.empty()) {
        env->SetIntArrayRegion(out, 0, static_cast<jsize>(flat.size()), flat.data());
    }
    return out;
}

// Copies the int[] a policy call answered into out and releases it. False with an exception
// pending when the call threw; present is false for a null answer.
static bool takeInts(JNIEnv *env, jobject answer, std::vector<jint> &out, bool &present) {
    if (env->ExceptionCheck()) {
        if (answer != nullptr) {
            env->DeleteLocalRef(answer);
        }
        return false;
    }
    present = answer != nullptr;
    out.clear();
    if (!present) {
        return true;
    }
    auto *array = static_cast<jintArray>(answer);
    const jsize n = env->GetArrayLength(array);
    out.resize(static_cast<size_t>(n));
    if (n > 0) {
        env->GetIntArrayRegion(array, 0, n, out.data());
    }
    env->DeleteLocalRef(answer);
    return true;
}

// What PromptCheckpoints.reuse answered for one prompt.
struct ReusePlan {
    int32_t           nPast   = 0;
    int32_t           restore = -1;
    std::vector<bool> keep;
};

// PromptCheckpoints.reuse for a prompt of nPrompt tokens whose first nPrefix are what the cache was
// filled with. False with a Java exception pending when it could not be asked, or answered with
// something that does not fit the cache: never reuse more than is shared.
static bool askReuse(const CheckpointPolicy &policy, const GenerationContext &gen, int32_t nPrefix,
                     int32_t nPrompt, llama_pos livePosMin, ReusePlan &plan) {
    JNIEnv *env = policy.env;
    jintArray triples = checkpointTriples(env, gen.checkpoints);
    if (triples == nullptr) {
        return false;
    }
    jobject answer = env->CallStaticObjectMethod(
            policy.cls, policy.reuse, static_cast<jint>(nPrefix), static_cast<jint>(nPrompt),
            static_cast<jint>(gen.nSwaReuse), static_cast<jint>(livePosMin), triples);
    env->DeleteLocalRef(triples);
    std::vector<jint> out;
    bool present = false;
    if (!takeInts(env, answer, out, present)) {
        return false;
    }
    const size_t count = gen.checkpoints.size();
    if (!present || out.size() != 2 + count || out[0] < 0 || out[0] > nPrefix || out[1] < -1 ||
        out[1] >= static_cast<jint>(count)) {
        throwJava(env, "the checkpoint policy answered with a reuse that does not fit the cache");
        return false;
    }
    plan.nPast   = out[0];
    plan.restore = out[1];
    plan.keep.assign(count, false);
    for (size_t i = 0; i < count; ++i) {
        plan.keep[i] = out[2 + i] != 0;
    }
    return true;
}

// PromptCheckpoints.positions: where a prompt read from token start on is checkpointed, in
// increasing order and within what is left to read. False with a Java exception pending when it
// could not be asked or answered otherwise.
static bool askPositions(const CheckpointPolicy &policy, const GenerationContext &gen, int32_t nPrompt,
                         int32_t start, int32_t firstUserStart, int32_t lastUserStart,
                         std::vector<int32_t> &marks) {
    JNIEnv *env = policy.env;
    std::vector<jint> kept;
    kept.reserve(gen.checkpoints.size());
    for (const common_prompt_checkpoint &checkpoint : gen.checkpoints) {
        kept.push_back(static_cast<jint>(checkpoint.n_tokens));
    }
    jintArray keptArg = env->NewIntArray(static_cast<jsize>(kept.size()));
    if (keptArg == nullptr) {
        return false;
    }
    if (!kept.empty()) {
        env->SetIntArrayRegion(keptArg, 0, static_cast<jsize>(kept.size()), kept.data());
    }
    jobject answer = env->CallStaticObjectMethod(
            policy.cls, policy.positions, static_cast<jint>(nPrompt), static_cast<jint>(start),
            static_cast<jint>(llama_n_batch(gen.ctx)), static_cast<jint>(llama_n_ubatch(gen.ctx)),
            static_cast<jint>(firstUserStart), static_cast<jint>(lastUserStart), keptArg);
    env->DeleteLocalRef(keptArg);
    std::vector<jint> out;
    bool present = false;
    if (!takeInts(env, answer, out, present)) {
        return false;
    }
    if (!present) {
        throwJava(env, "the checkpoint policy answered with no positions");
        return false;
    }
    marks.clear();
    for (const jint position : out) {
        if (position < start || position >= nPrompt || (!marks.empty() && position <= marks.back())) {
            throwJava(env, "the checkpoint policy answered with positions outside the prompt left to read");
            return false;
        }
        marks.push_back(position);
    }
    return true;
}

// PromptCheckpoints.evictions for a new checkpoint after nTokens taking bytes: which of the kept
// ones go first (indices in increasing order), and create false when it is not made at all. False
// with a Java exception pending when it could not be asked or answered otherwise.
static bool askEvictions(const CheckpointPolicy &policy, const GenerationContext &gen, int32_t nTokens,
                         size_t bytes, std::vector<int32_t> &evict, bool &create) {
    JNIEnv *env = policy.env;
    const size_t count = gen.checkpoints.size();
    jintArray triples = checkpointTriples(env, gen.checkpoints);
    if (triples == nullptr) {
        return false;
    }
    std::vector<jlong> sizes;
    sizes.reserve(count);
    for (const common_prompt_checkpoint &checkpoint : gen.checkpoints) {
        sizes.push_back(static_cast<jlong>(checkpoint.size()));
    }
    jlongArray sizesArg = env->NewLongArray(static_cast<jsize>(count));
    if (sizesArg == nullptr) {
        env->DeleteLocalRef(triples);
        return false;
    }
    if (count > 0) {
        env->SetLongArrayRegion(sizesArg, 0, static_cast<jsize>(count), sizes.data());
    }
    jobject answer = env->CallStaticObjectMethod(
            policy.cls, policy.evictions, triples, sizesArg, static_cast<jint>(nTokens),
            static_cast<jlong>(bytes));
    env->DeleteLocalRef(triples);
    env->DeleteLocalRef(sizesArg);
    std::vector<jint> out;
    if (!takeInts(env, answer, out, create)) {
        return false;
    }
    evict.clear();
    for (const jint index : out) {
        if (index < 0 || index >= static_cast<jint>(count) || (!evict.empty() && index <= evict.back())) {
            throwJava(env, "the checkpoint policy answered with checkpoints the context does not keep");
            return false;
        }
        evict.push_back(index);
    }
    return true;
}

// Where the first and the last user message start in tokens, found with the message delimiters
// nativeApplyTemplate carried in the applied blob: the first one starts where the system prompt,
// the tools and the context end. -1 when the template names none or no user message is found.
static void userMessageStarts(const nlohmann::ordered_json &applied, const llama_vocab *vocab,
                              const std::vector<llama_token> &tokens, int32_t &first, int32_t &last) {
    first = -1;
    last  = -1;
    const auto found = applied.find("message_delimiters");
    if (found == applied.end() || !found->is_array()) {
        return;
    }
    common_chat_msg_delimiters delimiters;
    for (const auto &entry : *found) {
        if (!entry.is_object()) {
            continue;
        }
        common_chat_msg_delimiter delimiter;
        delimiter.role      = common_chat_role_from_string(entry.value("role", std::string()));
        delimiter.delimiter = entry.value("delimiter", std::string());
        delimiter.tokens    = common_tokenize(vocab, delimiter.delimiter, false, true);
        // A delimiter with no tokens would match at every position.
        if (delimiter.role != COMMON_CHAT_ROLE_UNKNOWN && !delimiter.tokens.empty()) {
            delimiters.delimiters.push_back(std::move(delimiter));
        }
    }
    if (delimiters.delimiters.empty()) {
        return;
    }
    const common_chat_msg_spans spans = delimiters.split(tokens);
    for (const common_chat_msg_span &span : spans.spans) {
        if (span.role == COMMON_CHAT_ROLE_USER) {
            if (first < 0) {
                first = static_cast<int32_t>(span.pos);
            }
            last = static_cast<int32_t>(span.pos);
        }
    }
}

// Saves the parts of the cache that cannot be cut back (a window's cells, a recurrent state) as
// they are after the first nTokens of the prompt, once PromptCheckpoints has made room for them.
// The full-attention layers are not saved: they keep every position and are simply cut. A state
// that cannot be saved is skipped and logged, and the prompt reads on without it. False only with
// a Java exception pending, when the policy could not be asked.
static bool saveCheckpoint(const CheckpointPolicy &policy, GenerationContext &gen, int32_t nTokens) {
    llama_context *ctx = gen.ctx;
    // 0 when the state cannot be measured, which the policy refuses.
    const size_t size = llama_state_seq_get_size_ext(ctx, 0, LLAMA_STATE_SEQ_FLAGS_PARTIAL_ONLY);
    std::vector<int32_t> evict;
    bool create = false;
    if (!askEvictions(policy, gen, nTokens, size, evict, create)) {
        return false;
    }
    if (!create) {
        JNI_LOG("CHECKPOINT after %d tokens skipped: %s", (int) nTokens,
                size == 0 ? "the state could not be measured" : "it alone is over the cap");
        return true;
    }
    for (auto index = evict.rbegin(); index != evict.rend(); ++index) {
        gen.checkpoints.erase(gen.checkpoints.begin() + *index);
    }

    llama_memory_t mem = llama_get_memory(ctx);
    const llama_pos posMax = llama_memory_seq_pos_max(mem, 0);
    llama_pos posMin = llama_memory_seq_pos_min(mem, 0);
    // The partial state of a window holds only the window's cells, those the next token still
    // reads, so its first position is the window's start even where the cache holds older cells:
    // the reuse check needs where the saved cells start. llama.cpp's chunked windows keep less, and
    // none of the models here uses one. A recurrent state holds its last position only, which this
    // leaves alone.
    const int32_t window = llama_model_n_swa(llama_get_model(ctx));
    if (window > 0) {
        posMin = std::max(posMin, posMax - window + 1);
    }
    common_prompt_checkpoint checkpoint;
    checkpoint.update_pos(nTokens, posMin, posMax);
    // Saved here rather than with common_prompt_checkpoint::update_tgt, which aborts the process
    // when the state comes out at another size than measured.
    try {
        checkpoint.data_tgt.resize(size);
    } catch (const std::bad_alloc &) {
        JNI_LOG("CHECKPOINT after %d tokens skipped: no memory for %zu bytes", (int) nTokens, size);
        return true;
    }
    const size_t written = llama_state_seq_get_data_ext(
            ctx, checkpoint.data_tgt.data(), size, 0, LLAMA_STATE_SEQ_FLAGS_PARTIAL_ONLY);
    if (written != size) {
        JNI_LOG("CHECKPOINT after %d tokens skipped: the state came out at %zu of %zu bytes",
                (int) nTokens, written, size);
        return true;
    }
    auto at = gen.checkpoints.begin();
    while (at != gen.checkpoints.end() && at->n_tokens < nTokens) {
        ++at;
    }
    JNI_LOG("CHECKPOINT after %d tokens: positions %d..%d, %.1f MiB, %zu kept before it",
            (int) nTokens, (int) checkpoint.pos_min, (int) checkpoint.pos_max,
            size / 1024.0 / 1024.0, gen.checkpoints.size());
    gen.checkpoints.insert(at, std::move(checkpoint));
    return true;
}

// ---------------------------------------------------------------------------
// Saved prompt starts
// ---------------------------------------------------------------------------

// What a generation is asked to do with its prompt's shared start (nativeApplyTemplate's
// "shared_start_tokens"), as Kotlin's PromptStarts decided it: the file is the start's, by its key.
static constexpr jint START_NONE = 0;  // nothing
static constexpr jint START_LOAD = 1;  // load it when the cache serves less; one that fails is deleted and saved again
static constexpr jint START_SAVE = 2;  // save it when the prompt is read through the start

// What was done, as TokenSink.onPromptStart hears it. Kotlin's PromptStartOutcome reads these
// numbers, so the two lists change together.
static constexpr jint START_LOADED    = 1;
static constexpr jint START_SAVED     = 2;
static constexpr jint START_DROPPED   = 3;  // the file failed its checks or its load, and was deleted
static constexpr jint START_NOT_SAVED = 4;  // over the room it was given, or it could not be written

// A load must spare at least this many tokens of reading over what the cache serves already: a
// phone reads about that many in the second or so a start of a few hundred megabytes takes to load
// (it is read twice: checked, then loaded). So a checkpoint restored from memory a few tokens short
// of the start, the one at the first user message's delimiter, is used as it is.
static constexpr int32_t START_MIN_GAIN = 64;

// What runGeneration was asked to do with the start, and where the sink hears what it did and
// whether the owner still allows it.
struct StartRequest {
    std::string path;
    jint        mode     = START_NONE;
    int64_t     maxBytes = 0;
    jmethodID   onStart  = nullptr;
    jmethodID   allowed  = nullptr;
};

// Tells the sink what was done with the start and how long it took. False with the sink's
// exception pending.
static bool reportStart(JNIEnv *env, jobject sink, const StartRequest &start, jint outcome, int64_t bytes, double ms) {
    env->CallVoidMethod(sink, start.onStart, outcome, static_cast<jlong>(bytes), static_cast<jlong>(ms));
    return !env->ExceptionCheck();
}

// Asks the sink, right before a load or a save, whether the owner still allows saved starts: the
// switch may have been turned off while the prompt was read. False with the sink's exception
// pending when it threw.
static bool askStartAllowed(JNIEnv *env, jobject sink, const StartRequest &start, bool &allowed) {
    allowed = env->CallBooleanMethod(sink, start.allowed) == JNI_TRUE;
    return !env->ExceptionCheck();
}

// Loads the start at path into the context's cleared cache (prompt_start::loadState) once the file
// passed its checks, which leave the cache alone when they fail. The checkpoints and cachedTokens
// go with what the cache held. False, with why saying why, when it was not loaded.
static bool loadStart(GenerationContext &gen, const std::string &path, const std::vector<llama_token> &tokens,
                      int32_t n, std::string &why) {
    if (!prompt_start::fileIntact(path, why)) {
        return false;
    }
    gen.checkpoints.clear();
    gen.cachedTokens.clear();
    return prompt_start::loadState(gen.ctx, path, tokens, n, why);
}

// Saves what the context holds now, the first n of tokens read, as the start at start.path
// (prompt_start::saveState). Returns START_SAVED or START_NOT_SAVED; bytes is the file's size, or
// what it would have taken.
static jint saveStart(GenerationContext &gen, const StartRequest &start, const std::vector<llama_token> &tokens,
                      int32_t n, int64_t &bytes) {
    const double t0 = nowMs();
    std::string why;
    if (!prompt_start::saveState(gen.ctx, start.path, tokens, n, start.maxBytes, bytes, why)) {
        JNI_LOG("START not saved: %s", why.c_str());
        return START_NOT_SAVED;
    }
    JNI_LOG("START saved: %d tokens, %.1f MiB in %.0f ms", (int) n, bytes / 1048576.0, nowMs() - t0);
    return START_SAVED;
}

// nativeGenerate's body, kept out of the JNI_GUARD macro so it can use any C++ syntax. Returns
// one of the STOP_ values; a failure raises a Java exception, and then the return value is never
// read.
static jint runGeneration(JNIEnv *env, jlong ctxHandle, jlong modelHandle, jbyteArray appliedIn,
                          jint maxTokens, jobject sink, StartRequest startFile) {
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
    startFile.onStart    = onStats == nullptr ? nullptr : env->GetMethodID(sinkCls, "onPromptStart", "(IJJ)V");
    startFile.allowed    = startFile.onStart == nullptr ? nullptr : env->GetMethodID(sinkCls, "promptStartAllowed", "()Z");
    env->DeleteLocalRef(sinkCls);
    if (startFile.allowed == nullptr) {
        return STOP_STOPPED;
    }
    CheckpointPolicy policy;
    if (!policy.resolve(env)) {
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
    JNI_LOG("GEN opts: temp=%.2f top_k=%d top_p=%.2f repeat=%.2f grammar=%s triggers=%zu thinking_budget=%d", sparams.temp, (int) sparams.top_k, sparams.top_p, sparams.penalty_repeat, sparams.grammar.empty() ? "none" : "PRESENT", sparams.grammar_triggers.size(), (int) sparams.reasoning_budget_tokens);

    // The prompt already carries the whole history, and llama_batch_get_one continues where
    // the previous decode left off, so the cache must be cut back to what this prompt shares
    // with what it holds before the rest is read. Where it can be cut depends on the cache: a
    // full-attention layer keeps every position, a sliding window only its last window, and a
    // recurrent state only the point it reached, which after a stopped read may be past what
    // cachedTokens counts and half written. PromptCheckpoints decides from the earliest position
    // the cache holds and the checkpoints kept: use the cache as it is, restore a checkpoint, or
    // read the whole prompt.
    llama_memory_t mem = llama_get_memory(ctx);
    int32_t nPrefix = 0;
    {
        const size_t n = std::min(gen->cachedTokens.size(), tokens.size());
        while (static_cast<size_t>(nPrefix) < n && gen->cachedTokens[nPrefix] == tokens[nPrefix]) {
            ++nPrefix;
        }
    }
    // The start every chat of this assistant shares (nativeApplyTemplate), when the caller named a
    // file for it. The prompt always goes on past it.
    const int32_t sharedStart = applied.value("shared_start_tokens", 0);
    if (startFile.mode != START_NONE && (sharedStart <= 0 || sharedStart >= nPrompt || startFile.path.empty())) {
        startFile.mode = START_NONE;
    }
    ReusePlan plan;
    bool planned = false;
    if (nPrefix > 0) {
        if (!askReuse(policy, *gen, nPrefix, nPrompt, llama_memory_seq_pos_min(mem, 0), plan)) {
            return STOP_STOPPED;
        }
        planned = true;
    }
    int32_t common = 0;
    bool startLoaded = false;
    // The cache serves less of the start than a load spares reading (a checkpoint a few tokens short
    // of it serves the rest from memory): the start replaces it, a Stop and the owner allowing.
    if (startFile.mode == START_LOAD && sharedStart - (planned ? plan.nPast : 0) >= START_MIN_GAIN) {
        if (gen->cancelled.load(std::memory_order_relaxed)) {
            return STOP_STOPPED;
        }
        bool allowed = false;
        if (!askStartAllowed(env, sink, startFile, allowed)) {
            return STOP_STOPPED;
        }
        if (!allowed) {
            startFile.mode = START_NONE;
        }
    }
    if (startFile.mode == START_LOAD && sharedStart - (planned ? plan.nPast : 0) >= START_MIN_GAIN) {
        const double loadT0 = nowMs();
        std::string why;
        if (loadStart(*gen, startFile.path, tokens, sharedStart, why)) {
            gen->cachedTokens.assign(tokens.begin(), tokens.begin() + sharedStart);
            // Held to what a cache left by that prompt would have to serve: the whole start.
            ReusePlan loaded;
            if (!askReuse(policy, *gen, sharedStart, nPrompt, llama_memory_seq_pos_min(mem, 0), loaded)) {
                return STOP_STOPPED;
            }
            if (loaded.nPast == sharedStart) {
                startLoaded = true;
                common = sharedStart;
                JNI_LOG("START loaded: %d tokens in %.0f ms, the cache served %d", (int) sharedStart,
                        nowMs() - loadT0, planned ? (int) plan.nPast : 0);
                if (!reportStart(env, sink, startFile, START_LOADED, 0, nowMs() - loadT0)) {
                    return STOP_STOPPED;
                }
            } else {
                why = "the loaded state serves only " + std::to_string(loaded.nPast) + " of its tokens";
                llama_memory_clear(mem, /*data*/ true);
                gen->cachedTokens.clear();
            }
        }
        if (!startLoaded) {
            // Whatever is wrong with it, the next chat must not find it again: it is saved anew below
            // when there is room.
            std::remove(startFile.path.c_str());
            JNI_LOG("START dropped: %s", why.c_str());
            if (!reportStart(env, sink, startFile, START_DROPPED, 0, nowMs() - loadT0)) {
                return STOP_STOPPED;
            }
            startFile.mode = startFile.maxBytes > 0 ? START_SAVE : START_NONE;
            // A file that failed its checks left the cache alone; one llama.cpp read cleared it.
            if (gen->cachedTokens.empty()) {
                planned = false;
            }
        }
    }
    if (startLoaded) {
        // The cache holds the start alone now: every checkpoint went with what it held before.
    } else if (planned) {
        common = plan.nPast;
        if (plan.restore >= 0) {
            const common_prompt_checkpoint &checkpoint = gen->checkpoints[static_cast<size_t>(plan.restore)];
            // A load that fails returns false and leaves the sequence cleared or half restored;
            // the clear below drops whatever is left.
            if (checkpoint.load_tgt(ctx, 0, LLAMA_STATE_SEQ_FLAGS_PARTIAL_ONLY)) {
                JNI_LOG("REUSE: restored the checkpoint after %d tokens to keep %d of %d shared",
                        (int) checkpoint.n_tokens, (int) common, (int) nPrefix);
            } else {
                JNI_LOG("REUSE: the checkpoint after %d tokens did not load: reading the whole prompt",
                        (int) checkpoint.n_tokens);
                common = 0;
            }
        } else if (common == 0) {
            JNI_LOG("REUSE: neither the cache nor a checkpoint serves the %d tokens shared: reading the whole prompt",
                    (int) nPrefix);
        }
        if (common > 0) {
            // After the restore, which may have used one of those dropped here.
            for (size_t i = plan.keep.size(); i-- > 0;) {
                if (!plan.keep[i]) {
                    gen->checkpoints.erase(gen->checkpoints.begin() + static_cast<std::ptrdiff_t>(i));
                }
            }
            // A recurrent state refuses a cut it cannot make, and seq_rm then returns false without
            // touching anything: the prompt would be read on after a stale tail.
            if (!llama_memory_seq_rm(mem, 0, common, -1)) {
                JNI_LOG("REUSE: the cache cannot be cut after %d tokens: reading the whole prompt", (int) common);
                common = 0;
            }
        }
    }
    if (common == 0) {
        llama_memory_clear(mem, /*data*/ true);
        gen->checkpoints.clear();
    }
    // From here cachedTokens says what the cache holds while the prompt is read: the reused prefix,
    // and every slice read below as it is read, so a Stop or a failure leaves the next generation
    // all that was read. Whatever an interrupted slice half wrote past it is no part of it: the
    // next generation cuts a cache that allows it, and a recurrent state that does not then starts
    // past cachedTokens, so it is restored from a checkpoint or read again.
    gen->cachedTokens.resize(static_cast<size_t>(common));
    report.reusedTokens = common;

    // Where this prompt is checkpointed, for the next one to start from.
    std::vector<int32_t> marks;
    if (gen->usesCheckpoints) {
        int32_t firstUserStart = -1;
        int32_t lastUserStart  = -1;
        userMessageStarts(applied, vocab, tokens, firstUserStart, lastUserStart);
        // The checkpoint a trimmed or new chat starts from goes where the shared start ends, past the
        // first user message's delimiter, which every chat shares too: a checkpoint there serves all
        // a saved start would, from memory. A template without delimiters gets one there as well.
        if (sharedStart > 0) {
            // The first user message's opening is the last one's too when there is one user message:
            // the start serves an edit of it as well.
            if (lastUserStart == firstUserStart) {
                lastUserStart = std::max(lastUserStart, sharedStart);
            }
            firstUserStart = std::max(firstUserStart, sharedStart);
        }
        if (!askPositions(policy, *gen, nPrompt, common, firstUserStart, lastUserStart, marks)) {
            return STOP_STOPPED;
        }
    }
    size_t nextMark = 0;
    // Where the shared start is saved, when this prompt reads through it: right there, before the
    // rest of the prompt is read. Synchronously, on this thread, once per distinct start.
    int32_t saveAt = startFile.mode == START_SAVE && common < sharedStart ? sharedStart : -1;

    // Prefill in n_batch-sized slices. Handing llama_decode more tokens than n_batch is not
    // an error return, it is GGML_ASSERT(n_tokens_all <= cparams.n_batch) in
    // llama_context::decode, which aborts the process; and any real chat prompt carrying a
    // system prompt and tool schemas is longer than the planner's batch. llama_batch_get_one
    // tracks positions itself, so consecutive calls continue the same sequence, and with a
    // null logits array only the final token of each slice is an output. A slice also ends at
    // each checkpoint, which is saved before the next slice is read, and at the shared start
    // when it is saved.
    const int32_t batchSize = static_cast<int32_t>(llama_n_batch(ctx));
    const double prefillT0 = nowMs();
    report.prefillStartMs = prefillT0;
    for (int32_t start = common; start < nPrompt;) {
        // Checked before the first decode as well as between slices, so a cancel that
        // lands in the window between tokenizing and decoding is honoured instead of
        // being read only after a full prefill has already run.
        if (gen->cancelled.load(std::memory_order_relaxed)) {
            return STOP_STOPPED;
        }
        if (nextMark < marks.size() && marks[nextMark] == start) {
            if (!saveCheckpoint(policy, *gen, start)) {
                return STOP_STOPPED;
            }
            ++nextMark;
        }
        if (start == saveAt) {
            saveAt = -1;
            // A Stop, or the owner turning saved starts off while the prompt was read, writes nothing.
            if (gen->cancelled.load(std::memory_order_relaxed)) {
                return STOP_STOPPED;
            }
            bool allowed = false;
            if (!askStartAllowed(env, sink, startFile, allowed)) {
                return STOP_STOPPED;
            }
            if (allowed) {
                const double saveT0 = nowMs();
                int64_t bytes = 0;
                const jint outcome = saveStart(*gen, startFile, tokens, start, bytes);
                // The write is no part of reading the prompt: the speeds learnt from this read
                // would come out slow.
                const double savingMs = nowMs() - saveT0;
                report.savingMs += savingMs;
                if (!reportStart(env, sink, startFile, outcome, bytes, savingMs)) {
                    return STOP_STOPPED;
                }
            }
        }
        int32_t end = std::min(start + batchSize, nPrompt);
        if (nextMark < marks.size()) {
            end = std::min(end, marks[nextMark]);
        }
        if (saveAt > start) {
            end = std::min(end, saveAt);
        }
        const int32_t count = end - start;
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
        gen->cachedTokens.insert(gen->cachedTokens.end(), tokens.begin() + start, tokens.begin() + end);
        // A long prompt takes minutes to read and produces no token meanwhile; each slice is
        // the progress the caller's stall watchdog is fed from. done counts the prompt tokens
        // now in the cache, reused ones included.
        env->CallVoidMethod(sink, onProgress, static_cast<jint>(end), static_cast<jint>(nPrompt));
        if (env->ExceptionCheck()) {
            return STOP_STOPPED;
        }
        start = end;
    }
    report.decodeStartMs = nowMs();

    gen->cachedTokens.assign(tokens.begin(), tokens.end());
    JNI_LOG("PREFILL done: %d/%d eval in %.1f ms (%.1f t/s), reused %d, %zu checkpoints", nPrompt - (int) common, nPrompt, nowMs() - prefillT0, (nowMs() - prefillT0) > 0 ? (nPrompt - (int) common) * 1000.0 / (nowMs() - prefillT0) : 0.0, (int) common, gen->checkpoints.size());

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

        appendPiece(vocab, id, sparams.preserved_tokens.count(id) > 0, pending);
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
        jint maxTokens, jobject sink, jstring startPathIn, jint startMode, jlong startMaxBytes) {
    JNI_GUARD(env, STOP_STOPPED, {
        StartRequest start;
        if (startPathIn != nullptr && (startMode == START_LOAD || startMode == START_SAVE)) {
            start.path     = jstringToUtf8(env, startPathIn);
            start.mode     = startMode;
            start.maxBytes = startMaxBytes;
        }
        return runGeneration(env, ctxHandle, modelHandle, appliedIn, maxTokens, sink, start);
    })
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

        const common_chat_msg msg =
                parseWithKeptParser(applied.value("parser", std::string()), text, isPartial == JNI_TRUE);
        return utf8ToByteArray(env, msg.to_json_oaicompat().dump());
    })
}

// nativeParseChat for the parser the applied blob names by its "parser" id. A reply is parsed
// many times while it streams, and the blob carries the whole prompt: the caller reads the id out
// of it once per generation and hands only that to each parse.
extern "C" JNIEXPORT jbyteArray JNICALL
Java_me_rerere_llamacpp_LlamaCppJni_nativeParseReply(
        JNIEnv *env, jobject, jbyteArray textIn, jboolean isPartial, jstring parserIdIn) {
    JNI_GUARD(env, nullptr, {
        const common_chat_msg msg = parseWithKeptParser(
                jstringToUtf8(env, parserIdIn), byteArrayToUtf8(env, textIn), isPartial == JNI_TRUE);
        return utf8ToByteArray(env, msg.to_json_oaicompat().dump());
    })
}
