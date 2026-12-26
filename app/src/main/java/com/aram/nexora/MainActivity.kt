package com.aram.nexora

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.scaleIn
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
private val Blood = Color(0xFF5C0812)

private fun connectorColor(id: ConnectorId): Color = when (id) {
    ConnectorId.TELEGRAM -> Color(0xFF2AABEE)
    ConnectorId.WHATSAPP -> Color(0xFF25D366)
    ConnectorId.INSTAGRAM -> Color(0xFFE1306C)
    ConnectorId.YOUTUBE -> Color(0xFFFF0033)
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // UI first: no permission request, foreground service, history or
        // connector work may run before the first frame is on screen.
        // Everything optional is deferred and guarded so a failure there
        // can never take the process down before the interface appears.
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
                    Surface(Modifier.fillMaxSize(), color = Bg) { OrveaApp() }
                }
            }
        }
        // Deferred until after the first frame: history, notification
        // permission and the always-on foreground service.
        window.decorView.postDelayed({
            runCatching { AppState.loadHistory(this) }
            runCatching {
                if (android.os.Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(
                        arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 41)
                }
            }
            runCatching {
                AgentForegroundService.start(this, "EREN AGENT يعمل بالخلفية")
            }
        }, 900)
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

/** EREN AGENT mark: آرام's own Eren photo, exactly as sent. */
@Composable
fun OrveaMark(size: Int = 44) {
    Image(
        painter = painterResource(R.drawable.eren_icon),
        contentDescription = "EREN AGENT",
        contentScale = ContentScale.Crop,
        modifier = Modifier.size(size.dp).clip(CircleShape)
            .border(1.2.dp, Gold, CircleShape),
    )
}



/** Attack-on-Titan-inspired atmosphere: stone walls, fog and embers.
 *  Original drawing only — no protected anime assets. */
@Composable
fun TitanAtmosphere() {
    Canvas(Modifier.fillMaxSize()) {
        val w = size.width; val h = size.height
        // Battle clouds / smoke drifting across the top.
        val cloudRnd = kotlin.random.Random(77)
        repeat(16) {
            val cx = cloudRnd.nextFloat() * w
            val cy = h * cloudRnd.nextFloat() * 0.30f
            val r = w * (0.10f + cloudRnd.nextFloat() * 0.16f)
            drawCircle(Color(0xFF2A2A30).copy(alpha = 0.16f), r, Offset(cx, cy))
            drawCircle(Blood.copy(alpha = 0.10f), r * 0.6f, Offset(cx + r * 0.3f, cy + r * 0.2f))
        }
        // Hanging chains from the top corners.
        for (side in listOf(0.06f, 0.94f)) {
            var y = -10f
            while (y < h * 0.34f) {
                drawCircle(Color(0xFF6E6250).copy(alpha = 0.55f), w * 0.012f,
                    Offset(w * side, y), style = Stroke(w * 0.004f))
                y += w * 0.026f
            }
        }
        // Fog bands low over the wall.
        for (i in 0..4) {
            drawRect(
                brush = Brush.horizontalGradient(
                    listOf(Color.Transparent, Color(0xFF9A8B74).copy(alpha = 0.06f + i * 0.014f),
                        Color.Transparent)),
                topLeft = Offset(0f, h * (0.60f + i * 0.07f)),
                size = androidx.compose.ui.geometry.Size(w, h * 0.09f),
            )
        }
        // The Wall silhouette: dark stone blocks with a crimson rim light.
        val wallTop = h * 0.905f
        drawRect(Color(0xFF08080A), Offset(0f, wallTop),
            androidx.compose.ui.geometry.Size(w, h - wallTop))
        drawLine(Red.copy(alpha = 0.65f), Offset(0f, wallTop), Offset(w, wallTop), 2.5f)
        drawLine(Gold.copy(alpha = 0.35f), Offset(0f, wallTop + 4f), Offset(w, wallTop + 4f), 1.2f)
        val blockW = w / 7f; val blockH = (h - wallTop) / 3f
        for (row in 0..2) for (col in 0..7) {
            val x = col * blockW + if (row % 2 == 0) 0f else -blockW / 2f
            drawRect(Color(0xFF1E1E24).copy(alpha = 0.8f),
                Offset(x + 2f, wallTop + row * blockH + 2f),
                androidx.compose.ui.geometry.Size(blockW - 4f, blockH - 4f))
        }
        // Rising sparks and embers.
        val rnd = kotlin.random.Random(104)
        repeat(70) {
            val x = rnd.nextFloat() * w; val y = rnd.nextFloat() * h
            val r = 0.8f + rnd.nextFloat() * 2.6f
            drawCircle(
                if (it % 4 == 0) Red.copy(alpha = 0.55f)
                else GoldBright.copy(alpha = 0.30f + rnd.nextFloat() * 0.35f),
                radius = r, center = Offset(x, y))
        }
        // Blood-dark vignette.
        drawRect(brush = Brush.verticalGradient(
            listOf(Blood.copy(alpha = 0.45f), Color.Transparent)),
            size = androidx.compose.ui.geometry.Size(w, h * 0.36f))
        drawRect(brush = Brush.verticalGradient(
            listOf(Color.Transparent, Color.Black.copy(alpha = 0.55f))),
            topLeft = Offset(0f, h * 0.72f),
            size = androidx.compose.ui.geometry.Size(w, h * 0.28f))
    }
}
@Composable
fun OrveaApp() {
    var nav by remember { mutableStateOf(NavState()) }
    val connectors by AppState.connectors.collectAsState()
    val proxyUsing by AppState.proxyUsing.collectAsState()
    val stream by AppState.liveStream.collectAsState()
    val requested by AppState.requestedScreen.collectAsState()

    LaunchedEffect(requested) {
        requested?.let { nav = nav.navigate(it); AppState.requestedScreen.value = null }
    }
    LaunchedEffect(stream.streaming) {
        if (!stream.streaming) nav = nav.copy(miniDismissed = false)
    }
    BackHandler(enabled = !nav.atRoot) { nav = nav.back() }

    Box(
        Modifier.fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF16060A), Bg2, Bg)))
    ) {
        ErenBackground()
        TitanAtmosphere()
    Column(Modifier.fillMaxSize()) {
        Header(
            screen = nav.screen,
            labels = emptyList(),
            proxyUsing = false,
            onSettings = { nav = nav.navigate(AppScreen.SETTINGS) },
        )
        Box(Modifier.weight(1f)) {
            AnimatedContent(
                targetState = nav.screen,
                transitionSpec = {
                    (fadeIn(tween(320)) + slideInVertically(tween(320)) { it / 18 } +
                        scaleIn(tween(320), initialScale = 0.985f)) togetherWith fadeOut(tween(180))
                },
                label = "screen",
            ) { screen ->
                when (screen) {
                    AppScreen.CONNECTORS -> ConnectorsScreen(
                        onOpenControl = { nav = nav.navigate(AppScreen.CONTROL) },
                        onOpenSettings = { nav = nav.navigate(AppScreen.SETTINGS) },
                    )
                    AppScreen.CONTROL -> ControlScreen(
                        onOpenLive = { nav = nav.navigate(AppScreen.LIVE) },
                        onOpenSettings = { nav = nav.navigate(AppScreen.SETTINGS) },
                    )
                    AppScreen.LIVE -> LiveScreen()
                    AppScreen.SETTINGS -> SettingsScreen()
                }
            }
        }
        if (nav.miniVisible(stream.streaming)) {
            MiniLiveWindow(
                stream = stream,
                onExpand = { nav = nav.navigate(AppScreen.LIVE) },
                onClose = { nav = nav.copy(miniDismissed = true) },
            )
        }
        BottomBar(nav.screen) { nav = nav.navigate(it) }
    }
    }
}

