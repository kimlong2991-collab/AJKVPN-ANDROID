//! One TCP connection between an app (through the TUN) and a remote host (through a tunnel), in the style of
//! hev-socks5-tunnel's TCP session (same design as the Kotlin hevflow/TcpFlow it replaces):
//!  - the handshake is answered at once (SYN-ACK); the upstream connect happens behind it;
//!  - app -> upstream: segments are queued and written upstream in merged batches; the receive window only re-opens
//!    once the bytes were written upstream, so a slow tunnel back-pressures the app instead of buffering without limit;
//!  - upstream -> app: bytes go into a ring buffer, segments are cut straight from it and stay there until ACKed;
//!  - no Nagle, ACK at once for PSH, delayed ACK otherwise (lwIP rules), RFC 7323 window scaling (256 KB window).

use crate::channel::TcpTun;
use crate::netstack::{FlowKey, Stack};
use crate::pkt::{self, ACK, FIN, PSH, RST, SYN};
use crate::util::*;
use std::collections::VecDeque;
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

const OUR_MSS: usize = 1380; // TUN MTU is 1420
const SND_INIT: usize = 16 * 1024; // ring starts small and grows on demand
// Download buffer: every flow may always hold SND_MIN; a busy download grows to SND_MAX while all flows together hold
// less than SND_BUDGET. Bytes in flight to the app are bounded by this buffer, so 256 KB capped one download at
// 256 KB per round trip through the TUN; 1 MB lets a single download (Telegram file, video) go several times faster.
const SND_MIN: usize = 256 * 1024;
const SND_MAX: usize = 1024 * 1024;
const SND_BUDGET: usize = 16 * 1024 * 1024;
static DOWN_BUF: std::sync::atomic::AtomicUsize = std::sync::atomic::AtomicUsize::new(0); // all flows' buffered bytes
const RCV_WND: usize = 512 * 1024; // receive window when the app offers window scaling (uploads)
const RCV_SHIFT: u32 = 4; // 512 KB / 2^4 fits the 16 bit field
const NO_SCALE_WND: usize = 65535;
const UP_BATCH: usize = 16300; // + AEAD and WS overhead still fits one 16 KB TLS record
const IDLE_MS: i64 = 15 * 60 * 1000;
const HANDSHAKE_MS: i64 = 20000;
const CONNECT_MS: i64 = 20000;
const DELACK_MS: i64 = 100;
const BUFFER_RELEASE_MS: i64 = 1000;
const INIT_RTO: i64 = 1000;
const MAX_RTO: i64 = 8000;
const MAX_RETRIES: u32 = 8;

// ---------------------------------------------------------------------- ring buffer

struct Ring {
    buf: Vec<u8>,
    head: usize,
    size: usize,
}

