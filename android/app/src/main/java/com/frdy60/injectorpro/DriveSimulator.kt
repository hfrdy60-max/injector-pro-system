package com.hfrdy60.injectorpro

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

private enum class DriveMap(val title: String, val pulseFactor: Float, val rpmFactor: Float) {
    ECO("اقتصادی", 0.78f, 0.82f),
    NORMAL("عادی", 1.0f, 1.0f),
    SPORT("اسپرت", 1.18f, 1.12f)
}

@Composable
internal fun DriveSimulatorScreen(
    connected: Boolean,
    phoneModeEnabled: Boolean,
    message: String,
    onStart: (onResult: (Boolean) -> Unit) -> Unit,
    onLive: (Int, Int, Int, Int) -> Unit,
    onStop: () -> Unit
) {
    var running by remember { mutableStateOf(false) }
    var throttle by remember { mutableFloatStateOf(0f) }
    var brake by remember { mutableFloatStateOf(0f) }
    var gear by remember { mutableIntStateOf(1) }
    var speed by remember { mutableFloatStateOf(0f) }
    var rpm by remember { mutableIntStateOf(850) }
    var pulse by remember { mutableIntStateOf(1500) }
    var map by remember { mutableStateOf(DriveMap.NORMAL) }
    val latestLive by rememberUpdatedState(onLive)
    val latestThrottle by rememberUpdatedState(throttle)
    val latestBrake by rememberUpdatedState(brake)
    val latestGear by rememberUpdatedState(gear)
    val latestMap by rememberUpdatedState(map)

    LaunchedEffect(running) {
        while (running) {
            delay(1000)
            val t = latestThrottle.coerceIn(0f, 1f)
            val b = latestBrake.coerceIn(0f, 1f)
            val g = latestGear.coerceIn(1, 5)
            val newRpm = (850f + t * 5400f * latestMap.rpmFactor - b * 450f).toInt().coerceIn(850, 6500)
            val newPulse = (1100f + t * 6800f * latestMap.pulseFactor).toInt().coerceIn(500, 10000)
            rpm = newRpm
            pulse = newPulse
            speed = (speed + (t * (8f + g * 2.8f) - b * 15f - if (t < 0.02f) 1.2f else 0f)).coerceIn(0f, 240f)
            latestLive(newRpm, newPulse, 50, 15)
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("DRIVE SIMULATOR", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.ExtraBold, color = MaterialTheme.colorScheme.primary)
            Text("رانندگی آزاد و کنترل زنده چهار انژکتور", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f))) {
            Column(Modifier.fillMaxWidth().background(Color(0xFF0D1B27)).padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("🚗", style = MaterialTheme.typography.displayLarge)
                Text("جاده آزاد", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    GaugeValue("سرعت", speed.roundToInt().toString(), "km/h")
                    GaugeValue("دور موتور", rpm.toString(), "RPM")
                    GaugeValue("دنده", gear.toString(), "GEAR")
                }
                LinearProgressIndicator(progress = { (rpm / 6500f).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().height(8.dp), color = MaterialTheme.colorScheme.primary)
            }
        }
        Text("حالت رانندگی", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            DriveMap.values().forEach { option ->
                FilterChip(selected = map == option, onClick = { map = option }, label = { Text(option.title) }, modifier = Modifier.weight(1f))
            }
        }
        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("موتور چهار سیلندر خطی", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text("نمایش شماتیک پاشش انژکتورها", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    (1..4).forEach { index ->
                        Column(Modifier.weight(1f).background(Color(0xFF172A38), RoundedCornerShape(12.dp)).padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("INJ $index", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                            Text(if (running && throttle > 0.03f) "💧" else "·", style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.primary)
                            Text(if (running) "فعال" else "آماده", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("عرض پالس", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(String.format(Locale.US, "%.2f ms", pulse / 1000f), fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("فرمان ارسالی", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(if (running) "زنده / 1s" else "غیرفعال", fontWeight = FontWeight.Bold)
                }
            }
        }
        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("کنترل رانندگی", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text("گاز  " + (throttle * 100).roundToInt() + "٪")
                Slider(value = throttle, onValueChange = { throttle = it }, valueRange = 0f..1f, enabled = running)
                Text("ترمز  " + (brake * 100).roundToInt() + "٪")
                Slider(value = brake, onValueChange = { brake = it }, valueRange = 0f..1f, enabled = running)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("تعویض دنده", fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(onClick = { gear = max(1, gear - 1) }, enabled = running && gear > 1) { Text("−") }
                        Text(gear.toString(), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                        OutlinedButton(onClick = { gear = (gear + 1).coerceAtMost(5) }, enabled = running && gear < 5) { Text("+") }
                    }
                }
            }
        }
        if (!connected || !phoneModeEnabled) Text("برای اجرای رانندگی، به Wi-Fi دستگاه وصل شو و Phone Mode را فعال کن.", color = MaterialTheme.colorScheme.error)
        if (!running) {
            Button(onClick = { onStart { accepted -> running = accepted } }, enabled = connected && phoneModeEnabled, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp)) {
                Text("شروع رانندگی و اتصال به انژکتورها")
            }
        } else {
            Button(onClick = { running = false; throttle = 0f; brake = 0f; speed = 0f; onStop() }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error), shape = RoundedCornerShape(16.dp)) {
                Text("توقف فوری بازی و انژکتورها")
            }
        }
        Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("توجه: مقادیر RPM و پالس در این نسخه مدل شبیه‌سازی هستند. پالس واقعی فقط پس از پذیرش فرمان توسط Firmware و عبور از حفاظت‌های دستگاه اجرا می‌شود.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
    }
}

@Composable
private fun GaugeValue(label: String, value: String, unit: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = Color(0xFFB8C8D6))
        Text(value, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.ExtraBold, color = Color(0xFF55E6C2))
        Text(unit, style = MaterialTheme.typography.labelSmall, color = Color(0xFF8DAEFF))
    }
}
