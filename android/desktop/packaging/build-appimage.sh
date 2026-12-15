#!/usr/bin/env bash
# Builds Tandem-x86_64.AppImage: Compose's release app image (bin/Tandem plus a jlinked Java 21 runtime), an AppRun
# that starts bin/Tandem, the desktop entry and the icon, packed by a pinned appimagetool.
#
#   android/desktop/packaging/build-appimage.sh [output]   (default: android/desktop/build/appimage/Tandem-x86_64.AppImage)
#
# TANDEM_VERSION_NAME (e.g. 1.2.3) is the version the app reports; unset, it is a dev build (0.1.0-dev), which
# never updates itself. JAVA_HOME (the JDK Gradle runs on, whose jpackage and jlink are used) must be a JDK 21:
# Temurin, as in CI. Arch's openjdk 21 builds a launcher that prints "pure virtual method called" as it exits.
# appimagetool and the AppImage
# runtime are downloaded once into ~/.cache/tandem-build (or $TANDEM_BUILD_CACHE) and checked against pinned hashes.
set -euo pipefail

die() { echo "build-appimage: $*" >&2; exit 1; }

here=$(cd "$(dirname "$0")" && pwd)
android=$(cd "$here/../.." && pwd)
work="$android/desktop/build/appimage"
out=$(realpath -m "${1:-$work/Tandem-x86_64.AppImage}")
cache="${TANDEM_BUILD_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/tandem-build}"

[ "$(uname -m)" = x86_64 ] || die "only x86_64 is built"

# Pinned tools: GitHub's published sha256 digests of these release assets.
APPIMAGETOOL_URL=https://github.com/AppImage/appimagetool/releases/download/1.9.1/appimagetool-x86_64.AppImage
APPIMAGETOOL_SHA256=ed4ce84f0d9caff66f50bcca6ff6f35aae54ce8135408b3fa33abfc3cb384eb0
# The static type2 runtime: it runs with FUSE 3 or 2 and needs no libfuse on the user's system.
RUNTIME_URL=https://github.com/AppImage/type2-runtime/releases/download/20251108/runtime-x86_64
RUNTIME_SHA256=2fca8b443c92510f1483a883f60061ad09b46b978b2631c807cd873a47ec260d

# fetch <url> <sha256> <file>: downloads once; a cached file that doesn't match is fetched again.
fetch() {
    local url=$1 sha=$2 file=$3
    if [ -f "$file" ] && echo "$sha  $file" | sha256sum -c --status; then return; fi
    mkdir -p "$(dirname "$file")"
    curl -fsSL --retry 3 -o "$file.part" "$url" || die "couldn't download $url"
    echo "$sha  $file.part" | sha256sum -c --status || { rm -f "$file.part"; die "$url doesn't match its pinned sha256"; }
    chmod 755 "$file.part"
    mv "$file.part" "$file"
}

tool="$cache/appimagetool-1.9.1-x86_64.AppImage"
runtime="$cache/type2-runtime-20251108-x86_64"
fetch "$APPIMAGETOOL_URL" "$APPIMAGETOOL_SHA256" "$tool"
fetch "$RUNTIME_URL" "$RUNTIME_SHA256" "$runtime"

# 1. The app image: bin/Tandem (jpackage's launcher), lib/app (jars, cfg, skiko), lib/runtime (jlinked JDK 21).
(cd "$android" && ./gradlew --quiet :desktop:createReleaseDistributable)
app="$android/desktop/build/compose/binaries/main-release/app/Tandem"
[ -x "$app/bin/Tandem" ] || die "no launcher at $app/bin/Tandem"

appdir="$work/Tandem.AppDir"
rm -rf "$appdir"
mkdir -p "$appdir"
cp -a "$app/." "$appdir/"

# 2. One classpath entry. jpackage's launcher crashes (SIGSEGV, no output) once its expanded classpath passes about
# 7 KB, which ~55 absolute jar paths under a longish mount or extract path (TMPDIR) do. So the launcher gets one
# manifest-only jar whose Class-Path lists the others, relative to it and in the cfg's order (the classpath order).
cfg="$appdir/lib/app/Tandem.cfg"
[ -f "$cfg" ] || die "no launcher config at $cfg"
jars=()
while IFS= read -r line; do
    case "$line" in
        'app.classpath=$APPDIR/'*) jars+=("${line#'app.classpath=$APPDIR/'}") ;;
    esac
done < "$cfg"
[ "${#jars[@]}" -gt 0 ] || die "the launcher config lists no jars"
for j in "${jars[@]}"; do
    [ -f "$appdir/lib/app/$j" ] || die "classpath entry $j is missing"
    case "$j" in *[[:space:]]*|*%*) die "jar name '$j' can't go in a Class-Path" ;; esac
done
for f in "$appdir"/lib/app/*.jar; do
    printf '%s\n' "${jars[@]}" | grep -qxF "$(basename "$f")" || die "$(basename "$f") isn't on the classpath"
done
cpjar=tandem-classpath.jar
manifest="$work/classpath.mf"
# Manifest lines are at most 72 bytes; longer values continue on lines that start with a space.
{
    echo "Manifest-Version: 1.0"
    printf 'Class-Path: %s' "${jars[*]}" | fold -b -w 70 | sed '1!s/^/ /'
    echo
} > "$manifest"
jartool="${JAVA_HOME:+$JAVA_HOME/bin/}jar"
"$jartool" --create --file "$appdir/lib/app/$cpjar" --manifest "$manifest"
awk -v cp="app.classpath=\$APPDIR/$cpjar" '
    /^app\.classpath=/ { if (!done) { print cp; done = 1 } next }
    { print }' "$cfg" > "$cfg.new"
mv "$cfg.new" "$cfg"

# 3. AppRun starts the launcher, so the service's argv0 is …/bin/Tandem (the no-systemd restart matches on that name).
cat > "$appdir/AppRun" <<'EOF'
#!/bin/sh
HERE="$(dirname "$(readlink -f "$0")")"
exec "$HERE/bin/Tandem" "$@"
EOF
chmod 755 "$appdir/AppRun"
cp "$here/tandem.desktop" "$appdir/tandem.desktop"
cp "$here/dev.tandem.Tandem.png" "$appdir/dev.tandem.Tandem.png"
ln -s dev.tandem.Tandem.png "$appdir/.DirIcon"

# 4. Pack. appimagetool is itself an AppImage: extract-and-run needs no FUSE (CI runners have none).
rm -f "$out" "$out.part"
mkdir -p "$(dirname "$out")"
ARCH=x86_64 APPIMAGE_EXTRACT_AND_RUN=1 "$tool" --no-appstream --runtime-file "$runtime" "$appdir" "$out.part" >&2
chmod 755 "$out.part"
mv "$out.part" "$out"

# 5. It must start and report the version it was built as.
got=$(APPIMAGE_EXTRACT_AND_RUN=1 "$out" --version) || die "the AppImage doesn't start"
want="${TANDEM_VERSION_NAME:-0.1.0-dev}"
[ "$got" = "$want" ] || die "the AppImage says it is '$got', not '$want'"
echo "$out ($got, $(du -h "$out" | cut -f1))"
