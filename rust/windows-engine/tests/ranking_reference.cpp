#include "engine/lexicon_phase0.hpp"
#include <iostream>
#include <nlohmann/json.hpp>

int main(int argc, char **argv) {
    if (argc != 3) return 2;
    using namespace nexime::engine;
    using nlohmann::json;
    LexiconPhase0 lex;
    LexiconPaths paths;
    paths.rime_base_db = argv[1];
    paths.single_chars_json = argv[2];
    if (!lex.init(paths)) return 1;
    const auto input = expand_input_by_schema("nihao", "quanpin");
    auto out = json::array();
    for (const auto &c : lex.translate(input, "nihao", false)) {
        out.push_back({{"text", c.text}, {"source", c.source}, {"score", c.score},
                       {"consumedSyllables", c.consumed_syllables}, {"comment", c.comment}});
    }
    std::cout << out.dump() << '\n';
}
