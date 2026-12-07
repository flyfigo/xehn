package com.xiaohe.vpn

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 本地 DNS 分流器（0.2.118 起，绕过大陆模式专用）。
 *
 * 做法：监听 127.0.0.1:53，系统 DNS 由 VpnService 下发为 127.0.0.1 后，
 * 全部查询先到这里，再按域名分流：
 *  - 国内域名 → 直连国内公共解析器（223.5.5.5 / 119.29.29.29），
 *    socket 经 VpnService.protect() 绕过 tun，快且拿到就近的 CDN 节点；
 *  - 国外域名 → 走隧道解析（1.1.1.1 / 8.8.8.8），socket 不保护，进 tun
 *    出 WARP，防泄漏逻辑不变。
 *
 * 判定两层（见 DnsClassify）：
 *  1. 后缀首层：.cn 及清单里的国内服务域名直接判国内；
 *  2. 解析结果反查：不在清单里的域名先走隧道 DNS 解析，答案 IP 落在 CN 表
 *     （v4/v6）里 → 判国内并缓存 1 小时，后续查询改走直连 DNS。
 *
 * 限制：
 *  - 只处理 UDP。UDP 响应带 TC 截断位时解析器会改走 TCP 53，本分流器不
 *   监听 TCP，极少数大响应（如 DNSSEC）会失败后由系统重试其他解析器。
 *  - 非 A/AAAA 查询（如 HTTPS/TXT）没有 IP 答案可反查，不在清单里时按
 *   国外处理（走隧道解析，答案正确，只是不走直连）。
 */
