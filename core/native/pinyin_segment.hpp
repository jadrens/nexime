#pragma once

#include <cstdint>
#include <set>
#include <string>
#include <vector>

namespace qwen_pinyin {

struct ParsedPinyin {
    std::string py_clean;
    std::vector<std::string> chunks;
    std::set<size_t> boundaries;
};

/// Convert UTF-8 'ü' -> 'v' and ASCII uppercase A-Z -> a-z.
std::string normalize_umlaut_lower(const std::string &raw);

/// Strip non-[a-z0-9] after umlaut/lowercase normalization.
std::string norm_syl(const std::string &s);

/// Parse raw pinyin string (handles whitespace / apostrophe boundaries).
ParsedPinyin parse_py_input(const std::string &py_raw);

/// Greedy max-forward segmentation (length 6 down to 2) matching pinyin_utils.py.
std::vector<std::string> segment_pinyin(const std::string &py_raw,
                                        const std::set<std::string> &syl_set);

/// Lossless letter-level keystroke tokenizer for Chiboard (`全拼音2汉字`) continuous mode.
std::vector<std::string> segment_chiboard_keys(const std::string &py_raw);

/// Canonicalize flat/retroflex & -n/-ng fuzzy string for lexicon lookup.
std::string fuzzy_canonical_str(const std::string &py_clean);

/// UTF-8 codepoint splitter returning single-codepoint UTF-8 strings.
std::vector<std::string> split_utf8_chars(const std::string &s);

/// Decode first codepoint of UTF-8 string.
uint32_t utf8_first_cp(const std::string &ch);

inline bool is_hanzi_cp(uint32_t cp) {
    return cp >= 0x4E00 && cp <= 0x9FFF;
}

inline bool is_ascii_alnum_cp(uint32_t cp) {
    return (cp >= 'a' && cp <= 'z') || (cp >= 'A' && cp <= 'Z') ||
           (cp >= '0' && cp <= '9');
}

/// Jianpin signature matching _jianpin_of_syls in 05_infer.py.
std::string jianpin_of_syls(const std::string &word,
                            const std::vector<std::string> &syls);

/// Keep at most `max_chars` trailing UTF-8 codepoints.
std::string utf8_tail(const std::string &s, size_t max_chars);

/// Pop the last UTF-8 codepoint in place.
void utf8_pop_back(std::string &s);

} // namespace qwen_pinyin