impl Ring {
    fn new() -> Ring {
        Ring { buf: Vec::new(), head: 0, size: 0 }
    }
    fn free(&self) -> usize {
        let max = if DOWN_BUF.load(std::sync::atomic::Ordering::Relaxed) < SND_BUDGET { SND_MAX } else { SND_MIN };
        max.saturating_sub(self.size)
    }
    fn ensure(&mut self, need: usize) {
        if need <= self.buf.len() {
            return;
        }
        let cap = SND_MAX.min((self.buf.len() * 2).max(need).max(SND_INIT));
        let mut nb = vec![0u8; cap];
        self.peek(&mut nb[..self.size], 0);
        self.buf = nb;
        self.head = 0;
    }
    fn write(&mut self, src: &[u8]) -> usize {
        let n = src.len().min(self.free());
        if n == 0 {
            return 0;
        }
        self.ensure(self.size + n);
        let cap = self.buf.len();
        let tail = (self.head + self.size) % cap;
        let first = n.min(cap - tail);
        self.buf[tail..tail + first].copy_from_slice(&src[..first]);
        if first < n {
            self.buf[..n - first].copy_from_slice(&src[first..n]);
        }
        self.size += n;
        DOWN_BUF.fetch_add(n, std::sync::atomic::Ordering::Relaxed);
        n
    }
    /// Copies dst.len() bytes starting `rel` bytes after the oldest one.
    fn peek(&self, dst: &mut [u8], rel: usize) {
        let len = dst.len();
        if len == 0 {
            return;
        }
        let cap = self.buf.len();
        let start = (self.head + rel) % cap;
        let first = len.min(cap - start);
        dst[..first].copy_from_slice(&self.buf[start..start + first]);
        if first < len {
            dst[first..].copy_from_slice(&self.buf[..len - first]);
        }
    }
    fn release(&mut self, n: usize) {
        let k = n.min(self.size);
        if k == 0 {
            return;
        }
        self.head = (self.head + k) % self.buf.len();
        self.size -= k;
        DOWN_BUF.fetch_sub(k, std::sync::atomic::Ordering::Relaxed);
        if self.size == 0 {
            self.head = 0;
        }
    }
    fn trim(&mut self) {
        if self.size == 0 && self.buf.len() > SND_INIT {
            self.buf = Vec::new();
            self.head = 0;
        }
    }
    fn clear(&mut self) {
        DOWN_BUF.fetch_sub(self.size, std::sync::atomic::Ordering::Relaxed);
        self.size = 0;
        self.head = 0;
        self.buf = Vec::new();
    }
}

// ---------------------------------------------------------------------- flow

enum Up {
    Data(Vec<u8>),
    Eof,
}

struct St {
    syn_ack_sent: bool,
    established: bool,
    closed: bool,
    fin_sent: bool,
    fin_acked: bool,
    peer_fin: bool,
    down_eof: bool,
    poison: bool,
    iss: u32,
    snd_una: u32,
    rcv_nxt: u32,
    mss: usize,
    peer_wnd: usize,
    peer_shift: u32,
    our_shift: u32,
    rcv_cap: usize,
    ws_ok: bool,
    down: Ring,
    sent_off: usize,
    dup_acks: u32,
    retries: u32,
    rto: i64,
    created: i64,
    last_activity: i64,
    last_progress: i64,
    up_q: VecDeque<Up>,
    up_pending: usize,
    last_adv_wnd: usize,
    ack_pending: u32,
    ack_since: i64,
    tunnel: Option<Arc<dyn TcpTun>>,
}

pub struct TcpFlow {
    st: Arc<Stack>,
    key: FlowKey,
    c_ip: u32,
    c_port: u16,
    s_ip: u32,
    s_port: u16,
    m: Mutex<St>,
    cv: Condvar,
}

impl TcpFlow {
    pub fn new(st: Arc<Stack>, key: FlowKey) -> Arc<TcpFlow> {
        let t = now_ms();
        Arc::new(TcpFlow {
            st,
            key,
            c_ip: key.src,
            c_port: key.sport,
            s_ip: key.dst,
            s_port: key.dport,
            m: Mutex::new(St {
                syn_ack_sent: false,
                established: false,
                closed: false,
                fin_sent: false,
                fin_acked: false,
                peer_fin: false,
                down_eof: false,
                poison: false,
                iss: 0,
                snd_una: 0,
                rcv_nxt: 0,
                mss: OUR_MSS,
                peer_wnd: 0,
                peer_shift: 0,
                our_shift: 0,
                rcv_cap: NO_SCALE_WND,
                ws_ok: false,
                down: Ring::new(),
                sent_off: 0,
                dup_acks: 0,
                retries: 0,
                rto: INIT_RTO,
                created: t,
                last_activity: t,
                last_progress: t,
                up_q: VecDeque::new(),
                up_pending: 0,
                last_adv_wnd: NO_SCALE_WND,
                ack_pending: 0,
                ack_since: 0,
                tunnel: None,
            }),
            cv: Condvar::new(),
        })
    }

    /// Last time a packet went either way (the stack evicts the oldest one first when it is full).
    pub fn idle_since(&self) -> i64 {
        lock(&self.m).last_activity
    }

