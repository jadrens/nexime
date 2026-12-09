#pragma once

#include <filesystem>
#include <string>

#include "engine/cloud_pinyin.hpp"

namespace nexime::engine {

struct LlmSuggestConfig {
    bool enabled = false;
    std::string base_url = "https://api.openai.com/v1";
    std::string api_key;
    std::string model = "gpt-4o-mini";
    int timeout_ms = 2200;
};

struct UserConfig {
    std::string schema_id = "microsoft"; // microsoft, xiaohe, moqi, ziranma, sogou, quanpin
    bool typo_tolerant = true;
    std::string output_script = "simplified"; // simplified, traditional
    double ui_scale = 1.0;               // 0.88, 1.0, 1.12
    std::string theme = "auto";          // auto, light, dark
    std::string layout = "horizontal";   // horizontal, vertical
    int page_size = 6;                   // 5..9
    bool ai_enabled = true;              // local Qwen3-0.6B neural refinement
    int ai_debounce_ms = 220;
    int ai_idle_sleep_sec = 120;
    int ai_threads = 3;
    int ai_gpu_layers = 0;               // 0 = CPU AVX2 safe default on Windows; >0 for GPU if built with Vulkan
    std::string model_path;              // optional override path to GGUF
    std::string data_dir;                // optional override data dir
    LlmSuggestConfig llm_suggest;        // OpenAI-compatible post-commit next-word LLM auto-suggestions
    CloudPinyinConfig cloud_pinyin;
};

UserConfig load_config(const std::filesystem::path &config_path);
bool save_config(const std::filesystem::path &config_path, const UserConfig &cfg);

} // namespace nexime::engine
