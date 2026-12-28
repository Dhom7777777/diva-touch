# Diva Touch

Android rhythm game for Future Tone, Mega Mix+ and Project DIVA F charts.
Unofficial fan project, not affiliated with SEGA or Crypton Future Media.

**This repo has no game files, fonts or signing key.** You need to supply those yourself.

## Importing charts
Create one folder per song under:
`Android/data/com.portablediva.app/files/imported-charts/<song-folder>/`
(or `Android/media/com.portablediva.app/imported-charts/<song-folder>/`)

Required files inside each song folder:
- `song-name.txt` — song title on the first line
- `stars.txt` — difficulty stars (e.g. `easy=3.5`, `normal=5`, `hard=6.5`, `extreme=9`, `extra_extreme=9.5`)
- One or more FT/MegaMix+ `.dsc` charts named `pv_XXX_easy.dsc`, `pv_XXX_normal.dsc`, `pv_XXX_hard.dsc`, `pv_XXX_extreme.dsc`, or `pv_XXX_extreme_1.dsc`

Optional files: audio (`.mp3`/`.ogg`/`.wav`/`.m4a`/`.aac`/`.opus`), PV (`.mp4`), jacket (`.png`/`.jpg`/`.webp`).

## What is in this repo

| Folder | What it is |
|---|---|
| `app/` | The Android app (Kotlin) |
| `ui/` | Menus and song screen, packed into `core.pak` when you build |
| `tools/` | Scripts that split and build `core.pak` |

The 3D PV engine has its own repo: [diva-touch-engine](https://github.com/Dhom7777777/diva-touch-engine).

## Files you need to supply

Put these in a folder called `private/`. Git ignores it.

| Path | What goes there |
|---|---|
| `private/pak/` | Sounds, sprites, fonts and the built-in song. Names are in `ui/pak-index.json`. |
| `private/embedded/` | Images, sounds and animation data used inside the UI. Names are the `@@ASSET:name@@` marks in `ui/`. |
| `private/assets/fui/` | Project DIVA F menu sprites and font |
| `private/assets/pv3d/` | The built engine: `divapv.js`, `divapv.wasm`, `m2vdec.js`, `m2vdec.wasm` |
| `private/res/` | Optional. Your own launcher icon. |
| `private/signing.properties` | Optional. Your signing key: `storeFile`, `storePassword`, `keyAlias`, `keyPassword`. |

If you already have a `core.pak`, this fills the first two and `ui/` for you:

    python3 tools/assets.py split path/to/core.pak

## Building

Needs JDK 17, Gradle 8.7, the Android SDK, Python 3 and NumPy.

    gradle testDebugUnitTest assembleDebug

To only check that the code compiles, without any game files:

    gradle testDebugUnitTest assembleDebug -PnoAssets

That APK has no menus or sounds, so it is not playable.

## Credits and license

The 3D PV engine and parts of the app are based on
[projectdiva_clone](https://github.com/a11y-74/projectdiva_clone) by quwerix, with shaders based on
[DivaGL](https://github.com/korenkonder/AFTMods) by korenkonder and engine code from
[Comfy](https://github.com/samyuu/Comfy) by samyuu. See [CREDITS.md](CREDITS.md) for the full list.

GPL-3.0, see [LICENSE](LICENSE).
