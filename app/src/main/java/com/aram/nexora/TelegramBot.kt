package com.aram.nexora

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

/**
 * Telegram Bot mode — the second option beside the personal account
 * (آرام 2026-12-26: «اضف خيار البوت معه كبديل ثاني»). Real Bot API
 * client in the background: getMe verification before Connected,
 * getUpdates long polling with a persisted offset, sendMessage with
 * the real message_id as evidence. The bot is visible in Telegram by
 * its name/photo and every conversation it conducts is mirrored to
 * غرفة المراقبة. Honest limits: it cannot see آرام's personal chats
 * and cannot message anyone who has not started it first.
 * The token lives only in encrypted storage and in-memory requests;
 * it is never logged, stored in code, or shown.
 */

data class BotIdentity(val id: Long, val name: String, val username: String) {
    val label: String get() = if (username.isBlank()) name else "$name (@$username)"
}

class BotApiException(val code: Int, description: String) : Exception(description)

interface BotTransport {
    /** Calls one Bot API method; returns the `result` object/array wrapped. */
    suspend fun call(method: String, params: JSONObject): JSONObject
    suspend fun sendPhoto(chatId: String, bytes: ByteArray, caption: String): JSONObject =
        throw BotApiException(400, "إرسال الصور غير متاح بهذا الناقل.")
    /** Downloads one received photo by file_id (real bytes, capped). */
    suspend fun downloadFile(fileId: String): ByteArray =
        throw BotApiException(400, "تنزيل الوسائط غير متاح بهذا الناقل.")
}

/** Legacy Bot API HTTPS transport, kept only for unit tests. Production
 *  bot login is TDLib checkAuthenticationBotToken through آرام's saved
 *  MTProto proxy (TelegramProtocolClient botMode) — never
 *  api.telegram.org, which is blocked in Iraq. */
class HttpBotTransport(private val ctx: Context) : BotTransport {
    override suspend fun call(method: String, params: JSONObject): JSONObject =
        withContext(Dispatchers.IO) {
            val token = SecretStore.botToken(ctx)
            if (token.isBlank()) throw BotApiException(401, "توكن البوت غير مدخل بعد.")
            val url = URL("https://api.telegram.org/bot$token/$method")
            val proxy = botProxy(ctx)
            val conn = (if (proxy != null) url.openConnection(proxy) else url.openConnection())
                as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 10_000
            conn.readTimeout = if (method == "getUpdates") 20_000 else 15_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(params.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrElse {
                throw BotApiException(code, "رد غير مفهوم من تيليغرام (HTTP $code).")
            }
            if (!json.optBoolean("ok")) {
                throw BotApiException(
                    json.optInt("error_code", code),
                    json.optString("description", "فشل طلب البوت (HTTP $code)."),
                )
            }
            // Normalize: result may be object, array or primitive.
            JSONObject().put("result", json.opt("result"))
        }

    override suspend fun sendPhoto(chatId: String, bytes: ByteArray, caption: String): JSONObject =
        withContext(Dispatchers.IO) {
            val token = SecretStore.botToken(ctx)
            if (token.isBlank()) throw BotApiException(401, "توكن البوت غير مدخل بعد.")
            val url = URL("https://api.telegram.org/bot$token/sendPhoto")
            val proxy = botProxy(ctx)
            val conn = (if (proxy != null) url.openConnection(proxy) else url.openConnection())
                as HttpURLConnection
            val boundary = "eren" + System.currentTimeMillis()
            conn.requestMethod = "POST"
            conn.connectTimeout = 15_000; conn.readTimeout = 60_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            conn.outputStream.use { out ->
                fun field(name: String, value: String) {
                    out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
                }
                field("chat_id", chatId)
                if (caption.isNotBlank()) field("caption", caption.take(1024))
                out.write("--$boundary\r\nContent-Disposition: form-data; name=\"photo\"; filename=\"photo.jpg\"\r\nContent-Type: image/jpeg\r\n\r\n".toByteArray())
                out.write(bytes)
                out.write("\r\n--$boundary--\r\n".toByteArray())
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrElse {
                throw BotApiException(code, "رد غير مفهوم من تيليغرام (HTTP $code).")
            }
            if (!json.optBoolean("ok")) throw BotApiException(
                json.optInt("error_code", code),
                json.optString("description", "فشل إرسال الصورة (HTTP $code)."))
            JSONObject().put("result", json.opt("result"))
        }

    override suspend fun downloadFile(fileId: String): ByteArray {
        val info = call("getFile", JSONObject().put("file_id", fileId))
            .getJSONObject("result")
        val path = info.optString("file_path")
        if (path.isBlank()) throw BotApiException(404, "الوسائط غير موجودة عند تيليغرام.")
        return withContext(Dispatchers.IO) {
            val token = SecretStore.botToken(ctx)
            val url = URL("https://api.telegram.org/file/bot$token/$path")
            val proxy = botProxy(ctx)
            val conn = (if (proxy != null) url.openConnection(proxy) else url.openConnection())
                as HttpURLConnection
            // Media over Tor can be slow: generous but bounded
            // timeouts, and the caller retries with backoff instead
            // of hanging the chat (آرام live 2026-12-27).
            conn.connectTimeout = 20_000; conn.readTimeout = 90_000
            if (conn.responseCode !in 200..299)
                throw BotApiException(conn.responseCode,
                    "فشل تنزيل الوسائط (HTTP ${conn.responseCode}).")
            conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf); if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MediaPolicy.MAX_VOICE_BYTES)
                        throw BotApiException(413, "الوسائط أكبر من الحد المسموح للتحليل.")
                }
                out.toByteArray()
            }
        }
    }

    companion object {
        fun botProxy(ctx: Context): Proxy? {
            // Embedded Tor first (local SOCKS5, no external proxy to
            // find); free-list SOCKS5 and آرام's manual SOCKS5/HTTP
            // are last-resort fallbacks only. His MTProto proxy is
            // never touched by this path.
            TorEmbedded.proxy()?.let { return it }
            Socks5Auto.saved(ctx)?.let { return Socks5Auto.proxyOf(it) }
            if (!SecretStore.proxyConfigured(ctx)) return null
            val host = SecretStore.socksHost(ctx)
            val port = SecretStore.socksPort(ctx)
            return when (SecretStore.proxyType(ctx)) {
                ProxyKind.SOCKS5 -> Proxy(Proxy.Type.SOCKS, InetSocketAddress(host, port))
                ProxyKind.HTTP -> Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
                ProxyKind.MTPROTO -> null // MTProto is for the personal client only.
            }
        }
    }
}

