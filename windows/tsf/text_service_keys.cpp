#include "tsf/text_service.hpp"

#include "common/nexime_guids.h"
#include "tsf/async_row_keys.hpp"
#include "tsf/edit_session.hpp"
#include "tsf/key_mapper.hpp"

namespace nexime::tsf {

namespace {

constexpr wchar_t kMsgWndClassName[] = L"NeximeTsfMsgWindowClass";

bool is_alt_vk(WPARAM vk) {
    return vk == VK_MENU || vk == VK_LMENU || vk == VK_RMENU;
}

bool is_bare_alt(uint32_t states) {
    return (states & (proto::MOD_SHIFT | proto::MOD_CTRL | proto::MOD_SUPER)) == 0;
}

} // namespace

// -----------------------------------------------------------------------------
// Hidden Message Window & Context / Composition Helpers
// -----------------------------------------------------------------------------

bool NeximeTextService::create_message_window() {
    if (msg_hwnd_) return true;

    WNDCLASSEXW wc{};
    wc.cbSize = sizeof(wc);
    wc.lpfnWndProc = &NeximeTextService::msg_wnd_proc;
    wc.hInstance = g_hInst;
    wc.lpszClassName = kMsgWndClassName;
    RegisterClassExW(&wc); // ignore ERROR_CLASS_ALREADY_EXISTS

    msg_hwnd_ = CreateWindowExW(
        0,
        kMsgWndClassName,
        L"",
        0,
        0, 0, 0, 0,
        HWND_MESSAGE,
        nullptr,
        g_hInst,
        this);
    return msg_hwnd_ != nullptr;
}

void NeximeTextService::destroy_message_window() {
    if (!msg_hwnd_) return;

    // Drain any unread WM_NEXIME_* heap payloads before destroying the message window.
    MSG msg{};
    while (PeekMessageW(&msg, msg_hwnd_, WM_NEXIME_STATE_UPDATE, WM_NEXIME_COMMIT, PM_REMOVE)) {
        if (msg.message == WM_NEXIME_STATE_UPDATE) {
            delete reinterpret_cast<proto::KeyReply *>(msg.lParam);
        } else if (msg.message == WM_NEXIME_COMMIT) {
            delete reinterpret_cast<CommitNotification *>(msg.lParam);
        }
    }

    SetWindowLongPtrW(msg_hwnd_, GWLP_USERDATA, 0);
    DestroyWindow(msg_hwnd_);
    msg_hwnd_ = nullptr;
}

LRESULT CALLBACK NeximeTextService::msg_wnd_proc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam) {
    if (msg == WM_NCCREATE) {
        auto *cs = reinterpret_cast<CREATESTRUCTW *>(lParam);
        SetWindowLongPtrW(hwnd, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(cs->lpCreateParams));
        return TRUE;
    }

    auto *self = reinterpret_cast<NeximeTextService *>(GetWindowLongPtrW(hwnd, GWLP_USERDATA));
    if (msg == WM_NEXIME_STATE_UPDATE) {
        auto *payload = reinterpret_cast<proto::KeyReply *>(lParam);
        if (self) {
            self->handle_async_state_update(payload);
        }
        delete payload;
        return 0;
    }
    if (msg == WM_NEXIME_COMMIT) {
        auto *payload = reinterpret_cast<CommitNotification *>(lParam);
        if (self) {
            self->handle_external_commit(payload);
        }
        delete payload;
        return 0;
    }
    return DefWindowProcW(hwnd, msg, wParam, lParam);
}

void NeximeTextService::set_composition(ITfComposition *comp) {
    if (composition_ == comp) return;
    if (composition_) {
        composition_->Release();
    }
    composition_ = comp;
    if (composition_) {
        composition_->AddRef();
    }
}

void NeximeTextService::set_active_context(ITfContext *ctx) {
    if (active_context_ == ctx) return;
    pending_alt_tap_ = 0;
    has_async_candidates_ = false;
    async_cursor_ = -1;
    if (active_context_) {
        active_context_->Release();
    }
    active_context_ = ctx;
    if (active_context_) {
        active_context_->AddRef();
    }
}

ITfContext *NeximeTextService::get_focused_context_addref() {
    if (active_context_) {
        active_context_->AddRef();
        return active_context_;
    }
    if (!thread_mgr_) return nullptr;
    ITfDocumentMgr *doc_mgr = nullptr;
    if (FAILED(thread_mgr_->GetFocus(&doc_mgr)) || !doc_mgr) {
        return nullptr;
    }
    ITfContext *top_ctx = nullptr;
    doc_mgr->GetTop(&top_ctx);
    doc_mgr->Release();
    return top_ctx;
}

