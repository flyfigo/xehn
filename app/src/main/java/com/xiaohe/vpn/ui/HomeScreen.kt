package com.xiaohe.vpn.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.xiaohe.vpn.AppLang
import com.xiaohe.vpn.AppSettings
import com.xiaohe.vpn.BuildConfig
import com.xiaohe.vpn.EngineBridge
import com.xiaohe.vpn.PROTOCOLS
import com.xiaohe.vpn.VpnState
import com.xiaohe.vpn.countryDisplayName
import com.xiaohe.vpn.flagEmoji
import com.xiaohe.vpn.protoLabel
import com.xiaohe.vpn.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.sin

private const val HOME_LOG_TAIL = 60

/**
 * 主控（0.2.118 起，Bowel 样式）：地图在最上 → 此刻速度/谁在用两栏 →
 * 分组策略 → 当前出口 → 刚刚；连接卡片固定在最下面（196 高，压低后）。
 * 点一个 cell 就地展开、其余压成 52 高条；一次只展开一个。
 */
@Composable
fun HomeScreen(
    state: VpnState,
    settings: AppSettings,
    onToggle: () -> Unit,
    onProtoChange: (String) -> Unit,
    onNodeChange: (node: String, auto: Boolean) -> Unit = { _, _ -> },
    onToggleTheme: () -> Unit,
    expandedCell: String?,
    onExpandedChange: (String?) -> Unit,
    onOpenRouteGroups: () -> Unit,
    // 首页“分流策略”行：点开去设置页的“分流与路由规则”（策略选择器在那），
    // 不再进路由组页——行上显示的是策略名（全局/绕过大陆/黑名单），目的地须与之对应。
    onOpenPolicySettings: () -> Unit,
    onOpenRules: () -> Unit,
) {
    val ctx = LocalContext.current
    val lang = settings.lang

    LaunchedEffect(state.isConnected) {
        if (!state.isConnected) {
            withContext(Dispatchers.IO) { EngineBridge.refreshLocalIp(ctx) }
        }
    }

    LaunchedEffect(state.isConnected, state.isBusy) {
        if (state.isConnected || state.isBusy) {
            while (true) {
                EngineBridge.refresh()
                delay(1_000)
            }
        } else {
            EngineBridge.refresh()
        }
    }

    var frozenLogs by remember { mutableStateOf<List<String>?>(null) }
    LaunchedEffect(settings.logAutoScroll, state.isConnected) {
        frozenLogs = if (settings.logAutoScroll) null else EngineBridge.state.value.logs
    }
    val shownLogs = frozenLogs ?: state.logs

    var showSelectorSheet by remember { mutableStateOf(false) }
    var showLogsSheet by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        HomeTopBar(
            state = state,
            settings = settings,
            onToggleTheme = onToggleTheme,
        )

        // 董事会（0.2.118 起）：地图（最上）→ 分组策略 → 当前出口 → 刚刚；
        // 点一个就地展开、其余压成 52 高条。
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // 地图区（Bowel 样式）：点阵地图 + 此刻速度/谁在用两栏 + 出口被挡提示。
            MapSection(
                state = state,
                settings = settings,
                lang = lang,
                policyLabel = rulePolicyLabel(settings.rulePolicy, lang),
                exitBlocked = settings.avoidCN && settings.isBlockedExitCountry(state.country),
                onRetryExitInfo = { EngineBridge.refreshSubExitInfo(ctx) },
            )

            BoardCell(
                title = "分组策略",
                summary = "${rulePolicyLabel(settings.rulePolicy, lang)} · ${userRuleModeLabel(settings.userRuleMode, lang)}",
                expanded = expandedCell == "policy",
                onToggle = { onExpandedChange(if (expandedCell == "policy") null else "policy") },
            ) {
                NavSettingRow(
                    title = tr(lang, "分流策略", "Policy"),
                    value = rulePolicyLabel(settings.rulePolicy, lang),
                    valueColor = MaterialTheme.colorScheme.primary,
                    onClick = onOpenPolicySettings,
                )
                RowDivider()
                NavSettingRow(
                    title = tr(lang, "用户规则", "User rules"),
                    value = userRuleModeLabel(settings.userRuleMode, lang),
                    valueColor = MaterialTheme.colorScheme.primary,
                    onClick = onOpenRules,
                )
                RowDivider()
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    MiniButton34(text = tr(lang, "路由组", "Route groups"), onClick = onOpenRouteGroups, modifier = Modifier.weight(1f))
                    MiniButton34(text = tr(lang, "我的规则", "My rules"), onClick = onOpenRules, modifier = Modifier.weight(1f))
                }
            }

            // 当前出口：出口 IP + 被挡提示 + 延迟/协议/出口/节点/运营商/系统 VPN 明细。
            BoardCell(
                title = "当前出口",
                summary = if (state.displayCountry.isNotBlank()) "${state.displayCountry} · ${state.displayIp}" else state.displayIp,
                expanded = expandedCell == "exit",
                onToggle = { onExpandedChange(if (expandedCell == "exit") null else "exit") },
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    IpPill(state = state, lang = lang, onRetry = { EngineBridge.refreshSubExitInfo(ctx) })
                    if (settings.avoidCN && settings.isBlockedExitCountry(state.country)) {
                        Spacer(Modifier.height(10.dp))
                        Text(
                            tr(
                                lang,
                                "出口在中国（${state.country.uppercase()}）：Gemini 会报 1060，YouTube / X 无法使用。" +
                                    (if (state.exitAvoidSkips > 0) "已尝试换端点 ${state.exitAvoidSkips} 次仍为 ${state.country.uppercase()}。" else "") +
                                    "WARP 出口来自 Cloudflare 共享池，换端点不一定能换走；需要国外出口请用 OpenVPN / Psiphon。",
                                "Exit is in China (${state.country.uppercase()}): Gemini reports 1060, YouTube/X won't work." +
                                    (if (state.exitAvoidSkips > 0) " Tried ${state.exitAvoidSkips} other endpoints, still ${state.country.uppercase()}." else "") +
                                    " WARP exits come from Cloudflare's shared pool, so switching endpoints may not help; use an OpenVPN/Psiphon exit for a non-CN exit.",
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                        )
                    }
                }
                DetailRow(label = tr(lang, "延迟", "Latency"), value = if (state.isConnected) "${formatLatency(state.latencyMs)} · ${pingLabel(pingBars(state.latencyMs), true, lang)}" else "—")
                RowDivider()
                DetailRow(label = tr(lang, "协议", "Protocol"), value = protoLabel(settings.proto))
                RowDivider()
                DetailRow(label = tr(lang, "出口", "Exit"), value = when (state.egress) {
                    "openvpn" -> "OpenVPN"
                    "sub" -> tr(lang, "订阅出口", "Subscription")
                    "psiphon" -> "Psiphon"
                    else -> tr(lang, "直连出口", "Direct")
                })
                RowDivider()
                DetailRow(label = tr(lang, "节点", "Node"), value = state.exitColo.ifBlank { "—" })
                RowDivider()
                DetailRow(label = tr(lang, "运营商", "ISP"), value = state.exitOrg.ifBlank { "—" })
                RowDivider()
                DetailRow(label = tr(lang, "系统 VPN", "System VPN"), value = if (state.vpnUp) tr(lang, "已建立", "Established") else tr(lang, "未建立", "Not established"))
            }

            BoardCell(
                title = "刚刚",
                summary = shownLogs.lastOrNull()?.trim()?.take(24) ?: "",
                expanded = expandedCell == "recent",
                onToggle = { onExpandedChange(if (expandedCell == "recent") null else "recent") },
            ) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Text(
                        shownLogs.lastOrNull()?.trim().orEmpty().ifBlank { tr(lang, "暂无日志", "No logs") },
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(8.dp))
                    MiniButton34(text = tr(lang, "查看全部日志", "All logs"), onClick = { showLogsSheet = true })
                }
            }
        }

        // 连接卡片（0.2.118 起）：放回最下面固定位置（0.2.117 曾放顶部，本轮按用户纠正
        // 撤销）；地图在最上，卡片在最下。开关与按钮照常点按（连接/断开），高度已压到 196。
        ControlCell(
            state = state,
            settings = settings,
            lang = lang,
            onToggle = onToggle,
            onOpenPicker = { showSelectorSheet = true },
        )

    }

    if (showSelectorSheet) {
        if (settings.isSubscription) {
            NodePickerSheet(
                settings = settings,
                switching = state.isConnected || state.isBusy,
                onSelect = { node, auto ->
                    showSelectorSheet = false
                    onNodeChange(node, auto)
                },
                onDismiss = { showSelectorSheet = false },
            )
        } else {
            ProtoPickerSheet(
                current = settings.proto,
                switching = state.isConnected || state.isBusy,
                lang = lang,
                onSelect = { proto ->
                    showSelectorSheet = false
                    onProtoChange(proto)
                },
                onDismiss = { showSelectorSheet = false },
            )
        }
    }

    if (showLogsSheet) {
        LogBottomSheet(
            logs = shownLogs,
            lang = lang,
            onDismiss = { showLogsSheet = false },
        )
    }
}

