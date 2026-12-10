#include <optional>

#include "engine/user_dict.hpp"

#include <algorithm>
#include <chrono>
#include <cctype>
#include <string>
#include <string_view>
#include <system_error>
#include <unordered_set>

#include "sqlite3.h"

#include "common/utf8_win.hpp"
#include "engine/schemas.hpp"

namespace nexime::engine {

namespace {

std::string trim_whitespace(std::string_view s) {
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

bool is_all_lowercase_alpha(std::string_view s) {
    if (s.empty()) return false;
    for (char c : s) {
        if (c < 'a' || c > 'z') return false;
    }
    return true;
}

std::string normalize_py_key(std::string_view raw) {
    std::string out;
    out.reserve(raw.size());
    for (char c : raw) {
        if (c == '\'') continue;
        if (c >= 'A' && c <= 'Z') {
            out.push_back(static_cast<char>(c + 32));
        } else {
            out.push_back(c);
        }
    }
    return out;
}

bool contains_hanzi(std::string_view s) {
    size_t pos = 0;
    while (pos < s.size()) {
        uint32_t cp = util::utf8_decode_one(s, pos);
        if (cp == 0x3007 ||
            (cp >= 0x3400 && cp <= 0x9FFF) ||
            (cp >= 0xF900 && cp <= 0xFAFF) ||
            (cp >= 0x20000 && cp <= 0x323AF)) {
            return true;
        }
    }
    return false;
}

bool exec_sql(sqlite3 *db, const char *sql) {
    char *errmsg = nullptr;
    int rc = sqlite3_exec(db, sql, nullptr, nullptr, &errmsg);
    if (errmsg) {
        sqlite3_free(errmsg);
    }
    return rc == SQLITE_OK;
}

void upsert_word(sqlite3 *db, const std::string &py_key, const std::string &word, int64_t now_ms) {
    static constexpr const char *kSql =
        "INSERT INTO user_words (py_key, word, freq, updated_at) "
        "VALUES (?1, ?2, 1, ?3) "
        "ON CONFLICT(py_key, word) DO UPDATE SET "
        "  freq = user_words.freq + 1, "
        "  updated_at = excluded.updated_at";

    sqlite3_stmt *stmt = nullptr;
    if (sqlite3_prepare_v2(db, kSql, -1, &stmt, nullptr) != SQLITE_OK || !stmt) {
        return;
    }
    sqlite3_bind_text(stmt, 1, py_key.data(), static_cast<int>(py_key.size()), SQLITE_TRANSIENT);
    sqlite3_bind_text(stmt, 2, word.data(), static_cast<int>(word.size()), SQLITE_TRANSIENT);
    sqlite3_bind_int64(stmt, 3, now_ms);
    sqlite3_step(stmt);
    sqlite3_finalize(stmt);
}

} // namespace

UserDict::~UserDict() {
    close();
}

bool UserDict::open(const std::filesystem::path &db_path) {
    std::lock_guard<std::mutex> lock(mu_);
    if (db_) {
        sqlite3_close_v2(db_);
        db_ = nullptr;
    }

    const std::string utf8_path = util::path_to_utf8(db_path);
    if (utf8_path.empty()) {
        return false;
    }

    if (utf8_path != ":memory:") {
        std::error_code ec;
        const auto parent = db_path.parent_path();
        if (!parent.empty()) {
            std::filesystem::create_directories(parent, ec);
            if (ec) {
                return false;
            }
        }
    }

    int rc = sqlite3_open_v2(
        utf8_path.c_str(),
        &db_,
        SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_FULLMUTEX,
        nullptr);
    if (rc != SQLITE_OK || !db_) {
        if (db_) {
            sqlite3_close_v2(db_);
            db_ = nullptr;
        }
        return false;
    }

    exec_sql(db_, "PRAGMA busy_timeout = 3000;");
    exec_sql(db_, "PRAGMA journal_mode = WAL;");
    exec_sql(db_, "PRAGMA synchronous = NORMAL;");

    static constexpr const char *kSchemaSql =
        "CREATE TABLE IF NOT EXISTS user_words ("
        "  py_key TEXT NOT NULL,"
        "  word TEXT NOT NULL,"
        "  freq INTEGER NOT NULL DEFAULT 1,"
        "  updated_at INTEGER NOT NULL,"
        "  PRIMARY KEY (py_key, word)"
        ") WITHOUT ROWID;"
        "CREATE INDEX IF NOT EXISTS idx_user_words_lookup"
        "  ON user_words (py_key, freq DESC, updated_at DESC);";

    if (!exec_sql(db_, kSchemaSql)) {
        sqlite3_close_v2(db_);
        db_ = nullptr;
        return false;
    }

    return true;
}

void UserDict::close() {
    std::lock_guard<std::mutex> lock(mu_);
    if (db_) {
        sqlite3_close_v2(db_);
        db_ = nullptr;
    }
}

bool UserDict::is_open() const {
    std::lock_guard<std::mutex> lock(mu_);
    return db_ != nullptr;
}

std::vector<proto::CandidateItem> UserDict::lookup(
    const std::string &clean_pinyin,
    bool is_shuangpin,
    size_t syllable_count,
    const std::optional<std::string> &aux_filter) const {
    std::lock_guard<std::mutex> lock(mu_);
    if (!db_) return {};

    if (aux_filter.has_value() && !trim_whitespace(*aux_filter).empty()) {
        return {};
    }

    const std::string py_key = normalize_py_key(clean_pinyin);
    if (!is_all_lowercase_alpha(py_key)) {
        return {};
    }

    std::vector<proto::CandidateItem> out;
    std::unordered_set<std::string> seen;

    // Exact match query
    {
        static constexpr const char *kExactSql =
            "SELECT py_key, word, freq, updated_at FROM user_words "
            "WHERE py_key = ?1 ORDER BY freq DESC, updated_at DESC LIMIT 8";

        sqlite3_stmt *stmt = nullptr;
        if (sqlite3_prepare_v2(db_, kExactSql, -1, &stmt, nullptr) == SQLITE_OK && stmt) {
            sqlite3_bind_text(stmt, 1, py_key.data(), static_cast<int>(py_key.size()), SQLITE_TRANSIENT);
            int idx = 0;
            while (sqlite3_step(stmt) == SQLITE_ROW) {
                const unsigned char *word_ptr = sqlite3_column_text(stmt, 1);
                const int word_bytes = sqlite3_column_bytes(stmt, 1);
                std::string word = word_ptr
                                       ? std::string(reinterpret_cast<const char *>(word_ptr),
                                                     static_cast<size_t>(word_bytes))
                                       : std::string();
                const int freq = sqlite3_column_int(stmt, 2);
                const size_t char_len = util::utf8_codepoint_count(word);

                const int row_i = idx++;
                if (is_shuangpin && syllable_count >= 1 && char_len != syllable_count) {
                    continue;
                }

                seen.insert(word);

                const bool is_single_syl_jianpin_collision =
                    !is_shuangpin &&
                    syllable_count == 1 &&
                    valid_syllables().count(py_key) > 0 &&
                    char_len > 1;

                const double score = is_single_syl_jianpin_collision
                                         ? (168.0 + std::min(18, (freq - 1) * 4) - static_cast<double>(row_i))
                                         : (193.0 + std::min(42, (freq - 1) * 6) - static_cast<double>(row_i));

                proto::CandidateItem item;
                item.id = "ud_" + std::to_string(row_i) + "_" + word;
                item.text = std::move(word);
                item.comment = "";
                item.badge = "";
                item.source = "user_dict";
                item.score = score;
                item.consumed_syllables = syllable_count > 0 ? static_cast<int>(syllable_count) : 0;
                out.push_back(std::move(item));
            }
            sqlite3_finalize(stmt);
        }
    }

    // Prefix completion query (for longer keys when exact results < 3)
    if (py_key.size() >= 4 && out.size() < 3) {
        std::string next_bound = py_key;
        next_bound.back() = static_cast<char>(next_bound.back() + 1);

        static constexpr const char *kPrefixSql =
            "SELECT py_key, word, freq, updated_at FROM user_words "
            "WHERE py_key > ?1 AND py_key < ?2 ORDER BY freq DESC, updated_at DESC LIMIT 4";

        sqlite3_stmt *stmt = nullptr;
        if (sqlite3_prepare_v2(db_, kPrefixSql, -1, &stmt, nullptr) == SQLITE_OK && stmt) {
            sqlite3_bind_text(stmt, 1, py_key.data(), static_cast<int>(py_key.size()), SQLITE_TRANSIENT);
            sqlite3_bind_text(stmt, 2, next_bound.data(), static_cast<int>(next_bound.size()), SQLITE_TRANSIENT);
            int idx = 0;
            while (sqlite3_step(stmt) == SQLITE_ROW) {
                const unsigned char *word_ptr = sqlite3_column_text(stmt, 1);
                const int word_bytes = sqlite3_column_bytes(stmt, 1);
                std::string word = word_ptr
                                       ? std::string(reinterpret_cast<const char *>(word_ptr),
                                                     static_cast<size_t>(word_bytes))
                                       : std::string();
                const int freq = sqlite3_column_int(stmt, 2);

                const int row_i = idx++;
                if (seen.count(word) > 0) {
                    continue;
                }
                seen.insert(word);

                proto::CandidateItem item;
                item.id = "udp_" + std::to_string(row_i) + "_" + word;
                item.text = std::move(word);
                item.comment = "";
                item.badge = "";
                item.source = "user_dict_prefix";
                item.score = 125.0 + std::min(20, freq * 2) - static_cast<double>(row_i);
                item.consumed_syllables = syllable_count > 0 ? static_cast<int>(syllable_count) : 0;
                out.push_back(std::move(item));
            }
            sqlite3_finalize(stmt);
        }
    }

    return out;
}

void UserDict::record_commit(const std::vector<std::string> &syllables, const std::string &word) {
    std::lock_guard<std::mutex> lock(mu_);
    if (!db_) return;

    const std::string trimmed = trim_whitespace(word);
    if (trimmed.empty() || !contains_hanzi(trimmed)) {
        return;
    }

    std::string raw_concat;
    std::vector<std::string> valid_syls;
    valid_syls.reserve(syllables.size());
    for (const auto &s : syllables) {
        if (!s.empty()) {
            raw_concat += s;
            valid_syls.push_back(s);
        }
    }

    const std::string clean_pinyin = normalize_py_key(raw_concat);
    if (!is_all_lowercase_alpha(clean_pinyin)) {
        return;
    }

    const int64_t now_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
                               std::chrono::system_clock::now().time_since_epoch())
                               .count();

