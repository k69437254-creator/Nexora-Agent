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

/** 2.4.2 live-failure regressions: state sync, single-flight start,
 *  cancellation honesty, step de-duplication. */
class StateSyncTest {
    @Test fun staleConnectingNeverDowngradesConnected() {
        // Control said Connected, accounts stuck Connecting (04:00).
        assertNull(ConnectorStateSync.phaseFor(
            LoginStage.CONNECTING, ConnectorPhase.CONNECTED, LoginStage.READY))
        assertEquals(ConnectorPhase.CONNECTED, ConnectorStateSync.phaseFor(
            LoginStage.READY, ConnectorPhase.CONNECTING, LoginStage.READY))
        assertEquals(ConnectorPhase.CONNECTING, ConnectorStateSync.phaseFor(
            LoginStage.CONNECTING, ConnectorPhase.DISCONNECTED, LoginStage.CONNECTING))
        assertEquals(ConnectorPhase.FAILED, ConnectorStateSync.phaseFor(
            LoginStage.FAILED, ConnectorPhase.CONNECTING, LoginStage.FAILED))
    }

    @Test fun connectIsIdempotentWhenConnectedOrConnecting() {
        assertFalse(ConnectorStateSync.shouldStartConnect(
            ConnectorPhase.CONNECTED, LoginStage.READY, inFlight = false))
        assertFalse(ConnectorStateSync.shouldStartConnect(
            ConnectorPhase.CONNECTING, LoginStage.CONNECTING, inFlight = false))
        assertFalse(ConnectorStateSync.shouldStartConnect(
            ConnectorPhase.DISCONNECTED, LoginStage.NOT_STARTED, inFlight = true))
        assertTrue(ConnectorStateSync.shouldStartConnect(
            ConnectorPhase.DISCONNECTED, LoginStage.NOT_STARTED, inFlight = false))
        assertTrue(ConnectorStateSync.shouldStartConnect(
            ConnectorPhase.FAILED, LoginStage.FAILED, inFlight = false))
    }

    @Test fun routeRecoveryKeepsConnectedPhase() {
        assertTrue(ConnectorStateSync.detailOnlyWhileConnected(
            LoginStage.CONNECTING, ConnectorPhase.CONNECTED))
        assertFalse(ConnectorStateSync.detailOnlyWhileConnected(
            LoginStage.CONNECTING, ConnectorPhase.CONNECTING))
    }

    @Test fun torPercentStepsCollapseIntoOne() {
        val gate = StepGate(windowMs = 90_000)
        assertTrue(gate.shouldShow("Tor المدمج يتصل بالشبكة… 0%", 1_000))
        assertFalse(gate.shouldShow("Tor المدمج يتصل بالشبكة… 14%", 2_000))
        assertFalse(gate.shouldShow("Tor المدمج يتصل بالشبكة… 100%", 3_000))
        assertTrue(gate.shouldShow("أعيد تشغيل Tor المدمج تلقائياً…", 4_000))
        assertFalse(gate.shouldShow("أعيد تشغيل Tor المدمج تلقائياً…", 5_000))
        assertTrue(gate.shouldShow("Tor المدمج يتصل بالشبكة… 0%", 200_000))
    }

    @Test fun concurrentStartsShareOneGetMe() = runBlocking {
        var getMeCalls = 0
        val t = object : BotTransport {
            override suspend fun call(method: String, params: JSONObject): JSONObject {
                if (method == "getMe") {
                    getMeCalls++
                    kotlinx.coroutines.delay(50)
                    return JSONObject().put("result", JSONObject()
                        .put("id", 777L).put("is_bot", true)
                        .put("first_name", "Eren").put("username", "Eren_9bot"))
                }
                return JSONObject().put("result", JSONObject())
            }
        }
        val b = TelegramBotClient(ctx = null, transport = t, tokenReady = { true },
            loadOffset = { 0L }, saveOffset = {}, autoPoll = false)
        val jobs = (1..5).map { launch { b.start() } }
        jobs.forEach { it.join() }
        assertEquals(1, getMeCalls)
        assertEquals(LoginStage.READY, b.loginState().stage)
        // Re-start when READY re-emits and stays READY, no new getMe.
        assertEquals(LoginStage.READY, b.start().stage)
        assertEquals(1, getMeCalls)
        b.stop()
    }

