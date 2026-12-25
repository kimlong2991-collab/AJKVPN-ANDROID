# AJK VPN – Google Play compliance guide (v1.2.0)

Package: `com.ajkvpn.kh` (verified in `app/build.gradle.kts` – the package name was **not** changed; the brief's `com.ajkvpn` was a guess).
This document maps every Play Console declaration to the source evidence. **Approval by Google Play is never guaranteed**; this is
preparation, not a legal opinion. Items marked **[YOU]** need a decision or input from the app owner.

---
## 1. What the code actually does with data (evidence)

| Data | Where it goes | Evidence in source |
|---|---|---|
| Destination host:port of every flow, DNS queries | To the selected AJK server (inside the encrypted tunnel) | `core/AjkChannel.encodeCommand`, `core/AjkClient.begin`, `core/NetStack`, `core/DnsProxy` |
| Device ID (HWID, random `AJK-XXXX-XXXX-XXXX-XXXX`) | To the AJK server with every command; to subscription URL (`x-hwid`) | `Store.newDeviceUuid`, `App.onCreate -> AjkChannel.setDevice`, `Subscriptions.fetch` |
| Device name "MANUFACTURER MODEL - Android" | To the AJK server with every command | `App.onCreate`, `AjkChannel.cleanName`/`encodeCommand` (trailer `0xEF`) |
| Device **local IP address** | To the AJK server with every command | `AjkChannel.localIp()` used by `AjkClient.begin` (trailer `0xDD`) |
| Congestion preference (BBR/CUBIC) | To the AJK server | `AjkClient.cc` |
| Android version, model, app version, device public key | To the subscription URL's host (HTTPS) | `Subscriptions.fetch` (`x-device-os*`, `x-device-model`, `x-app-version`, `x-pubkey`) |
| Connectivity test | Server connects to `1.1.1.1:443` | `AjkVpnService.runVpn -> client.probe`, `Store.ping` |
| Server list, secrets, subscription URLs, device private key | **Device only** (now Keystore-encrypted, API 23+) | `Store.kt`, `SecureStore.kt`, `allowBackup=false` + `data_extraction_rules.xml` |
| Crash stack trace | **Device only**, shown to the user after a crash | `App.kt` (`last_crash.txt`), `MainActivity.showLastCrash` |
| Clipboard text | Read in foreground to offer an import; not uploaded | `MainActivity.checkClipboard` |
| Analytics / ads / crash SDKs / accounts / billing | **None** | `app/build.gradle.kts` dependencies: recyclerview, core-ktx, constraintlayout, material, appcompat only; no `google-services`, no billing |

The app itself sends nothing to developer-operated servers. Whether *you* receive data depends on whether you also run the AJK servers / subscription panels **[YOU]**.

## 2. Data safety form

Google's rule: data is "collected" when it is transmitted off the device to you or to a third party. Because a VPN server operator receives the
items in section 1, answer according to who operates the servers:

* **A – you operate the servers and keep no logs:** Data only passes through, is not stored, and is processed ephemerally. You may declare it as
  *ephemerally processed* (not collected). Be able to prove "no logs" on the server side. Still disclose in the privacy policy (done).
* **B – you operate the servers and log anything (connection logs, device IDs, IPs):** declare it as collected.

Suggested answers (case B / conservative – **[YOU] adjust to your server reality**):

| Category > type | Collected | Shared | Purpose | Optional | Encrypted in transit |
|---|---|---|---|---|---|
| Device or other IDs > device ID (HWID) | Yes | No | App functionality (device limits), Account management N/A | No | Yes |
| App info & performance | No (no crash/diagnostic upload) | – | – | – | – |
| Web browsing > browsing history / destination addresses | Only if server logs them | No | App functionality | No | Yes |
| Location, Personal info, Financial info, Health, Messages, Photos, Contacts, Calendar, Audio, Files | No | – | – | – | – |

* "Data is encrypted in transit": **Yes** (AJK ChaCha20-Poly1305 and optional TLS; subscription downloads HTTPS-only).
* "Users can request data deletion": the app has no accounts; local data is deleted by uninstall/clear data. Operator-side deletion: **[YOU]** (policy section 8).
* Do **not** tick "no data collected" unless you are in case A and can demonstrate it.

## 3. VPN service declaration (Policy > Device and Network Abuse > VpnService)
* Core functionality: yes – a VPN client (device-level tunnel to a remote server).
* Encrypts traffic from device to tunnel endpoint: yes – AJK ChaCha20-Poly1305 (`core/ChaCha20Poly1305.java`, `core/AjkChannel.java`), and optionally TLS.
* Prominent disclosure: `Disclosure.kt > DisclosureSheet`, shown before the first connection (`MainActivity.onConnectClicked`) with an explicit "I agree" button (✕ or Back = declined); a short text with what is sent and who sees it, and "View all" for the full text in the same sheet; separate from other disclosures; enforced again in `AjkVpnService.guardsPass()` and for Always-on starts.
* Must not be used to: collect personal data without consent (see disclosure), manipulate ads or traffic of other apps for revenue, or redirect users – none of this exists in the code.
* Must document VpnService use in the store listing: put a sentence such as *"AJK VPN uses Android's VPN service to route your device's traffic through a VPN server you configure. Traffic is encrypted between your device and the server."* in the full description.
* **Risk flags to review [YOU]:** (1) the "HTTP proxy + payload" and "Host header (CDN/fronting)" options (`core/Injector.java`, `Profile.hostcdn/payload`) are carrier-bypass / domain-fronting style features; Play does not name them but reviewers may look closely – do not advertise "free internet" or bypass of carrier billing. (2) "Locked links" intentionally hide server details from the user (`Profile.lock`); keep store text honest about that. (3) Don't claim "no logs" in the listing unless true for your servers.

## 4. Foreground service declaration
* Manifest: `foregroundServiceType="specialUse"` with subtype `vpn`, permissions `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_SPECIAL_USE` (unchanged from the original; not changed because it could not be tested on Android 14/15 devices here).
* Play Console > App content > Foreground service: declare *special use*, explain "user-started VPN tunnel with persistent notification", video: tap Connect, accept disclosure, Android VPN prompt, notification with Disconnect.
* **Consider [YOU]:** AOSP documents that `systemExempted` is allowed for "active VPN apps" (permission `FOREGROUND_SERVICE_SYSTEM_EXEMPTED`) – this is the type most VPN apps use and avoids a special-use justification. Switching requires on-device testing on Android 14/15 (the system validates the type when `startForeground` is called before the tunnel is established).

## 5. Privacy policy
* Source: `docs/privacy-policy.html` (also `privacy.html` in the website archive). Host over **HTTPS** at `https://ajkvpn.de5.net/privacy.html` (GitHub Pages: Settings > Pages > *Enforce HTTPS*; verify the URL opens without a certificate warning – the site was previously reachable over plain http). **[YOU]** fill in developer name, address, support e-mail and the operator-retention statement (placeholders are in square brackets).
* In-app: About > *Privacy Policy* (`AboutSheet.kt`, URL from `BuildConfig.PRIVACY_URL` = `ajkPrivacyUrl` in `gradle.properties`), the disclosure sheet link, and About > *Data & security* (`Disclosure.kt > DataSecuritySheet`, offline summary).
* Enter the same URL in Play Console > App content > Privacy policy.

## 6. Permissions (AndroidManifest.xml)
| Permission | Needed | Evidence |
|---|---|---|
| `INTERNET` | yes | sockets, subscription fetch |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE` | yes | `AjkVpnService.showForeground` |
| `POST_NOTIFICATIONS` | yes (Android 13+; requested at start in `MainActivity.onCreate`) | VPN notification |
| `BIND_VPN_SERVICE` | service permission, user grants via system prompt | `<service android:permission=…>` |
| `ACCESS_NETWORK_STATE` | re-added in 1.2.1 – `AjkVpnService` registers a default-network callback only to notice Wi-Fi / mobile switches and rebuild the tunnels | `AjkVpnService.registerNetWatch` |

Components: only `MainActivity` is exported (launcher, `ajk://` VIEW, SEND text). `AjkVpnService` is `exported=false`. External imports (`ajk://`, shared text) now require a confirmation dialog (`MainActivity.handleIntent`).
`usesCleartextTraffic=false` + `network_security_config.xml`; the tunnel uses raw sockets and is unaffected. `allowBackup=false`, `data_extraction_rules.xml`, `backup_rules.xml`. `targetSdk 36` (Android 16) – required for new apps and updates on Google Play since August 31, 2026 (re-check the yearly deadline **[YOU]**).

## 7. Other declarations
* **Ads:** none ("My app contains no ads").
* **Target audience & content:** choose 18+ (or 13+/16+ matching the policy); not designed for children → Families policy does not apply. IARC questionnaire: utility/VPN, no violence, sexual content, gambling, user-generated content, or location sharing → expected "Everyone/3+"; answer honestly.
* **App access:** the app needs a server to demonstrate. Provide reviewers with a working `ajk://…` link (or subscription HTTPS URL) and instructions "Menu > Import from clipboard, tap the power button, accept the disclosure and the Android VPN prompt". Use a server that stays online during review **[YOU]**.
* **Account deletion:** no accounts exist → "My app does not allow users to create an account". Subscriptions in the app are third-party provider URLs, not Google Play Billing.
* **Subscriptions / payments:** the app sells nothing and has no in-app purchase flow; do not add external-payment links inside the app without reviewing the Payments policy.
* **Financial features, health, government, news:** not applicable.
* **Store listing:** don't claim "no logs", "100% anonymous" or "unblock everything"; avoid VPN-specific claims you cannot prove.

## 8. Remaining manual Play Console work
1. Privacy policy URL + finalise placeholders. 2. Data safety form. 3. VPN declaration. 4. Foreground service declaration + video. 5. App access credentials. 6. Content rating (IARC). 7. Target audience. 8. Add the Play App Signing certificate SHA-256 to `ajkTrustedSigners` (see `RELEASE_SIGNING.md`) **before** shipping or every Play install is flagged as tampered. 9. Store listing text/screenshots. 10. Closed testing requirement for new personal developer accounts (12+ testers for 14 days) if applicable.
