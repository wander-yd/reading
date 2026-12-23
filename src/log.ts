// The reading log is one Markdown table between two markers. The plugin rewrites the table only:
// text outside the markers is left alone, and whatever is typed in the 讀完 column is kept.

export interface Entry {
  id: string;
  title: string;
  author: string;
  percent: number | null;
  /** YYYY-MM-DD, local time. */
  lastRead: string;
}

interface Row extends Omit<Entry, "percent"> {
  percent: string;
  finished: string;
}

export const START = "<!-- reading-log:start -->";
export const END = "<!-- reading-log:end -->";
const COLUMNS = ["書名", "作者", "進度", "最後閱讀", "讀完", "ID"];
const HEADER = `| ${COLUMNS.join(" | ")} |`;
const SEPARATOR = "| --- | --- | ---: | --- | :---: | --- |";
const UNMATCHED = /^另有 \d+ 本開過的書找不到對應的 EPUB。$/;

// Titles come from arbitrary EPUB files, so keep them from turning into links, embeds or HTML.
const escapeCell = (value: string) => value.replace(/\s+/g, " ").replace(/[\\|[\]<`]/g, "\\$&");
const unescapeCell = (value: string) => value.replace(/\\([\\|[\]<`])/g, "$1");

function splitRow(line: string): string[] | null {
  const trimmed = line.trim();
  if (!trimmed.startsWith("|")) return null;
  const cells = trimmed.match(/(?:\\.|[^\\|])*\|/g) ?? [];
  return cells.slice(1).map((c) => c.slice(0, -1).trim());
}

function parseBlock(block: string): { rows: Map<string, Row>; others: string[] } {
  const rows = new Map<string, Row>();
  const others: string[] = [];
  for (const line of block.split(/\r?\n/)) {
    if (!line.trim() || UNMATCHED.test(line.trim())) continue;
    const cells = splitRow(line);
    if (cells && cells[0] === COLUMNS[0]) {
      if (cells.join("|") !== COLUMNS.join("|")) {
        throw new Error("閱讀紀錄表格的欄位被改過，沒有寫入。請改回原本的欄位。");
      }
      continue;
    }
    if (cells && cells.every((c) => /^:?-+:?$/.test(c))) continue;
    if (cells && cells.length === COLUMNS.length && /^[0-9a-f]{32}$/.test(cells[5])) {
      const [title, author, percent, lastRead, finished, id] = cells;
      const earlier = rows.get(id)?.finished;
      rows.set(id, {
        id,
        title: unescapeCell(title),
        author: unescapeCell(author),
        percent,
        lastRead,
        finished: finished || earlier || "",
      });
    } else {
      others.push(line);
    }
  }
  return { rows, others };
}

/** Returns the new content of the log note. `existing` is null when the note does not exist yet. */
export function mergeLog(existing: string | null, entries: Entry[], unmatched: number): string {
  const content = existing ?? "# 閱讀紀錄\n";
  const start = content.indexOf(START);
  const end = content.indexOf(END);
  if ((start < 0) !== (end < 0) || end < start) {
    throw new Error("閱讀紀錄的標記不完整，沒有寫入。請補回 reading-log 的開始和結束標記。");
  }

  const { rows, others } = parseBlock(start < 0 ? "" : content.slice(start + START.length, end));
  for (const entry of entries) {
    rows.set(entry.id, {
      ...entry,
      percent: entry.percent === null ? "—" : `${entry.percent}%`,
      finished: rows.get(entry.id)?.finished ?? "",
    });
  }

  const sorted = [...rows.values()].sort(
    (a, b) => b.lastRead.localeCompare(a.lastRead) || a.title.localeCompare(b.title),
  );
  const table = sorted.map((r) => {
    const percent = r.finished ? "100%" : r.percent;
    const cells = [escapeCell(r.title), escapeCell(r.author), percent, r.lastRead, r.finished, r.id];
    return `| ${cells.join(" | ")} |`;
  });
  const block = [
    START,
    "",
    HEADER,
    SEPARATOR,
    ...table,
    ...(others.length ? ["", ...others] : []),
    ...(unmatched ? ["", `另有 ${unmatched} 本開過的書找不到對應的 EPUB。`] : []),
    "",
    END,
  ].join("\n");

  if (start < 0) return `${content.trimEnd()}\n\n${block}\n`;
  return content.slice(0, start) + block + content.slice(end + END.length);
}