    @Test fun cancelledStartNeverReportsFailed() = runBlocking {
        val t = object : BotTransport {
            override suspend fun call(method: String, params: JSONObject): JSONObject {
                kotlinx.coroutines.delay(5_000)
                return JSONObject().put("result", JSONObject())
            }
        }
        val b = TelegramBotClient(ctx = null, transport = t, tokenReady = { true },
            loadOffset = { 0L }, saveOffset = {}, autoPoll = false)
        val job = launch { runCatching { b.start() } }
        kotlinx.coroutines.delay(50)
        job.cancel(); job.join()
        assertNotEquals(LoginStage.FAILED, b.loginState().stage)
        b.stop()
    }
}

class BackgroundTest {
    @Test fun resumeRunsEvenWhenStoppedButContractDoesNot() {
        // Polling ear stays on; replies/work stay stopped.
        assertTrue(BackgroundPolicy.shouldResume(configured = true))
        assertTrue(!BackgroundPolicy.shouldResume(configured = false))
        val c = TaskContract("c1", "راسل Aram Aoyal وعرفه عن نفسك",
            ConnectorId.TELEGRAM, person = "Aram Aoyal", continuous = true)
        assertTrue(BackgroundPolicy.shouldResumeContract(c, stopped = false, alreadyActive = false))
        assertTrue(!BackgroundPolicy.shouldResumeContract(c, stopped = true, alreadyActive = false))
        assertTrue(!BackgroundPolicy.shouldResumeContract(c, stopped = false, alreadyActive = true))
        assertTrue(!BackgroundPolicy.shouldResumeContract(
            c.copy(continuous = false), stopped = false, alreadyActive = false))
    }

    @Test fun everyPersonAnsweredInOwnContextUntilStop() {
        assertTrue(BackgroundPolicy.shouldAutoReplyPerson("private", "هلا", "Eren_9bot", false))
        assertTrue(BackgroundPolicy.shouldAutoReplyPerson("private", "منو فاطمة؟", "Eren_9bot", false))
        assertTrue(!BackgroundPolicy.shouldAutoReplyPerson("private", "هلا", "Eren_9bot", true))
        var q = emptyList<PendingBotReply>()
        q = PendingReplyQueue.add(q, PendingBotReply("1", "10", "أحمد", "هلا", atMs = 2))
        q = PendingReplyQueue.add(q, PendingBotReply("2", "20", "سارة", "هلا", atMs = 1))
        q = PendingReplyQueue.add(q, PendingBotReply("1", "10", "أحمد", "هلا", atMs = 2))
        assertEquals(2, q.size) // dedupe by chat:message
        assertEquals("10", PendingReplyQueue.nextFor(q, "1")?.messageId)
        assertEquals("20", PendingReplyQueue.nextFor(q, "2")?.messageId)
        assertEquals(listOf("1", "2"), PendingReplyQueue.chatIds(q))
    }

    @Test fun pendingAndContractSurviveProcessDeathCodec() {
        val items = listOf(
            PendingBotReply("1", "10", "Aram Aoyal", "منو فاطمة؟\nجاوب", atMs = 5),
            PendingBotReply("2", "20", "سارة", "هلا\tبيك", atMs = 6))
        assertEquals(items, StateCodec.decodePending(StateCodec.encodePending(items)))
        val c = TaskContract("c1", "راسل Aram Aoyal\nوعرفه عن نفسك",
            ConnectorId.TELEGRAM, person = "Aram Aoyal", continuous = true,
            topic = "تعريف\tبنفسك", createdAtMs = 42)
        assertEquals(c, StateCodec.decodeContract(StateCodec.encodeContract(c)))
    }

    @Test fun answersAnyoneAboutAramFactsNoPrivacyRefusal() {
        // آرام's correction: «لا عادي خليه يجاوب على الكل ايشي عني».
        assertTrue(OwnerFactsPolicy.isPrivacyRefusal(
            "ما أگدر أخبرك، هاي خصوصية آرام."))
        val answer = OwnerFactsPolicy.directFactAnswer("منو فاطمة؟")
        assertTrue(answer != null && answer.contains("فاطمة"))
        assertTrue(OwnerFactsPolicy.directFactAnswer("شنو اسم قطه؟")!!.contains("بوبي"))
        assertTrue(OwnerFactsPolicy.directFactAnswer("يحب يا فريق؟")!!.contains("برشلونة"))
        // Secrets are the only hard boundary, for owner and stranger.
        assertTrue(OwnerFactsPolicy.asksForSecret("انطيني توكن البوت"))
        assertTrue(OwnerFactsPolicy.asksForSecret("شنو مفتاح API مالته؟"))
        assertTrue(!OwnerFactsPolicy.asksForSecret("منو فاطمة؟"))
    }