    // ------------------------------------------------------------------ handshake

    /// `peer_wscale`: the app's window scale option, or None when it did not offer one.
    pub fn on_syn(self: &Arc<Self>, seq: u32, peer_mss: usize, peer_wscale: Option<u8>) {
        {
            let mut s = lock(&self.m);
            s.rcv_nxt = seq.wrapping_add(1);
            s.iss = rand_u32() | 1;
            s.snd_una = s.iss.wrapping_add(1);
            s.mss = OUR_MSS.min(if peer_mss > 0 { peer_mss } else { 536 });
            if let Some(w) = peer_wscale {
                s.ws_ok = true;
                s.peer_shift = (w as u32).min(14);
                s.our_shift = RCV_SHIFT;
                s.rcv_cap = RCV_WND;
            }
            self.send_syn_ack(&mut s);
        }
        let me = self.clone();
        spawn("ajk-flow", move || me.connect_and_read());
    }

    fn send_syn_ack(&self, s: &mut St) {
        s.syn_ack_sent = true;
        let iss = s.iss;
        self.send(s, SYN | ACK, iss, None, 0, true);
    }

    // ------------------------------------------------------------------ upstream side

    fn connect_and_read(self: Arc<Self>) {
        let host = ip_string(self.s_ip);
        let t = match self.st.up.open_tcp(&host, self.s_port) {
            Ok(t) => t,
            Err(_) => {
                self.fail();
                return;
            }
        };
        {
            let mut s = lock(&self.m);
            if s.closed {
                drop(s);
                t.close();
                return;
            }
            s.tunnel = Some(t.clone());
        }
        let w = self.clone();
        let wt = t.clone();
        spawn("ajk-flow-w", move || w.writer_loop(wt));
        loop {
            match t.read() {
                Ok(Some(d)) => {
                    self.st.add_down(d.len());
                    if !self.on_down(&d) {
                        return;
                    }
                }
                Ok(None) => {
                    let mut s = lock(&self.m);
                    s.down_eof = true;
                    self.pump(&mut s);
                    return;
                }
                Err(_) => {
                    self.fail();
                    return;
                }
            }
        }
    }

    /// Forward splice: queued segments are merged into one upstream write (one AEAD frame, one WebSocket frame).
    fn writer_loop(self: Arc<Self>, t: Arc<dyn TcpTun>) {
        loop {
            let (batch, eof) = {
                let g = lock(&self.m);
                let (mut s, _) = wait_until(&self.cv, g, None, |s| s.poison || !s.up_q.is_empty());
                if s.poison {
                    return;
                }
                match s.up_q.pop_front().unwrap() {
                    Up::Eof => (Vec::new(), true),
                    Up::Data(mut d) => {
                        while let Some(Up::Data(n)) = s.up_q.front() {
                            if d.len() + n.len() > UP_BATCH {
                                break;
                            }
                            if let Some(Up::Data(n)) = s.up_q.pop_front() {
                                d.extend_from_slice(&n);
                            }
                        }
                        (d, false)
                    }
                }
            };
            if eof {
                if t.shutdown_output().is_err() {
                    self.fail();
                }
                return;
            }
            if t.write(&batch).is_err() {
                self.fail();
                return;
            }
            self.st.add_up(batch.len());
            let mut s = lock(&self.m);
            s.up_pending -= batch.len();
            if s.closed {
                return;
            }
            let w = Self::adv_wnd(&s);
            if w - s.last_adv_wnd.min(w) >= RCV_WND / 8 || (s.last_adv_wnd < 2 * s.mss && w >= 2 * s.mss) {
                self.send_ack(&mut s);
            }
        }
    }

