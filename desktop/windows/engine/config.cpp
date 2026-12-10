#include "engine/config.hpp"

#include <algorithm>
#include <cmath>
#include <fstream>
#include <string>
#include <system_error>

#include <nlohmann/json.hpp>

#include "common/utf8_win.hpp"
#include "engine/schemas.hpp"

namespace nexime::engine {

namespace {

using nlohmann::json;

const json *find_field(const json &obj, const char *camel, const char *snake) {
    if (!obj.is_object()) return nullptr;
    if (auto it = obj.find(camel); it != obj.end() && !it->is_null()) {
        return &(*it);
    }
    if (snake && snake[0] != '\0') {
        if (auto it = obj.find(snake); it != obj.end() && !it->is_null()) {
            return &(*it);
        }
    }
    return nullptr;
}

bool is_valid_theme(const std::string &t) {
    return t == "auto" || t == "light" || t == "dark";
}

bool is_valid_layout(const std::string &l) {
    return l == "horizontal" || l == "vertical";
}

} // namespace

UserConfig load_config(const std::filesystem::path &config_path) {
    UserConfig cfg;
    if (config_path.empty()) {
        return cfg;
    }

    std::error_code ec;
    if (std::filesystem::exists(config_path, ec) && !ec) {
        try {
            std::ifstream ifs(config_path, std::ios::binary);
            if (ifs.is_open()) {
                json j = json::parse(ifs, nullptr, false);
                if (j.is_object()) {
                    if (const auto *v = find_field(j, "schemaId", "schema_id");
                        v && v->is_string()) {
                        std::string s = v->get<std::string>();
                        if (has_schema(s)) {
                            cfg.schema_id = std::move(s);
                        }
                    }
                    if (const auto *v = find_field(j, "typoTolerant", "typo_tolerant");
                        v && v->is_boolean()) {
                        cfg.typo_tolerant = v->get<bool>();
                    }
                    if (const auto *v = find_field(j, "outputScript", "output_script");
                        v && v->is_string()) {
                        std::string os = v->get<std::string>();
                        if (os == "simplified" || os == "traditional") {
                            cfg.output_script = std::move(os);
                        }
                    }
                    if (const auto *v = find_field(j, "uiScale", "ui_scale");
                        v && v->is_number()) {
                        double s = v->get<double>();
                        if (std::isfinite(s) && s >= 0.75 && s <= 1.5) {
                            cfg.ui_scale = s;
                        }
                    }
                    if (const auto *v = find_field(j, "theme", "theme");
                        v && v->is_string()) {
                        std::string t = v->get<std::string>();
                        if (is_valid_theme(t)) {
                            cfg.theme = std::move(t);
                        }
                    }
                    if (const auto *v = find_field(j, "layout", "layout");
                        v && v->is_string()) {
                        std::string l = v->get<std::string>();
                        if (is_valid_layout(l)) {
                            cfg.layout = std::move(l);
                        }
                    }
                    if (const auto *v = find_field(j, "pageSize", "page_size");
                        v && v->is_number_integer()) {
                        int ps = v->get<int>();
                        if (ps >= 5 && ps <= 9) {
                            cfg.page_size = ps;
                        }
                    }
                    if (const auto *v = find_field(j, "aiEnabled", "ai_enabled");
                        v && v->is_boolean()) {
                        cfg.ai_enabled = v->get<bool>();
                    }
                    if (const auto *v = find_field(j, "aiDebounceMs", "ai_debounce_ms");
                        v && v->is_number_integer()) {
                        cfg.ai_debounce_ms = std::clamp(v->get<int>(), 0, 5000);
                    }
                    if (const auto *v = find_field(j, "aiIdleSleepSec", "ai_idle_sleep_sec");
                        v && v->is_number_integer()) {
                        cfg.ai_idle_sleep_sec = std::clamp(v->get<int>(), 0, 86400);
                    }
                    if (const auto *v = find_field(j, "aiThreads", "ai_threads");
                        v && v->is_number_integer()) {
                        cfg.ai_threads = std::clamp(v->get<int>(), 1, 64);
                    }
                    if (const auto *v = find_field(j, "aiGpuLayers", "ai_gpu_layers");
                        v && v->is_number_integer()) {
                        cfg.ai_gpu_layers = std::clamp(v->get<int>(), 0, 999);
                    }
                    if (const auto *v = find_field(j, "modelPath", "model_path");
                        v && v->is_string()) {
                        cfg.model_path = v->get<std::string>();
                    }
                    if (const auto *v = find_field(j, "dataDir", "data_dir");
                        v && v->is_string()) {
                        cfg.data_dir = v->get<std::string>();
                    }
                    if (const auto *cloud = find_field(j, "cloudPinyin", "cloud_pinyin");
                        cloud && cloud->is_object()) {
                        const auto enabled = cloud->find("enabled");
                        if (enabled != cloud->end() && enabled->is_boolean()) cfg.cloud_pinyin.enabled = enabled->get<bool>();
                        const auto provider = cloud->find("provider");
                        if (provider != cloud->end() && provider->is_string() &&
                            valid_cloud_provider(provider->get_ref<const std::string &>())) {
                            cfg.cloud_pinyin.provider = provider->get<std::string>();
                        }
                    }
                    if (const auto *llm = find_field(j, "llmSuggest", "llm_suggest");
                        llm && llm->is_object()) {
                        if (const auto *v = find_field(*llm, "enabled", "enabled");
                            v && v->is_boolean()) {
                            cfg.llm_suggest.enabled = v->get<bool>();
                        }
                        if (const auto *v = find_field(*llm, "baseUrl", "base_url");
                            v && v->is_string()) {
                            std::string url = v->get<std::string>();
                            if (!url.empty()) {
                                cfg.llm_suggest.base_url = std::move(url);
                            }
                        }
                        if (const auto *v = find_field(*llm, "apiKey", "api_key");
                            v && v->is_string()) {
                            cfg.llm_suggest.api_key = v->get<std::string>();
                        }
                        if (const auto *v = find_field(*llm, "model", "model");
                            v && v->is_string()) {
                            std::string m = v->get<std::string>();
                            if (!m.empty()) {
                                cfg.llm_suggest.model = std::move(m);
                            }
                        }
                        if (const auto *v = find_field(*llm, "timeoutMs", "timeout_ms");
                            v && v->is_number_integer()) {
                            cfg.llm_suggest.timeout_ms = std::clamp(v->get<int>(), 300, 15000);
                        }
                    }
                    return cfg;
                }
            }
        } catch (...) {
            // Fall through to defaults
        }
    }

    save_config(config_path, cfg);
    return cfg;
}

bool save_config(const std::filesystem::path &config_path, const UserConfig &cfg) {
    if (config_path.empty()) {
        return false;
    }

    try {
        std::error_code ec;
        const auto parent = config_path.parent_path();
        if (!parent.empty()) {
            std::filesystem::create_directories(parent, ec);
            if (ec) {
                return false;
            }
        }

        json j = {
            {"schemaId", has_schema(cfg.schema_id) ? cfg.schema_id : std::string("microsoft")},
            {"typoTolerant", cfg.typo_tolerant},
            {"outputScript", (cfg.output_script == "traditional") ? std::string("traditional") : std::string("simplified")},
            {"uiScale", (std::isfinite(cfg.ui_scale) && cfg.ui_scale >= 0.75 && cfg.ui_scale <= 1.5)
                            ? cfg.ui_scale
                            : 1.0},
            {"theme", is_valid_theme(cfg.theme) ? cfg.theme : std::string("auto")},
            {"layout", is_valid_layout(cfg.layout) ? cfg.layout : std::string("horizontal")},
            {"pageSize", std::clamp(cfg.page_size, 5, 9)},
            {"aiEnabled", cfg.ai_enabled},
            {"aiDebounceMs", std::clamp(cfg.ai_debounce_ms, 0, 5000)},
            {"aiIdleSleepSec", std::clamp(cfg.ai_idle_sleep_sec, 0, 86400)},
            {"aiThreads", std::clamp(cfg.ai_threads, 1, 64)},
            {"aiGpuLayers", std::clamp(cfg.ai_gpu_layers, 0, 999)},
            {"modelPath", cfg.model_path},
            {"dataDir", cfg.data_dir},
            {"cloudPinyin", {{"enabled", cfg.cloud_pinyin.enabled}, {"provider", cfg.cloud_pinyin.provider}}},
            {"llmSuggest", {
                {"enabled", cfg.llm_suggest.enabled},
                {"baseUrl", cfg.llm_suggest.base_url.empty() ? std::string("https://api.openai.com/v1") : cfg.llm_suggest.base_url},
                {"apiKey", cfg.llm_suggest.api_key},
                {"model", cfg.llm_suggest.model.empty() ? std::string("gpt-4o-mini") : cfg.llm_suggest.model},
                {"timeoutMs", std::clamp(cfg.llm_suggest.timeout_ms, 300, 15000)},
            }},
        };

        std::ofstream ofs(config_path, std::ios::binary | std::ios::trunc);
        if (!ofs.is_open()) {
            return false;
        }
        ofs << j.dump(2) << '\n';
        ofs.flush();
        return ofs.good();
    } catch (...) {
        return false;
    }
}

} // namespace nexime::engine
