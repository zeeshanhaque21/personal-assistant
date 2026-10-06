#!/usr/bin/env python3
"""Compile actual command bodies against host radio stubs, not copied production logic.

This proves dispatch/session behavior, not physical radio, VPN routing or capture accuracy.
Run from the repository root; generated compiler artifacts stay under build/gauntlet-firmware.
"""

import argparse
from pathlib import Path
import subprocess


ROOT = Path(__file__).resolve().parents[3]
SOURCE = "firmware/note-buddy/note_buddy/src/app/phone_link.cpp"


def body(source, marker):
    start = source.index(marker) + len(marker)
    depth = 1
    end = start
    while depth:
        if source[end] == "{":
            depth += 1
        elif source[end] == "}":
            depth -= 1
        end += 1
    return source[start:end - 1]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--baseline-ref")
    args = parser.parse_args()
    source = subprocess.check_output(
        ["rtk", "proxy", "git", "show", f"{args.baseline_ref}:{SOURCE}"],
        cwd=ROOT, text=True,
    ) if args.baseline_ref else (ROOT / SOURCE).read_text()
    down = body(source, 'else if (!strcmp(op, "wifi_down")) {')
    up = body(source, 'else if (!strcmp(op, "wifi_up")) {')
    radio_down = body(source, "static void wifiDown() {")
    output = ROOT / "build/gauntlet-firmware/wifi-session-host"
    output.mkdir(parents=True, exist_ok=True)
    cpp = output / "command_test.cpp"
    cpp.write_text(r'''
#include <cassert>
#include <cstdint>
#include <string>
static bool s_otaActive=false, transferServerActive=false, s_transferSession=false;
static bool s_wifiUp=false, s_wifiConnecting=false, s_httpUp=false, s_mdnsStarted=false;
static bool s_sleepRequested=true, configured=true, connectedImmediately=true;
static uint32_t s_finishAtMs=0, s_nextSyncAtMs=99;
static uint16_t s_pendingWifiId=0;
static uint8_t s_wifiNet=2;
static std::string s_ip="192.168.4.1", s_apPass="private";
static int state=0, radioStops=0, responses=0;
static constexpr int STATE_RECORDING=1, WIFI_OFF=0;
static bool responseOk=false;
static std::string responseError;
uint32_t millis(){return 100;}
namespace cfg { bool hasWifi(){return configured;} bool hasWifiFallback(){return false;} }
struct Http { void stop(){} } s_http;
struct Mdns { void end(){} } MDNS;
struct Wifi { void softAPdisconnect(bool){++radioStops;} void disconnect(bool){++radioStops;}
              void mode(int){} } WiFi;
struct Console { void println(const char*){} } Serial;
void publishStatus(){}
void sendResponse(int, bool ok, const char* err, const char* =nullptr, const char* =nullptr){
  ++responses; responseOk=ok; responseError=err?err:"";
}
void wifiUp(){s_wifiUp=connectedImmediately; s_wifiConnecting=!connectedImmediately;}
''' + "\nvoid wifiDown(){" + radio_down + "}\n" +
        "void commandDown(int id){" + down + "}\n" +
        "void commandUp(int id){" + up + "}\n" + r'''
int main(){
  s_transferSession=true; s_wifiUp=true; s_httpUp=true; s_pendingWifiId=12; s_finishAtMs=250;
  commandDown(1);
  assert(responseOk && responses==1 && radioStops==1);
  assert(!s_wifiUp && !s_transferSession && !s_httpUp);
  assert(s_ip.empty() && s_apPass.empty() && s_pendingWifiId==0 && s_finishAtMs==350);
  commandUp(2);
  assert(responseOk && responses==2 && s_transferSession && s_wifiUp);
  assert(!s_sleepRequested && s_nextSyncAtMs==0 && s_finishAtMs==0);
  commandDown(3);
  assert(responseOk && !s_transferSession && !s_wifiUp);
  configured=false; commandUp(4);
  assert(!responseOk && responseError=="wifi_failed" && !s_transferSession);
  configured=true; state=STATE_RECORDING; commandUp(5);
  assert(!responseOk && responseError=="busy" && !s_transferSession);
  state=0; transferServerActive=true; commandUp(6);
  assert(!responseOk && responseError=="busy" && !s_transferSession);
  transferServerActive=false; s_otaActive=true; commandUp(7);
  assert(!responseOk && responseError=="busy" && !s_transferSession);
  s_wifiUp=true; commandDown(8);
  assert(!responseOk && responseError=="busy" && s_wifiUp);
  s_otaActive=false; transferServerActive=true;
  const int protectedStops=radioStops;
  commandDown(12);
  assert(!responseOk && responseError=="busy" && radioStops==protectedStops && s_wifiUp);
  transferServerActive=false; state=STATE_RECORDING; commandDown(13);
  assert(!responseOk && responseError=="busy" && radioStops==protectedStops && s_wifiUp);
  state=0; s_wifiUp=false; connectedImmediately=false;
  commandUp(9);
  assert(s_transferSession && s_pendingWifiId==9 && s_wifiConnecting);
  commandDown(10);
  assert(!s_transferSession && !s_wifiConnecting && s_pendingWifiId==0 && responseOk);
  s_wifiUp=true; s_wifiNet=2; connectedImmediately=true;
  const int previousStops=radioStops;
  commandUp(11);
  assert(radioStops==previousStops+1 && s_wifiUp && s_transferSession && responseOk);
}
''')
    executable = output / "command_test"
    subprocess.run(["rtk", "proxy", "c++", "-std=c++17", "-Wall", "-Wextra", "-Werror",
                    str(cpp), "-o", str(executable)], check=True)
    subprocess.run(["rtk", "proxy", str(executable)], check=True)
    print("PASS actual wifi_up/wifi_down command bodies: AP teardown, session lifetime, async join, guards and no-config refusal")


if __name__ == "__main__":
    main()
