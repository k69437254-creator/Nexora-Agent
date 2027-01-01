package com.aram.nexora

import android.content.Context
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * بوابة ركلة إعادة الاتصال: الركلة العشوائية كانت تقتل محاولات
 * الاتصال البطيئة على 3G قبل اكتمالها (تغيّر قدرات الشبكة ومراقب
 * كل 15 ثانية) فيبقى التطبيق «غير متصل» للأبد رغم سلامة الوسطاء.
 * الركلة الآن فقط عند موت صامت مثبت أو انقطاع طويل بلا تقدم،
 * وبفاصل أدنى بين ركلتين.
 */
object KickGate {
    fun shouldKick(
        connected: Boolean, lastPacketAt: Long, lastProgressAt: Long,
        lastKickAt: Long, nowMs: Long,
    ): Boolean {
        if (nowMs - lastKickAt < 20_000L) return false
        if (connected) return lastPacketAt > 0L && nowMs - lastPacketAt > 45_000L
        // غير متصل: لا تقتل محاولة جارية؛ اركل فقط إن لا تقدم منذ 35 ثانية.
        return nowMs - lastProgressAt > 35_000L
    }
}

/** بحث/فلترة رسائل المراقبة: شخص بالاسم أو اليوزر = رسائله فقط. */
object MonitorSearch {
    fun norm(t: String): String = t.lowercase().trim().removePrefix("@")
        .replace('إ','ا').replace('أ','ا').replace('آ','ا')
        .replace('ة','ه').replace('ى','ي').replace('ؤ','و').replace('ئ','ي')
    fun isPerson(event: MonitorEvent): Boolean =
        event.kind == "incoming"
    fun personMatches(event: MonitorEvent, query: String): Boolean {
        val q = norm(query)
        return q.isNotEmpty() && isPerson(event) &&
            (norm(event.who).contains(q) || norm(event.username).contains(q))
    }
    /** بحث موحّد (آرام 2027-01-01): اسم/يوزر الشخص ورسائله
     *  ونص أي رسالة معاً، لا واحد يخفي الثاني. */
    fun visible(events: List<MonitorEvent>, query: String): List<MonitorEvent> {
        val q = norm(query)
        if (q.isEmpty()) return events
        return events.filter {
            personMatches(it, q) || norm(it.who).contains(q) ||
                norm(it.username).contains(q) || norm(it.text).contains(q)
        }
    }
    /** محادثات تطابق البحث بعنوانها أو يوزرها أو أي رسالة فيها. */
    fun chatIdsMatching(events: List<MonitorEvent>,
                        query: String): Set<Long> {
        val q = norm(query)
        if (q.isEmpty()) return emptySet()
        val out = HashSet<Long>()
        for (e in events) {
            val cid = e.chatId ?: continue
            if (norm(e.who).contains(q) || norm(e.username).contains(q) ||
                norm(e.text).contains(q) || norm(e.chatTitle).contains(q))
                out.add(cid)
        }
        return out
    }
    fun personOnly(events: List<MonitorEvent>, person: MonitorEvent): List<MonitorEvent> =
        events.filter {
            isPerson(it) && ((person.username.isNotEmpty() &&
                norm(it.username) == norm(person.username)) ||
                (person.username.isEmpty() && norm(it.who) == norm(person.who)))
        }
    fun matches(events: List<MonitorEvent>, query: String): List<Int> {
        val q = norm(query)
        if (q.isEmpty()) return emptyList()
        return events.indices.filter {
            norm(events[it].who).contains(q) ||
                norm(events[it].username).contains(q) ||
                norm(events[it].text).contains(q)
        }
    }
}

