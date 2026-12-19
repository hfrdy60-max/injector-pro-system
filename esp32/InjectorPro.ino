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
#include <Wire.h>
#include <WiFi.h>
#include <WebServer.h>
#include <Preferences.h>
#include "esp_timer.h"
#include "esp_system.h"
#include "driver/gpio.h"
#include <Adafruit_GFX.h>
#include <Adafruit_SSD1306.h>

// فقط Bitmapهای استفاده‌شده در رابط کاربری؛ نسخه فشرده و یکپارچه
struct FaImg { const uint8_t *data; uint8_t w; uint8_t h; };
static const uint8_t FA_T_CLEAN_D[] PROGMEM = {0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,128,0,6,0,0,0,128,0,6,6,0,1,192,28,0,224,0,192,24,62,54,230,102,206,216,63,255,255,255,255,248,31,255,255,255,255,248,7,0,0,0,0,0,126,0,0,0,0,0,120,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0};
static const FaImg FA_T_CLEAN = { FA_T_CLEAN_D, 46, 16 };

static const uint8_t FA_T_MANUAL_D[] PROGMEM = {0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,7,0,2,0,0,0,0,227,0,1,231,54,227,128,49,255,255,227,128,113,223,255,207,0,63,192,0,0,0,14,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0};
static const FaImg FA_T_MANUAL = { FA_T_MANUAL_D, 34, 16 };

static const uint8_t UM_N_FLOW1_D[] PROGMEM = {0,0,0,0,0,0,0,0,0,0,0,0,120,0,0,0,120,0,0,0,56,0,0,0,56,0,0,12,56,0,0,6,56,0,121,134,124,12,127,134,126,28,119,158,0,15,240,0,0,3,128,128,0,0,0,0,0,0,0,0,0,0,0,0};
static const FaImg UM_N_FLOW1 = { UM_N_FLOW1_D, 32, 16 };

static const uint8_t FA_T_LEAK_D[] PROGMEM = {0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,6,0,0,7,6,0,0,0,0,224,1,231,54,230,49,255,255,254,113,223,255,254,63,192,0,0,14,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0};
static const FaImg FA_T_LEAK = { FA_T_LEAK_D, 32, 16 };

static const uint8_t FA_W_START_D[] PROGMEM = {0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,32,56,0,0,32,120,0,0,112,100,112,0,6,126,248,51,182,112,252,63,254,96,124,63,254,96,24,112,0,127,251,224,0,31,227,128,0,0,0,0,0,0,0,0,0};
static const FaImg FA_W_START = { FA_W_START_D, 32, 16 };

static const uint8_t FA_T_CUSTOM_D[] PROGMEM = {0,0,0,0,0,0,0,0,0,0,0,128,0,16,0,1,192,0,56,0,1,192,0,56,0,1,192,4,56,0,1,192,28,56,128,121,206,63,184,192,125,223,7,184,224,108,223,255,248,224,125,207,253,243,192,16,3,128,0,0,0,63,0,0,0,0,60,0,0,0,0,0,0,0,0,0,0,0,0,0};
static const FaImg FA_T_CUSTOM = { FA_T_CUSTOM_D, 36, 16 };

static const uint8_t FA_S_BACK_D[] PROGMEM = {0,0,0,0,0,0,0,0,0,28,0,0,0,0,0,248,4,0,0,0,0,252,14,0,0,0,64,248,14,0,0,0,65,192,14,0,14,0,224,224,78,0,32,64,12,224,14,0,96,230,108,112,110,96,127,255,255,240,103,224,127,255,255,240,103,224,0,0,0,0,224,0,0,0,0,7,192,32,0,0,0,7,0,0,0,0,0,0,0,0,0,0,0,0,0,0};
static const FaImg FA_S_BACK = { FA_S_BACK_D, 44, 16 };

static const uint8_t FA_C_STEPS_D[] PROGMEM = {0,0,0,0,0,0,0,0,0,0,0,128,8,0,0,1,192,28,0,0,1,192,28,0,0,1,192,28,0,0,1,206,28,0,0,1,223,220,0,192,1,131,220,49,224,49,255,28,63,224,113,254,28,63,224,63,128,0,112,0,62,0,3,224,0,0,0,3,128,0,0,0,0,0,0,0,0,0,0,0};
static const FaImg FA_C_STEPS = { FA_C_STEPS_D, 36, 16 };

static const uint8_t FA_L_RPM_D[] PROGMEM = {0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,64,0,112,96,6,248,112,6,252,112,6,125,224,14,28,0,125,248,0,113,224,0,0,0,0,0,0,0};
static const FaImg FA_L_RPM = { FA_L_RPM_D, 21, 16 };