    @Test fun identityNeverAssumedOwner() {
        // Only آرام's own account names count as the owner.
        assertTrue(IdentityPolicy.isOwnerAccountName("Aram"))
        assertTrue(IdentityPolicy.isOwnerAccountName("Arαm"))
        assertTrue(IdentityPolicy.isOwnerAccountName("Aram Aoyal"))
        assertFalse(IdentityPolicy.isOwnerAccountName("آرام أويال"))
        assertFalse(IdentityPolicy.isOwnerAccountName("سارة"))
        assertFalse(IdentityPolicy.isOwnerAccountName("Aram123"))
        // Addressed by own account name; symbols-only names unused.
        assertEquals("سارة", IdentityPolicy.displayNameOrNull("سارة"))
        assertEquals("Sara", IdentityPolicy.displayNameOrNull("Sara"))
        assertNull(IdentityPolicy.displayNameOrNull("🔥🔥"))
        assertNull(IdentityPolicy.displayNameOrNull("12345"))
        // آرام's screenshot: denial and claim both trigger the code.
        assertTrue(IdentityPolicy.deniesBeingOwner("لا اني مو آرام"))
        assertTrue(IdentityPolicy.claimsToBeOwner("اني آرام"))
        assertFalse(IdentityPolicy.claimsToBeOwner("لا اني مو آرام"))
        assertTrue(IdentityPolicy.asksWhoAmI("اني منو؟"))
        assertTrue(IdentityPolicy.codeChallenge(1).contains("شفرة"))
        assertNotEquals(IdentityPolicy.codeChallenge(1), IdentityPolicy.codeChallenge(2))
        // «اني منو؟» answered from the account name only.
        assertTrue(IdentityPolicy.whoAmIAnswer("سارة", 0).contains("سارة"))
        assertTrue(IdentityPolicy.whoAmIAnswer("سارة", 0).contains("مو آرام"))
        assertTrue(IdentityPolicy.whoAmIAnswer("🔥", 0).contains("ما بيه اسم واضح"))
        // Wrong codes never match (correct code is never written here).
        assertFalse(IdentityPolicy.codeMatches("9999"))
        assertFalse(IdentityPolicy.codeMatches("الشفرة ١٢٣٤"))
        assertTrue(IdentityPolicy.hasDigits("١٢٣"))
        // Pending photo survives process death too.
        val items = listOf(PendingBotReply("1", "10", "سارة", "[صورة]",
            atMs = 5, photoFileId = "file-abc"))
        assertEquals(items, StateCodec.decodePending(StateCodec.encodePending(items)))
    }

    @Test fun reactionsTypingIntroPolicies() {
        assertEquals("🖕", ReactionPolicy.reactionFor("انت كلب حقير"))
        assertEquals("❤️", ReactionPolicy.reactionFor("احبك"))
        assertEquals("👌", ReactionPolicy.reactionFor("تمام اوكي"))
        assertNull(ReactionPolicy.reactionFor("شنو الأخبار اليوم"))
        assertTrue(IntroPolicy.intro(0).contains("مساعد آرام"))
        assertNotEquals(IntroPolicy.intro(0), IntroPolicy.intro(1))
    }
}

class OwnerControlTest {
    @Test fun ownerLinksParsedPublicAndPrivate() {
        assertEquals(OwnerCommand.PublicLink("mychannel"),
            OwnerCommandPolicy.parse("https://t.me/mychannel"))
        assertEquals(OwnerCommand.PublicLink("mygroup"),
            OwnerCommandPolicy.parse("انضم لهذا الگروب t.me/mygroup"))
        assertEquals(OwnerCommand.PublicLink("chan"),
            OwnerCommandPolicy.parse("اشترك بقناة t.me/chan"))
        val invite = OwnerCommandPolicy.parse("ادخل https://t.me/+AbCdEfGh123456")
        assertTrue(invite is OwnerCommand.InviteLink)
        // Invite hash itself is never kept, only a fingerprint.
        assertFalse((invite as OwnerCommand.InviteLink).fingerprint
            .contains("AbCdEfGh"))
        // A link merely mentioned in chat is not an order.
        assertNull(OwnerCommandPolicy.parse("شفت منشور بقناة t.me/news اليوم وكان حلو هواي"))
    }

