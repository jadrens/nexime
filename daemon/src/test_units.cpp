#include "pinyin_segment.hpp"

#include <cassert>
#include <iostream>
#include <set>
#include <string>
#include <vector>

using namespace qwen_pinyin;

int main() {
    std::set<std::string> syls = {
        "fang", "fan", "an", "gan", "xi", "xian", "nian",
        "xiang", "feng", "zhi", "nai", "ding", "shuo", "shui",
    };

    // Match all assertions in pinyin_utils.py
    assert((segment_pinyin("fangan", syls) ==
            std::vector<std::string>{"<py:fang>", "<py:an>"}));
    assert((segment_pinyin("fan gan", syls) ==
            std::vector<std::string>{"<py:fan>", "<py:gan>"}));
    assert((segment_pinyin("xian", syls) ==
            std::vector<std::string>{"<py:xian>"}));
    assert((segment_pinyin("xi'an", syls) ==
            std::vector<std::string>{"<py:xi>", "<py:an>"}));
    assert((segment_pinyin("jttqzh", syls) ==
            std::vector<std::string>{"<py:j>", "<py:t>", "<py:t>",
                                     "<py:q>", "<py:z>", "<py:h>"}));
    assert((segment_pinyin("2026nian", syls) ==
            std::vector<std::string>{"2026", "<py:nian>"}));
    assert((segment_pinyin("lü", {"lv"}) ==
            std::vector<std::string>{"<py:lv>"}));

    // Boundary parsing & fuzzy canonical
    auto pp = parse_py_input("xi'an");
    assert(pp.py_clean == "xian");
    assert(pp.boundaries.count(2) == 1);
    assert(fuzzy_canonical_str("zhangsan") == "zansan");
    assert(fuzzy_canonical_str("lvenve") == "luenue");

    // UTF-8 helpers
    std::string s = "芳文社ab";
    auto chars = split_utf8_chars(s);
    assert(chars.size() == 5);
    assert(utf8_tail(s, 3) == "社ab");
    utf8_pop_back(s);
    assert(s == "芳文社a");
    utf8_pop_back(s);
    utf8_pop_back(s);
    assert(s == "芳文");

    std::cout << "ALL DAEMON UNIT TESTS PASSED!\n";
    return 0;
}
