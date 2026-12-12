package warp

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

func poolFixture(at time.Time, n int) []byte {
	nodes := make([]poolNode, 0, n)
	for i := 0; i < n; i++ {
		ip := fmt.Sprintf("203.0.113.%d", i+1)
		nodes = append(nodes, poolNode{
			HostName:     fmt.Sprintf("vpn%d.example", i),
			IP:           ip,
			Port:         1194,
			Proto:        "udp",
			CountryLong:  "Japan",
			CountryShort: "JP",
			Speed:        1000000,
			PingMS:       30,
			Sessions:     5,
			Operator:     "op",
			Class:        "residential",
			Profile:      fmt.Sprintf("client\ndev tun\nproto udp\nremote %s 1194\n<ca>\n-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n</ca>\n", ip),
		})
	}
	raw, _ := json.Marshal(poolFile{At: at, Nodes: nodes})
	return raw
}

func TestParseVPNGatePool(t *testing.T) {
	nodes, at, err := ParseVPNGatePool(poolFixture(time.Now(), 25), 12345)
	if err != nil {
		t.Fatalf("parse: %v", err)
	}
	if len(nodes) != 25 {
		t.Fatalf("want 25 nodes, got %d", len(nodes))
	}
	n := nodes[0]
	if n.ID != "jp-203.0.113.1-1194" || n.Source != "cloud-pool" || n.Class != "residential" || n.ClassSource != "cloud" {
		t.Fatalf("unexpected mapping: %+v", n)
	}
	if n.Config == "" || n.SeenAt != 12345 {
		t.Fatalf("config/seenAt lost: %+v", n)
	}
	if at.IsZero() {
		t.Fatal("snapshot time lost")
	}
}

func TestParseVPNGatePoolDropsBadRows(t *testing.T) {
	raw, _ := json.Marshal(poolFile{At: time.Now(), Nodes: []poolNode{
		{IP: "203.0.113.9", Port: 443, Proto: "tcp", CountryShort: "US", Profile: "client\ndev tun\nproto tcp-client\nremote 203.0.113.9 443\n<ca>\n-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n</ca>\n"},
		{IP: "", Port: 443, Profile: "client\n"},                 // 没 IP
		{IP: "203.0.113.10", Port: 0, Profile: "client\n"},       // 没端口
		{IP: "203.0.113.11", Port: 1194, Profile: "  "},          // 没配置
		{IP: "203.0.113.12", Port: 1194, Profile: "not a config"}, // 配置无 remote，仍可解析则保留
	}})
	nodes, _, err := ParseVPNGatePool(raw, 1)
	if err != nil {
		t.Fatalf("parse: %v", err)
	}
	for _, n := range nodes {
		if n.IP == "" || n.Port <= 0 || n.Config == "" {
			t.Fatalf("bad row kept: %+v", n)
		}
	}
	if len(nodes) == 0 || nodes[0].Proto != "tcp" {
		t.Fatalf("tcp-client should normalize to tcp: %+v", nodes)
	}
}

func TestFetchVPNGateCloudPoolFreshAndStale(t *testing.T) {
	old := vpnGatePoolURLs
	defer func() { vpnGatePoolURLs = old }()

	fresh := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Write(poolFixture(time.Now(), 30))
	}))
	defer fresh.Close()
	vpnGatePoolURLs = []string{fresh.URL}
	nodes, _, err := FetchVPNGateCloudPool(context.Background(), &http.Client{})
	if err != nil || len(nodes) != 30 {
		t.Fatalf("fresh pool: nodes=%d err=%v", len(nodes), err)
	}

	stale := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Write(poolFixture(time.Now().Add(-13*time.Hour), 30))
	}))
	defer stale.Close()
	vpnGatePoolURLs = []string{stale.URL}
	if _, _, err := FetchVPNGateCloudPool(context.Background(), &http.Client{}); err == nil {
		t.Fatal("stale snapshot must be rejected")
	}

	thin := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Write(poolFixture(time.Now(), 5))
	}))
	defer thin.Close()
	vpnGatePoolURLs = []string{thin.URL}
	if _, _, err := FetchVPNGateCloudPool(context.Background(), &http.Client{}); err == nil {
		t.Fatal("thin snapshot must be rejected")
	}
}
