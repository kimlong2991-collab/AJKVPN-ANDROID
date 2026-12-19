# Reference implementation of Noise_NK_25519_ChaChaPoly_BLAKE2s (prologue "dnstt 2020-04-13") used to produce test vectors.
import hashlib, hmac, struct
from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey, X25519PublicKey
from cryptography.hazmat.primitives.ciphers.aead import ChaCha20Poly1305

PROTOCOL = b"Noise_NK_25519_ChaChaPoly_BLAKE2s"
PROLOGUE = b"dnstt 2020-04-13"

def H(d): return hashlib.blake2s(d).digest()
def HMAC(k, d): return hmac.new(k, d, hashlib.blake2s).digest()
def hkdf2(ck, ikm):
    t = HMAC(ck, ikm); o1 = HMAC(t, b"\x01"); o2 = HMAC(t, o1 + b"\x02"); return o1, o2
def dh(priv, pub):
    return X25519PrivateKey.from_private_bytes(priv).exchange(X25519PublicKey.from_public_bytes(pub))
def pub_of(priv):
    from cryptography.hazmat.primitives import serialization as s
    return X25519PrivateKey.from_private_bytes(priv).public_key().public_bytes(s.Encoding.Raw, s.PublicFormat.Raw)
def nonce(n): return b"\x00"*4 + struct.pack("<Q", n)

class Sym:
    def __init__(self):
        self.h = H(PROTOCOL) if len(PROTOCOL) > 32 else PROTOCOL.ljust(32, b"\0")
        self.ck = self.h; self.k = None; self.n = 0
        self.mix_hash(PROLOGUE)
    def mix_hash(self, d): self.h = H(self.h + d)
    def mix_key(self, ikm):
        self.ck, self.k = hkdf2(self.ck, ikm); self.n = 0
    def enc(self, pt):
        ct = pt if self.k is None else ChaCha20Poly1305(self.k).encrypt(nonce(self.n), pt, self.h)
        if self.k is not None: self.n += 1
        self.mix_hash(ct); return ct
    def dec(self, ct):
        pt = ct if self.k is None else ChaCha20Poly1305(self.k).decrypt(nonce(self.n), ct, self.h)
        if self.k is not None: self.n += 1
        self.mix_hash(ct); return pt
    def split(self): return hkdf2(self.ck, b"")

def vector():
    s_priv = bytes(range(1, 33)); s_pub = pub_of(s_priv)
    e1 = bytes(range(101, 133)); e2 = bytes(range(201, 233))
    # initiator
    ini = Sym(); ini.mix_hash(s_pub)
    e1_pub = pub_of(e1); ini.mix_hash(e1_pub); ini.mix_key(dh(e1, s_pub))
    msg1 = e1_pub + ini.enc(b"")
    # responder
    rsp = Sym(); rsp.mix_hash(s_pub)
    re = msg1[:32]; rsp.mix_hash(re); rsp.mix_key(dh(s_priv, re)); assert rsp.dec(msg1[32:]) == b""
    e2_pub = pub_of(e2); rsp.mix_hash(e2_pub); rsp.mix_key(dh(e2, re))
    msg2 = e2_pub + rsp.enc(b"")
    # initiator reads msg2
    ini.mix_hash(msg2[:32]); ini.mix_key(dh(e1, msg2[:32])); assert ini.dec(msg2[32:]) == b""
    c1, c2 = ini.split(); r1, r2 = rsp.split()
    assert (c1, c2) == (r1, r2)
    ct = ChaCha20Poly1305(c1).encrypt(nonce(0), b"hello vaydns", b"")
    return dict(s_priv=s_priv, s_pub=s_pub, e1=e1, e2=e2, msg1=msg1, msg2=msg2, k1=c1, k2=c2, ct=ct)

if __name__ == "__main__":
    v = vector()
    for k, x in v.items(): print(k, x.hex())
