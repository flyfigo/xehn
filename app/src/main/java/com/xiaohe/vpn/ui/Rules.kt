package com.xiaohe.vpn.ui

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xiaohe.vpn.AppSettings
import com.xiaohe.vpn.EngineBridge
import com.xiaohe.vpn.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/* ------------------------------------------------------------------ */
/* 规则模型：严格树（规则属于服务、服务属于路由组、只有路由组有出口）。  */
/* 引擎今天只认扁平 ruleText（动作,目标 一行一条），所以结构化模型存在  */
/* AppSettings.userRulesJson / routeGroupsJson 里，保存时双写 ruleText。 */
/* ------------------------------------------------------------------ */

enum class RuleType(val id: String, val label: String) {
    AUTO("auto", "自动识别"),
    DOMAIN_SUFFIX("domain-suffix", "域名后缀"),
    DOMAIN_EXACT("domain-exact", "精确域名"),
    KEYWORD("keyword", "关键词"),
    IP_CIDR("ip-cidr", "IP/CIDR"),
    GEO("geo", "GEO"),
    GEOIP("geoip", "GEOIP"),
    PORT("port", "端口"),
    APP("app", "应用"),
}

fun ruleTypeById(id: String): RuleType =
    RuleType.entries.firstOrNull { it.id == id } ?: RuleType.AUTO

/** 一条用户规则。groupId 指所属路由组；service 由 type 派生（同 type 同组内算一个服务）。 */
data class UserRule(
    val id: String,
    val type: RuleType,
    val target: String,
    val action: String, // "proxy" | "direct"
    val groupId: String,
    val source: String = "user", // "user" | "subscription"
) {
    fun describe(): String = "${if (action == "proxy") "走代理" else "直连"} · ${type.label} $target"
}

/**
 * 路由组（借鉴 Bowel 的 route groups）：按用途分组、每组独立出口策略。
 * type: proxy | direct | block | other；strategy: fixed | fastest |
 * fallback | same | direct。引擎渲染见 Go 侧 subout/routegroups.go。
 */
data class RouteGroup(
    val id: String,
    val name: String,
    val colorHex: Long?, // null = 墨色/无主题色
    val type: String, // "proxy" | "direct" | "block" | "other"
    val status: String = "ok", // "ok" | "failed"
    val strategy: String = "fastest", // fixed | fastest | fallback | same | direct
    val fixedNode: String = "",
    val order: List<String> = emptyList(), // fallback 顺序 / 候选优先序
    val regions: List<String> = emptyList(), // 候选范围：国家代码
    val sources: List<String> = emptyList(), // 候选范围：订阅来源名
    val only: List<String> = emptyList(), // 只用这些节点
    val exclude: List<String> = emptyList(), // 排除这些节点（含 Denied 结果）
    val testSites: List<String> = emptyList(), // 第一个是主测速站
    val exitLock: Boolean = false, // 出口锁定：没节点就断，不直连泄漏
    val builtin: Boolean = false,
    val disabledRules: List<String> = emptyList(), // 被用户关掉的内置规则 target
) {
    val failed: Boolean get() = status == "failed"
    val strategyLabel: String
        get() = when {
            type == "direct" -> "直连"
            type == "block" -> "拦截"
            strategy == "fixed" -> "固定节点"
            strategy == "fallback" -> "故障转移"
            strategy == "same" -> "跟随其他"
            strategy == "direct" -> "直连"
            else -> "最快"
        }
}

data class AppRule(val pkg: String, val action: String) // action = "proxy" | "direct"

/** 内置六组（Bowel 同款顺序）：AI / 流媒体 / Dev / 直连 / 拦截 / 其他。 */
fun defaultRouteGroups(): List<RouteGroup> = listOf(
    RouteGroup(
        "g-ai", "AI", 0xFF8B5CF6, "proxy", strategy = "fastest", builtin = true,
        testSites = listOf("https://api.openai.com/v1/models", "https://api.anthropic.com/v1/models"),
        exitLock = true,
    ),
    RouteGroup(
        "g-stream", "流媒体", 0xFFEC4899, "proxy", strategy = "fastest", builtin = true,
        testSites = listOf("https://www.youtube.com/generate_204"),
    ),
    RouteGroup(
        "g-dev", "Dev", 0xFF3B82F6, "proxy", strategy = "fastest", builtin = true,
        testSites = listOf("https://github.com"),
    ),
    RouteGroup("g-direct", "直连", 0xFF14B8A6, "direct", strategy = "direct", builtin = true),
    RouteGroup("g-block", "拦截", 0xFFEF4444, "block", strategy = "direct", builtin = true),
    RouteGroup(
        "g-other", "其他流量", null, "other", strategy = "fastest", builtin = true,
        testSites = listOf("https://www.gstatic.com/generate_204"),
    ),
)

/** 内置组自带的域名规则（domain-suffix）。用户删掉的记进 disabledRules。 */
fun builtinGroupRules(groupId: String): List<UserRule> {
    val domains = when (groupId) {
        "g-ai" -> listOf(
            "openai.com", "chatgpt.com", "anthropic.com", "claude.ai",
            "gemini.google.com", "generativelanguage.googleapis.com",
            "perplexity.ai", "x.ai", "grok.com", "deepseek.com",
            "moonshot.cn", "kimi.com", "mistral.ai", "cohere.com",
            "huggingface.co", "replicate.com", "midjourney.com",
        )
        "g-stream" -> listOf(
            "youtube.com", "youtu.be", "googlevideo.com", "youtubei.googleapis.com",
            "ytimg.com", "ggpht.com", "netflix.com",
            "nflxvideo.net", "spotify.com", "disneyplus.com", "hulu.com",
            "twitch.tv", "tiktok.com", "instagram.com", "facebook.com",
            "x.com", "twitter.com", "telegram.org",
        )
        "g-dev" -> listOf(
            "github.com", "githubusercontent.com", "npmjs.org", "npmjs.com",
            "docker.com", "docker.io", "pypi.org", "pythonhosted.org",
            "golang.org", "go.dev", "rust-lang.org", "crates.io",
            "stackoverflow.com", "gitlab.com", "bitbucket.org",
        )
        else -> emptyList()
    }
    return domains.map { d ->
        UserRule(id = "builtin-$groupId-$d", type = RuleType.DOMAIN_SUFFIX, target = d, action = "proxy", groupId = groupId, source = "builtin")
    }
}

private fun jsonStringList(o: JSONObject, key: String): List<String> {
    val arr = o.optJSONArray(key) ?: return emptyList()
    return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { v -> v.isNotBlank() } }
}

fun parseRouteGroups(json: String): List<RouteGroup> {
    if (json.isBlank()) return defaultRouteGroups()
    val parsed = runCatching {
        val arr = JSONArray(json)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val rawType = o.optString("type").ifBlank { "proxy" }
            RouteGroup(
                id = o.optString("id").ifBlank { return@mapNotNull null },
                name = o.optString("name").ifBlank { "未命名" },
                colorHex = o.optLong("color", -1L).takeIf { it >= 0 },
                // 旧版 "auto" = 代理组 + 最快策略
                type = if (rawType == "auto") "proxy" else rawType,
                status = o.optString("status").ifBlank { "ok" },
                strategy = o.optString("strategy").ifBlank { if (rawType == "direct") "direct" else "fastest" },
                fixedNode = o.optString("fixedNode"),
                order = jsonStringList(o, "order"),
                regions = jsonStringList(o, "regions"),
                sources = jsonStringList(o, "sources"),
                only = jsonStringList(o, "only"),
                exclude = jsonStringList(o, "exclude"),
                testSites = jsonStringList(o, "testSites"),
                exitLock = o.optBoolean("exitLock", false),
                builtin = o.optBoolean("builtin", false),
                disabledRules = jsonStringList(o, "disabledRules"),
            )
        }
    }.getOrDefault(emptyList())
    if (parsed.isEmpty()) return defaultRouteGroups()
    // 旧版默认三组（g-proxy/g-direct/g-other 且无内置标记）→ 升级成内置六组，
    // 用户自建组保留，插在直连组之前。规则的 groupId 迁移在
    // SettingsStore.load 里一次性完成（g-proxy → g-other）。
    val isOldDefault = parsed.none { it.builtin } && parsed.any { it.id == "g-proxy" }
    if (isOldDefault) {
        val custom = parsed.filter { it.id !in setOf("g-proxy", "g-direct", "g-other") }
        val defaults = defaultRouteGroups()
        val directIdx = defaults.indexOfFirst { it.id == "g-direct" }
        return defaults.take(directIdx) + custom + defaults.drop(directIdx)
    }
    return parsed
}

