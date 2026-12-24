//! DNS-over-UDP through one long-lived UDP association per resolver address.
//! Replies are matched to queries by (transaction id + question). Oversized answers are truncated (TC bit) so the
//! resolver retries over TCP. Cache: answers are kept for their TTL (clamped); expired positive answers are served at
//! once while a refresh runs behind; identical questions in flight are coalesced. AAAA gets an instant empty answer
//! (the tunnel is IPv4 only); on the slow DNS transports so do HTTPS / SVCB lookups. A lookup that runs out of time is
//! answered SERVFAIL at once. A tunnel that died silently is noticed by a probe and rebuilt; a slow resolver is hedged
//! to the other one (DNS 2).

use crate::channel::UdpTun;
use crate::netstack::Stack;
use crate::util::*;
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

const KEEPALIVE_MS: i64 = 25000;
const MAX_TRIES: u32 = 3;
const MAX_REPLY: usize = 1392; // MTU 1420 - IP / UDP headers
const MAX_ENTRIES: usize = 1500;
const MIN_TTL: i64 = 20;
const MAX_TTL: i64 = 1800;
const NEG_MIN: i64 = 10;
const NEG_MAX: i64 = 60;
const STALE_MS: i64 = 10 * 60 * 1000;

struct Timers {
    pending: i64,
    hedge: i64,
    retry: i64,
    suspect: i64,
    probe_fail: i64,
}

#[derive(Default)]
struct Done(AtomicBool);

impl Done {
    fn claim(&self) -> bool {
        !self.0.swap(true, Ordering::AcqRel)
    }
    fn is_done(&self) -> bool {
        self.0.load(Ordering::Acquire)
    }
}

struct Pending {
    ip: u32,
    port: u16,
    from: u32,
    at: i64,
    sent_at: i64,
    tries: u32,
    retried: bool,
    hedged: bool,
    probe: bool,
    qk: Option<String>,
    q: Vec<u8>,
    done: Arc<Done>,
}

struct Entry {
    resp: Vec<u8>,
    at: i64,
    expire: i64,
    stale_until: i64,
    ext_s: i64,
    used: u64,
}

struct Waiter {
    ip: u32,
    port: u16,
    d_ip: u32,
    id0: u8,
    id1: u8,
    rd: u8,
}

struct Flight {
    at: i64,
    extra: Vec<Waiter>,
}

#[derive(Default)]
struct Shared {
    cache: HashMap<String, Entry>,
    use_ctr: u64,
    flights: HashMap<String, Flight>,
    refreshing: HashMap<String, i64>,
}

pub struct DnsProxy {
    t: Timers,
    slow: bool,
    chans: Mutex<HashMap<u32, Arc<Chan>>>,
    stopped: AtomicBool,
    pub cache_on: AtomicBool,
    sh: Mutex<Shared>,
}

fn u16_(d: &[u8], o: usize) -> usize {
    u16be(d, o)
}

/// id + question section: pairs a reply with its query.
fn key_of(d: &[u8]) -> Vec<u8> {
    let mut pos = 12;
    while pos < d.len() {
        let l = d[pos] as usize;
        if l == 0 {
            pos += 1;
            break;
        }
        if l >= 0xc0 {
            pos += 2;
            break;
        }
        pos += l + 1;
    }
    let mut end = d.len().min(pos + 4);
    if end < 12 {
        end = d.len().min(12);
    }
    let mut k = vec![d[0], d[1]];
    if end > 12 {
        k.extend_from_slice(&d[12..end]);
    }
    k
}

fn question_end(d: &[u8]) -> usize {
    let mut pos = 12;
    while pos < d.len() {
        let l = d[pos] as usize;
        if l == 0 {
            pos += 1;
            break;
        }
        if l >= 0xc0 {
            pos += 2;
            break;
        }
        pos += l + 1;
    }
    d.len().min(pos + 4)
}

fn qtype_of(q: &[u8]) -> Option<usize> {
    let mut pos = 12;
    while pos < q.len() {
        let l = q[pos] as usize;
        if l == 0 {
            pos += 1;
            break;
        }
        if l > 63 {
            return None;
        }
        pos += l + 1;
    }
    if pos + 2 <= q.len() {
        Some(u16_(q, pos))
    } else {
        None
    }
}

