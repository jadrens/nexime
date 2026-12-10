#include "engine/lexicon_phase0.hpp"
#include "engine/lexicon_phase0_internal.hpp"

#include <algorithm>
#include <cmath>
#include <fstream>
#include <nlohmann/json.hpp>

#include "common/utf8_win.hpp"

namespace nexime::engine {

namespace {

using namespace lexicon_detail;

std::vector<std::string> split_csv_codes(std::string_view csv) {
    std::vector<std::string> out;
    if (csv.empty()) return out;
    size_t pos = 0;
    while (pos <= csv.size()) {
        size_t comma = csv.find(',', pos);
        if (comma == std::string_view::npos) comma = csv.size();
        std::string item = to_lower_ascii(trim_ascii(csv.substr(pos, comma - pos)));
        if (!item.empty() && std::find(out.begin(), out.end(), item) == out.end()) {
            out.push_back(std::move(item));
        }
        if (comma == csv.size()) break;
        pos = comma + 1;
    }
    return out;
}

void merge_into_unique(
    std::vector<std::string> &target,
    const std::vector<std::string> &incoming,
    bool prefer_front) {
    if (incoming.empty()) return;
    if (prefer_front) {
        std::vector<std::string> merged = incoming;
        for (const auto &c : target) {
            if (std::find(merged.begin(), merged.end(), c) == merged.end()) {
                merged.push_back(c);
            }
        }
        target = std::move(merged);
    } else {
        for (const auto &c : incoming) {
            if (std::find(target.begin(), target.end(), c) == target.end()) {
                target.push_back(c);
            }
        }
    }
}

} // namespace

LexiconPhase0::~LexiconPhase0() {
    close();
}

void LexiconPhase0::close() {
    std::lock_guard<std::mutex> lock(db_mu_);
    auto finalize_stmt = [](sqlite3_stmt *&s) {
        if (s) {
            sqlite3_finalize(s);
            s = nullptr;
        }
    };
    finalize_stmt(stmt_base_exact_);
    finalize_stmt(stmt_base_prefix_);
    finalize_stmt(stmt_ext_exact_);
    finalize_stmt(stmt_ext_jianpin_);
    finalize_stmt(stmt_ext_fuzzy_);
    finalize_stmt(stmt_ext_prefix_);

    if (base_db_) {
        sqlite3_close(base_db_);
        base_db_ = nullptr;
    }
    if (ext_db_) {
        sqlite3_close(ext_db_);
        ext_db_ = nullptr;
    }
}

bool LexiconPhase0::init(const LexiconPaths &paths) {
    close();

    // Load typo_graph syllables first so valid_syllables() is populated
    if (!paths.typo_graph_json.empty()) {
        load_typo_syllables(paths.typo_graph_json);
    }
    if (!paths.single_chars_json.empty()) {
        load_single_chars(paths.single_chars_json);
    }
    if (!paths.custom_phrases_json.empty()) {
        load_custom_phrases(paths.custom_phrases_json);
    }

    std::error_code ec;
    // Open rime_base_words.sqlite (read-only)
    if (!paths.rime_base_db.empty() && std::filesystem::exists(paths.rime_base_db, ec)) {
        std::string utf8_path = util::path_to_utf8(paths.rime_base_db);
        sqlite3 *db = nullptr;
        if (sqlite3_open_v2(
                utf8_path.c_str(),
                &db,
                SQLITE_OPEN_READONLY | SQLITE_OPEN_NOMUTEX,
                nullptr) == SQLITE_OK &&
            db) {
            sqlite3_exec(db, "PRAGMA mmap_size = 67108864;", nullptr, nullptr, nullptr);
            sqlite3_exec(db, "PRAGMA cache_size = -4096;", nullptr, nullptr, nullptr);

            sqlite3_stmt *s_exact = nullptr;
            sqlite3_stmt *s_prefix = nullptr;
            int rc1 = sqlite3_prepare_v2(
                db,
                "SELECT word, weight, syls FROM base_words WHERE py = ? LIMIT 24",
                -1,
                &s_exact,
                nullptr);
            int rc2 = sqlite3_prepare_v2(
                db,
                "SELECT word, weight, syls FROM ("
                "SELECT word, weight, syls FROM base_words WHERE py >= ? AND py < ? LIMIT 96"
                ") ORDER BY weight DESC LIMIT 18",
                -1,
                &s_prefix,
                nullptr);
            if (rc1 == SQLITE_OK && s_exact) {
                base_db_ = db;
                stmt_base_exact_ = s_exact;
                stmt_base_prefix_ = (rc2 == SQLITE_OK) ? s_prefix : nullptr;
                if (rc2 != SQLITE_OK && s_prefix) sqlite3_finalize(s_prefix);
                // Warm B-tree root pages
                (void)run_base_exact(db_mu_, stmt_base_exact_, "yijing");
            } else {
                if (s_exact) sqlite3_finalize(s_exact);
                if (s_prefix) sqlite3_finalize(s_prefix);
                sqlite3_close(db);
            }
        } else if (db) {
            sqlite3_close(db);
        }
    }

    // Open pinyin_lexicon.sqlite (optional, read-only)
    if (!paths.pinyin_lexicon_db.empty() && std::filesystem::exists(paths.pinyin_lexicon_db, ec)) {
        std::string utf8_path = util::path_to_utf8(paths.pinyin_lexicon_db);
        sqlite3 *db = nullptr;
        if (sqlite3_open_v2(
                utf8_path.c_str(),
                &db,
                SQLITE_OPEN_READONLY | SQLITE_OPEN_NOMUTEX,
                nullptr) == SQLITE_OK &&
            db) {
            sqlite3_exec(db, "PRAGMA mmap_size = 268435456;", nullptr, nullptr, nullptr);
            sqlite3_exec(db, "PRAGMA cache_size = -16384;", nullptr, nullptr, nullptr);
            sqlite3_exec(db, "PRAGMA temp_store = MEMORY;", nullptr, nullptr, nullptr);

            sqlite3_stmt *s_exact = nullptr;
            sqlite3_stmt *s_jp = nullptr;
            sqlite3_stmt *s_fz = nullptr;
            sqlite3_stmt *s_pf = nullptr;

            int rc1 = sqlite3_prepare_v2(
                db,
                "SELECT word, boost, syls, src FROM exact_entries WHERE py = ? LIMIT 128",
                -1,
                &s_exact,
                nullptr);
            int rc2 = sqlite3_prepare_v2(
                db,
                "SELECT word, boost, syls, src FROM jianpin_entries WHERE jp = ? "
                "ORDER BY boost DESC LIMIT 20",
                -1,
                &s_jp,
                nullptr);
            int rc3 = sqlite3_prepare_v2(
                db,
                "SELECT word, boost, syls, src FROM fuzzy_entries WHERE fkey = ? "
                "ORDER BY boost DESC LIMIT 20",
                -1,
                &s_fz,
                nullptr);
            int rc4 = sqlite3_prepare_v2(
                db,
                "SELECT word, boost, syls, src FROM ("
                "SELECT word, boost, syls, src FROM exact_entries WHERE py >= ? AND py < ? LIMIT 96"
                ") ORDER BY boost DESC LIMIT 18",
                -1,
                &s_pf,
                nullptr);

            if (rc1 == SQLITE_OK && s_exact) {
                ext_db_ = db;
                stmt_ext_exact_ = s_exact;
                stmt_ext_jianpin_ = (rc2 == SQLITE_OK) ? s_jp : nullptr;
                stmt_ext_fuzzy_ = (rc3 == SQLITE_OK) ? s_fz : nullptr;
                stmt_ext_prefix_ = (rc4 == SQLITE_OK) ? s_pf : nullptr;
                if (rc2 != SQLITE_OK && s_jp) sqlite3_finalize(s_jp);
                if (rc3 != SQLITE_OK && s_fz) sqlite3_finalize(s_fz);
                if (rc4 != SQLITE_OK && s_pf) sqlite3_finalize(s_pf);

                // Warm B-tree root pages
                (void)run_ext_single(db_mu_, stmt_ext_exact_, "nihao");
                (void)run_ext_single(db_mu_, stmt_ext_jianpin_, "nh");
                (void)run_ext_single(db_mu_, stmt_ext_fuzzy_, "nihao");
            } else {
                if (s_exact) sqlite3_finalize(s_exact);
                if (s_jp) sqlite3_finalize(s_jp);
                if (s_fz) sqlite3_finalize(s_fz);
                if (s_pf) sqlite3_finalize(s_pf);
                sqlite3_close(db);
            }
        } else if (db) {
            sqlite3_close(db);
        }
    }

    return base_db_ != nullptr || ext_db_ != nullptr || !single_chars_by_py_.empty();
}

void LexiconPhase0::load_single_chars(const std::filesystem::path &path) {
    single_chars_by_py_.clear();
    initial_top_chars_.clear();
    char_meta_.clear();
    py_char_weight_.clear();

    std::error_code ec;
    if (!std::filesystem::exists(path, ec)) return;
    std::ifstream ifs(path);
    if (!ifs.is_open()) return;

    nlohmann::json j = nlohmann::json::parse(ifs, nullptr, false);
    if (j.is_discarded() || !j.is_object()) return;

    static const std::vector<std::string> kInitials = {
        "b", "p", "m", "f", "d", "t", "n", "l",
        "g", "k", "h", "j", "q", "x",
        "r", "z", "c", "s", "y", "w",
        "zh", "ch", "sh", "a", "e", "o",
    };
    std::unordered_map<std::string, std::unordered_map<std::string, double>> init_maps;
    for (const auto &init : kInitials) {
        init_maps[init] = {};
    }

    for (auto it = j.begin(); it != j.end(); ++it) {
        if (!it.value().is_array()) continue;
        const std::string py = it.key();

        std::string init_key;
        if (starts_with(py, "zh") || starts_with(py, "ch") || starts_with(py, "sh")) {
            init_key = py.substr(0, 2);
        } else if (!py.empty()) {
            init_key = py.substr(0, 1);
        }
        auto init_it = init_maps.find(init_key);

        auto &vec = single_chars_by_py_[py];
        vec.reserve(it.value().size());

        for (const auto &row : it.value()) {
            if (!row.is_array() || row.size() < 2 || !row[0].is_string()) continue;
            SingleCharEntry entry;
            entry.ch = row[0].get<std::string>();
            entry.weight = row[1].is_number() ? row[1].get<double>() : 1.0;

            if (row.size() >= 6) {
                if (row[2].is_string()) entry.wb_codes = split_csv_codes(row[2].get<std::string>());
                if (row[3].is_string()) entry.moqi_codes = split_csv_codes(row[3].get<std::string>());
                if (row[4].is_string()) entry.flypy_codes = split_csv_codes(row[4].get<std::string>());
                if (row[5].is_string()) entry.zrm_codes = split_csv_codes(row[5].get<std::string>());
            } else {
                // Legacy 4-tuple [ch, weight, auxCsv, wbHint]
                std::vector<std::string> all_codes;
                std::vector<std::string> wb_hint;
                if (row.size() >= 3 && row[2].is_string()) {
                    all_codes = split_csv_codes(row[2].get<std::string>());
                }
                if (row.size() >= 4 && row[3].is_string()) {
                    wb_hint = split_csv_codes(row[3].get<std::string>());
                }
                entry.wb_codes = !wb_hint.empty() ? wb_hint : all_codes;
                entry.moqi_codes = all_codes;
                entry.flypy_codes = all_codes;
                entry.zrm_codes = all_codes;
            }

            std::string py_char_key = py + ":" + entry.ch;
            auto pw_it = py_char_weight_.find(py_char_key);
            if (pw_it == py_char_weight_.end() || entry.weight > pw_it->second) {
                py_char_weight_[py_char_key] = entry.weight;
            }

            if (init_it != init_maps.end()) {
                auto &ch_map = init_it->second;
                auto cw_it = ch_map.find(entry.ch);
                if (cw_it == ch_map.end() || entry.weight > cw_it->second) {
                    ch_map[entry.ch] = entry.weight;
                }
            }

            auto meta_it = char_meta_.find(entry.ch);
            if (meta_it == char_meta_.end()) {
                char_meta_.emplace(entry.ch, entry);
            } else {
                bool prefer_front = entry.weight > meta_it->second.weight;
                if (prefer_front) {
                    meta_it->second.weight = entry.weight;
                }
                merge_into_unique(meta_it->second.wb_codes, entry.wb_codes, prefer_front);
                merge_into_unique(meta_it->second.moqi_codes, entry.moqi_codes, prefer_front);
                merge_into_unique(meta_it->second.flypy_codes, entry.flypy_codes, prefer_front);
                merge_into_unique(meta_it->second.zrm_codes, entry.zrm_codes, prefer_front);
            }

            vec.push_back(std::move(entry));
        }
    }

    for (auto &[init, ch_map] : init_maps) {
        std::vector<SingleCharEntry> sorted;
        sorted.reserve(ch_map.size());
        for (const auto &[ch, w] : ch_map) {
            SingleCharEntry e;
            e.ch = ch;
            e.weight = w;
            sorted.push_back(std::move(e));
        }
        std::sort(sorted.begin(), sorted.end(), [](const SingleCharEntry &a, const SingleCharEntry &b) {
            return a.weight > b.weight;
        });
        if (sorted.size() > 120) sorted.resize(120);
        initial_top_chars_.emplace(init, std::move(sorted));
    }
}

void LexiconPhase0::load_custom_phrases(const std::filesystem::path &path) {
    custom_phrases_.clear();
    std::error_code ec;
    if (!std::filesystem::exists(path, ec)) return;
    std::ifstream ifs(path);
    if (!ifs.is_open()) return;

    nlohmann::json j = nlohmann::json::parse(ifs, nullptr, false);
    if (j.is_discarded() || !j.is_object()) return;

    for (auto it = j.begin(); it != j.end(); ++it) {
        if (!it.value().is_array()) continue;
        std::vector<std::string> phrases;
        phrases.reserve(it.value().size());
        for (const auto &v : it.value()) {
            if (v.is_string()) {
                std::string s = v.get<std::string>();
                if (!s.empty()) phrases.push_back(std::move(s));
            }
        }
        if (!phrases.empty()) {
            custom_phrases_.emplace(to_lower_ascii(it.key()), std::move(phrases));
        }
    }
}

void LexiconPhase0::load_typo_syllables(const std::filesystem::path &path) {
    std::error_code ec;
    if (!std::filesystem::exists(path, ec)) return;
    std::ifstream ifs(path);
    if (!ifs.is_open()) return;

    nlohmann::json j = nlohmann::json::parse(ifs, nullptr, false);
    if (j.is_discarded() || !j.is_object()) return;
    auto it = j.find("syllables");
    if (it == j.end() || !it->is_array()) return;

    std::vector<std::string> extra;
    extra.reserve(it->size());
    for (const auto &v : *it) {
        if (v.is_string()) {
            std::string s = v.get<std::string>();
            if (!s.empty() && s != "lue" && s != "nue") {
                extra.push_back(std::move(s));
            }
        }
    }
    if (!extra.empty()) {
        extend_valid_syllables(extra);
    }
}

const std::vector<std::string> &LexiconPhase0::get_char_aux_codes(
    const std::string &ch,
    std::string_view schema_id) const {
    static const std::vector<std::string> kEmpty;
    auto it = char_meta_.find(ch);
    if (it == char_meta_.end()) return kEmpty;
    const auto &b = it->second;

    if (schema_id == "microsoft") {
        return !b.wb_codes.empty() ? b.wb_codes : b.moqi_codes;
    }
    if (schema_id == "xiaohe") {
        if (!b.flypy_codes.empty()) return b.flypy_codes;
        if (!b.moqi_codes.empty()) return b.moqi_codes;
        return b.wb_codes;
    }
    if (schema_id == "ziranma") {
        if (!b.zrm_codes.empty()) return b.zrm_codes;
        if (!b.moqi_codes.empty()) return b.moqi_codes;
        return b.wb_codes;
    }
    // moqi, sogou, quanpin, default
    return !b.moqi_codes.empty() ? b.moqi_codes : b.wb_codes;
}

std::string LexiconPhase0::primary_aux_hint(const std::string &ch, std::string_view schema_id) const {
    const auto &codes = get_char_aux_codes(ch, schema_id);
    return codes.empty() ? std::string{} : codes[0];
}

bool LexiconPhase0::matches_single_char_aux(
    const std::string &ch,
    std::string_view aux,
    std::string_view schema_id) const {
    if (aux.empty()) return true;
    const auto &codes = get_char_aux_codes(ch, schema_id);
    for (const auto &c : codes) {
        if (starts_with(c, aux)) return true;
    }
    return false;
}

double LexiconPhase0::score_multi_char_aux(
    const std::string &word,
    std::string_view aux,
    std::string_view schema_id) const {
    if (aux.empty()) return 0.0;
    auto chars = util::utf8_split_chars(word);
    const size_t m = chars.size();
    if (m == 0) return 0.0;
    if (m == 1) {
        return matches_single_char_aux(chars[0], aux, schema_id) ? 120.0 : 0.0;
    }

    std::vector<const std::vector<std::string> *> codes_per_pos;
    codes_per_pos.reserve(m);
    for (const auto &ch : chars) {
        codes_per_pos.push_back(&get_char_aux_codes(ch, schema_id));
    }

    auto any_starts_with = [](const std::vector<std::string> &codes, std::string_view pref) {
        for (const auto &c : codes) {
            if (starts_with(c, pref)) return true;
        }
        return false;
    };

    // 1. Multi-character ordered subsequence across character aux prefixes
    if (aux.size() >= 2) {
        size_t ptr = 0;
        for (size_t p = 0; p < m && ptr < aux.size(); ++p) {
            std::string_view letter = aux.substr(ptr, 1);
            if (any_starts_with(*codes_per_pos[p], letter)) {
                ++ptr;
            }
        }
        if (ptr == aux.size()) {
            return 120.6;
        }
    }

    // 2. Last-character aux prefix match
    if (any_starts_with(*codes_per_pos[m - 1], aux)) {
        return 120.4;
    }

    // 3. Variant-position single-character aux prefix match (1st char or interior char)
    for (size_t p = 0; p + 1 < m; ++p) {
        if (any_starts_with(*codes_per_pos[p], aux)) {
            return (p == 0) ? 120.2 : 120.0;
        }
    }

    return 0.0;
}

double LexiconPhase0::calibrated_ext_quality(
    const std::string &word,
    double boost,
    const std::string &syls_str,
    const std::string &src) const {
    auto chars = util::utf8_split_chars(word);
    const size_t n = std::max<size_t>(1, chars.size());
    auto syls = split_by_char(syls_str, ' ');

    double sum_capped_log = 0.0;
    double min_log = 10.0;
    for (size_t i = 0; i < chars.size(); ++i) {
        const std::string &ch = chars[i];
        double w = 0.5;
        bool found = false;
        if (i < syls.size() && !syls[i].empty()) {
            auto it = py_char_weight_.find(syls[i] + ":" + ch);
            if (it != py_char_weight_.end()) {
                w = it->second;
                found = true;
            }
        }
        if (!found) {
            auto mit = char_meta_.find(ch);
            if (mit != char_meta_.end()) {
                w = mit->second.weight;
            }
        }
        double lw = std::log10(std::max(0.5, w));
        sum_capped_log += std::min(4.05, lw);
        if (lw < min_log) min_log = lw;
    }
    if (chars.empty()) {
        min_log = std::log10(0.5);
    }
    double avg_log = sum_capped_log / static_cast<double>(n);

    double src_quality = 1.40;
    if (src == "rime_ice") {
        double t = std::max(0.0, (boost - 0.85) / 0.75);
        double top_word_bonus = (boost >= 1.54) ? 0.28 : (boost >= 1.48 ? 0.10 : 0.0);
        src_quality = 1.20 + t * 1.65 + top_word_bonus;
    } else if (src == "zhwiki") {
        double t = std::max(0.0, (boost - 1.50) / 0.50);
        src_quality = (boost >= 1.99) ? (2.45 + (t - 0.98) * 4.0) : (0.72 + t * 1.05);
    } else if (src == "thuocl") {
        double t = std::max(0.0, (boost - 2.00) / 0.25);
        src_quality = 0.82 + t * 1.55;
    } else if (src == "moegirl") {
        if (boost >= 2.70) {
            src_quality = 2.32 + (boost - 2.70) * 15.0;
        } else {
            double t = std::max(0.0, (boost - 2.25) / 0.45);
            src_quality = 0.78 + t * 0.92;
        }
    }

    double char_bonus = avg_log * 0.30 + std::min(3.55, min_log) * 0.24;
    double len_entity_bonus = (n >= 3) ? static_cast<double>(n - 2) * 0.55 : 0.0;
    return src_quality + char_bonus + len_entity_bonus;
}

} // namespace nexime::engine