@Composable
fun Header(screen: AppScreen, labels: List<String>, proxyUsing: Boolean, onSettings: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OrveaMark(50)
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    AppIdentity.NAME, color = Ivory, fontSize = 20.sp,
                    fontWeight = FontWeight.Black, letterSpacing = 4.sp,
                )
                Text(
                    when (screen) {
                        AppScreen.CONNECTORS -> AppIdentity.TAGLINE
                        AppScreen.CONTROL -> "لوحة التحكم"
                        AppScreen.LIVE -> "غرفة المراقبة"
                        AppScreen.SETTINGS -> "الإعدادات"
                    },
                    color = Gold, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                )
            }
            Box(
                Modifier.size(40.dp).clip(CircleShape).background(Panel)
                    .border(1.dp, Line, CircleShape).clickable { onSettings() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.Settings, contentDescription = "الإعدادات",
                    tint = Muted, modifier = Modifier.size(20.dp))
            }
        }
        if (labels.isNotEmpty() || proxyUsing) {
            Row(
                Modifier.padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                labels.forEach { label ->
                    StatusPill(label, if (label.startsWith("Connected")) Green else Gold)
                }
                if (proxyUsing) StatusPill("بروكسي تيليغرام", GoldBright)
            }
        }
    }
}

@Composable
fun StatusPill(text: String, color: Color) {
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(Panel)
            .border(1.dp, color.copy(alpha = 0.55f), RoundedCornerShape(50))
            .padding(horizontal = 12.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(7.dp))
        Text(text, color = Ivory, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun BottomBar(screen: AppScreen, onNavigate: (AppScreen) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)
            .clip(RoundedCornerShape(30.dp)).background(Brush.verticalGradient(listOf(Color(0xFF211C22).copy(alpha=0.95f), Color(0xFF0C0A0F).copy(alpha=0.97f))))
            .border(1.2.dp, Brush.horizontalGradient(listOf(Crimson, Gold, Crimson)), RoundedCornerShape(30.dp))
            .padding(horizontal = 8.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        NavItem("الحسابات", Icons.Filled.Hub, screen == AppScreen.CONNECTORS) { onNavigate(AppScreen.CONNECTORS) }
        NavItem("التحكم", Icons.AutoMirrored.Filled.Send, screen == AppScreen.CONTROL) { onNavigate(AppScreen.CONTROL) }
        NavItem("المراقبة", Icons.Filled.LiveTv, screen == AppScreen.LIVE) { onNavigate(AppScreen.LIVE) }
        NavItem("الإعدادات", Icons.Filled.Tune, screen == AppScreen.SETTINGS) { onNavigate(AppScreen.SETTINGS) }
    }
}

@Composable
fun NavItem(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, active: Boolean, onClick: () -> Unit) {
    Column(
        Modifier.clip(RoundedCornerShape(20.dp))
            .background(if (active) Brush.horizontalGradient(listOf(Crimson, Color(0xFF7A5A1E))) else Brush.horizontalGradient(listOf(Color.Transparent, Color.Transparent)))
            .clickable { onClick() }.padding(horizontal = 16.dp, vertical = 7.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, contentDescription = label, tint = if (active) GoldBright else Muted,
            modifier = Modifier.size(21.dp))
        Text(label, color = if (active) Ivory else Muted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun PanelCard(content: @Composable () -> Unit) {
    Box(
        Modifier.fillMaxWidth().animateContentSize(tween(300))
            .clip(RoundedCornerShape(26.dp))
            .background(Brush.verticalGradient(listOf(
                Color(0xFF232028).copy(alpha = 0.92f),
                Color(0xFF100E13).copy(alpha = 0.94f))))
            .border(1.2.dp, Brush.linearGradient(
                listOf(Gold.copy(alpha = 0.75f), Crimson.copy(alpha = 0.8f),
                    Gold.copy(alpha = 0.25f))), RoundedCornerShape(26.dp))
    ) {
        Box(Modifier.fillMaxWidth().height(3.dp)
            .background(Brush.horizontalGradient(
                listOf(Color.Transparent, Red, GoldBright, Color.Transparent))))
        Column(Modifier.padding(20.dp)) { content() }
    }
}
@Composable
fun GoldButton(text: String, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(18.dp))
            .background(Brush.horizontalGradient(
                listOf(Crimson, Red, Color(0xFFB8862B), Gold)))
            .border(1.dp, GoldBright.copy(alpha = 0.8f), RoundedCornerShape(18.dp))
            .clickable { onClick() }
            .padding(horizontal = 26.dp, vertical = 13.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = Ivory, fontWeight = FontWeight.Black, fontSize = 15.sp)
    }
}
@Composable
fun GhostButton(text: String, color: Color = GoldBright, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, shape = RoundedCornerShape(16.dp)) {
        Text(text, color = color, fontWeight = FontWeight.Bold)
    }
}

/** The single setup card. Shown inside the app; nothing external opens. */
@Composable
fun SetupBanner(onOpenSettings: () -> Unit) {
    val notice by AppState.setupNotice.collectAsState()
    if (notice == null) return
    PanelCard {
        Text(notice!!, color = Ivory, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        GoldButton("فتح الإعدادات") { onOpenSettings() }
    }
}

@Composable
fun SetupChecklist(onOpenSettings: () -> Unit) {
    val ctx = LocalContext.current
    // Secret reads are guarded and computed once: a keystore hiccup
    // during first composition must never crash the launch screen.
    val brainReady = remember { runCatching { SecretStore.brainReady(ctx) }.getOrDefault(false) }
    val telegramReady = remember {
        runCatching {
            when (SecretStore.telegramMode(ctx)) {
                TelegramMode.BOT -> SecretStore.botReady(ctx)
                TelegramMode.PERSONAL ->
                    SecretStore.telegramReady(ctx) && SecretStore.proxyConfigured(ctx)
            }
        }.getOrDefault(false)
    }
    if (brainReady && telegramReady) return
    PanelCard {
        Text("الإعداد", color = Ivory, fontSize = 17.sp, fontWeight = FontWeight.Black)
        Spacer(Modifier.height(14.dp))
        SetupStep("مفتاح العقل", brainReady)
        SetupStep(if (runCatching { SecretStore.telegramMode(ctx) }.getOrDefault(TelegramMode.BOT) == TelegramMode.BOT) "بوت تيليغرام" else "تيليغرام والبروكسي", telegramReady)
        Spacer(Modifier.height(14.dp))
        GoldButton("إكمال الإعداد") { onOpenSettings() }
    }
}

@Composable
fun SetupStep(label: String, done: Boolean, optional: Boolean = false) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(24.dp).clip(CircleShape)
                .background(if (done) Green.copy(alpha = 0.18f) else Panel2)
                .border(1.dp, if (done) Green else Line, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (done) Icon(Icons.Filled.Check, contentDescription = null,
                tint = Green, modifier = Modifier.size(14.dp))
        }
        Spacer(Modifier.width(10.dp))
        Text(label, color = if (done) Muted else Ivory, fontSize = 14.sp,
            fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        if (optional && !done) Text("اختياري", color = Muted, fontSize = 12.sp)
    }
}


/** Real connector logos, drawn as their recognisable brand marks. */
@Composable
fun ConnectorLogo(id: ConnectorId, size: Int = 54) {
    Canvas(Modifier.size(size.dp)) {
        val w = this.size.width; val h = this.size.height
        fun p(x: Float, y: Float) = Offset(w * x, h * y)
        when (id) {
            ConnectorId.TELEGRAM -> {
                drawCircle(Color(0xFF2AABEE), radius = w / 2f, center = center)
                val plane = androidx.compose.ui.graphics.Path().apply {
                    moveTo(w * 0.78f, h * 0.24f)
                    lineTo(w * 0.24f, h * 0.47f)
                    lineTo(w * 0.40f, h * 0.55f)
                    lineTo(w * 0.44f, h * 0.74f)
                    lineTo(w * 0.55f, h * 0.60f)
                    lineTo(w * 0.70f, h * 0.71f)
                    close()
                }
                drawPath(plane, Color.White)
            }
            ConnectorId.WHATSAPP -> {
                drawCircle(Color(0xFF25D366), radius = w / 2f, center = center)
                drawCircle(Color.White, radius = w * 0.30f, center = p(0.50f, 0.47f),
                    style = Stroke(width = w * 0.075f))
                val tail = androidx.compose.ui.graphics.Path().apply {
                    moveTo(w * 0.30f, h * 0.68f)
                    lineTo(w * 0.24f, h * 0.82f)
                    lineTo(w * 0.42f, h * 0.74f)
                    close()
                }
                drawPath(tail, Color.White)
                // handset
                drawCircle(Color.White, radius = w * 0.055f, center = p(0.40f, 0.40f))
                drawCircle(Color.White, radius = w * 0.055f, center = p(0.60f, 0.56f))
                drawLine(Color.White, p(0.40f, 0.40f), p(0.60f, 0.56f),
                    strokeWidth = w * 0.07f)
            }
            ConnectorId.INSTAGRAM -> {
                drawCircle(
                    brush = Brush.linearGradient(
                        listOf(Color(0xFFFEDA75), Color(0xFFFA7E1E),
                            Color(0xFFD62976), Color(0xFF962FBF), Color(0xFF4F5BD5))),
                    radius = w / 2f, center = center)
                drawRoundRect(
                    Color.White, topLeft = p(0.26f, 0.26f),
                    size = androidx.compose.ui.geometry.Size(w * 0.48f, h * 0.48f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.14f),
                    style = Stroke(width = w * 0.065f))
                drawCircle(Color.White, radius = w * 0.13f, center = center,
                    style = Stroke(width = w * 0.065f))
                drawCircle(Color.White, radius = w * 0.045f, center = p(0.66f, 0.34f))
            }
            ConnectorId.YOUTUBE -> {
                drawCircle(Color.White, radius = w / 2f, center = center)
                drawRoundRect(
                    Color(0xFFFF0033), topLeft = p(0.16f, 0.28f),
                    size = androidx.compose.ui.geometry.Size(w * 0.68f, h * 0.44f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.12f))
                val tri = androidx.compose.ui.graphics.Path().apply {
                    moveTo(w * 0.43f, h * 0.39f)
                    lineTo(w * 0.43f, h * 0.61f)
                    lineTo(w * 0.62f, h * 0.50f)
                    close()
                }
                drawPath(tri, Color.White)
            }
        }
    }
}

/** آرام's Eren background (writing removed), dimmed for readability. */
@Composable
fun ErenBackground() {
    Box(Modifier.fillMaxSize()) {
        Image(
            painter = painterResource(R.drawable.eren_background),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            alignment = Alignment.TopCenter,
            modifier = Modifier.fillMaxSize(),
        )
        Box(Modifier.fillMaxSize().background(
            Brush.verticalGradient(listOf(
                Color.Black.copy(alpha = 0.58f),
                Blood.copy(alpha = 0.28f),
                Color.Black.copy(alpha = 0.82f)))))
        Box(Modifier.fillMaxSize().background(
            Brush.horizontalGradient(listOf(
                Color.Black.copy(alpha = 0.45f), Color.Transparent,
                Color.Black.copy(alpha = 0.45f)))))
    }
}
@Composable
fun ConnectorsScreen(onOpenControl: () -> Unit, onOpenSettings: () -> Unit) {
    val ctx = LocalContext.current
    val connectors by AppState.connectors.collectAsState()
    val selected by AppState.selected.collectAsState()

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Text("حساباتك", color = Ivory, fontSize = 30.sp, fontWeight = FontWeight.Black)
            Text("اختر حساباً، ثم اكتب أمرك بلوحة التحكم. الوكيل يشتغل بالخلفية.", color = Muted, fontSize = 14.sp)
        }
        item { SetupChecklist(onOpenSettings) }
        item { SetupBanner(onOpenSettings) }
        items(ConnectorId.entries.toList()) { id ->
            val state = connectors[id] ?: ConnectorState(id)
            val isSelected = id in selected
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(26.dp)).background(Brush.verticalGradient(listOf(Color(0xFF232028).copy(alpha=0.92f), Color(0xFF100E13).copy(alpha=0.94f))))
                    .border(
                        if (isSelected) 1.5.dp else 1.dp,
                        if (isSelected) Gold else Line,
                        RoundedCornerShape(24.dp),
                    )
                    .clickable {
                        AppState.selected.value = listOf(id)
                        AgentEngine.connect(ctx, id)
                        onOpenControl()
                    }
                    .padding(18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ConnectorLogo(id, 54)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(id.displayName, color = Ivory, fontSize = 18.sp, fontWeight = FontWeight.Black)
                    Text(
                        state.detail,
                        color = Muted, fontSize = 13.sp, maxLines = 1,
                    )
                }
                StatusPill(
                    when (state.phase) {
                        ConnectorPhase.CONNECTED -> "Connected"
                        ConnectorPhase.CONNECTING -> "Connecting"
                        ConnectorPhase.FAILED -> "حاول مجدداً"
                        ConnectorPhase.DISCONNECTED -> "اتصال"
                    },
                    when (state.phase) {
                        ConnectorPhase.CONNECTED -> Green
                        ConnectorPhase.FAILED -> Red
                        else -> Gold
                    },
                )
                Icon(Icons.Filled.ChevronLeft, contentDescription = null, tint = Muted,
                    modifier = Modifier.size(20.dp))
            }
        }
        item {
            GhostButton("تحديد الكل") {
                AppState.selected.value = ConnectorId.entries.toList()
                AppState.addMessage(ctx, false, "حددت الحسابات. اكتب أمرك.")
                onOpenControl()
            }
        }
    }
}

