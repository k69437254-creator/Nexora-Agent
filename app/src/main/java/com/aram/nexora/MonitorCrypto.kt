package com.aram.nexora

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * قناة المراقبة بين الهاتف وبوت الخادم (EREN AGENT 2.9.0).
 *
 * الهاتف غرفة مراقبة فقط: لا توكن بوت، لا مفاتيح عقل، لا getUpdates.
 * البوت يعيش على الخادم؛ الهاتف يشترك بقناة MQTT مشفّرة بمفتاح مشتق
 * من رمز اقتران يدخله آرام مرة واحدة، فيرى محادثات إيرين وردوده ويرسل
 * أوامر/ردوداً مباشرة عبر القناة نفسها. لا شيء هنا يمسّ اتصال البوت.
 *
 * البروتوكول حرفياً (متفق عليه مع جانب الخادم):
 *  - تطبيع الرمز: uppercase وحذف '-' والمسافات.
 *  - key   = SHA256("eren-monitor-v1:" + code)
 *  - topic = "eren/mon/" + أول 32 حرف hex من SHA256("topic:" + code)
 *  - الاشتراك topic+"/events"، النشر topic+"/cmd".
 *  - التشفير ChaCha20 (RFC 8439) nonce ‏12 بايت، counter ‏0،
 *    + HMAC-SHA256(key, nonce+cipher) أول 16 بايت.
 *  - السلك: base64(nonce + tag + cipher).
 *  - حدث: {"id","ts","kind","who","text"} ولقطة {"kind":"snapshot","events":[...]}.
 *  - أمر: {"id","ts","text","mode":"order"|"direct"}.
 */
object MonitorCrypto {

    private val random = SecureRandom()

    /** تطبيع رمز الاقتران: أحرف كبيرة، بلا شرطات ولا مسافات. */
    fun normalizeCode(raw: String): String =
        raw.uppercase().replace("-", "").replace(" ", "").replace("\t", "").trim()

    fun deriveKey(code: String): ByteArray =
        sha256("eren-monitor-v1:$code".toByteArray(Charsets.UTF_8))

    fun deriveTopic(code: String): String {
        val hex = sha256("topic:$code".toByteArray(Charsets.UTF_8)).toHex()
        return "eren/mon/" + hex.substring(0, 32)
    }

    fun eventsTopic(code: String): String = deriveTopic(code) + "/events"
    fun cmdTopic(code: String): String = deriveTopic(code) + "/cmd"

    /** تشفير نص JSON إلى سلك base64(nonce+tag+cipher). */
    fun seal(key: ByteArray, plaintext: String): String {
        val nonce = ByteArray(12).also { random.nextBytes(it) }
        return sealWithNonce(key, nonce, plaintext.toByteArray(Charsets.UTF_8))
    }

    fun sealWithNonce(key: ByteArray, nonce: ByteArray, plain: ByteArray): String {
        require(nonce.size == 12) { "nonce must be 12 bytes" }
        val cipher = ChaCha20.crypt(key, nonce, 0, plain)
        val tag = hmac(key, nonce + cipher).copyOf(16)
        return Base64.getEncoder().encodeToString(nonce + tag + cipher)
    }

    /**
     * فك سلك وارد. يرجع null عند أي عبث أو تلف أو مفتاح خاطئ —
     * لا يُعرض حدث لم يثبت صحته أبداً.
     */
    fun open(key: ByteArray, wire: String): String? {
        val raw = try {
            Base64.getDecoder().decode(wire.trim())
        } catch (e: Exception) {
            return null
        }
        if (raw.size < 12 + 16) return null
        val nonce = raw.copyOfRange(0, 12)
        val tag = raw.copyOfRange(12, 28)
        val cipher = raw.copyOfRange(28, raw.size)
        val expected = hmac(key, nonce + cipher).copyOf(16)
        if (!MessageDigest.isEqual(tag, expected)) return null
        return String(ChaCha20.crypt(key, nonce, 0, cipher), Charsets.UTF_8)
    }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it) }
}

/** ChaCha20 كما في RFC 8439: مفتاح 32 بايت، nonce ‏12 بايت، عدّاد 32 بت. */
object ChaCha20 {

    fun crypt(key: ByteArray, nonce: ByteArray, counter: Int, data: ByteArray): ByteArray {
        require(key.size == 32) { "key must be 32 bytes" }
        require(nonce.size == 12) { "nonce must be 12 bytes" }
        val out = ByteArray(data.size)
        var ctr = counter
        var offset = 0
        while (offset < data.size) {
            val keystream = block(key, nonce, ctr)
            ctr++
            val n = minOf(64, data.size - offset)
            for (i in 0 until n) {
                out[offset + i] = (data[offset + i].toInt() xor keystream[i].toInt()).toByte()
            }
            offset += n
        }
        return out
    }

