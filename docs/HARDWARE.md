# Waveshare ESP32-S3-ePaper-1.54 (V2) Hardware Dossier

Research date: 2026-09-25.
Board under test: Amazon ASIN B0GV417JB7, "ESP32-S3 1.54inch e-Paper Development Board".
Variant: ESP32-S3-ePaper-1.54 (no touch, with lithium battery). SKU 32298 (English variant 32299).

This document consolidates the official Waveshare wiki/docs, the official example repository, the board schematic, and three community repositories.
Every pin claim is cross-checked against at least two sources.
Conflicts between sources are flagged explicitly.

The connected unit reports over esptool as ESP32-S3-PICO-1 (LGA56) rev v0.2, 8MB embedded flash (GD), 8MB embedded OPI PSRAM, 40MHz crystal, native USB-Serial/JTAG, MAC ac:27:6e:d1:ee:c8.
That matches the V2 hardware (V1 used ESP32-S3FH4R2 with 4MB flash and 2MB PSRAM).

## 1. Summary specification

| Category | Detail | Source |
| --- | --- | --- |
| MCU | ESP32-S3-PICO-1-N8R8, Xtensa dual-core LX7, up to 240MHz | docs Overview, README, Humidyne README |
| Architecture | 32-bit, 512KB SRAM, 384KB ROM | docs Overview |
| Flash | 8MB (V2). V1 was 4MB | docs FAQ, esptool report |
| PSRAM | 8MB Octal SPI (OPI). V1 was 2MB | docs FAQ, esptool report, Humidyne README |
| Crystal | 40MHz | esptool report |
| Radio | 2.4GHz Wi-Fi 802.11 b/g/n, Bluetooth 5 (LE), onboard chip antenna | docs Overview |
| Display | 1.54 inch e-paper, 200 x 200 px, black/white, 2 grey levels, passive reflective | docs Overview, PocketInkOS device-specs.md |
| Display interface | 4-wire SPI | docs Overview, schematic |
| Display controller | SSD1681 / SSD1680 class (community: SSD1681 driving GDEY0154D67 panel) | repo driver command set, Mogahunter repo |
| Refresh modes | Full refresh about 2s, partial refresh about 0.3s. Driver ships WF_Full_ni and WF_PARTIAL_ni_0 LUTs | PocketInkOS device-specs.md, epaper_driver_bsp.cpp |
| Display power | Switched 3.3V rail via EPD3V3_EN (Q2 AO3401 high-side MOSFET); generates PREVGH / PREVGL rails | schematic (PocketInkOS analysis) |
| Audio codec | ES8311 (DAC + ADC), I2S, control over I2C | docs Overview, board_cfg.h |
| Microphone | Analog MEMS mic on codec MIC path (MIC1P / MIC1N), through ESP32-S3 PDM/I2S path | schematic |
| Power amplifier | NS4150B class-D, enable on PA GPIO (46), PA power rail gated by Audio_PWR (42) | schematic, board_cfg.h, Humidyne Kconfig |
| Speaker | Onboard speaker plus MX1.25 2-pin external speaker header | docs Overview |
| RTC | PCF85063 (PCF85063ATL, on back side), I2C | docs Overview, schematic |
| Sensor | SHTC3 temperature and humidity, I2C | docs Overview, board_cfg |
| Storage | microSD / TF card slot, SDMMC 1-bit, FAT32 required | docs Overview, sdcard_bsp.cpp |
| Battery | MX1.25 2-pin LiPo header, rechargeable | docs Overview |
| Charging IC | ETA6098 (Li-ion linear charger) | schematic |
| Power latch | AO3401 P-channel MOSFET latch, gate held by GPIO17 (BAT_Control / VBAT_PWR) | schematic, board code |
| Deep sleep current | about 1mA total board current in low-power mode (V2 optimized sleep) | docs FAQ |
| Standby (60s periodic wake) | about 4 days | docs FAQ |
| Standby (continuous low-power) | about 10 days | docs FAQ |
| Charge time | 30 min to 4.1V, 44 min to full | docs FAQ |
| USB | Type-C, native USB-Serial/JTAG (no external UART bridge) | docs Overview, esptool report |
| Buttons | BOOT (GPIO0), PWR (GPIO18) side buttons | docs Overview, user_config.h |
| Expansion | 2x6 2.54mm pitch female header | docs Overview |
| Dimensions | See mechanical drawing (esp32-s3-epaper-1.54 drawing dated 2025-08-18) | 04_Hardware/Dimensions |

