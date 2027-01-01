package com.aram.nexora

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom

private val Bg = Color(0xFF050506)
private val Bg2 = Color(0xFF0B0B0E)
private val Panel = Color(0xFF121216)
private val Panel2 = Color(0xFF1C1A20)
private val Line = Color(0xFF4A3A28)
private val Gold = Color(0xFFC6A15B)
private val GoldBright = Color(0xFFF0D49A)
private val Ivory = Color(0xFFF7F1E3)
private val Muted = Color(0xFFC9BBA3)
private val Green = Color(0xFF3ECF8E)
private val Red = Color(0xFFE11D2E)
private val Crimson = Color(0xFF8F0F1D)

/**
 * EREN AGENT 2.9.3 — غرفة مراقبة فقط، بشاشة ترحيب دائمة.
 *
 * البوت يعيش على الخادم ويعمل هناك بلا انقطاع؛ هذا التطبيق لا يحمل
 * توكن بوت ولا مفاتيح عقل ولا خدمة خلفية ولا Tor، ولا يقطع اتصال
 * البوت ولا يعارضه. يشترك بقناة مراقبة مشفّرة (MQTT/TLS) فيعرض
 * محادثات إيرين وردوده الحقيقية داخل إطار البث، ويرسل أوامر الوكيل
 * أو ردوداً مباشرة عبر القناة نفسها.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runCatching { CrashLog.install(this) }
        val cairo = FontFamily(
            Font(R.font.cairo_regular, FontWeight.Normal),
            Font(R.font.cairo_bold, FontWeight.Bold),
            Font(R.font.cairo_black, FontWeight.Black),
        )
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Gold, secondary = GoldBright, background = Bg,
                    surface = Panel, onBackground = Ivory, onSurface = Ivory,
                ),
                typography = Typography(
                    bodyLarge = TextStyle(fontFamily = cairo, fontSize = 16.sp),
                    bodyMedium = TextStyle(fontFamily = cairo, fontSize = 14.sp),
                    titleLarge = TextStyle(fontFamily = cairo, fontSize = 26.sp, fontWeight = FontWeight.Black),
                    titleMedium = TextStyle(fontFamily = cairo, fontSize = 18.sp, fontWeight = FontWeight.Bold),
                    labelLarge = TextStyle(fontFamily = cairo, fontSize = 14.sp, fontWeight = FontWeight.Bold),
                ),
            ) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    Surface(Modifier.fillMaxSize(), color = Bg) { ErenMonitorApp() }
                }
            }
        }
    }
}

/** Records the last uncaught crash on disk and shows it on a plain
 *  Arabic error screen (no Compose) instead of a silent return to the
 *  launcher. A timestamp guard prevents a crash loop. */
object CrashLog {
    @Volatile private var installed = false
    fun install(ctx: android.content.Context) {
        if (installed) return
        installed = true
        val appCtx = ctx.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            val shown = runCatching {
                val dir = java.io.File(appCtx.filesDir, "nexora").apply { mkdirs() }
                val stamp = java.io.File(dir, "crash-shown-at.txt")
                val last = stamp.readText().trim().toLongOrNull() ?: 0L
                java.io.File(dir, "crash.txt").writeText(
                    android.util.Log.getStackTraceString(error))
                if (System.currentTimeMillis() - last < 15_000L) return@runCatching false
                stamp.writeText(System.currentTimeMillis().toString())
                appCtx.startActivity(
                    Intent(appCtx, CrashActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TASK))
                true
            }.getOrDefault(false)
            if (!shown) previous?.uncaughtException(thread, error)
            else android.os.Process.killProcess(android.os.Process.myPid())
        }
    }
}

/** Plain-Views error screen: visible even if Compose itself failed. */
class CrashActivity : android.app.Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val trace = runCatching {
            java.io.File(filesDir, "nexora/crash.txt").readText()
        }.getOrDefault("")
        val title = android.widget.TextView(this).apply {
            text = "EREN AGENT — صار خطأ عند الفتح"
            textSize = 22f
            setTextColor(0xFFF2E9DA.toInt())
            setPadding(48, 64, 48, 16)
        }
        val body = android.widget.TextView(this).apply {
            text = "التطبيق ما انهار بصمت هالمرة. صوّر هاي الشاشة وأرسلها " +
                "للمطوّر Aram Aoyal حتى يصلح السبب الحقيقي.\n\n" +
                trace.take(6000)
            textSize = 13f
            setTextColor(0xFFB3A58F.toInt())
            setPadding(48, 16, 48, 48)
            setTextIsSelectable(true)
        }
        val scroll = android.widget.ScrollView(this).apply {
            setBackgroundColor(0xFF0D0A08.toInt())
            addView(android.widget.LinearLayout(this@CrashActivity).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                addView(title); addView(body)
            })
        }
        setContentView(scroll)
    }
}

