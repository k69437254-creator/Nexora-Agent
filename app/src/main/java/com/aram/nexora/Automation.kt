package com.aram.nexora

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Foreground automation for connectors without an official API. YouTube is
 * background-first over its official API (YouTube.kt) and is not driven
 * here unless آرام explicitly orders opening the app. The live broadcast
 * renders the agent's own work surface/perception inside ORVÉA — never a
 * MediaProjection capture of آرام's phone screen.
 */
class OrveaAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        instance = this
        AppState.accessibilityOn.value = true
        serviceInfo = serviceInfo.apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            notificationTimeout = 120
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString() ?: return
        if (pkg == packageName) return
        foregroundPackage = pkg
        val connector = ConnectorId.entries.firstOrNull { it.packageName == pkg }
        if (connector != null) {
            val texts = collectTexts().take(60)
            AppState.live.value = AppState.live.value.copy(
                connector = connector,
                foregroundPackage = pkg,
                screenTexts = texts,
                updatedAtMs = System.currentTimeMillis(),
            )
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        AppState.accessibilityOn.value = false
        super.onDestroy()
    }

    fun root(): AccessibilityNodeInfo? = rootInActiveWindow

    fun collectNodes(): List<AccessibilityNodeInfo> {
        val out = mutableListOf<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null || out.size > 600) return
            out.add(n)
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(root())
        return out
    }

    fun collectTexts(): List<String> = collectNodes()
        .mapNotNull { it.text?.toString()?.trim()?.ifBlank { null } }
        .distinct()

    /** Texts + content descriptions + view ids: the account-screen signals. */
    fun collectSignals(): List<String> = collectNodes().flatMap { n ->
        listOfNotNull(
            n.text?.toString()?.trim()?.ifBlank { null },
            n.contentDescription?.toString()?.trim()?.ifBlank { null },
            n.viewIdResourceName?.substringAfterLast('/')?.replace('_', ' '),
        )
    }.distinct()

    fun findByText(vararg needles: String): AccessibilityNodeInfo? {
        val nodes = collectNodes()
        return nodes.firstOrNull { n ->
            val hay = listOfNotNull(n.text?.toString(), n.contentDescription?.toString())
                .joinToString(" ").lowercase()
            needles.any { hay.contains(it.lowercase()) }
        }
    }

    fun clickNode(node: AccessibilityNodeInfo?): Boolean {
        var n = node
        while (n != null) {
            if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            n = n.parent
        }
        return false
    }

    fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun editableNodes(): List<AccessibilityNodeInfo> =
        collectNodes().filter { it.isEditable }

    /** Find a node by view-id fragment, content description or text. */
    fun findSearchButton(): AccessibilityNodeInfo? {
        val nodes = collectNodes()
        fun hay(n: AccessibilityNodeInfo) = listOfNotNull(
            n.viewIdResourceName, n.contentDescription?.toString(), n.text?.toString(),
        ).joinToString(" ").lowercase()
        return nodes.firstOrNull { n ->
            val h = hay(n)
            !n.isEditable && (h.contains("search") || h.contains("بحث") || h.contains("ابحث"))
        }
    }

    fun submitSearch(field: AccessibilityNodeInfo): Boolean {
        // ACTION_IME_ENTER exists from API 30; older devices fall back to a
        // visible suggestion/result tap by the caller.
        if (Build.VERSION.SDK_INT >= 30) {
            if (field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) return true
        }
        return false
    }

    /**
     * The agent's own perception of the foreground app: element labels it can
     * actually see and act on. This — not a capture of آرام's phone screen —
     * is what the live broadcast renders for foreground actions.
     */
    fun perceptionLines(limit: Int = 14): List<String> {
        val seen = LinkedHashSet<String>()
        for (n in collectNodes()) {
            val label = listOfNotNull(n.text?.toString(), n.contentDescription?.toString())
                .firstOrNull { it.isNotBlank() }?.trim() ?: continue
            if (label.length < 2) continue
            val kind = when {
                n.isEditable -> "خانة"
                n.isClickable -> "زر"
                else -> "نص"
            }
            seen.add("$kind: ${label.take(90)}")
            if (seen.size >= limit) break
        }
        return seen.toList()
    }

    companion object {
        @Volatile var instance: OrveaAccessibilityService? = null
        @Volatile var foregroundPackage: String = ""
    }
}

/**
 * Connector VPN layer. Honest by design: no invented servers, no success
 * claim without measurement. The user may configure his own SOCKS5 proxy;
 * ORVÉA measures direct IP vs proxied IP, and for Telegram applies the
 * proxy inside Telegram itself via its official tg://socks deep link, which
 * really routes Telegram traffic. Control chat and brain stay direct.
 */
