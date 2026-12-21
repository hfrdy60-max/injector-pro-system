/*
 * INJECTOR PRO - Four-key UI, V5-derived modes and Android Wi-Fi control
 * Target: ESP32 DevKit V1, Arduino-ESP32 Core 3.3.x
 * Display: confirmed SSD1306, 128x64 I2C; address 0x3C remains to be scanned.
 *
 * IMPORTANT:
 * The power stage is deliberately locked by default. Confirm the final
 * MOSFET driver polarity, pin map, emergency-stop hardware, injector
 * resistance circuit and pump calibration before enabling real outputs.
 */
#include <Arduino.h>
#include <math.h>
#include <Wire.h>
#include <WiFi.h>
#include <WebServer.h>
#include <Preferences.h>
#include "esp_timer.h"
#include "esp_system.h"
#include "driver/gpio.h"
#include <Adafruit_GFX.h>
#include <Adafruit_SSD1306.h>

// ------------------------ HARDWARE CONFIG ------------------------
#define INJPRO_ENABLE_OUTPUTS             0
#define INJPRO_PINMAP_CONFIRMED           0
#define INJPRO_ESTOP_HARDWARE_CONFIRMED   0
#define INJPRO_RESISTANCE_CHECK_CONFIRMED 0
#define INJPRO_PUMP_CALIBRATION_CONFIRMED  0

static constexpr uint8_t PIN_SDA = 21;
static constexpr uint8_t PIN_SCL = 22;
static constexpr uint8_t PIN_NEXT = 18;
static constexpr uint8_t PIN_PREV = 19;
static constexpr uint8_t PIN_OK = 4;
static constexpr uint8_t PIN_BACK = 33;

static constexpr uint8_t INJ_PINS[4] = {25, 26, 27, 14};
static constexpr uint8_t PIN_PUMP = 32;
static constexpr uint8_t PIN_RAIL = 15;
static constexpr uint8_t TEST_PINS[] = {25, 26, 27, 14, 32};
static constexpr uint8_t TEST_PIN_COUNT = sizeof(TEST_PINS) / sizeof(TEST_PINS[0]);
static uint8_t ledTestChannel = 0;
static bool ledTestOn = false;

static constexpr uint8_t OLED_ADDRESS = 0x3C; // SSD1306 confirmed; verify 0x3C/0x3D with I2C scan.
static constexpr uint32_t PUMP_PWM_HZ = 20000;
static constexpr uint8_t PUMP_PWM_BITS = 10;
static constexpr uint32_t HEARTBEAT_TIMEOUT_MS = 3000;

static constexpr uint8_t MAX_STAGES = 20;
static constexpr uint8_t STAGE_PUMP = 1;
static constexpr uint8_t STAGE_INJECT = 2;
static constexpr uint8_t STAGE_WAIT = 3;

Adafruit_SSD1306 display(128, 64, &Wire, -1);
WebServer server(80);
Preferences prefs;
Preferences netPrefs;

// ------------------------ PROGRAM DATA ------------------------
struct ProgramStage {
  uint8_t type;
  uint8_t mask;
  uint8_t pumpPct;
  uint8_t reserved;
  uint16_t rpm;
  uint16_t pulseUs;
  uint32_t durationMs;
  uint32_t pulseCount; // 0=continuous until duration; otherwise exact pulses per selected injector
};

struct ProgramData {
  uint16_t schemaVersion;
  uint16_t programVersion;
  uint8_t stageCount;
  uint8_t reserved[3];
  ProgramStage stages[MAX_STAGES];
};

// Binary layout used by earlier firmware with 16 stages. Kept for safe NVS migration.
struct ProgramDataV2_16 {
  uint16_t schemaVersion;
  uint16_t programVersion;
  uint8_t stageCount;
  uint8_t reserved[3];
  ProgramStage stages[16];
};

struct ManualSettings {
  uint16_t rpm = 1500;
  uint16_t pulseUs = 3000;
  uint16_t durationSec = 60;
  uint8_t mask = 0x0F;
  uint8_t pumpPct = 50;
};

static const uint16_t PROGRAM_SCHEMA_VERSION = 2;
static const uint16_t NORMAL_RPM[12] = {
  800, 1500, 2500, 3500, 4500, 3000,
  2000, 1200, 4000, 2800, 1800, 1000
};
static const uint16_t NORMAL_PULSE_US[12] = {
  2500, 3000, 3800, 4600, 5400, 4200,
  3400, 2800, 5000, 4000, 3200, 2600
};
static constexpr uint32_t NORMAL_STEP_MS = 20000;
static constexpr uint32_t NORMAL_PRIME_MS = 10000;
static constexpr uint8_t DEFAULT_PUMP_PWM = 50;

ManualSettings manualCfg;
ProgramData activeProgram;
ProgramData lastNormalProgram;
bool programLoadedFromPhone = false;

// ------------------------ RUN ENGINE ------------------------
enum RunState : uint8_t { RUN_IDLE, RUNNING, RUN_WAIT_VOLUME, RUN_FINISHED, RUN_FAULT };
RunState runState = RUN_IDLE;
uint8_t currentStage = 0;
uint32_t stageStartedAt = 0;
uint32_t runRemainingMs = 0;
bool smartRun = false;
uint32_t lastHeartbeatAt = 0;
bool phoneModeActive = false;
String activePhoneMode = "";
String faultText = "NONE";
bool stopUiPending = false;

volatile bool injRun = false;
volatile uint32_t injRpm = 1000;
volatile uint32_t injPulseUs = 2500;
volatile uint8_t injMask = 0x0F;
static bool injOpen[4] = {false, false, false, false};
static uint32_t injNext[4] = {0, 0, 0, 0};
static uint32_t injClose[4] = {0, 0, 0, 0};
static volatile uint32_t injPulseTargetCount = 0;
static volatile uint32_t injPulseDone[4] = {0, 0, 0, 0};
static volatile bool injCountDone = false;
static bool injStarted = false;
static esp_timer_handle_t injTimer = nullptr;
static portMUX_TYPE injMux = portMUX_INITIALIZER_UNLOCKED;
static bool pumpAttached = false;

bool outputsReady() {
  return INJPRO_ENABLE_OUTPUTS &&
         INJPRO_PINMAP_CONFIRMED &&
         INJPRO_ESTOP_HARDWARE_CONFIRMED &&
         INJPRO_RESISTANCE_CHECK_CONFIRMED &&
         INJPRO_PUMP_CALIBRATION_CONFIRMED;
}

void injectorsOffRaw() {
  for (uint8_t i = 0; i < 4; ++i) digitalWrite(INJ_PINS[i], LOW);
}

void pumpOffRaw() {
#if defined(ESP_ARDUINO_VERSION_MAJOR) && ESP_ARDUINO_VERSION_MAJOR >= 3
  if (pumpAttached) ledcWrite(PIN_PUMP, 0);
  else digitalWrite(PIN_PUMP, LOW);
#else
  if (pumpAttached) ledcWrite(0, 0);
  else digitalWrite(PIN_PUMP, LOW);
#endif
}

void stopAllOutputs() {
  if (injTimer) esp_timer_stop(injTimer);
  portENTER_CRITICAL(&injMux);
  injRun = false;
  injStarted = false;
  injPulseTargetCount = 0;
  injCountDone = false;
  for (uint8_t i = 0; i < 4; ++i) {
    injOpen[i] = false;
    injNext[i] = 0;
    injClose[i] = 0;
    injPulseDone[i] = 0;
  }
  portEXIT_CRITICAL(&injMux);
  injectorsOffRaw();
  pumpOffRaw();
  digitalWrite(PIN_RAIL, LOW);
}

void setPumpPercent(uint8_t percent) {
  percent = constrain(percent, 0, 100);
  if (!outputsReady()) {
    pumpOffRaw();
    return;
  }
  const uint32_t maxDuty = (1UL << PUMP_PWM_BITS) - 1;
  const uint32_t duty = (maxDuty * percent + 50) / 100;
#if defined(ESP_ARDUINO_VERSION_MAJOR) && ESP_ARDUINO_VERSION_MAJOR >= 3
  ledcWrite(PIN_PUMP, duty);
#else
  ledcWrite(0, duty);
#endif
}