static const uint8_t FA_L_PULSE_D[] PROGMEM = {0,0,0,0,0,0,0,0,0,0,68,0,0,0,110,0,0,0,110,0,0,0,110,0,0,0,110,0,0,12,110,0,7,108,110,96,99,255,239,224,99,255,231,224,103,0,0,96,126,0,0,96,60,0,0,0,0,0,0,0,0,0,0,0};
static const FaImg FA_L_PULSE = { FA_L_PULSE_D, 28, 16 };

static const uint8_t FA_C_TIMES_D[] PROGMEM = {0,0,0,0,0,0,0,0,64,0,0,224,0,0,226,0,0,230,0,0,228,60,0,224,124,230,230,127,254,254,127,254,126,0,0,0,0,224,0,0,0,0,0,0,0,0,0,0};
static const FaImg FA_C_TIMES = { FA_C_TIMES_D, 24, 16 };

static const uint8_t FA_L_PUMP_D[] PROGMEM = {0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,32,97,128,112,99,198,127,255,254,63,255,254,6,0,6,6,0,6,0,0,0,0,0,0,0,0,0};
static const FaImg FA_L_PUMP = { FA_L_PUMP_D, 24, 16 };

static const uint8_t FA_L_INJ_D[] PROGMEM = {0,0,0,0,0,0,0,0,0,0,0,0,0,0,6,0,0,3,192,6,0,0,15,132,6,0,0,28,4,38,0,0,206,14,38,0,112,14,0,6,6,248,199,6,118,6,255,255,7,246,6,127,255,7,230,14,28,0,14,0,125,248,0,124,0,113,224,0,112,0,0,0,0,0,0,0,0,0,0,0};
static const FaImg FA_L_INJ = { FA_L_INJ_D, 40, 16 };

static const uint8_t NC_P1_D[] PROGMEM = {0,0,0,0,0,0,0,0,0,0,0,0,0,0,1,128,32,0,128,0,0,1,128,112,1,192,0,0,1,128,112,1,192,0,64,1,128,112,1,192,128,96,1,128,112,1,193,129,240,1,142,112,1,192,25,240,1,159,112,13,205,217,248,97,191,112,13,255,255,240,99,159,112,12,255,255,240,127,7,0,28,0,0,0,62,126,0,248,0,0,0,0,120,0,224,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0};
static const FaImg NC_P1 = { NC_P1_D, 54, 16 };

static const uint8_t NC_P2_D[] PROGMEM = {0,0,64,0,0,0,0,0,0,240,0,0,0,0,0,0,32,0,128,0,0,0,0,112,1,192,0,0,0,0,112,1,192,0,64,0,8,112,1,193,128,64,0,56,112,1,193,129,240,0,127,112,1,192,57,240,6,15,112,29,205,185,240,7,252,112,29,255,255,240,7,248,112,28,255,255,224,14,0,0,56,0,0,0,124,0,1,248,0,0,0,120,0,1,224,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0};
static const FaImg NC_P2 = { NC_P2_D, 53, 16 };

static const uint8_t NC_DROP_D[] PROGMEM = {0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,96,0,0,0,0,3,0,0,96,0,0,0,0,3,0,0,96,64,16,0,0,67,0,0,96,64,48,0,0,99,0,0,96,224,124,1,129,243,0,0,96,12,252,8,25,243,0,6,103,108,124,24,57,251,0,7,127,255,252,31,255,243,0,6,127,255,248,15,255,243,0,14,0,0,0,0,0,0,0,124,0,0,0,0,0,0,0,120,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0};
static const FaImg NC_DROP = { NC_DROP_D, 57, 16 };

static const uint8_t FA_L_REMAIN_D[] PROGMEM = {0,0,0,0,0,0,0,0,0,0,8,0,0,0,28,0,0,3,156,0,0,1,28,0,0,7,220,0,0,7,220,0,1,231,220,192,97,255,223,192,113,191,143,192,127,128,0,0,28,0,0,64,0,0,0,0,0,0,0,0,0,0,0,0};
static const FaImg FA_L_REMAIN = { FA_L_REMAIN_D, 27, 16 };

static const uint8_t FA_M_STOPPED_D[] PROGMEM = {0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,2,6,0,0,0,0,8,0,3,2,0,0,0,16,24,0,7,143,128,48,0,24,1,128,13,223,142,0,192,28,221,131,15,207,159,49,224,31,255,131,143,255,191,255,224,127,255,3,255,255,31,255,224,0,0,0,120,0,7,0,0,0,0,0,0,0,126,0,0,0,0,0,0,0,120,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0};
static const FaImg FA_M_STOPPED = { FA_M_STOPPED_D, 60, 16 };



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
    if (!loadProgramSlot(0, p)) p = makeNormalProgram();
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
  setPhoneRunScreen();
  sendJson(200, "{\"ok\":true,\"state\":\"RUNNING\"}");
}

