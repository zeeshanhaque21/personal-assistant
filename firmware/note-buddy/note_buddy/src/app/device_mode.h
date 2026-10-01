#pragma once
#include <string.h>

enum class DeviceMode { Standby, AlwaysOn };
inline const char* deviceModeName(DeviceMode mode) {
  return mode == DeviceMode::AlwaysOn ? "always_on" : "standby";
}
inline bool parseDeviceMode(const char* value, DeviceMode& mode) {
  if (!value) return false;
  if (!strcmp(value, "standby")) { mode = DeviceMode::Standby; return true; }
  if (!strcmp(value, "always_on")) { mode = DeviceMode::AlwaysOn; return true; }
  return false;
}
// Called only by the application owner, never by a NimBLE callback.
bool setDeviceMode(DeviceMode mode);
void serviceTransferControls(); // application-owner button ticks during a completed-file stream
