package dev.efah.nextbox.ai

import android.content.Context
import android.net.VpnService
import dev.efah.nextbox.bg.Box
import dev.efah.nextbox.bg.Status
import dev.efah.nextbox.data.Repo
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** 1.2 Alpha 第二阶段：真实 App 工具层。读工具走 Repo/Box 真实状态；
 * switch_node 只接受用户当次明确指令（AiRepairGuard.authorizeTool），
 * 自动修复永不切节点。节点名只回显给用户本人，不进诊断记录。 */

data class NodeInfo(val id: Long, val name: String, val region: String,
                    val type: String, val latencyMs: Int, val info: Boolean = false)

sealed interface NodeMatch {
    data object None : NodeMatch
    data class Single(val node: NodeInfo) : NodeMatch
    data class Multiple(val nodes: List<NodeInfo>) : NodeMatch
}

object NodeMatcher {
    private val aliases = mapOf(
        "日本" to listOf("jp", "japan", "日本", "东京", "tokyo", "大阪", "osaka"),
        "香港" to listOf("hk", "hong kong", "香港"),
        "台湾" to listOf("tw", "taiwan", "台湾", "台北"),
        "新加坡" to listOf("sg", "singapore", "新加坡", "狮城"),
        "美国" to listOf("us", "usa", "united states", "美国", "洛杉矶", "los angeles", "纽约"),
        "韩国" to listOf("kr", "korea", "韩国", "首尔", "seoul"),
        "英国" to listOf("gb", "uk", "united kingdom", "英国", "伦敦", "london"),
        "德国" to listOf("de", "germany", "德国", "法兰克福"),
        "加拿大" to listOf("ca", "canada", "加拿大"),
        "澳大利亚" to listOf("au", "australia", "澳大利亚", "澳洲", "悉尼"),
    )
    /** 按地区别名/名称关键词匹配真实节点（排除订阅信息条目）。 */
    fun match(query: String, nodes: List<NodeInfo>): NodeMatch {
        val q = query.trim().lowercase().removeSuffix("节点").trim()
        if (q.isEmpty()) return NodeMatch.None
        val keys = aliases.entries.firstOrNull { (k, v) -> q == k || q in v }?.value ?: listOf(q)
        val hits = nodes.filter { n -> !n.info && keys.any { k ->
            n.region.equals(k, true) || n.name.lowercase().contains(k) } }
        return when (hits.size) { 0 -> NodeMatch.None; 1 -> NodeMatch.Single(hits[0])
            else -> NodeMatch.Multiple(hits) }
    }
    /** 聊天指令解析：返回要连接的查询词，或 null（不是切节点指令）。 */
    fun connectQuery(text: String): String? {
        val t = text.trim()
        val m = Regex("^(?:请|帮我)?\\s*(?:连接|切换到|切到|换到|换成|使用)\\s*(.+?)(?:节点)?[。！!？?]?$").find(t)
            ?: return null
        val q = m.groupValues[1].trim().removeSuffix("节点").trim()
        return q.takeIf { it.isNotEmpty() && it.length <= 30 }
    }
    fun isCurrentNodeQuery(t: String) = Regex("当前节点|现在.*节点|用的.*节点|哪个节点").containsMatchIn(t)
    fun isRouteQuery(t: String) = Regex("当前线路|线路状态|路由模式|什么线路|走的什么").containsMatchIn(t)
    fun isLatencyQuery(t: String) = Regex("延迟|测速|测一下.*节点|节点.*快不快").containsMatchIn(t) &&
        !Regex("为什么|怎么|如何").containsMatchIn(t)
}

data class ToolResult(val ok: Boolean, val message: String,
                      val candidates: List<NodeInfo> = emptyList())

object AiTools {
    private fun nodes(): List<NodeInfo> = Repo.allNodes.value.map {
        NodeInfo(it.id, it.name, it.region, it.type,
            Repo.latencies.value[it.id] ?: it.latency, it.info) }

