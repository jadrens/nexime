use std::{env, path::PathBuf};

pub fn utf8_codepoint_count(s: &str) -> usize {
    s.chars().count()
}

pub fn utf8_pop_back(s: &str) -> &str {
    s.char_indices()
        .next_back()
        .map_or("", |(end, _)| &s[..end])
}

pub fn utf8_tail_codepoints(s: &str, max: usize) -> &str {
    if max == 0 {
        return "";
    }
    s.char_indices()
        .rev()
        .nth(max - 1)
        .map_or(s, |(start, _)| &s[start..])
}

pub fn is_hanzi(c: char) -> bool {
    matches!(c as u32, 0x4e00..=0x9fff | 0x3400..=0x4dbf | 0xf900..=0xfaff | 0x20000..=0x2ebef)
}

pub fn is_all_hanzi(s: &str) -> bool {
    !s.is_empty() && s.chars().all(is_hanzi)
}

pub(crate) fn ascii_whitespace(c: char) -> bool {
    matches!(c, ' ' | '\t' | '\r' | '\n' | '\x0b' | '\x0c')
}

fn env_path(key: &str) -> Option<PathBuf> {
    env::var_os(key)
        .filter(|s| !s.is_empty())
        .map(PathBuf::from)
}

#[cfg(not(windows))]
pub fn local_data_dir() -> PathBuf {
    env_path("NEXIME_DATA_DIR")
        .or_else(|| env_path("HOME").map(|p| p.join(".local/share/nexime")))
        .unwrap_or_else(|| env::temp_dir().join("nexime"))
}

#[cfg(not(windows))]
pub fn config_dir() -> PathBuf {
    env_path("NEXIME_CONFIG_DIR")
        .or_else(|| env_path("HOME").map(|p| p.join(".config/nexime")))
        .unwrap_or_else(local_data_dir)
}

#[cfg(windows)]
pub fn local_data_dir() -> PathBuf {
    env_path("NEXIME_DATA_DIR")
        .or_else(|| windows::known_dir(&windows::LOCAL_APP_DATA).map(|p| p.join("Nexime")))
        .or_else(|| env_path("LOCALAPPDATA").map(|p| p.join("Nexime")))
        .unwrap_or_else(|| PathBuf::from(r"C:\ProgramData\Nexime"))
}

#[cfg(windows)]
pub fn config_dir() -> PathBuf {
    env_path("NEXIME_CONFIG_DIR")
        .or_else(|| windows::known_dir(&windows::ROAMING_APP_DATA).map(|p| p.join("Nexime")))
        .unwrap_or_else(local_data_dir)
}

#[cfg(windows)]
pub fn exe_dir() -> PathBuf {
    env::current_exe()
        .ok()
        .and_then(|path| path.parent().map(std::path::Path::to_path_buf))
        .unwrap_or_default()
}

#[cfg(windows)]
pub fn current_session_id() -> u32 {
    windows::session_id()
}

#[cfg(windows)]
mod windows {
    use std::{ffi::OsString, os::windows::ffi::OsStringExt, path::PathBuf, ptr};

    #[repr(C)]
    pub(super) struct Guid(u32, u16, u16, [u8; 8]);

    pub(super) const LOCAL_APP_DATA: Guid = Guid(
        0xf1b32785,
        0x6fba,
        0x4fcf,
        [0x9d, 0x55, 0x7b, 0x8e, 0x7f, 0x15, 0x70, 0x91],
    );
    pub(super) const ROAMING_APP_DATA: Guid = Guid(
        0x3eb685db,
        0x65f9,
        0x4cf6,
        [0xa0, 0x3a, 0xe3, 0xef, 0x65, 0x72, 0x9f, 0x3d],
    );

    #[link(name = "shell32")]
    extern "system" {
        fn SHGetKnownFolderPath(
            id: *const Guid,
            flags: u32,
            token: *mut std::ffi::c_void,
            path: *mut *mut u16,
        ) -> i32;
    }

    #[link(name = "ole32")]
    extern "system" {
        fn CoTaskMemFree(ptr: *mut std::ffi::c_void);
    }

    #[link(name = "kernel32")]
    extern "system" {
        fn ProcessIdToSessionId(process: u32, session: *mut u32) -> i32;
    }

    pub(super) fn known_dir(id: &Guid) -> Option<PathBuf> {
        let mut path = ptr::null_mut();
        // The shell returns a NUL-terminated UTF-16 string allocated with CoTaskMemAlloc.
        unsafe {
            let result = SHGetKnownFolderPath(id, 0, ptr::null_mut(), &mut path);
            let output = if result >= 0 && !path.is_null() {
                let len = (0..).find(|&i| *path.add(i) == 0).unwrap();
                Some(PathBuf::from(OsString::from_wide(
                    std::slice::from_raw_parts(path, len),
                )))
            } else {
                None
            };
            CoTaskMemFree(path.cast());
            output
        }
    }

    pub(super) fn session_id() -> u32 {
        let mut id = 0;
        // The output points to a writable DWORD for the duration of the call.
        unsafe { ProcessIdToSessionId(std::process::id(), &mut id) };
        id
    }
}
