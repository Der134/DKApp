#include <jni.h>
#include <android/log.h>
#include <malloc.h>
#include <algorithm>
#include <chrono>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "jni_utf8_utils.h"
#include "llama.h"

#define LOG_TAG "DKAppLlamaJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

std::once_flag g_backend_once;

enum class ChatTemplateKind {
    LLAMA_DEFAULT = 0,
    HUNYUAN_USER_ASSISTANT = 1, // Hy-MT3-1.8B: <｜hy_User｜>...<｜hy_Assistant｜>
    HUNYUAN_EXTRA0 = 2          // Hy-MT3-7B:   <|startoftext|>...<|extra_0|>
};

struct LlamaSession {
    llama_model * model = nullptr;
    const llama_vocab * vocab = nullptr;
    llama_context * ctx = nullptr;
    llama_batch_ext * batch = nullptr;
    int32_t n_ctx = 2048;
    int32_t n_batch = 512;
    int32_t n_threads = 3;
    int32_t prefix_tokens = 0;
    ChatTemplateKind chat_template_kind = ChatTemplateKind::LLAMA_DEFAULT;
};

using dkapp_jni_utf8::jstring_to_utf8;
using dkapp_jni_utf8::pop_complete_utf8_prefix;
using dkapp_jni_utf8::utf8_to_jstring;

static double ms_since(const std::chrono::steady_clock::time_point & t0) {
    return std::chrono::duration<double, std::milli>(std::chrono::steady_clock::now() - t0).count();
}

static bool tokenize_text(
    const llama_vocab * vocab,
    const std::string & text,
    bool add_special,
    bool parse_special,
    std::vector<llama_token> & out_tokens
) {
    if (text.empty()) {
        out_tokens.clear();
        return true;
    }
    int32_t n = -llama_tokenize(
        vocab,
        text.c_str(),
        static_cast<int32_t>(text.size()),
        nullptr,
        0,
        add_special,
        parse_special
    );
    if (n <= 0) {
        return false;
    }
    out_tokens.resize(static_cast<size_t>(n));
    int32_t actual = llama_tokenize(
        vocab,
        text.c_str(),
        static_cast<int32_t>(text.size()),
        out_tokens.data(),
        static_cast<int32_t>(out_tokens.size()),
        add_special,
        parse_special
    );
    if (actual < 0) {
        return false;
    }
    out_tokens.resize(static_cast<size_t>(actual));
    return true;
}

static bool eval_tokens_chunked(
    LlamaSession * s,
    const std::vector<llama_token> & tokens,
    llama_pos start_pos,
    bool output_last_logits
) {
    if (tokens.empty()) return true;
    const int32_t total = static_cast<int32_t>(tokens.size());
    int32_t offset = 0;
    while (offset < total) {
        const int32_t chunk = std::min(total - offset, s->n_batch);
        llama_batch_ext_clear(s->batch);
        for (int32_t i = 0; i < chunk; ++i) {
            const int32_t idx = llama_batch_ext_add_token(s->batch, 0, tokens[offset + i]);
            if (idx < 0) {
                LOGE("llama_batch_ext_add_token failed at %d", idx);
                return false;
            }
            const llama_pos pos = start_pos + offset + i;
            if (!llama_batch_ext_set_pos(s->batch, idx, &pos)) {
                LOGE("llama_batch_ext_set_pos failed at idx %d", idx);
                return false;
            }
        }
        const bool is_final_chunk = (offset + chunk == total);
        if (output_last_logits && is_final_chunk) {
            llama_batch_ext_set_output_logits(s->batch, chunk - 1, true);
        }
        const int32_t rc = llama_process(s->ctx, LLAMA_PROCESS_TYPE_DECODE, s->batch);
        if (rc != 0) {
            LOGE("llama_process failed with rc=%d at pos=%d", rc, start_pos + offset);
            return false;
        }
        offset += chunk;
    }
    return true;
}

static std::string wrap_user_prefix(const LlamaSession * s, const std::string & prefix) {
    if (s->chat_template_kind == ChatTemplateKind::HUNYUAN_USER_ASSISTANT) {
        return std::string("<｜hy_begin▁of▁sentence｜><｜hy_User｜>") + prefix;
    }
    if (s->chat_template_kind == ChatTemplateKind::HUNYUAN_EXTRA0) {
        return std::string("<|startoftext|>") + prefix;
    }
    return prefix;
}

