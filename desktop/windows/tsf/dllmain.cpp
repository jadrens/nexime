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

#include <atomic>
#include <cstring>
#include <string>

#include "common/nexime_guids.h"
#include "tsf/edit_session.hpp"
#include "tsf/ipc_client.hpp"
#include "tsf/text_service.hpp"

namespace nexime::tsf {

HINSTANCE g_hInst = nullptr;

namespace {

std::atomic<LONG> g_dll_ref_count{0};

constexpr const GUID *kTipCategories[] = {
    &GUID_TFCAT_TIP_KEYBOARD,
    &GUID_TFCAT_DISPLAYATTRIBUTEPROVIDER,
    &tsf_guid::TIPCAP_IMMERSIVESUPPORT,
    &tsf_guid::TIPCAP_SYSTRAYSUPPORT,
    &tsf_guid::TIPCAP_UIELEMENTENABLED,
    &tsf_guid::TIPCAP_SECUREMODE,
    &tsf_guid::TIPCAP_COMLESS,
};

bool should_register_tsf_profile_and_categories() {
#ifdef _WIN64
    return true;
#else
    BOOL is_wow64 = FALSE;
    using IsWow64ProcessFn = BOOL(WINAPI *)(HANDLE, PBOOL);
    HMODULE k32 = GetModuleHandleW(L"kernel32.dll");
    if (k32) {
        auto fn = reinterpret_cast<IsWow64ProcessFn>(
            reinterpret_cast<void *>(GetProcAddress(k32, "IsWow64Process")));
        if (fn && fn(GetCurrentProcess(), &is_wow64) && is_wow64) {
            // Running as 32-bit WOW64 DLL on 64-bit Windows: only register 32-bit CLSID view
            // (HKLM\SOFTWARE\Classes\WOW6432Node\CLSID); x64 DLL owns shared TSF profile/categories.
            return false;
        }
    }
    return true;
#endif
}

std::wstring get_module_path() {
    wchar_t buf[MAX_PATH * 4]{};
    DWORD n = GetModuleFileNameW(g_hInst, buf, static_cast<DWORD>(std::size(buf)));
    if (n == 0 || n >= std::size(buf)) {
        return {};
    }
    return std::wstring(buf, n);
}

HRESULT set_reg_sz(HKEY key, const wchar_t *value_name, const std::wstring &data) {
    LONG rc = RegSetValueExW(
        key,
        value_name,
        0,
        REG_SZ,
        reinterpret_cast<const BYTE *>(data.c_str()),
        static_cast<DWORD>((data.size() + 1) * sizeof(wchar_t)));
    return (rc == ERROR_SUCCESS) ? S_OK : HRESULT_FROM_WIN32(rc);
}

HRESULT register_com_server(const std::wstring &module_path) {
    const std::wstring clsid_key_path =
        std::wstring(L"SOFTWARE\\Classes\\CLSID\\") + win::kClsidString;

    HKEY clsid_key = nullptr;
    LONG rc = RegCreateKeyExW(
        HKEY_LOCAL_MACHINE,
        clsid_key_path.c_str(),
        0,
        nullptr,
        REG_OPTION_NON_VOLATILE,
        KEY_WRITE,
        nullptr,
        &clsid_key,
        nullptr);
    if (rc != ERROR_SUCCESS) {
        return HRESULT_FROM_WIN32(rc);
    }

    HRESULT hr = set_reg_sz(clsid_key, nullptr, win::kTipDesc);
    if (SUCCEEDED(hr)) {
        HKEY inproc_key = nullptr;
        rc = RegCreateKeyExW(
            clsid_key,
            L"InprocServer32",
            0,
            nullptr,
            REG_OPTION_NON_VOLATILE,
            KEY_WRITE,
            nullptr,
            &inproc_key,
            nullptr);
        if (rc == ERROR_SUCCESS) {
            hr = set_reg_sz(inproc_key, nullptr, module_path);
            if (SUCCEEDED(hr)) {
                hr = set_reg_sz(inproc_key, L"ThreadingModel", L"Apartment");
            }
            RegCloseKey(inproc_key);
        } else {
            hr = HRESULT_FROM_WIN32(rc);
        }
    }

    RegCloseKey(clsid_key);
    return hr;
}

HRESULT unregister_com_server() {
    const std::wstring clsid_key_path =
        std::wstring(L"SOFTWARE\\Classes\\CLSID\\") + win::kClsidString;
    LONG rc = RegDeleteTreeW(HKEY_LOCAL_MACHINE, clsid_key_path.c_str());
    if (rc == ERROR_SUCCESS || rc == ERROR_FILE_NOT_FOUND) {
        return S_OK;
    }
    return HRESULT_FROM_WIN32(rc);
}

HRESULT register_tsf_profile(const std::wstring &module_path) {
    const ULONG desc_len = static_cast<ULONG>(wcslen(win::kTipDesc));
    const ULONG icon_len = static_cast<ULONG>(module_path.size());

    ITfInputProcessorProfileMgr *profile_mgr = nullptr;
    HRESULT hr = CoCreateInstance(
        CLSID_TF_InputProcessorProfiles,
        nullptr,
        CLSCTX_INPROC_SERVER,
        IID_ITfInputProcessorProfileMgr,
        reinterpret_cast<void **>(&profile_mgr));
    if (SUCCEEDED(hr) && profile_mgr) {
        hr = profile_mgr->RegisterProfile(
            win::CLSID_NeximeTextService,
            win::kLangIdZhCn,
            win::GUID_NeximeProfile,
            win::kTipDesc,
            desc_len,
            module_path.c_str(),
            icon_len,
            0,
            nullptr,
            0,
            TRUE,
            0);
        profile_mgr->Release();
        if (SUCCEEDED(hr)) {
            return S_OK;
        }
    }

    // Fallback to legacy ITfInputProcessorProfiles
    ITfInputProcessorProfiles *profiles = nullptr;
    hr = CoCreateInstance(
        CLSID_TF_InputProcessorProfiles,
        nullptr,
        CLSCTX_INPROC_SERVER,
        IID_ITfInputProcessorProfiles,
        reinterpret_cast<void **>(&profiles));
    if (FAILED(hr) || !profiles) {
        return hr;
    }

    hr = profiles->Register(win::CLSID_NeximeTextService);
    if (SUCCEEDED(hr)) {
        hr = profiles->AddLanguageProfile(
            win::CLSID_NeximeTextService,
            win::kLangIdZhCn,
            win::GUID_NeximeProfile,
            win::kTipDesc,
            desc_len,
            module_path.c_str(),
            icon_len,
            0);
    }
    profiles->Release();
    return hr;
}

void unregister_tsf_profile() {
    ITfInputProcessorProfileMgr *profile_mgr = nullptr;
    if (SUCCEEDED(CoCreateInstance(
            CLSID_TF_InputProcessorProfiles,
            nullptr,
            CLSCTX_INPROC_SERVER,
            IID_ITfInputProcessorProfileMgr,
            reinterpret_cast<void **>(&profile_mgr))) &&
        profile_mgr) {
        profile_mgr->UnregisterProfile(
            win::CLSID_NeximeTextService,
            win::kLangIdZhCn,
            win::GUID_NeximeProfile,
            0);
        profile_mgr->Release();
    }

    ITfInputProcessorProfiles *profiles = nullptr;
    if (SUCCEEDED(CoCreateInstance(
            CLSID_TF_InputProcessorProfiles,
            nullptr,
            CLSCTX_INPROC_SERVER,
            IID_ITfInputProcessorProfiles,
            reinterpret_cast<void **>(&profiles))) &&
        profiles) {
        profiles->Unregister(win::CLSID_NeximeTextService);
        profiles->Release();
    }
}

HRESULT register_tsf_categories() {
    ITfCategoryMgr *cat_mgr = nullptr;
    HRESULT hr = CoCreateInstance(
        CLSID_TF_CategoryMgr,
        nullptr,
        CLSCTX_INPROC_SERVER,
        IID_ITfCategoryMgr,
        reinterpret_cast<void **>(&cat_mgr));
    if (FAILED(hr) || !cat_mgr) {
        return hr;
    }

    for (const GUID *cat : kTipCategories) {
        HRESULT r = cat_mgr->RegisterCategory(
            win::CLSID_NeximeTextService, *cat, win::CLSID_NeximeTextService);
        if (FAILED(r)) {
            hr = r;
        }
    }
    cat_mgr->Release();
    return hr;
}

void unregister_tsf_categories() {
    ITfCategoryMgr *cat_mgr = nullptr;
    if (SUCCEEDED(CoCreateInstance(
            CLSID_TF_CategoryMgr,
            nullptr,
            CLSCTX_INPROC_SERVER,
            IID_ITfCategoryMgr,
            reinterpret_cast<void **>(&cat_mgr))) &&
        cat_mgr) {
        for (const GUID *cat : kTipCategories) {
            cat_mgr->UnregisterCategory(
                win::CLSID_NeximeTextService, *cat, win::CLSID_NeximeTextService);
        }
        cat_mgr->Release();
    }
}

class NeximeClassFactory final : public IClassFactory {
public:
    NeximeClassFactory() {
        dll_add_ref();
    }