void IRAM_ATTR injectorTimerCallback(void *) {
  for (uint8_t guard = 0; guard < 6; ++guard) {
    bool active = false;
    int32_t minDelta = 20000;
    uint32_t now = 0;

    portENTER_CRITICAL(&injMux);
    if (injRun) {
      active = true;
      now = (uint32_t)esp_timer_get_time();
      uint32_t rpm = injRpm < 100 ? 100 : injRpm;
      const uint32_t period = 120000000UL / rpm;
      const uint8_t mask = injMask;
      uint32_t pulse = injPulseUs;
      const uint32_t maxPulse = (period / 10) * 8;
      if (pulse > maxPulse) pulse = maxPulse;

      if (!injStarted) {
        uint8_t count = 0;
        for (uint8_t i = 0; i < 4; ++i) if ((mask >> i) & 1) ++count;
        if (count == 0) count = 1;
        uint8_t offset = 0;
        for (uint8_t i = 0; i < 4; ++i) {
          injOpen[i] = false;
          if ((mask >> i) & 1) {
            injNext[i] = now + 2000 + (uint32_t)((uint64_t)period * offset / count);
            ++offset;
          }
        }
        injStarted = true;
      }

      bool countAllDone = injPulseTargetCount > 0;
      for (uint8_t i = 0; i < 4; ++i) {
        if (!((mask >> i) & 1)) {
          digitalWrite(INJ_PINS[i], LOW);
          injOpen[i] = false;
          injNext[i] = 0;
          continue;
        }
        if (injOpen[i] && (int32_t)(now - injClose[i]) >= 0) {
          digitalWrite(INJ_PINS[i], LOW);
          injOpen[i] = false;
        }
        if (!injOpen[i] && injNext[i] != 0 && (int32_t)(now - injNext[i]) >= 0) {
          digitalWrite(INJ_PINS[i], HIGH);
          injOpen[i] = true;
          injClose[i] = now + pulse;
          ++injPulseDone[i];
          if (injPulseTargetCount > 0 && injPulseDone[i] >= injPulseTargetCount) {
            injNext[i] = 0;
          } else {
            injNext[i] += period;
            if ((int32_t)(now - injNext[i]) > 0) injNext[i] = now + period;
          }
        }
        if (injPulseTargetCount > 0 &&
            (injPulseDone[i] < injPulseTargetCount || injOpen[i])) {
          countAllDone = false;
        }
        const uint32_t nextEdge = injOpen[i] ? injClose[i] : injNext[i];
        if (nextEdge != 0) {
          const int32_t delta = (int32_t)(nextEdge - now);
          if (delta < minDelta) minDelta = delta;
        }
      }
      if (countAllDone) {
        for (uint8_t i = 0; i < 4; ++i) {
          digitalWrite(INJ_PINS[i], LOW);
          injOpen[i] = false;
        }
        injRun = false;
        injCountDone = true;
      }
    }
    portEXIT_CRITICAL(&injMux);

    if (!active || injCountDone) return;
    if (minDelta < 20) minDelta = 20;
    if (minDelta > 160) {
      esp_timer_start_once(injTimer, (uint64_t)(minDelta - 120));
      return;
    }
    const uint32_t target = now + (uint32_t)minDelta;
    while ((int32_t)(target - (uint32_t)esp_timer_get_time()) > 0) { }
  }
  esp_timer_start_once(injTimer, 20);
}

void startInjectorPulse(uint16_t rpm, uint16_t pulseUs, uint8_t mask, uint32_t pulseCount) {
  if (!outputsReady() || !injTimer || (mask & 0x0F) == 0) return;
  // Stop only injector timing; keep the pump PWM set by the current stage.
  esp_timer_stop(injTimer);
  portENTER_CRITICAL(&injMux);
  injRun = false;
  injStarted = false;
  for (uint8_t i = 0; i < 4; ++i) {
    injOpen[i] = false;
    injNext[i] = 0;
    injClose[i] = 0;
  }
  portEXIT_CRITICAL(&injMux);
  injectorsOffRaw();
  digitalWrite(PIN_RAIL, HIGH);
  injRpm = rpm;
  injPulseUs = pulseUs;
  injMask = mask & 0x0F;
  portENTER_CRITICAL(&injMux);
  injPulseTargetCount = pulseCount;
  injCountDone = false;
  for (uint8_t i = 0; i < 4; ++i) injPulseDone[i] = 0;
  injStarted = false;
  injRun = true;
  portEXIT_CRITICAL(&injMux);
  esp_timer_start_once(injTimer, 200);
}

bool validateProgram(const ProgramData &p, String &why) {
  if (p.schemaVersion != PROGRAM_SCHEMA_VERSION) { why = "SCHEMA_VERSION"; return false; }
  if (p.stageCount == 0 || p.stageCount > MAX_STAGES) { why = "STAGE_COUNT"; return false; }
  uint64_t total = 0;
  for (uint8_t i = 0; i < p.stageCount; ++i) {
    const ProgramStage &s = p.stages[i];
    if (s.durationMs < 1000 || s.durationMs > 900000) { why = "STAGE_DURATION"; return false; }
    total += s.durationMs;
    if (total > 3600000ULL) { why = "PROGRAM_DURATION"; return false; }
    if (s.pumpPct > 100) { why = "PUMP_PWM"; return false; }
    if (s.type == STAGE_PUMP) {
      if (s.rpm != 0 || s.pulseUs != 0 || s.mask != 0 || s.pulseCount != 0) { why = "PUMP_STAGE_FORMAT"; return false; }
    } else if (s.type == STAGE_INJECT) {
      if (s.rpm < 300 || s.rpm > 6500) { why = "RPM_RANGE"; return false; }
      if (s.pulseUs < 500 || s.pulseUs > 20000) { why = "PULSE_RANGE"; return false; }
      if ((s.mask & 0x0F) == 0 || (s.mask & 0xF0) != 0) { why = "INJECTOR_MASK"; return false; }
      if (s.pulseCount > 100000UL) { why = "PULSE_COUNT"; return false; }
      if (s.pulseCount > 0) {
        const uint64_t periodUs = 120000000ULL / s.rpm;
        const uint64_t requiredUs = (uint64_t)s.pulseCount * periodUs + periodUs;
        if (requiredUs > (uint64_t)s.durationMs * 1000ULL) {
          why = "PULSE_COUNT_EXCEEDS_STAGE_TIME";
          return false;
        }
      }
    } else if (s.type == STAGE_WAIT) {
      if (s.rpm != 0 || s.pulseUs != 0 || s.mask != 0 || s.pumpPct != 0 || s.pulseCount != 0) { why = "WAIT_STAGE_FORMAT"; return false; }
    } else {
      why = "STAGE_TYPE";
      return false;
    }
  }
  why = "OK";
  return true;
}

ProgramData makeNormalProgram() {
  ProgramData p = {};
  p.schemaVersion = PROGRAM_SCHEMA_VERSION;
  p.programVersion = 1;
  p.stageCount = 13;
  p.stages[0] = {STAGE_PUMP, 0, DEFAULT_PUMP_PWM, 0, 0, 0, NORMAL_PRIME_MS, 0};
  for (uint8_t i = 0; i < 12; ++i) {
    p.stages[i + 1] = {
      STAGE_INJECT, 0x0F, DEFAULT_PUMP_PWM, 0,
      NORMAL_RPM[i], NORMAL_PULSE_US[i], NORMAL_STEP_MS, 0
    };
  }
  return p;
}

