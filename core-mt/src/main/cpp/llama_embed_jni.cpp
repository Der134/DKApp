#include <jni.h>
#include <android/log.h>
#include <malloc.h>
#include <algorithm>
#include <cmath>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"

#define LOG_TAG "DKAppEmbedJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

std::once_flag g_embed_backend_once;

struct EmbedContextHandle {
    llama_model * model = nullptr;
    const llama_vocab * vocab = nullptr;
    llama_context * ctx = nullptr;
    llama_batch_ext * batch = nullptr;
    int32_t n_ctx = 512;
    int32_t n_embd_out = 768;
    int32_t n_threads = 4;
    bool has_encoder = false;
    std::mutex mtx;
};

static bool tokenize_embed_text(
    const llama_vocab * vocab,
    const std::string & text,
    int32_t max_tokens,
    std::vector<llama_token> & out_tokens
) {
    out_tokens.clear();
    if (text.empty() || vocab == nullptr || max_tokens <= 0) {
        return false;
    }
    int32_t needed = -llama_tokenize(
        vocab,
        text.c_str(),
        static_cast<int32_t>(text.size()),
        nullptr,
        0,
        /*add_special=*/true,
        /*parse_special=*/false
    );
    if (needed <= 0) {
        return false;
    }
    out_tokens.resize(static_cast<size_t>(needed));
    int32_t actual = llama_tokenize(
        vocab,
        text.c_str(),
        static_cast<int32_t>(text.size()),
        out_tokens.data(),
        static_cast<int32_t>(out_tokens.size()),
        /*add_special=*/true,
        /*parse_special=*/false
    );
    if (actual <= 0) {
        return false;
    }
    out_tokens.resize(static_cast<size_t>(actual));
    if (static_cast<int32_t>(out_tokens.size()) > max_tokens) {
        out_tokens.resize(static_cast<size_t>(max_tokens));
        const llama_token eos = llama_vocab_eos(vocab);
        if (eos != LLAMA_TOKEN_NULL) {
            out_tokens.back() = eos;
        }
    }
    return !out_tokens.empty();
}

