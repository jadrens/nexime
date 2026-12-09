#pragma once

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <filesystem>
#include <functional>
#include <memory>
#include <mutex>
#include <optional>
#include <string>
#include <string_view>
#include <thread>
#include <unordered_map>
#include <unordered_set>
#include <vector>

#include "common/protocol.hpp"
#include "engine/config.hpp"
#include "engine/lexicon_phase0.hpp"
#include "engine/llm_next_suggest.hpp"
#include "engine/plugin_manager.hpp"
#include "engine/schemas.hpp"
#include "engine/user_dict.hpp"

#ifdef NEXIME_WITH_LLAMA
#include "llama_engine.hpp"
#endif

namespace nexime::engine {

struct EngineStatusSnapshot {
    std::string schema_id;
    std::string schema_name;
    bool english_mode = false;
    bool typo_tolerant = true;
    double ui_scale = 1.0;
    std::string theme;
    std::string layout;
    bool lexicon_base_loaded = false;
    bool lexicon_ext_loaded = false;
    size_t single_char_syllables = 0;
    bool ai_compiled = false;
    bool ai_available = false;
    bool ai_enabled = false;
    bool ai_sleeping = true;
    std::string model_path;
};

using AsyncStateCallback = std::function<void(const proto::KeyReply &update)>;
using ExternalCommitCallback = std::function<void(const std::string &ic, const std::string &text)>;
using ConfigChangedCallback = std::function<void(const UserConfig &cfg)>;
using OpenSettingsCallback = std::function<void()>;

class NeximeEngine {
public:
    NeximeEngine();
    ~NeximeEngine();

    NeximeEngine(const NeximeEngine &) = delete;
    NeximeEngine &operator=(const NeximeEngine &) = delete;

    bool init(const std::filesystem::path &data_dir, const std::filesystem::path &config_dir);
    void shutdown();

    void set_async_state_callback(AsyncStateCallback cb);
    void set_external_commit_callback(ExternalCommitCallback cb);
    void set_config_changed_callback(ConfigChangedCallback cb);
    void set_open_settings_callback(OpenSettingsCallback cb);

    proto::KeyReply handle_key_event(const proto::KeyEventRequest &req);
    std::string handle_reset(const std::string &ic, const std::string &reason);
    proto::KeyReply handle_select_candidate(const std::string &ic, int global_index, std::string_view async_id = {});
    proto::KeyReply handle_select_on_page(const std::string &ic, int page_index);
    proto::KeyReply handle_flip_page(const std::string &ic, int delta);

    // Controls from tray / UI / CLI / HTTP settings API
    void set_schema(const std::string &schema_id);
    void toggle_english_mode();
    void set_english_mode(bool en);
    void toggle_typo_tolerant();
    void set_ai_enabled(bool enabled);
    void set_theme(const std::string &theme);
    void set_ui_scale(double scale);
    void set_layout(const std::string &layout);
    void set_page_size(int page_size);
    UserConfig apply_settings_patch(const nlohmann::json &patch);
    void set_llm_suggest_config(const LlmSuggestConfig &cfg);
    void set_llm_transport_for_testing(LlmNextSuggester::TransportFn fn, int debounce_ms = 220);
    void set_cloud_transport_for_testing(CloudTransport transport);
    void set_ai_predictor_for_testing(std::function<std::vector<std::string>(std::string_view)> predictor);
    void ai_sleep_now();

    PluginManager &plugins() { return plugin_manager_; }
    const PluginManager &plugins() const { return plugin_manager_; }

    // Post-commit OpenAI-compatible LLM auto-suggestion request (debounced, cancellable by generation)
    void RequestPostCommitSuggestions(
        const std::string &context,
        uint64_t generation,
        LlmNextSuggester::SuggestionCallback callback);

    UserConfig config() const;
    EngineStatusSnapshot status() const;
    bool is_english_mode() const;
    std::string active_ic() const;
    std::optional<proto::KeyReply> active_state(std::string_view ic) const;

private:
    struct Session {
        std::string ic;
        std::string program;
        uint64_t seq = 0;
        uint64_t compose_gen = 0;

        bool shift_alone_pending = false;
        int64_t shift_press_ms = 0;
        bool quote_double_open = true;
        bool quote_single_open = true;

        std::string raw_input;
        ExpandedInput expanded;
        std::string preedit;
        std::string aux_up;
        bool post_commit_mode = false;
        bool ai_refined = false;
        double ai_latency_ms = 0.0;

        std::vector<proto::CandidateItem> all_candidates;
        std::vector<proto::CandidateItem> async_candidates;
        int async_cursor = -1;
        bool private_mode = false;
        int page = 0;
        int cursor_in_page = 0;
        proto::CursorRect cursor;

        std::string surrounding_ctx;
        std::string rolling_ctx;
        std::string partial_prefix_text;
        std::vector<std::string> partial_syllables;

        bool is_showing_post_commit(bool english_mode) const {
            return !english_mode && !private_mode && raw_input.empty() && post_commit_mode && !async_candidates.empty();
        }

        void clear_post_commit() {
            if (post_commit_mode) {
                post_commit_mode = false;
                if (raw_input.empty()) {
                    clear_async_candidates();
                    all_candidates.clear();
                    preedit.clear();
                    aux_up.clear();
                    ai_refined = false;
                    ai_latency_ms = 0.0;
                    page = 0;
                    cursor_in_page = 0;
                }
            }
        }

