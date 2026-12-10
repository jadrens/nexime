#include "lexicon_db.hpp"
#include "pinyin_segment.hpp"
#include <iostream>
#include <nlohmann/json.hpp>

using namespace qwen_pinyin;
using nlohmann::json;

int main(int argc, char **argv) {
    if (argc != 3) return 2;
    LexiconDB lex;
    if (!lex.init(argv[1], argv[2])) return 1;
    json out;
    const auto &syls = lex.syllable_set();
    for (const std::string py : {
        "limancaixiang", "li'man'cai'xiang'shi'zui'ke'xue'de",
        "li'man'cai'xian'si'zui'ke'xue'de", "ni'man'cai'xiang'shi'zui'ke'xue'de", "lm", "2026", "lÜ'an",
    }) {
        auto segs = segment_pinyin(py, syls);
        auto recalled = lex.recall(py, segs, 20);
        json first;
        if (!recalled.empty()) {
            const auto &r = recalled.front();
            first = {{"word", r.word}, {"boost", r.boost}, {"fuzzy_penalty", r.fuzzy_penalty},
                     {"n_abbrevs", r.n_abbrevs}, {"source", r.source}};
        }
        double fuzzy = 0.0;
        auto exact = lex.match_pinyin_to_hanzi("黎曼猜想是最科学的", py);
        auto has_fuzzy = lex.match_pinyin_to_hanzi_fuzzy("黎曼猜想是最科学的", py, fuzzy);
        out[py] = {{"segments", segs}, {"first", first}, {"subspan", lex.lookup_subspan_boost("黎曼猜想是最科学的", segs)},
                   {"exact", exact.matched}, {"fuzzy", has_fuzzy ? json(fuzzy) : json(nullptr)}};
    }
    out["chiboard"] = segment_chiboard_keys("  Nü'er, api 2026. ");
    out["typos"] = json::object();
    for (const std::string scheme : {"quanpin", "microsoft", "sogou", "xiaohe", "moqi", "ziranma"}) {
        for (const std::string py : {"man", "main", "im", "ln", "lo", "ls", "ca", "cai", "xian", "xig"}) {
            auto m = lex.match_pinyin_to_hanzi_typo("棉", py, 2, scheme);
            out["typos"][scheme][py] = {m.matched, m.n_abbrevs, m.typo_cost};
        }
    }
    std::cout << out.dump() << '\n';
}
