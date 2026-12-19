/*
 * INJECTOR PRO - Standalone V5-style firmware
 * Four functions: NORMAL WASH, MANUAL WASH, FLOW TEST, LEAK TEST
 * This branch is standalone; Wi-Fi / phone control is intentionally excluded.
 * Target: ESP32 DevKit V1 / Arduino-ESP32 Core 3.x
 *
 * Relay topology:
 *   Relay OFF (NC): 3.3V -> 100R reference -> ADC sense node -> common
 *                    injector positive rail -> selected injector coil ->
 *                    its low-side MOSFET -> GND.
 *   Relay ON  (NO): common injector positive rail is connected to +12V.
 * The four injector MOSFETs are independent low-side switches.
 *
 * Resistance is sampled one injector at a time for 100 ms.
 * Full 12V power outputs remain locked until safety checks are completed.
 */

#include <Arduino.h>
#include <Wire.h>
#include <Preferences.h>
#include <Adafruit_GFX.h>
#include <Adafruit_SSD1306.h>
#include <esp_timer.h>
#include <math.h>

#if !defined(ESP_ARDUINO_VERSION_MAJOR) || ESP_ARDUINO_VERSION_MAJOR < 3
#error "This firmware requires Arduino-ESP32 Core 3.x."
#endif

// ------------------------ SAFETY INTERLOCKS ------------------------
// The user confirmed the four injector-driver channels and the low-current
// resistance wiring described above. This only permits the 3.3V resistance
// measurement; it does NOT unlock the 12V pump/injector power stage.
#define INJPRO_ENABLE_OUTPUTS             0
#define INJPRO_PINMAP_CONFIRMED           1
#define INJPRO_ESTOP_HARDWARE_CONFIRMED   0
#define INJPRO_RESISTANCE_CHECK_CONFIRMED 1
#define INJPRO_PUMP_CALIBRATION_CONFIRMED  0

// ------------------------ HARDWARE PINS ------------------------
static constexpr uint8_t PIN_SDA  = 21;
static constexpr uint8_t PIN_SCL  = 22;
static constexpr uint8_t PIN_NEXT = 18;
static constexpr uint8_t PIN_PREV = 19;
static constexpr uint8_t PIN_OK   = 4;
static constexpr uint8_t PIN_BACK = 33;

static constexpr uint8_t INJ_PINS[4] = {25, 26, 27, 14};
static constexpr uint8_t PIN_PUMP = 32;
static constexpr uint8_t PIN_RAIL = 15;  // Shared positive-feed relay; HIGH = +12V/NO.
static constexpr uint8_t PIN_RES  = 34;  // ADC1 input; resistance sense node.

static constexpr uint8_t OLED_ADDRESS = 0x3C;
static constexpr uint32_t PUMP_PWM_HZ = 20000;
static constexpr uint8_t PUMP_PWM_BITS = 10;

// ------------------------ RESISTANCE TEST ------------------------
static constexpr float RES_PULLUP_OHMS = 100.0f;  // V5 reference value.
static constexpr float RES_SUPPLY_MV = 3300.0f;
static constexpr uint32_t RES_ADC_OPEN_MV = 1500;
static constexpr uint32_t RES_TEST_MS = 100;
static constexpr uint32_t RES_SAMPLE_INTERVAL_MS = 5;
static constexpr uint16_t RES_OK_MIN_X10 = 90;   // 9.0 ohm
static constexpr uint16_t RES_OK_MAX_X10 = 170;  // 17.0 ohm

enum ResistanceStatus : uint8_t {
  RES_OK = 0,
  RES_BAD = 1,
  RES_OPEN = 2,
  RES_SHORT = 3
};

uint16_t resistanceX10[4] = {0, 0, 0, 0}; // Per-injector value, in 0.1 ohm.
uint8_t resistanceStatus[4] = {RES_OPEN, RES_OPEN, RES_OPEN, RES_OPEN};
uint8_t healthyInjectorMask = 0;
bool resistanceMeasuredThisBoot = false;
bool resistanceStorageFault = false;
Preferences resistancePrefs;

bool resistanceTestReady() {
  return INJPRO_PINMAP_CONFIRMED && INJPRO_RESISTANCE_CHECK_CONFIRMED;
}

bool outputsReady() {
  return INJPRO_ENABLE_OUTPUTS &&
         INJPRO_PINMAP_CONFIRMED &&
         INJPRO_ESTOP_HARDWARE_CONFIRMED &&
         INJPRO_RESISTANCE_CHECK_CONFIRMED &&
         INJPRO_PUMP_CALIBRATION_CONFIRMED;
}

uint16_t resistanceFromMv(uint32_t mv) {
  if (mv >= RES_ADC_OPEN_MV || mv >= (uint32_t)RES_SUPPLY_MV) return 65535U;
  const float denominator = RES_SUPPLY_MV - (float)mv;
  if (denominator <= 0.0f) return 65535U;
  const float ohms = RES_PULLUP_OHMS * (float)mv / denominator;
  if (!isfinite(ohms) || ohms >= 6553.5f) return 65535U;
  return (uint16_t)(ohms * 10.0f + 0.5f);
}

uint8_t classifyResistance(uint16_t valueX10) {
  if (valueX10 == 65535U || valueX10 > 1000U) return RES_OPEN;
  if (valueX10 < 10U) return RES_SHORT;
  if (valueX10 >= RES_OK_MIN_X10 && valueX10 <= RES_OK_MAX_X10) return RES_OK;
  return RES_BAD;
}