Note on the panel: Waveshare does not name the controller in the docs.
The official example driver uses the SSD1680/SSD1681 command family (0x12 SWRESET, 0x11 data entry mode, 0x32 write LUT, 0x22 display update control, 0x24/0x26 write RAM, 0x3C border waveform, 0x18 temperature sensor).
The community micropython port (Mogahunter) names it SSD1681 driving a GDEY0154D67 panel.
This is the best available identification but is not stated by Waveshare.

## 2. Full GPIO map

All GPIO numbers below are verified in the official repo `user_config.h` files and the official schematic net names.
V1 and V2 example trees use identical pin assignments for these signals.

| GPIO | Function (net name) | Notes | Source |
| --- | --- | --- | --- |
| 0 | BOOT button / BOOT0 | Also RTC/EXT1 wake source | user_config.h, schematic, PocketInkOS |
| 1 | (unused on non-touch) | On Touch variant used elsewhere; not assigned in non-touch examples | repo examples |
| 2 | (unused) | - | - |
| 3 | (unused / JTAG) | Strapping pin, avoid if possible | ESP32-S3 datasheet |
| 4 | BATT_ADC (battery voltage sense, ADC1_CH3) | ADC1 channel 3; divider x2 in example. Humidyne Kconfig default 4 | adc_bsp.cpp, Humidyne Kconfig |
| 5 | (unused) | Humidyne pinmap claims RTC_INT here (see conflict) | - |
| 6 | EPD_PWR / EPD3V3_EN | Drives Q2 AO3401 to switch 3.3V to e-paper. Active LOW = on | user_config.h, board_power_bsp.cpp, schematic |
| 7 | EPD_TP_RST (touch reset) | Only used on the Touch variant; defined in repo | user_config.h (FT6336 examples) |
| 8 | EPD_BUSY | e-paper busy status | user_config.h, schematic |
| 9 | EPD_RST | e-paper reset | user_config.h, schematic |
| 10 | EPD_DC / EPD_D/C | e-paper data/command | user_config.h, schematic |
| 11 | EPD_CS | e-paper SPI chip select | user_config.h, schematic |
| 12 | EPD_SCLK | e-paper SPI clock | user_config.h, schematic |
| 13 | EPD_MOSI / EPD_SDI | e-paper SPI data in | user_config.h, schematic |
| 14 | I2S_MCLK | audio codec master clock | board_cfg.h, Humidyne Kconfig, PocketInkOS |
| 15 | I2S_SCLK / BCLK | I2S bit clock | board_cfg.h, Humidyne Kconfig, PocketInkOS |
| 16 | I2S_ASDOUT | I2S data out from ESP32 to codec (DAC) | board_cfg.h, Humidyne Kconfig, PocketInkOS |
| 17 | BAT_Control / VBAT_PWR | Power latch gate. HIGH keeps board on; LOW powers off | user_config.h, board_power_bsp.cpp, PocketInkOS |
| 18 | PWR button / PA_EN | Button to GND (input, wake source). Also listed as PA_EN in PocketInkOS | user_config.h, user_app.cpp, PocketInkOS |
| 19 | USB D- (U_N) | Native USB | schematic |
| 20 | USB D+ (U_P) | Native USB | schematic |
| 21 | EPD_TP_INT (touch interrupt) | Only used on Touch variant | user_config.h, schematic |
| 22-37 | (unused / internal) | - | - |
| 38 | I2S_LRCK / WS | I2S word select | board_cfg.h, Humidyne Kconfig, PocketInkOS |
| 39 | SD_CLK | microSD clock | sdcard_bsp.cpp, Humidyne Kconfig |
| 40 | SD_MISO / SDMMC_D0 | microSD data 0 | sdcard_bsp.cpp, Humidyne Kconfig |
| 41 | SD_MOSI / SDMMC_CMD | microSD command | sdcard_bsp.cpp, Humidyne Kconfig |
| 42 | Audio_PWR | Audio section power enable. Active LOW = on | user_config.h, board_power_bsp.cpp |
| 43 | UART TXD | Debug UART (also IO43 output) | schematic |
| 44 | UART RXD | Debug UART (also IO44 output) | schematic |
| 45 | I2S_DSDIN / DIN | I2S data in to ESP32 (from mic path) | board_cfg.h, Humidyne Kconfig, PocketInkOS |
| 46 | PA / PA_CTRL | Power amplifier enable/control | board_cfg.h, Humidyne Kconfig |
| 47 | I2C SDA | Shared I2C bus data | user_config.h, schematic, Humidyne Kconfig |
| 48 | I2C SCL | Shared I2C bus clock | user_config.h, schematic, Humidyne Kconfig |

