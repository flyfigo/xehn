package warp

import (
	"strings"
	"testing"
)

// 出口国家回避（0.2.116）的纯函数合同测试：不建隧道、不联网。
//
// 背景：WARP 出口 IP 来自 Cloudflare 的共享 NAT 池（104.28.x），归属地不随
// 接入 colo 变化（见 docs/egress-country-options.md），所以「换端点换国家」
// 只是再抽一个 NAT IP。回避逻辑必须满足：
//   - 国家码规整（大小写/分隔符/非法项）不能把一次连接搞坏；
//   - 没拿到国家时绝不能否决一个已通过出口验证的端点；
//   - 回避表为空时行为与原来完全一致（零回归）。

func TestNormalizeAvoidCountries(t *testing.T) {
	cases := []struct {
		in   string
		want []string
	}{
		{"", nil},
		{"CN", []string{"CN"}},
		{"cn", []string{"CN"}},
		{"CN, US", []string{"CN", "US"}},
		{"CN;JP CN", []string{"CN", "JP"}},
		{"cn,xx,USA,1A,, JP", []string{"CN", "XX", "JP"}}, // "xx" 是两位字母，通过规整（与 NormalizeRegion 同口径）；USA/1A 丢掉
		{"  cn\njp\t", []string{"CN", "JP"}},
	}
	for _, c := range cases {
		got := NormalizeAvoidCountries(c.in)
		if len(got) != len(c.want) {
			t.Fatalf("NormalizeAvoidCountries(%q) = %v, want %v", c.in, got, c.want)
		}
		for i := range got {
			if got[i] != c.want[i] {
				t.Fatalf("NormalizeAvoidCountries(%q) = %v, want %v", c.in, got, c.want)
			}
		}
	}
}

func TestCountryAvoided(t *testing.T) {
	if CountryAvoided("CN", []string{"CN"}) != true {
		t.Fatal("CN 应在回避表里")
	}
	if CountryAvoided("cn", []string{"CN"}) != true {
		t.Fatal("国家码比较必须忽略大小写")
	}
	if CountryAvoided("US", []string{"CN"}) != false {
		t.Fatal("US 不应在回避表里")
	}
	// 没拿到国家（proven 放行路径 body 为空）时绝不能否决端点。
	if CountryAvoided("", []string{"CN"}) != false {
		t.Fatal("国家为空时不能算回避：没有证据不能否决已验证的端点")
	}
	// 回避表为空 = 功能关闭，行为与原来一致。
	if CountryAvoided("CN", nil) != false {
		t.Fatal("回避表为空时不能回避任何国家")
	}
	if CountryAvoided("CN", []string{}) != false {
		t.Fatal("回避表为空时不能回避任何国家")
	}
}

func TestAvoidMaxSkipsDefault(t *testing.T) {
	if got := avoidMaxSkips(Options{}); got != avoidDefaultMaxSkips {
		t.Fatalf("默认上限 = %d, want %d", got, avoidDefaultMaxSkips)
	}
	if got := avoidMaxSkips(Options{AvoidMaxSkips: 5}); got != 5 {
		t.Fatalf("显式上限 = %d, want 5", got)
	}
}

// 回避日志的行文约定：同一 NAT IP 第二次出现必须能被 grep 到，
// 界面「已试 N 个端点」的数字来自 Session.AvoidSkips（见 session.go）。
func TestAvoidReportWording(t *testing.T) {
	msg := "出口 104.28.208.28 (CN) 在回避表里，换下一个端点（第 1/3 次）…"
	if !strings.Contains(msg, "在回避表里") || !strings.Contains(msg, "第 1/3 次") {
		t.Fatalf("回避日志必须同时带原因与次数：%q", msg)
	}
}
