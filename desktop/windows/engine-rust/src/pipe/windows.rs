use std::{
    ffi::c_void,
    fs::File,
    io,
    os::windows::io::{AsRawHandle, FromRawHandle},
    ptr::null_mut,
};

use crate::protocol::{cmd_pipe_name, evt_pipe_name};

use super::JsonLines;

type Handle = *mut c_void;

#[repr(C)]
struct SecurityAttributes {
    length: u32,
    descriptor: *mut c_void,
    inheritable: i32,
}

const INVALID_HANDLE: Handle = -1isize as Handle;
const PIPE_ACCESS_DUPLEX: u32 = 3;
const PIPE_REJECT_REMOTE_CLIENTS: u32 = 8;
const PIPE_UNLIMITED_INSTANCES: u32 = 255;
const ERROR_PIPE_CONNECTED: i32 = 535;
const BUFFER_BYTES: u32 = 64 * 1024;

#[link(name = "kernel32")]
extern "system" {
    fn CreateNamedPipeW(
        name: *const u16,
        open_mode: u32,
        pipe_mode: u32,
        max_instances: u32,
        out_buffer_size: u32,
        in_buffer_size: u32,
        timeout: u32,
        attributes: *const SecurityAttributes,
    ) -> Handle;
    fn ConnectNamedPipe(handle: Handle, overlapped: *mut c_void) -> i32;
    fn LocalFree(memory: Handle) -> Handle;
}

#[link(name = "advapi32")]
extern "system" {
    fn ConvertStringSecurityDescriptorToSecurityDescriptorW(
        text: *const u16,
        revision: u32,
        descriptor: *mut Handle,
        size: *mut u32,
    ) -> i32;
}

#[derive(Clone, Copy)]
pub enum PipeRole {
    Commands,
    Events,
}

pub struct PipeListener(File);

impl PipeListener {
    pub fn bind(role: PipeRole, session_id: u32) -> io::Result<Self> {
        let name = match role {
            PipeRole::Commands => cmd_pipe_name(session_id),
            PipeRole::Events => evt_pipe_name(session_id),
        };
        let name: Vec<u16> = name.encode_utf16().chain([0]).collect();
        let mut descriptor = null_mut();
        for acl in [
            "D:(A;;GRGW;;;AU)(A;;GRGW;;;AC)(A;;GA;;;SY)(A;;GA;;;BA)",
            "D:(A;;GRGW;;;AU)(A;;GA;;;SY)(A;;GA;;;BA)",
        ] {
            let acl: Vec<u16> = acl.encode_utf16().chain([0]).collect();
            // The input is NUL-terminated; the descriptor is allocated by Windows.
            if unsafe {
                ConvertStringSecurityDescriptorToSecurityDescriptorW(
                    acl.as_ptr(),
                    1,
                    &mut descriptor,
                    null_mut(),
                )
            } != 0
            {
                break;
            }
        }
        if descriptor.is_null() {
            return Err(io::Error::last_os_error());
        }
        let attributes = SecurityAttributes {
            length: std::mem::size_of::<SecurityAttributes>() as u32,
            descriptor,
            inheritable: 0,
        };
        // CreateNamedPipeW captures the ACL; it need not outlive this call.
        let file = unsafe {
            let handle = CreateNamedPipeW(
                name.as_ptr(),
                PIPE_ACCESS_DUPLEX,
                PIPE_REJECT_REMOTE_CLIENTS,
                PIPE_UNLIMITED_INSTANCES,
                BUFFER_BYTES,
                BUFFER_BYTES,
                0,
                &attributes,
            );
            let result = if handle == INVALID_HANDLE {
                Err(io::Error::last_os_error())
            } else {
                Ok(File::from_raw_handle(handle))
            };
            LocalFree(descriptor);
            result?
        };
        Ok(Self(file))
    }

    pub fn accept(self) -> io::Result<JsonLines<File>> {
        // The file owns the synchronous pipe handle throughout ConnectNamedPipe.
        if unsafe { ConnectNamedPipe(self.0.as_raw_handle(), null_mut()) } == 0 {
            let error = io::Error::last_os_error();
            if error.raw_os_error() != Some(ERROR_PIPE_CONNECTED) {
                return Err(error);
            }
        }
        Ok(JsonLines::new(self.0))
    }
}
