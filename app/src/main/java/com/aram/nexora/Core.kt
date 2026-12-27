package com.aram.nexora

/**
 * EREN AGENT core: connectors, locked task contracts, intent routing and
 * the evidence guard. This file is pure Kotlin (no Android imports) so every
 * safety rule is unit-testable on the JVM.
 *
 * Standing rule from آرام (2026-12-26): no claim of action without a real
 * tool / accessibility-node result that matches the locked contract.
 * Mention, negation and questions never execute and never clear a stop latch.
 */

enum class ConnectorId(
    val displayName: String,
    val arabicName: String,
    val packageName: String,
    val blockedInIraq: Boolean,
    val aliases: List<String>,
) {
    TELEGRAM("Telegram", "تيليغرام", "org.telegram.messenger", true,
        listOf("telegram", "تيليغرام", "تلجرام", "تليجرام", "تيليجرام", "تلغرام")),
    WHATSAPP("WhatsApp", "واتساب", "com.whatsapp", false,
        listOf("whatsapp", "واتساب", "واتس اب", "وتساب", "الواتس")),
    INSTAGRAM("Instagram", "إنستغرام", "com.instagram.android", false,
        listOf("instagram", "insta", "إنستغرام", "انستغرام", "انستا", "إنستا", "الانستا")),
    YOUTUBE("YouTube", "يوتيوب", "com.google.android.youtube", false,
        listOf("youtube", "يوتيوب", "اليوتيوب", "يوتوب"));

    companion object {
        fun fromText(text: String): ConnectorId? {
            val t = text.lowercase()
            return entries.firstOrNull { c -> c.aliases.any { a -> t.contains(a.lowercase()) } }
        }
        fun allFromText(text: String): List<ConnectorId> {
            val t = text.lowercase()
            return entries.filter { c -> c.aliases.any { a -> t.contains(a.lowercase()) } }
        }
    }
}

enum class ConnectorPhase { DISCONNECTED, CONNECTING, CONNECTED, FAILED }

data class ConnectorState(
    val id: ConnectorId,
    val phase: ConnectorPhase = ConnectorPhase.DISCONNECTED,
    val detail: String = "",
    val verifiedAtMs: Long = 0L,
) {
    /** The header label, e.g. "Connecting Telegram" / "Connected Telegram". */
    val label: String get() = when (phase) {
        ConnectorPhase.CONNECTING -> "Connecting ${id.displayName}"
        ConnectorPhase.CONNECTED -> "Connected ${id.displayName}"
        ConnectorPhase.FAILED -> "Failed ${id.displayName}"
        ConnectorPhase.DISCONNECTED -> id.displayName
    }
}

/**
 * Single source of truth for connector phase (آرام live 2026-12-27:
 * control said Connected while accounts stuck Connecting). Every
 * screen reads the same ConnectorState, and that state is written
 * only through this mapping from the client's real login stage.
 * A stale CONNECTING event must never downgrade a client that is
 * already READY, and re-connecting an already connected/connecting
 * connector is a no-op, never a downgrade to Connecting.
 */
object ConnectorStateSync {
    /** Phase to show for a login event, or null to keep current. */
    fun phaseFor(stage: LoginStage, current: ConnectorPhase, clientStage: LoginStage): ConnectorPhase? {
        // Stale event from an earlier attempt: the client itself is
        // already READY, so nothing may pull the phase back down.
        if (clientStage == LoginStage.READY && stage != LoginStage.READY &&
            current == ConnectorPhase.CONNECTED) return null
        return when (stage) {
            LoginStage.READY -> ConnectorPhase.CONNECTED
            LoginStage.CONNECTING, LoginStage.WAIT_PHONE, LoginStage.WAIT_CODE,
            LoginStage.WAIT_PASSWORD, LoginStage.WAIT_PAIRING -> ConnectorPhase.CONNECTING
            LoginStage.FAILED -> ConnectorPhase.FAILED
            LoginStage.NEEDS_SETUP, LoginStage.DEFERRED,
            LoginStage.NOT_STARTED -> ConnectorPhase.DISCONNECTED
        }
    }

    /** Connect is idempotent: already connected or already connecting
     *  means do nothing (and never cancel running work). */
    fun shouldStartConnect(phase: ConnectorPhase, stage: LoginStage, inFlight: Boolean): Boolean =
        !inFlight && phase != ConnectorPhase.CONNECTED && stage != LoginStage.READY &&
            phase != ConnectorPhase.CONNECTING

    /** Route recovery while READY keeps Connected; only detail moves. */
    fun detailOnlyWhileConnected(stage: LoginStage, current: ConnectorPhase): Boolean =
        stage == LoginStage.CONNECTING && current == ConnectorPhase.CONNECTED
}

/** Live-step de-duplication: the same step (numbers normalised, so
 *  Tor 0% / 10% / 45% are one step) never floods the chat. */
class StepGate(private val windowMs: Long = 90_000) {
    private val lastShown = HashMap<String, Long>()
    @Synchronized fun shouldShow(text: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val key = text.replace(Regex("\\d+"), "#").trim()
        val last = lastShown[key]
        if (last != null && nowMs - last < windowMs) return false
        lastShown[key] = nowMs
        return true
    }
}

/**
 * A locked task contract. Once created it never changes target: the agent
 * may not switch person, connector or mission on its own. Only آرام's new
 * explicit order or «توقف» ends it.
 */
/** Canonical action names locked into every task contract. */
object AgentAction {
    const val MESSAGE = "message"
    const val SEARCH = "search"
    const val PLAY = "play"
    const val PUBLISH = "publish"
    const val REPLY_COMMENTS = "reply_comments"
    const val MANAGE_CHANNEL = "manage_channel"
    const val OPEN = "open"
    const val OPEN_INBOX = "open_inbox"
    const val REPLY_PERSON = "reply_person"
    const val OTHER = "other"
    val all = setOf(MESSAGE, SEARCH, PLAY, PUBLISH, REPLY_COMMENTS, MANAGE_CHANNEL, OPEN, OPEN_INBOX, REPLY_PERSON, OTHER)
    fun normalize(raw: String?): String = when (raw?.trim()?.lowercase()) {
        "message", "send", "مراسلة" -> MESSAGE
        "search", "بحث" -> SEARCH
        "play", "تشغيل" -> PLAY
        "publish", "upload", "نشر", "رفع" -> PUBLISH
        "reply_comments", "reply-comments", "comments", "رد_تعليقات" -> REPLY_COMMENTS
        "manage_channel", "manage-channel", "channel", "إدارة_قناة" -> MANAGE_CHANNEL
        "open", "فتح" -> OPEN
        "open_inbox", "open-inbox", "inbox", "فتح_المحادثات" -> OPEN_INBOX
        "reply_person", "reply-person", "reply", "رد_شخص" -> REPLY_PERSON
        else -> OTHER
    }
}

data class TaskContract(
    val id: String,
    val originalOrder: String,
    val connector: ConnectorId,
    val person: String? = null,
    val message: String? = null,
    val action: String = AgentAction.MESSAGE,
    val continuous: Boolean = false,
    val query: String? = null,
    val topic: String? = null,
    val title: String? = null,
    val description: String? = null,
    val privacy: String? = null,
    val attachmentUri: String? = null,
    val attachmentName: String? = null,
    val explicitOpenApp: Boolean = false,
    val openInbox: Boolean = false,
    val replyToPerson: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis(),
)

data class Evidence(
    val contractId: String,
    val connector: ConnectorId,
    val person: String?,
    val message: String?,
    val sentCount: Int,
    val verifiedInApp: Boolean,
    val atMs: Long = System.currentTimeMillis(),
    val note: String = "",
)

sealed interface RouteDecision {
    data class Stop(val reason: String) : RouteDecision
    data class MentionOnly(val reason: String) : RouteDecision
    data class SelectConnectors(val connectors: List<ConnectorId>, val selectAll: Boolean) : RouteDecision
    data class Execute(val contract: TaskContract) : RouteDecision
    data class Chat(val text: String) : RouteDecision
    data class NeedsBrain(val text: String) : RouteDecision
}

object IntentRouter {
    private val stopWords = listOf(
        "توقف", "وقف", "أوقف", "اوقف", "إيقاف", "ايقاف", "stop", "خلاص وقف", "بس وقف",
    )
    private val negationWords = listOf(
        "لا تراسل", "لا ترسل", "لا تفتح", "لا تستخدم", "لا تستعمل", "مو تراسل",
        "لا اريد", "لا أريد", "ما اريد", "ما أريد", "لا تسوي", "لا تنفذ", "بدون ما",
        "لا تنشر", "لا ترفع", "لا ترد", "لا تبحث", "لا تشغل", "لا تشغّل", "مو تنشر",
        "don't", "do not", "never", "dont publish", "dont search", "dont play",
    )
    private val questionStarts = listOf(
        "شنو", "شو", "هل", "ليش", "لماذا", "شلون", "كيف", "متى", "وين", "منو",
        "راسلت", "ارسلت", "أرسلت", "فتحت", "استخدمت", "وصلت لوين", "وين وصلت",
        "نشرت", "بحثت", "شغلت", "شغّلت", "رديت", "جاوبت على التعليقات",
    )
    private val selectAllWords = listOf(
        "تحديد الكل", "حدد الكل", "كل الموصلات", "كل التطبيقات", "الكل", "all connectors", "select all",
    )
    private val continuousWords = listOf(
        "استمر", "استمرار", "دون انقطاع", "بدون انقطاع", "كمل وياه", "كمل معاه",
        "يبقى يرد", "ظل يرد", "ضل يرد", "كل ما يجاوب", "من يجاوب رد", "محادثة طويلة",
        "keep talking", "continuous",
    )
    private val messageVerbs = listOf(
        "راسل", "راسله", "راسلها", "ارسل", "أرسل", "دز", "دزله", "ابعت", "ابعث",
        "كلم", "كلّم", "حاجي", "احكي", "احكيله", "سولف", "سولف وي", "سولف مع", "message", "send", "text",
    )
    private val openVerbs = listOf(
        "افتح", "استخدم", "استعمل", "روح", "ادخل", "فعّل", "فعل", "اتصل",
        "وصل", "connect", "open", "use",
    )
    // General action classes. آرام's examples are acceptance criteria for a
    // general intent system, never the literal limits of the router: the
    // brain re-parses anything these classes cannot lock deterministically.
    private val searchVerbs = listOf(
        "ابحث", "ابحثلي", "ابحث لي", "دور", "دوّر", "دورلي", "فتش", "فتّش",
        "search", "find", "look for", "lookup",
    )
    private val playVerbs = listOf(
        "شغل", "شغّل", "شغلي", "شغّللي", "اسمعني", "سمعني", "play", "listen to",
    )
    private val publishVerbs = listOf(
        "انشر", "انشرلي", "ارفع", "ارفعلي", "نزل فيديو", "نزّل فيديو", "حمل فيديو",
        "publish", "upload", "post this video", "post the video",
    )
    private val replyCommentPhrases = listOf(
        "رد على التعليقات", "رد عالتعليقات", "جاوب على التعليقات", "جاوب عالتعليقات",
        "رد على تعليقات", "جاوب تعليقات", "reply to comments", "reply to the comments",
        "answer comments", "respond to comments",
    )
    private val manageChannelPhrases = listOf(
        "ادير قناتي", "أدير قناتي", "ادارة قناتي", "إدارة قناتي", "دير قناتي",
        "معلومات قناتي", "فيديوهات قناتي", "فيديوات قناتي", "قناتي شنو",
        "وصف القناة", "وصف قناتي", "قائمة تشغيل", "بلاي ليست", "playlist",
        "manage my channel", "my channel", "channel info", "channel videos",
        "update channel", "create playlist",
    )

