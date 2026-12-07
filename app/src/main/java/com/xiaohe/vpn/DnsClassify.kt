package com.xiaohe.vpn

import java.net.InetAddress

/**
 * DNS 分流的纯判定逻辑（0.2.118 起）。
 *
 * 两层判定（见 DnsSplitter）：
 *  1. 后缀首层：命中国内后缀/域名清单 → 直接判国内；
 *  2. 解析结果反查：不在清单里的域名先走隧道 DNS 解析，答案 IP 落在 CN 表
 *     （v4/v6）里 → 判国内并缓存，后续查询改走直连 DNS。
 *
 * 本文件只做「解析报文 + 查后缀」，不发任何网络包、不碰 Android API，
 * 纯逻辑可用 kotlinc 离线单测。
 */
object DnsClassify {

    /** 国内后缀（.cn 覆盖全部 .cn 二级域）。 */
    val DOMESTIC_SUFFIXES: Set<String> = setOf(
        "cn", "com.cn", "net.cn", "org.cn", "gov.cn", "edu.cn", "ac.cn", "mil.cn",
    )

    /**
     * 常见国内服务域名（首层启发式清单）。
     * 不在清单里不代表国外 —— 第二层反查会按解析结果再判一次。
     */
    val DOMESTIC_DOMAINS: Set<String> = setOf(
        "baidu.com", "qq.com", "weixin.qq.com", "wechat.com", "tenpay.com",
        "taobao.com", "tmall.com", "alibaba.com", "alibabacloud.com", "aliyun.com",
        "alipay.com", "antgroup.com", "jd.com", "jdl.com", "pinduoduo.com",
        "douyin.com", "bytedance.com", "toutiao.com", "ixigua.com",
        "xiaohongshu.com", "xhs.com", "bilibili.com", "biligame.com",
        "zhihu.com", "weibo.com", "sina.com", "sina.com.cn",
        "163.com", "126.com", "yeah.net", "188.com",
        "sohu.com", "ifeng.com", "youku.com", "tudou.com", "iqiyi.com",
        "v.qq.com", "mgtv.com", "kuaishou.com",
        "meituan.com", "dianping.com", "ele.me", "ctrip.com", "qunar.com", "fliggy.com",
        "12306.cn", "10086.cn", "10010.com", "189.cn",
        "huawei.com", "xiaomi.com", "mi.com", "oppo.com", "vivo.com", "lenovo.com",
        "tencent.com", "netease.com", "360.com", "360.cn", "sogou.com",
        "csdn.net", "cnblogs.com", "jianshu.com", "douyu.com", "huya.com",
        "mihoyo.com", "haier.com", "midea.com",
    )

    fun normalizeName(raw: String): String = raw.trim().trimEnd('.').lowercase()

    /** 后缀首层判定：命中国内后缀或清单域名（含子域名）→ 国内。 */
    fun isDomesticBySuffix(qname: String): Boolean {
        val name = normalizeName(qname)
        if (name.isEmpty()) return false
        for (suf in DOMESTIC_SUFFIXES) {
            if (name == suf || name.endsWith(".$suf")) return true
        }
        for (dom in DOMESTIC_DOMAINS) {
            if (name == dom || name.endsWith(".$dom")) return true
        }
        return false
    }

    data class DnsQuestion(val qname: String, val qtype: Int)

    private fun readU16(packet: ByteArray, off: Int): Int {
        if (off < 0 || off + 1 >= packet.size) return -1
        return ((packet[off].toInt() and 0xFF) shl 8) or (packet[off + 1].toInt() and 0xFF)
    }

    /**
     * 跳过一个域名：返回名字结束后的偏移。
     * 遇到压缩指针（0xC0）时名字在指针处结束（指针本身占 2 字节）。
     */
    private fun skipName(packet: ByteArray, off: Int): Int {
        var p = off
        while (true) {
            if (p >= packet.size) return -1
            val len = packet[p].toInt() and 0xFF
            if (len == 0) return p + 1
            if (len and 0xC0 == 0xC0) {
                if (p + 1 >= packet.size) return -1
                return p + 2
            }
            if (len and 0xC0 != 0) return -1
            p += 1 + len
            if (p > packet.size) return -1
        }
    }

    /**
     * 读一个域名（跟随压缩指针，最多跳 8 次防环）。
     * 返回 (域名, 名字结束后的偏移)；非法返回 null。
     */
    private fun readName(packet: ByteArray, off: Int): Pair<String, Int>? {
        val labels = mutableListOf<String>()
        var p = off
        var end = -1
        var jumps = 0
        while (true) {
            if (p >= packet.size) return null
            val len = packet[p].toInt() and 0xFF
            if (len == 0) {
                if (end < 0) end = p + 1
                break
            }
            if (len and 0xC0 == 0xC0) {
                if (p + 1 >= packet.size) return null
                if (end < 0) end = p + 2
                val ptr = ((len and 0x3F) shl 8) or (packet[p + 1].toInt() and 0xFF)
                if (++jumps > 8 || ptr >= packet.size) return null
                p = ptr
                continue
            }
            if (len and 0xC0 != 0) return null
            if (p + 1 + len > packet.size) return null
            labels.add(String(packet, p + 1, len, Charsets.US_ASCII))
            p += 1 + len
        }
        return labels.joinToString(".") to end
    }

    /** 解析 DNS 查询的第一个问题（域名 + 类型）；非法返回 null。 */
    fun parseQuestion(packet: ByteArray): DnsQuestion? {
        if (packet.size < 12) return null
        val qd = readU16(packet, 4)
        if (qd <= 0) return null
        val (name, after) = readName(packet, 12) ?: return null
        if (after + 4 > packet.size) return null
        return DnsQuestion(name, readU16(packet, after))
    }

    /**
     * 从 DNS 响应里抽出所有 A / AAAA 答案 IP（供反查判定用）。
     * 报文截断、越界、格式错一律返回已抽到的部分（空列表 = 没拿到可用答案）。
     */
    fun extractAnswerIPs(packet: ByteArray): List<InetAddress> {
        val out = mutableListOf<InetAddress>()
        if (packet.size < 12) return out
        val qd = readU16(packet, 4)
        val an = readU16(packet, 6)
        if (an <= 0) return out
        var p = 12
        repeat(qd) {
            val after = skipName(packet, p)
            if (after < 0 || after + 4 > packet.size) return out
            p = after + 4
        }
        repeat(an) {
            val afterName = skipName(packet, p)
            if (afterName < 0 || afterName + 10 > packet.size) return out
            val type = readU16(packet, afterName)
            val rdLen = readU16(packet, afterName + 8)
            val rdata = afterName + 10
            if (rdLen < 0 || rdata + rdLen > packet.size) return out
            if ((type == 1 && rdLen == 4) || (type == 28 && rdLen == 16)) {
                runCatching {
                    out.add(InetAddress.getByAddress(packet.copyOfRange(rdata, rdata + rdLen)))
                }
            }
            p = rdata + rdLen
        }
        return out
    }

    /** 响应是否被截断（TC 位）：截断时解析器会改走 TCP，本轮 UDP 分流不处理。 */
    fun isTruncated(packet: ByteArray): Boolean =
        packet.size >= 3 && (packet[2].toInt() and 0x02) != 0
}
