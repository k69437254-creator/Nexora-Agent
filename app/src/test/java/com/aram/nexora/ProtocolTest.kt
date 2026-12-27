package com.aram.nexora

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** Scenario tests over a fake protocol client: the exact flows آرام
 * ordered, with protocol message ids as evidence. */
class ProtocolTest {

    class FakeClient(
        override val connector: ConnectorId = ConnectorId.TELEGRAM,
        var login: LoginState = LoginState(LoginStage.READY, "", "آرام"),
        val chatList: List<ProtoChat> = listOf(
            ProtoChat("1", "My Fish", "myfish"),
            ProtoChat("2", "سارة محمد", "sara"),
        ),
        var historyMessages: MutableList<ProtoMessage> = mutableListOf(
            ProtoMessage("10", "1", false, "هلا، وينك؟", 1_000, "My Fish"),
        ),
    ) : ChatProtocolClient {
        val bus = ProtoEventBus()
        override val events = bus.events
        val sent = mutableListOf<Pair<String, String>>()
        val photos = mutableListOf<Pair<String, String>>()
        private var nextId = 100L
        override fun loginState() = login
        override suspend fun start() = login
        override suspend fun submitPhone(phone: String) = Result.success(Unit)
        override suspend fun submitCode(code: String) = Result.success(Unit)
        override suspend fun submitPassword(password: String) = Result.success(Unit)
        override suspend fun chats(limit: Int) = Result.success(chatList)
        override suspend fun searchChats(query: String): Result<List<ProtoChat>> {
            val q = ContractGuard.normalize(query.removePrefix("@"))
            return Result.success(chatList.filter {
                ContractGuard.normalize(it.title).contains(q) ||
                    ContractGuard.normalize(it.username).contains(q)
            })
        }
        override suspend fun history(chatId: String, limit: Int) =
            Result.success(historyMessages.filter { it.chatId == chatId })
        override suspend fun sendText(chatId: String, text: String): Result<String> {
            sent += chatId to text
            val id = (nextId++).toString()
            historyMessages += ProtoMessage(id, chatId, true, text,
                System.currentTimeMillis())
            return Result.success(id)
        }
        override suspend fun sendPhoto(chatId: String, uri: String, caption: String): Result<String> {
            photos += chatId to uri
            val id = (nextId++).toString()
            historyMessages += ProtoMessage(id, chatId, true, caption.ifBlank { "[صورة]" },
                System.currentTimeMillis())
            return Result.success(id)
        }
        override fun stop() {}
        fun arrive(chatId: String, text: String) {
            val m = ProtoMessage((nextId++).toString(), chatId, false, text,
                System.currentTimeMillis() + sent.size, "My Fish")
            historyMessages += m
            bus.emit(ProtoEvent.MessageArrived(m))
        }
    }

    private fun executor(client: FakeClient, stopped: () -> Boolean = { false }) =
        ConversationExecutor(
            client = client,
            composeReply = { _, last, _ -> Result.success("رد على: $last") },
            isStopped = stopped,
        )

    @Test fun replyToPersonByNameWithEvidenceId() = runBlocking {
        val client = FakeClient()
        val contract = TaskContract("t", "افتح المحادثات وقم بالرد على my fish",
            ConnectorId.TELEGRAM, person = "my fish",
            action = AgentAction.REPLY_PERSON, continuous = false, openInbox = true)
        val outcome = executor(client).execute(contract)
        assertTrue(outcome.failure, outcome.ok)
        assertEquals("1", outcome.chat?.id)
        assertEquals(1, outcome.sentIds.size)
        assertEquals("1", client.sent.first().first)
    }

    @Test fun messageExactTextNeverAltered() = runBlocking {
        val client = FakeClient()
        val contract = TaskContract("t", "راسل @sara وگول لها هلا بالضبط",
            ConnectorId.TELEGRAM, person = "@sara", message = "هلا بالضبط",
            action = AgentAction.MESSAGE)
        val outcome = executor(client).execute(contract)
        assertTrue(outcome.ok)
        assertEquals("2" to "هلا بالضبط", client.sent.first())
    }

    @Test fun unknownPersonSendsNothing() = runBlocking {
        val client = FakeClient()
        val contract = TaskContract("t", "راسل غريب", ConnectorId.TELEGRAM,
            person = "غريب تماماً", message = "هلا", action = AgentAction.MESSAGE)
        val outcome = executor(client).execute(contract)
        assertFalse(outcome.ok)
        assertTrue(client.sent.isEmpty())
    }

    @Test fun notLoggedInSendsNothing() = runBlocking {
        val client = FakeClient(login = LoginState(LoginStage.WAIT_CODE, "أدخل الرمز"))
        val contract = TaskContract("t", "راسل @sara", ConnectorId.TELEGRAM,
            person = "@sara", message = "هلا", action = AgentAction.MESSAGE)
        val outcome = executor(client).execute(contract)
        assertFalse(outcome.ok)
        assertTrue(client.sent.isEmpty())
    }

    @Test fun continuousRepliesSameChatUntilStop() = runBlocking {
        kotlinx.coroutines.withTimeout(15_000) { continuousScenario() }
    }

