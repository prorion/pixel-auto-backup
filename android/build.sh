#!/usr/bin/env bash
set -euo pipefail

project=$(cd "$(dirname "$0")" && pwd)
: "${ANDROID_JAR:?Set ANDROID_JAR to Android API 29 android.jar}"
: "${ANDROID_BUILD_TOOLS:?Set ANDROID_BUILD_TOOLS to the SDK build-tools directory}"
# The local test key keys/pab-test.jks (alias pab-test, password android; ignored by git) signs every
# build by default, so each new APK installs over the previous one. It is created if missing.
PAB_SIGNING_KEY="${PAB_SIGNING_KEY:-$project/../keys/pab-test.jks}"
export PAB_TEST_KEY_PASSWORD="${PAB_TEST_KEY_PASSWORD:-android}"
# Git Bash on Windows: accept C:\... paths from PowerShell or cmd.
if command -v cygpath >/dev/null 2>&1; then
    ANDROID_JAR=$(cygpath -u "$ANDROID_JAR")
    ANDROID_BUILD_TOOLS=$(cygpath -u "$ANDROID_BUILD_TOOLS")
    PAB_SIGNING_KEY=$(cygpath -u "$PAB_SIGNING_KEY")
fi
[[ -f "$ANDROID_JAR" ]] || { echo "ANDROID_JAR not found: $ANDROID_JAR" >&2; exit 1; }

# Build-tools ship as plain scripts on Linux and macOS, and as .exe or .bat files on Windows.
tool() {
    local candidate
    for candidate in "$ANDROID_BUILD_TOOLS/$1" "$ANDROID_BUILD_TOOLS/$1.exe" "$ANDROID_BUILD_TOOLS/$1.bat"; do
        if [[ -f "$candidate" ]]; then
            printf '%s\n' "$candidate"
            return
        fi
    done
    echo "$1 not found in $ANDROID_BUILD_TOOLS" >&2
    return 1
}
aapt=$(tool aapt2)
d8=$(tool d8)
zipalign=$(tool zipalign)
apksigner=$(tool apksigner)

build="$project/build"
output="$project/../out"
mkdir -p "$build/classes" "$build/dex" "$output"
find "$build/classes" -name '*.class' -delete
rm -f "$build/dex/classes.dex"
"$aapt" compile --dir "$project/src/main/res" -o "$build/resources.zip"
"$aapt" link -I "$ANDROID_JAR" --manifest "$project/src/main/AndroidManifest.xml" \
    -o "$build/resources.apk" "$build/resources.zip"
mapfile -t sources < <(find "$project/src/main/java" -name '*.java' -print)
if [[ -n "${ECJ_JAR:-}" ]]; then
    java -jar "$ECJ_JAR" -warn:none -source 8 -target 8 -encoding UTF-8 \
        -classpath "$ANDROID_JAR" -d "$build/classes" "${sources[@]}"
else
    javac --release 8 -Xlint:-options -encoding UTF-8 -classpath "$ANDROID_JAR" -d "$build/classes" "${sources[@]}"
fi
mapfile -t classes < <(find "$build/classes" -name '*.class' -print)
"$d8" --lib "$ANDROID_JAR" --min-api 29 --output "$build/dex" "${classes[@]}"
cp "$build/resources.apk" "$build/unaligned.apk"
# Git Bash has no zip; the JDK's jar tool adds the entry and leaves the existing ones as they are.
if command -v zip >/dev/null 2>&1; then
    (cd "$build/dex" && zip -q "$build/unaligned.apk" classes.dex)
else
    jar ufM "$build/unaligned.apk" -C "$build/dex" classes.dex
fi
"$zipalign" -f 4 "$build/unaligned.apk" "$build/aligned.apk"
if [[ ! -e "$PAB_SIGNING_KEY" ]]; then
    keytool -genkeypair -keystore "$PAB_SIGNING_KEY" -storepass:env PAB_TEST_KEY_PASSWORD \
      -alias pab-test -keyalg RSA -keysize 2048 -validity 3650 -dname 'CN=Pixel Auto Backup Test'
fi
"$apksigner" sign --ks "$PAB_SIGNING_KEY" --ks-key-alias pab-test \
    --ks-pass env:PAB_TEST_KEY_PASSWORD --out "$output/pixel-auto-backup-android.apk" "$build/aligned.apk"
"$apksigner" verify --min-sdk-version 29 "$output/pixel-auto-backup-android.apk"
rm -f "$output/pixel-auto-backup-android.apk.idsig"
echo "APK: $(cd "$output" && pwd)/pixel-auto-backup-android.apk"
