package com.aram.nexora

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitorConnectionTest {
    private fun event(id: String, kind: String, ts: Long) =
        MonitorEvent(id, ts, kind, "شخص", "نص")

    @Test fun `وارد جديد يُشعر ورد إيرين والمكرر لا`() {
        val incoming = event("in-1-2", "incoming", 2)
        assertTrue(NotificationGate.shouldNotify(incoming, emptySet()))
        assertFalse(NotificationGate.shouldNotify(incoming, setOf("in-1-2")))
        assertFalse(NotificationGate.shouldNotify(event("r1", "reply", 3), emptySet()))
        assertFalse(NotificationGate.shouldNotify(event("v1", "voice", 4), emptySet()))
    }

    @Test fun `dedupe بين الوسيطين ودمج snapshot بلا فقدان الحي`() {
        val store = EventStore()
        assertTrue(store.add(event("a", "incoming", 10)))
        assertFalse(store.add(event("a", "incoming", 10)))
        val fresh = store.addSnapshot(
            listOf(event("b", "reply", 5), event("a", "incoming", 10))
        )
        assertEquals(listOf("b"), fresh.map { it.id })
        assertEquals(listOf("b", "a"), store.all().map { it.id })
    }
    @Test fun `صورة المرسل على كل رسائله لا الأخيرة فقط`() {
        val store = EventStore()
        store.add(MonitorEvent("in-9-0", 1, "incoming", "Aram Aoyal", "ليش"))
        store.add(MonitorEvent("in-9-1", 2, "incoming", "Aram Aoyal", "اها"))
        store.add(MonitorEvent("in-9-2", 3, "incoming", "Aram Aoyal", "هلا", avatar = "QUJD"))
        assertTrue(store.all().all { it.avatar == "QUJD" })
    }

    @Test fun `ركلة لا تقتل محاولة اتصال جارية على شبكة بطيئة`() {
        val now = 1_000_000L
        // غير متصل ومحاولة بدأت قبل 10 ثوانٍ: لا ركلة.
        assertFalse(KickGate.shouldKick(false, 0, now - 10_000, 0, now))
        // انقطاع بلا تقدم 40 ثانية: ركلة.
        assertTrue(KickGate.shouldKick(false, 0, now - 40_000, 0, now))
        // متصل وحزم حديثة: لا ركلة مهما تغيرت الشبكة.
        assertFalse(KickGate.shouldKick(true, now - 5_000, now - 60_000, 0, now))
        // متصل ميت صامتاً 50 ثانية: ركلة، وبفاصل أدنى بين ركلتين.
        assertTrue(KickGate.shouldKick(true, now - 50_000, now - 60_000, 0, now))
        assertFalse(KickGate.shouldKick(true, now - 50_000, now - 60_000, now - 5_000, now))
    }
    @Test fun `بحث الرسائل بالاسم والنص وتطبيع عربي`() {
        val events = listOf(
            MonitorEvent("1", 1, "incoming", "فاطمة", "شلونك"),
            MonitorEvent("2", 2, "reply", "إيرين", "أني زين"),
            MonitorEvent("3", 3, "incoming", "Aram", "وين ايرين"),
        )
        assertEquals(listOf(0), MonitorSearch.matches(events, "فاطمه"))
        assertEquals(listOf(1, 2), MonitorSearch.matches(events, "ايرين"))
        assertEquals(emptyList<Int>(), MonitorSearch.matches(events, ""))
        assertEquals(emptyList<Int>(), MonitorSearch.matches(events, "برشلونة"))
    }
}

