#include "server/candidate_window.hpp"

#include <windowsx.h>
#include <dwmapi.h>

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <utility>

#include "common/utf8_win.hpp"

namespace nexime::server {

namespace {

constexpr wchar_t kCandidateWndClass[] = L"NeximeCandidateWindow";

// Explicit GUIDs to avoid link/header discrepancies across MinGW-w64 and MSVC.
constexpr GUID kIID_ID2D1Factory = {
    0x06152247, 0x6f50, 0x465a, {0x92, 0x45, 0x11, 0x8b, 0xfd, 0x3b, 0x60, 0x07}};
constexpr GUID kIID_IDWriteFactory = {
    0xb859ee5a, 0xd838, 0x4b5b, {0xa2, 0xe8, 0x1a, 0xdc, 0x7d, 0x93, 0xdb, 0x48}};

template <typename T>
void safe_release(T *&ptr) {
    if (ptr) {
        ptr->Release();
        ptr = nullptr;
    }
}

D2D1_COLOR_F color_rgb(uint32_t hex, float alpha = 1.0f) {
    return D2D1::ColorF(
        static_cast<float>((hex >> 16) & 0xFF) / 255.0f,
        static_cast<float>((hex >> 8) & 0xFF) / 255.0f,
        static_cast<float>(hex & 0xFF) / 255.0f,
        alpha);
}

RECT dip_to_phys_rect(const D2D1_RECT_F &r, float dpi_scale) {
    RECT out{};
    out.left = static_cast<LONG>(std::floor(r.left * dpi_scale));
    out.top = static_cast<LONG>(std::floor(r.top * dpi_scale));
    out.right = static_cast<LONG>(std::ceil(r.right * dpi_scale));
    out.bottom = static_cast<LONG>(std::ceil(r.bottom * dpi_scale));
    return out;
}

using GetDpiForWindowFn = UINT(WINAPI *)(HWND);
using DwmSetWindowAttributeFn = HRESULT(WINAPI *)(HWND, DWORD, LPCVOID, DWORD);

UINT query_window_dpi(HWND hwnd) {
    if (HMODULE user32 = GetModuleHandleW(L"user32.dll")) {
        auto fn = reinterpret_cast<GetDpiForWindowFn>(
            reinterpret_cast<void *>(GetProcAddress(user32, "GetDpiForWindow")));
        if (fn && hwnd) {
            UINT d = fn(hwnd);
            if (d >= 72) return d;
        }
    }
    HDC hdc = GetDC(hwnd);
    UINT dpi = 96;
    if (hdc) {
        int lx = GetDeviceCaps(hdc, LOGPIXELSX);
        if (lx >= 72) dpi = static_cast<UINT>(lx);
        ReleaseDC(hwnd, hdc);
    }
    return dpi;
}

} // namespace

CandidateWindow::CandidateWindow() = default;

CandidateWindow::~CandidateWindow() {
    destroy();
}

void CandidateWindow::set_select_callback(SelectPageIndexCallback cb) {
    select_cb_ = std::move(cb);
}

void CandidateWindow::set_flip_page_callback(FlipPageCallback cb) {
    flip_page_cb_ = std::move(cb);
}

bool CandidateWindow::create(HINSTANCE hinst) {
    if (hwnd_) return true;
    hinst_ = hinst ? hinst : GetModuleHandleW(nullptr);

    if (!init_d2d_independent()) {
        return false;
    }

    WNDCLASSEXW wc{};
    wc.cbSize = sizeof(wc);
    wc.style = CS_HREDRAW | CS_VREDRAW;
    wc.lpfnWndProc = &CandidateWindow::wnd_proc;
    wc.hInstance = hinst_;
    wc.hCursor = LoadCursorW(nullptr, IDC_ARROW);
    wc.lpszClassName = kCandidateWndClass;
    RegisterClassExW(&wc);

    hwnd_ = CreateWindowExW(
        WS_EX_NOACTIVATE | WS_EX_TOPMOST | WS_EX_TOOLWINDOW,
        kCandidateWndClass,
        L"",
        WS_POPUP,
        0, 0, 220, 72,
        nullptr,
        nullptr,
        hinst_,
        this);

    if (!hwnd_) {
        return false;
    }

    apply_dwm_rounded_corners();
    refresh_dpi();
    is_dark_ = detect_dark_theme();
    recreate_text_formats();
    return true;
}

void CandidateWindow::destroy() {
    discard_device_resources();
    safe_release(fmt_header_);
    safe_release(fmt_cand_);
    safe_release(fmt_index_);
    safe_release(fmt_comment_);
    safe_release(fmt_badge_);
    safe_release(dwrite_factory_);
    safe_release(d2d_factory_);

    if (hwnd_) {
        DestroyWindow(hwnd_);
        hwnd_ = nullptr;
    }
    visible_ = false;
}

bool CandidateWindow::init_d2d_independent() {
    if (!d2d_factory_) {
        HRESULT hr = D2D1CreateFactory(
            D2D1_FACTORY_TYPE_SINGLE_THREADED,
            kIID_ID2D1Factory,
            nullptr,
            reinterpret_cast<void **>(&d2d_factory_));
        if (FAILED(hr) || !d2d_factory_) {
            return false;
        }
    }
    if (!dwrite_factory_) {
        HRESULT hr = DWriteCreateFactory(
            DWRITE_FACTORY_TYPE_SHARED,
            kIID_IDWriteFactory,
            reinterpret_cast<IUnknown **>(&dwrite_factory_));
        if (FAILED(hr) || !dwrite_factory_) {
            return false;
        }
    }
    return true;
}

bool CandidateWindow::recreate_text_formats() {
    if (!dwrite_factory_) return false;

    safe_release(fmt_header_);
    safe_release(fmt_cand_);
    safe_release(fmt_index_);
    safe_release(fmt_comment_);
    safe_release(fmt_badge_);

    const float s = static_cast<float>(std::clamp(ui_scale_, 0.75, 1.5));

    auto make_fmt = [&](const wchar_t *family, DWRITE_FONT_WEIGHT weight, float size, IDWriteTextFormat **out) {
        HRESULT hr = dwrite_factory_->CreateTextFormat(
            family,
            nullptr,
            weight,
            DWRITE_FONT_STYLE_NORMAL,
            DWRITE_FONT_STRETCH_NORMAL,
            size * s,
            L"zh-CN",
            out);
        if (SUCCEEDED(hr) && *out) {
            (*out)->SetWordWrapping(DWRITE_WORD_WRAPPING_NO_WRAP);
            (*out)->SetParagraphAlignment(DWRITE_PARAGRAPH_ALIGNMENT_CENTER);
        }
        return SUCCEEDED(hr);
    };

    bool ok = true;
    ok &= make_fmt(L"Microsoft YaHei UI", DWRITE_FONT_WEIGHT_NORMAL, 12.5f, &fmt_header_);
    ok &= make_fmt(L"Microsoft YaHei UI", DWRITE_FONT_WEIGHT_NORMAL, 15.5f, &fmt_cand_);
    ok &= make_fmt(L"Segoe UI", DWRITE_FONT_WEIGHT_SEMI_BOLD, 12.5f, &fmt_index_);
    ok &= make_fmt(L"Microsoft YaHei UI", DWRITE_FONT_WEIGHT_NORMAL, 11.5f, &fmt_comment_);
    ok &= make_fmt(L"Microsoft YaHei UI", DWRITE_FONT_WEIGHT_SEMI_BOLD, 10.5f, &fmt_badge_);
    return ok;
}

bool CandidateWindow::ensure_render_target() {
    if (!hwnd_ || !d2d_factory_) return false;
    if (rt_ && brush_) return true;

    RECT rc{};
    GetClientRect(hwnd_, &rc);
    UINT w = static_cast<UINT>(std::max<LONG>(1, rc.right - rc.left));
    UINT h = static_cast<UINT>(std::max<LONG>(1, rc.bottom - rc.top));

    D2D1_RENDER_TARGET_PROPERTIES rt_props = D2D1::RenderTargetProperties(
        D2D1_RENDER_TARGET_TYPE_DEFAULT,
        D2D1::PixelFormat(DXGI_FORMAT_B8G8R8A8_UNORM, D2D1_ALPHA_MODE_IGNORE),
        dpi_,
        dpi_);

    D2D1_HWND_RENDER_TARGET_PROPERTIES hwnd_props = D2D1::HwndRenderTargetProperties(
        hwnd_,
        D2D1::SizeU(w, h),
        D2D1_PRESENT_OPTIONS_NONE);

    HRESULT hr = d2d_factory_->CreateHwndRenderTarget(rt_props, hwnd_props, &rt_);
    if (FAILED(hr) || !rt_) {
        discard_device_resources();
        return false;
    }

    rt_->SetTextAntialiasMode(D2D1_TEXT_ANTIALIAS_MODE_GRAYSCALE);
    hr = rt_->CreateSolidColorBrush(color_rgb(0x000000), &brush_);
    if (FAILED(hr) || !brush_) {
        discard_device_resources();
        return false;
    }
    return true;
}

void CandidateWindow::discard_device_resources() {
    safe_release(brush_);
    safe_release(rt_);
}

void CandidateWindow::apply_dwm_rounded_corners() {
    if (!hwnd_) return;
    HMODULE dwmapi = LoadLibraryW(L"dwmapi.dll");
    if (!dwmapi) return;
    auto fn = reinterpret_cast<DwmSetWindowAttributeFn>(
        reinterpret_cast<void *>(GetProcAddress(dwmapi, "DwmSetWindowAttribute")));
    if (fn) {
        // DWMWA_WINDOW_CORNER_PREFERENCE = 33, DWMWCP_ROUND = 2 (Windows 11)
        DWORD pref = 2;
        fn(hwnd_, 33, &pref, sizeof(pref));
    }
    FreeLibrary(dwmapi);
}

void CandidateWindow::refresh_dpi() {
    dpi_ = static_cast<float>(query_window_dpi(hwnd_));
    if (rt_) {
        rt_->SetDpi(dpi_, dpi_);
    }
}

bool CandidateWindow::detect_dark_theme() const {
    if (theme_ == "dark") return true;
    if (theme_ == "light") return false;

    HKEY key = nullptr;
    DWORD light_val = 1;
    DWORD data_size = sizeof(light_val);
    LONG res = RegOpenKeyExW(
        HKEY_CURRENT_USER,
        L"Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
        0,
        KEY_READ,
        &key);
    if (res == ERROR_SUCCESS && key) {
        DWORD type = 0;
        if (RegQueryValueExW(
                key,
                L"AppsUseLightTheme",
                nullptr,
                &type,
                reinterpret_cast<LPBYTE>(&light_val),
                &data_size) != ERROR_SUCCESS ||
            type != REG_DWORD) {
            light_val = 1;
        }
        RegCloseKey(key);
    }
    return light_val == 0;
}

CandidateWindow::Palette CandidateWindow::active_palette() const {
    Palette p{};
    if (!is_dark_) {
        // Windows 11 Fluent Light
        p.bg = color_rgb(0xFAFBFD);
        p.border = color_rgb(0xD8DCE4);
        p.divider = color_rgb(0xE6E9F0);
        p.accent = color_rgb(0x0067C0);
        p.active_fill = color_rgb(0xEBF3FC);
        p.hover_fill = color_rgb(0xF1F4F9);
        p.text_primary = color_rgb(0x1A1D24);
        p.text_secondary = color_rgb(0x5E6674);
        p.index_active = color_rgb(0x0067C0);
        p.index_normal = color_rgb(0x6B7280);
        p.pill_bg = color_rgb(0xEBF3FC);
        p.pill_text = color_rgb(0x0067C0);
        p.ai_pill_bg = color_rgb(0xE6F2FC);
        p.ai_pill_text = color_rgb(0x0067C0);
    } else {
        // Windows 11 Fluent Dark
        p.bg = color_rgb(0x1F222A);
        p.border = color_rgb(0x363B47);
        p.divider = color_rgb(0x2E3340);
        p.accent = color_rgb(0x60CDFF);
        p.active_fill = color_rgb(0x2D3648);
        p.hover_fill = color_rgb(0x282D3A);
        p.text_primary = color_rgb(0xF3F5F8);
        p.text_secondary = color_rgb(0x9AA3B2);
        p.index_active = color_rgb(0x60CDFF);
        p.index_normal = color_rgb(0x8D96A6);
        p.pill_bg = color_rgb(0x2A3548);
        p.pill_text = color_rgb(0x60CDFF);
        p.ai_pill_bg = color_rgb(0x233447);
        p.ai_pill_text = color_rgb(0x60CDFF);
    }
    return p;
}

void CandidateWindow::apply_config(const engine::UserConfig &cfg) {
    bool scale_changed = std::abs(ui_scale_ - cfg.ui_scale) > 0.005;
    ui_scale_ = std::clamp(cfg.ui_scale, 0.75, 1.5);
    theme_ = cfg.theme.empty() ? "auto" : cfg.theme;
    layout_mode_ = (cfg.layout == "vertical") ? "vertical" : "horizontal";
    is_dark_ = detect_dark_theme();

    if (scale_changed) {
        recreate_text_formats();
    }

    if (visible_) {
        compute_layout();
        position_and_show();
        InvalidateRect(hwnd_, nullptr, FALSE);
    }
}

void CandidateWindow::update(const proto::KeyReply &reply) {
    state_ = reply;

    if (!hwnd_) return;

    const bool has_content =
        reply.visible && (!reply.page_candidates.empty() || !reply.async_candidates.empty() ||
                          !reply.preedit.empty() || !reply.aux_up.empty());

    if (!has_content) {
        hide();
        return;
    }

    hover_index_ = -1;
    hover_prev_ = false;
    hover_next_ = false;

    // Pick monitor DPI at the target caret location before measuring so sizing is exact on mixed-DPI setups.
    if (reply.cursor.valid) {
        POINT pt{reply.cursor.x, reply.cursor.y};
        HMONITOR hmon = MonitorFromPoint(pt, MONITOR_DEFAULTTONEAREST);
        if (hmon) {
            if (HMODULE shcore = LoadLibraryW(L"shcore.dll")) {
                using GetDpiForMonitorFn = HRESULT(WINAPI *)(HMONITOR, int, UINT *, UINT *);
                auto fn = reinterpret_cast<GetDpiForMonitorFn>(
                    reinterpret_cast<void *>(GetProcAddress(shcore, "GetDpiForMonitor")));
                if (fn) {
                    UINT dx = 96, dy = 96;
                    if (SUCCEEDED(fn(hmon, 0 /*MDT_EFFECTIVE_DPI*/, &dx, &dy)) && dx >= 72) {
                        dpi_ = static_cast<float>(dx);
                        if (rt_) rt_->SetDpi(dpi_, dpi_);
                    }
                }
                FreeLibrary(shcore);
            }
        }
    }

    compute_layout();
    position_and_show();
    render();
}

void CandidateWindow::hide() {
    if (!hwnd_) return;
    if (visible_) {
        ShowWindow(hwnd_, SW_HIDE);
        visible_ = false;
    }
    hover_index_ = -1;
    hover_prev_ = false;
    hover_next_ = false;
    tracking_mouse_ = false;
}

void CandidateWindow::measure_text(
    const std::wstring &text,
    IDWriteTextFormat *fmt,
    float max_width,
    float &out_w,
    float &out_h) const {
    out_w = 0.0f;
    out_h = 0.0f;
    if (text.empty() || !dwrite_factory_ || !fmt) return;

    IDWriteTextLayout *layout = nullptr;
    HRESULT hr = dwrite_factory_->CreateTextLayout(
        text.c_str(),
        static_cast<UINT32>(text.size()),
        fmt,
        max_width,
        200.0f,
        &layout);
    if (SUCCEEDED(hr) && layout) {
        DWRITE_TEXT_METRICS m{};
        if (SUCCEEDED(layout->GetMetrics(&m))) {
            out_w = std::ceil(m.widthIncludingTrailingWhitespace);
            out_h = std::ceil(m.height);
        }
        layout->Release();
    }
}

void CandidateWindow::compute_layout() {
    LayoutState L{};
    const float s = static_cast<float>(ui_scale_);
    const float dpi_scale = dpi_ / 96.0f;

    const float pad_x = 10.0f * s;
    const float pad_y = 7.0f * s;
    const float header_h = 26.0f * s;
    const float divider_gap = 4.0f * s;
    const float item_pad_x = 9.0f * s;
    const float item_pad_y = 6.0f * s;
    const float item_gap = 4.0f * s;
    const float inner_gap = 5.0f * s;
    const float pill_pad_x = 6.0f * s;
    const float pill_h = 18.0f * s;

    // Header content
    const std::string &hdr_utf8 = !state_.aux_up.empty() ? state_.aux_up : state_.preedit;
    L.header_text = util::utf8_to_wide(hdr_utf8);

    float hdr_text_w = 0.0f, hdr_text_h = 0.0f;
    measure_text(L.header_text, fmt_header_, 460.0f * s, hdr_text_w, hdr_text_h);
    hdr_text_w = std::min(hdr_text_w, 460.0f * s);

    // Right-side header pills (AI latency + Pager)
    float ai_pill_w = 0.0f;
    if (state_.ai_refined) {
        L.show_ai_pill = true;
        wchar_t buf[64]{};
        if (state_.ai_latency_ms > 0.5) {
            std::swprintf(buf, std::size(buf), L"AI %.0fms", state_.ai_latency_ms);
        } else {
            std::swprintf(buf, std::size(buf), L"AI");
        }
        L.ai_pill_text = buf;
        float tw = 0.0f, th = 0.0f;
        measure_text(L.ai_pill_text, fmt_badge_, 140.0f * s, tw, th);
        ai_pill_w = tw + pill_pad_x * 2.0f;
    }

    float pager_w = 0.0f;
    float btn_w = 18.0f * s;
    float page_txt_w = 0.0f;
    if (state_.total_pages > 1) {
        L.show_pager = true;
        wchar_t buf[32]{};
        std::swprintf(buf, std::size(buf), L"%d/%d", state_.page + 1, state_.total_pages);
        L.page_text = buf;
        float th = 0.0f;
        measure_text(L.page_text, fmt_comment_, 80.0f * s, page_txt_w, th);
        page_txt_w += 6.0f * s;
        pager_w = btn_w + page_txt_w + btn_w;
    }

    float right_controls_w = 0.0f;
    if (L.show_ai_pill) right_controls_w += ai_pill_w;
    if (L.show_ai_pill && L.show_pager) right_controls_w += 6.0f * s;
    if (L.show_pager) right_controls_w += pager_w;

    float header_min_w = pad_x * 2.0f + hdr_text_w + (right_controls_w > 0.0f ? (14.0f * s + right_controls_w) : 0.0f);

    // Measure candidates
    L.items.reserve(state_.page_candidates.size());
    for (size_t i = 0; i < state_.page_candidates.size(); ++i) {
        const auto &c = state_.page_candidates[i];
        MeasuredItem mi{};
        mi.index_text = std::to_wstring(i + 1);
        mi.main_text = util::utf8_to_wide(c.text);
        mi.comment_text = util::utf8_to_wide(c.comment);
        mi.badge_text = util::utf8_to_wide(c.badge);

        float ih = 0.0f, mh = 0.0f, ch = 0.0f, bh = 0.0f;
        measure_text(mi.index_text, fmt_index_, 30.0f * s, mi.index_w, ih);
        measure_text(mi.main_text, fmt_cand_, 340.0f * s, mi.main_w, mh);
        mi.main_w = std::min(mi.main_w, 340.0f * s);

        if (!mi.comment_text.empty()) {
            measure_text(mi.comment_text, fmt_comment_, 140.0f * s, mi.comment_w, ch);
            mi.comment_w = std::min(mi.comment_w, 140.0f * s);
        }
        if (!mi.badge_text.empty()) {
            float raw_bw = 0.0f;
            measure_text(mi.badge_text, fmt_badge_, 80.0f * s, raw_bw, bh);
            mi.badge_w = raw_bw + pill_pad_x * 1.6f;
        }
        mi.text_h = std::max({ih, mh, ch, bh, 20.0f * s});
        L.items.push_back(std::move(mi));
    }

    const bool vertical = (layout_mode_ == "vertical");
    L.divider_y = pad_y + header_h + divider_gap * 0.5f;
    const float cand_top = L.divider_y + divider_gap + 2.0f * s;

    if (!vertical) {
        // Horizontal layout
        float x = pad_x;
        float row_h = 30.0f * s;
        for (const auto &mi : L.items) {
            row_h = std::max(row_h, mi.text_h + item_pad_y * 2.0f);
        }

        for (size_t i = 0; i < L.items.size(); ++i) {
            auto &mi = L.items[i];
            float w = item_pad_x * 2.0f + mi.index_w + inner_gap + mi.main_w;
            if (mi.comment_w > 0.0f) w += inner_gap + mi.comment_w;
            if (mi.badge_w > 0.0f) w += inner_gap + mi.badge_w;

            mi.dip_rect = D2D1::RectF(x, cand_top, x + w, cand_top + row_h);
            mi.phys_rect = dip_to_phys_rect(mi.dip_rect, dpi_scale);
            x += w + item_gap;
        }

        float cands_total_w = L.items.empty() ? (pad_x * 2.0f) : (x - item_gap + pad_x);
        L.dip_w = std::clamp(std::max(header_min_w, cands_total_w), 180.0f * s, 820.0f * s);
        L.dip_h = L.items.empty() ? (pad_y * 2.0f + header_h) : (cand_top + row_h + pad_y);
    } else {
        // Vertical layout
        float max_row_w = 0.0f;
        for (const auto &mi : L.items) {
            float w = item_pad_x * 2.0f + mi.index_w + inner_gap + mi.main_w;
            if (mi.comment_w > 0.0f) w += inner_gap * 1.5f + mi.comment_w;
            if (mi.badge_w > 0.0f) w += inner_gap * 1.5f + mi.badge_w;
            max_row_w = std::max(max_row_w, w);
        }

        L.dip_w = std::clamp(std::max(header_min_w, max_row_w + pad_x * 2.0f), 220.0f * s, 460.0f * s);

        float y = cand_top;
        for (auto &mi : L.items) {
            float row_h = std::max(30.0f * s, mi.text_h + item_pad_y * 1.8f);
            mi.dip_rect = D2D1::RectF(pad_x, y, L.dip_w - pad_x, y + row_h);
            mi.phys_rect = dip_to_phys_rect(mi.dip_rect, dpi_scale);
            y += row_h + 2.0f * s;
        }
        L.dip_h = L.items.empty() ? (pad_y * 2.0f + header_h) : (y - 2.0f * s + pad_y);
    }

    if (state_.reserve_async_row || !state_.async_candidates.empty()) {
        constexpr float label_units = 64.0f;
        const float label_w = label_units * s;
        const float row_h = 30.0f * s;
        float total_w = pad_x * 2.0f + label_w;
        std::vector<MeasuredItem> async_items;
        for (size_t i = 0; i < state_.async_candidates.size(); ++i) {
            const auto &c = state_.async_candidates[i];
            MeasuredItem mi;
            mi.async_index = static_cast<int>(i);
            mi.index_text = std::to_wstring(i + 1);
            mi.main_text = util::utf8_to_wide(c.text);
            float unused = 0.0f;
            measure_text(mi.index_text, fmt_index_, 30.0f * s, mi.index_w, unused);
            measure_text(mi.main_text, fmt_cand_, 300.0f * s, mi.main_w, unused);
            mi.main_w = std::min(mi.main_w, 300.0f * s);
            total_w += item_pad_x * 2.0f + mi.index_w + inner_gap + mi.main_w + item_gap;
            async_items.push_back(std::move(mi));
        }
        const bool reserve = state_.reserve_async_row;
        L.dip_w = std::max(L.dip_w, reserve ? 460.0f * s : std::min(total_w, (vertical ? 460.0f : 820.0f) * s));
        float y = L.dip_h;
        L.async_label_rect = D2D1::RectF(pad_x, y, pad_x + label_w, y + row_h);
        float x = pad_x + label_w;
        const float slots = static_cast<float>(std::max<size_t>(async_items.size(), 1));
        const float slot_w = (L.dip_w - x - pad_x + item_gap) / slots;
        for (auto &mi : async_items) {
            float w = item_pad_x * 2.0f + mi.index_w + inner_gap + mi.main_w;
            if (reserve) {
                w = std::min(w, slot_w - item_gap);
            } else if (x + w > L.dip_w - pad_x && x > pad_x) {
                y += row_h;
                x = pad_x;
            }
            mi.dip_rect = D2D1::RectF(x, y, std::min(x + w, L.dip_w - pad_x), y + row_h);
            mi.phys_rect = dip_to_phys_rect(mi.dip_rect, dpi_scale);
            x += w + item_gap;
            L.items.push_back(std::move(mi));
        }
        L.dip_h = y + row_h + pad_y;
    }

    // Place header rects now that final L.dip_w is known.
    float hdr_top = pad_y;
    float hdr_bot = pad_y + header_h;
    float right_cursor = L.dip_w - pad_x;

    if (L.show_pager) {
        L.next_btn_dip = D2D1::RectF(right_cursor - btn_w, hdr_top + 2.0f * s, right_cursor, hdr_bot - 2.0f * s);
        L.next_btn_phys = dip_to_phys_rect(L.next_btn_dip, dpi_scale);
        right_cursor -= btn_w;

        L.page_text_rect = D2D1::RectF(right_cursor - page_txt_w, hdr_top, right_cursor, hdr_bot);
        right_cursor -= page_txt_w;

        L.prev_btn_dip = D2D1::RectF(right_cursor - btn_w, hdr_top + 2.0f * s, right_cursor, hdr_bot - 2.0f * s);
        L.prev_btn_phys = dip_to_phys_rect(L.prev_btn_dip, dpi_scale);
        right_cursor -= btn_w;
    }

    if (L.show_ai_pill) {
        if (L.show_pager) right_cursor -= 6.0f * s;
        float pill_top = hdr_top + (header_h - pill_h) * 0.5f;
        L.ai_pill_rect = D2D1::RectF(right_cursor - ai_pill_w, pill_top, right_cursor, pill_top + pill_h);
        right_cursor -= ai_pill_w;
    }

    float hdr_right_limit = (right_controls_w > 0.0f) ? (right_cursor - 8.0f * s) : (L.dip_w - pad_x);
    L.header_text_rect = D2D1::RectF(pad_x, hdr_top, std::max(pad_x + 20.0f, hdr_right_limit), hdr_bot);

    L.phys_w = std::max(1, static_cast<int>(std::ceil(L.dip_w * dpi_scale)));
    L.phys_h = std::max(1, static_cast<int>(std::ceil(L.dip_h * dpi_scale)));
    layout_ = std::move(L);
}

void CandidateWindow::position_and_show() {
    if (!hwnd_) return;

    const float dpi_scale = dpi_ / 96.0f;
    const int gap = static_cast<int>(std::round(6.0f * dpi_scale));
    const int margin = static_cast<int>(std::round(8.0f * dpi_scale));

    POINT anchor{};
    int caret_h = static_cast<int>(std::round(22.0f * dpi_scale));
    if (state_.cursor.valid) {
        anchor.x = state_.cursor.x;
        anchor.y = state_.cursor.y;
        caret_h = std::max<int>(state_.cursor.h, static_cast<int>(std::round(14.0f * dpi_scale)));
    } else if (!GetCursorPos(&anchor)) {
        anchor.x = 120;
        anchor.y = 120;
    }

    HMONITOR hmon = MonitorFromPoint(anchor, MONITOR_DEFAULTTONEAREST);
    MONITORINFO mi{};
    mi.cbSize = sizeof(mi);
    RECT work{0, 0, GetSystemMetrics(SM_CXSCREEN), GetSystemMetrics(SM_CYSCREEN)};
    if (hmon && GetMonitorInfoW(hmon, &mi)) {
        work = mi.rcWork;
    }

    int x = anchor.x;
    int y = anchor.y + caret_h + gap;

    // Flip above caret if overflowing monitor work area bottom.
    if (y + layout_.phys_h > work.bottom - margin) {
        int above_y = anchor.y - layout_.phys_h - gap;
        if (above_y >= work.top + margin) {
            y = above_y;
        } else {
            y = work.bottom - layout_.phys_h - margin;
        }
    }

    int min_x = work.left + margin;
    int max_x = std::max(min_x, static_cast<int>(work.right) - layout_.phys_w - margin);
    int min_y = work.top + margin;
    int max_y = std::max(min_y, static_cast<int>(work.bottom) - layout_.phys_h - margin);

    x = std::clamp(x, min_x, max_x);
    y = std::clamp(y, min_y, max_y);

    SetWindowPos(
        hwnd_,
        HWND_TOPMOST,
        x,
        y,
        layout_.phys_w,
        layout_.phys_h,
        SWP_NOACTIVATE | SWP_SHOWWINDOW | SWP_NOOWNERZORDER);

    if (!visible_) {
        ShowWindow(hwnd_, SW_SHOWNOACTIVATE);
        visible_ = true;
    }

    if (rt_) {
        D2D1_SIZE_U sz = D2D1::SizeU(
            static_cast<UINT32>(layout_.phys_w),
            static_cast<UINT32>(layout_.phys_h));
        if (FAILED(rt_->Resize(sz))) {
            discard_device_resources();
        }
    }
}

void CandidateWindow::render() {
    if (!hwnd_ || !visible_) return;
    if (!ensure_render_target()) return;

    const Palette pal = active_palette();
    const float s = static_cast<float>(ui_scale_);
    const float item_pad_x = 9.0f * s;
    const float inner_gap = 5.0f * s;
    const float pill_pad_x = 6.0f * s;
    const bool vertical = (layout_mode_ == "vertical");

    rt_->BeginDraw();
    rt_->Clear(pal.bg);

    // Subtle 1px outer border
    brush_->SetColor(pal.border);
    D2D1_RECT_F outer_rc = D2D1::RectF(0.5f, 0.5f, layout_.dip_w - 0.5f, layout_.dip_h - 0.5f);
    rt_->DrawRoundedRectangle(D2D1::RoundedRect(outer_rc, 7.0f, 7.0f), brush_, 1.0f);

    // Header text (aux_up or preedit)
    if (!layout_.header_text.empty() && fmt_header_) {
        brush_->SetColor(pal.text_secondary);
        fmt_header_->SetTextAlignment(DWRITE_TEXT_ALIGNMENT_LEADING);
        rt_->DrawTextW(
            layout_.header_text.c_str(),
            static_cast<UINT32>(layout_.header_text.size()),
            fmt_header_,
            layout_.header_text_rect,
            brush_,
            D2D1_DRAW_TEXT_OPTIONS_CLIP);
    }

    // AI latency pill badge
    if (layout_.show_ai_pill && fmt_badge_) {
        brush_->SetColor(pal.ai_pill_bg);
        rt_->FillRoundedRectangle(D2D1::RoundedRect(layout_.ai_pill_rect, 4.0f * s, 4.0f * s), brush_);

        brush_->SetColor(pal.ai_pill_text);
        fmt_badge_->SetTextAlignment(DWRITE_TEXT_ALIGNMENT_CENTER);
        rt_->DrawTextW(
            layout_.ai_pill_text.c_str(),
            static_cast<UINT32>(layout_.ai_pill_text.size()),
            fmt_badge_,
            layout_.ai_pill_rect,
            brush_);
    }

    // Pager controls: ‹  1/4  ›
    if (layout_.show_pager && fmt_comment_) {
        if (hover_prev_) {
            brush_->SetColor(pal.hover_fill);
            rt_->FillRoundedRectangle(D2D1::RoundedRect(layout_.prev_btn_dip, 4.0f * s, 4.0f * s), brush_);
        }
        if (hover_next_) {
            brush_->SetColor(pal.hover_fill);
            rt_->FillRoundedRectangle(D2D1::RoundedRect(layout_.next_btn_dip, 4.0f * s, 4.0f * s), brush_);
        }

        fmt_comment_->SetTextAlignment(DWRITE_TEXT_ALIGNMENT_CENTER);
        brush_->SetColor(hover_prev_ ? pal.accent : pal.text_secondary);
        rt_->DrawTextW(L"\u2039", 1, fmt_comment_, layout_.prev_btn_dip, brush_);

        brush_->SetColor(pal.text_secondary);
        rt_->DrawTextW(
            layout_.page_text.c_str(),
            static_cast<UINT32>(layout_.page_text.size()),
            fmt_comment_,
            layout_.page_text_rect,
            brush_);

        brush_->SetColor(hover_next_ ? pal.accent : pal.text_secondary);
        rt_->DrawTextW(L"\u203A", 1, fmt_comment_, layout_.next_btn_dip, brush_);
    }

    // Subtle 1px divider line
    if (!layout_.items.empty()) {
        brush_->SetColor(pal.divider);
        rt_->DrawLine(
            D2D1::Point2F(10.0f * s, layout_.divider_y),
            D2D1::Point2F(layout_.dip_w - 10.0f * s, layout_.divider_y),
            brush_,
            1.0f);
    }

    if ((state_.reserve_async_row || !state_.async_candidates.empty()) && fmt_comment_) {
        brush_->SetColor(pal.divider);
        const float y = layout_.async_label_rect.top - 2.0f * s;
        rt_->DrawLine(D2D1::Point2F(10.0f * s, y), D2D1::Point2F(layout_.dip_w - 10.0f * s, y), brush_);
        brush_->SetColor(state_.async_cursor >= 0 ? pal.accent : pal.text_secondary);
        fmt_comment_->SetTextAlignment(DWRITE_TEXT_ALIGNMENT_LEADING);
        const wchar_t *label = state_.async_candidates.empty() ? L"\u2026" :
            state_.async_cursor >= 0 ? L"\u5F02\u6B65 \u2191" : L"\u5F02\u6B65 \u2193";
        rt_->DrawTextW(label, static_cast<UINT32>(std::wcslen(label)), fmt_comment_, layout_.async_label_rect, brush_);
    }

    // Candidate items
    for (size_t i = 0; i < layout_.items.size(); ++i) {
        const auto &mi = layout_.items[i];
        const bool item_vertical = vertical && mi.async_index < 0;
        const bool active = mi.async_index >= 0 ? mi.async_index == state_.async_cursor :
            state_.async_cursor < 0 && static_cast<int>(i) == state_.cursor_in_page;
        const bool hovered = (static_cast<int>(i) == hover_index_);

        if (active) {
            brush_->SetColor(pal.active_fill);
            rt_->FillRoundedRectangle(D2D1::RoundedRect(mi.dip_rect, 6.0f * s, 6.0f * s), brush_);

            // Fluent accent indicator pill (left vertical bar in vertical mode, bottom centered bar in horizontal mode)
            brush_->SetColor(pal.accent);
            if (item_vertical) {
                float bar_h = std::min(16.0f * s, (mi.dip_rect.bottom - mi.dip_rect.top) * 0.55f);
                float mid_y = (mi.dip_rect.top + mi.dip_rect.bottom) * 0.5f;
                D2D1_RECT_F bar = D2D1::RectF(
                    mi.dip_rect.left + 2.0f * s,
                    mid_y - bar_h * 0.5f,
                    mi.dip_rect.left + 5.0f * s,
                    mid_y + bar_h * 0.5f);
                rt_->FillRoundedRectangle(D2D1::RoundedRect(bar, 1.5f * s, 1.5f * s), brush_);
            } else {
                float bar_w = std::min(18.0f * s, (mi.dip_rect.right - mi.dip_rect.left) * 0.45f);
                float mid_x = (mi.dip_rect.left + mi.dip_rect.right) * 0.5f;
                D2D1_RECT_F bar = D2D1::RectF(
                    mid_x - bar_w * 0.5f,
                    mi.dip_rect.bottom - 3.0f * s,
                    mid_x + bar_w * 0.5f,
                    mi.dip_rect.bottom - 0.8f * s);
                rt_->FillRoundedRectangle(D2D1::RoundedRect(bar, 1.2f * s, 1.2f * s), brush_);
            }
        } else if (hovered) {
            brush_->SetColor(pal.hover_fill);
            rt_->FillRoundedRectangle(D2D1::RoundedRect(mi.dip_rect, 6.0f * s, 6.0f * s), brush_);
        }

        float cur_x = mi.dip_rect.left + item_pad_x + (item_vertical && active ? 2.0f * s : 0.0f);
        const float top = mi.dip_rect.top;
        const float bot = mi.dip_rect.bottom;

        // Index (1..9)
        if (fmt_index_) {
            fmt_index_->SetTextAlignment(DWRITE_TEXT_ALIGNMENT_LEADING);
            brush_->SetColor(active ? pal.index_active : pal.index_normal);
            D2D1_RECT_F idx_rc = D2D1::RectF(cur_x, top, cur_x + mi.index_w + 2.0f, bot);
            rt_->DrawTextW(
                mi.index_text.c_str(),
                static_cast<UINT32>(mi.index_text.size()),
                fmt_index_,
                idx_rc,
                brush_);
            cur_x += mi.index_w + inner_gap;
        }

        // Candidate text
        if (fmt_cand_ && !mi.main_text.empty() && cur_x < mi.dip_rect.right - item_pad_x) {
            fmt_cand_->SetTextAlignment(DWRITE_TEXT_ALIGNMENT_LEADING);
            brush_->SetColor(pal.text_primary);
            D2D1_RECT_F main_rc = D2D1::RectF(
                cur_x, top, std::min(mi.dip_rect.right - item_pad_x, cur_x + mi.main_w + 2.0f), bot);
            rt_->DrawTextW(
                mi.main_text.c_str(),
                static_cast<UINT32>(mi.main_text.size()),
                fmt_cand_,
                main_rc,
                brush_,
                D2D1_DRAW_TEXT_OPTIONS_CLIP);
            cur_x += mi.main_w;
        }

        // Optional comment
        if (fmt_comment_ && !mi.comment_text.empty()) {
            cur_x += inner_gap;
            fmt_comment_->SetTextAlignment(DWRITE_TEXT_ALIGNMENT_LEADING);
            brush_->SetColor(pal.text_secondary);
            D2D1_RECT_F cmt_rc = D2D1::RectF(
                cur_x, top, std::min(mi.dip_rect.right - item_pad_x, cur_x + mi.comment_w + 2.0f), bot);
            rt_->DrawTextW(
                mi.comment_text.c_str(),
                static_cast<UINT32>(mi.comment_text.size()),
                fmt_comment_,
                cmt_rc,
                brush_,
                D2D1_DRAW_TEXT_OPTIONS_CLIP);
            cur_x += mi.comment_w;
        }

        // Optional badge pill
        if (fmt_badge_ && !mi.badge_text.empty()) {
            float bh = 16.0f * s;
            float btop = (top + bot - bh) * 0.5f;
            float bx = item_vertical
                           ? std::max(cur_x + inner_gap, mi.dip_rect.right - item_pad_x - mi.badge_w)
                           : (cur_x + inner_gap);
            D2D1_RECT_F badge_rc = D2D1::RectF(
                bx,
                btop,
                std::min(mi.dip_rect.right - 4.0f * s, bx + mi.badge_w),
                btop + bh);

            if (badge_rc.right > badge_rc.left + pill_pad_x) {
                brush_->SetColor(pal.pill_bg);
                rt_->FillRoundedRectangle(D2D1::RoundedRect(badge_rc, 4.0f * s, 4.0f * s), brush_);
                brush_->SetColor(pal.pill_text);
                fmt_badge_->SetTextAlignment(DWRITE_TEXT_ALIGNMENT_CENTER);
                rt_->DrawTextW(
                    mi.badge_text.c_str(),
                    static_cast<UINT32>(mi.badge_text.size()),
                    fmt_badge_,
                    badge_rc,
                    brush_,
                    D2D1_DRAW_TEXT_OPTIONS_CLIP);
            }
        }
    }

    HRESULT hr = rt_->EndDraw();
    if (hr == D2DERR_RECREATE_TARGET) {
        discard_device_resources();
        InvalidateRect(hwnd_, nullptr, FALSE);
    }
}

void CandidateWindow::update_hover(int phys_x, int phys_y) {
    POINT pt{phys_x, phys_y};
    int new_hover = -1;
    bool new_prev = false;
    bool new_next = false;

    if (layout_.show_pager && PtInRect(&layout_.prev_btn_phys, pt)) {
        new_prev = true;
    } else if (layout_.show_pager && PtInRect(&layout_.next_btn_phys, pt)) {
        new_next = true;
    } else {
        for (size_t i = 0; i < layout_.items.size(); ++i) {
            if (PtInRect(&layout_.items[i].phys_rect, pt)) {
                new_hover = static_cast<int>(i);
                break;
            }
        }
    }

    if (new_hover != hover_index_ || new_prev != hover_prev_ || new_next != hover_next_) {
        hover_index_ = new_hover;
        hover_prev_ = new_prev;
        hover_next_ = new_next;
        InvalidateRect(hwnd_, nullptr, FALSE);
    }
}

LRESULT CALLBACK CandidateWindow::wnd_proc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    CandidateWindow *self = nullptr;
    if (msg == WM_NCCREATE) {
        auto *cs = reinterpret_cast<CREATESTRUCTW *>(lParam);
        self = static_cast<CandidateWindow *>(cs->lpCreateParams);
        SetWindowLongPtrW(hwnd, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(self));
        self->hwnd_ = hwnd;
    } else {
        self = reinterpret_cast<CandidateWindow *>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
    }

