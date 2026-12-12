package warp

// 云端地址池：移植自电脑版 main 的 vpngate_sources.go（1.1.59 起）。
//
// 电脑版 CI 每 20 分钟把 VPN Gate 节点聚合成 pool 分支的 nodes.json，
// 客户端多路竞速抓取（直连 / 云端池 CDN / 内核端口），先到先显示、
// 稍后到达的合并取并集；贵的那条路（建 WARP 隧道）只作回退。
//
// 安卓版以前刷新节点必须先建 WARP 隧道或订阅前置再抓 vpngate.net，
// 40 秒超时、慢且容易失败。这里把云端池做成快速通道：
//   - 普通模式：直连 CDN 镜像（ghproxy / jsDelivr / raw），几秒拿到；
//   - 订阅模式：经订阅前置 SOCKS 抓（用户明确要求订阅模式只能走
//     订阅节点，不能偷偷直连或走 WARP）；
//   - 云端池失败/过期 → 回落到原来的 FetchVPNGate 全流程，行为不变。
//
// 快照超过 6 小时不用：聚合器 20 分钟一轮，接近 6 小时说明流水线
// 坏了而不是节点没了；VPN Gate 列表 churn 很厉害，半天前的快照
// 大半是已经下线的中继。

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"sort"
	"strings"
	"time"

	"golang.org/x/net/proxy"
)

const (
	// vpnGateCloudTimeout 是云端池下载的总预算（所有镜像合计）。
	// 电脑版是 5 秒；手机网络慢、nodes.json 约 1 MB，放宽到 10 秒。
	// 超了就回落老流程，不拖住刷新。
	vpnGateCloudTimeout = 10 * time.Second
	// vpnGateCloudMaxAge 是云端快照可用上限。电脑版是 6 小时；安卓放宽到
	// 12 小时，与本机缓存复用窗口一致——2026-12-12 实测 pool 分支快照
	// 已 6 小时 18 分没更新（CI 还没按 20 分钟节奏跑），6 小时口径会让
	// 快速通道永远回落。过期节点靠合并时的失败剔除 + 延迟实测兜底。
	vpnGateCloudMaxAge = 12 * time.Hour
	// vpnGateCloudMinNodes 是云端池至少要拿到的节点数，低于它视为
	// 快照残缺，回落老流程而不是拿一份小列表覆盖好缓存。
	vpnGateCloudMinNodes = 20
)

// vpnGatePoolURLs 是云端池镜像，新鲜度优先（与电脑版一致）：
// ghproxy 立刻回源 raw.githubusercontent；jsDelivr 有缓存但稳；raw 兜底。
var vpnGatePoolURLs = []string{
	"https://ghproxy.net/https://raw.githubusercontent.com/hezhanleiok/xehn/pool/nodes.json",
	"https://cdn.jsdelivr.net/gh/hezhanleiok/xehn@pool/nodes.json",
	"https://raw.githubusercontent.com/hezhanleiok/xehn/pool/nodes.json",
}

// poolNode 是 nodes.json 里的一行（电脑版 vpnpool 发布的格式）。
type poolNode struct {
	HostName     string `json:"host_name"`
	IP           string `json:"ip"`
	Port         int    `json:"port"`
	Proto        string `json:"proto"`
	CountryLong  string `json:"country_long"`
	CountryShort string `json:"country_short"`
	Score        int    `json:"score"`
	Speed        int    `json:"speed"`
	PingMS       int    `json:"ping_ms"`
	Sessions     int    `json:"sessions"`
	Operator     string `json:"operator"`
	Class        string `json:"class"`
	Profile      string `json:"profile"`
}

type poolFile struct {
	At    time.Time  `json:"at"`
	Nodes []poolNode `json:"nodes"`
}

