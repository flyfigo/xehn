package subout

import (
	"strings"
	"testing"
)

func testProxies() []map[string]any {
	return []map[string]any{
		{"name": "🇯🇵 日本东京 01", "type": "ss", "server": "203.0.113.1", "port": 8388, "__subname": "机场A"},
		{"name": "🇯🇵 日本大阪 02", "type": "ss", "server": "203.0.113.2", "port": 8388, "__subname": "机场A"},
		{"name": "🇺🇸 美国洛杉矶 01", "type": "ss", "server": "203.0.113.3", "port": 8388, "__subname": "机场B"},
		{"name": "HK 香港 01", "type": "ss", "server": "203.0.113.4", "port": 8388, "__subname": "机场B"},
	}
}

func buildWithGroups(t *testing.T, groups []RouteGroupSpec) (string, []string) {
	t.Helper()
	var dropped []string
	yamlText, err := BuildConfig(Options{
		TUNFD:          0,
		MixedPort:      17890,
		DNSPort:        17891,
		APIPort:        17892,
		Proxies:        testProxies(),
		Group:          "订阅出口",
		RulePolicy:     "global",
		RouteGroups:    groups,
		OnDroppedRules: func(d []string) { dropped = d },
	})
	if err != nil {
		t.Fatalf("BuildConfig: %v", err)
	}
	return yamlText, dropped
}

func TestRouteGroupsRender(t *testing.T) {
	yamlText, dropped := buildWithGroups(t, []RouteGroupSpec{
		{ID: "g-ai", Name: "AI", Kind: "proxy", Strategy: "fastest",
			TestSites: []string{"https://api.openai.com/v1/models"},
			Exclude:   []string{"HK 香港 01"},
			Rules:     []GroupRule{{Type: "domain-suffix", Target: "openai.com"}, {Type: "domain-suffix", Target: "anthropic.com"}}},
		{ID: "g-stream", Name: "流媒体", Kind: "proxy", Strategy: "fallback",
			Order: []string{"🇺🇸 美国洛杉矶 01", "🇯🇵 日本东京 01"},
			Rules: []GroupRule{{Type: "domain-suffix", Target: "youtube.com"}}},
		{ID: "g-direct", Name: "直连", Kind: "direct", Strategy: "direct"},
		{ID: "g-block", Name: "拦截", Kind: "block", Strategy: "direct",
			Rules: []GroupRule{{Type: "domain-suffix", Target: "ads.example.com"}}},
		{ID: "g-other", Name: "其他", Kind: "other", Strategy: "fastest"},
	})
	for _, want := range []string{
		"name: AI", "type: url-test", "url: https://api.openai.com/v1/models",
		"name: 流媒体", "type: fallback",
		"DOMAIN-SUFFIX,openai.com,AI",
		"DOMAIN-SUFFIX,youtube.com,流媒体",
		"DOMAIN-SUFFIX,ads.example.com,REJECT",
		"DOMAIN-SUFFIX,cn,DIRECT",
		"MATCH,其他",
	} {
		if !strings.Contains(yamlText, want) {
			t.Errorf("missing %q in config:\n%s", want, yamlText)
		}
	}
	if len(dropped) != 0 {
		t.Errorf("unexpected dropped: %v", dropped)
	}
	// AI 组排除香港节点：url-test 成员里不应有它（主组里有，所以只查 AI 段）
	aiSeg := yamlText[strings.Index(yamlText, "name: AI"):]
	aiSeg = aiSeg[:strings.Index(aiSeg, "name: 流媒体")]
	if strings.Contains(aiSeg, "HK 香港 01") {
		t.Errorf("excluded node in AI group:\n%s", aiSeg)
	}
}

func TestRouteGroupExitLockAndScope(t *testing.T) {
	yamlText, dropped := buildWithGroups(t, []RouteGroupSpec{
		{ID: "g-ai", Name: "AI", Kind: "proxy", Strategy: "fastest", ExitLock: true,
			Regions: []string{"SG"}, // 没有新加坡节点
			Rules:   []GroupRule{{Type: "domain-suffix", Target: "openai.com"}}},
		{ID: "g-dev", Name: "Dev", Kind: "proxy", Strategy: "fastest",
			Regions: []string{"ZZ"},
			Rules:   []GroupRule{{Type: "domain-suffix", Target: "github.com"}}},
		{ID: "g-other", Name: "其他", Kind: "other", Strategy: "fixed"},
	})
	// 出口锁定 + 无候选 = REJECT，绝不直连
	if !strings.Contains(yamlText, "DOMAIN-SUFFIX,openai.com,REJECT") {
		t.Errorf("exit-lock group should REJECT:\n%s", yamlText)
	}
	// 未锁定 + 无候选 = 回落其他组，并报告
	if !strings.Contains(yamlText, "DOMAIN-SUFFIX,github.com,其他") {
		t.Errorf("unlocked empty group should fall back to other:\n%s", yamlText)
	}
	if len(dropped) == 0 {
		t.Error("empty-scope fallback must be reported, not silent")
	}
}

