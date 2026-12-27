package com.aram.nexora

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Background protocol layer (EREN AGENT 2.0). آرام's fixed condition:
 * «ممنوع ينقلني للتطبيق» — the agent works through the service protocol
 * inside EREN AGENT itself. No Accessibility control, no launching the real
 * app, no WebView session. Connected is claimed only from protocol
 * evidence (authorization state + own account), and a sent message only
 * from its real protocol message id.
 */

enum class LoginStage {
    NOT_STARTED, NEEDS_SETUP, WAIT_PHONE, WAIT_CODE, WAIT_PASSWORD,
    WAIT_PAIRING, CONNECTING, READY, FAILED, DEFERRED,
}

data class LoginState(
    val stage: LoginStage = LoginStage.NOT_STARTED,
    val detail: String = "",
    val accountName: String = "",
)

data class ProtoChat(
    val id: String,
    val title: String,
    val username: String = "",
    val isPrivate: Boolean = true,
    val lastMessage: String = "",
    val unread: Int = 0,
)

data class ProtoMessage(
    val id: String,
    val chatId: String,
    val outgoing: Boolean,
    val text: String,
    val atMs: Long,
    val senderName: String = "",
    /** Telegram photo file_id when the message carries an image. */
    val photoFileId: String = "",
    /** Group/channel metadata (Bot API): reply target, sender chat. */
    val replyToMessageId: String = "",
    val replyToBot: Boolean = false,
    val senderChatId: String = "",
    val senderChatType: String = "",
    val isAutomaticForward: Boolean = false,
    val replyToSenderChatId: String = "",
    val replyToAutomaticForward: Boolean = false,
    /** Telegram user id of the sender (profile photo / gender cues). */
    val senderId: String = "",
    /** Telegram voice/audio file_id when the message is a voice note. */
    val voiceFileId: String = "",
    /** Sender's Telegram username (from.username): the only proof
     *  for the real آرام @RO_GY / فاطمة @angelfof accounts. */
    val senderUsername: String = "",
    /** Username of the author of the replied-to message: a reply
     *  abusing آرام (@RO_GY) triggers group defence. */
    val replyToSenderUsername: String = "",
)

sealed interface ProtoEvent {
    data class LoginChanged(val state: LoginState) : ProtoEvent
    data class MessageArrived(val message: ProtoMessage) : ProtoEvent
    data class MessageSent(val chatId: String, val messageId: String, val atMs: Long) : ProtoEvent
    data class Step(val text: String) : ProtoEvent
    /** Bot was added/promoted/removed in a group or channel. */
    data class ChatMembership(val chat: ProtoChat, val chatType: String,
                              val status: String, val canPost: Boolean) : ProtoEvent
}

/** One background chat protocol (Telegram TDLib, WhatsApp linked device). */
interface ChatProtocolClient {
    val connector: ConnectorId
    val events: SharedFlow<ProtoEvent>
    fun loginState(): LoginState
    /** Start the client (idempotent). Returns the resulting login state. */
    suspend fun start(): LoginState
    suspend fun submitPhone(phone: String): Result<Unit>
    suspend fun submitCode(code: String): Result<Unit>
    suspend fun submitPassword(password: String): Result<Unit>
    suspend fun chats(limit: Int = 60): Result<List<ProtoChat>>
    suspend fun searchChats(query: String): Result<List<ProtoChat>>
    suspend fun history(chatId: String, limit: Int = 30): Result<List<ProtoMessage>>
    /** Returns the real protocol message id. */
    suspend fun sendText(chatId: String, text: String): Result<String>
    /** Forward آرام's image to this chat; returns real message id. */
    suspend fun sendPhoto(chatId: String, uri: String, caption: String = ""): Result<String> =
        Result.failure(IllegalStateException("إرسال الصور غير متاح بهذا الموصل بعد."))
    fun stop()
}

/**
 * Locked-conversation executor over a protocol client. Pure decision
 * logic: identity is verified against the contract before any send,
 * replies stay in the same chat, every claim needs a protocol message
 * id, and «توقف» (stop flag) ends the loop at once.
 */
