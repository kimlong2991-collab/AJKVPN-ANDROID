//! One TCP connection of an app, ended here: the phone's kernel is the other side, one memory copy away. There is no real network in
//! between, so there is no congestion control; what matters is never to lose a byte and never to hold up another connection.
//!
//! Locking: the reader thread never waits for a connection. When a Java thread is busy with one (copying a download into packets), the
//! reader leaves the segment in `inbox` and goes on with the next packet, so a game's packets do not wait behind a download.

use crate::engine::{lock, now_ms, Big, Engine, Key};
use crate::pkt::{self, ACK, FIN, PSH, RST, SYN};
use crate::ring::Ring;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Condvar, Mutex, MutexGuard, TryLockError};
use std::time::Duration;

pub const RX_MAX: usize = 256 * 1024;
pub const TX_MAX: usize = 256 * 1024;
/// Most a Java thread copies while it holds the connection.
const CHUNK: usize = 16 * 1024;
const WS: u8 = 4; // our window scale
/// Largest piece handed to the kernel at once (see `Engine::big`).
const BIG: usize = 16 * 1024;
const RTO: u64 = 120;
const RTO_MAX: u64 = 5000;
/// The kernel answers in microseconds; silent for this long while something waits = the app's side is gone.
const GONE: u64 = 90_000;

pub struct Seg {
    pub flags: u8,
    pub seq: u32,
    pub ack: u32,
    pub wnd: u16,
    pub opts: Vec<u8>,
    pub data: Vec<u8>,
}

#[derive(PartialEq, Clone, Copy)]
enum Phase {
    Syn,
    Open,
    Dead,
}

pub struct St {
    phase: Phase,
    // app -> server
    rcv_nxt: u32,
    rx: Ring,
    adv: u32, // right edge of the window the kernel knows
    ooo: Vec<(u32, Vec<u8>)>,
    fin_at: Option<u32>,
    rx_fin: bool,
    ack_due: bool,
    ack_bytes: usize,
    // server -> app
    una: u32,
    nxt: u32,
    tx: Ring, // from una on
    wnd: usize,
    fin_q: bool,
    fin_sent: bool,
    fin_acked: bool,
    dup: u32,
    recover: Option<u32>,
    have: Vec<(u32, u32)>, // what the kernel has behind the first hole (SACK), in order
    rex: u32,              // sent again up to here in this recovery
    rto: u64,
    timer_at: u64, // 0 = nothing to wait for
    heard: u64,
    // options
    mss: usize,
    ws_tx: Option<u8>,
    sack: bool,
    /// Java has let go of it: what is queued still goes out, new data of the app is thrown away.
    detached: bool,
    /// End of the big test packet that is under way.
    test: Option<u32>,
}

pub struct Flow {
    pub key: Key,
    pub id: i32,
    st: Mutex<St>,
    inbox: Mutex<Vec<Seg>>,
    rd: Condvar,
    wr: Condvar,
    pub touched: AtomicBool,
    pub used: AtomicU64,
}

pub enum Read {
    Data(usize),
    Eof,
    Reset,
}

fn before(a: u32, b: u32) -> bool {
    (a.wrapping_sub(b) as i32) < 0
}

