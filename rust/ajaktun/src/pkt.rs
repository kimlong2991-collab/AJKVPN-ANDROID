//! IPv4 / TCP / UDP / ICMP headers and the Internet checksum.

pub const TCP: u8 = 6;
pub const UDP: u8 = 17;
pub const ICMP: u8 = 1;

pub const FIN: u8 = 1;
pub const SYN: u8 = 2;
pub const RST: u8 = 4;
pub const PSH: u8 = 8;
pub const ACK: u8 = 16;

pub fn r16(b: &[u8], i: usize) -> u16 {
    u16::from_be_bytes([b[i], b[i + 1]])
}

pub fn r32(b: &[u8], i: usize) -> u32 {
    u32::from_be_bytes([b[i], b[i + 1], b[i + 2], b[i + 3]])
}

pub fn w16(b: &mut [u8], i: usize, v: u16) {
    b[i..i + 2].copy_from_slice(&v.to_be_bytes());
}

pub fn w32(b: &mut [u8], i: usize, v: u32) {
    b[i..i + 4].copy_from_slice(&v.to_be_bytes());
}

/// Sum in the machine's byte order over 32-bit words: the compiler turns this into SIMD, about 0.1 us for a full packet.
pub fn sum(b: &[u8]) -> u64 {
    let mut it = b.chunks_exact(4);
    let mut s: u64 = it.by_ref().map(|c| u32::from_ne_bytes([c[0], c[1], c[2], c[3]]) as u64).sum();
    let r = it.remainder();
    if !r.is_empty() {
        let mut l = [0u8; 4];
        l[..r.len()].copy_from_slice(r);
        s += u32::from_ne_bytes(l) as u64;
    }
    s
}

/// The checksum field's bytes for a sum made by `sum`.
pub fn fold(mut s: u64) -> [u8; 2] {
    while s >> 16 != 0 {
        s = (s & 0xffff) + (s >> 16);
    }
    (!(s as u16)).to_ne_bytes()
}

pub fn ip_header(b: &mut [u8], total: usize, id: u16, frag: u16, proto: u8, src: u32, dst: u32) {
    b[0] = 0x45;
    b[1] = 0;
    w16(b, 2, total as u16);
    w16(b, 4, id);
    w16(b, 6, frag);
    b[8] = 64;
    b[9] = proto;
    b[10] = 0;
    b[11] = 0;
    w32(b, 12, src);
    w32(b, 16, dst);
    let c = fold(sum(&b[..20]));
    b[10..12].copy_from_slice(&c);
}

/// `sum` of a piece that starts at an odd place of the packet: its bytes change places within each 16-bit word.
fn odd(mut s: u64) -> u64 {
    while s >> 16 != 0 {
        s = (s & 0xffff) + (s >> 16);
    }
    (s as u16).swap_bytes() as u64
}

/// TCP / UDP checksum of the segment `seg` (its checksum field must be 0).
pub fn l4_checksum(seg: &[u8], proto: u8, src: u32, dst: u32) -> [u8; 2] {
    checksum3(seg, &[], &[], proto, src, dst)
}

/// The same for a segment in three pieces; the first (the header) has an even length.
pub fn checksum3(seg: &[u8], x: &[u8], y: &[u8], proto: u8, src: u32, dst: u32) -> [u8; 2] {
    let mut p = [0u8; 12];
    w32(&mut p, 0, src);
    w32(&mut p, 4, dst);
    p[9] = proto;
    w16(&mut p, 10, (seg.len() + x.len() + y.len()) as u16);
    let sy = if x.len() % 2 == 1 { odd(sum(y)) } else { sum(y) };
    fold(sum(&p) + sum(seg) + sum(x) + sy)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn checksum_matches_the_simple_way() {
        let mut x = 7u32;
        for n in 0..200usize {
            let b: Vec<u8> = (0..n).map(|_| { x = x.wrapping_mul(1103515245).wrapping_add(12345); (x >> 16) as u8 }).collect();
            let mut s = 0u32;
            for c in b.chunks(2) {
                s += u32::from(c[0]) << 8 | c.get(1).map_or(0, |v| u32::from(*v));
            }
            while s >> 16 != 0 {
                s = (s & 0xffff) + (s >> 16);
            }
            assert_eq!(fold(sum(&b)), (!(s as u16)).to_be_bytes(), "{n} bytes");
            for cut in 0..n {
                assert_eq!(checksum3(&[], &b[..cut], &b[cut..], 6, 1, 2), l4_checksum(&b, 6, 1, 2), "{n} cut at {cut}");
            }
        }
    }
}
