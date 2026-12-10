#include "server/tray_icon.hpp"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <string>
#include <system_error>
#include <utility>
#include <vector>

#include "common/utf8_win.hpp"

namespace nexime::server {

namespace {

constexpr UINT kTrayIconId = 1001;

enum TrayCommandId : UINT {
    IDM_HEADER = 2000,
    IDM_OPEN_SETTINGS,
    IDM_TOGGLE_MODE,

    IDM_SCHEMA_MICROSOFT,
    IDM_SCHEMA_XIAOHE,
    IDM_SCHEMA_MOQI,
    IDM_SCHEMA_ZIRANMA,
    IDM_SCHEMA_SOGOU,
    IDM_SCHEMA_QUANPIN,

    IDM_TOGGLE_TYPO,
    IDM_TOGGLE_AI,

    IDM_LAYOUT_HORIZONTAL,
    IDM_LAYOUT_VERTICAL,

    IDM_THEME_AUTO,
    IDM_THEME_LIGHT,
    IDM_THEME_DARK,

    IDM_SCALE_88,
    IDM_SCALE_100,
    IDM_SCALE_112,

    IDM_OPEN_DATA_DIR,
    IDM_AI_SLEEP,
    IDM_EXIT,
};

// Signed distance to a rounded box centered at (cx, cy) with half-extents (hx, hy) and corner radius r.
float sdf_rounded_box(float x, float y, float cx, float cy, float hx, float hy, float r) {
    float dx = std::fabs(x - cx) - (hx - r);
    float dy = std::fabs(y - cy) - (hy - r);
    float ox = std::max(dx, 0.0f);
    float oy = std::max(dy, 0.0f);
    return std::sqrt(ox * ox + oy * oy) + std::min(std::max(dx, dy), 0.0f) - r;
}

} // namespace

bool open_shared_settings_window(int port) {
    if (port <= 0 || port > 65535) return false;
    const std::wstring url = L"http://127.0.0.1:" + std::to_wstring(port) + L"/settings";
    const std::wstring edge_args = L"--app=" + url + L" --window-size=920,680";

    // 1. Try launching Microsoft Edge / WebView2 app-frame window for native standalone window feel.
    std::vector<std::filesystem::path> edge_candidates;
    static const wchar_t *const kEnvNames[] = {
        L"ProgramFiles(x86)", L"ProgramFiles", L"LOCALAPPDATA"
    };
    for (const wchar_t *env_name : kEnvNames) {
        if (const wchar_t *base = _wgetenv(env_name); base && base[0]) {
            edge_candidates.push_back(
                std::filesystem::path(base) / L"Microsoft" / L"Edge" / L"Application" / L"msedge.exe");
        }
    }
    std::error_code ec;
    for (const auto &edge_exe : edge_candidates) {
        if (!std::filesystem::exists(edge_exe, ec) || !std::filesystem::is_regular_file(edge_exe, ec)) {
            continue;
        }
        std::wstring cmdline = L"\"" + edge_exe.wstring() + L"\" " + edge_args;
        STARTUPINFOW si{};
        si.cb = sizeof(si);
        PROCESS_INFORMATION pi{};
        if (CreateProcessW(
                edge_exe.c_str(),
                cmdline.data(),
                nullptr,
                nullptr,
                FALSE,
                0,
                nullptr,
                nullptr,
                &si,
                &pi)) {
            if (pi.hThread) CloseHandle(pi.hThread);
            if (pi.hProcess) CloseHandle(pi.hProcess);
            return true;
        }
    }

    // Also try App Paths lookup via ShellExecuteExW without error UI dialog.
    SHELLEXECUTEINFOW sei{};
    sei.cbSize = sizeof(sei);
    sei.fMask = SEE_MASK_FLAG_NO_UI;
    sei.lpVerb = L"open";
    sei.lpFile = L"msedge.exe";
    sei.lpParameters = edge_args.c_str();
    sei.nShow = SW_SHOWNORMAL;
    if (ShellExecuteExW(&sei)) {
        return true;
    }

    // 2. Graceful fallback to system default browser.
    HINSTANCE res = ShellExecuteW(nullptr, L"open", url.c_str(), nullptr, nullptr, SW_SHOWNORMAL);
    return reinterpret_cast<INT_PTR>(res) > 32;
}

TrayIcon::TrayIcon() = default;

TrayIcon::~TrayIcon() {
    destroy();
}

HICON TrayIcon::create_badge_icon(bool english_mode) {
    constexpr int kSize = 32;

    HDC screen_dc = GetDC(nullptr);
    if (!screen_dc) return nullptr;

    // 1. Create 32x32 top-down RGBA color DIB for the final icon.
    BITMAPV5HEADER bi{};
    bi.bV5Size = sizeof(BITMAPV5HEADER);
    bi.bV5Width = kSize;
    bi.bV5Height = -kSize; // top-down
    bi.bV5Planes = 1;
    bi.bV5BitCount = 32;
    bi.bV5Compression = BI_BITFIELDS;
    bi.bV5RedMask = 0x00FF0000;
    bi.bV5GreenMask = 0x0000FF00;
    bi.bV5BlueMask = 0x000000FF;
    bi.bV5AlphaMask = 0xFF000000;

    void *color_bits = nullptr;
    HBITMAP hbm_color = CreateDIBSection(
        screen_dc, reinterpret_cast<BITMAPINFO *>(&bi), DIB_RGB_COLORS, &color_bits, nullptr, 0);

    // 2. Create 32x32 grayscale text DIB where GDI DrawTextW renders white text on black.
    void *text_bits = nullptr;
    HBITMAP hbm_text = CreateDIBSection(
        screen_dc, reinterpret_cast<BITMAPINFO *>(&bi), DIB_RGB_COLORS, &text_bits, nullptr, 0);

    if (!hbm_color || !color_bits || !hbm_text || !text_bits) {
        if (hbm_color) DeleteObject(hbm_color);
        if (hbm_text) DeleteObject(hbm_text);
        ReleaseDC(nullptr, screen_dc);
        return nullptr;
    }

    // Draw crisp white glyph onto hbm_text using Microsoft YaHei UI Bold.
    std::memset(text_bits, 0, kSize * kSize * 4);
    HDC text_dc = CreateCompatibleDC(screen_dc);
    HGDIOBJ old_bmp = SelectObject(text_dc, hbm_text);

    HFONT font = CreateFontW(
        english_mode ? -19 : -22,
        0,
        0,
        0,
        FW_BOLD,
        FALSE,
        FALSE,
        FALSE,
        DEFAULT_CHARSET,
        OUT_TT_PRECIS,
        CLIP_DEFAULT_PRECIS,
        ANTIALIASED_QUALITY,
        DEFAULT_PITCH | FF_SWISS,
        L"Microsoft YaHei UI");
    HGDIOBJ old_font = font ? SelectObject(text_dc, font) : nullptr;

    SetBkMode(text_dc, TRANSPARENT);
    SetTextColor(text_dc, RGB(255, 255, 255));
    RECT text_rc{0, english_mode ? 0 : -1, kSize, kSize};
    const wchar_t *label = english_mode ? L"En" : L"\u4E2D";
    DrawTextW(text_dc, label, -1, &text_rc, DT_CENTER | DT_VCENTER | DT_SINGLELINE | DT_NOPREFIX);

    if (old_font) SelectObject(text_dc, old_font);
    if (font) DeleteObject(font);
    SelectObject(text_dc, old_bmp);
    DeleteDC(text_dc);

    // 3. Render sleek anti-aliased rounded-square badge + composite white glyph with exact alpha.
    // Blue #0067C0 for 中文, Slate #4B5563 for En.
    const float bg_r = english_mode ? 0x4B : 0x00;
    const float bg_g = english_mode ? 0x55 : 0x67;
    const float bg_b = english_mode ? 0x63 : 0xC0;

    auto *dst = static_cast<uint32_t *>(color_bits);
    const auto *src_text = static_cast<const uint32_t *>(text_bits);

    for (int y = 0; y < kSize; ++y) {
        for (int x = 0; x < kSize; ++x) {
            const float px = static_cast<float>(x) + 0.5f;
            const float py = static_cast<float>(y) + 0.5f;
            // Badge bounds: 1px inset on all sides, corner radius 7px.
            const float dist = sdf_rounded_box(px, py, 16.0f, 16.0f, 14.5f, 14.5f, 6.5f);
            const float badge_alpha = std::clamp(0.5f - dist, 0.0f, 1.0f);

            // Subtle top-to-bottom sheen inside the badge
            const float grad = 1.0f + (0.06f * (1.0f - static_cast<float>(y) / static_cast<float>(kSize)));
            float r = std::clamp(bg_r * grad, 0.0f, 255.0f);
            float g = std::clamp(bg_g * grad, 0.0f, 255.0f);
            float b = std::clamp(bg_b * grad, 0.0f, 255.0f);

            // Extract grayscale glyph coverage from text DIB
            const uint32_t tp = src_text[y * kSize + x];
            const float cov = static_cast<float>((tp >> 16) & 0xFF) / 255.0f;

            // Blend white text over badge background
            r = r * (1.0f - cov) + 255.0f * cov;
            g = g * (1.0f - cov) + 255.0f * cov;
            b = b * (1.0f - cov) + 255.0f * cov;

            const uint8_t out_a = static_cast<uint8_t>(std::round(badge_alpha * 255.0f));
            // Premultiplied BGRA for crisp alpha-blended HICON on Windows
            const uint8_t out_r = static_cast<uint8_t>(std::round(r * badge_alpha));
            const uint8_t out_g = static_cast<uint8_t>(std::round(g * badge_alpha));
            const uint8_t out_b = static_cast<uint8_t>(std::round(b * badge_alpha));

            dst[y * kSize + x] =
                (static_cast<uint32_t>(out_a) << 24) |
                (static_cast<uint32_t>(out_r) << 16) |
                (static_cast<uint32_t>(out_g) << 8) |
                static_cast<uint32_t>(out_b);
        }
    }

    HBITMAP hbm_mask = CreateBitmap(kSize, kSize, 1, 1, nullptr);
    ICONINFO ii{};
    ii.fIcon = TRUE;
    ii.hbmMask = hbm_mask;
    ii.hbmColor = hbm_color;
    HICON icon = CreateIconIndirect(&ii);

    if (hbm_mask) DeleteObject(hbm_mask);
    DeleteObject(hbm_text);
    DeleteObject(hbm_color);
    ReleaseDC(nullptr, screen_dc);
    return icon;
}

bool TrayIcon::create(
    HWND msg_hwnd,
    UINT callback_msg,
    engine::NeximeEngine &engine,
    std::filesystem::path data_dir,
    std::function<void()> on_quit,
    std::function<void()> on_open_settings) {
    hwnd_ = msg_hwnd;
    callback_msg_ = callback_msg;
    engine_ = &engine;
    data_dir_ = std::move(data_dir);
    on_quit_ = std::move(on_quit);
    on_open_settings_ = std::move(on_open_settings);
    taskbar_created_msg_ = RegisterWindowMessageW(L"TaskbarCreated");

    icon_zh_ = create_badge_icon(false);
    icon_en_ = create_badge_icon(true);

    std::memset(&nid_, 0, sizeof(nid_));
    nid_.cbSize = sizeof(NOTIFYICONDATAW);
    nid_.hWnd = hwnd_;
    nid_.uID = kTrayIconId;
    nid_.uFlags = NIF_MESSAGE | NIF_ICON | NIF_TIP;
    nid_.uCallbackMessage = callback_msg_;

    update_icon_and_tip(true);
    return added_;
}

void TrayIcon::destroy() {
    if (added_) {
        Shell_NotifyIconW(NIM_DELETE, &nid_);
        added_ = false;
    }
    if (icon_zh_) {
        DestroyIcon(icon_zh_);
        icon_zh_ = nullptr;
    }
    if (icon_en_) {
        DestroyIcon(icon_en_);
        icon_en_ = nullptr;
    }
    hwnd_ = nullptr;
    engine_ = nullptr;
}

void TrayIcon::refresh() {
    if (!hwnd_ || !engine_) return;
    update_icon_and_tip(!added_);
}

void TrayIcon::update_icon_and_tip(bool add_new) {
    if (!hwnd_ || !engine_) return;
    const auto st = engine_->status();

    nid_.hIcon = st.english_mode ? icon_en_ : icon_zh_;
    std::wstring mode_w = st.english_mode ? L"En" : L"\u4E2D";
    std::wstring schema_w = util::utf8_to_wide(st.schema_name.empty() ? st.schema_id : st.schema_name);
    std::wstring tip = L"\u5343\u97F5\u8F93\u5165\u6CD5 Nexime \u00B7 " + mode_w + L" \u00B7 " + schema_w;

    wcsncpy(nid_.szTip, tip.c_str(), std::size(nid_.szTip) - 1);
    nid_.szTip[std::size(nid_.szTip) - 1] = L'\0';

    if (add_new) {
        added_ = (Shell_NotifyIconW(NIM_ADD, &nid_) != FALSE);
    } else if (added_) {
        if (!Shell_NotifyIconW(NIM_MODIFY, &nid_)) {
            added_ = (Shell_NotifyIconW(NIM_ADD, &nid_) != FALSE);
        }
    }
}

bool TrayIcon::handle_message(UINT msg, WPARAM wParam, LPARAM lParam) {
    if (taskbar_created_msg_ != 0 && msg == taskbar_created_msg_) {
        update_icon_and_tip(true);
        return true;
    }

    if (msg == callback_msg_ && wParam == kTrayIconId) {
        const UINT ev = LOWORD(lParam);
        if (ev == WM_LBUTTONDBLCLK) {
            suppress_next_lbuttonup_ = true;
            if (engine_) {
                engine_->set_english_mode(pre_click_english_);
                refresh();
            }
            trigger_open_settings();
            return true;
        }
        if (ev == WM_LBUTTONUP) {
            if (suppress_next_lbuttonup_) {
                suppress_next_lbuttonup_ = false;
                return true;
            }
            if (engine_) {
                pre_click_english_ = engine_->is_english_mode();
                engine_->toggle_english_mode();
                refresh();
            }
            return true;
        }
        if (ev == WM_RBUTTONUP || ev == WM_CONTEXTMENU) {
            show_context_menu();
            return true;
        }
        return true;
    }

    if (msg == WM_COMMAND) {
        const UINT id = LOWORD(wParam);
        if (id >= IDM_HEADER && id <= IDM_EXIT) {
            handle_menu_command(id);
            return true;
        }
    }

    return false;
}

void TrayIcon::show_context_menu() {
    if (!hwnd_ || !engine_) return;

    const auto st = engine_->status();
    HMENU menu = CreatePopupMenu();
    if (!menu) return;

    // Primary action at the top of the right-click tray menu (bold default for double-click)
    AppendMenuW(menu, MF_STRING, IDM_OPEN_SETTINGS, L"\u8BBE\u7F6E\u4E0E\u63D2\u4EF6\u4E2D\u5FC3...");
    SetMenuDefaultItem(menu, IDM_OPEN_SETTINGS, FALSE);
    AppendMenuW(menu, MF_SEPARATOR, 0, nullptr);

    // Status header (disabled)
    std::wstring schema_display = util::utf8_to_wide(st.schema_name.empty() ? st.schema_id : st.schema_name);
    std::wstring header = L"\u5343\u97F5\u8F93\u5165\u6CD5 Nexime \u00B7 " + schema_display;
    AppendMenuW(menu, MF_STRING | MF_GRAYED, IDM_HEADER, header.c_str());
    AppendMenuW(menu, MF_SEPARATOR, 0, nullptr);

    // Toggle 中文 / English
    std::wstring toggle_label = st.english_mode
                                    ? L"\u4E2D\u6587 / English  (\u5F53\u524D: En)"
                                    : L"\u4E2D\u6587 / English  (\u5F53\u524D: \u4E2D)";
    AppendMenuW(menu, MF_STRING, IDM_TOGGLE_MODE, toggle_label.c_str());

    // Schema submenu
    HMENU schema_menu = CreatePopupMenu();
    auto add_schema = [&](UINT id, const wchar_t *label, const char *schema_id) {
        UINT flags = MF_STRING | (st.schema_id == schema_id ? MF_CHECKED : MF_UNCHECKED);
        AppendMenuW(schema_menu, flags, id, label);
    };
    add_schema(IDM_SCHEMA_MICROSOFT, L"\u5FAE\u8F6F\u53CC\u62FC", "microsoft");
    add_schema(IDM_SCHEMA_XIAOHE, L"\u5C0F\u9E64\u53CC\u62FC", "xiaohe");
    add_schema(IDM_SCHEMA_MOQI, L"\u58A8\u5947\u53CC\u62FC", "moqi");
    add_schema(IDM_SCHEMA_ZIRANMA, L"\u81EA\u7136\u7801\u53CC\u62FC", "ziranma");
    add_schema(IDM_SCHEMA_SOGOU, L"\u641C\u72D7\u53CC\u62FC", "sogou");
    add_schema(IDM_SCHEMA_QUANPIN, L"\u5168\u62FC", "quanpin");
    AppendMenuW(menu, MF_POPUP, reinterpret_cast<UINT_PTR>(schema_menu), L"\u65B9\u6848 (Schema)");

    // Typo tolerant
    AppendMenuW(
        menu,
        MF_STRING | (st.typo_tolerant ? MF_CHECKED : MF_UNCHECKED),
        IDM_TOGGLE_TYPO,
        L"\u7EA0\u9519\u5BB9\u9519 (Typo Tolerant)");

    // Local Qwen3 AI prediction
    UINT ai_flags = MF_STRING;
    if (!st.ai_available) {
        ai_flags |= MF_GRAYED;
    } else if (st.ai_enabled) {
        ai_flags |= MF_CHECKED;
    }
    AppendMenuW(menu, ai_flags, IDM_TOGGLE_AI, L"\u672C\u5730 Qwen3 AI \u9884\u6D4B");

    AppendMenuW(menu, MF_SEPARATOR, 0, nullptr);

    // Layout submenu
    HMENU layout_menu = CreatePopupMenu();
    AppendMenuW(
        layout_menu,
        MF_STRING | (st.layout != "vertical" ? MF_CHECKED : MF_UNCHECKED),
        IDM_LAYOUT_HORIZONTAL,
        L"\u6A2A\u6392 (Horizontal)");
    AppendMenuW(
        layout_menu,
        MF_STRING | (st.layout == "vertical" ? MF_CHECKED : MF_UNCHECKED),
        IDM_LAYOUT_VERTICAL,
        L"\u7AD6\u6392 (Vertical)");
    AppendMenuW(menu, MF_POPUP, reinterpret_cast<UINT_PTR>(layout_menu), L"\u5E03\u5C40 (Layout)");

    // Theme submenu
    HMENU theme_menu = CreatePopupMenu();
    AppendMenuW(
        theme_menu,
        MF_STRING | (st.theme == "auto" || st.theme.empty() ? MF_CHECKED : MF_UNCHECKED),
        IDM_THEME_AUTO,
        L"\u8DDF\u968F\u7CFB\u7EDF (Auto)");
    AppendMenuW(
        theme_menu,
        MF_STRING | (st.theme == "light" ? MF_CHECKED : MF_UNCHECKED),
        IDM_THEME_LIGHT,
        L"\u6D45\u8272 (Light)");
    AppendMenuW(
        theme_menu,
        MF_STRING | (st.theme == "dark" ? MF_CHECKED : MF_UNCHECKED),
        IDM_THEME_DARK,
        L"\u6DF1\u8272 (Dark)");
    AppendMenuW(menu, MF_POPUP, reinterpret_cast<UINT_PTR>(theme_menu), L"\u4E3B\u9898 (Theme)");

    // Scale submenu
    HMENU scale_menu = CreatePopupMenu();
    AppendMenuW(
        scale_menu,
        MF_STRING | (std::fabs(st.ui_scale - 0.88) < 0.04 ? MF_CHECKED : MF_UNCHECKED),
        IDM_SCALE_88,
        L"88%");
    AppendMenuW(
        scale_menu,
        MF_STRING | (std::fabs(st.ui_scale - 1.00) < 0.04 ? MF_CHECKED : MF_UNCHECKED),
        IDM_SCALE_100,
        L"100%");
    AppendMenuW(
        scale_menu,
        MF_STRING | (std::fabs(st.ui_scale - 1.12) < 0.04 ? MF_CHECKED : MF_UNCHECKED),
        IDM_SCALE_112,
        L"112%");
    AppendMenuW(menu, MF_POPUP, reinterpret_cast<UINT_PTR>(scale_menu), L"\u7F29\u653E (Scale)");

    AppendMenuW(menu, MF_SEPARATOR, 0, nullptr);

    // Open data folder & Sleep AI
    AppendMenuW(menu, MF_STRING, IDM_OPEN_DATA_DIR, L"\u6253\u5F00\u6570\u636E\u76EE\u5F55 (Open Data Folder)");
    UINT sleep_flags = MF_STRING | ((!st.ai_available || st.ai_sleeping) ? MF_GRAYED : MF_ENABLED);
    AppendMenuW(menu, sleep_flags, IDM_AI_SLEEP, L"\u91CA\u653E AI \u5185\u5B58 (Sleep AI)");

    AppendMenuW(menu, MF_SEPARATOR, 0, nullptr);
    AppendMenuW(menu, MF_STRING, IDM_EXIT, L"\u9000\u51FA (Exit)");

    POINT pt{};
    GetCursorPos(&pt);

    SetForegroundWindow(hwnd_);
    TrackPopupMenu(menu, TPM_RIGHTBUTTON | TPM_BOTTOMALIGN | TPM_LEFTALIGN, pt.x, pt.y, 0, hwnd_, nullptr);
    PostMessageW(hwnd_, WM_NULL, 0, 0);

    DestroyMenu(menu);
}

void TrayIcon::trigger_open_settings() {
    if (on_open_settings_) {
        on_open_settings_();
    } else if (settings_port_ > 0) {
        open_shared_settings_window(settings_port_);
    }
}

void TrayIcon::handle_menu_command(UINT cmd_id) {
    if (!engine_) return;

    switch (cmd_id) {
    case IDM_OPEN_SETTINGS:
        trigger_open_settings();
        break;

    case IDM_TOGGLE_MODE:
        engine_->toggle_english_mode();
        refresh();
        break;

    case IDM_SCHEMA_MICROSOFT:
        engine_->set_schema("microsoft");
        refresh();
        break;
    case IDM_SCHEMA_XIAOHE:
        engine_->set_schema("xiaohe");
        refresh();
        break;
    case IDM_SCHEMA_MOQI:
        engine_->set_schema("moqi");
        refresh();
        break;
    case IDM_SCHEMA_ZIRANMA:
        engine_->set_schema("ziranma");
        refresh();
        break;
    case IDM_SCHEMA_SOGOU:
        engine_->set_schema("sogou");
        refresh();
        break;
    case IDM_SCHEMA_QUANPIN:
        engine_->set_schema("quanpin");
        refresh();
        break;

    case IDM_TOGGLE_TYPO:
        engine_->toggle_typo_tolerant();
        break;

    case IDM_TOGGLE_AI: {
        auto st = engine_->status();
        if (st.ai_available) {
            engine_->set_ai_enabled(!st.ai_enabled);
        }
        break;
    }

    case IDM_LAYOUT_HORIZONTAL:
        engine_->set_layout("horizontal");
        break;
    case IDM_LAYOUT_VERTICAL:
        engine_->set_layout("vertical");
        break;

    case IDM_THEME_AUTO:
        engine_->set_theme("auto");
        break;
    case IDM_THEME_LIGHT:
        engine_->set_theme("light");
        break;
    case IDM_THEME_DARK:
        engine_->set_theme("dark");
        break;

    case IDM_SCALE_88:
        engine_->set_ui_scale(0.88);
        break;
    case IDM_SCALE_100:
        engine_->set_ui_scale(1.0);
        break;
    case IDM_SCALE_112:
        engine_->set_ui_scale(1.12);
        break;

    case IDM_OPEN_DATA_DIR: {
        std::error_code ec;
        if (!data_dir_.empty()) {
            std::filesystem::create_directories(data_dir_, ec);
            ShellExecuteW(nullptr, L"open", data_dir_.c_str(), nullptr, nullptr, SW_SHOWNORMAL);
        }
        break;
    }

    case IDM_AI_SLEEP:
        engine_->ai_sleep_now();
        break;

    case IDM_EXIT:
        if (on_quit_) on_quit_();
        break;

    default:
        break;
    }
}

} // namespace nexime::server
