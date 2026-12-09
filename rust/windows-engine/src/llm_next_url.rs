use std::net::Ipv4Addr;

use crate::common::ascii_whitespace;

fn private_ipv4(ip: Ipv4Addr) -> bool {
    matches!(
        ip.octets(),
        [127 | 10, ..] | [172, 16..=31, ..] | [192, 168, ..] | [169, 254, ..] | [100, 64..=127, ..]
    )
}

fn hex_part(part: &str) -> Option<u16> {
    (!part.is_empty() && part.len() <= 4)
        .then(|| u16::from_str_radix(part, 16).ok())
        .flatten()
}

fn local_host(host: &str) -> bool {
    let host = host.strip_suffix('.').unwrap_or(host);
    if host == "localhost"
        || [".localhost", ".local", ".lan", ".internal", ".home"]
            .iter()
            .any(|suffix| host.ends_with(suffix))
    {
        return true;
    }
    if let Ok(ip) = host.parse() {
        return private_ipv4(ip);
    }
    if matches!(host, "::1" | "0:0:0:0:0:0:0:1") {
        return true;
    }
    if let Some(mapped) = host.strip_prefix("::ffff:") {
        if let Ok(ip) = mapped.parse() {
            return private_ipv4(ip);
        }
        if let Some((hi, lo)) = mapped.split_once(':') {
            if let Some((hi, lo)) = hex_part(hi).zip(hex_part(lo)) {
                return private_ipv4(Ipv4Addr::from((u32::from(hi) << 16) | u32::from(lo)));
            }
        }
    }
    host.split_once(':')
        .and_then(|(first, _)| hex_part(first))
        .is_some_and(|first| first & 0xfe00 == 0xfc00 || first & 0xffc0 == 0xfe80)
}

pub fn normalize_chat_completions_url(raw_url: &str) -> Option<String> {
    let url = raw_url.trim_matches(ascii_whitespace);
    if url.bytes().any(|b| b <= 0x20 || b == 0x7f) {
        return None;
    }
    let (scheme, rest) = url.split_once("://")?;
    let scheme = scheme.to_ascii_lowercase();
    let default_port = match scheme.as_str() {
        "http" => 80,
        "https" => 443,
        _ => return None,
    };
    let rest = rest.split('#').next()?;
    let (authority, path_query) = rest.split_at(rest.find(['/', '?']).unwrap_or(rest.len()));
    let (host, port, ipv6) = if let Some(rest) = authority.strip_prefix('[') {
        let (host, tail) = rest.split_once(']')?;
        let port = if tail.is_empty() {
            None
        } else {
            Some(tail.strip_prefix(':')?)
        };
        (host, port, true)
    } else if let Some((host, port)) = authority.rsplit_once(':') {
        (host, Some(port), false)
    } else {
        (authority, None, false)
    };
    let host = host.to_ascii_lowercase();
    if host.is_empty()
        || !host.bytes().all(|b| {
            b.is_ascii_lowercase()
                || b.is_ascii_digit()
                || matches!(b, b'.' | b'-')
                || (ipv6 && b == b':')
        })
        || (scheme == "http" && !local_host(&host))
    {
        return None;
    }
    let port = match port {
        Some(port) if port.bytes().all(|b| b.is_ascii_digit()) => {
            port.parse::<u16>().ok().filter(|&port| port > 0)?
        }
        Some(_) => return None,
        None => default_port,
    };
    let (path, query) = path_query.split_at(path_query.find('?').unwrap_or(path_query.len()));
    let path = path.trim_end_matches('/');
    let mut url = if ipv6 {
        format!("{scheme}://[{host}]")
    } else {
        format!("{scheme}://{host}")
    };
    if port != default_port {
        url.push(':');
        url.push_str(&port.to_string());
    }
    if path.is_empty() {
        url.push_str("/v1/chat/completions");
    } else {
        url.push_str(path);
        if !path.ends_with("/chat/completions") {
            url.push_str("/chat/completions");
        }
    }
    url.push_str(query);
    Some(url)
}
