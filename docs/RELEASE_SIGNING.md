# Secure release signing

The distributed source archive **no longer contains** `keystore/ajkvpn-release.jks` or `keystore.properties`.
Keep them outside the project (password manager / encrypted backup). **Do not delete your only copy** – the signing
identity cannot be recreated. If the old archive (with the keystore and its passwords) was shared with anyone you
do not fully trust, treat the key as exposed: with Play App Signing you can ask Google to reset the *upload* key.

## 1. Local build (keystore.properties, git-ignored)
Create `keystore.properties` in the project root (never commit it – `.gitignore` already excludes it):
```
storeFile=/absolute/path/to/ajkvpn-release.jks      # relative paths are resolved against app/
storePassword=...
keyAlias=...
keyPassword=...
```

## 2. CI / safest: environment variables (take precedence over the file)
```
export AJK_KEYSTORE_FILE=/secure/path/ajkvpn-release.jks
export AJK_KEYSTORE_PASSWORD=...
export AJK_KEY_ALIAS=...
export AJK_KEY_PASSWORD=...
./gradlew assembleRelease bundleRelease
```
Without any of these the release build is produced **unsigned** (it will not install).

## 3. Google Play App Signing and the integrity check  (IMPORTANT)
Play distributes apps signed with Google's *app signing key*, not your upload key. `Integrity.kt` compares the installed
signing certificate with a hash and blocks the VPN when it differs. Therefore, after the first upload:
1. Play Console > Test and release > App integrity > App signing: copy the **SHA-256 certificate fingerprint of the app signing key**.
2. Put it into `gradle.properties` (or `keystore.properties`): `ajkTrustedSigners=AA:BB:...` (comma separated for several).
3. Rebuild and upload. Without this step every Play-installed copy would show "App signature could not be verified".

## 4. Checks
```
keytool -list -v -keystore ajkvpn-release.jks            # fingerprints of your upload key
apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk
```
