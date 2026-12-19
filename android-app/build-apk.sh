#!/usr/bin/env bash
# Build the LocalHub APK without Gradle: aapt2 + javac + d8 + apksigner.
# The app has zero library dependencies (framework APIs only).
# Requires: JDK 17, Android SDK platform 34 + build-tools 34.
# Env: JAVA_HOME, ANDROID_HOME, KEYSTORE, KEYSTORE_PASS, OUT
set -euo pipefail
cd "$(dirname "$0")"
: "${JAVA_HOME:?set JAVA_HOME}" "${ANDROID_HOME:?set ANDROID_HOME}"
: "${KEYSTORE:?set KEYSTORE}" "${KEYSTORE_PASS:?set KEYSTORE_PASS}"
OUT="${OUT:-LocalHub.apk}"
export PATH="$JAVA_HOME/bin:$PATH"
BT="$ANDROID_HOME/build-tools/34.0.0"
JAR="$ANDROID_HOME/platforms/android-34/android.jar"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

if [ -n "${VERSION:-}" ]; then
  sed -i "s/android:versionName=\"[^\"]*\"/android:versionName=\"${VERSION#v}\"/" app/src/main/AndroidManifest.xml
fi
"$BT/aapt2" compile --dir app/src/main/res -o "$WORK/res.zip"
"$BT/aapt2" link -o "$WORK/base.apk" -I "$JAR" \
  --manifest app/src/main/AndroidManifest.xml \
  --java "$WORK/gen" "$WORK/res.zip"

mkdir -p "$WORK/classes"
find app/src/main/java "$WORK/gen" -name '*.java' > "$WORK/sources.txt"
"$JAVA_HOME/bin/javac" -encoding UTF-8 -source 17 -target 17 -cp "$JAR" -d "$WORK/classes" @"$WORK/sources.txt"

"$BT/d8" --lib "$JAR" --output "$WORK" $(find "$WORK/classes" -name '*.class')
cp "$WORK/base.apk" "$WORK/app.apk"
(cd "$WORK" && zip -q app.apk classes.dex)
"$BT/zipalign" -f 4 "$WORK/app.apk" "$WORK/aligned.apk"
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass "pass:$KEYSTORE_PASS" \
  --out "$OUT" "$WORK/aligned.apk"
"$BT/apksigner" verify "$OUT"
rm -f "$OUT.idsig"
echo "Built $OUT"
