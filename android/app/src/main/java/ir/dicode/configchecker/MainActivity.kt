package ir.dicode.configchecker

import android.content.Context
import android.app.Activity
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.text.style.TextAlign
import kotlinx.coroutines.delay
import android.content.SharedPreferences
import android.graphics.Typeface
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import android.widget.Toast
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import go.Seq
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import libv2ray.Libv2ray
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

private const val VERSION = "2.0.0"
private var dark by mutableStateOf(true)
private val Bg get() = if (dark) Color(0xFF090D12) else Color(0xFFF3F6FB)
private val Card get() = if (dark) Color(0xFF131B26) else Color.White
private val Accent = Color(0xFF3B82F6)
private val Text get() = if (dark) Color(0xFFEAF1FA) else Color(0xFF111827)
private val Muted get() = if (dark) Color(0xFF9CAABC) else Color(0xFF5B6675)
private val Good = Color(0xFF16A34A)
private val Bad = Color(0xFFEF4444)
private const val DEFAULT_CHANNELS = "dicodeir\npersianvpnhub\nPrivateVPNs\nvmess_ir\nV2ray_Alpha\nDailyV2RY"

private enum class Page(val title: String) { Dashboard("خانه"), Configs("سرورها"), Channels("منابع"), Settings("تنظیمات") }

private data class SettingsState(
    val perChannelLimit: Int = 20,
    val perSubLimit: Int = 20,
    val fetchWorkers: Int = 8,
    val attempts: Int = 2,
    val minSuccess: Int = 1,
    val checkUrl: String = "https://www.gstatic.com/generate_204",
    val tagPrefix: String = "t.me/dicodeir",
    val renameNames: Boolean = true,
    val checkConfigs: Boolean = true,
    val checkProxies: Boolean = true,
    val tcpPrefilter: Boolean = true,
)

internal data class Candidate(
    val raw: String,
    val source: String,
    val protocol: String,
    val host: String,
    val port: Int,
    val proxy: Boolean,
    val xrayJson: String? = null,
)

private data class CheckResult(
    val item: Candidate,
    val ok: Boolean,
    val ping: Int?,
    val tester: String,
    val error: String = "",
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        runCatching {
            Seq.setContext(applicationContext)
            Libv2ray.initCoreEnv(filesDir.absolutePath, "")
        }
        setContent { DicodeApp() }
    }
}

private fun loadSettings(p: SharedPreferences) = SettingsState().let { d -> SettingsState(
    p.getInt("limit", d.perChannelLimit), p.getInt("subLimit", d.perSubLimit), p.getInt("workers", d.fetchWorkers), p.getInt("attempts", d.attempts),
    p.getInt("minSuccess", d.minSuccess), p.getString("url", d.checkUrl)!!, p.getString("tag", d.tagPrefix)!!,
    p.getBoolean("rename", d.renameNames), p.getBoolean("configs", d.checkConfigs),
    p.getBoolean("proxies", d.checkProxies), p.getBoolean("tcp", d.tcpPrefilter)) }

private fun saveSettings(p: SharedPreferences, s: SettingsState) = p.edit()
    .putInt("limit", s.perChannelLimit).putInt("subLimit", s.perSubLimit).putInt("workers", s.fetchWorkers).putInt("attempts", s.attempts)
    .putInt("minSuccess", s.minSuccess).putString("url", s.checkUrl).putString("tag", s.tagPrefix)
    .putBoolean("rename", s.renameNames).putBoolean("configs", s.checkConfigs)
    .putBoolean("proxies", s.checkProxies).putBoolean("tcp", s.tcpPrefilter).apply()