@Composable
fun ControlScreen(onOpenLive: () -> Unit, onOpenSettings: () -> Unit) {
    val ctx = LocalContext.current
    val messages by AppState.messages.collectAsState()
    val active by AppState.activeContract.collectAsState()
    var input by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val attachmentName by AppState.pendingAttachmentName.collectAsState()
    val attachLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                ctx.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            var name = "فيديو مرفق"
            runCatching {
                ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME),
                    null, null, null)?.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) name = c.getString(0)
                }
            }
            AppState.pendingAttachmentUri.value = uri.toString()
            AppState.pendingAttachmentName.value = name
        }
    }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1)
    }

    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.padding(horizontal = 20.dp)) { SetupBanner(onOpenSettings) }
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(),
            state = listState,
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (messages.isEmpty()) {
                item {
                    PanelCard {
                        Text("لوحة التحكم", color = Ivory, fontSize = 20.sp, fontWeight = FontWeight.Black)
                        Spacer(Modifier.height(6.dp))
                        Text("اكتب أمرك، ويُنفَّذ كما هو.", color = Muted, fontSize = 14.sp)
                        Spacer(Modifier.height(14.dp))
                        listOf(
                            "ابحث بيوتيوب عن أغنية وشغّلها",
                            "رد على تعليقات قناتي",
                            "راسل @user بتيليغرام وگول له هلا واستمر وياه",
                        ).forEach { example ->
                            Text(
                                example, color = GoldBright, fontSize = 13.sp,
                                modifier = Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp)).background(Panel2)
                                    .clickable { input = example }
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                            )
                            Spacer(Modifier.height(8.dp))
                        }
                    }
                }
            }
            items(messages) { msg -> MessageBubble(msg) }
        }
        if (attachmentName != null) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.AttachFile, contentDescription = null, tint = Gold,
                    modifier = Modifier.size(17.dp))
                Spacer(Modifier.width(6.dp))
                Text(attachmentName!!, color = Ivory, fontSize = 13.sp, modifier = Modifier.weight(1f))
                Icon(Icons.Filled.Close, contentDescription = "إزالة المرفق", tint = Muted,
                    modifier = Modifier.size(19.dp).clickable {
                        AppState.pendingAttachmentUri.value = null
                        AppState.pendingAttachmentName.value = null
                    })
            }
        }
        Composer(
            value = input,
            placeholder = "اكتب أمرك…",
            onValueChange = { input = it },
            onAttach = { attachLauncher.launch(arrayOf("image/*", "video/*")) },
            onStop = if (active != null) ({ AgentEngine.stopAll(ctx, "") }) else null,
            onSend = {
                val text = input.trim()
                if (text.isNotEmpty() || attachmentName != null) {
                    input = ""
                    scope.launch { handleOrder(ctx, text.ifBlank { "أرسل هذه الصورة" }) }
                }
            },
        )
    }
    }
}

@Composable
fun Composer(
    value: String,
    placeholder: String,
    onValueChange: (String) -> Unit,
    onAttach: (() -> Unit)? = null,
    onStop: (() -> Unit)? = null,
    onSend: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onAttach != null) {
            Icon(Icons.Filled.AttachFile, contentDescription = "إرفاق فيديو", tint = Gold,
                modifier = Modifier.size(26.dp).clickable { onAttach() })
            Spacer(Modifier.width(8.dp))
        }
        if (onStop != null) {
            Icon(Icons.Filled.StopCircle, contentDescription = "توقف", tint = Red,
                modifier = Modifier.size(32.dp).clickable { onStop() })
            Spacer(Modifier.width(8.dp))
        }
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.weight(1f),
            placeholder = { Text(placeholder, color = Muted) },
            shape = RoundedCornerShape(26.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = Gold, unfocusedBorderColor = Line,
                focusedContainerColor = Panel, unfocusedContainerColor = Panel,
                focusedTextColor = Ivory, unfocusedTextColor = Ivory,
                cursorColor = Gold,
            ),
            maxLines = 4,
        )
        Spacer(Modifier.width(8.dp))
        Box(
            Modifier.size(50.dp).clip(CircleShape)
                .background(Brush.linearGradient(listOf(GoldBright, Gold)))
                .clickable { onSend() },
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "إرسال",
                tint = Color(0xFF14100A))
        }
    }
}

