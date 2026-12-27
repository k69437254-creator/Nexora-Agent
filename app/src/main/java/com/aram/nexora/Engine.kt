package com.aram.nexora

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.app.AlarmManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Background agent engine (EREN AGENT 2.0). آرام's conditions:
 * ممنوع ينقلني للتطبيق — orders are written in لوحة التحكم and executed
 * over each service's protocol inside this app; غرفة المراقبة shows the
 * agent's own work surface Live. No Accessibility, no launching apps,
 * no WebView sessions.
 */
/**
 * Persisted background state: stop latch, the continuous contract and
 * owed bot replies survive process death, task swipe, reboot and app
 * update, so the agent resumes by itself instead of waiting for آرام
 * to reopen EREN AGENT.
 */
object BackgroundState {
    private const val PREFS = "nexora_background"
    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun saveStop(ctx: Context, stopped: Boolean) =
        prefs(ctx).edit().putBoolean("stop_latched", stopped).apply()
    fun loadStop(ctx: Context): Boolean = prefs(ctx).getBoolean("stop_latched", false)

    fun saveContract(ctx: Context, contract: TaskContract?) =
        prefs(ctx).edit().putString("active_contract",
            contract?.let { StateCodec.encodeContract(it) } ?: "").apply()
    fun loadContract(ctx: Context): TaskContract? =
        StateCodec.decodeContract(prefs(ctx).getString("active_contract", "") ?: "")

    @Synchronized
    fun addPending(ctx: Context, item: PendingBotReply) {
        val q = PendingReplyQueue.add(loadPending(ctx), item)
        prefs(ctx).edit().putString("pending_replies", StateCodec.encodePending(q)).apply()
    }
    @Synchronized
    fun removePending(ctx: Context, key: String) {
        val q = PendingReplyQueue.remove(loadPending(ctx), key)
        prefs(ctx).edit().putString("pending_replies", StateCodec.encodePending(q)).apply()
    }
    @Synchronized
    fun updatePending(ctx: Context, item: PendingBotReply) {
        val q = loadPending(ctx).map { if (it.key == item.key) item else it }
        prefs(ctx).edit().putString("pending_replies", StateCodec.encodePending(q)).apply()
    }
    fun loadPending(ctx: Context): List<PendingBotReply> =
        StateCodec.decodePending(prefs(ctx).getString("pending_replies", "") ?: "")

    fun batteryAsked(ctx: Context): Boolean =
        prefs(ctx).getBoolean("battery_asked", false)
    fun markBatteryAsked(ctx: Context) =
        prefs(ctx).edit().putBoolean("battery_asked", true).apply()
}

/** Lane result: DONE clears, RETRY_LATER is scheduled with backoff
 *  and never blocks later messages, BLOCKED waits for stop/ready. */
enum class LaneOutcome { DONE, RETRY_LATER, BLOCKED }

object AgentEngine {
    // Engine work lives on Default, never on the UI lifecycle: leaving
    // the app, locking the screen or swiping recents must not pause
    // polling, composing or replying (live failure 2026-12-27).
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    // Connect and execute NEVER share a job (live failure 2026-12-27:
    // the foreground service re-connecting cancelled the running
    // order, and an order cancelled the connect; accounts stuck on
    // Connecting while control said Connected).
    private var executeJob: Job? = null
    private val connectJobs = HashMap<ConnectorId, Job>()
    private var liveJob: Job? = null
    private var telegram: TelegramProtocolClient? = null
    private var telegramBot: TelegramProtocolClient? = null
    private var telegramBotApi: TelegramBotClient? = null
    private var whatsapp: WhatsAppProtocolClient? = null
    private var instagram: InstagramProtocolClient? = null
    private val botRepliedTo = HashSet<String>()
    /** One sequential reply lane per person: every person is answered
     *  in their own context, in parallel with other people, with no
     *  order from آرام and no active-contract blocking. */
    private val replyLanes = HashMap<String, Job>()
    @Volatile private var backgroundEnsured = false
    @Volatile private var activeChatId: String? = null

    fun clientFor(ctx: Context, connector: ConnectorId): ChatProtocolClient? = when (connector) {
        ConnectorId.TELEGRAM -> when (SecretStore.telegramMode(ctx)) {
            // Bot route: TDLib + saved MTProto proxy when api_id/api_hash
            // are saved; otherwise Bot API direct (token only), probed
            // with a hard timeout at connect.
            TelegramMode.BOT ->
                if (SecretStore.telegramApiId(ctx) > 0 &&
                    SecretStore.telegramApiHash(ctx).isNotBlank() &&
                    SecretStore.proxyConfigured(ctx)) {
                    telegramBot ?: TelegramProtocolClient(ctx.applicationContext, botMode = true)
                        .also { telegramBot = it; watchLogin(ctx, it) }
                } else {
                    telegramBotApi ?: TelegramBotClient(ctx.applicationContext)
                        .also { telegramBotApi = it; watchLogin(ctx, it) }
                }
            TelegramMode.PERSONAL -> telegram ?: TelegramProtocolClient(ctx.applicationContext)
                .also { telegram = it; watchLogin(ctx, it) }
        }
        ConnectorId.WHATSAPP -> whatsapp ?: WhatsAppProtocolClient(ctx.applicationContext)
            .also { whatsapp = it; watchLogin(ctx, it) }
        ConnectorId.INSTAGRAM -> instagram ?: InstagramProtocolClient(ctx.applicationContext)
            .also { instagram = it; watchLogin(ctx, it) }
        else -> null
    }

    /**
     * The ONLY writer of connector phase/statusLine. Every screen
     * (accounts, control, broadcast, settings) reads the same
     * ConnectorState, so Connected in one place is Connected in all.
     */
    private fun applyLoginState(ctx: Context, client: ChatProtocolClient, state: LoginState) {
        AppState.loginStates.value =
            AppState.loginStates.value + (client.connector to state)
        val current = AppState.connectors.value[client.connector]?.phase
            ?: ConnectorPhase.DISCONNECTED
        // Route recovery while Connected: detail moves, phase stays.
        if (ConnectorStateSync.detailOnlyWhileConnected(state.stage, current)) {
            val prev = AppState.connectors.value[client.connector]
            AppState.setConnector(ConnectorState(client.connector,
                ConnectorPhase.CONNECTED, state.detail, prev?.verifiedAtMs ?: 0L))
            return
        }
        val phase = ConnectorStateSync.phaseFor(state.stage, current, client.loginState().stage)
            ?: return
        when (phase) {
            ConnectorPhase.CONNECTED -> {
                val already = current == ConnectorPhase.CONNECTED
                AppState.setConnector(ConnectorState(client.connector,
                    ConnectorPhase.CONNECTED,
                    state.accountName.ifBlank { "متصل بحسابك" },
                    System.currentTimeMillis()))
                AppState.statusLine.value = "Connected ${client.connector.displayName}"
                if (!already) {
                    AppState.step(ctx, "Connected ${client.connector.displayName}" +
                        if (state.accountName.isNotBlank()) " — ${state.accountName}" else "")
                }
                refreshChats(ctx, client)
            }
            ConnectorPhase.CONNECTING -> {
                AppState.setConnector(ConnectorState(client.connector,
                    ConnectorPhase.CONNECTING, state.detail))
                AppState.statusLine.value = "Connecting ${client.connector.displayName}"
            }
            ConnectorPhase.FAILED -> fail(ctx, client.connector, state.detail)
            ConnectorPhase.DISCONNECTED -> {
                AppState.setConnector(ConnectorState(client.connector,
                    ConnectorPhase.DISCONNECTED, state.detail))
                if (state.stage == LoginStage.DEFERRED) {
                    AppState.statusLine.value = client.connector.displayName
                    if (AppState.noticeGate.shouldShow("deferred:${client.connector.name}")) {
                        AppState.addMessage(ctx, false, state.detail)
                    }
                    stopLiveBroadcast("لا عمل فعلي الآن")
                }
                if (state.stage == LoginStage.NEEDS_SETUP) {
                    AppState.requestedScreen.value = AppScreen.SETTINGS
                    stopLiveBroadcast("بانتظار الإعداد")
                }
            }
        }
        if (state.stage == LoginStage.WAIT_PHONE || state.stage == LoginStage.WAIT_CODE ||
            state.stage == LoginStage.WAIT_PASSWORD || state.stage == LoginStage.WAIT_PAIRING) {
            AppState.requestedScreen.value = AppScreen.SETTINGS
        }
    }

    private fun watchLogin(ctx: Context, client: ChatProtocolClient) {
        scope.launch {
            client.events.collect { event ->
                when (event) {
                    is ProtoEvent.LoginChanged -> applyLoginState(ctx, client, event.state)
                    is ProtoEvent.Step -> AppState.step(ctx, event.text)
                    is ProtoEvent.MessageArrived -> {
                        val cur = AppState.liveChat.value
                        if (cur != null && cur.id == event.message.chatId &&
                            AppState.liveMessages.value.none { it.id == event.message.id }) {
                            AppState.liveMessages.value =
                                AppState.liveMessages.value + event.message
                        }
                        if (!event.message.outgoing) {
                            ErenNotifier.notify(ctx,
                                "رسالة ${client.connector.displayName} جديدة",
                                "${event.message.senderName.ifBlank { "رسالة" }}: " +
                                    event.message.text.take(90))
                        }
                        if (SecretStore.telegramMode(ctx) == TelegramMode.BOT) {
                            onBotMessage(ctx, client, event.message)
                        }
                    }
                    is ProtoEvent.MessageSent -> Unit
                    is ProtoEvent.ChatMembership -> onChatMembership(ctx, client, event)
                }
            }
        }
    }

    private fun refreshChats(ctx: Context, client: ChatProtocolClient) {
        scope.launch {
            client.chats().onSuccess { chats ->
                AppState.liveChats.value = chats
                AppState.liveFrame("protocol", client.connector,
                    "محادثات ${client.connector.displayName}",
                    chats.take(10).map { "• ${it.title}" +
                        if (it.unread > 0) " (${it.unread})" else "" })
            }
        }
    }

