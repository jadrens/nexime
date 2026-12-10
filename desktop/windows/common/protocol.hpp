#pragma once

#include <cstdint>
#include <string>
#include <vector>

// Win32 <winuser.h> defines MOD_ALT / MOD_CONTROL / MOD_SHIFT / MOD_WIN as macros.
// Undefine colliding names before declaring nexime::proto constants.
#ifdef MOD_SHIFT
#undef MOD_SHIFT
#endif
#ifdef MOD_ALT
#undef MOD_ALT
#endif
#ifdef MOD_CTRL
#undef MOD_CTRL
#endif
#ifdef MOD_CAPS
#undef MOD_CAPS
#endif
#ifdef MOD_SUPER
#undef MOD_SUPER
#endif

namespace nexime::proto {

// KeyState bitmask matching PROTOCOL.md (Fcitx5-compatible)
inline constexpr uint32_t MOD_SHIFT = 1u << 0; // 1
inline constexpr uint32_t MOD_CAPS  = 1u << 1; // 2
inline constexpr uint32_t MOD_CTRL  = 1u << 2; // 4
inline constexpr uint32_t MOD_ALT   = 1u << 3; // 8
inline constexpr uint32_t MOD_SUPER = 1u << 6; // 64

// Standard X11 / Fcitx5 KeySyms used in PROTOCOL.md
inline constexpr uint32_t SYM_SPACE        = 32;
inline constexpr uint32_t SYM_GRAVE        = 96;
inline constexpr uint32_t SYM_BACKSPACE    = 65288;
inline constexpr uint32_t SYM_TAB          = 65289;
inline constexpr uint32_t SYM_ISO_LEFT_TAB = 65056;
inline constexpr uint32_t SYM_RETURN       = 65293;
inline constexpr uint32_t SYM_ESCAPE       = 65307;
inline constexpr uint32_t SYM_HOME         = 65360;
inline constexpr uint32_t SYM_LEFT         = 65361;
inline constexpr uint32_t SYM_UP           = 65362;
inline constexpr uint32_t SYM_RIGHT        = 65363;
inline constexpr uint32_t SYM_DOWN         = 65364;
inline constexpr uint32_t SYM_PAGE_UP      = 65365;
inline constexpr uint32_t SYM_PAGE_DOWN    = 65366;
inline constexpr uint32_t SYM_END          = 65367;
inline constexpr uint32_t SYM_DELETE       = 65535;
inline constexpr uint32_t SYM_KP_SPACE     = 65408;
inline constexpr uint32_t SYM_KP_ENTER     = 65421;
inline constexpr uint32_t SYM_KP_DELETE    = 65439;
inline constexpr uint32_t SYM_KP_0         = 65456;
inline constexpr uint32_t SYM_KP_9         = 65465;
inline constexpr uint32_t SYM_F4           = 65473;
inline constexpr uint32_t SYM_SHIFT_L      = 65505;
inline constexpr uint32_t SYM_SHIFT_R      = 65506;

struct CursorRect {
    int32_t x = 0;
    int32_t y = 0;
    int32_t w = 2;
    int32_t h = 24;
    double scale = 1.0;
    bool valid = false;
};

struct CandidateItem {
    std::string id;
    std::string text;
    std::string comment;
    std::string badge;
    std::string source;
    double score = 0.0;
    int consumed_syllables = 0; // 0 = full composition, >0 = partial commit
    std::string action;         // optional command action (e.g. "schema:xiaohe", "toggle_typo", "toggle_ai", "ui_scale:1.12", "theme:dark")
};

struct KeyEventRequest {
    std::string ic;
    std::string program;
    uint64_t seq = 0;
    uint32_t sym = 0;
    std::string key;
    uint32_t states = 0;
    bool is_release = false;
    bool password = false;
    bool private_mode = false;
    std::string ctx;
    CursorRect cursor;
};

struct KeyReply {
    std::string ic;
    uint64_t seq = 0;
    bool handled = false;
    std::string commit;
    std::string preedit;
    std::string aux_up;
    std::string sub_mode = "\u4E2D"; // 中
    bool visible = false;
    bool ai_refined = false;
    double ai_latency_ms = 0.0;
    int page = 0;
    int total_pages = 0;
    int page_size = 6;
    int cursor_in_page = 0;
    int total_candidates = 0;
    std::vector<CandidateItem> page_candidates;
    std::vector<CandidateItem> async_candidates;
    int async_cursor = -1;
    bool reserve_async_row = false;
    CursorRect cursor;
};

#ifdef _WIN32
inline std::wstring cmd_pipe_name(uint32_t session_id) {
    return L"\\\\.\\pipe\\nexime-tsf-cmd-" + std::to_wstring(session_id);
}
inline std::wstring evt_pipe_name(uint32_t session_id) {
    return L"\\\\.\\pipe\\nexime-tsf-evt-" + std::to_wstring(session_id);
}
inline std::wstring single_instance_mutex_name(uint32_t session_id) {
    return L"Local\\NeximeServerMutex-" + std::to_wstring(session_id);
}
#endif

} // namespace nexime::proto
