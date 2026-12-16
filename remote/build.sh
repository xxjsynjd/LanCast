#!/bin/bash
set -e
set -o pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
SDK="${ANDROID_HOME:-$HOME/android-sdk}"
BT="$SDK/build-tools/34.0.0"
PLATFORM="$SDK/platforms/android-34/android.jar"
[ -x "$JAVA_HOME/bin/javac" ] || export JAVA_HOME="$HOME/jdk17"
export PATH="$JAVA_HOME/bin:$PATH"
APP="$HERE"
OUT="$ROOT/out"
WORK="$HERE/build"
# 版本号唯一来源：AndroidManifest.xml 的 versionName
VER="$(grep -o 'android:versionName="[^"]*"' "$APP/AndroidManifest.xml" | head -1 | cut -d'"' -f2)"
KS="$ROOT/lancast.keystore"

rm -rf "$WORK" "$HERE/out"
mkdir -p "$WORK/classes" "$WORK/dex" "$WORK/gen" "$OUT"

echo "==> 1/6 资源"
"$BT/aapt2" compile --dir "$APP/res" -o "$WORK/res.zip"
echo "==> 2/6 链接"
"$BT/aapt2" link -o "$WORK/unsigned.apk" -I "$PLATFORM" \
  --manifest "$APP/AndroidManifest.xml" --java "$WORK/gen" \
  --min-sdk-version 21 --target-sdk-version 34 --auto-add-overlay "$WORK/res.zip"
echo "==> 3/6 javac"
find "$APP/src" "$WORK/gen" -name "*.java" > "$WORK/sources.txt"
"$JAVA_HOME/bin/javac" -encoding UTF-8 -source 8 -target 8 -nowarn \
  -bootclasspath "$PLATFORM" -d "$WORK/classes" @"$WORK/sources.txt" > "$WORK/javac.log" 2>&1
grep -v "bootstrap class path" "$WORK/javac.log" | head -20 || true
echo "==> 4/6 dex"
find "$WORK/classes" -name "*.class" > "$WORK/classes.txt"
"$BT/d8" --lib "$PLATFORM" --min-api 21 --output "$WORK/dex" @"$WORK/classes.txt"
echo "==> 5/6 塞 dex"
python3 - "$WORK/unsigned.apk" "$WORK/dex/classes.dex" <<'PY'
import sys, zipfile
apk, dex = sys.argv[1], sys.argv[2]
tmp = apk + ".tmp"
with zipfile.ZipFile(apk) as zin, zipfile.ZipFile(tmp, "w", zipfile.ZIP_DEFLATED) as zout:
    for it in zin.infolist():
        zout.writestr(it, zin.read(it.filename))
    zout.write(dex, "classes.dex")
import os
os.replace(tmp, apk)
print("   classes.dex 已写入")
PY
"$BT/zipalign" -f -p 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"
echo "==> 6/6 签名"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -alias camstream -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass camstream -keypass camstream \
    -dname "CN=CamStream, OU=Termux, O=xxjsynjd, L=Shanghai, C=CN" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:camstream --key-pass pass:camstream \
  --ks-key-alias camstream --out "$OUT/LanCast-Remote-$VER.apk" "$WORK/aligned.apk"
"$BT/apksigner" verify --print-certs "$OUT/LanCast-Remote-$VER.apk" | head -3
ls -lh "$OUT/LanCast-Remote-$VER.apk" | awk '{print "产出：" $9 "  " $5}'
