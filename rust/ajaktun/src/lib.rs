//! AjakTun: the TUN engine of AJKVPN for Android (libajaktun.so), standard library only.
//!
//! Raw IP packets of the VPN interface come in, TCP is ended here ([`tcp`]), UDP goes on as whole datagrams. Java threads
//! (com.ajkvpn.kh.core.TunPlane) wait inside `nativeAccept`, `nativeRead`, `nativeUdpRead`; whatever they write is turned into packets
//! and put on the interface by the same thread. It took the place of hev-socks5-tunnel, where every connection and every UDP
//! socket needed SOCKS5 connections over the phone's loopback.

pub mod engine;
pub mod pkt;
pub mod ring;
pub mod sys;
pub mod tcp;

use engine::Engine;
use std::collections::HashMap;
use std::ffi::c_void;
use std::sync::{Arc, OnceLock, RwLock};
use tcp::Read;

type JEnv = *mut *const *const c_void;
type JObj = *mut c_void;

// indices into the JNIEnv function table (jni.h)
const GET_BYTE_ARRAY_REGION: usize = 200;
const SET_BYTE_ARRAY_REGION: usize = 208;

unsafe fn get(env: JEnv, a: JObj, at: usize, d: &mut [u8]) {
    let f: extern "system" fn(JEnv, JObj, i32, i32, *mut u8) = std::mem::transmute(*(*env).add(GET_BYTE_ARRAY_REGION));
    f(env, a, at as i32, d.len() as i32, d.as_mut_ptr());
}

unsafe fn set(env: JEnv, a: JObj, at: usize, d: &[u8]) {
    let f: extern "system" fn(JEnv, JObj, i32, i32, *const u8) = std::mem::transmute(*(*env).add(SET_BYTE_ARRAY_REGION));
    f(env, a, at as i32, d.len() as i32, d.as_ptr());
}

struct Running {
    last: i32,
    all: HashMap<i32, Arc<Engine>>,
}

fn table() -> &'static RwLock<Running> {
    static T: OnceLock<RwLock<Running>> = OnceLock::new();
    T.get_or_init(|| RwLock::new(Running { last: 0, all: HashMap::new() }))
}

fn engine(h: i32) -> Option<Arc<Engine>> {
    table().read().unwrap_or_else(|p| p.into_inner()).all.get(&h).cloned()
}

/// A panic must not cross into the JVM.
fn guard<T>(def: T, f: impl FnOnce() -> T) -> T {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(f)).unwrap_or(def)
}

/// > 0: the engine's number, else -errno (or -1).
#[no_mangle]
pub extern "system" fn Java_com_ajkvpn_kh_core_AjakTun_nativeStart(_e: JEnv, _c: JObj, fd: i32, mtu: i32, quic: u8, own: i32) -> i32 {
    guard(-1, || match Engine::start(fd, mtu.max(0) as usize, quic != 0, own as u32) {
        Ok(e) => {
            let mut t = table().write().unwrap_or_else(|p| p.into_inner());
            t.last += 1;
            let h = t.last;
            t.all.insert(h, e);
            h
        }
        Err(x) => -x.raw_os_error().unwrap_or(1).max(1),
    })
}

