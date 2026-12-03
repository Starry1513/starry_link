#!/bin/bash
# 无 Gradle：javac → dalvik-exchange(dx) → aapt → zipalign → apksigner（同 starry_shine）。dx 不支持 lambda，只写匿名类
set -e
cd "$(dirname "$0")"
AJ=${AJ:-../../starry_hub_android/libs/android-34.jar}
KS=${KS:-../../starry_wallpaper/debug.keystore}
rm -rf build && mkdir -p build/classes build/apk
javac -nowarn -encoding UTF-8 --release 8 -cp "$AJ" -d build/classes $(find src -name '*.java') 2>&1 | grep -v "JAVA_TOOL_OPTIONS\|^Note" || true
[ -f build/classes/com/starry/link/android/LinkService.class ] || { echo "javac 失败"; exit 1; }
(cd build/classes && jar cf ../app.jar com)
dalvik-exchange --dex --min-sdk-version=26 --output=build/apk/classes.dex build/app.jar 2>&1 | grep -v JAVA_TOOL || true
aapt package -f -M AndroidManifest.xml -S res -I "$AJ" -F build/base.apk
(cd build/apk && zip -qr ../base.apk classes.dex)
zipalign -f -p 4 build/base.apk build/aligned.apk
apksigner sign --ks "$KS" --ks-pass pass:android --key-pass pass:android --out StarryLink.apk build/aligned.apk 2>&1 | grep -v JAVA_TOOL || true
rm -f StarryLink.apk.idsig
ls -la StarryLink.apk