/** تقسيم الشات: خاص/مجموعات/قنوات، من سجل الخادم والأحداث. */
object ChatTabs {
    fun typeOf(event: MonitorEvent): String = when {
        event.chatType in setOf("private", "group", "channel") ->
            event.chatType
        event.kind == "channel_post" -> "channel"
        (event.chatId ?: 0L) > 0L -> "private"
        event.chatTitle.isNotEmpty() -> "group"
        else -> "group"
    }
    fun chatsFor(tab: String, chats: List<MonitorChat>,
                 events: List<MonitorEvent>): List<MonitorChat> {
        val byId = LinkedHashMap<Long, MonitorChat>()
        chats.filter { it.chatType == tab }.forEach { byId[it.chatId] = it }
        // أحداث بلا سجل (قديمة/جديدة) تظهر محادثتها أيضاً.
        events.forEach { e ->
            val cid = e.chatId ?: return@forEach
            if (typeOf(e) != tab) return@forEach
            val old = byId[cid]
            val title = when {
                tab == "private" && e.kind == "incoming" -> e.who
                e.chatTitle.isNotEmpty() -> e.chatTitle
                old != null -> old.title
                tab == "private" -> e.who
                else -> "محادثة"
            }
            byId[cid] = MonitorChat(
                chatId = cid, chatType = tab,
                title = old?.title?.ifEmpty { title } ?: title,
                username = old?.username?.ifEmpty { e.username }
                    ?: e.username,
                canPost = old?.canPost ?: true,
                lastTs = maxOf(old?.lastTs ?: 0L, e.ts),
                lastText = if (e.ts >= (old?.lastTs ?: 0L)) e.text
                    else old?.lastText ?: "",
                avatar = old?.avatar?.ifEmpty { e.avatar } ?: e.avatar,
            )
        }
        return byId.values.sortedByDescending { it.lastTs }
    }
    fun eventsFor(chat: MonitorChat,
                  events: List<MonitorEvent>): List<MonitorEvent> =
        events.filter { it.chatId == chat.chatId }
}

/** اتجاه فقاعة الرسالة بحسب محتواها: نص إنجليزي داخل واجهة
 *  عربية كان يظهر معكوساً (محاذاة يمين ونقطة ببداية السطر). */
object BubbleLayout {
    fun textIsLtr(text: String): Boolean {
        var latin = 0; var arabic = 0
        for (c in text) {
            when {
                c in 'a'..'z' || c in 'A'..'Z' -> latin++
                c in '\u0600'..'\u06FF' -> arabic++
            }
        }
        return latin > arabic
    }
}

/** وقت عربي بنظام 12 ساعة بأرقام عربية وصباحاً/مساءً. */
object MonitorTime {
    // منسّق واحد معاد استعماله: بناؤه لكل فقاعة بكل إعادة رسم
    // كان يعلّق التمرير. SimpleDateFormat غير آمن للخيوط،
    // فالمزامنة على الكائن نفسه.
    private val fmt = java.text.SimpleDateFormat(
        "h:mm a", java.util.Locale.forLanguageTag("ar-IQ-u-nu-arab"))
    fun format(ts: Long, timeZone: java.util.TimeZone =
        java.util.TimeZone.getDefault()): String? {
        if (ts <= 0L) return null
        val millis = if (ts < 1_000_000_000_000L) ts * 1000L else ts
        return synchronized(fmt) {
            fmt.timeZone = timeZone
            fmt.format(java.util.Date(millis))
        }
    }
}

/** بوابة إشعار: وارد حقيقي جديد فقط، لا رد إيرين ولا snapshot قديم. */
object NotificationGate {
    fun shouldNotify(event: MonitorEvent, seenIds: Set<String>): Boolean =
        event.kind == "incoming" && event.id.isNotEmpty() && event.id !in seenIds
}

