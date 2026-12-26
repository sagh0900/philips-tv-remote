#!/bin/bash
# Gradle-free build of TVRemote.apk
set -euo pipefail
cd "$(dirname "$0")"
SDK=$HOME/Android; BT=$SDK/build-tools/34.0.0; JAR=$SDK/platforms/android-34/android.jar
rm -rf build && mkdir -p build/classes
"$BT/aapt2" compile --dir res -o build/res.zip
"$BT/aapt2" link -o build/base.apk -I "$JAR" --manifest AndroidManifest.xml build/res.zip \
  --min-sdk-version 26 --target-sdk-version 34 --version-code "${VERSION_CODE:-1}" --version-name "${VERSION_NAME:-1.0}"
javac -nowarn --release 11 -classpath "$JAR" -d build/classes $(find src -name '*.java')
"$BT/d8" --min-api 26 --lib "$JAR" --output build $(find build/classes -name '*.class')
cp build/base.apk build/unsigned.apk && (cd build && zip -q unsigned.apk classes.dex)
"$BT/zipalign" -f -p 4 build/unsigned.apk build/aligned.apk
[ -f keystore.jks ] || keytool -genkeypair -keystore keystore.jks -alias tvremote -keyalg RSA -keysize 2048 \
  -validity 10000 -storepass android -keypass android -dname "CN=TV Remote" >/dev/null 2>&1
"$BT/apksigner" sign --ks keystore.jks --ks-pass pass:android --out TVRemote.apk build/aligned.apk
echo "built $(pwd)/TVRemote.apk"
