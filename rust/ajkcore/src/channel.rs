//! AJK framed AEAD channel (ajk/proto.py) and the tunnel interfaces the network stack uses.
//!
//!   HELLO = nonce(16) | unix_time(8, BE) | HMAC-SHA256(secret, "AJK-auth"|nonce|time)[:16]
//!   keys  = HKDF-SHA256(secret, salt=nonce, info="AJK c2s" / "AJK s2c")
//!   frame = AEAD(len:2)(18 bytes) | AEAD(payload)(len+16)       len == 0 -> EOF

use crate::crypto::{hkdf32, hmac_sha256, FrameCipher};
use crate::profile::device;
use crate::util::*;
use std::net::IpAddr;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

pub const MAX_PAYLOAD: usize = 16384;
pub const CMD_TCP: u8 = 1;
pub const CMD_UDP: u8 = 2;
pub const CMD_MUX: u8 = 3;

/// Byte stream under the AJK channel (WebSocket or XHTTP).
pub trait Stream: Send + Sync {
    fn read_full(&self, n: usize) -> Res<Vec<u8>>;
    fn write(&self, b: &[u8]) -> Res<()>;
    fn close(&self);
    /// Still usable for a new flow (pooled XHTTP streams can die while idle).
    fn alive(&self) -> bool {
        true
    }
}

struct Tx {
    n: u64,
    prefix: Option<Vec<u8>>,
}

pub struct AjkChannel {
    s: Arc<dyn Stream>,
    tx: FrameCipher,
    rx: FrameCipher,
    txs: Mutex<Tx>,
    rxn: Mutex<u64>,
}

impl AjkChannel {
    pub fn client(s: Arc<dyn Stream>, secret: &str) -> AjkChannel {
        let key = secret.as_bytes();
        let nonce = rand_bytes(16);
        let ts = unix_s().to_be_bytes();
        let mut msg = b"AJK-auth".to_vec();
        msg.extend_from_slice(&nonce);
        msg.extend_from_slice(&ts);
        let tag = hmac_sha256(key, &msg);
        let mut hello = nonce.clone();
        hello.extend_from_slice(&ts);
        hello.extend_from_slice(&tag[..16]);
        AjkChannel {
            s,
            tx: FrameCipher::new(hkdf32(key, &nonce, "AJK c2s")),
            rx: FrameCipher::new(hkdf32(key, &nonce, "AJK s2c")),
            txs: Mutex::new(Tx { n: 0, prefix: Some(hello) }),
            rxn: Mutex::new(0),
        }
    }

    pub fn send(&self, data: &[u8]) -> Res<()> {
        let mut t = lock(&self.txs);
        let mut out = Vec::with_capacity(data.len() + data.len() / 800 * 36 + 80);
        if let Some(p) = t.prefix.take() {
            out.extend_from_slice(&p);
        }
        for chunk in data.chunks(MAX_PAYLOAD) {
            let n = chunk.len();
            self.tx.seal(t.n, &[(n >> 8) as u8, n as u8], &mut out);
            t.n += 1;
            self.tx.seal(t.n, chunk, &mut out);
            t.n += 1;
        }
        if out.is_empty() {
            return Ok(());
        }
        self.s.write(&out)
    }

    pub fn send_eof(&self) -> Res<()> {
        let mut t = lock(&self.txs);
        let mut out = Vec::new();
        if let Some(p) = t.prefix.take() {
            out.extend_from_slice(&p);
        }
        self.tx.seal(t.n, &[0, 0], &mut out);
        t.n += 1;
        self.s.write(&out)
    }

    /// Next payload; an empty vector means EOF (half close). One reader at a time.
    pub fn recv(&self) -> Res<Vec<u8>> {
        let mut n = lock(&self.rxn);
        let hdr = self.s.read_full(2 + 16)?;
        let l = self.rx.open(*n, hdr)?;
        *n += 1;
        let len = (l[0] as usize) << 8 | l[1] as usize;
        if len == 0 {
            return Ok(Vec::new());
        }
        let body = self.s.read_full(len + 16)?;
        let r = self.rx.open(*n, body)?;
        *n += 1;
        Ok(r)
    }

    pub fn close(&self) {
        self.s.close();
    }
}

