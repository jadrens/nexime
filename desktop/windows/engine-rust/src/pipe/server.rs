use std::{
    ffi::c_void,
    fs::File,
    io,
    os::windows::io::AsRawHandle,
    sync::{
        atomic::{AtomicBool, Ordering},
        mpsc::{self, Receiver, RecvTimeoutError, SyncSender},
        Arc, Mutex,
    },
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};

use serde_json::{json, Value};

use crate::{pipeline::Engine, protocol::KeyReply};

use super::{
    dispatch::event_request, dispatch_command, serve_commands, JsonLines, PipeListener, PipeRole,
};

const POLL: Duration = Duration::from_millis(25);

#[link(name = "kernel32")]
extern "system" {
    fn CancelSynchronousIo(thread: *mut c_void) -> i32;
    fn FlushFileBuffers(handle: *mut c_void) -> i32;
    fn PeekNamedPipe(
        handle: *mut c_void,
        buffer: *mut c_void,
        size: u32,
        read: *mut u32,
        available: *mut u32,
        remaining: *mut u32,
    ) -> i32;
}

struct Shared {
    running: AtomicBool,
    engine: Mutex<Engine>,
    events: Mutex<Vec<SyncSender<Arc<Value>>>>,
    started: Instant,
}

impl Shared {
    fn running(&self) -> bool {
        self.running.load(Ordering::Acquire)
    }

    fn stop(&self) {
        self.running.store(false, Ordering::Release);
    }

    fn broadcast(&self, value: Value) {
        let value = Arc::new(value);
        self.events
            .lock()
            .unwrap()
            .retain(|tx| tx.try_send(value.clone()).is_ok());
    }
}

pub struct PipeServer {
    shared: Arc<Shared>,
    workers: Vec<JoinHandle<()>>,
}

impl PipeServer {
    pub fn start(session_id: u32, engine: Engine, updates: Receiver<KeyReply>) -> io::Result<Self> {
        let command = PipeListener::bind(PipeRole::Commands, session_id)?;
        let event = PipeListener::bind(PipeRole::Events, session_id)?;
        let shared = Arc::new(Shared {
            running: AtomicBool::new(true),
            engine: Mutex::new(engine),
            events: Mutex::new(Vec::new()),
            started: Instant::now(),
        });
        let workers = vec![
            accept_loop(
                shared.clone(),
                PipeRole::Commands,
                session_id,
                command,
                command_connection,
            ),
            accept_loop(
                shared.clone(),
                PipeRole::Events,
                session_id,
                event,
                event_connection,
            ),
            {
                let shared = shared.clone();
                thread::spawn(move || {
                    while shared.running() {
                        match updates.recv_timeout(POLL) {
                            Ok(reply) => shared.broadcast(reply.wire_message("state_update")),
                            Err(RecvTimeoutError::Timeout) => {}
                            Err(RecvTimeoutError::Disconnected) => break,
                        }
                    }
                })
            },
        ];
        Ok(Self { shared, workers })
    }

    pub fn is_running(&self) -> bool {
        self.shared.running()
    }

    pub fn broadcast_commit(&self, ic: &str, text: &str) {
        if !text.is_empty() {
            self.shared
                .broadcast(json!({"type": "commit", "ic": ic, "text": text}));
        }
    }

    pub fn stop(&mut self) {
        self.shared.stop();
        cancel_and_join(&mut self.workers);
    }
}

impl Drop for PipeServer {
    fn drop(&mut self) {
        self.stop();
    }
}

fn cancel_and_join(workers: &mut Vec<JoinHandle<()>>) {
    while !workers.is_empty() {
        for worker in workers.extract_if(.., |worker| worker.is_finished()) {
            let _ = worker.join();
        }
        for worker in workers.iter() {
            // JoinHandle owns a valid thread HANDLE until joined.
            unsafe { CancelSynchronousIo(worker.as_raw_handle()) };
        }
        if !workers.is_empty() {
            thread::park_timeout(POLL);
        }
    }
}

fn accept_loop(
    shared: Arc<Shared>,
    role: PipeRole,
    session: u32,
    first: PipeListener,
    handler: fn(&Shared, JsonLines<File>),
) -> JoinHandle<()> {
    thread::spawn(move || {
        let mut next = Ok(first);
        let mut connections: Vec<JoinHandle<()>> = Vec::new();
        while shared.running() {
            let Ok(stream) = next.and_then(PipeListener::accept) else {
                shared.stop();
                break;
            };
            for connection in connections.extract_if(.., |worker| worker.is_finished()) {
                let _ = connection.join();
            }
            if shared.running() && connections.len() < 64 {
                let shared = shared.clone();
                connections.push(thread::spawn(move || handler(&shared, stream)));
            }
            next = PipeListener::bind(role, session);
        }
        cancel_and_join(&mut connections);
    })
}

fn command_connection(shared: &Shared, mut stream: JsonLines<File>) {
    let result = serve_commands(&mut stream, |line| {
        if !shared.running() {
            return (
                json!({"type": "error", "ok": false, "error": "stopping"}),
                true,
            );
        }
        let now = shared
            .started
            .elapsed()
            .as_millis()
            .try_into()
            .unwrap_or(u64::MAX);
        dispatch_command(&mut shared.engine.lock().unwrap(), line, now)
    });
    if matches!(result, Ok(true)) {
        // Windows may discard unread pipe bytes on closing; let the client consume the ack.
        unsafe { FlushFileBuffers(stream.0.get_ref().as_raw_handle()) };
        shared.stop();
    }
}

fn event_connection(shared: &Shared, mut stream: JsonLines<File>) {
    if !matches!(event_request(&mut stream), Ok(true)) {
        return;
    }
    let (tx, rx) = mpsc::sync_channel(32);
    shared.events.lock().unwrap().push(tx);
    if stream.write(&json!({"type": "subscribed"})).is_err() {
        return;
    }
    while shared.running() {
        match rx.recv_timeout(POLL) {
            Ok(event) => {
                if stream.write(event.as_ref()).is_err() {
                    break;
                }
            }
            Err(RecvTimeoutError::Timeout) => {
                let null = std::ptr::null_mut();
                // No output buffers are needed to detect a disconnected reader.
                if unsafe {
                    PeekNamedPipe(
                        stream.0.get_ref().as_raw_handle(),
                        null,
                        0,
                        std::ptr::null_mut(),
                        std::ptr::null_mut(),
                        std::ptr::null_mut(),
                    )
                } == 0
                {
                    break;
                }
            }
            Err(RecvTimeoutError::Disconnected) => break,
        }
    }
}
