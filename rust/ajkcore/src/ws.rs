//! Client side WebSocket (RFC 6455) carrying binary frames (ajk/transport.py WSStream).

use crate::channel::Stream;
use crate::crypto::sha1;
use crate::net::{self, Conn};
use crate::profile::Profile;
use crate::util::*;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

const GUID: &str = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

/// Marker text of "the server / CDN did not switch protocols" (XHTTP can be used instead).
pub const UPGRADE_REFUSED: &str = "websocket upgrade refused: ";

pub fn is_upgrade_refused(e: &Error) -> bool {
    matches!(e, Error::Msg(m) if m.starts_with(UPGRADE_REFUSED))
}

pub struct WsStream {
    c: Arc<Conn>,
    cur: Mutex<(Vec<u8>, usize)>,
    closed: AtomicBool,
}

impl WsStream {
    pub fn open(p: &Profile) -> Res<WsStream> {
        let mut key = b64encode(&rand_bytes(16));
        let d = p.dial(Some(&key))?;
        let c = d.conn;
        let r = (|| {
            let head = match d.head {
                Some(h) => {
                    // the handshake went out inside the payload
                    if let Some(k) = d.key {
                        key = k;
                    }
                    h
                }
                None => {
                    let scheme = if p.tls { "https://" } else { "http://" };
                    let req = format!(
                        "GET {} HTTP/1.1\r\nHost: {}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: {}\r\n\
                         Sec-WebSocket-Version: 13\r\nOrigin: {}{}\r\nPragma: no-cache\r\nCache-Control: no-cache\r\n\
                         User-Agent: Mozilla/5.0\r\n\r\n",
                        p.path, p.host_header, key, scheme, p.host_header
                    );
                    c.send(req.as_bytes())?;
                    c.with_deadline(15.0, || c.read_head())?
                }
            };
            if !net::status_is(&head, "101") {
                return err(format!("{}{}", UPGRADE_REFUSED, net::first_line(&head)));
            }
            let accept = b64encode(&sha1(format!("{}{}", key, GUID).as_bytes()));
            if !head.contains(&accept) {
                return err("bad websocket accept key");
            }
            Ok(())
        })();
        if let Err(e) = r {
            c.close();
            return Err(e);
        }
        Ok(WsStream { c: Arc::new(c), cur: Mutex::new((Vec::new(), 0)), closed: AtomicBool::new(false) })
    }

    pub fn frame(op: u8, payload: &[u8]) -> Vec<u8> {
        let len = payload.len();
        let mut f = Vec::with_capacity(len + 14);
        f.push(0x80 | op);
        if len < 126 {
            f.push(0x80 | len as u8);
        } else if len < 65536 {
            f.extend_from_slice(&[0x80 | 126, (len >> 8) as u8, len as u8]);
        } else {
            f.push(0x80 | 127);
            f.extend_from_slice(&(len as u64).to_be_bytes());
        }
        let mut mk = [0u8; 4];
        fill_random(&mut mk);
        f.extend_from_slice(&mk);
        let start = f.len();
        f.extend_from_slice(payload);
        let m = u32::from_ne_bytes(mk);
        let body = &mut f[start..];
        let mut chunks = body.chunks_exact_mut(4);
        for c in &mut chunks {
            let v = u32::from_ne_bytes([c[0], c[1], c[2], c[3]]) ^ m;
            c.copy_from_slice(&v.to_ne_bytes());
        }
        for (i, b) in chunks.into_remainder().iter_mut().enumerate() {
            *b ^= mk[i & 3];
        }
        f
    }

    /// Reads frames until a data frame arrives.
    fn fill(&self) -> Res<Vec<u8>> {
        loop {
            let h = self.c.read_full(2)?;
            let op = h[0] & 0x0f;
            let mut ln = (h[1] & 0x7f) as u64;
            if ln == 126 {
                let e = self.c.read_full(2)?;
                ln = u16be(&e, 0) as u64;
            } else if ln == 127 {
                let e = self.c.read_full(8)?;
                ln = u64::from_be_bytes(e.try_into().unwrap());
            }
            if ln > 1 << 24 {
                return err("ws frame too large");
            }
            let mk = if h[1] & 0x80 != 0 { Some(self.c.read_full(4)?) } else { None };
            let mut data = if ln > 0 { self.c.read_full(ln as usize)? } else { Vec::new() };
            if let Some(m) = mk {
                for (i, b) in data.iter_mut().enumerate() {
                    *b ^= m[i & 3];
                }
            }
            match op {
                0x0 | 0x1 | 0x2 => {
                    if !data.is_empty() {
                        return Ok(data);
                    }
                }
                0x8 => return Err(Error::Eof), // closed by the server
                0x9 => self.c.send(&Self::frame(0xA, &data))?,
                _ => {}
            }
        }
    }

    pub fn read_some(&self) -> Res<Vec<u8>> {
        let mut cur = lock(&self.cur);
        if cur.1 >= cur.0.len() {
            return self.fill();
        }
        let out = cur.0[cur.1..].to_vec();
        *cur = (Vec::new(), 0);
        Ok(out)
    }
}

impl Stream for WsStream {
    fn read_full(&self, n: usize) -> Res<Vec<u8>> {
        let mut cur = lock(&self.cur);
        let mut out = Vec::with_capacity(n);
        while out.len() < n {
            if cur.1 >= cur.0.len() {
                *cur = (self.fill()?, 0);
            }
            let k = (n - out.len()).min(cur.0.len() - cur.1);
            out.extend_from_slice(&cur.0[cur.1..cur.1 + k]);
            cur.1 += k;
        }
        Ok(out)
    }

    fn write(&self, b: &[u8]) -> Res<()> {
        if self.closed.load(Ordering::Relaxed) {
            return err("stream closed");
        }
        self.c.send(&Self::frame(0x2, b))
    }

    fn close(&self) {
        if self.closed.swap(true, Ordering::Relaxed) {
            return;
        }
        let c = self.c.clone();
        spawn("ajk-ws-close", move || {
            c.set_write_timeout(Some(1.0)); // a writer stuck on a dead path lets go
            let _ = c.send(&WsStream::frame(0x8, &[]));
            c.close();
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn frame_masks() {
        let p: Vec<u8> = (0..300u32).map(|x| x as u8).collect();
        let f = WsStream::frame(2, &p);
        assert_eq!(f[0], 0x82);
        assert_eq!(f[1], 0x80 | 126);
        let mk = &f[4..8];
        let body: Vec<u8> = f[8..].iter().enumerate().map(|(i, b)| b ^ mk[i & 3]).collect();
        assert_eq!(body, p);
    }
}