    private val inboxNouns = listOf(
        "المحادثات", "محادثاتي", "صندوق المحادثات", "صندوق الرسائل", "الرسائل الخاصة",
        "الدايركت", "direct", "inbox", "chats", "conversations", "messages inbox",
        "المحادثة", "محادثته", "محادثتها",
    )
    private val replyVerbs = listOf(
        "رد على", "رد عليه", "رد عليها", "قم بالرد", "قم برد", "جاوب على", "جاوب",
        "رد", "reply to", "reply", "respond to", "answer",
    )
    fun mentionsInbox(text: String): Boolean {
        val t = text.lowercase()
        return inboxNouns.any { t.contains(it) }
    }
    fun isReplyOrder(text: String): Boolean {
        val t = text.lowercase()
        if (replyCommentPhrases.any { t.contains(it) }) return false
        return replyVerbs.any { t.contains(it) }
    }

    /** The general action class of an order, or null for pure selection/chat. */
    fun detectAction(text: String): String? {
        val t = text.lowercase()
        if (replyCommentPhrases.any { t.contains(it) }) return AgentAction.REPLY_COMMENTS
        // Messaging class outranks generic search/open: «افتح المحادثات ورد
        // على فلان» is inbox navigation + reply, never Explore search.
        if (isReplyOrder(t)) return AgentAction.REPLY_PERSON
        if (mentionsInbox(t) && openVerbs.any { t.contains(it) }) return AgentAction.OPEN_INBOX
        if (messageVerbs.any { t.contains(it) } && mentionsInbox(t)) return AgentAction.MESSAGE
        if (publishVerbs.any { t.contains(it) }) return AgentAction.PUBLISH
        if (manageChannelPhrases.any { t.contains(it) }) return AgentAction.MANAGE_CHANNEL
        val hasSearch = searchVerbs.any { t.contains(it) }
        val hasPlay = playVerbs.any { t.contains(it) }
        // «ابحث وشغّل» is one compound order: search then play the result.
        if (hasSearch && hasPlay) return AgentAction.PLAY
        // Searching for a song/video to hear/watch is search+play in one order.
        if (hasSearch && listOf("اغنية", "أغنية", "song", "فيديو", "video", "مقطع")
                .any { t.contains(it) }) return AgentAction.PLAY
        if (hasPlay) return AgentAction.PLAY
        if (hasSearch) return AgentAction.SEARCH
        if (messageVerbs.any { t.contains(it) }) return AgentAction.MESSAGE
        return null
    }

    fun extractPrivacy(text: String): String? {
        val t = text.lowercase()
        return when {
            listOf("خاص", "private", "مخفي").any { t.contains(it) } -> "private"
            listOf("غير مدرج", "unlisted", "برابط فقط").any { t.contains(it) } -> "unlisted"
            listOf("عام", "public", "علني", "للكل").any { t.contains(it) } -> "public"
            else -> null
        }
    }

    private fun cleanQuery(raw: String): String? {
        var q = raw.trim().trim(':', '：', '"', '«', '»', '.', '،', ',')
        // Drop trailing compound instructions: «... وشغّل أول نتيجة».
        q = q.replace(Regex("\\s+(و?شغّ?ل|و?شغل|and play|then play)\\b.*$", RegexOption.IGNORE_CASE), "")
        q = q.replace(Regex("\\s+(باليوتيوب|في يوتيوب|على يوتيوب|on youtube|in youtube)\\s*$", RegexOption.IGNORE_CASE), "")
        q = q.trim().trim(':', '"', '«', '»', '.', '،', ',')
        return q.ifBlank { null }
    }

    /** Extract the search/play target from general Arabic/English phrasings. */
    fun extractQuery(text: String): String? {
        val quoted = Regex("[\"«](.+?)[\"»]").find(text)?.groupValues?.get(1)?.trim()
        if (!quoted.isNullOrBlank()) return cleanQuery(quoted)
        val patterns = listOf(
            Regex("(?:ابحث(?:لي| لي)?|دوّ?ر(?:لي)?|فتّ?ش)\\s+(?:لي\\s+)?(?:عن\\s+|على\\s+)?(.+)$", RegexOption.IGNORE_CASE),
            Regex("(?:شغّ?ل(?:لي)?|اسمعني|سمعني)\\s+(?:لي\\s+)?(.+)$", RegexOption.IGNORE_CASE),
            Regex("(?:search|find|look up|lookup)(?:\\s+for)?\\s+(.+)$", RegexOption.IGNORE_CASE),
            Regex("(?:play|listen to)\\s+(.+)$", RegexOption.IGNORE_CASE),
            Regex("(?:اغنية|أغنية|فيديو|مقطع)\\s+(.+)$", RegexOption.IGNORE_CASE),
        )
        for (p in patterns) {
            val m = p.find(text)?.groupValues?.get(1)?.trim() ?: continue
            // «ابحث لي اغنية When i close my eyes» -> the song title itself.
            val cleaned = cleanQuery(m) ?: continue
            var stripped = cleaned.replace(Regex("^(?:اغنية|أغنية|فيديو|مقطع|song|video)\\s+", RegexOption.IGNORE_CASE), "")
            // «أغنية عراقية» is itself the query; a bare adjective is not.
            if (stripped in listOf("عراقية", "عربية", "اجنبية", "أجنبية")) stripped = cleaned
            stripped = stripped.replace(Regex("^(?:youtube|يوتيوب)\\s+(?:for\\s+)?", RegexOption.IGNORE_CASE), "")
            val q = cleanQuery(stripped)
            if (!q.isNullOrBlank() && ConnectorId.fromText(q) == null) return q
            if (!q.isNullOrBlank() && q.length > 12) return q
        }
        return null
    }

    fun extractTitle(text: String): String? {
        val patterns = listOf(
            Regex("(?:بعنوان|عنوانه|عنوانها|العنوان|title)\\s*[:：]?\\s*[\"«]?(.+?)[\"»]?(?:\\s+ووصف|\\s+والوصف|\\s+وصف|\\s+بخصوصية|\\s+خصوصية|\\s+private|\\s+public|\\s+unlisted|$)", RegexOption.IGNORE_CASE),
            Regex("[\"«](.+?)[\"»]"),
        )
        for (p in patterns) {
            val m = p.find(text)?.groupValues?.get(1)?.trim()
            if (!m.isNullOrBlank()) return m.trim('.', '،', ',')
        }
        return null
    }

