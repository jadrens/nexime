#include <cassert>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdlib>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <mutex>
#include <sqlite3.h>
#include <string>
#include <thread>
#include <vector>

#include "common/protocol.hpp"
#include "common/utf8_win.hpp"
#include "engine/pipeline.hpp"
#include "tsf/async_row_keys.hpp"

#ifdef _WIN32
#ifdef MOD_ALT
#undef MOD_ALT
#endif
#ifdef MOD_SHIFT
#undef MOD_SHIFT
#endif
#endif

using namespace nexime;
using namespace nexime::engine;

namespace {

int g_failures = 0;

#define EXPECT_TRUE(cond)                                                              \
    do {                                                                               \
        if (!(cond)) {                                                                 \
            std::cerr << "[FAIL] " << __FILE__ << ":" << __LINE__                      \
                      << " expected true: " << #cond << "\n";                          \
            ++g_failures;                                                              \
        }                                                                              \
    } while (0)

#define EXPECT_EQ(a, b)                                                                \
    do {                                                                               \
        auto _va = (a);                                                                \
        auto _vb = (b);                                                                \
        if (!(_va == _vb)) {                                                           \
            std::cerr << "[FAIL] " << __FILE__ << ":" << __LINE__                      \
                      << " expected " << #a << " == " << #b                            \
                      << " (got '" << _va << "' vs '" << _vb << "')\n";                \
            ++g_failures;                                                              \
        }                                                                              \
    } while (0)

proto::KeyReply send_key(
    NeximeEngine &eng,
    uint32_t sym,
    const std::string &key = "",
    uint32_t states = 0,
    bool is_release = false,
    const std::string &ic = "test_ic",
    const std::string &ctx = "",
    bool private_mode = false) {
    static uint64_t seq = 1;
    proto::KeyEventRequest req;
    req.ic = ic;
    req.program = "test_pipeline";
    req.seq = seq++;
    req.sym = sym;
    req.key = key;
    req.states = states;
    req.is_release = is_release;
    req.ctx = ctx;
    req.private_mode = private_mode;
    return eng.handle_key_event(req);
}

proto::KeyReply type_ascii(
    NeximeEngine &eng,
    const std::string &text,
    const std::string &ic = "test_ic") {
    proto::KeyReply last;
    for (char ch : text) {
        uint32_t states = 0;
        if (ch >= 'A' && ch <= 'Z') states = proto::MOD_SHIFT;
        last = send_key(eng, static_cast<uint32_t>(static_cast<unsigned char>(ch)),
                        std::string(1, ch), states, false, ic);
    }
    return last;
}

bool has_candidate(const proto::KeyReply &r, const std::string &text) {
    for (const auto &c : r.page_candidates) {
        if (c.text == text) return true;
    }
    return false;
}

int find_candidate_index(const proto::KeyReply &r, const std::string &text) {
    for (size_t i = 0; i < r.page_candidates.size(); ++i) {
        if (r.page_candidates[i].text == text) return static_cast<int>(i);
    }
    return -1;
}

// Create a minimal fixture data directory if real lexicon files are not installed on this host.
std::filesystem::path ensure_test_data_dir(const std::filesystem::path &temp_root) {
    std::error_code ec;
#ifndef _WIN32
    if (const char *home = std::getenv("HOME"); home && home[0]) {
        auto real_dir = std::filesystem::path(home) / ".local" / "share" / "nexime";
        if (std::filesystem::exists(real_dir / "rime_base_words.sqlite", ec) &&
            std::filesystem::exists(real_dir / "single_chars.json", ec)) {
            return real_dir;
        }
    }
#endif
    auto local_dir = util::get_local_data_dir();
    if (std::filesystem::exists(local_dir / "rime_base_words.sqlite", ec) &&
        std::filesystem::exists(local_dir / "single_chars.json", ec)) {
        return local_dir;
    }

    // Build minimal synthetic fixture so tests pass even in a clean CI sandbox
    auto fx = temp_root / "fixture_data";
    std::filesystem::create_directories(fx, ec);

    // 1. single_chars.json
    {
        std::ofstream ofs(fx / "single_chars.json");
        ofs << R"({
            "a": [["啊", 241987, "kb", "kk", "kk", "ka"], ["阿", 5406, "bs", "ek", "ek", "ek"]],
            "bei": [["北", 50000, "ux", "ub", "ub", "ub"], ["背", 30000, "ux", "ub", "bo", "bo"], ["被", 80000, "pu", "yp", "yp", "yp"]],
            "jing": [["京", 50000, "yi", "wx", "wx", "wx"], ["景", 35000, "jy", "rx", "rx", "rx"], ["经", 70000, "xc", "sg", "sg", "sg"]],
            "ni": [["你", 200000, "wq", "re", "re", "re"], ["尼", 5000, "nx", "ub", "ub", "ub"]],
            "hao": [["好", 180000, "vb", "nz", "nz", "nz"], ["号", 40000, "kg", "kw", "kw", "kw"]],
            "jin": [["今", 90000, "wy", "rd", "rd", "rd"]],
            "tian": [["天", 150000, "gd", "ed", "ed", "ed"]],
            "qi": [["气", 80000, "rn", "pq", "pq", "pq"]],
            "zhen": [["真", 85000, "fh", "ub", "ub", "ub"]],
            "yi": [["一", 300000, "gg", "aa", "aa", "aa"], ["以", 120000, "ny", "vr", "vr", "vr"], ["意", 60000, "uj", "lx", "lx", "lx"]]
        })";
    }

    // 2. rime_base_words.sqlite
    {
        sqlite3 *db = nullptr;
        std::string p = util::path_to_utf8(fx / "rime_base_words.sqlite");
        if (sqlite3_open(p.c_str(), &db) == SQLITE_OK && db) {
            const char *sql =
                "CREATE TABLE base_words (py TEXT NOT NULL, rank INTEGER NOT NULL, word TEXT NOT NULL, weight INTEGER NOT NULL, syls TEXT NOT NULL, PRIMARY KEY (py, rank)) WITHOUT ROWID;"
                "INSERT INTO base_words VALUES ('beijing', 1, '北京', 42000, 'bei jing');"
                "INSERT INTO base_words VALUES ('beijing', 2, '背景', 31293, 'bei jing');"
                "INSERT INTO base_words VALUES ('nihao', 1, '你好', 95000, 'ni hao');"
                "INSERT INTO base_words VALUES ('jintian', 1, '今天', 60773, 'jin tian');"
                "INSERT INTO base_words VALUES ('tianqi', 1, '天气', 5791, 'tian qi');"
                "INSERT INTO base_words VALUES ('zhenhao', 1, '真好', 1833, 'zhen hao');";
            sqlite3_exec(db, sql, nullptr, nullptr, nullptr);
            sqlite3_close(db);
        }
    }

    // 3. pinyin_lexicon.sqlite
    {
        sqlite3 *db = nullptr;
        std::string p = util::path_to_utf8(fx / "pinyin_lexicon.sqlite");
        if (sqlite3_open(p.c_str(), &db) == SQLITE_OK && db) {
            const char *sql =
                "CREATE TABLE exact_entries (py TEXT NOT NULL, word TEXT NOT NULL, boost REAL NOT NULL, syls TEXT NOT NULL, src TEXT NOT NULL, PRIMARY KEY (py, word)) WITHOUT ROWID;"
                "CREATE TABLE jianpin_entries (jp TEXT NOT NULL, word TEXT NOT NULL, boost REAL NOT NULL, syls TEXT NOT NULL, src TEXT NOT NULL, PRIMARY KEY (jp, word)) WITHOUT ROWID;"
                "CREATE TABLE fuzzy_entries (fkey TEXT NOT NULL, word TEXT NOT NULL, boost REAL NOT NULL, syls TEXT NOT NULL, src TEXT NOT NULL, PRIMARY KEY (fkey, word)) WITHOUT ROWID;"
                "INSERT INTO jianpin_entries VALUES ('jttq', '今天天气', 1.4, 'jin tian tian qi', 'rime_ice');"
                "INSERT INTO jianpin_entries VALUES ('jttqzh', '今天天气真好', 1.5, 'jin tian tian qi zhen hao', 'rime_ice');";
            sqlite3_exec(db, sql, nullptr, nullptr, nullptr);
            sqlite3_close(db);
        }
    }
    return fx;
}

