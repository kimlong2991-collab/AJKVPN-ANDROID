//! Upstreams: the native AJK client (WebSocket / XHTTP, warm pool, mux) and the Kotlin one (every other transport,
//! reached through the bridge).

use crate::channel::*;
use crate::mux::{self, MuxTcp, MuxUdp, Pool};
use crate::net::{Bridge, Conn};
use crate::profile::Profile;
use crate::util::*;
use crate::ws::{self, WsStream};
use crate::xhttp::XhttpStream;
use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

const POOL_TTL: f64 = 6.0; // the server drops an idle un-authenticated socket after 15 s
const POOL_TARGET: usize = 2;
const POOL_ACTIVE: f64 = 120.0; // keep the pool topped up while a flow was opened in the last 2 minutes

struct Warm {
    s: Arc<dyn Stream>,
    at: f64,
}

#[derive(Default)]
struct PoolSt {
    pool: VecDeque<Warm>,
    filling: usize,
    no_fill_until: f64,
    on: bool,
    last_use: f64,
    keeper: bool,
}

/// Opens tunnels to an AJK server over WebSocket / XHTTP. Thread-safe.
pub struct AjkClient {
    p: Profile,
    ws_refused: AtomicBool,
    cc: i32,
    st: Mutex<PoolSt>,
    mux: Mutex<Option<Arc<Pool>>>,
    /// Game / voice UDP gets its own mux tunnel: on the shared one a download in another app sat in front of every game
    /// packet (lag spikes, "reconnecting"). DNS (53) and QUIC (443) stay on the shared tunnels.
    game: Mutex<Option<Arc<Pool>>>,
    stopped: AtomicBool,
}

impl AjkClient {
    pub fn new(p: Profile, cc: i32) -> Arc<AjkClient> {
        Arc::new(AjkClient {
            p,
            ws_refused: AtomicBool::new(false),
            cc: if (1..=4).contains(&cc) { cc } else { 0 }, // 1 BBR, 2 CUBIC, 3 BBR v2, 4 BBR v3
            st: Mutex::new(PoolSt::default()),
            mux: Mutex::new(None),
            game: Mutex::new(None),
            stopped: AtomicBool::new(false),
        })
    }

    fn mux_pool(&self) -> Option<Arc<Pool>> {
        lock(&self.mux).clone().filter(|m| !m.unsupported())
    }

    fn game_pool(&self) -> Option<Arc<Pool>> {
        lock(&self.game).clone().filter(|m| !m.unsupported())
    }

    pub fn set_mux(self: &Arc<Self>, on: bool, sessions: usize) {
        let mut m = lock(&self.mux);
        if !on {
            if let Some(o) = m.take() {
                o.close();
            }
            if let Some(o) = lock(&self.game).take() {
                o.close();
            }
            return;
        }
        if let Some(o) = m.as_ref() {
            o.set_max(sessions);
            return;
        }
        let w = Arc::downgrade(self);
        let dial: Arc<dyn Fn() -> Res<Arc<mux::Session>> + Send + Sync> =
            Arc::new(move || w.upgrade().ok_or_else(|| emsg("closed"))?.dial_mux());
        *m = Some(Pool::new(sessions, 8.0, dial.clone()));
        *lock(&self.game) = Some(Pool::new(1, 8.0, dial));
    }

    pub fn mux_active(&self) -> bool {
        self.mux_pool().is_some()
    }

    fn dial_mux(&self) -> Res<Arc<mux::Session>> {
        let s = self.open_stream()?;
        let c = encode_command(CMD_MUX, "0.0.0.0", 0, self.cc)?;
        mux::Session::open(s, &self.p.secret, &c, Duration::from_secs(10))
    }

    // ------------------------------------------------------------------ warm pool