@Composable
private fun DicodeApp() {
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("dicode", Context.MODE_PRIVATE).also { dark = it.getBoolean("dark", true) } }
    var page by rememberSaveable { mutableStateOf(Page.Dashboard) }
    var settings by remember { mutableStateOf(loadSettings(prefs)) }
    var sources by remember { mutableStateOf(prefs.getString("channels", DEFAULT_CHANNELS)!!.lines().filter { it.isNotBlank() }) }
    var collected by remember { mutableStateOf<List<Candidate>>(emptyList()) }
    var results by remember { mutableStateOf<List<CheckResult>>(emptyList()) }
    var files by remember { mutableStateOf<List<File>>(emptyList()) }
    var logs by remember { mutableStateOf(listOf<String>()) }
    var error by remember { mutableStateOf("") }
    var done by remember { mutableIntStateOf(0) }
    var total by remember { mutableIntStateOf(0) }
    var good by remember { mutableIntStateOf(0) }
    var testing by remember { mutableStateOf(false) }
    var vpn by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    val busy = job != null

    LaunchedEffect(Unit) {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        while (true) {
            vpn = cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            delay(1000)
        }
    }
    DisposableEffect(busy) { view.keepScreenOn = busy; onDispose { view.keepScreenOn = false } }
    fun kick() { context.startService(Intent(context, VpnKickService::class.java).setAction(VpnKickService.ACTION_DISCONNECT_ACTIVE_VPN)) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { if (it.resultCode == Activity.RESULT_OK) kick() }
    fun disconnect() { val ask = VpnService.prepare(context); if (ask != null) permission.launch(ask) else kick() }
    fun run(block: suspend () -> Unit) {
        done = 0; total = 0; good = 0; error = ""; logs = emptyList()
        job = scope.launch {
            try { block() }
            catch (e: CancellationException) { error = "عملیات متوقف شد"; throw e }
            catch (e: Exception) { error = "خطا: ${e.message}" }
            finally { job = null }
        }
    }
    fun step(d: Int, t: Int, msg: String) { done = d; total = t; if (msg.startsWith("OK")) good++; logs = (logs + msg).takeLast(40) }
    fun reset() { collected = emptyList(); results = emptyList(); files = emptyList(); logs = emptyList(); error = "" }

    val font = remember { FontFamily(Typeface.createFromAsset(context.assets, "Vazirmatn-Regular.ttf")) }
    val type = Typography().run { copy(
        headlineSmall = headlineSmall.copy(fontFamily = font), titleMedium = titleMedium.copy(fontFamily = font),
        bodyLarge = bodyLarge.copy(fontFamily = font), bodyMedium = bodyMedium.copy(fontFamily = font),
        bodySmall = bodySmall.copy(fontFamily = font), labelLarge = labelLarge.copy(fontFamily = font),
        labelMedium = labelMedium.copy(fontFamily = font), labelSmall = labelSmall.copy(fontFamily = font)) }
    val colors = if (dark) darkColorScheme(primary = Accent, background = Bg, surface = Card)
        else lightColorScheme(primary = Accent, background = Bg, surface = Card)

    MaterialTheme(colorScheme = colors, typography = type) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
            Scaffold(
                containerColor = Bg,
                contentWindowInsets = WindowInsets.safeDrawing,
                topBar = {
                    Row(Modifier.statusBarsPadding().fillMaxWidth().padding(horizontal = 24.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(page.title, color = Text, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        IconButton(onClick = { dark = !dark; prefs.edit().putBoolean("dark", dark).apply() }) {
                            Icon(painterResource(R.drawable.ic_theme), "تغییر تم", tint = Muted)
                        }
                    }
                },
                bottomBar = {
                    NavigationBar(containerColor = Bg, tonalElevation = 0.dp) {
                        Page.entries.forEach { item ->
                            val icon = when (item) {
                                Page.Dashboard -> R.drawable.ic_nav_dashboard
                                Page.Configs -> R.drawable.ic_nav_configs
                                Page.Channels -> R.drawable.ic_nav_channels
                                Page.Settings -> R.drawable.ic_nav_settings
                            }
                            NavigationBarItem(selected = page == item, onClick = { page = item },
                                icon = { Icon(painterResource(icon), null) }, label = { Text(item.title) })
                        }
                    }
                },
            ) { padding ->
                Box(Modifier.fillMaxSize().padding(padding)) {
                    when (page) {
                        Page.Dashboard -> Screen {
                            ConnectHero()
                            Panel {
                                if (busy) {
                                    Title(if (testing) "در حال تست سرورها" else "در حال دریافت")
                                    LinearProgressIndicator(progress = { if (total == 0) 0f else done.toFloat() / total }, modifier = Modifier.fillMaxWidth())
                                    Text(if (testing) "$done از $total • $good سالم" else "$done از $total منبع", color = Muted)
                                    TextButton(onClick = { job?.cancel() }, modifier = Modifier.fillMaxWidth()) { Text("توقف", color = Bad) }
                                } else if (results.isNotEmpty()) {
                                    Title("${results.count { it.ok }} مورد سالم پیدا شد")
                                    BigButton("دیدن نتیجه‌ها") { page = Page.Configs }
                                    TextButton(onClick = { reset() }, modifier = Modifier.fillMaxWidth()) { Text("به‌روزرسانی دوباره") }
                                } else if (collected.isNotEmpty()) {
                                    Title("${collected.size} مورد دریافت شد")
                                    if (vpn) {
                                        Text("برای تست دقیق، اول VPN را خاموش کنید.", color = Muted)
                                        BigButton("خاموش کردن VPN") { disconnect() }
                                    } else BigButton("شروع تست") {
                                        testing = true
                                        run {
                                            results = testAll(collected, settings) { d, t, m -> step(d, t, m) }
                                            files = writeOutputs(context.getExternalFilesDir(null)!!, results, settings)
                                            val healthy = results.filter { it.ok && it.item.xrayJson != null }.map { it.item.raw }
                                            if (healthy.isNotEmpty()) Tunnel.save(context, healthy)
                                        }
                                    }
                                    TextButton(onClick = { reset() }, modifier = Modifier.fillMaxWidth()) { Text("انصراف") }
                                } else {
                                    Title("به‌روزرسانی سرورها")
                                    Text("VPN را روشن کنید و سرورهای تازه بگیرید.", color = Muted)
                                    FilledTonalButton(enabled = sources.isNotEmpty(), modifier = Modifier.fillMaxWidth(), onClick = {
                                        testing = false
                                        run {
                                            collected = collectAll(sources, settings) { d, t, m -> step(d, t, m) }
                                            if (collected.isEmpty()) error = "چیزی پیدا نشد. VPN و منابع را بررسی کنید."
                                        }
                                    }) { Text("دریافت از ${sources.size} منبع") }
                                }
                                if (error.isNotEmpty()) Text(error, color = Bad)
                            }
                        }
                        Page.Configs -> ServersPage(results.filter { it.ok }, settings, files.firstOrNull())
                        Page.Channels -> ChannelsPage(sources) { sources = it; prefs.edit().putString("channels", it.joinToString("\n")).apply() }
                        Page.Settings -> SettingsPage(settings) {
                            settings = it; saveSettings(prefs, it)
                            if (results.isNotEmpty()) files = writeOutputs(context.getExternalFilesDir(null)!!, results, it)
                        }
                    }
                }
            }
        }
    }
}

