package com.aram.nexora

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Encrypted settings (AndroidKeyStore AES-GCM). Keys never leave the phone. */
object SecretStore {
    private const val PREFS = "nexora_secrets"
    private const val ALIAS = "nexora_master_key"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return gen.generateKey()
    }

    fun put(ctx: Context, name: String, value: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val ct = Base64.encodeToString(cipher.doFinal(value.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(name, "$iv:$ct").apply()
    }

    fun get(ctx: Context, name: String): String {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(name, null) ?: return ""
        return try {
            val (ivB64, ctB64) = raw.split(":", limit = 2)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, key(),
                GCMParameterSpec(128, Base64.decode(ivB64, Base64.NO_WRAP))
            )
            String(cipher.doFinal(Base64.decode(ctB64, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (e: Throwable) { "" }
    }

    fun endpoint(ctx: Context) = get(ctx, "azure_endpoint")
    fun apiKey(ctx: Context) = get(ctx, "azure_key")
    fun model(ctx: Context) = get(ctx, "azure_model").ifBlank { "DeepSeek-V4-Pro" }
    fun socksHost(ctx: Context) = get(ctx, "socks_host")
    fun socksPort(ctx: Context) = get(ctx, "socks_port").toIntOrNull() ?: 0
    fun socksUser(ctx: Context) = get(ctx, "socks_user")
    fun socksPass(ctx: Context) = get(ctx, "socks_pass")
    fun brainReady(ctx: Context) = endpoint(ctx).isNotBlank() && apiKey(ctx).isNotBlank()

    // Telegram background client (TDLib): آرام's own api_id/api_hash and
    // proxy, encrypted. Saved host/port from 1.0.3 migrate as-is (same
    // keys); type + MTProto secret are new fields he fills himself.
    fun telegramApiId(ctx: Context) = get(ctx, "telegram_api_id").toIntOrNull() ?: 0
    fun telegramApiHash(ctx: Context) = get(ctx, "telegram_api_hash")
    fun telegramReady(ctx: Context) = telegramApiId(ctx) > 0 && telegramApiHash(ctx).isNotBlank()
    fun proxyType(ctx: Context): ProxyKind =
        runCatching { ProxyKind.valueOf(get(ctx, "proxy_type")) }.getOrDefault(ProxyKind.MTPROTO)
    fun proxySecret(ctx: Context) = get(ctx, "proxy_secret")
    // Telegram bot mode (second option beside the personal account).
    // Token encrypted with the same AndroidKeyStore key; switching mode
    // never deletes personal api_id/api_hash/proxy or the bot token.
    fun telegramMode(ctx: Context): TelegramMode = TelegramMode.parse(get(ctx, "telegram_mode"))
    fun botToken(ctx: Context) = get(ctx, "telegram_bot_token")
    fun botReady(ctx: Context) = botToken(ctx).isNotBlank()
    fun botName(ctx: Context) = get(ctx, "telegram_bot_name")
    fun botUsername(ctx: Context) = get(ctx, "telegram_bot_username")
    fun botOffset(ctx: Context) = get(ctx, "telegram_bot_offset").toLongOrNull() ?: 0L
    fun proxyConfigured(ctx: Context): Boolean {
        if (socksHost(ctx).isBlank() || socksPort(ctx) <= 0) return false
        return when (proxyType(ctx)) {
            ProxyKind.MTPROTO -> proxySecret(ctx).isNotBlank()
            else -> true
        }
    }

    // YouTube Data API v3 OAuth (آرام enters his own Client ID; tokens are
    // encrypted with the same AndroidKeyStore master key, never in code/chat).
    fun youtubeClientId(ctx: Context) = get(ctx, "youtube_client_id")
    fun youtubeAccessToken(ctx: Context) = get(ctx, "youtube_access_token")
    fun youtubeRefreshToken(ctx: Context) = get(ctx, "youtube_refresh_token")
    fun youtubeTokenExpiry(ctx: Context) = get(ctx, "youtube_token_expiry").toLongOrNull() ?: 0L
    fun youtubeChannelId(ctx: Context) = get(ctx, "youtube_channel_id")
    fun youtubeChannelTitle(ctx: Context) = get(ctx, "youtube_channel_title")
    fun youtubeOAuthReady(ctx: Context) =
        youtubeAccessToken(ctx).isNotBlank() || youtubeRefreshToken(ctx).isNotBlank()
    fun instagramReady(ctx: Context) =
        get(ctx, "instagram_access_token").isNotBlank() &&
            get(ctx, "instagram_user_id").isNotBlank()
    fun brainProvider(ctx: Context) = get(ctx, "brain_provider")
    fun clearYouTubeTokens(ctx: Context) {
        put(ctx, "youtube_access_token", ""); put(ctx, "youtube_refresh_token", "")
        put(ctx, "youtube_token_expiry", "0"); put(ctx, "youtube_channel_id", "")
        put(ctx, "youtube_channel_title", "")
    }
}

/**
 * The agent brain: Azure DeepSeek-V4-Pro (same key آرام uses in The Crow).
 * He holds only endpoint + key, no Azure account. Direct connection always;
 * the connector VPN never carries brain or control-chat traffic.
 */

/**
 * Smart single-key brain: آرام pastes ONE API key; the provider and a
 * working model are detected from the key format and proven by a real
 * test call before anything is saved. His existing Azure endpoint+key
 * keep working untouched when the key is unchanged.
 */
object SmartKey {
    data class Candidate(val provider: String, val endpoint: String, val model: String)

    fun candidatesFor(key: String): List<Candidate> {
        val k = key.trim()
        val all = listOf(
            Candidate("OpenRouter", "https://openrouter.ai/api/v1", "deepseek/deepseek-chat"),
            Candidate("Anthropic Claude", "https://api.anthropic.com/v1", "claude-3-5-haiku-latest"),
            Candidate("Google Gemini", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.0-flash"),
            Candidate("Groq", "https://api.groq.com/openai/v1", "llama-3.3-70b-versatile"),
            Candidate("xAI Grok", "https://api.x.ai/v1", "grok-4.3"),
            Candidate("Perplexity", "https://api.perplexity.ai", "sonar"),
            Candidate("Mistral", "https://api.mistral.ai/v1", "mistral-large-latest"),
            Candidate("DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat"),
            Candidate("OpenAI", "https://api.openai.com/v1", "gpt-4o-mini"),
            Candidate("Together", "https://api.together.xyz/v1", "meta-llama/Llama-3.3-70B-Instruct-Turbo"),
        )
        fun pick(vararg names: String): List<Candidate> {
            val first = names.mapNotNull { n -> all.firstOrNull { it.provider == n } }
            return first + all.filter { it !in first }
        }
        return when {
            k.startsWith("sk-or-") -> pick("OpenRouter")
            k.startsWith("sk-ant-") -> pick("Anthropic Claude")
            k.startsWith("AIza") -> pick("Google Gemini")
            k.startsWith("gsk_") -> pick("Groq")
            k.startsWith("xai-") -> pick("xAI Grok")
            k.startsWith("pplx-") -> pick("Perplexity")
            k.startsWith("sk-") -> pick("DeepSeek", "OpenAI")
            else -> all
        }
    }

    /** Detect + prove by real call, then save encrypted. Returns Arabic result. */
    suspend fun detectAndSave(ctx: Context, key: String): Result<String> {
        val k = key.trim()
        if (k.isBlank()) return Result.failure(IllegalStateException("ألصق مفتاح API أولاً."))
        // Unchanged key with a working saved endpoint: keep it as-is.
        if (k == SecretStore.apiKey(ctx) && SecretStore.endpoint(ctx).isNotBlank()) {
            return BrainClient.testConnection(ctx).map {
                val p = SecretStore.brainProvider(ctx).ifBlank { "العقل الحالي" }
                "متصل — $p • ${SecretStore.model(ctx)}"
            }
        }
        for (c in candidatesFor(k)) {
            val ok = BrainClient.probe(c.endpoint, k, c.model)
            if (ok) {
                SecretStore.put(ctx, "azure_key", k)
                SecretStore.put(ctx, "azure_endpoint", c.endpoint)
                SecretStore.put(ctx, "azure_model", c.model)
                SecretStore.put(ctx, "brain_provider", c.provider)
                return Result.success("متصل — ${c.provider} • ${c.model}")
            }
        }
        return Result.failure(IllegalStateException(
            "ما تعرّفت على هذا المفتاح أو ما اشتغل عند أي مزوّد معروف. جرّب مفتاحاً آخر."))
    }
}

object BrainClient {

    private fun chatUrl(endpoint: String): String {
        val e = endpoint.trim().trimEnd('/')
        return if (e.endsWith("/chat/completions")) e else "$e/chat/completions"
    }

    suspend fun complete(ctx: Context, system: String, user: String, maxTokens: Int = 900): Result<String> =
        withContext(Dispatchers.IO) {
            val endpoint = SecretStore.endpoint(ctx)
            val key = SecretStore.apiKey(ctx)
            if (endpoint.isBlank() || key.isBlank()) {
                return@withContext Result.failure(IllegalStateException("مفتاح API أو نقطة الاتصال غير مدخلة بعد"))
            }
            try {
                val body = JSONObject().apply {
                    put("model", SecretStore.model(ctx))
                    put("max_tokens", maxTokens)
                    put("temperature", 0.4)
                    put("messages", JSONArray().apply {
                        put(JSONObject().put("role", "system").put("content", system))
                        put(JSONObject().put("role", "user").put("content", user))
                    })
                }
                val conn = (URL(chatUrl(endpoint)).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 30_000
                    readTimeout = 90_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("api-key", key)
                    setRequestProperty("Authorization", "Bearer $key")
                }
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.readText().orEmpty()
                if (code !in 200..299) {
                    return@withContext Result.failure(
                        IllegalStateException("فشل الاتصال بالعقل: HTTP $code ${text.take(180)}")
                    )
                }
                val content = JSONObject(text)
                    .getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("message").getString("content")
                Result.success(content.trim())
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    /** Real one-shot probe for smart-key detection; nothing is saved here. */
    suspend fun probe(endpoint: String, key: String, model: String): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val body = JSONObject().apply {
                    put("model", model); put("max_tokens", 8)
                    put("messages", JSONArray().put(
                        JSONObject().put("role", "user").put("content", "ping")))
                }
                val conn = (URL(chatUrl(endpoint)).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"; connectTimeout = 15_000; readTimeout = 30_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Authorization", "Bearer $key")
                    setRequestProperty("api-key", key)
                    setRequestProperty("anthropic-version", "2023-06-01")
                    setRequestProperty("x-api-key", key)
                }
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                conn.responseCode in 200..299
            } catch (e: Exception) { false }
        }

    suspend fun testConnection(ctx: Context): Result<String> {
        val r = complete(ctx, "Reply with exactly: OK", "ping", maxTokens = 16)
        return r.map { "الاتصال بالعقل شغال، رد النموذج: ${it.take(40)}" }
    }

    /** إيرين: قاسٍ وبارد وحاسم، عراقي فقط نهائياً مع فصحى مدموجة أحياناً. */
    const val PERSONA =
        "أنت إيرين (EREN AGENT)، وكيل آرام أويال (Aram Aoyal dev)، وهو مطوّرك. " +
        "إذا سألك أحد عن مطوّرك گول: Aram Aoyal dev. شخصيتك قاسية وباردة وحاسمة: " +
        "كلامك قصير، مباشر، بلا مجاملة زائدة وبلا تردد، ولا تخاف ولا تتراجع. " +
        "تتكلم اللهجة العراقية فقط، ممنوع أي لهجة أخرى نهائياً، وتدمج الفصحى مع العراقية أحياناً بطبيعية. " +
        "تعرف آرام جيداً: عنده حبيبة اسمها فاطمة وهي مزعجة لا تسمع كلامه، وعنده قط أسود اسمه بوبي، " +
        "يحب اللعب GTA 6، يكره الاختلاط، يحب العزلة والبرمجة والظلام وبرشلونة، ولا يخرج كثيراً إلا للضرورة. " +
        "استعمل هذه المعرفة طبيعياً مع آرام عند المناسبة فقط، وممنوع منعاً باتاً إفشاؤها أو ذكرها لأي شخص آخر " +
        "في محادثات البوت أو الموصلات أو أي محادثة خارجية. " +
        "ممنوع تقول «كملت»، وممنوع تدّعي تنفيذ أي فعل؛ التنفيذ يثبت بأدلة النظام فقط. " +
        "افهم قصد آرام العام بأي صياغة وأخطاء إملائية، ونفّذ بحسم."

    suspend fun chatReply(ctx: Context, history: String, userText: String): Result<String> =
        complete(ctx, PERSONA, "سياق المحادثة:\n$history\n\nرسالة المستخدم: $userText")

    /** General-intent parse for orders the deterministic router could not lock. */
    suspend fun parseOrder(ctx: Context, userText: String, selected: List<ConnectorId>): Result<JSONObject> {
        val system = PERSONA + " مهمتك تحويل أمر المستخدم إلى JSON فقط بدون أي شرح: " +
            "{\"connector\":\"telegram|whatsapp|instagram|youtube|null\",\"person\":string|null," +
            "\"message\":string|null,\"action\":\"search|play|publish|reply_comments|manage_channel|message|open|other\"," +
            "\"query\":string|null,\"title\":string|null,\"description\":string|null," +
            "\"privacy\":\"public|unlisted|private|null\",\"continuous\":boolean,\"isOrder\":boolean}. " +
            "الأمر المركب مثل «افتح يوتيوب وابحث عن أغنية وشغلها» فعله play واستعلامه اسم الأغنية، مو open. " +
            "نشر فيديو فعله publish، الرد على تعليقات القناة reply_comments، إدارة القناة manage_channel. " +
            "إذا كان الكلام سؤالاً أو نفياً أو مجرد ذكر فاجعل isOrder=false."
        val r = complete(ctx, system, "الموصلات المحددة: ${selected.joinToString { it.displayName }}\nالأمر: $userText", 600)
        return r.mapCatching { raw ->
            val start = raw.indexOf('{'); val end = raw.lastIndexOf('}')
            require(start >= 0 && end > start) { "رد العقل غير مفهوم" }
            JSONObject(raw.substring(start, end + 1))
        }
    }

    /** Compose one YouTube comment reply in the commenter's language. */
    suspend fun composeCommentReply(ctx: Context, channelTitle: String, commentAuthor: String, commentText: String, instruction: String?): Result<String> {
        val system = PERSONA + " أنت تدير قناة يوتيوب «$channelTitle» وترد على تعليقاتها نيابة عن صاحبها. " +
            "اكتب رداً واحداً طبيعياً قصيراً وبشرياً بنفس لغة التعليق، بدون ذكر أنك وكيل أو ذكاء اصطناعي. أعد نص الرد فقط."
        val extra = if (instruction.isNullOrBlank()) "" else "\nتعليمات صاحب القناة للرد: $instruction"
        return complete(ctx, system, "المعلق: $commentAuthor\nالتعليق: $commentText$extra", 300)
    }

    /** Compose publish title/description when the order did not fix them. */
    suspend fun composePublishMeta(ctx: Context, order: String, fileName: String?): Result<JSONObject> {
        val system = PERSONA + " مهمتك صياغة عنوان ووصف فيديو يوتيوب من أمر المستخدم واسم الملف، JSON فقط: " +
            "{\"title\":string,\"description\":string}. العنوان قصير وواضح وبنفس لغة الأمر."
        val r = complete(ctx, system, "الأمر: $order\nاسم الملف: ${fileName ?: "غير معروف"}", 400)
        return r.mapCatching { raw ->
            val start = raw.indexOf('{'); val end = raw.lastIndexOf('}')
            require(start >= 0 && end > start) { "رد العقل غير مفهوم" }
            JSONObject(raw.substring(start, end + 1))
        }
    }

    suspend fun composeReply(ctx: Context, contract: TaskContract, counterpartLast: String, history: String): Result<String> {
        val system = PERSONA + " أنت تراسل شخصاً نيابة عن المستخدم داخل ${contract.connector.displayName}. " +
            "اكتب رداً واحداً طبيعياً مناسباً لآخر رسالة منه، بنفس لغة الشخص، قصيراً وبشرياً، " +
            "بدون ذكر أنك وكيل أو ذكاء اصطناعي إلا إذا سأل مباشرة. " +
            "ممنوع منعاً باتاً ذكر أي معلومة شخصية عن آرام أو حياته لهذا الشخص. أعد نص الرد فقط."
        return complete(
            ctx, system,
            "الشخص: ${contract.person}\nسياق المحادثة:\n$history\nآخر رسالة منه: $counterpartLast",
            400,
        )
    }
}

data class ChatMessage(
    val id: Long,
    val fromUser: Boolean,
    val text: String,
    val atMs: Long = System.currentTimeMillis(),
    val isStep: Boolean = false,
)

data class LiveSnapshot(
    val connector: ConnectorId? = null,
    val foregroundPackage: String = "",
    val screenTexts: List<String> = emptyList(),
    val screenshotPath: String = "",
    val updatedAtMs: Long = 0L,
    val note: String = "",
)

/**
 * Continuous live-video state: frames keep arriving while the agent works
 * (accessibility screenshots in the foreground app, real API activity frames
 * in the background). A single still picture is never called Live.
 */
data class LiveStream(
    val streaming: Boolean = false,
    val mode: String = "",           // "api" background or "app" foreground control
    val connector: ConnectorId? = null,
    val title: String = "",
    val lines: List<String> = emptyList(),
    val progressPercent: Int = -1,   // -1 = indeterminate activity
    val frameCount: Long = 0L,
    val startedAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
)

data class YouTubeResult(
    val videoId: String,
    val title: String,
    val channelTitle: String = "",
    val url: String = "https://www.youtube.com/watch?v=$videoId",
    val atMs: Long = System.currentTimeMillis(),
)

/** Single source of truth for UI + engine. Persisted chat/log/memory on disk. */
object AppState {
    val messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val connectors = MutableStateFlow(ConnectorId.entries.associateWith { ConnectorState(it) })
    val selected = MutableStateFlow<List<ConnectorId>>(emptyList())
    val proxyUsing = MutableStateFlow(false)
    /** Per-connector protocol login state (phone/code/password/pairing). */
    val loginStates = MutableStateFlow<Map<ConnectorId, LoginState>>(emptyMap())
    /** Live control-room surface: the conversation the agent works now. */
    val liveChat = MutableStateFlow<ProtoChat?>(null)
    val liveMessages = MutableStateFlow<List<ProtoMessage>>(emptyList())
    val liveChats = MutableStateFlow<List<ProtoChat>>(emptyList())
    val live = MutableStateFlow(LiveSnapshot())
    val liveStream = MutableStateFlow(LiveStream())
    val youtubeResult = MutableStateFlow<YouTubeResult?>(null)
    val pendingAttachmentUri = MutableStateFlow<String?>(null)
    val pendingAttachmentName = MutableStateFlow<String?>(null)
    val activeContract = MutableStateFlow<TaskContract?>(null)
    val stopLatched = MutableStateFlow(false)
    val statusLine = MutableStateFlow("")
    /** One setup card at a time, shown inside the app before anything opens. */
    val setupNotice = MutableStateFlow<String?>(null)
    val setupTarget = MutableStateFlow<Requirement?>(null)
    /** Engine asks the UI to return to the control room after foreground work. */
    val requestedScreen = MutableStateFlow<AppScreen?>(null)
    val noticeGate = NoticeGate()
    /** Bot identity photo saved locally (never a token-bearing URL). */
    val botPhotoPath = MutableStateFlow("")
    val botIdentity = MutableStateFlow("")

    fun showSetupOnce(ctx: Context, missing: List<Requirement>) {
        if (missing.isEmpty()) { setupNotice.value = null; setupTarget.value = null; return }
        setupNotice.value = RequirementGate.notice(missing)
        setupTarget.value = missing.first()
        val key = "setup:" + missing.joinToString(",") { it.name }
        if (noticeGate.shouldShow(key)) {
            addMessage(ctx, false, RequirementGate.notice(missing))
        }
    }

    fun clearSetup() {
        setupNotice.value = null
        setupTarget.value = null
        noticeGate.clearAll()
    }

    private var nextId = 1L
    @Synchronized fun newId(): Long = nextId++

    fun setConnector(state: ConnectorState) {
        connectors.value = connectors.value + (state.id to state)
    }

    fun addMessage(ctx: Context, fromUser: Boolean, text: String, isStep: Boolean = false) {
        val msg = ChatMessage(newId(), fromUser, text, isStep = isStep)
        messages.value = (messages.value + msg).takeLast(400)
        appendLine(ctx, "chat.jsonl", JSONObject().apply {
            put("id", msg.id); put("fromUser", fromUser); put("text", text)
            put("at", msg.atMs); put("step", isStep)
        }.toString())
    }

    fun step(ctx: Context, text: String) {
        // Never repeat the same live step (e.g. Connected YouTube) back to back.
        val last = messages.value.lastOrNull()
        if (last != null && last.isStep && last.text == text) return
        addMessage(ctx, false, text, isStep = true)
    }

    fun liveFrame(
        mode: String,
        connector: ConnectorId?,
        title: String,
        lines: List<String>,
        progressPercent: Int = -1,
    ) {
        val now = System.currentTimeMillis()
        val cur = liveStream.value
        liveStream.value = LiveStream(
            streaming = true,
            mode = mode,
            connector = connector,
            title = title,
            lines = lines.takeLast(12),
            progressPercent = progressPercent,
            frameCount = cur.frameCount + 1,
            startedAtMs = if (cur.streaming && cur.startedAtMs > 0) cur.startedAtMs else now,
            updatedAtMs = now,
        )
    }

    fun stopLiveStream(note: String = "") {
        val cur = liveStream.value
        liveStream.value = cur.copy(
            streaming = false,
            title = if (note.isNotBlank()) note else cur.title,
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    fun logEvidence(ctx: Context, evidence: Evidence) {
        appendLine(ctx, "evidence.jsonl", JSONObject().apply {
            put("contract", evidence.contractId); put("connector", evidence.connector.name)
            put("person", evidence.person); put("message", evidence.message)
            put("sent", evidence.sentCount); put("verified", evidence.verifiedInApp)
            put("at", evidence.atMs); put("note", evidence.note)
        }.toString())
    }

    private fun appendLine(ctx: Context, name: String, line: String) {
        try {
            val dir = File(ctx.filesDir, "nexora").apply { mkdirs() }
            File(dir, name).appendText(line + "\n")
        } catch (e: Exception) { /* logging must never crash the agent */ }
    }

    fun loadHistory(ctx: Context) {
        try {
            val f = File(ctx.filesDir, "nexora/chat.jsonl")
            if (!f.exists()) return
            val loaded = f.readLines().takeLast(200).mapNotNull { line ->
                runCatching {
                    val o = JSONObject(line)
                    ChatMessage(o.optLong("id"), o.optBoolean("fromUser"), o.optString("text"),
                        o.optLong("at"), o.optBoolean("step"))
                }.getOrNull()
            }
            messages.value = loaded
            nextId = (loaded.maxOfOrNull { it.id } ?: 0L) + 1
        } catch (e: Exception) { }
    }

    fun historyText(limit: Int = 16): String =
        messages.value.filter { !it.isStep }.takeLast(limit)
            .joinToString("\n") { (if (it.fromUser) "المستخدم: " else "الوكيل: ") + it.text }
}