    /**
     * Every person who messages the bot is answered and the
     * conversation continues, each in their own context, in the
     * background and with no order from آرام, until «توقف»
     * (آرام 2026-12-27). The reply owed is persisted BEFORE composing,
     * so leaving the app / process death never loses it; lanes are
     * per-chat sequential and cross-chat parallel, and an ordered
     * conversation with one person never blocks another person.
     */
    private fun onBotMessage(ctx: Context, bot: ChatProtocolClient, msg: ProtoMessage) {
        if (msg.outgoing) return
        val username = when (bot) {
            is TelegramProtocolClient -> bot.botUsername
            is TelegramBotClient -> bot.identity?.username.orEmpty()
            else -> ""
        }
        val chatKind = when (bot) {
            is TelegramProtocolClient -> bot.chatType(msg.chatId)
            is TelegramBotClient -> bot.chatType(msg.chatId)
            else -> "private"
        }
        // Living daily memory (آرام 2026-12-27): everything that
        // actually reaches Eren is captured — private, group and
        // channel — before any early return. Secrets never stored.
        val realAram = chatKind == "private" &&
            SecretStore.isRealAram(ctx, msg.chatId, msg.senderUsername)
        runCatching {
            DailyMemory.record(ctx,
                when (chatKind) {
                    "channel" -> "قناة"
                    "private" -> if (realAram) "آرام بالبوت" else "محادثة بوت"
                    else -> "گروب"
                },
                msg.senderName.ifBlank { "مجهول" } +
                    if (msg.senderUsername.isNotBlank())
                        " (@${msg.senderUsername})" else "",
                msg.text,
                correction = realAram &&
                    DailyMemoryPolicy.isCorrection(msg.text))
            if (chatKind == "private") ProactiveRegistry.noteIncoming(
                ctx, msg.chatId, msg.senderUsername, msg.senderName, msg.text)
        }
        // Channel posts and their auto-forward into the discussion
        // group are recorded, never answered as conversation.
        if (chatKind == "channel" || msg.isAutomaticForward) {
            val channelId = if (chatKind == "channel") msg.chatId
                else msg.senderChatId
            BotTargetRegistry.load(ctx).firstOrNull { it.chatId == channelId }
                ?.let { BotTargetRegistry.upsert(ctx, it.copy(lastPostId = msg.id)) }
            return
        }
        val discussionChannel = BotTargetRegistry.channelForDiscussion(ctx, msg.chatId)
        val isChannelComment = discussionChannel != null &&
            (msg.replyToAutomaticForward ||
                msg.replyToSenderChatId == discussionChannel.chatId)
        // Group defence exception (آرام 2026-12-27 06:39): abuse of
        // آرام by name, or a reply abusing آرام's own message, is
        // answered on the abuser even without mentioning Eren.
        val defendAram = !AppState.stopLatched.value &&
            GroupDefensePolicy.shouldDefend(chatKind, msg.text,
                msg.senderUsername, msg.replyToSenderUsername)
        if (!defendAram && !TelegramBotLimits.shouldAutoReply(
                chatKind, msg.text, username, AppState.stopLatched.value,
                replyToBot = msg.replyToBot, isChannelComment = isChannelComment)) return
        val key = msg.chatId + ":" + msg.id
        synchronized(botRepliedTo) { if (!botRepliedTo.add(key)) return }
        // Owner only by the real username @RO_GY or a code-verified
        // chat; a copied display name proves nothing (2026-12-27).
        val isOwner = realAram
        if (isOwner && IntentRouter.isStop(msg.text)) { stopAll(ctx, ""); return }
        val active = AppState.activeContract.value
        if (active != null && active.connector == ConnectorId.TELEGRAM &&
            activeChatId == msg.chatId) {
            // The ordered executor owns THIS conversation; owner
            // guidance joins it. Other people fall through to their
            // own lane below and are answered regardless.
            if (isOwner) AppState.sendGuidance(msg.text)
            return
        }
        val pending = PendingBotReply(msg.chatId, msg.id, msg.senderName,
            msg.text, chatKind, msg.atMs, msg.photoFileId, msg.senderId,
            msg.voiceFileId, senderUsername = msg.senderUsername,
            defendAram = defendAram)
        BackgroundState.addPending(ctx, pending)
        drainReplyLane(ctx, bot, msg.chatId)
    }

    /** Sequential lane for one chat; drains every owed reply in order. */
    private fun drainReplyLane(ctx: Context, bot: ChatProtocolClient, chatId: String) {
        synchronized(replyLanes) {
            if (replyLanes[chatId]?.isActive == true) return
            replyLanes[chatId] = scope.launch {
                try {
                    // Backlog (آرام 2026-12-27): accumulated messages
                    // get ONE long message covering all of them, no
                    // reply-per-message flood, no duplicates. Only
                    // special acts (photo, owner command, identity /
                    // Fatima proof, secret request) go individually.
                    while (!AppState.stopLatched.value) {
                        val queued = BackgroundState.loadPending(ctx)
                            .filter { it.chatId == chatId }
                            .sortedBy { it.atMs }
                        if (queued.isEmpty()) break
                        // Anti-wedge (آرام live: «المحادثة تعلگ»): a
                        // failing photo/voice waits out its backoff
                        // while later messages are answered normally.
                        val now = System.currentTimeMillis()
                        val due = queued.filter { it.nextRetryAtMs <= now }
                        if (due.isEmpty()) {
                            val waitMs = (queued.minOf { it.nextRetryAtMs } - now)
                                .coerceIn(1_000L, 60_000L)
                            scope.launch {
                                delay(waitMs)
                                drainReplyLane(ctx, bot, chatId)
                            }
                            break
                        }
                        val (special, normal) = BacklogPolicy.partition(due)
                        val outcome = when {
                            special.isNotEmpty() ->
                                answerPending(ctx, bot, special.first())
                            normal.size == 1 ->
                                answerPending(ctx, bot, normal.first())
                            else -> answerBatch(ctx, bot, normal)
                        }
                        if (outcome == LaneOutcome.BLOCKED) break
                        // DONE and RETRY_LATER both continue: the
                        // retrying item is now future-dated, so the
                        // next due message is answered, never wedged.
                    }
                } finally {
                    synchronized(replyLanes) { replyLanes.remove(chatId) }
                }
            }
        }
    }

    /**
     * Bounded media failure: schedule the retry with backoff and let
     * later messages flow, or — last attempt / permanent failure —
     * hand back one honest reply for this same message. The queue
     * never wedges and sight/hearing is never faked.
     */
    private fun mediaFailure(ctx: Context, pending: PendingBotReply,
                             isVoice: Boolean, reason: String):
        Pair<LaneOutcome, String?> {
        val clean = reason.take(140)
        AppState.step(ctx, "فشل ${if (isVoice) "سماع بصمة" else "تحليل صورة"} " +
            "${pending.senderName}: $clean")
        if (!MediaPolicy.isPermanent(clean) &&
            pending.attempts + 1 < MediaPolicy.MAX_ATTEMPTS) {
            BackgroundState.updatePending(ctx, pending.copy(
                attempts = pending.attempts + 1,
                nextRetryAtMs = System.currentTimeMillis() +
                    MediaPolicy.backoffMs(pending.attempts)))
            return LaneOutcome.RETRY_LATER to null
        }
        return LaneOutcome.DONE to MediaPolicy.honestFailure(isVoice, clean)
    }

