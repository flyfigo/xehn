package warp

import (
	"context"
	"fmt"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"strconv"

	"github.com/amnezia-vpn/amneziawg-go/conn"
	netstack "github.com/xhwarp/android-engine/warp/netstackx"
)

// WARP-in-WARP（协议名 wwarp）：一条 WARP 隧道套在另一条 WARP 隧道里。
//
// 为什么不是简单的两个 WG 对撞：Cloudflare 会丢掉「同一个设备嵌套自己」的
// 流量，所以外层必须是一套独立的设备（outerAcct）；内层用主账号。数据面是
// 把内层 WireGuard 的 UDP socket 塞进外层隧道的 netstack（tunnelBind），于是
// 内层握手/数据都作为外层隧道里的普通 UDP 传输，外层连上 = 内层直连外网。

// outer 是当前会话的外层隧道。Dial 分派到 wwarp 后先在此进程里拨一条普通
// WG/AWG 隧道（只跑在 netstack 里，作为内层 UDP 的载体），再把指针挂到这里；
// newWGTunnel 一看到 outer 非 nil，就把内层隧道的 bind 从「主机 socket」换成
// 「跑在外层 netstack 里的 socket」。
var outer *nest

// outerAcct 是第二套 WARP 设备，由 ensureOuterAccount 登记/加载后挂到这里。
var outerAcct *account

// 外层账号凭据文件路径，由 Config 注入（和 WG 主账号、MASQUE 分开存）。
var outerCredsFile string

type nest struct {
	tunnel tunnel
	net    *netstack.Net
	// 外层设备自己的地址，不是主账号地址：tunnelBind 打开的 socket 跑在外层
	// 隧道里，必须绑到外层隧道真正持有的地址上。
	local    netip.Addr
	endpoint string
}

// 内层 WireGuard 包作为 UDP 走在外层隧道里，要给外层封装留 MTU。
//
// 账（0.2.101 重新算过）：
//
//	外层 IP      20
//	外层 UDP      8
//	WG 头        16
//	Poly1305 标签 16
//	WG 载荷填充   ≤15（载荷补齐到 16 的倍数）
//	---------------
//	最坏          75
//
// 原来写的是 60 —— **漏了填充**。内层 1220 时载荷补到 1232，加上 32 字节
// 头和 28 字节外层 IP/UDP = 1292 > 外层 1280，整包被丢。
// 取 80：内层 1280-80 = 1200（正好是 16 的倍数，不需要填充），
// 1200 + 60 = 1260 ≤ 1280，还留 20 字节余量。
//
// 设太高会「握手成功、数据静默死亡」—— 真机 xhwarp-log-20261202-172949
// 就是 13 个端点全部这个死法。
const nestedOverhead = 80

// withOuterKeys 把账号全局临时切成外层设备：baseUAPI / peerUAPI / newIPStack
// 都读这些包级变量，所以外层隧道的 key 与地址就用外层设备；fn 返回后立刻
// 恢复主账号，后续内层隧道仍跑在主账号上。
func withOuterKeys(fn func() error) error {
	if outerAcct == nil {
		return fmt.Errorf("没有外层账号（WARP-in-WARP 需要第二套设备）")
	}
	priv, pub, v4, v6 := warpPrivateKey, warpPublicKey, warpAddress, warpAddressV6
	warpPrivateKey, warpPublicKey = outerAcct.PrivateKey, outerAcct.PeerPublicKey
	if outerAcct.IPv4 != "" {
		warpAddress = outerAcct.IPv4
	}
	if outerAcct.IPv6 != "" {
		warpAddressV6 = outerAcct.IPv6
	}
	defer func() {
		warpPrivateKey, warpPublicKey, warpAddress, warpAddressV6 = priv, pub, v4, v6
	}()
	return fn()
}