/// Short reply built from a query: same id and question, no answers, the given rcode (0 = NODATA, 2 = SERVFAIL).
fn short_reply(q: &[u8], rcode: u8) -> Vec<u8> {
    let qe = question_end(q).max(12.min(q.len()));
    let mut r = q[..qe].to_vec();
    r[2] = 0x80 | (q[2] & 0x01);
    r[3] = 0x80 | rcode;
    for x in r.iter_mut().take(12).skip(6) {
        *x = 0;
    }
    r
}

fn skip_name(d: &[u8], mut pos: usize) -> Option<usize> {
    while pos < d.len() {
        let l = d[pos] as usize;
        if l == 0 {
            return Some(pos + 1);
        }
        if l & 0xc0 == 0xc0 {
            return if pos + 2 <= d.len() { Some(pos + 2) } else { None };
        }
        if l > 63 {
            return None;
        }
        pos += l + 1;
    }
    None
}

/// End of the question if q is a plain single-question query we can cache.
fn question_key(q: &[u8]) -> Option<usize> {
    if q.len() < 17 || q[2] & 0x80 != 0 || (q[2] >> 3) & 0xf != 0 {
        return None;
    }
    if u16_(q, 4) != 1 || u16_(q, 6) != 0 || u16_(q, 8) != 0 {
        return None;
    }
    let mut pos = 12;
    loop {
        if pos >= q.len() {
            return None;
        }
        let l = q[pos] as usize;
        if l == 0 {
            pos += 1;
            break;
        }
        if l > 63 {
            return None;
        }
        pos += l + 1;
    }
    if pos + 4 > q.len() {
        return None;
    }
    let t = u16_(q, pos);
    if t == 251 || t == 252 || t == 255 {
        return None; // IXFR / AXFR / ANY
    }
    Some(pos + 4)
}

fn key_for(q: &[u8]) -> Option<String> {
    let end = question_key(q)?;
    let mut s: String = q[12..end].iter().map(|&c| c.to_ascii_lowercase() as char).collect();
    s.push(if u16_(q, 10) > 0 { 'e' } else { 'n' }); // EDNS or not
    Some(s)
}

fn probe_query() -> Vec<u8> {
    // "a.root-servers.net IN A"
    let mut b = vec![0, 0, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0];
    for l in ["a", "root-servers", "net"] {
        b.push(l.len() as u8);
        b.extend_from_slice(l.as_bytes());
    }
    b.extend_from_slice(&[0, 0, 1, 0, 1]);
    let id = rand_bytes(2);
    b[0] = id[0];
    b[1] = id[1];
    b
}

impl DnsProxy {
    pub fn new(slow: bool) -> DnsProxy {
        //                fast (ws / xhttp)   slow (dns / dns2 / vdns)
        let t = if slow {
            Timers { pending: 10000, hedge: 2500, retry: 4000, suspect: 6000, probe_fail: 5000 }
        } else {
            Timers { pending: 8000, hedge: 800, retry: 1200, suspect: 1200, probe_fail: 1000 }
        };
        DnsProxy {
            t,
            slow,
            chans: Mutex::new(HashMap::new()),
            stopped: AtomicBool::new(false),
            cache_on: AtomicBool::new(true),
            sh: Mutex::new(Shared::default()),
        }
    }

    pub fn set_cache(&self, on: bool) {
        self.cache_on.store(on, Ordering::Relaxed);
        if !on {
            lock(&self.sh).cache.clear();
        }
    }

    fn chan(&self, d_ip: u32) -> Arc<Chan> {
        lock(&self.chans).entry(d_ip).or_insert_with(|| Arc::new(Chan::new(d_ip))).clone()
    }

    pub fn warm(&self, st: &Arc<Stack>, d_ip: u32) {
        if !self.stopped.load(Ordering::Relaxed) {
            self.chan(d_ip).warm(st);
        }
    }