object VpnLayer {
    private suspend fun fetchIp(proxy: Proxy?): String? = withContext(Dispatchers.IO) {
        try {
            val conn = (if (proxy == null) URL("https://api.ipify.org").openConnection()
            else URL("https://api.ipify.org").openConnection(proxy)) as HttpURLConnection
            conn.connectTimeout = 12_000; conn.readTimeout = 12_000
            conn.inputStream.bufferedReader().readText().trim().ifBlank { null }
        } catch (e: Exception) { null }
    }

    suspend fun ensureFor(ctx: Context, connector: ConnectorId): Result<String> {
        if (!connector.blockedInIraq) {
            AppState.vpnUsing.value = false
            return Result.success("الموصل غير محظور، اتصال مباشر")
        }
        val host = SecretStore.socksHost(ctx)
        val port = SecretStore.socksPort(ctx)
        if (host.isBlank() || port == 0) {
            AppState.vpnUsing.value = false
            AppState.vpnDetail.value = "VPN غير مضبوط"
            return Result.failure(IllegalStateException("تيليغرام يحتاج VPN. اضبطه من الإعدادات."))
        }
        AppState.step(ctx, "أفعّل VPN تيليغرام وأتحقق منه…")
        val directIp = fetchIp(null)
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(host, port))
        val proxiedIp = fetchIp(proxy)
        if (proxiedIp == null) {
            AppState.vpnUsing.value = false
            return Result.failure(IllegalStateException("الـVPN ما رد. تحقق من إعداداته."))
        }
        if (directIp != null && directIp == proxiedIp) {
            AppState.vpnUsing.value = false
            return Result.failure(IllegalStateException("الـVPN غير فعّال، الاتصال ما تغيّر."))
        }
        // Apply inside Telegram itself (official proxy deep link).
        if (connector == ConnectorId.TELEGRAM) {
            val user = SecretStore.socksUser(ctx)
            val pass = SecretStore.socksPass(ctx)
            val uri = Uri.Builder().scheme("tg").authority("socks")
                .appendQueryParameter("server", host)
                .appendQueryParameter("port", port.toString())
                .apply {
                    if (user.isNotBlank()) appendQueryParameter("user", user)
                    if (pass.isNotBlank()) appendQueryParameter("pass", pass)
                }.build()
            try {
                ctx.startActivity(Intent(Intent.ACTION_VIEW, uri)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                AppState.step(ctx, "فعّلت الـVPN داخل تيليغرام.")
                delay(2500)
                OrveaAccessibilityService.instance?.let { svc ->
                    svc.clickNode(svc.findByText("Connect", "اتصال", "تفعيل", "Enable"))
                }
            } catch (e: Exception) {
                return Result.failure(IllegalStateException("تعذر تفعيل VPN تيليغرام."))
            }
        }
        AppState.vpnUsing.value = true
        AppState.vpnDetail.value = "IP عبر البروكسي: $proxiedIp"
        return Result.success("Using VPN — IP مقاس فعلياً: $proxiedIp")
    }
}

