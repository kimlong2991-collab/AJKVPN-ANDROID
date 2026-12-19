# Build and test report – v1.2.0

Environment used for this update: Linux container, JDK only, **no Android SDK, no Gradle, no network access**.

## Executed and passed (JVM, pure-Java `core/` package)
| Check | Command | Result |
|---|---|---|
| Compile all `core/*.java` (incl. new `TlsPins`, changed `Transport`) | `java -m jdk.compiler/com.sun.tools.javac.Main -d out app/src/main/java/com/ajkvpn/kh/core/*.java jvm-tests/src/.../SecurityTest.java …` | OK, no errors |
| `SecurityTest` (new): frame tamper/nonce rejection, TOFU pin accept / reject changed / per-host / forget / empty chain | `java -cp out com.ajkvpn.kh.core.SecurityTest` | 9 of 9 PASS |
| `CryptoTest`: own ChaCha20-Poly1305 vs JDK, 3000 vectors + tamper | `java -cp out com.ajkvpn.kh.core.CryptoTest` | OK |
| `RoutesTest` | `java -cp out com.ajkvpn.kh.core.RoutesTest` | OK |
| XML well-formedness of `AndroidManifest.xml` and `res/xml/*.xml` | Python `xml.dom.minidom` | OK (well-formed only – not validated by aapt) |

## NOT executed (could not be, in this environment) – please run on your machine
* Kotlin compilation of all app code, `assembleDebug`, `assembleRelease`, `bundleRelease`, `lint`, R8/ProGuard.
  The Kotlin changes (`SecureStore.kt`, `Disclosure.kt`, edits in `Store.kt`, `AjkVpnService.kt`, `MainActivity.kt`, `AboutSheet.kt`, `Sheets.kt`, `Subscription.kt`, `Integrity.kt`) were written against the existing code patterns and reviewed by hand, but **have not been compiled**. Expect to possibly fix small compile errors.
* On-device tests: connect/disconnect, DNS, IPv4/IPv6, network switching, background operation, notification, disclosure flow, Always-on VPN, upgrade migration of stored data, Android 13/14/15 behaviour, duplicate service instances.
* `jvm-tests` that need the Python AJK server (`E2E`, `ProxyTest`, …) were not run.

## Commands for you
```
./gradlew clean assembleDebug lint            # debug APK + lint
export AJK_KEYSTORE_FILE=… AJK_KEYSTORE_PASSWORD=… AJK_KEY_ALIAS=… AJK_KEY_PASSWORD=…   # see docs/RELEASE_SIGNING.md
./gradlew assembleRelease                     # app/build/outputs/apk/release/
./gradlew bundleRelease                       # app/build/outputs/bundle/release/app-release.aab  (upload to Play)
# core unit tests (no Android needed):
mkdir -p /tmp/out && java -m jdk.compiler/com.sun.tools.javac.Main -d /tmp/out app/src/main/java/com/ajkvpn/kh/core/*.java jvm-tests/src/com/ajkvpn/kh/core/{SecurityTest,CryptoTest,RoutesTest}.java
java -cp /tmp/out com.ajkvpn.kh.core.SecurityTest
```

## Manual test checklist (device)
1. Fresh install → tap power → disclosure appears → Decline → nothing connects. Tap again → Agree → Android VPN prompt → connects; notification with Disconnect.
2. Force-stop and reopen: disclosure is not shown again. About > VPN data disclosure shows it on demand.
3. Upgrade from 1.1.0 over an existing install: servers/subscriptions/HWID preserved; `Settings > Apps > Storage` shows prefs now start with `enc1:` (needs root/adb run-as).
4. Self-signed TLS server: connects first time; replace the server's certificate → connection refused with "certificate changed"; edit+save server → works and pins the new one.
5. `http://` subscription URL is rejected; `https://` works.
6. Share an `ajk://` link from another app → confirmation dialog appears before import.
7. Wi-Fi ↔ mobile switch while connected; airplane mode on/off; Always-on VPN with "Block connections without VPN".
8. Play-signed build: check VPN is not refused (needs `ajkTrustedSigners`).
