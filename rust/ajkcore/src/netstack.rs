//! Userspace IPv4 network stack ("tun2socks"): terminates the TCP connections coming out of the Android TUN device and
//! forwards every flow through an upstream. DNS (UDP 53) goes to the DNS proxy; other UDP is relayed (games, calls),
//! QUIC (443) is refused with ICMP port-unreachable unless allowed, IPv6 is refused with ICMPv6 unreachable, so apps
//! fall back to TCP / IPv4 at once instead of waiting for a timeout.

use crate::channel::Upstream;
use crate::dnsproxy::DnsProxy;
use crate::pkt::{self, ACK, FIN, RST, SYN};
use crate::tcpflow::TcpFlow;
use crate::udprelay::UdpRelay;
use crate::util::*;
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};

#[derive(Clone, Copy, PartialEq, Eq, Hash, Debug)]
pub struct FlowKey {
    pub src: u32,
    pub sport: u16,
    pub dst: u32,
    pub dport: u16,
}

/// Where packets for the device go (the TUN file descriptor in the app, a capture in tests).
pub type Sink = Box<dyn Fn(&[u8]) + Send + Sync>;

pub struct Stack {
    pub up: Arc<dyn Upstream>,
    sink: Sink,
    flows: Mutex<HashMap<FlowKey, Arc<TcpFlow>>>,
    pub relay: UdpRelay,
    pub dns: DnsProxy,
    ip_id: AtomicU16,
    stopped: AtomicBool,
    allow_quic: AtomicBool,
    max_flows: AtomicUsize,
    pub bytes_up: AtomicU64,
    pub bytes_down: AtomicU64,
}

pub const DEFAULT_MAX_FLOWS: usize = 600;

impl Stack {
    /// `slow_dns`: the transport is a DNS tunnel (dns / dns2 / vdns): looser DNS proxy timers.
    pub fn new(up: Arc<dyn Upstream>, sink: Sink, slow_dns: bool) -> Arc<Stack> {
        let s = Arc::new(Stack {
            up,
            sink,
            flows: Mutex::new(HashMap::new()),
            relay: UdpRelay::default(),
            dns: DnsProxy::new(slow_dns),
            ip_id: AtomicU16::new(rand_u32() as u16),
            stopped: AtomicBool::new(false),
            allow_quic: AtomicBool::new(false),
            max_flows: AtomicUsize::new(DEFAULT_MAX_FLOWS),
            bytes_up: AtomicU64::new(0),
            bytes_down: AtomicU64::new(0),
        });
        let w = Arc::downgrade(&s);
        spawn("ajk-net-timer", move || loop {
            std::thread::sleep(std::time::Duration::from_millis(250));
            let Some(s) = w.upgrade() else { return };
            if s.stopped.load(Ordering::Relaxed) {
                return;
            }
            s.tick();
        });
        s
    }

    pub fn set_allow_quic(&self, on: bool) {
        self.allow_quic.store(on, Ordering::Relaxed);
    }

    pub fn set_dns_cache(&self, on: bool) {
        self.dns.set_cache(on);
    }

    pub fn set_max_flows(&self, n: usize) {
        self.max_flows.store(n.max(16), Ordering::Relaxed);
    }

    /// Opens the DNS tunnel to these resolver IPs now so the first lookup does not pay for the connection.
    pub fn warm_dns(self: &Arc<Self>, resolvers: &[String]) {
        for r in resolvers {
            if let Some(b) = parse_ipv4(r) {
                self.dns.warm(self, u32::from_be_bytes(b));
            }
        }
    }

    pub fn add_up(&self, n: usize) {
        self.bytes_up.fetch_add(n as u64, Ordering::Relaxed);
    }

    pub fn add_down(&self, n: usize) {
        self.bytes_down.fetch_add(n as u64, Ordering::Relaxed);
    }

    pub fn active_flows(&self) -> usize {
        lock(&self.flows).len()
    }

    pub fn next_id(&self) -> u16 {
        self.ip_id.fetch_add(1, Ordering::Relaxed).wrapping_add(1)
    }

    pub fn write_packet(&self, b: &[u8]) {
        if !self.stopped.load(Ordering::Relaxed) {
            (self.sink)(b);
        }
    }

    pub fn flow_closed(&self, k: &FlowKey, f: &TcpFlow) {
        let mut m = lock(&self.flows);
        if m.get(k).map_or(false, |x| std::ptr::eq(Arc::as_ptr(x), f)) {
            m.remove(k);
        }
    }

    pub fn stop(self: &Arc<Self>) {
        if self.stopped.swap(true, Ordering::Relaxed) {
            return;
        }
        let all: Vec<Arc<TcpFlow>> = lock(&self.flows).drain().map(|(_, f)| f).collect();
        for f in all {
            f.shutdown_silently();
        }
        self.dns.shutdown();
        self.relay.close_all(self);
    }

