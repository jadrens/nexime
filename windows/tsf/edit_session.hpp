#pragma once

#include <atomic>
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

namespace nexime::tsf {

class NeximeTextService;

// DLL-wide COM reference counter helpers (implemented in dllmain.cpp).
void dll_add_ref();
void dll_release();

// Read-only edit session: queries up to 96 chars preceding caret and caret screen rect.
class QueryContextSession final : public ITfEditSession {
public:
    QueryContextSession(
        ITfContext *context,
        std::string *out_ctx_utf8,
        proto::CursorRect *out_cursor,
        bool *out_private = nullptr);
    ~QueryContextSession();

    QueryContextSession(const QueryContextSession &) = delete;
    QueryContextSession &operator=(const QueryContextSession &) = delete;

    // IUnknown
    STDMETHODIMP QueryInterface(REFIID riid, void **ppvObj) override;
    STDMETHODIMP_(ULONG) AddRef() override;
    STDMETHODIMP_(ULONG) Release() override;

    // ITfEditSession
    STDMETHODIMP DoEditSession(TfEditCookie ec) override;

private:
    std::atomic<LONG> ref_count_{1};
    ITfContext *context_ = nullptr;
    std::string *out_ctx_utf8_ = nullptr;
    proto::CursorRect *out_cursor_ = nullptr;
    bool *out_private_ = nullptr;
};

// Read-write edit session: commits text, starts/updates/clears inline composition + underline.
class CompositionUpdateSession final : public ITfEditSession {
public:
    CompositionUpdateSession(
        NeximeTextService *service,
        ITfContext *context,
        std::string commit_text,
        std::string preedit_text,
        bool clear_if_empty = true);
    ~CompositionUpdateSession();

    CompositionUpdateSession(const CompositionUpdateSession &) = delete;
    CompositionUpdateSession &operator=(const CompositionUpdateSession &) = delete;

    // IUnknown
    STDMETHODIMP QueryInterface(REFIID riid, void **ppvObj) override;
    STDMETHODIMP_(ULONG) AddRef() override;
    STDMETHODIMP_(ULONG) Release() override;

    // ITfEditSession
    STDMETHODIMP DoEditSession(TfEditCookie ec) override;

private:
    static void apply_display_attribute(TfEditCookie ec, ITfContext *ctx, ITfRange *range, TfGuidAtom atom);
    static void clear_display_attribute(TfEditCookie ec, ITfContext *ctx, ITfRange *range);
    static void collapse_selection_to_end(TfEditCookie ec, ITfContext *ctx, ITfRange *range);

    std::atomic<LONG> ref_count_{1};
    NeximeTextService *service_ = nullptr;
    ITfContext *context_ = nullptr;
    std::string commit_text_;
    std::string preedit_text_;
    bool clear_if_empty_ = true;
};

} // namespace nexime::tsf
