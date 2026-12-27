package main

import (
	"context"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"io"
	"log"
	"sync"
	"sync/atomic"
	"time"
	"unsafe"

	"github.com/ebitengine/purego"
	"github.com/ebitengine/purego/objc"
)

// The Mac's side of Bluetooth, through macOS's CoreBluetooth. The phone announces itself, this Mac connects and opens a
// channel. Everything that touches CoreBluetooth happens on the first thread.

// Hop's own numbers, the same as in Blue.java: the announcement, and the note with the number of the channel.
const blueService, blueDoor = "7E0A4F50-3D1C-4B8E-9A56-48F0C2D1B747", "7E0A4F51-3D1C-4B8E-9A56-48F0C2D1B747"

type blueRadio struct {
	delegate, manager objc.ID
	serviceData       objc.ID // the names that macOS uses in what it reports
	anyRepeat         objc.ID
	always            objc.ID // streams work in every mode of the run loop

	// What is being tried now. Only the first thread uses these.
	try  *blueTry
	line *blueLine
}

// blueTry is one search for the phone, up to the open channel.
type blueTry struct {
	id     []byte // the first bytes of this Mac's id
	fresh  bool   // it knows no phone yet
	listen *atomic.Bool
	tell   func(blueNews)
	done   chan error // one answer
	line   *blueLine
	peer   objc.ID
	psm    uint16
	begun  time.Time
	seen   string
}

var air blueRadio

func loadBlue() {
	_, err := purego.Dlopen("/System/Library/Frameworks/CoreBluetooth.framework/CoreBluetooth", purego.RTLD_NOW|purego.RTLD_GLOBAL)
	if err != nil {
		log.Print(err)
		return
	}
	name := func(s string) objc.ID {
		p, err := purego.Dlsym(purego.RTLD_DEFAULT, s)
		if err != nil {
			log.Print(err)
			return 0
		}
		return **(**objc.ID)(unsafe.Pointer(&p))
	}
	air.serviceData, air.anyRepeat = name("CBAdvertisementDataServiceDataKey"), name("CBCentralManagerScanOptionAllowDuplicatesKey")
	// macOS compares this one by where it is, not by what it says.
	air.always = name("NSRunLoopCommonModes")
	if air.serviceData == 0 || air.anyRepeat == 0 || air.always == 0 {
		return
	}
	cls, err := objc.RegisterClass("HopBlue", objc.GetClass("NSObject"), nil, nil, []objc.MethodDef{
		{Cmd: sel("centralManagerDidUpdateState:"), Fn: func(_ objc.ID, _ objc.SEL, _ objc.ID) { air.search() }},
		{Cmd: sel("centralManager:didDiscoverPeripheral:advertisementData:RSSI:"), Fn: func(_ objc.ID, _ objc.SEL, _, peer, data, _ objc.ID) {
			air.found(peer, data)
		}},
		{Cmd: sel("centralManager:didConnectPeripheral:"), Fn: func(_ objc.ID, _ objc.SEL, _, peer objc.ID) {
			if t := air.try; t != nil && t.peer == peer {
				if t.psm != 0 {
					peer.Send(sel("openL2CAPChannel:"), t.psm)
				} else {
					peer.Send(sel("discoverServices:"), list(uuid(blueService)))
				}
			}
		}},
		{Cmd: sel("centralManager:didFailToConnectPeripheral:error:"), Fn: func(_ objc.ID, _ objc.SEL, _, peer, e objc.ID) {
			air.failed(peer, "connecting failed, "+nsError(e))
		}},
		{Cmd: sel("centralManager:didDisconnectPeripheral:error:"), Fn: func(_ objc.ID, _ objc.SEL, _, peer, e objc.ID) {
			if l := air.line; l != nil && l.peer == peer {
				l.fail(errors.New("the phone left, " + nsError(e)))
			}
			air.failed(peer, "the phone left, "+nsError(e))
		}},
		{Cmd: sel("peripheral:didDiscoverServices:"), Fn: func(_ objc.ID, _ objc.SEL, peer, e objc.ID) {
			all := peer.Send(sel("services"))
			if e != 0 || objc.Send[uint64](all, sel("count")) == 0 {
				air.failed(peer, "Hop is not open there, "+nsError(e))
				return
			}
			peer.Send(sel("discoverCharacteristics:forService:"), list(uuid(blueDoor)), all.Send(sel("objectAtIndex:"), uint64(0)))
		}},
		{Cmd: sel("peripheral:didDiscoverCharacteristicsForService:error:"), Fn: func(_ objc.ID, _ objc.SEL, peer, service, e objc.ID) {
			all := service.Send(sel("characteristics"))
			if e != 0 || objc.Send[uint64](all, sel("count")) == 0 {
				air.failed(peer, "no channel there, "+nsError(e))
				return
			}
			peer.Send(sel("readValueForCharacteristic:"), all.Send(sel("objectAtIndex:"), uint64(0)))
		}},
		{Cmd: sel("peripheral:didUpdateValueForCharacteristic:error:"), Fn: func(_ objc.ID, _ objc.SEL, peer, note, e objc.ID) {
			b := bytesOf(note.Send(sel("value")))
			if t := air.try; e == 0 && len(b) >= 2 && t != nil && t.peer == peer {
				peer.Send(sel("openL2CAPChannel:"), binary.BigEndian.Uint16(b))
				return
			}
			air.failed(peer, "no number for the channel, "+nsError(e))
		}},
		{Cmd: sel("peripheral:didOpenL2CAPChannel:error:"), Fn: func(_ objc.ID, _ objc.SEL, peer, channel, e objc.ID) {
			if channel == 0 {
				air.failed(peer, "the channel did not open, "+nsError(e))
				return
			}
			air.opened(peer, channel)
		}},
		{Cmd: sel("stream:handleEvent:"), Fn: func(_ objc.ID, _ objc.SEL, _ objc.ID, what uint64) {
			if l := air.line; l != nil {
				l.event(what)
			}
		}},
	})
	if err != nil {
		log.Print(err)
		return
	}
	air.delegate = objc.ID(cls).Send(sel("new"))
	go blueHelper(func() *Config { return ui.cfg }, openBlue)
}

