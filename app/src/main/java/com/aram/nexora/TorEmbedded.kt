package com.aram.nexora

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.URL

/**
 * Embedded Tor route for the Telegram bot (آرام 2026-12-27: «اها يعني
 * بعدك ترقع» — free SOCKS5 lists may yield no winner, so they are no
 * longer the plan). The real Tor client ships inside the app
 * (Guardian Project tor-android, libtor.so) and runs locally as a
 * subprocess exposing a SOCKS5 port on 127.0.0.1; Bot API traffic
 * goes through it. No step from آرام beyond the bot token, no
 * api_id/api_hash, no external proxy to find or keep alive. Free
 * lists remain only as a last-resort fallback if Tor itself cannot
 * bootstrap on his network. Connected is still proven only by a
 * real Bot API getMe with his token. Gemini, DeepSeek and his saved
 * MTProto proxy are never touched.
 *
 * Single-flight (live failure 2026-12-27 04:02): connect, execute
 * and poll-recovery all asked for Tor at once; competing ensures
 * spawned rival processes on one SocksPort, one caller stop()ed the
 * process another was bootstrapping, and Tor died at 0%. Now every
 * ensure/restart serialises on one mutex, restart is atomic, nobody
 * stop()s Tor from outside, and a free local port is chosen so an
 * orphaned Tor from a previous process cannot block bootstrap.
 */
object TorEmbedded {

    private val PORTS = listOf(19050, 19051, 19052, 19053, 19054)
    @Volatile private var activePort = PORTS.first()
    @Volatile private var process: Process? = null
    @Volatile private var bootstrapped = false
    @Volatile private var lastPercent = 0
    private val mutex = Mutex()

    /** Local SOCKS5 proxy, only once Tor really bootstrapped. */
    fun proxy(): Proxy? =
        if (bootstrapped && process?.isAlive == true)
            Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", activePort))
        else null

    fun isRunning(): Boolean = bootstrapped && process?.isAlive == true

    private fun torBinary(ctx: Context): File? {
        val dir = ctx.applicationInfo.nativeLibraryDir ?: return null
        return listOf("libtor.so", "libTor.so")
            .map { File(dir, it) }
            .firstOrNull { it.exists() }
    }

    private fun freePort(): Int = PORTS.firstOrNull { port ->
        runCatching { ServerSocket(port).use { true } }.getOrDefault(false)
    } ?: PORTS.first()

    private fun torrc(ctx: Context, port: Int): File {
        val base = File(ctx.filesDir, "tor-eren").apply { mkdirs() }
        // Per-port data dir: an orphaned Tor from a killed process
        // holds its dir lock; a fresh port must not die on it.
        val data = File(base, "data-$port").apply { mkdirs() }
        val rc = File(base, "torrc")
        rc.writeText(
            """
            SocksPort 127.0.0.1:$port
            DataDirectory ${data.absolutePath}
            ClientOnly 1
            # No AvoidDiskWrites: the cached consensus/descriptors in
            # DataDirectory make the next bootstrap fast instead of
            # restarting from 0% every time (آرام live 2026-12-27).
            Log notice stdout
            """.trimIndent() + "\n"
        )
        return rc
    }

    /** Real probe through the local Tor SOCKS5 to api.telegram.org. */
    fun probe(timeoutMs: Int = 15_000): Boolean = try {
        val p = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", activePort))
        val conn = URL("https://api.telegram.org/").openConnection(p) as HttpURLConnection
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.requestMethod = "GET"
        conn.instanceFollowRedirects = false
        val code = conn.responseCode
        conn.disconnect()
        code in 100..599
    } catch (e: Exception) {
        false
    }

    private val bootstrapRe = Regex("""Bootstrapped (\d+)%""")

    /** Pure parser (unit-tested): bootstrap percent from a Tor log line. */
    fun bootstrapPercent(line: String): Int? =
        bootstrapRe.find(line)?.groupValues?.get(1)?.toIntOrNull()

