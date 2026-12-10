#pragma once

#include <string>
#include <string_view>

#include "common/protocol.hpp"

namespace nexime::engine {

/// Convert UTF-8 text to Simplified Chinese (`t2s`, OpenCC-equivalent FMM).
std::string to_simplified_chinese(std::string_view text);

/// Convert UTF-8 text to Traditional Chinese (`s2t`, OpenCC-equivalent FMM).
std::string to_traditional_chinese(std::string_view text);

/// Normalize UTF-8 text into `"simplified"` (default) or `"traditional"`.
std::string normalize_chinese_script(std::string_view text, std::string_view output_script);

/// Normalize a candidate item at the centralized output boundary.
void normalize_candidate_script(proto::CandidateItem &cand, std::string_view output_script);

} // namespace nexime::engine
