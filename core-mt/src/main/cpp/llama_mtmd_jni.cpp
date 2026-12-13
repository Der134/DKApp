#include <jni.h>
#include <android/log.h>
#include <malloc.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

#include "llama.h"
#include "mtmd.h"
#include "mtmd-helper.h"

#define LOG_TAG "DKAppMtmdJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

std::once_flag g_mtmd_backend_once;

struct OcrContextHandle {
    llama_model * model = nullptr;
    const llama_vocab * vocab = nullptr;
    llama_context * lctx = nullptr;
    llama_batch_ext * batch = nullptr;
    mtmd_context * mctx = nullptr;
    int32_t n_ctx = 3072;
    int32_t n_batch = 1024;
    int32_t n_threads = 6;
    std::mutex mtx;
};

static void purge_ocr_native_heap() {
#ifdef M_PURGE_ALL
    mallopt(M_PURGE_ALL, 0);
#elif defined(M_PURGE)
    mallopt(M_PURGE, 0);
#endif
}

/**
 * 滑动窗口连续 N-gram 复读检测与單 token 连复熔断（等效 repeat_penalty=1.00 保真防死循环）。
 * 返回需要从末尾截断剔除的多余重复 token 数（0 表示未触发）。
 */
static size_t detect_loop_trim_count(
    const std::vector<llama_token> & tokens,
    size_t min_n = 4,
    size_t max_n = 24,
    size_t min_repeats = 6,
    size_t max_single_repeat = 16
) {
    const size_t total = tokens.size();
    if (total >= max_single_repeat) {
        const llama_token last = tokens.back();
        bool same = true;
        for (size_t i = total - max_single_repeat; i < total; ++i) {
            if (tokens[i] != last) {
                same = false;
                break;
            }
        }
        if (same) {
            return max_single_repeat - 1;
        }
    }
    const size_t upper_w = std::min(max_n, total / min_repeats);
    for (size_t w = min_n; w <= upper_w; ++w) {
        const size_t base = total - w * min_repeats;
        bool all_equal = true;
        for (size_t r = 1; r < min_repeats && all_equal; ++r) {
            for (size_t k = 0; k < w; ++k) {
                if (tokens[base + k] != tokens[base + r * w + k]) {
                    all_equal = false;
                    break;
                }
            }
        }
        if (all_equal) {
            return w * (min_repeats - 1);
        }
    }
    return 0;
}

static bool token_has_alpha(const llama_vocab * vocab, llama_token tok) {
    char buf[128];
    const int32_t len = llama_token_to_piece(vocab, tok, buf, sizeof(buf), 0, false);
    if (len <= 0) return false;
    const int32_t n = std::min<int32_t>(len, static_cast<int32_t>(sizeof(buf)));
    for (int32_t i = 0; i < n; ++i) {
        const unsigned char c = static_cast<unsigned char>(buf[i]);
        if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c >= 0xC0) {
            return true;
        }
    }
    return false;
}

static size_t detect_long_period_loop_trim(
    const std::vector<llama_token> & tokens,
    const std::vector<uint8_t> & alpha,
    size_t min_w = 25,
    size_t max_w = 160,
    size_t min_repeats = 3,
    size_t min_alpha = 2
) {
    const size_t total = tokens.size();
    if (alpha.size() != total || min_repeats < 2 || min_w < 1) return 0;
    const size_t upper = std::min(max_w, total / min_repeats);
    for (size_t w = min_w; w <= upper; ++w) {
        const size_t base = total - w * min_repeats;
        bool all_equal = true;
        for (size_t r = 1; r < min_repeats && all_equal; ++r) {
            for (size_t k = 0; k < w; ++k) {
                if (tokens[base + k] != tokens[base + r * w + k]) {
                    all_equal = false;
                    break;
                }
            }
        }
        if (!all_equal) continue;
        size_t alpha_cnt = 0;
        for (size_t k = 0; k < w; ++k) {
            if (alpha[base + k] != 0) {
                alpha_cnt++;
                if (alpha_cnt >= min_alpha) break;
            }
        }
        if (alpha_cnt >= min_alpha) {
            return w * (min_repeats - 1);
        }
    }
    return 0;
}

