#!/usr/bin/env bash
# ===================================================================
#  SMS WebToolkit · Android 安装版打包脚本
#
#  生成可直接安装的 APK：内含 root 守护进程（app-payload/ 下的
#  shell HTTP 服务 + SmsSender.dex）与原生控制界面。
#
#  用法:
#    ./build-app.sh                    # 生成 sms-webtoolkit-app.apk
#    JAVA_HOME=... ANDROID_SDK=... ./build-app.sh
# ===================================================================
set -euo pipefail

cd "$(dirname "$0")"

# ---------- 定位本地工具链 ----------
if [[ -z "${JAVA_HOME:-}" ]]; then
  for d in "$HOME"/.sdkman/candidates/java/*; do
    [[ -x "$d/bin/javac" ]] && JAVA_HOME="$d" && break
  done
fi
if [[ -z "${ANDROID_SDK:-}" ]]; then
  for d in "$HOME/cmdline-tools" "$HOME/Android/Sdk" "${ANDROID_HOME:-}" /opt/android-sdk; do
    [[ -n "$d" && -f "$d/platforms/android-34/android.jar" ]] && ANDROID_SDK="$d" && break
  done
fi
[[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/javac" ]] || { echo "错误：未找到 JDK（请设置 JAVA_HOME）" >&2; exit 1; }
[[ -n "${ANDROID_SDK:-}" && -f "$ANDROID_SDK/platforms/android-34/android.jar" ]] || {
  echo "错误：未找到 Android SDK android-34（请设置 ANDROID_SDK）" >&2; exit 1; }

export PATH="$JAVA_HOME/bin:$PATH"
JAVAC="$JAVA_HOME/bin/javac"
KEYTOOL="$JAVA_HOME/bin/keytool"
AAPT2="$ANDROID_SDK/build-tools/34.0.0/aapt2"
D8="$ANDROID_SDK/build-tools/34.0.0/d8"
ZIPALIGN="$ANDROID_SDK/build-tools/34.0.0/zipalign"
APKSIGNER="$ANDROID_SDK/build-tools/34.0.0/apksigner"
ANDROID_JAR="$ANDROID_SDK/platforms/android-34/android.jar"

for t in "$JAVAC" "$KEYTOOL" "$AAPT2" "$D8" "$ZIPALIGN" "$APKSIGNER"; do
  [[ -x "$t" ]] || { echo "错误：缺少工具 $t" >&2; exit 1; }
done

WORK=".app-build"
OUT="sms-webtoolkit-app.apk"
KEYSTORE="app/release.keystore"
KS_ALIAS="sms-webtoolkit"
KS_PASS="smswebtoolkit123"

echo "==> 工具链: $(basename "$JAVA_HOME") + $ANDROID_SDK"
rm -rf "$WORK"
mkdir -p "$WORK"/{classes,dex,res,gen}

# ---------- 1. 打包内置 root 服务 payload ----------
echo "==> 打包内置 root 服务 (payload.zip)"
( cd app-payload && zip -rq "../$WORK/payload.zip" \
    bin lib webroot assets -x '*.DS_Store' )
unzip -l "$WORK/payload.zip" | sed -n '4,$p' | head -15

# ---------- 2. 编译 AndroidManifest ----------
echo "==> 编译资源与 Manifest"
"$AAPT2" compile --dir app/src/main/res -o "$WORK/res.zip" 2>/dev/null || true
AAPT_ARGS=(link -o "$WORK/base.apk"
  --manifest app/src/main/AndroidManifest.xml
  -I "$ANDROID_JAR"
  --min-sdk-version 21
  --target-sdk-version 34
  --java "$WORK/gen")
if [[ -s "$WORK/res.zip" ]]; then
  AAPT_ARGS+=(--auto-add-overlay -R "$WORK/res.zip")
fi
"$AAPT2" "${AAPT_ARGS[@]}"

# ---------- 3. 编译 Java -> DEX ----------
echo "==> 编译 Java 并转换为 DEX"
JAVA_SRCS=(app/src/main/java/com/smswebtoolkit/app/*.java)
[[ -f "$WORK/gen/com/smswebtoolkit/app/R.java" ]] && JAVA_SRCS+=("$WORK/gen/com/smswebtoolkit/app/R.java")
"$JAVAC" -source 8 -target 8 -encoding UTF-8 -nowarn \
  -cp "$ANDROID_JAR" -d "$WORK/classes" \
  "${JAVA_SRCS[@]}"
# 主 DEX 必须位于 APK 根目录且名为 classes.dex
"$D8" --min-api 21 --lib "$ANDROID_JAR" --output "$WORK" "$WORK"/classes/com/smswebtoolkit/app/*.class

# ---------- 4. 组装 APK ----------
echo "==> 组装 APK"
cp "$WORK/base.apk" "$WORK/app.apk"
mkdir -p "$WORK/assets"
cp "$WORK/payload.zip" "$WORK/assets/payload.zip"
( cd "$WORK" && zip -q app.apk classes.dex assets/payload.zip )

# ---------- 5. 签名 ----------
if [[ ! -f "$KEYSTORE" ]]; then
  echo "==> 生成签名密钥 $KEYSTORE"
  "$KEYTOOL" -genkeypair -v -keystore "$KEYSTORE" -alias "$KS_ALIAS" \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$KS_PASS" -keypass "$KS_PASS" \
    -dname "CN=SMS WebToolkit, OU=Personal, O=SMS WebToolkit, L=Unknown, ST=Unknown, C=CN" >/dev/null 2>&1
fi

echo "==> zipalign + apksigner"
"$ZIPALIGN" -f -p 4 "$WORK/app.apk" "$WORK/aligned.apk"
"$APKSIGNER" sign --ks "$KEYSTORE" --ks-key-alias "$KS_ALIAS" \
  --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
  --v1-signing-enabled true --v2-signing-enabled true \
  --out "$OUT" "$WORK/aligned.apk"

echo ""
echo "==> 已生成: $OUT ($(du -h "$OUT" | cut -f1))"
"$APKSIGNER" verify --verbose "$OUT" | head -6
echo ""
echo "安装: adb install -r $OUT"
