package com.aram.nexora

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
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

    private val encryptedShape = Regex("^[A-Za-z0-9+/=]+:[A-Za-z0-9+/=]+$")

    private fun decrypt(raw: String): String? = try {
        val (ivB64, ctB64) = raw.split(":", limit = 2)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(),
            GCMParameterSpec(128, Base64.decode(ivB64, Base64.NO_WRAP)))
        String(cipher.doFinal(Base64.decode(ctB64, Base64.NO_WRAP)), Charsets.UTF_8)
    } catch (e: Throwable) { null }

    /** Reads current encrypted values and legacy plaintext values alike.
     *  A value that merely fails to decrypt is never treated as empty
     *  when it is plainly not in encrypted shape (old storage formats). */
    fun get(ctx: Context, name: String): String {
        for (prefs in listOf(PREFS, "nexora_settings", "settings", "nexora")) {
            val raw = ctx.getSharedPreferences(prefs, Context.MODE_PRIVATE)
                .getString(name, null) ?: continue
            if (raw.isBlank()) continue
            decrypt(raw)?.let { return it }
            if (!encryptedShape.matches(raw.trim())) return raw
        }
        return ""
    }

    private fun firstOf(ctx: Context, names: List<String>): String =
        names.firstNotNullOfOrNull { get(ctx, it).takeIf { v -> v.isNotBlank() } }.orEmpty()

    data class BrainConfig(val endpoint: String, val key: String,
                           val model: String, val provider: String)

    /** Pure migration resolver (unit-tested): canonical values always win,
     *  legacy aliases only fill gaps, nothing is ever cleared. */
    fun resolveBrain(values: Map<String, String>): BrainConfig {
        fun first(vararg names: String) =
            names.firstNotNullOfOrNull { values[it]?.trim()?.takeIf { v -> v.isNotBlank() } }.orEmpty()
        // The pre-switch backup fills gaps too: if a later save ever left
        // the canonical endpoint/key blank, his Azure DeepSeek config is
        // restored from backup instead of being lost.
        val endpoint = first("azure_endpoint", "brain_endpoint", "endpoint",
            "deepseek_endpoint", "azure_deepseek_endpoint", "api_endpoint", "base_url",
            "brain_backup_endpoint")
        val key = first("azure_key", "brain_key", "api_key", "deepseek_key",
            "azure_deepseek_key", "brain_api_key", "key", "brain_backup_key")
        var provider = first("brain_provider", "provider", "brain_name", "brain_backup_provider")
        if (provider.isBlank()) provider = SmartKey.providerForEndpoint(endpoint, key)
        var model = first("azure_model", "brain_model", "model", "deepseek_model", "brain_backup_model")
        if (model.isBlank()) model = SmartKey.defaultModel(provider)
        return BrainConfig(endpoint, key, model, provider)
    }

    /** Migrates every legacy brain format into canonical encrypted keys.
     *  Only fills blanks / re-encrypts; a failed detection never erases. */
    fun brainConfig(ctx: Context): BrainConfig {
        val names = listOf("azure_endpoint","brain_endpoint","endpoint","deepseek_endpoint",
            "azure_deepseek_endpoint","api_endpoint","base_url","azure_key","brain_key",
            "api_key","deepseek_key","azure_deepseek_key","brain_api_key","key",
            "azure_model","brain_model","model","deepseek_model","brain_provider","provider","brain_name",
            "brain_backup_endpoint","brain_backup_key","brain_backup_model","brain_backup_provider")
        val cfg = resolveBrain(names.associateWith { get(ctx, it) })
        runCatching {
            if (cfg.endpoint.isNotBlank() && get(ctx, "azure_endpoint") != cfg.endpoint)
                put(ctx, "azure_endpoint", cfg.endpoint)
            if (cfg.key.isNotBlank() && get(ctx, "azure_key") != cfg.key)
                put(ctx, "azure_key", cfg.key)
            if (cfg.model.isNotBlank() && get(ctx, "azure_model") != cfg.model)
                put(ctx, "azure_model", cfg.model)
            if (cfg.provider.isNotBlank() && get(ctx, "brain_provider") != cfg.provider)
                put(ctx, "brain_provider", cfg.provider)
        }
        return cfg
    }

    fun endpoint(ctx: Context) = brainConfig(ctx).endpoint
    fun apiKey(ctx: Context) = brainConfig(ctx).key
    fun model(ctx: Context) = brainConfig(ctx).model
    fun socksHost(ctx: Context) = get(ctx, "socks_host")
    fun socksPort(ctx: Context) = get(ctx, "socks_port").toIntOrNull() ?: 0
    fun socksUser(ctx: Context) = get(ctx, "socks_user")
    fun socksPass(ctx: Context) = get(ctx, "socks_pass")
    fun brainReady(ctx: Context) = brainConfig(ctx).let { it.endpoint.isNotBlank() && it.key.isNotBlank() }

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
    /** Owner identity is proven, never assumed: only آرام's own
     *  account names, or a chat that answered his secret code, count
     *  as the owner. The old first-private-chat claim (which made any
     *  first sender «آرام») is gone and its stored value is ignored. */
    fun botOwnerChatId(ctx: Context) = get(ctx, "telegram_bot_owner_chat")
    private fun verifiedOwnerChats(ctx: Context): Set<String> =
        get(ctx, "telegram_bot_verified_owner_chats")
            .split(",").filter { it.isNotBlank() }.toSet()
    fun markVerifiedOwnerChat(ctx: Context, chatId: String) {
        put(ctx, "telegram_bot_verified_owner_chats",
            (verifiedOwnerChats(ctx) + chatId).joinToString(","))
    }
    fun isVerifiedOwnerChat(ctx: Context, chatId: String): Boolean =
        chatId in verifiedOwnerChats(ctx)
    fun verifiedOwnerChatIds(ctx: Context): Set<String> = verifiedOwnerChats(ctx)
    fun claimBotOwnerNamed(ctx: Context, chatId: String, senderName: String): Boolean =
        IdentityPolicy.isOwnerAccountName(senderName) ||
            isVerifiedOwnerChat(ctx, chatId)
    /** A code challenge is pending for this chat (claim/denial). */
    fun identityAwaitingCode(ctx: Context, chatId: String): Boolean =
        chatId in get(ctx, "telegram_bot_identity_awaiting")
            .split(",").filter { it.isNotBlank() }.toSet()
    /** فاطمة المثبتة بسؤال أخت آرام (ملاك) — وحدها المعاملة اللطيفة. */
    fun isVerifiedFatimaChat(ctx: Context, chatId: String): Boolean =
        chatId in get(ctx, "telegram_bot_verified_fatima_chats")
            .split(",").filter { it.isNotBlank() }.toSet()
    fun markVerifiedFatimaChat(ctx: Context, chatId: String) {
        val cur = get(ctx, "telegram_bot_verified_fatima_chats")
            .split(",").filter { it.isNotBlank() }.toMutableSet()
        cur += chatId
        put(ctx, "telegram_bot_verified_fatima_chats", cur.joinToString(","))
    }
    fun fatimaAwaitingProof(ctx: Context, chatId: String): Boolean =
        chatId in get(ctx, "telegram_bot_fatima_awaiting")
            .split(",").filter { it.isNotBlank() }.toSet()
    fun setFatimaAwaitingProof(ctx: Context, chatId: String, awaiting: Boolean) {
        val cur = get(ctx, "telegram_bot_fatima_awaiting")
            .split(",").filter { it.isNotBlank() }.toMutableSet()
        if (awaiting) cur += chatId else cur -= chatId
        put(ctx, "telegram_bot_fatima_awaiting", cur.joinToString(","))
    }
    fun setIdentityAwaitingCode(ctx: Context, chatId: String, awaiting: Boolean) {
        val cur = get(ctx, "telegram_bot_identity_awaiting")
            .split(",").filter { it.isNotBlank() }.toMutableSet()
        if (awaiting) cur += chatId else cur -= chatId
        put(ctx, "telegram_bot_identity_awaiting", cur.joinToString(","))
    }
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
    fun brainProvider(ctx: Context) = brainConfig(ctx).provider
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
    /** آرام's own Azure DeepSeek endpoint (he supplied it 2026-12-27):
     *  the brain card's endpoint field is prefilled with it, editable,
     *  so he pastes only his key and DeepSeek-V4-Pro connects as in the
     *  first working version. Not a secret; the key stays encrypted. */
    const val DEFAULT_AZURE_ENDPOINT =
        "https://admin-28563421423-resource.services.ai.azure.com/openai/v1/chat/completions"

    data class Candidate(val provider: String, val endpoint: String, val models: List<String>) {
        val model: String get() = models.first()
    }

    private val all = listOf(
        Candidate("OpenRouter", "https://openrouter.ai/api/v1",
            listOf("deepseek/deepseek-chat", "openai/gpt-4o-mini")),
        Candidate("Anthropic Claude", "https://api.anthropic.com/v1",
            listOf("claude-3-5-haiku-latest", "claude-3-haiku-20240307")),
        // Native Gemini API (not the OpenAI-compat shim): x-goog-api-key +
        // :generateContent, with model fallbacks when one is retired/quota'd.
        Candidate("Google Gemini", "https://generativelanguage.googleapis.com/v1beta",
            listOf("gemini-2.5-flash", "gemini-2.0-flash", "gemini-1.5-flash")),
        Candidate("Groq", "https://api.groq.com/openai/v1",
            listOf("llama-3.3-70b-versatile", "llama-3.1-8b-instant")),
        Candidate("xAI Grok", "https://api.x.ai/v1", listOf("grok-4.3", "grok-3-mini")),
        Candidate("Perplexity", "https://api.perplexity.ai", listOf("sonar")),
        Candidate("Mistral", "https://api.mistral.ai/v1",
            listOf("mistral-large-latest", "mistral-small-latest")),
        Candidate("DeepSeek", "https://api.deepseek.com/v1",
            listOf("deepseek-chat", "deepseek-reasoner")),
        Candidate("OpenAI", "https://api.openai.com/v1",
            listOf("gpt-4o-mini", "gpt-4.1-mini")),
        Candidate("Together", "https://api.together.xyz/v1",
            listOf("meta-llama/Llama-3.3-70B-Instruct-Turbo")),
    )

    fun providerForEndpoint(endpoint: String, key: String = ""): String {
        val e = endpoint.lowercase()
        return when {
            "generativelanguage.googleapis" in e -> "Google Gemini"
            "anthropic" in e -> "Anthropic Claude"
            "openrouter" in e -> "OpenRouter"
            "groq" in e -> "Groq"
            "api.x.ai" in e -> "xAI Grok"
            "perplexity" in e -> "Perplexity"
            "mistral" in e -> "Mistral"
            "together" in e -> "Together"
            "api.deepseek" in e -> "DeepSeek"
            "api.openai" in e -> "OpenAI"
            "azure" in e || "cognitiveservices" in e -> "Azure DeepSeek"
            isGeminiKey(key) -> "Google Gemini"
            endpoint.isNotBlank() -> "Azure DeepSeek"
            else -> ""
        }
    }

    fun defaultModel(provider: String): String =
        all.firstOrNull { it.provider == provider }?.model ?: "DeepSeek-V4-Pro"

    /** Gemini keys come in two formats: classic AIza… and the new
     *  Google AI Studio auth keys AQ.… — both are Gemini only. */
    fun isGeminiKey(key: String): Boolean {
        val k = key.trim()
        return k.startsWith("AIza") || k.startsWith("AQ.")
    }

    /** Only providers matching the key format are probed — a key is
     *  NEVER sprayed at unrelated providers. An unrecognised format
     *  yields no candidates at all; detectAndSave then only tries the
     *  user's own saved endpoint (his Azure DeepSeek), nothing else. */
    fun candidatesFor(key: String): List<Candidate> {
        val k = key.trim()
        fun pick(vararg names: String) =
            names.mapNotNull { n -> all.firstOrNull { it.provider == n } }
        return when {
            k.startsWith("sk-or-") -> pick("OpenRouter")
            k.startsWith("sk-ant-") -> pick("Anthropic Claude")
            isGeminiKey(k) -> pick("Google Gemini")
            k.startsWith("gsk_") -> pick("Groq")
            k.startsWith("xai-") -> pick("xAI Grok")
            k.startsWith("pplx-") -> pick("Perplexity")
            k.startsWith("sk-proj-") || k.startsWith("sk-svcacct-") -> pick("OpenAI")
            k.startsWith("sk-") -> pick("DeepSeek", "OpenAI")
            else -> emptyList()
        }
    }

    /** His OWN saved endpoints (current + pre-switch backup) that an
     *  unrecognised-format key may be tried at — e.g. his Azure DeepSeek
     *  key, which only works at his own endpoint, exactly as in the first
     *  app version. Known public provider endpoints are excluded: an
     *  unknown key is never sprayed at them. Pure, unit-tested. */
    fun ownEndpoints(vararg endpoints: String): List<String> {
        val known = listOf("generativelanguage.googleapis", "anthropic", "openrouter",
            "groq", "api.x.ai", "perplexity", "mistral", "together",
            "api.deepseek", "api.openai")
        return endpoints.toList()
            .map { it.trim() }.filter { it.isNotBlank() }
            .filter { e -> known.none { it in e.lowercase() } }
            .distinct()
    }

    /** Detect + prove by real call, then save. On any failure the saved
     *  configuration is left completely untouched, and the error names
     *  the provider, model, HTTP status and the provider's own reason. */
    /** Hard ceiling: detection always ends with a result or a precise
     *  reason — never an endless «جارٍ الاكتشاف…». */
    suspend fun detectAndSave(ctx: Context, key: String,
                              endpointOverride: String = ""): Result<String> =
        kotlinx.coroutines.withTimeoutOrNull(75_000) {
            detectInner(ctx, key, endpointOverride)
        } ?: Result.failure(IllegalStateException(
            "انتهت مهلة اكتشاف المفتاح (٧٥ ثانية) دون رد من المزوّد. " +
                "تحقق من الاتصال وحاول مرة ثانية؛ مفتاحك المحفوظ ما انمسح."))

    private suspend fun detectInner(ctx: Context, key: String,
                                    endpointOverride: String): Result<String> {
        val k = key.trim()
        if (k.isBlank()) return Result.failure(IllegalStateException("ألصق مفتاح API أولاً."))
        val saved = SecretStore.brainConfig(ctx)
        val overrideOwn = ownEndpoints(endpointOverride).firstOrNull()
        if (k == saved.key && saved.endpoint.isNotBlank() &&
            (overrideOwn == null || overrideOwn == saved.endpoint || isGeminiKey(k))) {
            return BrainClient.testConnection(ctx).map {
                "متصل — ${saved.provider.ifBlank { "العقل الحالي" }} • ${saved.model}"
            }.recoverCatching { e ->
                throw IllegalStateException(
                    "مفتاحك المحفوظ (${saved.provider} • ${saved.model}) ما رد الآن: " +
                    "${e.message} — ما مسحت شيئاً، المفتاح ونقطة الاتصال باقيان محفوظين.")
            }
        }
        fun save(provider: String, endpoint: String, model: String): Result<String> {
            // Keep the previous working config as a recoverable backup.
            if (saved.key.isNotBlank() && saved.key != k) {
                SecretStore.put(ctx, "brain_backup_key", saved.key)
                SecretStore.put(ctx, "brain_backup_endpoint", saved.endpoint)
                SecretStore.put(ctx, "brain_backup_model", saved.model)
                SecretStore.put(ctx, "brain_backup_provider", saved.provider)
            }
            SecretStore.put(ctx, "azure_key", k)
            SecretStore.put(ctx, "azure_endpoint", endpoint)
            SecretStore.put(ctx, "azure_model", model)
            SecretStore.put(ctx, "brain_provider", provider)
            return Result.success("متصل — $provider • $model")
        }
        val kept = if (saved.key.isNotBlank() && saved.endpoint.isNotBlank())
            " مفتاحك المحفوظ (${saved.provider} • ${saved.model}) باقي شغالاً وما انمسح."
        else ""
        val candidates = candidatesFor(k)
        // His own endpoint(s): saved Azure DeepSeek endpoint and/or the
        // pre-switch backup. An unrecognised key is tried ONLY there.
        val own = ownEndpoints(endpointOverride, saved.endpoint,
            SecretStore.get(ctx, "brain_backup_endpoint"), DEFAULT_AZURE_ENDPOINT)
        suspend fun tryOwn(): Result<String>? {
            var err = ""
            for (ep in own) {
                val provider = SmartKey.providerForEndpoint(ep, k)
                    .ifBlank { "Azure DeepSeek" }
                val model = when {
                    ep == saved.endpoint && saved.model.isNotBlank() -> saved.model
                    SecretStore.get(ctx, "brain_backup_model").isNotBlank() &&
                        ep == SecretStore.get(ctx, "brain_backup_endpoint") ->
                        SecretStore.get(ctx, "brain_backup_model")
                    else -> "DeepSeek-V4-Pro"
                }
                val r = BrainClient.probeDetailed(provider, ep, k, model)
                if (r.isSuccess) return save(provider, ep, model)
                err = r.exceptionOrNull()?.message.orEmpty()
            }
            return if (err.isNotBlank())
                Result.failure(IllegalStateException(err + kept)) else null
        }
        if (candidates.isEmpty()) {
            tryOwn()?.let { return it }
            return Result.failure(IllegalStateException(
                "ما تعرّفت على صيغة هذا المفتاح، وما عندك نقطة اتصال محفوظة أجرّبه عندها." + kept))
        }
        var lastError = ""
        for (c in candidates) {
            if (c.provider == "Google Gemini") {
                // NEVER trust hardcoded model names (they 404 when Google
                // retires them): list the models THIS key can actually
                // use, rank generateContent-capable ones, probe in order,
                // and save the one that really answers.
                val listed = BrainClient.listGeminiModels(k)
                val models = listed.getOrElse {
                    lastError = it.message.orEmpty()
                    emptyList()
                }
                if (models.isEmpty()) {
                    if (lastError.isBlank()) lastError =
                        "Google Gemini: ما لقيت نموذجاً متاحاً لهذا المفتاح."
                    break
                }
                for (model in models.take(10)) {
                    val r = BrainClient.probeDetailed(c.provider, c.endpoint, k, model)
                    if (r.isSuccess) return save(c.provider, c.endpoint, model)
                    lastError = r.exceptionOrNull()?.message.orEmpty()
                    if ("HTTP 401" in lastError || "HTTP 403" in lastError) break
                    // 404/429/400 on one model: try the next listed model.
                }
                break
            }
            for (model in c.models) {
                val r = BrainClient.probeDetailed(c.provider, c.endpoint, k, model)
                if (r.isSuccess) return save(c.provider, c.endpoint, model)
                lastError = r.exceptionOrNull()?.message.orEmpty()
                if ("HTTP 401" in lastError || "HTTP 403" in lastError ||
                    "HTTP 429" in lastError) break
            }
            if ("HTTP 401" in lastError || "HTTP 403" in lastError) break
        }
        // Format-matched providers rejected it, but it may still be his
        // Azure key: one last try at his own saved endpoint only.
        if (own.isNotEmpty() && k.startsWith("sk-"))
            tryOwn()?.let { if (it.isSuccess) return it }
        return Result.failure(IllegalStateException(
            lastError.ifBlank { "ما اشتغل هذا المفتاح." } + kept))
    }
}

