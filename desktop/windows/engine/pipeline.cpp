#include "engine/pipeline.hpp"
#include "engine/pipeline_internal.hpp"

#include <algorithm>
#include <cctype>
#include <cstdlib>

#include "common/utf8_win.hpp"

#ifdef _WIN32
#undef MOD_ALT
#undef MOD_SHIFT
#endif

namespace nexime::engine {

namespace {

using namespace detail;

std::filesystem::path find_first_existing(
    const std::vector<std::filesystem::path> &dirs,
    const std::string &filename) {
    std::error_code ec;
    for (const auto &d : dirs) {
        if (d.empty()) continue;
        auto candidate = d / filename;
        if (std::filesystem::exists(candidate, ec) && std::filesystem::is_regular_file(candidate, ec)) {
            return candidate;
        }
    }
    return {};
}

} // namespace

// ---------------------------------------------------------------------------
// Session helpers
// ---------------------------------------------------------------------------
void NeximeEngine::Session::append_committed_context(std::string_view text) {
    if (text.empty()) return;
    rolling_ctx = util::utf8_tail_codepoints(rolling_ctx + std::string(text), kMaxCtxChars);
    if (!surrounding_ctx.empty()) {
        surrounding_ctx = util::utf8_tail_codepoints(surrounding_ctx + std::string(text), kMaxCtxChars);
    }
}

std::string NeximeEngine::Session::effective_context(std::string_view global_ctx) const {
    std::string base = !surrounding_ctx.empty()
                           ? surrounding_ctx
                           : (!rolling_ctx.empty() ? rolling_ctx : std::string(global_ctx));
    if (!partial_prefix_text.empty()) {
        std::string to_append = partial_prefix_text;
        for (size_t len = partial_prefix_text.size(); len >= 1; --len) {
            std::string_view prefix(partial_prefix_text.data(), len);
            if (ends_with(base, prefix)) {
                to_append = partial_prefix_text.substr(len);
                break;
            }
        }
        base += to_append;
    }
    return util::utf8_tail_codepoints(base, kMaxCtxChars);
}

// ---------------------------------------------------------------------------
// NeximeEngine lifecycle
// ---------------------------------------------------------------------------
NeximeEngine::NeximeEngine() = default;

NeximeEngine::~NeximeEngine() {
    shutdown();
}

bool NeximeEngine::init(const std::filesystem::path &data_dir, const std::filesystem::path &config_dir) {
    shutdown();

    std::filesystem::path resolved_config_dir = config_dir.empty() ? util::get_config_dir() : config_dir;
    std::filesystem::path resolved_data_dir = data_dir.empty() ? util::get_local_data_dir() : data_dir;

    std::error_code ec;
    std::filesystem::create_directories(resolved_config_dir, ec);

    {
        std::lock_guard<std::mutex> lock(mu_);
        data_dir_ = resolved_data_dir;
        config_path_ = resolved_config_dir / "config.json";
        cfg_ = load_config(config_path_);

        if (!has_schema(cfg_.schema_id)) cfg_.schema_id = "microsoft";
        cfg_.page_size = std::clamp(cfg_.page_size, 5, 9);
        cfg_.ui_scale = std::clamp(cfg_.ui_scale, 0.75, 1.5);
        cfg_.ai_debounce_ms = std::clamp(cfg_.ai_debounce_ms, 0, 2000);
        cfg_.ai_threads = std::clamp(cfg_.ai_threads, 1, 16);
        if (cfg_.theme != "auto" && cfg_.theme != "light" && cfg_.theme != "dark") {
            cfg_.theme = "auto";
        }
        if (cfg_.layout != "horizontal" && cfg_.layout != "vertical") {
            cfg_.layout = "horizontal";
        }
        llm_suggester_.UpdateConfig(cfg_.llm_suggest);

        // Open user_dict.sqlite
        if (!user_dict_.open(resolved_config_dir / "user_dict.sqlite")) {
            user_dict_.open(resolved_data_dir / "user_dict.sqlite");
        }
        plugin_manager_.init(resolved_data_dir, resolved_config_dir);

        // Build lexicon search paths (data_dir + config override + OS defaults)
        std::vector<std::filesystem::path> search_dirs;
        search_dirs.push_back(resolved_data_dir);
        search_dirs.push_back(resolved_data_dir / "data");
        if (!cfg_.data_dir.empty()) {
            auto override_dir = util::path_from_utf8(cfg_.data_dir);
            search_dirs.push_back(override_dir);
            search_dirs.push_back(override_dir / "data");
        }
        auto local_default = util::get_local_data_dir();
        search_dirs.push_back(local_default);
        search_dirs.push_back(local_default / "data");
#ifdef _WIN32
        auto exe_dir = util::get_exe_dir();
        if (!exe_dir.empty()) {
            search_dirs.push_back(exe_dir);
            search_dirs.push_back(exe_dir / "data");
        }
#else
        if (const char *home = std::getenv("HOME"); home && home[0]) {
            search_dirs.push_back(std::filesystem::path(home) / ".local" / "share" / "nexime");
            search_dirs.push_back(std::filesystem::path(home) / ".local" / "share" / "qwen-pinyin");
        }
#endif

        LexiconPaths lp;
        lp.rime_base_db = find_first_existing(search_dirs, "rime_base_words.sqlite");
        lp.pinyin_lexicon_db = find_first_existing(search_dirs, "pinyin_lexicon.sqlite");
        lp.single_chars_json = find_first_existing(search_dirs, "single_chars.json");
        lp.custom_phrases_json = find_first_existing(search_dirs, "custom_phrases.json");
        lp.typo_graph_json = find_first_existing(search_dirs, "typo_graph.json");
        lexicon_.init(lp);

        ai_available_ = false;
        resolved_model_path_.clear();

#ifdef NEXIME_WITH_LLAMA
        std::filesystem::path model_file;
        if (!cfg_.model_path.empty()) {
            auto mp = util::path_from_utf8(cfg_.model_path);
            if (std::filesystem::exists(mp, ec) && std::filesystem::is_regular_file(mp, ec)) {
                model_file = mp;
            }
        }
        if (model_file.empty()) {
            std::vector<std::filesystem::path> model_dirs = search_dirs;
            model_dirs.push_back(resolved_data_dir / "models");
            model_dirs.push_back(local_default / "models");
#ifdef _WIN32
            if (!exe_dir.empty()) model_dirs.push_back(exe_dir / "models");
#endif
            for (const char *name : {"qwen3-0.6b-pinyin-v2-q4_k_m.gguf",
                                     "qwen3-0.6b-pinyin-v2-q5_k_m.gguf",
                                     "qwen3-0.6b-pinyin-v2-q8_0.gguf",
                                     "qwen3-0.6b-pinyin-v3-q4_k_m.gguf"}) {
                model_file = find_first_existing(model_dirs, name);
                if (!model_file.empty()) break;
            }
        }
        if (!model_file.empty()) {
            qwen_pinyin::EngineConfig ecfg;
            ecfg.model_path = util::path_to_utf8(model_file);
            if (!lp.pinyin_lexicon_db.empty()) {
                ecfg.lexicon_path = util::path_to_utf8(lp.pinyin_lexicon_db);
            }
            if (!lp.typo_graph_json.empty()) {
                ecfg.typo_graph_path = util::path_to_utf8(lp.typo_graph_json);
            }
            ecfg.n_threads = cfg_.ai_threads;
            ecfg.n_gpu_layers = cfg_.ai_gpu_layers;
            ecfg.idle_sleep_sec = cfg_.ai_idle_sleep_sec;
            ecfg.lazy_load = true;

            auto engine = std::make_unique<qwen_pinyin::LlamaPinyinEngine>();
            if (engine->init(ecfg)) {
                llama_ = std::move(engine);
                ai_available_ = true;
                resolved_model_path_ = ecfg.model_path;
            }
        }
#endif
    }

    {
        std::lock_guard<std::mutex> ai_lock(ai_mu_);
        ai_stop_ = false;
        pending_ai_task_.reset();
    }
    ai_thread_ = std::thread(&NeximeEngine::ai_worker_loop, this);
    {
        std::lock_guard<std::mutex> lock(mu_);
        cloud_stop_ = false;
    }
    cloud_thread_ = std::thread(&NeximeEngine::cloud_worker_loop, this);
    return true;
}

void NeximeEngine::shutdown() {
    {
        std::lock_guard<std::mutex> lock(mu_);
        cloud_stop_ = true;
        cloud_epoch_.fetch_add(1);
        pending_cloud_task_.reset();
    }
    cloud_cv_.notify_one();
    if (cloud_thread_.joinable()) cloud_thread_.join();
    post_commit_gen_.fetch_add(1, std::memory_order_acq_rel);
    llm_suggester_.Shutdown();

    {
        std::lock_guard<std::mutex> ai_lock(ai_mu_);
        ai_stop_ = true;
        pending_ai_task_.reset();
    }
    ai_epoch_.fetch_add(1, std::memory_order_release);
    ai_cv_.notify_all();
    if (ai_thread_.joinable()) {
        ai_thread_.join();
    }

    std::lock_guard<std::mutex> lock(mu_);
#ifdef NEXIME_WITH_LLAMA
    llama_.reset();
#endif
    ai_available_ = false;
    resolved_model_path_.clear();
    lexicon_.close();
    user_dict_.close();
    sessions_.clear();
}

void NeximeEngine::set_async_state_callback(AsyncStateCallback cb) {
    std::lock_guard<std::mutex> lock(mu_);
    async_cb_ = std::move(cb);
}

void NeximeEngine::set_external_commit_callback(ExternalCommitCallback cb) {
    std::lock_guard<std::mutex> lock(mu_);
    commit_cb_ = std::move(cb);
}

void NeximeEngine::set_config_changed_callback(ConfigChangedCallback cb) {
    std::lock_guard<std::mutex> lock(mu_);
    config_cb_ = std::move(cb);
}

void NeximeEngine::set_open_settings_callback(OpenSettingsCallback cb) {
    std::lock_guard<std::mutex> lock(mu_);
    open_settings_cb_ = std::move(cb);
}

// ---------------------------------------------------------------------------
// Internal session & config state helpers
// ---------------------------------------------------------------------------
void NeximeEngine::save_config_locked() {
    if (!config_path_.empty()) {
        save_config(config_path_, cfg_);
    }
}

NeximeEngine::Session &NeximeEngine::get_or_create_session_locked(const std::string &ic) {
    std::string id = ic.empty() ? "default" : ic;
    if (active_ic_ != id) {
        if (auto previous = sessions_.find(active_ic_); previous != sessions_.end()) {
            cancel_cloud_locked(previous->second);
        }
    }
    active_ic_ = id;
    auto it = sessions_.find(id);
    if (it != sessions_.end()) {
        return it->second;
    }
    if (sessions_.size() >= 128) {
        for (auto sit = sessions_.begin(); sit != sessions_.end();) {
            if (sit->first != id) {
                sit = sessions_.erase(sit);
                if (sessions_.size() < 128) break;
            } else {
                ++sit;
            }
        }
    }
    auto [ins, _] = sessions_.emplace(id, Session{});
    ins->second.ic = id;
    return ins->second;
}

// ---------------------------------------------------------------------------
// Public Event Handlers
// ---------------------------------------------------------------------------
std::string NeximeEngine::handle_reset(const std::string &ic, const std::string &reason) {
    std::lock_guard<std::mutex> lock(mu_);
    Session &s = get_or_create_session_locked(ic);
    s.pending_shift_sym = 0;
    s.shift_press_ms = 0;
    std::string commit;
    if (reason == "switch_im" && !s.raw_input.empty()) {
        commit = s.raw_input;
        s.append_committed_context(commit);
        global_rolling_ctx_ = util::utf8_tail_codepoints(global_rolling_ctx_ + commit, kMaxCtxChars);
    }
    cancel_ai_locked();
    cancel_post_commit_locked(&s);
    cancel_cloud_locked(s);
    s.clear_compose();
    return commit;
}

proto::KeyReply NeximeEngine::handle_select_candidate(const std::string &ic, int global_index, std::string_view async_id) {
    ConfigChangedCallback cfg_cb;
    OpenSettingsCallback open_cb;
    UserConfig cfg_snap;
    bool notify_cfg = false;
    bool open_settings = false;
    proto::KeyReply reply;
    {
        std::lock_guard<std::mutex> lock(mu_);
        if (!async_id.empty() && active_ic_ != ic) return {};
        Session &s = get_or_create_session_locked(ic);
        if (!async_id.empty()) {
            if (global_index < 0 || global_index >= static_cast<int>(s.async_candidates.size()) ||
                s.async_candidates[static_cast<size_t>(global_index)].id != async_id) {
                return make_reply_locked(s, false);
            }
            ++s.seq;
            const auto commit = execute_candidate_locked(s, s.async_candidates[static_cast<size_t>(global_index)]);
            return make_reply_locked(s, true, commit);
        }
        if (global_index < 0 || global_index >= static_cast<int>(s.all_candidates.size())) {
            return make_reply_locked(s, false);
        }
        ++s.seq;
        bool did_action = false;
        std::string commit = execute_candidate_selection_locked(s, global_index, &did_action, &open_settings);
        if (did_action) {
            notify_cfg = true;
            cfg_cb = config_cb_;
            cfg_snap = cfg_;
        }
        if (open_settings) open_cb = open_settings_cb_;
        reply = make_reply_locked(s, true, commit);
    }
    if (notify_cfg && cfg_cb) cfg_cb(cfg_snap);
    if (open_settings && open_cb) open_cb();
    return reply;
}

std::optional<proto::KeyReply> NeximeEngine::active_state(std::string_view ic) const {
    std::lock_guard<std::mutex> lock(mu_);
    if (ic != active_ic_) return std::nullopt;
    const auto active = sessions_.find(active_ic_);
    if (active == sessions_.end()) return std::nullopt;
    return make_reply_locked(active->second, true);
}

proto::KeyReply NeximeEngine::handle_select_on_page(const std::string &ic, int page_index) {
    ConfigChangedCallback cfg_cb;
    OpenSettingsCallback open_cb;
    ExternalCommitCallback ext_cb;
    UserConfig cfg_snap;
    bool notify_cfg = false;
    bool open_settings = false;
    proto::KeyReply reply;
    {
        std::lock_guard<std::mutex> lock(mu_);
        Session &s = get_or_create_session_locked(ic);
        const int ps = std::max(1, cfg_.page_size);
        int global_index = s.page * ps + page_index;
        if (page_index < 0 || page_index >= ps ||
            global_index < 0 || global_index >= static_cast<int>(s.all_candidates.size())) {
            return make_reply_locked(s, false);
        }
        ++s.seq;
        bool did_action = false;
        std::string commit = execute_candidate_selection_locked(s, global_index, &did_action, &open_settings);
        if (did_action) {
            notify_cfg = true;
            cfg_cb = config_cb_;
            cfg_snap = cfg_;
        }
        if (open_settings) open_cb = open_settings_cb_;
        ext_cb = commit_cb_;
        reply = make_reply_locked(s, true, commit);
    }
    if (notify_cfg && cfg_cb) cfg_cb(cfg_snap);
    if (open_settings && open_cb) open_cb();
    if (!reply.commit.empty() && ext_cb) ext_cb(reply.ic, reply.commit);
    return reply;
}

proto::KeyReply NeximeEngine::handle_flip_page(const std::string &ic, int delta) {
    std::lock_guard<std::mutex> lock(mu_);
    Session &s = get_or_create_session_locked(ic);
    int prev = s.page;
    move_page_locked(s, delta);
    if (s.page != prev) ++s.seq;
    return make_reply_locked(s, true);
}

proto::KeyReply NeximeEngine::handle_key_event(const proto::KeyEventRequest &req) {
    ConfigChangedCallback cfg_cb;
    OpenSettingsCallback open_cb;
    UserConfig cfg_snap;
    bool notify_cfg = false;
    bool open_settings = false;
    proto::KeyReply reply;

    {
        std::lock_guard<std::mutex> lock(mu_);
        const std::string target_ic = req.ic.empty() ? std::string("default") : req.ic;
        if (!active_ic_.empty() && active_ic_ != target_ic) {
            if (auto prev_it = sessions_.find(active_ic_); prev_it != sessions_.end()) {
                cancel_ai_locked();
                cancel_cloud_locked(prev_it->second);
                prev_it->second.clear_async_candidates();
                cancel_post_commit_locked(&prev_it->second);
            }
        }
        Session &s = get_or_create_session_locked(req.ic);
        if (!req.program.empty()) s.program = req.program;
        if (req.seq > s.seq) s.seq = req.seq;
        if (req.cursor.valid) s.cursor = req.cursor;
        s.private_mode = req.password || req.private_mode;
        if (s.private_mode) {
            cancel_ai_locked();
            cancel_cloud_locked(s);
            cancel_post_commit_locked(&s);
            s.clear_async_candidates();
        }

        // Fuse surrounding context
        if (!s.private_mode && !req.ctx.empty()) {
            std::string trimmed_ev = util::utf8_tail_codepoints(req.ctx, kMaxCtxChars);
            std::string base_rolling = !s.rolling_ctx.empty() ? s.rolling_ctx : global_rolling_ctx_;
            std::string norm_base = strip_whitespace(base_rolling);
            std::string norm_ev = strip_whitespace(trimmed_ev);
            if (base_rolling.size() > trimmed_ev.size() && !norm_ev.empty() && ends_with(norm_base, norm_ev)) {
                s.surrounding_ctx = util::utf8_tail_codepoints(base_rolling, kMaxCtxChars);
            } else {
                s.surrounding_ctx = trimmed_ev;
                s.rolling_ctx = trimmed_ev;
            }
        } else {
            s.surrounding_ctx.clear();
        }

        const uint32_t sym = req.sym;
        const std::string bare = strip_key_modifiers(req.key);
        const uint32_t states = req.states;
        const bool has_ctrl_alt_super =
            (states & (proto::MOD_CTRL | proto::MOD_ALT | proto::MOD_SUPER)) != 0;

        // 1. Bare Shift tap processor (<= 300ms)
        if (is_shift_sym(sym, bare)) {
            const uint32_t shift_sym = sym == proto::SYM_SHIFT_R || bare == "Shift_R"
                ? proto::SYM_SHIFT_R : proto::SYM_SHIFT_L;
            if (!req.is_release) {
                if (!has_ctrl_alt_super && (s.pending_shift_sym == 0 || s.pending_shift_sym == shift_sym)) {
                    if (s.pending_shift_sym == 0) {
                        s.pending_shift_sym = shift_sym;
                        s.shift_press_ms = steady_now_ms();
                    }
                } else {
                    s.pending_shift_sym = 0;
                    s.shift_press_ms = 0;
                }
                return make_reply_locked(s, false);
            } else {
                int64_t elapsed = s.shift_press_ms > 0 ? (steady_now_ms() - s.shift_press_ms) : (kShiftTapTimeoutMs + 1);
                bool valid_tap = s.pending_shift_sym == shift_sym && !has_ctrl_alt_super && elapsed <= kShiftTapTimeoutMs;
                s.pending_shift_sym = 0;
                s.shift_press_ms = 0;
                if (valid_tap) {
                    english_mode_ = !english_mode_;
                    std::string commit_on_toggle;
                    if (english_mode_ && !s.raw_input.empty()) {
                        commit_on_toggle = s.raw_input;
                        s.append_committed_context(commit_on_toggle);
                        global_rolling_ctx_ = util::utf8_tail_codepoints(global_rolling_ctx_ + commit_on_toggle, kMaxCtxChars);
                    }
                    cancel_ai_locked();
                    cancel_cloud_locked(s);
                    s.clear_compose();
                    return make_reply_locked(s, true, commit_on_toggle);
                }
                return make_reply_locked(s, false);
            }
        }

        // Any non-Shift key cancels bare-Shift tap tracking
        s.pending_shift_sym = 0;
        s.shift_press_ms = 0;

        // Ignore non-Shift key releases
        if (req.is_release) {
            return make_reply_locked(s, false);
        }

        // Immediately cancel any pending debounced or in-flight post-commit LLM request on ANY keystroke
        cancel_post_commit_locked();

        // 1.5. F4 / Ctrl+` toggles `/schema` menu
        bool is_ctrl_grave =
            (states & proto::MOD_CTRL) != 0 &&
            (sym == proto::SYM_GRAVE || bare == "grave" || bare == "`");
        if (sym == proto::SYM_F4 || bare == "F4" || is_ctrl_grave) {
            english_mode_ = false;
            if (s.raw_input == "/schema") {
                cancel_ai_locked();
                cancel_cloud_locked(s);
                s.clear_compose();
            } else {
                s.raw_input = "/schema";
                run_phase0_locked(s);
            }
            return make_reply_locked(s, true);
        }

        // 1.8. Composing Ctrl / Shift+Delete chords BEFORE Ctrl/Alt/Super passthrough
        if (!english_mode_ && !s.raw_input.empty()) {
            const bool pure_ctrl =
                (states & proto::MOD_CTRL) != 0 && (states & (proto::MOD_ALT | proto::MOD_SUPER)) == 0;
            const bool shift_delete =
                (states & proto::MOD_SHIFT) != 0 &&
                (states & (proto::MOD_CTRL | proto::MOD_ALT | proto::MOD_SUPER)) == 0 &&
                is_delete_key(sym, bare);

            if (shift_delete) {
                if (s.async_cursor >= 0) return make_reply_locked(s, true);
                delete_highlighted_user_word_locked(s);
                run_phase0_locked(s);
                return make_reply_locked(s, true);
            }

            if (pure_ctrl) {
                char ctrl_ch = extract_ctrl_letter(sym, bare);
                bool in_cmd = starts_with(s.raw_input, "/") || starts_with(s.raw_input, "=");

                if (is_backspace_key(sym, bare) || ctrl_ch == 'w') {
                    s.raw_input = delete_previous_syllable(s.raw_input, cfg_.schema_id);
                    if (s.raw_input.empty()) {
                        cancel_ai_locked();
                        cancel_cloud_locked(s);
                        s.clear_compose();
                    } else {
                        run_phase0_locked(s);
                    }
                    return make_reply_locked(s, true);
                }
                if (ctrl_ch == 'u' || ctrl_ch == 'g') {
                    cancel_ai_locked();
                    cancel_cloud_locked(s);
                    s.clear_compose();
                    return make_reply_locked(s, true);
                }
                if (ctrl_ch == 'h') {
                    s.raw_input = util::utf8_pop_back(s.raw_input);
                    if (s.raw_input.empty()) {
                        cancel_ai_locked();
                        cancel_cloud_locked(s);
                        s.clear_compose();
                    } else {
                        run_phase0_locked(s);
                    }
                    return make_reply_locked(s, true);
                }
                if (ctrl_ch == 'm') {
                    bool did_action = false;
                    std::string commit = in_cmd
                                             ? execute_candidate_selection_locked(s, s.global_cursor(cfg_.page_size), &did_action, &open_settings)
                                             : commit_raw_input_locked(s);
                    if (did_action) {
                        notify_cfg = true;
                        cfg_cb = config_cb_;
                        cfg_snap = cfg_;
                    }
                    if (open_settings) open_cb = open_settings_cb_;
                    reply = make_reply_locked(s, true, commit);
                    goto done;
                }
                if (ctrl_ch == 'n' || ctrl_ch == 'j') {
                    move_cursor_locked(s, 1);
                    return make_reply_locked(s, true);
                }
                if (ctrl_ch == 'p') {
                    move_cursor_locked(s, -1);
                    return make_reply_locked(s, true);
                }
                if (ctrl_ch == 'k') {
                    if (s.async_cursor >= 0) return make_reply_locked(s, true);
                    delete_highlighted_user_word_locked(s);
                    run_phase0_locked(s);
                    return make_reply_locked(s, true);
                }
            }
        }

        // 2. Unhandled Ctrl / Alt / Super combos pass through
        if (has_ctrl_alt_super) {
            s.clear_post_commit();
            return make_reply_locked(s, false);
        }

        const char ch = extract_printable_char(sym, bare);

        // 3. English mode passthrough (still tracks rolling context)
        if (english_mode_) {
            s.clear_post_commit();
            track_idle_passthrough_locked(s, sym, ch);
            return make_reply_locked(s, false);
        }

        // 3.5. Post-commit next-word LLM suggestions (`raw_input.empty()` & `post_commit_mode`)
        if (s.is_showing_post_commit(english_mode_)) {
            if (is_escape_key(sym, bare)) {
                s.clear_post_commit();
                return make_reply_locked(s, true);
            }
            if (auto async_reply = handle_async_keys_locked(s, sym, bare, ch, states)) {
                return *async_reply;
            }
            if (ch >= '1' && ch <= '6' && (states & proto::MOD_SHIFT) == 0) {
                int idx = ch - '1';
                if (idx < static_cast<int>(s.async_candidates.size())) {
                    std::string commit = execute_candidate_locked(s, s.async_candidates[static_cast<size_t>(idx)]);
                    return make_reply_locked(s, true, commit);
                }
            }
            // Any other key (including a..z pinyin, /, =, punct, Space, Return, etc.)
            // immediately dismisses post-commit suggestions and continues normal handling!
            s.clear_post_commit();
        }

        const bool composing = !s.raw_input.empty();
        const bool in_cmd = starts_with(s.raw_input, "/") || starts_with(s.raw_input, "=");

        if (composing && !s.private_mode && !s.async_candidates.empty() &&
            !is_shift_tab_key(sym, bare, states) && is_tab_key(sym, bare)) {
            s.async_cursor = s.async_cursor < 0 ? 0 : -1;
            return make_reply_locked(s, true);
        }

        // 4. Command / Quick-Math mode entry (`/` or `=` when idle)
        const bool allow_eq_calc =
            plugin_manager_.is_enabled("calc") &&
            plugin_manager_.get_bool_setting("calc", "enableEqualPrefix", true);
        if (!composing && (ch == '/' || (ch == '=' && allow_eq_calc))) {
            s.raw_input.assign(1, ch);
            run_phase0_locked(s);
            return make_reply_locked(s, true);
        }

        if (in_cmd) {
            if (is_escape_key(sym, bare)) {
                cancel_ai_locked();
                s.clear_compose();
                return make_reply_locked(s, true);
            }
            if (is_backspace_key(sym, bare)) {
                s.raw_input = util::utf8_pop_back(s.raw_input);
                if (s.raw_input.empty()) {
                    cancel_ai_locked();
                    s.clear_compose();
                } else {
                    run_phase0_locked(s);
                }
                return make_reply_locked(s, true);
            }
            if (is_shift_tab_key(sym, bare, states) || is_up_key(sym, bare) || is_left_key(sym, bare)) {
                move_cursor_locked(s, -1);
                return make_reply_locked(s, true);
            }
            if (is_tab_key(sym, bare) || is_down_key(sym, bare) || is_right_key(sym, bare)) {
                move_cursor_locked(s, 1);
                return make_reply_locked(s, true);
            }
            if (is_page_up_key(sym, bare)) {
                move_page_locked(s, -1);
                return make_reply_locked(s, true);
            }
            if (is_page_down_key(sym, bare)) {
                move_page_locked(s, 1);
                return make_reply_locked(s, true);
            }
            if (is_return_key(sym, bare)) {
                bool did_action = false;
                std::string commit = execute_candidate_selection_locked(
                    s, s.global_cursor(cfg_.page_size), &did_action, &open_settings);
                if (did_action) {
                    notify_cfg = true;
                    cfg_cb = config_cb_;
                    cfg_snap = cfg_;
                }
                if (open_settings) open_cb = open_settings_cb_;
                reply = make_reply_locked(s, true, commit);
                goto done;
            }

            const bool freeform = is_freeform_arg_command(s.raw_input);
            if (!freeform && (states & proto::MOD_SHIFT) == 0) {
                if (ch == '-') {
                    move_page_locked(s, -1);
                    return make_reply_locked(s, true);
                }
                if (ch == '=') {
                    move_page_locked(s, 1);
                    return make_reply_locked(s, true);
                }
            }

            // Unshifted 1..9 selects candidates in menu commands (`/schema`, `/ui`, `/time`, `/sys`, `/ai`, `/settings`, `/plugins`)
            if (!freeform && ch >= '1' && ch <= '9' && (states & proto::MOD_SHIFT) == 0 &&
                !s.all_candidates.empty() && s.raw_input != "/") {
                int idx = ch - '1';
                const int ps = std::max(1, cfg_.page_size);
                int gidx = s.page * ps + idx;
                if (idx < ps && gidx < static_cast<int>(s.all_candidates.size())) {
                    bool did_action = false;
                    std::string commit = execute_candidate_selection_locked(s, gidx, &did_action, &open_settings);
                    if (did_action) {
                        notify_cfg = true;
                        cfg_cb = config_cb_;
                        cfg_snap = cfg_;
                    }
                    if (open_settings) open_cb = open_settings_cb_;
                    reply = make_reply_locked(s, true, commit);
                    goto done;
                }
            }

            if (is_space_key(sym, bare, ch)) {
                std::string lower = to_lower_ascii(s.raw_input);
                bool zero_arg_select = (lower == "/sys" || lower == "/time" || lower == "/date" ||
                                        lower == "/schema" || lower == "/ui" || lower == "/ai" ||
                                        lower == "/settings" || lower == "/plugins" ||
                                        lower == "/mail" || lower == "/sig" || lower == "/addr" ||
                                        lower == "/help");
                if (zero_arg_select && !s.all_candidates.empty()) {
                    bool did_action = false;
                    std::string commit = execute_candidate_selection_locked(
                        s, s.global_cursor(cfg_.page_size), &did_action, &open_settings);
                    if (did_action) {
                        notify_cfg = true;
                        cfg_cb = config_cb_;
                        cfg_snap = cfg_;
                    }
                    if (open_settings) open_cb = open_settings_cb_;
                    reply = make_reply_locked(s, true, commit);
                    goto done;
                }
                s.raw_input.push_back(' ');
                run_phase0_locked(s);
                return make_reply_locked(s, true);
            }

            if (ch >= 32 && ch <= 126) {
                s.raw_input.push_back(ch);
                run_phase0_locked(s);
                return make_reply_locked(s, true);
            }

            return make_reply_locked(s, true);
        }

        // 5. Normal Pinyin / Shuangpin composing navigation & selection
        if (composing) {
            if (auto reply = handle_async_keys_locked(s, sym, bare, ch, states)) return *reply;
            if (is_escape_key(sym, bare)) {
                cancel_ai_locked();
                cancel_cloud_locked(s);
                s.clear_compose();
                return make_reply_locked(s, true);
            }
            if (is_backspace_key(sym, bare)) {
                s.raw_input = util::utf8_pop_back(s.raw_input);
                if (s.raw_input.empty()) {
                    cancel_ai_locked();
                    cancel_cloud_locked(s);
                    s.clear_compose();
                } else {
                    run_phase0_locked(s);
                }
                return make_reply_locked(s, true);
            }
            if (is_shift_tab_key(sym, bare, states) || is_up_key(sym, bare) || is_left_key(sym, bare)) {
                move_cursor_locked(s, -1);
                return make_reply_locked(s, true);
            }
            if (is_tab_key(sym, bare) || is_down_key(sym, bare) || is_right_key(sym, bare)) {
                move_cursor_locked(s, 1);
                return make_reply_locked(s, true);
            }
            if (is_home_or_end_key(sym, bare) || is_delete_key(sym, bare)) {
                return make_reply_locked(s, true);
            }
            if (is_page_up_key(sym, bare) || (ch == '-' && (states & proto::MOD_SHIFT) == 0)) {
                move_page_locked(s, -1);
                return make_reply_locked(s, true);
            }
            if (is_page_down_key(sym, bare) || (ch == '=' && (states & proto::MOD_SHIFT) == 0)) {
                move_page_locked(s, 1);
                return make_reply_locked(s, true);
            }
            if (is_space_key(sym, bare, ch)) {
                std::string commit = !s.all_candidates.empty()
                                         ? execute_candidate_selection_locked(s, s.global_cursor(cfg_.page_size))
                                         : commit_raw_input_locked(s);
                return make_reply_locked(s, true, commit);
            }
            if (is_return_key(sym, bare)) {
                if ((states & proto::MOD_SHIFT) != 0) {
                    std::string src = !s.preedit.empty() ? s.preedit : s.raw_input;
                    std::string formatted;
                    bool prev_sp = true;
                    for (char c : src) {
                        if (c == '\'' || std::isspace(static_cast<unsigned char>(c))) {
                            if (!prev_sp) {
                                formatted.push_back(' ');
                                prev_sp = true;
                            }
                        } else {
                            formatted.push_back(c);
                            prev_sp = false;
                        }
                    }
                    while (!formatted.empty() && formatted.back() == ' ') formatted.pop_back();
                    std::string commit = !formatted.empty() ? formatted : s.raw_input;
                    s.append_committed_context(commit);
                    global_rolling_ctx_ = util::utf8_tail_codepoints(global_rolling_ctx_ + commit, kMaxCtxChars);
                    cancel_ai_locked();
                    s.clear_compose();
                    return make_reply_locked(s, true, commit);
                }
                std::string commit = commit_raw_input_locked(s);
                return make_reply_locked(s, true, commit);
            }

            // ExpressEditor digits: 1..pageSize selects; 0 or >pageSize commits full + digit
            if (ch >= '0' && ch <= '9' && (states & proto::MOD_SHIFT) == 0) {
                int digit = ch - '0';
                const int ps = std::max(1, cfg_.page_size);
                if (digit >= 1 && digit <= ps) {
                    int idx = digit - 1;
                    int gidx = s.page * ps + idx;
                    if (gidx < static_cast<int>(s.all_candidates.size())) {
                        std::string commit = execute_candidate_selection_locked(s, gidx);
                        return make_reply_locked(s, true, commit);
                    }
                    // Short last page: swallow without committing
                    return make_reply_locked(s, true);
                }
                std::string prefix;
                if (s.async_cursor >= 0) {
                    prefix = execute_candidate_locked(
                        s, s.async_candidates[static_cast<size_t>(s.async_cursor)]);
                }
                prefix += commit_entire_composition_locked(s);
                std::string full_commit = prefix + ch;
                std::string one(1, ch);
                s.append_committed_context(one);
                global_rolling_ctx_ = util::utf8_tail_codepoints(global_rolling_ctx_ + one, kMaxCtxChars);
                cancel_ai_locked();
                s.clear_compose();
                return make_reply_locked(s, true, full_commit);
            }

            if (ch == '\'') {
                if (!s.raw_input.empty() && s.raw_input.back() != '\'') {
                    s.raw_input.push_back('\'');
                    run_phase0_locked(s);
                }
                return make_reply_locked(s, true);
            }
            if (ch == ';' && (states & proto::MOD_SHIFT) == 0 &&
                should_consume_semicolon_as_shuangpin(s.raw_input, cfg_.schema_id)) {
                s.raw_input.push_back(';');
                run_phase0_locked(s);
                return make_reply_locked(s, true);
            }
            if ((ch == '[' || ch == '`') && (states & proto::MOD_SHIFT) == 0 &&
                s.raw_input.find('[') == std::string::npos &&
                s.raw_input.find('`') == std::string::npos) {
                s.raw_input.push_back(ch);
                run_phase0_locked(s);
                return make_reply_locked(s, true);
            }

            // Uppercase A..Z (or Shift+letter) while composing appends uppercase
            if ((ch >= 'A' && ch <= 'Z') ||
                (ch >= 'a' && ch <= 'z' && (states & proto::MOD_SHIFT) != 0)) {
                char upper = (ch >= 'a' && ch <= 'z') ? static_cast<char>(ch - 32) : ch;
                s.raw_input.push_back(upper);
                run_phase0_locked(s);
                return make_reply_locked(s, true);
            }
        }

        // 6. Lowercase a..z starts or extends composition
        if (ch >= 'a' && ch <= 'z' && (states & proto::MOD_SHIFT) == 0) {
            s.raw_input.push_back(ch);
            run_phase0_locked(s);
            return make_reply_locked(s, true);
        }

        // 6.5. Numeric `.` / `:` passthrough after `[0-9]` (`3.14`, `12:30`)
        if (!composing && (ch == '.' || ch == ':')) {
            std::string eff = s.effective_context(global_rolling_ctx_);
            if (!eff.empty() && eff.back() >= '0' && eff.back() <= '9') {
                std::string one(1, ch);
                s.append_committed_context(one);
                global_rolling_ctx_ = util::utf8_tail_codepoints(global_rolling_ctx_ + one, kMaxCtxChars);
                return make_reply_locked(s, false);
            }
        }

        // 7. Stateful Chinese punctuation (when composing: commit entire composition + punct)
        if (ch != 0) {
            auto punct = map_chinese_punct_locked(s, ch, composing);
            if (punct.has_value()) {
                std::string prefix;
                if (composing) {
                    if (s.async_cursor >= 0) {
                        prefix = execute_candidate_locked(s, s.async_candidates[static_cast<size_t>(s.async_cursor)]);
                    }
                    prefix += commit_entire_composition_locked(s);
                }
                std::string full_commit = prefix + *punct;
                s.append_committed_context(*punct);
                global_rolling_ctx_ = util::utf8_tail_codepoints(global_rolling_ctx_ + *punct, kMaxCtxChars);
                cancel_ai_locked();
                s.clear_compose();
                return make_reply_locked(s, true, full_commit);
            }
        }

        // 8. Idle passthrough context tracking
        track_idle_passthrough_locked(s, sym, ch);
        return make_reply_locked(s, false);
    }

done:
    if (notify_cfg && cfg_cb) cfg_cb(cfg_snap);
    if (open_settings && open_cb) open_cb();
    return reply;
}

} // namespace nexime::engine
