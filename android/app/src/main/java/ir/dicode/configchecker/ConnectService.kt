package ir.dicode.configchecker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import go.Seq
import kotlinx.coroutines.*
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import org.json.JSONArray
import org.json.JSONObject

object Tunnel {
    var status by mutableStateOf("قطع")
    var server by mutableStateOf("")
    var ping by mutableIntStateOf(0)
    var on by mutableStateOf(false)
    fun saved(context: Context): List<String> = context.getSharedPreferences("dicode", Context.MODE_PRIVATE)
        .getString("saved", "")!!.lines().filter { it.isNotBlank() }
    fun save(context: Context, links: List<String>) =
        context.getSharedPreferences("dicode", Context.MODE_PRIVATE).edit().putString("saved", links.joinToString("\n")).apply()
}

class ConnectService : VpnService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var tun: ParcelFileDescriptor? = null
    private var core: CoreController? = null
    @Volatile private var skip = false

    override fun onCreate() {
        super.onCreate()
        Seq.setContext(applicationContext)
        Libv2ray.initCoreEnv(filesDir.absolutePath, "")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            STOP -> disconnect("قطع")
            NEXT -> skip = true
            else -> {
                notice("در حال اتصال…")
                val chosen = intent?.getStringExtra("link")
                val previous = job
                Tunnel.on = true
                job = scope.launch {
                    previous?.cancelAndJoin()
                    runCatching { keepConnected(chosen) }.onFailure {
                        if (it !is CancellationException) disconnect("خطا: ${it.message}")
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    // Two real requests per server; all must pass, ranked by the average (stable and fast)
    private fun score(json: String): Int? = runCatching {
        val a = Libv2ray.measureOutboundDelay(json, URL_TEST).toInt()
        val b = Libv2ray.measureOutboundDelay(json, URL_TEST).toInt()
        if (a < 0 || b < 0) null else (a + b) / 2
    }.getOrNull()

    private suspend fun keepConnected(chosen: String?) {
        core?.stopLoop()
        if (tun == null) tun = Builder().setSession("Dicode").setMtu(1500)
            .addAddress("10.10.0.2", 30).addRoute("0.0.0.0", 0)
            .addAddress("fd00::2", 126).addRoute("::", 0)
            .addDnsServer("1.1.1.1").addDisallowedApplication(packageName).establish()
            ?: error("اجازه‌ی VPN داده نشده")
        val controller = core ?: Libv2ray.newCoreController(object : CoreCallbackHandler {
            override fun startup(): Long = 0
            override fun shutdown(): Long = 0
            override fun onEmitStatus(p0: Long, p1: String?): Long = 0
        }).also { core = it }
        var first = chosen
        while (currentCoroutineContext().isActive) {
            Tunnel.status = "در حال انتخاب بهترین سرور…"
            val all = Tunnel.saved(this).mapNotNull { parseCandidate(it, "") }.filter { it.xrayJson != null }
            if (all.isEmpty()) error("سرور ذخیره‌شده‌ای نیست")
            val ranked = all.filter { it.raw == first } + all.filter { it.raw != first }.take(12)
                .mapNotNull { c -> currentCoroutineContext().ensureActive(); score(c.xrayJson!!)?.let { c to it } }
                .sortedBy { it.second }.map { it.first }
            first = null
            for (server in ranked) {
                currentCoroutineContext().ensureActive()
                skip = false
                val config = JSONObject(server.xrayJson!!).put("inbounds", JSONArray()
                    .put(JSONObject("""{"tag":"tun","protocol":"tun","settings":{"name":"xray0","MTU":1500},"sniffing":{"enabled":true,"destOverride":["http","tls","quic"]}}"""))
                    .put(JSONObject("""{"tag":"socks","listen":"127.0.0.1","port":$SOCKS,"protocol":"socks","settings":{"udp":false},"sniffing":{"enabled":true,"destOverride":["http","tls"]}}""")))
                controller.startLoop(config.toString(), tun!!.fd)
                Tunnel.server = "${server.protocol.uppercase()} • ${server.host}"
                var bad = 0
                var wait = 2
                while (bad < 2 && !skip) {
                    // sleeps in 1s steps; one light check per minute keeps battery use low
                    var slept = 0
                    while (slept < wait && !skip) { delay(1000); slept++ }
                    if (skip) break
                    val ms = runCatching { controller.measureDelay(URL_TEST).toInt() }.getOrDefault(-1)
                    if (ms in 0..3000) {
                        bad = 0; wait = 60; Tunnel.ping = ms; Tunnel.status = "متصل"
                        notice("متصل • $ms ms")
                    } else { bad++; wait = 5; Tunnel.status = "اتصال ضعیف، در حال بررسی…" }
                }
                controller.stopLoop()
            }
            delay(30000)
        }
    }

    private fun notice(text: String) {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("vpn", "VPN", NotificationManager.IMPORTANCE_LOW))
        startForeground(7, Notification.Builder(this, "vpn").setSmallIcon(R.drawable.ic_nav_proxies)
            .setContentTitle("Dicode VPN").setContentText(text).build())
    }

    private fun disconnect(reason: String) {
        job?.cancel()
        runCatching { core?.stopLoop() }
        runCatching { tun?.close() }
        tun = null
        Tunnel.on = false; Tunnel.status = reason; Tunnel.server = ""; Tunnel.ping = 0
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onRevoke() = disconnect("قطع")
    override fun onDestroy() { disconnect(Tunnel.status); scope.cancel(); super.onDestroy() }

    companion object {
        const val STOP = "stop"
        const val NEXT = "next"
        const val SOCKS = 10808
        const val URL_TEST = "https://www.gstatic.com/generate_204"
    }
}
