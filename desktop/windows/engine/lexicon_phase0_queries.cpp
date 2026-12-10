#include "engine/lexicon_phase0.hpp"
#include "engine/lexicon_phase0_internal.hpp"

#include <algorithm>
#include <cmath>
#include <unordered_map>

#include "common/utf8_win.hpp"

namespace nexime::engine {

using namespace lexicon_detail;

std::vector<LexiconPhase0::SpanWord> LexiconPhase0::get_span_words(
    const std::vector<std::string> &syls,
    bool is_shuangpin,
    size_t max_n) const {
    std::vector<SpanWord> out;
    if ((!base_db_ && !ext_db_) || syls.size() < 2 || max_n == 0) return out;

    std::string py_span = join_strings(syls, "");
    if (!is_ascii_lower_alpha(py_span)) return out;
    std::string expected_syl_str = join_strings(syls, " ");

    std::unordered_map<std::string, SpanWord> by_word;

    // 1. Primary normative Rime-ice base_words corpus frequencies
    if (stmt_base_exact_) {
        auto base_rows = run_base_exact(db_mu_, stmt_base_exact_, py_span);
        for (const auto &b : base_rows) {
            if (is_shuangpin) {
                if (b.syls != expected_syl_str) continue;
            } else {
                auto b_syls = split_by_char(b.syls, ' ');
                if (b_syls.size() < 2) continue;
            }
            size_t word_chars = util::utf8_codepoint_count(b.word);
            double log_w = std::log10(std::max(1.0, b.weight));
            double quality = 2.75 + log_w * 0.62 + (word_chars >= 3 ? static_cast<double>(word_chars - 2) * 0.60 : 0.0);
            by_word[b.word] = SpanWord{b.word, quality, "rime_base"};
        }
    }

    // 2. Extended lexicon (pinyin_lexicon.sqlite)
    if (stmt_ext_exact_) {
        auto rows = run_ext_single(db_mu_, stmt_ext_exact_, py_span);
        for (const auto &r : rows) {
            if (by_word.count(r.word)) continue;
            if (is_shuangpin) {
                if (r.syls != expected_syl_str) continue;
            } else {
                auto r_syls = split_by_char(r.syls, ' ');
                if (r_syls.size() < 2) continue;
            }
            double q = calibrated_ext_quality(r.word, r.boost, r.syls, r.src);
            by_word[r.word] = SpanWord{r.word, q, r.src};
        }
    }

    out.reserve(by_word.size());
    for (auto &[_, sw] : by_word) {
        out.push_back(std::move(sw));
    }
    std::sort(out.begin(), out.end(), [](const SpanWord &a, const SpanWord &b) {
        return a.quality > b.quality;
    });
    if (out.size() > max_n) out.resize(max_n);
    return out;
}

std::vector<LexiconPhase0::SpanWord> LexiconPhase0::get_fuzzy_span_words(
    const std::vector<std::string> &syls,
    bool is_shuangpin,
    size_t max_n) const {
    std::vector<SpanWord> out;
    if ((!base_db_ && !ext_db_) || syls.size() < 2 || max_n == 0) return out;

    std::string py_span = join_strings(syls, "");
    if (!is_ascii_lower_alpha(py_span)) return out;

    std::unordered_map<std::string, SpanWord> by_word;
    auto add_candidate = [&by_word](SpanWord sw) {
        auto it = by_word.find(sw.word);
        if (it == by_word.end() || sw.quality > it->second.quality) {
            by_word[sw.word] = std::move(sw);
        }
    };

    // 1. Standard zh/z, ch/c, sh/s, an/ang, en/eng, in/ing, lve/lue, nve/nue fuzzy lookup
    if (stmt_ext_fuzzy_) {
        std::string fkey = fuzzy_canonical_key(py_span);
        auto rows = run_ext_single(db_mu_, stmt_ext_fuzzy_, fkey);
        for (const auto &r : rows) {
            auto r_syls = split_by_char(r.syls, ' ');
            int mm = count_fuzzy_syl_mismatches(r_syls, syls, false);
            if (mm <= 0 || mm > 2) continue;
            double base_q = calibrated_ext_quality(r.word, r.boost, r.syls, r.src);
            add_candidate(SpanWord{r.word, base_q - 0.75 * static_cast<double>(mm), "lexicon_fuzzy"});
        }
    }

    // 2. Single-position l/n initial swap fallback
    if (by_word.empty() && syls.size() <= 4) {
        const auto &valid = valid_syllables();
        for (size_t pos = 0; pos < syls.size(); ++pos) {
            const auto &orig = syls[pos];
            if (orig.empty() || (orig[0] != 'l' && orig[0] != 'n')) continue;
            std::string alt_syl = orig;
            alt_syl[0] = (orig[0] == 'l') ? 'n' : 'l';
            if (!valid.count(alt_syl)) continue;

            std::vector<std::string> alt_slice = syls;
            alt_slice[pos] = alt_syl;
            auto alt_exact = get_span_words(alt_slice, is_shuangpin, 8);
            for (const auto &sw : alt_exact) {
                add_candidate(SpanWord{sw.word, sw.quality - 0.95, "lexicon_fuzzy"});
            }
            if (alt_exact.empty() && stmt_ext_fuzzy_) {
                std::string alt_fkey = fuzzy_canonical_key(join_strings(alt_slice, ""));
                auto frows = run_ext_single(db_mu_, stmt_ext_fuzzy_, alt_fkey);
                for (const auto &r : frows) {
                    auto r_syls = split_by_char(r.syls, ' ');
                    int mm = count_fuzzy_syl_mismatches(r_syls, syls, true);
                    if (mm <= 0 || mm > 2) continue;
                    double base_q = calibrated_ext_quality(r.word, r.boost, r.syls, r.src);
                    add_candidate(SpanWord{r.word, base_q - 0.95 * static_cast<double>(mm), "lexicon_fuzzy"});
                }
            }
        }
    }

    out.reserve(by_word.size());
    for (auto &[_, sw] : by_word) {
        out.push_back(std::move(sw));
    }
    std::sort(out.begin(), out.end(), [](const SpanWord &a, const SpanWord &b) {
        return a.quality > b.quality;
    });
    if (out.size() > max_n) out.resize(max_n);
    return out;
}

std::vector<LexiconPhase0::SpanWord> LexiconPhase0::get_trailing_prefix_span_words(
    const std::vector<std::string> &syls,
    size_t max_n) const {
    std::vector<SpanWord> out;
    if ((!stmt_ext_prefix_ && !stmt_base_prefix_) || syls.size() < 2 || max_n == 0) return out;

    std::string py_prefix = join_strings(syls, "");
    if (!is_ascii_lower_alpha(py_prefix)) return out;
    std::string upper = prefix_upper_bound(py_prefix);

    const size_t len = syls.size();
    const std::string &last_init = syls[len - 1];

    auto matches_slice = [&](const std::string &syls_str) -> bool {
        auto r_syls = split_by_char(syls_str, ' ');
        if (r_syls.size() != len) return false;
        for (size_t m = 0; m + 1 < len; ++m) {
            if (r_syls[m] != syls[m]) return false;
        }
        const std::string &tail_syl = r_syls[len - 1];
        if (!starts_with(tail_syl, last_init)) return false;
        if ((last_init == "z" || last_init == "c" || last_init == "s") &&
            starts_with(tail_syl, last_init + "h")) {
            return false;
        }
        return true;
    };

    std::unordered_map<std::string, SpanWord> by_word;

    if (stmt_base_prefix_) {
        auto rows = run_base_prefix(db_mu_, stmt_base_prefix_, py_prefix, upper);
        for (const auto &b : rows) {
            if (!matches_slice(b.syls)) continue;
            size_t word_chars = util::utf8_codepoint_count(b.word);
            double log_w = std::log10(std::max(1.0, b.weight));
            double q = 2.75 + log_w * 0.62 + (word_chars >= 3 ? static_cast<double>(word_chars - 2) * 0.60 : 0.0) - 0.15;
            auto it = by_word.find(b.word);
            if (it == by_word.end() || q > it->second.quality) {
                by_word[b.word] = SpanWord{b.word, q, "rime_base"};
            }
        }
    }

    if (stmt_ext_prefix_) {
        auto rows = run_ext_prefix(db_mu_, stmt_ext_prefix_, py_prefix, upper);
        for (const auto &r : rows) {
            if (by_word.count(r.word)) continue;
            if (!matches_slice(r.syls)) continue;
            double q = calibrated_ext_quality(r.word, r.boost, r.syls, r.src) - 0.15;
            by_word[r.word] = SpanWord{r.word, q, r.src};
        }
    }

    out.reserve(by_word.size());
    for (auto &[_, sw] : by_word) {
        out.push_back(std::move(sw));
    }
    std::sort(out.begin(), out.end(), [](const SpanWord &a, const SpanWord &b) {
        return a.quality > b.quality;
    });
    if (out.size() > max_n) out.resize(max_n);
    return out;
}

std::vector<std::pair<std::string, double>> LexiconPhase0::compose_k_best_dag(
    const std::vector<std::string> &syls,
    bool is_shuangpin,
    bool typo_tolerant,
    std::string_view aux,
    std::string_view schema_id,
    int k) const {
    const size_t n = syls.size();
    if (n < 2 || k <= 0) return {};

    struct BeamNode {
        std::string text;
        double score = 0.0;
        int steps = 0;
    };

    const size_t beam_k = static_cast<size_t>(k);
    std::vector<std::vector<BeamNode>> dp(n + 1);
    dp[0].push_back(BeamNode{"", 0.0, 0});

    const bool tail_incomplete = is_incomplete_syllable(syls[n - 1], is_shuangpin);

    auto get_top_chars = [&](const std::string &syl, size_t limit) -> std::vector<std::pair<std::string, double>> {
        bool incomplete = is_incomplete_syllable(syl, is_shuangpin);
        const std::vector<SingleCharEntry> *src_list = nullptr;
        if (!incomplete) {
            auto it = single_chars_by_py_.find(syl);
            if (it != single_chars_by_py_.end() && !it->second.empty()) {
                src_list = &it->second;
            }
        }
        if (!src_list) {
            auto it = initial_top_chars_.find(syl);
            if (it != initial_top_chars_.end() && !it->second.empty()) {
                src_list = &it->second;
            }
        }
        std::vector<std::pair<std::string, double>> res;
        if (!src_list) return res;

        if (aux.empty()) {
            size_t cnt = std::min(limit, src_list->size());
            res.reserve(cnt);
            for (size_t i = 0; i < cnt; ++i) {
                res.emplace_back((*src_list)[i].ch, (*src_list)[i].weight);
            }
            return res;
        }

        std::vector<std::pair<std::string, double>> matched;
        std::vector<std::pair<std::string, double>> fallback;
        for (const auto &entry : *src_list) {
            bool is_match = matches_single_char_aux(entry.ch, aux, schema_id) ||
                            (aux.size() >= 2 && matches_single_char_aux(entry.ch, aux.substr(0, 1), schema_id));
            if (is_match) {
                matched.emplace_back(entry.ch, entry.weight * 100.0);
                if (matched.size() >= limit) break;
            } else if (fallback.size() < limit) {
                fallback.emplace_back(entry.ch, entry.weight);
            }
        }
        for (auto &m : matched) res.push_back(std::move(m));
        for (auto &f : fallback) {
            if (res.size() >= limit) break;
            res.push_back(std::move(f));
        }
        return res;
    };

    for (size_t j = 1; j <= n; ++j) {
        const size_t max_span = std::min<size_t>(6, j);
        std::unordered_map<std::string, BeamNode> next_by_text;

        for (size_t len = 1; len <= max_span; ++len) {
            const size_t i = j - len;
            const auto &prev_beam = dp[i];
            if (prev_beam.empty()) continue;

            if (len == 1) {
                auto top_chars = get_top_chars(syls[i], beam_k);
                for (size_t c_idx = 0; c_idx < top_chars.size(); ++c_idx) {
                    const auto &[ch, weight] = top_chars[c_idx];
                    double lw = std::min(4.8, std::log10(std::max(0.5, weight)));
                    double edge_score = 1.15 + lw * 0.45 - kDagStepPenalty - static_cast<double>(c_idx) * 0.04;
                    if (!aux.empty() && matches_single_char_aux(ch, aux, schema_id)) {
                        edge_score += 2.2;
                    }
                    for (const auto &prev : prev_beam) {
                        std::string text = prev.text + ch;
                        double score = prev.score + edge_score;
                        auto it = next_by_text.find(text);
                        if (it == next_by_text.end() || score > it->second.score) {
                            next_by_text[text] = BeamNode{std::move(text), score, prev.steps + 1};
                        }
                    }
                }
            } else {
                std::vector<std::string> slice(syls.begin() + static_cast<ptrdiff_t>(i),
                                               syls.begin() + static_cast<ptrdiff_t>(j));
                auto span_words = get_span_words(slice, is_shuangpin, 12);
                if (span_words.empty() && j == n && tail_incomplete && len <= 3) {
                    span_words = get_trailing_prefix_span_words(slice, beam_k);
                }
                if (span_words.empty() && typo_tolerant && aux.empty()) {
                    span_words = get_fuzzy_span_words(slice, is_shuangpin, 6);
                }
                if (span_words.empty()) continue;

                if (!aux.empty()) {
                    std::sort(span_words.begin(), span_words.end(), [&](const SpanWord &a, const SpanWord &b) {
                        double a_bonus = score_multi_char_aux(a.word, aux, schema_id) > 0.0 ? 2.5 : 0.0;
                        double b_bonus = score_multi_char_aux(b.word, aux, schema_id) > 0.0 ? 2.5 : 0.0;
                        return (a.quality + a_bonus) > (b.quality + b_bonus);
                    });
                }
                if (span_words.size() > beam_k) span_words.resize(beam_k);

                for (size_t w_idx = 0; w_idx < span_words.size(); ++w_idx) {
                    const auto &sw = span_words[w_idx];
                    double aux_bonus =
                        (!aux.empty() && score_multi_char_aux(sw.word, aux, schema_id) > 0.0) ? 2.4 : 0.0;
                    double edge_score =
                        static_cast<double>(len) * sw.quality + aux_bonus - kDagStepPenalty - static_cast<double>(w_idx) * 0.03;

                    for (const auto &prev : prev_beam) {
                        std::string text = prev.text + sw.word;
                        double score = prev.score + edge_score;
                        auto it = next_by_text.find(text);
                        if (it == next_by_text.end() || score > it->second.score) {
                            next_by_text[text] = BeamNode{std::move(text), score, prev.steps + 1};
                        }
                    }
                }
            }
        }

        dp[j].reserve(next_by_text.size());
        for (auto &[_, node] : next_by_text) {
            dp[j].push_back(std::move(node));
        }
        std::sort(dp[j].begin(), dp[j].end(), [](const BeamNode &a, const BeamNode &b) {
            return a.score > b.score;
        });
        if (dp[j].size() > beam_k) dp[j].resize(beam_k);
    }

    std::vector<std::pair<std::string, double>> results;
    results.reserve(dp[n].size());
    for (const auto &node : dp[n]) {
        results.emplace_back(node.text, node.score);
    }
    return results;
}

std::vector<proto::CandidateItem> LexiconPhase0::translate(
    const ExpandedInput &exp,
    std::string_view raw_input,
    bool typo_tolerant) const {
    std::string py_clean = !exp.clean_pinyin.empty()
                               ? to_lower_ascii(exp.clean_pinyin)
                               : strip_apostrophes_lower(exp.expanded_pinyin);
    if (!is_ascii_lower_alpha(py_clean)) {
        return {};
    }

    std::vector<std::string> syl_list = !exp.syllables.empty()
                                            ? exp.syllables
                                            : split_by_char(exp.expanded_pinyin, '\'');
    const size_t syl_count = syl_list.size();
    const bool is_shuangpin = exp.is_shuangpin;
    const std::string aux = exp.aux_filter.has_value() ? to_lower_ascii(trim_ascii(*exp.aux_filter)) : std::string{};
    const std::string_view schema_id = exp.schema_id;

    std::unordered_map<std::string, proto::CandidateItem> by_word;
    auto upsert = [&by_word](proto::CandidateItem cand) {
        auto it = by_word.find(cand.text);
        if (it == by_word.end() || cand.score > it->second.score) {
            by_word[cand.text] = std::move(cand);
        }
    };

    // Tier 0: Custom phrase pinning (`microsoft` / `ziranma` / `sogou`)
    if (aux.empty() && !exp.aux_filter.has_value() &&
        (schema_id == "microsoft" || schema_id == "ziranma" || schema_id == "sogou")) {
        std::string raw_key = strip_apostrophes_lower(raw_input);
        auto cp_it = custom_phrases_.find(raw_key);
        if (cp_it != custom_phrases_.end()) {
            for (size_t idx = 0; idx < cp_it->second.size(); ++idx) {
                const std::string &w = cp_it->second[idx];
                if (w.empty()) continue;
                proto::CandidateItem c;
                c.id = "cp_" + std::to_string(idx) + "_" + w;
                c.text = w;
                c.score = 202.0 - static_cast<double>(idx) * 4.0;
                c.source = "custom_phrase";
                c.consumed_syllables = static_cast<int>(syl_count);
                upsert(std::move(c));
            }
        }
    }

    // Tier 1: Single-syllable lookup (including incomplete initial fallback & strict aux filter)
    if (syl_count == 1) {
        const bool incomplete = is_incomplete_syllable(py_clean, is_shuangpin);
        const std::vector<SingleCharEntry> *char_list = nullptr;
        if (!incomplete) {
            auto it = single_chars_by_py_.find(py_clean);
            if (it != single_chars_by_py_.end() && !it->second.empty()) {
                char_list = &it->second;
            }
        }
        const std::vector<SingleCharEntry> *init_list = nullptr;
        if (!char_list) {
            auto it = initial_top_chars_.find(py_clean);
            if (it != initial_top_chars_.end() && !it->second.empty()) {
                init_list = &it->second;
            }
        }
        const auto *active_list = char_list ? char_list : init_list;

        if (!aux.empty()) {
            size_t matched = 0;
            if (active_list) {
                for (const auto &entry : *active_list) {
                    if (matches_single_char_aux(entry.ch, aux, schema_id)) {
                        proto::CandidateItem c;
                        c.id = "sc_aux_" + std::to_string(matched) + "_" + entry.ch;
                        c.text = entry.ch;
                        c.comment = primary_aux_hint(entry.ch, schema_id);
                        c.score = 245.0 - static_cast<double>(matched) * 0.5;
                        c.source = "single_chars";
                        c.consumed_syllables = 1;
                        upsert(std::move(c));
                        ++matched;
                        if (matched >= 120) break;
                    }
                }
            }
            std::vector<proto::CandidateItem> out;
            out.reserve(by_word.size());
            for (auto &[_, c] : by_word) out.push_back(std::move(c));
            std::sort(out.begin(), out.end(), [](const auto &a, const auto &b) {
                return a.score > b.score;
            });
            if (out.size() > 120) out.resize(120);
            return out;
        }

        if (active_list) {
            size_t limit = std::min<size_t>(120, active_list->size());
            for (size_t i = 0; i < limit; ++i) {
                const auto &ch = (*active_list)[i].ch;
                proto::CandidateItem c;
                c.id = std::string(char_list ? "sc_" : "sc_init_") + std::to_string(i) + "_" + ch;
                c.text = ch;
                c.comment = primary_aux_hint(ch, schema_id);
                c.score = 192.0 - static_cast<double>(i) * 0.5;
                c.source = "single_chars";
                c.consumed_syllables = 1;
                upsert(std::move(c));
            }
        }
    }

    // Tier 2: Multi-syllable & Lexicon queries + K-Best DAG
    if (base_db_ || ext_db_) {
        size_t exact_hit_count = 0;

        // Tier 2a: Exact full-span entries (`base_words` + `exact_entries`)
        if (syl_count >= 2) {
            std::vector<SpanWord> full_span_words;
            const bool has_explicit_apos = !is_shuangpin && raw_input.find('\'') != std::string_view::npos;
            if (!has_explicit_apos) {
                full_span_words = get_span_words(syl_list, is_shuangpin, 12);
            } else {
                // Respect explicit apostrophe syllable boundaries in Quanpin (e.g. xi'an)
                std::unordered_map<std::string, SpanWord> span_map;
                if (stmt_base_exact_) {
                    for (const auto &b : run_base_exact(db_mu_, stmt_base_exact_, py_clean)) {
                        if (split_by_char(b.syls, ' ').size() < 2) continue;
                        if (!check_apostrophe_boundaries(b.syls, exp.expanded_pinyin)) continue;
                        size_t wc = util::utf8_codepoint_count(b.word);
                        double q = 2.75 + std::log10(std::max(1.0, b.weight)) * 0.62 +
                                   (wc >= 3 ? static_cast<double>(wc - 2) * 0.60 : 0.0);
                        span_map[b.word] = SpanWord{b.word, q, "rime_base"};
                    }
                }
                if (stmt_ext_exact_) {
                    for (const auto &r : run_ext_single(db_mu_, stmt_ext_exact_, py_clean)) {
                        if (span_map.count(r.word)) continue;
                        if (split_by_char(r.syls, ' ').size() < 2) continue;
                        if (!check_apostrophe_boundaries(r.syls, exp.expanded_pinyin)) continue;
                        span_map[r.word] = SpanWord{
                            r.word, calibrated_ext_quality(r.word, r.boost, r.syls, r.src), r.src};
                    }
                }
                for (auto &[_, sw] : span_map) full_span_words.push_back(std::move(sw));
                std::sort(full_span_words.begin(), full_span_words.end(), [](const SpanWord &a, const SpanWord &b) {
                    return a.quality > b.quality;
                });
                if (full_span_words.size() > 12) full_span_words.resize(12);
            }

            exact_hit_count = full_span_words.size();
            for (size_t i = 0; i < full_span_words.size(); ++i) {
                const auto &sw = full_span_words[i];
                bool is_acg = (sw.src == "moegirl") &&
                              util::utf8_codepoint_count(sw.word) >= 3 &&
                              full_span_words.size() <= 2;
                proto::CandidateItem c;
                c.id = "lex_ex_" + std::to_string(i) + "_" + sw.word;
                c.text = sw.word;
                c.score = 132.0 + sw.quality * 9.0 - static_cast<double>(i) * 0.2;
                c.source = is_acg ? "lexicon_acg" : "sqlite_lexicon";
                c.consumed_syllables = static_cast<int>(syl_count);
                upsert(std::move(c));
            }
        } else if (stmt_ext_exact_) {
            auto exact_rows = run_ext_single(db_mu_, stmt_ext_exact_, py_clean);
            struct ScoredExt {
                ExtRow row;
                double quality = 0.0;
            };
            std::vector<ScoredExt> valid_exact;
            for (auto &r : exact_rows) {
                if (!is_shuangpin && !check_apostrophe_boundaries(r.syls, exp.expanded_pinyin)) {
                    continue;
                }
                if (is_shuangpin) {
                    auto r_syls = split_by_char(r.syls, ' ');
                    if (r_syls.size() != syl_count || !check_apostrophe_boundaries(r.syls, exp.expanded_pinyin)) {
                        continue;
                    }
                }
                double q = calibrated_ext_quality(r.word, r.boost, r.syls, r.src);
                valid_exact.push_back(ScoredExt{std::move(r), q});
            }
            std::sort(valid_exact.begin(), valid_exact.end(), [](const ScoredExt &a, const ScoredExt &b) {
                return a.quality > b.quality;
            });
            exact_hit_count = valid_exact.size();
            for (size_t i = 0; i < valid_exact.size(); ++i) {
                const auto &r = valid_exact[i].row;
                bool is_acg = (r.src == "moegirl") &&
                              util::utf8_codepoint_count(r.word) >= 3 &&
                              valid_exact.size() <= 2;
                proto::CandidateItem c;
                c.id = "lex_ex_" + std::to_string(i) + "_" + r.word;
                c.text = r.word;
                c.score = 132.0 + valid_exact[i].quality * 9.0 - static_cast<double>(i) * 0.2;
                c.source = is_acg ? "lexicon_acg" : "sqlite_lexicon";
                c.consumed_syllables = static_cast<int>(syl_count);
                upsert(std::move(c));
            }
        }

        // Tier 2b: K-Best (K=4) Viterbi / DAG Sentence Composer
        if (syl_count >= 2) {
            auto composed = compose_k_best_dag(syl_list, is_shuangpin, typo_tolerant, aux, schema_id, kViterbiBeamK);
            size_t dag_rank = 0;
            for (const auto &[text, _score] : composed) {
                if (!by_word.count(text)) {
                    proto::CandidateItem c;
                    c.id = "dag_" + std::to_string(dag_rank) + "_" + text;
                    c.text = text;
                    c.score = 146.0 - static_cast<double>(dag_rank) * 3.0;
                    c.source = "sentence_dag";
                    c.consumed_syllables = static_cast<int>(syl_count);
                    upsert(std::move(c));
                }
                ++dag_rank;
            }

            // Tier 2c: Prefix sub-span phrases (k = min(4, sylCount - 1) down to 2)
            size_t prefix_rank = 0;
            size_t max_k = std::min<size_t>(4, syl_count - 1);
            for (size_t k = max_k; k >= 2; --k) {
                std::vector<std::string> prefix_slice(syl_list.begin(), syl_list.begin() + static_cast<ptrdiff_t>(k));
                size_t sub_cap = aux.empty() ? 4 : 8;
                auto sub_words = get_span_words(prefix_slice, is_shuangpin, sub_cap);
                if (sub_words.empty() && k >= 3 && typo_tolerant && aux.empty()) {
                    sub_words = get_fuzzy_span_words(prefix_slice, is_shuangpin, 2);
                }
                for (size_t s_idx = 0; s_idx < sub_words.size(); ++s_idx) {
                    const auto &sw = sub_words[s_idx];
                    if (!by_word.count(sw.word)) {
                        proto::CandidateItem c;
                        c.id = "sub_" + std::to_string(k) + "_" + std::to_string(s_idx) + "_" + sw.word;
                        c.text = sw.word;
                        c.score = 92.0 - static_cast<double>(prefix_rank) * 2.0;
                        c.source = "sqlite_lexicon";
                        c.consumed_syllables = static_cast<int>(k);
                        upsert(std::move(c));
                        ++prefix_rank;
                    }
                }
            }
        }

        // Tier 2d: Jianpin entries
        const bool allow_jianpin =
            (stmt_ext_jianpin_ != nullptr) &&
            aux.empty() &&
            py_clean.size() >= 2 &&
            py_clean.size() <= 10 &&
            py_clean.find_first_of("iuv") == std::string::npos &&
            !(is_shuangpin && syl_count == 1);
        if (allow_jianpin) {
            auto jp_rows = run_ext_single(db_mu_, stmt_ext_jianpin_, py_clean);
            const double base_jp = (exact_hit_count == 0 && syl_count >= 2 && !is_shuangpin) ? 96.0 : 74.0;
            for (size_t i = 0; i < jp_rows.size(); ++i) {
                const auto &r = jp_rows[i];
                bool is_acg = (r.src == "moegirl") && util::utf8_codepoint_count(r.word) >= 3;
                proto::CandidateItem c;
                c.id = "lex_jp_" + std::to_string(i) + "_" + r.word;
                c.text = r.word;
                c.score = base_jp + r.boost * 3.5 - static_cast<double>(i) * 0.1;
                c.source = is_acg ? "lexicon_acg" : "sqlite_lexicon";
                c.consumed_syllables = static_cast<int>(syl_count);
                upsert(std::move(c));
            }
        }

        // Tier 2e: Fuzzy full-string entries
        if (aux.empty() && typo_tolerant && py_clean.size() >= 2 && by_word.size() < 8 && stmt_ext_fuzzy_) {
            std::string fkey = fuzzy_canonical_key(py_clean);
            auto fuzzy_rows = run_ext_single(db_mu_, stmt_ext_fuzzy_, fkey);
            for (size_t i = 0; i < fuzzy_rows.size(); ++i) {
                const auto &r = fuzzy_rows[i];
                if (by_word.count(r.word)) continue;
                if (is_shuangpin) {
                    auto r_syls = split_by_char(r.syls, ' ');
                    if (r_syls.size() != syl_count) continue;
                }
                proto::CandidateItem c;
                c.id = "lex_fz_" + std::to_string(i) + "_" + r.word;
                c.text = r.word;
                c.score = 65.0 + r.boost * 3.0 - static_cast<double>(i) * 0.1;
                c.source = "lexicon_fuzzy";
                c.consumed_syllables = static_cast<int>(syl_count);
                upsert(std::move(c));
            }
        }

        // Tier 2f: Trailing prefix fallback if still empty
        if (aux.empty() && by_word.empty() && !py_clean.empty()) {
            std::string upper = prefix_upper_bound(py_clean);
            if (stmt_ext_prefix_) {
                auto pref_rows = run_ext_prefix(db_mu_, stmt_ext_prefix_, py_clean, upper);
                for (size_t i = 0; i < pref_rows.size(); ++i) {
                    const auto &r = pref_rows[i];
                    proto::CandidateItem c;
                    c.id = "lex_pf_" + std::to_string(i) + "_" + r.word;
                    c.text = r.word;
                    c.score = 55.0 + r.boost * 2.0 - static_cast<double>(i) * 0.1;
                    c.source = "sqlite_lexicon";
                    c.consumed_syllables = static_cast<int>(syl_count);
                    upsert(std::move(c));
                }
            }
            if (by_word.empty() && stmt_base_prefix_) {
                auto pref_rows = run_base_prefix(db_mu_, stmt_base_prefix_, py_clean, upper);
                for (size_t i = 0; i < pref_rows.size(); ++i) {
                    const auto &b = pref_rows[i];
                    proto::CandidateItem c;
                    c.id = "base_pf_" + std::to_string(i) + "_" + b.word;
                    c.text = b.word;
                    c.score = 55.0 + std::log10(std::max(1.0, b.weight)) * 2.0 - static_cast<double>(i) * 0.1;
                    c.source = "sqlite_lexicon";
                    c.consumed_syllables = static_cast<int>(syl_count);
                    upsert(std::move(c));
                }
            }
        }
    }

    // Tier 3: 1st-syllable progressive single-char fallback (`consumed_syllables = 1`)
    if (syl_count >= 2 && !syl_list[0].empty()) {
        const std::string &first_syl = syl_list[0];
        bool first_incomplete = is_incomplete_syllable(first_syl, is_shuangpin);
        const std::vector<SingleCharEntry> *src_list = nullptr;
        if (!first_incomplete) {
            auto it = single_chars_by_py_.find(first_syl);
            if (it != single_chars_by_py_.end() && !it->second.empty()) {
                src_list = &it->second;
            }
        }
        if (!src_list) {
            auto it = initial_top_chars_.find(first_syl);
            if (it != initial_top_chars_.end() && !it->second.empty()) {
                src_list = &it->second;
            }
        }
        if (src_list) {
            size_t scan_limit = aux.empty() ? std::min<size_t>(12, src_list->size()) : src_list->size();
            size_t emitted = 0;
            for (size_t i = 0; i < scan_limit; ++i) {
                const std::string &ch = (*src_list)[i].ch;
                if (!aux.empty() && !matches_single_char_aux(ch, aux, schema_id)) continue;
                if (!by_word.count(ch)) {
                    proto::CandidateItem c;
                    c.id = "sc_head_" + std::to_string(emitted) + "_" + ch;
                    c.text = ch;
                    c.comment = primary_aux_hint(ch, schema_id);
                    c.score = 48.0 - static_cast<double>(emitted) * 0.5;
                    c.source = "single_chars";
                    c.consumed_syllables = 1;
                    upsert(std::move(c));
                }
                ++emitted;
                if (emitted >= 12) break;
            }
        }
    }

    // Tier 4: Strict multi-syllable `[` / `` ` `` aux-code filtering & scoring
    if (syl_count >= 2 && !aux.empty()) {
        std::vector<proto::CandidateItem> matched;
        for (auto &[_, cand] : by_word) {
            double bonus = score_multi_char_aux(cand.text, aux, schema_id);
            if (bonus > 0.0) {
                cand.score += bonus;
                matched.push_back(std::move(cand));
            }
        }
        std::sort(matched.begin(), matched.end(), [](const auto &a, const auto &b) {
            return a.score > b.score;
        });
        if (matched.size() > 36) matched.resize(36);
        return matched;
    }

    const size_t max_out = (syl_count == 1) ? 120 : 36;
    std::vector<proto::CandidateItem> result;
    result.reserve(by_word.size());
    for (auto &[_, cand] : by_word) {
        result.push_back(std::move(cand));
    }
    std::sort(result.begin(), result.end(), [](const auto &a, const auto &b) {
        return a.score > b.score;
    });
    if (result.size() > max_out) result.resize(max_out);
    return result;
}

} // namespace nexime::engine
