#pragma once

#include <cctype>
#include <chrono>
#include <cstdint>
#include <string>
#include <string_view>
#include <unordered_map>

#include "common/protocol.hpp"

namespace nexime::engine::detail {

inline constexpr int64_t kShiftTapTimeoutMs = 300;
inline constexpr size_t kMaxCtxChars = 96;

// Additional X11 / Fcitx5 keypad keysyms for completeness
inline constexpr uint32_t kSymKpTab = 65417;
inline constexpr uint32_t kSymKpHome = 65429;
inline constexpr uint32_t kSymKpLeft = 65430;
inline constexpr uint32_t kSymKpUp = 65431;
inline constexpr uint32_t kSymKpRight = 65432;
inline constexpr uint32_t kSymKpDown = 65433;
inline constexpr uint32_t kSymKpPageUp = 65434;
inline constexpr uint32_t kSymKpPageDown = 65435;
inline constexpr uint32_t kSymKpEnd = 65436;
inline constexpr uint32_t kSymKpMultiply = 65450;
inline constexpr uint32_t kSymKpAdd = 65451;
inline constexpr uint32_t kSymKpSeparator = 65452;
inline constexpr uint32_t kSymKpSubtract = 65453;
inline constexpr uint32_t kSymKpDecimal = 65454;
inline constexpr uint32_t kSymKpDivide = 65455;
inline constexpr uint32_t kSymKpEqual = 65469;

inline int64_t steady_now_ms() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

inline std::string to_lower_ascii(std::string_view s) {
    std::string out;
    out.reserve(s.size());
    for (unsigned char c : s) {
        if (c >= 'A' && c <= 'Z') out.push_back(static_cast<char>(c + 32));
        else out.push_back(static_cast<char>(c));
    }
    return out;
}

inline std::string trim_ascii(std::string_view s) {
    size_t a = 0;
    while (a < s.size() && std::isspace(static_cast<unsigned char>(s[a]))) ++a;
    size_t b = s.size();
    while (b > a && std::isspace(static_cast<unsigned char>(s[b - 1]))) --b;
    return std::string(s.substr(a, b - a));
}

inline bool starts_with(std::string_view s, std::string_view prefix) {
    return s.size() >= prefix.size() && s.compare(0, prefix.size(), prefix) == 0;
}

inline bool ends_with(std::string_view s, std::string_view suffix) {
    return s.size() >= suffix.size() &&
           s.compare(s.size() - suffix.size(), suffix.size(), suffix) == 0;
}

inline std::string strip_whitespace(std::string_view s) {
    std::string out;
    out.reserve(s.size());
    for (unsigned char c : s) {
        if (!std::isspace(c)) out.push_back(static_cast<char>(c));
    }
    return out;
}

inline std::string strip_key_modifiers(std::string_view key) {
    size_t pos = key.rfind('+');
    if (pos == std::string_view::npos) return std::string(key);
    return std::string(key.substr(pos + 1));
}

inline bool is_shift_sym(uint32_t sym, std::string_view bare) {
    return sym == proto::SYM_SHIFT_L || sym == proto::SYM_SHIFT_R ||
           bare == "Shift_L" || bare == "Shift_R" || bare == "Shift";
}

inline bool is_shift_tab_key(uint32_t sym, std::string_view bare, uint32_t states) {
    if (sym == proto::SYM_ISO_LEFT_TAB || bare == "ISO_Left_Tab") return true;
    return (sym == proto::SYM_TAB || sym == kSymKpTab || bare == "Tab" || bare == "KP_Tab") &&
           ((states & proto::MOD_SHIFT) != 0);
}

inline bool is_tab_key(uint32_t sym, std::string_view bare) {
    return sym == proto::SYM_TAB || sym == kSymKpTab || bare == "Tab" || bare == "KP_Tab";
}

inline bool is_left_key(uint32_t sym, std::string_view bare) {
    return sym == proto::SYM_LEFT || sym == kSymKpLeft || bare == "Left" || bare == "KP_Left";
}

inline bool is_right_key(uint32_t sym, std::string_view bare) {
    return sym == proto::SYM_RIGHT || sym == kSymKpRight || bare == "Right" || bare == "KP_Right";
}

inline bool is_up_key(uint32_t sym, std::string_view bare) {
    return sym == proto::SYM_UP || sym == kSymKpUp || bare == "Up" || bare == "KP_Up";
}

inline bool is_down_key(uint32_t sym, std::string_view bare) {
    return sym == proto::SYM_DOWN || sym == kSymKpDown || bare == "Down" || bare == "KP_Down";
}

inline bool is_page_up_key(uint32_t sym, std::string_view bare) {
    return sym == proto::SYM_PAGE_UP || sym == kSymKpPageUp ||
           bare == "Page_Up" || bare == "Prior" || bare == "KP_Page_Up" || bare == "KP_Prior";
}

inline bool is_page_down_key(uint32_t sym, std::string_view bare) {
    return sym == proto::SYM_PAGE_DOWN || sym == kSymKpPageDown ||
           bare == "Page_Down" || bare == "Next" || bare == "KP_Page_Down" || bare == "KP_Next";
}

inline bool is_home_or_end_key(uint32_t sym, std::string_view bare) {
    return sym == proto::SYM_HOME || sym == kSymKpHome ||
           sym == proto::SYM_END || sym == kSymKpEnd ||
           bare == "Home" || bare == "KP_Home" || bare == "End" || bare == "KP_End";
}

inline bool is_delete_key(uint32_t sym, std::string_view bare) {
    return sym == proto::SYM_DELETE || sym == proto::SYM_KP_DELETE ||
           bare == "Delete" || bare == "KP_Delete";
}

inline bool is_return_key(uint32_t sym, std::string_view bare) {
    return sym == proto::SYM_RETURN || sym == proto::SYM_KP_ENTER ||
           bare == "Return" || bare == "KP_Enter" || bare == "Enter";
}

inline bool is_backspace_key(uint32_t sym, std::string_view bare) {
    return sym == proto::SYM_BACKSPACE || bare == "BackSpace" || bare == "Backspace";
}

inline bool is_escape_key(uint32_t sym, std::string_view bare) {
    return sym == proto::SYM_ESCAPE || bare == "Escape" || bare == "Esc";
}

inline bool is_space_key(uint32_t sym, std::string_view bare, char ch) {
    return sym == proto::SYM_SPACE || sym == proto::SYM_KP_SPACE ||
           bare == "space" || bare == "Space" || bare == "KP_Space" || ch == ' ';
}

inline char extract_printable_char(uint32_t sym, std::string_view bare) {
    if (sym >= 32 && sym <= 126) {
        return static_cast<char>(sym);
    }
    if (sym >= proto::SYM_KP_0 && sym <= proto::SYM_KP_9) {
        return static_cast<char>('0' + (sym - proto::SYM_KP_0));
    }
    switch (sym) {
        case proto::SYM_KP_SPACE: return ' ';
        case kSymKpMultiply: return '*';
        case kSymKpAdd: return '+';
        case kSymKpSeparator: return ',';
        case kSymKpSubtract: return '-';
        case kSymKpDecimal: return '.';
        case kSymKpDivide: return '/';
        case kSymKpEqual: return '=';
        default: break;
    }

    if (bare.size() == 1 && static_cast<unsigned char>(bare[0]) >= 32 &&
        static_cast<unsigned char>(bare[0]) <= 126) {
        return bare[0];
    }

    static const std::unordered_map<std::string_view, char> kKeyNameToAscii = {
        {"space", ' '}, {"Space", ' '}, {"exclam", '!'}, {"quotedbl", '"'},
        {"numbersign", '#'}, {"dollar", '$'}, {"percent", '%'}, {"ampersand", '&'},
        {"apostrophe", '\''}, {"parenleft", '('}, {"parenright", ')'}, {"asterisk", '*'},
        {"plus", '+'}, {"comma", ','}, {"minus", '-'}, {"period", '.'},
        {"slash", '/'}, {"colon", ':'}, {"semicolon", ';'}, {"less", '<'},
        {"equal", '='}, {"greater", '>'}, {"question", '?'}, {"at", '@'},
        {"bracketleft", '['}, {"backslash", '\\'}, {"bracketright", ']'},
        {"asciicircum", '^'}, {"underscore", '_'}, {"grave", '`'}, {"braceleft", '{'},
        {"bar", '|'}, {"braceright", '}'}, {"asciitilde", '~'},
        {"KP_Space", ' '}, {"KP_Multiply", '*'}, {"KP_Add", '+'}, {"KP_Separator", ','},
        {"KP_Subtract", '-'}, {"KP_Decimal", '.'}, {"KP_Divide", '/'}, {"KP_Equal", '='},
        {"KP_0", '0'}, {"KP_1", '1'}, {"KP_2", '2'}, {"KP_3", '3'}, {"KP_4", '4'},
        {"KP_5", '5'}, {"KP_6", '6'}, {"KP_7", '7'}, {"KP_8", '8'}, {"KP_9", '9'},
    };
    auto it = kKeyNameToAscii.find(bare);
    if (it != kKeyNameToAscii.end()) return it->second;
    return 0;
}

inline char extract_ctrl_letter(uint32_t sym, std::string_view bare) {
    if (sym >= 'A' && sym <= 'Z') return static_cast<char>(sym + 32);
    if (sym >= 'a' && sym <= 'z') return static_cast<char>(sym);
    if (bare.size() == 1) {
        unsigned char c = static_cast<unsigned char>(bare[0]);
        if (c >= 'A' && c <= 'Z') return static_cast<char>(c + 32);
        if (c >= 'a' && c <= 'z') return static_cast<char>(c);
    }
    return 0;
}

inline bool is_freeform_arg_command(std::string_view raw) {
    if (starts_with(raw, "=")) return true;
    std::string lower = to_lower_ascii(raw);
    if (lower == "/calc" || starts_with(lower, "/calc ") ||
        lower == "/rmb" || starts_with(lower, "/rmb ") ||
        lower == "/u" || starts_with(lower, "/u ") ||
        lower == "/unicode" || starts_with(lower, "/unicode ")) {
        return true;
    }
    if (starts_with(lower, "/") && lower.find(' ') != std::string::npos) {
        if (!starts_with(lower, "/schema") && !starts_with(lower, "/ui") &&
            !starts_with(lower, "/plugins") && !starts_with(lower, "/settings")) {
            return true;
        }
    }
    return false;
}

inline bool is_phonetic_learnable_source(std::string_view src) {
    return src == "user_dict" || src == "sqlite_lexicon" || src == "lexicon_acg" ||
           src == "sentence_dag" || src == "single_chars" || src == "custom_phrase" ||
           src == "qwen_daemon";
}

} // namespace nexime::engine::detail
