import { App, FileSystemAdapter, FileView, normalizePath, Notice, Plugin, PluginSettingTab, Setting, TFile } from "obsidian";
import { createHash } from "node:crypto";
import { isAbsolute, join } from "node:path";
import { collectApp } from "./app";
import { collect, HashCache, latestEntries, TimedEntry } from "./collect";
import { collectKoreader, KoreaderCache } from "./koreader";
import { mergeLog } from "./log";
import { emptyPdfLog, formaReads, PdfLog, PdfLook, PdfSession, recordPdf } from "./pdf";
import { appSignature, ChangeDetector, folderSignature, koreaderSignature } from "./watch";

interface Settings {
  backupDir: string;
  epubDir: string;
  koreaderDir: string;
  appDir: string;
  logPath: string;
  autoUpdate: boolean;
  recordPdfs: boolean;
}

const DEFAULTS: Settings = {
  backupDir: "",
  epubDir: "",
  koreaderDir: "",
  appDir: "",
  logPath: "閱讀紀錄.md",
  autoUpdate: true,
  recordPdfs: true,
};
const POLL_SECONDS = 30;

export default class ReadingLogPlugin extends Plugin {
  settings: Settings = DEFAULTS;
  private cache: HashCache = {};
  private running = false;
  private koreaderCache: KoreaderCache = {};
  private appCache: HashCache = {};
  private appEntries: Record<string, TimedEntry> = {};
  private pdfs: PdfLog = emptyPdfLog();
  private pdfSession = new PdfSession();
  private unmatched = 0;
  // One for each source, so that a missing folder does not hold up the other sources.
  private lithiumChanges = new ChangeDetector();
  private koreaderChanges = new ChangeDetector();
  private appChanges = new ChangeDetector();

  async onload() {
    const saved = await this.loadData();
    this.settings = { ...DEFAULTS, ...saved?.settings };
    this.cache = saved?.cache ?? {};
    this.koreaderCache = saved?.koreaderCache ?? {};
    this.appCache = saved?.appCache ?? {};
    this.appEntries = saved?.appEntries ?? {};
    this.pdfs = { ...emptyPdfLog(), ...saved?.pdfs };
    this.unmatched = saved?.unmatched ?? 0;

    this.addSettingTab(new ReadingLogSettingTab(this.app, this));
    this.addCommand({ id: "update", name: "更新閱讀紀錄", callback: () => this.update(false) });
    this.addRibbonIcon("book-open-check", "更新閱讀紀錄", () => this.update(false));
    this.app.workspace.onLayoutReady(() => {
      if (this.shouldAutoUpdate()) this.update(true);
      this.takeFormaReads();
      this.registerInterval(
        window.setInterval(async () => {
          await this.lookAtPdf();
          await this.takeFormaReads();
          await this.poll();
        }, POLL_SECONDS * 1000),
      );
    });
  }

  save() {
    const { settings, cache, koreaderCache, appCache, appEntries, pdfs, unmatched } = this;
    return this.saveData({ settings, cache, koreaderCache, appCache, appEntries, pdfs, unmatched });
  }

  /** Accepts an absolute path or one inside the vault, with or without the quotes Windows adds. */
  private folder(value: string): string {
    const path = value.trim().replace(/^"(.*)"$/, "$1");
    const adapter = this.app.vault.adapter as FileSystemAdapter;
    return isAbsolute(path) ? path : join(adapter.getBasePath(), path);
  }

  private get usesLithium(): boolean {
    return this.settings.backupDir.trim() !== "" && this.settings.epubDir.trim() !== "";
  }

  private get usesKoreader(): boolean {
    return this.settings.koreaderDir.trim() !== "";
  }

  private get usesApp(): boolean {
    return this.settings.appDir.trim() !== "";
  }

  private shouldAutoUpdate(): boolean {
    return this.settings.autoUpdate && (this.usesLithium || this.usesKoreader || this.usesApp);
  }

  private lithiumSignature() {
    return folderSignature(this.folder(this.settings.backupDir), this.folder(this.settings.epubDir));
  }

  private async poll() {
    if (this.running || !this.shouldAutoUpdate()) return;
    // A folder can be missing for now, such as an unplugged drive or Kindle.
    const changed = async (signature: Promise<string>, changes: ChangeDetector) =>
      signature.then(
        (value) => changes.shouldUpdate(value),
        () => false,
      );
    const lithium = this.usesLithium && (await changed(this.lithiumSignature(), this.lithiumChanges));
    const koreader =
      this.usesKoreader &&
      (await changed(koreaderSignature(this.folder(this.settings.koreaderDir)), this.koreaderChanges));
    const app = this.usesApp && (await changed(appSignature(this.folder(this.settings.appDir)), this.appChanges));
    if (lithium || koreader || app) await this.update(true);
  }

