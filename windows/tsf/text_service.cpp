#include "tsf/text_service.hpp"

#include <oleauto.h>
#include <olectl.h>

#include <algorithm>
#include <cstdio>
#include <cstring>
#include <filesystem>
#include <utility>

#include "common/nexime_guids.h"
#include "common/utf8_win.hpp"
#include "tsf/edit_session.hpp"

#ifndef TF_INVALID_GUIDATOM
#define TF_INVALID_GUIDATOM ((TfGuidAtom)0)
#endif

namespace nexime::tsf {

namespace {

constexpr DWORD kLangBarSinkCookie = 0x4E584C42u; // 'NXLB'

enum LangBarMenuId : UINT {
    kMenuToggleMode = 1001,
    kMenuSchemaMicrosoft = 1101,
    kMenuSchemaXiaohe = 1102,
    kMenuSchemaMoqi = 1103,
    kMenuSchemaZiranma = 1104,
    kMenuSchemaSogou = 1105,
    kMenuSchemaQuanpin = 1106,
};

// -----------------------------------------------------------------------------
// Display Attribute Info & Enumerator (dotted underline for inline composition)
// -----------------------------------------------------------------------------

class NeximeDisplayAttributeInfo final : public ITfDisplayAttributeInfo {
public:
    NeximeDisplayAttributeInfo() {
        dll_add_ref();
        reset_default();
    }

    ~NeximeDisplayAttributeInfo() {
        dll_release();
    }

    STDMETHODIMP QueryInterface(REFIID riid, void **ppvObj) override {
        if (!ppvObj) return E_INVALIDARG;
        *ppvObj = nullptr;
        if (IsEqualIID(riid, IID_IUnknown) || IsEqualIID(riid, IID_ITfDisplayAttributeInfo)) {
            *ppvObj = static_cast<ITfDisplayAttributeInfo *>(this);
            AddRef();
            return S_OK;
        }
        return E_NOINTERFACE;
    }

    STDMETHODIMP_(ULONG) AddRef() override {
        return static_cast<ULONG>(ref_count_.fetch_add(1) + 1);
    }

    STDMETHODIMP_(ULONG) Release() override {
        LONG rc = ref_count_.fetch_sub(1) - 1;
        if (rc == 0) {
            delete this;
        }
        return static_cast<ULONG>(rc);
    }

    STDMETHODIMP GetGUID(GUID *pguid) override {
        if (!pguid) return E_INVALIDARG;
        *pguid = win::GUID_NeximeDisplayAttributeInput;
        return S_OK;
    }

    STDMETHODIMP GetDescription(BSTR *pbstrDesc) override {
        if (!pbstrDesc) return E_INVALIDARG;
        *pbstrDesc = SysAllocString(L"Nexime Input Composition");
        return *pbstrDesc ? S_OK : E_OUTOFMEMORY;
    }

    STDMETHODIMP GetAttributeInfo(TF_DISPLAYATTRIBUTE *pda) override {
        if (!pda) return E_INVALIDARG;
        *pda = attr_;
        return S_OK;
    }

    STDMETHODIMP SetAttributeInfo(const TF_DISPLAYATTRIBUTE *pda) override {
        if (!pda) return E_INVALIDARG;
        attr_ = *pda;
        return S_OK;
    }

    STDMETHODIMP Reset() override {
        reset_default();
        return S_OK;
    }

private:
    void reset_default() {
        attr_.crText.type = TF_CT_NONE;
        attr_.crText.cr = 0;
        attr_.crBk.type = TF_CT_NONE;
        attr_.crBk.cr = 0;
        attr_.lsStyle = TF_LS_DOT;
        attr_.fBoldLine = FALSE;
        attr_.crLine.type = TF_CT_NONE;
        attr_.crLine.cr = 0;
        attr_.bAttr = TF_ATTR_INPUT;
    }

    std::atomic<LONG> ref_count_{1};
    TF_DISPLAYATTRIBUTE attr_{};
};

class NeximeEnumDisplayAttributeInfo final : public IEnumTfDisplayAttributeInfo {
public:
    explicit NeximeEnumDisplayAttributeInfo(ULONG index = 0) : index_(index) {
        dll_add_ref();
    }

