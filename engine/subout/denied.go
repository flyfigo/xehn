package subout

// Denied 检测：借鉴 Bowel 的 AI 组测速站语义。
//
// OpenAI / Anthropic 的 API 对不受支持地区的出口直接回 403（还没问
// key），所以拿 https://api.openai.com/v1/models 当探针：403 = 这个
// 出口被服务商拒（Denied），2xx/401 等 = 出口可用。延迟测试分不清
// 这两种情况（403 也是一个很快的响应），必须真发一次 HTTP 看状态码。
//
// 做法：临时内核里把 select 组逐个切到候选节点，经 mixed-port 发
// GET。只在临时内核上跑，绝不切正在用的连接。

import (
	"context"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"time"
)

// DeniedResult 是一个候选节点的 Denied 检测结果。
type DeniedResult struct {
	Name    string `json:"name"`
	Status  int    `json:"status"`  // HTTP 状态码，0 = 没拿到响应
	Denied  bool   `json:"denied"`  // 403 = 出口被服务商拒
	DelayMS int64  `json:"delayMs"` // 往返耗时
	Error   string `json:"error,omitempty"`
}

// ProbeDenied 逐个候选检测 testURL 的响应状态。group 必须是 select 组
// （临时内核的主组），mixedPort 是它的 mixed 入站。
func ProbeDenied(ctx context.Context, apiPort, mixedPort int, group string, candidates []string, testURL string, perNodeTimeout time.Duration) []DeniedResult {
	if perNodeTimeout <= 0 {
		perNodeTimeout = 8 * time.Second
	}
	proxyURL := &url.URL{Scheme: "http", Host: fmt.Sprintf("127.0.0.1:%d", mixedPort)}
	cli := &http.Client{
		Transport: &http.Transport{
			Proxy:             http.ProxyURL(proxyURL),
			DisableKeepAlives: true,
		},
	}
	out := make([]DeniedResult, 0, len(candidates))
	for _, name := range candidates {
		res := DeniedResult{Name: name}
		if err := SwitchGroup(apiPort, group, name); err != nil {
			res.Error = err.Error()
			out = append(out, res)
			continue
		}
		reqCtx, cancel := context.WithTimeout(ctx, perNodeTimeout)
		req, err := http.NewRequestWithContext(reqCtx, http.MethodGet, testURL, nil)
		if err != nil {
			cancel()
			res.Error = err.Error()
			out = append(out, res)
			continue
		}
		req.Header.Set("User-Agent", "xehn-android")
		start := time.Now()
		resp, err := cli.Do(req)
		res.DelayMS = time.Since(start).Milliseconds()
		if err != nil {
			res.Error = err.Error()
			cancel()
			out = append(out, res)
			continue
		}
		io.Copy(io.Discard, io.LimitReader(resp.Body, 64<<10))
		resp.Body.Close()
		cancel()
		res.Status = resp.StatusCode
		res.Denied = resp.StatusCode == http.StatusForbidden
		out = append(out, res)
	}
	return out
}