    pub fn query(&self, st: &Arc<Stack>, c_ip: u32, c_port: u16, d_ip: u32, q: Vec<u8>) {
        if self.stopped.load(Ordering::Relaxed) || q.len() < 12 {
            return;
        }
        if q[2] & 0x80 == 0 && (q[2] >> 3) & 0xf == 0 && u16_(&q, 4) == 1 {
            let qt = qtype_of(&q);
            // IPv6 is not carried: AAAA gets "no such record" at once. On the slow DNS tunnels HTTPS / SVCB lookups too
            // (only optional hints, and each one costs a round trip across the tunnel).
            if qt == Some(28) || (self.slow && matches!(qt, Some(65) | Some(64))) {
                st.send_udp(d_ip, 53, c_ip, c_port, &short_reply(&q, 0));
                return;
            }
        }
        let qk = if self.cache_on.load(Ordering::Relaxed) { key_for(&q) } else { None };
        let now = now_ms();
        if let Some(k) = &qk {
            // 0: miss, 1: fresh hit (answered), 2: stale hit (answered, refresh behind the scenes)
            let (hit, answer) = {
                let mut sh = lock(&self.sh);
                sh.use_ctr += 1;
                let ctr = sh.use_ctr;
                let mut out = (0u8, None);
                let mut gone = false;
                if let Some(e) = sh.cache.get_mut(k) {
                    if now < e.expire {
                        e.used = ctr;
                        out = (1, Some(from_cache(e, &q, now, false)));
                    } else if now < e.stale_until {
                        e.used = ctr;
                        out = (2, Some(from_cache(e, &q, now, true)));
                    } else {
                        gone = true;
                    }
                }
                if gone {
                    sh.cache.remove(k);
                }
                out
            };
            if let Some(r) = answer {
                st.send_udp(d_ip, 53, c_ip, c_port, &r);
            }
            if hit == 1 {
                return;
            }
            let refresh = hit == 2;
            if refresh {
                self.refresh(st, k, d_ip, &q, now);
                return;
            }
            let mut sh = lock(&self.sh);
            if let Some(old) = sh.flights.get_mut(k) {
                if now - old.at < self.t.pending {
                    // the same question is already asked upstream
                    old.extra.push(Waiter { ip: c_ip, port: c_port, d_ip, id0: q[0], id1: q[1], rd: q[2] & 1 });
                    return;
                }
            }
            sh.flights.insert(k.clone(), Flight { at: now, extra: Vec::new() });
        }
        self.chan(d_ip).submit(
            st,
            self,
            Pending {
                ip: c_ip,
                port: c_port,
                from: d_ip,
                at: now,
                sent_at: now,
                tries: 0,
                retried: false,
                hedged: false,
                probe: false,
                qk,
                q,
                done: Arc::new(Done::default()),
            },
        );
    }

    fn refresh(&self, st: &Arc<Stack>, qk: &str, d_ip: u32, q: &[u8], now: i64) {
        {
            let mut sh = lock(&self.sh);
            if let Some(t) = sh.refreshing.get(qk) {
                if now - *t < self.t.pending {
                    return;
                }
            }
            sh.refreshing.insert(qk.to_string(), now);
        }
        let mut c = q.to_vec();
        let id = rand_bytes(2);
        c[0] = id[0];
        c[1] = id[1];
        self.chan(d_ip).submit(
            st,
            self,
            Pending {
                ip: 0,
                port: 0,
                from: d_ip,
                at: now,
                sent_at: now,
                tries: 0,
                retried: false,
                hedged: false,
                probe: false,
                qk: Some(qk.to_string()),
                q: c,
                done: Arc::new(Done::default()),
            },
        );
    }

    /// A lookup that ran out of time is answered SERVFAIL right away (the app's resolver retries at once).
    fn fail_pending(&self, st: &Stack, p: &Pending) {
        if p.probe || p.ip == 0 || !p.done.claim() {
            return;
        }
        st.send_udp(p.from, 53, p.ip, p.port, &short_reply(&p.q, 2));
        let Some(k) = &p.qk else { return };
        let ws = {
            let mut sh = lock(&self.sh);
            sh.refreshing.remove(k);
            sh.flights.remove(k).map(|f| f.extra).unwrap_or_default()
        };
        for w in ws {
            let mut c = short_reply(&p.q, 2);
            c[0] = w.id0;
            c[1] = w.id1;
            c[2] = (c[2] & !1) | w.rd;
            st.send_udp(w.d_ip, 53, w.ip, w.port, &c);
        }
    }

