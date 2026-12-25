#!/bin/bash
# duo.sh <method> [seconds]: runs a test between two phones. Each is a process in a network of its own. Build with one.sh's
# steps first (CLS=<dir> to use another place for the compiled tests). Needs root, for the networks.
cd "$(dirname "$0")"; A=../android; M=$1; T=$(mktemp -d /tmp/duo.XXXX); CLS=${CLS:-$T/cls}; mkdir -p $T/a $T/b $T/d $CLS/com/android/tools shots
CP="$HOME/tools/android-all-14.jar:lib/*:$A/out/classes"
cat > $CLS/com/android/tools/test_config.properties <<EOP
android_merged_manifest=$PWD/$A/AndroidManifest.xml
android_resource_apk=$PWD/$A/out/base.apk
android_custom_package=app.hop
EOP
[ -f $CLS/app/hop/One.class ] || javac -nowarn -Xlint:-options -cp "$CP" -d $CLS $(find stub test -name '*.java') 2>&1 | grep -v 'Picked up\|^Note'
N=d$$; for s in a b; do ip netns add $N$s; ip netns exec $N$s ip link set lo up; done
for i in eth0 dummy9 p2p0; do ip link add $i netns ${N}a type veth peer name $i netns ${N}b; for s in a b; do ip netns exec $N$s ip link set $i up; done; done
n=1; for s in a b; do ip netns exec $N$s ip addr add 10.99.0.$n/24 dev dummy9; [[ $M = wifi* ]] && ip netns exec $N$s ip addr add 192.0.2.$((n+1))/24 brd + dev eth0; ip netns exec $N$s ip route add default dev dummy9; n=$((n+1)); done
# SHAPE="tbf rate 550mbit burst 1m latency 20ms" makes the Wi-Fi like a real one.
[ -n "$SHAPE" ] && for s in a b; do for i in eth0 p2p0; do ip netns exec $N$s tc qdisc add dev $i root $SHAPE; done; done
[[ $M = wifi* ]] && touch $T/d/noradio
run() { ip netns exec $N$1 timeout ${3:-400} java --add-opens java.base/java.io=ALL-UNNAMED --add-opens java.base/java.lang=ALL-UNNAMED --add-opens java.base/java.net=ALL-UNNAMED -Drobolectric.offline=true -Drobolectric.dependency.dir=$PWD/deps -Dwork=$T/$1 -Dduo=$T/d -Dside=$1 -Dip=127.0.0.1 -Dshots=$PWD/shots \
 -cp "$CLS:$CP" app.hop.One DuoTest.$2 2>&1 | grep -v 'Picked up' | cut -c1-400 | grep -v '^\s*at \(org.junit\|java.base\|org.robolectric\|jdk\|com.android\|android\|java\)' | head -100; }
run b friend $2 > $T/friend.txt & run a $M $2; touch $T/d/stop; wait
echo "-- the other phone"; cat $T/friend.txt; for s in a b; do ip netns del $N$s; done; echo "logs in $T"