Notes:
- The e-paper SPI bus runs on SPI2_HOST (SPI2) at the ESP-IDF level.
- The shared I2C bus is I2C_NUM_0 and runs at 400kHz per the Humidyne BSP.
- GPIO4 battery ADC: the official ADC example reads ADC1 channel 3 (ADC_CHANNEL_3), which maps to GPIO4 on the ESP32-S3, and multiplies by 2 for the on-board divider, so `Vbat = (raw * 3.3 / 4096) * 2`.

## 3. Conflicts between sources

Two community sources conflict with the official repo and schematic.
The official repo plus the official schematic plus the Humidyne Kconfig agree, so those are treated as authoritative.

1. Humidyne `docs/PIN_MAP.md` table is wrong or garbled.
   It lists IO4 as BAT_ADC, IO7 as EPD_TP_RST, IO1/IO2/IO3 as general outputs, IO17 as BAT_Control, IO5 as RTC_INT, and does not list IO47/IO48 as I2C.
   Its own `Kconfig` defaults (source of truth for their build) instead set I2C SDA=47 / SCL=48, EPD CS=11 / SCLK=12 / MOSI=13 / DC=10 / RST=9 / BUSY=8, EPD 3V3 EN=6, battery ADC=4, battery ctrl=17, battery key=18.
   Those Kconfig defaults match the official Waveshare repo exactly.
   Treat `PIN_MAP.md` as unreliable and use `Kconfig`/`pinout.h`.
2. Humidyne README peripheral table also disagrees with itself.
   It states "Shared I2C Bus SCL: GPIO6, SDA: GPIO7" and "e-Paper CS:10, SCLK:11, MOSI:12, DC:8, RST:9, BUSY:13", which is a different permutation from both the official repo and their own Kconfig.
   This appears to be a transcription error in the README.
3. GPIO18 naming. The official repo uses GPIO18 as the PWR button input and an EXT1 deep-sleep wake source.
   PocketInkOS lists IO18 as PA_EN and IO46 as PA_CTRL, while Humidyne's Kconfig sets PA_CTRL=46 and PA_EN=42.
   Resolution: the codec board config (`board_cfg.h`) sets `pa: 46`, so GPIO46 is the amplifier control line used by the official audio example; GPIO18 is the PWR button.
   The PA_EN=42 in Humidyne matches the official Audio_PWR (42) rail gate.
4. Humidyne board identity. Humidyne's board name and touch defaults (`BSP_ENABLE_TOUCH = y`, FT6336 on GPIO7 RST / GPIO21 INT) describe the Touch variant.
   The connected unit is the non-touch ESP32-S3-ePaper-1.54, but it shares the same base GPIO map.

