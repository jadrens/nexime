#include "engine/chinese_script.hpp"
#include "engine/pipeline.hpp"
#include "engine/pipeline_internal.hpp"

#include <algorithm>
#include <cmath>
#include <unordered_map>
#include <unordered_set>

#include "common/utf8_win.hpp"

namespace nexime::engine {

namespace {

using namespace detail;

#ifdef NEXIME_WITH_LLAMA
std::string map_schema_to_llama_scheme(std::string_view schema_id) {
    if (schema_id == "quanpin") return "quanpin";
    if (schema_id == "xiaohe" || schema_id == "moqi") return "xiaohe";
    if (schema_id == "ziranma") return "ziranma";
    // microsoft, sogou, default
    return "microsoft";
}
#endif

} // namespace

// ---------------------------------------------------------------------------
// Cursor, Page & Reply Formatting
// ---------------------------------------------------------------------------
void NeximeEngine::move_cursor_locked(Session &s, int delta) {
    const int total = static_cast<int>(s.all_candidates.size());
    if (total <= 0) return;
    const int ps = std::max(1, cfg_.page_size);
    int cur = s.global_cursor(ps);
    int next = ((cur + delta) % total + total) % total;
    s.page = next / ps;
    s.cursor_in_page = next % ps;
}

void NeximeEngine::move_page_locked(Session &s, int delta) {
    const int total = static_cast<int>(s.all_candidates.size());
    const int ps = std::max(1, cfg_.page_size);
    const int total_pages = (total + ps - 1) / ps;
    if (total_pages <= 1) return;
    int next_page = std::clamp(s.page + delta, 0, total_pages - 1);
    if (next_page != s.page) {
        s.page = next_page;
        s.cursor_in_page = 0;
    }
}

proto::KeyReply NeximeEngine::make_reply_locked(
    const Session &s,
    bool handled,
    const std::string &commit) const {
    proto::KeyReply r;
    r.ic = s.ic;
    r.seq = s.seq;
    r.handled = handled;
    r.commit = commit;
    r.sub_mode = english_mode_ ? "En" : "\xE4\xB8\xAD"; // 中
    r.page_size = std::max(1, cfg_.page_size);
    r.cursor = s.cursor;

    const bool visible = !english_mode_ && (!s.raw_input.empty() || s.is_showing_post_commit(english_mode_));
    r.visible = visible;
    if (visible) {
        r.preedit = s.preedit;
        r.aux_up = s.aux_up;
        r.ai_refined = s.ai_refined;
        r.ai_latency_ms = s.ai_latency_ms;
        r.total_candidates = static_cast<int>(s.all_candidates.size());
        r.total_pages = (r.total_candidates + r.page_size - 1) / r.page_size;
        r.page = std::clamp(s.page, 0, std::max(0, r.total_pages - 1));
        int start = r.page * r.page_size;
        int end = std::min(r.total_candidates, start + r.page_size);
        for (int i = start; i < end; ++i) {
            r.page_candidates.push_back(s.all_candidates[static_cast<size_t>(i)]);
        }
        int pc_len = static_cast<int>(r.page_candidates.size());
        r.cursor_in_page = pc_len > 0 ? std::clamp(s.cursor_in_page, 0, pc_len - 1) : 0;
        r.async_candidates = s.async_candidates;
        r.async_cursor = s.async_cursor;
    }
    return r;
}

// ---------------------------------------------------------------------------
// Phase 0 Synchronous Pipeline (< 1ms)
// ---------------------------------------------------------------------------
void NeximeEngine::run_phase0_locked(Session &s) {
    cancel_ai_locked();
    cancel_cloud_locked(s);
    cancel_post_commit_locked(&s);
    ++s.compose_gen;
    s.ai_refined = false;
    s.ai_latency_ms = 0.0;

    if (s.raw_input.empty()) {
        s.clear_compose();
        return;
    }

    if (starts_with(s.raw_input, "/") || starts_with(s.raw_input, "=")) {
        run_command_mode_locked(s);
        return;
    }

    const auto &schema = get_schema(cfg_.schema_id);
    s.expanded = expand_input_by_schema(s.raw_input, cfg_.schema_id);
    const size_t total_syls = s.expanded.syllables.size();
    const bool has_aux = s.expanded.aux_filter.has_value() && !s.expanded.aux_filter->empty();

    std::vector<proto::CandidateItem> raw_cands;
    if (!has_aux) {
        auto plug_cands = plugin_manager_.translate(
            s.raw_input, cfg_.schema_id, s.effective_context(global_rolling_ctx_));
        for (auto &c : plug_cands) raw_cands.push_back(std::move(c));
    }
    if (!s.expanded.clean_pinyin.empty()) {
        if (!has_aux) {
            auto ud = user_dict_.lookup(
                s.expanded.clean_pinyin,
                s.expanded.is_shuangpin,
                total_syls,
                s.expanded.aux_filter);
            for (auto &c : ud) raw_cands.push_back(std::move(c));
        }
        auto lex = lexicon_.translate(s.expanded, s.raw_input, cfg_.typo_tolerant);
        for (auto &c : lex) raw_cands.push_back(std::move(c));
    }

    // Centralized output-stage Chinese script normalization + Deduplicate & rank
    std::unordered_map<std::string, proto::CandidateItem> by_text;
    for (auto &c : raw_cands) {
        normalize_candidate_script(c, cfg_.output_script);
        auto it = by_text.find(c.text);
        if (it == by_text.end()) {
            by_text.emplace(c.text, std::move(c));
        } else {
            auto &prev = it->second;
            bool incoming_better = c.score > prev.score;
            std::string merged_src = incoming_better ? c.source : prev.source;
            if (c.source == "user_dict" || prev.source == "user_dict") {
                merged_src = "user_dict";
            } else if (c.source == "lexicon_acg" || prev.source == "lexicon_acg") {
                merged_src = "lexicon_acg";
            }
            if (incoming_better) {
                if (c.comment.empty()) c.comment = prev.comment;
                c.source = std::move(merged_src);
                prev = std::move(c);
            } else {
                if (prev.comment.empty()) prev.comment = c.comment;
                prev.source = std::move(merged_src);
            }
        }
    }

    std::vector<proto::CandidateItem> ranked;
    ranked.reserve(by_text.size());
    for (auto &[_, c] : by_text) {
        size_t char_count = util::utf8_codepoint_count(c.text);
        if (char_count >= 2 && is_phonetic_learnable_source(c.source)) {
            c.comment.clear();
        } else if (char_count == 1 && c.comment.empty()) {
            c.comment = lexicon_.primary_aux_hint(c.text, cfg_.schema_id);
        }
        ranked.push_back(std::move(c));
    }
    std::sort(ranked.begin(), ranked.end(), [](const auto &a, const auto &b) {
        return a.score > b.score;
    });

    if (ranked.empty()) {
        proto::CandidateItem fb;
        fb.id = "raw_" + s.raw_input;
        fb.text = s.raw_input;
        fb.score = 1.0;
        fb.source = "raw_fallback";
        ranked.push_back(std::move(fb));
    }

    s.all_candidates = std::move(ranked);
    s.page = 0;
    s.cursor_in_page = 0;
    s.preedit = !s.expanded.inline_preedit.empty()
                    ? s.expanded.inline_preedit
                    : (!s.expanded.display_preedit.empty() ? s.expanded.display_preedit : s.raw_input);

    std::string expanded_flat = !s.expanded.clean_pinyin.empty() ? s.expanded.clean_pinyin : s.raw_input;
    std::string head = schema.is_shuangpin ? (s.raw_input + " \xE2\x86\x92 " + expanded_flat) : expanded_flat;
    s.aux_up = head + " [" + schema.short_name + "]";

    schedule_ai_locked(s);
    schedule_cloud_locked(s);
}

// ---------------------------------------------------------------------------
// Selection, Partial Commit, Learning & UserDict Deletion
// ---------------------------------------------------------------------------
std::string NeximeEngine::commit_raw_input_locked(Session &s) {
    std::string raw = s.raw_input;
    s.append_committed_context(raw);
    global_rolling_ctx_ = util::utf8_tail_codepoints(global_rolling_ctx_ + raw, kMaxCtxChars);
    cancel_ai_locked();
    cancel_cloud_locked(s);
    s.clear_compose();
    return raw;
}

bool NeximeEngine::try_apply_partial_commit_locked(
    Session &s,
    const proto::CandidateItem &cand,
    const std::string &commit_text) {
    if (starts_with(s.raw_input, "/") || starts_with(s.raw_input, "=")) return false;
    const size_t total_syls = s.expanded.syllables.size();
    const int consumed = cand.consumed_syllables;
    if (consumed <= 0 ||
        static_cast<size_t>(consumed) >= total_syls ||
        static_cast<size_t>(consumed) >= s.expanded.spans.size()) {
        return false;
    }

    const auto &next_span = s.expanded.spans[static_cast<size_t>(consumed)];
    if (next_span.raw_start == 0 || next_span.raw_start >= s.raw_input.size()) {
        return false;
    }

    std::string remaining_raw = s.raw_input.substr(next_span.raw_start);
    while (!remaining_raw.empty() && remaining_raw.front() == '\'') {
        remaining_raw.erase(remaining_raw.begin());
    }
    if (remaining_raw.empty() ||
        remaining_raw.front() == '[' ||
        remaining_raw.front() == '`' ||
        remaining_raw == ";") {
        return false;
    }

    s.partial_prefix_text += commit_text;
    for (int i = 0; i < consumed; ++i) {
        s.partial_syllables.push_back(s.expanded.syllables[static_cast<size_t>(i)]);
    }
    s.append_committed_context(commit_text);
    global_rolling_ctx_ = util::utf8_tail_codepoints(global_rolling_ctx_ + commit_text, kMaxCtxChars);
    s.raw_input = std::move(remaining_raw);
    run_phase0_locked(s);
    return true;
}

void NeximeEngine::learn_if_phonetic_locked(Session &s, const std::string &commit_text) {
    if (starts_with(s.raw_input, "/") || starts_with(s.raw_input, "=")) return;
    const bool is_sp = s.expanded.is_shuangpin;

    std::string target_word = (!s.partial_prefix_text.empty() && !s.partial_syllables.empty())
                                  ? (s.partial_prefix_text + commit_text)
                                  : commit_text;
    std::vector<std::string> target_syls;
    if (!s.partial_prefix_text.empty() && !s.partial_syllables.empty()) {
        target_syls = s.partial_syllables;
        target_syls.insert(target_syls.end(), s.expanded.syllables.begin(), s.expanded.syllables.end());
    } else {
        target_syls = s.expanded.syllables;
    }

    if (target_syls.empty()) return;
    const auto &valid = valid_syllables();
    for (const auto &syl : target_syls) {
        if (!valid.count(syl)) return;
        if (is_sp && syl.size() == 1 && syl != "a" && syl != "e" && syl != "o") return;
    }
    if (util::utf8_codepoint_count(target_word) != target_syls.size()) return;

    user_dict_.record_commit(target_syls, target_word);
}

void NeximeEngine::delete_highlighted_user_word_locked(Session &s) {
    if (s.all_candidates.empty()) return;
    if (starts_with(s.raw_input, "/") || starts_with(s.raw_input, "=")) return;
    const int ps = std::max(1, cfg_.page_size);
    int idx = std::clamp(s.global_cursor(ps), 0, static_cast<int>(s.all_candidates.size()) - 1);
    const auto &cand = s.all_candidates[static_cast<size_t>(idx)];
    if (!cand.text.empty()) {
        user_dict_.delete_word(cand.text);
    }
}

std::string NeximeEngine::execute_candidate_selection_locked(
    Session &s,
    int global_idx,
    bool *did_action,
    bool *open_settings) {
    if (did_action) *did_action = false;
    if (open_settings) *open_settings = false;
    if (s.all_candidates.empty()) {
        return commit_raw_input_locked(s);
    }
    int idx = (global_idx >= 0 && global_idx < static_cast<int>(s.all_candidates.size())) ? global_idx : 0;
    return execute_candidate_locked(s, s.all_candidates[static_cast<size_t>(idx)], did_action, open_settings);
}

std::string NeximeEngine::execute_candidate_locked(
    Session &s, proto::CandidateItem cand, bool *did_action, bool *open_settings) {
    if (!cand.action.empty()) {
        if (did_action) *did_action = true;
        if (cand.action == "open_settings") {
            if (open_settings) *open_settings = true;
            cancel_ai_locked();
            s.clear_compose();
            return {};
        }
        if (starts_with(cand.action, "plugin_toggle:")) {
            std::string pid = cand.action.substr(14);
            if (!pid.empty()) {
                plugin_manager_.set_plugin_enabled(pid, !plugin_manager_.is_enabled(pid));
            }
            if (to_lower_ascii(s.raw_input) == "/plugins") {
                run_phase0_locked(s);
            } else {
                cancel_ai_locked();
                s.clear_compose();
            }
            return {};
        }
        if (starts_with(cand.action, "schema:")) {
            std::string id = cand.action.substr(7);
            if (has_schema(id)) {
                cfg_.schema_id = id;
                save_config_locked();
            }
            cancel_ai_locked();
            s.clear_compose();
            return {};
        }
        if (cand.action == "toggle_typo") {
            cfg_.typo_tolerant = !cfg_.typo_tolerant;
            save_config_locked();
            cancel_ai_locked();
            s.clear_compose();
            return {};
        }
        if (cand.action == "toggle_ai") {
            cfg_.ai_enabled = !cfg_.ai_enabled;
            if (!cfg_.ai_enabled) cancel_ai_locked();
            save_config_locked();
            s.clear_compose();
            return {};
        }
        if (cand.action == "ai_sleep") {
#ifdef NEXIME_WITH_LLAMA
            cancel_ai_locked();
            if (llama_) llama_->sleep_now();
#endif
            s.clear_compose();
            return {};
        }
        if (starts_with(cand.action, "ui_scale:")) {
            try {
                double sc = std::stod(cand.action.substr(9));
                if (std::isfinite(sc) && sc >= 0.75 && sc <= 1.5) {
                    cfg_.ui_scale = std::round(sc * 100.0) / 100.0;
                    save_config_locked();
                }
            } catch (...) {
            }
            cancel_ai_locked();
            s.clear_compose();
            return {};
        }
        if (starts_with(cand.action, "theme:")) {
            std::string th = cand.action.substr(6);
            if (th == "auto" || th == "light" || th == "dark") {
                cfg_.theme = th;
                save_config_locked();
            }
            cancel_ai_locked();
            s.clear_compose();
            return {};
        }
        if (starts_with(cand.action, "layout:")) {
            std::string ly = cand.action.substr(7);
            if (ly == "horizontal" || ly == "vertical") {
                cfg_.layout = ly;
                save_config_locked();
            }
            cancel_ai_locked();
            s.clear_compose();
            return {};
        }
        if (starts_with(cand.action, "replace:")) {
            s.raw_input = cand.action.substr(8);
            if (s.raw_input.empty()) {
                cancel_ai_locked();
                s.clear_compose();
            } else {
                run_phase0_locked(s);
            }
            return {};
        }
        if (cand.action == "noop") {
            cancel_ai_locked();
            s.clear_compose();
            return {};
        }
    }

    std::string commit_text = cand.text;
    if (try_apply_partial_commit_locked(s, cand, commit_text)) {
        return commit_text;
    }

    if (is_phonetic_learnable_source(cand.source)) {
        learn_if_phonetic_locked(s, commit_text);
    }
    s.append_committed_context(commit_text);
    global_rolling_ctx_ = util::utf8_tail_codepoints(global_rolling_ctx_ + commit_text, kMaxCtxChars);
    cancel_ai_locked();
    cancel_cloud_locked(s);
    s.clear_compose();
    if (!commit_text.empty() && s.raw_input.empty()) {
        schedule_post_commit_locked(s);
    }
    return commit_text;
}

std::string NeximeEngine::commit_entire_composition_locked(Session &s) {
    std::string out;
    int guard = 0;
    const int ps = std::max(1, cfg_.page_size);
    while (!s.raw_input.empty() && guard++ < 16) {
        if (!s.all_candidates.empty()) {
            bool did_action = false;
            out += execute_candidate_selection_locked(s, s.global_cursor(ps), &did_action);
            if (did_action) break;
        } else {
            out += commit_raw_input_locked(s);
        }
    }
    return out;
}

// ---------------------------------------------------------------------------
// Phase 1 Async AI Worker (Qwen3-0.6B) & Post-Commit LLM Suggestions
// ---------------------------------------------------------------------------
void NeximeEngine::cancel_ai_locked() {
    ai_epoch_.fetch_add(1, std::memory_order_release);
    {
        std::lock_guard<std::mutex> ai_lock(ai_mu_);
        pending_ai_task_.reset();
    }
    ai_cv_.notify_one();
}

void NeximeEngine::cancel_post_commit_locked(Session *s) {
    post_commit_gen_.fetch_add(1, std::memory_order_acq_rel);
    llm_suggester_.Cancel();
    if (s) {
        s->clear_post_commit();
    }
}

void NeximeEngine::schedule_post_commit_locked(const Session &s) {
    if (english_mode_ || s.private_mode || !cfg_.llm_suggest.enabled || !s.raw_input.empty()) {
        return;
    }
    std::string ctx = s.effective_context(global_rolling_ctx_);
    if (ctx.empty()) {
        return;
    }

    const uint64_t gen = post_commit_gen_.fetch_add(1, std::memory_order_acq_rel) + 1;
    const std::string ic = s.ic;
    const uint64_t compose_gen = s.compose_gen;
    const int debounce_ms = post_commit_debounce_ms_;

    llm_suggester_.RequestAsync(
        std::move(ctx),
        gen,
        debounce_ms,
        [this, ic, compose_gen](uint64_t finished_gen, std::vector<std::string> suggestions, double latency_ms) {
            if (suggestions.empty()) return;
            if (post_commit_gen_.load(std::memory_order_acquire) != finished_gen) return;

            AsyncStateCallback cb;
            proto::KeyReply update;
            bool should_fire = false;

            {
                std::lock_guard<std::mutex> lock(mu_);
                if (english_mode_ || !cfg_.llm_suggest.enabled) return;
                if (post_commit_gen_.load(std::memory_order_acquire) != finished_gen) return;
                auto sit = sessions_.find(ic);
                if (sit == sessions_.end()) return;
                Session &sess = sit->second;
                if (sess.compose_gen != compose_gen || !sess.raw_input.empty()) return;

                sess.all_candidates.clear();
                std::unordered_set<std::string> seen_next;
                const size_t n = suggestions.size();
                for (size_t i = 0; i < n && sess.all_candidates.size() < 6; ++i) {
                    std::string norm_s = normalize_chinese_script(suggestions[i], cfg_.output_script);
                    if (norm_s.empty() || !seen_next.insert(norm_s).second) continue;
                    proto::CandidateItem item;
                    item.id = "llm_next_" + std::to_string(i) + "_" + norm_s;
                    item.text = std::move(norm_s);
                    item.comment = "AI \xE7\xBB\xAD\xE5\x86\x99"; // AI 续写
                    item.badge = "AI";
                    item.source = "llm_next";
                    item.score = 100.0 - static_cast<double>(i);
                    sess.all_candidates.push_back(std::move(item));
                }
                if (sess.all_candidates.empty()) return;

                sess.post_commit_mode = true;
                sess.preedit.clear();
                sess.aux_up = "AI \xE7\xBB\xAD\xE5\x86\x99";
                sess.ai_refined = true;
                sess.ai_latency_ms = latency_ms;
                sess.page = 0;
                sess.cursor_in_page = 0;
                ++sess.seq;

                cb = async_cb_;
                if (cb) {
                    update = make_reply_locked(sess, true);
                    should_fire = true;
                }
            }

            if (should_fire && cb) {
                cb(update);
            }
        },
        6);
}

void NeximeEngine::schedule_ai_locked(const Session &s) {
#ifndef NEXIME_WITH_LLAMA
    (void)s;
    return;
#else
    if (!ai_available_ || !llama_ || !cfg_.ai_enabled) return;
    if (s.raw_input.empty() || starts_with(s.raw_input, "/") || starts_with(s.raw_input, "=")) return;
    if (s.expanded.aux_filter.has_value() && !s.expanded.aux_filter->empty()) return;
    if (s.raw_input.find('[') != std::string::npos || s.raw_input.find('`') != std::string::npos) return;
    if (s.expanded.syllables.size() < 2) return;

    std::string py_query;
    for (size_t i = 0; i < s.expanded.syllables.size(); ++i) {
        if (i > 0) py_query.push_back('\'');
        py_query += s.expanded.syllables[i];
    }
    if (py_query.size() < 2) return;

    // Collect top-3 full-span Chinese Phase 0 hint candidates
    std::vector<std::string> hints;
    const int total_syls = static_cast<int>(s.expanded.syllables.size());
    for (const auto &c : s.all_candidates) {
        if (c.source == "raw_fallback" || c.source == "single_chars") continue;
        if (c.consumed_syllables > 0 && c.consumed_syllables < total_syls) continue;
        bool has_ascii = false;
        for (unsigned char ch : c.text) {
            if ((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z')) {
                has_ascii = true;
                break;
            }
        }
        if (has_ascii || c.text.empty()) continue;
        hints.push_back(c.text);
        if (hints.size() >= 3) break;
    }

    uint64_t epoch = ai_epoch_.fetch_add(1, std::memory_order_acq_rel) + 1;

    AiTask task;
    task.ic = s.ic;
    task.seq = s.seq;
    task.compose_gen = s.compose_gen;
    task.epoch = epoch;
    task.raw_input = s.raw_input;
    task.py_raw = std::move(py_query);
    task.ctx = s.effective_context(global_rolling_ctx_);
    task.scheme = map_schema_to_llama_scheme(cfg_.schema_id);
    task.typo_tolerant = cfg_.typo_tolerant;
    task.hint_candidates = std::move(hints);
    task.warmup_only = false;
    task.due = std::chrono::steady_clock::now() + std::chrono::milliseconds(cfg_.ai_debounce_ms);

    {
        std::lock_guard<std::mutex> ai_lock(ai_mu_);
        pending_ai_task_ = std::move(task);
    }
    ai_cv_.notify_one();
#endif
}

void NeximeEngine::ai_worker_loop() {
    while (true) {
        std::optional<AiTask> task;
        {
            std::unique_lock<std::mutex> ai_lock(ai_mu_);
            if (ai_stop_) break;

            if (!pending_ai_task_.has_value()) {
                ai_cv_.wait_for(ai_lock, std::chrono::seconds(5), [this] {
                    return ai_stop_ || pending_ai_task_.has_value();
                });
                if (ai_stop_) break;
                if (!pending_ai_task_.has_value()) {
                    ai_lock.unlock();
#ifdef NEXIME_WITH_LLAMA
                    if (ai_available_ && llama_) {
                        llama_->maybe_hibernate_idle();
                    }
#endif
                    continue;
                }
            }

            // Wait until pause debounce expires (waking immediately on stop or newer task)
            auto due = pending_ai_task_->due;
            uint64_t waiting_epoch = pending_ai_task_->epoch;
            if (std::chrono::steady_clock::now() < due) {
                ai_cv_.wait_until(ai_lock, due, [this, waiting_epoch] {
                    return ai_stop_ || !pending_ai_task_.has_value() ||
                           pending_ai_task_->epoch != waiting_epoch;
                });
                if (ai_stop_) break;
                if (!pending_ai_task_.has_value() || pending_ai_task_->epoch != waiting_epoch) {
                    continue;
                }
            }

            task = std::move(pending_ai_task_);
            pending_ai_task_.reset();
        }

        if (!task.has_value()) continue;
        if (ai_epoch_.load(std::memory_order_acquire) != task->epoch) continue;

#ifdef NEXIME_WITH_LLAMA
        if (!ai_available_ || !llama_) continue;
        if (task->warmup_only) {
            llama_->wakeup();
            continue;
        }

        qwen_pinyin::PredictOptions opts;
        opts.ctx = task->ctx;
        opts.py_raw = task->py_raw;
        opts.top_k = 5;
        opts.use_hybrid = true;
        opts.typo_tolerant = task->typo_tolerant;
        opts.scheme = task->scheme;
        opts.hint_candidates = task->hint_candidates;
        uint64_t epoch = task->epoch;
        opts.should_cancel = [this, epoch]() {
            return ai_epoch_.load(std::memory_order_acquire) != epoch;
        };

        auto res = llama_->predict(opts);
        if (!res.ok || res.candidates.empty()) continue;
        if (ai_epoch_.load(std::memory_order_acquire) != epoch) continue;

        AsyncStateCallback cb;
        proto::KeyReply update;
        bool should_fire = false;

        {
            std::lock_guard<std::mutex> lock(mu_);
            if (english_mode_) continue;
            auto sit = sessions_.find(task->ic);
            if (sit == sessions_.end()) continue;
            Session &s = sit->second;
            if (s.compose_gen != task->compose_gen || s.raw_input != task->raw_input) continue;

            const int total_syls = static_cast<int>(s.expanded.syllables.size());
            std::unordered_set<std::string> non_ai_texts;
            for (const auto &c : s.all_candidates) {
                if (c.source != "raw_fallback" && c.source != "qwen_daemon") {
                    non_ai_texts.insert(c.text);
                }
            }

            std::vector<proto::CandidateItem> ai_items;
            std::unordered_set<std::string> ai_texts;
            for (size_t i = 0; i < res.candidates.size(); ++i) {
                const std::string &raw_w = res.candidates[i];
                if (raw_w.empty()) continue;
                bool has_ascii = false;
                for (unsigned char ch : raw_w) {
                    if ((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z')) {
                        has_ascii = true;
                        break;
                    }
                }
                if (has_ascii) continue;

                std::string w = normalize_chinese_script(raw_w, cfg_.output_script);
                if (w.empty()) continue;

                double base_score = (i == 0) ? 205.0 : (i == 1 ? 194.0 : 175.0 - static_cast<double>(i) * 4.0);
                if (non_ai_texts.count(w)) {
                    base_score += 12.0; // consensus boost
                }
                proto::CandidateItem c;
                c.id = "qwen_" + std::to_string(i) + "_" + w;
                c.text = w;
                c.badge = "AI";
                c.source = "qwen_daemon";
                c.score = base_score;
                c.consumed_syllables = total_syls;
                ai_texts.insert(w);
                ai_items.push_back(std::move(c));
            }

            if (ai_items.empty()) continue;

            // Merge AI items at the head with existing Phase 0 candidates (deduped)
            std::unordered_map<std::string, proto::CandidateItem> merged;
            for (auto &c : ai_items) {
                auto it = merged.find(c.text);
                if (it == merged.end() || c.score > it->second.score) {
                    merged[c.text] = std::move(c);
                }
            }
            for (auto &c : s.all_candidates) {
                if (c.source == "raw_fallback") continue;
                auto it = merged.find(c.text);
                if (it == merged.end()) {
                    merged[c.text] = std::move(c);
                } else {
                    if (c.source == "user_dict") {
                        it->second.score = std::max(it->second.score, c.score + 12.0);
                        it->second.source = "user_dict";
                    } else if (c.score > it->second.score) {
                        it->second.score = c.score;
                    }
                }
            }

            std::vector<proto::CandidateItem> ranked;
            ranked.reserve(merged.size());
            for (auto &[_, c] : merged) ranked.push_back(std::move(c));
            std::sort(ranked.begin(), ranked.end(), [](const auto &a, const auto &b) {
                return a.score > b.score;
            });

            int prev_page = s.page;
            int prev_cursor = s.cursor_in_page;
            s.all_candidates = std::move(ranked);
            s.ai_refined = true;
            s.ai_latency_ms = res.latency_ms;

            const auto &schema = get_schema(cfg_.schema_id);
            std::string expanded_flat = !s.expanded.clean_pinyin.empty() ? s.expanded.clean_pinyin : s.raw_input;
            std::string head = schema.is_shuangpin ? (s.raw_input + " \xE2\x86\x92 " + expanded_flat) : expanded_flat;
            s.aux_up = head + " [" + schema.short_name + "\xC2\xB7""AI\xC2\xB7" +
                       std::to_string(static_cast<int>(std::round(res.latency_ms))) + "ms]";

            const int ps = std::max(1, cfg_.page_size);
            int total_pages = (static_cast<int>(s.all_candidates.size()) + ps - 1) / ps;
            s.page = std::clamp(prev_page, 0, std::max(0, total_pages - 1));
            int start = s.page * ps;
            int pc_len = std::min(ps, static_cast<int>(s.all_candidates.size()) - start);
            s.cursor_in_page = pc_len > 0 ? std::clamp(prev_cursor, 0, pc_len - 1) : 0;

            ++s.seq;
            cb = async_cb_;
            if (cb) {
                update = make_reply_locked(s, true);
                should_fire = true;
            }
        }

        if ( should_fire && cb) {
            cb(update);
        }
#endif
    }
}

void NeximeEngine::set_page_size(int page_size) {
    if (page_size < 5 || page_size > 9) return;
    ConfigChangedCallback cb;
    UserConfig snap;
    {
        std::lock_guard<std::mutex> lock(mu_);
        cfg_.page_size = page_size;
        save_config_locked();
        cb = config_cb_;
        snap = cfg_;
    }
    if (cb) cb(snap);
}

UserConfig NeximeEngine::apply_settings_patch(const nlohmann::json &patch) {
    if (!patch.is_object()) return config();

    ConfigChangedCallback cb;
    AsyncStateCallback async_cb;
    proto::KeyReply cloud_update;
    UserConfig snap;
    {
        std::lock_guard<std::mutex> lock(mu_);
        auto pick = [&](const char *camel, const char *snake) -> const nlohmann::json * {
            if (auto it = patch.find(camel); it != patch.end() && !it->is_null()) return &(*it);
            if (snake && snake[0] != '\0') {
                if (auto it = patch.find(snake); it != patch.end() && !it->is_null()) return &(*it);
            }
            return nullptr;
        };

        if (const auto *v = pick("schemaId", "schema_id"); v && v->is_string()) {
            std::string s = v->get<std::string>();
            if (has_schema(s)) cfg_.schema_id = std::move(s);
        }
        if (const auto *v = pick("typoTolerant", "typo_tolerant"); v && v->is_boolean()) {
            cfg_.typo_tolerant = v->get<bool>();
        }
        if (const auto *v = pick("outputScript", "output_script"); v && v->is_string()) {
            std::string os = v->get<std::string>();
            if (os == "simplified" || os == "traditional") {
                cfg_.output_script = std::move(os);
            }
        }
        if (const auto *v = pick("pageSize", "page_size"); v && v->is_number_integer()) {
            cfg_.page_size = std::clamp(v->get<int>(), 5, 9);
        }
        if (const auto *v = pick("layout", "layout"); v && v->is_string()) {
            std::string l = v->get<std::string>();
            if (l == "horizontal" || l == "vertical") cfg_.layout = std::move(l);
        }
        if (const auto *v = pick("uiScale", "ui_scale"); v && v->is_number()) {
            double sc = v->get<double>();
            if (std::isfinite(sc) && sc >= 0.75 && sc <= 1.5) {
                cfg_.ui_scale = std::round(sc * 100.0) / 100.0;
            }
        }
        if (const auto *v = pick("theme", "theme"); v && v->is_string()) {
            std::string t = v->get<std::string>();
            if (t == "auto" || t == "light" || t == "dark") cfg_.theme = std::move(t);
        }
        if (const auto *v = pick("aiEnabled", "ai_enabled"); v && v->is_boolean()) {
            cfg_.ai_enabled = v->get<bool>();
            if (!cfg_.ai_enabled) cancel_ai_locked();
        }
        if (const auto *llm = pick("llmSuggest", "llm_suggest"); llm && llm->is_object()) {
            if (llm->contains("enabled") && (*llm)["enabled"].is_boolean()) {
                cfg_.llm_suggest.enabled = (*llm)["enabled"].get<bool>();
            }
            if (llm->contains("baseUrl") && (*llm)["baseUrl"].is_string()) {
                std::string u = (*llm)["baseUrl"].get<std::string>();
                if (!u.empty()) cfg_.llm_suggest.base_url = std::move(u);
            }
            if (llm->contains("apiKey") && (*llm)["apiKey"].is_string()) {
                cfg_.llm_suggest.api_key = (*llm)["apiKey"].get<std::string>();
            }
            if (llm->contains("model") && (*llm)["model"].is_string()) {
                std::string m = (*llm)["model"].get<std::string>();
                if (!m.empty()) cfg_.llm_suggest.model = std::move(m);
            }
            if (llm->contains("timeoutMs") && (*llm)["timeoutMs"].is_number_integer()) {
                cfg_.llm_suggest.timeout_ms = std::clamp((*llm)["timeoutMs"].get<int>(), 300, 15000);
            }
            llm_suggester_.UpdateConfig(cfg_.llm_suggest);
            if (!cfg_.llm_suggest.enabled) {
                cancel_post_commit_locked();
                for (auto &[_, s] : sessions_) s.clear_post_commit();
            }
        }
        if (const auto *cloud = pick("cloudPinyin", "cloud_pinyin"); cloud && cloud->is_object()) {
            if (auto v = cloud->find("enabled"); v != cloud->end() && v->is_boolean()) {
                cfg_.cloud_pinyin.enabled = v->get<bool>();
            }
            if (auto v = cloud->find("provider"); v != cloud->end() && v->is_string() &&
                valid_cloud_provider(v->get_ref<const std::string &>())) {
                cfg_.cloud_pinyin.provider = v->get<std::string>();
            }
            if (auto active = sessions_.find(active_ic_); active != sessions_.end()) {
                auto &s = active->second;
                const bool was_visible = !s.async_candidates.empty();
                cancel_cloud_locked(s);
                schedule_cloud_locked(s);
                if (was_visible) {
                    cloud_update = make_reply_locked(s, true);
                    async_cb = async_cb_;
                }
            }
        }
        save_config_locked();
        cb = config_cb_;
        snap = cfg_;
    }
    if (cb) cb(snap);
    if (async_cb) async_cb(cloud_update);
    return snap;
}

} // namespace nexime::engine