/** مخزن أحداث بدedupe ودمج snapshot دون فقدان أحداث حية أحدث. */
class EventStore {
    companion object { const val MAX_EVENTS = 6000 }
    private val byId = LinkedHashMap<String, MonitorEvent>()
    private var cachedAll: List<MonitorEvent>? = null
    @Synchronized fun add(event: MonitorEvent): Boolean {
        if (event.id.isNotEmpty() && byId.containsKey(event.id)) {
            val old = byId[event.id]!!
            val merged = event.copy(
                avatar = event.avatar.ifEmpty { old.avatar },
                media = event.media.ifEmpty { old.media },
                mediaType = event.mediaType.ifEmpty { old.mediaType },
                username = event.username.ifEmpty { old.username },
                chatId = event.chatId ?: old.chatId,
                messageId = event.messageId ?: old.messageId,
                chatTitle = event.chatTitle.ifEmpty { old.chatTitle },
                chatType = event.chatType.ifEmpty { old.chatType },
            )
            if (merged != old) {
                byId[event.id] = merged; cachedAll = null; return true
            }
            return false
        }
        byId[event.id.ifEmpty { "noid-${event.ts}-${byId.size}" }] = event
        // سقف نصي واسع: المحادثات كلها تظهر لا آخر رسالة فقط.
        // الوسائط الثقيلة مقصوصة أصلاً بآخر 12 حدثاً عند العرض،
        // فالنص وحده خفيف. الطرد بالأقدم زمنياً لا بترتيب الوصول،
        // حتى لا يطرد أرشيف محادثة فُتحت تواً رسائل غيرها الحديثة
        // ولا العكس.
        while (byId.size > MAX_EVENTS) {
            val oldest = byId.values.minByOrNull { it.ts } ?: break
            byId.remove(oldest.id.ifEmpty {
                byId.entries.firstOrNull { it.value === oldest }?.key })
        }
        cachedAll = null
        return true
    }
    @Synchronized fun addSnapshot(events: List<MonitorEvent>): List<MonitorEvent> =
        events.filter { add(it) }
    @Synchronized fun all(): List<MonitorEvent> {
        cachedAll?.let { return it }
        // صورة المرسل الواحد تظهر على كل رسائله، لا آخرها فقط:
        // أحدث صورة معروفة لكل اسم تُطبَّق على أحداثه بلا صورة.
        val avatars = HashMap<String, String>()
        byId.values.forEach {
            if (it.avatar.isNotEmpty()) {
                avatars["${it.chatId}|${it.who}"] = it.avatar
                if (it.username.isNotEmpty())
                    avatars["@${it.username}"] = it.avatar
            }
        }
        val sorted = byId.values.sortedBy { it.ts }
        // الوسائط الثقيلة لآخر 24 حدثاً فقط بالذاكرة، والباقي
        // نصه ووقته وصورته بلا base64 يخنق العملية.
        val mediaIds = sorted.filter { it.media.isNotEmpty() }
            .takeLast(12).map { it.id }.toHashSet()
        val result = sorted.map {
            var e = it
            if (e.avatar.isEmpty()) {
                val found = avatars["${e.chatId}|${e.who}"]
                    ?: if (e.username.isNotEmpty())
                        avatars["@${e.username}"] else null
                if (found != null) e = e.copy(avatar = found)
            }
            if (e.media.isNotEmpty() && e.id !in mediaIds)
                e = e.copy(media = "")
            e
        }
        cachedAll = result
        return result
    }
    @Synchronized fun ids(): Set<String> = byId.keys.toSet()
    @Synchronized fun countFor(chatId: Long): Int =
        byId.values.count { it.chatId == chatId }
}

/**
 * تتبع اكتمال أرشيف محادثة: دفعات الخادم تحمل total/chunk/chunks،
 * فلا يُعدّ الأرشيف كاملاً حتى تصل كل دفعة. طلب واحد أعمى كان
 * يضيع على شبكة متذبذبة فتبقى المحادثة آخر 3 رسائل من اللقطة.
 */
object ArchiveTracker {
    data class State(
        val total: Int = -1,
        val chunks: Int = -1,
        val received: Set<Int> = emptySet(),
    ) {
        val complete: Boolean
            get() = total >= 0 && chunks > 0 &&
                received.size >= chunks
    }
    fun onChunk(old: State?, total: Int, chunk: Int,
                chunks: Int): State {
        if (total < 0 || chunks <= 0 || chunk < 0)
            return old ?: State()
        // جولة جديدة (total تغيّر) تبدأ عدّاً جديداً.
        val base = if (old != null && old.total == total &&
            old.chunks == chunks) old.received else emptySet()
        return State(total, chunks, base + chunk)
    }
}

