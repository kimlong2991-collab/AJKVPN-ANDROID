//! Sockets: server name cache, TCP connect, a buffered connection, HTTP head helpers, and the bridge to the Kotlin side
//! (TLS / HTTP-proxy / payload connections and the transports that stay in Java are opened there).

use crate::util::*;
use std::collections::HashMap;
use std::io::{Read, Write};
use std::net::{IpAddr, Shutdown, SocketAddr, TcpStream, ToSocketAddrs};
use std::os::fd::{AsRawFd, FromRawFd};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc, Mutex, OnceLock};
use std::time::{Duration, Instant};

// ---------------------------------------------------------------------- libc bits (setsockopt only)

#[allow(non_camel_case_types)]
type c_int = i32;
extern "C" {
    fn setsockopt(fd: c_int, level: c_int, name: c_int, val: *const std::ffi::c_void, len: u32) -> c_int;
}
const SOL_SOCKET: c_int = 1;
const SO_KEEPALIVE: c_int = 9;
const SO_LINGER: c_int = 13;
const IPPROTO_IP: c_int = 0;
const IP_TOS: c_int = 1;

fn sockopt_int(fd: c_int, level: c_int, name: c_int, v: c_int) {
    unsafe {
        setsockopt(fd, level, name, &v as *const c_int as *const _, 4);
    }
}

/// Close with RST instead of FIN (an upstream that failed must reset the app's connection, not end it cleanly).
pub fn set_linger0(s: &TcpStream) {
    let l: [c_int; 2] = [1, 0];
    unsafe {
        setsockopt(s.as_raw_fd(), SOL_SOCKET, SO_LINGER, l.as_ptr() as *const _, 8);
    }
}

fn tune(s: &TcpStream) {
    let _ = s.set_nodelay(true);
    sockopt_int(s.as_raw_fd(), SOL_SOCKET, SO_KEEPALIVE, 1);
    sockopt_int(s.as_raw_fd(), IPPROTO_IP, IP_TOS, 0x10); // IPTOS_LOWDELAY
}

// ---------------------------------------------------------------------- server address cache

struct Addrs {
    list: Vec<IpAddr>,
    at: Instant,
}

fn cache() -> &'static Mutex<HashMap<String, Addrs>> {
    static C: OnceLock<Mutex<HashMap<String, Addrs>>> = OnceLock::new();
    C.get_or_init(|| Mutex::new(HashMap::new()))
}

const ADDR_TTL: Duration = Duration::from_secs(600);

fn system_lookup(host: &str) -> Res<Vec<IpAddr>> {
    let h = host.to_string();
    let (tx, rx) = mpsc::channel();
    spawn("ajk-resolve", move || {
        let r = (h.as_str(), 0u16).to_socket_addrs().map(|it| it.map(|a| a.ip()).collect::<Vec<_>>());
        let _ = tx.send(r);
    });
    match rx.recv_timeout(Duration::from_secs(6)) {
        Ok(Ok(v)) if !v.is_empty() => {
            let mut v4: Vec<IpAddr> = v.iter().filter(|a| a.is_ipv4()).cloned().collect();
            let v6 = v.iter().filter(|a| a.is_ipv6()).cloned();
            v4.extend(v6);
            v4.dedup();
            Ok(v4)
        }
        _ => err("Cannot resolve server address"),
    }
}

/// Addresses of a server name, cached 10 min (IPv4 first; the one that worked last first of all). An expired entry is
/// answered at once and refreshed in the background, so a new connection never waits for a slow resolver again.
pub fn lookup(host: &str) -> Res<Vec<IpAddr>> {
    let h = host.trim().trim_start_matches('[').trim_end_matches(']');
    if let Ok(ip) = h.parse::<IpAddr>() {
        return Ok(vec![ip]);
    }
    let key = h.to_ascii_lowercase();
    let hit = lock(cache()).get(&key).map(|a| (a.list.clone(), a.at.elapsed() < ADDR_TTL));
    if let Some((list, fresh)) = hit {
        if !fresh {
            let k = key.clone();
            spawn("ajk-resolve-refresh", move || {
                if let Ok(v) = system_lookup(&k) {
                    lock(cache()).insert(k, Addrs { list: v, at: Instant::now() });
                }
            });
        }
        return Ok(list);
    }
    let v = system_lookup(h)?;
    lock(cache()).insert(key, Addrs { list: v.clone(), at: Instant::now() });
    Ok(v)
}

