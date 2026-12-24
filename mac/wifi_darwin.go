package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"log"
	"net/http"
	"runtime"
	"time"

	"github.com/ebitengine/purego"
	"github.com/ebitengine/purego/objc"
)

// Hop's window joins the phone's network for the background copy, through macOS's CoreWLAN.
//
// It has to be the window: macOS shows the names of networks only to an app that a person allowed to use Location
// Services, and it asks that person only for an app they can see. Hop never reads where the Mac is.

var places objc.ID // the CLLocationManager that asks

func loadWifi() {
	for _, f := range []string{"CoreWLAN", "CoreLocation"} {
		if _, err := purego.Dlopen("/System/Library/Frameworks/"+f+".framework/"+f, purego.RTLD_NOW|purego.RTLD_GLOBAL); err != nil {
			log.Print(err)
			return
		}
	}
	places = class("CLLocationManager").Send(sel("new"))
	go ui.wifiJobs()
}

// wifiJobs asks the background copy for work, for as long as the window's process lives.
func (u *window) wifiJobs() {
	for {
		j, err := u.wifiJob()
		if err != nil { // it is not running just now
			time.Sleep(3 * time.Second)
			continue
		}
		if j.ID != "" {
			u.wifiAnswer(u.joinWifi(j))
		}
	}
}

func (u *window) wifiURL() (string, string) {
	c := u.cfg
	return fmt.Sprintf("http://127.0.0.1:%d/api/wifi", c.Port), "hop_mac=" + c.Admin
}

func (u *window) wifiJob() (j wifiJob, err error) {
	url, cookie := u.wifiURL()
	r, err := call(fmt.Sprintf("%s?band=%d", url, band()), cookie, "GET", nil)
	if err != nil {
		return
	}
	defer r.Body.Close()
	if r.StatusCode == http.StatusNoContent {
		return
	}
	if r.StatusCode != 200 {
		return j, fmt.Errorf("wifi: %s", r.Status)
	}
	return j, json.NewDecoder(r.Body).Decode(&j)
}

func (u *window) wifiAnswer(a wifiAnswer) {
	b, _ := json.Marshal(a)
	url, cookie := u.wifiURL()
	if r, err := call(url, cookie, "POST", bytes.NewReader(b)); err == nil {
		r.Body.Close()
	}
}

// band tells what the Mac's Wi-Fi is on, in GHz. macOS lets every app know that.
func band() int {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	pool := class("NSAutoreleasePool").Send(sel("new"))
	defer pool.Send(sel("drain"))
	c := class("CWWiFiClient").Send(sel("sharedWiFiClient")).Send(sel("interface")).Send(sel("wlanChannel"))
	if c == 0 {
		return 0
	}
	return map[int]int{1: 2, 2: 5, 3: 6}[objc.Send[int](c, sel("channelBand"))]
}

func access() int { return int(objc.Send[int32](places, sel("authorizationStatus"))) }

func (u *window) joinWifi(j wifiJob) (a wifiAnswer) {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	pool := class("NSAutoreleasePool").Send(sel("new"))
	defer pool.Send(sel("drain"))

	a.ID, a.Access = j.ID, access()
	if j.Ask && a.Access == 0 {
		u.wifiAnswer(wifiAnswer{ID: j.ID, Asking: true})
		u.delegate.Send(sel("performSelectorOnMainThread:withObject:waitUntilDone:"), sel("hopAskPlace:"), objc.ID(0), false)
		for i := 0; i < 200 && a.Access == 0; i++ {
			time.Sleep(500 * time.Millisecond)
			a.Access = access()
		}
	}
	port := class("CWWiFiClient").Send(sel("sharedWiFiClient")).Send(sel("interface"))
	if port == 0 {
		a.Note = "macOS shows no Wi-Fi"
		return
	}
	if !objc.Send[bool](port, sel("powerOn")) {
		a.Note = "the Wi-Fi of this Mac is switched off"
		return
	}
	// Asking for the name finds a network that keeps quiet, looking at everything finds one that misses the question.
	failed := new(objc.ID)
	name := objc.ID(0)
	if u.looks++; u.looks%2 == 1 {
		name = str(j.Name)
	}
	found := port.Send(sel("scanForNetworksWithName:error:"), name, failed)
	if *failed != 0 {
		a.Note = "looking failed, " + nsError(*failed)
		return
	}
	// The strongest one, should there be more. Without the permission they have no names.
	all := found.Send(sel("allObjects"))
	n := objc.Send[uint64](all, sel("count"))
	var best objc.ID
	level := -1000
	fast, nameless := 0, 0
	for i := range n {
		w := all.Send(sel("objectAtIndex:"), i)
		if c := w.Send(sel("wlanChannel")); c != 0 && objc.Send[int](c, sel("channelBand")) > 1 {
			fast++
		}
		ssid := goStr(w.Send(sel("ssid")))
		if ssid == "" {
			nameless++
		}
		if ssid != j.Name {
			continue
		}
		if l := objc.Send[int](w, sel("rssiValue")); l > level {
			best, level = w, l
		}
	}
	if best == 0 {
		if a.Seen = name != 0 && n > 0 && a.Access < 3; a.Seen {
			a.Note = fmt.Sprintf("something is there, but macOS hides its name (permission %d)", a.Access)
		} else {
			a.Note = fmt.Sprintf("not in sight (permission %d)", a.Access)
			if name == 0 {
				u.sight = fmt.Sprintf(", among %d networks, %d of them fast and %d without a name", n, fast, nameless)
			}
			a.Note += u.sight
		}
		return
	}
	a.Seen = true
	a.Note = fmt.Sprintf("seen on channel %d at %d dBm", objc.Send[int](best.Send(sel("wlanChannel")), sel("channelNumber")), level)
	*failed = 0
	if a.OK = objc.Send[bool](port, sel("associateToNetwork:password:error:"), best, str(j.Pass), failed); a.OK {
		a.Note += ", joined"
	} else {
		a.Note += ", joining failed, " + nsError(*failed)
	}
	return
}

func nsError(e objc.ID) string {
	if e == 0 {
		return "no reason given"
	}
	return fmt.Sprintf("%s %d, %s", goStr(e.Send(sel("domain"))), objc.Send[int](e, sel("code")), goStr(e.Send(sel("localizedDescription"))))
}

// askPlace shows macOS's question. It runs on the first thread, with the window in front.
func (u *window) askPlace() {
	u.show()
	places.Send(sel("requestWhenInUseAuthorization"))
}
