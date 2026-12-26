# Reading progress on a Kindle

`readingsync.koplugin` is a [KOReader](https://koreader.rocks) plugin that
shares the place in a book with the Reading app on a phone or tablet, through
the progress files the app already writes: `.reading/progress-<id>.json` in a
folder that Syncthing or another program syncs. No server, no account.

Copy `readingsync.koplugin` into KOReader's `plugins` folder and restart
KOReader. Its menu entry, 閱讀進度同步, is under the tools.

- **On opening** a book that was read later on another device, it turns to that
  place and shows a way back. A book that is already open is only offered the
  place. The files are looked at again for five minutes after opening or waking
  up, since the sync program may still be fetching them.
- **The latest reading wins**, not the furthest. Only turning a page counts as
  reading; opening a book, another font or taking over a place does not. A place
  taken over keeps the date it was read on.
- **Books are matched by the MD5** of the whole file, so every device needs the
  same file.
- **The place** is the chapter file in the EPUB and how far into it, which is
  about a page off between apps. Other formats go by the share of the book.
  PDFs are left alone.
- **The synced folder** is the nearest one above the book with a `.reading`
  folder, else the one with Syncthing's `.stfolder`, else KOReader's home folder.
- The plugin writes its own file only, and none of KOReader's.

In a progress file, `spine` counts every `itemref` in the OPF from 1. `href` is
the path in the zip, decoded; where the two differ, `href` counts. `fraction` is
the unrounded `percent`.

Tried with KOReader v2026.07.1 for Linux and made-up books, not in CI.
