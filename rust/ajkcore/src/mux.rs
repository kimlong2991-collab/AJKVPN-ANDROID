//! AJK-MUX: many app connections (XTCP) and UDP associations (XUDP) inside a few long-lived AJK tunnels. A new connection
//! starts with zero handshakes, and a tunnel that dies (network switch, NAT timeout) is noticed within seconds by ping,
//! so every stream on it fails at once and the apps reconnect.
//!
//! Inside one AJK channel opened with command 3 (the server answers [0]), one frame per AJK message:
//!   type(1) | stream id(4, BE) | body
//!   1 OPEN_TCP / 2 OPEN_UDP  body = port(2) host_len(1) host, answered by 9 OK status(1)
//!   3 DATA  4 FIN  5 RST  6 WND credit(4)  7 PING 8 bytes -> 8 PONG same bytes
//! Flow control: each side may have WINDOW bytes of one TCP stream unacknowledged (same constant as the server's mux.rs).

use crate::channel::*;
use crate::util::*;
use std::collections::{HashMap, VecDeque};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc, Arc, Condvar, Mutex, Weak};
use std::time::{Duration, Instant};

const OPEN_TCP: u8 = 1;
const OPEN_UDP: u8 = 2;
const DATA: u8 = 3;
const FIN: u8 = 4;
const RST: u8 = 5;
const WND: u8 = 6;
const PING: u8 = 7;
const PONG: u8 = 8;
const OK: u8 = 9;
const WINDOW: usize = 1024 * 1024;
const HDR: usize = 5;
const MAX_DATA: usize = MAX_PAYLOAD - HDR;
const UDP_QUEUE: usize = 512;

pub const UNSUPPORTED: &str = "mux unsupported";

pub fn is_unsupported(e: &Error) -> bool {
    matches!(e, Error::Msg(m) if m == UNSUPPORTED)
}

fn open_body(host: &str, port: u16) -> Res<Vec<u8>> {
    let h = host.as_bytes();
    if h.is_empty() || h.len() > 255 {
        return err("bad host");
    }
    let mut b = vec![(port >> 8) as u8, port as u8, h.len() as u8];
    b.extend_from_slice(h);
    Ok(b)
}

// ============================================================================================================ session

struct SesSt {
    streams: HashMap<u32, Arc<MStream>>,
    next_id: u32,
    dead: bool,
    why: String,
    last_rx: f64,
    last_tx: f64,
    ping_at: f64,
    pong_wait: HashMap<u64, mpsc::Sender<Res<()>>>,
}

pub struct Session {
    ch: AjkChannel,
    st: Mutex<SesSt>,
}

impl Session {
    /// Authenticates a session over `s`. Fails with UNSUPPORTED when the server closed it without an answer.
    pub fn open(s: Arc<dyn Stream>, secret: &str, command: &[u8], timeout: Duration) -> Res<Arc<Session>> {
        let ch = AjkChannel::client(s.clone(), secret);
        if let Err(e) = ch.send(command) {
            ch.close();
            return Err(e);
        }
        // watchdog: a server that never answers is cut after `timeout`
        let answered = Arc::new(AtomicBool::new(false));
        let timed_out = Arc::new(AtomicBool::new(false));
        {
            let (a, t, s2) = (answered.clone(), timed_out.clone(), s.clone());
            spawn("ajk-mux-dog", move || {
                let end = Instant::now() + timeout;
                while Instant::now() < end {
                    if a.load(Ordering::Relaxed) {
                        return;
                    }
                    std::thread::sleep(Duration::from_millis(50));
                }
                if !a.load(Ordering::Relaxed) {
                    t.store(true, Ordering::Relaxed);
                    s2.close();
                }
            });
        }
        let r = ch.recv();
        answered.store(true, Ordering::Relaxed);
        let st = match r {
            Ok(v) => v,
            Err(_) => {
                ch.close();
                if timed_out.load(Ordering::Relaxed) {
                    return err("mux handshake timed out");
                }
                return err(UNSUPPORTED); // closed without an answer: no MUX command on this server
            }
        };
        if st.len() != 1 || st[0] != 0 {
            ch.close();
            return err(UNSUPPORTED);
        }
        let t = now_s();
        let ses = Arc::new(Session {
            ch,
            st: Mutex::new(SesSt {
                streams: HashMap::new(),
                next_id: 0,
                dead: false,
                why: "mux session closed".into(),
                last_rx: t,
                last_tx: t,
                ping_at: 0.0,
                pong_wait: HashMap::new(),
            }),
        });
        let r = ses.clone();
        spawn("ajk-mux-read", move || r.read_loop());
        Ok(ses)
    }

