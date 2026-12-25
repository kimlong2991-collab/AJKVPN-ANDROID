# AJKVPN

Android client for the **AJK** protocol (`ajk://` links): full-device VPN, WebSocket / XHTTP / **AJKDNS** / **AJKDNS2** / **VayDNS**
transports, none / TLS security, optional **HTTP proxy + payload** (WS + None / TLS). Min SDK 21 (Android 5.0) → Android 15.

## Rust core (1.4.0)

The packet engine is in Rust (`rust/ajkcore`, `libajkcore.so`); WebSocket and XHTTP servers are dialed by Rust too.
TLS, proxy / payload dials and the other transports stay in Java behind a loopback bridge. Without the library the
app falls back to the Java engine. See CHANGELOG 1.4.0.

Build:
* **GitHub Actions**: `.github/workflows/android-build.yml` builds the Rust core for all four ABIs with the NDK, runs
  the Rust tests, then the APK. Signed release if the secrets `AJK_KEYSTORE_BASE64`, `AJK_KEYSTORE_PASSWORD`,
  `AJK_KEY_ALIAS`, `AJK_KEY_PASSWORD` exist, else a debug APK. Artifact: `AJKVPN-apk`.
* **PC / Android Studio**: `ANDROID_NDK_HOME=/path/to/ndk tools/build_rust_android.sh`, then build as usual.
* **Termux** (arm64 phone only): `pkg install rust` then `tools/build_rust_android.sh`.
* Tests: `cd rust/ajkcore && cargo test` (crypto vectors, fake AJK server over WS / XHTTP with and without MUX, the
  Kotlin bridge protocol, the TCP/IP stack, and the whole engine on a socket pair standing in for the TUN).

## Privacy, security and release
* Privacy policy: `docs/privacy-policy.html` (host over HTTPS; website copy `privacy.html`). Play declarations: `docs/GOOGLE_PLAY_COMPLIANCE.md`. Audit: `docs/SECURITY_AUDIT.md`. Signing: `docs/RELEASE_SIGNING.md`. Test status: `docs/BUILD_AND_TEST_REPORT.md`.
* First connection shows a VPN data disclosure that must be accepted. Subscriptions must be https://. Self-signed servers are certificate-pinned on first use.
* Signing keys are not part of the repo; use `AJK_KEYSTORE_*` environment variables or a git-ignored `keystore.properties`.

## Build
Open in Android Studio / AndroidIDE and run, or `./gradlew assembleDebug`.
(AGP 8.9.1, Gradle 8.11.1, Kotlin 2.0.21, JDK 17.) No third-party native libraries.

## Using it
* Copy an `ajk://…` link → open the app → banner "link found in clipboard" → **Import** (or tap **Paste**).
* Links also import from: tapping an `ajk://` link anywhere, or Share → AJKVPN.
* Tap a server to select it (while connected, tapping another one switches live). Each card has Edit / Share / Delete
  icons; tap the latency tag to test it; long-press for Test / Copy link / Duplicate. Swipe a card to delete (with Undo).
* Menu (☰, top left): import from clipboard, add server, test all latency, copy all links, Theme, Settings.
* Bottom bar: selected server + power button (green pulse while connected).

## UI
Matches the web prototype (`index.html`): header with animated hamburger, gradient server cards with a selected
marker, footer power button with pulse, slide-in drawer with staggered items, bottom sheets, toast pill, and **17 themes**
(4 holiday themes with a moving scene: Christmas, New Year, Chinese New Year, Khmer New Year; and Midnight, Ocean, Sunset, Forest, Rose, Aurora, Lavender, AMOLED, Slate, Light, Cloud, Peach, Mint) that fade live.
Code: `ui/Theme.kt` (palettes), `ui/HolidayArt.kt` + `ui/HolidayView.kt` (holiday scenes), `ui/Ui.kt` (tag-based skinning), `ui/Views.kt` (custom views).

## Importing the same server again
Importing a link whose server (or name) is already in the list adds it again with a numbered name: `AJK` → `AJK (1)` → `AJK (2)`.
The same link twice inside one pasted text is taken once. The "link found in clipboard" banner still only appears for links that are not in the list yet.

## Menus and default theme
* Long-press a server card (or a folder pill) opens a small themed popup (`ui/ThemedMenu.kt`): rounded card in the selected theme's colours, icon + label rows,
  red *Delete*, grows in from the card. It replaces the always-dark system popup.
* First install starts in the **Light** theme (`Themes.DEFAULT_ID`); a theme you pick is remembered.

