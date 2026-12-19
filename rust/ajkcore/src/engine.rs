//! One VPN session: configuration, the upstream (native AJK client or the Kotlin one), the TUN reader and the stack.

use crate::channel::Upstream;
use crate::client::{AjkClient, JavaUpstream};
use crate::json::{self, Json};
use crate::net::{self, Bridge};
use crate::netstack::Stack;
use crate::profile::{self, Profile};
use crate::util::*;
use std::fs::File;
use std::io::{Read, Write};
use std::os::fd::{BorrowedFd, FromRawFd, IntoRawFd};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;

pub const VERSION: &str = "1.4.0-rust";

struct Engine {
    cfg: Json,
    native: Option<Arc<AjkClient>>,
    up: Arc<dyn Upstream>,
    stack: Option<Arc<Stack>>,
    stop: Arc<AtomicBool>,
}

fn cell() -> &'static Mutex<Option<Engine>> {
    static E: OnceLock<Mutex<Option<Engine>>> = OnceLock::new();
    E.get_or_init(|| Mutex::new(None))
}

/// Parses the configuration and, for the native transports, checks the server end to end (blocking, up to 12 s).
pub fn start(cfg_text: &str) -> Res<()> {
    stop();
    let cfg = json::parse(cfg_text).ok_or_else(|| emsg("Bad VPN configuration"))?;
    profile::set_device(&cfg);
    let bridge = Bridge { port: cfg.int_or("bridgePort", 0).clamp(0, 65535) as u16, token: cfg.str_or("bridgeToken", "") };
    let native_mode = cfg.str_or("mode", "java") == "native";
    let (native, up): (Option<Arc<AjkClient>>, Arc<dyn Upstream>) = if native_mode {
        let p = Profile::from_json(cfg.get("profile"), bridge.clone());
        if p.typ != "ws" && p.typ != "xhttp" {
            return err("transport not supported by the Rust core");
        }
        let c = AjkClient::new(p, cfg.int_or("cc", 0) as i32);
        c.set_mux(cfg.bool_or("mux", true), cfg.int_or("muxSessions", 4).max(1) as usize);
        // never show "connected" for a dead server: auth + the server reaches the internet
        if let Err(e) = c.probe("1.1.1.1", 443, Duration::from_secs(12)) {
            c.shutdown();
            return Err(e);
        }
        (Some(c.clone()), Arc::new(c))
    } else {
        (None, Arc::new(JavaUpstream { bridge }))
    };
    *lock(cell()) = Some(Engine { cfg, native, up, stack: None, stop: Arc::new(AtomicBool::new(false)) });
    Ok(())
}

// ---------------------------------------------------------------------- TUN

#[repr(C)]
struct PollFd {
    fd: i32,
    events: i16,
    revents: i16,
}

#[cfg(target_os = "android")]
type Nfds = std::os::raw::c_uint;
#[cfg(not(target_os = "android"))]
type Nfds = std::os::raw::c_ulong;

extern "C" {
    fn poll(fds: *mut PollFd, n: Nfds, timeout: i32) -> i32;
}

/// Starts the data plane on the TUN file descriptor (the Kotlin side keeps owning its own descriptor).
pub fn attach_tun(fd: i32) -> Res<()> {
    let mut g = lock(cell());
    let e = g.as_mut().ok_or_else(|| emsg("VPN core not started"))?;
    if e.stack.is_some() {
        return err("already running");
    }
    if fd < 0 {
        return err("bad VPN interface");
    }
    let own = unsafe { BorrowedFd::borrow_raw(fd) }.try_clone_to_owned().map_err(|e| emsg(format!("VPN interface: {}", e)))?;
    let file = Arc::new(unsafe { File::from_raw_fd(own.into_raw_fd()) });
    let w = file.clone();
    let sink: crate::netstack::Sink = Box::new(move |b: &[u8]| {
        let _ = (&*w).write(b); // one packet per write; a full TUN queue drops it (it is IP)
    });
    let slow = e.cfg.bool_or("slowDns", false);
    let st = Stack::new(e.up.clone(), sink, slow);
    st.set_dns_cache(e.cfg.bool_or("dnsCache", true));
    st.set_allow_quic(e.cfg.bool_or("quic", false));
    st.set_max_flows(e.cfg.int_or("maxFlows", crate::netstack::DEFAULT_MAX_FLOWS as i64).max(16) as usize);
    e.stack = Some(st.clone());
    let stop = e.stop.clone();
    let dns = e.cfg.str_list("dns");
    if let Some(c) = &e.native {
        c.enable_pool(true); // ready connections: new flows skip TCP/TLS/WS setup
    }
    drop(g);
    st.warm_dns(&dns); // the DNS tunnel is open before the first lookup
    spawn("ajk-tun-read", move || {
        let mut buf = vec![0u8; 65536];
        let raw = {
            use std::os::fd::AsRawFd;
            file.as_raw_fd()
        };
        while !stop.load(Ordering::Relaxed) {
            let mut pf = PollFd { fd: raw, events: 1, revents: 0 };
            let r = unsafe { poll(&mut pf, 1, 400) };
            if r <= 0 {
                if r < 0 && std::io::Error::last_os_error().kind() != std::io::ErrorKind::Interrupted {
                    break;
                }
                continue;
            }
            if pf.revents & 0x38 != 0 && pf.revents & 1 == 0 {
                break; // POLLERR / POLLHUP / POLLNVAL: the interface is gone
            }
            match (&*file).read(&mut buf) {
                Ok(0) => break,
                Ok(n) => st.input(&buf[..n]),
                Err(e) if matches!(e.kind(), std::io::ErrorKind::Interrupted | std::io::ErrorKind::WouldBlock) => {}
                Err(_) => break,
            }
        }
    });
    Ok(())
}

pub fn stop() {
    let e = lock(cell()).take();
    if let Some(e) = e {
        e.stop.store(true, Ordering::Relaxed);
        if let Some(c) = &e.native {
            c.shutdown();
        }
        if let Some(s) = &e.stack {
            s.stop();
        }
    }
}

/// Another network / address (hard) or a callback that did not change the path (soft).
pub fn network_changed(hard: bool, local_ip: &str) {
    profile::set_local_ip(local_ip);
    let (c, s) = match lock(cell()).as_ref() {
        Some(e) => (e.native.clone(), e.stack.clone()),
        None => return,
    };
    if hard {
        net::forget_addresses();
        if let Some(c) = &c {
            c.reset();
        }
    }
    if let Some(s) = s {
        s.network_changed(hard);
    }
}

/// Same network back after a short drop: tunnels are pinged, only a dead one is replaced.
pub fn check_now() {
    if let Some(c) = lock(cell()).as_ref().and_then(|e| e.native.clone()) {
        c.check_now();
    }
}

/// "up down flows transport"
pub fn stats() -> String {
    match lock(cell()).as_ref() {
        Some(e) => {
            let (up, down, flows) = e
                .stack
                .as_ref()
                .map(|s| (s.bytes_up.load(Ordering::Relaxed), s.bytes_down.load(Ordering::Relaxed), s.active_flows()))
                .unwrap_or((0, 0, 0));
            let t = e.native.as_ref().map(|c| c.transport_in_use()).unwrap_or_else(|| "java".into());
            format!("{} {} {} {}", up, down, flows, t)
        }
        None => "0 0 0 -".into(),
    }
}
