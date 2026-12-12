package com.xiaohe.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.content.pm.ServiceInfo
import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import java.io.File
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * 常驻服务：系统 VPN 与会话的主人。
 *
 * 桌面版把「守护」做成 detach 的子进程（health.go 的 spawnHealthGuard 再 spawn
 * 自己）。Android 上 os.Executable() 指向 apk 内部不可执行的路径，那套方案必须
 * 整体丢掉 —— 换成「前台 Service 持有 Engine + VpnService 建 tun」。
 *
 * 这一版的核心变化：**连接 = 真的建立系统 VPN**。之前只有进程内的 gVisor 隧道，
 * 系统 VPN 根本没起来，手机上其它应用一个字节都不走它 —— 界面显示「已连接」而
 * 状态栏没有 VPN 钥匙，就是那个状态。现在顺序是：
 *
 *   装 socket protector → VpnService.Builder.establish() → 把 fd 交给引擎
 *   → 引擎用 OS tun 做数据面 → 隧道内验证出口
 *
 * 任何一步失败都直接报错收摊，绝不留下「显示已连接但没路由」的假成功。
 */
class WarpVpnService : VpnService() {

    companion object {
        const val ACTION_CONNECT = "com.xiaohe.vpn.action.CONNECT"
        const val ACTION_DISCONNECT = "com.xiaohe.vpn.action.DISCONNECT"
        /** 已连接时换协议：不退出前台服务，只把引擎会话换成新协议重连。 */
        const val ACTION_SWITCH_PROTO = "com.xiaohe.vpn.action.SWITCH_PROTO"
        const val EXTRA_PROTO = "proto"
        const val EXTRA_ENDPOINT = "endpoint"
        const val EXTRA_PSIPHON = "psiphon"
        const val EXTRA_OPENVPN = "openvpn"

        private const val NOTIF_ID = 1001
        private const val CHANNEL_ID = "vpn-state"

        /** 隧道里用的设备地址（Cloudflare WARP 会给设备一个 172.16.0.2/32）。 */
        private const val TUN_ADDR_V4 = "172.16.0.2"
        /**
         * tun v6 地址的**兜底**（拿不到账号地址时用）。首选是 WARP 账号注册到的
         * v6 地址（见 [tunIPv6Address]）：WireGuard 按源地址认设备（cryptokey
         * routing），内层包源地址不是账号地址会被对端丢弃 —— 旧代码一直用这个
         * ULA 地址，就是「开了 IPv6、::/0 进了隧道、v6 照样不通」的根因。
         */
        private const val TUN_ADDR_V6 = "fd00:1:fd00:1:fd00:1:fd00:1"

        /**
         * IPv6 要求接口 MTU 至少 1280（内核 IPV6_MIN_MTU）。
         *
         * 在更小的 MTU 上 `ip addr add <v6>` 直接 EINVAL，Android 侧就是
         * `Vpn.jniSetAddresses: Cannot set address`，而且整个 establish 一起失败。
         * OpenVPN 出口（1160）与 MASQUE 走 v6 传输时（1160）都低于这条线 ——
         * 2026-11-24 真机日志里每次连接第一次 establish 必失败、白建一次 tun，
         * 根因就是它（不是「上一个接口残留了同一个地址」）。
         */
        private const val IPV6_MIN_MTU = 1280

        /**
         * 已知会被 leak 测试判成「DNS 泄露」的国内公共解析器。
         *
         * 不按网段判断（大陆网段表可能还没下载、而且会误伤用户自己搭的解析器），
         * 只列这些「一定会把查询落到国内」的公共地址。用户如果确实想用它们，把
         * 设置里的「DNS 防泄漏」关掉即可 —— 那时候列表原样下发。
         */
        private val LEAKY_RESOLVERS = setOf(
            "223.5.5.5", "223.6.6.6",           // 阿里
            "114.114.114.114", "114.114.115.115", // 114DNS
            "119.29.29.29", "182.254.116.116", "182.254.116.117", // DNSPod
            "180.76.76.76",                    // 百度
            "1.2.4.8", "210.2.4.8",            // 世纪互联/CNNIC
            "117.50.10.10", "117.50.11.11",    // 下一代
            "52.80.66.66", "101.226.4.6", "123.125.81.6", // 电信/联通/百度
            "180.184.1.1", "180.184.2.2",      // 字节
            "218.30.118.6", "202.96.128.86", "202.96.134.133", // 各地电信
        )

        /**
         * Psiphon packet tunnel 的 MTU（tunnel-core 的 DEFAULT_MTU）。
         *
         * Psiphon 会往 tun 写最多 1500 字节的包，而内核会按接口 MTU 丢弃过大的包 ——
         * 接口 MTU 设 1280 时表现为「连上了、小请求通、稍微一大就断」。所以走
         * Psiphon 出口时，系统 tun 必须用它的 MTU；基础隧道在 netstack 里，
         * 不受这个值影响。
         */
        private const val PSIPHON_TUN_MTU = 1500

        /**
         * MASQUE（CONNECT-IP）的系统 tun MTU，按**传输地址族**分开。
         *
         * 每个 IP 包封装成一个 QUIC DATAGRAM：内层包 + contextID + DATAGRAM 帧头 +
         * QUIC 头 + UDP + IP。路径 MTU 决定了上限：
         *
         *   v4 路径 MTU 1500 → tun 1300，封装后约 1368，留 130 字节余量；
         *   v6 路径 MTU 1280 → tun 1160，封装后约 1228，留 50 字节余量。
         *
         * 以前一律 1200（按 v6 的最坏情况取），白白丢掉 8% 载荷 —— 在「一个包
         * 一次 syscall + 一次加密」的链路上，包数少 8% 就是实打实的 8%。Aether
         * （Rust + quiche）对应的取值是 1200…1350，同一量级。
         *
         * 引擎侧 masqueMTU() 的上限是同一组数（masqueMaxTunMTU / masqueMaxTunMTUV6），
         * 两边必须一致：内核按 Builder 的 MTU 切包，引擎按自己的 MTU 封装。
         */
        private const val MASQUE_TUN_MTU_V4 = 1300
        private const val MASQUE_TUN_MTU_V6 = 1160

        /** 当前设置下 MASQUE 该用哪个 tun MTU（v6 传输要留出 1280 的路径 MTU）。 */
        private fun masqueTunMtu(s: AppSettings): Int =
            if (s.ipv6) MASQUE_TUN_MTU_V6 else MASQUE_TUN_MTU_V4

        /**
         * WARP-in-WARP 的系统 tun MTU。
         *
         * 嵌套之后内层的每个 IP 包还要再套一层封装（`engine/warp/nest.go` 的
         * `nestedOverhead`），而外层 netstack 的 MTU 就是用户设置的那个值
         * （默认 1280）—— 内层的密文包一旦超过 1280，就被外层整包丢掉。
         *
         * 80 = 20 外层 IP + 8 外层 UDP + 16 WG 头 + 16 标签 + ≤15 载荷填充 + 余量。
         * **不能取 60**：那漏了 WG 的载荷填充（补齐到 16 的倍数），
         * 内层 1220 补到 1232 后加 60 就是 1292，照样超。
         *
         * **必须与引擎算出来的一致**：`newWGTunnel` 里 `mtu = tunMTU - nestedOverhead`。
         *
         * 真机（xhwarp-log-20261202-172949）：外层 wg 已上线、内层 13 个端点
         * 全部「握手成功、数据面不通」。握手包只有 ~150 字节能过，TLS 证书包是
         * 满尺寸，全被外层丢掉 —— 同一条链路在桌面 netstack 模式下是通的
         * （实测 10.7s 连上、出口 104.28.245.204），差别只有这一格 MTU。
         */
        private const val WWARP_NESTED_OVERHEAD = 80

        /**
         * OpenVPN 出口的系统 tun MTU。
         *
         * 服务端 tun-mtu 通常是 1500，但经 WARP 时外层 netstack MTU 只有 1280
         * （MSS 1240），一个内层包要再套 OpenVPN 头（长度 2 + opcode 1 + HMAC 20
         * + IV 16 + CBC 填充 ≤16 ≈ 55），所以内层最多 ~1185。
         *
         * 原来用 1400，每个包都被外层拆成 1240+160 两段 —— 包量和加密次数接近翻倍。
         * 现在取 1160，1 个包正好 1 个外层段。直连模式下这也是个稳妥值。
         */
        private const val OPENVPN_TUN_MTU = 1160

        /**
         * OpenVPN 出口时系统 tun 上用的**本机地址**（不是节点下发的那个）。
         *
         * 192.0.2.0/24 是 RFC 5737 的 TEST-NET-1（保留给文档），任何真实网络都不会
         * 分配，所以永远不会和物理网卡/运营商网段冲突。节点下发的 10.211.x.x 在
         * 引擎的包泵里做一对一替换（出去换源、回来换目的），对节点完全透明。
         *
         * 必须与 `engine/warp/openvpn.go` 的 `openVPNLocalSurrogate` 一致。
         */
        private const val OPENVPN_TUN_LOCAL = "192.0.2.111"

        /**
         * 订阅出口时系统 tun 的地址。
         *
         * 现在 tun 由**我们自己的 gVisor 栈**读写（tun2socks），本地地址就是它
         * 认的 172.16.0.2 —— 与普通 WARP 模式一致。mihomo 不再碰 tun
         * （它自带的 tun 在非 root Android 上必然失败）。
         */
        private const val SUB_TUN_V4 = "198.18.0.1"

        /**
         * 订阅模式的 tun MTU。
         *
         * 必须与 `subout.BuildConfig` 渲染给内核的 `tun.mtu` 一致（那里固定 1280）。
         * 两处都是「订阅链路能安全承载的最大 IP 包」：系统 tun → mihomo 出站 →
         * 节点传输（vless+ws+tls 等）→ 物理网卡，每层都有自己的包头余量。
         *
         * 只给订阅模式用：普通 WARP 模式的 MTU 由用户在设置里选（默认也是 1280），
         * 那是另一条链路（netstack 自己封装）。0.2.92 之前这里走 `s.mtu`，用户
         * 改过 MTU 设置就会与内核不一致 —— 内核按自己的值切包、接口按另一个值
         * 收，超过接口值的整包丢弃，表现为「小请求正常、下载/上传失败」。
         */
        private const val SUB_TUN_MTU = 1280

        /**
         * WARP 模式 + OpenVPN 原生出站时，交给 mihomo 的 tun 地址。
         *
         * 必须等于 `subout.BuildConfig` 写死的 `tun.inet4-address`（198.18.0.1/30）：
         * mihomo 不读 fd 上的地址，gVisor 收到「发往非自己地址」的包会直接丢弃。
         * 所以这里和订阅模式用同一套口径，只是「前置」从订阅节点换成了 WARP netstack。
         */
        private const val OPENVPN_WARP_TUN_V4 = SUB_TUN_V4

        /**
         * WARP + OpenVPN 原生出站的**出口前置** SOCKS 监听地址。
         *
         * 引擎（`connectNativeOpenVPNWARPMode`）会在它上面开一个本地 SOCKS5，
         * mihomo 的 `warp-bridge` 出站指向它 —— 所有节点与出口都经 WARP netstack
         * 拨出。端口写 0 让内核选空闲端口，避免上一个监听没收回时 bind 失败。
         *
         * 引擎侧的判据是 `tunFD > 0 && socksListen != ""`：写成 "" 会直接退回
         * 自研包泵（0.2.95 及之前就是这样，日志里 0 次原生出站）。
         */
        private const val OPENVPN_WARP_BRIDGE_LISTEN = "127.0.0.1:0"

        /** 看门狗多久看一次快照。 */
        private const val WATCHDOG_TICK_MS = 5_000L
        /** 自动重连的统计窗口与上限：5 分钟内最多 3 次。 */
        private const val RECOVER_WINDOW_MS = 5 * 60_000L
        private const val RECOVER_MAX = 3

        /**
         * 「停内核」最长等多久，超时就强制关 tun fd。
         *
         * mihomo 的 Shutdown 要等所有连接的协程收尾。订阅节点多、连接多时实测能
         * 拖到几十秒（日志停在 `Mihomo shutting down`），而系统 VPN 的 0.0.0.0/0
         * 路由在 fd 关闭前一直有效 —— 这段时间整机断网，表现就是用户说的
         * 「显示未连接，但上不了网，只能杀进程」。
         *
         * 2 秒足够正常收尾（内核对已断开的连接是立即返回的），只在真的卡住时兜底。
         */
        private const val KERNEL_STOP_WATCHDOG_MS = 2_000L

        /**
         * 一次连接最多交多少个候选给引擎。
         *
         * 引擎单轮只试 5 个，但会跳过 10 分钟内失败过的节点，所以给足 24 个才能覆盖
         * 「同国同类全挂 → 同国其他类 → 别的国家」这条阶梯，而不至于卡在同一批。
         */
        private const val OPENVPN_CANDIDATE_CAP = 24

        /**
         * 一次点击最多试几个节点（每个节点一次 connect、一次 establish）。
         *
         * 原来是「一次 connect 里引擎连试 5 个」，真机日志显示进程总是在同一次连接
         * 的第 3~5 次建立系统 VPN 之后直接消失（0.2.4 第 5 次、0.2.5 第 4 次/第 3 次）。
         * 改成一次只建一次系统 VPN，并把单次点击的上限压到 3，先把「反复 establish」
         * 这个变量摘掉；失败记忆还在（引擎侧 10 分钟），下次点击自然会换别的节点。
         */
        private const val OPENVPN_MAX_TRIES = 3

        /**
         * 出口测速要下载的字节数 —— 与电脑版 `openvpnSpeedProbeBytes` 一致（512 KiB）。
         *
         * 电脑版的注释写得很清楚：通用验证那档 128 KiB 会被 TCP 慢启动主导，
         * 分不出「真的快」和「只是没卡住」。同一个下载顺带喂速度排序。
         */
        private const val OPENVPN_SPEED_PROBE_BYTES = 512 * 1024

        /**
         * 测速的整体预算。超过就按「已经收到的字节 ÷ 实际耗时」算 ——
         * 100 KB/s 的节点跑完 512 KiB 要 5s，而 14 KB/s 的要 36s：不能为了
         * 量准一个慢节点让用户干等半分钟，8s 内拿到的量已经够分档。
         */
        private const val OPENVPN_SPEED_PROBE_BUDGET_MS = 8_000L

        /**
         * 测速并发流数。
         *
         * 单流在 200ms RTT 的跨境线路上被慢启动压到几十 KB/s，读数只有真实能力的
         * 一小部分 —— 于是「自动选最快」实际是在按错误读数挑节点。4 条并发能在一
         * 两秒内打满带宽，代价是 4 × 512 KiB 的流量。
         */
        private const val SPEED_PROBE_STREAMS = 4

        /**
         * 速度地板：低于它换下一个中继。
         *
         * 与 [NodeSpeedStore.MIN_BPS] 是**同一个数**，必须同源：排序里的「快/慢」
         * 分档和这里「要不要换掉」讲的是同一件事，两边一旦不同就会出现
         * 「排序认为它慢、连接时却保留」这种自相矛盾的行为（0.2.9 就是这样）。
         *
         * 100 KB/s（约 0.8 Mbps）：真机实测 VPN Gate 家宽多在 50–100 KB/s，
         * 低于它的基本就是「连上了但页面在爬」。
         */
        private const val OPENVPN_MIN_BPS = NodeSpeedStore.MIN_BPS

        /**
         * 连着几个中继都偏慢之后就不再因速度换点（电脑版 `openvpnSpeedRetries`）。
         *
         * 慢总比连不上强：换到第 3 个还是慢，说明这段网络里 VPN Gate 就这样，
         * 再换只是把用户的等待时间翻倍。
         */
        private const val OPENVPN_SPEED_RETRIES = 2

        /**
         * 等一次连接出结果的上限。
         *
         * 以前是 6 分钟，而且超时后「交给看门狗继续观察」—— 引擎卡在
         * Psiphon 单例 / 上游验证时，界面就整整 6 分钟停在「连接中」，用户看到
         * 的就是「卡死了」：按钮没反应、日志不动、系统 VPN 图标还亮着。
         * 0.2.60 一度压到 100 秒，结果赛风「两轮上游各 60s + 建隧道」还没
         * 跑完就被强制收尾，用户看到的是「为什么停止，还有很多没完成」。
         * 现在给 200 秒：赛风引擎侧总预算 150s、单轮建隧道窗口最多 60s，加一点
         * 收敛余量；订阅出口 150s 也在范围内。「不卡死」靠每 10 秒进度日志 +
         * 点断开随时取消，而不是靠掐短预算。
         * 到点才断开引擎并由 connectLoop 走失败收尾，tun 与前台服务一起收掉。
         */
        private const val CONNECT_OUTCOME_TIMEOUT_MS = 200_000L
    }

    private var tunFd = -1

    /**
     * 本地 DNS 分流器（0.2.118 起，绕过大陆模式专用）。
     * 每轮连接重建（CN 表可能已更新，成员判定要新鲜的）；服务停时在 shutdown() 里停掉。
     */
    private var dnsSplitter: DnsSplitter? = null

    /**
     * 系统 tun 的唯一持有者。
     *
     * 2026-11-03 之前是 `pfd.detachFd()` 把裸 fd 交给 Go，由 Go 关；真机上换点几次
     * 之后稳定 SIGABRT：
     *
     *   fdsan: failed to exchange ownership of file descriptor: fd 193 is owned by
     *   unique_fd 0x..., was expected to be unowned
     *
     * 也就是同一个 fd 被两边各记了一份所有权。现在反过来：**ParcelFileDescriptor
     * 自己持有、自己关闭**（[closeTun]），引擎只借用读写、绝不 close（见
     * engine/warp/pktfile_android.go）。Java 层 catch 不到 native abort，所以这
     * 类问题只能从所有权上根治，不能靠 try/catch。
     */
    private var tunPfd: ParcelFileDescriptor? = null

    /**
     * 保护 [tunPfd] / [tunFd] 的读写。
     *
     * 建 tun 的路径有两条：主线程（普通连接）和 Go 的连接 goroutine
     * （Psiphon/OpenVPN 的 TunProvider 回调）；关 tun 的路径也有多条
     * （断开、失败收尾、看门狗重连、取消）。以前两边都能同时读写这两个字段：
     * 同一个 PFD 被 close 两次就是 fdsan 的
     * `failed to exchange ownership of file descriptor ... was expected to be unowned`，
     * Java 层 catch 不到、直接 SIGABRT。加锁后「取走 pfd」是原子的，只有一个
     * 线程能拿到非 null 的引用去 close。
     */
    private val tunLock = Any()

    /**
     * 清理用的进程级作用域：**不随服务 onDestroy 取消**。
     *
     * mihomo 的 Shutdown 会等上百个节点的连接收尾，在主线程等就是 ANR/闪退
     * （真机 2026-11-14：点断开后日志停在 `Mihomo shutting down`，进程直接没了）。
     * 所以断开/失败路径把「停内核 → 关 fd」放这里跑，顺序仍然是先停内核再关 fd
     * （sing-tun 对着已关闭的 fd 读写会刷一串 "use of closed file"）。
     */
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 收尾是否已经开始。
     *
     * [onRevoke] 和 [onDestroy] 在系统撤销授权时**都会**被调用，真机日志里
     * `[app] 正常退出…` 每次成对出现两遍。重复跑一遍 disconnect/closeTun 本身
     * 无害（都幂等），但会重复写「正常退出」标记 —— 那是 CrashGuard 判断
     * 上次是否正常结束的唯一依据，不该被写两次。
     */
    private var shuttingDown = false

    /**
     * 关闭系统 tun（幂等）。只有这里关 —— 引擎侧一律不关。
     *
     * [sync] = true：建新 tun 之前调用，必须等旧 fd 真正关掉（否则旧接口还占着
     * 地址，新的 establish 会 `Cannot set address`）。换 tun 频率低，可以等。
     * [sync] = false：断开/失败/取消路径，主线程不能等内核 Shutdown（ANR）。
     */
    private fun closeTun(sync: Boolean = false) {
        val engine = EngineBridge.peek()
        val p = synchronized(tunLock) {
            val cur = tunPfd
            tunPfd = null
            tunFd = -1
            cur
        } ?: return
        val stopKernel = {
            engine?.let { e ->
                runCatching { e.stopSubExit() }
                // 会话状态也要收回去，否则断开后首页还显示「已连接」。
                runCatching { e.markSubExitStopped() }
            }
        }
        if (sync) {
            stopKernel()
            runCatching { p.close() }
        } else {
            cleanupScope.launch {
                // 顺序仍然是「先停内核、再关 fd」（sing-tun 对着已关闭的 fd 读会刷
                // 一串 "use of closed file"），但**绝不能让 fd 等停内核等到天荒地老**。
                //
                // 真机现场（2026-11-29，用户报「点断开/连接失败后显示未连接，但上
                // 不了网，只能杀进程」）：mihomo 的 Shutdown 要等上百条订阅节点连接
                // 收尾，日志停在 `Mihomo shutting down` 之后几十秒都收不完；而
                // p.close() 排在它后面 —— fd 一直没关，系统 VPN 的 0.0.0.0/0 路由
                // 还在，包全被塞进这个没有读者的 tun，整机断网。
                //
                // 看门狗兜底：超过 KERNEL_STOP_WATCHDOG_MS 还没停完就强制关 fd。
                // 正常情况（内核几毫秒就放手）它根本不会触发，所以平时没有日志噪音。
                val watchdog = launch {
                    delay(KERNEL_STOP_WATCHDOG_MS)
                    EngineBridge.note(
                        "[vpn] 停内核超过 ${KERNEL_STOP_WATCHDOG_MS}ms 仍未完成，" +
                            "强制关闭 tun fd（否则系统 VPN 残留会让整机断网）"
                    )
                    // close() 幂等：这里关掉后下面那次就是空操作。
                    runCatching { p.close() }
                }
                try {
                    stopKernel()
                } finally {
                    watchdog.cancel()
                    runCatching { p.close() }
                }
            }
        }
    }