fun encodeRouteGroups(groups: List<RouteGroup>): String {
    val arr = JSONArray()
    groups.forEach { g ->
        arr.put(JSONObject().apply {
            put("id", g.id)
            put("name", g.name)
            if (g.colorHex != null) put("color", g.colorHex)
            put("type", g.type)
            put("status", g.status)
            put("strategy", g.strategy)
            if (g.fixedNode.isNotBlank()) put("fixedNode", g.fixedNode)
            fun putList(key: String, v: List<String>) {
                if (v.isNotEmpty()) put(key, JSONArray(v))
            }
            putList("order", g.order)
            putList("regions", g.regions)
            putList("sources", g.sources)
            putList("only", g.only)
            putList("exclude", g.exclude)
            putList("testSites", g.testSites)
            putList("disabledRules", g.disabledRules)
            if (g.exitLock) put("exitLock", true)
            if (g.builtin) put("builtin", true)
        })
    }
    return arr.toString()
}

/**
 * 下发给引擎的分组 JSON（Go 侧 subout.RouteGroupSpec）。
 * 规则 = 内置规则（减去用户关掉的）+ 用户规则；旧 groupId 在这里兜底映射。
 */
fun buildRouteGroupsPayload(settings: AppSettings): String {
    val groups = parseRouteGroups(settings.routeGroupsJson)
    val userRules = parseUserRules(settings.userRulesJson)
    fun effectiveGroupId(rule: UserRule): String = when (rule.groupId) {
        "g-proxy" -> "g-other"
        else -> rule.groupId
    }
    val arr = JSONArray()
    groups.forEach { g ->
        val rules = JSONArray()
        builtinGroupRules(g.id)
            .filter { it.target !in g.disabledRules }
            .forEach { r -> rules.put(JSONObject().put("type", r.type.id).put("target", r.target)) }
        userRules.filter { effectiveGroupId(it) == g.id && it.source != "builtin" }
            .forEach { r ->
                val t = when (r.type) {
                    RuleType.AUTO -> "domain-suffix"
                    else -> r.type.id
                }
                rules.put(JSONObject().put("type", t).put("target", r.target))
            }
        arr.put(JSONObject().apply {
            put("id", g.id)
            put("name", g.name)
            put("kind", g.type)
            put("strategy", g.strategy)
            if (g.fixedNode.isNotBlank()) put("fixedNode", g.fixedNode)
            fun putList(key: String, v: List<String>) {
                if (v.isNotEmpty()) put(key, JSONArray(v))
            }
            putList("order", g.order)
            putList("regions", g.regions)
            putList("sources", g.sources)
            putList("only", g.only)
            putList("exclude", g.exclude)
            putList("testSites", g.testSites)
            if (g.exitLock) put("exitLock", true)
            put("rules", rules)
        })
    }
    return arr.toString()
}

fun parseUserRules(json: String): List<UserRule> {
    if (json.isBlank()) return emptyList()
    return runCatching {
        val arr = JSONArray(json)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            UserRule(
                id = o.optString("id").ifBlank { return@mapNotNull null },
                type = ruleTypeById(o.optString("type")),
                target = o.optString("target").ifBlank { return@mapNotNull null },
                action = o.optString("action").ifBlank { "proxy" },
                groupId = o.optString("groupId").ifBlank { "g-proxy" },
                source = o.optString("source").ifBlank { "user" },
            )
        }
    }.getOrDefault(emptyList())
}

fun encodeUserRules(rules: List<UserRule>): String {
    val arr = JSONArray()
    rules.forEach { r ->
        arr.put(JSONObject().apply {
            put("id", r.id)
            put("type", r.type.id)
            put("target", r.target)
            put("action", r.action)
            put("groupId", r.groupId)
            put("source", r.source)
        })
    }
    return arr.toString()
}

fun parseAppRules(json: String): List<AppRule> {
    if (json.isBlank()) return emptyList()
    return runCatching {
        val arr = JSONArray(json)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val pkg = o.optString("pkg").ifBlank { return@mapNotNull null }
            AppRule(pkg, o.optString("action").ifBlank { "proxy" })
        }
    }.getOrDefault(emptyList())
}

fun encodeAppRules(rules: List<AppRule>): String {
    val arr = JSONArray()
    rules.forEach { r ->
        arr.put(JSONObject().apply {
            put("pkg", r.pkg)
            put("action", r.action)
        })
    }
    return arr.toString()
}

/** 结构化规则落回扁平 ruleText（一行一条 动作,目标），供引擎读取。 */
fun userRuleToTextLine(rule: UserRule): String = "${rule.action},${rule.target}"

fun appendRuleToText(existing: String, action: String, target: String): String {
    val line = "$action,$target"
    val trimmed = existing.trimEnd()
    if (trimmed.lines().any { it.trim() == line }) return existing
    return if (trimmed.isEmpty()) line else "$trimmed\n$line"
}

/* ------------------------------------------------------------------ */
/* 域名行可见提示：解析层丢弃报告。                                     */
/*                                                                     */
/* FIX_NOTES.md 里目前没有路由代理的丢弃报告接口（Agent B 待接线），     */
/* 所以这里先用纯 Kotlin 按已确认的引擎行为（WarpVpnService.kt 只读）   */
/* 逐行分析 ruleText：哪些行会被丢弃及原因，绝不静默丢弃。             */
/* 引擎行为口径（applyRoutePolicy）：                                  */
/*  - bypass-cn：纯 IPv4 + 纯 IP 的 TUN 抓包，不读 ruleText；域名行在   */
/*    ipToInt 校验失败被丢弃；proxy/direct 的 IP 行待路由代理修复合并。  */
/*  - 全局：只执行 direct 的 IP/CIDR；proxy 行不生效。                 */
/*  - 黑名单：只抓 proxy 的 IP/CIDR；direct 行不生效。                  */
/*  - VPN 模式（非订阅/非仅代理）看不到域名，只有 IP/CIDR 能生效。      */
/* ------------------------------------------------------------------ */

enum class RuleLineStatus { OK, DROPPED, PENDING }

data class RuleLineReport(
    val lineNo: Int,
    val raw: String,
    val status: RuleLineStatus,
    val reason: String,
)

private fun isIpOrCidr(target: String): Boolean {
    val host = target.substringBefore('/')
    val parts = host.split('.')
    if (parts.size != 4) return false
    if (parts.any { it.toIntOrNull() == null || it.toInt() !in 0..255 }) return false
    val slash = target.indexOf('/')
    if (slash >= 0) {
        val len = target.substring(slash + 1).toIntOrNull() ?: return false
        if (len !in 0..32) return false
    }
    return true
}