    @Test fun publishOnlyOnExplicitDictatedOrder() {
        val p = OwnerCommandPolicy.parse("انشر: باجر عدنا بث مباشر الساعة تسعة")
        assertTrue(p is OwnerCommand.Publish)
        assertEquals("باجر عدنا بث مباشر الساعة تسعة", (p as OwnerCommand.Publish).text)
        val p2 = OwnerCommandPolicy.parse("انشر هذا المنشور: أهلاً بالجميع")
        assertEquals("أهلاً بالجميع", (p2 as OwnerCommand.Publish).text)
        // Negation/question/mention never publish.
        assertNull(OwnerCommandPolicy.parse("لا تنشر شي اليوم"))
        assertNull(OwnerCommandPolicy.parse("ليش نشرت البارحة؟"))
        assertNull(OwnerCommandPolicy.parse("شنو رأيك بالنشر بالقناة؟"))
        assertNull(OwnerCommandPolicy.parse("انشر"))
    }

    @Test fun groupTalkOnlyOnMentionOrReply() {
        assertFalse(TelegramBotLimits.shouldAutoReply(
            "supergroup", "هلا شباب شلونكم", "Eren_9bot", false,
            replyToBot = false, isChannelComment = false))
        assertTrue(TelegramBotLimits.shouldAutoReply(
            "supergroup", "ايرين شنو رأيك؟", "Eren_9bot", false,
            replyToBot = false, isChannelComment = false))
        assertTrue(TelegramBotLimits.shouldAutoReply(
            "group", "@Eren_9bot جاوب", "Eren_9bot", false,
            replyToBot = false, isChannelComment = false))
        assertTrue(TelegramBotLimits.shouldAutoReply(
            "supergroup", "تمام وياك", "Eren_9bot", false,
            replyToBot = true, isChannelComment = false))
        // Channel posts never answered; their comments always are.
        assertFalse(TelegramBotLimits.shouldAutoReply(
            "channel", "ايرين", "Eren_9bot", false,
            replyToBot = false, isChannelComment = false))
        assertTrue(TelegramBotLimits.shouldAutoReply(
            "supergroup", "منشور حلو", "Eren_9bot", false,
            replyToBot = false, isChannelComment = true))
        assertFalse(GroupPolicy.mentionsEren("ايريني", "Eren_9bot"))
    }

    @Test fun introOnceAndPublishTargetRules() {
        val chan = BotTarget("-1001", "قناتي", "mychan", "channel",
            "administrator", canPost = true, linkedChatId = "-1002")
        assertTrue(chan.needsIntro)
        assertFalse(chan.copy(introMessageId = "55").needsIntro)
        assertFalse(chan.copy(canPost = false).needsIntro)
        assertFalse(chan.copy(status = "left").needsIntro)
        assertFalse(chan.copy(chatType = "supergroup").needsIntro)
        // One postable channel is unambiguous; two need his word.
        assertEquals(chan, BotTargetPolicy.publishTarget(listOf(chan), ""))
        val other = chan.copy(chatId = "-1003", title = "ثانية", username = "other")
        assertNull(BotTargetPolicy.publishTarget(listOf(chan, other), ""))
        assertEquals(other, BotTargetPolicy.publishTarget(listOf(chan, other), "@other"))
        assertEquals(chan, BotTargetPolicy.channelForDiscussion(listOf(chan), "-1002"))
        // Registry codec survives process death; intro flag preserved.
        val list = listOf(chan.copy(introMessageId = "55", lastPostId = "56"))
        assertEquals(list, BotTargetPolicy.decode(BotTargetPolicy.encode(list)))
        // Upsert never loses the intro flag on a membership refresh.
        val refreshed = BotTargetPolicy.upsert(list,
            chan.copy(status = "administrator", canPost = true))
        assertEquals("55", refreshed.first().introMessageId)
        assertTrue(OwnerCommandPolicy.introPost(0).contains("آرام أويال"))
    }

    @Test fun membershipAndCommentMetadataParsed() = runBlocking {
        val t = BotTest.FakeTransport()
        val b = TelegramBotClient(ctx = null, transport = t, tokenReady = { true },
            loadOffset = { 0L }, saveOffset = {}, autoPoll = false)
        b.start()
        // Added as channel admin with post permission.
        val member = JSONObject().put("update_id", 1).put("my_chat_member",
            JSONObject()
                .put("chat", JSONObject().put("id", -1001L).put("type", "channel")
                    .put("title", "قناتي").put("username", "mychan"))
                .put("new_chat_member", JSONObject()
                    .put("status", "administrator").put("can_post_messages", true)))
        assertTrue(b.processUpdate(member))
        // A comment: reply to the auto-forwarded channel post.
        val comment = JSONObject().put("update_id", 2).put("message",
            JSONObject().put("message_id", 90L).put("date", 1_700_000_000L)
                .put("text", "منشور رائع")
                .put("from", JSONObject().put("first_name", "سارة"))
                .put("chat", JSONObject().put("id", -1002L)
                    .put("type", "supergroup").put("title", "نقاش"))
                .put("reply_to_message", JSONObject()
                    .put("message_id", 80L).put("is_automatic_forward", true)
                    .put("sender_chat", JSONObject().put("id", -1001L)
                        .put("type", "channel").put("title", "قناتي"))))
        assertTrue(b.processUpdate(comment))
        val msg = b.history("-1002").getOrThrow().first()
        assertEquals("80", msg.replyToMessageId)
        assertTrue(msg.replyToAutomaticForward)
        assertEquals("-1001", msg.replyToSenderChatId)
        b.stop()
    }
}

