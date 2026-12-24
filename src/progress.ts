// Whole-book percent, counted over the body of the book only.
import { Book, Chapter } from "./epub";

const BACK_MATTER = [
  /^(致\s*[謝谢]|鳴謝|鸣谢|參考(文獻|書目|資料)|参考(文献|书目|资料)|註\s*釋|注\s*释|註解|注解|尾註|尾注|附錄|附录|版權|版权|索引)/,
  /^(acknowledge?ments?|references|bibliography|(end|foot)?notes|index|glossary|about the authors?|also by\b.*|copyright|appendix\b.*|appendices)\s*[:：]?$/i,
];
const NUMBERED_CHAPTER = /^(第\s*[0-9一二三四五六七八九十百零〇兩两]+\s*[章回節节部卷]|chapter\s+\S+|\d{1,3}([\s.、:：]|$))/i;

/** Back matter is only looked for after this share of the book, so front matter is never cut. */
const EARLIEST_BACK_MATTER = 0.4;

/** Index of the first back-matter chapter file, or chapters.length when none is recognised. */
export function backMatterStart(chapters: Chapter[]): number {
  const total = chapters.reduce((sum, c) => sum + c.chars, 0);
  let lastNumbered = -1;
  chapters.forEach((c, i) => {
    if (NUMBERED_CHAPTER.test(c.heading)) lastNumbered = i;
  });
  let before = 0;
  for (let i = 0; i < chapters.length; i++) {
    const { heading, chars } = chapters[i];
    if (i > lastNumbered && before >= total * EARLIEST_BACK_MATTER && BACK_MATTER.some((p) => p.test(heading))) {
      return i;
    }
    before += chars;
  }
  return chapters.length;
}

/** Index of the chapter with this path inside the EPUB, or -1. */
export function chapterIndex(book: Book, url: string): number {
  const wanted = url.split("#")[0].replace(/^\/+/, "");
  const index = book.chapters.findIndex((c) => c.path === wanted);
  if (index >= 0) return index;
  let decoded = wanted;
  try {
    decoded = decodeURIComponent(wanted);
  } catch {
    // Keep as written.
  }
  return book.chapters.findIndex((c) => c.path === decoded);
}

/** 0 to 100, or null when the saved chapter is not in this EPUB. */
export function percentRead(book: Book, index: number, position: number): number | null {
  if (index < 0) return null;

  const end = backMatterStart(book.chapters);
  if (index >= end) return 100;
  const size = (c: Chapter) => (c.linear ? c.chars : 0);
  const total = book.chapters.slice(0, end).reduce((sum, c) => sum + size(c), 0);
  if (total === 0) return null;
  const read =
    book.chapters.slice(0, index).reduce((sum, c) => sum + size(c), 0) +
    size(book.chapters[index]) * Math.min(1, Math.max(0, position));
  return Math.min(100, Math.round((read / total) * 100));
}