    pub fn alive(&self) -> bool {
        !lock(&self.st).dead
    }

    pub fn active(&self) -> usize {
        lock(&self.st).streams.len()
    }

    fn reason(&self) -> String {
        lock(&self.st).why.clone()
    }

    /// Every stream on the session fails at once so the apps reconnect right away.
    pub fn kill(&self, why: &str) {
        let (all, pw) = {
            let mut s = lock(&self.st);
            if s.dead {
                return;
            }
            s.dead = true;
            s.why = why.to_string();
            (std::mem::take(&mut s.streams), std::mem::take(&mut s.pong_wait))
        };
        self.ch.close();
        for (_, m) in all {
            m.lost();
        }
        for (_, c) in pw {
            let _ = c.send(err(why));
        }
    }

    fn send(&self, typ: u8, sid: u32, body: &[u8]) -> Res<()> {
        {
            let s = lock(&self.st);
            if s.dead {
                return Err(emsg(s.why.clone()));
            }
        }
        let mut f = Vec::with_capacity(HDR + body.len());
        f.push(typ);
        f.extend_from_slice(&sid.to_be_bytes());
        f.extend_from_slice(body);
        if let Err(e) = self.ch.send(&f) {
            self.kill(&format!("mux session lost ({})", e));
            return Err(e);
        }
        lock(&self.st).last_tx = now_s();
        Ok(())
    }

    /// Keepalive ping (the answer is not awaited: any frame clears ping_at).
    pub fn ping(self: &Arc<Self>) {
        {
            let mut s = lock(&self.st);
            if s.dead || s.ping_at != 0.0 {
                return;
            }
            s.ping_at = now_s();
        }
        let me = self.clone();
        let v = (now_s() * 1e9) as u64;
        spawn("ajk-mux-ping", move || {
            let _ = me.send(PING, 0, &v.to_be_bytes());
        });
    }

    /// One round trip on the open session (PING -> PONG), in ms: what a speed test calls "ping".
    pub fn rtt(&self, timeout: Duration) -> Res<f64> {
        let v = (now_s() * 1e9) as u64 + 1 + rand_below(1000) as u64;
        let (tx, rx) = mpsc::channel();
        {
            let mut s = lock(&self.st);
            if s.dead {
                return Err(emsg(s.why.clone()));
            }
            s.pong_wait.insert(v, tx);
        }
        let t0 = now_s();
        self.send(PING, 0, &v.to_be_bytes())?;
        match rx.recv_timeout(timeout) {
            Ok(Ok(())) => Ok((now_s() - t0) * 1000.0),
            Ok(Err(e)) => Err(e),
            Err(_) => {
                lock(&self.st).pong_wait.remove(&v);
                err("ping timed out")
            }
        }
    }

    pub fn open_stream(self: &Arc<Self>, udp: bool, host: &str, port: u16) -> Res<Arc<MStream>> {
        let body = open_body(host, port)?;
        let (sid, m) = {
            let mut s = lock(&self.st);
            if s.dead {
                return Err(emsg(s.why.clone()));
            }
            s.next_id = s.next_id.wrapping_add(1);
            let sid = s.next_id;
            let m = Arc::new(MStream::new(Arc::downgrade(self), sid, udp));
            s.streams.insert(sid, m.clone());
            (sid, m)
        };
        if let Err(e) = self.send(if udp { OPEN_UDP } else { OPEN_TCP }, sid, &body) {
            self.forget(sid);
            return Err(e);
        }
        Ok(m)
    }

