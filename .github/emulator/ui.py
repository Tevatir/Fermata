#!/usr/bin/env python3
"""Emulator test helper: tap on-screen text, take screenshots.

Usage:
  ui.py shot NAME              save screenshot to test-sonuclari/NAME.png
  ui.py tap TEXT [TEXT...]     tap the first element whose text/description contains one of TEXT
  ui.py wait TEXT [TEXT...]    wait up to 30 s until one of TEXT is visible
Exit code 1 if the text is not found (the workflow continues anyway).
"""

import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

OUT = "test-sonuclari"


def adb(*args, binary=False):
    r = subprocess.run(["adb", *args], capture_output=True, timeout=60)
    return r.stdout if binary else r.stdout.decode("utf-8", "replace")


def nodes():
    adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
    xml = adb("shell", "cat", "/sdcard/ui.xml")
    start = xml.find("<?xml")
    if start < 0:
        return []
    try:
        root = ET.fromstring(xml[start:])
    except ET.ParseError:
        return []
    return list(root.iter("node"))


def find(texts):
    for n in nodes():
        label = (n.get("text") or "") + " " + (n.get("content-desc") or "")
        for t in texts:
            if t.lower() in label.lower():
                m = re.findall(r"\d+", n.get("bounds") or "")
                if len(m) == 4:
                    x1, y1, x2, y2 = map(int, m)
                    return (x1 + x2) // 2, (y1 + y2) // 2, label.strip()
    return None


def main():
    cmd, args = sys.argv[1], sys.argv[2:]
    if cmd == "shot":
        png = adb("exec-out", "screencap", "-p", binary=True)
        with open(f"{OUT}/{args[0]}.png", "wb") as f:
            f.write(png)
        print(f"shot {args[0]}")
        return 0
    if cmd == "tap":
        hit = find(args)
        if not hit:
            print(f"NOT FOUND: {args}")
            return 1
        adb("shell", "input", "tap", str(hit[0]), str(hit[1]))
        print(f"tap '{hit[2]}'")
        time.sleep(2)
        return 0
    if cmd == "wait":
        for _ in range(15):
            hit = find(args)
            if hit:
                print(f"visible '{hit[2]}'")
                return 0
            time.sleep(2)
        print(f"NOT VISIBLE: {args}")
        return 1
    return 2


if __name__ == "__main__":
    sys.exit(main())
