package dev.efah.nextbox.ai

/** Permission / privacy guard for 1.2.0 controlled auto-repair (design V1.1
 * §2, §5, §7). Pure Kotlin, no Android deps, never holds key plaintext.
 *
 * Fail-closed: anything not explicitly allowed here is denied. This guard is
 * the tool-layer check; UI confirmation dialogs only supply the boolean
 * confirmations, they cannot bypass it. Manual edits in Settings are the
 * user's own operation and do not go through this channel. */

/** Auto-repair opt-in state. Default OFF (design §2.1): the first repairable
 * fault prompts once; declining is remembered and never re-asked. */
data class RepairSettings(
    val autoRepairEnabled: Boolean = false,
    val promptShown: Boolean = false,
    val promptDeclined: Boolean = false,
)

/** Authorization outcome. [reason] is a stable machine code for UI copy /
 * diagnosis records, not user-facing text:
 * `allowed`, `auto_repair_disabled`, `permanent_route_not_confirmed`,
 * `model_change_not_confirmed`, `body_send_started`, `retry_limit_reached`. */
data class AuthResult(val allowed: Boolean, val reason: String) {
    companion object {
        val ALLOWED = AuthResult(true, "allowed")
        fun denied(reason: String) = AuthResult(false, reason)
    }
}

enum class ToolAccess { READ, WRITE, DENIED }

object AiRepairGuard {

    /** Read-only tools (design §5.1), allowed regardless of auto-repair. */
    val READ_TOOLS: Set<String> = setOf(
        "get_route_state", "get_last_error", "list_profiles_masked",
        "check_connectivity", "get_current_node", "get_latency", "list_nodes_masked",
    )

    /** Writable tools (design §5.2), only while auto-repair is enabled;
     * `set_route_preference` / `set_model` additionally need the per-action
     * user confirmation checked in [authorize]. No other tool may ever be
     * added without design review — in particular nothing that reads/writes
     * key plaintext, nodes, subscriptions, routing or the proxy core. */
    val WRITE_TOOLS: Set<String> = setOf(
        "apply_temp_route", "set_route_preference", "set_timeout", "set_model",
        "switch_node", // 仅用户当次明确指令，见 authorizeTool；自动修复永不调用
    )

    /** Exact-match whitelist lookup. No trimming/case-folding: a name that is
     * not byte-identical to a whitelisted tool is [ToolAccess.DENIED]. */
    fun toolAccess(toolName: String): ToolAccess = when (toolName) {
        in READ_TOOLS -> ToolAccess.READ
        in WRITE_TOOLS -> ToolAccess.WRITE
        else -> ToolAccess.DENIED
    }

    fun isWhitelisted(toolName: String): Boolean =
        toolAccess(toolName) != ToolAccess.DENIED

    fun isReadTool(toolName: String): Boolean =
        toolAccess(toolName) == ToolAccess.READ

    fun isWriteTool(toolName: String): Boolean =
        toolAccess(toolName) == ToolAccess.WRITE

    /** Every action except [RepairActionType.NONE] mutates something (this
     * request's route, or persisted profile config) and is a write. */
    fun isWriteAction(action: RepairActionType): Boolean =
        action != RepairActionType.NONE

    /** True only for the one-time opt-in prompt: a repairable fault (the
     * diagnosis carries a concrete auto action) while auto-repair is still
     * off and the prompt has never been shown nor declined. Once shown or
     * declined it never prompts again (design §2.1, §8.2); enabling in
     * Settings remains available at any time. */
    fun shouldPromptFirstTime(settings: RepairSettings, diagnosis: Diagnosis): Boolean {
        if (settings.autoRepairEnabled) return false
        if (settings.promptShown || settings.promptDeclined) return false
        val action = diagnosis.autoAction ?: return false
        return action != RepairActionType.NONE
    }