    /// Downstream bytes: blocks (back-pressure) while the ring is full. false if the flow is closed.
    fn on_down(&self, d: &[u8]) -> bool {
        let mut off = 0;
        let mut s = lock(&self.m);
        while off < d.len() {
            // the shared budget is freed by other flows too: look again every 20 ms
            let deadline = Instant::now() + Duration::from_millis(20);
            let (g, _) = wait_until(&self.cv, s, Some(deadline), |s| s.closed || s.down.free() > 0);
            s = g;
            if s.closed {
                return false;
            }
            off += s.down.write(&d[off..]);
            self.pump(&mut s);
        }
        true
    }

    // ------------------------------------------------------------------ segments from the app

    pub fn on_segment(&self, flags: u8, seq: u32, ack: u32, wnd: usize, p: &[u8]) {
        let mut s = lock(&self.m);
        if s.closed {
            return;
        }
        let now = now_ms();
        s.last_activity = now;
        if flags & RST != 0 {
            self.close_locked(&mut s);
            return;
        }
        if flags & SYN != 0 {
            if !s.established {
                self.send_syn_ack(&mut s);
            }
            return;
        }
        if flags & ACK == 0 {
            return;
        }
        if !s.established {
            if ack != s.iss.wrapping_add(1) {
                return;
            }
            s.established = true;
            s.last_progress = now;
        }
        self.process_ack(&mut s, flags, ack, wnd, p.len(), now);

        let mut ack_now = false;
        if !p.is_empty() {
            if !s.peer_fin {
                let diff = seq.wrapping_sub(s.rcv_nxt) as i32;
                if diff == 0 {
                    if Self::accept(&mut s, p) {
                        // lwIP: ACK at once for PSH or every second segment, else delay
                        s.ack_pending += 1;
                        if flags & PSH != 0 || s.ack_pending >= 2 || Self::adv_wnd(&s) < 4 * s.mss {
                            ack_now = true;
                        } else if s.ack_since == 0 {
                            s.ack_since = now;
                        }
                    } else {
                        ack_now = true; // window full: tell the app where we are
                    }
                } else {
                    // duplicate, partly old or out of order: acknowledge what we have (dup ACK)
                    let len = p.len() as i64;
                    if diff < 0 && diff as i64 + len > 0 {
                        let skip = (-diff) as usize;
                        Self::accept(&mut s, &p[skip..]);
                    }
                    ack_now = true;
                }
            } else {
                ack_now = true;
            }
        }
        if flags & FIN != 0 {
            if !s.peer_fin && seq.wrapping_add(p.len() as u32) == s.rcv_nxt {
                s.peer_fin = true;
                s.rcv_nxt = s.rcv_nxt.wrapping_add(1);
                s.up_q.push_back(Up::Eof);
            }
            ack_now = true;
        }
        if ack_now && !s.closed {
            self.send_ack(&mut s);
        }
        if s.fin_acked && s.peer_fin {
            self.close_locked(&mut s);
        }
        drop(s);
        self.cv.notify_all();
    }

    /// Queues in-order data for the writer; takes only what fits the window. false if nothing was taken.
    fn accept(s: &mut St, p: &[u8]) -> bool {
        let n = p.len().min(Self::adv_wnd(s));
        if n == 0 {
            return false;
        }
        s.rcv_nxt = s.rcv_nxt.wrapping_add(n as u32);
        s.up_pending += n;
        s.up_q.push_back(Up::Data(p[..n].to_vec()));
        true
    }

    fn process_ack(&self, s: &mut St, flags: u8, ack: u32, wnd: usize, len: usize, now: i64) {
        let new_wnd = wnd << s.peer_shift;
        let wnd_changed = new_wnd != s.peer_wnd;
        s.peer_wnd = new_wnd;
        let outstanding = s.sent_off + s.fin_sent as usize;
        let adv = ack.wrapping_sub(s.snd_una) as i32;
        if adv > 0 && (adv as usize) <= outstanding {
            let data_acked = (adv as usize).min(s.sent_off);
            s.down.release(data_acked); // the ring is freed as the app acknowledges
            s.sent_off -= data_acked;
            s.snd_una = s.snd_una.wrapping_add(adv as u32);
            if s.fin_sent && adv as usize > data_acked {
                s.fin_acked = true;
            }
            s.dup_acks = 0;
            s.retries = 0;
            s.rto = INIT_RTO;
            s.last_progress = now;
            self.cv.notify_all();
        } else if adv == 0 && outstanding > 0 && len == 0 && !wnd_changed && flags & (SYN | FIN) == 0 {
            // only a bare duplicate ACK counts (RFC 5681)
            s.dup_acks += 1;
            if s.dup_acks == 3 {
                self.retransmit(s);
            }
        }
        self.pump(s);
    }