// V5 TST_FULL flow profile: five 3-second RPM/pulse steps (15 seconds total).
static const uint16_t FLOW_RPM[5] = {2000, 3000, 4000, 5000, 6000};
static const uint16_t FLOW_PULSE_US[5] = {3000, 5000, 7000, 9000, 10000};
static constexpr uint8_t FLOW_CYCLES = 4; // V5 default cfg.timeSec = 60 seconds
static constexpr uint8_t FLOW_STAGE_COUNT = 5 * FLOW_CYCLES;
static constexpr uint32_t FLOW_CYCLE_MS = 15000;
static constexpr uint32_t FLOW_TOTAL_MS = FLOW_CYCLE_MS * FLOW_CYCLES;
static constexpr uint32_t FLOW_STEP_MS = FLOW_CYCLE_MS / 5;

ProgramData makeFlowProgram() {
  ProgramData p = {};
  p.schemaVersion = PROGRAM_SCHEMA_VERSION;
  p.programVersion = 1;
  p.stageCount = FLOW_STAGE_COUNT;
  for (uint8_t i = 0; i < FLOW_STAGE_COUNT; ++i) {
    const uint8_t profileIndex = i % 5;
    p.stages[i] = {
      STAGE_INJECT, 0x0F, DEFAULT_PUMP_PWM, 0,
      FLOW_RPM[profileIndex], FLOW_PULSE_US[profileIndex], FLOW_STEP_MS, 0
    };
  }
  return p;
}

bool saveProgramSlot(uint8_t slot, const ProgramData &p) {
  if (slot > 3) return false;
  char key[8];
  snprintf(key, sizeof(key), "slot%u", slot);
  prefs.begin("programs", false);
  const size_t wrote = prefs.putBytes(key, &p, sizeof(p));
  prefs.end();
  return wrote == sizeof(p);
}

bool loadProgramSlot(uint8_t slot, ProgramData &p) {
  if (slot > 3) return false;
  char key[8];
  snprintf(key, sizeof(key), "slot%u", slot);
  prefs.begin("programs", true);
  const size_t storedLength = prefs.getBytesLength(key);

  if (storedLength == sizeof(p)) {
    const size_t got = prefs.getBytes(key, &p, sizeof(p));
    prefs.end();
    return got == sizeof(p);
  }

  // Migrate records written by the previous 16-stage layout without erasing them.
  if (storedLength == sizeof(ProgramDataV2_16)) {
    ProgramDataV2_16 oldData = {};
    const size_t got = prefs.getBytes(key, &oldData, sizeof(oldData));
    prefs.end();
    if (got != sizeof(oldData) || oldData.schemaVersion != PROGRAM_SCHEMA_VERSION ||
        oldData.stageCount == 0 || oldData.stageCount > 16) return false;

    p = {};
    p.schemaVersion = oldData.schemaVersion;
    p.programVersion = oldData.programVersion;
    p.stageCount = oldData.stageCount;
    memcpy(p.stages, oldData.stages, oldData.stageCount * sizeof(ProgramStage));
    String why;
    return validateProgram(p, why);
  }

  prefs.end();
  return false;
}

void enterFault(const String &reason) {
  stopAllOutputs();
  runState = RUN_FAULT;
  faultText = reason;
  smartRun = false;
  activePhoneMode = "";
}

bool expectsFlowReadings = false;

bool startProgram(const ProgramData &p, bool fromSmart, bool flowMode = false) {
  String why;
  if (!validateProgram(p, why)) {
    faultText = "INVALID_" + why;
    return false;
  }
  bool needsPowerOutputs = false;
  for (uint8_t i = 0; i < p.stageCount; ++i) {
    if (p.stages[i].type == STAGE_PUMP || p.stages[i].type == STAGE_INJECT) {
      needsPowerOutputs = true;
      break;
    }
  }
  if (needsPowerOutputs && !outputsReady()) {
    faultText = "OUTPUTS_LOCKED";
    return false;
  }
  if (fromSmart && (!phoneModeActive || lastHeartbeatAt == 0 ||
                    millis() - lastHeartbeatAt > HEARTBEAT_TIMEOUT_MS)) {
    faultText = "PHONE_TIMEOUT";
    return false;
  }
  // Hard interlocks are intentionally checked in firmware, not entrusted to Android.
  stopAllOutputs();
  activeProgram = p;
  currentStage = 0;
  stageStartedAt = millis();
  runRemainingMs = p.stages[0].durationMs;
  runState = RUNNING;
  smartRun = fromSmart;
  expectsFlowReadings = flowMode;
  faultText = "NONE";
  applyStage(activeProgram.stages[0]);
  return true;
}

void applyStage(const ProgramStage &s) {
  if (s.type == STAGE_WAIT) {
    stopAllOutputs();
    return;
  }
  if (!outputsReady()) { stopAllOutputs(); return; }
  setPumpPercent(s.pumpPct);
  if (s.type == STAGE_INJECT) {
    startInjectorPulse(s.rpm, s.pulseUs, s.mask, s.pulseCount);
  } else {
    if (injTimer) esp_timer_stop(injTimer);
    portENTER_CRITICAL(&injMux);
    injRun = false;
    injStarted = false;
    injPulseTargetCount = 0;
    injCountDone = false;
    portEXIT_CRITICAL(&injMux);
    injectorsOffRaw();
    digitalWrite(PIN_RAIL, LOW);
  }
}

void beginCurrentStage() {
  if (currentStage >= activeProgram.stageCount) {
    stopAllOutputs();
    runState = expectsFlowReadings ? RUN_WAIT_VOLUME : RUN_FINISHED;
    return;
  }
  stageStartedAt = millis();
  runRemainingMs = activeProgram.stages[currentStage].durationMs;
  applyStage(activeProgram.stages[currentStage]);
}

void tickEngine() {
  if (runState != RUNNING) return;
  if (smartRun && (lastHeartbeatAt == 0 || millis() - lastHeartbeatAt > HEARTBEAT_TIMEOUT_MS)) {
    enterFault("PHONE_TIMEOUT");
    return;
  }
  const uint32_t elapsed = millis() - stageStartedAt;
  const ProgramStage &s = activeProgram.stages[currentStage];
  runRemainingMs = elapsed >= s.durationMs ? 0 : s.durationMs - elapsed;
  const bool countComplete = (s.type == STAGE_INJECT && s.pulseCount > 0 && injCountDone);
  if (elapsed >= s.durationMs || countComplete) {
    stopAllOutputs();
    ++currentStage;
    if (currentStage >= activeProgram.stageCount) {
      runState = expectsFlowReadings ? RUN_WAIT_VOLUME : RUN_FINISHED;
      return;
    }
    beginCurrentStage();
  }
}

// ------------------------ WIFI / HTTP API ------------------------
String apPassword;
const char *AP_SSID = "INJECTOR-PRO";

String makeApPassword() {
  netPrefs.begin("network", false);
  String value = netPrefs.getString("ap_pass", "");
  if (value.length() < 12) {
    const char alphabet[] = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    value = "";
    for (uint8_t i = 0; i < 12; ++i) value += alphabet[esp_random() % (sizeof(alphabet) - 1)];
    netPrefs.putString("ap_pass", value);
  }
  netPrefs.end();
  return value;
}

void sendJson(int code, const String &body) {
  server.sendHeader("Access-Control-Allow-Origin", "*");
  server.sendHeader("Access-Control-Allow-Headers", "Content-Type");
  server.sendHeader("Access-Control-Allow-Methods", "GET,POST,OPTIONS");
  server.send(code, "application/json; charset=utf-8", body);
}

void handleHealth() {
  const char *state = runState == RUNNING ? "RUNNING" :
                      runState == RUN_WAIT_VOLUME ? "WAIT_VOLUME" :
                      runState == RUN_FAULT ? "FAULT" :
                      runState == RUN_FINISHED ? "FINISHED" : "IDLE";
  String json = "{\"device\":\"INJECTOR-PRO\",\"firmware\":\"0.1.0\",";
  json += "\"ssid\":\"" + String(AP_SSID) + "\",";
  json += "\"ip\":\"192.168.4.1\",";
  json += "\"clients\":" + String(WiFi.softAPgetStationNum()) + ",";
  json += "\"phone_mode\":" + String(phoneModeActive ? "true" : "false") + ",";
  json += "\"state\":\"" + String(state) + "\",";
  json += "\"stage\":" + String(currentStage) + ",";
  json += "\"remaining_ms\":" + String(runRemainingMs) + ",";
  json += "\"outputs_ready\":" + String(outputsReady() ? "true" : "false") + ",";
  json += "\"fault\":\"" + faultText + "\"}";
  sendJson(200, json);
}