    /**
     * 本次进程里第几次为 OpenVPN 出口 establish。
     *
     * 2026-11-01 真机就是死在这里：日志停在「第 5 次建立系统 VPN 成功」之后、
     * 出口验证之前，进程直接没了。次数要写进日志才能看出「是不是反复 establish
     * 把进程搞死的」—— 同一次连接里每换一个节点就会重新 establish 一次。
     */
    private var tunEstablishCount = 0

    /** 自动重连用的协程作用域（随服务销毁回收）。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watchdog: Job? = null

    /**
     * 当前这一轮「拨号 + 出口测速/换点」的协程。
     *
     * 必须单独持有句柄：`e.connect()` 是异步的（Engine.Connect 起 goroutine 就
     * 返回），所以连接流程本身是个长任务；用户点断开或看门狗重连时，要把上一轮
     * 还在等结果的协程取消掉，否则它会接着把刚断开的东西又连回去。
     */
    private var connectJob: Job? = null

    /**
     * 订阅出口那一轮（与 [connectJob] 指向同一个 Job，单独持有便于串行等待）。
     *
     * `startSubExit` 是 gomobile 的阻塞调用，取消协程停不下来。两轮并发会各起
     * 一个 mihomo 抢同一个 tun（真机日志：fd 217 与 fd 211 两个 Tun adapter
     * 同时存在，DoH 全部超时）。所以新一轮必须等旧一轮真正返回。
     */
    private var subExitJob: Job? = null

    /**
     * 本轮连接的「代数」。每次 [startConnect] 都 +1；断开、热切换、看门狗重连也会
     * 主动 +1 让上一轮失效。
     *
     * 必须有这个：Psiphon / OpenVPN 是「上游就绪后由 Go 回调建系统 VPN」的两段式，
     * 用户点断开时 Go 那条 goroutine 还在跑。旧代码只打印「连接已取消」就 return，
     * 结果回调随后照样 establish()，tun fd 和状态栏 VPN 图标全留下来（真机日志
     * 2026-11-14：`连接已取消` 之后紧跟 `系统 VPN 已启用 tun fd=225`）。
     * 用代数区分「这一轮的收尾」和「新一轮已经开始」，避免旧协程把新连接杀掉。
     */
    @Volatile
    private var connectGeneration = 0L

    /**
     * 是否允许 Go 侧的 TunProvider 回调建系统 VPN。
     *
     * 取消/失败/断开后必须置 false：回调发生在别的线程，光取消协程拦不住它。
     * 这也是 fd 反复 establish、fdsan SIGABRT 的温床。
     */
    @Volatile
    private var allowTunEstablish = false

    /**
     * 「连接前预注册账号」那一轮协程。
     *
     * 它跑在 connectJob 之前（账号必须先于建 tun 注册），所以不能只取消
     * connectJob：连点两次时两个 prepareAccounts 会并发打注册接口，后一个
     * startConnect 又会覆盖前一个的代数。必须单独持有并取消。
     */
    private var prepareJob: Job? = null