func uuid(s string) objc.ID { return class("CBUUID").Send(sel("UUIDWithString:"), str(s)) }

func list(x objc.ID) objc.ID { return class("NSArray").Send(sel("arrayWithObject:"), x) }

func bytesOf(d objc.ID) []byte {
	if d == 0 {
		return nil
	}
	n := objc.Send[uint64](d, sel("length"))
	p := objc.Send[unsafe.Pointer](d, sel("bytes"))
	if n == 0 || p == nil {
		return nil
	}
	return append([]byte(nil), unsafe.Slice((*byte)(p), n)...)
}

// openBlue finds the phone and returns the open channel. It keeps looking until ctx ends.
func openBlue(ctx context.Context, j blueJob, listen *atomic.Bool, tell func(blueNews)) (io.ReadWriteCloser, error) {
	mine, _ := hex.DecodeString(j.ID[:min(4, len(j.ID))])
	t := &blueTry{id: mine, fresh: j.New, listen: listen, tell: tell, done: make(chan error, 1), begun: time.Now()}
	ui.main(func() {
		air.try = t
		if air.manager == 0 { // from here on macOS may ask whether Hop may use Bluetooth
			if objc.Send[int](class("CBCentralManager"), sel("authorization")) == 0 {
				t.tell(blueNews{State: "ask"})
				ui.show()
			}
			air.manager = class("CBCentralManager").Send(sel("alloc")).Send(sel("initWithDelegate:queue:"), air.delegate, objc.ID(0))
		}
		air.search()
	})
	slow := time.NewTicker(12 * time.Second)
	defer slow.Stop()
	for {
		select {
		case err := <-t.done:
			if err != nil {
				return nil, err
			}
			return t.line, nil
		case <-slow.C: // a connection that hangs is given up, a search goes on
			ui.main(func() {
				if air.try != t {
					return
				}
				if t.peer != 0 {
					air.failed(t.peer, "no answer from the phone")
				} else if objc.Send[int](air.manager, sel("state")) == 5 {
					t.tell(blueNews{State: "look", Long: true})
				}
			})
		case <-ctx.Done():
			ui.main(func() {
				if air.try == t {
					air.try = nil
					air.quiet()
					air.letGo(t.peer)
				}
				if t.line != nil {
					t.line.fail(io.ErrClosedPipe)
				}
			})
			return nil, ctx.Err()
		}
	}
}