impl Flow {
    pub fn new(key: Key, id: i32, seq: u32, wnd: u16, iss: u32, opts: &[u8], mtu: usize) -> Flow {
        let (mut mss, mut ws_tx, mut sack) = (536usize, None, false);
        let mut i = 0;
        while i < opts.len() {
            match opts[i] {
                0 => break,
                1 => i += 1,
                k => {
                    let l = opts.get(i + 1).copied().unwrap_or(0) as usize;
                    if l < 2 || i + l > opts.len() {
                        break;
                    }
                    match (k, l) {
                        (2, 4) => mss = pkt::r16(opts, i + 2) as usize,
                        (3, 3) => ws_tx = Some(opts[i + 2].min(14)),
                        (4, 2) => sack = true,
                        _ => {}
                    }
                    i += l;
                }
            }
        }
        let now = now_ms();
        Flow {
            key,
            id,
            st: Mutex::new(St {
                phase: Phase::Syn,
                rcv_nxt: seq.wrapping_add(1),
                rx: Ring::new(RX_MAX),
                adv: seq.wrapping_add(1),
                ooo: Vec::new(),
                fin_at: None,
                rx_fin: false,
                ack_due: false,
                ack_bytes: 0,
                una: iss,
                nxt: iss.wrapping_add(1),
                tx: Ring::new(TX_MAX),
                wnd: wnd as usize,
                fin_q: false,
                fin_sent: false,
                fin_acked: false,
                dup: 0,
                recover: None,
                have: Vec::new(),
                rex: iss,
                rto: RTO,
                timer_at: 0,
                heard: now,
                mss: mss.clamp(88, mtu - 40),
                ws_tx,
                sack,
                detached: false,
                test: None,
            }),
            inbox: Mutex::new(Vec::new()),
            rd: Condvar::new(),
            wr: Condvar::new(),
            touched: AtomicBool::new(false),
            used: AtomicU64::new(now),
        }
    }

    // ------------------------------------------------------------------ reader thread