    /// Every 250 ms: retries, hedging, dead-tunnel detection, keepalive.
    pub fn tick(&self, st: &Arc<Stack>, now: i64) {
        if self.stopped.load(Ordering::Relaxed) {
            return;
        }
        let all: Vec<Arc<Chan>> = lock(&self.chans).values().cloned().collect();
        for c in &all {
            for p in c.collect_hedge(self, now) {
                if let Some(alt) = all.iter().find(|o| !Arc::ptr_eq(o, c) && o.is_up()) {
                    if alt.submit_hedge(st, self, &p) {
                        c.mark_hedged(&p.q);
                    }
                }
            }
            c.tick(st, self, now);
        }
    }

    /// The phone changed network: every DNS tunnel is dead, rebuild them now.
    pub fn reset_all(&self, st: &Arc<Stack>) {
        if self.stopped.load(Ordering::Relaxed) {
            return;
        }
        {
            let mut sh = lock(&self.sh);
            sh.refreshing.clear();
            sh.flights.clear();
        }
        let all: Vec<Arc<Chan>> = lock(&self.chans).values().cloned().collect();
        for c in all {
            c.rebuild(st, self, false);
        }
    }

    pub fn shutdown(&self) {
        self.stopped.store(true, Ordering::Relaxed);
        let all: Vec<Arc<Chan>> = lock(&self.chans).drain().map(|(_, c)| c).collect();
        for c in all {
            c.close_now();
        }
    }

    fn store(&self, qk: &str, d: &[u8], now: i64) {
        if d.len() < 12 || d.len() > MAX_REPLY || d[2] & 0x80 == 0 || d[2] & 0x02 != 0 {
            return;
        }
        let rcode = d[3] & 0xf;
        if rcode != 0 && rcode != 3 {
            return; // never cache SERVFAIL / REFUSED
        }
        if u16_(d, 4) != 1 {
            return;
        }
        let (an, ns, ar) = (u16_(d, 6), u16_(d, 8), u16_(d, 10));
        let Some(mut pos) = skip_name(d, 12) else { return };
        pos += 4;
        let (mut pos_min, mut neg_min) = (i64::MAX, i64::MAX);
        for i in 0..an + ns + ar {
            let Some(p) = skip_name(d, pos) else { return };
            pos = p;
            if pos + 10 > d.len() {
                return;
            }
            let typ = u16_(d, pos);
            let mut ttl = u32be(d, pos + 4) as i64;
            if ttl > 0x7fffffff {
                ttl = 0;
            }
            pos += 10 + u16_(d, pos + 8);
            if pos > d.len() {
                return;
            }
            if typ == 41 {
                continue; // OPT pseudo record
            }
            if i < an {
                pos_min = pos_min.min(ttl);
            } else if i < an + ns {
                neg_min = neg_min.min(ttl);
            }
        }
        let positive = rcode == 0 && an > 0;
        let ttl = if positive {
            MIN_TTL.max(MAX_TTL.min(if pos_min == i64::MAX { MIN_TTL } else { pos_min }))
        } else {
            NEG_MIN.max(NEG_MAX.min(if neg_min == i64::MAX { NEG_MAX } else { neg_min }))
        };
        let exp = now + ttl * 1000;
        let base = if positive { pos_min } else { neg_min };
        let ext = if base == i64::MAX { 0 } else { (ttl - base).max(0) };
        let mut sh = lock(&self.sh);
        sh.use_ctr += 1;
        let used = sh.use_ctr;
        sh.cache.insert(
            qk.to_string(),
            Entry { resp: d.to_vec(), at: now, expire: exp, stale_until: if positive { exp + STALE_MS } else { exp }, ext_s: ext, used },
        );
        if sh.cache.len() > MAX_ENTRIES {
            // least recently used out (in batches, so this stays cheap)
            let mut v: Vec<(u64, String)> = sh.cache.iter().map(|(k, e)| (e.used, k.clone())).collect();
            v.sort_unstable();
            for (_, k) in v.into_iter().take(MAX_ENTRIES / 10) {
                sh.cache.remove(&k);
            }
        }
    }
}