    fn forget(&self, sid: u32) {
        lock(&self.st).streams.remove(&sid);
    }

    fn read_loop(self: Arc<Self>) {
        while self.alive() {
            let f = match self.ch.recv() {
                Ok(f) => f,
                Err(e) => {
                    self.kill(&format!("mux session lost ({})", e));
                    return;
                }
            };
            if f.is_empty() {
                self.kill("server ended the mux session");
                return;
            }
            {
                let mut s = lock(&self.st);
                s.last_rx = now_s();
                s.ping_at = 0.0; // any frame proves the session is alive
            }
            if f.len() < HDR {
                continue;
            }
            let typ = f[0];
            let sid = u32be(&f, 1);
            match typ {
                PING => {
                    let body = f[HDR..].to_vec();
                    let _ = self.send(PONG, 0, &body);
                    continue;
                }
                PONG => {
                    if f.len() >= HDR + 8 {
                        let v = u64::from_be_bytes(f[HDR..HDR + 8].try_into().unwrap());
                        if let Some(w) = lock(&self.st).pong_wait.remove(&v) {
                            let _ = w.send(Ok(()));
                        }
                    }
                    continue;
                }
                _ => {}
            }
            let m = lock(&self.st).streams.get(&sid).cloned();
            let Some(m) = m else { continue };
            match typ {
                DATA => m.on_data(f[HDR..].to_vec()),
                FIN => m.on_fin(),
                RST => {
                    m.on_rst();
                    self.forget(sid);
                }
                WND => {
                    if f.len() >= HDR + 4 {
                        m.on_wnd(u32be(&f, HDR) as usize);
                    }
                }
                OK => m.on_status(if f.len() > HDR { f[HDR] as i32 } else { 1 }),
                _ => {}
            }
        }
    }
}

// ============================================================================================================ stream

#[derive(Default)]
struct MSt {
    q: VecDeque<Vec<u8>>,
    status: i32, // -1 not answered yet, 0 ok, >0 failed
    fin: bool,
    rst: bool,
    lost: bool,
    closed: bool,
    fin_sent: bool,
    send_credit: usize,
    consumed: usize,
}

pub struct MStream {
    s: Weak<Session>,
    sid: u32,
    udp: bool,
    m: Mutex<MSt>,
    cv: Condvar,
}

impl MStream {
    fn new(s: Weak<Session>, sid: u32, udp: bool) -> MStream {
        MStream { s, sid, udp, m: Mutex::new(MSt { status: -1, send_credit: WINDOW, ..Default::default() }), cv: Condvar::new() }
    }

    fn change(&self, f: impl FnOnce(&mut MSt)) {
        f(&mut lock(&self.m));
        self.cv.notify_all();
    }

    fn on_data(&self, d: Vec<u8>) {
        let udp = self.udp;
        self.change(|s| {
            if s.closed || (udp && s.q.len() >= UDP_QUEUE) {
                return; // UDP: dropped like a full socket buffer
            }
            s.q.push_back(d);
        });
    }
    fn on_fin(&self) {
        self.change(|s| s.fin = true);
    }
    fn on_rst(&self) {
        self.change(|s| {
            s.rst = true;
            s.fin = true
        });
    }
    fn lost(&self) {
        self.change(|s| s.lost = true);
    }
    fn on_wnd(&self, n: usize) {
        if n > 0 {
            self.change(|s| s.send_credit += n);
        }
    }
    fn on_status(&self, st: i32) {
        self.change(|s| s.status = st);
    }

    fn gone(&self, s: &MSt) -> Error {
        if s.lost {
            emsg(self.s.upgrade().map(|x| x.reason()).unwrap_or_else(|| "mux session lost".into()))
        } else {
            emsg("stream closed")
        }
    }