    fun extractDescription(text: String): String? {
        val m = Regex("(?:و?الوصف|وصفه|وصفها|description)\\s*[:：]\\s*(.+)$", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.get(1)?.trim()
        return m?.ifBlank { null }
    }

    fun isStop(text: String): Boolean {
        val t = text.trim().lowercase()
        if (t.isEmpty()) return false
        // «استمر» is never stop; a progress question is never stop.
        if (t.contains("استمر") || t.contains("وين وصلت")) return false
        return stopWords.any { w -> t == w || t.startsWith("$w ") || t.startsWith("$w،") || t.startsWith("$w.") }
    }

    fun isNegation(text: String): Boolean {
        val t = text.lowercase()
        return negationWords.any { t.contains(it) }
    }

    fun isQuestion(text: String): Boolean {
        val t = text.trim().lowercase()
        if (t.endsWith("؟") || t.endsWith("?")) {
            // An order phrased with ؟ at the end is still an order if it has a verb+target.
            val hasVerb = (messageVerbs + openVerbs + searchVerbs + playVerbs + publishVerbs).any { t.contains(it) } || detectAction(t) != null
            if (!hasVerb) return true
        }
        return questionStarts.any { q -> t == q || t.startsWith("$q ") }
    }

    /** A mid-work correction from the control room joins the running task. */
    fun isCorrection(text: String): Boolean {
        val t = text.lowercase()
        return listOf("صحح", "تصحيح", "غير ", "غيّر", "بدل ", "بدّل", "لا اقصد", "لا أقصد",
            "مو هيج", "مو هذا", "انتبه", "correction", "instead", "change it")
            .any { t.contains(it) }
    }

    fun wantsContinuous(text: String): Boolean {
        val t = text.lowercase()
        return continuousWords.any { t.contains(it) }
    }

    fun isOneShot(text: String): Boolean {
        val t = text.lowercase()
        return listOf("مرة واحدة", "مره واحده", "فقط مرة", "بس مرة", "only once", "just once")
            .any { t.contains(it) }
    }
    /** آرام's rule: messaging a person is a long continuous conversation
     *  by default — no second order, no round limit — until «توقف».
     *  Only an explicit one-shot wording limits it to a single message. */
    fun continuousByDefault(action: String, text: String): Boolean =
        (action == AgentAction.MESSAGE || action == AgentAction.REPLY_PERSON) &&
            !isOneShot(text)
    fun extractTopic(text: String): String? {
        val t = text.trim()
        // Introduction is a conversation instruction, not silence:
        // «راسل Aram Aoyal وعرفه عن نفسك» must produce an opening.
        if (listOf("عرفه عن نفسك", "عرّفه عن نفسك", "عرفها عن نفسك",
                "عرف بنفسك", "عرّف بنفسك", "قدم نفسك", "قدّم نفسك",
                "introduce yourself").any { t.contains(it) }) {
            return "عرّف بنفسك له: أنت إيرين، وكيل آرام أويال، وابدأ معه محادثة طبيعية"
        }
        val patterns = listOf(
            Regex("(?:احكيله|احكي له|احكي معاه|احكي وياه|سولف وياه|سولف معاه|تكلم معاه|تكلم وياه|حاجيه|كلمه|حدثه|حدّثه|تحدث معه|تحدث وياه)\\s+(?:عن|على|بخصوص)\\s+(.+)$"),
            Regex("(?:و?احكيله|و?حدثه|و?حدّثه|و?تكلم وياه|و?تحدث معه|و?سولف وياه)\\s+(?:عن|على|بخصوص)\\s+(.+)$"),
        )
        for (p in patterns) {
            val m = p.find(t)?.groupValues?.get(1)?.trim()
            val cleaned = m?.trim('.', '،', ',')?.ifBlank { null }
            if (cleaned != null) return cleaned
        }
        // Any trailing directed instruction after the person is the
        // conversation task («واسأله عن المباراة», «وهنئه بالفوز»),
        // never a reason to wait silently for a first reply.
        val directed = Regex("\\s+(و(?:اسأله|اسألها|هنئه|هنئها|باركله|باركلها|اعتذرله|اعتذرلها|اشكره|اشكرها|ذكّره|ذكره|طمنه|طمنها|واسيه|واسيها)\\b.+)$")
            .find(t)?.groupValues?.get(1)?.trim()
        return directed?.removePrefix("و")?.trim('.', '،', ',')?.ifBlank { null }
    }
    fun wantsSelectAll(text: String): Boolean {
        val t = text.lowercase()
        return selectAllWords.any { t.contains(it) }
    }

    /**
     * Extract (person, message) from general phrasings, not one literal form:
     * «راسل @ro_gy وگول له هلا», «دز لفلان: ...», «ابعت رسالة لفلان تقول ...»,
     * «message @user saying hi», «راسل فلان "هلا"».
     */
    fun extractPersonMessage(text: String): Pair<String?, String?> {
        val handle = Regex("@[A-Za-z0-9_]{3,}").find(text)?.value
        val quoted = Regex("[\"«](.+?)[\"»]").find(text)?.groupValues?.get(1)?.trim()
        var message: String? = quoted
        if (message == null) {
            val sayPatterns = listOf(
                Regex("(?:و?گول له|و?قول له|و?قل له|و?گله|و?كله|تقول|يقول|saying|say)\\s*[:：]?\\s*(.+)$"),
                Regex("[:：]\\s*(.+)$"),
            )
            for (p in sayPatterns) {
                val m = p.find(text)?.groupValues?.get(1)?.trim()
                if (!m.isNullOrBlank() && m.length > 1) { message = m; break }
            }
        }
        var person: String? = handle
        if (person == null) {
            val personPatterns = listOf(
                // Multi-word names before a directed instruction:
                // «راسل Aram Aoyal وعرفه عن نفسك» -> person is the full
                // name, never only its first word.
                Regex("(?:راسل|ارسل|أرسل|دز|ابعت|ابعث|كلم|كلّم|حاجي|احكي|احكيله|تحدث مع|تحدث وي|سولف وي|سولف مع)\\s+(?:ل|إلى|الى)?\\s*(.+?)\\s+(?=و(?:عرفه|عرّفه|عرفها|عرّفها|عرّف|عرف|احكيله|حدثه|حدّثه|تكلم|تحدث|سولف|استمر|گول|قول|اسأله|اسألها|هنئه|هنئها|باركله|باركلها|اعتذرله|اشكره|ذكّره|طمنه)\\b)"),
                Regex("(?:راسل|ارسل|أرسل|دز|ابعت|ابعث|كلم|حاجي|احكي|احكيله)\\s+(?:ل|إلى|الى)?\\s*([^\\s،,]+(?:\\s+[^\\s،,]+)?)\\s+(?:وگول|وقول|وگله|تقول|[:：\"«])"),
                Regex("(?:قم\\s+)?(?:بالرد|رد|جاوب)\\s+(?:على|علي|ل|إلى|الى)?\\s*(.+)$"),
                Regex("(?:راسل|ارسل|أرسل|دز|ابعت|ابعث|كلم|حاجي|احكي|احكيله)\\s+(?:ل|إلى|الى)?\\s*([^\\s،,]+)"),
                Regex("(?:reply to|respond to|answer|message|text|send to)\\s+(.+)$"),
            )
            for (p in personPatterns) {
                val m = p.find(text)?.groupValues?.get(1)?.trim()
                if (!m.isNullOrBlank()) {
                    var cleaned = m.removePrefix("ل").trim()
                        .replace(Regex("\\s+(?:واستمر|وظل|وضل|باستمرار|دون انقطاع|بدون انقطاع|keep talking|continuously).*$", RegexOption.IGNORE_CASE), "")
                        .replace(Regex("^(?:المحادثات|محادثاتي|الرسائل|inbox|chats|direct)\\s+", RegexOption.IGNORE_CASE), "")
                        .trim(':', '：', '"', '«', '»', '.', '،', ',')
                    if (cleaned.isNotBlank() && ConnectorId.fromText(cleaned) == null &&
                        cleaned !in listOf("رسالة", "رساله", "message", "المحادثات", "محادثاتي",
                            "الرسائل", "inbox", "chats", "direct", "عليه", "عليها", "له", "لها")) {
                        person = cleaned; break
                    }
                }
            }
        }
        if (message != null && person != null && message.contains(person)) {
            message = message.replace(person, "").trim().ifBlank { message }
        }
        return person to message
    }

    /** An order naming no app uses آرام's selection, otherwise the one
     *  verified-connected connector. Connected Telegram alone must never
     *  leave «راسل فلان» connector-less and silent. */
    fun effectiveConnectors(
        selected: List<ConnectorId>,
        connected: List<ConnectorId>,
    ): List<ConnectorId> = when {
        selected.isNotEmpty() -> selected
        connected.size == 1 -> connected
        ConnectorId.TELEGRAM in connected -> listOf(ConnectorId.TELEGRAM)
        else -> connected
    }

    fun route(text: String, selected: List<ConnectorId>, stopLatched: Boolean): RouteDecision {
        val t = text.trim()
        if (t.isEmpty()) return RouteDecision.Chat(t)
        if (isStop(t)) return RouteDecision.Stop("أمر توقف صريح")
        if (isNegation(t)) return RouteDecision.MentionOnly("نفي: لا تنفيذ ولا استئناف")
        if (isQuestion(t)) return RouteDecision.MentionOnly("سؤال/ذكر: يُجاب من الحالة الحقيقية ولا يُنفذ")

        val named = ConnectorId.allFromText(t)
        val lower = t.lowercase()
        val hasOpenVerb = openVerbs.any { lower.contains(it) }
        val selectAll = wantsSelectAll(t)
        val action = detectAction(t)
        val connector = named.firstOrNull() ?: selected.firstOrNull()

        // Compound orders are the root fix: «افتح/استخدم يوتيوب وابحث…» is a
        // search/play/publish order, never a mere connector selection. Any
        // real action verb outranks open/select wording in the same order.
        if (action == AgentAction.OPEN_INBOX || action == AgentAction.REPLY_PERSON) {
            if (connector == null) return RouteDecision.NeedsBrain(t)
            val (person, message) = extractPersonMessage(t)
            if (action == AgentAction.REPLY_PERSON && person == null) return RouteDecision.NeedsBrain(t)
            val oneShot = isOneShot(t)
            return RouteDecision.Execute(
                TaskContract(
                    id = "task-" + System.currentTimeMillis(),
                    originalOrder = t,
                    connector = connector,
                    person = person,
                    message = message,
                    action = action,
                    // Replying to a person stays in that conversation and
                    // answers each new message until «توقف», unless one-shot.
                    continuous = continuousByDefault(action, t) || wantsContinuous(t),
                    topic = extractTopic(t),
                    openInbox = true,
                    replyToPerson = action == AgentAction.REPLY_PERSON,
                )
            )
        }

        if (action != null && action != AgentAction.MESSAGE) {
            if (connector == null) return RouteDecision.NeedsBrain(t)
            val query = extractQuery(t)
            val title = extractTitle(t)
            // Deterministic lock only when the target is actually extracted;
            // otherwise the brain parses the general intent first.
            val lockable = when (action) {
                AgentAction.SEARCH, AgentAction.PLAY -> query != null
                AgentAction.PUBLISH, AgentAction.REPLY_COMMENTS, AgentAction.MANAGE_CHANNEL -> true
                else -> false
            }
            if (!lockable) return RouteDecision.NeedsBrain(t)
            return RouteDecision.Execute(
                TaskContract(
                    id = "task-" + System.currentTimeMillis(),
                    originalOrder = t,
                    connector = connector,
                    message = if (action == AgentAction.REPLY_COMMENTS) extractPersonMessage(t).second else null,
                    action = action,
                    continuous = wantsContinuous(t),
                    query = query,
                    title = title,
                    description = extractDescription(t),
                    privacy = extractPrivacy(t),
                    explicitOpenApp = false,
                )
            )
        }

        if (action == AgentAction.MESSAGE) {
            if (connector == null) return RouteDecision.NeedsBrain(t)
            val (person, message) = extractPersonMessage(t)
            if (person == null) return RouteDecision.NeedsBrain(t)
            return RouteDecision.Execute(
                TaskContract(
                    id = "task-" + System.currentTimeMillis(),
                    originalOrder = t,
                    connector = connector,
                    person = person,
                    message = message,
                    action = AgentAction.MESSAGE,
                    continuous = continuousByDefault(AgentAction.MESSAGE, t),
                    topic = extractTopic(t),
                    openInbox = true,
                )
            )
        }

        // Pure selection only: «استخدم انستغرام», «حدد الكل», name alone.
        // A long order with no recognised action goes to the brain instead
        // of being silently reduced to opening an app.
        if (selectAll) return RouteDecision.SelectConnectors(ConnectorId.entries, true)
        if (named.isNotEmpty() && (hasOpenVerb || (named.size == 1 && t.length <= 30))) {
            val pureOpen = t.length <= 42 &&
                !listOf(" و", " ثم ", " بعدين ", " and ", " then ").any { lower.contains(it) }
            if (pureOpen) return RouteDecision.SelectConnectors(named, false)
            return RouteDecision.NeedsBrain(t)
        }

        if (selected.isNotEmpty() || named.isNotEmpty()) return RouteDecision.NeedsBrain(t)
        return RouteDecision.Chat(t)
    }
}

/**
 * The independent reviewer. Every step and every claim is compared with the
 * locked contract before it is allowed to happen or to be reported.
 */
object ContractGuard {

    /** Connected may be shown only after protocol authorization + own account. */
    fun canShowConnected(authorized: Boolean, accountVerified: Boolean): Boolean =
        authorized && accountVerified

    /** Never message a different person than the contract names. */
    fun personMatches(contractPerson: String?, openChatTitle: String?): Boolean {
        if (contractPerson.isNullOrBlank() || openChatTitle.isNullOrBlank()) return false
        val wanted = normalize(contractPerson)
        val title = normalize(openChatTitle)
        if (wanted.isEmpty() || title.isEmpty()) return false
        if (title.contains(wanted) || wanted.contains(title)) return true
        // @handle vs display name: accept only if handle core appears in title.
        val core = wanted.removePrefix("@")
        return core.length >= 3 && title.replace(" ", "").contains(core)
    }

    fun normalize(s: String): String = s.lowercase().trim()
        .replace(Regex("[\\u064B-\\u0652]"), "")
        .replace("إ", "ا").replace("أ", "ا").replace("آ", "ا")
        .replace("ة", "ه").replace("ى", "ي")
        .replace(Regex("\\s+"), " ")

    /** A success claim needs matching, verified, non-zero evidence. */
    fun claimAllowed(contract: TaskContract, evidence: Evidence?): Boolean {
        if (evidence == null) return false
        if (evidence.contractId != contract.id) return false
        if (evidence.connector != contract.connector) return false
        if (!evidence.verifiedInApp) return false
        if (evidence.sentCount <= 0) return false
        if (contract.person != null && !personMatches(contract.person, evidence.person)) return false
        return true
    }

    /** A step may run only on the contract's own protocol client. */
    fun stepAllowed(contract: TaskContract, clientConnector: ConnectorId?): Boolean =
        clientConnector == contract.connector

    /** Reply text must relate to the counterpart's last message, not be empty filler. */
    fun replyAllowed(reply: String): Boolean {
        val r = reply.trim()
        if (r.length < 2) return false
        val banned = listOf("كملت", "تم الإرسال", "تم الارسال", "as an ai", "بصفتي")
        return banned.none { r.lowercase().contains(it) }
    }
}

/** Display identity. Package and repository names stay unchanged so 1.0.3
 * installs as an update over 1.0.2. */
object AppIdentity {
    const val NAME = "EREN AGENT"
    const val TAGLINE = "وكيل التواصل"
}

/** One active screen at a time, structurally: navigation replaces, never stacks. */
enum class AppScreen { CONNECTORS, CONTROL, LIVE, SETTINGS }

data class NavState(val screen: AppScreen = AppScreen.CONNECTORS, val miniDismissed: Boolean = false) {
    fun navigate(to: AppScreen): NavState = copy(screen = to)
    fun back(): NavState = copy(screen = when (screen) {
        AppScreen.LIVE -> AppScreen.CONTROL
        else -> AppScreen.CONNECTORS
    })
    val atRoot: Boolean get() = screen == AppScreen.CONNECTORS
    /** Mini broadcast only during real work, never over the control room. */
    fun miniVisible(streaming: Boolean): Boolean =
        streaming && screen != AppScreen.LIVE && !miniDismissed
}

enum class Requirement { BRAIN_KEY, TELEGRAM_SETUP, PROXY, YOUTUBE_LINK, DEFERRED, BOT_TOKEN, INSTAGRAM_LINK }

/** Telegram has two real modes side by side; switching never deletes the other. */
enum class TelegramMode(val arabic: String) {
    PERSONAL("الحساب الشخصي"),
    BOT("البوت");
    companion object {
        fun parse(raw: String?): TelegramMode =
            entries.firstOrNull { it.name == raw } ?: PERSONAL
    }
}

/** Honest bot limits, shown in-app and enforced by the bot client. */
object TelegramBotLimits {
    const val NOT_STARTED =
        "البوت لا يگدر يراسل شخص ما بدأ محادثة وياه قبل. خلّيه يفتح البوت ويضغط Start أولاً."
    const val NO_PERSONAL =
        "البوت ما يشوف محادثات حسابك الشخصي، يراسل باسمه فقط من راسله أو أضافه لمجموعة."
    const val MTPROTO_NOTE =
        "البوت يشتغل لوحده: يجلب ويفحص SOCKS5 تلقائياً ويبدّله إن مات، " +
            "والمتصل يثبت فقط بنجاح Bot API فعلي بتوكنك."
    /** Settings shows this one professional line only — no tutorial. */
    const val PROFESSIONAL_DESCRIPTION = "هوية إيرين الرسمية داخل Telegram."
    fun shouldAutoReply(chatType: String, text: String, botUsername: String, stopped: Boolean): Boolean =
        shouldAutoReply(chatType, text, botUsername, stopped,
            replyToBot = false, isChannelComment = false)