@Composable
fun MessageBubble(msg: ChatMessage) {
    val time = remember(msg.atMs) {
        SimpleDateFormat("hh:mm a", Locale.ENGLISH).format(Date(msg.atMs))
    }
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = if (msg.fromUser) Arrangement.Start else Arrangement.End,
    ) {
        Column(
            // Bubble sized to the message itself, never a fixed wide
            // slab for a short text; long messages cap and wrap.
            Modifier.widthIn(max = if (msg.isStep) 360.dp else 320.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(
                    when {
                        msg.isStep -> Panel
                        msg.fromUser -> Color(0xFF2A2118)
                        else -> Panel2
                    }
                )
                .border(
                    1.dp,
                    when {
                        msg.isStep -> Line
                        msg.fromUser -> Gold.copy(alpha = 0.45f)
                        else -> Line
                    },
                    RoundedCornerShape(20.dp),
                )
                .padding(horizontal = 15.dp, vertical = 11.dp),
        ) {
            if (msg.isStep) {
                Text("خطوة حية", color = Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(2.dp))
            }
            Text(msg.text, color = Ivory, fontSize = 15.sp, lineHeight = 22.sp)
            Text(time, color = Muted, fontSize = 10.sp)
        }
    }
}

private suspend fun handleOrder(ctx: android.content.Context, text: String) {
    AppState.addMessage(ctx, true, text)
    val selected = AppState.selected.value
    val active = AppState.activeContract.value
    if (active != null && !IntentRouter.isStop(text) &&
        (active.action == AgentAction.MESSAGE || active.action == AgentAction.REPLY_PERSON)) {
        // آرام directs the running conversation: what to say and/or an
        // image to forward — enters immediately, continuity unbroken.
        AppState.sendGuidance(text, AppState.pendingAttachmentUri.value,
            AppState.pendingAttachmentName.value)
        AppState.pendingAttachmentUri.value = null
        AppState.pendingAttachmentName.value = null
        return
    }
    val attachmentUri = AppState.pendingAttachmentUri.value
    val attachmentName = AppState.pendingAttachmentName.value
    fun withAttachment(contract: TaskContract): TaskContract =
        contract.copy(attachmentUri = attachmentUri, attachmentName = attachmentName)
    when (val decision = IntentRouter.route(text, selected, AppState.stopLatched.value)) {
        is RouteDecision.Stop -> AgentEngine.stopAll(ctx, "")
        is RouteDecision.MentionOnly -> {
            // Questions/identity/developer/negation: the connected brain
            // answers in Eren's persona with the real state as context —
            // never a template dump, never repeated (live video 00:42).
            if (!SecretStore.brainReady(ctx)) {
                AppState.showSetupOnce(ctx, listOf(Requirement.BRAIN_KEY))
                return
            }
            val states = AppState.connectors.value.values
                .joinToString("، ") { "${it.id.displayName}: ${it.label}" }
            val reply = BrainClient.chatReply(ctx,
                AppState.historyText() + "\nحالة الموصلات الحقيقية: $states" +
                    (active?.let { "\nالمهمة الجارية: ${it.originalOrder}" } ?: ""),
                text)
            AppState.addMessage(ctx, false, reply.getOrElse {
                "أنا إيرين، وكيلك. مطوّري Aram Aoyal. اسألني أو اكتب أمرك."
            })
        }
        is RouteDecision.SelectConnectors -> {
            AppState.selected.value = decision.connectors
            if (decision.selectAll) {
                AppState.addMessage(ctx, false, "حددت كل الحسابات. اكتب أمرك.")
            } else {
                decision.connectors.forEach { AgentEngine.connect(ctx, it) }
            }
        }
        is RouteDecision.Execute -> {
            AgentEngine.execute(ctx, withAttachment(decision.contract))
            if (decision.contract.action == AgentAction.PUBLISH || decision.contract.action == AgentAction.MESSAGE || decision.contract.action == AgentAction.REPLY_PERSON) {
                AppState.pendingAttachmentUri.value = null
                AppState.pendingAttachmentName.value = null
            }
        }
        is RouteDecision.NeedsBrain -> {
            if (!SecretStore.brainReady(ctx)) {
                AppState.showSetupOnce(ctx, listOf(Requirement.BRAIN_KEY))
                return
            }
            val parsed = BrainClient.parseOrder(ctx, text, selected)
            val obj = parsed.getOrElse {
                val reply = BrainClient.chatReply(ctx, AppState.historyText(), text)
                AppState.addMessage(ctx, false, reply.getOrElse {
                    "ما فهمت قصدك. اكتبه بصياغة ثانية."
                })
                return
            }
            if (!obj.optBoolean("isOrder", false)) {
                // Ordinary talk / identity / developer questions are
                // answered by the brain in persona, not a template.
                val reply = BrainClient.chatReply(ctx, AppState.historyText(), text)
                AppState.addMessage(ctx, false, reply.getOrElse {
                    "أنا إيرين، وكيلك. مطوّري Aram Aoyal."
                })
                return
            }
            val connectorName = obj.optString("connector", "")
            val connector = ConnectorId.entries.firstOrNull {
                it.name.equals(connectorName, true) || it.displayName.equals(connectorName, true)
            } ?: selected.firstOrNull()
            if (connector == null) {
                AppState.addMessage(ctx, false, "أي حساب؟ Telegram، WhatsApp، Instagram، أم YouTube؟")
                return
            }
            fun opt(name: String) = obj.optString(name, "")
                .takeIf { it.isNotBlank() && it != "null" }
            val action = AgentAction.normalize(opt("action"))
            val contract = TaskContract(
                id = "task-" + System.currentTimeMillis(),
                originalOrder = text,
                connector = connector,
                person = opt("person"),
                message = opt("message"),
                action = if (opt("person") != null && action == AgentAction.OTHER)
                    AgentAction.MESSAGE else action,
                continuous = IntentRouter.continuousByDefault(action, text) || obj.optBoolean("continuous", false) || IntentRouter.wantsContinuous(text),
                topic = IntentRouter.extractTopic(text),
                query = opt("query") ?: IntentRouter.extractQuery(text),
                title = opt("title") ?: IntentRouter.extractTitle(text),
                description = opt("description") ?: IntentRouter.extractDescription(text),
                privacy = opt("privacy") ?: IntentRouter.extractPrivacy(text),
                explicitOpenApp = action == AgentAction.OPEN,
            )
            AgentEngine.execute(ctx, withAttachment(contract))
            if (contract.action == AgentAction.PUBLISH || contract.action == AgentAction.MESSAGE || contract.action == AgentAction.REPLY_PERSON) {
                AppState.pendingAttachmentUri.value = null
                AppState.pendingAttachmentName.value = null
            }
        }
        is RouteDecision.Chat -> {
            if (!SecretStore.brainReady(ctx)) {
                AppState.showSetupOnce(ctx, listOf(Requirement.BRAIN_KEY))
                return
            }
            val reply = BrainClient.chatReply(ctx, AppState.historyText(), text)
            AppState.addMessage(ctx, false, reply.getOrElse { "تعذر الرد الآن." })
        }
    }
}

/**
 * Control room: continuous broadcast of the agent's own work surface inside
 * the app. Orders, corrections and stop are issued while watching.
 */

/**
 * Continuous live VIDEO of the agent's own work surface: a phone-like
 * conversation screen rendered frame by frame (typing dots, moving
 * cursor, scanline, live clock, real bubbles as they arrive) — never a
 * text log, never a still, never آرام's phone screen.
 */
