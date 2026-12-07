package com.xiaohe.vpn

import java.io.File
import java.math.BigInteger
import java.net.Inet6Address
import java.net.InetAddress

/**
 * IPv6 CIDR 集合运算（0.2.118 起，绕过大陆的 v6 排除表）。
 *
 * 与 WarpVpnService.kt 里的 v4 版（canonicalizeCidrs / subtractCidrs /
 * complementV4 / bypassExclusions）同构，只是地址是 128 位：区间运算用
 * BigInteger。本文件零 Android 依赖，纯逻辑可用 kotlinc 离线单测。
 *
 * v6 CIDR 在代码里统一表示为 Pair<BigInteger, Int>（已掩码的网络号，前缀长）。
 */

/** "2001:db8::/32" 或 "2001:db8::1" → (网络号, 前缀长)；非法返回 null。 */
fun parseV6Cidr(target: String): Pair<BigInteger, Int>? {
    val t = target.trim()
    val slash = t.indexOf('/')
    val addrPart = if (slash < 0) t else t.substring(0, slash)
    if (!addrPart.contains(':')) return null
    if (!addrPart.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) return null
    val len = if (slash < 0) {
        128
    } else {
        if (slash == 0) return null
        val l = t.substring(slash + 1).toIntOrNull() ?: return null
        if (l !in 0..128) return null
        l
    }
    val addr = runCatching { InetAddress.getByName(addrPart) }.getOrNull() ?: return null
    if (addr !is Inet6Address) return null
    return (ipv6ToBigInt(addr) and maskV6(len)) to len
}

/** v6 CIDR → 规范压缩字面量 + 前缀长（供 parseCustomRules 存规则文本用）。 */
fun normalizeV6Cidr(target: String): Pair<String, Int>? {
    val (net, len) = parseV6Cidr(target) ?: return null
    return bigIntToIPv6String(net) to len
}

fun ipv6ToBigInt(addr: InetAddress): BigInteger = BigInteger(1, addr.address)

fun bigIntToIPv6Bytes(v: BigInteger): ByteArray {
    val raw = v.toByteArray()
    // toByteArray 带符号位：正数最高位为 1 时前面会多一个 0x00，去掉再左补零到 16 字节。
    val stripped = if (raw.size > 16 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
    if (stripped.size == 16) return stripped
    val out = ByteArray(16)
    stripped.copyInto(out, 16 - stripped.size)
    return out
}

fun bigIntToIPv6String(v: BigInteger): String =
    InetAddress.getByAddress(bigIntToIPv6Bytes(v)).hostAddress ?: v.toString(16)

/** 前缀长度对应的掩码（len=0 → 0；len=128 → 全 1；其余为高 len 位 1）。 */
fun maskV6(len: Int): BigInteger {
    if (len <= 0) return BigInteger.ZERO
    val all = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE)
    return if (len >= 128) all else all.shiftLeft(128 - len).and(all)
}

/** (net,len) → 闭区间 [start,end]；网络号先掩码，主机位不影响区间。 */
fun cidrToRangeV6(net: BigInteger, len: Int): Pair<BigInteger, BigInteger> {
    val masked = net and maskV6(len)
    val size = if (len == 0) BigInteger.ONE.shiftLeft(128) else BigInteger.ONE.shiftLeft(128 - len)
    return masked to (masked + size - BigInteger.ONE)
}

/** 合并重叠/相邻区间（输入须按起点排好序）。与 complementV6 共用。 */
fun mergeRangesV6(sorted: List<Pair<BigInteger, BigInteger>>): List<Pair<BigInteger, BigInteger>> {
    val merged = mutableListOf<Pair<BigInteger, BigInteger>>()
    for (r in sorted) {
        val last = merged.lastOrNull()
        if (last != null && r.first <= last.second + BigInteger.ONE) {
            if (r.second > last.second) merged[merged.size - 1] = last.first to r.second
        } else {
            merged.add(r)
        }
    }
    return merged
}

/** 把闭区间拆成 CIDR：每次取「起点对齐且不越过终点」的最大块。 */
fun rangeToCidrsV6(startIn: BigInteger, endIn: BigInteger): List<Pair<BigInteger, Int>> {
    val out = mutableListOf<Pair<BigInteger, Int>>()
    var start = startIn
    while (start <= endIn) {
        var alignBits = 0
        while (alignBits < 128 && !start.testBit(alignBits)) alignBits++
        var size = BigInteger.ONE.shiftLeft(alignBits)
        val remaining = endIn - start + BigInteger.ONE
        while (size > remaining) size = size.shiftRight(1)
        var prefix = 128
        var sz = size
        while (sz > BigInteger.ONE) {
            sz = sz.shiftRight(1)
            prefix--
        }
        out.add(start to prefix)
        start += size
    }
    return out
}

/** CIDR 列表 → 合并后的最简 CIDR 列表（去重、去包含、合并相邻）。 */
fun canonicalizeCidrsV6(list: List<Pair<BigInteger, Int>>): List<Pair<BigInteger, Int>> {
    if (list.isEmpty()) return emptyList()
    val merged = mergeRangesV6(list.map { (n, l) -> cidrToRangeV6(n, l) }.sortedBy { it.first })
    return merged.flatMap { (a, b) -> rangeToCidrsV6(a, b) }
}

