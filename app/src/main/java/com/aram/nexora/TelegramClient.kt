package com.aram.nexora

import android.content.Context
import dev.g000sha256.tdl.TdlClient
import dev.g000sha256.tdl.TdlResult
import dev.g000sha256.tdl.dto.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * Real Telegram background client inside EREN AGENT via official TDLib
 * (MTProto). The Telegram app is never launched; آرام logs in inside
 * EREN AGENT (phone → code → optional 2FA password), and every order runs
 * over the protocol. Iraq block: his saved proxy (SOCKS5 / MTProto /
 * HTTP web) is added to TDLib and ping-verified before Connected.
 */
class TelegramProtocolClient(
    private val ctx: Context,
    private val botMode: Boolean = false,
) : ChatProtocolClient {
    override val connector = ConnectorId.TELEGRAM
    private val bus = ProtoEventBus()
    override val events: kotlinx.coroutines.flow.SharedFlow<ProtoEvent> = bus.events
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var client: TdlClient? = null
    private var updatesJob: Job? = null
    @Volatile private var state = LoginState()
    private val userNames = HashMap<Long, String>()
    private val userHandles = HashMap<Long, String>()
    private val chatTypes = HashMap<String, String>()
    @Volatile var botUsername: String = ""
        private set
    fun chatType(chatId: String): String = chatTypes[chatId] ?: "private"

    override fun loginState(): LoginState = state

    private fun setState(s: LoginState) {
        state = s
        bus.emit(ProtoEvent.LoginChanged(s))
    }

    override suspend fun start(): LoginState = withContext(Dispatchers.IO) {
        if (client != null) { setState(state); return@withContext state }
        val apiId = SecretStore.telegramApiId(ctx)
        val apiHash = SecretStore.telegramApiHash(ctx)
        if (botMode && SecretStore.botToken(ctx).isBlank()) {
            setState(LoginState(LoginStage.NEEDS_SETUP,
                "ألصق توكن البوت مرة واحدة من الإعدادات."))
            return@withContext state
        }
        if (apiId <= 0 || apiHash.isBlank()) {
            // TDLib itself requires api_id/api_hash for BOTH personal and
            // bot login (checkAuthenticationBotToken); without them the
            // bot cannot use the MTProto proxy and api.telegram.org is
            // blocked in Iraq — say so precisely instead of timing out.
            setState(LoginState(LoginStage.NEEDS_SETUP,
                if (botMode)
                    "البوت يتصل عبر TDLib وبروكسيك المحفوظ، وTDLib يشترط " +
                        "api_id وapi_hash مرة واحدة من my.telegram.org. أدخلهما ببطاقة تيليغرام."
                else
                    "أدخل بيانات تيليغرام (api_id و api_hash) مرة واحدة من الإعدادات."))
            return@withContext state
        }
        if (!SecretStore.proxyConfigured(ctx)) {
            setState(LoginState(LoginStage.NEEDS_SETUP,
                "تيليغرام محظور بالعراق. أضف بروكسي تيليغرام من الإعدادات حتى يتصل الوكيل."))
            return@withContext state
        }
        try {
            val c = TdlClient.create()
            client = c
            updatesJob = scope.launch {
                c.authorizationStateUpdates.collect { update ->
                    onAuthState(update.authorizationState)
                }
            }
            scope.launch {
                c.newMessageUpdates.collect { update ->
                    val m = update.message
                    bus.emit(ProtoEvent.MessageArrived(m.toProto()))
                }
            }
            scope.launch {
                c.messageSendSucceededUpdates.collect { update ->
                    bus.emit(ProtoEvent.MessageSent(
                        update.message.chatId.toString(),
                        update.message.id.toString(),
                        update.message.date * 1000L))
                }
            }
            // First request triggers authorizationStateWaitTdlibParameters.
            c.getAuthorizationState()
            state
        } catch (e: Exception) {
            setState(LoginState(LoginStage.FAILED, "تعذر بدء عميل تيليغرام: ${e.message}"))
            state
        }
    }

    private suspend fun onAuthState(auth: AuthorizationState) {
        val c = client ?: return
        when (auth) {
            is AuthorizationStateWaitTdlibParameters -> {
                val dir = File(ctx.filesDir, if (botMode) "tdlib-bot" else "tdlib")
                    .apply { mkdirs() }
                val r = c.setTdlibParameters(
                    useTestDc = false,
                    databaseDirectory = File(dir, "db").absolutePath,
                    filesDirectory = File(dir, "files").absolutePath,
                    databaseEncryptionKey = ByteArray(0),
                    useFileDatabase = true,
                    useChatInfoDatabase = true,
                    useMessageDatabase = true,
                    useSecretChats = false,
                    apiId = SecretStore.telegramApiId(ctx),
                    apiHash = SecretStore.telegramApiHash(ctx),
                    systemLanguageCode = "ar",
                    deviceModel = "EREN AGENT",
                    systemVersion = android.os.Build.VERSION.RELEASE ?: "",
                    applicationVersion = "2.2.4",
                )
                if (r is TdlResult.Failure) {
                    setState(LoginState(LoginStage.FAILED, "رفض تيليغرام بيانات الاتصال: ${r.message}"))
                } else {
                    applyProxy(c)
                }
            }
            is AuthorizationStateWaitPhoneNumber -> {
                if (botMode) {
                    // Bot login over MTProto through his saved proxy —
                    // never api.telegram.org (blocked in Iraq).
                    val r = c.checkAuthenticationBotToken(SecretStore.botToken(ctx))
                    if (r is TdlResult.Failure) {
                        setState(LoginState(LoginStage.FAILED,
                            "رفض تيليغرام توكن البوت أو تعذر الوصول عبر البروكسي: ${r.message}"))
                    } else {
                        setState(LoginState(LoginStage.CONNECTING, "جارٍ تسجيل دخول البوت عبر البروكسي…"))
                    }
                } else {
                    setState(LoginState(LoginStage.WAIT_PHONE, "أدخل رقم هاتفك مع رمز الدولة."))
                }
            }
            is AuthorizationStateWaitCode ->
                setState(LoginState(LoginStage.WAIT_CODE, "أدخل رمز التحقق الذي وصلك."))
            is AuthorizationStateWaitPassword ->
                setState(LoginState(LoginStage.WAIT_PASSWORD, "أدخل كلمة سر التحقق بخطوتين."))
            is AuthorizationStateReady -> {
                val me = (c.getMe() as? TdlResult.Success)?.result as? User
                val name = listOfNotNull(me?.firstName, me?.lastName)
                    .joinToString(" ").trim()
                if (botMode) {
                    botUsername = me?.usernames?.activeUsernames?.firstOrNull().orEmpty()
                    val label = if (botUsername.isBlank()) name else "$name (@$botUsername)"
                    SecretStore.put(ctx, "telegram_bot_name", name)
                    SecretStore.put(ctx, "telegram_bot_username", botUsername)
                    AppState.botIdentity.value = label
                    setState(LoginState(LoginStage.READY, "البوت متصل عبر البروكسي: $label", label))
                } else {
                    setState(LoginState(LoginStage.READY, "متصل بحسابك داخل EREN AGENT", name))
                }
            }
            is AuthorizationStateLoggingOut, is AuthorizationStateClosing,
            is AuthorizationStateClosed ->
                setState(LoginState(LoginStage.NOT_STARTED, "غير مسجل الدخول."))
            else ->
                setState(LoginState(LoginStage.FAILED, "حالة تسجيل دخول غير مدعومة بعد: ${auth.javaClass.simpleName}"))
        }
    }

    /** Add + enable آرام's saved proxy, then ping-verify through it. */
    private suspend fun applyProxy(c: TdlClient) {
        if (!SecretStore.proxyConfigured(ctx)) return
        val type: ProxyType = when (SecretStore.proxyType(ctx)) {
            ProxyKind.MTPROTO -> ProxyTypeMtproto(SecretStore.proxySecret(ctx))
            ProxyKind.HTTP -> ProxyTypeHttp(SecretStore.socksUser(ctx), SecretStore.socksPass(ctx), false)
            ProxyKind.SOCKS5 -> ProxyTypeSocks5(SecretStore.socksUser(ctx), SecretStore.socksPass(ctx))
        }
        val added = c.addProxy(SecretStore.socksHost(ctx), SecretStore.socksPort(ctx), true, type)
        val proxy = (added as? TdlResult.Success)?.result as? Proxy
        if (proxy == null) {
            val msg = (added as? TdlResult.Failure)?.message ?: "غير معروف"
            setState(LoginState(LoginStage.FAILED, "رفض تيليغرام البروكسي: $msg"))
            return
        }
        c.enableProxy(proxy.id)
        val ping = withTimeoutOrNull(20_000) { c.pingProxy(proxy.id) }
        val seconds = ((ping as? TdlResult.Success)?.result as? Seconds)?.seconds
        if (seconds == null) {
            setState(LoginState(LoginStage.FAILED,
                "البروكسي ما رد على الفحص. تحقق من الخادم والمنفذ والمفتاح بالإعدادات."))
        } else {
            bus.emit(ProtoEvent.Step("البروكسي شغال — زمن الرد ${"%.2f".format(seconds)} ثانية."))
            AppState.proxyUsing.value = true
        }
    }

    override suspend fun submitPhone(phone: String): Result<Unit> = request {
        client!!.setAuthenticationPhoneNumber(
            phone.trim(),
            PhoneNumberAuthenticationSettings(false, false, false, false, false, null, emptyArray()),
        )
    }

    override suspend fun submitCode(code: String): Result<Unit> = request {
        client!!.checkAuthenticationCode(code.trim())
    }

    override suspend fun submitPassword(password: String): Result<Unit> = request {
        client!!.checkAuthenticationPassword(password)
    }

    private suspend fun request(block: suspend () -> TdlResult<*>): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (client == null) return@withContext Result.failure(
                IllegalStateException("عميل تيليغرام غير بدء بعد."))
            when (val r = block()) {
                is TdlResult.Success -> Result.success(Unit)
                is TdlResult.Failure -> Result.failure(IllegalStateException(r.message))
            }
        }

    override suspend fun chats(limit: Int): Result<List<ProtoChat>> = withContext(Dispatchers.IO) {
        val c = client ?: return@withContext Result.failure(IllegalStateException("غير متصل."))
        val r = c.getChats(ChatListMain(), limit)
        val ids = ((r as? TdlResult.Success)?.result as? Chats)?.chatIds
            ?: return@withContext Result.failure(IllegalStateException(
                (r as? TdlResult.Failure)?.message ?: "تعذر جلب المحادثات."))
        val out = mutableListOf<ProtoChat>()
        for (id in ids) chatById(c, id)?.let { out += it }
        Result.success(out)
    }

    override suspend fun searchChats(query: String): Result<List<ProtoChat>> =
        withContext(Dispatchers.IO) {
            val c = client ?: return@withContext Result.failure(IllegalStateException("غير متصل."))
            val found = LinkedHashMap<Long, ProtoChat>()
            val local = c.searchChats(query, 30)
            ((local as? TdlResult.Success)?.result as? Chats)?.chatIds
                ?.forEach { id -> chatById(c, id)?.let { found[id] = it } }
            val server = c.searchChatsOnServer(query, 30)
            ((server as? TdlResult.Success)?.result as? Chats)?.chatIds
                ?.forEach { id -> chatById(c, id)?.let { found[id] = it } }
            // @handle resolves directly to its chat.
            val handle = query.trim().removePrefix("@")
            if (handle.matches(Regex("[A-Za-z0-9_]{3,}"))) {
                val pub = c.searchPublicChat(handle)
                ((pub as? TdlResult.Success)?.result as? Chat)?.let { found[it.id] = it.toProto() }
            }
            val contacts = c.searchContacts(query, 30)
            ((contacts as? TdlResult.Success)?.result as? Users)?.userIds?.forEach { userId ->
                val created = c.createPrivateChat(userId, false)
                ((created as? TdlResult.Success)?.result as? Chat)?.let { found[it.id] = it.toProto() }
            }
            Result.success(found.values.toList())
        }

    private suspend fun chatById(c: TdlClient, id: Long): ProtoChat? {
        val r = c.getChat(id)
        return ((r as? TdlResult.Success)?.result as? Chat)?.toProto()
    }

    private suspend fun Chat.toProto(): ProtoChat {
        var username = ""
        val type = this.type
        if (type is ChatTypePrivate) {
            val c = client
            if (c != null) {
                val u = (c.getUser(type.userId) as? TdlResult.Success)?.result as? User
                if (u != null) {
                    username = u.usernames?.activeUsernames?.firstOrNull().orEmpty()
                    userNames[u.id] = listOf(u.firstName, u.lastName).joinToString(" ").trim()
                    userHandles[u.id] = username
                }
            }
        }
        chatTypes[id.toString()] = when (type) {
            is ChatTypePrivate -> "private"
            is ChatTypeSupergroup -> if (type.isChannel) "channel" else "supergroup"
            is ChatTypeBasicGroup -> "group"
            else -> "private"
        }
        return ProtoChat(
            id = id.toString(),
            title = title,
            username = username,
            isPrivate = type is ChatTypePrivate,
            lastMessage = (lastMessage?.content as? MessageText)?.text?.text.orEmpty(),
            unread = unreadCount,
        )
    }

    private fun Message.toProto(): ProtoMessage {
        val senderId = (senderId as? MessageSenderUser)?.userId
        return ProtoMessage(
            id = id.toString(),
            chatId = chatId.toString(),
            outgoing = isOutgoing,
            text = (content as? MessageText)?.text?.text ?: "[محتوى غير نصي]",
            atMs = date * 1000L,
            senderName = senderId?.let { userNames[it] }.orEmpty(),
        )
    }

    override suspend fun history(chatId: String, limit: Int): Result<List<ProtoMessage>> =
        withContext(Dispatchers.IO) {
            val c = client ?: return@withContext Result.failure(IllegalStateException("غير متصل."))
            c.openChat(chatId.toLong())
            val r = c.getChatHistory(chatId.toLong(), 0, 0, limit, false)
            val msgs = ((r as? TdlResult.Success)?.result as? Messages)?.messages
                ?: return@withContext Result.failure(IllegalStateException(
                    (r as? TdlResult.Failure)?.message ?: "تعذر قراءة المحادثة."))
            Result.success(msgs.filterNotNull().map { it.toProto() }.sortedBy { it.atMs })
        }

    override suspend fun sendText(chatId: String, text: String): Result<String> =
        withContext(Dispatchers.IO) {
            val c = client ?: return@withContext Result.failure(IllegalStateException("غير متصل."))
            val r = c.sendMessage(
                chatId.toLong(), null, null, null, null,
                InputMessageText(FormattedText(text, emptyArray()), null, true),
            )
            val msg = (r as? TdlResult.Success)?.result as? Message
            if (msg == null) {
                Result.failure(IllegalStateException(
                    (r as? TdlResult.Failure)?.message ?: "فشل الإرسال."))
            } else {
                // Wait for the send to be acknowledged by the server so the
                // evidence id is the real delivered message id.
                val acked = withTimeoutOrNull(30_000) {
                    c.messageSendSucceededUpdates.filter { it.oldMessageId == msg.id }.first().message.id.toString()
                }
                Result.success(acked ?: msg.id.toString())
            }
        }

    override fun stop() {
        updatesJob?.cancel()
        // TDLib session stays saved on disk for the next start; closing the
        // client object is enough to stop work without logging out.
        client = null
        AppState.proxyUsing.value = false
    }
}

/** MTProto first and default: آرام's actual proxy, and it carries BOTH
 *  the personal account and the bot (TDLib checkAuthenticationBotToken).
 *  Its fields are host/port/key only — no username/password. */
enum class ProxyKind(val arabic: String) {
    MTPROTO("خادم MTProto وسيط"),
    SOCKS5("خادم SOCKS5 وسيط"),
    HTTP("خادم ويب وسيط"),
}