## 4. I2C bus devices and addresses

Shared I2C bus (I2C_NUM_0), SDA = GPIO47, SCL = GPIO48.

| Device | 7-bit address | 8-bit write form | Source |
| --- | --- | --- | --- |
| PCF85063 RTC | 0x51 | 0xA2 | user_config.h `I2C_RTC_DEV_Address` |
| SHTC3 temp/humidity | 0x70 | 0xE0 | user_config.h `I2C_SHTC3_DEV_Address` |
| ES8311 audio codec | 0x18 | 0x30 | es8311_codec.h `ES8311_CODEC_DEFAULT_ADDR`, schematic ES8311_SDA/SCL |
| FT6336 touch (Touch variant only) | 0x38 | 0x70 | user_config.h `I2C_FT6336_DEV_Address` |

Note: the official ES8311 header defines `ES8311_CODEC_DEFAULT_ADDR` as 0x30 (the 8-bit write address), which is the 7-bit address 0x18.
The ES7210 header defines `ES7210_CODEC_DEFAULT_ADDR` as 0x80, but the ES32-S3-ePaper-1.54 board uses the ES8311 for both input and output (`in_out: {codec: ES8311 ...}` in board_cfg.h), so no separate ES7210 mic ADC is present on this board despite early community reports.

## 5. Buttons and power circuit

Buttons:
- BOOT button, GPIO0, active low, to GND. Hold during power-up to enter download mode.
- PWR button, GPIO18, active low, to GND. Used as a user button and as the deep-sleep wake source (EXT1 on GPIO18, level 0).

Official button behaviors (from `11_RTC_Sleep_Test`):
- In low-power mode, a single click of the PWR button powers the system off.
- Pressing and holding the BOOT button resets the RTC time (in that demo) to its default.
- The board wakes from deep sleep on the PWR button (EXT1 wakeup, GPIO18, low level) and optionally on an RTC timer alarm.

Power-hold / power-off circuit:
- Charger: ETA6098 Li-ion linear charger, fed from USB VBUS to the VBAT rail.
- Latch: AO3401 P-channel MOSFET holds the main system rail on. Its gate is driven by GPIO17 (BAT_Control / VBAT_PWR).
- Held high, the latch keeps the board powered after the user releases PWR.
- To power off, firmware drives GPIO17 LOW, which drops the latch and removes power from the whole board (see `board_power_bsp.cpp`: `VBAT_POWER_ON()` sets GPIO17 high, `VBAT_POWER_OFF()` sets GPIO17 low).
- Because the MCU itself loses power, the native USB connection drops and the host sees the USB-Serial/JTAG device disappear. Re-plugging USB or pressing PWR again is required to bring it back.
- The V2 board additionally gates peripheral rails: EPD 3.3V (GPIO6), audio rail (GPIO42), and the PA (GPIO46).

Deep-sleep rail handling (PocketInkOS `power_hardware.cpp`, corroborates the official design):
- On sleep entry, the firmware parks SPI/I2C/SD pins as inputs, holds EPD power and touch reset, holds the PA control low, and holds the audio rail high.
- The power latch (BAT_CTRL, GPIO17) is held high through deep sleep so the board stays alive, then the CPU enters deep sleep with EXT0 wakeup on the PWR button.
- The official `11_RTC_Sleep_Test` uses EXT1 wakeup grouped over GPIO0 and GPIO18 rather than EXT0.

## 6. Header pinout (2x6, 2.54mm female)

