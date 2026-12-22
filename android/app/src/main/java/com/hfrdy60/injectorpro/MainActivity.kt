package com.hfrdy60.injectorpro

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val palette = darkColorScheme(
            primary = Color(0xFF55E6C2), onPrimary = Color(0xFF05231E),
            secondary = Color(0xFF8DAEFF), onSecondary = Color(0xFF101D3A),
            tertiary = Color(0xFFFFC078), background = Color(0xFF070E16),
            onBackground = Color(0xFFEAF2F8), surface = Color(0xFF101B27),
            onSurface = Color(0xFFEAF2F8), surfaceVariant = Color(0xFF1A2A39),
            onSurfaceVariant = Color(0xFFB8C8D6), outline = Color(0xFF30485A),
            error = Color(0xFFFF718A)
        )
        setContent {
            MaterialTheme(colorScheme = palette) {
                Surface(modifier = Modifier.fillMaxSize(), color = palette.background) { InjectorRoot() }
            }
        }
    }
}

private data class UiStage(
    val rpm: Int,
    val pulseUs: Int,
    val seconds: Int,
    val pumpPct: Int = 50,
    val mask: Int = 15,
    val type: Int = 2, // 2=injector pulse, 3=wait
    val pulseCount: Int = 0 // 0=continuous until stage duration
)

private data class UiResistance(
    val injector: Int,
    val ohms: String,
    val status: String
)

private enum class Mode(val key: String, val title: String, val description: String) {
    NORMAL("normal", "معمولی", "برنامه چندمرحله‌ای شستشو"),
    MANUAL("manual", "دستی", "تنظیم دور، عرض پالس و مدت اجرا"),
    FLOW("flow", "تست دبی", "ثبت حجم خروجی چهار انژکتور"),
    LEAK("leak", "تست نشتی", "مقایسه دو قرائت دستی گیج")
}

private fun defaultNormalStages(): List<UiStage> {
    val rpm = listOf(800, 1500, 2500, 3500, 4500, 3000, 2000, 1200, 4000, 2800, 1800, 1000)
    val pulse = listOf(2500, 3000, 3800, 4600, 5400, 4200, 3400, 2800, 5000, 4000, 3200, 2600)
    return rpm.indices.map { UiStage(rpm[it], pulse[it], 20, type = 2) }
}

private fun loadStages(context: android.content.Context, slot: Int = 0): List<UiStage> {
    val prefs = context.getSharedPreferences("injector_pro", 0)
    val raw = prefs.getString("program_steps_" + slot.coerceIn(0, 3), if (slot == 0) prefs.getString("normal_steps", null) else null)
        ?: return defaultNormalStages()
    return try {
        val array = JSONArray(raw)
        if (array.length() !in 1..20) return defaultNormalStages()
        (0 until array.length()).map { i ->
            val item = array.getJSONObject(i)
            val rawType = item.optInt("type", 2)
            val type = if (rawType == 3 || rawType == 1) 3 else 2
            UiStage(
                rpm = if (type == 2) item.optInt("rpm", 1500).coerceIn(300, 6500) else 0,
                pulseUs = if (type == 2) item.optInt("pulse", 3000).coerceIn(500, 20000) else 0,
                seconds = item.optInt("seconds", 20).coerceIn(1, 900),
                pumpPct = if (type == 3) 0 else item.optInt("pump", 50).coerceIn(0, 100),
                mask = if (type == 2) item.optInt("mask", 15).coerceIn(1, 15) else 0,
                type = type,
                pulseCount = if (type == 2) item.optInt("pulse_count", 0).coerceIn(0, 100000) else 0
            )
        }
    } catch (_: Exception) {
        defaultNormalStages()
    }
}

private fun saveStages(context: android.content.Context, stages: List<UiStage>, slot: Int = 0): Boolean {
    val array = JSONArray()
    stages.forEach { stage ->
        array.put(JSONObject().apply {
            put("rpm", stage.rpm)
            put("pulse", stage.pulseUs)
            put("seconds", stage.seconds)
            put("pump", stage.pumpPct)
            put("mask", stage.mask)
            put("type", stage.type)
            put("pulse_count", stage.pulseCount)
        })
    }
    return context.getSharedPreferences("injector_pro", 0)
        .edit().putString("program_steps_" + slot.coerceIn(0, 3), array.toString()).commit()
}

private class InjectorApi {
    private val io = Executors.newSingleThreadExecutor()
    private val emergencyIo = Executors.newSingleThreadExecutor()
    private val sequenceExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var sequenceId = 0
    @Volatile private var sequenceTask: ScheduledFuture<*>? = null
    private val heartbeatExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile var baseUrl: String = "http://192.168.4.1"
    private var heartbeatTask: ScheduledFuture<*>? = null
    @Volatile private var sessionToken: String = ""
    @Volatile var onHeartbeatLost: (() -> Unit)? = null
    @Volatile private var heartbeatMisses = 0
    @Volatile private var heartbeatLossReported = false

    fun get(path: String, callback: (Boolean, String) -> Unit) =
        request("GET", path, emptyMap(), callback)

    fun post(path: String, values: Map<String, String>, callback: (Boolean, String) -> Unit) =
        request("POST", path, values, callback)