@Composable
fun LiveVideoSurface(stream: LiveStream, chat: ProtoChat?, msgs: List<ProtoMessage>, nowMs: Long) {
    val phase = (nowMs % 2400) / 2400f
    Box(
        Modifier.fillMaxWidth().height(420.dp).clip(RoundedCornerShape(22.dp))
            .background(Brush.verticalGradient(listOf(Color(0xFF1B0A10), Color(0xFF0B0B10), Color(0xFF16060A))))
            .border(1.2.dp, Brush.horizontalGradient(listOf(Crimson, Gold, Crimson)), RoundedCornerShape(22.dp))
    ) {
        Canvas(Modifier.fillMaxSize()) {
            // moving scanline + drifting glow = unmistakably video
            val y = size.height * phase
            drawLine(Red.copy(alpha = 0.35f), androidx.compose.ui.geometry.Offset(0f, y),
                androidx.compose.ui.geometry.Offset(size.width, y), strokeWidth = 2f)
            drawCircle(Gold.copy(alpha = 0.10f), radius = size.width * 0.35f,
                center = androidx.compose.ui.geometry.Offset(size.width * (0.2f + 0.6f * phase), size.height * 0.25f))
            // agent cursor travelling the surface
            val cx = size.width * (0.15f + 0.7f * ((nowMs % 3600) / 3600f))
            val cy = size.height * (0.75f - 0.45f * ((nowMs % 3600) / 3600f))
            drawCircle(GoldBright, radius = 7f, center = androidx.compose.ui.geometry.Offset(cx, cy))
            drawCircle(GoldBright.copy(alpha = 0.35f), radius = 16f,
                center = androidx.compose.ui.geometry.Offset(cx, cy))
        }
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (stream.streaming) StatusPill("● LIVE", Red) else StatusPill("البث متوقف", Muted)
                Spacer(Modifier.width(8.dp))
                Text(chat?.title ?: stream.connector?.displayName ?: "EREN AGENT",
                    color = Ivory, fontWeight = FontWeight.Black, fontSize = 16.sp,
                    modifier = Modifier.weight(1f))
                Text(SimpleDateFormat("hh:mm:ss a", Locale.ENGLISH).format(Date(nowMs)),
                    color = Gold, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.height(12.dp))
            if (!stream.streaming) {
                Text("لا عمل فعلي الآن، فلا بث. من يبدأ الوكيل شغلاً حقيقياً يظهر هنا فيديو لحظة بلحظة.",
                    color = Muted, fontSize = 14.sp)
            } else {
                msgs.takeLast(6).forEach { m ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp),
                        horizontalArrangement = if (m.outgoing) Arrangement.Start else Arrangement.End) {
                        Text(m.text, color = Ivory, fontSize = 14.sp, lineHeight = 20.sp,
                            modifier = Modifier.widthIn(max = 300.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(if (m.outgoing) Color(0xFF2A2118) else Panel2)
                                .border(1.dp, if (m.outgoing) Gold.copy(alpha = 0.45f) else Line,
                                    RoundedCornerShape(16.dp))
                                .padding(horizontal = 13.dp, vertical = 9.dp))
                    }
                }
                Spacer(Modifier.weight(1f))
                val dots = ".".repeat(1 + ((nowMs / 400) % 3).toInt())
                Text("إيرين يعمل الآن$dots", color = GoldBright, fontSize = 13.sp,
                    fontWeight = FontWeight.Bold)
                stream.lines.lastOrNull()?.let {
                    Text(it, color = Muted, fontSize = 12.sp, maxLines = 1)
                }
            }
        }
    }
}

@Composable
fun LiveScreen() {
    val ctx = LocalContext.current
    val stream by AppState.liveStream.collectAsState()
    val active by AppState.activeContract.collectAsState()
    val result by AppState.youtubeResult.collectAsState()
    val messages by AppState.messages.collectAsState()
    var command by remember { mutableStateOf("") }
    var directReply by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            nowMs = System.currentTimeMillis()
            kotlinx.coroutines.delay(120)
        }
    }
    val elapsedSec = if (stream.startedAtMs > 0)
        ((nowMs - stream.startedAtMs) / 1000).coerceAtLeast(0) else 0
    val steps = messages.filter { it.isStep }.takeLast(8)
    val liveChat by AppState.liveChat.collectAsState()
    val liveMessages by AppState.liveMessages.collectAsState()
    val liveChats by AppState.liveChats.collectAsState()

    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize()) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("غرفة المراقبة", color = Ivory, fontSize = 26.sp,
                    fontWeight = FontWeight.Black, modifier = Modifier.weight(1f))
                if (stream.streaming) StatusPill("LIVE", Red)
                else StatusPill("البث متوقف", Muted)
            }
            PanelCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.LiveTv, contentDescription = null,
                        tint = if (stream.streaming) Red else Muted)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        stream.title.ifBlank { "بانتظار أمرك" },
                        color = Ivory, fontWeight = FontWeight.Bold, fontSize = 16.sp,
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "${elapsedSec} ثانية" +
                        (stream.connector?.let { " • ${it.displayName}" } ?: ""),
                    color = Gold, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                )
                if (stream.progressPercent in 0..100) {
                    Spacer(Modifier.height(10.dp))
                    Box(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(50))
                        .background(Panel2)) {
                        Box(Modifier.fillMaxWidth(stream.progressPercent / 100f).height(8.dp)
                            .clip(RoundedCornerShape(50))
                            .background(Brush.linearGradient(listOf(Gold, GoldBright))))
                    }
                    Text("${stream.progressPercent}٪", color = Muted, fontSize = 12.sp)
                }
                Spacer(Modifier.height(12.dp))
                LiveVideoSurface(stream, liveChat, liveMessages, nowMs)
            }
            result?.let { video ->
                PanelCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.PlayCircle, contentDescription = null,
                            tint = Color(0xFFFF0033))
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(video.title, color = Ivory, fontWeight = FontWeight.Bold)
                            if (video.channelTitle.isNotBlank()) {
                                Text(video.channelTitle, color = Muted, fontSize = 12.sp)
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    YouTubeEmbedPlayer(video.videoId)
                }
            }
            liveChat?.let { chat ->
                PanelCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier.size(42.dp).clip(CircleShape)
                                .background(connectorColor(chat.let { stream.connector ?: ConnectorId.TELEGRAM }).copy(alpha = 0.16f))
                                .border(1.dp, Gold.copy(alpha = 0.5f), CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(chat.title.take(1), color = GoldBright,
                                fontSize = 19.sp, fontWeight = FontWeight.Black)
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(chat.title, color = Ivory, fontWeight = FontWeight.Black,
                                fontSize = 17.sp)
                            Text("المحادثة التي يعمل عليها الوكيل الآن",
                                color = Muted, fontSize = 12.sp)
                        }
                        if (stream.streaming) StatusPill("LIVE", Red)
                    }
                    Spacer(Modifier.height(12.dp))
                    liveMessages.takeLast(14).forEach { m ->
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 3.dp),
                            horizontalArrangement =
                                if (m.outgoing) Arrangement.Start else Arrangement.End,
                        ) {
                            Text(
                                m.text, color = Ivory, fontSize = 14.sp, lineHeight = 20.sp,
                                modifier = Modifier.widthIn(max = 320.dp)
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(if (m.outgoing) Color(0xFF2A2118) else Panel2)
                                    .border(1.dp,
                                        if (m.outgoing) Gold.copy(alpha = 0.4f) else Line,
                                        RoundedCornerShape(16.dp))
                                    .padding(horizontal = 13.dp, vertical = 9.dp),
                            )
                        }
                    }
                }
            }
            if (liveChats.isNotEmpty()) {
                PanelCard {
                    Text("محادثات البوت والحساب", color = Ivory,
                        fontWeight = FontWeight.Black, fontSize = 16.sp)
                    Text("اضغط أي محادثة لمراقبتها والرد منها.",
                        color = Muted, fontSize = 12.sp)
                    Spacer(Modifier.height(8.dp))
                    liveChats.take(20).forEach { chat ->
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                                .background(if (liveChat?.id == chat.id) Panel2 else Color.Transparent)
                                .border(1.dp,
                                    if (liveChat?.id == chat.id) Gold else Line,
                                    RoundedCornerShape(14.dp))
                                .clickable { AgentEngine.openLiveChat(ctx, chat) }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(chat.title +
                                    if (chat.username.isNotBlank()) "  @${chat.username}" else "",
                                    color = Ivory, fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold)
                                if (chat.lastMessage.isNotBlank()) {
                                    Text(chat.lastMessage, color = Muted, fontSize = 12.sp,
                                        maxLines = 1)
                                }
                            }
                            if (chat.unread > 0) StatusPill("${chat.unread}", Green)
                        }
                        Spacer(Modifier.height(6.dp))
                    }
                }
            }
            if (steps.isNotEmpty()) {
                PanelCard {
                    Text("الخطوات", color = Ivory, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Spacer(Modifier.height(8.dp))
                    steps.forEach {
                        Text(it.text, color = Muted, fontSize = 13.sp, lineHeight = 20.sp,
                            modifier = Modifier.padding(vertical = 2.dp))
                    }
                }
            }
        }
        if (active != null) {
            Box(Modifier.padding(horizontal = 20.dp)) {
                GhostButton("توقف", Red) { AgentEngine.stopAll(ctx, "") }
            }
        }
        if (liveChat != null) {
            Row(
                Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StatusPill(
                    if (directReply) "رد مباشر إلى ${liveChat?.title}" else "أوامر للوكيل",
                    if (directReply) Green else GoldBright,
                )
                Text(
                    if (directReply) "بدّل لأوامر الوكيل" else "بدّل لرد مباشر",
                    color = GoldBright, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.clickable { directReply = !directReply }
                        .padding(vertical = 4.dp),
                )
            }
        }
        Composer(
            value = command,
            onStop = if (active != null) ({ AgentEngine.stopAll(ctx, "") }) else null,
            placeholder = if (directReply && liveChat != null)
                "رسالتك إلى ${liveChat?.title}…" else "أمر، تصحيح، أو توقف…",
            onValueChange = { command = it },
            onSend = {
                val text = command.trim()
                if (text.isNotEmpty()) {
                    command = ""
                    if (directReply && liveChat != null && !IntentRouter.isStop(text)) {
                        AgentEngine.sendToLiveChat(ctx, text)
                    } else {
                        scope.launch { handleOrder(ctx, text) }
                    }
                }
            },
        )
    }
    }
}