    /** 让上一轮连接立即失效（取消协程、禁止再建 tun），用于断开/热切换/重连前。 */
    private fun invalidateConnect(cancelJob: Boolean = true) {
        connectGeneration++
        allowTunEstablish = false
        prepareJob?.cancel()
        prepareJob = null
        if (cancelJob) {
            connectJob?.cancel()
            connectJob = null
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 只有「进程里还没有引擎」才可能是全新进程（例如系统重新拉起前台服务）：
        // 这种情况补一条启动标记，否则闪退后重开只剩断掉的日志，看不出边界。
        if (EngineBridge.peek() == null) CrashGuard.markStart(this, "Service")
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                shutdown()
                return START_NOT_STICKY
            }
            ACTION_CONNECT -> {
                startForegroundSafely(getString(R.string.notif_connecting))
                startWatchdog()
                // **复位「正在收尾」标记**（0.2.100）。
                //
                // shuttingDown 是一次性的：shutdown() 里置 true，之后**再也不会清**。
                // 正常路径下服务会被 stopSelf() 销毁、下次是全新实例，所以看不出问题。
                // 但 stopSelf() 不保证立刻销毁：如果紧接着又来一条
                // startForegroundService（用户点完断开马上又点连接，或者系统把服务
                // 重新拉起），Android 会**复用同一个实例** —— 此时 shuttingDown 仍是
                // true，用户之后点断开时 shutdown() 在第一行就 return，
                // 表现就是「点断开完全没反应」，连点几次之后只能杀进程。
                // 真机反馈（2026-12-02）：「点击连接进行断开，没有任何反应，
                // 多次点击之后软件就闪退，像卡死了一样」。
                if (shuttingDown) {
                    shuttingDown = false
                    EngineBridge.note("[vpn] 上一次收尾未完成，已复位（本次重新连接）")
                }
                // 连点两次会进来两条 ACTION_CONNECT：先让上一轮失效，否则两个
                // prepareAccounts/connect 协程会同时跑，抢同一个 tun / 状态机。
                invalidateConnect()
                val proto = intent.getStringExtra(EXTRA_PROTO) ?: SettingsStore.load(this).proto
                // 账号必须在建 tun **之前**注册好：系统 VPN 一建立，DNS 查询就被
                // 路由进还没通的隧道，注册域名会解析失败（真机日志里 MASQUE 就卡
                // 在这一步：lookup api.cloudflareclient.com: no such host）。
                prepareJob = scope.launch {
                    withContext(Dispatchers.IO) {
                        EngineBridge.prepareAccounts(this@WarpVpnService, proto)
                    }
                    startConnect(intent)
                }
                return START_NOT_STICKY
            }
            ACTION_SWITCH_PROTO -> {
                // 热切换：服务不退出、通知不重建，只换引擎里那条隧道。
                startForegroundSafely(getString(R.string.notif_connecting))
                // 与 ACTION_CONNECT 同一件事：收尾标记必须复位，否则下一次
                // 「点断开」会被 shutdown() 的第一行吃掉（见那边的说明）。
                shuttingDown = false
                switchProto(intent)
                return START_NOT_STICKY
            }
            else -> {
                // 没有任何指令就进来了（例如系统重建服务）：绝不擅自建立 VPN。
                // 建 VPN 必须是用户点出来的动作，这也是 START_NOT_STICKY 的理由。
                EngineBridge.note("[vpn] 收到空指令，未做任何事")
                return START_NOT_STICKY
            }
        }
    }

    /**
     * 协议热切换。
     *
     * 安卓没有「换一条隧道但系统 VPN 不动」的接口 —— 协议变了就必须重建 tun
     * （MASQUE 用 1300 的 MTU、Psiphon 用 1500、其它用设置里的值）。所以这里的
     * 「热」是指：**服务不退出、通知不重建、用户不用先点断开**，只把引擎里的
     * 会话换掉，再用新协议连一次。整个过程约 1–3 秒。
     */
    private fun switchProto(intent: Intent) {
        val e = EngineBridge.peek()
        if (e == null) {
            startConnect(intent)
            return
        }
        val target = intent.getStringExtra(EXTRA_PROTO) ?: SettingsStore.load(this).proto
        EngineBridge.note("[vpn] 协议热切换 → $target")
        invalidateConnect()
        runCatching { e.disconnect() }
        runCatching { e.setVPNState(false) }
        EngineBridge.refresh(e)
        scope.launch {
            // 等状态机回到 idle（最多 3 秒）；startConnect 内部还有一次 awaitIdle 兜底。
            val deadline = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < deadline) {
                EngineBridge.refresh(e)
                val st = EngineBridge.state.value.state
                if (st == "idle" || st == "error") break
                delay(100)
            }
            startConnect(intent)
        }
    }

    private fun startConnect(intent: Intent?) {
        val e = EngineBridge.engineOrCreate(this)
        val s = SettingsStore.load(this)
        // 本轮代数：所有异步收尾（取消、异常、订阅出口）都要带上它，
        // 只有「还是当前这一轮」才有权关 tun / 停服务。
        val generation = ++connectGeneration
        allowTunEstablish = true
        // 正在跑节点测速 / 刷新节点时先停掉：它们会临时把引擎的全局 tunFD 清 0
        // 再恢复，与本轮建链并发就会互相覆盖（表现：握手成功但数据面不通）。
        runCatching { e.cancelLongTask() }

        // 坑：getBooleanExtra 返回的是**非空** Boolean —— intent 没带这个 extra 时
        // 它给的是默认值 false，`?: s.psiphon` 这两条分支永远不会走到 Elvis 后面，
        // 结果就是「Psiphon 出口」开关开了也一直是 false（开关看起来完全无效）。
        // 必须用 hasExtra 区分「intent 没带」（退回本地设置）与「intent 明确说是
        // false」（用户刚关掉）。proto 用 getStringExtra 是可空的，本没这个坑，
        // 但保持同一种写法，免得以后再踩。
        val proto = if (intent?.hasExtra(EXTRA_PROTO) == true) {
            intent.getStringExtra(EXTRA_PROTO) ?: s.proto
        } else {
            s.proto
        }
        val psiphon = if (intent?.hasExtra(EXTRA_PSIPHON) == true) {
            intent.getBooleanExtra(EXTRA_PSIPHON, false)
        } else {
            s.psiphon
        }
        val openvpn = if (intent?.hasExtra(EXTRA_OPENVPN) == true) {
            intent.getBooleanExtra(EXTRA_OPENVPN, false)
        } else {
            s.openvpn
        }
        EngineBridge.note(
            "[vpn] 本次连接：协议=$proto，Psiphon 出口=$psiphon，OpenVPN 出口=$openvpn"
        )

        // 1) 先装 socket 排除器，必须在 establish 之前：系统 VPN 一建立，
        //    隧道自己发往 Cloudflare 的 UDP 就会被自己的 VPN 抓回去，
        //    握手包出不去，表现是「已连接但打不开网页」。
        //    OpenVPN 模式同样需要：它的外层连接跑在 WARP netstack 里，
        //    那些 socket 必须在系统 VPN 建起来之前就被排除。
        EngineBridge.installProtector(this, this)

        // DNS 分流（0.2.118）：绕过大陆下先起本地分流器，建 tun 时系统 DNS 指向它。
        // 仅代理没有系统 tun、订阅模式由 mihomo 内核管 DNS，都不启动。
        if (shouldSplitDns(s)) {
            dnsSplitter?.stop()
            dnsSplitter = DnsSplitter(
                protectSocket = { sock -> runCatching { protect(sock) }.getOrDefault(false) },
                isCNAddress = buildCNMembership(),
                onLog = { EngineBridge.note(it) },
            )
            dnsSplitter?.start()
        } else {
            dnsSplitter?.stop()
            dnsSplitter = null
        }

        if (s.isProxyMode) {
            // 2) 仅代理：**不建系统 VPN**。tun fd 传 0，引擎退成 netstack，并把
            //    本地 SOCKS5 开在设置里的地址上（0.0.0.0 = 允许局域网访问）。
            e.setTunFD(0)
            e.setVPNState(false)
            e.setTimeout(s.timeoutSec.toLong())
            e.setSocksListen(s.proxyListenAddr())
            EngineBridge.note("[vpn] 代理模式：监听 ${s.proxyListenAddr()}，不建立系统 VPN")
            EngineBridge.refresh(e)
        } else if (s.isSubscription && psiphon) {
            // 2) 订阅模式 + 赛风：mihomo 接管系统 tun（BypassCN / fake-ip / 去 QUIC / 多节点管理），
            //    Psiphon 作为本地多隧道 SOCKS5 池（TunnelPoolSize=3, SSHChannelWindowSize=128）挂在出口，
            //    与电脑版同一结构。
            val fd = establishTunForMihomo(s, proto)
            if (fd < 0) {
                EngineBridge.note("[vpn] 系统 VPN 建立失败（未授权或被系统拒绝），已中止连接")
                e.setVPNState(false)
                EngineBridge.refresh(e)
                stopForegroundCompat()
                stopSelf()
                return
            }
            e.setTunFD(fd.toLong())
            e.setVPNState(true)
            e.setTimeout(s.timeoutSec.toLong())
            e.setSocksListen("")
            EngineBridge.installTunProvider(this, null)
            EngineBridge.note(
                "[vpn] 订阅模式 + 赛风：mihomo 接管 tun（fd=$fd），赛风多隧道 SOCKS 池出站"
            )
            EngineBridge.refresh(e)
        } else if (s.isSubscription && openvpn) {
            // 2) 订阅模式 + OpenVPN（0.2.92 起走 mihomo 原生 openvpn 出站）：
            //    **tun 由内核接管，所以必须在这里提前建**。
            //
            //    老路径（自研包泵）不能提前建，因为 OpenVPN 是路由式隧道：服务端
            //    按它 PUSH_REPLY 下发的 ifconfig 地址（10.x.x.x/24）回程，用别的
            //    地址建 tun 会让回程包死在服务端路由里。地址只有握手之后才知道，
            //    所以老路径要等 TunProvider 回调再建。
            //
            //    原生出站把这件事收进内核了：它自己 newIPStack(push.Prefixes, mtu)
            //    在进程内实现服务端下发的地址，**完全不依赖系统 tun 的 ifconfig**。
            //    系统 tun 只是「把 App 的包喂给 mihomo」的入口，地址用订阅模式的
            //    198.18.0.1/30 即可 —— 与纯节点订阅模式完全一样。
            //    这样也免掉了「先握手、再要求系统建 tun」这一轮往返。
            val fd = establishTun(s, false, proto, forMihomo = true)
            if (fd < 0) {
                EngineBridge.note("[vpn] 系统 VPN 建立失败（未授权或被系统拒绝），已中止连接")
                e.setVPNState(false)
                EngineBridge.refresh(e)
                stopForegroundCompat()
                stopSelf()
                return
            }
            e.setTunFD(fd.toLong())
            e.setVPNState(true)
            e.setTimeout(s.timeoutSec.toLong())
            e.setSocksListen("")
            // OpenVPN 出站不需要 TunProvider：它不向系统要网卡。显式清掉，
            // 避免上一轮（老路径或赛风）留下的回调被误用。
            EngineBridge.installTunProvider(this, null)
            EngineBridge.note(
                "[vpn] 订阅模式 + OpenVPN：mihomo 原生出站接管 tun（fd=$fd），" +
                    "出口自带握手/保活/自动重连"
            )
            EngineBridge.refresh(e)
        } else if (psiphon) {
            // 2) Psiphon 出口：同样**不提前建 tun**。
            //
            // 以前这里是提前 establish 的，结果上游 WARP 的 UDP 在「系统 VPN 刚
            // 建立」的窗口里被丢：真机日志 14 个端点全是「握手成功、数据面不通」，
            // 同一时刻 OpenVPN 出口用同一条 awg 上游却是通的 —— 差别只有建 tun 的
            // 时机。现在改成上游就绪后由 psiphonTunProvider 回调建 tun。
            e.setTunFD(0)
            e.setVPNState(false)
            e.setTimeout(s.timeoutSec.toLong())
            // 本地代理 / 局域网共享：Psiphon 自己的 SOCKS 只绑回环，引擎会在
            // 出口就绪后另开一个面向用户的监听（链式经 Psiphon）。以前这里是
            // 直接写 ""，等于在 Psiphon 出口下彻底关掉了这个功能。
            e.setSocksListen(if (s.localProxy || s.proxyLan) s.proxyListenAddr() else "")
            EngineBridge.installTunProvider(this, psiphonTunProvider)
            EngineBridge.note("[vpn] Psiphon 出口：先建上游，就绪后再建系统 VPN")
            EngineBridge.refresh(e)
        } else if (openvpn && !s.isSubscription) {
            // 2) WARP 模式 + OpenVPN 出口（0.2.96 起与订阅模式一样走 mihomo 原生出站）。
            //
            //    **这里以前是 setTunFD(0)：那是自研包泵时代的前提。**
            //    老路径不能提前建 tun，因为 OpenVPN 是路由式隧道：服务端按
            //    PUSH_REPLY 下发的 ifconfig 地址（10.x.x.x/24）回程，用 WARP 的
            //    172.16.0.2 建 tun 会让回程包死在服务端路由里。
            //
            //    原生出站把这件事收进内核了（它自己 newIPStack(push.Prefixes, mtu)
            //    在进程内实现服务端下发的地址，完全不依赖系统 tun 的 ifconfig），
            //    系统 tun 只是「把 App 的包喂给 mihomo」的入口。
            //
            //    但 0.2.93 只改了引擎侧，这里仍是 setTunFD(0) → 引擎拿不到 fd，
            //    `connectOpenVPN` 的 `tunFD > 0 && socksListen != ""` 判据不成立，
            //    于是**永远退回自研包泵**。真机日志（2026-12-01 003553）的证据：
            //    9 次「数据面地址替换：tun 192.0.2.111 ↔ 节点 10.211.1.x」、
            //    0 次「原生出站」。用户反复反馈的「OpenVPN 出口速度很慢」
            //    （实测 339 / 333 / 745 / 245 / 83 / 281 / 290 / 256 KB/s，
            //    几乎全在 0.1–0.3 MB/s）就是自研包泵 + gVisor 外层单流的结果。
            //
            //    tun 地址必须用 **198.18.0.1/30**（与订阅模式同一套）：
            //    mihomo 的 tun 入站写死 inet4-address 198.18.0.1/30（见
            //    subout/config.go），用 172.16.0.2 会被 gVisor 静默丢弃。
            //
            //    **不提前建 tun**（0.2.121）：与赛风同款教训——提前 establish
            //    会让 WARP 前置的 UDP 在系统 VPN 建立窗口里被丢，真机
            //    2026-12-12 OpenVPN 模式 60s 三次握手全超时、同期直连与
            //    赛风（先上游后建 tun）都能握上。改成引擎建好 WARP 前置后
            //    经 openvpnNativeTunProvider 回调建 tun。
            e.setTunFD(0)
            e.setVPNState(false)
            e.setTimeout(s.timeoutSec.toLong())
            // **SOCKS 监听地址在这里是出口的前置**：引擎会在它上面开一个本地
            // SOCKS5，mihomo 的 socks5 出站（warp-bridge）指向它，所有节点与出口
            // 都经 WARP netstack 拨出。写 "" 会让原生分支直接不成立。
            //
            // 用回环 + 端口 0（内核选空闲端口）：这个监听只给 warp-bridge 用，
            // 不该暴露给用户；用户要的「本地代理/局域网共享」另有一条路。
            e.setSocksListen(OPENVPN_WARP_BRIDGE_LISTEN)
            EngineBridge.installTunProvider(this, openvpnNativeTunProvider)
            EngineBridge.note(
                "[vpn] WARP 模式 + OpenVPN：先建 WARP 前置，就绪后再建 tun" +
                    "（地址 $OPENVPN_WARP_TUN_V4/30），前置 SOCKS 在 $OPENVPN_WARP_BRIDGE_LISTEN"
            )
            EngineBridge.refresh(e)
        } else if (openvpn) {
            // 2) 兜底：既不是订阅也不是「WARP + OpenVPN」时仍走老路（自研包泵）。
            //
            //    这一支理论上不可达（上面两支已覆盖 openvpn 的全部组合），
            //    保留它是因为 `s.isSubscription` 与 UI 的出口开关在极端情况下
            //    可能短暂不一致；宁可退回能用的老路，也不要直接连不上。
            e.setTunFD(0)
            e.setVPNState(false)
            e.setTimeout(s.timeoutSec.toLong())
            e.setSocksListen(if (s.localProxy || s.proxyLan) s.proxyListenAddr() else "")
            EngineBridge.installTunProvider(this, openvpnTunProvider)
            EngineBridge.note("[vpn] OpenVPN 出口（老路径）：先握手拿地址，再建系统 VPN")
            EngineBridge.refresh(e)
        } else {
            // 2) 建系统 VPN。失败就明确报错，不进入连接流程。
            val fd = establishTun(s, psiphon, proto)
            if (fd < 0) {
                EngineBridge.note("[vpn] 系统 VPN 建立失败（未授权或被系统拒绝），已中止连接")
                e.setVPNState(false)
                EngineBridge.refresh(e)
                stopForegroundCompat()
                stopSelf()
                return
            }
            // tunFd 已在 establishTun 里随 pfd 一起交接，这里不要再写一次。
            e.setTunFD(fd.toLong())
            e.setVPNState(true)
            e.setTimeout(s.timeoutSec.toLong())
            // VPN 模式默认不开本地端口（整个系统已经走隧道）；但用户想要
            // 「局域网共享」——让同一 Wi-Fi 的电脑借这条隧道 —— 就需要一个监听在
            // 局域网上的 SOCKS5 入口，所以这里按设置决定。
            val socks = if (s.localProxy || s.proxyLan) s.proxyListenAddr() else ""
            e.setSocksListen(socks)
            if (socks.isNotEmpty()) {
                EngineBridge.note("[vpn] 本地代理已开启：$socks（局域网共享入口）")
            }
            EngineBridge.note(
                "[vpn] 系统 VPN 已启用（tun fd=$fd, MTU=${tunMtuFor(proto, psiphon, s)}）"
            )
            EngineBridge.refresh(e)
        }

        // 分流规则必须在订阅模式与普通连接启动前都下发（此前放在 isSubscription return 之后，
        // 导致订阅模式始终拿不到 rulePolicy / ruleText）。
        e.setPsiphonRegion(s.exitRegion)
        e.setRules(s.rulePolicy, effectiveEngineRuleText(s, s.ruleText))
        // 路由分组（Bowel 式）同样在连接前下发，订阅/WARP+出口模式渲染进内核。
        runCatching { e.setRouteGroups(com.xiaohe.vpn.ui.buildRouteGroupsPayload(s)) }
        // 出口国家回避（0.2.116）：只对 WARP 直连生效（引擎只在主 Dial 里传），
        // 关掉时传空串 = 不回避。订阅模式不走 WARP 直连，传了也没用。
        // 注意：Kotlin 侧调 setAvoidCountries 依赖新版 engine.aar（Go 侧
        // Engine.SetAvoidCountries），构建时代理须先重打 aar 再编 APK。
        e.setAvoidCountries(if (s.avoidCN) s.exitBlockedCountries else "")

        // 2.5) 订阅模式：tun 已经建好，交给内嵌 mihomo 接管，不再走 connectLoop。
        //
        //     数据路径（0.2.68 起与电脑版一致，**不经 WARP 直连**）：
        //       系统 tun → mihomo → 订阅节点（mihomo 绑物理网卡直连）
        //
        //     拉订阅此刻才做：引擎的订阅请求都带 VpnService.protect（不会被自己
        //     的 tun 抓走），节点域名的 DNS 解析也走 protect（直连 1.1.1.1）。
        if (s.isSubscription) {
            // 出口（赛风 / OpenVPN）在订阅模式下照样可用：tun 由出口自己建，
            // mihomo 只当「节点前置」的 SOCKS 载体（见上面的建 VPN 分支）。
            val subEgress = when {
                psiphon -> "psiphon"
                openvpn -> "openvpn"
                else -> ""
            }
            connectJob?.cancel()
            // 先取消上一轮订阅的 Go ctx（让它尽快从阻塞调用里返回），
            // 再在新协程里 join 旧一轮。两轮并发会起两个 mihomo 抢同一个 tun。
            runCatching { e.stopSubExit() }
            val prevSubExit = subExitJob
            EngineBridge.note(
                "[subout] 订阅模式：${SubSources.parse(s.subSources).size} 个订阅源" +
                    (if (subEgress.isNotEmpty()) " + ${if (psiphon) "赛风" else "OpenVPN"} 出口" else "") +
                    (if (!s.subNodeAuto && s.subSelectedNode.isNotBlank()) "，手选节点 ${s.subSelectedNode}" else "，自动选最快")
            )
            val job = scope.launch {
                if (prevSubExit != null && prevSubExit.isActive) {
                    EngineBridge.note("[subout] 等上一轮订阅收尾…")
                    prevSubExit.join()
                }
                try {
                    // 立刻转「连接中」：拉订阅 + 启内核要十几秒，这段必须有状态反馈。
                    runCatching { e.markSubExitConnecting() }
                    EngineBridge.refresh(e)
                    val iface = activeInterfaceName()
                    if (iface.isNotEmpty()) {
                        EngineBridge.note("[subout] 物理网卡 = $iface（内核直连节点绑它，避免被自己的 VPN 抓走）")
                    }
                    // 拉订阅 + 端到端验证可能要一分钟以上，全程静默
                    // 会被当成「卡死了」：每 10 秒报一次进度。
                    val progressJob = scope.launch {
                        var waited = 0
                        while (isActive) {
                            delay(10_000)
                            waited += 10
                            EngineBridge.note("[subout] 订阅模式连接中…已等待 ${waited}s（点断开可取消）")
                        }
                    }
                    val r = try {
                        withContext(Dispatchers.IO) {
                            // 第一步：准备节点。**有已测节点缓存就直接用**，不拉订阅
                            // （2026-11-28 用户：订阅导入/连接用很久，FlClash 几乎瞬间）。
                            // 引擎侧的 prepareSubNodes 会在命中缓存时直接返回本地已解析
                            // 好的完整配置（server 已是 IP），跳过「HTTP + YAML + 域名解析」。
                            val prep = runCatching { e.prepareSubNodes(s.subSources) }
                                .getOrElse { """{"ok":false,"error":"${it.message}"}""" }
                            val po = runCatching { JSONObject(prep) }.getOrNull()
                            if (po == null || !po.optBoolean("ok", false)) {
                                return@withContext "订阅模式失败：" +
                                    (po?.optString("error")?.ifBlank { null } ?: prep)
                            }
                            EngineBridge.note("[subout] ${po.optString("summary", "订阅就绪")}")
                            // 第二步：用解析好的节点启动 mihomo（直连）。
                            // 纯节点：mihomo 接管已有的 tun；带出口：mihomo 只当 SOCKS
                            // 前置（tun 由 Psiphon / OpenVPN 就绪后自己建）。
                            // tun fd 的副本由**引擎侧** dup（engine/tunfd_*.go）：
                            // mihomo 的 sing-tun 会在 Stop() 时 close 这个 fd，而
                            // 原始 fd 带 fdsan owner tag（ParcelFileDescriptor），
                            // 两边各关一次就是 2026-11-25 那次 SIGABRT。
                            // dup 必须用裸 syscall（Go 的 syscall.Dup）：dup 出来的
                            // 新号没有 owner tag，内核关它不会污染 fd 号复用。
                            // **OpenVPN 出口也把 tun 交给内核**（0.2.93 修正）。
                            //
                            // 以前这里是 `if (subEgress.isEmpty()) tunFd else 0L`，
                            // 把出口模式下的 tun 丢掉了 —— 那一刻的设计是「tun 由
                            // 出口自己建，mihomo 只当 SOCKS 前置」，也就是我们自己的
                            // 包泵那条老路：系统 tun ← 自研包泵 ← ovpn.Client ← 本地
                            // SOCKS ← mihomo ← 节点。
                            //
                            // 原生 openvpn 出站之后这条路就错了：出口是 mihomo 的
                            // 一个出站，它必须在同一个内核里、由内核的 tun 入站接流量。
                            // 传 0 会让内核不建 tun 入站，用户流量进不了 mihomo，
                            // 等于「换了原生出站却没人往它里面送包」。
                            //
                            // 原生出站带自己的 ipStack（newIPStack(push.Prefixes)），
                            // 不需要系统 tun 上有服务器下发的地址，所以这里直接给 fd 即可。
                            val subTun = tunFd.toLong()
                            val pickNode = if (s.subNodeAuto) "" else s.subSelectedNode
                            // **OpenVPN 出口必须先选节点**（2026-11-28 真机根因）。
                            //
                            // 订阅模式这条路是「一次性 return」，不经过 connectLoop ——
                            // 而 setOpenVPNExit 只写在 connectLoop 里。于是引擎的
                            // openvpnIDs 永远是空的，startSubMode 走到出口叠加时必定报
                            // 「OpenVPN 出口失败: 没有选择 OpenVPN 节点」。
                            //
                            // 日志铁证：同一次会话里用户刚测完 27 个节点、13 个能握手，
                            // 紧接着三次连接全是这一句。节点和网络都没问题，是我们根本没
                            // 把选中的节点交给引擎。
                            if (subEgress == "openvpn") {
                                // 注意：这里是 withContext 的 lambda，`this` 是 CoroutineScope，
                                // 不是 Context —— 必须写 this@WarpVpnService，否则编译不过。
                                // 节点列表只读一次盘：vpnGateNodes 要解析本地 JSON，重复调用纯浪费。
                                val ovNodes = EngineBridge.vpnGateNodes(this@WarpVpnService)
                                val ovIds = pickOpenVPNCandidates(s, ovNodes)
                                if (ovIds.isEmpty()) {
                                    return@withContext "订阅模式失败：没有可用的 OpenVPN 节点" +
                                        "（节点列表为空、地区无节点或选中节点已失效），" +
                                        "请到设置 → OpenVPN 出口里刷新或重选"
                                }
                                // 一个节点一次 establish：给引擎的候选按顺序排，
                                // 由引擎在同一个前置里换节点重试（见 connectOpenVPNWithUnderlay）。
                                val ordered = ovIds.take(OPENVPN_CANDIDATE_CAP)
                                val head = ordered.first()
                                val headLabel = nodeSlotLabel(ovNodes, head)
                                e.setOpenVPNExit(
                                    ordered.joinToString(",") { it.id },
                                    headLabel,
                                    head.cc,
                                )
                                EngineBridge.note(
                                    "[subout] OpenVPN 出口：候选 ${ordered.size} 个，第一个 " +
                                        "$headLabel（${head.country} ${head.ip}:${head.port}）"
                                )
                            } else {
                                // 非 OpenVPN 出口必须显式清空，否则上一轮选的节点会留着。
                                e.setOpenVPNExit("", "", "")
                            }
                            e.startSubMode(subTun, iface, pickNode, subEgress)
                        }
                    } finally {
                        progressJob.cancel()
                    }
                    EngineBridge.note("[subout] $r")
                    if (generation != connectGeneration) {
                        // 用户已断开/重连：这一轮的结论作废，绝不碰新会话的 tun。
                        EngineBridge.note("[subout] 本轮已被取消，丢弃订阅模式结果")
                        return@launch
                    }
                    if (!r.startsWith("订阅模式已启动")) {
                        runCatching { e.stopSubExit() }
                        runCatching { e.markSubExitStopped() }
                        allowTunEstablish = false
                        closeTun()
                        e.setVPNState(false)
                        EngineBridge.refresh(e)
                        stopForegroundCompat()
                        stopSelf()
                        return@launch
                    }
                    // 数据面由 mihomo 接管，不经过 Engine.connect，所以要显式把会话
                    // 置成「已连接」—— 否则首页一直停在「未连接」，看起来像按钮没反应。
                    runCatching { e.markSubExitConnected("") }
                    e.setVPNState(true)
                    EngineBridge.refresh(e)
                } catch (t: Throwable) {
                    EngineBridge.note("[subout] 订阅模式异常：${t.javaClass.simpleName}: ${t.message}")
                    if (generation != connectGeneration) {
                        // 断开/重连导致的 JobCancellationException 不是故障：别把
                        // 新一轮刚建好的 tun 和内核一起关掉。
                        EngineBridge.note("[subout] 本轮已被取消，不做清理（避免误伤新连接）")
                        return@launch
                    }
                    allowTunEstablish = false
                    runCatching { e.stopSubExit() }
                    runCatching { e.markSubExitStopped() }
                    closeTun()
                    e.setVPNState(false)
                    EngineBridge.refresh(e)
                    // 失败同样要收掉前台服务：否则系统 VPN 图标/通知会一直挂着。
                    updateNotification()
                    stopForegroundCompat()
                    stopSelf()
                }
                updateNotification()
            }
            subExitJob = job
            connectJob = job
            return
        }

        val endpointExtra = intent?.getStringExtra(EXTRA_ENDPOINT) ?: ""

        // 3) 选出口节点 + 4) 拨号 + 5) 出口测速，放进协程里。
        //
        //    为什么必须是协程：`e.connect()` 是**异步**的（Engine.Connect 只起
        //    goroutine 就返回 nil），所以原来这里 `try { e.connect() } catch {}`
        //    永远走不到第二轮 —— 那三档「自动换下一批」其实从来没生效过。
        //    现在改成「发起 → 等结果 → 按结果决定」，顺便把「节点通了但太慢」
        //    也当成一种可轮换的结果（见 connectLoop）。
        connectJob?.cancel()
        // **必须显式给 IO**（0.2.106 卡顿修复）。
        //
        // scope 是 `SupervisorJob() + Dispatchers.Main.immediate`，以前这里没写
        // dispatcher，于是整条连接流水线都跑在主线程上：
        //   · `EngineBridge.vpnGateNodes()` 读盘 + 解析 98 个节点的 JSON；
        //   · 每 200ms 一次 `EngineBridge.refresh()`（JNI + JSON）；
        //   · 换中继/预热时一连串 JNI 调用。
        // 与此同时 Go 侧正在扫端点、握 OpenVPN，几个核都吃满 —— 主线程连一帧
        // 都画不完，系统判定输入超时：
        //   ANR「Waited 5001ms for FocusEvent(hasFocus=true)」，native 栈是
        //   ViewRootImpl.draw → ThreadedRenderer.draw → DrawFrameTask::drawFrame
        //   （等渲染线程返回）。UI 状态走 StateFlow，换成 IO 不影响任何界面更新。
        connectJob = scope.launch(Dispatchers.IO) {
            // 必须在协程里接住所有异常：gomobile 的 Java 代理在状态机拒绝时抛
            // `go.Universe$proxyerror: session: 状态 connecting 不能转到 connecting`，
            // 这是 RuntimeException，漏出去会带走整个进程（真机日志里有一整条）。
            try {
                connectLoop(e, s, proto, endpointExtra, psiphon, openvpn, generation)
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c
            } catch (t: Throwable) {
                EngineBridge.note("[vpn] 连接流程异常：${t.javaClass.simpleName}: ${t.message}")
                if (generation != connectGeneration) {
                    EngineBridge.note("[vpn] 本轮已被取消，异常收尾跳过（避免误伤新连接）")
                    return@launch
                }
                // 状态机可能停在 connecting：拉回 idle，别让下一次点击也连不上。
                allowTunEstablish = false
                runCatching {
                    e.disconnect()
                    e.setVPNState(false)
                }
                EngineBridge.refresh(e)
                // 异常路径同样要把 tun 关掉，否则系统 VPN 会一直挂着。
                closeTun()
                stopForegroundCompat()
                stopSelf()
            }
            updateNotification()
        }
    }

    /**
     * 拨号 +（OpenVPN 出口）测速与换点。
     *
     * 这一段的规则整份来自电脑版（`connect.go` 的 openvpnSpeedProbe* /
     * openvpnMinBps / openvpnSpeedRetries，`vpngate.go` 的实测速度记忆）：
     *
     *  1. 连上之后**真下载一次**（512 KiB，最多 8s）量出口吞吐 —— 出口 IP 对了
     *     不代表能用：电脑版实测 VPN Gate 上存在「握手成功、控制通道正常、
     *     14 KB/s」的节点，旧门槛（≈11 KB/s）拦不住，用户看到的是「连上了、
     *     每个网页都在爬」；
     *  2. 低于地板就换下一个中继，最多连着换 [OPENVPN_SPEED_RETRIES] 个，
     *     之后即便还慢也保持连接（慢总比没有强）；
     *  3. 用户**钉死的节点不因速度换掉** —— 那是用户的选择，只报告速度；
     *  4. 每次实测都写进 [NodeSpeedStore]，下次排序「实测快的优先、慢的垫底」。
     *
     * 换点粒度是「一个节点一次 connect」：每次只把 1 个节点 id 交给引擎，
     * 所以一次连接只 establish 一次系统 VPN（见 [OPENVPN_MAX_TRIES]）。
     *
     * 为什么在 Kotlin 侧而不是引擎里：tun 是 VpnService 建的，换点必然要重新
     * establish()，只能在 Java 侧做；而「等结果」需要的是 Engine 的状态。
     */
    /**
     * 「用户取消 / 连接已作废」的统一收尾。
     *
     * 以前这里只打印一行「连接已取消」就 return，是本轮最要命的 bug：Psiphon /
     * OpenVPN 的系统 VPN 是 Go 回调在连接中途建的，取消发生时它常常已经建好，
     * 没人关 tun、没人停前台服务 —— 用户看到的就是「连失败了，VPN 图标还亮着」。
     * 现在取消与失败走同一条清理路径；只有「本轮仍是当前连接」才有权清理，
     * 防止断开后立刻重连时旧协程把新 tun 一起关掉。
     */
    private fun cleanupCancelled(generation: Long) {
        EngineBridge.note("[vpn] 连接已取消")
        if (generation != connectGeneration) {
            EngineBridge.note("[vpn] 新一轮连接已开始，只丢弃本轮结果，不动系统 VPN")
            return
        }
        allowTunEstablish = false
        EngineBridge.peek()?.let { e ->
            runCatching { e.setVPNState(false) }
            EngineBridge.refresh(e)
        }
        // Go 回调可能已经把 tun 建出来：这里统一收掉（幂等）。
        closeTun()
        updateNotification()
        stopForegroundCompat()
        stopSelf()
        EngineBridge.note("[vpn] 已关闭系统 VPN（取消/失败不留残留）")
    }

    private suspend fun connectLoop(
        e: com.xiaohe.engine.Engine_,
        s: AppSettings,
        proto: String,
        endpointExtra: String,
        psiphon: Boolean,
        openvpn: Boolean,
        generation: Long,
    ) {
        if (!openvpn) {
            // 关的时候必须显式清空，否则上一次选中的节点会留在引擎里，下一次
            // 「关着 OpenVPN」的连接仍然走节点（最难查的那种残留）。
            e.setOpenVPNExit("", "", "")
            if (!connectSafely(e, proto, endpointExtra, psiphon, s)) {
                teardownAfterFailure("引擎拒绝这次连接（状态未就绪）")
                return
            }
            // 这条路（psiphon / masque / wwarp / wg / awg）的系统 VPN 是**连接前**
            // 就建好的（见 startConnect 的第 2 步），所以失败时也必须在这里收掉：
            // 引擎只会把状态打成 error，它碰不到 tun fd（fd 归 ParcelFileDescriptor），
            // 不收的表现就是「界面显示连接失败，系统 VPN 图标却一直亮着」。
            val state = awaitConnectOutcome(e)
            if (state == "connected") {
                reportExitCountry(e, s)
                return
            }
            if (state == "idle" || state == "stopping") {
                cleanupCancelled(generation)
                return
            }
            teardownAfterFailure("连接失败（引擎状态 $state）")
            return
        }

        val pinnedId = s.openvpnNodeId
        // 本次点击里已经试过的节点（握手失败的、太慢的）。
        // 一次点击不再把一堆节点塞给引擎，而是「一次只试一个」：引擎拿到几个
        // 候选就会在一次 connect 里连续 establish 几次系统 VPN，而真机日志显示
        // 进程总是在同一次连接的第 3~5 次 establish 之后直接消失。
        val tried = LinkedHashSet<String>()
        var slowRejects = 0
        var attempts = 0
        /** 因速度被指定换过去的节点（见下面 faster 的判定）。 */
        var preferId: String? = null

        while (true) {
            val nodes = EngineBridge.vpnGateNodes(this)
            val measured = nodes.count { it.measuredBps > 0 }
            if (measured > 0) {
                EngineBridge.note(
                    "[vpn] 中继速度记忆：$measured 个有实测记录，排序已按实测速度优先"
                )
            }
            val ranked = pickOpenVPNCandidates(s, nodes)
            if (ranked.isEmpty()) {
                e.setOpenVPNExit("", "", "")
                teardownAfterFailure(
                    "没有可用的 OpenVPN 节点（节点列表为空、地区无节点或选中节点已失效），" +
                        "请到设置 → OpenVPN 出口里刷新或重选"
                )
                return
            }
            // preferId 是「因速度被判定该换过去」的那个节点：它已经排在候选里，
            // 但如果按「第一个没试过的」挑，会挑到排在前面的未知节点 —— 那是在赌。
            val first = preferId
                ?.let { id -> ranked.firstOrNull { it.id == id } }
                ?.also { preferId = null }
                ?: ranked.firstOrNull { it.id !in tried }
            if (first == null) {
                teardownAfterFailure(
                    if (pinnedId.isNotEmpty()) {
                        "固定节点连接失败，本次不再自动换别的节点（你可以换一个固定节点或改回自动）"
                    } else {
                        "本次试过的 ${tried.size} 个节点都失败了，停止重试（失败的节点 10 分钟内不再尝试）"
                    }
                )
                return
            }
            if (attempts >= OPENVPN_MAX_TRIES) {
                teardownAfterFailure(
                    "本次已试 $attempts 个节点都没成功，先停在这里" +
                        "（每次点击最多试 $OPENVPN_MAX_TRIES 个，避免反复建系统 VPN 把进程搞死）"
                )
                return
            }
            attempts++
            tried.add(first.id)
            EngineBridge.note(
                "[vpn] 本次第 $attempts/$OPENVPN_MAX_TRIES 个，候选共 ${ranked.size} 个：" +
                    "${nodeSlotLabel(nodes, first)}" +
                    "（${first.country} ${first.ip}:${first.port}，${first.classLabel}" +
                    (if (first.shared) "·共享" else "") + "，" +
                    (if (first.hasMeasuredLatency) "${first.latencyMs}ms" else "未测") + "，" +
                    "自报 ${if (first.speedBps > 0) "${first.speedBps / 1024} KB/s" else "未知"}，" +
                    "实测 ${first.measuredText}）"
            )
            // 给引擎**同国的前 3 个**候选，而不是只给 1 个（0.2.99）。
            //
            // 老路径「一次只给 1 个」是因为它每换一个节点就要重新 establish 一次
            // 系统 VPN，真机上第 3~5 次之后进程直接消失（见上面 tried 的注释）。
            // 原生出口不是这样：一次 establish、一个内核，换中继只是把出口组切到
            // 配置里已经渲染好的 openvpn-exit~1/~2，不动 tun、不重建配置。
            //
            // 真机依据（xhwarp-log-20261202-123307）：固定节点 GB 只有 1 个候选，
            // 它握手超时后整次连接直接失败 —— 用户看到的就是「延迟排名第一的
            // 节点连不上」。同国候选有 3 个的话，引擎会自己换。
            //
            // 只取同国：用户的地区选择不能被静默越过（跨国会换掉出口国家）。
            val group = buildList {
                add(first)
                for (n in ranked) {
                    if (size >= 3) break
                    if (n.id == first.id) continue
                    // 统一按 ISO 国家码（cc）匹配同国备选，避免 RiseupVPN 等源把城市/区域名
                    // 填进 country 导致整组备选被误过滤掉。
                    val same = if (first.cc.isNotBlank()) {
                        n.cc.equals(first.cc, ignoreCase = true)
                    } else {
                        n.country == first.country
                    }
                    if (!same) continue
                    add(n)
                }
            }
            e.setOpenVPNExit(group.joinToString(",") { it.id }, nodeSlotLabel(nodes, first), first.cc)
            if (!connectSafely(e, proto, endpointExtra, psiphon, s)) {
                EngineBridge.note("[vpn] 引擎拒绝这次连接（状态未就绪），稍后重试")
                awaitIdle(e)
                continue
            }

            val state = awaitConnectOutcome(e)
            if (state != "connected") {
                if (state == "idle" || state == "stopping") {
                    // 用户点了断开（或看门狗/系统撤销）：不要跟用户抢，
                    // 但必须把这一轮可能已经 establish 的系统 VPN 收掉。
                    cleanupCancelled(generation)
                    return
                }
                EngineBridge.note("[vpn] 这个节点没连上，换下一个…")
                // 上一次可能已经 establish 过（握手成功、随后掉线）：先把 tun 关掉，
                // 再让下一次的 TunProvider 用新地址重新建，别让旧 tun 挂着。
                EngineBridge.peek()?.let { runCatching { it.setVPNState(false) } }
                // 马上要建新 tun：必须同步等旧 fd 关掉，否则地址会被旧接口占住。
                closeTun(sync = true)
                continue
            }

            // 连上了，但**是哪个节点通的**要认准：引擎没把节点 id 报给上层
            // （那是 aar 的接口，改它要重打 gomobile），所以用出口 IP 反查 ——
            // VPN Gate 的出口就是节点自己的公网 IP，命中率很高。
            val exitIp = EngineBridge.state.value.exitIp
            val node = nodes.firstOrNull { it.ip == exitIp } ?: first
            if (node.id != first.id) {
                EngineBridge.note(
                    "[vpn] 实际出口 $exitIp 对应节点 ${nodeSlotLabel(nodes, node)}" +
                        "（尝试的是 ${nodeSlotLabel(nodes, first)}）"
                )
            }

            // 量一次真实下载速度。测不出来（DNS 或端点不可达）返回 0，
            // 这时**不换点** —— 没证据说明它慢。
            //
            // 刚 establish 时包泵可能还没起稳：真机日志里 4 条流全部
            // 「failed to connect ... after 5000ms」，而同一条连接过几秒就正常。
            // 所以 0 分要隔 1.5 秒重测一次再判死，否则会把好节点记成「没数据」。
            var bps = measureExitBps()
            if (bps <= 0) {
                delay(1500)
                bps = measureExitBps()
            }
            if (bps <= 0) {
                EngineBridge.note("[vpn] 出口测速没拿到数据（DNS 或测速端点不可达），本次不换点")
                return
            }
            NodeSpeedStore.remember(this, node.id, bps)
            EngineBridge.note(
                "[vpn] 出口实测速度 ${NodeSpeedStore.text(bps)}（${nodeSlotLabel(nodes, node)}）"
            )

            if (bps >= OPENVPN_MIN_BPS) return
            if (pinnedId.isNotEmpty() && node.id == pinnedId) {
                EngineBridge.note("[vpn] 当前是手动钉死的节点，速度偏慢也保留（只记录速度）")
                return
            }
            if (slowRejects >= OPENVPN_SPEED_RETRIES) {
                EngineBridge.note(
                    "[vpn] 已连续 $slowRejects 个中继偏慢（低于 ${OPENVPN_MIN_BPS / 1024} KB/s），" +
                        "保留当前连接、不再因速度换节点"
                )
                return
            }
            // 只换「有实测记录、且明显更快」的候选。
            //
            // 以前是「只要还有没试过的节点就换」，而没试过的节点恰恰是最不确定的：
            // 真机日志（2026-11-07）里 65 KB/s 的节点被换掉，接着试的两个一个是
            // 117 KB/s、另一个直接握手失败 —— 用户看到的就是「连上马上就断」。
            // 没证据说明别的更快，就不该拿唯一可用的连接去赌。
            val faster = ranked
                .filter { it.id !in tried && it.id != node.id && it.measuredBps > bps * 3 / 2 }
                .maxByOrNull { it.measuredBps }
            if (faster == null || attempts >= OPENVPN_MAX_TRIES) {
                EngineBridge.note(
                    "[vpn] 出口偏慢（${NodeSpeedStore.text(bps)}，低于 ${OPENVPN_MIN_BPS / 1024} KB/s），" +
                        "但没有实测更快的候选，保持当前连接（慢总比连不上强）"
                )
                return
            }
            slowRejects++
            tried.add(node.id)
            preferId = faster.id
            EngineBridge.note(
                "[vpn] 出口速度过慢（低于 ${OPENVPN_MIN_BPS / 1024} KB/s），" +
                    "换到实测更快的 ${nodeSlotLabel(nodes, faster)}（${faster.measuredText}）…"
            )
            // 换点前必须先断开：引擎会话收掉，系统 VPN 随之消失，
            // 下一轮再由 TunProvider 用新节点下发的地址重新 establish。
            e.disconnect()
            e.setVPNState(false)
            EngineBridge.refresh(e)
            // 旧 tun 马上关掉：fd 只归本类所有，晚关一步就可能和新 fd 撞号。
            closeTun(sync = true)
            awaitIdle(e)
        }
    }

    /**
     * 调 `e.connect()` 并接住状态机异常。
     *
     * 引擎的状态机只允许 idle/error → connecting；上一次的 connecting 还没收尾时
     * 再调一次会抛 `go.Universe$proxyerror: session: 状态 connecting 不能转到
     * connecting`。这在 gomobile 里是个 RuntimeException，以前从 Main 作用域
     * 一路冒出去 = main 线程未捕获异常 = 直接闪退（真机日志里有一整条这种）。
     *
     * 顺带把 MTU 按协议统一下发：MASQUE 必须用 1200，和 VpnService.Builder 同值。
     */
    private suspend fun connectSafely(
        e: com.xiaohe.engine.Engine_,
        proto: String,
        endpointExtra: String,
        psiphon: Boolean,
        s: AppSettings,
    ): Boolean {
        if (EngineBridge.state.value.state == "connecting") {
            EngineBridge.note("[vpn] 引擎还在上一轮连接里，先等它收尾…")
            awaitIdle(e)
        }
        val mtu = when {
            psiphon -> PSIPHON_TUN_MTU
            proto.startsWith("masque") -> masqueTunMtu(s)
            // wwarp：传给引擎的是**外层** MTU，引擎自己减 nestedOverhead 得内层。
            else -> s.mtu
        }
        return try {
            e.connect(proto, endpointExtra, psiphon, s.ipv6, mtu.toLong())
            true
        } catch (t: Throwable) {
            EngineBridge.note("[vpn] connect 被引擎拒绝：${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    /**
     * 等引擎给出这一轮的结果：connected / error / idle 之一。
     *
     * 为什么轮询而不是回调：引擎没有「连接完成」的挂起 API（gomobile 侧只有
     * `connect()` + `statusJSON()`），而状态机本身是权威的 —— 轮询 200ms 对
     * 一次十几秒的连接无所谓，也不会因为漏掉一条日志而永远卡住。
     */
    private suspend fun awaitConnectOutcome(e: com.xiaohe.engine.Engine_): String {
        val started = System.currentTimeMillis()
        val deadline = started + CONNECT_OUTCOME_TIMEOUT_MS
        var lastNoteAt = started
        while (System.currentTimeMillis() < deadline) {
            EngineBridge.refresh(e)
            val st = EngineBridge.state.value.state
            if (st != "connecting" && st != "stopping") return st
            // 每 10 秒报一次进度：赛风建上游可能要一分钟，全程静默会让人
            // 以为 App 死了，也分不清「还在等」和「真卡住」。
            val now = System.currentTimeMillis()
            if (now - lastNoteAt >= 10_000L) {
                lastNoteAt = now
                EngineBridge.note("[vpn] 连接中…已等待 ${(now - started) / 1000}s（点断开可随时取消）")
            }
            delay(200)
        }
        EngineBridge.refresh(e)
        EngineBridge.note(
            "[vpn] 连接 ${CONNECT_OUTCOME_TIMEOUT_MS / 1000}s 仍无结果，强制收尾" +
                "（不再挂着系统 VPN 继续等）"
        )
        // 取消 Go 侧的拨号 ctx：否则后台 goroutine 还在抢 tun / 本地端口，
        // 下一次连接会被它污染。放 IO 线程：backend.Close() 可能要等
        // Psiphon / 包泵退出，别把主线程卡住。
        withContext(Dispatchers.IO) { runCatching { e.disconnect() } }
        return "timeout"
    }

    /**
     * 连上之后报一次出口国家结论（0.2.116）。
     *
     * 引擎已经在拨号循环里做过回避重试（见 warp.Options.AvoidCountries），
     * 这里只负责「说清楚」：回避成功（换了端点拿到非回避国家）报一次；
     * 回避失败（仍为回避国家）必须明确说出影响 —— Gemini 1060、
     * YouTube / X 不可用 —— 并指一条能换国家的路（OpenVPN / Psiphon 出口），
     * 绝不能静默接受。不断开：隧道本身是通的（测速能跑满），
     * 断掉只会让用户完全没网。
     *
     * OpenVPN 出口那条路不走这里：最终出口是用户自己选的节点国家，
     * 节点选择时已经按国家过滤过，报了也是噪音。
     */
    private suspend fun reportExitCountry(e: com.xiaohe.engine.Engine_, s: AppSettings) {
        EngineBridge.refresh(e)
        val st = EngineBridge.state.value
        if (!st.isConnected) return
        val cc = st.country.trim().uppercase()
        if (cc.isBlank()) {
            EngineBridge.note("[vpn] 出口国家未拿到（本次不做回避判定）")
            return
        }
        if (!s.avoidCN || !s.isBlockedExitCountry(cc)) {
            if (st.exitAvoidSkips > 0) {
                EngineBridge.note("[vpn] 出口已换成 ${st.exitIp}（$cc），共换端点 ${st.exitAvoidSkips} 次")
            }
            return
        }
        EngineBridge.note(
            "[vpn] 出口仍为 $cc（${st.exitIp}" +
                (if (st.exitAvoidSkips > 0) "，已尝试换端点 ${st.exitAvoidSkips} 次" else "") +
                "）：Gemini 会报 1060「尚未在你所在地区推出」，YouTube / X 无法使用；" +
                "WARP 出口 IP 来自 Cloudflare 共享池（104.28.x），换端点不一定能换走。" +
                "需要国外出口请用 OpenVPN / Psiphon 出口。"
        )
    }

    /** 等引擎回到 idle/error，才能开始下一次 connect（状态机不允许从 stopping 直接连）。 */
    private suspend fun awaitIdle(e: com.xiaohe.engine.Engine_) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            EngineBridge.refresh(e)
            val st = EngineBridge.state.value.state
            if (st == "idle" || st == "error") return
            delay(100)
        }
    }

    /**
     * 经系统 VPN 下载一小段数据，返回实测出口吞吐（bps）。0 = 测不出来。
     *
     * 走的是普通 `HttpURLConnection`：OpenVPN 出口下整个系统都在 tun 里，所以
     * 这个请求本来就从节点出去，不需要（也不能）指定代理。电脑版是经 mihomo 的
     * mixed 端口下同一个 URL（`speed.cloudflare.com/__down`）。
     *
     * 关键点是**不追求下满**：预算到点就按已收到的字节算速度。慢节点（14 KB/s）
     * 下满 512 KiB 要 36 秒，等它下完等于把「换点」本身变成卡顿。
     */
    private suspend fun measureExitBps(): Long = withContext(Dispatchers.IO) {
        val startNs = System.nanoTime()
        val total = java.util.concurrent.atomic.AtomicLong(0)

        // **必须并发多流**。单流 TCP 在跨境线路上被慢启动 + 丢包恢复拖死：
        // 200ms RTT 下 8 秒里往往只跑到几十 KB/s，而节点实际能给几百 KB/s。
        // 真机上「自动」就是被这个偏低的读数带着一路换点/选错节点，用户看到的
        // 是「明明能跑却只有 0.x 兆」。4 条并发能在一两秒内把带宽打满，读数才
        // 是节点真实能力，也才对得起「选最快的那个」这个要求。
        val jobs = (0 until SPEED_PROBE_STREAMS).map {
            launch(Dispatchers.IO) {
                var got = 0L
                try {
                    val conn = URL(
                        "https://speed.cloudflare.com/__down?bytes=" + OPENVPN_SPEED_PROBE_BYTES
                    ).openConnection() as HttpURLConnection
                    conn.connectTimeout = 5_000
                    conn.readTimeout = 4_000
                    conn.inputStream.use { ins ->
                        val buf = ByteArray(32 * 1024)
                        while (got < OPENVPN_SPEED_PROBE_BYTES) {
                            val n = ins.read(buf)
                            if (n <= 0) break
                            got += n
                            total.addAndGet(n.toLong())
                            if (elapsedMs(startNs) >= OPENVPN_SPEED_PROBE_BUDGET_MS) break
                        }
                    }
                } catch (t: Throwable) {
                    // 中途超时/断流都可能已经收到一部分：照样按实收字节算，
                    // 「有一点点但很慢」正是要判成慢的那种情况。
                    if (got <= 0) {
                        EngineBridge.note("[vpn] 测速流中断：${t.message ?: t.toString()}")
                    }
                }
            }
        }
        jobs.forEach { runCatching { it.join() } }

        val ms = elapsedMs(startNs)
        val got = total.get()
        if (got <= 0 || ms < 50) 0L else got * 1000 / ms
    }

    private fun elapsedMs(startNs: Long): Long = (System.nanoTime() - startNs) / 1_000_000

    /**
     * 按设置排出候选节点。**用户选了哪里就只在哪里**：
     *
     *  - 钉死节点 → 只返回该节点（1 个）；
     *  - 只钉了国家 → 只返回该国节点，绝不越境；
     *  - 都没钉（自动）→ 所有国家按同一套顺序排。
     *
     * 2026-11-01 改的：原来钉了美国仍会把「境外同类/境外其他类」补在后面，
     * 引擎跳过失败的美国节点后就顺着列表连到了韩国 —— 用户明确指定美国却
     * 得到韩国，是绝对不能接受的行为。宁可报错让用户重选。
     *
     * 排序层次：家宽 → 未知 → 机房；真握手通（按耗时）→ 没测过 → 握手失败；
     * 实测吞吐档；最后才用列表里那个 TCP 延迟兜底。
     *
     * 「真握手」来自出口地区里的「测延迟」按钮（[NodeProbeStore]）：列表里那个
     * 延迟只是 api 域名的 TCP 连接时间，证明不了这个节点能握手 —— 2026-11-01
     * 真机实测，显示 193~214ms 的三个美国节点全部握不上。
     * 自报速度（VPN Gate 的 Speed 列）已不再参与排序：实测是假的（127 MB/s）。
     *
     * **不因为「机房/共享」排除任何节点**：能用都保留，标记只影响顺序与展示。
     */
    private fun pickOpenVPNCandidates(s: AppSettings, nodes: List<VpnGateNode>): List<VpnGateNode> {
        if (nodes.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        // 「刚测出握手失败」的节点不进候选：它们的 TCP 端口是开的（所以列表里看着
        // 有延迟），但 OpenVPN 控制通道根本不应答 —— 用户点它等于白等二十秒。
        // 只跳过 30 分钟内的失败，见 NodeProbeStore.DEAD_SKIP_MS。
        //
        // 必须按**当前模式**读（见 NodeProbeStore.keyOf）：WARP 模式下的失败是
        // 「经 WARP 连不上」，不代表订阅模式经前置也连不上，反之亦然。
        val dead = NodeProbeStore.snapshot(this, s.isSubscription)
            .filterValues { !it.ok && now - it.at < NodeProbeStore.DEAD_SKIP_MS }
            .keys
        fun usable(n: VpnGateNode) = n.id !in dead

        // 块内顺序用 [vpnGateNodeOrder]（与设置页编号同一套，不能各写一套，
        // 否则用户看到的「JP家宽03」和实际连的节点会对不上）。
        fun sortedOf(pool: List<VpnGateNode>): List<VpnGateNode> = pool.sortedWith(vpnGateNodeOrder)

        // **udp 传输的节点排前面**（0.2.106）。
        //
        // openvpn 走 tcp 传输时是 TCP-over-TCP：应用 TCP 套在 openvpn 里，openvpn
        // 又套在一条 TCP 上（mihomo → SOCKS 桥 → WARP netstack → 节点）。两层 TCP
        // 各自重传、互相等待，真机同一批节点实测：
        //
        //	节点探测（我们的客户端 → WARP → 节点）  JP家宽02 ≈22.5 MB/s
        //	出口（mihomo → SOCKS 桥 → WARP → 节点）  ≈164–268 KB/s（全 tcp 中继）
        //
        // 以前只在「已经选出的 3 个候选」内部重排（引擎侧 udpFirstOrder），而
        // 24 个候选全是 tcp 时那次重排等于没做 —— 真机日志连续三次都是
        // 「3 个 tcp + 0 个 udp」。所以必须在**挑候选这一步**就把 udp 提上来。
        //
        // 只重排、不越界：池子仍然是「同一个国家 / 用户钉的节点」，只是把 udp
        // 的提到同组前面。
        fun udpFirst(pool: List<VpnGateNode>): List<VpnGateNode> {
            val (udp, tcp) = pool.partition { !it.proto.startsWith("tcp", ignoreCase = true) }
            if (udp.isEmpty() || tcp.isEmpty()) return pool
            EngineBridge.note(
                "[vpn] 中继排序：udp 传输优先（tcp 传输是 TCP-over-TCP，" +
                    "实测吞吐只有几十分之一）"
            )
            return udp + tcp
        }

        // 1) 钉死节点：用户点名了，就**只**试它。失败就报错 —— 绝不偷偷换国家。
        //    2026-11-01 用户指定美国却被连到韩国，就是这里原来会把「境外」补在后面。
        if (s.openvpnNodeId.isNotEmpty()) {
            val fixed = nodes.firstOrNull { it.id == s.openvpnNodeId }
            if (fixed == null) {
                EngineBridge.note(
                    "[vpn] 固定节点 ${s.openvpnNodeId} 已不在节点列表里（列表刷新过），请重新选择"
                )
                return emptyList()
            }
            if (!usable(fixed)) {
                EngineBridge.note(
                    "[vpn] 固定节点 ${s.openvpnNodeId} 刚测出「握手失败」，这次不试它" +
                        "（换一个节点，或在出口地区里重新测延迟）"
                )
                return emptyList()
            }
            // **同国家内补备选中继**（0.2.95）。
            //
            // 以前这里直接 `return listOf(fixed)`，于是引擎每次只拿到 1 个候选，
            // 真机日志里固定：
            //    订阅模式：OpenVPN 出口候选 1 个（首选 JP家宽01 + 0 个备选中继）
            // 而「换中继」是靠出口组里预渲染的备选实现的（见
            // engine/egress_native_openvpn_connect.go 的 nativeEgressAltCount），
            // 候选只有 1 个 = 换中继能力实际从未生效，中继一死只能整条重连。
            //
            // 补备选**只限同一个国家**（cc 相等）：用户点名的是「这个节点」，
            // 但同意备用只能落在同国 —— 理由和上面那条 2026-11-01 的教训一致，
            // 绝不能因为「本国的都挂了」就悄悄连到别的国家去。
            // 固定节点的优先级仍然最高：它永远排第一个，引擎先试它。
            val sameCountry = nodes
                .filter {
                    it.id != fixed.id &&
                        it.cc.equals(fixed.cc, ignoreCase = true) &&
                        usable(it)
                }
                .let(::sortedOf)
                .let(::udpFirst)
                .take(OPENVPN_CANDIDATE_CAP - 1)
            if (sameCountry.isNotEmpty()) {
                EngineBridge.note(
                    "[vpn] 固定节点 ${fixed.id}（${fixed.cc}）同国备选 ${sameCountry.size} 个：" +
                        sameCountry.joinToString("、") { it.id }
                )
            } else {
                EngineBridge.note(
                    "[vpn] 固定节点 ${fixed.id}（${fixed.cc}）同国没有其它可用节点：" +
                        "中继挂了只能整条重连（不会越境到别的国家）"
                )
            }
            return listOf(fixed) + sameCountry
        }

        // 2) 只钉了国家：同样只在该国里挑，越境一律不做。
        if (s.openvpnCountry.isNotEmpty()) {
            val all = nodes.filter { it.cc.equals(s.openvpnCountry, ignoreCase = true) }
            val inCountry = all.filter(::usable)
            if (inCountry.isEmpty()) {
                EngineBridge.note(
                    if (all.isEmpty()) {
                        "[vpn] 出口地区 ${s.openvpnCountry} 当前没有可用节点，请换地区或刷新列表"
                    } else {
                        "[vpn] 出口地区 ${s.openvpnCountry} 的 ${all.size} 个节点都刚测出「握手失败」，" +
                            "建议换地区，或在出口地区里重新测延迟"
                    }
                )
                return emptyList()
            }
            return udpFirst(sortedOf(inCountry)).take(OPENVPN_CANDIDATE_CAP)
        }

        // 3) 完全自动：所有国家一起排。
        val usableAll = nodes.filter(::usable)
        if (usableAll.isEmpty()) {
            EngineBridge.note("[vpn] 所有节点都刚测出「握手失败」，建议刷新节点列表或重新测延迟")
            return emptyList()
        }
        return udpFirst(sortedOf(usableAll)).take(OPENVPN_CANDIDATE_CAP)
    }

    /**
     * 节点在列表里的编号（JP家宽03）。
     *
     * 必须用 [vpnGateNodeOrder]（和设置页列表同一套排序）：编号是数出来的，
     * 两处排序只要有一点不同，用户看到的编号就不是他实际连的那个节点。
     */
    private fun nodeSlotLabel(nodes: List<VpnGateNode>, node: VpnGateNode): String {
        val sameClass = nodes
            .filter { it.cc.equals(node.cc, ignoreCase = true) && it.cls == node.cls }
            .sortedWith(vpnGateNodeOrder)
        val idx = sameClass.indexOfFirst { it.id == node.id }
        val tag = when (node.cls) {
            "residential" -> "家宽"
            "datacenter" -> "机房"
            else -> "未知"
        }
        val num = if (idx >= 0) (idx + 1).toString().padStart(2, '0') else "??"
        return node.cc + tag + num
    }

    /** 建 tun 的一种本机地址组合（见 establishOpenVpnTun 的候选列表）。 */
    private data class TunVariant(val addr: String, val withV6: Boolean, val label: String)

    /** 建 tun 的每一步都带上上下文抛错：日志里能直接看出是哪一步被系统拒绝。 */
    private inline fun vpnStep(what: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            throw IllegalStateException("$what 被拒绝：${t.message}", t)
        }
    }

    /**
     * 系统 tun 上该配的 IPv6 地址：优先用 WARP 账号注册到的那个。
     *
     * 为什么不能一直用保留地址 fd00::1（见 [TUN_ADDR_V6] 的注释）：
     * WireGuard 对端按内层源地址认设备，源地址不是账号注册的地址会被丢弃。
     * v4 能用 172.16.0.2 是因为账号地址恰好就是它；v6 每个设备都不一样，
     * 写死一个 ULA 等于让所有 v6 包在对端被丢 —— 这就是旧版「开了 IPv6、
     * ::/0 也抓了、谷歌/YouTube 还是打不开」的根因（当时被记成「隧道没有
     * v6 出口」，其实是源地址不对）。
     *
     * 账号在连接前已由 prepareAccounts 预注册好（见 startConnect），
     * AccountJSON 里有 "ipv6" 字段；拿不到（未注册/字段为空/非法）时退回
     * 保留地址并写一行日志，行为与旧版一致。
     */
    private fun tunIPv6Address(): String {
        val registered = EngineBridge.accountIPv6()
        if (registered != null) return registered
        EngineBridge.note(
            "[vpn] 未拿到 WARP 账号的 IPv6 地址，tun v6 暂用保留地址 $TUN_ADDR_V6" +
                "（v6 流量可能无法出隧道；重连或重新注册后会再取）"
        )
        return TUN_ADDR_V6
    }

    /**
     * 引擎在 OpenVPN 握手完成后回调这里，用服务器下发的参数建系统 VPN。
     *
     * 与普通模式的差别只有三点：地址来自节点（不是 172.16.0.2）、MTU 用隧道 MTU、
     * 路由/DNS 优先用服务器下发的。其余（分流、分应用、阻塞模式）保持一致。
     */
    private fun establishOpenVpnTun(
        address: String,
        prefixLen: Int,
        routesCsv: String,
        dnsCsv: String,
        mtu: Int,
    ): Int {
        val s = SettingsStore.load(this)
        val tunMtu = if (mtu in 576..9000) mtu else OPENVPN_TUN_MTU
        // 服务器 push 的 DNS 在隧道另一头，优先级最高；没有才用用户列表。
        val pushedDns = dnsCsv.split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }

        // 本机 tun **不用**节点下发的地址（节点认它下发的那个，但系统经常拒绝配它：
        // 真机日志里 /32、/24、/16 全被 Vpn.jniSetAddresses 拒绝）。这里改用保留
        // 地址，再由引擎在包泵里做一对一替换（engine/warp/iprewrite.go）。
        //
        // 但**地址不能写死**：0.2.33 用 192.0.2.111/32 也被拒（同样一句
        // Cannot set address），说明撞的是「上一个 tun 接口残留的同一地址」，
        // 而且 v6 地址 fd00::1 每次都一样、最容易撞。所以这里按「越来越不可能撞」
        // 的顺序试几组，每组都换一个地址 + 可选关掉 v6：
        //
        //   ① 192.0.2.111 + v6      —— 正常情况，v6 也抓进来（防泄漏）
        //   ② 192.0.2.111 不带 v6   —— v6 地址残留导致被拒
        //   ③ 192.0.2.<随机> 不带 v6 —— v4 地址残留导致被拒
        //   ④ 198.18.0.<随机> 不带 v6 —— 整个网段都被系统记着
        //
        // 成功的那个地址会回填给引擎（setOpenVPNLocalAddr），包泵按它做替换，
        // 所以走哪一组都不影响连通性。
        // IPv6 有个内核硬约束：接口 MTU 必须 ≥ 1280（IPV6_MIN_MTU）。在
        // mtu < 1280 的接口上 `ip addr add <v6>` 直接 EINVAL，Android 侧看到的
        // 就是 Vpn.jniSetAddresses: **Cannot set address** —— 而且整个 establish
        // 一起失败。OpenVPN 出口的 tun MTU 是 1160，于是**每次连接**都必然
        // 「1/4 带 v6 失败 → 2/4 不带 v6 成功」白建一次 tun（2026-11-24 真机日志
        // 6 次连接 6 次一模一样）。
        //
        // 顺带修掉一个更严重的：旧代码在 s.ipv6=true 时**只给一组**候选（带 v6），
        // 一旦被拒就整次连接失败 —— 开了 IPv6 的 OpenVPN 出口 100% 连不上。
        val v6OK = tunMtu >= IPV6_MIN_MTU
        if (!v6OK) {
            EngineBridge.note(
                "[vpn] tun MTU=$tunMtu < $IPV6_MIN_MTU：本轮不配 v6 地址" +
                    "（内核不允许，硬加会被系统拒绝整次 establish）" +
                    if (s.ipv6) "；注意：设置里开了 IPv6，这条出口下 v6 只能直连或不可用" else ""
            )
        }
        val variants = buildList {
            add(
                TunVariant(
                    OPENVPN_TUN_LOCAL, v6OK,
                    if (v6OK) "保留地址 + v6" else "保留地址（MTU $tunMtu，不配 v6）",
                )
            )
            // 后面几组一律不带 v6：它们的用途是绕开「上一个 tun 接口还残留着
            // 同一个地址」（v6 的 fd00:1:... 每次一样，最容易撞）。
            add(TunVariant(OPENVPN_TUN_LOCAL, false, "保留地址，不带 v6"))
            add(TunVariant("192.0.2.${20 + (Math.random() * 220).toInt()}", false, "换地址，不带 v6"))
            add(TunVariant("198.18.0.${20 + (Math.random() * 220).toInt()}", false, "换网段，不带 v6"))
        }
        var last: Throwable? = null
        for ((i, v) in variants.withIndex()) {
            tunEstablishCount++
            EngineBridge.note(
                "[vpn] 第 $tunEstablishCount 次 establish（${i + 1}/${variants.size} " +
                    "${v.label}：tun=${v.addr}/32，节点下发=$address/$prefixLen, " +
                    "MTU=$tunMtu, 分流=${s.rulePolicy}）…"
            )
            try {
                val b = Builder()
                    .setSession(getString(R.string.app_name))
                    .setMtu(tunMtu)
                    .setBlocking(true)

                // 每一步都带上下文抛：失败时日志能直接看出是「地址被拒」还是
                // 「路由/分应用被拒」，不用再猜。
                vpnStep("addAddress(${v.addr}/32)") { b.addAddress(v.addr, 32) }

                // 路由策略复用同一套三档（全局/绕过大陆/黑名单）。
                vpnStep("路由策略(${s.rulePolicy})") { applyRoutePolicy(b, s) }

                // IPv6 路由与 v4 并列（0.2.118 起）：绕过大陆下 ::/0 减去大陆 v6 段，
                // 其余策略与旧版一致（全局全抓、黑名单只抓 proxy 段、关了就不抓）。
                // 只在用户开启时才抓：隧道没有 v6 出口时，抓进来等于黑洞，
                // AAAA 优先的应用会先卡到超时再回退 v4。
                vpnStep("IPv6 路由") { applyV6RoutePolicy(b, s, v.withV6) }
                vpnStep("DNS") { applyDnsGuard(b, s, pushedDns) }
                vpnStep("分应用") { applySplit(b, s) }
                // OpenVPN 包泵也在本进程：不排除自身就会被自己的 tun 抓走。
                vpnStep("排除自身") { excludeSelf(b, s) }

                // 换点会反复走到这里：先把上一个 tun 关掉，再建新的。fd 的所有权始终在
                // 本类（tunPfd），引擎只借用 —— 否则同一个 fd 号被两边各关一次，就是
                // 真机日志里那个 fdsan SIGABRT。
                closeTun(sync = true)
                val pfd = b.establish()
                if (pfd == null) {
                    last = IllegalStateException("establish 返回 null（VPN 授权可能已被撤销）")
                    continue
                }
                val fd = pfd.fd
                synchronized(tunLock) {
                    tunPfd = pfd
                    tunFd = fd
                }
                EngineBridge.peek()?.let { e ->
                    // 必须回填 tun fd：引擎的延迟探测与出口看门狗（needRecover）只在
                    // tunFD>0 时工作 —— 漏掉这一步会得到「能上网但永远不会自动重连」。
                    e.setTunFD(fd.toLong())
                    // 告诉引擎 tun 上实际用的地址，包泵据此做地址替换。
                    e.setOpenVPNLocalAddr(v.addr)
                    e.setVPNState(true)
                    EngineBridge.refresh(e)
                }
                EngineBridge.note(
                    "[vpn] OpenVPN 系统 VPN 已启用（tun=${v.addr}/32 ← 节点 $address, " +
                        "tun fd=$fd, MTU=$tunMtu${if (v.withV6) "" else "，本轮未抓 v6"}）"
                )
                return fd
            } catch (t: Throwable) {
                last = t
                val cause = t.cause?.message
                EngineBridge.note(
                    "[vpn] establish 失败（${t.javaClass.simpleName}: ${t.message}" +
                        (if (cause.isNullOrBlank()) "" else " / $cause") + "）"
                )
            }
        }
        EngineBridge.note(
            "[vpn] OpenVPN 建 tun 失败（已试 ${variants.size} 种地址组合）：${last?.message}"
        )
        return -1
    }

    /** 引擎的建 tun 回调（在 Go 的连接 goroutine 上调用）。 */
    /**
     * Psiphon 的建 tun 回调：**上游建好之后**才会被调用（见 engine/warp/psiphon.go）。
     *
     * 参数全部忽略 —— Psiphon 的 tun 用自己的固定地址与 1500 的 MTU，传进来的只是
     * 占位值。顺序不能反：提前 establish 会让系统 VPN 立刻接管路由，那条 WARP
     * 上游的 UDP 即使 protect 了也会在建立窗口里被丢（真机日志：14 个端点全部
     * 「握手成功、数据面不通」）。
     */
    private val psiphonTunProvider = object : com.xiaohe.engine.TunProvider {
        override fun establishTun(
            address: String,
            prefixLen: Long,
            routesCSV: String,
            dnsCSV: String,
            mtu: Long,
        ): Long {
            // 取消/断开之后 Go 侧仍可能走到这里：绝不能再建一个没人回收的 tun。
            if (!allowTunEstablish) {
                EngineBridge.note("[vpn] 本轮连接已取消，拒绝再建系统 VPN（避免图标/fd 残留）")
                return -1L
            }
            return try {
                val s = SettingsStore.load(this@WarpVpnService)
                val fd = establishTun(s, psiphon = true, proto = s.proto)
                if (fd > 0) {
                    // tunFd 已在 establishTun 里随 pfd 一起交接（同一把锁），不要重复写。
                    // 必须回填引擎状态：首页那行「系统 VPN 未启用（流量不会走隧道）」
                    // 和出口看门狗（needRecover）读的都是它。Psiphon 分支是「先上游、
                    // 后建 tun」，startConnect 里那段回填根本没机会执行 —— 漏了这一步
                    // 就会出现「能上网、IP 也是赛风，界面却说没启用」。
                    EngineBridge.peek()?.let { e ->
                        runCatching {
                            e.setTunFD(fd.toLong())
                            e.setVPNState(true)
                        }
                        EngineBridge.refresh(e)
                    }
                    EngineBridge.note("[vpn] Psiphon 系统 VPN 已启用（tun fd=$fd）")
                }
                fd.toLong()
            } catch (t: Throwable) {
                EngineBridge.note("[vpn] Psiphon 建 tun 异常：${t.javaClass.simpleName}: ${t.message}")
                -1L
            }
        }
    }

    /**
     * WARP + OpenVPN 原生出口的建 tun 回调：引擎建好 WARP 前置后才调用。
     * 参数忽略，tun 用 mihomo 固定地址 198.18.0.1/30（establishTun forMihomo）。
     */
    private val openvpnNativeTunProvider = object : com.xiaohe.engine.TunProvider {
        override fun establishTun(
            address: String,
            prefixLen: Long,
            routesCSV: String,
            dnsCSV: String,
            mtu: Long,
        ): Long {
            if (!allowTunEstablish) {
                EngineBridge.note("[vpn] 本轮连接已取消，拒绝再建系统 VPN（避免图标/fd 残留）")
                return -1L
            }
            return try {
                val s = SettingsStore.load(this@WarpVpnService)
                val fd = establishTun(s, psiphon = false, proto = s.proto, forMihomo = true)
                if (fd > 0) {
                    EngineBridge.peek()?.let { e ->
                        runCatching {
                            e.setTunFD(fd.toLong())
                            e.setVPNState(true)
                        }
                        EngineBridge.refresh(e)
                    }
                    EngineBridge.note("[vpn] OpenVPN 系统 VPN 已启用（tun fd=$fd）")
                }
                fd.toLong()
            } catch (t: Throwable) {
                EngineBridge.note("[vpn] OpenVPN 建 tun 异常：${t.javaClass.simpleName}: ${t.message}")
                -1L
            }
        }
    }

    private val openvpnTunProvider = object : com.xiaohe.engine.TunProvider {
        override fun establishTun(
            address: String,
            prefixLen: Long,
            routesCSV: String,
            dnsCSV: String,
            mtu: Long,
        ): Long {
            if (!allowTunEstablish) {
                EngineBridge.note("[vpn] 本轮连接已取消，拒绝再建系统 VPN（避免图标/fd 残留）")
                return -1L
            }
            return establishOpenVpnTun(
                address,
                prefixLen.toInt(),
                routesCSV,
                dnsCSV,
                mtu.toInt(),
            ).toLong()
        }
    }

    /**
     * 建立系统 VPN，并把 fd 借给引擎读写（**所有权仍在本类**，见 [tunPfd]）。
     *
     * 换点前先 [closeTun]：新 tun 建立时旧的一定要先关掉，否则旧 fd 会一直挂在
     * 系统 VPN 上，几次之后 fd 号被复用，谁关谁都说不清了。
     */
    /**
     * 为 mihomo 的 tun 入站建系统 VPN（订阅模式 / WARP 模式 + OpenVPN 都用它）。
     *
     * 只做一件事：把「MTU 1280 + 地址 198.18.0.1/30」这两个与内核配置强绑定的
     * 参数固定下来，避免调用点各自传错（0.2.95 之前 WARP + OpenVPN 用 172.16.0.2，
     * gVisor 直接丢包）。
     */
    private fun establishTunForMihomo(s: AppSettings, proto: String): Int =
        establishTun(s, false, proto, forMihomo = true)

    /**
     * 系统 tun 该用多大 MTU —— **唯一入口**（0.2.103）。
     *
     * 抽出来是因为以前有两处各算一遍：`establishTun` 里算一次真的用，
     * 建完之后打日志时又算一次。0.2.101 给 wwarp 加了分支，只改了前者，
     * 于是日志里同一张网卡先打 `MTU=1200` 再打 `MTU=1280` —— 排查时
     * 一眼看去像「建了两次 tun、后一次把前一次覆盖了」，白白绕了一圈。
     */
    private fun tunMtuFor(
        proto: String,
        psiphon: Boolean,
        s: AppSettings,
        forMihomo: Boolean = false,
    ): Int = when {
        forMihomo -> SUB_TUN_MTU
        psiphon -> PSIPHON_TUN_MTU
        // MASQUE 的 tun MTU 必须比普通模式小：每个 IP 包会封装成一个 CONNECT-IP
        // DATAGRAM（+ contextID + QUIC + UDP + IP 头），1280 的内层包在外层 v6
        // 路径上直接超限被丢 —— 见 engine/warp/masque.go 的 masqueMaxTunMTU。
        proto.startsWith("masque") -> masqueTunMtu(s)
        // 订阅模式：tun MTU 必须与内核配置里的 tun.mtu 一致。
        // subout.BuildConfig 对订阅模式固定写 1280（出站链路的封装余量按 1280
        // 算），用户改「MTU」设置只影响普通 WARP 模式。两边不一致时内核按自己
        // 的 MTU 切包、而接口按另一个值收 —— 超过那个值的包整包丢弃，
        // 表现为「大请求（下载/上传）失败、小请求正常」。
        s.isSubscription -> SUB_TUN_MTU
        // WARP-in-WARP：内层还要再套一层，接口 MTU 必须减掉嵌套开销。
        // 不减的话握手能过（包小）、数据全丢（包满）—— 见 WWARP_NESTED_OVERHEAD。
        proto == "wwarp" -> (s.mtu - WWARP_NESTED_OVERHEAD).coerceAtLeast(576)
        else -> s.mtu
    }

    /**
     * 建立系统 VPN 并返回 fd。
     *
     * [forMihomo] 为 true 时按「mihomo 原生出站的 tun 入站」建：MTU 与地址都取
     * 订阅模式那套（1280 / 198.18.0.1/30），因为内核的 `tun.inet4-address`
     * 写死了 198.18.0.1/30，地址不一致会被 gVisor 静默丢弃。
     *
     * WARP 模式 + OpenVPN（0.2.96 起）就走这条路：系统的 tun 只是「把 App 的包
     * 喂给 mihomo」的入口，OpenVPN 服务端下发的 ifconfig 由内核自己的 netstack
     * 实现，与这张网卡的地址无关。
     */
    private fun establishTun(
        s: AppSettings,
        psiphon: Boolean,
        proto: String,
        forMihomo: Boolean = false,
    ): Int {
        val mtu = tunMtuFor(proto, psiphon, s, forMihomo)

        // 候选地址（2026-11-11 用户日志：masque / masque-x2 反复
        // `establish 异常: Cannot set address`，而 wg / awg 同一时刻正常）。
        //
        // 根因是**上一个 tun 接口还没被系统回收**时，新接口再配同一个地址会被拒。
        // 每次都一样的是 v6 地址 `fd00:1:...`，所以它最容易撞；v4 的 172.16.0.2
        // **不能换**（引擎的 netstack 设备地址固定是它，换了回程包在内核里没有归属，
        // 等于连上就断），能换的只有「要不要 v6」+「等一会儿再试」。
        // 订阅出口：tun 地址必须和内核期望的一致。
        //
        // mihomo 的 tun 本地地址取自 dns.FakeIPRange（默认 198.18.0.1/16，取 /30），
        // 也就是 **198.18.0.1/30**；而普通模式的 172.16.0.2 是 WARP netstack 的设备
        // 地址。两者不一致时 gvisor 栈不认这个网卡，包会被静默丢弃 ——
        // 现象正是用户报的「已连接、出口 IP 获取中、上下行 0 B/s」。
        // 订阅出口：tun 地址必须等于 mihomo 的 tun 本地地址（dns.FakeIPRange 取 /30
        // → 198.18.0.1/30），否则 gVisor 栈不认这张网卡。
        val tunV4 = if (s.isSubscription || forMihomo) SUB_TUN_V4 else TUN_ADDR_V4
        val tunBits = if (s.isSubscription || forMihomo) 30 else 32
        // 同上（见 establishOpenVpnTun 的说明）：MTU < 1280 的接口不能配 v6 地址。
        // MASQUE 走 v6 传输时 tun MTU 是 1160，旧代码在 s.ipv6=true 下只给一组
        // 候选（带 v6）→ 每次都抛 Cannot set address 且没有任何回退，
        // 正是 docs/pitfalls.md 第 33 节那串「masque 反复 establish 异常」。
        // 赛风出口不抓 IPv6（0.2.121）：赛风隧道对 v6 包黑洞，双栈应用
        // （YouTube/X）优先走 AAAA 就表现为「连上了却打不开」（真机
        // 2026-12-12，出口 JP 正常、流量在走，YouTube/X 仍打不开）。
        // 不配 v6 地址/路由后应用回落 IPv4 经赛风出口。
        val v6OK = mtu >= IPV6_MIN_MTU && !psiphon
        if (psiphon && s.ipv6) {
            EngineBridge.note("[vpn] 赛风出口：不抓 IPv6 路由（防双栈应用 AAAA 黑洞），流量走 IPv4")
        }
        if (!v6OK && s.ipv6 && !psiphon) {
            EngineBridge.note(
                "[vpn] tun MTU=$mtu < $IPV6_MIN_MTU：本轮不配 v6 地址" +
                    "（内核不允许，硬加会被系统拒绝整次 establish）"
            )
        }
        val variants = buildList {
            if (v6OK) {
                add(TunVariant(tunV4, true, if (s.subExit) "订阅出口地址 + v6" else "默认地址 + v6"))
            }
            add(TunVariant(tunV4, false, if (v6OK) "不带 v6" else "MTU $mtu，不配 v6"))
            add(TunVariant(tunV4, false, "不带 v6，等旧接口回收后重试"))
        }
        var last: Throwable? = null
        for ((i, v) in variants.withIndex()) {
            if (i == variants.size - 1) {
                // 最后一组先等 400ms：系统回收旧 tun 是异步的，紧接着 establish
                // 就是日志里那串「连续 Cannot set address」的成因。
                runCatching { Thread.sleep(400) }
            }
            try {
                val b = Builder()
                    .setSession(getString(R.string.app_name))
                    .setMtu(mtu)
                    .setBlocking(true)
                vpnStep("addAddress(${v.addr}/$tunBits)") { b.addAddress(v.addr, tunBits) }

                // 路由策略：VpnService 只有一种表达方式 —— **加了路由的网段才进 tun**，
                // 没加的直接走物理网卡。三种规则模式就是三份路由集合。
                vpnStep("路由策略(${s.rulePolicy})") { applyRoutePolicy(b, s) }

                // IPv6 只在**用户真的开了 v6** 时才抓进隧道。
                //
                // 之前为了「防泄漏」在 v6 关闭时也加 ::/0 + v6 地址（fail closed），
                // 但隧道本身没有 v6 出口（WARP/MASQUE 走 v4，mihomo tun 只配了
                // inet4-address）：所有 AAAA 连接进 tun 后直接黑洞。Chrome / Google
                // 系优先 v6，于是先卡到超时才回退 v4 —— 用户看到的就是
                // 「能打开百度（只有 A 记录），打不开谷歌/YouTube」。
                //
                // 取舍：v6 关闭时不抓，v6 连接走物理网卡（属泄漏，但可用）。
                // 要既不泄漏又可用，就把设置里的 IPv6 打开。
                // IPv6 路由与 v4 并列（0.2.118 起）：绕过大陆下 ::/0 减去大陆 v6 段，
                // 其余策略与旧版一致；关了就不抓（见上面 v6 关闭时的取舍注释）。
                vpnStep("IPv6 路由") { applyV6RoutePolicy(b, s, v.withV6) }
                vpnStep("DNS") { applyDnsGuard(b, s, emptyList()) }
                vpnStep("分应用") { applySplit(b, s) }
                // 数据面内核和 App 在同一个进程里：必须把自己排除出 VPN，
                // 否则 mihomo 连节点的 socket 会被自己的 tun 抓走（自己抓自己）。
                vpnStep("排除自身") { excludeSelf(b, s) }

                // 新的一步之前先把上一个 tun 关掉：fd 只归本类所有。
                closeTun(sync = true)
                val pfd = b.establish()
                if (pfd == null) {
                    EngineBridge.note("[vpn] establish 返回 null（VPN 授权可能已被撤销）")
                    continue
                }
                val fd = pfd.fd
                synchronized(tunLock) {
                    tunPfd = pfd
                    tunFd = fd
                }
                EngineBridge.note(
                    "[vpn] 系统 VPN 已启用（tun fd=$fd, MTU=$mtu" +
                        (if (i > 0) "，第 ${i + 1} 组：${v.label}" else "") + "）"
                )
                return pfd.fd
            } catch (t: Throwable) {
                last = t
                EngineBridge.note(
                    "[vpn] establish 失败（${i + 1}/${variants.size} ${v.label}）：" +
                        "${t.javaClass.simpleName}: ${t.message}" +
                        if (i + 1 < variants.size) "，换下一组再试" else ""
                )
            }
        }
        EngineBridge.note("[vpn] establish 异常: ${last?.message}")
        return -1
    }

    /**
     * 按「规则模式」决定加哪些路由。
     *
     *   global     → 0.0.0.0/0（全部进隧道）
     *   bypass-cn  → 0.0.0.0/0 减去大陆网段（CN 直连）
     *   blacklist  → 只加规则里写 proxy 的网段（其余直连）
     *
     * 大陆网段是运行时拉取的（engine/cnroutes.go），拉取发生在**连上之后**，
     * 所以这里可能还没数据 —— 那就按全局处理并写一行日志，不装作生效了。
     *
     * 用户规则（ruleText + userRulesJson 的 IP/CIDR 行，三档模式只决定
     * user/订阅两个来源的冲突顺序，用户规则在任何一档都参与匹配）：
     *  - bypass-cn：排除集 = CN表 − 用户 proxy 段 ＋ 用户 direct 段；
     *  - 全局：direct 段从隧道挖掉；黑名单：只抓 proxy 段。
     * 域名行在 TUN 层永远不生效（见 parseCustomRules 的丢弃报告）。
     */
    private fun applyRoutePolicy(b: Builder, s: AppSettings) {
        // 订阅模式下所有出口均由内嵌 mihomo 接管系统 tun 并执行 BypassCN / 自定义规则；
        // 系统 VPN 必须把流量全部导进 tun，避免域名规则或 CN 分流绕过内核。
        // 用户规则的顺序（userRuleMode）由引擎侧的规则文本接线
        // （EngineBridge.effectiveEngineRuleText），TUN 层这里只负责全量导流。
        if (s.isSubscription) {
            b.addRoute("0.0.0.0", 0)
            EngineBridge.note("[vpn] 分流=${s.rulePolicy}：由订阅内核统一按域名与网段执行")
            return
        }
        // 自定义规则只解析一次：IP/CIDR 行进路由，域名/格式错误的行只报告不静默丢弃。
        val report = parseCustomRules(s.ruleText)
        if (report.dropped.isNotEmpty()) {
            val shown = report.dropped.take(3).joinToString("；") { "第${it.lineNo}行 ${it.raw.trim()}（${it.reason}）" }
            val rest = if (report.dropped.size > 3) "，等 ${report.dropped.size} 行" else ""
            EngineBridge.note("[vpn] 自定义规则丢弃 ${report.dropped.size} 行：$shown$rest")
        }
        val userCidrs = effectiveUserCidrs(s, report)
        when (s.rulePolicy) {
            "bypass-cn" -> {
                val cn = loadCNRoutes()
                val excl = bypassExclusions(cn, userCidrs)
                if (cn.isEmpty()) {
                    // CN 表还没下载：本次按全局处理（连上后会自动拉取），但用户
                    // direct 段仍排除 —— 排除集公式在 CN 表为空时退化成 direct 段。
                    if (excl.excluded.isEmpty()) {
                        EngineBridge.note(
                            "[vpn] 分流=绕过大陆，但大陆路由表还没下载，本次按全局处理（连上后会自动拉取）"
                        )
                        b.addRoute("0.0.0.0", 0)
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        b.addRoute("0.0.0.0", 0)
                        var excluded = 0
                        for ((net, len) in excl.excluded) {
                            runCatching {
                                b.excludeRoute(
                                    IpPrefix(InetAddress.getByAddress(intToBytes(net)), len)
                                )
                            }.onSuccess { excluded++ }
                        }
                        EngineBridge.note(
                            "[vpn] 分流=绕过大陆，但大陆路由表还没下载，本次按全局处理" +
                                "（连上后会自动拉取）；用户 direct 段仍排除 $excluded 条"
                        )
                    } else {
                        val gaps = complementV4(excl.excluded)
                        for ((net, len) in gaps) b.addRoute(intToIp(net), len)
                        EngineBridge.note(
                            "[vpn] 分流=绕过大陆，但大陆路由表还没下载，${gaps.size} 条补集路由" +
                                "（API<33 无 excludeRoute；用户 direct 段已并入）"
                        )
                    }
                    return
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    b.addRoute("0.0.0.0", 0)
                    var excluded = 0
                    for ((net, len) in excl.excluded) {
                        runCatching {
                            b.excludeRoute(
                                IpPrefix(InetAddress.getByAddress(intToBytes(net)), len)
                            )
                        }.onSuccess { excluded++ }
                    }
                    EngineBridge.note(
                        "[vpn] 分流=绕过大陆：全局 + 排除 ${excl.excluded.size} 个网段" +
                            "（大陆 ${excl.cnCount} 条，被用户 proxy 段碰到 ${excl.cutCount} 条，" +
                            "用户 direct 追加 ${excl.directCount} 条；实际排除 $excluded 条）"
                    )
                } else {
                    // API 24–32 没有 excludeRoute，只能加「CN 之外」的补集前缀。
                    val gaps = complementV4(excl.excluded)
                    for ((net, len) in gaps) b.addRoute(intToIp(net), len)
                    EngineBridge.note(
                        "[vpn] 分流=绕过大陆：${gaps.size} 条补集路由（API<33 无 excludeRoute；" +
                            "大陆 ${excl.cnCount} 条，被用户 proxy 段碰到 ${excl.cutCount} 条，" +
                            "用户 direct 追加 ${excl.directCount} 条）"
                    )
                }
            }
            "blacklist" -> {
                val proxied = userCidrs.proxy
                if (proxied.isEmpty()) {
                    EngineBridge.note("[vpn] 分流=黑名单，但规则里没有 proxy 网段：本次不抓任何流量")
                } else {
                    for ((addr, len) in proxied) b.addRoute(intToIp(addr), len)
                    EngineBridge.note("[vpn] 分流=黑名单：只抓 ${proxied.size} 个网段")
                }
            }
            else -> {
                // 全局：默认全走隧道，但规则里写 direct 的**网段**要挖掉。
                // VPN 模式看不到域名，所以只有 IP/CIDR 形式的 direct 能在这里生效。
                val direct = userCidrs.direct
                if (direct.isEmpty()) {
                    b.addRoute("0.0.0.0", 0)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    b.addRoute("0.0.0.0", 0)
                    var excluded = 0
                    for ((net, len) in direct) {
                        runCatching {
                            b.excludeRoute(IpPrefix(InetAddress.getByAddress(intToBytes(net)), len))
                        }.onSuccess { excluded++ }
                    }
                    EngineBridge.note("[vpn] 分流=全局：排除 $excluded 条 direct 网段")
                } else {
                    // API 24–32 没有 excludeRoute：改成「0/0 减去 direct」的补集。
                    val gaps = complementV4(direct)
                    for ((net, len) in gaps) b.addRoute(intToIp(net), len)
                    EngineBridge.note(
                        "[vpn] 分流=全局：挖掉 ${direct.size} 条 direct 网段，${gaps.size} 条补集路由"
                    )
                }
            }
        }
    }

    /** 用户规则 JSON + 扁平 ruleText 里的 IP/CIDR 规则，按模式排好序后的有效集。 */
    private data class EffectiveUserCidrs(
        val proxy: List<Pair<Int, Int>>,
        val direct: List<Pair<Int, Int>>,
    )

    /**
     * 用户 IP/CIDR 规则的有效集（TUN 层用）。
     *
     * 来源有三档，按「先匹配到的为准」（逐 IP 的 first-match-wins）：
     *  1. userRulesJson 里 source="user" 的 ip-cidr 规则；
     *  2. userRulesJson 里 source="subscription" 的 ip-cidr 规则；
     *  3. ruleText 里的 IP/CIDR 行（扁平双写，来源一律算 user；与 JSON 同目标
     *     同动作时合并，与 JSON 冲突时以 JSON 为准）。
     *
     * 三档模式只决定 1、2 两档的冲突顺序（见 AppSettings.userRuleMode）：
     *  - "user-first"：用户规则先匹配，订阅规则补位；
     *  - "subscription"：订阅规则先匹配，用户规则补位；
     *  - "user-only"：只用用户规则，忽略订阅规则。
     * 无论哪一档，用户规则都参与匹配；CN 表是策略数据（不是订阅规则），
     * 用户 proxy 段在 bypass-cn 下永远从排除集里挖回（见 [bypassExclusions]）。
     * 域名/关键词/端口/应用等类型在 TUN 层没有对应的表达，不进这个集合。
     */
    private fun effectiveUserCidrs(s: AppSettings, report: CustomRuleReport): EffectiveUserCidrs {
        val json = parseUserRulesJson(s.userRulesJson)
        fun ints(rules: List<JsonUserRule>, action: String, source: String): List<Pair<Int, Int>> =
            rules.filter { it.action == action && it.source == source }
                .mapNotNull { ipCidrToPair(it.target) }
        val jsonUserP = ints(json, "proxy", "user")
        val jsonUserD = ints(json, "direct", "user")
        val jsonSubP = ints(json, "proxy", "subscription")
        val jsonSubD = ints(json, "direct", "subscription")
        // ruleText 行算 user 来源；与 JSON 冲突时以 JSON 为准。
        val textP = report.proxy.mapNotNull { (a, l) -> ipToInt(a)?.let { it to l } }
        val textD = report.direct.mapNotNull { (a, l) -> ipToInt(a)?.let { it to l } }
        val userP = canonicalizeCidrs(jsonUserP + subtractCidrs(textP, jsonUserD))
        val userD = canonicalizeCidrs(jsonUserD + subtractCidrs(textD, jsonUserP))
        val subP = canonicalizeCidrs(jsonSubP)
        val subD = canonicalizeCidrs(jsonSubD)
        return when (s.effectiveUserRuleMode) {
            "user-only" -> EffectiveUserCidrs(userP, userD)
            "subscription" -> EffectiveUserCidrs(
                proxy = canonicalizeCidrs(subP + subtractCidrs(userP, subD)),
                direct = canonicalizeCidrs(subD + subtractCidrs(userD, subP)),
            )
            else -> EffectiveUserCidrs( // "user-first"（默认也是这档）
                proxy = canonicalizeCidrs(userP + subtractCidrs(subP, userD)),
                direct = canonicalizeCidrs(userD + subtractCidrs(subD, userP)),
            )
        }
    }

    /** bypass-cn 的有效排除集及其口径（供日志）。 */
    private data class BypassExclusions(
        val excluded: List<Pair<Int, Int>>,
        val cnCount: Int,
        val cutCount: Int,
        val directCount: Int,
    )

    /**
     * bypass-cn 的有效排除集 = CN表 − 用户 proxy 段 ＋ 用户 direct 段。
     *
     * CN 表是策略数据（不是「订阅规则」）：用户规则在任何一档模式下都优先于它
     * （订阅绝不能暂停用户规则；见 [effectiveUserCidrs] 的模式说明）。
     * cutCount = 被用户 proxy 段碰到的 CN 条数（整段挖掉或只挖掉一部分都算碰到；
     * 一段 proxy 可能只挖掉某条 CN 段的一部分，所以这只是个约数）。
     */
    private fun bypassExclusions(
        cn: List<Pair<Int, Int>>,
        user: EffectiveUserCidrs,
    ): BypassExclusions {
        val kept = if (user.proxy.isEmpty()) cn else subtractCidrs(cn, user.proxy)
        val cutCount = if (user.proxy.isEmpty()) 0 else cn.count { c ->
            user.proxy.any { q -> cidrsOverlap(c, q) }
        }
        val excluded = canonicalizeCidrs(kept + user.direct)
        return BypassExclusions(
            excluded = excluded,
            cnCount = cn.size,
            cutCount = cutCount,
            directCount = user.direct.size,
        )
    }

    /** 用户规则 JSON + 扁平 ruleText 里的 v6 IP/CIDR 规则，按模式排好序后的有效集。 */
    private data class EffectiveUserCidrsV6(
        val proxy: List<Pair<BigInteger, Int>>,
        val direct: List<Pair<BigInteger, Int>>,
    )

    /**
     * 用户 v6 IP/CIDR 规则的有效集（TUN 层用，与 v4 版 [effectiveUserCidrs] 同构）。
     * ruleText 行在 report 里是 (字面量, 前缀长)，v4 字面量解析 v6 会返回 null，
     * 所以两边天然分开；JSON 规则同样按目标解析。
     */
    private fun effectiveUserCidrsV6(s: AppSettings, report: CustomRuleReport): EffectiveUserCidrsV6 {
        val json = parseUserRulesJson(s.userRulesJson)
        fun v6s(rules: List<JsonUserRule>, action: String, source: String): List<Pair<BigInteger, Int>> =
            rules.filter { it.action == action && it.source == source }
                .mapNotNull { parseV6Cidr(it.target) }
        val jsonUserP = v6s(json, "proxy", "user")
        val jsonUserD = v6s(json, "direct", "user")
        val jsonSubP = v6s(json, "proxy", "subscription")
        val jsonSubD = v6s(json, "direct", "subscription")
        // ruleText 行算 user 来源；与 JSON 冲突时以 JSON 为准。
        val textP = report.proxy.mapNotNull { (a, l) -> parseV6Cidr("$a/$l") }
        val textD = report.direct.mapNotNull { (a, l) -> parseV6Cidr("$a/$l") }
        val userP = canonicalizeCidrsV6(jsonUserP + subtractCidrsV6(textP, jsonUserD))
        val userD = canonicalizeCidrsV6(jsonUserD + subtractCidrsV6(textD, jsonUserP))
        val subP = canonicalizeCidrsV6(jsonSubP)
        val subD = canonicalizeCidrsV6(jsonSubD)
        return when (s.effectiveUserRuleMode) {
            "user-only" -> EffectiveUserCidrsV6(userP, userD)
            "subscription" -> EffectiveUserCidrsV6(
                proxy = canonicalizeCidrsV6(subP + subtractCidrsV6(userP, subD)),
                direct = canonicalizeCidrsV6(subD + subtractCidrsV6(userD, subP)),
            )
            else -> EffectiveUserCidrsV6( // "user-first"（默认也是这档）
                proxy = canonicalizeCidrsV6(userP + subtractCidrsV6(subP, userD)),
                direct = canonicalizeCidrsV6(userD + subtractCidrsV6(subD, userP)),
            )
        }
    }

    /**
     * IPv6 路由策略（0.2.118 起，与 [applyRoutePolicy] 的 v4 版并列）。
     *
     *   global     → ::/0（全部进隧道），减去用户 direct 的 v6 段；
     *   bypass-cn  → ::/0 减去大陆 v6 网段（CN 直连），与 v4 同公式；
     *   blacklist  → 只加规则里写 proxy 的 v6 网段（其余直连）。
     *
     * [withV6] 为 false（MTU < 1280 的变体）时什么都不做；s.ipv6 关着时
     * 只写一行日志，不抓 ::/0（v6 流量直连，行为与旧版一致）。
     * 订阅模式下 ::/0 全抓进 tun，由 mihomo 内核执行分流（与 v4 一致）。
     */
    private fun applyV6RoutePolicy(b: Builder, s: AppSettings, withV6: Boolean) {
        if (!withV6) return
        if (!s.ipv6) {
            EngineBridge.note("[vpn] IPv6 未开启：不抓 ::/0（v6 流量直连；双栈应用在绕过大陆下可能撞墙）")
            return
        }
        val tunV6 = tunIPv6Address()
        EngineBridge.note("[vpn] IPv6 已开启：tun v6 地址 $tunV6")
        vpnStep("addAddress($tunV6)") { b.addAddress(tunV6, 128) }
        if (s.isSubscription) {
            vpnStep("addRoute(::/0)") { b.addRoute("::", 0) }
            EngineBridge.note("[vpn] 分流=${s.rulePolicy} v6：由订阅内核统一按域名与网段执行")
            return
        }
        val report = parseCustomRules(s.ruleText)
        val userV6 = effectiveUserCidrsV6(s, report)
        when (s.rulePolicy) {
            "bypass-cn" -> {
                val cn = loadCNRoutesV6(filesDir)
                val excl = bypassExclusionsV6(cn, userV6.proxy, userV6.direct)
                if (cn.isEmpty()) {
                    // v6 表还没下载：本次按全局处理（连上后会自动拉取），但用户
                    // direct 段仍排除 —— 排除集公式在 v6 表为空时退化成 direct 段。
                    vpnStep("addRoute(::/0)") { b.addRoute("::", 0) }
                    if (excl.excluded.isEmpty()) {
                        EngineBridge.note(
                            "[vpn] 分流=绕过大陆 v6：大陆 IPv6 路由表还没下载，本次按全局处理（连上后会自动拉取）"
                        )
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        var excluded = 0
                        for ((net, len) in excl.excluded) {
                            runCatching {
                                b.excludeRoute(IpPrefix(InetAddress.getByAddress(bigIntToIPv6Bytes(net)), len))
                            }.onSuccess { excluded++ }
                        }
                        EngineBridge.note(
                            "[vpn] 分流=绕过大陆 v6：大陆 IPv6 路由表还没下载，本次按全局处理" +
                                "（连上后会自动拉取）；用户 direct 段仍排除 $excluded 条"
                        )
                    } else {
                        val gaps = complementV6(excl.excluded)
                        for ((net, len) in gaps) b.addRoute(bigIntToIPv6String(net), len)
                        EngineBridge.note(
                            "[vpn] 分流=绕过大陆 v6：大陆 IPv6 路由表还没下载，${gaps.size} 条补集路由" +
                                "（API<33 无 excludeRoute；用户 direct 段已并入）"
                        )
                    }
                    return
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    vpnStep("addRoute(::/0)") { b.addRoute("::", 0) }
                    var excluded = 0
                    for ((net, len) in excl.excluded) {
                        runCatching {
                            b.excludeRoute(IpPrefix(InetAddress.getByAddress(bigIntToIPv6Bytes(net)), len))
                        }.onSuccess { excluded++ }
                    }
                    EngineBridge.note(
                        "[vpn] 分流=绕过大陆 v6：全局 + 排除 ${excl.excluded.size} 个网段" +
                            "（大陆 ${excl.cnCount} 条，被用户 proxy 段碰到 ${excl.cutCount} 条，" +
                            "用户 direct 追加 ${excl.directCount} 条；实际排除 $excluded 条）"
                    )
                } else {
                    // API 24–32 没有 excludeRoute，只能加「CN 之外」的补集前缀。
                    val gaps = complementV6(excl.excluded)
                    for ((net, len) in gaps) b.addRoute(bigIntToIPv6String(net), len)
                    EngineBridge.note(
                        "[vpn] 分流=绕过大陆 v6：${gaps.size} 条补集路由（API<33 无 excludeRoute；" +
                            "大陆 ${excl.cnCount} 条，被用户 proxy 段碰到 ${excl.cutCount} 条，" +
                            "用户 direct 追加 ${excl.directCount} 条）"
                    )
                }
            }
            "blacklist" -> {
                val proxied = userV6.proxy
                if (proxied.isEmpty()) {
                    EngineBridge.note("[vpn] 分流=黑名单 v6：规则里没有 proxy 的 v6 网段，本次不抓 v6 流量")
                } else {
                    for ((net, len) in proxied) b.addRoute(bigIntToIPv6String(net), len)
                    EngineBridge.note("[vpn] 分流=黑名单 v6：只抓 ${proxied.size} 个网段")
                }
            }
            else -> {
                // 全局：默认全走隧道，但规则里写 direct 的 v6 网段要挖掉。
                val direct = userV6.direct
                if (direct.isEmpty()) {
                    vpnStep("addRoute(::/0)") { b.addRoute("::", 0) }
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    vpnStep("addRoute(::/0)") { b.addRoute("::", 0) }
                    var excluded = 0
                    for ((net, len) in direct) {
                        runCatching {
                            b.excludeRoute(IpPrefix(InetAddress.getByAddress(bigIntToIPv6Bytes(net)), len))
                        }.onSuccess { excluded++ }
                    }
                    EngineBridge.note("[vpn] 分流=全局 v6：排除 $excluded 条 direct 网段")
                } else {
                    // API 24–32 没有 excludeRoute：改成「::/0 减去 direct」的补集。
                    val gaps = complementV6(direct)
                    for ((net, len) in gaps) b.addRoute(bigIntToIPv6String(net), len)
                    EngineBridge.note(
                        "[vpn] 分流=全局 v6：挖掉 ${direct.size} 条 direct 网段，${gaps.size} 条补集路由"
                    )
                }
            }
        }
    }

    /** 前缀长度对应的掩码（len=0 → 0；Kotlin 的 shl 32 会绕回 0 位，必须单拎出来）。 */
    private fun maskInt(len: Int): Int = if (len == 0) 0 else (-1 shl (32 - len))

    /** (net,len) → 闭区间 [start,end]；网络号先掩码，主机位不影响区间。 */
    private fun cidrToRange(net: Int, len: Int): Pair<Long, Long> {
        val masked = net and maskInt(len)
        val start = masked.toLong() and 0xFFFFFFFFL
        val size = if (len == 0) 0x100000000L else 1L shl (32 - len)
        return start to (start + size - 1)
    }

    /** 合并重叠/相邻区间（输入须按起点排好序）。与 complementV4 共用。 */
    private fun mergeRanges(sorted: List<Pair<Long, Long>>): List<Pair<Long, Long>> {
        val merged = mutableListOf<Pair<Long, Long>>()
        for (r in sorted) {
            val last = merged.lastOrNull()
            if (last != null && r.first <= last.second + 1) {
                if (r.second > last.second) merged[merged.size - 1] = last.first to r.second
            } else {
                merged.add(r)
            }
        }
        return merged
    }

    /** CIDR 列表 → 合并后的最简 CIDR 列表（去重、去包含、合并相邻）。 */
    private fun canonicalizeCidrs(list: List<Pair<Int, Int>>): List<Pair<Int, Int>> {
        if (list.isEmpty()) return emptyList()
        val merged = mergeRanges(list.map { (n, l) -> cidrToRange(n, l) }.sortedBy { it.first })
        return merged.flatMap { (a, b) -> rangeToCidrs(a, b) }
    }

    /** 两个 CIDR 是否有重叠（一个包含另一个，或相等）。 */
    private fun cidrsOverlap(a: Pair<Int, Int>, b: Pair<Int, Int>): Boolean {
        val minLen = minOf(a.second, b.second)
        val mask = maskInt(minLen)
        return (a.first and mask) == (b.first and mask)
    }

    /**
     * 从 base 里挖掉 cut 里的每一段（CIDR 之间要么包含要么不交，逐段处理即可）。
     * cut 里的段完全包含 base 里的段时整段挖掉；base 包含 cut 时只挖掉那一块，
     * 剩下的兄弟段保留。
     */
    private fun subtractCidrs(
        base: List<Pair<Int, Int>>,
        cut: List<Pair<Int, Int>>,
    ): List<Pair<Int, Int>> {
        var out = base
        for ((qNet0, qLen) in cut) {
            val qNet = qNet0 and maskInt(qLen)
            val next = mutableListOf<Pair<Int, Int>>()
            for ((pNet0, pLen) in out) {
                val pNet = pNet0 and maskInt(pLen)
                when {
                    // Q 包含 P（含相等）：整段挖掉。
                    qLen <= pLen && (pNet and maskInt(qLen)) == qNet -> Unit
                    // P 包含 Q：只挖掉 Q 那一块，剩下的兄弟段保留。
                    pLen < qLen && (qNet and maskInt(pLen)) == pNet -> {
                        for (d in pLen until qLen) {
                            val bit = 1 shl (31 - d)
                            val sib = (qNet and maskInt(d + 1)) xor bit
                            next.add(sib to d + 1)
                        }
                    }
                    // 不交：保留。
                    else -> next.add(pNet to pLen)
                }
            }
            out = next
        }
        return out
    }

    /** 读引擎落盘的大陆路由表（filesDir/engine/cn-cidrs.txt），返回 (网络号, 前缀长)。 */
    private fun loadCNRoutes(): List<Pair<Int, Int>> {
        val f = File(File(filesDir, "engine"), "cn-cidrs.txt")
        if (!f.isFile) return emptyList()
        return runCatching {
            f.readLines().mapNotNull { line ->
                val t = line.trim()
                if (t.isEmpty() || t.startsWith("#")) return@mapNotNull null
                val slash = t.indexOf('/')
                if (slash <= 0) return@mapNotNull null
                val net = ipToInt(t.substring(0, slash)) ?: return@mapNotNull null
                val len = t.substring(slash + 1).toIntOrNull() ?: return@mapNotNull null
                if (len !in 0..32) return@mapNotNull null
                // 掩掉主机位：文件正常由 Go 的 parseCIDRLines 写（已掩码去重），
                // 这里是兜底 —— 带主机位的行否则会在 excludeRoute 里被系统拒绝。
                (net and maskInt(len)) to len
            }
        }.getOrDefault(emptyList())
    }

    /** CN 段之外的部分，拆成最少的 CIDR 前缀（API &lt; 33 没有 excludeRoute 时用）。 */
    private fun complementV4(cn: List<Pair<Int, Int>>): List<Pair<Int, Int>> {
        // 先合并重叠/相邻区间：数据源里常有互相包含的段。
        // （反编译产物里这段合并少了 else 分支、会重复追加；复刻源码里 else 一直都在，
        //  这里只是把它抽成 mergeRanges 与 canonicalizeCidrs 共用，行为不变。）
        val merged = mergeRanges(cn.map { (net, len) -> cidrToRange(net, len) }.sortedBy { it.first })

        val out = mutableListOf<Pair<Int, Int>>()
        var cursor = 0L
        val end = 0xFFFFFFFFL
        for (r in merged) {
            if (r.first > cursor) out.addAll(rangeToCidrs(cursor, r.first - 1))
            if (r.second + 1 > cursor) cursor = r.second + 1
            if (cursor > end) return out
        }
        if (cursor <= end) out.addAll(rangeToCidrs(cursor, end))
        return out
    }

    /** 把闭区间拆成 CIDR：每次取「起点对齐且不越过终点」的最大块。 */
    private fun rangeToCidrs(startIn: Long, endIn: Long): List<Pair<Int, Int>> {
        val out = mutableListOf<Pair<Int, Int>>()
        var start = startIn
        while (start <= endIn) {
            var alignBits = 0
            while (alignBits < 32 && (start and (1L shl alignBits)) == 0L) alignBits++
            var size = 1L shl alignBits
            while (size > endIn - start + 1) size = size shr 1
            var prefix = 32
            var sz = size
            while (sz > 1) {
                sz = sz shr 1
                prefix--
            }
            out.add(start.toInt() to prefix)
            start += size
        }
        return out
    }

    /** DNS 分流只在绕过大陆 + 系统 VPN 模式下启用（订阅/仅代理各有自己的 DNS 路径）。 */
    private fun shouldSplitDns(s: AppSettings): Boolean =
        s.rulePolicy == "bypass-cn" && !s.isProxyMode && !s.isSubscription &&
            !(s.dnsOff && !s.dnsGuard)

    /**
     * 给 DNS 分流器用的「地址是否在大陆表里」判定（0.2.118 起）。
     * v4/v6 表各读一次、合并成区间后二分查；每轮连接重建，表更新后下次连接生效。
     */
    private fun buildCNMembership(): (InetAddress) -> Boolean {
        val v4Ranges = mergeRanges(loadCNRoutes().map { (n, l) -> cidrToRange(n, l) }.sortedBy { it.first })
        val v6Ranges = v6Ranges(loadCNRoutesV6(filesDir))
        fun containsV4(u: Long): Boolean {
            var lo = 0
            var hi = v4Ranges.size - 1
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                val r = v4Ranges[mid]
                when {
                    u < r.first -> hi = mid - 1
                    u > r.second -> lo = mid + 1
                    else -> return true
                }
            }
            return false
        }
        return { addr ->
            val bytes = addr.address
            if (bytes.size == 4) {
                val u = (((bytes[0].toInt() and 0xFF) shl 24) or
                    ((bytes[1].toInt() and 0xFF) shl 16) or
                    ((bytes[2].toInt() and 0xFF) shl 8) or
                    (bytes[3].toInt() and 0xFF)).toLong() and 0xFFFFFFFFL
                containsV4(u)
            } else if (bytes.size == 16) {
                v6Contains(v6Ranges, ipv6ToBigInt(addr))
            } else {
                false
            }
        }
    }

    /**
     * DNS 防泄漏：决定这次下发哪些解析器，并把它们钉进隧道。
     *
     * 为什么需要（用户实测：VPN 模式连上后 ipleak 报 DNS 泄露）：
     *  - 默认列表里有 **223.5.5.5（阿里 DNS）**，查询哪怕走了隧道，落地解析器也是
     *    国内的，测试站点直接判泄露；
     *  - 「绕过大陆」分流会把 CN 网段从 tun 里排除，223.5.5.5 正好在 CN 里 ——
     *    查询根本不进隧道，从物理网卡直发，这是**真泄露**，不是显示问题；
     *  - 「黑名单」分流只抓规则里写 proxy 的网段，默认路由不加，DNS 一样直连。
     *
     * 所以防泄漏做三件事：
     *  1. 剔除已知的国内公共解析器（出口侧解析器优先：服务器 push 的 > 用户列表 > 1.1.1.1）；
     *  2. 给每个解析器加一条 /32（/128）主机路由，任何分流策略下都进隧道；
     *  3. 永不下发空列表 —— 空列表时系统会退回物理网络的 DNS，那等于没开 VPN。
     *
     * 返回实际下发的列表（调用方可用于日志）。
     */
    private fun applyDnsGuard(b: Builder, s: AppSettings, pushed: List<String>): List<String> {
        if (s.dnsOff && !s.dnsGuard) {
            EngineBridge.note("[dns] 未下发 DNS（用户关闭，且防泄漏也关着）")
            return emptyList()
        }

        // DNS 分流（0.2.118）：分流器在跑时系统 DNS 只下发本地 127.0.0.1，
        // 由分流器按域名决定直连/隧道；不再给公共解析器加主机路由（分流器的
        // 上游 socket 自己决定走不走 tun：直连的 protect、隧道的进 tun）。
        val splitter = dnsSplitter
        if (splitter != null && splitter.isRunning) {
            if (runCatching { b.addDnsServer("127.0.0.1") }.isSuccess) {
                EngineBridge.note("[dns] 分流：系统 DNS 指向本地 127.0.0.1（国内域名直连解析，国外域名隧道解析）")
                return listOf("127.0.0.1")
            }
            EngineBridge.note("[dns] 分流器已启动但下发 127.0.0.1 失败，回退到公共解析器")
        }

        // 0.2.67 实测修复：以前开了防泄漏、节点又 push 了私有解析器（如
        // 10.211.254.254）时，**只下发这一个**。公共 VPN Gate 节点经常不提供 DNS
        // 服务，于是 speedtest 能跑 20 Mbps（测速用已解析的地址），网页却全部
        // 卡在域名解析超时 —— 用户看到的就是「网速没问题、很多网页打不开/加载慢」。
        //
        // 现在多个解析器一起下发：用户设置（默认 1.1.1.1）优先、公共兜底
        // 8.8.8.8、节点私有解析器放最后（同国，leak 判定友好）。Android 的
        // resolver 会在某个解析器超时后自动切到下一个，并把失败的排到后面。
        // 注意**不要**退回物理网络 DNS：墙内递归解析污染比慢更糟。
        val pushedClean = pushed.filter { it !in LEAKY_RESOLVERS }
        val userDns = s.dnsList().filter { it !in LEAKY_RESOLVERS }
        val dns = (userDns + listOf("1.1.1.1", "8.8.8.8") + pushedClean)
            .distinct()
            .ifEmpty { listOf("1.1.1.1") }
        val source = if (pushedClean.isEmpty()) "用户设置+公共兜底" else "用户设置+公共兜底+节点下发"
        val dropped = (pushed + s.dnsList()).filter { it in LEAKY_RESOLVERS }.distinct()
        var added = 0
        for (addr in dns) {
            if (runCatching { b.addDnsServer(addr) }.isSuccess) added++
        }
        // 解析器地址一律加 /32（/128）主机路由，**不管 dnsGuard 开没开**。
        //
        // 这是功能正确性，不是隐私选项（审计 2026-11-25 §2.2）：黑名单模式下
        // VpnService 只抓规则里写 proxy 的网段，公网解析器（1.1.1.1 / 8.8.8.8）
        // 根本不在里面 —— 查询从物理网卡出去，墙内必被丢弃，表现就是「VPN 图标
        // 亮着、域名全解析不出来」。以前这条路由只在 dnsGuard=true 时补，
        // 关掉防泄漏等于把 DNS 打死。
        var routed = 0
        for (addr in dns) {
            // 只处理 IP 字面量：对主机名调 getByName 会触发一次真实解析，
            // 而这里正在配 DNS —— 递归解析、还会把日志卡住。
            val ip = ipLiteral(addr) ?: continue
            val literal = ip.hostAddress ?: continue
            val bits = if (ip.address.size == 4) 32 else 128
            if (runCatching { b.addRoute(literal, bits) }.isSuccess) routed++
        }
        if (s.dnsGuard) {
            EngineBridge.note(
                "[dns] 防泄漏：下发 ${dns.joinToString(",")}（来源：$source，" +
                    "$routed 条主机路由强制走隧道）" +
                    if (dropped.isEmpty()) "" else "，已剔除国内解析器 ${dropped.joinToString("/")}"
            )
        } else {
            EngineBridge.note(
                "[dns] 下发 ${dns.joinToString(",")}（来源：$source，防泄漏已关闭；" +
                    "解析器仍走隧道：$routed 条主机路由）"
            )
        }
        if (added < dns.size) {
            EngineBridge.note("[dns] 有 ${dns.size - added} 个解析器格式无效，系统将忽略它们")
        }
        return dns
    }

    /**
     * 当前**物理网络**的网卡名（wlan0 / rmnet_data0 …）；拿不到返回空串。
     *
     * 不能用 `activeNetwork`：系统 VPN 建起来之后它就是我们自己的 tun（日志里
     * 第二次连接拿到的是 `tun0`），把它交给 mihomo 当 interface-name，内核的
     * 所有出口 socket 会直接写回自己的 tun —— 表现就是「VPN 图标亮着、所有网站
     * 打不开」。所以这里遍历全部网络，**排除 VPN 传输类型**，优先 Wi-Fi、其次蜂窝。
     */
    private fun activeInterfaceName(): String = runCatching {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return@runCatching ""
        val physical = cm.allNetworks
            .mapNotNull { n ->
                val caps = cm.getNetworkCapabilities(n) ?: return@mapNotNull null
                if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return@mapNotNull null
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
                val score = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 2
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
                    else -> 0
                }
                cm.getLinkProperties(n)?.interfaceName?.takeIf { it.isNotBlank() }?.let { it to score }
            }
            .maxByOrNull { it.second }
            ?.first
        physical ?: cm.getLinkProperties(cm.activeNetwork ?: return@runCatching "")?.interfaceName.orEmpty()
    }.getOrDefault("")

    /** 只把 IP 字面量转成地址，主机名一律返回 null（避免触发一次真实解析）。 */
    private fun ipLiteral(s: String): InetAddress? {
        val v4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
        if (!v4.matches(s) && !s.contains(':')) return null
        return runCatching { InetAddress.getByName(s) }.getOrNull()
    }

    /** 私有 / 保留地址：代表「解析器就在隧道另一头的那个内网里」。 */
    private fun isPrivateIp(s: String): Boolean {
        val ip = ipLiteral(s) ?: return false
        if (ip.isSiteLocalAddress || ip.isLoopbackAddress || ip.isLinkLocalAddress) return true
        val b = ip.address
        // 100.64.0.0/10（运营商级 NAT，很多节点也用它）
        return b.size == 4 && (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 64
    }

    /**
     * 分应用：直接用 VpnService 的原生白/黑名单，等价于电脑版「分应用」三档，
     * 而且内核层生效，没有 mihomo 规则匹配的开销。
     */
    /**
     * 把自己（packageName）排除出 VPN。
     *
     * 数据面内核（mihomo / OpenVPN 包泵 / Psiphon）都跑在**本进程**里，它们的
     * 出站 socket 必须直连：不排除的话会被自己的 tun 抓走 —— mihomo 连节点变成
     * 「客户端 → tun → mihomo → tun → …」的死循环，表现就是「节点测得出延迟、
     * 一连就完全不通」（2026-11-21 真机）。
     *
     * mihomo 官方没有 Android 的 protect 钩子，`interface-name` 走
     * SO_BINDTODEVICE 在非 root 上又是 EPERM，所以 VpnService 这一条是唯一解法。
     * 分应用「仅代理所选」模式自身本来就不在 allowed 列表里，无需处理。
     */
    private fun excludeSelf(b: Builder, s: AppSettings) {
        if (s.splitMode == "proxy") return
        // **只在订阅模式（进程内 mihomo 内核）排除自身。**
        //
        // 2026-11-24 真机日志的根因就在这里：0.2.74 把 excludeSelf 一路用到了
        // WARP / Psiphon / OpenVPN 三条路径上，而那三条路径的每一条出站 socket
        // 都在创建时 protect 过了（warp/bind.go 的 protectControl、masque 的
        // ListenConfig.Control、Psiphon 的 BindToDevice），排除自身没有任何收益，
        // 却把「宿主栈 = 隧道」这个前提推翻了：
        //
        //   [tunnel] 出口验证未通过（3 轮：Get "https://1.1.1.1/cdn-cgi/trace": context deadline exceeded）
        //
        // 出口验证是「宿主栈的一次普通 HTTPS」。进程被排除后它走物理网卡直连，
        // 墙内 1.1.1.1 直连必超时 → **每个节点**（含用户钉死的固定节点）都被判成
        // 「没有真正转发流量」。同一个排除还把这两件事一起弄坏了：
        //   · 首页延迟探测（ProbeLatency）没进隧道，健康守护误判「出口不可达」；
        //   · 本地代理 / 局域网共享是「宿主栈 dial → 系统路由进 tun」，排除后
        //     变成直连（既不是节点出口，也是泄露）。
        //
        // 订阅模式必须排除：mihomo 没有 VpnService.protect 钩子，interface-name
        // 走 SO_BINDTODEVICE 在非 root 上又是 EPERM，不排除就连订阅节点的 socket
        // 都被自己的 tun 抓回去（0.2.74 的真机现场：测延迟的内核没 tun 能通，
        // 正式内核有 tun 就全死）。
        if (!s.isSubscription) {
            EngineBridge.note(
                "[vpn] 进程留在隧道内（不在排除名单里）：出口验证 / 延迟探测 / 局域网共享都靠这条路；" +
                    "隧道自己的 socket 已在创建时 protect"
            )
            return
        }
        if (packageName == null) return
        runCatching { b.addDisallowedApplication(packageName) }
            .onFailure { EngineBridge.note("[vpn] 排除自身包名失败（内核出站可能回环）：${it.message}") }
    }

    private fun applySplit(b: Builder, s: AppSettings) {
        // appRulesJson（逐应用 proxy/direct，界面 AppSplitScreen 写）优先于旧的
        // splitMode/splitApps 列表：JSON 非空时只按 JSON 走，旧列表本次不生效
        // （旧列表仍保存在设置里，JSON 清空后自动恢复旧行为）。
        //
        // Android 的语义（注意不对称，两种调用不能混用）：
        //  - direct 应用 → addDisallowedApplication：全局/绕过大陆下生效
        //    （黑名单下应用默认不在隧道里，direct 项无需调用）；
        //  - proxy 应用 → addAllowedApplication：只有黑名单模式能这样表达
        //    （全局/绕过大陆下应用默认已进隧道，proxy 项无需调用）。
        // 所以每种模式下实际只会用到其中一种调用，不会触发混用异常。
        val appRules = parseAppRulesJson(s.appRulesJson)
        if (appRules.isNotEmpty()) {
            var applied = 0
            var skipped = 0
            for ((pkg, action) in appRules) {
                if (pkg == packageName) continue
                val ok = when {
                    action == "direct" && s.rulePolicy != "blacklist" ->
                        runCatching { b.addDisallowedApplication(pkg) }.isSuccess
                    action == "proxy" && s.rulePolicy == "blacklist" ->
                        runCatching { b.addAllowedApplication(pkg) }.isSuccess
                    else -> {
                        skipped++
                        false
                    }
                }
                if (ok) applied++
            }
            if (applied == 0 && skipped == 0) {
                EngineBridge.note("[vpn] 分应用规则里没有一个有效的包名，本次按全局模式处理")
            } else {
                EngineBridge.note(
                    "[vpn] 分应用已生效：$applied 个应用（逐应用规则；" +
                        "另有 $skipped 个已在目标侧，无需调用；旧分流列表本次不生效）"
                )
            }
            return
        }

        val apps = s.splitAppList().filter { it != packageName }
        if (s.splitMode == "off" || apps.isEmpty()) return
        var applied = 0
        for (pkg in apps) {
            val ok = runCatching {
                when (s.splitMode) {
                    "proxy" -> b.addAllowedApplication(pkg)
                    "direct" -> b.addDisallowedApplication(pkg)
                }
            }.isSuccess
            if (ok) applied++
        }
        if (applied == 0) {
            // 全部包名都无效时，加白名单一个都没成功 = 变成「全部应用走 VPN」，
            // 与用户选的意图相反，必须说出来。
            EngineBridge.note("[vpn] 分应用列表里没有一个有效的包名，本次按全局模式处理")
        } else {
            EngineBridge.note("[vpn] 分应用已生效：$applied 个应用（模式 ${s.splitMode}）")
        }
    }

    /**
     * 出口看门狗：引擎判定「连续探测失败且无数据流动」后会在快照里置 needRecover，
     * 这里负责**断开 → 换端点 → 重连**。
     *
     * 为什么不放在 Go 里：tun 是 VpnService 建的，重连必须重新 establish()。
     *
     * 为什么有次数上限：链路被整体掐断时，无限重连只会耗电、刷日志，界面还一直显示
     * 「在连」—— 用户实测就是这样（39 分钟、0 B、网页打不开）。5 分钟内 3 次还不行
     * 就停手并把原因写清楚。
     */
    private fun startWatchdog() {
        watchdog?.cancel()
        watchdog = scope.launch {
            var attempts = 0
            var windowStart = System.currentTimeMillis()
            var lastRecoverAt = 0L
            while (isActive) {
                delay(WATCHDOG_TICK_MS)
                val snapshot = EngineBridge.state.value
                // 兜底：会话已经结束（idle/error）但系统 VPN 还挂着 —— 任何遗漏的
                // 失败/取消路径都不能留下「连接失败、状态栏钥匙还亮着」。
                // 5 秒内自动收掉；连接建立中的 tun 不会命中（同在主线程，状态
                // 会先变 connecting）。
                val hasTun = synchronized(tunLock) { tunPfd != null }
                if (hasTun && (snapshot.state == "idle" || snapshot.state == "error")) {
                    EngineBridge.note("[vpn] 会话已结束但系统 VPN 仍开启，自动关闭（兜底）")
                    allowTunEstablish = false
                    EngineBridge.peek()?.let { e ->
                        runCatching { e.setVPNState(false) }
                        EngineBridge.refresh(e)
                    }
                    closeTun()
                    stopForegroundCompat()
                    stopSelf()
                    continue
                }
                if (!snapshot.needRecover) continue
                // 只有「真的已连接、且没有正在进行的连接协程」才允许重连。
                // 旧代码不检查状态，Psiphon 还在建上游 / 订阅出口还在拉订阅时
                // 就会被当成「出口长时间无数据」，每 5 秒叠一轮新连接 —— 真机
                // 日志里 [subout] 与 [tunnel] Psiphon 同时跑、tun fd 被反复换，
                // 最后 fdsan SIGABRT，就是这么来的。
                if (!snapshot.isConnected || connectJob?.isActive == true) continue
                // 健康守护关掉时只记录，不自动断开重连（按流量计费/需要绝对稳定的
                // 场景，重连本身比断流更糟）。
                if (!SettingsStore.load(this@WarpVpnService).healthGuard) {
                    EngineBridge.note("[vpn] 出口异常，但「健康守护」已关闭：只记录，不自动重连")
                    continue
                }
                val now = System.currentTimeMillis()
                // 重连本身要几十秒：needRecover 是粘滞标记，不能每 5 秒又触发一轮。
                if (now - lastRecoverAt < 20_000L) continue
                if (now - windowStart > RECOVER_WINDOW_MS) {
                    windowStart = now
                    attempts = 0
                }
                if (attempts >= RECOVER_MAX) {
                    // 停止重试 = 放弃这条连接：系统 VPN 也必须一起收掉，
                    // 否则留下一个「图标亮着、一个包都不通」的假连接。
                    teardownAfterFailure(
                        "5 分钟内已自动重连 $attempts 次仍不稳定，停止自动重试" +
                            "（建议手动断开后重连，或把协议换成 AmneziaWG）"
                    )
                    break
                }
                attempts++
                lastRecoverAt = now
                EngineBridge.note("[vpn] 出口长时间无数据，自动重连（第 $attempts 次）")
                val s = SettingsStore.load(this@WarpVpnService)
                // 让上一轮立即失效：取消它的协程、禁止 Go 回调再建 tun。
                // 以前只 disconnect 不取消，旧协程还会在 600ms 后把新连接覆盖掉。
                invalidateConnect()
                EngineBridge.peek()?.let { e ->
                    // 先断开：关掉 tun，系统 VPN 会短暂消失；紧接着 establish 新的。
                    // 端点缓存由引擎在 Connect 开头清掉（不再优先试死掉的那个）。
                    e.disconnect()
                    e.setVPNState(false)
                    EngineBridge.refresh(e)
                }
                closeTun()
                delay(600)
                startConnect(
                    Intent(this@WarpVpnService, WarpVpnService::class.java).apply {
                        action = ACTION_CONNECT
                        putExtra(EXTRA_PROTO, s.proto)
                        putExtra(EXTRA_PSIPHON, s.psiphon)
                        putExtra(EXTRA_OPENVPN, s.openvpn)
                    }
                )
            }
        }
    }

    /**
     * 连接失败的收尾：断开引擎 → 关 tun（= 系统 VPN 消失）→ 停前台服务。
     *
     * 为什么必须这么做：VPN 模式（psiphon / masque / wwarp / wg / awg）的系统 VPN 是
     * 在 `connect()` **之前**建立的，而引擎只把会话状态打成 `error` —— 它碰不到
     * tun fd（fd 归 Kotlin 的 ParcelFileDescriptor）。不在这里收，用户看到的就是
     * 「连接失败，系统 VPN 却一直连着」，所有流量继续流进一个没人读的 tun。
     *
     * 与 [shutdown] 的区别：这里**不取消** connectJob（调用点就在这个协程里，
     * 取消自己会在下一个挂起点抛 CancellationException），也不写「正常退出」标记。
     */
    private fun teardownAfterFailure(reason: String) {
        EngineBridge.note("[vpn] $reason；关闭系统 VPN（失败不留残留）")
        // 失败之后一律禁止 Go 回调再 establish：这是「失败了图标还在」的最后一环。
        invalidateConnect(cancelJob = false)
        EngineBridge.peek()?.let { engine ->
            runCatching { engine.disconnect() }
            runCatching { engine.setVPNState(false) }
            EngineBridge.refresh(engine)
        }
        closeTun()
        updateNotification()
        stopForegroundCompat()
        stopSelf()
    }

    private fun shutdown() {
        // 幂等：onRevoke（系统撤销 / 起了别的 VPN）和 onDestroy 都会走到这里，
        // 真机日志里 `[app] 正常退出…` 每次都成对打两遍。重复执行本身不算错
        // （disconnect / closeTun 都幂等），但「正常退出」标记是 CrashGuard 判断
        // 上次是否正常结束的依据，重复写会掩盖真正的异常次数，也没必要。
        if (shuttingDown) return
        shuttingDown = true
        // 正常退出的标记：下次启动时 CrashGuard.markStart 靠它区分「上次是自己
        // 停的」还是「上次被崩溃/系统杀掉」。
        EngineBridge.note(CrashGuard.SHUTDOWN_MARK + "（服务停止，OpenVPN establish $tunEstablishCount 次）")
        // 先掐掉还在「等连接结果 / 测速」的那一轮，否则它会在断开之后再
        // 发起一次 connect（表现就是「点了断开又自己连上」）；同时让 Go 侧
        // 的建 tun 回调失效，避免断开之后 tun 又被建出来、VPN 图标不消失。
        invalidateConnect()
        watchdog?.cancel()
        watchdog = null
        // DNS 分流器先停：不断开它，系统 DNS 还指着 127.0.0.1 就没人响应。
        dnsSplitter?.stop()
        dnsSplitter = null
        EngineBridge.peek()?.let { engine ->
            engine.disconnect()
            engine.setVPNState(false)
            EngineBridge.refresh(engine)
        }
        // 引擎只借用 tun fd，关它是本类的责任：不关的话系统 VPN 会一直挂着。
        closeTun()
        stopForegroundCompat()
        stopSelf()
    }

    /** 用户在系统设置里撤销授权，或启用了别的 VPN：必须收干净。 */
    override fun onRevoke() {
        EngineBridge.note("[vpn] 系统撤销了 VPN 授权，正在断开")
        shutdown()
        super.onRevoke()
    }

    override fun onDestroy() {
        shutdown()
        scope.cancel()
        super.onDestroy()
    }

    // -----------------------------------------------------------------------
    // 通知
    // -----------------------------------------------------------------------

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.channel_name),
            NotificationManager.IMPORTANCE_LOW,
        )
        ch.setShowBadge(false)
        nm.createNotificationChannel(ch)
    }

    private fun startForegroundSafely(text: String) {
        ensureChannel()
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // specialUse 类型：与 manifest 的 foregroundServiceType 必须一致。
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val s = EngineBridge.state.value
        val text = when {
            s.isConnected && s.exitIp.isNotEmpty() -> "${getString(R.string.notif_connected)} · ${s.exitIp}"
            s.isConnected -> getString(R.string.notif_connected)
            s.isBusy -> getString(R.string.notif_connecting)
            else -> getString(R.string.notif_disconnected)
        }
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val disconnect = PendingIntent.getService(
            this,
            1,
            Intent(this, WarpVpnService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_vpn_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .addAction(0, getString(R.string.action_disconnect), disconnect)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }
}

// ---------------------------------------------------------------------------
// 顶层工具（本文件内共用；EngineBridge 也直接调用）
// ---------------------------------------------------------------------------

/** "1.2.3.4" → 32 位整数；非法返回 null。 */
fun ipToInt(s: String): Int? {
    val parts = s.trim().split('.')
    if (parts.size != 4) return null
    var v = 0
    for (p in parts) {
        val n = p.toIntOrNull() ?: return null
        if (n !in 0..255) return null
        v = (v shl 8) or n
    }
    return v
}

fun intToBytes(v: Int) = byteArrayOf(
    ((v ushr 24) and 0xFF).toByte(),
    ((v ushr 16) and 0xFF).toByte(),
    ((v ushr 8) and 0xFF).toByte(),
    (v and 0xFF).toByte(),
)

fun intToIp(v: Int): String =
    "${(v ushr 24) and 0xFF}.${(v ushr 16) and 0xFF}.${(v ushr 8) and 0xFF}.${v and 0xFF}"

/** "1.2.3.0/24" 或 "1.2.3.4" → (网络号, 前缀长)；非法返回 null。 */
fun ipCidrToPair(target: String): Pair<Int, Int>? {
    val t = target.trim()
    val slash = t.indexOf('/')
    return if (slash < 0) {
        ipToInt(t)?.let { it to 32 }
    } else {
        if (slash == 0) return null
        val len = t.substring(slash + 1).toIntOrNull() ?: return null
        if (len !in 0..32) return null
        ipToInt(t.substring(0, slash))?.let { it to len }
    }
}

/** 自定义规则里被丢弃的一行（供界面逐行显示，见 EngineBridge.ruleLineReport）。 */
data class DroppedRuleLine(val lineNo: Int, val raw: String, val reason: String)

/** ruleText 里解析后的一行（空行/注释不计入）。 */
data class ParsedRuleLine(
    val lineNo: Int,
    val raw: String,
    val action: String?,
    val target: String?,
    val cidr: Pair<String, Int>?,
    val dropReason: String?,
    val isDomain: Boolean,
)

/**
 * 扁平 ruleText 的解析结果：能进 TUN 路由的 IP/CIDR 行（proxy/direct），
 * 被丢弃的行与原因，以及逐行的完整解析（供 analyzeRuleText 用）。
 * 域名行永远进 dropped（TUN 层只看到 IP）。
 */
data class CustomRuleReport(
    val proxy: List<Pair<String, Int>>,
    val direct: List<Pair<String, Int>>,
    val dropped: List<DroppedRuleLine>,
    val lines: List<ParsedRuleLine>,
)

/**
 * 解析扁平 ruleText（一行一条 `动作,目标`），只做一件事：分出能用的 IP/CIDR 行
 * 与被丢弃的行。域名行不要再静默丢弃 —— 丢弃原因写在这里，界面直接显示。
 * （调用方按策略取用：全局只取 direct、黑名单只取 proxy、绕过大陆两边都取。）
 */
fun parseCustomRules(text: String): CustomRuleReport {
    val proxy = mutableListOf<Pair<String, Int>>()
    val direct = mutableListOf<Pair<String, Int>>()
    val dropped = mutableListOf<DroppedRuleLine>()
    val lines = mutableListOf<ParsedRuleLine>()
    text.lines().forEachIndexed { idx, rawLine ->
        val lineNo = idx + 1
        val line = rawLine.substringBefore('#').trim()
        if (line.isEmpty()) return@forEachIndexed
        val parts = line.split(',', limit = 2)
        if (parts.size != 2) {
            val reason = "格式不对：应为「动作,目标」，如 direct,example.com"
            dropped.add(DroppedRuleLine(lineNo, rawLine, reason))
            lines.add(ParsedRuleLine(lineNo, rawLine, null, null, null, reason, false))
            return@forEachIndexed
        }
        val action = parts[0].trim()
        if (!action.equals("proxy", ignoreCase = true) && !action.equals("direct", ignoreCase = true)) {
            val reason = "动作不是 proxy/direct"
            dropped.add(DroppedRuleLine(lineNo, rawLine, reason))
            lines.add(ParsedRuleLine(lineNo, rawLine, action, parts[1].trim(), null, reason, false))
            return@forEachIndexed
        }
        val target = parts[1].trim()
        if (target.isEmpty()) {
            val reason = "目标为空"
            dropped.add(DroppedRuleLine(lineNo, rawLine, reason))
            lines.add(ParsedRuleLine(lineNo, rawLine, action, target, null, reason, false))
            return@forEachIndexed
        }
        val parsedV4 = ipCidrToPair(target)
        val cidrPair: Pair<String, Int>? = if (parsedV4 != null) {
            intToIp(parsedV4.first) to parsedV4.second
        } else {
            // v4 不合法再试 v6（0.2.118 起）：v6 字面量进同一份 proxy/direct，
            // TUN 层 v4/v6 两边各取自己能解析的。
            normalizeV6Cidr(target)
        }
        if (cidrPair == null) {
            // 不是合法 IP/CIDR：域名行与格式错误都落在这里；域名是主要情况。
            val isDomain = looksLikeDomain(target)
            val reason = if (isDomain) {
                "域名在 VPN 模式下无法分流（系统 VPN 只看到 IP）；请改用 IP/CIDR，或切到「仅代理」/订阅模式"
            } else {
                "不是合法的 IPv4/IPv6 地址或 CIDR"
            }
            dropped.add(DroppedRuleLine(lineNo, rawLine, reason))
            lines.add(ParsedRuleLine(lineNo, rawLine, action, target, null, reason, isDomain))
            return@forEachIndexed
        }
        if (action.equals("proxy", ignoreCase = true)) proxy.add(cidrPair) else direct.add(cidrPair)
        lines.add(ParsedRuleLine(lineNo, rawLine, action, target, cidrPair, null, false))
    }
    return CustomRuleReport(proxy, direct, dropped, lines)
}

private fun looksLikeDomain(target: String): Boolean {
    val host = target.substringBefore('/')
    return host.contains('.') && host.any { it.isLetter() }
}

/** userRulesJson 里的一条规则（只取路由需要的字段）。 */
data class JsonUserRule(
    val action: String,
    val target: String,
    val source: String, // "user" | "subscription"（未知值一律按 "user" 算）
    val type: String,
)

/** 解析 userRulesJson；非法 JSON / 非法元素一律跳过（不抛错）。 */
fun parseUserRulesJson(json: String): List<JsonUserRule> {
    if (json.isBlank()) return emptyList()
    return runCatching {
        val arr = JSONArray(json)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val target = o.optString("target").trim().ifBlank { return@mapNotNull null }
            val action = o.optString("action").trim().lowercase().ifBlank { "proxy" }
            val rawSource = o.optString("source").ifBlank { "user" }
            JsonUserRule(
                action = action,
                target = target,
                source = if (rawSource == "subscription") "subscription" else "user",
                type = o.optString("type"),
            )
        }
    }.getOrDefault(emptyList())
}