    fun currentNode(): ToolResult {
        val running = Box.runningNode.value
        val selected = Repo.state.value.selectedId
        val id = if (running != 0L) running else selected
        val n = nodes().firstOrNull { it.id == id }
        val status = Box.status.value
        return when {
            n == null -> ToolResult(false, "当前没有选中的节点（连接状态：$status）。先在节点页选一个，或让我连接某地区节点。")
            status == Status.Started -> ToolResult(true,
                "当前节点：${n.name}（${n.type}${if (n.region.isNotBlank()) " · ${n.region}" else ""}），已连接" +
                (Box.via.value.takeIf { it.isNotBlank() }?.let { "，策略成员：$it" } ?: "") +
                latencyText(n))
            else -> ToolResult(true, "已选节点：${n.name}（${n.type}），当前未连接（$status）。" + latencyText(n))
        }
    }
    private fun latencyText(n: NodeInfo) = when {
        n.latencyMs > 0 -> "，最近延迟 ${n.latencyMs}ms"
        n.latencyMs < 0 -> "，最近测速失败"
        else -> "，尚未测速"
    }
    fun routeState(): ToolResult {
        val s = Repo.state.value
        val mode = when (s.settings.routeMode) { "global" -> "全局代理"; "rule" -> "规则分流"
            "direct" -> "全局直连"; else -> s.settings.routeMode }
        return ToolResult(true, "线路：$mode，连接状态 ${Box.status.value}" +
            (if (s.selectedPolicy != 0L) "，使用策略组" else "，使用选中节点") +
            (Box.nodeName.value.takeIf { it.isNotBlank() }?.let { "，运行节点：$it" } ?: "") +
            "。AI 请求线路：自动（国内直连，国外走代理）。")
    }
    /** 真实延迟：触发 App 自己的测速（Repo.testLatency）并等结果。 */
    suspend fun measureLatency(nodeId: Long? = null): ToolResult {
        val id = nodeId ?: Box.runningNode.value.takeIf { it != 0L } ?: Repo.state.value.selectedId
        if (id == 0L) return ToolResult(false, "还没有选中节点，没法测延迟。")
        val job = Repo.testLatency(listOf(id)) ?: return ToolResult(false, "测速未能启动（节点可能不可测）。")
        withTimeoutOrNull(30_000) { job.join() } ?: return ToolResult(false, "测速超时（30 秒），节点可能不通。")
        val n = nodes().firstOrNull { it.id == id }
        val ms = Repo.latencies.value[id] ?: n?.latencyMs ?: 0
        return if (ms > 0) ToolResult(true, "「${n?.name ?: id}」真实延迟 ${ms}ms（刚测）。")
            else ToolResult(false, "「${n?.name ?: id}」测速失败，节点可能不通。")
    }
    /** 用户明确指令切节点：单匹配直接切+连接+复测；多匹配交用户选。 */
    suspend fun connectByQuery(ctx: Context, query: String, settings: RepairSettings): ToolResult {
        val auth = AiRepairGuard.authorizeTool("switch_node", settings, explicitUserCommand = true)
        if (!auth.allowed) return ToolResult(false, "切节点被权限守卫拒绝：${auth.reason}")
        return when (val m = NodeMatcher.match(query, nodes())) {
            NodeMatch.None -> ToolResult(false, "没找到匹配「$query」的节点。换个地区名或节点名试试。")
            is NodeMatch.Multiple -> ToolResult(false,
                "匹配到 ${m.nodes.size} 个「$query」节点，选一个我再切：", m.nodes)
            is NodeMatch.Single -> switchAndVerify(ctx, m.node, settings)
        }
    }
    /** Alpha3 节点完整链路：断开/切换/连接由 Repo.select+Box.reload/start 真实执行，
     * 等 VPN 状态确认跑在目标节点（runningNode 命中且会话已更新，防旧状态假报），
     * 再测真实延迟 + 出口 IP 并核对出口国家与节点地区；任一不符不报成功。 */
    suspend fun switchAndVerify(ctx: Context, node: NodeInfo, settings: RepairSettings): ToolResult {
        val auth = AiRepairGuard.authorizeTool("switch_node", settings, explicitUserCommand = true)
        if (!auth.allowed) return ToolResult(false, "切节点被权限守卫拒绝：${auth.reason}")
        val prevRunning = Box.runningNode.value
        val prevSession = Box.startedAt.value
        val wasStarted = Box.status.value == Status.Started
        if (wasStarted && prevRunning == node.id && Repo.state.value.selectedPolicy == 0L) {
            val lat = measureLatency(node.id); val exit = exitVerify(node)
            return ToolResult(lat.ok && exit.first,
                "已经连在「${node.name}」上，复测：${lat.message} ${exit.second}。")
        }
        Repo.select(node.id).onFailure { return ToolResult(false, "切换失败：${AiRedact.redact(it.message ?: "未知错误")}，原连接未动。") }
        if (Repo.state.value.selectedPolicy != 0L) Repo.usePolicy(0)
        // 等过渡状态落定；Stopped 时真实发起连接（需 VPN 授权）
        val settle = withTimeoutOrNull(25_000) {
            while (true) {
                when (Box.status.value) {
                    Status.Started -> if (Box.runningNode.value == node.id &&
                        (!wasStarted || prevRunning != node.id || Box.startedAt.value != prevSession)) break
                    Status.Stopped -> {
                        if (VpnService.prepare(ctx) != null) return@withTimeoutOrNull "vpn_permission"
                        Box.start(ctx); delay(500)
                    }
                    else -> Unit // Starting/Stopping: 等核心完成断开/重连
                }
                if (Box.error.value != null && Box.status.value == Status.Stopped &&
                    Box.startedAt.value != prevSession) break
                delay(300)
            }; "ok" }
        if (settle == "vpn_permission")
            return ToolResult(false, "已切到「${node.name}」，但还没授予 VPN 权限，请在首页点连接并允许 VPN 后再让我复测。")
        if (settle == null || Box.status.value != Status.Started || Box.runningNode.value != node.id)
            return ToolResult(false, "已切到「${node.name}」并发起连接，但未确认连上该节点（状态 ${Box.status.value}，运行节点 ${Box.nodeName.value.ifBlank { "未知" }}" +
                (Box.error.value?.let { "，错误：${AiRedact.redact(it)}" } ?: "") + "）。未假报成功，可在首页查看或让我重试。")
        val lat = measureLatency(node.id)
        val exit = exitVerify(node)
        val ok = lat.ok && exit.first
        return ToolResult(ok, (if (ok) "已连接「${node.name}」并复测通过：" else "已连上「${node.name}」但复测未全过：") +
            "${lat.message} ${exit.second}。")
    }
    /** 出口复测：失败隔 3 秒重试一次（刚切换首请求最慢）；核对出口国家。 */
    private suspend fun exitVerify(node: NodeInfo): Pair<Boolean, String> {
        var exit = Repo.checkExit().getOrNull()
        if (exit == null || !exit.nodeWorks) { delay(3000); exit = Repo.checkExit().getOrNull() }
        if (exit == null) return false to "出口检测无结果"
        if (!exit.nodeWorks) return false to "出口检测失败（${exit.failed.ifBlank { "未知" }}）"
        val expected = node.region.uppercase().takeIf { it.length == 2 }
        val country = exit.country.uppercase()
        val match = expected == null || country.isBlank() || country == expected ||
            country.contains(expected)
        return match to ("出口 ${exit.country} ${AiDiag.maskIp(exit.ip)}，出口延迟 ${exit.latency}ms" +
            if (match) "" else "，但出口国家与节点地区（$expected）不符")
    }
}