  private pdfInFront(): { look: PdfLook; view: FileView } | null {
    const view = this.app.workspace.getActiveViewOfType(FileView);
    if (!view?.file || view.getViewType() !== "pdf" || !activeDocument.hasFocus()) return null;
    // Obsidian has no public way to ask for the page; this is its built-in PDF.js viewer.
    const pdf = (view as any).viewer?.child?.pdfViewer?.pdfViewer;
    const page = pdf?.currentPageNumber;
    const pages = pdf?.pagesCount;
    if (!(page >= 1) || !(pages >= 1)) return null;
    return { look: { path: view.file.path, page, pages }, view };
  }

  private async lookAtPdf() {
    // While an update is writing the log, wait for the next look.
    if (!this.settings.recordPdfs || this.running) return;
    const front = this.pdfInFront();
    if (!this.pdfSession.shouldRecord(front?.look ?? null) || !front) return;
    await this.writePdfs(async () => [await this.takePdf(front.look, front.view.file!, Date.now())]);
  }

  /** Forma shows PDFs in its own viewer, and says what was read through a read-only API. */
  private async takeFormaReads() {
    if (!this.settings.recordPdfs || this.running) return;
    const api = (this.app as any).plugins?.plugins?.["xmind-trial"]?.api;
    const fresh = formaReads(api).filter((read) => read.at > (this.pdfs.forma[read.path] ?? 0));
    if (!fresh.length) return;
    await this.writePdfs(async () => {
      const entries: TimedEntry[] = [];
      for (const read of fresh) {
        const file = this.app.vault.getAbstractFileByPath(read.path);
        if (file instanceof TFile) {
          try {
            entries.push(await this.takePdf(read, file, read.at));
          } catch (error) {
            console.warn("Reading Log", read.path, error);
            continue; // Not marked as taken, so it is tried again.
          }
        }
        this.pdfs.forma[read.path] = read.at;
      }
      return latestEntries(entries);
    });
  }

  private takePdf(look: PdfLook, file: TFile, at: number) {
    return recordPdf(this.pdfs, look, file.basename, at, async () =>
      createHash("md5")
        .update(Buffer.from(await this.app.vault.readBinary(file)))
        .digest("hex"),
    );
  }

  private async writePdfs(take: () => Promise<TimedEntry[]>) {
    this.running = true;
    try {
      const entries = await take();
      if (entries.length) await this.writeLog((content) => mergeLog(content, entries, this.unmatched));
      await this.save();
    } catch (error) {
      console.error("Reading Log", error);
      new Notice(`閱讀紀錄沒有更新：${(error as Error).message}`, 10000);
    } finally {
      this.running = false;
    }
  }

  async update(quiet: boolean) {
    if (this.running) return;
    const configured = this.usesLithium || this.usesKoreader || this.usesApp;
    if (!configured && !Object.keys(this.pdfs.books).length) {
      new Notice("閱讀紀錄：請先在設定填入 Reading App、Lithium 或 KOReader 的資料夾。");
      return;
    }
    this.running = true;
    try {
      const entries: TimedEntry[] = [];
      const warnings: string[] = [];
      let unmatched = 0;
      let succeeded = 0;
      let lithiumError = "";
      let koreaderError = "";
      let appError = "";
      const epubDir = this.settings.epubDir.trim() && this.folder(this.settings.epubDir);

      // Signatures are taken before reading, so that a file arriving meanwhile triggers another
      // update. Marked even if the update then fails, so that one problem is reported once.
      if (this.usesLithium) {
        this.lithiumChanges.markHandled(await this.lithiumSignature().catch(() => ""));
        try {
          const found = await collect(this.folder(this.settings.backupDir), epubDir, this.cache);
          entries.push(...found.entries);
          warnings.push(...found.warnings);
          unmatched += found.unmatched;
          this.cache = found.cache;
          succeeded++;
        } catch (error) {
          lithiumError = (error as Error).message;
        }
      }
      if (this.usesKoreader) {
        const dir = this.folder(this.settings.koreaderDir);
        this.koreaderChanges.markHandled(await koreaderSignature(dir).catch(() => ""));
        try {
          const found = await collectKoreader(dir, epubDir, this.koreaderCache);
          warnings.push(...found.warnings);
          unmatched += found.unmatched;
          this.koreaderCache = found.cache;
          succeeded++;
        } catch (error) {
          koreaderError = (error as Error).message;
        }
      }
      if (this.usesApp) {
        const dir = this.folder(this.settings.appDir);
        this.appChanges.markHandled(await appSignature(dir).catch(() => ""));
        try {
          const found = await collectApp(dir, epubDir, this.appCache);
          warnings.push(...found.warnings);
          for (const entry of latestEntries([...Object.values(this.appEntries), ...found.entries])) {
            this.appEntries[entry.id] = entry;
          }
          this.appCache = found.cache;
          succeeded++;
        } catch (error) {
          appError = (error as Error).message;
        }
      }
      // Remembered progress too: without it, unplugging the Kindle would bring back an older
      // position from another app.
      if (this.usesKoreader) entries.push(...Object.values(this.koreaderCache).map((c) => c.entry));
      if (this.usesApp) entries.push(...Object.values(this.appEntries));
      if (this.settings.recordPdfs) entries.push(...Object.values(this.pdfs.books).map((b) => b.entry));

      if (!succeeded && !entries.length) {
        // An unplugged Kindle is normal, so only say so when asked to update.
        if (quiet && !lithiumError) return;
        throw new Error([lithiumError, koreaderError, appError].filter(Boolean).join("\n"));
      }

      const latest = latestEntries(entries);
      this.unmatched = unmatched;
      await this.writeLog((content) => mergeLog(content, latest, unmatched));
      await this.save();
      if (warnings.length) console.warn("Reading Log", warnings);
      if (lithiumError) new Notice(`閱讀紀錄：Lithium 的部分沒有更新：${lithiumError}`, 10000);
      if (!quiet) {
        const problems = warnings.length ? `，${warnings.length} 個檔案有問題` : "";
        const unplugged = koreaderError ? "KOReader 資料夾沒接上或沒有進度檔，沿用上次的進度。" : "";
        const missing = appError ? "Reading App 的進度檔還沒出現。" : "";
        new Notice(`閱讀紀錄已更新：${latest.length} 本，${unmatched} 本找不到 EPUB${problems}。${unplugged}${missing}`);
      }
    } catch (error) {
      console.error("Reading Log", error);
      new Notice(`閱讀紀錄沒有更新：${(error as Error).message}`, 10000);
    } finally {
      this.running = false;
    }
  }

