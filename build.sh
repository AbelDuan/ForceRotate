#!/usr/bin/env bash
# 离线构建：aapt2 + javac + d8 + zipalign + apksigner
# 依赖环境变量：AAPT2 ANDROID_JAR D8_JAR APKSIGNER_JAR LIBXP JAVA_HOME（或直接用系统 javac）
set -euo pipefail

SRC=app/src/main
OUT=build
DIST=dist
mkdir -p "$OUT" "$DIST"

VER=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' "$SRC/AndroidManifest.xml" | head -1)
VCODE=$(sed -n 's/.*android:versionCode="\([^"]*\)".*/\1/p' "$SRC/AndroidManifest.xml" | head -1)

"$AAPT2" compile --dir "$SRC/res" -o "$OUT/res.zip"
"$AAPT2" link -o "$OUT/base.apk" -I "$ANDROID_JAR" \
  --manifest "$SRC/AndroidManifest.xml" \
  --min-sdk-version 35 --target-sdk-version 37 \
  --version-code "$VCODE" --version-name "$VER" \
  --auto-add-overlay -R "$OUT/res.zip"

mkdir -p "$OUT/classes" "$OUT/dex"
find "$SRC/java" -name '*.java' > "$OUT/sources.txt"
javac -nowarn -source 17 -target 17 -encoding UTF-8 \
  -cp "$ANDROID_JAR:$LIBXP" -d "$OUT/classes" @"$OUT/sources.txt"

java -Xmx1g -cp "$D8_JAR" com.android.tools.r8.D8 --release \
  --min-api 35 --lib "$ANDROID_JAR" --classpath "$LIBXP" \
  --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')

python3 - "$OUT/base.apk" "$OUT/dex/classes.dex" "$SRC/resources" "$OUT/unsigned.apk" <<'PY'
import os, sys, zipfile
apk, dex, resdir, dst = sys.argv[1:5]
open(dst, 'wb').write(open(apk, 'rb').read())
with zipfile.ZipFile(dst, 'a', zipfile.ZIP_DEFLATED) as z:
    z.write(dex, 'classes.dex')
    base = os.path.join(resdir, 'META-INF')
    for root, _, files in os.walk(base):
        for fn in files:
            p = os.path.join(root, fn)
            z.write(p, os.path.relpath(p, resdir))
PY

zipalign -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"
apksigner sign --ks "${KS:-keystore.jks}" --ks-pass "pass:${KS_PASS:-android}" \
  --out "$DIST/ForceRotate-v$VER.apk" "$OUT/aligned.apk"
echo "-> $DIST/ForceRotate-v$VER.apk"
