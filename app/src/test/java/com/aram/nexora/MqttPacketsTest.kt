package com.aram.nexora

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream

/** اختبارات ترميز/فك حزم MQTT 3.1.1 لعميل المراقبة اليدوي. */
class MqttPacketsTest {

    @Test
    fun connectPacketShape() {
        val bytes = MqttPackets.connect("eren-mon-test", keepAliveSec = 60)
        val packet = MqttPackets.readPacket(ByteArrayInputStream(bytes))!!
        assertEquals(MqttPackets.CONNECT, packet.type)
        // "MQTT" + مستوى 4 + clean session + keepalive 60
        val body = packet.body
        assertEquals(0, body[0].toInt())
        assertEquals(4, body[1].toInt())
        assertEquals("MQTT", String(body, 2, 4, Charsets.UTF_8))
        assertEquals(4, body[6].toInt())
        assertEquals(0x02, body[7].toInt())
        assertEquals(60, ((body[8].toInt() and 0xFF) shl 8) or (body[9].toInt() and 0xFF))
    }

    @Test
    fun subscribePacketShape() {
        val bytes = MqttPackets.subscribe(7, "eren/mon/abc/events", qos = 1)
        val packet = MqttPackets.readPacket(ByteArrayInputStream(bytes))!!
        assertEquals(MqttPackets.SUBSCRIBE, packet.type)
        assertEquals(0x02, packet.flags)
        assertEquals(7, MqttPackets.packetIdOf(packet))
        assertEquals(1, packet.body[packet.body.size - 1].toInt())
    }

    @Test
    fun publishQos1RoundTrip() {
        val payload = "base64-wire".toByteArray(Charsets.UTF_8)
        val bytes = MqttPackets.publish("eren/mon/abc/cmd", payload, qos = 1, packetId = 42)
        val packet = MqttPackets.readPacket(ByteArrayInputStream(bytes))!!
        assertEquals(MqttPackets.PUBLISH, packet.type)
        val msg = MqttPackets.parsePublish(packet)
        assertEquals("eren/mon/abc/cmd", msg.topic)
        assertEquals(1, msg.qos)
        assertEquals(42, msg.packetId)
        assertArrayEquals(payload, msg.payload)
    }

    @Test
    fun publishQos0RoundTripLargePayload() {
        val payload = ByteArray(500) { (it % 251).toByte() }
        val bytes = MqttPackets.publish("eren/mon/abc/events", payload, qos = 0, packetId = null)
        val packet = MqttPackets.readPacket(ByteArrayInputStream(bytes))!!
        val msg = MqttPackets.parsePublish(packet)
        assertEquals(0, msg.qos)
        assertNull(msg.packetId)
        assertArrayEquals(payload, msg.payload)
    }

    @Test
    fun remainingLengthEncoding() {
        assertArrayEquals(byteArrayOf(0), MqttPackets.encodeRemainingLength(0))
        assertArrayEquals(byteArrayOf(127), MqttPackets.encodeRemainingLength(127))
        assertArrayEquals(
            byteArrayOf(0x80.toByte(), 0x01),
            MqttPackets.encodeRemainingLength(128),
        )
        assertArrayEquals(
            byteArrayOf(0xFF.toByte(), 0x7F),
            MqttPackets.encodeRemainingLength(16383),
        )
        assertArrayEquals(
            byteArrayOf(0x80.toByte(), 0x80.toByte(), 0x01),
            MqttPackets.encodeRemainingLength(16384),
        )
    }

    @Test
    fun pingAndDisconnectAndPuback() {
        val ping = MqttPackets.readPacket(ByteArrayInputStream(MqttPackets.pingreq()))!!
        assertEquals(MqttPackets.PINGREQ, ping.type)
        assertEquals(0, ping.body.size)

        val disc = MqttPackets.readPacket(ByteArrayInputStream(MqttPackets.disconnect()))!!
        assertEquals(MqttPackets.DISCONNECT, disc.type)

        val ack = MqttPackets.readPacket(ByteArrayInputStream(MqttPackets.puback(513)))!!
        assertEquals(MqttPackets.PUBACK, ack.type)
        assertEquals(513, MqttPackets.packetIdOf(ack))
    }

    @Test
    fun readPacketCleanEofReturnsNull() {
        assertNull(MqttPackets.readPacket(ByteArrayInputStream(ByteArray(0))))
    }
}