func TestRouteGroupFixedAndGeoDropped(t *testing.T) {
	yamlText, dropped := buildWithGroups(t, []RouteGroupSpec{
		{ID: "g-ai", Name: "AI", Kind: "proxy", Strategy: "fixed",
			FixedNode: "🇯🇵 日本东京 01",
			Rules: []GroupRule{
				{Type: "domain-suffix", Target: "openai.com"},
				{Type: "geoip", Target: "CN"},
			}},
		{ID: "g-other", Name: "其他", Kind: "other", Strategy: "same"},
	})
	if !strings.Contains(yamlText, "DOMAIN-SUFFIX,openai.com,AI") {
		t.Errorf("fixed group rule missing:\n%s", yamlText)
	}
	if strings.Contains(yamlText, "GEOIP") {
		t.Errorf("geoip rule must not render without geodata:\n%s", yamlText)
	}
	if len(dropped) != 1 {
		t.Errorf("geoip drop must be reported once, got %v", dropped)
	}
	// fixed 组只含固定节点
	aiSeg := yamlText[strings.Index(yamlText, "name: AI"):]
	if strings.Contains(aiSeg, "日本大阪") {
		t.Errorf("fixed group must contain only the fixed node:\n%s", aiSeg)
	}
}

func TestGuessNodeCountry(t *testing.T) {
	cases := map[string]string{
		"🇯🇵 日本东京 01": "JP",
		"🇺🇸 US 01":    "US",
		"香港 IPLC":     "HK",
		"Singapore 02": "SG",
		"节点 01":       "",
	}
	for name, want := range cases {
		if got := guessNodeCountry(name); got != want {
			t.Errorf("guessNodeCountry(%q) = %q, want %q", name, got, want)
		}
	}
}

func TestNoRouteGroupsUnchanged(t *testing.T) {
	yamlText, err := BuildConfig(Options{
		TUNFD: 0, MixedPort: 17890, DNSPort: 17891, APIPort: 17892,
		Proxies: testProxies(), Group: "订阅出口", RulePolicy: "global",
	})
	if err != nil {
		t.Fatalf("BuildConfig: %v", err)
	}
	if !strings.Contains(yamlText, "MATCH,订阅出口") {
		t.Errorf("without groups MATCH must stay on main group:\n%s", yamlText)
	}
	if strings.Contains(yamlText, "url-test") {
		t.Errorf("without groups no url-test group expected:\n%s", yamlText)
	}
}

// 0.2.119 回归：分组规则排在 NETWORK,UDP,REJECT 之前时，YouTube/X 的
// QUIC UDP 命中流媒体组被塞给不支持 UDP 的节点黑洞。守卫必须在代理组
// 规则之前、直连规则之后。
func TestUDPGuardBeforeProxyGroupRules(t *testing.T) {
	yamlText, err := BuildConfig(Options{
		TUNFD:      3, // 正式内核才会加 UDP 守卫
		MixedPort:  17890,
		DNSPort:    17891,
		APIPort:    17892,
		Proxies:    testProxies(), // ss 节点无 udp:true，出口不支持 UDP
		Group:      "订阅出口",
		RulePolicy: "bypass-cn",
		RouteGroups: []RouteGroupSpec{
			{ID: "g-stream", Name: "流媒体", Kind: "proxy", Strategy: "fastest",
				Rules: []GroupRule{{Type: "domain-suffix", Target: "youtube.com"}}},
			{ID: "g-direct", Name: "直连", Kind: "direct", Strategy: "direct"},
			{ID: "g-other", Name: "其他", Kind: "other", Strategy: "fastest"},
		},
	})
	if err != nil {
		t.Fatalf("BuildConfig: %v", err)
	}
	guard := strings.Index(yamlText, "NETWORK,UDP,REJECT")
	yt := strings.Index(yamlText, "DOMAIN-SUFFIX,youtube.com")
	cn := strings.Index(yamlText, "DOMAIN-SUFFIX,cn,DIRECT")
	if guard < 0 || yt < 0 || cn < 0 {
		t.Fatalf("missing rule: guard=%d yt=%d cn=%d\n%s", guard, yt, cn, yamlText)
	}
	if !(cn < guard && guard < yt) {
		t.Errorf("rule order wrong: cn=%d guard=%d yt=%d (want cn < guard < yt)", cn, guard, yt)
	}
	if strings.Count(yamlText, "NETWORK,UDP,REJECT") != 1 {
		t.Errorf("UDP guard must appear exactly once:\n%s", yamlText)
	}
}
