#include <jni.h>
#include <android/log.h>
#include <malloc.h>
#include <algorithm>
#include <chrono>
#include <cstring>
#include <limits>
#include <mutex>
#include <string>
#include <utility>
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
    std::vector<llama_token> prefix_tokens;
    bool prefix_pending = false;
    std::vector<llama_token> cached_input_tokens;
    bool kv_dirty = false;
    ChatTemplateKind chat_template_kind = ChatTemplateKind::LLAMA_DEFAULT;
};

static bool supports_prefix_cache_template(const LlamaSession * s) {
    return s != nullptr && (
        s->chat_template_kind == ChatTemplateKind::HUNYUAN_USER_ASSISTANT ||
        s->chat_template_kind == ChatTemplateKind::HUNYUAN_EXTRA0
    );
}

static void clear_prefix_cache(LlamaSession * s) {
    if (s == nullptr) return;
    s->prefix_tokens.clear();
    s->cached_input_tokens.clear();
    s->prefix_pending = false;
    if (s->ctx != nullptr) {
        llama_memory_t mem = llama_get_memory(s->ctx);
        if (mem != nullptr) {
            llama_memory_clear(mem, false);
        }
    }
    s->kv_dirty = false;
}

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
    std::vector<llama_token> & out_tokens,
    int32_t capacity_hint = 0
) {
    if (text.empty()) {
        out_tokens.clear();
        return true;
    }
    if (text.size() > static_cast<size_t>(std::numeric_limits<int32_t>::max())) {
        out_tokens.clear();
        return false;
    }
    const int32_t text_len = static_cast<int32_t>(text.size());
    // 单次分词：按字节长度预估容量（上限受 capacity_hint 约束），不足时仅按精确需求扩容重试一次。
    const size_t min_guess = (text.size() <= static_cast<size_t>(std::numeric_limits<int32_t>::max() - 8))
        ? (text.size() + 8)
        : static_cast<size_t>(std::numeric_limits<int32_t>::max());
    size_t initial_cap = min_guess;
    if (capacity_hint > 0 && static_cast<size_t>(capacity_hint) < initial_cap) {
        initial_cap = static_cast<size_t>(capacity_hint);
    }
    initial_cap = std::max<size_t>(initial_cap, 16);
    out_tokens.resize(initial_cap);
    int32_t actual = llama_tokenize(
        vocab,
        text.c_str(),
        text_len,
        out_tokens.data(),
        static_cast<int32_t>(out_tokens.size()),
        add_special,
        parse_special
    );
    if (actual < 0) {
        if (actual == std::numeric_limits<int32_t>::min()) {
            out_tokens.clear();
            return false;
        }
        const int32_t needed = -actual;
        if (needed <= 0) {
            out_tokens.clear();
            return false;
        }
        out_tokens.resize(static_cast<size_t>(needed));
        actual = llama_tokenize(
            vocab,
            text.c_str(),
            text_len,
            out_tokens.data(),
            static_cast<int32_t>(out_tokens.size()),
            add_special,
            parse_special
        );
        if (actual < 0) {
            out_tokens.clear();
            return false;
        }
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
        s->kv_dirty = true;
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

    if (j_model_path == nullptr) return 0L;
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
    if (s->n_threads != clamped) s->cached_input_tokens.clear();
    s->n_threads = clamped;
    llama_set_n_threads(s->ctx, clamped, clamped);
}

JNIEXPORT jdouble JNICALL
Java_com_dkapp_mt_LlamaBridge_nativeWarmupPrefix(
    JNIEnv * env,
    jobject /* thiz */,
    jlong handle,
    jstring j_prefix,
    jboolean prepare_only
) {
    auto * s = reinterpret_cast<LlamaSession *>(handle);
    if (s == nullptr || s->ctx == nullptr) return -1.0;

    // 显式预热开始或失败不得保留旧前缀状态
    clear_prefix_cache(s);

    if (j_prefix == nullptr) return -1.0;

    std::string prefix_raw;
    if (!jstring_to_utf8(env, j_prefix, prefix_raw)) return -1.0;

    if (!supports_prefix_cache_template(s)) {
        return -4.0;
    }

    const auto t0 = std::chrono::steady_clock::now();
    const std::string wrapped = wrap_user_prefix(s, prefix_raw);
    std::vector<llama_token> tokens;
    if (!tokenize_text(s->vocab, wrapped, false, true, tokens, s->n_ctx) || tokens.empty()) {
        return -1.0;
    }
    if (tokens.size() >= static_cast<size_t>(s->n_ctx - 64)) {
        return -2.0;
    }

    if (prepare_only) {
        // Seed the prefix from the first full prefill instead of evaluating two batches.
        s->prefix_tokens = std::move(tokens);
        s->prefix_pending = true;
        return ms_since(t0);
    }
    if (!eval_tokens_chunked(s, tokens, 0, false)) {
        clear_prefix_cache(s);
        return -3.0;
    }
    s->prefix_tokens = std::move(tokens);
    return ms_since(t0);
}

JNIEXPORT jint JNICALL
Java_com_dkapp_mt_LlamaBridge_nativeTranslateScoped(
    JNIEnv * env,
    jobject /* thiz */,
    jlong handle,
    jstring j_prompt_or_suffix,
    jboolean use_prefix_cache,
    jintArray input_reuse,
    jint max_tokens,
    jobject sink
) {
    auto * s = reinterpret_cast<LlamaSession *>(handle);
    if (s == nullptr || s->ctx == nullptr || j_prompt_or_suffix == nullptr) {
        if (s != nullptr) {
            clear_prefix_cache(s);
        }
        report_metrics(env, sink, 0, 0, 0.0, 0.0, 0.0, 0.0, "", "LlamaSession 未初始化");
        return 0;
    }

    std::string input_text;
    if (!jstring_to_utf8(env, j_prompt_or_suffix, input_text)) {
        clear_prefix_cache(s);
        if (env->ExceptionCheck()) return 0;
        report_metrics(env, sink, 0, 0, 0.0, 0.0, 0.0, 0.0, "", "输入字符串转换失败");
        return 0;
    }

    const auto t_start = std::chrono::steady_clock::now();

    // 始终按原 full 模板统一分词；仅在严格校验通过且 seq_rm 成功时复用已预热前缀
    const std::string full_wrapped = wrap_full_user_prompt(s, input_text);
    const bool add_special = (s->chat_template_kind == ChatTemplateKind::LLAMA_DEFAULT);
    std::vector<llama_token> full_tokens;
    if (!tokenize_text(s->vocab, full_wrapped, add_special, true, full_tokens, s->n_ctx) || full_tokens.empty()) {
        clear_prefix_cache(s);
        report_metrics(env, sink, 0, 0, 0.0, 0.0, 0.0, 0.0, "", "Prompt 分词失败");
        return 0;
    }
    const double tokenize_ms = ms_since(t_start);

    if (max_tokens <= 0 || full_tokens.size() >= static_cast<size_t>(s->n_ctx - 2)) {
        const int32_t full_count = static_cast<int32_t>(
            std::min<size_t>(full_tokens.size(), static_cast<size_t>(std::numeric_limits<int32_t>::max()))
        );
        clear_prefix_cache(s);
        report_metrics(env, sink, full_count, 0, 0.0, 0.0, 0.0, 0.0, "", "上下文长度不足");
        return 0;
    }

    const auto t_cache_op = std::chrono::steady_clock::now();
    llama_memory_t mem = llama_get_memory(s->ctx);
    const bool template_ok = supports_prefix_cache_template(s);
    const bool has_prefix = !s->prefix_tokens.empty();
    const bool longer_than_prefix = has_prefix && (full_tokens.size() > s->prefix_tokens.size());
    const bool prefix_equal = longer_than_prefix &&
        std::equal(s->prefix_tokens.begin(), s->prefix_tokens.end(), full_tokens.begin());
    const bool candidate_reuse = (use_prefix_cache == JNI_TRUE) && template_ok && prefix_equal;

    const bool allow_extend = candidate_reuse && input_reuse != nullptr;
    int32_t static_reused_tokens = 0;
    int32_t extended_reused_tokens = 0;
    int32_t reused_prefix_tokens = 0;
    llama_pos start_pos = 0;
    std::vector<llama_token> tokens;
    const char * cache_path = "miss";

    const bool seed_prefix = candidate_reuse && s->prefix_pending;
    s->prefix_pending = false;
    if (seed_prefix) {
        cache_path = "seed";
    } else if (candidate_reuse) {
        if (mem != nullptr && s->kv_dirty) {
            const size_t static_len = s->prefix_tokens.size();
            size_t target_reuse_len = static_len;
            const bool cached_input_valid = allow_extend &&
                !s->cached_input_tokens.empty() &&
                s->cached_input_tokens.size() >= static_len &&
                std::equal(s->prefix_tokens.begin(), s->prefix_tokens.end(), s->cached_input_tokens.begin());
            if (cached_input_valid) {
                // Keep at least the last input token to recompute logits and exclude all prior output tokens.
                const size_t max_reuse = std::min(s->cached_input_tokens.size(), full_tokens.size() - 1);
                while (target_reuse_len < max_reuse &&
                       s->cached_input_tokens[target_reuse_len] == full_tokens[target_reuse_len]) {
                    ++target_reuse_len;
                }
            }
            const llama_pos reuse_pos = static_cast<llama_pos>(target_reuse_len);
            if (llama_memory_seq_rm(mem, 0, reuse_pos, -1)) {
                static_reused_tokens = static_cast<int32_t>(static_len);
                extended_reused_tokens = static_cast<int32_t>(target_reuse_len - static_len);
                reused_prefix_tokens = static_cast<int32_t>(target_reuse_len);
                start_pos = reuse_pos;
                tokens.assign(
                    full_tokens.begin() + static_cast<std::vector<llama_token>::difference_type>(target_reuse_len),
                    full_tokens.end()
                );
                cache_path = (extended_reused_tokens > 0) ? "hit_extended" : "hit";
            } else {
                cache_path = "seq_rm_fail";
            }
        } else {
            cache_path = mem == nullptr ? "no_mem" : "kv_not_dirty";
        }
    } else if (use_prefix_cache != JNI_TRUE) {
        cache_path = "disabled";
    } else if (!template_ok) {
        cache_path = "unsupported_template";
    } else if (!has_prefix) {
        cache_path = "no_prefix";
    } else if (!longer_than_prefix) {
        cache_path = "len_le_prefix";
    } else {
        cache_path = "mismatch";
    }

    s->cached_input_tokens.clear();
    if (reused_prefix_tokens == 0) {
        // 未启用、未预热、模板不支持、前缀 token 失配或 seq_rm 失败：完整安全重建 KV 并如实返回 0
        if (!seed_prefix) s->prefix_tokens.clear();
        if (mem != nullptr && s->kv_dirty) {
            llama_memory_clear(mem, false);
            s->kv_dirty = false;
        }
        start_pos = 0;
        tokens = std::move(full_tokens);
    }
    const double cache_op_ms = ms_since(t_cache_op);

    const size_t full_size = static_cast<size_t>(start_pos) + tokens.size();
    const int32_t prompt_token_count = static_cast<int32_t>(tokens.size());
    const int32_t remaining = s->n_ctx - static_cast<int32_t>(full_size) - 2;
    const int32_t max_predict = std::min(static_cast<int32_t>(max_tokens), remaining);

    const auto t_eval_start = std::chrono::steady_clock::now();
    if (!eval_tokens_chunked(s, tokens, start_pos, true)) {
        clear_prefix_cache(s);
        report_metrics(env, sink, prompt_token_count, 0, 0.0, 0.0, 0.0, 0.0, "", "Prefill 解码失败");
        return 0;
    }
    const auto t_eval_end = std::chrono::steady_clock::now();
    const double eval_ms = std::chrono::duration<double, std::milli>(t_eval_end - t_eval_start).count();
    const double prefill_ms = std::chrono::duration<double, std::milli>(t_eval_end - t_start).count();

    // 与云端 llama-server 主门禁对齐：greedy + repeat_penalty 1.05, last_n=64
    auto sparams = llama_sampler_chain_default_params();
    sparams.no_perf = true;
    llama_sampler * smpl = llama_sampler_chain_init(sparams);
    const int32_t n_vocab = llama_vocab_n_tokens(s->vocab);
    llama_sampler_chain_add(smpl, llama_sampler_init_penalties(n_vocab, 64, 1.05f, 0.0f, 0.0f));
    llama_sampler_chain_add(smpl, llama_sampler_init_greedy());

    jclass sink_cls = sink != nullptr ? env->GetObjectClass(sink) : nullptr;
    if (env->ExceptionCheck()) {
        if (sink_cls != nullptr) env->DeleteLocalRef(sink_cls);
        clear_prefix_cache(s);
        llama_sampler_free(smpl);
        return 0;
    }
    jmethodID on_token_mid = sink_cls != nullptr
        ? env->GetMethodID(sink_cls, "onToken", "(Ljava/lang/String;)V")
        : nullptr;
    if (env->ExceptionCheck()) {
        env->DeleteLocalRef(sink_cls);
        clear_prefix_cache(s);
        llama_sampler_free(smpl);
        return 0;
    }

    std::string full_output;
    std::string pending_utf8;
    std::string decode_error;
    bool had_callback_exception = false;
    int32_t generated = 0;
    double ttft_ms = prefill_ms;
    double first_sample_ms = -1.0;
    double first_utf8_ms = -1.0;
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
                const auto t_first = std::chrono::steady_clock::now();
                ttft_ms = std::chrono::duration<double, std::milli>(t_first - t_start).count();
                first_sample_ms = std::chrono::duration<double, std::milli>(t_first - t_eval_end).count();
            }
            if (on_token_mid != nullptr && sink != nullptr) {
                const std::string ready = pop_complete_utf8_prefix(pending_utf8);
                if (!ready.empty()) {
                    if (first_utf8_ms < 0.0) {
                        first_utf8_ms = ms_since(t_start);
                    }
                    jstring j_piece = utf8_to_jstring(env, ready);
                    if (j_piece != nullptr) {
                        env->CallVoidMethod(sink, on_token_mid, j_piece);
                        env->DeleteLocalRef(j_piece);
                        if (env->ExceptionCheck()) {
                            had_callback_exception = true;
                            clear_prefix_cache(s);
                            break;
                        }
                    } else if (env->ExceptionCheck()) {
                        had_callback_exception = true;
                        clear_prefix_cache(s);
                        break;
                    }
                }
            }
        } else if (generated == 0) {
            const auto t_first = std::chrono::steady_clock::now();
            ttft_ms = std::chrono::duration<double, std::milli>(t_first - t_start).count();
            first_sample_ms = std::chrono::duration<double, std::milli>(t_first - t_eval_end).count();
        }
        generated++;

        llama_batch_ext_clear(s->batch);
        const int32_t idx = llama_batch_ext_add_token(s->batch, 0, next_id);
        if (idx < 0 || !llama_batch_ext_set_pos(s->batch, idx, &cur_pos)) {
            decode_error = "Decode batch 写入失败";
            clear_prefix_cache(s);
            break;
        }
        llama_batch_ext_set_output_logits(s->batch, idx, true);
        s->kv_dirty = true;
        const int32_t rc = llama_process(s->ctx, LLAMA_PROCESS_TYPE_DECODE, s->batch);
        if (rc != 0) {
            decode_error = std::string("Decode 解码失败 (rc=") + std::to_string(rc) + ")";
            clear_prefix_cache(s);
            break;
        }
        cur_pos++;
    }

    if (!had_callback_exception && decode_error.empty() && !pending_utf8.empty() && on_token_mid != nullptr && sink != nullptr) {
        if (first_utf8_ms < 0.0) {
            first_utf8_ms = ms_since(t_start);
        }
        jstring j_tail = utf8_to_jstring(env, pending_utf8);
        if (j_tail != nullptr) {
            env->CallVoidMethod(sink, on_token_mid, j_tail);
            env->DeleteLocalRef(j_tail);
            if (env->ExceptionCheck()) {
                had_callback_exception = true;
                clear_prefix_cache(s);
            }
        } else if (env->ExceptionCheck()) {
            had_callback_exception = true;
            clear_prefix_cache(s);
        }
    }

    const double decode_ms = ms_since(t_decode_start);
    const double tps = decode_ms > 0.0 ? (generated * 1000.0 / decode_ms) : 0.0;

    if (sink_cls != nullptr) env->DeleteLocalRef(sink_cls);
    llama_sampler_free(smpl);

    if (had_callback_exception) {
        LOGI(
            "translate path=%s status=callback_err threads=%d ctx=%d batch=%d tmpl=%d full_tok=%zu reused_tok=%d eval_tok=%d gen_tok=%d tok_ms=%.2f cache_op_ms=%.2f eval_ms=%.2f prefill_ms=%.2f first_sample_ms=%.2f ttft_ms=%.2f first_utf8_ms=%.2f decode_ms=%.2f tps=%.2f static_tok=%d ext_tok=%d",
            cache_path, s->n_threads, s->n_ctx, s->n_batch, static_cast<int>(s->chat_template_kind),
            full_size, reused_prefix_tokens, prompt_token_count, generated,
            tokenize_ms, cache_op_ms, eval_ms, prefill_ms, first_sample_ms, ttft_ms, first_utf8_ms, decode_ms, tps, static_reused_tokens, extended_reused_tokens
        );
        // 保留并传播原始 Java/Kotlin 回调异常，绝不静默上报成功
        return 0;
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
    const bool metrics_exception = env->ExceptionCheck();
    if (metrics_exception) {
        clear_prefix_cache(s);
    }
    LOGI(
        "translate path=%s status=%s threads=%d ctx=%d batch=%d tmpl=%d full_tok=%zu reused_tok=%d eval_tok=%d gen_tok=%d tok_ms=%.2f cache_op_ms=%.2f eval_ms=%.2f prefill_ms=%.2f first_sample_ms=%.2f ttft_ms=%.2f first_utf8_ms=%.2f decode_ms=%.2f tps=%.2f static_tok=%d ext_tok=%d",
        cache_path,
        metrics_exception ? "metrics_err" : (decode_error.empty() ? "ok" : "decode_err"),
        s->n_threads, s->n_ctx, s->n_batch, static_cast<int>(s->chat_template_kind),
        full_size, reused_prefix_tokens, prompt_token_count, generated,
        tokenize_ms, cache_op_ms, eval_ms, prefill_ms, first_sample_ms, ttft_ms, first_utf8_ms, decode_ms, tps, static_reused_tokens, extended_reused_tokens
    );
    if (metrics_exception) {
        return 0;
    }
    if (!decode_error.empty()) return 0;
    if (extended_reused_tokens > 0) {
        const jint extra = extended_reused_tokens;
        env->SetIntArrayRegion(input_reuse, 0, 1, &extra);
        if (env->ExceptionCheck()) {
            clear_prefix_cache(s);
            return 0;
        }
    }
    if (allow_extend && (seed_prefix || reused_prefix_tokens > 0)) {
        s->cached_input_tokens = seed_prefix ? std::move(tokens) : std::move(full_tokens);
    }
    // -1 records a successful full prefill retained for the next request. No tokens reused.
    return seed_prefix ? -1 : static_cast<jint>(reused_prefix_tokens);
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
