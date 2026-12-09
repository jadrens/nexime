use std::io::{self, Read, Write};

use serde_json::{json, Value};

use crate::{pipeline::Engine, protocol::KeyEventRequest};

use super::JsonLines;

pub fn dispatch_command(engine: &mut Engine, line: &str, now_ms: u64) -> (Value, bool) {
    let Ok(message) = serde_json::from_str::<Value>(line) else {
        return (error("invalid_json"), false);
    };
    if !message.is_object() {
        return (error("invalid_json"), false);
    }
    let ic = message["ic"].as_str().unwrap_or("");
    let reply = match message["type"].as_str().unwrap_or("") {
        "ping" => json!({"type": "pong", "ok": true}),
        "status" => engine.status(),
        "key_event" => {
            let Ok(request) = serde_json::from_value::<KeyEventRequest>(message) else {
                return (error("invalid_key_event"), false);
            };
            engine
                .handle_key(&request, now_ms)
                .wire_message("key_reply")
        }
        "reset" => {
            let reason = message["reason"].as_str().unwrap_or("reset");
            let commit = engine.reset_for(ic, reason);
            json!({"type": "ack", "ok": true, "commit": commit})
        }
        "select_candidate" => {
            let index = ["globalIndex", "global_index", "index"]
                .into_iter()
                .find_map(|key| message.get(key))
                .map_or(0, |index| {
                    index
                        .as_u64()
                        .and_then(|i| usize::try_from(i).ok())
                        .unwrap_or(usize::MAX)
                });
            engine
                .select_candidate(ic, index, message["asyncId"].as_str().unwrap_or(""))
                .wire_message("key_reply")
        }
        "set_schema" => {
            let id = message["schemaId"]
                .as_str()
                .or_else(|| message["schema_id"].as_str())
                .unwrap_or("");
            json!({"type": "ack", "ok": true, "schemaId": engine.set_schema(id)})
        }
        "toggle_mode" => json!({"type": "ack", "ok": true, "subMode": engine.toggle_mode()}),
        "quit" => return (json!({"type": "ack", "ok": true}), true),
        other => {
            json!({"type": "error", "ok": false, "error": "unknown_command", "command": other})
        }
    };
    (reply, false)
}

fn error(code: &str) -> Value {
    json!({"type": "error", "ok": false, "error": code})
}

pub fn subscribe_events<T: Read + Write>(stream: &mut JsonLines<T>) -> io::Result<bool> {
    let subscribed = event_request(stream)?;
    if subscribed {
        stream.write(&json!({"type": "subscribed"}))?;
    }
    Ok(subscribed)
}

pub(super) fn event_request<T: Read + Write>(stream: &mut JsonLines<T>) -> io::Result<bool> {
    Ok(stream
        .read()?
        .and_then(|line| serde_json::from_str::<Value>(&line).ok())
        .is_some_and(|value| value["type"] == "subscribe_events"))
}

pub fn serve_commands<T: Read + Write>(
    stream: &mut JsonLines<T>,
    mut dispatch: impl FnMut(&str) -> (Value, bool),
) -> io::Result<bool> {
    while let Some(line) = stream.read()? {
        if line.is_empty() {
            continue;
        }
        let (reply, quit) = dispatch(&line);
        stream.write(&reply)?;
        if quit {
            return Ok(true);
        }
    }
    Ok(false)
}
