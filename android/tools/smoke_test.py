"""Install the APK on the running emulator, open the Chinese sample book, turn
pages, send the progress to a stand-in for Nearo, read a MOBI, and import a Lithium
backup, leaving a screenshot of every step.

usage: smoke_test.py APK OUTPUT_DIR
"""
import atexit
import hashlib
import io
import json
import re
import subprocess
import sys
import threading
import time
import xml.etree.ElementTree as ET
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

PACKAGE = "com.chmouel.liseur.reading"
FIXTURES = Path(__file__).parents[1] / "overlay/app/src/test/resources/mobi"
MOBIS = [
    ("gbk.mobi", "application/x-mobipocket-ebook", "测试书"),
    ("kf8.azw3", "application/vnd.amazon.mobi8-ebook", "測試書"),
]


def adb(*args, binary=False):
    result = subprocess.run(["adb", *args], capture_output=True, timeout=300)
    if result.returncode:
        print(f"adb {args} failed:", (result.stdout + result.stderr).decode("utf-8", "replace")[-2000:])
        result.check_returncode()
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


def check_crash():
    log = adb("logcat", "-d", "-b", "crash")
    (out / "crash.txt").write_text(log)
    if PACKAGE in log:
        raise SystemExit("the app crashed:\n" + log)


def report_exits():
    """Prints why Android ended the app, each time it did, whether or not the test passed."""
    try:
        print(adb("shell", "dumpsys", "activity", "exit-info", PACKAGE)[:12000])
        log = adb("logcat", "-d", "-v", "time")
        told = [line for line in log.splitlines()
                if PACKAGE in line and re.search(r"ActivityManager|FATAL|Killing|died|force stop", line, re.I)]
        print("\n".join(told[-60:]))
        print(adb("logcat", "-d", "-b", "crash")[-6000:])
    except (subprocess.SubprocessError, OSError) as error:
        print("could not ask why the app ended:", error)


apk, out = sys.argv[1], Path(sys.argv[2])
atexit.register(report_exits)
out.mkdir(parents=True, exist_ok=True)
width, height = map(int, re.findall(r"(\d+)x(\d+)", adb("shell", "wm", "size"))[-1])

adb("install", "-r", apk)
# On a new emulator Play services restarts itself some time after the start, and
# Android then ends every app that uses its fonts, with the book open.
adb("root")
adb("wait-for-device")
adb("shell", "pm", "disable", "com.google.android.gms/com.google.android.gms.fonts.provider.FontsProvider")
adb("unroot")
time.sleep(3)
adb("wait-for-device")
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

received = []


class Nearo(BaseHTTPRequestHandler):
    def do_PUT(self):
        body = self.rfile.read(int(self.headers["Content-Length"]))
        received.append((self.path, self.headers["Authorization"], json.loads(body)["books"]))
        self.send_response(200)
        self.send_header("Content-Length", "0")
        self.end_headers()


def wait_for(count, what, timeout=180):
    end = time.time() + timeout
    while time.time() < end:
        if len(received) >= count:
            return received[count - 1]
        time.sleep(1)
    shot("failed")
    raise SystemExit(f"{what} never reached the server; it has {received}")


def launch(action):
    adb("shell", "am", "start", "-W", "-a", action, "-n", f"{PACKAGE}/com.chmouel.liseur.MainActivity")
    time.sleep(10)


def read_on():
    launch("com.chmouel.liseur.action.CONTINUE_READING")
    for _ in range(5):
        swipe_up()
        time.sleep(1)
    time.sleep(2)
    adb("shell", "input", "keyevent", "KEYCODE_BACK")


def open_nearo_settings():
    launch("com.chmouel.liseur.action.LIBRARY")
    tap_text("設定")
    time.sleep(3)
    for _ in range(6):
        if "Nearo" in {n.get("text") for n in nodes()}:
            break
        swipe_up()
        time.sleep(2)


# 10.0.2.2 is this machine, seen from the emulator.
threading.Thread(target=ThreadingHTTPServer(("", 8099), Nearo).serve_forever, daemon=True).start()
adb("shell", "input", "keyevent", "KEYCODE_BACK")
time.sleep(3)
open_nearo_settings()
shot("15-settings")
tap_text("Nearo")
time.sleep(2)
tap_text("閱讀金鑰")
adb("shell", "input", "text", "http://10.0.2.2:8099/api/reading%snearo-read-smoke")
time.sleep(2)
shot("16-nearo-key")
tap_text("儲存")
check = wait_for(1, "the check of the key")
if check != ("/api/reading", "Bearer nearo-read-smoke", []):
    raise SystemExit(f"the check of the key was wrong: {check}")
time.sleep(5)
if len(received) != 1:
    raise SystemExit(f"reading from before the key was pasted was sent: {received}")
read_on()
_, _, [book] = wait_for(2, "the reading progress")
print("sent:", json.dumps(book, ensure_ascii=False))
if set(book) != {"id", "title", "author", "percent", "lastRead", "finished"}:
    raise SystemExit("other fields than the agreed ones were sent")
