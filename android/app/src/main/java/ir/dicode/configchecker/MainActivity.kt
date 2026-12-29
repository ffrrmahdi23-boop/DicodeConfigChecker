package ir.dicode.configchecker

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Typeface
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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

private enum class Page(val title: String) {
    Dashboard("داشبورد"), Settings("تنظیمات"), Channels("کانال‌ها"), Configs("کانفیگ‌ها"), Proxies("پروکسی‌ها")
}

private data class SettingsState(
    val perChannelLimit: Int = 20,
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

private data class Candidate(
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
    p.getInt("limit", d.perChannelLimit), p.getInt("workers", d.fetchWorkers), p.getInt("attempts", d.attempts),
    p.getInt("minSuccess", d.minSuccess), p.getString("url", d.checkUrl)!!, p.getString("tag", d.tagPrefix)!!,
    p.getBoolean("rename", d.renameNames), p.getBoolean("configs", d.checkConfigs),
    p.getBoolean("proxies", d.checkProxies), p.getBoolean("tcp", d.tcpPrefilter)) }

private fun saveSettings(p: SharedPreferences, s: SettingsState) = p.edit()
    .putInt("limit", s.perChannelLimit).putInt("workers", s.fetchWorkers).putInt("attempts", s.attempts)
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
    var channels by remember { mutableStateOf(prefs.getString("channels", DEFAULT_CHANNELS)!!.lines().filter { it.isNotBlank() }) }
    var collected by remember { mutableStateOf<List<Candidate>>(emptyList()) }
    var results by remember { mutableStateOf<List<CheckResult>>(emptyList()) }
    var files by remember { mutableStateOf<List<File>>(emptyList()) }
    var log by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("آماده") }
    var progress by remember { mutableFloatStateOf(0f) }
    var job by remember { mutableStateOf<Job?>(null) }
    val busy = job != null

    fun run(block: suspend () -> Unit) {
        progress = 0f
        job = scope.launch {
            try { block() }
            catch (e: CancellationException) { status = "متوقف شد"; throw e }
            catch (e: Exception) { status = "خطا: ${e.message}" }
            finally { job = null }
        }
    }
    fun step(done: Int, total: Int, title: String, msg: String) {
        progress = if (total == 0) 0f else done.toFloat() / total
        status = "$title: $done از $total"
        log = (log.lines().takeLast(60) + msg).joinToString("\n")
    }
    DisposableEffect(busy) { view.keepScreenOn = busy; onDispose { view.keepScreenOn = false } }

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
                    Row(Modifier.statusBarsPadding().padding(16.dp).fillMaxWidth()
                        .background(Brush.linearGradient(listOf(Color(0xFF2563EB), Color(0xFF7C3AED))), RoundedCornerShape(22.dp))
                        .padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Dicode Config Checker", color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(if (busy) "در حال اجرا…" else "${channels.size} کانال ذخیره شده", color = Color.White, style = MaterialTheme.typography.labelMedium)
                        }
                        IconButton(onClick = { dark = !dark; prefs.edit().putBoolean("dark", dark).apply() }) {
                            Icon(painterResource(R.drawable.ic_theme), "تغییر تم", tint = Color.White)
                        }
                    }
                },
                bottomBar = {
                    NavigationBar(containerColor = Card) {
                        Page.entries.forEach { item ->
                            val icon = when (item) {
                                Page.Dashboard -> R.drawable.ic_nav_dashboard; Page.Settings -> R.drawable.ic_nav_settings
                                Page.Channels -> R.drawable.ic_nav_channels; Page.Configs -> R.drawable.ic_nav_configs
                                Page.Proxies -> R.drawable.ic_nav_proxies
                            }
                            NavigationBarItem(selected = page == item, onClick = { page = item },
                                icon = { Icon(painterResource(icon), null) }, label = { Text(item.title, maxLines = 1) })
                        }
                    }
                },
            ) { padding ->
                Box(Modifier.fillMaxSize().padding(padding)) {
                    when (page) {
                        Page.Dashboard -> Screen {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Metric("دریافت", collected.size, Accent, Modifier.weight(1f))
                                Metric("سالم", results.count { it.ok }, Good, Modifier.weight(1f))
                                Metric("ناموفق", results.count { !it.ok }, Bad, Modifier.weight(1f))
                            }
                            Panel {
                                Text(status, color = Text, fontWeight = FontWeight.Bold)
                                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().height(8.dp))
                                if (busy) OutlinedButton(onClick = { job?.cancel() }, modifier = Modifier.fillMaxWidth()) { Text("توقف") }
                                else {
                                    Button(enabled = channels.isNotEmpty(), modifier = Modifier.fillMaxWidth(), onClick = {
                                        collected = emptyList(); results = emptyList(); files = emptyList(); log = ""
                                        run {
                                            collected = collectAll(channels, settings) { d, t, m -> step(d, t, "دریافت", m) }
                                            status = "${collected.size} مورد دریافت شد. VPN را قطع کنید و تست را بزنید"
                                        }
                                    }) { Text("۱. دریافت کانفیگ‌ها") }
                                    Button(enabled = collected.isNotEmpty(), modifier = Modifier.fillMaxWidth(), onClick = {
                                        results = emptyList(); files = emptyList()
                                        run {
                                            results = testAll(collected, settings) { d, t, m -> step(d, t, "تست", m) }
                                            files = writeOutputs(context.getExternalFilesDir(null)!!, results, settings)
                                            status = "تست تمام شد؛ خروجی‌ها آماده‌اند"
                                        }
                                    }) { Text("۲. تست و ساخت خروجی") }
                                }
                            }
                            if (log.isNotEmpty()) Panel { Text(log, color = Muted, style = MaterialTheme.typography.bodySmall) }
                        }
                        Page.Channels -> ChannelsPage(channels) { channels = it; prefs.edit().putString("channels", it.joinToString("\n")).apply() }
                        Page.Settings -> SettingsPage(settings) { settings = it; saveSettings(prefs, it) }
                        Page.Configs -> OutputPage(results.filter { !it.item.proxy }, files.firstOrNull { it.name == "sub.txt" }, context)
                        Page.Proxies -> OutputPage(results.filter { it.item.proxy }, files.firstOrNull { it.name == "proxy.txt" }, context)
                    }
                }
            }
        }
    }
}

