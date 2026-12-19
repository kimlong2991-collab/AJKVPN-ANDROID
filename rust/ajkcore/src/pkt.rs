//! IPv4 / TCP / UDP / ICMP byte helpers.

use crate::util::{put16, put32};

pub const TCP: u8 = 6;
pub const UDP: u8 = 17;
pub const ICMP: u8 = 1;
pub const FIN: u8 = 0x01;
pub const SYN: u8 = 0x02;
pub const RST: u8 = 0x04;
pub const PSH: u8 = 0x08;
pub const ACK: u8 = 0x10;

/// One's complement sum, 16 bits at a time (8 bytes per step on the hot path).
pub fn sum(mut acc: u64, b: &[u8]) -> u64 {
    let mut it = b.chunks_exact(8);
    for c in &mut it {
        acc += u16::from_be_bytes([c[0], c[1]]) as u64
            + u16::from_be_bytes([c[2], c[3]]) as u64
            + u16::from_be_bytes([c[4], c[5]]) as u64
            + u16::from_be_bytes([c[6], c[7]]) as u64;
    }
    let r = it.remainder();
    let mut i = 0;
    while i + 1 < r.len() {
        acc += u16::from_be_bytes([r[i], r[i + 1]]) as u64;
        i += 2;
    }
    if i < r.len() {
        acc += (r[i] as u64) << 8;
    }
    acc
}

pub fn fold(mut acc: u64) -> u16 {
    while acc >> 16 != 0 {
        acc = (acc & 0xffff) + (acc >> 16);
    }
    !(acc as u16)
}

/// Writes a 20 byte IPv4 header (DF set, TTL 64) with its checksum at offset 0.
pub fn ip_header(b: &mut [u8], total: usize, id: u16, proto: u8, src: u32, dst: u32) {
    b[0] = 0x45;
    b[1] = 0;
    put16(b, 2, total);
    put16(b, 4, id as usize);
    put16(b, 6, 0x4000);
    b[8] = 64;
    b[9] = proto;
    b[10] = 0;
    b[11] = 0;
    put32(b, 12, src);
    put32(b, 16, dst);
    let c = fold(sum(0, &b[..20]));
    put16(b, 10, c as usize);
}

/// TCP / UDP checksum with the IPv4 pseudo header; the segment starts at offset 20.
pub fn transport_checksum(b: &[u8], proto: u8, src: u32, dst: u32, seg_len: usize) -> u16 {
    let acc = (src >> 16) as u64 + (src & 0xffff) as u64 + (dst >> 16) as u64 + (dst & 0xffff) as u64 + proto as u64 + seg_len as u64;
    fold(sum(acc, &b[20..20 + seg_len]))
}
