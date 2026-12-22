package com.hfrdy60.injectorpro

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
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
            primary = Color(0xFF56E0C0), onPrimary = Color(0xFF06251F),
            secondary = Color(0xFF8DAAFF), tertiary = Color(0xFFFFB86B),
            background = Color(0xFF0A1118), surface = Color(0xFF121D27),
            surfaceVariant = Color(0xFF1B2A36), error = Color(0xFFFF647C)
        )
        setContent { MaterialTheme(colorScheme = palette) { Surface(color = palette.background) { InjectorRoot() } } }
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
            connection.responseCode
        } catch (_: Exception) {
            // The ESP32 must stop outputs itself if heartbeats disappear.
        } finally {
            connection?.disconnect()
        }
    }

    fun uploadNormal(stages: List<UiStage>, slot: Int = 0, callback: (Boolean, String) -> Unit) {
        val values = linkedMapOf(
            "schema_version" to "2",
            "version" to "1",
            "program_id" to slot.coerceIn(0, 3).toString(),
            "stage_count" to stages.size.toString()
        )
        stages.forEachIndexed { index, stage ->
            val rpm = if (stage.type == 2) stage.rpm else 0
            val pulse = if (stage.type == 2) stage.pulseUs else 0
            val mask = if (stage.type == 2) stage.mask else 0
            val pump = if (stage.type == 3) 0 else stage.pumpPct
            values["stage" + index] =
                stage.type.toString() + "," + rpm + "," + pulse + "," +
                (stage.seconds * 1000) + "," + mask + "," + pump + "," + stage.pulseCount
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
            post("/api/pump", mapOf("pct" to pumpPct.coerceIn(0, 100).toString())) pump@ { pumpOk, pumpResponse ->
                if (id != sequenceId) {
                    post("/api/pump", mapOf("pct" to "0")) { _, _ -> }
                    return@pump
                }
                if (!pumpOk) {
                    callback(false, "PUMP_COMMAND_REJECTED: " + pumpResponse)
                    return@pump
                }
                val launch = Runnable {
                if (id == sequenceId) {
                    startMode(mode, params) { ok, response ->
                        if (id != sequenceId) {
                            stop { _, _ -> }
                        } else if (!ok) {
                            post("/api/pump", mapOf("pct" to "0")) { _, _ -> }
                        }
                        callback(ok && id == sequenceId, response)
                    }
                }
            }
            if (primeSeconds > 0) {
                onProgress("پمپ فعال شد؛ آماده‌سازی " + primeSeconds + " ثانیه‌ای در حال انجام است.")
                sequenceTask = sequenceExecutor.schedule(launch, primeSeconds.toLong(), TimeUnit.SECONDS)
                } else {
                    launch.run()
                }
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
    DisposableEffect(api) { onDispose { api.close() } }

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
        else -> "تست مقاومت انژکتورها"
    }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                TopAppBar(
                    title = { Text(pageTitle, style = MaterialTheme.typography.titleLarge) },
                    actions = {
                        if (connected) TextButton(onClick = {
                            api.stop { ok, response ->
                                message = if (ok) "توقف فوری تأیید شد." else "خطا در توقف: " + response
                            }
                        }) { Text("توقف فوری", color = MaterialTheme.colorScheme.error) }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
                )
            },
            bottomBar = {
                NavigationBar {
                    NavigationBarItem(selected = tab == 0, onClick = { tab = 0 }, icon = { Text("⌂") }, label = { Text("خانه") })
                    NavigationBarItem(selected = tab == 2, onClick = { tab = 2 }, icon = { Text("≡") }, label = { Text("برنامه‌ساز") })
                    NavigationBarItem(selected = tab == 3, onClick = { tab = 3 }, icon = { Text("⌁") }, label = { Text("دستگاه") })
                    NavigationBarItem(selected = tab == 4, onClick = { tab = 4 }, icon = { Text("◉") }, label = { Text("کنترل زنده") })
                    NavigationBarItem(selected = tab == 5, onClick = { tab = 5 }, icon = { Text("Ω") }, label = { Text("مقاومت") })
                }
            }
        ) { padding ->
            Box(Modifier.padding(padding)) {
            when (tab) {
                0 -> HomeScreen(
                    connected = connected,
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
private fun HomeScreen(connected: Boolean, message: String, onSelect: (Mode) -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(26.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("سامانه هوشمند سرویس انژکتور", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                        Text("کنترل و عیب‌یابی دقیق", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                    }
                    Surface(shape = RoundedCornerShape(50), color = if (connected) Color(0xFF123D35) else Color(0xFF40212A)) {
                        Text(if (connected) "● متصل" else "● آفلاین", modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            color = if (connected) Color(0xFF56E0C0) else Color(0xFFFF8495), style = MaterialTheme.typography.labelMedium)
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                Text(if (connected) "ارتباط Wi-Fi با دستگاه برقرار است." else "برای شروع، گوشی را به شبکه INJECTOR-PRO وصل کن.",
                    style = MaterialTheme.typography.bodyMedium)
                Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
            }
        }
        Text("عملیات دستگاه", style = MaterialTheme.typography.headlineSmall)
        Mode.entries.forEachIndexed { index, mode ->
            val symbol = when (mode) { Mode.NORMAL -> "✦"; Mode.MANUAL -> "⌁"; Mode.FLOW -> "◉"; Mode.LEAK -> "◌" }
            Card(onClick = { onSelect(mode) }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                        Text(symbol, modifier = Modifier.padding(horizontal = 17.dp, vertical = 13.dp),
                            style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.primary)
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(mode.title, style = MaterialTheme.typography.titleLarge)
                        Text(mode.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                    }
                    Text("‹", style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.primary)
                }
            }
        }
        Text("در حالت Smart، قطع ارتباط گوشی باید باعث خاموشی خروجی‌های دستگاه شود.",
            style = MaterialTheme.typography.bodySmall)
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
        Text(mode.description, style = MaterialTheme.typography.titleMedium)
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
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("مدیریت برنامه‌های شستشو", style = MaterialTheme.typography.titleLarge)
        Text("چهار حافظه مستقل برای ساخت و ذخیره برنامه‌های دلخواه؛ هر برنامه حداکثر ۲۰ مرحله.")
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            (0..3).forEach { slot ->
                FilterChip(selected = selectedSlot == slot, onClick = { onSlotChange(slot) }, label = { Text("برنامه " + (slot + 1)) })
            }
        }
        Text("الگوهای آماده")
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
                        NumberInput("PWM پمپ (%)", stage.pumpPct.toString(), {
                            onChange(index, stage.copy(pumpPct = (it.toIntOrNull() ?: stage.pumpPct).coerceIn(0, 100)))
                        })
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
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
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
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("۱. از تنظیمات Wi-Fi گوشی به شبکه INJECTOR-PRO وصل شو.")
        Text("۲. روی دستگاه کلید OK را ۱۰ ثانیه نگه دار تا Phone Mode فعال شود.")
        Text("۳. رمز روی OLED نمایش داده می‌شود؛ سپس «بررسی اتصال» را بزن.")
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
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("کنترل زنده", style = MaterialTheme.typography.titleLarge)
        Text("پارامتر را انتخاب کن و مقدار آن را با ولوم لمسی تغییر بده.")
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