#[no_mangle]
pub extern "system" fn Java_com_ajkvpn_kh_core_AjakTun_nativeStop(_e: JEnv, _c: JObj, h: i32) {
    guard((), || {
        let e = table().write().unwrap_or_else(|p| p.into_inner()).all.remove(&h);
        if let Some(e) = e {
            e.stop();
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_com_ajkvpn_kh_core_AjakTun_nativeResetAll(_e: JEnv, _c: JObj, h: i32) {
    guard((), || {
        if let Some(e) = engine(h) {
            e.reset_all();
        }
    })
}

/// The next connection of an app; -1 = stopped.
#[no_mangle]
pub extern "system" fn Java_com_ajkvpn_kh_core_AjakTun_nativeAccept(_e: JEnv, _c: JObj, h: i32) -> i32 {
    guard(-1, || engine(h).map_or(-1, |e| e.accept()))
}

/// Where the app wants to go: address << 16 | port; -1 = already gone.
#[no_mangle]
pub extern "system" fn Java_com_ajkvpn_kh_core_AjakTun_nativeTarget(_e: JEnv, _c: JObj, h: i32, id: i32) -> i64 {
    guard(-1, || {
        engine(h).and_then(|e| e.flow(id)).filter(|f| !f.dead()).map_or(-1, |f| (f.key.dst as i64) << 16 | f.key.dport as i64)
    })
}

/// Bytes read; 0 = the app has sent everything; -1 = connection broken off.
#[no_mangle]
pub unsafe extern "system" fn Java_com_ajkvpn_kh_core_AjakTun_nativeRead(env: JEnv, _c: JObj, h: i32, id: i32, b: JObj, max: i32) -> i32 {
    guard(-1, || {
        let Some((e, f)) = engine(h).and_then(|e| e.flow(id).map(|f| (e, f))) else { return -1 };
        match f.read(&e, max.max(1) as usize, |at, d| set(env, b, at, d)) {
            Read::Data(n) => n as i32,
            Read::Eof => 0,
            Read::Reset => -1,
        }
    })
}

/// False = the connection is gone. The caller checked the range.
#[no_mangle]
pub unsafe extern "system" fn Java_com_ajkvpn_kh_core_AjakTun_nativeWrite(env: JEnv, _c: JObj, h: i32, id: i32, b: JObj, off: i32, len: i32) -> u8 {
    guard(0, || {
        let Some((e, f)) = engine(h).and_then(|e| e.flow(id).map(|f| (e, f))) else { return 0 };
        f.write(&e, len.max(0) as usize, |at, d| get(env, b, off as usize + at, d)) as u8
    })
}

/// The server has sent everything.
#[no_mangle]
pub extern "system" fn Java_com_ajkvpn_kh_core_AjakTun_nativeFinish(_e: JEnv, _c: JObj, h: i32, id: i32) {
    guard((), || {
        if let Some((e, f)) = engine(h).and_then(|e| e.flow(id).map(|f| (e, f))) {
            f.fin(&e);
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_com_ajkvpn_kh_core_AjakTun_nativeClose(_e: JEnv, _c: JObj, h: i32, id: i32, hard: u8) {
    guard((), || {
        if let Some(e) = engine(h) {
            if let Some(f) = e.flow(id) {
                f.close(&e, hard != 0);
            }
            e.forget(id);
        }
    })
}

/// Whole records [length 2][src 4][dst 4][sport 2][dport 2][data]; 0 = stopped.
#[no_mangle]
pub unsafe extern "system" fn Java_com_ajkvpn_kh_core_AjakTun_nativeUdpRead(env: JEnv, _c: JObj, h: i32, b: JObj, max: i32) -> i32 {
    if max < 65535 + engine::UDP_HEAD as i32 {
        return 0;
    }
    guard(0, || engine(h).map_or(0, |e| e.udp_read(max.max(0) as usize, |d| set(env, b, 0, d)) as i32))
}

#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub unsafe extern "system" fn Java_com_ajkvpn_kh_core_AjakTun_nativeUdpWrite(
    env: JEnv, _c: JObj, h: i32, from: i32, fport: i32, to: i32, tport: i32, b: JObj, len: i32,
) {
    guard((), || {
        if let Some(e) = engine(h) {
            e.udp_write(from as u32, fport as u16, to as u32, tport as u16, len.max(0) as usize, |d| get(env, b, 0, d));
        }
    })
}

#[no_mangle]
pub extern "system" fn Java_com_ajkvpn_kh_core_AjakTun_nativeSetOpt(_e: JEnv, _c: JObj, fd: i32, level: i32, name: i32, val: i32) -> u8 {
    sys::set_opt(fd, level, name, val) as u8
}

#[no_mangle]
pub extern "system" fn Java_com_ajkvpn_kh_core_AjakTun_nativeRtt(_e: JEnv, _c: JObj, fd: i32) -> i64 {
    let (now, low) = sys::rtt(fd);
    ((low.min(i32::MAX as u32) as i64) << 32) | now as i64
}