## Groups (folders)
* **Create**: folder-plus button at the top right of the header, or Menu → *New group*. The new group opens right away.
* **Switch**: a scrollable chip bar (*All* + one pill per group, with counts) appears under the header once a group exists.
  Tap a pill → the cards fall away and the folder's cards cascade in (waterfall). Long-press a pill → Add servers / Rename / Delete group.
* **Move a server**: long-press a card → *Move to group* (one tap on a folder; Undo in the toast), or open a group and use
  *Add servers* to tick several servers and move them all at once (Select all supported).
* Deleting a group never deletes servers (they return to *No group*; Undo restores it). New / imported servers go into the open group.
* In *All*, cards that belong to a group show the folder name under the title.
* Saved with the server list (`servers[].group`, `groups`, `cur_group` in the `ajkvpn` prefs). `ajk://` links are unchanged.

### Motion
* **Folder select**: old cards drop away, new ones fall in one after another (`Anim.waterfall`).
* **Card select**: the picked card pulses and a ripple runs through the neighbouring cards (`Anim.wave`); the selection bar grows in.
* **Menu**: drawer rows drop in as a waterfall; list actions (e.g. *Test all latency*) replay the card cascade when the drawer closes.

## How it works
```
apps → TUN (VpnService) → NetStack (userspace TCP/IP, core/) → AJK tunnel per flow → your AJK server
                             └─ DNS (UDP/53) → one AJK UDP association per resolver
```
* `core/` is pure Java with no Android dependencies, so it is unit-testable on a PC:
  own ChaCha20-Poly1305, HKDF handshake, WS / XHTTP / DNS / DNS2 transports, `ajk://` parser, TCP/IP stack.
* Before turning the VPN on the app does a real handshake to the server (bad secret / path / clock → clear error).
* The app excludes itself from the VPN (`addDisallowedApplication`) so its own tunnel sockets never loop.
* IPv6 is routed into the tunnel and dropped (no leaks; apps fall back to IPv4). UDP other than DNS is dropped
  (QUIC falls back to TCP). Private LAN ranges bypass the VPN by default because the AJK server refuses private
  destinations (`allow_private: false`).

## Proxy + payload (WebSocket, None or TLS)
Edit server → **Proxy** switch. It appears for **WS + None** and **WS + TLS**, not for XHTTP; there is no XHTTP fallback while a proxy is on.
With TLS the app does the TLS handshake first (profile SNI) and sends the payload inside it; the automatic proxy is `address:server port`.
A payload starting with `CONNECT` is sent in plain text before TLS.

* **Off** (default): simple direct connection, no proxy, no payload.
* **On**: the proxy is filled in as **`[server address or domain]:80`** and the payload from a template that uses the same address/domain
  (nothing is pre-filled with `www.cdn.com`). Both stay editable; change the Address field and the values that are still automatic follow it,
  a value you edited by hand is kept. Type your own proxy (e.g. a CDN `host:80`) and payload to replace them.

Automatic payload for address `vpn.example.com`:
```
GET /cdn-cgi/trace HTTP/1.1[crlf]Host: vpn.example.com[crlf][crlf]GET-RAY / HTTP/1.1[crlf]Host: [hostdomainvpscdn][crlf]Connection: AJK Upgrade[crlf]User-Agent:https://vpn.example.com/ [ua][crlf]Upgrade:websocket: AJK[crlf][crlf]
```
Link fields: `proxy=host:port`, `payload=…`, `hostcdn=…`.

**Sharing:** when the proxy and payload are the automatic ones, Share / Copy link / Copy all links do **not** include the payload; the link only carries
`proxy=1` (e.g. `ajk://SECRET@vpn.example.com:80?type=ws&security=none&path=%2Fajk&proxy=1#Name`). On import `proxy=1` turns the proxy on and the app
fills **proxy** (`address:80`) and **payload** from the address. If you edited the proxy or payload by hand, they are written in full (the other side could not
connect without them). The saved list always keeps the full link. With a proxy and an empty payload the app opens an HTTP CONNECT tunnel instead.

Placeholders (case-insensitive): `[crlf] [cr] [lf]` · `[host]` · `[hostcdn]` / `[hostdomainvpscdn]` (CDN host field, empty = Host) ·
`[path] [port] [protocol] [ua] [key]` · `[split]` (send what is before it, pause 150 ms, send the rest). Real new lines also work.

The last request with an `Upgrade` header containing `websocket` **is** the handshake: the app adds `Sec-WebSocket-Key` / `Version` if missing and turns a
bare `/` into the AJK path. Requests before it are front requests; their answers are read and dropped. The AJK server (update from `AJK-VPN`)
accepts the odd method (`GET-RAY`) and decorated `Upgrade:` header, and answers front requests with its decoy page without closing the connection.