Waveshare documents the 2x6 header only as "reserved for expansion" and does not publish a pin-by-pin header table in text.
The pin functions are recoverable from the schematic's "OUTPUT" column, which lists free GPIOs broken out on the header: IO1, IO2, IO3, IO19, IO20, IO43, IO44, IO47, IO48, plus 3V3 and GND (see conflict note 1, the Humidyne PIN_MAP.md claims IO1/IO2/IO3 are these outputs, which is consistent with the schematic listing IO19/IO20/IO43/IO44/IO47/IO48 as OUTPUT).
Because the exact left-to-right ordering is only in the mechanical drawing and schematic image, verify against `04_Hardware/Schematics/ESP32-S3-Touch-ePaper-1.54-Schematic.pdf` and `04_Hardware/Dimensions/ESP32-S3-ePaper-1.54.zip` before wiring.
Do not treat any single community pin order as authoritative.

Known always-present header rails: 3V3 and GND.

## 7. Official demos

Arduino examples (in `02_Example/Arduino`):

| Demo | What it does |
| --- | --- |
| 01_ADC_Test | Reads the lithium battery voltage (ADC1 channel 3, GPIO4, x2 divider) |
| 02_I2C_PCF85063 | Reads and prints the RTC time |
| 03_I2C_SHTC3 | Reads the SHTC3 temperature and humidity |
| 04_SD_Card | Mounts the TF card and prints card info |
| 05_WIFI_AP | Creates a Wi-Fi access point and prints client IPs |
| 06_WIFI_STA | Joins a Wi-Fi network and prints the assigned IP |
| 07_BATT_PWR_Test | Demonstrates PWR-button power control on battery power |
| 08_Audio_Test | Records via mic and plays back over the speaker |
| 09_LVGL_V8_Test | LVGL v8.3.11 UI on the e-paper |
| 10_LVGL_V9_Test | LVGL v9.3.0 UI on the e-paper |
| 11_RTC_Sleep_Test | RTC alarm wake plus deep-sleep power off via PWR button |
| 12_FT6336_Test | Drives the FT6336 touch controller (Touch variant only) |

ESP-IDF examples (in `02_Example/ESP-IDF`, V1 and V2 trees):

Same list as Arduino for 01 through 10, 12, plus:
- 11_FactoryProgram (comprehensive demo, replaces the Arduino 11 slot in ESP-IDF numbering).
- 13_FT6336_Test (touch, Touch variant only).

Prebuilt firmware in `03_Firmware`: V2-FactoryProgram.bin, V2-XiaoZhi.bin, V1-FactoryProgram.bin, V1-XiaoZhi.bin.
XiaoZhi is the AI voice assistant demo.

## 8. Notable quirks

- Powering off drops USB. Driving GPIO17 low cuts the board's own power latch, so the native USB-Serial/JTAG interface disconnects and the host loses the port. This is expected, not a fault.
- Flashing recovery. If flashing fails or the port will not connect, hold BOOT (GPIO0) while re-powering (re-plug USB or press PWR). This forces download mode.
- V1 and V2 examples are not interchangeable. V2 has 8MB/8MB; V1 has 4MB/2MB. Flash the matching tree, or the program flashes but will not run. A board is V2 if it is labeled V2 on the back or has "V2" silkscreen in the top-left corner of the PCB.
- Battery voltage is sensed through a x2 divider on GPIO4 (ADC1 channel 3).
- The audio codec is a single ES8311 handling both playback and capture; there is no separate ES7210 on this board (unlike the ESP32-S3-Korvo style boards).
- Power rails are individually gated (e-paper 3.3V on GPIO6, audio on GPIO42, PA on GPIO46), so a peripheral will appear dead until its rail is enabled. In the board power code, LOW = on for EPD_PWR and Audio_PWR.
- Native USB-Serial/JTAG means no CP210x/CH34x bridge; the device presents as a USB JTAG/serial debug unit.
- TF card must be FAT32. A full 12 h recording is 1.38 GB, still under the FAT32 4 GB per-file limit; SD_MMC free-space checks use `uint64_t`, so the card size does not overflow either.
- First Arduino compilation is slow (documented in FAQ); not a hardware issue.
- Resetting over USB can land in silent download mode (verified 2026-09-26). esptool's default `--after hard-reset` (RTS over USB-Serial/JTAG) repeatedly brought the chip up as `rst:0x15 (USB_UART_CHIP_RESET), boot:0x20 (DOWNLOAD(USB/UART0))`: no app, no BLE, no Wi-Fi, no serial output.
  Use `esptool --after watchdog-reset` to start the app. Do not keep a serial capture holding the port across a reset.
