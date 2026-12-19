//! Small helpers: errors, clocks, randomness, base64, a timed wait, a FIFO.

use std::fmt;
use std::fs::File;
use std::io::Read;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Condvar, Mutex, MutexGuard, OnceLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

// ---------------------------------------------------------------------- errors

/// Error with a human readable message (shown to the user as is). `Eof` is the clean end of a stream.
#[derive(Clone, Debug, PartialEq)]
pub enum Error {
    Eof,
    Msg(String),
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Error::Eof => f.write_str("connection closed"),
            Error::Msg(m) => f.write_str(m),
        }
    }
}

pub type Res<T> = Result<T, Error>;

pub fn err<T>(m: impl Into<String>) -> Res<T> {
    Err(Error::Msg(m.into()))
}

pub fn emsg(m: impl Into<String>) -> Error {
    Error::Msg(m.into())
}

impl From<std::io::Error> for Error {
    fn from(e: std::io::Error) -> Self {
        use std::io::ErrorKind::*;
        match e.kind() {
            UnexpectedEof | BrokenPipe | ConnectionAborted | NotConnected => Error::Eof,
            ConnectionRefused => emsg("Server refused the connection (check address and port)"),
            ConnectionReset => emsg("Connection reset by the network"),
            TimedOut | WouldBlock => emsg("Server timed out"),
            _ => emsg(format!("Network error ({})", e)),
        }
    }
}

// ---------------------------------------------------------------------- time

fn epoch() -> Instant {
    static E: OnceLock<Instant> = OnceLock::new();
    *E.get_or_init(Instant::now)
}

/// Monotonic seconds.
pub fn now_s() -> f64 {
    epoch().elapsed().as_secs_f64()
}

/// Monotonic milliseconds.
pub fn now_ms() -> i64 {
    epoch().elapsed().as_millis() as i64
}

/// Wall clock seconds since 1970.
pub fn unix_s() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0)
}

pub fn secs(s: f64) -> Duration {
    Duration::from_secs_f64(s.max(0.0))
}

// ---------------------------------------------------------------------- randomness

/// Fills `b` with random bytes: /dev/urandom, mixed into a ChaCha20 based generator so a read error can never
/// leave zeros (the kernel source is always there on Android / Linux).
pub fn fill_random(b: &mut [u8]) {
    static SEED: OnceLock<[u8; 32]> = OnceLock::new();
    static CTR: AtomicU64 = AtomicU64::new(0);
    let seed = SEED.get_or_init(|| {
        let mut s = [0u8; 32];
        if let Ok(mut f) = File::open("/dev/urandom") {
            let _ = f.read_exact(&mut s);
        }
        // add the clocks in case the read failed
        let t = SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_nanos()).unwrap_or(0);
        for (i, x) in t.to_le_bytes().iter().enumerate() {
            s[i] ^= *x;
        }
        let m = Instant::now().elapsed().as_nanos() as u64 ^ (&s as *const _ as u64);
        for (i, x) in m.to_le_bytes().iter().enumerate() {
            s[16 + i] ^= *x;
        }
        s
    });
    let mut off = 0;
    while off < b.len() {
        let c = CTR.fetch_add(1, Ordering::Relaxed);
        let mut nonce = [0u8; 12];
        nonce[..8].copy_from_slice(&c.to_le_bytes());
        let block = crate::crypto::chacha20_block(seed, 0, &nonce);
        let n = (b.len() - off).min(64);
        b[off..off + n].copy_from_slice(&block[..n]);
        off += n;
    }
}

pub fn rand_bytes(n: usize) -> Vec<u8> {
    let mut v = vec![0u8; n];
    fill_random(&mut v);
    v
}

pub fn rand_u32() -> u32 {
    let mut b = [0u8; 4];
    fill_random(&mut b);
    u32::from_le_bytes(b)
}

pub fn rand_below(n: u32) -> u32 {
    if n <= 1 {
        0
    } else {
        rand_u32() % n
    }
}

// ---------------------------------------------------------------------- bytes

#[inline]
pub fn u16be(b: &[u8], o: usize) -> usize {
    (b[o] as usize) << 8 | b[o + 1] as usize
}

#[inline]
pub fn u32be(b: &[u8], o: usize) -> u32 {
    u32::from_be_bytes([b[o], b[o + 1], b[o + 2], b[o + 3]])
}

#[inline]
pub fn put16(b: &mut [u8], o: usize, v: usize) {
    b[o] = (v >> 8) as u8;
    b[o + 1] = v as u8;
}

#[inline]
pub fn put32(b: &mut [u8], o: usize, v: u32) {
    b[o..o + 4].copy_from_slice(&v.to_be_bytes());
}

pub fn parse_ipv4(s: &str) -> Option<[u8; 4]> {
    let mut out = [0u8; 4];
    let mut n = 0;
    for part in s.split('.') {
        if n == 4 || part.is_empty() || part.len() > 3 || !part.bytes().all(|c| c.is_ascii_digit()) {
            return None;
        }
        let v: u32 = part.parse().ok()?;
        if v > 255 {
            return None;
        }
        out[n] = v as u8;
        n += 1;
    }
    if n == 4 {
        Some(out)
    } else {
        None
    }
}

pub fn ip_string(a: u32) -> String {
    format!("{}.{}.{}.{}", a >> 24, (a >> 16) & 255, (a >> 8) & 255, a & 255)
}