/**
 * اتصال مراقبة واحد بعملية التطبيق، بوسيطين معاً (EMQX العالمي
 * والصيني) ودedupe، إعادة اتصال فورية بتراجع قصير، keepalive
 * 30 ثانية، وطلب snapshot فوري عند كل اتصال. خدمة الإشعارات
 * تبقي العملية حية بالخلفية، والواجهة تراقب الحالة نفسها.
 */
object MonitorConnection {
    interface Listener {
        fun onEvents(events: List<MonitorEvent>, fresh: List<MonitorEvent>, fromSnapshot: Boolean)
        fun onState(connected: Boolean, status: String)
        fun onChats(chats: List<MonitorChat>) {}
        fun onArchive(chatId: Long, total: Int, receivedChunks: Int,
                      chunks: Int, complete: Boolean) {}
    }

    private val brokers = listOf("broker.emqx.io", "broker-cn.emqx.io")
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val store = EventStore()
    @Volatile private var chatList: List<MonitorChat> = emptyList()
    fun chats(): List<MonitorChat> = chatList
    private val clients = HashMap<String, MqttClient>()
    private val connectedHosts = HashSet<String>()
    @Volatile private var code: String? = null
    @Volatile var connected: Boolean = false
        private set
    @Volatile var status: String = "جاري الاتصال بقناة المراقبة…"
        private set
    /** آخر حزمة وصلت فعلاً من أي وسيط — مراقب الخدمة يكشف الميت. */
    @Volatile var lastPacketAt: Long = 0L
        private set
    private val hostLastPacket = HashMap<String, Long>()
    @Volatile private var lastEmittedState: Pair<Boolean, String>? = null
    @Volatile private var kickGeneration = 0
    @Volatile private var lastProgressAt: Long = System.currentTimeMillis()
    @Volatile private var lastKickAt: Long = 0L
    private val archiveStates = HashMap<Long, ArchiveTracker.State>()
    private val archiveRetryLoops = HashSet<Long>()
    @Volatile private var appContext: Context? = null
    @Volatile private var cacheLoaded = false
    @Volatile private var lastCacheSaveAt = 0L

    fun archiveState(chatId: Long): ArchiveTracker.State? =
        synchronized(this) { archiveStates[chatId] }
    fun archiveComplete(chatId: Long): Boolean =
        archiveState(chatId)?.complete == true

    fun addListener(listener: Listener) {
        listeners.add(listener)
        listener.onEvents(store.all(), emptyList(), true)
        listener.onChats(chatList)
        listener.onState(connected, status)
    }
    fun removeListener(listener: Listener) { listeners.remove(listener) }
    fun events(): List<MonitorEvent> = store.all()

    @Synchronized
    fun start(context: Context, pairingCode: String) {
        appContext = context.applicationContext
        loadCacheOnce()
        if (code == pairingCode && clients.isNotEmpty()) return
        stopLocked()
        code = pairingCode
        val deviceId = deviceId(context)
        brokers.forEach { host -> thread(name = "eren-mon-$host", isDaemon = true) {
            runBroker(host, pairingCode, deviceId)
        } }
    }

    @Synchronized
    fun stop() { stopLocked(); code = null }

    /**
     * ركلة إعادة اتصال فورية: تغيّر الشبكة أو موت صامت يكشفه
     * مراقب الخدمة. تغلق المقابس الحالية فتخرج خيوط الوسطاء من
     * الانتظار وتعيد الاتصال بتراجع يبدأ من الصفر، دون فتح التطبيق.
     */
    fun kick() {
        val now = System.currentTimeMillis()
        if (!KickGate.shouldKick(connected, lastPacketAt, lastProgressAt, lastKickAt, now)) return
        lastKickAt = now
        lastProgressAt = now
        kickGeneration++
        // اركل الميت/المنقطع وحده: قتل الوسيط السليم معه كان
        // يحوّل انقطاعاً جزئياً إلى «غير متصل» كامل كل مرة.
        val targets = synchronized(this) {
            clients.entries.filter { (host, _) ->
                host !in connectedHosts ||
                    now - (hostLastPacket[host] ?: 0L) > 45_000L
            }.map { it.value }
        }
        targets.forEach { runCatching { it.disconnect() } }
    }