@Composable private fun Screen(content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
    verticalArrangement = Arrangement.spacedBy(12.dp), content = content)

@Composable
private fun ChannelsPage(channels: List<String>, onChange: (List<String>) -> Unit) {
    var input by rememberSaveable { mutableStateOf("") }
    Screen {
        Panel {
            OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth(), label = { Text("آیدی یا لینک کانال (چندتایی هم می‌شود)") })
            Button(enabled = input.isNotBlank(), modifier = Modifier.fillMaxWidth(), onClick = {
                val added = input.split(Regex("[\\s,،]+")).mapNotNull(::normalizeChannel)
                onChange((channels + added).distinctBy { it.lowercase() })
                input = ""
            }) { Text("افزودن") }
        }
        channels.forEach { name ->
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("@$name", color = Text, modifier = Modifier.weight(1f))
                    TextButton(onClick = { onChange(channels - name) }) { Text("حذف", color = Bad) }
                }
            }
        }
        if (channels.isEmpty()) Text("هنوز کانالی اضافه نشده است.", color = Muted)
    }
}

@Composable
private fun SettingsPage(value: SettingsState, onChange: (SettingsState) -> Unit) = Screen {
    Panel {
        Stepper("تعداد از هر کانال", value.perChannelLimit, 5..100, 5) { onChange(value.copy(perChannelLimit = it)) }
        Stepper("پردازش موازی", value.fetchWorkers, 1..16, 1) { onChange(value.copy(fetchWorkers = it)) }
        Stepper("تعداد تلاش", value.attempts, 1..5, 1) { onChange(value.copy(attempts = it, minSuccess = value.minSuccess.coerceAtMost(it))) }
        Stepper("حداقل موفقیت", value.minSuccess, 1..value.attempts, 1) { onChange(value.copy(minSuccess = it)) }
    }
    Panel {
        OutlinedTextField(value.checkUrl, { onChange(value.copy(checkUrl = it)) }, Modifier.fillMaxWidth(), label = { Text("آدرس تست") })
        OutlinedTextField(value.tagPrefix, { onChange(value.copy(tagPrefix = it)) }, Modifier.fillMaxWidth(), label = { Text("متن نام کانفیگ") })
        Toggle("بازنویسی نام کانفیگ", value.renameNames) { onChange(value.copy(renameNames = it)) }
        Toggle("بررسی کانفیگ‌ها", value.checkConfigs) { onChange(value.copy(checkConfigs = it)) }
        Toggle("بررسی پروکسی تلگرام", value.checkProxies) { onChange(value.copy(checkProxies = it)) }
    }
    OutlinedButton(onClick = { onChange(SettingsState()) }, modifier = Modifier.fillMaxWidth()) { Text("بازگشت تنظیمات به پیش‌فرض") }
}

