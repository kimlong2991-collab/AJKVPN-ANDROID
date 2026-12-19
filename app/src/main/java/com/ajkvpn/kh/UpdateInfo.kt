package com.ajkvpn.kh

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/** What appupdate.json says, and the plain network work of the updater (no Android classes here). */
data class UpdateInfo(
    val versionCode: Long,          // 0 = not given, then [version] is compared
    val version: String,
    val title: String,
    val description: String,
    val url: String,
    val size: Long,                 // bytes, 0 = ask the server
    val force: Boolean              // true = the sheet cannot be closed
) {
    fun isNewer(installedCode: Long, installedName: String): Boolean =
        if (versionCode > 0) versionCode > installedCode else compareNames(version, installedName) > 0

    companion object {
        /** Null when the text is empty, not JSON, or has no https APK link or no version. */
        fun parse(text: String): UpdateInfo? = try {
            val o = JSONObject(text.trim().removePrefix("﻿"))
            val url = listOf("url", "apk", "apkUrl").map { o.optString(it, "").trim() }.firstOrNull { it.isNotEmpty() } ?: ""
            val code = o.optLong("versionCode", 0L)
            val name = o.optString("version", "").trim()
            val lines = o.opt("description")
            val desc = if (lines is JSONArray) (0 until lines.length()).joinToString("\n") { lines.optString(it) }
                       else o.optString("description", "")
            if (!url.startsWith("https://", true) || (code <= 0 && name.isEmpty())) null
            else UpdateInfo(code, name, o.optString("title", "").trim().ifEmpty { "New version available" },
                desc.trim(), url, o.optLong("size", 0L), o.optBoolean("force", false))
        } catch (e: Exception) {
            null
        }

        /** "1.10.0" is newer than "1.9.2"; anything that is not a number counts as 0. */
        fun compareNames(a: String, b: String): Int {
            fun parts(s: String) = s.trim().removePrefix("v").split('.', '-').map { it.toIntOrNull() ?: 0 }
            val x = parts(a)
            val y = parts(b)
            for (i in 0 until maxOf(x.size, y.size)) {
                val d = (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 })
                if (d != 0) return d
            }
            return 0
        }

        fun mb(bytes: Long): String = String.format(Locale.US, "%.1f MB", bytes / 1048576.0)

        fun percent(done: Long, total: Long): Int = if (total <= 0) 0 else (done * 100 / total).toInt().coerceIn(0, 100)
    }
}

object UpdateNet {
    private const val MAX_JSON = 64 * 1024

    private fun open(url: String, method: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 15000
        c.readTimeout = 30000
        c.useCaches = false
        c.instanceFollowRedirects = true                 // GitHub release links redirect to the file host
        c.setRequestProperty("User-Agent", "AJKVPN-Android")
        c.setRequestProperty("Accept-Encoding", "identity")      // real file size, for the percent
        return c
    }

    private fun length(c: HttpURLConnection): Long = c.getHeaderField("Content-Length")?.toLongOrNull() ?: 0L

    fun text(url: String): String {
        val c = open(url, "GET")
        try {
            if (c.responseCode != 200) throw IOException("Server answered ${c.responseCode}")
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(4096)
            c.inputStream.use { input ->
                while (out.size() <= MAX_JSON) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
            if (out.size() > MAX_JSON) throw IOException("Update file is too big")
            return out.toString("UTF-8")
        } finally {
            c.disconnect()
        }
    }

    /** File size in bytes, 0 when the server does not say. */
    fun size(url: String): Long = try {
        val c = open(url, "HEAD")
        try { if (c.responseCode == 200) length(c) else 0L } finally { c.disconnect() }
    } catch (e: Exception) {
        0L
    }

    /**
     * Downloads [url] into [target] (through a .part file, so a broken download is never installed).
     * [progress] gets (bytes done, bytes total or 0). Returns false when [cancelled] became true.
     */
    fun download(url: String, target: File, expected: Long, cancelled: () -> Boolean, progress: (Long, Long) -> Unit): Boolean {
        val part = File(target.path + ".part")
        val c = open(url, "GET")
        try {
            if (c.responseCode != 200) throw IOException("Server answered ${c.responseCode}")
            val total = length(c).takeIf { it > 0 } ?: expected
            var done = 0L
            progress(0L, total)
            val buf = ByteArray(32 * 1024)
            c.inputStream.use { input ->
                part.outputStream().use { out ->
                    while (true) {
                        if (cancelled()) return false
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        progress(done, total)
                    }
                }
            }
            val real = length(c)
            if (done == 0L || (real > 0 && done != real)) throw IOException("Download was cut off")
            target.delete()
            if (!part.renameTo(target)) throw IOException("Could not save the file")
            return true
        } finally {
            part.delete()
            c.disconnect()
        }
    }
}
