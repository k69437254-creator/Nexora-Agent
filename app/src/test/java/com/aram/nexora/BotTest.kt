package com.aram.nexora

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Telegram bot mode scenarios + live-room/connect honesty. */
class BotTest {

    class FakeTransport : BotTransport {
        val calls = mutableListOf<String>()
        var updates = JSONArray()
        var sendCount = 0
        override suspend fun call(method: String, params: JSONObject): JSONObject {
            calls += method
            return when (method) {
                "getMe" -> JSONObject().put("result", JSONObject()
                    .put("id", 777L).put("is_bot", true)
                    .put("first_name", "EREN AGENT").put("username", "eren_agent_bot"))
                "getUpdates" -> JSONObject().put("result", updates)
                "sendMessage" -> {
                    sendCount++
                    JSONObject().put("result", JSONObject()
                        .put("message_id", 500L + sendCount)
                        .put("date", 1_700_000_000L)
                        .put("chat", JSONObject().put("id", params.optLong("chat_id"))))
                }
                else -> JSONObject().put("result", JSONObject())
            }
        }
    }

    private var savedOffset = 0L
    private fun bot(t: FakeTransport) = TelegramBotClient(
        ctx = null, transport = t, tokenReady = { true },
        loadOffset = { savedOffset }, saveOffset = { savedOffset = it }, autoPoll = false,
    )

    private fun update(id: Long, chatId: Long, title: String, text: String,
                       type: String = "private", username: String = ""): JSONObject =
        JSONObject().put("update_id", id).put("message", JSONObject()
            .put("message_id", id + 10).put("date", 1_700_000_000L + id * 60).put("text", text)
            .put("from", JSONObject().put("first_name", title))
            .put("chat", JSONObject().put("id", chatId).put("type", type)
                .put("title", title).put("username", username)))

    @Test fun getMeVerifiesBeforeConnected() = runBlocking {
        val t = FakeTransport(); val b = bot(t)
        val login = b.start()
        assertEquals(LoginStage.READY, login.stage)
        assertEquals("EREN AGENT (@eren_agent_bot)", login.accountName)
        assertEquals("getMe", t.calls.first())
        b.stop()
    }

    @Test fun socks5ListParsingIsStrictAndDeduped() {
        val parsed = Socks5Auto.parse(
            "1.2.3.4:1080\n5.6.7.8:8080 socks5\n1.2.3.4:1080\n" +
                "999.1.1.1:1080\n9.9.9.9:99999\nno proxy here\n10.0.0.1:443")
        assertEquals(
            listOf("1.2.3.4:1080", "5.6.7.8:8080", "10.0.0.1:443"),
            parsed.map { it.label })
        assertTrue(Socks5Auto.SOURCES.size >= 4)
    }

    @Test fun incomingStoredAndReplyHasEvidenceId() = runBlocking {
        val t = FakeTransport(); val b = bot(t); b.start()
        t.updates = JSONArray().put(update(1, 42, "سارة", "هلا"))
        assertEquals(1, b.pollOnce())
        assertEquals(1, b.chats().getOrThrow().size)
        assertEquals("هلا", b.history("42").getOrThrow().first().text)
        val id = b.sendText("42", "هلا بيك").getOrThrow()
        assertEquals("501", id)
        assertTrue(b.history("42").getOrThrow().any { it.outgoing && it.id == "501" })
        b.stop()
    }

    @Test fun offsetNeverRepeatsUpdates() = runBlocking {
        val t = FakeTransport(); val b = bot(t); b.start()
        t.updates = JSONArray().put(update(5, 42, "سارة", "هلا"))
        assertEquals(1, b.pollOnce())
        assertEquals(6L, b.currentOffset())
        assertEquals(6L, savedOffset)
        // Same update redelivered: ignored, no duplicate message.
        assertEquals(0, b.pollOnce())
        assertEquals(1, b.history("42").getOrThrow().size)
        b.stop()
    }

    @Test fun personWhoNeverStartedGetsZeroSends() = runBlocking {
        val t = FakeTransport(); val b = bot(t); b.start()
        val r = b.sendText("999", "هلا")
        assertTrue(r.isFailure)
        assertTrue(r.exceptionOrNull()!!.message!!.contains("Start"))
        assertEquals(0, t.sendCount)
        b.stop()
    }

