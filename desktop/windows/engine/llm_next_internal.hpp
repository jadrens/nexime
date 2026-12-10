#pragma once

#include <cctype>
#include <cstddef>
#include <cstdint>
#include <string>
#include <string_view>
#include <vector>

namespace nexime::engine::llm_detail {

inline constexpr int kMinTimeoutMs = 300;
inline constexpr int kMaxTimeoutMs = 15000;
inline constexpr size_t kMaxCtxCodepoints = 80;
inline constexpr size_t kMaxCandidateCodepoints = 24;
inline constexpr size_t kMaxResponseBytes = 262144;

inline std::string to_lower_ascii(std::string_view s) {
    std::string out;
    out.reserve(s.size());
    for (unsigned char c : s) {
        if (c >= 'A' && c <= 'Z') out.push_back(static_cast<char>(c + 32));
        else out.push_back(static_cast<char>(c));
    }
    return out;
}

inline std::string trim_ascii(std::string_view s) {
    size_t a = 0;
    while (a < s.size() && std::isspace(static_cast<unsigned char>(s[a]))) ++a;
    size_t b = s.size();
    while (b > a && std::isspace(static_cast<unsigned char>(s[b - 1]))) --b;
    return std::string(s.substr(a, b - a));
}

inline bool starts_with(std::string_view s, std::string_view prefix) {
    return s.size() >= prefix.size() && s.compare(0, prefix.size(), prefix) == 0;
}

inline bool ends_with(std::string_view s, std::string_view suffix) {
    return s.size() >= suffix.size() &&
           s.compare(s.size() - suffix.size(), suffix.size(), suffix) == 0;
}

inline size_t utf8_codepoint_count(std::string_view s) {
    size_t count = 0;
    for (unsigned char c : s) {
        if ((c & 0xC0) != 0x80) ++count;
    }
    return count;
}

inline std::string utf8_tail_codepoints(std::string_view s, size_t max_cps) {
    if (max_cps == 0 || s.empty()) return {};
    std::vector<size_t> starts;
    starts.reserve(s.size());
    for (size_t i = 0; i < s.size(); ++i) {
        if ((static_cast<unsigned char>(s[i]) & 0xC0) != 0x80) {
            starts.push_back(i);
        }
    }
    if (starts.size() <= max_cps) return std::string(s);
    return std::string(s.substr(starts[starts.size() - max_cps]));
}

std::string build_chat_completions_body(
    const std::string &model,
    const std::string &trailing_ctx,
    bool include_enable_thinking = true,
    bool append_no_think = false);

} // namespace nexime::engine::llm_detail
