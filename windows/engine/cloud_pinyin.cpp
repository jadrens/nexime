#include "engine/cloud_pinyin.hpp"

#include <algorithm>
#include <unordered_set>

#include <nlohmann/json.hpp>

#include "common/utf8_win.hpp"
#include "engine/chinese_script.hpp"
#include "engine/pipeline.hpp"

#ifdef _WIN32
#include <winhttp.h>
#undef MOD_ALT
#undef MOD_SHIFT
#undef MOD_CTRL
#endif

#include "engine/pipeline_internal.hpp"

namespace nexime::engine {
namespace {

constexpr size_t kMaxResponseBytes = 32 * 1024;
constexpr size_t kMaxCandidates = 5;
using nlohmann::json;

#ifdef _WIN32
struct InternetHandle {
    HINTERNET value;
    ~InternetHandle() { if (value) WinHttpCloseHandle(value); }
};

std::optional<std::string> http_get(std::string_view host, const std::string &path, const CloudCancelled &cancelled) {
    InternetHandle session{WinHttpOpen(L"Nexime", WINHTTP_ACCESS_TYPE_DEFAULT_PROXY,
        WINHTTP_NO_PROXY_NAME, WINHTTP_NO_PROXY_BYPASS, 0)};
    if (!session.value || cancelled()) return std::nullopt;
    WinHttpSetTimeouts(session.value, 900, 900, 1100, 1100);
    InternetHandle connection{WinHttpConnect(session.value, util::utf8_to_wide(host).c_str(), INTERNET_DEFAULT_HTTPS_PORT, 0)};
    if (!connection.value) return std::nullopt;
    InternetHandle request{WinHttpOpenRequest(connection.value, L"GET", util::utf8_to_wide(path).c_str(),
        nullptr, WINHTTP_NO_REFERER, WINHTTP_DEFAULT_ACCEPT_TYPES, WINHTTP_FLAG_SECURE)};
    if (!request.value) return std::nullopt;
    DWORD redirects = WINHTTP_OPTION_REDIRECT_POLICY_NEVER;
    if (!WinHttpSetOption(request.value, WINHTTP_OPTION_REDIRECT_POLICY, &redirects, sizeof(redirects)) ||
        cancelled() || !WinHttpSendRequest(request.value, WINHTTP_NO_ADDITIONAL_HEADERS, 0,
            WINHTTP_NO_REQUEST_DATA, 0, 0, 0) || cancelled() ||
        !WinHttpReceiveResponse(request.value, nullptr)) return std::nullopt;
    DWORD status = 0, status_size = sizeof(status);
    if (!WinHttpQueryHeaders(request.value, WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
            WINHTTP_HEADER_NAME_BY_INDEX, &status, &status_size, WINHTTP_NO_HEADER_INDEX) ||
        status < 200 || status >= 300) return std::nullopt;
    std::string body;
    char buffer[4096];
    while (!cancelled()) {
        DWORD count = 0;
        if (!WinHttpReadData(request.value, buffer, sizeof(buffer), &count) ||
            body.size() + count > kMaxResponseBytes) return std::nullopt;
        if (!count) return body;
        body.append(buffer, count);
    }
    return std::nullopt;
}
#endif

std::vector<proto::CandidateItem> parse_cloud(
    std::string body, std::string_view provider, const std::vector<std::string> &syllables,
    std::string_view query) {
    if (body.size() > kMaxResponseBytes) return {};
    if (provider == "bing") {
        auto first = body.find('{'), last = body.rfind('}');
        if (first == std::string::npos || last < first) return {};
        body = body.substr(first, last - first + 1);
    }
    const auto root = json::parse(body, nullptr, false);
    json list = json::array();
    json lengths = json::array();
    if (provider == "google") {
        if (!root.is_array() || root.size() < 2 || root[0] != "SUCCESS" ||
            !root[1].is_array() || root[1].empty()) return {};
        const auto &group = root[1][0];
        if (!group.is_array() || group.size() < 2 || !group[1].is_array()) return {};
        list = group[1];
        if (group.size() > 3 && group[3].is_object() && group[3].contains("matched_length") &&
            group[3]["matched_length"].is_array()) lengths = group[3]["matched_length"];
    } else if (provider == "baidu") {
        if (!root.is_object() || !root.contains("g") || !root["g"].is_array()) return {};
        for (const auto &item : root["g"]) if (item.is_object() && item.contains("q")) list.push_back(item["q"]);
    } else {
        if (!root.is_object() || !root.contains("AS") || !root["AS"].is_object() ||
            !root["AS"].contains("Results") || !root["AS"]["Results"].is_array()) return {};
        for (const auto &result : root["AS"]["Results"]) {
            if (!result.is_object() || !result.contains("Suggests") || !result["Suggests"].is_array()) continue;
            for (const auto &item : result["Suggests"]) {
                if (item.is_object() && item.contains("Txt")) list.push_back(item["Txt"]);
            }
        }
    }
    std::unordered_set<std::string> seen;
    std::vector<proto::CandidateItem> words;
    for (size_t i = 0; i < list.size(); ++i) {
        if (!list[i].is_string()) continue;
        auto text = list[i].get<std::string>();
        const auto first = text.find_first_not_of(" \t\r\n");
        if (first == std::string::npos) continue;
        text = text.substr(first, text.find_last_not_of(" \t\r\n") - first + 1);
        size_t han = 0, length = 0, pos = 0;
        bool valid = true;
        while (pos < text.size()) {
            const auto cp = util::utf8_decode_one(text, pos);
            ++length;
            if (util::is_hanzi_codepoint(cp)) ++han;
            else if (!((cp >= 'A' && cp <= 'Z') || (cp >= 'a' && cp <= 'z') ||
                       (cp >= '0' && cp <= '9'))) { valid = false; break; }
        }
        if (!valid || !han) continue;
        size_t consumed = syllables.size();
        if (i < lengths.size() && !lengths[i].is_null()) {
            if (!lengths[i].is_number_unsigned()) continue;
            const auto matched = lengths[i].get<size_t>();
            if (matched == 0 || matched > query.size()) continue;
            std::string prefix(query.substr(0, matched));
            prefix.erase(std::remove(prefix.begin(), prefix.end(), '\''), prefix.end());
            consumed = 0;
            std::string expanded;
            for (const auto &syllable : syllables) {
                expanded += syllable;
                ++consumed;
                if (expanded.size() >= prefix.size()) break;
            }
            if (expanded != prefix) continue;
        } else if (provider == "google" && han == length) {
            consumed = std::min(han, syllables.size());
        }
        if ((provider != "google" && han != consumed) || !seen.insert(text).second) continue;
        proto::CandidateItem word;
        word.text = std::move(text);
        word.source = "cloud_pinyin";
        word.comment = "\u4E91";
        word.consumed_syllables = static_cast<int>(consumed);
        words.push_back(std::move(word));
    }
    return words;
}

} // namespace

CloudTransport default_cloud_transport() {
#ifdef _WIN32
    return http_get;
#else
    return {};
#endif
}

std::vector<proto::CandidateItem> lookup_cloud_pinyin(
    const CloudTransport &transport, const CloudCancelled &cancelled,
    std::string_view provider, const std::vector<std::string> &syllables, bool delimited,
    const CloudCandidateFilter &filter) {
    if (!transport || syllables.empty() || cancelled()) return {};
    std::string clean, google, google_encoded;
    for (const auto &syllable : syllables) {
        if (delimited && !google.empty()) { google += '\''; google_encoded += "%27"; }
        clean += syllable;
        google += syllable;
        google_encoded += syllable;
    }
    if (clean.find_first_not_of("abcdefghijklmnopqrstuvwxyz") != std::string::npos) return {};
    for (std::string_view name : {"baidu", "bing", "google"}) {
        if (cancelled()) return {};
        if (provider != "auto" && provider != name) continue;
        std::optional<std::string> response;
        if (name == "baidu") response = transport("www.baidu.com", "/sugrec?prod=pc&wd=" + clean, cancelled);
        else if (name == "bing") response = transport("api.bing.com", "/qsonhs.aspx?type=cb&mkt=zh-CN&q=" + clean, cancelled);
        else response = transport("inputtools.google.com",
            "/request?text=" + google_encoded + "&itc=zh-t-i0-pinyin&num=5&cp=0&cs=1&ie=utf-8&oe=utf-8&app=nexime", cancelled);
        if (!response || cancelled()) continue;
        auto words = parse_cloud(std::move(*response), name, syllables, name == "google" ? google : clean);
        if (filter && !words.empty()) filter(words);
        if (!words.empty()) {
            if (words.size() > kMaxCandidates) words.resize(kMaxCandidates);
            for (size_t i = 0; i < words.size(); ++i) words[i].score = static_cast<double>(kMaxCandidates - i);
            return words;
        }
    }
    return {};
}

void NeximeEngine::cancel_cloud_locked(Session &s) {
    s.clear_async_candidates();
    if (s.ic != active_ic_) return;
    cloud_epoch_.fetch_add(1);
    pending_cloud_task_.reset();
    cloud_cv_.notify_one();
}

void NeximeEngine::schedule_cloud_locked(const Session &s) {
    const auto &input = s.expanded;
    if (!cfg_.cloud_pinyin.enabled || !cloud_transport_ || cloud_stop_ || english_mode_ ||
        s.private_mode || s.ic != active_ic_ || s.raw_input.empty() || input.aux_filter ||
        input.syllables.size() < 2 || input.clean_pinyin.size() < 4) return;
    if (input.clean_pinyin.find_first_not_of("abcdefghijklmnopqrstuvwxyz") != std::string::npos) return;
    const auto &valid = valid_syllables();
    if (input.clean_pinyin.size() > 6 && !std::all_of(input.syllables.begin(), input.syllables.end(),
        [&](const auto &syllable) { return valid.count(syllable) || syllable == "lue" || syllable == "nue"; })) return;
    const bool delimited = input.is_shuangpin || s.raw_input.find('\'') != std::string::npos ||
        std::any_of(input.syllables.begin() + 1, input.syllables.end(), [](const auto &syllable) {
            return !syllable.empty() && std::string_view("aoe").find(syllable.front()) != std::string_view::npos;
        });
    pending_cloud_task_ = CloudTask{
        s.ic, s.raw_input, cfg_.cloud_pinyin.provider, input.syllables, s.compose_gen,
        cloud_epoch_.load(), delimited, std::chrono::steady_clock::now() + std::chrono::milliseconds(180),
    };
    cloud_cv_.notify_one();
}

void NeximeEngine::set_cloud_transport_for_testing(CloudTransport transport) {
    std::lock_guard<std::mutex> lock(mu_);
    cloud_transport_ = std::move(transport);
}

void NeximeEngine::cloud_worker_loop() {
    std::unique_lock<std::mutex> lock(mu_);
    for (;;) {
        cloud_cv_.wait(lock, [&] { return cloud_stop_ || pending_cloud_task_.has_value(); });
        if (cloud_stop_) return;
        auto due = pending_cloud_task_->due;
        const auto epoch = pending_cloud_task_->epoch;
        if (cloud_cv_.wait_until(lock, due, [&] { return cloud_stop_ || cloud_epoch_.load() != epoch; })) continue;
        auto task = std::move(*pending_cloud_task_);
        pending_cloud_task_.reset();
        const auto is_current = [&](const Session &s) {
            return cloud_epoch_.load() == epoch && !s.private_mode && !english_mode_ &&
                active_ic_ == task.ic && s.compose_gen == task.generation && s.raw_input == task.raw;
        };
        const auto start = sessions_.find(task.ic);
        if (start == sessions_.end() || !is_current(start->second)) continue;
        auto transport = cloud_transport_;
        const auto filter = [&](std::vector<proto::CandidateItem> &words) {
            lock.lock();
            const auto current = sessions_.find(task.ic);
            if (current == sessions_.end() || !is_current(current->second)) {
                words.clear();
            } else {
                std::unordered_set<std::string> seen;
                const auto key = [&](const proto::CandidateItem &word) {
                    const auto count = word.consumed_syllables ? word.consumed_syllables : static_cast<int>(task.syllables.size());
                    return word.text + ":" + std::to_string(count);
                };
                for (const auto &local : current->second.all_candidates) {
                    if (local.source != "raw_fallback") seen.insert(key(local));
                }
                for (auto &word : words) normalize_candidate_script(word, cfg_.output_script);
                std::erase_if(words, [&](const auto &word) {
                    return !seen.insert(key(word)).second;
                });
            }
            if (words.empty()) lock.unlock();
        };
        lock.unlock();
        auto words = lookup_cloud_pinyin(transport, [&] { return cloud_epoch_.load() != epoch; },
            task.provider, task.syllables, task.delimited, filter);
        if (words.empty()) {
            lock.lock();
            continue;
        }
        auto &s = sessions_.at(task.ic);
        for (auto &word : words) {
            word.id = "cloud_" + std::to_string(epoch) + "_" + std::to_string(s.async_candidates.size());
            s.async_candidates.push_back(std::move(word));
        }
        if (!s.async_candidates.empty() && async_cb_) {
            const auto cb = async_cb_;
            const auto reply = make_reply_locked(s, true);
            lock.unlock();
            cb(reply);
            lock.lock();
        }
    }
}

std::optional<proto::KeyReply> NeximeEngine::handle_cloud_keys_locked(
    Session &s, uint32_t sym, std::string_view bare, char ch, uint32_t states) {
    using namespace detail;
    const int count = static_cast<int>(s.async_candidates.size());
    if (count == 0 || (states & (proto::MOD_CTRL | proto::MOD_ALT | proto::MOD_SUPER))) return std::nullopt;
    if (is_down_key(sym, bare)) {
        if (s.async_cursor < 0) s.async_cursor = 0;
        return make_reply_locked(s, true);
    }
    if (s.async_cursor < 0) return std::nullopt;
    if (is_up_key(sym, bare)) {
        s.async_cursor = -1;
    } else if (is_left_key(sym, bare) || is_right_key(sym, bare)) {
        s.async_cursor = (s.async_cursor + (is_left_key(sym, bare) ? count - 1 : 1)) % count;
    } else if ((states & proto::MOD_SHIFT) == 0 &&
               (is_space_key(sym, bare, ch) || is_return_key(sym, bare) || (ch >= '1' && ch <= '9'))) {
        const int index = ch >= '1' && ch <= '9' ? ch - '1' : s.async_cursor;
        if (index >= count) return make_reply_locked(s, true);
        auto commit = execute_candidate_locked(s, s.async_candidates[static_cast<size_t>(index)]);
        return make_reply_locked(s, true, commit);
    } else {
        return std::nullopt;
    }
    return make_reply_locked(s, true);
}

} // namespace nexime::engine
