// Notices new or changed backups, EPUBs and KOReader progress by comparing file lists. Polling, so that it works the
// same whether files arrive by hand, by Syncthing or from a cloud drive.
import { stat } from "node:fs/promises";
import { findAppFiles } from "./app";
import { findFiles } from "./collect";
import { findMetadata } from "./koreader";

export async function folderSignature(backupDir: string, epubDir: string): Promise<string> {
  return filesSignature([...(await findFiles(backupDir, ".libak")), ...(await findFiles(epubDir, ".epub"))]);
}

export async function appSignature(dir: string): Promise<string> {
  return filesSignature(await findAppFiles(dir));
}

export async function koreaderSignature(dir: string): Promise<string> {
  return filesSignature(await findMetadata(dir));
}

async function filesSignature(paths: string[]): Promise<string> {
  const lines = await Promise.all(
    paths.map(async (path) => {
      const info = await stat(path).catch(() => null);
      return info ? `${path}|${info.size}|${info.mtimeMs}` : path;
    }),
  );
  return lines.join("\n");
}

export class ChangeDetector {
  private seen: string | null = null;
  private handled: string | null = null;

  /** Records that the log was just built from these files. */
  markHandled(signature: string) {
    this.handled = signature;
  }

  /** True once the files differ from the last update and have stopped changing between two looks. */
  shouldUpdate(signature: string): boolean {
    const settled = signature === this.seen;
    this.seen = signature;
    return settled && signature !== this.handled;
  }
}