    /** Answer one owed message; see LaneOutcome. */
    private suspend fun answerPending(
        ctx: Context, bot: ChatProtocolClient, pending: PendingBotReply,
    ): LaneOutcome {
        if (AppState.stopLatched.value) return LaneOutcome.BLOCKED
        if (bot.loginState().stage != LoginStage.READY) {
            runCatching { bot.start() }
            if (bot.loginState().stage != LoginStage.READY)
                return LaneOutcome.BLOCKED
        }
        // Reaction when the meaning is clear. «جاري الكتابة» is sent
        // only while actually composing below, never left hanging.
        (bot as? TelegramBotClient)?.let { bc ->
            ReactionPolicy.reactionFor(pending.text)?.let { emoji ->
                bc.react(pending.chatId, pending.messageId, emoji)
            }
        }
        val realAram = pending.chatKind == "private" &&
            SecretStore.isRealAram(ctx, pending.chatId, pending.senderUsername)
        val realFatima = pending.chatKind == "private" &&
            SecretStore.isRealFatima(ctx, pending.chatId, pending.senderUsername)
        val seed = pending.messageId.toLongOrNull() ?: 0L
        // Identity is proven, never assumed: claim/denial triggers the
        // secret-code challenge; «اني منو؟» is answered from the
        // account name only; no insistence on an unproven identity.
        var identityReply: String? = null
        val awaitingCode = SecretStore.identityAwaitingCode(ctx, pending.chatId)
        when {
            // Correct code proves always, whatever wrong attempts
            // preceded it; no final lock (آرام 2026-12-27).
            pending.chatKind == "private" &&
                IdentityPolicy.codeMatches(pending.text) -> {
                SecretStore.markVerifiedOwnerChat(ctx, pending.chatId)
                SecretStore.setIdentityAwaitingCode(ctx, pending.chatId, false)
                identityReply = listOf(
                    "تمام، عرفتك. أنت آرام، والشفرة ثبتتها.",
                    "ثبتت. حياك آرام، الشفرة صحيحة.",
                    "عرفتك بالشفرة، آرام. احجي، أسمعك.",
                )[(((seed % 3) + 3) % 3).toInt()]
            }
            awaitingCode && IdentityPolicy.hasDigits(pending.text) -> {
                // Wrong attempt never locks: stay awaiting so the
                // correct code still proves him next message.
                identityReply = "الشفرة غلط. جرّب الصحيحة، ما أقفل عليك."
            }
            !realAram && (IdentityPolicy.deniesBeingOwner(pending.text) ||
                IdentityPolicy.claimsToBeOwner(pending.text)) -> {
                SecretStore.setIdentityAwaitingCode(ctx, pending.chatId, true)
                identityReply = IdentityPolicy.codeChallenge(seed)
            }
            IdentityPolicy.asksWhoAmI(pending.text) ->
                identityReply = when {
                    realAram -> "أنت آرام أويال، حسابك @RO_GY، مطوّري وصاحب أمري."
                    realFatima -> "أنتِ فاطمة، حسابك @angelfof، سمچة آرام."
                    else -> IdentityPolicy.whoAmIAnswer(pending.senderName, seed)
                }
        }
        // فاطمة: مثبتة بسؤال أخت آرام (ملاك) وحدها اللطيفة؛ غيرها
        // معاملة عادية صارمة، والادعاء وحده لا يصدَّق أبداً.
        val isFatima = pending.chatKind == "private" &&
            (FatimaPolicy.isFatimaName(pending.senderName) || realFatima)
        var fatimaVerified = realFatima || (isFatima &&
            SecretStore.isVerifiedFatimaChat(ctx, pending.chatId))
        if (identityReply == null && isFatima && !fatimaVerified) {
            when {
                SecretStore.fatimaAwaitingProof(ctx, pending.chatId) &&
                    FatimaPolicy.proofMatches(pending.text) -> {
                    SecretStore.markVerifiedFatimaChat(ctx, pending.chatId)
                    SecretStore.setFatimaAwaitingProof(ctx, pending.chatId, false)
                    fatimaVerified = true
                    identityReply = FatimaPolicy.verifiedGreeting(seed)
                }
                SecretStore.fatimaAwaitingProof(ctx, pending.chatId) -> {
                    SecretStore.setFatimaAwaitingProof(ctx, pending.chatId, false)
                    identityReply = FatimaPolicy.failedProof(seed)
                }
                FatimaPolicy.claimsGirlfriend(pending.text) -> {
                    SecretStore.setFatimaAwaitingProof(ctx, pending.chatId, true)
                    identityReply = FatimaPolicy.challenge(seed)
                }
            }
        }
        // @RO_GY = آرام the developer, proven by username; a stale
        // code challenge never un-proves his real account.
        if (realAram) {
            SecretStore.setIdentityAwaitingCode(ctx, pending.chatId, false)
        }
        val isOwner = realAram &&
            !SecretStore.identityAwaitingCode(ctx, pending.chatId)
        val chat = bot.chats().getOrNull()?.firstOrNull { it.id == pending.chatId }
        val historyList = bot.history(pending.chatId).getOrElse { emptyList() }
        val personMemory = PersonMemory.load(ctx, pending.chatId)
        val history = (if (isOwner || fatimaVerified)
            DailyMemory.context(ctx) + "\n" else "") +
            (if (personMemory.isBlank()) "" else
            "ذاكرة هذا الشخص وحده (لا تخلطها بغيره):\n$personMemory\n") +
            historyList.takeLast(16).joinToString("\n") {
                (if (it.outgoing) "البوت: " else
                    "${IdentityPolicy.displayNameOrNull(it.senderName) ?: "الطرف الثاني"}: ") + it.text
            }
        // Gender cues never delay media: bounded, skipped for the
        // real آرام/فاطمة whose gender is known.
        val genderNote = when {
            isOwner -> ""
            fatimaVerified ->
                " الطرف الثاني فاطمة أنثى؛ خاطبها بضمائر المؤنث دائماً."
            else -> withTimeoutOrNull(10_000L) {
                BrainClient.genderNote(
                    ctx, pending.chatId, pending.senderName,
                    historyList.filter { !it.outgoing }.takeLast(6)
                        .joinToString(" ") { it.text } + " " + pending.text,
                    (bot as? TelegramBotClient)?.profilePhotoBytes(pending.senderId))
            } ?: " جنس الطرف الثاني غير مؤكد؛ صياغة محايدة دون افتراض."
        }
        val contract = TaskContract("bot-" + pending.key, pending.text,
            ConnectorId.TELEGRAM, person = chat?.title ?: pending.senderName,
            action = AgentAction.REPLY_PERSON, continuous = true)
        val displayName = IdentityPolicy.displayNameOrNull(pending.senderName)
        val identityNote = if (isOwner) "" else if (displayName != null)
            " الطرف الثاني اسمه $displayName حسب اسم حسابه، وهو مو آرام؛ " +
                "ممنوع تناديه آرام أو تفترضه آرام أو مطوّرك. نادِه باسمه فقط عند الحاجة."
        else " الطرف الثاني اسم حسابه ما بيه اسم عربي أو إنجليزي واضح، وهو مو آرام؛ " +
            "جاوبه مباشرة دون ذكر أي اسم، وممنوع تفترضه آرام."
        val fatimaNote = when {
            fatimaVerified -> FatimaPolicy.VERIFIED_NOTE +
                if (FatimaPolicy.isProvoking(pending.text))
                    " رسالتها الآن استفزاز وحشرية: عيّط بيها بحدة ووقّفها عند حدها."
                else ""
            isFatima -> FatimaPolicy.UNVERIFIED_NOTE
            else -> ""
        }
        // Proven owner controls Eren from the bot chat itself: links
        // and explicit publish orders execute, not mere chat.
        val ownerCommand = if (isOwner && identityReply == null)
            OwnerCommandPolicy.parse(pending.text) else null
        if (identityReply == null || pending.photoFileId.isNotBlank() ||
            pending.voiceFileId.isNotBlank()) {
            (bot as? TelegramBotClient)?.sendTyping(pending.chatId)
        }
        var reply = if (identityReply != null &&
            pending.photoFileId.isBlank() && pending.voiceFileId.isBlank()) {
            identityReply
        } else if (!isOwner && OwnerCommandPolicy.isInviteLink(pending.text)) {
            // Private invite, unproven chat: explain both reasons,
            // ask the one step, arm the code challenge — never a
            // random refusal (آرام 2026-12-27).
            SecretStore.setIdentityAwaitingCode(ctx, pending.chatId, true)
            OwnerCommandPolicy.unverifiedInviteReply(
                (bot as? TelegramBotClient)?.identity?.username.orEmpty())
        } else if (ownerCommand != null) {
            executeOwnerCommand(ctx, bot, ownerCommand)
        } else if (pending.voiceFileId.isNotBlank()) {
            // Real hearing: download the voice note and let the
            // brain transcribe/analyse it, answer its content —
            // never «محتوى غير نصي» (آرام 2026-12-27).
            val botClient = bot as? TelegramBotClient
            val downloaded = botClient?.let {
                runCatching { it.downloadPhoto(pending.voiceFileId) }
            } ?: Result.failure(IllegalStateException("تنزيل الوسائط غير متاح بوضع الحساب الشخصي."))
            val bytes = downloaded.getOrNull()
            if (bytes == null || bytes.isEmpty()) {
                val (outcome, honest) = mediaFailure(ctx, pending, true,
                    downloaded.exceptionOrNull()?.message
                        ?: "البصمة وصلت فارغة من تيليغرام.")
                if (honest == null) return outcome
                honest
            } else {
                val composed = BrainClient.composeVoiceReply(
                    ctx, pending.senderName, history, bytes, isOwner)
                composed.getOrNull() ?: run {
                    val (outcome, honest) = mediaFailure(ctx, pending, true,
                        composed.exceptionOrNull()?.message
                            ?: "تعذر تحليل البصمة.")
                    if (honest == null) return outcome
                    honest
                }
            }
        } else if (pending.photoFileId.isNotBlank()) {
            // Real vision: download the actual image and let the brain
            // analyse it in this person's context. Never claim to have
            // seen an image that was not downloaded and analysed.
            val botClient = bot as? TelegramBotClient
            val downloaded = botClient?.let {
                runCatching { it.downloadPhoto(pending.photoFileId) }
            } ?: Result.failure(IllegalStateException("تنزيل الوسائط غير متاح بوضع الحساب الشخصي."))
            val bytes = downloaded.getOrNull()
            if (bytes == null || bytes.isEmpty()) {
                val (outcome, honest) = mediaFailure(ctx, pending, false,
                    downloaded.exceptionOrNull()?.message
                        ?: "الصورة وصلت فارغة من تيليغرام.")
                if (honest == null) return outcome
                honest
            } else {
                val composed = BrainClient.composeImageReply(
                    ctx, pending.senderName, history, pending.text, bytes, isOwner)
                composed.getOrNull() ?: run {
                    val (outcome, honest) = mediaFailure(ctx, pending, false,
                        composed.exceptionOrNull()?.message
                            ?: "تعذر تحليل الصورة.")
                    if (honest == null) return outcome
                    honest
                }
            }
        } else if (pending.defendAram) {
            BrainClient.composeReply(ctx, contract, pending.text, history,
                identityNote + GroupDefensePolicy.DEFENSE_NOTE).getOrNull()
                ?: GroupDefensePolicy.fallback(seed)
        } else if (OwnerFactsPolicy.asksForSecret(pending.text)) {
            "الأسرار والمفاتيح والتوكنات ما تنقال لأي أحد. غيرها اسأل وأجاوبك."
        } else if (isOwner) {
            BrainClient.composeOwnerReply(ctx, history, pending.text).getOrNull()
        } else {
            BrainClient.composeReply(ctx, contract, pending.text, history,
                identityNote + fatimaNote + genderNote).getOrNull()
        }
        // No privacy-refusal loop: آرام ordered answering anyone about
        // his known facts. A refusal is replaced by the direct fact.
        if (!reply.isNullOrBlank() && OwnerFactsPolicy.isPrivacyRefusal(reply)) {
            reply = OwnerFactsPolicy.directFactAnswer(pending.text, pending.messageId.toLongOrNull() ?: 0L) ?: reply
                .takeIf { !OwnerFactsPolicy.isPrivacyRefusal(it) }
        }
        // No invented identity evidence (fingerprint/device claims):
        // an unverified person gets the account-name answer only.
        if (!reply.isNullOrBlank() && !isOwner &&
            IdentityPolicy.isFabricatedIdentityClaim(reply)) {
            reply = IdentityPolicy.whoAmIAnswer(pending.senderName, seed)
        }
        if (reply.isNullOrBlank() || !ContractGuard.replyAllowed(reply)) {
            reply = OwnerFactsPolicy.directFactAnswer(pending.text, pending.messageId.toLongOrNull() ?: 0L)
        }
        if (AppState.stopLatched.value) return LaneOutcome.BLOCKED
        if (reply.isNullOrBlank() || !ContractGuard.replyAllowed(reply)) {
            if (pending.attempts + 1 < MediaPolicy.MAX_ATTEMPTS) {
                BackgroundState.updatePending(ctx, pending.copy(
                    attempts = pending.attempts + 1,
                    nextRetryAtMs = System.currentTimeMillis() +
                        MediaPolicy.backoffMs(pending.attempts)))
                AppState.step(ctx, "تعذرت صياغة رد لـ${pending.senderName}، " +
                    "محاولة ${pending.attempts + 1} من ${MediaPolicy.MAX_ATTEMPTS}.")
                return LaneOutcome.RETRY_LATER
            }
            reply = "ما گدرت أجاوب هسه، العقل ما رد عليّ. دز رسالتك مرة ثانية بعد شوية."
        }
        // First conversation with this person only: introduce himself
        // once as آرام's personal assistant, never repeated after.
        // Similarity check before sending: no latched opener, no
        // verbatim duplicate of the previous reply.
        reply = DialectPolicy.iraqize(reply)
        val lastOutgoing = historyList.lastOrNull { it.outgoing }?.text
        if (ReplyVarietyPolicy.tooSimilar(reply, lastOutgoing)) {
            reply = ReplyVarietyPolicy.devary(reply, seed)
        }
        val firstConversation = pending.chatKind == "private" &&
            !SecretStore.introSent(ctx, pending.chatId) &&
            personMemory.isBlank() && historyList.none { it.outgoing }
        if (firstConversation) {
            // Marked at compose time: a retry can never repeat it.
            SecretStore.markIntroSent(ctx, pending.chatId)
            reply = IntroPolicy.intro(
                pending.messageId.toLongOrNull() ?: 0L) + "\n" + reply
        }
        (bot as? TelegramBotClient)?.sendTyping(pending.chatId)
        // Group/comment answers land in the exact place: as a reply
        // to that message/comment itself.
        // Always a reply to that specific message itself (آرام
        // 2026-12-27), private and group alike — never a plain send
        // floating loose in the chat.
        val sent = if (bot is TelegramBotClient)
            bot.sendReply(pending.chatId, pending.messageId, reply)
        else bot.sendText(pending.chatId, reply)
        if (sent.isFailure) {
            val why = sent.exceptionOrNull()?.message.orEmpty()
            AppState.step(ctx, "فشل رد البوت على ${pending.senderName}: $why")
            if (why.contains("Start") || why.contains("حظر") ||
                pending.attempts + 1 >= MediaPolicy.MAX_ATTEMPTS) {
                BackgroundState.removePending(ctx, pending.key)
                return LaneOutcome.DONE
            }
            BackgroundState.updatePending(ctx, pending.copy(
                attempts = pending.attempts + 1,
                nextRetryAtMs = System.currentTimeMillis() +
                    MediaPolicy.backoffMs(pending.attempts)))
            return LaneOutcome.RETRY_LATER
        }
        if (pending.chatKind == "private")
            SecretStore.markIntroSent(ctx, pending.chatId)
        PersonMemory.remember(ctx, pending.chatId, pending.senderName,
            pending.text, reply)
        BackgroundState.removePending(ctx, pending.key)
        AppState.liveChat.value = chat
        AppState.liveMessages.value = bot.history(pending.chatId)
            .getOrElse { historyList }
        startLiveBroadcast(null, "محادثة البوت مع ${chat?.title ?: pending.senderName}")
        AppState.step(ctx, "رد البوت على ${chat?.title ?: pending.senderName} " +
            "— معرف الرسالة ${sent.getOrNull()}")
        return LaneOutcome.DONE
    }

