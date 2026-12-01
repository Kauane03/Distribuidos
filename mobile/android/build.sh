#!/usr/bin/env bash
# Gera o APK do Localizador Pet sem Gradle, dentro de um container com o Android SDK.
#   ./build.sh                                  -> usa o SERVER_URL de Config.java
#   SERVER_URL=http://1.2.3.4:8080 ./build.sh   -> fixa outro servidor no APK
# Saída: dist/LocalizadorPet.apk
set -euo pipefail
cd "$(dirname "$0")"

IMAGE=pet-tracker-android-build
VERSION_CODE=${VERSION_CODE:-3}
VERSION_NAME=${VERSION_NAME:-2.1}

if [ "${INSIDE_BUILD_CONTAINER:-}" != "1" ]; then
  docker image inspect "$IMAGE" >/dev/null 2>&1 || docker build -t "$IMAGE" .
  exec docker run --rm -u "$(id -u):$(id -g)" -e HOME=/tmp -e INSIDE_BUILD_CONTAINER=1 \
    -e SERVER_URL="${SERVER_URL:-}" -e VERSION_CODE="$VERSION_CODE" -e VERSION_NAME="$VERSION_NAME" \
    -e KEYSTORE_PASS="${KEYSTORE_PASS:-}" -v "$PWD":/app -w /app "$IMAGE" ./build.sh
fi

ANDROID_JAR="$ANDROID_HOME/platforms/android-34/android.jar"
BUILD=build
rm -rf "$BUILD" && mkdir -p "$BUILD"/{gen,classes,dex,assets,src} dist keystore

echo "==> Montando assets (Leaflet embutido no mapa da casa)"
awk -v css=vendor/leaflet/leaflet.css -v js=vendor/leaflet/leaflet.js '
  index($0, "/*LEAFLET_CSS*/") { print "<style>"; while ((getline l < css) > 0) print l; print "</style>"; next }
  index($0, "/*LEAFLET_JS*/")  { print "<script>"; while ((getline l < js) > 0) print l; print "</script>"; next }
  { print }' web/home_map.html > "$BUILD/assets/home_map.html"

echo "==> Copiando código-fonte"
cp -r src/. "$BUILD/src/"
if [ -n "${SERVER_URL:-}" ]; then
  URL="${SERVER_URL%/}"
  sed -i "s#static final String SERVER_URL = \".*\";#static final String SERVER_URL = \"$URL\";#" \
    "$BUILD/src/br/faculdade/dogtracker/Config.java"
fi
grep -o 'SERVER_URL = "[^"]*"' "$BUILD/src/br/faculdade/dogtracker/Config.java"

echo "==> Compilando recursos (aapt2)"
aapt2 compile --dir res -o "$BUILD/res.zip"
aapt2 link -o "$BUILD/unsigned.apk" -I "$ANDROID_JAR" \
  --manifest AndroidManifest.xml -A "$BUILD/assets" "$BUILD/res.zip" \
  --java "$BUILD/gen" --min-sdk-version 23 --target-sdk-version 34 \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME"

echo "==> Compilando Java (javac)"
find "$BUILD/src" "$BUILD/gen" -name '*.java' > "$BUILD/sources.txt"
javac -nowarn -Xlint:-options -encoding UTF-8 -source 8 -target 8 \
  -bootclasspath "$ANDROID_JAR" -d "$BUILD/classes" @"$BUILD/sources.txt"

echo "==> Gerando DEX (d8)"
d8 --release --min-api 23 --lib "$ANDROID_JAR" --output "$BUILD/dex" $(find "$BUILD/classes" -name '*.class')
(cd "$BUILD/dex" && zip -q -u ../unsigned.apk classes.dex)

echo "==> Alinhando e assinando"
zipalign -f -p 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"
KS=keystore/localizadorpet.jks
PASS="${KEYSTORE_PASS:-localizadorpet}"
if [ ! -f "$KS" ]; then
  echo "    (criando keystore em $KS - guarde este arquivo para poder atualizar o app)"
  keytool -genkeypair -keystore "$KS" -alias pet -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$PASS" -keypass "$PASS" -dname "CN=Localizador Pet, OU=Sistemas Distribuidos, O=UFMA, C=BR" >/dev/null
fi
apksigner sign --ks "$KS" --ks-key-alias pet --ks-pass pass:"$PASS" --key-pass pass:"$PASS" \
  --out dist/LocalizadorPet.apk "$BUILD/aligned.apk"
apksigner verify dist/LocalizadorPet.apk
rm -f dist/LocalizadorPet.apk.idsig

echo "==> Pronto: mobile/android/dist/LocalizadorPet.apk ($(du -h dist/LocalizadorPet.apk | cut -f1))"
