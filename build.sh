#!/bin/bash
# 不依赖 gradle 的纯命令行打包：aapt2 → javac → d8 → zipalign → apksigner
set -e
set -o pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-$HOME/android-sdk}"
BT="$SDK/build-tools/34.0.0"
PLATFORM="$SDK/platforms/android-34/android.jar"
[ -x "$JAVA_HOME/bin/javac" ] || export JAVA_HOME="$HOME/jdk17"
export PATH="$JAVA_HOME/bin:$PATH"

APP="$HERE/app"
OUT="$HERE/out"
WORK="$HERE/build"
# 版本号唯一来源：AndroidManifest.xml 的 versionName
VER="$(grep -o 'android:versionName="[^"]*"' "$APP/AndroidManifest.xml" | head -1 | cut -d'"' -f2)"
KS="$HERE/lancast.keystore"

rm -rf "$WORK" "$OUT"
mkdir -p "$WORK/classes" "$WORK/dex" "$OUT"

echo "==> 1/6 资源编译"
RES_ARG=""
if [ -d "$APP/res" ]; then
  "$BT/aapt2" compile --dir "$APP/res" -o "$WORK/res.zip"
  RES_ARG="$WORK/res.zip"
fi

echo "==> 2/6 链接资源与清单"
"$BT/aapt2" link \
  -o "$WORK/unsigned.apk" \
  -I "$PLATFORM" \
  --manifest "$APP/AndroidManifest.xml" \
  -A "$APP/assets" \
  --java "$WORK/gen" \
  --min-sdk-version 21 \
  --target-sdk-version 34 \
  --auto-add-overlay \
  $RES_ARG

echo "==> 3/6 编译 Java"
find "$APP/src" "$WORK/gen" -name "*.java" > "$WORK/sources.txt"
"$JAVA_HOME/bin/javac" -encoding UTF-8 -source 8 -target 8 -nowarn \
  -bootclasspath "$PLATFORM" \
  -d "$WORK/classes" \
  @"$WORK/sources.txt" > "$WORK/javac.log" 2>&1
grep -v "bootstrap class path" "$WORK/javac.log" | head -20

echo "==> 4/6 dex"
find "$WORK/classes" -name "*.class" > "$WORK/classes.txt"
"$BT/d8" --lib "$PLATFORM" --min-api 21 --output "$WORK/dex" @"$WORK/classes.txt"

echo "==> 5/6 塞 dex 并对齐"
python3 - "$WORK/unsigned.apk" "$WORK/dex/classes.dex" <<'PY'
import shutil, sys, zipfile, os
apk, dex = sys.argv[1], sys.argv[2]
tmp = apk + ".tmp"
with zipfile.ZipFile(apk) as zin, zipfile.ZipFile(tmp, "w", zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        zout.writestr(item, zin.read(item.filename))
    zout.write(dex, "classes.dex")
shutil.move(tmp, apk)
print("   classes.dex 已写入")
PY

"$BT/zipalign" -f 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"

echo "==> 6/6 签名"
if [ ! -f "$KS" ]; then
  "$JAVA_HOME/bin/keytool" -genkeypair -v \
    -keystore "$KS" -alias camstream \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass camstream -keypass camstream \
    -dname "CN=CamStream, OU=Termux, O=xxjsynjd, L=Shanghai, C=CN" >/dev/null 2>&1
  echo "   已生成签名密钥 $KS"
fi

"$BT/apksigner" sign \
  --ks "$KS" --ks-pass pass:camstream --key-pass pass:camstream \
  --ks-key-alias camstream \
  --out "$OUT/LanCast-Receiver-$VER.apk" \
  "$WORK/aligned.apk"

"$BT/apksigner" verify --print-certs "$OUT/LanCast-Receiver-$VER.apk" | head -3
ls -lh "$OUT/LanCast-Receiver-$VER.apk" | awk '{print "产出：" $9 "  " $5}'