/** 解析 appRulesJson → (包名, 动作)；动作只认 proxy/direct，其余元素跳过。 */
fun parseAppRulesJson(json: String): List<Pair<String, String>> {
    if (json.isBlank()) return emptyList()
    return runCatching {
        val arr = JSONArray(json)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val pkg = o.optString("pkg").ifBlank { return@mapNotNull null }
            val action = o.optString("action")
            if (action != "proxy" && action != "direct") return@mapNotNull null
            pkg to action
        }
    }.getOrDefault(emptyList())
}

/**
 * 传给引擎的规则文本（按 userRuleMode 排好序/过滤好）。
 *
 * Go 侧的规则是「先匹配到的为准」（mihomo buildClashRules 与 SOCKS RuleSet
 * 都是按文本顺序逐条匹配），所以顺序就是优先级：
 *  - "user-first"：user 来源的行在前，subscription 来源的行在后；
 *  - "subscription"：subscription 来源的行在前，user 来源的行在后；
 *  - "user-only"：只留 user 来源的行，subscription 来源的行去掉。
 * 行的归属按 (动作,目标) 与 userRulesJson 里的规则比对；比对不上的行
 * （手写文本、旧版残留）一律算 user 来源。注释/空行不进引擎文本
 * （设置里的 ruleText 原文不动，只影响传给引擎的这一份）。
 */
