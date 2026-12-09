#!/usr/bin/env bash
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/../.." && pwd)
OUT=${IME_OUT:-$REPO/build/host-ime}
SDK=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/opt/android-sdk}}
TOOLS=${ANDROID_BUILD_TOOLS:-$SDK/build-tools/36.0.0}
ANDROID_JAR=${ANDROID_JAR:-$SDK/platforms/android-36/android.jar}
AAPT2=${AAPT2:-$TOOLS/aapt2}
ZIPALIGN=${ZIPALIGN:-$TOOLS/zipalign}
SIGNER=${APKSIGNER_JAR:-$TOOLS/lib/apksigner.jar}
D8_JAR=${D8_JAR:-$TOOLS/lib/d8.jar}

[[ -r "$ANDROID_JAR" ]] || { echo "Missing android.jar: $ANDROID_JAR" >&2; exit 1; }
[[ -x "$AAPT2" && -x "$ZIPALIGN" && -r "$SIGNER" && -r "$D8_JAR" ]] || {
    echo "Missing Android SDK build-tools in $TOOLS" >&2
    exit 1
}

rm -rf "$OUT/work"
mkdir -p "$OUT/work/classes" "$OUT/work/dex" "$OUT/work/gen"

"$AAPT2" compile --dir "$HERE/res" -o "$OUT/work/res.zip"
"$AAPT2" link -o "$OUT/work/res-only.apk" \
    --manifest "$HERE/AndroidManifest.xml" \
    -I "$ANDROID_JAR" \
    --java "$OUT/work/gen" \
    "$OUT/work/res.zip"

javac --release 8 -cp "$ANDROID_JAR" -d "$OUT/work/classes" \
    "$HERE"/src/dev/waydroid/ime/*.java \
    "$OUT"/work/gen/dev/waydroid/ime/R.java

java -cp "$D8_JAR" com.android.tools.r8.D8 --min-api 28 --lib "$ANDROID_JAR" \
    --output "$OUT/work/dex" \
    $(find "$OUT/work/classes" -name '*.class')

cp "$OUT/work/res-only.apk" "$OUT/work/unaligned.apk"
(cd "$OUT/work/dex" && zip -q "$OUT/work/unaligned.apk" classes.dex)
"$ZIPALIGN" -f 4 "$OUT/work/unaligned.apk" "$OUT/work/aligned.apk"

if [[ ! -f "$OUT/ime.jks" ]]; then
    keytool -genkeypair -keystore "$OUT/ime.jks" -storepass android -keypass android \
        -alias ime -keyalg RSA -keysize 2048 -validity 10000 \
        -dname 'CN=Waydroid Host IME' -noprompt
fi

java -jar "$SIGNER" sign --ks "$OUT/ime.jks" --ks-pass pass:android \
    --key-pass pass:android --v4-signing-enabled false \
    --out "$OUT/WaydroidHostIME.apk" "$OUT/work/aligned.apk"
java -jar "$SIGNER" verify "$OUT/WaydroidHostIME.apk"
echo "$OUT/WaydroidHostIME.apk"
