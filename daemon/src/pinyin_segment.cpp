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

std::vector<std::string> segment_chiboard_keys(const std::string &py_raw) {
    std::string low = normalize_umlaut_lower(py_raw);
    auto is_ws = [](char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r';
    };
    auto is_alpha = [](char c) { return c >= 'a' && c <= 'z'; };

    // Collapse consecutive whitespace and trim ends to match pinyin_v3_utils.py
    std::string s;
    s.reserve(low.size());
    bool pending_space = false;
    for (char c : low) {
        if (is_ws(c)) {
            if (!s.empty()) {
                pending_space = true;
            }
        } else {
            if (pending_space) {
                s.push_back(' ');
                pending_space = false;
            }
            s.push_back(c);
        }
    }

    std::vector<std::string> tokens;
    tokens.reserve(s.size());
    size_t i = 0;
    const size_t n = s.size();
    while (i < n) {
        char ch = s[i];
        if (is_alpha(ch)) {
            tokens.push_back(std::string("<py:") + ch + ">");
            ++i;
        } else if (ch == ' ') {
            tokens.push_back(" ");
            ++i;
        } else {
            size_t j = i + 1;
            while (j < n && !is_alpha(s[j]) && s[j] != ' ') {
                ++j;
            }
            tokens.push_back(s.substr(i, j - i));
            i = j;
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

namespace {

bool is_extended_hanzi_cp(uint32_t cp) {
    return cp == 0x3007 ||
           (cp >= 0x3400 && cp <= 0x4DBF) ||
           (cp >= 0x4E00 && cp <= 0x9FFF) ||
           (cp >= 0xF900 && cp <= 0xFAFF) ||
           (cp >= 0x20000 && cp <= 0x2EE5F) ||
           (cp >= 0x2F800 && cp <= 0x2FA1F) ||
           (cp >= 0x30000 && cp <= 0x323AF);
}

/// Decodes one UTF-8 codepoint or maximal ill-formed subpart starting at `i` within `[0, limit)`.
size_t decode_utf8_at(const std::string &s, size_t i, size_t limit,
                      uint32_t &out_cp, bool &out_valid) {
    out_cp = 0;
    out_valid = false;
    if (i >= limit) {
        return 0;
    }
    const unsigned char b0 = static_cast<unsigned char>(s[i]);
    if (b0 < 0x80) {
        out_cp = b0;
        out_valid = true;
        return 1;
    }
    if (b0 >= 0xC2 && b0 <= 0xDF) {
        if (i + 1 < limit) {
            const unsigned char b1 = static_cast<unsigned char>(s[i + 1]);
            if ((b1 & 0xC0) == 0x80) {
                out_cp = ((static_cast<uint32_t>(b0 & 0x1F)) << 6) |
                         static_cast<uint32_t>(b1 & 0x3F);
                out_valid = true;
                return 2;
            }
        }
        return 1;
    }
    if (b0 >= 0xE0 && b0 <= 0xEF) {
        if (i + 1 >= limit) {
            return 1;
        }
        const unsigned char b1 = static_cast<unsigned char>(s[i + 1]);
        const bool ok_b1 =
            (b0 == 0xE0) ? (b1 >= 0xA0 && b1 <= 0xBF)
            : (b0 == 0xED) ? (b1 >= 0x80 && b1 <= 0x9F)
                           : ((b1 & 0xC0) == 0x80);
        if (!ok_b1) {
            return 1;
        }
        if (i + 2 >= limit) {
            return 2;
        }
        const unsigned char b2 = static_cast<unsigned char>(s[i + 2]);
        if ((b2 & 0xC0) != 0x80) {
            return 2;
        }
        out_cp = ((static_cast<uint32_t>(b0 & 0x0F)) << 12) |
                 ((static_cast<uint32_t>(b1 & 0x3F)) << 6) |
                 static_cast<uint32_t>(b2 & 0x3F);
        out_valid = true;
        return 3;
    }
    if (b0 >= 0xF0 && b0 <= 0xF4) {
        if (i + 1 >= limit) {
            return 1;
        }
        const unsigned char b1 = static_cast<unsigned char>(s[i + 1]);
        const bool ok_b1 =
            (b0 == 0xF0) ? (b1 >= 0x90 && b1 <= 0xBF)
            : (b0 == 0xF4) ? (b1 >= 0x80 && b1 <= 0x8F)
                           : ((b1 & 0xC0) == 0x80);
        if (!ok_b1) {
            return 1;
        }
        if (i + 2 >= limit) {
            return 2;
        }
        const unsigned char b2 = static_cast<unsigned char>(s[i + 2]);
        if ((b2 & 0xC0) != 0x80) {
            return 2;
        }
        if (i + 3 >= limit) {
            return 3;
        }
        const unsigned char b3 = static_cast<unsigned char>(s[i + 3]);
        if ((b3 & 0xC0) != 0x80) {
            return 3;
        }
        out_cp = ((static_cast<uint32_t>(b0 & 0x07)) << 18) |
                 ((static_cast<uint32_t>(b1 & 0x3F)) << 12) |
                 ((static_cast<uint32_t>(b2 & 0x3F)) << 6) |
                 static_cast<uint32_t>(b3 & 0x3F);
        out_valid = true;
        return 4;
    }
    return 1;
}

/// Steps backwards one valid UTF-8 codepoint or maximal ill-formed subpart ending at `pos` (`pos > 0`).
size_t step_utf8_prev(const std::string &s, size_t pos, bool &out_valid) {
    const unsigned char last = static_cast<unsigned char>(s[pos - 1]);
    if (last < 0x80) {
        out_valid = true;
        return pos - 1;
    }
    if ((last & 0xC0) != 0x80) {
        out_valid = false;
        return pos - 1;
    }
    const size_t min_m = (pos >= 4) ? (pos - 4) : 0;
    size_t m = pos - 1;
    bool found_non_cont = false;
    while (m > min_m) {
        --m;
        if ((static_cast<unsigned char>(s[m]) & 0xC0) != 0x80) {
            found_non_cont = true;
            break;
        }
    }
    if (!found_non_cont) {
        out_valid = false;
        return pos - 1;
    }
    uint32_t cp = 0;
    bool valid = false;
    const size_t dlen = decode_utf8_at(s, m, pos, cp, valid);
    if (m + dlen == pos) {
        out_valid = valid;
        return m;
    }
    out_valid = false;
    return pos - 1;
}

} // namespace

std::vector<std::string> split_utf8_chars(const std::string &s) {
    std::vector<std::string> out;
    size_t i = 0;
    const size_t n = s.size();
    while (i < n) {
        uint32_t cp = 0;
        bool valid = false;
        size_t clen = decode_utf8_at(s, i, n, cp, valid);
        if (clen == 0) {
            break;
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
    uint32_t cp = 0;
    bool valid = false;
    decode_utf8_at(ch, 0, ch.size(), cp, valid);
    return valid ? cp : 0;
}

std::string jianpin_of_syls(const std::string &word,
                            const std::vector<std::string> &syls) {
    auto chars = split_utf8_chars(word);
    std::string out;
    size_t n = std::min(chars.size(), syls.size());
    for (size_t i = 0; i < n; ++i) {
        uint32_t cp = utf8_first_cp(chars[i]);
        if (is_hanzi_cp(cp) || is_extended_hanzi_cp(cp)) {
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
    if (s.empty() || max_chars == 0) {
        return {};
    }
    size_t pos = s.size();
    size_t valid_count = 0;
    bool saw_invalid = false;
    while (pos > 0 && valid_count < max_chars) {
        bool valid = false;
        size_t prev = step_utf8_prev(s, pos, valid);
        if (valid) {
            ++valid_count;
        } else {
            saw_invalid = true;
        }
        pos = prev;
    }
    if (!saw_invalid) {
        return s.substr(pos);
    }
    std::string out;
    out.reserve(s.size() - pos);
    size_t i = pos;
    const size_t n = s.size();
    while (i < n) {
        uint32_t cp = 0;
        bool valid = false;
        size_t clen = decode_utf8_at(s, i, n, cp, valid);
        if (clen == 0) {
            break;
        }
        if (valid) {
            out.append(s, i, clen);
        }
        i += clen;
    }
    return out;
}

void utf8_pop_back(std::string &s) {
    if (s.empty()) {
        return;
    }
    bool valid = false;
    size_t prev = step_utf8_prev(s, s.size(), valid);
    s.erase(prev);
}

} // namespace qwen_pinyin