/// A cached answer for query q: new id, RD, the question's own letter case, TTLs counted down.
fn from_cache(e: &Entry, q: &[u8], now: i64, stale: bool) -> Vec<u8> {
    let mut r = e.resp.clone();
    r[0] = q[0];
    r[1] = q[1];
    r[2] = (r[2] & !1) | (q[2] & 1);
    if let Some(qe) = question_key(q) {
        if qe <= r.len() {
            r[12..qe].copy_from_slice(&q[12..qe]);
        }
    }
    let elapsed = ((now - e.at) / 1000).max(0);
    let (an, ns, ar) = (u16_(&r, 6), u16_(&r, 8), u16_(&r, 10));
    let Some(mut pos) = skip_name(&r, 12) else { return r };
    pos += 4;
    for _ in 0..an + ns + ar {
        let Some(p) = skip_name(&r, pos) else { break };
        pos = p;
        if pos + 10 > r.len() {
            break;
        }
        if u16_(&r, pos) != 41 {
            let ttl = u32be(&r, pos + 4) as i64;
            let left = if stale { 5 } else { (ttl + e.ext_s - elapsed).max(1).min(((e.expire - now) / 1000).max(1)) };
            put32(&mut r, pos + 4, left as u32);
        }
        pos += 10 + u16_(&r, pos + 8);
    }
    r
}

// ------------------------------------------------------------------ one UDP association per resolver

#[derive(Default)]
struct CSt {
    tunnel: Option<Arc<dyn UdpTun>>,
    opening: bool,
    last_rx: i64,
    last_tx: i64,
    probe_fails: u32,
    queued: Vec<Vec<u8>>,
    pending: HashMap<Vec<u8>, Pending>,
}

struct Chan {
    d_ip: u32,
    m: Mutex<CSt>,
}

impl Chan {
    fn new(d_ip: u32) -> Chan {
        let n = now_ms();
        Chan { d_ip, m: Mutex::new(CSt { last_rx: n, last_tx: n, ..Default::default() }) }
    }

    fn is_up(&self) -> bool {
        lock(&self.m).tunnel.is_some()
    }

    fn start_open(self: &Arc<Self>, st: &Arc<Stack>) {
        let (me, st) = (self.clone(), st.clone());
        spawn("ajk-dns-open", move || me.open_and_read(st));
    }

    fn warm(self: &Arc<Self>, st: &Arc<Stack>) {
        {
            let mut c = lock(&self.m);
            if c.tunnel.is_some() || c.opening {
                return;
            }
            c.opening = true;
        }
        self.start_open(st);
    }

    /// Drops expired lookups (answered SERVFAIL). Returns them to be failed outside the lock.
    fn prune(&self, c: &mut CSt, o: &DnsProxy, now: i64) -> Vec<Pending> {
        let old: Vec<Vec<u8>> = c.pending.iter().filter(|(_, p)| now - p.at > o.t.pending).map(|(k, _)| k.clone()).collect();
        old.into_iter().filter_map(|k| c.pending.remove(&k)).collect()
    }

    fn submit(self: &Arc<Self>, st: &Arc<Stack>, o: &DnsProxy, mut p: Pending) {
        let now = now_ms();
        let q = p.q.clone();
        let (gone, t, start) = {
            let mut c = lock(&self.m);
            let gone = self.prune(&mut c, o, now);
            p.sent_at = now;
            p.tries += 1;
            c.pending.insert(key_of(&p.q), p);
            match c.tunnel.clone() {
                None => {
                    c.queued.push(q.clone());
                    let start = !c.opening;
                    if start {
                        c.opening = true;
                    }
                    (gone, None, start)
                }
                Some(t) => {
                    c.last_tx = now;
                    (gone, Some(t), false)
                }
            }
        };
        for g in gone {
            o.fail_pending(st, &g);
        }
        if start {
            self.start_open(st);
        }
        if let Some(t) = t {
            if t.send(&q).is_err() {
                self.dropped(st, o, &t);
            }
        }
    }

    /// The same question already asked on another resolver's tunnel: ask here too, first answer wins.
    fn submit_hedge(self: &Arc<Self>, st: &Arc<Stack>, o: &DnsProxy, x: &Pending) -> bool {
        if lock(&self.m).pending.contains_key(&key_of(&x.q)) {
            return false;
        }
        self.submit(
            st,
            o,
            Pending {
                ip: x.ip,
                port: x.port,
                from: x.from,
                at: x.at,
                sent_at: x.at,
                tries: 0,
                retried: false,
                hedged: true,
                probe: false,
                qk: x.qk.clone(),
                q: x.q.clone(),
                done: x.done.clone(),
            },
        );
        true
    }

    fn mark_hedged(&self, q: &[u8]) {
        if let Some(p) = lock(&self.m).pending.get_mut(&key_of(q)) {
            p.hedged = true;
        }
    }