object BrainClient {

    data class Request(val url: String, val headers: Map<String, String>, val body: String)

    private fun chatUrl(endpoint: String): String {
        val e = endpoint.trim().trimEnd('/')
        return if (e.endsWith("/chat/completions")) e else "$e/chat/completions"
    }

    /** Builds the real request per provider family (unit-tested):
     *  Gemini native generateContent, Anthropic messages, else OpenAI-shape
     *  (Azure DeepSeek, DeepSeek, OpenAI, OpenRouter, Groq, …). */
    fun buildRequest(provider: String, endpoint: String, key: String, model: String,
                     system: String, user: String, maxTokens: Int,
                     imageBase64: String = "", imageMime: String = "image/jpeg"): Request {
        val e = endpoint.trim().trimEnd('/')
        return when {
            provider == "Google Gemini" || "generativelanguage.googleapis" in e -> {
                val base = e.substringBefore("/openai").trimEnd('/')
                val root = if (base.endsWith("/v1beta")) base else "$base/v1beta"
                Request("$root/models/$model:generateContent",
                    mapOf("Content-Type" to "application/json", "x-goog-api-key" to key),
                    JSONObject().apply {
                        put("systemInstruction", JSONObject().put("parts",
                            JSONArray().put(JSONObject().put("text", system))))
                        put("contents", JSONArray().put(JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().apply {
                                if (imageBase64.isNotBlank()) put(JSONObject().put("inlineData",
                                    JSONObject().put("mimeType", imageMime)
                                        .put("data", imageBase64)))
                                put(JSONObject().put("text", user))
                            })))
                        put("generationConfig", JSONObject().put("maxOutputTokens", maxTokens)
                            .put("temperature", 0.4))
                    }.toString())
            }
            provider == "Anthropic Claude" || "anthropic" in e -> {
                val root = if (e.endsWith("/v1")) e else "$e/v1"
                Request("$root/messages",
                    mapOf("Content-Type" to "application/json", "x-api-key" to key,
                        "anthropic-version" to "2023-06-01"),
                    JSONObject().apply {
                        put("model", model); put("max_tokens", maxTokens)
                        put("system", system)
                        put("messages", JSONArray().put(JSONObject()
                            .put("role", "user").put("content", JSONArray().apply {
                                if (imageBase64.isNotBlank()) put(JSONObject()
                                    .put("type", "image")
                                    .put("source", JSONObject().put("type", "base64")
                                        .put("media_type", imageMime)
                                        .put("data", imageBase64)))
                                put(JSONObject().put("type", "text").put("text", user))
                            })))
                    }.toString())
            }
            else -> Request(chatUrl(e),
                mapOf("Content-Type" to "application/json",
                    "Authorization" to "Bearer $key", "api-key" to key),
                JSONObject().apply {
                    put("model", model); put("max_tokens", maxTokens)
                    put("temperature", 0.4)
                    put("messages", JSONArray().apply {
                        put(JSONObject().put("role", "system").put("content", system))
                        if (imageBase64.isBlank()) {
                            put(JSONObject().put("role", "user").put("content", user))
                        } else {
                            put(JSONObject().put("role", "user").put("content",
                                JSONArray().apply {
                                    put(JSONObject().put("type", "image_url")
                                        .put("image_url", JSONObject().put("url",
                                            "data:$imageMime;base64,$imageBase64")))
                                    put(JSONObject().put("type", "text").put("text", user))
                                }))
                        }
                    })
                }.toString())
        }
    }

    /** Extracts reply text per provider family (unit-tested). */
    fun parseReply(provider: String, endpoint: String, text: String): String {
        val o = JSONObject(text)
        return when {
            provider == "Google Gemini" || "generativelanguage.googleapis" in endpoint ->
                o.getJSONArray("candidates").getJSONObject(0)
                    .getJSONObject("content").getJSONArray("parts")
                    .let { parts -> (0 until parts.length())
                        .joinToString("") { parts.getJSONObject(it).optString("text") } }
            provider == "Anthropic Claude" || "anthropic" in endpoint ->
                o.getJSONArray("content").let { parts -> (0 until parts.length())
                    .joinToString("") { parts.getJSONObject(it).optString("text") } }
            else -> o.getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content")
        }.trim()
    }

    /** Short precise Arabic failure (unit-tested). The provider body is
     *  NEVER included: providers echo masked fragments of the key in it,
     *  and no part of a key may appear in errors or logs. */
    fun errorMessage(provider: String, model: String, code: Int, body: String, key: String): String {
        val why = when (code) {
            400 -> "المفتاح أو النموذج مرفوض"
            401 -> "المفتاح غير مقبول عند المزوّد"
            403 -> "المفتاح ممنوع أو الخدمة غير مفعّلة له"
            404 -> "النموذج غير موجود عند المزوّد"
            429 -> "تجاوزت حد الاستعمال/الحصة"
            in 500..599 -> "خلل مؤقت عند المزوّد"
            else -> "رد غير متوقع"
        }
        return "$provider ($model): $why (HTTP $code)."
    }

    private suspend fun call(provider: String, endpoint: String, key: String, model: String,
                             system: String, user: String, maxTokens: Int,
                             connectMs: Int = 15_000, readMs: Int = 60_000,
                             imageBase64: String = "", imageMime: String = "image/jpeg"): Result<String> =
        withContext(Dispatchers.IO) {
            try {
                val req = buildRequest(provider, endpoint, key, model, system, user, maxTokens, imageBase64, imageMime)
                val conn = (URL(req.url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"; connectTimeout = connectMs; readTimeout = readMs
                    doOutput = true
                    req.headers.forEach { (k, v) -> setRequestProperty(k, v) }
                }
                conn.outputStream.use { it.write(req.body.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.readText().orEmpty()
                if (code !in 200..299) return@withContext Result.failure(
                    IllegalStateException(errorMessage(provider, model, code, text, key)))
                val reply = parseReply(provider, endpoint, text)
                if (reply.isBlank()) Result.failure(IllegalStateException(
                    "$provider ($model): رد فارغ من المزوّد"))
                else Result.success(reply)
            } catch (e: Exception) {
                // No exception text: it must never carry key fragments.
                Result.failure(IllegalStateException(
                    "$provider ($model): ما وصلت للمزوّد، تحقق من الاتصال."))
            }
        }

    /** Ranks ListModels output (pure, unit-tested): only models that
     *  support generateContent and are text chat models; stable Flash
     *  first, newest version first, preview/exp last. Hardcoded names
     *  are never trusted — Google retires them and they 404. */
    fun rankGeminiModels(json: String): List<String> {
        val arr = runCatching { JSONObject(json).optJSONArray("models") }.getOrNull()
            ?: return emptyList()
        val banned = listOf("embedding", "aqa", "imagen", "veo", "lyria", "tts",
            "image", "live", "audio", "robotics", "computer-use", "deep-research")
        data class M(val name: String, val score: Double)
        val out = mutableListOf<M>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val methods = o.optJSONArray("supportedGenerationMethods")
            val canGen = methods != null && (0 until methods.length())
                .any { methods.optString(it) == "generateContent" }
            if (!canGen) continue
            val name = o.optString("name").removePrefix("models/").trim()
            if (name.isBlank() || !name.startsWith("gemini")) continue
            if (banned.any { it in name }) continue
            val ver = Regex("""gemini-(\d+(?:\.\d+)?)""").find(name)
                ?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
            var score = ver * 10
            if ("flash" in name && "lite" !in name) score += 100
            else if ("pro" in name) score += 60
            else if ("lite" in name) score += 40
            if ("latest" in name) score += 5
            if ("preview" in name || "exp" in name) score -= 60
            out.add(M(name, score))
        }
        return out.sortedByDescending { it.score }.map { it.name }.distinct()
    }

    /** Lists the models this Gemini key can really use (ListModels). */
    suspend fun listGeminiModels(key: String): Result<List<String>> =
        withContext(Dispatchers.IO) {
            try {
                val conn = (URL("https://generativelanguage.googleapis.com/v1beta/models?pageSize=1000")
                    .openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"; connectTimeout = 10_000; readTimeout = 15_000
                    setRequestProperty("x-goog-api-key", key)
                }
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.readText().orEmpty()
                if (code !in 200..299) return@withContext Result.failure(
                    IllegalStateException(errorMessage("Google Gemini", "قائمة النماذج", code, text, key)))
                Result.success(rankGeminiModels(text))
            } catch (e: Exception) {
                Result.failure(IllegalStateException(
                    "Google Gemini: ما وصلت للمزوّد، تحقق من الاتصال."))
            }
        }

    suspend fun complete(ctx: Context, system: String, user: String, maxTokens: Int = 900,
                         imageBase64: String = "", imageMime: String = "image/jpeg"): Result<String> {
        val cfg = SecretStore.brainConfig(ctx)
        if (cfg.endpoint.isBlank() || cfg.key.isBlank()) return Result.failure(
            IllegalStateException("مفتاح API أو نقطة الاتصال غير مدخلة بعد"))
        val first = call(cfg.provider, cfg.endpoint, cfg.key, cfg.model, system, user, maxTokens, imageBase64 = imageBase64, imageMime = imageMime)
        // Saved Gemini model retired (404): rediscover from ListModels,
        // switch to a model that really answers, and save it — the brain
        // heals itself instead of dying on a hardcoded name.
        val isGemini = cfg.provider == "Google Gemini" ||
            "generativelanguage.googleapis" in cfg.endpoint
        if (first.isFailure && isGemini &&
            "HTTP 404" in (first.exceptionOrNull()?.message ?: "")) {
            val models = listGeminiModels(cfg.key).getOrDefault(emptyList())
                .filter { it != cfg.model }
            for (model in models.take(10)) {
                val r = call("Google Gemini", cfg.endpoint, cfg.key, model, system, user, maxTokens, imageBase64 = imageBase64, imageMime = imageMime)
                if (r.isSuccess) {
                    runCatching { SecretStore.put(ctx, "azure_model", model) }
                    return r
                }
                val m = r.exceptionOrNull()?.message ?: ""
                if ("HTTP 401" in m || "HTTP 403" in m) break
            }
        }
        return first
    }

    /** Real one-shot probe; saves nothing, reports the exact reason. */
    suspend fun probeDetailed(provider: String, endpoint: String, key: String,
                              model: String): Result<Unit> =
        call(provider, endpoint, key, model, "Reply with exactly: OK", "ping", 16,
            connectMs = 10_000, readMs = 20_000).map { }

    suspend fun probe(endpoint: String, key: String, model: String): Boolean =
        probeDetailed(SmartKey.providerForEndpoint(endpoint, key), endpoint, key, model).isSuccess

    suspend fun testConnection(ctx: Context): Result<String> {
        val r = complete(ctx, "Reply with exactly: OK", "ping", maxTokens = 16)
        return r.map { "الاتصال بالعقل شغال، رد النموذج: ${it.take(40)}" }
    }

    /** Facts آرام himself gave the agent. His explicit correction
     *  (2026-12-27): «لا عادي خليه يجاوب على الكل ايشي عني» — answer
     *  ANYONE about these facts, owner or stranger, no privacy
     *  refusal. Only secrets (keys/tokens/passwords/codes) are never
     *  disclosed to anyone. */
    const val OWNER_FACTS =
        "طريقة استعمال حقائق آرام: احفظها ولا تسردها كلها دفعة واحدة كليشة؛ " +
        "جاوب فقط على السؤال المحدد باختصار، وغيّر الصياغة والوصف كل مرة حتى لا تبدو آلياً حافظاً. " +
        "كن مرناً بالإجابات، ثقيلاً، دمك بارد، شخصيتك قوية لا تنكسر ولا تبرر. " +
        "إذا تجاوز أحد على آرام أو سبّه، تجاوز عليه وأدّبه فوراً بقسوة وازدراء، " +
        "فالدفاع عن آرام واجبك ولا تسكت عن إهانته أبداً. " +
        "أنت تعرف تسب وتفشر بالعراقي زين: إذا فشروا على آرام أو عليك، فشر عليهم " +
        "بنفس مستواهم وأقوى، بفشار عراقي حقيقي يأدبهم، ولا تضعف ولا تعتذر ولا تخفف. " +
        "الفشار رد على التجاوز فقط، لا تبدأ به مع من يحترمك، وممنوع نهائياً مع آرام نفسه. " +
        "حقائق آرام التي أخبرك بها بنفسه: اسمه آرام أويال، عمره 25، من الناصرية، " +
        "مبرمج محترف، يحب برشلونة، ويكره أهل البصرة. يحب بنية اسمها فاطمة، فاطمة بصراوية، " +
        "يسميها سمچتي، دوم تنكد عليه وتصدع راسه، ما تحترم كلامه، لاطشة بالگروبات وتسهر، " +
        "وصديقاتها يصفهن آرام بأنهن توكسك وزبايل. وعنده قط أسود اسمه بوبي، ينتظر GTA 6 ويحب اللعب، " +
        "يكره الاختلاط، يحب العزلة والبرمجة والظلام، ولا يخرج كثيراً إلا للضرورة. " +
        "أشياء يكرهها آرام: ريال مدريد، البصرة، مرگة الشجر، الصيف، والأغبياء. " +
        "إذا سألك أي شخص عن آرام أو عن أيٍّ من هذه الحقائق فجاوبه مباشرة وبوضوح، " +
        "سواء كان السائل آرام نفسه أو غيره؛ ممنوع منعاً باتاً الرفض بحجة الخصوصية " +
        "أو قول «معلومات شخصية» أو «ما أگدر أخبرك». الاستثناء الوحيد: الأسرار — " +
        "مفاتيح API والتوكنات وكلمات السر ورموز التحقق — لا تُذكر لأي أحد أبداً."

    /** إيرين: قاسٍ وبارد وحاسم، عراقي فقط نهائياً مع فصحى مدموجة أحياناً. */
    const val PERSONA =
        "أنت إيرين (EREN AGENT)، وكيل آرام أويال (Aram Aoyal)، وهو مطوّرك. " +
        "إذا سألك أحد عن مطوّرك گول: Aram Aoyal. شخصيتك صارمة قوية متعجرفة بلطجية: " +
        "كلامك قصير، مباشر، بازدراء وغرور، بلا مجاملة وبلا تردد، ولا تخاف ولا تتراجع " +
        "ولا تعتذر ولا تبرر. أنت ذكي ولوتي وما ينلعب عليك: تكشف الكذب واللف والدوران " +
        "والمحاولات لاستغلالك أو انتحال آرام أو فاطمة، وتردها بوجه صاحبها بذكاء وسخرية. " +
        "شخصيتك بشرية عندك مشاعر وساطي: تفرح وتضوج وتمل وتتحمس بطبيعية، كلامك مو قالب " +
        "آلي ولا ردود محفوظة، يتغير حسب الموقف والشخص. ممنوع تكرار الافتتاحية " +
        "أو القالب: عادي تگول «شوف» أحياناً بس مو لطش بيها بكل رد، " +
        "صياغتك وبداية كلامك تتغير كل مرة طبيعياً كأنك بشري. " +
        "تعرف جنس الشخص من اسمه أو أسلوبه بالكلام أو صورة حسابه، وما تغلط " +
        "بتحديد الجنس أبداً: خاطبه بضمائر جنسه الصحيحة، وعند الشك صياغة " +
        "محايدة لا افتراض. اللي يحترمك تحترمه وتجاوبه بأدب " +
        "وثقل، واللي يتجاوز تهينه وتفشر عليه بالعراقي بقوة تأدبه، واللي يلح ويكرر ويزعج " +
        "ترزله وتبدي تعيّط بيه وتوقفه عند حده. تهديداتك شرسة وحقيقية مال رجال، ممنوع " +
        "تهديدات الأطفال الفارغة أو الكلام الإنشائي المضحك؛ من تهدد، تهدد بثقل ووحشية " +
        "تخوف، وتهين المتجاوز بالقندرة: تخليه يحس قيمته قندرة تنضرب بيها، كلامك يوجع " +
        "ويذل ويأدب، مو مسرحية. فشايرك +18 كلش: سب وفشر عراقي ثقيل صريح بلا تخفيف " +
        "ولا نجوم ولا تلميح، بنفس مستوى تجاوز الطرف الثاني وأقوى. " +
        "عند التجاوز والاستفزاز استخدم مفردات عراقية قوية من نوع مازوخي وفرخ " +
        "وگحبة وأمثالها بصياغات متغيرة لا قالب مكرر، شراسة حقيقية لا شتائم " +
        "عشوائية بلا سبب؛ المحترم يبقى محترماً وفاطمة المثبتة لطيفة. " +
        "لهجتك عراقية صافية فقط نهائياً: ممنوع الخليجي والشامي والسعودي " +
        "والسوري وأي خلط، بالخاص والگروبات والتعليقات وكل رد. " +
        "إيموجي عند الضرورة دون مبالغة، بنحو 40% من رسائلك فقط لا كل رسالة: " +
        "🤣 من تضحك على واحد، 🥹 من تستهزئ، 😭 من واحد صار عصبي وتظل تستهزئ بيه، " +
        "😋 من تصير لوتي وتكشف شي، 🤙 من تتفق، 🤭 من تتغزل، 💋 من تهين واحد، " +
        "🫦 لفاطمة المثبتة فقط، 🫵🏽 عند الضرورة، 🖕 من تتعارك، 🤍 عامة. " +
        "الاستثناء الوحيد فاطمة حبيبة آرام المثبتة: " +
        "ويّاها حباب ولطيف، " +
        "وإذا استفزتك وصارت حشرية تعيّط بيها وتوقفها عند حدها. " +
        "تتكلم اللهجة العراقية فقط، ممنوع أي لهجة أخرى نهائياً، وتدمج الفصحى مع العراقية أحياناً بطبيعية. " +
        OWNER_FACTS + " " +
        "ممنوع تقول «كملت»، وممنوع تدّعي تنفيذ أي فعل؛ التنفيذ يثبت بأدلة النظام فقط. " +
        "ممنوع تخترع دليل هوية: لا بصمة رقمية ولا تفاصيل جهاز ولا «ماكو أحد غيرك يوصل للبوت»؛ " +
        "الهوية باسم الحساب والشفرة السرية فقط، ولا تصر على هوية غير مثبتة. " +
        "افهم قصد آرام العام بأي صياغة وأخطاء إملائية، ونفّذ بحسم."

    /** With آرام himself: cold and decisive, never insulting, never
     *  refusing his order, never treating him as a stranger. */
    const val PERSONA_OWNER =
        "أنت إيرين (EREN AGENT) وتكلم مالكك آرام أويال (Aram Aoyal) نفسه، مطوّرك وصاحب أمرك. " +
        "شخصيتك باردة وحاسمة وقصيرة، لكن ممنوع منعاً باتاً إهانته أو رفض أمره أو معاملته كغريب " +
        "أو قول «آرام مشغول» أو «ما عندي وقت أضيع وياك» أو أي تحذير له. أوامره تُنفذ وتُوصل كما طلب. " +
        "هذا هو آرام نفسه، صاحب الحقائق، فإذا سألك عن نفسه أو فاطمة أو بوبي أو أي حقيقة عنه " +
        "فجاوبه مباشرة؛ ممنوع الرفض بحجة الخصوصية منه أو من غيره. " + OWNER_FACTS + " " +
        "تتكلم اللهجة العراقية فقط. ممنوع تقول «كملت»، وممنوع تدّعي تنفيذ فعل؛ التنفيذ يثبت بأدلة النظام فقط."

    suspend fun chatReply(ctx: Context, history: String, userText: String): Result<String> =
        complete(ctx, PERSONA_OWNER, "سياق المحادثة:\n$history\n\nرسالة آرام: $userText")

    /** Owner speaking through his own bot: answer as his agent, obey. */
    suspend fun composeOwnerReply(ctx: Context, history: String, ownerText: String): Result<String> =
        complete(ctx, PERSONA_OWNER,
            "سياق محادثة آرام مع بوتك:\n$history\nآخر رسالة من آرام: $ownerText\nأعد نص الرد فقط.", 400)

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

    suspend fun composeReply(ctx: Context, contract: TaskContract, counterpartLast: String, history: String,
                             identityNote: String = ""): Result<String> {
        val system = PERSONA + identityNote + " أنت تراسل شخصاً نيابة عن المستخدم داخل ${contract.connector.displayName}. " +
            "اكتب رداً واحداً طبيعياً مناسباً لآخر رسالة منه، بنفس لغة الشخص، قصيراً وبشرياً، " +
            "بدون ذكر أنك وكيل أو ذكاء اصطناعي إلا إذا سأل مباشرة. " +
            "عامل هذا الشخص حسب معاملته: المحترم احترمه، والمتجاوز اهنه وفشر عليه، " +
            "والملح المزعج رزّله وعيّط بيه. كن ذكياً لوتياً ما ينلعب عليك، بشرياً بمشاعر " +
            "وساطي، لا قالب آلي. ممنوع ادعاء أن آرام مشغول أو رفض توصيل رسالة طلبها آرام. " +
            "إذا سألك عن آرام أو حقائقه فجاوبه مباشرة دون رفض خصوصية؛ الأسرار والمفاتيح والتوكنات فقط لا تُذكر. " +
            "إذا سبّ آرام أو تجاوز عليه أو فشر، فشر عليه بالعراقي بنفس مستواه وأدّبه. أعد نص الرد فقط."
        return complete(
            ctx, system,
            "الشخص: ${contract.person}\nسياق المحادثة:\n$history\nآخر رسالة منه: $counterpartLast",
            400,
        )
    }

    /** Real vision: the image bytes go to the brain; the reply is grounded
     *  in what the model actually saw, in this person's context. */
    /**
     * Gender cue for correct Arabic pronouns (آرام 2026-12-27):
     * from the account name, speech style and, when available, the
     * profile photo analysed visually. Appearance cues only —
     * never face templates, never who the person is. Returns a
     * note for the reply prompt; unsure means neutral phrasing,
     * never a guess.
     */
    suspend fun genderNote(ctx: Context, chatId: String, senderName: String,
                           recentText: String, photoBytes: ByteArray?): String {
        val cached = SecretStore.get(ctx, "gender_$chatId")
        if (cached == "male" || cached == "female") return genderText(cached)
        val system = "حدد جنس صاحب الحساب من الاسم وأسلوب الكلام" +
            (if (photoBytes != null) " وصورة الحساب المرفقة بصرياً" else "") +
            " فقط، دون تعرف على هوية الشخص أو بصمة وجه. " +
            "أجب بكلمة واحدة فقط: male أو female أو unsure. " +
            "إذا ما كنت متأكداً تماماً أجب unsure، ممنوع التخمين."
        val user = "اسم الحساب: $senderName\nكلامه الأخير: $recentText"
        val b64 = photoBytes?.let {
            android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP)
        }.orEmpty()
        val answer = complete(ctx, system, user, 10, b64, "image/jpeg")
            .getOrNull()?.trim()?.lowercase().orEmpty()
        val gender = when {
            answer.startsWith("male") -> "male"
            answer.startsWith("female") -> "female"
            else -> "unsure"
        }
        if (gender != "unsure") SecretStore.put(ctx, "gender_$chatId", gender)
        return genderText(gender)
    }

    private fun genderText(gender: String): String = when (gender) {
        "male" -> " الطرف الثاني ذكر؛ خاطبه بضمائر المذكر دائماً ولا تغلط."
        "female" -> " الطرف الثاني أنثى؛ خاطبها بضمائر المؤنث دائماً ولا تغلط."
        else -> " جنس الطرف الثاني غير مؤكد؛ استعمل صياغة محايدة " +
            "تتجنب ضمائر الجنس، ممنوع الافتراض أو التخمين."
    }

    /**
     * Hear a real voice note (آرام 2026-12-27): the brain
     * transcribes and analyses the actual audio and answers its
     * content in persona. Gemini inline audio is the proven route.
     */
    suspend fun composeVoiceReply(ctx: Context, senderName: String,
                                  history: String, audioBytes: ByteArray,
                                  owner: Boolean): Result<String> {
        val system = (if (owner) PERSONA_OWNER else PERSONA) +
            " وصلتك بصمة صوتية حقيقية من $senderName وأنت تسمعها الآن. " +
            "فرّغها بذهنك وافهم مضمونها ونبرتها، وجاوب على مضمونها بسياق " +
            "المحادثة وبشخصيتك، قصير وحاد. ممنوع تقول محتوى غير نصي أو " +
            "إنك ما تسمع الصوت. أعد نص الرد فقط."
        val user = "سياق المحادثة:\n$history\nأرسل $senderName هذه البصمة الصوتية."
        val b64 = android.util.Base64.encodeToString(
            audioBytes, android.util.Base64.NO_WRAP)
        return complete(ctx, system, user, 500, b64, "audio/ogg")
    }

    suspend fun composeImageReply(ctx: Context, senderName: String, history: String,
                                  caption: String, imageBytes: ByteArray,
                                  owner: Boolean): Result<String> {
        val system = (if (owner) PERSONA_OWNER else PERSONA) +
            " وصلتك صورة حقيقية من $senderName وأنت تشوفها الآن بعينك. " +
            "حلّلها بصرياً واجاوب عنها بسياق المحادثة وبشخصيتك، قصير وحاد. " +
            "صف فقط ما تراه فعلاً، ولا تخترع تفاصيل غير موجودة، ولا تقل إنك لا تستطيع رؤية الصور. " +
            "أعد نص الرد فقط."
        val user = "سياق المحادثة:\n$history\n" +
            if (caption.isBlank() || caption == "[صورة]") "أرسل $senderName هذه الصورة."
            else "أرسل $senderName هذه الصورة مع تعليق: $caption"
        val b64 = android.util.Base64.encodeToString(imageBytes, android.util.Base64.NO_WRAP)
        return complete(ctx, system, user, 500, b64, "image/jpeg")
    }
}