void handleHeartbeat() {
  if (!phoneModeActive || WiFi.softAPgetStationNum() == 0) {
    sendJson(403, "{\"ok\":false,\"error\":\"PHONE_MODE_NOT_ACTIVE\"}");
    return;
  }
  lastHeartbeatAt = millis();
  sendJson(200, "{\"ok\":true,\"heartbeat_ms\":1000}");
}

bool parseStageCsv(const String &csv, ProgramStage &s) {
  unsigned int type = 0, rpm = 0, pulse = 0, mask = 0, pump = 0;
  unsigned long duration = 0;
  unsigned long pulseCount = 0;
  const int countWithPulseCount = sscanf(csv.c_str(), "%u,%u,%u,%lu,%u,%u,%lu",
                            &type, &rpm, &pulse, &duration, &mask, &pump, &pulseCount);
  if (countWithPulseCount != 7 || type > 255 || rpm > 65535 || pulse > 65535 ||
      mask > 255 || pump > 255 || pulseCount > 100000UL) return false;
  s = {(uint8_t)type, (uint8_t)mask, (uint8_t)pump, 0,
       (uint16_t)rpm, (uint16_t)pulse, (uint32_t)duration, (uint32_t)pulseCount};
  return true;
}

void handleProgramUpload() {
  if (!phoneModeActive || WiFi.softAPgetStationNum() == 0) {
    sendJson(403, "{\"ok\":false,\"error\":\"PHONE_MODE_NOT_ACTIVE\"}");
    return;
  }
  if (runState == RUNNING) {
    sendJson(409, "{\"ok\":false,\"error\":\"DEVICE_BUSY\"}");
    return;
  }
  ProgramData incoming = {};
  incoming.schemaVersion = server.arg("schema_version").toInt();
  incoming.programVersion = server.arg("version").toInt();
  incoming.stageCount = server.arg("stage_count").toInt();
  const int slot = server.arg("program_id").toInt();
  if (slot < 0 || slot > 3 || incoming.stageCount == 0 || incoming.stageCount > MAX_STAGES) {
    sendJson(400, "{\"ok\":false,\"error\":\"PROGRAM_HEADER\"}");
    return;
  }
  for (uint8_t i = 0; i < incoming.stageCount; ++i) {
    const String key = "stage" + String(i);
    if (!server.hasArg(key) || !parseStageCsv(server.arg(key), incoming.stages[i])) {
      sendJson(400, "{\"ok\":false,\"error\":\"STAGE_PARSE\",\"index\":" + String(i) + "}");
      return;
    }
  }
  String why;
  if (!validateProgram(incoming, why)) {
    sendJson(422, "{\"ok\":false,\"error\":\"" + why + "\"}");
    return;
  }
  if (!saveProgramSlot((uint8_t)slot, incoming)) {
    sendJson(500, "{\"ok\":false,\"error\":\"NVS_WRITE\"}");
    return;
  }
  sendJson(200, "{\"ok\":true,\"committed\":true,\"program_id\":" + String(slot) +
                 ",\"version\":" + String(incoming.programVersion) + "}");
}

ProgramData makeManualProgram() {
  ProgramData p = {};
  p.schemaVersion = PROGRAM_SCHEMA_VERSION;
  p.programVersion = 1;
  p.stageCount = 1;
  const uint16_t rpm = constrain(server.arg("rpm").toInt(), 300, 6500);
  const uint16_t pulse = constrain(server.arg("pulse_us").toInt(), 500, 20000);
  const uint32_t duration = (uint32_t)constrain(server.arg("duration_sec").toInt(), 10, 900) * 1000UL;
  const uint8_t mask = constrain(server.arg("mask").toInt(), 1, 15);
  const uint8_t pump = constrain(server.arg("pump_pwm").toInt(), 0, 100);
  p.stages[0] = {STAGE_INJECT, mask, pump, 0, rpm, pulse, duration, 0};
  return p;
}

void setPhoneRunScreen();

void handleStartRequest() {
  if (!phoneModeActive || WiFi.softAPgetStationNum() == 0 ||
      lastHeartbeatAt == 0 || millis() - lastHeartbeatAt > HEARTBEAT_TIMEOUT_MS) {
    sendJson(403, "{\"ok\":false,\"error\":\"PHONE_MODE_OR_HEARTBEAT_REQUIRED\"}");
    return;
  }
  if (runState == RUNNING) {
    sendJson(409, "{\"ok\":false,\"error\":\"DEVICE_BUSY\"}");
    return;
  }
  const String mode = server.arg("mode");
  ProgramData p = {};
  bool flowMode = false;
  if (mode == "normal") {
    const int requestedSlot = server.hasArg("program_id") ? server.arg("program_id").toInt() : 0;
    if (requestedSlot < 0 || requestedSlot > 3) {
      sendJson(400, "{\"ok\":false,\"error\":\"PROGRAM_SLOT\"}");
      return;
    }
    if (!loadProgramSlot((uint8_t)requestedSlot, p)) p = makeNormalProgram();
  } else if (mode == "manual") {
    p = makeManualProgram();
  } else if (mode == "flow") {
    flowMode = true;
    p = makeFlowProgram();
  } else if (mode == "leak") {
    p.schemaVersion = PROGRAM_SCHEMA_VERSION;
    p.programVersion = 1;
    p.stageCount = 1;
    p.stages[0] = {STAGE_WAIT, 0, 0, 0, 0, 0, 60000UL, 0};
  } else {
    sendJson(400, "{\"ok\":false,\"error\":\"UNKNOWN_MODE\"}");
    return;
  }
  const bool fromSmart = true;
  if (!startProgram(p, fromSmart, flowMode)) {
    const int code = faultText == "OUTPUTS_LOCKED" ? 423 : 422;
    sendJson(code, "{\"ok\":false,\"error\":\"" + faultText + "\"}");
    return;
  }
  activePhoneMode = mode;
  setPhoneRunScreen();
  sendJson(200, "{\"ok\":true,\"state\":\"RUNNING\"}");
}

void handleLiveControl() {
  if (!phoneModeActive || WiFi.softAPgetStationNum() == 0 ||
      lastHeartbeatAt == 0 || millis() - lastHeartbeatAt > HEARTBEAT_TIMEOUT_MS) {
    sendJson(403, "{\"ok\":false,\"error\":\"PHONE_MODE_OR_HEARTBEAT_REQUIRED\"}");
    return;
  }
  if (runState != RUNNING || !smartRun || currentStage >= activeProgram.stageCount ||
      activeProgram.stages[currentStage].type != STAGE_INJECT) {
    sendJson(409, "{\"ok\":false,\"error\":\"NO_LIVE_INJECT_STAGE\"}");
    return;
  }
  if (!outputsReady()) {
    sendJson(423, "{\"ok\":false,\"error\":\"OUTPUTS_LOCKED\"}");
    return;
  }
  const int rpm = server.arg("rpm").toInt();
  const int pulse = server.arg("pulse_us").toInt();
  const int pump = server.arg("pump_pwm").toInt();
  const int mask = server.arg("mask").toInt();
  if (rpm < 300 || rpm > 6500 || pulse < 500 || pulse > 20000 ||
      pump < 0 || pump > 100 || mask < 1 || mask > 15) {
    sendJson(422, "{\"ok\":false,\"error\":\"LIVE_PARAMETER_RANGE\"}");
    return;
  }
  ProgramStage &stage = activeProgram.stages[currentStage];
  stage.rpm = (uint16_t)rpm;
  stage.pulseUs = (uint16_t)pulse;
  stage.pumpPct = (uint8_t)pump;
  stage.mask = (uint8_t)mask;
  applyStage(stage);
  sendJson(200, "{\"ok\":true,\"live\":true,\"stage\":" + String(currentStage) + "}");
}

