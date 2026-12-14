#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <iostream>
#include <sstream>
#include <string>
#include <vector>

#include "llama.h"

namespace {

constexpr llama_token HY_BOS_ID = 120000;
constexpr llama_token HY_USER_ID = 120006;
constexpr llama_token HY_ASSISTANT_ID = 120007;
constexpr llama_token HY_EOS_ID = 120020;

static void append_utf8(std::string & out, uint32_t cp) {
    if (cp <= 0x7Fu) {
        out.push_back(static_cast<char>(cp));
    } else if (cp <= 0x7FFu) {
        out.push_back(static_cast<char>(0xC0u | (cp >> 6)));
        out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
    } else if (cp <= 0xFFFFu) {
        out.push_back(static_cast<char>(0xE0u | (cp >> 12)));
        out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
        out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
    } else if (cp <= 0x10FFFFu) {
        out.push_back(static_cast<char>(0xF0u | (cp >> 18)));
        out.push_back(static_cast<char>(0x80u | ((cp >> 12) & 0x3Fu)));
        out.push_back(static_cast<char>(0x80u | ((cp >> 6) & 0x3Fu)));
        out.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
    }
}

static bool parse_hex4(const std::string & s, size_t pos, uint32_t & val) {
    if (pos + 4 > s.size()) return false;
    val = 0;
    for (size_t i = 0; i < 4; ++i) {
        char c = s[pos + i];
        val <<= 4;
        if (c >= '0' && c <= '9') val |= static_cast<uint32_t>(c - '0');
        else if (c >= 'a' && c <= 'f') val |= static_cast<uint32_t>(c - 'a' + 10);
        else if (c >= 'A' && c <= 'F') val |= static_cast<uint32_t>(c - 'A' + 10);
        else return false;
    }
    return true;
}

static bool parse_json_string_at(const std::string & line, size_t & pos, std::string & out) {
    if (pos >= line.size() || line[pos] != '"') return false;
    ++pos;
    out.clear();
    while (pos < line.size()) {
        char c = line[pos++];
        if (c == '"') return true;
        if (c == '\\') {
            if (pos >= line.size()) return false;
            char esc = line[pos++];
            switch (esc) {
                case '"': out.push_back('"'); break;
                case '\\': out.push_back('\\'); break;
                case '/': out.push_back('/'); break;
                case 'b': out.push_back('\b'); break;
                case 'f': out.push_back('\f'); break;
                case 'n': out.push_back('\n'); break;
                case 'r': out.push_back('\r'); break;
                case 't': out.push_back('\t'); break;
                case 'u': {
                    uint32_t cp = 0;
                    if (!parse_hex4(line, pos, cp)) return false;
                    pos += 4;
                    if (cp >= 0xD800u && cp <= 0xDBFFu && pos + 6 <= line.size() && line[pos] == '\\' && line[pos + 1] == 'u') {
                        uint32_t low = 0;
                        if (parse_hex4(line, pos + 2, low) && low >= 0xDC00u && low <= 0xDFFFu) {
                            pos += 6;
                            cp = 0x10000u + (((cp - 0xD800u) << 10) | (low - 0xDC00u));
                        }
                    }
                    append_utf8(out, cp);
                    break;
                }
                default:
                    return false;
            }
        } else {
            out.push_back(c);
        }
    }
    return false;
}

static size_t skip_ws(const std::string & s, size_t pos) {
    while (pos < s.size() && (s[pos] == ' ' || s[pos] == '\t' || s[pos] == '\r' || s[pos] == '\n')) ++pos;
    return pos;
}

static bool extract_jsonl_id_prompt(const std::string & line, std::string & id_raw_json, std::string & prompt) {
    size_t pos = skip_ws(line, 0);
    if (pos >= line.size() || line[pos] != '{') return false;
    ++pos;
    bool got_id = false;
    bool got_prompt = false;
    while (pos < line.size()) {
        pos = skip_ws(line, pos);
        if (pos < line.size() && line[pos] == '}') break;
        if (pos < line.size() && line[pos] == ',') { ++pos; continue; }
        std::string key;
        if (!parse_json_string_at(line, pos, key)) return false;
        pos = skip_ws(line, pos);
        if (pos >= line.size() || line[pos] != ':') return false;
        pos = skip_ws(line, pos + 1);
        if (pos >= line.size()) return false;
        if (line[pos] == '"') {
            size_t start_raw = pos;
            std::string val;
            if (!parse_json_string_at(line, pos, val)) return false;
            if (key == "prompt") {
                prompt = std::move(val);
                got_prompt = true;
            } else if (key == "id") {
                id_raw_json = line.substr(start_raw, pos - start_raw);
                got_id = true;
            }
        } else {
            size_t start_raw = pos;
            int depth = 0;
            bool in_str = false;
            while (pos < line.size()) {
                char c = line[pos];
                if (c == '"' && (pos == start_raw || line[pos - 1] != '\\')) in_str = !in_str;
                else if (!in_str) {
                    if (c == '{' || c == '[') depth++;
                    else if (c == '}' || c == ']') {
                        if (depth == 0) break;
                        depth--;
                    } else if (c == ',' && depth == 0) {
                        break;
                    }
                }
                ++pos;
            }
            if (key == "id") {
                id_raw_json = line.substr(start_raw, pos - start_raw);
                got_id = true;
            }
        }
    }
    return got_id && got_prompt;
}

static std::string json_escape(const std::string & s) {
    std::string out;
    out.reserve(s.size() + 16);
    out.push_back('"');
    for (unsigned char c : s) {
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20u) {
                    char buf[8];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", static_cast<unsigned int>(c));
                    out += buf;
                } else {
                    out.push_back(static_cast<char>(c));
                }
                break;
        }
    }
    out.push_back('"');
    return out;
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
        vocab, text.c_str(), static_cast<int32_t>(text.size()),
        nullptr, 0, add_special, parse_special
    );
    if (n <= 0) return false;
    out_tokens.resize(static_cast<size_t>(n));
    int32_t actual = llama_tokenize(
        vocab, text.c_str(), static_cast<int32_t>(text.size()),
        out_tokens.data(), static_cast<int32_t>(out_tokens.size()),
        add_special, parse_special
    );
    if (actual < 0) return false;
    out_tokens.resize(static_cast<size_t>(actual));
    return true;
}

