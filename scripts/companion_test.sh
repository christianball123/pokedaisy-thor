#!/bin/bash
# The 3DS companion on the bottom screen, end to end: the AppImage plays a 3DS program of our own on one X display while a
# stand-in for ArmadaOS's armada-run-bottom puts the lower screen on another. Its COMPANION button has to be there, open
# the companion when tapped, and it has to survive what a day on the Thor brings: a lower screen that comes up after the
# game, sleep, and its own death.
#   scripts/companion_test.sh APPIMAGE [PICTURES_DIR]      (Xvfb, xwd, ImageMagick, xdotool, a software OpenGL)
set -uo pipefail
IMG="$(readlink -f "$1")"; OUT="${2:-}"; [ -n "$OUT" ] && mkdir -p "$OUT" && OUT="$(readlink -f "$OUT")"
T="$(mktemp -d)"; cd "$T"; fail=0
(cd "$T" && "$IMG" --appimage-extract >/dev/null 2>&1); APP="$T/squashfs-root"
python3 -I - "$T/game.cxi" <<'PY'
# A decrypted 3DS program whose code is one endless loop, under a title the companion knows (Pokemon X's id).
import struct, sys
MU = 0x200
code = struct.pack('<I', 0xEAFFFFFE).ljust(0x1000, b'\0') + b'\0' * 0x2000
exefs = (b'.code\0\0\0' + struct.pack('<II', 0, len(code))).ljust(0x200, b'\0') + code
tid = 0x0004000000055D00
ex = bytearray(0x800)
ex[0:4] = b'spin'
struct.pack_into('<III', ex, 0x10, 0x100000, 1, 0x1000); struct.pack_into('<I', ex, 0x1C, 0x4000)
struct.pack_into('<III', ex, 0x20, 0x101000, 1, 0x1000); struct.pack_into('<III', ex, 0x30, 0x102000, 1, 0x1000)
struct.pack_into('<Q', ex, 0x1C8, tid); struct.pack_into('<QI', ex, 0x200, tid, 2)
ex[0x20C:0x210] = bytes([0, 0, 0, 0x30])
for i in range(28): struct.pack_into('<I', ex, 0x370 + 4 * i, 0xFFFFFFFF)
exoff = (0x200 + len(ex)) // MU
h = bytearray(0x200); h[0x100:0x104] = b'NCCH'
size = exoff + len(exefs) // MU
struct.pack_into('<IQ', h, 0x104, size, tid); struct.pack_into('<HH', h, 0x110, 0x3030, 2)
struct.pack_into('<Q', h, 0x118, tid); h[0x150:0x15A] = b'CTR-P-TEST'
struct.pack_into('<I', h, 0x180, 0x400); h[0x188:0x190] = bytes([0, 0, 0, 0, 1, 3, 0, 4])
struct.pack_into('<III', h, 0x1A0, exoff, len(exefs) // MU, 1)
open(sys.argv[1], 'wb').write(bytes(h) + bytes(ex) + exefs)
PY
mkdir -p run && touch run/armada-bottom-env
printf '#!/bin/sh\nsleep ${BOTTOM_AFTER:-0}\nshift; shift; exec "$@"\n' > runner; chmod +x runner
Xvfb :97 -screen 0 1920x1080x24 >/dev/null 2>&1 & X1=$!
Xvfb :98 -screen 0 1240x1080x24 >/dev/null 2>&1 & X2=$!
sleep 2
env ARMADA_BOTTOM_GAMESCOPE_PID=1 DISPLAY=:98 sleep 3000 & S=$!
trap 'kill $X1 $X2 $S 2>/dev/null' EXIT
start() { # NAME: a fresh start
  name=$1; rm -rf data companion3ds   # (the companion keeps its choices beside the data)
  XDG_RUNTIME_DIR="$T/run" POCKET_RUN_BOTTOM="$T/runner" DISPLAY=:97 SDL_VIDEODRIVER=x11 SDL_AUDIODRIVER=dummy \
    LIBGL_ALWAYS_SOFTWARE=1 POKEDAISY_NO_UPDATE=1 POKEDAISY_MAX_CLOCKS=0 POKEDAISY_DATA="$T/data" \
    "$APP/AppRun" "$T/game.cxi" > "$name.log" 2>&1 & P=$!
}
stop() { pkill -x pokedaisy-linux; wait $P 2>/dev/null; sleep 2; }
light() { # X Y W H: how light that part of the lower screen is, 0-100
  DISPLAY=:98 xwd -root -silent 2>/dev/null | convert xwd:- "$T/now.png" 2>/dev/null
  convert "$T/now.png" -crop "$3x$4+$1+$2" +repage -colorspace Gray -format '%[fx:int(100*mean)]' info: 2>/dev/null || echo 0
}
wait_for() { # WHAT SECONDS MIN_TOP MAX_TOP: the switch button lit, and the page above it as light as said
  local l=0 t=0 good=0
  for ((i = 0; i < $2; i++)); do
    l=$(light 520 975 200 60); t=$(light 40 40 1160 700); m=$(light 0 1060 400 15)
    # (the strip beside the button is black with the companion's program, and with nothing else PokeDaisy shows there)
    [ "${l:-0}" -ge 60 ] && [ "${m:-9}" -le 2 ] && [ "${t:-0}" -ge "$3" ] && [ "${t:-0}" -le "$4" ] && { good=1; break; }
    sleep 1
  done
  [ -n "$OUT" ] && { cp now.png "$OUT/e2e-$name-${1// /-}.png"; DISPLAY=:97 xwd -root -silent | convert xwd:- "$OUT/e2e-$name-${1// /-}-top.png"; }
  if [ $good = 1 ]; then echo "ok: 3DS companion, $name: $1 (after $i s)"; else
    echo "FAILED: 3DS companion, $name: $1 (button $l, page $t, strip $m)"; fail=1; fi
}
button() { wait_for "$1" "$2" 0 5; }   # COMPANION, under the game's own touch screen
page() { wait_for "$1" "$2" 60 100; }  # the companion's page, GAME SCREEN under it
tap() { DISPLAY=:98 xdotool mousemove 620 1005 mousedown 1; sleep 0.2; DISPLAY=:98 xdotool mouseup 1; }

start plain; button "button there" 60; tap; page "opens at a tap" 30
J=$(pgrep -f thor.HostKt | head -1)
if [ -n "$J" ]; then
  kill -STOP $J; sleep 75; kill -CONT $J; sleep 3
  if [ "$(pgrep -f thor.HostKt | head -1)" = "$J" ]; then echo "ok: 3DS companion, plain: slept"; else echo "FAILED: 3DS companion, plain: sleep ended it"; fail=1; fi
  for k in 1 2 3 4 5 6 7; do pkill -9 -f thor.HostKt; sleep 7; done
  page "back after dying seven times" 75
fi
stop
export BOTTOM_AFTER=9; start late; button "lower screen came up after the game" 90; tap; page "opens at a tap" 30; stop
for f in plain late; do [ $fail = 0 ] || { echo "--- $f.log"; grep -v "^\s*$" $f.log | head -150; }; done
exit $fail
