"""Make the MOBI files the unit tests and the emulator check read.

usage: make_mobi_fixtures.py OUTPUT_DIR

Needs calibre's ebook-convert. The text is random characters, so that nobody's
book is in the repository: paragraphs numbered 【0001】 and up, in six chapters.
The GBK file is what older tools made, with a header that says Windows-1252.
"""
import random
import re
import struct
import subprocess
import sys
import tempfile
import zipfile
import zlib
from pathlib import Path

TEXT = {
    "zh-TW": ("測試書", "測試作者", "第%d章", "天地玄黃宇宙洪荒日月盈昃辰宿列張的一是不了在人有我他這個們來到時大地為子中說國"),
    "zh-CN": ("测试书", "测试作者", "第%d章", "天地玄黄宇宙洪荒日月盈昃辰宿列张的一是不了在人有我他这个们来到时大地为子中说国"),
}
CHAPTERS = (30, 50, 20, 60, 40, 25)


def picture():
    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
    rows = b"".join(b"\0" + bytes([200, 60, 60] * 60) for _ in range(40))
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 60, 40, 8, 2, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b""))


def epub(path, language):
    title, author, heading, characters = TEXT[language]
    rng = random.Random(7)
    number = 0
    names = [f"c{i}.xhtml" for i in range(len(CHAPTERS))]
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as book:
        book.writestr("mimetype", "application/epub+zip", zipfile.ZIP_STORED)
        book.writestr("META-INF/container.xml", '<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="o.opf" media-type="application/oebps-package+xml"/></rootfiles></container>')
        for i, count in enumerate(CHAPTERS):
            body = f'<h2 id="top">{heading % (i + 1)}</h2><p><img src="a.png" alt=""/></p>'
            for _ in range(count):
                number += 1
                words = "".join(rng.choice(characters) for _ in range(rng.randint(15, 160)))
                link = f'<a href="{names[(i + 2) % 6]}#top">註</a>' if number % 20 == 0 else ""
                body += f"<p>【{number:04d}】{words}。{link}</p>"
            book.writestr(names[i], f'<html xmlns="http://www.w3.org/1999/xhtml"><head><title>{i + 1}</title><style>p{{text-indent:2em;margin:0}}</style></head><body>{body}</body></html>')
        book.writestr("a.png", picture())
        book.writestr("t.ncx", '<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1"><navMap>' + "".join(
            f'<navPoint id="n{i}" playOrder="{i + 1}"><navLabel><text>{heading % (i + 1)}</text></navLabel><content src="{name}"/></navPoint>' for i, name in enumerate(names)) + "</navMap></ncx>")
        book.writestr("o.opf", f'<package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="i"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>{title}</dc:title><dc:creator>{author}</dc:creator><dc:language>{language}</dc:language><dc:identifier id="i">fixture</dc:identifier><meta name="cover" content="img"/></metadata><manifest>'
                      + "".join(f'<item id="c{i}" href="{name}" media-type="application/xhtml+xml"/>' for i, name in enumerate(names))
                      + '<item id="img" href="a.png" media-type="image/png"/><item id="ncx" href="t.ncx" media-type="application/x-dtbncx+xml"/></manifest><spine toc="ncx">'
                      + "".join(f'<itemref idref="c{i}"/>' for i in range(len(names))) + "</spine></package>")


def records(data):
    count = struct.unpack_from(">H", data, 76)[0]
    starts = [struct.unpack_from(">I", data, 78 + 8 * i)[0] for i in range(count)] + [len(data)]
    return [data[a:b] for a, b in zip(starts, starts[1:])]


def as_gbk(data):
    """The same MOBI 6 with GBK text, uncompressed and without an index."""
    old = records(data)
    header = bytearray(old[0])
    count = struct.unpack_from(">H", header, 8)[0]
    flags = struct.unpack_from(">H", header, 242)[0]
    text = b"".join(unpack(trim(record, flags)) for record in old[1:count + 1])

    def moved(match):
        before = text[:int(match[2])].decode("utf-8")
        return b"filepos=%s%010d" % (match[1], len(before.encode("gbk")))

    links = re.compile(rb"filepos=(\"?)(\d+)")
    text = links.sub(moved, text).decode("utf-8").encode("gbk")
    new = [text[i:i + 4096] for i in range(0, len(text), 4096)]
    shift = len(new) - count
    struct.pack_into(">HHIH", header, 0, 1, 0, len(text), len(new))
    struct.pack_into(">I", header, 28, 1252)
    struct.pack_into(">H", header, 242, 0)
    struct.pack_into(">I", header, 244, 0xFFFFFFFF)
    for field in (80, 108):
        struct.pack_into(">I", header, field, struct.unpack_from(">I", header, field)[0] + shift)
    return pack(data[:78], [bytes(header), *new, *old[count + 1:]])


def pack(head, parts):
    out = bytearray(head)
    struct.pack_into(">H", out, 76, len(parts))
    at = 78 + 8 * len(parts) + 2
    for i, part in enumerate(parts):
        out += struct.pack(">II", at, 2 * i)
        at += len(part)
    return bytes(out) + b"\0\0" + b"".join(parts)


def trim(record, flags):
    for _ in range(bin(flags >> 1).count("1")):
        size = 0
        for byte in record[-4:]:
            size = ((0 if byte & 0x80 else size) << 7) | (byte & 0x7F)
        record = record[:-size]
    return record[:-((record[-1] & 3) + 1)] if flags & 1 else record


def unpack(record):
    out = bytearray()
    at = 0
    while at < len(record):
        byte = record[at]
        at += 1
        if 1 <= byte <= 8:
            out += record[at:at + byte]
            at += byte
        elif byte < 0x80:
            out.append(byte)
        elif byte >= 0xC0:
            out += bytes([32, byte ^ 0x80])
        else:
            pair = (byte << 8) | record[at]
            at += 1
            for _ in range((pair & 7) + 3):
                out.append(out[-((pair & 0x3FFF) >> 3)])
    return bytes(out)


def main():
    target = Path(sys.argv[1])
    target.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory() as folder:
        for language, name, options in (
            ("zh-TW", "mobi6.mobi", ["--mobi-file-type", "old"]),
            ("zh-TW", "both.mobi", ["--mobi-file-type", "both"]),
            ("zh-TW", "kf8.azw3", []),
            ("zh-CN", "simplified.mobi", ["--mobi-file-type", "old"]),
        ):
            source = Path(folder) / f"{language}.epub"
            epub(source, language)
            subprocess.run(["ebook-convert", source, Path(folder) / name, *options], check=True, stdout=subprocess.DEVNULL)
            if name != "simplified.mobi":
                (target / name).write_bytes((Path(folder) / name).read_bytes())
        (target / "gbk.mobi").write_bytes(as_gbk((Path(folder) / "simplified.mobi").read_bytes()))
    # Only the mark that says the text is encrypted: enough to be turned away.
    header = bytearray(records((target / "mobi6.mobi").read_bytes())[0])
    struct.pack_into(">H", header, 12, 2)
    (target / "protected.mobi").write_bytes(pack((target / "mobi6.mobi").read_bytes()[:78], [bytes(header)]))


main()
