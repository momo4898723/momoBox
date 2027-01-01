package dev.efah.nextbox.ai

import org.junit.Assert.*
import org.junit.Test

class AiRepairGuardTest {

    private val on = RepairSettings(autoRepairEnabled = true)
    private val off = RepairSettings()

    private fun diagnosis(action: RepairActionType?) = Diagnosis(
        category = FaultCategory.CONNECT_FAIL, stage = FaultStage.CONNECT,
        userMessage = "x", retryable = true, mayHaveBilled = false,
        autoAction = action,
    )

    // ---- settings defaults / first-time prompt ----

    @Test fun settingsDefaultOffNeverPrompted() {
        val s = RepairSettings()
        assertFalse(s.autoRepairEnabled)
        assertFalse(s.promptShown)
        assertFalse(s.promptDeclined)
    }

    @Test fun promptOnceOnlyForRepairableFault() {
        assertTrue(AiRepairGuard.shouldPromptFirstTime(
            off, diagnosis(RepairActionType.TEMP_ROUTE_PROXY)))
        assertTrue(AiRepairGuard.shouldPromptFirstTime(
            off, diagnosis(RepairActionType.ADJUST_TIMEOUT)))
        // Not repairable: no action / NONE never prompts.
        assertFalse(AiRepairGuard.shouldPromptFirstTime(off, diagnosis(null)))
        assertFalse(AiRepairGuard.shouldPromptFirstTime(
            off, diagnosis(RepairActionType.NONE)))
        // Already enabled: nothing to ask.
        assertFalse(AiRepairGuard.shouldPromptFirstTime(
            on, diagnosis(RepairActionType.TEMP_ROUTE_PROXY)))
    }

    @Test fun promptNeverRepeatsAfterShownOrDeclined() {
        val d = diagnosis(RepairActionType.TEMP_ROUTE_PROXY)
        assertFalse(AiRepairGuard.shouldPromptFirstTime(
            off.copy(promptShown = true), d))
        assertFalse(AiRepairGuard.shouldPromptFirstTime(
            off.copy(promptDeclined = true), d))
        assertFalse(AiRepairGuard.shouldPromptFirstTime(
            off.copy(promptShown = true, promptDeclined = true), d))
    }

    // ---- authorize: auto-repair opt-in gate ----

    @Test fun writeActionsDeniedWhenAutoRepairOff() {
        for (action in RepairActionType.entries) {
            if (action == RepairActionType.NONE) continue
            // Even with every confirmation granted and no retry spent.
            val r = AiRepairGuard.authorize(action, off,
                permanentRouteConfirmed = true, modelUserConfirmed = true,
                bodySendStarted = false, retriesUsed = 0)
            assertFalse("$action must be denied when off", r.allowed)
            assertEquals("auto_repair_disabled", r.reason)
        }
    }

    @Test fun noneIsNoOpAlwaysAllowed() {
        assertTrue(AiRepairGuard.authorize(RepairActionType.NONE, off).allowed)
        assertTrue(AiRepairGuard.authorize(RepairActionType.NONE, on,
            bodySendStarted = true, retriesUsed = 99).allowed)
    }

    @Test fun tempRouteAndTimeoutAllowedWhenOn() {
        assertTrue(AiRepairGuard.authorize(
            RepairActionType.TEMP_ROUTE_PROXY, on).allowed)
        assertTrue(AiRepairGuard.authorize(
            RepairActionType.ADJUST_TIMEOUT, on).allowed)
    }

    // ---- authorize: separate confirmations ----

    @Test fun permanentRouteNeedsSeparateConfirmEvenWhenOn() {
        val denied = AiRepairGuard.authorize(
            RepairActionType.SET_PERMANENT_ROUTE, on,
            permanentRouteConfirmed = false, modelUserConfirmed = true)
        assertFalse(denied.allowed)
        assertEquals("permanent_route_not_confirmed", denied.reason)
        assertTrue(AiRepairGuard.authorize(
            RepairActionType.SET_PERMANENT_ROUTE, on,
            permanentRouteConfirmed = true).allowed)
    }

    @Test fun modelChangeApplyNeedsUserConfirm() {
        val denied = AiRepairGuard.authorize(
            RepairActionType.SUGGEST_MODEL_CHANGE, on,
            permanentRouteConfirmed = true, modelUserConfirmed = false)
        assertFalse(denied.allowed)
        assertEquals("model_change_not_confirmed", denied.reason)
        assertTrue(AiRepairGuard.authorize(
            RepairActionType.SUGGEST_MODEL_CHANGE, on,
            modelUserConfirmed = true).allowed)
    }

    // ---- authorize: retry / billing gate ----

    @Test fun retryDeniedAfterBodySendStarted() {
        val r = AiRepairGuard.authorize(RepairActionType.TEMP_ROUTE_PROXY, on,
            bodySendStarted = true, retriesUsed = 0)
        assertFalse(r.allowed)
        assertEquals("body_send_started", r.reason)
    }

    @Test fun retryDeniedAtLimit() {
        for (used in listOf(1, 2, 99)) {
            val r = AiRepairGuard.authorize(
                RepairActionType.TEMP_ROUTE_PROXY, on,
                bodySendStarted = false, retriesUsed = used)
            assertFalse("retriesUsed=$used", r.allowed)
            assertEquals("retry_limit_reached", r.reason)
        }
        assertTrue(AiRepairGuard.authorize(
            RepairActionType.TEMP_ROUTE_PROXY, on, retriesUsed = 0).allowed)
    }