static std::string wrap_user_suffix(const LlamaSession * s, const std::string & suffix) {
    if (s->chat_template_kind == ChatTemplateKind::HUNYUAN_USER_ASSISTANT) {
        return suffix + std::string("<｜hy_Assistant｜>");
    }
    if (s->chat_template_kind == ChatTemplateKind::HUNYUAN_EXTRA0) {
        return suffix + std::string("<|extra_0|>");
    }
    return suffix;
}

static std::string wrap_full_user_prompt(const LlamaSession * s, const std::string & prompt) {
    if (s->chat_template_kind == ChatTemplateKind::HUNYUAN_USER_ASSISTANT) {
        return std::string("<｜hy_begin▁of▁sentence｜><｜hy_User｜>") + prompt + std::string("<｜hy_Assistant｜>");
    }
    if (s->chat_template_kind == ChatTemplateKind::HUNYUAN_EXTRA0) {
        return std::string("<|startoftext|>") + prompt + std::string("<|extra_0|>");
    }
    const char * tmpl = llama_model_chat_template(s->model, nullptr);
    if (tmpl != nullptr) {
        llama_chat_message msg{ "user", prompt.c_str() };
        int32_t needed = llama_chat_apply_template(tmpl, &msg, 1, true, nullptr, 0);
        if (needed > 0) {
            std::string formatted(static_cast<size_t>(needed) + 1, '\0');
            int32_t written = llama_chat_apply_template(
                tmpl, &msg, 1, true, &formatted[0], static_cast<int32_t>(formatted.size())
            );
            if (written > 0) {
                formatted.resize(static_cast<size_t>(written));
                return formatted;
            }
        }
    }
    return prompt;
}

static void report_metrics(
    JNIEnv * env,
    jobject sink,
    int32_t prompt_tokens,
    int32_t generated_tokens,
    double prefill_ms,
    double ttft_ms,
    double decode_ms,
    double tokens_per_sec,
    const std::string & full_text,
    const std::string & error_msg
) {
    if (sink == nullptr) return;
    if (env->ExceptionCheck()) return;
    jclass cls = env->GetObjectClass(sink);
    if (cls == nullptr || env->ExceptionCheck()) {
        if (cls != nullptr) env->DeleteLocalRef(cls);
        return;
    }
    jmethodID mid = env->GetMethodID(
        cls,
        "onMetrics",
        "(IIDDDDLjava/lang/String;Ljava/lang/String;)V"
    );
    if (mid == nullptr || env->ExceptionCheck()) {
        env->DeleteLocalRef(cls);
        return;
    }
    jstring j_text = utf8_to_jstring(env, full_text);
    if (env->ExceptionCheck()) {
        if (j_text != nullptr) env->DeleteLocalRef(j_text);
        env->DeleteLocalRef(cls);
        return;
    }
    jstring j_err = error_msg.empty() ? nullptr : utf8_to_jstring(env, error_msg);
    if (env->ExceptionCheck()) {
        if (j_text != nullptr) env->DeleteLocalRef(j_text);
        if (j_err != nullptr) env->DeleteLocalRef(j_err);
        env->DeleteLocalRef(cls);
        return;
    }
    env->CallVoidMethod(
        sink,
        mid,
        static_cast<jint>(prompt_tokens),
        static_cast<jint>(generated_tokens),
        static_cast<jdouble>(prefill_ms),
        static_cast<jdouble>(ttft_ms),
        static_cast<jdouble>(decode_ms),
        static_cast<jdouble>(tokens_per_sec),
        j_text,
        j_err
    );
    if (j_text != nullptr) env->DeleteLocalRef(j_text);
    if (j_err != nullptr) env->DeleteLocalRef(j_err);
    env->DeleteLocalRef(cls);
    // 遇指标回调异常时保留挂起异常并直接传播给调用方
    if (env->ExceptionCheck()) {
        LOGE("Exception thrown inside TranslateSink.onMetrics callback");
    }
}

