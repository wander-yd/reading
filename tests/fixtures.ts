// Made-up books and backups. Never put real backups, EPUBs or book lists in this repository.
import { createHash } from "node:crypto";
import { strToU8, zipSync } from "fflate";

export interface FakeChapter {
  heading: string;
  chars: number;
}

export function fakeEpub(title: string, author: string, chapters: FakeChapter[]): Uint8Array {
  const files: Record<string, Uint8Array> = {
    "META-INF/container.xml": strToU8(
      `<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf"/></rootfiles></container>`,
    ),
  };
  const items: string[] = [];
  const refs: string[] = [];
  chapters.forEach((c, i) => {
    const heading = c.heading ? `<h1>${c.heading}</h1>` : "";
    const body = "字".repeat(c.chars - c.heading.length);
    files[`OEBPS/Text/c${i}.xhtml`] = strToU8(
      `<html><head><title>x</title></head><body>${heading}<p>${body}</p></body></html>`,
    );
    items.push(`<item id="c${i}" href="Text/c${i}.xhtml" media-type="application/xhtml+xml"/>`);
    refs.push(`<itemref idref="c${i}"/>`);
  });
  files["OEBPS/content.opf"] = strToU8(
    `<package xmlns="http://www.idpf.org/2007/opf"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/">` +
      `<dc:title>${title}</dc:title><dc:creator>${author}</dc:creator></metadata>` +
      `<manifest>${items.join("")}</manifest><spine>${refs.join("")}</spine></package>`,
  );
  return zipSync(files);
}

export const md5 = (bytes: Uint8Array) => createHash("md5").update(bytes).digest("hex");

function varint(value: number): number[] {
  const out: number[] = [];
  do {
    const byte = value % 128;
    value = Math.floor(value / 128);
    out.push(value ? byte | 0x80 : byte);
  } while (value);
  return out;
}

const bytesField = (num: number, value: Uint8Array | string): number[] => {
  const bytes = typeof value === "string" ? strToU8(value) : value;
  return [...varint(num * 8 + 2), ...varint(bytes.length), ...bytes];
};
const intField = (num: number, value: number): number[] => [...varint(num * 8), ...varint(value)];

export interface FakeState {
  hash: string;
  url: string;
  position: number;
  lastOpened: number;
}

export function fakeBackup(states: FakeState[]): Uint8Array {
  const data = [
    ...intField(1, 1),
    ...states.flatMap((s) =>
      bytesField(
        3,
        new Uint8Array([
          ...bytesField(1, s.hash),
          ...bytesField(2, s.lastOpened ? JSON.stringify({ position: s.position, url: s.url }) : ""),
          ...intField(3, 0),
          ...intField(5, s.lastOpened),
        ]),
      ),
    ),
  ];
  return zipSync({ data: new Uint8Array(data) });
}

export interface FakeMetadata {
  percent: number;
  xpointer?: string;
  status?: string;
  title?: string;
  authors?: string;
  partialMd5?: string;
}

/** Laid out as KOReader 2026.07 writes it, with parts the plugin does not use. */
export function fakeMetadata(m: FakeMetadata): string {
  const quote = (value: string) => `"${value.replace(/[\\"\n]/g, "\\$&")}"`;
  return `-- /mnt/us/documents/假書.sdr/metadata.epub.lua
return {
    ["annotations"] = {
        [1] = {
            ["note"] = "a } \\"quoted\\" \\\\ [\\"percent_finished\\"] = 1,\\
second line -- not a comment\\0",
            ["page"] = "/body/DocFragment[9]/body/p[1]/text().0",
        },
    },
    ["doc_pages"] = 320,
    ["doc_props"] = {
        ["authors"] = ${quote(m.authors ?? "某人")},
        ["title"] = ${quote(m.title ?? "檔內書名")},
    },
    ["font_gamma"] = -1.5e-05,
    ["highlight"] = {},
    ["last_xpointer"] = ${quote(m.xpointer ?? "/body/DocFragment[1]/body/p/text().0")},
    ["nothing"] = nil,
    ["partial_md5_checksum"] = ${quote(m.partialMd5 ?? "f".repeat(32))},
    ["percent_finished"] = ${m.percent},
    ["summary"] = {
        ["modified"] = "2030-01-02",
        ["status"] = ${quote(m.status ?? "reading")},
    },
    ["use_x"] = false,
}
`;
}