func (a *blueRadio) quiet() {
	if objc.Send[int](a.manager, sel("state")) == 5 {
		a.manager.Send(sel("stopScan"))
	}
}

// search looks for the phone, or tells what is in the way.
func (a *blueRadio) search() {
	t := a.try
	if t == nil || t.peer != 0 {
		return
	}
	switch objc.Send[int](a.manager, sel("state")) {
	case 2:
		t.tell(blueNews{State: "look", Err: "This Mac has no Bluetooth that Hop can use."})
	case 3:
		if objc.Send[int](class("CBCentralManager"), sel("authorization")) != 0 {
			t.tell(blueNews{State: "look", Err: "macOS keeps Bluetooth from Hop. Allow Hop under Bluetooth in Privacy & Security.", Fix: "privacy"})
		}
	case 4:
		t.tell(blueNews{State: "look", Err: "Bluetooth is off on this Mac. Turn it on to use it.", Fix: "bluetooth"})
	case 5:
		if time.Since(t.begun) < 10*time.Second {
			t.tell(blueNews{State: "look"})
		}
		// The announcement comes in two parts, so ask to hear of the same phone more than once.
		yes := class("NSNumber").Send(sel("numberWithBool:"), true)
		a.manager.Send(sel("scanForPeripheralsWithServices:options:"), list(uuid(blueService)), class("NSDictionary").Send(sel("dictionaryWithObject:forKey:"), yes, a.anyRepeat))
	}
}

// found is a phone with Hop. Its note says where the channel is, whether its owner asks for this Mac, and which Mac it knows.
func (a *blueRadio) found(peer, data objc.ID) {
	t := a.try
	if t == nil || t.peer != 0 {
		return
	}
	var b []byte
	if d := data.Send(sel("objectForKey:"), a.serviceData); d != 0 {
		b = bytesOf(d.Send(sel("objectForKey:"), uuid(blueService)))
	}
	if len(b) < 3 {
		if t.listen.Load() || time.Since(t.begun) < 4*time.Second {
			return // the other part may still come
		}
		b = []byte{0, 0, 0}
	}
	if len(b) >= 5 && len(t.id) == 2 && (b[3] != t.id[0] || b[4] != t.id[1]) {
		if b[3] != 0 || b[4] != 0 || t.listen.Load() && !t.fresh {
			return // it belongs to another Mac, or to none, and this one has its phone
		}
	}
	if t.listen.Load() && b[2]&1 == 0 {
		return
	}
	t.tell(blueNews{State: "join", Asked: b[2]&1 != 0})
	t.psm, t.peer = binary.BigEndian.Uint16(b), peer.Send(sel("retain"))
	a.quiet()
	peer.Send(sel("setDelegate:"), a.delegate)
	a.manager.Send(sel("connectPeripheral:options:"), peer, objc.ID(0))
}

func (a *blueRadio) letGo(peer objc.ID) {
	if peer == 0 {
		return
	}
	if objc.Send[int](a.manager, sel("state")) == 5 {
		a.manager.Send(sel("cancelPeripheralConnection:"), peer)
	}
	peer.Send(sel("setDelegate:"), objc.ID(0))
	peer.Send(sel("autorelease"))
}

// failed ends a try. The next one starts from the beginning a moment later.
func (a *blueRadio) failed(peer objc.ID, why string) {
	t := a.try
	if t == nil || t.peer == 0 || t.peer != peer {
		return
	}
	a.try = nil
	a.letGo(peer)
	t.done <- errors.New(why)
}

