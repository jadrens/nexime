#include <cassert>
#include <cmath>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <optional>
#include <string>
#include <vector>

#include <nlohmann/json.hpp>

#include "engine/config.hpp"
#include "engine/schemas.hpp"
#include "engine/user_dict.hpp"
#include "common/utf8_win.hpp"

using nlohmann::json;
using namespace nexime::engine;

namespace {

int g_failures = 0;

#define EXPECT_TRUE(cond, msg)                                                      \
    do {                                                                            \
        if (!(cond)) {                                                              \
            std::cerr << "[FAIL] " << (msg) << " (" << __FILE__ << ":" << __LINE__ \
                      << ")\n";                                                     \
            ++g_failures;                                                           \
        }                                                                           \
    } while (0)

#define EXPECT_EQ(actual, expected, msg)                                            \
    do {                                                                            \
        const auto &_a = (actual);                                                  \
        const auto &_e = (expected);                                                \
        if (!(_a == _e)) {                                                          \
            std::cerr << "[FAIL] " << (msg) << "\n  actual:   " << _a               \
                      << "\n  expected: " << _e << " (" << __FILE__ << ":"          \
                      << __LINE__ << ")\n";                                         \
            ++g_failures;                                                           \
        }                                                                           \
    } while (0)

std::filesystem::path locate_vectors_file(int argc, char **argv) {
    if (argc > 1 && argv[1] && argv[1][0] != '\0') {
        return nexime::util::path_from_utf8(argv[1]);
    }
    const std::vector<std::filesystem::path> candidates = {
        "packages/sdk/test-vectors/shuangpin_vectors.json",
        "../packages/sdk/test-vectors/shuangpin_vectors.json",
        "../../packages/sdk/test-vectors/shuangpin_vectors.json",
        "../../../packages/sdk/test-vectors/shuangpin_vectors.json",
    };
    for (const auto &p : candidates) {
        std::error_code ec;
        if (std::filesystem::exists(p, ec) && !ec) {
            return p;
        }
    }
    return candidates.front();
}

void test_golden_vectors(const std::filesystem::path &vectors_path) {
    std::ifstream ifs(vectors_path, std::ios::binary);
    EXPECT_TRUE(ifs.is_open(), "Failed to open shuangpin_vectors.json at " +
                                   nexime::util::path_to_utf8(vectors_path));
    if (!ifs.is_open()) return;

    json root = json::parse(ifs);

    // 1. Validate canonical syllable table size
    EXPECT_EQ(valid_syllables().size(), static_cast<size_t>(417),
              "BASE_SYLLABLES count must be 417");

    // 2. Validate schema metadata
    const auto &schemas_json = root.at("schemas");
    EXPECT_EQ(all_schemas().size(), schemas_json.size(), "Schema count mismatch");
    for (const auto &sj : schemas_json) {
        const std::string id = sj.at("id").get<std::string>();
        EXPECT_TRUE(has_schema(id), "Missing schema: " + id);
        const auto &info = get_schema(id);
        EXPECT_EQ(info.id, id, "schema.id");
        EXPECT_EQ(info.name, sj.at("name").get<std::string>(), "schema.name for " + id);
        EXPECT_EQ(info.short_name, sj.at("shortName").get<std::string>(),
                  "schema.short_name for " + id);
        EXPECT_EQ(info.is_shuangpin, sj.at("type").get<std::string>() == "shuangpin",
                  "schema.is_shuangpin for " + id);
        EXPECT_EQ(info.uses_semicolon, sj.at("usesSemicolon").get<bool>(),
                  "schema.uses_semicolon for " + id);
    }

    // 3. Validate ALL 44 decode vectors
    const auto &vectors = root.at("vectors");
    EXPECT_EQ(vectors.size(), static_cast<size_t>(44),
              "Expected 44 decode vectors in shuangpin_vectors.json");

    int passed_decode = 0;
    for (const auto &v : vectors) {
        const int before = g_failures;
        const std::string id = v.at("id").get<std::string>();
        const std::string schema_id = v.at("schemaId").get<std::string>();
        const std::string raw_input = v.at("rawInput").get<std::string>();
        const auto &exp = v.at("expected");

        const ExpandedInput got = expand_input_by_schema(raw_input, schema_id);

        // syllables
        const auto exp_syls = exp.at("syllables").get<std::vector<std::string>>();
        EXPECT_EQ(got.syllables.size(), exp_syls.size(), id + ": syllables.size()");
        for (size_t i = 0; i < std::min(got.syllables.size(), exp_syls.size()); ++i) {
            EXPECT_EQ(got.syllables[i], exp_syls[i],
                      id + ": syllables[" + std::to_string(i) + "]");
        }

        // spans
        const auto &exp_spans = exp.at("spans");
        EXPECT_EQ(got.spans.size(), exp_spans.size(), id + ": spans.size()");
        for (size_t i = 0; i < std::min(got.spans.size(), exp_spans.size()); ++i) {
            EXPECT_EQ(got.spans[i].syllable, exp_spans[i].at("syllable").get<std::string>(),
                      id + ": spans[" + std::to_string(i) + "].syllable");
            EXPECT_EQ(got.spans[i].raw_start, exp_spans[i].at("rawStart").get<size_t>(),
                      id + ": spans[" + std::to_string(i) + "].raw_start");
            EXPECT_EQ(got.spans[i].raw_end, exp_spans[i].at("rawEnd").get<size_t>(),
                      id + ": spans[" + std::to_string(i) + "].raw_end");
        }

        // strings
        EXPECT_EQ(got.clean_pinyin, exp.at("cleanPinyin").get<std::string>(),
                  id + ": cleanPinyin");
        EXPECT_EQ(got.expanded_pinyin, exp.at("expandedPinyin").get<std::string>(),
                  id + ": expandedPinyin");
        EXPECT_EQ(got.display_preedit, exp.at("displayPreedit").get<std::string>(),
                  id + ": displayPreedit");
        EXPECT_EQ(got.inline_preedit, exp.at("inlinePreedit").get<std::string>(),
                  id + ": inlinePreedit");

        // auxFilter
        const auto &exp_aux = exp.at("auxFilter");
        if (exp_aux.is_null()) {
            EXPECT_TRUE(!got.aux_filter.has_value(), id + ": expected auxFilter nullopt");
        } else {
            EXPECT_TRUE(got.aux_filter.has_value(), id + ": expected auxFilter present");
            if (got.aux_filter.has_value()) {
                EXPECT_EQ(*got.aux_filter, exp_aux.get<std::string>(), id + ": auxFilter value");
            }
        }

        if (g_failures == before) {
            ++passed_decode;
        }
    }
    std::cout << "[PASS] decodeVectors: " << passed_decode << "/" << vectors.size() << "\n";

    // 4. Validate ALL 12 semicolon vectors
    const auto &semi_vectors = root.at("semicolonVectors");
    EXPECT_EQ(semi_vectors.size(), static_cast<size_t>(12),
              "Expected 12 semicolonVectors in shuangpin_vectors.json");

    int passed_semi = 0;
    for (const auto &v : semi_vectors) {
        const int before = g_failures;
        const std::string id = v.at("id").get<std::string>();
        const std::string schema_id = v.at("schemaId").get<std::string>();
        const std::string raw_input = v.at("rawInput").get<std::string>();
        const bool expected_consume = v.at("expectedConsume").get<bool>();
        const bool actual_consume = should_consume_semicolon_as_shuangpin(raw_input, schema_id);
        EXPECT_EQ(actual_consume, expected_consume, id + ": should_consume_semicolon");
        if (g_failures == before) {
            ++passed_semi;
        }
    }
    std::cout << "[PASS] semicolonVectors: " << passed_semi << "/" << semi_vectors.size() << "\n";

    // Extra semicolon tool-prefix guards
    EXPECT_EQ(should_consume_semicolon_as_shuangpin("U4e2d", "microsoft"), false,
              "U4e2d unicode prefix must not consume semicolon");
    EXPECT_EQ(should_consume_semicolon_as_shuangpin("R1024", "microsoft"), false,
              "R1024 rmb prefix must not consume semicolon");
}

void test_delete_previous_syllable() {
    // Shuangpin full syllable deletion
    EXPECT_EQ(delete_previous_syllable("bzj;", "microsoft"), std::string("bz"),
              "delete_previous_syllable ms bzj;");
    EXPECT_EQ(delete_previous_syllable("bz", "microsoft"), std::string(""),
              "delete_previous_syllable ms bz");
    // Odd trailing initial deleted as 1 char
    EXPECT_EQ(delete_previous_syllable("viyuruh", "microsoft"), std::string("viyuru"),
              "delete_previous_syllable ms viyuruh");
    // Strip trailing aux filter in one chord
    EXPECT_EQ(delete_previous_syllable("nihk[wb", "microsoft"), std::string("nihk"),
              "delete_previous_syllable strip [aux");
    EXPECT_EQ(delete_previous_syllable("bzj;`gh", "microsoft"), std::string("bzj;"),
              "delete_previous_syllable strip `aux");
    // Strip trailing apostrophe + last syllable
    EXPECT_EQ(delete_previous_syllable("xi'oj'", "microsoft"), std::string("xi"),
              "delete_previous_syllable xi'oj'");
    // Quanpin syllable deletion
    EXPECT_EQ(delete_previous_syllable("beijing", "quanpin"), std::string("bei"),
              "delete_previous_syllable quanpin beijing");
    EXPECT_EQ(delete_previous_syllable("xi'an", "quanpin"), std::string("xi"),
              "delete_previous_syllable quanpin xi'an");
    // Command / calculator mode
    EXPECT_EQ(delete_previous_syllable("/calc 1+2", "microsoft"), std::string("/calc"),
              "delete_previous_syllable command token");
    EXPECT_EQ(delete_previous_syllable("=100+200", "microsoft"), std::string(""),
              "delete_previous_syllable single calc token");
    EXPECT_EQ(delete_previous_syllable("", "microsoft"), std::string(""),
              "delete_previous_syllable empty");

    std::cout << "[PASS] delete_previous_syllable\n";
}

void test_user_dict() {
    const auto tmp_dir = std::filesystem::temp_directory_path() / "nexime_test_part1";
    std::error_code ec;
    std::filesystem::remove_all(tmp_dir, ec);
    const auto db_path = tmp_dir / "user_dict.sqlite";

    {
        UserDict ud;
        EXPECT_TRUE(!ud.is_open(), "UserDict starts closed");
        EXPECT_TRUE(ud.open(db_path), "UserDict::open should succeed");
        EXPECT_TRUE(ud.is_open(), "UserDict should report open");

        // Record commits (Beijing x2, Beida x1)
        const std::string beijing_word = "\u5317\u4EAC"; // 北京
        const std::string beida_word = "\u5317\u5927";   // 北大
        const std::string long_word = "\u5317\u4EAC\u5927\u5B66"; // 北京大学

        ud.record_commit({"bei", "jing"}, beijing_word);
        ud.record_commit({"bei", "jing"}, beijing_word);
        ud.record_commit({"bei", "da"}, beida_word);
        ud.record_commit({"bei", "jing", "da", "xue"}, long_word);

        // Non-hanzi words should be ignored
        ud.record_commit({"hello"}, "hello");
        EXPECT_TRUE(ud.lookup("hello", false, 1, std::nullopt).empty(),
                    "Non-hanzi word must not be recorded");

        // Exact lookup (shuangpin, 2 syllables)
        auto res_sp = ud.lookup("beijing", true, 2, std::nullopt);
        EXPECT_TRUE(!res_sp.empty(), "Exact lookup for beijing must return candidate");
        if (!res_sp.empty()) {
            EXPECT_EQ(res_sp[0].text, beijing_word, "Top candidate should be 北京");
            EXPECT_EQ(res_sp[0].source, std::string("user_dict"), "Source should be user_dict");
            // freq=2 -> 193 + min(42, (2-1)*6) - 0 = 199
            EXPECT_EQ(res_sp[0].score, 199.0, "Exact score for freq=2");
            EXPECT_EQ(res_sp[0].consumed_syllables, 2, "consumed_syllables");
        }

        // Prefix completion (beijingda -> 北京大学)
        auto res_pref = ud.lookup("beijingda", false, 3, std::nullopt);
        EXPECT_TRUE(!res_pref.empty(), "Prefix lookup for beijingda should find 北京大学");
        if (!res_pref.empty()) {
            EXPECT_EQ(res_pref[0].text, long_word, "Prefix candidate should be 北京大学");
            EXPECT_EQ(res_pref[0].source, std::string("user_dict_prefix"),
                      "Prefix source should be user_dict_prefix");
            EXPECT_EQ(res_pref[0].score, 127.0, "Prefix score for freq=1");
        }

        // Aux filter suppresses user_dict lookup
        auto res_aux = ud.lookup("beijing", true, 2, std::optional<std::string>("wb"));
        EXPECT_TRUE(res_aux.empty(), "Non-empty aux_filter must suppress user_dict");

        // Jianpin lookup: "bj" -> 北京 (quanpin)
        auto res_jp = ud.lookup("bj", false, 2, std::nullopt);
        EXPECT_TRUE(!res_jp.empty(), "Jianpin lookup for bj should return 北京");
        if (!res_jp.empty()) {
            EXPECT_EQ(res_jp[0].text, beijing_word, "Jianpin bj -> 北京");
        }

        // Single-syllable jianpin collision penalty in quanpin:
        // Record a 2-char word whose jianpin is a valid syllable ("an": 爱您 -> "ai"+"nin")
        const std::string ainin = "\u7231\u60A8"; // 爱您
        ud.record_commit({"ai", "nin"}, ainin);
        auto res_col = ud.lookup("an", false, 1, std::nullopt);
        EXPECT_TRUE(!res_col.empty(), "Jianpin collision lookup for 'an' should find 爱您");
        if (!res_col.empty()) {
            EXPECT_EQ(res_col[0].text, ainin, "Jianpin 'an' -> 爱您");
            // freq=1 -> 168 + min(18, 0) - 0 = 168
            EXPECT_EQ(res_col[0].score, 168.0, "Single-syllable jianpin collision score");
        }

        // Shuangpin syllable-count guard: syllable_count=1 must not return 2-char word
        auto res_sp_guard = ud.lookup("an", true, 1, std::nullopt);
        EXPECT_TRUE(res_sp_guard.empty(),
                    "Shuangpin lookup with sylCount=1 must filter out 2-char word");

        // Delete word removes both full pinyin and jianpin rows
        EXPECT_TRUE(ud.delete_word(beijing_word), "delete_word(北京) should return true");
        EXPECT_TRUE(!ud.delete_word(beijing_word), "second delete_word(北京) should return false");
        EXPECT_TRUE(ud.lookup("bj", false, 2, std::nullopt).empty(),
                    "Jianpin entry for deleted word must be purged");

        ud.close();
        EXPECT_TRUE(!ud.is_open(), "UserDict should report closed after close()");
    }

    std::filesystem::remove_all(tmp_dir, ec);
    std::cout << "[PASS] UserDict open/record/lookup/jianpin/prefix/delete\n";
}

void test_config_roundtrip() {
    const auto tmp_dir = std::filesystem::temp_directory_path() / "nexime_test_part1_cfg";
    std::error_code ec;
    std::filesystem::remove_all(tmp_dir, ec);
    const auto cfg_path = tmp_dir / "nested" / "config.json";

    // First load on nonexistent file creates defaults
    UserConfig defaults = load_config(cfg_path);
    EXPECT_EQ(defaults.schema_id, std::string("microsoft"), "default schema_id");
    EXPECT_EQ(defaults.typo_tolerant, true, "default typo_tolerant");
    EXPECT_EQ(defaults.ui_scale, 1.0, "default ui_scale");
    EXPECT_EQ(defaults.theme, std::string("auto"), "default theme");
    EXPECT_EQ(defaults.layout, std::string("horizontal"), "default layout");
    EXPECT_EQ(defaults.page_size, 6, "default page_size");
    EXPECT_EQ(defaults.ai_enabled, true, "default ai_enabled");
    EXPECT_TRUE(std::filesystem::exists(cfg_path), "load_config initializes missing config file");

    // Custom values save + load roundtrip
    UserConfig custom;
    custom.schema_id = "xiaohe";
    custom.typo_tolerant = false;
    custom.ui_scale = 1.12;
    custom.theme = "dark";
    custom.layout = "vertical";
    custom.page_size = 8;
    custom.ai_enabled = false;
    custom.ai_debounce_ms = 350;
    custom.ai_idle_sleep_sec = 300;
    custom.ai_threads = 4;
    custom.ai_gpu_layers = 12;
    custom.model_path = "/models/qwen3.gguf";
    custom.data_dir = "/data/nexime";

    EXPECT_TRUE(save_config(cfg_path, custom), "save_config should succeed");
    UserConfig loaded = load_config(cfg_path);
    EXPECT_EQ(loaded.schema_id, custom.schema_id, "roundtrip schema_id");
    EXPECT_EQ(loaded.typo_tolerant, custom.typo_tolerant, "roundtrip typo_tolerant");
    EXPECT_TRUE(std::fabs(loaded.ui_scale - custom.ui_scale) < 1e-9, "roundtrip ui_scale");
    EXPECT_EQ(loaded.theme, custom.theme, "roundtrip theme");
    EXPECT_EQ(loaded.layout, custom.layout, "roundtrip layout");
    EXPECT_EQ(loaded.page_size, custom.page_size, "roundtrip page_size");
    EXPECT_EQ(loaded.ai_enabled, custom.ai_enabled, "roundtrip ai_enabled");
    EXPECT_EQ(loaded.ai_debounce_ms, custom.ai_debounce_ms, "roundtrip ai_debounce_ms");
    EXPECT_EQ(loaded.ai_idle_sleep_sec, custom.ai_idle_sleep_sec, "roundtrip ai_idle_sleep_sec");
    EXPECT_EQ(loaded.ai_threads, custom.ai_threads, "roundtrip ai_threads");
    EXPECT_EQ(loaded.ai_gpu_layers, custom.ai_gpu_layers, "roundtrip ai_gpu_layers");
    EXPECT_EQ(loaded.model_path, custom.model_path, "roundtrip model_path");
    EXPECT_EQ(loaded.data_dir, custom.data_dir, "roundtrip data_dir");

    // Invalid values fall back to safe defaults
    {
        std::ofstream ofs(cfg_path, std::ios::binary | std::ios::trunc);
        ofs << R"({"schema_id":"nonexistent","uiScale":9.9,"theme":"neon","layout":"diagonal","pageSize":99})";
    }
    UserConfig sanitized = load_config(cfg_path);
    EXPECT_EQ(sanitized.schema_id, std::string("microsoft"), "invalid schema fallback");
    EXPECT_EQ(sanitized.ui_scale, 1.0, "invalid ui_scale fallback");
    EXPECT_EQ(sanitized.theme, std::string("auto"), "invalid theme fallback");
    EXPECT_EQ(sanitized.layout, std::string("horizontal"), "invalid layout fallback");
    EXPECT_EQ(sanitized.page_size, 6, "invalid page_size fallback");

    std::filesystem::remove_all(tmp_dir, ec);
    std::cout << "[PASS] config save/load roundtrip & validation\n";
}

} // namespace

int main(int argc, char **argv) {
    const auto vectors_path = locate_vectors_file(argc, argv);
    test_golden_vectors(vectors_path);
    test_delete_previous_syllable();
    test_user_dict();
    test_config_roundtrip();

    if (g_failures > 0) {
        std::cerr << "\nFAILED with " << g_failures << " assertion error(s).\n";
        return 1;
    }
    std::cout << "\nALL TESTS PASSED (0 failures).\n";
    return 0;
}
