use std::{ffi::c_void, ptr};

use crate::{
    cloud_pinyin::CloudTransport,
    llm_next_suggest::{normalize_chat_completions_url, HttpRequest, HttpResponse, Transport},
};

type Handle = *mut c_void;

const SECURE: u32 = 0x0080_0000;
const REDIRECT_POLICY: u32 = 88;
const STATUS_NUMBER: u32 = 19 | 0x2000_0000;

#[link(name = "winhttp")]
extern "system" {
    fn WinHttpOpen(
        agent: *const u16,
        access: u32,
        proxy: *const u16,
        bypass: *const u16,
        flags: u32,
    ) -> Handle;
    fn WinHttpConnect(session: Handle, host: *const u16, port: u16, reserved: u32) -> Handle;
    fn WinHttpSetTimeouts(
        session: Handle,
        resolve: i32,
        connect: i32,
        send: i32,
        receive: i32,
    ) -> i32;
    fn WinHttpOpenRequest(
        connection: Handle,
        verb: *const u16,
        path: *const u16,
        version: *const u16,
        referer: *const u16,
        types: *const *const u16,
        flags: u32,
    ) -> Handle;
    fn WinHttpSetOption(handle: Handle, option: u32, value: *const c_void, len: u32) -> i32;
    fn WinHttpSendRequest(
        handle: Handle,
        headers: *const u16,
        headers_len: u32,
        data: *const c_void,
        len: u32,
        total: u32,
        context: usize,
    ) -> i32;
    fn WinHttpReceiveResponse(handle: Handle, reserved: *mut c_void) -> i32;
    fn WinHttpQueryHeaders(
        handle: Handle,
        level: u32,
        name: *const u16,
        buffer: *mut c_void,
        len: *mut u32,
        index: *mut u32,
    ) -> i32;
    fn WinHttpReadData(handle: Handle, data: *mut c_void, len: u32, read: *mut u32) -> i32;
    fn WinHttpCloseHandle(handle: Handle) -> i32;
}

struct Internet(Handle);

impl Internet {
    fn new(handle: Handle) -> Option<Self> {
        (!handle.is_null()).then(|| Self(handle))
    }
}

impl Drop for Internet {
    fn drop(&mut self) {
        // This object uniquely owns a non-null WinHTTP handle.
        unsafe { WinHttpCloseHandle(self.0) };
    }
}

fn wide(s: &str) -> Vec<u16> {
    s.encode_utf16().chain([0]).collect()
}

struct Request<'a> {
    agent: &'a str,
    host: &'a str,
    port: u16,
    path: &'a str,
    secure: bool,
    timeout: [i32; 4],
    post: Option<(&'a str, &'a str)>,
}