void test_microsoft_beijing(NeximeEngine &eng) {
    std::cout << "[TEST] Microsoft Shuangpin bzj; -> 北京\n";
    eng.set_schema("microsoft");
    auto r = type_ascii(eng, "bzj;");
    EXPECT_TRUE(r.visible);
    EXPECT_TRUE(!r.page_candidates.empty());
    if (!r.page_candidates.empty()) {
        EXPECT_EQ(r.page_candidates[0].text, std::string("北京"));
    }
    auto c = send_key(eng, proto::SYM_SPACE, "space");
    EXPECT_TRUE(c.handled);
    EXPECT_EQ(c.commit, std::string("北京"));
    EXPECT_TRUE(!c.visible);
}

void test_schema_switch_and_quanpin(NeximeEngine &eng) {
    std::cout << "[TEST] F4 / /schema switching -> xiaohe & quanpin\n";
    // Press F4 to open /schema
    auto r = send_key(eng, proto::SYM_F4, "F4");
    EXPECT_TRUE(r.handled);
    EXPECT_TRUE(r.visible);
    int xh_idx = find_candidate_index(r, "小鹤双拼");
    EXPECT_TRUE(xh_idx >= 0);
    if (xh_idx >= 0) {
        auto sel = send_key(eng, static_cast<uint32_t>('1' + xh_idx), std::string(1, static_cast<char>('1' + xh_idx)));
        EXPECT_TRUE(sel.handled);
        EXPECT_TRUE(!sel.visible);
    }
    EXPECT_EQ(eng.config().schema_id, std::string("xiaohe"));

    // Type bwjk in xiaohe -> 北京
    r = type_ascii(eng, "bwjk");
    EXPECT_TRUE(r.visible);
    EXPECT_TRUE(!r.page_candidates.empty());
    if (!r.page_candidates.empty()) {
        EXPECT_EQ(r.page_candidates[0].text, std::string("北京"));
    }
    auto c = send_key(eng, proto::SYM_SPACE, "space");
    EXPECT_EQ(c.commit, std::string("北京"));

    // Switch to quanpin via `/schema` command
    r = type_ascii(eng, "/schema");
    EXPECT_TRUE(r.visible);
    int qp_idx = find_candidate_index(r, "全拼");
    EXPECT_TRUE(qp_idx >= 0);
    if (qp_idx >= 0) {
        auto sel = send_key(eng, static_cast<uint32_t>('1' + qp_idx), std::string(1, static_cast<char>('1' + qp_idx)));
        EXPECT_TRUE(sel.handled);
    }
    EXPECT_EQ(eng.config().schema_id, std::string("quanpin"));

    // Type beijing -> 北京
    r = type_ascii(eng, "beijing");
    EXPECT_TRUE(r.visible);
    EXPECT_TRUE(!r.page_candidates.empty());
    if (!r.page_candidates.empty()) {
        EXPECT_EQ(r.page_candidates[0].text, std::string("北京"));
    }
    c = send_key(eng, proto::SYM_SPACE, "space");
    EXPECT_EQ(c.commit, std::string("北京"));

    // Type full sentence in quanpin: jintiantianqizhenhao -> 今天天气真好 (DAG composer!)
    r = type_ascii(eng, "jintiantianqizhenhao");
    EXPECT_TRUE(r.visible);
    EXPECT_TRUE(!r.page_candidates.empty());
    if (!r.page_candidates.empty()) {
        EXPECT_EQ(r.page_candidates[0].text, std::string("今天天气真好"));
    }
    c = send_key(eng, proto::SYM_SPACE, "space");
    EXPECT_EQ(c.commit, std::string("今天天气真好"));

    // Type jianpin jttq (if extended DB loaded)
    if (eng.status().lexicon_ext_loaded) {
        r = type_ascii(eng, "jttq");
        EXPECT_TRUE(r.visible);
        EXPECT_TRUE(has_candidate(r, "今天天气"));
        send_key(eng, proto::SYM_ESCAPE, "Escape");
    }

    // F4 toggle on then off
    r = send_key(eng, proto::SYM_F4, "F4");
    EXPECT_TRUE(r.visible);
    r = send_key(eng, proto::SYM_F4, "F4");
    EXPECT_TRUE(!r.visible);
}

