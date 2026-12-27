#!/bin/bash
# Runs the real app code and screens on this computer against the real Mac-side program.
cd "$(dirname "$0")"; A=../android; rm -rf cls w; mkdir -p cls w shots
CP="$HOME/tools/android-all-14.jar:lib/*:$A/out/classes"
mkdir -p cls/com/android/tools
cat > cls/com/android/tools/test_config.properties <<EOP
android_merged_manifest=$PWD/$A/AndroidManifest.xml
android_resource_apk=$PWD/$A/out/base.apk
android_custom_package=app.hop
EOP
javac -nowarn -Xlint:-options -cp "$CP" -d cls $(find stub test -name '*.java') 2>&1 | grep -v 'Picked up\|^Note'
java --add-opens java.base/java.io=ALL-UNNAMED --add-opens java.base/java.lang=ALL-UNNAMED --add-opens java.base/java.net=ALL-UNNAMED -Drobolectric.offline=true -Drobolectric.dependency.dir=$PWD/deps -Dwork=$PWD/w -Dhop=/tmp/hoplinux -Dip=$(hostname -i | cut -d' ' -f1) -Dshots=$PWD/shots \
 -cp "cls:$CP" app.hop.One $1 2>&1 | grep -v 'Picked up' | cut -c1-400 | grep -v '^\s*at \(org.junit\|java.base\|org.robolectric\|jdk\)' | grep -v '^\s*at \(com.android\|android\|java\)' | head -400
