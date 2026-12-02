#!/bin/bash
# Starts the built AppImage on a GBA and a DS test cartridge with no screen and no sound. Each must still be running
# after 15 s (timeout's 124): a crash or a refused start fails the build, so no broken update reaches the Thor.
#   scripts/smoke_test.sh SOURCE_DIR APPIMAGE
set -uo pipefail
SRC="$(readlink -f "$1")"; IMG="$(readlink -f "$2")"
T="$(mktemp -d)"; cd "$T"
gen=$(find "$SRC" -path '*linux/make_diagnostic.py' | grep -v third_party | head -1)
dsgen=$(find "$SRC" -path '*linux/dsperate/make_diagnostic.py' | grep -v third_party | head -1)
python3 -I "$gen" >/dev/null && python3 -I "$dsgen" diag.nds >/dev/null
gba=$(ls "$T"/*.gba | head -1)
fail=0
for rom in "$gba" "$T/diag.nds"; do
  [ -f "$rom" ] || { echo "no test cartridge $rom"; fail=1; continue; }
  APPIMAGE_EXTRACT_AND_RUN=1 POKEDAISY_NO_UPDATE=1 POKEDAISY_MAX_CLOCKS=0 POKEDAISY_DATA="$T/data" \
    SDL_VIDEODRIVER=offscreen SDL_AUDIODRIVER=dummy timeout 15 "$IMG" "$rom" > "$T/run.log" 2>&1
  code=$?
  if [ $code -eq 124 ]; then echo "ok: $(basename "$rom")"; else echo "FAILED ($code): $(basename "$rom")"; tail -20 "$T/run.log"; fail=1; fi
done
exit $fail
