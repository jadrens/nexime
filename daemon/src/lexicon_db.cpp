#include "lexicon_db.hpp"
#include "pinyin_segment.hpp"

#include <algorithm>
#include <fstream>
#include <iostream>
#include <limits>
#include <memory>
#include <mutex>
#include <nlohmann/json.hpp>
#include <sstream>
#include <unordered_set>

namespace qwen_pinyin {

namespace {

std::shared_ptr<std::recursive_mutex> get_lexicon_mutex(const LexiconDB *self,
                                                        bool erase = false) {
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

bool is_extended_hanzi_cp(uint32_t cp) {
    return cp == 0x3007 ||
           (cp >= 0x3400 && cp <= 0x4DBF) ||
           (cp >= 0x4E00 && cp <= 0x9FFF) ||
           (cp >= 0xF900 && cp <= 0xFAFF) ||
           (cp >= 0x20000 && cp <= 0x2EE5F) ||
           (cp >= 0x2F800 && cp <= 0x2FA1F) ||
           (cp >= 0x30000 && cp <= 0x323AF);
}

bool is_single_or_incomplete_py_tok(const std::string &t) {
    return (t.size() == 6 && t.rfind("<py:", 0) == 0 && t.back() == '>') ||
           t == "<py:zh>" || t == "<py:ch>" || t == "<py:sh>";
}

std::vector<std::string> split_space_tokens(const char *txt) {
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

std::string strip_ws(const std::string &s) {
    std::string out;
    out.reserve(s.size());
    for (char c : s) {
        if (c != ' ' && c != '\t' && c != '\n' && c != '\r') {
            out.push_back(c);
        }
    }
    return out;
}

bool starts_with_at(const std::string &hay, size_t offset,
                    const std::string &needle) {
    if (offset > hay.size() || needle.size() > hay.size() - offset) {
        return false;
    }
    return hay.compare(offset, needle.size(), needle) == 0;
}

bool boundary_inside(const std::set<size_t> &boundaries, size_t lo,
                     size_t hi) {
    if (boundaries.empty()) {
        return false;
    }
    auto it = boundaries.upper_bound(lo);
    return it != boundaries.end() && *it < hi;
}

} // namespace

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

        sqlite3_exec(db_, "PRAGMA cache_size = -8192;", nullptr, nullptr, nullptr);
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

    std::cerr << "[LexiconDB] syllables=" << syl_set_.size()
              << " typo_keys=" << reverse_typo_by_true_.size()
              << " char_pinyin=" << char_pinyin_.size() << "\n";
    return true;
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

PhoneticMatch LexiconDB::match_pinyin_to_hanzi_typo(const std::string &cand_in,
                                                    const std::string &py_raw,
                                                    int max_typos) const {
    max_typos = std::max(0, std::min(max_typos, 8));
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

    struct StateVal {
        int8_t status = -1; // -1 = unvisited, 0 = impossible, 1 = ok
        int abbrevs = 0;
        double typo_cost = 0.0;
    };

    auto run_typo_dp = [&](bool allow_abbrev) -> StateVal {
        const size_t t_dim = static_cast<size_t>(max_typos + 1);
        const size_t p_stride = t_dim;
        const size_t c_stride = (n_p + 1) * p_stride;
        std::vector<StateVal> memo((n_c + 1) * c_stride);

        auto dp = [&](auto &self, size_t ci, size_t pi, int used) -> StateVal {
            StateVal &cell = memo[ci * c_stride + pi * p_stride + used];
            if (cell.status != -1) {
                return cell;
            }
            if (ci == n_c) {
                cell.status = (pi == n_p) ? 1 : 0;
                return cell;
            }
            if (pi >= n_p) {
                cell.status = 0;
                return cell;
            }

            StateVal best;
            best.status = 0;
            auto consider = [&](int abbr, double cost) {
                if (best.status != 1) {
                    best = {1, abbr, cost};
                    return;
                }
                double c_score = cost + 1.2 * abbr;
                double b_score = best.typo_cost + 1.2 * best.abbrevs;
                if (c_score < b_score) {
                    best = {1, abbr, cost};
                }
            };

            const std::string &ch = cand_chars[ci];
            uint32_t cp = utf8_first_cp(ch);
            if (is_ascii_alnum_cp(cp)) {
                char lower_c = static_cast<char>(cp);
                if (lower_c >= 'A' && lower_c <= 'Z') {
                    lower_c = static_cast<char>(lower_c - 'A' + 'a');
                }
                if (py_clean[pi] == lower_c) {
                    auto sub = self(self, ci + 1, pi + 1, used);
                    if (sub.status == 1) {
                        consider(sub.abbrevs, sub.typo_cost);
                    }
                }
                return cell = best;
            }

            const auto &readings = get_char_readings(ch);

            // 1. Exact full syllable matches
            for (const auto &syl : readings) {
                size_t L = syl.size();
                if (pi + L <= n_p && starts_with_at(py_clean, pi, syl)) {
                    if (boundary_inside(pp.boundaries, pi, pi + L)) continue;
                    auto sub = self(self, ci + 1, pi + L, used);
                    if (sub.status == 1) {
                        consider(sub.abbrevs, sub.typo_cost);
                    }
                }
            }

            // 2. Valid-syllable typo neighbors
            if (used < max_typos) {
                std::unordered_map<std::string, double> best_nb;
                for (const auto &syl : readings) {
                    auto it = reverse_typo_by_true_.find(syl);
                    if (it == reverse_typo_by_true_.end()) continue;
                    for (const auto &[nb_syl, pen] : it->second) {
                        auto prev_it = best_nb.find(nb_syl);
                        if (prev_it == best_nb.end() || pen < prev_it->second) {
                            best_nb[nb_syl] = pen;
                        }
                    }
                }
                for (const auto &[nb_syl, pen] : best_nb) {
                    size_t L = nb_syl.size();
                    if (pi + L <= n_p && starts_with_at(py_clean, pi, nb_syl)) {
                        if (boundary_inside(pp.boundaries, pi, pi + L)) continue;
                        auto sub = self(self, ci + 1, pi + L, used + 1);
                        if (sub.status == 1) {
                            consider(sub.abbrevs, sub.typo_cost + pen);
                        }
                    }
                }
            }

            // 3. Jianpin abbreviations
            if (allow_abbrev) {
                std::vector<std::string> tried;
                for (const auto &syl : readings) {
                    if (syl.empty()) continue;
                    std::vector<std::string> cands_abbr = {syl.substr(0, 1)};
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
                            auto sub = self(self, ci + 1, pi + L, used);
                            if (sub.status == 1) {
                                consider(sub.abbrevs + 1, sub.typo_cost);
                            }
                        }
                    }
                }
            }

            return cell = best;
        };

        return dp(dp, 0, 0, 0);
    };

