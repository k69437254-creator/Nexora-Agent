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
