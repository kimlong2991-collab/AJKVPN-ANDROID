//! End-to-end tests against a local fake AJK server (WebSocket and XHTTP, with and without mux), a fake Kotlin bridge,
//! and the whole engine on a socketpair standing in for the TUN device.

use ajkcore::channel::*;
use ajkcore::client::{AjkClient, JavaUpstream};
use ajkcore::crypto::{hkdf32, hmac_sha256, sha1, FrameCipher};
use ajkcore::net::Bridge;
use ajkcore::netstack::Stack;
use ajkcore::pkt;
use ajkcore::profile::Profile;
use ajkcore::util::*;
use std::collections::{BTreeMap, HashMap};
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{Shutdown, TcpListener, TcpStream, UdpSocket};
use std::os::fd::AsRawFd;
use std::os::unix::net::UnixDatagram;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc;
use std::sync::{Arc, Condvar, Mutex, OnceLock};
use std::time::Duration;

const SECRET: &str = "s3cret";

// ============================================================================================================ helpers

fn echo_server() -> String {
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let a = l.local_addr().unwrap().to_string();
    std::thread::spawn(move || {
        for c in l.incoming().flatten() {
            std::thread::spawn(move || {
                let mut r = c.try_clone().unwrap();
                let mut w = c;
                let _ = std::io::copy(&mut r, &mut w);
                let _ = w.shutdown(Shutdown::Write);
            });
        }
    });
    a
}

/// Answers every A query with 1.2.3.4.
fn dns_server() -> String {
    let u = UdpSocket::bind("127.0.0.1:0").unwrap();
    let a = u.local_addr().unwrap().to_string();
    std::thread::spawn(move || {
        let mut buf = [0u8; 2048];
        while let Ok((n, from)) = u.recv_from(&mut buf) {
            let q = &buf[..n];
            let mut pos = 12;
            while q[pos] != 0 {
                pos += q[pos] as usize + 1;
            }
            let qe = pos + 5;
            let mut r = q[..qe].to_vec();
            r[2] = 0x81;
            r[3] = 0x80;
            r[6] = 0;
            r[7] = 1;
            r[8..12].fill(0);
            r.extend_from_slice(&[0xc0, 12, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 1, 2, 3, 4]);
            let _ = u.send_to(&r, from);
        }
    });
    a
}

