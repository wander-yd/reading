# Reading Log

Obsidian 外掛（只支援桌面版）。它讀 [Lithium](https://play.google.com/store/apps/details?id=com.faultexception.reader)
的 `.libak` 備份和你的 EPUB 檔，把每本書的進度和最後閱讀日期寫成一篇筆記裡的表格。
外掛不連網，也不會改動備份和 EPUB。

## 安裝

用 [BRAT](https://github.com/TfTHacker/obsidian42-brat)：執行「BRAT: Add a beta plugin for testing」，輸入
`wander-yd/reading`，然後啟用 Reading Log。

手動安裝：從最新的 release 下載 `manifest.json` 和 `main.js`，放進 vault 的
`.obsidian/plugins/reading-log/`。

## 使用

1. 手機的 Lithium：Settings > Backups 做一份備份，複製到電腦的一個資料夾。
2. 把手機上的 EPUB 檔複製到另一個（或同一個）資料夾。
3. 在外掛設定填這兩個資料夾，然後執行「更新閱讀紀錄」。

之後會自動更新：開啟 Obsidian 時，以及資料夾出現新的備份或 EPUB 後約一分鐘。
想連複製都省掉，可以用 [Syncthing](https://syncthing.net/) 把手機的資料夾同步到電腦。備份仍要在 Lithium 裡手動做。

## 紀錄檔

| 欄位 | 內容 |
| --- | --- |
| 書名、作者 | 取自 EPUB |
| 進度 | 正文讀了多少。按字數計算，可能和 Lithium 顯示的略有出入 |
| 最後閱讀 | 電腦當地日期 |
| 讀完 | 你自己填，例如 `✓`。填了就顯示 100%，更新時會保留 |
| ID | EPUB 檔的 MD5，用來對上備份 |

表格在兩個 `reading-log` 標記之間。標記以外的文字不會被改。

## 限制

- 書要用同一個 EPUB 檔才對得上。重新下載、轉檔或改過資料的檔案會對不上。
- 書末的致謝、參考文獻、註釋等不算進進度，靠章節標題辨認。認不出來時，用「讀完」欄。
- 停在書末附錄（包括點註腳跳過去）時會顯示 100%。
- 備份沒有閱讀分鐘數，也沒有歷史紀錄。

## 開發

```
npm install
npm test
npm run build
```

發新版：改 `manifest.json` 的版本號，推上去後到 GitHub 的 Actions > Release 按「Run workflow」。