class ConversationExecutor(
    private val client: ChatProtocolClient,
    private val composeReply: suspend (contract: TaskContract, last: String, history: String) -> Result<String>,
    private val onStep: (String) -> Unit = {},
    private val onSurface: (chat: ProtoChat?, messages: List<ProtoMessage>) -> Unit = { _, _ -> },
    private val isStopped: () -> Boolean = { false },
    private val guidance: SharedFlow<Guidance> = MutableSharedFlow(),
    private val isOwnerChat: (String) -> Boolean = { false },
    private val composeOwnerReply: suspend (contract: TaskContract, last: String, history: String) -> Result<String> = composeReply,
) {
    data class Outcome(
        val ok: Boolean,
        val chat: ProtoChat? = null,
        val sentIds: List<String> = emptyList(),
        val failure: String = "",
    )

    /** Find exactly the contract's person; ambiguity or mismatch blocks. */
    suspend fun resolveChat(contract: TaskContract): Result<ProtoChat> {
        val person = contract.person?.trim().orEmpty()
        if (person.isBlank()) return Result.failure(IllegalStateException("لم يُذكر الشخص."))
        val handle = person.removePrefix("@")
        val candidates = LinkedHashMap<String, ProtoChat>()
        client.searchChats(person).getOrNull()?.forEach { candidates[it.id] = it }
        if (candidates.isEmpty()) client.searchChats(handle).getOrNull()?.forEach { candidates[it.id] = it }
        if (candidates.isEmpty()) client.chats().getOrNull()?.forEach { candidates[it.id] = it }
        val list = candidates.values.toList()
        val exact = list.filter {
            ContractGuard.normalize(it.username.removePrefix("@")) == ContractGuard.normalize(handle) ||
                ContractGuard.normalize(it.title) == ContractGuard.normalize(person)
        }
        val matches = exact.ifEmpty { list.filter { ContractGuard.personMatches(person, it.title) ||
            ContractGuard.personMatches(person, "@" + it.username) } }
        return when {
            matches.size == 1 -> Result.success(matches.first())
            matches.size > 1 -> Result.failure(IllegalStateException(
                "وجدت أكثر من محادثة تطابق «$person» (${matches.joinToString("، ") { it.title }}). لم أرسل شيئاً حتى لا أراسل غير شخص."))
            else -> Result.failure(IllegalStateException(
                "ما وجدت محادثة «$person» داخل ${contract.connector.displayName}. لم أرسل شيئاً."))
        }
    }

    private suspend fun composeFor(chat: ProtoChat, contract: TaskContract, last: String, history: String) =
        if (isOwnerChat(chat.id)) composeOwnerReply(contract, last, history)
        else composeReply(contract, last, history)

    /**
     * Subscription handshake BEFORE anything is sent: a continuous
     * conversation subscribes to protocol events and owner guidance
     * first and buffers them, so a reply (or guidance/photo) arriving
     * immediately after the first message can never be lost to a
     * not-yet-registered collector. That lost-event race stalled the
     * conversation forever (and hung CI); it is fixed at the root.
     */
    suspend fun execute(contract: TaskContract, resume: Boolean = false): Outcome = coroutineScope {
        val incoming = Channel<Any>(64)
        val collectors = if (contract.continuous) {
            val eventsReady = CompletableDeferred<Unit>()
            val guidanceReady = CompletableDeferred<Unit>()
            val jobs = listOf(
                launch {
                    client.events.onSubscription { eventsReady.complete(Unit) }
                        .collect { incoming.send(it) }
                },
                launch {
                    guidance.onSubscription { guidanceReady.complete(Unit) }
                        .collect { incoming.send(it) }
                },
            )
            eventsReady.await(); guidanceReady.await()
            jobs
        } else emptyList()
        try {
            executeInternal(contract, incoming, resume)
        } finally {
            collectors.forEach { it.cancel() }
        }
    }

    private suspend fun executeInternal(
        contract: TaskContract,
        incoming: Channel<Any>,
        resume: Boolean = false,
    ): Outcome {
        val login = client.loginState()
        if (login.stage != LoginStage.READY) {
            return Outcome(false, failure = login.detail.ifBlank {
                "${contract.connector.displayName} غير مسجل الدخول داخل EREN AGENT بعد." })
        }
        onStep("أبحث عن محادثة ${contract.person} داخل ${contract.connector.displayName}…")
        val chat = resolveChat(contract).getOrElse {
            return Outcome(false, failure = it.message ?: "تعذر إيجاد المحادثة.")
        }
        // Independent identity check before anything is sent.
        if (!ContractGuard.personMatches(contract.person, chat.title) &&
            !ContractGuard.personMatches(contract.person, "@" + chat.username)) {
            return Outcome(false, chat, failure =
                "المحادثة المفتوحة (${chat.title}) ليست محادثة ${contract.person}. توقفت ولم أرسل.")
        }
        onStep("فتحت محادثة ${chat.title} داخل EREN AGENT.")
        val history = client.history(chat.id).getOrElse { emptyList() }
        onSurface(chat, history)
        val sent = mutableListOf<String>()

        // Resume after process death: never re-send the opening. If
        // the person's last message is still unanswered, answer it;
        // otherwise go straight back to waiting for their reply.
        val unanswered = if (resume) {
            val lastIn = history.lastOrNull { !it.outgoing }
            val lastOut = history.lastOrNull { it.outgoing }
            if (lastIn != null && (lastOut == null || lastIn.atMs > lastOut.atMs))
                lastIn else null
        } else null
        val firstText = if (resume) {
            unanswered?.let {
                composeFor(chat, contract, it.text, historyText(history)).getOrNull()
                    ?: OwnerFactsPolicy.directFactAnswer(it.text)
            }
        } else contract.message?.takeIf { it.isNotBlank() }
            ?: if (contract.action == AgentAction.REPLY_PERSON) {
                val last = history.lastOrNull { !it.outgoing }?.text.orEmpty()
                if (last.isBlank()) return Outcome(false, chat, failure =
                    "لا توجد رسالة جديدة من ${chat.title} للرد عليها.")
                composeFor(chat, contract, last, historyText(history)).getOrElse {
                    return Outcome(false, chat, failure = "تعذر صياغة الرد: ${it.message}")
                }
            } else {
                // A messaging order always opens the conversation. The
                // old null here waited silently forever when the order
                // carried an instruction instead of literal text/topic
                // («راسل Aram Aoyal وعرفه عن نفسك» live failure).
                val instruction = contract.topic?.takeIf { it.isNotBlank() }
                    ?: "نفّذ أمر آرام وابدأ المحادثة الآن: ${contract.originalOrder}"
                composeFor(chat, contract,
                    "ابدأ المحادثة معه الآن. تعليمات آرام: $instruction. اكتب أول رسالة فقط.",
                    historyText(history)).getOrElse {
                    // Deterministic opening fallback: brain failure must
                    // not turn an explicit order into silence.
                    if (instruction.contains("عرّف بنفسك") ||
                        contract.originalOrder.contains("عرفه عن نفسك")) {
                        "هلا ${chat.title}، أنا إيرين، وكيل آرام أويال. أردت أعرّفك بنفسي وأبدأ وياك محادثة."
                    } else if (!contract.topic.isNullOrBlank()) {
                        "هلا ${chat.title}، خلينا نحكي عن ${contract.topic}."
                    } else {
                        "هلا ${chat.title}، أنا إيرين. شلونك؟"
                    }
                }
            }

        if (firstText != null) {
            if (!ContractGuard.replyAllowed(firstText)) {
                return Outcome(false, chat, failure = "الرد المقترح غير صالح، لم أرسله.")
            }
            val id = client.sendText(chat.id, firstText).getOrElse {
                return Outcome(false, chat, failure = "فشل الإرسال: ${it.message}")
            }
            sent += id
            onStep("أرسلت إلى ${chat.title} — معرف الرسالة $id")
            onSurface(chat, client.history(chat.id).getOrElse { history })
        }

        if (!resume) contract.attachmentUri?.takeIf { it.isNotBlank() }?.let { uri ->
            val pid = client.sendPhoto(chat.id, uri).getOrElse {
                return Outcome(false, chat, sent, "فشل إرسال الصورة: ${it.message}")
            }
            sent += pid
            onStep("أرسلت الصورة إلى ${chat.title} — معرف الرسالة $pid")
            onSurface(chat, client.history(chat.id).getOrElse { history })
        }

        if (!contract.continuous) return Outcome(true, chat, sent)

        // Stay in this same conversation, answering each new incoming
        // message until آرام stops the work. No switching, ever.
        onStep("أبقى بمحادثة ${chat.title} وأرد كل ما يجاوب، حتى تقول توقف.")
        // Dedupe by real message id (history + handled), never by
        // timestamp: two replies in the same millisecond both count,
        // and a buffered event already in history is not answered twice.
        val seenIds = history.mapTo(HashSet()) { it.id }
        while (true) {
            if (isStopped()) throw ConversationStopped()
            // Poll the stop latch: «توقف» ends the conversation at
            // once even while the person stays silent.
            val item = withTimeoutOrNull(500) { incoming.receive() } ?: continue
            if (isStopped()) throw ConversationStopped()
            if (item is Guidance) {
                // آرام directs mid-conversation: say this / send this image,
                // immediately, inside the same continuous conversation.
                val recent = client.history(chat.id).getOrElse { history }
                if (!item.attachmentUri.isNullOrBlank()) {
                    val pid = client.sendPhoto(chat.id, item.attachmentUri, item.text).getOrElse {
                        onStep("فشل إرسال الصورة: ${it.message}"); null
                    } ?: continue
                    sent += pid
                    onStep("أرسلت صورتك إلى ${chat.title} — معرف الرسالة $pid")
                } else if (item.text.isNotBlank()) {
                    val directed = composeFor(chat, contract,
                        "توجيه آرام الآن، قل للشخص بصياغة طبيعية: ${item.text}",
                        historyText(recent)).getOrNull()
                        ?.takeIf { ContractGuard.replyAllowed(it) }
                        // Owner guidance is never dropped: if composing
                        // fails, his exact directed text is delivered.
                        ?: item.text.trim()
                    if (directed.isBlank() || !ContractGuard.replyAllowed(directed)) {
                        onStep("تعذرت صياغة توجيهك، أبقى بمحادثة ${chat.title}.")
                        continue
                    }
                    val id = client.sendText(chat.id, directed).getOrElse {
                        onStep("فشل إرسال توجيهك: ${it.message}"); null
                    } ?: continue
                    sent += id
                    onStep("قلت لـ${chat.title} ما وجّهتني به — معرف الرسالة $id")
                }
                onSurface(chat, client.history(chat.id).getOrElse { recent })
                continue
            }
            val event = item as ProtoEvent
            if (event is ProtoEvent.MessageArrived) {
                val msg = event.message
                if (msg.chatId != chat.id || msg.outgoing || !seenIds.add(msg.id)) continue
                onStep("وصل رد من ${chat.title}: ${msg.text.take(80)}")
                val recent = client.history(chat.id).getOrElse { history + msg }
                onSurface(chat, recent)
                val reply = composeFor(chat, contract, msg.text, historyText(recent)).getOrNull()
                if (reply.isNullOrBlank() || !ContractGuard.replyAllowed(reply)) {
                    onStep("تعذرت صياغة رد مناسب، أبقى منتظراً بمحادثة ${chat.title}.")
                    continue
                }
                if (isStopped()) throw ConversationStopped()
                val id = client.sendText(chat.id, reply).getOrElse {
                    onStep("فشل إرسال الرد: ${it.message}"); null
                } ?: continue
                sent += id
                onStep("رددت على ${chat.title} — معرف الرسالة $id")
                onSurface(chat, client.history(chat.id).getOrElse { recent })
            }
        }
        @Suppress("UNREACHABLE_CODE")
        return Outcome(true, chat, sent)
    }

    private fun historyText(messages: List<ProtoMessage>): String =
        messages.takeLast(40).joinToString("\n") {
            (if (it.outgoing) "أنا: " else "${it.senderName.ifBlank { "هو" }}: ") + it.text
        }
}

class ConversationStopped : Exception("stopped")

/** Shared event bus helper for protocol clients. */
class ProtoEventBus {
    private val flow = MutableSharedFlow<ProtoEvent>(extraBufferCapacity = 128)
    val events: SharedFlow<ProtoEvent> = flow.asSharedFlow()
    fun emit(event: ProtoEvent) { flow.tryEmit(event) }
}
