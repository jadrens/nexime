#include "pinyin_segment.hpp"

#include <algorithm>
#include <cctype>

namespace qwen_pinyin {

std::string normalize_umlaut_lower(const std::string &raw) {
    std::string out;
    out.reserve(raw.size());
    for (size_t i = 0; i < raw.size(); ++i) {
        unsigned char c = static_cast<unsigned char>(raw[i]);
        // UTF-8 'ü' = C3 BC, 'Ü' = C3 9C
        if (i + 1 < raw.size() && c == 0xC3) {
            unsigned char c2 = static_cast<unsigned char>(raw[i + 1]);
            if (c2 == 0xBC || c2 == 0x9C) {
                out.push_back('v');
                ++i;
                continue;
            }
        }
        if (c >= 'A' && c <= 'Z') {
            out.push_back(static_cast<char>(c - 'A' + 'a'));
        } else {
            out.push_back(static_cast<char>(c));
        }
    }
    return out;
}

std::string norm_syl(const std::string &s) {
    std::string low = normalize_umlaut_lower(s);
    std::string out;
    out.reserve(low.size());
    for (unsigned char c : low) {
        if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
            out.push_back(static_cast<char>(c));
        }
    }
    return out;
}

ParsedPinyin parse_py_input(const std::string &py_raw) {
    std::string low = normalize_umlaut_lower(py_raw);
    ParsedPinyin res;

    auto is_sep = [](unsigned char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\'';
    };

    size_t i = 0;
    while (i < low.size()) {
        while (i < low.size() && is_sep(static_cast<unsigned char>(low[i]))) {
            ++i;
        }
        if (i >= low.size()) {
            break;
        }
        std::string chunk;
        while (i < low.size() && !is_sep(static_cast<unsigned char>(low[i]))) {
            unsigned char c = static_cast<unsigned char>(low[i]);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                chunk.push_back(static_cast<char>(c));
            }
            ++i;
        }
        if (!chunk.empty()) {
            res.chunks.push_back(std::move(chunk));
        }
    }

    size_t acc = 0;
    for (size_t k = 0; k < res.chunks.size(); ++k) {
        res.py_clean += res.chunks[k];
        if (k + 1 < res.chunks.size()) {
            acc += res.chunks[k].size();
            res.boundaries.insert(acc);
        }
    }
    return res;
}

std::vector<std::string> segment_pinyin(const std::string &py_raw,
                                        const std::set<std::string> &syl_set) {
    std::string s = normalize_umlaut_lower(py_raw);
    std::vector<std::string> tokens;

    auto is_alpha = [](char c) { return c >= 'a' && c <= 'z'; };
    auto is_ws_or_apos = [](char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\'';
    };

    size_t idx = 0;
    const size_t len = s.size();
    while (idx < len) {
        if (is_ws_or_apos(s[idx])) {
            ++idx;
            continue;
        }
        if (is_alpha(s[idx])) {
            size_t start = idx;
            while (idx < len && is_alpha(s[idx])) {
                ++idx;
            }
            const std::string chunk = s.substr(start, idx - start);
            size_t pos = 0;
            const size_t n = chunk.size();
            while (pos < n) {
                size_t matched_w = 0;
                const size_t max_w = std::min<size_t>(6, n - pos);
                for (size_t w = max_w; w >= 2; --w) {
                    if (syl_set.count(chunk.substr(pos, w))) {
                        matched_w = w;
                        break;
                    }
                }
                if (matched_w > 0) {
                    tokens.push_back("<py:" + chunk.substr(pos, matched_w) + ">");
                    pos += matched_w;
                } else {
                    tokens.push_back(std::string("<py:") + chunk[pos] + ">");
                    pos += 1;
                }
            }
        } else {
            size_t start = idx;
            while (idx < len && !is_alpha(s[idx]) && !is_ws_or_apos(s[idx])) {
                ++idx;
            }
            tokens.push_back(s.substr(start, idx - start));
        }
    }
    return tokens;
}