@Composable
private fun HomeTopBar(
    state: VpnState,
    settings: AppSettings,
    onToggleTheme: () -> Unit,
) {
    val lang = settings.lang
    val dark = settings.theme == "dark"
    val problems = buildList {
        if (!state.isConnected && !state.isBusy) add(tr(lang, "未连接", "Not connected"))
        if (state.isConnected && state.exitInfoState == "failed") add(tr(lang, "出口信息获取失败", "Exit info failed"))
        // 出口国家回避失败（0.2.116）：仍为回避国家时必须在问题列表里露出来，
        // 不能只在日志里说 —— 用户首页看到「1 个问题」点开才知道为什么 Gemini 1060。
        if (state.isConnected && settings.avoidCN && settings.isBlockedExitCountry(state.country)) add(tr(lang, "出口在中国（CN），Gemini/YouTube/X 可能不可用", "Exit is in China (CN); Gemini/YouTube/X may be unavailable"))
        if (state.needRecover) add(tr(lang, "会话已死，等重连", "Session dead"))
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(top = 6.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "Xehn",
            style = MaterialTheme.typography.headlineLarge,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.4.sp,
            maxLines = 1,
        )
        Spacer(Modifier.width(10.dp))
        AnimatedVisibility(
            visible = state.isConnected || state.isBusy,
            enter = fadeIn(tween(200)),
            exit = fadeOut(tween(150)),
        ) {
            StatusPill(
                text = if (state.isConnected) {
                    if (settings.isProxyMode) "SOCKS5" else "VPN"
                } else {
                    tr(lang, "连接中", "Connecting")
                },
                containerColor = if (state.isConnected) MaterialTheme.colorScheme.tertiaryContainer
                else MaterialTheme.colorScheme.secondaryContainer,
                contentColor = if (state.isConnected) MaterialTheme.colorScheme.onTertiaryContainer
                else MaterialTheme.colorScheme.onSecondaryContainer,
                dotColor = if (state.isConnected) MaterialTheme.colorScheme.tertiary
                else MaterialTheme.colorScheme.secondary,
            )
        }
        Spacer(Modifier.weight(1f))
        StatusLight(
            label = if (problems.isEmpty()) tr(lang, "正常", "OK") else tr(lang, "${problems.size} 个问题", "${problems.size} issues"),
            problems = problems,
        )
        val themeInteraction = remember { MutableInteractionSource() }
        val themeScale = rememberSpringPressScale(themeInteraction, pressedScale = 0.9f)
        IconButton(
            onClick = onToggleTheme,
            interactionSource = themeInteraction,
            modifier = Modifier
                .size(42.dp)
                .graphicsLayer { scaleX = themeScale; scaleY = themeScale },
        ) {
            Icon(
                if (dark) Icons.Filled.LightMode else Icons.Filled.DarkMode,
                contentDescription = tr(lang, "切换主题", "Toggle theme"),
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    }
}

@Composable
private fun IpPill(state: VpnState, lang: String, onRetry: () -> Unit) {
    val unresolved = state.isConnected && state.exitInfoState in setOf("pending", "failed")
    val cc = if (unresolved) "" else state.displayCountry.uppercase()
    val ip = state.displayIp
    val failed = state.isConnected && state.exitInfoState == "failed"
    val label = when {
        state.isConnected && state.exitInfoState == "pending" -> tr(lang, "获取中…", "Loading…")
        failed -> tr(lang, "获取失败 · 重试", "Failed · Retry")
        ip.isBlank() -> tr(lang, "获取中…", "Loading…")
        else -> ip
    }
    val locale = if (AppLang.isEnglish(lang)) Locale.ENGLISH else Locale.SIMPLIFIED_CHINESE

    Surface(
        shape = RoundedCornerShape(AppRadius.Pill),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = if (failed) Modifier.clip(RoundedCornerShape(AppRadius.Pill)).bouncyClickable(onClick = onRetry) else Modifier,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (state.isConnected) tr(lang, "出口", "Exit") else tr(lang, "本机", "Local"),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(8.dp))
            Text(if (cc.isBlank()) "🏳" else flagEmoji(cc), fontSize = 16.sp)
            Spacer(Modifier.width(6.dp))
            Text(
                label,
                style = MaterialTheme.typography.titleSmall.copy(fontFamily = FontFamily.Monospace),
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
            if (cc.isNotBlank()) {
                Spacer(Modifier.width(8.dp))
                Text(
                    "${countryDisplayName(cc, locale)} $cc",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

/** 明细行（0.2.118 起，"当前出口"区用）：左标签右数值，数值右对齐单行省略。 */
@Composable
private fun DetailRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f, fill = false),
        )
        Spacer(Modifier.width(12.dp))
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.End,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun ProtoPickerSheet(
    current: String,
    switching: Boolean,
    lang: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    MinimalBottomSheet(
        title = tr(lang, "选择连接协议", "Select protocol"),
        onDismiss = onDismiss,
        actions = {
            if (switching) {
                StatusPill(
                    text = tr(lang, "切换将重连", "Reconnects"),
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp)) {
            GroupedCard {
                PROTOCOLS.forEachIndexed { idx, p ->
                    val selected = p.id == current
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = p.ready) { onSelect(p.id) }
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            p.label,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = when {
                                !p.ready -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                                selected -> MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.onSurface
                            },
                            modifier = Modifier.weight(1f),
                        )
                        if (selected) {
                            Icon(
                                Icons.Filled.Check,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                    if (idx < PROTOCOLS.lastIndex) RowDivider()
                }
            }
        }
    }
}

@Composable
private fun NodePickerSheet(
    settings: AppSettings,
    switching: Boolean,
    onSelect: (String, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val lang = settings.lang
    var raw by remember { mutableStateOf("[]") }
    LaunchedEffect(settings.subSources, settings.isSubscription) {
        if (settings.isSubscription) {
            raw = withContext(Dispatchers.IO) { EngineBridge.subNodeList(ctx) }
        }
    }
    val items = remember(raw) {
        runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                Triple(
                    o.optString("name"),
                    o.optString("group").ifBlank { o.optString("subName").ifBlank { "订阅" } },
                    o.optLong("delayMs", 0),
                )
            }
        }.getOrDefault(emptyList())
    }

    MinimalBottomSheet(
        title = tr(lang, "选择节点", "Select node"),
        onDismiss = onDismiss,
        actions = {
            if (switching) {
                StatusPill(
                    text = tr(lang, "切换将重连", "Reconnects"),
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
        ) {
            GroupedCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onSelect("", true) }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        tr(lang, "自动（测速最快）", "Auto (Fastest)"),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = if (settings.subNodeAuto) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (settings.subNodeAuto) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    if (settings.subNodeAuto) {
                        Icon(
                            Icons.Filled.Check,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                if (items.isEmpty()) {
                    RowDivider()
                    Text(
                        tr(lang, "暂无订阅节点，请前往「模式」页添加订阅", "No nodes yet. Add a subscription in Mode."),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                } else {
                    items.forEach { (name, group, delay) ->
                        RowDivider()
                        val selected = !settings.subNodeAuto && settings.subSelectedNode == name
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelect(name, false) }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (selected) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    group,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Text(
                                when {
                                    delay > 0 -> "$delay ms"
                                    delay == 0L -> tr(lang, "未测", "Untested")
                                    else -> tr(lang, "超时", "Timeout")
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = when {
                                    delay > 0 -> MaterialTheme.colorScheme.primary
                                    delay < 0 -> MaterialTheme.colorScheme.error
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                            if (selected) {
                                Spacer(Modifier.width(8.dp))
                                Icon(
                                    Icons.Filled.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(17.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LogBottomSheet(
    logs: List<String>,
    lang: String,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val shareLogs = {
        val text = EngineBridge.logsText()
        if (text.isBlank()) {
            EngineBridge.note("[ui] 没有可分享的日志")
            Toast.makeText(ctx, tr(lang, "没有可分享的日志", "No logs to share"), Toast.LENGTH_SHORT).show()
        } else {
            try {
                val dir = File(ctx.cacheDir, "logs").apply { mkdirs() }
                // 文件名带版本号 + 时间戳：收到文件的人一眼能对上版本。
                val f = File(dir, "xehn-log-${BuildConfig.VERSION_NAME}-${logStamp()}.log")
                    .apply { writeText(text) }
                val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", f)
                val send = Intent(Intent.ACTION_SEND).apply {
                    // 注意：不要用 "text/plain"。微信/QQ 收到 text/plain 会走
                    // 文本分享路径、直接丢弃 EXTRA_STREAM，文件到不了对方手
                    // 里 —— 0.2.115 真机上「分享」点了等于没点，最可能的下游
                    // 原因就是这个（chooser 正常弹出、日志也记了成功，但文件
                    // 没出去；真机待验证）。"*/*" + EXTRA_STREAM 才是明确的
                    // 文件分享，微信文件、Gmail 附件、文件管理保存都按文件接。
                    type = "*/*"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, "xehn 日志")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val canShare = ctx.packageManager.queryIntentActivities(
                    send, PackageManager.MATCH_DEFAULT_ONLY,
                ).isNotEmpty()
                if (!canShare) {
                    EngineBridge.note("[ui] 日志分享失败：没有可接收分享的应用")
                    Toast.makeText(ctx, tr(lang, "没有可分享日志的应用", "No app available to share logs"), Toast.LENGTH_LONG).show()
                } else {
                    ctx.startActivity(Intent.createChooser(send, tr(lang, "分享运行日志", "Share logs")))
                    EngineBridge.note("[ui] 已准备分享日志（${text.lineSequence().count()} 行）")
                }
            } catch (t: Throwable) {
                EngineBridge.note("[ui] 日志分享失败：${t.message}")
                Toast.makeText(
                    ctx,
                    tr(lang, "日志分享失败：${t.message}", "Failed to share logs: ${t.message}"),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    MinimalBottomSheet(
        title = tr(lang, "运行日志", "Runtime logs") + " (${logs.size})",
        onDismiss = onDismiss,
        actions = {
            TextButton(
                onClick = {
                    val text = EngineBridge.logsText()
                    if (text.isBlank()) return@TextButton
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("xhwarp log", text))
                    EngineBridge.note("[ui] 日志已复制（${text.lineSequence().count()} 行）")
                },
                contentPadding = PaddingValues(horizontal = 10.dp),
            ) {
                Icon(Icons.Filled.ContentCopy, null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(4.dp))
                Text(tr(lang, "复制", "Copy"), style = MaterialTheme.typography.labelLarge)
            }
            TextButton(
                onClick = shareLogs,
                contentPadding = PaddingValues(horizontal = 10.dp),
            ) {
                Icon(Icons.Filled.Share, null, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(4.dp))
                Text(tr(lang, "分享", "Share"), style = MaterialTheme.typography.labelLarge)
            }
        },
    ) {
        val visibleLogs = remember(logs) { logs.takeLast(HOME_LOG_TAIL).reversed() }
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 180.dp, max = 440.dp)
                .padding(horizontal = 16.dp)
                .clip(RoundedCornerShape(AppRadius.Control))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)),
            contentPadding = PaddingValues(12.dp),
        ) {
            if (visibleLogs.isEmpty()) {
                item(key = "empty") {
                    Text(
                        tr(lang, "暂无日志", "No logs"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                items(visibleLogs) { line ->
                    Text(
                        line,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                        ),
                        color = if (line.contains("失败") || line.contains("错误") || line.contains("未启用")) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.padding(vertical = 1.5.dp),
                    )
                }
            }
        }
    }
}

private fun logStamp(): String =
    SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

/**
 * 控制 cell：置于最下面固定位置（0.2.118 起，用户纠正：0.2.117 曾放顶部，本轮撤销），196 高（0.2.118 起压低：内边距 14→10、行距 10→8、
 * IP 字号 headlineLarge→headlineMedium、按钮 44→40 高、分组行 52+16→40+8 可点区仍 48 高）。
 * 出口大标题 + 状态行 + 接管总开关 + 分组名可点开换分组。
 */
@Composable
private fun ControlCell(
    state: VpnState,
    settings: AppSettings,
    lang: String,
    onToggle: () -> Unit,
    onOpenPicker: () -> Unit,
) {
    val groupName = if (settings.isSubscription) {
        if (settings.subNodeAuto) tr(lang, "自动（最快）", "Auto (Fastest)") else settings.subSelectedNode.ifBlank { tr(lang, "自动（最快）", "Auto (Fastest)") }
    } else {
        protoLabel(settings.proto)
    }
    Surface(
        color = bowelPalette().card,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = Modifier.fillMaxWidth().height(196.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    state.displayIp.ifBlank { tr(lang, "未连接", "Not connected") },
                    style = MaterialTheme.typography.headlineMedium.copy(fontFamily = FontFamily.Monospace),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                StatusPill(
                    text = if (state.isConnected) {
                        if (settings.isProxyMode) "SOCKS5" else "VPN"
                    } else {
                        tr(lang, "空闲", "Idle")
                    },
                    containerColor = if (state.isConnected) MaterialTheme.colorScheme.tertiaryContainer
                    else MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = if (state.isConnected) MaterialTheme.colorScheme.onTertiaryContainer
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    dotColor = if (state.isConnected) MaterialTheme.colorScheme.tertiary else null,
                )
            }
            Text(
                "${statusTitle(state, lang)}${if (state.displayCountry.isNotBlank()) " · ${state.displayCountry}" else ""}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                PrimaryButton44(
                    text = when {
                        state.isBusy -> tr(lang, "连接中…（点按取消）", "Connecting… (tap to cancel)")
                        state.isConnected -> tr(lang, "断开连接", "Disconnect")
                        else -> tr(lang, "连接", "Connect")
                    },
                    onClick = onToggle,
                    modifier = Modifier.weight(1f),
                    height = 40.dp,
                )
                Box(
                    modifier = Modifier.size(AppSizes.SwitchW, AppSizes.SwitchH),
                    contentAlignment = Alignment.Center,
                ) {
                    androidx.compose.material3.Switch(
                        checked = state.isConnected,
                        onCheckedChange = { onToggle() },
                        modifier = Modifier.graphicsLayer {
                            scaleX = 48f / 52f
                            scaleY = 28f / 32f
                        },
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 40.dp)
                    .clickable(onClick = onOpenPicker)
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    tr(lang, "分组", "Group"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    groupName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    Icons.Filled.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

private fun rulePolicyLabel(policy: String, lang: String): String = when (policy) {
    "bypass-cn" -> tr(lang, "绕过大陆", "Bypass CN")
    "blacklist" -> tr(lang, "黑名单", "Blacklist")
    else -> tr(lang, "全局", "Global")
}

private fun statusTitle(s: VpnState, lang: String): String = when {
    s.isConnected -> tr(lang, "已连接", "Connected")
    s.isBusy -> tr(lang, "连接中…", "Connecting…")
    s.state == "error" -> tr(lang, "连接失败", "Connection failed")
    else -> tr(lang, "点击连接", "Tap to connect")
}

private fun pingLabel(bars: Int, connected: Boolean, lang: String): String = when {
    !connected -> tr(lang, "未连接", "Offline")
    bars >= 4 -> tr(lang, "极佳", "Great")
    bars == 3 -> tr(lang, "良好", "Good")
    bars == 2 -> tr(lang, "一般", "Fair")
    bars == 1 -> tr(lang, "较差", "Poor")
    else -> tr(lang, "测量中…", "Testing…")
}
