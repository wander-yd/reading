# Android reader

[Liseur](https://github.com/chmouel/liseur) (MIT, see `LICENSE-liseur`) at the
commit in `UPSTREAM`, with our changes on top:

- `patches/`: code changes. The app installs as "Reading"
  (`com.chmouel.liseur.reading`), beside the official Liseur. Pages slide by
  default, and Traditional Chinese is one of the app languages.
- `overlay/`: files copied over the checkout, the Traditional Chinese strings.
  Regenerate them with `tools/make_zh_hant.py` after moving `UPSTREAM`.

The `Android reader` workflow builds the APK, runs Liseur's unit tests, and
opens a book on an emulator. Its APK is signed with a throwaway key; re-sign it
with the project's own key before installing, or updates will not install over
each other.