void saveResistanceResults() {
  if (!resistancePrefs.begin("injres", false)) {
    resistanceStorageFault = true;
    return;
  }
  const size_t r = resistancePrefs.putBytes("ohms", resistanceX10, sizeof(resistanceX10));
  const size_t s = resistancePrefs.putBytes("status", resistanceStatus, sizeof(resistanceStatus));
  const uint8_t mask = healthyInjectorMask;
  const size_t m = resistancePrefs.putUChar("healthy", mask);
  resistancePrefs.end();
  if (r != sizeof(resistanceX10) || s != sizeof(resistanceStatus) || m != sizeof(mask))
    resistanceStorageFault = true;
}

void loadLastResistanceResults() {
  if (!resistancePrefs.begin("injres", true)) return;
  if (resistancePrefs.getBytesLength("ohms") == sizeof(resistanceX10))
    resistancePrefs.getBytes("ohms", resistanceX10, sizeof(resistanceX10));
  if (resistancePrefs.getBytesLength("status") == sizeof(resistanceStatus))
    resistancePrefs.getBytes("status", resistanceStatus, sizeof(resistanceStatus));
  resistancePrefs.end();
  // Stored readings are display history only. A new test is mandatory after boot.
  resistanceMeasuredThisBoot = false;
  healthyInjectorMask = 0;
}

enum Screen : uint8_t {
  SCREEN_HOME,
  SCREEN_MENU,
  SCREEN_NORMAL,
  SCREEN_MANUAL,
  SCREEN_FLOW,
  SCREEN_LEAK_P1,
  SCREEN_LEAK_P2,
  SCREEN_LEAK_RESULT,
  SCREEN_RES_MEASURE,
  SCREEN_RES_RESULT,
  SCREEN_RUN,
  SCREEN_FLOW_VALUES,
  SCREEN_DONE,
  SCREEN_LOCKED
};

Adafruit_SSD1306 display(128, 64, &Wire, -1);
Preferences settingsPrefs;

Screen screen = SCREEN_HOME;
uint8_t selectedMode = 0;
uint8_t pendingMode = 0;
uint8_t manualField = 0;
uint8_t flowChannel = 0;
uint16_t flowVolumeX10[4] = {0, 0, 0, 0};
int16_t pressureP1X100 = 500;
int16_t pressureP2X100 = 500;
String faultText = "NONE";

struct ManualSettings {
  uint16_t rpm = 1500;
  uint16_t pulseUs = 3000;
  uint16_t durationSec = 60;
  uint8_t pumpPct = 50;
} manualCfg;

// ------------------------ PROGRAM ENGINE ------------------------
static constexpr uint8_t MAX_STAGES = 22;
static constexpr uint8_t STAGE_PUMP = 1;
static constexpr uint8_t STAGE_INJECT = 2;
static constexpr uint8_t STAGE_WAIT = 3;
static constexpr uint8_t STAGE_DRAIN = 4;
static constexpr uint32_t DRAIN_MS = 2000UL;
static constexpr uint16_t NORMAL_RPM[12] = {
  800, 1500, 2500, 3500, 4500, 3000,
  2000, 1200, 4000, 2800, 1800, 1000
};
static constexpr uint16_t NORMAL_PULSE_US[12] = {
  2500, 3000, 3800, 4600, 5400, 4200,
  3400, 2800, 5000, 4000, 3200, 2600
};
static constexpr uint32_t NORMAL_PRIME_MS = 10000;
static constexpr uint32_t NORMAL_STEP_MS = 20000;
static constexpr uint16_t FLOW_RPM[5] = {2000, 3000, 4000, 5000, 6000};
static constexpr uint16_t FLOW_PULSE_US[5] = {3000, 5000, 7000, 9000, 10000};
static constexpr uint32_t FLOW_STEP_MS = 3000;
static constexpr uint8_t FLOW_CYCLES = 4;
static constexpr uint32_t LEAK_PUMP_ON_MS = 10000;
static constexpr uint32_t LEAK_HOLD_MS = 60000;

struct ProgramStage {
  uint8_t type;
  uint8_t mask;
  uint8_t pumpPct;
  uint8_t reserved;
  uint16_t rpm;
  uint16_t pulseUs;
  uint32_t durationMs;
  uint32_t pulseCount;
};

struct ProgramData {
  uint8_t stageCount;
  ProgramStage stages[MAX_STAGES];
};

enum RunState : uint8_t { RUN_IDLE, RUNNING, RUN_WAIT_VOLUME, RUN_FINISHED, RUN_FAULT };
RunState runState = RUN_IDLE;
ProgramData activeProgram = {};
uint8_t currentStage = 0;
uint32_t stageStartedAt = 0;
uint32_t runRemainingMs = 0;
bool expectsFlowReadings = false;
bool pumpAttached = false;

volatile bool injectorRunning = false;
volatile bool injectorCountDone = false;
volatile uint32_t injectorRpm = 1000;
volatile uint32_t injectorPulseUs = 2500;
volatile uint8_t injectorMask = 0x0F;
volatile uint32_t injectorPulseTargetCount = 0;
volatile uint32_t injectorPulseDone[4] = {0, 0, 0, 0};
bool injectorOpen[4] = {false, false, false, false};
uint32_t injectorNext[4] = {0, 0, 0, 0};
uint32_t injectorClose[4] = {0, 0, 0, 0};
esp_timer_handle_t injectorTimer = nullptr;
portMUX_TYPE injectorMux = portMUX_INITIALIZER_UNLOCKED;

void injectorsOffRaw() {
  for (uint8_t i = 0; i < 4; ++i) digitalWrite(INJ_PINS[i], LOW);
}

void pumpOffRaw() {
  if (pumpAttached) ledcWrite(PIN_PUMP, 0);
  else digitalWrite(PIN_PUMP, LOW);
}

