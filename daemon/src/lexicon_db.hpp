#pragma once

#include <set>
#include <sqlite3.h>
#include <string>
#include <unordered_map>
#include <utility>
#include <vector>

namespace qwen_pinyin {

struct RecallItem {
    std::string word;
    double boost = 0.0;
    double fuzzy_penalty = 0.0;
    int n_abbrevs = 0;
    std::string source;
};

struct PhoneticMatch {
    bool matched = false;
    int n_abbrevs = 0;
    double typo_cost = 0.0;
};

struct RawLexEntry {
    std::string word;
    double boost = 0.0;
    std::vector<std::string> syls;
    std::string src;
};

class LexiconDB {
public:
    LexiconDB() = default;
    ~LexiconDB();

    LexiconDB(const LexiconDB &) = delete;
    LexiconDB &operator=(const LexiconDB &) = delete;

    bool init(const std::string &sqlite_path,
              const std::string &typo_graph_path);
    void release_memory();

    const std::set<std::string> &syllable_set() const { return syl_set_; }
    bool lexicon_loaded() const { return db_ != nullptr; }

    double lookup_exact_boost(const std::string &cand,
                              const std::string &py_clean) const;

    double lookup_subspan_boost(const std::string &cand,
                                const std::vector<std::string> &seg_tokens) const;

    PhoneticMatch match_pinyin_to_hanzi(const std::string &cand,
                                        const std::string &py_raw) const;

    PhoneticMatch match_pinyin_to_hanzi_typo(const std::string &cand,
                                             const std::string &py_raw,
                                             int max_typos = 2,
                                             const std::string &scheme = "quanpin") const;

    bool match_pinyin_to_hanzi_fuzzy(const std::string &cand,
                                     const std::string &py_raw,
                                     double &out_fuzzy_pen) const;

    std::vector<RecallItem> recall(const std::string &py_raw,
                                   const std::vector<std::string> &seg_tokens,
                                   int max_cands = 20) const;

    const std::vector<std::string> &get_char_readings(const std::string &ch) const;

private:
    static double effective_exact_boost(const std::string &word,
                                        double base_boost,
                                        const std::string &src,
                                        size_t n_exact_hits);

    static bool check_syls_boundaries(const std::vector<std::string> &syls,
                                      const std::set<size_t> &boundaries);

    std::vector<RawLexEntry> query_table(sqlite3_stmt *stmt,
                                         const std::string &key) const;

    bool query_exact_word(const std::string &py_key,
                          const std::string &word,
                          RawLexEntry &out_entry) const;

    std::vector<RecallItem> compose_long_text_dag(
        const std::vector<std::string> &syls,
        int max_results) const;

    void load_single_chars_fallback(const std::string &sqlite_path);
    void build_shuangpin_typo_maps();

    sqlite3 *db_ = nullptr;
    sqlite3_stmt *stmt_exact_ = nullptr;
    sqlite3_stmt *stmt_exact_word_ = nullptr;
    sqlite3_stmt *stmt_jianpin_ = nullptr;
    sqlite3_stmt *stmt_fuzzy_ = nullptr;

    std::set<std::string> syl_set_;
    std::unordered_map<std::string, std::vector<std::string>> char_pinyin_;
    std::unordered_map<std::string, std::vector<std::string>> top_single_chars_;
    std::unordered_map<std::string, std::vector<std::pair<std::string, double>>>
        reverse_typo_by_true_;
    std::unordered_map<std::string, std::vector<std::pair<std::string, double>>>
        sp_typo_microsoft_;
    std::unordered_map<std::string, std::vector<std::pair<std::string, double>>>
        sp_typo_xiaohe_;
    std::unordered_map<std::string, std::vector<std::pair<std::string, double>>>
        sp_typo_ziranma_;
};

} // namespace qwen_pinyin
