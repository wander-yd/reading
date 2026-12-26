// PDFs read inside Obsidian, in its own viewer or in the Forma plugin. Progress is the furthest page
// reached, because Obsidian reopens a PDF at its first page.
import { localDate, TimedEntry } from "./collect";

export interface PdfLook {
  path: string;
  /** 1-based. */
  page: number;
  pages: number;
}

/** Looks, one every 30 seconds, before a PDF counts: the third is a minute after the first. */
const LOOKS_NEEDED = 3;

export class PdfSession {
  private current = "";
  private seen = new Map<string, { looks: number; page: number }>();

  /** `look` is the PDF in front, or null. True when it should be written to the log. */
  shouldRecord(look: PdfLook | null): boolean {
    if (!look) {
      this.current = "";
      return false;
    }
    const state = this.seen.get(look.path) ?? { looks: 0, page: 0 };
    this.seen.set(look.path, state);
    // Coming back to a PDF records it again, so that the date is brought up to date. One left open
    // and untouched is not recorded again, however long it stays.
    if (this.current !== look.path) state.page = 0;
    this.current = look.path;
    if (++state.looks < LOOKS_NEEDED || look.page === state.page) return false;
    state.page = look.page;
    return true;
  }
}

/** What Forma's read-only API reports for a PDF. */
export interface FormaRead extends PdfLook {
  /** Milliseconds since 1970, UTC. */
  at: number;
}

/** Forma's recent PDF reads. Empty when Forma is off, too old, or answers with something else. */
export function formaReads(api: unknown): FormaRead[] {
  let reads: unknown;
  try {
    reads = (api as { pdfReads?: () => unknown })?.pdfReads?.();
  } catch {
    return [];
  }
  if (!Array.isArray(reads)) return [];
  return reads.flatMap((read) => {
    const { path, page, pages } = read ?? {};
    const at = typeof read?.at === "string" ? Date.parse(read.at) : read?.at;
    if (typeof path !== "string" || !(page >= 1) || !(pages >= 1) || !(at > 0)) return [];
    return [{ path, page, pages, at }];
  });
}

export interface PdfLog {
  /** The id given to each file, kept even if highlights are later saved into it. */
  files: Record<string, { id: string; pages: number }>;
  books: Record<string, { page: number; entry: TimedEntry }>;
  /** The newest Forma read already taken in, by path. */
  forma: Record<string, number>;
}

export const emptyPdfLog = (): PdfLog => ({ files: {}, books: {}, forma: {} });

/** `id` is asked for only when the file is new, or has a different number of pages than before. */
export async function recordPdf(
  log: PdfLog,
  look: PdfLook,
  title: string,
  now: number,
  id: () => Promise<string>,
): Promise<TimedEntry> {
  let file = log.files[look.path];
  if (!file || file.pages !== look.pages) file = log.files[look.path] = { id: await id(), pages: look.pages };
  const before = log.books[file.id];
  const page = Math.min(look.pages, Math.max(look.page, before?.page ?? 0));
  // A report can arrive late: never move the date back.
  const readAt = Math.max(now, before?.entry.readAt ?? 0);
  const entry: TimedEntry = {
    id: file.id,
    title,
    author: "",
    percent: Math.round((page / look.pages) * 100),
    lastRead: localDate(readAt),
    readAt,
  };
  log.books[file.id] = { page, entry };
  return entry;
}
