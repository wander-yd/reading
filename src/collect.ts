// Reads the backup and EPUB folders from disk. Nothing in either folder is changed.
import { createHash } from "node:crypto";
import { readdir, readFile, stat } from "node:fs/promises";
import { join } from "node:path";
import { latestByHash, parseBackup, BookState } from "./lithium";
import { parseEpub } from "./epub";
import { chapterIndex, percentRead } from "./progress";
import { Entry } from "./log";

/** Remembers each EPUB's MD5 so unchanged files are not hashed again. */
export type HashCache = Record<string, { size: number; mtime: number; md5: string }>;

/** `readAt` is in milliseconds since 1970, UTC. */
export interface TimedEntry extends Entry {
  readAt: number;
}

/** One entry per book, the one read last. The same book can be read in several apps. */
export function latestEntries(entries: TimedEntry[]): TimedEntry[] {
  const latest = new Map<string, TimedEntry>();
  for (const entry of entries) {
    const seen = latest.get(entry.id);
    if (!seen || entry.readAt >= seen.readAt) latest.set(entry.id, entry);
  }
  return [...latest.values()];
}

export interface Collected {
  entries: TimedEntry[];
  /** Opened books for which no EPUB was found. */
  unmatched: number;
  warnings: string[];
  cache: HashCache;
}

export async function findFiles(dir: string, extension: string): Promise<string[]> {
  const found: string[] = [];
  for (const item of await readdir(dir, { withFileTypes: true })) {
    if (item.name.startsWith(".")) continue;
    const path = join(dir, item.name);
    if (item.isDirectory()) found.push(...(await findFiles(path, extension).catch(() => [])));
    else if (item.name.toLowerCase().endsWith(extension)) found.push(path);
  }
  return found.sort();
}

export function localDate(ms: number): string {
  const d = new Date(ms);
  const two = (n: number) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${two(d.getMonth() + 1)}-${two(d.getDate())}`;
}

/** Maps the MD5 of each EPUB to its path. */
export async function indexEpubs(paths: string[], oldCache: HashCache, warnings: string[]) {
  const cache: HashCache = {};
  const epubs = new Map<string, string>();
  for (const path of paths) {
    try {
      const { size, mtimeMs: mtime } = await stat(path);
      let known = oldCache[path];
      if (!known || known.size !== size || known.mtime !== mtime) {
        const md5 = createHash("md5").update(await readFile(path)).digest("hex");
        known = { size, mtime, md5 };
      }
      cache[path] = known;
      epubs.set(known.md5, path);
    } catch (error) {
      warnings.push(`讀不了 ${path}：${(error as Error).message}`);
    }
  }
  return { epubs, cache };
}

export async function collect(backupDir: string, epubDir: string, oldCache: HashCache): Promise<Collected> {
  const warnings: string[] = [];

  const backups = await findFiles(backupDir, ".libak");
  if (!backups.length) throw new Error(`資料夾裡沒有 .libak 備份檔：${backupDir}`);
  const states: BookState[] = [];
  let readable = 0;
  for (const path of backups) {
    try {
      states.push(...parseBackup(await readFile(path)));
      readable++;
    } catch (error) {
      warnings.push(`讀不了備份 ${path}：${(error as Error).message}`);
    }
  }
  if (!readable) throw new Error(warnings.join("\n"));
  const books = latestByHash(states);

  const { epubs, cache } = await indexEpubs(await findFiles(epubDir, ".epub"), oldCache, warnings);

  const entries: TimedEntry[] = [];
  let unmatched = 0;
  for (const state of books.values()) {
    const path = epubs.get(state.hash);
    if (!path) {
      unmatched++;
      continue;
    }
    try {
      const book = parseEpub(await readFile(path));
      entries.push({
        id: state.hash,
        title: book.title || path.replace(/^.*[\\/]/, "").replace(/\.epub$/i, ""),
        author: book.author,
        percent: percentRead(book, chapterIndex(book, state.url), state.position),
        lastRead: localDate(state.lastOpened),
        readAt: state.lastOpened,
      });
    } catch (error) {
      warnings.push(`讀不了 ${path}：${(error as Error).message}`);
    }
  }
  return { entries, unmatched, warnings, cache };
}