pub fn latin1(b: &[u8]) -> String {
    b.iter().map(|&c| c as char).collect()
}

pub fn hex(b: &[u8]) -> String {
    const H: &[u8; 16] = b"0123456789abcdef";
    let mut s = String::with_capacity(b.len() * 2);
    for &x in b {
        s.push(H[(x >> 4) as usize] as char);
        s.push(H[(x & 15) as usize] as char);
    }
    s
}

pub fn unhex(s: &str) -> Option<Vec<u8>> {
    let s = s.trim().replace(':', "");
    if s.len() % 2 != 0 {
        return None;
    }
    (0..s.len()).step_by(2).map(|i| u8::from_str_radix(&s[i..i + 2], 16).ok()).collect()
}

// ---------------------------------------------------------------------- base64

const B64: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

pub fn b64encode(d: &[u8]) -> String {
    let mut out = String::with_capacity((d.len() + 2) / 3 * 4);
    for c in d.chunks(3) {
        let n = (c[0] as u32) << 16 | (*c.get(1).unwrap_or(&0) as u32) << 8 | *c.get(2).unwrap_or(&0) as u32;
        out.push(B64[(n >> 18) as usize & 63] as char);
        out.push(B64[(n >> 12) as usize & 63] as char);
        out.push(if c.len() > 1 { B64[(n >> 6) as usize & 63] as char } else { '=' });
        out.push(if c.len() > 2 { B64[n as usize & 63] as char } else { '=' });
    }
    out
}

/// Lenient decoder: whitespace skipped, stops at '=', accepts the URL-safe alphabet too.
pub fn b64decode(src: &[u8]) -> Option<Vec<u8>> {
    let mut out = Vec::with_capacity(src.len() * 3 / 4);
    let (mut buf, mut bits) = (0u32, 0u32);
    for &c in src {
        let v = match c {
            b'=' => break,
            b'\r' | b'\n' | b' ' | b'\t' => continue,
            b'A'..=b'Z' => c - b'A',
            b'a'..=b'z' => c - b'a' + 26,
            b'0'..=b'9' => c - b'0' + 52,
            b'+' | b'-' => 62,
            b'/' | b'_' => 63,
            _ => return None,
        };
        buf = (buf << 6 | v as u32) & 0xff_ffff;
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push((buf >> bits) as u8);
        }
    }
    Some(out)
}

// ---------------------------------------------------------------------- locking

/// Lock that survives a panicking holder (a crashed worker must never poison the whole VPN).
pub fn lock<T>(m: &Mutex<T>) -> MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

/// Waits on `cv` until `pred` holds or `deadline` (None = forever) passes. Returns the guard and whether pred holds.
pub fn wait_until<'a, T, F: FnMut(&mut T) -> bool>(
    cv: &Condvar,
    mut g: MutexGuard<'a, T>,
    deadline: Option<Instant>,
    mut pred: F,
) -> (MutexGuard<'a, T>, bool) {
    loop {
        if pred(&mut g) {
            return (g, true);
        }
        match deadline {
            None => g = cv.wait(g).unwrap_or_else(|e| e.into_inner()),
            Some(d) => {
                let now = Instant::now();
                if now >= d {
                    let ok = pred(&mut g);
                    return (g, ok);
                }
                g = cv.wait_timeout(g, d - now).unwrap_or_else(|e| e.into_inner()).0;
            }
        }
    }
}

/// Starts a named thread with a small stack (hundreds of flows: memory matters on phones). Panics stay in the thread.
pub fn spawn<F: FnOnce() + Send + 'static>(name: &str, f: F) {
    let _ = std::thread::Builder::new()
        .name(name.to_string())
        .stack_size(256 * 1024)
        .spawn(move || {
            let _ = std::panic::catch_unwind(std::panic::AssertUnwindSafe(f));
        });
}

/// A one-shot wake with timeout (the sender loops of the transports sleep on it).
pub struct Wake {
    m: Mutex<bool>,
    c: Condvar,
}

impl Default for Wake {
    fn default() -> Self {
        Wake { m: Mutex::new(false), c: Condvar::new() }
    }
}

impl Wake {
    pub fn set(&self) {
        *lock(&self.m) = true;
        self.c.notify_all();
    }
    pub fn wait(&self, d: Duration) {
        let g = lock(&self.m);
        let (mut g, _) = wait_until(&self.c, g, Some(Instant::now() + d), |f| *f);
        *g = false;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn b64_roundtrip() {
        for n in 0..40 {
            let d = rand_bytes(n);
            assert_eq!(b64decode(b64encode(&d).as_bytes()).unwrap(), d);
        }
        assert_eq!(b64encode(b"hello"), "aGVsbG8=");
    }
    #[test]
    fn ipv4() {
        assert_eq!(parse_ipv4("1.2.3.4"), Some([1, 2, 3, 4]));
        assert_eq!(parse_ipv4("1.2.3"), None);
        assert_eq!(parse_ipv4("1.2.3.256"), None);
        assert_eq!(parse_ipv4("a.b.c.d"), None);
        assert_eq!(ip_string(0x01020304), "1.2.3.4");
    }
    #[test]
    fn random_differs() {
        assert_ne!(rand_bytes(16), rand_bytes(16));
    }
}