    fn tick(self: &Arc<Self>) {
        let all: Vec<Arc<TcpFlow>> = lock(&self.flows).values().cloned().collect();
        let now = now_ms();
        for f in all {
            f.tick(now);
        }
        self.dns.tick(self, now);
        self.relay.tick(self, now);
    }

    /// The phone switched network. `hard` = it really moved to another network or got another address: every app
    /// connection rides on a tunnel socket of the OLD path and is reset now, so apps reconnect over the new one.
    /// A soft call only rebuilds the DNS tunnels.
    pub fn network_changed(self: &Arc<Self>, hard: bool) {
        if self.stopped.load(Ordering::Relaxed) {
            return;
        }
        self.dns.reset_all(self);
        if !hard {
            return;
        }
        let all: Vec<Arc<TcpFlow>> = lock(&self.flows).values().cloned().collect();
        for f in all {
            f.fail();
        }
        self.relay.close_all(self);
    }

    // ------------------------------------------------------------------ input from the TUN

    pub fn input(self: &Arc<Self>, p: &[u8]) {
        if self.stopped.load(Ordering::Relaxed) || p.len() < 20 {
            return;
        }
        match p[0] >> 4 {
            6 => return self.v6_unreachable(p),
            4 => {}
            _ => return,
        }
        let ihl = (p[0] & 0xf) as usize * 4;
        if ihl < 20 || p.len() < ihl {
            return;
        }
        let total = u16be(p, 2);
        if total < ihl || total > p.len() {
            return;
        }
        let p = &p[..total];
        if u16be(p, 6) & 0x3fff != 0 {
            return; // fragments are not supported
        }
        let (src, dst) = (u32be(p, 12), u32be(p, 16));
        match p[9] {
            pkt::TCP => self.tcp(p, ihl, src, dst),
            pkt::UDP => self.udp(p, ihl, src, dst),
            _ => {}
        }
    }

    /// IPv6 is not carried (the VPN swallows ::/0 so nothing leaks). An ICMPv6 "unreachable" makes apps that try IPv6
    /// first (Facebook, TikTok on mobile data) switch to IPv4 at once instead of waiting and reporting "no internet".
    fn v6_unreachable(&self, p: &[u8]) {
        if p.len() < 40 {
            return;
        }
        let nh = p[6];
        if nh == 58 || p[24] == 0xff || p[8..24].iter().all(|&x| x == 0) {
            return; // never answer ICMPv6, multicast or an unspecified source
        }
        let orig = p.len().min(128);
        let icmp_len = 8 + orig;
        let mut b = vec![0u8; 40 + icmp_len];
        b[0] = 0x60;
        put16(&mut b, 4, icmp_len);
        b[6] = 58;
        b[7] = 64;
        b[8..24].copy_from_slice(&p[24..40]); // source = the address the app tried to reach
        b[24..40].copy_from_slice(&p[8..24]); // destination = the app
        b[40] = 1; // destination unreachable
        b[41] = if nh == 17 { 4 } else { 0 }; // UDP: port unreachable, else: no route
        b[48..48 + orig].copy_from_slice(&p[..orig]);
        let mut acc = pkt::sum(0, &b[8..40]);
        acc += icmp_len as u64 + 58;
        acc = pkt::sum(acc, &b[40..40 + icmp_len]);
        let c = pkt::fold(acc);
        put16(&mut b, 42, c as usize);
        self.write_packet(&b);
    }

    fn tcp(self: &Arc<Self>, p: &[u8], o: usize, src: u32, dst: u32) {
        if p.len() < o + 20 {
            return;
        }
        let (sport, dport) = (u16be(p, o) as u16, u16be(p, o + 2) as u16);
        let (seq, ack) = (u32be(p, o + 4), u32be(p, o + 8));
        let data_off = (p[o + 12] >> 4) as usize * 4;
        let flags = p[o + 13] & 0x3f;
        let wnd = u16be(p, o + 14);
        if data_off < 20 || o + data_off > p.len() {
            return;
        }
        let payload = &p[o + data_off..];
        let k = FlowKey { src, sport, dst, dport };
        let f = lock(&self.flows).get(&k).cloned();
        if let Some(f) = f {
            f.on_segment(flags, seq, ack, wnd, payload);
            return;
        }
        if flags & SYN != 0 && flags & (ACK | RST) == 0 {
            // full: the flow that has been silent the longest makes room (hev max-session-count)
            loop {
                let (n, victim) = {
                    let m = lock(&self.flows);
                    if m.len() < self.max_flows.load(Ordering::Relaxed) {
                        (m.len(), None)
                    } else {
                        (m.len(), m.values().min_by_key(|f| f.idle_since()).cloned())
                    }
                };
                match victim {
                    None => break,
                    Some(v) => {
                        v.fail();
                        if lock(&self.flows).len() >= n {
                            self.send_rst_for(src, sport, dst, dport, seq, ack, flags, payload.len());
                            return;
                        }
                    }
                }
            }
            let (mut mss, mut wscale) = (0usize, None);
            let mut i = o + 20;
            while i + 1 < o + data_off {
                let kind = p[i];
                if kind == 0 {
                    break;
                }
                if kind == 1 {
                    i += 1;
                    continue;
                }
                let l = p[i + 1] as usize;
                if l < 2 {
                    break;
                }
                if kind == 2 && l == 4 && i + 3 < o + data_off {
                    mss = u16be(p, i + 2);
                }
                if kind == 3 && l == 3 && i + 2 < o + data_off {
                    wscale = Some(p[i + 2]);
                }
                i += l;
            }
            let nf = TcpFlow::new(self.clone(), k);
            lock(&self.flows).insert(k, nf.clone());
            nf.on_syn(seq, mss, wscale);
        } else if flags & RST == 0 {
            self.send_rst_for(src, sport, dst, dport, seq, ack, flags, payload.len());
        }
    }

