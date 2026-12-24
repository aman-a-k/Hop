// A link between two networks with a delay, a rate, a buffer and losses, like a Wi-Fi. link <delay ms> <mbit> <buffer KB> <loss per 100000>
package main

import (
	"fmt"
	"math/rand"
	"os"
	"os/exec"
	"strconv"
	"syscall"
	"time"
	"unsafe"
)

func tun(name string) int {
	fd, err := syscall.Open("/dev/net/tun", syscall.O_RDWR, 0)
	if err != nil { panic(err) }
	var r [40]byte
	copy(r[:], name)
	*(*uint16)(unsafe.Pointer(&r[16])) = 0x0001 | 0x1000
	if _, _, e := syscall.Syscall(syscall.SYS_IOCTL, uintptr(fd), 0x400454ca, uintptr(unsafe.Pointer(&r[0]))); e != 0 { panic(e) }
	return fd
}
func sh(s string) { if o, err := exec.Command("sh", "-c", s).CombinedOutput(); err != nil { fmt.Println(s, string(o)) } }

type pkt struct { at time.Time; b []byte }

func main() {
	n := func(i int) float64 { v, _ := strconv.ParseFloat(os.Args[i], 64); return v }
	delay, rate, buf, loss := time.Duration(n(1)*1e6), n(2)*1e6/8, n(3)*1000, n(4)/100000
	a, b := tun("hopa"), tun("hopb")
	sh("ip netns add phone; ip netns exec phone ip link set lo up; ip link set hopb netns phone; ip addr add 10.9.0.1/24 dev hopa; ip link set hopa up txqueuelen 2000; ip netns exec phone ip addr add 10.9.0.2/24 dev hopb; ip netns exec phone ip link set hopb up txqueuelen 2000; ip route replace 10.9.0.0/24 dev hopa; ip netns exec phone ip route replace 10.9.0.0/24 dev hopb")
	// Both directions share the air, as on a Wi-Fi.
	free := time.Now()
	lock := make(chan int, 1)
	pipe := func(from, to int) {
		q := make(chan pkt, 100000)
		go func() {
			x := make([]byte, 65536)
			for {
				k, err := syscall.Read(from, x)
				if err != nil { continue }
				if rand.Float64() < loss { continue }
				lock <- 1
				now := time.Now()
				if free.Before(now) { free = now }
				if free.Sub(now).Seconds()*rate > buf { <-lock; continue }
				free = free.Add(time.Duration(float64(k) / rate * 1e9))
				at := free
				<-lock
				q <- pkt{at.Add(delay), append([]byte(nil), x[:k]...)}
			}
		}()
		go func() { for p := range q { if d := time.Until(p.at); d > 200*time.Microsecond { time.Sleep(d) }; syscall.Write(to, p.b) } }()
	}
	pipe(a, b); pipe(b, a)
	fmt.Println("up")
	select {}
}