/// The network changed: cached addresses mean nothing on the new one.
pub fn forget_addresses() {
    lock(cache()).clear();
}

fn mark_good(host: &str, ip: IpAddr) {
    let key = host.to_ascii_lowercase();
    if let Some(a) = lock(cache()).get_mut(&key) {
        if let Some(i) = a.list.iter().position(|x| *x == ip) {
            if i > 0 {
                let x = a.list.remove(i);
                a.list.insert(0, x);
            }
        }
    }
}

/// Plain TCP connection to host:port, trying every address (4 s each, 10 s for the last one).
pub fn tcp_to_host(host: &str, port: u16) -> Res<TcpStream> {
    let ips = lookup(host)?;
    let mut last = emsg("connect failed");
    for (i, ip) in ips.iter().enumerate() {
        let to = if i == ips.len() - 1 { 10 } else { 4 };
        match TcpStream::connect_timeout(&SocketAddr::new(*ip, port), Duration::from_secs(to)) {
            Ok(s) => {
                tune(&s);
                if i > 0 {
                    mark_good(host, *ip);
                }
                return Ok(s);
            }
            Err(e) => last = Error::from(e),
        }
    }
    lock(cache()).remove(&host.to_ascii_lowercase()); // maybe the server moved: look it up again next time
    Err(match last {
        Error::Eof => emsg("Server closed the connection"),
        e => e,
    })
}

// ---------------------------------------------------------------------- buffered connection

struct Reader {
    s: TcpStream,
    buf: Vec<u8>,
    pos: usize,
}

/// A TCP connection (plain socket, a socket handed over by Kotlin, or a bridge pipe). Reads are buffered and must come
/// from one thread at a time; writes are whole and may come from any thread.
pub struct Conn {
    r: Mutex<Reader>,
    w: Mutex<TcpStream>,
    raw: TcpStream,
    closed: AtomicBool,
}

const RBUF: usize = 32 * 1024;

impl Conn {
    pub fn new(s: TcpStream) -> Res<Conn> {
        let r = s.try_clone()?;
        let w = s.try_clone()?;
        Ok(Conn { r: Mutex::new(Reader { s: r, buf: Vec::new(), pos: 0 }), w: Mutex::new(w), raw: s, closed: AtomicBool::new(false) })
    }

    fn rerr(&self, e: std::io::Error) -> Error {
        if self.closed.load(Ordering::Relaxed) {
            return Error::Eof;
        }
        match e.kind() {
            std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut => emsg("Server did not answer in time"),
            _ => Error::from(e),
        }
    }

    fn fill(&self, r: &mut Reader) -> Res<()> {
        if r.pos >= r.buf.len() {
            r.buf.clear();
            r.pos = 0;
        } else if r.pos > RBUF {
            r.buf.drain(..r.pos);
            r.pos = 0;
        }
        let old = r.buf.len();
        r.buf.resize(old + RBUF, 0);
        let n = loop {
            match r.s.read(&mut r.buf[old..]) {
                Ok(n) => break n,
                Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
                Err(e) => {
                    r.buf.truncate(old);
                    return Err(self.rerr(e));
                }
            }
        };
        r.buf.truncate(old + n);
        if n == 0 {
            return Err(Error::Eof);
        }
        Ok(())
    }

    pub fn read_full(&self, n: usize) -> Res<Vec<u8>> {
        let mut r = lock(&self.r);
        while r.buf.len() - r.pos < n {
            self.fill(&mut r)?;
        }
        let out = r.buf[r.pos..r.pos + n].to_vec();
        r.pos += n;
        Ok(out)
    }

    /// Up to `max` bytes, at least one.
    pub fn read_some(&self, max: usize) -> Res<Vec<u8>> {
        let mut r = lock(&self.r);
        if r.buf.len() == r.pos {
            self.fill(&mut r)?;
        }
        let n = (r.buf.len() - r.pos).min(max);
        let out = r.buf[r.pos..r.pos + n].to_vec();
        r.pos += n;
        Ok(out)
    }

