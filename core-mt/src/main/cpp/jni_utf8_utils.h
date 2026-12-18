#pragma once

#include <cstdint>
#include <string>
#include <vector>

#ifdef __has_include
#if __has_include(<jni.h>)
#include <jni.h>
#endif
#endif

namespace dkapp_jni_utf8 {

static inline std::vector<uint16_t> utf8_to_utf16(const std::string & utf8) {
    std::vector<uint16_t> utf16;
    utf16.reserve(utf8.size());
    const auto * bytes = reinterpret_cast<const unsigned char *>(utf8.data());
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
            utf16.push_back(static_cast<uint16_t>(cp));
        } else {
            cp -= 0x10000;
            utf16.push_back(static_cast<uint16_t>(0xD800 + (cp >> 10)));
            utf16.push_back(static_cast<uint16_t>(0xDC00 + (cp & 0x3FF)));
        }
    }
    return utf16;
}

static inline void append_utf8_codepoint(uint32_t cp, std::string & out) {
    if (cp <= 0x7F) {
        out.push_back(static_cast<char>(cp));
    } else if (cp <= 0x7FF) {
        out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
        out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else if (cp <= 0xFFFF) {
        out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
        out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
        out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else if (cp <= 0x10FFFF) {
        out.push_back(static_cast<char>(0xF0 | (cp >> 18)));
        out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
        out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
        out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
    } else {
        append_utf8_codepoint(0xFFFD, out);
    }
}

static inline std::string utf16_to_utf8(const uint16_t * chars, size_t len) {
    std::string out;
    out.reserve(len * 2);
    size_t i = 0;
    while (i < len) {
        uint32_t u = chars[i];
        if (u >= 0xD800 && u <= 0xDBFF) {
            if (i + 1 < len && chars[i + 1] >= 0xDC00 && chars[i + 1] <= 0xDFFF) {
                uint32_t lo = chars[i + 1];
                uint32_t cp = 0x10000 + (((u - 0xD800) << 10) | (lo - 0xDC00));
                append_utf8_codepoint(cp, out);
                i += 2;
            } else {
                append_utf8_codepoint(0xFFFD, out);
                i += 1;
            }
        } else if (u >= 0xDC00 && u <= 0xDFFF) {
            append_utf8_codepoint(0xFFFD, out);
            i += 1;
        } else {
            append_utf8_codepoint(u, out);
            i += 1;
        }
    }
    return out;
}

/**
 * 流式 UTF-8 字节边界缓冲：弹出所有已完整的多字节前缀，末尾未闭合的 1..3 字节留在 pending。
 */
static inline std::string pop_complete_utf8_prefix(std::string & pending) {
    if (pending.empty()) return {};
    const auto * b = reinterpret_cast<const unsigned char *>(pending.data());
    const size_t n = pending.size();
    size_t i = 0;
    while (i < n) {
        const unsigned char c0 = b[i];
        size_t need = 1;
        if (c0 < 0x80) {
            need = 1;
        } else if ((c0 & 0xE0) == 0xC0) {
            need = 2;
        } else if ((c0 & 0xF0) == 0xE0) {
            need = 3;
        } else if ((c0 & 0xF8) == 0xF0) {
            need = 4;
        } else {
            // 非法引导字节，直接推进让 utf8_to_utf16 替换为 U+FFFD
            i += 1;
            continue;
        }
        if (i + need > n) {
            // 检查剩余字节是否均为合法续字节 (10xxxxxx)
            bool all_cont = true;
            for (size_t k = i + 1; k < n; ++k) {
                if ((b[k] & 0xC0) != 0x80) {
                    all_cont = false;
                    break;
                }
            }
            if (all_cont) {
                break;
            }
            i += 1;
            continue;
        }
        bool valid_cont = true;
        for (size_t k = 1; k < need; ++k) {
            if ((b[i + k] & 0xC0) != 0x80) {
                valid_cont = false;
                break;
            }
        }
        i += valid_cont ? need : 1;
    }
    if (i == 0) return {};
    std::string ready = pending.substr(0, i);
    pending.erase(0, i);
    return ready;
}

#if defined(JNI_VERSION_1_2)
static inline jstring utf8_to_jstring(JNIEnv * env, const std::string & utf8) {
    const std::vector<uint16_t> utf16 = utf8_to_utf16(utf8);
    if (utf16.empty()) {
        return env->NewString(reinterpret_cast<const jchar *>(u""), 0);
    }
    return env->NewString(reinterpret_cast<const jchar *>(utf16.data()), static_cast<jsize>(utf16.size()));
}

static inline bool jstring_to_utf8(JNIEnv * env, jstring jstr, std::string & out) {
    out.clear();
    if (jstr == nullptr) return false;
    const jsize len = env->GetStringLength(jstr);
    if (len == 0) return true;
    const jchar * chars = env->GetStringChars(jstr, nullptr);
    if (chars == nullptr) return false;
    out = utf16_to_utf8(reinterpret_cast<const uint16_t *>(chars), static_cast<size_t>(len));
    env->ReleaseStringChars(jstr, chars);
    return true;
}
#endif

} // namespace dkapp_jni_utf8
