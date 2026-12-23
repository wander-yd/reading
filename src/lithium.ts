// Reads Lithium (Android EPUB reader) .libak backups: a ZIP holding one protobuf file, "data".
// Only the fields needed for a reading log are decoded; highlights and bookmarks are ignored.
import { unzipSync } from "fflate";

export interface BookState {
  /** MD5 of the EPUB file, lower case. */
  hash: string;
  /** Path of the current chapter file inside the EPUB. */
  url: string;
  /** Position within that chapter file, 0 to 1. */
  position: number;
  /** Milliseconds since 1970, UTC. */
  lastOpened: number;
}

type Field = { num: number; value: number | Uint8Array };

function readFields(buf: Uint8Array): Field[] {
  const fields: Field[] = [];
  let i = 0;
  const varint = (): number => {
    let result = 0;
    let scale = 1;
    for (;;) {
      if (i >= buf.length) throw new Error("備份資料不完整");
      const byte = buf[i++];
      // Multiplication, not shifts: timestamps do not fit in 32 bits.
      result += (byte & 0x7f) * scale;
      if (byte < 0x80) return result;
      scale *= 128;
    }
  };
  const take = (length: number): Uint8Array => {
    if (i + length > buf.length) throw new Error("備份資料不完整");
    return buf.subarray(i, (i += length));
  };
  while (i < buf.length) {
    const key = varint();
    const num = Math.floor(key / 8);
    const type = key % 8;
    if (type === 0) fields.push({ num, value: varint() });
    else if (type === 1) fields.push({ num, value: take(8) });
    else if (type === 2) fields.push({ num, value: take(varint()) });
    else if (type === 5) fields.push({ num, value: take(4) });
    else throw new Error("看不懂的備份格式（Lithium 版本可能改了）");
  }
  return fields;
}

const BOOK = 3;
const HASH = 1;
const CURRENT_POSITION = 2;
const LAST_OPENED = 5;

const text = new TextDecoder();

/** Books that have been opened and have a saved position. */
export function parseBackup(file: Uint8Array): BookState[] {
  const data = unzipSync(file)["data"];
  if (!data) throw new Error("不是 Lithium 備份檔（裡面沒有 data）");

  const books: BookState[] = [];
  for (const entry of readFields(data)) {
    if (entry.num !== BOOK || typeof entry.value === "number") continue;
    const fields = readFields(entry.value);
    const bytes = (num: number) => {
      const value = fields.find((f) => f.num === num)?.value;
      return value instanceof Uint8Array ? text.decode(value) : "";
    };
    const lastOpened = fields.find((f) => f.num === LAST_OPENED)?.value;
    const hash = bytes(HASH).toLowerCase();
    const current = bytes(CURRENT_POSITION);
    if (!hash || !current || typeof lastOpened !== "number" || lastOpened === 0) continue;

    let parsed: { url?: unknown; position?: unknown };
    try {
      parsed = JSON.parse(current);
    } catch {
      continue;
    }
    if (typeof parsed.url !== "string" || typeof parsed.position !== "number") continue;
    books.push({ hash, url: parsed.url, position: parsed.position, lastOpened });
  }
  return books;
}

/** One state per book. The same book can appear several times, in one backup or across backups. */
export function latestByHash(states: BookState[]): Map<string, BookState> {
  const latest = new Map<string, BookState>();
  for (const state of states) {
    const seen = latest.get(state.hash);
    if (!seen || state.lastOpened > seen.lastOpened) latest.set(state.hash, state);
  }
  return latest;
}