fn targets() -> &'static (String, String) {
    static T: OnceLock<(String, String)> = OnceLock::new();
    T.get_or_init(|| {
        ajkcore::profile::set_device(&ajkcore::json::parse(r#"{"deviceId":"device-1234","deviceName":"Test phone","localIp":"192.168.1.5"}"#).unwrap());
        (echo_server(), dns_server())
    })
}

// ============================================================================================================ fake AJK server

trait SrvIo: Send + Sync {
    fn read_full(&self, n: usize) -> std::io::Result<Vec<u8>>;
    fn write(&self, b: &[u8]) -> std::io::Result<()>;
    fn close(&self);
}

/// Server side of a WebSocket.
struct SrvWs {
    r: Mutex<(BufReader<TcpStream>, Vec<u8>)>,
    w: Mutex<TcpStream>,
}

impl SrvIo for SrvWs {
    fn read_full(&self, n: usize) -> std::io::Result<Vec<u8>> {
        let mut g = self.r.lock().unwrap();
        while g.1.len() < n {
            let mut h = [0u8; 2];
            g.0.read_exact(&mut h)?;
            let mut ln = (h[1] & 0x7f) as usize;
            if ln == 126 {
                let mut e = [0u8; 2];
                g.0.read_exact(&mut e)?;
                ln = u16::from_be_bytes(e) as usize;
            } else if ln == 127 {
                let mut e = [0u8; 8];
                g.0.read_exact(&mut e)?;
                ln = u64::from_be_bytes(e) as usize;
            }
            let mut mk = [0u8; 4];
            if h[1] & 0x80 != 0 {
                g.0.read_exact(&mut mk)?;
            }
            let mut d = vec![0u8; ln];
            g.0.read_exact(&mut d)?;
            for (i, b) in d.iter_mut().enumerate() {
                *b ^= mk[i & 3];
            }
            if h[0] & 0x0f == 8 {
                return Err(std::io::ErrorKind::UnexpectedEof.into());
            }
            g.1.extend_from_slice(&d);
        }
        Ok(g.1.drain(..n).collect())
    }
    fn write(&self, b: &[u8]) -> std::io::Result<()> {
        let mut f = vec![0x82u8];
        if b.len() < 126 {
            f.push(b.len() as u8);
        } else if b.len() < 65536 {
            f.push(126);
            f.extend_from_slice(&(b.len() as u16).to_be_bytes());
        } else {
            f.push(127);
            f.extend_from_slice(&(b.len() as u64).to_be_bytes());
        }
        f.extend_from_slice(b);
        self.w.lock().unwrap().write_all(&f)
    }
    fn close(&self) {
        let _ = self.w.lock().unwrap().shutdown(Shutdown::Both);
    }
}

/// Server side of an XHTTP session: POST bodies reordered by sequence number in, chunks of the GET answer out.
struct SrvX {
    up: Mutex<(BTreeMap<u64, Vec<u8>>, u64, Vec<u8>, bool)>,
    cv: Condvar,
    down: Mutex<Option<TcpStream>>,
    dcv: Condvar,
}

impl SrvIo for SrvX {
    fn read_full(&self, n: usize) -> std::io::Result<Vec<u8>> {
        let mut g = self.up.lock().unwrap();
        loop {
            loop {
                let k = g.1;
                let Some(d) = g.0.remove(&k) else { break };
                g.1 += 1;
                g.2.extend_from_slice(&d);
            }
            if g.2.len() >= n {
                return Ok(g.2.drain(..n).collect());
            }
            if g.3 {
                return Err(std::io::ErrorKind::UnexpectedEof.into());
            }
            g = self.cv.wait(g).unwrap();
        }
    }
    fn write(&self, b: &[u8]) -> std::io::Result<()> {
        let mut g = self.down.lock().unwrap();
        while g.is_none() {
            g = self.dcv.wait(g).unwrap();
        }
        let mut c = format!("{:x}\r\n", b.len()).into_bytes();
        c.extend_from_slice(b);
        c.extend_from_slice(b"\r\n");
        g.as_mut().unwrap().write_all(&c)
    }
    fn close(&self) {
        self.up.lock().unwrap().3 = true;
        self.cv.notify_all();
        if let Some(s) = self.down.lock().unwrap().as_ref() {
            let _ = s.shutdown(Shutdown::Both);
        }
    }
}

struct SrvChan {
    io: Arc<dyn SrvIo>,
    rx: FrameCipher,
    tx: FrameCipher,
    rxn: Mutex<u64>,
    txn: Mutex<u64>,
}

impl SrvChan {
    fn recv(&self) -> std::io::Result<Vec<u8>> {
        let mut n = self.rxn.lock().unwrap();
        let h = self.io.read_full(18)?;
        let l = self.rx.open(*n, h).map_err(|_| std::io::Error::other("auth"))?;
        *n += 1;
        let len = (l[0] as usize) << 8 | l[1] as usize;
        if len == 0 {
            return Ok(Vec::new());
        }
        let b = self.io.read_full(len + 16)?;
        let d = self.rx.open(*n, b).map_err(|_| std::io::Error::other("auth"))?;
        *n += 1;
        Ok(d)
    }
    fn send(&self, d: &[u8]) -> std::io::Result<()> {
        let mut n = self.txn.lock().unwrap();
        let mut out = Vec::new();
        self.tx.seal(*n, &[(d.len() >> 8) as u8, d.len() as u8], &mut out);
        *n += 1;
        if !d.is_empty() {
            self.tx.seal(*n, d, &mut out);
            *n += 1;
        }
        self.io.write(&out)
    }
}

struct Fake {
    port: u16,
    mux: bool,
    xs: Mutex<HashMap<String, Arc<SrvX>>>,
    pub mux_sessions: Mutex<usize>,
}

impl Fake {
    fn start(mux: bool) -> Arc<Fake> {
        targets();
        let l = TcpListener::bind("127.0.0.1:0").unwrap();
        let f = Arc::new(Fake { port: l.local_addr().unwrap().port(), mux, xs: Mutex::new(HashMap::new()), mux_sessions: Mutex::new(0) });
        let me = f.clone();
        std::thread::spawn(move || {
            for c in l.incoming().flatten() {
                let me = me.clone();
                std::thread::spawn(move || me.conn(c));
            }
        });
        f
    }

    fn profile(&self, typ: &str) -> Profile {
        Profile {
            typ: typ.into(),
            address: "127.0.0.1".into(),
            port: self.port,
            path: "/ajk".into(),
            host_header: "example.com".into(),
            secret: SECRET.into(),
            ..Default::default()
        }
    }

    fn read_head(r: &mut BufReader<TcpStream>) -> Option<String> {
        let mut h = String::new();
        loop {
            let mut l = String::new();
            if r.read_line(&mut l).ok()? == 0 {
                return None;
            }
            h.push_str(&l);
            if l == "\r\n" {
                return Some(h);
            }
        }
    }

    fn conn(self: Arc<Self>, c: TcpStream) {
        let mut r = BufReader::new(c.try_clone().unwrap());
        let mut w = c;
        let Some(head) = Self::read_head(&mut r) else { return };
        let first: Vec<&str> = head.lines().next().unwrap_or("").split(' ').collect();
        let (method, path) = (first[0], first.get(1).copied().unwrap_or(""));
        let hdr = |n: &str| {
            head.lines().find_map(|l| {
                let (k, v) = l.split_once(':')?;
                if k.trim().eq_ignore_ascii_case(n) {
                    Some(v.trim().to_string())
                } else {
                    None
                }
            })
        };
        if hdr("upgrade").is_some() {
            let key = hdr("sec-websocket-key").unwrap();
            let acc = b64encode(&sha1(format!("{}258EAFA5-E914-47DA-95CA-C5AB0DC85B11", key).as_bytes()));
            w.write_all(format!("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: {}\r\n\r\n", acc).as_bytes()).unwrap();
            let io = Arc::new(SrvWs { r: Mutex::new((r, Vec::new())), w: Mutex::new(w) });
            self.serve_ajk(io);
            return;
        }
        let parts: Vec<&str> = path.trim_start_matches('/').split('/').collect();
        if method == "GET" && parts.len() == 2 {
            let x = self.session(parts[1]);
            w.write_all(b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nX-AJK-KA: 1\r\n\r\n").unwrap();
            if x.up.lock().unwrap().3 {
                let _ = w.write_all(b"0\r\n\r\n"); // session already over
                let _ = w.shutdown(Shutdown::Both);
                return;
            }
            *x.down.lock().unwrap() = Some(w);
            x.dcv.notify_all();
            return;
        }
        if method == "POST" {
            let mut head = head;
            loop {
                let line = head.lines().next().unwrap_or("").to_string();
                let path = line.split(' ').nth(1).unwrap_or("").to_string();
                let ps: Vec<String> = path.trim_start_matches('/').split('/').map(String::from).collect();
                let cl: usize = head
                    .lines()
                    .find_map(|l| l.split_once(':').filter(|(k, _)| k.trim().eq_ignore_ascii_case("content-length")).map(|(_, v)| v.trim().to_string()))
                    .and_then(|v| v.parse().ok())
                    .unwrap_or(0);
                let mut body = vec![0u8; cl];
                if r.read_exact(&mut body).is_err() || ps.len() != 3 {
                    return;
                }
                let x = self.session(&ps[1]);
                x.up.lock().unwrap().0.insert(ps[2].parse().unwrap(), body);
                x.cv.notify_all();
                if w.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n").is_err() {
                    return;
                }
                match Self::read_head(&mut r) {
                    Some(h) => head = h,
                    None => return,
                }
            }
        }
    }

    fn session(self: &Arc<Self>, sid: &str) -> Arc<SrvX> {
        let mut m = self.xs.lock().unwrap();
        if let Some(x) = m.get(sid) {
            return x.clone();
        }
        let x = Arc::new(SrvX { up: Mutex::new((BTreeMap::new(), 0, Vec::new(), false)), cv: Condvar::new(), down: Mutex::new(None), dcv: Condvar::new() });
        m.insert(sid.to_string(), x.clone());
        let me = self.clone();
        let io = x.clone();
        std::thread::spawn(move || me.serve_ajk(io));
        x
    }

    fn serve_ajk(self: &Arc<Self>, io: Arc<dyn SrvIo>) {
        let Ok(hello) = io.read_full(40) else { return };
        let (nonce, ts, tag) = (&hello[..16], &hello[16..24], &hello[24..40]);
        let mut msg = b"AJK-auth".to_vec();
        msg.extend_from_slice(nonce);
        msg.extend_from_slice(ts);
        assert_eq!(&hmac_sha256(SECRET.as_bytes(), &msg)[..16], tag, "bad hello");
        let t = u64::from_be_bytes(ts.try_into().unwrap()) as i64;
        assert!((t - unix_s() as i64).abs() < 120, "clock");
        let ch = Arc::new(SrvChan {
            io: io.clone(),
            rx: FrameCipher::new(hkdf32(SECRET.as_bytes(), nonce, "AJK c2s")),
            tx: FrameCipher::new(hkdf32(SECRET.as_bytes(), nonce, "AJK s2c")),
            rxn: Mutex::new(0),
            txn: Mutex::new(0),
        });
        let Ok(cmd) = ch.recv() else { return };
        assert_eq!(cmd[0], 1);
        // the trailer carries the device identity
        assert!(cmd.windows(4).any(|w| w[0] == 0xCC && w[2] == 0xDD), "trailer");
        assert!(cmd.windows(11).any(|w| w == b"device-1234"), "device id");
        let (echo, dns) = targets();
        match cmd[1] {
            CMD_TCP => {
                let tc = TcpStream::connect(echo).unwrap();
                ch.send(&[0]).unwrap();
                let (ch2, mut r) = (ch.clone(), tc.try_clone().unwrap());
                std::thread::spawn(move || {
                    let mut buf = vec![0u8; 16000];
                    loop {
                        match r.read(&mut buf) {
                            Ok(0) | Err(_) => {
                                let _ = ch2.send(&[]);
                                return;
                            }
                            Ok(n) => {
                                if ch2.send(&buf[..n]).is_err() {
                                    return;
                                }
                            }
                        }
                    }
                });
                let mut w = tc;
                while let Ok(d) = ch.recv() {
                    if d.is_empty() {
                        let _ = w.shutdown(Shutdown::Write);
                        break;
                    }
                    w.write_all(&d).unwrap();
                }
            }
            CMD_UDP => {
                let u = UdpSocket::bind("127.0.0.1:0").unwrap();
                u.connect(dns).unwrap();
                ch.send(&[0]).unwrap();
                let (ch2, u2) = (ch.clone(), u.try_clone().unwrap());
                std::thread::spawn(move || {
                    let mut buf = [0u8; 4096];
                    while let Ok(n) = u2.recv(&mut buf) {
                        if ch2.send(&buf[..n]).is_err() {
                            return;
                        }
                    }
                });
                while let Ok(d) = ch.recv() {
                    if d.is_empty() {
                        break;
                    }
                    let _ = u.send(&d);
                }
            }
            CMD_MUX => {
                if !self.mux {
                    io.close(); // old server: closes without an answer
                    return;
                }
                *self.mux_sessions.lock().unwrap() += 1;
                ch.send(&[0]).unwrap();
                self.serve_mux(ch);
            }
            _ => {}
        }
        io.close();
    }

    fn serve_mux(&self, ch: Arc<SrvChan>) {
        let (echo, dns) = targets();
        let streams: Arc<Mutex<HashMap<u32, (Option<TcpStream>, Option<UdpSocket>)>>> = Arc::new(Mutex::new(HashMap::new()));
        let frame = |ch: &SrvChan, t: u8, sid: u32, body: &[u8]| {
            let mut f = vec![t];
            f.extend_from_slice(&sid.to_be_bytes());
            f.extend_from_slice(body);
            let _ = ch.send(&f);
        };
        while let Ok(f) = ch.recv() {
            if f.is_empty() {
                return;
            }
            let (typ, sid, body) = (f[0], u32::from_be_bytes(f[1..5].try_into().unwrap()), &f[5..]);
            match typ {
                1 => {
                    let tc = TcpStream::connect(echo).unwrap();
                    streams.lock().unwrap().insert(sid, (Some(tc.try_clone().unwrap()), None));
                    frame(&ch, 9, sid, &[0]);
                    let (ch2, mut r) = (ch.clone(), tc);
                    std::thread::spawn(move || {
                        let mut buf = vec![0u8; 8000];
                        loop {
                            match r.read(&mut buf) {
                                Ok(0) | Err(_) => {
                                    frame(&ch2, 4, sid, &[]);
                                    return;
                                }
                                Ok(n) => frame(&ch2, 3, sid, &buf[..n]),
                            }
                        }
                    });
                }
                2 => {
                    let u = UdpSocket::bind("127.0.0.1:0").unwrap();
                    u.connect(dns).unwrap();
                    streams.lock().unwrap().insert(sid, (None, Some(u.try_clone().unwrap())));
                    frame(&ch, 9, sid, &[0]);
                    let ch2 = ch.clone();
                    std::thread::spawn(move || {
                        let mut buf = [0u8; 4096];
                        while let Ok(n) = u.recv(&mut buf) {
                            frame(&ch2, 3, sid, &buf[..n]);
                        }
                    });
                }
                3 => {
                    let mut m = streams.lock().unwrap();
                    if let Some((t, u)) = m.get_mut(&sid) {
                        if let Some(t) = t {
                            let _ = t.write_all(body);
                            frame(&ch, 6, sid, &(body.len() as u32).to_be_bytes());
                        } else if let Some(u) = u {
                            let _ = u.send(body);
                        }
                    }
                }
                4 => {
                    if let Some((Some(t), _)) = streams.lock().unwrap().get(&sid) {
                        let _ = t.shutdown(Shutdown::Write);
                    }
                }
                5 => {
                    if let Some((t, _)) = streams.lock().unwrap().remove(&sid) {
                        if let Some(t) = t {
                            let _ = t.shutdown(Shutdown::Both);
                        }
                    }
                }
                7 => frame(&ch, 8, 0, body),
                _ => {}
            }
        }
    }
}

// ============================================================================================================ client tests

fn echo_through(t: &Arc<dyn TcpTun>, msg: &[u8]) {
    t.await_connected().expect("connect");
    let (t2, m2) = (t.clone(), msg.to_vec());
    std::thread::spawn(move || t2.write(&m2).unwrap());
    let mut got = Vec::new();
    while got.len() < msg.len() {
        match t.read() {
            Ok(Some(d)) => got.extend_from_slice(&d),
            r => panic!("read after {} bytes: {:?}", got.len(), r.err()),
        }
    }
    assert!(got == msg, "echo mismatch");
}

fn big() -> Vec<u8> {
    rand_bytes(300_000)
}

#[test]
fn ws_and_xhttp_with_and_without_mux() {
    for typ in ["ws", "xhttp"] {
        for mux in [false, true] {
            let f = Fake::start(mux);
            let c = AjkClient::new(f.profile(typ), 1);
            c.set_mux(true, 2);
            c.probe("1.1.1.1", 443, Duration::from_secs(5)).unwrap_or_else(|e| panic!("{} mux={}: {}", typ, mux, e));
            let up: Arc<dyn Upstream> = Arc::new(c.clone());
            let t = up.open_tcp("93.184.216.34", 80).unwrap();
            echo_through(&t, &big());
            t.close();
            // UDP (DNS) through the same client
            let u = up.open_udp("8.8.8.8", 53).unwrap();
            u.send(&dns_query(0x1234, 1)).unwrap();
            let r = u.recv().unwrap().unwrap();
            assert_eq!(&r[..2], &[0x12, 0x34]);
            assert!(r.ends_with(&[1, 2, 3, 4]));
            u.close();
            assert_eq!(c.mux_active(), mux, "{} mux", typ);
            if mux {
                assert!(*f.mux_sessions.lock().unwrap() >= 1);
                assert!(c.transport_in_use().ends_with("+mux"));
            }
            c.shutdown();
        }
    }
}

#[test]
fn warm_pool_serves_flows() {
    let f = Fake::start(false);
    let c = AjkClient::new(f.profile("ws"), 0);
    c.enable_pool(true);
    std::thread::sleep(Duration::from_millis(300));
    let up: Arc<dyn Upstream> = Arc::new(c.clone());
    for _ in 0..5 {
        let t = up.open_tcp("1.1.1.1", 443).unwrap();
        echo_through(&t, b"pooled hello");
        t.close();
    }
    c.shutdown();
}

#[test]
fn wrong_secret_is_reported() {
    let f = Fake::start(false);
    let mut p = f.profile("ws");
    p.secret = "wrong".into();
    let c = AjkClient::new(p, 0);
    let e = c.probe("1.1.1.1", 443, Duration::from_secs(5)).unwrap_err();
    assert!(e.to_string().contains("wrong secret") || e.to_string().contains("answer"), "{}", e);
}

// ============================================================================================================ fake Kotlin bridge

/// Mirrors CoreBridge.java: DIAL (always piped here), TCP and UDP flows opened directly.
fn fake_bridge(dial_to: u16) -> Bridge {
    let l = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = l.local_addr().unwrap().port();
    let token = "tok123".to_string();
    let tk = token.clone();
    std::thread::spawn(move || {
        for c in l.incoming().flatten() {
            let tk = tk.clone();
            std::thread::spawn(move || {
                let mut line = Vec::new();
                let mut b = [0u8; 1];
                let mut c = c;
                while c.read(&mut b).unwrap_or(0) == 1 && b[0] != b'\n' {
                    line.push(b[0]);
                }
                let line = String::from_utf8(line).unwrap();
                let w: Vec<&str> = line.split(' ').collect();
                if w[0] != tk {
                    return;
                }
                let pipe = |a: TcpStream, b: TcpStream| {
                    let (mut ar, mut bw) = (a.try_clone().unwrap(), b.try_clone().unwrap());
                    std::thread::spawn(move || {
                        let _ = std::io::copy(&mut ar, &mut bw);
                        let _ = bw.shutdown(Shutdown::Write);
                    });
                    let (mut br, mut aw) = (b, a);
                    let _ = std::io::copy(&mut br, &mut aw);
                    let _ = aw.shutdown(Shutdown::Write);
                };
                match w[1] {
                    "DIAL" => {
                        let s = TcpStream::connect(("127.0.0.1", dial_to)).unwrap();
                        c.write_all(b"PIPE - -\n").unwrap();
                        pipe(c, s);
                    }
                    "TCP" => {
                        let s = TcpStream::connect(&targets().0).unwrap();
                        c.write_all(b"OK\n").unwrap();
                        pipe(c, s);
                    }
                    "UDP" => {
                        let u = UdpSocket::bind("127.0.0.1:0").unwrap();
                        u.connect(&targets().1).unwrap();
                        c.write_all(b"OK\n").unwrap();
                        let (u2, mut cw) = (u.try_clone().unwrap(), c.try_clone().unwrap());
                        std::thread::spawn(move || {
                            let mut buf = [0u8; 4096];
                            while let Ok(n) = u2.recv(&mut buf) {
                                let mut f = (n as u16).to_be_bytes().to_vec();
                                f.extend_from_slice(&buf[..n]);
                                if cw.write_all(&f).is_err() {
                                    return;
                                }
                            }
                        });
                        let mut h = [0u8; 2];
                        while c.read_exact(&mut h).is_ok() {
                            let mut d = vec![0u8; u16::from_be_bytes(h) as usize];
                            if c.read_exact(&mut d).is_err() {
                                return;
                            }
                            let _ = u.send(&d);
                        }
                    }
                    _ => {
                        let _ = c.write_all(b"ERR unknown\n");
                    }
                }
            });
        }
    });
    Bridge { port, token }
}

#[test]
fn tls_style_dial_goes_through_the_bridge() {
    let f = Fake::start(true);
    let mut p = f.profile("ws");
    p.tls = true; // TLS is made by Kotlin: the fake bridge pipes to the plain fake server
    p.bridge = fake_bridge(f.port);
    let c = AjkClient::new(p, 0);
    c.set_mux(true, 1);
    c.probe("1.1.1.1", 443, Duration::from_secs(5)).unwrap();
    let up: Arc<dyn Upstream> = Arc::new(c.clone());
    let t = up.open_tcp("example.com", 443).unwrap();
    echo_through(&t, &big());
    c.shutdown();
}

#[test]
fn java_upstream_tcp_and_udp() {
    let up = JavaUpstream { bridge: fake_bridge(1) };
    let t = up.open_tcp("example.com", 80).unwrap();
    echo_through(&t, &big());
    t.shutdown_output().unwrap();
    assert_eq!(t.read().unwrap(), None);
    let u = up.open_udp("8.8.8.8", 53).unwrap();
    u.send(&dns_query(7, 1)).unwrap();
    assert!(u.recv().unwrap().unwrap().ends_with(&[1, 2, 3, 4]));
    let e = Bridge { port: up.bridge.port, token: "bad".into() }.request("TCP x 1", 2.0);
    assert!(e.is_err());
}

// ============================================================================================================ TCP/IP stack

fn dns_query(id: u16, qtype: u8) -> Vec<u8> {
    let mut q = vec![(id >> 8) as u8, id as u8, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0];
    q.extend_from_slice(b"\x07example\x03com\x00");
    q.extend_from_slice(&[0, qtype, 0, 1]);
    q
}

const DEV: u32 = 0x0AE90002; // 10.233.0.2
const REM: u32 = 0x5DB8D822; // 93.184.216.34

fn tcp_pkt(flags: u8, seq: u32, ack: u32, data: &[u8], opts: &[u8]) -> Vec<u8> {
    let th = 20 + opts.len();
    let mut b = vec![0u8; 20 + th + data.len()];
    let len = b.len();
    pkt::ip_header(&mut b, len, 1, pkt::TCP, DEV, REM);
    put16(&mut b, 20, 40000);
    put16(&mut b, 22, 80);
    put32(&mut b, 24, seq);
    put32(&mut b, 28, ack);
    b[32] = ((th / 4) << 4) as u8;
    b[33] = flags;
    put16(&mut b, 34, 65535);
    b[40..40 + opts.len()].copy_from_slice(opts);
    b[20 + th..].copy_from_slice(data);
    let c = pkt::transport_checksum(&b, pkt::TCP, DEV, REM, th + data.len());
    put16(&mut b, 36, c as usize);
    b
}

fn udp_pkt(dst: u32, dport: u16, q: &[u8]) -> Vec<u8> {
    let mut b = vec![0u8; 28 + q.len()];
    let len = b.len();
    pkt::ip_header(&mut b, len, 2, pkt::UDP, DEV, dst);
    put16(&mut b, 20, 5353);
    put16(&mut b, 22, dport as usize);
    put16(&mut b, 24, 8 + q.len());
    b[28..].copy_from_slice(q);
    let c = pkt::transport_checksum(&b, pkt::UDP, DEV, dst, 8 + q.len());
    put16(&mut b, 26, c as usize);
    b
}

fn check_sums(p: &[u8]) {
    assert_eq!(pkt::fold(pkt::sum(0, &p[..20])), 0, "IP checksum");
    if p[9] == pkt::ICMP {
        return;
    }
    let (src, dst) = (u32be(p, 12), u32be(p, 16));
    let seg = u16be(p, 2) - 20;
    let acc = (src >> 16) as u64 + (src & 0xffff) as u64 + (dst >> 16) as u64 + (dst & 0xffff) as u64 + p[9] as u64 + seg as u64;
    assert_eq!(pkt::fold(pkt::sum(acc, &p[20..20 + seg])), 0, "transport checksum");
}

struct Cap(Mutex<mpsc::Receiver<Vec<u8>>>);

impl Cap {
    fn next(&self, pred: impl Fn(&[u8]) -> bool) -> Vec<u8> {
        let r = self.0.lock().unwrap();
        loop {
            let p = r.recv_timeout(Duration::from_secs(5)).expect("timeout waiting for a packet");
            if std::env::var("PKTDBG").is_ok() {
                eprintln!("got proto={} len={} flags={:02x}", p[9], p.len(), if p[9] == 6 { p[33] } else { 0 });
            }
            if pred(&p) {
                check_sums(&p);
                return p;
            }
        }
    }
}

/// Drives one app TCP connection and a DNS lookup through a stack; `send` writes a packet "from the device".
fn drive(send: &dyn Fn(Vec<u8>), cap: &Cap) {
    send(tcp_pkt(pkt::SYN, 1000, 0, &[], &[2, 4, 0x05, 0xb4, 1, 3, 3, 7]));
    let sa = cap.next(|p| p[9] == pkt::TCP && p[33] & (pkt::SYN | pkt::ACK) == pkt::SYN | pkt::ACK);
    let iss = u32be(&sa, 24);
    assert_eq!(u32be(&sa, 28), 1001);
    assert_eq!(&sa[44..48], &[1, 3, 3, 4], "window scale offered back (512 KB upload window)");
    send(tcp_pkt(pkt::ACK, 1001, iss + 1, &[], &[]));
    let msg = rand_bytes(100_000);
    let mut seq = 1001u32;
    for c in msg.chunks(1400) {
        send(tcp_pkt(pkt::ACK | pkt::PSH, seq, iss + 1, c, &[]));
        seq += c.len() as u32;
    }
    let mut got = Vec::new();
    let mut next = iss + 1;
    while got.len() < msg.len() {
        let p = cap.next(|p| p[9] == pkt::TCP && u16be(p, 2) > 40);
        assert_eq!(u32be(&p, 24), next, "in order");
        let d = &p[40..u16be(&p, 2)];
        got.extend_from_slice(d);
        next += d.len() as u32;
        send(tcp_pkt(pkt::ACK, seq, next, &[], &[]));
    }
    assert!(got == msg, "echo through the stack");
    // DNS: proxied, then cached with the new id; AAAA answered locally
    send(udp_pkt(0x08080808, 53, &dns_query(0x1234, 1)));
    let r = cap.next(|p| p[9] == pkt::UDP);
    assert_eq!(&r[28..30], &[0x12, 0x34]);
    assert!(r.ends_with(&[1, 2, 3, 4]));
    send(udp_pkt(0x08080808, 53, &dns_query(0x5566, 1)));
    let r = cap.next(|p| p[9] == pkt::UDP);
    assert_eq!(&r[28..30], &[0x55, 0x66]);
    send(udp_pkt(0x08080808, 53, &dns_query(0x7777, 28)));
    let r = cap.next(|p| p[9] == pkt::UDP);
    assert_eq!(u16be(&r[28..], 6), 0, "AAAA empty");
    // QUIC refused with ICMP port unreachable
    send(udp_pkt(0x01010101, 443, b"quic"));
    let r = cap.next(|p| p[9] == pkt::ICMP);
    assert_eq!((r[20], r[21]), (3, 3));
    // FIN from the app: the flow ends cleanly
    send(tcp_pkt(pkt::FIN | pkt::ACK, seq, next, &[], &[]));
    cap.next(|p| p[9] == pkt::TCP && p[33] & pkt::FIN != 0);
}

#[test]
fn stack_over_native_client() {
    let f = Fake::start(true);
    let c = AjkClient::new(f.profile("ws"), 0);
    c.set_mux(true, 2);
    let (tx, rx) = mpsc::channel();
    let tx = Mutex::new(tx);
    let st = Stack::new(Arc::new(c.clone()), Box::new(move |b: &[u8]| {
        let _ = tx.lock().unwrap().send(b.to_vec());
    }), false);
    let st2 = st.clone();
    drive(&move |p| st2.input(&p), &Cap(Mutex::new(rx)));
    st.stop();
    c.shutdown();
}

/// The whole engine in Kotlin's place: JSON config, the TUN fd (a datagram socketpair keeps packet boundaries like a TUN).
#[test]
fn engine_native_and_java_modes() {
    static ONE: Mutex<()> = Mutex::new(()); // the engine is a singleton
    let _g = ONE.lock().unwrap();
    for native in [true, false] {
        let f = Fake::start(true);
        let br = fake_bridge(f.port);
        let cfg = format!(
            r#"{{"mode":"{}","bridgePort":{},"bridgeToken":"{}","profile":{{"type":"xhttp","address":"127.0.0.1","port":{},"path":"/ajk","hostHeader":"example.com","secret":"{}","tls":false,"proxy":false}},
               "mux":true,"muxSessions":2,"cc":1,"dnsCache":true,"quic":false,"dns":["8.8.8.8"],"deviceId":"device-1234","deviceName":"Test phone","localIp":"192.168.1.5"}}"#,
            if native { "native" } else { "java" },
            br.port,
            br.token,
            f.port,
            SECRET
        );
        ajkcore::engine::start(&cfg).unwrap();
        let (dev, tun) = UnixDatagram::pair().unwrap();
        ajkcore::engine::attach_tun(tun.as_raw_fd()).unwrap();
        drop(tun); // the engine holds its own copy, like with the ParcelFileDescriptor
        let dev = Arc::new(dev);
        let (tx, rx) = mpsc::channel();
        let stop = Arc::new(AtomicBool::new(false));
        {
            let (dev, stop) = (dev.clone(), stop.clone());
            std::thread::spawn(move || {
                let mut buf = vec![0u8; 65536];
                dev.set_read_timeout(Some(Duration::from_millis(200))).unwrap();
                while !stop.load(Ordering::Relaxed) {
                    if let Ok(n) = dev.recv(&mut buf) {
                        let _ = tx.send(buf[..n].to_vec());
                    }
                }
            });
        }
        let d2 = dev.clone();
        drive(&move |p| {
            d2.send(&p).unwrap();
        }, &Cap(Mutex::new(rx)));
        let s = ajkcore::engine::stats();
        let w: Vec<&str> = s.split(' ').collect();
        assert!(w[0].parse::<u64>().unwrap() >= 100_000 && w[1].parse::<u64>().unwrap() >= 100_000, "{}", s);
        assert_eq!(w[3], if native { "xhttp+mux" } else { "java" });
        ajkcore::engine::network_changed(true, "10.0.0.9");
        ajkcore::engine::check_now();
        ajkcore::engine::stop();
        stop.store(true, Ordering::Relaxed);
    }
}