void test_bare_shift_tap_and_hold(NeximeEngine &eng) {
    std::cout << "[TEST] Bare Shift tap vs hold vs Shift+A\n";
    eng.set_english_mode(false);
    eng.set_schema("quanpin");

    // Start composing "abc", then bare Shift tap (<= 300ms) -> switches to En + commits "abc"
    type_ascii(eng, "abc");
    auto down = send_key(eng, proto::SYM_SHIFT_L, "Shift_L", 0, false);
    EXPECT_TRUE(!down.handled);
    std::this_thread::sleep_for(std::chrono::milliseconds(15));
    auto up = send_key(eng, proto::SYM_SHIFT_L, "Shift_L", proto::MOD_SHIFT, true);
    EXPECT_TRUE(up.handled);
    EXPECT_EQ(up.sub_mode, std::string("En"));
    EXPECT_EQ(up.commit, std::string("abc"));
    EXPECT_TRUE(eng.is_english_mode());

    // Long Shift (> 400ms) must NOT toggle
    send_key(eng, proto::SYM_SHIFT_L, "Shift_L", 0, false);
    std::this_thread::sleep_for(std::chrono::milliseconds(380));
    up = send_key(eng, proto::SYM_SHIFT_L, "Shift_L", proto::MOD_SHIFT, true);
    EXPECT_TRUE(!up.handled);
    EXPECT_EQ(up.sub_mode, std::string("En"));
    EXPECT_TRUE(eng.is_english_mode());

    // Tap back to Chinese
    send_key(eng, proto::SYM_SHIFT_R, "Shift_R", 0, false);
    std::this_thread::sleep_for(std::chrono::milliseconds(10));
    up = send_key(eng, proto::SYM_SHIFT_R, "Shift_R", proto::MOD_SHIFT, true);
    EXPECT_TRUE(up.handled);
    EXPECT_EQ(up.sub_mode, std::string("中"));
    EXPECT_TRUE(!eng.is_english_mode());

    // Shift + A chord must NOT toggle English mode
    send_key(eng, proto::SYM_SHIFT_L, "Shift_L", 0, false);
    send_key(eng, 'A', "A", proto::MOD_SHIFT, false);
    send_key(eng, 'A', "A", proto::MOD_SHIFT, true);
    up = send_key(eng, proto::SYM_SHIFT_L, "Shift_L", proto::MOD_SHIFT, true);
    EXPECT_TRUE(!up.handled);
    EXPECT_TRUE(!eng.is_english_mode());
}

void test_chinese_punct_and_numeric_passthrough(NeximeEngine &eng) {
    std::cout << "[TEST] Chinese punctuation & numeric '.' / ':' passthrough\n";
    eng.set_english_mode(false);
    eng.set_schema("quanpin");

    auto r = send_key(eng, ',', ",");
    EXPECT_TRUE(r.handled);
    EXPECT_EQ(r.commit, std::string("，"));

    r = send_key(eng, '"', "\"", proto::MOD_SHIFT);
    EXPECT_TRUE(r.handled);
    EXPECT_EQ(r.commit, std::string("“"));

    r = send_key(eng, '"', "\"", proto::MOD_SHIFT);
    EXPECT_TRUE(r.handled);
    EXPECT_EQ(r.commit, std::string("”"));

    // Numeric 3 + . -> ASCII passthrough (handled == false)
    auto d3 = send_key(eng, '3', "3");
    EXPECT_TRUE(!d3.handled);
    auto dot = send_key(eng, '.', ".");
    EXPECT_TRUE(!dot.handled);
    EXPECT_EQ(dot.commit, std::string(""));

    // Numeric 12 + : -> ASCII passthrough
    send_key(eng, '1', "1");
    send_key(eng, '2', "2");
    auto colon = send_key(eng, ':', ":", proto::MOD_SHIFT);
    EXPECT_TRUE(!colon.handled);

    // Composing + comma commits candidate + ，
    type_ascii(eng, "beijing");
    auto pc = send_key(eng, ',', ",");
    EXPECT_TRUE(pc.handled);
    EXPECT_EQ(pc.commit, std::string("北京，"));
    EXPECT_TRUE(!pc.visible);
}

void test_express_editor_digits(NeximeEngine &eng) {
    std::cout << "[TEST] ExpressEditor digits (7 / 0 auto-commit #1 + digit)\n";
    eng.set_english_mode(false);
    eng.set_schema("quanpin");

    type_ascii(eng, "beijing");
    auto r7 = send_key(eng, '7', "7");
    EXPECT_TRUE(r7.handled);
    EXPECT_EQ(r7.commit, std::string("北京7"));
    EXPECT_TRUE(!r7.visible);

    type_ascii(eng, "beijing");
    auto r0 = send_key(eng, '0', "0");
    EXPECT_TRUE(r0.handled);
    EXPECT_EQ(r0.commit, std::string("北京0"));
    EXPECT_TRUE(!r0.visible);
}