static void purge_native_heap() {
#ifdef M_PURGE_ALL
    mallopt(M_PURGE_ALL, 0);
#elif defined(M_PURGE)
    mallopt(M_PURGE, 0);
#endif
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_dkapp_mt_LlamaBridge_nativeInit(
    JNIEnv * env,
    jobject /* thiz */,
    jstring j_model_path,
    jint n_ctx,
    jint n_threads
) {
    std::call_once(g_backend_once, []() {
        llama_backend_init();
    });

    const char * model_path_c = env->GetStringUTFChars(j_model_path, nullptr);
    if (model_path_c == nullptr) return 0L;
    std::string model_path(model_path_c);
    env->ReleaseStringUTFChars(j_model_path, model_path_c);

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;
    // 关闭 mmap，防止与 GGML_CPU_REPACK 权重重排同时产生双份物理页常驻
    mparams.load_mode = LLAMA_LOAD_MODE_NONE;

    llama_model * model = llama_model_load_from_file(model_path.c_str(), mparams);
    if (model == nullptr) {
        LOGE("Failed to load GGUF model: %s", model_path.c_str());
        return 0L;
    }

    const int32_t clamped_threads = std::max(1, std::min(8, static_cast<int32_t>(n_threads)));
    const int32_t ctx_size = std::max(512, static_cast<int32_t>(n_ctx));
    const int32_t batch_size = std::min(512, ctx_size);

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = static_cast<uint32_t>(ctx_size);
    cparams.n_batch = static_cast<uint32_t>(batch_size);
    cparams.n_threads = clamped_threads;
    cparams.n_threads_batch = clamped_threads;
    cparams.no_perf = true;

    llama_context * ctx = llama_init_from_model(model, cparams);
    if (ctx == nullptr) {
        LOGE("Failed to init llama_context");
        llama_model_free(model);
        return 0L;
    }

    llama_batch_ext * batch = llama_batch_ext_init(ctx);
    if (batch == nullptr) {
        LOGE("Failed to init llama_batch_ext");
        llama_free(ctx);
        llama_model_free(model);
        return 0L;
    }

    auto * session = new LlamaSession();
    session->model = model;
    session->vocab = llama_model_get_vocab(model);
    session->ctx = ctx;
    session->batch = batch;
    session->n_ctx = ctx_size;
    session->n_batch = batch_size;
    session->n_threads = clamped_threads;

    const char * tmpl = llama_model_chat_template(model, nullptr);
    if (tmpl != nullptr && std::strstr(tmpl, "<｜hy_User｜>") != nullptr) {
        session->chat_template_kind = ChatTemplateKind::HUNYUAN_USER_ASSISTANT;
    } else if (tmpl != nullptr && std::strstr(tmpl, "<|extra_0|>") != nullptr) {
        session->chat_template_kind = ChatTemplateKind::HUNYUAN_EXTRA0;
    } else if (tmpl == nullptr) {
        char arch_buf[64] = {0};
        llama_model_meta_val_str(model, "general.architecture", arch_buf, sizeof(arch_buf));
        if (std::strstr(arch_buf, "hunyuan") != nullptr) {
            session->chat_template_kind = ChatTemplateKind::HUNYUAN_USER_ASSISTANT;
        }
    }

    LOGI("Loaded GGUF=%s (threads=%d, tmpl_kind=%d)", model_path.c_str(), clamped_threads, static_cast<int>(session->chat_template_kind));
    return reinterpret_cast<jlong>(session);
}

JNIEXPORT void JNICALL
Java_com_dkapp_mt_LlamaBridge_nativeSetThreads(
    JNIEnv * /* env */,
    jobject /* thiz */,
    jlong handle,
    jint n_threads
) {
    auto * s = reinterpret_cast<LlamaSession *>(handle);
    if (s == nullptr || s->ctx == nullptr) return;
    const int32_t clamped = std::max(1, std::min(8, static_cast<int32_t>(n_threads)));
    s->n_threads = clamped;
    llama_set_n_threads(s->ctx, clamped, clamped);
}

JNIEXPORT jdouble JNICALL
Java_com_dkapp_mt_LlamaBridge_nativeWarmupPrefix(
    JNIEnv * env,
    jobject /* thiz */,
    jlong handle,
    jstring j_prefix
) {
    auto * s = reinterpret_cast<LlamaSession *>(handle);
    if (s == nullptr || s->ctx == nullptr || j_prefix == nullptr) return -1.0;

    std::string prefix_raw;
    if (!jstring_to_utf8(env, j_prefix, prefix_raw)) return -1.0;

    const std::string wrapped = wrap_user_prefix(s, prefix_raw);
    const bool add_special = (s->chat_template_kind == ChatTemplateKind::LLAMA_DEFAULT);
    std::vector<llama_token> tokens;
    if (!tokenize_text(s->vocab, wrapped, add_special, true, tokens) || tokens.empty()) {
        return -1.0;
    }
    if (static_cast<int32_t>(tokens.size()) >= s->n_ctx - 64) {
        return -2.0;
    }

    const auto t0 = std::chrono::steady_clock::now();
    llama_memory_clear(llama_get_memory(s->ctx), false);
    if (!eval_tokens_chunked(s, tokens, 0, false)) {
        s->prefix_tokens = 0;
        return -3.0;
    }
    s->prefix_tokens = static_cast<int32_t>(tokens.size());
    return ms_since(t0);
}

JNIEXPORT void JNICALL
Java_com_dkapp_mt_LlamaBridge_nativeTranslate(
    JNIEnv * env,
    jobject /* thiz */,
    jlong handle,
    jstring j_prompt_or_suffix,
    jboolean use_prefix_cache,
    jint max_tokens,
    jobject sink
) {
    auto * s = reinterpret_cast<LlamaSession *>(handle);
    if (s == nullptr || s->ctx == nullptr || j_prompt_or_suffix == nullptr) {
        report_metrics(env, sink, 0, 0, 0.0, 0.0, 0.0, 0.0, "", "LlamaSession 未初始化");
        return;
    }

    std::string input_text;
    if (!jstring_to_utf8(env, j_prompt_or_suffix, input_text)) {
        if (env->ExceptionCheck()) return;
        report_metrics(env, sink, 0, 0, 0.0, 0.0, 0.0, 0.0, "", "输入字符串转换失败");
        return;
    }

    const auto t_start = std::chrono::steady_clock::now();

    const bool can_use_prefix = (use_prefix_cache == JNI_TRUE && s->prefix_tokens > 0);
    std::vector<llama_token> tokens;
    llama_pos start_pos = 0;

    if (can_use_prefix) {
        const std::string suffix_wrapped = wrap_user_suffix(s, input_text);
        if (!tokenize_text(s->vocab, suffix_wrapped, false, true, tokens) || tokens.empty()) {
            report_metrics(env, sink, 0, 0, 0.0, 0.0, 0.0, 0.0, "", "Suffix 分词失败");
            return;
        }
        llama_memory_t mem = llama_get_memory(s->ctx);
        if (!llama_memory_seq_rm(mem, 0, s->prefix_tokens, -1)) {
            llama_memory_clear(mem, false);
            s->prefix_tokens = 0;
            report_metrics(env, sink, 0, 0, 0.0, 0.0, 0.0, 0.0, "", "KV 前缀缓存裁剪失败，请重新预热");
            return;
        }
        start_pos = s->prefix_tokens;
    } else {
        llama_memory_clear(llama_get_memory(s->ctx), false);
        s->prefix_tokens = 0;
        const std::string full_wrapped = wrap_full_user_prompt(s, input_text);
        const bool add_special = (s->chat_template_kind == ChatTemplateKind::LLAMA_DEFAULT);
        if (!tokenize_text(s->vocab, full_wrapped, add_special, true, tokens) || tokens.empty()) {
            report_metrics(env, sink, 0, 0, 0.0, 0.0, 0.0, 0.0, "", "Prompt 分词失败");
            return;
        }
        start_pos = 0;
    }

    const int32_t prompt_token_count = static_cast<int32_t>(tokens.size());
    const int32_t remaining = s->n_ctx - start_pos - prompt_token_count - 2;
    if (remaining <= 0 || max_tokens <= 0) {
        llama_memory_clear(llama_get_memory(s->ctx), false);
        s->prefix_tokens = 0;
        report_metrics(env, sink, prompt_token_count, 0, 0.0, 0.0, 0.0, 0.0, "", "上下文长度不足");
        return;
    }
    const int32_t max_predict = std::min(static_cast<int32_t>(max_tokens), remaining);

    if (!eval_tokens_chunked(s, tokens, start_pos, true)) {
        s->prefix_tokens = 0;
        report_metrics(env, sink, prompt_token_count, 0, 0.0, 0.0, 0.0, 0.0, "", "Prefill 解码失败");
        return;
    }
    const double prefill_ms = ms_since(t_start);

    // 与云端 llama-server 主门禁对齐：greedy + repeat_penalty 1.05, last_n=64
    auto sparams = llama_sampler_chain_default_params();
    sparams.no_perf = true;
    llama_sampler * smpl = llama_sampler_chain_init(sparams);
    const int32_t n_vocab = llama_vocab_n_tokens(s->vocab);
    llama_sampler_chain_add(smpl, llama_sampler_init_penalties(n_vocab, 64, 1.05f, 0.0f, 0.0f));
    llama_sampler_chain_add(smpl, llama_sampler_init_greedy());

    jclass sink_cls = sink != nullptr ? env->GetObjectClass(sink) : nullptr;
    jmethodID on_token_mid = sink_cls != nullptr
        ? env->GetMethodID(sink_cls, "onToken", "(Ljava/lang/String;)V")
        : nullptr;

    std::string full_output;
    std::string pending_utf8;
    std::string decode_error;
    bool had_callback_exception = false;
    int32_t generated = 0;
    double ttft_ms = prefill_ms;
    llama_pos cur_pos = start_pos + prompt_token_count;
    const auto t_decode_start = std::chrono::steady_clock::now();

    for (int32_t step = 0; step < max_predict; ++step) {
        const llama_token next_id = llama_sampler_sample(smpl, s->ctx, -1);
        if (llama_vocab_is_eog(s->vocab, next_id)) {
            break;
        }

        char piece_buf[256];
        const int32_t piece_len = llama_token_to_piece(
            s->vocab, next_id, piece_buf, sizeof(piece_buf), 0, false
        );
        if (piece_len > 0) {
            full_output.append(piece_buf, static_cast<size_t>(piece_len));
            pending_utf8.append(piece_buf, static_cast<size_t>(piece_len));
            if (generated == 0) {
                ttft_ms = ms_since(t_start);
            }
            if (on_token_mid != nullptr && sink != nullptr) {
                const std::string ready = pop_complete_utf8_prefix(pending_utf8);
                if (!ready.empty()) {
                    jstring j_piece = utf8_to_jstring(env, ready);
                    if (j_piece != nullptr) {
                        env->CallVoidMethod(sink, on_token_mid, j_piece);
                        env->DeleteLocalRef(j_piece);
                        if (env->ExceptionCheck()) {
                            had_callback_exception = true;
                            s->prefix_tokens = 0;
                            llama_memory_clear(llama_get_memory(s->ctx), false);
                            break;
                        }
                    } else if (env->ExceptionCheck()) {
                        had_callback_exception = true;
                        s->prefix_tokens = 0;
                        llama_memory_clear(llama_get_memory(s->ctx), false);
                        break;
                    }
                }
            }
        } else if (generated == 0) {
            ttft_ms = ms_since(t_start);
        }
        generated++;

        llama_batch_ext_clear(s->batch);
        const int32_t idx = llama_batch_ext_add_token(s->batch, 0, next_id);
        llama_batch_ext_set_pos(s->batch, idx, &cur_pos);
        llama_batch_ext_set_output_logits(s->batch, 0, true);
        const int32_t rc = llama_process(s->ctx, LLAMA_PROCESS_TYPE_DECODE, s->batch);
        if (rc != 0) {
            decode_error = std::string("Decode 解码失败 (rc=") + std::to_string(rc) + ")";
            s->prefix_tokens = 0;
            llama_memory_clear(llama_get_memory(s->ctx), false);
            break;
        }
        cur_pos++;
    }

    if (!had_callback_exception && !pending_utf8.empty() && on_token_mid != nullptr && sink != nullptr) {
        jstring j_tail = utf8_to_jstring(env, pending_utf8);
        if (j_tail != nullptr) {
            env->CallVoidMethod(sink, on_token_mid, j_tail);
            env->DeleteLocalRef(j_tail);
            if (env->ExceptionCheck()) {
                had_callback_exception = true;
                s->prefix_tokens = 0;
                llama_memory_clear(llama_get_memory(s->ctx), false);
            }
        } else if (env->ExceptionCheck()) {
            had_callback_exception = true;
            s->prefix_tokens = 0;
            llama_memory_clear(llama_get_memory(s->ctx), false);
        }
    }

    const double decode_ms = ms_since(t_decode_start);
    const double tps = decode_ms > 0.0 ? (generated * 1000.0 / decode_ms) : 0.0;

    if (sink_cls != nullptr) env->DeleteLocalRef(sink_cls);
    llama_sampler_free(smpl);

    if (had_callback_exception) {
        // 保留并传播原始 Java/Kotlin 回调异常，绝不静默上报成功
        return;
    }

    report_metrics(
        env,
        sink,
        prompt_token_count,
        generated,
        prefill_ms,
        ttft_ms,
        decode_ms,
        tps,
        full_output,
        decode_error
    );
}

JNIEXPORT void JNICALL
Java_com_dkapp_mt_LlamaBridge_nativeRelease(
    JNIEnv * /* env */,
    jobject /* thiz */,
    jlong handle
) {
    auto * s = reinterpret_cast<LlamaSession *>(handle);
    if (s == nullptr) return;
    if (s->batch != nullptr) {
        llama_batch_ext_free(s->batch);
        s->batch = nullptr;
    }
    if (s->ctx != nullptr) {
        llama_free(s->ctx);
        s->ctx = nullptr;
    }
    if (s->model != nullptr) {
        llama_model_free(s->model);
        s->model = nullptr;
    }
    delete s;
    purge_native_heap();
    LOGI("Released LlamaSession");
}

JNIEXPORT void JNICALL
Java_com_dkapp_mt_LlamaBridge_nativeTrimMemory(
    JNIEnv * /* env */,
    jobject /* thiz */
) {
    purge_native_heap();
}

} // extern "C"