static bool eval_tokens_chunked(
    llama_context * ctx,
    llama_batch_ext * batch,
    int32_t n_batch,
    const std::vector<llama_token> & tokens,
    llama_pos start_pos,
    bool output_last_logits
) {
    if (tokens.empty()) return true;
    const int32_t total = static_cast<int32_t>(tokens.size());
    int32_t offset = 0;
    while (offset < total) {
        const int32_t chunk = std::min(total - offset, n_batch);
        llama_batch_ext_clear(batch);
        for (int32_t i = 0; i < chunk; ++i) {
            const int32_t idx = llama_batch_ext_add_token(batch, 0, tokens[offset + i]);
            if (idx < 0) return false;
            const llama_pos pos = start_pos + offset + i;
            if (!llama_batch_ext_set_pos(batch, idx, &pos)) return false;
        }
        if (output_last_logits && (offset + chunk == total)) {
            llama_batch_ext_set_output_logits(batch, chunk - 1, true);
        }
        if (llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
            return false;
        }
        offset += chunk;
    }
    return true;
}

struct CliArgs {
    std::string model_path;
    std::string in_jsonl;
    std::string out_jsonl;
    int32_t ngl = 99;
    int32_t n_ctx = 2048;
    int32_t n_batch = 512;
    int32_t max_new_tokens = 256;
    int32_t threads = 8;
};