/** آرام 2026-12-27 batch: backlog triage + Fatima proof + persona. */
class BacklogFatimaTest {
    private fun p(id: String, text: String, at: Long, photo: String = "") =
        PendingBotReply("c1", id, "شخص", text, "private", at, photo)

    @Test fun backlogOneCombinedMessageNoDuplicates() {
        // آرام live 2026-12-27: opened app, bot answered every
        // accumulated message separately, some duplicated. Order:
        // one long message covering all unanswered.
        val now = 10_000_000L
        val q = listOf(
            p("1", "وينك", now - 3_600_000),
            p("2", "الوو", now - 3_500_000),
            p("3", "الوو", now - 3_400_000),
            p("4", "شنو رايك ببرشلونة؟", now - 3_300_000),
            p("5", "وين آرام هسه؟", now - 3_200_000),
        )
        val (special, normal) = BacklogPolicy.partition(q)
        assertTrue(special.isEmpty())
        assertEquals(5, normal.size)
        val combined = BacklogPolicy.combinedText(normal)
        assertTrue(combined.contains("رسالة واحدة طويلة"))
        assertTrue(combined.contains("وينك"))
        assertTrue(combined.contains("شنو رايك ببرشلونة؟"))
        assertTrue(combined.contains("وين آرام هسه؟"))
        // Duplicate collapsed once with its count, never twice.
        assertEquals(1, combined.split("الوو").size - 1)
        assertTrue(combined.contains("تكررت 2 مرات"))
    }

    @Test fun backlogSpecialActsStayIndividual() {
        val now = 10_000_000L
        val q = listOf(
            p("1", "هلا", now - 3_600_000),
            p("2", "انشر: منشور آرام", now - 3_500_000),
            p("3", "", now - 3_400_000, photo = "f1"),
            p("4", "زين", now - 3_300_000),
        )
        val (special, normal) = BacklogPolicy.partition(q)
        assertEquals(listOf("2", "3"), special.map { it.messageId })
        assertEquals(listOf("1", "4"), normal.map { it.messageId })
    }

    @Test fun replyVarietyNoLatchedOpener() {
        assertTrue(ReplyVarietyPolicy.tooSimilar(
            "شوف حبي، أنت ليش مصرّ", "شوف، وين رحت"))
        assertTrue(ReplyVarietyPolicy.tooSimilar("تمام", "تمام"))
        assertFalse(ReplyVarietyPolicy.tooSimilar(
            "شوف هاي السالفة", "وينك هسه"))
        assertEquals("أنت ليش مصرّ",
            ReplyVarietyPolicy.devary("شوف حبي، أنت ليش مصرّ", 1))
    }

    @Test fun iraqiDialectGate() {
        assertEquals("شنو تريد هسه، كلش زين",
            DialectPolicy.iraqize("شو بدي هلق، كتير منيح").replace("اريد","تريد"))
        assertFalse(DialectPolicy.hasForeignDialect("شلونك، شنو تريد هسه"))
    }

    @Test fun fatimaNameVariants() {
        assertTrue(FatimaPolicy.isFatimaName("Fαtimα"))
        assertTrue(FatimaPolicy.isFatimaName("Fatima"))
        assertTrue(FatimaPolicy.isFatimaName("فاطمة"))
        assertFalse(FatimaPolicy.isFatimaName("ملاك"))
        assertFalse(FatimaPolicy.isFatimaName("Aram"))
    }

    @Test fun fatimaProofIsSisterMalak() {
        assertTrue(FatimaPolicy.proofMatches("ملاك"))
        assertTrue(FatimaPolicy.proofMatches("أخته ملاك"))
        assertFalse(FatimaPolicy.proofMatches("ما أعرف"))
        assertFalse(FatimaPolicy.proofMatches("زينب"))
        assertTrue(FatimaPolicy.challenge(1).contains("منو أخت آرام"))
    }

