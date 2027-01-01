package com.aram.nexora

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * عميل MQTT 3.1.1 صغير مكتوب يدوياً فوق TLS مباشر — بلا أي مكتبة جديدة.
 *
 * يتصل من الهاتف إلى broker.emqx.io:8883، يشترك بموضوع أحداث المراقبة
 * وينشر الأوامر. هذا اتصال مراقبة فقط؛ لا يمسّ بوت تيليغرام ولا اتصاله
 * على الخادم بأي شكل.
 *
 * الحزم المدعومة: CONNECT/CONNACK، SUBSCRIBE/SUBACK، PUBLISH (QoS 0/1)
 * مع PUBACK، PINGREQ/PINGRESP، DISCONNECT.
 */
class MqttClient(
    private val host: String = "broker.emqx.io",
    private val port: Int = 8883,
    private val clientId: String,
    private val keepAliveSec: Int = 60,
) {
    interface Listener {
        /** أي حزمة وصلت (PINGRESP أيضاً): دليل حياة الاتصال. */
        fun onPacket() {}
        /** وصلت رسالة على موضوع مشترك فيه. */
        fun onMessage(topic: String, payload: ByteArray)
        /** انقطع الاتصال (سبب صادق، لا ادعاء). */
        fun onDisconnected(reason: String)
    }

    @Volatile var listener: Listener? = null

    @Volatile
    var connected: Boolean = false
        private set

    private var socket: SSLSocket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private val writeLock = Any()
    private val packetIds = AtomicInteger(1)
    private val pendingAcks = ConcurrentHashMap<Int, (Boolean) -> Unit>()

    @Volatile private var readerThread: Thread? = null
    @Volatile private var pingThread: Thread? = null
    @Volatile private var closedByUser = false

    /**
     * اتصال + اشتراك متزامنان (يُستدعى من خيط خلفي). يرمي IOException
     * عند الفشل حتى يعرض المستدعي حالة صادقة ويعيد المحاولة بتراجع.
     */
    fun connectAndSubscribe(topic: String, timeoutMs: Int = 15_000) {
        closedByUser = false
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val sock = factory.createSocket() as SSLSocket
        sock.tcpNoDelay = true
        runCatching { sock.keepAlive = true }
        sock.connect(InetSocketAddress(host, port), timeoutMs)
        sock.soTimeout = timeoutMs
        sock.startHandshake()
        socket = sock
        val inp = BufferedInputStream(sock.getInputStream())
        val out = BufferedOutputStream(sock.getOutputStream())
        input = inp
        output = out

        // CONNECT
        writePacket(MqttPackets.connect(clientId, keepAliveSec, cleanSession = true))
        val connack = MqttPackets.readPacket(inp)
            ?: throw IOException("انقطع الاتصال قبل CONNACK")
        if (connack.type != MqttPackets.CONNACK) {
            throw IOException("رد غير متوقع من الوسيط: ${connack.type}")
        }
        val returnCode = if (connack.body.size >= 2) connack.body[1].toInt() and 0xFF else -1
        if (returnCode != 0) throw IOException("رفض الوسيط الاتصال (رمز $returnCode)")

        // SUBSCRIBE QoS 1
        val subId = nextPacketId()
        writePacket(MqttPackets.subscribe(subId, topic, qos = 1))
        val suback = MqttPackets.readPacket(inp)
            ?: throw IOException("انقطع الاتصال قبل SUBACK")
        if (suback.type != MqttPackets.SUBACK) {
            throw IOException("رد اشتراك غير متوقع: ${suback.type}")
        }
        val granted = if (suback.body.size >= 3) suback.body[2].toInt() and 0xFF else 0x80
        if (granted == 0x80) throw IOException("رفض الوسيط الاشتراك")

        // من هنا الاتصال حيّ فعلاً: قراءة مستمرة + نبض keepalive.
        sock.soTimeout = keepAliveSec * 1000 + 15_000
        connected = true
        readerThread = Thread({ readLoop(inp) }, "eren-mqtt-reader").apply {
            isDaemon = true; start()
        }
        pingThread = Thread({ pingLoop() }, "eren-mqtt-ping").apply {
            isDaemon = true; start()
        }
    }

    /**
     * نشر QoS 1. onResult(true) فقط عند وصول PUBACK من الوسيط —
     * لا ادعاء إرسال قبل الدليل. مهلة الانتظار بيد المستدعي عبر
     * [publishAndWait] أو التعامل مع عدم النداء.
     */
    fun publish(topic: String, payload: ByteArray, onResult: (Boolean) -> Unit) {
        if (!connected) {
            onResult(false)
            return
        }
        val id = nextPacketId()
        pendingAcks[id] = onResult
        try {
            writePacket(MqttPackets.publish(topic, payload, qos = 1, packetId = id))
        } catch (e: Exception) {
            pendingAcks.remove(id)
            onResult(false)
            fail("فشل الكتابة إلى الوسيط: ${e.message}")
        }
    }

    /** إغلاق مقصود (تغيير رمز الاقتران أو مغادرة الشاشة). */
    fun disconnect() {
        val wasConnected = connected
        closedByUser = true
        connected = false
        runCatching { writePacket(MqttPackets.disconnect()) }
        closeSocket()
        failPending()
        // إيقاظ خيط الوسيط المنتظر دائماً، وإلا علقت إعادة الاتصال
        // حتى فتح التطبيق (جذر فشل 2.9.3 الحي).
        if (wasConnected) listener?.onDisconnected("أُغلق للاتصال من جديد")
    }

    private fun readLoop(inp: InputStream) {
        var reason = "انقطع الاتصال بالوسيط"
        try {
            while (true) {
                val packet = MqttPackets.readPacket(inp) ?: break
                listener?.onPacket()
                when (packet.type) {
                    MqttPackets.PUBLISH -> {
                        val msg = MqttPackets.parsePublish(packet)
                        if (msg.qos == 1 && msg.packetId != null) {
                            runCatching { writePacket(MqttPackets.puback(msg.packetId)) }
                        }
                        listener?.onMessage(msg.topic, msg.payload)
                    }
                    MqttPackets.PUBACK -> {
                        val id = MqttPackets.packetIdOf(packet)
                        if (id != null) pendingAcks.remove(id)?.invoke(true)
                    }
                    MqttPackets.PINGRESP -> Unit
                    else -> Unit
                }
            }
        } catch (e: EOFException) {
            reason = "أغلق الوسيط الاتصال"
        } catch (e: Exception) {
            if (!closedByUser) reason = "انقطع الاتصال: ${e.message ?: e.javaClass.simpleName}"
        }
        val wasConnected = connected
        connected = false
        closeSocket()
        failPending()
        if (wasConnected) listener?.onDisconnected(reason)
    }

    private fun pingLoop() {
        val intervalMs = (keepAliveSec * 1000L) / 2
        while (connected && !closedByUser) {
            try {
                Thread.sleep(intervalMs)
            } catch (e: InterruptedException) {
                return
            }
            if (!connected || closedByUser) return
            try {
                writePacket(MqttPackets.pingreq())
            } catch (e: Exception) {
                fail("فشل نبض الاتصال: ${e.message}")
                return
            }
        }
    }

    private fun fail(reason: String) {
        val wasConnected = connected
        connected = false
        closeSocket()
        failPending()
        if (wasConnected) listener?.onDisconnected(reason)
    }

    private fun failPending() {
        val pending = pendingAcks.values.toList()
        pendingAcks.clear()
        pending.forEach { runCatching { it(false) } }
    }

    private fun closeSocket() {
        runCatching { socket?.close() }
        socket = null
        input = null
        output = null
    }

    private fun writePacket(bytes: ByteArray) {
        val out = output ?: throw IOException("لا اتصال")
        synchronized(writeLock) {
            out.write(bytes)
            out.flush()
        }
    }

    private fun nextPacketId(): Int {
        while (true) {
            val id = packetIds.getAndIncrement() and 0xFFFF
            if (id != 0) return id
        }
    }
}

