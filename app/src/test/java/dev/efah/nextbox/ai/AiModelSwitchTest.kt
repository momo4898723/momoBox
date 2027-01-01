package dev.efah.nextbox.ai

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AiModelSwitchTest {
    private val profiles = listOf(
        AiProfile(1, "Gemini（兼容模式）", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-3.5-flash-lite"),
        AiProfile(2, "DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat"),
    )
    @Test fun intentParsing() {
        assertEquals("DeepSeek", ModelSwitch.switchQuery("切换到DeepSeek"))
        assertEquals("DeepSeek模型", ModelSwitch.switchQuery("换成DeepSeek模型")?.let { it + "模型" })
        assertNotNull(ModelSwitch.switchQuery("把模型换成 deepseek-reasoner"))
        assertNull(ModelSwitch.switchQuery("连接日本节点"))
        assertNull(ModelSwitch.switchQuery("为什么DeepSeek慢？"))
        assertNull(ModelSwitch.switchQuery("切换到香港节点"))
    }
    @Test fun providerOnlyIsMultiple() {
        val m = ModelSwitch.resolve("DeepSeek", profiles)
        assertTrue(m is ModelMatch.Multiple)
        val models = (m as ModelMatch.Multiple).candidates.map { it.model }
        assertEquals(listOf("deepseek-chat", "deepseek-reasoner"), models)
        assertTrue(m.candidates.all { it.profileId == 2L && it.provider == "DeepSeek" })
    }
    @Test fun specificModelIsSingle() {
        val m = ModelSwitch.resolve("deepseek-reasoner", profiles)
        assertTrue(m is ModelMatch.Single)
        assertEquals("deepseek-reasoner", (m as ModelMatch.Single).candidate.model)
    }
    @Test fun noProfileNeverFabricates() {
        val m = ModelSwitch.resolve("Claude", profiles)
        assertTrue(m is ModelMatch.NoProfile)
        assertEquals("Claude", (m as ModelMatch.NoProfile).provider)
    }
    @Test fun unknownIsNone() {
        assertTrue(ModelSwitch.resolve("火星模型", profiles) is ModelMatch.None)
    }
    // Alpha3 红线：用户直接指令 vs AI 自主修复权限区分
    @Test fun userCommandModelSwitchNotBlockedByAutoRepairOff() = runBlocking {
        val st = InMemoryRepairConfigStore(listOf(
            RepairConfig(2, "deepseek-chat", 60, "auto", 1, RepairOwner.USER)))
        val off = { RepairSettings(autoRepairEnabled = false) }
        // 未确认：拒绝，不改
        val denied = RepairExecutor(st, off).execute(RepairActionType.SUGGEST_MODEL_CHANGE,
            RepairConfig(2, "deepseek-reasoner", 60, "auto", 1, RepairOwner.USER),
            explicitUserCommand = true) { true }
        assertNull(denied.tx); assertEquals("deepseek-chat", st.load(2)!!.model)
        // 用户确认的直接指令：自动修复关也执行，复测用新模型
        var verifiedModel = ""
        val out = RepairExecutor(st, off).execute(RepairActionType.SUGGEST_MODEL_CHANGE,
            RepairConfig(2, "deepseek-reasoner", 60, "auto", 1, RepairOwner.USER),
            modelUserConfirmed = true, explicitUserCommand = true) { cfg ->
            verifiedModel = cfg.model; true }
        assertEquals(TxState.COMMITTED, out.tx!!.state)
        assertEquals("deepseek-reasoner", st.load(2)!!.model)
        assertEquals("deepseek-reasoner", verifiedModel)
    }
    @Test fun verifyFailRollsBackModel() = runBlocking {
        val st = InMemoryRepairConfigStore(listOf(
            RepairConfig(2, "deepseek-chat", 60, "auto", 1, RepairOwner.USER)))
        val out = RepairExecutor(st, { RepairSettings() }).execute(
            RepairActionType.SUGGEST_MODEL_CHANGE,
            RepairConfig(2, "deepseek-reasoner", 60, "auto", 1, RepairOwner.USER),
            modelUserConfirmed = true, explicitUserCommand = true) { false }
        assertEquals(TxState.ROLLED_BACK, out.tx!!.state)
        assertEquals("deepseek-chat", st.load(2)!!.model)
    }
    @Test fun autonomousRepairStillBlockedWhenOff() {
        val off = RepairSettings(autoRepairEnabled = false)
        // AI 自主调超时/换模型：关着一律拒绝（确认布尔也不能替代开关）
        assertFalse(AiRepairGuard.authorize(RepairActionType.ADJUST_TIMEOUT, off).allowed)
        assertFalse(AiRepairGuard.authorize(RepairActionType.SUGGEST_MODEL_CHANGE, off,
            modelUserConfirmed = true).allowed)
        // 临时线路重发永远不走用户指令豁免（计费门）
        assertFalse(AiRepairGuard.authorize(RepairActionType.TEMP_ROUTE_PROXY, off,
            explicitUserCommand = true).allowed)
        // 永久线路：用户指令也要单独确认
        assertFalse(AiRepairGuard.authorize(RepairActionType.SET_PERMANENT_ROUTE, off,
            explicitUserCommand = true).allowed)
        assertTrue(AiRepairGuard.authorize(RepairActionType.SET_PERMANENT_ROUTE, off,
            explicitUserCommand = true, permanentRouteConfirmed = true).allowed)
    }
}
