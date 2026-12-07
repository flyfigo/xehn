package com.xiaohe.vpn.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.xiaohe.vpn.AppSettings
import com.xiaohe.vpn.BuildConfig
import com.xiaohe.vpn.EngineBridge
import com.xiaohe.vpn.LocalNetwork
import com.xiaohe.vpn.VpnState
import com.xiaohe.vpn.tr
import kotlinx.coroutines.delay
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val DomainRegex = Regex("""([a-zA-Z0-9-]+\.)+[a-zA-Z]{2,}""")

private fun extractDomain(line: String): String {
    val ipLike = Regex("""\d+\.\d+\.\d+\.\d+""")
    return DomainRegex.findAll(line)
        .map { it.value }
        .firstOrNull { !ipLike.matches(it) && !it.endsWith(".txt") && !it.endsWith(".log") }
        ?: ""
}

/**
 * 活动页：标题 + 数字 + 连接/日志/设备三 tab；操作区固定底部拇指处
 * （筛选、搜索、测试、实时）；连接行两行、可点，点开详情面板。
 *
 * 引擎目前不提供实时连接列表（见 FIX_NOTES），“连接”一节是本次会话的
 * 数字 + 运行日志里的连接事件行；点开可从中提取域名走“让它走…”建规则。
 */
@Composable
fun ActivityScreen(
    state: VpnState,
    settings: AppSettings,
    onChange: (AppSettings) -> Unit,
    onOpenRules: () -> Unit,
) {
    val ctx = LocalContext.current
    val lang = settings.lang
    var tab by remember { mutableStateOf("conn") }
    var filter by remember { mutableStateOf("all") }
    var query by remember { mutableStateOf("") }
    var showSearch by remember { mutableStateOf(false) }
    var live by remember { mutableStateOf(false) }
    var detailLine by remember { mutableStateOf<String?>(null) }
    var letItGoDomain by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(live) {
        while (live) {
            EngineBridge.refresh()
            delay(1_000)
        }
    }

    val events = remember(state.logs, filter, query) {
        val q = query.trim()
        state.logs.asReversed().filter { line ->
            val okFilter = when (filter) {
                "error" -> line.contains("失败") || line.contains("错误") || line.contains("未启用")
                "conn" -> line.contains("连接") || line.contains("断开") || line.contains("节点") || line.contains("订阅")
                else -> true
            }
            okFilter && (q.isEmpty() || line.contains(q, ignoreCase = true))
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
            .statusBarsPadding().navigationBarsPadding(),
    ) {
        // 标题 + 数字。
        Text(
            tr(lang, "活动", "Activity"),
            style = MaterialTheme.typography.headlineLarge,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
        )
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ActivityNumber(label = tr(lang, "时长", "Uptime"), value = formatUptime(state.uptimeMs), modifier = Modifier.weight(1f))
            ActivityNumber(label = tr(lang, "下行", "Down"), value = formatBps(if (state.isConnected) state.downBps else 0L), modifier = Modifier.weight(1f))
            ActivityNumber(label = tr(lang, "上行", "Up"), value = formatBps(if (state.isConnected) state.upBps else 0L), modifier = Modifier.weight(1f))
            ActivityNumber(label = tr(lang, "延迟", "Latency"), value = if (state.isConnected) formatLatency(state.latencyMs) else "—", modifier = Modifier.weight(1f))
        }
        Spacer(Modifier.height(12.dp))
        SlidingSegmentedControl(
            options = listOf(
                "conn" to tr(lang, "连接", "Connections"),
                "logs" to tr(lang, "日志", "Logs"),
                "device" to tr(lang, "设备", "Devices"),
            ),
            selected = tab,
            onSelect = { tab = it },
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        Spacer(Modifier.height(8.dp))

        when (tab) {
            "conn" -> {
                if (events.isEmpty()) {
                    Text(
                        tr(lang, "暂无连接事件", "No connection events yet"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                } else {
                    LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp)) {
                        itemsIndexed(events.take(100), key = { idx, _ -> idx }) { _, line ->
                            Row(
                                modifier = Modifier.fillMaxWidth().heightIn(min = AppSizes.RowMin)
                                    .clickable { detailLine = line }
                                    .padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        line.trim(),
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        "运行日志 · ${if (extractDomain(line).isNotEmpty()) extractDomain(line) else tr(lang, "无域名", "No domain")}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            RowDivider()
                        }
                        item { Spacer(Modifier.height(8.dp)) }
                    }
                }
            }
            "logs" -> {
                // 分享 / 复制：与主控日志面板同一份文件分享逻辑（*/* + FileProvider，
                // 见 HomeScreen LogBottomSheet.shareLogs），活动页以前只有查看、导不出。
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    MiniButton34(
                        text = tr(lang, "分享", "Share"),
                        onClick = { shareActivityLogs(ctx, lang) },
                        modifier = Modifier.weight(1f),
                    )
                    MiniButton34(
                        text = tr(lang, "复制", "Copy"),
                        onClick = { copyActivityLogs(ctx, lang) },
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(8.dp))
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp)
                        .clip(RoundedCornerShape(AppSizes.ButtonR))
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
                ) {
                    val shown = state.logs.takeLast(200).reversed()
                    if (shown.isEmpty()) {
                        item { Text("暂无日志", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    } else {
                        items(shown) { line ->
                            Text(
                                line,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 16.sp),
                                color = if (line.contains("失败") || line.contains("错误")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 1.5.dp),
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            "device" -> {
                Column(
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    GroupedCard {
                        ValueSettingRow(tr(lang, "本机 IP", "Local IP"), state.localIp.ifBlank { "—" })
                        RowDivider()
                        ValueSettingRow(tr(lang, "本机归属", "Local country"), state.localCountry.ifBlank { "—" })
                        RowDivider()
                        ValueSettingRow(tr(lang, "出口 IP", "Exit IP"), state.displayIp.ifBlank { "—" })
                        RowDivider()
                        ValueSettingRow(tr(lang, "出口国家", "Exit country"), state.displayCountry.ifBlank { "—" })
                        RowDivider()
                        ValueSettingRow("SOCKS5", state.socks.ifBlank { tr(lang, "未开启", "Off") })
                        RowDivider()
                        ValueSettingRow(tr(lang, "局域网 IP", "LAN IP"), LocalNetwork.ipv4(ctx).ifBlank { "—" })
                        RowDivider()
                        ValueSettingRow("MTU", "${settings.mtu}")
                        RowDivider()
                        ValueSettingRow("DNS", settings.dns.ifBlank { "1.1.1.1" })
                    }
                }
            }
        }

        // 搜索框（点“搜索”展开）。
        if (showSearch) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(AppSizes.InputH),
                singleLine = true,
                leadingIcon = { Icon(Icons.Filled.Search, null, modifier = Modifier.size(18.dp)) },
                placeholder = { Text(tr(lang, "搜索连接 / 日志", "Search")) },
                shape = RoundedCornerShape(AppSizes.InputR),
                colors = OutlinedTextFieldDefaults.colors(
                    unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                    focusedBorderColor = MaterialTheme.colorScheme.primary,
                ),
                textStyle = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(8.dp))
        }

        // 操作区固定底部拇指处：筛选、搜索、测试、实时。
        Surface(
            color = bowelPalette().card,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MiniButton34(
                    text = when (filter) {
                        "error" -> "筛选：错误"
                        "conn" -> "筛选：连接"
                        else -> "筛选：全部"
                    },
                    onClick = {
                        filter = when (filter) {
                            "all" -> "conn"
                            "conn" -> "error"
                            else -> "all"
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
                MiniButton34(text = "搜索", onClick = { showSearch = !showSearch }, modifier = Modifier.weight(1f))
                MiniButton34(
                    text = "测试",
                    onClick = {
                        EngineBridge.refresh()
                        EngineBridge.note("[ui] 已刷新活动数据")
                    },
                    modifier = Modifier.weight(1f),
                )
                MiniButton34(
                    text = if (live) "实时：开" else "实时",
                    onClick = { live = !live },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    if (detailLine != null) {
        val line = detailLine!!
        val domain = extractDomain(line)
        MinimalBottomSheet(title = "连接详情", onDismiss = { detailLine = null }) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(line, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace))
                if (domain.isNotBlank()) {
                    Text("域名：$domain", style = MaterialTheme.typography.bodyMedium)
                    PrimaryButton44(
                        text = "让它走…",
                        onClick = { letItGoDomain = domain; detailLine = null },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    Text("这条记录里没有域名，无法直接建规则；去“我的规则”手动新建。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }

    if (letItGoDomain != null) {
        LetItGoSheet(
            domain = letItGoDomain!!,
            appLabel = "",
            appPkg = "",
            existingRule = parseUserRules(settings.userRulesJson).firstOrNull {
                it.target.equals(letItGoDomain!!, ignoreCase = true)
            },
            settings = settings,
            onChange = onChange,
            oldConnectionCount = events.count { extractDomain(it) == letItGoDomain },
            onOpenRules = onOpenRules,
            onDismiss = { letItGoDomain = null },
        )
    }
}

@Composable
private fun ActivityNumber(label: String, value: String, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(AppSizes.ButtonR),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                value,
                style = MaterialTheme.typography.titleSmall.copy(fontFamily = FontFamily.Monospace, fontSize = 14.sp),
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
            Spacer(Modifier.height(2.dp))
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
    }
}

/**
 * 活动页日志分享：与主控 LogBottomSheet.shareLogs 同一份逻辑（刻意复制、
 * 不改 HomeScreen 那份）：日志全文写 cache/logs/xehn-log-<版本>-<时间戳>.log，
 * 再用 FileProvider + Intent.ACTION_SEND（type 为通配符 + EXTRA_STREAM）交给
 * 系统分享面板。不要用 "text/plain"：微信/QQ 收到 text/plain 会走文本分享
 * 路径、直接丢弃 EXTRA_STREAM，文件到不了对方手里。
 * FileProvider authority 与 AndroidManifest 里的 "${applicationId}.fileprovider" 一致。
 */
private fun shareActivityLogs(ctx: Context, lang: String) {
    val text = EngineBridge.logsText()
    if (text.isBlank()) {
        EngineBridge.note("[ui] 没有可分享的日志")
        Toast.makeText(ctx, tr(lang, "没有可分享的日志", "No logs to share"), Toast.LENGTH_SHORT).show()
        return
    }
    try {
        val dir = File(ctx.cacheDir, "logs").apply { mkdirs() }
        val f = File(dir, "xehn-log-${BuildConfig.VERSION_NAME}-${activityLogStamp()}.log")
            .apply { writeText(text) }
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", f)
        val send = Intent(Intent.ACTION_SEND).apply {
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

/** 活动页日志复制：与主控日志面板的复制按钮同一行为。 */
private fun copyActivityLogs(ctx: Context, lang: String) {
    val text = EngineBridge.logsText()
    if (text.isBlank()) return
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    cm?.setPrimaryClip(ClipData.newPlainText("xhwarp log", text))
    EngineBridge.note("[ui] 日志已复制（${text.lineSequence().count()} 行）")
}

private fun activityLogStamp(): String =
    SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
