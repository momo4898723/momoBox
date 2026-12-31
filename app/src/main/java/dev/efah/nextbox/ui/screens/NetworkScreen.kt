package dev.efah.nextbox.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.efah.nextbox.bg.Box as Core
import dev.efah.nextbox.bg.Status
import dev.efah.nextbox.data.Repo
import dev.efah.nextbox.data.UsageReport
import dev.efah.nextbox.ui.GlassScreen
import dev.efah.nextbox.ui.LocalPageActive
import dev.efah.nextbox.ui.NbCard
import dev.efah.nextbox.ui.NbIcons
import dev.efah.nextbox.ui.Segmented
import dev.efah.nextbox.ui.T
import dev.efah.nextbox.ui.TopBar
import dev.efah.nextbox.ui.fmtBytes
import dev.efah.nextbox.ui.theme.Nb
import dev.efah.nextbox.ui.theme.NbType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val networkModes = listOf(
    "global" to "全局代理", // i18n:skip
    "rule" to "规则分流", // i18n:skip
    "direct" to "全部直连", // i18n:skip
)

/**
 * UI 2.0 网络页: realtime traffic and today's totals from the real core /
 * usage store, the proxy mode switch, and entries into the existing rules,
 * DNS (advanced settings), connection records (activity) and route
 * diagnosis pages. No data is invented here.
 */
@Composable
fun NetworkScreen(
    onRules: () -> Unit,
    onActivity: () -> Unit,
    onOpenPage: (String) -> Unit,
    onDiagnose: () -> Unit,
) {
    val c = Nb.c
    val state by Repo.state.collectAsState()
    val status by Core.status.collectAsState()
    val speed by Core.speed.collectAsState()
    val session by Core.session.collectAsState()
    val scope = rememberCoroutineScope()
    var report by remember { mutableStateOf(UsageReport()) }
    val pageActive = LocalPageActive.current
    LaunchedEffect(status, pageActive) {
        while (pageActive) {
            report = Repo.usage()
            delay(if (status == Status.Started) 5000 else 60000)
        }
    }
    GlassScreen(header = { TopBar(T("网络")) }) { pad ->
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = pad.calculateTopPadding(), bottom = pad.calculateBottomPadding() + 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            NbCard {
                Text(T("实时流量"), style = NbType.section, color = c.muted)
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f)) {
                        Text("↓ " + fmtBytes(speed.down) + "/s", style = NbType.big, color = c.text)
                        Text(T("下载"), style = NbType.small, color = c.muted)
                    }
                    Column(Modifier.weight(1f)) {
                        Text("↑ " + fmtBytes(speed.up) + "/s", style = NbType.big, color = c.text)
                        Text(T("上传"), style = NbType.small, color = c.muted)
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    T("本次连接 ↓ %s · ↑ %s", fmtBytes(session.down), fmtBytes(session.up)),
                    style = NbType.small, color = c.muted,
                )
            }
            NbCard {
                Text(T("今日流量"), style = NbType.section, color = c.muted)
                Spacer(Modifier.height(10.dp))
                Text(fmtBytes(report.today.total), style = NbType.big, color = c.text)
                Text(
                    T("下载 %s · 上传 %s", fmtBytes(report.today.down), fmtBytes(report.today.up)),
                    style = NbType.small, color = c.muted,
                )
            }
            SetGroup(T("代理模式")) {
                Segmented(
                    networkModes.map { T(it.second) },
                    networkModes.indexOfFirst { it.first == state.settings.routeMode }.coerceAtLeast(0),
                    onSelect = { i -> scope.launch { Repo.setRouteMode(networkModes[i].first) } },
                    modifier = Modifier.padding(8.dp), height = 40.dp,
                )
            }
            SetGroup(T("网络管理")) {
                SetNav(T("分流规则"), icon = NbIcons.Route) { onRules() }
                SetLine()
                SetNav(T("DNS 设置"), T("高级设置"), icon = NbIcons.Settings) { onOpenPage(SettingsPages.ADVANCED) }
                SetLine()
                SetNav(T("连接记录"), T("连接 · 应用 · 日志 · 用量"), icon = NbIcons.Activity) { onActivity() }
                SetLine()
                SetNav(T("网络诊断"), T("路由测试"), icon = NbIcons.Bolt) { onDiagnose() }
                SetLine()
                SetNav(T("断流监控"), icon = NbIcons.Activity) { onOpenPage(SettingsPages.STALL) }
            }
        }
    }
}