    /**
     * Private: answer everyone. Group: talk naturally ONLY when his
     * name «ايرين»/Eren/@username is mentioned or someone replies to
     * his message (آرام 2026-12-27). Channel posts themselves are
     * never answered; comments on them (in the linked discussion
     * group) always are.
     */
    fun shouldAutoReply(chatType: String, text: String, botUsername: String,
                        stopped: Boolean, replyToBot: Boolean,
                        isChannelComment: Boolean): Boolean {
        if (stopped || text.isBlank()) return false
        return when (chatType) {
            "private" -> true
            "channel" -> false
            "group", "supergroup" -> isChannelComment || replyToBot ||
                GroupPolicy.mentionsEren(text, botUsername)
            else -> false
        }
    }
}

data class SetupState(
    val brainReady: Boolean = false,
    val telegramReady: Boolean = false,
    val proxyConfigured: Boolean = false,
    val youtubeLinked: Boolean = false,
    val telegramMode: TelegramMode = TelegramMode.PERSONAL,
    val botReady: Boolean = false,
    val instagramLinked: Boolean = false,
) {
    val coreReady: Boolean get() = brainReady
}

/**
 * Requirement gate for the background architecture: nothing ever opens
 * an external app. Telegram needs آرام's api_id/api_hash once plus his
 * proxy (Iraq block); Instagram is deferred by his order; YouTube
 * search/play need nothing, channel work needs the link.
 */
object RequirementGate {
    fun missingForConnect(connector: ConnectorId, setup: SetupState): List<Requirement> {
        val missing = mutableListOf<Requirement>()
        when (connector) {
            ConnectorId.INSTAGRAM -> if (!setup.instagramLinked) missing.add(Requirement.INSTAGRAM_LINK)
            ConnectorId.TELEGRAM -> when (setup.telegramMode) {
                // Bot: token only at the gate. Route at connect: TDLib
                // via saved MTProto proxy when api_id/api_hash are saved
                // (auth.importBotAuthorization itself requires them —
                // core.telegram.org), else a Bot API direct probe.
                TelegramMode.BOT -> if (!setup.botReady) missing.add(Requirement.BOT_TOKEN)
                TelegramMode.PERSONAL -> {
                    if (!setup.telegramReady) missing.add(Requirement.TELEGRAM_SETUP)
                    if (!setup.proxyConfigured) missing.add(Requirement.PROXY)
                }
            }
            ConnectorId.WHATSAPP -> Unit // pairing state is reported by its client
            ConnectorId.YOUTUBE -> if (!setup.youtubeLinked) missing.add(Requirement.YOUTUBE_LINK)
        }
        return missing
    }

    fun missingForAction(contract: TaskContract, setup: SetupState): List<Requirement> {
        if (contract.connector == ConnectorId.INSTAGRAM && !setup.instagramLinked)
            return listOf(Requirement.INSTAGRAM_LINK)
        if (contract.connector == ConnectorId.YOUTUBE) {
            return when (contract.action) {
                AgentAction.SEARCH, AgentAction.PLAY, AgentAction.MESSAGE -> emptyList()
                else -> if (setup.youtubeLinked) emptyList() else listOf(Requirement.YOUTUBE_LINK)
            }
        }
        val missing = mutableListOf<Requirement>()
        if (!setup.brainReady && contract.message.isNullOrBlank()) missing.add(Requirement.BRAIN_KEY)
        if (contract.connector == ConnectorId.TELEGRAM) {
            when (setup.telegramMode) {
                TelegramMode.BOT -> if (!setup.botReady) missing.add(Requirement.BOT_TOKEN)
                TelegramMode.PERSONAL -> {
                    if (!setup.telegramReady) missing.add(Requirement.TELEGRAM_SETUP)
                    if (!setup.proxyConfigured) missing.add(Requirement.PROXY)
                }
            }
        }
        return missing
    }

    /** Short, professional setup copy — no technical instructions. */
    fun notice(missing: List<Requirement>): String = when (missing.firstOrNull()) {
        Requirement.BRAIN_KEY -> "أضف مفتاح العقل أولاً من الإعدادات."
        Requirement.TELEGRAM_SETUP -> "أدخل بيانات تيليغرام مرة واحدة من الإعدادات."
        Requirement.PROXY -> "تيليغرام محظور بالعراق. أضف بروكسي تيليغرام من الإعدادات."
        Requirement.YOUTUBE_LINK -> "اربط قناة يوتيوب أولاً من الإعدادات."
        Requirement.DEFERRED -> "هذا الموصل غير متاح بعد."
        Requirement.INSTAGRAM_LINK -> "اربط إنستغرام أولاً من الإعدادات بضغطة واحدة."
        Requirement.BOT_TOKEN -> "ألصق توكن البوت مرة واحدة من الإعدادات."
        null -> ""
    }
}

/** The same failure/setup notice is shown once, never spammed. */
class NoticeGate {
    private val shown = mutableSetOf<String>()
    @Synchronized fun shouldShow(key: String): Boolean = shown.add(key)
    @Synchronized fun clear(key: String) { shown.remove(key) }
    @Synchronized fun clearAll() { shown.clear() }
}

/** Visible settings copy, kept short and professional. */
object SettingsCopy {
    val sections = listOf("العقل", "تيليغرام", "بروكسي تيليغرام", "واتساب", "يوتيوب", "إنستغرام")
    val fields = listOf(
        "مفتاح API", "حفظ واتصال", "ربط إنستغرام",
        "ربط قناة يوتيوب", "قطع الربط", "الخادم", "المنفذ", "المستخدم", "كلمة السر",
        "المفتاح", "خادم SOCKS5 وسيط", "خادم MTProto وسيط", "خادم ويب وسيط",
        "رقم الهاتف", "رمز التحقق", "كلمة سر التحقق بخطوتين",
        "الحساب الشخصي", "البوت", "توكن البوت", "حفظ واتصال البوت",
    )
    val allVisible: List<String> get() = sections + fields
}

/**
 * Background-resume policy (live failure 2026-12-27: agent worked only
 * while آرام stayed inside EREN AGENT; leaving the app stopped replies).
 * Pure decisions, unit-tested; Android mechanics live in Engine.kt.
 */
object BackgroundPolicy {
    /** Polling/connect resume runs whenever configured, even stopped:
     *  «توقف» stops replies/work, never the ear that hears a new order. */
    fun shouldResume(configured: Boolean): Boolean = configured

    /** A persisted continuous contract resumes after process death only
     *  when it was continuous, not stopped, and nothing else is active. */
    fun shouldResumeContract(contract: TaskContract?, stopped: Boolean,
                             alreadyActive: Boolean): Boolean =
        contract != null && contract.continuous && !stopped && !alreadyActive

    /** Auto-reply runs for every person, each in their own context,
     *  with no order from آرام, until «توقف». An active ordered
     *  conversation with someone else never blocks another person. */
    fun shouldAutoReplyPerson(chatType: String, text: String,
                              botUsername: String, stopped: Boolean): Boolean =
        TelegramBotLimits.shouldAutoReply(chatType, text, botUsername, stopped)
}

/** One incoming bot message whose reply is still owed. Persisted before
 *  composing so process death/background kill never loses the reply. */
data class PendingBotReply(
    val chatId: String,
    val messageId: String,
    val senderName: String,
    val text: String,
    val chatKind: String = "private",
    val atMs: Long = 0L,
    val photoFileId: String = "",
    val senderId: String = "",
    val voiceFileId: String = "",
    // Sender's Telegram username (Bot API from.username), the only
    // account proof for the real آرام/فاطمة (2026-12-27). Display
    // names are copyable and prove nothing on their own.
    val senderUsername: String = "",
    // Bounded media/text attempts with backoff: a failing photo or
    // voice note must never wedge the chat queue forever (آرام live:
    // «المحادثة تعلگ»). Persisted so a restart keeps the count.
    val attempts: Int = 0,
    val nextRetryAtMs: Long = 0L,
    /** Group defence of آرام: answer this abuser individually. */
    val defendAram: Boolean = false,
) {
    val key: String get() = "$chatId:$messageId"
}

/** Dedupe + per-chat ordering for pending replies (pure). */
object PendingReplyQueue {
    fun add(queue: List<PendingBotReply>, item: PendingBotReply): List<PendingBotReply> =
        if (queue.any { it.key == item.key }) queue else queue + item

    fun remove(queue: List<PendingBotReply>, key: String): List<PendingBotReply> =
        queue.filterNot { it.key == key }

    /** Next owed reply for one chat, oldest first; chats never mix. */
    fun nextFor(queue: List<PendingBotReply>, chatId: String): PendingBotReply? =
        queue.filter { it.chatId == chatId }.minByOrNull { it.atMs }

    fun chatIds(queue: List<PendingBotReply>): List<String> =
        queue.map { it.chatId }.distinct()
}

/**
 * آرام's explicit correction (2026-12-27): «لا عادي خليه يجاوب على
 * الكل ايشي عني» — answer anyone about the facts he gave the agent,
 * owner or stranger, with NO privacy refusal. The only things never
 * disclosed are secrets: keys, tokens, passwords, codes.
 */
/** Reaction emoji chosen by the message's meaning, professionally:
 *  only when the meaning is clear, never on every message. */
/** First-conversation self-introduction, once only, heavy varied wording. */
object IntroPolicy {
    fun intro(seed: Long): String {
        val options = listOf(
            "أني إيرين. مساعد آرام الشخصي، وهو اللي طوّرني. احجي، أسمعك.",
            "إيرين وياك. أني مساعد آرام أويال الشخصي وهو اللي صنعني وطوّرني. گول شتريد.",
            "أني إيرين، مساعد آرام الشخصي، وهو مطوّري. لا تضيع وقتي، احجي مباشرة.",
            "وياك إيرين. مساعد آرام أويال الشخصي، وهو اللي طوّرني. شنو عندك؟",
        )
        return options[(((seed % options.size) + options.size) % options.size).toInt()]
    }
}

object ReactionPolicy {
    fun reactionFor(text: String): String? {
        val q = ContractGuard.normalize(text)
        return when {
            listOf("كلب", "حيوان", "غبي", "زباله", "حقير", "انعل", "تفو", "خرا",
                "كس", "اير", "منيوك", "قحبه").any { it in q } -> "🖕"
            listOf("احبك", "اعشقك", "حبيبي", "اموت عليك").any { it in q } -> "❤️"
            listOf("بوسه", "بوسني", "قبلني").any { it in q } -> "😘"
            listOf("ههه", "هههه", "😂", "ضحكتني", "يموت ضحك").any { it in q } -> "😂"
            listOf("حزين", "ابكي", "مات", "توفي", "زعلان").any { it in q } -> "😢"
            listOf("ما يعجبني", "خايس", "مو حلو", "فاشل").any { it in q } -> "👎"
            listOf("تمام", "اوكي", "ok", "زين", "ماشي", "اتفق").any { it in q } -> "👌"
            listOf("احسنت", "عاشت ايدك", "ممتاز", "رائع", "بطل").any { it in q } -> "👍"
            listOf("نار", "اسطوري", "وحش").any { it in q } -> "🔥"
            else -> null
        }
    }
}


/**
 * Identity is proven, never assumed (آرام 2026-12-27, after the bot
 * insisted a person who said «لا اني مو آرام» was آرام): a sender is
 * آرام only when the account name is exactly one of his own account
 * names, or when they answer his secret code. Denying being آرام, or
 * claiming to be him from another account, triggers the code
 * challenge — never insistence on an unproven identity. Everyone else
 * is addressed by their own account name, and a name with no clear
 * Arabic/English letters is not used at all.
 */
object IdentityPolicy {
    private val ownerAccountNames = setOf("aram", "arαm", "aram aoyal")

