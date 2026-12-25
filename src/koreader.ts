// Reads KOReader's progress. For Book.epub it keeps Book.sdr/metadata.epub.lua beside the book.
// Nothing in the folder is changed.
import { createHash } from "node:crypto";
import { open, readdir, readFile, stat } from "node:fs/promises";
import { basename, dirname, extname, resolve } from "node:path";
import { findFiles, localDate, TimedEntry } from "./collect";
import { Book, parseEpub } from "./epub";
import { LuaTable, parseLua } from "./lua";
import { percentRead } from "./progress";

export interface KoreaderState {
  title: string;
  author: string;
  /** Share of the whole book's pages, 0 to 1. */
  percent: number | null;
  /** 1-based position of the current chapter in the EPUB's spine. */
  fragment: number | null;
  /** Marked as finished in KOReader. */
  complete: boolean;
  partialMd5: string;
}

/** The last known progress of every book, by metadata file. It lets the Kindle be unplugged. */
export type KoreaderCache = Record<string, { signature: string; entry: TimedEntry }>;

export interface KoreaderCollected {
  unmatched: number;
  warnings: string[];
  cache: KoreaderCache;
}

/** Change this when percentages are worked out differently, so that cached ones are redone. */
const CACHE_FORMAT = 1;
const METADATA = /\.sdr[\\/]metadata\.([^\\/]+)\.lua$/i;

export async function findMetadata(dir: string): Promise<string[]> {
  return (await findFiles(dir, ".lua")).filter((path) => METADATA.test(path));
}

/** null when the file has no reading position, as when a book's settings were reset. */
export function parseMetadata(source: string): KoreaderState | null {
  const data = parseLua(source);
  const table = (key: string): LuaTable => {
    const value = data.get(key);
    return value instanceof Map ? value : new Map();
  };
  const text = (value: unknown) => (typeof value === "string" ? value.trim() : "");

  const finished = data.get("percent_finished");
  const percent = typeof finished === "number" ? finished : null;
  const complete = table("summary").get("status") === "complete";
  if (percent === null && !complete) return null;

  // A book with a single chapter file has no number after DocFragment.
  const fragment = /^\/body\/DocFragment(?:\[(\d+)\])?(?:[/.]|$)/.exec(text(data.get("last_xpointer")));
  const props = table("doc_props");
  return {
    title: text(props.get("title")),
    author: text(props.get("authors")).split(/\s*\n\s*/).filter(Boolean).join("、"),
    percent,
    fragment: fragment ? Number(fragment[1] ?? 1) : null,
    complete,
    partialMd5: text(data.get("partial_md5_checksum")).toLowerCase(),
  };
}

/** KOReader's quick fingerprint of a file: 1 KB samples at 0, 1 KB, 4 KB, 16 KB and so on. */
export async function partialMd5(path: string): Promise<string> {
  const hash = createHash("md5");
  const file = await open(path);
  try {
    for (let i = -1; i <= 10; i++) {
      const { bytesRead, buffer } = await file.read(Buffer.alloc(1024), 0, 1024, i < 0 ? 0 : 1024 * 4 ** i);
      if (!bytesRead) break;
      hash.update(buffer.subarray(0, bytesRead));
    }
  } finally {
    await file.close();
  }
  return hash.digest("hex");
}

/**
 * KOReader counts pages of the whole book. Turned into a share of the body, as for Lithium, by
 * keeping the page share within the chapter that KOReader says is open.
 */
export function koreaderPercent(state: KoreaderState, book: Book | null): number | null {
  if (state.complete) return 100;
  if (state.percent === null) return null;
  const share = Math.min(1, Math.max(0, state.percent));
  const index = book ? book.chapters.findIndex((c) => c.fragment === state.fragment) : -1;
  if (book && index >= 0) {
    const sizes = book.chapters.map((c) => (c.linear ? c.chars : 0));
    const sum = (list: number[]) => list.reduce((a, b) => a + b, 0);
    const position = sizes[index] ? (share * sum(sizes) - sum(sizes.slice(0, index))) / sizes[index] : 0;
    const percent = percentRead(book, index, position);
    if (percent !== null) return percent;
  }
  return Math.round(share * 100);
}

