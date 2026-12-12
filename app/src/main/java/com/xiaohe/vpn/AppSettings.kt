package com.xiaohe.vpn

import android.content.Context

/**
 * 用户可配置项。字段与默认值对齐电脑版 `settings.go`，去掉了桌面专有的部分
 * （开机自启写注册表、系统代理、mihomo 的混合端口/API 端口、外部内核路径）。
 *
 * Android 特有的两处差异：
 *  - 「分应用」在电脑版是给 mihomo 生成规则，这里直接落到 VpnService 的
 *    addAllowedApplication / addDisallowedApplication —— 系统原生能力，更可靠。
 *  - 主题默认浅色（用户明确要求），电脑版默认也是 light。
 */
data class AppSettings(
    val proto: String = "awg",
    val psiphon: Boolean = false,
    /**
     * 连接模式：
     *  - "vpn"   全机接管：VpnService 建 tun，所有应用（或分应用名单）走隧道
     *  - "proxy" 仅代理：不建系统 VPN，只在本地开一个 SOCKS5 端口，由用户自己
     *            在浏览器/系统代理里填地址
     *
     * 为什么没有第三种「TUN 模式」：**在 Android 上 VpnService 本身就是 tun**，
     * 「VPN 模式」和「TUN 模式」是同一件事（桌面版才有 wintun 那种独立虚拟网卡）。
     * 所以这里只有两种，第三种列出来只会是骗人的开关。
     */
    val mode: String = "vpn",
    /** 本地代理端口（「仅代理」模式必开；VPN 模式下由 [localProxy] 决定）。 */
    val proxyPort: Int = 1080,
    /**
     * 允许局域网访问代理端口：监听 0.0.0.0 而不是 127.0.0.1。
     * 注意 SOCKS5 没有认证 —— 同一 Wi-Fi 下谁都能用，公共网络别开。
     */
    val proxyLan: Boolean = false,
    /**
     * VPN 模式下也开本地 SOCKS5 端口。
     *
     * 「仅代理」模式本来就必须开；这一项是给 VPN 模式用的：整机已经走隧道，
     * 但同一 Wi-Fi 下的电脑/平板想借这条隧道，就需要一个监听在局域网上的入口
     * （见「局域网共享」页）。默认关：多一个监听就多一个攻击面。
     */
    val localProxy: Boolean = false,
    /**
     * 健康守护：连接被掐断/长时间无数据时自动断开重连（Service 内的看门狗）。
     * 关掉后只写日志、不自动重连，适合按流量计费或需要绝对稳定的场景。
     */
    val healthGuard: Boolean = true,
    /** 分流策略：global（全局）/ bypass-cn（绕过大陆）/ blacklist（黑名单）。 */
    val rulePolicy: String = "global",
    /**
     * 自定义规则，一行一条 `动作,目标`：
     *   direct,example.com     该域名及其子域直连
     *   proxy,1.2.3.0/24       该网段走隧道
     * `#` 开头是注释。
     *
     * 生效面（见 WarpVpnService.applyRoutePolicy / EngineBridge.ruleLineReport）：
     *  - IP/CIDR 行在 VPN 模式也生效（全局挖 direct、黑名单抓 proxy、
     *    绕过大陆并入大陆排除集）；域名行在 VPN 模式不生效（系统 VPN 只看到 IP），
     *    只在「仅代理」模式（Go SOCKS 面）与订阅模式（mihomo 内核）执行。
     */
    val ruleText: String = "",
    /**
     * Psiphon 的落地地区："" = 自动（它自己挑），否则 ISO-3166-1 alpha-2 大写。
     *
     * 只在「Psiphon 出口」打开时有意义。切换后要**重新连接**才生效 ——
     * EgressRegion 是 tunnel-core 的启动参数，改不了运行中的会话。
     */
    val exitRegion: String = "",
    /**
     * OpenVPN 出口（VPN Gate）。与 [psiphon] 互斥：两者都是「最终出口」，
     * 同时开会各自抢系统 tun fd，引擎会直接报错。
     *
     * 数据结构对齐电脑版「住宅池」页：开关 + 出口地区（国家）+ 具体节点。
     */
    val openvpn: Boolean = false,
    /** OpenVPN 出口国家（ISO-2，"" = 自动：按延迟/可用性挑）。 */
    val openvpnCountry: String = "",
    /** 固定节点 ID（"" = 自动：该国里挑第一个可用节点）。 */
    val openvpnNodeId: String = "",
    /** 固定节点的显示名（只用于日志与界面）。 */
    val openvpnNodeLabel: String = "",
    /**
     * **顶层连接模式**（与电脑版 `conn_mode` 同构，二选一）：
     *  - "warp"：WARP / MASQUE 隧道作前置（可叠加赛风 / OpenVPN 出口）
     *  - "subscription"：Clash 订阅节点作前置（可叠加赛风 / OpenVPN 出口）
     *
     * 模式决定**前置链路**，出口（[psiphon] / [openvpn]）决定**最后一跳** ——
     * 两者是正交的两个维度，订阅模式下出口照样可用（节点作前置，出口挂在节点
     * 之上，与电脑版 connect_sub.go 完全一致）。
     */
    val connMode: String = "warp",
    /** 订阅源列表（JSON 数组，元素 {id,name,url,group,content}）。见 SubSources.kt。 */
    val subSources: String = "[]",
    /** 当前选中的订阅源 ID（界面打勾 / 显示「当前订阅」；引擎仍合并全部源）。 */
    val subActive: String = "",
    /**
     * 多选中的订阅源 ID（逗号分隔）。空 = 显示全部订阅的节点；
     * 非空 = 只显示这些订阅的节点（用户要求：选中一个显示一个，选中两个显示两个）。
     */
    val subActiveIds: String = "",
    /** true = 自动选延迟最好的节点；false = 固定用 [subSelectedNode]。 */
    val subNodeAuto: Boolean = true,
    /**
     * （已废弃，仅迁移用）旧「订阅出口」开关。新版本一律看 [connMode]：
     * 老用户若 subExit=true 且 connMode 没存过，加载时迁移成 "subscription"。
     */
    val subExit: Boolean = false,
    /** （已废弃）旧「订阅出口」的国家码，仅保留字段兼容旧设置存储。 */
    val subCountry: String = "JP",
    /** （已废弃）旧的单值订阅地址；迁移到 [subSources] 里的一条。 */
    val subCustomURL: String = "",
    /** 订阅模式里手选的节点名（[subNodeAuto]=false 时生效）。 */
    val subSelectedNode: String = "",
    /**
     * 避开中国出口（默认开，0.2.116 起）。
     *
     * 连上后拿隧道内 Cloudflare trace 的 loc 判定出口国家：落在
     * [exitBlockedCountries] 里就自动换端点重试（最多 3 次，同一出口 IP
     * 出现两次即停）；仍为回避国家时接受连接并在首页明确提示，
     * 不静默、不因此断开。
     *
     * 必须说清的期望值（见 docs/egress-country-options.md）：WARP 出口 IP
     * 来自 Cloudflare 的共享 NAT 池（104.28.x），归属地不随接入 colo 变化，
     * 换端点只是「再抽一个 NAT IP」—— 池里多数 IP 仍被定位到 CN，
     * 所以重试未必命中非 CN。需要稳定国外出口时请用 OpenVPN / Psiphon 出口。
     */
    val avoidCN: Boolean = true,
    /** 回避的出口国家（逗号分隔的 ISO-2 大写，默认 "CN"）。 */
    val exitBlockedCountries: String = "CN",
    /**
     * IPv6 开关（默认开，0.2.115 起）。
     *
     * 默认开的原因：X / Gemini 这类双栈应用优先走 IPv6；关掉时 ::/0 不进隧道，
     * v6 流量全部直连，绕过大陆下撞墙（见 FIX_NOTES.md 已定机制）。开着时
     * ::/0 整段抓进隧道（绕过大陆下 v6 无大陆表，全部走隧道）；隧道出口用
     * WARP 账号注册到的 v6 地址（见 WarpVpnService.tunIPv6Address），
     * 不是保留地址 fd00::1。用户在设置里关掉后仍按关掉的算。
     */
    val ipv6: Boolean = true,
    val mtu: Int = 1280,
    // 默认只下发 Cloudflare：223.5.5.5 之类的国内解析器会被 leak 测试判成
    // 「DNS 泄露」，而且「绕过大陆」分流会把它们排除在隧道之外（真泄露）。
    val dns: String = "1.1.1.1",
    /**
     * DNS 防泄漏开关（默认开）。
     *
     * 开启后建系统 VPN 时：
     *  1. 只下发「出口侧」解析器（服务器 push 的优先，其次用户列表里剔除国内公共
     *     解析器后的部分，最后兜底 1.1.1.1）—— 223.5.5.5 / 114.114.114.114 这类
     *     国内解析器会被 `ipleak` 之类的站点直接判定为「DNS 泄露」；
     *  2. 给每个解析器加一条 /32（/128）主机路由，保证它们在**黑名单分流**下也
     *     进隧道，而不是从物理网卡直连出去；
     *  3. 解析器地址各加一条 /32（/128）主机路由（见上条），与 IPv6 开关无关；
     *     ::/0 是否抓进 tun 由 [ipv6] 决定（见 WarpVpnService.establishTun），
     *     关掉 IPv6 时 v6 查询走物理网卡（可能泄露，但不断网；旧版 fail closed
     *     把 ::/0 硬抓进没有 v6 出口的隧道，反而让双栈应用打不开）。
     */
    val dnsGuard: Boolean = true,
    val dnsOff: Boolean = false,
    val autoConnect: Boolean = false,
    val rescan: Boolean = false,
    val timeoutSec: Int = 3,
    /** off / proxy / direct */
    val splitMode: String = "off",
    val splitApps: String = "",
    /**
     * 用户规则覆盖模式（UI 模式选择器，见 Rules.kt）：
     *  - "subscription" 订阅模式：订阅规则为准，用户规则只在订阅没有命中时补位
     *  - "user-first"   我的规则优先：用户规则先匹配，命中即走用户规则
     *  - "user-only"    仅我的规则：忽略订阅规则，只用用户规则
     * 订阅绝不能暂停用户规则：三种模式下用户规则始终参与匹配。
     * 引擎行为（匹配顺序、订阅暂停时是否保留用户规则）由 Kotlin 路由代理
     * 按 FIX_NOTES.md 里的字段说明接线；UI 只负责存值与展示。
     */
    val userRuleMode: String = "subscription",
    /**
     * 结构化用户规则（JSON 数组，元素 {id,type,target,action,groupId,source}，
     * type 见 Rules.kt 的 RuleType，action = "proxy" | "direct"，
     * source = "user" | "subscription"）。与扁平 ruleText 双写：
     * 用户在规则编辑器里保存时同时更新 ruleText，引擎仍读 ruleText。
     */
    val userRulesJson: String = "[]",
    /**
     * 路由组（JSON 数组，元素 {id,name,color,type,status}，
     * type = "proxy"|"direct"|"auto"|"other"，status = "ok"|"failed"）。
     * 空 = 用默认三组（代理 / 直连 / 其他流量）。删组时的继承关系存在这里。
     */
    val routeGroupsJson: String = "",
    /**
     * 应用分流（JSON 数组，元素 {pkg,action}，action = "proxy" | "direct"）。
     * 与 splitMode/splitApps 互补：splitApps 是旧的二选一名单，这里是
     * 每应用独立指定走/不走。空 = 沿用 splitMode/splitApps。
     */
    val appRulesJson: String = "[]",
    val theme: String = "light",
    val lang: String = "zh",
    val starred: String = "",
    val logAutoScroll: Boolean = true,
) {
    fun dnsList(): List<String> =
        dns.split(',', ';', ' ', '\n').map { it.trim() }.filter { it.isNotEmpty() }

    /** 代理模式下实际要监听的地址；端口非法时回退 1080。 */
    fun proxyListenAddr(): String {
        val port = if (proxyPort in 1..65535) proxyPort else 1080
        val host = if (proxyLan) "0.0.0.0" else "127.0.0.1"
        return "$host:$port"
    }

    val isProxyMode: Boolean get() = mode == "proxy"

    /** 出口国家是否在回避表里（大小写不敏感；国家码为空时不算回避）。 */
    fun isBlockedExitCountry(cc: String): Boolean {
        val code = cc.trim().uppercase()
        if (code.length != 2 || !code.all { it in 'A'..'Z' }) return false
        return exitBlockedCountries.split(',', ';', ' ', '\n')
            .map { it.trim().uppercase() }.contains(code)
    }

    /** 顶层模式是否为订阅模式（warp 之外的一律当 warp 处理）。 */
    val isSubscription: Boolean get() = connMode == "subscription"

    /**
     * 用户规则覆盖模式（归一化：未知值一律按 "subscription" 处理）。
     * 三档只决定匹配顺序，用户规则始终参与匹配，订阅绝不能暂停用户规则
     * （见 WarpVpnService.effectiveUserCidrs / EngineBridge.effectiveEngineRuleText）。
     */
    val effectiveUserRuleMode: String get() = when (userRuleMode) {
        "user-first", "user-only" -> userRuleMode
        else -> "subscription"
    }


    fun splitAppList(): List<String> =
        splitApps.split(',', ';', ' ', '\n').map { it.trim() }.filter { it.isNotEmpty() }

    fun starSet(): Set<String> =
        starred.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    /** 协议下拉里显示的名字。 */
    fun protoLabel(): String = when (proto) {
        "wg" -> "WireGuard"
        "awg" -> "AmneziaWG"
        else -> proto.uppercase()
    }
}