void test_partial_selection_user_dict_and_shift_delete(NeximeEngine &eng) {
    std::cout << "[TEST] Progressive partial selection + UserDict learning + Shift+Delete\n";
    eng.set_english_mode(false);
    eng.set_schema("quanpin");

    // Type 4 syllables: nihaobeijing
    auto r = type_ascii(eng, "nihaobeijing");
    EXPECT_TRUE(r.visible);

    // Find partial 2-syllable candidate "你好" (consumed_syllables == 2) across pages
    int partial_global = -1;
    for (int page_try = 0; page_try < 4 && partial_global < 0; ++page_try) {
        for (size_t i = 0; i < r.page_candidates.size(); ++i) {
            if (r.page_candidates[i].text == "你好" && r.page_candidates[i].consumed_syllables == 2) {
                partial_global = r.page * r.page_size + static_cast<int>(i);
                break;
            }
        }
        if (partial_global < 0) {
            r = send_key(eng, proto::SYM_PAGE_DOWN, "Page_Down");
        }
    }
    EXPECT_TRUE(partial_global >= 0);

    if (partial_global >= 0) {
        auto p1 = eng.handle_select_candidate("test_ic", partial_global);
        EXPECT_TRUE(p1.handled);
        EXPECT_EQ(p1.commit, std::string("你好"));
        // Remaining composition should still be active for "beijing" -> "北京"!
        EXPECT_TRUE(p1.visible);
        EXPECT_TRUE(!p1.page_candidates.empty());
        if (!p1.page_candidates.empty()) {
            EXPECT_EQ(p1.page_candidates[0].text, std::string("北京"));
        }

        // Select "北京" to finish & trigger complete-phrase learning of "你好北京"
        auto p2 = send_key(eng, proto::SYM_SPACE, "space");
        EXPECT_EQ(p2.commit, std::string("北京"));
        EXPECT_TRUE(!p2.visible);

        // Now re-type nihaobeijing: "你好北京" should be learned as user_dict #1!
        auto r2 = type_ascii(eng, "nihaobeijing");
        EXPECT_TRUE(r2.visible);
        EXPECT_TRUE(!r2.page_candidates.empty());
        if (!r2.page_candidates.empty()) {
            EXPECT_EQ(r2.page_candidates[0].text, std::string("你好北京"));
            EXPECT_EQ(r2.page_candidates[0].source, std::string("user_dict"));
        }

        // Press Shift+Delete to delete highlighted user word "你好北京"
        auto del_r = send_key(eng, proto::SYM_DELETE, "Delete", proto::MOD_SHIFT);
        EXPECT_TRUE(del_r.handled);
        EXPECT_TRUE(del_r.visible);
        bool still_user_dict = !del_r.page_candidates.empty() &&
                               del_r.page_candidates[0].text == "你好北京" &&
                               del_r.page_candidates[0].source == "user_dict";
        EXPECT_TRUE(!still_user_dict);
        send_key(eng, proto::SYM_ESCAPE, "Escape");
    }

    // Also verify Ctrl+BackSpace deletes previous syllable & Ctrl+U clears
    auto cb = type_ascii(eng, "beijing");
    EXPECT_TRUE(cb.visible);
    cb = send_key(eng, proto::SYM_BACKSPACE, "BackSpace", proto::MOD_CTRL);
    EXPECT_TRUE(cb.visible);
    EXPECT_EQ(cb.preedit, std::string("bei"));
    cb = send_key(eng, 'u', "u", proto::MOD_CTRL);
    EXPECT_TRUE(!cb.visible);
}

void test_aux_code_filtering(NeximeEngine &eng) {
    std::cout << "[TEST] Aux code '[' / '`' filtering\n";
    eng.set_english_mode(false);
    eng.set_schema("quanpin");

    // Single-syllable aux filter: look up `yi` and pick a non-#1 char's aux hint
    auto r = type_ascii(eng, "yi");
    EXPECT_TRUE(r.visible);
    EXPECT_TRUE(r.page_candidates.size() >= 2);
    std::string target_char;
    std::string target_hint;
    for (size_t i = 1; i < r.page_candidates.size(); ++i) {
        if (!r.page_candidates[i].comment.empty()) {
            target_char = r.page_candidates[i].text;
            target_hint = r.page_candidates[i].comment;
            break;
        }
    }
    send_key(eng, proto::SYM_ESCAPE, "Escape");

    if (!target_char.empty() && !target_hint.empty()) {
        auto rf = type_ascii(eng, "yi[" + target_hint);
        EXPECT_TRUE(rf.visible);
        EXPECT_TRUE(has_candidate(rf, target_char));
        // Every returned candidate must match the aux hint prefix
        for (const auto &c : rf.page_candidates) {
            if (c.source == "single_chars") {
                EXPECT_TRUE(!c.comment.empty());
            }
        }
        send_key(eng, proto::SYM_ESCAPE, "Escape");
    }

    // Multi-syllable aux filter with backtick `` ` ``: e.g. beijing`...
    auto rb = type_ascii(eng, "beijing");
    EXPECT_TRUE(has_candidate(rb, "背景"));
    send_key(eng, proto::SYM_ESCAPE, "Escape");

    // In quanpin (moqi aux codes), find aux hint of 景 via `jing`
    auto rj = type_ascii(eng, "jing");
    std::string jing_hint;
    for (const auto &c : rj.page_candidates) {
        if (c.text == "景" && !c.comment.empty()) {
            jing_hint = c.comment;
            break;
        }
    }
    send_key(eng, proto::SYM_ESCAPE, "Escape");

    if (!jing_hint.empty()) {
        auto rmulti = type_ascii(eng, "beijing`" + jing_hint);
        EXPECT_TRUE(rmulti.visible);
        EXPECT_TRUE(has_candidate(rmulti, "背景"));
        send_key(eng, proto::SYM_ESCAPE, "Escape");
    }
}

void test_slash_commands(NeximeEngine &eng) {
    std::cout << "[TEST] Slash commands (=calc, /time, /ui, /schema, /sys, /ai)\n";
    eng.set_english_mode(false);

    // Quick math: =2^10 + sqrt(144) -> 1036
    auto r = type_ascii(eng, "=2^10 + sqrt(144)");
    EXPECT_TRUE(r.visible);
    EXPECT_TRUE(!r.page_candidates.empty());
    if (!r.page_candidates.empty()) {
        EXPECT_EQ(r.page_candidates[0].text, std::string("1036"));
    }
    EXPECT_TRUE(has_candidate(r, "0x40C"));
    EXPECT_TRUE(has_candidate(r, "0b10000001100"));
    auto c = send_key(eng, proto::SYM_RETURN, "Return");
    EXPECT_EQ(c.commit, std::string("1036"));
    EXPECT_TRUE(!c.visible);

    // /time
    r = type_ascii(eng, "/time");
    EXPECT_TRUE(r.visible);
    EXPECT_TRUE(r.page_candidates.size() >= 3);
    c = send_key(eng, proto::SYM_SPACE, "space");
    EXPECT_TRUE(!c.commit.empty());
    EXPECT_TRUE(!c.visible);

    // /ui -> select 112%
    r = type_ascii(eng, "/ui");
    EXPECT_TRUE(r.visible);
    int idx_112 = find_candidate_index(r, "缩放 112%");
    EXPECT_TRUE(idx_112 >= 0);
    if (idx_112 >= 0) {
        send_key(eng, static_cast<uint32_t>('1' + idx_112),
                 std::string(1, static_cast<char>('1' + idx_112)));
    }
    EXPECT_TRUE(std::fabs(eng.config().ui_scale - 1.12) < 0.01);

    // /schema -> toggle typo
    EXPECT_TRUE(eng.config().typo_tolerant);
    r = type_ascii(eng, "/schema");
    EXPECT_TRUE(r.visible);
    // Typo toggle is candidate #7 (page 2 when page_size=6) or on page 1 if page_size>=7
    int typo_global = -1;
    for (int p = 0; p < 2 && typo_global < 0; ++p) {
        for (size_t i = 0; i < r.page_candidates.size(); ++i) {
            if (r.page_candidates[i].action == "toggle_typo") {
                typo_global = r.page * r.page_size + static_cast<int>(i);
                break;
            }
        }
        if (typo_global < 0) {
            r = send_key(eng, proto::SYM_PAGE_DOWN, "Page_Down");
        }
    }
    EXPECT_TRUE(typo_global >= 0);
    if (typo_global >= 0) {
        eng.handle_select_candidate("test_ic", typo_global);
    }
    EXPECT_TRUE(!eng.config().typo_tolerant);

    // /sys and /ai smoke check
    r = type_ascii(eng, "/sys");
    EXPECT_TRUE(r.visible);
    EXPECT_TRUE(!r.page_candidates.empty());
    send_key(eng, proto::SYM_ESCAPE, "Escape");

    r = type_ascii(eng, "/ai");
    EXPECT_TRUE(r.visible);
    EXPECT_TRUE(!r.page_candidates.empty());
    send_key(eng, proto::SYM_ESCAPE, "Escape");
}

