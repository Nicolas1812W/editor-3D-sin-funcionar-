#!/bin/bash
# Builds a static browser demo of the app's 3D viewer (assets/viewer/*.js, unchanged) showing the
# scene that the real scan pipeline produced in ViewerFixtureTest. Output: app/build/viewer-demo/
#
#   ./gradlew testDebugUnitTest --tests com.example.ViewerFixtureTest
#   tools/viewer-demo/build-demo.sh
#   (serve app/build/viewer-demo with any static web server and open index.html)
set -e
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
FIX="$ROOT/app/build/viewer-fixture"
OUT="$ROOT/app/build/viewer-demo"
if [ ! -f "$FIX/payload.json" ] || [ ! -f "$FIX/photos.json" ]; then
  echo "Run first: ./gradlew testDebugUnitTest --tests com.example.ViewerFixtureTest" >&2
  exit 1
fi
rm -rf "$OUT"
mkdir -p "$OUT"
cp "$ROOT"/app/src/main/assets/viewer/*.js "$OUT/"
cp "$ROOT/tools/viewer-demo/index.html" "$OUT/"
cp -r "$FIX/files/projects" "$OUT/files-projects-tmp"
mkdir -p "$OUT/files" && mv "$OUT/files-projects-tmp" "$OUT/files/projects"
cp -r "$FIX/inputs" "$OUT/inputs"
cp "$FIX/photos.json" "$OUT/photos.json"
# Textures are served from the app's virtual host on the device; here they sit next to the page
# (org.json writes slashes as \/, so both spellings are rewritten)
sed -e 's#https://appassets\.androidplatform\.net/files/#files/#g' \
    -e 's#https:\\/\\/appassets\.androidplatform\.net\\/files\\/#files\\/#g' \
    "$FIX/payload.json" > "$OUT/scene.json"
if grep -q "appassets.androidplatform" "$OUT/scene.json"; then
  echo "scene.json still points to the app's virtual host" >&2
  exit 1
fi
echo "Demo written to $OUT ($(find "$OUT" -type f | wc -l) files)"
