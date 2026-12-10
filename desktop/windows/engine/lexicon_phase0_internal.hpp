#pragma once

#include <sqlite3.h>

#include <algorithm>
#include <cctype>
#include <mutex>
#include <string>
#include <string_view>
#include <unordered_set>
#include <vector>

#include "engine/schemas.hpp"

namespace nexime::engine::lexicon_detail {

inline constexpr int kViterbiBeamK = 4;
inline constexpr double kDagStepPenalty = 2.8;

struct BaseRow {
    std::string word;
    double weight = 0.0;
    std::string syls;
};

struct ExtRow {
    std::string word;
    double boost = 0.0;
    std::string syls;
    std::string src;
};

inline std::string to_lower_ascii(std::string_view s) {
    std::string out;
    out.reserve(s.size());
    for (unsigned char c : s) {
        if (c >= 'A' && c <= 'Z') {
            out.push_back(static_cast<char>(c + 32));
        } else {
            out.push_back(static_cast<char>(c));
        }
    }
    return out;
}

inline std::string trim_ascii(std::string_view s) {
    size_t start = 0;
    while (start < s.size() && std::isspace(static_cast<unsigned char>(s[start]))) {
        ++start;
    }
    size_t end = s.size();
    while (end > start && std::isspace(static_cast<unsigned char>(s[end - 1]))) {
        --end;
    }
    return std::string(s.substr(start, end - start));
}

inline bool is_ascii_lower_alpha(std::string_view s) {
    if (s.empty()) return false;
    for (unsigned char c : s) {
        if (c < 'a' || c > 'z') return false;
    }
    return true;
}

inline std::string strip_apostrophes_lower(std::string_view s) {
    std::string out;
    out.reserve(s.size());
    for (unsigned char c : s) {
        if (c == '\'') continue;
        if (c >= 'A' && c <= 'Z') {
            out.push_back(static_cast<char>(c + 32));
        } else {
            out.push_back(static_cast<char>(c));
        }
    }
    return out;
}

inline std::vector<std::string> split_by_char(std::string_view s, char delim) {
    std::vector<std::string> out;
    size_t pos = 0;
    while (pos < s.size()) {
        size_t next = s.find(delim, pos);
        if (next == std::string_view::npos) next = s.size();
        if (next > pos) {
            out.emplace_back(s.substr(pos, next - pos));
        }
        pos = next + 1;
    }
    return out;
}

inline std::string join_strings(const std::vector<std::string> &v, std::string_view sep) {
    std::string out;
    for (size_t i = 0; i < v.size(); ++i) {
        if (i > 0) out += sep;
        out += v[i];
    }
    return out;
}

inline std::string replace_all(std::string s, std::string_view from, std::string_view to) {
    size_t pos = 0;
    while ((pos = s.find(from, pos)) != std::string::npos) {
        s.replace(pos, from.size(), to);
        pos += to.size();
    }
    return s;
}

inline std::string fuzzy_canonical_key(std::string_view py_clean) {
    std::string s(py_clean);
    // zh/ch/sh -> z/c/s
    s = replace_all(std::move(s), "zh", "z");
    s = replace_all(std::move(s), "ch", "c");
    s = replace_all(std::move(s), "sh", "s");
    // ang/eng/ing -> an/en/in
    s = replace_all(std::move(s), "ang", "an");
    s = replace_all(std::move(s), "eng", "en");
    s = replace_all(std::move(s), "ing", "in");
    // lve/nve -> lue/nue
    s = replace_all(std::move(s), "lve", "lue");
    s = replace_all(std::move(s), "nve", "nue");
    return s;
}

inline std::string fuzzy_canonical_with_ln(std::string_view syl) {
    std::string f = fuzzy_canonical_key(syl);
    if (!f.empty() && f[0] == 'n') {
        f[0] = 'l';
    }
    return f;
}

inline int count_fuzzy_syl_mismatches(
    const std::vector<std::string> &entry_syls,
    const std::vector<std::string> &target_syls,
    bool allow_ln) {
    if (entry_syls.size() != target_syls.size()) return -1;
    int mismatches = 0;
    for (size_t i = 0; i < target_syls.size(); ++i) {
        const auto &a = entry_syls[i];
        const auto &b = target_syls[i];
        if (a == b) continue;
        if (fuzzy_canonical_key(a) == fuzzy_canonical_key(b)) {
            ++mismatches;
            continue;
        }
        if (allow_ln && fuzzy_canonical_with_ln(a) == fuzzy_canonical_with_ln(b)) {
            ++mismatches;
            continue;
        }
        return -1;
    }
    return mismatches;
}

inline bool check_apostrophe_boundaries(std::string_view syls_str, std::string_view expanded_with_apos) {
    if (expanded_with_apos.find('\'') == std::string_view::npos) return true;
    auto parts = split_by_char(expanded_with_apos, '\'');
    std::unordered_set<size_t> boundaries;
    size_t acc = 0;
    for (size_t i = 0; i + 1 < parts.size(); ++i) {
        acc += parts[i].size();
        boundaries.insert(acc);
    }
    std::unordered_set<size_t> ends;
    size_t pos = 0;
    for (const auto &s : split_by_char(syls_str, ' ')) {
        pos += s.size();
        ends.insert(pos);
    }
    for (size_t b : boundaries) {
        if (!ends.count(b)) return false;
    }
    return true;
}

inline bool is_incomplete_syllable(const std::string &syl, bool is_shuangpin) {
    if (syl.empty()) return false;
    if (syl == "zh" || syl == "ch" || syl == "sh") return true;
    if (!valid_syllables().count(syl)) return true;
    if (is_shuangpin && syl.size() == 1 && syl != "a" && syl != "e" && syl != "o") {
        return true;
    }
    return false;
}

inline std::string prefix_upper_bound(std::string_view prefix) {
    if (prefix.empty()) return {};
    std::string upper(prefix);
    upper.back() = static_cast<char>(static_cast<unsigned char>(upper.back()) + 1);
    return upper;
}

inline std::string col_text(sqlite3_stmt *stmt, int col) {
    const unsigned char *txt = sqlite3_column_text(stmt, col);
    if (!txt) return {};
    int bytes = sqlite3_column_bytes(stmt, col);
    if (bytes <= 0) return {};
    return std::string(reinterpret_cast<const char *>(txt), static_cast<size_t>(bytes));
}

inline bool starts_with(std::string_view s, std::string_view prefix) {
    return s.size() >= prefix.size() && s.compare(0, prefix.size(), prefix) == 0;
}

inline std::vector<BaseRow> run_base_exact(std::mutex &mu, sqlite3_stmt *stmt, const std::string &py) {
    std::vector<BaseRow> out;
    if (!stmt) return out;
    std::lock_guard<std::mutex> lock(mu);
    sqlite3_reset(stmt);
    sqlite3_clear_bindings(stmt);
    sqlite3_bind_text(stmt, 1, py.c_str(), static_cast<int>(py.size()), SQLITE_TRANSIENT);
    while (sqlite3_step(stmt) == SQLITE_ROW) {
        BaseRow r;
        r.word = col_text(stmt, 0);
        r.weight = sqlite3_column_double(stmt, 1);
        r.syls = col_text(stmt, 2);
        if (!r.word.empty()) out.push_back(std::move(r));
    }
    sqlite3_reset(stmt);
    return out;
}

inline std::vector<BaseRow> run_base_prefix(
    std::mutex &mu,
    sqlite3_stmt *stmt,
    const std::string &lo,
    const std::string &hi) {
    std::vector<BaseRow> out;
    if (!stmt) return out;
    std::lock_guard<std::mutex> lock(mu);
    sqlite3_reset(stmt);
    sqlite3_clear_bindings(stmt);
    sqlite3_bind_text(stmt, 1, lo.c_str(), static_cast<int>(lo.size()), SQLITE_TRANSIENT);
    sqlite3_bind_text(stmt, 2, hi.c_str(), static_cast<int>(hi.size()), SQLITE_TRANSIENT);
    while (sqlite3_step(stmt) == SQLITE_ROW) {
        BaseRow r;
        r.word = col_text(stmt, 0);
        r.weight = sqlite3_column_double(stmt, 1);
        r.syls = col_text(stmt, 2);
        if (!r.word.empty()) out.push_back(std::move(r));
    }
    sqlite3_reset(stmt);
    return out;
}

inline std::vector<ExtRow> run_ext_single(std::mutex &mu, sqlite3_stmt *stmt, const std::string &key) {
    std::vector<ExtRow> out;
    if (!stmt) return out;
    std::lock_guard<std::mutex> lock(mu);
    sqlite3_reset(stmt);
    sqlite3_clear_bindings(stmt);
    sqlite3_bind_text(stmt, 1, key.c_str(), static_cast<int>(key.size()), SQLITE_TRANSIENT);
    while (sqlite3_step(stmt) == SQLITE_ROW) {
        ExtRow r;
        r.word = col_text(stmt, 0);
        r.boost = sqlite3_column_double(stmt, 1);
        r.syls = col_text(stmt, 2);
        r.src = col_text(stmt, 3);
        if (!r.word.empty()) out.push_back(std::move(r));
    }
    sqlite3_reset(stmt);
    return out;
}

inline std::vector<ExtRow> run_ext_prefix(
    std::mutex &mu,
    sqlite3_stmt *stmt,
    const std::string &lo,
    const std::string &hi) {
    std::vector<ExtRow> out;
    if (!stmt) return out;
    std::lock_guard<std::mutex> lock(mu);
    sqlite3_reset(stmt);
    sqlite3_clear_bindings(stmt);
    sqlite3_bind_text(stmt, 1, lo.c_str(), static_cast<int>(lo.size()), SQLITE_TRANSIENT);
    sqlite3_bind_text(stmt, 2, hi.c_str(), static_cast<int>(hi.size()), SQLITE_TRANSIENT);
    while (sqlite3_step(stmt) == SQLITE_ROW) {
        ExtRow r;
        r.word = col_text(stmt, 0);
        r.boost = sqlite3_column_double(stmt, 1);
        r.syls = col_text(stmt, 2);
        r.src = col_text(stmt, 3);
        if (!r.word.empty()) out.push_back(std::move(r));
    }
    sqlite3_reset(stmt);
    return out;
}

} // namespace nexime::engine::lexicon_detail
