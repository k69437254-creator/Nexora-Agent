package com.aram.nexora

/**
 * ORVÉA core: connectors, locked task contracts, intent routing and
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
    const val OTHER = "other"
    val all = setOf(MESSAGE, SEARCH, PLAY, PUBLISH, REPLY_COMMENTS, MANAGE_CHANNEL, OPEN, OTHER)
    fun normalize(raw: String?): String = when (raw?.trim()?.lowercase()) {
        "message", "send", "مراسلة" -> MESSAGE
        "search", "بحث" -> SEARCH
        "play", "تشغيل" -> PLAY
        "publish", "upload", "نشر", "رفع" -> PUBLISH
        "reply_comments", "reply-comments", "comments", "رد_تعليقات" -> REPLY_COMMENTS
        "manage_channel", "manage-channel", "channel", "إدارة_قناة" -> MANAGE_CHANNEL
        "open", "فتح" -> OPEN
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
    val title: String? = null,
    val description: String? = null,
    val privacy: String? = null,
    val attachmentUri: String? = null,
    val attachmentName: String? = null,
    val explicitOpenApp: Boolean = false,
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
        "كلم", "كلّم", "حاجي", "سولف وي", "سولف مع", "message", "send", "text",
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

    /** The general action class of an order, or null for pure selection/chat. */
    fun detectAction(text: String): String? {
        val t = text.lowercase()
        if (replyCommentPhrases.any { t.contains(it) }) return AgentAction.REPLY_COMMENTS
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
                Regex("(?:راسل|ارسل|أرسل|دز|ابعت|ابعث|كلم|حاجي)\\s+(?:ل|إلى|الى)?\\s*([^\\s،,]+(?:\\s+[^\\s،,]+)?)\\s+(?:وگول|وقول|وگله|تقول|[:：\"«])"),
                Regex("(?:راسل|ارسل|أرسل|دز|ابعت|ابعث|كلم|حاجي)\\s+(?:ل|إلى|الى)?\\s*([^\\s،,]+)"),
                Regex("(?:message|text|send to)\\s+([^\\s,]+)"),
            )
            for (p in personPatterns) {
                val m = p.find(text)?.groupValues?.get(1)?.trim()
                if (!m.isNullOrBlank()) {
                    val cleaned = m.removePrefix("ل").trim()
                    if (cleaned.isNotBlank() && ConnectorId.fromText(cleaned) == null &&
                        cleaned !in listOf("رسالة", "رساله", "message")) {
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
                    continuous = wantsContinuous(t),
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

    /** Connected may be shown only after a real in-app verification. */
    fun canShowConnected(appForegroundVerified: Boolean, accountScreenVerified: Boolean): Boolean =
        appForegroundVerified && accountScreenVerified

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

    /** A step may run only inside the contract's connector. */
    fun stepAllowed(contract: TaskContract, foregroundPackage: String?): Boolean =
        foregroundPackage == contract.connector.packageName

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
    const val NAME = "ORVÉA"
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

enum class Requirement { BRAIN_KEY, ACCESSIBILITY, VPN, YOUTUBE_LINK }

data class SetupState(
    val brainReady: Boolean = false,
    val accessibilityOn: Boolean = false,
    val vpnConfigured: Boolean = false,
    val youtubeLinked: Boolean = false,
) {
    val coreReady: Boolean get() = brainReady && accessibilityOn
}

/**
 * Requirement gate: nothing external opens before readiness. YouTube
 * search/play run inside the app and need neither the brain key, nor
 * accessibility, nor a linked channel. Channel work needs the link.
 * Telegram additionally needs its VPN configured before it may open.
 */
object RequirementGate {
    fun missingForConnect(connector: ConnectorId, setup: SetupState): List<Requirement> {
        val missing = mutableListOf<Requirement>()
        if (!setup.brainReady) missing.add(Requirement.BRAIN_KEY)
        when (connector) {
            ConnectorId.YOUTUBE -> if (!setup.youtubeLinked) missing.add(Requirement.YOUTUBE_LINK)
            else -> {
                if (!setup.accessibilityOn) missing.add(Requirement.ACCESSIBILITY)
                if (connector.blockedInIraq && !setup.vpnConfigured) missing.add(Requirement.VPN)
            }
        }
        return missing
    }

    fun missingForAction(contract: TaskContract, setup: SetupState): List<Requirement> {
        if (contract.connector == ConnectorId.YOUTUBE && !contract.explicitOpenApp) {
            return when (contract.action) {
                AgentAction.SEARCH, AgentAction.PLAY -> emptyList()
                AgentAction.MESSAGE -> emptyList() // refused honestly, nothing opens
                else -> if (setup.youtubeLinked) emptyList() else listOf(Requirement.YOUTUBE_LINK)
            }
        }
        val missing = mutableListOf<Requirement>()
        if (!setup.brainReady) missing.add(Requirement.BRAIN_KEY)
        if (!setup.accessibilityOn) missing.add(Requirement.ACCESSIBILITY)
        if (contract.connector.blockedInIraq && !setup.vpnConfigured) missing.add(Requirement.VPN)
        return missing
    }

    fun canOpenExternalApp(connector: ConnectorId, setup: SetupState): Boolean =
        missingForConnect(connector, setup).isEmpty()

    /** Short, professional setup copy — no technical instructions. */
    fun notice(missing: List<Requirement>): String = when (missing.firstOrNull()) {
        Requirement.BRAIN_KEY -> "أضف مفتاح العقل أولاً من الإعدادات."
        Requirement.ACCESSIBILITY -> "فعّل إمكانية الوصول أولاً من الإعدادات."
        Requirement.VPN -> "تيليغرام يحتاج VPN. اضبطه من الإعدادات."
        Requirement.YOUTUBE_LINK -> "اربط قناة يوتيوب أولاً من الإعدادات."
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

/**
 * Per-connector account-screen verification from multiple UI signals
 * (visible texts, content descriptions, view ids). Connected requires the
 * right foreground package AND at least two distinct account signals AND
 * no login/verification screen. One stray text is never enough.
 */
object AccountVerifier {
    private val loginSignals = listOf(
        "log in", "login", "sign in", "sign up", "create account", "تسجيل الدخول",
        "إنشاء حساب", "انشاء حساب", "enter your phone", "phone number", "رقم هاتفك",
        "رقم الهاتف", "verification code", "رمز التحقق", "forgot password",
        "نسيت كلمة", "continue as", "المتابعة باسم",
    )

    private fun signalsFor(connector: ConnectorId): List<List<String>> = when (connector) {
        ConnectorId.TELEGRAM -> listOf(
            listOf("telegram", "تيليغرام"),
            listOf("saved messages", "الرسائل المحفوظة", "new message", "رسالة جديدة",
                "contacts", "جهات الاتصال", "calls", "المكالمات", "settings", "الإعدادات"),
            listOf("search", "بحث", "chats", "المحادثات", "archived", "المؤرشفة"),
        )
        ConnectorId.WHATSAPP -> listOf(
            listOf("whatsapp", "واتساب"),
            listOf("chats", "المحادثات", "calls", "المكالمات", "communities", "المجتمعات",
                "updates", "التحديثات", "status", "الحالة"),
            listOf("search", "بحث", "new chat", "محادثة جديدة", "camera", "الكاميرا"),
        )
        ConnectorId.INSTAGRAM -> listOf(
            listOf("instagram", "إنستغرام", "انستغرام"),
            listOf("reels", "ريلز", "profile", "الملف الشخصي", "explore", "استكشاف",
                "messages", "الرسائل", "direct", "المباشر"),
            listOf("home", "الرئيسية", "search", "بحث", "create", "إنشاء", "انشاء",
                "notifications", "الإشعارات", "الاشعارات", "story", "قصة"),
        )
        ConnectorId.YOUTUBE -> listOf(
            listOf("youtube", "يوتيوب"),
            listOf("shorts", "subscriptions", "الاشتراكات", "library", "المكتبة",
                "history", "السجل", "you", "أنت", "انت"),
            listOf("home", "الرئيسية", "search", "بحث", "create", "إنشاء", "انشاء"),
        )
    }

    fun isLoginScreen(signals: List<String>): Boolean {
        val joined = signals.joinToString(" ").lowercase()
        return loginSignals.any { joined.contains(it) }
    }

    /** Distinct matched signal groups (0..3) for the connector. */
    fun matchedGroups(connector: ConnectorId, signals: List<String>): Int {
        val joined = signals.joinToString(" ").lowercase()
        return signalsFor(connector).count { group -> group.any { joined.contains(it) } }
    }

    fun verify(connector: ConnectorId, foregroundPackage: String?, signals: List<String>): Boolean {
        if (foregroundPackage != connector.packageName) return false
        if (signals.isEmpty()) return false
        if (isLoginScreen(signals)) return false
        return matchedGroups(connector, signals) >= 2
    }
}

/** Visible settings copy, kept short and professional. No developer setup
 * is ever asked of the user. */
object SettingsCopy {
    val sections = listOf("العقل", "إمكانية الوصول", "يوتيوب", "VPN تيليغرام")
    val fields = listOf(
        "مفتاح العقل", "حفظ", "اختبار", "إعدادات متقدمة", "نقطة الاتصال", "النموذج",
        "ربط قناة يوتيوب", "قطع الربط", "الخادم", "المنفذ", "المستخدم", "كلمة السر",
    )
    val allVisible: List<String> get() = sections + fields
}