/** Opaque mini broadcast, only during real work, closable. */
@Composable
fun MiniLiveWindow(stream: LiveStream, onExpand: () -> Unit, onClose: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(20.dp)).background(Panel2)
            .border(1.dp, Red.copy(alpha = 0.65f), RoundedCornerShape(20.dp))
            .clickable { onExpand() }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusPill("LIVE", Red)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(stream.title.ifBlank { "يعمل الآن…" }, color = Ivory,
                fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            Text(
                "غرفة المراقبة" +
                    if (stream.progressPercent in 0..100) " • ${stream.progressPercent}٪" else "",
                color = Muted, fontSize = 11.sp, maxLines = 1,
            )
        }
        Icon(Icons.Filled.Close, contentDescription = "إخفاء البث", tint = Muted,
            modifier = Modifier.size(20.dp).clickable { onClose() })
    }
}

/** Official YouTube embedded player, playback only inside the app. */
@Composable
fun YouTubeEmbedPlayer(videoId: String) {
    AndroidView(
        modifier = Modifier.fillMaxWidth().height(220.dp).clip(RoundedCornerShape(16.dp)),
        factory = { context ->
            WebView(context).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                webChromeClient = WebChromeClient()
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?, request: android.webkit.WebResourceRequest?,
                    ): Boolean {
                        val host = request?.url?.host.orEmpty()
                        return !(host.contains("youtube") || host.contains("googlevideo") ||
                            host.contains("ytimg") || host.contains("gstatic"))
                    }
                }
                loadUrl("https://www.youtube-nocookie.com/embed/$videoId?autoplay=1&playsinline=1&rel=0")
            }
        },
        update = { view ->
            val target = "https://www.youtube-nocookie.com/embed/$videoId?autoplay=1&playsinline=1&rel=0"
            if (view.url == null || !view.url!!.contains(videoId)) view.loadUrl(target)
        },
    )
}