    private fun request(
        method: String,
        path: String,
        values: Map<String, String>,
        callback: (Boolean, String) -> Unit
    ) {
        io.execute {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(baseUrl.trimEnd('/') + path).openConnection() as HttpURLConnection).apply {
                    requestMethod = method
                    connectTimeout = 1800
                    readTimeout = 2200
                    useCaches = false
                    setRequestProperty("Accept", "application/json")
                    if (sessionToken.isNotEmpty() && path != "/api/pair") setRequestProperty("X-Token", sessionToken)
                    if (method == "POST") {
                        doOutput = true
                        setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                        val body = values.entries.joinToString("&") { entry ->
                            encode(entry.key) + "=" + encode(entry.value)
                        }
                        outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                    }
                }
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val response = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                main.post { callback(code in 200..299, "HTTP " + code + "  " + response) }
            } catch (e: Exception) {
                val detail = e.message ?: "خطای شبکه"
                main.post { callback(false, "ارتباط برقرار نشد: " + detail) }
            } finally {
                connection?.disconnect()
            }
        }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    fun pair(callback: (Boolean, String) -> Unit) {
        sessionToken = ""
        post("/api/pair", emptyMap()) { ok, response ->
            if (ok) {
                try {
                    val start = response.indexOf(123.toChar())
                    val token = JSONObject(response.substring(start)).optString("token", "")
                    if (token.isBlank()) callback(false, "PAIR_TOKEN_MISSING: " + response)
                    else { sessionToken = token; callback(true, "PAIR_OK") }
                } catch (e: Exception) { callback(false, "PAIR_PARSE: " + response) }
            } else callback(false, response)
        }
    }

    fun startHeartbeat() {
        if (heartbeatTask != null) return
        heartbeatTask = heartbeatExecutor.scheduleAtFixedRate({
            requestRaw("/api/heartbeat")
        }, 0, 1, TimeUnit.SECONDS)
    }

    fun stopHeartbeat() {
        heartbeatTask?.cancel(true)
        heartbeatTask = null
    }

    private fun requestRaw(path: String) {
        var connection: HttpURLConnection? = null
        var succeeded = false
        try {
            connection = (URL(baseUrl.trimEnd('/') + path).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 1000
                readTimeout = 1000
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                if (sessionToken.isNotEmpty()) setRequestProperty("X-Token", sessionToken)
                outputStream.use { it.write(ByteArray(0)) }
            }
            succeeded = connection.responseCode in 200..299
        } catch (_: Exception) {
            // ESP32 independently disables outputs when heartbeats expire.
        } finally {
            connection?.disconnect()
            if (succeeded) {
                heartbeatMisses = 0
                heartbeatLossReported = false
            } else {
                heartbeatMisses += 1
                if (heartbeatMisses >= 2 && !heartbeatLossReported) {
                    heartbeatLossReported = true
                    main.post { onHeartbeatLost?.invoke() }
                }
            }
        }
    }

    fun uploadNormal(stages: List<UiStage>, slot: Int = 0, callback: (Boolean, String) -> Unit) {
        val values = linkedMapOf(
            "schema_version" to "3",
            "version" to "1",
            "program_id" to slot.coerceIn(0, 3).toString(),
            "stage_count" to stages.size.toString()
        )
        stages.forEachIndexed { index, stage ->
            val rpm = if (stage.type == 2) stage.rpm else 0
            val pulse = if (stage.type == 2) stage.pulseUs else 0
            val mask = if (stage.type == 2) stage.mask else 0
            values["stage" + index] =
                stage.type.toString() + "," + rpm + "," + pulse + "," +
                (stage.seconds * 1000) + "," + mask + "," + stage.pulseCount
        }
        post("/api/program", values, callback)
    }

    fun startMode(mode: Mode, params: Map<String, String>, callback: (Boolean, String) -> Unit) {
        post("/api/heartbeat", emptyMap()) { hbOk, hbMessage ->
            if (!hbOk) callback(false, hbMessage)
            else post("/api/start", params + ("mode" to mode.key), callback)
        }
    }

    fun startWithPump(
        mode: Mode,
        params: Map<String, String>,
        pumpPct: Int,
        primeSeconds: Int,
        onProgress: (String) -> Unit,
        callback: (Boolean, String) -> Unit
    ) {
        val id = synchronized(this) {
            sequenceId += 1
            sequenceTask?.cancel(false)
            sequenceTask = null
            sequenceId
        }
        post("/api/heartbeat", emptyMap()) hb@ { hbOk, hbResponse ->
            if (id != sequenceId) return@hb
            if (!hbOk) {
                callback(false, "HEARTBEAT_REJECTED: " + hbResponse)
                return@hb
            }
            post("/api/start", params + ("mode" to mode.key)) start@ { startOk, startResponse ->
                if (id != sequenceId) return@start
                if (!startOk) {
                    callback(false, startResponse)
                    return@start
                }
                if (pumpPct <= 0) {
                    callback(true, startResponse)
                    return@start
                }
                onProgress("تست خودکار مقاومت در حال انجام است؛ پمپ تا تأیید تست خاموش می‌ماند.")
                fun waitForSafeRun(attempt: Int) {
                    if (id != sequenceId) return
                    get("/api/health") { healthOk, healthResponse ->
                        if (id != sequenceId) return@get
                        if (!healthOk) {
                            callback(false, "دریافت وضعیت دستگاه ناموفق بود: " + healthResponse)
                            return@get
                        }
                        try {
                            val startAt = healthResponse.indexOf('{')
                            val status = JSONObject(healthResponse.substring(startAt))
                            val state = status.optString("state", "IDLE")
                            val event = status.optString("event", "NONE")
                            if (state == "RUNNING" || state == "WAIT_VOLUME") {
                                post("/api/pump", mapOf("pct" to pumpPct.coerceIn(0, 100).toString())) { pumpOk, pumpResponse ->
                                    if (id != sequenceId) return@post
                                    callback(pumpOk, if (pumpOk) "تست مقاومت تأیید شد؛ پمپ فعال شد. " + startResponse else "فعال‌سازی پمپ ناموفق بود: " + pumpResponse)
                                }
                            } else if (event == "RESISTANCE_BLOCKED" || state == "FAULT") {
                                callback(false, "تست مقاومت یا بررسی ایمنی ناموفق بود؛ شستشو و پمپ فعال نشد. " + healthResponse)
                            } else if (attempt >= 50) {
                                callback(false, "پاسخ تست مقاومت در زمان مجاز دریافت نشد؛ پمپ خاموش ماند.")
                            } else {
                                sequenceTask = sequenceExecutor.schedule({ waitForSafeRun(attempt + 1) }, 100, TimeUnit.MILLISECONDS)
                            }
                        } catch (e: Exception) {
                            callback(false, "وضعیت دستگاه قابل خواندن نیست: " + (e.message ?: healthResponse))
                        }
                    }
                }
                waitForSafeRun(0)
            }
        }
    }

    fun stop(callback: (Boolean, String) -> Unit) {
        synchronized(this) {
            sequenceId += 1
            sequenceTask?.cancel(false)
            sequenceTask = null
        }
        emergencyIo.execute {
            var connection: HttpURLConnection? = null
            try {
                connection = (URL(baseUrl.trimEnd('/') + "/api/stop").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 900
                    readTimeout = 1200
                    doOutput = true
                    useCaches = false
                    setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                    outputStream.use { it.write(ByteArray(0)) }
                }
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val response = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                main.post { callback(code in 200..299, "HTTP " + code + "  " + response) }
            } catch (e: Exception) {
                main.post { callback(false, "STOP network error: " + (e.message ?: "unknown")) }
            } finally { connection?.disconnect() }
        }
    }

    fun close() {
        stopHeartbeat()
        io.shutdownNow()
        heartbeatExecutor.shutdownNow()
        emergencyIo.shutdownNow()
        sequenceExecutor.shutdownNow()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InjectorRoot() {
    val context = LocalContext.current
    val api = remember { InjectorApi() }
    var tab by remember { mutableIntStateOf(0) }
    var selectedMode by remember { mutableStateOf(Mode.NORMAL) }
    var message by remember { mutableStateOf("دستگاه هنوز متصل نشده است.") }
    var connected by remember { mutableStateOf(false) }
    var phoneModeEnabled by remember { mutableStateOf(false) }
    var healthText by remember { mutableStateOf("برای بررسی، گوشی را به Wi-Fi دستگاه متصل کن.") }
    var deviceIp by remember { mutableStateOf("192.168.4.1") }
    var programSlot by remember { mutableIntStateOf(0) }

    val normalStages = remember {
        mutableStateListOf<UiStage>().apply { addAll(loadStages(context)) }
    }

    var manualRpm by remember { mutableStateOf("1500") }
    var manualPulse by remember { mutableStateOf("3000") }
    var manualSeconds by remember { mutableStateOf("60") }
    var manualPump by remember { mutableStateOf("50") }
    val flowVolumes = remember { mutableStateListOf("0.0", "0.0", "0.0", "0.0") }
    var resistanceBusy by remember { mutableStateOf(false) }
    var resistanceDone by remember { mutableStateOf(false) }
    var resistanceAllOk by remember { mutableStateOf(false) }
    var resistanceActiveInjector by remember { mutableIntStateOf(0) }
    var resistanceLiveTenths by remember { mutableIntStateOf(0) }
    var resistancePassMask by remember { mutableIntStateOf(0) }
    var resistanceRows by remember {
        mutableStateOf(List(4) { UiResistance(it + 1, "—", "تست نشده") })
    }
    var leakP1 by remember { mutableStateOf("5.00") }
    var leakP2 by remember { mutableStateOf("5.00") }
    var leakTimer by remember { mutableStateOf(false) }
    var leakCompleted by remember { mutableStateOf(false) }
    var leakRemaining by remember { mutableIntStateOf(60) }

    DisposableEffect(api) {
        api.onHeartbeatLost = {
            connected = false
            phoneModeEnabled = false
            message = "ارتباط Wi-Fi با دستگاه قطع شد؛ خروجی‌ها طبق محافظت Firmware باید خاموش شوند."
            healthText = "Heartbeat دریافت نشد. شبکه INJECTOR-PRO را دوباره بررسی کن."
        }
        onDispose {
            api.onHeartbeatLost = null
            api.close()
        }
    }

    LaunchedEffect(leakTimer) {
        if (leakTimer) {
            leakRemaining = 60
            repeat(60) {
                delay(1000)
                leakRemaining = 59 - it
            }
            leakTimer = false
            leakCompleted = true
        }
    }

    fun refreshResistance() {
        if (!connected || !phoneModeEnabled) {
            message = "ابتدا دستگاه را متصل کن و Phone Mode را فعال کن."
            return
        }
        api.get("/api/resistance") { ok, response ->
            if (!ok) {
                message = "دریافت نتیجه تست مقاومت ناموفق بود: " + response
            } else {
                try {
                    val objectStart = response.indexOf('{')
                    val json = JSONObject(response.substring(objectStart))
                    resistanceBusy = json.optBoolean("busy", false)
                    resistanceDone = json.optBoolean("done", false)
                    resistanceAllOk = json.optBoolean("all_ok", false)
                    resistanceActiveInjector = json.optInt("active_injector", 0)
                    resistanceLiveTenths = json.optInt("live_tenths", 0)
                    resistancePassMask = json.optInt("pass_mask", 0)
                    val results = json.optJSONArray("results")
                    if (results != null) {
                        val rows = (0 until results.length()).map { index ->
                            val item = results.getJSONObject(index)
                            val status = when (item.optString("status", "NOT_TESTED")) {
                                "OK" -> "سالم"
                                "BAD" -> "خارج از محدوده"
                                "OPEN" -> "مدار باز"
                                "SHORT" -> "اتصال کوتاه"
                                else -> "تست نشده"
                            }
                            val ohms = if (item.isNull("ohms")) "—"
                                else String.format(Locale.US, "%.1f Ω", item.optDouble("ohms"))
                            UiResistance(item.optInt("injector", index + 1), ohms, status)
                        }
                        resistanceRows = rows
                    }
                    message = when {
                        resistanceBusy -> "تست مقاومت در حال انجام است."
                        resistanceDone && resistanceAllOk -> "هر چهار انژکتور در محدوده مجاز هستند."
                        resistanceDone -> "تست تمام شد؛ انژکتورهای مردود در برنامه‌ها قفل می‌مانند."
                        else -> "برای شروع، تست مقاومت را اجرا کن."
                    }
                } catch (e: Exception) {
                    message = "پاسخ مقاومت قابل خواندن نیست: " + (e.message ?: response)
                }
            }
        }
    }

    LaunchedEffect(tab, connected, phoneModeEnabled, resistanceBusy) {
        if (tab == 5 && connected && phoneModeEnabled) {
            refreshResistance()
            while (resistanceBusy && tab == 5 && connected && phoneModeEnabled) {
                delay(300)
                refreshResistance()
            }
        }
    }

    val pageTitle = when (tab) {
        0 -> "INJECTOR PRO"
        1 -> selectedMode.title
        2 -> "برنامه‌ساز"
        3 -> "اتصال دستگاه"
        4 -> "کنترل زنده"
        6 -> "رانندگی و شبیه‌ساز موتور"
        else -> "تست مقاومت انژکتورها"
    }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                TopAppBar(
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                            Surface(
                                shape = RoundedCornerShape(13.dp),
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.13f),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.38f))
                            ) {
                                Text("IP", modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp), color = MaterialTheme.colorScheme.primary,
                                    style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold)
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                Text(pageTitle, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                Text("PRECISION INJECTOR SYSTEM", style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    },
                    actions = {
                        StatusChip(connected = connected, phoneModeEnabled = phoneModeEnabled)
                        if (connected) TextButton(onClick = {
                            api.stop { ok, response ->
                                message = if (ok) "توقف فوری تأیید شد." else "خطا در توقف: " + response
                            }
                        }) { Text("STOP", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold) }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFF070E16).copy(alpha = 0.96f))
                )
            },
            bottomBar = {
                NavigationBar(containerColor = Color(0xFF0B1520), contentColor = MaterialTheme.colorScheme.onSurface, tonalElevation = 10.dp) {
                    NavigationBarItem(selected = tab == 0, onClick = { tab = 0 }, icon = { Text("⌂", style = MaterialTheme.typography.titleLarge) }, label = { Text("خانه") })
                    NavigationBarItem(selected = tab == 2, onClick = { tab = 2 }, icon = { Text("▤", style = MaterialTheme.typography.titleLarge) }, label = { Text("برنامه‌ساز") })
                    NavigationBarItem(selected = tab == 3, onClick = { tab = 3 }, icon = { Text("⌁", style = MaterialTheme.typography.titleLarge) }, label = { Text("دستگاه") })
                    NavigationBarItem(selected = tab == 4, onClick = { tab = 4 }, icon = { Text("◉", style = MaterialTheme.typography.titleLarge) }, label = { Text("کنترل زنده") })
                    NavigationBarItem(selected = tab == 5, onClick = { tab = 5 }, icon = { Text("Ω", style = MaterialTheme.typography.titleLarge) }, label = { Text("مقاومت") })
                    NavigationBarItem(selected = tab == 6, onClick = { tab = 6 }, icon = { Text("🚗", style = MaterialTheme.typography.titleLarge) }, label = { Text("رانندگی") })
                }
            }
        ) { padding ->
            Box(
                Modifier.padding(padding).fillMaxSize().background(
                    Brush.verticalGradient(listOf(Color(0xFF0B1722), Color(0xFF070E16), Color(0xFF09131D)))
                )
            ) {
            when (tab) {
                0 -> HomeScreen(
                    connected = connected,
                    phoneModeEnabled = phoneModeEnabled,
                    message = message,
                    onSelect = { selectedMode = it; tab = 1 }
                )
                1 -> ModeScreen(
                    mode = selectedMode,
                    message = message,
                    manualRpm = manualRpm, onManualRpm = { manualRpm = it },
                    manualPulse = manualPulse, onManualPulse = { manualPulse = it },
                    manualSeconds = manualSeconds, onManualSeconds = { manualSeconds = it },
                    manualPump = manualPump, onManualPump = { manualPump = it },
                    flowVolumes = flowVolumes,
                    onSaveFlowReport = { volumes ->
                        if (!connected || !phoneModeEnabled) {
                            message = "ابتدا به دستگاه متصل شو و Phone Mode را فعال کن."
                        } else {
                            val values = mapOf(
                                "inj1_ml" to volumes.getOrElse(0) { "" },
                                "inj2_ml" to volumes.getOrElse(1) { "" },
                                "inj3_ml" to volumes.getOrElse(2) { "" },
                                "inj4_ml" to volumes.getOrElse(3) { "" }
                            )
                            api.post("/api/flow-report", values) { ok, response ->
                                message = if (ok) "گزارش دبی روی ESP32 ذخیره شد. " + response
                                          else "ذخیره گزارش روی دستگاه ناموفق بود: " + response
                            }
                        }
                    },
                    onSaveLeakReport = { p1, p2 ->
                        if (!connected || !phoneModeEnabled) {
                            message = "ابتدا به دستگاه متصل شو و Phone Mode را فعال کن."
                        } else {
                            api.post("/api/leak-report", mapOf("p1_bar" to p1, "p2_bar" to p2)) { ok, response ->
                                message = if (ok) "گزارش نشتی روی ESP32 ذخیره شد. " + response
                                          else "ذخیره گزارش روی دستگاه ناموفق بود: " + response
                            }
                        }
                    },
                    leakP1 = leakP1, onLeakP1 = { leakP1 = it; leakCompleted = false },
                    leakP2 = leakP2, onLeakP2 = { leakP2 = it },
                    leakTimer = leakTimer,
                    leakCompleted = leakCompleted,
                    leakRemaining = leakRemaining,
                    onStartLeakTimer = {
                        if (!connected || !phoneModeEnabled) {
                            message = "ابتدا OK را ۱۰ ثانیه روی دستگاه نگه دار و سپس اتصال را دوباره بررسی کن."
                        } else {
                            api.startWithPump(Mode.LEAK, emptyMap(), 0, 0, { message = it }) { ok, response ->
                                if (ok) {
                                    leakCompleted = false
                                    leakTimer = true
                                    message = "بازه نگهداری ۶۰ ثانیه‌ای روی دستگاه شروع شد؛ همه خروجی‌ها خاموش هستند."
                                } else {
                                    message = "شروع تست نشتی ناموفق بود: " + response
                                }
                            }
                        }
                    },
                    onStart = { mode, params ->
                        if (!connected) {
                            message = "ابتدا از زبانه دستگاه به INJECTOR-PRO وصل شو."
                        } else if (!phoneModeEnabled) {
                            message = "ابتدا روی دستگاه OK را ۱۰ ثانیه نگه دار و سپس اتصال را دوباره بررسی کن."
                        } else if (mode == Mode.NORMAL) {
                            api.uploadNormal(normalStages) { uploadOk, uploadResponse ->
                                if (!uploadOk) {
                                    message = "ذخیره برنامه روی ESP32 ناموفق بود: " + uploadResponse
                                } else {
                                    api.startWithPump(mode, params, 50, 10, { message = it }) { startOk, startResponse ->
                                        message = if (startOk) "شستشوی معمولی شروع شد. " + startResponse
                                                  else "شروع معمولی رد شد: " + startResponse
                                    }
                                }
                            }
                        } else if (mode == Mode.MANUAL) {
                            val pct = manualPump.toIntOrNull()
                            if (pct == null || pct !in 0..100) {
                                message = "PWM پمپ باید عددی بین صفر تا ۱۰۰ باشد."
                            } else {
                                api.startWithPump(mode, params, pct, 0, { message = it }) { startOk, startResponse ->
                                    message = if (startOk) "حالت دستی شروع شد. " + startResponse
                                              else "شروع دستی رد شد: " + startResponse
                                }
                            }
                        } else if (mode == Mode.FLOW) {
                            api.startWithPump(mode, params, 50, 10, { message = it }) { startOk, startResponse ->
                                message = if (startOk) "آزمون دبی شروع شد. " + startResponse
                                          else "شروع تست دبی رد شد: " + startResponse
                            }
                        } else {
                            api.startWithPump(mode, params, 0, 0, { message = it }) { startOk, startResponse ->
                                message = if (startOk) "تست نشتی شروع شد؛ پمپ خاموش است. " + startResponse
                                          else "شروع تست نشتی رد شد: " + startResponse
                            }
                        }
                    },
                    onBack = { tab = 0 }
                )
                2 -> ProgramEditor(
                    stages = normalStages,
                    selectedSlot = programSlot,
                    onSlotChange = { slot ->
                        programSlot = slot
                        normalStages.clear()
                        normalStages.addAll(loadStages(context, slot))
                    },
                    onChange = { index, updated -> normalStages[index] = updated },
                    onDuplicate = { index -> if (normalStages.size < 20) normalStages.add(index + 1, normalStages[index]) },
                    onAdd = { if (normalStages.size < 20) normalStages.add(UiStage(1200, 3000, 20, type = 2)) },
                    onRemove = { index -> if (normalStages.size > 1) normalStages.removeAt(index) },
                    onMove = { index, direction ->
                        val next = index + direction
                        if (next in normalStages.indices) {
                            val item = normalStages.removeAt(index)
                            normalStages.add(next, item)
                        }
                    },
                    onSave = {
                        val saved = saveStages(context, normalStages, programSlot)
                        message = if (saved) "برنامه با موفقیت روی گوشی ذخیره شد." else "ذخیره‌سازی روی گوشی ناموفق بود."
                    },
                    onUpload = {
                        if (!connected) message = "ابتدا دستگاه را متصل کن."
                        else if (!phoneModeEnabled) message = "ابتدا Phone Mode را با نگه‌داشتن OK به مدت ۱۰ ثانیه فعال کن."
                        else api.uploadNormal(normalStages, programSlot) { ok, response ->
                            message = if (ok) "برنامه به ESP32 ارسال و ذخیره شد. " + response
                                      else "ارسال ناموفق بود: " + response
                        }
                    },
                    onRun = {
                        if (!connected || !phoneModeEnabled) message = "ابتدا اتصال و Phone Mode را فعال کن."
                        else api.uploadNormal(normalStages, programSlot) { uploadOk, uploadResponse ->
                            if (!uploadOk) message = "ارسال برنامه برای اجرا ناموفق بود: " + uploadResponse
                            else api.startWithPump(Mode.NORMAL, mapOf("program_id" to programSlot.toString()), 50, 10, { message = it }) { ok, response ->
                                message = if (ok) "برنامه انتخابی شروع شد. " + response else "شروع برنامه ناموفق بود: " + response
                            }
                        }
                    },
                    message = message
                )
                3 -> DeviceScreen(
                    connected = connected,
                    phoneModeEnabled = phoneModeEnabled,
                    ip = deviceIp,
                    onIp = { deviceIp = it },
                    status = healthText,
                    message = message,
                    onConnect = {
                        api.stopHeartbeat()
                        api.baseUrl = "http://" + deviceIp.trim()
                        api.get("/api/health") { ok, response ->
                            connected = ok
                            val smartEnabled = if (ok) {
                                try {
                                    val jsonStart = response.indexOf('{')
                                    jsonStart >= 0 &&
                                        JSONObject(response.substring(jsonStart)).optBoolean("phone_mode", false)
                                } catch (_: Exception) { false }
                            } else false
                            healthText = response
                            if (!ok) {
                                phoneModeEnabled = false
                                message = response
                                api.stopHeartbeat()
                            } else if (smartEnabled) {
                                api.pair { pairOk, pairResponse ->
                                    phoneModeEnabled = pairOk
                                    if (pairOk) {
                                        message = "دستگاه متصل و جفت‌سازی امن انجام شد."
                                        api.startHeartbeat()
                                    } else {
                                        message = "جفت‌سازی دستگاه ناموفق بود: " + pairResponse
                                        api.stopHeartbeat()
                                    }
                                }
                            } else {
                                phoneModeEnabled = false
                                api.stopHeartbeat()
                                message = "دستگاه شناسایی شد؛ OK را ۱۰ ثانیه روی دستگاه نگه دار و دوباره بررسی اتصال را بزن."
                            }
                        }
                    },
                    onDisconnect = {
                        api.stopHeartbeat()
                        connected = false
                        phoneModeEnabled = false
                        message = "Heartbeat متوقف شد. در حالت Smart خروجی باید پس از timeout خاموش شود."
                    },
                    onStop = {
                        api.stop { ok, response ->
                            message = if (ok) "توقف ارسال شد. " + response else response
                        }
                    }
                )
                4 -> LiveControlScreen(
                    connected = connected,
                    phoneModeEnabled = phoneModeEnabled,
                    onApply = { rpm, pulse, pump, mask ->
                        if (!connected || !phoneModeEnabled) message = "ابتدا اتصال و Phone Mode را فعال کن."
                        else api.post("/api/live", mapOf("rpm" to rpm.toString(), "pulse_us" to pulse.toString(), "pump_pwm" to pump.toString(), "mask" to mask.toString())) { ok, response ->
                            message = if (ok) "پارامترها اعمال شدند. " + response else "کنترل زنده رد شد: " + response
                        }
                    },
                    message = message
                )
                6 -> DriveSimulatorScreen(
                    connected = connected,
                    phoneModeEnabled = phoneModeEnabled,
                    message = message,
                    onStart = { onResult ->
                        if (!connected || !phoneModeEnabled) {
                            message = "ابتدا دستگاه را متصل کن و Phone Mode را فعال کن."
                            onResult(false)
                        } else {
                            api.startWithPump(
                                Mode.MANUAL,
                                mapOf("rpm" to "1000", "pulse_us" to "2500", "mask" to "15", "count" to "0", "duration_sec" to "900"),
                                50, 0,
                                { progress -> message = progress }
                            ) { ok, response ->
                                message = if (ok) "حالت رانندگی فعال شد. " + response else "شروع رانندگی ناموفق بود: " + response
                                onResult(ok)
                            }
                        }
                    },
                    onLive = { rpm, pulse, pump, mask ->
                        if (connected && phoneModeEnabled) {
                            api.post("/api/live", mapOf("rpm" to rpm.toString(), "pulse_us" to pulse.toString(), "pump_pwm" to pump.toString(), "mask" to mask.toString())) { ok, response ->
                                message = if (ok) "پارامترهای رانندگی اعمال شدند." else "ارسال زنده رد شد: " + response
                            }
                        }
                    },
                    onStop = {
                        api.stop { ok, response -> message = if (ok) "رانندگی متوقف شد." else "توقف ناموفق: " + response }
                    }
                )
                else -> ResistanceScreen(
                    connected = connected,
                    phoneModeEnabled = phoneModeEnabled,
                    busy = resistanceBusy,
                    done = resistanceDone,
                    allOk = resistanceAllOk,
                    activeInjector = resistanceActiveInjector,
                    liveTenths = resistanceLiveTenths,
                    passMask = resistancePassMask,
                    rows = resistanceRows,
                    message = message,
                    onRefresh = { refreshResistance() },
                    onStart = {
                        if (!connected || !phoneModeEnabled) {
                            message = "ابتدا اتصال دستگاه و Phone Mode را فعال کن."
                        } else {
                            api.post("/api/resistance/start", emptyMap()) { ok, response ->
                                message = if (ok) {
                                    resistanceBusy = true
                                    resistanceDone = false
                                    "فرمان تست مقاومت پذیرفته شد."
                                } else "شروع تست مقاومت رد شد: " + response
                            }
                        }
                    },
                    onCancel = {
                        api.stop { ok, response ->
                            message = if (ok) "درخواست لغو تست ارسال شد." else "لغو تست ناموفق بود: " + response
                        }
                    }
                )
            }
            }
        }
    }
}

