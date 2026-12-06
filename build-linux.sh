#!/usr/bin/env bash
# Linux build without Gradle: aapt -> javac -> dx -> zipalign -> apksigner
# apt install aapt apksigner zipalign android-sdk-platform-23 openjdk-21-jdk-headless
# deps/lib/{vosk.jar,jna.jar,r8.jar (D8),jni/*.so} as described in the README.
set -e
cd "$(dirname "$0")"
JAR=/usr/lib/android-sdk/platforms/android-23/android.jar
rm -rf build && mkdir -p build/gen build/classes build/dex
aapt package -f -M AndroidManifest.xml -S res -I "$JAR" -J build/gen \
  --min-sdk-version 25 --target-sdk-version 22 -F build/unsigned.apk
javac --release 8 -Xlint:-options -encoding UTF-8 -classpath "$JAR:deps/lib/vosk.jar:deps/lib/jna.jar" \
  -d build/classes $(find src build/gen -name '*.java')
jar cf build/classes.jar -C build/classes .
java -cp deps/lib/r8.jar com.android.tools.r8.D8 --release --min-api 25 --lib "$JAR" --output build/dex build/classes.jar deps/lib/vosk.jar deps/lib/jna.jar
python3 - <<'PY'
import os, zipfile
z = zipfile.ZipFile('build/unsigned.apk', 'a', zipfile.ZIP_DEFLATED)
z.write('build/dex/classes.dex', 'classes.dex')
for f in os.listdir('deps/lib/jni'):
    z.write('deps/lib/jni/' + f, 'lib/armeabi-v7a/' + f)
z.close()
PY
zipalign -f 4 build/unsigned.apk build/aligned.apk
if [ ! -f aura.keystore ]; then
  keytool -genkeypair -keystore aura.keystore -storepass aurapass -keypass aurapass \
    -alias aura -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Aura" >/dev/null 2>&1
fi
apksigner sign --ks aura.keystore --ks-pass pass:aurapass --out build/aura.apk build/aligned.apk
ls -la build/aura.apk