private fun startVpn(context: Context, action: String?, link: String?) {
    context.startService(Intent(context, ConnectService::class.java).setAction(action).putExtra("link", link))
}

@Composable
private fun rememberConnector(): (String?) -> Unit {
    val context = LocalContext.current
    var wanted by remember { mutableStateOf<String?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { if (it.resultCode == Activity.RESULT_OK) startVpn(context, null, wanted) }
    return { link ->
        wanted = link
        val ask = VpnService.prepare(context)
        if (ask != null) permission.launch(ask) else startVpn(context, null, link)
    }
}

@Composable
private fun ConnectHero() {
    val context = LocalContext.current
    val connect = rememberConnector()
    val ready = Tunnel.status == "متصل"
    val color = if (ready) Good else if (Tunnel.on) Color(0xFFD97706) else Accent
    Column(Modifier.fillMaxWidth().padding(vertical = 20.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(180.dp).background(color.copy(alpha = .12f), CircleShape).padding(18.dp).background(color, CircleShape)
            .clickable { if (Tunnel.on) startVpn(context, ConnectService.STOP, null) else connect(null) }, contentAlignment = Alignment.Center) {
            Text(if (Tunnel.on) "قطع" else "اتصال", color = Color.White, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        }
        Text(Tunnel.status, color = Text, textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium)
        if (Tunnel.server.isNotEmpty()) Text(Tunnel.server + if (Tunnel.ping > 0) "  •  ${Tunnel.ping} ms" else "", color = Muted)
        if (Tunnel.on) TextButton(onClick = { startVpn(context, ConnectService.NEXT, null) }) { Text("سرور بعدی") }
    }
}

@Composable
private fun ServersPage(healthy: List<CheckResult>, settings: SettingsState, file: File?) {
    val context = LocalContext.current
    val connect = rememberConnector()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var saved by remember { mutableStateOf(Tunnel.saved(context)) }
    Column(Modifier.fillMaxSize()) {
        TabRow(selectedTabIndex = tab, containerColor = Bg) {
            listOf("ذخیره‌شده", "کانفیگ", "پروکسی").forEachIndexed { i, label ->
                Tab(selected = tab == i, onClick = { tab = i }, text = { Text(label) })
            }
        }
        if (tab == 0) LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                if (saved.isEmpty()) Text("بعد از تست، سرورهای سالم اینجا می‌آیند.", color = Muted, modifier = Modifier.padding(24.dp))
                else TextButton(onClick = { saved = emptyList(); Tunnel.save(context, saved) }) { Text("پاک کردن همه (${saved.size})", color = Bad) }
            }
            items(saved.size) { index ->
                val link = saved[index]
                val server = remember(link) { parseCandidate(link, "") }
                Row(Modifier.fillMaxWidth().background(Card, RoundedCornerShape(16.dp)).clickable { connect(link) }.padding(start = 16.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
                        Text(server?.protocol?.uppercase().orEmpty(), color = Text, fontWeight = FontWeight.Bold)
                        Text(server?.host.orEmpty(), color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = { saved = saved - link; Tunnel.save(context, saved) }) { Text("حذف", color = Muted) }
                }
            }
        } else Column(Modifier.fillMaxSize()) {
            if (tab == 1 && file != null) TextButton(onClick = { share(context, file) }, modifier = Modifier.padding(horizontal = 16.dp)) { Text("اشتراک فایل خروجی") }
            OutputPage(healthy.filter { it.item.proxy == (tab == 2) }, settings, context)
        }
    }
}

@Composable private fun Screen(content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
    verticalArrangement = Arrangement.spacedBy(14.dp), content = content)

@Composable private fun Panel(content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxWidth().background(Card, RoundedCornerShape(24.dp)).border(1.dp, Muted.copy(alpha = .15f), RoundedCornerShape(24.dp)).padding(18.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp), content = content)

@Composable private fun Title(value: String) = Text(value, color = Text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

@Composable private fun Chip(label: String, color: Color) = Text(label, color = color, style = MaterialTheme.typography.labelMedium,
    modifier = Modifier.background(color.copy(alpha = .14f), CircleShape).padding(horizontal = 12.dp, vertical = 5.dp))

@Composable private fun BigButton(label: String, enabled: Boolean = true, onClick: () -> Unit) =
    Button(onClick, Modifier.fillMaxWidth().height(52.dp), enabled = enabled, shape = RoundedCornerShape(16.dp)) { Text(label) }

@Composable private fun Ring(done: Int, total: Int, label: String) =
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        val part = if (total == 0) 0f else done.toFloat() / total
        Box(contentAlignment = Alignment.Center) {
            CircularProgressIndicator(progress = { part }, modifier = Modifier.size(160.dp), strokeWidth = 12.dp, trackColor = Muted.copy(alpha = .15f))
            Text("${(part * 100).toInt()}٪", color = Text, style = MaterialTheme.typography.headlineSmall)
        }
        Title(label)
        Text("$done از $total", color = Muted)
    }

@Composable private fun Metric(label: String, value: Int, color: Color, modifier: Modifier = Modifier) = Column(
    modifier.background(color.copy(alpha = .10f), RoundedCornerShape(16.dp)).padding(vertical = 14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
    Text(value.toString(), color = color, style = MaterialTheme.typography.headlineSmall)
    Text(label, color = Muted, style = MaterialTheme.typography.labelSmall)
}

@Composable
private fun ChannelsPage(sources: List<String>, onChange: (List<String>) -> Unit) {
    var input by rememberSaveable { mutableStateOf("") }
    val clipboard = LocalClipboardManager.current
    Screen {
        Panel {
            Title("افزودن کانال یا ساب‌لینک")
            OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), placeholder = { Text("@channel یا https://…") })
            BigButton("افزودن", input.isNotBlank()) {
                val added = input.split(Regex("[\\s،]+")).mapNotNull { normalizeSource(it.trimEnd(',')) }
                onChange((sources + added).distinctBy { if (isSub(it)) it else it.lowercase() })
                input = ""
            }
        }
        listOf("کانال‌های تلگرام" to sources.filterNot { isSub(it) }, "ساب‌لینک‌ها" to sources.filter { isSub(it) }).forEach { (title, list) ->
            if (list.isNotEmpty()) Panel {
                Title("$title (${list.size})")
                list.forEach { name ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (isSub(name)) name else "@$name", color = Text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        TextButton(onClick = { onChange(sources - name) }) { Text("حذف", color = Bad) }
                    }
                }
            }
        }
        if (sources.isNotEmpty()) TextButton(onClick = { clipboard.setText(AnnotatedString(sources.joinToString("\n"))) }, modifier = Modifier.fillMaxWidth()) { Text("کپی کل لیست (پشتیبان)") }
    }
}