void stopAllOutputs() {
  if (injectorTimer) esp_timer_stop(injectorTimer);
  portENTER_CRITICAL(&injectorMux);
  injectorRunning = false;
  injectorCountDone = false;
  injectorPulseTargetCount = 0;
  for (uint8_t i = 0; i < 4; ++i) {
    injectorOpen[i] = false;
    injectorNext[i] = 0;
    injectorClose[i] = 0;
    injectorPulseDone[i] = 0;
  }
  portEXIT_CRITICAL(&injectorMux);
  injectorsOffRaw();
  pumpOffRaw();
  digitalWrite(PIN_RAIL, LOW); // Relay OFF: NC resistance-sense route selected.
}

void setPumpPercent(uint8_t percent) {
  percent = constrain(percent, 0, 100);
  if (!outputsReady()) {
    pumpOffRaw();
    return;
  }
  const uint32_t maxDuty = (1UL << PUMP_PWM_BITS) - 1UL;
  const uint32_t duty = (maxDuty * percent + 50UL) / 100UL;
  ledcWrite(PIN_PUMP, duty);
}

void injectorTimerCallback(void *) {
  const uint32_t now = (uint32_t)esp_timer_get_time();
  uint32_t minDelta = 20000U;
  bool keepRunning = false;

  portENTER_CRITICAL(&injectorMux);
  if (injectorRunning) {
    const uint32_t rpm = injectorRpm < 100U ? 100U : injectorRpm;
    const uint32_t period = 120000000UL / rpm;
    const uint8_t mask = injectorMask;
    uint32_t pulse = injectorPulseUs;
    const uint32_t maxPulse = (period / 10U) * 8U;
    if (pulse > maxPulse) pulse = maxPulse;

    bool allCounted = injectorPulseTargetCount > 0;
    for (uint8_t i = 0; i < 4; ++i) {
      if (!(mask & (1U << i))) {
        digitalWrite(INJ_PINS[i], LOW);
        injectorOpen[i] = false;
        injectorNext[i] = 0;
        continue;
      }

      if (injectorOpen[i] && (int32_t)(now - injectorClose[i]) >= 0) {
        digitalWrite(INJ_PINS[i], LOW);
        injectorOpen[i] = false;
      }

      if (!injectorOpen[i] && injectorNext[i] &&
          (int32_t)(now - injectorNext[i]) >= 0) {
        digitalWrite(INJ_PINS[i], HIGH);
        injectorOpen[i] = true;
        injectorClose[i] = now + pulse;
        ++injectorPulseDone[i];
        if (injectorPulseTargetCount > 0 &&
            injectorPulseDone[i] >= injectorPulseTargetCount) {
          injectorNext[i] = 0;
        } else {
          injectorNext[i] += period;
          if ((int32_t)(now - injectorNext[i]) > 0) injectorNext[i] = now + period;
        }
      }

      if (injectorPulseTargetCount > 0 &&
          (injectorPulseDone[i] < injectorPulseTargetCount || injectorOpen[i]))
        allCounted = false;

      const uint32_t edge = injectorOpen[i] ? injectorClose[i] : injectorNext[i];
      if (edge) {
        int32_t delta = (int32_t)(edge - now);
        if (delta < 20) delta = 20;
        if ((uint32_t)delta < minDelta) minDelta = (uint32_t)delta;
      }
    }

    if (allCounted) {
      for (uint8_t i = 0; i < 4; ++i) {
        digitalWrite(INJ_PINS[i], LOW);
        injectorOpen[i] = false;
      }
      injectorRunning = false;
      injectorCountDone = true;
    }
    keepRunning = injectorRunning;
  }
  portEXIT_CRITICAL(&injectorMux);

  if (keepRunning) esp_timer_start_once(injectorTimer, minDelta);
}

bool startInjectorPulse(uint16_t rpm, uint16_t pulseUs, uint8_t mask, uint32_t pulseCount) {
  if (!outputsReady() || !injectorTimer || !(mask & 0x0F)) return false;
  esp_timer_stop(injectorTimer);
  injectorsOffRaw();
  digitalWrite(PIN_RAIL, HIGH); // Connect common injector positive rail to +12V.
  portENTER_CRITICAL(&injectorMux);
  injectorRunning = false;
  injectorCountDone = false;
  injectorRpm = rpm;
  injectorPulseUs = pulseUs;
  injectorMask = mask & 0x0F;
  injectorPulseTargetCount = pulseCount;
  for (uint8_t i = 0; i < 4; ++i) {
    injectorOpen[i] = false;
    injectorNext[i] = 0;
    injectorClose[i] = 0;
    injectorPulseDone[i] = 0;
  }
  uint8_t count = 0;
  for (uint8_t i = 0; i < 4; ++i) if (injectorMask & (1U << i)) ++count;
  uint8_t ordinal = 0;
  const uint32_t now = (uint32_t)esp_timer_get_time();
  const uint32_t period = 120000000UL / max((uint32_t)100U, (uint32_t)rpm);
  for (uint8_t i = 0; i < 4; ++i) {
    if (injectorMask & (1U << i)) {
      injectorNext[i] = now + 2000U + (uint32_t)((uint64_t)period * ordinal / count);
      ++ordinal;
    }
  }
  injectorRunning = true;
  portEXIT_CRITICAL(&injectorMux);
  if (esp_timer_start_once(injectorTimer, 200U) != ESP_OK) {
    stopAllOutputs();
    faultText = "INJECTOR_TIMER_START";
    return false;
  }
  return true;
}

