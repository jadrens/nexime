#pragma once

#include <filesystem>
#include <mutex>
#include <optional>
#include <string>
#include <string_view>
#include <unordered_map>
#include <vector>

#include "common/protocol.hpp"
#include "engine/schemas.hpp"

struct sqlite3;
struct sqlite3_stmt;

namespace nexime::engine {

struct SingleCharEntry {
    std::string ch;
    double weight = 1.0;
    std::vector<std::string> wb_codes;
    std::vector<std::string> moqi_codes;
    std::vector<std::string> flypy_codes;
    std::vector<std::string> zrm_codes;
};

struct LexiconPaths {
    std::filesystem::path rime_base_db;
    std::filesystem::path pinyin_lexicon_db;
    std::filesystem::path single_chars_json;
    std::filesystem::path custom_phrases_json;
    std::filesystem::path typo_graph_json;
};

class LexiconPhase0 {
public:
    LexiconPhase0() = default;
    ~LexiconPhase0();

    LexiconPhase0(const LexiconPhase0 &) = delete;
    LexiconPhase0 &operator=(const LexiconPhase0 &) = delete;

    bool init(const LexiconPaths &paths);
    void close();

    bool has_base_db() const { return base_db_ != nullptr; }
    bool has_extended_db() const { return ext_db_ != nullptr; }
    size_t single_char_syllable_count() const { return single_chars_by_py_.size(); }

    std::vector<proto::CandidateItem> translate(
        const ExpandedInput &exp,
        std::string_view raw_input,
        bool typo_tolerant) const;

    std::string primary_aux_hint(const std::string &ch, std::string_view schema_id) const;

private:
    struct SpanWord {
        std::string word;
        double quality = 0.0;
        std::string src;
    };

    void load_single_chars(const std::filesystem::path &path);
    void load_custom_phrases(const std::filesystem::path &path);
    void load_typo_syllables(const std::filesystem::path &path);

    const std::vector<std::string> &get_char_aux_codes(const std::string &ch, std::string_view schema_id) const;
    bool matches_single_char_aux(const std::string &ch, std::string_view aux, std::string_view schema_id) const;
    double score_multi_char_aux(const std::string &word, std::string_view aux, std::string_view schema_id) const;

    double calibrated_ext_quality(const std::string &word, double boost, const std::string &syls, const std::string &src) const;
    std::vector<SpanWord> get_span_words(const std::vector<std::string> &syls, bool is_shuangpin, size_t max_n) const;
    std::vector<SpanWord> get_fuzzy_span_words(const std::vector<std::string> &syls, bool is_shuangpin, size_t max_n) const;
    std::vector<SpanWord> get_trailing_prefix_span_words(const std::vector<std::string> &syls, size_t max_n) const;
    std::vector<std::pair<std::string, double>> compose_k_best_dag(
        const std::vector<std::string> &syls,
        bool is_shuangpin,
        bool typo_tolerant,
        std::string_view aux,
        std::string_view schema_id,
        int k) const;

    mutable std::mutex db_mu_;
    sqlite3 *base_db_ = nullptr;
    sqlite3 *ext_db_ = nullptr;
    sqlite3_stmt *stmt_base_exact_ = nullptr;
    sqlite3_stmt *stmt_base_prefix_ = nullptr;
    sqlite3_stmt *stmt_ext_exact_ = nullptr;
    sqlite3_stmt *stmt_ext_jianpin_ = nullptr;
    sqlite3_stmt *stmt_ext_fuzzy_ = nullptr;
    sqlite3_stmt *stmt_ext_prefix_ = nullptr;

    std::unordered_map<std::string, std::vector<SingleCharEntry>> single_chars_by_py_;
    std::unordered_map<std::string, std::vector<SingleCharEntry>> initial_top_chars_;
    std::unordered_map<std::string, SingleCharEntry> char_meta_;
    std::unordered_map<std::string, double> py_char_weight_;
    std::unordered_map<std::string, std::vector<std::string>> custom_phrases_;
};

} // namespace nexime::engine
