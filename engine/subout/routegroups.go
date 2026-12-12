package subout

// 路由分组：借鉴 Bowel 的 route groups（按用途分组、每组独立出口策略）。
//
// 内置 AI / 流媒体 / Dev / 直连 / 拦截 / 其他六组，可自建、可排序；
// 组按顺序匹配，第一个命中的组拿走连接（与 Bowel 一致）。每组策略：
//   fixed    固定节点（死了就断，不偷偷换）
//   fastest  按该组主测速站延迟自动选最快（mihomo url-test）
//   fallback 按用户顺序故障转移（mihomo fallback）
//   same     跟随「其他」组的出口
//   direct   直连
// 出口锁定（exitLock）：组内没有可用候选时 REJECT，绝不回落直连泄漏；
// 未锁定的组候选为空时回落主组，避免把用户流量黑洞掉。
//
// 规则只渲染不需要 geodata 文件的类型（域名/关键词/IP）。GEOIP/GEOSITE
// 需要下载 .dat，缺文件会让整个配置加载失败，所以在这里丢弃并通过
// Options.OnDroppedRules 报告，绝不静默丢弃。内置服务的域名清单由
// Kotlin 侧以 domain-suffix 规则下发，不依赖 GeoSite 数据。

import (
	"encoding/json"
	"fmt"
	"net/netip"
	"strings"
)

// GroupRule 是组内一条匹配规则。
type GroupRule struct {
	Type   string `json:"type"`   // domain-suffix | domain-exact | keyword | ip-cidr
	Target string `json:"target"` // 域名 / 关键词 / CIDR
}

// RouteGroupSpec 是一个路由组的完整定义（Kotlin 下发 JSON）。
type RouteGroupSpec struct {
	ID        string      `json:"id"`
	Name      string      `json:"name"`
	Kind      string      `json:"kind"`     // proxy | direct | block | other
	Strategy  string      `json:"strategy"` // fixed | fastest | fallback | same | direct
	FixedNode string      `json:"fixedNode,omitempty"`
	Order     []string    `json:"order,omitempty"`   // fallback 顺序 / 候选优先序
	Regions   []string    `json:"regions,omitempty"` // 候选范围：国家代码（按节点名推断）
	Sources   []string    `json:"sources,omitempty"` // 候选范围：订阅来源名
	Only      []string    `json:"only,omitempty"`    // 只用这些节点
	Exclude   []string    `json:"exclude,omitempty"` // 排除这些节点（含 Denied 检测结果）
	TestSites []string    `json:"testSites,omitempty"`
	ExitLock  bool        `json:"exitLock,omitempty"`
	Rules     []GroupRule `json:"rules,omitempty"`
}

// ParseRouteGroups 解析 Kotlin 下发的分组 JSON。空串 = 没启用分组。
func ParseRouteGroups(raw string) ([]RouteGroupSpec, error) {
	raw = strings.TrimSpace(raw)
	if raw == "" || raw == "[]" {
		return nil, nil
	}
	var groups []RouteGroupSpec
	if err := json.Unmarshal([]byte(raw), &groups); err != nil {
		return nil, fmt.Errorf("路由分组 JSON 格式错误: %w", err)
	}
	return groups, nil
}

const defaultTestSite = "https://www.gstatic.com/generate_204"

func (g RouteGroupSpec) mainTestSite() string {
	for _, s := range g.TestSites {
		if strings.TrimSpace(s) != "" {
			return strings.TrimSpace(s)
		}
	}
	return defaultTestSite
}

// nodeMeta 是候选节点的范围筛选元数据。
type nodeMeta struct {
	source  string // 订阅来源名（__subname）
	country string // 按节点名推断的国家代码，推不出为空
}

func buildNodeMeta(proxies []map[string]any) map[string]nodeMeta {
	meta := make(map[string]nodeMeta, len(proxies))
	for _, p := range proxies {
		name, _ := p["name"].(string)
		if name == "" {
			continue
		}
		src, _ := p["__subname"].(string)
		meta[name] = nodeMeta{source: src, country: guessNodeCountry(name)}
	}
	return meta
}