bool validateProgram(const ProgramData &p, String &why) {
  if (!p.stageCount || p.stageCount > MAX_STAGES) {
    why = "STAGE_COUNT";
    return false;
  }
  uint64_t total = 0;
  for (uint8_t i = 0; i < p.stageCount; ++i) {
    const ProgramStage &s = p.stages[i];
    if (s.durationMs < 1000UL || s.durationMs > 900000UL) {
      why = "STAGE_DURATION";
      return false;
    }
    total += s.durationMs;
    if (total > 3600000ULL || s.pumpPct > 100U) {
      why = "PROGRAM_LIMIT";
      return false;
    }
    if (s.type == STAGE_PUMP || s.type == STAGE_WAIT) {
      if (s.rpm || s.pulseUs || s.mask || s.pulseCount) {
        why = "STAGE_FORMAT";
        return false;
      }
    } else if (s.type == STAGE_DRAIN) {
      if (s.rpm || s.pulseUs || !s.mask || s.pumpPct || s.pulseCount) {
        why = "DRAIN_STAGE_FORMAT";
        return false;
      }
    } else if (s.type == STAGE_INJECT) {
      if (s.rpm < 300U || s.rpm > 6500U ||
          s.pulseUs < 500U || s.pulseUs > 20000U ||
          !(s.mask & 0x0F) || (s.mask & 0xF0) ||
          s.pulseCount > 100000UL) {
        why = "INJECT_STAGE";
        return false;
      }
    } else {
      why = "STAGE_TYPE";
      return false;
    }
  }
  why = "OK";
  return true;
}

void applyStage(const ProgramStage &s) {
  if (s.type == STAGE_WAIT) {
    stopAllOutputs();
    return;
  }
  if (!outputsReady()) {
    stopAllOutputs();
    runState = RUN_FAULT;
    faultText = "OUTPUTS_LOCKED";
    return;
  }
  if (s.type == STAGE_DRAIN) {
    pumpOffRaw();
    digitalWrite(PIN_RAIL, HIGH); // V5-style 2s rail bleed with pump OFF.
    for (uint8_t i = 0; i < 4; ++i)
      digitalWrite(INJ_PINS[i], (s.mask & (1U << i)) ? HIGH : LOW);
    return;
  }
  setPumpPercent(s.pumpPct);
  if (s.type == STAGE_PUMP) {
    injectorsOffRaw();
    digitalWrite(PIN_RAIL, LOW); // Pump-only stage: no injector positive feed.
    return;
  }
  if (!startInjectorPulse(s.rpm, s.pulseUs, s.mask, s.pulseCount)) {
    runState = RUN_FAULT;
    faultText = "INJECTOR_START_FAILED";
  }
}

bool startProgram(const ProgramData &p, bool flowMode) {
  String why;
  if (!validateProgram(p, why)) {
    faultText = "INVALID_" + why;
    return false;
  }
  bool needsPower = false;
  for (uint8_t i = 0; i < p.stageCount; ++i) {
    if (p.stages[i].type == STAGE_PUMP || p.stages[i].type == STAGE_INJECT ||
        p.stages[i].type == STAGE_DRAIN)
      needsPower = true;
  }
  if (needsPower && !outputsReady()) {
    faultText = "OUTPUTS_LOCKED";
    return false;
  }

  activeProgram = p;
  for (uint8_t i = 0; i < activeProgram.stageCount; ++i) {
    if (activeProgram.stages[i].type == STAGE_INJECT ||
        activeProgram.stages[i].type == STAGE_DRAIN)
      activeProgram.stages[i].mask &= healthyInjectorMask;
  }
  for (uint8_t i = 0; i < activeProgram.stageCount; ++i) {
    if (activeProgram.stages[i].type == STAGE_INJECT &&
        !activeProgram.stages[i].mask) {
      faultText = "NO_HEALTHY_INJECTOR";
      return false;
    }
  }

  stopAllOutputs();
  currentStage = 0;
  stageStartedAt = millis();
  runRemainingMs = activeProgram.stages[0].durationMs;
  expectsFlowReadings = flowMode;
  runState = RUNNING;
  screen = SCREEN_RUN;
  faultText = "NONE";
  applyStage(activeProgram.stages[0]);
  return runState == RUNNING;
}

void tickEngine() {
  if (runState != RUNNING) return;
  if (currentStage >= activeProgram.stageCount) {
    stopAllOutputs();
    runState = expectsFlowReadings ? RUN_WAIT_VOLUME : RUN_FINISHED;
    return;
  }
  const uint32_t elapsed = millis() - stageStartedAt;
  const ProgramStage &stage = activeProgram.stages[currentStage];
  runRemainingMs = elapsed >= stage.durationMs ? 0 : stage.durationMs - elapsed;

  bool pulseComplete = false;
  portENTER_CRITICAL(&injectorMux);
  pulseComplete = injectorCountDone;
  portEXIT_CRITICAL(&injectorMux);

  if (elapsed >= stage.durationMs || pulseComplete) {
    stopAllOutputs();
    ++currentStage;
    if (currentStage >= activeProgram.stageCount) {
      runState = expectsFlowReadings ? RUN_WAIT_VOLUME : RUN_FINISHED;
      runRemainingMs = 0;
      return;
    }
    stageStartedAt = millis();
    runRemainingMs = activeProgram.stages[currentStage].durationMs;
    applyStage(activeProgram.stages[currentStage]);
  }
}

// ------------------------ PROGRAM PROFILES ------------------------
ProgramData makeNormalProgram() {
  ProgramData p = {};
  p.stageCount = 14;
  p.stages[0] = {STAGE_PUMP, 0, 50, 0, 0, 0, NORMAL_PRIME_MS, 0};
  for (uint8_t i = 0; i < 12; ++i) {
    p.stages[i + 1] = {
      STAGE_INJECT, 0x0F, 50, 0,
      NORMAL_RPM[i], NORMAL_PULSE_US[i], NORMAL_STEP_MS, 0
    };
  }
  p.stages[13] = {STAGE_DRAIN, 0x0F, 0, 0, 0, 0, DRAIN_MS, 0};
  return p;
}