    fun block(key: ByteArray, nonce: ByteArray, counter: Int): ByteArray {
        val state = IntArray(16)
        // "expand 32-byte k"
        state[0] = 0x61707865
        state[1] = 0x3320646e
        state[2] = 0x79622d32
        state[3] = 0x6b206574
        for (i in 0 until 8) state[4 + i] = leInt(key, i * 4)
        state[12] = counter
        for (i in 0 until 3) state[13 + i] = leInt(nonce, i * 4)

        val work = state.copyOf()
        repeat(10) {
            quarterRound(work, 0, 4, 8, 12)
            quarterRound(work, 1, 5, 9, 13)
            quarterRound(work, 2, 6, 10, 14)
            quarterRound(work, 3, 7, 11, 15)
            quarterRound(work, 0, 5, 10, 15)
            quarterRound(work, 1, 6, 11, 12)
            quarterRound(work, 2, 7, 8, 13)
            quarterRound(work, 3, 4, 9, 14)
        }
        val out = ByteArray(64)
        for (i in 0 until 16) {
            val v = work[i] + state[i]
            out[i * 4] = v.toByte()
            out[i * 4 + 1] = (v ushr 8).toByte()
            out[i * 4 + 2] = (v ushr 16).toByte()
            out[i * 4 + 3] = (v ushr 24).toByte()
        }
        return out
    }

    private fun leInt(b: ByteArray, offset: Int): Int =
        (b[offset].toInt() and 0xFF) or
            ((b[offset + 1].toInt() and 0xFF) shl 8) or
            ((b[offset + 2].toInt() and 0xFF) shl 16) or
            ((b[offset + 3].toInt() and 0xFF) shl 24)

    private fun quarterRound(s: IntArray, a: Int, b: Int, c: Int, d: Int) {
        s[a] += s[b]; s[d] = (s[d] xor s[a]).rotateLeft(16)
        s[c] += s[d]; s[b] = (s[b] xor s[c]).rotateLeft(12)
        s[a] += s[b]; s[d] = (s[d] xor s[a]).rotateLeft(8)
        s[c] += s[d]; s[b] = (s[b] xor s[c]).rotateLeft(7)
    }
}

/** حدث محادثة واحد كما يبثّه الخادم داخل إطار المراقبة. */
data class MonitorEvent(
    val id: String,
    val ts: Long,
    val kind: String,
    val who: String,
    val text: String,
    val avatar: String = "",
    val mediaType: String = "",
    val media: String = "",
    val duration: Int = 0,
    val username: String = "",
    val chatId: Long? = null,
    val messageId: Long? = null,
    val chatTitle: String = "",
    val chatType: String = "",
)

/** محادثة بسجل التطبيق: خاص/مجموعة/قناة أدمن. */
data class MonitorChat(
    val chatId: Long,
    val chatType: String,
    val title: String,
    val username: String = "",
    val canPost: Boolean = true,
    val lastTs: Long = 0L,
    val lastText: String = "",
    val avatar: String = "",
)

object MonitorProtocol {

    /** نتيجة فك رسالة واردة من قناة الأحداث. */
    sealed interface Incoming {
        data class Single(val event: MonitorEvent) : Incoming
        data class Snapshot(
            val events: List<MonitorEvent>,
            val chats: List<MonitorChat> = emptyList(),
            // معلومات اكتمال أرشيف محادثة: التطبيق يعيد الطلب
            // حتى تصل كل الدفعات، لا يكتفي بآخر رسائل اللقطة.
            val archiveChatId: Long? = null,
            val archiveTotal: Int = -1,
            val archiveChunk: Int = -1,
            val archiveChunks: Int = -1,
        ) : Incoming
        data object Invalid : Incoming
    }

