package dev.efah.nextbox.ai

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AiToolsTest {
    private val nodes = listOf(
        NodeInfo(1, "Tokyo-01", "JP", "vless", 80),
        NodeInfo(2, "大阪 Osaka", "JP", "trojan", 95),
        NodeInfo(3, "HK-01", "HK", "vless", 40),
        NodeInfo(4, "剩余流量 100GB", "", "", 0, info = true),
    )
    @Test fun multiMatchJapan() {
        val m = NodeMatcher.match("日本", nodes)
        assertTrue(m is NodeMatch.Multiple); assertEquals(2, (m as NodeMatch.Multiple).nodes.size)
    }
    @Test fun singleMatchHongKong() {
        val m = NodeMatcher.match("香港", nodes)
        assertTrue(m is NodeMatch.Single); assertEquals(3L, (m as NodeMatch.Single).node.id)
    }
    @Test fun noMatchAndInfoExcluded() {
        assertTrue(NodeMatcher.match("火星", nodes) is NodeMatch.None)
        assertTrue(NodeMatcher.match("剩余流量", nodes) is NodeMatch.None)
    }
    @Test fun connectQueryParsing() {
        assertEquals("日本", NodeMatcher.connectQuery("连接日本节点"))
        assertEquals("香港", NodeMatcher.connectQuery("帮我切换到香港"))
        assertNull(NodeMatcher.connectQuery("为什么日本节点慢？"))
    }
    @Test fun switchNodeNeedsExplicitCommand() {
        val off = RepairSettings(autoRepairEnabled = false)
        assertFalse(AiRepairGuard.authorizeTool("switch_node", off, false).allowed)
        // 用户明确指令：自动修复关也不挡用户自己的操作
        assertTrue(AiRepairGuard.authorizeTool("switch_node", off, true).allowed)
        // 自动修复开也不能替代用户指令
        assertFalse(AiRepairGuard.authorizeTool("switch_node",
            RepairSettings(autoRepairEnabled = true), false).allowed)
        assertTrue(AiRepairGuard.authorizeTool("get_current_node", off).allowed)
        assertFalse(AiRepairGuard.authorizeTool("read_key_plaintext",
            RepairSettings(autoRepairEnabled = true), true).allowed)
    }
    private fun store() = InMemoryRepairConfigStore(listOf(
        RepairConfig(1, "model-a", 60, "auto", 1, RepairOwner.USER)))
    @Test fun autoRepairOffNeverModifies() = runBlocking {
        val st = store()
        val out = RepairExecutor(st, { RepairSettings() }).execute(
            RepairActionType.ADJUST_TIMEOUT,
            RepairConfig(1, "model-a", 90, "auto", 1, RepairOwner.USER)) { true }
        assertNull(out.tx); assertEquals(60, st.load(1)!!.timeoutSec); assertEquals(1, st.load(1)!!.configVersion)
    }
    @Test fun modelChangeNeedsConfirmThenCommits() = runBlocking {
        val st = store(); val on = { RepairSettings(autoRepairEnabled = true) }
        val denied = RepairExecutor(st, on).execute(RepairActionType.SUGGEST_MODEL_CHANGE,
            RepairConfig(1, "model-b", 60, "auto", 1, RepairOwner.USER)) { true }
        assertNull(denied.tx); assertEquals("model-a", st.load(1)!!.model)
        val out = RepairExecutor(st, on).execute(RepairActionType.SUGGEST_MODEL_CHANGE,
            RepairConfig(1, "model-b", 60, "auto", 1, RepairOwner.USER),
            modelUserConfirmed = true) { cfg -> cfg.model == "model-b" }
        assertEquals(TxState.COMMITTED, out.tx!!.state); assertEquals("model-b", st.load(1)!!.model)
    }
    @Test fun verifyFailRollsBack() = runBlocking {
        val st = store()
        val out = RepairExecutor(st, { RepairSettings(autoRepairEnabled = true) }).execute(
            RepairActionType.ADJUST_TIMEOUT,
            RepairConfig(1, "model-a", 90, "auto", 1, RepairOwner.USER)) { false }
        assertEquals(TxState.ROLLED_BACK, out.tx!!.state)
        assertEquals(60, st.load(1)!!.timeoutSec)
    }
    @Test fun manualEditDuringVerifyWins() = runBlocking {
        val st = store()
        val out = RepairExecutor(st, { RepairSettings(autoRepairEnabled = true) }).execute(
            RepairActionType.ADJUST_TIMEOUT,
            RepairConfig(1, "model-a", 90, "auto", 1, RepairOwner.USER)) { cfg ->
            // 复测期间用户手动改模型（版本+1, owner=user）
            st.cas(cfg.configVersion, cfg.copy(model = "manual", configVersion = cfg.configVersion + 1,
                lastModifiedBy = RepairOwner.USER)); false }
        assertEquals(TxState.ABORTED_CONFLICT, out.tx!!.state)
        assertEquals("manual", st.load(1)!!.model) // 不覆盖手动修改
    }
}