    fn fail_text(&self) -> &'static str {
        if self.udp {
            "remote udp failed"
        } else {
            "remote connect failed"
        }
    }

    /// Waits for the server's connect answer.
    pub fn await_status(&self) -> Res<()> {
        let g = lock(&self.m);
        let (s, _) = wait_until(&self.cv, g, None, |s| s.status >= 0 || s.lost || s.closed || s.rst);
        if s.status < 0 {
            if s.lost || s.closed {
                return Err(self.gone(&s));
            }
            return err(self.fail_text());
        }
        if s.status != 0 {
            return err(self.fail_text());
        }
        Ok(())
    }

    /// Next chunk / datagram; None at end of stream.
    pub fn read(&self) -> Res<Option<Vec<u8>>> {
        self.await_status()?;
        let g = lock(&self.m);
        let (mut s, _) = wait_until(&self.cv, g, None, |s| !s.q.is_empty() || s.lost || s.closed || s.fin);
        let Some(d) = s.q.pop_front() else {
            if s.lost || s.closed {
                return Err(self.gone(&s));
            }
            return Ok(None); // FIN
        };
        let mut grant = 0;
        if !self.udp {
            s.consumed += d.len();
            if s.consumed >= WINDOW / 4 || (s.q.is_empty() && s.consumed >= 32768) {
                grant = s.consumed;
                s.consumed = 0;
            }
        }
        drop(s);
        if grant > 0 {
            if let Some(ses) = self.s.upgrade() {
                let _ = ses.send(WND, self.sid, &(grant as u32).to_be_bytes());
            }
        }
        Ok(Some(d))
    }

    /// TCP: all bytes, honouring the server's window. UDP: one datagram.
    pub fn write(&self, b: &[u8]) -> Res<()> {
        let ses = self.s.upgrade().ok_or_else(|| emsg("mux session lost"))?;
        if self.udp {
            if b.is_empty() || b.len() > MAX_DATA {
                return Ok(());
            }
            {
                let s = lock(&self.m);
                if s.lost || s.closed || s.rst {
                    return Err(self.gone(&s));
                }
            }
            return ses.send(DATA, self.sid, b);
        }
        let mut off = 0;
        while off < b.len() {
            let n = {
                let g = lock(&self.m);
                let (mut s, _) = wait_until(&self.cv, g, None, |s| {
                    s.send_credit > 0 || s.lost || s.closed || s.rst || s.fin_sent || s.status > 0
                });
                if s.status > 0 {
                    return err("remote connect failed");
                }
                if s.lost || s.closed || s.rst || s.fin_sent {
                    return Err(self.gone(&s));
                }
                let n = (b.len() - off).min(MAX_DATA).min(s.send_credit);
                s.send_credit -= n;
                n
            };
            ses.send(DATA, self.sid, &b[off..off + n])?;
            off += n;
        }
        Ok(())
    }

    /// Half close: this side sends nothing more.
    pub fn finish(&self) -> Res<()> {
        {
            let mut s = lock(&self.m);
            if s.fin_sent || s.closed {
                return Ok(());
            }
            s.fin_sent = true;
        }
        self.cv.notify_all();
        match self.s.upgrade() {
            Some(ses) => ses.send(FIN, self.sid, &[]),
            None => Ok(()),
        }
    }

    pub fn close(&self) {
        let send = {
            let mut s = lock(&self.m);
            if s.closed {
                return;
            }
            s.closed = true;
            s.q.clear();
            !s.lost && !s.rst
        };
        self.cv.notify_all();
        if let Some(ses) = self.s.upgrade() {
            ses.forget(self.sid);
            if send {
                let sid = self.sid;
                spawn("ajk-mux-rst", move || {
                    let _ = ses.send(RST, sid, &[]);
                });
            }
        }
    }
}

pub struct MuxTcp(pub Arc<MStream>);

impl TcpTun for MuxTcp {
    fn write(&self, b: &[u8]) -> Res<()> {
        self.0.write(b)
    }
    fn shutdown_output(&self) -> Res<()> {
        self.0.finish()
    }
    fn await_connected(&self) -> Res<()> {
        self.0.await_status()
    }
    fn read(&self) -> Res<Option<Vec<u8>>> {
        self.0.read()
    }
    fn close(&self) {
        self.0.close()
    }
}