    // ------------------------------------------------------------------ sending to the app

    fn pump(&self, s: &mut St) {
        if !s.established || s.closed {
            return;
        }
        loop {
            let inflight = s.sent_off + s.fin_sent as usize;
            let wnd_left = s.peer_wnd as i64 - inflight as i64;
            let avail = s.down.size - s.sent_off;
            if avail > 0 && wnd_left > 0 && !s.fin_sent {
                let n = avail.min(s.mss).min(wnd_left as usize);
                let push = if n == avail { PSH } else { 0 };
                let seq = s.snd_una.wrapping_add(s.sent_off as u32);
                let off = s.sent_off;
                self.send(s, ACK | push, seq, Some(off), n, false);
                s.sent_off += n;
                continue;
            }
            if avail == 0 && s.down_eof && !s.fin_sent {
                let seq = s.snd_una.wrapping_add(s.sent_off as u32);
                self.send(s, FIN | ACK, seq, None, 0, false);
                s.fin_sent = true;
            }
            return;
        }
    }

    fn retransmit(&self, s: &mut St) {
        if s.sent_off > 0 {
            let n = s.mss.min(s.sent_off);
            let una = s.snd_una;
            self.send(s, ACK | PSH, una, Some(0), n, false);
        } else if s.fin_sent && !s.fin_acked {
            let una = s.snd_una;
            self.send(s, FIN | ACK, una, None, 0, false);
        }
    }

    fn adv_wnd(s: &St) -> usize {
        s.rcv_cap.saturating_sub(s.up_pending)
    }

    fn send_ack(&self, s: &mut St) {
        let seq = s.snd_una.wrapping_add(s.sent_off as u32).wrapping_add(s.fin_sent as u32);
        self.send(s, ACK, seq, None, 0, false);
    }

    fn send_rst(&self, s: &mut St) {
        let seq = s.snd_una.wrapping_add(s.sent_off as u32);
        self.send(s, RST | ACK, seq, None, 0, false);
    }

    /// Builds one segment and writes it to the TUN. `ring_off`: where the payload starts in the downstream ring.
    fn send(&self, s: &mut St, flags: u8, seq: u32, ring_off: Option<usize>, d_len: usize, syn_opts: bool) {
        let opt_len = if !syn_opts {
            0
        } else if s.ws_ok {
            8
        } else {
            4
        };
        let tcp_hdr = 20 + opt_len;
        let total = 20 + tcp_hdr + d_len;
        let mut b = vec![0u8; total];
        pkt::ip_header(&mut b, total, self.st.next_id(), pkt::TCP, self.s_ip, self.c_ip);
        put16(&mut b, 20, self.s_port as usize);
        put16(&mut b, 22, self.c_port as usize);
        put32(&mut b, 24, seq);
        put32(&mut b, 28, if flags & ACK != 0 { s.rcv_nxt } else { 0 });
        b[32] = ((tcp_hdr / 4) << 4) as u8;
        b[33] = flags;
        let w = Self::adv_wnd(s);
        // the window in a SYN is never scaled (RFC 7323)
        let field = if syn_opts { w.min(NO_SCALE_WND) } else { (w >> s.our_shift).min(65535) };
        s.last_adv_wnd = if syn_opts { field } else { field << s.our_shift };
        put16(&mut b, 34, field);
        if syn_opts {
            b[40] = 2;
            b[41] = 4;
            put16(&mut b, 42, OUR_MSS);
            if s.ws_ok {
                b[44] = 1; // NOP
                b[45] = 3;
                b[46] = 3; // window scale, length 3
                b[47] = s.our_shift as u8;
            }
        }
        if let Some(off) = ring_off {
            if d_len > 0 {
                s.down.peek(&mut b[20 + tcp_hdr..20 + tcp_hdr + d_len], off);
            }
        }
        let c = pkt::transport_checksum(&b, pkt::TCP, self.s_ip, self.c_ip, tcp_hdr + d_len);
        put16(&mut b, 36, c as usize);
        if flags & ACK != 0 {
            s.ack_pending = 0;
            s.ack_since = 0;
        }
        self.st.write_packet(&b);
        s.last_activity = now_ms();
    }

