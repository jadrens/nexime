#pragma once

#include <guiddef.h>

namespace nexime::win {

// Stable COM CLSID for Nexime TSF Text Input Processor
// {7F4A9E21-5C18-4D72-A8B3-9E1D4C6F2A01}
inline constexpr GUID CLSID_NeximeTextService = {
    0x7f4a9e21, 0x5c18, 0x4d72,
    {0xa8, 0xb3, 0x9e, 0x1d, 0x4c, 0x6f, 0x2a, 0x01}
};

// Stable Language Profile GUID (Simplified Chinese 0x0804)
// {7F4A9E21-5C18-4D72-A8B3-9E1D4C6F2A02}
inline constexpr GUID GUID_NeximeProfile = {
    0x7f4a9e21, 0x5c18, 0x4d72,
    {0xa8, 0xb3, 0x9e, 0x1d, 0x4c, 0x6f, 0x2a, 0x02}
};

// Display Attribute GUID for inline composition underline
// {7F4A9E21-5C18-4D72-A8B3-9E1D4C6F2A03}
inline constexpr GUID GUID_NeximeDisplayAttributeInput = {
    0x7f4a9e21, 0x5c18, 0x4d72,
    {0xa8, 0xb3, 0x9e, 0x1d, 0x4c, 0x6f, 0x2a, 0x03}
};

// Language Bar item GUID for Input Mode (中 / En)
// {7F4A9E21-5C18-4D72-A8B3-9E1D4C6F2A04}
inline constexpr GUID GUID_NeximeLangBarItem = {
    0x7f4a9e21, 0x5c18, 0x4d72,
    {0xa8, 0xb3, 0x9e, 0x1d, 0x4c, 0x6f, 0x2a, 0x04}
};

// String representations for registry / PowerShell scripts
inline constexpr wchar_t kClsidString[]   = L"{7F4A9E21-5C18-4D72-A8B3-9E1D4C6F2A01}";
inline constexpr wchar_t kProfileString[] = L"{7F4A9E21-5C18-4D72-A8B3-9E1D4C6F2A02}";
inline constexpr wchar_t kTipDesc[]       = L"\u5343\u97F5\u8F93\u5165\u6CD5 (Nexime)"; // 千韵输入法 (Nexime)
inline constexpr WORD    kLangIdZhCn      = 0x0804; // MAKELANGID(LANG_CHINESE, SUBLANG_CHINESE_SIMPLIFIED)

} // namespace nexime::win