func (a *blueRadio) opened(peer, channel objc.ID) {
	t := a.try
	if t == nil || t.peer != peer {
		return
	}
	l := &blueLine{peer: peer, channel: channel.Send(sel("retain"))}
	l.turn = sync.NewCond(&l.mu)
	l.in, l.out = channel.Send(sel("inputStream")), channel.Send(sel("outputStream"))
	a.try, a.line, t.line = nil, l, l
	loop := class("NSRunLoop").Send(sel("mainRunLoop"))
	for _, s := range []objc.ID{l.in, l.out} {
		s.Send(sel("setDelegate:"), a.delegate)
		s.Send(sel("scheduleInRunLoop:forMode:"), loop, a.always)
		s.Send(sel("open"))
	}
	t.done <- nil
}

// blueLine is the open channel as a normal connection. CoreBluetooth's streams stay on the first thread, and the
// tunnel reads and writes from its own.
type blueLine struct {
	peer, channel, in, out objc.ID

	mu       sync.Mutex
	turn     *sync.Cond
	got, has []byte // came in, and still has to go out
	err      error
	over     bool // the streams are closed
}

func (l *blueLine) event(what uint64) {
	switch what {
	case 2: // bytes are here
		var b [8 << 10]byte
		for objc.Send[bool](l.in, sel("hasBytesAvailable")) {
			n := objc.Send[int](l.in, sel("read:maxLength:"), &b[0], uint64(len(b)))
			if n <= 0 {
				l.fail(io.EOF)
				return
			}
			l.mu.Lock()
			l.got = append(l.got, b[:n]...)
			l.turn.Broadcast()
			l.mu.Unlock()
		}
	case 4:
		l.pump()
	case 8:
		l.fail(errors.New("the channel broke, " + nsError(l.in.Send(sel("streamError"))) + ", " + nsError(l.out.Send(sel("streamError")))))
	case 16:
		l.fail(io.EOF)
	}
}

// pump sends as much as the channel takes now.
func (l *blueLine) pump() {
	l.mu.Lock()
	defer l.mu.Unlock()
	for l.err == nil && len(l.has) > 0 && objc.Send[bool](l.out, sel("hasSpaceAvailable")) {
		n := objc.Send[int](l.out, sel("write:maxLength:"), &l.has[0], uint64(len(l.has)))
		if n <= 0 {
			break
		}
		l.has = l.has[n:]
		l.turn.Broadcast()
	}
}

func (l *blueLine) Read(b []byte) (int, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	for len(l.got) == 0 && l.err == nil {
		l.turn.Wait()
	}
	if len(l.got) == 0 {
		return 0, l.err
	}
	n := copy(b, l.got)
	l.got = l.got[n:]
	return n, nil
}

// Write lets only a little wait, so that everything takes its turn on a slow channel.
func (l *blueLine) Write(b []byte) (int, error) {
	l.mu.Lock()
	for len(l.has) > 8<<10 && l.err == nil {
		l.turn.Wait()
	}
	if err := l.err; err != nil {
		l.mu.Unlock()
		return 0, err
	}
	l.has = append(l.has, b...)
	l.mu.Unlock()
	ui.main(l.pump)
	return len(b), nil
}

func (l *blueLine) Close() error {
	l.fail(io.ErrClosedPipe)
	return nil
}

// fail ends the channel, from any thread.
func (l *blueLine) fail(err error) {
	l.mu.Lock()
	if l.err == nil {
		l.err = err
	}
	l.turn.Broadcast()
	l.mu.Unlock()
	ui.main(func() {
		if l.over {
			return
		}
		l.over = true
		if air.line == l {
			air.line = nil
		}
		loop := class("NSRunLoop").Send(sel("mainRunLoop"))
		for _, s := range []objc.ID{l.in, l.out} {
			s.Send(sel("setDelegate:"), objc.ID(0))
			s.Send(sel("close"))
			s.Send(sel("removeFromRunLoop:forMode:"), loop, air.always)
		}
		air.letGo(l.peer)
		l.channel.Send(sel("autorelease"))
	})
}