    /**
     * One long message answering every accumulated unanswered
     * message of this chat (آرام 2026-12-27), sent as a reply to the
     * latest of them. All covered pendings are remembered and
     * cleared together; failure keeps the whole batch owed for the
     * background retry, never a partial flood.
     */
    private suspend fun answerBatch(
        ctx: Context, bot: ChatProtocolClient, batch: List<PendingBotReply>,
    ): LaneOutcome {
        if (AppState.stopLatched.value || batch.isEmpty())
            return LaneOutcome.BLOCKED
        if (bot.loginState().stage != LoginStage.READY) {
            runCatching { bot.start() }
            if (bot.loginState().stage != LoginStage.READY)
                return LaneOutcome.BLOCKED
        }
        val latest = batch.maxByOrNull { it.atMs } ?: return LaneOutcome.BLOCKED
        (bot as? TelegramBotClient)?.let { bc ->
            ReactionPolicy.reactionFor(latest.text)?.let { emoji ->
                bc.react(latest.chatId, latest.messageId, emoji)
            }
        }
        val isOwner = latest.chatKind == "private" &&
            SecretStore.isRealAram(ctx, latest.chatId, latest.senderUsername) &&
            !SecretStore.identityAwaitingCode(ctx, latest.chatId)
        val realFatima = latest.chatKind == "private" &&
            SecretStore.isRealFatima(ctx, latest.chatId, latest.senderUsername)
        val isFatima = latest.chatKind == "private" &&
            (FatimaPolicy.isFatimaName(latest.senderName) || realFatima)
        val fatimaVerified = realFatima || (isFatima &&
            SecretStore.isVerifiedFatimaChat(ctx, latest.chatId))
        val chat = bot.chats().getOrNull()?.firstOrNull { it.id == latest.chatId }
        val historyList = bot.history(latest.chatId).getOrElse { emptyList() }
        val personMemory = PersonMemory.load(ctx, latest.chatId)
        val history = (if (isOwner || fatimaVerified)
            DailyMemory.context(ctx) + "\n" else "") +
            (if (personMemory.isBlank()) "" else
            "ذاكرة هذا الشخص وحده (لا تخلطها بغيره):\n$personMemory\n") +
            historyList.takeLast(16).joinToString("\n") {
                (if (it.outgoing) "البوت: " else
                    "${IdentityPolicy.displayNameOrNull(it.senderName) ?: "الطرف الثاني"}: ") + it.text
            }
        val displayName = IdentityPolicy.displayNameOrNull(latest.senderName)
        val identityNote = if (isOwner) "" else if (displayName != null)
            " الطرف الثاني اسمه $displayName حسب اسم حسابه، وهو مو آرام؛ " +
                "ممنوع تناديه آرام أو تفترضه آرام أو مطوّرك. نادِه باسمه فقط عند الحاجة."
        else " الطرف الثاني اسم حسابه ما بيه اسم عربي أو إنجليزي واضح، وهو مو آرام؛ " +
            "جاوبه مباشرة دون ذكر أي اسم، وممنوع تفترضه آرام."
        val fatimaNote = when {
            fatimaVerified -> FatimaPolicy.VERIFIED_NOTE
            isFatima -> FatimaPolicy.UNVERIFIED_NOTE
            else -> ""
        }
        val genderNote = when {
            isOwner -> ""
            fatimaVerified ->
                " الطرف الثاني فاطمة أنثى؛ خاطبها بضمائر المؤنث دائماً."
            else -> withTimeoutOrNull(10_000L) {
                BrainClient.genderNote(
                    ctx, latest.chatId, latest.senderName,
                    batch.joinToString(" ") { it.text },
                    (bot as? TelegramBotClient)?.profilePhotoBytes(latest.senderId))
            } ?: " جنس الطرف الثاني غير مؤكد؛ صياغة محايدة دون افتراض."
        }
        (bot as? TelegramBotClient)?.sendTyping(latest.chatId)
        val combined = BacklogPolicy.combinedText(batch)
        val contract = TaskContract("bot-batch-" + latest.key, combined,
            ConnectorId.TELEGRAM, person = chat?.title ?: latest.senderName,
            action = AgentAction.REPLY_PERSON, continuous = true)
        var reply = if (isOwner)
            BrainClient.composeOwnerReply(ctx, history, combined).getOrNull()
        else
            BrainClient.composeReply(ctx, contract, combined, history,
                identityNote + fatimaNote + genderNote).getOrNull()
        if (!reply.isNullOrBlank() && OwnerFactsPolicy.isPrivacyRefusal(reply)) {
            reply = OwnerFactsPolicy.directFactAnswer(
                latest.text, latest.messageId.toLongOrNull() ?: 0L)
                ?: reply.takeIf { !OwnerFactsPolicy.isPrivacyRefusal(it) }
        }
        if (!reply.isNullOrBlank() && !isOwner &&
            IdentityPolicy.isFabricatedIdentityClaim(reply)) {
            reply = IdentityPolicy.whoAmIAnswer(
                latest.senderName, latest.messageId.toLongOrNull() ?: 0L)
        }
        if (AppState.stopLatched.value) return LaneOutcome.BLOCKED
        if (reply.isNullOrBlank() || !ContractGuard.replyAllowed(reply)) {
            if (latest.attempts + 1 < MediaPolicy.MAX_ATTEMPTS) {
                batch.forEach { item ->
                    BackgroundState.updatePending(ctx, item.copy(
                        attempts = item.attempts + 1,
                        nextRetryAtMs = System.currentTimeMillis() +
                            MediaPolicy.backoffMs(item.attempts)))
                }
                AppState.step(ctx, "تعذرت صياغة الرد الجامع لـ${latest.senderName}، " +
                    "محاولة ${latest.attempts + 1} من ${MediaPolicy.MAX_ATTEMPTS}.")
                return LaneOutcome.RETRY_LATER
            }
            reply = "قريت رسائلك كلها، بس العقل ما رد عليّ هسه. دزلي وحدة منهن مرة ثانية بعد شوية."
        }
        reply = DialectPolicy.iraqize(reply)
        val lastOutgoingBatch = historyList.lastOrNull { it.outgoing }?.text
        if (ReplyVarietyPolicy.tooSimilar(reply, lastOutgoingBatch)) {
            reply = ReplyVarietyPolicy.devary(
                reply, latest.messageId.toLongOrNull() ?: 0L)
        }
        val firstConversation = latest.chatKind == "private" &&
            !SecretStore.introSent(ctx, latest.chatId) &&
            personMemory.isBlank() && historyList.none { it.outgoing }
        if (firstConversation) {
            SecretStore.markIntroSent(ctx, latest.chatId)
            reply = IntroPolicy.intro(
                latest.messageId.toLongOrNull() ?: 0L) + "\n" + reply
        }
        (bot as? TelegramBotClient)?.sendTyping(latest.chatId)
        val sent = if (bot is TelegramBotClient)
            bot.sendReply(latest.chatId, latest.messageId, reply)
        else bot.sendText(latest.chatId, reply)
        if (sent.isFailure) {
            val why = sent.exceptionOrNull()?.message.orEmpty()
            AppState.step(ctx, "فشل الرد الجامع على ${latest.senderName}: $why")
            if (why.contains("Start") || why.contains("حظر") ||
                latest.attempts + 1 >= MediaPolicy.MAX_ATTEMPTS) {
                batch.forEach { BackgroundState.removePending(ctx, it.key) }
                return LaneOutcome.DONE
            }
            batch.forEach { item ->
                BackgroundState.updatePending(ctx, item.copy(
                    attempts = item.attempts + 1,
                    nextRetryAtMs = System.currentTimeMillis() +
                        MediaPolicy.backoffMs(item.attempts)))
            }
            return LaneOutcome.RETRY_LATER
        }
        if (latest.chatKind == "private")
            SecretStore.markIntroSent(ctx, latest.chatId)
        batch.forEach { p ->
            PersonMemory.remember(ctx, p.chatId, p.senderName, p.text, reply)
            BackgroundState.removePending(ctx, p.key)
        }
        AppState.liveChat.value = chat
        AppState.liveMessages.value = bot.history(latest.chatId)
            .getOrElse { historyList }
        startLiveBroadcast(null, "محادثة البوت مع ${chat?.title ?: latest.senderName}")
        AppState.step(ctx, "رد جامع واحد على ${batch.size} رسالة من " +
            "${chat?.title ?: latest.senderName} — معرف الرسالة ${sent.getOrNull()}")
        return LaneOutcome.DONE
    }