class MonitorPersonAndTimeTest {
    private val events = listOf(
        MonitorEvent("1", 1, "incoming", "Laith", "هلا", username = "laith",
            chatId = 777, messageId = 42),
        MonitorEvent("2", 2, "reply", "إيرين", "هلا", chatId = 777),
        MonitorEvent("3", 3, "incoming", "H", "سلام", username = "h_user",
            chatId = 888, messageId = 9),
        MonitorEvent("4", 4, "incoming", "Laith", "وينك", username = "laith",
            chatId = 777, messageId = 43),
    )
    @Test fun `بحث يوزر شخص يعرض رسائله فقط`() {
        assertEquals(listOf("1", "4"),
            MonitorSearch.visible(events, "@laith").map { it.id })
        assertEquals(listOf("1", "4"),
            MonitorSearch.personOnly(events, events[0]).map { it.id })
    }
    @Test fun `وقت عربي نظام اثنتي عشرة ساعة`() {
        val tz = java.util.TimeZone.getTimeZone("Asia/Baghdad")
        // 2027-01-01 00:14 Baghdad = 2026-12-31 21:14 UTC
        val out = MonitorTime.format(1798751640000L, tz)!!
        org.junit.Assert.assertTrue(out, out.contains("١٢:١٤"))
        org.junit.Assert.assertFalse(out, out.contains("00:"))
    }
    @Test fun `أمر رد مباشر يحمل هدف الشخص`() {
        val json = MonitorProtocol.buildCommand(
            "c1", 1, "ردي", "direct", events[0])
        val obj = org.json.JSONObject(json)
        assertEquals(777L, obj.getLong("target_chat_id"))
        assertEquals(42L, obj.getLong("target_message_id"))
        assertEquals("laith", obj.getString("target_username"))
    }
}

class ChatTabsTest {
    private fun ev(id: String, kind: String, who: String, chatId: Long?,
                   title: String = "", type: String = "", ts: Long = 1) =
        MonitorEvent(id, ts, kind, who, "نص", chatId = chatId,
            chatTitle = title, chatType = type)

    @org.junit.Test fun splitsPrivateGroupChannel() {
        val events = listOf(
            ev("1", "incoming", "Laith", 777),
            ev("2", "incoming", "H", -1001, "گروبنا"),
            ev("3", "channel_post", "قناتنا", -1002, "قناتنا", "channel"),
            ev("4", "reply", "إيرين", 777, type = "private", ts = 2),
        )
        val chats = listOf(
            MonitorChat(-1002, "channel", "قناتنا", "ch", true, 5, "منشور"),
            MonitorChat(-1009, "channel", "قناة ثانية", "", true, 4, ""),
        )
        org.junit.Assert.assertEquals(listOf(777L),
            ChatTabs.chatsFor("private", chats, events).map { it.chatId })
        org.junit.Assert.assertEquals(listOf(-1001L),
            ChatTabs.chatsFor("group", chats, events).map { it.chatId })
        org.junit.Assert.assertEquals(listOf(-1002L, -1009L),
            ChatTabs.chatsFor("channel", chats, events).map { it.chatId })
        org.junit.Assert.assertEquals(2, ChatTabs.eventsFor(
            MonitorChat(777, "private", "Laith"), events).size)
    }

    @org.junit.Test fun chatSendCommandCarriesTargetChat() {
        val json = MonitorProtocol.buildCommand(
            "c1", 1L, "منشور", "chat_send", null,
            MonitorChat(-1002, "channel", "قناتنا", "ch"))
        org.junit.Assert.assertTrue(json.contains("\"chat_send\""))
        org.junit.Assert.assertTrue(json.contains("-1002"))
        org.junit.Assert.assertTrue(json.contains("channel"))
    }

    @org.junit.Test fun chatRowAvatarFromRegistryAndEvents() {
        val chats = listOf(MonitorChat(777, "private", "Fatima",
            "angelfof", true, 5, "هلا", avatar = "QUJD"))
        val merged = ChatTabs.chatsFor("private", chats, emptyList())
        org.junit.Assert.assertEquals("QUJD", merged[0].avatar)
        val fromEvent = ChatTabs.chatsFor("private", emptyList(), listOf(
            ev("9", "incoming", "Fatima", 777, type = "private")
                .copy(avatar = "REVG")))
        org.junit.Assert.assertEquals("REVG", fromEvent[0].avatar)
    }

