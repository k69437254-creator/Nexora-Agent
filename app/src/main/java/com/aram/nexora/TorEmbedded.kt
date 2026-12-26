package com.aram.nexora

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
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
 */
object TorEmbedded {

    const val SOCKS_PORT = 19050

    @Volatile private var process: Process? = null
    @Volatile private var bootstrapped = false
    @Volatile private var lastPercent = 0

    /** Local SOCKS5 proxy, only once Tor really bootstrapped. */
    fun proxy(): Proxy? =
        if (bootstrapped && process?.isAlive == true)
            Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", SOCKS_PORT))
        else null

    fun isRunning(): Boolean = bootstrapped && process?.isAlive == true

    private fun torBinary(ctx: Context): File? {
        val dir = ctx.applicationInfo.nativeLibraryDir ?: return null
        return listOf("libtor.so", "libTor.so")
            .map { File(dir, it) }
            .firstOrNull { it.exists() }
    }

    private fun torrc(ctx: Context): File {
        val base = File(ctx.filesDir, "tor-eren").apply { mkdirs() }
        val data = File(base, "data").apply { mkdirs() }
        val rc = File(base, "torrc")
        rc.writeText(
            """
            SocksPort 127.0.0.1:$SOCKS_PORT
            DataDirectory ${data.absolutePath}
            ClientOnly 1
            AvoidDiskWrites 1
            Log notice stdout
            """.trimIndent() + "\n"
        )
        return rc
    }

    /** Real probe through the local Tor SOCKS5 to api.telegram.org. */
    fun probe(timeoutMs: Int = 15_000): Boolean = try {
        val p = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", SOCKS_PORT))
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
     * real bootstrap + a real probe to Telegram. Steps are reported
     * live for the bot card. Hard ceiling 150s; never hangs. Returns
     * true only when the local SOCKS5 really reaches Telegram.
     */
    suspend fun ensure(ctx: Context, step: (String) -> Unit): Boolean {
        if (isRunning()) {
            step("Tor المدمج شغال، أفحص وصوله لتيليغرام…")
            if (withContext(Dispatchers.IO) { probe() }) {
                step("Tor المدمج يوصل تيليغرام فعلياً.")
                return true
            }
            step("Tor المدمج ما وصل، أعيد تشغيله تلقائياً…")
            stop()
        }
        val bin = torBinary(ctx)
        if (bin == null) {
            step("تعذر العثور على محرك Tor داخل التطبيق.")
            return false
        }
        step("أشغّل Tor المدمج داخل التطبيق…")
        bootstrapped = false
        lastPercent = 0
        val proc = try {
            ProcessBuilder(bin.absolutePath, "-f", torrc(ctx).absolutePath)
                .redirectErrorStream(true)
                .start()
        } catch (e: Exception) {
            step("تعذر تشغيل Tor المدمج: ${e.message ?: "خطأ"}")
            return false
        }
        process = proc
        // Drain Tor's log, surfacing bootstrap progress live.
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

        val ok = withTimeoutOrNull(150_000) {
            var shown = -1
            while (true) {
                if (!proc.isAlive) return@withTimeoutOrNull false
                if (lastPercent != shown) {
                    shown = lastPercent
                    step("Tor المدمج يتصل بالشبكة… $shown%")
                }
                if (bootstrapped) {
                    step("Tor اكتمل اتصاله، أفحص وصوله لتيليغرام…")
                    if (withContext(Dispatchers.IO) { probe() }) {
                        return@withTimeoutOrNull true
                    }
                    // Bootstrapped but probe failed once: give circuits
                    // a little more time, then keep waiting in ceiling.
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
            step("Tor المدمج شغال ويوصل تيليغرام، أتحقق من البوت الآن…")
        } else {
            step("Tor المدمج ما أكمل اتصاله الآن (وصل $lastPercent%).")
            if (!proc.isAlive) { process = null; bootstrapped = false }
        }
        return ok
    }

    fun stop() {
        try { process?.destroy() } catch (e: Exception) { /* already gone */ }
        process = null
        bootstrapped = false
        lastPercent = 0
    }
}