void handleStopRequest() {
  stopAllOutputs();
  runState = RUN_IDLE;
  smartRun = false;
  activePhoneMode = "";
  stopUiPending = true;
  faultText = "STOPPED_BY_USER";
  sendJson(200, "{\"ok\":true,\"state\":\"STOPPED\"}");
}

bool saveReportToNvs(const char *key, const String &json) {
  Preferences reportPrefs;
  if (!reportPrefs.begin("reports", false)) return false;
  const size_t written = reportPrefs.putString(key, json);
  reportPrefs.end();
  return written > 0;
}

void handleFlowReport() {
  if (!phoneModeActive || WiFi.softAPgetStationNum() == 0) {
    sendJson(403, "{\"ok\":false,\"error\":\"PHONE_MODE_NOT_ACTIVE\"}");
    return;
  }
  if (!smartRun || activePhoneMode != "flow" || runState != RUN_WAIT_VOLUME || !expectsFlowReadings) {
    sendJson(409, "{\"ok\":false,\"error\":\"FLOW_TEST_NOT_COMPLETE\"}");
    return;
  }

  float volume[4] = {0, 0, 0, 0};
  for (uint8_t i = 0; i < 4; ++i) {
    const String key = "inj" + String(i + 1) + "_ml";
    const String raw = server.arg(key);
    if (!server.hasArg(key) || raw.length() == 0) {
      sendJson(400, "{\"ok\":false,\"error\":\"MISSING_VOLUME\"}");
      return;
    }
    volume[i] = raw.toFloat();
    if (!isfinite(volume[i]) || volume[i] < 0.0f || volume[i] > 2000.0f) {
      sendJson(422, "{\"ok\":false,\"error\":\"VOLUME_RANGE\"}");
      return;
    }
  }
  float low = volume[0], high = volume[0], sum = 0.0f;
  for (uint8_t i = 0; i < 4; ++i) {
    if (volume[i] < low) low = volume[i];
    if (volume[i] > high) high = volume[i];
    sum += volume[i];
  }
  const float average = sum / 4.0f;
  const float spread = average > 0.0f ? ((high - low) / average) * 100.0f : 0.0f;
  String json = "{\"type\":\"flow_manual\",\"volumes_ml\":[";
  for (uint8_t i = 0; i < 4; ++i) {
    if (i) json += ",";
    json += String(volume[i], 2);
  }
  json += "],\"spread_percent\":" + String(spread, 2) + "}";
  if (!saveReportToNvs("flow", json)) {
    sendJson(500, "{\"ok\":false,\"error\":\"REPORT_SAVE_FAILED\"}");
    return;
  }
  runState = RUN_FINISHED;
  smartRun = false;
  expectsFlowReadings = false;
  sendJson(200, "{\"ok\":true,\"saved\":true,\"report\":" + json + "}");
}

void handleLeakReport() {
  if (!phoneModeActive || WiFi.softAPgetStationNum() == 0) {
    sendJson(403, "{\"ok\":false,\"error\":\"PHONE_MODE_NOT_ACTIVE\"}");
    return;
  }
  if (!smartRun || activePhoneMode != "leak" || runState != RUN_FINISHED) {
    sendJson(409, "{\"ok\":false,\"error\":\"LEAK_HOLD_NOT_COMPLETE\"}");
    return;
  }
  const String rawP1 = server.arg("p1_bar");
  const String rawP2 = server.arg("p2_bar");
  if (!server.hasArg("p1_bar") || !server.hasArg("p2_bar") ||
      rawP1.length() == 0 || rawP2.length() == 0) {
    sendJson(400, "{\"ok\":false,\"error\":\"MISSING_PRESSURE\"}");
    return;
  }
  const float p1 = rawP1.toFloat();
  const float p2 = rawP2.toFloat();
  if (!isfinite(p1) || !isfinite(p2) || p1 < 0.0f || p2 < 0.0f ||
      p1 > 10.0f || p2 > 10.0f) {
    sendJson(422, "{\"ok\":false,\"error\":\"PRESSURE_RANGE\"}");
    return;
  }
  const float drop = p1 - p2;
  String json = "{\"type\":\"leak_manual_gauge\",\"p1_bar\":" +
                String(p1, 2) + ",\"p2_bar\":" + String(p2, 2) +
                ",\"drop_bar\":" + String(drop, 2) + ",\"hold_seconds\":60}";
  if (!saveReportToNvs("leak", json)) {
    sendJson(500, "{\"ok\":false,\"error\":\"REPORT_SAVE_FAILED\"}");
    return;
  }
  smartRun = false;
  sendJson(200, "{\"ok\":true,\"saved\":true,\"report\":" + json + "}");
}

void setupNetwork() {
  apPassword = makeApPassword();
  WiFi.mode(WIFI_AP);
  WiFi.softAP(AP_SSID, apPassword.c_str(), 6, false, 1);
  server.on("/api/health", HTTP_GET, handleHealth);
  server.on("/api/heartbeat", HTTP_POST, handleHeartbeat);
  server.on("/api/program", HTTP_POST, handleProgramUpload);
  server.on("/api/start", HTTP_POST, handleStartRequest);
  server.on("/api/live", HTTP_POST, handleLiveControl);
  server.on("/api/stop", HTTP_POST, handleStopRequest);
  server.on("/api/flow-report", HTTP_POST, handleFlowReport);
  server.on("/api/leak-report", HTTP_POST, handleLeakReport);
  server.onNotFound([]() { sendJson(404, "{\"ok\":false,\"error\":\"NOT_FOUND\"}"); });
  server.begin();
}

// ------------------------ OLED UI / INPUT ------------------------
enum Screen : uint8_t {
  SCREEN_HOME, SCREEN_MENU, SCREEN_MODE, SCREEN_NORMAL_STEPS,
  SCREEN_MANUAL, SCREEN_FLOW_VALUES, SCREEN_LEAK_P1,
  SCREEN_LEAK_WAIT, SCREEN_LEAK_P2, SCREEN_LEAK_RESULT,
  SCREEN_RUN, SCREEN_PHONE, SCREEN_LOCKED, SCREEN_PIN_TEST
};
Screen screen = SCREEN_HOME;
uint8_t selectedMode = 0;
uint8_t selectedAction = 0;
uint8_t selectedStep = 0;
uint8_t manualField = 0;
uint8_t flowChannel = 0;
uint16_t flowVolumeTenthMl[4] = {0, 0, 0, 0};
int16_t pressureP1 = 500;
int16_t pressureP2 = 500;
int16_t pressureLimit = 30; // 0.30 bar: legacy reference only; confirm actual limit before use.
uint32_t leakWaitStarted = 0;
uint32_t leakRemainingMs = 60000;
String uiMessage = "READY";

// Four physical keys, active-low with INPUT_PULLUP. Short presses are
// reported after release; a consumed long-press never also creates a short press.
struct DebouncedButton {
  uint8_t pin;
  bool stablePressed = false;
  bool lastRaw = false;
  bool clickEvent = false;
  bool holdConsumed = false;
  uint32_t changedAt = 0;
  uint32_t pressedAt = 0;

  explicit DebouncedButton(uint8_t p) : pin(p) {}

  void begin() {
    pinMode(pin, INPUT_PULLUP);
    const bool raw = digitalRead(pin) == LOW;
    stablePressed = lastRaw = raw;
    changedAt = millis();
    if (raw) pressedAt = changedAt;
  }

  void update() {
    const uint32_t now = millis();
    const bool raw = digitalRead(pin) == LOW;
    if (raw != lastRaw) {
      lastRaw = raw;
      changedAt = now;
    }
    if (now - changedAt >= 25 && stablePressed != raw) {
      stablePressed = raw;
      if (stablePressed) {
        pressedAt = now;
        holdConsumed = false;
      } else {
        if (!holdConsumed) clickEvent = true;
        holdConsumed = false;
      }
    }
  }

