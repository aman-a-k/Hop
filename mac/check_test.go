package main

import "testing"

func TestReadings(t *testing.T) {
	i, ok := macWifi([]byte(`{"SPAirPortDataType":[{"spairport_airport_interfaces":[{"_name":"awdl0"},{"_name":"en0","spairport_current_network_information":{"spairport_network_channel":"36 (5GHz, 80MHz)","spairport_network_rate":866,"spairport_signal_noise":"-52 dBm / -92 dBm"}}]}]}`))
	if want := "5 GHz, strong signal (-52 dBm), 866 Mbps link"; !ok || i.String() != want {
		t.Errorf("got %q", i)
	}
	got := pingLine("25 packets transmitted, 24 packets received, 4.0% packet loss\nround-trip min/avg/max/stddev = 3.012/48.700/310.400/61.2 ms")
	if want := "49 ms on average, 310 ms at worst, 4% lost"; got != want {
		t.Errorf("got %q", got)
	}
}
