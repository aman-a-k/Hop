package main

import (
	"context"
	"encoding/json"
	"fmt"
	"log"
	"net/http"
	"os/exec"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
)

type wifiInfo struct {
	mhz, dbm, mbps int
}

func (w wifiInfo) String() string {
	band := "2.4 GHz"
	if w.mhz > 5900 {
		band = "6 GHz"
	} else if w.mhz > 4000 {
		band = "5 GHz"
	}
	if w.dbm == 0 {
		return "direct link on " + band
	}
	signal := "strong"
	if w.dbm < -75 {
		signal = "weak"
	} else if w.dbm < -65 {
		signal = "fair"
	}
	return fmt.Sprintf("%s, %s signal (%d dBm), %d Mbps link", band, signal, w.dbm, w.mbps)
}

// bandOf reads the band in GHz from what the phone tells about its Wi-Fi. Zero means that it is on none.
func bandOf(phone string) int {
	mhz, _, _ := strings.Cut(phone, ",")
	switch n, _ := strconv.Atoi(mhz); {
	case n > 5900:
		return 6
	case n > 4000:
		return 5
	case n > 0:
		return 2
	}
	return 0
}

// check answers "why is this slow?" with what each side sees of the Wi-Fi and how long the phone takes to answer.
func (h *Hub) check(w http.ResponseWriter, r *http.Request) {
	h.mu.Lock()
	ip, phone, how, theirs, radio, via := h.phoneIP, h.phoneWifi, h.direct.log, h.direct.phone, h.blueLog, h.via()
	last := ""
	for i := len(h.batches) - 1; i >= 0 && last == ""; i-- {
		if b := h.batches[i]; b.took > 0 && b.reqs > 0 {
			last = b.report()
			if b.live() {
				last = fmt.Sprintf("so far %s of %s, %d requests on %d connections, stopped %d times, longest %d s",
					human(b.moved()), human(b.Size), b.reqs, len(b.conns), b.stops, int(b.longest.Seconds()))
			}
		}
	}
	h.mu.Unlock()
	ctx, cancel := context.WithTimeout(r.Context(), 12*time.Second)
	defer cancel()
	var mine, delay string
	var wg sync.WaitGroup
	wg.Go(func() {
		out, _ := exec.CommandContext(ctx, "/usr/sbin/system_profiler", "-json", "SPAirPortDataType").Output()
		if i, ok := macWifi(out); ok {
			mine = i.String()
		}
	})
	if ip != "" && ip != blueIP {
		wg.Go(func() {
			out, _ := exec.CommandContext(ctx, "/sbin/ping", "-c", "25", "-i", "0.2", "-W", "1000", ip).Output()
			delay = pingLine(string(out))
		})
	}
	wg.Wait()
	lines := []string{}
	add := func(name, v string) {
		if v != "" {
			lines = append(lines, name+": "+v)
		}
	}
	add("This Mac", mine)
	if f := strings.Split(phone, ","); len(f) == 3 {
		var i wifiInfo
		i.mhz, _ = strconv.Atoi(f[0])
		i.dbm, _ = strconv.Atoi(f[1])
		i.mbps, _ = strconv.Atoi(f[2])
		if i.mhz > 0 {
			add("Your phone", i.String())
		}
	}
	add("Between them", delay)
	add("Connected over", map[string]string{"wifi": "Wi-Fi", "direct": "a direct link", "blue": "Bluetooth"}[via])
	add("Latest from your phone", last)
	add("Latest direct link", how)
	add("The phone’s side of it", theirs)
	add("Latest Bluetooth trouble", radio)
	if len(lines) == 0 {
		lines = append(lines, "Connect your phone first, then check again.")
	}
	log.Print("check: ", strings.Join(lines, " | "))
	writeJSON(w, lines)
}

// macWifi finds the network this Mac is on in what system_profiler prints.
func macWifi(b []byte) (i wifiInfo, ok bool) {
	var p struct {
		All []struct {
			Ifs []struct {
				Now struct {
					Channel string  `json:"spairport_network_channel"`
					Rate    float64 `json:"spairport_network_rate"`
					Signal  string  `json:"spairport_signal_noise"`
				} `json:"spairport_current_network_information"`
			} `json:"spairport_airport_interfaces"`
		} `json:"SPAirPortDataType"`
	}
	if json.Unmarshal(b, &p) != nil {
		return
	}
	for _, a := range p.All {
		for _, f := range a.Ifs {
			if f.Now.Channel == "" {
				continue
			}
			i.mhz = 2400
			if strings.Contains(f.Now.Channel, "5GHz") {
				i.mhz = 5000
			} else if strings.Contains(f.Now.Channel, "6GHz") {
				i.mhz = 6000
			}
			i.mbps = int(f.Now.Rate)
			_, _ = fmt.Sscanf(f.Now.Signal, "%d", &i.dbm)
			return i, true
		}
	}
	return
}

var pingLoss, pingTimes = regexp.MustCompile(`([\d.]+)% packet loss`), regexp.MustCompile(`= ([\d.]+)/([\d.]+)/([\d.]+)/`)

func pingLine(s string) string {
	l, t := pingLoss.FindStringSubmatch(s), pingTimes.FindStringSubmatch(s)
	if l == nil {
		return ""
	}
	if t == nil {
		return "the phone does not answer pings"
	}
	n := func(x string) int { f, _ := strconv.ParseFloat(x, 64); return int(f + 0.5) }
	return fmt.Sprintf("%d ms on average, %d ms at worst, %d%% lost", n(t[2]), n(t[3]), n(l[1]))
}