void NeximeTextService::clear_pending_caches() {
    pending_alt_tap_ = 0;
    shift_pending_local_ = false;
    shift_press_ms_ = 0;
    last_idle_digit_ = false;
}

void NeximeTextService::update_sub_mode(const std::string &sub_mode) {
    if (sub_mode.empty() || sub_mode == sub_mode_) return;
    sub_mode_ = sub_mode;
    if (langbar_tray_btn_) {
        langbar_tray_btn_->set_sub_mode(sub_mode_);
    }
}

void NeximeTextService::update_async_row(const proto::KeyReply &reply) {
    if (reply.seq > seq_) seq_ = reply.seq;
    has_async_candidates_ = reply.visible && !reply.async_candidates.empty();
    async_cursor_ = has_async_candidates_ ? reply.async_cursor : -1;
}

void NeximeTextService::on_langbar_toggle_mode() {
    std::string new_mode;
    if (ipc_.send_toggle_mode(&new_mode) && !new_mode.empty()) {
        update_sub_mode(new_mode);
    }
}

void NeximeTextService::on_langbar_select_schema(const std::string &schema_id) {
    if (!schema_id.empty()) {
        ipc_.send_set_schema(schema_id);
    }
}

// -----------------------------------------------------------------------------
// ITfThreadMgrEventSink
// -----------------------------------------------------------------------------

STDMETHODIMP NeximeTextService::OnInitDocumentMgr(ITfDocumentMgr * /*pdim*/) {
    return S_OK;
}

STDMETHODIMP NeximeTextService::OnUninitDocumentMgr(ITfDocumentMgr * /*pdim*/) {
    return S_OK;
}

STDMETHODIMP NeximeTextService::OnSetFocus(ITfDocumentMgr *pdimFocus, ITfDocumentMgr *pdimPrevFocus) {
    clear_pending_caches();
    shift_pending_local_ = false;

    if (pdimPrevFocus != nullptr || composing_ || composition_ != nullptr || has_async_candidates_) {
        reset_focused_context();
    }

    ITfContext *new_ctx = nullptr;
    if (pdimFocus) {
        pdimFocus->GetTop(&new_ctx);
    }
    set_active_context(new_ctx);
    if (new_ctx) {
        new_ctx->Release();
    }

    return S_OK;
}

void NeximeTextService::reset_focused_context() {
    ++seq_;
    pending_alt_tap_ = 0;
    has_async_candidates_ = false;
    async_cursor_ = -1;
    if (composing_ || composition_ != nullptr) {
        if (active_context_) {
            HRESULT hr_ses = S_OK;
            auto *session = new CompositionUpdateSession(this, active_context_, "", "", true);
            active_context_->RequestEditSession(
                client_id_, session, TF_ES_ASYNCDONTCARE | TF_ES_READWRITE, &hr_ses);
            session->Release();
        }
        composing_ = false;
        current_preedit_.clear();
    }
    ipc_.send_reset(ic_id_, "focus_out", nullptr);
}

STDMETHODIMP NeximeTextService::OnPushContext(ITfContext *pic) {
    if (pic) {
        if (active_context_ && active_context_ != pic) {
            clear_pending_caches();
            shift_pending_local_ = false;
            reset_focused_context();
        }
        set_active_context(pic);
    }
    return S_OK;
}

STDMETHODIMP NeximeTextService::OnPopContext(ITfContext *pic) {
    if (pic && active_context_ == pic) {
        clear_pending_caches();
        shift_pending_local_ = false;
        reset_focused_context();
        set_active_context(nullptr);
    }
    return S_OK;
}

// -----------------------------------------------------------------------------
// ITfCompositionSink
// -----------------------------------------------------------------------------

STDMETHODIMP NeximeTextService::OnCompositionTerminated(
    TfEditCookie /*ecWrite*/, ITfComposition *pComposition) {
    if (composition_ && (!pComposition || composition_ == pComposition)) {
        set_composition(nullptr);
    }
    if (composing_) {
        composing_ = false;
        current_preedit_.clear();
        ++seq_;
        ipc_.send_reset(ic_id_, "reset", nullptr);
    }
    return S_OK;
}

// -----------------------------------------------------------------------------
// ITfKeyEventSink
// -----------------------------------------------------------------------------

