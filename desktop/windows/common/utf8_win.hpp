#pragma once

#include <cstdint>
#include <filesystem>
#include <string>
#include <string_view>
#include <vector>

#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#include <shlobj.h>
#endif

namespace nexime::util {

// UTF-8 codepoint helpers (platform-independent)
inline size_t utf8_codepoint_count(std::string_view s) {
    size_t count = 0;
    for (unsigned char c : s) {
        if ((c & 0xC0) != 0x80) ++count;
    }
    return count;
}

inline std::vector<std::string> utf8_split_chars(std::string_view s) {
    std::vector<std::string> out;
    size_t i = 0;
    while (i < s.size()) {
        unsigned char c = static_cast<unsigned char>(s[i]);
        size_t len = 1;
        if ((c & 0x80) == 0x00) len = 1;
        else if ((c & 0xE0) == 0xC0) len = 2;
        else if ((c & 0xF0) == 0xE0) len = 3;
        else if ((c & 0xF8) == 0xF0) len = 4;
        if (i + len > s.size()) len = s.size() - i;
        out.emplace_back(s.substr(i, len));
        i += len;
    }
    return out;
}

inline std::string utf8_pop_back(std::string_view s) {
    if (s.empty()) return {};
    size_t i = s.size() - 1;
    while (i > 0 && (static_cast<unsigned char>(s[i]) & 0xC0) == 0x80) {
        --i;
    }
    return std::string(s.substr(0, i));
}

inline std::string utf8_tail_codepoints(std::string_view s, size_t max_cps) {
    if (max_cps == 0 || s.empty()) return {};
    auto chars = utf8_split_chars(s);
    if (chars.size() <= max_cps) return std::string(s);
    std::string out;
    for (size_t i = chars.size() - max_cps; i < chars.size(); ++i) {
        out += chars[i];
    }
    return out;
}

inline bool is_hanzi_codepoint(uint32_t cp) {
    return (cp >= 0x4E00 && cp <= 0x9FFF) ||
           (cp >= 0x3400 && cp <= 0x4DBF) ||
           (cp >= 0xF900 && cp <= 0xFAFF) ||
           (cp >= 0x20000 && cp <= 0x2EBEF);
}

inline uint32_t utf8_decode_one(std::string_view s, size_t &pos) {
    if (pos >= s.size()) return 0;
    unsigned char c0 = static_cast<unsigned char>(s[pos]);
    if (c0 < 0x80) {
        pos += 1;
        return c0;
    }
    if ((c0 & 0xE0) == 0xC0 && pos + 1 < s.size()) {
        uint32_t cp = ((c0 & 0x1F) << 6) | (static_cast<unsigned char>(s[pos + 1]) & 0x3F);
        pos += 2;
        return cp;
    }
    if ((c0 & 0xF0) == 0xE0 && pos + 2 < s.size()) {
        uint32_t cp = ((c0 & 0x0F) << 12) |
                      ((static_cast<unsigned char>(s[pos + 1]) & 0x3F) << 6) |
                      (static_cast<unsigned char>(s[pos + 2]) & 0x3F);
        pos += 3;
        return cp;
    }
    if ((c0 & 0xF8) == 0xF0 && pos + 3 < s.size()) {
        uint32_t cp = ((c0 & 0x07) << 18) |
                      ((static_cast<unsigned char>(s[pos + 1]) & 0x3F) << 12) |
                      ((static_cast<unsigned char>(s[pos + 2]) & 0x3F) << 6) |
                      (static_cast<unsigned char>(s[pos + 3]) & 0x3F);
        pos += 4;
        return cp;
    }
    pos += 1;
    return 0xFFFD;
}

inline bool is_all_hanzi(std::string_view s) {
    if (s.empty()) return false;
    size_t pos = 0;
    size_t count = 0;
    while (pos < s.size()) {
        uint32_t cp = utf8_decode_one(s, pos);
        if (!is_hanzi_codepoint(cp)) return false;
        ++count;
    }
    return count > 0;
}

#ifdef _WIN32
inline std::wstring utf8_to_wide(std::string_view s) {
    if (s.empty()) return {};
    int needed = MultiByteToWideChar(
        CP_UTF8, 0, s.data(), static_cast<int>(s.size()), nullptr, 0);
    if (needed <= 0) return {};
    std::wstring out(static_cast<size_t>(needed), L'\0');
    MultiByteToWideChar(
        CP_UTF8, 0, s.data(), static_cast<int>(s.size()), out.data(), needed);
    return out;
}

inline std::string wide_to_utf8(std::wstring_view ws) {
    if (ws.empty()) return {};
    int needed = WideCharToMultiByte(
        CP_UTF8, 0, ws.data(), static_cast<int>(ws.size()), nullptr, 0, nullptr, nullptr);
    if (needed <= 0) return {};
    std::string out(static_cast<size_t>(needed), '\0');
    WideCharToMultiByte(
        CP_UTF8, 0, ws.data(), static_cast<int>(ws.size()), out.data(), needed, nullptr, nullptr);
    return out;
}

inline std::filesystem::path path_from_utf8(std::string_view utf8) {
    return std::filesystem::path(utf8_to_wide(utf8));
}

inline std::string path_to_utf8(const std::filesystem::path &p) {
    return wide_to_utf8(p.wstring());
}

inline std::filesystem::path get_local_data_dir() {
    if (const wchar_t *env = _wgetenv(L"NEXIME_DATA_DIR"); env && env[0]) {
        return std::filesystem::path(env);
    }
    PWSTR known = nullptr;
    if (SUCCEEDED(SHGetKnownFolderPath(FOLDERID_LocalAppData, 0, nullptr, &known)) && known) {
        std::filesystem::path p = std::filesystem::path(known) / L"Nexime";
        CoTaskMemFree(known);
        return p;
    }
    if (const wchar_t *env = _wgetenv(L"LOCALAPPDATA"); env && env[0]) {
        return std::filesystem::path(env) / L"Nexime";
    }
    return std::filesystem::path(L"C:\\ProgramData\\Nexime");
}

inline std::filesystem::path get_config_dir() {
    if (const wchar_t *env = _wgetenv(L"NEXIME_CONFIG_DIR"); env && env[0]) {
        return std::filesystem::path(env);
    }
    PWSTR known = nullptr;
    if (SUCCEEDED(SHGetKnownFolderPath(FOLDERID_RoamingAppData, 0, nullptr, &known)) && known) {
        std::filesystem::path p = std::filesystem::path(known) / L"Nexime";
        CoTaskMemFree(known);
        return p;
    }
    return get_local_data_dir();
}

inline std::filesystem::path get_exe_dir() {
    wchar_t buf[MAX_PATH * 4]{};
    DWORD n = GetModuleFileNameW(nullptr, buf, static_cast<DWORD>(std::size(buf)));
    if (n == 0) return {};
    return std::filesystem::path(std::wstring_view(buf, n)).parent_path();
}

inline DWORD current_session_id() {
    DWORD sid = 0;
    ProcessIdToSessionId(GetCurrentProcessId(), &sid);
    return sid;
}
#else
inline std::filesystem::path path_from_utf8(std::string_view utf8) {
    return std::filesystem::path(std::string(utf8));
}
inline std::string path_to_utf8(const std::filesystem::path &p) {
    return p.string();
}
inline std::filesystem::path get_local_data_dir() {
    if (const char *env = std::getenv("NEXIME_DATA_DIR"); env && env[0]) {
        return std::filesystem::path(env);
    }
    if (const char *home = std::getenv("HOME"); home && home[0]) {
        return std::filesystem::path(home) / ".local" / "share" / "nexime";
    }
    return std::filesystem::temp_directory_path() / "nexime";
}
inline std::filesystem::path get_config_dir() {
    if (const char *env = std::getenv("NEXIME_CONFIG_DIR"); env && env[0]) {
        return std::filesystem::path(env);
    }
    if (const char *home = std::getenv("HOME"); home && home[0]) {
        return std::filesystem::path(home) / ".config" / "nexime";
    }
    return get_local_data_dir();
}
#endif

} // namespace nexime::util
