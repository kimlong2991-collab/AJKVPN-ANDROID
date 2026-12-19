# Security audit notes (v1.2.0)

## Fixed
| # | Finding | Fix |
|---|---|---|
| 1 | `Transport`: with `insecure=1` an accept-all `X509TrustManager` was used for every connection (MITM possible at any time) | Trust-on-first-use pinning of the leaf certificate per host:port (`TlsPins`); mismatch = connection refused. Unit-tested (`SecurityTest`). |
| 2 | Subscriptions could be fetched over plain `http://` (secrets + device ID in clear text); `usesCleartextTraffic=true` | HTTPS-only (`Subscriptions.validUrl`), cleartext disabled, network security config |
| 3 | Server secrets, subscription tokens and the device **private key** in plaintext SharedPreferences | Android Keystore AES-GCM (`SecureStore`), migration of old data. API 21-22 cannot use Keystore AES: stays app-private plaintext (documented) |
| 4 | `Integrity.kt` trusted only one signer; with Play App Signing every Play install would be reported as tampered and the VPN refused | multiple trusted signers via `ajkTrustedSigners` |
| 5 | Any app/web page could silently add servers/subscriptions (and the new server was auto-selected) through exported `ajk://` VIEW / SEND | confirmation dialog before import |
| 6 | Service could be started without consent or VPN permission | `guardsPass()` |
| 7 | Release keystore and passwords shipped inside the source archive | removed; env-var signing; `.gitignore` |

## Unchanged by design – protocol-level weaknesses (cannot be fixed without a server change)
1. **Key derivation from a static shared secret:** `HKDF(secret, salt=client nonce)`. No forward secrecy; if the secret leaks, recorded traffic can be decrypted. The HELLO MAC (`HMAC(secret,…)[:16]`) also lets a passive observer test guesses of a **weak** secret offline – use long random secrets.
2. **Replay protection depends on the server:** the client sends nonce + timestamp; only the server can reject repeated hellos within its clock window. Per-connection frame counters prevent in-stream replay/reordering (tested). *Recommended server change:* remember seen client nonces for the time window, and ideally add a server nonce / ephemeral X25519 exchange in a new protocol version.
3. **Own pure-Java ChaCha20-Poly1305** (for API < 28). It matches the JDK implementation on 3000 random vectors (`CryptoTest`) and rejects tampering, but it is not independently audited and not constant-time hardened beyond the tag compare. Alternative: use `javax.crypto` ChaCha20-Poly1305 on API 28+, or a reviewed library (e.g. BouncyCastle / Tink).
4. **First-use trust:** a self-signed server's certificate (and the subscription pin) is trusted on first connection. A MITM on the very first connection is not detected. Share the SHA-256 fingerprint out-of-band if this matters, or use a CA-signed certificate (recommended).
5. **Privacy of metadata sent to the server** (local LAN IP, device name, HWID) is part of the wire format; documented in the policy and the disclosure. Dropping the local IP from `AjkClient.begin` would be a one-line data-minimisation change but may affect panel features – decision for the owner.
6. **IPv6** is swallowed (route `::/0` into the tunnel, packets dropped): no leak, but no IPv6 connectivity.
7. **DNS switch off** ⇒ Android chooses the DNS server; with "Bypass LAN" on, a LAN resolver (e.g. the router) can be used outside the tunnel. Keep the DNS switch on (default) for leak-free DNS.
8. **Always-on / kill switch** relies on Android's system option ("Block connections without VPN"); the app has no in-app kill switch.
9. **Tamper detection** (`Integrity`) is client-side and bypassable by a determined attacker; it is not a security boundary.
10. Unit/instrumented Android tests do not exist in the project; behaviour on devices was not verified here (see the test report).