class TelegramBotClient(
    private val ctx: Context?,
    private val transport: BotTransport,
    private val tokenReady: () -> Boolean,
    private val loadOffset: () -> Long,
    private val saveOffset: (Long) -> Unit,
    private val autoPoll: Boolean = true,
) : ChatProtocolClient {

    constructor(ctx: Context) : this(
        ctx = ctx,
        transport = HttpBotTransport(ctx),
        tokenReady = { SecretStore.botReady(ctx) },
        loadOffset = { SecretStore.botOffset(ctx) },
        saveOffset = { SecretStore.put(ctx, "telegram_bot_offset", it.toString()) },
    )

    override val connector = ConnectorId.TELEGRAM
    private val bus = ProtoEventBus()
    override val events: kotlinx.coroutines.flow.SharedFlow<ProtoEvent> = bus.events
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pollJob: Job? = null
    private var earSupervisor: Job? = null
    @Volatile private var recoveringRoute = false
    @Volatile private var netFails = 0
    @Volatile var lastPollOkMs: Long = 0L
        private set
    @Volatile private var pollStartedAtMs: Long = 0L
    @Volatile private var state = LoginState()
    @Volatile var identity: BotIdentity? = null
        private set
    @Volatile private var offset: Long = loadOffset()
    private val chatsById = LinkedHashMap<String, ProtoChat>()
    private val chatTypes = HashMap<String, String>()
    private val messagesByChat = HashMap<String, MutableList<ProtoMessage>>()
    private val seenUpdateIds = HashSet<Long>()

    override fun loginState(): LoginState = state

    private fun setState(s: LoginState) {
        state = s
        bus.emit(ProtoEvent.LoginChanged(s))
    }

    fun chatType(chatId: String): String = chatTypes[chatId] ?: "private"
    suspend fun downloadPhoto(fileId: String): ByteArray = transport.downloadFile(fileId)

    /** «جاري الكتابة» shown to the other person only, in their chat. */
    suspend fun sendTyping(chatId: String) {
        runCatching {
            transport.call("sendChatAction", JSONObject()
                .put("chat_id", chatId.toLongOrNull() ?: chatId)
                .put("action", "typing"))
        }
    }

    /** Real Bot API reaction on their message, by meaning. */
    suspend fun react(chatId: String, messageId: String, emoji: String) {
        runCatching {
            transport.call("setMessageReaction", JSONObject()
                .put("chat_id", chatId.toLongOrNull() ?: chatId)
                .put("message_id", messageId.toLongOrNull() ?: 0L)
                .put("reaction", org.json.JSONArray().put(JSONObject()
                    .put("type", "emoji").put("emoji", emoji))))
        }
    }
    /** Resolve a public @username to its real chat (getChat). */
    suspend fun resolvePublicChat(username: String): Result<BotTarget> = try {
        val r = transport.call("getChat", JSONObject()
            .put("chat_id", "@" + username.removePrefix("@"))).getJSONObject("result")
        Result.success(BotTarget(
            chatId = r.optLong("id").toString(),
            title = chatTitle(r),
            username = r.optString("username"),
            chatType = r.optString("type", "group"),
            linkedChatId = r.optLong("linked_chat_id").takeIf { it != 0L }
                ?.toString().orEmpty(),
        ))
    } catch (e: BotApiException) {
        Result.failure(IllegalStateException(botErrorText(e)))
    } catch (e: Exception) {
        Result.failure(IllegalStateException("تعذر الوصول للرابط: ${e.message}"))
    }

    /** The bot's own membership/permissions in a chat (getChatMember). */
    suspend fun ownMembership(chatId: String): Result<Pair<String, Boolean>> {
        val me = identity ?: return Result.failure(
            IllegalStateException("البوت غير متصل بعد."))
        return try {
            val r = transport.call("getChatMember", JSONObject()
                .put("chat_id", chatId.toLongOrNull() ?: chatId)
                .put("user_id", me.id)).getJSONObject("result")
            val status = r.optString("status")
            // Channels: administrator posts unless can_post_messages
            // is explicitly false. Groups: member can talk.
            val canPost = status == "administrator" &&
                (!r.has("can_post_messages") || r.optBoolean("can_post_messages"))
            Result.success(status to canPost)
        } catch (e: BotApiException) {
            // Not a member: Telegram answers 400/403 — that is proof
            // of absence, reported as such, never as joined.
            if (e.code == 400 || e.code == 403) Result.success("left" to false)
            else Result.failure(IllegalStateException(botErrorText(e)))
        } catch (e: Exception) {
            Result.failure(IllegalStateException("تعذر فحص العضوية: ${e.message}"))
        }
    }

    /** Publish to a channel/group; evidence is the real message_id. */
    suspend fun publish(chatId: String, text: String): Result<String> = try {
        val result = transport.call("sendMessage", JSONObject()
            .put("chat_id", chatId.toLongOrNull() ?: chatId)
            .put("text", text)).getJSONObject("result")
        val messageId = result.optLong("message_id").toString()
        storeMessage(ProtoMessage(messageId, chatId, true, text,
            result.optLong("date") * 1000L, identity?.name.orEmpty()))
        bus.emit(ProtoEvent.MessageSent(chatId, messageId, System.currentTimeMillis()))
        Result.success(messageId)
    } catch (e: BotApiException) {
        Result.failure(IllegalStateException(
            if (e.code == 403)
                "تيليغرام رفض النشر: البوت مو مشرف بصلاحية نشر هناك."
            else botErrorText(e)))
    } catch (e: Exception) {
        Result.failure(IllegalStateException("فشل النشر: ${e.message}"))
    }

    /** Reply in the exact place: to that comment/message itself. */
    suspend fun sendReply(chatId: String, replyToMessageId: String,
                          text: String): Result<String> = try {
        val result = transport.call("sendMessage", JSONObject()
            .put("chat_id", chatId.toLongOrNull() ?: chatId)
            .put("text", text)
            .put("reply_parameters", JSONObject()
                .put("message_id", replyToMessageId.toLongOrNull() ?: 0L)
                .put("allow_sending_without_reply", true)))
            .getJSONObject("result")
        val messageId = result.optLong("message_id").toString()
        storeMessage(ProtoMessage(messageId, chatId, true, text,
            result.optLong("date") * 1000L, identity?.name.orEmpty(),
            replyToMessageId = replyToMessageId))
        bus.emit(ProtoEvent.MessageSent(chatId, messageId, System.currentTimeMillis()))
        Result.success(messageId)
    } catch (e: BotApiException) {
        Result.failure(IllegalStateException(botErrorText(e)))
    } catch (e: Exception) {
        Result.failure(IllegalStateException("فشل الرد: ${e.message}"))
    }

    /**
     * Dead ear, every shape (آرام 2026-12-27 closed-app silence):
     * READY on paper but the poll job died, or never succeeded, or
     * no successful poll for 2 minutes (a live long-poll succeeds
     * at least every ~40s). The heartbeat force-restarts it.
     */
    fun pollStale(nowMs: Long): Boolean = BackgroundEarPolicy.shouldRecover(
        nowMs, lastPollOkMs, pollStartedAtMs, pollJob?.isActive == true,
        autoPoll && (state.stage == LoginStage.READY ||
            state.stage == LoginStage.CONNECTING))

    /**
     * Real ear recovery, not a monitoring message: cancel the dead
     * poll, restart the Tor route, prove it with getMe, then start
     * a fresh poll. lastPollOkMs is never masked, so a failed
     * recovery is retried by the supervisor instead of hidden.
     */
    fun forceRestartPolling() {
        if (recoveringRoute) return
        recoveringRoute = true
        pollJob?.cancel(); pollJob = null
        scope.launch {
            try {
                recoverRoute()
                if (state.stage != LoginStage.READY) runCatching { start() }
                if (autoPoll && state.stage == LoginStage.READY) startPolling()
            } finally { recoveringRoute = false }
        }
    }

    private suspend fun recoverRoute() {
        val c = ctx ?: return
        bus.emit(ProtoEvent.Step("أعيد تشغيل أذن البوت تلقائياً بالخلفية…"))
        val torOk = TorEmbedded.restart(c) { step ->
            setState(LoginState(LoginStage.CONNECTING, step))
        }
        if (!torOk) {
            Socks5Auto.invalidate(c)
            Socks5Auto.ensure(c) { step ->
                setState(LoginState(LoginStage.CONNECTING, step))
            }
        }
        runCatching {
            val me = transport.call("getMe", JSONObject()).getJSONObject("result")
            if (me.optBoolean("is_bot")) {
                lastPollOkMs = System.currentTimeMillis()
                identity?.let { id ->
                    setState(LoginState(LoginStage.READY,
                        "البوت متصل: ${id.label}", id.label))
                }
            }
        }
    }

    /** Independent ear supervisor: even if every heartbeat entry is
     *  throttled by the OEM, the bot client itself revives its poll. */
    private fun startEarSupervisor() {
        if (earSupervisor?.isActive == true || !autoPoll) return
        earSupervisor = scope.launch {
            while (isActive) {
                delay(30_000)
                if (!recoveringRoute &&
                    pollStale(System.currentTimeMillis())) {
                    forceRestartPolling()
                }
            }
        }
    }

    /**
     * Sender profile photo bytes via Bot API (getUserProfilePhotos
     * + getFile), for visual gender cues only — never face
     * templates, never identifying who the person is.
     */
    suspend fun profilePhotoBytes(userId: String): ByteArray? {
        val id = userId.toLongOrNull() ?: return null
        return runCatching {
            val photos = transport.call("getUserProfilePhotos",
                JSONObject().put("user_id", id).put("limit", 1))
                .getJSONObject("result").optJSONArray("photos")
                ?: return null
            if (photos.length() == 0) return null
            val sizes = photos.getJSONArray(0)
            val fileId = sizes.getJSONObject(sizes.length() - 1)
                .optString("file_id")
            if (fileId.isBlank()) null else transport.downloadFile(fileId)
        }.getOrNull()
    }

    fun knownChatIds(): Set<String> = chatsById.keys.toSet()
    fun currentOffset(): Long = offset

    private val startMutex = Mutex()

    /**
     * Single-flight start (live failure 2026-12-27): connect, execute
     * and service-resume raced start() concurrently, spawning rival
     * Tor bootstraps and cancelling each other. Now concurrent
     * callers serialise and reuse the result; an already-READY bot
     * re-emits its state so every screen re-syncs to Connected.
     */
    override suspend fun start(): LoginState = startMutex.withLock { startLocked() }

    private suspend fun startLocked(): LoginState {
        if (state.stage == LoginStage.READY && (pollJob?.isActive == true || !autoPoll)) {
            setState(state)
            return state
        }
        if (state.stage == LoginStage.READY && identity != null && autoPoll) {
            startPolling()
            setState(state)
            return state
        }
        if (!tokenReady()) {
            setState(LoginState(LoginStage.NEEDS_SETUP,
                "ألصق توكن البوت مرة واحدة من الإعدادات."))
            return state
        }
        // «هو يشتغل لوحده» + «بعدك ترقع»: embedded Tor is the route,
        // free SOCKS5 lists only if Tor cannot bootstrap. Steps live
        // in the bot card, no step from آرام beyond the token.
        if (ctx != null) {
            setState(LoginState(LoginStage.CONNECTING,
                "أشغّل Tor المدمج للبوت…"))
            val torOk = TorEmbedded.ensure(ctx) { step ->
                setState(LoginState(LoginStage.CONNECTING, step))
            }
            if (!torOk) {
                setState(LoginState(LoginStage.CONNECTING,
                    "Tor ما أكمل، أجرّب طريق احتياط أخيراً…"))
                Socks5Auto.ensure(ctx) { step ->
                    setState(LoginState(LoginStage.CONNECTING, step))
                }
            }
        }
        return try {
            val me = getMeWithRouteRetry()
            
            if (!me.optBoolean("is_bot")) {
                setState(LoginState(LoginStage.FAILED, "هذا التوكن ليس توكن بوت."))
                return state
            }
            val id = BotIdentity(
                me.optLong("id"),
                listOf(me.optString("first_name"), me.optString("last_name"))
                    .filter { it.isNotBlank() }.joinToString(" "),
                me.optString("username"),
            )
            identity = id
            ctx?.let {
                SecretStore.put(it, "telegram_bot_name", id.name)
                SecretStore.put(it, "telegram_bot_username", id.username)
                AppState.botIdentity.value = id.label
            }
            loadPersisted()
            setState(LoginState(LoginStage.READY, "البوت متصل: ${id.label}", id.label))
            fetchPhoto(id)
            if (autoPoll) startPolling()
            state
        } catch (e: CancellationException) {
            throw e
        } catch (e: BotApiException) {
            setState(LoginState(LoginStage.FAILED, botErrorText(e)))
            state
        } catch (e: Exception) {
            setState(LoginState(LoginStage.FAILED,
                "تعذر اتصال البوت الآن (${e.message ?: "خطأ شبكة"}). " +
                    "أعيد تشغيل Tor المدمج تلقائياً بالخلفية دون أي خطوة منك."))
            state
        }
    }

    /** getMe is the only Connected proof; on transport failure the
     *  saved SOCKS5 is dropped and a fresh one is fetched/probed
     *  automatically, then getMe is retried once. */
    private suspend fun getMeWithRouteRetry(): JSONObject {
        try {
            return transport.call("getMe", JSONObject()).getJSONObject("result")
        } catch (e: BotApiException) {
            throw e
        } catch (e: Exception) {
            val c = ctx ?: throw e
            setState(LoginState(LoginStage.CONNECTING,
                "أعيد تشغيل Tor المدمج وأعيد التحقق…"))
            val torOk = TorEmbedded.restart(c) { step ->
                setState(LoginState(LoginStage.CONNECTING, step))
            }
            if (!torOk) {
                Socks5Auto.invalidate(c)
                Socks5Auto.ensure(c) { step ->
                    setState(LoginState(LoginStage.CONNECTING, step))
                } ?: throw e
            }
            return transport.call("getMe", JSONObject()).getJSONObject("result")
        }
    }

    private fun botErrorText(e: BotApiException): String = when (e.code) {
        401 -> "توكن البوت مرفوض من تيليغرام. تحقق منه من BotFather وألصقه من جديد."
        409 -> "البوت مستعمل من مكان ثانٍ بنفس الوقت (getUpdates آخر). أوقفه هناك ثم اتصل."
        else -> "رفض تيليغرام طلب البوت: ${e.message}"
    }

    /** Bot profile photo saved to a local file; no token URL is kept. */
    private fun fetchPhoto(id: BotIdentity) {
        val c = ctx ?: return
        scope.launch {
            try {
                val photos = transport.call("getUserProfilePhotos",
                    JSONObject().put("user_id", id.id).put("limit", 1))
                    .getJSONObject("result").optJSONArray("photos") ?: return@launch
                if (photos.length() == 0) return@launch
                val sizes = photos.getJSONArray(0)
                val fileId = sizes.getJSONObject(sizes.length() - 1).optString("file_id")
                if (fileId.isBlank()) return@launch
                val path = transport.call("getFile", JSONObject().put("file_id", fileId))
                    .getJSONObject("result").optString("file_path")
                if (path.isBlank()) return@launch
                val token = SecretStore.botToken(c)
                val url = URL("https://api.telegram.org/file/bot$token/$path")
                val proxy = HttpBotTransport.botProxy(c)
                val conn = (if (proxy != null) url.openConnection(proxy) else url.openConnection())
                    as HttpURLConnection
                conn.connectTimeout = 20_000; conn.readTimeout = 30_000
                val bytes = conn.inputStream.use { it.readBytes() }
                val dir = File(c.filesDir, "nexora").apply { mkdirs() }
                val f = File(dir, "bot_photo.jpg")
                f.writeBytes(bytes)
                AppState.botPhotoPath.value = f.absolutePath
            } catch (e: Exception) { /* photo is optional; identity already proven */ }
        }
    }

    private fun startPolling() {
        startEarSupervisor()
        if (pollJob?.isActive == true) return
        pollStartedAtMs = System.currentTimeMillis()
        pollJob = scope.launch {
            while (isActive) {
                try {
                    pollOnce(timeoutSec = 10); netFails = 0
                    lastPollOkMs = System.currentTimeMillis()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: BotApiException) {
                    if (e.code == 401 || e.code == 409) {
                        setState(LoginState(LoginStage.FAILED, botErrorText(e)))
                        break
                    }
                    // 5xx/429 through a dying Tor circuit is a route
                    // failure too, not a reason to loop forever.
                    if (e.code >= 500 || e.code == 429) {
                        netFails++
                        if (netFails >= 3 && ctx != null && !recoveringRoute) {
                            netFails = 0
                            recoveringRoute = true
                            try { recoverRoute() } finally {
                                recoveringRoute = false
                            }
                        }
                    }
                    delay(3_000)
                } catch (e: Exception) {
                    // Proxy died mid-poll: swap it automatically and
                    // keep polling; آرام does nothing.
                    netFails++
                    if (netFails >= 3 && ctx != null && !recoveringRoute) {
                        netFails = 0
                        recoveringRoute = true
                        try { recoverRoute() } finally {
                            recoveringRoute = false
                        }
                    }
                    delay(3_000)
                }
            }
        }
    }

    /** One getUpdates round. Offset advances past every seen update so
     *  nothing is processed twice, across restarts too. */
    suspend fun pollOnce(timeoutSec: Int = 0): Int {
        val params = JSONObject()
            .put("offset", offset)
            .put("timeout", timeoutSec)
            .put("allowed_updates", JSONArray(listOf("message", "channel_post", "my_chat_member")))
        val result = transport.call("getUpdates", params).optJSONArray("result") ?: JSONArray()
        var processed = 0
        for (i in 0 until result.length()) {
            if (processUpdate(result.getJSONObject(i))) processed++
        }
        return processed
    }

    /** Returns true when the update was new and handled. */
    fun processUpdate(update: JSONObject): Boolean {
        val updateId = update.optLong("update_id", -1L)
        if (updateId >= 0) {
            if (updateId < offset || !seenUpdateIds.add(updateId)) return false
            offset = maxOf(offset, updateId + 1)
            saveOffset(offset)
        }
        val member = update.optJSONObject("my_chat_member")
        if (member != null) {
            val chat = member.optJSONObject("chat") ?: return true
            val nm = member.optJSONObject("new_chat_member")
            val status = nm?.optString("status").orEmpty()
            val canPost = status == "administrator" &&
                (nm?.has("can_post_messages") != true ||
                    nm.optBoolean("can_post_messages"))
            if (status == "member" || status == "administrator") {
                rememberChat(chat, "")
            }
            // Registration/intro/owner confirmation live in Engine;
            // this event is the Telegram proof of being added.
            bus.emit(ProtoEvent.ChatMembership(
                ProtoChat(chat.optLong("id").toString(), chatTitle(chat),
                    chat.optString("username"),
                    chat.optString("type") == "private"),
                chat.optString("type", "group"), status, canPost))
            return true
        }
        val msg = update.optJSONObject("message") ?: update.optJSONObject("channel_post")
            ?: return true
        val chat = msg.optJSONObject("chat") ?: return true
        val text = msg.optString("text").ifBlank { msg.optString("caption") }
        val photoSizes = msg.optJSONArray("photo")
        val photoFileId = if (photoSizes != null && photoSizes.length() > 0) {
            var chosen = photoSizes.getJSONObject(photoSizes.length() - 1)
            for (i in 0 until photoSizes.length()) {
                val o = photoSizes.getJSONObject(i)
                if (o.optInt("width") in 640..1280) chosen = o
            }
            chosen.optString("file_id")
        } else ""
        val voiceFileId = (msg.optJSONObject("voice")
            ?: msg.optJSONObject("audio"))?.optString("file_id").orEmpty()
        val from = msg.optJSONObject("from")
        val sender = listOf(from?.optString("first_name").orEmpty(),
            from?.optString("last_name").orEmpty())
            .filter { it.isNotBlank() }.joinToString(" ")
            .ifBlank { chatTitle(chat) }
        val replyTo = msg.optJSONObject("reply_to_message")
        val senderChat = msg.optJSONObject("sender_chat")
        val replySenderChat = replyTo?.optJSONObject("sender_chat")
        val proto = ProtoMessage(
            id = msg.optLong("message_id").toString(),
            chatId = chat.optLong("id").toString(),
            outgoing = false,
            text = text.ifBlank { when {
                photoFileId.isNotBlank() -> "[صورة]"
                voiceFileId.isNotBlank() -> "[بصمة صوتية]"
                else -> "[محتوى غير نصي]"
            } },
            atMs = msg.optLong("date") * 1000L,
            senderName = sender,
            photoFileId = photoFileId,
            replyToMessageId = replyTo?.optLong("message_id")?.toString().orEmpty(),
            replyToBot = replyTo?.optJSONObject("from")?.optLong("id") != null &&
                replyTo.optJSONObject("from")?.optLong("id") == identity?.id,
            senderChatId = senderChat?.optLong("id")?.toString().orEmpty(),
            senderChatType = senderChat?.optString("type").orEmpty(),
            isAutomaticForward = msg.optBoolean("is_automatic_forward"),
            replyToSenderChatId = replySenderChat?.optLong("id")?.toString().orEmpty(),
            replyToAutomaticForward = replyTo?.optBoolean("is_automatic_forward") == true,
            senderId = from?.optLong("id")?.takeIf { it != 0L }?.toString().orEmpty(),
            voiceFileId = voiceFileId,
            senderUsername = from?.optString("username").orEmpty(),
            replyToSenderUsername = replyTo?.optJSONObject("from")
                ?.optString("username").orEmpty(),
        )
        rememberChat(chat, proto.text)
        storeMessage(proto)
        bus.emit(ProtoEvent.MessageArrived(proto))
        return true
    }

    private fun chatTitle(chat: JSONObject): String =
        chat.optString("title").ifBlank {
            listOf(chat.optString("first_name"), chat.optString("last_name"))
                .filter { it.isNotBlank() }.joinToString(" ")
        }.ifBlank { chat.optString("username") }.ifBlank { "محادثة" }

    @Synchronized
    private fun rememberChat(chat: JSONObject, lastMessage: String) {
        val id = chat.optLong("id").toString()
        val type = chat.optString("type", "private")
        chatTypes[id] = type
        val prev = chatsById[id]
        chatsById[id] = ProtoChat(
            id = id,
            title = chatTitle(chat),
            username = chat.optString("username"),
            isPrivate = type == "private",
            lastMessage = lastMessage.ifBlank { prev?.lastMessage.orEmpty() },
            unread = (prev?.unread ?: 0) + if (lastMessage.isNotBlank()) 1 else 0,
        )
        persist()
        publishChats()
    }

    @Synchronized
    private fun storeMessage(m: ProtoMessage) {
        val list = messagesByChat.getOrPut(m.chatId) { mutableListOf() }
        if (list.none { it.id == m.id && it.outgoing == m.outgoing }) {
            list += m
            while (list.size > 200) list.removeAt(0)
        }
        persist()
    }

    private fun publishChats() {
        if (ctx != null) AppState.liveChats.value = chatsById.values.toList().reversed()
    }

    private fun persist() {
        val c = ctx ?: return
        try {
            val dir = File(c.filesDir, "nexora").apply { mkdirs() }
            val root = JSONObject()
            val chatsArr = JSONArray()
            chatsById.values.forEach { ch ->
                chatsArr.put(JSONObject().put("id", ch.id).put("title", ch.title)
                    .put("username", ch.username).put("type", chatTypes[ch.id] ?: "private")
                    .put("last", ch.lastMessage))
            }
            root.put("chats", chatsArr)
            val msgs = JSONObject()
            messagesByChat.forEach { (chatId, list) ->
                val arr = JSONArray()
                list.takeLast(100).forEach { m ->
                    arr.put(JSONObject().put("id", m.id).put("out", m.outgoing)
                        .put("text", m.text).put("at", m.atMs).put("sender", m.senderName)
                        .put("username", m.senderUsername)
                        .put("photo", m.photoFileId).put("voice", m.voiceFileId))
                }
                msgs.put(chatId, arr)
            }
            root.put("messages", msgs)
            File(dir, "bot_chats.json").writeText(root.toString())
        } catch (e: Exception) { /* persistence must never crash the bot */ }
    }

    private fun loadPersisted() {
        val c = ctx ?: return
        try {
            val f = File(c.filesDir, "nexora/bot_chats.json")
            if (!f.exists()) return
            val root = JSONObject(f.readText())
            val chatsArr = root.optJSONArray("chats") ?: JSONArray()
            for (i in 0 until chatsArr.length()) {
                val o = chatsArr.getJSONObject(i)
                val id = o.optString("id")
                chatTypes[id] = o.optString("type", "private")
                chatsById[id] = ProtoChat(id, o.optString("title"), o.optString("username"),
                    chatTypes[id] == "private", o.optString("last"))
            }
            val msgs = root.optJSONObject("messages") ?: JSONObject()
            msgs.keys().forEach { chatId ->
                val arr = msgs.optJSONArray(chatId) ?: JSONArray()
                val list = mutableListOf<ProtoMessage>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    list += ProtoMessage(o.optString("id"), chatId, o.optBoolean("out"),
                        o.optString("text"), o.optLong("at"), o.optString("sender"),
                        photoFileId = o.optString("photo"),
                        voiceFileId = o.optString("voice"),
                        senderUsername = o.optString("username"))
                }
                messagesByChat[chatId] = list
            }
            publishChats()
        } catch (e: Exception) { }
    }

    override suspend fun submitPhone(phone: String): Result<Unit> =
        Result.failure(IllegalStateException("وضع البوت ما يحتاج رقم هاتف، توكن BotFather فقط."))
    override suspend fun submitCode(code: String): Result<Unit> =
        Result.failure(IllegalStateException("وضع البوت ما يحتاج رمز تحقق."))
    override suspend fun submitPassword(password: String): Result<Unit> =
        Result.failure(IllegalStateException("وضع البوت ما يحتاج كلمة سر."))

    override suspend fun chats(limit: Int): Result<List<ProtoChat>> =
        Result.success(chatsById.values.toList().reversed().take(limit))

    override suspend fun searchChats(query: String): Result<List<ProtoChat>> {
        val q = ContractGuard.normalize(query.removePrefix("@"))
        return Result.success(chatsById.values.filter {
            ContractGuard.normalize(it.title).contains(q) ||
                ContractGuard.normalize(it.username).contains(q)
        })
    }

    override suspend fun history(chatId: String, limit: Int): Result<List<ProtoMessage>> =
        Result.success(messagesByChat[chatId].orEmpty().takeLast(limit))

    override suspend fun sendText(chatId: String, text: String): Result<String> {
        // Locked honesty: a bot may only write where it was started/added.
        if (chatId !in chatsById) {
            return Result.failure(IllegalStateException(TelegramBotLimits.NOT_STARTED))
        }
        return try {
            val result = transport.call("sendMessage", JSONObject()
                .put("chat_id", chatId.toLongOrNull() ?: chatId)
                .put("text", text)).getJSONObject("result")
            val messageId = result.optLong("message_id").toString()
            val proto = ProtoMessage(messageId, chatId, true, text,
                result.optLong("date") * 1000L, identity?.name.orEmpty())
            storeMessage(proto)
            bus.emit(ProtoEvent.MessageSent(chatId, messageId, proto.atMs))
            Result.success(messageId)
        } catch (e: BotApiException) {
            Result.failure(IllegalStateException(
                if (e.code == 403) TelegramBotLimits.NOT_STARTED else botErrorText(e)))
        } catch (e: Exception) {
            Result.failure(IllegalStateException("فشل إرسال البوت: ${e.message}"))
        }
    }

    /**
     * Proactive initiation (آرام 2026-12-27): only ever called for a
     * private chat in the started registry (the person pressed Start
     * and wrote before). Telegram still refuses strangers/blockers
     * with 403, reported honestly as NOT_STARTED.
     */
    suspend fun sendProactive(chatId: String, text: String): Result<String> {
        return try {
            val result = transport.call("sendMessage", JSONObject()
                .put("chat_id", chatId.toLongOrNull() ?: chatId)
                .put("text", text)).getJSONObject("result")
            val messageId = result.optLong("message_id").toString()
            val proto = ProtoMessage(messageId, chatId, true, text,
                result.optLong("date") * 1000L, identity?.name.orEmpty())
            storeMessage(proto)
            bus.emit(ProtoEvent.MessageSent(chatId, messageId, proto.atMs))
            Result.success(messageId)
        } catch (e: BotApiException) {
            Result.failure(IllegalStateException(
                if (e.code == 403) TelegramBotLimits.NOT_STARTED else botErrorText(e)))
        } catch (e: Exception) {
            Result.failure(IllegalStateException("فشل إرسال المبادرة: ${e.message}"))
        }
    }

    override suspend fun sendPhoto(chatId: String, uri: String, caption: String): Result<String> {
        if (chatId !in chatsById) return Result.failure(
            IllegalStateException(TelegramBotLimits.NOT_STARTED))
        val c = ctx ?: return Result.failure(IllegalStateException("لا سياق لقراءة الصورة."))
        return try {
            val bytes = withContext(Dispatchers.IO) {
                if (uri.startsWith("content://") || uri.startsWith("file://"))
                    c.contentResolver.openInputStream(android.net.Uri.parse(uri))?.use { it.readBytes() }
                else File(uri).takeIf { it.exists() }?.readBytes()
            } ?: return Result.failure(IllegalStateException("تعذرت قراءة الصورة المرفقة."))
            val result = transport.sendPhoto(chatId, bytes, caption).getJSONObject("result")
            val messageId = result.optLong("message_id").toString()
            storeMessage(ProtoMessage(messageId, chatId, true,
                caption.ifBlank { "[صورة]" }, result.optLong("date") * 1000L,
                identity?.name.orEmpty()))
            bus.emit(ProtoEvent.MessageSent(chatId, messageId, System.currentTimeMillis()))
            Result.success(messageId)
        } catch (e: BotApiException) {
            Result.failure(IllegalStateException(
                if (e.code == 403) TelegramBotLimits.NOT_STARTED else botErrorText(e)))
        } catch (e: Exception) {
            Result.failure(IllegalStateException("فشل إرسال الصورة: ${e.message}"))
        }
    }

    override fun stop() {
        pollJob?.cancel(); pollJob = null
    }
}