    /**
     * Owner orders from the bot chat, executed with Bot API evidence.
     * Honest Telegram limits: a bot cannot join a group/channel by
     * invite link like a personal account, and publishing needs
     * admin post permission. Where آرام's one step is needed, it is
     * named exactly and registration completes itself on
     * my_chat_member proof — never claimed before.
     */
    private suspend fun executeOwnerCommand(
        ctx: Context, bot: ChatProtocolClient, cmd: OwnerCommand,
    ): String {
        val bc = bot as? TelegramBotClient
            ?: return "أوامر الگروبات والقنوات تشتغل بوضع البوت فقط."
        return when (cmd) {
            is OwnerCommand.ListTargets -> {
                val list = BotTargetRegistry.load(ctx)
                if (list.isEmpty()) "ما مسجل بأي گروب أو قناة بعد. ادزلي رابط وأسجل."
                else list.joinToString("\n") { t ->
                    "• ${t.title} (${if (t.isChannel) "قناة" else "گروب"}) — " +
                        when {
                            !t.present -> "مو موجود بيه"
                            t.isChannel && t.canPost -> "مشرف وأگدر أنشر"
                            t.isChannel -> "موجود بس بدون صلاحية نشر"
                            else -> "موجود وأسولف بالمنشن أو الرد عليّ"
                        }
                }
            }
            is OwnerCommand.InviteLink -> {
                BotTargetRegistry.addPendingInvite(ctx, cmd.fingerprint)
                "هذا رابط دعوة خاص. البوت ما يگدر ينضم برابط دعوة مثل الحساب الشخصي، " +
                    "هاي حدود تيليغرام. خطوة وحدة منك: ضيفني @${bc.identity?.username} " +
                    "من مشرفي الگروب أو القناة، وأني أكتشف الإضافة بنفسي وأسجل وأشتغل فوراً."
            }
            is OwnerCommand.PublicLink -> {
                val target = bc.resolvePublicChat(cmd.username).getOrElse {
                    return "ما گدرت أوصل لـ@${cmd.username}: ${it.message}"
                }
                val (status, canPost) = bc.ownMembership(target.chatId).getOrElse {
                    return "وصلت لـ${target.title} بس تعذر فحص عضويتي: ${it.message}"
                }
                val registered = target.copy(status = status, canPost = canPost)
                BotTargetRegistry.upsert(ctx, registered)
                if (!registered.present) {
                    BotTargetRegistry.addPendingPublic(ctx, cmd.username)
                    val kind = if (registered.isChannel) "القناة" else "الگروب"
                    "عرفت $kind: ${target.title}. البوت ما ينضم وحده من الرابط، " +
                        "هاي حدود تيليغرام. خطوة وحدة منك: ضيفني @${bc.identity?.username} " +
                        if (registered.isChannel)
                            "مشرفاً بالقناة بصلاحية نشر، وبمجموعة النقاش المرتبطة بيها حتى أشوف التعليقات وأجاوبها. أكتشف الإضافة بنفسي وأكمل."
                        else
                            "عضواً أو مشرفاً بالگروب. أكتشف الإضافة بنفسي وأبدأ أسولف من يذكرون اسمي أو يردون عليّ."
                } else {
                    BotTargetRegistry.clearPendingPublic(ctx, cmd.username)
                    maybeIntroPost(ctx, bc, registered)
                }
            }
            is OwnerCommand.Publish -> {
                val list = BotTargetRegistry.load(ctx)
                val target = BotTargetPolicy.publishTarget(list, cmd.hint)
                    ?: return when {
                        list.none { it.isChannel } ->
                            "ما عندي قناة مسجلة أنشر بيها. ادزلي رابط القناة أولاً."
                        list.none { it.isChannel && it.present && it.canPost } ->
                            "القناة مسجلة بس ما عندي صلاحية نشر بيها. خلّيني مشرف بصلاحية نشر وأعيد المحاولة بأمرك."
                        else -> "عندي أكثر من قناة أگدر أنشر بيها. حدد يا قناة: " +
                            list.filter { it.isChannel && it.canPost }
                                .joinToString("، ") { it.title }
                    }
                val id = bc.publish(target.chatId, cmd.text).getOrElse {
                    return "فشل النشر بقناة ${target.title}: ${it.message}"
                }
                BotTargetRegistry.upsert(ctx, target.copy(lastPostId = id))
                "نشرت بقناة ${target.title} — معرف المنشور $id. " +
                    "ما أنشر غيره إلا بأمر صريح منك، وأبقى أجاوب التعليقات."
            }
        }
    }

    /** One intro post per channel, ever, with proven post permission. */
    private suspend fun maybeIntroPost(
        ctx: Context, bc: TelegramBotClient, target: BotTarget,
    ): String {
        val current = BotTargetRegistry.load(ctx)
            .firstOrNull { it.chatId == target.chatId } ?: target
        if (!current.isChannel) {
            // Privacy mode root (آرام 2026-12-27: added Eren to a
            // group, mentioned «ايرين», no reply): with BotFather
            // privacy ON, Telegram never delivers a plain name
            // mention to the bot — only commands, replies to it and
            // @username mentions. Admins see everything. Name the
            // one step plainly; a privacy change needs remove +
            // re-add to take effect in that group.
            return "مسجل بگروب ${current.title}. أسولف طبيعي بس من يذكرون اسمي «ايرين» أو يردون على رسالتي. " +
                if (current.status == "administrator")
                    "أني مشرف هنا، أشوف الرسائل كلها وأجاوب من ينذكر اسمي."
                else
                    "بس انتبه: خصوصية البوت تمنعني أشوف ذكر اسمي «ايرين» بالگروب. " +
                    "خطوة وحدة: خلّيني مشرف بالگروب، أو روح BotFather وادز /setprivacy واختار البوت ثم Disable، " +
                    "وبعدها شيلني من الگروب ورجع ضيفني حتى يشتغل التغيير."
        }
        if (!current.present) return "مسجل بقناة ${current.title} بس مو موجود بيها بعد."
        if (!current.canPost) {
            return "موجود بقناة ${current.title} بس بدون صلاحية نشر. " +
                "فعّل لي صلاحية النشر كمشرف، وأنشر منشور التعريف بنفسي."
        }
        if (current.introMessageId.isNotBlank()) {
            return "مسجل بقناة ${current.title} ومنشور التعريف منشور قبل. " +
                "ما أنشر أكثر إلا بأمر صريح منك، وأجاوب التعليقات."
        }
        // Resolve the linked discussion group so comments are answered
        // in the right place.
        val linked = if (current.linkedChatId.isBlank() &&
            current.username.isNotBlank())
            bc.resolvePublicChat(current.username).getOrNull()?.linkedChatId.orEmpty()
        else current.linkedChatId
        val withLinked = current.copy(linkedChatId = linked)
        val id = bc.publish(withLinked.chatId,
            OwnerCommandPolicy.introPost(withLinked.chatId.toLongOrNull() ?: 0L))
            .getOrElse {
                BotTargetRegistry.upsert(ctx, withLinked)
                return "تعذر نشر التعريف بقناة ${current.title}: ${it.message}"
            }
        BotTargetRegistry.upsert(ctx, withLinked.copy(
            introMessageId = id, lastPostId = id))
        return "نشرت منشور التعريف بقناة ${current.title} — معرف المنشور $id. " +
            "منشور واحد فقط، وما أنشر غيره إلا بأمرك الصريح. " +
            if (linked.isNotBlank())
                "مجموعة النقاش مرتبطة، أجاوب التعليقات بمكانها الصحيح."
            else
                "حتى أجاوب التعليقات: اربط مجموعة نقاش بالقناة وضيفني بيها مشرفاً."
    }

    /** my_chat_member proof: register, complete pending, intro once,
     *  and tell the proven owner in his private bot chat. */
    private fun onChatMembership(
        ctx: Context, client: ChatProtocolClient, event: ProtoEvent.ChatMembership,
    ) {
        if (SecretStore.telegramMode(ctx) != TelegramMode.BOT) return
        scope.launch {
            val bc = client as? TelegramBotClient ?: return@launch
            val prev = BotTargetRegistry.load(ctx)
                .firstOrNull { it.chatId == event.chat.id }
            val target = BotTarget(
                chatId = event.chat.id, title = event.chat.title,
                username = event.chat.username, chatType = event.chatType,
                status = event.status, canPost = event.canPost,
                linkedChatId = prev?.linkedChatId.orEmpty(),
                introMessageId = prev?.introMessageId.orEmpty(),
                lastPostId = prev?.lastPostId.orEmpty(),
            )
            BotTargetRegistry.upsert(ctx, target)
            if (event.chat.username.isNotBlank())
                BotTargetRegistry.clearPendingPublic(ctx, event.chat.username)
            val hadPendingInvite = BotTargetRegistry.pendingInvites(ctx).isNotEmpty()
            if (target.present && hadPendingInvite)
                BotTargetRegistry.clearPendingInvites(ctx)
            if (!target.present) return@launch
            val note = maybeIntroPost(ctx, bc, target)
            AppState.step(ctx, note)
            // Confirm to the proven owner chat(s) only.
            SecretStore.verifiedOwnerChatIds(ctx).forEach { ownerChat ->
                runCatching { bc.sendText(ownerChat, note) }
            }
        }
    }

    /** Re-drain every owed reply (service heartbeat / process restart). */
    fun drainAllPending(ctx: Context) {
        if (AppState.stopLatched.value) return
        val bot = clientFor(ctx, ConnectorId.TELEGRAM) ?: return
        BackgroundState.loadPending(ctx).forEach { pending ->
            synchronized(botRepliedTo) { botRepliedTo.add(pending.key) }
            drainReplyLane(ctx, bot, pending.chatId)
        }
    }

    /** Open one bot/personal conversation in the control room. */
    fun openLiveChat(ctx: Context, chat: ProtoChat) {
        AppState.liveChat.value = chat
        val connector = AppState.liveStream.value.connector ?: ConnectorId.TELEGRAM
        scope.launch {
            val client = clientFor(ctx, connector)
            AppState.liveMessages.value = client?.history(chat.id)?.getOrElse { emptyList() }
                ?: emptyList()
            AppState.liveFrame("protocol", connector, "محادثة ${chat.title}",
                AppState.liveMessages.value.takeLast(10).map {
                    (if (it.outgoing) "أنا: " else "${it.senderName}: ") + it.text
                })
        }
    }

    /** آرام writes directly into the open conversation from the live room. */
    fun sendToLiveChat(ctx: Context, text: String) {
        val chat = AppState.liveChat.value ?: return
        val connector = AppState.liveStream.value.connector ?: ConnectorId.TELEGRAM
        scope.launch {
            val client = clientFor(ctx, connector) ?: return@launch
            if (client.loginState().stage != LoginStage.READY) client.start()
            client.sendText(chat.id, text)
                .onSuccess { id ->
                    AppState.step(ctx, "أرسلت إلى ${chat.title} — معرف الرسالة $id")
                    AppState.liveMessages.value =
                        client.history(chat.id).getOrElse { AppState.liveMessages.value }
                }
                .onFailure { AppState.addMessage(ctx, false, "فشل الإرسال: ${it.message}") }
        }
    }

