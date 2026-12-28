# Diva Touch

Project DIVA on your phone. Plays Future Tone, Mega Mix+ and F charts, with 3D PVs for F songs.

Still early, so expect bugs. If something breaks, open an issue with your phone model and what you were doing.

## Building

You need JDK 17, Gradle 8.7, the Android SDK, Python 3 and NumPy.

    gradle assembleDebug

Game files aren't in this repo, so that won't work on a fresh clone. They go in `private/`, and if any are missing the build tells you which ones.

Just want to check that the code compiles?

    gradle assembleDebug -PnoAssets

The 3D engine is over here: [diva-touch-engine](https://github.com/Dhom7777777/diva-touch-engine)

## Credits

The 3D engine and some of the app code come from [projectdiva_clone](https://github.com/a11y-74/projectdiva_clone) by quwerix. That builds on [DivaGL](https://github.com/korenkonder/AFTMods) by korenkonder and [Comfy](https://github.com/samyuu/Comfy) by samyuu. Everyone else is in [CREDITS.md](CREDITS.md).

GPL-3.0. Fan project, not affiliated with SEGA or Crypton.