/** SharedPreferences 持久化。读写都很小，不需要额外的仓库层。 */
object SettingsStore {
    private const val FILE = "xiaohe-settings"

    fun load(ctx: Context): AppSettings {
        val p = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val d = AppSettings()
        // IPv6 默认开（0.2.115 起）：老用户存的 false 是旧默认值，一次性迁成 true
        //（标记 ipv6Migrated，之后用户在设置里关掉就按关掉的算）。新安装直接走默认值。
        if (!p.contains("ipv6Migrated")) {
            p.edit().putBoolean("ipv6Migrated", true).putBoolean("ipv6", true).apply()
        }
        // 路由分组升级（0.2.119，借鉴 Bowel）：旧默认三组的 g-proxy 已并入
        // 内置六组的「其他流量」，用户规则的 groupId 一次性改过去，免得规则
        // 在界面上找不到组。分组本身的升级在 parseRouteGroups 里做。
        if (!p.contains("routeGroupsV2Migrated")) {
            val rulesJson = p.getString("userRulesJson", "") ?: ""
            val migrated = rulesJson.replace("\"groupId\":\"g-proxy\"", "\"groupId\":\"g-other\"")
                .replace("\"groupId\": \"g-proxy\"", "\"groupId\": \"g-other\"")
            p.edit().putBoolean("routeGroupsV2Migrated", true)
                .putString("userRulesJson", migrated).apply()
        }
        return AppSettings(
            proto = p.getString("proto", d.proto) ?: d.proto,
            psiphon = p.getBoolean("psiphon", d.psiphon),
            exitRegion = p.getString("exitRegion", d.exitRegion) ?: d.exitRegion,
            openvpn = p.getBoolean("openvpn", d.openvpn),
            openvpnCountry = p.getString("openvpnCountry", d.openvpnCountry) ?: d.openvpnCountry,
            openvpnNodeId = p.getString("openvpnNodeId", d.openvpnNodeId) ?: d.openvpnNodeId,
            openvpnNodeLabel = p.getString("openvpnNodeLabel", d.openvpnNodeLabel) ?: d.openvpnNodeLabel,
            subExit = p.getBoolean("subExit", d.subExit),
            subCountry = p.getString("subCountry", d.subCountry) ?: d.subCountry,
            subCustomURL = p.getString("subCustomURL", d.subCustomURL) ?: d.subCustomURL,
            subSelectedNode = p.getString("subSelectedNode", d.subSelectedNode) ?: d.subSelectedNode,
            connMode = p.getString("connMode", "")?.ifBlank { null }
                ?: if (p.getBoolean("subExit", false)) "subscription" else "warp",
            subSources = SubSources.migrate(
                p.getString("subSources", "[]") ?: "[]",
                p.getString("subCustomURL", "") ?: "",
            ),
            subActive = p.getString("subActive", d.subActive) ?: d.subActive,
            subActiveIds = p.getString("subActiveIds", "")?.ifBlank { null }
                ?: (p.getString("subActive", "") ?: ""),
            subNodeAuto = p.getBoolean("subNodeAuto", d.subNodeAuto),
            mode = p.getString("mode", d.mode) ?: d.mode,
            proxyPort = p.getInt("proxyPort", d.proxyPort),
            proxyLan = p.getBoolean("proxyLan", d.proxyLan),
            localProxy = p.getBoolean("localProxy", d.localProxy),
            healthGuard = p.getBoolean("healthGuard", d.healthGuard),
            rulePolicy = p.getString("rulePolicy", d.rulePolicy) ?: d.rulePolicy,
            ruleText = p.getString("ruleText", d.ruleText) ?: d.ruleText,
            avoidCN = p.getBoolean("avoidCN", d.avoidCN),
            exitBlockedCountries = p.getString("exitBlockedCountries", d.exitBlockedCountries) ?: d.exitBlockedCountries,
            userRuleMode = p.getString("userRuleMode", d.userRuleMode) ?: d.userRuleMode,
            userRulesJson = p.getString("userRulesJson", d.userRulesJson) ?: d.userRulesJson,
            routeGroupsJson = p.getString("routeGroupsJson", d.routeGroupsJson) ?: d.routeGroupsJson,
            appRulesJson = p.getString("appRulesJson", d.appRulesJson) ?: d.appRulesJson,
            ipv6 = if (p.contains("ipv6Migrated")) p.getBoolean("ipv6", d.ipv6) else true,
            mtu = p.getInt("mtu", d.mtu),
            dns = p.getString("dns", d.dns) ?: d.dns,
            dnsGuard = p.getBoolean("dnsGuard", d.dnsGuard),
            dnsOff = p.getBoolean("dnsOff", d.dnsOff),
            autoConnect = p.getBoolean("autoConnect", d.autoConnect),
            rescan = p.getBoolean("rescan", d.rescan),
            timeoutSec = p.getInt("timeoutSec", d.timeoutSec),
            splitMode = p.getString("splitMode", d.splitMode) ?: d.splitMode,
            splitApps = p.getString("splitApps", d.splitApps) ?: d.splitApps,
            theme = p.getString("theme", d.theme) ?: d.theme,
            lang = p.getString("lang", d.lang) ?: d.lang,
            starred = p.getString("starred", d.starred) ?: d.starred,
            logAutoScroll = p.getBoolean("logAutoScroll", d.logAutoScroll),
        )
    }

