import { test } from "node:test";
import assert from "node:assert/strict";
import { mkdir, mkdtemp, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { collectApp, parseAppProgress } from "../src/app";
import { localDate } from "../src/collect";
import { emptyPdfLog, formaReads, PdfSession, recordPdf } from "../src/pdf";
import { appSignature } from "../src/watch";
import { fakeEpub, md5 } from "./fixtures";

const novel = fakeEpub("假書", "某人", [
  { heading: "第1章", chars: 400 },
  { heading: "第2章", chars: 400 },
  { heading: "致谢", chars: 200 },
]);
const when = "2030-01-02T03:04:05.000Z";
const progress = (...books: object[]) => JSON.stringify({ format: "reading-app-progress", version: 1, books });

test("app: reads progress files, leaves out back matter when the EPUB is there", async () => {
  const dir = await mkdtemp(join(tmpdir(), "reading-app-"));
  await mkdir(join(dir, "sub", ".reading"), { recursive: true });
  await writeFile(join(dir, "novel.epub"), novel);
  const book = { md5: md5(novel).toUpperCase(), title: "App 的書名", author: null, percent: 80, lastRead: when };
  await writeFile(
    join(dir, "sub", ".reading", "progress-phone.json"),
    progress(
      { ...book, href: "OEBPS/Text/c1.xhtml", progression: 1 },
      { md5: "a".repeat(32), title: "MOBI 書", percent: 41.6, lastRead: when },
      { md5: "b".repeat(32), title: "讀完", percent: 90, lastRead: when, finished: true },
      { md5: "bad", title: "x", percent: 1, lastRead: when },
    ),
  );
  await writeFile(
    join(dir, "sub", ".reading", "progress-tablet.json"),
    progress({ ...book, percent: 1, lastRead: "2029-01-01T00:00:00Z" }),
  );
  await writeFile(join(dir, "sub", ".reading", "progress-half.json"), '{"format":');

  const result = await collectApp(dir, "", {});
  const lastRead = localDate(Date.parse(when));
  assert.deepEqual(
    result.entries.map((e) => [e.title, e.author, e.percent, e.lastRead]),
    [
      ["假書", "某人", 100, lastRead],
      ["MOBI 書", "", 42, lastRead],
      ["讀完", "", 100, lastRead],
    ],
  );
  assert.equal(result.warnings.length, 1);
  assert.match(await appSignature(dir), /progress-phone\.json/);
});

test("app: no progress file, or a format from the future", async () => {
  await assert.rejects(collectApp(await mkdtemp(join(tmpdir(), "reading-app-")), "", {}), /進度檔/);
  assert.throws(() => parseAppProgress('{"format":"reading-app-progress","version":2,"books":[]}'), /格式/);
});

test("pdf: counts after a minute, records page changes and returns, not an idle one", () => {
  const session = new PdfSession();
  const a = { path: "a.pdf", page: 1, pages: 10 };
  assert.deepEqual([a, a, a, a].map((l) => session.shouldRecord(l)), [false, false, true, false]);
  assert.equal(session.shouldRecord({ ...a, page: 4 }), true);
  assert.equal(session.shouldRecord(null), false);
  assert.equal(session.shouldRecord({ ...a, page: 4 }), true);
});

test("pdf: furthest page, and the same id after highlights are saved into the file", async () => {
  const log = emptyPdfLog();
  const look = { path: "a.pdf", page: 5, pages: 10 };
  await recordPdf(log, look, "a", 1000, async () => "1".repeat(32));
  const back = await recordPdf(log, { ...look, page: 1 }, "a", 2000, async () => "2".repeat(32));
  assert.deepEqual([back.id, back.percent, back.readAt], ["1".repeat(32), 50, 2000]);
  const renamed = await recordPdf(log, { ...look, path: "b.pdf", page: 1 }, "b", 3000, async () => "1".repeat(32));
  assert.equal(renamed.percent, 50);
});

test("forma: takes what is well formed, and nothing when Forma is off", () => {
  const good = { path: "a.pdf", page: 3, pages: 10, at: 5000 };
  const iso = { ...good, path: "b.pdf", at: "1970-01-01T00:00:09Z" };
  const api = { pdfReads: () => [good, iso, { ...good, page: 0 }, { path: 1 }, null] };
  assert.deepEqual(formaReads(api), [good, { ...iso, at: 9000 }]);
  assert.deepEqual(formaReads(undefined), []);
  assert.deepEqual(formaReads({ pdfReads: () => { throw new Error("off"); } }), []);
});

test("pdf: a late report does not move the date back", async () => {
  const log = emptyPdfLog();
  const look = { path: "a.pdf", page: 2, pages: 10 };
  await recordPdf(log, look, "a", 9000, async () => "1".repeat(32));
  const late = await recordPdf(log, { ...look, page: 6 }, "a", 4000, async () => "1".repeat(32));
  assert.deepEqual([late.percent, late.readAt], [60, 9000]);
});