STDMETHODIMP NeximeTextService::OnSetFocus(BOOL fForeground) {
    if (!fForeground) {
        clear_pending_caches();
        shift_pending_local_ = false;
        if (composing_ || has_async_candidates_) reset_focused_context();
    }
    return S_OK;
}

bool NeximeTextService::should_bypass_shortcut(WPARAM vk, uint32_t states) const {
    // Always pass Alt+* (Alt+Tab, Alt+F4, menu accelerators) and Win+* (Win+Space, Win+D).
    if ((states & (proto::MOD_ALT | proto::MOD_SUPER)) != 0) {
        return true;
    }

    if ((states & proto::MOD_CTRL) != 0) {
        // Allow Ctrl+` (schema menu) and Ctrl+Delete / Ctrl+BackSpace while composing.
        if (vk == VK_OEM_3 && (states & proto::MOD_SHIFT) == 0) {
            return false;
        }
        if (composing_ && (vk == VK_DELETE || vk == VK_BACK)) {
            return false;
        }
        // Pass Ctrl+C, Ctrl+V, Ctrl+A, Ctrl+Z, Ctrl+X, Ctrl+S, etc. directly to host app.
        return true;
    }

    return false;
}

bool NeximeTextService::query_context(
    ITfContext *pic, std::string &out_ctx, proto::CursorRect &out_cursor, bool *out_private) {
    if (!pic) return false;
    HRESULT hr_ses = S_OK;
    auto *session = new QueryContextSession(pic, &out_ctx, &out_cursor, out_private);
    HRESULT hr = pic->RequestEditSession(
        client_id_, session, TF_ES_SYNC | TF_ES_READ, &hr_ses);
    session->Release();
    return SUCCEEDED(hr) && SUCCEEDED(hr_ses);
}

void NeximeTextService::apply_reply(
    ITfContext *pic, const proto::KeyReply &reply, bool async_session) {
    update_sub_mode(reply.sub_mode);
    update_async_row(reply);

    const bool has_commit = !reply.commit.empty();
    const bool has_preedit = !reply.preedit.empty();
    const bool need_session = has_commit || has_preedit || (composition_ != nullptr) || composing_;

    composing_ = has_preedit;
    current_preedit_ = reply.preedit;
    if (has_preedit) {
        last_idle_digit_ = false;
    } else if (has_commit) {
        const char last_ch = reply.commit.back();
        last_idle_digit_ = (last_ch >= '0' && last_ch <= '9');
    }

    if (need_session && pic) {
        HRESULT hr_ses = S_OK;
        auto *session = new CompositionUpdateSession(
            this, pic, reply.commit, reply.preedit, true);
        DWORD flags = async_session
            ? (TF_ES_ASYNCDONTCARE | TF_ES_READWRITE)
            : (TF_ES_SYNC | TF_ES_READWRITE);
        HRESULT hr = pic->RequestEditSession(client_id_, session, flags, &hr_ses);
        if (!async_session && hr == TS_E_SYNCHRONOUS) {
            pic->RequestEditSession(
                client_id_, session, TF_ES_ASYNCDONTCARE | TF_ES_READWRITE, &hr_ses);
        }
        session->Release();
    }
}