// guessNodeCountry 从节点名推断国家代码：国旗 emoji 优先，其次常见
// 中英文国名/代码。推不出返回空——范围筛选时这类节点只在「不限地区」
// 或 Only 名单里出现，不冒充任何地区。
func guessNodeCountry(name string) string {
	runes := []rune(name)
	for i := 0; i+1 < len(runes); i++ {
		a, b := runes[i], runes[i+1]
		if a >= 0x1F1E6 && a <= 0x1F1FF && b >= 0x1F1E6 && b <= 0x1F1FF {
			return string([]byte{byte('A' + a - 0x1F1E6), byte('A' + b - 0x1F1E6)})
		}
	}
	upper := strings.ToUpper(name)
	for _, e := range []struct{ kw, cc string }{
		{"日本", "JP"}, {"JAPAN", "JP"}, {"东京", "JP"}, {"大阪", "JP"},
		{"韩国", "KR"}, {"KOREA", "KR"}, {"首尔", "KR"},
		{"香港", "HK"}, {"HONG KONG", "HK"},
		{"台湾", "TW"}, {"TAIWAN", "TW"}, {"台北", "TW"},
		{"新加坡", "SG"}, {"SINGAPORE", "SG"},
		{"美国", "US"}, {"UNITED STATES", "US"}, {"洛杉矶", "US"}, {"纽约", "US"}, {"硅谷", "US"},
		{"英国", "GB"}, {"UNITED KINGDOM", "GB"}, {"伦敦", "GB"},
		{"德国", "DE"}, {"GERMANY", "DE"}, {"法兰克福", "DE"},
		{"法国", "FR"}, {"FRANCE", "FR"}, {"巴黎", "FR"},
		{"荷兰", "NL"}, {"NETHERLANDS", "NL"}, {"阿姆斯特丹", "NL"},
		{"加拿大", "CA"}, {"CANADA", "CA"},
		{"澳大利亚", "AU"}, {"AUSTRALIA", "AU"}, {"悉尼", "AU"},
		{"印度", "IN"}, {"INDIA", "IN"},
		{"俄罗斯", "RU"}, {"RUSSIA", "RU"},
		{"泰国", "TH"}, {"THAILAND", "TH"}, {"曼谷", "TH"},
		{"越南", "VN"}, {"VIETNAM", "VN"},
		{"马来西亚", "MY"}, {"MALAYSIA", "MY"}, {"吉隆坡", "MY"},
		{"菲律宾", "PH"}, {"PHILIPPINES", "PH"},
		{"印尼", "ID"}, {"INDONESIA", "ID"}, {"雅加达", "ID"},
		{"土耳其", "TR"}, {"TURKEY", "TR"},
		{"巴西", "BR"}, {"BRAZIL", "BR"},
		{"中国", "CN"}, {"CHINA", "CN"},
	} {
		if strings.Contains(upper, strings.ToUpper(e.kw)) {
			return e.cc
		}
	}
	return ""
}

// scopedCandidates 按组的范围（Only/Exclude/Regions/Sources）筛候选，
// 并按 Order 排优先序（Order 里没有的保持原序排后面）。
func (g RouteGroupSpec) scopedCandidates(candidates []string, meta map[string]nodeMeta) []string {
	only := toSet(g.Only)
	exclude := toSet(g.Exclude)
	regions := toSet(upperAll(g.Regions))
	sources := toSet(g.Sources)
	var out []string
	for _, name := range candidates {
		if len(only) > 0 && !only[name] {
			continue
		}
		if exclude[name] {
			continue
		}
		if len(regions) > 0 && !regions[meta[name].country] {
			continue
		}
		if len(sources) > 0 && !sources[meta[name].source] {
			continue
		}
		out = append(out, name)
	}
	if len(g.Order) > 0 {
		rank := make(map[string]int, len(g.Order))
		for i, n := range g.Order {
			rank[n] = i
		}
		// 稳定排序：Order 内的按 Order，未列的保持原相对序排后。
		for i := 1; i < len(out); i++ {
			for j := i; j > 0; j-- {
				ra, oka := rank[out[j-1]]
				rb, okb := rank[out[j]]
				if okb && (!oka || rb < ra) {
					out[j-1], out[j] = out[j], out[j-1]
				} else {
					break
				}
			}
		}
	}
	return out
}