static bool parse_args(int argc, char ** argv, CliArgs & args) {
    for (int i = 1; i < argc; ++i) {
        std::string k = argv[i];
        auto next_val = [&](const char * flag) -> std::string {
            if (i + 1 >= argc) {
                std::fprintf(stderr, "Missing value for %s\n", flag);
                std::exit(2);
            }
            return argv[++i];
        };
        if (k == "--model") args.model_path = next_val("--model");
        else if (k == "--in-jsonl") args.in_jsonl = next_val("--in-jsonl");
        else if (k == "--out-jsonl") args.out_jsonl = next_val("--out-jsonl");
        else if (k == "--ngl") args.ngl = std::stoi(next_val("--ngl"));
        else if (k == "--n-ctx") args.n_ctx = std::stoi(next_val("--n-ctx"));
        else if (k == "--n-batch") args.n_batch = std::stoi(next_val("--n-batch"));
        else if (k == "--max-new-tokens") args.max_new_tokens = std::stoi(next_val("--max-new-tokens"));
        else if (k == "--threads") args.threads = std::stoi(next_val("--threads"));
        else {
            std::fprintf(stderr, "Unknown argument: %s\n", k.c_str());
            return false;
        }
    }
    return !args.model_path.empty() && !args.in_jsonl.empty() && !args.out_jsonl.empty();
}

}  // namespace

