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
}
