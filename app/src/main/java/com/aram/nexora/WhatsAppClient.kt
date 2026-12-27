package com.aram.nexora

import android.content.Context
import kotlinx.coroutines.flow.Flow

/**
 * WhatsApp linked-device protocol layer.
 *
 * Honest state (2026-12-26): there is no maintained WhatsApp
 * linked-device library usable as an Android/Gradle dependency.
 * whatsmeow (Go, MPL-2.0) is the maintained implementation, but it
 * needs a gomobile AAR built in CI (Go + NDK step in the workflow),
 * which the current workflow does not have and the integration cannot
 * push. Baileys needs a Node runtime; Cobalt needs Java 25.
 *
 * So this layer implements the full client contract + pairing state
 * honestly: it never claims Connected, never launches WhatsApp, and
 * tells آرام the exact blocker. The moment the workflow gains the
 * gomobile step, only [engine] below is swapped for the whatsmeow
 * bridge — dashboard, contracts, live room and evidence stay as-is.
 */
class WhatsAppProtocolClient(private val ctx: Context) : ChatProtocolClient {
    override val connector = ConnectorId.WHATSAPP
    private val bus = ProtoEventBus()
    override val events: kotlinx.coroutines.flow.SharedFlow<ProtoEvent> = bus.events

    @Volatile private var state = LoginState(
        LoginStage.DEFERRED,
        "ربط واتساب كجهاز مرتبط يحتاج خطوة بناء إضافية بالمستودع (whatsmeow) لم تُفعَّل بعد. لن أفتح واتساب ولن أدّعي اتصالاً غير حقيقي.",
    )

    override fun loginState(): LoginState = state

    override suspend fun start(): LoginState {
        bus.emit(ProtoEvent.LoginChanged(state))
        return state
    }

    private fun blocked(): Result<Unit> = Result.failure(IllegalStateException(state.detail))

    override suspend fun submitPhone(phone: String): Result<Unit> = blocked()
    override suspend fun submitCode(code: String): Result<Unit> = blocked()
    override suspend fun submitPassword(password: String): Result<Unit> = blocked()

    override suspend fun chats(limit: Int): Result<List<ProtoChat>> =
        Result.failure(IllegalStateException(state.detail))

    override suspend fun searchChats(query: String): Result<List<ProtoChat>> =
        Result.failure(IllegalStateException(state.detail))

    override suspend fun history(chatId: String, limit: Int): Result<List<ProtoMessage>> =
        Result.failure(IllegalStateException(state.detail))

    override suspend fun sendText(chatId: String, text: String): Result<String> =
        Result.failure(IllegalStateException(state.detail))

    override fun stop() { /* nothing running; pairing engine not built yet */ }
}