    upsert_word(db_, clean_pinyin, trimmed, now_ms);

    // Also record jianpin abbreviation for multi-syllable words (2..10 syllables)
    if (valid_syls.size() >= 2 && valid_syls.size() <= 10) {
        std::string jp;
        jp.reserve(valid_syls.size());
        for (const auto &s : valid_syls) {
            char c = s.front();
            if (c >= 'A' && c <= 'Z') c = static_cast<char>(c + 32);
            jp.push_back(c);
        }
        if (jp.size() >= 2 && jp != clean_pinyin && is_all_lowercase_alpha(jp)) {
            upsert_word(db_, jp, trimmed, now_ms);
        }
    }
}

bool UserDict::delete_word(const std::string &word) {
    std::lock_guard<std::mutex> lock(mu_);
    if (!db_) return false;

    const std::string trimmed = trim_whitespace(word);
    if (trimmed.empty()) return false;

    static constexpr const char *kDeleteSql = "DELETE FROM user_words WHERE word = ?1";
    sqlite3_stmt *stmt = nullptr;
    if (sqlite3_prepare_v2(db_, kDeleteSql, -1, &stmt, nullptr) != SQLITE_OK || !stmt) {
        return false;
    }
    sqlite3_bind_text(stmt, 1, trimmed.data(), static_cast<int>(trimmed.size()), SQLITE_TRANSIENT);
    const int rc = sqlite3_step(stmt);
    sqlite3_finalize(stmt);
    if (rc != SQLITE_DONE) {
        return false;
    }
    return sqlite3_changes(db_) > 0;
}

} // namespace nexime::engine
