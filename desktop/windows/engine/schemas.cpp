#include "engine/schemas.hpp"

#include <algorithm>
#include <array>
#include <cctype>
#include <string>
#include <string_view>
#include <unordered_map>
#include <unordered_set>
#include <vector>

namespace nexime::engine {

namespace {

std::unordered_set<std::string> &mutable_valid_syllables() {
    // Canonical 417 Mandarin syllables aligned with Qwen3 <py:...> vocab & 8105.dict.yaml
    static std::unordered_set<std::string> s_set = {
        "a", "ai", "an", "ang", "ao",
        "ba", "bai", "ban", "bang", "bao", "bei", "ben", "beng", "bi", "bian", "biao", "bie", "bin", "bing", "bo", "bu",
        "ca", "cai", "can", "cang", "cao", "ce", "cen", "ceng", "cha", "chai", "chan", "chang", "chao", "che", "chen", "cheng", "chi", "chong", "chou", "chu", "chua", "chuai", "chuan", "chuang", "chui", "chun", "chuo", "ci", "cong", "cou", "cu", "cuan", "cui", "cun", "cuo",
        "da", "dai", "dan", "dang", "dao", "de", "dei", "den", "deng", "di", "dia", "dian", "diao", "die", "ding", "diu", "dong", "dou", "du", "duan", "dui", "dun", "duo",
        "e", "ei", "en", "eng", "er",
        "fa", "fan", "fang", "fei", "fen", "feng", "fiao", "fo", "fou", "fu",
        "ga", "gai", "gan", "gang", "gao", "ge", "gei", "gen", "geng", "gong", "gou", "gu", "gua", "guai", "guan", "guang", "gui", "gun", "guo",
        "ha", "hai", "han", "hang", "hao", "he", "hei", "hen", "heng", "hong", "hou", "hu", "hua", "huai", "huan", "huang", "hui", "hun", "huo",
        "ji", "jia", "jian", "jiang", "jiao", "jie", "jin", "jing", "jiong", "jiu", "ju", "juan", "jue", "jun",
        "ka", "kai", "kan", "kang", "kao", "ke", "kei", "ken", "keng", "kong", "kou", "ku", "kua", "kuai", "kuan", "kuang", "kui", "kun", "kuo",
        "la", "lai", "lan", "lang", "lao", "le", "lei", "leng", "li", "lia", "lian", "liang", "liao", "lie", "lin", "ling", "liu", "lo", "long", "lou", "lu", "luan", "lun", "luo", "lv", "lve",
        "m", "ma", "mai", "man", "mang", "mao", "me", "mei", "men", "meng", "mi", "mian", "miao", "mie", "min", "ming", "miu", "mo", "mou", "mu",
        "n", "na", "nai", "nan", "nang", "nao", "ne", "nei", "nen", "neng", "ng", "ni", "nia", "nian", "niang", "niao", "nie", "nin", "ning", "niu", "nong", "nou", "nu", "nuan", "nun", "nuo", "nv", "nve",
        "o", "ou",
        "pa", "pai", "pan", "pang", "pao", "pei", "pen", "peng", "pi", "pian", "piao", "pie", "pin", "ping", "po", "pou", "pu",
        "qi", "qia", "qian", "qiang", "qiao", "qie", "qin", "qing", "qiong", "qiu", "qu", "quan", "que", "qun",
        "ran", "rang", "rao", "re", "ren", "reng", "ri", "rong", "rou", "ru", "rua", "ruan", "rui", "run", "ruo",
        "sa", "sai", "san", "sang", "sao", "se", "sen", "seng", "sha", "shai", "shan", "shang", "shao", "she", "shei", "shen", "sheng", "shi", "shou", "shu", "shua", "shuai", "shuan", "shuang", "shui", "shun", "shuo", "si", "song", "sou", "su", "suan", "sui", "sun", "suo",
        "ta", "tai", "tan", "tang", "tao", "te", "tei", "teng", "ti", "tian", "tiao", "tie", "ting", "tong", "tou", "tu", "tuan", "tui", "tun", "tuo",
        "wa", "wai", "wan", "wang", "wei", "wen", "weng", "wo", "wu",
        "xi", "xia", "xian", "xiang", "xiao", "xie", "xin", "xing", "xiong", "xiu", "xu", "xuan", "xue", "xun",
        "ya", "yan", "yang", "yao", "ye", "yi", "yin", "ying", "yo", "yong", "you", "yu", "yuan", "yue", "yun",
        "za", "zai", "zan", "zang", "zao", "ze", "zei", "zen", "zeng", "zha", "zhai", "zhan", "zhang", "zhao", "zhe", "zhei", "zhen", "zheng", "zhi", "zhong", "zhou", "zhu", "zhua", "zhuai", "zhuan", "zhuang", "zhui", "zhun", "zhuo", "zi", "zong", "zou", "zu", "zuan", "zui", "zun", "zuo",
    };
    return s_set;
}

const std::unordered_map<char, std::string> &shuangpin_initials() {
    static const std::unordered_map<char, std::string> m = {
        {'b', "b"}, {'p', "p"}, {'m', "m"}, {'f', "f"},
        {'d', "d"}, {'t', "t"}, {'n', "n"}, {'l', "l"},
        {'g', "g"}, {'k', "k"}, {'h', "h"},
        {'j', "j"}, {'q', "q"}, {'x', "x"},
        {'r', "r"}, {'z', "z"}, {'c', "c"}, {'s', "s"},
        {'y', "y"}, {'w', "w"},
        {'v', "zh"}, {'i', "ch"}, {'u', "sh"},
    };
    return m;
}

bool is_ing_valid_initial(char c) {
    switch (c) {
        case 'b': case 'p': case 'm': case 'd': case 't':
        case 'n': case 'l': case 'j': case 'q': case 'x': case 'y':
            return true;
        default:
            return false;
    }
}

using FinalsMap = std::unordered_map<char, std::vector<std::string>>;
using ZeroMap = std::unordered_map<std::string, std::string>;

const FinalsMap &microsoft_finals() {
    static const FinalsMap m = {
        {'a', {"a"}},
        {'b', {"ou"}},
        {'c', {"iao"}},
        {'d', {"iang", "uang"}},
        {'e', {"e"}},
        {'f', {"en"}},
        {'g', {"eng"}},
        {'h', {"ang"}},
        {'i', {"i"}},
        {'j', {"an"}},
        {'k', {"ao"}},
        {'l', {"ai"}},
        {'m', {"ian"}},
        {'n', {"in"}},
        {'o', {"uo", "o"}},
        {'p', {"un"}},
        {'q', {"iu"}},
        {'r', {"uan", "er"}},
        {'s', {"iong", "ong"}},
        {'t', {"ve", "ue"}},
        {'u', {"u"}},
        {'v', {"ui", "ve", "ue"}},
        {'w', {"ia", "ua"}},
        {'x', {"ie"}},
        {'y', {"v", "uai"}},
        {'z', {"ei"}},
        {';', {"ing"}},
    };
    return m;
}

const ZeroMap &microsoft_zero_initials() {
    static const ZeroMap m = {
        {"oa", "a"}, {"aa", "a"},
        {"ol", "ai"}, {"al", "ai"}, {"ai", "ai"},
        {"oj", "an"}, {"aj", "an"}, {"an", "an"},
        {"oh", "ang"}, {"ah", "ang"},
        {"ok", "ao"}, {"ak", "ao"}, {"ao", "ao"},
        {"oe", "e"}, {"ee", "e"},
        {"oz", "ei"}, {"ez", "ei"}, {"ei", "ei"},
        {"of", "en"}, {"ef", "en"}, {"en", "en"},
        {"og", "eng"}, {"eg", "eng"},
        {"or", "er"}, {"er", "er"},
        {"oo", "o"},
        {"ob", "ou"}, {"ou", "ou"},
    };
    return m;
}

const FinalsMap &sogou_finals() {
    static const FinalsMap m = [] {
        FinalsMap out = microsoft_finals();
        out['v'] = {"ui"};
        return out;
    }();
    return m;
}

const FinalsMap &xiaohe_finals() {
    static const FinalsMap m = {
        {'a', {"a"}},
        {'b', {"in"}},
        {'c', {"ao"}},
        {'d', {"ai"}},
        {'e', {"e"}},
        {'f', {"en"}},
        {'g', {"eng"}},
        {'h', {"ang"}},
        {'i', {"i"}},
        {'j', {"an"}},
        {'k', {"ing", "uai"}},
        {'l', {"iang", "uang"}},
        {'m', {"ian"}},
        {'n', {"iao"}},
        {'o', {"uo", "o"}},
        {'p', {"ie"}},
        {'q', {"iu"}},
        {'r', {"uan"}},
        {'s', {"iong", "ong"}},
        {'t', {"ve", "ue"}},
        {'u', {"u"}},
        {'v', {"v", "ui"}},
        {'w', {"ei"}},
        {'x', {"ia", "ua"}},
        {'y', {"un"}},
        {'z', {"ou"}},
    };
    return m;
}

const ZeroMap &xiaohe_zero_initials() {
    static const ZeroMap m = {
        {"aa", "a"}, {"oa", "a"},
        {"ah", "ang"}, {"oh", "ang"},
        {"ai", "ai"}, {"od", "ai"},
        {"an", "an"}, {"oj", "an"},
        {"ao", "ao"}, {"oc", "ao"},
        {"ee", "e"}, {"oe", "e"},
        {"eg", "eng"}, {"og", "eng"},
        {"ei", "ei"}, {"ow", "ei"},
        {"en", "en"}, {"of", "en"},
        {"er", "er"}, {"or", "er"},
        {"oo", "o"},
        {"ou", "ou"}, {"oz", "ou"},
    };
    return m;
}

const FinalsMap &ziranma_finals() {
    static const FinalsMap m = {
        {'a', {"a"}},
        {'b', {"ou"}},
        {'c', {"iao"}},
        {'d', {"iang", "uang"}},
        {'e', {"e"}},
        {'f', {"en"}},
        {'g', {"eng"}},
        {'h', {"ang"}},
        {'i', {"i"}},
        {'j', {"an"}},
        {'k', {"ao"}},
        {'l', {"ai"}},
        {'m', {"ian"}},
        {'n', {"in"}},
        {'o', {"uo", "o"}},
        {'p', {"un"}},
        {'q', {"iu"}},
        {'r', {"uan", "er"}},
        {'s', {"iong", "ong"}},
        {'t', {"ve", "ue"}},
        {'u', {"u"}},
        {'v', {"v", "ui"}},
        {'w', {"ia", "ua"}},
        {'x', {"ie"}},
        {'y', {"ing", "uai"}},
        {'z', {"ei"}},
    };
    return m;
}

const ZeroMap &ziranma_zero_initials() {
    static const ZeroMap m = {
        {"aa", "a"}, {"oa", "a"},
        {"ah", "ang"}, {"oh", "ang"},
        {"ai", "ai"}, {"ol", "ai"},
        {"an", "an"}, {"oj", "an"},
        {"ao", "ao"}, {"ok", "ao"},
        {"ee", "e"}, {"oe", "e"},
        {"eg", "eng"}, {"og", "eng"},
        {"ei", "ei"}, {"oz", "ei"},
        {"en", "en"}, {"of", "en"},
        {"er", "er"}, {"or", "er"},
        {"oo", "o"},
        {"ou", "ou"}, {"ob", "ou"},
    };
    return m;
}

const std::unordered_map<std::string, std::string> &xiaohe_unused_pair_fallback() {
    static const std::unordered_map<std::string, std::string> m = {
        {"jh", "jiang"},
        {"qh", "qiang"},
        {"xh", "xiang"},
    };
    return m;
}

struct ShorthandItem {
    const char *syllable;
    size_t start;
    size_t end;
};

const std::unordered_map<std::string, std::vector<ShorthandItem>> &xiaohe_shorthand_chunks() {
    static const std::unordered_map<std::string, std::vector<ShorthandItem>> m = {
        {"xhfzvn", {
            {"xiang", 0, 2},
            {"feng", 2, 4},
            {"zhi", 4, 5},
            {"nai", 5, 6},
        }},
        {"jttqvhhc", {
            {"jin", 0, 1},
            {"tian", 1, 2},
            {"tian", 2, 3},
            {"qi", 3, 4},
            {"zhen", 4, 6},
            {"hao", 6, 8},
        }},
    };
    return m;
}

std::string replace_umlaut_u_with_v(std::string_view s) {
    std::string out;
    out.reserve(s.size());
    for (size_t i = 0; i < s.size();) {
        unsigned char c = static_cast<unsigned char>(s[i]);
        if (c == 0xC3 && i + 1 < s.size()) {
            unsigned char c2 = static_cast<unsigned char>(s[i + 1]);
            if (c2 == 0xBC || c2 == 0x9C) { // UTF-8 ü (U+00FC) or Ü (U+00DC)
                out.push_back('v');
                i += 2;
                continue;
            }
        }
        out.push_back(s[i]);
        ++i;
    }
    return out;
}

std::string to_ascii_lower_preserve_length(std::string_view s) {
    std::string out(s);
    for (char &ch : out) {
        if (ch >= 'A' && ch <= 'Z') {
            ch = static_cast<char>(ch + 32);
        }
    }
    return out;
}

std::string normalize_quanpin_string(std::string_view s) {
    std::string out = to_ascii_lower_preserve_length(replace_umlaut_u_with_v(s));
    // ([jqxy])v -> $1u
    for (size_t i = 0; i + 1 < out.size(); ++i) {
        char c = out[i];
        if ((c == 'j' || c == 'q' || c == 'x' || c == 'y') && out[i + 1] == 'v') {
            out[i + 1] = 'u';
        }
    }
    // lue -> lve, nue -> nve
    for (size_t i = 0; i + 2 < out.size(); ++i) {
        if ((out[i] == 'l' || out[i] == 'n') && out[i + 1] == 'u' && out[i + 2] == 'e') {
            out[i + 1] = 'v';
        }
    }
    return out;
}

bool is_ascii_alpha(char c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
}

bool is_ascii_hex(char c) {
    return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
}

bool is_valid_part(std::string_view text, bool uses_semicolon) {
    if (text.empty()) return false;
    for (char c : text) {
        if (is_ascii_alpha(c)) continue;
        if (uses_semicolon && c == ';') continue;
        return false;
    }
    return true;
}

std::vector<SyllableSpan> segment_quanpin_chunk_with_spans(std::string_view chunk, size_t base_offset) {
    std::string s = normalize_quanpin_string(chunk);
    const size_t n = s.size();
    if (n == 0) return {};

    const auto &syls = valid_syllables();
    constexpr int INF = 1'000'000'000;
    std::vector<int> best_cost(n + 1, INF);
    std::vector<size_t> next_len(n + 1, 1);
    best_cost[n] = 0;

    for (size_t i = n; i-- > 0;) {
        const size_t max_w = std::min<size_t>(6, n - i);
        for (size_t w = max_w; w >= 1; --w) {
            std::string sub = s.substr(i, w);
            if (syls.count(sub) > 0) {
                const int token_cost = (w == 1) ? 14 : 10;
                const int cand_cost = token_cost + best_cost[i + w];
                if (cand_cost < best_cost[i]) {
                    best_cost[i] = cand_cost;
                    next_len[i] = w;
                }
            }
        }
        if (i + 2 <= n) {
            std::string_view sub2(s.data() + i, 2);
            if (sub2 == "zh" || sub2 == "ch" || sub2 == "sh") {
                const int cand_cost = 22 + best_cost[i + 2];
                if (cand_cost < best_cost[i]) {
                    best_cost[i] = cand_cost;
                    next_len[i] = 2;
                }
            }
        }
        const int fallback_cost = 25 + best_cost[i + 1];
        if (fallback_cost < best_cost[i]) {
            best_cost[i] = fallback_cost;
            next_len[i] = 1;
        }
    }

    std::vector<SyllableSpan> out;
    size_t pos = 0;
    while (pos < n) {
        const size_t w = next_len[pos];
        out.push_back(SyllableSpan{
            s.substr(pos, w),
            base_offset + pos,
            base_offset + pos + w,
        });
        pos += w;
    }
    return out;
}

struct ShuangpinTables {
    const ZeroMap &zero_map;
    const FinalsMap &finals_map;
};

ShuangpinTables get_shuangpin_tables(std::string_view schema_id) {
    if (schema_id == "microsoft") {
        return {microsoft_zero_initials(), microsoft_finals()};
    }
    if (schema_id == "sogou") {
        return {microsoft_zero_initials(), sogou_finals()};
    }
    if (schema_id == "ziranma") {
        return {ziranma_zero_initials(), ziranma_finals()};
    }
    // xiaohe, moqi, default
    return {xiaohe_zero_initials(), xiaohe_finals()};
}

struct DecodedPair {
    std::string syllable;
    bool valid = false;
};

DecodedPair decode_shuangpin_pair(const std::string &pair, std::string_view schema_id) {
    const auto tables = get_shuangpin_tables(schema_id);

    if (auto it = tables.zero_map.find(pair); it != tables.zero_map.end()) {
        return {it->second, true};
    }

    const char c1 = pair[0];
    const char c2 = pair[1];
    const bool is_jqxy = (c1 == 'j' || c1 == 'q' || c1 == 'x' || c1 == 'y');

    // Microsoft & Sogou assign ü to y: jy/qy/xy/yy -> ju/qu/xu/yu
    if (is_jqxy && c2 == 'y' && (schema_id == "microsoft" || schema_id == "sogou")) {
        return {std::string(1, c1) + "u", true};
    }

    // Xiaohe / Moqi / Ziranma / Sogou: jv/qv/xv/yv -> ju/qu/xu/yu
    // (In Microsoft, v is ui/ve/ue so jv/qv/xv/yv -> jue/que/xue/yue via MICROSOFT_FINALS)
    if (is_jqxy && c2 == 'v' && schema_id != "microsoft") {
        return {std::string(1, c1) + "u", true};
    }

    const auto &initials = shuangpin_initials();
    const auto init_it = initials.find(c1);
    const auto fin_it = tables.finals_map.find(c2);
    if (init_it != initials.end() && fin_it != tables.finals_map.end()) {
        const auto &syls = valid_syllables();
        for (const auto &fin : fin_it->second) {
            std::string candidate = init_it->second + fin;
            if (syls.count(candidate) > 0) {
                return {std::move(candidate), true};
            }
        }
    }

    if (schema_id == "xiaohe" || schema_id == "moqi") {
        const auto &fb = xiaohe_unused_pair_fallback();
        if (auto it = fb.find(pair); it != fb.end()) {
            return {it->second, true};
        }
    }

    // Fallback: replace ';' with "ing"
    std::string fallback;
    for (char ch : pair) {
        if (ch == ';') fallback += "ing";
        else fallback.push_back(ch);
    }
    return {std::move(fallback), false};
}

std::vector<SyllableSpan> expand_shuangpin_chunk_with_spans(
    std::string_view chunk,
    std::string_view schema_id,
    size_t base_offset) {
    std::string s = to_ascii_lower_preserve_length(chunk);
    if (s.empty()) return {};

    std::vector<SyllableSpan> spans;
    bool has_invalid_pair = false;
    size_t i = 0;
    while (i + 1 < s.size()) {
        std::string pair = s.substr(i, 2);
        DecodedPair decoded = decode_shuangpin_pair(pair, schema_id);
        if (!decoded.valid) {
            has_invalid_pair = true;
        }
        spans.push_back(SyllableSpan{
            std::move(decoded.syllable),
            base_offset + i,
            base_offset + i + 2,
        });
        i += 2;
    }

    if (has_invalid_pair && (schema_id == "xiaohe" || schema_id == "moqi")) {
        const auto &shorthands = xiaohe_shorthand_chunks();
        if (auto it = shorthands.find(s); it != shorthands.end()) {
            std::vector<SyllableSpan> out;
            out.reserve(it->second.size());
            for (const auto &sp : it->second) {
                out.push_back(SyllableSpan{
                    sp.syllable,
                    base_offset + sp.start,
                    base_offset + sp.end,
                });
            }
            return out;
        }
    }

    // Trailing odd single initial letter ('v'->'zh', 'i'->'ch', 'u'->'sh', others as-is)
    if (i < s.size()) {
        const char tail = s[i];
        if (tail != ';') {
            const auto &initials = shuangpin_initials();
            auto init_it = initials.find(tail);
            std::string syl = (init_it != initials.end()) ? init_it->second : std::string(1, tail);
            spans.push_back(SyllableSpan{
                std::move(syl),
                base_offset + i,
                base_offset + i + 1,
            });
        } else if (!spans.empty()) {
            spans.back().raw_end = base_offset + i + 1;
        }
    }

    return spans;
}

bool has_non_apostrophe(std::string_view s) {
    for (char c : s) {
        if (c != '\'') return true;
    }
    return false;
}

struct AuxMatch {
    size_t idx = std::string_view::npos;
    char delim = 0;
};

AuxMatch find_aux_delimiter(std::string_view s) {
    if (s.empty() || s.front() == '[' || s.front() == '`') {
        return {};
    }
    const size_t bracket_idx = s.find('[');
    const size_t grave_idx = s.find('`');
    size_t candidate_idx = std::string_view::npos;
    char candidate_delim = 0;

    if (bracket_idx != std::string_view::npos && bracket_idx > 0 &&
        grave_idx != std::string_view::npos && grave_idx > 0) {
        if (bracket_idx <= grave_idx) {
            candidate_idx = bracket_idx;
            candidate_delim = '[';
        } else {
            candidate_idx = grave_idx;
            candidate_delim = '`';
        }
    } else if (bracket_idx != std::string_view::npos && bracket_idx > 0) {
        candidate_idx = bracket_idx;
        candidate_delim = '[';
    } else if (grave_idx != std::string_view::npos && grave_idx > 0) {
        candidate_idx = grave_idx;
        candidate_delim = '`';
    }

    if (candidate_idx != std::string_view::npos && candidate_idx > 0 &&
        has_non_apostrophe(s.substr(0, candidate_idx))) {
        return {candidate_idx, candidate_delim};
    }
    return {};
}

std::string strip_trailing_apostrophes(std::string_view s) {
    size_t end = s.size();
    while (end > 0 && s[end - 1] == '\'') {
        --end;
    }
    return std::string(s.substr(0, end));
}

std::string join_strings(const std::vector<std::string> &parts, std::string_view sep) {
    std::string out;
    for (size_t i = 0; i < parts.size(); ++i) {
        if (i > 0) out += sep;
        out += parts[i];
    }
    return out;
}

} // namespace

const std::vector<SchemaInfo> &all_schemas() {
    static const std::vector<SchemaInfo> schemas = {
        {"microsoft", "\u5FAE\u8F6F\u53CC\u62FC", "\u5FAE\u62FC", true, true},   // 微软双拼 / 微拼
        {"xiaohe",    "\u5C0F\u9E64\u53CC\u62FC", "\u5C0F\u9E64", true, false},  // 小鹤双拼 / 小鹤
        {"moqi",      "\u58A8\u5947\u53CC\u62FC", "\u58A8\u5947", true, false},  // 墨奇双拼 / 墨奇
        {"ziranma",   "\u81EA\u7136\u7801\u53CC\u62FC", "\u81EA\u7136", true, false}, // 自然码双拼 / 自然
        {"sogou",     "\u641C\u72D7\u53CC\u62FC", "\u641C\u72D7", true, true},   // 搜狗双拼 / 搜狗
        {"quanpin",   "\u5168\u62FC",             "\u5168\u62FC", false, false}, // 全拼 / 全拼
    };
    return schemas;
}

bool has_schema(std::string_view schema_id) {
    for (const auto &s : all_schemas()) {
        if (s.id == schema_id) return true;
    }
    return false;
}

const SchemaInfo &get_schema(std::string_view schema_id) {
    const auto &schemas = all_schemas();
    for (const auto &s : schemas) {
        if (s.id == schema_id) return s;
    }
    return schemas.front(); // microsoft
}

const std::unordered_set<std::string> &valid_syllables() {
    return mutable_valid_syllables();
}

void extend_valid_syllables(const std::vector<std::string> &extra) {
    auto &syls = mutable_valid_syllables();
    for (const auto &s : extra) {
        if (!s.empty() && s != "lue" && s != "nue") {
            syls.insert(s);
        }
    }
}

bool should_consume_semicolon_as_shuangpin(std::string_view raw_input, std::string_view schema_id) {
    if (!has_schema(schema_id)) return false;
    const auto &schema = get_schema(schema_id);
    if (!schema.uses_semicolon) return false;
    if (raw_input.empty() ||
        raw_input.front() == '/' ||
        raw_input.front() == '=' ||
        raw_input.find('[') != std::string_view::npos ||
        raw_input.find('`') != std::string_view::npos) {
        return false;
    }

    // Do not hijack Rime Unicode (`U4e2d`, `Ufb`) or RMB (`R1024`) tool prefixes
    if (raw_input.size() >= 2 && raw_input[0] == 'U') {
        bool all_hex = true;
        for (size_t i = 1; i < raw_input.size(); ++i) {
            if (!is_ascii_hex(raw_input[i])) {
                all_hex = false;
                break;
            }
        }
        if (all_hex) return false;
    }
    if (raw_input.size() >= 2 && raw_input[0] == 'R' &&
        ((raw_input[1] >= '0' && raw_input[1] <= '9') || raw_input[1] == '.')) {
        return false;
    }

    const size_t last_apos = raw_input.rfind('\'');
    const std::string_view tail_chunk =
        (last_apos == std::string_view::npos) ? raw_input : raw_input.substr(last_apos + 1);
    if (!is_valid_part(tail_chunk, true)) return false;
    if (tail_chunk.size() % 2 != 1) return false;

    char last_char = tail_chunk.back();
    if (last_char >= 'A' && last_char <= 'Z') {
        last_char = static_cast<char>(last_char + 32);
    }
    return is_ing_valid_initial(last_char);
}

ExpandedInput expand_input_by_schema(std::string_view raw_input, std::string_view schema_id) {
    const std::string normalized_full = replace_umlaut_u_with_v(raw_input);
    const auto &schema = get_schema(schema_id);

    ExpandedInput out;
    out.schema_id = schema.id;
    out.is_shuangpin = schema.is_shuangpin;

    const AuxMatch aux = find_aux_delimiter(normalized_full);
    const bool has_aux = (aux.idx != std::string_view::npos);
    std::string_view main_input = normalized_full;
    std::string aux_filter_str;

    if (has_aux) {
        main_input = std::string_view(normalized_full).substr(0, aux.idx);
        const std::string_view raw_aux = std::string_view(normalized_full).substr(aux.idx + 1);
        aux_filter_str.reserve(raw_aux.size());
        for (char c : raw_aux) {
            if (c >= 'A' && c <= 'Z') {
                aux_filter_str.push_back(static_cast<char>(c + 32));
            } else if (c >= 'a' && c <= 'z') {
                aux_filter_str.push_back(c);
            }
        }
        out.aux_filter = aux_filter_str;
        out.aux_delim = aux.delim;
    }

    const bool has_trailing_apos = (main_input.size() > 1 && main_input.back() == '\'');

    struct PartRange {
        std::string_view text;
        size_t start = 0;
        size_t end = 0;
    };
    std::vector<PartRange> part_ranges;
    size_t cursor = 0;
    while (cursor < main_input.size()) {
        while (cursor < main_input.size() && main_input[cursor] == '\'') {
            ++cursor;
        }
        if (cursor >= main_input.size()) break;
        const size_t start = cursor;
        while (cursor < main_input.size() && main_input[cursor] != '\'') {
            ++cursor;
        }
        part_ranges.push_back(PartRange{
            main_input.substr(start, cursor - start),
            start,
            cursor,
        });
    }

    if (part_ranges.empty()) {
        out.aux_filter.reset();
        out.aux_delim = 0;
        return out;
    }

    std::vector<SyllableSpan> all_spans;
    std::vector<std::string> raw_tokens;

    for (const auto &part : part_ranges) {
        if (!is_valid_part(part.text, schema.uses_semicolon)) {
            all_spans.push_back(SyllableSpan{
                std::string(part.text),
                part.start,
                part.end,
            });
            raw_tokens.emplace_back(part.text);
            continue;
        }

        if (schema.is_shuangpin) {
            auto sp_spans = expand_shuangpin_chunk_with_spans(part.text, schema.id, part.start);
            if (sp_spans.empty()) {
                if (!all_spans.empty()) {
                    all_spans.back().raw_end = part.end;
                } else {
                    all_spans.push_back(SyllableSpan{
                        std::string(part.text),
                        part.start,
                        part.end,
                    });
                    raw_tokens.emplace_back(part.text);
                }
            } else {
                for (auto &sp : sp_spans) {
                    all_spans.push_back(std::move(sp));
                }
                for (size_t i = 0; i < part.text.size(); i += 2) {
                    raw_tokens.emplace_back(part.text.substr(i, std::min<size_t>(2, part.text.size() - i)));
                }
            }
        } else {
            auto q_spans = segment_quanpin_chunk_with_spans(part.text, part.start);
            for (auto &sp : q_spans) {
                raw_tokens.push_back(sp.syllable);
                all_spans.push_back(std::move(sp));
            }
        }
    }

    // Extend last span's raw_end to normalized_full.size() if aux suffix or trailing apostrophe is present
    if (!all_spans.empty() && (has_aux || has_trailing_apos)) {
        all_spans.back().raw_end = normalized_full.size();
    }

    out.syllables.reserve(all_spans.size());
    for (const auto &sp : all_spans) {
        out.syllables.push_back(sp.syllable);
        out.clean_pinyin += sp.syllable;
    }
    out.spans = std::move(all_spans);

    std::string aux_suffix;
    if (has_aux) {
        aux_suffix.push_back(aux.delim);
        aux_suffix += aux_filter_str;
    }

    const std::string joined_syls = join_strings(out.syllables, "'");
    out.display_preedit = joined_syls + (has_trailing_apos ? "'" : "") + aux_suffix;
    out.inline_preedit = join_strings(raw_tokens, " ") + (has_trailing_apos ? "'" : "") + aux_suffix;

    if (!schema.is_shuangpin) {
        out.expanded_pinyin = normalize_quanpin_string(main_input);
    } else {
        out.expanded_pinyin = joined_syls;
    }

    return out;
}

std::string delete_previous_syllable(std::string_view raw_input, std::string_view schema_id) {
    if (raw_input.empty()) return {};

    // Command / calculator mode: strip last whitespace-delimited token (`/\s*\S+\s*$/`)
    if (raw_input.front() == '/' || raw_input.front() == '=') {
        size_t end = raw_input.size();
        while (end > 0 && std::isspace(static_cast<unsigned char>(raw_input[end - 1]))) {
            --end;
        }
        while (end > 0 && !std::isspace(static_cast<unsigned char>(raw_input[end - 1]))) {
            --end;
        }
        while (end > 0 && std::isspace(static_cast<unsigned char>(raw_input[end - 1]))) {
            --end;
        }
        return std::string(raw_input.substr(0, end));
    }

    // Strip trailing `[aux` or `` `aux `` filter in one chord
    const AuxMatch aux = find_aux_delimiter(raw_input);
    if (aux.idx != std::string_view::npos && aux.idx > 0) {
        return std::string(raw_input.substr(0, aux.idx));
    }

    const std::string trimmed = strip_trailing_apostrophes(raw_input);
    if (trimmed.empty()) return {};

    const ExpandedInput expanded = expand_input_by_schema(trimmed, schema_id);
    if (!expanded.spans.empty()) {
        const auto &last_span = expanded.spans.back();
        const size_t cut = std::min(trimmed.size() - 1, last_span.raw_start);
        return strip_trailing_apostrophes(std::string_view(trimmed).substr(0, cut));
    }

    const size_t last_apos = trimmed.rfind('\'');
    const std::string_view tail_part =
        (last_apos == std::string::npos) ? std::string_view(trimmed) : std::string_view(trimmed).substr(last_apos + 1);
    const auto &schema = get_schema(schema_id);
    if (schema.is_shuangpin) {
        const size_t step = (tail_part.size() % 2 == 1) ? 1 : std::min<size_t>(2, tail_part.size());
        const size_t cut = trimmed.size() > step ? trimmed.size() - step : 0;
        return strip_trailing_apostrophes(std::string_view(trimmed).substr(0, cut));
    }

    const auto q_spans = segment_quanpin_chunk_with_spans(tail_part, 0);
    const size_t step = !q_spans.empty() ? q_spans.back().syllable.size() : 1;
    const size_t cut = trimmed.size() > step ? trimmed.size() - step : 0;
    return strip_trailing_apostrophes(std::string_view(trimmed).substr(0, cut));
}

} // namespace nexime::engine