fun effectiveEngineRuleText(s: AppSettings, ruleText: String): String {
    val json = parseUserRulesJson(s.userRulesJson)
    if (json.isEmpty()) return ruleText
    val subKeys = json.filter { it.source == "subscription" }
        .map { "${it.action.trim().lowercase()}|${it.target.trim().lowercase()}" }.toSet()
    if (subKeys.isEmpty() && s.effectiveUserRuleMode != "user-only") return ruleText
    val subLines = mutableListOf<String>()
    val userLines = mutableListOf<String>()
    val otherLines = mutableListOf<String>()
    for (raw in ruleText.lines()) {
        val line = raw.substringBefore('#').trim()
        if (line.isEmpty()) continue
        val parts = line.split(',', limit = 2)
        if (parts.size != 2) {
            otherLines.add(raw)
            continue
        }
        val key = "${parts[0].trim().lowercase()}|${parts[1].trim().lowercase()}"
        if (key in subKeys) subLines.add(raw) else userLines.add(raw)
    }
    val ordered = when (s.effectiveUserRuleMode) {
        "user-only" -> userLines + otherLines
        "subscription" -> subLines + userLines + otherLines
        else -> userLines + subLines + otherLines // "user-first"
    }
    return ordered.joinToString("\n")
}

/** 引擎口径的规则行状态（与 ui/Rules.kt 的 RuleLineStatus 同构）。 */
enum class RuleLineStatus { OK, DROPPED, PENDING }

