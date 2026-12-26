package com.aram.nexora

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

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
)

sealed interface ProtoEvent {
    data class LoginChanged(val state: LoginState) : ProtoEvent
    data class MessageArrived(val message: ProtoMessage) : ProtoEvent
    data class MessageSent(val chatId: String, val messageId: String, val atMs: Long) : ProtoEvent
    data class Step(val text: String) : ProtoEvent
}

/** One background chat protocol (Telegram TDLib, WhatsApp linked device). */
interface ChatProtocolClient {
    val connector: ConnectorId
    val events: Flow<ProtoEvent>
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

    suspend fun execute(contract: TaskContract): Outcome {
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

        val firstText = contract.message?.takeIf { it.isNotBlank() }
            ?: if (contract.action == AgentAction.REPLY_PERSON) {
                val last = history.lastOrNull { !it.outgoing }?.text.orEmpty()
                if (last.isBlank()) return Outcome(false, chat, failure =
                    "لا توجد رسالة جديدة من ${chat.title} للرد عليها.")
                composeReply(contract, last, historyText(history)).getOrElse {
                    return Outcome(false, chat, failure = "تعذر صياغة الرد: ${it.message}")
                }
            } else null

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

        if (!contract.continuous) return Outcome(true, chat, sent)

        // Stay in this same conversation, answering each new incoming
        // message until آرام stops the work. No switching, ever.
        onStep("أبقى بمحادثة ${chat.title} وأرد كل ما يجاوب، حتى تقول توقف.")
        var lastSeenId = history.maxOfOrNull { it.atMs } ?: 0L
        client.events.collect { event ->
            if (isStopped()) throw ConversationStopped()
            if (event is ProtoEvent.MessageArrived) {
                val msg = event.message
                if (msg.chatId != chat.id || msg.outgoing || msg.atMs <= lastSeenId) return@collect
                lastSeenId = msg.atMs
                onStep("وصل رد من ${chat.title}: ${msg.text.take(80)}")
                val recent = client.history(chat.id).getOrElse { history + msg }
                onSurface(chat, recent)
                val reply = composeReply(contract, msg.text, historyText(recent)).getOrNull()
                if (reply.isNullOrBlank() || !ContractGuard.replyAllowed(reply)) {
                    onStep("تعذرت صياغة رد مناسب، أبقى منتظراً بمحادثة ${chat.title}.")
                    return@collect
                }
                if (isStopped()) throw ConversationStopped()
                val id = client.sendText(chat.id, reply).getOrElse {
                    onStep("فشل إرسال الرد: ${it.message}")
                    return@collect
                }
                sent += id
                onStep("رددت على ${chat.title} — معرف الرسالة $id")
                onSurface(chat, client.history(chat.id).getOrElse { recent })
            }
        }
        return Outcome(true, chat, sent)
    }

    private fun historyText(messages: List<ProtoMessage>): String =
        messages.takeLast(16).joinToString("\n") {
            (if (it.outgoing) "أنا: " else "${it.senderName.ifBlank { "هو" }}: ") + it.text
        }
}

class ConversationStopped : Exception("stopped")

/** Shared event bus helper for protocol clients. */
class ProtoEventBus {
    private val flow = MutableSharedFlow<ProtoEvent>(extraBufferCapacity = 128)
    val events: Flow<ProtoEvent> = flow.asSharedFlow()
    fun emit(event: ProtoEvent) { flow.tryEmit(event) }
}
