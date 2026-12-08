#pragma once

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#include <msctf.h>
#include <ctfutb.h>

// MinGW-w64 (14.0.0) omits several modern TSF interfaces & Windows 8/10/11 TIP capability GUIDs.
// Define them cleanly here using standard Windows SDK IIDs and vtable layouts.

#ifndef TF_LBI_STYLE_HIDDENSTATUSCONTROL
#define TF_LBI_STYLE_HIDDENSTATUSCONTROL 0x00000001
#define TF_LBI_STYLE_SHOWNINTRAY         0x00000002
#define TF_LBI_STYLE_HIDEONNOOTHERITEMS  0x00000004
#define TF_LBI_STYLE_SHOWNINTRAYONLY     0x00000008
#define TF_LBI_STYLE_HIDDENBYDEFAULT     0x00000010
#define TF_LBI_STYLE_TEXTCOLORICON       0x00000020
#define TF_LBI_STYLE_BTN_BUTTON          0x00010000
#define TF_LBI_STYLE_BTN_MENU            0x00020000
#define TF_LBI_STYLE_BTN_TOGGLE          0x00040000
#define TF_LBI_STATUS_HIDDEN             0x00000001
#define TF_LBI_STATUS_DISABLED           0x00000002
#define TF_LBI_STATUS_BTN_TOGGLED        0x00010000
#define TF_LBI_ICON                      0x00000001
#define TF_LBI_TEXT                      0x00000002
#define TF_LBI_TOOLTIP                   0x00000004
#define TF_LBI_BITMAP                    0x00000008
#define TF_LBI_BALLOON                   0x00000010
#define TF_LBI_STATUS                    0x00010000
#define TF_LBI_STYLE                     0x00020000
#define TF_LBI_CUSTOMUI                  0x00040000
#define TF_LBI_BMPF_VERTICAL             0x00000001
#endif

#ifndef TF_LBMENUF_CHECKED
#define TF_LBMENUF_CHECKED       0x01
#define TF_LBMENUF_SUBMENU       0x02
#define TF_LBMENUF_SEPARATOR     0x04
#define TF_LBMENUF_RADIOCHECKED  0x08
#define TF_LBMENUF_GRAYED        0x10
#endif

#ifndef TF_TMAE_NOACTIVATETIP
#define TF_TMAE_NOACTIVATETIP 0x00000001
#endif
#ifndef TF_TMAE_SECUREMODE
#define TF_TMAE_SECUREMODE 0x00000002
#endif
#ifndef TF_TMAE_UIELEMENTENABLEDONLY
#define TF_TMAE_UIELEMENTENABLEDONLY 0x00000004
#endif
#ifndef TF_TMAE_COMLESS
#define TF_TMAE_COMLESS 0x00000008
#endif
#ifndef TF_TMAE_CONSOLE
#define TF_TMAE_CONSOLE 0x00000040
#endif

#ifndef TF_INVALID_COOKIE
#define TF_INVALID_COOKIE ((DWORD)-1)
#endif

#ifndef __ITfTextInputProcessorEx_INTERFACE_DEFINED__
#define __ITfTextInputProcessorEx_INTERFACE_DEFINED__
// {6E4E2102-F9CD-433D-B496-303CE03A6507}
inline constexpr IID IID_ITfTextInputProcessorEx = {
    0x6e4e2102, 0xf9cd, 0x433d,
    {0xb4, 0x96, 0x30, 0x3c, 0xe0, 0x3a, 0x65, 0x07}
};
struct ITfTextInputProcessorEx : public ITfTextInputProcessor {
    virtual HRESULT STDMETHODCALLTYPE ActivateEx(
        ITfThreadMgr *ptim, TfClientId tid, DWORD dwFlags) = 0;
};
#endif

#ifndef __ITfDisplayAttributeProvider_INTERFACE_DEFINED__
#define __ITfDisplayAttributeProvider_INTERFACE_DEFINED__
// {FEE47777-163C-4769-996A-6E9C50AD8F54}
inline constexpr IID IID_ITfDisplayAttributeProvider = {
    0xfee47777, 0x163c, 0x4769,
    {0x99, 0x6a, 0x6e, 0x9c, 0x50, 0xad, 0x8f, 0x54}
};
struct ITfDisplayAttributeProvider : public IUnknown {
    virtual HRESULT STDMETHODCALLTYPE EnumDisplayAttributeInfo(
        IEnumTfDisplayAttributeInfo **ppEnum) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetDisplayAttributeInfo(
        REFGUID guid, ITfDisplayAttributeInfo **ppInfo) = 0;
};
#endif

