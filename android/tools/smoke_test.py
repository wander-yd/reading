"""Install the APK on the running emulator, open the Chinese sample book and
turn pages, leaving a screenshot of every step.

usage: smoke_test.py APK OUTPUT_DIR
"""
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

PACKAGE = "com.chmouel.liseur.reading"


def adb(*args, binary=False):
    result = subprocess.run(["adb", *args], check=True, capture_output=True, timeout=300)
    return result.stdout if binary else result.stdout.decode("utf-8", "replace")


def shot(name):
    data = adb("exec-out", "screencap", "-p", binary=True)
    (out / f"{name}.png").write_bytes(data)
    return data


def nodes():
    for _ in range(5):
        try:
            text = adb("exec-out", "uiautomator", "dump", "/dev/tty")
            return list(ET.fromstring(text[text.index("<?xml"):text.rindex(">") + 1]).iter("node"))
        except (ValueError, ET.ParseError, subprocess.CalledProcessError):
            time.sleep(2)
    return []


def tap_text(*labels, timeout=60):
    end = time.time() + timeout
    seen = []
    while time.time() < end:
        found = nodes()
        seen = [n.get("text") or n.get("content-desc") for n in found]
        for label in labels:
            for node in found:
                # The welcome cards read as "title. hint".
                if any(t == label or t.startswith(label + ". ")
                       for t in (node.get("text", ""), node.get("content-desc", ""))):
                    x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds")))
                    adb("shell", "input", "tap", str((x1 + x2) // 2), str((y1 + y2) // 2))
                    return label
        time.sleep(2)
    shot("failed")
    raise SystemExit(f"none of {labels} on screen; saw {[s for s in seen if s]}")


apk, out = sys.argv[1], Path(sys.argv[2])
out.mkdir(parents=True, exist_ok=True)
width, height = map(int, re.findall(r"(\d+)x(\d+)", adb("shell", "wm", "size"))[-1])

adb("install", "-r", apk)
adb("shell", "cmd", "locale", "set-app-locales", PACKAGE, "--locales", "zh-Hant-TW")
adb("shell", "settings", "put", "secure", "immersive_mode_confirmations", "confirmed")
adb("logcat", "-c")
adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/com.chmouel.liseur.MainActivity")
time.sleep(8)
shot("01-welcome")
tap_text("試用電子書")
time.sleep(3)
shot("02-samples")
tap_text("中文", "简体中文", "中文（簡體）", "中文 (简体)")
time.sleep(3)
shot("03-chosen")
labels = {n.get("text") for n in nodes()}
if "開啟" in labels:
    tap_text("開啟")
time.sleep(15)
pages = [shot("04-book")]
for turn in range(5, 9):
    adb("shell", "input", "tap", str(width * 9 // 10), str(height * 3 // 5))
    time.sleep(3)
    pages.append(shot(f"{turn:02d}-page"))
adb("shell", "input", "tap", str(width // 2), str(height // 2))
time.sleep(2)
shot("09-menu")
tap_text("閱讀外觀")
time.sleep(2)
shot("10-appearance")
tap_text("連續捲動")
time.sleep(8)
adb("shell", "input", "keyevent", "KEYCODE_BACK")
time.sleep(2)
adb("shell", "input", "tap", str(width // 2), str(height // 2))
time.sleep(2)
scrolled = [shot("11-scroll")]


def swipe_up():
    adb("shell", "input", "swipe", str(width // 2), str(height * 4 // 5), str(width // 2), str(height // 5), "400")


for step in range(12, 14):
    swipe_up()
    time.sleep(2)
    scrolled.append(shot(f"{step}-scroll"))
# On past the end of this chapter, into the next.
for _ in range(30):
    swipe_up()
    time.sleep(1)
time.sleep(3)
shot("14-scroll-far")

log = adb("logcat", "-d", "-b", "crash")
(out / "crash.txt").write_text(log)
if PACKAGE in log:
    raise SystemExit("the app crashed:\n" + log)
if len(set(pages)) < 3:
    raise SystemExit("tapping the right edge did not turn pages")
if len(set(scrolled)) < 3:
    raise SystemExit("swiping did not scroll the page")
print("ok")
