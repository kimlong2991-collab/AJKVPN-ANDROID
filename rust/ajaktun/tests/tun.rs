//! The engine against the TCP/IP stack of a real Linux kernel, over a TUN interface. Without root / /dev/net/tun they are skipped.
mod common;
use ajaktun::engine::{Big, Engine};
use common::*;
use std::io::{ErrorKind, Read, Write};
use std::net::{Shutdown, TcpStream, UdpSocket};
use std::os::fd::AsRawFd;
use std::sync::atomic::Ordering;
use std::sync::Arc;
use std::thread;
use std::time::{Duration, Instant};

fn own(net: u8) -> u32 {
    u32::from_be_bytes([10, net, 0, 1])
}

fn up(name: &str, net: u8) -> Option<(Arc<Engine>, std::fs::File)> {
    let Some(t) = tun(name, net, 1420) else {
        eprintln!("skipped: no TUN interface allowed here");
        return None;
    };
    let e = Engine::start(t.as_raw_fd(), 1420, false, own(net)).unwrap();
    Some((e, t))
}

fn download(ip: &str, n: u64) -> f64 {
    let mut s = TcpStream::connect((ip, 19)).unwrap();
    s.set_read_timeout(Some(Duration::from_secs(20))).unwrap();
    let t = Instant::now();
    s.write_all(&n.to_be_bytes()).unwrap();
    let (mut b, mut at) = (vec![0u8; 65536], 0u64);
    loop {
        let k = s.read(&mut b).unwrap();
        if k == 0 {
            break;
        }
        for x in &b[..k] {
            assert_eq!(*x, pattern(at));
            at += 1;
        }
    }
    assert_eq!(at, n);
    t.elapsed().as_secs_f64()
}

fn upload(ip: &str, n: u64) -> f64 {
    let mut s = TcpStream::connect((ip, 9)).unwrap();
    s.set_read_timeout(Some(Duration::from_secs(20))).unwrap();
    let t = Instant::now();
    let mut at = 0u64;
    while at < n {
        let b: Vec<u8> = (at..(at + 60000).min(n)).map(pattern).collect();
        s.write_all(&b).unwrap();
        at += b.len() as u64;
    }
    s.shutdown(Shutdown::Write).unwrap();
    let mut r = [0u8; 8];
    s.read_exact(&mut r).unwrap();
    assert_eq!(u64::from_be_bytes(r), n);
    assert_eq!(s.read(&mut r).unwrap(), 0);
    t.elapsed().as_secs_f64()
}

fn calm(e: &Engine) {
    let t = Instant::now();
    while e.active() > 0 && t.elapsed() < Duration::from_secs(5) {
        thread::sleep(Duration::from_millis(20));
    }
    assert_eq!(e.active(), 0, "connections stay");
}

#[test]
fn tcp_and_udp() {
    let Some((e, _t)) = up("ajt1", 71) else { return };
    let bad = serve(&e);
    // echo in both directions at once
    let mut s = TcpStream::connect("10.71.0.9:7").unwrap();
    s.set_nodelay(true).unwrap();
    let mut r = s.try_clone().unwrap();
    let h = thread::spawn(move || {
        let mut v = Vec::new();
        r.read_to_end(&mut v).unwrap();
        v
    });
    let d: Vec<u8> = (0..3_000_000u64).map(pattern).collect();
    for c in d.chunks(7777) {
        s.write_all(c).unwrap();
    }
    s.shutdown(Shutdown::Write).unwrap();
    assert!(h.join().unwrap() == d);
    download("10.71.0.9", 1_000_000);
    assert!(e.big(own(71)) == Big::Yes && e.big(own(72)) == Big::No);
    println!("download {:.0} MB/s", 200.0 / download("10.71.0.9", 200_000_000));
    println!("upload   {:.0} MB/s", 200.0 / upload("10.71.0.9", 200_000_000));
    assert_eq!(bad.load(Ordering::Relaxed), 0);
    // refused by the server: a reset, at once
    let mut s = TcpStream::connect("10.71.0.9:80").unwrap();
    s.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
    assert_eq!(s.read(&mut [0; 9]).unwrap_err().kind(), ErrorKind::ConnectionReset);
    // UDP: small, a full packet, larger than the MTU (comes and goes in pieces), empty
    let u = UdpSocket::bind("0.0.0.0:0").unwrap();
    u.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
    let mut b = vec![0u8; 65536];
    for n in [1usize, 100, 1392, 1393, 5000, 60000, 0] {
        u.send_to(&d[..n], "10.71.0.7:5000").unwrap();
        let (k, from) = u.recv_from(&mut b).unwrap();
        assert_eq!((k, from.to_string().as_str()), (n, "10.71.0.7:5000"));
        assert!(b[..k] == d[..n]);
    }
    // QUIC is refused at once
    let q = UdpSocket::bind("0.0.0.0:0").unwrap();
    q.connect("10.71.0.7:443").unwrap();
    q.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
    q.send(b"quic").unwrap();
    assert_eq!(q.recv(&mut b).unwrap_err().kind(), ErrorKind::ConnectionRefused);
    calm(&e);
    e.stop();
}

