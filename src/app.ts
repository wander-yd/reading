// Reads the progress files the Reading Android app writes into a synced folder:
// <folder>/.reading/progress-<device>.json. Nothing in the folder is changed.
import { readdir, readFile } from "node:fs/promises";
import { join } from "node:path";
import { findFiles, HashCache, indexEpubs, latestEntries, localDate, TimedEntry } from "./collect";
import { parseEpub } from "./epub";
import { chapterIndex, percentRead } from "./progress";

export interface AppBook {
  md5: string;
  title: string;
  author: string;
  /** The app's figure for the whole book, 0 to 100. */
  percent: number;
  readAt: number;
  finished: boolean;
  /** Current chapter file inside the EPUB, and the position within it, 0 to 1. */
  href?: string;
  progression?: number;
}

export interface AppCollected {
  entries: TimedEntry[];
  warnings: string[];
  cache: HashCache;
}

const PROGRESS_FILE = /^progress-.*\.json$/i;

export async function findAppFiles(dir: string): Promise<string[]> {
  const found: string[] = [];
  for (const item of await readdir(dir, { withFileTypes: true })) {
    const path = join(dir, item.name);
    if (!item.isDirectory()) continue;
    if (item.name === ".reading") {
      const names = await readdir(path).catch(() => []);
      found.push(...names.filter((n) => PROGRESS_FILE.test(n)).map((n) => join(path, n)));
    } else if (!item.name.startsWith(".")) {
      found.push(...(await findAppFiles(path).catch(() => [])));
    }
  }
  return found.sort();
}

/** Books with anything missing or odd are left out. */
export function parseAppProgress(source: string): AppBook[] {
  const data = JSON.parse(source);
  if (data?.format !== "reading-app-progress" || data.version !== 1 || !Array.isArray(data.books)) {
    throw new Error("看不懂的進度檔格式，請更新外掛");
  }
  const books: AppBook[] = [];
  for (const book of data.books) {
    const md5 = String(book?.md5 ?? "").toLowerCase();
    const readAt = Date.parse(book?.lastRead);
    if (!/^[0-9a-f]{32}$/.test(md5) || !Number.isFinite(readAt) || !Number.isFinite(book.percent)) continue;
    books.push({
      md5,
      title: typeof book.title === "string" ? book.title.trim() : "",
      author: typeof book.author === "string" ? book.author.trim() : "",
      percent: Math.min(100, Math.max(0, book.percent)),
      readAt,
      finished: book.finished === true,
      ...(typeof book.href === "string" && Number.isFinite(book.progression)
        ? { href: book.href, progression: book.progression }
        : {}),
    });
  }
  return books;
}

/**
 * With the EPUB at hand (in `dir` or `epubDir`, which may be empty), the percent is worked out over
 * the body of the book, as for Lithium. Otherwise the app's own figure is used.
 */
export async function collectApp(dir: string, epubDir: string, oldCache: HashCache): Promise<AppCollected> {
  const files = await findAppFiles(dir);
  if (!files.length) throw new Error(`資料夾裡沒有 Reading App 的進度檔：${dir}`);

  const warnings: string[] = [];
  const books = new Map<string, AppBook>();
  for (const path of files) {
    try {
      for (const book of parseAppProgress(await readFile(path, "utf8"))) {
        const seen = books.get(book.md5);
        if (!seen || book.readAt > seen.readAt) books.set(book.md5, book);
      }
    } catch (error) {
      warnings.push(`讀不了 ${path}：${(error as Error).message}`);
    }
  }

  let paths: string[] = [];
  if ([...books.values()].some((b) => b.href !== undefined)) {
    for (const folder of [dir, epubDir]) {
      if (folder) paths.push(...(await findFiles(folder, ".epub").catch(() => [])));
    }
  }
  const { epubs, cache } = await indexEpubs(paths, oldCache, warnings);

  const entries: TimedEntry[] = [];
  for (const book of books.values()) {
    let { title, author } = book;
    let percent: number | null = null;
    const path = epubs.get(book.md5);
    if (path && book.href !== undefined) {
      try {
        const epub = parseEpub(await readFile(path));
        title = epub.title || title;
        author = epub.author || author;
        percent = percentRead(epub, chapterIndex(epub, book.href), book.progression!);
      } catch (error) {
        warnings.push(`讀不了 ${path}，改用 App 的進度：${(error as Error).message}`);
      }
    }
    entries.push({
      id: book.md5,
      title,
      author,
      percent: book.finished ? 100 : (percent ?? Math.round(book.percent)),
      lastRead: localDate(book.readAt),
      readAt: book.readAt,
    });
  }
  return { entries: latestEntries(entries), warnings, cache };
}