// ensureOuterAccount 拿一套可用的外层设备：优先读缓存，否则现登记一个普通
// WARP 设备。跟 MASQUE 一样要走 regTransport（它的 Control 钩子挂了 protect），
// 否则系统 VPN 起来后这些请求会被自己的 tun 吞掉。
func ensureOuterAccount(ctx context.Context, o Options) (*account, error) {
	if outerCredsFile != "" {
		if a, err := loadAccount(outerCredsFile); err == nil && a.PrivateKey != "" && a.PeerPublicKey != "" {
			o.report("复用已登记的外层设备")
			return &a, nil
		}
	}
	o.report("登记外层设备（WARP-in-WARP 需要第二套账号）…")
	client := &http.Client{Timeout: registerTimeout, Transport: regTransport(nil)}
	a, err := registerWARP(ctx, client)
	if err != nil {
		return nil, err
	}
	if outerCredsFile != "" {
		_ = os.MkdirAll(filepath.Dir(outerCredsFile), 0o755)
		if serr := saveAccount(outerCredsFile, a); serr != nil {
			o.report(fmt.Sprintf("警告：外层设备保存失败（下次会重新登记）：%v", serr))
		}
	}
	return &a, nil
}

// outerCandidates 选外层端点：v4 优先，v6 只作后备。
//
// 为什么外层不能走 v6（MTU 账，0.2.116）：嵌套开销 nestedOverhead=80 是按 v4
// 外层算的（20 外层 IP + 8 UDP + 16 WG 头 + 16 标签 + ≤15 载荷填充）。v6 外层
// 光 IP 头就 40 字节，开销变成 95：内层 1200 补到 1200 +32 头标签 +48 v6 =
// 1280，正好顶满外层 MTU、零余量，再经外层 WG 封装（+32 头标签 +48 v6）=
// 1360 > 1280 的 v6 路径 MTU，满尺寸包全丢 —— 握手包（~150 字节）能过、
// 数据包全死，和 0.2.101 的故障一模一样。masque-x2 的外层同样只走 v4
// （masque_nest.go），同一道理。
//
// v4 全灭时才试 v6：纯 v6 网络下 v4 外层一个都握不上，v6 外层至少能让握手
// 过去（小包不受 MTU 影响），比直接失败强。内层端点不受影响：内层 UDP 的
// 目标地址族由用户 IPv6 设置定，与外层传输地址族无关。
//
// 实现方式是临时换全局 pools（candidates 只认它）：调用前后各恢复一次，
// 钉死 Through 时直接走 candidates（它不看池子）。
func outerCandidates(o Options) ([]netip.Addr, error) {
	if o.Endpoint != "" {
		return candidates(o)
	}
	saved := pools
	pools = poolsV4
	v4, err := candidates(o)
	pools = saved
	if err != nil {
		return nil, err
	}
	if !o.IPv6 {
		return v4, nil
	}
	pools = poolsV6
	v6, verr := candidates(o)
	pools = saved
	if verr != nil {
		return v4, nil
	}
	return append(v4, v6...), nil
}

