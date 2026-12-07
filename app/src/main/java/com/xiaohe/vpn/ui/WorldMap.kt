package com.xiaohe.vpn.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xiaohe.vpn.AppLang
import com.xiaohe.vpn.AppSettings
import com.xiaohe.vpn.VpnState
import com.xiaohe.vpn.countryDisplayName
import com.xiaohe.vpn.protoLabel
import com.xiaohe.vpn.tr
import java.util.Locale

/* ------------------------------------------------------------------ */
/* 首页地图区（0.2.118 起，Bowel 样式重做）                           */
/*   - 顶部世界点阵地图：真实大陆形状（Natural Earth land-110m 光栅   */
/*     60×30，548 个陆地格）+ 你/出口两个节点 + 虚线弧线 + 左上角状   */
/*     态 pill。点阵是静态底图，节点与弧线按实时状态绘制。             */
/*   - 地图下方两栏：此刻速度 / 谁在用（与 Bowel 同结构）。            */
/*   - 出口被挡提示（CN 出口）放在两栏下方。                          */
/* 视觉按 Bowel 深研：16dp 横向边距、卡片圆角 18dp、区内间距 10dp、   */
/* 标题 12sp 次要、数值 14sp 半粗。                                   */
/* ------------------------------------------------------------------ */

/** 世界点阵：60 列 × 30 行，'#' 为陆地，'.' 为海洋（等距圆柱投影）。 */
private val WORLD_DOTS = listOf(
    "............................................................",
    "......###....######...####..................................",
    "....######################..........#####.#####...#######....",
    "...############################...###############.##########.",
    "..###############################.#######################..",
    "..########.#######################..#####################..",
    "...######....###################......################....",
    "....####......################..........##############.....",
    "....##........#############...#...........############......",
    ".............############................##########........",
    ".............###########......#............########........",
    "..............#########......###..........########.........",
    "..............#######.......#####.........#######..........",
    "...............######......######.........#####............",
    "...............#####........####..........###..............",
    "................###.........##............##...............",
    "................##..........#............#................",
    "................#.........................................",
    "............................................................",
    "............................................................",
    "............................................................",
    "............................................................",
    "............................................................",
    "............................................................",
    "............................................................",
    "............................................................",
    "............................................................",
    "............................................................",
    "............................................................",
    "............................................................",
)
private const val MAP_COLS = 60
private const val MAP_ROWS = 30

/** 国家码 → (纬度, 经度)，用于在点阵上定位节点；未列出的国家回落到中欧。 */
private val COUNTRY_LATLON = mapOf(
    "CN" to (35.0 to 105.0),
    "HK" to (22.3 to 114.2),
    "TW" to (23.7 to 121.0),
    "JP" to (36.2 to 138.3),
    "KR" to (36.4 to 127.9),
    "SG" to (1.35 to 103.8),
    "MY" to (4.2 to 102.0),
    "TH" to (15.9 to 101.0),
    "VN" to (14.1 to 108.3),
    "ID" to (-2.5 to 118.0),
    "PH" to (12.9 to 121.8),
    "IN" to (21.0 to 78.0),
    "US" to (39.8 to -98.6),
    "CA" to (56.1 to -106.3),
    "MX" to (23.6 to -102.5),
    "BR" to (-10.8 to -52.9),
    "AR" to (-38.4 to -63.6),
    "CL" to (-35.7 to -71.5),
    "GB" to (54.0 to -2.0),
    "IE" to (53.2 to -8.2),
    "FR" to (46.6 to 2.4),
    "DE" to (51.1 to 10.4),
    "NL" to (52.2 to 5.3),
    "ES" to (40.3 to -3.7),
    "IT" to (41.9 to 12.6),
    "CH" to (46.8 to 8.2),
    "SE" to (62.0 to 15.0),
    "NO" to (64.5 to 11.5),
    "FI" to (64.0 to 26.0),
    "DK" to (56.0 to 10.0),
    "PL" to (52.0 to 19.4),
    "AT" to (47.6 to 14.1),
    "BE" to (50.5 to 4.5),
    "TR" to (38.9 to 35.2),
    "RU" to (61.5 to 90.0),
    "UA" to (49.0 to 32.0),
    "AU" to (-25.3 to 133.8),
    "NZ" to (-41.8 to 174.8),
    "ZA" to (-30.6 to 22.9),
    "EG" to (26.8 to 30.8),
    "AE" to (24.3 to 54.4),
    "IL" to (31.0 to 34.8),
    "SA" to (24.6 to 45.0),
    "KZ" to (48.0 to 66.9),
)
private fun countryLatLon(code: String): Pair<Double, Double> =
    COUNTRY_LATLON[code.uppercase()] ?: (25.0 to 10.0)

