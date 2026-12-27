#!/bin/bash
# Builds Hop.apk without Android Studio. Usage: build.sh <tools folder> <keystore> <password file>
# The tools folder holds r8.jar (storage.googleapis.com/r8-releases) and android-all-14.jar (Maven Central,
# org.robolectric:android-all). aapt2, zipalign and apksigner come from the Ubuntu packages aapt, zipalign, apksigner.
set -e
cd "$(dirname "$0")"
T=$1; KEY=$2; PASS=$3; A=$T/android-all-14.jar
rm -rf out; mkdir -p out/classes out/gen out/dex out/assets/guest/app out/assets/guest/img
W=../website/public # the guest page is the one from the website
cp $W/send.html out/assets/guest/; cp $W/app/* out/assets/guest/app/; cp $W/img/icon.png $W/img/apple-touch-icon.png out/assets/guest/img/
aapt2 compile --dir res -o out/res.zip
aapt2 link -I "$A" -A out/assets --manifest AndroidManifest.xml --java out/gen --auto-add-overlay -o out/base.apk out/res.zip
javac -nowarn -Xlint:-options -source 11 -target 11 -encoding UTF-8 -cp "$A" -d out/classes $(find src out/gen -name '*.java')
java -cp "$T/r8.jar" com.android.tools.r8.D8 --release --min-api 29 --lib "$A" --lib "$JAVA_HOME" --output out/dex $(find out/classes -name '*.class')
cp out/base.apk out/raw.apk
(cd out/dex && zip -q ../raw.apk classes.dex)
zipalign -f 4 out/raw.apk out/aligned.apk
apksigner sign --ks "$KEY" --ks-pass "file:$PASS" --min-sdk-version 29 --out out/Hop.apk out/aligned.apk
apksigner verify --min-sdk-version 29 out/Hop.apk
ls -l out/Hop.apk