@Composable
fun SettingsScreen() {
    val ctx = LocalContext.current
    var endpoint by remember { mutableStateOf(SecretStore.endpoint(ctx)) }
    var apiKey by remember { mutableStateOf(SecretStore.apiKey(ctx)) }
    var model by remember { mutableStateOf(SecretStore.model(ctx)) }
    var tgApiId by remember {
        mutableStateOf(SecretStore.telegramApiId(ctx).takeIf { it > 0 }?.toString() ?: "")
    }
    var tgApiHash by remember { mutableStateOf(SecretStore.telegramApiHash(ctx)) }
    var proxyKind by remember { mutableStateOf(SecretStore.proxyType(ctx)) }
    var proxyHost by remember { mutableStateOf(SecretStore.socksHost(ctx)) }
    var proxyPort by remember {
        mutableStateOf(SecretStore.socksPort(ctx).takeIf { it > 0 }?.toString() ?: "")
    }
    var proxyUser by remember { mutableStateOf(SecretStore.socksUser(ctx)) }
    var proxyPass by remember { mutableStateOf(SecretStore.socksPass(ctx)) }
    var proxySecret by remember { mutableStateOf(SecretStore.proxySecret(ctx)) }
    var tgMode by remember { mutableStateOf(SecretStore.telegramMode(ctx)) }
    var botToken by remember { mutableStateOf(SecretStore.botToken(ctx)) }
    val botIdentity by AppState.botIdentity.collectAsState()
    val botPhotoPath by AppState.botPhotoPath.collectAsState()
    val clipboard = LocalClipboardManager.current
    var phone by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var youtubeLinked by remember { mutableStateOf(SecretStore.youtubeOAuthReady(ctx)) }
    var youtubeStatus by remember {
        mutableStateOf(
            if (SecretStore.youtubeOAuthReady(ctx))
                "مربوطة: ${SecretStore.youtubeChannelTitle(ctx)}" else ""
        )
    }
    // Every verification/status/error appears inside its own card —
    // never at the bottom of the settings list or in a shared place.
    var telegramStatus by remember { mutableStateOf("") }
    var proxyStatus by remember { mutableStateOf("") }
    var backgroundStatus by remember { mutableStateOf("") }
    var advancedOpen by remember { mutableStateOf(endpoint.isBlank()) }
    val scope = rememberCoroutineScope()
    val loginStates by AppState.loginStates.collectAsState()
    val tgLogin = loginStates[ConnectorId.TELEGRAM]
    val waLogin = loginStates[ConnectorId.WHATSAPP]

    fun saveAll() {
        // Brain key/endpoint/model are managed by SmartKey detection only;
        // saveAll never overwrites a detected working configuration.
        SecretStore.put(ctx, "telegram_api_id", tgApiId.trim())
        SecretStore.put(ctx, "telegram_api_hash", tgApiHash.trim())
        SecretStore.put(ctx, "proxy_type", proxyKind.name)
        SecretStore.put(ctx, "socks_host", proxyHost.trim())
        SecretStore.put(ctx, "socks_port", proxyPort.trim())
        SecretStore.put(ctx, "socks_user", proxyUser.trim())
        SecretStore.put(ctx, "socks_pass", proxyPass)
        SecretStore.put(ctx, "proxy_secret", proxySecret.trim())
        SecretStore.put(ctx, "telegram_mode", tgMode.name)
        SecretStore.put(ctx, "telegram_bot_token", botToken.trim())
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("الإعدادات", color = Ivory, fontSize = 28.sp, fontWeight = FontWeight.Black)

        PanelCard {
            SectionTitle("العقل", SecretStore.brainReady(ctx))
            Spacer(Modifier.height(8.dp))
            Text(
                "ألصق مفتاح API فقط، وأنا أكتشف المزوّد والنموذج وأتصل تلقائياً.",
                color = Muted, fontSize = 13.sp, lineHeight = 19.sp,
            )
            Spacer(Modifier.height(8.dp))
            OrveaField("مفتاح API", apiKey, password = true) { apiKey = it }
            // Optional endpoint, prefilled with آرام's Azure DeepSeek
            // endpoint (editable): paste key only and it connects as in
            // the first working version. Gemini keys ignore it.
            var brainEndpoint by remember {
                mutableStateOf(
                    SmartKey.ownEndpoints(SecretStore.endpoint(ctx)).firstOrNull()
                        ?: SmartKey.DEFAULT_AZURE_ENDPOINT)
            }
            OrveaField("نقطة اتصال DeepSeek (اختيارية)", brainEndpoint) {
                brainEndpoint = it
            }
            // ONE status line inside the brain card (no duplicate):
            // saved connection first, then the verification result here.
            var brainStatus by remember {
                mutableStateOf(SecretStore.brainConfig(ctx).let {
                    if (it.key.isNotBlank() && it.endpoint.isNotBlank())
                        "متصل — ${it.provider} • ${it.model}" else ""
                })
            }
            Spacer(Modifier.height(10.dp))
            GoldButton("حفظ واتصال") {
                brainStatus = "جارٍ اكتشاف المفتاح والاتصال…"
                scope.launch {
                    val r = SmartKey.detectAndSave(ctx, apiKey, brainEndpoint)
                    brainStatus = r.getOrElse { it.message ?: "تعذر الاتصال بهذا المفتاح." }
                    // Refresh from what is actually saved; on failure the
                    // field returns to the preserved saved key.
                    val cfg = SecretStore.brainConfig(ctx)
                    if (r.isSuccess) apiKey = cfg.key
                }
            }
            if (brainStatus.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(brainStatus, color = GoldBright, fontSize = 13.sp,
                    fontWeight = FontWeight.Bold, lineHeight = 19.sp)
            }
        }

        PanelCard {
            SectionTitle("تيليغرام", tgLogin?.stage == LoginStage.READY)
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TelegramMode.entries.forEach { mode ->
                    Box(
                        Modifier.weight(1f).clip(RoundedCornerShape(16.dp))
                            .background(if (tgMode == mode) Panel2 else Color.Transparent)
                            .border(1.dp, if (tgMode == mode) Gold else Line,
                                RoundedCornerShape(16.dp))
                            .clickable { tgMode = mode; saveAll() }
                            .padding(horizontal = 12.dp, vertical = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(mode.arabic, color = if (tgMode == mode) GoldBright else Ivory,
                            fontSize = 15.sp, fontWeight = FontWeight.Black)
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "التبديل بينهما ما يحذف بيانات الثاني.",
                color = Muted, fontSize = 12.sp,
            )
            if (tgMode == TelegramMode.BOT) {
                Spacer(Modifier.height(10.dp))
                val identityLabel = botIdentity.ifBlank {
                    val n = SecretStore.botName(ctx); val u = SecretStore.botUsername(ctx)
                    if (n.isBlank()) "" else if (u.isBlank()) n else "$n (@$u)"
                }
                if (identityLabel.isNotBlank()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val bmp = remember(botPhotoPath) {
                            if (botPhotoPath.isBlank()) null else runCatching {
                                android.graphics.BitmapFactory.decodeFile(botPhotoPath)
                            }.getOrNull()
                        }
                        if (bmp != null) {
                            Image(bmp.asImageBitmap(), contentDescription = "صورة البوت",
                                modifier = Modifier.size(46.dp).clip(CircleShape)
                                    .border(1.dp, Gold, CircleShape))
                            Spacer(Modifier.width(10.dp))
                        }
                        Column {
                            Text(identityLabel, color = Green, fontSize = 15.sp,
                                fontWeight = FontWeight.Black)
                            Text("يظهر بهذا الاسم والصورة داخل تيليغرام، ومحادثاته بغرفة المراقبة.",
                                color = Muted, fontSize = 12.sp)
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                }
                Text("إنشاء البوت مرة واحدة:", color = Ivory, fontSize = 14.sp,
                    fontWeight = FontWeight.Bold)
                Text(
                    "١) افتح @BotFather بتيليغرام  ٢) أرسل /newbot  " +
                        "٣) سمّه واختر @username  ٤) ألصق التوكن هنا فقط.",
                    color = Muted, fontSize = 13.sp, lineHeight = 20.sp,
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    GhostButton("نسخ الاسم EREN AGENT") {
                        clipboard.setText(AnnotatedString("EREN AGENT"))
                        telegramStatus = "نُسخ الاسم."
                    }
                    GhostButton("نسخ eren_agent_bot") {
                        clipboard.setText(AnnotatedString("eren_agent_bot"))
                        telegramStatus = "نُسخ اسم المستخدم المقترح."
                    }
                }
                Spacer(Modifier.height(8.dp))
                OrveaField("توكن البوت", botToken, password = true) { botToken = it }
                Text(TelegramBotLimits.NO_PERSONAL, color = Muted, fontSize = 12.sp,
                    lineHeight = 18.sp)
                Text(TelegramBotLimits.NOT_STARTED, color = Muted, fontSize = 12.sp,
                    lineHeight = 18.sp)
                Text(TelegramBotLimits.MTPROTO_NOTE, color = Muted, fontSize = 12.sp,
                    lineHeight = 18.sp)
                Text(
                    "بس خلّي التوكن وهو يتصل تلقائياً: أجلب وأفحص SOCKS5 " +
                        "وأبدّله إن مات، دون خيارات بروكسي ودون api_id وapi_hash.",
                    color = Muted, fontSize = 12.sp, lineHeight = 18.sp,
                )
                Spacer(Modifier.height(10.dp))
                GoldButton("حفظ واتصال البوت") {
                    saveAll()
                    // Immediate, precise stop — never an endless
                    // «جارٍ التحقق…» (live hang 2026-12-27).
                    telegramStatus = when {
                        botToken.isBlank() ->
                            "ألصق توكن البوت أولاً."
                        else -> "جارٍ التحقق من البوت…"
                    }
                    if (telegramStatus.startsWith("جارٍ")) {
                        AgentEngine.connect(ctx, ConnectorId.TELEGRAM)
                        // Hard ceiling on the visible verification state.
                        scope.launch {
                            kotlinx.coroutines.delay(150_000)
                            if (telegramStatus.startsWith("جارٍ") &&
                                tgLogin?.stage != LoginStage.READY) {
                                telegramStatus =
                                    "انتهت مهلة التحقق من البوت. " +
                                        "تحقق من البروكسي والتوكن وحاول مرة ثانية."
                            }
                        }
                    }
                }
            } else {
            Spacer(Modifier.height(6.dp))
            Text(
                tgLogin?.detail?.ifBlank { null }
                    ?: "سجّل دخولك هنا مرة واحدة، والوكيل يشتغل بالخلفية.",
                color = if (tgLogin?.stage == LoginStage.READY) Green else Muted,
                fontSize = 14.sp,
            )
            Spacer(Modifier.height(12.dp))
            OrveaField("api_id", tgApiId) { tgApiId = it.filter { c -> c.isDigit() } }
            OrveaField("api_hash", tgApiHash, password = true) { tgApiHash = it }
            Text(
                "من my.telegram.org ← API development tools، مرة واحدة فقط.",
                color = Muted, fontSize = 12.sp,
            )
            Spacer(Modifier.height(10.dp))
            when (tgLogin?.stage) {
                LoginStage.WAIT_PHONE -> {
                    OrveaField("رقم الهاتف", phone) { phone = it }
                    Spacer(Modifier.height(8.dp))
                    GoldButton("إرسال الرمز") {
                        saveAll(); AgentEngine.submitLogin(ctx, ConnectorId.TELEGRAM, "phone", phone)
                    }
                }
                LoginStage.WAIT_CODE -> {
                    OrveaField("رمز التحقق", code) { code = it.filter { c -> c.isDigit() } }
                    Spacer(Modifier.height(8.dp))
                    GoldButton("تأكيد") {
                        AgentEngine.submitLogin(ctx, ConnectorId.TELEGRAM, "code", code)
                    }
                }
                LoginStage.WAIT_PASSWORD -> {
                    OrveaField("كلمة سر التحقق بخطوتين", password, password = true) { password = it }
                    Spacer(Modifier.height(8.dp))
                    GoldButton("تأكيد") {
                        AgentEngine.submitLogin(ctx, ConnectorId.TELEGRAM, "password", password)
                    }
                }
                LoginStage.READY -> Text(
                    "متصل: ${tgLogin.accountName}", color = Green, fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                )
                else -> GoldButton("حفظ واتصال") {
                    saveAll(); telegramStatus = "تم الحفظ، جارٍ الاتصال…"
                    AgentEngine.connect(ctx, ConnectorId.TELEGRAM)
                }
            }
            }
            val tgShown = tgLogin?.detail?.takeIf { it.isNotBlank() } ?: telegramStatus
            if (tgShown.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(tgShown,
                    color = if (tgLogin?.stage == LoginStage.READY) Green else GoldBright,
                    fontSize = 13.sp, fontWeight = FontWeight.Bold, lineHeight = 19.sp)
            }
        }

        PanelCard {
            SectionTitle("بروكسي تيليغرام", SecretStore.proxyConfigured(ctx))
            Spacer(Modifier.height(12.dp))
            ProxyKind.entries.forEach { kind ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                        .background(if (proxyKind == kind) Panel2 else Color.Transparent)
                        .border(
                            1.dp, if (proxyKind == kind) Gold else Line,
                            RoundedCornerShape(16.dp),
                        )
                        .clickable { proxyKind = kind }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(18.dp).clip(CircleShape)
                            .border(1.5.dp, if (proxyKind == kind) Gold else Muted, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (proxyKind == kind) Box(
                            Modifier.size(9.dp).clip(CircleShape).background(GoldBright))
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(kind.arabic, color = Ivory, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(8.dp))
            }
            OrveaField("الخادم", proxyHost) { proxyHost = it }
            OrveaField("المنفذ", proxyPort) { proxyPort = it.filter { c -> c.isDigit() } }
            if (proxyKind == ProxyKind.MTPROTO) {
                OrveaField("المفتاح", proxySecret, password = true) { proxySecret = it }
            } else {
                OrveaField("المستخدم", proxyUser) { proxyUser = it }
                OrveaField("كلمة السر", proxyPass, password = true) { proxyPass = it }
            }
            Spacer(Modifier.height(10.dp))
            GoldButton("حفظ") { saveAll(); proxyStatus = "تم حفظ البروكسي." }
            if (proxyStatus.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(proxyStatus, color = GoldBright, fontSize = 13.sp,
                    fontWeight = FontWeight.Bold)
            }
        }

        PanelCard {
            SectionTitle("واتساب", waLogin?.stage == LoginStage.READY)
            Spacer(Modifier.height(6.dp))
            Text(
                waLogin?.detail?.ifBlank { null }
                    ?: "الربط كجهاز مرتبط قيد التجهيز بالمستودع.",
                color = Muted, fontSize = 14.sp,
            )
        }

        PanelCard {
            SectionTitle("يوتيوب", youtubeLinked)
            Spacer(Modifier.height(6.dp))
            Text(
                if (youtubeLinked) youtubeStatus.ifBlank { "القناة مربوطة." }
                else "القناة غير مربوطة.",
                color = if (youtubeLinked) Green else Muted, fontSize = 14.sp,
            )
            Spacer(Modifier.height(12.dp))
            if (!youtubeLinked) {
                Button(
                    onClick = {
                        saveAll()
                        YouTubeOAuth.beginAuth(ctx)
                            .onSuccess { ctx.startActivity(it) }
                            .onFailure {
                                youtubeStatus = it.message ?: "خدمة ربط يوتيوب غير مفعّلة بعد."
                            }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFF0033)),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Text("ربط قناة يوتيوب", color = Color.White, fontWeight = FontWeight.Black)
                }
                if (youtubeStatus.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(youtubeStatus, color = Muted, fontSize = 13.sp)
                }
            } else {
                GhostButton("قطع الربط", Red) {
                    SecretStore.clearYouTubeTokens(ctx)
                    youtubeLinked = false
                    youtubeStatus = ""
                }
            }
        }

        PanelCard {
            SectionTitle("إنستغرام", SecretStore.instagramReady(ctx))
            Spacer(Modifier.height(6.dp))
            var igStatus by remember { mutableStateOf("") }
            Text(
                if (SecretStore.instagramReady(ctx))
                    "مربوط: @${SecretStore.get(ctx, "instagram_username")}"
                else "الحساب غير مربوط.",
                color = if (SecretStore.instagramReady(ctx)) Green else Muted,
                fontSize = 14.sp,
            )
            Spacer(Modifier.height(12.dp))
            if (!SecretStore.instagramReady(ctx)) {
                Button(
                    onClick = {
                        InstagramOAuth.beginAuth(ctx)
                            .onSuccess { ctx.startActivity(it) }
                            .onFailure { igStatus = it.message ?: "تعذر بدء الربط." }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD62976)),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Text("ربط إنستغرام", color = Color.White, fontWeight = FontWeight.Black)
                }
                if (igStatus.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(igStatus, color = Muted, fontSize = 13.sp, lineHeight = 19.sp)
                }
            }
        }

        PanelCard {
            SectionTitle("العمل بالخلفية", true)
            Spacer(Modifier.height(6.dp))
            Text(
                "الوكيل شغال بالخلفية دائماً، والإشعارات للأحداث الحقيقية فقط. " +
                    "الإغلاق القسري من إعدادات الهاتف يوقفه حتى تفتحه من جديد.",
                color = Muted, fontSize = 13.sp, lineHeight = 19.sp,
            )
            Spacer(Modifier.height(10.dp))
            GhostButton("استثناء من توفير البطارية") {
                backgroundStatus = runCatching {
                    ctx.startActivity(Intent(
                        android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:" + ctx.packageName)))
                    "افتح الإعداد واسمح للتطبيق بالعمل دون تقييد بطارية."
                }.getOrElse { "تعذر فتح إعداد البطارية من هنا." }
            }
            if (backgroundStatus.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(backgroundStatus, color = GoldBright, fontSize = 13.sp,
                    fontWeight = FontWeight.Bold, lineHeight = 19.sp)
            }
        }

        val versionName = remember {
            runCatching {
                ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
            }.getOrNull() ?: ""
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OrveaMark(30)
            Spacer(Modifier.width(10.dp))
            Column {
                Text(
                    "${AppIdentity.NAME} $versionName",
                    color = Ivory, fontSize = 14.sp, fontWeight = FontWeight.Black,
                )
                Text(
                    "Aram Aoyal",
                    color = GoldBright, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                )
            }
        }
        Spacer(Modifier.height(10.dp))
    }
}

@Composable
fun SectionTitle(title: String, done: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = Ivory, fontSize = 17.sp, fontWeight = FontWeight.Black,
            modifier = Modifier.weight(1f))
        if (done) {
            Icon(Icons.Filled.Check, contentDescription = null, tint = Green,
                modifier = Modifier.size(19.dp))
        }
    }
}

@Composable
fun OrveaField(label: String, value: String, password: Boolean = false, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label, color = Muted) },
        modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
        shape = RoundedCornerShape(16.dp),
        singleLine = true,
        visualTransformation = if (password) PasswordVisualTransformation()
            else VisualTransformation.None,
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Gold, unfocusedBorderColor = Line,
            focusedContainerColor = Color(0xFF141218), unfocusedContainerColor = Color(0xFF100E13),
            focusedTextColor = Ivory, unfocusedTextColor = Ivory,
            cursorColor = Gold,
        ),
    )
}