@Composable
private fun SettingsPage(value: SettingsState, onChange: (SettingsState) -> Unit) = Screen {
    Panel {
        Title("دریافت")
        Stepper("از هر کانال", "جدیدترین کانفیگ‌ها", value.perChannelLimit, 5..100, 5) { onChange(value.copy(perChannelLimit = it)) }
        Stepper("از هر ساب‌لینک", "از ابتدای فهرست", value.perSubLimit, 5..500, 5) { onChange(value.copy(perSubLimit = it)) }
    }
    Panel {
        Title("تست")
        Stepper("تست هم‌زمان", "بیشتر یعنی سریع‌تر و سنگین‌تر", value.fetchWorkers, 1..16, 1) { onChange(value.copy(fetchWorkers = it)) }
        Stepper("تعداد تلاش", "برای هر کانفیگ", value.attempts, 1..5, 1) { onChange(value.copy(attempts = it, minSuccess = value.minSuccess.coerceAtMost(it))) }
        Stepper("حداقل موفقیت", "بیشتر یعنی سخت‌گیرتر", value.minSuccess, 1..value.attempts, 1) { onChange(value.copy(minSuccess = it)) }
        Toggle("پیش‌فیلتر سریع TCP", value.tcpPrefilter) { onChange(value.copy(tcpPrefilter = it)) }
        Toggle("تست کانفیگ‌ها", value.checkConfigs) { onChange(value.copy(checkConfigs = it)) }
        Toggle("تست پروکسی تلگرام", value.checkProxies) { onChange(value.copy(checkProxies = it)) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("Google" to "https://www.gstatic.com/generate_204", "Cloudflare" to "https://cp.cloudflare.com/generate_204").forEach { (name, url) ->
                FilterChip(selected = value.checkUrl == url, onClick = { onChange(value.copy(checkUrl = url)) }, label = { Text(name) })
            }
        }
        OutlinedTextField(value.checkUrl, { onChange(value.copy(checkUrl = it)) }, Modifier.fillMaxWidth(), label = { Text("آدرس تست") })
    }
    Panel {
        Title("خروجی")
        Toggle("تغییر نام کانفیگ‌ها", value.renameNames) { onChange(value.copy(renameNames = it)) }
        OutlinedTextField(value.tagPrefix, { onChange(value.copy(tagPrefix = it)) }, Modifier.fillMaxWidth(), label = { Text("نام دلخواه") })
    }
    TextButton(onClick = { onChange(SettingsState()) }, modifier = Modifier.fillMaxWidth()) { Text("بازگشت به تنظیمات پیش‌فرض") }
}

