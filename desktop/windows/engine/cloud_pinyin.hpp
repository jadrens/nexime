#pragma once

#include <functional>
#include <optional>
#include <string>
#include <string_view>
#include <vector>

#include "common/protocol.hpp"

namespace nexime::engine {

struct CloudPinyinConfig {
    bool enabled = true;
    std::string provider = "auto";
};

inline bool valid_cloud_provider(std::string_view value) {
    return value == "auto" || value == "baidu" || value == "bing" || value == "google";
}

using CloudCancelled = std::function<bool()>;
using CloudTransport = std::function<std::optional<std::string>(
    std::string_view host, const std::string &path, const CloudCancelled &cancelled)>;
using CloudCandidateFilter = std::function<void(std::vector<proto::CandidateItem> &)>;

CloudTransport default_cloud_transport();
std::vector<proto::CandidateItem> lookup_cloud_pinyin(
    const CloudTransport &transport, const CloudCancelled &cancelled,
    std::string_view provider, const std::vector<std::string> &syllables, bool delimited,
    const CloudCandidateFilter &filter = {});

} // namespace nexime::engine