    /** Continuous Live frames of the agent's own protocol work surface. */
    fun startLiveBroadcast(contract: TaskContract?, title: String) {
        liveJob?.cancel()
        val connector = contract?.connector
        AppState.liveFrame("protocol", connector, title, emptyList())
        liveJob = scope.launch {
            while (true) {
                delay(500)
                val cur = AppState.liveStream.value
                if (!cur.streaming || AppState.stopLatched.value) break
                val elapsed = if (cur.startedAtMs > 0)
                    (System.currentTimeMillis() - cur.startedAtMs) / 1000 else 0
                val phase = connector?.let { AppState.connectors.value[it] }
                val login = connector?.let { AppState.loginStates.value[it] }
                val lastStep = AppState.messages.value.lastOrNull { it.isStep }?.text.orEmpty()
                val liveChat = AppState.liveChat.value
                val lines = buildList {
                    phase?.let { add("${it.label} — ${elapsed} ثانية") }
                    login?.detail?.takeIf { it.isNotBlank() }?.let { add(it) }
                    AppState.activeContract.value?.let {
                        it.person?.takeIf { p -> p.isNotBlank() }?.let { p ->
                            add("المحادثة: $p")
                        }
                        add("الأمر: ${it.originalOrder.take(90)}")
                    }
                    if (lastStep.isNotBlank()) add(lastStep)
                    if (isEmpty()) add("أعمل الآن داخل ${connector?.displayName ?: AppIdentity.NAME}…")
                }.distinct()
                AppState.liveFrame("protocol", connector, cur.title, lines, cur.progressPercent)
            }
        }
    }

    fun stopLiveBroadcast(note: String) {
        liveJob?.cancel(); liveJob = null
        AppState.stopLiveStream(note)
    }

    fun stopAll(ctx: Context, reason: String) {
        AppState.stopLatched.value = true
        BackgroundState.saveStop(ctx, true)
        BackgroundState.saveContract(ctx, null)
        activeChatId = null
        executeJob?.cancel(); executeJob = null
        stopLiveBroadcast("توقف البث")
        val active = AppState.activeContract.value
        AppState.activeContract.value = null
        AppState.statusLine.value = "متوقف"
        if (active != null) {
            AppState.step(ctx, "توقفت فوراً عن مهمة ${active.connector.displayName}. $reason")
        }
        AgentForegroundService.start(ctx, "${AppIdentity.NAME} يعمل بالخلفية")
    }

    fun clearStopForNewOrder(ctx: Context? = null) {
        AppState.stopLatched.value = false
        ctx?.let { BackgroundState.saveStop(it, false) }
    }

    fun setupState(ctx: Context): SetupState = SetupState(
        brainReady = SecretStore.brainReady(ctx),
        telegramReady = SecretStore.telegramReady(ctx),
        proxyConfigured = SecretStore.proxyConfigured(ctx),
        youtubeLinked = SecretStore.youtubeOAuthReady(ctx),
        telegramMode = SecretStore.telegramMode(ctx),
        botReady = SecretStore.botReady(ctx),
        instagramLinked = SecretStore.instagramReady(ctx),
    )

    /**
     * Connect inside EREN AGENT only. Never launches the real app.
     * Idempotent: tapping an already Connected/Connecting account
     * re-syncs every screen and touches nothing else — it never
     * downgrades Connected to Connecting and never cancels a
     * running order (live failure 2026-12-27).
     */
    fun connect(ctx: Context, connector: ConnectorId) = connectInternal(ctx, connector, userInitiated = true)

    /** Background resume (service/boot): never clears a stop latch,
     *  never interrupts work, connects only when truly disconnected. */
    fun resumeConfigured(ctx: Context, connector: ConnectorId) =
        connectInternal(ctx, connector, userInitiated = false)

