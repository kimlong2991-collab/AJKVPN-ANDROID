# Python mirrors of the Kotlin primitives (same structure), checked against libraries.
import hashlib, os, struct
from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey, X25519PublicKey
from cryptography.hazmat.primitives.ciphers.aead import ChaCha20Poly1305 as Ref
M32 = 0xffffffff
def rotr(x, n): return ((x >> n) | (x << (32 - n))) & M32

IV = [0x6A09E667,0xBB67AE85,0x3C6EF372,0xA54FF53A,0x510E527F,0x9B05688C,0x1F83D9AB,0x5BE0CD19]
SIGMA = [[0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15],[14,10,4,8,9,15,13,6,1,12,0,2,11,7,5,3],
 [11,8,12,0,5,2,15,13,10,14,3,6,7,1,9,4],[7,9,3,1,13,12,11,14,2,6,5,10,4,0,15,8],
 [9,0,5,7,2,4,10,15,14,1,11,12,6,8,3,13],[2,12,6,10,0,11,8,3,4,13,7,5,15,14,1,9],
 [12,5,1,15,14,13,4,10,0,7,6,3,9,2,8,11],[13,11,7,14,12,1,3,9,5,0,15,4,8,6,2,10],
 [6,15,14,9,11,3,0,8,12,2,13,7,1,4,10,5],[10,2,8,4,7,6,1,5,15,11,9,14,3,12,13,0]]

def blake2s(data):
    h = IV[:]; h[0] ^= 0x01010020          # digest 32, key 0, fanout 1, depth 1
    t = 0; pos = 0; n = len(data)
    while True:
        last = n - pos <= 64
        blk = data[pos:pos+64]; blk = blk + b"\0" * (64 - len(blk))
        t += len(data[pos:pos+64])
        m = list(struct.unpack("<16I", blk))
        v = h[:] + IV[:]
        v[12] ^= t & M32; v[13] ^= (t >> 32) & M32
        if last: v[14] ^= M32
        def g(a,b,c,d,x,y):
            v[a] = (v[a]+v[b]+x) & M32; v[d] = rotr(v[d]^v[a],16)
            v[c] = (v[c]+v[d]) & M32;   v[b] = rotr(v[b]^v[c],12)
            v[a] = (v[a]+v[b]+y) & M32; v[d] = rotr(v[d]^v[a],8)
            v[c] = (v[c]+v[d]) & M32;   v[b] = rotr(v[b]^v[c],7)
        for r in range(10):
            s = SIGMA[r]
            g(0,4,8,12,m[s[0]],m[s[1]]); g(1,5,9,13,m[s[2]],m[s[3]])
            g(2,6,10,14,m[s[4]],m[s[5]]); g(3,7,11,15,m[s[6]],m[s[7]])
            g(0,5,10,15,m[s[8]],m[s[9]]); g(1,6,11,12,m[s[10]],m[s[11]])
            g(2,7,8,13,m[s[12]],m[s[13]]); g(3,4,9,14,m[s[14]],m[s[15]])
        for i in range(8): h[i] ^= v[i] ^ v[i+8]
        pos += 64
        if last: break
    return struct.pack("<8I", *h)

P255 = (1 << 255) - 19
def x25519(k, u):
    kc = bytearray(k); kc[0] &= 248; kc[31] = (kc[31] & 127) | 64
    ki = int.from_bytes(kc, "little")
    uc = bytearray(u); uc[31] &= 127
    x1 = int.from_bytes(uc, "little") % P255
    x2, z2, x3, z3, swap = 1, 0, x1, 1, 0
    for t in range(254, -1, -1):
        kt = (ki >> t) & 1
        swap ^= kt
        if swap: x2, x3 = x3, x2; z2, z3 = z3, z2
        swap = kt
        A = (x2+z2) % P255; AA = A*A % P255; B = (x2-z2) % P255; BB = B*B % P255; E = (AA-BB) % P255
        C = (x3+z3) % P255; D = (x3-z3) % P255; DA = D*A % P255; CB = C*B % P255
        x3 = (DA+CB)**2 % P255; z3 = x1 * ((DA-CB)**2 % P255) % P255
        x2 = AA*BB % P255; z2 = E * ((AA + 121665*E) % P255) % P255
    if swap: x2, x3 = x3, x2; z2, z3 = z3, z2
    return (x2 * pow(z2, P255-2, P255) % P255).to_bytes(32, "little")

def chacha_block(key, counter, nonce):
    c = [0x61707865,0x3320646e,0x79622d32,0x6b206574] + list(struct.unpack("<8I", key)) + [counter & M32] + list(struct.unpack("<3I", nonce))
    x = c[:]
    def qr(a,b,cc,d):
        x[a]=(x[a]+x[b])&M32; x[d]=rotr(x[d]^x[a],16); x[cc]=(x[cc]+x[d])&M32; x[b]=rotr(x[b]^x[cc],20)
        x[a]=(x[a]+x[b])&M32; x[d]=rotr(x[d]^x[a],24); x[cc]=(x[cc]+x[d])&M32; x[b]=rotr(x[b]^x[cc],25)
    for _ in range(10):
        qr(0,4,8,12); qr(1,5,9,13); qr(2,6,10,14); qr(3,7,11,15); qr(0,5,10,15); qr(1,6,11,12); qr(2,7,8,13); qr(3,4,9,14)
    return struct.pack("<16I", *[(x[i]+c[i]) & M32 for i in range(16)])

def poly1305(key, msg):
    r = int.from_bytes(key[:16], "little") & 0x0ffffffc0ffffffc0ffffffc0fffffff
    s = int.from_bytes(key[16:], "little"); p = (1 << 130) - 5; acc = 0
    for i in range(0, len(msg), 16):
        blk = msg[i:i+16]
        acc = (acc + int.from_bytes(blk + b"\x01", "little")) * r % p
    return ((acc + s) & ((1 << 128) - 1)).to_bytes(16, "little")

def aead_seal(key, nonce, aad, pt):
    otk = chacha_block(key, 0, nonce)[:32]
    ct = bytearray()
    for i in range(0, len(pt), 64):
        ks = chacha_block(key, 1 + i // 64, nonce)
        ct += bytes(a ^ b for a, b in zip(pt[i:i+64], ks))
    pad = lambda b: b + b"\0" * (-len(b) % 16)
    mac = pad(aad) + pad(bytes(ct)) + struct.pack("<QQ", len(aad), len(ct))
    return bytes(ct) + poly1305(otk, mac)

if __name__ == "__main__":
    for n in [0, 1, 31, 32, 63, 64, 65, 127, 128, 129, 1000]:
        d = os.urandom(n); assert blake2s(d) == hashlib.blake2s(d).digest(), n
    for _ in range(20):
        k, u = os.urandom(32), os.urandom(32)
        ref = X25519PrivateKey.from_private_bytes(k).exchange(X25519PublicKey.from_public_bytes(u))
        assert x25519(k, u) == ref
    bp = (9).to_bytes(32, "little")
    k = os.urandom(32); from cryptography.hazmat.primitives import serialization as S
    assert x25519(k, bp) == X25519PrivateKey.from_private_bytes(k).public_key().public_bytes(S.Encoding.Raw, S.PublicFormat.Raw)
    for n in [0, 1, 15, 16, 17, 64, 65, 200, 4096]:
        key, nonce, aad, pt = os.urandom(32), b"\0\0\0\0" + os.urandom(8), os.urandom(32 if n % 2 else 0), os.urandom(n)
        assert aead_seal(key, nonce, aad, pt) == Ref(key).encrypt(nonce, pt, aad or None), n
    print("all primitive mirrors match the reference libraries")
