use std::io::{self, BufRead, BufReader, Read, Write};

mod dispatch;
pub use dispatch::{dispatch_command, serve_commands, subscribe_events};

#[cfg(windows)]
mod windows;
#[cfg(windows)]
pub use windows::{PipeListener, PipeRole};
#[cfg(windows)]
mod server;
#[cfg(windows)]
pub use server::PipeServer;

const MAX_LINE_BYTES: usize = 512 * 1024;

pub struct JsonLines<T>(BufReader<T>);

impl<T: Read + Write> JsonLines<T> {
    pub fn new(stream: T) -> Self {
        Self(BufReader::new(stream))
    }

    pub fn read(&mut self) -> io::Result<Option<String>> {
        let mut line = String::new();
        if self
            .0
            .by_ref()
            .take(MAX_LINE_BYTES as u64 + 2)
            .read_line(&mut line)?
            == 0
        {
            return Ok(None);
        }
        if line.ends_with('\n') {
            line.pop();
        }
        if line.ends_with('\r') {
            line.pop();
        }
        if line.len() > MAX_LINE_BYTES {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "oversized pipe frame",
            ));
        }
        Ok(Some(line))
    }

    pub fn write(&mut self, value: &impl serde::Serialize) -> io::Result<()> {
        let stream = self.0.get_mut();
        serde_json::to_writer(&mut *stream, value)?;
        stream.write_all(b"\n")?;
        stream.flush()
    }
}

#[cfg(windows)]
pub fn connect(name: &str, busy_wait_ms: u32) -> io::Result<JsonLines<std::fs::File>> {
    use std::fs::OpenOptions;
    #[link(name = "kernel32")]
    extern "system" {
        fn WaitNamedPipeW(name: *const u16, timeout: u32) -> i32;
    }
    let open = || {
        OpenOptions::new()
            .read(true)
            .write(true)
            .share_mode(0)
            .open(name)
    };
    use std::os::windows::fs::OpenOptionsExt;
    match open() {
        Ok(file) => Ok(JsonLines::new(file)),
        Err(e) if e.raw_os_error() == Some(231) => {
            let name: Vec<_> = name.encode_utf16().chain([0]).collect();
            // The name is a NUL-terminated UTF-16 buffer valid for this call.
            if unsafe { WaitNamedPipeW(name.as_ptr(), busy_wait_ms) } == 0 {
                return Err(io::Error::last_os_error());
            }
            open().map(JsonLines::new)
        }
        Err(e) => Err(e),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    #[test]
    fn frames_multiple_lines_and_rejects_oversized_frames() {
        let mut wire = JsonLines::new(Cursor::new(b"one\r\ntwo\nthree".to_vec()));
        for word in ["one", "two", "three"] {
            assert_eq!(wire.read().unwrap().as_deref(), Some(word));
        }
        assert!(wire.read().unwrap().is_none());
        let mut wire = JsonLines::new(Cursor::new(vec![b'a'; MAX_LINE_BYTES + 1]));
        assert_eq!(wire.read().unwrap_err().kind(), io::ErrorKind::InvalidData);
        let mut wire = JsonLines::new(Cursor::new(Vec::new()));
        wire.write(&serde_json::json!({"text": "你好"})).unwrap();
        assert_eq!(
            wire.0.into_inner().into_inner(),
            "{\"text\":\"你好\"}\n".as_bytes()
        );
    }

    #[test]
    fn serves_framed_commands_and_acknowledges_event_subscription() {
        let request = b"\r\n{\"type\":\"ping\"}\r\n{\"type\":\"quit\"}\n";
        let mut commands = JsonLines::new(Cursor::new(request.to_vec()));
        assert!(serve_commands(&mut commands, |line| {
            let frame: serde_json::Value = serde_json::from_str(line).unwrap();
            let quit = frame["type"] == "quit";
            let kind = if quit { "ack" } else { "pong" };
            (serde_json::json!({"type": kind}), quit)
        })
        .unwrap());
        let data = commands.0.into_inner().into_inner();
        assert_eq!(
            &data[request.len()..],
            b"{\"type\":\"pong\"}\n{\"type\":\"ack\"}\n"
        );
        let request = b"{\"type\":\"subscribe_events\"}\n";
        let mut events = JsonLines::new(Cursor::new(request.to_vec()));
        assert!(subscribe_events(&mut events).unwrap());
        let data = events.0.into_inner().into_inner();
        assert_eq!(&data[request.len()..], b"{\"type\":\"subscribed\"}\n");
    }

    #[cfg(windows)]
    #[test]
    fn accepts_a_native_event_pipe_connection() {
        let id = std::process::id();
        let listener = PipeListener::bind(PipeRole::Events, id).unwrap();
        let (received, done) = std::sync::mpsc::channel();
        let worker = std::thread::spawn(move || {
            let mut stream = listener.accept().unwrap();
            let subscribed = subscribe_events(&mut stream).unwrap();
            let _ = done.recv_timeout(std::time::Duration::from_secs(5));
            subscribed
        });
        let mut client = connect(&crate::protocol::evt_pipe_name(id), 500).unwrap();
        client
            .write(&serde_json::json!({"type":"subscribe_events"}))
            .unwrap();
        assert_eq!(
            client.read().unwrap().as_deref(),
            Some("{\"type\":\"subscribed\"}")
        );
        received.send(()).unwrap();
        assert!(worker.join().unwrap());
    }
}
