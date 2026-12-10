#include "engine/chinese_script.hpp"

#include <algorithm>
#include <cstdint>
#include <mutex>
#include <unordered_map>
#include <unordered_set>
#include <vector>

namespace nexime::engine {

namespace {

#include "engine/chinese_script_data.inc"

struct ScriptTables {
    std::unordered_map<uint32_t, std::string> ts_char;
    std::unordered_map<std::string, std::string> ts_phrase;
    std::unordered_set<uint32_t> ts_first_cp;
    size_t ts_max_cp = 2;

    std::unordered_map<uint32_t, std::string> st_char;
    std::unordered_map<std::string, std::string> st_phrase;
    std::unordered_set<uint32_t> st_first_cp;
    size_t st_max_cp = 2;
};

struct Utf8Span {
    uint32_t cp = 0;
    size_t byte_off = 0;
    size_t byte_len = 0;
};

std::vector<Utf8Span> split_utf8(std::string_view s) {
    std::vector<Utf8Span> out;
    out.reserve(s.size() / 2 + 1);
    size_t i = 0;
    const size_t n = s.size();
    while (i < n) {
        const unsigned char b0 = static_cast<unsigned char>(s[i]);
        uint32_t cp = 0;
        size_t clen = 1;
        if (b0 < 0x80) {
            cp = b0;
            clen = 1;
        } else if ((b0 & 0xE0) == 0xC0 && i + 1 < n) {
            cp = ((b0 & 0x1F) << 6) | (static_cast<unsigned char>(s[i + 1]) & 0x3F);
            clen = 2;
        } else if ((b0 & 0xF0) == 0xE0 && i + 2 < n) {
            cp = ((b0 & 0x0F) << 12) |
                 ((static_cast<unsigned char>(s[i + 1]) & 0x3F) << 6) |
                 (static_cast<unsigned char>(s[i + 2]) & 0x3F);
            clen = 3;
        } else if ((b0 & 0xF8) == 0xF0 && i + 3 < n) {
            cp = ((b0 & 0x07) << 18) |
                 ((static_cast<unsigned char>(s[i + 1]) & 0x3F) << 12) |
                 ((static_cast<unsigned char>(s[i + 2]) & 0x3F) << 6) |
                 (static_cast<unsigned char>(s[i + 3]) & 0x3F);
            clen = 4;
        } else {
            cp = b0;
            clen = 1;
        }
        out.push_back({cp, i, clen});
        i += clen;
    }
    return out;
}

const ScriptTables &get_tables() {
    static std::once_flag once;
    static ScriptTables tables;
    std::call_once(once, []() {
        tables.ts_char.reserve(4096);
        tables.ts_phrase.reserve(512);
        tables.st_char.reserve(4600);
        tables.st_phrase.reserve(8192);

        for (const char *chunk : kOpenCcCompactChunks) {
            if (!chunk) continue;
            std::string_view sv(chunk);
            size_t pos = 0;
            while (pos < sv.size()) {
                size_t nl = sv.find('\n', pos);
                std::string_view line = (nl == std::string_view::npos) ? sv.substr(pos) : sv.substr(pos, nl - pos);
                pos = (nl == std::string_view::npos) ? sv.size() : nl + 1;
                if (line.size() < 5) continue;

                size_t t1 = line.find('\t');
                if (t1 == std::string_view::npos) continue;
                size_t t2 = line.find('\t', t1 + 1);
                if (t2 == std::string_view::npos) continue;

                std::string_view tag = line.substr(0, t1);
                std::string_view key = line.substr(t1 + 1, t2 - t1 - 1);
                std::string_view val = line.substr(t2 + 1);
                if (key.empty() || val.empty()) continue;

                auto key_spans = split_utf8(key);
                if (key_spans.empty()) continue;

                if (tag == "TC") {
                    if (key_spans.size() == 1) {
                        tables.ts_char[key_spans[0].cp] = std::string(val);
                    } else {
                        tables.ts_phrase[std::string(key)] = std::string(val);
                        tables.ts_first_cp.insert(key_spans[0].cp);
                    }
                } else if (tag == "TP") {
                    if (key_spans.size() >= 2) {
                        tables.ts_phrase[std::string(key)] = std::string(val);
                        tables.ts_first_cp.insert(key_spans[0].cp);
                        tables.ts_max_cp = std::max(tables.ts_max_cp, key_spans.size());
                    }
                } else if (tag == "SC") {
                    if (key_spans.size() == 1) {
                        tables.st_char[key_spans[0].cp] = std::string(val);
                    } else {
                        tables.st_phrase[std::string(key)] = std::string(val);
                        tables.st_first_cp.insert(key_spans[0].cp);
                    }
                } else if (tag == "SP") {
                    if (key_spans.size() >= 2) {
                        tables.st_phrase[std::string(key)] = std::string(val);
                        tables.st_first_cp.insert(key_spans[0].cp);
                        tables.st_max_cp = std::max(tables.st_max_cp, key_spans.size());
                    }
                }
            }
        }
    });
    return tables;
}

std::string convert_impl(std::string_view text, bool to_trad) {
    if (text.empty()) return {};
    const auto &t = get_tables();
    const auto &ch_map = to_trad ? t.st_char : t.ts_char;
    const auto &ph_map = to_trad ? t.st_phrase : t.ts_phrase;
    const auto &first_set = to_trad ? t.st_first_cp : t.ts_first_cp;
    const size_t max_cp = to_trad ? t.st_max_cp : t.ts_max_cp;

    const auto spans = split_utf8(text);
    bool needs_work = false;
    for (const auto &sp : spans) {
        if (ch_map.find(sp.cp) != ch_map.end() || first_set.find(sp.cp) != first_set.end()) {
            needs_work = true;
            break;
        }
    }
    if (!needs_work) return std::string(text);

    std::string out;
    out.reserve(text.size() + 16);
    const size_t n = spans.size();
    size_t i = 0;
    while (i < n) {
        const uint32_t cp = spans[i].cp;
        if (first_set.find(cp) != first_set.end() && i + 1 < n) {
            bool matched = false;
            const size_t upper = std::min(max_cp, n - i);
            for (size_t span_len = upper; span_len >= 2; --span_len) {
                const size_t start_b = spans[i].byte_off;
                const auto &end_sp = spans[i + span_len - 1];
                const size_t sub_bytes = (end_sp.byte_off + end_sp.byte_len) - start_b;
                std::string key(text.substr(start_b, sub_bytes));
                auto it = ph_map.find(key);
                if (it != ph_map.end()) {
                    out.append(it->second);
                    i += span_len;
                    matched = true;
                    break;
                }
            }
            if (matched) continue;
        }
        auto cit = ch_map.find(cp);
        if (cit != ch_map.end()) {
            out.append(cit->second);
        } else {
            out.append(text.substr(spans[i].byte_off, spans[i].byte_len));
        }
        ++i;
    }
    return out;
}

} // namespace

std::string to_simplified_chinese(std::string_view text) {
    return convert_impl(text, false);
}

std::string to_traditional_chinese(std::string_view text) {
    return convert_impl(text, true);
}

std::string normalize_chinese_script(std::string_view text, std::string_view output_script) {
    return (output_script == "traditional") ? to_traditional_chinese(text) : to_simplified_chinese(text);
}

void normalize_candidate_script(proto::CandidateItem &cand, std::string_view output_script) {
    if (cand.source == "raw_fallback" ||
        cand.source == "rime_tool" ||
        cand.source.rfind("en_", 0) == 0 ||
        cand.source == "mixed_en") {
        return;
    }
    const bool to_trad = (output_script == "traditional");
    if (!to_trad && (cand.source == "single_chars" || cand.source == "single_char")) {
        if (split_utf8(cand.text).size() == 1) {
            return;
        }
    }
    cand.text = convert_impl(cand.text, to_trad);
}

} // namespace nexime::engine