// dialOuter 拨外层隧道并返回一个挂好的 nest。外层只是载体，不进系统 tun：
// 这里临时把 tunFD 清成 0 强制走 netstack，建完再恢复，内层隧道仍按调用方
// 的 tunFD 决定数据面。
func dialOuter(ctx context.Context, o Options) (*nest, error) {
	acct, err := ensureOuterAccount(ctx, o)
	if err != nil {
		return nil, fmt.Errorf("外层账号: %w", err)
	}
	outerAcct = acct

	outerProto := o.ThroughProto
	if outerProto == "" {
		outerProto = protoWG
	}
	run, err := parseProto(outerProto)
	if err != nil || run.isMASQUE() {
		if err == nil && run.isMASQUE() {
			err = fmt.Errorf("外层协议不能是 MASQUE")
		}
		outerAcct = nil
		return nil, err
	}

	savedFD := tunFD
	outer = nil // 建外层本身时，它不是「内层」，bind 必须用主机 socket
	tunFD = 0
	var tn tunnel
	err = withOuterKeys(func() error {
		t, err := newTunnel(run)
		tn = t
		return err
	})
	tunFD = savedFD
	if err != nil {
		outerAcct = nil
		return nil, fmt.Errorf("外层隧道初始化: %w", err)
	}

	// 外层端点：钉了 Through 就只试它，否则按 v4/v6 偏好从池子里选。
	// 外层候选先 v4 后 v6（见 outerCandidates）：v6 外层装不下嵌套封装，
	// 满尺寸内层包会被静默丢掉；v4 全灭时 v6 至少能让握手过去。
	outerOpts := o
	outerOpts.Endpoint = o.Through
	cands, err := outerCandidates(outerOpts)
	if err != nil {
		tn.Close()
		outerAcct = nil
		return nil, err
	}
	for _, port := range tn.ports() {
		for _, ip := range cands {
			if ctx.Err() != nil {
				tn.Close()
				outerAcct = nil
				return nil, ctx.Err()
			}
			ep := net.JoinHostPort(ip.String(), strconv.Itoa(port))
			if !tn.handshake(ctx, ep, o.HandshakeTimeout) {
				continue
			}
			// 外层必须**真的能过数据**，否则内层的 UDP 全部丢进黑洞：表现是内层
			// 把候选试满、每个都卡到握手超时（实测就是这样，日志里外层「已上线」，
			// 内层 20 次尝试全超时）。「握手成功但数据面不通」的半死端点在受限网络
			// 里很常见，一定要在这里筛掉。
			//
			// 判据有两条，先强后弱：真实 HTTPS（最接近「用户能不能上网」），
			// 失败时再用隧道内 ICMP 复核 —— 某些出口会把 /meta 拒掉，那不是隧道
			// 的问题，只看第一条会把能用的外层误杀。
			//
			// 0.2.116：HTTPS 这一档必须用**严格**口径。宽松口径（egressProbe）
			// 在「隧道内 TCP 连上了、HTTPS 一个字节都没回来」时也判通过 ——
			// 对单层会话那是「慢端点别误杀」，对外层载体却是致命的：内层握手是
			// UDP，TCP SYN 能过不代表 UDP/IP 转发是活的；外层一旦是这种半死
			// 状态，内层每个端点都会握手超时，日志却写着「外层已上线」，完全
			// 误导排查。严格口径下 HTTPS 没跑完就判不过，只剩 ICMP 复核能救。
			outerOK := false
			if _, _, passed := egressProbeReasonStrict(ctx, tn, o.VerifyTimeout, true); passed {
				outerOK = true
			} else if st := tn.stack(); st != nil {
				if _, loss, _ := st.tunnelPing(4, o.VerifyTimeout); loss < 1 {
					outerOK = true
					o.report(fmt.Sprintf("外层 %s 的 /meta 被拒，但隧道内 ICMP 有回包，判为可用", ep))
				}
			}
			if !outerOK {
				o.report(fmt.Sprintf("外层 %s 握手成功但数据面不通，换下一个", ep))
				continue
			}
			localStr := acct.IPv4
			if o.IPv6 && acct.IPv6 != "" {
				localStr = acct.IPv6
			}
			local, perr := netip.ParseAddr(localStr)
			if perr != nil {
				tn.Close()
				outerAcct = nil
				return nil, fmt.Errorf("外层设备缺 %s 地址：%v", famName(o.IPv6), perr)
			}
			o.report(fmt.Sprintf("外层 %s 端点 %s 已上线（外层 MTU %d，内层 MTU %d）",
				run.name, ep, tunnelMTUFor(false, tunMTU), tunnelMTUFor(true, tunMTU)))
			return &nest{tunnel: tn, net: tn.stack().tnet, local: local, endpoint: ep}, nil
		}
	}
	tn.Close()
	outerAcct = nil
	return nil, fmt.Errorf("外层隧道没有可用端点")
}