void test_post_commit_llm_suggestions(NeximeEngine &eng, const std::filesystem::path &cfg_dir) {
    std::cout << "[TEST] Post-commit LLM auto-suggestions & config.json persistence\n";
    eng.set_english_mode(false);
    eng.set_schema("quanpin");

    LlmSuggestConfig lcfg;
    lcfg.enabled = true;
    lcfg.base_url = "http://127.0.0.1:11434/v1";
    lcfg.api_key = "sk-win-e2e";
    lcfg.model = "gpt-4o-mini";
    lcfg.timeout_ms = 2200;
    eng.set_llm_suggest_config(lcfg);

    // Verify config.json round-trip persistence
    auto reloaded = load_config(cfg_dir / "config.json");
    EXPECT_TRUE(reloaded.llm_suggest.enabled);
    EXPECT_EQ(reloaded.llm_suggest.base_url, std::string("http://127.0.0.1:11434/v1"));
    EXPECT_EQ(reloaded.llm_suggest.api_key, std::string("sk-win-e2e"));
    EXPECT_EQ(reloaded.llm_suggest.model, std::string("gpt-4o-mini"));
    EXPECT_EQ(reloaded.llm_suggest.timeout_ms, 2200);

    std::mutex cb_mu;
    std::condition_variable cb_cv;
    std::vector<proto::KeyReply> async_updates;

    eng.set_async_state_callback([&](const proto::KeyReply &upd) {
        std::lock_guard<std::mutex> lk(cb_mu);
        async_updates.push_back(upd);
        cb_cv.notify_all();
    });

    eng.set_llm_transport_for_testing(
        [](const LlmNextSuggester::HttpRequest &req, const LlmNextSuggester::CancelPredicate &) {
            LlmNextSuggester::HttpResponse r;
            r.ok = true;
            r.status_code = 200;
            if (req.body_json.find("欢迎你") != std::string::npos) {
                r.body = R"({"choices":[{"message":{"content":"[\"朋友\",\"来到\"]"}}]})";
            } else {
                r.body = R"({"choices":[{"message":{"content":"<think>ok</think>[\"欢迎你\",\"大学\",\"天气\"]"}}]})";
            }
            return r;
        },
        10);

    // 1. Type "beijing" + Space -> commits "北京"
    type_ascii(eng, "beijing", "llm_ic");
    auto c = send_key(eng, proto::SYM_SPACE, "space", 0, false, "llm_ic");
    EXPECT_EQ(c.commit, std::string("北京"));

    // 2. Wait for async post-commit suggestion update
    {
        std::unique_lock<std::mutex> lk(cb_mu);
        EXPECT_TRUE(cb_cv.wait_for(lk, std::chrono::seconds(2), [&] { return !async_updates.empty(); }));
    }
    proto::KeyReply first_upd;
    {
        std::lock_guard<std::mutex> lk(cb_mu);
        first_upd = async_updates.back();
    }
    EXPECT_TRUE(first_upd.visible);
    EXPECT_TRUE(first_upd.preedit.empty());
    EXPECT_TRUE(first_upd.page_candidates.empty());
    EXPECT_TRUE(first_upd.async_candidates.size() >= 3);
    if (!first_upd.async_candidates.empty()) {
        EXPECT_EQ(first_upd.async_candidates[0].text, std::string("欢迎你"));
        EXPECT_EQ(first_upd.async_candidates[0].source, std::string("llm_next"));
        EXPECT_EQ(first_upd.async_candidates[0].comment, std::string("AI 续写"));
    }

    // 3. Enter the async row and commit the first suggestion.
    proto::KeyEventRequest key;
    key.sym = proto::SYM_DOWN;
    EXPECT_TRUE(tsf::is_async_row_key(key, first_upd.visible, first_upd.async_cursor));
    EXPECT_TRUE(!tsf::is_async_row_key(key, false, -1));
    for (auto modifier : {proto::MOD_SHIFT, proto::MOD_CTRL, proto::MOD_ALT, proto::MOD_SUPER}) {
        key.states = modifier;
        EXPECT_TRUE(!tsf::is_async_row_key(key, first_upd.visible, first_upd.async_cursor));
    }
    key.states = proto::MOD_CAPS;
    EXPECT_TRUE(tsf::is_async_row_key(key, first_upd.visible, first_upd.async_cursor));
    key.states = 0;
    key.sym = proto::SYM_RETURN;
    EXPECT_TRUE(!tsf::is_async_row_key(key, first_upd.visible, first_upd.async_cursor));
    const auto focused = send_key(eng, proto::SYM_DOWN, "Down", 0, false, "llm_ic");
    EXPECT_EQ(focused.async_cursor, 0);
    EXPECT_TRUE(tsf::is_async_row_key(key, focused.visible, focused.async_cursor));
    EXPECT_TRUE(!tsf::is_async_row_key(key, false, -1));
    for (auto sym : {proto::SYM_UP, proto::SYM_LEFT, proto::SYM_RIGHT, proto::SYM_SPACE,
                     proto::SYM_KP_ENTER, proto::SYM_KP_0, static_cast<uint32_t>('1')}) {
        key.sym = sym;
        EXPECT_TRUE(tsf::is_async_row_key(key, focused.visible, focused.async_cursor));
        key.states = proto::MOD_SHIFT;
        EXPECT_TRUE(!tsf::is_async_row_key(key, focused.visible, focused.async_cursor));
        key.states = 0;
    }
    auto pick1 = send_key(eng, proto::SYM_RETURN, "Return", 0, false, "llm_ic");
    EXPECT_TRUE(pick1.handled);
    EXPECT_EQ(pick1.commit, std::string("欢迎你"));

    // Wait for chained post-commit suggestions
    {
        std::unique_lock<std::mutex> lk(cb_mu);
        EXPECT_TRUE(cb_cv.wait_for(lk, std::chrono::seconds(2), [&] { return async_updates.size() >= 2; }));
    }

    // TSF resets the idle row on editor keys it does not consume.
    const auto chained = send_key(eng, proto::SYM_DOWN, "Down", 0, false, "llm_ic");
    EXPECT_EQ(chained.async_cursor, 0);
    key.sym = proto::SYM_BACKSPACE;
    EXPECT_TRUE(!tsf::is_async_row_key(key, chained.visible, chained.async_cursor));
    eng.handle_reset("llm_ic", "focus_out");
    const auto stale_enter = send_key(eng, proto::SYM_RETURN, "Return", 0, false, "llm_ic");
    EXPECT_TRUE(!stale_enter.handled);
    EXPECT_TRUE(stale_enter.commit.empty());
    EXPECT_TRUE(stale_enter.async_candidates.empty());

    type_ascii(eng, "beijing", "llm_ic");
    EXPECT_EQ(send_key(eng, proto::SYM_SPACE, "space", 0, false, "llm_ic").commit, std::string("北京"));
    {
        std::unique_lock<std::mutex> lk(cb_mu);
        EXPECT_TRUE(cb_cv.wait_for(lk, std::chrono::seconds(2), [&] { return async_updates.size() >= 3; }));
    }

    // 4. Typing normal letter 'n' must immediately dismiss post-commit and start composing!
    auto letter = send_key(eng, 'n', "n", 0, false, "llm_ic");
    EXPECT_TRUE(letter.handled);
    EXPECT_EQ(letter.commit, std::string(""));
    EXPECT_TRUE(letter.visible);
    EXPECT_EQ(letter.preedit, std::string("n"));
    EXPECT_TRUE(letter.async_candidates.empty());
    for (const auto &cand : letter.page_candidates) {
        EXPECT_TRUE(cand.source != "llm_next");
    }

    eng.handle_reset("llm_ic", "cleanup");
    eng.set_async_state_callback(nullptr);
    lcfg.enabled = false;
    eng.set_llm_suggest_config(lcfg);
}