  private async writeLog(merge: (content: string | null) => string) {
    let path = normalizePath(this.settings.logPath.trim() || DEFAULTS.logPath);
    if (!path.toLowerCase().endsWith(".md")) path += ".md";
    const file = this.app.vault.getAbstractFileByPath(path);
    if (file instanceof TFile) {
      const before = await this.app.vault.read(file);
      if (merge(before) !== before) await this.app.vault.process(file, merge);
      return;
    }
    const parent = path.split("/").slice(0, -1).join("/");
    if (parent && !this.app.vault.getAbstractFileByPath(parent)) await this.app.vault.createFolder(parent);
    await this.app.vault.create(path, merge(null));
  }
}

class ReadingLogSettingTab extends PluginSettingTab {
  constructor(app: App, private plugin: ReadingLogPlugin) {
    super(app, plugin);
  }

  display() {
    this.containerEl.empty();
    const text = (name: string, desc: string, key: "backupDir" | "epubDir" | "koreaderDir" | "appDir" | "logPath", placeholder: string) =>
      new Setting(this.containerEl)
        .setName(name)
        .setDesc(desc)
        .addText((input) =>
          input
            .setPlaceholder(placeholder)
            .setValue(this.plugin.settings[key])
            .onChange(async (value) => {
              this.plugin.settings[key] = value;
              await this.plugin.save();
            }),
        );

    text(
      "Reading App 資料夾",
      "手機和電腦同步的書籍資料夾，例如 Literature。App 把進度寫在裡面的 .reading 資料夾。",
      "appDir",
      "C:\\Literature",
    );
    text("Lithium 備份資料夾", "放 .libak 檔的資料夾。", "backupDir", "C:\\Phone\\LithiumBackups");
    text("EPUB 資料夾", "要和手機上的是同一批檔案，子資料夾也會找。", "epubDir", "C:\\Phone\\Books");
    text(
      "KOReader 資料夾",
      "放書和 .sdr 資料夾的地方，例如接上電腦的 Kindle 的 documents。不用 KOReader 就留空；只用 KOReader，上面兩格可以留空。",
      "koreaderDir",
      "D:\\documents",
    );
    text("閱讀紀錄筆記", "寫在 vault 裡的哪一篇筆記。", "logPath", DEFAULTS.logPath);
    new Setting(this.containerEl)
      .setName("自動更新")
      .setDesc("開啟 Obsidian 時，以及資料夾出現新的進度、備份或 EPUB 後約一分鐘。")
      .addToggle((toggle) =>
        toggle.setValue(this.plugin.settings.autoUpdate).onChange(async (value) => {
          this.plugin.settings.autoUpdate = value;
          await this.plugin.save();
        }),
      );
 
    new Setting(this.containerEl)
      .setName("記錄 Obsidian 裡看的 PDF")
      .setDesc("內建檢視器開著超過一分鐘才記；Forma 裡翻過頁的都記。進度是看到最遠的那一頁。")
      .addToggle((toggle) =>
        toggle.setValue(this.plugin.settings.recordPdfs).onChange(async (value) => {
          this.plugin.settings.recordPdfs = value;
          await this.plugin.save();
        }),
      );
  }
}
