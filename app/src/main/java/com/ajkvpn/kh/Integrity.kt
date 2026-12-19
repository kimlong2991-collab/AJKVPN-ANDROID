package com.ajkvpn.kh

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import android.os.Debug
import java.security.MessageDigest

/**
 * Lightweight tamper / repackaging detector.
 *
 * Every APK is signed, and re-signing it is unavoidable once someone decompiles it, edits the
 * code (by hand or with an AI tool) and rebuilds it — they cannot reproduce your original
 * signature without your keystore. So instead of trying to detect *how* the app was changed,
 * this checks the one thing that always changes when it was: the signing certificate.
 *
 * HOW TO ENABLE IT FOR REAL:
 *  1. Build and sign a release APK/AAB once with your real release keystore.
 *  2. Install it on a device (or `./gradlew signingReport`) and read the SHA-256 this prints to
 *     Logcat under tag "AJK-Integrity" (it logs "signer hash: ..." once, in every build, so you
 *     can grab it even before you've filled in [RELEASE_SHA256]).
 *  3. Nothing to paste: the hash is taken from your release keystore automatically at build time.
 *     Any APK carrying a different signature (any repackaged / resigned copy) is flagged as [tampered].
 *
 * Until [RELEASE_SHA256] is filled in this is a no-op (it only logs), so it never blocks your
 * own debug builds or a fresh checkout. It also always no-ops on debug builds.
 */
object Integrity {

    /**
     * Release-signing certificate SHA-256, filled in automatically at build time from the keystore that signs the
     * release (see app/build.gradle.kts). Stored XOR-masked, so it is not a plain string in the APK. Null when the
     * build was not signed with a release keystore (then only [ajkTrustedSigners] is used).
     */
    private val RELEASE_SHA256: String? by lazy {
        try {
            val m = BuildConfig.SIGN_MASK; val b = BuildConfig.SIGN_BLOB
            if (m.length != 64 || b.length != 64) null
            else (0 until 32).joinToString("") { i ->
                "%02x".format(m.substring(i * 2, i * 2 + 2).toInt(16) xor b.substring(i * 2, i * 2 + 2).toInt(16))
            }
        } catch (e: Exception) { null }
    }

    @Volatile var tampered: Boolean = false
        private set

    @Volatile var checked: Boolean = false
        private set

    /** Call once, early, from [App.onCreate]. Safe to call more than once. */
    fun verify(context: Context) {
        if (checked) return
        checked = true
        if (BuildConfig.DEBUG) return // never interferes with local development

        try {
            val hashes = signerHashes(context)
            android.util.Log.i("AJK-Integrity", "signer hash: " + hashes.joinToString())

            val expected = trustedSigners()
            if (expected.isEmpty()) return // not configured yet: nothing to compare against

            val fileHash = apkFileSha256(context)
            if (fileHash != null && hashes.isNotEmpty() && fileHash !in hashes) tampered = true   // PackageManager answer was faked

            val match = hashes.any { norm(it) in expected } && (fileHash == null || norm(fileHash) in expected)
            if (!match) tampered = true

            // A debugger attached to a release-signed build is itself a strong tamper signal
            // (normal end users never run a release build under a debugger).
            if (Debug.isDebuggerConnected()) tampered = true
        } catch (e: Exception) {
            // Fail open: a device/OS quirk preventing this check must never break the app for a
            // legitimate user. Tamper detection should degrade gracefully, not become an outage.
        }
    }

    /**
     * SHA-256 (hex) sent to the server. It is read straight from the signing block of the installed APK file, not from
     * PackageManager, so a hook that fakes PackageManager's answer (a "signature killer") cannot hide a re-signed copy.
     * If the two disagree the app is flagged [tampered] and an all-zero hash is sent, which the server rejects.
     * If the file cannot be parsed (v1-only APK, unusual layout) it falls back to PackageManager.
     */
    fun currentSha256(context: Context): String? = try {
        val pm = signerHashes(context)
        val file = apkFileSha256(context)
        when {
            file == null -> pm.lastOrNull()
            pm.isNotEmpty() && file !in pm -> { tampered = true; "0".repeat(64) }
            else -> file
        }
    } catch (e: Exception) { null }

