"""Install the APK on the running emulator, open the Chinese sample book, turn
pages, send the progress to a stand-in for Nearo, read a MOBI with marks from
KOReader, import a Lithium backup, and go on where another device was reading,
leaving a screenshot of every step.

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
from datetime import datetime, timezone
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

# What KOReader on a Kindle marked in the MOBI of the watched folder is marked here too.
KOREADER_MARKS = [
    ("/html/body/body/p[3]/text()", 6, 26, "月他黃宇為洪有說黃大宿玄宙個這宇張宙子個", None),
    ("/html/body/body/p[4]/text()", 6, 20, "到宇黃不中們是我人地來人盈荒", "smoke test note"),
    ("/html/body/body/p[9]/text()", 0, 4, "這句不在書裡", None),
]
sidecar = "-- one.sdr/metadata.mobi.lua\nreturn {\n    [\"annotations\"] = {\n" + "".join(
    f'        [{n}] = {{\n            ["color"] = "yellow",\n            ["datetime"] = "2026-12-26 10:00:0{n}",\n'
    f'            ["drawer"] = "lighten",\n' + (f'            ["note"] = "{note}",\n' if note else "")
    + f'            ["page"] = "{node}.{start}",\n            ["pos0"] = "{node}.{start}",\n'
    f'            ["pos1"] = "{node}.{end}",\n            ["text"] = "{text}",\n        }},\n'
    for n, (node, start, end, text, note) in enumerate(KOREADER_MARKS, 1)
) + "    },\n    [\"cre_dom_version\"] = 20240114,\n}\n"
(out / "metadata.mobi.lua").write_text(sidecar, "utf-8")
adb("shell", "mkdir", "-p", f"{FOLDER}/one.sdr")
adb("push", str(out / "metadata.mobi.lua"), f"{FOLDER}/one.sdr/metadata.mobi.lua")
restart()
time.sleep(10)
launch("com.chmouel.liseur.action.LIBRARY")
tap_text("設定")
time.sleep(3)
for _ in range(6):
    if shelved("和 Kindle（KOReader）同步劃線"):
        break
    swipe_up()
    time.sleep(2)
deadline = time.time() + 60
while not shelved("Kindle 帶來 2 條，已送到 Kindle 0 條，等 Kindle 收 0 條，對不上 1 條"):
    if time.time() > deadline:
        shot("failed")
        check_crash()
        raise SystemExit(f"the marks from KOReader did not arrive: {[n.get('text') for n in nodes() if n.get('text')]}")
    time.sleep(3)
tap_text("和 Kindle（KOReader）同步劃線")
time.sleep(2)
shot("17-koreader-marks")
if not shelved("這句不在書裡"):
    raise SystemExit("the mark that is not in the book is not named")
tap_text("關閉")


def marked_pixels():
    """How much of the screen has the yellow of a highlight."""
    data = adb("exec-out", "screencap", binary=True)
    pixels = data[len(data) - width * height * 4:]
    return sum(r > 220 and g > 200 and r - b > 35 and r - g < 40
               for r, g, b in zip(pixels[::4], pixels[1::4], pixels[2::4]))


before = len(received)
# The settings have a heading of the same name as the shelf's tab.
launch("com.chmouel.liseur.action.LIBRARY")
tap_text("書庫")
time.sleep(3)
tap_text("測試書")
time.sleep(10)
if "開啟" in {n.get("text") for n in nodes()}:
    tap_text("開啟")
    time.sleep(10)
marked = []
for page in range(3):
    shot(f"17-koreader-page-{page}")
    marked.append(marked_pixels())
    adb("shell", "input", "tap", str(width * 9 // 10), str(height // 2))
    time.sleep(3)
print("highlighted pixels by page:", marked)
if max(marked) < 5000:
    raise SystemExit("the marks from KOReader are not drawn on the page")
# A mark made here is left for KOReader, under the name KOReader has for its place.
x, y = str(width // 2), str(height * 45 // 100)
adb("shell", "input", "swipe", x, y, x, y, "1200")
time.sleep(3)
shot("17-koreader-selected")
tap_text("標註", "用黃色標註")
time.sleep(3)
shot("17-koreader-marked")
adb("shell", "input", "keyevent", "KEYCODE_BACK")
wait_for(before + 1, "the progress in the marked book")
left = f"{FOLDER}/one.sdr/one.mobi.annotations.lua"
deadline = time.time() + 60
while adb("shell", f"test -f {left} && echo yes || true").strip() != "yes":
    if time.time() > deadline:
        raise SystemExit("the mark is not left for KOReader; the folder has " + adb("shell", "ls", "-la", f"{FOLDER}/one.sdr"))
    time.sleep(3)
time.sleep(2)
lua = adb("exec-out", "cat", left)
print("left for KOReader:", lua)
# The mark's own fields are the deepest; the file has a datetime too, left empty.
fields = dict(re.findall(r'^ {12}\["(\w+)"\] = "(.*)",', lua, re.M))
node, start = re.fullmatch(r"(.+)\.(\d+)", fields["pos0"]).groups()
last_node, end = re.fullmatch(r"(.+)\.(\d+)", fields["pos1"]).groups()
known = dict(line.split("\t", 1) for line in (FIXTURES.parent / "koreader/mobi6.nodes").read_text("utf-8").splitlines())
if fields["page"] != fields["pos0"] or fields["datetime"] == "" or node != last_node:
    raise SystemExit("the mark for KOReader looks wrong")
if not fields["text"] or known[node][int(start):int(end)] != fields["text"]:
    raise SystemExit(f"KOReader would mark {known[node][int(start):int(end)]!r}")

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
def book_of_chapters(title):
    return stored_zip([
        ("mimetype", "application/epub+zip"),
        ("META-INF/container.xml",
         '<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">'
         '<rootfiles><rootfile full-path="OEBPS/book.opf" media-type="application/oebps-package+xml"/></rootfiles>'
         '</container>'),
        ("OEBPS/book.opf",
         '<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id">'
         '<metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="id">' + title + '</dc:identifier>'
         '<dc:title>' + title + '</dc:title><dc:language>en</dc:language></metadata><manifest>'
         + "".join(f'<item id="c{n}" href="c{n}.xhtml" media-type="application/xhtml+xml"/>' for n in CHAPTERS)
         + "</manifest><spine>" + "".join(f'<itemref idref="c{n}"/>' for n in CHAPTERS) + "</spine></package>"),
        *((f"OEBPS/c{n}.xhtml",
           '<html xmlns="http://www.w3.org/1999/xhtml"><head><title>c</title></head><body>'
           + "".join(f"<p>Chapter {n}, paragraph {p}. " + "Some words to read. " * 20 + "</p>" for p in range(100))
           + "</body></html>") for n in CHAPTERS),
    ])


epub = book_of_chapters("LithiumTest")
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

# Another device read the book later: it opens there, and that reading keeps its date.
OWN = f"{FOLDER}/.reading/{names[0]}"


def progress_file():
    return {book["title"]: book for book in json.loads(adb("exec-out", "cat", OWN))["books"]}


def open_book(title):
    launch("com.chmouel.liseur.action.LIBRARY")
    tap_text(title)
    time.sleep(10)
    if "開啟" in {n.get("text") for n in nodes()}:
        tap_text("開啟")
        time.sleep(10)


def leave_other_device(chapter, progression, percent):
    read = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    book = {"md5": hashlib.md5(epub).hexdigest(), "title": "LithiumTest", "author": None, "percent": percent,
            "lastRead": read, "finished": False, "href": f"OEBPS/{chapter}", "progression": progression}
    (out / "progress-kindle.json").write_text(
        json.dumps({"format": "reading-app-progress", "version": 1, "device": "Kindle", "books": [book]}), "utf-8")
    adb("push", str(out / "progress-kindle.json"), f"{FOLDER}/.reading/progress-kindle.json")
    return read


def wait_progress(right, what):
    end = time.time() + 60
    while not right(progress_file()):
        if time.time() > end:
            shot("failed")
            check_crash()
            raise SystemExit(f"{what}: {json.dumps(progress_file(), ensure_ascii=False)}")
        time.sleep(3)


read = leave_other_device("c1.xhtml", 0.5, 12)
open_book("LithiumTest")
shot("28-other-device")
print("on screen:", [n.get("text") for n in nodes() if n.get("text")][:20])
if not any("返回" in n.get("text", "") for n in nodes()):
    raise SystemExit("there is no way back to the place on this device")
adb("shell", "input", "keyevent", "KEYCODE_BACK")
wait_progress(lambda books: books["LithiumTest"].get("href") == "OEBPS/c1.xhtml"
              and books["LithiumTest"]["lastRead"][:19] == read[:19],
              "the place of the other device was not taken over with its date")
print("after another device:", json.dumps(progress_file()["LithiumTest"]))
open_book("LithiumTest")
adb("shell", "input", "tap", str(width * 9 // 10), str(height // 2))
time.sleep(3)
shot("28-turned")
# Read later elsewhere while it is open here: offered, not taken.
read = leave_other_device("c4.xhtml", 0.5, 87)
adb("shell", "input", "keyevent", "KEYCODE_HOME")
time.sleep(3)
# As the launcher does. This task was started by another intent, so the library
# comes up on top and reopens the book while the first reader still has it.
adb("shell", "am", "start", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER",
    "-f", "0x10200000", "-n", f"{PACKAGE}/com.chmouel.liseur.MainActivity")
time.sleep(8)
shot("29-offered")
print("on screen:", [n.get("text") for n in nodes() if n.get("text")][:20])
wait_progress(lambda books: books["LithiumTest"].get("href") == "OEBPS/c1.xhtml", "the open book was moved")
if not any("繼續" in n.get("text", "") for n in nodes()):
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    time.sleep(10)
    print("read elsewhere:", read, "here:", json.dumps(progress_file()["LithiumTest"]))
    print(adb("shell", "dumpsys activity activities | grep -E 'Hist|ResumedActivity' || true"))
    raise SystemExit("the place of the other device is not offered")
adb("shell", "input", "keyevent", "KEYCODE_BACK")
time.sleep(3)

# Opening a book for the first time is not reading it: it would win over a place that is yet to arrive.
(out / "fresh.epub").write_bytes(book_of_chapters("FreshTest"))
adb("push", str(out / "fresh.epub"), f"{FOLDER}/fresh.epub")
restart()
wait_shelf({"FreshTest": True}, "30-fresh-shelf")
open_book("FreshTest")
shot("31-fresh")
adb("shell", "input", "keyevent", "KEYCODE_BACK")
time.sleep(15)
if "FreshTest" in progress_file():
    raise SystemExit(f"a book that was only opened counts as read: {progress_file()['FreshTest']}")
open_book("FreshTest")
adb("shell", "input", "tap", str(width * 9 // 10), str(height // 2))
time.sleep(3)
adb("shell", "input", "keyevent", "KEYCODE_BACK")
wait_progress(lambda books: "FreshTest" in books, "a book that was read is not in the progress file")

check_crash()
if len(set(pages)) < 3:
    raise SystemExit("tapping the right edge did not turn pages")
if len(set(scrolled)) < 3:
    raise SystemExit("swiping did not scroll the page")
print("ok")