#ifndef __ITfMenu_INTERFACE_DEFINED__
#define __ITfMenu_INTERFACE_DEFINED__
// {6F8A98E4-AAA0-4F15-8C5B-07E0DF0A3DD8}
inline constexpr IID IID_ITfMenu = {
    0x6f8a98e4, 0xaaa0, 0x4f15,
    {0x8c, 0x5b, 0x07, 0xe0, 0xdf, 0x0a, 0x3d, 0xd8}
};
struct ITfMenu : public IUnknown {
    virtual HRESULT STDMETHODCALLTYPE AddMenuItem(
        UINT uId, DWORD dwFlags, HBITMAP hbmp, HBITMAP hbmpMask,
        const WCHAR *pch, ULONG cch, ITfMenu **ppMenu) = 0;
};
#endif

#ifndef __ITfLangBarItemButton_INTERFACE_DEFINED__
#define __ITfLangBarItemButton_INTERFACE_DEFINED__
typedef enum __MIDL_ITfLangBarItemButton_0001 {
    TF_LBI_CLK_RIGHT = 1,
    TF_LBI_CLK_LEFT  = 2
} TfLBIClick;

// {28C7F1D0-DE25-11D2-AFDD-00105A2799B5}
inline constexpr IID IID_ITfLangBarItemButton = {
    0x28c7f1d0, 0xde25, 0x11d2,
    {0xaf, 0xdd, 0x00, 0x10, 0x5a, 0x27, 0x99, 0xb5}
};
struct ITfLangBarItemButton : public ITfLangBarItem {
    virtual HRESULT STDMETHODCALLTYPE OnClick(
        TfLBIClick click, POINT pt, const RECT *prcArea) = 0;
    virtual HRESULT STDMETHODCALLTYPE InitMenu(ITfMenu *pMenu) = 0;
    virtual HRESULT STDMETHODCALLTYPE OnMenuSelect(UINT wID) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetIcon(HICON *phIcon) = 0;
    virtual HRESULT STDMETHODCALLTYPE GetText(BSTR *pbstrText) = 0;
};
#endif

// Windows 8/10/11 TSF Capability & Language Bar GUIDs (missing from MinGW libuuid.a)
namespace nexime::tsf_guid {

// GUID_TFCAT_TIPCAP_IMMERSIVESUPPORT {13A016DF-560B-46CD-947A-4C3AF1E0E35D}
inline constexpr GUID TIPCAP_IMMERSIVESUPPORT = {
    0x13a016df, 0x560b, 0x46cd,
    {0x94, 0x7a, 0x4c, 0x3a, 0xf1, 0xe0, 0xe3, 0x5d}
};

// GUID_TFCAT_TIPCAP_SYSTRAYSUPPORT {25504FB4-7BAB-4BC1-9C69-CF81890F0EF5}
inline constexpr GUID TIPCAP_SYSTRAYSUPPORT = {
    0x25504fb4, 0x7bab, 0x4bc1,
    {0x9c, 0x69, 0xcf, 0x81, 0x89, 0x0f, 0x0e, 0xf5}
};

// GUID_TFCAT_TIPCAP_UIELEMENTENABLED {49D2F9CE-1F5E-11D7-A6D3-00065B84435C}
inline constexpr GUID TIPCAP_UIELEMENTENABLED = {
    0x49d2f9ce, 0x1f5e, 0x11d7,
    {0xa6, 0xd3, 0x00, 0x06, 0x5b, 0x84, 0x43, 0x5c}
};

// GUID_TFCAT_TIPCAP_SECUREMODE {49D2F9CE-1F5E-11D7-A6D3-00065B84435C} -> actual SDK GUID:
// {49D2F9CE-1F5E-11D7-A6D3-00065B84435C} is UIELEMENTENABLED;
// SECUREMODE is {49D2F9CF-1F5E-11D7-A6D3-00065B84435C}
inline constexpr GUID TIPCAP_SECUREMODE = {
    0x49d2f9cf, 0x1f5e, 0x11d7,
    {0xa6, 0xd3, 0x00, 0x06, 0x5b, 0x84, 0x43, 0x5c}
};

// GUID_TFCAT_TIPCAP_COMLESS {364215D9-75BC-11D7-A6EF-00065B84435C}
inline constexpr GUID TIPCAP_COMLESS = {
    0x364215d9, 0x75bc, 0x11d7,
    {0xa6, 0xef, 0x00, 0x06, 0x5b, 0x84, 0x43, 0x5c}
};

// GUID_LBI_INPUTMODE {2C77A81E-41CC-4178-A3A7-5F8A987568E6}
inline constexpr GUID LBI_INPUTMODE = {
    0x2c77a81e, 0x41cc, 0x4178,
    {0xa3, 0xa7, 0x5f, 0x8a, 0x98, 0x75, 0x68, 0xe6}
};

} // namespace nexime::tsf_guid