// ParseVPNGatePool 解析 nodes.json 快照，丢掉不可用行，映射成 VPNGateNode。
//
// 没有配置原文的节点没法连，所以在这里逐行校验（配置要能解析出
// remote/port），而不是信任 CDN 上的文件：截断或损坏的副本必须降级成
// 「这条路失败」，绝不能变成「节点池空了」。
func ParseVPNGatePool(raw []byte, nowMS int64) ([]VPNGateNode, time.Time, error) {
	var f poolFile
	if err := json.Unmarshal(raw, &f); err != nil {
		return nil, time.Time{}, fmt.Errorf("云端节点池格式错误: %w", err)
	}
	if len(f.Nodes) == 0 {
		return nil, time.Time{}, fmt.Errorf("云端节点池为空")
	}
	out := make([]VPNGateNode, 0, len(f.Nodes))
	for _, pn := range f.Nodes {
		if pn.IP == "" || pn.Port <= 0 || strings.TrimSpace(pn.Profile) == "" {
			continue
		}
		oc, err := ParseOpenVPNConfig(pn.Profile)
		if err != nil {
			continue
		}
		n := VPNGateNode{
			Host:     strings.TrimSpace(pn.HostName),
			IP:       strings.TrimSpace(pn.IP),
			Port:     pn.Port,
			Proto:    normalizeGateProto(pn.Proto),
			CC:       strings.ToUpper(strings.TrimSpace(pn.CountryShort)),
			Country:  strings.TrimSpace(pn.CountryLong),
			Operator: strings.TrimSpace(pn.Operator),
			PingMS:   pn.PingMS,
			SpeedBps: pn.Speed,
			Sessions: pn.Sessions,
			Source:   "cloud-pool",
			SeenAt:   nowMS,
			Config:   pn.Profile,
		}
		if oc.RemotePort > 0 {
			n.Port = oc.RemotePort
		}
		if oc.Proto != "" {
			n.Proto = normalizeGateProto(oc.Proto)
		}
		if oc.RemoteHost != "" && net.ParseIP(oc.RemoteHost) != nil {
			// 与 CSV 路径一致：配置里的 remote 才是真实落地地址。
			n.IP = oc.RemoteHost
		}
		if n.IP == "" || n.Port <= 0 {
			continue
		}
		n.ID = strings.ToLower(fmt.Sprintf("%s-%s-%d", n.CC, n.IP, n.Port))
		switch pn.Class {
		case "residential", "datacenter":
			// 聚合器已经分好类，直接用；来源标 cloud，后续补证可覆盖。
			n.Class, n.ClassSource = pn.Class, "cloud"
		default:
			n.Class, n.ClassSource, n.Shared, n.ISP, n.AS = classifyVPNGate(n)
		}
		out = append(out, n)
		if len(out) >= vpnGateMaxNodes {
			break
		}
	}
	if len(out) == 0 {
		return nil, time.Time{}, fmt.Errorf("云端节点池里没有可用节点")
	}
	at := f.At
	if at.IsZero() {
		// 没有时间戳 = 年龄未知。当作刚写的：缺字段不是数据过期的证据，
		// 因为格式小毛病就禁用整条路不划算（与电脑版一致）。
		at = time.Now()
	}
	return out, at, nil
}

