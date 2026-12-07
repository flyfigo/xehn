package engine

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/xhwarp/android-engine/warp"
	"golang.org/x/net/proxy"
)

// 大陆 IP 段（CN CIDR）的运行时拉取。
//
// 为什么不在包里内置：这份数据每月都在变，内置就等于随包发一份会过期的快照，
// 而且 APK 立刻变大 200 KB。为什么是「连上之后再拉」：VpnService 的路由表必须在
// `establish()` 之前确定，那时隧道还没起来；被墙的网络里直接拉也拉不到。所以顺序
// 是「先用缓存连上 → 在隧道里拉 → 落盘 → 下次连接生效」（和 Psiphon 地区表同理）。

// cnRouteSources 按国内直连 / 全球 CDN / GitHub 顺序排列，覆盖未连接与已连接两种网络环境。
var cnRouteSources = []string{
	"https://ispip.clang.cn/all_cn.txt",
	"https://fastly.jsdelivr.net/gh/17mon/china_ip_list@master/china_ip_list.txt",
	"https://testingcf.jsdelivr.net/gh/17mon/china_ip_list@master/china_ip_list.txt",
	"https://fastly.jsdelivr.net/gh/gaoyifan/china-operator-ip@ip-lists/china.txt",
	"https://raw.githubusercontent.com/17mon/china_ip_list/master/china_ip_list.txt",
	"https://raw.githubusercontent.com/gaoyifan/china-operator-ip/ip-lists/china.txt",
}

// cnRouteV6Sources 是大陆 IPv6 段的源（0.2.118 起）：主源与 v4 同一提供方
// （ispip.clang.cn/all_cn_ipv6.txt，实测 1771 条纯 v6 CIDR）；兜底是
// gaoyifan/china-operator-ip 的 china6.txt（jsdelivr 双 CDN + GitHub 直连）。
var cnRouteV6Sources = []string{
	"https://ispip.clang.cn/all_cn_ipv6.txt",
	"https://fastly.jsdelivr.net/gh/gaoyifan/china-operator-ip@ip-lists/china6.txt",
	"https://testingcf.jsdelivr.net/gh/gaoyifan/china-operator-ip@ip-lists/china6.txt",
	"https://raw.githubusercontent.com/gaoyifan/china-operator-ip/ip-lists/china6.txt",
}

const (
	// cnRoutesTTL 是缓存多久算过期。过期只是「该刷新了」，不影响使用。
	cnRoutesTTL = 7 * 24 * time.Hour
	// 少于这个条数就认为是坏数据（正常在 8000 条上下），宁可当没有。
	cnRoutesMinCount = 100
)

// cnRoutesPath 是缓存文件：一行一个 CIDR，文件 mtime 即拉取时间。
func (b *warpBackend) cnRoutesPath() string {
	return filepath.Join(b.workDir, "cn-cidrs.txt")
}

// cnRoutesV6Path 是大陆 IPv6 段的缓存文件（0.2.118 起）：一行一个 v6 CIDR，
// Kotlin 侧 loadCNRoutesV6() 直接读它。v4/v6 分开存，免得某一边坏数据拖垮另一边。
func (b *warpBackend) cnRoutesV6Path() string {
	return filepath.Join(b.workDir, "cn-cidrs-v6.txt")
}

// needsCNRoutes 报告「现在该不该刷新大陆路由表」：
// 只有「绕过大陆」策略用得上它，且缓存缺失或过期才值得拉。
func (b *warpBackend) needsCNRoutes() bool {
	b.mu.Lock()
	rs := b.rules
	b.mu.Unlock()
	if rs.Policy() != warp.PolicyBypassCN {
		return false
	}
	cidrs, fetched := b.loadCNRoutes()
	if len(cidrs) == 0 || time.Since(fetched) > cnRoutesTTL {
		return true
	}
	cidrs6, fetched6 := b.loadCNRoutesV6()
	return len(cidrs6) == 0 || time.Since(fetched6) > cnRoutesTTL
}

// CNRoutesInfoJSON 给设置页显示：条数、拉取时间、是否过期。
func (b *warpBackend) CNRoutesInfoJSON() string {
	cidrs, fetched := b.loadCNRoutes()
	cidrs6, fetched6 := b.loadCNRoutesV6()
	info := map[string]any{
		"count":    len(cidrs),
		"fetched":  fetched.UnixMilli(),
		"stale":    len(cidrs) == 0 || time.Since(fetched) > cnRoutesTTL,
		"count6":   len(cidrs6),
		"fetched6": fetched6.UnixMilli(),
		"stale6":   len(cidrs6) == 0 || time.Since(fetched6) > cnRoutesTTL,
		"path":     b.cnRoutesPath(),
		"path6":    b.cnRoutesV6Path(),
	}
	raw, err := json.Marshal(info)
	if err != nil {
		return "{}"
	}
	return string(raw)
}