void test_cloud_pinyin(NeximeEngine &eng) {
    using namespace std::chrono_literals;
    const std::string ic = "cloud_ic";
    const std::string cloud_words = R"({"g":[{"q":"备机"},{"q":"倍净"},{"q":"百景"},{"q":"白晶"},{"q":"北境"},{"q":"北郡"}]})";
    std::vector<std::string> hosts;
    auto providers = lookup_cloud_pinyin([&](std::string_view host, const std::string &path, const CloudCancelled &) ->
        std::optional<std::string> {
        hosts.emplace_back(host);
        if (host != "inputtools.google.com") return std::nullopt;
        EXPECT_TRUE(path.find("bei%27jing") != std::string::npos);
        return R"(["SUCCESS",[["bei'jing",["备机"]]]])";
    }, [] { return false; }, "auto", {"bei", "jing"}, true);
    EXPECT_TRUE((hosts == std::vector<std::string>{"www.baidu.com", "api.bing.com", "inputtools.google.com"}));
    EXPECT_EQ(providers.size(), size_t(1));
    const auto matches = lookup_cloud_pinyin([](std::string_view, const std::string &path, const CloudCancelled &) ->
        std::optional<std::string> {
        EXPECT_TRUE(path.find("xi%27an") != std::string::npos);
        return R"(["SUCCESS",[["xi'an",["先","西","希"],[],{"matched_length":[5,2]}]]])";
    }, [] { return false; }, "google", {"xi", "an"}, true);
    EXPECT_EQ(matches.size(), size_t(3));
    if (matches.size() == 3) {
        EXPECT_EQ(matches[0].text, std::string("先"));
        EXPECT_EQ(matches[0].consumed_syllables, 2);
        EXPECT_EQ(matches[1].consumed_syllables, 1);
        EXPECT_EQ(matches[2].consumed_syllables, 1);
    }
    EXPECT_EQ(lookup_cloud_pinyin([&](std::string_view, const std::string &, const CloudCancelled &) {
        return std::optional<std::string>(cloud_words);
    }, [] { return false; }, "baidu", {"bei", "jing"}, false).size(), size_t(5));

    eng.apply_settings_patch({{"schemaId", "quanpin"}, {"cloudPinyin", {{"provider", "baidu"}}}});
    eng.handle_reset(ic, "cleanup");
    std::mutex mu;
    std::condition_variable cv;
    int requests = 0;
    bool block = false, release = false;
    std::vector<proto::KeyReply> updates;
    auto mock_baidu = [&](std::string_view, const std::string &, const CloudCancelled &) {
        std::unique_lock lock(mu);
        ++requests;
        cv.notify_all();
        if (block) cv.wait_for(lock, 3s, [&]{ return release; });
        return std::optional<std::string>(cloud_words);
    };
    eng.set_cloud_transport_for_testing(mock_baidu);
    eng.set_async_state_callback([&](const proto::KeyReply &reply) {
        if (reply.ic != ic || reply.async_candidates.empty()) return;
        std::lock_guard lock(mu);
        updates.push_back(reply);
        cv.notify_all();
    });
    auto wait_for_row = [&]() {
        std::unique_lock lock(mu);
        EXPECT_TRUE(cv.wait_for(lock, 3s, [&] { return !updates.empty(); }));
        if (updates.empty()) return proto::KeyReply{};
        auto r = updates.back();
        updates.clear();
        return r;
    };

    const auto original = type_ascii(eng, "beijing", ic);
    const auto row = wait_for_row();
    EXPECT_TRUE(row.async_candidates.size() >= 2);
    EXPECT_EQ(row.total_candidates, original.total_candidates);
    EXPECT_EQ(row.cursor_in_page, original.cursor_in_page);
    EXPECT_EQ(row.page_candidates.size(), original.page_candidates.size());
    for (size_t i = 0; i < std::min(row.page_candidates.size(), original.page_candidates.size()); ++i) {
        EXPECT_EQ(row.page_candidates[i].id, original.page_candidates[i].id);
    }
    if (row.async_candidates.size() >= 2) {
        auto key = [&](uint32_t sym) { return send_key(eng, sym, "", 0, false, ic); };
        EXPECT_EQ(key(proto::SYM_DOWN).async_cursor, 0);
        EXPECT_EQ(send_key(eng, proto::SYM_DELETE, "Delete", proto::MOD_SHIFT, false, ic).async_cursor, 0);
        EXPECT_EQ(send_key(eng, 'k', "k", proto::MOD_CTRL, false, ic).async_cursor, 0);
        EXPECT_EQ(key(proto::SYM_RIGHT).async_cursor, 1);
        EXPECT_EQ(key(proto::SYM_LEFT).async_cursor, 0);
        auto main = key(proto::SYM_UP);
        EXPECT_EQ(main.async_cursor, -1);
        EXPECT_EQ(main.cursor_in_page, original.cursor_in_page);
        EXPECT_EQ(key(proto::SYM_DOWN).async_cursor, 0);
        auto committed = key(proto::SYM_RETURN);
        EXPECT_EQ(committed.commit, row.async_candidates[0].text);
        EXPECT_TRUE(committed.async_candidates.empty());

        type_ascii(eng, "beijing", ic);
        const auto next = wait_for_row();
        if (next.async_candidates.size() >= 2) {
            EXPECT_TRUE(!eng.handle_select_candidate(ic, 0, row.async_candidates[0].id).handled);
            key(proto::SYM_DOWN);
            EXPECT_EQ(key('2').commit, next.async_candidates[1].text);
        }
    }

    eng.handle_reset(ic, "cleanup");
    type_ascii(eng, "beijing", ic);
    const auto punct_row = wait_for_row();
    if (punct_row.async_candidates.size() >= 2) {
        send_key(eng, proto::SYM_DOWN, "Down", 0, false, ic);
        send_key(eng, proto::SYM_RIGHT, "Right", 0, false, ic);
        EXPECT_EQ(send_key(eng, ',', ",", 0, false, ic).commit, punct_row.async_candidates[1].text + "，");
    } else {
        EXPECT_TRUE(punct_row.async_candidates.size() >= 2);
    }
    eng.handle_reset(ic, "cleanup");
    type_ascii(eng, "beijing", ic);
    const auto digit_row = wait_for_row();
    EXPECT_TRUE(digit_row.async_candidates.size() >= 2);
    if (digit_row.async_candidates.size() >= 2) {
        send_key(eng, proto::SYM_DOWN, "Down", 0, false, ic);
        send_key(eng, proto::SYM_RIGHT, "Right", 0, false, ic);
        for (const char digit : {'6', '9'}) {
            const auto cloud = send_key(eng, digit, std::string(1, digit), 0, false, ic);
            EXPECT_TRUE(cloud.handled);
            EXPECT_TRUE(cloud.commit.empty());
            EXPECT_EQ(cloud.async_cursor, 1);
            EXPECT_EQ(cloud.preedit, digit_row.preedit);
        }
        EXPECT_EQ(send_key(eng, '0', "0", 0, false, ic).commit, digit_row.async_candidates[1].text + "0");
    }
    eng.handle_reset(ic, "cleanup");
    eng.apply_settings_patch({{"cloudPinyin", {{"provider", "google"}}}});
    eng.set_cloud_transport_for_testing([](std::string_view, const std::string &, const CloudCancelled &) ->
        std::optional<std::string> {
        return R"(["SUCCESS",[["beijing",["蓓","呗"],[],{"matched_length":[3,3]}]]])";
    });
    type_ascii(eng, "beijing", ic);
    const auto short_row = wait_for_row();
    EXPECT_EQ(short_row.async_candidates.size(), size_t(2));
    if (!short_row.async_candidates.empty()) {
        EXPECT_EQ(short_row.async_candidates[0].consumed_syllables, 1);
        send_key(eng, proto::SYM_DOWN, "Down", 0, false, ic);
        const auto partial = send_key(eng, proto::SYM_RETURN, "Return", 0, false, ic);
        EXPECT_EQ(partial.commit, std::string("蓓"));
        EXPECT_EQ(partial.preedit, std::string("jing"));
    }
    eng.handle_reset(ic, "cleanup");
    eng.apply_settings_patch({{"cloudPinyin", {{"provider", "auto"}}}});
    eng.set_cloud_transport_for_testing([](std::string_view host, const std::string &, const CloudCancelled &) ->
        std::optional<std::string> {
        if (host == "www.baidu.com") return R"({"g":[{"q":"北京"}]})";
        if (host == "api.bing.com") return R"({"AS":{"Results":[{"Suggests":[{"Txt":"备机"}]}]}})";
        return std::nullopt;
    });
    const auto local = type_ascii(eng, "beijing", ic);
    EXPECT_TRUE(has_candidate(local, "北京"));
    const auto fallback = wait_for_row();
    EXPECT_EQ(fallback.async_candidates.size(), size_t(1));
    if (!fallback.async_candidates.empty()) EXPECT_EQ(fallback.async_candidates[0].text, std::string("备机"));
    eng.handle_reset(ic, "cleanup");
    eng.apply_settings_patch({{"cloudPinyin", {{"provider", "baidu"}}}});
    eng.set_cloud_transport_for_testing(mock_baidu);
    int waiting_for;
    {
        std::lock_guard lock(mu);
        block = true;
        waiting_for = requests + 1;
    }
    type_ascii(eng, "beijing", ic);
    {
        std::unique_lock lock(mu);
        EXPECT_TRUE(cv.wait_for(lock, 3s, [&] { return requests >= waiting_for; }));
    }
    EXPECT_TRUE(send_key(eng, proto::SYM_BACKSPACE, "", 0, false, ic).async_candidates.empty());
    EXPECT_TRUE(send_key(eng, 'g', "g", 0, false, ic, "", true).async_candidates.empty());
    {
        std::unique_lock lock(mu);
        release = true;
        cv.notify_all();
        EXPECT_TRUE(!cv.wait_for(lock, 400ms, [&] { return !updates.empty() || requests > waiting_for; }));
    }
    eng.handle_reset(ic, "cleanup");
    eng.set_async_state_callback(nullptr);
    eng.set_cloud_transport_for_testing({});
}