pub struct MuxUdp(pub Arc<MStream>);

impl UdpTun for MuxUdp {
    fn send(&self, d: &[u8]) -> Res<()> {
        self.0.write(d)
    }
    fn recv(&self) -> Res<Option<Vec<u8>>> {
        self.0.read()
    }
    fn close(&self) {
        self.0.close()
    }
}

// ============================================================================================================ pool

type Dialer = Arc<dyn Fn() -> Res<Arc<Session>> + Send + Sync>;

struct PoolSt {
    list: Vec<Arc<Session>>,
    max: usize,
    dialing: usize,
    closed: bool,
    unsupported: bool,
    refusals: u32,
    fail_until: f64,
}

/// A few sessions shared by all connections: a new stream goes to the least loaded live session; another session is
/// opened in the background while the busiest one has more than SOFT streams (up to max).
pub struct Pool {
    dead_after: f64,
    dialer: Dialer,
    st: Mutex<PoolSt>,
}

const SOFT: usize = 6;
const HARD: usize = 128;
const PING_IDLE: f64 = 3.0;

impl Pool {
    pub fn new(max: usize, dead_after: f64, dialer: Dialer) -> Arc<Pool> {
        let p = Arc::new(Pool {
            dead_after,
            dialer,
            st: Mutex::new(PoolSt {
                list: Vec::new(),
                max: max.clamp(1, 16),
                dialing: 0,
                closed: false,
                unsupported: false,
                refusals: 0,
                fail_until: 0.0,
            }),
        });
        let w = Arc::downgrade(&p);
        spawn("ajk-mux-keeper", move || loop {
            std::thread::sleep(Duration::from_secs(1));
            let Some(p) = w.upgrade() else { return };
            if lock(&p.st).closed {
                return;
            }
            p.keep();
        });
        p
    }

    pub fn unsupported(&self) -> bool {
        lock(&self.st).unsupported
    }

    pub fn set_max(&self, m: usize) {
        lock(&self.st).max = m.clamp(1, 16);
    }

    fn snapshot(&self) -> Vec<Arc<Session>> {
        lock(&self.st).list.clone()
    }

    /// Same network back after a short drop: ping every session now; only a silent one is replaced.
    pub fn check_now(&self) {
        for s in self.snapshot() {
            if s.alive() {
                s.ping();
            }
        }
    }

    /// Ping idle sessions, kill silent ones, drop the dead, keep only one idle session warm.
    fn keep(&self) {
        let t = now_s();
        for s in self.snapshot() {
            let (dead, quiet, ping_at) = {
                let x = lock(&s.st);
                (x.dead, t - x.last_rx, x.ping_at)
            };
            if dead {
                continue;
            }
            if ping_at != 0.0 && t - ping_at > self.dead_after {
                s.kill("mux session timed out (no answer to ping)");
            } else if quiet > self.dead_after + PING_IDLE {
                s.kill("mux session timed out");
            } else if quiet >= PING_IDLE {
                s.ping();
            }
        }
        let mut drop_list = Vec::new();
        {
            let mut p = lock(&self.st);
            p.list.retain(|s| s.alive());
            let mut idle = 0;
            let mut kept = Vec::new();
            for s in p.list.drain(..) {
                let is_idle = {
                    let x = lock(&s.st);
                    x.streams.is_empty() && t - x.last_tx > 120.0 && t - x.last_rx > 4.0
                };
                if is_idle {
                    idle += 1;
                    if idle > 1 {
                        drop_list.push(s);
                        continue;
                    }
                }
                kept.push(s);
            }
            p.list = kept;
        }
        for s in drop_list {
            s.kill("idle");
        }
    }

    fn refused(&self) {
        let mut p = lock(&self.st);
        p.refusals += 1;
        if p.refusals >= 2 {
            p.unsupported = true;
        }
    }