const isFile = (path: string) =>
  stat(path).then(
    (info) => info.isFile(),
    () => false,
  );

/** Whether the folder is on a Kindle connected by USB, going by the folders at the top of the drive. */
export async function onKindle(dir: string): Promise<boolean> {
  for (let at = resolve(dir); ; at = dirname(at)) {
    const names: string[] = await readdir(at).catch(() => []);
    if (["documents", "system", "koreader"].every((name) => names.includes(name))) return true;
    if (dirname(at) === at) return false;
  }
}

/**
 * A Kindle writes file times in UTC on a drive format that has no time zone, and the computer reads
 * them as local time. Left alone when undoing that would give a time still to come.
 */
export function kindleTime(mtime: number, now = Date.now()): number {
  const fixed = mtime - new Date(mtime).getTimezoneOffset() * 60_000;
  return fixed > now + 10 * 60_000 ? mtime : fixed;
}

/**
 * Books are looked for beside their .sdr folder first, then in `epubDir` (may be empty), which
 * covers KOReader's other places for metadata.
 */
export async function collectKoreader(dir: string, epubDir: string, old: KoreaderCache): Promise<KoreaderCollected> {
  const files = await findMetadata(dir);
  if (!files.length) throw new Error(`資料夾裡沒有 KOReader 的進度檔：${dir}`);

  const kindle = await onKindle(dir);
  let epubs: Promise<Map<string, string>> | null = null;
  const indexEpubs = async () => {
    const index = new Map<string, string>();
    for (const path of epubDir ? await findFiles(epubDir, ".epub").catch(() => []) : []) {
      const hash = await partialMd5(path).catch(() => "");
      if (hash) index.set(hash, path);
    }
    return index;
  };

  const warnings: string[] = [];
  const cache = { ...old };
  let unmatched = 0;
  for (const path of files) {
    try {
      let state: KoreaderState | null | undefined;
      const readState = async () => (state === undefined ? (state = parseMetadata(await readFile(path, "utf8"))) : state);

      let bookPath: string | undefined = `${dirname(path).slice(0, -".sdr".length)}.${METADATA.exec(path)![1]}`;
      if (!(await isFile(bookPath))) {
        const found = await readState();
        if (!found) continue;
        bookPath = (await (epubs ??= indexEpubs())).get(found.partialMd5);
        if (!bookPath) {
          unmatched++;
          continue;
        }
      }

      const [meta, info] = await Promise.all([stat(path), stat(bookPath)]);
      const signature = [CACHE_FORMAT, meta.size, meta.mtimeMs, bookPath, info.size, info.mtimeMs].join("|");
      if (old[path]?.signature === signature) continue;
      const found = await readState();
      if (!found) continue;

      const readAt = kindle ? kindleTime(meta.mtimeMs) : meta.mtimeMs;
      const bytes = await readFile(bookPath);
      const extension = extname(bookPath);
      let book: Book | null = null;
      if (extension.toLowerCase() === ".epub") {
        try {
          book = parseEpub(bytes);
        } catch (error) {
          warnings.push(`讀不了 ${bookPath}，改用 KOReader 的進度：${(error as Error).message}`);
        }
      }
      cache[path] = {
        signature,
        entry: {
          id: createHash("md5").update(bytes).digest("hex"),
          title: book?.title || found.title || basename(bookPath, extension),
          author: book?.author || found.author,
          percent: koreaderPercent(found, book),
          lastRead: localDate(readAt),
          readAt,
        },
      };
    } catch (error) {
      warnings.push(`讀不了 ${path}：${(error as Error).message}`);
    }
  }
  return { unmatched, warnings, cache };
}
