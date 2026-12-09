#include "lexicon_db.hpp"
#include "lexicon_db_internal.hpp"
#include "pinyin_segment.hpp"

#include <algorithm>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <memory>
#include <mutex>
#include <nlohmann/json.hpp>

namespace qwen_pinyin {

namespace detail {

std::shared_ptr<std::recursive_mutex> get_lexicon_mutex(const LexiconDB *self,
                                                        bool erase) {
    static std::mutex s_reg_mu;
    static std::unordered_map<const LexiconDB *,
                              std::shared_ptr<std::recursive_mutex>>
        s_reg;
    std::lock_guard<std::mutex> g(s_reg_mu);
    if (erase) {
        auto it = s_reg.find(self);
        if (it == s_reg.end()) {
            return std::make_shared<std::recursive_mutex>();
        }
        auto ptr = std::move(it->second);
        s_reg.erase(it);
        return ptr ? ptr : std::make_shared<std::recursive_mutex>();
    }
    auto &ptr = s_reg[self];
    if (!ptr) {
        ptr = std::make_shared<std::recursive_mutex>();
    }
    return ptr;
}

} // namespace detail

using detail::boundary_inside;
using detail::count_fuzzy_syl_mismatches;
using detail::extract_full_syllables;
using detail::get_lexicon_mutex;
using detail::is_extended_hanzi_cp;
using detail::is_single_or_incomplete_py_tok;
using detail::split_space_tokens;
using detail::starts_with_at;
using detail::strip_ws;
using detail::subspan_entry_boost;
using detail::syls_exact_match_slice;

LexiconDB::~LexiconDB() {
    auto mu = get_lexicon_mutex(this);
    {
        std::lock_guard<std::recursive_mutex> lock(*mu);
        if (stmt_exact_) {
            sqlite3_finalize(stmt_exact_);
            stmt_exact_ = nullptr;
        }
        if (stmt_exact_word_) {
            sqlite3_finalize(stmt_exact_word_);
            stmt_exact_word_ = nullptr;
        }
        if (stmt_jianpin_) {
            sqlite3_finalize(stmt_jianpin_);
            stmt_jianpin_ = nullptr;
        }
        if (stmt_fuzzy_) {
            sqlite3_finalize(stmt_fuzzy_);
            stmt_fuzzy_ = nullptr;
        }
        if (db_) {
            sqlite3_close(db_);
            db_ = nullptr;
        }
    }
    get_lexicon_mutex(this, true);
}

bool LexiconDB::init(const std::string &sqlite_path,
                     const std::string &typo_graph_path) {
    auto mu = get_lexicon_mutex(this);
    std::lock_guard<std::recursive_mutex> lock(*mu);

    // Clean up any previous state if re-initialized
    if (stmt_exact_) { sqlite3_finalize(stmt_exact_); stmt_exact_ = nullptr; }
    if (stmt_exact_word_) { sqlite3_finalize(stmt_exact_word_); stmt_exact_word_ = nullptr; }
    if (stmt_jianpin_) { sqlite3_finalize(stmt_jianpin_); stmt_jianpin_ = nullptr; }
    if (stmt_fuzzy_) { sqlite3_finalize(stmt_fuzzy_); stmt_fuzzy_ = nullptr; }
    if (db_) { sqlite3_close(db_); db_ = nullptr; }

    std::set<std::string> new_syl_set;
    std::unordered_map<std::string, std::vector<std::pair<std::string, double>>>
        new_rev_typo;

    // 1. Load typo_graph.json safely without leaking exceptions across JNI/C boundaries
    try {
        std::ifstream ifs(typo_graph_path);
        if (!ifs) {
            std::cerr << "[ERROR] Cannot open typo_graph.json: "
                      << typo_graph_path << "\n";
            return false;
        }
        nlohmann::json j = nlohmann::json::parse(ifs);
        for (const auto &s : j.at("syllables")) {
            new_syl_set.insert(s.get<std::string>());
        }
        for (auto it = j.at("reverse_typo_by_true").begin();
             it != j.at("reverse_typo_by_true").end(); ++it) {
            std::vector<std::pair<std::string, double>> vec;
            for (const auto &pair_v : it.value()) {
                vec.emplace_back(pair_v.at(0).get<std::string>(),
                                 pair_v.at(1).get<double>());
            }
            new_rev_typo.emplace(it.key(), std::move(vec));
        }
    } catch (const std::exception &e) {
        std::cerr << "[ERROR] Failed to parse typo_graph.json ("
                  << typo_graph_path << "): " << e.what() << "\n";
        return false;
    } catch (...) {
        std::cerr << "[ERROR] Unknown error parsing typo_graph.json: "
                  << typo_graph_path << "\n";
        return false;
    }

    std::unordered_map<std::string, std::vector<std::string>> new_char_pinyin;

    // 2. Open SQLite lexicon read-only (optional if empty/missing, but expected)
    if (!sqlite_path.empty()) {
        int rc = sqlite3_open_v2(sqlite_path.c_str(), &db_,
                                 SQLITE_OPEN_READONLY | SQLITE_OPEN_FULLMUTEX,
                                 nullptr);
        if (rc != SQLITE_OK) {
            std::cerr << "[WARN] Failed to open SQLite lexicon (" << sqlite_path
                      << "): " << (db_ ? sqlite3_errmsg(db_) : "oom") << "\n";
            if (db_) {
                sqlite3_close(db_);
                db_ = nullptr;
            }
            return false;
        }

        sqlite3_exec(db_, "PRAGMA cache_size = -4096;", nullptr, nullptr, nullptr);
        sqlite3_exec(db_, "PRAGMA temp_store = MEMORY;", nullptr, nullptr, nullptr);

        // Prepare lookup queries (full `pinyin_lexicon.sqlite` or compact Android `rime_base_words.sqlite`)
        const char *q_exact =
            "SELECT word, boost, syls, src FROM exact_entries WHERE py = ?;";
        const char *q_exact_w =
            "SELECT word, boost, syls, src FROM exact_entries WHERE py = ? AND word = ? LIMIT 1;";
        const char *q_jp =
            "SELECT word, boost, syls, src FROM jianpin_entries WHERE jp = ?;";
        const char *q_fz =
            "SELECT word, boost, syls, src FROM fuzzy_entries WHERE fkey = ?;";

        if (sqlite3_prepare_v2(db_, q_exact, -1, &stmt_exact_, nullptr) != SQLITE_OK ||
            sqlite3_prepare_v2(db_, q_exact_w, -1, &stmt_exact_word_, nullptr) != SQLITE_OK ||
            sqlite3_prepare_v2(db_, q_jp, -1, &stmt_jianpin_, nullptr) != SQLITE_OK ||
            sqlite3_prepare_v2(db_, q_fz, -1, &stmt_fuzzy_, nullptr) != SQLITE_OK) {
            if (stmt_exact_) { sqlite3_finalize(stmt_exact_); stmt_exact_ = nullptr; }
            if (stmt_exact_word_) { sqlite3_finalize(stmt_exact_word_); stmt_exact_word_ = nullptr; }
            if (stmt_jianpin_) { sqlite3_finalize(stmt_jianpin_); stmt_jianpin_ = nullptr; }
            if (stmt_fuzzy_) { sqlite3_finalize(stmt_fuzzy_); stmt_fuzzy_ = nullptr; }

            // Fallback to compact `base_words(py, rank, word, weight, syls)` schema on mobile
            const char *q_base =
                "SELECT word, (1.56 - MIN(0.65, rank * 0.03)), syls, 'rime_ice' "
                "FROM base_words WHERE py = ? ORDER BY rank ASC LIMIT 24;";
            const char *q_base_w =
                "SELECT word, (1.56 - MIN(0.65, rank * 0.03)), syls, 'rime_ice' "
                "FROM base_words WHERE py = ? AND word = ? LIMIT 1;";
            if (sqlite3_prepare_v2(db_, q_base, -1, &stmt_exact_, nullptr) != SQLITE_OK ||
                sqlite3_prepare_v2(db_, q_base_w, -1, &stmt_exact_word_, nullptr) != SQLITE_OK) {
                if (stmt_exact_) { sqlite3_finalize(stmt_exact_); stmt_exact_ = nullptr; }
                if (stmt_exact_word_) { sqlite3_finalize(stmt_exact_word_); stmt_exact_word_ = nullptr; }
                std::cerr << "[WARN] SQLite lexicon has neither exact_entries nor base_words ("
                          << sqlite_path << "); continuing with typo_graph only\n";
            }
        }

        // Load char_pinyin into memory (~21K-42K chars, ~1.5 MB RAM)
        sqlite3_stmt *stmt_cp = nullptr;
        if (sqlite3_prepare_v2(db_, "SELECT ch, readings FROM char_pinyin;", -1,
                               &stmt_cp, nullptr) == SQLITE_OK) {
            while (sqlite3_step(stmt_cp) == SQLITE_ROW) {
                const char *ch =
                    reinterpret_cast<const char *>(sqlite3_column_text(stmt_cp, 0));
                const char *rds =
                    reinterpret_cast<const char *>(sqlite3_column_text(stmt_cp, 1));
                if (ch && rds) {
                    new_char_pinyin.emplace(ch, split_space_tokens(rds));
                }
            }
            sqlite3_finalize(stmt_cp);
        }
    }

    syl_set_.swap(new_syl_set);
    reverse_typo_by_true_.swap(new_rev_typo);
    char_pinyin_.swap(new_char_pinyin);
    top_single_chars_.clear();
    load_single_chars_fallback(sqlite_path);
    build_shuangpin_typo_maps();

    std::cerr << "[LexiconDB] syllables=" << syl_set_.size()
              << " typo_keys=" << reverse_typo_by_true_.size()
              << " char_pinyin=" << char_pinyin_.size()
              << " single_chars=" << top_single_chars_.size()
              << " sp_typo=(ms:" << sp_typo_microsoft_.size()
              << ",xh:" << sp_typo_xiaohe_.size()
              << ",zrm:" << sp_typo_ziranma_.size() << ")\n";
    return true;
}

void LexiconDB::load_single_chars_fallback(const std::string &sqlite_path) {
    std::vector<std::filesystem::path> candidates;
    if (!sqlite_path.empty()) {
        auto dir = std::filesystem::path(sqlite_path).parent_path();
        if (!dir.empty()) {
            candidates.push_back(dir / "single_chars.json");
        }
    }
    const char *xdg = std::getenv("XDG_DATA_HOME");
    std::string data_home;
    if (xdg && std::strlen(xdg) > 0) {
        data_home = xdg;
    } else {
        const char *home = std::getenv("HOME");
        if (home && std::strlen(home) > 0) {
            data_home = std::string(home) + "/.local/share";
        }
    }
    if (!data_home.empty()) {
        candidates.push_back(std::filesystem::path(data_home) / "nexime" / "single_chars.json");
    }

    for (const auto &p : candidates) {
        std::error_code ec;
        if (!std::filesystem::exists(p, ec)) {
            continue;
        }
        try {
            std::ifstream ifs(p);
            if (!ifs) continue;
            nlohmann::json j = nlohmann::json::parse(ifs);
            if (!j.is_object()) continue;
            std::unordered_map<std::string, std::vector<std::string>> loaded;
            loaded.reserve(j.size());
            for (auto it = j.begin(); it != j.end(); ++it) {
                if (!it.value().is_array()) continue;
                std::vector<std::string> chars;
                chars.reserve(4);
                for (const auto &entry : it.value()) {
                    if (entry.is_array() && !entry.empty() && entry[0].is_string()) {
                        std::string ch = entry[0].get<std::string>();
                        if (!ch.empty()) {
                            chars.push_back(std::move(ch));
                            if (chars.size() >= 4) break;
                        }
                    }
                }
                if (!chars.empty()) {
                    loaded.emplace(it.key(), std::move(chars));
                }
            }
            if (!loaded.empty()) {
                top_single_chars_.swap(loaded);
                return;
            }
        } catch (...) {
            // Optional fallback asset; ignore parse errors
        }
    }
}

void LexiconDB::release_memory() {
    auto mu = get_lexicon_mutex(this);
    std::lock_guard<std::recursive_mutex> lock(*mu);
    if (stmt_exact_) {
        sqlite3_reset(stmt_exact_);
        sqlite3_clear_bindings(stmt_exact_);
    }
    if (stmt_exact_word_) {
        sqlite3_reset(stmt_exact_word_);
        sqlite3_clear_bindings(stmt_exact_word_);
    }
    if (stmt_jianpin_) {
        sqlite3_reset(stmt_jianpin_);
        sqlite3_clear_bindings(stmt_jianpin_);
    }
    if (stmt_fuzzy_) {
        sqlite3_reset(stmt_fuzzy_);
        sqlite3_clear_bindings(stmt_fuzzy_);
    }
    if (db_) {
        sqlite3_db_release_memory(db_);
    }
}

const std::vector<std::string> &
LexiconDB::get_char_readings(const std::string &ch) const {
    static const std::vector<std::string> kEmpty;
    auto mu = get_lexicon_mutex(this);
    std::lock_guard<std::recursive_mutex> lock(*mu);
    auto it = char_pinyin_.find(ch);
    return it == char_pinyin_.end() ? kEmpty : it->second;
}

double LexiconDB::effective_exact_boost(const std::string &word,
                                        double base_boost,
                                        const std::string &src,
                                        size_t n_exact_hits) {
    auto chars = split_utf8_chars(word);
    int n_han = 0;
    for (const auto &ch : chars) {
        uint32_t cp = utf8_first_cp(ch);
        if (is_hanzi_cp(cp) || is_extended_hanzi_cp(cp)) {
            ++n_han;
        }
    }
    if (n_han <= 2) {
        return base_boost;
    }
    const bool rich_src =
        (src == "moegirl" || src == "thuocl" || src == "web_slang" ||
         src == "zhwiki");
    if (n_han == 3) {
        double len_bonus = rich_src ? 4.4 : 4.0;
        double uniq_bonus = (n_exact_hits >= 1 && n_exact_hits <= 3) ? 1.2 : 0.0;
        return std::min(12.0, base_boost + len_bonus + uniq_bonus);
    }
    double per_char = rich_src ? 2.3 : 1.8;
    double len_bonus = per_char * static_cast<double>(n_han - 1);
    double uniq_bonus = (n_exact_hits >= 1 && n_exact_hits <= 3)
                            ? 1.5
                            : ((n_exact_hits <= 6) ? 0.7 : 0.0);
    return std::min(16.0, base_boost + len_bonus + uniq_bonus);
}

bool LexiconDB::check_syls_boundaries(const std::vector<std::string> &syls,
                                      const std::set<size_t> &boundaries) {
    if (boundaries.empty()) {
        return true;
    }
    std::set<size_t> ends;
    size_t pos = 0;
    for (const auto &s : syls) {
        pos += s.size();
        ends.insert(pos);
    }
    for (size_t b : boundaries) {
        if (!ends.count(b)) {
            return false;
        }
    }
    return true;
}

std::vector<RawLexEntry> LexiconDB::query_table(sqlite3_stmt *stmt,
                                                const std::string &key) const {
    std::vector<RawLexEntry> rows;
    auto mu = get_lexicon_mutex(this);
    std::lock_guard<std::recursive_mutex> lock(*mu);
    if (!stmt || key.empty()) {
        return rows;
    }
    sqlite3_reset(stmt);
    sqlite3_clear_bindings(stmt);
    if (sqlite3_bind_text(stmt, 1, key.data(), static_cast<int>(key.size()),
                          SQLITE_TRANSIENT) != SQLITE_OK) {
        sqlite3_reset(stmt);
        sqlite3_clear_bindings(stmt);
        return rows;
    }
    while (sqlite3_step(stmt) == SQLITE_ROW) {
        const char *w =
            reinterpret_cast<const char *>(sqlite3_column_text(stmt, 0));
        double b = sqlite3_column_double(stmt, 1);
        const char *sy =
            reinterpret_cast<const char *>(sqlite3_column_text(stmt, 2));
        const char *sr =
            reinterpret_cast<const char *>(sqlite3_column_text(stmt, 3));
        if (w) {
            rows.push_back(RawLexEntry{
                w,
                b,
                split_space_tokens(sy),
                sr ? sr : "",
            });
        }
    }
    sqlite3_reset(stmt);
    sqlite3_clear_bindings(stmt);
    return rows;
}

bool LexiconDB::query_exact_word(const std::string &py_key,
                                 const std::string &word,
                                 RawLexEntry &out_entry) const {
    auto mu = get_lexicon_mutex(this);
    std::lock_guard<std::recursive_mutex> lock(*mu);
    if (!stmt_exact_word_ || py_key.empty() || word.empty()) {
        return false;
    }
    sqlite3_reset(stmt_exact_word_);
    sqlite3_clear_bindings(stmt_exact_word_);
    if (sqlite3_bind_text(stmt_exact_word_, 1, py_key.data(),
                          static_cast<int>(py_key.size()),
                          SQLITE_TRANSIENT) != SQLITE_OK ||
        sqlite3_bind_text(stmt_exact_word_, 2, word.data(),
                          static_cast<int>(word.size()),
                          SQLITE_TRANSIENT) != SQLITE_OK) {
        sqlite3_reset(stmt_exact_word_);
        sqlite3_clear_bindings(stmt_exact_word_);
        return false;
    }
    bool found = false;
    if (sqlite3_step(stmt_exact_word_) == SQLITE_ROW) {
        const char *w =
            reinterpret_cast<const char *>(sqlite3_column_text(stmt_exact_word_, 0));
        double b = sqlite3_column_double(stmt_exact_word_, 1);
        const char *sy =
            reinterpret_cast<const char *>(sqlite3_column_text(stmt_exact_word_, 2));
        const char *sr =
            reinterpret_cast<const char *>(sqlite3_column_text(stmt_exact_word_, 3));
        if (w) {
            out_entry = RawLexEntry{
                w,
                b,
                split_space_tokens(sy),
                sr ? sr : "",
            };
            found = true;
        }
    }
    sqlite3_reset(stmt_exact_word_);
    sqlite3_clear_bindings(stmt_exact_word_);
    return found;
}

double LexiconDB::lookup_exact_boost(const std::string &cand,
                                     const std::string &py_clean) const {
    if (py_clean.empty()) {
        return 0.0;
    }
    auto mu = get_lexicon_mutex(this);
    std::lock_guard<std::recursive_mutex> lock(*mu);
    if (!stmt_exact_) {
        return 0.0;
    }
    auto hits = query_table(stmt_exact_, py_clean);
    for (const auto &h : hits) {
        if (h.word == cand) {
            return effective_exact_boost(h.word, h.boost, h.src, hits.size());
        }
    }
    return 0.0;
}

double LexiconDB::lookup_subspan_boost(
    const std::string &cand_in,
    const std::vector<std::string> &seg_tokens) const {
    std::string cand = strip_ws(cand_in);
    if (cand.empty() || !db_) {
        return 0.0;
    }
    std::vector<std::string> syls;
    if (!extract_full_syllables(seg_tokens, syls) || syls.size() < 3 ||
        syls.size() > 24) {
        return 0.0;
    }
    auto chars = split_utf8_chars(cand);
    const size_t n = syls.size();
    if (chars.size() != n) {
        return 0.0;
    }

    auto mu = get_lexicon_mutex(this);
    std::lock_guard<std::recursive_mutex> lock(*mu);
    if (!stmt_exact_word_ && !stmt_exact_) {
        return 0.0;
    }

    std::vector<double> dp(n + 1, 0.0);
    for (size_t j = 1; j <= n; ++j) {
        double best = dp[j - 1];
        const size_t max_len = std::min<size_t>(6, j);
        for (size_t len = 2; len <= max_len; ++len) {
            const size_t i = j - len;
            std::string py_slice;
            std::string word_slice;
            for (size_t k = i; k < j; ++k) {
                py_slice += syls[k];
                word_slice += chars[k];
            }

            double span_b = 0.0;
            RawLexEntry entry;
            if (query_exact_word(py_slice, word_slice, entry)) {
                if (entry.syls.empty() ||
                    syls_exact_match_slice(entry.syls, syls, i, len)) {
                    span_b = subspan_entry_boost(len, entry.boost, entry.src);
                }
            } else if (len >= 3 && stmt_fuzzy_) {
                std::string fkey = fuzzy_canonical_str(py_slice);
                auto fhits = query_table(stmt_fuzzy_, fkey);
                for (const auto &fh : fhits) {
                    if (fh.word == word_slice) {
                        int mm = count_fuzzy_syl_mismatches(fh.syls, syls, i, len,
                                                            true);
                        if (mm >= 0 && mm <= 2) {
                            span_b = 0.70 *
                                     subspan_entry_boost(len, fh.boost, fh.src);
                            break;
                        }
                    }
                }
            }

            if (span_b > 0.0) {
                double cand_sc = dp[i] + span_b;
                if (cand_sc > best) {
                    best = cand_sc;
                }
            }
        }
        dp[j] = best;
    }

    return std::min(12.0, dp[n]);
}

PhoneticMatch LexiconDB::match_pinyin_to_hanzi(const std::string &cand_in,
                                               const std::string &py_raw) const {
    std::string cand = strip_ws(cand_in);
    if (cand.empty()) {
        return {false, 0, 0.0};
    }
    ParsedPinyin pp = parse_py_input(py_raw);
    const std::string &py_clean = pp.py_clean;
    if (py_clean.empty()) {
        return {false, 0, 0.0};
    }

    auto mu = get_lexicon_mutex(this);
    std::lock_guard<std::recursive_mutex> lock(*mu);

    // Fast exact map shortcut
    if (stmt_exact_) {
        auto hits = query_table(stmt_exact_, py_clean);
        for (const auto &h : hits) {
            if (h.word == cand && check_syls_boundaries(h.syls, pp.boundaries)) {
                return {true, 0, 0.0};
            }
        }
    }

    auto cand_chars = split_utf8_chars(cand);
    const size_t n_c = cand_chars.size();
    const size_t n_p = py_clean.size();
    if (n_c == 0) {
        return {false, 0, 0.0};
    }
    for (const auto &ch : cand_chars) {
        uint32_t cp = utf8_first_cp(ch);
        if (!is_hanzi_cp(cp) && !is_extended_hanzi_cp(cp) &&
            !is_ascii_alnum_cp(cp) && char_pinyin_.find(ch) == char_pinyin_.end()) {
            return {false, 0, 0.0};
        }
    }

    auto run_dp = [&](bool allow_abbrev) -> int {
        const size_t stride = n_p + 1;
        // -2 = unvisited, -1 = impossible, >= 0 = min abbrevs
        std::vector<int> memo((n_c + 1) * stride, -2);

        auto dp = [&](auto &self, size_t ci, size_t pi) -> int {
            int &cell = memo[ci * stride + pi];
            if (cell != -2) {
                return cell;
            }
            if (ci == n_c) {
                return cell = (pi == n_p ? 0 : -1);
            }
            if (pi >= n_p) {
                return cell = -1;
            }
            const std::string &ch = cand_chars[ci];
            uint32_t cp = utf8_first_cp(ch);
            int best = -1;

            if (is_ascii_alnum_cp(cp)) {
                char lower_c = static_cast<char>(cp);
                if (lower_c >= 'A' && lower_c <= 'Z') {
                    lower_c = static_cast<char>(lower_c - 'A' + 'a');
                }
                if (py_clean[pi] == lower_c) {
                    int sub = self(self, ci + 1, pi + 1);
                    if (sub >= 0) {
                        best = sub;
                    }
                }
                return cell = best;
            }

            const auto &readings = get_char_readings(ch);
            for (const auto &syl : readings) {
                size_t L = syl.size();
                if (pi + L <= n_p && starts_with_at(py_clean, pi, syl)) {
                    if (boundary_inside(pp.boundaries, pi, pi + L)) {
                        continue;
                    }
                    int sub = self(self, ci + 1, pi + L);
                    if (sub >= 0 && (best < 0 || sub < best)) {
                        best = sub;
                    }
                }
            }

            if (allow_abbrev) {
                std::vector<std::string> tried;
                for (const auto &syl : readings) {
                    if (syl.empty()) continue;
                    std::string ab1 = syl.substr(0, 1);
                    std::vector<std::string> cands_abbr = {ab1};
                    if (syl.size() >= 2 &&
                        (syl.compare(0, 2, "zh") == 0 ||
                         syl.compare(0, 2, "ch") == 0 ||
                         syl.compare(0, 2, "sh") == 0)) {
                        cands_abbr.push_back(syl.substr(0, 2));
                    }
                    for (const auto &ab : cands_abbr) {
                        if (std::find(tried.begin(), tried.end(), ab) !=
                            tried.end()) {
                            continue;
                        }
                        tried.push_back(ab);
                        size_t L = ab.size();
                        if (pi + L <= n_p && starts_with_at(py_clean, pi, ab)) {
                            if (boundary_inside(pp.boundaries, pi, pi + L)) {
                                continue;
                            }
                            int sub = self(self, ci + 1, pi + L);
                            if (sub >= 0) {
                                int cand_ab = sub + 1;
                                if (best < 0 || cand_ab < best) {
                                    best = cand_ab;
                                }
                            }
                        }
                    }
                }
            }

            return cell = best;
        };

        return dp(dp, 0, 0);
    };

    int full_res = run_dp(false);
    if (full_res >= 0) {
        return {true, 0, 0.0};
    }

    auto segs = segment_pinyin(py_raw, syl_set_);
    bool has_single = std::any_of(segs.begin(), segs.end(), is_single_or_incomplete_py_tok);
    if (has_single || n_c == n_p) {
        int ab_res = run_dp(true);
        if (ab_res >= 0) {
            return {true, ab_res, 0.0};
        }
    }
    return {false, 0, 0.0};
}

} // namespace qwen_pinyin
