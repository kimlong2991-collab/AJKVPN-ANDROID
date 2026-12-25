//! The few system calls the engine needs (bionic / glibc), without the libc crate.

use std::ffi::c_void;
use std::io;
use std::os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd};

#[repr(C)]
#[derive(Clone, Copy)]
pub struct PollFd {
    pub fd: i32,
    pub events: i16,
    pub revents: i16,
}

#[cfg(target_os = "android")]
type NFds = std::ffi::c_uint;
#[cfg(not(target_os = "android"))]
type NFds = std::ffi::c_ulong;

#[repr(C)]
struct IoVec {
    p: *const u8,
    n: usize,
}

extern "C" {
    fn writev(fd: i32, v: *const IoVec, n: i32) -> isize;
    fn read(fd: i32, buf: *mut c_void, n: usize) -> isize;
    fn write(fd: i32, buf: *const c_void, n: usize) -> isize;
    fn poll(fds: *mut PollFd, n: NFds, timeout: i32) -> i32;
    fn fcntl(fd: i32, cmd: i32, ...) -> i32;
    fn eventfd(init: u32, flags: i32) -> i32;
    fn setsockopt(fd: i32, level: i32, name: i32, val: *const i32, len: u32) -> i32;
    fn getsockopt(fd: i32, level: i32, name: i32, val: *mut u32, len: *mut u32) -> i32;
    fn setpriority(which: i32, who: u32, prio: i32) -> i32;
}

pub const POLLIN: i16 = 1;
const F_GETFL: i32 = 3;
const F_SETFL: i32 = 4;
const F_DUPFD_CLOEXEC: i32 = 1030;
const O_NONBLOCK: i32 = 0o4000;
const O_CLOEXEC: i32 = 0o2000000;

pub fn read_fd(fd: RawFd, b: &mut [u8]) -> io::Result<usize> {
    let n = unsafe { read(fd, b.as_mut_ptr().cast(), b.len()) };
    if n < 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(n as usize)
    }
}

pub fn write_fd(fd: RawFd, b: &[u8]) -> io::Result<usize> {
    let n = unsafe { write(fd, b.as_ptr().cast(), b.len()) };
    if n < 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(n as usize)
    }
}

/// One packet from three pieces.
pub fn write3(fd: RawFd, a: &[u8], b: &[u8], c: &[u8]) -> isize {
    let v = [a, b, c].map(|x| IoVec { p: x.as_ptr(), n: x.len() });
    unsafe { writev(fd, v.as_ptr(), if c.is_empty() { 2 } else { 3 }) }
}

pub fn poll_in(fds: &mut [PollFd], timeout_ms: i32) -> i32 {
    unsafe { poll(fds.as_mut_ptr(), fds.len() as NFds, timeout_ms) }
}

/// Own copy of the descriptor, non-blocking (the flag belongs to the open file, so the caller's copy gets it too).
pub fn dup_nonblocking(fd: RawFd) -> io::Result<OwnedFd> {
    let d = unsafe { fcntl(fd, F_DUPFD_CLOEXEC, 3i32) };
    if d < 0 {
        return Err(io::Error::last_os_error());
    }
    let own = unsafe { OwnedFd::from_raw_fd(d) };
    let fl = unsafe { fcntl(d, F_GETFL) };
    if fl < 0 || unsafe { fcntl(d, F_SETFL, fl | O_NONBLOCK) } < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(own)
}

/// Wakes the reader out of poll().
pub struct Wake(OwnedFd);

impl Wake {
    pub fn new() -> io::Result<Wake> {
        let d = unsafe { eventfd(0, O_NONBLOCK | O_CLOEXEC) };
        if d < 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(Wake(unsafe { OwnedFd::from_raw_fd(d) }))
    }

    pub fn fd(&self) -> RawFd {
        self.0.as_raw_fd()
    }

    pub fn wake(&self) {
        let _ = write_fd(self.fd(), &1u64.to_ne_bytes());
    }

    pub fn clear(&self) {
        let _ = read_fd(self.fd(), &mut [0u8; 8]);
    }
}

/// The calling thread runs before the app's normal threads (Android lets an app go down to -20; elsewhere it just fails).
pub fn urgent() {
    unsafe { setpriority(0, 0, -16) };
}

pub fn set_opt(fd: RawFd, level: i32, name: i32, val: i32) -> bool {
    unsafe { setsockopt(fd, level, name, &val, 4) == 0 }
}

/// Smoothed and lowest round trip of a TCP connection in microseconds, 0 = unknown.
pub fn rtt(fd: RawFd) -> (u32, u32) {
    let mut info = [0u32; 64]; // struct tcp_info: tcpi_rtt is 68 bytes in, tcpi_min_rtt (Linux 4.6) 148
    let mut n = 256;
    if unsafe { getsockopt(fd, 6, 11, info.as_mut_ptr(), &mut n) } != 0 || n < 72 {
        return (0, 0);
    }
    (info[17], if n >= 152 && info[37] != u32::MAX { info[37] } else { 0 })
}