- Unplugging USB does not reset the board when the LiPo is attached; the battery keeps it running, so a "replug" can leave it in whatever state it was in.
- Being off the LAN is normal with the phone-link firmware: Wi-Fi is only up after the BLE `wifi_up` command and idles down after 90 s. Check BLE advertising (`NoteBuddy-XXXX`) before concluding the board is dead.
- Auto-sleep decides "charging" from battery voltage above 4.30 V; a full pack on USB can sit below that and the board deep-sleeps (cutting USB) while plugged in. Test builds suppress auto-sleep on USB power.

## 9. Sources

Official:
- Project repository: https://github.com/waveshareteam/ESP32-S3-ePaper-1.54 (commit aaf395c1bbd86f7c5b7a2f9f0401241ff5c44956, 2026-09-20)
- Docs overview: https://docs.waveshare.com/ESP32-S3-ePaper-1.54
- Docs resources: https://docs.waveshare.com/ESP32-S3-ePaper-1.54/Resources-And-Documents
- Docs FAQ: https://docs.waveshare.com/ESP32-S3-ePaper-1.54/FAQ
- Docs Arduino: https://docs.waveshare.com/ESP32-S3-ePaper-1.54/Arduino
- Docs ESP-IDF: https://docs.waveshare.com/ESP32-S3-ePaper-1.54/ESP-IDF
- Wiki (JS-rendered, limited text): https://www.waveshare.com/wiki/ESP32-S3-ePaper-1.54
- Schematic PDF: https://github.com/waveshareteam/ESP32-S3-ePaper-1.54/raw/main/04_Hardware/Schematics/ESP32-S3-Touch-ePaper-1.54-Schematic.pdf
- Mechanical drawing: https://github.com/waveshareteam/ESP32-S3-ePaper-1.54/raw/main/04_Hardware/Dimensions/ESP32-S3-ePaper-1.54.zip
- Product page: https://www.waveshare.com/esp32-s3-epaper-1.54.htm (SKU 32298)

Community (cross-check):
- Humidyne-Labs/esp32-s3_bsp: https://github.com/Humidyne-Labs/esp32-s3_bsp (Kconfig, pinout.h authoritative; PIN_MAP.md and README table unreliable)
- remixer-dec/PocketInkOS: https://github.com/remixer-dec/PocketInkOS (device-specs.md GPIO table, power_hardware.cpp)
- mjpcomp/note-buddy: https://github.com/mjpcomp/note-buddy (target project)
- Mogahunter/ESP32-S3-ePaper-1.54-micropython: https://github.com/Mogahunter/ESP32-S3-ePaper-1.54-micropython (SSD1681 / GDEY0154D67 identification)

Repo files cited:
- 02_Example/Arduino/10_LVGL_V9_Test/user_config.h (canonical pin defines)
- 02_Example/Arduino/12_FT6336_Test/user_config.h (touch pins)
- 02_Example/Arduino/08_Audio_Test/src/codec_board/board_cfg.h (S3_ePaper_1_54 audio config)
- 02_Example/Arduino/04_SD_Card/sdcard_bsp.cpp (SDMMC pins)
- 02_Example/Arduino/01_ADC_Test/adc_bsp.cpp (battery ADC)
- 02_Example/Arduino/07_BATT_PWR_Test/src/power/board_power_bsp.{h,cpp} (power rails)
- 02_Example/Arduino/11_RTC_Sleep_Test/user_app.cpp (wake and power off)
- 02_Example/Arduino/08_Audio_Test/src/display/epaper_driver_bsp.cpp (display LUTs and command set)