    @Test fun nonResendActionsNotBlockedByRetryGate() {
        // Timeout adjust is triggered by a post-body first-byte timeout and
        // only affects later requests; model/permanent changes likewise.
        assertTrue(AiRepairGuard.authorize(RepairActionType.ADJUST_TIMEOUT, on,
            bodySendStarted = true, retriesUsed = 1).allowed)
        assertTrue(AiRepairGuard.authorize(
            RepairActionType.SUGGEST_MODEL_CHANGE, on,
            modelUserConfirmed = true,
            bodySendStarted = true, retriesUsed = 1).allowed)
        assertTrue(AiRepairGuard.authorize(
            RepairActionType.SET_PERMANENT_ROUTE, on,
            permanentRouteConfirmed = true,
            bodySendStarted = true, retriesUsed = 1).allowed)
    }

    // ---- tool whitelist ----

    @Test fun toolWhitelistReadVsWrite() {
        for (t in listOf("get_route_state", "get_last_error",
            "list_profiles_masked", "check_connectivity")) {
            assertEquals(t, ToolAccess.READ, AiRepairGuard.toolAccess(t))
            assertTrue(AiRepairGuard.isReadTool(t))
            assertFalse(AiRepairGuard.isWriteTool(t))
            assertTrue(AiRepairGuard.isWhitelisted(t))
        }
        for (t in listOf("apply_temp_route", "set_route_preference",
            "set_timeout", "set_model")) {
            assertEquals(t, ToolAccess.WRITE, AiRepairGuard.toolAccess(t))
            assertTrue(AiRepairGuard.isWriteTool(t))
            assertFalse(AiRepairGuard.isReadTool(t))
            assertTrue(AiRepairGuard.isWhitelisted(t))
        }
        assertTrue(AiRepairGuard.READ_TOOLS.intersect(AiRepairGuard.WRITE_TOOLS)
            .isEmpty())
    }

    @Test fun nonWhitelistedToolsDenied() {
        for (t in listOf("", "get_api_key", "set_api_key", "read_key",
            "set_node", "set_subscription", "set_routing", "exec", "shell",
            "SET_MODEL", " set_model", "set_model ", "set-model",
            "check_connectivity_p4", "deep_test")) {
            assertEquals("'$t'", ToolAccess.DENIED, AiRepairGuard.toolAccess(t))
            assertFalse(AiRepairGuard.isWhitelisted(t))
        }
    }

    @Test fun writeActionClassification() {
        assertFalse(AiRepairGuard.isWriteAction(RepairActionType.NONE))
        for (a in RepairActionType.entries) {
            if (a != RepairActionType.NONE) {
                assertTrue("$a", AiRepairGuard.isWriteAction(a))
            }
        }
    }

    // ---- DiagRecordStore ----

    private fun record(id: String, atMs: Long, detail: String = "",
        outcome: String = "ok", route: String = "direct") = DiagRecord(
        id = id, atMs = atMs, category = FaultCategory.CONNECT_FAIL,
        stage = FaultStage.CONNECT, httpStatus = null, route = route,
        elapsedMs = 10, action = RepairActionType.TEMP_ROUTE_PROXY,
        outcome = outcome, detailRedacted = detail)

    @Test fun storeCapsAt100EvictingOldest() {
        var now = 1_000_000L
        val store = DiagRecordStore { now }
        for (i in 0 until 150) {
            now = 1_000_000L + i
            store.add(record("r$i", now))
        }
        val list = store.list()
        assertEquals(RepairLimits.DIAG_MAX_RECORDS, list.size)
        assertEquals(100, store.size)
        assertEquals("r50", list.first().id) // oldest 50 evicted
        assertEquals("r149", list.last().id)
    }

    @Test fun storePrunesOlderThan7Days() {
        val day = 24L * 3600 * 1000
        var now = 100 * day
        val store = DiagRecordStore { now }
        store.add(record("fresh", now))
        store.add(record("exactly7d", now - 7 * day)) // boundary: kept
        store.add(record("tooOld", now - 7 * day - 1))
        assertEquals(listOf("exactly7d", "fresh"),
            store.list().map { it.id })
        // Time passing prunes on read too.
        now += day + 1
        assertEquals(listOf("fresh"), store.list().map { it.id })
        now += 7 * day
        assertTrue(store.list().isEmpty())
    }

    @Test fun storeRedactsDetailOutcomeAndRoute() {
        val store = DiagRecordStore { 5_000L }
        store.add(record("r", 5_000L,
            detail = "upstream echoed sk-ABCDEFGH12345678 and " +
                "api_key=abcDEF123456",
            outcome = "Authorization: Bearer abcDEF123456",
            route = "https://x.test/v1?key=abcDEF123456"))
        val r = store.list().single()
        for (field in listOf(r.detailRedacted, r.outcome, r.route)) {
            assertFalse("leaked in: $field", field.contains("abcDEF123456"))
            assertFalse("leaked in: $field",
                field.contains("ABCDEFGH12345678"))
            assertTrue("no marker in: $field", field.contains("[REDACTED]"))
        }
    }

    @Test fun storeClearAndOrderAndCopy() {
        val store = DiagRecordStore { 10_000L }
        store.add(record("b", 9_000L))
        store.add(record("a", 8_000L)) // out of order: sorted by atMs
        assertEquals(listOf("a", "b"), store.list().map { it.id })
        // Returned list is a copy; mutating it must not affect the store.
        (store.list() as MutableList).clear()
        assertEquals(2, store.size)
        store.clear()
        assertEquals(0, store.size)
        assertTrue(store.list().isEmpty())
    }
}