  bool takeClick() {
    const bool result = clickEvent;
    clickEvent = false;
    return result;
  }

  bool heldFor(uint32_t durationMs) const {
    return stablePressed && !holdConsumed &&
           (uint32_t)(millis() - pressedAt) >= durationMs;
  }

  void consumeHold() {
    holdConsumed = true;
    clickEvent = false;
  }
};

DebouncedButton nextButton(PIN_NEXT);
DebouncedButton prevButton(PIN_PREV);
DebouncedButton okButton(PIN_OK);
DebouncedButton backButton(PIN_BACK);

void drawNumber(int16_t x, int16_t y, long value) {
  display.setTextSize(1);
  display.setTextColor(WHITE);
  display.setCursor(x, y);
  display.print(value);
}

void drawNumber1(int16_t x, int16_t y, uint16_t value) {
  display.setTextSize(1);
  display.setTextColor(WHITE);
  display.setCursor(x, y);
  display.print(value / 10);
  display.print('.');
  display.print(value % 10);
}

void drawPressure(int16_t x, int16_t y, int16_t valueBarX100) {
  display.setTextSize(1);
  display.setTextColor(WHITE);
  display.setCursor(x, y);
  display.print(valueBarX100 / 100);
  display.print('.');
  const int remainder = abs(valueBarX100 % 100);
  if (remainder < 10) display.print('0');
  display.print(remainder);
}

void drawTitle(const char *rightText) {
  display.setTextSize(1);
  display.setTextColor(WHITE);
  display.setCursor(0, 0);
  display.print("INJECTOR PRO");
  display.setCursor(92, 0);
  display.print(rightText);
  display.drawFastHLine(0, 10, 128, WHITE);
}

void drawModeName(uint8_t mode, int16_t y, uint16_t color = WHITE) {
  const char *name = "UNKNOWN";
  switch (mode) {
    case 0: name = "NORMAL WASH"; break;
    case 1: name = "MANUAL WASH"; break;
    case 2: name = "FLOW TEST"; break;
    case 3: name = "LEAK TEST"; break;
  }
  display.setTextSize(1);
  display.setTextColor(color);
  display.setCursor(2, y);
  display.print(name);
  display.setTextColor(WHITE);
}

void drawHome() {
  display.clearDisplay();
  display.setTextColor(WHITE);
  display.setTextSize(1);
  display.setCursor(20, 0);
  display.print("INJECTOR PRO");
  display.drawFastHLine(0, 11, 128, WHITE);
  display.setCursor(2, 17);
  display.print("MODE: STANDALONE");
  display.setCursor(2, 30);
  display.print("OK: OPEN MENU");
  display.setCursor(2, 42);
  display.print("HOLD OK 10s: PHONE");
  display.setCursor(2, 56);
  display.print("N+P 3s: LED TEST");
  display.display();
}

void drawMenu() {
  display.clearDisplay();
  drawTitle("MENU");
  const uint8_t top = selectedMode > 2 ? selectedMode - 2 : 0;
  const char *names[4] = {"NORMAL WASH", "MANUAL WASH", "FLOW TEST", "LEAK TEST"};
  for (uint8_t row = 0; row < 3; ++row) {
    const uint8_t index = top + row;
    if (index >= 4) break;
    const int16_t y = 14 + row * 16;
    if (index == selectedMode) {
      display.fillRect(0, y - 1, 128, 15, WHITE);
      display.setTextColor(BLACK);
    } else {
      display.setTextColor(WHITE);
    }
    display.setCursor(4, y + 3);
    display.print(index == selectedMode ? ">" : " ");
    display.print(names[index]);
  }
  display.setTextColor(WHITE);
  display.display();
}

void drawModeScreen() {
  display.clearDisplay();
  drawModeName(selectedMode, 0);
  display.drawFastHLine(0, 17, 128, WHITE);
  const char *actions[3] = {"START", "EDIT / SETTINGS", "BACK"};
  for (uint8_t i = 0; i < 3; ++i) {
    const int y = 21 + i * 14;
    if (selectedAction == i) {
      display.fillRect(0, y - 1, 128, 13, WHITE);
      display.setTextColor(BLACK);
    } else {
      display.setTextColor(WHITE);
    }
    display.setCursor(5, y + 2);
    display.print(selectedAction == i ? ">" : " ");
    display.print(actions[i]);
  }
  display.setTextColor(WHITE);
  display.setCursor(0, 60);
  display.print("UP/DN MOVE OK SELECT");
  display.display();
}

void drawNormalSteps() {
  display.clearDisplay();
  drawModeName(0, 0);
  display.drawFastHLine(0, 17, 128, WHITE);
  display.setCursor(2, 22);
  display.print("STEP ");
  display.print(selectedStep + 1);
  display.print("/12");
  display.setCursor(2, 37);
  display.print("RPM: ");
  display.print(NORMAL_RPM[selectedStep]);
  display.setCursor(2, 51);
  display.print("PULSE: ");
  display.print(NORMAL_PULSE_US[selectedStep]);
  display.print(" us");
  display.display();
}

void drawManual() {
  display.clearDisplay();
  drawModeName(1, 0);
  display.drawFastHLine(0, 17, 128, WHITE);
  const char *labels[4] = {"RPM", "PULSE (us)", "TIME (s)", "PUMP (%)"};
  const uint16_t values[4] = {manualCfg.rpm, manualCfg.pulseUs, manualCfg.durationSec, manualCfg.pumpPct};
  display.setCursor(2, 24);
  display.print(labels[manualField]);
  display.setTextSize(2);
  display.setCursor(2, 40);
  display.print(values[manualField]);
  display.setTextSize(1);
  display.setCursor(0, 60);
  display.print("UP/DN ADJUST OK NEXT");
  display.display();
}

void drawFlowValues() {
  display.clearDisplay();
  drawModeName(2, 0);
  display.drawFastHLine(0, 17, 128, WHITE);
  display.setCursor(2, 23);
  display.print("INJECTOR ");
  display.print(flowChannel + 1);
  display.print("/4");
  display.setCursor(2, 39);
  display.print("VOLUME (mL): ");
  drawNumber1(84, 39, flowVolumeTenthMl[flowChannel]);
  display.setCursor(0, 60);
  display.print("UP/DN:VOL OK:NEXT/SAVE");
  display.display();
}

void drawLeakScreen(uint8_t phase) {
  display.clearDisplay();
  drawModeName(3, 0);
  display.drawFastHLine(0, 17, 128, WHITE);
  if (phase == 0) {
    display.setCursor(2, 23);
    display.print("P1 (GAUGE): ");
    drawPressure(78, 23, pressureP1);
    display.setCursor(2, 42);
    display.print("BAR - MANUAL GAUGE");
    display.setCursor(2, 59);
    display.print("UP/DN:SET OK:START");
  } else if (phase == 1) {
    display.setCursor(2, 24);
    display.print("60s PRESSURE HOLD");
    display.setTextSize(2);
    display.setCursor(49, 39);
    display.print((leakRemainingMs + 999) / 1000);
    display.setTextSize(1);
    display.setCursor(2, 59);
    display.print("PUMP OFF / CHECK GAUGE");
  } else if (phase == 2) {
    display.setCursor(2, 23);
    display.print("P2: ");
    drawPressure(28, 23, pressureP2);
    display.setCursor(2, 42);
    display.print("BAR - MANUAL GAUGE");
    display.setCursor(2, 59);
    display.print("UP/DN:SET OK:RESULT");
  } else {
    const int drop = max(0, (int)pressureP1 - (int)pressureP2);
    display.setCursor(2, 22);
    display.print("PRESSURE DROP:");
    drawPressure(2, 38, drop);
    display.setCursor(32, 38);
    display.print("bar");
    display.setCursor(2, 59);
    display.print("REPORT ONLY / NO LIMIT");
  }
  display.display();
}

