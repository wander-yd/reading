import { test } from "node:test";
import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm, utimes, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { latestEntries, localDate } from "../src/collect";
import { parseEpub } from "../src/epub";
import { collectKoreader, kindleTime, koreaderPercent, onKindle, parseMetadata, partialMd5 } from "../src/koreader";
import { parseLua } from "../src/lua";
import { fakeEpub, fakeMetadata, md5 } from "./fixtures";

const novel = fakeEpub("假書", "某人", [
  { heading: "第1章", chars: 400 },
  { heading: "第2章", chars: 400 },
  { heading: "致謝", chars: 200 },
]);
const at = (n: number) => `/body/DocFragment[${n}]/body/div/p[3]/text().12`;
const percent = (share: number, xpointer: string, status?: string) =>
  koreaderPercent(parseMetadata(fakeMetadata({ percent: share, xpointer, status }))!, parseEpub(novel));

test("lua: strings, numbers, nesting; damaged files are refused", () => {
  const data = parseLua(fakeMetadata({ percent: 0.25 }));
  const note = ((data.get("annotations") as Map<number, unknown>).get(1) as Map<string, unknown>).get("note");
  assert.equal(note, 'a } "quoted" \\ ["percent_finished"] = 1,\nsecond line -- not a comment\0');
  assert.equal(data.get("percent_finished"), 0.25);
  assert.equal(data.get("font_gamma"), -1.5e-5);
  assert.equal(data.get("use_x"), false);
  assert.throws(() => parseLua(fakeMetadata({ percent: 0.25 }).slice(0, 300)), /格式/);
  assert.throws(() => parseLua("os.exit()"), /格式/);
});

test("metadata: authors, single chapter file, no position", () => {
  const state = parseMetadata(fakeMetadata({ percent: 0.5, authors: "甲\n乙", xpointer: "/body/DocFragment/body/p.0" }))!;
  assert.equal(state.author, "甲、乙");
  assert.equal(state.fragment, 1);
  assert.equal(parseMetadata('return {\n    ["doc_pages"] = 3,\n}'), null);
});

test("percent is a share of the body, kept within the open chapter", () => {
  assert.equal(percent(0.4, at(1)), 50);
  assert.equal(percent(0.6, at(2)), 75);
  assert.equal(percent(0.3, at(2)), 50);
  assert.equal(percent(0.85, at(3)), 100);
  assert.equal(percent(0.1, at(1), "complete"), 100);
  assert.equal(percent(0.37, "/unknown"), 37);
});

async function library() {
  const dir = await mkdtemp(join(tmpdir(), "reading-log-"));
  const put = async (name: string, book: Uint8Array | string | null, metadata: string, when: number) => {
    const [, base, extension] = /^(.*)\.(\w+)$/.exec(name)!;
    await mkdir(join(dir, `${base}.sdr`), { recursive: true });
    if (book) await writeFile(join(dir, name), book);
    const path = join(dir, `${base}.sdr`, `metadata.${extension}.lua`);
    await writeFile(path, metadata);
    await utimes(path, when / 1000, when / 1000);
    return path;
  };
  return { dir, put };
}

test("collect: books beside their .sdr folder, other formats, missing books, broken files", async () => {
  const { dir, put } = await library();
  const when = 1_800_000_000_000;
  const path = await put("假書.v2.epub", novel, fakeMetadata({ percent: 0.6, xpointer: at(2) }), when);
  await put("論文.pdf", "pdf", fakeMetadata({ percent: 0.254, title: "" }), when);
  await put("gone.epub", null, fakeMetadata({ percent: 0.1 }), when);
  await put("broken.epub", novel, "return {", when);

  const result = await collectKoreader(dir, "", {});
  const date = { lastRead: localDate(when), readAt: when };
  assert.deepEqual(
    Object.values(result.cache).map((c) => c.entry),
    [
      { id: md5(novel), title: "假書", author: "某人", percent: 75, ...date },
      { id: md5(Buffer.from("pdf")), title: "論文", author: "某人", percent: 25, ...date },
    ],
  );
  assert.equal(result.unmatched, 1);
  assert.equal(result.warnings.length, 1);

  // Read further, and the other book deleted from the Kindle: its last progress is kept.
  await put("假書.v2.epub", null, fakeMetadata({ percent: 0.7, xpointer: at(2) }), when + 5000);
  await rm(join(dir, "論文.sdr"), { recursive: true });
  const later = await collectKoreader(dir, "", result.cache);
  assert.equal(later.cache[path].entry.percent, 88);
  assert.equal(Object.keys(later.cache).length, 2);
});

test("collect: a book kept elsewhere is found by KOReader's fingerprint", async () => {
  const { dir, put } = await library();
  const books = await mkdtemp(join(tmpdir(), "reading-log-"));
  await writeFile(join(books, "novel.epub"), novel);
  const fingerprint = await partialMd5(join(books, "novel.epub"));
  await put("elsewhere.epub", null, fakeMetadata({ percent: 0.4, xpointer: at(1), partialMd5: fingerprint }), 1.8e12);
  const { cache, unmatched } = await collectKoreader(dir, books, {});
  assert.equal(unmatched, 0);
  assert.equal(Object.values(cache)[0].entry.id, md5(novel));
});

test("collect: an empty or missing folder is an error", async () => {
  const { dir } = await library();
  await assert.rejects(collectKoreader(dir, "", {}), /沒有 KOReader/);
  await assert.rejects(collectKoreader(join(dir, "unplugged"), "", {}));
});

test("file times on a Kindle are read as UTC", async () => {
  const zone = process.env.TZ;
  process.env.TZ = "Asia/Taipei";
  try {
    const seen = Date.UTC(2026, 11, 24, 14, 52);
    const real = Date.UTC(2026, 11, 24, 22, 52);
    assert.equal(kindleTime(seen, real + 60_000), real);
    assert.equal(kindleTime(seen, seen + 60_000), seen);
  } finally {
    if (zone === undefined) delete process.env.TZ;
    else process.env.TZ = zone;
  }
  const { dir } = await library();
  await mkdir(join(dir, "documents", "sub"), { recursive: true });
  assert.equal(await onKindle(join(dir, "documents", "sub")), false);
  await mkdir(join(dir, "system"));
  await mkdir(join(dir, "koreader"));
  assert.equal(await onKindle(join(dir, "documents", "sub")), true);
});

test("the app a book was read in last wins", () => {
  const entry = { id: "a".repeat(32), title: "t", author: "a", percent: 60, lastRead: "2030-01-02", readAt: 2 };
  const older = { ...entry, percent: 30, readAt: 1 };
  assert.deepEqual(latestEntries([entry, older]), [entry]);
  assert.deepEqual(latestEntries([older, entry]), [entry]);
});