    ~NeximeClassFactory() {
        dll_release();
    }

    STDMETHODIMP QueryInterface(REFIID riid, void **ppvObj) override {
        if (!ppvObj) return E_INVALIDARG;
        *ppvObj = nullptr;
        if (IsEqualIID(riid, IID_IUnknown) || IsEqualIID(riid, IID_IClassFactory)) {
            *ppvObj = static_cast<IClassFactory *>(this);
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

    STDMETHODIMP CreateInstance(IUnknown *pUnkOuter, REFIID riid, void **ppvObj) override {
        if (!ppvObj) return E_INVALIDARG;
        *ppvObj = nullptr;
        if (pUnkOuter != nullptr) {
            return CLASS_E_NOAGGREGATION;
        }

        auto *service = new NeximeTextService();
        HRESULT hr = service->QueryInterface(riid, ppvObj);
        service->Release();
        return hr;
    }

    STDMETHODIMP LockServer(BOOL fLock) override {
        if (fLock) {
            dll_add_ref();
        } else {
            dll_release();
        }
        return S_OK;
    }

private:
    std::atomic<LONG> ref_count_{1};
};

} // namespace

void dll_add_ref() {
    g_dll_ref_count.fetch_add(1);
}

void dll_release() {
    g_dll_ref_count.fetch_sub(1);
}

} // namespace nexime::tsf

extern "C" BOOL WINAPI DllMain(HINSTANCE hInstance, DWORD dwReason, LPVOID /*lpReserved*/) {
    if (dwReason == DLL_PROCESS_ATTACH) {
        nexime::tsf::g_hInst = hInstance;
        DisableThreadLibraryCalls(hInstance);
    }
    return TRUE;
}

STDAPI DllCanUnloadNow(void) {
    return (nexime::tsf::g_dll_ref_count.load() == 0) ? S_OK : S_FALSE;
}

STDAPI DllGetClassObject(REFCLSID rclsid, REFIID riid, LPVOID *ppv) {
    if (!ppv) return E_INVALIDARG;
    *ppv = nullptr;
    if (!IsEqualCLSID(rclsid, nexime::win::CLSID_NeximeTextService)) {
        return CLASS_E_CLASSNOTAVAILABLE;
    }
    auto *factory = new nexime::tsf::NeximeClassFactory();
    HRESULT hr = factory->QueryInterface(riid, ppv);
    factory->Release();
    return hr;
}

STDAPI DllRegisterServer(void) {
    const std::wstring module_path = nexime::tsf::get_module_path();
    if (module_path.empty()) {
        return E_FAIL;
    }

    HRESULT hr = nexime::tsf::register_com_server(module_path);
    if (FAILED(hr)) {
        return hr;
    }

    if (nexime::tsf::should_register_tsf_profile_and_categories()) {
        HRESULT co_hr = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
        const bool did_co_init = SUCCEEDED(co_hr);

        hr = nexime::tsf::register_tsf_profile(module_path);
        if (SUCCEEDED(hr)) {
            hr = nexime::tsf::register_tsf_categories();
        }

        if (did_co_init) {
            CoUninitialize();
        }
        if (FAILED(hr)) {
            nexime::tsf::unregister_tsf_categories();
            nexime::tsf::unregister_tsf_profile();
            nexime::tsf::unregister_com_server();
            return hr;
        }
    }

    return S_OK;
}

STDAPI DllUnregisterServer(void) {
    if (nexime::tsf::should_register_tsf_profile_and_categories()) {
        HRESULT co_hr = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
        const bool did_co_init = SUCCEEDED(co_hr);

        nexime::tsf::unregister_tsf_categories();
        nexime::tsf::unregister_tsf_profile();

        if (did_co_init) {
            CoUninitialize();
        }
    }

    return nexime::tsf::unregister_com_server();
}