    private fun u32(b: ByteArray, o: Int): Int {
        if (o < 0 || o + 4 > b.size) throw IllegalArgumentException("bounds")
        return (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or
            ((b[o + 2].toInt() and 0xff) shl 16) or ((b[o + 3].toInt() and 0xff) shl 24)
    }

    private fun u64(b: ByteArray, o: Int): Long = (u32(b, o).toLong() and 0xffffffffL) or (u32(b, o + 4).toLong() shl 32)

    /** SHA-256 (hex) of the first signer certificate in the APK Signature Scheme v3 (else v2) block of the base APK. */
    private fun apkFileSha256(context: Context): String? {
        try {
            java.io.RandomAccessFile(context.applicationInfo.sourceDir, "r").use { f ->
                val len = f.length()
                val tailLen = minOf(len, 65557L).toInt()
                val tail = ByteArray(tailLen)
                f.seek(len - tailLen); f.readFully(tail)
                var e = tailLen - 22
                while (e >= 0 && !(tail[e] == 0x50.toByte() && tail[e + 1] == 0x4b.toByte() && tail[e + 2] == 5.toByte() && tail[e + 3] == 6.toByte())) e--
                if (e < 0) return null
                val cdOff = u32(tail, e + 16).toLong() and 0xffffffffL
                if (cdOff < 32) return null
                val foot = ByteArray(24)
                f.seek(cdOff - 24); f.readFully(foot)
                if (String(foot, 8, 16, Charsets.ISO_8859_1) != "APK Sig Block 42") return null
                val size = u64(foot, 0)
                if (size < 32 || size > 4_000_000L || size + 8 > cdOff) return null
                val pairs = ByteArray((size - 24).toInt())
                f.seek(cdOff - size); f.readFully(pairs)
                var v2: Int = -1
                var v3: Int = -1
                var p = 0
                while (p + 12 <= pairs.size) {
                    val l = u64(pairs, p)
                    if (l < 4 || p + 8 + l > pairs.size) break
                    val id = u32(pairs, p + 8)
                    if (id == 0xf05368c0.toInt()) v3 = p + 12
                    if (id == 0x7109871a) v2 = p + 12
                    p += (8 + l).toInt()
                }
                val start = if (v3 >= 0) v3 else v2
                if (start < 0) return null
                // signers(len) > signer(len) > signedData(len) > digests(len ...) certificates(len) > certificate(len, DER)
                var o = start
                o += 4                                   // all signers length
                o += 4                                   // first signer length
                o += 4                                   // signed data length
                val digestsLen = u32(pairs, o); o += 4
                if (digestsLen < 0) return null
                o += digestsLen
                o += 4                                   // certificates length
                val certLen = u32(pairs, o); o += 4
                if (certLen <= 0 || o + certLen > pairs.size) return null
                val cert = pairs.copyOfRange(o, o + certLen)
                return MessageDigest.getInstance("SHA-256").digest(cert).joinToString("") { b -> "%02x".format(b) }
            }
        } catch (e: Exception) {
            return null
        }
    }

    private fun norm(s: String) = s.trim().lowercase().replace(":", "")

    /**
     * Accepted signing certificates: the upload/release key above PLUS any extra SHA-256 values from the build property
     * `ajkTrustedSigners` (comma separated). IMPORTANT for Google Play: with Play App Signing, installs from the Store
     * are signed by Google's app-signing key, not by your upload key. Put that certificate's SHA-256 (Play Console >
     * App integrity > App signing) into `ajkTrustedSigners`, otherwise every Play install would be reported as tampered.
     */
    private fun trustedSigners(): Set<String> {
        val out = HashSet<String>()
        RELEASE_SHA256?.let { if (it.isNotBlank()) out.add(norm(it)) }
        for (x in BuildConfig.EXTRA_TRUSTED_SIGNERS.split(',', ';', ' ', '\n')) if (x.isNotBlank()) out.add(norm(x))
        return out
    }

    /** SHA-256 of every signing certificate currently on this installed APK. */
    private fun signerHashes(context: Context): List<String> {
        val pm = context.packageManager
        val signatures: Array<Signature> = if (Build.VERSION.SDK_INT >= 28) {
            val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            val signingInfo = info.signingInfo
            if (signingInfo?.hasMultipleSigners() == true) signingInfo.apkContentsSigners
            else signingInfo?.signingCertificateHistory ?: emptyArray()
        } else {
            @Suppress("DEPRECATION")
            val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
            @Suppress("DEPRECATION")
            info.signatures ?: emptyArray()
        }
        val digest = MessageDigest.getInstance("SHA-256")
        return signatures.map { sig ->
            digest.reset()
            digest.digest(sig.toByteArray()).joinToString("") { b -> "%02x".format(b) }
        }
    }
}