bool NeximeTextService::will_eat_keydown(ITfContext *pic, WPARAM wParam, LPARAM lParam) {
    proto::KeyEventRequest req = map_win32_key(wParam, lParam, false);

    // 1. Bare Shift press: start local tap timer idempotently, NEVER eat Shift key-down.
    if (is_shift_vk(wParam)) {
        if ((req.states & (proto::MOD_CTRL | proto::MOD_ALT | proto::MOD_SUPER)) == 0) {
            if (!shift_pending_local_) {
                shift_pending_local_ = true;
                shift_press_ms_ = GetTickCount64();
            }
        } else {
            shift_pending_local_ = false;
            shift_press_ms_ = 0;
        }
        return false;
    }

    // Any non-Shift keydown cancels bare-Shift tap tracking.
    shift_pending_local_ = false;
    shift_press_ms_ = 0;

    // 2. Non-Shift modifier keys & system/editor shortcuts pass through immediately.
    if (is_modifier_vk(wParam) || should_bypass_shortcut(wParam, req.states)) {
        return false;
    }

    // 3. Unknown unmapped key: pass through.
    if (req.sym == 0 && req.key.empty()) {
        return false;
    }

    // 4. F4 and Ctrl+` ALWAYS toggle /schema menu (even in English mode).
    const bool is_ctrl_grave =
        (req.states & proto::MOD_CTRL) != 0 &&
        (req.states & (proto::MOD_ALT | proto::MOD_SUPER)) == 0 &&
        (req.sym == proto::SYM_GRAVE || req.key == "`");
    if (req.sym == proto::SYM_F4 || req.key == "F4" || is_ctrl_grave) {
        return true;
    }

    // 5. While actively composing (pinyin, /cmd, or =calc), eat all non-shortcut keys.
    if (composing_) {
        return true;
    }

    // 6. Idle in English mode: pass all other keys straight to host app.
    if (sub_mode_ == "En" || sub_mode_ == "EN" || sub_mode_ == "en") {
        return false;
    }

    if (is_async_row_key(req, has_async_candidates_, async_cursor_)) return true;

    // 7. Idle in Chinese mode: eat only keys that start composition or map to Chinese punctuation.
    if ((req.states & (proto::MOD_CTRL | proto::MOD_ALT | proto::MOD_SUPER)) != 0) {
        return false;
    }

    const char ch = (req.key.size() == 1) ? req.key[0] : '\0';
    const bool is_numpad_digit =
        (req.sym >= proto::SYM_KP_0 && req.sym <= proto::SYM_KP_9);
    const bool is_idle_digit =
        ((req.states & proto::MOD_SHIFT) == 0) &&
        ((ch >= '0' && ch <= '9') || is_numpad_digit);

    if (is_idle_digit) {
        last_idle_digit_ = true;
        return false;
    }

    if (ch == '\0') {
        last_idle_digit_ = false;
        return false;
    }

    if ((req.states & proto::MOD_SHIFT) == 0) {
        if ((ch >= 'a' && ch <= 'z') || ch == '/' || ch == '=') {
            last_idle_digit_ = false;
            return true;
        }
    }

    // Numeric '.' / ':' after a digit passes through (e.g. 3.14, 12:30).
    // Check both local last_idle_digit_ (for legacy Win32 Edit controls whose
    // ITfRange::ShiftStart returns empty outside composition) and surrounding text.
    if (ch == '.' || ch == ':') {
        if (last_idle_digit_) {
            return false;
        }
        std::string ctx;
        proto::CursorRect dummy_cursor;
        if (pic && query_context(pic, ctx, dummy_cursor) &&
            !ctx.empty() && ctx.back() >= '0' && ctx.back() <= '9') {
            return false;
        }
        return true;
    }

    last_idle_digit_ = false;

    switch (ch) {
    case ',': case '?': case '!': case ';':
    case '(': case ')': case '<': case '>':
    case '\\': case '[': case ']':
    case '$': case '^': case '_':
    case '"': case '\'':
        return true;
    default:
        return false;
    }
}

bool NeximeTextService::evaluate_keydown(
    ITfContext *pic, WPARAM wParam, LPARAM lParam, proto::KeyReply &out_reply, bool &out_eaten) {
    out_eaten = false;
    proto::KeyEventRequest req = map_win32_key(wParam, lParam, false);

    // Non-Shift keydown cancels bare-Shift tap tracking.
    if (!is_shift_vk(wParam)) {
        shift_pending_local_ = false;
        shift_press_ms_ = 0;
    } else {
        return true;
    }

    // Non-Shift modifier keys & system/editor shortcuts pass through immediately.
    if (is_modifier_vk(wParam) || should_bypass_shortcut(wParam, req.states)) {
        return true;
    }

    // Unknown unmapped key with zero sym/key: pass through.
    if (req.sym == 0 && req.key.empty()) {
        return true;
    }

    req.ic = ic_id_;
    req.program = program_name_;
    req.seq = ++seq_;
    req.private_mode = true;
    query_context(pic, req.ctx, req.cursor, &req.private_mode);

    if (!ipc_.send_key_event(req, out_reply)) {
        has_async_candidates_ = false;
        async_cursor_ = -1;
        return false;
    }

    update_sub_mode(out_reply.sub_mode);
    out_eaten = out_reply.handled;
    if (!out_eaten) update_async_row(out_reply);
    return true;
}