/** ترميز/فك حزم MQTT 3.1.1 — دوال نقية قابلة للاختبار. */
object MqttPackets {
    const val CONNECT = 1
    const val CONNACK = 2
    const val PUBLISH = 3
    const val PUBACK = 4
    const val SUBSCRIBE = 8
    const val SUBACK = 9
    const val PINGREQ = 12
    const val PINGRESP = 13
    const val DISCONNECT = 14

    data class Packet(val type: Int, val flags: Int, val body: ByteArray) {
        override fun equals(other: Any?): Boolean =
            other is Packet && type == other.type && flags == other.flags && body.contentEquals(other.body)
        override fun hashCode(): Int = 31 * (31 * type + flags) + body.contentHashCode()
    }

    data class PublishMessage(
        val topic: String,
        val payload: ByteArray,
        val qos: Int,
        val packetId: Int?,
    ) {
        override fun equals(other: Any?): Boolean =
            other is PublishMessage && topic == other.topic && qos == other.qos &&
                packetId == other.packetId && payload.contentEquals(other.payload)
        override fun hashCode(): Int =
            31 * (31 * (31 * topic.hashCode() + qos) + (packetId ?: 0)) + payload.contentHashCode()
    }

    fun connect(clientId: String, keepAliveSec: Int, cleanSession: Boolean = true): ByteArray {
        val variable = utf8("MQTT") + byteArrayOf(4, if (cleanSession) 0x02 else 0x00) +
            u16(keepAliveSec)
        val payload = utf8(clientId)
        return packet(CONNECT, 0, variable + payload)
    }