Tests: `jvm-tests/run.sh ProxyTest` (needs `proxy.py` from `jvm-tests/`).

## AJKDNS (`type=dns`)
Edit server → Transport **DNS**. This is the same AJK handshake / framed AEAD channel carried in DNS packets, wire-compatible with the Python and Rust `AJK-VPN` servers:

```
query  <base32(sid|seq|ack|flags|data) split into labels>.t.<zone>  TXT or DNSKEY
answer TXT "base64(...)" or DNSKEY flags(2)|protocol(3)|algorithm(253)|base64(...)
```

* **Address / Port** = the DNS resolver to query (default port **53**), e.g. hostname `ipvps` on port 53.
* **DNS record** = `TXT` (default) or `DNSKEY` (private algorithm 253), written as `dns_type=dnskey` in the link. Use DNSKEY on networks that allow DNSKEY but strip TXT answers.
* **Host** = the NS-delegated zone that forwards those queries to the AJKDNS inbound (e.g. `t.example.com`). The app renames the field to *DNS zone* and hides *Path* when DNS is selected.
* **Security** must be **None**; the picker forces it and a link with `type=dns&security=tls` is rejected. Proxy is WS-only and is hidden for DNS.
* Example: `ajk://SECRET@ipvps:53?type=dns&security=none&path=%2Fajk&dns_type=dnskey&host=t.example.com#AJKDNS`.
* 64-byte chunks, cumulative ACKs, retransmission and ACK-only polls keep the byte stream reliable. It is slower and chattier than WS/XHTTP, and idle tunnels still poll.

## AJKDNS2 (`type=dns2`) — no owned domain, no NS record
Edit server → Transport **DNS2**. Same reliable engine as AJKDNS (`core/DnsStream.java` handles both; it is the exact
same ACK/retransmit/EDNS0 code, only the query name framing differs) but with the domain-ownership requirement
removed entirely:

```
query  <base32(sid|seq|ack|flags|data) split into labels>.<tag>.<random decoy domain>   TXT or DNSKEY
answer TXT "base64(...)" or DNSKEY flags(2)|protocol(3)|algorithm(253)|base64(...)
```

* **Address / Port** = the AJK server's own IP (default port **53**), dialled directly — never a real recursive
  resolver, so nothing has to actually resolve.
* **Host** = a short local **tag** (3–16 lowercase letters/digits), not a domain. It is never checked against DNS —
  it only has to match the tag the server's `dns2` inbound was given — and it is the only thing that tells several
  `dns2` inbounds apart when they share one UDP port. The app renames the field to *Tag* and hides *Path*, same as AJKDNS.
* The trailing two labels in every query are a **decoy domain**, picked at random per query from a small built-in
  list of ordinary, well-known names (`googleapis.com`, `gstatic.com`, `cloudflare.com`, `akamaiedge.net`,
  `fastly.net`, `msedge.net`, `amazonaws.com`, `office.net`, `apple.com`, `icloud.com`). It carries no information —
  the server only counts its labels, never reads them — and exists purely so the apparent queried name looks like an
  unremarkable lookup instead of one fixed, high-entropy made-up zone repeated thousands of times a minute.
* **DNS record** = `TXT` (default) or `DNSKEY`, same as AJKDNS.
* **Security** must be **None**; the picker forces it, same as AJKDNS. Proxy is WS-only and is hidden for DNS2.
* Example: `ajk://SECRET@203.0.113.10:53?type=dns2&security=none&path=%2Fajk&dns_type=txt&host=4pfmxecr#DNS2`.

## Speed / low ping
* **DNS cache** (Settings → DNS cache, on by default): answers kept for their TTL (20 s – 30 min, NXDOMAIN 10–60 s),
  case/ID-correct replies, identical in-flight lookups merged into one, expired answers served instantly while refreshed
  in the background (also keeps browsing alive when the resolver is slow). The DNS tunnel is opened before the first lookup.
  The AJK server's own hostname is cached too (10 min, IPv4 first, fail-over to the next address).
* **Ready connections**: while the VPN is on (WebSocket profiles) 2 pre-handshaken connections wait in a pool, so a new
  flow skips TCP + TLS + WebSocket setup (2–3 round trips). Entries older than 6 s are dropped; refill only happens after use.
* **Congestion control** (Settings → Congestion control: Server default / BBR / CUBIC): sent to the server with every
  tunnel; the server applies it to the socket that carries data to your phone and to its outbound socket. BBR is the
  default. Needs a server from `AJK-VPN` with the matching update (older servers ignore the request).