    if (self) {
        return self->handle_message(msg, wParam, lParam);
    }
    return DefWindowProcW(hwnd, msg, wParam, lParam);
}

LRESULT CandidateWindow::handle_message(UINT msg, WPARAM wParam, LPARAM lParam) {
    switch (msg) {
    case WM_MOUSEACTIVATE:
        // Critical: never steal focus from the target application!
        return MA_NOACTIVATE;

    case WM_ERASEBKGND:
        return 1;

    case WM_PAINT: {
        PAINTSTRUCT ps{};
        BeginPaint(hwnd_, &ps);
        render();
        EndPaint(hwnd_, &ps);
        return 0;
    }

    case WM_MOUSEMOVE: {
        if (!tracking_mouse_) {
            TRACKMOUSEEVENT tme{};
            tme.cbSize = sizeof(tme);
            tme.dwFlags = TME_LEAVE;
            tme.hwndTrack = hwnd_;
            TrackMouseEvent(&tme);
            tracking_mouse_ = true;
        }
        update_hover(GET_X_LPARAM(lParam), GET_Y_LPARAM(lParam));
        return 0;
    }

    case WM_MOUSELEAVE:
        tracking_mouse_ = false;
        if (hover_index_ != -1 || hover_prev_ || hover_next_) {
            hover_index_ = -1;
            hover_prev_ = false;
            hover_next_ = false;
            InvalidateRect(hwnd_, nullptr, FALSE);
        }
        return 0;

    case WM_LBUTTONDOWN: {
        POINT pt{GET_X_LPARAM(lParam), GET_Y_LPARAM(lParam)};
        if (layout_.show_pager && PtInRect(&layout_.prev_btn_phys, pt)) {
            if (flip_page_cb_) flip_page_cb_(-1);
            return 0;
        }
        if (layout_.show_pager && PtInRect(&layout_.next_btn_phys, pt)) {
            if (flip_page_cb_) flip_page_cb_(+1);
            return 0;
        }
        for (size_t i = 0; i < layout_.items.size(); ++i) {
            if (PtInRect(&layout_.items[i].phys_rect, pt)) {
                if (select_cb_) {
                    const int async_index = layout_.items[i].async_index;
                    const std::string ic = state_.ic;
                    if (async_index >= 0 && async_index < static_cast<int>(state_.async_candidates.size())) {
                        const auto id = state_.async_candidates[static_cast<size_t>(async_index)].id;
                        select_cb_(ic, async_index, id);
                    } else if (async_index < 0) {
                        select_cb_(ic, static_cast<int>(i), {});
                    }
                }
                return 0;
            }
        }
        return 0;
    }

    case WM_MOUSEWHEEL: {
        short delta = GET_WHEEL_DELTA_WPARAM(wParam);
        if (delta > 0 && flip_page_cb_) {
            flip_page_cb_(-1);
        } else if (delta < 0 && flip_page_cb_) {
            flip_page_cb_(+1);
        }
        return 0;
    }

    case WM_DPICHANGED: {
        dpi_ = static_cast<float>(HIWORD(wParam));
        if (rt_) rt_->SetDpi(dpi_, dpi_);
        if (visible_) {
            compute_layout();
            position_and_show();
            InvalidateRect(hwnd_, nullptr, FALSE);
        }
        return 0;
    }

    case WM_SETTINGCHANGE: {
        bool dark = detect_dark_theme();
        if (dark != is_dark_) {
            is_dark_ = dark;
            if (visible_) InvalidateRect(hwnd_, nullptr, FALSE);
        }
        return 0;
    }

    default:
        return DefWindowProcW(hwnd_, msg, wParam, lParam);
    }
}

} // namespace nexime::server