impl Request<'_> {
    fn send(&self, cancelled: &dyn Fn() -> bool) -> Option<HttpResponse> {
        if cancelled() {
            return None;
        }
        let agent = wide(self.agent);
        let host = wide(self.host);
        let path = wide(self.path);
        let verb = wide(if self.post.is_some() { "POST" } else { "GET" });
        let [resolve, connect, send, receive] = self.timeout;
        // Calls are synchronous; buffers and parent handles outlive each use.
        unsafe {
            let session =
                Internet::new(WinHttpOpen(agent.as_ptr(), 0, ptr::null(), ptr::null(), 0))?;
            WinHttpSetTimeouts(session.0, resolve, connect, send, receive);
            let connection = Internet::new(WinHttpConnect(session.0, host.as_ptr(), self.port, 0))?;
            let request = Internet::new(WinHttpOpenRequest(
                connection.0,
                verb.as_ptr(),
                path.as_ptr(),
                ptr::null(),
                ptr::null(),
                ptr::null(),
                if self.secure { SECURE } else { 0 },
            ))?;
            let mut headers = Vec::new();
            let mut body = "";
            if let Some((json, key)) = self.post {
                body = json;
                let mut text = "Content-Type: application/json\r\n".to_owned();
                if key.contains(['\r', '\n', '\0']) {
                    return None;
                }
                if !key.is_empty() {
                    text.push_str(&format!("Authorization: Bearer {key}\r\n"));
                }
                headers = wide(&text);
            } else {
                let never = 0u32;
                if WinHttpSetOption(request.0, REDIRECT_POLICY, (&never as *const u32).cast(), 4)
                    == 0
                {
                    return None;
                }
            }
            let len = u32::try_from(body.len()).ok()?;
            let header_ptr = if headers.is_empty() {
                ptr::null()
            } else {
                headers.as_ptr()
            };
            let body_ptr = if body.is_empty() {
                ptr::null()
            } else {
                body.as_ptr().cast()
            };
            if cancelled()
                || WinHttpSendRequest(
                    request.0,
                    header_ptr,
                    headers.len().saturating_sub(1) as u32,
                    body_ptr,
                    len,
                    len,
                    0,
                ) == 0
                || cancelled()
                || WinHttpReceiveResponse(request.0, ptr::null_mut()) == 0
            {
                return None;
            }
            let mut status = 0u32;
            let mut size = 4u32;
            WinHttpQueryHeaders(
                request.0,
                STATUS_NUMBER,
                ptr::null(),
                (&mut status as *mut u32).cast(),
                &mut size,
                ptr::null_mut(),
            );
            let ok = (200..300).contains(&status);
            if !ok && self.post.is_none() {
                return None;
            }
            let cap = if self.post.is_some() {
                256 * 1024
            } else {
                32 * 1024
            };
            let mut bytes = Vec::new();
            let mut buffer = [0u8; 8192];
            loop {
                if cancelled() {
                    return None;
                }
                let mut count = 0;
                if WinHttpReadData(
                    request.0,
                    buffer.as_mut_ptr().cast(),
                    buffer.len() as u32,
                    &mut count,
                ) == 0
                {
                    return None;
                }
                let count = count as usize;
                if count == 0 {
                    break;
                }
                let remaining = cap - bytes.len();
                if count > remaining && self.post.is_none() {
                    return None;
                }
                bytes.extend_from_slice(&buffer[..count.min(remaining)]);
                if count > remaining {
                    break;
                }
            }
            Some(HttpResponse {
                ok,
                status_code: status as u16,
                body: bytes,
                cancelled: false,
            })
        }
    }
}

pub struct WinHttp;

impl Transport for WinHttp {
    fn post(&self, request: &HttpRequest, cancelled: &dyn Fn() -> bool) -> HttpResponse {
        let response = (|| {
            let url = normalize_chat_completions_url(&request.url)?;
            let (scheme, rest) = url.split_once("://")?;
            let (authority, path) = rest.split_at(rest.find('/')?);
            let secure = scheme == "https";
            let default_port = if secure { 443 } else { 80 };
            let (host, port) = if let Some(ipv6) = authority.strip_prefix('[') {
                let (host, rest) = ipv6.split_once(']')?;
                let port = rest
                    .strip_prefix(':')
                    .and_then(|s| s.parse().ok())
                    .unwrap_or(default_port);
                (host, port)
            } else {
                authority
                    .rsplit_once(':')
                    .and_then(|(host, p)| Some((host, p.parse().ok()?)))
                    .unwrap_or((authority, default_port))
            };
            Request {
                agent: "NexIME-Windows/1.0",
                host,
                port,
                path,
                secure,
                timeout: [request.timeout_ms.clamp(300, 15_000); 4],
                post: Some((&request.body_json, &request.api_key)),
            }
            .send(cancelled)
        })();
        response.unwrap_or_else(|| HttpResponse {
            cancelled: cancelled(),
            ..Default::default()
        })
    }
}

impl CloudTransport for WinHttp {
    fn get(&self, host: &str, path: &str, cancelled: &dyn Fn() -> bool) -> Option<String> {
        let res = Request {
            agent: "Nexime",
            host,
            port: 443,
            path,
            secure: true,
            timeout: [900, 900, 1100, 1100],
            post: None,
        }
        .send(cancelled)?;
        String::from_utf8(res.body).ok()
    }
}