/** 引擎口径的规则行报告（与 ui/Rules.kt 的 RuleLineReport 同构）。 */
data class RuleLineReport(
    val lineNo: Int,
    val raw: String,
    val status: RuleLineStatus,
    val reason: String,
)

/**
 * 引擎口径的逐行报告（与 ui/Rules.kt 的 analyzeRuleLines 同构，供界面直接用
 * EngineBridge.ruleLineReport 替换本地分析；见 FIX_NOTES.md）。
 *
 * 状态只有 OK / DROPPED：bypass-cn 的 IP 行在路由修复后已是 OK，不再有
 * PENDING（PENDING 保留在枚举里作历史兼容，引擎不再返回它）。
 * 域名行在订阅/仅代理模式下是 OK（引擎面按域名匹配），在 VPN 模式下是 DROPPED。
 */
fun analyzeRuleText(
    policy: String,
    ruleText: String,
    isProxyMode: Boolean,
    isSubscription: Boolean,
    userRuleMode: String,
    userRulesJson: String,
): List<RuleLineReport> {
    val mode = when (userRuleMode) {
        "user-first", "user-only" -> userRuleMode
        else -> "subscription"
    }
    // user-only 下，订阅来源的行会被引擎文本过滤掉（见 effectiveEngineRuleText）。
    val subKeys = if (mode == "user-only") {
        parseUserRulesJson(userRulesJson)
            .filter { it.source == "subscription" }
            .map { "${it.action.trim().lowercase()}|${it.target.trim().lowercase()}" }.toSet()
    } else emptySet()
    val report = parseCustomRules(ruleText)
    return report.lines.map { line ->
        val raw = line.raw
        val no = line.lineNo
        // 域名行：TUN 层丢弃，但订阅/仅代理模式在引擎面（mihomo/SOCKS）可执行。
        if (line.isDomain) {
            if (isProxyMode || isSubscription) {
                RuleLineReport(no, raw, RuleLineStatus.OK, "订阅/代理模式可执行（按域名匹配）")
            } else if (policy == "bypass-cn") {
                RuleLineReport(no, raw, RuleLineStatus.DROPPED, "绕过大陆只看 IP 网段：域名行在 TUN 层不会生效，改用 IP/CIDR 或切全局")
            } else {
                RuleLineReport(no, raw, RuleLineStatus.DROPPED, "VPN 模式看不到域名：只有 IP/CIDR 能生效，订阅/仅代理模式才认域名")
            }
        } else if (line.dropReason != null) {
            RuleLineReport(no, raw, RuleLineStatus.DROPPED, line.dropReason)
        } else {
            val key = "${line.action.orEmpty().lowercase()}|${line.target.orEmpty().lowercase()}"
            if (key in subKeys) {
                RuleLineReport(no, raw, RuleLineStatus.DROPPED, "仅我的规则模式：订阅来源的规则已被忽略")
            } else if (isSubscription) {
                RuleLineReport(no, raw, RuleLineStatus.OK, "订阅模式执行（由订阅内核按规则匹配）")
            } else when (policy) {
                "bypass-cn" -> if (line.action.equals("proxy", ignoreCase = true)) {
                    RuleLineReport(no, raw, RuleLineStatus.OK, "绕过大陆执行：该网段强制走隧道（从大陆排除集里挖回）")
                } else {
                    RuleLineReport(no, raw, RuleLineStatus.OK, "绕过大陆执行：该网段直连（加入大陆排除集）")
                }
                "blacklist" -> if (line.action.equals("proxy", ignoreCase = true)) {
                    RuleLineReport(no, raw, RuleLineStatus.OK, "黑名单模式执行：只抓该网段")
                } else {
                    RuleLineReport(no, raw, RuleLineStatus.DROPPED, "黑名单模式只抓 proxy 网段，direct 行不生效")
                }
                else -> if (line.action.equals("direct", ignoreCase = true)) {
                    RuleLineReport(no, raw, RuleLineStatus.OK, "全局模式执行：从隧道挖掉该网段")
                } else {
                    RuleLineReport(no, raw, RuleLineStatus.DROPPED, "全局模式只执行 direct 网段，proxy 行不生效")
                }
            }
        }
    }
}
