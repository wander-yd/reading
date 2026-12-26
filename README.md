# Reading Log

Obsidian 外掛（只支援桌面版）。它讀 [Lithium](https://play.google.com/store/apps/details?id=com.faultexception.reader)
的 `.libak` 備份、[KOReader](https://koreader.rocks/) 的進度檔、Reading App（本 repo 的 `android/`）的進度檔和你的 EPUB 檔，
也記下你在 Obsidian 裡看的 PDF，把每本書的進度和最後閱讀日期寫成一篇筆記裡的表格。
來源可以只用一個，也可以一起用。外掛不連網，也不會改動備份、進度檔和書。

## 安裝

用 [BRAT](https://github.com/TfTHacker/obsidian42-brat)：執行「BRAT: Add a beta plugin for testing」，輸入
`wander-yd/reading`，然後啟用 Reading Log。

手動安裝：從最新的 release 下載 `manifest.json` 和 `main.js`，放進 vault 的
`.obsidian/plugins/reading-log/`。

## 使用 Reading App

1. 用 Syncthing 把手機上放書的資料夾和電腦同步，兩邊都要能傳送和接收。
2. 在外掛設定的「Reading App 資料夾」填電腦上的那個資料夾。

App 把進度寫在 `.reading/progress-*.json`。需要支援這個功能的 App 版本。

## 看 PDF

在 Obsidian 打開 PDF，停留超過一分鐘就會記下。進度是看到最遠的那一頁。不想記可以在設定關掉。

用 Forma 看的 PDF 也會記（需要 Forma 0.5.77 以上，且只限這台電腦上看的）。在 Forma 裡翻過頁就記，沒有一分鐘的門檻；打開後沒翻頁的不記。
同一個檔案在兩個檢視器看過，只佔一行。

## 使用 Lithium

1. 手機的 Lithium：Settings > Backups 做一份備份，複製到電腦的一個資料夾。
2. 把手機上的 EPUB 檔複製到另一個（或同一個）資料夾。
3. 在外掛設定填這兩個資料夾，然後執行「更新閱讀紀錄」。

之後會自動更新：開啟 Obsidian 時，以及資料夾出現新的備份或 EPUB 後約一分鐘。
想連複製都省掉，可以用 [Syncthing](https://syncthing.net/) 把手機的資料夾同步到電腦。備份仍要在 Lithium 裡手動做。

## 使用 KOReader

KOReader 把每本書的進度放在書旁邊的 `.sdr` 資料夾。在外掛設定的「KOReader 資料夾」填放書的地方：

- Kindle：用 USB 接上電腦，填它的 `documents`，例如 `D:\documents`。接上後約一分鐘會自動更新；拔掉後紀錄會保留。
- 手機或平板：把放書的資料夾（連同 `.sdr`）同步到電腦，填電腦上的那個資料夾。

PDF 等其他格式也會記錄。

## 紀錄檔

同一個檔案在幾個地方都讀過時，用最後讀的那一邊。

| 欄位 | 內容 |
| --- | --- |
| 書名、作者 | 取自 EPUB；其他格式取自 KOReader |
| 進度 | 正文讀了多少。按字數計算，可能和 app 顯示的略有出入。KOReader 標為讀完的書是 100% |
| 最後閱讀 | 電腦當地日期。KOReader 的書取進度檔的修改時間 |
| 讀完 | 你自己填，例如 `✓`。填了就顯示 100%，更新時會保留 |
| ID | 書檔的 MD5，用來對上備份 |

表格在兩個 `reading-log` 標記之間。標記以外的文字不會被改。

## 限制

- 書要用同一個 EPUB 檔才對得上。重新下載、轉檔或改過資料的檔案會對不上。
- 書末的致謝、參考文獻、註釋等不算進進度，靠章節標題辨認。認不出來時，用「讀完」欄。
- 停在書末附錄（包括點註腳跳過去）時會顯示 100%。
- KOReader 的進度按頁數換算，圖多的書會差一些。EPUB 以外的格式直接用 KOReader 的百分比。
- KOReader 的進度檔（.sdr）預設和書放在一起，請保留這個設定。改放別處時，只有 EPUB 資料夾裡的書對得上。
- 直接讀接上的 Kindle 時，會修正它的檔案時間（Kindle 用 UTC 記錄）。先手動把檔案複製到電腦再讀，「最後閱讀」可能差一天。
- 備份沒有閱讀分鐘數，也沒有歷史紀錄。

## 開發

```
npm install
npm test
npm run build
```

發新版：改 `manifest.json` 的版本號並推到預設分支，GitHub Actions 測試通過後就會自動公開發版。