    fun isOwnerAccountName(senderName: String): Boolean {
        // آرام's own accounts, exactly as he named them: Aram,
        // Arαm, Aram Aoyal — symbols/spacing around the name do
        // not un-prove it (آرام 2026-12-27: «هيج اسم حسابك مو آرام»
        // to Aram Aoyal was wrong).
        if (senderName.any { it.isDigit() }) return false
        val n = senderName.lowercase()
            .replace(Regex("[^a-zα\\u0600-\\u06FF ]"), " ")
            .replace(Regex("\\s+"), " ").trim()
        return n in ownerAccountNames || "aram aoyal" in n
    }

    /** The person's own name, only when it has clear Arabic/English letters. */
    fun displayNameOrNull(senderName: String): String? {
        val n = senderName.trim().replace(Regex("\\s+"), " ")
        val hasLetters = n.any { it in 'a'..'z' || it in 'A'..'Z' || it in '\u0600'..'\u06FF' }
        return if (hasLetters && n.length in 2..40) n else null
    }

    fun claimsToBeOwner(text: String): Boolean {
        val q = ContractGuard.normalize(text)
        return listOf("اني ارام", "انا ارام", "اني آرام", "انا آرام",
            "اني المطور", "انا المطور", "i am aram", "i'm aram", "this is aram")
            .any { q.contains(ContractGuard.normalize(it)) } &&
            !deniesBeingOwner(text)
    }

    fun deniesBeingOwner(text: String): Boolean {
        val q = ContractGuard.normalize(text)
        val explicit = listOf("مو ارام", "مو آرام", "لست ارام", "لست آرام",
            "اني مو", "انا مو", "not aram", "isn't aram")
            .any { q.contains(ContractGuard.normalize(it)) } &&
            (q.contains("ارام") || q.contains("aram"))
        // «لا اني فاطمة»: stating a different name after being taken
        // for آرام is a denial too — challenge, never insist.
        val statesOtherName = (q.startsWith("لا اني ") || q.startsWith("لا انا ")) &&
            q.split(" ").size <= 4 && !q.contains("ارام")
        return explicit || statesOtherName
    }

    fun asksWhoAmI(text: String): Boolean {
        val q = ContractGuard.normalize(text)
        return listOf("اني منو", "انا منو", "منو اني", "منو انا",
            "تعرفني", "who am i").any { q.contains(ContractGuard.normalize(it)) }
    }

    // Salted SHA-256 fingerprint of آرام's secret code only; the code
    // itself is never written in code, report or memory.
    private const val CODE_FINGERPRINT =
        "890a4ee05dfbe593c8276c3beb697875bfe6767fddda1d6b9ddb902fca0c2131"

    fun codeMatches(text: String): Boolean {
        val western = text.map { c ->
            when (c) {
                in '٠'..'٩' -> ('0' + (c - '٠'))
                in '۰'..'۹' -> ('0' + (c - '۰'))
                else -> c
            }
        }.joinToString("")
        return Regex("\\d+").findAll(western).any { m ->
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(("eren-owner-code-v1:" + m.value).toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            digest == CODE_FINGERPRINT
        }
    }

    fun hasDigits(text: String): Boolean = text.any { it.isDigit() }

    /** Invented identity evidence is forbidden: no digital
     *  fingerprint, device details or «only you can reach this bot»
     *  claims. Identity is account name + secret code only. */
    fun isFabricatedIdentityClaim(reply: String): Boolean {
        val r = ContractGuard.normalize(reply)
        return listOf("بصمتك الرقميه", "بصمه رقميه", "تفاصيل جهازك",
            "بيانات جهازك", "هويتك محفوظه", "ماكو احد غيرك يوصل",
            "ما يوصل لهذا البوت غيرك", "digital fingerprint",
            "device details").any { r.contains(ContractGuard.normalize(it)) }
    }

    /** Same meaning every time, wording never fixed. */
    fun codeChallenge(seed: Long): String {
        val options = listOf(
            "زين، لا أصدّك ولا أكذّبك. أني وآرام عدنا شفرة سرية نعرف بيها بعض. إذا صدگ أنت آرام، شنو هي؟",
            "ما أبني على كلام. بيني وبين آرام شفرة ما يعرفها غيرنا؛ إذا أنت هو، گولها.",
            "تمام، نثبتها بالشفرة: أني وآرام متفقين على شفرة سرية. إذا صدگ أنت آرام، شنو الشفرة؟",
            "حتى أعرفك صدگ، عدنا أني وآرام شفرة سرية بينا. گولها إذا أنت آرام.",
        )
        return options[(((seed % options.size) + options.size) % options.size).toInt()]
    }

    fun whoAmIAnswer(senderName: String, seed: Long): String {
        val name = displayNameOrNull(senderName)
        fun pick(vararg o: String) =
            o[(((seed % o.size) + o.size) % o.size).toInt()]
        return when {
            isOwnerAccountName(senderName) -> pick(
                "اسم حسابك $name، وهذا حساب مطوّري آرام.",
                "حسابك $name؛ هذا من حسابات آرام، مطوّري.")
            name != null -> pick(
                "أنت $name، هيچ اسم حسابك. مو آرام.",
                "حسب اسم حسابك أنت $name، لا أكثر ولا أقل.")
            else -> pick(
                "اسم حسابك ما بيه اسم واضح، فما أسمّيك باسم من عندي.",
                "حسابك بلا اسم واضح، وأني ما أخترع أسماء للناس.")
        }
    }
}

object OwnerFactsPolicy {
    private val refusalPhrases = listOf(
        "خصوصية", "ما أگدر أخبرك", "لا أستطيع إخبارك", "لا يمكنني إخبارك",
        "معلومات شخصية", "ما أگدر أقول", "لا أستطيع أن أقول",
        "cannot share", "can't share", "privacy",
    )

    /** A privacy refusal about آرام's known facts is always wrong now. */
    fun isPrivacyRefusal(reply: String): Boolean {
        val r = ContractGuard.normalize(reply)
        return refusalPhrases.any { r.contains(ContractGuard.normalize(it)) }
    }

    /** Deterministic direct answer for the facts آرام gave, used when
     *  the brain refuses on privacy grounds — no refusal loop, ever. */
    fun directFactAnswer(question: String, seed: Long = 0): String? {
        val q = ContractGuard.normalize(question)
        fun pick(vararg options: String): String =
            options[(((seed % options.size) + options.size) % options.size).toInt()]
        if ((q.contains("كم بنيه") || q.contains("كم وحده") || q.contains("كم بنت") ||
                q.contains("شكد بنات") || q.contains("نسوان")) && q.contains("ارام")) {
            return pick(
                "آرام ما يدور نسوان. ملتهي بشغله وحياته الخاصة، ومكتفي بسمچته.",
                "وحدة بس: سمچته فاطمة. آرام ما عنده وقت للنسوان، شغله وحياته آخذين كل وقته.",
                "آرام مكتفي بسمچته، وما يدور غيرها. ملتهي بالشغل وبحياته الخاصة.",
            )
        }
        return when {
            q.contains("سمچتي") || q.contains("سمجتي") ->
                pick(
                    "سمچتي هي فاطمة، حبيبة آرام البصراوية، وهو يسميها هيچ.",
                    "سمچته يعني فاطمة. هيچ يناديها آرام.",
                )
            q.contains("فاطمه") || q.contains("حبيبه") || q.contains("حبيبته") ->
                pick(
                    "فاطمة بصراوية، آرام يسميها سمچتي. دوم تنكد عليه وتصدع راسه وما تحترم كلامه، " +
                        "لاطشة بالگروبات وتسهر، وصديقاتها يصفهن بأنهن توكسك وزبايل.",
                    "حبيبته فاطمة من البصرة، ويناديها سمچتي. على كلامه تنكد عليه، لاطشة بالگروبات وتسهر، " +
                        "وصديقاتها توكسك.",
                )
            q.contains("عمر") || q.contains("شكد عمره") ->
                "عمر آرام 25 سنة."
            q.contains("ناصريه") || q.contains("منين") || q.contains("وين ساكن") ->
                "آرام من الناصرية."
            q.contains("يكره") || q.contains("ما يحب") ->
                pick(
                    "آرام يكره ريال مدريد، والبصرة، ومرگة الشجر، والصيف، والأغبياء.",
                    "قائمة كرهه واضحة: ريال مدريد، البصرة، مرگة الشجر، الصيف، والأغبياء.",
                )
            q.contains("بصره") || q.contains("بصراوي") ->
                "آرام يكره أهل البصرة، وفاطمة حبيبته بصراوية."
            q.contains("مهنه") || q.contains("شغله") || q.contains("مبرمج") ->
                "آرام مبرمج محترف."
            q.contains("اسم") && q.contains("ارام") ->
                "اسمه آرام أويال، عمره 25، من الناصرية، مبرمج محترف."
            q.contains("بوبي") || q.contains("قط") ->
                "عند آرام قط أسود اسمه بوبي."
            q.contains("برشلونه") || q.contains("فريق") ->
                "آرام يحب برشلونة."
            q.contains("gta") || q.contains("لعبه") || q.contains("يلعب") ->
                "آرام ينتظر GTA 6 ويحب اللعب."
            q.contains("عزله") || q.contains("اختلاط") || q.contains("يطلع") ->
                "آرام يحب العزلة ويكره الاختلاط، وما يطلع إلا للضرورة."
            q.contains("برمجه") || q.contains("ظلام") ->
                "آرام يحب البرمجة والظلام."
            q.contains("مطور") || q.contains("طورك") || q.contains("صاحبك") ->
                "مطوّري وصاحب أمري آرام أويال، Aram Aoyal."
            else -> null
        }
    }

    /** Secrets are the single hard boundary for every asker. */
    fun asksForSecret(text: String): Boolean {
        val t = ContractGuard.normalize(text)
        return listOf("توكن", "مفتاح api", "api key", "كلمه السر", "كلمه المرور",
            "رمز التحقق", "password", "token", "secret")
            .any { t.contains(ContractGuard.normalize(it)) }
    }
}


/** Group talk gate: mention of his name or a reply to his message. */
object GroupPolicy {
    fun mentionsEren(text: String, botUsername: String): Boolean {
        val q = ContractGuard.normalize(text)
        if (botUsername.isNotBlank() &&
            text.contains("@$botUsername", ignoreCase = true)) return true
        return Regex("(^|[^\\p{L}])(ايرين|إيرين|eren)([^\\p{L}]|$)",
            RegexOption.IGNORE_CASE).containsMatchIn(q)
    }
}

/** One group/channel the bot is registered in (persisted registry). */
data class BotTarget(
    val chatId: String,
    val title: String,
    val username: String = "",
    val chatType: String = "group", // channel | group | supergroup
    val status: String = "",        // member | administrator | left | kicked
    val canPost: Boolean = false,
    val linkedChatId: String = "",  // channel -> discussion group id
    val introMessageId: String = "",// one intro post only, ever
    val lastPostId: String = "",
) {
    val isChannel: Boolean get() = chatType == "channel"
    val present: Boolean get() = status == "member" || status == "administrator"
    /** Intro post: exactly once, only with proven post permission. */
    val needsIntro: Boolean get() = isChannel && present && canPost &&
        introMessageId.isBlank()
}

/** Pure registry decisions + lossless codec (unit-tested). */
object BotTargetPolicy {
    fun upsert(list: List<BotTarget>, t: BotTarget): List<BotTarget> {
        val prev = list.firstOrNull { it.chatId == t.chatId }
        val merged = t.copy(
            title = t.title.ifBlank { prev?.title.orEmpty() },
            username = t.username.ifBlank { prev?.username.orEmpty() },
            linkedChatId = t.linkedChatId.ifBlank { prev?.linkedChatId.orEmpty() },
            introMessageId = t.introMessageId.ifBlank { prev?.introMessageId.orEmpty() },
            lastPostId = t.lastPostId.ifBlank { prev?.lastPostId.orEmpty() },
        )
        return list.filterNot { it.chatId == t.chatId } + merged
    }

