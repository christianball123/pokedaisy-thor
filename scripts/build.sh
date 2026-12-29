#!/bin/bash
# Builds the PokeDaisy Thor AppImage natively on Linux arm64 (GitHub's ubuntu-24.04-arm runner, or a Thor toolbox).
#   scripts/build.sh SOURCE_DIR VERSION OUT_DIR
# SOURCE_DIR: PokeDaisy's source (with submodules) with patches/thor.patch already applied.
set -euo pipefail
SRC="$(readlink -f "$1")"; VERSION="$2"; OUT="$(mkdir -p "$3" && readlink -f "$3")"
KIT="$(dirname "$(readlink -f "$0")")/.."
WORK="${WORK:-$PWD/work}"; mkdir -p "$WORK"
JOBS="$(nproc)"

# The CMake project that builds a target, wherever upstream keeps it.
project_of() { # target name
  local f
  # (a Linux one first: the DS core is also built for Windows elsewhere)
  f=$(grep -rlE "add_(library|executable)\(\s*$1\b" "$SRC" --include=CMakeLists.txt | grep -v third_party |
      awk '{ print (index($0, "/linux/") ? 0 : 1) "\t" $0 }' | sort | head -1 | cut -f2-)
  [ -n "$f" ] || { echo "can't find the project that builds $1" >&2; exit 1; }
  dirname "$f"
}

# --- SDL2: a fallback copy for systems without one, every backend loaded at run time ---------------
SDL_PREFIX="$WORK/sdl2"
if [ ! -f "$SDL_PREFIX/lib/libSDL2-2.0.so.0" ]; then
  [ -d "$WORK/SDL2" ] || git clone -q --depth 1 -b release-2.30.x https://github.com/libsdl-org/SDL "$WORK/SDL2"
  cmake -S "$WORK/SDL2" -B "$WORK/sdl-build" -DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_PREFIX="$SDL_PREFIX" \
    -DSDL_STATIC=OFF -DSDL_TEST=OFF -DSDL_X11_SHARED=ON -DSDL_WAYLAND_SHARED=ON -DSDL_PULSEAUDIO_SHARED=ON \
    -DSDL_PIPEWIRE_SHARED=ON -DSDL_ALSA_SHARED=ON -DSDL_KMSDRM_SHARED=ON -DSDL_JACK=OFF -DSDL_SNDIO=OFF \
    -DSDL_IBUS=OFF -DSDL_LIBSAMPLERATE=OFF >/dev/null
  cmake --build "$WORK/sdl-build" -j"$JOBS" >/dev/null
  cmake --install "$WORK/sdl-build" >/dev/null
fi

# --- the three cores and the frontend ------------------------------------------------------------
# Upstream builds with -Werror; what this compiler only guesses at (it depends on its version) doesn't stop a build.
GUESSES="-Wno-error=restrict -Wno-error=format-truncation -Wno-error=stringop-truncation -Wno-error=stringop-overflow -Wno-error=maybe-uninitialized -Wno-error=array-bounds"
build() { # target
  local dir; dir=$(project_of "$1")
  echo "== $1 (from ${dir#$SRC/})"
  cmake -S "$dir" -B "$WORK/$1" -DCMAKE_BUILD_TYPE=Release -DBUILD_TESTING=OFF -DCMAKE_PREFIX_PATH="$SDL_PREFIX" -DCMAKE_DISABLE_FIND_PACKAGE_ZLIB=TRUE \
    -DCMAKE_C_FLAGS="-DPD_THOR_BUILD=\\\"$VERSION\\\" $GUESSES" >/dev/null
  cmake --build "$WORK/$1" --target "$1" -j"$JOBS"
}
build pokedaisy_gbc_libretro
build pokedaisy_gba_libretro
build pokedaisy_ds_libretro
build pokedaisy-linux

# --- melonDS: the second DS core (the host's DS CORE row, MELONDS: the Thor's default), every DS feature -------------
# The aarch64 packages' own (scripts/ci/linux_aarch64.sh): linux/ds-core, named pokedaisy_ds_melonds_libretro.so.
echo "== pokedaisy_ds_melonds_libretro (melonDS)"
if cmake -S "$SRC/linux/ds-core" -B "$WORK/ds-melon" -DCMAKE_BUILD_TYPE=Release -DBUILD_TESTING=OFF \
     "-DCMAKE_MODULE_LINKER_FLAGS=-static-libstdc++ -static-libgcc" >/dev/null &&
   cmake --build "$WORK/ds-melon" --target pokedaisy_ds_libretro -j"$JOBS"; then
  MELON_SO="$WORK/ds-melon/pokedaisy_ds_libretro.so"
else
  echo "!! melonDS didn't build: DS games stay on DSperate" >&2
  MELON_SO=""
fi

