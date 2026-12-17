package main

import (
	"fmt"
	"net"
	"strings"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/types/key"
	"testing"
)

func TestParseInterfacesSpec(t *testing.T) {
	spec := "wlan0|30|1500|1|0|1|0|1|192.168.1.50/24,fe80::1234/64\n" +
		"lo|1|65536|1|1|0|0|0|127.0.0.1/8\n"

	ifaces := parseInterfacesSpec(spec)
	if len(ifaces) != 2 {
		t.Fatalf("expected 2 interfaces, got %d", len(ifaces))
	}

	wlan := ifaces[0]
	if wlan.Name != "wlan0" || wlan.Index != 30 || wlan.MTU != 1500 {
		t.Fatalf("unexpected wlan0 metadata: %+v", wlan.Interface)
	}
	if wlan.Flags&net.FlagUp == 0 || wlan.Flags&net.FlagLoopback != 0 {
		t.Fatalf("unexpected wlan0 flags: %v", wlan.Flags)
	}
	addrs, err := wlan.Addrs()
	if err != nil || len(addrs) != 2 {
		t.Fatalf("expected 2 addrs on wlan0, got %v (err=%v)", addrs, err)
	}

	lo := ifaces[1]
	if lo.Name != "lo" || lo.Flags&net.FlagLoopback == 0 {
		t.Fatalf("unexpected lo interface: %+v", lo.Interface)
	}
}

func TestEventsKeepTheNewestInOrder(t *testing.T) {
	eventsMu.Lock()
	events = nil
	eventsMu.Unlock()
	for i := 0; i < eventKeep+5; i++ {
		event("e%d", i)
	}
	got := eventsCopy()
	if len(got) != eventKeep {
		t.Fatalf("kept %d, want %d", len(got), eventKeep)
	}
	if got[0].What != "e5" || got[len(got)-1].What != "e204" {
		t.Fatalf("kept %q .. %q", got[0].What, got[len(got)-1].What)
	}
	for i := 1; i < len(got); i++ {
		if got[i].T < got[i-1].T {
			t.Fatalf("out of order at %d", i)
		}
	}
}

func TestTheLogKeepsItsLastLines(t *testing.T) {
	logMu.Lock()
	logRing = nil
	logMu.Unlock()
	for i := 0; i < logKeep+3; i++ {
		keepLog(fmt.Sprintf("line %d", i))
	}
	lines := strings.Split(logTail(), "\n")
	if len(lines) != logKeep || !strings.HasSuffix(lines[0], " line 3") || !strings.HasSuffix(lines[len(lines)-1], fmt.Sprintf(" line %d", logKeep+2)) {
		t.Fatalf("%d lines, first %q, last %q", len(lines), lines[0], lines[len(lines)-1])
	}
}

func TestAPathIsDirectPeerRelayOrDERP(t *testing.T) {
	cases := []struct {
		cur, relay, relayName, derp, want string
	}{
		{"192.0.2.7:41641", "", "", "sin", "direct"},
		{"", "198.51.100.9:40000:vni:12", "bj-relay", "nue", "peer relay bj-relay"},
		{"", "198.51.100.9:40000:vni:12", "", "nue", "peer relay"},
		{"", "", "", "sin", "DERP sin"},
		{"", "", "", "", "unknown"},
	}
	for _, c := range cases {
		if got := describePath(c.cur, c.relay, c.relayName, c.derp); got != c.want {
			t.Errorf("describePath(%q, %q, %q, %q) = %q, want %q", c.cur, c.relay, c.relayName, c.derp, got, c.want)
		}
	}
}

func TestARelayIsNamedByItsAddress(t *testing.T) {
	st := &ipnstate.Status{Peer: map[key.NodePublic]*ipnstate.PeerStatus{
		key.NewNode().Public(): {HostName: "seoul-relay", Addrs: []string{"203.0.113.5:41641"}},
		key.NewNode().Public(): {HostName: "bj-relay", Addrs: []string{"198.51.100.9:41641", "[2001:db8::9]:41641"}},
	}}
	for in, want := range map[string]string{
		"198.51.100.9:40000:vni:12": "bj-relay",
		"[2001:db8::9]:40000:vni:3": "bj-relay",
		"203.0.113.5:40000:vni:1":   "seoul-relay",
		"192.0.2.1:40000:vni:1":     "",
		"garbage":                   "",
	} {
		if got := relayName(st, in); got != want {
			t.Errorf("relayName(%q) = %q, want %q", in, got, want)
		}
	}
}