func toSet(items []string) map[string]bool {
	if len(items) == 0 {
		return nil
	}
	s := make(map[string]bool, len(items))
	for _, it := range items {
		if it = strings.TrimSpace(it); it != "" {
			s[it] = true
		}
	}
	return s
}

func upperAll(items []string) []string {
	out := make([]string, len(items))
	for i, it := range items {
		out[i] = strings.ToUpper(strings.TrimSpace(it))
	}
	return out
}

// renderRouteGroups 把分组渲染成 mihomo proxy-groups + 规则行。
// candidates 是可选出口（订阅节点，或出口+备选）；mainGroup 是既有主组名
// （「其他」组没单独策略时 MATCH 落到它）。
//
// 规则分两桶返回：earlyRules（直连/拦截组）与 proxyRules（代理组）。
// 原因（0.2.119 真机回归）：出口不支持 UDP 时靠 NETWORK,UDP,REJECT 让
// QUIC 快速回落 TCP；分组规则若排在这条守卫之前，YouTube/X 的 QUIC
// UDP 会先命中流媒体组、被塞给不支持 UDP 的节点黑洞掉，App 不回落
// 就表现为「打不开」。所以守卫必须插在两桶之间：直连/拦截规则在守卫
// 前（国内 UDP 直连不受影响），代理组规则在守卫后。代价是直连/拦截
// 组对代理组的优先级不再完全按组序——两者域名几乎不重叠，可接受。
func renderRouteGroups(o Options, candidates []string, mainGroup string) (
	groups []map[string]any, earlyRules []string, proxyRules []string, matchDest string, dropped []string,
) {
	matchDest = mainGroup
	if len(o.RouteGroups) == 0 {
		return nil, nil, nil, matchDest, nil
	}
	meta := buildNodeMeta(o.Proxies)

	// 组名不能和节点名/主组/前置组撞名，撞了加后缀，规则里用改后的名字。
	taken := map[string]bool{mainGroup: true, baseGroupName: true, bridgeName: true, warpBaseName: true}
	for _, c := range candidates {
		taken[c] = true
	}
	uniqueName := func(name string) string {
		if name == "" {
			name = "未命名组"
		}
		if !taken[name] {
			taken[name] = true
			return name
		}
		for i := 2; ; i++ {
			cand := fmt.Sprintf("%s·%d", name, i)
			if !taken[cand] {
				taken[cand] = true
				return cand
			}
		}
	}

	// 先算「其他」组的落点，same 策略和 MATCH 都指它。
	otherDest := mainGroup
	for _, g := range o.RouteGroups {
		if g.Kind == "other" {
			otherDest = groupDest(g, candidates, meta, mainGroup, uniqueName, &groups, &dropped)
			matchDest = otherDest
			break
		}
	}

	for _, g := range o.RouteGroups {
		if g.Kind == "other" {
			continue // 其他组没有自己的规则，MATCH 兜底
		}
		dest := groupDest(g, candidates, meta, otherDest, uniqueName, &groups, &dropped)
		bucket := &proxyRules
		if dest == "DIRECT" || dest == "REJECT" {
			bucket = &earlyRules
		}
		for _, r := range g.Rules {
			line, ok := renderGroupRule(r, dest)
			if !ok {
				dropped = append(dropped, fmt.Sprintf("组「%s」规则 %s,%s 无法渲染（需要 geodata 或格式不对），已跳过", g.Name, r.Type, r.Target))
				continue
			}
			*bucket = append(*bucket, line)
		}
		if g.Kind == "direct" {
			// 直连组默认带上中国域名/IP 直连（与 bypass-cn 策略同口径），
			// 这样全局策略下直连组也成立，不依赖 RulePolicy。
			earlyRules = append(earlyRules, "DOMAIN-SUFFIX,cn,DIRECT")
			for _, d := range o.CNDomains {
				if d = strings.ToLower(strings.TrimSpace(d)); d != "" && d != "cn" {
					earlyRules = append(earlyRules, "DOMAIN-SUFFIX,"+d+",DIRECT")
				}
			}
			for _, c := range o.CNCIDRs {
				if p, err := netip.ParsePrefix(strings.TrimSpace(c)); err == nil && p.Addr().Is4() {
					earlyRules = append(earlyRules, "IP-CIDR,"+p.Masked().String()+",DIRECT,no-resolve")
				}
			}
		}
	}
	return groups, earlyRules, proxyRules, matchDest, dropped
}