    fun subscribe(packetId: Int, topic: String, qos: Int): ByteArray =
        packet(SUBSCRIBE, 0x02, u16(packetId) + utf8(topic) + byteArrayOf(qos.toByte()))

    fun publish(topic: String, payload: ByteArray, qos: Int, packetId: Int?): ByteArray {
        val flags = (qos and 0x03) shl 1
        val variable = if (qos > 0) {
            utf8(topic) + u16(requireNotNull(packetId) { "QoS>0 needs packetId" })
        } else {
            utf8(topic)
        }
        return packet(PUBLISH, flags, variable + payload)
    }

    fun puback(packetId: Int): ByteArray = packet(PUBACK, 0, u16(packetId))
    fun pingreq(): ByteArray = packet(PINGREQ, 0, ByteArray(0))
    fun disconnect(): ByteArray = packet(DISCONNECT, 0, ByteArray(0))

    fun parsePublish(packet: Packet): PublishMessage {
        require(packet.type == PUBLISH) { "not a PUBLISH packet" }
        val qos = (packet.flags shr 1) and 0x03
        val body = packet.body
        require(body.size >= 2) { "truncated PUBLISH" }
        val topicLen = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
        require(body.size >= 2 + topicLen) { "truncated PUBLISH topic" }
        val topic = String(body, 2, topicLen, Charsets.UTF_8)
        var offset = 2 + topicLen
        val packetId = if (qos > 0) {
            require(body.size >= offset + 2) { "truncated PUBLISH packetId" }
            val id = ((body[offset].toInt() and 0xFF) shl 8) or (body[offset + 1].toInt() and 0xFF)
            offset += 2
            id
        } else null
        return PublishMessage(topic, body.copyOfRange(offset, body.size), qos, packetId)
    }

    fun packetIdOf(packet: Packet): Int? {
        if (packet.body.size < 2) return null
        return ((packet.body[0].toInt() and 0xFF) shl 8) or (packet.body[1].toInt() and 0xFF)
    }

    /** قراءة حزمة كاملة؛ null عند إغلاق نظيف قبل أي بايت. */
    fun readPacket(input: InputStream): Packet? {
        val first = input.read()
        if (first < 0) return null
        var remaining = 0
        var multiplier = 1
        var digits = 0
        while (true) {
            val b = input.read()
            if (b < 0) throw EOFException("انقطع أثناء طول الحزمة")
            remaining += (b and 0x7F) * multiplier
            digits++
            if (b and 0x80 == 0) break
            if (digits >= 4) throw IOException("طول حزمة MQTT غير صالح")
            multiplier *= 128
        }
        if (remaining > 4 * 1024 * 1024) throw IOException("حزمة MQTT أكبر من الحد")
        val body = ByteArray(remaining)
        var read = 0
        while (read < remaining) {
            val n = input.read(body, read, remaining - read)
            if (n < 0) throw EOFException("انقطع أثناء جسم الحزمة")
            read += n
        }
        return Packet(first shr 4, first and 0x0F, body)
    }

    private fun packet(type: Int, flags: Int, body: ByteArray): ByteArray {
        val header = byteArrayOf(((type shl 4) or flags).toByte()) + encodeRemainingLength(body.size)
        return header + body
    }

    fun encodeRemainingLength(length: Int): ByteArray {
        require(length in 0..268_435_455) { "remaining length out of range" }
        var value = length
        val out = ArrayList<Byte>(4)
        do {
            var digit = value % 128
            value /= 128
            if (value > 0) digit = digit or 0x80
            out.add(digit.toByte())
        } while (value > 0)
        return out.toByteArray()
    }

    private fun utf8(s: String): ByteArray {
        val bytes = s.toByteArray(Charsets.UTF_8)
        return u16(bytes.size) + bytes
    }

    private fun u16(v: Int): ByteArray =
        byteArrayOf(((v shr 8) and 0xFF).toByte(), (v and 0xFF).toByte())

    private fun List<Byte>.toByteArray(): ByteArray {
        val out = ByteArray(size)
        forEachIndexed { i, b -> out[i] = b }
        return out
    }
}