/** 两个 CIDR 是否有重叠（一个包含另一个，或相等）。 */
fun cidrsOverlapV6(a: Pair<BigInteger, Int>, b: Pair<BigInteger, Int>): Boolean {
    val minLen = minOf(a.second, b.second)
    val mask = maskV6(minLen)
    return (a.first and mask) == (b.first and mask)
}

/**
 * 从 base 里挖掉 cut 里的每一段（与 v4 版 subtractCidrs 同构）。
 * cut 里的段完全包含 base 里的段时整段挖掉；base 包含 cut 时只挖掉那一块，
 * 剩下的兄弟段保留。
 */
fun subtractCidrsV6(
    base: List<Pair<BigInteger, Int>>,
    cut: List<Pair<BigInteger, Int>>,
): List<Pair<BigInteger, Int>> {
    var out = base
    for ((qNet0, qLen) in cut) {
        val qNet = qNet0 and maskV6(qLen)
        val next = mutableListOf<Pair<BigInteger, Int>>()
        for ((pNet0, pLen) in out) {
            val pNet = pNet0 and maskV6(pLen)
            when {
                // Q 包含 P（含相等）：整段挖掉。
                qLen <= pLen && (pNet and maskV6(qLen)) == qNet -> Unit
                // P 包含 Q：只挖掉 Q 那一块，剩下的兄弟段保留。
                pLen < qLen && (qNet and maskV6(pLen)) == pNet -> {
                    for (d in pLen until qLen) {
                        val bit = BigInteger.ONE.shiftLeft(127 - d)
                        val sib = (qNet and maskV6(d + 1)).xor(bit)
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

/** CN 段之外的部分，拆成最少的 CIDR 前缀（API < 33 没有 excludeRoute 时用）。 */
fun complementV6(cn: List<Pair<BigInteger, Int>>): List<Pair<BigInteger, Int>> {
    val merged = mergeRangesV6(cn.map { (net, len) -> cidrToRangeV6(net, len) }.sortedBy { it.first })
    val out = mutableListOf<Pair<BigInteger, Int>>()
    var cursor = BigInteger.ZERO
    val end = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE)
    for (r in merged) {
        if (r.first > cursor) out.addAll(rangeToCidrsV6(cursor, r.first - BigInteger.ONE))
        if (r.second + BigInteger.ONE > cursor) cursor = r.second + BigInteger.ONE
        if (cursor > end) return out
    }
    if (cursor <= end) out.addAll(rangeToCidrsV6(cursor, end))
    return out
}

/** CIDR 列表 → 合并后的闭区间（已排序，供成员判定用）。 */
fun v6Ranges(cidrs: List<Pair<BigInteger, Int>>): List<Pair<BigInteger, BigInteger>> {
    if (cidrs.isEmpty()) return emptyList()
    return mergeRangesV6(cidrs.map { (n, l) -> cidrToRangeV6(n, l) }.sortedBy { it.first })
}

/** 地址是否落在任一区间内（ranges 须是 v6Ranges 的输出：已排序且不重叠）。 */
fun v6Contains(ranges: List<Pair<BigInteger, BigInteger>>, addr: BigInteger): Boolean {
    var lo = 0
    var hi = ranges.size - 1
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        val r = ranges[mid]
        when {
            addr < r.first -> hi = mid - 1
            addr > r.second -> lo = mid + 1
            else -> return true
        }
    }
    return false
}

/** 读引擎落盘的大陆 IPv6 路由表（filesDir/engine/cn-cidrs-v6.txt）。 */
fun loadCNRoutesV6(filesDir: File): List<Pair<BigInteger, Int>> {
    val f = File(File(filesDir, "engine"), "cn-cidrs-v6.txt")
    if (!f.isFile) return emptyList()
    return runCatching {
        f.readLines().mapNotNull { line ->
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) return@mapNotNull null
            parseV6Cidr(t)
        }
    }.getOrDefault(emptyList())
}

/** bypass-cn 的 v6 有效排除集及其口径（供日志，与 v4 版 BypassExclusions 同构）。 */
data class BypassExclusionsV6(
    val excluded: List<Pair<BigInteger, Int>>,
    val cnCount: Int,
    val cutCount: Int,
    val directCount: Int,
)

/**
 * bypass-cn 的 v6 有效排除集 = CN表 − 用户 proxy 段 ＋ 用户 direct 段。
 * 与 v4 版 bypassExclusions 同公式；cutCount 是被用户 proxy 段碰到的 CN 条数。
 */
fun bypassExclusionsV6(
    cn: List<Pair<BigInteger, Int>>,
    proxy: List<Pair<BigInteger, Int>>,
    direct: List<Pair<BigInteger, Int>>,
): BypassExclusionsV6 {
    val kept = if (proxy.isEmpty()) cn else subtractCidrsV6(cn, proxy)
    val cutCount = if (proxy.isEmpty()) 0 else cn.count { c ->
        proxy.any { q -> cidrsOverlapV6(c, q) }
    }
    val excluded = canonicalizeCidrsV6(kept + direct)
    return BypassExclusionsV6(
        excluded = excluded,
        cnCount = cn.size,
        cutCount = cutCount,
        directCount = direct.size,
    )
}