/** 逐行分析 ruleText。isSubscriptionMode = 订阅模式（引擎读域名规则）。 */
fun analyzeRuleLines(ruleText: String, rulePolicy: String, isProxyMode: Boolean, isSubscription: Boolean): List<RuleLineReport> {
    val out = ArrayList<RuleLineReport>()
    ruleText.lines().forEachIndexed { idx, rawLine ->
        val line = rawLine.substringBefore('#').trim()
        if (line.isEmpty()) return@forEachIndexed
        val lineNo = idx + 1
        val parts = line.split(',', limit = 2)
        if (parts.size != 2 || (parts[0].trim() != "proxy" && parts[0].trim() != "direct")) {
            out.add(RuleLineReport(lineNo, rawLine, RuleLineStatus.DROPPED, "格式不对：应为 动作,目标，如 direct,example.com"))
            return@forEachIndexed
        }
        val action = parts[0].trim()
        val target = parts[1].trim()
        if (target.isEmpty()) {
            out.add(RuleLineReport(lineNo, rawLine, RuleLineStatus.DROPPED, "目标为空"))
            return@forEachIndexed
        }
        if (!isIpOrCidr(target)) {
            // 域名行。
            when {
                rulePolicy == "bypass-cn" -> out.add(
                    RuleLineReport(lineNo, rawLine, RuleLineStatus.DROPPED, "绕过大陆只看 IP 网段：域名行在 TUN 层不会生效，改用 IP/CIDR 或切全局"),
                )
                !isProxyMode && !isSubscription -> out.add(
                    RuleLineReport(lineNo, rawLine, RuleLineStatus.DROPPED, "VPN 模式看不到域名：只有 IP/CIDR 能生效，订阅/仅代理模式才认域名"),
                )
                else -> out.add(RuleLineReport(lineNo, rawLine, RuleLineStatus.OK, "订阅/代理模式可执行"))
            }
            return@forEachIndexed
        }
        // IP/CIDR 行。
        when (rulePolicy) {
            "bypass-cn" -> out.add(
                RuleLineReport(lineNo, rawLine, RuleLineStatus.PENDING, "绕过大陆分支目前不读自定义规则：路由代理修复合并后生效"),
            )
            "global" -> if (action == "direct") {
                out.add(RuleLineReport(lineNo, rawLine, RuleLineStatus.OK, "全局模式执行：从隧道挖掉该网段"))
            } else {
                out.add(RuleLineReport(lineNo, rawLine, RuleLineStatus.DROPPED, "全局模式只执行 direct 网段，proxy 行不生效"))
            }
            "blacklist" -> if (action == "proxy") {
                out.add(RuleLineReport(lineNo, rawLine, RuleLineStatus.OK, "黑名单模式执行：只抓该网段"))
            } else {
                out.add(RuleLineReport(lineNo, rawLine, RuleLineStatus.DROPPED, "黑名单模式只抓 proxy 网段，direct 行不生效"))
            }
            else -> out.add(RuleLineReport(lineNo, rawLine, RuleLineStatus.OK, "可执行"))
        }
    }
    return out
}

/** 冲突检测：同一目标已在别的服务/组里时返回那条规则的描述。 */
fun findRuleConflict(
    target: String,
    excludeId: String?,
    userRules: List<UserRule>,
    ruleText: String,
): String? {
    val norm = target.trim().lowercase()
    userRules.firstOrNull { it.id != excludeId && it.target.trim().lowercase() == norm }?.let {
        return "已在「${it.describe()}」里（另一条规则），保存后以先匹配到的为准"
    }
    ruleText.lines().firstOrNull { line ->
        val t = line.substringBefore('#').trim()
        t.isNotEmpty() && t.split(',', limit = 2).getOrNull(1)?.trim()?.lowercase() == norm
    }?.let {
        return "规则文本里已有同一目标「${it.trim()}」，保存后以先匹配到的为准"
    }
    return null
}

fun userRuleModeLabel(mode: String, lang: String): String = when (mode) {
    "user-first" -> tr(lang, "我的规则优先", "My rules first")
    "user-only" -> tr(lang, "仅我的规则", "My rules only")
    else -> tr(lang, "订阅模式", "Subscription")
}

/**
 * 用户规则独立覆盖层：三档模式选择器。
 * 订阅绝不能暂停用户规则 —— 三档下用户规则始终参与匹配，只是顺序不同。
 */
