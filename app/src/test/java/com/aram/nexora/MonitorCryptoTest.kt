package com.aram.nexora

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * اختبارات قناة المراقبة (2.9.0): ChaCha20 بمتجه RFC 8439،
 * تشفير/فك/عبث، اشتقاق الموضوع، فك اللقطة والأحداث والأوامر.
 */
class MonitorCryptoTest {

    private fun hexToBytes(hex: String): ByteArray =
        hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    @Test
    fun chacha20Rfc8439EncryptionVector() {
        // RFC 8439 §2.4.2
        val key = ByteArray(32) { it.toByte() }
        val nonce = hexToBytes("000000000000004a00000000")
        val plaintext = ("Ladies and Gentlemen of the class of '99: If I could " +
            "offer you only one tip for the future, sunscreen would be it.")
            .toByteArray(Charsets.UTF_8)
        val cipher = ChaCha20.crypt(key, nonce, 1, plaintext)
        assertEquals(
            "6e2e359a2568f98041ba0728dd0d6981e97e7aec1d4360c20a27afccfd9fae0b" +
                "f91b65c5524733ab8f593dabcd62b3571639d624e65152ab8f530c359f0861" +
                "d807ca0dbf500d6a6156a38e088a22b65e52bc514d16ccf806818ce91ab779" +
                "37365af90bbf74a35be6b40b8eedf2785e42874d",
            cipher.toHex(),
        )
        // الفك هو العملية نفسها
        assertEquals(
            String(plaintext, Charsets.UTF_8),
            String(ChaCha20.crypt(key, nonce, 1, cipher), Charsets.UTF_8),
        )
    }

    @Test
    fun chacha20ZeroVector() {
        val keystream = ChaCha20.block(ByteArray(32), ByteArray(12), 0)
        assertEquals(
            "76b8e0ada0f13d90405d6ae55386bd28bdd219b8a08ded1aa836efcc8b770dc7" +
                "da41597c5157488d7724e03fb8d84a376a43b8f41518a11cc387b669b2ee6586",
            keystream.toHex(),
        )
    }

    @Test
    fun normalizeCodeUppercaseStripsDashesAndSpaces() {
        assertEquals("ABCD1234", MonitorCrypto.normalizeCode(" ab-cd 1234 "))
        assertEquals("XYZ9", MonitorCrypto.normalizeCode("xyz-9"))
    }

    @Test
    fun topicDerivationShapeAndStability() {
        val code = MonitorCrypto.normalizeCode("test-code-1234")
        val topic = MonitorCrypto.deriveTopic(code)
        assertTrue(topic.startsWith("eren/mon/"))
        val suffix = topic.removePrefix("eren/mon/")
        assertEquals(32, suffix.length)
        assertTrue(suffix.all { it in '0'..'9' || it in 'a'..'f' })
        // ثابت لنفس الرمز، مختلف لرمز آخر
        assertEquals(topic, MonitorCrypto.deriveTopic(code))
        assertNotEquals(topic, MonitorCrypto.deriveTopic("OTHERCODE99"))
        assertEquals("$topic/events", MonitorCrypto.eventsTopic(code))
        assertEquals("$topic/cmd", MonitorCrypto.cmdTopic(code))
        // المفتاح 32 بايت ومختلف عن اشتقاق الموضوع
        assertEquals(32, MonitorCrypto.deriveKey(code).size)
    }

    @Test
    fun sealOpenRoundTripArabicJson() {
        val key = MonitorCrypto.deriveKey("PAIRCODE42")
        val json = """{"id":"e1","ts":1766822400000,"kind":"reply","who":"إيرين","text":"تمام، وصلت."}"""
        val wire = MonitorCrypto.seal(key, json)
        assertEquals(json, MonitorCrypto.open(key, wire))
        // السلك base64(nonce12 + tag16 + cipher)
        val raw = Base64.getDecoder().decode(wire)
        assertEquals(12 + 16 + json.toByteArray(Charsets.UTF_8).size, raw.size)
    }