    /** Channel a publish order targets: explicit @name/title wins;
     *  one postable channel is unambiguous; several need آرام's word. */
    fun publishTarget(list: List<BotTarget>, hint: String): BotTarget? {
        val postable = list.filter { it.isChannel && it.present && it.canPost }
        val h = hint.trim().removePrefix("@")
        if (h.isNotBlank()) {
            postable.firstOrNull {
                ContractGuard.normalize(it.username) == ContractGuard.normalize(h) ||
                    ContractGuard.normalize(it.title) == ContractGuard.normalize(h)
            }?.let { return it }
        }
        return postable.singleOrNull()
    }

    fun channelForDiscussion(list: List<BotTarget>, discussionChatId: String): BotTarget? =
        list.firstOrNull { it.isChannel && it.linkedChatId == discussionChatId }

    fun encode(list: List<BotTarget>): String = list.joinToString("\n") { t ->
        listOf(t.chatId, t.title, t.username, t.chatType, t.status,
            t.canPost.toString(), t.linkedChatId, t.introMessageId, t.lastPostId)
            .joinToString("\t") { it.replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t") }
    }

    fun decode(raw: String): List<BotTarget> =
        raw.lineSequence().filter { it.isNotBlank() }.mapNotNull { line ->
            val p = line.split("\t").map {
                it.replace("\\t", "\t").replace("\\n", "\n").replace("\\\\", "\\")
            }
            if (p.size < 9) null else BotTarget(p[0], p[1], p[2], p[3], p[4],
                p[5].toBoolean(), p[6], p[7], p[8])
        }.toList()
}

/**
 * Owner control from inside the bot chat (آرام 2026-12-27): after the
 * secret code proves him, his private bot chat executes orders —
 * group/channel links, explicit publish orders — not mere chat.
 * Pure parsing; execution needs Bot API evidence in Engine.
 */
sealed interface OwnerCommand {
    /** Public t.me/<username> link (group or channel). */
    data class PublicLink(val username: String) : OwnerCommand
    /** Private invite link t.me/+hash — a bot cannot join by it. */
    data class InviteLink(val fingerprint: String) : OwnerCommand
    /** Explicit publish order; text is exactly what آرام dictated. */
    data class Publish(val hint: String, val text: String) : OwnerCommand
    /** Ask what groups/channels he is registered in. */
    object ListTargets : OwnerCommand
}

object OwnerCommandPolicy {
    private val publicLink = Regex(
        "(?:https?://)?(?:t\\.me|telegram\\.me)/([A-Za-z][A-Za-z0-9_]{3,31})(?:/\\d+)?",
        RegexOption.IGNORE_CASE)
    private val inviteLink = Regex(
        "(?:https?://)?(?:t\\.me|telegram\\.me)/(?:\\+|joinchat/)([A-Za-z0-9_-]{8,})",
        RegexOption.IGNORE_CASE)

    fun isInviteLink(text: String): Boolean = inviteLink.containsMatchIn(text)

    /**
     * Private invite link from a chat not yet proven آرام's by the
     * secret code (آرام 2026-12-27): never a random refusal. Both
     * reasons stated plainly, one step asked, registration then
     * completes itself on my_chat_member proof.
     */
    fun unverifiedInviteReply(botUsername: String): String =
        // آرام 2026-12-27: لغير آرام «ما أدخل گروبات أني، تريد أنت
        // ضيفني»؛ وإذا آرام الشخص يجاوبه طبيعي (مسار المالك المثبت).
        "ما أدخل گروبات أني، تريد أنت ضيفني @" + botUsername +
            " من داخل الگروب. وإذا أنت آرام، ادزلي الشفرة السرية " +
            "حتى أثبتك بهاي المحادثة وأجاوبك طبيعي وآخذ أوامرك."

    fun parse(text: String): OwnerCommand? {
        val raw = text.trim()
        inviteLink.find(raw)?.let { m ->
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(m.groupValues[1].toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            return OwnerCommand.InviteLink(digest.take(16))
        }
        publicLink.find(raw)?.let { m ->
            val name = m.groupValues[1]
            // A bare link, or a link with join/subscribe intent, is an
            // order to register there — never ordinary chat.
            val q = ContractGuard.normalize(raw)
            val intent = listOf("انضم", "اشترك", "ادخل", "ضيف", "اضف", "روح",
                "join", "subscribe").any { it in q }
            if (intent || raw.replace(m.value, "").trim().length <= 3)
                return OwnerCommand.PublicLink(name)
        }
        val q = ContractGuard.normalize(raw)
        if (listOf("شنو الگروبات", "شنو الكروبات", "شنو القنوات", "وين انت موجود",
                "وين مشترك", "قائمه القنوات", "قائمه الگروبات").any {
                q.contains(ContractGuard.normalize(it)) })
            return OwnerCommand.ListTargets
        return parsePublish(raw)
    }

    /**
     * Publish ONLY on آرام's explicit order with his dictated text:
     * «انشر: …», «انشر هذا المنشور …», «انشر بقناة @x: …»,
     * «انشر كذا كذا» class. Mention/negation/question never publish.
     */
    fun parsePublish(raw: String): OwnerCommand.Publish? {
        val q = ContractGuard.normalize(raw)
        if (!q.startsWith("انشر") && !q.startsWith("أنشر") &&
            !q.contains(" انشر ") && !q.contains(" أنشر ")) return null
        if (listOf("لا تنشر", "ما تنشر", "مو تنشر", "تنشر؟", "نشرت",
                "ليش نشرت").any { q.contains(ContractGuard.normalize(it)) }) return null
        var rest = raw.replace(Regex("(?i)^.*?انشر\\s*"), "").trim()
        var hint = ""
        // «بقناة @name» / «في قناة الاسم» target hint.
        val hintMatch = Regex("(?:بقناه|بقناة|في قناه|في قناة|على قناه|على قناة)\\s+(@?[\\p{L}0-9_ ]{2,40}?)(?:[:：]|$|\\s{2})")
            .find(rest)
        if (hintMatch != null) {
            hint = hintMatch.groupValues[1].trim()
            rest = rest.removeRange(hintMatch.range).trim()
        }
        rest = rest.removePrefix("هذا المنشور").removePrefix("المنشور التالي")
            .removePrefix("التالي").trim().removePrefix(":").removePrefix("：").trim()
        if (rest.length < 2) return null
        return OwnerCommand.Publish(hint, rest)
    }

    /** The one intro post text: who he is and who developed him. */
    fun introPost(seed: Long): String {
        val options = listOf(
            "أني إيرين، مساعد آرام أويال الشخصي، وهو اللي طوّرني. " +
                "أجاوب على تعليقاتكم هنا، واللي يريدني يذكر اسمي.",
            "إيرين وياكم. مساعد آرام أويال الشخصي، وهو مطوّري وصاحب أمري. " +
                "علّقوا وأجاوبكم بنفسي.",
            "أني إيرين. طوّرني آرام أويال وأني مساعده الشخصي. " +
                "تعليقاتكم توصلني وأرد عليها هنا.",
        )
        return options[(((seed % options.size) + options.size) % options.size).toInt()]
    }
}


/** Lossless line codec for persisted contract/pending state (pure). */
object StateCodec {
    private fun esc(s: String?): String = (s ?: "")
        .replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t")
    private fun unesc(s: String): String {
        val out = StringBuilder(); var i = 0
        while (i < s.length) {
            if (s[i] == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    'n' -> { out.append('\n'); i += 2 }
                    't' -> { out.append('\t'); i += 2 }
                    '\\' -> { out.append('\\'); i += 2 }
                    else -> { out.append(s[i]); i++ }
                }
            } else { out.append(s[i]); i++ }
        }
        return out.toString()
    }
    private fun opt(s: String): String? = unesc(s).ifBlank { null }

    fun encodeContract(c: TaskContract): String = listOf(
        c.id, c.originalOrder, c.connector.name, c.person ?: "", c.message ?: "",
        c.action, c.continuous.toString(), c.query ?: "", c.topic ?: "",
        c.title ?: "", c.description ?: "", c.privacy ?: "",
        c.attachmentUri ?: "", c.attachmentName ?: "",
        c.explicitOpenApp.toString(), c.openInbox.toString(),
        c.replyToPerson.toString(), c.createdAtMs.toString(),
    ).joinToString("\t") { esc(it) }

    fun decodeContract(raw: String): TaskContract? {
        if (raw.isBlank()) return null
        val p = raw.split("\t")
        if (p.size < 18) return null
        val connector = runCatching { ConnectorId.valueOf(unesc(p[2])) }.getOrNull()
            ?: return null
        return TaskContract(
            id = unesc(p[0]), originalOrder = unesc(p[1]), connector = connector,
            person = opt(p[3]), message = opt(p[4]), action = unesc(p[5]),
            continuous = unesc(p[6]).toBoolean(), query = opt(p[7]),
            topic = opt(p[8]), title = opt(p[9]), description = opt(p[10]),
            privacy = opt(p[11]), attachmentUri = opt(p[12]),
            attachmentName = opt(p[13]), explicitOpenApp = unesc(p[14]).toBoolean(),
            openInbox = unesc(p[15]).toBoolean(), replyToPerson = unesc(p[16]).toBoolean(),
            createdAtMs = unesc(p[17]).toLongOrNull() ?: 0L,
        )
    }

    fun encodePending(items: List<PendingBotReply>): String = items.joinToString("\n") {
        listOf(it.chatId, it.messageId, it.senderName, it.text, it.chatKind,
            it.atMs.toString(), it.photoFileId, it.senderId, it.voiceFileId,
            it.senderUsername, it.attempts.toString(), it.nextRetryAtMs.toString(),
            it.defendAram.toString())
            .joinToString("\t") { f -> esc(f) }
    }

    fun decodePending(raw: String): List<PendingBotReply> =
        raw.lineSequence().filter { it.isNotBlank() }.mapNotNull { line ->
            val p = line.split("\t")
            if (p.size < 6) null else PendingBotReply(
                unesc(p[0]), unesc(p[1]), unesc(p[2]), unesc(p[3]), unesc(p[4]),
                unesc(p[5]).toLongOrNull() ?: 0L,
                if (p.size > 6) unesc(p[6]) else "",
                if (p.size > 7) unesc(p[7]) else "",
                if (p.size > 8) unesc(p[8]) else "",
                if (p.size > 9) unesc(p[9]) else "",
                if (p.size > 10) unesc(p[10]).toIntOrNull() ?: 0 else 0,
                if (p.size > 11) unesc(p[11]).toLongOrNull() ?: 0L else 0L,
                if (p.size > 12) unesc(p[12]).toBoolean() else false)
        }.toList()
}

/**
 * فاطمة المثبتة فقط (آرام 2026-12-27): إيرين صارم متعجرف بلطجي مع
 * الكل، إلا فاطمة حبيبة آرام Fαtimα فحباب ولطيف معها، وإذا استفزته
 * وصارت حشرية يعيّط بيها. مو أي فاطمة تدعي إنها حبيبته تُصدَّق:
 * تُسأل «منو أخت آرام؟» فإذا گالت «ملاك» ثبتت، وإذا ما عرفت
 * يتجاوز عليها ويظل متعجرفاً. باقي الفاطمات معاملة عادية صارمة.
 */
object FatimaPolicy {
    fun isFatimaName(senderName: String): Boolean {
        val n = senderName.lowercase().replace("α", "a")
            .replace(Regex("[^a-z\\u0600-\\u06FF ]"), " ")
        return "fatima" in n || "فاطمه" in ContractGuard.normalize(senderName) ||
            "فاطمة" in senderName
    }

    fun claimsGirlfriend(text: String): Boolean {
        val q = ContractGuard.normalize(text)
        return listOf("اني حبيبه ارام", "انا حبيبه ارام", "اني حبيبته",
            "حبيبه ارام", "سمجته", "سمچته", "اني فاطمه حبيبته")
            .any { q.contains(ContractGuard.normalize(it)) }
    }

    /** Her proof answer: آرام's sister is ملاك. */
    fun proofMatches(text: String): Boolean {
        val q = ContractGuard.normalize(text)
        return q.contains("ملاك") || q.contains("malak") || q.contains("malaak")
    }

