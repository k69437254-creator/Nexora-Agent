package com.aram.nexora

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Official YouTube Data API v3 connector — background-first.
 *
 * آرام's correction (2026-12-26): the agent must work by itself (manage his
 * channel, publish videos, reply to comments) without dragging him into the
 * YouTube app. So YouTube work runs here, over Google's official API with
 * آرام's own OAuth grant, and the Live screen streams the agent's own work
 * surface (channel data, steps, progress) — never a capture of his phone.
 *
 * OAuth: Authorization Code + PKCE (S256) in the system browser, redirect
 * back into the app via its own scheme. آرام enters his Google OAuth
 * Client ID himself in Settings; no secret exists in code or chat. Tokens
 * are stored encrypted (AndroidKeyStore) via SecretStore.
 */
/**
 * Developer-side YouTube link configuration. This is filled by the
 * developer when the link service is activated; the user is never asked
 * for it. Empty means the link service is not active yet — the app says
 * so in one short line and search/play keep working without a link.
 */
object YouTubeDeveloperConfig {
    const val CLIENT_ID = ""
    val isActive: Boolean get() = CLIENT_ID.isNotBlank()
}

object YouTubeOAuth {
    const val REDIRECT_URI = "com.aram.nexora://oauth2redirect"

    /** Developer config first; a previously stored value keeps working silently. */
    fun effectiveClientId(ctx: Context): String =
        YouTubeDeveloperConfig.CLIENT_ID.ifBlank { SecretStore.youtubeClientId(ctx) }

    fun linkServiceActive(ctx: Context): Boolean = effectiveClientId(ctx).isNotBlank()
    private const val AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth"
    private const val TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"
    // Least scopes for the requested work: upload + read/write channel data
    // and comments (force-ssl is Google's read/write scope for comments).
    val SCOPES = listOf(
        "https://www.googleapis.com/auth/youtube.upload",
        "https://www.googleapis.com/auth/youtube.force-ssl",
    )