    pub fn enable_pool(self: &Arc<Self>, on: bool) {
        if on {
            if let Some(m) = self.mux_pool() {
                m.warm(); // the first mux tunnels are ready before the first app connection / game packet
            }
            if let Some(g) = self.game_pool() {
                g.warm();
            }
        }
        let start_keeper = {
            let mut s = lock(&self.st);
            s.on = on;
            if on {
                s.last_use = now_s();
            }
            let k = on && !s.keeper;
            if k {
                s.keeper = true;
            }
            k
        };
        if start_keeper {
            let w = Arc::downgrade(self);
            spawn("ajk-pool-keeper", move || loop {
                std::thread::sleep(Duration::from_secs(2));
                let Some(c) = w.upgrade() else { return };
                if c.stopped.load(Ordering::Relaxed) {
                    return;
                }
                let (on, used) = {
                    let s = lock(&c.st);
                    (s.on, s.last_use)
                };
                if on {
                    c.purge_expired();
                    if now_s() - used < POOL_ACTIVE {
                        c.refill();
                    }
                }
            });
        }
        if on {
            self.refill();
        } else {
            self.close_pool();
        }
    }

    fn poolable(&self) -> bool {
        if self.mux_active() {
            return false; // mux keeps its own warm tunnels
        }
        self.p.typ == "xhttp" || self.p.is_ws()
    }

    fn open_warm(&self) -> Res<Arc<dyn Stream>> {
        if self.p.is_ws() && !self.ws_refused.load(Ordering::Relaxed) {
            return Ok(Arc::new(WsStream::open(&self.p)?));
        }
        let x = XhttpStream::new(&self.p);
        if !x.await_ready(Duration::from_secs(8)) {
            x.close();
            return err("xhttp warm-up timed out");
        }
        Ok(Arc::new(x))
    }

    fn purge_expired(&self) {
        let t = now_s();
        let mut dead = Vec::new();
        {
            let mut s = lock(&self.st);
            s.pool.retain(|w| {
                let ok = t - w.at <= POOL_TTL && w.s.alive();
                if !ok {
                    dead.push(w.s.clone());
                }
                ok
            });
        }
        for s in dead {
            s.close();
        }
    }

    fn close_pool(&self) {
        let all: Vec<Warm> = lock(&self.st).pool.drain(..).collect();
        for w in all {
            w.s.close();
        }
    }

    fn take_warm(self: &Arc<Self>) -> Option<Arc<dyn Stream>> {
        let t = now_s();
        let mut got = None;
        let mut stale = Vec::new();
        {
            let mut s = lock(&self.st);
            s.last_use = t;
            while let Some(w) = s.pool.pop_front() {
                if t - w.at <= POOL_TTL && w.s.alive() {
                    got = Some(w.s);
                    break;
                }
                stale.push(w.s);
            }
        }
        for s in stale {
            s.close();
        }
        self.refill();
        got
    }

    fn refill(self: &Arc<Self>) {
        if self.stopped.load(Ordering::Relaxed) || !self.poolable() {
            return;
        }
        let n = {
            let mut s = lock(&self.st);
            if !s.on || now_s() < s.no_fill_until {
                return;
            }
            let n = POOL_TARGET.saturating_sub(s.pool.len() + s.filling);
            s.filling += n;
            n
        };
        for _ in 0..n {
            let me = self.clone();
            spawn("ajk-warm", move || {
                let r = me.open_warm();
                if let Err(e) = &r {
                    if ws::is_upgrade_refused(e) && !me.p.proxy {
                        me.ws_refused.store(true, Ordering::Relaxed);
                    } else {
                        lock(&me.st).no_fill_until = now_s() + 5.0;
                    }
                }
                let extra = {
                    let mut s = lock(&me.st);
                    s.filling -= 1;
                    match r {
                        Ok(st) if s.on && !me.stopped.load(Ordering::Relaxed) => {
                            s.pool.push_back(Warm { s: st, at: now_s() });
                            None
                        }
                        Ok(st) => Some(st),
                        Err(_) => None,
                    }
                };
                if let Some(s) = extra {
                    s.close();
                }
            });
        }
    }

    // ------------------------------------------------------------------ connections