int main(int argc, char ** argv) {
    CliArgs args;
    if (!parse_args(argc, argv, args)) {
        std::fprintf(stderr, "Usage: p18_jni_batch_eval --model <gguf> --in-jsonl <in> --out-jsonl <out> [--ngl 99] [--n-ctx 2048] [--n-batch 512] [--max-new-tokens 256] [--threads 8]\n");
        return 2;
    }

    llama_log_set([](enum ggml_log_level level, const char * text, void *) {
        if (level >= GGML_LOG_LEVEL_ERROR) {
            std::fprintf(stderr, "%s", text);
        }
    }, nullptr);

    llama_backend_init();

    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = args.ngl;
    llama_model * model = llama_model_load_from_file(args.model_path.c_str(), mparams);
    if (model == nullptr) {
        std::fprintf(stderr, "Failed to load GGUF model: %s\n", args.model_path.c_str());
        return 3;
    }

    const llama_vocab * vocab = llama_model_get_vocab(model);
    const bool eog_120020 = llama_vocab_is_eog(vocab, HY_EOS_ID);
    const bool eog_3 = llama_vocab_is_eog(vocab, 3);
    if (!eog_120020 || eog_3) {
        std::fprintf(stderr, "FAIL: EOG mismatch! eog(120020)=%d eog(3)=%d\n", eog_120020 ? 1 : 0, eog_3 ? 1 : 0);
        llama_model_free(model);
        return 6;
    }

    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = static_cast<uint32_t>(std::max(512, args.n_ctx));
    cparams.n_batch = static_cast<uint32_t>(std::min(args.n_batch, static_cast<int32_t>(cparams.n_ctx)));
    cparams.n_threads = std::max(1, args.threads);
    cparams.n_threads_batch = cparams.n_threads;
    cparams.no_perf = true;

    llama_context * ctx = llama_init_from_model(model, cparams);
    if (ctx == nullptr) {
        std::fprintf(stderr, "Failed to init llama_context\n");
        llama_model_free(model);
        return 4;
    }

    llama_batch_ext * batch = llama_batch_ext_init(ctx);
    if (batch == nullptr) {
        std::fprintf(stderr, "Failed to init llama_batch_ext\n");
        llama_free(ctx);
        llama_model_free(model);
        return 5;
    }

    std::ifstream ifs(args.in_jsonl, std::ios::binary);
    if (!ifs.is_open()) {
        std::fprintf(stderr, "Cannot open --in-jsonl: %s\n", args.in_jsonl.c_str());
        llama_batch_ext_free(batch);
        llama_free(ctx);
        llama_model_free(model);
        return 7;
    }
    std::ofstream ofs(args.out_jsonl, std::ios::binary | std::ios::trunc);
    if (!ofs.is_open()) {
        std::fprintf(stderr, "Cannot open --out-jsonl: %s\n", args.out_jsonl.c_str());
        llama_batch_ext_free(batch);
        llama_free(ctx);
        llama_model_free(model);
        return 8;
    }

    const int32_t n_vocab = llama_vocab_n_tokens(vocab);
    std::string line;
    size_t row_count = 0;

    while (std::getline(ifs, line)) {
        if (line.empty()) continue;
        std::string id_raw_json;
        std::string prompt;
        if (!extract_jsonl_id_prompt(line, id_raw_json, prompt)) {
            std::fprintf(stderr, "Invalid JSONL input row at index %zu\n", row_count);
            llama_batch_ext_free(batch);
            llama_free(ctx);
            llama_model_free(model);
            return 9;
        }

        llama_memory_clear(llama_get_memory(ctx), false);
        const std::string wrapped = std::string("<｜hy_begin▁of▁sentence｜><｜hy_User｜>") + prompt + std::string("<｜hy_Assistant｜>");
        std::vector<llama_token> tokens;
        if (!tokenize_text(vocab, wrapped, /*add_special=*/false, /*parse_special=*/true, tokens) || tokens.empty()) {
            std::fprintf(stderr, "Prompt tokenization failed at row %s\n", id_raw_json.c_str());
            llama_batch_ext_free(batch);
            llama_free(ctx);
            llama_model_free(model);
            return 10;
        }
        if (tokens.size() < 3 || tokens[0] != HY_BOS_ID || tokens[1] != HY_USER_ID || tokens.back() != HY_ASSISTANT_ID) {
            std::fprintf(
                stderr,
                "BOS/role assertion failed at row %s: len=%zu t0=%d t1=%d back=%d (expected 120000, 120006, ..., 120007)\n",
                id_raw_json.c_str(),
                tokens.size(),
                tokens.size() > 0 ? tokens[0] : -1,
                tokens.size() > 1 ? tokens[1] : -1,
                tokens.empty() ? -1 : tokens.back()
            );
            llama_batch_ext_free(batch);
            llama_free(ctx);
            llama_model_free(model);
            return 11;
        }

        const int32_t prompt_token_count = static_cast<int32_t>(tokens.size());
        const int32_t max_predict = std::max(
            16,
            std::min(args.max_new_tokens, static_cast<int32_t>(cparams.n_ctx) - prompt_token_count - 2)
        );
        if (!eval_tokens_chunked(ctx, batch, static_cast<int32_t>(cparams.n_batch), tokens, 0, true)) {
            std::fprintf(stderr, "Prefill failed at row %s\n", id_raw_json.c_str());
            llama_batch_ext_free(batch);
            llama_free(ctx);
            llama_model_free(model);
            return 12;
        }

        // Exact 1:1 Android llama_jni.cpp:420-474 sampler chain:
        // Prompt tokens are NEVER fed into llama_sampler_accept!
        auto sparams = llama_sampler_chain_default_params();
        sparams.no_perf = true;
        llama_sampler * smpl = llama_sampler_chain_init(sparams);
        llama_sampler_chain_add(smpl, llama_sampler_init_penalties(n_vocab, 64, 1.05f, 0.0f, 0.0f));
        llama_sampler_chain_add(smpl, llama_sampler_init_greedy());

        std::string full_output;
        int32_t generated = 0;
        llama_pos cur_pos = prompt_token_count;

        for (int32_t step = 0; step < max_predict; ++step) {
            const llama_token next_id = llama_sampler_sample(smpl, ctx, -1);
            if (llama_vocab_is_eog(vocab, next_id)) {
                break;
            }
            char piece_buf[256];
            const int32_t piece_len = llama_token_to_piece(vocab, next_id, piece_buf, sizeof(piece_buf), 0, false);
            if (piece_len > 0) {
                full_output.append(piece_buf, static_cast<size_t>(piece_len));
            }
            generated++;

            llama_batch_ext_clear(batch);
            const int32_t idx = llama_batch_ext_add_token(batch, 0, next_id);
            if (idx < 0 || !llama_batch_ext_set_pos(batch, idx, &cur_pos)) {
                break;
            }
            llama_batch_ext_set_output_logits(batch, 0, true);
            if (llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, batch) != 0) {
                break;
            }
            cur_pos++;
        }

        llama_sampler_free(smpl);
        ofs << "{\"id\":" << id_raw_json
            << ",\"pred\":" << json_escape(full_output)
            << ",\"prompt_tokens\":" << prompt_token_count
            << ",\"gen_tokens\":" << generated
            << "}\n";
        row_count++;
    }

    ofs.flush();
    std::fprintf(stdout, "[p18_jni_batch_eval] Completed %zu rows (EOG_120020=1, EOG_3=0)\n", row_count);
    llama_batch_ext_free(batch);
    llama_free(ctx);
    llama_model_free(model);
    return 0;
}
