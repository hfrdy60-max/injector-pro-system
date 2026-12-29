package com.hfrdy60.injectorpro

import android.os.Bundle
import android.content.ClipData
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.LayoutDirection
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
        setContent { MaterialTheme { InjectorRoot() } }
    }
}

private data class UiStage(
    val rpm: Int,
    val pulseUs: Int,
    val seconds: Int,
    val pumpPct: Int = 50,
    val mask: Int = 15,
    val type: Int = 2, // 1=pump-only, 2=injector pulse, 3=wait
    val pulseCount: Int = 0 // 0=continuous until stage duration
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
    return rpm.indices.map { UiStage(rpm[it], pulse[it], 20, pumpPct = 50, type = 2) }
}

private fun loadStages(context: android.content.Context): List<UiStage> {
    val raw = context.getSharedPreferences("injector_pro", 0).getString("normal_steps", null)
        ?: return defaultNormalStages()
    return try {
        val array = JSONArray(raw)
        if (array.length() !in 1..20) return defaultNormalStages()
        (0 until array.length()).map { i ->
            val item = array.getJSONObject(i)
            val type = item.optInt("type", 2).coerceIn(1, 3)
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

private fun saveStages(context: android.content.Context, stages: List<UiStage>) {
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
    context.getSharedPreferences("injector_pro", 0)
        .edit().putString("normal_steps", array.toString()).apply()
}



private fun loadProgramName(context: android.content.Context): String =
    context.getSharedPreferences("injector_pro", 0)
        .getString("normal_program_name", "برنامه معمولی") ?: "برنامه معمولی"

private fun saveProgramName(context: android.content.Context, name: String) {
    context.getSharedPreferences("injector_pro", 0)
        .edit().putString("normal_program_name", name.trim().take(40)).apply()
}

private data class ImportedProgram(val name: String, val stages: List<UiStage>)

private fun exportProgramJson(name: String, stages: List<UiStage>): String {
    val stageArray = JSONArray()
    stages.forEach { stage ->
        val item = JSONObject()
        item.put("type", when (stage.type) {
            1 -> "pump"
            3 -> "wait"
            else -> "injector"
        })
        item.put("duration_s", stage.seconds)
        item.put("pump_pct", if (stage.type == 3) 0 else stage.pumpPct)
        if (stage.type == 2) {
            item.put("rpm", stage.rpm)
            item.put("pulse_us", stage.pulseUs)
            item.put("mask", stage.mask)
            val injectors = JSONArray()
            (1..4).forEach { channel ->
                if ((stage.mask and (1 shl (channel - 1))) != 0) injectors.put(channel)
            }
            item.put("injectors", injectors)
            item.put("pulse_count", stage.pulseCount)
        }
        stageArray.put(item)
    }
    return JSONObject().apply {
        put("format", "injector-pro-program")
        put("schema_version", 1)
        put("name", name.trim().ifBlank { "برنامه شستشو" }.take(40))
        put("stage_count", stages.size)
        put("stages", stageArray)
    }.toString(2)
}

private fun parseProgramJson(raw: String): ImportedProgram {
    require(raw.isNotBlank()) { "فایل خالی است." }
    require(raw.length <= 256_000) { "حجم فایل بیش از حد مجاز است." }
    var source = raw.trim().removePrefix("\uFEFF").trim()
    if (source.startsWith("```")) {
        val firstLineEnd = source.indexOf('\n')
        require(firstLineEnd >= 0) { "قالب کد ناقص است." }
        source = source.substring(firstLineEnd + 1)
        val closingFence = source.lastIndexOf("```")
        if (closingFence >= 0) source = source.substring(0, closingFence).trim()
    }
    val resultName: String
    val array: JSONArray
    val legacyArray = source.startsWith("[")
    if (legacyArray) {
        resultName = "برنامه واردشده"
        array = JSONArray(source)
    } else {
        val root = JSONObject(source)
        val format = root.optString("format", "")
        require(format.isBlank() || format == "injector-pro-program") {
            "قالب فایل مربوط به برنامه INJECTOR PRO نیست."
        }
        val version = root.optInt("schema_version", root.optInt("version", 1))
        require(version == 1) { "نسخه قالب فایل پشتیبانی نمی‌شود: " + version }
        resultName = root.optString("name", "برنامه واردشده")
            .trim().ifBlank { "برنامه واردشده" }.take(40)
        array = root.optJSONArray("stages")
            ?: throw IllegalArgumentException("بخش stages در فایل پیدا نشد.")
    }

    require(array.length() in 1..20) { "تعداد مراحل باید بین ۱ تا ۲۰ باشد." }
    val parsed = (0 until array.length()).map { index ->
        val item = array.getJSONObject(index)
        val rawType = item.opt("type")
        val type = when (rawType) {
            is Number -> rawType.toInt()
            else -> when (rawType?.toString()?.lowercase(Locale.US)) {
                "pump", "pump_only" -> 1
                "injector", "pulse", "injector_pulse" -> 2
                "wait", "pause", "delay" -> 3
                else -> if (legacyArray) 2 else 0
            }
        }
        require(type in 1..3) { "نوع مرحله " + (index + 1) + " معتبر نیست." }

        val seconds = if (item.has("duration_s")) item.optInt("duration_s", -1)
                      else item.optInt("seconds", -1)
        require(seconds in 1..900) { "زمان مرحله " + (index + 1) + " باید ۱ تا ۹۰۰ ثانیه باشد." }

        val pump = if (item.has("pump_pct")) item.optInt("pump_pct", -1)
                   else item.optInt("pump", if (type == 3) 0 else 50)
        require(pump in 0..100) { "درصد پمپ مرحله " + (index + 1) + " باید ۰ تا ۱۰۰ باشد." }

        when (type) {
            1 -> UiStage(0, 0, seconds, pump, 0, 1, 0)
            3 -> UiStage(0, 0, seconds, 0, 0, 3, 0)
            else -> {
                val rpm = item.optInt("rpm", -1)
                val pulse = if (item.has("pulse_us")) item.optInt("pulse_us", -1)
                            else item.optInt("pulse", -1)
                var mask = item.optInt("mask", 15)
                val injectorArray = item.optJSONArray("injectors")
                if (injectorArray != null) {
                    mask = 0
                    for (n in 0 until injectorArray.length()) {
                        val channel = injectorArray.optInt(n, -1)
                        require(channel in 1..4) { "شماره انژکتور در مرحله " + (index + 1) + " باید ۱ تا ۴ باشد." }
                        mask = mask or (1 shl (channel - 1))
                    }
                }
                val pulseCount = item.optInt("pulse_count", 0)
                require(rpm in 300..6500) { "RPM مرحله " + (index + 1) + " باید ۳۰۰ تا ۶۵۰۰ باشد." }
                require(pulse in 500..20000) { "عرض پالس مرحله " + (index + 1) + " باید ۵۰۰ تا ۲۰۰۰۰ باشد." }
                require(mask in 1..15) { "حداقل یک انژکتور در مرحله " + (index + 1) + " باید انتخاب شود." }
                require(pulseCount in 0..100000) { "تعداد پالس مرحله " + (index + 1) + " معتبر نیست." }
                UiStage(rpm, pulse, seconds, pump, mask, 2, pulseCount)
            }
        }
    }
    return ImportedProgram(resultName, parsed)
}

private fun deviceErrorText(response: String): String {
    val jsonStart = response.indexOf('{')
    val error = if (jsonStart >= 0) {
        try { JSONObject(response.substring(jsonStart)).optString("error", "") }
        catch (_: Exception) { "" }
    } else ""
    val code = Regex("HTTP\\s+(\\d+)").find(response)?.groupValues?.getOrNull(1) ?: ""
    val detail = when (error) {
        "OUTPUTS_LOCKED" -> "قفل ایمنی خروجی‌های دستگاه فعال است. اپلیکیشن نمی‌تواند این قفل را دور بزند؛ تأیید سخت‌افزار، توقف اضطراری، مقاومت‌سنجی و کالیبراسیون باید در Firmware به‌صورت واقعی بررسی شوند."
        "PHONE_MODE_NOT_ACTIVE" -> "Phone Mode روی دستگاه فعال نیست. کلید OK را ۱۰ ثانیه نگه دار و دوباره وضعیت اتصال را بررسی کن."
        "AUTH_REQUIRED" -> "نشست امنیتی منقضی یا ایجاد نشده است. اتصال را دوباره جفت‌سازی کن."
        "HEARTBEAT_REQUIRED" -> "Heartbeat معتبر نیست. اتصال را دوباره بررسی کن."
        "MODE_INVALID" -> "حالت انتخابی با Firmware سازگار نیست."
        "NVS_WRITE_FAILED" -> "ذخیره‌سازی در حافظه ESP32 ناموفق بود."
        "PHONE_MODE_OR_HEARTBEAT_REQUIRED" -> "حالت تلفن یا Heartbeat معتبر نیست. اتصال را دوباره بررسی کن."
        "PHONE_TIMEOUT" -> "Heartbeat قطع شده است؛ برای ایمنی اجرای دستگاه متوقف شده است."
        "DEVICE_BUSY" -> "دستگاه در حال اجرای برنامه دیگری است. ابتدا آن را متوقف کن."
        "PROGRAM_HEADER" -> "سرآیند برنامه یا تعداد مراحل نامعتبر است."
        "STAGE_PARSE" -> "ساختار یکی از مراحل با قالب مورد انتظار Firmware سازگار نیست."
        "SCHEMA_VERSION" -> "نسخه قالب برنامه با Firmware سازگار نیست."
        "STAGE_COUNT" -> "تعداد مراحل برنامه معتبر نیست."
        "STAGE_DURATION" -> "مدت یکی از مراحل خارج از محدوده مجاز Firmware است."
        "PROGRAM_DURATION" -> "مدت کل برنامه از حد مجاز Firmware بیشتر است."
        "PUMP_PWM" -> "درصد پمپ خارج از محدوده مجاز است."
        "PUMP_STAGE_FORMAT" -> "پارامترهای مرحله پمپ با قالب Firmware سازگار نیست."
        "RPM_RANGE" -> "مقدار RPM یکی از مراحل معتبر نیست."
        "PULSE_RANGE" -> "عرض پالس یکی از مراحل معتبر نیست."
        "INJECTOR_MASK" -> "انتخاب انژکتورها در یکی از مراحل معتبر نیست."
        "PULSE_COUNT" -> "تعداد پالس یکی از مراحل معتبر نیست."
        "PULSE_COUNT_EXCEEDS_STAGE_TIME" -> "تعداد پالس انتخابی در زمان آن مرحله قابل اجرا نیست."
        "WAIT_STAGE_FORMAT" -> "پارامترهای مرحله مکث باید کاملاً صفر باشند."
        "NVS_WRITE" -> "ذخیره برنامه در حافظه داخلی ESP32 ناموفق بود."
        "UNKNOWN_MODE" -> "حالت انتخابی توسط Firmware پشتیبانی نمی‌شود."
        else -> if (error.isNotBlank()) "خطای Firmware: " + error else response
    }
    return (if (code.isNotBlank()) "HTTP " + code + " • " else "") + detail
}

private fun parseHealth(response: String): JSONObject? {
    val start = response.indexOf('{')
    if (start < 0) return null
    return try { JSONObject(response.substring(start)) } catch (_: Exception) { null }
}

private class InjectorApi {
    private val io = Executors.newSingleThreadExecutor()
    private val heartbeatExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile var baseUrl: String = "http://192.168.4.1"
    private var heartbeatTask: ScheduledFuture<*>? = null
    @Volatile private var sessionToken: String? = null

    fun clearSession() {
        sessionToken = null
        stopHeartbeat()
    }

    fun ensurePaired(callback: (Boolean, String) -> Unit) {
        if (!sessionToken.isNullOrBlank()) {
            callback(true, "نشست امنیتی فعال است.")
            return
        }
        request("POST", "/api/pair", emptyMap(), false) { ok, response ->
            val json = parseHealth(response)
            val token = if (ok) json?.optString("token", "")?.trim().orEmpty() else ""
            if (token.isNotBlank()) {
                sessionToken = token
                callback(true, "جفت‌سازی دستگاه انجام شد.")
            } else {
                sessionToken = null
                callback(false, deviceErrorText(response))
            }
        }
    }

    fun get(path: String, callback: (Boolean, String) -> Unit) =
        request("GET", path, emptyMap(), callback = callback)

    fun post(path: String, values: Map<String, String>, callback: (Boolean, String) -> Unit) =
        request("POST", path, values, callback = callback)

    private fun request(
        method: String,
        path: String,
        values: Map<String, String>,
        includeToken: Boolean = true,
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
                    if (includeToken && path != "/api/stop") {
                        sessionToken?.takeIf { it.isNotBlank() }?.let {
                            setRequestProperty("X-Token", it)
                        }
                    }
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
                if (code == 401) sessionToken = null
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

    fun startHeartbeat() {
        if (heartbeatTask != null || sessionToken.isNullOrBlank()) return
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
                sessionToken?.takeIf { it.isNotBlank() }?.let { setRequestProperty("X-Token", it) }
                outputStream.use { it.write(ByteArray(0)) }
            }
            val code = connection.responseCode
            if (code == 401) {
                sessionToken = null
                stopHeartbeat()
            }
        } catch (_: Exception) {
            // The ESP32 must stop outputs itself if heartbeats disappear.
        } finally {
            connection?.disconnect()
        }
    }

    fun uploadNormal(stages: List<UiStage>, callback: (Boolean, String) -> Unit) {
        if (stages.any { it.type == 1 }) {
            callback(false, "این Firmware مرحله مستقل «فقط پمپ» را در قالب برنامه پشتیبانی نمی‌کند. برای جلوگیری از تبدیل بی‌صدای برنامه، ارسال متوقف شد.")
            return
        }
        if (stages.map { it.pumpPct }.distinct().size > 1) {
            callback(false, "این Firmware درصد پمپ جداگانه برای هر مرحله را ذخیره نمی‌کند. همه مراحل باید درصد پمپ یکسان داشته باشند.")
            return
        }
        val values = linkedMapOf(
            "schema_version" to "3",
            "version" to "1",
            "program_id" to "0",
            "stage_count" to stages.size.toString()
        )
        stages.forEachIndexed { index, stage ->
            val isInject = stage.type == 2
            val type = if (isInject) 2 else 3
            val rpm = if (isInject) stage.rpm else 0
            val pulse = if (isInject) stage.pulseUs else 0
            val mask = if (isInject) stage.mask else 0
            val count = if (isInject) stage.pulseCount else 0
            values["stage" + index] =
                type.toString() + "," + rpm + "," + pulse + "," +
                (stage.seconds * 1000) + "," + mask + "," + count
        }
        post("/api/program", values, callback)
    }

    fun startMode(mode: Mode, params: Map<String, String>, callback: (Boolean, String) -> Unit) {
        if (sessionToken.isNullOrBlank()) {
            callback(false, "نشست امنیتی ایجاد نشده است؛ ابتدا دستگاه را جفت‌سازی کن.")
            return
        }
        post("/api/heartbeat", emptyMap()) { hbOk, hbMessage ->
            if (!hbOk) callback(false, hbMessage)
            else post("/api/start", params + ("mode" to mode.key)) { startOk, startMessage ->
                val pumpValue = params["pump_pct"] ?: params["pump_pwm"]
                if (!startOk || pumpValue == null) {
                    callback(startOk, startMessage)
                } else {
                    post("/api/pump", mapOf("pct" to pumpValue)) { pumpOk, pumpMessage ->
                        if (pumpOk) callback(true, startMessage + " پمپ: " + pumpValue + "%")
                        else {
                            stop { _, _ -> }
                            callback(false, "شروع پذیرفته شد اما تنظیم پمپ ناموفق بود؛ فرمان توقف اضطراری ارسال شد. " + deviceErrorText(pumpMessage))
                        }
                    }
                }
            }
        }
    }

    fun stop(callback: (Boolean, String) -> Unit) {
        // STOP is an emergency command; keep the normal heartbeat session alive afterward.
        post("/api/stop", emptyMap(), callback)
    }

    fun close() {
        clearSession()
        io.shutdownNow()
        heartbeatExecutor.shutdownNow()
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

    val normalStages = remember {
        mutableStateListOf<UiStage>().apply { addAll(loadStages(context)) }
    }
    var programName by remember { mutableStateOf(loadProgramName(context)) }

    var manualRpm by remember { mutableStateOf("1500") }
    var manualPulse by remember { mutableStateOf("3000") }
    var manualSeconds by remember { mutableStateOf("60") }
    var manualPump by remember { mutableStateOf("50") }
    val flowVolumes = remember { mutableStateListOf("0.0", "0.0", "0.0", "0.0") }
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

    val pageTitle = when (tab) {
        0 -> "INJECTOR PRO"
        1 -> selectedMode.title
        2 -> "برنامه‌ساز"
        else -> "اتصال دستگاه"
    }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Scaffold(
            topBar = { TopAppBar(title = { Text(pageTitle) }) },
            bottomBar = {
                NavigationBar {
                    NavigationBarItem(selected = tab == 0, onClick = { tab = 0 }, icon = { Text("⌂") }, label = { Text("خانه") })
                    NavigationBarItem(selected = tab == 2, onClick = { tab = 2 }, icon = { Text("≡") }, label = { Text("برنامه‌ساز") })
                    NavigationBarItem(selected = tab == 3, onClick = { tab = 3 }, icon = { Text("⌁") }, label = { Text("دستگاه") })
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
                    leakP1 = leakP1, onLeakP1 = { leakP1 = it; leakCompleted = false },
                    leakP2 = leakP2, onLeakP2 = { leakP2 = it },
                    leakTimer = leakTimer,
                    leakCompleted = leakCompleted,
                    leakRemaining = leakRemaining,
                    onStartLeakTimer = {
                        if (!connected || !phoneModeEnabled) {
                            message = "ابتدا OK را ۱۰ ثانیه روی دستگاه نگه دار و سپس اتصال را دوباره بررسی کن."
                        } else {
                            api.startMode(Mode.LEAK, emptyMap()) { ok, response ->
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
                        } else {
                            // Always re-read device state immediately before a run. UI state can be stale.
                            api.get("/api/health") { healthOk, healthResponse ->
                                val health = if (healthOk) parseHealth(healthResponse) else null
                                if (!healthOk || health == null) {
                                    connected = false
                                    phoneModeEnabled = false
                                    api.stopHeartbeat()
                                    message = "بررسی آمادگی دستگاه ناموفق بود: " + deviceErrorText(healthResponse)
                                } else {
                                    val smart = health.optBoolean("phone_mode", false)
                                    val outputsReady = health.optBoolean("outputs_ready", false)
                                    phoneModeEnabled = smart
                                    healthText = healthResponse
                                    if (!smart) {
                                        api.clearSession()
                                        message = "Phone Mode فعال نیست. کلید OK را ۱۰ ثانیه نگه دار و دوباره بررسی اتصال را بزن."
                                    } else if (mode != Mode.LEAK && !outputsReady) {
                                        val fault = health.optString("fault", "NONE")
                                        api.startHeartbeat()
                                        message = "فرمان اجرا عمداً ارسال نشد؛ خروجی‌های دستگاه قفل ایمنی هستند (outputs_ready=false، fault=" + fault + "). این قفل از Firmware می‌آید و نباید از داخل اپ دور زده شود."
                                    } else {
                                        api.ensurePaired { pairOk, pairMessage ->
                                            if (!pairOk) {
                                                message = "جفت‌سازی امنیتی ناموفق بود: " + pairMessage
                                            } else {
                                                api.startHeartbeat()
                                                if (mode == Mode.NORMAL) {
                                                    api.uploadNormal(normalStages) { uploadOk, uploadResponse ->
                                                        if (uploadOk) {
                                                            api.startMode(mode, params + ("pump_pct" to normalStages.firstOrNull()?.pumpPct.toString())) { startOk, startResponse ->
                                                                message = if (startOk) "برنامه ذخیره شد و فرمان شروع پذیرفته شد. " + startResponse
                                                                          else "برنامه ذخیره شد، اما شروع رد شد: " + deviceErrorText(startResponse)
                                                            }
                                                        } else {
                                                            message = "ارسال/ذخیره برنامه ناموفق بود: " + deviceErrorText(uploadResponse)
                                                        }
                                                    }
                                                } else {
                                                    api.startMode(mode, params) { startOk, startResponse ->
                                                        message = if (startOk) "فرمان شروع پذیرفته شد. " + startResponse
                                                                  else "شروع رد شد: " + deviceErrorText(startResponse)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    },
                    onBack = { tab = 0 }
                )
                2 -> ProgramEditor(
                    stages = normalStages,
                    programName = programName,
                    onProgramName = { programName = it.take(40) },
                    onChange = { index, updated -> normalStages[index] = updated },
                    onAdd = { if (normalStages.size < 20) normalStages.add(UiStage(1200, 3000, 20)) },
                    onRemove = { index -> if (normalStages.size > 1) normalStages.removeAt(index) },
                    onMove = { index, direction ->
                        val next = index + direction
                        if (next in normalStages.indices) {
                            val item = normalStages.removeAt(index)
                            normalStages.add(next, item)
                        }
                    },
                    onSave = {
                        saveStages(context, normalStages)
                        saveProgramName(context, programName)
                        message = "برنامه «" + programName + "» روی گوشی ذخیره شد."
                    },
                    onImportJson = { raw ->
                        try {
                            val imported = parseProgramJson(raw)
                            normalStages.clear()
                            normalStages.addAll(imported.stages)
                            programName = imported.name
                            message = "برنامه وارد شد. برای نگهداری، «ذخیره روی گوشی» را بزن."
                        } catch (e: Exception) {
                            message = "فایل/کد قابل‌خواندن نیست: " + (e.message ?: "ساختار نامعتبر")
                        }
                    },
                    onUpload = {
                        if (!connected) message = "ابتدا دستگاه را متصل کن."
                        else if (!phoneModeEnabled) message = "ابتدا Phone Mode را با نگه‌داشتن OK به مدت ۱۰ ثانیه فعال کن."
                        else api.ensurePaired { pairOk, pairMessage ->
                            if (!pairOk) message = "جفت‌سازی امنیتی ناموفق بود: " + pairMessage
                            else {
                                api.startHeartbeat()
                                api.uploadNormal(normalStages) { ok, response ->
                                    message = if (ok) "برنامه به ESP32 ارسال و ذخیره شد. " + response
                                              else "ارسال ناموفق بود: " + deviceErrorText(response)
                                }
                            }
                        }
                    },
                    message = message
                )
                else -> DeviceScreen(
                    connected = connected,
                    phoneModeEnabled = phoneModeEnabled,
                    ip = deviceIp,
                    onIp = { deviceIp = it },
                    status = healthText,
                    message = message,
                    onConnect = {
                        api.clearSession()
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
                            phoneModeEnabled = smartEnabled
                            healthText = response
                            message = when {
                                !ok -> response
                                smartEnabled -> "دستگاه شناسایی شد؛ Phone Mode فعال است."
                                else -> "دستگاه شناسایی شد؛ OK را ۱۰ ثانیه روی دستگاه نگه دار و دوباره بررسی اتصال را بزن."
                            }
                            if (smartEnabled) {
                                api.clearSession()
                                api.ensurePaired { pairOk, pairMessage ->
                                    if (pairOk) {
                                        api.startHeartbeat()
                                        message = "دستگاه شناسایی و نشست امنیتی برقرار شد."
                                    } else {
                                        message = "دستگاه شناسایی شد، اما جفت‌سازی ناموفق بود: " + pairMessage
                                    }
                                }
                            } else api.clearSession()
                        }
                    },
                    onDisconnect = {
                        api.clearSession()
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
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text("وضعیت اتصال", style = MaterialTheme.typography.titleMedium)
                Text(if (connected) "متصل به دستگاه" else "بدون اتصال")
                Text(message, style = MaterialTheme.typography.bodySmall)
            }
        }
        Text("انتخاب قابلیت", style = MaterialTheme.typography.titleLarge)
        Mode.entries.forEach { mode ->
            Card(onClick = { onSelect(mode) }, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text(mode.title, style = MaterialTheme.typography.titleLarge)
                    Text(mode.description, style = MaterialTheme.typography.bodyMedium)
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
                Text("پروفایل اولیه: فاز آماده‌سازی ۱۰ ثانیه + ۱۲ مرحله شستشو، هر مرحله ۲۰ ثانیه.")
                Text("دور و عرض پالس هر مرحله از منوی «برنامه‌ساز» قابل تغییر است.")
                Button(onClick = { onStart(mode, emptyMap()) }, modifier = Modifier.fillMaxWidth()) {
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
                        "pump_pwm" to manualPump,
                        "mask" to "15"
                    ))
                }, modifier = Modifier.fillMaxWidth()) { Text("شروع حالت دستی") }
            }
            Mode.FLOW -> {
                Text("پروفایل مرجع نسخه ۵:")
                Text("۲۰۰۰/۳۰۰۰، ۳۰۰۰/۵۰۰۰، ۴۰۰۰/۷۰۰۰، ۵۰۰۰/۹۰۰۰ و ۶۰۰۰/۱۰۰۰۰ (RPM/µs)")
                Text("هر پله ۳ ثانیه؛ چرخه ۱۵ ثانیه‌ای چهار بار تکرار می‌شود. زمان کل: ۶۰ ثانیه.")
                Button(onClick = {
                    onStart(mode, emptyMap())
                }, modifier = Modifier.fillMaxWidth()) { Text("شروع آزمون دبی ۶۰ ثانیه‌ای") }
                Text("پس از پایان آزمون، حجم جمع‌شده هر انژکتور را بر حسب mL وارد کن.")
                flowVolumes.forEachIndexed { index, value ->
                    NumberInput("حجم انژکتور " + (index + 1) + " (mL)", value, { flowVolumes[index] = it }, decimal = true)
                }
                if (flowSpread != null) {
                    Text("اختلاف بیشینه تا کمینه نسبت به میانگین: " +
                        String.format(Locale.US, "%.1f", flowSpread) + "٪")
                    Button(onClick = {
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
                NumberInput("قرائت اول گیج (bar)", leakP1, onLeakP1, decimal = true)
                Button(onClick = onStartLeakTimer, enabled = !leakTimer, modifier = Modifier.fillMaxWidth()) {
                    Text(if (leakTimer) "در حال انتظار..." else "ثبت قرائت اول و شروع ۶۰ ثانیه")
                }
                if (leakTimer) Text("زمان باقی‌مانده: " + leakRemaining + " ثانیه؛ خروجی‌ها خاموش هستند.")
                NumberInput("قرائت دوم گیج (bar)", leakP2, onLeakP2, decimal = true)
                val p1 = leakP1.toDoubleOrNull()
                val p2 = leakP2.toDoubleOrNull()
                if (!leakTimer && p1 != null && p2 != null) {
                    val drop = (p1 - p2).coerceAtLeast(0.0)
                    Text("افت ثبت‌شده: " + String.format(Locale.US, "%.2f", drop) + " bar")
                    Text("این نسخه افت را گزارش می‌کند؛ حد قبولی باید با مشخصات دستگاه تعیین شود.")
                    Button(
                        onClick = {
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
    programName: String,
    onProgramName: (String) -> Unit,
    onChange: (Int, UiStage) -> Unit,
    onAdd: () -> Unit,
    onRemove: (Int) -> Unit,
    onMove: (Int, Int) -> Unit,
    onSave: () -> Unit,
    onImportJson: (String) -> Unit,
    onUpload: () -> Unit,
    message: String
) {
    val context = LocalContext.current
    var expandedStage by remember { mutableIntStateOf(0) }
    var showCodeDialog by remember { mutableStateOf(false) }
    var codeDraft by remember { mutableStateOf("") }
    var localMessage by remember { mutableStateOf("") }

    val createFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            try {
                val fileContent = exportProgramJson(programName, stages)
                val output = context.contentResolver.openOutputStream(uri)
                    ?: throw IllegalStateException("امکان نوشتن فایل وجود ندارد.")
                output.bufferedWriter(Charsets.UTF_8).use { it.write(fileContent) }
                localMessage = "فایل برنامه با موفقیت ذخیره شد."
            } catch (e: Exception) {
                localMessage = "ذخیره فایل ناموفق بود: " + (e.message ?: "خطای فایل")
            }
        }
    }

    val openFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                val input = context.contentResolver.openInputStream(uri)
                    ?: throw IllegalStateException("فایل قابل‌خواندن نیست.")
                val fileContent = input.bufferedReader(Charsets.UTF_8).use { it.readText() }
                onImportJson(fileContent)
                localMessage = ""
            } catch (e: Exception) {
                localMessage = "بازکردن فایل ناموفق بود: " + (e.message ?: "خطای فایل")
            }
        }
    }

    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
    val exportedCode = exportProgramJson(programName, stages)

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("برنامه‌ساز شستشو", style = MaterialTheme.typography.titleLarge)
        Text(
            "هر مرحله را باز کن و فقط پارامترهای همان مرحله را تغییر بده. حداکثر ۲۰ مرحله.",
            style = MaterialTheme.typography.bodySmall
        )

        OutlinedTextField(
            value = programName,
            onValueChange = onProgramName,
            label = { Text("نام برنامه") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("ورود و خروج برنامه", style = MaterialTheme.typography.titleSmall)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = { openFileLauncher.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) },
                        modifier = Modifier.weight(1f)
                    ) { Text("بازکردن فایل") }
                    OutlinedButton(
                        onClick = {
                            codeDraft = ""
                            showCodeDialog = true
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text("واردکردن کد") }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        onClick = {
                            val fileName = programName
                                .filter { it.isLetterOrDigit() || it == '-' || it == '_' }
                                .take(32).ifBlank { "injector-pro-program" } + ".ipro.json"
                            createFileLauncher.launch(fileName)
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text("ذخیره فایل") }
                    OutlinedButton(
                        onClick = {
                            clipboard.setPrimaryClip(ClipData.newPlainText("INJECTOR PRO program", exportedCode))
                            localMessage = "کد JSON کپی شد."
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text("کپی کد") }
                }
                Text(
                    "قالب فایل: JSON با پسوند .ipro.json؛ فایل را می‌توان از حافظه گوشی باز کرد.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("مراحل برنامه", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Text(stages.size.toString() + " از ۲۰", style = MaterialTheme.typography.bodySmall)
        }

        stages.forEachIndexed { index, stage ->
            val summary = when (stage.type) {
                1 -> "پمپ تنها • " + stage.seconds + " ثانیه • PWM " + stage.pumpPct + "%"
                3 -> "مکث • " + stage.seconds + " ثانیه"
                else -> stage.rpm.toString() + " RPM • " + stage.pulseUs + " µs • " + stage.seconds + " ثانیه"
            }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(
                            Modifier.weight(1f).clickable {
                                expandedStage = if (expandedStage == index) -1 else index
                            }
                        ) {
                            Text("مرحله " + (index + 1), style = MaterialTheme.typography.titleMedium)
                            Text(summary, style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton(onClick = {
                            if (index > 0) {
                                onMove(index, -1)
                                expandedStage = index - 1
                            }
                        }, enabled = index > 0) { Text("بالا") }
                        TextButton(onClick = {
                            if (index < stages.lastIndex) {
                                onMove(index, 1)
                                expandedStage = index + 1
                            }
                        }, enabled = index < stages.lastIndex) { Text("پایین") }
                        TextButton(onClick = {
                            onRemove(index)
                            expandedStage = if (stages.size <= 1) 0 else (index - 1).coerceAtLeast(0)
                        }, enabled = stages.size > 1) { Text("حذف") }
                    }

                    if (expandedStage == index) {
                        Text("نوع مرحله", style = MaterialTheme.typography.labelLarge)
                        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            FilterChip(
                                selected = stage.type == 1,
                                onClick = { onChange(index, stage.copy(type = 1, rpm = 0, pulseUs = 0, mask = 0, pulseCount = 0)) },
                                label = { Text("پمپ") }
                            )
                            FilterChip(
                                selected = stage.type == 2,
                                onClick = {
                                    onChange(index, stage.copy(
                                        type = 2,
                                        rpm = stage.rpm.takeIf { it in 300..6500 } ?: 1200,
                                        pulseUs = stage.pulseUs.takeIf { it in 500..20000 } ?: 3000,
                                        mask = stage.mask.takeIf { it in 1..15 } ?: 15
                                    ))
                                },
                                label = { Text("پالس") }
                            )
                            FilterChip(
                                selected = stage.type == 3,
                                onClick = { onChange(index, stage.copy(type = 3, rpm = 0, pulseUs = 0, mask = 0, pumpPct = 0, pulseCount = 0)) },
                                label = { Text("مکث") }
                            )
                        }

                        NumberInput("مدت مرحله (ثانیه)", stage.seconds.toString(), {
                            onChange(index, stage.copy(seconds = (it.toIntOrNull() ?: stage.seconds).coerceIn(1, 900)))
                        })

                        if (stage.type == 1) {
                            NumberInput("توان پمپ (درصد)", stage.pumpPct.toString(), {
                                onChange(index, stage.copy(pumpPct = (it.toIntOrNull() ?: stage.pumpPct).coerceIn(0, 100)))
                            })
                        } else if (stage.type == 2) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                NumberInput("دور موتور (RPM)", stage.rpm.toString(), {
                                    onChange(index, stage.copy(rpm = (it.toIntOrNull() ?: stage.rpm).coerceIn(300, 6500)))
                                }, Modifier.weight(1f))
                                NumberInput("عرض پالس (µs)", stage.pulseUs.toString(), {
                                    onChange(index, stage.copy(pulseUs = (it.toIntOrNull() ?: stage.pulseUs).coerceIn(500, 20000)))
                                }, Modifier.weight(1f))
                            }
                            NumberInput("توان پمپ (درصد)", stage.pumpPct.toString(), {
                                onChange(index, stage.copy(pumpPct = (it.toIntOrNull() ?: stage.pumpPct).coerceIn(0, 100)))
                            })
                            Text("انژکتورهای فعال", style = MaterialTheme.typography.labelLarge)
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceEvenly,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                (1..4).forEach { channel ->
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Checkbox(
                                            checked = (stage.mask and (1 shl (channel - 1))) != 0,
                                            onCheckedChange = { checked ->
                                                val bit = 1 shl (channel - 1)
                                                val nextMask = if (checked) stage.mask or bit else stage.mask and bit.inv()
                                                if (nextMask != 0) onChange(index, stage.copy(mask = nextMask))
                                            },
                                            modifier = Modifier.size(36.dp)
                                        )
                                        Text(channel.toString(), style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                            NumberInput("تعداد پالس (۰ = پیوسته)", stage.pulseCount.toString(), {
                                onChange(index, stage.copy(pulseCount = (it.toIntOrNull() ?: stage.pulseCount).coerceIn(0, 100000)))
                            })
                        }
                    }
                }
            }
        }

        OutlinedButton(
            onClick = {
                onAdd()
                expandedStage = stages.size
            },
            enabled = stages.size < 20,
            modifier = Modifier.fillMaxWidth()
        ) { Text("افزودن مرحله جدید") }

        Button(onClick = onSave, modifier = Modifier.fillMaxWidth()) { Text("ذخیره در اپلیکیشن") }
        Button(onClick = onUpload, modifier = Modifier.fillMaxWidth()) { Text("ارسال برنامه به ESP32") }

        if (localMessage.isNotBlank()) Text(localMessage, style = MaterialTheme.typography.bodySmall)
        if (message.isNotBlank()) {
            Card(Modifier.fillMaxWidth()) {
                Text(message, Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    if (showCodeDialog) {
        AlertDialog(
            onDismissRequest = { showCodeDialog = false },
            title = { Text("واردکردن کد برنامه") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            codeDraft = if (clipboard.hasPrimaryClip()) {
                                clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString() ?: ""
                            } else ""
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("چسباندن از حافظه") }
                    OutlinedTextField(
                        value = codeDraft,
                        onValueChange = { codeDraft = it },
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 7,
                        maxLines = 12,
                        label = { Text("کد JSON برنامه") },
                        textStyle = TextStyle(
                            fontFamily = FontFamily.Monospace,
                            textDirection = TextDirection.Ltr,
                            textAlign = TextAlign.Start
                        )
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onImportJson(codeDraft)
                    showCodeDialog = false
                }) { Text("بارگذاری برنامه") }
            },
            dismissButton = {
                TextButton(onClick = { showCodeDialog = false }) { Text("انصراف") }
            }
        )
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
        Button(onClick = onStop, modifier = Modifier.fillMaxWidth()) { Text("توقف فوری") }
        OutlinedButton(onClick = onDisconnect, modifier = Modifier.fillMaxWidth()) { Text("قطع Heartbeat") }
        Text(message, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun NumberInput(
    label: String,
    value: String,
    onValue: (String) -> Unit,
    modifier: Modifier = Modifier,
    decimal: Boolean = false
) {
    OutlinedTextField(
        value = value,
        onValueChange = { new ->
            val digitNormalized = new.map { char ->
                when (char) {
                    '۰' -> '0'; '۱' -> '1'; '۲' -> '2'; '۳' -> '3'; '۴' -> '4'
                    '۵' -> '5'; '۶' -> '6'; '۷' -> '7'; '۸' -> '8'; '۹' -> '9'
                    '٠' -> '0'; '١' -> '1'; '٢' -> '2'; '٣' -> '3'; '٤' -> '4'
                    '٥' -> '5'; '٦' -> '6'; '٧' -> '7'; '٨' -> '8'; '٩' -> '9'
                    else -> char
                }
            }.joinToString("")
            val filtered = digitNormalized.filter { it in '0'..'9' || (decimal && it == '.') }
            val normalized = if (decimal) {
                val firstDot = filtered.indexOf('.')
                if (firstDot < 0) filtered else {
                    filtered.substring(0, firstDot + 1) +
                        filtered.substring(firstDot + 1).replace(".", "")
                }
            } else filtered
            onValue(normalized)
        },
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            keyboardType = if (decimal) KeyboardType.Decimal else KeyboardType.Number
        ),
        textStyle = TextStyle(
            textDirection = TextDirection.Ltr,
            textAlign = TextAlign.Start
        ),
        modifier = modifier.fillMaxWidth()
    )
}