void drawRunScreen() {
  display.clearDisplay();
  drawTitle("RUN");
  if (currentStage >= activeProgram.stageCount) {
    display.setCursor(2, 24);
    display.print(runState == RUN_WAIT_VOLUME ? "ENTER FLOW VOLUMES" : "PROGRAM COMPLETE");
    display.setCursor(2, 44);
    display.print("ALL OUTPUTS OFF");
    display.setCursor(2, 60);
    display.print("BACK: RETURN");
    display.display();
    return;
  }
  display.setCursor(2, 17);
  display.print("STAGE ");
  display.print(currentStage + 1);
  display.print("/");
  display.print(activeProgram.stageCount);
  display.setCursor(2, 32);
  display.print("TIME LEFT: ");
  display.print((runRemainingMs + 999) / 1000);
  display.print(" s");
  display.setCursor(2, 47);
  display.print("PUMP: ");
  display.print(activeProgram.stages[currentStage].pumpPct);
  display.print("%");
  display.setCursor(0, 60);
  display.print("BACK: STOP");
  display.display();
}

void drawPinTestScreen() {
  static const char *labels[TEST_PIN_COUNT] = {"INJECTOR 1", "INJECTOR 2", "INJECTOR 3",
                                               "INJECTOR 4", "PUMP"};
  display.clearDisplay();
  drawTitle("TEST");
  display.setCursor(2, 20);
  display.print(labels[ledTestChannel]);
  display.setCursor(2, 36);
  display.print("LED: ");
  display.print(ledTestOn ? "ON" : "OFF");
  display.setCursor(2, 48);
  display.print("NEXT/PREV: PIN");
  display.setCursor(2, 56);
  display.print("OK: TOGGLE BACK: EXIT");
  display.display();
}

void allTestPinsLow() {
  for (uint8_t i = 0; i < TEST_PIN_COUNT; ++i) digitalWrite(TEST_PINS[i], LOW);
  ledTestOn = false;
}

void applyLedTest() {
  for (uint8_t i = 0; i < TEST_PIN_COUNT; ++i) digitalWrite(TEST_PINS[i], LOW);
  if (ledTestOn) digitalWrite(TEST_PINS[ledTestChannel], HIGH);
}

void drawPhoneScreen() {
  display.clearDisplay();
  drawTitle("PHONE");
  display.setCursor(2, 15);
  display.print("SMART WIFI MODE");
  display.setCursor(2, 27);
  display.print("SSID: INJECTOR-PRO");
  display.setCursor(2, 38);
  display.print("IP: 192.168.4.1");
  display.setCursor(2, 49);
  display.print("KEY: ");
  display.print(apPassword);
  display.setCursor(2, 60);
  display.print(WiFi.softAPgetStationNum() ? "PHONE CONNECTED  BACK" : "WAIT PHONE... BACK");
  display.display();
}

void drawLockedScreen() {
  display.clearDisplay();
  display.setTextSize(1);
  display.setTextColor(WHITE);
  drawTitle("LOCKED");
  display.setCursor(2, 22);
  display.print("SAFETY CHECKS");
  display.setCursor(2, 35);
  display.print("NOT CONFIRMED");
  display.setCursor(2, 48);
  display.print("POWER OUTPUTS OFF");
  display.setCursor(2, 60);
  display.print("BACK: RETURN");
  display.display();
}

void showCurrentScreen() {
  switch (screen) {
    case SCREEN_HOME: drawHome(); break;
    case SCREEN_MENU: drawMenu(); break;
    case SCREEN_MODE: drawModeScreen(); break;
    case SCREEN_NORMAL_STEPS: drawNormalSteps(); break;
    case SCREEN_MANUAL: drawManual(); break;
    case SCREEN_FLOW_VALUES: drawFlowValues(); break;
    case SCREEN_LEAK_P1: drawLeakScreen(0); break;
    case SCREEN_LEAK_WAIT: drawLeakScreen(1); break;
    case SCREEN_LEAK_P2: drawLeakScreen(2); break;
    case SCREEN_LEAK_RESULT: drawLeakScreen(3); break;
    case SCREEN_RUN: drawRunScreen(); break;
    case SCREEN_PHONE: drawPhoneScreen(); break;
    case SCREEN_LOCKED: drawLockedScreen(); break;
    case SCREEN_PIN_TEST: drawPinTestScreen(); break;
  }
}

void setPhoneRunScreen() {
  screen = SCREEN_RUN;
  showCurrentScreen();
}

void requestLocalStart(uint8_t mode) {
  if (mode == 3) {
    // No electronic pressure transducer is installed. The leak workflow is
    // gauge-assisted: capture P1, wait with all outputs OFF, then capture P2.
    pressureP1 = 500;
    pressureP2 = 500;
    leakWaitStarted = 0;
    leakRemainingMs = 60000;
    screen = SCREEN_LEAK_P1;
    return;
  }

  ProgramData p = {};
  bool flowMode = false;
  if (mode == 0) {
    if (!loadProgramSlot(0, p)) p = makeNormalProgram();
  } else if (mode == 1) {
    p.schemaVersion = PROGRAM_SCHEMA_VERSION;
    p.programVersion = 1;
    p.stageCount = 1;
    p.stages[0] = {
      STAGE_INJECT, manualCfg.mask, manualCfg.pumpPct, 0,
      manualCfg.rpm, manualCfg.pulseUs,
      (uint32_t)manualCfg.durationSec * 1000UL, 0
    };
  } else if (mode == 2) {
    p = makeFlowProgram();
    flowMode = true;
  } else {
    faultText = "UNKNOWN_LOCAL_MODE";
    screen = SCREEN_LOCKED;
    return;
  }

  if (!startProgram(p, false, flowMode)) {
    screen = SCREEN_LOCKED;
  } else {
    screen = SCREEN_RUN;
  }
}

void onModeAction() {
  if (selectedAction == 0) {
    requestLocalStart(selectedMode);
  } else if (selectedAction == 1) {
    if (selectedMode == 0) {
      selectedStep = 0;
      screen = SCREEN_NORMAL_STEPS;
    } else if (selectedMode == 1) {
      manualField = 0;
      screen = SCREEN_MANUAL;
    } else if (selectedMode == 2) {
      flowChannel = 0;
      screen = SCREEN_FLOW_VALUES;
    } else {
      screen = SCREEN_LEAK_P1;
    }
  } else {
    screen = SCREEN_MENU;
  }
}

void enterPhoneMode() {
  if (runState == RUNNING) return;
  stopAllOutputs();
  runState = RUN_IDLE;
  smartRun = false;
  lastHeartbeatAt = 0;
  phoneModeActive = true;
  activePhoneMode = "";
  faultText = "PHONE_MODE_READY";
  screen = SCREEN_PHONE;
  uiMessage = "SMART WIFI READY";
}

void exitPhoneMode() {
  if (smartRun || runState == RUNNING) {
    stopAllOutputs();
    runState = RUN_IDLE;
    smartRun = false;
  }
  phoneModeActive = false;
  lastHeartbeatAt = 0;
  activePhoneMode = "";
  faultText = "NONE";
  screen = SCREEN_HOME;
}

