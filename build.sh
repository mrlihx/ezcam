#!/bin/bash
# 纯命令行构建：aapt2 + javac + d8 + zipalign + apksigner（不需要 Gradle / 联网）
set -e
cd "$(dirname "$0")"

# ---------- Android SDK ----------
if [ -n "$ANDROID_SDK_ROOT" ] && [ -d "$ANDROID_SDK_ROOT" ]; then
  SDK="$ANDROID_SDK_ROOT"
elif [ -n "$ANDROID_HOME" ] && [ -d "$ANDROID_HOME" ]; then
  SDK="$ANDROID_HOME"
else
  SDK="$HOME/Library/Android/sdk"
fi
BT=$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1)
PLAT=$(ls -d "$SDK"/platforms/android-* 2>/dev/null | sort -V | tail -1)
if [ -z "$BT" ] || [ -z "$PLAT" ]; then
  echo "找不到 build-tools 或 platforms，请检查 ANDROID_SDK_ROOT" >&2
  exit 1
fi
JAR="$PLAT/android.jar"

# ---------- JDK ----------
if [ -n "$JAVA_HOME" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
  JHOME="$JAVA_HOME"
else
  JHOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
fi
JAVAC="$JHOME/bin/javac"
export JAVA_HOME="$JHOME"
export PATH="$JHOME/bin:$PATH"

# ---------- 签名 ----------
KEYSTORE="${EZCAM_KEYSTORE:-keystore/ezcam.jks}"
KS_PASS="${EZCAM_KS_PASS:-android}"
KEY_ALIAS="${EZCAM_KEY_ALIAS:-androiddebugkey}"
KEY_PASS="${EZCAM_KEY_PASS:-android}"
if [ ! -f "$KEYSTORE" ]; then
  if [ -f "$HOME/.android/debug.keystore" ]; then
    KEYSTORE="$HOME/.android/debug.keystore"
  else
    mkdir -p "$(dirname "$KEYSTORE")"
    "$JHOME/bin/keytool" -genkeypair -v -keystore "$KEYSTORE" -storepass "$KS_PASS" \
      -alias "$KEY_ALIAS" -keypass "$KEY_PASS" -keyalg RSA -keysize 2048 -validity 10000 \
      -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
  fi
fi

rm -rf out gen
mkdir -p out/classes out/dex gen

echo "== 1/5 aapt2 link =="
RES_ARG=""
if [ -d res ]; then
  "$BT/aapt2" compile --dir res -o out/res.zip
  RES_ARG="-R out/res.zip"
fi
ASSET_ARG=""
if [ -d assets ]; then ASSET_ARG="-A assets"; fi
"$BT/aapt2" link -o out/app.ap_ -I "$JAR" \
  --manifest AndroidManifest.xml $RES_ARG $ASSET_ARG \
  --min-sdk-version 21 --target-sdk-version 26 \
  --java gen

echo "== 2/5 javac =="
find src gen -name '*.java' > out/sources.txt
"$JAVAC" --release 11 -nowarn -classpath "$JAR" -d out/classes @out/sources.txt

echo "== 3/5 d8 =="
find out/classes -name '*.class' > out/classes.txt
"$BT/d8" --lib "$JAR" --min-api 21 --output out/dex @out/classes.txt

echo "== 4/5 打包 =="
cp out/app.ap_ out/app-unsigned.apk
(cd out/dex && zip -q -u ../app-unsigned.apk classes.dex)
"$BT/zipalign" -f -p 4 out/app-unsigned.apk out/app-aligned.apk

echo "== 5/5 签名 =="
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:"$KS_PASS" --key-pass pass:"$KEY_PASS" \
  --ks-key-alias "$KEY_ALIAS" --out ezcam.apk out/app-aligned.apk
"$BT/apksigner" verify ezcam.apk
echo "== 完成 =="
ls -lh ezcam.apk
