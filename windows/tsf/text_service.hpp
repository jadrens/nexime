#pragma once

#include <atomic>
#include <cstdint>
#include <string>

#ifndef NOMINMAX
#define NOMINMAX
#endif
#include "common/tsf_compat.h"
#ifdef MOD_SHIFT
#undef MOD_SHIFT
#endif
#ifdef MOD_ALT
#undef MOD_ALT
#endif
#include "common/protocol.hpp"
#include "tsf/ipc_client.hpp"

#ifndef TF_CLIENTID_NULL
#define TF_CLIENTID_NULL ((TfClientId)0)
#endif
#ifndef TF_INVALID_GUIDATOM
#define TF_INVALID_GUIDATOM ((TfGuidAtom)0)
#endif

namespace nexime::tsf {

class NeximeTextService;

// Language Bar / Windows 10-11 Taskbar Tray button showing "中" / "En" mode.
class NeximeLangBarButton final : public ITfLangBarItemButton, public ITfSource {
public:
    NeximeLangBarButton(NeximeTextService *service, const GUID &item_guid, DWORD style);
    ~NeximeLangBarButton();

    NeximeLangBarButton(const NeximeLangBarButton &) = delete;
    NeximeLangBarButton &operator=(const NeximeLangBarButton &) = delete;

    void detach_service();
    void set_sub_mode(const std::string &sub_mode);

    // IUnknown
    STDMETHODIMP QueryInterface(REFIID riid, void **ppvObj) override;
    STDMETHODIMP_(ULONG) AddRef() override;
    STDMETHODIMP_(ULONG) Release() override;

    // ITfLangBarItem
    STDMETHODIMP GetInfo(TF_LANGBARITEMINFO *pInfo) override;
    STDMETHODIMP GetStatus(DWORD *pdwStatus) override;
    STDMETHODIMP Show(BOOL fShow) override;
    STDMETHODIMP GetTooltipString(BSTR *pbstrToolTip) override;

    // ITfLangBarItemButton
    STDMETHODIMP OnClick(TfLBIClick click, POINT pt, const RECT *prcArea) override;
    STDMETHODIMP InitMenu(ITfMenu *pMenu) override;
    STDMETHODIMP OnMenuSelect(UINT wID) override;
    STDMETHODIMP GetIcon(HICON *phIcon) override;
    STDMETHODIMP GetText(BSTR *pbstrText) override;

    // ITfSource
    STDMETHODIMP AdviseSink(REFIID riid, IUnknown *punk, DWORD *pdwCookie) override;
    STDMETHODIMP UnadviseSink(DWORD dwCookie) override;

private:
    HICON render_mode_icon(bool is_english) const;
    void notify_sink(DWORD flags);