    /// Network changed: warm sockets, mux tunnels and cached server addresses belong to the old path.
    pub fn reset(self: &Arc<Self>) {
        if let Some(m) = lock(&self.mux).clone() {
            m.kill_all("network changed"); // streams on it fail now: apps reconnect at once
        }
        if let Some(g) = lock(&self.game).clone() {
            g.kill_all("network changed");
        }
        self.close_pool();
        crate::net::forget_addresses();
        let on = {
            let mut s = lock(&self.st);
            s.no_fill_until = 0.0;
            s.last_use = now_s();
            s.on
        };
        if on {
            self.refill();
            if let Some(m) = self.mux_pool() {
                m.warm();
            }
            if let Some(g) = self.game_pool() {
                g.warm();
            }
        }
    }

    /// Same network back after a short drop: tunnels are pinged, only a dead one is replaced.
    pub fn check_now(&self) {
        if let Some(m) = self.mux_pool() {
            m.check_now();
        }
        if let Some(g) = self.game_pool() {
            g.check_now();
        }
    }

    pub fn shutdown(&self) {
        self.stopped.store(true, Ordering::Relaxed);
        lock(&self.st).on = false;
        if let Some(m) = lock(&self.mux).take() {
            m.close();
        }
        if let Some(g) = lock(&self.game).take() {
            g.close();
        }
        self.close_pool();
    }

    fn open_stream(&self) -> Res<Arc<dyn Stream>> {
        if self.p.typ == "xhttp" {
            return Ok(Arc::new(XhttpStream::new(&self.p)));
        }
        if self.p.is_ws() && !self.ws_refused.load(Ordering::Relaxed) {
            match WsStream::open(&self.p) {
                Ok(w) => return Ok(Arc::new(w)),
                Err(e) if ws::is_upgrade_refused(&e) && !self.p.proxy => {
                    self.ws_refused.store(true, Ordering::Relaxed); // same server / path also speaks XHTTP
                }
                Err(e) => return Err(e), // proxy mode is WS only: no XHTTP fallback
            }
        }
        Ok(Arc::new(XhttpStream::new(&self.p)))
    }

    fn begin(self: &Arc<Self>, cmd: u8, host: &str, port: u16) -> Res<AjkChannel> {
        let c = encode_command(cmd, host, port, self.cc)?;
        if lock(&self.st).on {
            if let Some(w) = self.take_warm() {
                let ch = AjkChannel::client(w.clone(), &self.p.secret);
                if ch.send(&c).is_ok() {
                    return Ok(ch);
                }
                w.close(); // went stale while idle: fall through to a fresh one
            }
        }
        let s = self.open_stream()?;
        let ch = AjkChannel::client(s.clone(), &self.p.secret);
        if let Err(e) = ch.send(&c) {
            s.close();
            return Err(e);
        }
        Ok(ch)
    }

    pub fn transport_in_use(&self) -> String {
        let t = if self.p.is_ws() && !self.ws_refused.load(Ordering::Relaxed) { "ws" } else { "xhttp" };
        if self.mux_active() {
            format!("{}+mux", t)
        } else {
            t.to_string()
        }
    }

    /// End-to-end check: connects, authenticates and asks the server to reach host:port. Returns milliseconds.
    pub fn probe(self: &Arc<Self>, host: &str, port: u16, timeout: Duration) -> Res<u64> {
        let t0 = now_s();
        let (tx, rx) = std::sync::mpsc::channel();
        let holder: Arc<Mutex<Option<Arc<dyn TcpTun>>>> = Arc::new(Mutex::new(None));
        let late = Arc::new(AtomicBool::new(false));
        {
            let (me, h, host, l) = (self.clone(), holder.clone(), host.to_string(), late.clone());
            spawn("ajk-probe", move || {
                let r = (|| {
                    let t = me.open_tcp(&host, port)?;
                    *lock(&h) = Some(t.clone());
                    if l.load(Ordering::Relaxed) {
                        t.close();
                        return err("late");
                    }
                    let r = t.await_connected();
                    t.close();
                    r
                })();
                let _ = tx.send(r);
            });
        }
        let r = rx.recv_timeout(timeout);
        late.store(true, Ordering::Relaxed);
        if let Some(t) = lock(&holder).take() {
            t.close();
        }
        match r {
            Ok(Ok(())) => Ok(((now_s() - t0) * 1000.0) as u64),
            Ok(Err(Error::Eof)) => err("Server closed the connection (wrong secret, path, or phone clock?)"),
            Ok(Err(e)) => Err(e),
            Err(_) => err("Server did not answer in time"),
        }
    }
}

