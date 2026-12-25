//! The engine: one thread reads the VPN interface, answers for every TCP connection itself and hands the content to the app's threads.
//! No SOCKS5, no local sockets, no copy through the kernel's loopback: a packet goes from the interface to the thread that encrypts it.

use crate::pkt::{self, r16, r32, w16, ACK, FIN, ICMP, RST, SYN, TCP, UDP};
use crate::sys::{self, PollFd, Wake};
use crate::tcp::{Flow, BUSY_WAIT};
use std::collections::hash_map::RandomState;
use std::collections::{HashMap, VecDeque};
use std::hash::{BuildHasher, Hasher};
use std::os::fd::{AsRawFd, OwnedFd, RawFd};
use std::sync::atomic::{AtomicBool, AtomicI32, AtomicU16, AtomicU64, AtomicU8, Ordering};
use std::sync::{Arc, Condvar, Mutex, MutexGuard, OnceLock, RwLock};
use std::time::Instant;

#[derive(Clone, Copy, PartialEq, Eq, Hash, Debug)]
pub struct Key {
    pub src: u32,
    pub dst: u32,
    pub sport: u16,
    pub dport: u16,
}

pub fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|p| p.into_inner())
}

pub fn now_ms() -> u64 {
    static T0: OnceLock<Instant> = OnceLock::new();
    T0.get_or_init(Instant::now).elapsed().as_millis() as u64 + 1
}

/// Datagrams of the apps for the one thread that takes them: [length 2][src 4][dst 4][sport 2][dport 2][data].
#[derive(Default)]
struct UdpQueue {
    b: Vec<u8>,
    at: usize,
}

pub const UDP_HEAD: usize = 14;
const UDP_MAX: usize = 1 << 20;
const MAX_FLOWS: usize = 1024;
/// Packets read in a row before the ACKs go out.
const BATCH: usize = 64;

struct Frag {
    parts: Vec<(usize, Vec<u8>)>,
    total: Option<usize>,
    at: u64,
}

/// Downloads go to the kernel in pieces of up to 16 KB instead of one packet per 1380 bytes: half the CPU time, twice the speed. The
/// kernel takes them, but some phones / ROMs drop packets above the normal size on a VPN interface (connected, ping works, downloads
/// stay at 0). So the first one is a test: only when it has arrived do others follow, and when it is lost everything stays small.
/// Only for the phone's own apps: a hotspot guest's Wi-Fi could not carry them on.
#[derive(PartialEq, Clone, Copy, Debug)]
pub enum Big {
    No,
    Test,
    Yes,
}

pub struct Engine {
    own: u32,
    big: AtomicU8,
    tun: RwLock<Option<OwnedFd>>,
    wake: Wake,
    pub mtu: usize,
    quic: bool,
    stopped: AtomicBool,
    flows: Mutex<HashMap<Key, Arc<Flow>>>,
    ids: RwLock<HashMap<i32, Arc<Flow>>>,
    next_flow: AtomicI32,
    ip_id: AtomicU16,
    accept: Mutex<VecDeque<i32>>,
    accept_cv: Condvar,
    udp: Mutex<UdpQueue>,
    udp_cv: Condvar,
    /// When the reader must look at the timers (u64::MAX = never: a quiet phone sleeps).
    due: AtomicU64,
    seed: RandomState,
    pub tx_packets: AtomicU64,
    pub rx_packets: AtomicU64,
}

