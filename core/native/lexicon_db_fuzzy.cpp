#include "lexicon_db.hpp"
#include "lexicon_db_internal.hpp"
#include "pinyin_segment.hpp"

#include <algorithm>
#include <cstddef>
#include <mutex>
#include <unordered_map>
#include <unordered_set>
#include <vector>

namespace qwen_pinyin {

namespace {

const std::unordered_map<std::string, std::vector<std::string>> &
common_single_chars_table() {
    static const std::unordered_map<std::string, std::vector<std::string>> kMap = {
        {"de", {"的", "得", "地"}}, {"le", {"了", "乐"}}, {"shi", {"是", "时", "事"}},
        {"zai", {"在", "再"}}, {"wo", {"我", "握"}}, {"ni", {"你", "拟"}},
        {"ta", {"他", "她", "它"}}, {"men", {"们", "门"}}, {"bu", {"不", "步", "部"}},
        {"he", {"和", "合", "河"}}, {"ye", {"也", "夜", "业"}}, {"jiu", {"就", "旧", "九"}},
        {"dou", {"都", "斗"}}, {"er", {"而", "二", "儿"}}, {"yu", {"与", "于", "语"}},
        {"zhe", {"这", "着", "者"}}, {"na", {"那", "拿", "哪"}}, {"ge", {"个", "各", "歌"}},
        {"ren", {"人", "任", "认"}}, {"you", {"有", "又", "由"}}, {"wei", {"为", "位", "未"}},
        {"zhong", {"中", "重", "种"}}, {"da", {"大", "打", "达"}}, {"shang", {"上", "商"}},
        {"xia", {"下", "夏"}}, {"lai", {"来", "赖"}}, {"qu", {"去", "区", "取"}},
        {"dao", {"到", "道", "倒"}}, {"shuo", {"说", "硕"}}, {"yao", {"要", "药"}},
        {"hui", {"会", "回", "灰"}}, {"ke", {"可", "科", "克"}}, {"yi", {"一", "以", "已"}},
        {"dui", {"对", "队"}}, {"ba", {"把", "吧", "八"}}, {"bei", {"被", "北", "备"}},
        {"gei", {"给"}}, {"rang", {"让"}}, {"cong", {"从", "聪"}},
        {"hen", {"很", "恨"}}, {"zui", {"最", "嘴", "罪"}}, {"geng", {"更", "耕"}},
        {"tai", {"太", "台", "态"}}, {"zhen", {"真", "针", "阵"}}, {"hao", {"好", "号", "耗"}},
        {"ma", {"吗", "妈", "马"}}, {"ne", {"呢"}}, {"a", {"啊", "阿"}},
        {"guo", {"过", "国", "果"}}, {"mei", {"没", "美", "每"}}, {"hai", {"还", "海", "害"}},
        {"zhi", {"只", "之", "知"}}, {"dan", {"但", "单", "蛋"}}, {"que", {"却", "确"}},
        {"cai", {"才", "猜", "菜"}}, {"neng", {"能"}}, {"xiang", {"想", "向", "像"}},
        {"kan", {"看", "刊"}}, {"zuo", {"做", "作", "坐"}}, {"yong", {"用", "永"}},
        {"li", {"里", "理", "力", "黎"}}, {"man", {"满", "慢", "曼"}},
        {"xue", {"学", "雪", "血"}}, {"si", {"四", "思", "死"}},
    };
    return kMap;
}

} // namespace

using detail::boundary_inside;
using detail::count_fuzzy_syl_mismatches;
using detail::extract_full_syllables;
using detail::fuzzy_canonical_with_ln;
using detail::get_lexicon_mutex;
using detail::is_extended_hanzi_cp;
using detail::is_rich_proper_src;
using detail::is_single_or_incomplete_py_tok;
using detail::span_word_quality;
using detail::starts_with_at;
using detail::strip_ws;
using detail::syls_exact_match_slice;

void LexiconDB::build_shuangpin_typo_maps() {
    sp_typo_microsoft_.clear();
    sp_typo_xiaohe_.clear();
    sp_typo_ziranma_.clear();
    if (syl_set_.empty()) return;

    static const std::unordered_map<char, std::string> kAdjAlpha = {
        {'q', "wa"}, {'w', "qesa"}, {'e', "wrsd"}, {'r', "etdf"}, {'t', "ryfg"},
        {'y', "tugh"}, {'u', "yihj"}, {'i', "uojk"}, {'o', "ipkl"}, {'p', "ol"},
        {'a', "qwsz"}, {'s', "qwedxza"}, {'d', "wersfcx"}, {'f', "ertdgcv"},
        {'g', "rtyfhvb"}, {'h', "tyugjbn"}, {'j', "yuihknm"}, {'k', "uiojlm"},
        {'l', "iopk"}, {'z', "asx"}, {'x', "zsdc"}, {'c', "xdfv"}, {'v', "cfgb"},
        {'b', "vghn"}, {'n', "bhjm"}, {'m', "njk"},
    };
    static const std::unordered_map<char, std::string> kAdjMs = {
        {'q', "wa"}, {'w', "qesa"}, {'e', "wrsd"}, {'r', "etdf"}, {'t', "ryfg"},
        {'y', "tugh"}, {'u', "yihj"}, {'i', "uojk"}, {'o', "ipkl"}, {'p', "ol;"},
        {'a', "qwsz"}, {'s', "qwedxza"}, {'d', "wersfcx"}, {'f', "ertdgcv"},
        {'g', "rtyfhvb"}, {'h', "tyugjbn"}, {'j', "yuihknm"}, {'k', "uiojlm"},
        {'l', "iopk;"}, {';', "pl"}, {'z', "asx"}, {'x', "zsdc"}, {'c', "xdfv"},
        {'v', "cfgb"}, {'b', "vghn"}, {'n', "bhjm"}, {'m', "njk"},
    };
    static const std::unordered_map<char, std::string> kInitials = {
        {'b',"b"}, {'p',"p"}, {'m',"m"}, {'f',"f"}, {'d',"d"}, {'t',"t"},
        {'n',"n"}, {'l',"l"}, {'g',"g"}, {'k',"k"}, {'h',"h"}, {'j',"j"},
        {'q',"q"}, {'x',"x"}, {'r',"r"}, {'z',"z"}, {'c',"c"}, {'s',"s"},
        {'y',"y"}, {'w',"w"}, {'v',"zh"}, {'i',"ch"}, {'u',"sh"},
    };

    struct SchemeSpec {
        bool is_microsoft;
        std::unordered_map<char, std::vector<std::string>> finals;
        std::unordered_map<std::string, std::string> zeros;
        std::unordered_map<std::string, std::vector<std::pair<std::string, double>>> *out;
    };

    std::vector<SchemeSpec> specs = {
        {
            true,
            {
                {'a',{"a"}}, {'b',{"ou"}}, {'c',{"iao"}}, {'d',{"iang","uang"}},
                {'e',{"e"}}, {'f',{"en"}}, {'g',{"eng"}}, {'h',{"ang"}},
                {'i',{"i"}}, {'j',{"an"}}, {'k',{"ao"}}, {'l',{"ai"}},
                {'m',{"ian"}}, {'n',{"in"}}, {'o',{"uo","o"}}, {'p',{"un"}},
                {'q',{"iu"}}, {'r',{"uan","er"}}, {'s',{"iong","ong"}},
                {'t',{"ve","ue"}}, {'u',{"u"}}, {'v',{"ui","ve","ue"}},
                {'w',{"ia","ua"}}, {'x',{"ie"}}, {'y',{"v","uai"}},
                {'z',{"ei"}}, {';',{"ing"}},
            },
            {
                {"oa","a"},{"aa","a"},{"ol","ai"},{"al","ai"},{"ai","ai"},
                {"oj","an"},{"aj","an"},{"an","an"},{"oh","ang"},{"ah","ang"},
                {"ok","ao"},{"ak","ao"},{"ao","ao"},{"oe","e"},{"ee","e"},
                {"oz","ei"},{"ez","ei"},{"ei","ei"},{"of","en"},{"ef","en"},{"en","en"},
                {"og","eng"},{"eg","eng"},{"or","er"},{"er","er"},{"oo","o"},
                {"ob","ou"},{"ou","ou"},
            },
            &sp_typo_microsoft_
        },
        {
            false,
            {
                {'a',{"a"}}, {'b',{"in"}}, {'c',{"ao"}}, {'d',{"ai"}},
                {'e',{"e"}}, {'f',{"en"}}, {'g',{"eng"}}, {'h',{"ang"}},
                {'i',{"i"}}, {'j',{"an"}}, {'k',{"ing","uai"}}, {'l',{"iang","uang"}},
                {'m',{"ian"}}, {'n',{"iao"}}, {'o',{"uo","o"}}, {'p',{"ie"}},
                {'q',{"iu"}}, {'r',{"uan"}}, {'s',{"iong","ong"}},
                {'t',{"ve","ue"}}, {'u',{"u"}}, {'v',{"v","ui"}},
                {'w',{"ei"}}, {'x',{"ia","ua"}}, {'y',{"un"}}, {'z',{"ou"}},
            },
            {
                {"aa","a"},{"oa","a"},{"ah","ang"},{"oh","ang"},{"ai","ai"},{"od","ai"},
                {"an","an"},{"oj","an"},{"ao","ao"},{"oc","ao"},{"ee","e"},{"oe","e"},
                {"eg","eng"},{"og","eng"},{"ei","ei"},{"ow","ei"},{"en","en"},{"of","en"},
                {"er","er"},{"or","er"},{"oo","o"},{"ou","ou"},{"oz","ou"},
            },
            &sp_typo_xiaohe_
        },
        {
            false,
            {
                {'a',{"a"}}, {'b',{"ou"}}, {'c',{"iao"}}, {'d',{"iang","uang"}},
                {'e',{"e"}}, {'f',{"en"}}, {'g',{"eng"}}, {'h',{"ang"}},
                {'i',{"i"}}, {'j',{"an"}}, {'k',{"ao"}}, {'l',{"ai"}},
                {'m',{"ian"}}, {'n',{"in"}}, {'o',{"uo","o"}}, {'p',{"un"}},
                {'q',{"iu"}}, {'r',{"uan","er"}}, {'s',{"iong","ong"}},
                {'t',{"ve","ue"}}, {'u',{"u"}}, {'v',{"v","ui"}},
                {'w',{"ia","ua"}}, {'x',{"ie"}}, {'y',{"ing","uai"}}, {'z',{"ei"}},
            },
            {
                {"aa","a"},{"oa","a"},{"ah","ang"},{"oh","ang"},{"ai","ai"},{"ol","ai"},
                {"an","an"},{"oj","an"},{"ao","ao"},{"ok","ao"},{"ee","e"},{"oe","e"},
                {"eg","eng"},{"og","eng"},{"ei","ei"},{"oz","ei"},{"en","en"},{"of","en"},
                {"er","er"},{"or","er"},{"oo","o"},{"ou","ou"},{"ob","ou"},
            },
            &sp_typo_ziranma_
        },
    };

    for (const auto &spec : specs) {
        const auto &adj = spec.is_microsoft ? kAdjMs : kAdjAlpha;
        auto decode_pair = [&](char c1, char c2) -> std::string {
            std::string pair;
            pair.push_back(c1);
            pair.push_back(c2);
            auto zit = spec.zeros.find(pair);
            if (zit != spec.zeros.end() && syl_set_.count(zit->second)) {
                return zit->second;
            }
            const bool is_jqxy = (c1 == 'j' || c1 == 'q' || c1 == 'x' || c1 == 'y');
            if (is_jqxy && c2 == 'y' && spec.is_microsoft) {
                std::string cand = std::string(1, c1) + "u";
                if (syl_set_.count(cand)) return cand;
            }
            if (is_jqxy && c2 == 'v' && !spec.is_microsoft) {
                std::string cand = std::string(1, c1) + "u";
                if (syl_set_.count(cand)) return cand;
            }
            auto iit = kInitials.find(c1);
            auto fit = spec.finals.find(c2);
            if (iit != kInitials.end() && fit != spec.finals.end()) {
                for (const auto &fin : fit->second) {
                    std::string cand = iit->second + fin;
                    if (syl_set_.count(cand)) return cand;
                }
            }
            return {};
        };

        std::unordered_map<std::string, std::vector<std::string>> syl_to_codes;
        const std::string keys = spec.is_microsoft
            ? "abcdefghijklmnopqrstuvwxyz;"
            : "abcdefghijklmnopqrstuvwxyz";
        for (char c1 : std::string("abcdefghijklmnopqrstuvwxyz")) {
            for (char c2 : keys) {
                std::string syl = decode_pair(c1, c2);
                if (!syl.empty()) {
                    std::string code;
                    code.push_back(c1);
                    code.push_back(c2);
                    syl_to_codes[syl].push_back(std::move(code));
                }
            }
        }

        for (const auto &[true_syl, codes] : syl_to_codes) {
            std::unordered_map<std::string, double> nbs;
            auto record = [&](char m1, char m2, double pen) {
                std::string dec = decode_pair(m1, m2);
                if (!dec.empty()) {
                    if (dec != true_syl) {
                        auto it = nbs.find(dec);
                        if (it == nbs.end() || pen < it->second) nbs[dec] = pen;
                    }
                } else if (m1 >= 'a' && m1 <= 'z' && m2 >= 'a' && m2 <= 'z') {
                    std::string raw;
                    raw.push_back(m1);
                    raw.push_back(m2);
                    double raw_pen = pen - 0.10;
                    auto it = nbs.find(raw);
                    if (it == nbs.end() || raw_pen < it->second) nbs[raw] = raw_pen;
                }
            };
            for (const auto &code : codes) {
                char k1 = code[0];
                char k2 = code[1];
                if (auto it1 = adj.find(k1); it1 != adj.end()) {
                    for (char a1 : it1->second) {
                        if (a1 != ';') record(a1, k2, 1.55);
                    }
                }
                if (auto it2 = adj.find(k2); it2 != adj.end()) {
                    for (char a2 : it2->second) {
                        record(k1, a2, 1.55);
                    }
                }
                if (k1 != k2 && k2 != ';') {
                    record(k2, k1, 1.65);
                }
            }
            if (!nbs.empty()) {
                std::vector<std::pair<std::string, double>> vec(nbs.begin(), nbs.end());
                (*spec.out)[true_syl] = std::move(vec);
            }
        }
    }
}

bool LexiconDB::match_pinyin_to_hanzi_fuzzy(const std::string &cand_in,
                                            const std::string &py_raw,
                                            double &out_fuzzy_pen) const {
    out_fuzzy_pen = 0.0;
    std::string cand = strip_ws(cand_in);
    if (cand.empty()) {
        return false;
    }
    auto mu = get_lexicon_mutex(this);
    std::lock_guard<std::recursive_mutex> lock(*mu);

    auto segs = segment_pinyin(py_raw, syl_set_);
    std::vector<std::string> syls;
    if (!extract_full_syllables(segs, syls)) {
        return false;
    }
    auto chars = split_utf8_chars(cand);
    if (chars.size() != syls.size()) {
        return false;
    }

    int fuzzy_count = 0;
    for (size_t i = 0; i < chars.size(); ++i) {
        const auto &readings = get_char_readings(chars[i]);
        if (readings.empty()) {
            return false;
        }
        bool exact_ok = false;
        bool fuzzy_ok = false;
        const std::string target_f = fuzzy_canonical_str(syls[i]);
        const std::string target_ln = fuzzy_canonical_with_ln(syls[i]);
        for (const auto &rd : readings) {
            if (rd == syls[i]) {
                exact_ok = true;
                break;
            }
            if (fuzzy_canonical_str(rd) == target_f ||
                fuzzy_canonical_with_ln(rd) == target_ln) {
                fuzzy_ok = true;
            }
        }
        if (exact_ok) {
            continue;
        }
        if (fuzzy_ok) {
            ++fuzzy_count;
            if (fuzzy_count > 3) {
                return false;
            }
            continue;
        }
        return false;
    }

    if (fuzzy_count == 0) {
        return false;
    }
    out_fuzzy_pen = std::min(4.5, 1.6 * static_cast<double>(fuzzy_count));
    return true;
}

PhoneticMatch LexiconDB::match_pinyin_to_hanzi_typo(const std::string &cand_in,
                                                    const std::string &py_raw,
                                                    int max_typos,
                                                    const std::string &scheme) const {
    max_typos = std::max(0, std::min(max_typos, 8));
    std::string cand = strip_ws(cand_in);
    if (cand.empty()) {
        return {false, 0, 0.0};
    }
    ParsedPinyin pp = parse_py_input(py_raw);
    const std::string &py_clean = pp.py_clean;
    if (py_clean.empty()) {
        return {false, 0, 0.0};
    }

    auto mu = get_lexicon_mutex(this);
    std::lock_guard<std::recursive_mutex> lock(*mu);

    auto cand_chars = split_utf8_chars(cand);
    const size_t n_c = cand_chars.size();
    const size_t n_p = py_clean.size();
    if (n_c == 0) {
        return {false, 0, 0.0};
    }
    for (const auto &ch : cand_chars) {
        uint32_t cp = utf8_first_cp(ch);
        if (!is_hanzi_cp(cp) && !is_extended_hanzi_cp(cp) &&
            !is_ascii_alnum_cp(cp) && char_pinyin_.find(ch) == char_pinyin_.end()) {
            return {false, 0, 0.0};
        }
    }

    struct StateVal {
        int8_t status = -1; // -1 = unvisited, 0 = impossible, 1 = ok
        int abbrevs = 0;
        double typo_cost = 0.0;
    };

    auto run_typo_dp = [&](bool allow_abbrev) -> StateVal {
        const size_t t_dim = static_cast<size_t>(max_typos + 1);
        const size_t p_stride = t_dim;
        const size_t c_stride = (n_p + 1) * p_stride;
        std::vector<StateVal> memo((n_c + 1) * c_stride);

        auto dp = [&](auto &self, size_t ci, size_t pi, int used) -> StateVal {
            StateVal &cell = memo[ci * c_stride + pi * p_stride + used];
            if (cell.status != -1) {
                return cell;
            }
            if (ci == n_c) {
                cell.status = (pi == n_p) ? 1 : 0;
                return cell;
            }
            if (pi >= n_p) {
                cell.status = 0;
                return cell;
            }

            StateVal best;
            best.status = 0;
            auto consider = [&](int abbr, double cost) {
                if (best.status != 1) {
                    best = {1, abbr, cost};
                    return;
                }
                double c_score = cost + 1.2 * abbr;
                double b_score = best.typo_cost + 1.2 * best.abbrevs;
                if (c_score < b_score) {
                    best = {1, abbr, cost};
                }
            };

            const std::string &ch = cand_chars[ci];
            uint32_t cp = utf8_first_cp(ch);
            if (is_ascii_alnum_cp(cp)) {
                char lower_c = static_cast<char>(cp);
                if (lower_c >= 'A' && lower_c <= 'Z') {
                    lower_c = static_cast<char>(lower_c - 'A' + 'a');
                }
                if (py_clean[pi] == lower_c) {
                    auto sub = self(self, ci + 1, pi + 1, used);
                    if (sub.status == 1) {
                        consider(sub.abbrevs, sub.typo_cost);
                    }
                }
                return cell = best;
            }

            const auto &readings = get_char_readings(ch);

            // 1. Exact full syllable matches
            for (const auto &syl : readings) {
                size_t L = syl.size();
                if (pi + L <= n_p && starts_with_at(py_clean, pi, syl)) {
                    if (boundary_inside(pp.boundaries, pi, pi + L)) continue;
                    auto sub = self(self, ci + 1, pi + L, used);
                    if (sub.status == 1) {
                        consider(sub.abbrevs, sub.typo_cost);
                    }
                }
            }

            // 2. Valid-syllable typo neighbors (Quanpin + active Shuangpin scheme 1-key neighbors)
            if (used < max_typos) {
                const std::unordered_map<std::string,
                    std::vector<std::pair<std::string, double>>> *sp_map = nullptr;
                if (scheme == "microsoft" || scheme == "sogou") {
                    sp_map = &sp_typo_microsoft_;
                } else if (scheme == "xiaohe" || scheme == "moqi") {
                    sp_map = &sp_typo_xiaohe_;
                } else if (scheme == "ziranma") {
                    sp_map = &sp_typo_ziranma_;
                }

                std::unordered_map<std::string, double> best_nb;
                for (const auto &syl : readings) {
                    auto it = reverse_typo_by_true_.find(syl);
                    if (it != reverse_typo_by_true_.end()) {
                        for (const auto &[nb_syl, pen] : it->second) {
                            auto prev_it = best_nb.find(nb_syl);
                            if (prev_it == best_nb.end() || pen < prev_it->second) {
                                best_nb[nb_syl] = pen;
                            }
                        }
                    }
                    if (sp_map) {
                        auto sit = sp_map->find(syl);
                        if (sit != sp_map->end()) {
                            for (const auto &[nb_syl, pen] : sit->second) {
                                auto prev_it = best_nb.find(nb_syl);
                                if (prev_it == best_nb.end() || pen < prev_it->second) {
                                    best_nb[nb_syl] = pen;
                                }
                            }
                        }
                    }
                }
                for (const auto &[nb_syl, pen] : best_nb) {
                    size_t L = nb_syl.size();
                    if (pi + L <= n_p && starts_with_at(py_clean, pi, nb_syl)) {
                        if (boundary_inside(pp.boundaries, pi, pi + L)) continue;
                        auto sub = self(self, ci + 1, pi + L, used + 1);
                        if (sub.status == 1) {
                            consider(sub.abbrevs, sub.typo_cost + pen);
                        }
                    }
                }
            }

            // 3. Jianpin abbreviations
            if (allow_abbrev) {
                std::vector<std::string> tried;
                for (const auto &syl : readings) {
                    if (syl.empty()) continue;
                    std::vector<std::string> cands_abbr = {syl.substr(0, 1)};
                    if (syl.size() >= 2 &&
                        (syl.compare(0, 2, "zh") == 0 ||
                         syl.compare(0, 2, "ch") == 0 ||
                         syl.compare(0, 2, "sh") == 0)) {
                        cands_abbr.push_back(syl.substr(0, 2));
                    }
                    for (const auto &ab : cands_abbr) {
                        if (std::find(tried.begin(), tried.end(), ab) !=
                            tried.end()) {
                            continue;
                        }
                        tried.push_back(ab);
                        size_t L = ab.size();
                        if (pi + L <= n_p && starts_with_at(py_clean, pi, ab)) {
                            if (boundary_inside(pp.boundaries, pi, pi + L)) {
                                continue;
                            }
                            auto sub = self(self, ci + 1, pi + L, used);
                            if (sub.status == 1) {
                                consider(sub.abbrevs + 1, sub.typo_cost);
                            }
                        }
                    }
                }
            }

            return cell = best;
        };

        return dp(dp, 0, 0, 0);
    };

    StateVal full_res = run_typo_dp(false);
    if (full_res.status == 1) {
        return {true, full_res.abbrevs, full_res.typo_cost};
    }

    auto segs = segment_pinyin(py_raw, syl_set_);
    bool has_single = std::any_of(segs.begin(), segs.end(), is_single_or_incomplete_py_tok);
    if (has_single || n_c == n_p) {
        StateVal ab_res = run_typo_dp(true);
        if (ab_res.status == 1) {
            return {true, ab_res.abbrevs, ab_res.typo_cost};
        }
    }
    return {false, 0, 0.0};
}

std::vector<RecallItem>
LexiconDB::recall(const std::string &py_raw,
                  const std::vector<std::string> &seg_tokens,
                  int max_cands) const {
    if (max_cands <= 0) {
        return {};
    }
    auto mu = get_lexicon_mutex(this);
    std::lock_guard<std::recursive_mutex> lock(*mu);
    if (!db_) {
        return {};
    }
    ParsedPinyin pp = parse_py_input(py_raw);
    const std::string &py_clean = pp.py_clean;
    if (py_clean.empty()) {
        return {};
    }

    bool has_single = false;
    for (const auto &t : seg_tokens) {
        if (is_single_or_incomplete_py_tok(t)) {
            has_single = true;
            break;
        }
    }

    std::unordered_map<std::string, RecallItem> recalls;
    auto add_item = [&](const std::string &word, double boost, double f_pen,
                        int n_abbr, const std::string &src) {
        double eff = boost - f_pen - 1.2 * n_abbr;
        auto it = recalls.find(word);
        if (it == recalls.end() ||
            eff > (it->second.boost - it->second.fuzzy_penalty -
                   1.2 * it->second.n_abbrevs)) {
            recalls[word] = RecallItem{word, boost, f_pen, n_abbr, src};
        }
    };

    auto exact_hits = query_table(stmt_exact_, py_clean);
    const size_t n_exact = exact_hits.size();
    for (const auto &h : exact_hits) {
        if (!pp.boundaries.empty() &&
            !check_syls_boundaries(h.syls, pp.boundaries)) {
            continue;
        }
        double eff_b = effective_exact_boost(h.word, h.boost, h.src, n_exact);
        add_item(h.word, eff_b, 0.0, 0, h.src);
    }

    bool all_alpha =
        std::all_of(py_clean.begin(), py_clean.end(),
                    [](char c) { return c >= 'a' && c <= 'z'; });
    if (py_clean.size() >= 2 && py_clean.size() <= 10 && all_alpha) {
        bool no_vowels = std::none_of(py_clean.begin(), py_clean.end(), [](char c) {
            return c == 'a' || c == 'e' || c == 'i' || c == 'o' || c == 'u';
        });
        if (has_single || no_vowels || n_exact < 3) {
            for (const auto &h : query_table(stmt_jianpin_, py_clean)) {
                if (jianpin_of_syls(h.word, h.syls) == py_clean) {
                    auto chars = split_utf8_chars(h.word);
                    add_item(h.word, h.boost, 0.0, static_cast<int>(chars.size()),
                             h.src);
                }
            }
        }
    }

    struct FuzzyQuery {
        std::string q;
        double pen;
        bool check_fuzzy_map;
    };
    std::vector<FuzzyQuery> fqs;
    fqs.push_back({py_clean, 2.5, true});
    std::string f_canon = fuzzy_canonical_str(py_clean);
    if (f_canon != py_clean) {
        fqs.push_back({f_canon, 2.5, true});
    }
    auto ends_an_en_in = [](const std::string &s) {
        if (s.size() < 2) return false;
        std::string tail = s.substr(s.size() - 2);
        return tail == "an" || tail == "en" || tail == "in";
    };
    if (py_clean.size() >= 4 && ends_an_en_in(py_clean)) {
        fqs.push_back({py_clean + "g", 2.4, false});
    }
    if (py_clean.size() >= 5) {
        std::string p_trim = py_clean.substr(0, py_clean.size() - 1);
        fqs.push_back({p_trim, 2.6, true});
        if (ends_an_en_in(p_trim)) {
            fqs.push_back({p_trim + "g", 2.6, false});
        }
    }
    if (n_exact == 0 && py_clean.size() >= 6) {
        size_t offset = 0;
        for (const auto &tok : seg_tokens) {
            if (tok.size() == 6 && tok.rfind("<py:", 0) == 0 && tok.back() == '>') {
                if (offset > 0 && offset < py_clean.size()) {
                    fqs.push_back(
                        {py_clean.substr(0, offset) + py_clean.substr(offset + 1),
                         2.8, true});
                }
                offset += 1;
            } else if (tok.rfind("<py:", 0) == 0 && tok.back() == '>') {
                offset += tok.size() - 5;
            } else {
                offset += tok.size();
            }
        }
    }

    std::unordered_set<std::string> seen_fq;
    for (const auto &fq : fqs) {
        if (fq.q.empty() || !seen_fq.insert(fq.q).second) {
            continue;
        }
        for (const auto &h : query_table(stmt_exact_, fq.q)) {
            if (!recalls.count(h.word)) {
                add_item(h.word, h.boost, fq.pen, 0, h.src);
            }
        }
        if (fq.check_fuzzy_map) {
            for (const auto &h : query_table(stmt_fuzzy_, fq.q)) {
                if (!recalls.count(h.word)) {
                    add_item(h.word, h.boost, fq.pen, 0, h.src);
                }
            }
        }
    }

    // Long-text sub-span & fuzzy DAG composer when full-string exact recall is sparse
    if (n_exact < 2) {
        std::vector<std::string> full_syls;
        if (extract_full_syllables(seg_tokens, full_syls) &&
            full_syls.size() >= 4 && full_syls.size() <= 24) {
            auto dag_items = compose_long_text_dag(full_syls, 5);
            for (const auto &di : dag_items) {
                add_item(di.word, di.boost, di.fuzzy_penalty, di.n_abbrevs,
                         di.source);
            }
        }
    }

    std::vector<RecallItem> ranked;
    ranked.reserve(recalls.size());
    for (auto &[_, it] : recalls) {
        ranked.push_back(std::move(it));
    }
    std::sort(ranked.begin(), ranked.end(), [](const RecallItem &a,
                                               const RecallItem &b) {
        double sa = a.boost - a.fuzzy_penalty - 1.2 * a.n_abbrevs;
        double sb = b.boost - b.fuzzy_penalty - 1.2 * b.n_abbrevs;
        return sa > sb;
    });
    if (static_cast<int>(ranked.size()) > max_cands) {
        ranked.resize(static_cast<size_t>(max_cands));
    }
    return ranked;
}

std::vector<RecallItem> LexiconDB::compose_long_text_dag(
    const std::vector<std::string> &syls, int max_results) const {
    const size_t n = syls.size();
    if (n < 4 || n > 24 || max_results <= 0 || !db_) {
        return {};
    }

    constexpr size_t kBeamK = 6;
    constexpr double kStepPenalty = 1.8;

    struct SpanEdge {
        std::string word;
        double edge_score = 0.0;
        double fuzzy_pen = 0.0;
        bool is_multi = false;
    };

    struct BeamNode {
        std::string text;
        double score = 0.0;
        double fuzzy_pen = 0.0;
        int multi_char_spans = 0;
    };

    std::vector<std::vector<BeamNode>> dp(n + 1);
    dp[0].push_back({"", 0.0, 0.0, 0});

    for (size_t j = 1; j <= n; ++j) {
        const size_t max_len = std::min<size_t>(6, j);
        std::unordered_map<std::string, BeamNode> next_by_text;

        for (size_t len = 1; len <= max_len; ++len) {
            const size_t i = j - len;
            if (dp[i].empty()) {
                continue;
            }

            std::vector<SpanEdge> edges;
            if (len == 1) {
                const std::string &syl = syls[i];
                std::unordered_set<std::string> seen_ch;
                auto push_ch = [&](const std::string &ch) {
                    if (ch.empty() || !seen_ch.insert(ch).second) return;
                    const double idx = static_cast<double>(edges.size());
                    edges.push_back({ch, 0.45 - 0.12 * idx - kStepPenalty, 0.0, false});
                };

                if (stmt_exact_) {
                    for (const auto &h : query_table(stmt_exact_, syl)) {
                        if (h.syls.size() == 1 && h.syls[0] == syl) {
                            push_ch(h.word);
                            if (edges.size() >= 3) break;
                        }
                    }
                }
                if (edges.size() < 3) {
                    auto it = top_single_chars_.find(syl);
                    if (it != top_single_chars_.end()) {
                        for (const auto &ch : it->second) {
                            push_ch(ch);
                            if (edges.size() >= 3) break;
                        }
                    }
                }
                if (edges.size() < 3) {
                    const auto &cmap = common_single_chars_table();
                    auto cit = cmap.find(syl);
                    if (cit != cmap.end()) {
                        for (const auto &ch : cit->second) {
                            push_ch(ch);
                            if (edges.size() >= 3) break;
                        }
                    }
                }
            } else {
                std::string py_span;
                for (size_t k = i; k < j; ++k) {
                    py_span += syls[k];
                }

                std::unordered_set<std::string> seen_words;
                std::vector<RawLexEntry> exact_valid;
                if (stmt_exact_) {
                    auto rows = query_table(stmt_exact_, py_span);
                    for (auto &h : rows) {
                        bool ok = h.syls.empty()
                                      ? (split_utf8_chars(h.word).size() == len)
                                      : syls_exact_match_slice(h.syls, syls, i, len);
                        if (ok) {
                            exact_valid.push_back(std::move(h));
                        }
                    }
                }
                const size_t n_exact_valid = exact_valid.size();
                for (const auto &h : exact_valid) {
                    if (!seen_words.insert(h.word).second) continue;
                    double q = span_word_quality(h.boost, h.src);
                    double proper_bonus =
                        (len >= 3 ? static_cast<double>(len - 2) * 1.4 : 0.0) +
                        (len >= 3 && is_rich_proper_src(h.src) &&
                                 n_exact_valid <= 3
                             ? 1.0
                             : 0.0);
                    double esc = static_cast<double>(len) * q + proper_bonus -
                                 kStepPenalty;
                    edges.push_back({h.word, esc, 0.0, true});
                }

                // Fuzzy span fallback (zh/z, ch/c, sh/s, an/ang, en/eng, in/ing)
                if ((edges.empty() || (len >= 3 && edges.size() < 2)) &&
                    stmt_fuzzy_) {
                    std::string fkey = fuzzy_canonical_str(py_span);
                    auto frows = query_table(stmt_fuzzy_, fkey);
                    for (const auto &h : frows) {
                        if (seen_words.count(h.word)) continue;
                        int mm = count_fuzzy_syl_mismatches(h.syls, syls, i, len,
                                                            false);
                        if (mm <= 0 || mm > 2) continue;
                        seen_words.insert(h.word);
                        double q = span_word_quality(h.boost, h.src);
                        double proper_bonus =
                            (len >= 3 ? static_cast<double>(len - 2) * 1.4 : 0.0) +
                            (len >= 3 && is_rich_proper_src(h.src) ? 0.8 : 0.0);
                        double fpen = 1.8 * static_cast<double>(mm);
                        double esc = static_cast<double>(len) * q +
                                     proper_bonus - kStepPenalty - fpen;
                        edges.push_back({h.word, esc, fpen, true});
                    }
                }

                // Single-position l/n initial flip fallback when span has no hits
                if (edges.empty() && len <= 4 && (stmt_exact_ || stmt_fuzzy_)) {
                    for (size_t pos = 0; pos < len; ++pos) {
                        const std::string &orig = syls[i + pos];
                        if (orig.empty() || (orig[0] != 'l' && orig[0] != 'n')) {
                            continue;
                        }
                        std::string alt_syl = orig;
                        alt_syl[0] = (orig[0] == 'l') ? 'n' : 'l';
                        if (!syl_set_.empty() && !syl_set_.count(alt_syl)) {
                            continue;
                        }
                        std::vector<std::string> alt_slice(syls.begin() + static_cast<ptrdiff_t>(i),
                                                           syls.begin() + static_cast<ptrdiff_t>(j));
                        alt_slice[pos] = alt_syl;
                        std::string alt_py;
                        for (const auto &s : alt_slice) alt_py += s;

                        auto ingest_alt = [&](const std::vector<RawLexEntry> &rows,
                                              bool fuzzy_alt) {
                            for (const auto &h : rows) {
                                if (seen_words.count(h.word)) continue;
                                int mm = count_fuzzy_syl_mismatches(h.syls, syls, i,
                                                                    len, true);
                                if (mm <= 0 || mm > 2) continue;
                                seen_words.insert(h.word);
                                double q = span_word_quality(h.boost, h.src);
                                double proper_bonus =
                                    (len >= 3 ? static_cast<double>(len - 2) * 1.4 : 0.0) +
                                    (len >= 3 && is_rich_proper_src(h.src) ? 0.8 : 0.0);
                                double fpen = (fuzzy_alt ? 2.1 : 1.9) *
                                              static_cast<double>(mm);
                                double esc = static_cast<double>(len) * q +
                                             proper_bonus - kStepPenalty - fpen;
                                edges.push_back({h.word, esc, fpen, true});
                            }
                        };

                        if (stmt_exact_) {
                            ingest_alt(query_table(stmt_exact_, alt_py), false);
                        }
                        if (edges.empty() && stmt_fuzzy_) {
                            ingest_alt(query_table(stmt_fuzzy_,
                                                   fuzzy_canonical_str(alt_py)),
                                       true);
                        }
                    }
                }

                std::sort(edges.begin(), edges.end(),
                          [](const SpanEdge &a, const SpanEdge &b) {
                              return a.edge_score > b.edge_score;
                          });
                if (edges.size() > kBeamK) {
                    edges.resize(kBeamK);
                }
            }

            for (const auto &edge : edges) {
                for (const auto &prev : dp[i]) {
                    std::string next_text = prev.text + edge.word;
                    double next_score = prev.score + edge.edge_score;
                    double next_fpen = prev.fuzzy_pen + edge.fuzzy_pen;
                    int next_multi = prev.multi_char_spans + (edge.is_multi ? 1 : 0);
                    auto it = next_by_text.find(next_text);
                    if (it == next_by_text.end() || next_score > it->second.score) {
                        next_by_text[next_text] = {
                            std::move(next_text), next_score, next_fpen, next_multi};
                    }
                }
            }
        }

        std::vector<BeamNode> beam;
        beam.reserve(next_by_text.size());
        for (auto &[_, bn] : next_by_text) {
            beam.push_back(std::move(bn));
        }
        std::sort(beam.begin(), beam.end(),
                  [](const BeamNode &a, const BeamNode &b) {
                      return a.score > b.score;
                  });
        if (beam.size() > kBeamK) {
            beam.resize(kBeamK);
        }
        dp[j] = std::move(beam);
    }

    std::vector<std::string> seg_toks;
    seg_toks.reserve(n);
    for (const auto &s : syls) {
        seg_toks.push_back("<py:" + s + ">");
    }

    std::vector<RecallItem> out;
    for (const auto &bn : dp[n]) {
        if (bn.multi_char_spans <= 0 || bn.text.empty()) {
            continue;
        }
        double sub_b = lookup_subspan_boost(bn.text, seg_toks);
        double capped_fpen = std::min(4.5, bn.fuzzy_pen);
        out.push_back(RecallItem{
            bn.text,
            sub_b,
            capped_fpen,
            0,
            capped_fpen > 0.0 ? "dag_fuzzy" : "dag_lexicon",
        });
        if (static_cast<int>(out.size()) >= max_results) {
            break;
        }
    }
    return out;
}

} // namespace qwen_pinyin
