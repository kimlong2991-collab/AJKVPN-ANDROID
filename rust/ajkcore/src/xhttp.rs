//! AJK XHTTP client stream: downlink = one long chunked GET, uplink = sequenced POSTs on up to 4 parallel connections
//! (the server reorders them). A server that understands X-AJK-KA sends a keep-alive chunk at least every 15 s, so 45 s
//! of silence on the downlink means the network is gone.

use crate::channel::Stream;
use crate::net::{self, Conn};
use crate::profile::Profile;
use crate::util::*;
use std::collections::VecDeque;
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

const MAX_BUF: usize = 1 << 20;
const MAX_POST: usize = 262144;
const UP_BUDGET: usize = 2 * MAX_POST;
const UP_CONNS: usize = 4;

#[derive(Default)]
struct St {
    chunks: VecDeque<Vec<u8>>,
    off: usize,
    total: usize,
    eof: bool,
    err: Option<Error>,
    closed: bool,
    close_start: bool,
    up_q: VecDeque<Option<Vec<u8>>>, // None = CLOSE
    up_queued: usize,
    up_seq: u64,
    up_closing: bool,
    up_threads: usize,
    up_running: usize,
    up_wide: bool,
    up_total: usize,
    up_up: bool,
    down_up: bool,
    conns: Vec<Arc<Conn>>,
}

struct Inner {
    p: Profile,
    base: String,
    sid: String,
    m: Mutex<St>,
    cv: Condvar,
}

pub struct XhttpStream {
    i: Arc<Inner>,
}

impl XhttpStream {
    pub fn new(p: &Profile) -> XhttpStream {
        let i = Arc::new(Inner {
            p: p.clone(),
            base: p.path.trim_end_matches('/').to_string(),
            sid: hex(&rand_bytes(8)),
            m: Mutex::new(St::default()),
            cv: Condvar::new(),
        });
        let d = i.clone();
        spawn("ajk-xhttp-down", move || d.down_loop());
        Inner::start_up(&i, true);
        XhttpStream { i }
    }

    /// Waits until both connections are established (TCP + TLS done), for the pre-warmed pool.
    pub fn await_ready(&self, d: Duration) -> bool {
        let g = lock(&self.i.m);
        let (g, _) = wait_until(&self.i.cv, g, Some(Instant::now() + d), |s| {
            (s.up_up && s.down_up) || s.closed || s.eof || s.err.is_some()
        });
        g.up_up && g.down_up && !g.closed && !g.eof && g.err.is_none()
    }
}

impl Inner {
    fn fail(&self, e: Error) {
        let mut s = lock(&self.m);
        if s.err.is_none() {
            s.err = Some(e);
        }
        s.eof = true;
        self.cv.notify_all();
    }

    fn closed(&self) -> bool {
        lock(&self.m).closed
    }

    fn start_up(me: &Arc<Inner>, first: bool) {
        {
            let mut s = lock(&me.m);
            if s.closed || s.up_threads >= UP_CONNS {
                return;
            }
            s.up_threads += 1;
            s.up_running += 1;
        }
        let i = me.clone();
        spawn("ajk-xhttp-up", move || {
            let r = Inner::up_loop(&i, first);
            {
                let mut s = lock(&i.m);
                s.up_running -= 1;
                i.cv.notify_all();
            }
            if let Err(e) = r {
                if !i.closed() {
                    i.fail(e);
                }
            }
        });
    }

    fn down_loop(&self) {
        let r = (|| -> Res<()> {
            let c = Arc::new(self.p.dial(None)?.conn);
            {
                let mut s = lock(&self.m);
                if s.closed {
                    c.close();
                    return Ok(());
                }
                s.conns.push(c.clone());
            }
            c.send(
                format!(
                    "GET {}/{} HTTP/1.1\r\nHost: {}\r\nAccept: */*\r\nUser-Agent: Mozilla/5.0\r\nCache-Control: no-store\r\nX-AJK-KA: 1\r\n\r\n",
                    self.base, self.sid, self.p.host_header
                )
                .as_bytes(),
            )?;
            {
                let mut s = lock(&self.m);
                s.down_up = true;
                self.cv.notify_all();
            }
            let head = c.with_deadline(15.0, || c.read_head())?;
            if !net::status_is(&head, "200") {
                return err("xhttp downlink refused (check path/host)");
            }
            // keep-alive server: 45 s without even a keep-alive chunk = the network is gone
            let ka = head.to_ascii_lowercase().contains("\r\nx-ajk-ka:");
            if ka {
                c.set_read_timeout(Some(45.0));
            }
            loop {
                let mut line = c.read_line().map_err(|e| match e {
                    Error::Msg(m) if ka && m.contains("did not answer") => emsg("xhttp downlink timed out (network lost?)"),
                    e => e,
                })?;
                let mut keep_alive = false;
                if let Some(semi) = line.find(';') {
                    keep_alive = line[semi + 1..].trim().starts_with("ka");
                    line.truncate(semi);
                }
                let size = usize::from_str_radix(line.trim(), 16).map_err(|_| emsg("bad chunk size (server did not speak XHTTP)"))?;
                if size == 0 {
                    break;
                }
                if size > 1 << 24 {
                    return err("xhttp downlink is not a chunked stream (CDN/host mismatch?)");
                }
                let data = c.read_full(size)?;
                c.read_full(2)?; // CRLF
                if !keep_alive {
                    self.put(data);
                }
            }
            let mut s = lock(&self.m);
            s.eof = true;
            self.cv.notify_all();
            Ok(())
        })();
        if let Err(e) = r {
            if self.closed() {
                let mut s = lock(&self.m);
                s.eof = true;
                self.cv.notify_all();
            } else {
                self.fail(e);
            }
        }
    }