if not re.fullmatch("[0-9a-f]{64}", book["id"]) or not book["title"] or not 0 < book["percent"] < 100:
    raise SystemExit("the reading progress looks wrong")

time.sleep(5)
before = len(received)
adb("shell", "cmd", "connectivity", "airplane-mode", "enable")
time.sleep(5)
read_on()
time.sleep(15)
if len(received) != before:
    raise SystemExit("something was sent without a network")
adb("shell", "cmd", "connectivity", "airplane-mode", "disable")
_, _, [later] = wait_for(before + 1, "the reading done offline", timeout=300)
print("sent after being offline:", json.dumps(later, ensure_ascii=False))
if later["id"] != book["id"] or later["lastRead"] <= book["lastRead"]:
    raise SystemExit("the reading done offline looks wrong")
open_nearo_settings()
shot("17-nearo-sent")

# The MOBIs of a watched folder are shelved, and leave with their files.
FOLDER = "/sdcard/AABooks"
adb("shell", "mkdir", "-p", f"{FOLDER}/sub")
adb("push", str(FIXTURES / "mobi6.mobi"), f"{FOLDER}/one.mobi")
adb("push", str(FIXTURES / "gbk.mobi"), f"{FOLDER}/sub/two.mobi")


def restart():
    adb("shell", "am", "force-stop", PACKAGE)
    adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/com.chmouel.liseur.MainActivity")
    time.sleep(5)


def shelved(title):
    return any(title in n.get("text", "") or title in n.get("content-desc", "") for n in nodes())


def wait_shelf(expected, name, timeout=60):
    # The start page only counts the books that were not opened yet.
    tap_text("書庫")
    end = time.time() + timeout
    while time.time() < end:
        titles = {title: shelved(title) for title in expected}
        if titles == expected:
            shot(name)
            return
        time.sleep(2)
    check_crash()
    shot("failed")
    raise SystemExit(f"the shelf should be {expected} but is {titles}")


restart()
tap_text("新增圖書")
tap_text("新增資料夾")
tap_text("AABooks")
tap_text("USE THIS FOLDER", "Use this folder")
tap_text("ALLOW", "Allow")
wait_shelf({"測試書": True, "测试书": True}, "17-watched")
adb("shell", "rm", f"{FOLDER}/sub/two.mobi")
restart()
wait_shelf({"測試書": True, "测试书": False}, "17-watched-gone")

