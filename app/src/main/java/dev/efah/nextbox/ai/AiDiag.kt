package dev.efah.nextbox.ai

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.efah.nextbox.bg.Box
import dev.efah.nextbox.data.Repo
import dev.efah.nextbox.ui.NbButton
import dev.efah.nextbox.ui.NbCard
import dev.efah.nextbox.ui.theme.Nb

/** E3 read-only diagnosis. Whitelist snapshot only: L2 secrets (node
 * passwords/UUIDs, subscription URLs, API keys, full exit IP) are never
 * read, so they cannot be sent. Snapshot is per-request only and is not
 * written into chat history (AiScreen keeps it out of `history`). */
object AiDiag {
    fun maskIp(ip: String): String {
        val p = ip.split('.')
        return if (p.size == 4) "${p[0]}.${p[1]}.${p[2]}.0/24" else ip.take(9) + "…/64"
    }
    /** Redact secrets, strip URLs to host only, truncate, drop control
     * chars (anti-injection). */
    fun sanitize(text: String, max: Int = 200): String =
        AiRedact.redact(text)
            .replace(Regex("(?i)</?diag>"), " ")
            .replace(Regex("\\b(\\d{1,3}\\.\\d{1,3}\\.\\d{1,3})\\.\\d{1,3}\\b"), "$1.0/24")
            .replace(Regex("https?://([^/\\s]+)\\S*"), "https://$1/…")
            .replace(Regex("[\\p{Cc}]"), " ").take(max)

    fun snapshot(includeL1: Boolean): String {
        val state = Repo.state.value; val s = state.settings
        val lines = mutableListOf<String>()
        lines += "连接状态: ${Box.status.value}"
        lines += "代理模式(routeMode): ${s.routeMode}"
        lines += "VPN运行: ${SocketProtectorRegistry.vpnRunning}"
        lines += "IPv6启用: ${s.enableIpv6}"
        lines += "当前速度 up/down B/s: ${Box.speed.value.up}/${Box.speed.value.down}"
        lines += "本次会话流量 up/down B: ${Box.session.value.up}/${Box.session.value.down}"
        lines += "核心连接数: ${Box.core.value.connections}"
        val latency = Repo.latencies.value[Box.runningNode.value]
        lines += "当前节点延迟ms: ${latency?.toString() ?: "未采集"}"
        lines += "节点总数: ${Repo.allNodes.value.size}，分组数: ${state.groups.size}，规则数: ${s.rules.size}"
        if (includeL1) {
            lines += "当前节点名: ${sanitize(Box.nodeName.value, 60).ifEmpty { "未采集" }}"
            lines += "策略成员: ${sanitize(Box.via.value, 60).ifEmpty { "无" }}"
            lines += "最近错误: ${sanitize(Box.error.value ?: "无")}"
            lines += "无可用节点提示: ${sanitize(Box.noNode.value ?: "无")}"
            lines += "DNS解析方式: ${s.bypassResolve}"
        } else {
            lines += "（L1 敏感状态未授权，未附带节点名/错误详情）"
        }
        return lines.joinToString("\n")
    }
}

@Composable
fun AiDiagSection(onAsk: (String) -> Unit) {
    var includeL1 by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<String?>(null) }
    NbCard(Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("只读网络诊断（证据卡）", color = Nb.c.text)
            Text("只读快照，不修改配置/不切换节点/不改变分流。快照仅本次请求使用，不进聊天历史。", color = Nb.c.muted)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("附带 L1 敏感状态（节点名/错误）", color = Nb.c.text)
                Switch(includeL1, { includeL1 = it })
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NbButton("预览将发送数据", { preview = AiDiag.snapshot(includeL1) })
                NbButton("开始诊断", { onAsk(AiDiag.snapshot(includeL1)) })
            }
            preview?.let { Text(it, color = Nb.c.muted) }
        }
    }
}