static void purge_embed_native_heap() {
#ifdef M_PURGE_ALL
    mallopt(M_PURGE_ALL, 0);
#elif defined(M_PURGE)
    mallopt(M_PURGE, 0);
#endif
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_dkapp_mt_LlamaEmbedBridge_nativeEmbedInit(
    JNIEnv * env,
    jobject /* thiz */,
    jstring j_model_path,
    jint n_ctx,
    jint n_threads
) {
    if (j_model_path == nullptr) return 0L;

    std::call_once(g_embed_backend_once, []() {
        llama_backend_init();
    });

    const char * path_c = env->GetStringUTFChars(j_model_path, nullptr);
    if (path_c == nullptr) return 0L;
    std::string model_path(path_c);
    env->ReleaseStringUTFChars(j_model_path, path_c);

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;
    // 与 llama_jni.cpp 保持一致：禁用 mmap，确保卸载 release() 后原生内存立即干净回落
    mparams.load_mode = LLAMA_LOAD_MODE_NONE;

    llama_model * model = llama_model_load_from_file(model_path.c_str(), mparams);
    if (model == nullptr) {
        LOGE("Failed to load EmbeddingGemma2 GGUF: %s", model_path.c_str());
        return 0L;
    }

    const int32_t n_embd_out = llama_model_n_embd_out(model);
    if (n_embd_out < 256) {
        LOGE("Unexpected n_embd_out=%d (<256) for embedding model: %s", n_embd_out, model_path.c_str());
        llama_model_free(model);
        return 0L;
    }

    const int32_t ctx_size = std::clamp<int32_t>(static_cast<int32_t>(n_ctx), 128, 2048);
    const int32_t clamped_threads = std::clamp<int32_t>(static_cast<int32_t>(n_threads), 1, 8);

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = static_cast<uint32_t>(ctx_size);
    cparams.n_batch = static_cast<uint32_t>(ctx_size);
    // 非因果双向注意力硬性要求 n_ubatch == n_batch
    cparams.n_ubatch = static_cast<uint32_t>(ctx_size);
    cparams.embeddings = true;
    cparams.pooling_type = LLAMA_POOLING_TYPE_MEAN;
    cparams.attention_type = LLAMA_ATTENTION_TYPE_NON_CAUSAL;
    cparams.n_threads = clamped_threads;
    cparams.n_threads_batch = clamped_threads;
    cparams.no_perf = true;

    llama_context * ctx = llama_init_from_model(model, cparams);
    if (ctx == nullptr) {
        LOGE("Failed to create embedding llama_context");
        llama_model_free(model);
        return 0L;
    }

    llama_batch_ext * batch = llama_batch_ext_init(ctx);
    if (batch == nullptr) {
        LOGE("Failed to init llama_batch_ext for embedding");
        llama_free(ctx);
        llama_model_free(model);
        return 0L;
    }

    auto * handle = new EmbedContextHandle();
    handle->model = model;
    handle->vocab = llama_model_get_vocab(model);
    handle->ctx = ctx;
    handle->batch = batch;
    handle->n_ctx = ctx_size;
    handle->n_embd_out = n_embd_out;
    handle->n_threads = clamped_threads;
    handle->has_encoder = llama_model_has_encoder(model);

    LOGI(
        "Loaded EmbeddingGemma2=%s (n_embd_out=%d, n_ctx=%d, threads=%d, has_encoder=%d)",
        model_path.c_str(),
        n_embd_out,
        ctx_size,
        clamped_threads,
        handle->has_encoder ? 1 : 0
    );
    return reinterpret_cast<jlong>(handle);
}

JNIEXPORT void JNICALL
Java_com_dkapp_mt_LlamaEmbedBridge_nativeEmbedSetThreads(
    JNIEnv * /* env */,
    jobject /* thiz */,
    jlong handlePtr,
    jint n_threads
) {
    auto * handle = reinterpret_cast<EmbedContextHandle *>(handlePtr);
    if (handle == nullptr) return;
    std::lock_guard<std::mutex> lock(handle->mtx);
    if (handle->ctx == nullptr) return;
    const int32_t clamped = std::clamp<int32_t>(static_cast<int32_t>(n_threads), 1, 8);
    if (handle->n_threads != clamped) {
        handle->n_threads = clamped;
        llama_set_n_threads(handle->ctx, clamped, clamped);
    }
}

JNIEXPORT jfloatArray JNICALL
Java_com_dkapp_mt_LlamaEmbedBridge_nativeEmbedEncode(
    JNIEnv * env,
    jobject /* thiz */,
    jlong handlePtr,
    jstring j_text,
    jint target_dim
) {
    auto * handle = reinterpret_cast<EmbedContextHandle *>(handlePtr);
    if (handle == nullptr || j_text == nullptr) return nullptr;

    const char * text_c = env->GetStringUTFChars(j_text, nullptr);
    if (text_c == nullptr) return nullptr;
    std::string text(text_c);
    env->ReleaseStringUTFChars(j_text, text_c);

    std::lock_guard<std::mutex> lock(handle->mtx);
    if (handle->ctx == nullptr || handle->vocab == nullptr || handle->batch == nullptr) {
        return nullptr;
    }

    std::vector<llama_token> tokens;
    if (!tokenize_embed_text(handle->vocab, text, handle->n_ctx, tokens)) {
        LOGE("Failed to tokenize embedding input (len=%zu)", text.size());
        return nullptr;
    }

    if (llama_memory_t mem = llama_get_memory(handle->ctx)) {
        llama_memory_clear(mem, true);
    }

    llama_batch_ext_clear(handle->batch);
    const int32_t count = static_cast<int32_t>(tokens.size());
    for (int32_t i = 0; i < count; ++i) {
        const int32_t idx = llama_batch_ext_add_token(handle->batch, 0, tokens[i]);
        if (idx < 0) {
            LOGE("llama_batch_ext_add_token failed at %d (err=%d)", i, idx);
            return nullptr;
        }
        const llama_pos pos = static_cast<llama_pos>(i);
        if (!llama_batch_ext_set_pos(handle->batch, idx, &pos)) {
            LOGE("llama_batch_ext_set_pos failed at idx=%d", idx);
            return nullptr;
        }
        if (!llama_batch_ext_set_output_embd(handle->batch, idx, true)) {
            LOGE("llama_batch_ext_set_output_embd failed at idx=%d", idx);
            return nullptr;
        }
    }

    const llama_process_type ptype =
        handle->has_encoder ? LLAMA_PROCESS_TYPE_ENCODE : LLAMA_PROCESS_TYPE_DECODE;
    const int32_t rc = llama_process(handle->ctx, ptype, handle->batch);
    if (rc < 0) {
        LOGE("llama_process failed for embedding rc=%d (n_tokens=%d)", rc, count);
        return nullptr;
    }

    const float * raw = llama_get_embeddings_seq(handle->ctx, 0);
    if (raw == nullptr) {
        raw = llama_get_embeddings_ith(handle->ctx, -1);
    }
    if (raw == nullptr) {
        LOGE("llama_get_embeddings_seq/ith returned nullptr");
        return nullptr;
    }

    const int32_t out_dim = std::clamp<int32_t>(static_cast<int32_t>(target_dim), 64, handle->n_embd_out);
    std::vector<float> normalized(static_cast<size_t>(out_dim), 0.0f);

    double norm_sq = 0.0;
    for (int32_t i = 0; i < out_dim; ++i) {
        const double v = static_cast<double>(raw[i]);
        norm_sq += v * v;
    }
    const double norm = std::sqrt(norm_sq);
    const double inv = (norm > 1e-12) ? (1.0 / norm) : 0.0;
    for (int32_t i = 0; i < out_dim; ++i) {
        normalized[static_cast<size_t>(i)] = static_cast<float>(static_cast<double>(raw[i]) * inv);
    }

    jfloatArray out_arr = env->NewFloatArray(out_dim);
    if (out_arr == nullptr) {
        return nullptr;
    }
    env->SetFloatArrayRegion(out_arr, 0, out_dim, normalized.data());
    return out_arr;
}

JNIEXPORT void JNICALL
Java_com_dkapp_mt_LlamaEmbedBridge_nativeEmbedRelease(
    JNIEnv * /* env */,
    jobject /* thiz */,
    jlong handlePtr
) {
    auto * handle = reinterpret_cast<EmbedContextHandle *>(handlePtr);
    if (handle == nullptr) return;
    {
        std::lock_guard<std::mutex> lock(handle->mtx);
        if (handle->batch != nullptr) {
            llama_batch_ext_free(handle->batch);
            handle->batch = nullptr;
        }
        if (handle->ctx != nullptr) {
            llama_free(handle->ctx);
            handle->ctx = nullptr;
        }
        if (handle->model != nullptr) {
            llama_model_free(handle->model);
            handle->model = nullptr;
        }
        handle->vocab = nullptr;
    }
    delete handle;
    // 绝不调用 llama_backend_free()，避免破坏同进程驻留的 Hy-MT3 后端
    purge_embed_native_heap();
    LOGI("Released EmbeddingGemma2 handle and purged native heap");
}

} // extern "C"