/** 首页地图区：地图卡 + 此刻速度/谁在用两栏 + 出口被挡提示。 */
@Composable
fun MapSection(
    state: VpnState,
    settings: AppSettings,
    lang: String,
    policyLabel: String,
    exitBlocked: Boolean,
    onRetryExitInfo: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // 地图卡：点阵底图 + 节点 + 弧线 + 左上角状态 pill。
        GroupedCard {
            Box(Modifier.fillMaxWidth()) {
                WorldMapCanvas(
                    state = state,
                    lang = lang,
                    modifier = Modifier.fillMaxWidth().height(180.dp),
                )
                StatusPill(
                    text = when {
                        state.isBusy -> tr(lang, "连接中…", "Connecting…")
                        state.isConnected && settings.isProxyMode -> tr(lang, "正常 SOCKS5 · $policyLabel", "SOCKS5 OK · $policyLabel")
                        state.isConnected -> tr(lang, "正常 VPN · $policyLabel", "VPN OK · $policyLabel")
                        else -> tr(lang, "未连接", "Disconnected")
                    },
                    containerColor = if (state.isConnected) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = if (state.isConnected) MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                    dotColor = if (state.isConnected) MaterialTheme.colorScheme.tertiary else null,
                    modifier = Modifier.align(Alignment.TopStart).padding(start = 10.dp, top = 10.dp),
                )
            }
        }
        // 此刻速度 / 谁在用 两栏。
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SpeedMiniCard(state = state, lang = lang, modifier = Modifier.weight(1f).fillMaxHeight())
            WhoMiniCard(state = state, settings = settings, lang = lang, modifier = Modifier.weight(1f).fillMaxHeight())
        }
        // 出口被挡提示（短版；完整说明在“当前出口”区）。
        if (exitBlocked) {
            Text(
                text = tr(
                    lang,
                    "出口在中国（${state.country.uppercase()}）：Gemini 会报 1060，YouTube / X 无法使用。" +
                        if (state.exitAvoidSkips > 0) "已尝试换端点 ${state.exitAvoidSkips} 次仍为 ${state.country.uppercase()}。" else "",
                    "Exit is in China (${state.country.uppercase()}): Gemini reports 1060, YouTube/X won't work." +
                        if (state.exitAvoidSkips > 0) " Tried ${state.exitAvoidSkips} other endpoints, still ${state.country.uppercase()}." else "",
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
        }
    }
}

