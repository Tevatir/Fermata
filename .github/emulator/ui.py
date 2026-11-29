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


SYSTEM_DIALOG = ("isn't responding", "yanıt vermiyor", "keeps stopping")


def dismiss_system_dialogs(all_nodes):
    """Close emulator ANR dialogs ("... isn't responding") by tapping Wait."""
    labels = " ".join((n.get("text") or "") for n in all_nodes).lower()
    if not any(t in labels for t in SYSTEM_DIALOG):
        return False
    for n in all_nodes:
        if (n.get("text") or "").strip().lower() in ("wait", "bekle"):
            m = re.findall(r"\d+", n.get("bounds") or "")
            if len(m) == 4:
                x1, y1, x2, y2 = map(int, m)
                adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
                print("system dialog dismissed")
                time.sleep(2)
                return True
    return False


def norm(t):
    # Turkce buyuk harfler: "İ".lower() -> "i" + birlesik nokta; "I" -> "ı" sayilmaz
    return t.replace("İ", "i").replace("I", "ı").lower().replace("\u0307", "")


def find(texts):
    all_nodes = nodes()
    if dismiss_system_dialogs(all_nodes):
        all_nodes = nodes()
    for n in all_nodes:
        label = (n.get("text") or "") + " " + (n.get("content-desc") or "")
        for t in texts:
            if norm(t) in norm(label) or t.lower() in label.lower():
                m = re.findall(r"\d+", n.get("bounds") or "")
                if len(m) == 4:
                    x1, y1, x2, y2 = map(int, m)
                    return (x1 + x2) // 2, (y1 + y2) // 2, label.strip()
    return None


def main():
    cmd, args = sys.argv[1], sys.argv[2:]
    if cmd == "dismiss":
        dismiss_system_dialogs(nodes())
        return 0
    if cmd == "shot":
        dismiss_system_dialogs(nodes())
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