@Composable private fun Stepper(label: String, hint: String, value: Int, range: IntRange, by: Int, onChange: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, color = Text)
            Text(hint, color = Muted, style = MaterialTheme.typography.bodySmall)
        }
        FilledTonalButton(onClick = { onChange((value - by).coerceIn(range)) }, contentPadding = PaddingValues(0.dp), modifier = Modifier.size(38.dp)) { Text("−") }
        Text(value.toString(), color = Text, textAlign = TextAlign.Center, modifier = Modifier.width(44.dp))
        FilledTonalButton(onClick = { onChange((value + by).coerceIn(range)) }, contentPadding = PaddingValues(0.dp), modifier = Modifier.size(38.dp)) { Text("+") }
    }
}

@Composable
private fun OutputPage(rows: List<CheckResult>, settings: SettingsState, context: Context) {
    val clipboard = LocalClipboardManager.current
    val names = rows.indices.map { "${settings.tagPrefix}-${it + 1}" }
    val links = rows.mapIndexed { i, r -> if (settings.renameNames && !r.item.proxy) renameConfig(r.item.raw, names[i]) else r.item.raw }
    var mode by rememberSaveable { mutableIntStateOf(0) }
    var open by rememberSaveable { mutableStateOf("") }
    // rows arrive sorted by ping, so every group is sorted too; the best group comes first
    val groups = rows.indices.groupBy { if (mode == 1) rows[it].item.source else rows[it].item.protocol.uppercase() }
        .entries.sortedByDescending { it.value.size }

    @Composable fun ResultCard(index: Int) {
        val row = rows[index]
        Panel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Title(row.item.protocol.uppercase())
                    if (settings.renameNames && !row.item.proxy) Text(names[index], color = Text, style = MaterialTheme.typography.bodySmall)
                    Text("${row.item.host}:${row.item.port}", color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                }
                Chip("${row.ping} ms", if ((row.ping ?: 0) < 600) Good else Color(0xFFD97706))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (row.item.proxy) Button(onClick = {
                    val link = row.item.raw.replaceFirst(Regex("^https?://t\\.me/", RegexOption.IGNORE_CASE), "tg://")
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link))) }
                        .onFailure { Toast.makeText(context, "برنامه تلگرام پیدا نشد", Toast.LENGTH_SHORT).show() }
                }, modifier = Modifier.weight(1f)) { Text("اتصال در تلگرام") }
                FilledTonalButton(onClick = { clipboard.setText(AnnotatedString(links[index])) }, modifier = Modifier.weight(1f)) { Text("کپی") }
            }
        }
    }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            if (rows.isEmpty()) Text("هنوز مورد سالمی نیست. از داشبورد دریافت و تست کنید.", color = Muted, modifier = Modifier.padding(24.dp))
            else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("کمترین پینگ", "منبع‌ها", "نوع").forEachIndexed { i, label ->
                        FilterChip(selected = mode == i, onClick = { mode = i; open = "" }, label = { Text(label) })
                    }
                }
                BigButton("کپی همه (${rows.size})") { clipboard.setText(AnnotatedString(links.joinToString("\n"))) }
            }
        }
        if (mode == 0) items(rows.size) { ResultCard(it) }
        else groups.forEach { (key, list) ->
            item(key = "group $key") {
                Panel {
                    Row(Modifier.fillMaxWidth().clickable { open = if (open == key) "" else key }, verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Title(if (mode == 2) key else if (isSub(key)) "${sourceName(key)} / ${Uri.parse(key).lastPathSegment.orEmpty()}" else "@$key")
                            Text("${list.size} سالم • بهترین ${rows[list.first()].ping} ms", color = Muted, style = MaterialTheme.typography.bodySmall)
                        }
                        Text(if (open == key) "▲" else "▼", color = Muted)
                    }
                    if (open == key) FilledTonalButton(onClick = { clipboard.setText(AnnotatedString(list.joinToString("\n") { links[it] })) }, modifier = Modifier.fillMaxWidth()) { Text("کپی همه‌ی این پوشه") }
                }
            }
            if (open == key) items(list.size) { ResultCard(list[it]) }
        }
    }
}

