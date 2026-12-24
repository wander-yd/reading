// Reads the data files KOReader writes: one "return { ... }" holding only tables, strings, numbers
// and booleans. The file is parsed, never run.

export type LuaTable = Map<string | number, unknown>;

const ESCAPES: Record<string, string> = { a: "\x07", b: "\b", f: "\f", n: "\n", r: "\r", t: "\t", v: "\v" };

export function parseLua(source: string): LuaTable {
  let i = 0;
  const fail = (): never => {
    throw new Error("看不懂的 KOReader 檔案格式");
  };
  const skip = () => {
    for (;;) {
      while (/\s/.test(source[i] ?? "")) i++;
      if (!source.startsWith("--", i)) return;
      const end = source.startsWith("--[[", i) ? source.indexOf("]]", i) + 2 : source.indexOf("\n", i) + 1;
      i = end > i ? end : source.length;
    }
  };
  const expect = (token: string) => {
    skip();
    if (!source.startsWith(token, i)) fail();
    i += token.length;
  };
  const string = (): string => {
    let out = "";
    for (i++; source[i] !== '"'; i++) {
      if (i >= source.length) fail();
      if (source[i] !== "\\") {
        out += source[i];
        continue;
      }
      i++;
      const digits = /^\d{1,3}/.exec(source.slice(i, i + 3))?.[0];
      if (digits) {
        out += String.fromCharCode(Number(digits));
        i += digits.length - 1;
      } else {
        out += ESCAPES[source[i]] ?? source[i] ?? "";
      }
    }
    i++;
    return out;
  };
  const value = (): unknown => {
    skip();
    if (source[i] === '"') return string();
    if (source[i] === "{") return table();
    const word = /^[^,}\]\s]+/.exec(source.slice(i, i + 64))?.[0] ?? fail();
    i += word.length;
    if (word === "true" || word === "false") return word === "true";
    const number = Number(word);
    return Number.isNaN(number) ? null : number; // nil, inf and nan
  };
  const table = (): LuaTable => {
    const out: LuaTable = new Map();
    expect("{");
    for (;;) {
      skip();
      if (source[i] === "}") {
        i++;
        return out;
      }
      expect("[");
      const key = value();
      expect("]");
      expect("=");
      const item = value();
      if (typeof key === "string" || typeof key === "number") out.set(key, item);
      skip();
      if (source[i] === ",") i++;
      else if (source[i] !== "}") fail();
    }
  };
  expect("return");
  return table();
}