# A MOBI opened from another app is converted, read, and sent like any book.
step = 18
for name, mime, title in MOBIS:
    before = len(received)
    adb("push", str(FIXTURES / name), f"/data/local/tmp/{name}")
    adb("shell", "chmod", "644", f"/data/local/tmp/{name}")
    adb("shell", "am", "start", "-W", "-a", "android.intent.action.VIEW", "-d", f"file:///data/local/tmp/{name}",
        "-t", mime, "-n", f"{PACKAGE}/com.chmouel.liseur.reader.ReaderActivity")
    time.sleep(15)
    check_crash()
    mobi_pages = []
    for _ in range(3):
        mobi_pages.append(shot(f"{step}-{name.split('.')[0]}"))
        step += 1
        # The scrolling chosen above belongs to that book; this one has pages.
        for _ in range(4):
            adb("shell", "input", "tap", str(width * 9 // 10), str(height // 2))
            time.sleep(1)
        time.sleep(2)
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    _, _, [mobi] = wait_for(before + 1, f"the progress in {name}")
    print(f"sent for {name}:", json.dumps(mobi, ensure_ascii=False))
    if mobi["title"] != title or not 0 < mobi["percent"] < 100:
        raise SystemExit(f"the progress in {name} looks wrong")
    if len(set(mobi_pages)) < 3:
        raise SystemExit(f"tapping the right edge did not turn pages in {name}")



def stored_zip(files):
    data = io.BytesIO()
    with zipfile.ZipFile(data, "w", zipfile.ZIP_STORED) as archive:
        for name, content in files:
            archive.writestr(name, content)
    return data.getvalue()


def field(number, value):
    """A protobuf field: a number, or bytes."""
    def varint(n):
        encoded = b""
        while n >= 0x80:
            encoded += bytes([n & 0x7F | 0x80])
            n >>= 7
        return encoded + bytes([n])
    if isinstance(value, int):
        return varint(number * 8) + varint(value)
    return varint(number * 8 + 2) + varint(len(value)) + value


# A book that Lithium left halfway through the third of its four chapters.
CHAPTERS = range(1, 5)
epub = stored_zip([
    ("mimetype", "application/epub+zip"),
    ("META-INF/container.xml",
     '<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">'
     '<rootfiles><rootfile full-path="OEBPS/book.opf" media-type="application/oebps-package+xml"/></rootfiles>'
     '</container>'),
    ("OEBPS/book.opf",
     '<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id">'
     '<metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="id">lithium-test</dc:identifier>'
     '<dc:title>LithiumTest</dc:title><dc:language>en</dc:language></metadata><manifest>'
     + "".join(f'<item id="c{n}" href="c{n}.xhtml" media-type="application/xhtml+xml"/>' for n in CHAPTERS)
     + "</manifest><spine>" + "".join(f'<itemref idref="c{n}"/>' for n in CHAPTERS) + "</spine></package>"),
    *((f"OEBPS/c{n}.xhtml",
       '<html xmlns="http://www.w3.org/1999/xhtml"><head><title>c</title></head><body>'
       + "".join(f"<p>Chapter {n}, paragraph {p}. " + "Some words to read. " * 20 + "</p>" for p in range(100))
       + "</body></html>") for n in CHAPTERS),
])
position = json.dumps({"position": 0.5, "url": "OEBPS/c3.xhtml"}).encode()
libak = stored_zip([("data", b"".join(
    field(3, field(1, md5.encode()) + field(2, position) + field(5, 1_700_000_000_000))
    for md5 in (hashlib.md5(epub).hexdigest(), "e" * 32)
))])
(out / "lithium.epub").write_bytes(epub)
(out / "lithium.libak").write_bytes(libak)
adb("push", str(out / "lithium.epub"), f"{FOLDER}/lithium.epub")
adb("push", str(out / "lithium.libak"), "/sdcard/Download/lithium.libak")
# The MOBI that was read above, now in the folder too.
adb("push", str(FIXTURES / "gbk.mobi"), f"{FOLDER}/sub/two.mobi")
restart()
wait_shelf({"LithiumTest": True}, "24-lithium-shelf")


def import_lithium():
    launch("com.chmouel.liseur.action.LIBRARY")
    tap_text("設定")
    time.sleep(3)
    for _ in range(6):
        if "匯入 Lithium 的進度" in {n.get("text") for n in nodes()}:
            break
        swipe_up()
        time.sleep(2)
    tap_text("匯入 Lithium 的進度")
    time.sleep(4)
    if not shelved("lithium.libak"):
        tap_text("Show roots")
        time.sleep(2)
        tap_text("Downloads")
        time.sleep(3)
    shot("25-lithium-picker")
    tap_text("lithium.libak")
    time.sleep(10)


import_lithium()
shot("26-lithium-imported")
for expected in ("已搬過來：1 本", "LithiumTest", "書庫裡沒有的書：1 本"):
    if not shelved(expected):
        raise SystemExit(f"the import does not say {expected}: {[n.get('text') for n in nodes() if n.get('text')]}")
tap_text("關閉")
before = len(received)
# Not by its label, which is also a heading in the settings.
launch("com.chmouel.liseur.action.LIBRARY")
tap_text("LithiumTest")
time.sleep(10)
labels = {n.get("text") for n in nodes()}
if "開啟" in labels:
    tap_text("開啟")
    time.sleep(10)
shot("27-lithium-open")
adb("shell", "input", "tap", str(width * 9 // 10), str(height // 2))
time.sleep(3)
adb("shell", "input", "keyevent", "KEYCODE_BACK")
_, _, [resumed] = wait_for(before + 1, "the progress in the book from Lithium")
print("sent for the book from Lithium:", json.dumps(resumed, ensure_ascii=False))
if resumed["title"] != "LithiumTest" or not 55 <= resumed["percent"] <= 70:
    raise SystemExit("the book did not open where Lithium left it")

# The same progress is left in the watched folder, for Obsidian.
deadline = time.time() + 60
while True:
    names = [n for n in adb("shell", "ls", "-a", f"{FOLDER}/.reading 2>/dev/null || true").split() if n.endswith(".json")]
    listed = json.loads(adb("exec-out", "cat", f"{FOLDER}/.reading/{names[0]}")) if names else {"books": []}
    in_file = {book["title"]: book for book in listed["books"]}
    if in_file.get("LithiumTest", {}).get("percent") == resumed["percent"]:
        break
    if time.time() > deadline:
        raise SystemExit(f"the progress file is not up to date: {names} {listed}")
    time.sleep(3)
print("progress file:", names, json.dumps(listed, ensure_ascii=False))
if len(names) != 1 or not re.fullmatch(r"progress-[0-9a-f-]{36}\.json", names[0]):
    raise SystemExit(f"unexpected files for Obsidian: {names}")
from_lithium = in_file["LithiumTest"]
if from_lithium["md5"] != hashlib.md5(epub).hexdigest() or from_lithium.get("href") != "OEBPS/c3.xhtml":
    raise SystemExit(f"the book is described wrongly: {from_lithium}")
mobi = in_file.get("测试书", {})
if mobi.get("md5") != hashlib.md5((FIXTURES / "gbk.mobi").read_bytes()).hexdigest() or "href" in mobi:
    raise SystemExit(f"the MOBI is described wrongly: {mobi}")

check_crash()
if len(set(pages)) < 3:
    raise SystemExit("tapping the right edge did not turn pages")
if len(set(scrolled)) < 3:
    raise SystemExit("swiping did not scroll the page")
print("ok")