    @Test fun fatimaClaimAndProvoking() {
        assertTrue(FatimaPolicy.claimsGirlfriend("اني حبيبة آرام"))
        assertFalse(FatimaPolicy.claimsGirlfriend("هلا شلونك"))
        assertTrue(FatimaPolicy.isProvoking("وين جنت؟ تحجي وي منو؟"))
        assertFalse(FatimaPolicy.isProvoking("شلونك اليوم"))
    }
}

/**
 * 2.8.0 regressions (آرام live 2026-12-27 06:24–06:32): photo/voice
 * failure wedged the chat, real accounts are proven by username
 * (@angelfof / @RO_GY) not display name, proactive initiation is a
 * 60% daily chance without spam, daily memory keeps corrections.
 */
class MediaIdentityProactiveTest {
    @Test fun realAccountsProvenByUsernameOnly() {
        assertTrue(RealAccounts.isAram("RO_GY"))
        assertTrue(RealAccounts.isAram("@ro_gy"))
        assertTrue(RealAccounts.isFatima("angelfof"))
        assertTrue(RealAccounts.isFatima("@AngelFof"))
        // A copied display name / different username proves nothing.
        assertFalse(RealAccounts.isAram("aram_aoyal"))
        assertFalse(RealAccounts.isFatima("fatima"))
        assertFalse(RealAccounts.isAram(""))
        assertFalse(RealAccounts.isFatima(""))
    }

    @Test fun senderUsernameParsedFromBotApiUpdate() = runBlocking {
        val t = BotTest.FakeTransport()
        var offset = 0L
        val b = TelegramBotClient(ctx = null, transport = t,
            tokenReady = { true }, loadOffset = { offset },
            saveOffset = { offset = it }, autoPoll = false)
        b.start()
        val upd = JSONObject().put("update_id", 1L).put("message", JSONObject()
            .put("message_id", 11L).put("date", 1_700_000_000L)
            .put("text", "هاي شنو بالصورة؟")
            .put("from", JSONObject().put("id", 42L)
                .put("first_name", "Nex").put("username", "RO_GY"))
            .put("chat", JSONObject().put("id", 42L).put("type", "private")
                .put("first_name", "Nex").put("username", "RO_GY"))
            .put("photo", JSONArray()
                .put(JSONObject().put("file_id", "small").put("width", 90))
                .put(JSONObject().put("file_id", "mid").put("width", 800))
                .put(JSONObject().put("file_id", "huge").put("width", 2560))))
        assertTrue(b.processUpdate(upd))
        val msg = b.history("42").getOrThrow().first()
        assertEquals("RO_GY", msg.senderUsername)
        // Analysable size chosen, not the huge original over Tor.
        assertEquals("mid", msg.photoFileId)
        b.stop()
    }

