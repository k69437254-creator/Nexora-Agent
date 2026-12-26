package com.aram.nexora

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

/**
 * Automatic SOCKS5 route for the Telegram bot (آرام 2026-12-27:
 * «ابنِ جلب SOCKS5 تلقائياً داخل التطبيق» + «بس لازم هو يشتغل
 * لوحده»). No api_id/api_hash, no step from آرام after saving the
 * bot token: fetch free public SOCKS5 lists from several sources,
 * actually probe candidates in parallel with short timeouts until
 * one really reaches api.telegram.org, save the winner encrypted,
 * reuse it, and swap it automatically when it dies. Connected is
 * still proven only by a real Bot API getMe with his token.
 * His saved MTProto proxy, Gemini and DeepSeek are never touched.
 */
object Socks5Auto {

    data class Candidate(val host: String, val port: Int) {
        val label get() = "$host:$port"
    }

    /** Public free SOCKS5 lists (plain ip:port lines). */
    val SOURCES = listOf(
        "https://raw.githubusercontent.com/TheSpeedX/PROXY-List/master/socks5.txt",
        "https://raw.githubusercontent.com/monosans/proxy-list/main/proxies/socks5.txt",
        "https://raw.githubusercontent.com/hookzof/socks5_list/master/proxy.txt",
        "https://api.proxyscrape.com/v2/?request=displayproxies&protocol=socks5&timeout=5000&country=all&ssl=all&anonymity=all",
        "https://www.proxy-list.download/api/v1/get?type=socks5",
        "https://raw.githubusercontent.com/mmpx12/proxy-list/master/socks5.txt",
    )

    private val lineRe = Regex("""(\d{1,3}(?:\.\d{1,3}){3}):(\d{2,5})""")

    /** Pure parser (unit-tested): ip:port lines anywhere in the text,
     *  valid octets/ports only, de-duplicated, order preserved. */
    fun parse(text: String): List<Candidate> {
        val seen = LinkedHashSet<Candidate>()
        for (m in lineRe.findAll(text)) {
            val host = m.groupValues[1]
            val port = m.groupValues[2].toIntOrNull() ?: continue
            if (port !in 1..65535) continue
            if (host.split('.').any { (it.toIntOrNull() ?: 999) > 255 }) continue
            seen += Candidate(host, port)
        }
        return seen.toList()
    }

    fun saved(ctx: Context): Candidate? {
        val host = SecretStore.get(ctx, "bot_socks_host")
        val port = SecretStore.get(ctx, "bot_socks_port").toIntOrNull() ?: 0
        return if (host.isNotBlank() && port in 1..65535) Candidate(host, port) else null
    }

    private fun save(ctx: Context, c: Candidate) {
        SecretStore.put(ctx, "bot_socks_host", c.host)
        SecretStore.put(ctx, "bot_socks_port", c.port.toString())
    }

    fun invalidate(ctx: Context) {
        SecretStore.put(ctx, "bot_socks_host", "")
        SecretStore.put(ctx, "bot_socks_port", "")
    }

    fun proxyOf(c: Candidate): Proxy =
        Proxy(Proxy.Type.SOCKS, InetSocketAddress(c.host, c.port))

    /** Real probe: HTTPS through the candidate to api.telegram.org.
     *  Any HTTP status (even 404 on the bare path) proves the route
     *  reaches Telegram; only transport failure rejects it. */
    fun probe(c: Candidate, timeoutMs: Int = 4_000): Boolean = try {
        val conn = URL("https://api.telegram.org/")
            .openConnection(proxyOf(c)) as HttpURLConnection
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

    private fun fetchList(url: String): List<Candidate> = try {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 8_000
        conn.readTimeout = 8_000
        conn.setRequestProperty("User-Agent", "EREN-AGENT")
        val text = conn.inputStream.bufferedReader().use { it.readText() }
        parse(text)
    } catch (e: Exception) {
        emptyList()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var ensuring = false

    /**
     * Guarantees a working SOCKS5 route or returns null with a precise
     * step trail. Saved winner is re-probed first; on death a fresh
     * fetch+probe round runs automatically. Hard ceiling ~90s, steps
     * reported live for the bot card. Never hangs.
     */
    suspend fun ensure(ctx: Context, step: (String) -> Unit): Candidate? {
        saved(ctx)?.let { c ->
            step("أفحص بروكسي SOCKS5 المحفوظ ${c.label}…")
            if (withContext(Dispatchers.IO) { probe(c) }) {
                step("البروكسي المحفوظ شغال: ${c.label}")
                return c
            }
            step("البروكسي المحفوظ مات، أبدّله تلقائياً…")
            invalidate(ctx)
        }
        return withTimeoutOrNull(90_000) { discover(ctx, step) }
    }

    private suspend fun discover(ctx: Context, step: (String) -> Unit): Candidate? {
        step("أجلب قوائم SOCKS5 مجانية من ${SOURCES.size} مصادر…")
        val all = coroutineScope {
            SOURCES.map { url -> async(Dispatchers.IO) { fetchList(url) } }
                .awaitAll().flatten()
        }.distinct().shuffled().take(400)
        if (all.isEmpty()) {
            step("تعذر جلب قوائم SOCKS5 الآن. أعيد المحاولة تلقائياً بالخلفية.")
            scheduleRetry(ctx)
            return null
        }
        step("وصلت ${all.size} مرشحاً، أفحصها فعلياً حتى ألقى شغالاً يوصل تيليغرام…")
        val checked = AtomicInteger(0)
        // Parallel batches of 32, 4s probe each: first real winner wins.
        for (batch in all.chunked(32)) {
            val winner = coroutineScope {
                batch.map { c ->
                    async(Dispatchers.IO) {
                        val ok = probe(c)
                        checked.incrementAndGet()
                        if (ok) c else null
                    }
                }.awaitAll().firstOrNull { it != null }
            }
            step("فحصت ${checked.get()} من ${all.size}…")
            if (winner != null) {
                save(ctx, winner)
                step("لقيت SOCKS5 شغالاً وحفظته: ${winner.label}، أتحقق من البوت الآن…")
                return winner
            }
        }
        step("فحصت ${all.size} مرشحاً ولا واحد وصل تيليغرام الآن. أعيد المحاولة تلقائياً بالخلفية.")
        scheduleRetry(ctx)
        return null
    }

    /** Background self-heal: retry discovery later without آرام. */
    private fun scheduleRetry(ctx: Context) {
        if (ensuring) return
        ensuring = true
        val app = ctx.applicationContext
        scope.launch {
            try {
                kotlinx.coroutines.delay(120_000)
                if (SecretStore.botReady(app) &&
                    SecretStore.telegramMode(app) == TelegramMode.BOT) {
                    AgentEngine.connect(app, ConnectorId.TELEGRAM)
                }
            } finally {
                ensuring = false
            }
        }
    }
}