// groupDest 算一个组的流量落点，必要时渲染它的 proxy-group。
func groupDest(
	g RouteGroupSpec,
	candidates []string,
	meta map[string]nodeMeta,
	otherDest string,
	uniqueName func(string) string,
	groups *[]map[string]any,
	dropped *[]string,
) string {
	switch g.Kind {
	case "direct":
		return "DIRECT"
	case "block":
		return "REJECT"
	}
	switch g.Strategy {
	case "direct":
		return "DIRECT"
	case "same":
		return otherDest
	}
	scoped := g.scopedCandidates(candidates, meta)
	if len(scoped) == 0 {
		if g.ExitLock {
			// 出口锁定：宁可断开也不直连泄漏（Bowel exit lock 语义）。
			return "REJECT"
		}
		*dropped = append(*dropped, fmt.Sprintf("组「%s」范围内没有可用节点，流量回落到「其他」组出口", g.Name))
		return otherDest
	}
	name := uniqueName(g.Name)
	switch g.Strategy {
	case "fastest":
		*groups = append(*groups, map[string]any{
			"name":      name,
			"type":      "url-test",
			"proxies":   scoped,
			"url":       g.mainTestSite(),
			"interval":  600,
			"tolerance": 50,
			"lazy":      true,
		})
	case "fallback":
		*groups = append(*groups, map[string]any{
			"name":     name,
			"type":     "fallback",
			"proxies":  scoped,
			"url":      g.mainTestSite(),
			"interval": 600,
			"lazy":     true,
		})
	default: // fixed
		members := scoped
		if g.FixedNode != "" {
			for _, c := range scoped {
				if c == g.FixedNode {
					// 固定节点只放它一个：死了就断，不偷偷换（Bowel fixed 语义）。
					members = []string{g.FixedNode}
					break
				}
			}
		}
		*groups = append(*groups, map[string]any{
			"name":    name,
			"type":    "select",
			"proxies": members,
		})
	}
	return name
}

// renderGroupRule 把一条组规则渲染成 mihomo 规则行。
func renderGroupRule(r GroupRule, dest string) (string, bool) {
	t := strings.TrimSpace(r.Target)
	if t == "" {
		return "", false
	}
	switch strings.ToLower(strings.TrimSpace(r.Type)) {
	case "domain-suffix", "domain_suffix", "suffix":
		d := strings.ToLower(strings.TrimPrefix(strings.TrimPrefix(t, "*"), "."))
		if d == "" || strings.Contains(d, "/") {
			return "", false
		}
		return "DOMAIN-SUFFIX," + d + "," + dest, true
	case "domain-exact", "domain", "exact":
		d := strings.ToLower(strings.TrimPrefix(strings.TrimPrefix(t, "*"), "."))
		if d == "" || strings.Contains(d, "/") {
			return "", false
		}
		return "DOMAIN," + d + "," + dest, true
	case "keyword":
		return "DOMAIN-KEYWORD," + strings.ToLower(t) + "," + dest, true
	case "ip-cidr", "ip_cidr", "cidr":
		if p, err := netip.ParsePrefix(t); err == nil {
			p = p.Masked()
			if p.Addr().Is4() {
				return "IP-CIDR," + p.String() + "," + dest + ",no-resolve", true
			}
			return "IP-CIDR6," + p.String() + "," + dest + ",no-resolve", true
		}
		if a, err := netip.ParseAddr(t); err == nil {
			a = a.Unmap()
			if a.Is4() {
				return "IP-CIDR," + a.String() + "/32," + dest + ",no-resolve", true
			}
			return "IP-CIDR6," + a.String() + "/128," + dest + ",no-resolve", true
		}
		return "", false
	default:
		// geo/geoip/app/port 等需要 geodata 或进程匹配，本渲染器不支持。
		return "", false
	}
}
