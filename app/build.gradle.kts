import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Properties

plugins {
    id("com.android.application")
    id("kotlin-android")
}

// Release signing credentials are NEVER stored in the project. They come from, in this order:
//   1. environment variables  AJK_KEYSTORE_FILE / AJK_KEYSTORE_PASSWORD / AJK_KEY_ALIAS / AJK_KEY_PASSWORD  (CI, recommended)
//   2. keystore.properties (project root, git-ignored): storeFile, storePassword, keyAlias, keyPassword
// See docs/RELEASE_SIGNING.md. Without either, the release build is produced unsigned.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun signingValue(env: String, prop: String): String? =
    (System.getenv(env)?.takeIf { it.isNotBlank() }) ?: keystoreProps.getProperty(prop)
val releaseStoreFile = signingValue("AJK_KEYSTORE_FILE", "storeFile")
val hasReleaseSigning = releaseStoreFile != null

// ---- Developer-customisable lock-link encryption --------------------------------------------------------
// Set your own values in keystore.properties (git-ignored) or gradle.properties:
//   ajkLockKey=<long random secret phrase>     AES-256 key for locked links (ajk://L1.…) is derived from it
//   ajkLockAad=<any text>                      extra text every locked link is bound to (optional)
//   ajkLockLegacy=true|false                   true (default) = still accept locked links made with the old built-in key
// Nothing set = the old built-in key, so existing locked links keep working.
fun lockCfg(name: String, def: String): String =
    (keystoreProps.getProperty(name) ?: (project.findProperty(name) as String?) ?: def).trim()
// ---- Release certificate SHA-256, read straight from the signing keystore at build time -------------------
// No need to paste it anywhere. It is stored XOR-masked with a random per-build key (not a plain greppable string).
fun releaseCertSha256(): ByteArray? {
    if (!hasReleaseSigning) return null
    return try {
        val pw = (signingValue("AJK_KEYSTORE_PASSWORD", "storePassword") ?: return null).toCharArray()
        val ks = KeyStore.getInstance(file(releaseStoreFile!!), pw)
        val cert = ks.getCertificate(signingValue("AJK_KEY_ALIAS", "keyAlias") ?: return null) ?: return null
        MessageDigest.getInstance("SHA-256").digest(cert.encoded)
    } catch (e: Exception) { logger.warn("Could not read release certificate: ${e.message}"); null }
}
fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
val relSha: ByteArray? = releaseCertSha256()
val signMask = ByteArray(32).also { SecureRandom().nextBytes(it) }
val signBlob = relSha?.let { h -> ByteArray(32) { i -> (h[i].toInt() xor signMask[i].toInt()).toByte() } }
fun jstr(v: String) = "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

// ---- In-app update ----------------------------------------------------------------------------------------
// Bundle builds (.aab, what Play takes) update through Google Play In-App Updates (PlayUpdate.kt).
// APK builds (website) read appupdate.json on GitHub and install the APK (AppUpdate.kt): Google Play forbids that in
// its apps, and cannot update an APK it did not install.
// Force it with -PajkPlayStore=true (Google Play) or -PajkPlayStore=false (appupdate.json).
val playBuild = (project.findProperty("ajkPlayStore") as String?)?.toBoolean()
    ?: gradle.startParameter.taskNames.any { it.substringAfterLast(':').startsWith("bundle") }

android {
    namespace = "com.ajkvpn.kh"
    compileSdk = 36
    
    
    defaultConfig {
        applicationId = "com.ajkvpn.kh"
        minSdk = 21
        targetSdk = 36
        versionCode = 33
        versionName = "1.4.12"

        buildConfigField("boolean", "SELF_UPDATE", (!playBuild).toString())
        buildConfigField("String", "UPDATE_URL", jstr(lockCfg("ajkUpdateUrl",
            "https://raw.githubusercontent.com/anajakvpn-cloud/AJKVPN/refs/heads/main/appupdate.json")))
        buildConfigField("String", "WEBSITE_URL", jstr(lockCfg("ajkWebsite", "")))
        buildConfigField("String", "PRIVACY_URL", jstr(lockCfg("ajkPrivacyUrl", "https://ajkvpn.de5.net/privacy.html")))
        buildConfigField("String", "SUPPORT_EMAIL", jstr(lockCfg("ajkSupportEmail", "")))
        // extra accepted app-signing certificates (SHA-256, comma separated) - add the Google Play App Signing certificate here
        buildConfigField("String", "EXTRA_TRUSTED_SIGNERS", jstr(lockCfg("ajkTrustedSigners", "")))
        buildConfigField("String", "SIGN_MASK", jstr(if (signBlob != null) hex(signMask) else ""))
        buildConfigField("String", "SIGN_BLOB", jstr(if (signBlob != null) hex(signBlob) else ""))
        buildConfigField("String", "TELEGRAM_URL", jstr(lockCfg("ajkTelegram", "")))
        buildConfigField("String", "LOCK_KEY", jstr(lockCfg("ajkLockKey", "")))
        buildConfigField("String", "LOCK_AAD", jstr(lockCfg("ajkLockAad", "")))
        buildConfigField("boolean", "LOCK_ACCEPT_LEGACY", lockCfg("ajkLockLegacy", "true").lowercase().let { if (it == "false") "false" else "true" })
        
        vectorDrawables { 
            useSupportLibrary = true
        }
        
    }
    
    // only builds with the updater ask for the "install apps" permission
    if (!playBuild) {
        sourceSets.getByName("debug").manifest.srcFile("src/updater/AndroidManifest.xml")
        sourceSets.getByName("release").manifest.srcFile("src/updater/AndroidManifest.xml")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                // a relative storeFile is resolved against the app/ module directory (e.g. ../keystore/release.jks)
                storeFile = file(releaseStoreFile!!)
                storePassword = signingValue("AJK_KEYSTORE_PASSWORD", "storePassword")
                keyAlias = signingValue("AJK_KEY_ALIAS", "keyAlias")
                keyPassword = signingValue("AJK_KEY_PASSWORD", "keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasReleaseSigning) signingConfig = signingConfigs.getByName("release")
        }
    }
    
    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
    
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.fromTarget("17"))
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.core:core-ktx:1.13.1")

    implementation("androidx.constraintlayout:constraintlayout:2.2.1")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.appcompat:appcompat:1.7.1")

    // Google Play In-App Updates (Android 5.0+)
    implementation("com.google.android.play:app-update:2.1.0")

    // QR scanner. zxing core stays on 3.3.0: newer versions need Android 7+ (minSdk here is 21).
    implementation("com.journeyapps:zxing-android-embedded:4.3.0") { isTransitive = false }
    implementation("com.google.zxing:core:3.3.0")

    // HTTP/3 (QUIC) for XHTTP links with alpn=h3: Cronet from Google Play services (Chrome's QUIC stack, loaded from
    // Play services at run time, so the APK grows by ~100 KB only). Without Play services the app uses TCP as before.
    implementation("org.chromium.net:cronet-api:119.6045.31")
    implementation("com.google.android.gms:play-services-cronet:18.1.0")
}
