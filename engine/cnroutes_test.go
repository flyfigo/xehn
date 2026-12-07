package engine

import (
	"context"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// TestParseCIDRLinesV6：v6 只留合法前缀并掩码去重；v4、非法、注释、空行丢弃。
func TestParseCIDRLinesV6(t *testing.T) {
	text := `# comment
2001:250::/30
2001:250::/30
2001:db8:0:1::1/48
2400::/16, extra
1.2.3.0/24
not-a-cidr
2001:db8::/129
::/0
`
	want := []string{"2001:250::/30", "2001:db8::/48", "2400::/16", "::/0"}
	got := parseCIDRLinesV6(text)
	if len(got) != len(want) {
		t.Fatalf("parseCIDRLinesV6 = %v, want %v", got, want)
	}
	for i := range want {
		if got[i] != want[i] {
			t.Fatalf("parseCIDRLinesV6[%d] = %q, want %q", i, got[i], want[i])
		}
	}
}

// TestParseCIDRLinesStillV4Only：重构后 v4 解析不变，v6 行仍丢弃。
func TestParseCIDRLinesStillV4Only(t *testing.T) {
	got := parseCIDRLines("2001:db8::/32\n1.2.3.0/24\n")
	if len(got) != 1 || got[0] != "1.2.3.0/24" {
		t.Fatalf("parseCIDRLines = %v, want [1.2.3.0/24]", got)
	}
}

// TestFetchOneListV6：本地 httptest 源拉 v6 表并落盘，loadCNRoutesV6 能读回。
func TestFetchOneListV6(t *testing.T) {
	// 造 120 条互不相同的 v6 前缀（过 100 条的坏数据守卫）。
	var sb strings.Builder
	for i := 0; i < 120; i++ {
		fmt.Fprintf(&sb, "2001:db8:%x::/48\n", i)
	}
	body := sb.String()
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte(body))
	}))
	defer srv.Close()

	dir := t.TempDir()
	b := &warpBackend{workDir: dir}
	var reports []string
	n, err := b.fetchOneList(context.Background(), func(s string) { reports = append(reports, s) },
		[]string{srv.URL}, filepath.Join(dir, "cn-cidrs-v6.txt"), parseCIDRLinesV6, "CN IPv6 路由表", nil)
	if err != nil {
		t.Fatalf("fetchOneList err = %v", err)
	}
	if n != 120 {
		t.Fatalf("fetchOneList = %d, want 120", n)
	}
	raw, err := os.ReadFile(filepath.Join(dir, "cn-cidrs-v6.txt"))
	if err != nil {
		t.Fatalf("read cache: %v", err)
	}
	if strings.Count(string(raw), "\n") != 120 {
		t.Fatalf("cache lines = %d, want 120", strings.Count(string(raw), "\n"))
	}
	got, _ := b.loadCNRoutesV6()
	if len(got) != 120 {
		t.Fatalf("loadCNRoutesV6 = %d entries, want 120", len(got))
	}
	joined := strings.Join(reports, "\n")
	if !strings.Contains(joined, "CN IPv6 路由表已更新：120 条") {
		t.Fatalf("reports = %q, want success line", joined)
	}
}

// TestFetchOneListTooFew：条数低于阈值当坏数据，返回错误且不落盘。
func TestFetchOneListTooFew(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte("2001:db8::/32\n"))
	}))
	defer srv.Close()

	dir := t.TempDir()
	b := &warpBackend{workDir: dir}
	_, err := b.fetchOneList(context.Background(), nil,
		[]string{srv.URL}, filepath.Join(dir, "cn-cidrs-v6.txt"), parseCIDRLinesV6, "CN IPv6 路由表", nil)
	if err == nil {
		t.Fatalf("fetchOneList with 1 line: want error, got nil")
	}
	if _, statErr := os.Stat(filepath.Join(dir, "cn-cidrs-v6.txt")); !os.IsNotExist(statErr) {
		t.Fatalf("cache file should not exist after failed fetch")
	}
}
