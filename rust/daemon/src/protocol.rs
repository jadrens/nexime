use std::fs;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;

use serde_json::{json, Value};

use crate::pinyin::utf8_tail;
use crate::predict::{Engine, Options};

pub const MAX_LINE: usize = 64 * 1024;
pub const MAX_CLIENTS: usize = 64;

pub struct Server {
    main: Mutex<Engine>,
    chiboard: Option<Mutex<Engine>>,
    latest: AtomicU64,
}

impl Server {
    pub fn new(main: Engine, chiboard: Option<Engine>) -> Self {
        Self {
            main: Mutex::new(main),
            chiboard: chiboard.map(Mutex::new),
            latest: AtomicU64::new(0),
        }
    }

    fn engine(&self, scheme: &str) -> &Mutex<Engine> {
        self.chiboard
            .as_ref()
            .filter(|_| scheme == "chiboard")
            .unwrap_or(&self.main)
    }

    pub fn maybe_sleep(&self) {
        for engine in std::iter::once(&self.main).chain(self.chiboard.as_ref()) {
            if let Ok(mut engine) = engine.try_lock() {
                engine.maybe_sleep();
            }
        }
    }

    pub fn reply(&self, line: &[u8], disconnected: &dyn Fn() -> bool) -> Option<Value> {
        let req: Value = match serde_json::from_slice(line) {
            Ok(Value::Object(req)) => Value::Object(req),
            Ok(_) => return Some(error("Request must be a JSON object")),
            Err(e) => return Some(error(e.to_string())),
        };
        let mut result = self
            .handle(&req, disconnected)
            .unwrap_or_else(|e| Some(error(e)))?;
        if let Some(id) = req.get("req_id") {
            if field(&req, "op", "predict", Value::as_str, "a string").is_ok()
                && field(&req, "scheme", "quanpin", Value::as_str, "a string").is_ok()
            {
                result["req_id"] = id.clone();
            }
        }
        Some(result)
    }

    fn handle(
        &self,
        req: &Value,
        disconnected: &dyn Fn() -> bool,
    ) -> Result<Option<Value>, String> {
        let op = field(req, "op", "predict", Value::as_str, "a string")?;
        let scheme = field(req, "scheme", "quanpin", Value::as_str, "a string")?;
        let active = self.engine(scheme);
        let reply = match op {
            "ping" | "status" => {
                let sleeping = active.lock().unwrap().sleeping();
                let loaded = self
                    .chiboard
                    .as_ref()
                    .is_some_and(|engine| !engine.lock().unwrap().sleeping());
                json!({"ok": true, "sleeping": sleeping, "chiboard_loaded": loaded, "rss_mb": rss_mb()})
            }
            "warmup" => {
                let mut engine = active.lock().unwrap();
                let ok = engine.wake();
                let mut value =
                    json!({"ok": ok, "sleeping": engine.sleeping(), "rss_mb": rss_mb()});
                if !ok {
                    value["error"] = "Failed to wake model".into();
                }
                value
            }
            "sleep" | "clear_cache" => {
                for engine in std::iter::once(&self.main).chain(self.chiboard.as_ref()) {
                    let mut engine = engine.lock().unwrap();
                    if op == "sleep" {
                        engine.sleep();
                    } else {
                        engine.clear_cache();
                    }
                }
                if op == "sleep" {
                    json!({"ok": true, "sleeping": self.main.lock().unwrap().sleeping(), "rss_mb": rss_mb()})
                } else {
                    json!({"ok": true})
                }
            }
            "predict" => {
                let generation = self.latest.fetch_add(1, Ordering::Relaxed).wrapping_add(1);
                let options = predict_options(req, scheme)?;
                let result = active.lock().unwrap().predict(&options, &|| {
                    self.latest.load(Ordering::Relaxed) != generation || disconnected()
                });
                if result.error.as_deref() == Some("cancelled") && disconnected() {
                    return Ok(None);
                }
                json!(result)
            }
            _ => error(format!("Unknown op: {op}")),
        };
        Ok(Some(reply))
    }
}

fn error(message: impl Into<String>) -> Value {
    json!({"ok": false, "error": message.into()})
}

pub fn rss_mb() -> f64 {
    fs::read_to_string("/proc/self/status")
        .ok()
        .and_then(|status| {
            status.lines().find_map(|line| {
                line.strip_prefix("VmRSS:")?
                    .split_whitespace()
                    .next()?
                    .parse::<f64>()
                    .ok()
            })
        })
        .unwrap_or_default()
        / 1024.0
}

fn field<'a, T>(
    req: &'a Value,
    name: &str,
    default: T,
    read: impl FnOnce(&'a Value) -> Option<T>,
    expected: &str,
) -> Result<T, String> {
    match req.get(name) {
        None | Some(Value::Null) => Ok(default),
        Some(value) => read(value).ok_or_else(|| format!("Field '{name}' must be {expected}")),
    }
}