void handleStopRequest() {
  stopAllOutputs();
  runState = RUN_IDLE;
  smartRun = false;
  stopUiPending = true;
  faultText = "STOPPED_BY_USER";
  sendJson(200, "{\"ok\":true,\"state\":\"STOPPED\"}");
}

void setupNetwork() {
  apPassword = makeApPassword();
  WiFi.mode(WIFI_AP);
  WiFi.softAP(AP_SSID, apPassword.c_str(), 6, false, 1);
  server.on("/api/health", HTTP_GET, handleHealth);
  server.on("/api/heartbeat", HTTP_POST, handleHeartbeat);
  server.on("/api/program", HTTP_POST, handleProgramUpload);
  server.on("/api/start", HTTP_POST, handleStartRequest);
  server.on("/api/stop", HTTP_POST, handleStopRequest);
  server.onNotFound([]() { sendJson(404, "{\"ok\":false,\"error\":\"NOT_FOUND\"}"); });
  server.begin();
}

// ------------------------ OLED UI / INPUT ------------------------
enum Screen : uint8_t {
  SCREEN_HOME, SCREEN_MENU, SCREEN_MODE, SCREEN_NORMAL_STEPS,
  SCREEN_MANUAL, SCREEN_FLOW_VALUES, SCREEN_LEAK_P1,
  SCREEN_LEAK_WAIT, SCREEN_LEAK_P2, SCREEN_LEAK_RESULT,
  SCREEN_RUN, SCREEN_PHONE, SCREEN_LOCKED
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

void drawFa(const FaImg &img, int16_t right, int16_t y, uint16_t color = WHITE) {
  display.drawBitmap(right - img.w + 1, y, img.data, img.w, img.h, color);
}
void drawFaCenter(const FaImg &img, int16_t y, uint16_t color = WHITE) {
  display.drawBitmap((128 - img.w) / 2, y, img.data, img.w, img.h, color);
}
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
  display.setCursor(83, 0);
  display.print(rightText);
  display.drawFastHLine(0, 10, 128, WHITE);
}
void drawModeName(uint8_t mode, int16_t y, uint16_t color = WHITE) {
  switch (mode) {
    case 0: drawFa(FA_T_CLEAN, 124, y, color); break;
    case 1: drawFa(FA_T_MANUAL, 124, y, color); break;
    case 2: drawFa(UM_N_FLOW1, 124, y, color); break;
    case 3: drawFa(FA_T_LEAK, 124, y, color); break;
  }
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
  display.print("NEXT/PREV: MENU");
  display.display();
}

void drawMenu() {
  display.clearDisplay();
  drawTitle("MENU");
  const uint8_t top = selectedMode > 2 ? selectedMode - 2 : 0;
  for (uint8_t row = 0; row < 3; ++row) {
    const uint8_t index = top + row;
    if (index >= 4) break;
    const int16_t y = 14 + row * 16;
    if (index == selectedMode) display.fillRect(0, y - 1, 128, 16, WHITE);
    drawModeName(index, y, index == selectedMode ? BLACK : WHITE);
    if (index == selectedMode) {
      display.setTextColor(BLACK);
      display.setCursor(2, y + 4);
      display.print(">");
      display.setTextColor(WHITE);
    }
  }
  display.display();
}

void drawModeScreen() {
  display.clearDisplay();
  drawModeName(selectedMode, 0);
  display.drawFastHLine(0, 17, 128, WHITE);
  const FaImg *actions[3] = {&FA_W_START, &FA_T_CUSTOM, &FA_S_BACK};
  for (uint8_t i = 0; i < 3; ++i) {
    const int y = 21 + i * 14;
    if (selectedAction == i) display.fillRect(0, y - 1, 128, 13, WHITE);
    drawFa(*actions[i], 124, y, selectedAction == i ? BLACK : WHITE);
  }
  display.setTextColor(WHITE);
  display.setCursor(0, 59);
  display.print("UP/DN MOVE  OK SELECT");
  display.display();
}

void drawNormalSteps() {
  display.clearDisplay();
  drawModeName(0, 0);
  display.drawFastHLine(0, 17, 128, WHITE);
  drawFa(FA_C_STEPS, 124, 22);
  drawNumber(3, 25, selectedStep + 1);
  display.setCursor(22, 25);
  display.print("/12");
  drawFa(FA_L_RPM, 124, 38);
  drawNumber(3, 41, NORMAL_RPM[selectedStep]);
  drawFa(FA_L_PULSE, 124, 50);
  drawNumber(3, 53, NORMAL_PULSE_US[selectedStep]);
  display.setCursor(48, 53);
  display.print("us");
  display.display();
}