    /// RFC 793 reset for a segment that belongs to no connection.
    #[allow(clippy::too_many_arguments)]
    fn send_rst_for(&self, src: u32, sport: u16, dst: u32, dport: u16, seq: u32, ack: u32, flags: u8, pay_len: usize) {
        let mut b = vec![0u8; 40];
        let (rseq, rack, rflags) = if flags & ACK != 0 {
            (ack, 0, RST)
        } else {
            let mut a = seq.wrapping_add(pay_len as u32);
            if flags & SYN != 0 {
                a = a.wrapping_add(1);
            }
            if flags & FIN != 0 {
                a = a.wrapping_add(1);
            }
            (0, a, RST | ACK)
        };
        pkt::ip_header(&mut b, 40, self.next_id(), pkt::TCP, dst, src);
        put16(&mut b, 20, dport as usize);
        put16(&mut b, 22, sport as usize);
        put32(&mut b, 24, rseq);
        put32(&mut b, 28, rack);
        b[32] = 0x50;
        b[33] = rflags;
        let c = pkt::transport_checksum(&b, pkt::TCP, dst, src, 20);
        put16(&mut b, 36, c as usize);
        self.write_packet(&b);
    }

    fn udp(self: &Arc<Self>, p: &[u8], o: usize, src: u32, dst: u32) {
        if p.len() < o + 8 {
            return;
        }
        let (sport, dport) = (u16be(p, o) as u16, u16be(p, o + 2) as u16);
        let ulen = u16be(p, o + 4);
        if ulen < 8 || o + ulen > p.len() {
            return;
        }
        let data = p[o + 8..o + ulen].to_vec();
        if dport == 53 {
            self.dns.query(self, src, sport, dst, data);
        } else if (dport == 443 && !self.allow_quic.load(Ordering::Relaxed)) || dst >> 28 >= 0xE || dst == 0 {
            // QUIC (unless allowed) is refused so apps fall back to TCP at once; multicast / broadcast is dropped
            self.port_unreachable(p, o, src, dst);
        } else {
            self.relay.send(self, FlowKey { src, sport, dst, dport }, data);
        }
    }

    fn port_unreachable(&self, p: &[u8], ihl: usize, src: u32, dst: u32) {
        if dst >> 28 == 0xE || dst == u32::MAX || dst == 0 {
            return;
        }
        let orig = (ihl + 8).min(p.len());
        let icmp_len = 8 + orig;
        let mut b = vec![0u8; 20 + icmp_len];
        pkt::ip_header(&mut b, 20 + icmp_len, self.next_id(), pkt::ICMP, dst, src);
        b[20] = 3;
        b[21] = 3; // destination unreachable / port unreachable
        b[28..28 + orig].copy_from_slice(&p[..orig]);
        let c = pkt::fold(pkt::sum(0, &b[20..20 + icmp_len]));
        put16(&mut b, 22, c as usize);
        self.write_packet(&b);
    }

    /// A UDP datagram to the device (to = the app's side).
    pub fn send_udp(&self, from_ip: u32, from_port: u16, to_ip: u32, to_port: u16, data: &[u8]) {
        let n = data.len();
        if 28 + n > 65535 {
            return;
        }
        let mut b = vec![0u8; 28 + n];
        pkt::ip_header(&mut b, 28 + n, self.next_id(), pkt::UDP, from_ip, to_ip);
        put16(&mut b, 20, from_port as usize);
        put16(&mut b, 22, to_port as usize);
        put16(&mut b, 24, 8 + n);
        b[28..].copy_from_slice(data);
        let c = pkt::transport_checksum(&b, pkt::UDP, from_ip, to_ip, 8 + n);
        put16(&mut b, 26, if c == 0 { 0xffff } else { c as usize });
        self.write_packet(&b);
    }
}