impl Engine {
    /// Runs on a copy of `fd` (the caller keeps its own). `quic`: UDP 443 is carried; else it is refused at once, so browsers use TCP.
    /// `own`: the interface's address.
    pub fn start(fd: RawFd, mtu: usize, quic: bool, own: u32) -> std::io::Result<Arc<Engine>> {
        if !(576..=9000).contains(&mtu) {
            return Err(std::io::Error::new(std::io::ErrorKind::InvalidInput, "bad MTU"));
        }
        let wake = Wake::new()?;
        let tun = sys::dup_nonblocking(fd)?;
        let raw = tun.as_raw_fd();
        let e = Arc::new(Engine {
            own,
            big: AtomicU8::new(1),
            tun: RwLock::new(Some(tun)),
            wake,
            mtu,
            quic,
            stopped: AtomicBool::new(false),
            flows: Mutex::new(HashMap::new()),
            ids: RwLock::new(HashMap::new()),
            next_flow: AtomicI32::new(1),
            ip_id: AtomicU16::new(1),
            accept: Mutex::new(VecDeque::new()),
            accept_cv: Condvar::new(),
            udp: Mutex::new(UdpQueue::default()),
            udp_cv: Condvar::new(),
            due: AtomicU64::new(u64::MAX),
            seed: RandomState::new(),
            tx_packets: AtomicU64::new(0),
            rx_packets: AtomicU64::new(0),
        });
        let r = e.clone();
        std::thread::Builder::new().name("ajaktun".into()).stack_size(256 * 1024).spawn(move || {
            sys::urgent();
            // a bug in here must not end the whole app: the session ends, and the app sees it (accept returns -1)
            let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| r.run(raw)));
            r.stop();
            r.reset_all(); // one that came in while stop() ran: its threads must not wait for ever
        })?;
        Ok(e)
    }

    pub fn running(&self) -> bool {
        !self.stopped.load(Ordering::Relaxed)
    }

    /// Resets every connection (apps connect again at once) and lets go of the interface before it returns.
    pub fn stop(&self) {
        if self.stopped.swap(true, Ordering::SeqCst) {
            return;
        }
        self.reset_all();
        *self.tun.write().unwrap_or_else(|p| p.into_inner()) = None;
        self.wake.wake();
        // each under its lock: a thread that has just looked at `stopped` is waiting by now
        drop(lock(&self.accept));
        self.accept_cv.notify_all();
        drop(lock(&self.udp));
        self.udp_cv.notify_all();
    }

    /// The phone's network changed: every connection rode on the old one.
    pub fn reset_all(&self) {
        let all: Vec<Arc<Flow>> = lock(&self.flows).values().cloned().collect();
        for f in all {
            f.close(self, true);
        }
    }

    pub fn flow(&self, id: i32) -> Option<Arc<Flow>> {
        self.ids.read().unwrap_or_else(|p| p.into_inner()).get(&id).cloned()
    }

    pub fn active(&self) -> usize {
        lock(&self.flows).len()
    }

    /// Next connection of an app, -1 = stopped.
    pub fn accept(&self) -> i32 {
        let mut q = lock(&self.accept);
        loop {
            if !self.running() {
                return -1;
            }
            if let Some(id) = q.pop_front() {
                return id;
            }
            q = self.accept_cv.wait(q).unwrap_or_else(|p| p.into_inner());
        }
    }

    /// Waits for datagrams and copies as many whole records as fit into `max` bytes. 0 = stopped.
    pub fn udp_read(&self, max: usize, mut take: impl FnMut(&[u8])) -> usize {
        let mut q = lock(&self.udp);
        loop {
            if !self.running() {
                return 0;
            }
            if q.at < q.b.len() {
                break;
            }
            q = self.udp_cv.wait(q).unwrap_or_else(|p| p.into_inner());
        }
        let max = max.max(UDP_HEAD + 65535); // the caller's buffer holds the largest datagram
        let from = q.at;
        let mut to = from;
        while to < q.b.len() {
            let n = UDP_HEAD + r16(&q.b, to) as usize;
            if to + n - from > max {
                break;
            }
            to += n;
        }
        take(&q.b[from..to]);
        if to == q.b.len() {
            q.b.clear();
            q.at = 0;
        } else {
            q.at = to;
        }
        to - from
    }

    // ------------------------------------------------------------------ for the connections

    /// The handshake is done: from now on Java can find it, until it calls `forget`.
    pub(crate) fn accepted(&self, f: &Flow) {
        let Some(a) = lock(&self.flows).get(&f.key).filter(|x| x.id == f.id).cloned() else { return };
        self.ids.write().unwrap_or_else(|p| p.into_inner()).insert(f.id, a);
        lock(&self.accept).push_back(f.id);
        self.accept_cv.notify_one();
    }

    pub(crate) fn gone(&self, f: &Flow) {
        let mut m = lock(&self.flows);
        if m.get(&f.key).is_some_and(|x| x.id == f.id) {
            m.remove(&f.key);
        }
    }

    /// Java has closed it: the number is free.
    pub fn forget(&self, id: i32) {
        self.ids.write().unwrap_or_else(|p| p.into_inner()).remove(&id);
    }

    pub fn big(&self, app: u32) -> Big {
        match self.big.load(Ordering::Relaxed) {
            _ if app != self.own => Big::No,
            0 => Big::No,
            1 => Big::Test,
            _ => Big::Yes,
        }
    }

    pub(crate) fn big_ok(&self) {
        let _ = self.big.compare_exchange(1, 2, Ordering::Relaxed, Ordering::Relaxed);
    }

    pub(crate) fn big_failed(&self) {
        self.big.store(0, Ordering::Relaxed);
    }

    pub(crate) fn timer(&self, at: u64) {
        if self.due.fetch_min(at, Ordering::SeqCst) > at {
            self.wake.wake();
        }
    }

    pub(crate) fn next_id(&self) -> u16 {
        self.ip_id.fetch_add(1, Ordering::Relaxed)
    }

    /// One TCP packet for the phone, on the calling thread: header and one or two pieces of data.
    pub(crate) fn write3(&self, a: &[u8], b: &[u8], c: &[u8]) {
        let g = self.tun.read().unwrap_or_else(|p| p.into_inner());
        if let Some(fd) = &*g {
            sys::write3(fd.as_raw_fd(), a, b, c);
            self.rx_packets.fetch_add(1, Ordering::Relaxed);
        }
    }

    /// One packet for the phone, on the calling thread.
    pub(crate) fn write(&self, p: &[u8]) {
        let g = self.tun.read().unwrap_or_else(|p| p.into_inner());
        if let Some(fd) = &*g {
            let _ = sys::write_fd(fd.as_raw_fd(), p);
            self.rx_packets.fetch_add(1, Ordering::Relaxed);
        }
    }

    // ------------------------------------------------------------------ reader thread

    fn run(&self, fd: RawFd) {
        let mut buf = vec![0u8; 65536];
        let mut touched: Vec<Arc<Flow>> = Vec::new();
        let mut frags: HashMap<(u32, u32, u16, u8), Frag> = HashMap::new();
        while self.running() {
            let due = self.due.load(Ordering::SeqCst);
            let now = now_ms();
            let wait = if !touched.is_empty() {
                BUSY_WAIT.as_millis() as i32
            } else if due == u64::MAX {
                -1
            } else {
                due.saturating_sub(now).min(60_000) as i32
            };
            let mut p = [PollFd { fd, events: sys::POLLIN, revents: 0 }, PollFd { fd: self.wake.fd(), events: sys::POLLIN, revents: 0 }];
            sys::poll_in(&mut p, wait);
            if !self.running() {
                return;
            }
            if p[1].revents != 0 {
                self.wake.clear();
            }
            if p[0].revents != 0 {
                for _ in 0..BATCH {
                    // under the lock: after stop() the number of the descriptor may belong to another file
                    let r = match &*self.tun.read().unwrap_or_else(|p| p.into_inner()) {
                        Some(fd) => sys::read_fd(fd.as_raw_fd(), &mut buf),
                        None => return,
                    };
                    match r {
                        Ok(0) => break,
                        Ok(n) => {
                            self.tx_packets.fetch_add(1, Ordering::Relaxed);
                            self.input(&buf[..n], &mut touched, &mut frags);
                        }
                        Err(x) if x.kind() == std::io::ErrorKind::Interrupted => {}
                        Err(x) if x.kind() == std::io::ErrorKind::WouldBlock => break,
                        Err(_) => {
                            // the interface is gone (VPN revoked, another VPN app)
                            self.stop();
                            return;
                        }
                    }
                }
            }
            touched.retain(|f| {
                let busy = !f.settle(self);
                if !busy {
                    f.touched.store(false, Ordering::Relaxed);
                }
                busy
            });
            let now = now_ms();
            if self.due.load(Ordering::SeqCst) <= now {
                self.due.store(u64::MAX, Ordering::SeqCst); // before looking: a timer set meanwhile is not lost
                let all: Vec<Arc<Flow>> = lock(&self.flows).values().cloned().collect();
                let next = all.iter().map(|f| f.tick(self, now)).filter(|t| *t != 0).min();
                if let Some(t) = next {
                    self.due.fetch_min(t.max(now + 10), Ordering::SeqCst);
                }
                frags.retain(|_, f| now - f.at < 5000);
            }
        }
    }

    fn input(&self, p: &[u8], touched: &mut Vec<Arc<Flow>>, frags: &mut HashMap<(u32, u32, u16, u8), Frag>) {
        if p.len() < 20 {
            return;
        }
        if p[0] >> 4 == 6 {
            return self.no_v6(p);
        }
        let ihl = (p[0] & 15) as usize * 4;
        let total = r16(p, 2) as usize;
        if p[0] >> 4 != 4 || ihl < 20 || total < ihl || total > p.len() {
            return;
        }
        let p = &p[..total];
        let (src, dst, fr) = (r32(p, 12), r32(p, 16), r16(p, 6));
        if fr & 0x3fff != 0 {
            if let Some(d) = Self::reassemble(p, ihl, src, dst, fr, frags) {
                self.packet(p, &d, src, dst, touched);
            }
            return;
        }
        self.packet(&p[..ihl], &p[ihl..], src, dst, touched);
    }

    /// `ip`: at least the IP header, `d`: what it carries.
    fn packet(&self, ip: &[u8], d: &[u8], src: u32, dst: u32, touched: &mut Vec<Arc<Flow>>) {
        match ip[9] {
            TCP if d.len() >= 20 => self.tcp(d, src, dst, touched),
            UDP if d.len() >= 8 => self.udp(ip, d, src, dst),
            ICMP if d.len() >= 8 && d[0] == 8 => {
                // ping: answered here (only TCP and UDP can go through the server)
                let mut r = d.to_vec();
                r[0] = 0;
                r[2..4].fill(0);
                let c = pkt::fold(pkt::sum(&r));
                r[2..4].copy_from_slice(&c);
                self.send_ip(ICMP, dst, src, &r);
            }
            _ => {}
        }
    }

    /// A datagram larger than the interface's MTU comes in pieces.
    fn reassemble(p: &[u8], ihl: usize, src: u32, dst: u32, fr: u16, frags: &mut HashMap<(u32, u32, u16, u8), Frag>) -> Option<Vec<u8>> {
        let now = now_ms();
        let k = (src, dst, r16(p, 4), p[9]);
        let (off, more, d) = ((fr & 0x1fff) as usize * 8, fr & 0x2000 != 0, &p[ihl..]);
        if off + d.len() > 65535 || (more && d.len() % 8 != 0) {
            return None;
        }
        if frags.len() >= 32 && !frags.contains_key(&k) {
            frags.retain(|_, f| now - f.at < 1000);
            if frags.len() >= 32 {
                return None;
            }
        }
        let f = frags.entry(k).or_insert(Frag { parts: Vec::new(), total: None, at: now });
        if !more {
            f.total = Some(off + d.len());
        }
        let i = f.parts.partition_point(|x| x.0 < off);
        if f.parts.get(i).map_or(true, |x| x.0 != off) && f.parts.len() < 128 {
            f.parts.insert(i, (off, d.to_vec()));
        }
        let mut at = 0;
        for (o, x) in &f.parts {
            if *o != at {
                return None;
            }
            at += x.len();
        }
        if f.total != Some(at) {
            return None;
        }
        frags.remove(&k).map(|f| f.parts.into_iter().flat_map(|x| x.1).collect())
    }

    fn tcp(&self, d: &[u8], src: u32, dst: u32, touched: &mut Vec<Arc<Flow>>) {
        let key = Key { src, dst, sport: r16(d, 0), dport: r16(d, 2) };
        let (seq, ack, flags, wnd) = (r32(d, 4), r32(d, 8), d[13] & 0x3f, r16(d, 14));
        let hl = (d[12] >> 4) as usize * 4;
        if hl < 20 || hl > d.len() {
            return;
        }
        let old = lock(&self.flows).get(&key).cloned();
        let new = flags & (SYN | ACK | RST) == SYN;
        if let Some(f) = old {
            if !new || f.same_syn(seq) {
                f.deliver(self, flags, seq, ack, wnd, &d[20..hl], &d[hl..]);
                if !f.touched.swap(true, Ordering::Relaxed) {
                    touched.push(f);
                }
                return;
            }
            f.abandon(self); // the app uses the port again: the old connection is long gone on its side
        }
        if !new || dst >> 28 >= 14 || dst == 0 {
            if flags & RST == 0 {
                self.refuse(&key, seq, ack, flags, d.len() - hl);
            }
            return;
        }
        self.make_room();
        let mut id = self.next_flow.fetch_add(1, Ordering::Relaxed);
        if id <= 0 {
            self.next_flow.store(2, Ordering::Relaxed);
            id = 1;
        }
        let f = Arc::new(Flow::new(key, id, seq, wnd, self.first_seq(&key), &d[20..hl], self.mtu));
        lock(&self.flows).insert(key, f.clone());
        f.answer_syn(self);
    }

    fn first_seq(&self, k: &Key) -> u32 {
        let mut h = self.seed.build_hasher();
        h.write_u64((k.src as u64) << 32 | k.dst as u64);
        h.write_u32((k.sport as u32) << 16 | k.dport as u32);
        h.write_u64(now_ms());
        h.finish() as u32
    }

    /// Full: the connection that has been silent the longest goes.
    fn make_room(&self) {
        let old = {
            let m = lock(&self.flows);
            if m.len() < MAX_FLOWS {
                return;
            }
            m.values().min_by_key(|f| f.used.load(Ordering::Relaxed)).cloned()
        };
        if let Some(f) = old {
            f.close(self, true);
        }
    }

    /// Reset for a segment that belongs to no connection.
    fn refuse(&self, k: &Key, seq: u32, ack: u32, flags: u8, len: usize) {
        let mut b = [0u8; 20];
        w16(&mut b, 0, k.dport);
        w16(&mut b, 2, k.sport);
        if flags & ACK != 0 {
            pkt::w32(&mut b, 4, ack);
            b[13] = RST;
        } else {
            let extra = (flags & SYN != 0) as u32 + (flags & FIN != 0) as u32;
            pkt::w32(&mut b, 8, seq.wrapping_add(len as u32).wrapping_add(extra));
            b[13] = RST | ACK;
        }
        b[12] = 5 << 4;
        let c = pkt::l4_checksum(&b, TCP, k.dst, k.src);
        b[16..18].copy_from_slice(&c);
        self.send_ip(TCP, k.dst, k.src, &b);
    }

    fn udp(&self, ip: &[u8], d: &[u8], src: u32, dst: u32) {
        let (dport, n) = (r16(d, 2), r16(d, 4) as usize);
        if n < 8 || n > d.len() || dst >> 28 >= 14 || dst == 0 {
            return; // broken, multicast, broadcast
        }
        if dport == 443 && !self.quic {
            // refused with "port unreachable": the browser uses TCP at once instead of waiting for a timeout
            let mut b = vec![3, 3, 0, 0, 0, 0, 0, 0];
            b.extend_from_slice(&ip[..20]);
            b[8] = 0x45;
            b.extend_from_slice(&d[..8]);
            let c = pkt::fold(pkt::sum(&b));
            b[2..4].copy_from_slice(&c);
            return self.send_ip(ICMP, dst, src, &b);
        }
        let mut q = lock(&self.udp);
        if q.b.len() - q.at + n > UDP_MAX {
            return;
        }
        if q.at > 65536 && q.at > q.b.len() / 2 {
            let at = std::mem::take(&mut q.at);
            q.b.drain(..at);
        }
        q.b.extend_from_slice(&((n - 8) as u16).to_be_bytes());
        q.b.extend_from_slice(&src.to_be_bytes());
        q.b.extend_from_slice(&dst.to_be_bytes());
        q.b.extend_from_slice(&d[..4]);
        q.b.extend_from_slice(&d[8..n]);
        drop(q);
        self.udp_cv.notify_one();
    }

    /// A datagram for an app, written on the calling thread. Larger than the MTU: in pieces, some phones drop bigger packets.
    pub fn udp_write(&self, from: u32, fport: u16, to: u32, tport: u16, len: usize, fill: impl FnOnce(&mut [u8])) {
        if len > 65507 {
            return;
        }
        let mut b = vec![0u8; 8 + len];
        w16(&mut b, 0, fport);
        w16(&mut b, 2, tport);
        w16(&mut b, 4, 8 + len as u16);
        fill(&mut b[8..]);
        let mut c = pkt::l4_checksum(&b, UDP, from, to);
        if c == [0, 0] {
            c = [0xff, 0xff];
        }
        b[6..8].copy_from_slice(&c);
        self.send_ip(UDP, from, to, &b);
    }

    fn send_ip(&self, proto: u8, from: u32, to: u32, d: &[u8]) {
        let id = self.next_id();
        let max = (self.mtu - 20) & !7;
        let mut p = vec![0u8; 20 + d.len().min(self.mtu - 20)];
        if d.len() + 20 <= self.mtu {
            p[20..].copy_from_slice(d);
            pkt::ip_header(&mut p, 20 + d.len(), id, 0, proto, from, to);
            return self.write(&p);
        }
        for (i, x) in d.chunks(max).enumerate() {
            let off = i * max;
            p[20..20 + x.len()].copy_from_slice(x);
            let more = if off + x.len() < d.len() { 0x2000 } else { 0 };
            pkt::ip_header(&mut p, 20 + x.len(), id, more | (off / 8) as u16, proto, from, to);
            self.write(&p[..20 + x.len()]);
        }
    }

    /// IPv6 is not carried (the VPN takes all of it, so nothing leaks). "Unreachable" makes apps use IPv4 at once.
    fn no_v6(&self, p: &[u8]) {
        if p.len() < 40 || p[6] == 58 || p[24] == 0xff || p[8..24].iter().all(|x| *x == 0) {
            return; // never an answer to ICMPv6, multicast or an address that is still being set up
        }
        let orig = p.len().min(1232);
        let mut b = vec![0u8; 48 + orig];
        b[0] = 0x60;
        w16(&mut b, 4, 8 + orig as u16);
        b[6] = 58;
        b[7] = 64;
        b[8..24].copy_from_slice(&p[24..40]);
        b[24..40].copy_from_slice(&p[8..24]);
        b[40] = 1;
        b[41] = if p[6] == UDP { 4 } else { 0 };
        b[48..].copy_from_slice(&p[..orig]);
        let mut tail = [0u8; 8];
        w16(&mut tail, 2, 8 + orig as u16);
        tail[7] = 58;
        let c = pkt::fold(pkt::sum(&b[8..40]) + pkt::sum(&tail) + pkt::sum(&b[40..]));
        b[42..44].copy_from_slice(&c);
        self.write(&b);
    }
}
