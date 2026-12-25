//! A real TUN interface of this machine (root needed): its kernel plays the phone's apps.
#![allow(dead_code)]
use ajaktun::engine::{Engine, UDP_HEAD};
use ajaktun::tcp::Read as R;
use std::ffi::{c_int, c_ulong};
use std::fs::File;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::thread;

extern "C" {
    fn ioctl(fd: c_int, req: c_ulong, ...) -> c_int;
    fn socket(d: c_int, t: c_int, p: c_int) -> c_int;
    fn setsockopt(fd: c_int, l: c_int, o: c_int, v: *const c_int, n: u32) -> c_int;
    fn socketpair(d: c_int, t: c_int, p: c_int, sv: *mut c_int) -> c_int;
}

/// Interface with 10.<net>.0.1/24 (all other addresses of it lead into the engine). None = not allowed here.
pub fn tun(name: &str, net: u8, mtu: i32) -> Option<File> {
    let t = open_tun(name, net, mtu);
    // on GitHub: tests that quietly did nothing must not look like tests that passed
    assert!(t.is_some() || std::env::var_os("AJK_NEED_TUN").is_none(), "no TUN interface");
    t
}

fn open_tun(name: &str, net: u8, mtu: i32) -> Option<File> {
    let f = File::options().read(true).write(true).open("/dev/net/tun").ok()?;
    let mut r = [0u8; 40];
    r[..name.len()].copy_from_slice(name.as_bytes());
    let mut q = r;
    q[16..18].copy_from_slice(&0x1001u16.to_ne_bytes()); // IFF_TUN | IFF_NO_PI
    unsafe {
        if ioctl(f.as_raw_fd(), 0x400454ca, q.as_ptr()) < 0 {
            return None;
        }
        let s = OwnedFd::from_raw_fd(socket(2, 2, 0));
        let set = |code: c_ulong, val: &[u8]| {
            let mut q = r;
            q[16..16 + val.len()].copy_from_slice(val);
            assert!(ioctl(s.as_raw_fd(), code, q.as_ptr()) >= 0, "ioctl {code:x}: {}", std::io::Error::last_os_error());
        };
        set(0x8916, &[2, 0, 0, 0, 10, net, 0, 1]); // address
        set(0x891c, &[2, 0, 0, 0, 255, 255, 255, 0]); // netmask
        set(0x8922, &mtu.to_ne_bytes()); // MTU
        set(0x8914, &0x41u16.to_ne_bytes()); // up, running
    }
    Some(f)
}

/// Asks after 1 s of silence, gives up after 2 questions.
pub fn keepalive(s: &impl AsRawFd) {
    for (l, o, v) in [(1, 9, 1), (6, 4, 1), (6, 5, 1), (6, 6, 2)] {
        assert!(unsafe { setsockopt(s.as_raw_fd(), l, o, &v, 4) } == 0);
    }
}

pub fn pair() -> (File, File) {
    let mut v = [0; 2];
    unsafe {
        assert!(socketpair(1, 5, 0, v.as_mut_ptr()) == 0); // AF_UNIX, SOCK_SEQPACKET: one read = one packet
        (File::from_raw_fd(v[0]), File::from_raw_fd(v[1]))
    }
}

pub fn pattern(at: u64) -> u8 {
    (at ^ (at >> 8) ^ (at >> 16)) as u8
}

/// The app side of the engine, as TunPlane.java is it. Port 7 = echo, 9 = takes everything and answers with the count, 19 = sends
/// `want` bytes (first 8 bytes of the request) of the pattern, 80 = refused by the server. UDP: echo.
pub fn serve(e: &Arc<Engine>) -> Arc<AtomicU64> {
    let bad = Arc::new(AtomicU64::new(0));
    let (a, b) = (e.clone(), bad.clone());
    thread::spawn(move || loop {
        let id = a.accept();
        if id < 0 {
            return;
        }
        let (e, bad) = (a.clone(), b.clone());
        thread::spawn(move || {
            let f = e.flow(id).unwrap();
            let mut buf = vec![0u8; 16384];
            let rd = |buf: &mut Vec<u8>| f.read(&e, 16384, |at, d| buf[at..at + d.len()].copy_from_slice(d));
            match f.key.dport {
                7 => loop {
                    match rd(&mut buf) {
                        R::Data(n) => {
                            if !f.write(&e, n, |at, d| d.copy_from_slice(&buf[at..at + d.len()])) {
                                break;
                            }
                        }
                        _ => break,
                    }
                },
                9 => {
                    let mut n = 0u64;
                    while let R::Data(k) = rd(&mut buf) {
                        for x in &buf[..k] {
                            if *x != pattern(n) {
                                bad.fetch_add(1, Ordering::Relaxed);
                            }
                            n += 1;
                        }
                    }
                    f.write(&e, 8, |at, d| d.copy_from_slice(&n.to_be_bytes()[at..at + d.len()]));
                }
                19 => {
                    if let R::Data(8) = rd(&mut buf) {
                        let want = u64::from_be_bytes(buf[..8].try_into().unwrap());
                        let mut n = 0;
                        while n < want {
                            let k = (want - n).min(16300) as usize;
                            if !f.write(&e, k, |at, d| d.iter_mut().enumerate().for_each(|(i, x)| *x = pattern(n + (at + i) as u64))) {
                                break;
                            }
                            n += k as u64;
                        }
                    }
                }
                _ => {
                    f.close(&e, true);
                }
            }
            f.fin(&e);
            f.close(&e, false);
            e.forget(id);
        });
    });
    let u = e.clone();
    thread::spawn(move || loop {
        let mut v = Vec::new();
        if u.udp_read(128 * 1024, |d| v.extend_from_slice(d)) == 0 {
            return;
        }
        let mut b = &v[..];
        while !b.is_empty() {
            let n = u16::from_be_bytes([b[0], b[1]]) as usize;
            let w = |i: usize| u32::from_be_bytes(b[i..i + 4].try_into().unwrap());
            let p = |i: usize| u16::from_be_bytes([b[i], b[i + 1]]);
            u.udp_write(w(6), p(12), w(2), p(10), n, |d| d.copy_from_slice(&b[UDP_HEAD..UDP_HEAD + n]));
            b = &b[UDP_HEAD + n..];
        }
    });
    bad
}