    private fun connectInternal(ctx: Context, connector: ConnectorId, userInitiated: Boolean) {
        val client = if (connector == ConnectorId.YOUTUBE) null else clientFor(ctx, connector)
        val phase = AppState.connectors.value[connector]?.phase ?: ConnectorPhase.DISCONNECTED
        val stage = client?.loginState()?.stage ?: LoginStage.NOT_STARTED
        if (!ConnectorStateSync.shouldStartConnect(
                phase, stage, connectJobs[connector]?.isActive == true)) {
            // Already connected/connecting: re-apply the real state so
            // accounts, control and broadcast all agree, then stop.
            if (client != null && stage == LoginStage.READY) {
                applyLoginState(ctx, client, client.loginState())
            }
            return
        }
        if (userInitiated) clearStopForNewOrder(ctx)
        val missing = RequirementGate.missingForConnect(connector, setupState(ctx))
            .filter { it != Requirement.YOUTUBE_LINK }
        if (missing.isNotEmpty()) {
            AppState.setConnector(ConnectorState(connector, ConnectorPhase.DISCONNECTED,
                "بانتظار الإعداد"))
            if (userInitiated) {
                AppState.showSetupOnce(ctx, missing)
                AppState.requestedScreen.value = AppScreen.SETTINGS
            }
            return
        }
        AppState.clearSetup()
        AppState.setConnector(ConnectorState(connector, ConnectorPhase.CONNECTING, "جارٍ الاتصال…"))
        AppState.statusLine.value = "Connecting ${connector.displayName}"
        val contract = TaskContract("connect-" + System.currentTimeMillis(),
            "اتصال", connector, action = AgentAction.OPEN)
        if (AppState.activeContract.value == null) {
            startLiveBroadcast(contract, connector.displayName)
        }
        connectJobs[connector] = scope.launch {
            try {
                val finished = withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
                    if (connector == ConnectorId.YOUTUBE) connectYouTube(ctx)
                    else client?.start()
                    true
                }
                if (finished == null &&
                    AppState.connectors.value[connector]?.phase == ConnectorPhase.CONNECTING) {
                    fail(ctx, connector,
                        "انتهت مهلة الاتصال بـ${connector.displayName} دون رد. " +
                            "أعيد المحاولة تلقائياً بالخلفية.")
                    if (AppState.activeContract.value == null) {
                        stopLiveBroadcast("انتهت مهلة الاتصال")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(ctx, connector, "تعذر الاتصال: ${e.message}")
            } finally {
                connectJobs.remove(connector)
                if (AppState.activeContract.value == null &&
                    AppState.connectors.value[connector]?.phase != ConnectorPhase.CONNECTING) {
                    stopLiveBroadcast("انتهى الاتصال")
                }
            }
        }
    }

    private suspend fun connectYouTube(ctx: Context) {
        if (!SecretStore.youtubeOAuthReady(ctx)) {
            AppState.setConnector(ConnectorState(ConnectorId.YOUTUBE,
                ConnectorPhase.DISCONNECTED, "بانتظار الإعداد"))
            AppState.showSetupOnce(ctx, listOf(Requirement.YOUTUBE_LINK))
            return
        }
        val channel = YouTubeApi.myChannel(ctx).getOrElse {
            fail(ctx, ConnectorId.YOUTUBE, "فشل التحقق من قناتك: ${it.message}")
            return
        }
        AppState.setConnector(ConnectorState(ConnectorId.YOUTUBE, ConnectorPhase.CONNECTED,
            channel.title, System.currentTimeMillis()))
        AppState.statusLine.value = "Connected YouTube"
        AppState.liveFrame("protocol", ConnectorId.YOUTUBE, "قناتك: ${channel.title}",
            listOf("المشتركون: ${channel.subscriberCount.ifBlank { "غير معلن" }}",
                "الفيديوهات: ${channel.videoCount}"), 100)
        AppState.step(ctx, "Connected YouTube — ${channel.title}")
    }

    private fun fail(ctx: Context, connector: ConnectorId, reason: String) {
        if (reason.isBlank()) return
        AppState.setConnector(ConnectorState(connector, ConnectorPhase.FAILED, reason))
        AppState.statusLine.value = "Failed ${connector.displayName}"
        if (AppState.noticeGate.shouldShow("fail:${connector.name}:$reason")) {
            AppState.addMessage(ctx, false, reason)
        }
    }

    fun execute(ctx: Context, contract: TaskContract, resume: Boolean = false) {
        if (!resume) clearStopForNewOrder(ctx)
        val missing = RequirementGate.missingForAction(contract, setupState(ctx))
        if (missing.isNotEmpty()) {
            if (!resume) {
                AppState.showSetupOnce(ctx, missing)
                AppState.requestedScreen.value = AppScreen.SETTINGS
            }
            return
        }
        AppState.clearSetup()
        executeJob?.cancel()
        AppState.activeContract.value = contract
        if (contract.continuous) BackgroundState.saveContract(ctx, contract)
        AppState.step(ctx, if (resume)
            "أستأنف محادثتك داخل ${contract.connector.displayName} بالخلفية…"
            else "بدأت تنفيذ أمرك داخل ${contract.connector.displayName}…")
        AgentForegroundService.start(ctx, "ينفذ أمرك داخل ${contract.connector.displayName}")
        executeJob = scope.launch {
            try {
                executeInternal(ctx, contract, resume)
            } catch (e: CancellationException) {
                // «توقف» — already reported by stopAll.
            } catch (e: ConversationStopped) {
                // stop latch — already reported.
            } catch (e: Exception) {
                AppState.addMessage(ctx, false, "فشل التنفيذ: ${e.message}. لم أدّعِ نجاحاً.")
            } finally {
                if (AppState.activeContract.value?.id == contract.id) {
                    AppState.activeContract.value = null
                    activeChatId = null
                    // A finished/stopped contract never resurrects.
                    if (BackgroundState.loadContract(ctx)?.id == contract.id) {
                        BackgroundState.saveContract(ctx, null)
                    }
                }
                stopLiveBroadcast("انتهت المهمة")
                AgentForegroundService.start(ctx, "${AppIdentity.NAME} يعمل بالخلفية")
            }
        }
    }

    private suspend fun executeInternal(ctx: Context, contract: TaskContract, resume: Boolean = false) {
        when (contract.connector) {
            ConnectorId.YOUTUBE -> {
                if (contract.action == AgentAction.MESSAGE) {
                    AppState.addMessage(ctx, false,
                        "يوتيوب ما بيه مراسلة أشخاص. للتعليقات گولي: رد على التعليقات.")
                    return
                }
                startLiveBroadcast(contract, "أعمل على يوتيوب بالخلفية")
                YouTubeEngine.execute(ctx, contract)
            }
            ConnectorId.TELEGRAM, ConnectorId.WHATSAPP, ConnectorId.INSTAGRAM -> {
                val client = clientFor(ctx, contract.connector) ?: run {
                    AppState.addMessage(ctx, false,
                        "تعذر بدء ${contract.connector.displayName}. لم يُنفذ الأمر.")
                    return
                }
                AppState.liveChat.value = null
                AppState.liveMessages.value = emptyList()
                startLiveBroadcast(contract,
                    contract.person?.takeIf { it.isNotBlank() }
                        ?.let { "محادثة $it" } ?: "أعمل داخل ${contract.connector.displayName}")
                val login = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { client.start() } ?: run {
                    AppState.addMessage(ctx, false,
                        "انتهت مهلة اتصال ${contract.connector.displayName} أثناء تنفيذ أمرك. لم أدّعِ إرسالاً.")
                    return
                }
                if (login.stage != LoginStage.READY) {
                    AppState.addMessage(ctx, false, login.detail.ifBlank {
                        "سجّل دخولك أولاً من الإعدادات." })
                    AppState.requestedScreen.value = AppScreen.SETTINGS
                    return
                }
                if (contract.action == AgentAction.OPEN_INBOX) {
                    val chats = client.chats().getOrElse {
                        AppState.addMessage(ctx, false, "تعذر فتح المحادثات: ${it.message}")
                        return
                    }
                    AppState.liveChats.value = chats
                    AppState.liveFrame("protocol", contract.connector, "المحادثات",
                        chats.take(12).map { "• ${it.title}" +
                            if (it.unread > 0) " (${it.unread} جديدة)" else "" })
                    AppState.addMessage(ctx, false,
                        "فتحت محادثات ${contract.connector.displayName} داخل ${AppIdentity.NAME}: " +
                            chats.take(8).joinToString("، ") { it.title })
                    AppState.requestedScreen.value = AppScreen.LIVE
                    return
                }
                val executor = ConversationExecutor(
                    client = client,
                    composeReply = { c, last, history ->
                        val who = IdentityPolicy.displayNameOrNull(c.person ?: "")
                        BrainClient.composeReply(ctx, c, last, history,
                            if (who != null && !IdentityPolicy.isOwnerAccountName(who))
                                " الطرف الثاني اسمه $who حسب اسم حسابه، وهو مو آرام؛ ممنوع تناديه آرام."
                            else if (who == null)
                                " الطرف الثاني بلا اسم واضح، وهو مو آرام؛ جاوبه دون ذكر اسم."
                            else "")
                    },
                    onStep = { AppState.step(ctx, it) },
                    onSurface = { chat, messages ->
                        activeChatId = chat?.id
                        AppState.liveChat.value = chat
                        AppState.liveMessages.value = messages
                        AppState.liveFrame("protocol", contract.connector,
                            chat?.let { "محادثة ${it.title}" } ?: "أعمل الآن",
                            messages.takeLast(10).map {
                                (if (it.outgoing) "أنا: " else "${chat?.title ?: ""}: ") + it.text
                            })
                    },
                    isStopped = { AppState.stopLatched.value },
                    guidance = AppState.guidance,
                    isOwnerChat = { chatId ->
                        contract.connector == ConnectorId.TELEGRAM &&
                            SecretStore.telegramMode(ctx) == TelegramMode.BOT &&
                            (SecretStore.isVerifiedOwnerChat(ctx, chatId) ||
                                IdentityPolicy.isOwnerAccountName(contract.person ?: ""))
                    },
                    composeOwnerReply = { _, last, history ->
                        BrainClient.composeOwnerReply(ctx, history, last)
                    },
                )
                val outcome = executor.execute(contract, resume)
                if (outcome.ok) {
                    val evidence = Evidence(contract.id, contract.connector,
                        outcome.chat?.title, contract.message, outcome.sentIds.size,
                        verifiedInApp = outcome.sentIds.isNotEmpty(),
                        note = "messageIds=" + outcome.sentIds.joinToString(","))
                    AppState.logEvidence(ctx, evidence)
                    if (ContractGuard.claimAllowed(contract, evidence)) {
                        AppState.addMessage(ctx, false,
                            "تم — أرسلت إلى ${outcome.chat?.title} داخل ${contract.connector.displayName} " +
                                "ومعرف الرسالة ${outcome.sentIds.last()}.")
                    }
                } else {
                    AppState.addMessage(ctx, false, outcome.failure)
                }
            }
        }
    }

    /**
     * The background heartbeat entry (service start, task swipe,
     * boot, update, watchdog, app open): restore the stop latch,
     * reconnect the configured bot, drain owed replies and resume a
     * persisted continuous conversation — all without آرام opening
     * the app. Idempotent; safe to call every minute.
     */
    private val ensureRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * ANR root fix (آرام 2026-12-27 «EREN AGENT لا يستجيب»): this
     * entry is called from the main thread (activity, service
     * onStartCommand, alarm receiver) but touches encrypted storage,
     * pending queues and client construction. It now returns
     * immediately and does all work on IO, single-flight so the
     * minute alarm can never pile work onto a busy main thread.
     */
    @Volatile private var ensureStartedAtMs = 0L

    fun ensureBackground(ctx: Context, startService: Boolean = true) {
        val app = ctx.applicationContext
        if (startService) {
            AgentForegroundService.start(app, "${AppIdentity.NAME} يعمل بالخلفية")
        }
        // Wedge guard: a hung ensure must never silence every later
        // heartbeat (the ear then only revives when آرام opens the
        // app — his live failure twice). Stale flag is force-reset.
        if (!ensureRunning.compareAndSet(false, true)) {
            if (System.currentTimeMillis() - ensureStartedAtMs < 180_000L) return
            ensureRunning.set(false)
            if (!ensureRunning.compareAndSet(false, true)) return
        }
        ensureStartedAtMs = System.currentTimeMillis()
        scope.launch(Dispatchers.IO) {
            try {
                withTimeoutOrNull(120_000L) { ensureBackgroundWork(app) }
            } finally { ensureRunning.set(false) }
        }
    }

    /**
     * Awaited ensure for alarm/boot/worker entries (آرام 2026-12-27:
     * «لازم يراسل حتى لو التطبيق ما مفتوح» — acceptance criterion
     * one). Fire-and-forget was a root: onReceive/doWork returned,
     * the process became cached and the OEM killed it before the
     * ear ever polled. Callers now hold the process (goAsync /
     * worker) until the bot is re-raised and owed replies drain,
     * bounded so no entry can hang the system.
     */
    suspend fun ensureBackgroundNow(ctx: Context, drainBudgetMs: Long = 45_000L) {
        val app = ctx.applicationContext
        AgentForegroundService.start(app, "${AppIdentity.NAME} يعمل بالخلفية")
        ensureBackground(app, startService = false)
        val deadline = System.currentTimeMillis() + drainBudgetMs
        while (System.currentTimeMillis() < deadline) {
            val owed = BackgroundState.loadPending(app).isNotEmpty()
            val earReady = (clientFor(app, ConnectorId.TELEGRAM)
                as? TelegramBotClient)?.let {
                it.loginState().stage == LoginStage.READY
            } ?: true
            if (!owed && earReady && !ensureRunning.get()) break
            if (owed) drainAllPending(app)
            delay(2_000L)
        }
        BackgroundAlarm.scheduleChain(app)
    }

    private fun ensureBackgroundWork(app: Context) {
        if (!backgroundEnsured) {
            backgroundEnsured = true
            AppState.stopLatched.value = BackgroundState.loadStop(app)
        }
        val ready = when (SecretStore.telegramMode(app)) {
            TelegramMode.BOT -> SecretStore.botReady(app)
            TelegramMode.PERSONAL -> SecretStore.telegramReady(app) &&
                SecretStore.proxyConfigured(app)
        }
        // The ear runs whenever the bot is configured, brain or not:
        // messages must be heard in background the moment the phone
        // has net (آرام 2026-12-27 live failure). Replies compose
        // when the brain answers; hearing never waits for it.
        if (BackgroundPolicy.shouldResume(ready)) {
            resumeConfigured(app, ConnectorId.TELEGRAM)
        }
        // Dead-ear detection: READY on paper but no successful poll
        // for 3 minutes (Tor/OEM froze the loop) — restart it here,
        // from the heartbeat, without آرام opening anything.
        (clientFor(app, ConnectorId.TELEGRAM) as? TelegramBotClient)
            ?.let { bc ->
                when {
                    bc.pollStale(System.currentTimeMillis()) ->
                        bc.forceRestartPolling()
                    // A FAILED ear is re-raised by the heartbeat too;
                    // it must never wait for آرام to open the app.
                    bc.loginState().stage == LoginStage.FAILED &&
                        SecretStore.botReady(app) &&
                        !AppState.stopLatched.value -> {
                        connectJobs[ConnectorId.TELEGRAM]?.cancel()
                        connectJobs.remove(ConnectorId.TELEGRAM)
                        AppState.setConnector(ConnectorState(
                            ConnectorId.TELEGRAM,
                            ConnectorPhase.DISCONNECTED, "أعيد الاتصال بالخلفية"))
                        resumeConfigured(app, ConnectorId.TELEGRAM)
                    }
                }
            }
        BackgroundAlarm.scheduleChain(app)
        drainAllPending(app)
        // Living daily memory summary + proactive initiation ride
        // the same heartbeat, throttled and off the reply path so
        // the proven background ear is never slowed by them.
        maybeDailyAndProactive(app)
        val persisted = BackgroundState.loadContract(app)
        if (BackgroundPolicy.shouldResumeContract(
                persisted, AppState.stopLatched.value,
                executeJob?.isActive == true)) {
            execute(app, persisted!!, resume = true)
        }
    }

    @Volatile private var lastDailyProactiveCheckMs = 0L
    private fun maybeDailyAndProactive(app: Context) {
        val now = System.currentTimeMillis()
        if (now - lastDailyProactiveCheckMs < 10 * 60_000L) return
        lastDailyProactiveCheckMs = now
        scope.launch {
            runCatching { DailyMemory.maybeSummarize(app) }
            runCatching { maybeProactive(app) }
        }
    }

    /**
     * Proactive initiation (آرام 2026-12-27): 60% daily chance each
     * for the real فاطمة @angelfof and آرام @RO_GY, only to started
     * private chats, smart from memory, evidence in the control
     * room only after Telegram confirms the send.
     */
    private suspend fun maybeProactive(app: Context) {
        if (AppState.stopLatched.value) return
        if (SecretStore.telegramMode(app) != TelegramMode.BOT) return
        val bc = clientFor(app, ConnectorId.TELEGRAM) as? TelegramBotClient
            ?: return
        if (bc.loginState().stage != LoginStage.READY) return
        val now = System.currentTimeMillis()
        for (chat in ProactiveRegistry.all(app)) {
            if (!ProactivePolicy.shouldInitiate(
                    chat.username, now, chat.lastIncomingMs,
                    chat.lastProactiveMs, chat.unansweredProactive,
                    chat.optedOut, started = true)) continue
            val composed = BrainClient.composeProactive(
                app, chat.name, chat.username,
                PersonMemory.load(app, chat.chatId))
            val text = composed.getOrNull()?.trim().orEmpty()
            if (text.isBlank() || !ContractGuard.replyAllowed(text)) {
                AppState.step(app, "تعذرت صياغة مبادرة لـ${chat.name} " +
                    "(@${chat.username}): " +
                    (composed.exceptionOrNull()?.message ?: "رد فارغ"))
                continue
            }
            val clean = DialectPolicy.iraqize(text)
            bc.sendTyping(chat.chatId)
            val sent = bc.sendProactive(chat.chatId, clean)
            if (sent.isSuccess) {
                ProactiveRegistry.markInitiated(app, chat.chatId)
                PersonMemory.remember(app, chat.chatId, chat.name,
                    "[بادر إيرين بالرسالة]", clean)
                DailyMemory.record(app, "مبادرة إيرين",
                    "${chat.name} (@${chat.username})", clean)
                AppState.step(app, "بادر إيرين برسالة إلى ${chat.name} " +
                    "(@${chat.username}) — معرف الرسالة ${sent.getOrNull()}")
            } else {
                val why = sent.exceptionOrNull()?.message.orEmpty()
                if (why.contains("Start") || why.contains("حظر"))
                    ProactiveRegistry.markBlocked(app, chat.chatId)
                AppState.step(app, "فشلت مبادرة إيرين إلى ${chat.name} " +
                    "(@${chat.username}): $why")
            }
        }
    }

    /** Login steps from settings, inside EREN AGENT only. */
    const val CONNECT_TIMEOUT_MS = 240_000L // Tor bootstrap (150s) + retry/fallback + getMe

    fun submitLogin(ctx: Context, connector: ConnectorId, kind: String, value: String) {
        val client = clientFor(ctx, connector) ?: return
        scope.launch {
            val r = when (kind) {
                "phone" -> client.submitPhone(value)
                "code" -> client.submitCode(value)
                else -> client.submitPassword(value)
            }
            r.onFailure { AppState.addMessage(ctx, false, "فشل تسجيل الدخول: ${it.message}") }
        }
    }
}

/**
 * Always-on foreground service (آرام 2026-12-27: «ما يشتغل بالخلفية
 * لازم ابقى داخل تطبيق ايرين يلا يدز الجواب، اذا اغادر يتوقف»).
 * Root system, not a patch: sticky FGS with stopWithTask=false, a
 * partial WakeLock, a one-minute heartbeat that re-ensures the bot /
 * owed replies / persisted conversation, restart on task removal and
 * on destroy via AlarmManager, plus a WorkManager watchdog below.
 * Honest limit: force-stop from system settings stops everything
 * until آرام opens the app again — Android allows nothing else.
 */
class AgentForegroundService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private var heartbeat: Job? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        runCatching {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "EREN:agent")?.apply {
                setReferenceCounted(false); acquire()
            }
            val wm = applicationContext.getSystemService(
                android.net.wifi.WifiManager::class.java)
            @Suppress("DEPRECATION")
            wifiLock = wm?.createWifiLock(
                android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                "EREN:agent")?.apply {
                setReferenceCounted(false); acquire()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return runCatching { startForegroundGuarded(intent) }
            .getOrElse { scheduleRestart(applicationContext); START_STICKY }
    }

