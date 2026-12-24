import { test } from "node:test";
import assert from "node:assert/strict";
import { mkdir, mkdtemp, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { collect, localDate } from "../src/collect";
import { parseEpub } from "../src/epub";
import { latestByHash, parseBackup } from "../src/lithium";
import { END, Entry, mergeLog, START } from "../src/log";
import { backMatterStart, chapterIndex, percentRead } from "../src/progress";
import { ChangeDetector, folderSignature } from "../src/watch";
import { fakeBackup, fakeEpub, md5 } from "./fixtures";

const chapters = (...list: [string, number][]) => list.map(([heading, chars]) => ({ heading, chars }));
const novel = fakeEpub(
  "假書 &amp; 續集",
  "某人",
  chapters(["目錄", 100], ["第1章 開始", 400], ["第2章 結束", 400], ["致谢", 100], ["", 200]),
);

test("backup: only opened books, latest state wins", () => {
  const t = 1_800_000_000_000;
  const states = parseBackup(
    fakeBackup([
      { hash: "A".repeat(32), url: "a", position: 0.1, lastOpened: t },
      { hash: "a".repeat(32), url: "b", position: 0.5, lastOpened: t + 1 },
      { hash: "b".repeat(32), url: "a", position: 0, lastOpened: 0 },
    ]),
  );
  assert.equal(states.length, 2);
  assert.deepEqual(latestByHash(states).get("a".repeat(32)), {
    hash: "a".repeat(32),
    url: "b",
    position: 0.5,
    lastOpened: t + 1,
  });
});

test("epub: title, author, headings", () => {
  const book = parseEpub(novel);
  assert.equal(book.title, "假書 & 續集");
  assert.equal(book.author, "某人");
  assert.deepEqual(
    book.chapters.map((c) => [c.heading, c.chars]),
    [["目錄", 100], ["第1章 開始", 400], ["第2章 結束", 400], ["致谢", 100], ["", 200]],
  );
});

test("percent leaves out back matter", () => {
  const book = parseEpub(novel);
  assert.equal(backMatterStart(book.chapters), 3);
  assert.equal(percentRead(book, chapterIndex(book, "OEBPS/Text/c2.xhtml"), 1), 100);
  assert.equal(percentRead(book, chapterIndex(book, "OEBPS/Text/c1.xhtml"), 0.5), 33);
  assert.equal(percentRead(book, chapterIndex(book, "OEBPS/Text/c4.xhtml"), 0), 100);
  assert.equal(percentRead(book, chapterIndex(book, "OEBPS/Text/missing.xhtml"), 0), null);
});

test("a back-matter heading early on, or before later chapters, is not the end", () => {
  const early = parseEpub(fakeEpub("t", "a", chapters(["版權", 100], ["第1章", 900])));
  assert.equal(backMatterStart(early.chapters), 2);
  const between = parseEpub(fakeEpub("t", "a", chapters(["第1章", 500], ["注释", 100], ["第2章", 500])));
  assert.equal(backMatterStart(between.chapters), 3);
});

const entry: Entry = { id: "c".repeat(32), title: "A | [[B]]", author: "X", percent: 40, lastRead: "2030-01-02" };

test("log: keeps the 讀完 mark, other rows, and text outside the table", () => {
  const first = mergeLog(null, [entry, { ...entry, id: "d".repeat(32), title: "舊書", lastRead: "2029-01-01" }], 2);
  assert.match(first, /A \\\| \\\[\\\[B\\\]\\\]/);
  assert.match(first, /另有 2 本/);
  const edited = first.replace("| 2030-01-02 |  |", "| 2030-01-02 | ✓ |") + "\n我的筆記\n";
  const second = mergeLog(edited, [{ ...entry, percent: 55, lastRead: "2030-02-01" }], 0);
  assert.match(second, /\| 100% \| 2030-02-01 \| ✓ \|/);
  assert.match(second, /舊書/);
  assert.match(second, /我的筆記/);
  assert.doesNotMatch(second, /另有/);
  assert.equal(mergeLog(second, [{ ...entry, percent: 55, lastRead: "2030-02-01" }], 0), second);
});

test("log: refuses to overwrite a changed table", () => {
  assert.throws(() => mergeLog(`${START}\n| 書名 | 評分 |\n${END}`, [entry], 0), /欄位/);
  assert.throws(() => mergeLog(`${START}\n`, [entry], 0), /標記/);
});

test("collect: matches backup to EPUB files in subfolders", async () => {
  const dir = await mkdtemp(join(tmpdir(), "reading-log-"));
  await mkdir(join(dir, "books", "sub"), { recursive: true });
  await writeFile(join(dir, "books", "sub", "novel.epub"), novel);
  await writeFile(join(dir, "books", "broken.epub"), "not a zip");
  const lastOpened = 1_800_000_000_000;
  await writeFile(
    join(dir, "one.libak"),
    fakeBackup([
      { hash: md5(novel), url: "OEBPS/Text/c2.xhtml", position: 1, lastOpened },
      { hash: "e".repeat(32), url: "x", position: 0, lastOpened },
    ]),
  );
  const result = await collect(dir, join(dir, "books"), {});
  assert.deepEqual(result.entries, [
    { id: md5(novel), title: "假書 & 續集", author: "某人", percent: 100, lastRead: localDate(lastOpened), readAt: lastOpened },
  ]);
  assert.equal(result.unmatched, 1);
  assert.equal(Object.keys(result.cache).length, 2);
});

test("watch: updates once, after a new file has stopped changing", async () => {
  const dir = await mkdtemp(join(tmpdir(), "reading-log-"));
  const changes = new ChangeDetector();
  const look = async () => changes.shouldUpdate(await folderSignature(dir, dir));
  changes.markHandled(await folderSignature(dir, dir));
  assert.equal(await look(), false);
  await writeFile(join(dir, "new.libak"), "half");
  assert.equal(await look(), false);
  await writeFile(join(dir, "new.libak"), "half and the rest");
  assert.equal(await look(), false);
  assert.equal(await look(), true);
  changes.markHandled(await folderSignature(dir, dir));
  assert.equal(await look(), false);
  await writeFile(join(dir, ".syncthing.book.epub.tmp"), "partial");
  await writeFile(join(dir, "notes.txt"), "unrelated");
  assert.equal(await look(), false);
  assert.equal(await look(), false);
});
