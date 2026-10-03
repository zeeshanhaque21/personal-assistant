#pragma once

void resetActivity();
void enterUltraSleep();

// Called before display/audio/SD/radios are initialized. An empty timer wake
// returns directly to button-only sleep, unless USB or OTA needs a normal boot.
void sleepBoot(bool sweepReturned);
void syncReconcilePending(unsigned pending);
void syncResetRetries(unsigned pending);
void syncAttemptFailed(unsigned pending);
bool syncOfferOnWake();
unsigned syncFailureCount();
uint32_t syncRetrySeconds();

// Call once per loop() tick from STATE_IDLE:
void checkBatteryWarning();   // samples ADC, shows/clears low-bat overlay
void checkAutoSleep();        // triggers enterUltraSleep() after ULTRA_SLEEP_MS of inactivity