    ~NeximeEnumDisplayAttributeInfo() {
        dll_release();
    }

    STDMETHODIMP QueryInterface(REFIID riid, void **ppvObj) override {
        if (!ppvObj) return E_INVALIDARG;
        *ppvObj = nullptr;
        if (IsEqualIID(riid, IID_IUnknown) || IsEqualIID(riid, IID_IEnumTfDisplayAttributeInfo)) {
            *ppvObj = static_cast<IEnumTfDisplayAttributeInfo *>(this);
            AddRef();
            return S_OK;
        }
        return E_NOINTERFACE;
    }

    STDMETHODIMP_(ULONG) AddRef() override {
        return static_cast<ULONG>(ref_count_.fetch_add(1) + 1);
    }

    STDMETHODIMP_(ULONG) Release() override {
        LONG rc = ref_count_.fetch_sub(1) - 1;
        if (rc == 0) {
            delete this;
        }
        return static_cast<ULONG>(rc);
    }

    STDMETHODIMP Clone(IEnumTfDisplayAttributeInfo **ppEnum) override {
        if (!ppEnum) return E_INVALIDARG;
        *ppEnum = new NeximeEnumDisplayAttributeInfo(index_);
        return S_OK;
    }

    STDMETHODIMP Next(ULONG ulCount, ITfDisplayAttributeInfo **rgInfo, ULONG *pcFetched) override {
        if (!rgInfo) return E_INVALIDARG;
        if (ulCount > 1 && !pcFetched) return E_INVALIDARG;

        ULONG fetched = 0;
        if (ulCount > 0 && index_ == 0) {
            rgInfo[0] = new NeximeDisplayAttributeInfo();
            index_ = 1;
            fetched = 1;
        }
        if (pcFetched) {
            *pcFetched = fetched;
        }
        return (fetched == ulCount) ? S_OK : S_FALSE;
    }

    STDMETHODIMP Reset() override {
        index_ = 0;
        return S_OK;
    }