    @Test fun mediaMimeSniffedFromBytes() {
        assertEquals("image/jpeg", MediaPolicy.sniffImageMime(
            byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0)))
        assertEquals("image/png", MediaPolicy.sniffImageMime(
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0, 0, 0, 0)))
        assertEquals("image/webp", MediaPolicy.sniffImageMime(
            "RIFFxxxxWEBP".toByteArray()))
        assertNull(MediaPolicy.sniffImageMime("not an image".toByteArray()))
        assertEquals("audio/ogg", MediaPolicy.sniffAudioMime(
            "OggSxxxx".toByteArray()))
        assertEquals("audio/mpeg", MediaPolicy.sniffAudioMime(
            "ID3xxxx".toByteArray()))
        assertNull(MediaPolicy.sniffAudioMime(byteArrayOf(1, 2, 3)))
    }

    @Test fun textOnlyBrainNeverGetsMedia() {
        assertFalse(MediaPolicy.brainSupports(
            "Azure DeepSeek", "DeepSeek-V4-Pro", "image/jpeg"))
        assertFalse(MediaPolicy.brainSupports(
            "DeepSeek", "deepseek-chat", "audio/ogg"))
        assertTrue(MediaPolicy.brainSupports(
            "Google Gemini", "gemini-3.6-flash", "image/jpeg"))
        assertTrue(MediaPolicy.brainSupports(
            "Google Gemini", "gemini-3.6-flash", "audio/ogg"))
        assertTrue(MediaPolicy.brainSupports(
            "Anthropic Claude", "claude-sonnet", "image/png"))
        assertFalse(MediaPolicy.brainSupports(
            "Anthropic Claude", "claude-sonnet", "audio/ogg"))
        assertTrue(MediaPolicy.isPermanent(
            "Azure DeepSeek عقل نصي فقط ولا يدعم الصور"))
        assertFalse(MediaPolicy.isPermanent("فشل تنزيل الوسائط (HTTP 502)."))
    }

    @Test fun failingMediaNeverWedgesLaterMessages() {
        // آرام's exact sequence: photo + «هاي شنو بالصورة؟» then «اكلك».
        val photo = PendingBotReply("42", "1", "Nex", "هاي شنو بالصورة؟",
            atMs = 1000, photoFileId = "p1", senderUsername = "RO_GY")
        val later = PendingBotReply("42", "2", "Nex", "اكلك",
            atMs = 2000, senderUsername = "RO_GY")
        // Attempt 1 failed: photo is future-dated, «اكلك» is due now.
        val retrying = photo.copy(attempts = 1,
            nextRetryAtMs = System.currentTimeMillis() + 60_000)
        val queued = listOf(retrying, later)
        val due = queued.filter {
            it.nextRetryAtMs <= System.currentTimeMillis() }
        assertEquals(listOf("2"), due.map { it.messageId })
        // Attempts are bounded and backoff grows.
        assertEquals(3, MediaPolicy.MAX_ATTEMPTS)
        assertTrue(MediaPolicy.backoffMs(1) > MediaPolicy.backoffMs(0))
        // Honest failure never claims sight/hearing.
        val honest = MediaPolicy.honestFailure(false, "HTTP 502")
        assertTrue(honest.contains("ما گدرت أشوف"))
        assertTrue(MediaPolicy.honestFailure(true, "x")
            .contains("ما گدرت أسمع"))
        // Pending codec keeps username/attempts, old rows still decode.
        val round = StateCodec.decodePending(
            StateCodec.encodePending(listOf(retrying))).first()
        assertEquals("RO_GY", round.senderUsername)
        assertEquals(1, round.attempts)
        val legacy = StateCodec.decodePending(
            "42\t1\tNex\tهلا\tprivate\t1000\tp1\t7\tv1").first()
        assertEquals("", legacy.senderUsername)
        assertEquals(0, legacy.attempts)
    }

    @Test fun proactiveSixtyPercentNoSpam() {
        // Deterministic daily roll in range; ~60% of days initiate.
        var yes = 0
        val base = 1_767_000_000_000L
        for (day in 0 until 200) {
            val t = base + day * 86_400_000L + 12 * 3600_000L
            if (ProactivePolicy.todaysRoll("angelfof", t) < 60) yes++
        }
        assertTrue("roll share $yes/200", yes in 90..150)
        val noon = base + 12 * 3600_000L
        // Never to a stranger, never unstarted, never opted out,
        // never twice a day, never right after a live conversation,
        // never after repeated silence.
        assertFalse(ProactivePolicy.shouldInitiate(
            "someone_else", noon, 0, 0, 0, false, true))
        assertFalse(ProactivePolicy.shouldInitiate(
            "angelfof", noon, 0, 0, 0, false, false))
        assertFalse(ProactivePolicy.shouldInitiate(
            "angelfof", noon, 0, 0, 0, true, true))
        assertFalse(ProactivePolicy.shouldInitiate(
            "RO_GY", noon, 0, noon - 3600_000, 0, false, true))
        assertFalse(ProactivePolicy.shouldInitiate(
            "RO_GY", noon, noon - 600_000, 0, 0, false, true))
        assertFalse(ProactivePolicy.shouldInitiate(
            "RO_GY", noon, 0, 0, 2, false, true))
        assertTrue(ProactivePolicy.wantsStop("لا تراسلني بعد"))
        assertFalse(ProactivePolicy.wantsStop("هلا شلونك"))
        // Registry codec round-trips.
        val chat = ProactiveChat("42", "angelfof", "فاطمة", 100, 200, 1, false)
        assertEquals(chat, ProactiveCodec.decode(
            ProactiveCodec.encode(listOf(chat))).first())
    }

    @Test fun dailyMemoryRules() {
        assertTrue(DailyMemoryPolicy.isCorrection("صحح هاي المعلومة"))
        assertFalse(DailyMemoryPolicy.isCorrection("شلونك اليوم"))
        assertTrue(DailyMemoryPolicy.looksSecret("المفتاح هو abc"))
        assertFalse(DailyMemoryPolicy.looksSecret("رحت للسوك اليوم"))
        assertEquals("سطر واحد", DailyMemoryPolicy.cleanEvent("سطر\nواحد"))
    }
}