    @Test
    fun openRejectsTamperingAndWrongKey() {
        val key = MonitorCrypto.deriveKey("PAIRCODE42")
        val wire = MonitorCrypto.seal(key, """{"id":"e1","text":"سر"}""")
        val raw = Base64.getDecoder().decode(wire)

        // عبث بالنص المشفر
        val tamperedCipher = raw.copyOf()
        tamperedCipher[tamperedCipher.size - 1] =
            (tamperedCipher[tamperedCipher.size - 1].toInt() xor 1).toByte()
        assertNull(MonitorCrypto.open(key, Base64.getEncoder().encodeToString(tamperedCipher)))

        // عبث بالوسم
        val tamperedTag = raw.copyOf()
        tamperedTag[12] = (tamperedTag[12].toInt() xor 1).toByte()
        assertNull(MonitorCrypto.open(key, Base64.getEncoder().encodeToString(tamperedTag)))

        // عبث بالـ nonce
        val tamperedNonce = raw.copyOf()
        tamperedNonce[0] = (tamperedNonce[0].toInt() xor 1).toByte()
        assertNull(MonitorCrypto.open(key, Base64.getEncoder().encodeToString(tamperedNonce)))

        // مفتاح خاطئ ومدخلات تالفة
        assertNull(MonitorCrypto.open(MonitorCrypto.deriveKey("WRONGCODE1"), wire))
        assertNull(MonitorCrypto.open(key, "!!!not-base64!!!"))
        assertNull(MonitorCrypto.open(key, Base64.getEncoder().encodeToString(ByteArray(10))))
    }

    @Test
    fun parseSingleEvent() {
        val incoming = MonitorProtocol.parseIncoming(
            """{"id":"e7","ts":1766822400,"kind":"message","who":"فاطمة","text":"هلا"}"""
        )
        assertTrue(incoming is MonitorProtocol.Incoming.Single)
        val event = (incoming as MonitorProtocol.Incoming.Single).event
        assertEquals("e7", event.id)
        assertEquals(1766822400L, event.ts)
        assertEquals("message", event.kind)
        assertEquals("فاطمة", event.who)
        assertEquals("هلا", event.text)
    }

    @Test
    fun parseSnapshot() {
        val incoming = MonitorProtocol.parseIncoming(
            """{"kind":"snapshot","events":[""" +
                """{"id":"a","ts":1,"kind":"message","who":"آرام","text":"واحد"},""" +
                """{"id":"b","ts":2,"kind":"reply","who":"إيرين","text":"اثنين"}]}"""
        )
        assertTrue(incoming is MonitorProtocol.Incoming.Snapshot)
        val events = (incoming as MonitorProtocol.Incoming.Snapshot).events
        assertEquals(2, events.size)
        assertEquals("a", events[0].id)
        assertEquals("إيرين", events[1].who)
        assertEquals("اثنين", events[1].text)
    }

    @Test
    fun parseArchiveAndBuildRequest() {
        val incoming = MonitorProtocol.parseIncoming(
            """{"kind":"archive","chat_id":111,"events":[""" +
                """{"id":"hist-111-00000","ts":0,"kind":"incoming","who":"نور","text":"سلام","chat_id":111,"chat_type":"private"}]}"""
        )
        assertTrue(incoming is MonitorProtocol.Incoming.Snapshot)
        val events = (incoming as MonitorProtocol.Incoming.Snapshot).events
        assertEquals(1, events.size)
        assertEquals(111L, events[0].chatId)
        val req = JSONObject(MonitorProtocol.buildArchiveRequest(111L))
        assertEquals("archive_request", req.getString("kind"))
        assertEquals(111L, req.getLong("chat_id"))
    }

    @Test
    fun parseInvalidInputs() {
        assertEquals(
            MonitorProtocol.Incoming.Invalid,
            MonitorProtocol.parseIncoming("not json"),
        )
        assertEquals(
            MonitorProtocol.Incoming.Invalid,
            MonitorProtocol.parseIncoming("""{"kind":"snapshot"}"""),
        )
    }

    @Test
    fun buildCommandShape() {
        val order = JSONObject(MonitorProtocol.buildCommand("c1", 123L, "راسل فاطمة", "order"))
        assertEquals("c1", order.getString("id"))
        assertEquals(123L, order.getLong("ts"))
        assertEquals("راسل فاطمة", order.getString("text"))
        assertEquals("order", order.getString("mode"))

        val direct = JSONObject(MonitorProtocol.buildCommand("c2", 124L, "تمام", "direct"))
        assertEquals("direct", direct.getString("mode"))
    }

    @Test
    fun sealedCommandOpensWithSameKey() {
        // محاكاة طرفي القناة: الهاتف يشفر أمراً، الخادم يفكه بنفس الاشتقاق.
        val code = MonitorCrypto.normalizeCode("pair-code-42")
        val json = MonitorProtocol.buildCommand("c9", 999L, "توقف", "order")
        val wire = MonitorCrypto.seal(MonitorCrypto.deriveKey(code), json)
        assertEquals(json, MonitorCrypto.open(MonitorCrypto.deriveKey(code), wire))
    }
}
