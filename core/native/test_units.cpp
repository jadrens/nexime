#include "lexicon_db.hpp"
#include "pinyin_segment.hpp"

#include <algorithm>
#include <cassert>
#include <cstdio>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <set>
#include <sqlite3.h>
#include <string>
#include <unistd.h>
#include <vector>

using namespace qwen_pinyin;

namespace {

void test_long_text_lexicon_and_subspan_boost() {
    const std::string base =
        "/tmp/nexime_daemon_unit_" + std::to_string(getpid());
    const std::string db_path = base + ".sqlite";
    const std::string typo_path = base + "_typo.json";

    std::remove(db_path.c_str());
    std::remove(typo_path.c_str());

    // Write minimal typo_graph.json
    {
        std::ofstream ofs(typo_path);
        ofs << R"({
            "syllables": ["li","ni","man","mian","cai","xiang","xian","shi","si","zui","ke","xue","de"],
            "reverse_typo_by_true": {
                "mian": [["man", 1.65]]
            }
        })";
    }

    // Create minimal SQLite lexicon matching pinyin_lexicon.sqlite schema
    sqlite3 *db = nullptr;
    assert(sqlite3_open(db_path.c_str(), &db) == SQLITE_OK);
    const char *schema_sql = R"SQL(
        CREATE TABLE exact_entries (
            py TEXT NOT NULL,
            word TEXT NOT NULL,
            boost REAL NOT NULL,
            syls TEXT NOT NULL,
            src TEXT NOT NULL,
            PRIMARY KEY (py, word)
        ) WITHOUT ROWID;
        CREATE TABLE jianpin_entries (
            jp TEXT NOT NULL,
            word TEXT NOT NULL,
            boost REAL NOT NULL,
            syls TEXT NOT NULL,
            src TEXT NOT NULL,
            PRIMARY KEY (jp, word)
        ) WITHOUT ROWID;
        CREATE TABLE fuzzy_entries (
            fkey TEXT NOT NULL,
            word TEXT NOT NULL,
            boost REAL NOT NULL,
            syls TEXT NOT NULL,
            src TEXT NOT NULL,
            PRIMARY KEY (fkey, word)
        ) WITHOUT ROWID;
        CREATE TABLE char_pinyin (
            ch TEXT PRIMARY KEY,
            readings TEXT NOT NULL
        ) WITHOUT ROWID;

        INSERT INTO exact_entries VALUES ('limancaixiang', '黎曼猜想', 1.881, 'li man cai xiang', 'zhwiki');
        INSERT INTO exact_entries VALUES ('liman', '李曼', 2.098, 'li man', 'thuocl');
        INSERT INTO exact_entries VALUES ('caixiang', '猜想', 1.99, 'cai xiang', 'zhwiki');
        INSERT INTO exact_entries VALUES ('caixiang', '才像', 1.315, 'cai xiang', 'rime_ice');
        INSERT INTO exact_entries VALUES ('shizui', '是最', 1.367, 'shi zui', 'rime_ice');
        INSERT INTO exact_entries VALUES ('kexuede', '科学的', 0.95, 'ke xue de', 'rime_ice');
        INSERT INTO exact_entries VALUES ('kexue', '科学', 2.72, 'ke xue', 'moegirl');

        INSERT INTO fuzzy_entries VALUES ('limancaixian', '黎曼猜想', 1.881, 'li man cai xiang', 'zhwiki');
        INSERT INTO fuzzy_entries VALUES ('sizui', '是最', 1.367, 'shi zui', 'rime_ice');

        INSERT INTO char_pinyin VALUES ('黎', 'li');
        INSERT INTO char_pinyin VALUES ('曼', 'man');
        INSERT INTO char_pinyin VALUES ('猜', 'cai');
        INSERT INTO char_pinyin VALUES ('想', 'xiang');
        INSERT INTO char_pinyin VALUES ('是', 'shi');
        INSERT INTO char_pinyin VALUES ('最', 'zui');
        INSERT INTO char_pinyin VALUES ('科', 'ke');
        INSERT INTO char_pinyin VALUES ('学', 'xue');
        INSERT INTO char_pinyin VALUES ('的', 'de');
        INSERT INTO char_pinyin VALUES ('粒', 'li');
        INSERT INTO char_pinyin VALUES ('慢', 'man');
        INSERT INTO char_pinyin VALUES ('棉', 'mian');
        INSERT INTO char_pinyin VALUES ('才', 'cai');
        INSERT INTO char_pinyin VALUES ('像', 'xiang');
    )SQL";
    char *errmsg = nullptr;
    int rc = sqlite3_exec(db, schema_sql, nullptr, nullptr, &errmsg);
    if (rc != SQLITE_OK) {
        std::cerr << "SQLite exec error: " << (errmsg ? errmsg : "") << "\n";
        sqlite3_free(errmsg);
    }
    assert(rc == SQLITE_OK);
    sqlite3_close(db);

    LexiconDB lex;
    assert(lex.init(db_path, typo_path));

    // 1. Exact long-text DAG recall
    const std::string py_exact = "li'man'cai'xiang'shi'zui'ke'xue'de";
    auto segs_exact = segment_pinyin(py_exact, lex.syllable_set());
    assert(segs_exact.size() == 9);
    auto recalls_exact = lex.recall(py_exact, segs_exact, 20);
    assert(!recalls_exact.empty());
    bool found_riemann = std::any_of(
        recalls_exact.begin(), recalls_exact.end(),
        [](const RecallItem &it) {
            return it.word == "黎曼猜想是最科学的" && it.fuzzy_penalty == 0.0;
        });
    assert(found_riemann);

    // 2. Proper-noun sub-span boost strongly favors 黎曼猜想是最科学的 over 粒慢/粒棉
    double b_riemann = lex.lookup_subspan_boost("黎曼猜想是最科学的", segs_exact);
    double b_liman = lex.lookup_subspan_boost("粒慢猜想是最科学的", segs_exact);
    double b_limian = lex.lookup_subspan_boost("粒棉才像是最科学的", segs_exact);
    assert(b_riemann > b_liman + 4.0);
    assert(b_riemann > b_limian + 4.0);

    // 3. Fuzzy long-text DAG recall (an/ang + sh/s)
    const std::string py_fuzzy = "li'man'cai'xian'si'zui'ke'xue'de";
    auto segs_fuzzy = segment_pinyin(py_fuzzy, lex.syllable_set());
    auto recalls_fuzzy = lex.recall(py_fuzzy, segs_fuzzy, 20);
    bool found_fuzzy = std::any_of(
        recalls_fuzzy.begin(), recalls_fuzzy.end(),
        [](const RecallItem &it) {
            return it.word == "黎曼猜想是最科学的" && it.fuzzy_penalty > 0.0;
        });
    assert(found_fuzzy);

    // 4. l/n fuzzy long-text DAG recall
    const std::string py_ln = "ni'man'cai'xiang'shi'zui'ke'xue'de";
    auto segs_ln = segment_pinyin(py_ln, lex.syllable_set());
    auto recalls_ln = lex.recall(py_ln, segs_ln, 20);
    bool found_ln = std::any_of(
        recalls_ln.begin(), recalls_ln.end(),
        [](const RecallItem &it) {
            return it.word == "黎曼猜想是最科学的" && it.fuzzy_penalty > 0.0;
        });
    assert(found_ln);

    // 5. Fuzzy phonetic validator accepts l/n and sh/s fuzzy sentence hints
    double fpen = 0.0;
    assert(lex.match_pinyin_to_hanzi_fuzzy("黎曼猜想是最科学的", py_fuzzy, fpen));
    assert(fpen > 0.0);

    std::remove(db_path.c_str());
    std::remove(typo_path.c_str());
}

} // namespace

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

    // Chiboard continuous keystroke tokenizer (bit-exact with pinyin_v3_utils.py)
    assert((segment_chiboard_keys("  fangan, api 2026. ") ==
            std::vector<std::string>{
                "<py:f>", "<py:a>", "<py:n>", "<py:g>", "<py:a>", "<py:n>",
                ",", " ", "<py:a>", "<py:p>", "<py:i>", " ", "2026."}));
    assert((segment_chiboard_keys("Nü'er") ==
            std::vector<std::string>{
                "<py:n>", "<py:v>", "'", "<py:e>", "<py:r>"}));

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

    test_long_text_lexicon_and_subspan_boost();

    std::cout << "ALL DAEMON UNIT TESTS PASSED!\n";
    return 0;
}