ProgramData makeFlowProgram() {
  ProgramData p = {};
  p.stageCount = 2U + (5U * FLOW_CYCLES);
  p.stages[0] = {STAGE_PUMP, 0, 50, 0, 0, 0, NORMAL_PRIME_MS, 0};
  for (uint8_t i = 0; i < (5U * FLOW_CYCLES); ++i) {
    const uint8_t k = i % 5U;
    p.stages[i + 1] = {
      STAGE_INJECT, 0x0F, 50, 0,
      FLOW_RPM[k], FLOW_PULSE_US[k], FLOW_STEP_MS, 0
    };
  }
  p.stages[p.stageCount - 1] = {STAGE_DRAIN, 0x0F, 0, 0, 0, 0, DRAIN_MS, 0};
  return p;
}

ProgramData makeManualProgram() {
  ProgramData p = {};
  p.stageCount = 3;
  p.stages[0] = {STAGE_PUMP, 0, manualCfg.pumpPct, 0, 0, 0, NORMAL_PRIME_MS, 0};
  p.stages[1] = {
    STAGE_INJECT, 0x0F, manualCfg.pumpPct, 0,
    manualCfg.rpm, manualCfg.pulseUs,
    (uint32_t)manualCfg.durationSec * 1000UL, 0
  };
  p.stages[2] = {STAGE_DRAIN, 0x0F, 0, 0, 0, 0, DRAIN_MS, 0};
  return p;
}

ProgramData makeLeakProgram() {
  ProgramData p = {};
  p.stageCount = 2;
  p.stages[0] = {STAGE_PUMP, 0, 100, 0, 0, 0, LEAK_PUMP_ON_MS, 0};
  p.stages[1] = {STAGE_WAIT, 0, 0, 0, 0, 0, LEAK_HOLD_MS, 0};
  return p;
}

// ------------------------ BUTTONS ------------------------
struct DebouncedButton {
  uint8_t pin;
  bool stablePressed = false;
  bool lastRaw = false;
  bool clickEvent = false;
  uint32_t changedAt = 0;

  explicit DebouncedButton(uint8_t p) : pin(p) {}

  void begin() {
    pinMode(pin, INPUT_PULLUP);
    const bool raw = digitalRead(pin) == LOW;
    stablePressed = lastRaw = raw;
    changedAt = millis();
  }

  void update() {
    const uint32_t now = millis();
    const bool raw = digitalRead(pin) == LOW;
    if (raw != lastRaw) {
      lastRaw = raw;
      changedAt = now;
    }
    if (now - changedAt >= 25U && stablePressed != raw) {
      stablePressed = raw;
      if (!stablePressed) clickEvent = true;
    }
  }

  bool takeClick() {
    const bool result = clickEvent;
    clickEvent = false;
    return result;
  }
};

DebouncedButton nextButton(PIN_NEXT);
DebouncedButton prevButton(PIN_PREV);
DebouncedButton okButton(PIN_OK);
DebouncedButton backButton(PIN_BACK);

// ------------------------ DISPLAY HELPERS ------------------------
void drawTitle(const char *rightText) {
  display.setTextSize(1);
  display.setTextColor(WHITE);
  display.setCursor(0, 0);
  display.print("INJECTOR PRO");
  display.setCursor(90, 0);
  display.print(rightText);
  display.drawFastHLine(0, 10, 128, WHITE);
}

void drawHome() {
  display.clearDisplay();
  display.setTextSize(1);
  display.setTextColor(WHITE);
  display.setCursor(21, 8);
  display.print("INJECTOR PRO");
  display.drawFastHLine(0, 21, 128, WHITE);
  display.setCursor(8, 31);
  display.print("STANDALONE MODE");
  display.setCursor(8, 48);
  display.print("OK: OPEN MENU");
  display.display();
}

void drawMenu() {
  static const char *names[4] = {
    "NORMAL WASH", "MANUAL WASH", "FLOW TEST", "LEAK TEST"
  };
  display.clearDisplay();
  drawTitle("MENU");
  display.setTextSize(1);
  display.setCursor(2, 19);
  display.print("SELECT FUNCTION");
  display.drawRect(5, 30, 118, 19, WHITE);
  display.setTextSize(1);
  display.setCursor(12, 36);
  display.print("< ");
  display.print(names[selectedMode]);
  display.print(" >");
  display.setCursor(3, 56);
  display.print("NEXT/PREV  OK:SELECT");
  display.display();
}

void drawNormalScreen() {
  display.clearDisplay();
  drawTitle("NORMAL");
  display.setCursor(3, 17);
  display.print("12-STEP CLEANING PROFILE");
  display.setCursor(3, 30);
  display.print("10s PUMP PRIME");
  display.setCursor(3, 42);
  display.print("12 x 20s INJECTION STEPS");
  display.setCursor(3, 57);
  display.print("OK: CHECK / START");
  display.display();
}

void drawManualScreen() {
  static const char *labels[4] = {"RPM", "PULSE US", "TIME SEC", "PUMP %"};
  const uint16_t values[4] = {
    manualCfg.rpm, manualCfg.pulseUs, manualCfg.durationSec, manualCfg.pumpPct
  };
  display.clearDisplay();
  drawTitle("MANUAL");
  display.setCursor(3, 17);
  display.print("SET ");
  display.print(labels[manualField]);
  display.setTextSize(2);
  display.setCursor(7, 31);
  display.print(values[manualField]);
  display.setTextSize(1);
  display.setCursor(3, 57);
  display.print("NEXT/PREV:VALUE OK:NEXT");
  display.display();
}

void drawFlowScreen() {
  display.clearDisplay();
  drawTitle("FLOW");
  display.setCursor(3, 18);
  display.print("5 RPM/PULSE LEVELS");
  display.setCursor(3, 31);
  display.print("4 CYCLES / 60 SECONDS");
  display.setCursor(3, 45);
  display.print("ENTER VOLUME AFTER TEST");
  display.setCursor(3, 58);
  display.print("OK: CHECK / START");
  display.display();
}

