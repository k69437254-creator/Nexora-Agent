package com.aram.nexora

import org.junit.Assert.*
import org.junit.Test

class BrainTest {
    @Test fun everyKeyFormatDetectsOnlyItsProvider() {
        assertEquals(listOf("Google Gemini"),
            SmartKey.candidatesFor("AIzaSyExample").map { it.provider })
        assertEquals(listOf("Anthropic Claude"),
            SmartKey.candidatesFor("sk-ant-example").map { it.provider })
        assertEquals(listOf("OpenRouter"),
            SmartKey.candidatesFor("sk-or-example").map { it.provider })
        assertEquals(listOf("Groq"),
            SmartKey.candidatesFor("gsk_example").map { it.provider })
        assertEquals(listOf("xAI Grok"),
            SmartKey.candidatesFor("xai-example").map { it.provider })
        assertEquals(listOf("Perplexity"),
            SmartKey.candidatesFor("pplx-example").map { it.provider })
        assertEquals(listOf("OpenAI"),
            SmartKey.candidatesFor("sk-proj-example").map { it.provider })
        assertEquals(listOf("DeepSeek", "OpenAI"),
            SmartKey.candidatesFor("sk-example").map { it.provider })
        // New Google AI Studio auth keys (AQ.…) are Gemini only.
        assertEquals(listOf("Google Gemini"),
            SmartKey.candidatesFor("AQ.ExampleAuthKey").map { it.provider })
        assertTrue(SmartKey.isGeminiKey("AQ.ExampleAuthKey"))
        assertTrue(SmartKey.isGeminiKey("AIzaSyExample"))
        assertEquals("Google Gemini", SmartKey.providerForEndpoint("", "AQ.ExampleAuthKey"))
        // Unrecognised format: NO provider is probed (never sprayed).
        assertTrue(SmartKey.candidatesFor("unprefixed").isEmpty())
        assertTrue(SmartKey.candidatesFor("3jExampleAzureStyleKey").isEmpty())
        // Gemini has model fallbacks, native endpoint.
        val gemini = SmartKey.candidatesFor("AIzaSyExample").first()
        assertTrue(gemini.endpoint.contains("generativelanguage.googleapis.com"))
        assertTrue(gemini.models.size >= 3)
    }

    @Test fun legacyAzureDeepSeekMigratesAndShowsConnected() {
        val cfg = SecretStore.resolveBrain(mapOf(
            "azure_endpoint" to "https://example.cognitiveservices.azure.com/openai/v1",
            "azure_key" to "old-key"))
        assertEquals("Azure DeepSeek", cfg.provider)
        assertEquals("DeepSeek-V4-Pro", cfg.model)
        assertEquals("old-key", cfg.key)
    }

    @Test fun legacyAliasesFillGapsCanonicalWinsNothingCleared() {
        val cfg = SecretStore.resolveBrain(mapOf(
            "endpoint" to "https://api.deepseek.com/v1", "api_key" to "legacy",
            "azure_key" to "canonical", "model" to "deepseek-chat"))
        assertEquals("canonical", cfg.key)
        assertEquals("DeepSeek", cfg.provider)
        assertEquals("deepseek-chat", cfg.model)
        val empty = SecretStore.resolveBrain(emptyMap())
        assertEquals("", empty.key)
    }

    @Test fun geminiNativeRequestAndReply() {
        val req = BrainClient.buildRequest("Google Gemini",
            "https://generativelanguage.googleapis.com/v1beta", "AIzaX",
            "gemini-2.5-flash", "sys", "ping", 16)
        assertTrue(req.url.endsWith("/v1beta/models/gemini-2.5-flash:generateContent"))
        assertEquals("AIzaX", req.headers["x-goog-api-key"])
        assertTrue(req.body.contains("systemInstruction"))
        val reply = BrainClient.parseReply("Google Gemini", req.url,
            """{"candidates":[{"content":{"parts":[{"text":"OK"}]}}]}""")
        assertEquals("OK", reply)
    }

    @Test fun anthropicAndOpenAiShapes() {
        val a = BrainClient.buildRequest("Anthropic Claude",
            "https://api.anthropic.com/v1", "sk-ant-x", "claude-3-5-haiku-latest",
            "sys", "ping", 16)
        assertTrue(a.url.endsWith("/v1/messages"))
        assertEquals("sk-ant-x", a.headers["x-api-key"])
        assertEquals("OK", BrainClient.parseReply("Anthropic Claude", a.url,
            """{"content":[{"type":"text","text":"OK"}]}"""))
        val o = BrainClient.buildRequest("DeepSeek", "https://api.deepseek.com/v1",
            "sk-x", "deepseek-chat", "sys", "ping", 16)
        assertTrue(o.url.endsWith("/v1/chat/completions"))
        assertEquals("OK", BrainClient.parseReply("DeepSeek", o.url,
            """{"choices":[{"message":{"content":"OK"}}]}"""))
    }

    @Test fun preciseErrorNeverEchoesKey() {
        // Provider bodies echo masked key fragments; none may survive.
        val msg = BrainClient.errorMessage("Google Gemini", "gemini-2.5-flash", 400,
            """{"error":{"message":"API key not valid: AQ.SECRET****wxyz"}}""", "AQ.SECRETwxyz")
        assertTrue(msg.contains("HTTP 400"))
        assertTrue(msg.contains("Google Gemini"))
        assertFalse(msg.contains("SECRET"))
        assertFalse(msg.contains("wxyz"))
        assertFalse(msg.contains("AQ."))
        assertTrue(msg.length < 90)
        assertTrue(BrainClient.errorMessage("Groq", "m", 429, "{}", "k")
            .contains("الحصة"))
    }
}