std::string fuzzy_canonical_str(const std::string &py_clean) {
    // 1. ([zcs])h -> \1
    std::string s;
    s.reserve(py_clean.size());
    for (size_t i = 0; i < py_clean.size(); ++i) {
        char c = py_clean[i];
        if ((c == 'z' || c == 'c' || c == 's') && i + 1 < py_clean.size() &&
            py_clean[i + 1] == 'h') {
            s.push_back(c);
            ++i;
        } else {
            s.push_back(c);
        }
    }
    // 2. ([aei])ng -> \1n
    std::string s2;
    s2.reserve(s.size());
    for (size_t i = 0; i < s.size(); ++i) {
        char c = s[i];
        if ((c == 'a' || c == 'e' || c == 'i') && i + 2 < s.size() &&
            s[i + 1] == 'n' && s[i + 2] == 'g') {
            s2.push_back(c);
            s2.push_back('n');
            i += 2;
        } else {
            s2.push_back(c);
        }
    }
    // 3. lve -> lue, nve -> nue
    auto replace_all = [](std::string &str, const std::string &from,
                          const std::string &to) {
        size_t pos = 0;
        while ((pos = str.find(from, pos)) != std::string::npos) {
            str.replace(pos, from.size(), to);
            pos += to.size();
        }
    };
    replace_all(s2, "lve", "lue");
    replace_all(s2, "nve", "nue");
    return s2;
}

std::vector<std::string> split_utf8_chars(const std::string &s) {
    std::vector<std::string> out;
    size_t i = 0;
    while (i < s.size()) {
        unsigned char c = static_cast<unsigned char>(s[i]);
        size_t clen = 1;
        if ((c & 0x80) == 0) {
            clen = 1;
        } else if ((c & 0xE0) == 0xC0) {
            clen = 2;
        } else if ((c & 0xF0) == 0xE0) {
            clen = 3;
        } else if ((c & 0xF8) == 0xF0) {
            clen = 4;
        }
        if (i + clen > s.size()) {
            clen = s.size() - i;
        }
        out.push_back(s.substr(i, clen));
        i += clen;
    }
    return out;
}

uint32_t utf8_first_cp(const std::string &ch) {
    if (ch.empty()) {
        return 0;
    }
    unsigned char b0 = static_cast<unsigned char>(ch[0]);
    if (b0 < 0x80) {
        return b0;
    }
    if ((b0 & 0xE0) == 0xC0 && ch.size() >= 2) {
        return ((b0 & 0x1F) << 6) |
               (static_cast<unsigned char>(ch[1]) & 0x3F);
    }
    if ((b0 & 0xF0) == 0xE0 && ch.size() >= 3) {
        return ((b0 & 0x0F) << 12) |
               ((static_cast<unsigned char>(ch[1]) & 0x3F) << 6) |
               (static_cast<unsigned char>(ch[2]) & 0x3F);
    }
    if ((b0 & 0xF8) == 0xF0 && ch.size() >= 4) {
        return ((b0 & 0x07) << 18) |
               ((static_cast<unsigned char>(ch[1]) & 0x3F) << 12) |
               ((static_cast<unsigned char>(ch[2]) & 0x3F) << 6) |
               (static_cast<unsigned char>(ch[3]) & 0x3F);
    }
    return 0;
}

std::string jianpin_of_syls(const std::string &word,
                            const std::vector<std::string> &syls) {
    auto chars = split_utf8_chars(word);
    std::string out;
    size_t n = std::min(chars.size(), syls.size());
    for (size_t i = 0; i < n; ++i) {
        uint32_t cp = utf8_first_cp(chars[i]);
        if (is_hanzi_cp(cp)) {
            if (!syls[i].empty()) {
                out.push_back(syls[i][0]);
            }
        } else if (is_ascii_alnum_cp(cp)) {
            char c = static_cast<char>(cp);
            if (c >= 'A' && c <= 'Z') {
                c = static_cast<char>(c - 'A' + 'a');
            }
            out.push_back(c);
        }
    }
    return out;
}

std::string utf8_tail(const std::string &s, size_t max_chars) {
    auto chars = split_utf8_chars(s);
    if (chars.size() <= max_chars) {
        return s;
    }
    std::string out;
    for (size_t i = chars.size() - max_chars; i < chars.size(); ++i) {
        out += chars[i];
    }
    return out;
}

void utf8_pop_back(std::string &s) {
    if (s.empty()) {
        return;
    }
    size_t pos = s.size() - 1;
    while (pos > 0 && (static_cast<unsigned char>(s[pos]) & 0xC0) == 0x80) {
        --pos;
    }
    s.erase(pos);
}

} // namespace qwen_pinyin