class DnsSplitter(
    private val protectSocket: (DatagramSocket) -> Boolean,
    private val isCNAddress: (InetAddress) -> Boolean,
    private val onLog: (String) -> Unit,
    private val domesticDns: List<String> = listOf("223.5.5.5", "119.29.29.29"),
    private val tunnelDns: List<String> = listOf("1.1.1.1", "8.8.8.8"),
) {
    private data class Verdict(val domestic: Boolean, val expiresAtMs: Long)

    @Volatile
    private var socket: DatagramSocket? = null
    private var receiverThread: Thread? = null
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "dns-split").apply { isDaemon = true }
    }
    private val verdictCache = ConcurrentHashMap<String, Verdict>()
    private val qTotal = AtomicInteger(0)
    private val qDomestic = AtomicInteger(0)
    private val qForeign = AtomicInteger(0)

    @Volatile
    private var protectWarned = false

    val isRunning: Boolean get() = socket?.isClosed == false

    fun start(): Boolean {
        if (isRunning) return true
        return try {
            val s = DatagramSocket(53, InetAddress.getByName("127.0.0.1"))
            s.soTimeout = 1000
            socket = s
            val t = Thread(::receiveLoop, "dns-split-recv").apply { isDaemon = true }
            receiverThread = t
            t.start()
            onLog(
                "[dns] 分流器已启动：127.0.0.1:53（国内域名直连 ${domesticDns.joinToString("/")}，" +
                    "国外域名隧道 ${tunnelDns.joinToString("/")})"
            )
            true
        } catch (e: Exception) {
            onLog("[dns] 分流器启动失败（${e.javaClass.simpleName}: ${e.message}），回退到公共解析器直发")
            false
        }
    }

    fun stop() {
        val s = socket
        socket = null
        runCatching { s?.close() }
        receiverThread?.interrupt()
        receiverThread = null
        executor.shutdown()
        runCatching { executor.awaitTermination(2, TimeUnit.SECONDS) }
        val total = qTotal.get()
        if (total > 0) {
            onLog("[dns] 分流器已停：共 $total 次查询，国内 ${qDomestic.get()} 次、国外 ${qForeign.get()} 次")
        } else {
            onLog("[dns] 分流器已停")
        }
    }

    private fun receiveLoop() {
        val buf = ByteArray(4096)
        while (isRunning) {
            val s = socket ?: break
            val pkt = DatagramPacket(buf, buf.size)
            try {
                s.receive(pkt)
            } catch (_: java.net.SocketTimeoutException) {
                continue
            } catch (_: Exception) {
                break
            }
            val data = pkt.data.copyOfRange(0, pkt.length)
            val addr = pkt.address
            val port = pkt.port
            runCatching { executor.execute { handle(data, addr, port) } }
        }
    }

    private fun handle(query: ByteArray, clientAddr: InetAddress, clientPort: Int) {
        qTotal.incrementAndGet()
        val question = DnsClassify.parseQuestion(query)
        val answer = if (question == null) {
            // 解析不出问题段：按国外处理，走隧道（fail-open 到安全侧）。
            forwardToFirst(query, tunnelDns, protect = false)
        } else {
            resolve(question, query)
        }
        if (answer != null) {
            val s = socket
            if (s != null && !s.isClosed) {
                runCatching { s.send(DatagramPacket(answer, answer.size, clientAddr, clientPort)) }
            }
        }
    }

    private fun resolve(q: DnsClassify.DnsQuestion, query: ByteArray): ByteArray? {
        val name = DnsClassify.normalizeName(q.qname)
        val cached = verdictCache[name]
        if (cached != null && System.currentTimeMillis() < cached.expiresAtMs) {
            return if (cached.domestic) {
                qDomestic.incrementAndGet()
                forwardToFirst(query, domesticDns, protect = true)
                    ?: forwardToFirst(query, tunnelDns, protect = false)
            } else {
                qForeign.incrementAndGet()
                forwardToFirst(query, tunnelDns, protect = false)
            }
        }
        if (DnsClassify.isDomesticBySuffix(name)) {
            qDomestic.incrementAndGet()
            cacheVerdict(name, true)
            return forwardToFirst(query, domesticDns, protect = true)
                ?: forwardToFirst(query, tunnelDns, protect = false)
        }
        // 第二层反查：先走隧道 DNS，答案 IP 落 CN 表即判国内（后续走直连）。
        val tunnelAnswer = forwardToFirst(query, tunnelDns, protect = false)
        if (tunnelAnswer == null) {
            // 隧道 DNS 不通：改走直连 DNS 兜底，有答案比没答案强。
            qDomestic.incrementAndGet()
            return forwardToFirst(query, domesticDns, protect = true)
        }
        val ips = DnsClassify.extractAnswerIPs(tunnelAnswer)
        if (ips.isNotEmpty() && ips.any { isCNAddress(it) }) {
            qDomestic.incrementAndGet()
            cacheVerdict(name, true)
        } else {
            qForeign.incrementAndGet()
            cacheVerdict(name, false)
        }
        return tunnelAnswer
    }

    private fun cacheVerdict(name: String, domestic: Boolean) {
        if (verdictCache.size > 2048) verdictCache.clear()
        verdictCache[name] = Verdict(domestic, System.currentTimeMillis() + 3600_000L)
    }

    /** 按顺序试上游，拿到第一个有效响应；全失败返回 null。 */
    private fun forwardToFirst(query: ByteArray, upstreams: List<String>, protect: Boolean): ByteArray? {
        for (ip in upstreams) {
            val resp = forward(query, ip, protect)
            if (resp != null) return resp
        }
        return null
    }

    private fun forward(query: ByteArray, upstreamIp: String, protect: Boolean): ByteArray? {
        var sock: DatagramSocket? = null
        return try {
            sock = DatagramSocket()
            sock.soTimeout = 3000
            if (protect) {
                val ok = runCatching { protectSocket(sock) }.getOrDefault(false)
                if (!ok && !protectWarned) {
                    protectWarned = true
                    onLog("[dns] 分流直连 socket 保护失败（本次查询仍可能走隧道，仅警告一次）")
                }
            }
            val upstream = InetAddress.getByName(upstreamIp)
            sock.send(DatagramPacket(query, query.size, upstream, 53))
            val buf = ByteArray(4096)
            val resp = DatagramPacket(buf, buf.size)
            sock.receive(resp)
            resp.data.copyOfRange(0, resp.length)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { sock?.close() }
        }
    }
}
