#include "tsf/edit_session.hpp"

#include <inputscope.h>

#include <oleauto.h>

#include <algorithm>
#include <utility>

#include "common/utf8_win.hpp"
#include "tsf/text_service.hpp"

#ifndef TF_INVALID_GUIDATOM
#define TF_INVALID_GUIDATOM ((TfGuidAtom)0)
#endif

namespace nexime::tsf {

namespace {

// Minimal RAII COM pointer to prevent refcount leaks inside edit sessions.
template <typename T>
class ComPtr {
public:
    ComPtr() = default;
    explicit ComPtr(T *p) : ptr_(p) {}
    ~ComPtr() { reset(); }

    ComPtr(const ComPtr &) = delete;
    ComPtr &operator=(const ComPtr &) = delete;

    T *get() const { return ptr_; }
    T *operator->() const { return ptr_; }
    explicit operator bool() const { return ptr_ != nullptr; }

    T **put() {
        reset();
        return &ptr_;
    }

    void reset(T *p = nullptr) {
        if (ptr_) {
            ptr_->Release();
        }
        ptr_ = p;
    }

private:
    T *ptr_ = nullptr;
};

double query_dpi_scale_for_hwnd_or_point(HWND hwnd, POINT pt) {
    using GetDpiForWindowFn = UINT(WINAPI *)(HWND);
    static GetDpiForWindowFn fn_get_dpi_for_window = []() -> GetDpiForWindowFn {
        HMODULE u32 = GetModuleHandleW(L"user32.dll");
        if (!u32) return nullptr;
        return reinterpret_cast<GetDpiForWindowFn>(
            reinterpret_cast<void *>(GetProcAddress(u32, "GetDpiForWindow")));
    }();

    if (fn_get_dpi_for_window) {
        HWND target = hwnd;
        if (!target) {
            target = WindowFromPoint(pt);
        }
        if (target) {
            UINT dpi = fn_get_dpi_for_window(target);
            if (dpi >= 72 && dpi <= 480) {
                return static_cast<double>(dpi) / 96.0;
            }
        }
    }

    HDC hdc = GetDC(hwnd);
    if (hdc) {
        int dpi_x = GetDeviceCaps(hdc, LOGPIXELSX);
        ReleaseDC(hwnd, hdc);
        if (dpi_x >= 72 && dpi_x <= 480) {
            return static_cast<double>(dpi_x) / 96.0;
        }
    }
    return 1.0;
}

bool rect_is_meaningful(const RECT &rc) {
    return (rc.left != 0 || rc.top != 0 || rc.right != 0 || rc.bottom != 0) &&
           (rc.right >= rc.left) && (rc.bottom >= rc.top);
}

bool is_private_input(ITfContext *context, TfEditCookie ec, ITfRange *range, HWND hwnd) {
    GUITHREADINFO gui{sizeof(GUITHREADINFO)};
    if (GetGUIThreadInfo(GetCurrentThreadId(), &gui) && gui.hwndFocus) hwnd = gui.hwndFocus;
    if (hwnd) {
        wchar_t class_name[32]{};
        GetClassNameW(hwnd, class_name, static_cast<int>(std::size(class_name)));
        if ((_wcsicmp(class_name, L"Edit") == 0 || _wcsnicmp(class_name, L"RichEdit", 8) == 0) &&
            (GetWindowLongPtrW(hwnd, GWL_STYLE) & ES_PASSWORD)) return true;
    }
    constexpr GUID input_scope_guid{0x1713dd5a, 0x68e7, 0x4a5b, {0x9a, 0xf6, 0x59, 0x2a, 0x59, 0x5c, 0x77, 0x8d}};
    ComPtr<ITfReadOnlyProperty> property;
    if (!range || FAILED(context->GetAppProperty(input_scope_guid, property.put())) || !property) return false;
    VARIANT value{};
    if (FAILED(property->GetValue(ec, range, &value))) {
        VariantClear(&value);
        return true;
    }
    ComPtr<ITfInputScope> input_scope;
    if (value.vt == VT_UNKNOWN && value.punkVal) {
        value.punkVal->QueryInterface(__uuidof(ITfInputScope), reinterpret_cast<void **>(input_scope.put()));
    }
    VariantClear(&value);
    if (!input_scope) return false;
    InputScope *scopes = nullptr;
    UINT count = 0;
    if (FAILED(input_scope->GetInputScopes(&scopes, &count))) return true;
    bool private_input = false;
    for (UINT i = 0; scopes && i < count; ++i) {
        if (scopes[i] == IS_PASSWORD || scopes[i] == IS_PRIVATE || scopes[i] == IS_NUMERIC_PASSWORD ||
            scopes[i] == IS_NUMERIC_PIN || scopes[i] == IS_ALPHANUMERIC_PIN ||
            scopes[i] == IS_ALPHANUMERIC_PIN_SET) {
            private_input = true;
            break;
        }
    }
    CoTaskMemFree(scopes);
    return private_input;
}

} // namespace

// -----------------------------------------------------------------------------
// QueryContextSession
// -----------------------------------------------------------------------------

QueryContextSession::QueryContextSession(
    ITfContext *context,
    std::string *out_ctx_utf8,
    proto::CursorRect *out_cursor,
    bool *out_private)
    : context_(context), out_ctx_utf8_(out_ctx_utf8), out_cursor_(out_cursor), out_private_(out_private) {
    dll_add_ref();
    if (context_) {
        context_->AddRef();
    }
}

QueryContextSession::~QueryContextSession() {
    if (context_) {
        context_->Release();
        context_ = nullptr;
    }
    dll_release();
}

STDMETHODIMP QueryContextSession::QueryInterface(REFIID riid, void **ppvObj) {
    if (!ppvObj) return E_INVALIDARG;
    *ppvObj = nullptr;
    if (IsEqualIID(riid, IID_IUnknown) || IsEqualIID(riid, IID_ITfEditSession)) {
        *ppvObj = static_cast<ITfEditSession *>(this);
        AddRef();
        return S_OK;
    }
    return E_NOINTERFACE;
}

STDMETHODIMP_(ULONG) QueryContextSession::AddRef() {
    return static_cast<ULONG>(ref_count_.fetch_add(1) + 1);
}

STDMETHODIMP_(ULONG) QueryContextSession::Release() {
    LONG rc = ref_count_.fetch_sub(1) - 1;
    if (rc == 0) {
        delete this;
    }
    return static_cast<ULONG>(rc);
}

STDMETHODIMP QueryContextSession::DoEditSession(TfEditCookie ec) {
    if (!context_) return E_FAIL;

    TF_SELECTION sel{};
    ULONG fetched = 0;
    HRESULT hr = context_->GetSelection(ec, TF_DEFAULT_SELECTION, 1, &sel, &fetched);

    ComPtr<ITfRange> sel_range(sel.range);
    ComPtr<ITfContextView> view;
    context_->GetActiveView(view.put());

    HWND view_hwnd = nullptr;
    if (view) {
        view->GetWnd(&view_hwnd);
    }

    if (SUCCEEDED(hr) && fetched > 0 && sel_range) {
        if (out_private_) *out_private_ = is_private_input(context_, ec, sel_range.get(), view_hwnd);
        // 1. Read up to 96 code points preceding the caret.
        if (out_ctx_utf8_ && (!out_private_ || !*out_private_)) {
            ComPtr<ITfRange> ctx_range;
            if (SUCCEEDED(sel_range->Clone(ctx_range.put())) && ctx_range) {
                ctx_range->Collapse(ec, TF_ANCHOR_START);
                LONG shifted = 0;
                if (SUCCEEDED(ctx_range->ShiftStart(ec, -96, &shifted, nullptr)) && shifted < 0) {
                    wchar_t wbuf[200]{};
                    ULONG cch = 0;
                    if (SUCCEEDED(ctx_range->GetText(ec, 0, wbuf, 192, &cch)) && cch > 0) {
                        std::string raw_utf8 = util::wide_to_utf8(std::wstring_view(wbuf, cch));
                        *out_ctx_utf8_ = util::utf8_tail_codepoints(raw_utf8, 96);
                    }
                }
            }
        }

        // 2. Query caret screen rectangle via ITfContextView::GetTextExt.
        if (out_cursor_ && view) {
            RECT rc{};
            BOOL clipped = FALSE;
            if (SUCCEEDED(view->GetTextExt(ec, sel_range.get(), &rc, &clipped)) &&
                rect_is_meaningful(rc)) {
                out_cursor_->x = rc.left;
                out_cursor_->y = rc.top;
                out_cursor_->w = std::max<int32_t>(2, rc.right - rc.left);
                out_cursor_->h = std::max<int32_t>(16, rc.bottom - rc.top);
                out_cursor_->scale = query_dpi_scale_for_hwnd_or_point(view_hwnd, POINT{rc.left, rc.top});
                out_cursor_->valid = true;
            }
        }
    }

    // 3. Fallback caret query via GetGUIThreadInfo + ClientToScreen.
    if (out_cursor_ && !out_cursor_->valid) {
        GUITHREADINFO gti{};
        gti.cbSize = sizeof(gti);
        if (GetGUIThreadInfo(GetCurrentThreadId(), &gti) && gti.hwndCaret) {
            POINT tl{gti.rcCaret.left, gti.rcCaret.top};
            POINT br{gti.rcCaret.right, gti.rcCaret.bottom};
            if (ClientToScreen(gti.hwndCaret, &tl) && ClientToScreen(gti.hwndCaret, &br)) {
                out_cursor_->x = tl.x;
                out_cursor_->y = tl.y;
                out_cursor_->w = std::max<int32_t>(2, br.x - tl.x);
                out_cursor_->h = std::max<int32_t>(16, br.y - tl.y);
                out_cursor_->scale = query_dpi_scale_for_hwnd_or_point(gti.hwndCaret, tl);
                out_cursor_->valid = true;
            }
        }
    }

    return S_OK;
}

// -----------------------------------------------------------------------------
// CompositionUpdateSession
// -----------------------------------------------------------------------------

CompositionUpdateSession::CompositionUpdateSession(
    NeximeTextService *service,
    ITfContext *context,
    std::string commit_text,
    std::string preedit_text,
    bool clear_if_empty)
    : service_(service),
      context_(context),
      commit_text_(std::move(commit_text)),
      preedit_text_(std::move(preedit_text)),
      clear_if_empty_(clear_if_empty) {
    dll_add_ref();
    if (service_) {
        service_->AddRef();
    }
    if (context_) {
        context_->AddRef();
    }
}

CompositionUpdateSession::~CompositionUpdateSession() {
    if (context_) {
        context_->Release();
        context_ = nullptr;
    }
    if (service_) {
        service_->Release();
        service_ = nullptr;
    }
    dll_release();
}

STDMETHODIMP CompositionUpdateSession::QueryInterface(REFIID riid, void **ppvObj) {
    if (!ppvObj) return E_INVALIDARG;
    *ppvObj = nullptr;
    if (IsEqualIID(riid, IID_IUnknown) || IsEqualIID(riid, IID_ITfEditSession)) {
        *ppvObj = static_cast<ITfEditSession *>(this);
        AddRef();
        return S_OK;
    }
    return E_NOINTERFACE;
}

STDMETHODIMP_(ULONG) CompositionUpdateSession::AddRef() {
    return static_cast<ULONG>(ref_count_.fetch_add(1) + 1);
}

STDMETHODIMP_(ULONG) CompositionUpdateSession::Release() {
    LONG rc = ref_count_.fetch_sub(1) - 1;
    if (rc == 0) {
        delete this;
    }
    return static_cast<ULONG>(rc);
}

void CompositionUpdateSession::apply_display_attribute(
    TfEditCookie ec, ITfContext *ctx, ITfRange *range, TfGuidAtom atom) {
    if (!ctx || !range || atom == TF_INVALID_GUIDATOM) return;
    ComPtr<ITfProperty> prop;
    if (SUCCEEDED(ctx->GetProperty(GUID_PROP_ATTRIBUTE, prop.put())) && prop) {
        VARIANT var;
        VariantInit(&var);
        var.vt = VT_I4;
        var.lVal = static_cast<LONG>(atom);
        prop->SetValue(ec, range, &var);
        VariantClear(&var);
    }
}

void CompositionUpdateSession::clear_display_attribute(
    TfEditCookie ec, ITfContext *ctx, ITfRange *range) {
    if (!ctx || !range) return;
    ComPtr<ITfProperty> prop;
    if (SUCCEEDED(ctx->GetProperty(GUID_PROP_ATTRIBUTE, prop.put())) && prop) {
        prop->Clear(ec, range);
    }
}

void CompositionUpdateSession::collapse_selection_to_end(
    TfEditCookie ec, ITfContext *ctx, ITfRange *range) {
    if (!ctx || !range) return;
    ComPtr<ITfRange> caret;
    if (SUCCEEDED(range->Clone(caret.put())) && caret) {
        caret->Collapse(ec, TF_ANCHOR_END);
        TF_SELECTION sel{};
        sel.range = caret.get();
        sel.style.ase = TF_AE_NONE;
        sel.style.fInterimChar = FALSE;
        ctx->SetSelection(ec, 1, &sel);
    }
}

STDMETHODIMP CompositionUpdateSession::DoEditSession(TfEditCookie ec) {
    if (!service_ || !context_) return E_FAIL;

    const std::wstring wcommit = util::utf8_to_wide(commit_text_);
    const std::wstring wpreedit = util::utf8_to_wide(preedit_text_);

    ITfComposition *comp = service_->composition();

    // 1. Handle commit text (including progressive partial selection where preedit is also non-empty).
    if (!wcommit.empty()) {
        if (comp != nullptr) {
            ComPtr<ITfRange> comp_range;
            if (SUCCEEDED(comp->GetRange(comp_range.put())) && comp_range) {
                clear_display_attribute(ec, context_, comp_range.get());
                comp_range->SetText(ec, 0, wcommit.c_str(), static_cast<LONG>(wcommit.size()));
                collapse_selection_to_end(ec, context_, comp_range.get());
            }
            comp->EndComposition(ec);
            service_->set_composition(nullptr);
            comp = nullptr;
        } else {
            bool inserted = false;
            ComPtr<ITfInsertAtSelection> insert_at_sel;
            if (SUCCEEDED(context_->QueryInterface(
                    IID_ITfInsertAtSelection, reinterpret_cast<void **>(insert_at_sel.put()))) &&
                insert_at_sel) {
                ComPtr<ITfRange> inserted_range;
                if (SUCCEEDED(insert_at_sel->InsertTextAtSelection(
                        ec, 0, wcommit.c_str(), static_cast<LONG>(wcommit.size()),
                        inserted_range.put()))) {
                    if (inserted_range) {
                        collapse_selection_to_end(ec, context_, inserted_range.get());
                    }
                    inserted = true;
                }
            }
            if (!inserted) {
                TF_SELECTION sel{};
                ULONG fetched = 0;
                if (SUCCEEDED(context_->GetSelection(ec, TF_DEFAULT_SELECTION, 1, &sel, &fetched)) &&
                    fetched > 0 && sel.range) {
                    ComPtr<ITfRange> sel_range(sel.range);
                    sel_range->SetText(ec, 0, wcommit.c_str(), static_cast<LONG>(wcommit.size()));
                    collapse_selection_to_end(ec, context_, sel_range.get());
                }
            }
        }
    }

    // 2. Handle active preedit text (starts a new composition if needed, including after partial commit).
    if (!wpreedit.empty()) {
        if (comp == nullptr) {
            ComPtr<ITfRange> start_range;
            ComPtr<ITfInsertAtSelection> insert_at_sel;
            if (SUCCEEDED(context_->QueryInterface(
                    IID_ITfInsertAtSelection, reinterpret_cast<void **>(insert_at_sel.put()))) &&
                insert_at_sel) {
                insert_at_sel->InsertTextAtSelection(
                    ec, TF_IAS_QUERYONLY, nullptr, 0, start_range.put());
            }
            if (!start_range) {
                TF_SELECTION sel{};
                ULONG fetched = 0;
                if (SUCCEEDED(context_->GetSelection(ec, TF_DEFAULT_SELECTION, 1, &sel, &fetched)) &&
                    fetched > 0 && sel.range) {
                    start_range.reset(sel.range);
                }
            }

            if (start_range) {
                ComPtr<ITfContextComposition> ctx_comp;
                if (SUCCEEDED(context_->QueryInterface(
                        IID_ITfContextComposition, reinterpret_cast<void **>(ctx_comp.put()))) &&
                    ctx_comp) {
                    ComPtr<ITfComposition> new_comp;
                    if (SUCCEEDED(ctx_comp->StartComposition(
                            ec, start_range.get(), service_->composition_sink(), new_comp.put())) &&
                        new_comp) {
                        service_->set_composition(new_comp.get());
                        comp = service_->composition();
                    }
                }
            }
        }

        if (comp != nullptr) {
            ComPtr<ITfRange> comp_range;
            if (SUCCEEDED(comp->GetRange(comp_range.put())) && comp_range) {
                comp_range->SetText(ec, 0, wpreedit.c_str(), static_cast<LONG>(wpreedit.size()));
                apply_display_attribute(ec, context_, comp_range.get(), service_->display_attr_atom());
                collapse_selection_to_end(ec, context_, comp_range.get());
            }
        }
        return S_OK;
    }

    // 3. Both commit and preedit are empty: cancel/clear active composition if requested.
    if (wcommit.empty() && wpreedit.empty() && clear_if_empty_ && comp != nullptr) {
        ComPtr<ITfRange> comp_range;
        if (SUCCEEDED(comp->GetRange(comp_range.put())) && comp_range) {
            clear_display_attribute(ec, context_, comp_range.get());
            comp_range->SetText(ec, 0, L"", 0);
            collapse_selection_to_end(ec, context_, comp_range.get());
        }
        comp->EndComposition(ec);
        service_->set_composition(nullptr);
    }

    return S_OK;
}

} // namespace nexime::tsf