## Tests (jvm-tests/)
Run against the *real* Python server from AJK-VPN: all four modes (ws/xhttp × none/tls) and through a proxy (`ProxyTest`), 6 MB integrity
transfers, half-close, 30 parallel flows, 2 % packet loss, RST handling, DNS (incl. truncation), wrong secret.
`jvm-tests/run.sh StackTest xhttp tls`, plus `DnsCacheTest` (cache / coalescing / stale) and `PoolTest ws none` (warm pool, BBR/CUBIC trailer)  (see paths at the top of the script).

## Known limits
* Not audited; the AJK README itself says so. Don't rely on it where your safety depends on it.
* Every TCP connection opens its own AJK connection (protocol design: no multiplexing), so TLS modes pay a
  handshake per connection; TLS session resumption is enabled to soften that.
* No per-app split tunnelling or ICMP (ping) yet.

## Subscription URL import
Menu → **Import subscription URL**: paste an `http(s)://` URL that returns `ajk://` links (one per line, plain text or base64;
locked `ajk://L1.…` links work too). The servers land in their own folder (the optional *Folder name* you type, else the provider's `Profile-Title`); the folder is tied to the subscription, so renaming it later never creates a second one. Subscriptions **update by themselves every 1 hour** (while the app is open) — an update replaces that subscription's old servers with the new list.
Long-press the subscription folder → **Update subscription** to update right now, **Rename** to rename it. The saved list in the sheet only has **Delete** (removes its servers).
The subscription URL is **your own script** (PHP, Node, Python, a static file …) — no panel is needed. A complete PHP example is in `docs/sub.php` and in the app (About → Developer docs).
Servers of a subscription folder cannot be moved out of it, and other servers cannot be moved into it.

### Confirm before adding (expiry date + encryption)
The app downloads the subscription first and shows a **confirm dialog** before anything is added: number of servers, **Encrypted** (`ajk://L1.…`)
or *Not encrypted*, and the **expiry date** (`12 Dec 2026 · in 41 days`, red `Expired … · 3 days ago`). Tap **Add subscription** to add it, **Cancel** to drop it.
**Import from clipboard** (and the clipboard banner) adds a copied subscription URL **at once**, without the dialog. The saved-subscriptions list shows each end date (and 🔒 for encrypted ones).
The expiry date is **not** shown on the server cards: it is shown once, under the folder bar, while the subscription folder is open.
The end date is the `Subscription-Userinfo: expire=` header, else the latest `exp=` inside the links.

### Expired subscription → text entry
When a subscription's end date arrives the app **updates it by itself** (when the app is open or opened again). If it is still expired
(your script answers with the text entry, or the older `403 Subscription expired`), **all its servers are changed into one text entry**,
shown in red: **`Subscription expired · 12 Dec 2026`** (no latency test, no edit / share, it cannot connect). While it is shown the app looks again every 15 minutes;
tap the entry to check right now. After the expiry date is extended in your script the real servers come back by themselves.
The entry is a normal link with `notice=1` and a past `exp=`, so older app versions show it as an expired server.

What the app sends, so *your* script can limit devices:
* headers `x-pubkey` (device public key for L2 locked links), `x-hwid` (the HWID shown in the menu), `x-device-os`, `x-device-os-version`, `x-device-model`, `x-app-version`
* `{hwid}` in the URL is replaced by the HWID, e.g. `https://yourdomain.com/sub.php?token=USER1&hwid={hwid}`
* answer `403` + a short plain-text reason (e.g. `Device limit reached`) and the app shows that text.

What the app reads back: response header `Subscription-Userinfo: expire=<unix>` = subscription end date and default expiry for links without `exp=`;
`Profile-Title` = subscription name. Per link you can still set `&exp=<unix>` (expiry) and `&uuid=AJK-XXXX-XXXX-XXXX-XXXX` (HWID lock).

## Locked links: L2 for sellers (no key, no rebuild) and L1
**`ajk://L2.…` — for sellers.** Each install has its own P-256 key pair and sends the public key to the subscription URL
(header `x-pubkey`, or `{pubkey}` in the URL). The seller's own script encrypts every link to it (ECDH + HKDF-SHA256 + AES-256-GCM), so
a seller **does not need your app's source, a key from you or a rebuilt app**, and a locked link only opens on that device.
The format and a ready PHP function (`ajk_lock`) are in `docs/sub.php` and in the app (About → Developer docs).

**`ajk://L1.…` — old style, only for apps you build yourself** (AES-256-GCM, key set at build time). Put in `keystore.properties` (git-ignored) or `gradle.properties`:
```
ajkLockKey=<long random secret phrase>      # AES-256 key = SHA-256 of this
ajkLockAad=<any text>                       # optional: bound into every locked link
ajkLockLegacy=true                          # true = old built-in-key links still import; false = only your key
```
Nothing set = the old built-in key (nothing changes). Sellers cannot use L1 because they cannot change your app. L1 still imports, so nothing breaks.
The server install scripts and the Python panel were not touched.

## About / links
Menu → **About**: app description, Website, Telegram channel and **Developer docs** (subscription format). Set the links at build time in
`keystore.properties` or `gradle.properties`:
```
ajkWebsite=https://your-site.com
ajkTelegram=https://t.me/your_channel
```
A link that is not set is hidden.

### Subscription over HTTPS with a self-signed certificate
A server with its own certificate makes Android say "Trust anchor for certification path not found". Switch on **Allow self-signed certificate** in the
Import subscription sheet: the certificate is pinned (SHA-256) on the first download and must stay the same for every update, so a different server is refused.
### Import from clipboard
Copy a subscription URL, then **Import from clipboard** (or tap the banner, or share / open the URL in the app): it is added as a subscription straight away.

## DNS / DNS2 speed notes (TikTok, Facebook, many parallel connections)
Changes for AJKDNS / AJKDNS2 servers (client side only, the server needs no update):
* **Slow-path downlink fix** (`core/DnsStream.java`): polls older than a fixed 0.15 s-based limit were forgotten before their answer arrived,
  so the path RTT was never measured and the poll pipe never grew. Downlink collapsed once the DNS round trip passed ~0.5 s
  (29 KB/s at 600 ms RTT in the local simulation; now 140 KB/s; 33 -> 84 KB/s at 1 s). Fast paths are unchanged.
* **Fair share of the DNS path** (`DnsStream.pollGap`): every app connection is its own DNS session and each idle one kept polling
  ~3.6 times a second, so an app with 40-80 idle sockets sent 150-300 queries/s doing nothing, which resolvers/middleboxes rate-limit.
  With more than 6 sessions open, settled idle sessions now poll less often (down to once per 2 s). Sessions that just sent a request
  keep polling fast, and any data resets the cadence, so answers are not delayed (simulation: 144 -> 24 and 291 -> 48 queries/s).
* **DNS proxy timers for DNS transports** (`core/DnsProxy.java`): the 1 s "tunnel looks dead, rebuild it" timers made for WebSocket
  were rebuilding a healthy but slow DNS tunnel and dropping every lookup in flight. dns / dns2 now use looser timers.
* **HTTPS / SVCB lookups** (type 65 / 64) get an instant empty answer on dns / dns2 (like AAAA already does), saving a tunnel round trip
  per host; apps simply use the A answer. ws / xhttp behave exactly as before.


## VayDNS (`type=vaydns`)
Edit server → Transport **VAYDNS**. Needs a server running the new `ajk-server` (panel → inbound → *VayDNS*) with an NS record
`t.example.com → your server` (or point the app straight at the server IP).

| Field | Meaning |
|---|---|
| Server address / port | the VPS (default port 53) |
| Tunnel domain | the domain whose NS record points at the VPS, e.g. `t.example.com` |
| Server public key | 64 hex characters, shown in the panel inbound; also `pubkey=` in the link |
| DNS record | must match the server: `txt` (default), `null`, `cname`, `ns`, `mx`, `srv`, `a`, `aaaa`, `caa` |
| Custom DNS (optional) | queries go there instead of the VPS: `8.8.8.8`, `tls://1.1.1.1:853` (DoT) or `https://dns.google/dns-query` (DoH) |

Implementation: `core/VayDnsMsg.kt` (DNS wire), `VayKcp.kt` (KCP), `VayCrypto.kt` (Noise NK), `VayTunnel.kt` (smux, UDP / DoT / DoH links,
shared tunnel), `VayStream.java` (adapter). Security: the server key pins the server (Noise NK), so a resolver in the middle cannot read or
alter the tunnel; the AJK secret still authenticates the client. Details and the test vectors: `docs/VAYDNS.md`.

## EZ Tunnel program
`bash tools/get_eztunnel.sh` puts the official `eztunnel` 0.17.0 (arm64) into `app/src/main/jniLibs/arm64-v8a/libeztunnel.so`; GitHub Actions does it
by itself. It is AGPL-3.0 and shipped unmodified: keep the About > EZ Tunnel source link and `assets/licenses/EZTUNNEL-AGPL-3.0.txt` in the app.
Offline: put `eztunnel-linux-aarch64.tar.gz` into `third_party/`. Without the file the app works, only EZ Tunnel servers do not.