# --- 3DS games: Azahar's libretro core, built from PokeDaisy's own Azahar (third_party/azahar + its patch) -----------
# Its console-key blob is forced off (PokeDaisy never ships keys): decrypted carts only. OpenGL, like the app's Dolphin.
AZ="$SRC/third_party/azahar"
if [ "${PD_NO_3DS:-0}" != 1 ] && [ -f "$AZ/src/citra_libretro/CMakeLists.txt" ]; then
  echo "== azahar_libretro (3DS)"
  if [ -f "$SRC/third_party/patches/azahar-pokedaisy.patch" ] &&
     ! git -C "$AZ" apply --reverse --check "$SRC/third_party/patches/azahar-pokedaisy.patch" 2>/dev/null; then
    git -C "$AZ" apply "$SRC/third_party/patches/azahar-pokedaisy.patch"
  fi
  # The Thor build's own: the game's memory for the host's 3DS companion and field camera (pd_n3ds_read & co).
  if ! git -C "$AZ" apply --reverse --check "$KIT/patches/azahar-thor.patch" 2>/dev/null; then
    git -C "$AZ" apply "$KIT/patches/azahar-thor.patch"
  fi
  # A 3DS core that won't build doesn't hold the rest back: the AppImage then ships without 3DS games.
  if cmake -S "$AZ" -B "$WORK/azahar" -G Ninja -DCMAKE_BUILD_TYPE=Release -DENABLE_LIBRETRO=ON \
       -DENABLE_BUILTIN_KEYBLOB=OFF -DENABLE_VULKAN=OFF -DENABLE_OPENGL=ON -DENABLE_TESTS=OFF \
       -DCITRA_WARNINGS_AS_ERRORS=OFF -DENABLE_LTO=OFF >"$WORK/azahar-config.log" 2>&1 &&
     grep -q '^ENABLE_BUILTIN_KEYBLOB:BOOL=OFF' "$WORK/azahar/CMakeCache.txt" &&
     ninja -C "$WORK/azahar" -j"$JOBS" citra_libretro; then
    echo "3DS core built"
  else
    tail -30 "$WORK/azahar-config.log" || true
    echo "::warning::The 3DS core didn't build: this AppImage has no 3DS games"
    rm -rf "$WORK/azahar"
  fi
fi

# --- the AppDir ----------------------------------------------------------------------------------
APP="$WORK/AppDir"; rm -rf "$APP"
mkdir -p "$APP/usr/lib/pokedaisy" "$APP/usr/lib/sdl-fallback" "$APP/usr/share/doc/pokedaisy"
find "$WORK/pokedaisy-linux" -maxdepth 2 -type f -name pokedaisy-linux -exec cp {} "$APP/usr/lib/pokedaisy/" \;
for c in gbc gba ds; do find "$WORK/pokedaisy_${c}_libretro" -maxdepth 2 -name "pokedaisy_${c}_libretro.so" -exec cp {} "$APP/usr/lib/pokedaisy/" \; ; done
[ -n "$MELON_SO" ] && [ -f "$MELON_SO" ] && cp "$MELON_SO" "$APP/usr/lib/pokedaisy/pokedaisy_ds_melonds_libretro.so"
az=$(find "$WORK/azahar" -name 'azahar_libretro.so' 2>/dev/null | head -1)
[ -n "$az" ] && cp "$az" "$APP/usr/lib/pokedaisy/azahar_libretro.so"
cp -L "$SDL_PREFIX/lib/libSDL2-2.0.so.0" "$APP/usr/lib/sdl-fallback/"
strip "$APP"/usr/lib/pokedaisy/*.so "$APP"/usr/lib/pokedaisy/pokedaisy-linux "$APP"/usr/lib/sdl-fallback/* 2>/dev/null || true
# The Android app's own 3DS companion (companion3ds/, a Java process), checked under a finger.
if [ -f "$APP/usr/lib/pokedaisy/azahar_libretro.so" ] && command -v jlink >/dev/null && [ "${PD_NO_COMPANION:-0}" != 1 ]; then
  echo "== 3DS companion"
  if bash "$KIT/scripts/build_companion.sh" "$SRC" "$WORK/companion3ds"; then
    cp -r "$WORK/companion3ds" "$APP/usr/lib/pokedaisy/companion3ds"
  else
    # Never shipped without it, or with one that fails: the Thor keeps its last good build (build.yml's issue says so).
    echo "::error::the 3DS companion didn't build or failed its check"
    exit 1
  fi
fi
ls "$APP/usr/lib/pokedaisy"

cp "$KIT/appimage/AppRun" "$APP/AppRun"; chmod 755 "$APP/AppRun"
sed -i "s|__BUILD_VERSION__|$VERSION|; s|__REPO__|${GITHUB_REPOSITORY:-christianball123/pokedaisy-thor}|" "$APP/AppRun"
cp "$KIT/appimage/pokedaisy.desktop" "$APP/"
icon=$(find "$SRC" -path '*/linux/icon.png' -o -path '*/linux/*/icon.png' | grep -v third_party | head -1)
cp "$icon" "$APP/pokedaisy.png"; ln -sf pokedaisy.png "$APP/.DirIcon"
for f in LICENSE NOTICE; do [ -f "$SRC/$f" ] && cp "$SRC/$f" "$APP/usr/share/doc/pokedaisy/"; done
[ -f "$AZ/license.txt" ] && cp "$AZ/license.txt" "$APP/usr/share/doc/pokedaisy/Azahar-GPL-2.0-or-later.txt"
cp "$WORK/SDL2/LICENSE.txt" "$APP/usr/share/doc/pokedaisy/SDL2-zlib.txt"

# --- the AppImage (static runtime: no libfuse2 needed on the Thor) -------------------------------
TOOL="$WORK/appimagetool"
[ -x "$TOOL" ] || { curl -fsSL -o "$TOOL" https://github.com/AppImage/appimagetool/releases/download/continuous/appimagetool-$(uname -m).AppImage && chmod +x "$TOOL"; }
ARCH=$(uname -m) APPIMAGE_EXTRACT_AND_RUN=1 "$TOOL" --comp zstd --no-appstream "$APP" "$OUT/PokeDaisy-aarch64.AppImage"
ls -la "$OUT/PokeDaisy-aarch64.AppImage"