@Composable
fun UserRuleModeSelector(
    settings: AppSettings,
    onChange: (AppSettings) -> Unit,
) {
    val lang = settings.lang
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Text(
            tr(lang, "用户规则覆盖", "User rule overlay"),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Medium,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            tr(lang, "订阅绝不会暂停你的规则：三档只决定谁先匹配", "Subscriptions never pause your rules — this only sets who matches first"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(10.dp))
        SlidingSegmentedControl(
            options = listOf(
                "subscription" to tr(lang, "订阅模式", "Subscription"),
                "user-first" to tr(lang, "我的规则优先", "Mine first"),
                "user-only" to tr(lang, "仅我的规则", "Mine only"),
            ),
            selected = settings.userRuleMode,
            onSelect = { onChange(settings.copy(userRuleMode = it)) },
        )
        Spacer(Modifier.height(8.dp))
        Text(
            when (settings.userRuleMode) {
                "user-first" -> tr(lang, "你的规则先匹配，命中就按你的走；没命中再走订阅。", "Your rules match first; subscriptions fill the gaps.")
                "user-only" -> tr(lang, "只用你的规则，忽略订阅规则。", "Only your rules apply; subscriptions are ignored.")
                else -> tr(lang, "订阅规则为准；订阅没命中的，再由你的规则补位。", "Subscriptions win; your rules cover what they miss.")
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 规则行诊断条：每行目标（等宽字体）+ 状态 + 原因，丢弃的行标 signal 红。 */
@Composable
fun RuleLineReportRow(report: RuleLineReport) {
    val palette = bowelPalette()
    val statusText = when (report.status) {
        RuleLineStatus.OK -> "生效"
        RuleLineStatus.DROPPED -> "已丢弃"
        RuleLineStatus.PENDING -> "待修复后生效"
    }
    val statusColor = when (report.status) {
        RuleLineStatus.OK -> palette.good
        RuleLineStatus.DROPPED -> palette.signal
        RuleLineStatus.PENDING -> palette.warn
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        if (report.status != RuleLineStatus.OK) {
            Icon(
                Icons.Filled.WarningAmber,
                contentDescription = null,
                tint = statusColor,
                modifier = Modifier.size(18.dp).padding(top = 2.dp),
            )
            Spacer(Modifier.width(8.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(
                report.raw.trim(),
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                report.reason,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            statusText,
            style = MaterialTheme.typography.labelMedium,
            color = statusColor,
            maxLines = 1,
        )
    }
}

/* ------------------------------------------------------------------ */
/* 规则编辑器：一个输入框，行首类型标签（点开换类型）；应用类型时弹出  */
/* 可搜索、可多选的下拉框，分“有连接的应用”和“正在运行的应用”两节；   */
/* 输入一个没在运行的名字也能照样添加（“使用「xxx」”）。冲突检测：     */
/* 同一条规则已在别的服务里时提示冲突。下方逐行显示诊断（丢弃的行标红）。*/
/* ------------------------------------------------------------------ */

@Composable
fun RuleEditorSheet(
    settings: AppSettings,
    onChange: (AppSettings) -> Unit,
    onDismiss: () -> Unit,
    initialType: RuleType = RuleType.AUTO,
    initialTarget: String = "",
    initialAction: String = "proxy",
) {
    val ctx = LocalContext.current
    val lang = settings.lang
    val userRules = remember(settings.userRulesJson) { parseUserRules(settings.userRulesJson) }
    val groups = remember(settings.routeGroupsJson) { parseRouteGroups(settings.routeGroupsJson) }

    var type by remember { mutableStateOf(initialType) }
    var target by remember { mutableStateOf(initialTarget) }
    var action by remember { mutableStateOf(initialAction) }
    var groupId by remember { mutableStateOf(groups.firstOrNull()?.id ?: "g-proxy") }
    var showTypeMenu by remember { mutableStateOf(false) }
    var showAppPicker by remember { mutableStateOf(false) }
    var appQuery by remember { mutableStateOf("") }
    var selectedApps by remember { mutableStateOf(setOf<String>()) }
    var showGroupMenu by remember { mutableStateOf(false) }

    val installedApps = remember { loadLaunchableApps(ctx) }
    val configuredPkgs = remember(settings.splitApps, settings.appRulesJson) {
        (parsePackageList(settings.splitApps) + parseAppRules(settings.appRulesJson).map { it.pkg }).toSet()
    }
    val connectedApps = remember(installedApps, configuredPkgs) {
        installedApps.filter { it.pkg in configuredPkgs }
    }
    val runningApps = installedApps // 无 UsageStats 权限时取已安装可启动应用作“正在运行”一节的来源，见 FIX_NOTES。

    val conflict = findRuleConflict(target, null, userRules, settings.ruleText)
    val diagnostics = remember(settings.ruleText, settings.rulePolicy, settings.mode, settings.isSubscription) {
        analyzeRuleLines(settings.ruleText, settings.rulePolicy, settings.isProxyMode, settings.isSubscription)
    }
    val badCount = diagnostics.count { it.status != RuleLineStatus.OK }

    fun save() {
        val targets = if (type == RuleType.APP && selectedApps.isNotEmpty()) {
            selectedApps.toList()
        } else if (target.isNotBlank()) {
            listOf(target.trim())
        } else {
            emptyList()
        }
        if (targets.isEmpty()) {
            Toast.makeText(ctx, tr(lang, "先填目标", "Enter a target first"), Toast.LENGTH_SHORT).show()
            return
        }
        val now = System.currentTimeMillis()
        val newRules = targets.map { t ->
            UserRule(
                id = "u$now-${t.hashCode()}",
                type = type,
                target = t,
                action = action,
                groupId = groupId,
            )
        }
        val nextRules = userRules + newRules
        var nextText = settings.ruleText
        newRules.forEach { nextText = appendRuleToText(nextText, it.action, it.target) }
        val next = settings.copy(userRulesJson = encodeUserRules(nextRules), ruleText = nextText)
        onChange(next)
        EngineBridge.syncRules(ctx, next.rulePolicy, nextText)
        EngineBridge.note("[ui] 已加规则：${newRules.joinToString("；") { it.describe() }}")
        onDismiss()
    }

    MinimalBottomSheet(title = tr(lang, "新建规则", "New rule"), onDismiss = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 一个输入框，行首类型标签（点开换类型）。
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box {
                    BowelChip(text = type.label, selected = true) { showTypeMenu = true }
                    DropdownMenu(expanded = showTypeMenu, onDismissRequest = { showTypeMenu = false }) {
                        RuleType.entries.forEach { t ->
                            DropdownMenuItem(
                                text = { Text(t.label) },
                                onClick = {
                                    type = t
                                    showTypeMenu = false
                                    if (t == RuleType.APP) showAppPicker = true
                                },
                            )
                        }
                    }
                }
                Spacer(Modifier.width(8.dp))
                OutlinedTextField(
                    value = target,
                    onValueChange = { target = it },
                    modifier = Modifier.weight(1f).height(AppSizes.InputH),
                    singleLine = true,
                    placeholder = {
                        Text(
                            when (type) {
                                RuleType.APP -> tr(lang, "应用包名，如 com.example.app", "Package name")
                                RuleType.IP_CIDR -> "1.2.3.0/24"
                                RuleType.PORT -> "443"
                                else -> "example.com"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    },
                    shape = RoundedCornerShape(AppSizes.InputR),
                    colors = OutlinedTextFieldDefaults.colors(
                        unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                    ),
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                )
            }

            if (type == RuleType.APP) {
                MiniButton34(
                    text = if (showAppPicker) tr(lang, "收起应用选择", "Hide apps") else tr(lang, "选择应用…", "Pick apps…"),
                    onClick = { showAppPicker = !showAppPicker },
                )
                if (showAppPicker) {
                    AppRulePicker(
                        query = appQuery,
                        onQueryChange = { appQuery = it },
                        connectedApps = connectedApps,
                        runningApps = runningApps,
                        selected = selectedApps,
                        onToggle = { pkg ->
                            selectedApps = if (pkg in selectedApps) selectedApps - pkg else selectedApps + pkg
                        },
                        onAddFreeText = { name ->
                            selectedApps = selectedApps + name
                            target = name
                        },
                    )
                }
                if (selectedApps.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        selectedApps.forEach { pkg ->
                            BowelChip(text = pkg, selected = true) { selectedApps = selectedApps - pkg }
                        }
                    }
                }
            }

            SlidingSegmentedControl(
                options = listOf("proxy" to tr(lang, "走代理", "Proxy"), "direct" to tr(lang, "直连", "Direct")),
                selected = action,
                onSelect = { action = it },
            )

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr(lang, "归属路由组", "Route group"), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.width(8.dp))
                Box {
                    BowelChip(text = groups.firstOrNull { it.id == groupId }?.name ?: groupId, selected = true) {
                        showGroupMenu = true
                    }
                    DropdownMenu(expanded = showGroupMenu, onDismissRequest = { showGroupMenu = false }) {
                        groups.forEach { g ->
                            DropdownMenuItem(
                                text = { Text(g.name) },
                                onClick = { groupId = g.id; showGroupMenu = false },
                            )
                        }
                    }
                }
            }

            if (!conflict.isNullOrBlank() && target.isNotBlank()) {
                Surface(
                    shape = RoundedCornerShape(AppSizes.ButtonR),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "冲突：$conflict",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            PrimaryButton44(
                text = tr(lang, "保存规则", "Save rule"),
                onClick = { save() },
                modifier = Modifier.fillMaxWidth(),
            )

            if (diagnostics.isNotEmpty()) {
                Text(
                    tr(lang, "当前规则文本诊断（$badCount 行需注意）", "Rule text check ($badCount lines need attention)"),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                GroupedCard {
                    diagnostics.forEachIndexed { idx, report ->
                        RuleLineReportRow(report)
                        if (idx < diagnostics.lastIndex) RowDivider()
                    }
                }
                Text(
                    tr(lang, "丢弃的行不会静默消失：上面逐行写了原因。", "Dropped lines are never silently lost — each one lists its reason above."),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

/** 应用类型下拉框：可搜索、可多选；两节 + 自由输入添加。 */
@Composable
private fun AppRulePicker(
    query: String,
    onQueryChange: (String) -> Unit,
    connectedApps: List<InstalledApp>,
    runningApps: List<InstalledApp>,
    selected: Set<String>,
    onToggle: (String) -> Unit,
    onAddFreeText: (String) -> Unit,
) {
    val q = query.trim().lowercase()
    fun filter(apps: List<InstalledApp>) =
        if (q.isEmpty()) apps else apps.filter { it.label.lowercase().contains(q) || it.pkg.lowercase().contains(q) }
    val shownConnected = filter(connectedApps)
    val shownRunning = filter(runningApps).filter { it.pkg !in connectedApps.map { a -> a.pkg } }

    GroupedCard {
        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(AppSizes.InputH),
                singleLine = true,
                leadingIcon = { Icon(Icons.Filled.Search, null, modifier = Modifier.size(18.dp)) },
                placeholder = { Text("搜索应用名或包名") },
                shape = RoundedCornerShape(AppSizes.InputR),
                colors = OutlinedTextFieldDefaults.colors(
                    unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                ),
                textStyle = MaterialTheme.typography.bodyMedium,
            )
            if (shownConnected.isNotEmpty()) {
                GroupHeader("有连接的应用")
                shownConnected.forEach { app -> AppPickRow(app, app.pkg in selected, onToggle) }
            }
            if (shownRunning.isNotEmpty()) {
                GroupHeader("正在运行的应用")
                shownRunning.take(50).forEach { app -> AppPickRow(app, app.pkg in selected, onToggle) }
            }
            if (q.isNotEmpty() && shownConnected.isEmpty() && shownRunning.isEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { onAddFreeText(query.trim()) }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Filled.Add, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("使用「${query.trim()}」", style = MaterialTheme.typography.bodyMedium)
                }
            }
            Text(
                "暂无实时连接列表：“有连接”一节目前取已配置分流的应用；“正在运行”一节取已安装应用。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun AppPickRow(app: InstalledApp, checked: Boolean, onToggle: (String) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable { onToggle(app.pkg) }
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = { onToggle(app.pkg) })
        Spacer(Modifier.width(4.dp))
        Column(Modifier.weight(1f)) {
            Text(app.label, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                app.pkg,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (checked) {
            Icon(Icons.Filled.Check, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
        }
    }
}

/* ------------------------------------------------------------------ */
/* 路由组列表：自上而下首个命中；“其他流量”永远最后；底部 dock 固定    */
/* “调整顺序”（每行 ↑↓，立即生效）+ “＋ 新建路由组”。详情页：策略卡 +  */
/* 该组服务与规则 + “测试一个地址”。删组时问“谁来继承它”。            */
/* ------------------------------------------------------------------ */

@Composable
fun RouteGroupsScreen(
    settings: AppSettings,
    onChange: (AppSettings) -> Unit,
    onBack: () -> Unit,
) {
    val ctx = LocalContext.current
    val lang = settings.lang
    val groups = remember(settings.routeGroupsJson) { parseRouteGroups(settings.routeGroupsJson) }
    val userRules = remember(settings.userRulesJson) { parseUserRules(settings.userRulesJson) }
    var detailId by remember { mutableStateOf<String?>(null) }
    var reorderMode by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<RouteGroup?>(null) }
    var heirId by remember { mutableStateOf("g-other") }
    var newGroupOpen by remember { mutableStateOf(false) }

    androidx.activity.compose.BackHandler(enabled = detailId != null) { detailId = null }

    fun saveGroups(next: List<RouteGroup>) {
        onChange(settings.copy(routeGroupsJson = encodeRouteGroups(next)))
        EngineBridge.syncRouteGroups(ctx)
    }

    val detail = groups.firstOrNull { it.id == detailId }
    if (detail != null) {
        RouteGroupDetailScreen(
            group = detail,
            rules = builtinGroupRules(detail.id).filter { it.target !in detail.disabledRules } +
                userRules.filter { it.groupId == detail.id },
            ruleText = settings.ruleText,
            onUpdateGroup = { updated ->
                saveGroups(groups.map { if (it.id == updated.id) updated else it })
            },
            onAddRule = { target ->
                val rule = UserRule(
                    id = "r${System.currentTimeMillis()}",
                    type = RuleType.DOMAIN_SUFFIX,
                    target = target,
                    action = if (detail.type == "direct") "direct" else "proxy",
                    groupId = detail.id,
                )
                onChange(settings.copy(userRulesJson = encodeUserRules(userRules + rule)))
                EngineBridge.syncRouteGroups(ctx)
            },
            onDeleteRule = { rule ->
                if (rule.source == "builtin") {
                    saveGroups(groups.map {
                        if (it.id == detail.id) it.copy(disabledRules = it.disabledRules + rule.target) else it
                    })
                } else {
                    val next = userRules.filterNot { it.id == rule.id }
                    var nextText = settings.ruleText
                    nextText = nextText.lines().filterNot { it.trim() == userRuleToTextLine(rule) }.joinToString("\n")
                    onChange(settings.copy(userRulesJson = encodeUserRules(next), ruleText = nextText))
                    EngineBridge.syncRules(ctx, settings.rulePolicy, nextText)
                }
            },
            onDeleteGroup = { deleteTarget = detail; detailId = null },
            onBack = { detailId = null },
        )
        return
    }

    Column(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
            .statusBarsPadding().navigationBarsPadding(),
    ) {
        MinimalTopBar(title = tr(lang, "路由组", "Route groups"), backLabel = tr(lang, "返回", "Back"), onBack = onBack)
        Text(
            "从上到下匹配：第一个有规则能认出这个连接的路由组决定它走哪里",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            itemsIndexed(groups, key = { _, g -> g.id }) { idx, group ->
                val count = userRules.count { it.groupId == group.id } +
                    builtinGroupRules(group.id).count { it.target !in group.disabledRules }
                GroupedCard {
                    Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = AppSizes.RowMin)
                            .clickable { if (!reorderMode) detailId = group.id }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RouteSwatch(
                            color = group.colorHex?.let { Color(it) } ?: bowelPalette().faint,
                            failed = group.failed,
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                group.name,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                "${group.strategyLabel}${if (group.exitLock) " · 出口锁定" else ""} · $count 条规则",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                        if (reorderMode) {
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                androidx.compose.material3.IconButton(
                                    onClick = {
                                        if (idx > 0) {
                                            val next = groups.toMutableList()
                                            val moved = next.removeAt(idx)
                                            next.add(idx - 1, moved)
                                            saveGroups(next)
                                        }
                                    },
                                    modifier = Modifier.size(44.dp),
                                ) { Icon(Icons.Filled.ArrowUpward, "上移") }
                                androidx.compose.material3.IconButton(
                                    onClick = {
                                        if (idx < groups.lastIndex) {
                                            val next = groups.toMutableList()
                                            val moved = next.removeAt(idx)
                                            next.add(idx + 1, moved)
                                            saveGroups(next)
                                        }
                                    },
                                    modifier = Modifier.size(44.dp),
                                ) { Icon(Icons.Filled.ArrowDownward, "下移") }
                            }
                        } else {
                            // 延迟：引擎暂不提供每组延迟，显示 —（见 FIX_NOTES）。
                            Text(
                                "—",
                                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.width(8.dp))
                            Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
            item { Spacer(Modifier.height(8.dp)) }
        }
        // 底部 dock 固定。
        Surface(
            color = bowelPalette().card,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MiniButton34(
                    text = if (reorderMode) tr(lang, "完成排序", "Done") else tr(lang, "调整顺序", "Reorder"),
                    onClick = { reorderMode = !reorderMode },
                    modifier = Modifier.weight(1f),
                )
                PrimaryButton44(
                    text = "＋ ${tr(lang, "新建路由组", "New group")}",
                    onClick = { newGroupOpen = true },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    if (deleteTarget != null) {
        val target = deleteTarget!!
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除「${target.name}」？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("它的 ${userRules.count { it.groupId == target.id }} 条规则要交给谁？", style = MaterialTheme.typography.bodyMedium)
                    groups.filter { it.id != target.id }.forEach { heir ->
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable { heirId = heir.id }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            androidx.compose.material3.RadioButton(selected = heirId == heir.id, onClick = { heirId = heir.id })
                            Spacer(Modifier.width(8.dp))
                            Text(heir.name, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val heir = heirId.ifBlank { "g-other" }
                    val nextRules = userRules.map { if (it.groupId == target.id) it.copy(groupId = heir) else it }
                    val nextGroups = groups.filterNot { it.id == target.id }
                    onChange(
                        settings.copy(
                            userRulesJson = encodeUserRules(nextRules),
                            routeGroupsJson = encodeRouteGroups(nextGroups),
                        ),
                    )
                    EngineBridge.note("[ui] 已删除路由组「${target.name}」，规则由「${groups.firstOrNull { it.id == heir }?.name ?: heir}」继承")
                    deleteTarget = null
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("取消") }
            },
        )
    }

    if (newGroupOpen) {
        NewRouteGroupDialog(
            onDismiss = { newGroupOpen = false },
            onConfirm = { name, colorHex, type ->
                val id = "g${System.currentTimeMillis()}"
                val other = groups.lastOrNull { it.type == "other" }
                val next = if (other != null) {
                    groups.dropLast(1) + RouteGroup(id, name, colorHex, type) + other
                } else {
                    groups + RouteGroup(id, name, colorHex, type)
                }
                saveGroups(next)
                newGroupOpen = false
            },
        )
    }
}

@Composable
private fun NewRouteGroupDialog(onDismiss: () -> Unit, onConfirm: (String, Long?, String) -> Unit) {
    var name by remember { mutableStateOf("") }
    var colorIdx by remember { mutableStateOf(0) }
    var type by remember { mutableStateOf("proxy") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建路由组") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名字") },
                    singleLine = true,
                    shape = RoundedCornerShape(AppSizes.InputR),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BowelAccentPresets.forEachIndexed { idx, preset ->
                        val selected = idx == colorIdx
                        Box(
                            modifier = Modifier.size(32.dp)
                                .background(
                                    preset.color ?: bowelPalette().ink,
                                    RoundedCornerShape(8.dp),
                                )
                                .clickable { colorIdx = idx }
                                .then(
                                    if (selected) Modifier.background(
                                        Color.Transparent,
                                        RoundedCornerShape(8.dp),
                                    ) else Modifier,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (selected) {
                                Icon(Icons.Filled.Check, null, tint = Color.White, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }
                SlidingSegmentedControl(
                    options = listOf("proxy" to "代理", "direct" to "直连", "block" to "拦截"),
                    selected = type,
                    onSelect = { type = it },
                )
            }
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = {
                val preset = BowelAccentPresets[colorIdx]
                onConfirm(name.trim(), preset.color?.value?.toLong(), type)
            }) { Text("新建") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

/** 路由组详情页：出口策略 + 候选范围 + 测速站 + Denied 检测 + 规则 + 测试器。 */
@Composable
private fun RouteGroupDetailScreen(
    group: RouteGroup,
    rules: List<UserRule>,
    ruleText: String,
    onUpdateGroup: (RouteGroup) -> Unit,
    onAddRule: (String) -> Unit,
    onDeleteRule: (UserRule) -> Unit,
    onDeleteGroup: () -> Unit,
    onBack: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var testAddr by remember { mutableStateOf("") }
    var testResult by remember { mutableStateOf<String?>(null) }
    var newRule by remember { mutableStateOf("") }
    var newSite by remember { mutableStateOf("") }
    var deniedBusy by remember { mutableStateOf(false) }
    var deniedResult by remember { mutableStateOf<String?>(null) }
    var nodePickerOpen by remember { mutableStateOf(false) }
    // 订阅节点名（固定节点选择 / Denied 候选）。没拉过订阅时为空。
    val nodeNames = remember(group.id) {
        runCatching {
            val arr = JSONArray(EngineBridge.subNodeList(ctx))
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("name")?.takeIf { n -> n.isNotBlank() } }
        }.getOrDefault(emptyList())
    }
    val isProxy = group.type == "proxy" || group.type == "other"
    Column(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
            .statusBarsPadding().navigationBarsPadding(),
    ) {
        MinimalTopBar(
            title = group.name,
            backLabel = "返回",
            onBack = onBack,
            actions = {
                if (group.type != "other" && !group.builtin) {
                    androidx.compose.material3.IconButton(onClick = onDeleteGroup, modifier = Modifier.size(44.dp)) {
                        Icon(Icons.Filled.Delete, "删除路由组", tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(20.dp))
                    }
                }
            },
        )
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            GroupHeader("出口策略")
            GroupedCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RouteSwatch(color = group.colorHex?.let { Color(it) } ?: bowelPalette().faint, failed = group.failed)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(group.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                "${group.strategyLabel} · ${rules.size} 条规则${if (group.builtin) " · 内置组" else ""}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (isProxy) {
                        SlidingSegmentedControl(
                            options = listOf(
                                "fastest" to "最快",
                                "fixed" to "固定",
                                "fallback" to "故障转移",
                                "same" to "跟随其他",
                                "direct" to "直连",
                            ),
                            selected = group.strategy,
                            onSelect = { onUpdateGroup(group.copy(strategy = it)) },
                        )
                        Text(
                            when (group.strategy) {
                                "fixed" -> "只走选定的节点，死了就断，不偷偷换。"
                                "fallback" -> "按候选顺序用第一个能通的（测速站探活）。"
                                "same" -> "跟「其他流量」走同一个出口。"
                                "direct" -> "这组流量不走代理，直接出网。"
                                else -> "按本组主测速站延迟自动选最快的节点。"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (group.strategy == "fixed") {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("固定节点", style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        group.fixedNode.ifBlank { "未选（连接时用候选第一个）" },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                MiniButton34(text = "选择", onClick = { nodePickerOpen = true })
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("出口锁定", style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    "没有可用节点时断开，绝不直连泄漏",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = group.exitLock,
                                onCheckedChange = { onUpdateGroup(group.copy(exitLock = it)) },
                            )
                        }
                    } else {
                        Text(
                            if (group.type == "direct") "这组流量直连（中国域名/IP 默认在本组）。" else "命中这组的连接直接拒绝。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (isProxy && group.strategy != "direct" && group.strategy != "same") {
                GroupHeader("候选范围（地区）")
                GroupedCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            if (group.regions.isEmpty()) "不限地区，全部节点参与" else "只用这些地区的节点：${group.regions.joinToString("、")}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val common = listOf("JP" to "日本", "HK" to "香港", "TW" to "台湾", "SG" to "新加坡", "KR" to "韩国", "US" to "美国", "GB" to "英国", "DE" to "德国")
                        common.chunked(4).forEach { row ->
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                row.forEach { (cc, label) ->
                                    val selected = cc in group.regions
                                    Box(
                                        modifier = Modifier.weight(1f)
                                            .background(
                                                if (selected) MaterialTheme.colorScheme.primary else bowelPalette().card,
                                                RoundedCornerShape(10.dp),
                                            )
                                            .clickable {
                                                val next = if (selected) group.regions - cc else group.regions + cc
                                                onUpdateGroup(group.copy(regions = next))
                                            }
                                            .padding(vertical = 10.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            label,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                                        )
                                    }
                                }
                            }
                        }
                        if (group.exclude.isNotEmpty()) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "已排除 ${group.exclude.size} 个节点（含 Denied 检测结果）",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                MiniButton34(text = "清除排除", onClick = { onUpdateGroup(group.copy(exclude = emptyList())) })
                            }
                        }
                    }
                }
                GroupHeader("测速站")
                GroupedCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        val sites = group.testSites.ifEmpty { listOf("https://www.gstatic.com/generate_204") }
                        sites.forEachIndexed { idx, site ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(site, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (idx == 0) {
                                        Text("主测速站（选节点按它测）", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                if (group.testSites.isNotEmpty()) {
                                    androidx.compose.material3.IconButton(
                                        onClick = { onUpdateGroup(group.copy(testSites = group.testSites - site)) },
                                        modifier = Modifier.size(44.dp),
                                    ) {
                                        Icon(Icons.Filled.Delete, "删除测速站", tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = newSite,
                                onValueChange = { newSite = it },
                                modifier = Modifier.weight(1f).height(AppSizes.InputH),
                                singleLine = true,
                                placeholder = { Text("https://…") },
                                shape = RoundedCornerShape(AppSizes.InputR),
                                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                            )
                            MiniButton34(
                                text = "添加",
                                onClick = {
                                    val v = newSite.trim()
                                    if (v.startsWith("http")) {
                                        onUpdateGroup(group.copy(testSites = group.testSites + v))
                                        newSite = ""
                                    }
                                },
                            )
                        }
                        PrimaryButton44(
                            text = if (deniedBusy) "检测中…" else "检测 Denied（403 出口）",
                            onClick = {
                                if (deniedBusy) return@PrimaryButton44
                                deniedBusy = true
                                deniedResult = null
                                val url = sites.first()
                                scope.launch {
                                    val r = withContext(Dispatchers.IO) {
                                        EngineBridge.probeSubDenied(ctx, url, nodeNames.take(30))
                                    }
                                    deniedBusy = false
                                    val o = runCatching { JSONObject(r) }.getOrNull()
                                    if (o == null || !o.optBoolean("ok")) {
                                        deniedResult = "检测失败：${o?.optString("error") ?: "引擎无响应"}"
                                    } else {
                                        val results = o.optJSONArray("results")
                                        val denied = mutableListOf<String>()
                                        var total = 0
                                        if (results != null) {
                                            for (i in 0 until results.length()) {
                                                val item = results.optJSONObject(i) ?: continue
                                                total++
                                                if (item.optBoolean("denied")) denied += item.optString("name")
                                            }
                                        }
                                        if (denied.isNotEmpty()) {
                                            onUpdateGroup(group.copy(exclude = (group.exclude + denied).distinct()))
                                        }
                                        deniedResult = "测了 $total 个候选，${denied.size} 个被拒（403）" +
                                            if (denied.isNotEmpty()) "，已加入本组排除名单，重连生效" else ""
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            "逐个节点请求主测速站，403 说明这个出口被服务商拒（如 AI 服务不支持该地区）。需断开连接后检测。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (deniedResult != null) {
                            Text(deniedResult!!, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
            GroupHeader("服务与规则")
            GroupedCard {
                Column {
                    if (rules.isEmpty()) {
                        Text("暂无规则", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(16.dp))
                    }
                    rules.forEachIndexed { idx, rule ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BowelChip(text = if (rule.source == "builtin") "内置" else rule.type.label)
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(rule.target, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(rule.describe(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            androidx.compose.material3.IconButton(onClick = { onDeleteRule(rule) }, modifier = Modifier.size(44.dp)) {
                                Icon(Icons.Filled.Delete, "删除规则", tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                            }
                        }
                        if (idx < rules.lastIndex) RowDivider()
                    }
                    if (group.type != "other") {
                        RowDivider()
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedTextField(
                                value = newRule,
                                onValueChange = { newRule = it },
                                modifier = Modifier.weight(1f).height(AppSizes.InputH),
                                singleLine = true,
                                placeholder = { Text("域名后缀，如 example.com") },
                                shape = RoundedCornerShape(AppSizes.InputR),
                                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                            )
                            MiniButton34(
                                text = "添加",
                                onClick = {
                                    val v = newRule.trim().lowercase().removePrefix("*.")
                                    if (v.contains(".")) {
                                        onAddRule(v)
                                        newRule = ""
                                    }
                                },
                            )
                        }
                    }
                }
            }
            GroupHeader("测试一个地址")
            GroupedCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = testAddr,
                        onValueChange = { testAddr = it },
                        modifier = Modifier.fillMaxWidth().height(AppSizes.InputH),
                        singleLine = true,
                        placeholder = { Text("如 api.openai.com") },
                        shape = RoundedCornerShape(AppSizes.InputR),
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                        colors = OutlinedTextFieldDefaults.colors(
                            unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                        ),
                    )
                    PrimaryButton44(
                        text = "测试",
                        onClick = {
                            val hit = matchRule(testAddr.trim(), rules)
                            testResult = if (hit != null) "命中「${hit.describe()}」，走「${group.name}」" else "本组没有规则认出它，按组外顺序继续匹配"
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (testResult != null) {
                        Text(testResult!!, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
    if (nodePickerOpen) {
        AlertDialog(
            onDismissRequest = { nodePickerOpen = false },
            title = { Text("选择固定节点") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (nodeNames.isEmpty()) {
                        Text("还没有订阅节点列表，先去订阅页拉一次订阅。", style = MaterialTheme.typography.bodyMedium)
                    }
                    nodeNames.forEach { name ->
                        Row(
                            modifier = Modifier.fillMaxWidth().clickable {
                                onUpdateGroup(group.copy(fixedNode = name))
                                nodePickerOpen = false
                            }.padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            androidx.compose.material3.RadioButton(
                                selected = group.fixedNode == name,
                                onClick = {
                                    onUpdateGroup(group.copy(fixedNode = name))
                                    nodePickerOpen = false
                                },
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { nodePickerOpen = false }) { Text("关闭") }
            },
        )
    }
}

/** 本地自上而下首个命中（与规则文本同一口径的近似匹配，供测试器预览）。 */
fun matchRule(addr: String, rules: List<UserRule>): UserRule? {
    val a = addr.trim().lowercase()
    if (a.isEmpty()) return null
    for (rule in rules) {
        val t = rule.target.trim().lowercase()
        val hit = when (rule.type) {
            RuleType.DOMAIN_EXACT -> a == t
            RuleType.DOMAIN_SUFFIX -> a == t || a.endsWith(".$t")
            RuleType.KEYWORD -> a.contains(t)
            RuleType.IP_CIDR -> a == t || (t.contains('/') && cidrContains(t, a))
            RuleType.AUTO -> a == t || a.endsWith(".$t") || a.contains(t)
            else -> a == t
        }
        if (hit) return rule
    }
    return null
}

private fun cidrContains(cidr: String, ip: String): Boolean {
    return runCatching {
        val (net, lenStr) = cidr.split('/', limit = 2)
        val len = lenStr.toInt()
        fun toInt(s: String): Int {
            val p = s.split('.')
            var v = 0
            p.forEach { v = (v shl 8) or (it.toInt() and 0xFF) }
            return v
        }
        val mask = if (len == 0) 0 else (-1 shl (32 - len))
        (toInt(net) and mask) == (toInt(ip) and mask)
    }.getOrDefault(false)
}

/* ------------------------------------------------------------------ */
/* 全局规则中心：一级入口“我的规则”总览 + 全局新建 + 测试器结果可直接建规则。 */
/* ------------------------------------------------------------------ */

@Composable
fun RuleCenterScreen(
    settings: AppSettings,
    onChange: (AppSettings) -> Unit,
    onBack: () -> Unit,
) {
    val ctx = LocalContext.current
    val lang = settings.lang
    val userRules = remember(settings.userRulesJson) { parseUserRules(settings.userRulesJson) }
    val groups = remember(settings.routeGroupsJson) { parseRouteGroups(settings.routeGroupsJson) }
    val diagnostics = remember(settings.ruleText, settings.rulePolicy, settings.mode, settings.isSubscription) {
        analyzeRuleLines(settings.ruleText, settings.rulePolicy, settings.isProxyMode, settings.isSubscription)
    }
    var editorOpen by remember { mutableStateOf(false) }
    var editorType by remember { mutableStateOf(RuleType.AUTO) }
    var editorTarget by remember { mutableStateOf("") }
    var testAddr by remember { mutableStateOf("") }
    var testResult by remember { mutableStateOf<Pair<UserRule?, String>?>(null) }

    Column(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
            .statusBarsPadding().navigationBarsPadding(),
    ) {
        MinimalTopBar(
            title = tr(lang, "我的规则", "My rules"),
            backLabel = tr(lang, "返回", "Back"),
            onBack = onBack,
            actions = {
                androidx.compose.material3.IconButton(onClick = { editorOpen = true }, modifier = Modifier.size(44.dp)) {
                    Icon(Icons.Filled.Add, "新建规则", tint = MaterialTheme.colorScheme.primary)
                }
            },
        )
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            UserRuleModeSelector(settings = settings, onChange = onChange)

            GroupHeader("总览")
            GroupedCard {
                ValueSettingRow("我的规则", "${userRules.size} 条")
                RowDivider()
                ValueSettingRow("路由组", groups.joinToString("、") { it.name })
                RowDivider()
                val dropped = diagnostics.count { it.status == RuleLineStatus.DROPPED }
                ValueSettingRow(
                    "规则文本诊断",
                    if (diagnostics.isEmpty()) "暂无规则" else "$dropped 行已丢弃",
                    valueColor = if (dropped > 0) MaterialTheme.colorScheme.error else null,
                )
            }

            GroupHeader("测试器")
            GroupedCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("输入一个地址，看它会走哪条规则（按当前规则自上而下首个命中）。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(
                        value = testAddr,
                        onValueChange = { testAddr = it },
                        modifier = Modifier.fillMaxWidth().height(AppSizes.InputH),
                        singleLine = true,
                        placeholder = { Text("如 api.openai.com") },
                        shape = RoundedCornerShape(AppSizes.InputR),
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                        colors = OutlinedTextFieldDefaults.colors(
                            unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                        ),
                    )
                    PrimaryButton44(
                        text = "测试",
                        onClick = {
                            val hit = matchRule(testAddr.trim(), userRules)
                            val msg = if (hit != null) {
                                "命中「${hit.describe()}」"
                            } else {
                                "没有规则命中，按当前策略（${settings.rulePolicy}）走"
                            }
                            testResult = hit to msg
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    testResult?.let { (hit, msg) ->
                        Text(msg, style = MaterialTheme.typography.bodyMedium)
                        if (hit == null && testAddr.isNotBlank()) {
                            MiniButton34(
                                text = "按这个地址建规则",
                                onClick = {
                                    editorType = RuleType.DOMAIN_SUFFIX
                                    editorTarget = testAddr.trim()
                                    editorOpen = true
                                },
                            )
                        }
                    }
                }
            }

            GroupHeader("规则（自上而下首个命中）")
            if (userRules.isEmpty()) {
                GroupedCard {
                    Text("暂无规则，点右上角 ＋ 新建。", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(16.dp))
                }
            } else {
                GroupedCard {
                    userRules.forEachIndexed { idx, rule ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BowelChip(text = rule.type.label)
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(rule.target, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${rule.describe()} · ${groups.firstOrNull { it.id == rule.groupId }?.name ?: rule.groupId}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            androidx.compose.material3.IconButton(
                                onClick = {
                                    val next = userRules.filterNot { it.id == rule.id }
                                    var nextText = settings.ruleText
                                    nextText = nextText.lines().filterNot { it.trim() == userRuleToTextLine(rule) }.joinToString("\n")
                                    val updated = settings.copy(userRulesJson = encodeUserRules(next), ruleText = nextText)
                                    onChange(updated)
                                    EngineBridge.syncRules(ctx, updated.rulePolicy, nextText)
                                },
                                modifier = Modifier.size(44.dp),
                            ) {
                                Icon(Icons.Filled.Delete, "删除规则", tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                            }
                        }
                        if (idx < userRules.lastIndex) RowDivider()
                    }
                }
            }

            if (diagnostics.isNotEmpty()) {
                GroupHeader("规则文本逐行诊断")
                GroupedCard {
                    diagnostics.forEachIndexed { idx, report ->
                        RuleLineReportRow(report)
                        if (idx < diagnostics.lastIndex) RowDivider()
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
        }
    }

    if (editorOpen) {
        RuleEditorSheet(
            settings = settings,
            onChange = onChange,
            onDismiss = { editorOpen = false; editorTarget = "" },
            initialType = editorType,
            initialTarget = editorTarget,
        )
    }
}

/* ------------------------------------------------------------------ */
/* 应用分流独立页：每应用独立指定走代理 / 直连。                        */
/* ------------------------------------------------------------------ */

@Composable
fun AppSplitScreen(
    settings: AppSettings,
    onChange: (AppSettings) -> Unit,
    onBack: () -> Unit,
) {
    val ctx = LocalContext.current
    val lang = settings.lang
    val installedApps = remember { loadLaunchableApps(ctx) }
    val appRules = remember(settings.appRulesJson) { parseAppRules(settings.appRulesJson) }
    val ruleByPkg = remember(appRules) { appRules.associateBy { it.pkg } }
    var query by remember { mutableStateOf("") }

    val shown = remember(installedApps, query, ruleByPkg) {
        val q = query.trim().lowercase()
        val list = if (q.isEmpty()) installedApps else installedApps.filter {
            it.label.lowercase().contains(q) || it.pkg.lowercase().contains(q)
        }
        // 已配置的应用排前面。
        list.sortedWith(compareBy({ it.pkg !in ruleByPkg }, { it.label.lowercase() }))
    }

    fun cycle(pkg: String) {
        val current = ruleByPkg[pkg]?.action
        val next = when (current) {
            null -> "proxy"
            "proxy" -> "direct"
            else -> null
        }
        val updated = if (next == null) {
            appRules.filterNot { it.pkg == pkg }
        } else {
            appRules.filterNot { it.pkg == pkg } + AppRule(pkg, next)
        }
        onChange(settings.copy(appRulesJson = encodeAppRules(updated)))
        EngineBridge.note(
            "[ui] 应用分流：$pkg → ${when (next) { "proxy" -> "走代理"; "direct" -> "直连"; else -> "未设置" }}",
        )
    }

    Column(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
            .statusBarsPadding().navigationBarsPadding(),
    ) {
        MinimalTopBar(title = tr(lang, "应用分流", "App split"), backLabel = tr(lang, "返回", "Back"), onBack = onBack)
        Text(
            "每个应用独立指定走代理还是直连；点一下切换。未设置的应用跟随分流策略。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(AppSizes.InputH),
            singleLine = true,
            leadingIcon = { Icon(Icons.Filled.Search, null, modifier = Modifier.size(18.dp)) },
            placeholder = { Text("搜索应用名或包名") },
            shape = RoundedCornerShape(AppSizes.InputR),
            colors = OutlinedTextFieldDefaults.colors(
                unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                focusedBorderColor = MaterialTheme.colorScheme.primary,
            ),
            textStyle = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.height(8.dp))
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f).padding(horizontal = 16.dp),
        ) {
            items(shown, key = { it.pkg }) { app ->
                val action = ruleByPkg[app.pkg]?.action
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = AppSizes.RowMin)
                        .clickable { cycle(app.pkg) }
                        .padding(horizontal = 4.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(app.label, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            app.pkg,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    BowelChip(
                        text = when (action) {
                            "proxy" -> "走代理"
                            "direct" -> "直连"
                            else -> "未设置"
                        },
                        selected = action != null,
                    ) { cycle(app.pkg) }
                }
                RowDivider()
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}

/* ------------------------------------------------------------------ */
/* “让它走…”：从连接现场建规则，五段式菜单。                            */
/* 改完规则弹 toast：“X 改走「Y」；断开了 N 条旧连接，重连后就按新规则走”。 */
/* N 目前是本地活动列表里匹配该目标的行数（见 FIX_NOTES）；待路由代理    */
/* 提供真实断开数后改用返回值。                                         */
/* ------------------------------------------------------------------ */

@Composable
fun LetItGoSheet(
    domain: String,
    appLabel: String,
    appPkg: String,
    existingRule: UserRule?,
    settings: AppSettings,
    onChange: (AppSettings) -> Unit,
    oldConnectionCount: Int,
    onOpenRules: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val lang = settings.lang
    var action by remember { mutableStateOf("proxy") }
    var exactOpen by remember { mutableStateOf(false) }
    var appOpen by remember { mutableStateOf(false) }

    fun rootDomain(host: String): String {
        val parts = host.trim().lowercase().split('.')
        return if (parts.size >= 2) parts.takeLast(2).joinToString(".") else host.trim()
    }

    fun applyRule(type: RuleType, target: String, act: String) {
        val groups = parseRouteGroups(settings.routeGroupsJson)
        val groupId = groups.firstOrNull { it.type == if (act == "proxy") "proxy" else "direct" }?.id
            ?: groups.firstOrNull()?.id ?: "g-proxy"
        val rule = UserRule(
            id = "u${System.currentTimeMillis()}",
            type = type,
            target = target,
            action = act,
            groupId = groupId,
        )
        val nextRules = parseUserRules(settings.userRulesJson) + rule
        val nextText = appendRuleToText(settings.ruleText, act, target)
        val next = settings.copy(userRulesJson = encodeUserRules(nextRules), ruleText = nextText)
        onChange(next)
        EngineBridge.syncRules(ctx, next.rulePolicy, nextText)
        val dest = if (act == "proxy") "代理" else "直连"
        Toast.makeText(
            ctx,
            "$target 改走「$dest」；断开了 $oldConnectionCount 条旧连接，重连后就按新规则走",
            Toast.LENGTH_LONG,
        ).show()
        EngineBridge.note("[ui] 让它走：$target → $dest（${type.label}）")
        onDismiss()
    }

    val root = rootDomain(domain)
    MinimalBottomSheet(title = tr(lang, "让它走…", "Route this…"), onDismiss = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // 目标动作：走代理 / 直连。
            SlidingSegmentedControl(
                options = listOf("proxy" to tr(lang, "走代理", "Proxy"), "direct" to tr(lang, "直连", "Direct")),
                selected = action,
                onSelect = { action = it },
            )

            // (1) 整站规则：api.openai.com → openai.com 及其子域（后缀规则）。
            GroupedCard {
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { applyRule(RuleType.DOMAIN_SUFFIX, root, action) }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("整站规则：$root 及其子域", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text("域名后缀规则，$root 下所有子域名都算", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                }
            }

            // (2) 子菜单：只让 api.openai.com 走…（精确域名）。
            GroupedCard {
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { exactOpen = !exactOpen }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("只让 $domain 走…", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text("精确域名规则，只认这一个域名", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                }
                if (exactOpen) {
                    RowDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        MiniButton34(text = "走代理", onClick = { applyRule(RuleType.DOMAIN_EXACT, domain, "proxy") })
                        MiniButton34(text = "直连", onClick = { applyRule(RuleType.DOMAIN_EXACT, domain, "direct") })
                    }
                }
            }

            // (3) 子菜单：让 [应用] 的所有连接走…（按应用分流）。
            if (appPkg.isNotBlank()) {
                GroupedCard {
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { appOpen = !appOpen }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("让 $appLabel 的所有连接走…", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text("按应用分流：实际范围可能比名字大/小（按包名走，该应用的全部连接都按这条走）", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                    }
                    if (appOpen) {
                        RowDivider()
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            MiniButton34(text = "走代理", onClick = { applyRule(RuleType.APP, appPkg, "proxy") })
                            MiniButton34(text = "直连", onClick = { applyRule(RuleType.APP, appPkg, "direct") })
                        }
                    }
                }
            }

            // (4) 已有规则时：删除这条规则（红色，带规则描述）。
            if (existingRule != null) {
                GroupedCard {
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .clickable {
                                val next = parseUserRules(settings.userRulesJson).filterNot { it.id == existingRule.id }
                                var nextText = settings.ruleText
                                nextText = nextText.lines().filterNot { it.trim() == userRuleToTextLine(existingRule) }.joinToString("\n")
                                val updated = settings.copy(userRulesJson = encodeUserRules(next), ruleText = nextText)
                                onChange(updated)
                                EngineBridge.syncRules(ctx, updated.rulePolicy, nextText)
                                Toast.makeText(ctx, "已删除规则：${existingRule.describe()}", Toast.LENGTH_SHORT).show()
                                onDismiss()
                            }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("删除这条规则", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.error)
                            Text(existingRule.describe(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Icon(Icons.Filled.Delete, null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                    }
                }
            }

            // (5) 管理规则…。
            GroupedCard {
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { onDismiss(); onOpenRules() }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("管理规则…", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                    Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}