    /** هل الاتصال ميت صامتاً؟ متصل ظاهرياً بلا حزمة منذ مدة. */
    fun isStale(nowMs: Long = System.currentTimeMillis()): Boolean =
        connected && lastPacketAt > 0L && nowMs - lastPacketAt > 40_000L

    private fun stopLocked() {
        clients.values.forEach { runCatching { it.disconnect() } }
        clients.clear(); connectedHosts.clear(); connected = false
    }

    private fun deviceId(context: Context): String {
        val prefs = context.getSharedPreferences("eren_monitor", Context.MODE_PRIVATE)
        prefs.getString("device_id", null)?.let { return it }
        val bytes = ByteArray(4).also { SecureRandom().nextBytes(it) }
        val id = bytes.joinToString("") { "%02x".format(it) }
        prefs.edit().putString("device_id", id).apply()
        return id
    }

    private fun runBroker(host: String, pairingCode: String, deviceId: String) {
        val key = MonitorCrypto.deriveKey(pairingCode)
        val eventsTopic = MonitorCrypto.eventsTopic(pairingCode)
        var backoffMs = 500L
        while (code == pairingCode) {
            val generationAtStart = kickGeneration
            lastProgressAt = System.currentTimeMillis()
            val client = MqttClient(
                host = host, clientId = "eren-mon-$deviceId-${host.hashCode().toString(16)}-${System.currentTimeMillis() % 100000}",
                keepAliveSec = 20,
            )
            synchronized(this) { clients[host] = client }
            val done = java.util.concurrent.CountDownLatch(1)
            client.listener = object : MqttClient.Listener {
                override fun onPacket() {
                    val now = System.currentTimeMillis()
                    lastPacketAt = now
                    synchronized(this@MonitorConnection) {
                        hostLastPacket[host] = now
                    }
                }
                override fun onMessage(topic: String, payload: ByteArray) {
                    lastPacketAt = System.currentTimeMillis()
                    if (topic != eventsTopic) return
                    val json = MonitorCrypto.open(key, String(payload, Charsets.UTF_8)) ?: return
                    when (val incoming = MonitorProtocol.parseIncoming(json)) {
                        is MonitorProtocol.Incoming.Snapshot -> {
                            if (incoming.chats.isNotEmpty() &&
                                incoming.chats != chatList) {
                                chatList = incoming.chats
                                listeners.forEach {
                                    runCatching { it.onChats(chatList) } }
                            }
                            val fresh = store.addSnapshot(incoming.events)
                            if (incoming.archiveChatId != null) {
                                val cid = incoming.archiveChatId
                                val state = synchronized(this@MonitorConnection) {
                                    val next = ArchiveTracker.onChunk(
                                        archiveStates[cid],
                                        incoming.archiveTotal,
                                        incoming.archiveChunk,
                                        incoming.archiveChunks)
                                    archiveStates[cid] = next
                                    next
                                }
                                listeners.forEach { runCatching {
                                    it.onArchive(cid, state.total,
                                        state.received.size,
                                        state.chunks, state.complete) } }
                                scheduleCacheSave()
                            }
                            if (fresh.isNotEmpty()) emit(fresh, true)
                        }
                        is MonitorProtocol.Incoming.Single -> {
                            if (store.add(incoming.event)) {
                                scheduleCacheSave()
                                emit(listOf(incoming.event), false)
                            }
                        }
                        MonitorProtocol.Incoming.Invalid -> Unit
                    }
                }
                override fun onDisconnected(reason: String) {
                    done.countDown()
                }
            }
            try {
                client.connectAndSubscribe(eventsTopic, timeoutMs = 20_000)
                backoffMs = 500L
                lastProgressAt = System.currentTimeMillis()
                lastPacketAt = System.currentTimeMillis()
                val firstBroker = synchronized(this) {
                    val wasEmpty = connectedHosts.isEmpty()
                    connectedHosts.add(host); connected = true
                    hostLastPacket[host] = lastPacketAt
                    status = "متصل — البث حي"
                    wasEmpty
                }
                emitState()
                // snapshot فوري من أول وسيط يتصل وحده: طلبان من
                // الوسيطين كانا لقطتين ثقيلتين على شبكة 3G.
                if (firstBroker) {
                    val wire = MonitorCrypto.seal(key, """{"kind":"snapshot_request"}""")
                    client.publish(MonitorCrypto.cmdTopic(pairingCode),
                        wire.toByteArray(Charsets.UTF_8)) { }
                    // أرشيفات طُلبت ولم تكتمل تُطلب من جديد عند
                    // رجوع الاتصال، لا تبقى المحادثة ناقصة.
                    val pending = synchronized(this@MonitorConnection) {
                        archiveStates.entries
                            .filter { !it.value.complete }
                            .map { it.key }
                    }
                    pending.forEach { requestArchive(it) }
                }
                done.await()
            } catch (e: Exception) {
                if (code != pairingCode) break
            } finally {
                synchronized(this) {
                    connectedHosts.remove(host)
                    connected = connectedHosts.isNotEmpty()
                    if (!connected) status = "انقطع الاتصال — إعادة فورية…"
                    if (clients[host] === client) clients.remove(host)
                }
                runCatching { client.disconnect() }
                emitState()
            }
            if (code != pairingCode) break
            // ركلة أثناء المحاولة = إعادة فورية بلا انتظار تراجع.
            if (kickGeneration != generationAtStart) { backoffMs = 500L; continue }
            Thread.sleep(backoffMs +
                java.util.concurrent.ThreadLocalRandom.current()
                    .nextLong(0, 400))
            backoffMs = minOf(backoffMs * 2, 6_000L)
        }
    }