// dialWWarp 是 wwarp 的拨号入口：先外层后内层。内层隧道复用 dialWGTunnel 的
// 完整「握手 + 数据面验证」流程；只有外层隧道的生命周期要跟着内层 Session 走，
// 所以在拨成功后把它挂到 Session 上，由 Session.Close 一并回收。
func dialWWarp(ctx context.Context, o Options) (*Session, error) {
	ost, err := dialOuter(ctx, o)
	if err != nil {
		return nil, err
	}
	outer = ost
	teardown := func() {
		outer = nil
		ost.tunnel.Close()
		outerAcct = nil
	}

	inner := o
	inner.Proto = o.InnerProto
	if inner.Proto == "" {
		inner.Proto = protoWG
	}
	run, err := protoRunFor(inner.Proto)
	if err != nil {
		teardown()
		return nil, err
	}
	o.report(fmt.Sprintf("外层已就绪（%s），在内层 %s 上选点…", ost.endpoint, inner.Proto))

	s, err := dialWGTunnel(ctx, inner, run)
	if err != nil {
		teardown()
		return nil, fmt.Errorf("内层失败（外层 %s 已按严格口径验证通过）: %w", ost.endpoint, err)
	}
	s.outer = ost
	return s, nil
}

// tunnelBind 是一个 conn.Bind：它的 socket 开在外层隧道的 netstack 里，而不是
// 主机上，这正是「把一条 WARP 套进另一条 WARP」的关键。形状和 deviceBind 一样，
// 区别是这里用的是 netstack 的 UDPconn（普通 net.PacketConn，没有 AddrPort 读写对）。
type tunnelBind struct {
	nest *nest
	conn net.PacketConn
}

func newTunnelBind(n *nest) *tunnelBind { return &tunnelBind{nest: n} }

func (b *tunnelBind) Open(uint16) ([]conn.ReceiveFunc, uint16, error) {
	// 绑隧道地址而不是通配：gvisor 对绑在 0.0.0.0 的 socket 选不出路由，
	// 每一次发送都会报 "network is unreachable"。
	laddr := netip.AddrPortFrom(b.nest.local, 0)
	c, err := b.nest.net.ListenUDPAddrPort(laddr)
	if err != nil {
		return nil, 0, err
	}
	b.conn = c
	actual := uint16(c.LocalAddr().(*net.UDPAddr).Port)
	return []conn.ReceiveFunc{b.receive}, actual, nil
}

func (b *tunnelBind) receive(bufs [][]byte, sizes []int, eps []conn.Endpoint) (int, error) {
	n, addr, err := b.conn.ReadFrom(bufs[0])
	if err != nil {
		// 与 deviceBind 同一契约：读错误结束设备接收 goroutine，唯一预期的是
		// socket 关闭（net.ErrClosed）。
		return 0, net.ErrClosed
	}
	ua, ok := addr.(*net.UDPAddr)
	if !ok {
		return 0, net.ErrClosed
	}
	sizes[0] = n
	eps[0] = &sourceEndpoint{dst: ua.AddrPort()}
	return 1, nil
}

func (b *tunnelBind) Send(bufs [][]byte, ep conn.Endpoint) error {
	dst := net.UDPAddrFromAddrPort(ep.(*sourceEndpoint).dst)
	for _, buf := range bufs {
		if _, err := b.conn.WriteTo(buf, dst); err != nil {
			return err
		}
	}
	return nil
}

func (b *tunnelBind) ParseEndpoint(s string) (conn.Endpoint, error) {
	addr, err := netip.ParseAddrPort(s)
	if err != nil {
		return nil, err
	}
	return &sourceEndpoint{dst: addr}, nil
}

func (b *tunnelBind) Close() error {
	if b.conn == nil {
		return nil
	}
	return b.conn.Close()
}

func (b *tunnelBind) SetMark(uint32) error { return nil }

func (b *tunnelBind) BatchSize() int { return 1 }