    /**
     * Starts embedded Tor (or reuses the running one) and waits for a
     * real bootstrap + a real probe to Telegram. Serialised: rival
     * callers queue and then reuse the winner instead of spawning
     * competing processes. Hard ceiling per attempt, one automatic
     * retry with a fresh port/process when bootstrap stalls at 0%.
     * Returns true only when the local SOCKS5 really reaches Telegram.
     */
    suspend fun ensure(ctx: Context, step: (String) -> Unit): Boolean =
        mutex.withLock { ensureLocked(ctx, step) }

    /** Atomic restart: stop + ensure under the same lock, so no other
     *  caller can be mid-bootstrap on the process being killed. */
    suspend fun restart(ctx: Context, step: (String) -> Unit): Boolean =
        mutex.withLock {
            stopLocked()
            ensureLocked(ctx, step)
        }

    private suspend fun ensureLocked(ctx: Context, step: (String) -> Unit): Boolean {
        if (isRunning()) {
            if (withContext(Dispatchers.IO) { probe() }) return true
            step("أعيد تشغيل Tor المدمج تلقائياً…")
            stopLocked()
        }
        // Two attempts: a 0% stall (port clash / stale process) is
        // retried once automatically before any fallback is considered.
        repeat(2) { attempt ->
            if (bootstrapOnce(ctx, step)) return true
            if (attempt == 0) {
                step("Tor ما أكمل، أعيد محاولته تلقائياً…")
                stopLocked()
            }
        }
        return false
    }

    private suspend fun bootstrapOnce(ctx: Context, step: (String) -> Unit): Boolean {
        val bin = torBinary(ctx)
        if (bin == null) {
            step("تعذر العثور على محرك Tor داخل التطبيق.")
            return false
        }
        activePort = freePort()
        step("أشغّل Tor المدمج داخل التطبيق…")
        bootstrapped = false
        lastPercent = 0
        val proc = try {
            ProcessBuilder(bin.absolutePath, "-f", torrc(ctx, activePort).absolutePath)
                .redirectErrorStream(true)
                .start()
        } catch (e: Exception) {
            step("تعذر تشغيل Tor المدمج.")
            return false
        }
        process = proc
        Thread {
            try {
                proc.inputStream.bufferedReader().forEachLine { line ->
                    bootstrapPercent(line)?.let { pct ->
                        lastPercent = pct
                        if (pct >= 100) bootstrapped = true
                    }
                }
            } catch (e: Exception) { /* process ended */ }
        }.apply { isDaemon = true; start() }

        var lastProgressAt = System.currentTimeMillis()
        var seenPercent = 0
        val ok = withTimeoutOrNull(150_000) {
            var shown = -1
            while (true) {
                if (!proc.isAlive) return@withTimeoutOrNull false
                if (lastPercent != seenPercent) {
                    seenPercent = lastPercent
                    lastProgressAt = System.currentTimeMillis()
                }
                // Stalled at 0% (or any percent) for 60s: fail this
                // attempt fast so the automatic retry can run instead
                // of burning the whole ceiling in silence.
                if (!bootstrapped &&
                    System.currentTimeMillis() - lastProgressAt > 60_000) {
                    return@withTimeoutOrNull false
                }
                if (lastPercent != shown) {
                    shown = lastPercent
                    step("Tor المدمج يتصل بالشبكة… $shown%")
                }
                if (bootstrapped) {
                    if (withContext(Dispatchers.IO) { probe() }) {
                        return@withTimeoutOrNull true
                    }
                    delay(5_000)
                    if (withContext(Dispatchers.IO) { probe() }) {
                        return@withTimeoutOrNull true
                    }
                    return@withTimeoutOrNull false
                }
                delay(1_000)
            }
            @Suppress("UNREACHABLE_CODE") false
        } ?: false
        if (ok) {
            step("Tor المدمج شغال، أتحقق من البوت الآن…")
        } else if (!proc.isAlive) {
            process = null; bootstrapped = false
        }
        return ok
    }

    private fun stopLocked() {
        try {
            process?.destroy()
            if (process?.waitFor(3, java.util.concurrent.TimeUnit.SECONDS) != true)
                process?.destroyForcibly()
        } catch (e: Exception) { /* already gone */ }
        process = null
        bootstrapped = false
        lastPercent = 0
    }
}