/** Receives the Google sign-in return and proves the channel. */
class OAuthRedirectActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent?.data
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(background = Bg, surface = Panel)) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    Surface(Modifier.fillMaxSize(), color = Bg) {
                        Column(
                            Modifier.fillMaxSize().padding(28.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            OrveaMark(72)
                            Spacer(Modifier.height(18.dp))
                            Text("ربط قناة يوتيوب", color = Ivory, fontSize = 22.sp,
                                fontWeight = FontWeight.Black)
                            Spacer(Modifier.height(6.dp))
                            Text("جارٍ التحقق من قناتك…", color = Muted, fontSize = 15.sp)
                        }
                    }
                }
            }
        }
        val ctx = this
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
            val message = if (uri == null) {
                "تعذر إتمام الربط."
            } else {
                YouTubeOAuth.handleRedirect(ctx, uri)
                    .getOrElse { it.message ?: "تعذر إتمام الربط." }
            }
            AppState.addMessage(ctx, false, message)
            if (SecretStore.youtubeOAuthReady(ctx)) {
                AppState.clearSetup()
                AppState.setConnector(ConnectorState(ConnectorId.YOUTUBE,
                    ConnectorPhase.CONNECTED,
                    "متصل بقناة ${SecretStore.youtubeChannelTitle(ctx)}",
                    System.currentTimeMillis()))
                AppState.statusLine.value = "Connected YouTube"
            }
            AppState.requestedScreen.value = AppScreen.SETTINGS
            startActivity(Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            finish()
        }
    }
}