@Composable private fun Stepper(label: String, value: Int, range: IntRange, by: Int, onChange: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Text, modifier = Modifier.weight(1f))
        TextButton(onClick = { onChange((value - by).coerceIn(range)) }) { Text("−") }
        Text(value.toString(), color = Text)
        TextButton(onClick = { onChange((value + by).coerceIn(range)) }) { Text("+") }
    }
}

@Composable
private fun OutputPage(rows: List<CheckResult>, file: File?, context: Context) {
    val clipboard = LocalClipboardManager.current
    val healthy = rows.filter { it.ok }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Text("${healthy.size} سالم از ${rows.size} مورد", color = Muted)
            if (healthy.isNotEmpty()) Button(modifier = Modifier.fillMaxWidth(), onClick = {
                clipboard.setText(AnnotatedString(healthy.joinToString("\n") { it.item.raw }))
            }) { Text("کپی همه سالم‌ها") }
            if (file != null) OutlinedButton(onClick = { share(context, file) }, modifier = Modifier.fillMaxWidth()) { Text("اشتراک‌گذاری ${file.name}") }
        }
        items(rows) { row ->
            Panel {
                Text("${row.item.protocol.uppercase()} • ${row.ping?.let { "$it ms" } ?: "ناموفق"}", color = if (row.ok) Good else Bad, fontWeight = FontWeight.Bold)
                Text("${row.item.host}:${row.item.port} • @${row.item.source}", color = Muted, style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { clipboard.setText(AnnotatedString(row.item.raw)) }) { Text("کپی") }
            }
        }
    }
}

@Composable private fun Panel(content: @Composable ColumnScope.() -> Unit) = Column(
    Modifier.fillMaxWidth().background(Card, RoundedCornerShape(18.dp)).padding(16.dp),
    verticalArrangement = Arrangement.spacedBy(10.dp), content = content,
)

@Composable private fun Metric(label: String, value: Int, color: Color, modifier: Modifier = Modifier) = Column(
    modifier.background(Card, RoundedCornerShape(14.dp)).padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally,
) {
    Text(value.toString(), color = color, fontWeight = FontWeight.Black)
    Text(label, color = Muted, style = MaterialTheme.typography.labelSmall)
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
    val channels = sources.map { it to settings.perChannelLimit }
    val found = ConcurrentHashMap<String, Candidate>()
    val gate = Semaphore(settings.fetchWorkers.coerceIn(1, 24))
    val completed = java.util.concurrent.atomic.AtomicInteger(0)
    coroutineScope { channels.map { (channel, limit) -> async {
        val msg = gate.withPermit { runCatching {
            val conn = URL("https://t.me/s/$channel").openConnection() as HttpURLConnection
            conn.connectTimeout = 15000; conn.readTimeout = 15000
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 DicodeConfigChecker/$VERSION")
            val html = conn.inputStream.bufferedReader().use { it.readText() }.replace("&amp;", "&")
            val regex = Regex("(?:vmess|vless|trojan|ss|ssr|snell|hysteria2|hy2|tuic)://[^\\s<>\\\"'`]+|(?:tg://(?:proxy|socks)|https://t\\.me/(?:proxy|socks))\\?[^\\s<>\\\"'`]+", RegexOption.IGNORE_CASE)
            var count = 0
            regex.findAll(html).map { it.value.trimEnd(')', ']', '}', ',', '.', ';') }.toList().takeLast(limit).asReversed().forEach { raw ->
                parseCandidate(raw, channel)?.let {
                    val key = if (it.protocol == "vmess") it.raw else it.raw.substringBefore('#')
                    if (found.putIfAbsent(key.lowercase(), it) == null) count++
                }
            }
            "@$channel | +$count | کل ${found.size}"
        }.getOrElse { "@$channel | خطا: ${it.javaClass.simpleName}" } }
        update(completed.incrementAndGet(), channels.size, msg)
    } }.awaitAll() }
    found.values.toList()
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

private fun parseCandidate(raw: String, source: String): Candidate? = runCatching {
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

private fun renameConfig(raw: String, name: String): String = raw.substringBefore('#') + "#" + Uri.encode(name)

private fun share(context: Context, file: File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }, "اشتراک‌گذاری خروجی"))
}