    STDMETHODIMP Skip(ULONG ulCount) override {
        if (ulCount == 0) return S_OK;
        if (index_ == 0 && ulCount == 1) {
            index_ = 1;
            return S_OK;
        }
        index_ = 1;
        return S_FALSE;
    }

private:
    std::atomic<LONG> ref_count_{1};
    ULONG index_ = 0;
};

void add_menu_item_text(ITfMenu *menu, UINT id, const wchar_t *text, DWORD flags = 0) {
    if (!menu || !text) return;
    menu->AddMenuItem(id, flags, nullptr, nullptr, text, static_cast<ULONG>(wcslen(text)), nullptr);
}

} // namespace

// -----------------------------------------------------------------------------
// NeximeLangBarButton
// -----------------------------------------------------------------------------

NeximeLangBarButton::NeximeLangBarButton(
    NeximeTextService *service, const GUID &item_guid, DWORD style)
    : service_(service) {
    dll_add_ref();
    info_.clsidService = win::CLSID_NeximeTextService;
    info_.guidItem = item_guid;
    info_.dwStyle = style;
    info_.ulSort = 0;
    wcsncpy(info_.szDescription, L"Nexime Input Mode", TF_LBI_DESC_MAXLEN - 1);
    info_.szDescription[TF_LBI_DESC_MAXLEN - 1] = L'\0';
}

NeximeLangBarButton::~NeximeLangBarButton() {
    if (sink_) {
        sink_->Release();
        sink_ = nullptr;
    }
    dll_release();
}

void NeximeLangBarButton::detach_service() {
    service_ = nullptr;
}

void NeximeLangBarButton::set_sub_mode(const std::string &sub_mode) {
    const bool en = (sub_mode == "En" || sub_mode == "EN" || sub_mode == "en");
    if (en == is_english_) return;
    is_english_ = en;
    notify_sink(TF_LBI_ICON | TF_LBI_TEXT | TF_LBI_TOOLTIP);
}

void NeximeLangBarButton::notify_sink(DWORD flags) {
    if (sink_) {
        sink_->OnUpdate(flags);
    }
}

STDMETHODIMP NeximeLangBarButton::QueryInterface(REFIID riid, void **ppvObj) {
    if (!ppvObj) return E_INVALIDARG;
    *ppvObj = nullptr;
    if (IsEqualIID(riid, IID_IUnknown) ||
        IsEqualIID(riid, IID_ITfLangBarItem) ||
        IsEqualIID(riid, IID_ITfLangBarItemButton)) {
        *ppvObj = static_cast<ITfLangBarItemButton *>(this);
        AddRef();
        return S_OK;
    }
    if (IsEqualIID(riid, IID_ITfSource)) {
        *ppvObj = static_cast<ITfSource *>(this);
        AddRef();
        return S_OK;
    }
    return E_NOINTERFACE;
}

STDMETHODIMP_(ULONG) NeximeLangBarButton::AddRef() {
    return static_cast<ULONG>(ref_count_.fetch_add(1) + 1);
}

STDMETHODIMP_(ULONG) NeximeLangBarButton::Release() {
    LONG rc = ref_count_.fetch_sub(1) - 1;
    if (rc == 0) {
        delete this;
    }
    return static_cast<ULONG>(rc);
}

STDMETHODIMP NeximeLangBarButton::GetInfo(TF_LANGBARITEMINFO *pInfo) {
    if (!pInfo) return E_INVALIDARG;
    *pInfo = info_;
    return S_OK;
}

STDMETHODIMP NeximeLangBarButton::GetStatus(DWORD *pdwStatus) {
    if (!pdwStatus) return E_INVALIDARG;
    *pdwStatus = hidden_ ? TF_LBI_STATUS_HIDDEN : 0;
    return S_OK;
}

STDMETHODIMP NeximeLangBarButton::Show(BOOL fShow) {
    hidden_ = !fShow;
    notify_sink(TF_LBI_STATUS);
    return S_OK;
}

STDMETHODIMP NeximeLangBarButton::GetTooltipString(BSTR *pbstrToolTip) {
    if (!pbstrToolTip) return E_INVALIDARG;
    const wchar_t *tip = is_english_
        ? L"Nexime (English) - Click to switch"
        : L"\u5343\u97F5\u8F93\u5165\u6CD5 (\u4E2D\u6587) - \u70B9\u51FB\u5207\u6362";
    *pbstrToolTip = SysAllocString(tip);
    return *pbstrToolTip ? S_OK : E_OUTOFMEMORY;
}

STDMETHODIMP NeximeLangBarButton::OnClick(TfLBIClick click, POINT /*pt*/, const RECT * /*prcArea*/) {
    if (click == TF_LBI_CLK_LEFT && service_) {
        service_->on_langbar_toggle_mode();
    }
    return S_OK;
}

STDMETHODIMP NeximeLangBarButton::InitMenu(ITfMenu *pMenu) {
    if (!pMenu) return E_INVALIDARG;
    add_menu_item_text(
        pMenu,
        kMenuToggleMode,
        is_english_ ? L"\u5207\u6362\u5230\u4E2D\u6587 (\u4E2D)" : L"\u5207\u6362\u5230\u82F1\u6587 (En)");
    pMenu->AddMenuItem(0, TF_LBMENUF_SEPARATOR, nullptr, nullptr, nullptr, 0, nullptr);
    add_menu_item_text(pMenu, kMenuSchemaMicrosoft, L"\u5FAE\u8F6F\u53CC\u62FC");
    add_menu_item_text(pMenu, kMenuSchemaXiaohe, L"\u5C0F\u9E64\u53CC\u62FC");
    add_menu_item_text(pMenu, kMenuSchemaMoqi, L"\u58A8\u5947\u53CC\u62FC");
    add_menu_item_text(pMenu, kMenuSchemaZiranma, L"\u81EA\u7136\u7801\u53CC\u62FC");
    add_menu_item_text(pMenu, kMenuSchemaSogou, L"\u641C\u72D7\u53CC\u62FC");
    add_menu_item_text(pMenu, kMenuSchemaQuanpin, L"\u5168\u62FC");
    return S_OK;
}

STDMETHODIMP NeximeLangBarButton::OnMenuSelect(UINT wID) {
    if (!service_) return S_OK;
    switch (wID) {
    case kMenuToggleMode:
        service_->on_langbar_toggle_mode();
        break;
    case kMenuSchemaMicrosoft:
        service_->on_langbar_select_schema("microsoft");
        break;
    case kMenuSchemaXiaohe:
        service_->on_langbar_select_schema("xiaohe");
        break;
    case kMenuSchemaMoqi:
        service_->on_langbar_select_schema("moqi");
        break;
    case kMenuSchemaZiranma:
        service_->on_langbar_select_schema("ziranma");
        break;
    case kMenuSchemaSogou:
        service_->on_langbar_select_schema("sogou");
        break;
    case kMenuSchemaQuanpin:
        service_->on_langbar_select_schema("quanpin");
        break;
    default:
        break;
    }
    return S_OK;
}

HICON NeximeLangBarButton::render_mode_icon(bool is_english) const {
    const int size = 24;

    // Detect Windows 10/11 Taskbar theme so glyph has high contrast on both light & dark taskbars.
    bool light_taskbar = true;
    {
        HKEY key = nullptr;
        DWORD val = 1;
        DWORD cb = sizeof(val);
        if (RegOpenKeyExW(
                HKEY_CURRENT_USER,
                L"Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
                0,
                KEY_READ,
                &key) == ERROR_SUCCESS && key) {
            DWORD type = 0;
            if (RegQueryValueExW(
                    key, L"SystemUsesLightTheme", nullptr, &type,
                    reinterpret_cast<LPBYTE>(&val), &cb) == ERROR_SUCCESS &&
                type == REG_DWORD) {
                light_taskbar = (val != 0);
            }
            RegCloseKey(key);
        }
    }
    const uint32_t fg_r = light_taskbar ? 0x1Au : 0xFFu;
    const uint32_t fg_g = light_taskbar ? 0x1Du : 0xFFu;
    const uint32_t fg_b = light_taskbar ? 0x24u : 0xFFu;

    BITMAPV5HEADER bi{};
    bi.bV5Size = sizeof(BITMAPV5HEADER);
    bi.bV5Width = size;
    bi.bV5Height = -size; // top-down
    bi.bV5Planes = 1;
    bi.bV5BitCount = 32;
    bi.bV5Compression = BI_BITFIELDS;
    bi.bV5RedMask   = 0x00FF0000u;
    bi.bV5GreenMask = 0x0000FF00u;
    bi.bV5BlueMask  = 0x000000FFu;
    bi.bV5AlphaMask = 0xFF000000u;

    void *bits = nullptr;
    HDC screen_dc = GetDC(nullptr);
    HDC mem_dc = CreateCompatibleDC(screen_dc);
    HBITMAP color_bmp = CreateDIBSection(
        screen_dc, reinterpret_cast<BITMAPINFO *>(&bi), DIB_RGB_COLORS, &bits, nullptr, 0);
    HBITMAP mask_bmp = CreateBitmap(size, size, 1, 1, nullptr);

    HICON icon = nullptr;
    if (mem_dc && color_bmp && mask_bmp && bits) {
        std::memset(bits, 0, static_cast<size_t>(size) * static_cast<size_t>(size) * 4);

        HGDIOBJ old_bmp = SelectObject(mem_dc, color_bmp);
        HFONT font = CreateFontW(
            is_english ? -15 : -17,
            0, 0, 0,
            FW_SEMIBOLD,
            FALSE, FALSE, FALSE,
            DEFAULT_CHARSET,
            OUT_DEFAULT_PRECIS,
            CLIP_DEFAULT_PRECIS,
            ANTIALIASED_QUALITY,
            DEFAULT_PITCH | FF_SWISS,
            is_english ? L"Segoe UI" : L"Microsoft YaHei UI");
        HGDIOBJ old_font = font ? SelectObject(mem_dc, font) : nullptr;

        SetBkMode(mem_dc, TRANSPARENT);
        SetTextColor(mem_dc, RGB(255, 255, 255));

        RECT rc{0, 0, size, size};
        const wchar_t *glyph = is_english ? L"En" : L"\u4E2D";
        DrawTextW(mem_dc, glyph, -1, &rc, DT_CENTER | DT_VCENTER | DT_SINGLELINE | DT_NOPREFIX);

        // Convert GDI text luminance into clean premultiplied alpha with theme-aware foreground color.
        uint32_t *px = static_cast<uint32_t *>(bits);
        for (int i = 0; i < size * size; ++i) {
            uint32_t r = (px[i] >> 16) & 0xFFu;
            uint32_t g = (px[i] >> 8) & 0xFFu;
            uint32_t b = px[i] & 0xFFu;
            uint32_t a = std::max(r, std::max(g, b));
            if (a > 0) {
                uint32_t pr = (fg_r * a + 127u) / 255u;
                uint32_t pg = (fg_g * a + 127u) / 255u;
                uint32_t pb = (fg_b * a + 127u) / 255u;
                px[i] = (a << 24) | (pr << 16) | (pg << 8) | pb;
            } else {
                px[i] = 0;
            }
        }

        if (old_font) SelectObject(mem_dc, old_font);
        if (font) DeleteObject(font);
        SelectObject(mem_dc, old_bmp);

        ICONINFO ii{};
        ii.fIcon = TRUE;
        ii.hbmMask = mask_bmp;
        ii.hbmColor = color_bmp;
        icon = CreateIconIndirect(&ii);
    }

    if (color_bmp) DeleteObject(color_bmp);
    if (mask_bmp) DeleteObject(mask_bmp);
    if (mem_dc) DeleteDC(mem_dc);
    if (screen_dc) ReleaseDC(nullptr, screen_dc);
    return icon;
}

STDMETHODIMP NeximeLangBarButton::GetIcon(HICON *phIcon) {
    if (!phIcon) return E_INVALIDARG;
    *phIcon = render_mode_icon(is_english_);
    return *phIcon ? S_OK : E_FAIL;
}

STDMETHODIMP NeximeLangBarButton::GetText(BSTR *pbstrText) {
    if (!pbstrText) return E_INVALIDARG;
    *pbstrText = SysAllocString(is_english_ ? L"En" : L"\u4E2D");
    return *pbstrText ? S_OK : E_OUTOFMEMORY;
}

STDMETHODIMP NeximeLangBarButton::AdviseSink(REFIID riid, IUnknown *punk, DWORD *pdwCookie) {
    if (!punk || !pdwCookie) return E_INVALIDARG;
    *pdwCookie = TF_INVALID_COOKIE;
    if (!IsEqualIID(riid, IID_ITfLangBarItemSink)) {
        return CONNECT_E_CANNOTCONNECT;
    }
    if (sink_) {
        return CONNECT_E_ADVISELIMIT;
    }
    if (FAILED(punk->QueryInterface(IID_ITfLangBarItemSink, reinterpret_cast<void **>(&sink_)))) {
        sink_ = nullptr;
        return E_NOINTERFACE;
    }
    sink_cookie_ = kLangBarSinkCookie;
    *pdwCookie = sink_cookie_;
    return S_OK;
}

STDMETHODIMP NeximeLangBarButton::UnadviseSink(DWORD dwCookie) {
    if (dwCookie != sink_cookie_ || !sink_) {
        return CONNECT_E_NOCONNECTION;
    }
    sink_->Release();
    sink_ = nullptr;
    sink_cookie_ = TF_INVALID_COOKIE;
    return S_OK;
}

// -----------------------------------------------------------------------------
// NeximeTextService
// -----------------------------------------------------------------------------

NeximeTextService::NeximeTextService() {
    dll_add_ref();
    ic_id_ = make_instance_ic_id(this);
    program_name_ = detect_program_name();
}

NeximeTextService::~NeximeTextService() {
    Deactivate();
    dll_release();
}

std::string NeximeTextService::make_instance_ic_id(const void *self_ptr) {
    char buf[64]{};
    std::snprintf(
        buf,
        sizeof(buf),
        "%08lx%08lx%016llx",
        static_cast<unsigned long>(GetCurrentProcessId()),
        static_cast<unsigned long>(GetCurrentThreadId()),
        static_cast<unsigned long long>(reinterpret_cast<uintptr_t>(self_ptr)));
    return std::string(buf);
}

std::string NeximeTextService::detect_program_name() {
    wchar_t path_buf[MAX_PATH * 4]{};
    DWORD n = GetModuleFileNameW(nullptr, path_buf, static_cast<DWORD>(std::size(path_buf)));
    if (n == 0 || n >= std::size(path_buf)) {
        return "unknown.exe";
    }
    std::filesystem::path p(std::wstring_view(path_buf, n));
    return util::wide_to_utf8(p.filename().wstring());
}

STDMETHODIMP NeximeTextService::QueryInterface(REFIID riid, void **ppvObj) {
    if (!ppvObj) return E_INVALIDARG;
    *ppvObj = nullptr;

    if (IsEqualIID(riid, IID_IUnknown) ||
        IsEqualIID(riid, IID_ITfTextInputProcessor) ||
        IsEqualIID(riid, IID_ITfTextInputProcessorEx)) {
        *ppvObj = static_cast<ITfTextInputProcessorEx *>(this);
    } else if (IsEqualIID(riid, IID_ITfThreadMgrEventSink)) {
        *ppvObj = static_cast<ITfThreadMgrEventSink *>(this);
    } else if (IsEqualIID(riid, IID_ITfKeyEventSink)) {
        *ppvObj = static_cast<ITfKeyEventSink *>(this);
    } else if (IsEqualIID(riid, IID_ITfCompositionSink)) {
        *ppvObj = static_cast<ITfCompositionSink *>(this);
    } else if (IsEqualIID(riid, IID_ITfDisplayAttributeProvider)) {
        *ppvObj = static_cast<ITfDisplayAttributeProvider *>(this);
    } else {
        return E_NOINTERFACE;
    }

    AddRef();
    return S_OK;
}

STDMETHODIMP_(ULONG) NeximeTextService::AddRef() {
    return static_cast<ULONG>(ref_count_.fetch_add(1) + 1);
}

STDMETHODIMP_(ULONG) NeximeTextService::Release() {
    LONG rc = ref_count_.fetch_sub(1) - 1;
    if (rc == 0) {
        delete this;
    }
    return static_cast<ULONG>(rc);
}

// -----------------------------------------------------------------------------
// ITfTextInputProcessor / ITfTextInputProcessorEx
// -----------------------------------------------------------------------------

STDMETHODIMP NeximeTextService::Activate(ITfThreadMgr *ptim, TfClientId tid) {
    return ActivateEx(ptim, tid, 0);
}

STDMETHODIMP NeximeTextService::ActivateEx(ITfThreadMgr *ptim, TfClientId tid, DWORD dwFlags) {
    if (!ptim) return E_INVALIDARG;

    if (thread_mgr_) {
        Deactivate();
    }

    thread_mgr_ = ptim;
    thread_mgr_->AddRef();
    client_id_ = tid;
    activate_flags_ = dwFlags;

    if (!init_thread_mgr_event_sink()) {
        Deactivate();
        return E_FAIL;
    }
    if (!init_key_event_sink()) {
        Deactivate();
        return E_FAIL;
    }

    init_display_attribute_atom();
    init_lang_bar_item();

    if (create_message_window()) {
        ipc_.start_event_listener(msg_hwnd_, ic_id_);
    }

    // Track initial focused context if one is already active.
    ITfDocumentMgr *doc_mgr = nullptr;
    if (SUCCEEDED(thread_mgr_->GetFocus(&doc_mgr)) && doc_mgr) {
        ITfContext *top_ctx = nullptr;
        if (SUCCEEDED(doc_mgr->GetTop(&top_ctx)) && top_ctx) {
            set_active_context(top_ctx);
            top_ctx->Release();
        }
        doc_mgr->Release();
    }

    return S_OK;
}

STDMETHODIMP NeximeTextService::Deactivate() {
    clear_pending_caches();
    shift_pending_local_ = false;

    ipc_.stop_event_listener();

    if (composing_ || composition_ != nullptr || has_async_candidates_) {
        std::string commit_text;
        ipc_.send_reset(ic_id_, "switch_im", &commit_text);
        if (active_context_) {
            HRESULT hr_ses = S_OK;
            auto *session = new CompositionUpdateSession(
                this, active_context_, commit_text, "", true);
            active_context_->RequestEditSession(
                client_id_, session, TF_ES_ASYNCDONTCARE | TF_ES_READWRITE, &hr_ses);
            session->Release();
        }
        composing_ = false;
        current_preedit_.clear();
    }
    ipc_.disconnect_cmd();

    destroy_message_window();
    uninit_lang_bar_item();
    uninit_key_event_sink();
    uninit_thread_mgr_event_sink();

    set_composition(nullptr);
    set_active_context(nullptr);

    if (thread_mgr_) {
        thread_mgr_->Release();
        thread_mgr_ = nullptr;
    }
    client_id_ = TF_CLIENTID_NULL;
    activate_flags_ = 0;
    display_attr_atom_ = TF_INVALID_GUIDATOM;

    return S_OK;
}

// -----------------------------------------------------------------------------
// Sink / LangBar / Hidden Message Window Initialization
// -----------------------------------------------------------------------------

bool NeximeTextService::init_thread_mgr_event_sink() {
    if (!thread_mgr_) return false;
    ITfSource *source = nullptr;
    if (FAILED(thread_mgr_->QueryInterface(IID_ITfSource, reinterpret_cast<void **>(&source))) || !source) {
        return false;
    }
    HRESULT hr = source->AdviseSink(
        IID_ITfThreadMgrEventSink,
        static_cast<ITfThreadMgrEventSink *>(this),
        &thread_mgr_event_sink_cookie_);
    source->Release();
    return SUCCEEDED(hr);
}

void NeximeTextService::uninit_thread_mgr_event_sink() {
    if (!thread_mgr_ || thread_mgr_event_sink_cookie_ == TF_INVALID_COOKIE) {
        thread_mgr_event_sink_cookie_ = TF_INVALID_COOKIE;
        return;
    }
    ITfSource *source = nullptr;
    if (SUCCEEDED(thread_mgr_->QueryInterface(IID_ITfSource, reinterpret_cast<void **>(&source))) && source) {
        source->UnadviseSink(thread_mgr_event_sink_cookie_);
        source->Release();
    }
    thread_mgr_event_sink_cookie_ = TF_INVALID_COOKIE;
}

bool NeximeTextService::init_key_event_sink() {
    if (!thread_mgr_) return false;
    ITfKeystrokeMgr *keystroke_mgr = nullptr;
    if (FAILED(thread_mgr_->QueryInterface(
            IID_ITfKeystrokeMgr, reinterpret_cast<void **>(&keystroke_mgr))) ||
        !keystroke_mgr) {
        return false;
    }
    HRESULT hr = keystroke_mgr->AdviseKeyEventSink(
        client_id_, static_cast<ITfKeyEventSink *>(this), TRUE);
    keystroke_mgr->Release();
    if (SUCCEEDED(hr)) {
        key_event_sink_advised_ = true;
        return true;
    }
    return false;
}

void NeximeTextService::uninit_key_event_sink() {
    if (!thread_mgr_ || !key_event_sink_advised_) {
        key_event_sink_advised_ = false;
        return;
    }
    ITfKeystrokeMgr *keystroke_mgr = nullptr;
    if (SUCCEEDED(thread_mgr_->QueryInterface(
            IID_ITfKeystrokeMgr, reinterpret_cast<void **>(&keystroke_mgr))) &&
        keystroke_mgr) {
        keystroke_mgr->UnadviseKeyEventSink(client_id_);
        keystroke_mgr->Release();
    }
    key_event_sink_advised_ = false;
}

bool NeximeTextService::init_display_attribute_atom() {
    display_attr_atom_ = TF_INVALID_GUIDATOM;
    ITfCategoryMgr *cat_mgr = nullptr;
    HRESULT hr = CoCreateInstance(
        CLSID_TF_CategoryMgr,
        nullptr,
        CLSCTX_INPROC_SERVER,
        IID_ITfCategoryMgr,
        reinterpret_cast<void **>(&cat_mgr));
    if (FAILED(hr) || !cat_mgr) {
        return false;
    }
    hr = cat_mgr->RegisterGUID(win::GUID_NeximeDisplayAttributeInput, &display_attr_atom_);
    cat_mgr->Release();
    return SUCCEEDED(hr);
}

bool NeximeTextService::init_lang_bar_item() {
    if (!thread_mgr_) return false;
    ITfLangBarItemMgr *lbi_mgr = nullptr;
    if (FAILED(thread_mgr_->QueryInterface(
            IID_ITfLangBarItemMgr, reinterpret_cast<void **>(&lbi_mgr))) ||
        !lbi_mgr) {
        return false;
    }

    // Prefer GUID_LBI_INPUTMODE so Windows 10/11 taskbar renders the 中/En toggle natively.
    const DWORD tray_style =
        TF_LBI_STYLE_SHOWNINTRAY | TF_LBI_STYLE_BTN_BUTTON | TF_LBI_STYLE_TEXTCOLORICON;
    langbar_tray_btn_ = new NeximeLangBarButton(this, tsf_guid::LBI_INPUTMODE, tray_style);
    langbar_tray_btn_->set_sub_mode(sub_mode_);

    HRESULT hr = lbi_mgr->AddItem(static_cast<ITfLangBarItem *>(langbar_tray_btn_));
    if (FAILED(hr)) {
        langbar_tray_btn_->detach_service();
        langbar_tray_btn_->Release();
        langbar_tray_btn_ = new NeximeLangBarButton(
            this, win::GUID_NeximeLangBarItem, TF_LBI_STYLE_BTN_BUTTON | TF_LBI_STYLE_SHOWNINTRAY);
        langbar_tray_btn_->set_sub_mode(sub_mode_);
        hr = lbi_mgr->AddItem(static_cast<ITfLangBarItem *>(langbar_tray_btn_));
        if (FAILED(hr)) {
            langbar_tray_btn_->detach_service();
            langbar_tray_btn_->Release();
            langbar_tray_btn_ = nullptr;
        }
    }

    lbi_mgr->Release();
    return langbar_tray_btn_ != nullptr;
}

void NeximeTextService::uninit_lang_bar_item() {
    if (!langbar_tray_btn_) return;

    if (thread_mgr_) {
        ITfLangBarItemMgr *lbi_mgr = nullptr;
        if (SUCCEEDED(thread_mgr_->QueryInterface(
                IID_ITfLangBarItemMgr, reinterpret_cast<void **>(&lbi_mgr))) &&
            lbi_mgr) {
            lbi_mgr->RemoveItem(static_cast<ITfLangBarItem *>(langbar_tray_btn_));
            lbi_mgr->Release();
        }
    }

    langbar_tray_btn_->detach_service();
    langbar_tray_btn_->Release();
    langbar_tray_btn_ = nullptr;
}

// -----------------------------------------------------------------------------
// ITfDisplayAttributeProvider
// -----------------------------------------------------------------------------

STDMETHODIMP NeximeTextService::EnumDisplayAttributeInfo(IEnumTfDisplayAttributeInfo **ppEnum) {
    if (!ppEnum) return E_INVALIDARG;
    *ppEnum = new NeximeEnumDisplayAttributeInfo();
    return S_OK;
}

STDMETHODIMP NeximeTextService::GetDisplayAttributeInfo(
    REFGUID guid, ITfDisplayAttributeInfo **ppInfo) {
    if (!ppInfo) return E_INVALIDARG;
    *ppInfo = nullptr;
    if (!IsEqualGUID(guid, win::GUID_NeximeDisplayAttributeInput)) {
        return E_INVALIDARG;
    }
    *ppInfo = new NeximeDisplayAttributeInfo();
    return S_OK;
}

} // namespace nexime::tsf