    /// Opens one session ahead of the first connection.
    pub fn warm(self: &Arc<Self>) {
        {
            let mut p = lock(&self.st);
            if p.closed || p.unsupported || !p.list.is_empty() || p.dialing > 0 {
                return;
            }
            p.dialing += 1;
        }
        let me = self.clone();
        spawn("ajk-mux-dial", move || me.background());
    }

    fn background(&self) {
        let r = (self.dialer)();
        if let Err(e) = &r {
            if is_unsupported(e) {
                self.refused();
            } else {
                lock(&self.st).fail_until = now_s() + 3.0;
            }
        }
        let drop_it = {
            let mut p = lock(&self.st);
            p.dialing -= 1;
            match r {
                Ok(s) => {
                    p.refusals = 0;
                    if p.closed || p.unsupported {
                        Some(s)
                    } else {
                        p.list.push(s);
                        None
                    }
                }
                Err(_) => None,
            }
        };
        if let Some(s) = drop_it {
            s.kill("closed");
        }
    }

    /// A stream on the least loaded live session; dials when there is none.
    pub fn open(self: &Arc<Self>, udp: bool, host: &str, port: u16) -> Res<Arc<MStream>> {
        for _ in 0..3 {
            let (best, grow) = {
                let mut p = lock(&self.st);
                if p.closed {
                    return err("closed");
                }
                if p.unsupported {
                    return err(UNSUPPORTED);
                }
                let mut best: Option<(Arc<Session>, usize)> = None;
                let mut live = 0;
                for s in &p.list {
                    if !s.alive() {
                        continue;
                    }
                    live += 1;
                    let n = s.active();
                    if n >= HARD {
                        continue;
                    }
                    if best.as_ref().map_or(true, |(_, bn)| n < *bn) {
                        best = Some((s.clone(), n));
                    }
                }
                let mut grow = false;
                if best.as_ref().map_or(true, |(_, n)| *n >= SOFT) && live + p.dialing < p.max && now_s() >= p.fail_until {
                    p.dialing += 1;
                    grow = true;
                }
                (best.map(|b| b.0), grow)
            };
            let best = match best {
                Some(b) => {
                    if grow {
                        let me = self.clone();
                        spawn("ajk-mux-dial", move || me.background());
                    }
                    b
                }
                None if !grow => {
                    // another connection is dialing (or the last try failed a moment ago): wait for it briefly
                    let end = now_s() + 15.0;
                    while now_s() < end {
                        {
                            let p = lock(&self.st);
                            if p.dialing == 0 || p.list.iter().any(|s| s.alive()) {
                                break;
                            }
                        }
                        std::thread::sleep(Duration::from_millis(50));
                    }
                    continue;
                }
                None => match (self.dialer)() {
                    Ok(fresh) => {
                        let closed = {
                            let mut p = lock(&self.st);
                            p.dialing -= 1;
                            p.refusals = 0;
                            if !p.closed {
                                p.list.push(fresh.clone());
                            }
                            p.closed
                        };
                        if closed {
                            fresh.kill("closed");
                            return err("closed");
                        }
                        fresh
                    }
                    Err(e) => {
                        {
                            let mut p = lock(&self.st);
                            p.dialing -= 1;
                            if !is_unsupported(&e) {
                                p.fail_until = now_s() + 1.5;
                            }
                        }
                        if is_unsupported(&e) {
                            self.refused();
                        }
                        return Err(e);
                    }
                },
            };
            if let Ok(st) = best.open_stream(udp, host, port) {
                return Ok(st);
            }
        }
        err("mux: no usable session")
    }

    /// Network changed / disconnect: every session belongs to the old path.
    pub fn kill_all(&self, why: &str) {
        let all = {
            let mut p = lock(&self.st);
            p.fail_until = 0.0;
            std::mem::take(&mut p.list)
        };
        for s in all {
            s.kill(why);
        }
    }

    pub fn close(&self) {
        {
            let mut p = lock(&self.st);
            if p.closed {
                return;
            }
            p.closed = true;
        }
        self.kill_all("closed");
    }
}