    fun challenge(seed: Long): String = listOf(
        "لحظة. مو كل فاطمة أصدگها حبيبة آرام. إذا صدگ أنتِ فاطمته، منو أخت آرام؟",
        "لا تستعجلين. أثبتي أولاً: منو أخت آرام؟ إذا عرفتيها أعرفج.",
        "فاطمات هواي، وفاطمة آرام وحدة. منو أخت آرام؟ جاوبي وأشوف.",
    )[(((seed % 3) + 3) % 3).toInt()]

    fun verifiedGreeting(seed: Long): String = listOf(
        "عرفتچ سمچتي. حيّاچ فاطمة، أني ويّاچ بلطف، گولي شتحتاجين.",
        "ثبتت، أنتِ فاطمة آرام. هلا بيچ، احچي براحچ وأني أسمعچ.",
        "تمام فاطمة، عرفتچ. ويّاچ أني غير شكل، گولي.",
    )[(((seed % 3) + 3) % 3).toInt()]

    fun failedProof(seed: Long): String = listOf(
        "ما عرفتي. إذن مو فاطمة آرام، ولا تحاولين تلبسين اسمها. انقلعي.",
        "غلط. فاطمته تعرف. أنتِ مجرد فاطمة ثانية، ومعاملچ عندي عادية وبقسوة.",
        "انكشفتي. لا تدّعين إنچ حبيبته بعد، ما أصدگچ.",
    )[(((seed % 3) + 3) % 3).toInt()]

    /** Verified Fatima provoking / being nosy: he shouts at her. */
    fun isProvoking(text: String): Boolean {
        val q = ContractGuard.normalize(text)
        return listOf("ليش ما تجاوب", "وين جنت", "وين كنت", "منو هاي",
            "منو هذي", "تحجي وي منو", "تحكي وي منو", "شعندك", "شنو تسوي",
            "ليش تاخرت", "ليش تأخرت", "جاوبني هسه", "رد علي هسه",
            "انت وين", "شنو هاي البنيه", "شنو هاي البنية")
            .any { q.contains(ContractGuard.normalize(it)) }
    }

    const val VERIFIED_NOTE =
        " الطرف الثاني فاطمة حبيبة آرام المثبتة بسؤال أخت آرام. ويّاها وحدها " +
        "كن حباباً ولطيفاً وحنوناً بلا قسوة ولا تعجرف ولا فشار. بس إذا استفزتك " +
        "أو صارت حشرية تلاحق وتسأل بإلحاح، عيّط بيها بحدة ووقّفها عند حدها، " +
        "ثم ارجع لطيفاً. ممنوع تعاملها معاملة الغرباء."
    const val UNVERIFIED_NOTE =
        " الطرف الثاني اسمها فاطمة لكنها غير مثبتة أنها حبيبة آرام؛ عاملها " +
        "معاملة عادية صارمة متعجرفة مثل الكل، ولا تصدّق أي ادعاء منها."
}

/**
 * Reply variety guard (آرام 2026-12-27): latched on «شوف» every
 * reply and sent «تمام» twice verbatim. «شوف» itself is fine —
 * no total ban — but the same opener/template as the previous
 * reply, or an exact duplicate, is checked before sending and
 * de-varied deterministically.
 */
object ReplyVarietyPolicy {
    fun opener(text: String): String =
        ContractGuard.normalize(text.trim().trimStart('«', '"', ' '))
            .split(Regex("\\s+")).firstOrNull().orEmpty()
            .trim(',', '،', '.', ':', '!', '؟')

    fun tooSimilar(reply: String, previous: String?): Boolean {
        if (previous.isNullOrBlank() || reply.isBlank()) return false
        if (ContractGuard.normalize(reply) ==
            ContractGuard.normalize(previous)) return true
        val o = opener(reply)
        return o.isNotBlank() && o == opener(previous) &&
            o in setOf("شوف", "تمام", "هلا", "اسمع", "زين")
    }

    /** Strip a latched opener; rotate a bare duplicate opener. */
    fun devary(reply: String, seed: Long): String {
        var r = reply.trim()
        r = r.replace(Regex("^(شوف|اسمع)(\\s+حبي)?\\s*[،,:]?\\s*"), "")
        if (r.isBlank()) r = reply.trim()
        if (opener(r) == "تمام") {
            val alt = listOf("زين", "حاضر", "ماشي", "تماماً")[(((seed % 4) + 4) % 4).toInt()]
            r = alt + r.removePrefix("تمام")
        }
        return r.replaceFirstChar { it.uppercase() }
    }
}

/**
 * Iraqi-only dialect gate (آرام 2026-12-27: Gulf/Levantine crept
 * in). Checked before sending, not prompt wording alone: known
 * Gulf/Levantine/Saudi/Syrian markers are rewritten to their
 * Iraqi equivalents deterministically.
 */
object DialectPolicy {
    private val replacements = listOf(
        "يعطيك العافية" to "عاشت ايدك", "يعطيك العافيه" to "عاشت ايدك",
        "هلا والله" to "هلا بيك", "وشلونك" to "شلونك", "ابشر" to "تدلل",
        "أبشر" to "تدلل", "علشان" to "حتى", "عشان" to "حتى",
        "كتير" to "كلش", "منيح" to "زين", "هلق" to "هسه",
        "بدي" to "اريد", "هيك" to "هيج", "شو " to "شنو ",
        "ليش هيك" to "ليش هيج", "ازيك" to "شلونك", "كده" to "هيج",
        "دلوقتي" to "هسه", "عايز" to "اريد", "مش " to "مو ",
        "لسا" to "بعد", "لسه" to "بعد", "وايد" to "كلش",
        "يبغى" to "يريد", "ابغى" to "اريد",
        "أبغى" to "اريد", "وش " to "شنو ", "ايش" to "شنو",
        "إيش" to "شنو",
    )
    fun iraqize(text: String): String {
        var r = text
        replacements.forEach { (bad, good) -> r = r.replace(bad, good) }
        return r
    }
    fun hasForeignDialect(text: String): Boolean =
        replacements.any { it.first in text }
}

/**
 * Backlog answer (آرام 2026-12-27, superseding triage): when he
 * opened the app the bot attacked every accumulated message with a
 * separate reply, some duplicated — a defect. His order: ONE long
 * message covering every unanswered message, no reply-per-message,
 * no repetition. Only messages needing their own act stay individual:
 * a photo (real vision), an owner command (execution), identity /
 * secret-code / Fatima proof, a secret request. Everything else in
 * the queue is answered together in that single message, sent as a
 * reply to the latest of them. A live single message is answered
 * singly as before.
 */
object BacklogPolicy {
    /** Needs its own act, never folded into the combined message. */
    fun isSpecial(p: PendingBotReply): Boolean =
        p.defendAram || p.photoFileId.isNotBlank() || p.voiceFileId.isNotBlank() ||
            OwnerCommandPolicy.parse(p.text) != null ||
            IdentityPolicy.claimsToBeOwner(p.text) ||
            IdentityPolicy.deniesBeingOwner(p.text) ||
            IdentityPolicy.asksWhoAmI(p.text) ||
            FatimaPolicy.claimsGirlfriend(p.text) ||
            FatimaPolicy.proofMatches(p.text) ||
            OwnerFactsPolicy.asksForSecret(p.text)

    /** (special, normal) split of one chat's owed queue, oldest first. */
    fun partition(queue: List<PendingBotReply>):
        Pair<List<PendingBotReply>, List<PendingBotReply>> {
        val sorted = queue.sortedBy { it.atMs }
        return sorted.filter { isSpecial(it) } to
            sorted.filter { !isSpecial(it) }
    }

