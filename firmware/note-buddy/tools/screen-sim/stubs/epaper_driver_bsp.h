// Host stand-in for the e-paper driver: a 200x200 1bpp buffer (1 = white), no panel.
#pragma once
#include <cstdint>
#include <cstring>

typedef enum {
  DRIVER_COLOR_WHITE = 0xff,
  DRIVER_COLOR_BLACK = 0x00,
} COLOR_IMAGE;

class epaper_driver_display {
 public:
  void EPD_Init() {}
  void EPD_Init_Partial() {}
  void EPD_Clear() { memset(buffer_, 0xff, sizeof(buffer_)); }
  void EPD_Display() {}
  void EPD_DisplayPartBaseImage() {}
  void EPD_DisplayPart() {}
  void EPD_DisplayPartTrigger() {}
  bool EPD_IsBusy() { return false; }
  void EPD_Sleep() {}
  uint8_t* getBuffer() { return buffer_; }
  int getWidth() { return 200; }
  int getHeight() { return 200; }

 private:
  uint8_t buffer_[200 * 200 / 8];
};