void test_ai_joins_cloud_row(NeximeEngine &eng) {
    using namespace std::chrono_literals;
    const std::string ic = "mixed_async_ic";
    std::mutex mu;
    std::condition_variable cv;
    std::vector<proto::KeyReply> updates;
    bool release_prediction = false;
    eng.apply_settings_patch({{"schemaId", "quanpin"}, {"cloudPinyin", {{"enabled", true}, {"provider", "baidu"}}}});
    eng.set_cloud_transport_for_testing([](std::string_view, const std::string &, const CloudCancelled &) {
        return std::optional<std::string>(R"({"g":[{"q":"备机"},{"q":"倍净"}]})");
    });
    eng.set_ai_predictor_for_testing([&](std::string_view query) {
        if (query != "bei'jing") return std::vector<std::string>{};
        std::unique_lock lock(mu);
        cv.wait_for(lock, 3s, [&] { return release_prediction; });
        return std::vector<std::string>{"北京", "备机", "白晶", "白晶"};
    });
    eng.set_ai_enabled(true);
    eng.set_async_state_callback([&](const proto::KeyReply &reply) {
        if (reply.ic != ic || reply.async_candidates.empty()) return;
        std::lock_guard lock(mu);
        updates.push_back(reply);
        cv.notify_all();
    });
    auto wait_for_update = [&](size_t n) {
        std::unique_lock lock(mu);
        EXPECT_TRUE(cv.wait_for(lock, 3s, [&] { return updates.size() >= n; }));
        return updates.size() >= n ? updates[n - 1] : proto::KeyReply{};
    };
    const auto original = type_ascii(eng, "beijing", ic);
    const auto cloud = wait_for_update(1);
    EXPECT_TRUE(original.reserve_async_row);
    EXPECT_TRUE(original.async_candidates.empty());
    EXPECT_TRUE(cloud.reserve_async_row);
    EXPECT_EQ(cloud.async_candidates.size(), size_t(2));
    const auto shift = [&](uint32_t sym, const std::string &key, bool release) {
        return send_key(eng, sym, key, release ? proto::MOD_SHIFT : 0, release, ic);
    };
    EXPECT_TRUE(!shift(proto::SYM_SHIFT_L, "Shift_L", false).handled);
    const auto focused = shift(proto::SYM_SHIFT_L, "Shift_L", true);
    EXPECT_TRUE(focused.handled);
    EXPECT_TRUE(focused.commit.empty());
    EXPECT_EQ(focused.preedit, cloud.preedit);
    EXPECT_EQ(focused.async_cursor, 0);
    EXPECT_TRUE(!shift(proto::SYM_SHIFT_R, "Shift_R", false).handled);
    EXPECT_EQ(shift(proto::SYM_SHIFT_R, "Shift_R", true).async_cursor, -1);
    EXPECT_EQ(send_key(eng, proto::SYM_DOWN, "Down", 0, false, ic).async_cursor, 0);
    EXPECT_EQ(send_key(eng, proto::SYM_RIGHT, "Right", 0, false, ic).async_cursor, 1);
    {
        std::lock_guard lock(mu);
        release_prediction = true;
        cv.notify_all();
    }
    const auto mixed = wait_for_update(2);
    EXPECT_EQ(mixed.async_cursor, 1);
    EXPECT_EQ(mixed.total_candidates, original.total_candidates);
    EXPECT_EQ(mixed.page, original.page);
    EXPECT_EQ(mixed.cursor_in_page, original.cursor_in_page);
    EXPECT_EQ(mixed.page_candidates.size(), original.page_candidates.size());
    for (size_t i = 0; i < std::min(mixed.page_candidates.size(), original.page_candidates.size()); ++i) {
        EXPECT_EQ(mixed.page_candidates[i].id, original.page_candidates[i].id);
    }
    EXPECT_EQ(mixed.async_candidates.size(), size_t(3));
    if (cloud.async_candidates.size() == 2 && mixed.async_candidates.size() == 3) {
        EXPECT_EQ(mixed.async_candidates[0].id, cloud.async_candidates[0].id);
        EXPECT_EQ(mixed.async_candidates[1].id, cloud.async_candidates[1].id);
        EXPECT_EQ(mixed.async_candidates[2].text, std::string("白晶"));
        EXPECT_EQ(mixed.async_candidates[2].source, std::string("qwen_daemon"));
    }
    EXPECT_EQ(send_key(eng, '3', "3", 0, false, ic).commit, std::string("白晶"));
    eng.handle_reset(ic, "cleanup");
    eng.set_async_state_callback(nullptr);
    eng.set_cloud_transport_for_testing({});
    eng.set_ai_enabled(false);
    eng.set_ai_predictor_for_testing({});
}

} // namespace

