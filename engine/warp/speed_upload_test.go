package warp

// 上传探针（0.2.116，Bug 5）的测试。
//
// 引擎以前只量下载（`/__down`），上传从来没量过。用本地 httptest 服务器
// 验上传探针本身：明文（tlsHost=""）、POST /__up、服务端读 body 计数。
// 不碰真网、不注册账号。

import (
	"context"
	"net"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"
)

func TestSpeedProbeUploadViaLocalhost(t *testing.T) {
	var received atomic.Int64
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost || r.URL.Path != "/__up" {
			t.Errorf("上传探针应 POST /__up，实际 %s %s", r.Method, r.URL.Path)
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		// 故意慢慢读（每 32 KiB 停 1ms，约 32 MB/s）：回环太快时探针 1 GiB
		// 的声明体量也会在窗口内发完，采样区间读不到新字节、探针报
		// 「预热后没有新数据」—— 那是测试环境的人为竞态，不是探针的错。
		// 限速后窗口内只传 ~20 MB，流一定还活着，量到的就是这条限速链路。
		buf := make([]byte, 32<<10)
		for {
			n, err := r.Body.Read(buf)
			if n > 0 {
				received.Add(int64(n))
				time.Sleep(time.Millisecond)
			}
			if err != nil {
				break
			}
		}
		w.WriteHeader(http.StatusOK)
	}))
	defer srv.Close()

	open := func(ctx context.Context) (net.Conn, error) {
		var d net.Dialer
		return d.DialContext(ctx, "tcp", srv.Listener.Addr().String())
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	bps, why := speedProbeUploadVia(ctx, open, "", 2, 100*time.Millisecond, 500*time.Millisecond)
	if bps <= 0 {
		t.Fatalf("上传探针没量出速度: %s（服务端收到 %d 字节）", why, received.Load())
	}
	if received.Load() <= 0 {
		t.Fatalf("探针报告 %d B/s，但服务端一个字节都没收到", bps)
	}
	t.Logf("上传探针本地回环：%d B/s，服务端收到 %d 字节", bps, received.Load())
}

// 上传探针失败时必须给原因、不能静默报 0：拨号直接失败的场景。
func TestSpeedProbeUploadViaDialError(t *testing.T) {
	open := func(ctx context.Context) (net.Conn, error) {
		var d net.Dialer
		return d.DialContext(ctx, "tcp", "127.0.0.1:1")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	bps, why := speedProbeUploadVia(ctx, open, "", 1, 100*time.Millisecond, 200*time.Millisecond)
	if bps != 0 {
		t.Fatalf("拨号失败还量出 %d B/s", bps)
	}
	if why == "" {
		t.Fatal("拨号失败却没给原因")
	}
}
