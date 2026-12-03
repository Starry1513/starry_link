#!/system/bin/sh
# 在平板上用 Termux 的工具打包（root 跑也行）：javac → d8 → aapt → zipalign → apksigner
# 用法：sh build-termux.sh <android-34.jar> <debug.keystore>
set -e
P=/data/data/com.termux/files/usr
export PATH=$P/bin:$PATH LD_LIBRARY_PATH=$P/lib PREFIX=$P HOME=${HOME:-/data/local/tmp} TMPDIR=${TMPDIR:-/data/local/tmp}
cd "$(dirname "$0")"
AJ=$1; KS=$2
rm -rf build && mkdir -p build/classes build/apk
javac -nowarn -encoding UTF-8 --release 8 -cp "$AJ" -d build/classes $(find src -name '*.java') 2>&1 | grep -v "^Note" || true
[ -f build/classes/com/starry/link/android/LinkService.class ] || { echo "javac 失败"; exit 1; }
(cd build/classes && jar cf ../app.jar com)
d8 --min-api 26 --lib "$AJ" --output build/apk build/app.jar
aapt package -f -M AndroidManifest.xml -S res -I "$AJ" -F build/base.apk
(cd build/apk && zip -qr ../base.apk classes.dex)
zipalign -f -p 4 build/base.apk build/aligned.apk
apksigner sign --ks "$KS" --ks-pass pass:android --key-pass pass:android --out StarryLink.apk build/aligned.apk
rm -f StarryLink.apk.idsig
ls -la StarryLink.apk
