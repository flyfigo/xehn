package com.xiaohe.vpn

import android.app.Activity
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.xiaohe.vpn.ui.AboutScreen
import com.xiaohe.vpn.ui.ActivityScreen
import com.xiaohe.vpn.ui.AppPickerScreen
import com.xiaohe.vpn.ui.AppSplitScreen
import com.xiaohe.vpn.ui.BowelTabBar
import com.xiaohe.vpn.ui.HomeScreen
import com.xiaohe.vpn.ui.LanShareScreen
import com.xiaohe.vpn.ui.LicenseScreen
import com.xiaohe.vpn.ui.ModeScreen
import com.xiaohe.vpn.ui.Page
import com.xiaohe.vpn.ui.PrivacyScreen
import com.xiaohe.vpn.ui.RouteGroupsScreen
import com.xiaohe.vpn.ui.RuleCenterScreen
import com.xiaohe.vpn.ui.SettingsScreen
import com.xiaohe.vpn.ui.StatusLight
import com.xiaohe.vpn.ui.TabItem
import com.xiaohe.vpn.ui.UpdateScreen
import com.xiaohe.vpn.ui.XiaoheTheme
import com.xiaohe.vpn.ui.bouncyClickable
import com.xiaohe.vpn.ui.formatPackageList
import com.xiaohe.vpn.ui.parsePackageList
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 唯一的 Activity。界面全是 Compose，逻辑全在 Go 引擎 + VpnService 里，
 * 所以这里只做三件事：申请系统 VPN 授权、把点击转成 Service 的 Intent、切页面。
 *
 * 页面模型：`current == null` 就是首页；左侧三条杠打开抽屉（占屏宽 3/4），
 * 抽屉里是 设置 / 关于 / 隐私政策 / 授权说明 / 更新。刻意不做多 Activity：
 * 引擎是进程内单例，页面也只是同一个 Compose 树里的分支。
 */
class MainActivity : ComponentActivity() {

    /** prepare() 要求授权时，记住用户本来是想连接。 */
    private var pendingConnect = false