@Composable
private fun StatusChip(connected: Boolean, phoneModeEnabled: Boolean) {
    val tint = if (connected) MaterialTheme.colorScheme.primary else Color(0xFFFF8495)
    val label = when {
        !connected -> "آفلاین"
        phoneModeEnabled -> "Smart"
        else -> "Wi-Fi"
    }
    Surface(shape = RoundedCornerShape(50), color = tint.copy(alpha = 0.12f), border = BorderStroke(1.dp, tint.copy(alpha = 0.34f))) {
        Row(Modifier.padding(horizontal = 9.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("●", color = tint, style = MaterialTheme.typography.labelSmall)
            Text(label, color = tint, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun PageIntro(eyebrow: String, title: String, subtitle: String) {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.padding(bottom = 2.dp)) {
        Text(eyebrow.uppercase(Locale.ROOT), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
        Text(title, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onBackground, fontWeight = FontWeight.Bold)
        Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun RowScope.MetricTile(label: String, value: String) {
    Surface(modifier = Modifier.weight(1f), color = Color.White.copy(alpha = 0.055f), shape = RoundedCornerShape(15.dp),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f))) {
        Column(Modifier.padding(horizontal = 11.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(value, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun HomeScreen(connected: Boolean, phoneModeEnabled: Boolean, message: String, onSelect: (Mode) -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(17.dp)) {
        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(
            Brush.linearGradient(listOf(Color(0xFF153D45), Color(0xFF142A41), Color(0xFF18243A)))
        ).padding(20.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("PRECISION SERVICE PLATFORM", style = MaterialTheme.typography.labelSmall, color = Color(0xFF8FEAD8), fontWeight = FontWeight.Bold)
                        Text("کارگاه هوشمند انژکتور", style = MaterialTheme.typography.headlineSmall, color = Color.White, fontWeight = FontWeight.ExtraBold)
                        Text("کنترل، شستشو و ارزیابی چهار کانال", style = MaterialTheme.typography.bodySmall, color = Color(0xFFD1E6EA))
                    }
                    Surface(shape = RoundedCornerShape(18.dp), color = Color.White.copy(alpha = 0.10f), border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f))) {
                        Text("IP", modifier = Modifier.padding(horizontal = 15.dp, vertical = 13.dp), color = Color.White, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Black)
                    }
                }
                HorizontalDivider(color = Color.White.copy(alpha = 0.16f))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetricTile("کانال مستقل", "۰۴")
                    MetricTile("عملیات اصلی", "۰۴")
                    MetricTile("ارتباط", "Wi-Fi")
                }
                StatusChip(connected, phoneModeEnabled)
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("مرکز عملیات", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text("یک حالت را انتخاب کن تا وارد پنل اختصاصی آن شوی.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Mode.entries.forEachIndexed { index, mode ->
            val symbol = when (mode) { Mode.NORMAL -> "✦"; Mode.MANUAL -> "⌁"; Mode.FLOW -> "◉"; Mode.LEAK -> "◌" }
            val accent = when (mode) {
                Mode.NORMAL -> Color(0xFF55E6C2)
                Mode.MANUAL -> Color(0xFF8DAEFF)
                Mode.FLOW -> Color(0xFFFFC078)
                Mode.LEAK -> Color(0xFFFF8FA3)
            }
            Card(onClick = { onSelect(mode) }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF101D29)), border = BorderStroke(1.dp, accent.copy(alpha = 0.20f))) {
                Row(Modifier.fillMaxWidth().padding(17.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Surface(shape = RoundedCornerShape(17.dp), color = accent.copy(alpha = 0.12f)) {
                        Text(symbol, modifier = Modifier.padding(horizontal = 16.dp, vertical = 13.dp), style = MaterialTheme.typography.headlineSmall, color = accent)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("۰" + (index + 1) + "  /  " + mode.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(mode.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text("‹", style = MaterialTheme.typography.headlineMedium, color = accent)
                }
            }
        }
        Surface(color = MaterialTheme.colorScheme.surface.copy(alpha = 0.8f), shape = RoundedCornerShape(18.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.28f))) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text("وضعیت ارتباط", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Text(if (connected) "ارتباط Wi-Fi با دستگاه برقرار است." else "گوشی را به شبکه INJECTOR-PRO متصل کن و از زبانه دستگاه، وضعیت را بررسی کن.", style = MaterialTheme.typography.bodySmall)
                Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Text("حفاظت Smart: با از دست رفتن Heartbeat، Firmware باید خروجی‌ها را مستقل از اپ خاموش کند.",
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ModeScreen(
    mode: Mode,
    message: String,
    manualRpm: String, onManualRpm: (String) -> Unit,
    manualPulse: String, onManualPulse: (String) -> Unit,
    manualSeconds: String, onManualSeconds: (String) -> Unit,
    manualPump: String, onManualPump: (String) -> Unit,
    flowVolumes: MutableList<String>,
    onSaveFlowReport: (List<String>) -> Unit,
    onSaveLeakReport: (String, String) -> Unit,
    leakP1: String, onLeakP1: (String) -> Unit,
    leakP2: String, onLeakP2: (String) -> Unit,
    leakTimer: Boolean,
    leakCompleted: Boolean,
    leakRemaining: Int,
    onStartLeakTimer: () -> Unit,
    onStart: (Mode, Map<String, String>) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val volumeNumbers = flowVolumes.mapNotNull { it.toDoubleOrNull() }
    val flowSpread = if (volumeNumbers.size == 4 && volumeNumbers.average() > 0.0) {
        (volumeNumbers.maxOrNull()!! - volumeNumbers.minOrNull()!!) / volumeNumbers.average() * 100.0
    } else null

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        PageIntro("OPERATIONS / " + mode.key, mode.title, mode.description)
        when (mode) {
            Mode.NORMAL -> {
                Text("پروفایل شامل ۱۲ مرحله پالس انژکتور است؛ هر مرحله ۲۰ ثانیه. پمپ از کنترل مستقل دستگاه فرمان می‌گیرد.")
                Text("دور و عرض پالس هر مرحله از منوی «برنامه‌ساز» قابل تغییر است.")
                Button(onClick = { onStart(mode, emptyMap()) }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                    Text("شروع شستشوی معمولی")
                }
            }
            Mode.MANUAL -> {
                NumberInput("RPM", manualRpm, onManualRpm)
                NumberInput("عرض پالس (µs)", manualPulse, onManualPulse)
                NumberInput("مدت (ثانیه)", manualSeconds, onManualSeconds)
                NumberInput("PWM پمپ (%)", manualPump, onManualPump)
                Button(onClick = {
                    onStart(mode, mapOf(
                        "rpm" to manualRpm,
                        "pulse_us" to manualPulse,
                        "duration_sec" to manualSeconds,
                        "count" to "0",
                        "mask" to "15"
                    ))
                }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) { Text("شروع حالت دستی") }
            }
            Mode.FLOW -> {
                Text("پروفایل مرجع نسخه ۵:")
                Text("۲۰۰۰/۳۰۰۰، ۳۰۰۰/۵۰۰۰، ۴۰۰۰/۷۰۰۰، ۵۰۰۰/۹۰۰۰ و ۶۰۰۰/۱۰۰۰۰ (RPM/µs)")
                Text("هر پله ۳ ثانیه؛ چرخه ۱۵ ثانیه‌ای چهار بار تکرار می‌شود. زمان کل: ۶۰ ثانیه.")
                Button(onClick = {
                    onStart(mode, emptyMap())
                }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) { Text("شروع آزمون دبی ۶۰ ثانیه‌ای") }
                Text("پس از پایان آزمون، حجم جمع‌شده هر انژکتور را بر حسب mL وارد کن.")
                flowVolumes.forEachIndexed { index, value ->
                    NumberInput("حجم انژکتور " + (index + 1) + " (mL)", value, { flowVolumes[index] = it })
                }
                if (flowSpread != null) {
                    Text("اختلاف بیشینه تا کمینه نسبت به میانگین: " +
                        String.format(Locale.US, "%.1f", flowSpread) + "٪")
                    Button(onClick = {
                        onSaveFlowReport(flowVolumes.toList())
                        val report = JSONObject().apply {
                            put("type", "flow_manual")
                            put("volumes_ml", JSONArray(volumeNumbers))
                            put("spread_percent", flowSpread)
                            put("saved_at_epoch_ms", System.currentTimeMillis())
                        }
                        context.getSharedPreferences("injector_pro", 0)
                            .edit().putString("last_flow_report", report.toString()).apply()
                    }, modifier = Modifier.fillMaxWidth()) {
                        Text("ذخیره گزارش دبی روی گوشی")
                    }
                } else {
                    Text("برای محاسبه و ذخیره گزارش، هر چهار حجم را وارد کن.")
                }
                Text("این نسخه فلومتر ندارد؛ نتیجه فقط بر اساس حجم‌هایی است که اپراتور وارد می‌کند.")
            }
            Mode.LEAK -> {
                Text("فشار را با گیج مکانیکی و به‌صورت ایمن برقرار کن. سنسور فشار نداریم؛ پمپ و انژکتورها در بازه نگهداری خاموش هستند.")
                NumberInput("قرائت اول گیج (bar)", leakP1, onLeakP1)
                Button(onClick = onStartLeakTimer, enabled = !leakTimer, modifier = Modifier.fillMaxWidth()) {
                    Text(if (leakTimer) "در حال انتظار..." else "ثبت قرائت اول و شروع ۶۰ ثانیه")
                }
                if (leakTimer) Text("زمان باقی‌مانده: " + leakRemaining + " ثانیه؛ خروجی‌ها خاموش هستند.")
                NumberInput("قرائت دوم گیج (bar)", leakP2, onLeakP2)
                val p1 = leakP1.toDoubleOrNull()
                val p2 = leakP2.toDoubleOrNull()
                if (!leakTimer && p1 != null && p2 != null) {
                    val drop = (p1 - p2).coerceAtLeast(0.0)
                    Text("افت ثبت‌شده: " + String.format(Locale.US, "%.2f", drop) + " bar")
                    Text("این نسخه افت را گزارش می‌کند؛ حد قبولی باید با مشخصات دستگاه تعیین شود.")
                    Button(
                        onClick = {
                            onSaveLeakReport(leakP1, leakP2)
                            val report = JSONObject().apply {
                                put("type", "leak_manual_gauge")
                                put("p1_bar", p1)
                                put("p2_bar", p2)
                                put("drop_bar", drop)
                                put("hold_seconds", 60)
                                put("saved_at_epoch_ms", System.currentTimeMillis())
                            }
                            context.getSharedPreferences("injector_pro", 0)
                                .edit().putString("last_leak_report", report.toString()).apply()
                        },
                        enabled = leakCompleted,
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("ذخیره گزارش نشتی روی گوشی") }
                    if (!leakCompleted) {
                        Text("ابتدا باید تایمر ۶۰ ثانیه‌ای دستگاه کامل شود.")
                    }
                }
            }
        }
        if (message.isNotBlank()) {
            Card(Modifier.fillMaxWidth()) {
                Text(message, Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
            }
        }
        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("بازگشت") }
    }
}

@Composable
private fun ProgramEditor(
    stages: MutableList<UiStage>,
    selectedSlot: Int,
    onSlotChange: (Int) -> Unit,
    onChange: (Int, UiStage) -> Unit,
    onDuplicate: (Int) -> Unit,
    onAdd: () -> Unit,
    onRemove: (Int) -> Unit,
    onMove: (Int, Int) -> Unit,
    onSave: () -> Unit,
    onUpload: () -> Unit,
    onRun: () -> Unit,
    message: String
) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PageIntro("PROGRAM STUDIO / BUILDER", "استودیو برنامه‌ساز", "چهار حافظه مستقل؛ هر برنامه تا ۲۰ مرحله قابل ویرایش و ارسال")
        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.24f))) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Text("الگوهای آماده", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Text("برنامه‌ها به‌صورت داده در گوشی ذخیره می‌شوند و پس از اعتبارسنجی به حافظه ESP32 ارسال خواهند شد.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            (0..3).forEach { slot ->
                FilterChip(selected = selectedSlot == slot, onClick = { onSlotChange(slot) }, label = { Text("برنامه " + (slot + 1)) })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedButton(onClick = {
                stages.clear()
                val rpms = listOf(800, 1400, 2200, 3200, 4300, 5500, 6200, 5000, 3500, 2000)
                stages.addAll(rpms.mapIndexed { i, rpm -> UiStage(rpm, (2200 + i * 550).coerceAtMost(9000), 12, 50, 15, 2) })
            }) { Text("شتابی") }
            OutlinedButton(onClick = {
                stages.clear()
                val rpms = listOf(1800, 2800, 3800, 4800, 5800, 4800, 3800, 2800, 1800)
                stages.addAll(rpms.map { rpm -> UiStage(rpm, (3000 + rpm / 3).coerceAtMost(10000), 15, 50, 15, 2) })
            }) { Text("رانندگی") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedButton(onClick = {
                stages.clear()
                stages.addAll(listOf(1000, 2000, 3000, 4000, 5000, 6000, 5000, 4000, 3000, 2000).map { rpm -> UiStage(rpm, 3500, 10, 50, 15, 2) })
            }) { Text("پله‌ای") }
            OutlinedButton(onClick = {
                stages.clear()
                stages.addAll(listOf(1200, 2500, 4000, 5500, 4000, 2500).flatMap { rpm ->
                    listOf(UiStage(rpm, 2500, 5, 50, 15, 2), UiStage(0, 0, 2, 0, 0, 3))
                })
            }) { Text("پالسی") }
        }
        Text("مرحله‌ها", style = MaterialTheme.typography.titleMedium)
        Text("تعداد: " + stages.size + "  |  زمان کل: " + stages.sumOf { it.seconds } + " ثانیه", style = MaterialTheme.typography.bodyMedium)
        stages.forEachIndexed { index, stage ->
            Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("مرحله " + (index + 1), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        OutlinedButton(onClick = { onMove(index, -1) }, enabled = index > 0) { Text("↑") }
                        Spacer(Modifier.width(4.dp))
                        OutlinedButton(onClick = { onMove(index, 1) }, enabled = index < stages.lastIndex) { Text("↓") }
                        Spacer(Modifier.width(4.dp))
                        OutlinedButton(onClick = { onDuplicate(index) }, enabled = stages.size < 20) { Text("کپی") }
                        OutlinedButton(onClick = { onRemove(index) }, enabled = stages.size > 1) { Text("حذف") }
                    }
                    val typeLabel = if (stage.type == 3) "مکث" else "پالس انژکتور"
                    OutlinedButton(onClick = {
                        val nextType = if (stage.type == 2) 3 else 2
                        val nextStage = if (nextType == 2)
                            stage.copy(type = 2, rpm = 1200, pulseUs = 3000, mask = 15, pumpPct = 50, pulseCount = 0)
                        else stage.copy(type = 3, rpm = 0, pulseUs = 0, mask = 0, pumpPct = 0, pulseCount = 0)
                        onChange(index, nextStage)
                    }) { Text("نوع مرحله: " + typeLabel + "  (تغییر)") }
                    NumberInput("زمان ثانیه", stage.seconds.toString(), {
                        onChange(index, stage.copy(seconds = (it.toIntOrNull() ?: stage.seconds).coerceIn(1, 900)))
                    })
                    if (stage.type == 2) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            NumberInput("RPM", stage.rpm.toString(), {
                                onChange(index, stage.copy(rpm = (it.toIntOrNull() ?: stage.rpm).coerceIn(300, 6500)))
                            }, Modifier.weight(1f))
                            NumberInput("پالس µs", stage.pulseUs.toString(), {
                                onChange(index, stage.copy(pulseUs = (it.toIntOrNull() ?: stage.pulseUs).coerceIn(500, 20000)))
                            }, Modifier.weight(1f))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            NumberInput("کانال‌ها 1..15", stage.mask.toString(), {
                                onChange(index, stage.copy(mask = (it.toIntOrNull() ?: stage.mask).coerceIn(1, 15)))
                            }, Modifier.weight(1f))
                        }
                        Text("PWM پمپ مستقل از مرحله‌ها کنترل می‌شود؛ برای تغییر زنده از صفحه کنترل زنده استفاده کن.",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                        NumberInput("تعداد پالس (۰ = پیوسته)", stage.pulseCount.toString(), {
                            onChange(index, stage.copy(pulseCount = (it.toIntOrNull() ?: stage.pulseCount).coerceIn(0, 100000)))
                        })
                    }
                }
            }
        }
        OutlinedButton(onClick = onAdd, enabled = stages.size < 20, modifier = Modifier.fillMaxWidth()) {
            Text("افزودن مرحله")
        }
        Button(onClick = onSave, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) { Text("ذخیره روی گوشی") }
        Button(onClick = onUpload, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) { Text("ارسال برنامه به ESP32") }
        Button(onClick = onRun, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) { Text("اجرای همین برنامه") }
        Text(message, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ResistanceScreen(
    connected: Boolean,
    phoneModeEnabled: Boolean,
    busy: Boolean,
    done: Boolean,
    allOk: Boolean,
    activeInjector: Int,
    liveTenths: Int,
    passMask: Int,
    rows: List<UiResistance>,
    message: String,
    onRefresh: () -> Unit,
    onStart: () -> Unit,
    onCancel: () -> Unit
) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(13.dp)) {
        PageIntro("DIAGNOSTICS / ELECTRICAL", "تست مقاومت انژکتورها", "اندازه‌گیری مستقل چهار کانال و نمایش وضعیت هر انژکتور")
        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.28f))) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("تست مقاومت چهار انژکتور", style = MaterialTheme.typography.titleLarge)
                Text("روش نسخه ۵: اندازه‌گیری جداگانه هر کانال، بدون فعال‌کردن ریل مثبت انژکتورها.")
                Text("محدوده سالم: ۹ تا ۱۷ اهم", color = MaterialTheme.colorScheme.primary)
                Text("در زمان تست، رله ریل باید خاموش باشد و مدار ADC مطابق نقشه ۱۰۰ اهم / ۳٫۳ ولت بسته شده باشد.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
            }
        }
        if (busy) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("در حال اندازه‌گیری انژکتور " + activeInjector + " از ۴")
                    if (liveTenths == 65535) Text("مقدار زنده: مدار باز")
                    else Text("مقدار زنده: " + String.format(Locale.US, "%.1f Ω", liveTenths / 10.0))
                    LinearProgressIndicator(progress = { (activeInjector.coerceIn(0, 4) / 4f) }, modifier = Modifier.fillMaxWidth())
                    Button(onClick = onCancel, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) {
                        Text("لغو تست")
                    }
                }
            }
        }
        rows.forEach { row ->
            Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("انژکتور " + row.injector, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(row.ohms, style = MaterialTheme.typography.titleMedium)
                        Text(row.status, color = when (row.status) {
                            "سالم" -> MaterialTheme.colorScheme.primary
                            "تست نشده" -> MaterialTheme.colorScheme.secondary
                            else -> MaterialTheme.colorScheme.error
                        }, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        if (done) {
            Text(
                if (allOk) "هر چهار انژکتور سالم هستند."
                else "تست کامل شد؛ فقط کانال‌های تأییدشده مجاز به پالس‌گرفتن هستند.",
                color = if (allOk) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
            )
            Text("ماسک کانال‌های سالم: " + passMask, style = MaterialTheme.typography.bodySmall)
        }
        Button(
            onClick = onStart,
            enabled = connected && phoneModeEnabled && !busy,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp)
        ) { Text(if (done) "تکرار تست مقاومت" else "شروع تست مقاومت") }
        OutlinedButton(onClick = onRefresh, enabled = connected && phoneModeEnabled && !busy, modifier = Modifier.fillMaxWidth()) {
            Text("به‌روزرسانی نتایج")
        }
        if (!connected || !phoneModeEnabled) {
            Text("برای کنترل این بخش، ابتدا به INJECTOR-PRO وصل شو و Phone Mode را فعال کن.")
        }
        Text(message, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun DeviceScreen(
    connected: Boolean,
    phoneModeEnabled: Boolean,
    ip: String,
    onIp: (String) -> Unit,
    status: String,
    message: String,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onStop: () -> Unit
) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PageIntro("DEVICE / CONNECTION", "اتصال به دستگاه", "اتصال محلی برای کنترل و دریافت وضعیت ESP32")
        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.24f))) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("مراحل برقراری ارتباط", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text("۱. از تنظیمات Wi-Fi گوشی به شبکه INJECTOR-PRO وصل شو.")
                Text("۲. کلید OK دستگاه را ۱۰ ثانیه نگه دار تا Phone Mode فعال شود.")
                Text("۳. رمز روی OLED نمایش داده می‌شود؛ سپس بررسی اتصال را بزن.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        NumberInput("IP دستگاه", ip, onIp)
        Button(onClick = onConnect, modifier = Modifier.fillMaxWidth()) { Text("بررسی اتصال") }
        Text(if (!connected) "وضعیت شبکه: قطع" else if (phoneModeEnabled) "وضعیت: متصل و Phone Mode فعال" else "وضعیت: Wi-Fi متصل؛ Phone Mode هنوز فعال نیست")
        Card(Modifier.fillMaxWidth()) {
            Text(status, Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
        }
        Button(onClick = onStop, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error), shape = RoundedCornerShape(16.dp)) { Text("توقف فوری") }
        OutlinedButton(onClick = onDisconnect, modifier = Modifier.fillMaxWidth()) { Text("قطع Heartbeat") }
        Text(message, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun NumberInput(
    label: String,
    value: String,
    onValue: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val number = value.toDoubleOrNull() ?: 0.0
    val step = if (value.contains('.')) 0.1 else 1.0
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedButton(onClick = { onValue(if (step < 1.0) String.format(Locale.US, "%.1f", number - step) else (number - step).toInt().toString()) }, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) { Text("−") }
        OutlinedTextField(value = value, onValueChange = { new -> onValue(new.filter { it.isDigit() || it == '.' }) }, label = { Text(label) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
        OutlinedButton(onClick = { onValue(if (step < 1.0) String.format(Locale.US, "%.1f", number + step) else (number + step).toInt().toString()) }, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) { Text("+") }
    }
}

@Composable
private fun LiveControlScreen(
    connected: Boolean,
    phoneModeEnabled: Boolean,
    onApply: (Int, Int, Int, Int) -> Unit,
    message: String
) {
    var selected by remember { mutableStateOf("rpm") }
    var rpm by remember { mutableFloatStateOf(1500f) }
    var pulse by remember { mutableFloatStateOf(3000f) }
    var pump by remember { mutableFloatStateOf(50f) }
    var mask by remember { mutableIntStateOf(15) }
    val value = when (selected) { "rpm" -> rpm; "pulse" -> pulse; else -> pump }
    val low = when (selected) { "rpm" -> 300f; "pulse" -> 500f; else -> 0f }
    val high = when (selected) { "rpm" -> 6500f; "pulse" -> 20000f; else -> 100f }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(13.dp)) {
        PageIntro("LIVE CONTROL / SMART", "کنترل زنده", "تنظیم پارامترهای جاری در محدوده مجاز Firmware")
        Text("پارامتر را انتخاب کن و مقدار آن را با کنترل لمسی تغییر بده.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(selected == "rpm", { selected = "rpm" }, label = { Text("RPM") })
            FilterChip(selected == "pulse", { selected = "pulse" }, label = { Text("عرض پالس") })
            FilterChip(selected == "pump", { selected = "pump" }, label = { Text("پمپ") })
        }
        Text(when (selected) { "rpm" -> "RPM: " + rpm.toInt(); "pulse" -> "عرض پالس: " + pulse.toInt() + " µs"; else -> "پمپ: " + pump.toInt() + "%" }, style = MaterialTheme.typography.headlineSmall)
        Slider(value = value.coerceIn(low, high), onValueChange = { v ->
            when (selected) { "rpm" -> rpm = v; "pulse" -> pulse = v; else -> pump = v }
        }, valueRange = low..high)
        Text("انتخاب کانال‌ها")
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            (0..3).forEach { i -> FilterChip(selected = (mask and (1 shl i)) != 0, onClick = { mask = mask xor (1 shl i) }, label = { Text((i + 1).toString()) }) }
        }
        Button(onClick = { onApply(rpm.toInt(), pulse.toInt(), pump.toInt(), mask) }, enabled = connected && phoneModeEnabled && mask != 0, modifier = Modifier.fillMaxWidth()) { Text("اعمال پارامترها روی دستگاه") }
        if (!connected || !phoneModeEnabled) Text("برای کنترل زنده، دستگاه باید متصل و Phone Mode فعال باشد.")
        Text(message, style = MaterialTheme.typography.bodySmall)
        Text("این فرمان فقط هنگام اجرای مرحله پالس Smart پذیرفته می‌شود و قفل‌های خروجی Firmware را دور نمی‌زند.")
    }
}