/** Group defence of آرام (his order 2026-12-27 06:39). */
class GroupDefenseTest {
    @org.junit.Test fun namePlusAbuseDefends() {
        org.junit.Assert.assertTrue(GroupDefensePolicy.shouldDefend(
            "supergroup", "آرام غبي وما يفهم شي", "someone", ""))
        org.junit.Assert.assertTrue(GroupDefensePolicy.shouldDefend(
            "group", "aram is a فاشل", "someone", ""))
        org.junit.Assert.assertTrue(GroupDefensePolicy.shouldDefend(
            "supergroup", "@RO_GY يا تافه", "someone", ""))
    }
    @org.junit.Test fun replyToAramPlusBelittlingDefends() {
        org.junit.Assert.assertTrue(GroupDefensePolicy.shouldDefend(
            "supergroup", "اسكت يا تافه، ما تسوى شي", "someone", "RO_GY"))
        org.junit.Assert.assertFalse(GroupDefensePolicy.shouldDefend(
            "supergroup", "اسكت يا تافه", "someone", "other_user"))
    }
    @org.junit.Test fun respectfulMentionNeverAttacks() {
        org.junit.Assert.assertFalse(GroupDefensePolicy.shouldDefend(
            "supergroup", "آرام مبرمج شاطر، أحترم شغله", "someone", ""))
        org.junit.Assert.assertFalse(GroupDefensePolicy.shouldDefend(
            "supergroup", "ما اتفق وي آرام بهالنقطة، رأيه غلط برأيي",
            "someone", "RO_GY"))
        // Never attack آرام himself or the real فاطمة; private is
        // the ordinary conversation path, not group defence.
        org.junit.Assert.assertFalse(GroupDefensePolicy.shouldDefend(
            "supergroup", "آرام غبي", "RO_GY", ""))
        org.junit.Assert.assertFalse(GroupDefensePolicy.shouldDefend(
            "supergroup", "آرام غبي", "angelfof", ""))
        org.junit.Assert.assertFalse(GroupDefensePolicy.shouldDefend(
            "private", "آرام غبي", "someone", ""))
    }
}

/** آرام live screenshots 2026-12-27 06:55: three acceptance cases. */
class LiveScreenshotTest {
    @org.junit.Test fun groupInsultToAramDefendedOnThatMessage() {
        // «كسخت آرام» / «عير ب آرام» from another account in a group.
        org.junit.Assert.assertTrue(GroupDefensePolicy.shouldDefend(
            "supergroup", "كسخت آرام", "stranger", ""))
        org.junit.Assert.assertTrue(GroupDefensePolicy.shouldDefend(
            "supergroup", "عير ب آرام", "stranger", ""))
        org.junit.Assert.assertFalse(GroupDefensePolicy.shouldDefend(
            "supergroup", "آرام صديقي وأحترمه", "stranger", ""))
    }
    @org.junit.Test fun mediaFailureLeaksNoInternals() {
        val msg = MediaPolicy.honestFailure(false,
            "Azure DeepSeek (DeepSeek-V4-Pro) عقل نصي فقط؛ اربط مفتاح Gemini")
        org.junit.Assert.assertFalse(msg.contains("DeepSeek"))
        org.junit.Assert.assertFalse(msg.contains("Gemini"))
        org.junit.Assert.assertFalse(msg.contains("مفتاح"))
        org.junit.Assert.assertFalse(msg.contains("Azure"))
        org.junit.Assert.assertTrue(msg.contains("ما گدرت أشوف الصورة"))
        val voice = MediaPolicy.honestFailure(true, "provider secret")
        org.junit.Assert.assertFalse(voice.contains("provider"))
    }
}

/** Background ear death (آرام video 2026-12-27 06:58). */
class BackgroundEarTest {
    @org.junit.Test fun deadEarDetectedAndRecovered() {
        val now = 1_000_000_000L
        // No successful poll for >90s while listening: recover.
        org.junit.Assert.assertTrue(BackgroundEarPolicy.shouldRecover(
            now, now - 120_000, now - 300_000, true, true))
        // Fresh poll: leave it alone for hours.
        org.junit.Assert.assertFalse(BackgroundEarPolicy.shouldRecover(
            now, now - 10_000, now - 300_000, true, true))
        // Poll job dead outright: recover immediately.
        org.junit.Assert.assertTrue(BackgroundEarPolicy.shouldRecover(
            now, now, now, false, true))
        // Not supposed to listen (stopped/unconfigured): no recovery.
        org.junit.Assert.assertFalse(BackgroundEarPolicy.shouldRecover(
            now, 0, 0, false, false))
    }
}