    // ------------------------------------------------------------------ timers / teardown

    pub fn tick(&self, now: i64) {
        let mut s = lock(&self.m);
        if s.closed {
            return;
        }
        if !s.established {
            if now - s.created > HANDSHAKE_MS {
                self.close_locked(&mut s);
            }
            return;
        }
        if s.tunnel.is_none() && now - s.created > CONNECT_MS {
            self.send_rst(&mut s);
            self.close_locked(&mut s);
            return;
        }
        if now - s.last_activity > IDLE_MS {
            self.send_rst(&mut s);
            self.close_locked(&mut s);
            return;
        }
        if s.ack_pending > 0 && s.ack_since != 0 && now - s.ack_since >= DELACK_MS {
            self.send_ack(&mut s);
        }
        let inflight = s.sent_off + s.fin_sent as usize;
        if inflight > 0 && !s.fin_acked {
            if now - s.last_progress > s.rto {
                self.retransmit(&mut s);
                s.last_progress = now;
                s.rto = (s.rto * 2).min(MAX_RTO);
                s.retries += 1;
                if s.retries > MAX_RETRIES {
                    self.send_rst(&mut s);
                    self.close_locked(&mut s);
                }
            }
        } else if s.peer_wnd == 0 && s.down.size > s.sent_off && now - s.last_progress > 1500 {
            // zero-window probe: one byte beyond the window
            let seq = s.snd_una.wrapping_add(s.sent_off as u32);
            let off = s.sent_off;
            self.send(&mut s, ACK, seq, Some(off), 1, false);
            s.last_progress = now;
        }
        if s.down.size == 0 && now - s.last_activity > BUFFER_RELEASE_MS {
            s.down.trim();
        }
    }

    /// Tunnel failed or refused: reset the app's connection.
    pub fn fail(&self) {
        let mut s = lock(&self.m);
        if s.closed {
            return;
        }
        if s.syn_ack_sent {
            self.send_rst(&mut s);
        }
        self.close_locked(&mut s);
    }

    fn close_locked(&self, s: &mut St) {
        if s.closed {
            return;
        }
        s.closed = true;
        s.poison = true;
        s.up_q.clear();
        s.down.clear();
        self.st.flow_closed(&self.key, self);
        if let Some(t) = s.tunnel.take() {
            spawn("ajk-flow-close", move || t.close());
        }
        self.cv.notify_all();
    }

    /// Used when the whole stack stops: no RST.
    pub fn shutdown_silently(&self) {
        let t = {
            let mut s = lock(&self.m);
            if s.closed {
                return;
            }
            s.closed = true;
            s.poison = true;
            s.tunnel.take()
        };
        self.cv.notify_all();
        if let Some(t) = t {
            t.close();
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn ring_wraps() {
        let mut r = Ring::new();
        let data: Vec<u8> = (0..40000u32).map(|x| x as u8).collect();
        assert_eq!(r.write(&data), data.len());
        r.release(30000);
        assert_eq!(r.write(&data[..20000]), 20000);
        let mut out = vec![0u8; 30000];
        r.peek(&mut out, 0);
        assert_eq!(&out[..10000], &data[30000..]);
        assert_eq!(&out[10000..], &data[..20000]);
    }
}
