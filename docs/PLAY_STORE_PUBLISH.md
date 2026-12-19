# Publish AJK VPN on Google Play (with your .jks)

## 0. Before the first upload
* `targetSdk = 36` (done in 1.3.1) – Play rejects new apps / updates below API 36 since Aug 31, 2026.
* Back up `keystore/ajkvpn-release.jks` + `keystore.properties` (passwords) in 2 safe places. Never commit them to GitHub.

## 1. Build the signed bundle (.aab)
```
./gradlew clean bundleRelease
```
Output: `app/build/outputs/bundle/release/app-release.aab` (signed with `keystore/ajkvpn-release.jks` via `keystore.properties`).
Check: `keytool -printcert -jarfile app/build/outputs/bundle/release/app-release.aab` must show your certificate.
Raise `versionCode` in `app/build.gradle.kts` for every new upload.

## 2. Play Console
1. play.google.com/console – developer account (one-time fee, identity verification).
2. Create app – package `com.ajkvpn.kh` (cannot be changed later).
3. App content (answers in `GOOGLE_PLAY_COMPLIANCE.md`): privacy policy `https://ajkvpn.de5.net/privacy.html`, Data safety,
   VpnService declaration, Foreground service (special use + short video), Ads = none, content rating, target audience 18+.
4. Store listing: say that the app uses Android's VPN service and encrypts traffic to the server. Do not write "free internet".

## 3. First upload = Internal testing (needed for the signature check)
Play installs are signed with GOOGLE's app-signing key, not your .jks (your .jks = upload key). `Integrity.kt` would
then report "App signature could not be verified". So:
1. Test and release > Internal testing > Create release > upload the .aab, accept Play App Signing (default).
2. Test and release > App integrity > App signing > copy **SHA-256 certificate fingerprint of the App signing key**.
3. `gradle.properties`: `ajkTrustedSigners=AA:BB:...` (comma separated if several).
4. Server panel > Settings > App SHA256 check: add the same SHA-256 (keep your own .jks hash too).
5. versionCode +1, `./gradlew bundleRelease`, upload again, install from the internal test link, connect = OK.

## 4. Closed testing -> Production
New personal developer accounts must run a closed test (12 testers, 14 days) before they can apply for Production.
Organization accounts can go to Production directly. Then: Production > Create release > upload > roll out.

## 5. In-app update (Google Play)
`bundleRelease` builds the version that updates through Google Play; `assembleRelease` builds the website APK
(appupdate.json). To put the Google Play updater into an APK: `./gradlew assembleRelease -PajkPlayStore=true`.

Test it:
1. Upload 1.4.7 (versionCode 19) to Internal testing and install it on a phone **from the Play test link**.
2. Raise `versionCode` to 20, upload that too, wait until the Play Store shows "Update" for the app.
3. Open the app: the update sheet comes after about 3 seconds (or menu > Check for update).
An APK installed by hand never gets an answer from Google Play; "Check for update" then opens the store page.

Required update: set `inAppUpdatePriority` to 4 or 5 for the release with the Google Play Developer API (the Play
Console website has no field for it).