// loadCNRoutes 读缓存。返回条数与拉取时间（文件不存在时两者都为空/零）。
func (b *warpBackend) loadCNRoutes() ([]string, time.Time) {
	path := b.cnRoutesPath()
	st, err := os.Stat(path)
	if err != nil {
		return nil, time.Time{}
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		return nil, time.Time{}
	}
	out := make([]string, 0, 8192)
	for _, line := range strings.Split(string(raw), "\n") {
		line = strings.TrimSpace(line)
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		out = append(out, line)
	}
	return out, st.ModTime()
}

// loadCNRoutesV6 读 IPv6 缓存（0.2.118 起）。与 loadCNRoutes 同格式。
func (b *warpBackend) loadCNRoutesV6() ([]string, time.Time) {
	path := b.cnRoutesV6Path()
	st, err := os.Stat(path)
	if err != nil {
		return nil, time.Time{}
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		return nil, time.Time{}
	}
	out := make([]string, 0, 4096)
	for _, line := range strings.Split(string(raw), "\n") {
		line = strings.TrimSpace(line)
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		out = append(out, line)
	}
	return out, st.ModTime()
}

// refreshCNRoutes 拉一次并落盘，返回 (条数, 错误)。
//
// 调用时机很关键：必须在**隧道已经建立之后**调用 —— 在 fd 模式下这个 HTTP 请求
// 会被系统路由进 tun，也就是「用当前隧道拉」，被墙的网络里这是唯一可行的路径。
//
// 0.2.118 起 v4/v6 一起拉：v6 失败只写日志、不影响 v4 的返回（v4 是主表；
// v6 下次连接还会再试）。返回的条数仍是 v4 的，v6 条数走 report 回调。
func (b *warpBackend) refreshCNRoutes(ctx context.Context, report func(string)) (int, error) {
	n, err := b.fetchOneList(ctx, report, cnRouteSources, b.cnRoutesPath(), parseCIDRLines, "CN 路由表", func(cidrs []string) {
		// 让「仅代理」模式当前规则集立刻用上最新网段。
		b.rebuildRules(cidrs)
	})
	_, err6 := b.fetchOneList(ctx, report, cnRouteV6Sources, b.cnRoutesV6Path(), parseCIDRLinesV6, "CN IPv6 路由表", nil)
	if err6 != nil && report != nil {
		report(fmt.Sprintf("CN IPv6 路由表本次未更新：%v（v4 不受影响，下次连接再试）", err6))
	}
	return n, err
}