@Composable private fun Toggle(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Text, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

private suspend fun collectAll(
    sources: List<String>,
    settings: SettingsState,
    update: (Int, Int, String) -> Unit,
): List<Candidate> = withContext(Dispatchers.IO) {
    val channels = sources.map { it to if (isSub(it)) settings.perSubLimit else settings.perChannelLimit }
    val found = ConcurrentHashMap<String, Candidate>()
    val gate = Semaphore(settings.fetchWorkers.coerceIn(1, 24))
    val completed = java.util.concurrent.atomic.AtomicInteger(0)
    coroutineScope { channels.map { (channel, limit) -> async {
        val msg = gate.withPermit { runCatching {
            val conn = URL(if (isSub(channel)) channel else "https://t.me/s/$channel").openConnection(if (Tunnel.status == "متصل") Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", ConnectService.SOCKS)) else Proxy.NO_PROXY) as HttpURLConnection
            conn.connectTimeout = 15000; conn.readTimeout = 15000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 DicodeConfigChecker/$VERSION")
            val html = conn.inputStream.bufferedReader().use { it.readText() }.let { if (isSub(channel)) decodeSub(it) else it.replace("&amp;", "&") }
            val regex = Regex("(?:vmess|vless|trojan|ss|ssr|snell|hysteria2|hy2|tuic)://[^\\s<>\\\"'`]+|(?:tg://(?:proxy|socks)|https://t\\.me/(?:proxy|socks))\\?[^\\s<>\\\"'`]+", RegexOption.IGNORE_CASE)
            var count = 0
            regex.findAll(html).map { it.value.trimEnd(')', ']', '}', ',', '.', ';') }.toList().let { all -> if (isSub(channel)) all.take(limit) else all.takeLast(limit).asReversed() }.forEach { raw ->
                parseCandidate(raw, channel)?.let {
                    if (found.putIfAbsent("$channel ${it.raw}", it) == null) count++
                }
            }
            "${sourceName(channel)} | +$count | کل ${found.size}"
        }.getOrElse { "${sourceName(channel)} | خطا: ${it.javaClass.simpleName}" } }
        update(completed.incrementAndGet(), channels.size, msg)
    } }.awaitAll() }
    found.values.sortedBy { sources.indexOf(it.source) }.distinctBy { identity(it) }
}

private suspend fun testAll(items: List<Candidate>, settings: SettingsState, update: (Int, Int, String) -> Unit): List<CheckResult> = withContext(Dispatchers.IO) {
    val filtered = items.filter { if (it.proxy) settings.checkProxies else settings.checkConfigs }
    val gate = Semaphore(settings.fetchWorkers.coerceIn(1, 16))
    val done = java.util.concurrent.atomic.AtomicInteger(0)
    coroutineScope {
        filtered.map { item -> async {
            val result = gate.withPermit { testCandidate(item, settings) }
            val current = done.incrementAndGet()
            update(current, filtered.size, "${if (result.ok) "OK" else "FAIL"} ${item.protocol} ${item.host}:${item.port} ${result.ping ?: "-"}ms • ${result.tester}")
            result
        } }.awaitAll()
    }.sortedWith(compareBy<CheckResult> { !it.ok }.thenBy { it.ping ?: Int.MAX_VALUE })
}

private fun testCandidate(item: Candidate, settings: SettingsState): CheckResult {
    if (settings.tcpPrefilter && !item.proxy && item.protocol !in listOf("hy2", "hysteria2", "tuic") &&
        runCatching { Socket().use { it.connect(InetSocketAddress(item.host, item.port), 3500) } }.isFailure)
        return CheckResult(item, false, null, "tcp", "tcp_failed")
    val samples = mutableListOf<Int>()
    var error = "unreachable"
    repeat(settings.attempts.coerceIn(1, 5)) {
        if (!item.proxy && item.xrayJson != null) {
            runCatching { Libv2ray.measureOutboundDelay(item.xrayJson, settings.checkUrl).toInt() }
                .onSuccess { if (it >= 0) samples += it else error = "negative_delay" }
                .onFailure { error = it.javaClass.simpleName }
        } else {
            val started = System.nanoTime()
            runCatching { Socket().use { socket -> socket.tcpNoDelay = true; socket.connect(InetSocketAddress(item.host, item.port), 3500) } }
                .onSuccess { samples += ((System.nanoTime() - started) / 1_000_000).toInt().coerceAtLeast(1) }
                .onFailure { error = it.javaClass.simpleName }
        }
    }
    samples.sort()
    val ok = samples.size >= settings.minSuccess.coerceIn(1, settings.attempts.coerceAtLeast(1))
    return CheckResult(item, ok, if (ok) samples[samples.size / 2] else null, if (item.proxy) "telegram-tcp" else "core-http", if (ok) "" else error)
}

internal fun parseCandidate(raw: String, source: String): Candidate? = runCatching {
    val lower = raw.lowercase()
    if (lower.startsWith("tg://") || lower.startsWith("https://t.me/proxy") || lower.startsWith("https://t.me/socks")) {
        val uri = Uri.parse(raw)
        val host = uri.getQueryParameter("server") ?: return@runCatching null
        val port = uri.getQueryParameter("port")?.toIntOrNull() ?: return@runCatching null
        val protocol = if (lower.contains("socks")) "telegram-socks" else "telegram-mtproto"
        return@runCatching Candidate(raw, source, protocol, host, port, true)
    }
    when {
        lower.startsWith("vmess://") -> parseVmess(raw, source)
        lower.startsWith("vless://") -> parseUrlConfig(raw, source, "vless")
        lower.startsWith("trojan://") -> parseUrlConfig(raw, source, "trojan")
        lower.startsWith("ss://") -> parseSs(raw, source)
        else -> {
            val uri = Uri.parse(raw)
            val host = uri.host ?: return@runCatching null
            val port = if (uri.port > 0) uri.port else 443
            Candidate(raw, source, uri.scheme ?: "unknown", host, port, false)
        }
    }
}.getOrNull()

private fun parseVmess(raw: String, source: String): Candidate? {
    val body = raw.substringAfter("vmess://").replace('-', '+').replace('_', '/')
    val padded = body + "=".repeat((4 - body.length % 4) % 4)
    val obj = JSONObject(String(Base64.decode(padded, Base64.DEFAULT)))
    val host = obj.optString("add").ifBlank { obj.optString("host") }
    val port = obj.optString("port").toIntOrNull() ?: 443
    val user = JSONObject().put("id", obj.optString("id")).put("alterId", obj.optInt("aid", 0)).put("security", obj.optString("scy", "auto"))
    val outbound = JSONObject().put("tag", "proxy").put("protocol", "vmess").put("settings", JSONObject().put("vnext", JSONArray().put(JSONObject().put("address", host).put("port", port).put("users", JSONArray().put(user))))).put("streamSettings", streamFromVmess(obj))
    return Candidate(raw, source, "vmess", host, port, false, rootConfig(outbound).toString())
}

private fun parseUrlConfig(raw: String, source: String, protocol: String): Candidate? {
    val uri = Uri.parse(raw)
    val host = uri.host ?: return null
    val port = if (uri.port > 0) uri.port else 443
    val userInfo = uri.userInfo ?: return null
    val decodedUser = URLDecoder.decode(userInfo.substringBefore(':'), "UTF-8")
    val q = { key: String -> uri.getQueryParameter(key).orEmpty() }
    val outbound = if (protocol == "vless") {
        val user = JSONObject().put("id", decodedUser).put("encryption", q("encryption").ifBlank { "none" })
        q("flow").takeIf { it.isNotBlank() }?.let { user.put("flow", it) }
        JSONObject().put("tag", "proxy").put("protocol", "vless").put("settings", JSONObject().put("vnext", JSONArray().put(JSONObject().put("address", host).put("port", port).put("users", JSONArray().put(user)))))
    } else {
        JSONObject().put("tag", "proxy").put("protocol", "trojan").put("settings", JSONObject().put("servers", JSONArray().put(JSONObject().put("address", host).put("port", port).put("password", decodedUser))))
    }
    outbound.put("streamSettings", streamFromUri(uri))
    return Candidate(raw, source, protocol, host, port, false, rootConfig(outbound).toString())
}

private fun parseSs(raw: String, source: String): Candidate? {
    val noFragment = raw.substringBefore('#')
    val body = noFragment.substringAfter("ss://").substringBefore('?')
    val decoded = if (body.contains('@')) body else {
        val normalized = body.replace('-', '+').replace('_', '/')
        String(Base64.decode(normalized + "=".repeat((4 - normalized.length % 4) % 4), Base64.DEFAULT))
    }
    val full = URLDecoder.decode(decoded, "UTF-8")
    val userInfo = full.substringBeforeLast('@')
    val hostPort = full.substringAfterLast('@')
    val method = userInfo.substringBefore(':')
    val password = userInfo.substringAfter(':')
    val host = hostPort.substringBeforeLast(':')
    val port = hostPort.substringAfterLast(':').toIntOrNull() ?: return null
    val outbound = JSONObject().put("tag", "proxy").put("protocol", "shadowsocks").put("settings", JSONObject().put("servers", JSONArray().put(JSONObject().put("address", host).put("port", port).put("method", method).put("password", password))))
    return Candidate(raw, source, "ss", host, port, false, rootConfig(outbound).toString())
}

private fun rootConfig(outbound: JSONObject) = JSONObject()
    .put("log", JSONObject().put("loglevel", "warning"))
    .put("outbounds", JSONArray().put(outbound).put(JSONObject().put("tag", "direct").put("protocol", "freedom")))

private fun streamFromVmess(obj: JSONObject): JSONObject {
    val fake = Uri.Builder().scheme("vmess").authority("x").appendQueryParameter("type", obj.optString("net", "tcp")).appendQueryParameter("security", obj.optString("tls", "none")).appendQueryParameter("host", obj.optString("host")).appendQueryParameter("path", obj.optString("path")).appendQueryParameter("sni", obj.optString("sni")).appendQueryParameter("alpn", obj.optString("alpn")).build()
    return streamFromUri(fake)
}

private fun streamFromUri(uri: Uri): JSONObject {
    val network = uri.getQueryParameter("type") ?: uri.getQueryParameter("net") ?: "tcp"
    val security = uri.getQueryParameter("security") ?: "none"
    val host = uri.getQueryParameter("host").orEmpty()
    val path = uri.getQueryParameter("path") ?: uri.getQueryParameter("serviceName") ?: ""
    val stream = JSONObject().put("network", if (network == "splithttp") "xhttp" else network)
    if (security != "none" && security.isNotBlank()) {
        stream.put("security", security)
        val sni = uri.getQueryParameter("sni") ?: uri.getQueryParameter("serverName") ?: ""
        val fp = uri.getQueryParameter("fp").orEmpty()
        if (security == "tls") stream.put("tlsSettings", JSONObject().apply { if (sni.isNotBlank()) put("serverName", sni); if (fp.isNotBlank()) put("fingerprint", fp); put("allowInsecure", uri.getQueryParameter("insecure") == "1") })
        if (security == "reality") stream.put("realitySettings", JSONObject().apply { if (sni.isNotBlank()) put("serverName", sni); if (fp.isNotBlank()) put("fingerprint", fp); uri.getQueryParameter("pbk")?.let { put("publicKey", it) }; uri.getQueryParameter("sid")?.let { put("shortId", it) }; uri.getQueryParameter("spx")?.let { put("spiderX", it) } })
    }
    when (network.lowercase()) {
        "ws" -> stream.put("wsSettings", JSONObject().apply { if (path.isNotBlank()) put("path", path); if (host.isNotBlank()) put("headers", JSONObject().put("Host", host)) })
        "grpc" -> stream.put("grpcSettings", JSONObject().apply { if (path.isNotBlank()) put("serviceName", path) })
        "xhttp", "splithttp" -> stream.put("xhttpSettings", JSONObject().apply { if (path.isNotBlank()) put("path", path); if (host.isNotBlank()) put("host", host); uri.getQueryParameter("mode")?.let { put("mode", it) } })
        "httpupgrade" -> stream.put("httpupgradeSettings", JSONObject().apply { if (path.isNotBlank()) put("path", path); if (host.isNotBlank()) put("host", host) })
    }
    return stream
}

// same server and credentials = duplicate, whatever the display name says
private fun identity(c: Candidate): String = runCatching {
    if (c.protocol == "vmess") {
        val body = c.raw.substring(8).substringBefore('#').replace('-', '+').replace('_', '/').trimEnd('=')
        val j = JSONObject(String(Base64.decode(body + "=".repeat((4 - body.length % 4) % 4), Base64.DEFAULT)))
        "vmess|" + listOf("add", "port", "id", "net", "type", "host", "path", "tls", "sni").joinToString("|") { j.optString(it) }
    } else {
        val uri = Uri.parse(c.raw.substringBefore('#'))
        val query = uri.encodedQuery.orEmpty().split('&').sorted().joinToString("&")
        val start = if (c.proxy) c.protocol else "${c.protocol}|${uri.encodedAuthority}|${uri.encodedPath}"
        "$start|$query"
    }
}.getOrDefault(c.raw)

private fun isSub(source: String) = source.startsWith("http://") || source.startsWith("https://")

private fun sourceName(source: String) = if (isSub(source)) "ساب ${Uri.parse(source).host}" else "@$source"

private fun normalizeSource(value: String): String? =
    if (isSub(value) && Uri.parse(value).host !in listOf("t.me", "telegram.me")) value else normalizeChannel(value)

private fun decodeSub(body: String): String = if ("://" in body) body else runCatching {
    val clean = body.filterNot { it.isWhitespace() }.replace('-', '+').replace('_', '/').trimEnd('=')
    String(Base64.decode(clean + "=".repeat((4 - clean.length % 4) % 4), Base64.DEFAULT))
}.getOrDefault(body)

private fun normalizeChannel(value: String): String? {
    val clean = value.trim().removePrefix("@").removePrefix("https://").removePrefix("http://").removePrefix("t.me/").removePrefix("s/").substringBefore('/')
    return clean.takeIf { it.matches(Regex("[A-Za-z0-9_]{4,}")) }
}

private fun writeOutputs(root: File, results: List<CheckResult>, settings: SettingsState): List<File> {
    val dir = File(root, "DicodeConfigChecker").apply { mkdirs() }
    val alive = results.filter { it.ok }
    val configs = alive.filter { !it.item.proxy }.mapIndexed { index, r -> if (settings.renameNames) renameConfig(r.item.raw, "${settings.tagPrefix}-${index + 1}") else r.item.raw }
    val proxies = alive.filter { it.item.proxy }.map { it.item.raw }
    val reportRows = JSONArray().also { array -> results.forEach { r -> array.put(JSONObject().put("raw", r.item.raw).put("source", r.item.source).put("protocol", r.item.protocol).put("host", r.item.host).put("port", r.item.port).put("alive", r.ok).put("ping_ms", r.ping ?: JSONObject.NULL).put("tester", r.tester).put("error", r.error)) } }
    val report = JSONObject().put("version", VERSION).put("platform", "android").put("generated_at", Instant.now().toString()).put("xray_version", runCatching { Libv2ray.checkVersionX() }.getOrDefault("unknown")).put("results", reportRows)
    fun file(name: String, value: String) = File(dir, name).apply { writeText(value) }
    return listOf(file("sub.txt", configs.joinToString("\n")), file("proxy.txt", proxies.joinToString("\n")), file("sub_base64.txt", Base64.encodeToString(configs.joinToString("\n").toByteArray(), Base64.NO_WRAP)), file("proxy_base64.txt", Base64.encodeToString(proxies.joinToString("\n").toByteArray(), Base64.NO_WRAP)), file("report.json", report.toString(2)))
}

private fun renameConfig(raw: String, name: String): String {
    if (raw.startsWith("vmess://", true)) runCatching {
        val body = raw.substring(8).substringBefore('#').replace('-', '+').replace('_', '/').trimEnd('=')
        val json = JSONObject(String(Base64.decode(body + "=".repeat((4 - body.length % 4) % 4), Base64.DEFAULT))).put("ps", name)
        return "vmess://" + Base64.encodeToString(json.toString().toByteArray(), Base64.NO_WRAP)
    }
    return raw.substringBefore('#') + "#" + Uri.encode(name)
}

private fun share(context: Context, file: File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }, "اشتراک‌گذاری خروجی"))
}
