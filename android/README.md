# Android reader

[Liseur](https://github.com/chmouel/liseur) (MIT, see `LICENSE-liseur`) at the
commit in `UPSTREAM`, with our changes on top:

- `patches/`: code changes. The app installs as "Reading"
  (`com.chmouel.liseur.reading`), beside the official Liseur. Traditional
  Chinese is one of the app languages, and the reading defaults follow Lithium:
  pages slide in 200 ms, tapping the left 30% goes back and the right 30%
  forward, volume keys leave pages alone, text is about 100% with a 20 dp
  margin on every side, and lines are spaced at 1.5 until the reader picks a
  spacing. The "Aa" sheet switches between turning pages and scrolling.
- `overlay/`: files copied over the checkout: the Traditional Chinese strings,
  the code that sends reading progress to Nearo (`data/nearo/`), and the MOBI
  converter (`data/mobi/`). Regenerate the translated files except
  `nearo.xml`, `mobi.xml`, `lithium.xml` and `koreader.xml` with `tools/make_zh_hant.py` after
  moving `UPSTREAM`.

A MOBI or AZW3 file without DRM, added by hand, opened from another app or found
in a watched folder, is converted to an EPUB inside the app (`data/mobi/`, which
follows foliate-js, see `LICENSE-foliate-js`). The original is not changed or
kept. The EPUB carries the
MOBI's KOReader fingerprint, so a KOReader sync server sees the same book as a
Kindle that has the MOBI. Only the percentage is synced for these books and for EPUBs
without an exact place, such as those in watched folders. `progress` is empty
then: KOReader before #16611 (merged 2026-12-24, so v2026.07.2 too) goes to the
first page instead. The test books are made by `tools/make_mobi_fixtures.py`.

Nothing is written to a watched folder for a MOBI, and the app does not offer to
delete one. Syncthing's `.stversions` is skipped. When a file goes from the
folder, a book that was opened or marked leaves the shelf but keeps its reading
and notes, and is back when the file is, also elsewhere in the folder. It is
listed under hidden books until then. A new version of a MOBI at the same place
with the same title and author keeps the entry.

Nearo is off until a reading key is pasted in Settings. After that, leaving a
book sends `PUT {"books": [{id, title, author, percent, lastRead, finished}]}`
with the key as a bearer token, for reading done since the key was pasted. The
address is `NearoTarget.DEFAULT_URL`; pasting `<address> <key>` uses another
one, which must be https unless it is on the local network. The key is kept
encrypted on the phone and never belongs in this repository.

Settings > Library > Import progress from Lithium reads a `.libak` backup
(`data/library/LithiumBackup.kt`). A book is matched by the MD5 of its file and
goes to the chapter and place Lithium left it at, dated when Lithium last opened
it. Reading done later in this app is kept. Highlights and bookmarks are not
imported.

The app leaves its progress in every watched folder, as
`.reading/progress-<id>.json` (`data/library/ProgressFile.kt`), for the Reading
Log plugin on the computer the folder is synced with. It holds title, author,
MD5 of the file, percent, chapter file, date and whether the book is finished,
and is rewritten when a book is left or the app starts, if something changed.
"fraction" is the percent unrounded. "converted" is the place in a MOBI's
converted EPUB, which only this app can use.
Hidden books are not in it. A MOBI that is in no watched folder has no
MD5, because its original is not kept.

The other devices that share the folder leave files of their own there, and
`data/library/OtherDevices.kt` reads them. When a book is opened that was read
later on another device, it opens at that place, with the way back to this
device's own. The latest reading wins, not the furthest, and a place taken over
keeps the date it was read on. If the book is open here meanwhile, the place is
only offered when the app comes to the front. A book is matched by the MD5 of its
file. The place is the chapter file and the share of it, or else the share of the
whole book. A book opened for the first time has no place until a page is turned:
otherwise its start page would be the latest reading.

Highlights and notes go both ways between the app and KOReader through the
watched folders (`data/koreader/`). Beside `Book.mobi` KOReader keeps
`Book.sdr/metadata.mobi.lua`, which is read as data, never run and never
written. A mark there names a text node and an offset in it. `CreDom.kt` works
out those names the way KOReader's engine (crengine) does, from the MOBI or the
EPUB itself; `MarkPlacer.kt` finds the same words in the book as the app shows
it, and the other way round. A mark whose words are not at its place, and are
not in the book exactly once, is left out and listed in Settings > Library.

Marks made in the app go into `Book.sdr/Book.mobi.annotations.lua`, which
KOReader merges and deletes when it opens the book. The app writes it only where
KOReader has a metadata file, and not over an export of KOReader, which has the
same name ("Export annotations on book closing" should stay off). With several
phones or tablets, each waits until KOReader has taken in the file of the other.
A mark goes over once: deleted on one side it stays on the other. A changed note or colour
follows, unless both sides changed it.

The `.nodes` files in `src/test/resources/koreader/` are the output of crengine
`b32a88ff`, the one in KOReader v2026.07, for the random text beside them and for
`mobi6.mobi`. An engine that numbers nodes differently would make marks from it
go missing, so nothing is sent to a KOReader with another `cre_dom_version` than
the one `CreDom.kt` was compared with. Compare again before raising it.

The `Android reader` workflow builds the APK, runs Liseur's unit tests, and
opens a book on an emulator and sends its progress to a stand-in server. The APK
is signed with the key in the `ANDROID_KEYSTORE` and
`ANDROID_KEYSTORE_PASSWORD` secrets, so each version installs over the last one.

## Releases

A push to a `claude/` branch or the default branch that passes all three jobs is
published by `tools/publish.sh` as the pre-release `0.0.N`, with `N` = 1000 +
the workflow run number. The five newest are kept. A commit that does not
contain the last released one is not published, so merge that tag (with a merge
commit, not a squash) before building further work.

A push whose last commit message contains `[no release]` is built and tested but
not published.

On the phone, add `https://github.com/wander-yd/reading` to
[Obtainium](https://github.com/ImranR98/Obtainium) with "Include prereleases"
on. The plugin's releases have no APK, so Obtainium passes over them. BRAT
takes the highest version number, so it stays on the plugin while app versions
are `0.0.x`.

