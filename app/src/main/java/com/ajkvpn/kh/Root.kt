package com.ajkvpn.kh

import android.content.Context
import android.os.Build
import android.os.Process
import com.ajkvpn.kh.core.RootScript
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Root mode (Settings, off by default; Magisk / KernelSU / APatch). Two things need it: the VPN comes back after the phone
 * kills the app when it is cleared from recents, and hotspot guests use the VPN without a proxy ([RootHotspot]).
 * One root shell stays open, so the root manager asks once. Never call [run] on the main thread.
 */
object Root {
    /** One thread: scripts run in the order they were given (a clean-up never overtakes the rules of the next connect). */
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "ajk-root").apply { isDaemon = true } }

    private class Shell(val p: java.lang.Process) {
        val lines = LinkedBlockingQueue<String>()
        @Volatile var dead = false
        init {
            Thread({
                try { p.inputStream.bufferedReader().forEachLine { lines.add(it) } } catch (ignored: Exception) { }
                dead = true
                lines.add("")
            }, "ajk-root-out").apply { isDaemon = true }.start()
        }
    }

    private var shell: Shell? = null
    private var count = 0

    /** Runs [script] as root; its output lines, or null = no root (refused, not rooted, no answer in [seconds]). */
    @Synchronized
    fun run(script: String, seconds: Long = 30): List<String>? {
        val s = shell?.takeIf { !it.dead } ?: open() ?: return null
        return exec(s, script, seconds)
    }

    private fun open(): Shell? {
        for (su in listOf("su", "/system/bin/su", "/system/xbin/su", "/sbin/su", "/debug_ramdisk/su")) {
            val s = try { Shell(ProcessBuilder(su).redirectErrorStream(true).start()) } catch (e: Exception) { continue }
            // the root manager's question may be on the screen: give the user time to answer
            val out = exec(s, "id -u", 45)
            if (out != null && out.any { it.trim() == "0" }) { shell = s; return s }
            s.p.destroy()
            return null                              // there is a su and it said no: do not ask again through another path
        }
        return null
    }

    private fun exec(s: Shell, script: String, seconds: Long): List<String>? {
        val mark = "ajk-end-${++count}"
        try {
            s.lines.clear()
            s.p.outputStream.write("(\n$script\n) </dev/null 2>&1\necho $mark\n".toByteArray())
            s.p.outputStream.flush()
            val out = ArrayList<String>()
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
            while (true) {
                val l = s.lines.poll(until - System.nanoTime(), TimeUnit.NANOSECONDS) ?: break
                if (l == mark) return out
                if (s.dead && s.lines.isEmpty()) break
                out.add(l)
            }
        } catch (ignored: Exception) { }
        s.dead = true
        s.p.destroy()
        if (shell === s) shell = null
        return null
    }

    fun later(job: () -> Unit) { io.execute { try { job() } catch (e: Exception) { android.util.Log.w("AjkVpn", "root: ${e.message}") } } }

    /** Asks for root (the root manager may show its question). Background threads only. */
    fun allowed(): Boolean = run("id -u", 45)?.any { it.trim() == "0" } == true

    fun dir(ctx: Context) = File(ctx.filesDir, "root").apply { mkdirs() }

    // ---- keep the VPN when the app is cleared

    /** VPN on: battery limits off, and the keeper starts the service again if the phone kills the app. */
    fun keep(ctx: Context) {
        val d = dir(ctx)
        File(d, "app.pid").writeText(Process.myPid().toString())
        File(d, "keep").writeText("1")
        later {
            if (!File(d, "keep").exists()) return@later          // disconnected in the meantime
            val service = "${ctx.packageName}/${AjkVpnService::class.java.name}"
            File(d, "keeper.sh").writeText(RootScript.keeper(d.path, ctx.packageName, service, AjkVpnService.ACTION_RESUME, Process.myUid() / 100000, Build.VERSION.SDK_INT))
            run(RootScript.protect(d.path, ctx.packageName) + "\n" + RootScript.startKeeper(d.path))
        }
    }

    /** VPN off by the user, by an error or by another VPN app: the keeper must not bring it back. */
    fun release(ctx: Context) { File(File(ctx.filesDir, "root"), "keep").delete() }

    /** Root mode switched off in Settings. */
    fun off(ctx: Context) {
        release(ctx)
        later { run(RootScript.unprotect(dir(ctx).path, ctx.packageName)) }
    }
}