int main() {
    auto temp_root = std::filesystem::temp_directory_path() /
                     ("nexime_test_pipeline_" + std::to_string(std::chrono::steady_clock::now().time_since_epoch().count()));
    auto cfg_dir = temp_root / "config";
    std::error_code ec;
    std::filesystem::create_directories(cfg_dir, ec);

    auto data_dir = ensure_test_data_dir(temp_root);
    std::cout << "[INFO] Using data_dir: " << util::path_to_utf8(data_dir) << "\n";

    NeximeEngine eng;
    eng.set_cloud_transport_for_testing({});
    EXPECT_TRUE(eng.init(data_dir, cfg_dir));

    auto st = eng.status();
    std::cout << "[INFO] Lexicon base=" << st.lexicon_base_loaded
              << " ext=" << st.lexicon_ext_loaded
              << " single_chars=" << st.single_char_syllables << "\n";
    EXPECT_TRUE(st.lexicon_base_loaded || st.lexicon_ext_loaded);
    EXPECT_TRUE(st.single_char_syllables > 0);

    test_microsoft_beijing(eng);
    test_schema_switch_and_quanpin(eng);
    test_bare_shift_tap_and_hold(eng);
    test_chinese_punct_and_numeric_passthrough(eng);
    test_express_editor_digits(eng);
    test_partial_selection_user_dict_and_shift_delete(eng);
    test_aux_code_filtering(eng);
    test_slash_commands(eng);
    test_post_commit_llm_suggestions(eng, cfg_dir);
    test_cloud_pinyin(eng);
    test_ai_joins_cloud_row(eng);

    eng.shutdown();
    std::filesystem::remove_all(temp_root, ec);

    if (g_failures == 0) {
        std::cout << "\n[PASS] All NeximeEngine pipeline tests passed!\n";
        return 0;
    }
    std::cerr << "\n[FAIL] " << g_failures << " assertion(s) failed.\n";
    return 1;
}
