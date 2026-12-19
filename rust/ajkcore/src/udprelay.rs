//! The app's UDP (games, voice / video calls, QUIC when allowed) through the server: one association per
//! (app port, destination). DNS (53) goes to the DNS proxy instead.

use crate::channel::UdpTun;
use crate::netstack::{FlowKey, Stack};
use crate::util::*;
use std::collections::{HashMap, VecDeque};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

const MAX_ASSOC: usize = 128; // the least recently used one is closed beyond this
const QUEUE: usize = 1024; // datagrams waiting for a slow tunnel; more are dropped (it is UDP)
const IDLE_MS: i64 = 120_000; // a quiet game lobby keeps its server-side port (a new one = "new player")
const RETRY_MS: i64 = 2000; // after a failed open: do not reconnect for every datagram

struct ASt {
    out: VecDeque<Vec<u8>>,
    last_use: i64,
    failed_at: i64,
    closed: bool,
    tunnel: Option<Arc<dyn UdpTun>>,
}

struct Assoc {
    key: FlowKey,
    m: Mutex<ASt>,
    cv: Condvar,
}

impl Assoc {
    fn run(self: Arc<Self>, st: Arc<Stack>) {
        let t = match st.up.open_udp(&ip_string(self.key.dst), self.key.dport) {
            Ok(t) => t,
            Err(_) => {
                let mut a = lock(&self.m);
                a.failed_at = now_ms(); // never opened: keep the entry a moment so we do not hammer
                a.out.clear();
                return;
            }
        };
        {
            let mut a = lock(&self.m);
            if a.closed {
                drop(a);
                t.close();
                return;
            }
            a.tunnel = Some(t.clone());
        }
        let (me, st2, t2) = (self.clone(), st.clone(), t.clone());
        spawn("ajk-udp-rx", move || {
            while let Ok(Some(d)) = t2.recv() {
                if d.len() > 65507 {
                    continue;
                }
                lock(&me.m).last_use = now_ms();
                st2.add_down(d.len());
                st2.send_udp(me.key.dst, me.key.dport, me.key.src, me.key.sport, &d);
            }
            me.close(&st2); // the next datagram from the app opens a fresh one
        });
        loop {
            let d = {
                let g = lock(&self.m);
                let (mut a, _) = wait_until(&self.cv, g, Some(Instant::now() + Duration::from_secs(1)), |a| a.closed || !a.out.is_empty());
                if a.closed {
                    return;
                }
                match a.out.pop_front() {
                    Some(d) => d,
                    None => continue,
                }
            };
            if t.send(&d).is_err() {
                self.close(&st);
                return;
            }
            st.add_up(d.len());
        }
    }

    fn close(&self, st: &Stack) {
        let t = {
            let mut a = lock(&self.m);
            a.closed = true;
            a.tunnel.take()
        };
        self.cv.notify_all();
        st.relay.remove(&self.key, self);
        if let Some(t) = t {
            t.close();
        }
    }
}

#[derive(Default)]
pub struct UdpRelay {
    map: Mutex<HashMap<FlowKey, Arc<Assoc>>>,
}

impl UdpRelay {
    fn remove(&self, k: &FlowKey, a: &Assoc) {
        let mut m = lock(&self.map);
        if m.get(k).map_or(false, |x| std::ptr::eq(Arc::as_ptr(x), a)) {
            m.remove(k);
        }
    }

    /// One datagram from the app. Called on the TUN reader thread: never blocks.
    pub fn send(&self, st: &Arc<Stack>, key: FlowKey, data: Vec<u8>) {
        let now = now_ms();
        let (a, fresh, evict) = {
            let mut m = lock(&self.map);
            match m.get(&key) {
                Some(a) => (a.clone(), false, None),
                None => {
                    let mut evict = None;
                    if m.len() >= MAX_ASSOC {
                        evict = m.values().min_by_key(|a| lock(&a.m).last_use).cloned();
                        if let Some(e) = &evict {
                            m.remove(&e.key);
                        }
                    }
                    let a = Arc::new(Assoc {
                        key,
                        m: Mutex::new(ASt { out: VecDeque::new(), last_use: now, failed_at: 0, closed: false, tunnel: None }),
                        cv: Condvar::new(),
                    });
                    m.insert(key, a.clone());
                    (a, true, evict)
                }
            }
        };
        if let Some(e) = evict {
            e.close(st);
        }
        {
            let mut s = lock(&a.m);
            s.last_use = now;
            if s.failed_at == 0 {
                if s.out.len() >= QUEUE {
                    s.out.pop_front();
                }
                s.out.push_back(data);
            }
        }
        a.cv.notify_all();
        if fresh {
            let st = st.clone();
            spawn("ajk-udp", move || a.run(st));
        }
    }

    pub fn tick(&self, st: &Stack, now: i64) {
        let all: Vec<Arc<Assoc>> = lock(&self.map).values().cloned().collect();
        for a in all {
            let (idle, failed) = {
                let s = lock(&a.m);
                (now - s.last_use > IDLE_MS, s.failed_at != 0 && now - s.failed_at > RETRY_MS)
            };
            if idle || failed {
                a.close(st);
            }
        }
    }

    pub fn close_all(&self, st: &Stack) {
        let all: Vec<Arc<Assoc>> = lock(&self.map).values().cloned().collect();
        for a in all {
            a.close(st);
        }
    }
}