    /** Authorize one repair action. Gates, in order:
     * 1. [RepairActionType.NONE] is a no-op, always allowed.
     * 2. Any write action requires auto-repair enabled (design §5.2);
     *    the confirmations below never substitute for the opt-in.
     * 3. [RepairActionType.SET_PERMANENT_ROUTE] requires its own separate
     *    per-action user confirmation, even with auto-repair on (§5.3).
     * 4. Applying [RepairActionType.SUGGEST_MODEL_CHANGE] requires the user
     *    to have picked/confirmed the model; never silent (§4.1). Merely
     *    *suggesting* (showing the picker) is UI, not this apply step.
     * 5. [RepairActionType.TEMP_ROUTE_PROXY] is the only action that resends
     *    the request, so it alone carries the retry gate: forbidden once
     *    [bodySendStarted] (may already be billed, §3.1) and capped at
     *    [RepairLimits.MAX_AUTO_RETRY_PER_REQUEST] per request. Timeout /
     *    model / permanent-route changes affect later requests only and are
     *    not resends, so the retry gate does not apply to them. */
    /** 工具级授权：读工具放行；switch_node 必须用户当次明确指令（自动修复开关
     * 不构成授权、关着也不挡用户自己的指令）；其余写工具需自动修复开启。 */
    fun authorizeTool(toolName: String, settings: RepairSettings,
                      explicitUserCommand: Boolean = false): AuthResult = when (toolAccess(toolName)) {
        ToolAccess.READ -> AuthResult.ALLOWED
        ToolAccess.DENIED -> AuthResult.denied("tool_not_whitelisted")
        ToolAccess.WRITE -> when {
            toolName == "switch_node" ->
                if (explicitUserCommand) AuthResult.ALLOWED else AuthResult.denied("user_command_required")
            settings.autoRepairEnabled -> AuthResult.ALLOWED
            else -> AuthResult.denied("auto_repair_disabled")
        }
    }

    fun authorize(
        action: RepairActionType,
        settings: RepairSettings,
        permanentRouteConfirmed: Boolean = false,
        modelUserConfirmed: Boolean = false,
        bodySendStarted: Boolean = false,
        retriesUsed: Int = 0,
        explicitUserCommand: Boolean = false,
    ): AuthResult {
        if (action == RepairActionType.NONE) return AuthResult.ALLOWED
        // Alpha3: 用户当次直接指令（已确认换模型/调超时）是用户自己的操作，
        // 自动修复开关只管 AI 自主修复，关着不挡用户指令；但确认门不豁免。
        // TEMP_ROUTE_PROXY 是请求重发，永远只走自动修复授权+计费门。
        val userDirect = explicitUserCommand &&
            action != RepairActionType.TEMP_ROUTE_PROXY
        if (!settings.autoRepairEnabled && !userDirect) {
            return AuthResult.denied("auto_repair_disabled")
        }
        when (action) {
            RepairActionType.SET_PERMANENT_ROUTE ->
                if (!permanentRouteConfirmed) {
                    return AuthResult.denied("permanent_route_not_confirmed")
                }
            RepairActionType.SUGGEST_MODEL_CHANGE ->
                if (!modelUserConfirmed) {
                    return AuthResult.denied("model_change_not_confirmed")
                }
            RepairActionType.TEMP_ROUTE_PROXY -> {
                if (bodySendStarted) return AuthResult.denied("body_send_started")
                if (retriesUsed >= RepairLimits.MAX_AUTO_RETRY_PER_REQUEST) {
                    return AuthResult.denied("retry_limit_reached")
                }
            }
            RepairActionType.ADJUST_TIMEOUT, RepairActionType.NONE -> Unit
        }
        return AuthResult.ALLOWED
    }
}

/** Local diagnosis records (design §7): at most
 * [RepairLimits.DIAG_MAX_RECORDS] records and [RepairLimits.DIAG_MAX_AGE_MS]
 * old, oldest evicted first, clearable any time, never uploaded by default.
 *
 * In-memory only; persistence (if any) is the integrator's layer and must
 * store only what [list] returns. Every free-text field is passed through
 * [AiRedact.redact] on the way in, so a record can never carry key plaintext
 * even if an upstream error echoed it. [nowMs] is injectable for tests. */
class DiagRecordStore(
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val records = ArrayList<DiagRecord>() // ascending by atMs

    val size: Int get() = synchronized(lock) { records.size }

    fun add(record: DiagRecord) {
        val safe = record.copy(
            route = AiRedact.redact(record.route),
            outcome = AiRedact.redact(record.outcome),
            detailRedacted = AiRedact.redact(record.detailRedacted),
        )
        synchronized(lock) {
            records.add(safe)
            records.sortBy { it.atMs } // stable: insertion order within a ms
            // Prune against the newest known time so a stale clock cannot
            // keep expired records, and an old record added late expires.
            pruneLocked(maxOf(nowMs(), safe.atMs))
            while (records.size > RepairLimits.DIAG_MAX_RECORDS) {
                records.removeAt(0)
            }
        }
    }

    /** Snapshot copy, oldest first. Expired records are pruned first. */
    fun list(): List<DiagRecord> = synchronized(lock) {
        pruneLocked(nowMs())
        ArrayList(records)
    }

    fun clear() = synchronized(lock) { records.clear() }

    /** Drop records strictly older than the 7-day window ending at
     * [referenceMs]; a record exactly 7 days old is kept. */
    private fun pruneLocked(referenceMs: Long) {
        val cutoff = referenceMs - RepairLimits.DIAG_MAX_AGE_MS
        records.removeAll { it.atMs < cutoff }
    }
}