/** B 事务最小闭环执行器：守卫 -> prepare -> 落盘 tx -> apply -> 复测 ->
 * commit/rollback。复测失败自动回滚；手动修改冲突 ABORTED_CONFLICT 不覆盖。 */
class RepairExecutor(private val store: RepairConfigStore,
                     private val settings: () -> RepairSettings,
                     private val persistTx: (RepairTx?) -> Unit = {}) {
    private val txManager = RepairTxManager(store)
    data class Outcome(val tx: RepairTx?, val message: String)
    suspend fun execute(action: RepairActionType, after: RepairConfig,
                        modelUserConfirmed: Boolean = false,
                        permanentRouteConfirmed: Boolean = false,
                        explicitUserCommand: Boolean = false,
                        verify: suspend (RepairConfig) -> Boolean): Outcome {
        val auth = AiRepairGuard.authorize(action, settings(),
            permanentRouteConfirmed = permanentRouteConfirmed,
            modelUserConfirmed = modelUserConfirmed,
            explicitUserCommand = explicitUserCommand)
        if (!auth.allowed) return Outcome(null, "未执行（${auth.reason}）：自动修复关闭或未确认，配置未修改。")
        var tx = txManager.prepare("tx-${System.currentTimeMillis()}", action, after,
            System.currentTimeMillis()) ?: return Outcome(null, "未执行：档案不存在、无变化、超时越界或已有修复进行中。")
        persistTx(tx)
        tx = txManager.apply(tx); persistTx(tx)
        if (tx.state != TxState.APPLIED) { persistTx(null)
            return Outcome(tx, "修复中止（${tx.state}）：检测到手动修改或冲突，已保留当前配置。") }
        tx = txManager.beginVerify(tx)
        val ok = runCatching { verify(tx.after) }.getOrDefault(false)
        tx = txManager.verifyCommit(tx, ok); persistTx(null)
        return Outcome(tx, when (tx.state) {
            TxState.COMMITTED -> "修复已生效并复测通过。"
            TxState.ROLLED_BACK -> "复测未通过，已自动回滚到原配置。"
            TxState.ABORTED_CONFLICT -> "复测期间配置被手动修改，已保留手动修改，未覆盖。"
            else -> "修复结束（${tx.state}）。" })
    }
    /** 崩溃恢复：启动时处理上次未完成的 tx。 */
    fun recover(tx: RepairTx): RepairTx {
        val r = txManager.recoverOnStartup(tx, store.load(tx.profileId))
        persistTx(null); return r
    }
}