STDMETHODIMP NeximeTextService::OnTestKeyDown(
    ITfContext *pic, WPARAM wParam, LPARAM lParam, BOOL *pfEaten) {
    if (!pfEaten) return E_INVALIDARG;
    *pfEaten = FALSE;

    if (!pic) return S_OK;
    set_active_context(pic);

    if (is_alt_vk(wParam)) {
        const auto req = map_win32_key(wParam, lParam, false);
        const bool repeat = (static_cast<ULONG_PTR>(lParam) & (1UL << 30)) != 0;
        if (!repeat) {
            pending_alt_tap_ = composing_ && has_async_candidates_ && is_bare_alt(req.states) &&
                pending_alt_tap_ == 0 ? req.sym : 0;
        }
    } else {
        pending_alt_tap_ = 0;
    }

    // Request OnKeyDown for idle suggestions even on editor keys, so it can
    // dismiss the row before letting the editor process the key.
    const bool eaten = will_eat_keydown(pic, wParam, lParam);
    *pfEaten = (eaten || (!composing_ && has_async_candidates_ && !is_modifier_vk(wParam))) ? TRUE : FALSE;
    return S_OK;
}

STDMETHODIMP NeximeTextService::OnKeyDown(
    ITfContext *pic, WPARAM wParam, LPARAM lParam, BOOL *pfEaten) {
    if (!pfEaten) return E_INVALIDARG;
    *pfEaten = FALSE;

    if (!pic) return S_OK;
    set_active_context(pic);

    if (!composing_ && has_async_candidates_ && !is_modifier_vk(wParam) &&
        !will_eat_keydown(pic, wParam, lParam)) {
        reset_focused_context();
        return S_OK;
    }

    proto::KeyReply reply;
    bool eaten = false;
    if (evaluate_keydown(pic, wParam, lParam, reply, eaten) && eaten) {
        apply_reply(pic, reply, false);
        *pfEaten = TRUE;
    }
    return S_OK;
}

STDMETHODIMP NeximeTextService::OnTestKeyUp(
    ITfContext *pic, WPARAM wParam, LPARAM lParam, BOOL *pfEaten) {
    if (!pfEaten) return E_INVALIDARG;
    *pfEaten = FALSE;

    if (wParam == VK_OEM_PERIOD || wParam == VK_DECIMAL || wParam == VK_OEM_1) {
        last_idle_digit_ = false;
    }

    if (pic && is_alt_vk(wParam)) {
        const auto req = map_win32_key(wParam, lParam, true);
        if (pic == active_context_ && composing_ && has_async_candidates_ &&
            is_bare_alt(req.states) && pending_alt_tap_ == req.sym) {
            *pfEaten = TRUE;
        } else {
            pending_alt_tap_ = 0;
        }
        return S_OK;
    }

    if (!pic || !is_shift_vk(wParam) || !shift_pending_local_) {
        return S_OK;
    }

    proto::KeyEventRequest req = map_win32_key(wParam, lParam, true);
    if ((req.states & (proto::MOD_CTRL | proto::MOD_ALT | proto::MOD_SUPER)) != 0) {
        shift_pending_local_ = false;
        shift_press_ms_ = 0;
        return S_OK;
    }

    const uint64_t elapsed =
        (shift_press_ms_ > 0) ? (GetTickCount64() - shift_press_ms_) : 9999u;
    if (elapsed <= 300u) {
        // Side-effect free: OnKeyUp executes the toggle once.
        *pfEaten = TRUE;
    } else {
        shift_pending_local_ = false;
        shift_press_ms_ = 0;
    }
    return S_OK;
}