/** 世界点阵地图：静态底图 + 你/出口节点 + 虚线弧线 + 节点名。 */
@Composable
private fun WorldMapCanvas(
    state: VpnState,
    lang: String,
    modifier: Modifier = Modifier,
) {
    val textMeasurer = rememberTextMeasurer()
    val dotColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
    val arcColor = MaterialTheme.colorScheme.primary
    val youColor = MaterialTheme.colorScheme.tertiary
    val exitColor = MaterialTheme.colorScheme.primary
    val surfaceColor = MaterialTheme.colorScheme.surface
    val labelColor = MaterialTheme.colorScheme.onSurface
    val locale = if (AppLang.isEnglish(lang)) Locale.ENGLISH else Locale.SIMPLIFIED_CHINESE
    val labelStyle = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = labelColor)
    Canvas(modifier = modifier) {
        val cellW = size.width / MAP_COLS
        val cellH = size.height / MAP_ROWS
        val dotR = minOf(cellW, cellH) * 0.30f
        // 底图点阵。
        for (row in 0 until MAP_ROWS) {
            val line = WORLD_DOTS[row]
            for (col in 0 until MAP_COLS) {
                if (col < line.length && line[col] == '#') {
                    drawCircle(dotColor, dotR, Offset((col + 0.5f) * cellW, (row + 0.5f) * cellH))
                }
            }
        }
        fun project(lat: Double, lon: Double): Offset {
            val x = ((lon + 180.0) / 360.0 * size.width).toFloat()
            val y = ((90.0 - lat) / 180.0 * size.height).toFloat()
            return Offset(x, y)
        }
        fun drawLabel(text: String, anchor: Offset) {
            val layout = textMeasurer.measure(text, labelStyle)
            var x = anchor.x + 8.dp.toPx()
            var y = anchor.y - layout.size.height / 2f
            if (x + layout.size.width > size.width - 4.dp.toPx()) {
                x = anchor.x - 8.dp.toPx() - layout.size.width
            }
            if (x < 4.dp.toPx()) x = 4.dp.toPx()
            y = y.coerceIn(4.dp.toPx(), size.height - layout.size.height - 4.dp.toPx())
            drawText(layout, topLeft = Offset(x, y))
        }
        val youLatLon = countryLatLon(state.localCountry.ifBlank { "CN" })
        val you = project(youLatLon.first, youLatLon.second)
        var exitDraw: Offset? = null
        if (state.isConnected && state.country.isNotBlank()) {
            val exitLatLon = countryLatLon(state.country)
            var target = project(exitLatLon.first, exitLatLon.second)
            // 出口与你同国时节点重合：把出口节点错开，避免压在一起。
            if ((target - you).getDistance() < 28.dp.toPx()) {
                target = target + Offset(20.dp.toPx(), -14.dp.toPx())
            }
            exitDraw = target
            // 虚线弧线：你 → 出口，中点向上隆起。
            val mid = (you + target) / 2f
            val d = target - you
            val len = d.getDistance()
            if (len > 1f) {
                val perp = Offset(-d.y, d.x) / len
                val up = if (perp.y > 0) -perp else perp
                val ctrl = mid + up * (len * 0.22f)
                val path = Path().apply {
                    moveTo(you.x, you.y)
                    quadraticTo(ctrl.x, ctrl.y, target.x, target.y)
                }
                drawPath(
                    path,
                    arcColor,
                    style = Stroke(width = 1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(7f, 6f), 0f)),
                )
            }
        }
        // 节点：你（青色圆环）与出口（主色圆点）。
        drawCircle(youColor, 4.5.dp.toPx(), you)
        drawCircle(surfaceColor, 1.8.dp.toPx(), you)
        drawLabel(tr(lang, "你", "You"), you)
        if (exitDraw != null) {
            drawCircle(exitColor, 5.dp.toPx(), exitDraw)
            drawCircle(surfaceColor, 2.dp.toPx(), exitDraw)
            drawLabel(countryDisplayName(state.country, locale), exitDraw)
        }
    }
}

/** 此刻速度小卡：↓ / ↑ 各一行 + 本次流量与在线时长。 */
@Composable
private fun SpeedMiniCard(
    state: VpnState,
    lang: String,
    modifier: Modifier = Modifier,
) {
    GroupedCard(modifier = modifier) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(
                text = tr(lang, "此刻速度", "Speed now"),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.ArrowDownward, contentDescription = null, tint = MaterialTheme.colorScheme.secondary, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text(
                    text = formatBps(if (state.isConnected) state.downBps else 0L),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.ArrowUpward, contentDescription = null, tint = MaterialTheme.colorScheme.secondary, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text(
                    text = formatBps(if (state.isConnected) state.upBps else 0L),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                text = if (state.isConnected) tr(lang, "本次 ${formatBytes(state.upTotal + state.downTotal)} · ${formatUptime(state.uptimeMs)}", "This session ${formatBytes(state.upTotal + state.downTotal)} · ${formatUptime(state.uptimeMs)}") else tr(lang, "未连接", "Disconnected"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** 谁在用小卡：协议 / 出口类型 / 延迟。 */
@Composable
private fun WhoMiniCard(
    state: VpnState,
    settings: AppSettings,
    lang: String,
    modifier: Modifier = Modifier,
) {
    val egressText = when {
        state.egress.isNotBlank() -> state.egress
        settings.proto == "openvpn" -> tr(lang, "OpenVPN 出口", "OpenVPN exit")
        settings.proto == "sub" -> tr(lang, "订阅出口", "Subscription exit")
        settings.proto == "psiphon" -> tr(lang, "Psiphon 出口", "Psiphon exit")
        else -> tr(lang, "直连出口", "Direct exit")
    }
    GroupedCard(modifier = modifier) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(
                text = tr(lang, "谁在用", "In use"),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = protoLabel(settings.proto),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = egressText,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = if (state.isConnected) tr(lang, "延迟 ${formatLatency(state.latencyMs)}", "Latency ${formatLatency(state.latencyMs)}") else tr(lang, "未连接", "Disconnected"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