    /// HTTP head including the blank line.
    pub fn read_head(&self) -> Res<String> {
        let mut r = lock(&self.r);
        let mut state = 0;
        let mut out = Vec::with_capacity(256);
        loop {
            if r.pos == r.buf.len() {
                self.fill(&mut r)?;
            }
            let b = r.buf[r.pos];
            r.pos += 1;
            out.push(b);
            if out.len() > 16384 {
                return err("HTTP header too large");
            }
            if b == 13 && (state == 0 || state == 2) {
                state += 1;
            } else if b == 10 && (state == 1 || state == 3) {
                state += 1;
                if state == 4 {
                    return Ok(latin1(&out));
                }
            } else {
                state = if b == 13 { 1 } else { 0 };
            }
        }
    }

    pub fn read_line(&self) -> Res<String> {
        let mut r = lock(&self.r);
        let mut out = Vec::new();
        loop {
            if r.pos == r.buf.len() {
                self.fill(&mut r)?;
            }
            let b = r.buf[r.pos];
            r.pos += 1;
            if b == 10 {
                return Ok(latin1(&out));
            }
            if b != 13 {
                out.push(b);
            }
            if out.len() > 4096 {
                return err("line too long");
            }
        }
    }

    pub fn send(&self, b: &[u8]) -> Res<()> {
        if b.is_empty() {
            return Ok(());
        }
        let mut w = lock(&self.w);
        w.write_all(b).map_err(|e| if self.closed.load(Ordering::Relaxed) { emsg("stream closed") } else { Error::from(e) })
    }

    /// Fails reads that take longer than `sec` (setSoTimeout).
    pub fn with_deadline<T>(&self, sec: f64, f: impl FnOnce() -> Res<T>) -> Res<T> {
        let _ = self.raw.set_read_timeout(Some(secs(sec.max(0.001))));
        let r = f();
        let _ = self.raw.set_read_timeout(None);
        r
    }

    pub fn set_write_timeout(&self, sec: Option<f64>) {
        let _ = self.raw.set_write_timeout(sec.map(secs));
    }

    pub fn set_read_timeout(&self, sec: Option<f64>) {
        let _ = self.raw.set_read_timeout(sec.map(secs));
    }

    pub fn shutdown_output(&self) {
        let _ = self.raw.shutdown(Shutdown::Write);
    }

    /// Closes the connection; blocked readers and writers in other threads return at once.
    pub fn close(&self) {
        if self.closed.swap(true, Ordering::Relaxed) {
            return;
        }
        let _ = self.raw.shutdown(Shutdown::Both);
    }

    pub fn reset(&self) {
        set_linger0(&self.raw);
        self.close();
    }

    pub fn is_closed(&self) -> bool {
        self.closed.load(Ordering::Relaxed)
    }
}

impl Drop for Conn {
    fn drop(&mut self) {
        let _ = self.raw.shutdown(Shutdown::Both);
    }
}

// ---------------------------------------------------------------------- HTTP helpers

pub fn first_line(head: &str) -> &str {
    head.split("\r\n").next().unwrap_or(head)
}

pub fn status_is(head: &str, code: &str) -> bool {
    first_line(head).contains(&format!(" {}", code))
}

pub fn header<'a>(head: &'a str, name: &str) -> Option<&'a str> {
    head.split("\r\n").skip(1).find_map(|l| {
        let c = l.find(':')?;
        if l[..c].trim().eq_ignore_ascii_case(name) {
            Some(l[c + 1..].trim())
        } else {
            None
        }
    })
}

pub fn content_length(head: &str) -> usize {
    header(head, "content-length").and_then(|v| v.parse().ok()).unwrap_or(0)
}

// ---------------------------------------------------------------------- bridge to Kotlin

/// Loopback server of the Kotlin side (CoreBridge.kt): opens TLS / proxy / payload connections with Android's TLS
/// (certificate check, self-signed pins) and carries the transports that stay in Java (V2RAY, gRPC, DNS tunnels ...).
/// Every request starts with a random token, so no other app on the phone can use it.
#[derive(Clone, Default)]
pub struct Bridge {
    pub port: u16,
    pub token: String,
}