    StateVal full_res = run_typo_dp(false);
    if (full_res.status == 1) {
        return {true, full_res.abbrevs, full_res.typo_cost};
    }

    auto segs = segment_pinyin(py_raw, syl_set_);
    bool has_single = std::any_of(segs.begin(), segs.end(), is_single_or_incomplete_py_tok);
    if (has_single || n_c == n_p) {
        StateVal ab_res = run_typo_dp(true);
        if (ab_res.status == 1) {
            return {true, ab_res.abbrevs, ab_res.typo_cost};
        }
    }
    return {false, 0, 0.0};
}

std::vector<RecallItem>
LexiconDB::recall(const std::string &py_raw,
                  const std::vector<std::string> &seg_tokens,
                  int max_cands) const {
    if (max_cands <= 0) {
        return {};
    }
    auto mu = get_lexicon_mutex(this);
    std::lock_guard<std::recursive_mutex> lock(*mu);
    if (!db_) {
        return {};
    }
    ParsedPinyin pp = parse_py_input(py_raw);
    const std::string &py_clean = pp.py_clean;
    if (py_clean.empty()) {
        return {};
    }

    bool has_single = false;
    for (const auto &t : seg_tokens) {
        if (is_single_or_incomplete_py_tok(t)) {
            has_single = true;
            break;
        }
    }

    std::unordered_map<std::string, RecallItem> recalls;
    auto add_item = [&](const std::string &word, double boost, double f_pen,
                        int n_abbr, const std::string &src) {
        double eff = boost - f_pen - 1.2 * n_abbr;
        auto it = recalls.find(word);
        if (it == recalls.end() ||
            eff > (it->second.boost - it->second.fuzzy_penalty -
                   1.2 * it->second.n_abbrevs)) {
            recalls[word] = RecallItem{word, boost, f_pen, n_abbr, src};
        }
    };

    auto exact_hits = query_table(stmt_exact_, py_clean);
    const size_t n_exact = exact_hits.size();
    for (const auto &h : exact_hits) {
        if (!pp.boundaries.empty() &&
            !check_syls_boundaries(h.syls, pp.boundaries)) {
            continue;
        }
        double eff_b = effective_exact_boost(h.word, h.boost, h.src, n_exact);
        add_item(h.word, eff_b, 0.0, 0, h.src);
    }

    bool all_alpha =
        std::all_of(py_clean.begin(), py_clean.end(),
                    [](char c) { return c >= 'a' && c <= 'z'; });
    if (py_clean.size() >= 2 && py_clean.size() <= 10 && all_alpha) {
        bool no_vowels = std::none_of(py_clean.begin(), py_clean.end(), [](char c) {
            return c == 'a' || c == 'e' || c == 'i' || c == 'o' || c == 'u';
        });
        if (has_single || no_vowels || n_exact < 3) {
            for (const auto &h : query_table(stmt_jianpin_, py_clean)) {
                if (jianpin_of_syls(h.word, h.syls) == py_clean) {
                    auto chars = split_utf8_chars(h.word);
                    add_item(h.word, h.boost, 0.0, static_cast<int>(chars.size()),
                             h.src);
                }
            }
        }
    }

    struct FuzzyQuery {
        std::string q;
        double pen;
        bool check_fuzzy_map;
    };
    std::vector<FuzzyQuery> fqs;
    fqs.push_back({py_clean, 2.5, true});
    std::string f_canon = fuzzy_canonical_str(py_clean);
    if (f_canon != py_clean) {
        fqs.push_back({f_canon, 2.5, true});
    }
    auto ends_an_en_in = [](const std::string &s) {
        if (s.size() < 2) return false;
        std::string tail = s.substr(s.size() - 2);
        return tail == "an" || tail == "en" || tail == "in";
    };
    if (py_clean.size() >= 4 && ends_an_en_in(py_clean)) {
        fqs.push_back({py_clean + "g", 2.4, false});
    }
    if (py_clean.size() >= 5) {
        std::string p_trim = py_clean.substr(0, py_clean.size() - 1);
        fqs.push_back({p_trim, 2.6, true});
        if (ends_an_en_in(p_trim)) {
            fqs.push_back({p_trim + "g", 2.6, false});
        }
    }
    if (n_exact == 0 && py_clean.size() >= 6) {
        size_t offset = 0;
        for (const auto &tok : seg_tokens) {
            if (tok.size() == 6 && tok.rfind("<py:", 0) == 0 && tok.back() == '>') {
                if (offset > 0 && offset < py_clean.size()) {
                    fqs.push_back(
                        {py_clean.substr(0, offset) + py_clean.substr(offset + 1),
                         2.8, true});
                }
                offset += 1;
            } else if (tok.rfind("<py:", 0) == 0 && tok.back() == '>') {
                offset += tok.size() - 5;
            } else {
                offset += tok.size();
            }
        }
    }

    std::unordered_set<std::string> seen_fq;
    for (const auto &fq : fqs) {
        if (fq.q.empty() || !seen_fq.insert(fq.q).second) {
            continue;
        }
        for (const auto &h : query_table(stmt_exact_, fq.q)) {
            if (!recalls.count(h.word)) {
                add_item(h.word, h.boost, fq.pen, 0, h.src);
            }
        }
        if (fq.check_fuzzy_map) {
            for (const auto &h : query_table(stmt_fuzzy_, fq.q)) {
                if (!recalls.count(h.word)) {
                    add_item(h.word, h.boost, fq.pen, 0, h.src);
                }
            }
        }
    }

    std::vector<RecallItem> ranked;
    ranked.reserve(recalls.size());
    for (auto &[_, it] : recalls) {
        ranked.push_back(std::move(it));
    }
    std::sort(ranked.begin(), ranked.end(), [](const RecallItem &a,
                                               const RecallItem &b) {
        double sa = a.boost - a.fuzzy_penalty - 1.2 * a.n_abbrevs;
        double sb = b.boost - b.fuzzy_penalty - 1.2 * b.n_abbrevs;
        return sa > sb;
    });
    if (static_cast<int>(ranked.size()) > max_cands) {
        ranked.resize(static_cast<size_t>(max_cands));
    }
    return ranked;
}

} // namespace qwen_pinyin
