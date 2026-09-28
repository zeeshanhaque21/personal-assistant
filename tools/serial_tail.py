#!/usr/bin/env python3
"""Print the ESP32's serial console for a few seconds, on stdlib only.

The board is a native USB CDC device, so the port needs raw 115200 with no echo;
a pty gives both. Reading the port in a child keeps the parent's stdin free.

    tools/serial_tail.py 18            # 18 s
    tools/serial_tail.py 30 /dev/cu.usbmodem2101
"""
import os
import pty
import select
import sys
import termios
import time
import tty

PORT = sys.argv[2] if len(sys.argv) > 2 else "/dev/cu.usbmodem2101"
SECONDS = float(sys.argv[1]) if len(sys.argv) > 1 else 15.0

fd, slave = pty.openpty()
tty.setraw(slave)
attrs = termios.tcgetattr(slave)
attrs[2] &= ~termios.PARENB  # 8N1
attrs[4] = attrs[5] = 115200
termios.tcsetattr(slave, termios.TCSANOW, attrs)

pid = os.fork()
if pid == 0:
    os.close(slave)
    os.dup2(fd, 0)
    os.dup2(fd, 1)
    os.execv("/bin/cat", ["cat", PORT])

os.close(fd)
end = time.time() + SECONDS
buf = b""
while time.time() < end:
    ready, _, _ = select.select([slave], [], [], 0.4)
    if ready:
        try:
            buf += os.read(slave, 8192)
        except OSError:
            break
try:
    os.kill(pid, 9)
    os.waitpid(pid, 0)
except (OSError, ChildProcessError):
    pass
sys.stdout.write(buf.decode(errors="replace"))