impl Upstream for Arc<AjkClient> {
    fn open_tcp(&self, host: &str, port: u16) -> Res<Arc<dyn TcpTun>> {
        if let Some(m) = self.mux_pool() {
            if let Ok(st) = m.open(false, host, port) {
                return Ok(Arc::new(MuxTcp(st)));
            }
            // no mux session right now (or an older server): one tunnel for this connection
        }
        Ok(Arc::new(ChanTcp::new(self.begin(CMD_TCP, host, port)?)))
    }

    fn open_udp(&self, host: &str, port: u16) -> Res<Arc<dyn UdpTun>> {
        let game = port != 53 && port != 443;
        if game {
            if let Some(g) = self.game_pool() {
                if let Ok(st) = g.open(true, host, port) {
                    return Ok(Arc::new(MuxUdp(st)));
                }
            }
        }
        if let Some(m) = self.mux_pool() {
            if let Ok(st) = m.open(true, host, port) {
                return Ok(Arc::new(MuxUdp(st)));
            }
        }
        Ok(Arc::new(ChanUdp::new(self.begin(CMD_UDP, host, port)?)))
    }
}

// ============================================================================================================ Kotlin upstream

/// Every flow opened by the Kotlin client (V2RAY, gRPC, HTTPUpgrade, SOCKS5, DNS / DNS2, VDNS ...) through the bridge.
pub struct JavaUpstream {
    pub bridge: Bridge,
}

pub struct BridgeTcp {
    c: Conn,
}

impl TcpTun for BridgeTcp {
    fn write(&self, b: &[u8]) -> Res<()> {
        self.c.send(b)
    }
    fn shutdown_output(&self) -> Res<()> {
        self.c.shutdown_output();
        Ok(())
    }
    fn await_connected(&self) -> Res<()> {
        Ok(())
    }
    fn read(&self) -> Res<Option<Vec<u8>>> {
        match self.c.read_some(MAX_PAYLOAD) {
            Ok(d) => Ok(Some(d)),
            Err(Error::Eof) => Ok(None),
            Err(e) => Err(e),
        }
    }
    fn close(&self) {
        self.c.close()
    }
}

/// Datagrams on the bridge are framed: length(2, BE) | data.
pub struct BridgeUdp {
    c: Conn,
}

impl UdpTun for BridgeUdp {
    fn send(&self, d: &[u8]) -> Res<()> {
        if d.is_empty() || d.len() > 65535 {
            return Ok(());
        }
        let mut f = Vec::with_capacity(d.len() + 2);
        f.extend_from_slice(&(d.len() as u16).to_be_bytes());
        f.extend_from_slice(d);
        self.c.send(&f)
    }
    fn recv(&self) -> Res<Option<Vec<u8>>> {
        let h = match self.c.read_full(2) {
            Ok(h) => h,
            Err(Error::Eof) => return Ok(None),
            Err(e) => return Err(e),
        };
        let n = u16be(&h, 0);
        match self.c.read_full(n) {
            Ok(d) => Ok(Some(d)),
            Err(Error::Eof) => Ok(None),
            Err(e) => Err(e),
        }
    }
    fn close(&self) {
        self.c.close()
    }
}

impl Upstream for JavaUpstream {
    fn open_tcp(&self, host: &str, port: u16) -> Res<Arc<dyn TcpTun>> {
        let (s, _) = self.bridge.request(&format!("TCP {} {}", host, port), 60.0)?;
        Ok(Arc::new(BridgeTcp { c: Conn::new(s)? }))
    }

    fn open_udp(&self, host: &str, port: u16) -> Res<Arc<dyn UdpTun>> {
        let (s, _) = self.bridge.request(&format!("UDP {} {}", host, port), 60.0)?;
        Ok(Arc::new(BridgeUdp { c: Conn::new(s)? }))
    }
}
