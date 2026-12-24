import { App, FileSystemAdapter, normalizePath, Notice, Plugin, PluginSettingTab, Setting, TFile } from "obsidian";
import { isAbsolute, join } from "node:path";
import { collect, HashCache } from "./collect";
import { mergeLog } from "./log";
import { ChangeDetector, folderSignature } from "./watch";

interface Settings {
  backupDir: string;
  epubDir: string;
  logPath: string;
  autoUpdate: boolean;
}

const DEFAULTS: Settings = { backupDir: "", epubDir: "", logPath: "閱讀紀錄.md", autoUpdate: true };
const POLL_SECONDS = 30;

export default class ReadingLogPlugin extends Plugin {
  settings: Settings = DEFAULTS;
  private cache: HashCache = {};
  private running = false;
  private changes = new ChangeDetector();

  async onload() {
    const saved = await this.loadData();
    this.settings = { ...DEFAULTS, ...saved?.settings };
    this.cache = saved?.cache ?? {};

    this.addSettingTab(new ReadingLogSettingTab(this.app, this));
    this.addCommand({ id: "update", name: "更新閱讀紀錄", callback: () => this.update(false) });
    this.addRibbonIcon("book-open-check", "更新閱讀紀錄", () => this.update(false));
    this.app.workspace.onLayoutReady(() => {
      if (this.shouldAutoUpdate()) this.update(true);
      this.registerInterval(window.setInterval(() => this.poll(), POLL_SECONDS * 1000));
    });
  }

  save() {
    return this.saveData({ settings: this.settings, cache: this.cache });
  }

  /** Accepts an absolute path or one inside the vault, with or without the quotes Windows adds. */
  private folder(value: string): string {
    const path = value.trim().replace(/^"(.*)"$/, "$1");
    const adapter = this.app.vault.adapter as FileSystemAdapter;
    return isAbsolute(path) ? path : join(adapter.getBasePath(), path);
  }

  private shouldAutoUpdate(): boolean {
    const { autoUpdate, backupDir, epubDir } = this.settings;
    return autoUpdate && backupDir.trim() !== "" && epubDir.trim() !== "";
  }

  private async poll() {
    if (this.running || !this.shouldAutoUpdate()) return;
    let signature: string;
    try {
      signature = await folderSignature(this.folder(this.settings.backupDir), this.folder(this.settings.epubDir));
    } catch {
      return; // A folder is missing for now, such as an unplugged drive.
    }
    if (this.changes.shouldUpdate(signature)) await this.update(true);
  }

  async update(quiet: boolean) {
    if (this.running) return;
    const { backupDir, epubDir } = this.settings;
    if (!backupDir.trim() || !epubDir.trim()) {
      new Notice("閱讀紀錄：請先在設定填入備份和 EPUB 資料夾。");
      return;
    }
    this.running = true;
    try {
      const backups = this.folder(backupDir);
      const books = this.folder(epubDir);
      // Taken before reading, so that a file arriving meanwhile triggers another update.
      // Marked even if the update then fails, so that one problem is reported once.
      this.changes.markHandled(await folderSignature(backups, books).catch(() => ""));
      const { entries, unmatched, warnings, cache } = await collect(backups, books, this.cache);
      await this.writeLog((content) => mergeLog(content, entries, unmatched));
      this.cache = cache;
      await this.save();
      if (warnings.length) console.warn("Reading Log", warnings);
      if (!quiet) {
        const problems = warnings.length ? `，${warnings.length} 個檔案讀不了` : "";
        new Notice(`閱讀紀錄已更新：${entries.length} 本，${unmatched} 本找不到 EPUB${problems}。`);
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
    const text = (name: string, desc: string, key: "backupDir" | "epubDir" | "logPath", placeholder: string) =>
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
    text("閱讀紀錄筆記", "寫在 vault 裡的哪一篇筆記。", "logPath", DEFAULTS.logPath);
    new Setting(this.containerEl)
      .setName("自動更新")
      .setDesc("開啟 Obsidian 時，以及資料夾出現新的備份或 EPUB 後約一分鐘。")
      .addToggle((toggle) =>
        toggle.setValue(this.plugin.settings.autoUpdate).onChange(async (value) => {
          this.plugin.settings.autoUpdate = value;
          await this.plugin.save();
        }),
      );
  }
}
