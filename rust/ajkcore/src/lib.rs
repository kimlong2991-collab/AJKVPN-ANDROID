//! AJKVPN core for Android, in Rust (standard library only).
//!
//! The Kotlin VpnService creates the TUN interface and hands its file descriptor over; from then on every packet is
//! read, parsed and answered here (TCP/IP stack, UDP relay, DNS proxy) without crossing into the JVM. The AJK
//! transports WebSocket and XHTTP (with mux and a warm pool) run here too; TLS, HTTP-proxy / payload connections and
//! the other transports are opened by Kotlin and reached through a loopback bridge (CoreBridge.kt).
//!
//! JNI surface (class com.ajkvpn.kh.core.RustCore, all static, only byte arrays, ints and booleans cross):
//!   nativeVersion(): String
//!   nativeStart(config: ByteArray): String             "" = ok, else the error to show
//!   nativeAttachTun(fd: Int): String                   "" = ok
//!   nativeStop()
//!   nativeNetworkChanged(hard: Boolean, localIp: ByteArray)
//!   nativeCheckNow()
//!   nativeStats(): String                              "up down flows transport"

pub mod channel;
pub mod client;
pub mod crypto;
pub mod dnsproxy;
pub mod engine;
pub mod json;
pub mod mux;
pub mod net;
pub mod netstack;
pub mod pkt;
pub mod profile;
pub mod tcpflow;
pub mod udprelay;
pub mod util;
pub mod ws;
pub mod xhttp;

mod jni {
    //! Hand-written JNI: only a handful of functions of the JNIEnv table are used (indices from jni.h).
    use std::ffi::{c_char, c_void};

    pub type JEnv = *mut *const *const c_void;
    pub type JObj = *mut c_void;

    const NEW_STRING_UTF: usize = 167;
    const GET_ARRAY_LENGTH: usize = 171;
    const GET_BYTE_ARRAY_REGION: usize = 200;
    const EXCEPTION_CLEAR: usize = 17;

    unsafe fn f(env: JEnv, i: usize) -> *const c_void {
        *(*env).add(i)
    }

    /// Bytes of a Java byte[] (empty for null).
    pub unsafe fn bytes(env: JEnv, arr: JObj) -> Vec<u8> {
        if arr.is_null() {
            return Vec::new();
        }
        let len: extern "system" fn(JEnv, JObj) -> i32 = std::mem::transmute(f(env, GET_ARRAY_LENGTH));
        let n = len(env, arr).max(0) as usize;
        let mut v = vec![0u8; n];
        let region: extern "system" fn(JEnv, JObj, i32, i32, *mut u8) = std::mem::transmute(f(env, GET_BYTE_ARRAY_REGION));
        region(env, arr, 0, n as i32, v.as_mut_ptr());
        v
    }

    /// A Java String (only printable ASCII crosses, so it is valid modified UTF-8 on every Android version).
    pub unsafe fn string(env: JEnv, s: &str) -> JObj {
        let mut c: Vec<u8> = s.bytes().map(|b| if (32..127).contains(&b) { b } else { b'?' }).collect();
        c.push(0);
        let new: extern "system" fn(JEnv, *const c_char) -> JObj = std::mem::transmute(f(env, NEW_STRING_UTF));
        let r = new(env, c.as_ptr() as *const c_char);
        if r.is_null() {
            let clear: extern "system" fn(JEnv) = std::mem::transmute(f(env, EXCEPTION_CLEAR));
            clear(env);
        }
        r
    }
}

use jni::{JEnv, JObj};

/// Runs `f`; a panic becomes an error text instead of crossing into the JVM.
fn guard<T>(def: T, f: impl FnOnce() -> T) -> T {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(f)).unwrap_or(def)
}

fn result_text(r: util::Res<()>) -> String {
    match r {
        Ok(()) => String::new(),
        Err(e) => {
            let s = e.to_string();
            if s.is_empty() {
                "error".into()
            } else {
                s
            }
        }
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_ajkvpn_kh_core_RustCore_nativeVersion(env: JEnv, _c: JObj) -> JObj {
    jni::string(env, engine::VERSION)
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_ajkvpn_kh_core_RustCore_nativeStart(env: JEnv, _c: JObj, cfg: JObj) -> JObj {
    let b = jni::bytes(env, cfg);
    let s = guard("VPN core crashed while starting".to_string(), || {
        result_text(engine::start(&String::from_utf8_lossy(&b)))
    });
    jni::string(env, &s)
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_ajkvpn_kh_core_RustCore_nativeAttachTun(env: JEnv, _c: JObj, fd: i32) -> JObj {
    let s = guard("VPN core crashed while starting".to_string(), || result_text(engine::attach_tun(fd)));
    jni::string(env, &s)
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_ajkvpn_kh_core_RustCore_nativeStop(_env: JEnv, _c: JObj) {
    guard((), engine::stop);
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_ajkvpn_kh_core_RustCore_nativeNetworkChanged(env: JEnv, _c: JObj, hard: u8, ip: JObj) {
    let b = jni::bytes(env, ip);
    guard((), || engine::network_changed(hard != 0, &String::from_utf8_lossy(&b)));
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_ajkvpn_kh_core_RustCore_nativeCheckNow(_env: JEnv, _c: JObj) {
    guard((), engine::check_now);
}

#[no_mangle]
pub unsafe extern "system" fn Java_com_ajkvpn_kh_core_RustCore_nativeStats(env: JEnv, _c: JObj) -> JObj {
    let s = guard("0 0 0 -".to_string(), engine::stats);
    jni::string(env, &s)
}
