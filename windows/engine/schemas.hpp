#pragma once

#include <optional>
#include <string>
#include <string_view>
#include <unordered_set>
#include <vector>

namespace nexime::engine {

struct SchemaInfo {
    std::string id;
    std::string name;
    std::string short_name;
    bool is_shuangpin = true;
    bool uses_semicolon = false;
};

struct SyllableSpan {
    std::string syllable;
    size_t raw_start = 0;
    size_t raw_end = 0;
};

struct ExpandedInput {
    std::string schema_id;
    bool is_shuangpin = true;
    std::vector<std::string> syllables;
    std::vector<SyllableSpan> spans;
    std::string clean_pinyin;
    std::string expanded_pinyin;
    std::string display_preedit;
    std::string inline_preedit;
    std::optional<std::string> aux_filter;
    char aux_delim = 0;
};

const std::vector<SchemaInfo> &all_schemas();
const SchemaInfo &get_schema(std::string_view schema_id);
bool has_schema(std::string_view schema_id);

const std::unordered_set<std::string> &valid_syllables();
void extend_valid_syllables(const std::vector<std::string> &extra);

bool should_consume_semicolon_as_shuangpin(std::string_view raw_input, std::string_view schema_id);
ExpandedInput expand_input_by_schema(std::string_view raw_input, std::string_view schema_id);
std::string delete_previous_syllable(std::string_view raw_input, std::string_view schema_id);

} // namespace nexime::engine