// FetchVPNGateCloudPool 依次试镜像下载并校验云端池。
// client 由调用方决定走直连还是订阅前置 SOCKS。
func FetchVPNGateCloudPool(ctx context.Context, client *http.Client) ([]VPNGateNode, time.Time, error) {
	if client == nil {
		client = &http.Client{}
	}
	cctx, cancel := context.WithTimeout(ctx, vpnGateCloudTimeout)
	defer cancel()

	var lastErr error
	for _, url := range vpnGatePoolURLs {
		req, err := http.NewRequestWithContext(cctx, http.MethodGet, url, nil)
		if err != nil {
			lastErr = err
			continue
		}
		req.Header.Set("User-Agent", "xehn-android")
		resp, err := client.Do(req)
		if err != nil {
			lastErr = err
			continue
		}
		body, rerr := io.ReadAll(io.LimitReader(resp.Body, 32<<20))
		resp.Body.Close()
		if rerr != nil {
			lastErr = rerr
			continue
		}
		if resp.StatusCode != http.StatusOK {
			lastErr = fmt.Errorf("HTTP %d", resp.StatusCode)
			continue
		}
		nodes, at, perr := ParseVPNGatePool(body, time.Now().UnixMilli())
		if perr != nil {
			lastErr = perr
			continue
		}
		if time.Since(at) > vpnGateCloudMaxAge {
			lastErr = fmt.Errorf("云端快照已过期（%s 前）", time.Since(at).Round(time.Hour))
			continue
		}
		if len(nodes) < vpnGateCloudMinNodes {
			lastErr = fmt.Errorf("云端节点池只有 %d 个可用节点，疑似残缺", len(nodes))
			continue
		}
		return nodes, at, nil
	}
	if lastErr == nil {
		lastErr = fmt.Errorf("没有可用的云端节点池")
	}
	return nil, time.Time{}, lastErr
}

// RefreshVPNGateFromCloudPool 是刷新节点的快速通道：抓云端池 → 与近
// 12h 缓存去重合并 → 分类补证 → 实测延迟 → 排序。成功返回完整列表；
// 失败返回 error，调用方回落到 FetchVPNGate 老流程。
//
// socksAddr 非空时所有请求（抓池、补证、测延迟）都经这个 SOCKS5，
// 订阅模式用它保证「只能走订阅节点」；为空时直连（普通模式，
// App 本身已被排除出 VPN，直连走物理网络）。
func RefreshVPNGateFromCloudPool(
	ctx context.Context,
	socksAddr string,
	existing []VPNGateNode,
	existingFetchedAt int64,
	excludeIDs map[string]bool,
	report func(string),
) ([]VPNGateNode, error) {
	if report == nil {
		report = func(string) {}
	}
	var client *http.Client
	var dialFn func(context.Context, string) (net.Conn, error)
	if strings.TrimSpace(socksAddr) != "" {
		client = newSocksHTTPClient(socksAddr, vpnGateCloudTimeout)
		if d, derr := proxy.SOCKS5("tcp", socksAddr, nil, proxy.Direct); derr == nil {
			if cd, ok := d.(proxy.ContextDialer); ok {
				dialFn = func(c context.Context, addr string) (net.Conn, error) {
					return cd.DialContext(c, "tcp", addr)
				}
			}
		}
	} else {
		client = &http.Client{Timeout: vpnGateCloudTimeout}
	}

	poolNodes, poolAt, err := FetchVPNGateCloudPool(ctx, client)
	if err != nil {
		return nil, err
	}
	report(fmt.Sprintf("云端地址池拿到 %d 个节点（快照 %s 前）", len(poolNodes), time.Since(poolAt).Round(time.Minute)))

	nowMS := time.Now().UnixMilli()
	nodes, liveUnique, cacheKept := mergeVPNGateNodes(
		[][]VPNGateNode{poolNodes},
		existing,
		existingFetchedAt,
		excludeIDs,
		nowMS,
		vpnGateMaxNodes,
	)
	report(fmt.Sprintf("节点去重合并：云端池 %d 个，复用近 12h 缓存 %d 个，合计 %d 个（%d 个国家）",
		liveUnique, cacheKept, len(nodes), countCountries(nodes)))

	enrichClient := client
	if strings.TrimSpace(socksAddr) == "" {
		enrichClient = &http.Client{Timeout: 15 * time.Second}
	}
	finalizeVPNGateNodes(ctx, enrichClient, dialFn, nodes, report)
	return nodes, nil
}