        void clear_compose() {
            raw_input.clear();
            expanded = ExpandedInput{};
            preedit.clear();
            aux_up.clear();
            post_commit_mode = false;
            ai_refined = false;
            ai_latency_ms = 0.0;
            all_candidates.clear();
            clear_async_candidates();
            page = 0;
            cursor_in_page = 0;
            partial_prefix_text.clear();
            partial_syllables.clear();
            ++compose_gen;
        }
        void clear_async_candidates() {
            async_candidates.clear();
            async_cursor = -1;
        }
        bool remove_async_source(std::string_view source);
        std::unordered_set<std::string> async_candidate_keys() const;
        std::string async_candidate_key(const proto::CandidateItem &candidate) const;
        int global_cursor(int page_size) const {
            return page * page_size + cursor_in_page;
        }
        void append_committed_context(std::string_view text);
        std::string effective_context(std::string_view global_ctx) const;
    };

    struct AiTask {
        std::string ic;
        uint64_t seq = 0;
        uint64_t compose_gen = 0;
        uint64_t epoch = 0;
        std::string raw_input;
        std::string py_raw;
        std::string ctx;
        std::string scheme;
        bool typo_tolerant = true;
        std::vector<std::string> hint_candidates;
        bool warmup_only = false;
        std::function<std::vector<std::string>(std::string_view)> test_predictor;
        std::chrono::steady_clock::time_point due;
    };

    struct CloudTask {
        std::string ic;
        std::string raw;
        std::string provider;
        std::vector<std::string> syllables;
        uint64_t generation = 0;
        uint64_t epoch = 0;
        bool delimited = false;
        std::chrono::steady_clock::time_point due;
    };

    Session &get_or_create_session_locked(const std::string &ic);
    void run_phase0_locked(Session &s);
    void run_command_mode_locked(Session &s);
    std::string execute_candidate_selection_locked(
        Session &s,
        int global_idx,
        bool *did_action = nullptr,
        bool *open_settings = nullptr);
    std::string execute_candidate_locked(
        Session &s, proto::CandidateItem cand, bool *did_action = nullptr, bool *open_settings = nullptr);
    bool try_apply_partial_commit_locked(Session &s, const proto::CandidateItem &cand, const std::string &commit_text);
    std::string commit_entire_composition_locked(Session &s);
    std::string commit_raw_input_locked(Session &s);
    void learn_if_phonetic_locked(Session &s, const std::string &commit_text);
    void delete_highlighted_user_word_locked(Session &s);
    void move_cursor_locked(Session &s, int delta);
    void move_page_locked(Session &s, int delta);
    void track_idle_passthrough_locked(Session &s, uint32_t sym, char ch);
    std::optional<std::string> map_chinese_punct_locked(Session &s, char ch, bool composing);
    proto::KeyReply make_reply_locked(const Session &s, bool handled, const std::string &commit = "") const;

    void schedule_ai_locked(const Session &s);
    void cancel_ai_locked();
    void ai_worker_loop();
    void schedule_post_commit_locked(const Session &s);
    void cancel_post_commit_locked(Session *s = nullptr);
    void save_config_locked();
    void cancel_cloud_locked(Session &s);
    void schedule_cloud_locked(const Session &s);
    void cloud_worker_loop();
    std::optional<proto::KeyReply> handle_async_keys_locked(
        Session &s, uint32_t sym, std::string_view bare, char ch, uint32_t states);

    mutable std::mutex mu_;
    std::filesystem::path data_dir_;
    std::filesystem::path config_path_;
    UserConfig cfg_;
    bool english_mode_ = false;
    std::string active_ic_;
    std::string global_rolling_ctx_;
    std::unordered_map<std::string, Session> sessions_;

    LexiconPhase0 lexicon_;
    UserDict user_dict_;
    PluginManager plugin_manager_;
    LlmNextSuggester llm_suggester_;
    std::atomic<uint64_t> post_commit_gen_{0};
    int post_commit_debounce_ms_ = 220;

#ifdef NEXIME_WITH_LLAMA
    std::unique_ptr<qwen_pinyin::LlamaPinyinEngine> llama_;
#endif
    bool ai_available_ = false;
    std::string resolved_model_path_;

    // Async Phase 1 AI worker state
    std::mutex ai_mu_;
    std::condition_variable ai_cv_;
    std::atomic<uint64_t> ai_epoch_{0};
    bool ai_stop_ = false;
    std::optional<AiTask> pending_ai_task_;
    std::function<std::vector<std::string>(std::string_view)> ai_test_predictor_;
    std::thread ai_thread_;

    std::condition_variable cloud_cv_;
    std::atomic<uint64_t> cloud_epoch_{0};
    bool cloud_stop_ = false;
    std::optional<CloudTask> pending_cloud_task_;
    CloudTransport cloud_transport_ = default_cloud_transport();
    std::thread cloud_thread_;

    AsyncStateCallback async_cb_;
    ExternalCommitCallback commit_cb_;
    ConfigChangedCallback config_cb_;
    OpenSettingsCallback open_settings_cb_;
};

} // namespace nexime::engine