    fun save(ctx: Context, s: AppSettings) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().apply {
            putString("proto", s.proto)
            putBoolean("psiphon", s.psiphon)
            putString("exitRegion", s.exitRegion)
            putBoolean("openvpn", s.openvpn)
            putString("openvpnCountry", s.openvpnCountry)
            putString("openvpnNodeId", s.openvpnNodeId)
            putString("openvpnNodeLabel", s.openvpnNodeLabel)
            putBoolean("subExit", s.subExit)
            putString("subCountry", s.subCountry)
            putString("subCustomURL", s.subCustomURL)
            putString("subSelectedNode", s.subSelectedNode)
            putString("connMode", s.connMode)
            putString("subSources", s.subSources)
            putString("subActive", s.subActive)
            putString("subActiveIds", s.subActiveIds)
            putBoolean("subNodeAuto", s.subNodeAuto)
            putString("mode", s.mode)
            putInt("proxyPort", s.proxyPort)
            putBoolean("proxyLan", s.proxyLan)
            putBoolean("localProxy", s.localProxy)
            putBoolean("healthGuard", s.healthGuard)
            putString("rulePolicy", s.rulePolicy)
            putString("ruleText", s.ruleText)
            putBoolean("avoidCN", s.avoidCN)
            putString("exitBlockedCountries", s.exitBlockedCountries)
            putString("userRuleMode", s.userRuleMode)
            putString("userRulesJson", s.userRulesJson)
            putString("routeGroupsJson", s.routeGroupsJson)
            putString("appRulesJson", s.appRulesJson)
            putBoolean("ipv6", s.ipv6)
            putInt("mtu", s.mtu)
            putString("dns", s.dns)
            putBoolean("dnsGuard", s.dnsGuard)
            putBoolean("dnsOff", s.dnsOff)
            putBoolean("autoConnect", s.autoConnect)
            putBoolean("rescan", s.rescan)
            putInt("timeoutSec", s.timeoutSec)
            putString("splitMode", s.splitMode)
            putString("splitApps", s.splitApps)
            putString("theme", s.theme)
            putString("lang", s.lang)
            putString("starred", s.starred)
            putBoolean("logAutoScroll", s.logAutoScroll)
        }.apply()
    }
}