/// What a DIAL answer gives back: the connection, and the WebSocket answer when the handshake went out in the payload.
pub struct Dialed {
    pub conn: Conn,
    pub head: Option<String>,
    pub key: Option<String>,
}

impl Bridge {
    pub fn enabled(&self) -> bool {
        self.port != 0
    }

    /// Opens a bridge connection and sends `cmd`; returns the stream and the first answer line ("ERR ..." becomes an error).
    pub fn request(&self, cmd: &str, timeout_s: f64) -> Res<(TcpStream, String)> {
        if !self.enabled() {
            return err("bridge not available");
        }
        let s = TcpStream::connect_timeout(&SocketAddr::from(([127, 0, 0, 1], self.port)), Duration::from_secs(3))
            .map_err(|_| emsg("VPN core bridge is not running"))?;
        let _ = s.set_nodelay(true);
        (&s).write_all(format!("{} {}\n", self.token, cmd).as_bytes())?;
        let _ = s.set_read_timeout(Some(secs(timeout_s)));
        // byte by byte: nothing after the answer line may be read here (it belongs to the pipe)
        let mut line = Vec::new();
        let mut b = [0u8; 1];
        loop {
            match (&s).read(&mut b) {
                Ok(0) => return err("VPN core bridge closed the connection"),
                Ok(_) => {
                    if b[0] == b'\n' {
                        break;
                    }
                    line.push(b[0]);
                    if line.len() > 8192 {
                        return err("bad bridge answer");
                    }
                }
                Err(e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
                Err(e) if matches!(e.kind(), std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut) => {
                    return err("Server did not answer in time")
                }
                Err(e) => return Err(Error::from(e)),
            }
        }
        let _ = s.set_read_timeout(None);
        let line = String::from_utf8_lossy(&line).to_string();
        if let Some(m) = line.strip_prefix("ERR ") {
            return Err(emsg(m));
        }
        Ok((s, line))
    }

    /// The server connection of the profile made by Kotlin (Transport.dial): TLS, HTTP proxy, payload injector.
    /// A plain socket is handed over by its file descriptor (no copying); a TLS socket is piped through the bridge.
    pub fn dial(&self, ws_key: Option<&str>) -> Res<Dialed> {
        let (s, line) = self.request(&format!("DIAL {}", ws_key.unwrap_or("-")), 30.0)?;
        let w: Vec<&str> = line.split(' ').collect();
        let opt = |i: usize| w.get(i).filter(|x| **x != "-").map(|x| x.to_string());
        let (conn, hi) = match w.first().copied() {
            Some("FD") => {
                let fd: i32 = w.get(1).and_then(|x| x.parse().ok()).ok_or_else(|| emsg("bad bridge answer"))?;
                if fd < 0 {
                    return err("bad bridge answer");
                }
                drop(s);
                let t = unsafe { TcpStream::from_raw_fd(fd) };
                tune(&t);
                (Conn::new(t)?, 2)
            }
            Some("PIPE") => (Conn::new(s)?, 1),
            _ => return err("bad bridge answer"),
        };
        let head = opt(hi).and_then(|h| b64decode(h.as_bytes())).map(|b| latin1(&b));
        let key = opt(hi + 1);
        Ok(Dialed { conn, head, key })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;

    #[test]
    fn conn_reads() {
        let l = TcpListener::bind("127.0.0.1:0").unwrap();
        let a = l.local_addr().unwrap();
        std::thread::spawn(move || {
            let (mut s, _) = l.accept().unwrap();
            s.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhelloline\r\nrest").unwrap();
        });
        let c = Conn::new(TcpStream::connect(a).unwrap()).unwrap();
        let h = c.read_head().unwrap();
        assert!(status_is(&h, "200"));
        assert_eq!(content_length(&h), 5);
        assert_eq!(c.read_full(5).unwrap(), b"hello");
        assert_eq!(c.read_line().unwrap(), "line");
        assert_eq!(c.read_some(100).unwrap(), b"rest");
        assert_eq!(c.read_some(1), Err(Error::Eof));
    }
}
