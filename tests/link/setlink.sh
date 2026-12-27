for p in $(pgrep -x link); do kill -9 $p; done
sleep .3; ip link del hopa 2>/dev/null; umount /run/netns/home 2>/dev/null; rm -f /run/netns/home; ip netns del phone 2>/dev/null
setsid /tmp/link "$@" > /tmp/link.log 2>&1 < /dev/null &
sleep 1; ip netns attach home $(pgrep -n -x link)