void drawLeakScreen(bool secondReading) {
  display.clearDisplay();
  drawTitle(secondReading ? "LEAK P2" : "LEAK P1");
  display.setCursor(3, 18);
  display.print(secondReading ? "READ GAUGE AFTER HOLD" : "SET REFERENCE GAUGE");
  display.setTextSize(2);
  display.setCursor(7, 31);
  const int16_t value = secondReading ? pressureP2X100 : pressureP1X100;
  display.print(value / 100);
  display.print('.');
  if (abs(value % 100) < 10) display.print('0');
  display.print(abs(value % 100));
  display.setTextSize(1);
  display.setCursor(3, 57);
  display.print("NEXT/PREV:0.05 BAR OK:CONT");
  display.display();
}

void drawLeakResult() {
  display.clearDisplay();
  drawTitle("RESULT");
  const int16_t drop = pressureP1X100 - pressureP2X100;
  display.setCursor(3, 20);
  display.print("P1: ");
  display.print(pressureP1X100 / 100.0f, 2);
  display.print(" BAR");
  display.setCursor(3, 34);
  display.print("P2: ");
  display.print(pressureP2X100 / 100.0f, 2);
  display.print(" BAR");
  display.setCursor(3, 48);
  display.print("DROP: ");
  display.print(drop / 100.0f, 2);
  display.print(" BAR");
  display.setCursor(3, 60);
  display.print("OK/BACK: MENU");
  display.display();
}

void drawResistanceMeasure(uint8_t channel, uint32_t elapsed, uint16_t valueX10) {
  display.clearDisplay();
  drawTitle("R CHECK");
  display.setCursor(3, 19);
  display.print("MEASURING INJECTOR ");
  display.print(channel + 1);
  display.setTextSize(2);
  display.setCursor(7, 33);
  if (valueX10 == 65535U) display.print("OPEN");
  else {
    display.print(valueX10 / 10);
    display.print('.');
    display.print(valueX10 % 10);
  }
  display.setTextSize(1);
  display.setCursor(3, 58);
  display.print("100ms TEST  ");
  display.print(min(elapsed, RES_TEST_MS));
  display.print("ms");
  display.display();
}

void drawResistanceResults() {
  display.clearDisplay();
  drawTitle("OHMS");
  for (uint8_t i = 0; i < 4; ++i) {
    const uint8_t y = 14U + i * 12U;
    display.setCursor(2, y);
    display.print("INJ");
    display.print(i + 1);
    display.print(": ");
    if (resistanceStatus[i] == RES_OPEN) display.print("OPEN");
    else if (resistanceStatus[i] == RES_SHORT) display.print("SHORT");
    else {
      display.print(resistanceX10[i] / 10);
      display.print('.');
      display.print(resistanceX10[i] % 10);
      display.print("R ");
      display.print(resistanceStatus[i] == RES_OK ? "OK" : "BAD");
    }
  }
  display.setCursor(2, 60);
  display.print("OK:CONTINUE  BACK:CANCEL");
  display.display();
}

void drawRunScreen() {
  display.clearDisplay();
  drawTitle("RUN");
  display.setCursor(3, 18);
  display.print("STAGE ");
  display.print(currentStage + 1);
  display.print('/');
  display.print(activeProgram.stageCount);
  display.setCursor(3, 33);
  display.print("REMAIN ");
  display.print((runRemainingMs + 999UL) / 1000UL);
  display.print(" SEC");
  display.setCursor(3, 48);
  const ProgramStage &s = activeProgram.stages[currentStage];
  if (s.type == STAGE_PUMP) display.print("PUMP PRIME");
  else if (s.type == STAGE_WAIT) display.print("PRESSURE HOLD");
  else if (s.type == STAGE_DRAIN) display.print("PRESSURE BLEED");
  else {
    display.print(s.rpm);
    display.print(" RPM / ");
    display.print(s.pulseUs);
    display.print(" us");
  }
  display.setCursor(3, 60);
  display.print("BACK: STOP");
  display.display();
}

void drawFlowValues() {
  display.clearDisplay();
  drawTitle("VOLUME");
  display.setCursor(3, 18);
  display.print("INJECTOR ");
  display.print(flowChannel + 1);
  display.setTextSize(2);
  display.setCursor(7, 32);
  display.print(flowVolumeX10[flowChannel] / 10);
  display.print('.');
  display.print(flowVolumeX10[flowChannel] % 10);
  display.setTextSize(1);
  display.setCursor(65, 42);
  display.print("mL");
  display.setCursor(3, 58);
  display.print("NEXT/PREV:VALUE OK:NEXT");
  display.display();
}

void drawDone() {
  display.clearDisplay();
  drawTitle("DONE");
  display.setCursor(6, 27);
  display.print("OPERATION COMPLETE");
  display.setCursor(6, 51);
  display.print("OK/BACK: MENU");
  display.display();
}

void drawLocked() {
  display.clearDisplay();
  drawTitle("LOCKED");
  display.setCursor(3, 19);
  display.print(faultText.substring(0, 20));
  display.setCursor(3, 34);
  display.print("12V POWER OUTPUTS OFF");
  display.setCursor(3, 49);
  display.print("SAFETY CHECK REQUIRED");
  display.setCursor(3, 61);
  display.print("BACK: MENU");
  display.display();
}

void showCurrentScreen() {
  switch (screen) {
    case SCREEN_HOME: drawHome(); break;
    case SCREEN_MENU: drawMenu(); break;
    case SCREEN_NORMAL: drawNormalScreen(); break;
    case SCREEN_MANUAL: drawManualScreen(); break;
    case SCREEN_FLOW: drawFlowScreen(); break;
    case SCREEN_LEAK_P1: drawLeakScreen(false); break;
    case SCREEN_LEAK_P2: drawLeakScreen(true); break;
    case SCREEN_LEAK_RESULT: drawLeakResult(); break;
    case SCREEN_RES_MEASURE: break; // Updated directly during sampling.
    case SCREEN_RES_RESULT: drawResistanceResults(); break;
    case SCREEN_RUN: drawRunScreen(); break;
    case SCREEN_FLOW_VALUES: drawFlowValues(); break;
    case SCREEN_DONE: drawDone(); break;
    case SCREEN_LOCKED: drawLocked(); break;
  }
}

