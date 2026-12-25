// Reads just enough of an EPUB: title, author, and the size and heading of each chapter file.
import { unzipSync } from "fflate";
import { XMLParser } from "fast-xml-parser";

export interface Chapter {
  /** Path inside the EPUB. */
  path: string;
  chars: number;
  heading: string;
  /** false for files outside the reading order, such as pop-up footnotes. */
  linear: boolean;
  /** 1-based position in the spine. KOReader numbers chapters this way, missing files included. */
  fragment: number;
}

export interface Book {
  title: string;
  author: string;
  chapters: Chapter[];
}

const xml = new XMLParser({
  ignoreAttributes: false,
  attributeNamePrefix: "",
  removeNSPrefix: true,
  parseTagValue: false,
  htmlEntities: true,
  isArray: (name) => ["rootfile", "title", "creator", "item", "itemref", "navPoint"].includes(name),
});

const decoder = new TextDecoder();
const SKIPPED = /\.(jpe?g|png|gif|webp|svg|ttf|otf|woff2?|css|mp3|mp4)$/i;

export function resolvePath(base: string, href: string): string {
  let path = href.split("#")[0];
  try {
    path = decodeURIComponent(path);
  } catch {
    // A literal % in a file name: keep it as written.
  }
  const parts = base.split("/").slice(0, -1);
  for (const part of path.split("/")) {
    if (part === "..") parts.pop();
    else if (part !== "." && part !== "") parts.push(part);
  }
  return parts.join("/");
}

const textOf = (node: unknown): string =>
  typeof node === "object" && node !== null
    ? String((node as Record<string, unknown>)["#text"] ?? "")
    : String(node ?? "");

const ENTITIES: Record<string, string> = { amp: "&", lt: "<", gt: ">", quot: '"', apos: "'", nbsp: " " };

/** Visible text of an (X)HTML fragment. Regex based so that sloppy markup still counts. */
function visibleText(html: string): string {
  return html
    .replace(/<!--[\s\S]*?-->/g, "")
    .replace(/<(head|script|style)\b[\s\S]*?<\/\1>/gi, "")
    .replace(/<[^>]*>/g, "")
    .replace(/&(#x[0-9a-f]+|#\d+|\w+);/gi, (whole, name: string) => {
      if (name[0] !== "#") return ENTITIES[name.toLowerCase()] ?? "?";
      const code = name[1] === "x" || name[1] === "X" ? parseInt(name.slice(2), 16) : Number(name.slice(1));
      return code <= 0x10ffff ? String.fromCodePoint(code) : whole;
    })
    .replace(/\s+/g, " ")
    .trim();
}

/** First label the table of contents gives each file. */
function tocLabels(files: Record<string, Uint8Array>, paths: string[]): Map<string, string> {
  const labels = new Map<string, string>();
  const add = (path: string, label: string) => {
    if (label && !labels.has(path)) labels.set(path, label);
  };
  for (const tocPath of paths) {
    const bytes = files[tocPath];
    if (!bytes) continue;
    const source = decoder.decode(bytes);
    if (tocPath.toLowerCase().endsWith(".ncx")) {
      const walk = (points: any[] = []) => {
        for (const point of points) {
          if (point.content?.src) add(resolvePath(tocPath, point.content.src), textOf(point.navLabel?.text).trim());
          walk(point.navPoint);
        }
      };
      walk(xml.parse(source)?.ncx?.navMap?.navPoint);
    } else {
      for (const [, href, label] of source.matchAll(/<a\b[^>]*?href\s*=\s*["']([^"']+)["'][^>]*>([\s\S]*?)<\/a>/gi)) {
        add(resolvePath(tocPath, href), visibleText(label));
      }
    }
  }
  return labels;
}

export function parseEpub(file: Uint8Array): Book {
  const files = unzipSync(file, { filter: (f) => !SKIPPED.test(f.name) });
  const read = (path: string): string => {
    const bytes = files[path];
    if (!bytes) throw new Error(`EPUB 缺少檔案：${path}`);
    return decoder.decode(bytes);
  };

  const opfPath: string | undefined = xml.parse(read("META-INF/container.xml"))?.container?.rootfiles?.rootfile?.[0]?.[
    "full-path"
  ];
  if (!opfPath) throw new Error("EPUB 沒有 OPF");
  const pkg = xml.parse(read(opfPath))?.package;

  const manifest = new Map<string, { path: string; type: string; properties: string }>();
  for (const item of pkg?.manifest?.item ?? []) {
    manifest.set(item.id, {
      path: resolvePath(opfPath, item.href ?? ""),
      type: item["media-type"] ?? "",
      properties: item.properties ?? "",
    });
  }
  const tocPaths = [...manifest.values()]
    .filter((i) => i.type === "application/x-dtbncx+xml" || i.properties.split(" ").includes("nav"))
    .map((i) => i.path);
  const labels = tocLabels(files, tocPaths);

  const chapters: Chapter[] = [];
  let fragment = 0;
  for (const ref of pkg?.spine?.itemref ?? []) {
    const item = manifest.get(ref.idref);
    if (!item) continue;
    fragment++;
    if (!files[item.path]) continue;
    const html = decoder.decode(files[item.path]);
    // The file's own heading first: tables of contents often point at the wrong file.
    const heading = visibleText(/<h[1-3]\b[^>]*>([\s\S]*?)<\/h[1-3]>/i.exec(html)?.[1] ?? "");
    chapters.push({
      path: item.path,
      chars: visibleText(html).length,
      heading: heading || labels.get(item.path) || "",
      linear: ref.linear !== "no",
      fragment,
    });
  }

  return {
    title: textOf(pkg?.metadata?.title?.[0]).trim(),
    author: (pkg?.metadata?.creator ?? []).map((c: unknown) => textOf(c).trim()).filter(Boolean).join("、"),
    chapters,
  };
}