    fn try_st(&self) -> Option<MutexGuard<'_, St>> {
        match self.st.try_lock() {
            Ok(g) => Some(g),
            Err(TryLockError::Poisoned(e)) => Some(e.into_inner()),
            Err(TryLockError::WouldBlock) => None,
        }
    }

    pub fn answer_syn(&self, e: &Engine) {
        if let Some(mut s) = self.try_st() {
            if s.phase == Phase::Syn {
                self.syn_ack(e, &mut s);
            }
        }
    }

    /// A segment from the app. Never waits: when the connection is busy its holder (or `settle`) takes it from the inbox.
    pub fn deliver(&self, e: &Engine, flags: u8, seq: u32, ack: u32, wnd: u16, opts: &[u8], data: &[u8]) {
        let mut ib = lock(&self.inbox);
        if ib.is_empty() {
            if let Some(mut s) = self.try_st() {
                drop(ib);
                self.segment(e, &mut s, flags, seq, ack, wnd, opts, data);
                return;
            }
        }
        ib.push(Seg { flags, seq, ack, wnd, opts: opts.to_vec(), data: data.to_vec() });
    }

    /// End of a batch: one ACK for everything that came. False = busy, ask again.
    pub fn settle(&self, e: &Engine) -> bool {
        match self.try_st() {
            Some(mut s) => {
                self.finish(e, &mut s);
                true
            }
            None => false,
        }
    }

    /// Before the connection is let go: what came meanwhile, and the ACK.
    fn finish(&self, e: &Engine, s: &mut St) {
        loop {
            let v = std::mem::take(&mut *lock(&self.inbox));
            if v.is_empty() {
                break;
            }
            for x in v {
                self.segment(e, s, x.flags, x.seq, x.ack, x.wnd, &x.opts, &x.data);
            }
        }
        if s.ack_due && s.phase == Phase::Open {
            self.ack(e, s);
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn segment(&self, e: &Engine, s: &mut St, flags: u8, seq: u32, ack: u32, wnd: u16, opts: &[u8], data: &[u8]) {
        if s.phase == Phase::Dead {
            return;
        }
        let now = now_ms();
        s.heard = now;
        self.used.store(now, Ordering::Relaxed);
        if flags & RST != 0 {
            // only one that fits our window: never a stray one of an earlier connection
            if !before(seq, s.rcv_nxt) && !before(s.rcv_nxt.wrapping_add(RX_MAX as u32), seq) {
                self.die(e, s);
            }
            return;
        }
        if flags & SYN != 0 {
            if s.phase == Phase::Syn {
                self.syn_ack(e, s);
            }
            return;
        }
        if flags & ACK == 0 {
            return;
        }
        if s.phase == Phase::Syn {
            if ack != s.nxt {
                return;
            }
            s.phase = Phase::Open;
            s.una = ack;
            s.rto = RTO;
            s.timer_at = 0;
            s.wnd = (wnd as usize) << s.ws_tx.unwrap_or(0);
            e.accepted(self);
        } else {
            self.acked(e, s, ack, wnd, opts, data.is_empty() && flags & FIN == 0);
            if s.phase == Phase::Dead {
                return;
            }
        }
        if !data.is_empty() || flags & FIN != 0 {
            self.received(e, s, seq, data, flags & FIN != 0);
        } else if before(seq, s.rcv_nxt) {
            // keepalive, or "is your window still closed?": without an answer the app's side waits or gives up
            s.ack_due = true;
        }
    }

    fn acked(&self, e: &Engine, s: &mut St, ack: u32, wnd: u16, opts: &[u8], bare: bool) {
        let new = ack.wrapping_sub(s.una) as usize;
        let flight = s.nxt.wrapping_sub(s.una) as usize;
        let w = (wnd as usize) << s.ws_tx.unwrap_or(0);
        if new > flight {
            return; // older than what we know, or for bytes never sent
        }
        if new > 0 {
            let fin = s.fin_sent && ack == s.nxt;
            s.tx.consume(if fin { new - 1 } else { new });
            s.una = ack;
            s.fin_acked |= fin;
            s.dup = 0;
            s.rto = RTO;
            s.timer_at = 0;
            if s.tx.free() >= TX_MAX / 4 {
                self.wr.notify_one(); // not for every ACK: a thread that waits has a full buffer
            }
            if s.test.is_some_and(|t| !before(ack, t)) {
                s.test = None;
                e.big_ok();
            }
            s.have.retain(|r| before(ack, r.0));
            match s.recover {
                Some(r) if before(ack, r) => {
                    if s.have.is_empty() {
                        self.again(e, s); // the next hole
                    }
                }
                _ => s.recover = None,
            }
        }
        let told = s.sack && !opts.is_empty() && Self::learn(s, opts);
        if new == 0 && bare && flight > 0 && (told || w == s.wnd) {
            s.dup += 1;
        }
        if s.dup >= 3 && s.recover.is_none() {
            s.recover = Some(s.nxt);
            s.rex = s.una;
            if s.have.is_empty() {
                self.again(e, s);
            }
        }
        if s.recover.is_some() && !s.have.is_empty() {
            self.holes(e, s);
        }
        if w > s.wnd && flight == new {
            s.rto = RTO; // it was closed: from now on a lost packet must not wait for the slow window probes
            s.timer_at = 0;
        }
        s.wnd = w;
        self.push(e, s);
        if s.fin_acked && s.rx_fin {
            self.die(e, s); // both sides have said goodbye
        }
    }

    /// Something has to be sent again while the test packet is under way: this phone may drop big packets, no more of them.
    fn test_failed(&self, e: &Engine, s: &mut St) {
        if s.test.take().is_some() {
            e.big_failed();
        }
    }

    /// SACK blocks of an ACK. True when there was one.
    fn learn(s: &mut St, o: &[u8]) -> bool {
        let (mut i, mut any) = (0, false);
        while i + 1 < o.len() && o[i] != 0 {
            if o[i] == 1 {
                i += 1;
                continue;
            }
            let l = o[i + 1] as usize;
            if l < 2 || i + l > o.len() {
                break;
            }
            if o[i] == 5 {
                for b in o[i + 2..i + l].chunks_exact(8) {
                    let (mut a, mut z) = (pkt::r32(b, 0), pkt::r32(b, 4));
                    if !before(s.una, a) || !before(a, z) || before(s.nxt, z) {
                        continue; // already covered by the ACK, or nonsense
                    }
                    any = true;
                    s.have.retain(|r| {
                        let apart = before(r.1, a) || before(z, r.0);
                        if !apart {
                            a = if before(r.0, a) { r.0 } else { a };
                            z = if before(z, r.1) { r.1 } else { z };
                        }
                        apart
                    });
                    if s.have.len() < 64 {
                        let at = s.have.partition_point(|r| before(r.0, a));
                        s.have.insert(at, (a, z));
                    }
                }
            }
            i += l;
        }
        any
    }

    /// Sends what is missing between the ranges the kernel has, each part once per recovery.
    fn holes(&self, e: &Engine, s: &mut St) {
        self.test_failed(e, s);
        let mut at = if before(s.rex, s.una) { s.una } else { s.rex };
        let mut left = 16;
        for i in 0..s.have.len() {
            let (a, z) = s.have[i];
            while before(at, a) && left > 0 {
                let off = at.wrapping_sub(s.una) as usize;
                let n = (a.wrapping_sub(at) as usize).min(s.mss).min(s.tx.len().saturating_sub(off));
                if n == 0 {
                    return;
                }
                self.emit(e, s, ACK, at, off, n, &[]);
                at = at.wrapping_add(n as u32);
                left -= 1;
            }
            if left == 0 {
                break;
            }
            if before(at, z) {
                at = z;
            }
        }
        s.rex = at;
    }

    fn received(&self, e: &Engine, s: &mut St, mut seq: u32, mut data: &[u8], fin: bool) {
        if fin {
            s.fin_at = Some(seq.wrapping_add(data.len() as u32));
        }
        if s.detached {
            // nobody reads it any more: thrown away, but answered, so that the rest of the download still arrives
            let end = seq.wrapping_add(data.len() as u32);
            if before(s.rcv_nxt, end) {
                s.rcv_nxt = end;
            }
        } else {
            if before(seq, s.rcv_nxt) {
                let old = s.rcv_nxt.wrapping_sub(seq) as usize;
                data = &data[old.min(data.len())..];
                seq = s.rcv_nxt;
            }
            if seq == s.rcv_nxt {
                let n = data.len().min(s.rx.free());
                if n > 0 {
                    s.rx.push(&data[..n]);
                    s.rcv_nxt = s.rcv_nxt.wrapping_add(n as u32);
                    s.ack_bytes += n;
                    self.fill_holes(s);
                    self.rd.notify_one();
                }
            } else if !data.is_empty() && !before(s.adv, seq.wrapping_add(data.len() as u32)) {
                // a packet was lost (the interface's queue was full): kept, and the kernel is told at once what is missing
                let at = s.ooo.partition_point(|x| before(x.0, seq));
                if s.ooo.get(at).map_or(true, |x| x.0 != seq) {
                    s.ooo.insert(at, (seq, data.to_vec()));
                }
                self.ack(e, s);
                return;
            }
        }
        self.end_reached(s);
        s.ack_due = true;
        // a long upload: the kernel must not run out of window while the batch is read
        if s.ack_bytes >= RX_MAX / 4 {
            self.ack(e, s);
        }
        if s.fin_acked && s.rx_fin {
            self.ack(e, s);
            self.die(e, s);
        }
    }

    /// Everything up to the app's FIN is here.
    fn end_reached(&self, s: &mut St) {
        if s.fin_at == Some(s.rcv_nxt) && !s.rx_fin {
            s.rcv_nxt = s.rcv_nxt.wrapping_add(1);
            s.rx_fin = true;
            s.ack_due = true;
            self.rd.notify_one();
        }
    }

    fn fill_holes(&self, s: &mut St) {
        while let Some((q, _)) = s.ooo.first() {
            if before(s.rcv_nxt, *q) {
                return;
            }
            let (q, d) = s.ooo.remove(0);
            let old = s.rcv_nxt.wrapping_sub(q) as usize;
            if old < d.len() {
                let n = (d.len() - old).min(s.rx.free());
                s.rx.push(&d[old..old + n]);
                s.rcv_nxt = s.rcv_nxt.wrapping_add(n as u32);
                if n < d.len() - old {
                    return;
                }
            }
        }
    }

    // ------------------------------------------------------------------ packets to the app

    fn window(s: &mut St) -> u16 {
        let shift = if s.ws_tx.is_some() { WS } else { 0 };
        let mut w = if s.detached { RX_MAX } else { s.rx.free() };
        // never take back what was promised
        let promised = s.adv.wrapping_sub(s.rcv_nxt) as i32;
        w = w.max(promised.max(0) as usize).min(0xffff << shift) >> shift;
        s.adv = s.rcv_nxt.wrapping_add((w << shift) as u32);
        w as u16
    }

    /// One segment: `n` bytes from `off` in the send queue (= sequence number `seq`).
    fn emit(&self, e: &Engine, s: &mut St, flags: u8, seq: u32, off: usize, n: usize, opts: &[u8]) {
        let wnd = if flags & SYN != 0 { RX_MAX.min(0xffff) as u16 } else { Self::window(s) };
        let hl = 20 + opts.len();
        let k = &self.key;
        let mut b = [0u8; 80];
        pkt::w16(&mut b, 20, k.dport);
        pkt::w16(&mut b, 22, k.sport);
        pkt::w32(&mut b, 24, seq);
        pkt::w32(&mut b, 28, s.rcv_nxt);
        b[32] = (hl as u8 / 4) << 4;
        b[33] = flags;
        pkt::w16(&mut b, 34, wnd);
        b[40..20 + hl].copy_from_slice(opts);
        let (x, y) = s.tx.get(off, n);
        let c = pkt::checksum3(&b[20..20 + hl], x, y, pkt::TCP, k.dst, k.src);
        b[36..38].copy_from_slice(&c);
        pkt::ip_header(&mut b, 20 + hl + n, e.next_id(), 0x4000, pkt::TCP, k.dst, k.src);
        // straight from the send queue: no second copy
        e.write3(&b[..20 + hl], x, y);
        s.ack_due = false;
        s.ack_bytes = 0;
    }

    fn syn_ack(&self, e: &Engine, s: &mut St) {
        let mut o = Vec::with_capacity(12);
        o.extend_from_slice(&[2, 4]);
        o.extend_from_slice(&((e.mtu - 40) as u16).to_be_bytes());
        if s.sack {
            o.extend_from_slice(&[1, 1, 4, 2]);
        }
        if s.ws_tx.is_some() {
            o.extend_from_slice(&[1, 3, 3, WS]);
        }
        let iss = s.una;
        s.adv = s.rcv_nxt.wrapping_add(0xffff);
        self.emit(e, s, SYN | ACK, iss, 0, 0, &o);
        self.arm(e, s);
    }

    fn ack(&self, e: &Engine, s: &mut St) {
        let nxt = s.nxt;
        if s.ooo.is_empty() || !s.sack {
            return self.emit(e, s, ACK, nxt, 0, 0, &[]);
        }
        // what lies behind the hole (at most 3 ranges), so that only the missing part is sent again
        let mut r: Vec<(u32, u32)> = Vec::new();
        for (q, d) in &s.ooo {
            let end = q.wrapping_add(d.len() as u32);
            match r.last_mut() {
                Some(l) if !before(l.1, *q) => {
                    if before(l.1, end) {
                        l.1 = end;
                    }
                }
                _ => r.push((*q, end)),
            }
        }
        r.truncate(3);
        let mut o = vec![1, 1, 5, 2 + 8 * r.len() as u8];
        for (a, b) in r {
            o.extend_from_slice(&a.to_be_bytes());
            o.extend_from_slice(&b.to_be_bytes());
        }
        self.emit(e, s, ACK, nxt, 0, 0, &o);
    }

    /// Sends what the app's window has room for.
    fn push(&self, e: &Engine, s: &mut St) {
        if s.phase != Phase::Open {
            return;
        }
        while !s.fin_sent {
            let flight = s.nxt.wrapping_sub(s.una) as usize;
            let left = s.tx.len() - flight;
            let seq = s.nxt;
            if left == 0 {
                if s.fin_q {
                    self.emit(e, s, FIN | ACK, seq, 0, 0, &[]);
                    s.nxt = seq.wrapping_add(1);
                    s.fin_sent = true;
                }
                break;
            }
            let mut most = s.mss;
            if left > most {
                match e.big(self.key.src) {
                    Big::Yes => most = BIG,
                    Big::Test if s.test.is_none() => most = BIG,
                    _ => {}
                }
            }
            let n = left.min(most).min(s.wnd.saturating_sub(flight));
            if n > s.mss && e.big(self.key.src) == Big::Test {
                s.test = Some(seq.wrapping_add(n as u32));
            }
            if n == 0 || (n < s.mss && n < left && flight > 0) {
                break; // full, or not worth a tiny packet: the app's next ACK goes on
            }
            self.emit(e, s, if n == left { ACK | PSH } else { ACK }, seq, flight, n, &[]);
            s.nxt = seq.wrapping_add(n as u32);
        }
        self.arm(e, s);
    }

    /// The oldest segment without an answer once more; nothing under way = asks for the window.
    fn again(&self, e: &Engine, s: &mut St) {
        let flight = s.nxt.wrapping_sub(s.una) as usize;
        if flight > 0 {
            self.test_failed(e, s);
        }
        let data = if s.fin_sent && flight > 0 { flight - 1 } else { flight };
        let una = s.una;
        if data > 0 {
            let n = data.min(s.mss);
            self.emit(e, s, ACK | PSH, una, 0, n, &[]);
        } else if flight > 0 {
            self.emit(e, s, FIN | ACK, una, 0, 0, &[]);
        } else {
            self.emit(e, s, ACK, una.wrapping_sub(1), 0, 0, &[]);
        }
    }

    fn arm(&self, e: &Engine, s: &mut St) {
        let wait = s.phase == Phase::Syn || s.nxt != s.una || s.tx.len() > 0;
        if !wait {
            s.timer_at = 0;
        } else if s.timer_at == 0 {
            s.timer_at = now_ms() + s.rto;
            e.timer(s.timer_at);
        }
    }

    /// Reader thread: a lost packet, a closed window. Returns when to look again (0 = never).
    pub fn tick(&self, e: &Engine, now: u64) -> u64 {
        let Some(mut g) = self.try_st() else { return now + 20 };
        let s = &mut *g;
        if s.timer_at == 0 || s.phase == Phase::Dead {
            return 0;
        }
        if now < s.timer_at {
            return s.timer_at;
        }
        if now.saturating_sub(s.heard) > GONE || (s.phase == Phase::Syn && s.rto > 2000) {
            self.reset(e, s);
            return 0;
        }
        if s.phase == Phase::Syn {
            self.syn_ack(e, s);
        } else {
            self.again(e, s);
            s.rex = s.una; // what was sent again got lost too
            if s.nxt != s.una {
                // perhaps everything under way is lost: each answer brings the next piece at once, not one piece per timeout
                s.recover = Some(s.nxt);
            }
        }
        s.rto = (s.rto * 2).min(RTO_MAX);
        s.timer_at = now + s.rto;
        s.timer_at
    }

    fn die(&self, e: &Engine, s: &mut St) {
        s.phase = Phase::Dead;
        s.timer_at = 0;
        if !s.rx_fin || !s.fin_acked {
            s.rx.clear(); // broken off: nobody may take it for complete
        }
        s.tx.clear();
        s.ooo = Vec::new();
        self.rd.notify_all();
        self.wr.notify_all();
        e.gone(self);
    }

    fn reset(&self, e: &Engine, s: &mut St) {
        if s.phase != Phase::Dead {
            let nxt = s.nxt;
            self.emit(e, s, RST | ACK, nxt, 0, 0, &[]);
            self.die(e, s);
        }
    }

    // ------------------------------------------------------------------ Java threads

    /// Waits for data of the app; `take(offset, slice)` gets up to `max` bytes.
    pub fn read(&self, e: &Engine, max: usize, mut take: impl FnMut(usize, &[u8])) -> Read {
        let mut s = lock(&self.st);
        loop {
            self.finish(e, &mut s);
            if !s.rx.is_empty() {
                break;
            }
            if s.rx_fin {
                return Read::Eof;
            }
            if s.phase == Phase::Dead || s.detached {
                return Read::Reset;
            }
            s = self.rd.wait(s).unwrap_or_else(|p| p.into_inner());
        }
        let n = s.rx.len().min(max);
        let (x, y) = s.rx.get(0, n);
        take(0, x);
        if !y.is_empty() {
            take(x.len(), y);
        }
        s.rx.consume(n);
        if !s.ooo.is_empty() {
            self.fill_holes(&mut s);
            self.end_reached(&mut s);
        }
        // the window was nearly closed and is open again: the kernel waits for this
        let known = s.adv.wrapping_sub(s.rcv_nxt) as i32;
        if s.phase == Phase::Open && !s.rx_fin && known < (RX_MAX / 4) as i32 && s.rx.free() >= RX_MAX / 2 {
            s.ack_due = true;
        }
        self.finish(e, &mut s);
        Read::Data(n)
    }

    /// Queues data for the app and sends it; waits while the app does not read. False = the connection is gone.
    pub fn write(&self, e: &Engine, len: usize, mut fill: impl FnMut(usize, &mut [u8])) -> bool {
        let mut at = 0;
        while at < len {
            let mut s = lock(&self.st);
            loop {
                self.finish(e, &mut s);
                if s.phase == Phase::Dead || s.detached || s.fin_q {
                    return false;
                }
                if s.tx.free() >= (len - at).min(CHUNK) {
                    break;
                }
                s = self.wr.wait(s).unwrap_or_else(|p| p.into_inner());
            }
            let n = (len - at).min(CHUNK);
            s.tx.push_with(n, |o, d| fill(at + o, d));
            at += n;
            self.push(e, &mut s);
            self.finish(e, &mut s);
        }
        self.used.store(now_ms(), Ordering::Relaxed);
        true
    }

    /// The server has sent everything.
    pub fn fin(&self, e: &Engine) {
        let mut s = lock(&self.st);
        if s.phase != Phase::Dead && !s.fin_q {
            s.fin_q = true;
            self.push(e, &mut s);
        }
        self.finish(e, &mut s);
    }

    /// Java is done with it. `hard`: a reset, the app sees a broken connection and connects again at once.
    pub fn close(&self, e: &Engine, hard: bool) {
        let mut s = lock(&self.st);
        if s.phase == Phase::Dead {
            return;
        }
        if hard {
            return self.reset(e, &mut s);
        }
        s.fin_q = true;
        s.detached = true;
        s.rx.clear();
        s.ooo = Vec::new();
        self.push(e, &mut s);
        self.finish(e, &mut s);
        self.rd.notify_all();
        self.wr.notify_all();
        if s.fin_acked && s.rx_fin {
            self.die(e, &mut s);
        }
    }
}

/// Longest wait of the reader when a connection was busy at the end of a batch.
pub const BUSY_WAIT: Duration = Duration::from_millis(1);

impl Flow {
    /// The same SYN again (our answer got lost), not a new connection from the same port.
    pub fn same_syn(&self, seq: u32) -> bool {
        match self.try_st() {
            Some(s) => s.phase == Phase::Syn && seq.wrapping_add(1) == s.rcv_nxt,
            None => false,
        }
    }

    pub fn dead(&self) -> bool {
        lock(&self.st).phase == Phase::Dead
    }

    /// Ends without a word to the app's side.
    pub fn abandon(&self, e: &Engine) {
        let mut s = lock(&self.st);
        if s.phase != Phase::Dead {
            self.die(e, &mut s);
        }
    }
}
