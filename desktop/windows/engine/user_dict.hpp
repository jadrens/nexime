#pragma once

#include <cstdint>
#include <filesystem>
#include <mutex>
#include <optional>
#include <string>
#include <string_view>
#include <vector>

#include "common/protocol.hpp"

struct sqlite3;

namespace nexime::engine {

struct UserDictEntry {
    std::string py_key;
    std::string word;
    int freq = 1;
    int64_t updated_at = 0;
};

class UserDict {
public:
    UserDict() = default;
    ~UserDict();

    UserDict(const UserDict &) = delete;
    UserDict &operator=(const UserDict &) = delete;

    bool open(const std::filesystem::path &db_path);
    void close();
    bool is_open() const;

    std::vector<proto::CandidateItem> lookup(
        const std::string &clean_pinyin,
        bool is_shuangpin,
        size_t syllable_count,
        const std::optional<std::string> &aux_filter) const;

    void record_commit(const std::vector<std::string> &syllables, const std::string &word);
    bool delete_word(const std::string &word);

private:
    mutable std::mutex mu_;
    sqlite3 *db_ = nullptr;
};

} // namespace nexime::engine