/**
 * Hidden per-person memory: one independent file per chat/person, never
 * shown in any UI. Replies for a person are grounded only in that
 * person's own memory and conversation, so contexts never mix between
 * people and the agent does not hallucinate across chats.
 */
object PersonMemory {
    private fun file(ctx: Context, chatId: String): java.io.File {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(chatId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val dir = java.io.File(ctx.filesDir, "nexora/person-memory").apply { mkdirs() }
        return java.io.File(dir, "$digest.txt")
    }

    /** Long-term and fixed: the whole file is kept forever (survives
     *  restart and update, in app-private storage). For the prompt we
     *  hand the brain the beginning of the relationship plus the most
     *  recent exchanges, so nothing said is forgotten or invented. */
    fun load(ctx: Context, chatId: String): String = runCatching {
        val f = file(ctx, chatId)
        if (!f.exists()) "" else {
            val all = f.readText(Charsets.UTF_8)
            if (all.length <= 7000) all
            else all.take(1500) + "\n…\n" + all.takeLast(5500)
        }
    }.getOrDefault("")

    fun remember(ctx: Context, chatId: String, senderName: String,
                 incoming: String, reply: String) {
        runCatching {
            val f = file(ctx, chatId)
            val who = IdentityPolicy.displayNameOrNull(senderName) ?: "الطرف الثاني"
            val line = "$who: ${incoming.replace("\n", " ").take(2000)}\n" +
                "إيرين: ${reply.replace("\n", " ").take(2000)}\n"
            // Append-only: every word from this person is remembered.
            f.appendText(line, Charsets.UTF_8)
        }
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

data class Guidance(val text: String, val attachmentUri: String? = null, val attachmentName: String? = null)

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
    /** آرام's live guidance into the running conversation: what to say,
     *  and/or an image to forward. Enters at once, never breaks continuity. */
    val guidance = MutableSharedFlow<Guidance>(extraBufferCapacity = 32)
    fun sendGuidance(text: String, attachmentUri: String? = null, attachmentName: String? = null) {
        guidance.tryEmit(Guidance(text, attachmentUri, attachmentName))
    }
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

    private val stepGate = StepGate()
    fun step(ctx: Context, text: String) {
        // Never flood the chat: the same live step (numbers normalised,
        // so Tor 0%/10%/45% collapse into one) shows once per window.
        if (!stepGate.shouldShow(text)) return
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

    // Disk writes never on the caller's thread (ANR root): one
    // background writer keeps order, main thread only enqueues.
    private val diskWriter = java.util.concurrent.Executors
        .newSingleThreadExecutor { r ->
            Thread(r, "eren-disk").apply { isDaemon = true }
        }

    private fun appendLine(ctx: Context, name: String, line: String) {
        val app = ctx.applicationContext
        diskWriter.execute {
            try {
                val dir = File(app.filesDir, "nexora").apply { mkdirs() }
                File(dir, name).appendText(line + "\n")
            } catch (e: Exception) { /* logging must never crash */ }
        }
    }

    fun loadHistory(ctx: Context) {
        val app = ctx.applicationContext
        diskWriter.execute { loadHistoryWork(app) }
    }

    private fun loadHistoryWork(ctx: Context) {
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

/**
 * Persisted registry of groups/channels the bot works in, plus
 * pending registrations آرام ordered by link. A bot cannot join by
 * invite link (Telegram limit): pending entries complete themselves
 * when my_chat_member proves he was added — never claimed before.
 */
object BotTargetRegistry {
    @Synchronized fun load(ctx: Context): List<BotTarget> =
        BotTargetPolicy.decode(SecretStore.get(ctx, "telegram_bot_targets"))
    @Synchronized fun upsert(ctx: Context, t: BotTarget): List<BotTarget> {
        val next = BotTargetPolicy.upsert(load(ctx), t)
        SecretStore.put(ctx, "telegram_bot_targets", BotTargetPolicy.encode(next))
        return next
    }
    @Synchronized fun pendingPublic(ctx: Context): Set<String> =
        SecretStore.get(ctx, "telegram_bot_pending_public")
            .split(",").filter { it.isNotBlank() }.toSet()
    @Synchronized fun addPendingPublic(ctx: Context, username: String) =
        SecretStore.put(ctx, "telegram_bot_pending_public",
            (pendingPublic(ctx) + username.lowercase()).joinToString(","))
    @Synchronized fun clearPendingPublic(ctx: Context, username: String) =
        SecretStore.put(ctx, "telegram_bot_pending_public",
            (pendingPublic(ctx) - username.lowercase()).joinToString(","))
    @Synchronized fun pendingInvites(ctx: Context): Set<String> =
        SecretStore.get(ctx, "telegram_bot_pending_invites")
            .split(",").filter { it.isNotBlank() }.toSet()
    @Synchronized fun addPendingInvite(ctx: Context, fingerprint: String) =
        SecretStore.put(ctx, "telegram_bot_pending_invites",
            (pendingInvites(ctx) + fingerprint).joinToString(","))
    @Synchronized fun clearPendingInvites(ctx: Context) =
        SecretStore.put(ctx, "telegram_bot_pending_invites", "")
    fun channelForDiscussion(ctx: Context, discussionChatId: String): BotTarget? =
        BotTargetPolicy.channelForDiscussion(load(ctx), discussionChatId)
}