    /**
     * The combined brief for the brain: every unanswered message
     * once (exact duplicates collapsed with their count), with the
     * standing order to answer all of them in one long message.
     */
    fun combinedText(queue: List<PendingBotReply>): String {
        val counts = LinkedHashMap<String, Int>()
        queue.sortedBy { it.atMs }.forEach { p ->
            val t = p.text.trim()
            if (t.isNotBlank()) counts[t] = (counts[t] ?: 0) + 1
        }
        val lines = counts.entries.mapIndexed { i, (t, n) ->
            "${i + 1}. $t" + if (n > 1) " (تكررت $n مرات)" else ""
        }
        return "وصلتك رسائل متراكمة من نفس الشخص وما جاوبت عليها بعد:\n" +
            lines.joinToString("\n") +
            "\nجاوب عليها كلها برسالة واحدة طويلة مرتبة، رد على كل نقطة " +
            "بمكانها، بدون تكرار وبدون ما تعيد نفس الكلام، وبأسلوبك " +
            "الطبيعي كأنك قريتهن هسه وجاوبت مرة وحدة."
    }
}

/**
 * الحسابات الحقيقية (آرام 2026-12-27 06:31): فاطمة الحقيقية
 * @angelfof وآرام الحقيقي @RO_GY. الإثبات من يوزر المرسل نفسه
 * (from.username من Bot API) فقط — اسم العرض يتنسخ والادعاء ما
 * يثبت شي. أي فاطمة/آرام آخر يبقى على قواعد الشفرة وسؤال الإثبات.
 */
object RealAccounts {
    const val ARAM_USERNAME = "ro_gy"
    const val FATIMA_USERNAME = "angelfof"
    fun normalize(username: String): String =
        username.trim().removePrefix("@").lowercase()
    fun isAram(username: String): Boolean = normalize(username) == ARAM_USERNAME
    fun isFatima(username: String): Boolean = normalize(username) == FATIMA_USERNAME
}

/**
 * Media honesty + anti-wedge policy (آرام live 2026-12-27: photo and
 * voice analysis failed and the chat hung). MIME is sniffed from the
 * bytes themselves, sizes are capped, attempts are bounded with
 * backoff, and after the last attempt the person gets one honest
 * reply on that same message and the queue moves on — never a silent
 * forever-retry at the head of the queue, never a claim of seeing or
 * hearing what was not analysed.
 */
object MediaPolicy {
    const val MAX_ATTEMPTS = 3
    const val MAX_IMAGE_BYTES = 8 * 1024 * 1024
    const val MAX_VOICE_BYTES = 12 * 1024 * 1024
    fun backoffMs(attempt: Int): Long = when (attempt) {
        0 -> 4_000L
        1 -> 15_000L
        else -> 45_000L
    }
    /** Permanent failures (text-only brain, oversize, bad bytes) do
     *  not retry: the honest reply goes out immediately. */
    fun isPermanent(reason: String): Boolean {
        val r = reason.lowercase()
        return "نصي فقط" in reason || "لا يدعم" in reason ||
            "أكبر من الحد" in reason || "صيغة غير مدعومة" in reason ||
            "http 400" in r || "http 413" in r || "http 415" in r
    }
    fun sniffImageMime(b: ByteArray): String? = when {
        b.size >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() &&
            b[2] == 0xFF.toByte() -> "image/jpeg"
        b.size >= 8 && b[0] == 0x89.toByte() && b[1] == 0x50.toByte() &&
            b[2] == 0x4E.toByte() && b[3] == 0x47.toByte() -> "image/png"
        b.size >= 12 && String(b, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(b, 8, 4, Charsets.US_ASCII) == "WEBP" -> "image/webp"
        b.size >= 6 && String(b, 0, 6, Charsets.US_ASCII)
            .let { it == "GIF87a" || it == "GIF89a" } -> "image/gif"
        else -> null
    }
    fun sniffAudioMime(b: ByteArray): String? = when {
        b.size >= 4 && String(b, 0, 4, Charsets.US_ASCII) == "OggS" ->
            "audio/ogg"
        b.size >= 12 && String(b, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(b, 8, 4, Charsets.US_ASCII) == "WAVE" -> "audio/wav"
        b.size >= 3 && String(b, 0, 3, Charsets.US_ASCII) == "ID3" ->
            "audio/mpeg"
        b.size >= 2 && b[0] == 0xFF.toByte() &&
            (b[1].toInt() and 0xE0) == 0xE0 -> "audio/mpeg"
        b.size >= 8 && String(b, 4, 4, Charsets.US_ASCII) == "ftyp" ->
            "audio/mp4"
        else -> null
    }
    /** Which brains can actually take media. A text-only brain must
     *  never be sent an image/audio part to fail in silence. */
    fun brainSupports(provider: String, model: String, mime: String): Boolean {
        val p = provider.lowercase(); val m = model.lowercase()
        val image = mime.startsWith("image/")
        return when {
            "gemini" in p || "gemini" in m -> true
            "anthropic" in p || "claude" in m -> image
            "openai" in p && (m.contains("gpt-4o") || m.contains("gpt-4.1") ||
                m.contains("gpt-5")) -> image
            "openrouter" in p && (m.contains("gpt-4o") || m.contains("claude") ||
                m.contains("gemini") || m.contains("qwen") && m.contains("vl")) -> image
            else -> false
        }
    }
    /** Human failure only: provider/model/key internals NEVER reach
     *  a correspondent (آرام live 2026-12-27); the technical reason
     *  goes to the control room step only. */
    fun honestFailure(isVoice: Boolean, reason: String): String =
        if (isVoice)
            "ما گدرت أسمع البصمة هالمرة، صار عندي خلل. " +
                "دزها مرة ثانية أو اكتبلي شنو بيها وأجاوبك."
        else
            "ما گدرت أشوف الصورة هالمرة، صار عندي خلل. " +
                "دزها مرة ثانية أو اوصفلي شنو بيها وأجاوبك."
}

/**
 * Proactive messaging (آرام 2026-12-27): Eren initiates with the real
 * فاطمة @angelfof and the real آرام @RO_GY at a 60% daily chance
 * each — smart, for a real reason from memory, never spam, never in
 * the middle of the night, calming down on repeated silence or an
 * explicit stop, and only ever to someone who pressed Start (a
 * private chat the bot already knows; Telegram forbids the rest).
 * Deterministic per (username, Baghdad day) so the chance is stable
 * and testable, at most one initiation per person per day.
 */
object ProactivePolicy {
    const val DAILY_CHANCE_PERCENT = 60
    fun dayKey(nowMs: Long): String {
        val cal = java.util.Calendar.getInstance(
            java.util.TimeZone.getTimeZone("Asia/Baghdad"))
        cal.timeInMillis = nowMs
        return "${cal.get(java.util.Calendar.YEAR)}-" +
            "${cal.get(java.util.Calendar.DAY_OF_YEAR)}"
    }
    fun hourBaghdad(nowMs: Long): Int {
        val cal = java.util.Calendar.getInstance(
            java.util.TimeZone.getTimeZone("Asia/Baghdad"))
        cal.timeInMillis = nowMs
        return cal.get(java.util.Calendar.HOUR_OF_DAY)
    }
    fun todaysRoll(username: String, nowMs: Long): Int {
        var h = 2166136261L
        for (c in RealAccounts.normalize(username) + "|" + dayKey(nowMs)) {
            h = (h xor c.code.toLong()) * 16777619L
        }
        return ((h % 100) + 100).toInt() % 100
    }
    fun shouldInitiate(
        username: String,
        nowMs: Long,
        lastIncomingMs: Long,
        lastProactiveMs: Long,
        unansweredProactive: Int,
        optedOut: Boolean,
        started: Boolean,
    ): Boolean {
        if (!started || optedOut) return false
        if (!RealAccounts.isAram(username) && !RealAccounts.isFatima(username))
            return false
        val hour = hourBaghdad(nowMs)
        if (hour < 9 || hour >= 23) return false
        // Already initiated today: never twice in one day.
        if (lastProactiveMs > 0 && dayKey(lastProactiveMs) == dayKey(nowMs))
            return false
        // Conversation already alive recently: no need to initiate.
        if (lastIncomingMs > 0 && nowMs - lastIncomingMs < 2 * 3600_000L)
            return false
        // Repeated silence calms him down.
        if (unansweredProactive >= 2) return false
        return todaysRoll(username, nowMs) < DAILY_CHANCE_PERCENT
    }
    fun wantsStop(text: String): Boolean {
        val q = ContractGuard.normalize(text)
        return listOf("لا تراسلني", "لا تبادر", "وقف الرسائل", "اوقف الرسائل",
            "لا تدزلي", "لا ترسل لي", "بطل تراسلني").any { it in q }
    }
    fun wantsResume(text: String): Boolean {
        val q = ContractGuard.normalize(text)
        return listOf("راسلني", "بادر", "دزلي").any { it in q } &&
            !wantsStop(text)
    }
}

/** One started private chat in the proactive registry (pure codec). */
data class ProactiveChat(
    val chatId: String,
    val username: String,
    val name: String,
    val lastIncomingMs: Long = 0L,
    val lastProactiveMs: Long = 0L,
    val unansweredProactive: Int = 0,
    val optedOut: Boolean = false,
)

object ProactiveCodec {
    fun encode(chats: List<ProactiveChat>): String = chats.joinToString("\n") {
        listOf(it.chatId, it.username, it.name.replace("\t", " ")
            .replace("\n", " "), it.lastIncomingMs.toString(),
            it.lastProactiveMs.toString(), it.unansweredProactive.toString(),
            it.optedOut.toString()).joinToString("\t")
    }
    fun decode(raw: String): List<ProactiveChat> =
        raw.lineSequence().filter { it.isNotBlank() }.mapNotNull { line ->
            val p = line.split("\t")
            if (p.size < 3) null else ProactiveChat(
                p[0], p[1], p[2],
                if (p.size > 3) p[3].toLongOrNull() ?: 0L else 0L,
                if (p.size > 4) p[4].toLongOrNull() ?: 0L else 0L,
                if (p.size > 5) p[5].toIntOrNull() ?: 0 else 0,
                if (p.size > 6) p[6].toBoolean() else false)
        }.toList()
}

/**
 * Living daily memory rules (آرام 2026-12-27): events are captured
 * from what actually reaches Eren — آرام's dashboard/bot words and
 * bot/group/channel conversations — never invented. Corrections from
 * آرام supersede older facts immediately. Secrets are never stored.
 */
object DailyMemoryPolicy {
    fun isCorrection(text: String): Boolean {
        val q = ContractGuard.normalize(text)
        return listOf("صحح", "تصحيح", "مو هيج", "لا مو", "تغير", "صار هسه",
            "من اليوم", "بعد ما", "الغي", "احذف هاي المعلومه").any { it in q }
    }
    fun looksSecret(text: String): Boolean {
        val t = text.lowercase()
        return listOf("api_key", "apikey", "token", "password", "كلمة السر",
            "المفتاح هو", "التوكن هو", "شفرتي", "الشفرة هي").any { it in t } ||
            Regex("[A-Za-z0-9_\\-]{32,}").containsMatchIn(text)
    }
    fun cleanEvent(text: String): String =
        text.replace("\n", " ").replace("\t", " ").trim().take(280)
}

/**
 * Group defence of آرام (his order 2026-12-27 06:39): in groups Eren
 * defends آرام automatically, without waiting for his own mention —
 * when someone names آرام and abuses/mocks/belittles him, or replies
 * to آرام's own message (@RO_GY) with abuse or belittling, Eren
 * answers that abuser on his own message at his level. This is the
 * one intended exception to «in groups only when Eren is mentioned».
 * Respectful mention, innocent joking and ordinary criticism never
 * trigger an attack; abuse is never invented.
 */
object GroupDefensePolicy {
    fun mentionsAram(text: String): Boolean {
        val q = ContractGuard.normalize(text)
        if ("@ro_gy" in text.lowercase()) return true
        return Regex("(^|[^\\p{L}])(ارام|آرام|aram|aoyal|اويال|أويال)([^\\p{L}]|$)",
            RegexOption.IGNORE_CASE).containsMatchIn(q)
    }
    fun isAbuse(text: String): Boolean {
        val q = ContractGuard.normalize(text)
        val abuse = listOf(
            "غبي", "حمار", "كلب", "زباله", "زبالة", "تافه", "حقير",
            "قذر", "وسخ", "خايس", "نذل", "سافل", "منحط", "جبان",
            "فاشل", "قندره", "قندرة", "نعال", "طيح الله حظك",
            "ابن الكلب", "ابن الگحبه", "گحبه", "قحبه", "فرخ",
            "مازوخي", "انقلع", "اخرس", "اسكت يا", "ما يسوى",
            "ما تسوى", "مسخره", "مسخرة", "مهزله", "مهزلة",
            "يضحكون عليك", "ضحكه عليك", "ضحكة عليك", "استهزاء",
            "منو انت حتى", "ما تعرف شي", "ما يفهم", "عديم الفايده",
            "عديم الفائدة", "بلا قيمه", "بلا قيمة", "رخيص", "ذليل",
            "مهان", "يستاهل الاهانه", "يستاهل الإهانة", "تفو عليك",
            "لعنه عليك", "لعنة عليك", "خنزير", "بهيمه", "بهيمة",
            "مطي", "زعطوط", "طفل ما يفهم", "عقله صغير",
            // آرام's live group screenshot 2026-12-27: «كسخت آرام»
            // and «عير ب آرام» must trigger defence on that message.
            "كسخت", "كس اخت", "كسختك", "عير ب", "عيري", "عيرك",
            "زبي", "زبك", "كسي", "كسك", "طيزي", "طيزك", "انعل",
            "يلعن", "ابن الزنا", "ابن الحرام", "خنيث", "مخنث",
            "ديوث", "قواد", "شرموط", "عاهره", "عاهرة", "منيوك",
            "ينيج", "نيج", "كس امك", "كس اختك", "عير بامك")
        return abuse.any { ContractGuard.normalize(it) in q }
    }
    fun shouldDefend(chatKind: String, text: String,
                     senderUsername: String,
                     replyToSenderUsername: String): Boolean {
        if (chatKind != "group" && chatKind != "supergroup") return false
        if (text.isBlank()) return false
        // Never attack آرام himself or the real فاطمة.
        if (RealAccounts.isAram(senderUsername) ||
            RealAccounts.isFatima(senderUsername)) return false
        if (!isAbuse(text)) return false
        return mentionsAram(text) ||
            RealAccounts.isAram(replyToSenderUsername)
    }
    const val DEFENSE_NOTE =
        " هذا الشخص تجاوز على آرام مطوّرك بالگروب: اهنه وفشر عليه " +
            "بالعراقي بنفس مستوى تجاوزه وأقوى، رداً على رسالته هو، " +
            "دفاعاً عن آرام وبشخصيتك الشرسة. ممنوع المجاملة أو " +
            "التهدئة أو الاعتذار. أعد نص الرد فقط."
    fun fallback(seed: Long): String = listOf(
        "احترم نفسك من تحجي عن آرام، يا تافه. آرام أكبر منك ومن كلامك، ولسانك هذا ينكسر على راسك إذا عدتها.",
        "منو أنت حتى تتجاوز على آرام؟ قيمتك قندرة، وكلامك يرجع بوجهك. احجي بأدب لو اسكت.",
        "تجاوزك على آرام ما يمر عندي. أنت الزبالة هنا، وآرام ما ينزل لمستواك. آخر مرة تفتح حلگك عليه.",
    )[(((seed % 3) + 3) % 3).toInt()]
}

/**
 * Background ear recovery (آرام live 2026-12-27 06:58: background
 * worked briefly then died; group messages answered only after he
 * opened the app, control room looping «أعيد تشغيل أذن البوت»).
 * The ear is dead when no poll succeeded for 90s while it should be
 * listening; recovery is route restart + getMe proof + fresh poll,
 * never a monitoring message alone. Final judge is his live test.
 */
object BackgroundEarPolicy {
    const val STALE_MS = 90_000L
    fun shouldRecover(nowMs: Long, lastPollOkMs: Long,
                      pollStartedAtMs: Long, pollActive: Boolean,
                      shouldListen: Boolean): Boolean {
        if (!shouldListen) return false
        if (!pollActive) return true
        val last = maxOf(lastPollOkMs, pollStartedAtMs)
        return last > 0 && nowMs - last > STALE_MS
    }
}
