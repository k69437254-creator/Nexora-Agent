package com.aram.nexora

import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Instagram via Meta's official Graph API (Instagram messaging for a
 * professional account linked to a Facebook Page). No launching the
 * Instagram app, no WebView session, no password handling.
 *
 * Honest limit: Meta requires a developer app (App ID) with the
 * instagram_manage_messages permission approved by App Review before
 * any user can link. Until the developer activates that, the link
 * button says so in one line — never a fake Connected.
 */
object InstagramDeveloperConfig {
    const val APP_ID = ""
    val isActive: Boolean get() = APP_ID.isNotBlank()
}

object InstagramOAuth {
    const val REDIRECT_URI = "com.aram.nexora://oauth2redirect?type=instagram"
    fun beginAuth(ctx: Context): Result<Intent> {
        if (!InstagramDeveloperConfig.isActive) {
            return Result.failure(IllegalStateException(
                "ربط إنستغرام يحتاج تفعيل خدمة الربط من المطوّر أولاً (موافقة Meta). " +
                    "من تتفعّل، الربط يصير بضغطة واحدة من هنا."))
        }
        val url = Uri.parse("https://www.facebook.com/v21.0/dialog/oauth").buildUpon()
            .appendQueryParameter("client_id", InstagramDeveloperConfig.APP_ID)
            .appendQueryParameter("redirect_uri", REDIRECT_URI)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("scope",
                "instagram_basic,instagram_manage_messages,pages_show_list,pages_manage_metadata")
            .build()
        return Result.success(Intent(Intent.ACTION_VIEW, url)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

class InstagramProtocolClient(private val ctx: Context) : ChatProtocolClient {
    override val connector = ConnectorId.INSTAGRAM
    private val bus = ProtoEventBus()
    override val events = bus.events
    private var state = LoginState()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pollJob: Job? = null
    private val seen = HashSet<String>()

    override fun loginState(): LoginState = state

    private fun setState(s: LoginState) {
        state = s
        bus.emit(ProtoEvent.LoginChanged(s))
    }

    private fun token() = SecretStore.get(ctx, "instagram_access_token")
    private fun igId() = SecretStore.get(ctx, "instagram_user_id")

    private suspend fun graph(path: String, post: JSONObject? = null): Result<JSONObject> =
        withContext(Dispatchers.IO) {
            try {
                val sep = if (path.contains("?")) "&" else "?"
                val url = "https://graph.facebook.com/v21.0/$path${sep}access_token=" +
                    URLEncoder.encode(token(), "UTF-8")
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = if (post == null) "GET" else "POST"
                    connectTimeout = 20_000; readTimeout = 30_000
                    if (post != null) {
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json")
                    }
                }
                if (post != null) conn.outputStream.use {
                    it.write(post.toString().toByteArray(Charsets.UTF_8))
                }
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.readText().orEmpty()
                if (code !in 200..299) {
                    val msg = runCatching {
                        JSONObject(text).getJSONObject("error").optString("message")
                    }.getOrDefault("HTTP $code")
                    Result.failure(IllegalStateException(msg))
                } else Result.success(JSONObject(text))
            } catch (e: Exception) { Result.failure(e) }
        }

    override suspend fun start(): LoginState {
        if (token().isBlank() || igId().isBlank()) {
            setState(LoginState(LoginStage.NEEDS_SETUP,
                if (InstagramDeveloperConfig.isActive)
                    "اربط حساب إنستغرام بضغطة واحدة من الإعدادات."
                else "ربط إنستغرام يحتاج تفعيل خدمة الربط من المطوّر أولاً (موافقة Meta)."))
            return state
        }
        val me = graph("${igId()}?fields=username,name")
        me.onSuccess { json ->
            val username = json.optString("username")
            SecretStore.put(ctx, "instagram_username", username)
            setState(LoginState(LoginStage.READY,
                "متصل بحسابك @$username", "@$username"))
            startPolling()
        }.onFailure {
            setState(LoginState(LoginStage.FAILED,
                "فشل التحقق من حساب إنستغرام: ${it.message}"))
        }
        return state
    }

    private fun startPolling() {
        if (pollJob?.isActive == true) return
        pollJob = scope.launch {
            while (true) {
                delay(20_000)
                val chats = chats().getOrNull() ?: continue
                for (chat in chats.take(10)) {
                    val msgs = history(chat.id, 5).getOrNull() ?: continue
                    for (m in msgs) {
                        if (!m.outgoing && seen.add(m.id)) {
                            bus.emit(ProtoEvent.MessageArrived(m))
                            ErenNotifier.notify(ctx, "رسالة إنستغرام جديدة",
                                "${chat.title}: ${m.text.take(90)}")
                        }
                    }
                }
            }
        }
    }

    override suspend fun submitPhone(phone: String): Result<Unit> =
        Result.failure(IllegalStateException("إنستغرام يُربط بضغطة واحدة من الإعدادات."))
    override suspend fun submitCode(code: String): Result<Unit> = submitPhone(code)
    override suspend fun submitPassword(password: String): Result<Unit> = submitPhone(password)

    override suspend fun chats(limit: Int): Result<List<ProtoChat>> {
        if (state.stage != LoginStage.READY) return Result.failure(
            IllegalStateException(state.detail.ifBlank { "إنستغرام غير مربوط بعد." }))
        return graph("${igId()}/conversations?platform=instagram" +
            "&fields=participants{id,username},updated_time&limit=$limit").map { json ->
            val data = json.optJSONArray("data")
            val out = mutableListOf<ProtoChat>()
            if (data != null) for (i in 0 until data.length()) {
                val conv = data.getJSONObject(i)
                val parts = conv.optJSONObject("participants")?.optJSONArray("data")
                var title = "محادثة إنستغرام"; var username = ""
                if (parts != null) for (j in 0 until parts.length()) {
                    val p = parts.getJSONObject(j)
                    if (p.optString("id") != igId()) {
                        username = p.optString("username")
                        title = if (username.isNotBlank()) "@$username" else title
                    }
                }
                out += ProtoChat(conv.optString("id"), title, username, true)
            }
            out
        }
    }

    override suspend fun searchChats(query: String): Result<List<ProtoChat>> =
        chats().map { list ->
            val q = query.removePrefix("@").lowercase()
            list.filter { it.title.lowercase().contains(q) ||
                it.username.lowercase().contains(q) }
        }

    override suspend fun history(chatId: String, limit: Int): Result<List<ProtoMessage>> =
        graph("$chatId/messages?fields=id,created_time,from{id,username},message&limit=$limit")
            .map { json ->
                val data = json.optJSONArray("data")
                val out = mutableListOf<ProtoMessage>()
                if (data != null) for (i in 0 until data.length()) {
                    val m = data.getJSONObject(i)
                    val from = m.optJSONObject("from")
                    out += ProtoMessage(
                        id = m.optString("id"), chatId = chatId,
                        outgoing = from?.optString("id") == igId(),
                        text = m.optString("message"),
                        atMs = runCatching {
                            java.time.Instant.parse(m.optString("created_time")).toEpochMilli()
                        }.getOrDefault(0L),
                        senderName = from?.optString("username").orEmpty(),
                    )
                }
                out.sortedBy { it.atMs }
            }

    /** Send via Graph API; recipient is the conversation's other participant. */
    override suspend fun sendText(chatId: String, text: String): Result<String> {
        if (state.stage != LoginStage.READY) return Result.failure(
            IllegalStateException("إنستغرام غير مربوط. لم أرسل شيئاً."))
        val conv = graph("$chatId?fields=participants{id,username}").getOrElse {
            return Result.failure(it)
        }
        val parts = conv.optJSONObject("participants")?.optJSONArray("data")
        var recipient = ""
        if (parts != null) for (j in 0 until parts.length()) {
            val p = parts.getJSONObject(j)
            if (p.optString("id") != igId()) recipient = p.optString("id")
        }
        if (recipient.isBlank()) return Result.failure(
            IllegalStateException("ما لقيت الطرف الثاني بالمحادثة. لم أرسل شيئاً."))
        val body = JSONObject().apply {
            put("recipient", JSONObject().put("id", recipient))
            put("message", JSONObject().put("text", text))
        }
        return graph("${igId()}/messages", body).map { json ->
            val id = json.optString("message_id").ifBlank { json.optString("id") }
            if (id.isBlank()) throw IllegalStateException("ما وصل معرف رسالة من إنستغرام.")
            bus.emit(ProtoEvent.MessageSent(chatId, id, System.currentTimeMillis()))
            id
        }
    }

    override fun stop() { pollJob?.cancel(); pollJob = null }
}