// finalizeVPNGateNodes 是抓取收尾：分类补证（ip-api → ipwho.is →
// ASN 启发式二分，不留未分类）、实测 TCP 延迟、排序。
// FetchVPNGate 与云端池快速通道共用，保证两条路产出的列表口径一致。
func finalizeVPNGateNodes(
	ctx context.Context,
	client *http.Client,
	dialFn func(context.Context, string) (net.Conn, error),
	nodes []VPNGateNode,
	report func(string),
) {
	if report == nil {
		report = func(string) {}
	}
	// 只对尚未有非启发式分类结论的节点做 IP 补证，避免历史缓存节点反复耗尽 ip-api / ipwho.is 额度。
	needEnrich := make([]VPNGateNode, 0, len(nodes))
	seenNeed := make(map[string]bool)
	for i := range nodes {
		if (nodes[i].Class == "" || nodes[i].Class == "unknown") && !seenNeed[nodes[i].IP] {
			seenNeed[nodes[i].IP] = true
			needEnrich = append(needEnrich, nodes[i])
		}
	}
	if len(needEnrich) > 0 {
		enrichCtx, enrichCancel := context.WithTimeout(ctx, 20*time.Second)
		n, err := enrichWithIPAPI(enrichCtx, client, needEnrich)
		enrichCancel()
		if err != nil {
			report(fmt.Sprintf("节点分类补证只完成 %d 个（%v）；其余继续第二源/启发式判定", n, err))
		} else {
			report(fmt.Sprintf("节点分类补证完成 %d 个 IP", n))
		}

		unknown := 0
		for i := range needEnrich {
			if needEnrich[i].Class == "unknown" || needEnrich[i].Class == "" {
				unknown++
			}
		}
		if unknown > 0 {
			whoCtx, whoCancel := context.WithTimeout(ctx, 25*time.Second)
			m := enrichWithIPWhois(whoCtx, client, needEnrich)
			whoCancel()
			if m > 0 {
				report(fmt.Sprintf("第二数据源（ipwho.is）复核了 %d 个节点，交叉验证后仍有 %d 个无强证据", m, unknown))
			} else {
				report(fmt.Sprintf("第二数据源（ipwho.is）没有响应，%d 个节点将按 ASN 启发式二分", unknown))
			}
		}

		byIP := make(map[string]VPNGateNode, len(needEnrich))
		for _, en := range needEnrich {
			byIP[en.IP] = en
		}
		for i := range nodes {
			if en, ok := byIP[nodes[i].IP]; ok && en.Class != "" && en.Class != "unknown" {
				nodes[i].Class = en.Class
				nodes[i].ClassSource = en.ClassSource
				nodes[i].Shared = en.Shared
				if en.ISP != "" {
					nodes[i].ISP = en.ISP
				}
				if en.AS != "" {
					nodes[i].AS = en.AS
				}
			}
		}
	}

	// 收尾：**不允许出现「未分类」**。两源都没给出强证据的，按云厂商 ASN /
	// 机房关键词二分（家宽 ↔ 机房），界面上只有两类。
	heur := 0
	for i := range nodes {
		if nodes[i].Class == "" || nodes[i].Class == "unknown" {
			blob := strings.ToLower(nodes[i].ISP + " " + nodes[i].AS)
			nodes[i].Class = heuristicClass(nodes[i].AS, blob)
			nodes[i].ClassSource = "heur"
			heur++
		}
	}
	if heur > 0 {
		report(fmt.Sprintf("按 ASN 启发式把 %d 个节点二分（家宽/机房），不留未分类", heur))
	}

	// 实测 TCP 延迟（只对 tcp 节点；udp 节点保留自报 ping）。
	probeLatency(ctx, dialFn, nodes, 16)
	sort.SliceStable(nodes, func(i, j int) bool {
		a, b := nodes[i], nodes[j]
		// 有实测用实测；没有实测的排在后面，而不是拿自报 ping 冒充。
		if (a.LatencyMS > 0) != (b.LatencyMS > 0) {
			return a.LatencyMS > 0
		}
		if a.LatencyMS != b.LatencyMS {
			return a.LatencyMS < b.LatencyMS
		}
		return a.SpeedBps > b.SpeedBps
	})
}