    std::atomic<LONG> ref_count_{1};
    NeximeTextService *service_ = nullptr; // non-owning; cleared in detach_service()
    TF_LANGBARITEMINFO info_{};
    ITfLangBarItemSink *sink_ = nullptr;
    DWORD sink_cookie_ = TF_INVALID_COOKIE;
    bool is_english_ = false;
    bool hidden_ = false;
};

// Main COM Text Input Processor (TIP) for Nexime.
class NeximeTextService final
    : public ITfTextInputProcessorEx,
      public ITfThreadMgrEventSink,
      public ITfKeyEventSink,
      public ITfCompositionSink,
      public ITfDisplayAttributeProvider {
public:
    NeximeTextService();
    ~NeximeTextService();

    NeximeTextService(const NeximeTextService &) = delete;
    NeximeTextService &operator=(const NeximeTextService &) = delete;

    // IUnknown
    STDMETHODIMP QueryInterface(REFIID riid, void **ppvObj) override;
    STDMETHODIMP_(ULONG) AddRef() override;
    STDMETHODIMP_(ULONG) Release() override;

    // ITfTextInputProcessor
    STDMETHODIMP Activate(ITfThreadMgr *ptim, TfClientId tid) override;
    STDMETHODIMP Deactivate() override;

    // ITfTextInputProcessorEx
    STDMETHODIMP ActivateEx(ITfThreadMgr *ptim, TfClientId tid, DWORD dwFlags) override;

    // ITfThreadMgrEventSink
    STDMETHODIMP OnInitDocumentMgr(ITfDocumentMgr *pdim) override;
    STDMETHODIMP OnUninitDocumentMgr(ITfDocumentMgr *pdim) override;
    STDMETHODIMP OnSetFocus(ITfDocumentMgr *pdimFocus, ITfDocumentMgr *pdimPrevFocus) override;
    STDMETHODIMP OnPushContext(ITfContext *pic) override;
    STDMETHODIMP OnPopContext(ITfContext *pic) override;

    // ITfKeyEventSink
    STDMETHODIMP OnSetFocus(BOOL fForeground) override;
    STDMETHODIMP OnTestKeyDown(ITfContext *pic, WPARAM wParam, LPARAM lParam, BOOL *pfEaten) override;
    STDMETHODIMP OnKeyDown(ITfContext *pic, WPARAM wParam, LPARAM lParam, BOOL *pfEaten) override;
    STDMETHODIMP OnTestKeyUp(ITfContext *pic, WPARAM wParam, LPARAM lParam, BOOL *pfEaten) override;
    STDMETHODIMP OnKeyUp(ITfContext *pic, WPARAM wParam, LPARAM lParam, BOOL *pfEaten) override;
    STDMETHODIMP OnPreservedKey(ITfContext *pic, REFGUID rguid, BOOL *pfEaten) override;

    // ITfCompositionSink
    STDMETHODIMP OnCompositionTerminated(TfEditCookie ecWrite, ITfComposition *pComposition) override;

    // ITfDisplayAttributeProvider
    STDMETHODIMP EnumDisplayAttributeInfo(IEnumTfDisplayAttributeInfo **ppEnum) override;
    STDMETHODIMP GetDisplayAttributeInfo(REFGUID guid, ITfDisplayAttributeInfo **ppInfo) override;

    // Helpers used by edit sessions and language bar button
    ITfComposition *composition() const { return composition_; }
    void set_composition(ITfComposition *comp);
    TfGuidAtom display_attr_atom() const { return display_attr_atom_; }
    ITfCompositionSink *composition_sink() { return static_cast<ITfCompositionSink *>(this); }

    void on_langbar_toggle_mode();
    void on_langbar_select_schema(const std::string &schema_id);

private:
    bool init_thread_mgr_event_sink();
    void uninit_thread_mgr_event_sink();
    bool init_key_event_sink();
    void uninit_key_event_sink();
    bool init_display_attribute_atom();
    bool init_lang_bar_item();
    void uninit_lang_bar_item();
    bool create_message_window();
    void destroy_message_window();

    void set_active_context(ITfContext *ctx);
    void reset_focused_context();
    ITfContext *get_focused_context_addref();

    bool query_context(ITfContext *pic, std::string &out_ctx, proto::CursorRect &out_cursor, bool *out_private = nullptr);
    void apply_reply(ITfContext *pic, const proto::KeyReply &reply, bool async_session);
    void update_sub_mode(const std::string &sub_mode);
    void update_async_row(const proto::KeyReply &reply);
    void clear_pending_caches();

    bool should_bypass_shortcut(WPARAM vk, uint32_t states) const;
    bool will_eat_keydown(ITfContext *pic, WPARAM wParam, LPARAM lParam);
    bool evaluate_keydown(ITfContext *pic, WPARAM wParam, LPARAM lParam, proto::KeyReply &out_reply, bool &out_eaten);

    void handle_async_state_update(proto::KeyReply *update);
    void handle_external_commit(CommitNotification *notif);

    static LRESULT CALLBACK msg_wnd_proc(HWND hwnd, UINT msg, WPARAM wParam, LPARAM lParam);
    static std::string make_instance_ic_id(const void *self_ptr);
    static std::string detect_program_name();

    std::atomic<LONG> ref_count_{1};
    ITfThreadMgr *thread_mgr_ = nullptr;
    TfClientId client_id_ = TF_CLIENTID_NULL;
    DWORD activate_flags_ = 0;

    DWORD thread_mgr_event_sink_cookie_ = TF_INVALID_COOKIE;
    bool key_event_sink_advised_ = false;
    TfGuidAtom display_attr_atom_ = TF_INVALID_GUIDATOM;

    ITfContext *active_context_ = nullptr;
    ITfComposition *composition_ = nullptr;

    NeximeLangBarButton *langbar_tray_btn_ = nullptr;
    HWND msg_hwnd_ = nullptr;

    IpcClient ipc_;
    std::string ic_id_;
    std::string program_name_;

    uint64_t seq_ = 0;
    bool composing_ = false;
    bool has_async_candidates_ = false;
    int async_cursor_ = -1;
    std::string current_preedit_;
    std::string sub_mode_ = "\u4E2D"; // 中

    bool shift_pending_local_ = false;
    uint32_t pending_alt_tap_ = 0;
    uint64_t shift_press_ms_ = 0;
    bool last_idle_digit_ = false;
};

} // namespace nexime::tsf
