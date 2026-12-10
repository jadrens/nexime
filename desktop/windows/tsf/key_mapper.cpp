#include "tsf/key_mapper.hpp"

#include <array>
#include <string>

#include "common/utf8_win.hpp"

namespace nexime::tsf {

namespace {

constexpr uint32_t kSymControlL = 65507; // 0xFFE3
constexpr uint32_t kSymControlR = 65508; // 0xFFE4
constexpr uint32_t kSymCapsLock = 65509; // 0xFFE5
constexpr uint32_t kSymAltL     = 65513; // 0xFFE9
constexpr uint32_t kSymAltR     = 65514; // 0xFFEA
constexpr uint32_t kSymSuperL   = 65515; // 0xFFEB
constexpr uint32_t kSymSuperR   = 65516; // 0xFFEC

// Shift-modified digits for US-ANSI 0..9: )!@#$%^&*(
constexpr char kShiftedDigits[10] = {
    ')', '!', '@', '#', '$', '%', '^', '&', '*', '('
};

inline void set_ascii_char(proto::KeyEventRequest &out_req, char ch) {
    out_req.sym = static_cast<uint32_t>(static_cast<unsigned char>(ch));
    out_req.key.assign(1, ch);
}

inline bool is_extended_key(LPARAM lParam) {
    return (static_cast<uint32_t>(lParam) & (1u << 24)) != 0;
}

inline UINT resolve_sided_vk(WPARAM vk, LPARAM lParam) {
    UINT sc = static_cast<UINT>((static_cast<uintptr_t>(lParam) >> 16) & 0xFFu);
    if (vk == VK_SHIFT) {
        UINT mapped = MapVirtualKeyW(sc, MAPVK_VSC_TO_VK_EX);
        if (mapped == VK_LSHIFT || mapped == VK_RSHIFT) {
            return mapped;
        }
        return VK_LSHIFT;
    }
    if (vk == VK_CONTROL) {
        return is_extended_key(lParam) ? VK_RCONTROL : VK_LCONTROL;
    }
    if (vk == VK_MENU) {
        return is_extended_key(lParam) ? VK_RMENU : VK_LMENU;
    }
    return static_cast<UINT>(vk);
}

} // namespace

bool is_shift_vk(WPARAM vk) {
    return vk == VK_SHIFT || vk == VK_LSHIFT || vk == VK_RSHIFT;
}

bool is_modifier_vk(WPARAM vk) {
    switch (vk) {
    case VK_SHIFT:
    case VK_LSHIFT:
    case VK_RSHIFT:
    case VK_CONTROL:
    case VK_LCONTROL:
    case VK_RCONTROL:
    case VK_MENU:
    case VK_LMENU:
    case VK_RMENU:
    case VK_LWIN:
    case VK_RWIN:
    case VK_CAPITAL:
    case VK_NUMLOCK:
    case VK_SCROLL:
        return true;
    default:
        return false;
    }
}

uint32_t compute_modifier_states(const BYTE kbd_state[256]) {
    uint32_t states = 0;
    if ((kbd_state[VK_SHIFT] & 0x80) != 0 ||
        (kbd_state[VK_LSHIFT] & 0x80) != 0 ||
        (kbd_state[VK_RSHIFT] & 0x80) != 0) {
        states |= proto::MOD_SHIFT;
    }
    if ((kbd_state[VK_CAPITAL] & 0x01) != 0) {
        states |= proto::MOD_CAPS;
    }
    if ((kbd_state[VK_CONTROL] & 0x80) != 0 ||
        (kbd_state[VK_LCONTROL] & 0x80) != 0 ||
        (kbd_state[VK_RCONTROL] & 0x80) != 0) {
        states |= proto::MOD_CTRL;
    }
    if ((kbd_state[VK_MENU] & 0x80) != 0 ||
        (kbd_state[VK_LMENU] & 0x80) != 0 ||
        (kbd_state[VK_RMENU] & 0x80) != 0) {
        states |= proto::MOD_ALT;
    }
    if ((kbd_state[VK_LWIN] & 0x80) != 0 ||
        (kbd_state[VK_RWIN] & 0x80) != 0) {
        states |= proto::MOD_SUPER;
    }
    return states;
}

void map_win32_key_with_state(
    WPARAM vk,
    LPARAM lParam,
    bool is_release,
    const BYTE kbd_state[256],
    proto::KeyEventRequest &out_req) {
    out_req.states = compute_modifier_states(kbd_state);
    out_req.is_release = is_release;
    out_req.sym = 0;
    out_req.key.clear();

    const bool shift = (out_req.states & proto::MOD_SHIFT) != 0;
    const bool caps  = (out_req.states & proto::MOD_CAPS) != 0;
    const bool ctrl  = (out_req.states & proto::MOD_CTRL) != 0;
    const bool alt   = (out_req.states & proto::MOD_ALT) != 0;
    const bool super = (out_req.states & proto::MOD_SUPER) != 0;

    // 1. Disambiguate Shift_L / Shift_R
    if (is_shift_vk(vk)) {
        UINT sided = resolve_sided_vk(vk, lParam);
        if (sided == VK_RSHIFT) {
            out_req.sym = proto::SYM_SHIFT_R;
            out_req.key = "Shift_R";
        } else {
            out_req.sym = proto::SYM_SHIFT_L;
            out_req.key = "Shift_L";
        }
        return;
    }

    // 2. Other modifiers (never feed to ToUnicodeEx)
    switch (vk) {
    case VK_CONTROL:
    case VK_LCONTROL:
    case VK_RCONTROL: {
        UINT sided = resolve_sided_vk(vk, lParam);
        out_req.sym = (sided == VK_RCONTROL) ? kSymControlR : kSymControlL;
        out_req.key = (sided == VK_RCONTROL) ? "Control_R" : "Control_L";
        return;
    }
    case VK_MENU:
    case VK_LMENU:
    case VK_RMENU: {
        UINT sided = resolve_sided_vk(vk, lParam);
        out_req.sym = (sided == VK_RMENU) ? kSymAltR : kSymAltL;
        out_req.key = (sided == VK_RMENU) ? "Alt_R" : "Alt_L";
        return;
    }
    case VK_LWIN:
        out_req.sym = kSymSuperL;
        out_req.key = "Super_L";
        return;
    case VK_RWIN:
        out_req.sym = kSymSuperR;
        out_req.key = "Super_R";
        return;
    case VK_CAPITAL:
        out_req.sym = kSymCapsLock;
        out_req.key = "Caps_Lock";
        return;
    default:
        break;
    }

    // 3. Special / control / navigation / function keys
    switch (vk) {
    case VK_F4:
        out_req.sym = proto::SYM_F4;
        out_req.key = "F4";
        return;
    case VK_BACK:
        out_req.sym = proto::SYM_BACKSPACE;
        out_req.key = "BackSpace";
        return;
    case VK_RETURN:
        out_req.sym = is_extended_key(lParam) ? proto::SYM_KP_ENTER : proto::SYM_RETURN;
        out_req.key = "Return";
        return;
    case VK_ESCAPE:
        out_req.sym = proto::SYM_ESCAPE;
        out_req.key = "Escape";
        return;
    case VK_TAB:
        if (shift) {
            out_req.sym = proto::SYM_ISO_LEFT_TAB;
            out_req.key = "ISO_Left_Tab";
        } else {
            out_req.sym = proto::SYM_TAB;
            out_req.key = "Tab";
        }
        return;
    case VK_SPACE:
        out_req.sym = proto::SYM_SPACE;
        out_req.key = "space";
        return;
    case VK_LEFT:
        out_req.sym = proto::SYM_LEFT;
        out_req.key = "Left";
        return;
    case VK_UP:
        out_req.sym = proto::SYM_UP;
        out_req.key = "Up";
        return;
    case VK_RIGHT:
        out_req.sym = proto::SYM_RIGHT;
        out_req.key = "Right";
        return;
    case VK_DOWN:
        out_req.sym = proto::SYM_DOWN;
        out_req.key = "Down";
        return;
    case VK_PRIOR:
        out_req.sym = proto::SYM_PAGE_UP;
        out_req.key = "Page_Up";
        return;
    case VK_NEXT:
        out_req.sym = proto::SYM_PAGE_DOWN;
        out_req.key = "Page_Down";
        return;
    case VK_HOME:
        out_req.sym = proto::SYM_HOME;
        out_req.key = "Home";
        return;
    case VK_END:
        out_req.sym = proto::SYM_END;
        out_req.key = "End";
        return;
    case VK_DELETE:
        out_req.sym = proto::SYM_DELETE;
        out_req.key = "Delete";
        return;
    default:
        break;
    }

    // 4. Deterministic US-ANSI letters A..Z
    if (vk >= 'A' && vk <= 'Z') {
        const bool upper = shift ^ caps;
        const char ch = upper
            ? static_cast<char>(vk)
            : static_cast<char>(vk - 'A' + 'a');
        set_ascii_char(out_req, ch);
        return;
    }

    // 5. Deterministic US-ANSI digits 0..9
    if (vk >= '0' && vk <= '9') {
        const size_t idx = static_cast<size_t>(vk - '0');
        const char ch = shift ? kShiftedDigits[idx] : static_cast<char>(vk);
        set_ascii_char(out_req, ch);
        return;
    }

    // 6. Numpad digits 0..9
    if (vk >= VK_NUMPAD0 && vk <= VK_NUMPAD9) {
        const uint32_t digit = static_cast<uint32_t>(vk - VK_NUMPAD0);
        out_req.sym = proto::SYM_KP_0 + digit;
        out_req.key = std::string("KP_") + static_cast<char>('0' + digit);
        return;
    }

    // 7. Deterministic US-ANSI OEM punctuation
    switch (vk) {
    case VK_OEM_3:
        set_ascii_char(out_req, shift ? '~' : '`');
        return;
    case VK_OEM_1:
        set_ascii_char(out_req, shift ? ':' : ';');
        return;
    case VK_OEM_4:
        set_ascii_char(out_req, shift ? '{' : '[');
        return;
    case VK_OEM_6:
        set_ascii_char(out_req, shift ? '}' : ']');
        return;
    case VK_OEM_7:
        set_ascii_char(out_req, shift ? '"' : '\'');
        return;
    case VK_OEM_COMMA:
        set_ascii_char(out_req, shift ? '<' : ',');
        return;
    case VK_OEM_PERIOD:
        set_ascii_char(out_req, shift ? '>' : '.');
        return;
    case VK_OEM_2:
        set_ascii_char(out_req, shift ? '?' : '/');
        return;
    case VK_OEM_5:
        set_ascii_char(out_req, shift ? '|' : '\\');
        return;
    case VK_OEM_MINUS:
        set_ascii_char(out_req, shift ? '_' : '-');
        return;
    case VK_OEM_PLUS:
        set_ascii_char(out_req, shift ? '+' : '=');
        return;
    case VK_MULTIPLY:
        set_ascii_char(out_req, '*');
        return;
    case VK_ADD:
        set_ascii_char(out_req, '+');
        return;
    case VK_SUBTRACT:
        set_ascii_char(out_req, '-');
        return;
    case VK_DECIMAL:
        set_ascii_char(out_req, '.');
        return;
    case VK_DIVIDE:
        set_ascii_char(out_req, '/');
        return;
    default:
        break;
    }

    // 8. Function keys F1..F24 (avoid ToUnicodeEx)
    if (vk >= VK_F1 && vk <= VK_F24) {
        const uint32_t fnum = static_cast<uint32_t>(vk - VK_F1 + 1);
        out_req.sym = 0xFFBEu + (fnum - 1);
        out_req.key = "F" + std::to_string(fnum);
        return;
    }

    // 9. Fallback: ToUnicodeEx ONLY for unknown printable keys, with flag 0x4
    // (Win10 1607+: do not modify keyboard dead-key state) and no Ctrl/Alt/Super.
    if (!ctrl && !alt && !super && vk >= 0x20 && vk <= 0xFF) {
        BYTE clean_state[256]{};
        if (shift) {
            clean_state[VK_SHIFT] = 0x80;
            clean_state[VK_LSHIFT] = 0x80;
        }
        if (caps) {
            clean_state[VK_CAPITAL] = 0x01;
        }
        wchar_t wbuf[8]{};
        UINT sc = static_cast<UINT>((static_cast<uintptr_t>(lParam) >> 16) & 0xFFu);
        HKL layout = GetKeyboardLayout(0);
        // Flag bit 2 (0x4): do not change keyboard state on Windows 10 1607+
        int written = ToUnicodeEx(static_cast<UINT>(vk), sc, clean_state, wbuf, 8, 0x4u, layout);
        if (written > 0 && wbuf[0] >= 0x20) {
            std::string utf8 = util::wide_to_utf8(std::wstring_view(wbuf, static_cast<size_t>(written)));
            if (!utf8.empty()) {
                out_req.key = utf8;
                size_t pos = 0;
                uint32_t cp = util::utf8_decode_one(utf8, pos);
                out_req.sym = (cp < 0x100) ? cp : (0x01000000u | cp);
            }
        }
    }
}

proto::KeyEventRequest map_win32_key(WPARAM vk, LPARAM lParam, bool is_release) {
    proto::KeyEventRequest req;
    BYTE kbd_state[256]{};
    if (!GetKeyboardState(kbd_state)) {
        // Fallback to GetKeyState for essential modifiers
        if (GetKeyState(VK_SHIFT) < 0) kbd_state[VK_SHIFT] = 0x80;
        if (GetKeyState(VK_CAPITAL) & 1) kbd_state[VK_CAPITAL] = 0x01;
        if (GetKeyState(VK_CONTROL) < 0) kbd_state[VK_CONTROL] = 0x80;
        if (GetKeyState(VK_MENU) < 0) kbd_state[VK_MENU] = 0x80;
        if (GetKeyState(VK_LWIN) < 0) kbd_state[VK_LWIN] = 0x80;
        if (GetKeyState(VK_RWIN) < 0) kbd_state[VK_RWIN] = 0x80;
    }
    map_win32_key_with_state(vk, lParam, is_release, kbd_state, req);
    return req;
}

} // namespace nexime::tsf