    fn put(&self, d: Vec<u8>) {
        let g = lock(&self.m);
        let (mut s, _) = wait_until(&self.cv, g, None, |s| s.total <= MAX_BUF || s.closed);
        s.total += d.len();
        s.chunks.push_back(d);
        self.cv.notify_all();
    }

    /// Next POST body (merging what is already queued) and its sequence number; None = the stream is closing.
    fn next_post(me: &Arc<Inner>) -> Option<(Vec<u8>, u64)> {
        let g = lock(&me.m);
        let (mut s, _) = wait_until(&me.cv, g, None, |s| s.up_closing || !s.up_q.is_empty());
        if s.up_closing {
            return None;
        }
        let mut data = match s.up_q.pop_front().unwrap() {
            None => {
                s.up_closing = true; // wakes the other upload connections too
                me.cv.notify_all();
                return None;
            }
            Some(d) => d,
        };
        s.up_queued -= data.len().min(UP_BUDGET);
        while data.len() < MAX_POST {
            match s.up_q.front() {
                Some(Some(n)) if data.len() + n.len() <= MAX_POST => {
                    let n = s.up_q.pop_front().unwrap().unwrap();
                    s.up_queued -= n.len().min(UP_BUDGET);
                    data.extend_from_slice(&n);
                }
                _ => break,
            }
        }
        let more = matches!(s.up_q.front(), Some(Some(_)));
        let seq = s.up_seq;
        s.up_seq += 1;
        me.cv.notify_all();
        drop(s);
        if more {
            Inner::start_up(me, false); // data still waiting after this POST: bring up another upload connection
        }
        Some((data, seq))
    }

    fn up_loop(me: &Arc<Inner>, first: bool) -> Res<()> {
        let c = match me.p.dial(None) {
            Ok(d) => Arc::new(d.conn),
            Err(e) => {
                return if first { Err(e) } else { Ok(()) }; // an extra connection that did not open: the others carry on
            }
        };
        {
            let mut s = lock(&me.m);
            if s.closed {
                c.close();
                return Ok(());
            }
            s.conns.push(c.clone());
            if first {
                s.up_up = true;
            }
            me.cv.notify_all();
        }
        while let Some((data, seq)) = Inner::next_post(me) {
            let mut req = format!(
                "POST {}/{}/{} HTTP/1.1\r\nHost: {}\r\nContent-Type: application/octet-stream\r\nContent-Length: {}\r\n\r\n",
                me.base,
                me.sid,
                seq,
                me.p.host_header,
                data.len()
            )
            .into_bytes();
            req.extend_from_slice(&data);
            c.send(&req)?;
            let h = c.with_deadline(60.0, || c.read_head())?;
            if !net::status_is(&h, "200") {
                return err("xhttp uplink refused");
            }
            let cl = net::content_length(&h);
            if cl > 0 {
                c.read_full(cl)?;
            }
        }
        Ok(())
    }
}

impl Stream for XhttpStream {
    fn read_full(&self, n: usize) -> Res<Vec<u8>> {
        let g = lock(&self.i.m);
        let (mut s, _) = wait_until(&self.i.cv, g, None, |s| s.total >= n || s.eof);
        if s.total < n {
            return Err(s.err.clone().unwrap_or(Error::Eof));
        }
        let mut out = Vec::with_capacity(n);
        while out.len() < n {
            let off = s.off;
            let c = s.chunks.front().unwrap();
            let k = (n - out.len()).min(c.len() - off);
            out.extend_from_slice(&c[off..off + k]);
            let clen = c.len();
            s.off += k;
            if s.off >= clen {
                s.chunks.pop_front();
                s.off = 0;
            }
        }
        s.total -= n;
        self.i.cv.notify_all();
        Ok(out)
    }

    fn write(&self, b: &[u8]) -> Res<()> {
        if b.is_empty() {
            return Ok(());
        }
        let cost = b.len().min(UP_BUDGET);
        let g = lock(&self.i.m);
        if let Some(e) = &g.err {
            return Err(e.clone());
        }
        if g.closed || g.close_start {
            return err("stream closed");
        }
        let (mut s, _) = wait_until(&self.i.cv, g, None, |s| {
            s.up_queued + cost <= UP_BUDGET || s.err.is_some() || s.closed || s.up_closing
        });
        if let Some(e) = &s.err {
            return Err(e.clone());
        }
        if s.closed || s.up_closing {
            return err("stream closed");
        }
        s.up_queued += cost;
        s.up_q.push_back(Some(b.to_vec()));
        s.up_total += b.len();
        // a real upload (photo / video): open the other upload connections now, together
        let widen = !s.up_wide && s.up_total >= 24 * 1024;
        if widen {
            s.up_wide = true;
        }
        self.i.cv.notify_all();
        drop(s);
        if widen {
            for _ in 1..UP_CONNS {
                Inner::start_up(&self.i, false);
            }
        }
        Ok(())
    }

    fn close(&self) {
        {
            let mut s = lock(&self.i.m);
            if s.closed || s.close_start {
                return;
            }
            s.close_start = true;
            s.up_q.push_back(None); // flush pending uplink, then stop
            self.i.cv.notify_all();
        }
        let i = self.i.clone();
        spawn("ajk-xhttp-close", move || {
            let g = lock(&i.m);
            let (mut s, _) = wait_until(&i.cv, g, Some(Instant::now() + Duration::from_secs(3)), |s| s.up_running == 0);
            s.closed = true;
            s.eof = true;
            s.up_closing = true;
            let conns = std::mem::take(&mut s.conns);
            i.cv.notify_all();
            drop(s);
            for c in conns {
                c.close();
            }
        });
    }

    fn alive(&self) -> bool {
        let s = lock(&self.i.m);
        !s.closed && !s.close_start && !s.eof && s.err.is_none()
    }
}
