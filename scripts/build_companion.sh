#!/bin/bash
# The 3DS companion host (companion3ds/): built with upstream's ui-preview, the Compose Desktop build of the Android app's
# own UI sources, so the bottom screen is the app's companion itself. Out: OUT/lib (the jars), OUT/jre (a trimmed Java),
# OUT/assets (the app's fonts), and with SHOTS=1 the CI check's pictures in OUT/shots.
#   scripts/build_companion.sh SOURCE_DIR OUT_DIR
set -euo pipefail
SRC="$(readlink -f "$1")"; OUT="$(readlink -m "$2")"
KIT="$(dirname "$(readlink -f "$0")")/.."
UP="$SRC/ui-preview"
[ -f "$UP/build.gradle.kts" ] || { echo "::warning::no ui-preview in this PokeDaisy: no 3DS companion"; exit 1; }

# Our host and the app's 3DS readers compiled into the preview's build (its shims stand in for Android).
if ! grep -q 'Thor build: the 3DS companion host' "$UP/build.gradle.kts"; then
  cat >> "$UP/build.gradle.kts" <<EOF

// ---- Thor build: the 3DS companion host (pokedaisy-thor/companion3ds) ----
val thorSrc = tasks.register<Sync>("thorSrc") {
    from(app) { include("n3ds/Gen6*.kt", "n3ds/N3dsLayout.kt", "n3ds/N3dsCompanionData.kt", "n3ds/*IconTable.kt", "n3ds/SmTownMap.kt", "n3ds/N3dsParty.kt", "n3ds/N3dsBag.kt", "n3ds/N3dsWild.kt", "n3ds/N3dsRepelRefill.kt", "n3ds/N3dsBattleTaps.kt", "n3ds/N3dsPartyOrder.kt")
        // (some of them are in the preview by itself since 1.7.3)
        exclude(appIncludes) }
    into(layout.buildDirectory.dir("thorsrc"))
}
sourceSets["main"].kotlin.srcDir("$KIT/companion3ds/src")
tasks.withType<KotlinCompile>().configureEach { source(files(layout.buildDirectory.dir("thorsrc")).builtBy(thorSrc)) }
tasks.register<Sync>("thorDist") {
    from(tasks.named("jar"))
    from(sourceSets["main"].runtimeClasspath.filter { it.isFile && it.name.endsWith(".jar") })
    into(layout.buildDirectory.dir("thor-dist"))
}
tasks.register<JavaExec>("thorShots") {
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("thor.HostKt")
    args = listOf("--shots", layout.buildDirectory.dir("thor-shots").get().asFile.absolutePath)
    workingDir = rootDir.resolve("../app/src/main/assets")
    systemProperty("java.awt.headless", "true")
    systemProperty("scratch", layout.buildDirectory.dir("scratch").get().asFile.absolutePath)
}
EOF
fi

cd "$UP"
GRADLE="${GRADLE:-gradle}"
"$GRADLE" --no-daemon -q thorDist
rm -rf "$OUT"; mkdir -p "$OUT/lib" "$OUT/assets"
cp "$UP"/build/thor-dist/*.jar "$OUT/lib/"
cp -r "$SRC/app/src/main/assets/fonts" "$OUT/assets/"
if [ "${SHOTS:-0}" = 1 ]; then
  "$GRADLE" --no-daemon -q thorShots && cp -r "$UP/build/thor-shots" "$OUT/shots" || echo "::warning::the companion's pictures failed"
fi

# A Java of its own, only the modules Compose Desktop needs.
jlink --add-modules java.base,java.desktop,java.logging,java.management,java.naming,java.net.http,java.prefs,java.sql,java.xml,jdk.unsupported,jdk.crypto.ec,jdk.zipfs \
  --strip-debug --no-man-pages --no-header-files --compress=2 --output "$OUT/jre"
du -sh "$OUT/lib" "$OUT/jre"

# The finger check, on this very Java with the flags it's started with (linux/n3ds_host.c): every tab and SETTINGS row.
# A companion that throws or stands still under it isn't shipped (exit 9: scripts/build.sh ends the build).
if [ "${TAPS:-1}" = 1 ]; then
  S="$(mktemp -d)"
  pictures=no; [ "${SHOTS:-0}" = 1 ] && pictures=yes
  if ! (cd "$OUT/assets" && timeout 1800 "$OUT/jre/bin/java" "-Dpictures=$pictures" -Xmx1536m -XX:+UseSerialGC -Djava.awt.headless=true "-Dscratch=$S" \
        -cp "$OUT/lib/*" thor.HostKt --taps "$S/shots"); then
    echo "::error::the 3DS companion failed under a finger"
    [ "${SHOTS:-0}" = 1 ] && cp "$S"/shots/*.png "$OUT/shots/"
    exit 9
  fi
  [ "${SHOTS:-0}" = 1 ] && cp "$S"/shots/*.png "$OUT/shots/"
  rm -rf "$S"
fi
