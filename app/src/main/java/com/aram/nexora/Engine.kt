package com.aram.nexora

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Background agent engine (VELMARA 2.0). آرام's conditions:
 * ممنوع ينقلني للتطبيق — orders are written in لوحة التحكم and executed
 * over each service's protocol inside this app; غرفة المراقبة shows the
 * agent's own work surface Live. No Accessibility, no launching apps,
 * no WebView sessions.
 */
object AgentEngine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var liveJob: Job? = null
    private var telegram: TelegramProtocolClient? = null
    private var whatsapp: WhatsAppProtocolClient? = null

    fun clientFor(ctx: Context, connector: ConnectorId): ChatProtocolClient? = when (connector) {
        ConnectorId.TELEGRAM -> telegram ?: TelegramProtocolClient(ctx.applicationContext)
            .also { telegram = it; watchLogin(ctx, it) }
        ConnectorId.WHATSAPP -> whatsapp ?: WhatsAppProtocolClient(ctx.applicationContext)
            .also { whatsapp = it; watchLogin(ctx, it) }
        else -> null
    }

    private fun watchLogin(ctx: Context, client: ChatProtocolClient) {
        scope.launch {
            client.events.collect { event ->
                when (event) {
                    is ProtoEvent.LoginChanged -> {
                        AppState.loginStates.value =
                            AppState.loginStates.value + (client.connector to event.state)
                        when (event.state.stage) {
                            LoginStage.READY -> {
                                AppState.setConnector(ConnectorState(client.connector,
                                    ConnectorPhase.CONNECTED,
                                    event.state.accountName.ifBlank { "متصل بحسابك" },
                                    System.currentTimeMillis()))
                                AppState.statusLine.value = "Connected ${client.connector.displayName}"
                                AppState.step(ctx, "Connected ${client.connector.displayName}" +
                                    if (event.state.accountName.isNotBlank())
                                        " — ${event.state.accountName}" else "")
                                refreshChats(ctx, client)
                            }
                            LoginStage.FAILED -> fail(ctx, client.connector, event.state.detail)
                            LoginStage.WAIT_PHONE, LoginStage.WAIT_CODE,
                            LoginStage.WAIT_PASSWORD, LoginStage.WAIT_PAIRING,
                            LoginStage.NEEDS_SETUP -> {
                                AppState.setConnector(ConnectorState(client.connector,
                                    ConnectorPhase.CONNECTING, event.state.detail))
                                AppState.requestedScreen.value = AppScreen.SETTINGS
                            }
                            else -> Unit
                        }
                    }
                    is ProtoEvent.Step -> AppState.step(ctx, event.text)
                    is ProtoEvent.MessageArrived -> {
                        val cur = AppState.liveChat.value
                        if (cur != null && cur.id == event.message.chatId &&
                            AppState.liveMessages.value.none { it.id == event.message.id }) {
                            AppState.liveMessages.value =
                                AppState.liveMessages.value + event.message
                        }
                    }
                    is ProtoEvent.MessageSent -> Unit
                }
            }
        }
    }

    private fun refreshChats(ctx: Context, client: ChatProtocolClient) {
        scope.launch {
            client.chats().onSuccess { chats ->
                AppState.liveChats.value = chats
                AppState.liveFrame("protocol", client.connector,
                    "محادثات ${client.connector.displayName}",
                    chats.take(10).map { "• ${it.title}" +
                        if (it.unread > 0) " (${it.unread})" else "" })
            }
        }
    }

    /** Continuous Live frames of the agent's own protocol work surface. */
    fun startLiveBroadcast(contract: TaskContract?, title: String) {
        liveJob?.cancel()
        val connector = contract?.connector
        AppState.liveFrame("protocol", connector, title,
            listOf("بدأ بث سطح عمل الوكيل داخل ${AppIdentity.NAME}…"))
        liveJob = scope.launch {
            while (true) {
                delay(250)
                val cur = AppState.liveStream.value
                if (!cur.streaming || AppState.stopLatched.value) break
                AppState.liveFrame("protocol", connector, cur.title, cur.lines, cur.progressPercent)
            }
        }
    }

    fun stopLiveBroadcast(note: String) {
        liveJob?.cancel(); liveJob = null
        AppState.stopLiveStream(note)
    }

    fun stopAll(ctx: Context, reason: String) {
        AppState.stopLatched.value = true
        job?.cancel(); job = null
        stopLiveBroadcast("توقف البث")
        val active = AppState.activeContract.value
        AppState.activeContract.value = null
        AppState.statusLine.value = "متوقف"
        if (active != null) {
            AppState.step(ctx, "توقفت فوراً عن مهمة ${active.connector.displayName}. $reason")
        }
        AgentForegroundService.stop(ctx)
    }

    fun clearStopForNewOrder() { AppState.stopLatched.value = false }

    fun setupState(ctx: Context): SetupState = SetupState(
        brainReady = SecretStore.brainReady(ctx),
        telegramReady = SecretStore.telegramReady(ctx),
        proxyConfigured = SecretStore.proxyConfigured(ctx),
        youtubeLinked = SecretStore.youtubeOAuthReady(ctx),
    )

    /** Connect inside VELMARA only. Never launches the real app. */
    fun connect(ctx: Context, connector: ConnectorId) {
        clearStopForNewOrder()
        if (connector == ConnectorId.INSTAGRAM) {
            AppState.setConnector(ConnectorState(connector, ConnectorPhase.DISCONNECTED, "قريباً"))
            AppState.addMessage(ctx, false, "إنستغرام قريباً — تركته لاحقاً بأمرك.")
            return
        }
        val missing = RequirementGate.missingForConnect(connector, setupState(ctx))
            .filter { it != Requirement.YOUTUBE_LINK }
        if (missing.isNotEmpty()) {
            AppState.setConnector(ConnectorState(connector, ConnectorPhase.DISCONNECTED,
                "بانتظار الإعداد"))
            AppState.showSetupOnce(ctx, missing)
            AppState.requestedScreen.value = AppScreen.SETTINGS
            return
        }
        AppState.clearSetup()
        AppState.setConnector(ConnectorState(connector, ConnectorPhase.CONNECTING, "جارٍ الاتصال…"))
        AppState.statusLine.value = "Connecting ${connector.displayName}"
        val contract = TaskContract("connect-" + System.currentTimeMillis(),
            "اتصال", connector, action = AgentAction.OPEN)
        startLiveBroadcast(contract, "الاتصال بـ${connector.displayName} من داخل ${AppIdentity.NAME}")
        job?.cancel()
        job = scope.launch {
            try {
                if (connector == ConnectorId.YOUTUBE) connectYouTube(ctx)
                else clientFor(ctx, connector)?.start()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(ctx, connector, "تعذر الاتصال: ${e.message}")
            } finally {
                if (AppState.connectors.value[connector]?.phase != ConnectorPhase.CONNECTING) {
                    stopLiveBroadcast("انتهى الاتصال")
                }
            }
        }
    }

    private suspend fun connectYouTube(ctx: Context) {
        if (!SecretStore.youtubeOAuthReady(ctx)) {
            AppState.setConnector(ConnectorState(ConnectorId.YOUTUBE,
                ConnectorPhase.DISCONNECTED, "بانتظار الإعداد"))
            AppState.showSetupOnce(ctx, listOf(Requirement.YOUTUBE_LINK))
            return
        }
        val channel = YouTubeApi.myChannel(ctx).getOrElse {
            fail(ctx, ConnectorId.YOUTUBE, "فشل التحقق من قناتك: ${it.message}")
            return
        }
        AppState.setConnector(ConnectorState(ConnectorId.YOUTUBE, ConnectorPhase.CONNECTED,
            channel.title, System.currentTimeMillis()))
        AppState.statusLine.value = "Connected YouTube"
        AppState.liveFrame("protocol", ConnectorId.YOUTUBE, "قناتك: ${channel.title}",
            listOf("المشتركون: ${channel.subscriberCount.ifBlank { "غير معلن" }}",
                "الفيديوهات: ${channel.videoCount}"), 100)
        AppState.step(ctx, "Connected YouTube — ${channel.title}")
    }

    private fun fail(ctx: Context, connector: ConnectorId, reason: String) {
        if (reason.isBlank()) return
        AppState.setConnector(ConnectorState(connector, ConnectorPhase.FAILED, reason))
        AppState.statusLine.value = "Failed ${connector.displayName}"
        if (AppState.noticeGate.shouldShow("fail:${connector.name}:$reason")) {
            AppState.addMessage(ctx, false, reason)
        }
    }

    fun execute(ctx: Context, contract: TaskContract) {
        clearStopForNewOrder()
        if (contract.connector == ConnectorId.INSTAGRAM) {
            AppState.addMessage(ctx, false, "إنستغرام قريباً — تركته لاحقاً بأمرك. لم يُنفَّذ شيء.")
            return
        }
        val missing = RequirementGate.missingForAction(contract, setupState(ctx))
        if (missing.isNotEmpty()) {
            AppState.showSetupOnce(ctx, missing)
            AppState.requestedScreen.value = AppScreen.SETTINGS
            return
        }
        AppState.clearSetup()
        job?.cancel()
        AppState.activeContract.value = contract
        AgentForegroundService.start(ctx, "ينفذ أمرك داخل ${contract.connector.displayName}")
        job = scope.launch {
            try {
                executeInternal(ctx, contract)
            } catch (e: CancellationException) {
                // «توقف» — already reported by stopAll.
            } catch (e: ConversationStopped) {
                // stop latch — already reported.
            } catch (e: Exception) {
                AppState.addMessage(ctx, false, "فشل التنفيذ: ${e.message}. لم أدّعِ نجاحاً.")
            } finally {
                if (AppState.activeContract.value?.id == contract.id) {
                    AppState.activeContract.value = null
                }
                stopLiveBroadcast("انتهت المهمة")
                AgentForegroundService.stop(ctx)
            }
        }
    }

    private suspend fun executeInternal(ctx: Context, contract: TaskContract) {
        when (contract.connector) {
            ConnectorId.YOUTUBE -> {
                if (contract.action == AgentAction.MESSAGE) {
                    AppState.addMessage(ctx, false,
                        "يوتيوب ما بيه مراسلة أشخاص. للتعليقات گولي: رد على التعليقات.")
                    return
                }
                startLiveBroadcast(contract, "أعمل على يوتيوب بالخلفية")
                YouTubeEngine.execute(ctx, contract)
            }
            ConnectorId.TELEGRAM, ConnectorId.WHATSAPP -> {
                val client = clientFor(ctx, contract.connector) ?: return
                startLiveBroadcast(contract, "أعمل داخل ${contract.connector.displayName}")
                val login = client.start()
                if (login.stage != LoginStage.READY) {
                    AppState.addMessage(ctx, false, login.detail.ifBlank {
                        "سجّل دخولك أولاً من الإعدادات." })
                    AppState.requestedScreen.value = AppScreen.SETTINGS
                    return
                }
                if (contract.action == AgentAction.OPEN_INBOX) {
                    val chats = client.chats().getOrElse {
                        AppState.addMessage(ctx, false, "تعذر فتح المحادثات: ${it.message}")
                        return
                    }
                    AppState.liveChats.value = chats
                    AppState.liveFrame("protocol", contract.connector, "المحادثات",
                        chats.take(12).map { "• ${it.title}" +
                            if (it.unread > 0) " (${it.unread} جديدة)" else "" })
                    AppState.addMessage(ctx, false,
                        "فتحت محادثات ${contract.connector.displayName} داخل ${AppIdentity.NAME}: " +
                            chats.take(8).joinToString("، ") { it.title })
                    AppState.requestedScreen.value = AppScreen.LIVE
                    return
                }
                val executor = ConversationExecutor(
                    client = client,
                    composeReply = { c, last, history ->
                        BrainClient.composeReply(ctx, c, last, history)
                    },
                    onStep = { AppState.step(ctx, it) },
                    onSurface = { chat, messages ->
                        AppState.liveChat.value = chat
                        AppState.liveMessages.value = messages
                        AppState.liveFrame("protocol", contract.connector,
                            chat?.let { "محادثة ${it.title}" } ?: "أعمل الآن",
                            messages.takeLast(10).map {
                                (if (it.outgoing) "أنا: " else "${chat?.title ?: ""}: ") + it.text
                            })
                    },
                    isStopped = { AppState.stopLatched.value },
                )
                val outcome = executor.execute(contract)
                if (outcome.ok) {
                    val evidence = Evidence(contract.id, contract.connector,
                        outcome.chat?.title, contract.message, outcome.sentIds.size,
                        verifiedInApp = outcome.sentIds.isNotEmpty(),
                        note = "messageIds=" + outcome.sentIds.joinToString(","))
                    AppState.logEvidence(ctx, evidence)
                    if (ContractGuard.claimAllowed(contract, evidence)) {
                        AppState.addMessage(ctx, false,
                            "تم — أرسلت إلى ${outcome.chat?.title} داخل ${contract.connector.displayName} " +
                                "ومعرف الرسالة ${outcome.sentIds.last()}.")
                    }
                } else {
                    AppState.addMessage(ctx, false, outcome.failure)
                }
            }
            ConnectorId.INSTAGRAM -> Unit
        }
    }

    /** Login steps from settings, inside VELMARA only. */
    fun submitLogin(ctx: Context, connector: ConnectorId, kind: String, value: String) {
        val client = clientFor(ctx, connector) ?: return
        scope.launch {
            val r = when (kind) {
                "phone" -> client.submitPhone(value)
                "code" -> client.submitCode(value)
                else -> client.submitPassword(value)
            }
            r.onFailure { AppState.addMessage(ctx, false, "فشل تسجيل الدخول: ${it.message}") }
        }
    }
}

class AgentForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            AgentEngine.stopAll(applicationContext, "أوقفته من الإشعار.")
            stopSelf()
            return START_NOT_STICKY
        }
        val text = intent?.getStringExtra("text") ?: "${AppIdentity.NAME} يعمل"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, AppIdentity.NAME, NotificationManager.IMPORTANCE_LOW))
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, AgentForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val openIntent = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(AppIdentity.NAME)
            .setContentText(text)
            .setContentIntent(openIntent)
            .addAction(0, "توقف", stopIntent)
            .setOngoing(true)
            .build()
        startForeground(7, notification)
        return START_STICKY
    }

    companion object {
        private const val CHANNEL = "nexora_agent"
        private const val ACTION_STOP = "com.aram.nexora.STOP"
        fun start(ctx: Context, text: String) {
            val i = Intent(ctx, AgentForegroundService::class.java).putExtra("text", text)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, AgentForegroundService::class.java))
        }
    }
}