void handleUiInput() {
  nextButton.update();
  prevButton.update();
  okButton.update();
  backButton.update();

  // Hold NEXT + PREV for 3 seconds on HOME to enter GPIO LED diagnostics.
  // Disconnect the entire 12 V power stage before using this screen.
  if (screen == SCREEN_HOME && !outputsReady() && nextButton.heldFor(3000) && prevButton.heldFor(3000)) {
    nextButton.consumeHold();
    prevButton.consumeHold();
    stopAllOutputs();
    ledTestChannel = 0;
    ledTestOn = false;
    allTestPinsLow();
    screen = SCREEN_PIN_TEST;
    showCurrentScreen();
    return;
  }

  // Holding OK for 10 seconds while idle is the only way to enable phone control.
  // It is evaluated before short-click handling, so it cannot trigger a second action.
  const bool mayEnterPhoneMode =
      screen == SCREEN_HOME || screen == SCREEN_MENU || screen == SCREEN_MODE;
  if (mayEnterPhoneMode && runState != RUNNING && okButton.heldFor(10000)) {
    okButton.consumeHold();
    enterPhoneMode();
    showCurrentScreen();
    return;
  }

  const bool next = nextButton.takeClick();
  const bool prev = prevButton.takeClick();
  const bool ok = okButton.takeClick();
  const bool back = backButton.takeClick();

  if (screen == SCREEN_HOME) {
    if (ok) screen = SCREEN_MENU;
  } else if (screen == SCREEN_MENU) {
    if (next) selectedMode = (selectedMode + 1) % 4;
    if (prev) selectedMode = (selectedMode + 3) % 4;
    if (ok) { selectedAction = 0; screen = SCREEN_MODE; }
    if (back) screen = SCREEN_HOME;
  } else if (screen == SCREEN_MODE) {
    if (next) selectedAction = (selectedAction + 1) % 3;
    if (prev) selectedAction = (selectedAction + 2) % 3;
    if (ok) onModeAction();
    if (back) screen = SCREEN_MENU;
  } else if (screen == SCREEN_NORMAL_STEPS) {
    if (next) selectedStep = (selectedStep + 1) % 12;
    if (prev) selectedStep = (selectedStep + 11) % 12;
    if (ok) requestLocalStart(0);
    if (back) screen = SCREEN_MODE;
  } else if (screen == SCREEN_MANUAL) {
    if (next || prev) {
      const int direction = next ? 1 : -1;
      if (manualField == 0)
        manualCfg.rpm = constrain((int)manualCfg.rpm + direction * 50, 300, 6500);
      else if (manualField == 1)
        manualCfg.pulseUs = constrain((int)manualCfg.pulseUs + direction * 100, 500, 20000);
      else if (manualField == 2)
        manualCfg.durationSec = constrain((int)manualCfg.durationSec + direction * 10, 10, 900);
      else
        manualCfg.pumpPct = constrain((int)manualCfg.pumpPct + direction, 0, 100);
    }
    if (ok) {
      if (manualField < 3) ++manualField;
      else { manualField = 0; requestLocalStart(1); }
    }
    if (back) screen = SCREEN_MODE;
  } else if (screen == SCREEN_FLOW_VALUES) {
    if (next) flowVolumeTenthMl[flowChannel] = min((uint16_t)9999, (uint16_t)(flowVolumeTenthMl[flowChannel] + 1));
    if (prev && flowVolumeTenthMl[flowChannel] > 0) --flowVolumeTenthMl[flowChannel];
    if (ok) {
      if (flowChannel < 3) ++flowChannel;
      else {
        runState = RUN_FINISHED;
        screen = SCREEN_MODE;
        uiMessage = "FLOW VALUES SAVED";
      }
    }
    if (back) screen = SCREEN_MODE;
  } else if (screen == SCREEN_LEAK_P1) {
    if (next) pressureP1 = min((int16_t)1000, (int16_t)(pressureP1 + 5));
    if (prev) pressureP1 = max((int16_t)0, (int16_t)(pressureP1 - 5));
    if (ok) {
      leakWaitStarted = millis();
      leakRemainingMs = 60000;
      screen = SCREEN_LEAK_WAIT;
    }
    if (back) screen = SCREEN_MODE;
  } else if (screen == SCREEN_LEAK_WAIT) {
    const uint32_t elapsed = millis() - leakWaitStarted;
    leakRemainingMs = elapsed >= 60000 ? 0 : 60000 - elapsed;
    if (elapsed >= 60000) screen = SCREEN_LEAK_P2;
    if (back) screen = SCREEN_MODE;
  } else if (screen == SCREEN_LEAK_P2) {
    if (next) pressureP2 = min((int16_t)1000, (int16_t)(pressureP2 + 5));
    if (prev) pressureP2 = max((int16_t)0, (int16_t)(pressureP2 - 5));
    if (ok) screen = SCREEN_LEAK_RESULT;
    if (back) screen = SCREEN_MODE;
  } else if (screen == SCREEN_LEAK_RESULT) {
    if (ok || back || next || prev) screen = SCREEN_MODE;
  } else if (screen == SCREEN_PIN_TEST) {
    if (next || prev) {
      allTestPinsLow();
      ledTestChannel = next ? (ledTestChannel + 1) % TEST_PIN_COUNT : (ledTestChannel + TEST_PIN_COUNT - 1) % TEST_PIN_COUNT;
    }
    if (ok) {
      ledTestOn = !ledTestOn;
      applyLedTest();
    }
    if (back) {
      allTestPinsLow();
      screen = SCREEN_HOME;
    }
  } else if (screen == SCREEN_PHONE) {
    if (back) exitPhoneMode();
  } else if (screen == SCREEN_RUN) {
    if (back) {
      stopAllOutputs();
      runState = RUN_IDLE;
      smartRun = false;
      if (phoneModeActive) screen = SCREEN_PHONE;
      else screen = SCREEN_MODE;
    }
  } else if (screen == SCREEN_LOCKED) {
    if (back || ok) screen = phoneModeActive ? SCREEN_PHONE : SCREEN_MODE;
  }
}

// ------------------------ SETUP / LOOP ------------------------
void setup() {
  for (uint8_t i = 0; i < 4; ++i) {
    pinMode(INJ_PINS[i], OUTPUT);
    digitalWrite(INJ_PINS[i], LOW);
  }
  pinMode(PIN_PUMP, OUTPUT);
  pinMode(PIN_RAIL, OUTPUT);
  digitalWrite(PIN_PUMP, LOW);
  digitalWrite(PIN_RAIL, LOW);

  nextButton.begin();
  prevButton.begin();
  okButton.begin();
  backButton.begin();

  Wire.begin(PIN_SDA, PIN_SCL);
  Wire.setClock(400000);
  if (!display.begin(SSD1306_SWITCHCAPVCC, OLED_ADDRESS)) {
    while (true) delay(1000);
  }
  display.clearDisplay();
  display.display();

  if (outputsReady()) {
#if defined(ESP_ARDUINO_VERSION_MAJOR) && ESP_ARDUINO_VERSION_MAJOR >= 3
    pumpAttached = ledcAttach(PIN_PUMP, PUMP_PWM_HZ, PUMP_PWM_BITS);
#else
    ledcSetup(0, PUMP_PWM_HZ, PUMP_PWM_BITS);
    ledcAttachPin(PIN_PUMP, 0);
    pumpAttached = true;
#endif
  }

  esp_timer_create_args_t timerArgs = {};
  timerArgs.callback = &injectorTimerCallback;
  timerArgs.name = "inj";
  esp_timer_create(&timerArgs, &injTimer);

  setupNetwork();
  showCurrentScreen();
}

void loop() {
  server.handleClient();
  if (stopUiPending) {
    screen = phoneModeActive ? SCREEN_PHONE : SCREEN_MODE;
    stopUiPending = false;
  }
  handleUiInput();
  tickEngine();

  if (screen == SCREEN_RUN && runState == RUNNING) {
    // Redraw only when displayed values change, not with animation.
    static uint32_t lastDraw = 0;
    if (millis() - lastDraw >= 200) {
      lastDraw = millis();
      showCurrentScreen();
    }
  } else {
    static uint32_t lastIdleDraw = 0;
    if (millis() - lastIdleDraw >= 150) {
      lastIdleDraw = millis();
      showCurrentScreen();
    }
  }

  if (runState == RUN_WAIT_VOLUME && screen == SCREEN_RUN) {
    if (phoneModeActive) {
      screen = SCREEN_PHONE;
    } else {
      flowChannel = 0;
      screen = SCREEN_FLOW_VALUES;
    }
  } else if (runState == RUN_FINISHED && screen == SCREEN_RUN) {
    screen = phoneModeActive ? SCREEN_PHONE : SCREEN_MODE;
    uiMessage = "DONE";
  }
  if (runState == RUN_FAULT && screen != SCREEN_LOCKED) screen = SCREEN_LOCKED;
  if (screen != SCREEN_PIN_TEST && ledTestOn) allTestPinsLow();
  delay(2);
}