static std::string strip_think_tags(const std::string & input) {
    std::string out = input;
    const std::string open_tag = "<think>";
    const std::string close_tag = "</think>";
    while (true) {
        const size_t start = out.find(open_tag);
        if (start == std::string::npos) break;
        const size_t end = out.find(close_tag, start + open_tag.size());
        if (end == std::string::npos) {
            out.erase(start);
            break;
        }
        out.erase(start, (end + close_tag.size()) - start);
    }
    return out;
}

static jstring utf8_to_jstring(JNIEnv * env, const std::string & utf8) {
    std::vector<jchar> utf16;
    utf16.reserve(utf8.size());
    const unsigned char * bytes = reinterpret_cast<const unsigned char *>(utf8.data());
    const size_t len = utf8.size();
    size_t i = 0;
    while (i < len) {
        uint32_t cp = 0xFFFD;
        const unsigned char c0 = bytes[i];
        if (c0 < 0x80) {
            cp = c0;
            i += 1;
        } else if ((c0 & 0xE0) == 0xC0 && i + 1 < len && (bytes[i + 1] & 0xC0) == 0x80) {
            cp = ((c0 & 0x1F) << 6) | (bytes[i + 1] & 0x3F);
            if (cp < 0x80) cp = 0xFFFD;
            i += 2;
        } else if ((c0 & 0xF0) == 0xE0 && i + 2 < len &&
                   (bytes[i + 1] & 0xC0) == 0x80 && (bytes[i + 2] & 0xC0) == 0x80) {
            cp = ((c0 & 0x0F) << 12) | ((bytes[i + 1] & 0x3F) << 6) | (bytes[i + 2] & 0x3F);
            if (cp < 0x800 || (cp >= 0xD800 && cp <= 0xDFFF)) cp = 0xFFFD;
            i += 3;
        } else if ((c0 & 0xF8) == 0xF0 && i + 3 < len &&
                   (bytes[i + 1] & 0xC0) == 0x80 && (bytes[i + 2] & 0xC0) == 0x80 &&
                   (bytes[i + 3] & 0xC0) == 0x80) {
            cp = ((c0 & 0x07) << 18) | ((bytes[i + 1] & 0x3F) << 12) |
                 ((bytes[i + 2] & 0x3F) << 6) | (bytes[i + 3] & 0x3F);
            if (cp < 0x10000 || cp > 0x10FFFF) cp = 0xFFFD;
            i += 4;
        } else {
            i += 1;
        }
        if (cp <= 0xFFFF) {
            utf16.push_back(static_cast<jchar>(cp));
        } else {
            cp -= 0x10000;
            utf16.push_back(static_cast<jchar>(0xD800 + (cp >> 10)));
            utf16.push_back(static_cast<jchar>(0xDC00 + (cp & 0x3FF)));
        }
    }
    return env->NewString(utf16.data(), static_cast<jsize>(utf16.size()));
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_dkapp_mt_LlamaMtmdBridge_nativeOcrInit(
    JNIEnv * env,
    jobject /* thiz */,
    jstring j_model_path,
    jstring j_mmproj_path,
    jint n_ctx,
    jint n_threads,
    jint image_max_tokens
) {
    if (j_model_path == nullptr || j_mmproj_path == nullptr) {
        return 0L;
    }

    std::call_once(g_mtmd_backend_once, []() {
        llama_backend_init();
    });

    const char * model_c = env->GetStringUTFChars(j_model_path, nullptr);
    const char * mmproj_c = env->GetStringUTFChars(j_mmproj_path, nullptr);
    if (model_c == nullptr || mmproj_c == nullptr) {
        if (model_c != nullptr) env->ReleaseStringUTFChars(j_model_path, model_c);
        if (mmproj_c != nullptr) env->ReleaseStringUTFChars(j_mmproj_path, mmproj_c);
        return 0L;
    }
    std::string model_path(model_c);
    std::string mmproj_path(mmproj_c);
    env->ReleaseStringUTFChars(j_model_path, model_c);
    env->ReleaseStringUTFChars(j_mmproj_path, mmproj_c);

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;
    // 禁用 mmap，确保卸载 release() 后原生内存立即干净回落
    mparams.load_mode = LLAMA_LOAD_MODE_NONE;

    llama_model * model = llama_model_load_from_file(model_path.c_str(), mparams);
    if (model == nullptr) {
        LOGE("Failed to load Xiaomi-OCR-0 model: %s", model_path.c_str());
        return 0L;
    }

    const int32_t clamped_ctx = std::clamp<int32_t>(static_cast<int32_t>(n_ctx), 2048, 4096);
    const int32_t clamped_threads = std::clamp<int32_t>(static_cast<int32_t>(n_threads), 1, 8);
    const int32_t clamped_img_tokens = std::clamp<int32_t>(static_cast<int32_t>(image_max_tokens), 256, 1024);

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = static_cast<uint32_t>(clamped_ctx);
    cparams.n_batch = 1024U;
    cparams.n_ubatch = 1024U;
    cparams.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_AUTO;
    cparams.n_threads = clamped_threads;
    cparams.n_threads_batch = clamped_threads;
    cparams.no_perf = true;

    llama_context * lctx = llama_init_from_model(model, cparams);
    if (lctx == nullptr) {
        LOGE("Failed to create llama_context for Xiaomi-OCR-0");
        llama_model_free(model);
        return 0L;
    }

    llama_batch_ext * batch = llama_batch_ext_init(lctx);
    if (batch == nullptr) {
        LOGE("Failed to init llama_batch_ext for Xiaomi-OCR-0");
        llama_free(lctx);
        llama_model_free(model);
        return 0L;
    }

    mtmd_context_params mtmd_params = mtmd_context_params_default();
    mtmd_params.use_gpu = false;
    mtmd_params.n_threads = clamped_threads;
    mtmd_params.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_AUTO;
    mtmd_params.warmup = false;
    mtmd_params.image_max_tokens = clamped_img_tokens;

    mtmd_context * mctx = mtmd_init_from_file(mmproj_path.c_str(), model, mtmd_params);
    if (mctx == nullptr || !mtmd_support_vision(mctx)) {
        LOGE("Failed to init mtmd vision context from mmproj: %s", mmproj_path.c_str());
        if (mctx != nullptr) mtmd_free(mctx);
        llama_batch_ext_free(batch);
        llama_free(lctx);
        llama_model_free(model);
        return 0L;
    }

    auto * handle = new OcrContextHandle();
    handle->model = model;
    handle->vocab = llama_model_get_vocab(model);
    handle->lctx = lctx;
    handle->batch = batch;
    handle->mctx = mctx;
    handle->n_ctx = clamped_ctx;
    handle->n_batch = 1024;
    handle->n_threads = clamped_threads;

    LOGI(
        "Loaded Xiaomi-OCR-0 (%s) + mmproj (%s) n_ctx=%d threads=%d max_img_tok=%d mrope=%d",
        model_path.c_str(),
        mmproj_path.c_str(),
        clamped_ctx,
        clamped_threads,
        clamped_img_tokens,
        mtmd_decode_use_mrope(mctx) ? 1 : 0
    );
    return reinterpret_cast<jlong>(handle);
}

JNIEXPORT void JNICALL
Java_com_dkapp_mt_LlamaMtmdBridge_nativeOcrSetThreads(
    JNIEnv * /* env */,
    jobject /* thiz */,
    jlong handlePtr,
    jint n_threads
) {
    auto * handle = reinterpret_cast<OcrContextHandle *>(handlePtr);
    if (handle == nullptr) return;
    std::lock_guard<std::mutex> lock(handle->mtx);
    if (handle->lctx == nullptr) return;
    const int32_t clamped = std::clamp<int32_t>(static_cast<int32_t>(n_threads), 1, 8);
    if (handle->n_threads != clamped) {
        handle->n_threads = clamped;
        llama_set_n_threads(handle->lctx, clamped, clamped);
    }
}

JNIEXPORT jstring JNICALL
Java_com_dkapp_mt_LlamaMtmdBridge_nativeOcrRecognizeRgb(
    JNIEnv * env,
    jobject /* thiz */,
    jlong handlePtr,
    jbyteArray j_rgb_bytes,
    jint width,
    jint height,
    jint max_predict_tokens
) {
    auto * handle = reinterpret_cast<OcrContextHandle *>(handlePtr);
    if (handle == nullptr || j_rgb_bytes == nullptr || width <= 0 || height <= 0) {
        return nullptr;
    }

    const int64_t expected_bytes = static_cast<int64_t>(width) * static_cast<int64_t>(height) * 3LL;
    const jsize arr_len = env->GetArrayLength(j_rgb_bytes);
    if (arr_len != expected_bytes) {
        LOGE("RGB byte length mismatch: got %d expected %lld", arr_len, static_cast<long long>(expected_bytes));
        return nullptr;
    }

    std::lock_guard<std::mutex> lock(handle->mtx);
    if (handle->lctx == nullptr || handle->mctx == nullptr || handle->vocab == nullptr || handle->batch == nullptr) {
        return nullptr;
    }

    jbyte * raw_rgb = env->GetByteArrayElements(j_rgb_bytes, nullptr);
    if (raw_rgb == nullptr) {
        return nullptr;
    }
    mtmd_bitmap * bmp = mtmd_bitmap_init(
        static_cast<uint32_t>(width),
        static_cast<uint32_t>(height),
        reinterpret_cast<const unsigned char *>(raw_rgb)
    );
    env->ReleaseByteArrayElements(j_rgb_bytes, raw_rgb, JNI_ABORT);
    if (bmp == nullptr) {
        LOGE("mtmd_bitmap_init failed for %dx%d", width, height);
        return nullptr;
    }

    llama_memory_clear(llama_get_memory(handle->lctx), true);

    const std::string marker = mtmd_default_marker();
    const std::string full_prompt =
        "<|im_start|>user\n" + marker + "Extract the text in the image.<|im_end|>\n"
        "<|im_start|>assistant\n<think>\n\n</think>\n\n";

    mtmd_input_text inp_txt = {
        full_prompt.c_str(),
        full_prompt.size(),
        /*add_special=*/false,
        /*parse_special=*/true
    };
    const mtmd_bitmap * bmps[1] = { bmp };
    mtmd_input_chunks * chunks = mtmd_input_chunks_init();
    const int32_t tok_rc = mtmd_tokenize(handle->mctx, chunks, &inp_txt, bmps, 1);
    mtmd_bitmap_free(bmp);

    if (tok_rc != 0) {
        LOGE("mtmd_tokenize failed rc=%d", tok_rc);
        mtmd_input_chunks_free(chunks);
        return nullptr;
    }

    llama_pos n_past = 0;
    const int32_t eval_rc = mtmd_helper_eval_chunks(
        handle->mctx,
        handle->lctx,
        chunks,
        /*n_past=*/0,
        /*seq_id=*/0,
        /*n_batch=*/handle->n_batch,
        /*logits_last=*/true,
        &n_past
    );
    mtmd_input_chunks_free(chunks);

    if (eval_rc != 0) {
        LOGE("mtmd_helper_eval_chunks failed rc=%d", eval_rc);
        return nullptr;
    }

    llama_sampler * smpl = llama_sampler_init_greedy();
    const int32_t max_steps = std::clamp<int32_t>(static_cast<int32_t>(max_predict_tokens), 32, 1024);
    std::vector<llama_token> gen_tokens;
    std::vector<uint8_t> alpha_flags;
    gen_tokens.reserve(static_cast<size_t>(std::min(max_steps, 512)));
    alpha_flags.reserve(static_cast<size_t>(std::min(max_steps, 512)));

    const llama_pos n_past_gen_start = n_past;
    const int32_t n_vocab = llama_vocab_n_tokens(handle->vocab);
    int escapes = 0;
    llama_token pending_ban = -1;

    for (int32_t step = 0; step < max_steps; ++step) {
        if (n_past >= handle->n_ctx - 2) {
            break;
        }
        llama_token id = -1;
        if (pending_ban >= 0) {
            auto sparams = llama_sampler_chain_default_params();
            sparams.no_perf = true;
            llama_sampler * tmp = llama_sampler_chain_init(sparams);
            const llama_logit_bias lb = { pending_ban, -INFINITY };
            llama_sampler_chain_add(tmp, llama_sampler_init_logit_bias(n_vocab, 1, &lb));
            llama_sampler_chain_add(tmp, llama_sampler_init_greedy());
            id = llama_sampler_sample(tmp, handle->lctx, -1);
            llama_sampler_free(tmp);
            pending_ban = -1;
        } else {
            id = llama_sampler_sample(smpl, handle->lctx, -1);
        }
        if (llama_vocab_is_eog(handle->vocab, id)) {
            break;
        }
        gen_tokens.push_back(id);
        alpha_flags.push_back(token_has_alpha(handle->vocab, id) ? 1 : 0);

        size_t trim_count = detect_loop_trim_count(gen_tokens);
        if (trim_count == 0) {
            trim_count = detect_long_period_loop_trim(gen_tokens, alpha_flags);
        }
        if (trim_count > 0 && trim_count < gen_tokens.size()) {
            const size_t s = gen_tokens.size() - trim_count;
            if (escapes < 2 && s >= 1) {
                const llama_token banned = gen_tokens[s];
                const llama_pos rm_pos = n_past_gen_start + static_cast<llama_pos>(s - 1);
                if (!llama_memory_seq_rm(llama_get_memory(handle->lctx), 0, rm_pos, -1)) {
                    gen_tokens.resize(s);
                    alpha_flags.resize(s);
                    LOGI("Loop breaker seq_rm unsupported at step %d, trimmed %zu tokens", step, trim_count);
                    break;
                }
                gen_tokens.resize(s);
                alpha_flags.resize(s);

                llama_batch_ext_clear(handle->batch);
                const int32_t re_idx = llama_batch_ext_add_token(handle->batch, 0, gen_tokens[s - 1]);
                if (re_idx < 0 || !llama_batch_ext_set_pos(handle->batch, re_idx, &rm_pos)) {
                    LOGE("llama_batch_ext escape setup failed at step=%d pos=%d", step, rm_pos);
                    break;
                }
                llama_batch_ext_set_output_logits(handle->batch, re_idx, true);
                if (llama_process(handle->lctx, LLAMA_PROCESS_TYPE_DECODE, handle->batch) != 0) {
                    LOGE("llama_process escape decode failed at step=%d pos=%d", step, rm_pos);
                    break;
                }
                n_past = n_past_gen_start + static_cast<llama_pos>(s);
                escapes++;
                pending_ban = banned;
                LOGI("Loop escape #%d at step %d cut=%zu ban=%d", escapes, step, trim_count, static_cast<int>(banned));
                continue;
            }
            gen_tokens.resize(s);
            alpha_flags.resize(s);
            LOGI("N-gram loop breaker triggered at step %d, trimmed %zu tokens", step, trim_count);
            break;
        }

        llama_batch_ext_clear(handle->batch);
        const int32_t idx = llama_batch_ext_add_token(handle->batch, 0, id);
        if (idx < 0 || !llama_batch_ext_set_pos(handle->batch, idx, &n_past)) {
            LOGE("llama_batch_ext setup failed at step=%d pos=%d", step, n_past);
            break;
        }
        llama_batch_ext_set_output_logits(handle->batch, 0, true);
        if (llama_process(handle->lctx, LLAMA_PROCESS_TYPE_DECODE, handle->batch) != 0) {
            LOGE("llama_process decode failed at step=%d pos=%d", step, n_past);
            break;
        }
        n_past++;
    }

    llama_sampler_free(smpl);

    std::string raw_text;
    raw_text.reserve(gen_tokens.size() * 4);
    char piece_buf[256];
    for (const llama_token tok : gen_tokens) {
        const int32_t len = llama_token_to_piece(handle->vocab, tok, piece_buf, sizeof(piece_buf), 0, false);
        if (len > 0) {
            raw_text.append(piece_buf, static_cast<size_t>(len));
        }
    }

    const std::string cleaned = strip_think_tags(raw_text);
    return utf8_to_jstring(env, cleaned);
}

JNIEXPORT void JNICALL
Java_com_dkapp_mt_LlamaMtmdBridge_nativeOcrRelease(
    JNIEnv * /* env */,
    jobject /* thiz */,
    jlong handlePtr
) {
    auto * handle = reinterpret_cast<OcrContextHandle *>(handlePtr);
    if (handle == nullptr) return;
    {
        std::lock_guard<std::mutex> lock(handle->mtx);
        if (handle->batch != nullptr) {
            llama_batch_ext_free(handle->batch);
            handle->batch = nullptr;
        }
        if (handle->mctx != nullptr) {
            mtmd_free(handle->mctx);
            handle->mctx = nullptr;
        }
        if (handle->lctx != nullptr) {
            llama_free(handle->lctx);
            handle->lctx = nullptr;
        }
        if (handle->model != nullptr) {
            llama_model_free(handle->model);
            handle->model = nullptr;
        }
        handle->vocab = nullptr;
    }
    delete handle;
    // 严格禁止调用 llama_backend_free()，避免破坏同进程 Hy-MT3 / EmbeddingGemma 2
    purge_ocr_native_heap();
    LOGI("Released Xiaomi-OCR-0 native resources");
}

} // extern "C"