void drawManual() {
  display.clearDisplay();
  drawModeName(1, 0);
  display.drawFastHLine(0, 17, 128, WHITE);
  const FaImg *labels[4] = {&FA_L_RPM, &FA_L_PULSE, &FA_C_TIMES, &FA_L_PUMP};
  const uint16_t values[4] = {manualCfg.rpm, manualCfg.pulseUs, manualCfg.durationSec, manualCfg.pumpPct};
  drawFa(*labels[manualField], 124, 23);
  display.setTextSize(2);
  display.setTextColor(WHITE);
  display.setCursor(4, 43);
  display.print(values[manualField]);
  display.setTextSize(1);
  display.setCursor(0, 60);
  display.print("UP/DN:VALUE OK:NEXT/RUN");
  display.display();
}

void drawFlowValues() {
  display.clearDisplay();
  drawModeName(2, 0);
  display.drawFastHLine(0, 17, 128, WHITE);
  drawFa(FA_L_INJ, 124, 22);
  drawNumber(3, 25, flowChannel + 1);
  display.setCursor(21, 25);
  display.print("/4");
  drawFa(FA_C_TIMES, 124, 38);
  drawNumber1(4, 41, flowVolumeTenthMl[flowChannel]);
  display.setCursor(42, 44);
  display.print("mL");
  display.setCursor(0, 60);
  display.print("UP/DN:VOL OK:NEXT/SAVE");
  display.display();
}

void drawLeakScreen(uint8_t phase) {
  display.clearDisplay();
  drawModeName(3, 0);
  display.drawFastHLine(0, 17, 128, WHITE);
  if (phase == 0) {
    drawFa(NC_P1, 124, 22);
    display.setCursor(2, 27);
    display.print("P1 (SET GAUGE): ");
    drawPressure(40, 27, pressureP1);
    display.setCursor(2, 45);
    display.print("bar - MANUAL GAUGE");
    display.setCursor(2, 59);
    display.print("UP/DN:SET OK:START");
  } else if (phase == 1) {
    display.setCursor(2, 26);
    display.print("60s PRESSURE HOLD");
    display.setTextSize(2);
    display.setCursor(49, 39);
    display.print((leakRemainingMs + 999) / 1000);
    display.setTextSize(1);
    display.setCursor(2, 59);
    display.print("PUMP OFF / CHECK GAUGE");
  } else if (phase == 2) {
    drawFa(NC_P2, 124, 22);
    display.setCursor(2, 27);
    display.print("P2: ");
    drawPressure(40, 27, pressureP2);
    display.setCursor(2, 45);
    display.print("bar - MANUAL GAUGE");
    display.setCursor(2, 59);
    display.print("UP/DN:SET OK:RESULT");
  } else {
    const int drop = max(0, (int)pressureP1 - (int)pressureP2);
    display.setCursor(2, 22);
    display.print("DROP: ");
    drawPressure(43, 22, drop);
    display.print(" bar");
    drawFa(NC_DROP, 124, 39);
    display.setCursor(2, 59);
    display.print("DROP ONLY / NO LIMIT");
  }
  display.display();
}

void drawRunScreen() {
  display.clearDisplay();
  drawTitle("RUN");
  drawFa(FA_C_STEPS, 124, 18);
  drawNumber(3, 21, currentStage + 1);
  display.setCursor(22, 21);
  display.print("/");
  display.print(activeProgram.stageCount);
  drawFa(FA_L_REMAIN, 124, 33);
  drawNumber(3, 36, (runRemainingMs + 999) / 1000);
  display.setCursor(28, 36);
  display.print("s");
  drawFa(FA_L_PUMP, 124, 48);
  drawNumber(3, 51, activeProgram.stages[currentStage].pumpPct);
  display.setCursor(20, 51);
  display.print("%");
  display.setCursor(0, 60);
  display.print("BACK: STOP");
  display.display();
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
  drawFaCenter(FA_M_STOPPED, 4);
  display.drawFastHLine(0, 18, 128, WHITE);
  display.setCursor(2, 25);
  display.print("PIN / E-STOP / R CHECK");
  display.setCursor(2, 37);
  display.print("NOT CONFIRMED");
  display.setCursor(2, 49);
  display.print("POWER OUTPUTS DISABLED");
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
  faultText = "NONE";
  screen = SCREEN_HOME;
}

void handleUiInput() {
  nextButton.update();
  prevButton.update();
  okButton.update();
  backButton.update();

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
  delay(2);
}