// fetchOneList 拉一份 CIDR 表并落盘：先直连、再经本地 SOCKS5（若有）。
// sources/parse/label 由调用方指定（v4 与 v6 共用同一套重试逻辑）；
// onOK 在落盘成功后调用（v4 用来 rebuildRules，v6 传 nil）。
func (b *warpBackend) fetchOneList(ctx context.Context, report func(string), sources []string, path string, parse func(string) []string, label string, onOK func([]string)) (int, error) {
	tryFetch := func(client *http.Client, tag string) (int, error) {
		var lastErr error
		for _, src := range sources {
			reqCtx, cancel := context.WithTimeout(ctx, 10*time.Second)
			req, err := http.NewRequestWithContext(reqCtx, http.MethodGet, src, nil)
			if err != nil {
				cancel()
				lastErr = err
				continue
			}
			req.Header.Set("User-Agent", "Mozilla/5.0 (compatible; xhwarp)")
			resp, err := client.Do(req)
			if err != nil {
				cancel()
				lastErr = err
				if report != nil {
					report(fmt.Sprintf("%s拉取失败（%s%s）：%v", label, hostOf(src), tag, err))
				}
				continue
			}
			body, rerr := io.ReadAll(io.LimitReader(resp.Body, 4<<20))
			resp.Body.Close()
			cancel()
			if rerr != nil || resp.StatusCode != http.StatusOK {
				lastErr = fmt.Errorf("%s: HTTP %d", hostOf(src), resp.StatusCode)
				if rerr != nil {
					lastErr = rerr
				}
				if report != nil {
					report(fmt.Sprintf("%s拉取失败（%s%s）：%v", label, hostOf(src), tag, lastErr))
				}
				continue
			}
			cidrs := parse(string(body))
			if len(cidrs) < cnRoutesMinCount {
				lastErr = fmt.Errorf("%s: 只解析到 %d 条，数据不可信", hostOf(src), len(cidrs))
				if report != nil {
					report(lastErr.Error())
				}
				continue
			}
			if err := os.MkdirAll(b.workDir, 0o755); err != nil {
				return 0, err
			}
			if err := os.WriteFile(path, []byte(strings.Join(cidrs, "\n")+"\n"), 0o644); err != nil {
				return 0, err
			}
			if onOK != nil {
				onOK(cidrs)
			}
			if report != nil {
				report(fmt.Sprintf("%s已更新：%d 条（来源 %s%s）", label, len(cidrs), hostOf(src), tag))
			}
			return len(cidrs), nil
		}
		if lastErr == nil {
			lastErr = fmt.Errorf("没有可用数据源")
		}
		return 0, lastErr
	}

	directCli := &http.Client{
		Timeout: 10 * time.Second,
		Transport: &http.Transport{
			DisableKeepAlives: true,
		},
	}
	n, err := tryFetch(directCli, "")
	if err == nil {
		return n, nil
	}
	// 若当前会话提供了本地 SOCKS5（例如仅代理模式，或排除自身后的订阅模式），经它再试一轮。
	if socksAddr := b.activeSocksForCNRoutes(); socksAddr != "" {
		if d, perr := proxy.SOCKS5("tcp", socksAddr, nil, proxy.Direct); perr == nil {
			if cd, ok := d.(proxy.ContextDialer); ok {
				proxyCli := &http.Client{
					Timeout: 12 * time.Second,
					Transport: &http.Transport{
						DisableKeepAlives: true,
						DialContext: func(dctx context.Context, network, addr string) (net.Conn, error) {
							return cd.DialContext(dctx, network, addr)
						},
					},
				}
				if n2, err2 := tryFetch(proxyCli, "·经代理"); err2 == nil {
					return n2, nil
				}
			}
		}
	}
	return 0, err
}

func (b *warpBackend) activeSocksForCNRoutes() string {
	if port := b.subExitMixedPort(); port > 0 {
		return fmt.Sprintf("127.0.0.1:%d", port)
	}
	b.mu.Lock()
	s := b.session
	b.mu.Unlock()
	if s != nil {
		addr := s.SocksAddr()
		if strings.HasPrefix(addr, "0.0.0.0:") {
			return "127.0.0.1:" + strings.TrimPrefix(addr, "0.0.0.0:")
		}
		return addr
	}
	return ""
}

// parseCIDRLines 只保留合法的 IPv4 CIDR 并去重。
func parseCIDRLines(text string) []string {
	seen := make(map[string]bool, 8192)
	out := make([]string, 0, 8192)
	for _, line := range strings.Split(text, "\n") {
		line = strings.TrimSpace(line)
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		// 有些源每行带逗号或空格分隔的附加字段，只取第一段。
		if i := strings.IndexAny(line, ", \t"); i > 0 {
			line = line[:i]
		}
		p, err := netip.ParsePrefix(line)
		if err != nil || !p.Addr().Is4() {
			continue
		}
		s := p.Masked().String()
		if seen[s] {
			continue
		}
		seen[s] = true
		out = append(out, s)
	}
	return out
}

// parseCIDRLinesV6 只保留合法的 IPv6 CIDR 并去重（0.2.118 起）。
// 与 parseCIDRLines 同形：只取每行第一段、掩码、去重。v4 行与非法行丢弃。
func parseCIDRLinesV6(text string) []string {
	seen := make(map[string]bool, 4096)
	out := make([]string, 0, 4096)
	for _, line := range strings.Split(text, "\n") {
		line = strings.TrimSpace(line)
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		if i := strings.IndexAny(line, ", \t"); i > 0 {
			line = line[:i]
		}
		p, err := netip.ParsePrefix(line)
		if err != nil || !p.Addr().Is6() {
			continue
		}
		s := p.Masked().String()
		if seen[s] {
			continue
		}
		seen[s] = true
		out = append(out, s)
	}
	return out
}

func hostOf(rawURL string) string {
	if i := strings.Index(rawURL, "://"); i >= 0 {
		rawURL = rawURL[i+3:]
	}
	if i := strings.IndexByte(rawURL, '/'); i > 0 {
		return rawURL[:i]
	}
	return rawURL
}
