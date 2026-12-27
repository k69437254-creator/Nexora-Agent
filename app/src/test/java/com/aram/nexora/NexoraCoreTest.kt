package com.aram.nexora

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NexoraCoreTest {

    @Test fun onlyFourConnectorsAtLaunch() {
        assertEquals(4, ConnectorId.entries.size)
        assertEquals(
            listOf("Telegram", "WhatsApp", "Instagram", "YouTube"),
            ConnectorId.entries.map { it.displayName },
        )
    }

    @Test fun telegramIsBlockedAndNeedsVpn() {
        assertTrue(ConnectorId.TELEGRAM.blockedInIraq)
        assertFalse(ConnectorId.WHATSAPP.blockedInIraq)
    }

    @Test fun selectConnectorByNameAndVerb() {
        val d = IntentRouter.route("روح استخدم الانستا", emptyList(), false)
        assertTrue(d is RouteDecision.SelectConnectors)
        assertEquals(listOf(ConnectorId.INSTAGRAM), (d as RouteDecision.SelectConnectors).connectors)
    }

    @Test fun selectAll() {
        val d = IntentRouter.route("سوي تحديد الكل", emptyList(), false)
        assertTrue(d is RouteDecision.SelectConnectors)
        assertEquals(4, (d as RouteDecision.SelectConnectors).connectors.size)
    }

    @Test fun messageOrderLocksContract() {
        val d = IntentRouter.route(
            "راسل @ro_gy بتيليغرام وگول له هلا شلونك واستمر وياه دون انقطاع",
            emptyList(), false,
        )
        assertTrue(d is RouteDecision.Execute)
        val c = (d as RouteDecision.Execute).contract
        assertEquals(ConnectorId.TELEGRAM, c.connector)
        assertEquals("@ro_gy", c.person)
        assertTrue(c.message!!.contains("هلا"))
        assertTrue(c.continuous)
    }

    @Test fun messageOrderVariantPhrasings() {
        val variants = listOf(
            "دز لفلان بالواتساب: مرحبا",
            "ابعت رسالة لسارة بانستغرام تقول شلونج",
            "message @ahmed on telegram saying hello",
        )
        for (v in variants) {
            val d = IntentRouter.route(v, emptyList(), false)
            assertTrue("$v -> $d", d is RouteDecision.Execute || d is RouteDecision.NeedsBrain)
        }
    }

    @Test fun stopLatchesAndContinueIsNotStop() {
        assertTrue(IntentRouter.route("توقف", emptyList(), false) is RouteDecision.Stop)
        assertFalse(IntentRouter.isStop("استمر بالحديث دون انقطاع"))
        assertFalse(IntentRouter.isStop("وين وصلت؟"))
    }

    @Test fun negationAndQuestionNeverExecute() {
        assertTrue(IntentRouter.route("لا تراسل فلان بتيليغرام", emptyList(), false)
            is RouteDecision.MentionOnly)
        assertTrue(IntentRouter.route("راسلت فلان؟", emptyList(), false)
            is RouteDecision.MentionOnly)
        assertTrue(IntentRouter.route("شنو فكرة التطبيق؟", emptyList(), false)
            is RouteDecision.MentionOnly)
    }

    @Test fun connectedOnlyAfterRealVerification() {
        assertFalse(ContractGuard.canShowConnected(false, true))
        assertFalse(ContractGuard.canShowConnected(true, false))
        assertTrue(ContractGuard.canShowConnected(true, true))
        assertEquals("Connecting Telegram",
            ConnectorState(ConnectorId.TELEGRAM, ConnectorPhase.CONNECTING).label)
        assertEquals("Connected Telegram",
            ConnectorState(ConnectorId.TELEGRAM, ConnectorPhase.CONNECTED).label)
    }

    @Test fun neverMessageWrongPerson() {
        assertTrue(ContractGuard.personMatches("@ro_gy", "ro_gy"))
        assertTrue(ContractGuard.personMatches("سارة", "سارة محمد"))
        assertFalse(ContractGuard.personMatches("@ro_gy", "Ahmed Ali"))
        assertFalse(ContractGuard.personMatches("سارة", "مريم"))
        assertFalse(ContractGuard.personMatches("سارة", null))
    }

    @Test fun zeroSendNeverClaimsSuccess() {
        val contract = TaskContract("t1", "راسل فلان", ConnectorId.TELEGRAM, "فلان", "هلا")
        val zero = Evidence("t1", ConnectorId.TELEGRAM, "فلان", "هلا",
            sentCount = 0, verifiedInApp = false)
        assertFalse(ContractGuard.claimAllowed(contract, zero))
        val unverified = Evidence("t1", ConnectorId.TELEGRAM, "فلان", "هلا",
            sentCount = 1, verifiedInApp = false)
        assertFalse(ContractGuard.claimAllowed(contract, unverified))
        val wrongPerson = Evidence("t1", ConnectorId.TELEGRAM, "غيره", "هلا",
            sentCount = 1, verifiedInApp = true)
        assertFalse(ContractGuard.claimAllowed(contract, wrongPerson))
        val good = Evidence("t1", ConnectorId.TELEGRAM, "فلان", "هلا",
            sentCount = 1, verifiedInApp = true)
        assertTrue(ContractGuard.claimAllowed(contract, good))
        assertFalse(ContractGuard.claimAllowed(contract, null))
    }

    @Test fun stepOnlyInsideContractConnector() {
        val contract = TaskContract("t1", "x", ConnectorId.TELEGRAM, "فلان", "هلا")
        assertTrue(ContractGuard.stepAllowed(contract, ConnectorId.TELEGRAM))
        assertFalse(ContractGuard.stepAllowed(contract, ConnectorId.WHATSAPP))
        assertFalse(ContractGuard.stepAllowed(contract, null))
    }

    @Test fun replyGuardBansFalseClaims() {
        assertFalse(ContractGuard.replyAllowed("كملت"))
        assertFalse(ContractGuard.replyAllowed("تم الإرسال"))
        assertTrue(ContractGuard.replyAllowed("هلا بيك، شلونك اليوم؟"))
    }

    @Test fun compoundYouTubeOrderNeverReducedToSelection() {
        // آرام's live acceptance case, 2026-12-26.
        val d = IntentRouter.route(
            "استخدم يوتيوب وابحث لي اغنية When i close my eyes", emptyList(), false)
        assertTrue("$d", d is RouteDecision.Execute)
        val c = (d as RouteDecision.Execute).contract
        assertEquals(ConnectorId.YOUTUBE, c.connector)
        assertEquals(AgentAction.PLAY, c.action)
        assertEquals("When i close my eyes", c.query)
        assertFalse(c.explicitOpenApp)
    }

    @Test fun compoundVariantsArabicEnglishMixed() {
        val cases = listOf(
            "افتح يوتيوب وابحث عن أغنية عراقية وشغّل أول نتيجة" to AgentAction.PLAY,
            "ابحث باليوتيوب عن درس كوتلن" to AgentAction.SEARCH,
            "search youtube for lofi beats and play it" to AgentAction.PLAY,
            "play When i close my eyes on youtube" to AgentAction.PLAY,
            "شغلي اغنية حبيبي يا نور العين" to AgentAction.PLAY,
            "انشر الفيديو المرفق على قناتي بعنوان تجربة جديدة بخصوصية خاصة" to AgentAction.PUBLISH,
            "upload this video to my youtube channel as private" to AgentAction.PUBLISH,
            "رد على التعليقات بقناتي" to AgentAction.REPLY_COMMENTS,
            "reply to the comments on my channel" to AgentAction.REPLY_COMMENTS,
            "معلومات قناتي وفيديوهات قناتي" to AgentAction.MANAGE_CHANNEL,
            "انشئ قائمة تشغيل باسم المفضلة" to AgentAction.MANAGE_CHANNEL,
        )
        for ((text, action) in cases) {
            val d = IntentRouter.route(text, listOf(ConnectorId.YOUTUBE), false)
            assertTrue("$text -> $d", d is RouteDecision.Execute)
            assertEquals(text, action, (d as RouteDecision.Execute).contract.action)
        }
    }

    @Test fun publishContractCarriesTitleAndPrivacy() {
        val d = IntentRouter.route(
            "انشر الفيديو على يوتيوب بعنوان «أول فيديو» بخصوصية غير مدرج",
            emptyList(), false)
        assertTrue(d is RouteDecision.Execute)
        val c = (d as RouteDecision.Execute).contract
        assertEquals(AgentAction.PUBLISH, c.action)
        assertEquals("أول فيديو", c.title)
        assertEquals("unlisted", c.privacy)
    }

    @Test fun pureOpenStillSelectsConnector() {
        val d = IntentRouter.route("استخدم يوتيوب", emptyList(), false)
        assertTrue(d is RouteDecision.SelectConnectors)
        val d2 = IntentRouter.route("افتح الانستا", emptyList(), false)
        assertTrue(d2 is RouteDecision.SelectConnectors)
    }

    @Test fun mentionNegationQuestionNeverExecuteNewActions() {
        val cases = listOf(
            "لا تنشر الفيديو على يوتيوب",
            "لا ترد على التعليقات",
            "لا تبحث باليوتيوب عن الأغنية",
            "نشرت الفيديو على قناتي؟",
            "بحثت باليوتيوب عن الأغنية؟",
            "شنو فائدة الوكيل اذا حولني ليوتيوب؟",
            "don't publish this video",
        )
        for (text in cases) {
            val d = IntentRouter.route(text, listOf(ConnectorId.YOUTUBE), false)
            assertTrue("$text -> $d", d is RouteDecision.MentionOnly)
        }
    }

    @Test fun actionNormalizationAndCorrectionDetection() {
        assertEquals(AgentAction.PUBLISH, AgentAction.normalize("upload"))
        assertEquals(AgentAction.REPLY_COMMENTS, AgentAction.normalize("reply_comments"))
        assertEquals(AgentAction.MANAGE_CHANNEL, AgentAction.normalize("channel"))
        assertEquals(AgentAction.OTHER, AgentAction.normalize("whatever"))
        assertTrue(IntentRouter.isCorrection("صحح العنوان مو هيج"))
        assertTrue(IntentRouter.isCorrection("بدل الخصوصية لخاص"))
        assertFalse(IntentRouter.isCorrection("ابحث عن أغنية"))
    }

    @Test fun queryExtractionGeneralPhrasings() {
        assertEquals("When i close my eyes",
            IntentRouter.extractQuery("ابحث لي اغنية When i close my eyes"))
        assertEquals("أغنية عراقية",
            IntentRouter.extractQuery("ابحث عن أغنية عراقية وشغّل أول نتيجة"))
        assertEquals("lofi beats",
            IntentRouter.extractQuery("search youtube for lofi beats and play it"))
    }

    @Test fun continuousDetectedInGeneralPhrasings() {
        assertTrue(IntentRouter.wantsContinuous("كمل وياه وكل ما يجاوب رد عليه"))
        assertTrue(IntentRouter.wantsContinuous("استمر بالحديث دون انقطاع"))
        assertFalse(IntentRouter.wantsContinuous("راسله مرة وحدة"))
    }

    // ---- 1.0.3: آرام's live failures across ALL four connectors ----

    @Test fun identityIsOrvea() {
        assertEquals("EREN AGENT", AppIdentity.NAME)
    }

    @Test fun singleActiveScreenStructurally() {
        var nav = NavState()
        assertEquals(AppScreen.CONNECTORS, nav.screen)
        nav = nav.navigate(AppScreen.CONTROL)
        assertEquals(AppScreen.CONTROL, nav.screen)
        nav = nav.navigate(AppScreen.LIVE)
        assertEquals(AppScreen.LIVE, nav.screen)
        // Mini broadcast never overlays the control room, only during work.
        assertFalse(nav.miniVisible(streaming = true))
        nav = nav.back()
        assertEquals(AppScreen.CONTROL, nav.screen)
        assertTrue(nav.miniVisible(streaming = true))
        assertFalse(nav.miniVisible(streaming = false))
        assertFalse(nav.copy(miniDismissed = true).miniVisible(streaming = true))
        nav = nav.navigate(AppScreen.SETTINGS).back()
        assertEquals(AppScreen.CONNECTORS, nav.screen)
        assertTrue(nav.atRoot)
    }

    @Test fun gateBackgroundArchitecture() {
        val nothing = SetupState()
        // Telegram: api setup + proxy (Iraq), never accessibility.
        assertEquals(listOf(Requirement.TELEGRAM_SETUP, Requirement.PROXY),
            RequirementGate.missingForConnect(ConnectorId.TELEGRAM, nothing))
        // Instagram: one-tap link required, no longer deferred.
        assertEquals(listOf(Requirement.INSTAGRAM_LINK),
            RequirementGate.missingForConnect(ConnectorId.INSTAGRAM, nothing))
        assertEquals(listOf(Requirement.YOUTUBE_LINK),
            RequirementGate.missingForConnect(ConnectorId.YOUTUBE, nothing))
        assertTrue(RequirementGate.missingForConnect(ConnectorId.WHATSAPP, nothing).isEmpty())
        val ready = SetupState(true, true, true, true)
        for (id in listOf(ConnectorId.TELEGRAM, ConnectorId.WHATSAPP, ConnectorId.YOUTUBE)) {
            assertTrue("$id ready", RequirementGate.missingForConnect(id, ready).isEmpty())
        }
        assertTrue(RequirementGate.notice(listOf(Requirement.PROXY)).contains("بروكسي تيليغرام"))
        assertFalse(SettingsCopy.allVisible.any { it.contains("إمكانية الوصول") })
        assertFalse(SettingsCopy.allVisible.any { it.contains("VPN") })
        assertTrue(SettingsCopy.allVisible.contains("خادم MTProto وسيط"))
    }

    @Test fun youtubeSearchPlayNeedNoSetup() {
        val nothing = SetupState()
        val play = TaskContract("t", "ابحث وشغل", ConnectorId.YOUTUBE,
            action = AgentAction.PLAY, query = "song")
        assertTrue(RequirementGate.missingForAction(play, nothing).isEmpty())
        val publish = TaskContract("t", "انشر", ConnectorId.YOUTUBE,
            action = AgentAction.PUBLISH)
        assertEquals(listOf(Requirement.YOUTUBE_LINK),
            RequirementGate.missingForAction(publish, nothing))
        val insta = TaskContract("t", "راسل", ConnectorId.INSTAGRAM,
            person = "فلان", action = AgentAction.MESSAGE)
        assertEquals(listOf(Requirement.INSTAGRAM_LINK),
            RequirementGate.missingForAction(insta, nothing))
        val igReady = SetupState(brainReady = true, instagramLinked = true)
        assertTrue(RequirementGate.missingForAction(insta, igReady).isEmpty())
        assertTrue(RequirementGate.missingForConnect(ConnectorId.INSTAGRAM, igReady).isEmpty())
    }

    @Test fun failureNoticeShownOnce() {
        val gate = NoticeGate()
        assertTrue(gate.shouldShow("fail:INSTAGRAM:x"))
        assertFalse(gate.shouldShow("fail:INSTAGRAM:x"))
        assertFalse(gate.shouldShow("fail:INSTAGRAM:x"))
        assertTrue(gate.shouldShow("fail:WHATSAPP:x"))
        gate.clearAll()
        assertTrue(gate.shouldShow("fail:INSTAGRAM:x"))
    }

    @Test fun settingsCopyIsSimple() {
        val visible = SettingsCopy.allVisible.joinToString(" ")
        for (banned in listOf("Client ID", "Google Cloud", "Redirect", "OAuth", "Azure", "VPN", "إمكانية الوصول")) {
            assertFalse("settings must not show $banned", visible.contains(banned))
        }
        assertTrue(SettingsCopy.fields.contains("ربط قناة يوتيوب"))
        assertTrue(SettingsCopy.fields.contains("مفتاح API"))
        assertFalse(SettingsCopy.allVisible.any { it.contains("نقطة الاتصال") })
    }

    @Test fun compoundOrdersPerConnector() {
        val wa = IntentRouter.route("راسل سارة بالواتساب وگول لها هلا واستمر وياها",
            emptyList(), false)
        assertTrue(wa is RouteDecision.Execute)
        assertEquals(ConnectorId.WHATSAPP, (wa as RouteDecision.Execute).contract.connector)
        val ig = IntentRouter.route("ابحث بانستغرام عن طبخ عراقي", emptyList(), false)
        assertTrue("$ig", ig is RouteDecision.Execute || ig is RouteDecision.NeedsBrain)
        if (ig is RouteDecision.Execute) {
            assertEquals(ConnectorId.INSTAGRAM, ig.contract.connector)
            assertEquals(AgentAction.SEARCH, ig.contract.action)
        }
        val tg = IntentRouter.route("افتح تيليغرام وراسل @ro_gy وگول له هلا",
            emptyList(), false)
        assertTrue("$tg", tg is RouteDecision.Execute)
        assertEquals(ConnectorId.TELEGRAM, (tg as RouteDecision.Execute).contract.connector)
        assertEquals(AgentAction.MESSAGE, tg.contract.action)
    }

    @Test fun smartKeyDetectsProviderFromFormat() {
        assertEquals("Anthropic Claude", SmartKey.candidatesFor("sk-ant-abc").first().provider)
        assertEquals("Google Gemini", SmartKey.candidatesFor("AIzaSyExample").first().provider)
        assertEquals("Groq", SmartKey.candidatesFor("gsk_example").first().provider)
        assertEquals("OpenRouter", SmartKey.candidatesFor("sk-or-example").first().provider)
        assertEquals("xAI Grok", SmartKey.candidatesFor("xai-example").first().provider)
        // Unknown format still tries known providers, never invents success.
        assertEquals("Google Gemini", SmartKey.candidatesFor("AQ.ExampleAuthKey").first().provider)
        // Unrecognised format is never sprayed at any provider.
        assertTrue(SmartKey.candidatesFor("whatever").isEmpty())
    }

    @Test fun aramIntroduceOrderExecutesWithFullNameAndConnectedTelegram() {
        // Live acceptance 2026-12-27: Connected Telegram, no app named,
        // «راسل Aram Aoyal وعرفه عن نفسك» produced no reply/execution.
        val selected = IntentRouter.effectiveConnectors(
            emptyList(), listOf(ConnectorId.TELEGRAM))
        val d = IntentRouter.route("راسل Aram Aoyal وعرفه عن نفسك", selected, false)
        assertTrue("$d", d is RouteDecision.Execute)
        val c = (d as RouteDecision.Execute).contract
        assertEquals(ConnectorId.TELEGRAM, c.connector)
        assertEquals("Aram Aoyal", c.person)
        assertTrue(c.topic!!.contains("عرّف بنفسك"))
        assertTrue(c.continuous)
        // Neighbouring general phrasings, not one literal string.
        for (v in listOf(
            "راسل سارة محمد وعرّف بنفسك",
            "كلم أحمد علي واسأله عن المباراة",
            "راسل مريم خالد وهنئها بالفوز",
        )) {
            val r = IntentRouter.route(v, selected, false)
            assertTrue("$v -> $r", r is RouteDecision.Execute)
            assertTrue((r as RouteDecision.Execute).contract.person!!.contains(" "))
            assertFalse(r.contract.topic.isNullOrBlank())
        }
        assertEquals("هوية إيرين الرسمية داخل Telegram.",
            TelegramBotLimits.PROFESSIONAL_DESCRIPTION)
    }

    @Test fun liveVideoChatScenario() {
        // آرام live video 2026-12-27 00:42: هلا / تلجرام / منو انت /
        // المطور / من قام بتطويرك — talk & identity go to the brain,
        // connector name alone selects it, nothing executes as an order.
        assertTrue(IntentRouter.route("هلا", emptyList(), false) is RouteDecision.Chat)
        val tg = IntentRouter.route("تلجرام", emptyList(), false)
        assertTrue(tg is RouteDecision.SelectConnectors)
        assertEquals(listOf(ConnectorId.TELEGRAM),
            (tg as RouteDecision.SelectConnectors).connectors)
        assertTrue(IntentRouter.route("منو انت", emptyList(), false)
            is RouteDecision.MentionOnly)
        assertTrue(IntentRouter.route("المطور", listOf(ConnectorId.TELEGRAM), false)
            !is RouteDecision.Execute)
        assertTrue(IntentRouter.route("من قام بتطويرك", emptyList(), false)
            !is RouteDecision.Execute)
    }
}