#[test]
fn many_short_connections() {
    let Some((e, _t)) = up("ajt2", 72) else { return };
    serve(&e);
    let h: Vec<_> = (0..16)
        .map(|_| {
            thread::spawn(|| {
                for _ in 0..150 {
                    download("10.72.0.9", 20_000);
                }
            })
        })
        .collect();
    let t = Instant::now();
    h.into_iter().for_each(|x| x.join().unwrap());
    println!("2400 connections in {:?}", t.elapsed());
    calm(&e);
    e.stop();
}

/// The app stops reading for a while (a paused video), another one goes on; then everything arrives.
#[test]
fn slow_reader() {
    let Some((e, _t)) = up("ajt3", 73) else { return };
    serve(&e);
    let mut s = TcpStream::connect("10.73.0.9:19").unwrap();
    s.set_read_timeout(Some(Duration::from_secs(10))).unwrap();
    s.write_all(&40_000_000u64.to_be_bytes()).unwrap();
    thread::sleep(Duration::from_secs(4));
    download("10.73.0.8", 5_000_000);
    let mut v = Vec::new();
    let t = Instant::now();
    s.read_to_end(&mut v).unwrap();
    assert_eq!(v.len(), 40_000_000);
    assert!(v.iter().enumerate().all(|(i, x)| *x == pattern(i as u64)));
    assert!(t.elapsed() < Duration::from_secs(3), "{:?}", t.elapsed());
    drop(s);
    calm(&e);
    e.stop();
}

/// 3 % of the packets are lost in each direction and some change places: nothing may be missing or wrong.
#[test]
fn lost_packets() {
    let Some(t) = tun("ajt4", 74, 1420) else { return };
    let (a, b) = pair();
    let e = Engine::start(a.as_raw_fd(), 1420, false, own(74)).unwrap();
    let bad = serve(&e);
    for (mut from, mut to, mut x) in [(t.try_clone().unwrap(), b.try_clone().unwrap(), 1u32), (b, t, 99)] {
        thread::spawn(move || {
            let (mut p, mut held) = (vec![0u8; 65536], None::<Vec<u8>>);
            while let Ok(n) = from.read(&mut p) {
                if n == 0 {
                    return;
                }
                x = x.wrapping_mul(1664525).wrapping_add(1013904223);
                let r = (x >> 16) % 1000;
                if r < 30 {
                    continue;
                }
                if r < 40 && held.is_none() {
                    held = Some(p[..n].to_vec());
                    continue;
                }
                let _ = to.write(&p[..n]);
                if let Some(h) = held.take() {
                    let _ = to.write(&h);
                }
            }
        });
    }
    println!("lossy download {:.1} MB/s", 10.0 / download("10.74.0.9", 10_000_000));
    println!("lossy upload   {:.1} MB/s", 10.0 / upload("10.74.0.9", 10_000_000));
    assert_eq!(bad.load(Ordering::Relaxed), 0);
    e.stop();
}