    private suspend fun continuousScenario() = kotlinx.coroutines.coroutineScope {
        val client = FakeClient()
        var stopped = false
        val contract = TaskContract("t", "رد على my fish واستمر وياه",
            ConnectorId.TELEGRAM, person = "my fish",
            action = AgentAction.REPLY_PERSON, continuous = true, openInbox = true)
        val job = launch {
            try { executor(client) { stopped }.execute(contract) }
            catch (e: ConversationStopped) { /* expected */ }
        }
        // Wait for the first reply, then two incoming messages.
        while (client.sent.isEmpty()) kotlinx.coroutines.delay(10)
        client.arrive("1", "تمام، وبعدين؟")
        while (client.sent.size < 2) kotlinx.coroutines.delay(10)
        client.arrive("2", "رسالة من غير شخص") // must be ignored
        client.arrive("1", "زين، كمل")
        while (client.sent.size < 3) kotlinx.coroutines.delay(10)
        assertTrue(client.sent.all { it.first == "1" })
        stopped = true
        client.arrive("1", "وين رحت؟")
        job.join()
        assertEquals(3, client.sent.size)
    }

    @Test fun guidanceAndPhotoEnterContinuousConversation() = runBlocking {
        kotlinx.coroutines.withTimeout(15_000) {
            val client = FakeClient()
            var stopped = false
            val guidance = kotlinx.coroutines.flow.MutableSharedFlow<Guidance>(extraBufferCapacity = 8)
            val contract = TaskContract("t", "راسل my fish واحكيله عن برشلونة",
                ConnectorId.TELEGRAM, person = "my fish", action = AgentAction.MESSAGE,
                continuous = true, topic = "برشلونة")
            val exec = ConversationExecutor(client,
                composeReply = { _, last, _ -> Result.success("رد: $last") },
                isStopped = { stopped }, guidance = guidance)
            val job = launch { try { exec.execute(contract) } catch (e: ConversationStopped) {} }
            while (client.sent.isEmpty()) kotlinx.coroutines.delay(10)
            guidance.emit(Guidance("اسأله عن المباراة"))
            while (client.sent.size < 2) kotlinx.coroutines.delay(10)
            guidance.emit(Guidance("", "content://photo/1", "photo.jpg"))
            while (client.photos.isEmpty()) kotlinx.coroutines.delay(10)
            client.arrive("1", "تمام")
            while (client.sent.size < 3) kotlinx.coroutines.delay(10)
            assertEquals("1" to "content://photo/1", client.photos.first())
            stopped = true; job.join()
        }
    }

    @Test fun introduceOrderOpensConversationNeverSilentWait() = runBlocking {
        kotlinx.coroutines.withTimeout(15_000) {
            val client = FakeClient(chatList = listOf(
                ProtoChat("9", "Aram Aoyal", "aram")), historyMessages = mutableListOf())
            var stopped = false
            val contract = TaskContract("t", "راسل Aram Aoyal وعرفه عن نفسك",
                ConnectorId.TELEGRAM, person = "Aram Aoyal",
                action = AgentAction.MESSAGE, continuous = true,
                topic = IntentRouter.extractTopic("راسل Aram Aoyal وعرفه عن نفسك"))
            val job = launch {
                try { executor(client) { stopped }.execute(contract) }
                catch (e: ConversationStopped) {}
            }
            while (client.sent.isEmpty()) kotlinx.coroutines.delay(10)
            assertEquals("9", client.sent.first().first)
            assertTrue(client.sent.first().second.contains("عرّف بنفسك"))
            client.arrive("9", "هلا إيرين")
            while (client.sent.size < 2) kotlinx.coroutines.delay(10)
            stopped = true; job.join()
        }
    }

    @Test fun messageWithoutLiteralTextStillOpens() = runBlocking {
        val client = FakeClient()
        val contract = TaskContract("t", "راسل my fish", ConnectorId.TELEGRAM,
            person = "my fish", action = AgentAction.MESSAGE, continuous = false)
        val outcome = executor(client).execute(contract)
        assertTrue(outcome.failure, outcome.ok)
        assertEquals(1, client.sent.size)
    }

    @Test fun guidanceDeliveredVerbatimWhenComposeFails() = runBlocking {
        kotlinx.coroutines.withTimeout(15_000) {
            val client = FakeClient()
            var stopped = false
            val guidance = kotlinx.coroutines.flow.MutableSharedFlow<Guidance>(extraBufferCapacity = 8)
            val contract = TaskContract("t", "راسل my fish واحكيله عن برشلونة",
                ConnectorId.TELEGRAM, person = "my fish", action = AgentAction.MESSAGE,
                continuous = true, topic = "برشلونة")
            var calls = 0
            val exec = ConversationExecutor(client,
                composeReply = { _, last, _ ->
                    calls++
                    if (calls == 1) Result.success("بداية: $last")
                    else Result.failure(IllegalStateException("brain down"))
                },
                isStopped = { stopped }, guidance = guidance)
            val job = launch { try { exec.execute(contract) } catch (e: ConversationStopped) {} }
            while (client.sent.isEmpty()) kotlinx.coroutines.delay(10)
            guidance.emit(Guidance("المباراة باجر الساعة تسعة"))
            while (client.sent.size < 2) kotlinx.coroutines.delay(10)
            assertEquals("المباراة باجر الساعة تسعة", client.sent[1].second)
            stopped = true; job.join()
        }
    }

    @Test fun stopEndsSilentContinuousConversation() = runBlocking {
        kotlinx.coroutines.withTimeout(15_000) {
            val client = FakeClient()
            var stopped = false
            val contract = TaskContract("t", "رد على my fish واستمر وياه",
                ConnectorId.TELEGRAM, person = "my fish",
                action = AgentAction.REPLY_PERSON, continuous = true, openInbox = true)
            val job = launch {
                try { executor(client) { stopped }.execute(contract) }
                catch (e: ConversationStopped) { /* expected */ }
            }
            while (client.sent.isEmpty()) kotlinx.coroutines.delay(10)
            stopped = true
            job.join()
            assertEquals(1, client.sent.size)
        }
    }
}