    /// Lookups older than the hedge time that have a client waiting and were not asked elsewhere yet.
    fn collect_hedge(&self, o: &DnsProxy, now: i64) -> Vec<Pending> {
        let c = lock(&self.m);
        c.pending
            .values()
            .filter(|p| !p.probe && p.ip != 0 && !p.hedged && !p.done.is_done() && now - p.sent_at >= o.t.hedge)
            .map(|p| Pending {
                ip: p.ip,
                port: p.port,
                from: p.from,
                at: p.at,
                sent_at: p.sent_at,
                tries: 0,
                retried: false,
                hedged: false,
                probe: false,
                qk: p.qk.clone(),
                q: p.q.clone(),
                done: p.done.clone(),
            })
            .collect()
    }

    fn tick(self: &Arc<Self>, st: &Arc<Stack>, o: &DnsProxy, now: i64) {
        let mut resend: Vec<Vec<u8>> = Vec::new();
        let mut need_probe = false;
        let mut dead = false;
        let mut reopen = false;
        let gone;
        let tunnel;
        {
            let mut c = lock(&self.m);
            gone = self.prune(&mut c, o, now);
            tunnel = c.tunnel.clone();
            if tunnel.is_none() {
                if !c.opening && !c.pending.is_empty() {
                    // opening failed earlier, lookups still wanted
                    let qs: Vec<Vec<u8>> = c.pending.values().map(|p| p.q.clone()).collect();
                    for p in c.pending.values_mut() {
                        p.sent_at = now;
                    }
                    c.queued = qs;
                    c.opening = true;
                    reopen = true;
                }
            } else {
                let mut probe_key = None;
                let mut suspect = false;
                let last_rx = c.last_rx;
                for (k, p) in c.pending.iter_mut() {
                    if p.probe {
                        probe_key = Some((k.clone(), p.sent_at));
                        continue;
                    }
                    if last_rx < p.sent_at && now - p.sent_at >= o.t.suspect {
                        suspect = true;
                    }
                    if !p.retried && !p.done.is_done() && now - p.sent_at >= o.t.retry {
                        p.retried = true;
                        p.sent_at = now;
                        p.tries += 1;
                        resend.push(p.q.clone());
                    }
                }
                if let Some((k, sent)) = probe_key {
                    if last_rx < sent && now - sent >= o.t.probe_fail {
                        // dead only when real lookups are stuck too, or two keepalives in a row got nothing
                        c.pending.remove(&k);
                        c.probe_fails += 1;
                        if suspect || c.probe_fails >= 2 {
                            dead = true;
                        }
                    }
                } else if suspect || (c.pending.is_empty() && now - c.last_rx.max(c.last_tx) >= KEEPALIVE_MS) {
                    need_probe = true;
                }
                if !resend.is_empty() {
                    c.last_tx = now;
                }
            }
        }
        for g in gone {
            o.fail_pending(st, &g);
        }
        if reopen {
            self.start_open(st);
            return;
        }
        if dead {
            self.rebuild(st, o, true);
            return;
        }
        if need_probe {
            self.submit(
                st,
                o,
                Pending {
                    ip: 0,
                    port: 0,
                    from: self.d_ip,
                    at: now,
                    sent_at: now,
                    tries: 0,
                    retried: false,
                    hedged: false,
                    probe: true,
                    qk: None,
                    q: probe_query(),
                    done: Arc::new(Done::default()),
                },
            );
        }
        if let Some(t) = tunnel {
            for q in resend {
                if t.send(&q).is_err() {
                    self.dropped(st, o, &t);
                    break;
                }
            }
        }
    }

