#pragma once
#include <Arduino.h>

static constexpr uint8_t INJPRO_PROGRAM_MAX_STAGES = 22;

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
  ProgramStage stages[INJPRO_PROGRAM_MAX_STAGES];
};