    private fun emit(fresh: List<MonitorEvent>, fromSnapshot: Boolean) {
        val all = store.all()
        listeners.forEach { runCatching { it.onEvents(all, fresh, fromSnapshot) } }
    }
    private fun emitState() {
        val state = connected to status
        if (state == lastEmittedState) return
        lastEmittedState = state
        listeners.forEach { runCatching { it.onState(connected, status) } }
    }
    /** وسيط متصل واحد يكفي للنشر؛ الثاني احتياط استقبال فقط. */
    private fun publishTarget(): MqttClient? = synchronized(this) {
        clients.entries.firstOrNull { it.key in connectedHosts }?.value
    }

    /**
     * طلب أرشيف محادثة كاملاً مع إعادة حتى الاكتمال المثبت
     * بدفعات الخادم. يُنشر على كل وسيط متصل (الخادم يرد على
     * الاثنين والأحداث تُدمج بلا تكرار)، ويُعاد كل 4 ثوانٍ
     * حتى تصل كل الدفعات أو تنتهي المحاولات، فلا تضيع
     * المحادثة الكاملة بطلب واحد على شبكة متذبذبة.
     */
    fun requestArchive(chatId: Long) {
        val pairingCode = code ?: return
        if (archiveComplete(chatId)) return
        synchronized(this) {
            if (chatId !in archiveStates)
                archiveStates[chatId] = ArchiveTracker.State()
            if (!archiveRetryLoops.add(chatId)) {
                publishArchiveRequest(pairingCode, chatId)
                return
            }
        }
        thread(name = "eren-archive-$chatId", isDaemon = true) {
            try {
                var attempts = 0
                while (code == pairingCode &&
                    !archiveComplete(chatId) && attempts < 20) {
                    publishArchiveRequest(pairingCode, chatId)
                    attempts++
                    Thread.sleep(4_000L)
                }
            } finally {
                synchronized(this@MonitorConnection) {
                    archiveRetryLoops.remove(chatId)
                }
            }
        }
    }

