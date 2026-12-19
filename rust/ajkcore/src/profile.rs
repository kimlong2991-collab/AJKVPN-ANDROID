//! What the Rust transports need to know about the selected server, and the device identity sent with every command.

use crate::json::Json;
use crate::net::{self, Bridge, Conn};
use crate::util::*;
use std::sync::{Mutex, OnceLock};

/// The server, as the Kotlin side resolved it (host header, server name and the proxy rules are decided there).
#[derive(Clone, Default)]
pub struct Profile {
    pub typ: String, // "ws" or "xhttp" for the Rust transports; anything else goes through Kotlin
    pub address: String,
    pub port: u16,
    pub path: String,
    pub host_header: String,
    pub secret: String,
    pub tls: bool,
    pub proxy: bool,
    pub bridge: Bridge,
}

impl Profile {
    pub fn from_json(j: &Json, bridge: Bridge) -> Profile {
        Profile {
            typ: j.str_or("type", "ws"),
            address: j.str_or("address", ""),
            port: j.int_or("port", 80).clamp(1, 65535) as u16,
            path: j.str_or("path", "/ajk"),
            host_header: j.str_or("hostHeader", ""),
            secret: j.str_or("secret", ""),
            tls: j.bool_or("tls", false),
            proxy: j.bool_or("proxy", false),
            bridge,
        }
    }

    pub fn is_ws(&self) -> bool {
        self.typ == "ws"
    }

    /// Raw connection to the server. Plain and direct: a socket of our own. TLS / HTTP proxy / payload: made by Kotlin
    /// (Android TLS, certificate pins, injector) and handed over. `ws_key` asks for the WebSocket handshake inside the payload.
    pub fn dial(&self, ws_key: Option<&str>) -> Res<net::Dialed> {
        if !self.tls && !self.proxy {
            let s = net::tcp_to_host(&self.address, self.port)?;
            return Ok(net::Dialed { conn: Conn::new(s)?, head: None, key: None });
        }
        self.bridge.dial(ws_key)
    }
}

// ---------------------------------------------------------------------- device identity

#[derive(Clone, Default)]
pub struct Device {
    pub id: String,
    pub name: String,
    pub attest: Option<[u8; 32]>,
    pub local_ip: String,
}

fn device_cell() -> &'static Mutex<Device> {
    static D: OnceLock<Mutex<Device>> = OnceLock::new();
    D.get_or_init(|| Mutex::new(Device::default()))
}

pub fn device() -> Device {
    lock(device_cell()).clone()
}

pub fn set_device(j: &Json) {
    let mut d = lock(device_cell());
    d.id = clean_id(&j.str_or("deviceId", ""));
    d.name = clean_name(&j.str_or("deviceName", ""));
    d.attest = unhex(&j.str_or("attest", "")).and_then(|b| b.try_into().ok());
    d.local_ip = j.str_or("localIp", "");
}

pub fn set_local_ip(ip: &str) {
    if !ip.is_empty() {
        lock(device_cell()).local_ip = ip.to_string();
    }
}

pub fn clean_id(v: &str) -> String {
    let t = v.trim();
    let ok = (8..=40).contains(&t.len()) && t.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'.' || c == b'_' || c == b'-');
    if ok {
        t.to_string()
    } else {
        String::new()
    }
}

pub fn clean_name(v: &str) -> String {
    let mut t: String = v.chars().filter(|c| *c as u32 >= 32 && *c as u32 != 127).collect();
    t = t.trim().to_string();
    while t.len() > 40 {
        t.pop();
    }
    t
}