@Composable
private fun ErenMonitorApp() {
    val context = LocalContext.current
    var code by remember { mutableStateOf(PairingStore.load(context)) }
    var changingCode by remember { mutableStateOf(false) }
    var welcomed by remember { mutableStateOf(false) }

    LaunchedEffect(code) {
        val current = code
        if (!current.isNullOrBlank()) {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                val activity = context as? android.app.Activity
                if (activity != null && activity.checkSelfPermission(
                        android.Manifest.permission.POST_NOTIFICATIONS) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    activity.requestPermissions(
                        arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 2902)
                }
            }
            runCatching { MonitorService.start(context.applicationContext) }
            MonitorConnection.start(context.applicationContext, current)
        }
    }

    Box(Modifier.fillMaxSize()) {
        Image(
            painter = painterResource(R.drawable.eren_background),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    listOf(
                        Color(0xFF16060A).copy(alpha = 0.45f),
                        Bg2.copy(alpha = 0.62f),
                        Bg.copy(alpha = 0.82f),
                    )
                )
            )
        )
        val current = code
        when {
            changingCode -> {
                BackHandler(enabled = current != null) { changingCode = false }
                PairingScreen(
                    hasExisting = current != null,
                    onCancel = if (current != null) ({ changingCode = false }) else null,
                    onSubmit = { normalized ->
                        PairingStore.save(context, normalized)
                        code = normalized
                        changingCode = false
                        welcomed = true
                    },
                )
            }
            current == null -> {
                // بلا رمز: خانة الاقتران وزرها، ولا انتقال تلقائي.
                WelcomeScreen(
                    savedCode = null,
                    onEnter = { welcomed = true },
                    onSubmit = { normalized ->
                        PairingStore.save(context, normalized)
                        code = normalized
                        welcomed = true
                    },
                )
            }
            else -> {
                // الغرفة تتصل خلف الترحيب، وبعد 5 ثوانٍ كاملة (أو لمسة)
                // يتلاشى الترحيب كاشفاً الشاشة الرئيسية.
                MonitorRoom(code = current, onChangeCode = { changingCode = true })
                AnimatedVisibility(
                    visible = !welcomed,
                    enter = fadeIn(animationSpec = tween(450)),
                    exit = fadeOut(animationSpec = tween(750)),
                ) {
                    Box(Modifier.fillMaxSize()) {
                        Image(
                            painter = painterResource(R.drawable.eren_background),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                        Box(
                            Modifier.fillMaxSize().background(
                                Brush.verticalGradient(
                                    listOf(
                                        Color(0xFF16060A).copy(alpha = 0.45f),
                                        Bg2.copy(alpha = 0.62f),
                                        Bg.copy(alpha = 0.82f),
                                    )
                                )
                            )
                        )
                        WelcomeScreen(
                            savedCode = current,
                            onEnter = { welcomed = true },
                            onSubmit = { normalized ->
                                PairingStore.save(context, normalized)
                                code = normalized
                                welcomed = true
                            },
                        )
                    }
                }
            }
        }
    }
}

/**
 * شاشة الترحيب الدائمة عند كل فتح، بنفس فخامة شاشة الدخول.
 * برمز محفوظ: وصف ترحيبي قصير فقط، بلا خانة ولا زر ربط، وانتقال
 * تلقائي لغرفة المراقبة بعد لحظة قصيرة أو بلمسة. بلا رمز: وصف
 * الاقتران وخانته وزره كما كانت.
 */
@Composable
private fun WelcomeScreen(
    savedCode: String?,
    onEnter: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    if (WelcomeFlow.screenFor(savedCode) == WelcomeFlow.Screen.WELCOME_AUTO_ENTER) {
        LaunchedEffect(savedCode) {
            delay(WelcomeFlow.AUTO_ENTER_DELAY_MS)
            onEnter()
        }
        WelcomeScaffold(
            description = "وكيلٌ لا ينام، وحضورٌ لا ينقطع. غرفة مراقبة إيرين، " +
                "حيث تُدار المحادثات وتُصاغ الردود مباشرة، " +
                "بثباتٍ وصمتٍ واحتراف.",
            modifier = Modifier.clickable { onEnter() },
        )
    } else {
        PairingScreen(hasExisting = false, onCancel = null, onSubmit = onSubmit)
    }
}

/** هيكل شاشة الترحيب/الاقتران الفخم: أيقونة واسم ووصف، ثم محتوى اختياري. */
@Composable
private fun WelcomeScaffold(
    description: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit = {},
) {
    Column(
        modifier.fillMaxSize().padding(horizontal = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Image(
            painter = painterResource(R.drawable.eren_icon),
            contentDescription = "EREN AGENT",
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(92.dp).clip(CircleShape).border(1.5.dp, Gold, CircleShape),
        )
        Spacer(Modifier.height(18.dp))
        Text(
            "EREN AGENT",
            color = Ivory, fontSize = 30.sp, fontWeight = FontWeight.Black,
            letterSpacing = 3.sp,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            "غرفة مراقبة إيرين",
            color = GoldBright, fontSize = 17.sp, fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.height(14.dp))
        Text(
            description,
            color = Muted, fontSize = 14.sp, textAlign = TextAlign.Center,
            lineHeight = 22.sp,
        )
        content()
    }
}

/** شاشة إدخال رمز الاقتران — مرة واحدة، ويُحفظ مشفراً بالتطبيق. */
@Composable
private fun PairingScreen(
    hasExisting: Boolean,
    onCancel: (() -> Unit)?,
    onSubmit: (String) -> Unit,
) {
    var input by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }

    WelcomeScaffold(
        description = "وكيلٌ لا ينام، وحضورٌ لا ينقطع. غرفة مراقبة إيرين، " +
            "حيث تُدار المحادثات وتُصاغ الردود مباشرة، " +
            "بثباتٍ وصمتٍ واحتراف.\n" +
            "أدخل رمز الاقتران مرة واحدة لفتح الغرفة.",
    ) {
        Spacer(Modifier.height(24.dp))
        OutlinedTextField(
            value = input,
            onValueChange = { input = it; error = null },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            placeholder = { Text("رمز الاقتران", color = Muted) },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = Gold,
                unfocusedBorderColor = Line,
                focusedTextColor = Ivory,
                unfocusedTextColor = Ivory,
                focusedContainerColor = Panel.copy(alpha = 0.92f),
                unfocusedContainerColor = Panel.copy(alpha = 0.92f),
                cursorColor = GoldBright,
            ),
        )
        error?.let {
            Spacer(Modifier.height(10.dp))
            Text(it, color = Red, fontSize = 13.sp, textAlign = TextAlign.Center)
        }
        Spacer(Modifier.height(18.dp))
        Box(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                .background(Brush.horizontalGradient(listOf(Crimson, Color(0xFF7A5A1E))))
                .clickable {
                    val normalized = MonitorCrypto.normalizeCode(input)
                    if (normalized.length < 4) {
                        error = "الرمز قصير — تأكد منه وأعد إدخاله كاملاً."
                    } else {
                        onSubmit(normalized)
                    }
                }
                .padding(vertical = 15.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                if (hasExisting) "حفظ الرمز والاتصال" else "ربط غرفة المراقبة",
                color = Ivory, fontSize = 16.sp, fontWeight = FontWeight.Bold,
            )
        }
        if (onCancel != null) {
            Spacer(Modifier.height(12.dp))
            Text(
                "رجوع بدون تغيير",
                color = Muted, fontSize = 14.sp,
                modifier = Modifier.clip(RoundedCornerShape(10.dp))
                    .clickable { onCancel() }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }
    }
}