    private fun publishArchiveRequest(pairingCode: String, chatId: Long) {
        val targets = synchronized(this) {
            clients.entries.filter { it.key in connectedHosts }
                .map { it.value }
        }
        if (targets.isEmpty()) return
        val wire = MonitorCrypto.seal(
            MonitorCrypto.deriveKey(pairingCode),
            MonitorProtocol.buildArchiveRequest(chatId))
            .toByteArray(Charsets.UTF_8)
        targets.forEach {
            it.publish(MonitorCrypto.cmdTopic(pairingCode), wire) { }
        }
    }

    // -- حفظ المحادثات كاملة على الهاتف --
    // أرشيف جُلب مرة يبقى ظاهراً كاملاً بعد إغلاق التطبيق
    // وفتحه وحتى بلا اتصال، لا يرجع لآخر 3 رسائل من اللقطة.
    private fun loadCacheOnce() {
        if (cacheLoaded) return
        cacheLoaded = true
        val ctx = appContext ?: return
        thread(name = "eren-cache-load", isDaemon = true) {
            runCatching {
                val file = java.io.File(ctx.filesDir,
                    "eren_events_cache.json")
                if (!file.exists()) return@runCatching
                val arr = org.json.JSONArray(file.readText())
                val events = ArrayList<MonitorEvent>(arr.length())
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    MonitorProtocol.parseEvent(item)?.let { events.add(it) }
                }
                if (events.isNotEmpty()) {
                    val fresh = store.addSnapshot(events)
                    if (fresh.isNotEmpty()) emit(fresh, true)
                }
            }
        }
    }

    private fun scheduleCacheSave() {
        val now = System.currentTimeMillis()
        if (now - lastCacheSaveAt < 5_000L) return
        lastCacheSaveAt = now
        val ctx = appContext ?: return
        thread(name = "eren-cache-save", isDaemon = true) {
            runCatching {
                val arr = org.json.JSONArray()
                // صورة واحدة لكل مرسل بالحفظ، لا مكررة بكل رسالة.
                val seenAvatar = HashSet<String>()
                store.all().forEach { e ->
                    val item = if (e.avatar.isNotEmpty() &&
                        !seenAvatar.add(e.who)) e.copy(avatar = "")
                        else e
                    arr.put(MonitorCrypto.eventToJson(item))
                }
                val tmp = java.io.File(ctx.filesDir,
                    "eren_events_cache.json.tmp")
                tmp.writeText(arr.toString())
                tmp.renameTo(java.io.File(ctx.filesDir,
                    "eren_events_cache.json"))
            }
        }
    }

    /** إرسال أمر عبر أي وسيط متصل؛ نجاح فقط بعد PUBACK. */
    fun publishCommand(text: String, mode: String,
                       target: MonitorEvent? = null,
                       targetChat: MonitorChat? = null,
                       onResult: (Boolean) -> Unit) {
        val pairingCode = code ?: return onResult(false)
        val client = publishTarget() ?: return onResult(false)
        val id = "cmd-" + System.currentTimeMillis() + "-" +
            SecureRandom().nextInt(1_000_000)
        val json = MonitorProtocol.buildCommand(
            id, System.currentTimeMillis(), text, mode, target, targetChat)
        val wire = MonitorCrypto.seal(MonitorCrypto.deriveKey(pairingCode), json)
            .toByteArray(Charsets.UTF_8)
        val topic = MonitorCrypto.cmdTopic(pairingCode)
        val answered = java.util.concurrent.atomic.AtomicBoolean(false)
        client.publish(topic, wire) { ok ->
            if (ok && answered.compareAndSet(false, true)) onResult(true)
            else if (!ok && answered.compareAndSet(false, true))
                onResult(false)
        }
        thread(isDaemon = true) {
            Thread.sleep(10_000)
            if (answered.compareAndSet(false, true)) onResult(false)
        }
    }
}