/// Ping of a game while two downloads and an upload run at full speed.
#[test]
fn ping_under_load() {
    let Some((e, _t)) = up("ajt5", 75) else { return };
    serve(&e);
    let ping = || {
        let u = UdpSocket::bind("0.0.0.0:0").unwrap();
        u.connect("10.75.0.7:5000").unwrap();
        u.set_read_timeout(Some(Duration::from_secs(1))).unwrap();
        let mut v: Vec<f64> = Vec::new();
        for _ in 0..300 {
            let t = Instant::now();
            u.send(&[7; 60]).unwrap();
            u.recv(&mut [0; 99]).unwrap();
            v.push(t.elapsed().as_secs_f64() * 1000.0);
            thread::sleep(Duration::from_millis(5));
        }
        v.sort_by(f64::total_cmp);
        println!("UDP ping: median {:.3} ms, 99 % {:.3} ms, worst {:.3} ms", v[150], v[297], v[299]);
        v[297]
    };
    ping();
    let h: Vec<_> = (0..3).map(|i| thread::spawn(move || if i < 2 { download("10.75.0.9", 400_000_000) } else { upload("10.75.0.9", 100_000_000) })).collect();
    let p = ping();
    h.into_iter().for_each(|x| { x.join().unwrap(); });
    assert!(p < 100.0);
    e.stop();
}

/// stop() ends every waiting thread, resets the apps' connections and lets go of the interface.
#[test]
fn stop_ends_everything() {
    let Some((e, t)) = up("ajt6", 76) else { return };
    serve(&e);
    let c: Vec<_> = (0..50).map(|_| TcpStream::connect("10.76.0.9:7").unwrap()).collect();
    thread::sleep(Duration::from_millis(200));
    assert_eq!(e.active(), 50);
    let s = Instant::now();
    e.stop();
    assert!(s.elapsed() < Duration::from_millis(500));
    for mut x in c {
        x.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
        assert_eq!(x.read(&mut [0; 9]).unwrap_err().kind(), ErrorKind::ConnectionReset);
    }
    thread::sleep(Duration::from_millis(200));
    assert_eq!(Arc::strong_count(&e), 1, "threads still run");
    drop(t);
    assert!(UdpSocket::bind("10.76.0.1:0").is_err(), "the interface is still there");
}

/// A phone that drops big packets: found out with the first one, downloads go on in normal packets.
#[test]
fn phone_drops_big_packets() {
    let Some(t) = tun("ajt7", 77, 1420) else { return };
    let (a, b) = pair();
    let e = Engine::start(a.as_raw_fd(), 1420, false, own(77)).unwrap();
    serve(&e);
    let big = Arc::new(std::sync::atomic::AtomicU32::new(0));
    let n = big.clone();
    for (mut from, mut to, max) in [(t.try_clone().unwrap(), b.try_clone().unwrap(), 65535), (b, t, 1420)] {
        let n = n.clone();
        thread::spawn(move || {
            let mut p = vec![0u8; 65536];
            while let Ok(k) = from.read(&mut p) {
                if k == 0 {
                    return;
                }
                if k > max {
                    n.fetch_add(1, Ordering::Relaxed);
                } else {
                    let _ = to.write(&p[..k]);
                }
            }
        });
    }
    let s = download("10.77.0.9", 1_000_000);
    println!("first download on such a phone: {:.0} ms", s * 1000.0);
    assert!(s < 0.5 && e.big(own(77)) == Big::No);
    download("10.77.0.9", 20_000_000);
    assert_eq!(big.load(Ordering::Relaxed), 1);
    e.stop();
}

/// An idle connection with keepalive (push messages, games) stays open.
#[test]
fn keepalive_is_answered() {
    let Some((e, _t)) = up("ajt8", 78) else { return };
    serve(&e);
    let mut c = TcpStream::connect("10.78.0.9:7").unwrap();
    common::keepalive(&c);
    thread::sleep(Duration::from_secs(5));
    c.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
    c.write_all(b"still here").unwrap();
    let mut b = [0; 10];
    c.read_exact(&mut b).unwrap();
    assert_eq!(&b, b"still here");
    e.stop();
}
