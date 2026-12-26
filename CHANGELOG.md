# Changelog

## 1.6.5 – UDP: SNI, one receive window
* versionCode 67, versionName 1.6.5. An SNI needs rpanel 0.7.5 on the server; without one nothing changes.
* SNI for UDP servers: in the link (`sni=`), in the server's edit window, or for all UDP servers in Settings > UDP transport (empty =
  server default). Every path then starts with a real QUIC v1 first packet whose TLS ClientHello names the SNI (`core/QuicHello.java`),
  and all other packets have the first bits of QUIC. No packet gets larger. The protocol is still AJK-UDP, not Hysteria.
* Receive window is one list again: Automatic, low (1, 2, 4 MB), 8 MB, high (16, 32, 64 MB). It is used from the first byte on.

## 1.6.4 – UDP: max and low-end receive window
* versionCode 66, versionName 1.6.4. Settings > UDP transport: RCount and TCount are replaced by two receive window settings.
* Every connection starts with the low-end window and doubles it up to the max window while the speed needs it.
  Automatic: 4 MB (1 MB on phones with little memory) up to 16 MB.
* All paths are still kept open every 20 s without traffic, by themselves.

## 1.6.3 – UDP: RCount, TCount, ports 1-65535
* versionCode 65, versionName 1.6.3. Needs rpanel 0.7.3 for RCount and for ranges of more than 2000 ports.
* Settings > UDP transport: "Receive window" is replaced by RCount and TCount (the window is always 16 MB, less on phones with little memory).
* RCount: packets the server sends in a row before a pause of about 1 ms and the next path. Automatic = the speed control alone decides.
* TCount: packets sent each time (after 20 s without traffic) to keep the mobile network's NAT open. Automatic = one on every path; before,
  only one path was kept open.
* Port range up to 1-65535. In a large range usual ports (443, 20000, 4500 ...) are among the first tried.

## 1.6.2 – UDP: "fast for 1-2 seconds, then no internet"
* versionCode 64, versionName 1.6.2. rpanel 0.7.2 is recommended; the main fix is in the app.
* 1.6.1 used up to 64 paths (4 sockets x 16 server ports) and kept opening new ones. Networks that allow a phone only a few UDP
  connections then dropped everything. Now 4 paths, proven before use; working ones are kept, a new one is tried about once a minute.
* A path counts as alive only when the server confirms what was sent on it; 300 ms without that and it is left out.
* Silence: one new source port at a time, the known paths are asked first.
* Network "changes" reported by Android that are none (also right after the VPN starts) no longer reset the measured speed.
* Sending has its own thread: a busy radio no longer holds up what comes in.
* Automatic packet size up to 1400 (was 1500).
* Emulated 60 Mbit/s link that allows 12 paths (no real phone), Mbit/s per second: 1.6.1 "25 64 11 0 0 0 0", 1.6.2 "26 69 57 57 55 58 56".

## 1.6.1 – UDP: much faster on real 4G / 5G
* versionCode 63, versionName 1.6.1. Update rpanel to 0.7.1 as well: downloads are controlled by the server.
* The speed control tells the radio's own delay jumps from a full queue. Before, it slowed itself down again and again.
* Four UDP sockets instead of one, each with its own thread that decrypts: phones give a socket only a small buffer.
* Receive window 16 MB when automatic (was 8).
* While a game or call runs and packets start to wait, it holds back; without a game speed goes first.
* Measured on an emulated 4G link with changing speed, bursts and 0.5 % loss (60/20 Mbit/s on average, no real phone), 1.6.0 -> 1.6.1:
  download 26 -> 47-49 Mbit/s, download while a game runs 16 -> 37-49, game ping during it (middle value) 84 -> 85-98 ms.

## 1.6.0 – new server type: UDP
* versionCode 62, versionName 1.6.0. Needs rpanel 0.7.0 (inbound type UDP). Other server types are unchanged.
* `core/UdpSession.java` (engine) and `core/AjkUdp.java` (sockets, ports, login): one encrypted UDP session for the whole phone. App
  connections are streams in it; games and calls go as real UDP packets, never behind a download, and twice on lossy links.
* Port hopping over the server's range with every packet; only ports that answered carry data, blocked ones are left out.
* Speed control by measured delivery rate and round trip. While a game or call runs, hardly anything waits in the queue.
* Wi-Fi <-> mobile data: the session and all connections in it go on. A restarted server is noticed at once.
* Settings > UDP transport (`UdpSheet.kt`): port hopping, upload / download limit, MTU, receive window, idle timeout, path MTU discovery,
  "Reset changes". Everything is automatic by default.