/**
 * غرفة المراقبة: إطار بث بملء الشاشة، الأحداث والردود داخله،
 * «أوامر للوكيل» و«بدّل لرد مباشر» صغيران أعلى الإطار، LIVE صغيرة
 * بالزاوية وتعكس الاتصال الحقيقي فقط. لا بطاقات حول البث.
 */
@Composable
private fun MonitorRoom(code: String, onChangeCode: () -> Unit) {
    val scope = rememberCoroutineScope()
    var events by remember(code) { mutableStateOf<List<MonitorEvent>>(emptyList()) }
    var connected by remember(code) { mutableStateOf(false) }
    var status by remember(code) { mutableStateOf("جاري الاتصال بقناة المراقبة…") }
    var mode by remember(code) { mutableStateOf<String?>(null) }
    var draft by remember(code) { mutableStateOf("") }
    var sending by remember(code) { mutableStateOf(false) }
    var sendStatus by remember(code) { mutableStateOf<String?>(null) }
    var searchOpen by remember(code) { mutableStateOf(false) }
    var searchQuery by remember(code) { mutableStateOf("") }
    var personFilter by remember(code) { mutableStateOf<MonitorEvent?>(null) }
    var replyTarget by remember(code) { mutableStateOf<MonitorEvent?>(null) }
    var menuEvent by remember(code) { mutableStateOf<MonitorEvent?>(null) }
    var followLatest by remember(code) { mutableStateOf(true) }
    var tab by remember(code) { mutableStateOf("private") }
    var chats by remember(code) { mutableStateOf<List<MonitorChat>>(emptyList()) }
    var selectedChat by remember(code) { mutableStateOf<MonitorChat?>(null) }
    val listState = rememberLazyListState()
    // مكان قائمة المحادثات لكل تبويب يبقى محفوظاً: الخروج من
    // محادثة يرجّع آرام لنفس مكانه بالقائمة، لا لبدايتها
    // (القائمة كانت بلا حالة تمرير فتُبنى من الصفر كل رجوع).
    val chatListStates = remember(code) {
        HashMap<String, LazyListState>() }
    val chatListState = chatListStates.getOrPut(tab) { LazyListState() }
    var lastOpenedChatId by remember(code) {
        mutableStateOf<Long?>(null) }
    var archiveTick by remember(code) { mutableStateOf(0) }
    val tabChats = remember(tab, chats, events, searchQuery, searchOpen) {
        val all = ChatTabs.chatsFor(tab, chats, events)
        if (searchOpen && searchQuery.isNotBlank()) {
            // البحث يشمل اسم/يوزر المحادثة وأي رسالة داخلها.
            val q = MonitorSearch.norm(searchQuery)
            val byMessage = MonitorSearch.chatIdsMatching(events, searchQuery)
            all.filter { MonitorSearch.norm(it.title).contains(q) ||
                MonitorSearch.norm(it.username).contains(q) ||
                MonitorSearch.norm(it.lastText).contains(q) ||
                it.chatId in byMessage }
        } else all
    }
    val visibleEvents = remember(events, searchQuery, personFilter, selectedChat) {
        val sc = selectedChat
        val base = if (sc != null) ChatTabs.eventsFor(sc, events) else events
        val pf = personFilter
        val filtered = if (pf != null) MonitorSearch.personOnly(base, pf)
        else if (searchOpen && sc != null)
            MonitorSearch.visible(base, searchQuery)
        else base
        // مفتاح مكرر بقائمة Compose ينهار التطبيق فوراً؛
        // dedupe صارم بالمعرّف قبل العرض مهما وصل من الخادم.
        filtered.distinctBy { it.id.ifEmpty { it.ts.toString() + it.who } }
    }
    val atBottom by remember {
        derivedStateOf { !listState.canScrollForward }
    }

    val context = androidx.compose.ui.platform.LocalContext.current
    DisposableEffect(code) {
        MonitorConnection.start(context.applicationContext, code)
        val listener = object : MonitorConnection.Listener {
            override fun onEvents(all: List<MonitorEvent>, fresh: List<MonitorEvent>, fromSnapshot: Boolean) {
                scope.launch(Dispatchers.Main) {
                    if (events != all) events = all
                }
            }
            override fun onChats(newChats: List<MonitorChat>) {
                scope.launch(Dispatchers.Main) {
                    if (chats != newChats) chats = newChats
                }
            }
            override fun onArchive(chatId: Long, total: Int,
                receivedChunks: Int, chunks: Int, complete: Boolean) {
                scope.launch(Dispatchers.Main) { archiveTick++ }
            }
            override fun onState(isConnected: Boolean, newStatus: String) {
                scope.launch(Dispatchers.Main) {
                    connected = isConnected; status = newStatus
                }
            }
        }
        MonitorConnection.addListener(listener)
        onDispose { MonitorConnection.removeListener(listener) }
    }

    LaunchedEffect(visibleEvents.lastOrNull()?.id, personFilter) {
        if (visibleEvents.isNotEmpty() && followLatest)
            listState.scrollToItem(
                LatestScroll.targetIndex(visibleEvents.size),
                LatestScroll.TARGET_OFFSET)
    }
    LaunchedEffect(atBottom) { if (atBottom) followLatest = true }
    // فتح محادثة يجلب أرشيفها الكامل من الخادم، فلا تظهر فارغة
    // لمجرد أن رسائلها خرجت من آخر أحداث البث الحي.
    LaunchedEffect(selectedChat?.chatId, connected) {
        val sc = selectedChat
        if (sc != null && connected) {
            // طلب يعاد حتى يثبت اكتمال الأرشيف بدفعات الخادم،
            // فتظهر المحادثة كلها لا آخر رسائل اللقطة.
            while (isActive &&
                !MonitorConnection.archiveComplete(sc.chatId)) {
                MonitorConnection.requestArchive(sc.chatId)
                delay(6_000L)
            }
            archiveTick++
        }
    }
    // الرجوع لقائمة المحادثات: نفس المحادثة التي فُتحت تبقى
    // بمكانها أمام آرام، لا بداية القائمة.
    LaunchedEffect(selectedChat, tab) {
        if (selectedChat == null) {
            val cid = lastOpenedChatId ?: return@LaunchedEffect
            val index = tabChats.indexOfFirst { it.chatId == cid }
            if (index >= 0) {
                val visible = chatListState.layoutInfo
                    .visibleItemsInfo.map { it.index }
                if (index !in visible)
                    chatListState.scrollToItem(index)
            }
        }
    }
    // طلب استثناء البطارية مرة واحدة صامتاً (بلا عبارة بالواجهة).
    LaunchedEffect(Unit) {
        val prefs = context.getSharedPreferences("eren_monitor", android.content.Context.MODE_PRIVATE)
        val exempt = runCatching {
            context.getSystemService(android.os.PowerManager::class.java)
                .isIgnoringBatteryOptimizations(context.packageName)
        }.getOrDefault(true)
        if (!exempt && !prefs.getBoolean("battery_asked", false)) {
            prefs.edit().putBoolean("battery_asked", true).apply()
            runCatching {
                context.startActivity(android.content.Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.net.Uri.parse("package:" + context.packageName)))
            }
        }
    }

    BackHandler(enabled = mode != null || searchOpen ||
        personFilter != null || selectedChat != null) {
        if (selectedChat != null && mode == null && !searchOpen &&
            personFilter == null) {
            selectedChat = null; replyTarget = null
        } else {
            mode = null; replyTarget = null; searchOpen = false
            searchQuery = ""; personFilter = null
        }
    }

    fun send() {
        val text = draft.trim()
        val currentMode = mode ?: if (selectedChat != null) "chat_send"
            else return
        if (text.isEmpty() || sending) return
        if (!connected) {
            sendStatus = "مو متصل بقناة المراقبة — ما انرسل شي. انتظر رجوع الاتصال."
            return
        }
        sending = true
        sendStatus = null
        scope.launch(Dispatchers.IO) {
            val ack = CompletableDeferred<Boolean>()
            MonitorConnection.publishCommand(
                text, currentMode, replyTarget,
                if (currentMode == "chat_send") selectedChat else null) { ok ->
                if (!ack.isCompleted) ack.complete(ok)
            }
            val ok = withTimeoutOrNull(12_000L) { ack.await() } ?: false
            withContext(Dispatchers.Main) {
                sending = false
                if (ok) {
                    draft = ""
                    sendStatus = when {
                        currentMode == "chat_send" ->
                            "انرسلت رسالتك إلى " +
                                (selectedChat?.title ?: "") + " ✓"
                        replyTarget != null ->
                            "انرسل ردك إلى " + (replyTarget?.who ?: "") + " ✓"
                        currentMode == "order" -> "وصل الأمر لقناة المراقبة ✓"
                        else -> "وصل الرد المباشر لقناة المراقبة ✓"
                    }
                    replyTarget = null
                } else {
                    sendStatus = "فشل الإرسال — ما وصل شي. تأكد من الاتصال وحاول مجدداً."
                }
            }
        }
    }

    Box(
        Modifier.fillMaxSize().padding(10.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(Panel.copy(alpha = 0.90f))
            .border(1.dp, Line, RoundedCornerShape(24.dp))
    ) {
        Column(Modifier.fillMaxSize()) {
            // أعلى الإطار: الزرّان صغيران + LIVE بالزاوية.
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SmallPill(
                    text = "أوامر للوكيل",
                    active = mode == "order",
                    onClick = { mode = if (mode == "order") null else "order" },
                )

                Spacer(Modifier.weight(1f))
                IconButton(
                    onClick = { searchOpen = !searchOpen; if (!searchOpen) searchQuery = "" },
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        Icons.Filled.Search, contentDescription = "بحث بالرسائل",
                        tint = if (searchOpen) GoldBright else Muted,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Spacer(Modifier.width(4.dp))
                Row(
                    Modifier.clip(RoundedCornerShape(50))
                        .background(Bg2.copy(alpha = 0.85f))
                        .border(0.8.dp, if (connected) Green else Red, RoundedCornerShape(50))
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(7.dp).clip(CircleShape)
                            .background(if (connected) Green else Red)
                    )
                    Spacer(Modifier.width(5.dp))
                    Text(
                        if (connected) "LIVE" else "غير متصل",
                        color = if (connected) Green else Red,
                        fontSize = 12.sp, fontWeight = FontWeight.Bold,
                        maxLines = 1, softWrap = false,
                        modifier = Modifier.widthIn(min = 58.dp),
                        textAlign = TextAlign.Center,
                    )
                }
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(Line.copy(alpha = 0.6f)))
            // تقسيم الشات: خاص / مجموعات / قنوات.
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf("private" to "الخاص", "group" to "المجموعات",
                       "channel" to "القنوات").forEach { (key, label) ->
                    // تبويبات متساوية العرض والارتفاع تماماً،
                    // لا حبة على قد كلمتها (لقطة آرام).
                    Box(Modifier.weight(1f)) {
                        SmallPill(text = label, active = tab == key,
                            fillWidth = true) {
                            tab = key; selectedChat = null
                            personFilter = null; replyTarget = null
                            followLatest = true
                        }
                    }
                }
            }
            selectedChat?.let { sc ->
                Row(
                    Modifier.fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SmallPill(text = "‹ رجوع", active = false) {
                        selectedChat = null; replyTarget = null
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(sc.title, color = GoldBright, fontSize = 15.sp,
                            fontWeight = FontWeight.Bold, maxLines = 1)
                        if (sc.username.isNotEmpty())
                            Text("@" + sc.username, color = Muted,
                                fontSize = 11.sp, maxLines = 1)
                    }
                    if (!sc.canPost)
                        Text("بلا صلاحية نشر", color = Red, fontSize = 11.sp)
                }
            }
            selectedChat?.let { sc ->
                // اكتمال المحادثة ظاهر بعددها: جلب جارٍ حتى تصل
                // كل الدفعات، ثم «كاملة» بعدد رسائلها الحقيقي.
                val aState = remember(sc.chatId, archiveTick,
                    visibleEvents.size) {
                    MonitorConnection.archiveState(sc.chatId) }
                val shown = visibleEvents.size
                Text(
                    when {
                        aState?.complete == true ->
                            "المحادثة كاملة: ${aState?.total ?: shown} رسالة"
                        aState != null && aState.total > 0 ->
                            "جاري جلب المحادثة كاملة… ظهرت $shown " +
                                "من ${aState?.total ?: shown} رسالة"
                        else -> "جاري جلب المحادثة كاملة… ظهرت $shown رسالة"
                    },
                    color = if (aState?.complete == true) Green
                        else GoldBright,
                    fontSize = 11.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 2.dp),
                )
            }
            if (searchOpen) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it; personFilter = null; followLatest = true },
                        placeholder = { Text("ابحث باسم شخص أو كلمة بالرسائل…", color = Muted) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(16.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Gold, unfocusedBorderColor = Line,
                            focusedTextColor = Ivory, unfocusedTextColor = Ivory,
                            focusedContainerColor = Bg2, unfocusedContainerColor = Bg2,
                            cursorColor = GoldBright,
                        ),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (searchQuery.isBlank()) ""
                        else "${if (selectedChat != null) visibleEvents.size else tabChats.size}",
                        color = if (visibleEvents.isEmpty()) Red else GoldBright,
                        fontSize = 13.sp, fontWeight = FontWeight.Bold,
                        maxLines = 1, softWrap = false,
                    )
                }
            }

            personFilter?.let { pf ->
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "رسائل " + pf.who +
                            if (pf.username.isNotEmpty()) " @" + pf.username else "",
                        color = GoldBright, fontSize = 13.sp,
                        fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    SmallPill(text = "الكل", active = false) {
                        personFilter = null; followLatest = true
                    }
                }
            }
            // قائمة محادثات التبويب، والضغط يفتح المحادثة نفسها.
            if (selectedChat == null) {
                if (tabChats.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth(),
                        contentAlignment = Alignment.Center) {
                        Text(
                            when (tab) {
                                "private" -> "لا محادثات خاصة بعد. أول ما " +
                                    "يراسل شخص إيرين بالخاص تظهر هنا."
                                "group" -> "لا مجموعات بعد. أول ما ينضاف " +
                                    "إيرين لمجموعة تظهر هنا."
                                else -> "لا قنوات أدمن بعد. أول ما يصير " +
                                    "إيرين أدمن بقناة تظهر هنا."
                            },
                            color = Muted, fontSize = 14.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 32.dp),
                        )
                    }
                } else {
                    LazyColumn(
                        state = chatListState,
                        modifier = Modifier.weight(1f).fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(tabChats,
                            key = { it.chatId },
                            contentType = { "chat" }) { chat ->
                            ChatRow(chat) {
                                lastOpenedChatId = chat.chatId
                                selectedChat = chat
                                followLatest = true
                            }
                        }
                    }
                }
            } else if (visibleEvents.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(horizontal = 32.dp),
                    ) {
                        Image(
                            painter = painterResource(R.drawable.eren_icon),
                            contentDescription = "EREN AGENT",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.size(64.dp).clip(CircleShape)
                                .border(1.2.dp, Gold, CircleShape),
                        )
                        Spacer(Modifier.height(14.dp))
                        Text(
                            status,
                            color = Muted, fontSize = 14.sp,
                            textAlign = TextAlign.Center, lineHeight = 21.sp,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "أرشيف هاي المحادثة يُجلب من الخادم ويظهر هنا.",
                            color = Muted.copy(alpha = 0.75f), fontSize = 12.sp,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            } else {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(
                            visibleEvents,
                            key = { it.id.ifEmpty { "noid-${it.ts}-${it.who}" } },
                            contentType = { it.kind },
                        ) { event ->
                            EventBubble(
                                event,
                                onAvatarLongPress = { menuEvent = it },
                                onReply = { ev ->
                                    replyTarget = ev; mode = "direct"
                                },
                            )
                        }
                    }
                    if (!atBottom) {
                        Box(
                            Modifier.align(Alignment.BottomCenter)
                                .padding(bottom = 14.dp)
                                .size(44.dp).clip(CircleShape)
                                .background(Brush.verticalGradient(listOf(Crimson, Color(0xFF7A5A1E))))
                                .border(1.dp, Gold, CircleShape)
                                .clickable {
                                    followLatest = true
                                    scope.launch {
                                        listState.scrollToItem(
                                            LatestScroll.targetIndex(visibleEvents.size),
                                            LatestScroll.TARGET_OFFSET,
                                        )
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Filled.KeyboardArrowDown,
                                contentDescription = "أحدث رسالة",
                                tint = Ivory, modifier = Modifier.size(26.dp),
                            )
                        }
                    }
                }
            }

            if (!connected && events.isNotEmpty()) {
                Text(
                    status,
                    color = Red, fontSize = 12.sp,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
                )
            }
            sendStatus?.let {
                Text(
                    it,
                    color = if (it.contains("فشل") || it.contains("مو متصل")) Red else Green,
                    fontSize = 12.sp,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
                )
            }

            replyTarget?.let { rt ->
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "ردّك بنفسك على " + rt.who +
                            if (rt.username.isNotEmpty()) " @" + rt.username else "",
                        color = GoldBright, fontSize = 12.sp,
                        fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    SmallPill(text = "إلغاء", active = false) {
                        replyTarget = null; mode = null
                    }
                }
            }
            // حقل الإرسال: داخل محادثة دائماً (آرام يراسل/ينشر بنفسه)،
            // وخارجها بأمر الوكيل فقط.
            if (mode != null || selectedChat != null) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (mode != null) IconButton(
                        onClick = { mode = null; replyTarget = null },
                        modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Filled.Close, contentDescription = "إغلاق", tint = Muted)
                    }
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        placeholder = {
                            Text(
                                when {
                                    replyTarget != null -> "اكتب ردك له بنفسك…"
                                    mode == "order" -> "اكتب أمرك لإيرين…"
                                    selectedChat?.chatType == "channel" ->
                                        "اكتب منشورك بالقناة…"
                                    else -> "اكتب رسالتك بنفسك…"
                                },
                                color = Muted,
                            )
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(18.dp),
                        maxLines = 4,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Gold,
                            unfocusedBorderColor = Line,
                            focusedTextColor = Ivory,
                            unfocusedTextColor = Ivory,
                            focusedContainerColor = Bg2,
                            unfocusedContainerColor = Bg2,
                            cursorColor = GoldBright,
                        ),
                    )
                    Spacer(Modifier.width(6.dp))
                    Box(
                        Modifier.size(48.dp).clip(CircleShape)
                            .background(
                                if (sending) Brush.horizontalGradient(listOf(Panel2, Panel2))
                                else Brush.horizontalGradient(listOf(Crimson, Color(0xFF7A5A1E)))
                            )
                            .clickable(enabled = !sending) { send() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.Send,
                            contentDescription = "إرسال",
                            tint = Ivory,
                            modifier = Modifier.size(21.dp),
                        )
                    }
                }
            }
        }
    }
    menuEvent?.let { ev ->
        androidx.compose.ui.window.Dialog(onDismissRequest = { menuEvent = null }) {
            Column(
                Modifier.clip(RoundedCornerShape(20.dp))
                    .background(Panel)
                    .border(1.dp, Gold.copy(alpha = 0.6f), RoundedCornerShape(20.dp))
                    .padding(18.dp),
            ) {
                Text(
                    ev.who + if (ev.username.isNotEmpty()) " @" + ev.username else "",
                    color = GoldBright, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(14.dp))
                SmallPill(text = "عرض رسائله فقط", active = false) {
                    personFilter = ev; searchOpen = false; searchQuery = ""
                    followLatest = true; menuEvent = null
                }
                Spacer(Modifier.height(10.dp))
                if (ev.chatId != null) {
                    SmallPill(text = "رد عليه بنفسك", active = true) {
                        replyTarget = ev; mode = "direct"; menuEvent = null
                    }
                } else {
                    Text("هاي رسالة قديمة بلا معرف محادثة، الرد عليها غير متاح.",
                        color = Muted, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun ChatRow(chat: MonitorChat, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
            .background(Brush.verticalGradient(
                listOf(Color(0xE6262229), Color(0xE6141218))))
            .border(0.9.dp, Line.copy(alpha = 0.9f),
                RoundedCornerShape(18.dp))
            .clickable { onClick() }
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val chatBitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(
            initialValue = BitmapCache.get(chat.avatar), chat.avatar) {
            if (value == null && chat.avatar.isNotEmpty()) {
                value = withContext(Dispatchers.IO) {
                    BitmapCache.decode(chat.avatar, maxDim = 160)
                }
            }
        }
        Box(
            Modifier.size(44.dp).clip(CircleShape)
                .background(Brush.verticalGradient(listOf(Panel2, Bg2)))
                .border(1.2.dp, Gold.copy(alpha = 0.8f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (chatBitmap != null) {
                Image(
                    bitmap = chatBitmap!!, contentDescription = chat.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Text(chat.title.trim().firstOrNull()?.toString() ?: "؟",
                    color = GoldBright, fontSize = 18.sp,
                    fontWeight = FontWeight.Black)
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(chat.title, color = Ivory, fontSize = 15.sp,
                fontWeight = FontWeight.Bold, maxLines = 1)
            Text(
                chat.lastText.ifEmpty {
                    if (chat.username.isNotEmpty()) "@" + chat.username
                    else "افتح المحادثة وراسل بنفسك"
                },
                color = Muted, fontSize = 12.sp, maxLines = 1)
        }
        formatTime(chat.lastTs)?.let {
            Text(it, color = Muted.copy(alpha = 0.85f), fontSize = 11.sp)
        }
    }
}

@Composable
private fun SmallPill(text: String, active: Boolean,
                      fillWidth: Boolean = false, onClick: () -> Unit) {
    Box(
        (if (fillWidth) Modifier.fillMaxWidth() else Modifier)
            .clip(RoundedCornerShape(50))
            .background(
                if (active) Brush.horizontalGradient(listOf(Crimson, Color(0xFF7A5A1E)))
                else Brush.horizontalGradient(listOf(Panel2, Panel2))
            )
            .border(0.8.dp, if (active) Gold else Line, RoundedCornerShape(50))
            .clickable { onClick() }
            .padding(horizontal = 13.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = if (active) Ivory else Muted,
            fontSize = 12.sp, fontWeight = FontWeight.Bold,
            maxLines = 1, softWrap = false, textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun EventBubble(
    event: MonitorEvent,
    onAvatarLongPress: (MonitorEvent) -> Unit = {},
    onReply: (MonitorEvent) -> Unit = {},
) {
    val isOwner = event.kind == "owner_reply"
    val isEren = isOwner || event.kind in
        setOf("reply", "voice", "photo", "command_result", "sticker") ||
        (event.who == "إيرين" && event.kind != "channel_post")
    val isSystem = event.kind == "system" || event.kind == "status"
    if (isSystem) {
        Text(
            event.text, color = Muted, fontSize = 12.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        )
        return
    }
    Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = if (isEren) Arrangement.Start else Arrangement.End,
            verticalAlignment = Alignment.Top,
        ) {
            if (isEren) {
                AvatarCircle(event, isEren = !isOwner)
                Spacer(Modifier.width(8.dp))
            }
            // ذيل الفقاعة جهة صورة صاحبها: إيرين يميناً والأشخاص
            // يساراً، لا شكل واحد معكوس على الطرفين.
            val bubbleShape = if (isEren)
                RoundedCornerShape(20.dp, 20.dp, 20.dp, 6.dp)
            else RoundedCornerShape(20.dp, 20.dp, 6.dp, 20.dp)
            Column(
                Modifier.fillMaxWidth(0.82f)
                    .clip(bubbleShape)
                    .background(
                        if (isEren) Brush.verticalGradient(
                            listOf(Color(0xE63A0E18), Color(0xE61A0810))
                        ) else Brush.verticalGradient(
                            listOf(Color(0xE6262229), Color(0xE6141218))
                        )
                    )
                    .border(
                        0.9.dp,
                        if (isEren) Gold.copy(alpha = 0.55f)
                        else Line.copy(alpha = 0.9f),
                        bubbleShape,
                    )
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        event.who.ifEmpty { if (isEren) "إيرين" else "محادثة" },
                        color = if (isEren) GoldBright else Gold,
                        fontSize = 13.sp, fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.weight(1f))
                    formatTime(event.ts)?.let {
                        Text(it, color = Muted.copy(alpha = 0.85f), fontSize = 11.sp)
                    }
                }
                if (event.media.isNotEmpty() && event.mediaType == "image") {
                    Spacer(Modifier.height(6.dp))
                    MediaImage(event)
                }
                if (event.media.isNotEmpty() && event.mediaType == "audio") {
                    Spacer(Modifier.height(6.dp))
                    MediaAudio(event)
                }
                if (event.media.isNotEmpty() &&
                    (event.mediaType == "sticker" || event.mediaType == "animation")) {
                    Spacer(Modifier.height(6.dp))
                    MediaSticker(event)
                }
                // البصمة والملصق والمتحرك بلا نص وصفي معها.
                if (event.username.isNotEmpty() && !isEren) {
                    Text("@" + event.username, color = Muted,
                        fontSize = 11.sp)
                }
                if (event.text.isNotEmpty() && event.mediaType != "audio" &&
                    event.mediaType != "sticker" && event.mediaType != "animation" &&
                    !(event.media.isNotEmpty() && event.text.trimStart().startsWith("["))) {
                    Spacer(Modifier.height(4.dp))
                    // نص إنجليزي يُقرأ يساراً لليمين بمحاذاته،
                    // وعربي يميناً لليسار؛ لا فقاعة معكوسة.
                    val ltr = BubbleLayout.textIsLtr(event.text)
                    Text(event.text, color = Ivory, fontSize = 15.sp,
                        lineHeight = 23.sp,
                        textAlign = TextAlign.Start,
                        style = TextStyle(textDirection =
                            if (ltr) TextDirection.ContentOrLtr
                            else TextDirection.ContentOrRtl),
                        modifier = Modifier.fillMaxWidth())
                }
            }
            if (!isEren) {
                Spacer(Modifier.width(8.dp))
                AvatarCircle(event, isEren = false,
                    onLongPress = { onAvatarLongPress(event) })
            }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AvatarCircle(
    event: MonitorEvent, isEren: Boolean,
    onLongPress: (() -> Unit)? = null,
) {
    val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(
        initialValue = BitmapCache.get(event.avatar), event.avatar) {
        if (value == null && event.avatar.isNotEmpty()) {
            value = withContext(Dispatchers.IO) { BitmapCache.decode(event.avatar, maxDim = 160) }
        }
    }
    Box(
        Modifier.size(40.dp).clip(CircleShape)
            .combinedClickable(
                onClick = {},
                onLongClick = { onLongPress?.invoke() },
            )
            .background(Brush.verticalGradient(listOf(Panel2, Bg2)))
            .border(1.2.dp, Gold.copy(alpha = 0.8f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        when {
            isEren -> Image(
                painter = painterResource(R.drawable.eren_icon),
                contentDescription = "إيرين",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            bitmap != null -> Image(
                bitmap = bitmap!!,
                contentDescription = event.who,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            else -> Text(
                event.who.trim().firstOrNull()?.toString() ?: "؟",
                color = GoldBright, fontSize = 17.sp, fontWeight = FontWeight.Black,
            )
        }
    }
}

private fun formatTime(ts: Long): String? = MonitorTime.format(ts)

/** ذاكرة صور محدودة وفك بالخلفية حتى لا يعلّق التمرير. */
object BitmapCache {
    // سقف بالكيلوبايت لا بالعدد: 64 صورة كاملة كانت تملأ
    // ذاكرة العملية وتنهار على هاتف آرام.
    private val cache = object :
        android.util.LruCache<String, androidx.compose.ui.graphics.ImageBitmap>(8 * 1024) {
        override fun sizeOf(key: String,
            value: androidx.compose.ui.graphics.ImageBitmap): Int =
            maxOf(1, value.width * value.height * 4 / 1024)
    }
    private fun keyOf(b64: String) = b64.length.toString() + ":" + b64.hashCode()
    fun get(b64: String) = if (b64.isEmpty()) null else cache.get(keyOf(b64))
    /** فك مصغّر بحد أبعاد: صورة كاملة الحجم بكل فقاعة كانت
     *  تملأ ذاكرة العملية وتنهار على هاتف آرام. */
    fun decode(b64: String, maxDim: Int = 640):
            androidx.compose.ui.graphics.ImageBitmap? {
        get(b64)?.let { return it }
        val bmp = runCatching {
            val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
            val bounds = android.graphics.BitmapFactory.Options()
                .apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(
                bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= maxDim ||
                bounds.outHeight / (sample * 2) >= maxDim) sample *= 2
            val opts = android.graphics.BitmapFactory.Options()
                .apply { inSampleSize = sample }
            android.graphics.BitmapFactory.decodeByteArray(
                bytes, 0, bytes.size, opts)?.asImageBitmap()
        }.getOrNull()
        if (bmp != null) cache.put(keyOf(b64), bmp)
        return bmp
    }
}

private fun newClientId(): String {
    val bytes = ByteArray(4).also { SecureRandom().nextBytes(it) }
    return "eren-mon-" + bytes.joinToString("") { "%02x".format(it) }
}

/** صورة بالمحادثة: مصغرة فخمة، والضغط يفتحها كاملة. */
@Composable
private fun MediaImage(event: MonitorEvent) {
    var full by remember(event.id) { mutableStateOf(false) }
    val bitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(
        initialValue = BitmapCache.get(event.media), event.media) {
        if (value == null) value = withContext(Dispatchers.IO) {
            BitmapCache.decode(event.media)
        }
    }
    val bmp = bitmap ?: return
    Image(
        bitmap = bmp,
        contentDescription = "صورة من " + event.who,
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxWidth().height(210.dp)
            .clip(RoundedCornerShape(14.dp))
            .border(0.8.dp, Gold.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
            .clickable { full = true },
    )
    if (full) {
        androidx.compose.ui.window.Dialog(onDismissRequest = { full = false }) {
            Image(
                bitmap = bmp,
                contentDescription = "صورة كاملة",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .clickable { full = false },
            )
        }
    }
}

/** ملصق/متحرك بصورته الحقيقية، والمتحرك يشتغل فعلاً. */
@Composable
private fun MediaSticker(event: MonitorEvent) {
    val bytes by produceState<ByteArray?>(initialValue = null, event.media) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                android.util.Base64.decode(event.media, android.util.Base64.DEFAULT)
            }.getOrNull()
        }
    }
    // فك الملصق بالخلفية: فكه بخيط الواجهة كان يعلّق التمرير.
    // كل الـhooks قبل أي return حتى لا يتغير عددها بين رسم وآخر.
    val drawable by produceState<android.graphics.drawable.Drawable?>(
        initialValue = null, event.id, bytes) {
        val stickerBytes = bytes ?: return@produceState
        value = withContext(Dispatchers.IO) {
            runCatching {
                if (android.os.Build.VERSION.SDK_INT >= 28) {
                    val source = android.graphics.ImageDecoder.createSource(
                        java.nio.ByteBuffer.wrap(stickerBytes))
                    android.graphics.ImageDecoder.decodeDrawable(source)
                } else {
                    android.graphics.drawable.BitmapDrawable(
                        android.content.res.Resources.getSystem(),
                        android.graphics.BitmapFactory.decodeByteArray(
                            stickerBytes, 0, stickerBytes.size))
                }
            }.getOrNull()
        }
    }
    val d = drawable
    DisposableEffect(event.id, d) {
        val anim = d as? android.graphics.drawable.AnimatedImageDrawable
        anim?.apply {
            repeatCount =
                android.graphics.drawable.AnimatedImageDrawable.REPEAT_INFINITE
            start()
        }
        onDispose { runCatching { anim?.stop() } }
    }
    if (d == null) return
    androidx.compose.ui.viewinterop.AndroidView(
        factory = { ctx ->
            android.widget.ImageView(ctx).apply {
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                adjustViewBounds = true
            }
        },
        update = { view -> if (view.drawable !== d) view.setImageDrawable(d) },
        modifier = Modifier.fillMaxWidth().height(200.dp),
    )
}

/** بصمة بالمحادثة: مشغل ومدة وموجة، تشغيل/إيقاف بضغطة. */
@Composable
private fun MediaAudio(event: MonitorEvent) {
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    var playing by remember(event.id) { mutableStateOf(false) }
    var progress by remember(event.id) { mutableStateOf(0f) }
    val player = remember(event.id) { android.media.MediaPlayer() }
    DisposableEffect(event.id) {
        onDispose { runCatching { player.stop() }; runCatching { player.release() } }
    }
    LaunchedEffect(playing) {
        while (playing) {
            val dur = runCatching { player.duration }.getOrDefault(0)
            val pos = runCatching { player.currentPosition }.getOrDefault(0)
            if (dur > 0) progress = pos.toFloat() / dur
            if (dur > 0 && pos >= dur - 150) { playing = false; progress = 0f }
            delay(200)
        }
    }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
            .background(Bg2.copy(alpha = 0.75f))
            .border(0.8.dp, Gold.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(38.dp).clip(CircleShape)
                .background(Brush.horizontalGradient(listOf(Crimson, Color(0xFF7A5A1E))))
                .clickable {
                    if (playing) {
                        runCatching { player.pause() }; playing = false
                    } else {
                        // فك/كتابة/تحضير بالخلفية لا بخيط الواجهة.
                        scope.launch(Dispatchers.IO) {
                            val ok = runCatching {
                                if (progress == 0f) {
                                    val bytes = android.util.Base64.decode(
                                        event.media, android.util.Base64.DEFAULT)
                                    val file = java.io.File(
                                        context.cacheDir, "voice-" + event.id.hashCode() + ".ogg")
                                    file.writeBytes(bytes)
                                    player.reset()
                                    player.setDataSource(file.absolutePath)
                                    player.prepare()
                                    player.setOnCompletionListener {
                                        playing = false; progress = 0f
                                    }
                                }
                                player.start(); true
                            }.getOrDefault(false)
                            if (ok) withContext(Dispatchers.Main) { playing = true }
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Text(if (playing) "❚❚" else "▶", color = Ivory, fontSize = 15.sp,
                fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.width(10.dp))
        // موجة صوتية من بصمة البيانات نفسها، تتقدم مع التشغيل.
        Row(
            Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            val seed = event.media.hashCode()
            repeat(28) { i ->
                val h = 6 + kotlin.math.abs((seed shr (i % 24)) + i * 7) % 20
                Box(
                    Modifier.width(3.dp).height(h.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(
                            if (i / 28f <= progress) GoldBright
                            else Muted.copy(alpha = 0.55f)
                        )
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Text(
            if (event.duration > 0) "%d:%02d".format(
                event.duration / 60, event.duration % 60) else "بصمة",
            color = Muted, fontSize = 12.sp,
        )
    }
}
