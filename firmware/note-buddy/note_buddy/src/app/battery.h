#pragma once

void  batteryInit();
float readBatteryVoltage();
int   batteryPercentFromVoltage(float v);

// One ADC pass yields both the level and the charge state.  Asking separately
// costs another ~32 ms of blocking, because readBatteryVoltage() averages 16
// samples with a 2 ms delay each and the display repaints at 10 Hz.
struct BatteryStatus {
  int  percent;    // 0..100, or -1 when the ADC reads nothing
  bool charging;
};

BatteryStatus readBatteryStatus();
int   readBatteryPercent();
bool  isBatteryCharging();
void  drawBatteryRing(int percent);