    fun parseIncoming(json: String): Incoming {
        val obj = try {
            JSONObject(json)
        } catch (e: Exception) {
            return Incoming.Invalid
        }
        // أرشيف محادثة يُطلب عند فتحها: نفس شكل اللقطة،
        // أحداثها تُدمج بالمخزن فتظهر المحادثة كاملة لا فارغة.
        if (obj.optString("kind") in setOf("snapshot", "archive")) {
            val arr: JSONArray = obj.optJSONArray("events") ?: return Incoming.Invalid
            val events = ArrayList<MonitorEvent>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                parseEvent(item)?.let { events.add(it) }
            }
            val chats = ArrayList<MonitorChat>()
            val carr = obj.optJSONArray("chats")
            if (carr != null) for (i in 0 until carr.length()) {
                val c = carr.optJSONObject(i) ?: continue
                if (!c.has("chat_id")) continue
                chats.add(MonitorChat(
                    chatId = c.optLong("chat_id"),
                    chatType = c.optString("chat_type"),
                    title = c.optString("title"),
                    username = c.optString("username"),
                    canPost = c.optBoolean("can_post", true),
                    lastTs = c.optLong("last_ts", 0L),
                    lastText = c.optString("last_text"),
                    avatar = c.optString("avatar"),
                ))
            }
            val isArchive = obj.optString("kind") == "archive"
            return Incoming.Snapshot(
                events, chats,
                archiveChatId = if (isArchive && obj.has("chat_id"))
                    obj.optLong("chat_id") else null,
                archiveTotal = if (isArchive) obj.optInt("total", -1) else -1,
                archiveChunk = if (isArchive) obj.optInt("chunk", -1) else -1,
                archiveChunks = if (isArchive) obj.optInt("chunks", -1) else -1,
            )
        }
        val event = parseEvent(obj) ?: return Incoming.Invalid
        return Incoming.Single(event)
    }

    fun parseEvent(obj: JSONObject): MonitorEvent? {
        val id = obj.optString("id")
        val text = obj.optString("text")
        if (id.isEmpty() && text.isEmpty()) return null
        return MonitorEvent(
            id = id,
            ts = obj.optLong("ts", 0L),
            kind = obj.optString("kind"),
            who = obj.optString("who"),
            text = text,
            avatar = obj.optString("avatar"),
            mediaType = obj.optString("media_type"),
            media = obj.optString("media"),
            duration = obj.optInt("duration", 0),
            username = obj.optString("username"),
            chatId = if (obj.has("chat_id") && !obj.isNull("chat_id"))
                obj.optLong("chat_id") else null,
            messageId = if (obj.has("message_id") && !obj.isNull("message_id"))
                obj.optLong("message_id") else null,
            chatTitle = obj.optString("chat_title"),
            chatType = obj.optString("chat_type"),
        )
    }

    /** حدث إلى JSON لحفظ المحادثات كاملة على الهاتف نفسه. */
    fun eventToJson(e: MonitorEvent): JSONObject {
        val o = JSONObject()
            .put("id", e.id).put("ts", e.ts).put("kind", e.kind)
            .put("who", e.who).put("text", e.text)
            .put("username", e.username)
            .put("chat_title", e.chatTitle)
            .put("chat_type", e.chatType)
            .put("media_type", e.mediaType)
            .put("duration", e.duration)
        // الصورة الشخصية صغيرة وتُحفظ؛ الوسائط الثقيلة لا تُحفظ
        // على القرص حتى لا تمتلئ ذاكرة الهاتف.
        if (e.avatar.isNotEmpty() && e.avatar.length < 60_000)
            o.put("avatar", e.avatar)
        e.chatId?.let { o.put("chat_id", it) }
        e.messageId?.let { o.put("message_id", it) }
        return o
    }

    /** طلب أرشيف محادثة واحدة من الخادم عند فتحها بالتطبيق. */
    fun buildArchiveRequest(chatId: Long): String =
        JSONObject().put("kind", "archive_request")
            .put("chat_id", chatId).toString()

    /** أمر صادر من الهاتف: وضع "order" لأوامر الوكيل، "direct" لرد مباشر. */
    fun buildCommand(
        id: String, ts: Long, text: String, mode: String,
        target: MonitorEvent? = null,
        targetChat: MonitorChat? = null,
    ): String {
        require(mode in setOf("order", "direct", "chat_send")) {
            "mode must be order|direct|chat_send" }
        val obj = JSONObject()
            .put("id", id)
            .put("ts", ts)
            .put("text", text)
            .put("mode", mode)
        if (targetChat != null) {
            obj.put("target_chat_id", targetChat.chatId)
            obj.put("target_chat_type", targetChat.chatType)
            obj.put("target_chat_title", targetChat.title)
            obj.put("target_name", targetChat.title)
            obj.put("target_username", targetChat.username)
        } else if (target?.chatId != null) {
            obj.put("target_chat_id", target.chatId)
            target.messageId?.let { obj.put("target_message_id", it) }
            obj.put("target_name", target.who)
            obj.put("target_username", target.username)
            obj.put("target_chat_type", target.chatType)
            obj.put("target_chat_title", target.chatTitle)
        }
        return obj.toString()
    }
}
