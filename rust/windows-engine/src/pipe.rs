use std::io::{self, BufRead, BufReader, Read, Write};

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
}