    @Test fun continuousBotConversationUntilStop() = runBlocking {
        kotlinx.coroutines.withTimeout(15_000) { continuousBotScenario() }
    }

    private suspend fun continuousBotScenario() = kotlinx.coroutines.coroutineScope {
        val t = FakeTransport(); val b = bot(t); b.start()
        b.processUpdate(update(1, 42, "سارة", "هلا"))
        var stopped = false
        val contract = TaskContract("t", "رد على سارة بتيليغرام واستمر",
            ConnectorId.TELEGRAM, person = "سارة",
            action = AgentAction.REPLY_PERSON, continuous = true)
        val executor = ConversationExecutor(b,
            composeReply = { _, last, _ -> Result.success("رد: $last") },
            isStopped = { stopped })
        val job = launch {
            try { executor.execute(contract) } catch (e: ConversationStopped) { }
        }
        while (t.sendCount < 1) kotlinx.coroutines.delay(10)
        b.processUpdate(update(2, 42, "سارة", "وبعدين؟"))
        while (t.sendCount < 2) kotlinx.coroutines.delay(10)
        b.processUpdate(update(3, 43, "غيرها", "رسالة من غير شخص"))
        stopped = true
        b.processUpdate(update(4, 42, "سارة", "وينك؟"))
        job.join()
        assertEquals(2, t.sendCount)
        b.stop()
    }

    @Test fun modeSwitchKeepsBothOptions() {
        assertEquals(TelegramMode.PERSONAL, TelegramMode.parse(null))
        assertEquals(TelegramMode.BOT, TelegramMode.parse("BOT"))
        // Bot gate: token only. Route at connect: TDLib via saved
        // MTProto proxy when api_id/api_hash saved (protocol requires
        // them), else Bot API direct probe with hard timeout.
        val botSetup = SetupState(telegramMode = TelegramMode.BOT, botReady = true)
        assertTrue(RequirementGate.missingForConnect(ConnectorId.TELEGRAM, botSetup).isEmpty())
        val botNoToken = SetupState(telegramMode = TelegramMode.BOT, botReady = false,
            telegramReady = true, proxyConfigured = true)
        assertEquals(listOf(Requirement.BOT_TOKEN),
            RequirementGate.missingForConnect(ConnectorId.TELEGRAM, botNoToken))
        val personal = SetupState(telegramMode = TelegramMode.PERSONAL,
            telegramReady = true, proxyConfigured = true, botReady = false)
        assertTrue(RequirementGate.missingForConnect(ConnectorId.TELEGRAM, personal).isEmpty())
    }

    @Test fun autoReplyRulesAndStop() {
        assertTrue(TelegramBotLimits.shouldAutoReply("private", "هلا", "eren_agent_bot", false))
        assertFalse(TelegramBotLimits.shouldAutoReply("private", "هلا", "eren_agent_bot", true))
        assertFalse(TelegramBotLimits.shouldAutoReply("supergroup", "هلا", "eren_agent_bot", false))
        assertTrue(TelegramBotLimits.shouldAutoReply(
            "supergroup", "@eren_agent_bot جاوب", "eren_agent_bot", false))
    }

    @Test fun mentionNegationQuestionNeverExecute() {
        assertTrue(IntentRouter.route("لا تراسل سارة بتيليغرام", emptyList(), false)
            is RouteDecision.MentionOnly)
        assertTrue(IntentRouter.route("راسلت سارة؟", emptyList(), false)
            is RouteDecision.MentionOnly)
        assertTrue(IntentRouter.route("توقف", emptyList(), false) is RouteDecision.Stop)
    }
}

class TorEmbeddedTest {
    @org.junit.Test fun bootstrapPercentParsesTorLog() {
        org.junit.Assert.assertEquals(45, TorEmbedded.bootstrapPercent(
            "Jan 01 00:00:00.000 [notice] Bootstrapped 45% (loading_descriptors): Loading relay descriptors"))
        org.junit.Assert.assertEquals(100, TorEmbedded.bootstrapPercent(
            "[notice] Bootstrapped 100% (done): Done"))
        org.junit.Assert.assertNull(TorEmbedded.bootstrapPercent("[notice] Opening Socks listener"))
    }
}