* Links: `ajk://SECRET@IP:20000?type=udp&security=none&ports=20000-20199&obfs=PASSWORD#NAME`.
* Measured on an emulated link (this app core on a computer JVM and the server's UDP code, no real phone or network), game ping alone -> during a full download:
  4G 60/20 Mbit/s, 50 ms: 51 -> 60 ms, download 57 Mbit/s. The same with 3 % loss: 51 -> 52 ms, 55 Mbit/s. 9 of 10 ports blocked, 2 % loss:
  51 -> 56 ms, 56 Mbit/s.

## 1.5.7 – Day and Night themes
* versionCode 61, versionName 1.5.7.
* Two new themes (Theme > Special themes), the same look as Day and Night on the website:
  Day: sun, drifting clouds, hot-air balloons, birds, butterflies and petals over a flower field with sugar palms and a house on stilts.
  Night: crescent moon, twinkling and shooting stars and fireflies over a lake with lit houses and a boat.
* "Moving effects" turns their motion on and off, like the holiday themes. Only the look changed, nothing in the VPN.

## 1.5.6 – switching servers, and DNS / DNS2 / VDNS that stay fast
* versionCode 60, versionName 1.5.6.
* Switching servers: the old session ends completely before the new one starts, and the old VPN interface stays until the new one is up.
  Before, both ran at the same time: apps could fall out of the VPN for a moment and hang there, and the old session could close
  connections of the new one ("connected", no internet).
* DNS / DNS2 / VDNS (UDP): queries leave from 4 ports in turn (`core/UdpPorts.java`), each port is replaced after 30-52 s or 8 MB, and all
  at once when answers go missing. App connections stay open. Before, everything used one port; networks that slow down one long UDP
  connection made it slow until airplane mode. Works with the servers as they are.
* VDNS: a silent server no longer blocks the opening of another one (up to 15 s), a network change ends a tunnel that is just being opened,
  tunnels left over from ping tests close after 15 s.
* A connection attempt that is cancelled closes its client.
* Measured on an emulated 60/20 Mbit/s link that slows each UDP port to 1.5 Mbit/s after 10 MB, before -> now: DNS2 1.2 -> 49 Mbit/s,
  VDNS 0.1 -> 29 Mbit/s. Without such a limit the speed is the same as before.
* Tests: `jvm-tests` `UdpPortsTest`.

## 1.5.5 – low ping while something downloads (4G / 5G)
* versionCode 59, versionName 1.5.5.
* Game guard (`core/GameGuard.java`): while a game or call runs, other downloads and uploads get only as much under way as the link needs,
  so the queue at the antenna / in the modem stays short. The delay is read from the game's own connection (TCP_INFO), no extra traffic.
  Starts by itself with a game's steady small UDP packets, ends 4 s after them; without a game nothing is limited. WS, HTTPUpgrade, gRPC,
  XHTTP and TCP, AJK and V2RAY; not for DNS / DNS2 / VDNS, SOCKS5 and WARP.
* Uploads keep at most 128 KB waiting in the phone (was up to 4 MB): on a weak signal ping went above 3 s and progress bars were wrong.
* Up to 8 ready connections while pages are opened (2 when quiet), and connections that are half open are used before a new one is started.
* Engine: 512 KB send queue, up to 32 KB per packet (still tested first, MTU stays 1420), larger reads from the server.
* Measured on an emulated link between two Linux network stacks (no real phone), hev-socks5-tunnel -> this version:
  4G 60/20 Mbit/s, 50 ms: game ping during a download 138 -> 64 ms, during an upload 156 -> 78 ms, web page 795 -> 534 ms.
  5G 300/60 Mbit/s, 30 ms: 80 -> 39 ms, 83 -> 46 ms, 469 -> 314 ms. The download itself is 5-20 % slower while the game runs.
* Tests: `jvm-tests` `GameGuardTest`.

## 1.5.4 – own TUN engine: libajaktun.so
* versionCode 58, versionName 1.5.4.
* hev-socks5-tunnel is replaced by our own engine in Rust (`rust/ajaktun`, `libajaktun.so`, only the standard library). It takes the raw
  IP packets of the VPN interface directly: no SOCKS5, no local port, about 60 % fewer threads. Used for all server types.
* UDP (games, calls) goes as whole datagrams and never waits behind a download. Fragments both ways; ping is answered.
* TCP: 256 KB buffers, window scaling, SACK. Downloads use packets of up to 16 KB towards the phone's own apps. The first one is a test:
  a phone that drops it stays at MTU 1420, and hotspot guests always get 1420.
* After a network change apps get a reset at once and connect again, instead of waiting on a dead connection.
* If the library does not start, the app uses `libajkcore.so`, then the Java engine, as before.
* Measured on one Linux computer (whole app core, V2RAY TCP, no real network), old -> new: ping during a download 1.7 -> 0.3 ms, new
  connection 1.6 -> 1.1 ms, DNS 0.96 -> 0.2 ms, upload 440 -> 520 MB/s, download 820 -> 660 MB/s (both far above any mobile network).
* Tests: `cd rust/ajaktun && sudo -E env "PATH=$PATH" cargo test --release -- --test-threads=1` (real TUN interface), `RecoveryTest`.

## 1.5.3 – short "Before you connect"
* versionCode 57, versionName 1.5.3.
* The notice before the first connection shows three short lines, "View all" and "I agree" on one screen, no scrolling. "View all" opens
  the full text (unchanged) in the same sheet; the buttons stay in view while it scrolls. ✕ or Back = not agreed, nothing connects.

## 1.5.2 – importing keeps the selected server
* versionCode 56, versionName 1.5.2.
* Clipboard, QR, shared link and Add server no longer select the new server: the selected / connected one stays. Only when nothing
  usable is selected (empty list, "Subscription expired") does the first new server get it.
* A subscription update keeps its servers' ids and last ping, so the selected and connected marks stay on the same server.

## 1.5.1 – internet comes back by itself, EZ Tunnel removed
* versionCode 55, versionName 1.5.1. 1.4.32 plus the changes below; EZ Tunnel (1.5.0) is removed, saved EZ servers disappear.
* Fixed "connected" without internet until the VPN was connected again:
  * one refused WebSocket upgrade (a CDN's short 502, server restart) sent the whole session to XHTTP, which a WebSocket inbound does
    not answer. XHTTP is used only after the server really answered it.
  * a DNS tunnel whose opening hung blocked every lookup for up to half a minute; it is opened anew after 6 s.
  * V2RAY servers always passed the connect check. Now every type needs a real answer from the internet.
  * connections of apps that had hung up stayed open for good (V2RAY), until the phone had no thread left and nothing new was accepted.
  * the clean-up of the last session could close the VDNS tunnel of the next one.
* Network change (Wi-Fi <-> mobile, airplane mode, new address): one guard (`core/NetGuard.java`) cuts all old sockets at once, also the
  ones just being opened, and repeats until the server really answers. A second event within 3 s was ignored before. DNS / DNS2 sockets
  of the old network are replaced too. If the new network's DNS is not ready, the last known server address is used.
* A path that dies without any event is noticed from the traffic, failing lookups or connections, and checked when the screen is turned on.
* The notification says "Restoring the internet…" when it takes longer than 4 s. Android is asked to test the VPN again afterwards, so
  apps stop saying "no internet".
* Test: `jvm-tests` `RecoveryTest` (self-contained).

## 1.4.32 – Smart connect
* versionCode 53, versionName 1.4.32.
* Settings > Smart connect (off until turned on). "Connect" (app, tile, widget, notification, Always-on VPN) tests the servers, 12 at
  a time, and takes the fastest one that works. DNS / DNS2 / VDNS servers only when nothing else works.
* The test is a web request through the server (`core/SmartPick.kt`), so a V2RAY server with an ended account does not pass.
* A server that stops working is replaced by the next fastest: when connecting fails, or while connected after 8 s without any
  answer (checked first; the VPN stays up while the others are tested, and stays when the phone itself has no internet).
* Tapping a server while connected still switches to exactly that one.

## 1.4.31 – Control Center button, one-tap fast connect
* versionCode 52, versionName 1.4.31.
* Control Center / Quick Settings tile (Android 7+): tap = connect, tap again = disconnect, shows the server. Settings > Control
  Center button > Add (Android 13+ asks by itself; 7 - 12: edit the panel and drag it up).
* Home-screen widget and a "Connect" notification for every Android version (5 and newer). The notification is on by default on
  Android 5 / 6 only; Settings > Connect button in notifications.
* Fast connect: the VPN is up at once and the server is checked while it runs; a dead server still ends in "Connection failed".
  DNS / DNS2 / VDNS servers and WARP are checked first as before.
* Fixed: the clean-up of the last connection could stop the packet engine of the next one after a quick reconnect.

## 1.4.30 – MTU 1420
* versionCode 51, versionName 1.4.30.
* VPN interface MTU 1500 -> 1420 for every engine (hev, Rust, Java) and the root hotspot; TCP segments 1460 -> 1380, DNS
  answers over UDP up to 1392 bytes. WARP keeps 1280.

## 1.4.29 – faster and steadier for every server type, game UDP
* versionCode 50, versionName 1.4.29.
* DNS with the hev engine: every lookup opened a tunnel of its own (4-5 round trips) and the "DNS cache" setting did nothing.
  Now one open tunnel per resolver, the cache works, answered lookups are hung up at once.
* Ready connections for V2RAY (ws, xhttp, grpc, httpupgrade, tcp) and AJK gRPC / HTTPUpgrade, like AJK WebSocket / XHTTP.
* Game / call UDP (`core/UdpFlow.java`): opening a tunnel or a slow one no longer holds up the app's other packets; after a
  stall, packets older than 0.4 s are dropped instead of arriving in one burst; small send buffer; AJK XHTTP opens all its upload
  connections for a game at once. A quiet game keeps its session 3 minutes (was 1). At most 128 UDP flows.
* False "network changed" resets removed: only the address the tunnels really use counts (not VoLTE / standby data /
  hotspot), and the 15 s stall check asks the server before it cuts anything.
* After a real Wi-Fi <-> mobile switch all old tunnels are closed together, not one after the other.
* TCP buffers: the fixed 4 MB is used only on phones that grant it; elsewhere the kernel tunes them (it was capped before).
* Self-signed TLS servers: TLS sessions are resumed.
* Test: `jvm-tests` `UdpFlowTest` (no server needed).

## 1.4.28 – header icons closer together
* versionCode 49, versionName 1.4.28.
* 4 dp instead of 8 dp between the ms test, QR scan and new folder buttons.

## 1.4.27 – AnajakVPN theme: normal bottom bar, header icon spacing
* versionCode 48, versionName 1.4.27.
* AnajakVPN theme: the bottom bar is the same as in the other themes (server on the left, small button on the right).
  The button keeps its glossy red / amber / green look.
* Header: 8 dp of space between the ms test, QR scan and new folder buttons (all themes).

## 1.4.26 – AnajakVPN theme, Water Festival theme
* versionCode 47, versionName 1.4.26.
* **AnajakVPN** theme: the look of the AnajakVPN app. Black sky with drifting stars (faster while connecting), glass cards,
  gold title, big glossy power button in the middle (red = off, amber = connecting, green = on) with its light on the
  background, night sheets with the screen blurred behind them (Android 12+), menu icons in their own colours, and its
  font Dangrek (Khmer + Latin, `assets/fonts/anajak.ttf`, SIL Open Font License 1.1, licence next to it). The font and the
  big button are used in this theme only.
* **Water Festival** (Bon Om Touk) theme: Royal Palace at full moon, racing boats with paddling crews, lotus floats with
  candles, fireworks, paper lanterns.
* New file `ui/NightLook.kt`; scenes in `ui/HolidayArt.kt` (kinds `NIGHT`, `WATER`). Theme sheet: "Special themes".

## 1.4.25 – Settings: Cancel / Save always visible
* versionCode 46, versionName 1.4.25.
* `sheet_settings.xml` is built like the theme sheet: the title and the Cancel / Save buttons stay in place, only the
  list of settings between them scrolls.

## 1.4.24 – root mode, VPN survives clearing the app
* versionCode 45, versionName 1.4.24.
* All phones: the VPN service is `START_STICKY` and remembers its server (`resume_id`). When the phone kills the app while
  the VPN is on, Android starts the service again and it reconnects (up to 12 tries). Disconnect, an error or another VPN
  app clears it, so nothing comes back on its own.
* Settings > **Root mode** (off by default, asks Magisk / KernelSU / APatch once):
  * Keeper: a small root loop outside the app (`files/root/keeper.sh`). If the app is killed or force-stopped while the VPN
    is on, it starts the service again after a few seconds. Ends on Disconnect, when switched off, or on uninstall.
    The app is also added to the battery-saver exceptions (undone when the switch goes off).
  * "Share VPN over hotspot" routes the guests (Wi-Fi, USB, Bluetooth) into the VPN interface: no proxy on the other
    device. Policy routing + own iptables chains `ajk_*`, guest DNS to the VPN's DNS, guest IPv6 refused, Android 12+
    fast path (BPF) removed, tethering hardware acceleration off while connected. If the VPN drops, guests have no
    internet instead of leaking. Everything is removed on disconnect.
  * Root refused: the hotspot proxy on port 10809 is used as before.
* New files: `core/RootScript.kt` (the scripts), `Root.kt`, `RootHotspot.kt`.

## 1.4.23 – holiday themes
* versionCode 44, versionName 1.4.23.
* Four new themes, each with its own colours and a living scene behind the main screen: **Christmas** (snow, pines, cabin,
  coloured lights), **New Year** (city by the river, fireworks, the coming year in gold), **Chinese New Year** (pagodas,
  lucky clouds, sky lanterns, plum flowers) and **Khmer New Year** (Angkor Wat, lotus pond, sugar palms, falling rumdul
  and champey flowers, bunting).
* `ui/HolidayArt.kt` draws everything in code (no image files): scene and garland once into bitmaps, only the moving things
  every frame. `ui/HolidayView.kt` is the first view of `activity_main.xml`; it stops when the app is not visible and
  is gone with an ordinary theme.
* Theme sheet: "Holiday themes" (2 per row, with a picture of the scene), "Moving effects" switch, then "Colours".
  Effects also stand still when the phone's animations are off. Over an own wallpaper only the garland and the moving
  things are shown.
* `Themes.onAccent`: dark text and icons on the bright gold buttons of New Year / Chinese New Year; other themes unchanged.

## 1.4.22 – connected but 0 speed on some phones
* versionCode 43, versionName 1.4.22.
* VPN interface MTU 8500 -> 1500 (hev-socks5-tunnel). Some phones / ROMs never deliver big packets on a VPN interface:
  ping and DNS (small packets) worked, pages and downloads got nothing. 1500 is what other V2Ray apps use.

## 1.4.21 – own logo removed, wallpaper kept
* versionCode 42, versionName 1.4.21.
* Theme > App logo removed (picture logo, home-screen logo shortcut, INSTALL_SHORTCUT permission). The header keeps the
  animated logo, the drawer and update window the normal icon.
* `AppLogo.cleanup` on start: deletes a saved logo picture, disables the logo shortcut (a pinned one shows greyed and
  can be removed), and switches 1.4.17 coloured icons back to the normal icon.
* Kept: wallpaper, Dim slider, Smart theme from the wallpaper's colours, 80 % cards over a wallpaper.

## 1.4.20 – home-screen logo icon asked at once
* versionCode 41, versionName 1.4.20.
* Choosing an own logo now asks the launcher right away to add a home-screen icon with it (an app can't replace its
  real launcher icon with a picture). The message has a "Settings" button to the app's settings page, because Xiaomi /
  Oppo / Vivo / Realme drop the request silently until "Home screen shortcuts" is allowed there.

## 1.4.19 – own logo in the menu drawer
* versionCode 40, versionName 1.4.19.
* Fix: the menu drawer header kept the built-in icon after choosing / removing an own logo. It now shows the same
  logo as the app header (`iv_drawer_logo`, `AppLogo.showStill`), also on start; the update window uses it too.

## 1.4.18 – own logo, see-through cards on a wallpaper
* versionCode 39, versionName 1.4.18.
* Theme > App logo replaces the 7 coloured icons: the user picks any picture (cropped to a square, EXIF rotation). It
  replaces the animated logo in the header, and "Add to home screen" pins a home-screen icon with it (pinned shortcut,
  `ui/AppLogo.kt`; Android does not allow an app to set its real launcher icon to any picture). "Remove" brings back
  the built-in logo and disables the pinned icon. The coloured icon files are deleted; their aliases stay hidden in the
  manifest and anyone who picked one in 1.4.17 is switched back to the normal icon on first start.
* With a wallpaper, cards, panels, the footer, drawer and sheets are 80 % opaque (`Themes.current` adds the alpha;
  `Themes.WALL_OPACITY`). Without a wallpaper nothing changes.
* Smart theme: the second accent colour is the picture's second colour even when it covers little of it.

## 1.4.17 – app icons, wallpaper, Smart theme
* versionCode 38, versionName 1.4.17. Built on 1.4.13: the Liquid Glass (1.4.14 / 1.4.15) and Spatial / Neumorphism
  (1.4.16) themes are gone; the original 13 themes are back. A saved theme that no longer exists falls back to Light.
* Theme > App icon: 7 home-screen icons (Blue = default, Purple, Pink, Red, Gold, Green, Silver; only the blue parts of
  the artwork are recoloured). One activity-alias per icon (`ui/AppIcons.kt`); the app screen is now `MainScreen` and
  the default icon keeps the old launcher name `.MainActivity`, so existing home-screen icons stay after the update.
* Theme > Wallpaper: the user's own picture behind the app (copied privately, scaled to the screen, EXIF rotation),
  center crop, with a "Dim" slider (theme colour over the picture, 0-80 %, default 35 %). `ui/Wallpaper.kt`.
* "Smart" theme: made from the wallpaper's colours (light or dark from its brightness, background and cards tinted
  with its main colour, accents from its two strongest colours) and shown at once when a picture is chosen; it goes
  away with the wallpaper.

## 1.4.13 – DNS / DNS2 / VDNS stay fast on long connections
* versionCode 34, versionName 1.4.13 (HTTP/3 test build 1.4.12 removed; this builds on 1.4.11).
* First install: Share VPN over hotspot is OFF, congestion control BBR v3 (the server uses BBR where it has no BBR v3).
  Updates keep the user's own settings.
* DNS / DNS2: the shared speed factor (cut when answers go missing) now heals with time. Before, a short outage pushed it
  to the minimum and light traffic never let it climb back: slow until the VPN was reconnected. Minimum raised 0.06 -> 0.15,
  steady light loss (2-8 %) no longer pins it low.
* DNS / DNS2: the remembered path RTT follows a fall quickly (a busy moment no longer leaves long timers behind); new
  sessions get a fresh UDP socket every 3 minutes (some carriers slow down one long-lived UDP flow).
* VDNS: query credits lost with dropped answers are refilled while data moves (max ~16 extra queries/s), idle poll
  back-off ceiling 10 s -> 2 s. Before, VDNS got slower the longer it stayed connected.

## 1.4.11 – WARP: connected = internet runs
* versionCode 32, versionName 1.4.11.
* With WARP on, "Connected 100%" comes when downloads run at 300 kbps. The app loads a file of at most 300 KB through WARP
  (`core/WebCheck.kt`); a slow network connects after 12 s, nothing at all in 20 s is an error.
* Connect card: new step Internet with percent and live kbps.

## 1.4.10 – faster WARP, connect animation
* versionCode 31, versionName 1.4.10.
* WARP: waiting packets go out together in one write (one XHTTP request instead of one per packet). 1500 small packets on a
  100 ms test link: XHTTP 9.7 s -> 0.24 s. The last Cloudflare address that worked is tried first.
* "Connected" only after a DNS answer came back through WARP. QUIC is refused with an ICMP answer, apps use TCP at once.
* XHTTP: small packets have short padding and up to 28 uploads on the way. XHTTP / gRPC: fewer window updates, quiet
  connections are no longer cut after 60 / 30 s.
* Card phone -> server -> Cloudflare while connecting with WARP on (`ui/RouteView.kt`).

## 1.4.9 – Cloudflare WARP
* versionCode 30, versionName 1.4.9.
* Settings > Cloudflare WARP (off at first): phone -> your server -> WARP, websites see a Cloudflare address. WireGuard in
  Kotlin (`core/WireGuard.kt`), sign-up in `Warp.kt` after shahradelahi/cloudflare-warp (MIT). MTU 1280, QUIC refused.
* Removed: Exclude Routes 0.0.0.0/31 and Include Routes 10.7.0.1/32.

## 1.4.8 – routes and hotspot sharing (like iOS)
* versionCode 29, versionName 1.4.8. VPN address is now 10.233.0.2/30 (was /32).
* Settings: Exclude Routes 0.0.0.0/31, Include Routes 10.7.0.1/32 (10.7.0.1 = this phone, hev engine), Share VPN over
  hotspot. All on at first, used from the next connect.
* Share VPN over hotspot: HTTP + SOCKS5 proxy on port 10809, only for guests of the phone's own hotspot
  (`core/ShareProxy.java`, `Hotspot.kt`). Settings shows the address to type in on the other device.

## Unreleased – same compact UI on every display size
* Large "Display size" / "Font size" phones: the app is laid out at least 360 dp wide and its font scale is limited to
  1.0 (`ui/UiScale.kt`), on every screen, sheet, menu and dialog. Normal phones keep their size.
* Header: the title and "Connected · 00:00:00" stay on one line; smaller gaps between the buttons.
* Server cards: the name is always one line in the same text size and every card has the same height, also the
  connected one with the Khmer "on" tag. More room for the name; ping, speed and the bottom bar name shrink to fit.
* Bottom sheets: the Theme sheet and group lists scroll inside, so "Done" / "Cancel" / "Move" are never pushed off the
  screen; button texts, subscription lines, theme names and the HWID shrink to fit before they wrap or are cut.
* Edit server: the Network picker is wider ("HTTPUPGRADE" was cut off).

## 1.4.7 – Google Play in-app update
* versionCode 19, versionName 1.4.7.
* Google Play version (.aab): updates with Google Play In-App Updates (`com.google.android.play:app-update` 2.1.0,
  Android 5.0+). The download runs in the background, then "Restart and install". "Later" keeps quiet for 24 hours.
  A release with inAppUpdatePriority 4 or 5 is required (Google's full-screen update).
* Website APK: still updates from `appupdate.json` (Google Play cannot update an APK it did not install).
* GitHub Actions builds the website APK and, when the signing secrets are set, the Google Play AAB.
* New update sheet for both: the ring around the app icon is the download progress, "What's new" as a list, Khmer texts.

## 1.4.6 – compact congestion picker
* versionCode 18, versionName 1.4.6.
* Settings > Congestion control is one row: the current algorithm in an accent pill with a chevron and its one-line
  description under the title. Tap it for a small themed picker (Default, BBR, BBR v2, BBR v3, CUBIC, each with a
  description, a check on the current one). The five buttons no longer overflow the screen (CUBIC was cut off).

## 1.4.5 – BBR v2 / BBR v3
* versionCode 17, versionName 1.4.5.
* Settings > Congestion control: Default, BBR, **BBR v2** (stability and congestion handling), **BBR v3** (high speed,
  lower latency), CUBIC. The choice is sent to the server (command trailer 0xCC: 3 = BBR v2, 4 = BBR v3), which sets
  it on this phone's connection. rpanel 0.3.11+ uses BBR v2 / v3 when its kernel has them (XanMod has BBR v3) and BBR
  otherwise; older servers and the AJK-VPN server fall back to their default.

## 1.4.4 – no mux, no QUIC, automatic recovery
* versionCode 16, versionName 1.4.4.
* Mux (XTCP / XUDP) removed: every app connection gets its own tunnel again (the classic way), no "Mux tunnels"
  setting. QUIC is always refused, so apps use TCP. Old saved values are ignored.
* Automatic recovery after a network change for every profile type:
  * Android's network callbacks as before (Wi-Fi <-> mobile, network back after loss, new IPv4 address);
  * new watchdog every 2 s, also on Android 5 / 6 (which have no such callback) and when a phone misses an event:
    the phone's IPv4 addresses changed -> tunnels rebuilt at once; nothing came back for 15 s while apps only
    trickled out retries -> the path is dead, tunnels rebuilt (a real upload is never cut).
  * A rebuild drops the dead connections (apps reconnect at once), refills the warm tunnels, resets the DNS / VDNS
    tunnel sockets and forgets cached server addresses.

## 1.4.3 – simpler settings
* versionCode 15, versionName 1.4.3.
* Settings: the "Mux (XTCP / XUDP)" and "QUIC through tunnel" switches are gone.
  * Mux is always on (faster connect, auto-recovery after a network change); the "Mux tunnels" choice (2 / 4 / 8)
    stays. Servers without mux are still detected and used the old way.
  * QUIC is always refused, so apps (YouTube, Chrome ...) use TCP through the tunnel, which is usually faster than
    HTTP/3 over XUDP. Values saved by older versions are ignored.
* DNS, DNS2 and VDNS keep the 1.3 engine from 1.4.2 (Java path, the 1.3 DnsStream / VayTunnel files).

## 1.4.2 – DNS / DNS2 / VDNS back to 1.3 speed
* versionCode 14, versionName 1.4.2.
* The Rust core now runs only for WebSocket and XHTTP profiles (it dials those servers itself). DNS, DNS2, VDNS, SOCKS5,
  V2RAY, gRPC and HTTPUpgrade use the Java engine exactly as in 1.3: through the Rust engine they went Rust -> loopback
  bridge -> Java, and DNS / DNS2 were slower than in 1.3.
* DnsStream.java and VayTunnel.kt are byte-for-byte the 1.3 files. (The 1.4.1 notes below describe budget changes that
  never made it into the 1.4.1 build: its DNS client was already the 1.3 one.)

## 1.4.1 – faster DNS2 and VDNS
* versionCode 13, versionName 1.4.1.
* AJKDNS2 (direct to the server, no resolver): twice the shared poll / data budgets, cwnd up to 1024 chunks, and a
  download ramps 3x faster (12 new polls per answer instead of 4). The shared loss control still backs off when the
  carrier drops packets. Needs rpanel 0.3.8 on the server for the big gain (several answers per query).
* VDNS (VayDNS): up to 128 queries in flight (was 64), 4 released per data answer (was 3).
* AJKDNS through public resolvers is unchanged: there the resolvers' rate limits set the speed.

## 1.4.0 – Rust core
* versionCode 12, versionName 1.4.0.
* New native engine `rust/ajkcore` (Rust, no outside crates) built as `libajkcore.so` for arm64-v8a, armeabi-v7a,
  x86_64 and x86 (Android 5.0+, 16 KB page aligned for Android 15+ phones).
* What runs in Rust: the TUN read / write loop, the TCP/IP stack (window scaling 256 KB, delayed ACK, 600 flows with
  LRU eviction), the UDP relay, ICMP, and the DNS proxy (cache, hedging, SERVFAIL on time-out, AAAA answered locally).
  For **WebSocket and XHTTP** servers Rust also dials the server itself: AJK channel crypto (ChaCha20-Poly1305), MUX
  with a separate game session for UDP game traffic, the warm tunnel pool, and XHTTP's parallel uploads.
* What stays in Java (reached over a loopback bridge with a random token): TLS, HTTP proxy and payload dials, and the
  DNS / DNS2 / VDNS, SOCKS5, V2RAY, gRPC and HTTPUpgrade transports. They keep their Android-specific tuning and still
  get the faster Rust packet engine. A plain socket from Java is handed to Rust by file descriptor (no copying).
* Safe fallback: if the library is missing or the Rust core fails to start, the app uses the Java engine as before.
* New files: `core/RustCore.java` (JNI), `core/RustPlane.java`, `core/CoreBridge.java`, `core/DataPlane.java`,
  `tools/build_rust_android.sh`, `.github/workflows/android-build.yml`. Proguard keeps `RustCore`'s native methods.
* Fix found while porting: a DNS cache miss could lock the DNS proxy twice (Rust only; the Java code was fine).

## In-app update (APK builds only)
* versionCode 10, versionName 1.3.2.
* At start (and from the menu: Check for update) the app reads `appupdate.json` from GitHub. A higher `versionCode`
  opens a bottom sheet with title, notes, download progress (percent and MB) and Install.
* The APK is checked before install: same package, newer versionCode, same signing key.
* Google Play bundles (`bundleRelease`) are built without it and without the install permission.

## Share a server as a QR code
* The "Share server" sheet shows a QR code (rounded dots, round app icon in the centre) with the server name, and a "Share QR image" button. It follows the Lock / UUID / expiry switches.
* New file `QrArt.kt`, `FileProvider` (`<applicationId>.qr`, only the `cache/qr` folder).

## Import by QR code
* New QR button in the main header opens the scanner directly. "Import from clipboard" (menu and empty-list button) is unchanged.
* Scanner screen: scan square, light on/off, choose image. Without camera permission the image option still works.
* A scanned code goes through the same import as the clipboard (ajk / vless / vmess links, subscription URL, `ajk://sub?url=`).
* New permission `CAMERA` (optional, asked when the scanner opens; devices without a camera can still install). Privacy policy updated: publish the new `docs/privacy-policy.html` and check the Play Console Data safety / permission answers.
* New libraries: `zxing-android-embedded` 4.3.0, `zxing:core` 3.3.0.

## Fix: subscription panel out of place after switching folder -> All
* The panel behind a subscription (`SubBoxDecoration`) is painted from the card positions, but card animations do not repaint the list: it stayed at the cascade's starting position (26 dp too high) until the list was touched. It is now repainted on every frame in which a card moved or faded.
* The panel also fades with its cards, so no empty purple box is left while the old list falls away.

## 1.3.1 – Google Play ready
* `compileSdk` / `targetSdk` 35 -> 36 (Android 16). Google Play requires API 36 for new apps and app updates since August 31, 2026. AGP 8.9.1 already supports it.
* Android 16 always draws behind the status / navigation bars (no opt-out); the main screen already handles this (`setDecorFitsSystemWindows(false)` + insets listener) and back uses `onBackPressedDispatcher` (predictive back). Check the screens on an Android 16 phone once.
* versionCode 9, versionName 1.3.1.
* Support e-mail `anajakvpn@gmail.com` (About screen, privacy policy). Release keystore SHA-256 `6D:F2:…:AD:03` checked against `keystore/ajkvpn-release.jks` and listed in `ajkTrustedSigners`; add the Google Play app-signing SHA-256 there too after the first Play upload.
* New `docs/PLAY_STORE_PUBLISH.md`: step-by-step upload with your .jks, Play App Signing and the `ajkTrustedSigners` step.

## VDNS: ping shows "Timeout" while connected (OK after disconnect)
* Cause: the VDNS tunnel is shared by every app, and both the app and the server allowed only 256 streams in it. Right after connecting all apps (TikTok, Facebook, DNS ...) reconnect at once and filled it; the server answered every further stream with FIN at once, so the latency check of the connected server ended in a second with "Timeout". Worse, when the app hit its own limit it closed the WHOLE shared tunnel ("too many streams"), dropping every connection of every app and starting over.
* Limit raised to 2048 on both sides (server: `src/vaydns/smux.rs`; app: `VaySmuxSession`). When it is full anyway, a new stream waits up to 3 s for a free slot instead of failing.
* `VayDns.open` never tears down a working tunnel any more: "too many streams" or any other error on a tunnel that is still alive is reported to that one connection only.
* Latency test of the connected server: one more try after 1.5 s before "Timeout" (a busy moment of the shared tunnel is not a dead server).
* Needs the updated server for the higher limit (with an old server the app still waits for a slot instead of breaking the tunnel).

## Server ping in the app shows the real round trip (like a speed test)
* A speed test showed ~50 ms while the server list showed 200-300 ms: the app timed the whole connection setup (TCP + TLS + WebSocket / XHTTP + AJK login + the server's own connect to 1.1.1.1 = 4-6 round trips), then took 50 % off as a rough guess.
* New `AjkClient.latency()` (used by the server list test, `Store.ping`): the server is still checked end to end first (login + it reaches the internet, so a dead server never shows a number), then the time of ONE round trip on the already open connection is shown, best of several:
  * updated server (mux): 4 PING / PONG on the open mux tunnel (`Mux.Session.rtt`), exactly phone -> server -> phone;
  * older server / SOCKS5 / V2RAY: best of 3 plain TCP connects to the server (one round trip each); VAYDNS: a second check over the already open tunnel; dns / dns2 on an older server: the check itself.
* The "measured - 50 %" correction is gone (also for the other-VPN fallback): the numbers are real now.
* Tested here with 25 ms added each way: setup + check took ~200 ms, the shown ping is 51-52 ms.
* Note: behind a CDN (ws / xhttp through Cloudflare ...) the round trip goes phone -> CDN -> VPS, and a VPS far away really has more latency than a nearby speed-test server.

## Speed + stability: mux (XTCP / XUDP), QUIC, network-change recovery, faster crypto, VDNS watchdog
**Needs the updated AJK-VPN server for mux** (older servers are detected automatically and used the old way).

* **Stuck until reconnect / airplane mode (all types).** The VPN only reacted when Android switched to *another* network, and only rebuilt the DNS tunnels; app connections stayed on sockets of the old path that are dead but fail only after minutes. Now (`AjkVpnService`):
  * a change is also the same network getting a new IPv4 address (mobile data re-attach, 4G <-> 5G, DHCP renew) and the network coming back after it was lost (airplane mode, no signal);
  * on a real change every app connection is reset at once (`NetStack.networkChanged(hard)`), mux tunnels / VayDNS / the warm pool are rebuilt, and dns / dns2 forget the RTT and loss level learned on the old path (`DnsStream.resetPath`, also on every connect). Apps reconnect immediately over the new network;
  * debounce 10 s -> 3 s, so a quick second change is no longer ignored;
  * `setUnderlyingNetworks()`: Android now knows which real network carries the VPN (correct metered / speed info, network validation for Facebook / TikTok).
* **VDNS (VayDNS) dead tunnel never detected.** The idle check ran only after a keepalive *write*, and that write blocks forever when the KCP send window is full of unacknowledged packets, which is exactly what a dead path does. So the shared tunnel stayed "alive" and every app was without internet until the VPN was reconnected. New watchdog thread (`VaySmuxSession.watchdogLoop`): no KCP packet from the server for 20 s closes the tunnel and the next connection builds a fresh one.
* **Mux (XTCP / XUDP), new.** Settings > Mux (on by default) and Mux tunnels (2 / 4 / 8, default 4). App connections (TCP) and UDP associations (DNS, games, calls, QUIC) open as streams inside a few long-lived tunnels (`core/Mux.java`) instead of one TCP + TLS + WS / XHTTP / gRPC / DNS session each:
  * a new connection starts with zero handshakes (the tunnel is warm before the first app connection);
  * per-stream flow control (1 MB window each way), so one slow app never blocks the others; new streams go to the least loaded tunnel and another tunnel opens while one has more than 6 streams, so parallel downloads use several TCP connections (100 Mbit/s+ on a good link);
  * every idle tunnel is pinged after 3 s; no answer within 8 s (25 s on dns / dns2) kills it and every stream on it fails at once, so apps reconnect right away instead of hanging;
  * works on ws, xhttp, grpc, httpupgrade, dns and dns2 (VayDNS already has its own smux; SOCKS5 / V2RAY are unchanged). An older server closes the MUX request: after two refusals the app stops asking and uses one tunnel per connection as before. If a mux tunnel cannot be opened, that one connection also falls back.
* **QUIC through tunnel, new** (Settings, off by default). On: UDP 443 (HTTP/3) is carried (XUDP over mux) instead of being refused. Off keeps the old behaviour (apps fall back to TCP at once), which is usually faster over a TCP-based tunnel. UDP relay limits raised (128 associations, 1024 queued datagrams) for QUIC bursts.
* **Crypto ceiling removed.** Every AJK transport encrypts with ChaCha20-Poly1305; the pure-Java version allocated per 64-byte block and was the CPU limit of the tunnel on a phone. `ChaCha20Poly1305` now uses the platform's native AEAD (Conscrypt / BoringSSL, Android 9+) after a self-test against the pure-Java result, else the allocation-free `FastChaPoly`. Bytes on the wire are identical (300 random vectors checked); desktop benchmark 2.0 -> 5.6-12 Gbit/s.
* Version 1.3.0 (code 8).
* Tested here: crypto equivalence, and the mux client end-to-end against a reference server (pipelined open, half close, refused target, 200 MB download, 30 MB upload echo, 24 parallel downloads over 4 tunnels, XUDP, old-server fallback, frozen-tunnel detection in ~8 s, network-change kill + new session). Not built here (no Android SDK in the sandbox): run `./gradlew assembleDebug`.

## Proxy + payload on WS + TLS
* The Proxy switch now also appears for WS + TLS. TLS starts first and the payload is sent inside it (a `CONNECT` payload still goes before TLS).
* Automatic proxy for TLS is `address:server port` (None stays `address:80`). Links: `security=tls&proxy=1`; older app versions reject these.

## Developer docs: full ajk:// link option reference
* `subscription_docs.txt` (Menu > About > developer docs) listed only lock / exp / notice / uuid. Added "AJK LINK OPTIONS": every key the parser reads (type, security, path, host, sni, insecure, hostcdn, proxy, payload, resolver, dns_type, pubkey, proto, net, lock, exp, notice, uuid), per-transport rules (ws, xhttp, grpc, httpupgrade, dns, dns2, vdns, socks5, v2ray), payload placeholders, default ports and one example per transport.
* Corrected: subscription URL must be https:// (http:// is refused); body may also hold vless:// / vmess:// lines; max 2 MB; Profile-Title max 40 chars; only expire= of Subscription-Userinfo is read; ajk://install-sub works like ajk://sub.
* Added "ENCRYPTED SUBSCRIPTION URL" (?e=<blob>, AES-256-GCM, key = SHA-256 of a server secret, AAD AJK-URL) with url_seal() / url_open() and ?e= support in the PHP example (docs/sub.php too).
* Docs only, no code change.

## Latency test shows "Timeout" while another VPN (V2Box, Happ ...) is connected
* A VPN that does not allow bypass carries every connection of this app, so the test runs through that VPN and its path to the server. `Store.ping` now (only while another VPN is on): runs at most 3 tests at the same time (a burst of new connections through a proxy VPN made many time out), gives the full end-to-end probe one 10 s try, and when that does not get through, shows the plain TCP connect time to the server (`AjkClient.tcpPing`, reachability only; skipped for the UDP types DNS / DNS2 / VAYDNS). Without another VPN, and while AJKVPN itself is connected, the test is unchanged.
* Not built here (no Android SDK in the sandbox): run `./gradlew assembleDebug`.

## Update / import while AJKVPN is connected: download THROUGH the tunnel
* The toast always said only "Server refused the connection": the real-network routes (protected socket, net0, normal) all end in a refused connection on this phone while the VPN is on, and `ErrText.clean()` replaced the whole message by that one phrase, hiding the per-route words.
* New first route when AJKVPN is connected: `ProtectedGet.getViaTunnel` opens a TCP flow to the panel through the running tunnel (`AjkVpnService.tunnel()` -> `AjkClient.openTcp`), like any other app's traffic. AJKVPN is excluded from its own tunnel, so a loopback relay joins a normal socket (TLS, hostname check, pinned self-signed mode, redirects all unchanged) to the tunnel flow. If the panel answers 403 for the VPN server's IP, the next routes (protected / real networks) are still tried; a "Server says: ..." answer still ends the search.
* `ErrText.clean`: the route words after " · " are kept, e.g. "Server refused the connection · tunnel vpn-no-route, protected refused, normal refused". New word `vpn-no-route` = the VPN server could not reach the panel.
* `ProtectedGet`: TLS / request / answer code moved into `talk()` shared by both routes.
* Not built here (no Android SDK in the sandbox): run `./gradlew assembleDebug`.

## Protected download: "Protect failed"
* The screenshot showed "Protect failed · protected error ...": `VpnService.protect()` returned false because a new `java.net.Socket()` has no file descriptor until it is bound or connected. `ProtectedGet` now binds the socket (`bind(InetSocketAddress(0))`) before `protect()`.

## Update / import while AJKVPN is connected: protected socket
* The recording showed the update ending after ~1.5 s with "Server refused the connection" on every route. New `ProtectedGet.kt`: while AJKVPN is connected the subscription is downloaded first on a socket that the running `AjkVpnService` has `protect()`ed, so it always leaves through the real network whatever the tunnel does. It looks the name up on the real network first, refuses loopback / private DNS answers, connects every public address, does TLS with hostname check (or the pinned self-signed mode), sends the same headers (x-hwid, x-pubkey ...) and follows up to 3 https redirects.
* `AjkVpnService.instance` (set in `onCreate`, cleared in `onDestroy`) gives the app access to `protect()`. The other routes (default / other real networks / normal) are still tried after it.
* When all routes fail the message lists one word per route, e.g. "Server refused the connection · protected refused, net0 refused, normal refused" (words: refused, slow, dns, bad-dns, tls, no-route, HTTP 403 ...). No host or IP is shown. The same line goes to logcat (`AJKVPN-sub`). "bad-dns" = the lookup returned a private / loopback address.
* `Subscription.kt`: shared `reply()` and `relaxedContext()` for both download paths.

## Latency test "Timeout" while another VPN (V2Box ...) is connected
* New `core/RealNet.kt`. When another VPN is the default network and AJKVPN is not connected (`foreignVpnActive()`), the server address is resolved on the real network (not through the other VPN's DNS) and the TCP socket is bound to the real wifi / mobile network first (3.5 s). If Android refuses the bind (the other VPN does not allow bypass) or it does not connect, the normal route is used as before. (`Transport.resolve`, `Transport.tcpToHost`)
* `Store.ping`: with another VPN on, the test gets 12 s instead of 6 s and one more try, because it crosses that tunnel too.
* Subscription download: when every route fails, the message ends with "· tried N routes" and the reason of each route is written to logcat (tag `AJKVPN-sub`).
* Limit: a VPN that does not allow apps to bypass it (V2Box default) carries ALL traffic of every app, so the test then measures the path through V2Box to the server. If V2Box itself cannot reach the server, the test still times out.

## Subscription import / update while AJKVPN is connected: "Server refused the connection"
* `Subscriptions.fetch` now walks a list of routes (`routes()`): the system's default real network, then every other real (non-VPN) network with internet (validated first; a dual-SIM phone has several), then the normal unbound route. Before, ONE network was picked (the first validated one, possibly the second SIM) and the only fallback was the normal route, so one refused connection ended the update.
* A refused / timed-out / reset connection moves to the next route (9 s connect timeout each when there are several); a panel answer ("Server says: ...") ends the search. When routes fail in different ways, an HTTP answer is shown in preference to a refused connection.
* AJKVPN itself is excluded from its own tunnel (`addDisallowedApplication`), so its subscription download always uses the real network.

## Update button on a subscription folder
* When a subscription folder is open, the line under the folder chips now has an **Update** button (refresh icon) next to the expiry date; it downloads the subscription again right now (same code as the long-press "Update subscription"). The icon spins and the button is disabled while it downloads; the result is shown as a toast. The bar also shows for a subscription without an expiry date ("Subscription"). `activity_main.xml` (`sub_bar`, `btn_sub_update`), `drawable/ic_refresh.xml`, `MainActivity.updateSubInfo / updateSubscriptionNow`.

## Encrypted subscription: servers cannot be deleted one by one
* A server that comes from an encrypted subscription (links ajk://L1 / L2, `Subscription.encrypted`, or a locked link) has no delete button, no "Delete" in the long-press menu and cannot be swiped away (`Store.noDelete`, `ServerRow.noDelete`, `deleteServer`). The whole subscription can still be removed from its folder / subscription list. Plain subscriptions and manual servers are unchanged.

## TLS server: host is filled from the SNI when the link has no host
* vless / vmess import (`V2ray.toAjk`): `security=tls` with an `sni` and no `host` now gets host = sni, so the edit screen shows it.
* `Profile.hostHeader()` does the same for any link already saved (TLS + SNI + empty host -> SNI), so the gRPC `:authority`, the ws / xhttp / HTTP-upgrade `Host` header use the SNI. A link that has a host keeps it; no TLS or no SNI still uses the address.

## Import subscription while another VPN (V2Box ...) is connected
* `Subscriptions.fetch`: a bare `HTTP 403` / 5xx on the real-network route is now retried once on the normal route (before, it stopped at the first 403). A panel answer that explains itself ("Server says: ...") is still final.
* `openDirect` picks the best real network (validated wifi, then validated mobile, then any real network with internet) instead of only the first validated one.
* Refusal text: the panel's long two-language message (HWID limit, "left this UUID" ...) was dropped because it was over 120 characters, so only "HTTP 403" showed. Now the first line is shown ("Server says: This config is already used on 1 other phone ..."). An HTML / empty 403 shows a hint to turn the other VPN off.
* Note: a VPN that does not allow bypass (V2Box default) forces ALL app traffic through its tunnel, so no app can reach the panel outside it. If the panel or its CDN blocks that VPN's exit IP, turn the other VPN off for the import.

## Error toasts no longer show the server host or IP
* New `ErrText.clean()` (ErrText.kt). Every VPN error goes through it in `VpnState.set`, so the toast, the "Connection failed" line and the bottom card never show a host name, domain, SNI, IPv4 / IPv6 address, port or URL. Subscription update errors use it too.
* Common causes become plain words, e.g. `Server did not answer in time (Unable to resolve host "www.example.com": No address associated with hostname)` is now `Server did not answer in time (cannot find the server, DNS lookup failed)`. Also mapped: connection refused, network unreachable, connection reset, TLS / certificate failure, timeout. Anything else has its addresses replaced by "server".


## Header logo: angry anime face when the connection fails
* New `ui/LogoMood.kt`. When the VPN goes to the error state (connect failed), the header logo stops on the eyes-open frame, turns red (300 ms blend, detail kept), shakes left-right once, a red ring glows around it and an anime anger mark (`drawable/ic_anger.xml`) pops in at the top-right corner and keeps throbbing.
* As soon as the state leaves the error (tap connect again, connected, or disconnected) the red fades out, the mark and ring disappear and the normal eye-glow loop runs again.
* The throb stops while the app is in the background and comes back on return. With animations turned off in Android settings the angry look is shown still, without motion.
* Layout: `logo_box` gets the red ring (`drawable/ring_angry.xml`) and the anger mark as overlays; the header no longer clips children so the mark can sit just outside the circle.


## Header logo: light flash removed
* The logo cross-faded the old and new frame at the same time (enter + exit fade 90 ms), so for a moment both were half transparent and the light background inside the logo ring showed through: a light flash on every frame change. Now only the old frame fades out (110 ms) on top of the new frame, which is drawn fully opaque underneath, so the picture never gets lighter. (`MainActivity`, `setEnterFadeDuration(0)` / `setExitFadeDuration(110)`.)


## Server list scroll animation + animated header logo
* **Scroll fade in / out** (`ui/ScrollMotion.kt`, new): while you scroll down or up, each card that comes into view glides in from that side (rises from below / drops from above) with a fade and a small scale-up (340 ms, ease-out). Cards leaving at the top or bottom edge fade and shrink with the finger; this part follows the scroll position, so it stays smooth on fast flings. Entering cards fade as one hardware layer. Cards owned by the waterfall / ripple are skipped (`Anim.isBusy`). With "Animator duration scale" off, only the edge fade remains.
* **Animated header logo**: the neon eye-glow GIF (1 MB, 439x390, 9 frames) is now 9 WebP frames of 144 px in `drawable-nodpi/logo_anim_*.webp` (about 79 KB total) played by `drawable/logo_anim.xml`. It runs forward then back (eyes open, glow, close) so the loop has no jump, with a 90 ms cross-fade between frames. No GIF library is needed and it works from Android 5 (minSdk 21). It runs only while the screen is visible (`onStart` / `onStop`) and shows the still eyes-open frame when animations are turned off. The drawer logo keeps the static icon.
* Not built here (no Android SDK in the sandbox): run `./gradlew assembleDebug`.


## UDP now goes through the VPN (Roblox error 279)
* `NetStack` refused every UDP packet except DNS, so game servers never answered. New `UdpRelay` carries UDP through the server's existing UDP command. QUIC (UDP 443) is still refused.

## DNS / DNS2: fewer queries with many connections
* `DnsStream`: one data answer now releases at most 4 new polls (`POLL_RAMP`); before, a tiny reply topped the session up to 16. The lookup session is not capped.
* Loopback test, 100 ms RTT: 40 sessions with small replies sent 32% fewer queries; large replies took 14-18% longer. Not built with Gradle or tested on a phone.

## VayDNS speed: ~20 Mbit/s ceiling removed (client + Rust server)
Three independent limits kept VayDNS near 20 Mbit/s while the dns / dns2 types reached 100 Mbit/s. All three are fixed.
* **CPU (Android client): `VayCrypto.kt` / new `FastChaPoly.java`.** Every 4 KB Noise message was decrypted on one thread with a Poly1305 built on `BigInteger` (an allocation plus a modular multiplication per 16 bytes) and a ChaCha20 that allocated arrays per 64-byte block. `ChaPoly` now delegates to `FastChaPoly` (26-bit-limb Poly1305, no per-block allocation). Bit-identical to RFC 8439: checked against Python `cryptography` on 1267 random vectors (lengths 0 to 5000, AAD 0 to 32 bytes, tamper rejection) plus the RFC 8439 section 2.8.2 vector; two new cases in `VayCryptoTest`. On a desktop JVM the old Poly1305 alone ran at about 285 Mbit/s, the whole new seal runs at about 2200 Mbit/s; a phone is several times slower than the desktop, which is where the old code became the bottleneck.
* **Windows (client and server).** Speed is window / RTT, and both windows were too small for a resolver path: KCP 256 packets (about 280 KB downstream) and 128 KB per smux stream. Now KCP 2048 packets downstream (1024 upstream on the client, packets are only about 120 bytes there) and 1 MB per smux stream, with the window update sent every quarter window instead of every half. Output queue 512 to 4096 and receive buffer 256 KB to 1 MB so the larger windows are not dropped and retransmitted. Files: `VayTunnel.kt`, `vaydns/mod.rs` (`KCP_WINDOW`), `vaydns/conn.rs`, `vaydns/smux.rs`.
* **Query ramp-up.** Each downstream response now releases 3 queries instead of 2 (cap 16 to 64), so a new download reaches full speed in about 3 round trips instead of 6 to 7.
* Smaller: smux frames are 4088 bytes of payload so header + payload fill exactly one Noise message (no 4096 + 8 byte split); `VayKcp.parseUna` removes acknowledged segments in one step; UDP socket buffers 4 MB receive / 1 MB send; DoH workers 8 to 16; receive buffer is compacted instead of growing.
* Wire format is unchanged: old clients work with the new server and the other way round (they just get the smaller of the two sides' windows). Deploy the server with `sudo bash deploy/update.sh`.
* Not verified here: the sandbox has no Kotlin compiler, Android SDK or Rust toolchain. The Java crypto was compiled and tested on a JVM; the Kotlin and Rust edits are constant and signature changes that still need `./gradlew assembleDebug` and `cargo build --release`.
* Upstream (phone to server) is bounded by DNS itself: a query name holds about 120 bytes of payload, so uploads need many thousands of queries per second. The server option `vay_mtu` (default 1232, max 1452) sets the response size; raise it to 1452 only where the path really passes it, since every downstream packet grows by 18 percent.

## Rust server / panel: AJK WS (src/transport.rs)
* `WSStream` rewritten: reads the socket in 64 KB blocks and cuts frames out of that buffer (one read per batch instead of 3-4 `read_exact` calls per frame) and keeps partial frames inside the stream. The old code was NOT cancellation-safe: the relay drops `chan.recv()` inside `tokio::select!`, and a frame that was half received at that moment was lost and desynchronised the WebSocket (worst under a big upload while the target also sends). No more `Vec::drain(..n)` memmove at the front on every read; empty data frames are skipped instead of looking like end of stream.
* Chunk size: checked the server send path (`AJKChannel::send` slices by `(i + MAX_PAYLOAD).min(len)`, correct) and keeps one WS frame / one socket write per batch (`ws_frame` + a single `write_all`). Nothing like the V2Conn bug exists on the server.
* Delayed ACK: `TCP_QUICKACK` was set once at accept, but Linux clears it by itself after a few ACKs. It is now re-armed after every socket read (one setsockopt per batch) on the server's client connections, so ACKs of a fast upload stay prompt.
* Tests added in `transport.rs` (`ws_tests`): every frame length class, frames split across reads, two frames in one read, a read dropped mid-frame, ping/pong and empty frames. Not run here (no Rust toolchain in the sandbox): `cargo test ws_tests`.
* Deploy: `sudo bash deploy/update.sh` rebuilds and restarts the server; no script change needed.

## V2ray upload fix (VLESS / VMess, TCP + WS + TLS)
* `V2Conn.write`: the chunk size was `minOf(len, 8192)` for every chunk instead of `min(bytes left, 8192)`. Any write above 8192 bytes (the writer merges queued upload data into batches of up to 16300) made the second chunk read past the end of the buffer, so the connection was reset. Download and small requests worked, heavy upload (speedtest, file upload) died. Fixed.
* `V2Conn.write` now sends a whole write as one TLS record / WebSocket frame (VLESS: no copy at all; VMess: chunks gathered and sent once) instead of one frame + flush per 8 KB chunk.
* `hevflow/TcpFlow`: a segment is acknowledged at once whenever the receive window is below 4 x MSS, so a delayed ACK can never hold up a sender that is waiting for window.

## TcpFlow rewritten in Kotlin, hev-socks5-tunnel style flow (no native code)
* `core/TcpFlow.java` removed. The new flow lives in its own package/folder `com.ajkvpn.kh.hevflow` (`app/src/main/java/com/ajkvpn/kh/hevflow/`): `TcpFlow.kt`, `RingBuf.kt`, `FlowHost.kt`. `NetStack` implements `FlowHost`, so the flow code never touches NetStack internals; `Pkt` is now public for it. Pure Kotlin/JVM: no JNI, no NDK, no C/C++. DNS (`DnsProxy`, `DnsStream`), VayDNS (`Vay*.kt`) and V2ray (`V2ray.kt`) are untouched; every transport still goes through `Upstream.openTcp`.
* Taken from hev's `hev-socks5-session-tcp.c`:
  * local SYN-ACK first, upstream connect behind it;
  * forward splice: the receive window re-opens only after the bytes were written upstream (`tcp_recved` after write);
  * backward splice: downstream bytes live in a circular `RingBuf` (hev ring buffer) until the app ACKs them (`tcp_sent`); segments are built straight from the ring, no memmove compaction;
  * ACK at once for PSH segments, delayed ACK for every second plain segment (flushed by the 250 ms tick);
  * PSH only on the last segment of a burst;
  * idle flow returns its buffer after 1 s (hev idle release);
  * LRU session eviction in `NetStack` (hev `max-session-count`): a full table resets the least recently used flow instead of refusing the new SYN. `NetStack.setMaxFlows(n)`, default 600.
* New: RFC 7323 window scaling (128 KB receive window when the app offers it, SYN-ACK echoes the option; peer window honoured up to 2^14 scale). Upload over a slow tunnel is no longer capped at 64 KB in flight.
* Fixed: data segments carrying an old ACK counted as duplicate ACKs, so a simultaneous up+download could trigger spurious fast retransmits. Only bare duplicate ACKs with an unchanged window count now.
* Fixed: `flows.remove(key)` could remove a newer flow that reused the same 4-tuple; now `remove(key, this)`.
* New: upstream connect timeout of 20 s per flow (`CONNECT_MS`); segments beyond our window are trimmed.
* Not ported on purpose: lwIP congestion control and out-of-order queue (the path is the local TUN, in order), GSO/jumbo offload (Android TUN has none), mapped DNS (the app's own DNS proxy stays).
* NOT compiled or run here: this sandbox has no Kotlin/Android toolchain. The edited Java was checked with javac against the new API; the files in `hevflow/` were reviewed by hand only. Expect to build with `./gradlew assembleDebug` and test real browsing, a large upload and a large download.

## V2RAY: flow none + protocol / network in the edit sheet
* Transport list now has a single **V2RAY** entry. Choosing it shows **Protocol** (VLESS / VMESS) and **Network** (TCP / WS) in the Edit server bottom sheet, with an example link for the chosen pair. Path is shown only for the WS network. Other transports are unchanged.
* VLESS **flow is always none**: a `flow=xtls-rprx-vision` in an imported link is ignored instead of rejecting the link.
* `TcpFlow.java` is kept: it is the app's userspace TCP stack (not the VLESS flow), every transport depends on it.
* Not compiled here (no Kotlin / Android toolchain).

## Upload speed round 4 (BDP / buffers / frame path)
* `Transport.tcpTo`: TCP send and receive buffers requested at 4 MB BEFORE connect (new `SOCK_BUF`), so a 300-700 ms path is not capped by the default send buffer. The kernel clamps it to its maximum.
* `WsStream.frame`: masking 4 bytes per step (was a per-byte `& 3`).
* Server `transport.rs`: WS receive unmasks in place (4 bytes per step), no second allocation per frame, and an empty buffer takes the frame without copying.
* `deploy/lib.sh`: `tcp_no_metrics_save = 1` so a new connection does not inherit the ssthresh of an earlier lossy one (BBR, fq, 16 MB tcp_rmem/wmem, NODELAY were already there).
* Deliberately NOT changed: server-side SO_RCVBUF/SO_SNDBUF (would switch off kernel autotuning, which already reaches 16 MB), TUN MTU (the app terminates TCP in `TcpFlow`, nothing is forwarded, so no fragmentation), JNI / ring buffer (there is no JNI: the core is Java), parallel WS striping (needs a wire change, see notes).
* Checked: core Java compiles, WS frame masking round-trips for 0..70000 bytes, Rust unmask logic tested standalone. The Rust crate and the Android app were NOT built here (no crates / no network).

## Upload speed round 3 (high latency 300-700 ms)
* `DnsStream` (AJKDNS / AJKDNS2): the first-flight timers were fixed guesses (tail probe 0.35 s, RTO 0.5 s). On a 300-700 ms path they fired BEFORE the first
  answer could arrive, resent the whole flight and cut the window to 16 / ssthresh ~19, so every new connection (each photo upload) crawled in congestion
  avoidance. Now: timers come from the measured RTT, else the RTT remembered from earlier sessions (`G_RTT`), else a safe 1.2 s / 0.9 s; an RTO before any
  RTT sample no longer shrinks the window; a new session on a long path starts with a bigger window (up to 96 chunks); `RTO_MAX` 2 s -> 3 s.
* `XhttpStream`: after 24 KB written (a real upload) the other 3 upload connections are opened at once. Before, each opened one by one only when data
  was already waiting, and each needs TCP + TLS (2-3 round trips). No server update needed.
* Not changed: WS uses one TCP connection per flow, so its speed is the phone's own TCP slow start over that RTT; nothing in the app can raise it.
* Core Java compiled; `XhttpUploadTest` passes (4 MB, 4 conns, bytes identical, in order). DNS changes are NOT run (the jvm DNS tests need the old Python server);
  Android app not built here. Test on a real 300-700 ms link.

## Upload speed round 2 (XHTTP, all transports' app uploads)
* `XhttpStream`: the uplink used ONE connection doing "POST, wait for the answer, POST ..." (speed = POST size / round trip, so a photo or video
  upload crawled while a multi-connection speed test looked fast). It now uses up to 4 upload connections in parallel (extra ones open only when data
  is waiting). The server already reorders POSTs by sequence number, so **no server update is needed**. Simulated 150 ms round trip, 4 MB upload:
  2.8 s -> 0.95 s, bytes identical and in order (`jvm-tests/.../XhttpUploadTest.java`).
* `TcpFlow`: the window update to the app is sent after 8 KB drained (was 16 KB, but upstream writes are 16300 bytes, so the app waited for a
  second write before it was allowed to send again).
* Not changed: AJKDNS / AJKDNS2 / VDNS upload is limited by how many bytes fit in a DNS query; it is slower than WS / XHTTP by design.
* Not tested on a real carrier / CDN; Android app not built here (only the core Java was compiled).

## Upload speed (WS / XHTTP) and VDNS name
* `TcpFlow`: upload data already queued is merged into writes of up to 16300 bytes (before: one encrypted frame per ~1460-byte packet). No added delay.
* `XhttpStream`: uplink queue is bounded by bytes (512 KB) instead of 32 items; POST bodies stay at or below 256 KB.
* App shows the VayDNS transport as **VDNS**. Links still use `type=vaydns` (server unchanged); `type=vdns` is also accepted on import.

## Unreleased - VayDNS transport (`type=vaydns`)
### Added
- **VayDNS transport**: the VayDNS tunnel (DNS -> KCP -> Noise NK -> smux) ported from Go to **Kotlin** (`core/Vay*.kt`). The whole phone shares one
  tunnel session; each AJK connection is one smux stream inside it (no per-connection DNS session). Server side is the Rust `ajk-server`
  (`src/vaydns/`), the panel has a matching *VayDNS* inbound with key generation.
  - Edit server -> Transport **VAYDNS**: *Tunnel domain*, *Server public key* (64 hex, from the panel / link), *DNS record*
    (txt, null, cname, ns, mx, srv, a, aaaa, caa), optional *Custom DNS* = `host[:port]` (UDP), `tls://host[:853]` (DoT) or `https://host/dns-query` (DoH).
  - Link: `ajk://SECRET@IP:53?type=vaydns&security=none&host=t.example.com&pubkey=<hex>&dns_type=txt[&resolver=...]#name`.
  - Pure-Kotlin X25519 / BLAKE2s / ChaCha20-Poly1305 (minSdk 21 has none of them), checked against reference libraries; unit tests in
    `app/src/test/.../VayCryptoTest.kt` (known-answer vectors + KCP under 15 % loss).
- `Profile`: `TYPE_VAYDNS`, `pubkey`, `isVayDns()`, `normVayType()`; `core/VayStream.java` adapts an smux stream to `Stream`.
- Network change / disconnect drops the shared VayDNS tunnel (`AjkClient.resetConnections` / `shutdown`).
### Speed / stability pass (VayDNS)
- **No more head-of-line blocking on the shared tunnel**: smux window 1 MB -> 128 KB and frames 32 KB -> 4 KB, so a big download no longer queues
  seconds of data ahead of small requests and pings (this was the "ping fine, timeout when connected" symptom).
- **Server holds up to 8 queries per client** (was 1), so downstream bursts leave in parallel instead of one response per round trip.
- **Client sends 3x more upstream per query** (query name length 101 -> 253) and ramps the queries in flight faster (2 polls per data answer).
- **Tunnel idle timeout 10 s -> 30 s** on both sides: one short stall no longer drops every connection and forces a new handshake.
- Same values on the Rust side (`src/vaydns/`); the server and the app must both be updated.

### Not included from upstream VayDNS
- `-dnstt-compat` wire mode, per-query random source ports, uTLS fingerprints, rate limiting (`-rps`); one shared UDP socket is used.

## Unreleased - faster start: the app opens first, the server list loads after
### Changed
- **Server list no longer blocks start-up** (`Store`, `App`, `MainActivity`): the Keystore decrypt and the parsing of every saved link now run on a
  background thread (`Store.loadAsync()` from `App.onCreate`). The first screen shows at once with "Loading servers..." and the servers drop in
  as soon as they are ready. `Store.servers / groups / subs` still work anywhere: if something reads them before the load is done it simply waits.
- **Subscription auto-update runs after the list is on screen** (1.5 s later) instead of during start-up, so a hourly update no longer competes with the first frame.
- The clipboard check and a link opened from another app wait for the list too (no "no servers" flash, no import into a half-loaded list).
- `Store.save()` never runs before the load is finished, so an early save can not overwrite saved servers.

## 1.2.1 (versionCode 7) - long-session speed fix (WS / XHTTP / AJKDNS / AJKDNS2) + new logo
Wire format, links and UI are unchanged.

### Fixed - slow speed / high ms after being connected for a long time
- **DNS 1 / DNS 2 tunnels self-heal** (`core/DnsProxy.java`): a DNS tunnel that died silently (NAT, CDN or server idle timeout, network change)
  used to stall every lookup until the OS gave up. Now: a tiny probe query detects a dead tunnel in ~1-2 s and rebuilds it, a lookup that gets no
  answer is retried once, a slow resolver is **hedged to the other one** (DNS 1 slow -> DNS 2 is asked too, first answer wins, shown as coming from DNS 1),
  and an idle tunnel sends a keepalive every 25 s.
- **Network switch handling** (`AjkVpnService`, `NetStack.networkChanged`, `AjkClient.resetConnections`): on Wi-Fi <-> mobile data the DNS tunnels, pooled
  connections and cached server addresses are rebuilt and stuck app connections are reset so apps reconnect immediately (API 24+, needs `ACCESS_NETWORK_STATE`).
- **WS + XHTTP pre-warmed connections stay warm** (`AjkClient`): the pool was only refilled when a flow took one, so after a few idle seconds every new
  connection paid full TCP+TLS+upgrade. A keeper now replaces them before they expire while the VPN is in use (3 ready connections, 9 s TTL).
  **XHTTP now has a warm pool too** (it had none: every flow opened 2 fresh TLS connections).
- **Server address handling** (`Transport`): the last working server IP is tried first (a dead first address cost 4 s on every connection); an expired
  address-cache entry is refreshed in the background instead of blocking the connection.
- **XHTTP**: uplink read timeout 60 s -> 20 s so a dead path is reported quickly instead of hanging for a minute.
- **AJKDNS / AJKDNS2 transport** (`DnsStream`): idle polling backs off (50 ms -> up to 500 ms) so many idle connections no longer flood the resolver
  (rate-limiting made sessions slower over time); activity snaps it back instantly. Receive buffer no longer stays burst-sized.

### Fixed - AJKDNS / AJKDNS2 fast but unstable (`core/DnsStream.java`)
- Gentler start: initial window 48 -> 24 packets, send burst 48 -> 32, initial polls 24 -> 16; ceilings 1024 -> 512 in flight and 1536 -> 1024 polls.
  The ramp-up is still exponential, but a burst no longer trips resolver rate limits (which caused the loss -> resend storms -> drops).
- Timers no longer fire on normal jitter of a recursive-resolver path: RTO min 100 -> 200 ms (start 300 -> 500, max 1.5 -> 2 s),
  tail-loss probe now 2 x RTT + 4 x variance (was 2 x RTT + 8 ms) - fewer spurious resends.
- Loss reaction is quicker (cut at >3% loss over 12 packets, was >4% over 20).
- A chunk that hits the retry limit no longer kills the stream while the peer still answers; it is fatal only after 20 s of silence.
- Network-switch reset is rate-limited to once per 10 s.

### Changed
- New logo / launcher icon (adaptive, round and in-app).
- First-install default DNS is `8.8.8.8` + `1.1.1.1` (two independent providers, so DNS 2 is a real fallback). Existing settings are kept.
- Added permission `ACCESS_NETWORK_STATE` (normal permission, used only to notice network switches).
- Tests: `jvm-tests/.../DnsHealthTest.java` (dead tunnel, hedging, network change; needs no server).

## 1.2.0 (versionCode 6) – Google Play compliance & security update
Package name, branding, UI, protocols (WS / XHTTP / AJKDNS / AJKDNS2, none/TLS, HTTP proxy + payload, SOCKS5, locked links L1/L2) and the wire format are **unchanged**.

### Added
- **VPN prominent disclosure + consent** (`Disclosure.kt`): shown once before the first connection; "I agree and continue" / "Decline"; VPN permission is requested only afterwards. Re-readable from About > VPN data disclosure.
- **Privacy Policy** (`docs/privacy-policy.html`, also `privacy.html` for the website) and in-app links (About > Privacy Policy, disclosure sheet). About > **Data & security** summary, **Contact & support**, shortcut to Android VPN settings (Always-on VPN / kill switch).
- **Keystore-encrypted storage** (`SecureStore.kt`): server list (contains secrets), subscription URLs and the device private key are AES-256-GCM encrypted with a non-exportable Android Keystore key (API 23+); old plaintext values migrate automatically.
- **Certificate pinning for self-signed servers** (`core/TlsPins.java`).
- Service-side guards (`AjkVpnService.guardsPass`): no start without recorded consent and granted VPN permission; Always-on VPN starts from the system are supported under the same rules.
- `network_security_config.xml`, `data_extraction_rules.xml`, `backup_rules.xml`.
- Build properties `ajkPrivacyUrl`, `ajkSupportEmail`, `ajkTrustedSigners`; signing via `AJK_KEYSTORE_*` environment variables.
- Docs: `GOOGLE_PLAY_COMPLIANCE.md`, `RELEASE_SIGNING.md`, `SECURITY_AUDIT.md`, `BUILD_AND_TEST_REPORT.md`. JVM test `SecurityTest`.

### Changed
- **TLS:** "Allow self-signed certificate" no longer accepts *any* certificate on every connection (`Transport.insecureFactory` removed). The leaf certificate is pinned (SHA-256) on first use per host:port and a different one is refused. Editing/deleting a server resets its pin.
- **Subscriptions must be `https://`** (plain `http://` is refused; cleartext traffic disabled app-wide).
- **Imports from other apps** (`ajk://` links, shared text) now require a confirmation dialog instead of being added silently.
- **Integrity check** accepts several signing certificates (`ajkTrustedSigners`) so Play App Signing installs are not flagged as tampered.
- Website URL default is now `https://ajkvpn.de5.net`; About text no longer claims "no logs kept" (a local crash report exists).
- Removed unused permission `ACCESS_NETWORK_STATE`.
- Notification channel name moved to a string resource.
- `.gitignore` extended (keystores, credentials, IDE/Gradle caches).

### Removed from the source archive
- `keystore/ajkvpn-release.jks`, `keystore.properties`, `.gradle/`, `.kotlin/`, `.androidide/` (see `docs/RELEASE_SIGNING.md`).