fn predict_options(req: &Value, scheme: &str) -> Result<Options, String> {
    let ctx = field(req, "ctx", "", Value::as_str, "a string")?;
    let py = field(req, "py", "", Value::as_str, "a string")?;
    let top_k = field(
        req,
        "top_k",
        5,
        |v| {
            v.as_i64()
                .map(|n| n as i32)
                .or_else(|| v.as_u64().map(|n| n as i32))
        },
        "an integer",
    )?;
    let hybrid = field(req, "hybrid", true, Value::as_bool, "a boolean")?;
    let typo_tolerant = field(req, "typo_tolerant", true, Value::as_bool, "a boolean")?;
    let typo_penalty = field(req, "typo_penalty", 1.0, Value::as_f64, "a number")?;
    let hints: Option<&Vec<Value>> = field(
        req,
        "hint_candidates",
        None,
        |v| v.as_array().map(Some),
        "an array of strings",
    )?;
    Ok(Options {
        ctx: utf8_tail(ctx, 140).into(),
        py: py.into(),
        scheme: scheme.into(),
        top_k,
        hybrid,
        typo_tolerant,
        typo_penalty,
        hints: hints
            .into_iter()
            .flatten()
            .filter_map(Value::as_str)
            .filter(|s| !s.is_empty())
            .take(8)
            .map(str::to_owned)
            .collect(),
    })
}

#[cfg(unix)]
pub mod socket {
    use std::fs;
    use std::io::{self, Write};
    use std::os::fd::{AsRawFd, OwnedFd};
    use std::os::unix::{
        fs::PermissionsExt,
        net::{UnixListener, UnixStream},
    };
    use std::path::Path;
    use std::sync::{
        atomic::{AtomicBool, Ordering},
        Arc,
    };
    use std::thread;
    use std::time::{Duration, Instant};

    use socket2::{Domain, SockAddr, Socket, Type};

    use super::{Server, MAX_CLIENTS, MAX_LINE};

    fn connected(socket: &UnixStream) -> bool {
        let mut fd = libc::pollfd {
            fd: socket.as_raw_fd(),
            events: 0,
            revents: 0,
        };
        // poll borrows a single live descriptor and does not read or write its payload.
        let result = unsafe { libc::poll(&mut fd, 1, 0) };
        if result < 0 {
            return io::Error::last_os_error().kind() == io::ErrorKind::Interrupted;
        }
        fd.revents & (libc::POLLHUP | libc::POLLERR | libc::POLLNVAL) == 0
    }

    pub fn client(server: &Server, mut socket: UnixStream, stop: &AtomicBool) -> io::Result<()> {
        use std::io::{BufRead, BufReader, Read};
        let mut reader = BufReader::new(socket.try_clone()?);
        let mut line = Vec::new();
        while !stop.load(Ordering::Relaxed) {
            line.clear();
            if (&mut reader)
                .take(MAX_LINE as u64 + 1)
                .read_until(b'\n', &mut line)?
                == 0
            {
                break;
            }
            if line.len() > MAX_LINE {
                socket.write_all(
                    b"{\"ok\":false,\"error\":\"Request line exceeds maximum size\"}\n",
                )?;
                break;
            }
            if line.pop() != Some(b'\n') {
                break;
            }
            if line.last() == Some(&b'\r') {
                line.pop();
            }
            if line.is_empty() {
                continue;
            }
            if let Some(reply) = server.reply(&line, &|| {
                stop.load(Ordering::Relaxed) || !connected(&socket)
            }) {
                serde_json::to_writer(&mut socket, &reply)?;
                socket.write_all(b"\n")?;
            } else {
                break;
            }
        }
        Ok(())
    }

    pub fn serve(path: &Path, server: Arc<Server>, stop: Arc<AtomicBool>) -> io::Result<()> {
        if let Some(parent) = path.parent().filter(|p| !p.as_os_str().is_empty()) {
            fs::create_dir_all(parent)?;
        }
        let socket = Socket::new(Domain::UNIX, Type::STREAM, None)?;
        socket.bind(&SockAddr::unix(path)?)?;
        struct Cleanup<'a>(&'a Path);
        impl Drop for Cleanup<'_> {
            fn drop(&mut self) {
                let _ = fs::remove_file(self.0);
            }
        }
        let _cleanup = Cleanup(path);
        fs::set_permissions(path, fs::Permissions::from_mode(0o600))?;
        socket.listen(16)?;
        let listener = UnixListener::from(OwnedFd::from(socket));
        listener.set_nonblocking(true)?;
        let mut clients: Vec<(UnixStream, thread::JoinHandle<()>)> = Vec::new();
        let mut last_idle = Instant::now();
        let result = loop {
            if stop.load(Ordering::Relaxed) {
                break Ok(());
            }
            let mut i = 0;
            while i < clients.len() {
                if clients[i].1.is_finished() {
                    let _ = clients.swap_remove(i).1.join();
                } else {
                    i += 1;
                }
            }
            if last_idle.elapsed() >= Duration::from_secs(5) {
                server.maybe_sleep();
                last_idle = Instant::now();
            }
            match listener.accept() {
                Ok((mut socket, _)) if clients.len() == MAX_CLIENTS => {
                    let _ = socket.write_all(
                        b"{\"ok\":false,\"error\":\"Too many concurrent connections\"}\n",
                    );
                }
                Ok((socket, _)) => {
                    let Ok(shutdown) = socket.try_clone() else {
                        continue;
                    };
                    let (server, stop) = (Arc::clone(&server), Arc::clone(&stop));
                    if let Ok(worker) = thread::Builder::new().spawn(move || {
                        let _ = client(&server, socket, &stop);
                    }) {
                        clients.push((shutdown, worker));
                    }
                }
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => {
                    thread::sleep(Duration::from_millis(25))
                }
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => break Err(e),
            }
        };
        stop.store(true, Ordering::Relaxed);
        for (socket, _) in &clients {
            let _ = socket.shutdown(std::net::Shutdown::Both);
        }
        for (_, worker) in clients {
            let _ = worker.join();
        }
        result
    }
}
