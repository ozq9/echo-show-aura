#!/usr/bin/env bash
# Builds Aura without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner
set -e
cd "$(dirname "$0")"
SDK=/c/Users/ralfm/Android/sdk
BT=$SDK/build-tools/37.0.0
JAR=$SDK/platforms/android-34/android.jar
export JAVA_HOME="/c/Program Files/Eclipse Adoptium/jdk-21.0.13.10002-hotspot"
JAVAC="$JAVA_HOME/bin/javac"
rm -rf build && mkdir -p build/res build/gen build/classes build/dex
"$BT/aapt2.exe" compile --dir res -o build/res/res.zip
"$BT/aapt2.exe" link -o build/unsigned.apk -I "$JAR" --manifest AndroidManifest.xml \
  --java build/gen --min-sdk-version 25 --target-sdk-version 22 build/res/res.zip
"$JAVAC" --release 8 -Xlint:-options -encoding UTF-8 -classpath "$(cygpath -w "$JAR");deps/lib/vosk.jar;deps/lib/jna.jar" \
  -d build/classes $(find src build/gen -name '*.java')
"$JAVA_HOME/bin/jar" cf build/classes.jar -C build/classes .
cmd //c "$(cygpath -w "$BT/d8.bat")" --release --min-api 25 --lib "$(cygpath -w "$JAR")" --output "$(cygpath -w build/dex)" "$(cygpath -w build/classes.jar)" "$(cygpath -w deps/lib/vosk.jar)" "$(cygpath -w deps/lib/jna.jar)"
python -c "import zipfile;z=zipfile.ZipFile('build/unsigned.apk','a',zipfile.ZIP_DEFLATED);z.write('build/dex/classes.dex','classes.dex');[z.write('deps/lib/jni/'+f,'lib/armeabi-v7a/'+f) for f in __import__('os').listdir('deps/lib/jni')];z.close()"
"$BT/zipalign.exe" -f 4 build/unsigned.apk build/aligned.apk
if [ ! -f aura.keystore ]; then
  "$JAVA_HOME/bin/keytool" -genkeypair -keystore aura.keystore -storepass aurapass -keypass aurapass \
    -alias aura -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Aura" >/dev/null 2>&1
fi
cmd //c "$(cygpath -w "$BT/apksigner.bat")" sign --ks "$(cygpath -w aura.keystore)" --ks-pass pass:aurapass \
  --out "$(cygpath -w build/aura.apk)" "$(cygpath -w build/aligned.apk)"
ls -la build/aura.apk