/// cc: 0 = server default, 1 = BBR, 2 = CUBIC. Trailer: 0xCC cc 0xDD n ip [0xEE n id] [0xEF n name]
/// [0xF0 1 'a' 0xF1 32 sha256(signing cert)] - older servers read the first part and ignore the rest.
pub fn encode_command(cmd: u8, host: &str, port: u16, cc: i32) -> Res<Vec<u8>> {
    let mut o = vec![1u8, cmd];
    if let Some(v4) = parse_ipv4(host) {
        o.push(1);
        o.extend_from_slice(&v4);
    } else if host.contains(':') {
        match host.trim_start_matches('[').trim_end_matches(']').parse::<IpAddr>() {
            Ok(IpAddr::V6(a)) => {
                o.push(4);
                o.extend_from_slice(&a.octets());
            }
            Ok(IpAddr::V4(a)) => {
                o.push(1);
                o.extend_from_slice(&a.octets());
            }
            Err(_) => return err("bad IPv6 address"),
        }
    } else {
        let h = host.as_bytes();
        if h.len() > 255 {
            return err("host too long");
        }
        o.push(3);
        o.push(h.len() as u8);
        o.extend_from_slice(h);
    }
    o.push((port >> 8) as u8);
    o.push(port as u8);
    let dev = device();
    let mut d = dev.local_ip.as_bytes().to_vec();
    if d.len() > 45 {
        d.clear();
    }
    let (id, nm) = (dev.id.as_bytes(), dev.name.as_bytes());
    let ccv = if (1..=4).contains(&cc) { cc as u8 } else { 0 };
    if !d.is_empty() || !id.is_empty() || !nm.is_empty() || dev.attest.is_some() {
        o.extend_from_slice(&[0xCC, ccv, 0xDD, d.len() as u8]);
        o.extend_from_slice(&d);
        if !id.is_empty() {
            o.extend_from_slice(&[0xEE, id.len() as u8]);
            o.extend_from_slice(id);
        }
        if !nm.is_empty() {
            o.extend_from_slice(&[0xEF, nm.len() as u8]);
            o.extend_from_slice(nm);
        }
        if let Some(a) = dev.attest {
            o.extend_from_slice(&[0xF0, 1, b'a', 0xF1, 32]);
            o.extend_from_slice(&a);
        }
    } else if ccv != 0 {
        o.extend_from_slice(&[0xCC, ccv]);
    }
    Ok(o)
}

// ---------------------------------------------------------------------- tunnel interfaces

/// One proxied TCP connection. `read` gives None at the end of the stream.
pub trait TcpTun: Send + Sync {
    fn write(&self, b: &[u8]) -> Res<()>;
    fn shutdown_output(&self) -> Res<()>;
    fn await_connected(&self) -> Res<()>;
    fn read(&self) -> Res<Option<Vec<u8>>>;
    fn close(&self);
}

/// A UDP association to one destination. `recv` gives None when it was closed.
pub trait UdpTun: Send + Sync {
    fn send(&self, d: &[u8]) -> Res<()>;
    fn recv(&self) -> Res<Option<Vec<u8>>>;
    fn close(&self);
}

/// Where the network stack sends its flows.
pub trait Upstream: Send + Sync {
    fn open_tcp(&self, host: &str, port: u16) -> Res<Arc<dyn TcpTun>>;
    fn open_udp(&self, host: &str, port: u16) -> Res<Arc<dyn UdpTun>>;
}

/// Plain AJK channel: the status byte is checked by the first read.
pub struct ChanTcp {
    pub ch: AjkChannel,
    status: Mutex<bool>,
    closed: AtomicBool,
}

impl ChanTcp {
    pub fn new(ch: AjkChannel) -> ChanTcp {
        ChanTcp { ch, status: Mutex::new(false), closed: AtomicBool::new(false) }
    }
}

impl TcpTun for ChanTcp {
    fn write(&self, b: &[u8]) -> Res<()> {
        self.ch.send(b)
    }
    fn shutdown_output(&self) -> Res<()> {
        self.ch.send_eof()
    }
    fn await_connected(&self) -> Res<()> {
        let mut ok = lock(&self.status);
        if *ok {
            return Ok(());
        }
        let st = self.ch.recv()?;
        if st.len() != 1 || st[0] != 0 {
            return err("remote connect failed");
        }
        *ok = true;
        Ok(())
    }
    fn read(&self) -> Res<Option<Vec<u8>>> {
        self.await_connected()?;
        let d = self.ch.recv()?;
        Ok(if d.is_empty() { None } else { Some(d) })
    }
    fn close(&self) {
        if !self.closed.swap(true, Ordering::Relaxed) {
            self.ch.close();
        }
    }
}

pub struct ChanUdp {
    pub ch: AjkChannel,
    status: Mutex<bool>,
    closed: AtomicBool,
}

impl ChanUdp {
    pub fn new(ch: AjkChannel) -> ChanUdp {
        ChanUdp { ch, status: Mutex::new(false), closed: AtomicBool::new(false) }
    }
}

impl UdpTun for ChanUdp {
    fn send(&self, d: &[u8]) -> Res<()> {
        if d.is_empty() || d.len() > MAX_PAYLOAD {
            return Ok(());
        }
        self.ch.send(d)
    }
    fn recv(&self) -> Res<Option<Vec<u8>>> {
        {
            let mut ok = lock(&self.status);
            if !*ok {
                let st = self.ch.recv()?;
                if st.len() != 1 || st[0] != 0 {
                    return err("remote udp failed");
                }
                *ok = true;
            }
        }
        let d = self.ch.recv()?;
        Ok(if d.is_empty() { None } else { Some(d) })
    }
    fn close(&self) {
        if !self.closed.swap(true, Ordering::Relaxed) {
            self.ch.close();
        }
    }
}