    /**
     * 系统 VPN 授权必须由 Activity 发起（VpnService.prepare 返回 Intent）。
     * 拒绝时不能静默失败：写进日志面板，否则界面上只会看到「点了没反应」。
     */
    private val requestVpnPermission = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            EngineBridge.note("[ui] 系统 VPN 授权已获得")
            if (pendingConnect) {
                pendingConnect = false
                startVpnService(WarpVpnService.ACTION_CONNECT, latestSettings())
            }
        } else {
            pendingConnect = false
            EngineBridge.note("[ui] 你拒绝了系统 VPN 授权 —— 没有它，手机上其它应用不会走隧道")
        }
    }

    private val requestNotifications = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (!granted) {
            EngineBridge.note("[ui] 通知权限被拒：前台服务通知可能看不到（连接本身不受影响）")
        }
    }

    /** 连接动作需要用「用户此刻看到的设置」，而不是重新读一遍磁盘。 */
    private var settingsSnapshot: AppSettings? = null

    private fun latestSettings(): AppSettings =
        settingsSnapshot ?: SettingsStore.load(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // targetSdk 35 上 edge-to-edge 是强制的；显式调用一次，让 24-34 上的
        // 行为与 35 一致（否则同一份布局在不同系统版本上顶部让位不一样）。
        // 界面自己用 statusBarsPadding/navigationBarsPadding 让开系统栏。
        enableEdgeToEdge()

        // 引擎要在 UI 出现前就建好，否则首帧拿不到 version / 日志。
        // engineOrCreate 里顺带装上「日志落盘 + 未捕获异常兜底」。
        EngineBridge.engineOrCreate(this)
        // 启动标记：不只是方便对照版本，更重要是判断「上次是不是被崩溃/系统杀掉的」
        // —— 闪退本身不留痕迹，这条日志是唯一能自己开口的证据。
        CrashGuard.markStart(this, "UI")

        // 首次启动就把本机 WARP 账号注册好（注册之后才缓存）。
        // 放后台线程，不挡首帧；只在本地没有账号时才真的联网。
        Thread {
            runCatching {
                EngineBridge.prepareAccountsOnFirstLaunch(this, SettingsStore.load(this).proto)
            }
        }.start()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestNotifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }

        setContent {
            var tab by remember { mutableStateOf(0) }
            var current by remember { mutableStateOf<Page?>(null) }
            // 分应用选择不是一个「页面」，是从设置页进去、保存后回设置页的一次性流程。
            var pickingApps by remember { mutableStateOf(false) }
            // 主控董事会当前展开的 cell（提升到这里，供返回键收起用）。
            var homeExpanded by remember { mutableStateOf<String?>(null) }
            // 首页“分流策略”行点进来时用：打开设置页并直接展开“分流与路由规则”，一次有效。
            var settingsRoutingOnce by remember { mutableStateOf(false) }
            var settings by remember { mutableStateOf(SettingsStore.load(this)) }
            val state by EngineBridge.state.collectAsStateWithLifecycle()

            settingsSnapshot = settings

            // 返回键优先级：分应用选择 → 收起展开 cell → 回子页 → 回主控 tab → 退出。
            // 弹窗（节点/地区选择）是独立的 Dialog 窗口，它自己会消费返回，走不到这里。
            BackHandler(enabled = pickingApps || homeExpanded != null || current != null || tab != 0) {
                when {
                    pickingApps -> pickingApps = false
                    homeExpanded != null -> homeExpanded = null
                    current == Page.LanShare -> current = Page.Settings
                    current != null -> current = null
                    tab != 0 -> tab = 0
                }
            }

            // 启动后自动连接：只在用户打开了这个开关、且当前确实空闲时触发一次。
            LaunchedEffect(settings.autoConnect) {
                if (settings.autoConnect &&
                    !EngineBridge.state.value.isConnected &&
                    !EngineBridge.state.value.isBusy
                ) {
                    delay(600)
                    toggle(settings)
                }
            }

            XiaoheTheme(themeMode = settings.theme) {
                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val wide = maxWidth >= 600.dp
                    // 页面树只写一次，两套导航共用。
                    val pages: @Composable () -> Unit = {
                        AppPages(
                            tab = tab,
                            current = current,
                            settings = settings,
                            state = state,
                            pickingApps = pickingApps,
                            homeExpanded = homeExpanded,
                            onHomeExpandedChange = { homeExpanded = it },
                            onNavigate = { current = it },
                            onOpenPolicySettings = { settingsRoutingOnce = true; current = Page.Settings },
                            settingsRoutingOnce = settingsRoutingOnce,
                            onRoutingExpandedConsumed = { settingsRoutingOnce = false },
                            onTabSelect = { tab = it; current = null },
                            onSettingsChange = { updated ->
                                settings = updated
                                SettingsStore.save(this@MainActivity, updated)
                            },
                            onToggle = { toggle(settings) },
                            onToggleTheme = {
                                val next = if (settings.theme == "dark") "light" else "dark"
                                settings = settings.copy(theme = next)
                                SettingsStore.save(this@MainActivity, settings)
                            },
                            onPickApps = { pickingApps = true },
                            onClosePicker = { pickingApps = false },
                            onAppsSaved = { pkgs ->
                                val encoded = formatPackageList(pkgs)
                                settings = settings.copy(splitApps = encoded)
                                SettingsStore.save(this@MainActivity, settings)
                                EngineBridge.note(
                                    if (pkgs.isEmpty()) "[ui] 已清空分应用列表"
                                    else "[ui] 已选 ${pkgs.size} 个：${pkgs.sorted().joinToString(", ")}"
                                )
                                pickingApps = false
                            },
                        )
                    }
                    if (wide) {
                        // ≥600dp：底部 tab 换成左侧 80dp 导航栏，顶部加状态灯。
                        Row(modifier = Modifier.fillMaxSize()) {
                            WideRail(
                                tab = tab,
                                onSelect = { tab = it; current = null },
                            )
                            // 右列必须自己画主题背景：enableEdgeToEdge 下状态栏是透明的，
                            // 顶部这条带（状态栏带 + WideTopStatus 行）不画背景就会漏出
                            // themes.xml 里写死的白色 windowBackground，深色主题下
                            // 内容区已变深、顶部仍留白。窄屏没这问题——每页根布局自己
                            // 画了 background + statusBarsPadding。
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .background(MaterialTheme.colorScheme.background),
                            ) {
                                WideTopStatus(state = state, lang = settings.lang)
                                Box(modifier = Modifier.weight(1f)) { pages() }
                            }
                        }
                    } else {
                        Column(modifier = Modifier.fillMaxSize()) {
                            Box(modifier = Modifier.weight(1f)) { pages() }
                            BowelTabBar(
                                tabs = MainTabs,
                                selected = tab,
                                onSelect = { tab = it; current = null },
                            )
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun AppPages(
        tab: Int,
        current: Page?,
        settings: AppSettings,
        state: VpnState,
        pickingApps: Boolean,
        homeExpanded: String?,
        onHomeExpandedChange: (String?) -> Unit,
        onNavigate: (Page?) -> Unit,
        onOpenPolicySettings: () -> Unit,
        settingsRoutingOnce: Boolean,
        onRoutingExpandedConsumed: () -> Unit,
        onTabSelect: (Int) -> Unit,
        onSettingsChange: (AppSettings) -> Unit,
        onToggle: () -> Unit,
        onToggleTheme: () -> Unit,
        onPickApps: () -> Unit,
        onClosePicker: () -> Unit,
        onAppsSaved: (Set<String>) -> Unit,
    ) {
        val back = { onNavigate(null) }
        val routeKey = when {
            pickingApps -> "picker"
            current != null -> current.name
            else -> "tab$tab"
        }
        fun routeDepth(key: String): Int = when {
            key == "picker" || key == "LanShare" -> 2
            key.startsWith("tab") -> 0
            else -> 1
        }

        AnimatedContent(
            targetState = routeKey,
            transitionSpec = {
                val forward = routeDepth(targetState) >= routeDepth(initialState)
                if (forward) {
                    (slideInHorizontally(tween(260)) { it / 5 } + fadeIn(tween(220)))
                        .togetherWith(slideOutHorizontally(tween(240)) { -it / 8 } + fadeOut(tween(180)))
                } else {
                    (slideInHorizontally(tween(260)) { -it / 6 } + fadeIn(tween(220)))
                        .togetherWith(slideOutHorizontally(tween(240)) { it / 4 } + fadeOut(tween(180)))
                }
            },
            label = "appPageTransition",
        ) { target ->
            when (target) {
                "picker" -> AppPickerScreen(
                    initial = parsePackageList(settings.splitApps),
                    lang = settings.lang,
                    onApply = onAppsSaved,
                    onBack = onClosePicker,
                )

                "tab0" -> HomeScreen(
                    state = state,
                    settings = settings,
                    onToggle = onToggle,
                    onProtoChange = { p ->
                        onSettingsChange(settings.copy(proto = p))
                        // 已连接/连接中时换协议 = 热切换：不退出服务、不用先点断开。
                        if (state.isConnected || state.isBusy) {
                            startVpnService(
                                WarpVpnService.ACTION_SWITCH_PROTO,
                                settings.copy(proto = p),
                            )
                        }
                    },
                    onNodeChange = { node, auto ->
                        val next = settings.copy(subNodeAuto = auto, subSelectedNode = node)
                        onSettingsChange(next)
                        // 订阅模式下换节点 = 重连（节点在启动时就烘进 mihomo 配置了）。
                        if (state.isConnected || state.isBusy) {
                            startVpnService(WarpVpnService.ACTION_SWITCH_PROTO, next)
                        }
                    },
                    onToggleTheme = onToggleTheme,
                    expandedCell = homeExpanded,
                    onExpandedChange = onHomeExpandedChange,
                    onOpenRouteGroups = { onNavigate(Page.RouteGroups) },
                    onOpenPolicySettings = onOpenPolicySettings,
                    onOpenRules = { onNavigate(Page.Rules) },
                )

                "tab1" -> ActivityScreen(
                    state = state,
                    settings = settings,
                    onChange = onSettingsChange,
                    onOpenRules = { onNavigate(Page.Rules) },
                )

                "tab2" -> ModeScreen(
                    settings = settings,
                    onChange = onSettingsChange,
                    onBack = { onTabSelect(0) },
                )

                "tab3" -> SettingsScreen(
                    state = state,
                    settings = settings,
                    onChange = onSettingsChange,
                    onClearLogs = { EngineBridge.clearLogs() },
                    onPickApps = onPickApps,
                    onOpenLanShare = { onNavigate(Page.LanShare) },
                    onOpenMode = { onTabSelect(2) },
                    onOpenRules = { onNavigate(Page.Rules) },
                    onOpenRouteGroups = { onNavigate(Page.RouteGroups) },
                    onOpenAppSplit = { onNavigate(Page.AppSplit) },
                    onOpenPage = { onNavigate(it) },
                    onBack = { onTabSelect(0) },
                )

                Page.Mode.name -> ModeScreen(
                    settings = settings,
                    onChange = onSettingsChange,
                    onBack = back,
                )

                Page.Settings.name -> SettingsScreen(
                    state = state,
                    settings = settings,
                    onChange = onSettingsChange,
                    onClearLogs = { EngineBridge.clearLogs() },
                    onPickApps = onPickApps,
                    onOpenLanShare = { onNavigate(Page.LanShare) },
                    onOpenMode = { onTabSelect(2) },
                    onOpenRules = { onNavigate(Page.Rules) },
                    onOpenRouteGroups = { onNavigate(Page.RouteGroups) },
                    onOpenAppSplit = { onNavigate(Page.AppSplit) },
                    onOpenPage = { onNavigate(it) },
                    initialRoutingExpanded = settingsRoutingOnce,
                    onRoutingExpandedConsumed = onRoutingExpandedConsumed,
                    onBack = back,
                )

                Page.LanShare.name -> LanShareScreen(
                    settings = settings,
                    state = state,
                    onChange = onSettingsChange,
                    onBack = { onNavigate(Page.Settings) },
                )

                Page.Rules.name -> RuleCenterScreen(
                    settings = settings,
                    onChange = onSettingsChange,
                    onBack = back,
                )

                Page.RouteGroups.name -> RouteGroupsScreen(
                    settings = settings,
                    onChange = onSettingsChange,
                    onBack = back,
                )

                Page.AppSplit.name -> AppSplitScreen(
                    settings = settings,
                    onChange = onSettingsChange,
                    onBack = back,
                )

                Page.About.name -> AboutScreen(state = state, lang = settings.lang, onBack = back)
                Page.Privacy.name -> PrivacyScreen(lang = settings.lang, onBack = back)
                Page.License.name -> LicenseScreen(lang = settings.lang, onBack = back)
                Page.Update.name -> UpdateScreen(state = state, lang = settings.lang, onBack = back)
            }
        }
    }

    /** 底部 4 tab：主控 / 活动 / 提供商 / 设置。 */
    private val MainTabs = listOf(
        TabItem("主控", Icons.Filled.Home),
        TabItem("活动", Icons.Filled.Timeline),
        TabItem("提供商", Icons.Filled.Dns),
        TabItem("设置", Icons.Filled.Settings),
    )

    /** ≥600dp 的左侧 80dp 导航栏。 */
    @Composable
    private fun WideRail(tab: Int, onSelect: (Int) -> Unit) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            modifier = Modifier.width(80.dp).fillMaxHeight(),
        ) {
            Column(
                // ≥600dp 左侧栏无固定高度、内容自上而下排、底部留白很大，标签不会像
                // 底部栏那样被裁；但 edge-to-edge 下顶部 "Xehn" 会顶到状态栏，故让开它。
                modifier = Modifier.fillMaxHeight().statusBarsPadding().padding(vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    "Xehn",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                MainTabs.forEachIndexed { idx, item ->
                    val isSelected = idx == tab
                    Column(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .bouncyClickable { onSelect(idx) }
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(64.dp, 32.dp)
                                .background(
                                    if (isSelected) MaterialTheme.colorScheme.primaryContainer
                                    else androidx.compose.ui.graphics.Color.Transparent,
                                    RoundedCornerShape(16.dp),
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                item.icon,
                                contentDescription = item.label,
                                tint = if (isSelected) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(24.dp),
                            )
                        }
                        Text(
                            item.label,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (isSelected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }

    /** ≥600dp 时顶部加状态灯。 */
    @Composable
    private fun WideTopStatus(state: VpnState, lang: String) {
        val problems = statusProblems(state, lang)
        Row(
            // 这行原来顶在 y=0，跟系统状态栏同一条带：状态灯会压在系统
            // 时间/电量图标上，露出的还是白色 windowBackground。
            // 让开状态栏后它才是真正的顶栏，底色由外层 Column 的主题背景给。
            modifier = Modifier.fillMaxWidth().statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(Modifier.weight(1f))
            StatusLight(
                label = if (problems.isEmpty()) "正常" else "${problems.size} 个问题",
                problems = problems,
            )
        }
    }

    private fun statusProblems(state: VpnState, lang: String): List<String> = buildList {
        if (!state.isConnected && !state.isBusy) add(if (lang == "en") "Not connected" else "未连接")
        if (state.isConnected && state.exitInfoState == "failed") add(if (lang == "en") "Exit info failed" else "出口信息获取失败")
        if (state.needRecover) add(if (lang == "en") "Session dead" else "会话已死，等重连")
    }

    /**
     * 连接按钮：未连接 → 先要系统 VPN 授权再连；连接中/已连接 → 断开。
     * 连接中也能点（= 取消），这是电脑版那个「点了没反应」的修法。
     */
    private fun toggle(s: AppSettings) {
        val st = EngineBridge.state.value
        if (st.isConnected || st.isBusy) {
            startVpnService(WarpVpnService.ACTION_DISCONNECT, s)
            return
        }
        if (!LocalNetwork.online(this)) {
            EngineBridge.note("[ui] 当前没有网络连接")
            return
        }
        // 「仅代理」不建 tun，也就不需要系统 VPN 授权：直接起服务开本地端口。
        // 否则会出现「我只是想开个代理，系统却弹 VPN 授权」的怪事。
        if (!s.isProxyMode) {
            val prepare = VpnService.prepare(this)
            if (prepare != null) {
                // 第一次使用（或授权被撤销）：先要授权，拿到结果再回来连。
                pendingConnect = true
                settingsSnapshot = s
                requestVpnPermission.launch(prepare)
                return
            }
        }
        startVpnService(WarpVpnService.ACTION_CONNECT, s)
    }

    private fun startVpnService(action: String, settings: AppSettings) {
        val intent = Intent(this, WarpVpnService::class.java).apply {
            this.action = action
        }
        if (action == WarpVpnService.ACTION_CONNECT || action == WarpVpnService.ACTION_SWITCH_PROTO) {
            // 把「按下去那一刻的设置」显式带过去。服务读本地设置也能拿到同样的
            // 值，但显式传参才让「这次连接用的是哪套参数」在 intent 里可查，
            // 也避免了「改完设置没保存就点连接」这类竞态。
            intent.putExtra(WarpVpnService.EXTRA_PROTO, settings.proto)
            intent.putExtra(WarpVpnService.EXTRA_PSIPHON, settings.psiphon)
            intent.putExtra(WarpVpnService.EXTRA_OPENVPN, settings.openvpn)
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }
}
