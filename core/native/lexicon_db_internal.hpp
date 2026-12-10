#pragma once

#include "lexicon_db.hpp"
#include "pinyin_segment.hpp"

#include <algorithm>
#include <cstdint>
#include <memory>
#include <mutex>
#include <set>
#include <sstream>
#include <string>
#include <unordered_map>
#include <vector>

namespace qwen_pinyin::detail {

std::shared_ptr<std::recursive_mutex> get_lexicon_mutex(const LexiconDB *self,
                                                        bool erase = false);

inline bool is_extended_hanzi_cp(uint32_t cp) {
    return cp == 0x3007 ||
           (cp >= 0x3400 && cp <= 0x4DBF) ||
           (cp >= 0x4E00 && cp <= 0x9FFF) ||
           (cp >= 0xF900 && cp <= 0xFAFF) ||
           (cp >= 0x20000 && cp <= 0x2EE5F) ||
           (cp >= 0x2F800 && cp <= 0x2FA1F) ||
           (cp >= 0x30000 && cp <= 0x323AF);
}

inline bool is_single_or_incomplete_py_tok(const std::string &t) {
    return (t.size() == 6 && t.rfind("<py:", 0) == 0 && t.back() == '>') ||
           t == "<py:zh>" || t == "<py:ch>" || t == "<py:sh>";
}

inline std::vector<std::string> split_space_tokens(const char *txt) {
    std::vector<std::string> out;
    if (!txt) {
        return out;
    }
    std::istringstream iss(txt);
    std::string tok;
    while (iss >> tok) {
        out.push_back(std::move(tok));
    }
    return out;
}

inline std::string strip_ws(const std::string &s) {
    std::string out;
    out.reserve(s.size());
    for (char c : s) {
        if (c != ' ' && c != '\t' && c != '\n' && c != '\r') {
            out.push_back(c);
        }
    }
    return out;
}

inline bool starts_with_at(const std::string &hay, size_t offset,
                           const std::string &needle) {
    if (offset > hay.size() || needle.size() > hay.size() - offset) {
        return false;
    }
    return hay.compare(offset, needle.size(), needle) == 0;
}

inline bool boundary_inside(const std::set<size_t> &boundaries, size_t lo,
                            size_t hi) {
    if (boundaries.empty()) {
        return false;
    }
    auto it = boundaries.upper_bound(lo);
    return it != boundaries.end() && *it < hi;
}

inline bool is_rich_proper_src(const std::string &src) {
    return src == "moegirl" || src == "thuocl" || src == "web_slang" ||
           src == "zhwiki";
}

inline bool extract_full_syllables(const std::vector<std::string> &seg_tokens,
                                   std::vector<std::string> &out_syls) {
    out_syls.clear();
    if (seg_tokens.empty()) {
        return false;
    }
    out_syls.reserve(seg_tokens.size());
    for (const auto &tok : seg_tokens) {
        if (tok.size() <= 5 || tok.rfind("<py:", 0) != 0 || tok.back() != '>') {
            return false;
        }
        std::string s = tok.substr(4, tok.size() - 5);
        if (s.empty()) {
            return false;
        }
        if (s.size() == 1 && s != "a" && s != "e" && s != "o") {
            return false;
        }
        if (s == "zh" || s == "ch" || s == "sh") {
            return false;
        }
        for (char c : s) {
            if (c < 'a' || c > 'z') {
                return false;
            }
        }
        out_syls.push_back(std::move(s));
    }
    return true;
}

inline std::string fuzzy_canonical_with_ln(const std::string &syl) {
    std::string f = fuzzy_canonical_str(syl);
    if (!f.empty() && f[0] == 'n') {
        f[0] = 'l';
    }
    return f;
}

inline bool syls_exact_match_slice(const std::vector<std::string> &entry_syls,
                                   const std::vector<std::string> &syls,
                                   size_t start, size_t len) {
    if (entry_syls.size() != len) {
        return false;
    }
    for (size_t k = 0; k < len; ++k) {
        if (entry_syls[k] != syls[start + k]) {
            return false;
        }
    }
    return true;
}

inline int count_fuzzy_syl_mismatches(const std::vector<std::string> &entry_syls,
                                      const std::vector<std::string> &syls,
                                      size_t start, size_t len,
                                      bool allow_ln) {
    if (entry_syls.size() != len) {
        return -1;
    }
    int mismatches = 0;
    for (size_t k = 0; k < len; ++k) {
        if (entry_syls[k] == syls[start + k]) {
            continue;
        }
        if (fuzzy_canonical_str(entry_syls[k]) ==
            fuzzy_canonical_str(syls[start + k])) {
            ++mismatches;
            continue;
        }
        if (allow_ln &&
            fuzzy_canonical_with_ln(entry_syls[k]) ==
                fuzzy_canonical_with_ln(syls[start + k])) {
            ++mismatches;
            continue;
        }
        return -1;
    }
    return mismatches;
}

inline double span_word_quality(double base_boost, const std::string &src) {
    if (src == "rime_ice") {
        double t = std::max(0.0, (base_boost - 0.85) / 0.75);
        return 1.60 + t * 1.40;
    }
    if (src == "zhwiki") {
        if (base_boost >= 1.99) {
            return 2.70;
        }
        double t = std::max(0.0, (base_boost - 1.50) / 0.50);
        return 1.30 + t * 1.10;
    }
    if (src == "thuocl") {
        double t = std::max(0.0, (base_boost - 2.00) / 0.25);
        return 1.40 + t * 1.10;
    }
    if (src == "moegirl") {
        if (base_boost >= 2.70) {
            return 2.80;
        }
        double t = std::max(0.0, (base_boost - 2.25) / 0.45);
        return 1.30 + t * 0.90;
    }
    return 1.80;
}

inline double subspan_entry_boost(size_t len, double base_boost,
                                  const std::string &src) {
    const bool rich = is_rich_proper_src(src);
    if (len >= 4) {
        if (rich) {
            return std::min(7.5, base_boost + 1.4 * static_cast<double>(len - 1));
        }
        return std::min(6.0, base_boost + 1.1 * static_cast<double>(len - 1));
    }
    if (len == 3) {
        if (rich) {
            return std::min(5.0, base_boost + 2.2);
        }
        return std::min(3.5, base_boost + 1.5);
    }
    if (len == 2) {
        if (src == "rime_ice") {
            return std::min(1.4, base_boost * 0.75);
        }
        return std::min(1.5, base_boost * 0.55);
    }
    return 0.0;
}

} // namespace qwen_pinyin::detail