    /// Throws the current tunnel away and opens a new one; lookups still wanted are sent again on it.
    fn rebuild(self: &Arc<Self>, st: &Arc<Stack>, o: &DnsProxy, keep: bool) {
        if o.stopped.load(Ordering::Relaxed) {
            return;
        }
        let now = now_ms();
        let (old, failed, start) = {
            let mut c = lock(&self.m);
            let old = c.tunnel.take();
            c.queued.clear();
            let keys: Vec<Vec<u8>> = c.pending.keys().cloned().collect();
            let mut failed = Vec::new();
            for k in keys {
                let drop_it = {
                    let p = &c.pending[&k];
                    !keep || p.probe || p.tries >= MAX_TRIES || now - p.at > o.t.pending
                };
                if drop_it {
                    failed.push(c.pending.remove(&k).unwrap());
                } else {
                    let p = c.pending.get_mut(&k).unwrap();
                    p.sent_at = now;
                    p.retried = false;
                    let q = p.q.clone();
                    c.queued.push(q);
                }
            }
            c.last_rx = now;
            c.last_tx = now;
            c.probe_fails = 0;
            let start = !c.opening && (!c.queued.is_empty() || !keep);
            if start {
                c.opening = true;
            }
            (old, failed, start)
        };
        for p in &failed {
            o.fail_pending(st, p);
            if let (Some(k), true) = (&p.qk, p.ip != 0) {
                let mut sh = lock(&o.sh);
                sh.flights.remove(k);
                sh.refreshing.remove(k);
            }
        }
        if let Some(t) = old {
            t.close();
        }
        if start {
            self.start_open(st);
        }
    }

    /// Writing to / reading from the current tunnel failed.
    fn dropped(self: &Arc<Self>, st: &Arc<Stack>, o: &DnsProxy, t: &Arc<dyn UdpTun>) {
        let cur = lock(&self.m).tunnel.as_ref().map_or(false, |x| Arc::ptr_eq(x, t));
        if cur {
            self.rebuild(st, o, true);
        } else {
            t.close();
        }
    }

    fn open_and_read(self: Arc<Self>, st: Arc<Stack>) {
        let o = &st.dns;
        let t = match st.up.open_udp(&ip_string(self.d_ip), 53) {
            Ok(t) => t,
            Err(_) => {
                let mut c = lock(&self.m);
                c.opening = false;
                c.queued.clear();
                return; // tick() tries again while lookups are still wanted
            }
        };
        let q = {
            let mut c = lock(&self.m);
            if o.stopped.load(Ordering::Relaxed) {
                c.opening = false;
                drop(c);
                t.close();
                return;
            }
            c.tunnel = Some(t.clone());
            c.opening = false;
            let n = now_ms();
            c.last_rx = n;
            c.last_tx = n;
            std::mem::take(&mut c.queued)
        };
        let mut ok = true;
        for d in q {
            if t.send(&d).is_err() {
                ok = false;
                break;
            }
        }
        if ok {
            while let Ok(Some(d)) = t.recv() {
                self.deliver(&st, d);
            }
        }
        let cur = lock(&self.m).tunnel.as_ref().map_or(false, |x| Arc::ptr_eq(x, &t));
        if cur && !o.stopped.load(Ordering::Relaxed) {
            self.rebuild(&st, o, true);
        } else {
            t.close();
        }
    }

    fn deliver(&self, st: &Arc<Stack>, mut d: Vec<u8>) {
        if d.len() < 12 {
            return;
        }
        let o = &st.dns;
        let p = {
            let mut c = lock(&self.m);
            c.last_rx = now_ms();
            c.probe_fails = 0;
            c.pending.remove(&key_of(&d))
        };
        let Some(p) = p else { return };
        if !p.done.claim() {
            return; // the other resolver answered first
        }
        let now = now_ms();
        let mut cut = false;
        if d.len() > MAX_REPLY {
            let qe = question_end(&d);
            let mut tr = d[..qe].to_vec();
            tr[2] |= 0x02; // TC
            for x in tr.iter_mut().take(12).skip(6) {
                *x = 0;
            }
            d = tr;
            cut = true;
        }
        if let Some(k) = &p.qk {
            if !cut && o.cache_on.load(Ordering::Relaxed) {
                o.store(k, &d, now);
            }
            let ws = {
                let mut sh = lock(&o.sh);
                sh.refreshing.remove(k);
                sh.flights.remove(k).map(|f| f.extra).unwrap_or_default()
            };
            for w in ws {
                let mut c = d.clone();
                c[0] = w.id0;
                c[1] = w.id1;
                c[2] = (c[2] & !1) | w.rd;
                st.add_down(c.len());
                st.send_udp(w.d_ip, 53, w.ip, w.port, &c);
            }
        }
        if p.ip == 0 {
            return; // background refresh / probe: nobody is waiting
        }
        st.add_down(d.len());
        st.send_udp(p.from, 53, p.ip, p.port, &d);
    }

    fn close_now(&self) {
        let t = lock(&self.m).tunnel.take();
        if let Some(t) = t {
            t.close();
        }
    }
}