object AgentEngine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var liveJob: Job? = null

    /**
     * Agent live broadcast: continuous video frames of the agent's own work
     * surface inside ORVÉA — API data/steps/progress in the background, or
     * the agent's element perception for a foreground app action. It is
     * never MediaProjection and never a capture of آرام's phone screen.
     * API frames tick at 4 fps; foreground perception frames at 2 fps.
     */
    fun startLiveBroadcast(contract: TaskContract?, mode: String, title: String) {
        liveJob?.cancel()
        val connector = contract?.connector
        AppState.liveFrame(mode, connector, title,
            listOf("بدأ بث سطح عمل الوكيل داخل ORVÉA…"))
        liveJob = scope.launch {
            while (true) {
                delay(if (mode == "api") 250 else 500)
                val cur = AppState.liveStream.value
                if (!cur.streaming) break
                if (AppState.stopLatched.value) break
                val lines = if (mode == "app") {
                    val svc = OrveaAccessibilityService.instance
                    val perceived = svc?.perceptionLines().orEmpty()
                    if (perceived.isNotEmpty()) {
                        listOf("${connector?.displayName ?: "التطبيق"} الآن:") + perceived
                    } else cur.lines
                } else cur.lines
                AppState.liveFrame(mode, connector, cur.title, lines, cur.progressPercent)
            }
        }
    }

    fun stopLiveBroadcast(note: String) {
        liveJob?.cancel(); liveJob = null
        AppState.stopLiveStream(note)
    }

    fun isInstalled(ctx: Context, connector: ConnectorId): Boolean = try {
        ctx.packageManager.getPackageInfo(connector.packageName, 0); true
    } catch (e: PackageManager.NameNotFoundException) { false }

    fun stopAll(ctx: Context, reason: String) {
        AppState.stopLatched.value = true
        job?.cancel(); job = null
        stopLiveBroadcast("توقف البث — أوقف آرام العمل")
        val active = AppState.activeContract.value
        AppState.activeContract.value = null
        AppState.vpnUsing.value = false
        AppState.statusLine.value = "متوقف"
        if (active != null) {
            AppState.step(ctx, "توقفت فوراً عن مهمة ${active.connector.displayName} (${active.person ?: ""}). $reason")
        }
        AgentForegroundService.stop(ctx)
    }

    fun clearStopForNewOrder() { AppState.stopLatched.value = false }

    fun setupState(ctx: Context): SetupState = SetupState(
        brainReady = SecretStore.brainReady(ctx),
        accessibilityOn = OrveaAccessibilityService.instance != null,
        vpnConfigured = SecretStore.socksHost(ctx).isNotBlank() && SecretStore.socksPort(ctx) > 0,
        youtubeLinked = SecretStore.youtubeOAuthReady(ctx),
    )

    /** Bring ORVÉA's control room back to the front after foreground work. */
    fun returnToControl(ctx: Context) {
        AppState.requestedScreen.value = AppScreen.CONTROL
        runCatching {
            ctx.startActivity(Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
    }

    fun connect(ctx: Context, connector: ConnectorId) {
        clearStopForNewOrder()
        // Requirement gate: nothing external opens before readiness, and the
        // setup card is shown once inside the app instead of failure spam.
        val missing = RequirementGate.missingForConnect(connector, setupState(ctx))
        if (missing.isNotEmpty()) {
            AppState.setConnector(ConnectorState(connector, ConnectorPhase.DISCONNECTED,
                "بانتظار الإعداد"))
            AppState.statusLine.value = connector.displayName
            AppState.showSetupOnce(ctx, missing)
            return
        }
        AppState.clearSetup()
        job?.cancel()
        if (connector == ConnectorId.YOUTUBE) {
            // Background-first: verify the official API grant, never drag
            // آرام into the YouTube app just to say Connected.
            job = scope.launch { connectYouTubeBackground(ctx) }
            return
        }
        job = scope.launch {
            connectInternal(ctx, connector)
            returnToControl(ctx)
        }
    }

    private suspend fun connectYouTubeBackground(ctx: Context) {
        AppState.setConnector(ConnectorState(ConnectorId.YOUTUBE,
            ConnectorPhase.CONNECTING, "جارٍ التحقق من قناتك…"))
        AppState.statusLine.value = "Connecting YouTube"
        val contract = TaskContract("connect-" + System.currentTimeMillis(),
            "ربط يوتيوب", ConnectorId.YOUTUBE, action = AgentAction.MANAGE_CHANNEL)
        startLiveBroadcast(contract, "api", "التحقق من قناة يوتيوب بالخلفية")
        try {
            if (!SecretStore.youtubeOAuthReady(ctx)) {
                AppState.setConnector(ConnectorState(ConnectorId.YOUTUBE,
                    ConnectorPhase.DISCONNECTED, "بانتظار الإعداد"))
                AppState.showSetupOnce(ctx, listOf(Requirement.YOUTUBE_LINK))
                return
            }
            val channel = YouTubeApi.myChannel(ctx).getOrElse {
                val msg = "فشل التحقق من قناتك عبر YouTube API: ${it.message}"
                AppState.setConnector(ConnectorState(ConnectorId.YOUTUBE, ConnectorPhase.FAILED, msg))
                AppState.statusLine.value = "Failed YouTube"
                AppState.liveFrame("api", ConnectorId.YOUTUBE, "فشل التحقق من القناة", listOf(msg))
                AppState.addMessage(ctx, false, msg)
                return
            }
            AppState.setConnector(ConnectorState(ConnectorId.YOUTUBE, ConnectorPhase.CONNECTED,
                "متصل رسمياً بقناة ${channel.title}", System.currentTimeMillis()))
            AppState.statusLine.value = "Connected YouTube"
            AppState.liveFrame("api", ConnectorId.YOUTUBE, "قناتك: ${channel.title}",
                listOf("معرف القناة: ${channel.id}",
                    "المشتركون: ${channel.subscriberCount.ifBlank { "غير معلن" }}",
                    "الفيديوهات: ${channel.videoCount}"), 100)
            AppState.step(ctx, "Connected YouTube — ${channel.title}")
        } finally {
            stopLiveBroadcast("انتهى التحقق من قناة يوتيوب")
        }
    }

    private suspend fun connectInternal(ctx: Context, connector: ConnectorId): Boolean {
        // Gate again at the engine boundary: an execute path must never open
        // an external app before brain/accessibility/VPN are ready.
        val missing = RequirementGate.missingForConnect(connector, setupState(ctx))
            .filter { it != Requirement.YOUTUBE_LINK }
        if (missing.isNotEmpty()) {
            AppState.setConnector(ConnectorState(connector, ConnectorPhase.DISCONNECTED,
                "بانتظار الإعداد"))
            AppState.showSetupOnce(ctx, missing)
            return false
        }
        AppState.setConnector(ConnectorState(connector, ConnectorPhase.CONNECTING, "جارٍ الاتصال…"))
        AppState.statusLine.value = "Connecting ${connector.displayName}"
        if (!isInstalled(ctx, connector)) {
            fail(ctx, connector, "تطبيق ${connector.displayName} غير مثبت.")
            return false
        }
        val vpn = VpnLayer.ensureFor(ctx, connector)
        if (vpn.isFailure) {
            fail(ctx, connector, vpn.exceptionOrNull()?.message ?: "تعذر الاتصال.")
            return false
        }
        if (AppState.vpnUsing.value) AppState.step(ctx, "Using VPN")
        // Announce before any foreground app appears.
        AppState.step(ctx, "أفتح ${connector.displayName} للتحقق من حسابك، ثم أرجع لغرفة التحكم.")
        delay(700)
        launchApp(ctx, connector)
        val foreground = waitForeground(connector, 18_000)
        if (!foreground) {
            fail(ctx, connector, "ما ثبت فتح ${connector.displayName}.")
            returnToControl(ctx)
            return false
        }
        // Multi-signal account verification, retried while the app settles.
        var verified = false
        var login = false
        val deadline = System.currentTimeMillis() + 12_000
        while (System.currentTimeMillis() < deadline && !verified) {
            if (AppState.stopLatched.value) return false
            delay(900)
            val svc = OrveaAccessibilityService.instance ?: break
            val signals = svc.collectSignals()
            login = AccountVerifier.isLoginScreen(signals)
            verified = AccountVerifier.verify(connector,
                OrveaAccessibilityService.foregroundPackage, signals)
            if (login) break
        }
        if (!verified) {
            fail(ctx, connector, if (login)
                "${connector.displayName} يطلب تسجيل الدخول. سجّل دخولك ثم حاول مرة أخرى."
            else "ما ثبت حسابك داخل ${connector.displayName}.")
            returnToControl(ctx)
            return false
        }
        AppState.setConnector(ConnectorState(connector, ConnectorPhase.CONNECTED,
            "متصل بحسابك", System.currentTimeMillis()))
        AppState.statusLine.value = "Connected ${connector.displayName}"
        AppState.step(ctx, "Connected ${connector.displayName}")
        return true
    }

    private fun fail(ctx: Context, connector: ConnectorId, reason: String) {
        AppState.setConnector(ConnectorState(connector, ConnectorPhase.FAILED, reason))
        AppState.statusLine.value = "Failed ${connector.displayName}"
        // The same failure is reported once, never repeated.
        if (AppState.noticeGate.shouldShow("fail:${connector.name}:$reason")) {
            AppState.addMessage(ctx, false, reason)
        }
    }

    fun launchApp(ctx: Context, connector: ConnectorId) {
        val intent = ctx.packageManager.getLaunchIntentForPackage(connector.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (intent != null) ctx.startActivity(intent)
    }

    private suspend fun waitForeground(connector: ConnectorId, timeoutMs: Long): Boolean {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < timeoutMs) {
            if (AppState.stopLatched.value) return false
            if (OrveaAccessibilityService.foregroundPackage == connector.packageName) return true
            delay(350)
        }
        return OrveaAccessibilityService.foregroundPackage == connector.packageName
    }

    fun execute(ctx: Context, contract: TaskContract) {
        clearStopForNewOrder()
        val missing = RequirementGate.missingForAction(contract, setupState(ctx))
        if (missing.isNotEmpty()) {
            AppState.showSetupOnce(ctx, missing)
            return
        }
        AppState.clearSetup()
        job?.cancel()
        AppState.activeContract.value = contract
        AgentForegroundService.start(ctx, "ينفذ أمراً داخل ${contract.connector.displayName}")
        job = scope.launch {
            try { executeInternal(ctx, contract) }
            finally {
                if (AppState.activeContract.value?.id == contract.id) {
                    AppState.activeContract.value = null
                }
                stopLiveBroadcast("انتهت المهمة")
                AgentForegroundService.stop(ctx)
            }
        }
    }

    private suspend fun executeInternal(ctx: Context, contract: TaskContract) {
        AppState.step(ctx, "أبدأ داخل ${contract.connector.displayName}.")
        // YouTube is background-first over the official API: search, play,
        // publish, comment replies and channel management never open the
        // YouTube app. Only an explicit «افتح التطبيق» order goes foreground.
        if (contract.connector == ConnectorId.YOUTUBE && !contract.explicitOpenApp &&
            contract.action != AgentAction.MESSAGE) {
            startLiveBroadcast(contract, "api", "أعمل على يوتيوب")
            try {
                YouTubeEngine.execute(ctx, contract)
            } finally {
                stopLiveBroadcast("انتهت مهمة يوتيوب الخلفية")
            }
            return
        }
        if (contract.connector == ConnectorId.YOUTUBE && contract.action == AgentAction.MESSAGE) {
            AppState.addMessage(ctx, false,
                "يوتيوب ما بيه مراسلة أشخاص. للتعليقات گولي: رد على التعليقات.")
            return
        }
        // Foreground accessibility path: name the limit before showing any
        // other app, and broadcast the agent's own perception surface.
        startLiveBroadcast(contract, "app", "أعمل داخل ${contract.connector.displayName}")
        try {
            if (!connectInternal(ctx, contract.connector)) return
            if (contract.action == AgentAction.SEARCH || contract.action == AgentAction.PLAY ||
                contract.action == AgentAction.OTHER) {
                genericSearchAction(ctx, contract); return
            }
            if (contract.action != AgentAction.MESSAGE || contract.person == null) {
                genericSearchAction(ctx, contract); return
            }
            executeMessageForeground(ctx, contract)
        } finally {
            if (!contract.continuous) {
                stopLiveBroadcast("انتهت المهمة")
                returnToControl(ctx)
            }
        }
    }

    private suspend fun executeMessageForeground(ctx: Context, contract: TaskContract) {
        val opened = openPersonChat(ctx, contract)
        if (!opened) return
        var message = contract.message
        if (message.isNullOrBlank()) {
            AppState.step(ctx, "أصيغ أول رسالة مناسبة للشخص…")
            val composed = BrainClient.composeReply(ctx, contract, "", AppState.historyText())
            message = composed.getOrElse {
                AppState.addMessage(ctx, false, "ما گدرت أصيغ الرسالة: ${it.message}. ما أرسلت شيئاً.")
                return
            }
        }
        val sent = sendAndVerify(ctx, contract, message)
        if (!sent) return
        if (contract.continuous) continuousLoop(ctx, contract)
    }

    /**
     * Real in-app search sequence for connectors without an official API:
     * search button (view-id/description/text) -> field -> query -> submit ->
     * wait for results -> first non-ad result -> verify. This replaces the
     * old genericAction that only tapped already-visible text.
     */
    private suspend fun genericSearchAction(ctx: Context, contract: TaskContract) {
        val svc = OrveaAccessibilityService.instance ?: return
        val target = contract.query ?: contract.title ?: contract.message ?: contract.person
        if (target.isNullOrBlank()) {
            AppState.addMessage(ctx, false,
                "اتصلت بـ${contract.connector.displayName} الحقيقي. گولي شنو أبحث عنه أو أنفذه داخله بالضبط.")
            return
        }
        AppState.step(ctx, "أبحث داخل ${contract.connector.displayName} عن: $target")
        val beforeTexts = svc.collectTexts().toSet()
        val searchButton = svc.findSearchButton()
        if (searchButton != null) {
            svc.clickNode(searchButton)
            delay(1300)
        }
        var field: AccessibilityNodeInfo? = null
        val fieldStart = System.currentTimeMillis()
        while (System.currentTimeMillis() - fieldStart < 8_000 && field == null) {
            if (AppState.stopLatched.value) return
            field = svc.editableNodes().firstOrNull { n ->
                val hint = listOfNotNull(n.hintText?.toString(),
                    n.contentDescription?.toString(), n.viewIdResourceName)
                    .joinToString(" ").lowercase()
                hint.contains("search") || hint.contains("بحث") || hint.contains("ابحث")
            } ?: svc.editableNodes().firstOrNull()
            if (field == null) delay(600)
        }
        if (field == null) {
            AppState.addMessage(ctx, false,
                "ما لقيت خانة بحث داخل ${contract.connector.displayName}، فما نفذت شيئاً ولا أدّعي غير ذلك.")
            return
        }
        if (!svc.setText(field, target)) {
            AppState.addMessage(ctx, false,
                "لقيت خانة البحث بس ما گدرت أكتب «$target» بيها، فتوقفت بدون تنفيذ.")
            return
        }
        delay(900)
        val submitted = svc.submitSearch(field)
        AppState.step(ctx, if (submitted) "كتبت «$target» وأرسلت البحث، أنتظر النتائج…"
            else "كتبت «$target» بخانة البحث، أنتظر النتائج وأختار أول نتيجة حقيقية…")
        // Wait for results, then pick the first non-ad result.
        val adWords = listOf("ad", "ads", "sponsored", "إعلان", "اعلان", "ممول", "مموّل")
        val chromeWords = listOf("search", "بحث", "home", "الرئيسية", "back", "رجوع",
            "cancel", "إلغاء", "الغاء", "clear", "مسح")
        var result: AccessibilityNodeInfo? = null
        var resultLabel = ""
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < 18_000 && result == null) {
            if (AppState.stopLatched.value) return
            delay(800)
            val candidates = svc.collectNodes().filter { n ->
                if (n.isEditable) return@filter false
                val label = listOfNotNull(n.text?.toString(), n.contentDescription?.toString())
                    .firstOrNull { it.isNotBlank() }?.trim() ?: return@filter false
                val lower = label.lowercase()
                label.length >= 3 &&
                    label != target &&
                    adWords.none { lower == it || lower.startsWith("$it ") || lower.contains("sponsored") } &&
                    chromeWords.none { lower == it } &&
                    (n.isClickable || n.parent?.isClickable == true)
            }
            // Prefer a result that matches the query; otherwise first fresh result.
            val tokens = target.lowercase().split(Regex("\\s+")).filter { it.length >= 3 }
            val scored = candidates.map { n ->
                val label = listOfNotNull(n.text?.toString(), n.contentDescription?.toString())
                    .first { it.isNotBlank() }.trim()
                val lower = label.lowercase()
                val score = tokens.count { lower.contains(it) } * 10 +
                    (if (label !in beforeTexts) 3 else 0) +
                    (if (contract.action == AgentAction.PLAY) 1 else 0)
                Triple(score, n, label)
            }.sortedByDescending { it.first }
            val best = scored.firstOrNull { it.first > 0 }
            if (best != null) { result = best.second; resultLabel = best.third }
        }
        if (result == null) {
            AppState.addMessage(ctx, false,
                "بحثت داخل ${contract.connector.displayName} عن «$target» وما ظهرت نتيجة حقيقية غير إعلان، فما ضغطت شيئاً.")
            return
        }
        AppState.step(ctx, "ظهرت نتيجة: «${resultLabel.take(90)}»، أختارها…")
        if (!svc.clickNode(result)) {
            AppState.addMessage(ctx, false,
                "ظهرت نتيجة «${resultLabel.take(60)}» بس ما گدرت أضغطها، فما اعتبر الأمر منجزاً.")
            return
        }
        delay(2200)
        val inside = ContractGuard.stepAllowed(contract, OrveaAccessibilityService.foregroundPackage)
        val afterTexts = svc.collectTexts()
        val verified = inside && afterTexts.isNotEmpty()
        AppState.logEvidence(ctx, Evidence(contract.id, contract.connector, contract.person,
            target, sentCount = if (verified) 1 else 0, verifiedInApp = verified,
            note = "بحث أمامي: $resultLabel"))
        AppState.addMessage(ctx, false,
            if (verified) "بحثت داخل ${contract.connector.displayName} عن «$target» واخترت «${resultLabel.take(90)}» " +
                "وتحققت إننا بقينا داخل التطبيق الحقيقي. سطح إدراك الوكيل ظاهر بالبث الحي."
            else "ضغطت نتيجة «${resultLabel.take(60)}» بس خرجنا من ${contract.connector.displayName}، فما أعتبر الأمر منجزاً.")
    }

    /** Search the person alone, pick the right result, verify the open chat. */
    private suspend fun openPersonChat(ctx: Context, contract: TaskContract): Boolean {
        val svc = OrveaAccessibilityService.instance ?: return false
        val person = contract.person ?: return false
        if (chatHeaderMatches(svc, person)) {
            AppState.step(ctx, "محادثة $person مفتوحة أصلاً وتحققت من عنوانها.")
            return true
        }
        AppState.step(ctx, "أبحث عن $person وحده بخانة البحث…")
        val searchNode = svc.findSearchButton()
        if (searchNode != null) { svc.clickNode(searchNode); delay(1200) }
        val field = svc.editableNodes().firstOrNull()
        if (field == null) {
            AppState.addMessage(ctx, false, "ما لقيت خانة بحث داخل ${contract.connector.displayName}، فتوقفت وما أرسلت شيئاً.")
            return false
        }
        svc.setText(field, person.removePrefix("@"))
        // Wait for results to actually appear.
        var result: AccessibilityNodeInfo? = null
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < 15_000 && result == null) {
            if (AppState.stopLatched.value) return false
            delay(700)
            result = svc.collectNodes().firstOrNull { n ->
                val t = n.text?.toString() ?: return@firstOrNull false
                !n.isEditable && ContractGuard.personMatches(person, t)
            }
        }
        if (result == null) {
            AppState.addMessage(ctx, false, "بحثت عن $person وما ظهرت نتيجة مطابقة، فتوقفت وما راسلت أي شخص ثاني.")
            return false
        }
        AppState.step(ctx, "ظهرت نتيجة $person، أختارها وأدخل محادثته…")
        if (!svc.clickNode(result)) {
            AppState.addMessage(ctx, false, "ظهر $person بس ما گدرت أضغط نتيجته، فتوقفت بدون إرسال.")
            return false
        }
        delay(2200)
        if (!ContractGuard.stepAllowed(contract, OrveaAccessibilityService.foregroundPackage)) {
            AppState.addMessage(ctx, false, "خرجنا من ${contract.connector.displayName} أثناء الدخول، فتوقفت بدون إرسال.")
            return false
        }
        if (!chatHeaderMatches(svc, person)) {
            AppState.addMessage(ctx, false,
                "المحادثة المفتوحة ما ثبت إنها محادثة $person، فتوقفت وما أرسلت شيئاً حتى ما أراسل شخصاً غلط.")
            return false
        }
        AppState.step(ctx, "تحققت: المحادثة المفتوحة هي محادثة $person فعلاً.")
        return true
    }

    private fun chatHeaderMatches(svc: OrveaAccessibilityService, person: String): Boolean {
        // Header texts are among the first visible texts of a chat screen.
        val texts = svc.collectTexts().take(14)
        return texts.any { ContractGuard.personMatches(person, it) }
    }

    private fun messageField(svc: OrveaAccessibilityService): AccessibilityNodeInfo? {
        val editables = svc.editableNodes()
        return editables.firstOrNull { n ->
            val hint = listOfNotNull(n.hintText?.toString(), n.contentDescription?.toString(), n.text?.toString())
                .joinToString(" ").lowercase()
            listOf("message", "رسالة", "اكتب", "type a message", "add a comment", "تعليق")
                .any { hint.contains(it) }
        } ?: editables.lastOrNull()
    }

    /** Type in the person's real message field, send, verify it appears. */
    private suspend fun sendAndVerify(ctx: Context, contract: TaskContract, message: String): Boolean {
        val svc = OrveaAccessibilityService.instance ?: return false
        if (!chatHeaderMatches(svc, contract.person ?: "")) {
            AppState.addMessage(ctx, false, "قبل الإرسال ما ثبتت محادثة ${contract.person}، فما أرسلت شيئاً.")
            return false
        }
        val field = messageField(svc)
        if (field == null) {
            AppState.addMessage(ctx, false, "ما لقيت خانة رسالة ${contract.person} الحقيقية، فأرسلت صفر وتوقفت.")
            logZero(ctx, contract, message, "لا خانة رسالة")
            return false
        }
        AppState.step(ctx, "أكتب الرسالة بخانة رسالة ${contract.person} نفسها، مو بخانة البحث…")
        svc.setText(field, message)
        delay(700)
        val sendNode = svc.findByText("Send", "إرسال", "ارسال")
        val clicked = sendNode != null && svc.clickNode(sendNode)
        if (!clicked) {
            AppState.addMessage(ctx, false, "كتبت الرسالة بس ما لقيت زر إرسال قابلاً للضغط، فأرسلت صفر.")
            logZero(ctx, contract, message, "لا زر إرسال")
            return false
        }
        // Verify: message visible in the chat and field cleared.
        var verified = false
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < 12_000 && !verified) {
            delay(800)
            val texts = svc.collectTexts()
            val fieldNow = messageField(svc)?.text?.toString().orEmpty()
            verified = texts.any { it.contains(message.take(60)) } &&
                !fieldNow.contains(message.take(30))
        }
        val evidence = Evidence(contract.id, contract.connector, contract.person, message,
            sentCount = if (verified) 1 else 0, verifiedInApp = verified,
            note = if (verified) "ظهرت الرسالة داخل محادثة الشخص" else "لم تظهر الرسالة داخل المحادثة")
        AppState.logEvidence(ctx, evidence)
        if (!ContractGuard.claimAllowed(contract, evidence)) {
            AppState.addMessage(ctx, false,
                "ضغطت إرسال بس الرسالة ما ظهرت داخل محادثة ${contract.person}، فأعتبر الإرسال صفراً وما أقول تم.")
            return false
        }
        val time = SimpleDateFormat("hh:mm a", Locale.ENGLISH).format(Date())
        AppState.addMessage(ctx, false,
            "أرسلت فعلاً داخل ${contract.connector.displayName} إلى ${contract.person}: «$message» — " +
            "تحققت إنها ظهرت بمحادثته، الوقت $time." +
            if (contract.continuous) " باقي بنفس المحادثة وأراقب جوابه." else "")
        return true
    }

    private fun logZero(ctx: Context, contract: TaskContract, message: String, note: String) {
        AppState.logEvidence(ctx, Evidence(contract.id, contract.connector, contract.person,
            message, sentCount = 0, verifiedInApp = false, note = note))
    }

    /**
     * Continuous conversation: stay in the same chat, watch for the person's
     * replies, answer each one, until آرام says «توقف». No round limit.
     */
    private suspend fun continuousLoop(ctx: Context, contract: TaskContract) {
        val svc = OrveaAccessibilityService.instance ?: return
        val person = contract.person ?: return
        var seen = visibleChatTexts(svc, person).toMutableSet()
        var candidate: String? = null
        var candidateStable = 0
        AppState.step(ctx, "أراقب محادثة $person باستمرار، وكل ما يجاوب أرد عليه إلى أن تقول توقف.")
        while (!AppState.stopLatched.value && AppState.activeContract.value?.id == contract.id) {
            delay(3000)
            if (OrveaAccessibilityService.foregroundPackage != contract.connector.packageName) {
                // Bring the real app back and re-verify the same chat.
                launchApp(ctx, contract.connector)
                if (!waitForeground(contract.connector, 10_000)) continue
                delay(1500)
                if (!chatHeaderMatches(svc, person)) {
                    if (!openPersonChat(ctx, contract)) {
                        AppState.addMessage(ctx, false, "فقدت محادثة $person وما گدرت أرجع لها، فتوقفت عن الرد حتى ما أراسل غلط.")
                        return
                    }
                }
                seen = visibleChatTexts(svc, person).toMutableSet()
                continue
            }
            val now = visibleChatTexts(svc, person)
            val fresh = now.filter { it !in seen }
            if (fresh.isEmpty()) { candidate = null; candidateStable = 0; continue }
            val newest = fresh.last()
            if (newest == candidate) candidateStable++ else { candidate = newest; candidateStable = 1 }
            if (candidateStable < 2) continue
            // A stable new incoming message.
            seen.addAll(now)
            candidate = null; candidateStable = 0
            AppState.step(ctx, "جاوب $person: «$newest» — أكتب له رداً…")
            val history = now.takeLast(14).joinToString("\n")
            val replyResult = BrainClient.composeReply(ctx, contract, newest, history)
            if (replyResult.isFailure) {
                AppState.addMessage(ctx, false,
                    "جاوب $person بس ما گدرت أكتب رداً: ${replyResult.exceptionOrNull()?.message}")
                continue
            }
            val reply = replyResult.getOrThrow()
            if (!ContractGuard.replyAllowed(reply)) {
                AppState.step(ctx, "رفض المراجع رداً غير مناسب، أعيد الصياغة بالجولة الجاية.")
                seen.remove(newest)
                continue
            }
            if (!sendAndVerify(ctx, contract, reply)) {
                AppState.addMessage(ctx, false, "ردي على $person ما ثبت إرساله، باقي أراقب المحادثة وما أدّعي غير ذلك.")
            }
            seen = visibleChatTexts(svc, person).toMutableSet()
        }
    }

    private fun visibleChatTexts(svc: OrveaAccessibilityService, person: String): List<String> {
        val chrome = listOf("online", "متصل", "last seen", "آخر ظهور", "typing", "يكتب",
            "message", "رسالة", "search", "بحث")
        return svc.collectTexts().filter { t ->
            t.length >= 2 && !ContractGuard.personMatches(person, t) &&
                chrome.none { t.lowercase() == it } &&
                !Regex("^\\d{1,2}:\\d{2}\\s*(am|pm)?$", RegexOption.IGNORE_CASE).matches(t.trim())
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
        val text = intent?.getStringExtra("text") ?: "ORVÉA يعمل"
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "ORVÉA", NotificationManager.IMPORTANCE_LOW))
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, AgentForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val openIntent = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("ORVÉA")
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
