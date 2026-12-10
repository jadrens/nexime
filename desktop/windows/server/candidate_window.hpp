#pragma once

#include <functional>
#include <string>
#include <vector>

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#ifdef MOD_SHIFT
#undef MOD_SHIFT
#endif
#ifdef MOD_ALT
#undef MOD_ALT
#endif
#include <d2d1.h>
#include <dwrite.h>

#include "common/protocol.hpp"
#include "engine/config.hpp"

namespace nexime::server {

class CandidateWindow {
public:
    using SelectPageIndexCallback = std::function<void(const std::string &ic, int row_index, const std::string &async_id)>;
    using FlipPageCallback = std::function<void(int delta)>;

    CandidateWindow();
    ~CandidateWindow();

    CandidateWindow(const CandidateWindow &) = delete;
    CandidateWindow &operator=(const CandidateWindow &) = delete;

    void set_select_callback(SelectPageIndexCallback cb);
    void set_flip_page_callback(FlipPageCallback cb);

    bool create(HINSTANCE hinst);
    void destroy();

    void apply_config(const engine::UserConfig &cfg);
    void update(const proto::KeyReply &reply);
    void hide();

    HWND hwnd() const { return hwnd_; }
    bool is_visible() const { return visible_; }

private:
    struct Palette {
        D2D1_COLOR_F bg{};
        D2D1_COLOR_F border{};
        D2D1_COLOR_F divider{};
        D2D1_COLOR_F accent{};
        D2D1_COLOR_F active_fill{};
        D2D1_COLOR_F hover_fill{};
        D2D1_COLOR_F text_primary{};
        D2D1_COLOR_F text_secondary{};
        D2D1_COLOR_F index_active{};
        D2D1_COLOR_F index_normal{};
        D2D1_COLOR_F pill_bg{};
        D2D1_COLOR_F pill_text{};
        D2D1_COLOR_F ai_pill_bg{};
        D2D1_COLOR_F ai_pill_text{};
    };

    struct MeasuredItem {
        std::wstring index_text;
        std::wstring main_text;
        std::wstring comment_text;
        std::wstring badge_text;
        float index_w = 0.0f;
        float main_w = 0.0f;
        float comment_w = 0.0f;
        float badge_w = 0.0f;
        float text_h = 0.0f;
        int async_index = -1;
        D2D1_RECT_F dip_rect{};
        RECT phys_rect{};
    };

    struct LayoutState {
        float dip_w = 220.0f;
        float dip_h = 72.0f;
        int phys_w = 220;
        int phys_h = 72;

        std::wstring header_text;
        std::wstring ai_pill_text;
        std::wstring page_text;
        bool show_ai_pill = false;
        bool show_pager = false;

        D2D1_RECT_F header_text_rect{};
        D2D1_RECT_F ai_pill_rect{};
        D2D1_RECT_F prev_btn_dip{};
        D2D1_RECT_F page_text_rect{};
        D2D1_RECT_F async_label_rect{};
        D2D1_RECT_F next_btn_dip{};
        RECT prev_btn_phys{};
        RECT next_btn_phys{};
        float divider_y = 0.0f;

        std::vector<MeasuredItem> items;
    };

    static LRESULT CALLBACK wnd_proc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam);
    LRESULT handle_message(UINT msg, WPARAM wParam, LPARAM lParam);

    bool init_d2d_independent();
    bool recreate_text_formats();
    bool ensure_render_target();
    void discard_device_resources();
    void apply_dwm_rounded_corners();
    void refresh_dpi();
    bool detect_dark_theme() const;
    Palette active_palette() const;

    void measure_text(
        const std::wstring &text,
        IDWriteTextFormat *fmt,
        float max_width,
        float &out_w,
        float &out_h) const;

    void compute_layout();
    void position_and_show();
    void render();
    void update_hover(int phys_x, int phys_y);

    HWND hwnd_ = nullptr;
    HINSTANCE hinst_ = nullptr;
    bool visible_ = false;
    bool tracking_mouse_ = false;

    float dpi_ = 96.0f;
    double ui_scale_ = 1.0;
    std::string theme_ = "auto";
    std::string layout_mode_ = "horizontal";
    bool is_dark_ = false;

    proto::KeyReply state_{};
    LayoutState layout_{};

    int hover_index_ = -1;
    bool hover_prev_ = false;
    bool hover_next_ = false;

    SelectPageIndexCallback select_cb_;
    FlipPageCallback flip_page_cb_;

    ID2D1Factory *d2d_factory_ = nullptr;
    IDWriteFactory *dwrite_factory_ = nullptr;
    IDWriteTextFormat *fmt_header_ = nullptr;
    IDWriteTextFormat *fmt_cand_ = nullptr;
    IDWriteTextFormat *fmt_index_ = nullptr;
    IDWriteTextFormat *fmt_comment_ = nullptr;
    IDWriteTextFormat *fmt_badge_ = nullptr;

    ID2D1HwndRenderTarget *rt_ = nullptr;
    ID2D1SolidColorBrush *brush_ = nullptr;
};

} // namespace nexime::server
