import { App, FileSystemAdapter, normalizePath, Notice, Plugin, PluginSettingTab, Setting, TFile } from "obsidian";
import { isAbsolute, join } from "node:path";
import { collect, HashCache, latestEntries, TimedEntry } from "./collect";
import { collectKoreader, KoreaderCache } from "./koreader";
import { mergeLog } from "./log";
import { ChangeDetector, folderSignature, koreaderSignature } from "./watch";

interface Settings {
  backupDir: string;
  epubDir: string;
  koreaderDir: string;
  logPath: string;
  autoUpdate: boolean;
}

const DEFAULTS: Settings = {
  backupDir: "",
  epubDir: "",
  koreaderDir: "",
  logPath: "閱讀紀錄.md",
  autoUpdate: true,
};
const POLL_SECONDS = 30;

export default class ReadingLogPlugin extends Plugin {
  settings: Settings = DEFAULTS;
  private cache: HashCache = {};
  private running = false;
  private koreaderCache: KoreaderCache = {};
  // One for each source, so that a missing folder does not hold up the other source.
  private lithiumChanges = new ChangeDetector();
  private koreaderChanges = new ChangeDetector();

  async onload() {
    const saved = await this.loadData();
    this.settings = { ...DEFAULTS, ...saved?.settings };
    this.cache = saved?.cache ?? {};
    this.koreaderCache = saved?.koreaderCache ?? {};

    this.addSettingTab(new ReadingLogSettingTab(this.app, this));
    this.addCommand({ id: "update", name: "更新閱讀紀錄", callback: () => this.update(false) });
    this.addRibbonIcon("book-open-check", "更新閱讀紀錄", () => this.update(false));
    this.app.workspace.onLayoutReady(() => {
      if (this.shouldAutoUpdate()) this.update(true);
      this.registerInterval(window.setInterval(() => this.poll(), POLL_SECONDS * 1000));
    });
  }

  save() {
    return this.saveData({ settings: this.settings, cache: this.cache, koreaderCache: this.koreaderCache });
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

  private shouldAutoUpdate(): boolean {
    return this.settings.autoUpdate && (this.usesLithium || this.usesKoreader);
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
    if (lithium || koreader) await this.update(true);
  }

  async update(quiet: boolean) {
    if (this.running) return;
    if (!this.usesLithium && !this.usesKoreader) {
      new Notice("閱讀紀錄：請先在設定填入備份和 EPUB 資料夾，或 KOReader 資料夾。");
      return;
    }
    this.running = true;
    try {
      const entries: TimedEntry[] = [];
      const warnings: string[] = [];
      let unmatched = 0;
      let lithiumError = "";
      let koreaderError = "";

      // Signatures are taken before reading, so that a file arriving meanwhile triggers another
      // update. Marked even if the update then fails, so that one problem is reported once.
      if (this.usesLithium) {
        this.lithiumChanges.markHandled(await this.lithiumSignature().catch(() => ""));
        try {
          const { backupDir, epubDir } = this.settings;
          const found = await collect(this.folder(backupDir), this.folder(epubDir), this.cache);
          entries.push(...found.entries);
          warnings.push(...found.warnings);
          unmatched += found.unmatched;
          this.cache = found.cache;
        } catch (error) {
          lithiumError = (error as Error).message;
        }
      }
      if (this.usesKoreader) {
        const dir = this.folder(this.settings.koreaderDir);
        this.koreaderChanges.markHandled(await koreaderSignature(dir).catch(() => ""));
        try {
          const epubDir = this.settings.epubDir.trim() && this.folder(this.settings.epubDir);
          const found = await collectKoreader(dir, epubDir, this.koreaderCache);
          warnings.push(...found.warnings);
          unmatched += found.unmatched;
          this.koreaderCache = found.cache;
        } catch (error) {
          koreaderError = (error as Error).message;
        }
        // Remembered progress too: without it, unplugging the Kindle would bring back an older
        // position from Lithium.
        entries.push(...Object.values(this.koreaderCache).map((c) => c.entry));
      }

      if ((!this.usesLithium || lithiumError) && (!this.usesKoreader || koreaderError)) {
        // An unplugged Kindle is normal, so only say so when asked to update.
        if (quiet && !lithiumError) return;
        throw new Error([lithiumError, koreaderError].filter(Boolean).join("\n"));
      }

      const latest = latestEntries(entries);
      await this.writeLog((content) => mergeLog(content, latest, unmatched));
      await this.save();
      if (warnings.length) console.warn("Reading Log", warnings);
      if (lithiumError) new Notice(`閱讀紀錄：Lithium 的部分沒有更新：${lithiumError}`, 10000);
      if (!quiet) {
        const problems = warnings.length ? `，${warnings.length} 個檔案有問題` : "";
        const unplugged = koreaderError ? "KOReader 資料夾沒接上或沒有進度檔，沿用上次的進度。" : "";
        new Notice(`閱讀紀錄已更新：${latest.length} 本，${unmatched} 本找不到 EPUB${problems}。${unplugged}`);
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
    const text = (name: string, desc: string, key: "backupDir" | "epubDir" | "koreaderDir" | "logPath", placeholder: string) =>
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
      .setDesc("開啟 Obsidian 時，以及資料夾出現新的備份、EPUB 或 KOReader 進度後約一分鐘。")
      .addToggle((toggle) =>
        toggle.setValue(this.plugin.settings.autoUpdate).onChange(async (value) => {
          this.plugin.settings.autoUpdate = value;
          await this.plugin.save();
        }),
      );
  }
}
