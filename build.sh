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
# 签名密钥：必须和「已经装在别人机器上的那个版本」同钥匙，否则覆盖安装直接
# 报 INSTALL_FAILED_UPDATE_INCOMPATIBLE。接收端 1.5.0 及更早用的是 CamStream
# 的 camstream.keystore；1.5.1 误用了 12-25 新建的 lancast.keystore（DN 一模一样、
# 密钥不同），所以老用户装 1.5.1 全卡在签名冲突上。这里默认回到 camstream 那把，
# 要换钥匙请用 LANCAST_KS 显式指定。
KS="${LANCAST_KS:-$HERE/../CamStream/android/camstream.keystore}"
[ -f "$KS" ] || KS="$HERE/camstream.keystore"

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
  # 绝不自动生成：以前这里缺钥匙就现造一把，造出来的钥匙必然和已发布版本对不上，
  # 用户装新版就会报签名冲突。宁可直接失败。
  echo "   找不到签名密钥：$KS" >&2
  echo "   请确认 CamStream/android/camstream.keystore 存在，或用 LANCAST_KS 指定" >&2
  exit 1
fi
echo "   使用密钥：$KS"

"$BT/apksigner" sign \
  --ks "$KS" --ks-pass pass:camstream --key-pass pass:camstream \
  --ks-key-alias camstream \
  --out "$OUT/LanCast-Receiver-$VER.apk" \
  "$WORK/aligned.apk"

"$BT/apksigner" verify --print-certs "$OUT/LanCast-Receiver-$VER.apk" | head -3
ls -lh "$OUT/LanCast-Receiver-$VER.apk" | awk '{print "产出：" $9 "  " $5}'