    private fun randomToken(bytes: Int = 32): String {
        val buf = ByteArray(bytes)
        SecureRandom().nextBytes(buf)
        return Base64.encodeToString(buf, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    fun codeChallenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    /** Build the authorization URL and persist verifier+state for the return. */
    fun beginAuth(ctx: Context): Result<Intent> {
        val clientId = effectiveClientId(ctx)
        if (clientId.isBlank()) {
            return Result.failure(IllegalStateException("خدمة ربط يوتيوب غير مفعّلة بعد."))
        }
        val verifier = randomToken(48)
        val state = randomToken(24)
        SecretStore.put(ctx, "youtube_pkce_verifier", verifier)
        SecretStore.put(ctx, "youtube_oauth_state", state)
        val url = Uri.parse(AUTH_ENDPOINT).buildUpon()
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("redirect_uri", REDIRECT_URI)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("scope", SCOPES.joinToString(" "))
            .appendQueryParameter("code_challenge", codeChallenge(verifier))
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("state", state)
            .appendQueryParameter("access_type", "offline")
            .appendQueryParameter("prompt", "consent")
            .build()
        return Result.success(Intent(Intent.ACTION_VIEW, url)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun formEncode(params: Map<String, String>): ByteArray =
        params.entries.joinToString("&") {
            URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8")
        }.toByteArray(Charsets.UTF_8)

    private suspend fun tokenRequest(params: Map<String, String>): Result<JSONObject> =
        withContext(Dispatchers.IO) {
            try {
                val conn = (URL(TOKEN_ENDPOINT).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 30_000
                    readTimeout = 60_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                }
                conn.outputStream.use { it.write(formEncode(params)) }
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.readText().orEmpty()
                if (code !in 200..299) {
                    Result.failure(IllegalStateException(
                        "تعذر إتمام الربط (HTTP $code)."))
                } else Result.success(JSONObject(text))
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    private fun storeTokens(ctx: Context, json: JSONObject) {
        json.optString("access_token").takeIf { it.isNotBlank() }?.let {
            SecretStore.put(ctx, "youtube_access_token", it)
        }
        json.optString("refresh_token").takeIf { it.isNotBlank() }?.let {
            SecretStore.put(ctx, "youtube_refresh_token", it)
        }
        val expiresIn = json.optLong("expires_in", 3600L)
        SecretStore.put(ctx, "youtube_token_expiry",
            (System.currentTimeMillis() + (expiresIn - 60) * 1000).toString())
    }

    /** Handle the redirect back into EREN AGENT: verify state, exchange the code. */
    suspend fun handleRedirect(ctx: Context, uri: Uri): Result<String> {
        val error = uri.getQueryParameter("error")
        if (!error.isNullOrBlank()) {
            return Result.failure(IllegalStateException("أُلغي الربط."))
        }
        val code = uri.getQueryParameter("code")
            ?: return Result.failure(IllegalStateException("تعذر إتمام الربط."))
        val expectedState = SecretStore.get(ctx, "youtube_oauth_state")
        val state = uri.getQueryParameter("state")
        if (expectedState.isNotBlank() && state != expectedState) {
            return Result.failure(IllegalStateException(
                "تعذر إتمام الربط بأمان."))
        }
        val verifier = SecretStore.get(ctx, "youtube_pkce_verifier")
        if (verifier.isBlank()) {
            return Result.failure(IllegalStateException(
                "تعذر إتمام الربط، حاول مرة أخرى."))
        }
        val token = tokenRequest(mapOf(
            "client_id" to effectiveClientId(ctx),
            "code" to code,
            "code_verifier" to verifier,
            "grant_type" to "authorization_code",
            "redirect_uri" to REDIRECT_URI,
        )).getOrElse { return Result.failure(it) }
        storeTokens(ctx, token)
        SecretStore.put(ctx, "youtube_pkce_verifier", "")
        SecretStore.put(ctx, "youtube_oauth_state", "")
        // Prove the grant on آرام's real channel before claiming Connected.
        val channel = YouTubeApi.myChannel(ctx).getOrElse {
            return Result.failure(IllegalStateException(
                "ما ثبت ربط قناتك: ${it.message}"))
        }
        return Result.success("ارتبطت قناتك فعلاً: ${channel.title} (${channel.id})")
    }

    /** A valid access token, refreshing over HTTPS when expired. */
    suspend fun accessToken(ctx: Context): Result<String> {
        val current = SecretStore.youtubeAccessToken(ctx)
        if (current.isNotBlank() &&
            System.currentTimeMillis() < SecretStore.youtubeTokenExpiry(ctx)) {
            return Result.success(current)
        }
        val refresh = SecretStore.youtubeRefreshToken(ctx)
        if (refresh.isBlank()) {
            return Result.failure(IllegalStateException("قناة يوتيوب غير مربوطة بعد."))
        }
        val token = tokenRequest(mapOf(
            "client_id" to effectiveClientId(ctx),
            "refresh_token" to refresh,
            "grant_type" to "refresh_token",
        )).getOrElse { return Result.failure(it) }
        storeTokens(ctx, token)
        val fresh = SecretStore.youtubeAccessToken(ctx)
        return if (fresh.isNotBlank()) Result.success(fresh)
        else Result.failure(IllegalStateException("تعذر تجديد ربط يوتيوب."))
    }
}

data class YtChannel(
    val id: String,
    val title: String,
    val description: String = "",
    val subscriberCount: String = "",
    val videoCount: String = "",
    val uploadsPlaylistId: String = "",
)

data class YtVideo(val id: String, val title: String, val channelTitle: String = "")

data class YtComment(
    val threadId: String,
    val commentId: String,
    val author: String,
    val authorChannelId: String,
    val text: String,
    val videoId: String = "",
    val alreadyRepliedByOwner: Boolean = false,
)

object YouTubeApi {
    private const val BASE = "https://www.googleapis.com/youtube/v3"
    private const val UPLOAD_BASE = "https://www.googleapis.com/upload/youtube/v3"

    private fun enc(v: String) = URLEncoder.encode(v, "UTF-8")

    private suspend fun request(
        ctx: Context,
        method: String,
        url: String,
        jsonBody: JSONObject? = null,
    ): Result<JSONObject> = withContext(Dispatchers.IO) {
        val token = YouTubeOAuth.accessToken(ctx).getOrElse {
            return@withContext Result.failure(it)
        }
        try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 30_000
                readTimeout = 90_000
                setRequestProperty("Authorization", "Bearer $token")
                if (jsonBody != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }
            }
            if (jsonBody != null) {
                conn.outputStream.use { it.write(jsonBody.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
            if (code !in 200..299) {
                val reason = runCatching {
                    JSONObject(text).optJSONObject("error")?.optString("message")
                }.getOrNull().orEmpty()
                Result.failure(IllegalStateException(
                    "تعذر تنفيذ الطلب (HTTP $code). ${reason.take(120)}"))
            } else if (text.isBlank()) {
                Result.success(JSONObject())
            } else {
                Result.success(JSONObject(text))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun myChannel(ctx: Context): Result<YtChannel> {
        val json = request(ctx, "GET",
            "$BASE/channels?part=snippet,statistics,contentDetails&mine=true")
            .getOrElse { return Result.failure(it) }
        val item = json.optJSONArray("items")?.optJSONObject(0)
            ?: return Result.failure(IllegalStateException(
                "هذا الحساب ما عنده قناة يوتيوب."))
        val snippet = item.optJSONObject("snippet") ?: JSONObject()
        val stats = item.optJSONObject("statistics") ?: JSONObject()
        val uploads = item.optJSONObject("contentDetails")
            ?.optJSONObject("relatedPlaylists")?.optString("uploads").orEmpty()
        val channel = YtChannel(
            id = item.optString("id"),
            title = snippet.optString("title"),
            description = snippet.optString("description"),
            subscriberCount = stats.optString("subscriberCount"),
            videoCount = stats.optString("videoCount"),
            uploadsPlaylistId = uploads,
        )
        SecretStore.put(ctx, "youtube_channel_id", channel.id)
        SecretStore.put(ctx, "youtube_channel_title", channel.title)
        return Result.success(channel)
    }

    suspend fun searchVideos(ctx: Context, query: String, maxResults: Int = 5): Result<List<YtVideo>> {
        val json = request(ctx, "GET",
            "$BASE/search?part=snippet&type=video&maxResults=$maxResults&q=${enc(query)}")
            .getOrElse { return Result.failure(it) }
        val items = json.optJSONArray("items") ?: JSONArray()
        val out = mutableListOf<YtVideo>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val id = item.optJSONObject("id")?.optString("videoId").orEmpty()
            if (id.isBlank()) continue
            val snippet = item.optJSONObject("snippet") ?: JSONObject()
            out.add(YtVideo(id, snippet.optString("title"), snippet.optString("channelTitle")))
        }
        return Result.success(out)
    }

    /**
     * Search without a linked channel: reads YouTube's public results page
     * and parses real video ids/titles. Playback uses the official embedded
     * player inside the app. No account session is involved.
     */
    suspend fun publicSearch(query: String, maxResults: Int = 5): Result<List<YtVideo>> =
        withContext(Dispatchers.IO) {
            try {
                val url = "https://www.youtube.com/results?search_query=" + enc(query)
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 25_000; readTimeout = 40_000
                    setRequestProperty("User-Agent",
                        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36")
                    setRequestProperty("Accept-Language", "ar,en;q=0.8")
                }
                val code = conn.responseCode
                val html = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.readText().orEmpty()
                if (code !in 200..299 || html.isBlank()) {
                    return@withContext Result.failure(
                        IllegalStateException("تعذر البحث حالياً (HTTP $code)."))
                }
                val videos = parsePublicResults(html, maxResults)
                if (videos.isEmpty()) Result.failure(
                    IllegalStateException("ما لقيت نتائج عن «$query»."))
                else Result.success(videos)
            } catch (e: Exception) { Result.failure(e) }
        }

    /** Parse videoRenderer entries from the public results page. Pure and testable. */
    fun parsePublicResults(html: String, maxResults: Int = 5): List<YtVideo> {
        val out = mutableListOf<YtVideo>()
        val seen = mutableSetOf<String>()
        val idRegex = Regex("""["]videoId["]\s*:\s*["]([A-Za-z0-9_-]{11})["]""")
        for (m in idRegex.findAll(html)) {
            val id = m.groupValues[1]
            if (!seen.add(id)) continue
            val window = html.substring(m.range.first, minOf(html.length, m.range.first + 4000))
            val title = Regex("""["]title["]\s*:\s*\{["]runs["]\s*:\s*\[\{["]text["]\s*:\s*["]((?:[^"\\]|\\.)*)["]""")
                .find(window)?.groupValues?.get(1)?.let { unescapeJson(it) }.orEmpty()
            if (title.isBlank()) continue
            val channel = Regex("""["]ownerText["]\s*:\s*\{["]runs["]\s*:\s*\[\{["]text["]\s*:\s*["]((?:[^"\\]|\\.)*)["]""")
                .find(window)?.groupValues?.get(1)?.let { unescapeJson(it) }.orEmpty()
            out.add(YtVideo(id, title, channel))
            if (out.size >= maxResults) break
        }
        return out
    }

    private fun unescapeJson(raw: String): String = try {
        JSONObject("{\"v\":\"$raw\"}").optString("v")
    } catch (e: Exception) { raw }

    suspend fun channelVideos(ctx: Context, channel: YtChannel, maxResults: Int = 10): Result<List<YtVideo>> {
        if (channel.uploadsPlaylistId.isBlank()) {
            return Result.failure(IllegalStateException("قناتك ما بيها قائمة فيديوهات مرفوعة معروفة."))
        }
        val json = request(ctx, "GET",
            "$BASE/playlistItems?part=snippet,contentDetails&maxResults=$maxResults" +
                "&playlistId=${enc(channel.uploadsPlaylistId)}")
            .getOrElse { return Result.failure(it) }
        val items = json.optJSONArray("items") ?: JSONArray()
        val out = mutableListOf<YtVideo>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val id = item.optJSONObject("contentDetails")?.optString("videoId").orEmpty()
            val snippet = item.optJSONObject("snippet") ?: JSONObject()
            if (id.isNotBlank()) out.add(YtVideo(id, snippet.optString("title"), channel.title))
        }
        return Result.success(out)
    }

    suspend fun recentComments(ctx: Context, channel: YtChannel, maxResults: Int = 20): Result<List<YtComment>> {
        val json = request(ctx, "GET",
            "$BASE/commentThreads?part=snippet,replies&maxResults=$maxResults&order=time" +
                "&allThreadsRelatedToChannelId=${enc(channel.id)}")
            .getOrElse { return Result.failure(it) }
        val items = json.optJSONArray("items") ?: JSONArray()
        val out = mutableListOf<YtComment>()
        for (i in 0 until items.length()) {
            val thread = items.optJSONObject(i) ?: continue
            val top = thread.optJSONObject("snippet")?.optJSONObject("topLevelComment") ?: continue
            val sn = top.optJSONObject("snippet") ?: continue
            val replies = thread.optJSONObject("replies")?.optJSONArray("comments")
            var ownerReplied = false
            if (replies != null) {
                for (j in 0 until replies.length()) {
                    val rSn = replies.optJSONObject(j)?.optJSONObject("snippet") ?: continue
                    val authorChannel = rSn.optJSONObject("authorChannelId")?.optString("value").orEmpty()
                    if (authorChannel == channel.id) ownerReplied = true
                }
            }
            out.add(YtComment(
                threadId = thread.optString("id"),
                commentId = top.optString("id"),
                author = sn.optString("authorDisplayName"),
                authorChannelId = sn.optJSONObject("authorChannelId")?.optString("value").orEmpty(),
                text = sn.optString("textOriginal").ifBlank { sn.optString("textDisplay") },
                videoId = thread.optJSONObject("snippet")?.optString("videoId").orEmpty(),
                alreadyRepliedByOwner = ownerReplied,
            ))
        }
        return Result.success(out)
    }

    /** Reply to one comment and verify the reply exists by its own id. */
    suspend fun replyToComment(ctx: Context, parentCommentId: String, text: String): Result<String> {
        val body = JSONObject().put("snippet", JSONObject()
            .put("parentId", parentCommentId)
            .put("textOriginal", text))
        val json = request(ctx, "POST", "$BASE/comments?part=snippet", body)
            .getOrElse { return Result.failure(it) }
        val replyId = json.optString("id")
        if (replyId.isBlank()) {
            return Result.failure(IllegalStateException("ما ثبت نشر الرد."))
        }
        val verify = request(ctx, "GET", "$BASE/comments?part=snippet&id=${enc(replyId)}")
            .getOrElse { return Result.failure(it) }
        val found = verify.optJSONArray("items")?.length() ?: 0
        if (found <= 0) {
            return Result.failure(IllegalStateException("ما ثبت وجود الرد."))
        }
        return Result.success(replyId)
    }

    suspend fun createPlaylist(ctx: Context, title: String, description: String, privacy: String): Result<String> {
        val body = JSONObject()
            .put("snippet", JSONObject().put("title", title).put("description", description))
            .put("status", JSONObject().put("privacyStatus", privacy))
        val json = request(ctx, "POST", "$BASE/playlists?part=snippet,status", body)
            .getOrElse { return Result.failure(it) }
        val id = json.optString("id")
        return if (id.isNotBlank()) Result.success(id)
        else Result.failure(IllegalStateException("ما ثبت إنشاء القائمة."))
    }

    suspend fun addToPlaylist(ctx: Context, playlistId: String, videoId: String): Result<String> {
        val body = JSONObject().put("snippet", JSONObject()
            .put("playlistId", playlistId)
            .put("resourceId", JSONObject().put("kind", "youtube#video").put("videoId", videoId)))
        val json = request(ctx, "POST", "$BASE/playlistItems?part=snippet", body)
            .getOrElse { return Result.failure(it) }
        val id = json.optString("id")
        return if (id.isNotBlank()) Result.success(id)
        else Result.failure(IllegalStateException("ما ثبتت إضافة الفيديو."))
    }

    /** Update channel description, preserving the rest of brandingSettings. */
    suspend fun updateChannelDescription(ctx: Context, channel: YtChannel, description: String): Result<String> {
        val current = request(ctx, "GET",
            "$BASE/channels?part=brandingSettings&id=${enc(channel.id)}")
            .getOrElse { return Result.failure(it) }
        val branding = current.optJSONArray("items")?.optJSONObject(0)
            ?.optJSONObject("brandingSettings") ?: JSONObject()
        val channelSettings = branding.optJSONObject("channel") ?: JSONObject()
        channelSettings.put("description", description)
        branding.put("channel", channelSettings)
        val body = JSONObject().put("id", channel.id).put("brandingSettings", branding)
        val json = request(ctx, "PUT", "$BASE/channels?part=brandingSettings", body)
            .getOrElse { return Result.failure(it) }
        val saved = json.optJSONObject("brandingSettings")
            ?.optJSONObject("channel")?.optString("description").orEmpty()
        return if (saved == description) Result.success(channel.id)
        else Result.failure(IllegalStateException("ما ثبت تحديث الوصف."))
    }

    /**
     * Resumable upload of آرام's attached video file. Progress frames feed
     * the agent live surface; success needs the returned video id verified
     * back through videos.list.
     */
    suspend fun uploadVideo(
        ctx: Context,
        contract: TaskContract,
        title: String,
        description: String,
        privacy: String,
        onProgress: (Int, String) -> Unit,
    ): Result<YtVideo> = withContext(Dispatchers.IO) {
        val uriString = contract.attachmentUri
            ?: return@withContext Result.failure(IllegalStateException(
                "أمر النشر يحتاج ملف فيديو مرفق من لوحة التحكم أولاً."))
        val uri = Uri.parse(uriString)
        val resolver = ctx.contentResolver
        var size = -1L
        var mime = resolver.getType(uri) ?: "video/*"
        try {
            resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) size = c.getLong(0)
            }
            if (size <= 0) {
                resolver.openAssetFileDescriptor(uri, "r")?.use { size = it.length }
            }
        } catch (e: Exception) { /* size stays unknown; handled below */ }
        if (size <= 0) {
            return@withContext Result.failure(IllegalStateException(
                "ما گدرت أعرف حجم ملف الفيديو المرفق، فما بديت الرفع."))
        }
        if (!mime.startsWith("video/")) mime = "video/mp4"
        val token = YouTubeOAuth.accessToken(ctx).getOrElse {
            return@withContext Result.failure(it)
        }
        try {
            val metadata = JSONObject()
                .put("snippet", JSONObject()
                    .put("title", title.take(100))
                    .put("description", description)
                    .put("categoryId", "22"))
                .put("status", JSONObject()
                    .put("privacyStatus", privacy)
                    .put("selfDeclaredMadeForKids", false))
            val init = (URL("$UPLOAD_BASE/videos?uploadType=resumable&part=snippet,status")
                .openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 30_000
                readTimeout = 90_000
                doOutput = true
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("X-Upload-Content-Length", size.toString())
                setRequestProperty("X-Upload-Content-Type", mime)
            }
            init.outputStream.use { it.write(metadata.toString().toByteArray(Charsets.UTF_8)) }
            val initCode = init.responseCode
            val location = init.getHeaderField("Location")
            if (initCode !in 200..299 || location.isNullOrBlank()) {
                val err = init.errorStream?.bufferedReader()?.readText().orEmpty()
                return@withContext Result.failure(IllegalStateException(
                    "YouTube رفض بدء الرفع: HTTP $initCode ${err.take(220)}"))
            }
            onProgress(0, "بدأ الرفع القابل للاستئناف إلى قناتك…")
            val chunkSize = 8 * 1024 * 1024
            var offset = 0L
            var videoId = ""
            resolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArray(chunkSize)
                while (offset < size) {
                    if (AppState.stopLatched.value) {
                        return@withContext Result.failure(
                            IllegalStateException("أوقفت الرفع بأمر توقف عند $offset من $size بايت."))
                    }
                    var read = 0
                    while (read < chunkSize && offset + read < size) {
                        val n = input.read(buffer, read, minOf(chunkSize - read, (size - offset - read).toInt()))
                        if (n < 0) break
                        read += n
                    }
                    if (read <= 0) break
                    val end = offset + read - 1
                    val put = (URL(location).openConnection() as HttpURLConnection).apply {
                        requestMethod = "PUT"
                        connectTimeout = 30_000
                        readTimeout = 180_000
                        doOutput = true
                        setFixedLengthStreamingMode(read)
                        setRequestProperty("Content-Type", mime)
                        setRequestProperty("Content-Range", "bytes $offset-$end/$size")
                    }
                    put.outputStream.use { it.write(buffer, 0, read) }
                    val code = put.responseCode
                    val text = (if (code in 200..299 || code == 308) put.inputStream else put.errorStream)
                        ?.bufferedReader()?.readText().orEmpty()
                    when (code) {
                        200, 201 -> {
                            videoId = runCatching { JSONObject(text).optString("id") }.getOrDefault("")
                            offset = size
                        }
                        308 -> {
                            val range = put.getHeaderField("Range")
                            val serverOffset = range?.substringAfterLast('-')?.toLongOrNull()?.plus(1)
                            offset = serverOffset ?: (offset + read)
                            if (serverOffset != null && serverOffset < offset + read) {
                                // Server kept fewer bytes than sent; safest is to
                                // fail honestly rather than corrupt the upload.
                                return@withContext Result.failure(IllegalStateException(
                                    "YouTube استلم جزءاً ناقصاً من الرفع (Range: $range)، أوقفت بدل إفساد الفيديو."))
                            }
                        }
                        else -> return@withContext Result.failure(IllegalStateException(
                            "فشل رفع جزء الفيديو: HTTP $code ${text.take(220)}"))
                    }
                    val percent = ((offset * 100) / size).toInt().coerceIn(0, 100)
                    onProgress(percent, "رفعت $offset من $size بايت ($percent٪)")
                }
            } ?: return@withContext Result.failure(IllegalStateException(
                "ما گدرت أفتح ملف الفيديو المرفق للقراءة."))
            if (videoId.isBlank()) {
                return@withContext Result.failure(IllegalStateException(
                    "انتهى إرسال البايتات بس YouTube ما رجع معرف فيديو، فما أعتبر النشر ثابتاً."))
            }
            // Verify the published video back through the official API.
            var verified: YtVideo? = null
            repeat(6) {
                if (verified == null) {
                    val check = request(ctx, "GET",
                        "$BASE/videos?part=snippet,status&id=${enc(videoId)}")
                    val item = check.getOrNull()?.optJSONArray("items")?.optJSONObject(0)
                    if (item != null) {
                        verified = YtVideo(
                            videoId,
                            item.optJSONObject("snippet")?.optString("title") ?: title,
                            item.optJSONObject("snippet")?.optString("channelTitle").orEmpty(),
                        )
                    } else delay(3000)
                }
            }
            val v = verified ?: return@withContext Result.failure(IllegalStateException(
                "YouTube رجع معرف $videoId بس التحقق منه ما ثبت بعد، فأبلغك بالمعرف بدون ادعاء نشر مكتمل."))
            onProgress(100, "ثبت الفيديو على قناتك: ${v.title}")
            Result.success(v)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}

/**
 * Background YouTube execution. Every frame pushed to the live surface is
 * the agent's own work surface (channel, data, step, progress) — this is
 * the agent's broadcast, not a capture of آرام's phone screen.
 */
object YouTubeEngine {

    private fun frame(ctx: Context, title: String, lines: List<String>, progress: Int = -1) {
        AppState.liveFrame("api", ConnectorId.YOUTUBE, title, lines, progress)
    }

    private fun evidence(ctx: Context, contract: TaskContract, note: String, ok: Boolean) {
        AppState.logEvidence(ctx, Evidence(
            contract.id, ConnectorId.YOUTUBE, SecretStore.youtubeChannelTitle(ctx),
            contract.query ?: contract.title, sentCount = if (ok) 1 else 0,
            verifiedInApp = ok, note = note,
        ))
        // Keep a durable copy beside the chat log for later review.
        try {
            val dir = File(ctx.filesDir, "nexora").apply { mkdirs() }
            File(dir, "youtube-evidence.jsonl").appendText(
                JSONObject().put("contract", contract.id).put("action", contract.action)
                    .put("ok", ok).put("note", note).put("at", System.currentTimeMillis())
                    .toString() + "\n")
        } catch (e: Exception) { }
    }

    private fun notConnected(ctx: Context, contract: TaskContract) {
        val msg = if (YouTubeOAuth.linkServiceActive(ctx))
            "اربط قناة يوتيوب من الإعدادات أولاً."
        else "خدمة ربط يوتيوب غير مفعّلة بعد. البحث والتشغيل يعملان دون ربط."
        frame(ctx, "قناة يوتيوب غير مربوطة", listOf(msg))
        AppState.showSetupOnce(ctx, listOf(Requirement.YOUTUBE_LINK))
        evidence(ctx, contract, "قناة غير مربوطة", false)
    }

    suspend fun execute(ctx: Context, contract: TaskContract) {
        // Search/play work inside the app without a linked channel.
        if (contract.action == AgentAction.SEARCH || contract.action == AgentAction.PLAY) {
            searchAndPlay(ctx, contract, null)
            return
        }
        if (!SecretStore.youtubeOAuthReady(ctx)) { notConnected(ctx, contract); return }
        frame(ctx, "أتحقق من قناتك عبر YouTube API…",
            listOf("العقد: ${contract.action}", "الأمر: ${contract.originalOrder}"))
        val channel = YouTubeApi.myChannel(ctx).getOrElse {
            val msg = "ما ثبت ربط قناتك: ${it.message}"
            frame(ctx, "فشل التحقق من القناة", listOf(msg))
            AppState.addMessage(ctx, false, msg)
            evidence(ctx, contract, msg, false)
            return
        }
        AppState.setConnector(ConnectorState(ConnectorId.YOUTUBE, ConnectorPhase.CONNECTED,
            "متصل رسمياً بقناة ${channel.title}", System.currentTimeMillis()))
        AppState.statusLine.value = "Connected YouTube"
        AppState.step(ctx, "Connected YouTube — ${channel.title}")
        when (contract.action) {
            AgentAction.SEARCH, AgentAction.PLAY -> searchAndPlay(ctx, contract, channel)
            AgentAction.PUBLISH -> publish(ctx, contract, channel)
            AgentAction.REPLY_COMMENTS -> replyComments(ctx, contract, channel)
            AgentAction.MANAGE_CHANNEL -> manageChannel(ctx, contract, channel)
            else -> {
                val msg = "هذا الفعل (${contract.action}) ما إله مسار YouTube API منفذ عندي بعد، " +
                    "فما نفذته ولا حوّلتك للتطبيق. گولي بحث/تشغيل/نشر/رد تعليقات/إدارة قناة وأنفذ بالخلفية."
                frame(ctx, "فعل غير منفذ عبر API", listOf(msg))
                AppState.addMessage(ctx, false, msg)
                evidence(ctx, contract, msg, false)
            }
        }
    }

    private suspend fun searchAndPlay(ctx: Context, contract: TaskContract, channel: YtChannel?) {
        val query = contract.query ?: contract.title ?: contract.message
        if (query.isNullOrBlank()) {
            AppState.addMessage(ctx, false, "شنو أبحث عنه بيوتيوب بالضبط؟ اكتب اسم الأغنية أو الفيديو.")
            return
        }
        frame(ctx, "أبحث بيوتيوب عن: $query",
            listOf(if (channel != null) "القناة: ${channel.title}" else "بحث داخل التطبيق"))
        AppState.step(ctx, "أبحث عن «$query»…")
        val searchResult = if (channel != null) YouTubeApi.searchVideos(ctx, query)
            else YouTubeApi.publicSearch(query)
        val results = searchResult.getOrElse {
            val msg = "تعذر البحث: ${it.message}"
            frame(ctx, "فشل البحث", listOf(msg))
            AppState.addMessage(ctx, false, msg)
            evidence(ctx, contract, msg, false)
            return
        }
        if (results.isEmpty()) {
            val msg = "بحثت بيوتيوب عن «$query» وما لقيت نتيجة، فما شغّلت شيئاً."
            frame(ctx, "لا نتائج", listOf(msg))
            AppState.addMessage(ctx, false, msg)
            evidence(ctx, contract, msg, false)
            return
        }
        val first = results.first()
        AppState.youtubeResult.value = YouTubeResult(first.id, first.title, first.channelTitle)
        val lines = results.mapIndexed { i, v -> "${i + 1}. ${v.title} — ${v.channelTitle} (${v.id})" }
        frame(ctx, "نتيجة البحث: ${first.title}", lines)
        AppState.addMessage(ctx, false,
            "«${first.title}» — ${first.channelTitle}. يشتغل الآن داخل التطبيق من شاشة البث. " +
            "https://www.youtube.com/watch?v=${first.id}")
        evidence(ctx, contract, "بحث وتشغيل ${first.id} ${first.title}", true)
    }

    private suspend fun publish(ctx: Context, contract: TaskContract, channel: YtChannel) {
        if (contract.attachmentUri.isNullOrBlank()) {
            val msg = "حتى أنشر على قناتك ${channel.title}، ارفق ملف الفيديو من زر الإرفاق بلوحة التحكم " +
                "واكتب أمر النشر ويا العنوان والخصوصية، وأنا أرفعه بالخلفية بدون ما أدخلك يوتيوب."
            frame(ctx, "النشر يحتاج ملف فيديو", listOf(msg))
            AppState.addMessage(ctx, false, msg)
            evidence(ctx, contract, "لا مرفق فيديو", false)
            return
        }
        var title = contract.title
        var description = contract.description ?: ""
        if (title.isNullOrBlank()) {
            frame(ctx, "أصيغ عنوان ووصف الفيديو…",
                listOf("الملف: ${contract.attachmentName ?: "فيديو مرفق"}", "القناة: ${channel.title}"))
            val meta = BrainClient.composePublishMeta(ctx, contract.originalOrder, contract.attachmentName)
                .getOrElse {
                    val msg = "ما گدرت أصيغ عنوان الفيديو: ${it.message}. ما رفعت شيئاً."
                    AppState.addMessage(ctx, false, msg)
                    evidence(ctx, contract, msg, false)
                    return
                }
            title = meta.optString("title").ifBlank { contract.attachmentName ?: "فيديو جديد" }
            if (description.isBlank()) description = meta.optString("description")
        }
        val privacy = contract.privacy ?: "private"
        frame(ctx, "أنشر على قناتك: $title",
            listOf("القناة: ${channel.title}", "الخصوصية: $privacy", "الملف: ${contract.attachmentName ?: ""}"), 0)
        AppState.step(ctx, "أرفع الفيديو لقناتك ${channel.title} بالخلفية بخصوصية $privacy…")
        val uploaded = YouTubeApi.uploadVideo(ctx, contract, title, description, privacy) { percent, line ->
            frame(ctx, "رفع الفيديو: $title",
                listOf("القناة: ${channel.title}", "الخصوصية: $privacy", line), percent)
        }.getOrElse {
            val msg = "فشل نشر الفيديو على قناتك: ${it.message}"
            frame(ctx, "فشل النشر", listOf(msg))
            AppState.addMessage(ctx, false, msg)
            evidence(ctx, contract, msg, false)
            return
        }
        AppState.youtubeResult.value = YouTubeResult(uploaded.id, uploaded.title, uploaded.channelTitle)
        frame(ctx, "نُشر وثبت على قناتك: ${uploaded.title}",
            listOf("معرف الفيديو: ${uploaded.id}", "الخصوصية: $privacy",
                "الرابط: https://www.youtube.com/watch?v=${uploaded.id}"), 100)
        AppState.addMessage(ctx, false,
            "نشرت الفيديو على قناتك ${channel.title} بالخلفية وثبّته عبر API: «${uploaded.title}» " +
            "بخصوصية $privacy. معرفه ${uploaded.id} ورابطه https://www.youtube.com/watch?v=${uploaded.id}")
        evidence(ctx, contract, "نشر ${uploaded.id}", true)
    }

    private suspend fun replyComments(ctx: Context, contract: TaskContract, channel: YtChannel) {
        frame(ctx, "أجلب تعليقات قناتك الحديثة…", listOf("القناة: ${channel.title}"))
        AppState.step(ctx, "أجلب تعليقات قناتك ${channel.title} وأرد عليها بالخلفية…")
        val comments = YouTubeApi.recentComments(ctx, channel).getOrElse {
            val msg = "فشل جلب تعليقات قناتك: ${it.message}"
            frame(ctx, "فشل جلب التعليقات", listOf(msg))
            AppState.addMessage(ctx, false, msg)
            evidence(ctx, contract, msg, false)
            return
        }
        val wanted = Regex("\\d+").find(contract.originalOrder)?.value?.toIntOrNull()
            ?.coerceIn(1, 20) ?: 5
        val targets = comments.filter {
            it.authorChannelId != channel.id && !it.alreadyRepliedByOwner && it.text.isNotBlank()
        }.take(wanted)
        if (targets.isEmpty()) {
            val msg = "فحصت تعليقات قناتك الحديثة (${comments.size}) وما لقيت تعليقاً جديداً بدون رد منك، فما رديت على شي."
            frame(ctx, "لا تعليقات جديدة للرد", listOf(msg))
            AppState.addMessage(ctx, false, msg)
            evidence(ctx, contract, msg, false)
            return
        }
        var replied = 0
        val lines = mutableListOf("القناة: ${channel.title}")
        for ((index, comment) in targets.withIndex()) {
            if (AppState.stopLatched.value) break
            frame(ctx, "أرد على تعليق ${index + 1} من ${targets.size}",
                lines + "«${comment.text.take(90)}» — ${comment.author}",
                ((index * 100) / targets.size))
            var replyText = contract.message?.takeIf { it.isNotBlank() }
            if (replyText == null) {
                val composed = BrainClient.composeCommentReply(
                    ctx, channel.title, comment.author, comment.text, null)
                if (composed.isFailure) {
                    lines.add("تخطيت تعليق ${comment.author}: ما گدرت أصيغ رداً (${composed.exceptionOrNull()?.message})")
                    continue
                }
                replyText = composed.getOrThrow()
            }
            if (!ContractGuard.replyAllowed(replyText)) {
                lines.add("رفض المراجع رداً على تعليق ${comment.author}، تخطيته.")
                continue
            }
            val replyResult = YouTubeApi.replyToComment(ctx, comment.commentId, replyText)
            if (replyResult.isFailure) {
                lines.add("فشل الرد على ${comment.author}: ${replyResult.exceptionOrNull()?.message}")
                continue
            }
            val replyId = replyResult.getOrThrow()
            replied++
            lines.add("رديت على ${comment.author}: «${replyText.take(80)}» (معرف الرد $replyId)")
            AppState.step(ctx, "رديت فعلاً على تعليق ${comment.author} وثبّت الرد بمعرفه $replyId.")
        }
        frame(ctx, "ردود التعليقات: $replied من ${targets.size}", lines, 100)
        AppState.addMessage(ctx, false,
            if (replied > 0) "رديت بالخلفية على $replied تعليقاً بقناتك ${channel.title}، وكل رد مثبّت بمعرفه من YouTube API."
            else "ما ثبت أي رد على تعليقات قناتك، فما أدّعي غير ذلك. التفاصيل بشاشة Live.")
        evidence(ctx, contract, "ردود تعليقات $replied/${targets.size}", replied > 0)
    }

    private suspend fun manageChannel(ctx: Context, contract: TaskContract, channel: YtChannel) {
        val order = contract.originalOrder.lowercase()
        when {
            order.contains("قائمة تشغيل") || order.contains("بلاي ليست") ||
                order.contains("playlist") -> {
                val title = contract.title ?: contract.query
                    ?: contract.originalOrder.substringAfter("قائمة تشغيل").trim()
                        .removePrefix("باسم").trim().ifBlank { null }
                if (title.isNullOrBlank()) {
                    AppState.addMessage(ctx, false, "شنو اسم قائمة التشغيل اللي أنشئها بقناتك؟")
                    return
                }
                val privacy = contract.privacy ?: "private"
                frame(ctx, "أنشئ قائمة تشغيل: $title",
                    listOf("القناة: ${channel.title}", "الخصوصية: $privacy"))
                val playlistId = YouTubeApi.createPlaylist(ctx, title, contract.description ?: "", privacy)
                    .getOrElse {
                        val msg = "فشل إنشاء قائمة التشغيل: ${it.message}"
                        frame(ctx, "فشل إنشاء القائمة", listOf(msg))
                        AppState.addMessage(ctx, false, msg)
                        evidence(ctx, contract, msg, false)
                        return
                    }
                var added = ""
                val videoId = Regex("[A-Za-z0-9_-]{11}").find(contract.originalOrder)?.value
                if (!videoId.isNullOrBlank()) {
                    val itemId = YouTubeApi.addToPlaylist(ctx, playlistId, videoId).getOrElse {
                        val msg = "أنشأت القائمة $playlistId بس فشل إضافة الفيديو $videoId: ${it.message}"
                        AppState.addMessage(ctx, false, msg)
                        evidence(ctx, contract, msg, false)
                        return
                    }
                    added = " وأضفت الفيديو $videoId (عنصر $itemId)."
                }
                frame(ctx, "ثبتت قائمة التشغيل: $title",
                    listOf("معرف القائمة: $playlistId", "الخصوصية: $privacy"), 100)
                AppState.addMessage(ctx, false,
                    "أنشأت قائمة تشغيل «$title» بقناتك ${channel.title} بخصوصية $privacy، معرفها $playlistId.$added")
                evidence(ctx, contract, "قائمة $playlistId", true)
            }
            order.contains("وصف القناة") || order.contains("وصف قناتي") -> {
                val description = contract.description ?: contract.message ?: contract.query
                if (description.isNullOrBlank()) {
                    AppState.addMessage(ctx, false,
                        "وصف قناتك الحالي: ${channel.description.ifBlank { "(فارغ)" }}. گولي الوصف الجديد وأحدّثه بالخلفية.")
                    return
                }
                frame(ctx, "أحدّث وصف قناتك…", listOf("القناة: ${channel.title}", description.take(120)))
                YouTubeApi.updateChannelDescription(ctx, channel, description).getOrElse {
                    val msg = "فشل تحديث وصف القناة: ${it.message}"
                    frame(ctx, "فشل تحديث الوصف", listOf(msg))
                    AppState.addMessage(ctx, false, msg)
                    evidence(ctx, contract, msg, false)
                    return
                }
                frame(ctx, "ثبت وصف قناتك الجديد", listOf(description.take(160)), 100)
                AppState.addMessage(ctx, false,
                    "حدّثت وصف قناتك ${channel.title} بالخلفية وثبّته من رد YouTube API.")
                evidence(ctx, contract, "وصف قناة محدث", true)
            }
            else -> {
                frame(ctx, "معلومات قناتك وفيديوهاتها",
                    listOf("القناة: ${channel.title} (${channel.id})",
                        "المشتركون: ${channel.subscriberCount.ifBlank { "غير معلن" }}",
                        "الفيديوهات: ${channel.videoCount.ifBlank { "?" }}"))
                val videos = YouTubeApi.channelVideos(ctx, channel).getOrElse {
                    val msg = "قناتك ${channel.title} (${channel.id})، مشتركون ${channel.subscriberCount}، " +
                        "بس جلب فيديوهاتها فشل: ${it.message}"
                    AppState.addMessage(ctx, false, msg)
                    evidence(ctx, contract, msg, false)
                    return
                }
                val lines = listOf(
                    "القناة: ${channel.title} (${channel.id})",
                    "المشتركون: ${channel.subscriberCount.ifBlank { "غير معلن" }} — الفيديوهات: ${channel.videoCount}",
                ) + videos.mapIndexed { i, v -> "${i + 1}. ${v.title} (${v.id})" }
                frame(ctx, "قناتك: ${channel.title}", lines, 100)
                AppState.addMessage(ctx, false,
                    "قناتك ${channel.title} (${channel.id}): مشتركون ${channel.subscriberCount.ifBlank { "غير معلن" }}، " +
                    "فيديوهات ${channel.videoCount}. أحدث فيديوهاتك:\n" +
                    videos.take(10).mapIndexed { i, v -> "${i + 1}. ${v.title}" }.joinToString("\n"))
                evidence(ctx, contract, "معلومات قناة ${channel.id}", true)
            }
        }
    }
}
