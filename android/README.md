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
- `overlay/`: files copied over the checkout, the Traditional Chinese strings.
  Regenerate them with `tools/make_zh_hant.py` after moving `UPSTREAM`.

The `Android reader` workflow builds the APK, runs Liseur's unit tests, and
opens a book on an emulator. The APK is signed with the key in the
`ANDROID_KEYSTORE` and `ANDROID_KEYSTORE_PASSWORD` secrets, so each version
installs over the last one.