STDMETHODIMP NeximeTextService::OnKeyUp(
    ITfContext *pic, WPARAM wParam, LPARAM lParam, BOOL *pfEaten) {
    if (!pfEaten) return E_INVALIDARG;
    *pfEaten = FALSE;

    if (wParam == VK_OEM_PERIOD || wParam == VK_DECIMAL || wParam == VK_OEM_1) {
        last_idle_digit_ = false;
    }

    if (pic && is_alt_vk(wParam)) {
        const auto alt = map_win32_key(wParam, lParam, true);
        const bool toggle = pic == active_context_ && composing_ && has_async_candidates_ &&
            is_bare_alt(alt.states) && pending_alt_tap_ == alt.sym;
        pending_alt_tap_ = 0;
        if (toggle) {
            proto::KeyEventRequest req;
            req.ic = ic_id_;
            req.program = program_name_;
            req.seq = ++seq_;
            const bool to_async = async_cursor_ < 0;
            req.sym = to_async ? proto::SYM_DOWN : proto::SYM_UP;
            req.key = to_async ? "Down" : "Up";
            req.private_mode = true;
            query_context(pic, req.ctx, req.cursor, &req.private_mode);
            if (!req.private_mode) {
                proto::KeyReply reply;
                if (ipc_.send_key_event(req, reply) && reply.handled) {
                    apply_reply(pic, reply, false);
                    *pfEaten = TRUE;
                }
            }
        }
        return S_OK;
    }

    if (!pic || !is_shift_vk(wParam) || !shift_pending_local_) {
        return S_OK;
    }

    shift_pending_local_ = false;
    shift_press_ms_ = 0;
    set_active_context(pic);

    proto::KeyEventRequest down_req = map_win32_key(wParam, lParam, false);
    down_req.states &= ~(proto::MOD_CTRL | proto::MOD_ALT | proto::MOD_SUPER);
    down_req.ic = ic_id_;
    down_req.program = program_name_;
    down_req.seq = ++seq_;
    down_req.private_mode = true;
    query_context(pic, down_req.ctx, down_req.cursor, &down_req.private_mode);
    proto::KeyReply dummy_down;
    ipc_.send_key_event(down_req, dummy_down);

    proto::KeyEventRequest up_req = map_win32_key(wParam, lParam, true);
    up_req.states &= ~(proto::MOD_CTRL | proto::MOD_ALT | proto::MOD_SUPER);
    up_req.ic = ic_id_;
    up_req.program = program_name_;
    up_req.seq = ++seq_;
    up_req.private_mode = down_req.private_mode;
    if (composing_) {
        query_context(pic, up_req.ctx, up_req.cursor, &up_req.private_mode);
    }

    proto::KeyReply reply;
    if (ipc_.send_key_event(up_req, reply)) {
        update_sub_mode(reply.sub_mode);
        if (reply.handled) {
            apply_reply(pic, reply, false);
            *pfEaten = TRUE;
        }
    }
    return S_OK;
}

STDMETHODIMP NeximeTextService::OnPreservedKey(
    ITfContext * /*pic*/, REFGUID /*rguid*/, BOOL *pfEaten) {
    if (pfEaten) *pfEaten = FALSE;
    return S_OK;
}

// -----------------------------------------------------------------------------
// Async Event Handlers (runs on TSF UI thread via HWND_MESSAGE)
// -----------------------------------------------------------------------------

void NeximeTextService::handle_async_state_update(proto::KeyReply *update) {
    if (!update) return;

    // Reject stale refinements from earlier keystrokes or before focus-out/reset.
    if (update->seq != 0 && update->seq < seq_) {
        return;
    }
    update_sub_mode(update->sub_mode);
    update_async_row(*update);

    if (!update->preedit.empty()) {
        if (update->preedit == current_preedit_ && composing_ && composition_ != nullptr) {
            return;
        }
        ITfContext *ctx = get_focused_context_addref();
        if (ctx) {
            composing_ = true;
            current_preedit_ = update->preedit;
            HRESULT hr_ses = S_OK;
            auto *session = new CompositionUpdateSession(
                this, ctx, "", update->preedit, false);
            ctx->RequestEditSession(
                client_id_, session, TF_ES_ASYNCDONTCARE | TF_ES_READWRITE, &hr_ses);
            session->Release();
            ctx->Release();
        }
    } else if (!update->visible && (composing_ || composition_ != nullptr)) {
        ITfContext *ctx = get_focused_context_addref();
        if (ctx) {
            composing_ = false;
            current_preedit_.clear();
            HRESULT hr_ses = S_OK;
            auto *session = new CompositionUpdateSession(this, ctx, "", "", true);
            ctx->RequestEditSession(
                client_id_, session, TF_ES_ASYNCDONTCARE | TF_ES_READWRITE, &hr_ses);
            session->Release();
            ctx->Release();
        }
    }
}

void NeximeTextService::handle_external_commit(CommitNotification *notif) {
    if (!notif || notif->text.empty()) return;

    ITfContext *ctx = get_focused_context_addref();
    if (!ctx) return;

    composing_ = false;
    current_preedit_.clear();
    has_async_candidates_ = false;
    async_cursor_ = -1;

    HRESULT hr_ses = S_OK;
    auto *session = new CompositionUpdateSession(this, ctx, notif->text, "", true);
    ctx->RequestEditSession(
        client_id_, session, TF_ES_ASYNCDONTCARE | TF_ES_READWRITE, &hr_ses);
    session->Release();
    ctx->Release();
}

} // namespace nexime::tsf