// ------------------------ RESISTANCE CHECK SEQUENCE ------------------------
bool runResistanceCheck(uint8_t mode) {
  if (!resistanceTestReady()) {
    faultText = "RESISTANCE_CHECK_LOCKED";
    screen = SCREEN_LOCKED;
    return false;
  }

  pendingMode = mode;
  stopAllOutputs();
  digitalWrite(PIN_RAIL, LOW); // Relay OFF selects NC sense path, never +12V.
  for (uint8_t i = 0; i < 4; ++i) {
    pinMode(INJ_PINS[i], OUTPUT);
    digitalWrite(INJ_PINS[i], LOW);
    resistanceX10[i] = 0;
    resistanceStatus[i] = RES_OPEN;
  }

  screen = SCREEN_RES_MEASURE;
  healthyInjectorMask = 0;

  for (uint8_t channel = 0; channel < 4; ++channel) {
    // Exactly one low-side MOSFET is turned on for this 100ms measurement.
    digitalWrite(PIN_RAIL, LOW);
    for (uint8_t i = 0; i < 4; ++i) digitalWrite(INJ_PINS[i], LOW);

    drawResistanceMeasure(channel, 0, 0); // OLED transfer is before the timed MOSFET pulse.
    uint32_t samples[24] = {0};
    uint8_t sampleCount = 0;
    uint32_t lastSampleAt = 0;
    digitalWrite(INJ_PINS[channel], HIGH); // One injector low-side MOSFET, one 100ms test pulse.
    const uint32_t started = millis();
    while ((uint32_t)(millis() - started) < RES_TEST_MS) {
      const uint32_t now = millis();
      if ((!lastSampleAt || (uint32_t)(now - lastSampleAt) >= RES_SAMPLE_INTERVAL_MS) &&
          sampleCount < 24U) {
        samples[sampleCount++] = analogReadMilliVolts(PIN_RES);
        lastSampleAt = now;
      }
      delay(1);
    }
    digitalWrite(INJ_PINS[channel], LOW);

    if (!sampleCount) {
      resistanceX10[channel] = 65535U;
      resistanceStatus[channel] = RES_OPEN;
    } else {
      for (uint8_t i = 1; i < sampleCount; ++i) {
        const uint32_t value = samples[i];
        int8_t j = (int8_t)i - 1;
        while (j >= 0 && samples[(uint8_t)j] > value) {
          samples[(uint8_t)j + 1] = samples[(uint8_t)j];
          --j;
        }
        samples[(uint8_t)j + 1] = value;
      }
      const uint8_t trim = sampleCount / 4U;
      uint64_t sum = 0;
      uint8_t used = 0;
      for (uint8_t i = trim; i < (uint8_t)(sampleCount - trim); ++i) {
        sum += samples[i];
        ++used;
      }
      const uint32_t averageMv = used ? (uint32_t)(sum / used) : samples[sampleCount / 2U];
      resistanceX10[channel] = resistanceFromMv(averageMv);
      resistanceStatus[channel] = classifyResistance(resistanceX10[channel]);
    }
    drawResistanceMeasure(channel, RES_TEST_MS, resistanceX10[channel]);

    if (resistanceStatus[channel] == RES_OK)
      healthyInjectorMask |= (uint8_t)(1U << channel);
  }

  // End every resistance test with relay OFF and all injector gates LOW.
  stopAllOutputs();
  resistanceMeasuredThisBoot = true;
  saveResistanceResults();
  screen = SCREEN_RES_RESULT;
  return true;
}

// ------------------------ LOCAL START FLOW ------------------------
bool startSelectedProgram(uint8_t mode) {
  if (!resistanceMeasuredThisBoot) {
    faultText = "RESISTANCE_CHECK_REQUIRED";
    screen = SCREEN_LOCKED;
    return false;
  }
  if (mode != 3 && healthyInjectorMask == 0) {
    faultText = "NO_HEALTHY_INJECTOR";
    screen = SCREEN_LOCKED;
    return false;
  }

  ProgramData p = {};
  bool flowMode = false;
  if (mode == 0) p = makeNormalProgram();
  else if (mode == 1) p = makeManualProgram();
  else if (mode == 2) { p = makeFlowProgram(); flowMode = true; }
  else if (mode == 3) p = makeLeakProgram();
  else {
    faultText = "UNKNOWN_MODE";
    screen = SCREEN_LOCKED;
    return false;
  }

  if (!startProgram(p, flowMode)) {
    screen = SCREEN_LOCKED;
    return false;
  }
  return true;
}

// ------------------------ UI INPUT ------------------------
void saveManualSettings();