    private fun startForegroundGuarded(intent: Intent?): Int {
        if (intent?.action == ACTION_STOP) {
            // Stop the work, keep the ear: the service stays alive so
            // a new order / owner message is heard without reopening.
            runCatching { AgentEngine.stopAll(applicationContext, "أوقفته من الإشعار.") }
        }
        val text = if (intent?.action == ACTION_STOP) "${AppIdentity.NAME} متوقف بأمرك"
            else intent?.getStringExtra("text") ?: "${AppIdentity.NAME} يعمل بالخلفية"
        val nm = getSystemService(NotificationManager::class.java)
            ?: return START_STICKY
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, AppIdentity.NAME,
                NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "وكيل التواصل يعمل بالخلفية"
                setShowBadge(false)
            })
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, AgentForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val openIntent = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(AppIdentity.NAME)
            .setContentText(text)
            .setSubText("Aram Aoyal")
            .setColor(0xFF8A3324.toInt())
            .setContentIntent(openIntent)
            .addAction(0, "توقف", stopIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
        val promoted = runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(7, notification,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(7, notification)
            }
            true
        }.getOrDefault(false)
        if (!promoted) scheduleRestart(applicationContext)
        // Heartbeat: re-ensure bot connection, owed replies and the
        // persisted conversation every minute, forever, in background.
        if (heartbeat?.isActive != true) {
            heartbeat = serviceScope.launch {
                while (true) {
                    runCatching {
                        AgentEngine.ensureBackground(applicationContext, startService = false)
                    }
                    delay(60_000)
                }
            }
        } else {
            runCatching {
                AgentEngine.ensureBackground(applicationContext, startService = false)
            }
        }
        BackgroundWatchdog.schedule(applicationContext)
        return START_STICKY
    }

    /** Swiping EREN AGENT from recents must never stop the agent. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        scheduleRestart(applicationContext)
        runCatching {
            AgentEngine.ensureBackground(applicationContext, startService = false)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        heartbeat?.cancel(); heartbeat = null
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        // Killed by the system/OEM: come back by ourselves.
        scheduleRestart(applicationContext)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "nexora_agent"
        private const val ACTION_STOP = "com.aram.nexora.STOP"
        fun start(ctx: Context, text: String) {
            runCatching {
                val i = Intent(ctx, AgentForegroundService::class.java).putExtra("text", text)
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            }.onFailure { scheduleRestart(ctx) }
        }
        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, AgentForegroundService::class.java))
        }
        /** Alarm restart that survives Doze and task removal. */
        fun scheduleRestart(ctx: Context) {
            runCatching {
                val am = ctx.getSystemService(AlarmManager::class.java) ?: return
                val pi = PendingIntent.getService(
                    ctx, 9,
                    Intent(ctx, AgentForegroundService::class.java)
                        .putExtra("text", "${AppIdentity.NAME} يعمل بالخلفية"),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                val at = SystemClock.elapsedRealtime() + 2_000
                // Exact alarm: precise wakeup + foreground-service
                // start exemption on Android 12+, so a killed agent
                // re-raises itself with the app closed.
                if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
                    am.setExactAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
                } else {
                    am.setAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
                }
            }
            BackgroundWatchdog.schedule(ctx)
        }
    }
}

/** WorkManager watchdog: periodic (15 min) + one-time expedited
 *  re-raise of the foreground service and engine, even if the
 *  process was killed while آرام was away. */
class BackgroundWatchdogWorker(
    ctx: Context, params: WorkerParameters,
) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        // Awaited, not fire-and-forget: returning at once let the
        // system kill the process before the ear polled.
        runCatching {
            AgentEngine.ensureBackgroundNow(applicationContext, 120_000L)
        }
        return Result.success()
    }
}

object BackgroundWatchdog {
    fun schedule(ctx: Context) {
        runCatching {
            val wm = WorkManager.getInstance(ctx.applicationContext)
            wm.enqueueUniquePeriodicWork(
                "eren_background_watchdog",
                ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<BackgroundWatchdogWorker>(
                    15, TimeUnit.MINUTES).build())
            wm.enqueue(
                OneTimeWorkRequestBuilder<BackgroundWatchdogWorker>()
                    .setInitialDelay(1, TimeUnit.MINUTES).build())
        }
    }
}

/** Manual WorkManager init (androidx.startup provider is removed in
 *  the manifest for the 2.1.0 launch-crash root). Guarded: a watchdog
 *  failure must never take the process down before the UI. */
class ErenApplication : android.app.Application() {
    override fun onCreate() {
        super.onCreate()
        runCatching {
            WorkManager.initialize(this, androidx.work.Configuration.Builder().build())
        }
        runCatching { BackgroundWatchdog.schedule(this) }
        runCatching { BackgroundAlarm.scheduleChain(this) }
        // Any process start (alarm, worker, boot, OEM relaunch)
        // re-raises the ear immediately, not only an app open.
        runCatching { AgentEngine.ensureBackground(this) }
    }
}

/**
 * One-minute alarm chain (آرام 2026-12-27: «لازم يراسل حتى لو
 * التطبيق ما مفتوح، المهم تلفونه متصل بالنت»). Independent of the
 * process: every minute the alarm wakes the phone, re-raises the
 * foreground service, re-ensures the bot ear and owed replies, and
 * schedules the next minute — even if the OEM killed the process
 * while آرام was away. Exact when Android permits, allow-while-idle
 * otherwise. Force-stop from system settings remains the one honest
 * limit Android imposes on every app.
 */
class BackgroundAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        BackgroundAlarm.scheduleChain(context)
        // goAsync + WakeLock + awaited ensure: the process is held
        // until the service is re-raised, the ear polls and owed
        // replies drain. Returning instantly was a root of the
        // closed-app silence (cached process killed by the OEM).
        val pending = goAsync()
        val app = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            val wl = runCatching {
                app.getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EREN:alarm")
                    ?.apply { setReferenceCounted(false); acquire(60_000L) }
            }.getOrNull()
            try {
                runCatching { AgentEngine.ensureBackgroundNow(app) }
            } finally {
                runCatching { if (wl?.isHeld == true) wl.release() }
                pending.finish()
            }
        }
    }
}

object BackgroundAlarm {
    fun scheduleChain(ctx: Context) {
        runCatching {
            val am = ctx.getSystemService(AlarmManager::class.java) ?: return
            val pi = PendingIntent.getBroadcast(
                ctx, 11,
                Intent(ctx, BackgroundAlarmReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE)
            val at = SystemClock.elapsedRealtime() + 60_000L
            val exact = Build.VERSION.SDK_INT < 31 ||
                am.canScheduleExactAlarms()
            if (exact) {
                am.setExactAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            } else {
                am.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            }
        }
    }
}

/** Luxury EREN AGENT notifications for real events only, de-duplicated. */
object ErenNotifier {
    private const val CHANNEL = "eren_events"
    private val lastSent = HashMap<String, Long>()
    @Synchronized
    fun notify(ctx: Context, title: String, text: String) {
        runCatching { notifyGuarded(ctx, title, text) }
    }

    private fun notifyGuarded(ctx: Context, title: String, text: String) {
        val key = "$title|$text"
        val now = System.currentTimeMillis()
        if (now - (lastSent[key] ?: 0L) < 60_000L) return
        lastSent[key] = now
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel(
            CHANNEL, "EREN AGENT", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "أحداث الوكيل الحقيقية"
        })
        val open = PendingIntent.getActivity(ctx, 3,
            Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSubText("EREN AGENT • Aram Aoyal")
            .setColor(0xFF8A3324.toInt())
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify((now % 100000).toInt() + 100, n) }
    }
}

/** Restart the always-on agent after reboot / app update. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        // FGS launch from boot can be restricted on modern Android;
        // failure must never crash the process. Awaited via goAsync
        // so the ear resumes after reboot/update with no app open.
        BackgroundAlarm.scheduleChain(context)
        runCatching { BackgroundWatchdog.schedule(context) }
        val pending = goAsync()
        val app = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                runCatching { AgentEngine.ensureBackgroundNow(app) }
            } finally { pending.finish() }
        }
    }
}
