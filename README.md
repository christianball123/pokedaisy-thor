# PokeDaisy for the AYN Thor (ArmadaOS)

Automatic arm64 AppImage builds of [PokeDaisy](https://gitlab.com/pokedaisy/pokedaisy) for ArmadaOS on the AYN Thor.

## What's added

- **Both screens, in Game Mode too** (PokeDaisy's own two-screen support since 1.7.2-beta.2): GB / GBC / GBA with the
  companion live on the lower screen, DS with the touch screen there; in Game Mode through the panel ArmadaOS's
  gamescope lends. 3DS games use the same lower screen for the touch screen and the 3DS companion (this kit's).
  In Game Mode the lower screen is reached the way this kit always did, through ArmadaOS's `armada-run-bottom`
  (`linux/thor_panel.c`, behind PokeDaisy's own panel interface); PokeDaisy's own lease of the panel only where that
  isn't there. `POKEDAISY_PANEL=lease` or `=helper` picks one.
- **Max clocks** while a game runs (`./PokeDaisy-aarch64.AppImage --setup-clocks` once, to allow it without a password).
- **3DS games** (Pokémon X / Y, Omega Ruby / Alpha Sapphire, Sun / Moon, Ultra Sun / Ultra Moon): Azahar's libretro core,
  built from PokeDaisy's own Azahar with the console-key blob off, so only **decrypted** `.3ds` / `.cci` / `.cxi` play.
  Top screen on top, touch screen on the bottom display (Game Mode too). No companion for 3DS games: the app's
  3DS companion only exists in the Android app. `POKEDAISY_3DS_SCALE=1..4` sets the internal resolution (default 2).
- **3DS field camera** (X / Y, Omega Ruby / Alpha Sapphire, Sun / Moon, as in the Android app): REWIND's button
  (L2) is ZOOM (1x, 1.35x, 1.75x), the right stick turns and tilts the camera. Ultra Sun / Ultra Moon aren't mapped.
- **3DS companion** (X / Y, Omega Ruby / Alpha Sapphire, Sun / Moon): the Android app's own companion, from its own
  sources (`companion3ds/`, a Java process built with upstream's `ui-preview`), on the bottom screen with the app's
  COMPANION / GAME SCREEN switch. `POKEDAISY_NO_3DS_COMPANION=1` turns it off.
- **Android saves**: `Game.sav` copied from the Android app is picked up and renamed on its own.
- **Updates itself**: each start checks this repo's releases and installs a newer build in place
  (same file name, so Steam shortcuts keep working). `POKEDAISY_NO_UPDATE=1` skips the check.

## How the builds happen

`.github/workflows/build.yml` checks PokeDaisy every 6 hours. For a release this repo hasn't built yet (betas
included; set `CHANNEL: stable` for releases only), it:

1. gets that release's source from GitLab,
2. merges our changes in (`scripts/apply_patch.sh`: a three-way merge of `patches/thor.patch`, made against the
   version in `patches/BASE`, so it still fits when upstream changes the code around it),
3. builds everything natively on GitHub's arm64 runner (`scripts/build.sh`),
4. starts the AppImage on a GBA and a DS test cartridge (`scripts/smoke_test.sh`),
5. publishes it as a release here.

If the patch no longer fits a new PokeDaisy version, or the build or test fails, nothing is published and the Thor
keeps the last good build. A scheduled run doesn't fail for that: it opens a `thor-build` issue saying why (GitHub
emails it), stays green with a warning, and skips that version until the kit changes. The issue closes itself when a
build gets through.

Run it by hand: Actions → *Build PokeDaisy for the AYN Thor* → *Run workflow* (optionally with a tag).

## Files

- `~/PokeDaisy/roms`, `saves`, `states`, `launch.log` on the Thor.
- `launch.log` lines starting `[AppRun] update:` show what the updater did.
