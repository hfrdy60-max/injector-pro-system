/*
 * INJECTOR PRO - LOW-VOLTAGE GPIO LED DIAGNOSTIC
 * Board: ESP32 DevKit V1
 *
 * IMPORTANT:
 * 1) Disconnect the 12V supply from the pump/injector/relay power stage.
 * 2) Power the ESP32 only from USB for this test.
 * 3) Each LED must have its own 330R to 1K series resistor.
 * 4) LED wiring: GPIO -> resistor -> LED anode; LED cathode -> GND.
 * 5) GPIO15 (relay) is intentionally excluded because it is an ESP32
 *    strapping pin and an attached LED can affect boot strapping.
 *
 * This sketch is a diagnostic only. It does NOT run Wi-Fi, wash programs,
 * injectors or pump control. Never use it with the 12V power stage energized.
 */

#include <Arduino.h>

static constexpr uint8_t LED_PINS[] = {
  25, // Injector 1 signal
  26, // Injector 2 signal
  27, // Injector 3 signal
  14, // Injector 4 signal
  32  // Pump signal (12V power stage MUST be disconnected)
};

static constexpr uint8_t LED_COUNT = sizeof(LED_PINS) / sizeof(LED_PINS[0]);
static constexpr uint32_t STEP_MS = 1000;

void allOff() {
  for (uint8_t i = 0; i < LED_COUNT; ++i) {
    digitalWrite(LED_PINS[i], LOW);
  }
}

void setup() {
  // Establish LOW output states immediately after configuring each pin.
  for (uint8_t i = 0; i < LED_COUNT; ++i) {
    digitalWrite(LED_PINS[i], LOW);
    pinMode(LED_PINS[i], OUTPUT);
    digitalWrite(LED_PINS[i], LOW);
  }
  allOff();
}

void loop() {
  // Walk each channel individually.
  for (uint8_t i = 0; i < LED_COUNT; ++i) {
    allOff();
    digitalWrite(LED_PINS[i], HIGH);
    delay(STEP_MS);
    digitalWrite(LED_PINS[i], LOW);
    delay(250);
  }

  // Brief simultaneous indication of all five tested GPIOs.
  for (uint8_t i = 0; i < LED_COUNT; ++i) {
    digitalWrite(LED_PINS[i], HIGH);
  }
  delay(1000);
  allOff();
  delay(1000);
}