    @org.junit.Test fun storeCapsEventsAndOldMedia() {
        val store = EventStore()
        for (i in 1..6500) store.add(MonitorEvent(
            "e$i", i.toLong(), "incoming", "شخص", "نص",
            mediaType = "image", media = "QUJD", chatId = 777))
        val all = store.all()
        // المحادثات كلها تظهر: سقف نصي 6000 لا 800 يطرد الأرشيف.
        org.junit.Assert.assertEquals(6000, all.size)
        org.junit.Assert.assertEquals(6000, store.countFor(777))
        org.junit.Assert.assertEquals(12, all.count { it.media.isNotEmpty() })
        org.junit.Assert.assertTrue(all.all { it.ts > 0 })
    }
}

class MonitorSearchUnionTest {
    private val events = listOf(
        MonitorEvent("1", 1, "incoming", "Laith", "برشلونة تفوز",
            username = "laith", chatId = 777),
        MonitorEvent("2", 2, "reply", "إيرين", "برشلونة قوية", chatId = 777),
        MonitorEvent("3", 3, "incoming", "H", "سلام", username = "h_user",
            chatId = 888),
    )
    @org.junit.Test fun searchIncludesPersonAndMessageText() {
        // اسم الشخص ورسائله ونص الرسائل معاً، لا واحد يخفي الثاني.
        org.junit.Assert.assertEquals(listOf("1"),
            MonitorSearch.visible(events, "laith").map { it.id })
        org.junit.Assert.assertEquals(listOf("1", "2"),
            MonitorSearch.visible(events, "برشلونه").map { it.id })
        org.junit.Assert.assertEquals(setOf(777L),
            MonitorSearch.chatIdsMatching(events, "برشلونه"))
        org.junit.Assert.assertEquals(setOf(888L),
            MonitorSearch.chatIdsMatching(events, "h_user"))
    }
}

class ArchiveCompleteTest {
    @org.junit.Test fun trackerNeedsEveryChunk() {
        var st = ArchiveTracker.onChunk(null, 60, 0, 2)
        org.junit.Assert.assertFalse(st.complete)
        st = ArchiveTracker.onChunk(st, 60, 0, 2)
        org.junit.Assert.assertFalse(st.complete)
        st = ArchiveTracker.onChunk(st, 60, 1, 2)
        org.junit.Assert.assertTrue(st.complete)
        // جولة جديدة بعدد مختلف تبدأ من الصفر.
        st = ArchiveTracker.onChunk(st, 61, 0, 2)
        org.junit.Assert.assertFalse(st.complete)
    }
    @org.junit.Test fun archivePayloadCarriesCompleteness() {
        val json = """{"kind":"archive","chat_id":7051060350,"total":60,"chunk":0,"chunks":1,"events":[{"id":"h1","ts":1,"kind":"incoming","who":"JoJo","text":"hi","chat_id":7051060350}]}"""
        val incoming = MonitorProtocol.parseIncoming(json)
            as MonitorProtocol.Incoming.Snapshot
        org.junit.Assert.assertEquals(7051060350L, incoming.archiveChatId)
        org.junit.Assert.assertEquals(60, incoming.archiveTotal)
        org.junit.Assert.assertEquals(1, incoming.events.size)
    }
    @org.junit.Test fun bubbleTextDirectionByContent() {
        org.junit.Assert.assertTrue(
            BubbleLayout.textIsLtr("That's between him and his conscience."))
        org.junit.Assert.assertFalse(
            BubbleLayout.textIsLtr("هلا بيك شلونك اليوم"))
        org.junit.Assert.assertFalse(BubbleLayout.textIsLtr(""))
    }
    @org.junit.Test fun fullChatArchiveSurvivesStore() {
        // محادثة 60 رسالة + لقطات محادثات أخرى: لا تُطرد.
        val store = EventStore()
        for (i in 1..60) store.add(MonitorEvent(
            "hist-$i", i.toLong(), "incoming", "JoJo", "رسالة $i",
            chatId = 7051060350))
        for (c in 1..50) for (i in 1..3) store.add(MonitorEvent(
            "snap-$c-$i", 1000L + c * 10 + i, "incoming", "شخص",
            "نص", chatId = c.toLong()))
        org.junit.Assert.assertEquals(60, store.countFor(7051060350))
    }
}
