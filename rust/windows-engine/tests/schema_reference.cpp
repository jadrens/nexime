#include "engine/schemas.hpp"
#include <iostream>
#include <nlohmann/json.hpp>

int main() {
    using namespace nexime::engine;
    using nlohmann::json;
    std::string line;
    while (std::getline(std::cin, line)) {
        const auto input = json::parse(line);
        const auto schema = input.at(0).get<std::string>();
        const auto raw = input.at(1).get<std::string>();
        const auto r = expand_input_by_schema(raw, schema);
        auto spans = json::array();
        for (const auto &span : r.spans) {
            spans.push_back({{"syllable", span.syllable}, {"raw_start", span.raw_start}, {"raw_end", span.raw_end}});
        }
        const json out = {
            {"expansion", {
                {"schema_id", r.schema_id}, {"is_shuangpin", r.is_shuangpin},
                {"syllables", r.syllables}, {"spans", spans}, {"clean_pinyin", r.clean_pinyin},
                {"expanded_pinyin", r.expanded_pinyin}, {"display_preedit", r.display_preedit},
                {"inline_preedit", r.inline_preedit},
                {"aux_filter", r.aux_filter ? json(*r.aux_filter) : json(nullptr)},
                {"aux_delim", r.aux_delim ? json(std::string(1, r.aux_delim)) : json(nullptr)},
            }},
            {"consumes_semicolon", should_consume_semicolon_as_shuangpin(raw, schema)},
            {"after_delete", delete_previous_syllable(raw, schema)},
        };
        std::cout << out.dump() << '\n';
    }
}
