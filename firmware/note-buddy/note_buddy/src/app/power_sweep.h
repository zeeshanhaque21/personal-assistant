#pragma once
#include <stdint.h>

// Opt-in diagnostic. Deep sleep is last, so USB stays off until the run ends.
void runPowerSweep(uint32_t stepSeconds = 60);
bool powerSweepBoot();             // release held rails before normal setup
bool powerSweepShowResult();       // report once after display/SD setup
void powerSweepPrintResult();      // replay the last report over serial