void handleUiInput() {
  nextButton.update();
  prevButton.update();
  okButton.update();
  backButton.update();

  const bool next = nextButton.takeClick();
  const bool prev = prevButton.takeClick();
  const bool ok = okButton.takeClick();
  const bool back = backButton.takeClick();

  switch (screen) {
    case SCREEN_HOME:
      if (ok) screen = SCREEN_MENU;
      break;

    case SCREEN_MENU:
      if (next) selectedMode = (selectedMode + 1U) % 4U;
      if (prev) selectedMode = (selectedMode + 3U) % 4U;
      if (ok) {
        if (selectedMode == 0) screen = SCREEN_NORMAL;
        else if (selectedMode == 1) { manualField = 0; screen = SCREEN_MANUAL; }
        else if (selectedMode == 2) screen = SCREEN_FLOW;
        else { pressureP1X100 = 500; pressureP2X100 = 500; screen = SCREEN_LEAK_P1; }
      }
      if (back) screen = SCREEN_MENU;
      break;

    case SCREEN_NORMAL:
      if (ok) runResistanceCheck(0);
      if (back) screen = SCREEN_MENU;
      break;

    case SCREEN_MANUAL:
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
        else {
          manualField = 0;
          saveManualSettings();
          runResistanceCheck(1);
        }
      }
      if (back) {
        if (manualField > 0) --manualField;
        else screen = SCREEN_MENU;
      }
      break;

    case SCREEN_FLOW:
      if (ok) runResistanceCheck(2);
      if (back) screen = SCREEN_MENU;
      break;

    case SCREEN_LEAK_P1:
      if (next) pressureP1X100 = min((int16_t)1000, (int16_t)(pressureP1X100 + 5));
      if (prev) pressureP1X100 = max((int16_t)0, (int16_t)(pressureP1X100 - 5));
      if (ok) runResistanceCheck(3);
      if (back) screen = SCREEN_MENU;
      break;

    case SCREEN_RES_MEASURE:
      break;

    case SCREEN_RES_RESULT:
      if (back) screen = SCREEN_MENU;
      else if (ok) startSelectedProgram(pendingMode);
      break;

    case SCREEN_RUN:
      if (back) {
        stopAllOutputs();
        runState = RUN_IDLE;
        screen = SCREEN_MENU;
      }
      break;

    case SCREEN_FLOW_VALUES:
      if (next) flowVolumeX10[flowChannel] =
        min((uint16_t)9999, (uint16_t)(flowVolumeX10[flowChannel] + 1U));
      if (prev && flowVolumeX10[flowChannel] > 0) --flowVolumeX10[flowChannel];
      if (ok) {
        if (flowChannel < 3) ++flowChannel;
        else screen = SCREEN_DONE;
      }
      if (back) {
        if (flowChannel > 0) --flowChannel;
        else screen = SCREEN_MENU;
      }
      break;

    case SCREEN_LEAK_P2:
      if (next) pressureP2X100 = min((int16_t)1000, (int16_t)(pressureP2X100 + 5));
      if (prev) pressureP2X100 = max((int16_t)0, (int16_t)(pressureP2X100 - 5));
      if (ok) screen = SCREEN_LEAK_RESULT;
      if (back) screen = SCREEN_MENU;
      break;

    case SCREEN_LEAK_RESULT:
    case SCREEN_DONE:
      if (ok || back) screen = SCREEN_MENU;
      break;

    case SCREEN_LOCKED:
      if (ok || back) screen = SCREEN_MENU;
      break;

    default:
      screen = SCREEN_MENU;
      break;
  }
}

// ------------------------ SETUP / LOOP ------------------------
void loadManualSettings() {
  if (!settingsPrefs.begin("injmanual", true)) return;
  if (settingsPrefs.getBytesLength("manual") == sizeof(manualCfg))
    settingsPrefs.getBytes("manual", &manualCfg, sizeof(manualCfg));
  settingsPrefs.end();
  manualCfg.rpm = constrain(manualCfg.rpm, (uint16_t)300, (uint16_t)6500);
  manualCfg.pulseUs = constrain(manualCfg.pulseUs, (uint16_t)500, (uint16_t)20000);
  manualCfg.durationSec = constrain(manualCfg.durationSec, (uint16_t)10, (uint16_t)900);
  manualCfg.pumpPct = constrain(manualCfg.pumpPct, (uint8_t)0, (uint8_t)100);
}

void saveManualSettings() {
  if (!settingsPrefs.begin("injmanual", false)) return;
  settingsPrefs.putBytes("manual", &manualCfg, sizeof(manualCfg));
  settingsPrefs.end();
}

void setup() {
  // Power outputs are made safe before any peripheral is initialized.
  for (uint8_t i = 0; i < 4; ++i) {
    pinMode(INJ_PINS[i], OUTPUT);
    digitalWrite(INJ_PINS[i], LOW);
  }
  pinMode(PIN_PUMP, OUTPUT);
  pinMode(PIN_RAIL, OUTPUT);
  digitalWrite(PIN_PUMP, LOW);
  digitalWrite(PIN_RAIL, LOW);

  pinMode(PIN_RES, INPUT);
  analogSetPinAttenuation(PIN_RES, ADC_6db);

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

  loadManualSettings();
  loadLastResistanceResults();

  pumpAttached = ledcAttach(PIN_PUMP, PUMP_PWM_HZ, PUMP_PWM_BITS);
  pumpOffRaw();

  esp_timer_create_args_t timerArgs = {};
  timerArgs.callback = &injectorTimerCallback;
  timerArgs.name = "inj_pulse";
  if (esp_timer_create(&timerArgs, &injectorTimer) != ESP_OK) {
    injectorTimer = nullptr;
    faultText = "INJECTOR_TIMER_INIT";
  }

  screen = SCREEN_MENU; // V5-style direct function selector at boot.
  showCurrentScreen();
}

void loop() {
  handleUiInput();
  tickEngine();

  if (runState == RUN_WAIT_VOLUME && screen == SCREEN_RUN) {
    runState = RUN_IDLE;
    flowChannel = 0;
    screen = SCREEN_FLOW_VALUES;
  } else if (runState == RUN_FINISHED && screen == SCREEN_RUN) {
    runState = RUN_IDLE;
    screen = (pendingMode == 3) ? SCREEN_LEAK_P2 : SCREEN_DONE;
    saveManualSettings();
  } else if (runState == RUN_FAULT && screen != SCREEN_LOCKED) {
    stopAllOutputs();
    screen = SCREEN_LOCKED;
  }

  static uint32_t lastDraw = 0;
  if ((uint32_t)(millis() - lastDraw) >= 120U) {
    lastDraw = millis();
    showCurrentScreen();
  }
  delay(2);
}
