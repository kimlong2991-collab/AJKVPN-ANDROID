# VayDNS in AJKVPN

## Layers (client = Kotlin, server = Rust, both ported from the Go project `net2share/vaydns`)
```
AJK channel (ChaCha20-Poly1305, secret)            <- unchanged, one per connection
smux v2 stream                                      <- one per connection, flow controlled
smux session  \
Noise_NK_25519_ChaChaPoly_BLAKE2s (prologue "dnstt 2020-04-13", server key pinned) \  one per tunnel
KCP (stream mode, nodelay 0, 10 ms, no congestion window)                          /
DNS: ClientID(2) + [len + KCP packet | nonce] base32 in the query name; answers carry [len BE + packet]*
```
* Upstream: one KCP packet per query (name capacity ~50 bytes at `max-qname-len` 101); the client also sends empty "poll" queries
  (500 ms backing off to 10 s, up to 16 immediately after data arrives).
* Downstream: the server holds the newest query of a client for up to 1 s and packs as many KCP packets as fit the response.
* Record types, EDNS(0), name compression and the answer encodings follow `vaydns/dns/dns.go`.

## Files
| Client (Kotlin) | Server (Rust) |
|---|---|
| `core/VayDnsMsg.kt` | `src/vaydns/dnsmsg.rs` |
| `core/VayKcp.kt` | `src/vaydns/kcp.rs` |
| `core/VayCrypto.kt` | `src/vaydns/noise.rs` |
| `core/VayTunnel.kt` (conn, smux, links) | `src/vaydns/conn.rs`, `smux.rs`, `server.rs`, `client.rs` |

## Test vectors
`tools/vaydns_noise_ref.py` (Noise NK, fixed ephemeral keys) and `tools/vaydns_primitives_ref.py` (X25519, BLAKE2s, ChaCha20-Poly1305 with AAD)
are independent Python implementations checked against `cryptography` / `hashlib`; their outputs are the expected values in
`VayCryptoTest.kt` and in `noise.rs` (`known_vector`). Run `python3 tools/vaydns_noise_ref.py` to print them.

## Not implemented
dnstt-compat wire mode, UDP fallback proxy, per-query source ports, uTLS, `-rps` rate limiting. The Rust test client supports UDP only; the Android client also DoT and DoH.

## Throughput tuning
Throughput of one tunnel is `min(KCP window x packet size, smux stream window) / RTT`, and the client also needs enough CPU to decrypt it.
| Setting | Where | Value |
|---|---|---|
| KCP receive window (downstream) | `KCP_RCV_WINDOW` in `VayTunnel.kt`, `KCP_WINDOW` in `vaydns/mod.rs` | 2048 packets |
| KCP send window (upstream, client) | `KCP_SND_WINDOW` in `VayTunnel.kt` | 1024 packets (about 120 bytes each) |
| smux stream window | `MAX_STREAM_BUFFER` in `VayTunnel.kt`, `max_stream_buffer` in `vaydns/smux.rs` | 1 MB (about 80 Mbit/s per stream at 100 ms) |
| Queries released per data response | `POLL_CREDITS` in `VayTunnel.kt` | 3 |
| Noise cipher | `FastChaPoly.java` | allocation-free ChaCha20-Poly1305 |
A larger stream window raises single-stream speed but lets one bulk download queue more data ahead of other streams on the shared tunnel (latency under load). 512 KB is a reasonable value if browsing feels sluggish while a download runs.
