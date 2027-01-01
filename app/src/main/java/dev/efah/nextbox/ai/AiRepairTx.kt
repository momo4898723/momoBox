package dev.efah.nextbox.ai

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.min

/**
 * B组: repair transaction manager (design V1.1 §6). Pure Kotlin, no Android deps.
 *
 * Ownership markers in [RepairConfig.lastModifiedBy]: [RepairOwner.AI] for writes
 * made by a repair tx, [RepairOwner.USER] for manual user writes. Any write must
 * bump configVersion; a version/owner/field mismatch against the tx snapshot is
 * treated as a manual modification and yields ABORTED_CONFLICT — the current
 * (user) value is never overwritten.
 */
object RepairOwner {
    const val AI = "ai-repair"
    const val USER = "user"
    fun isUser(owner: String): Boolean = owner.equals(USER, ignoreCase = true)
}

/** Persistence for repair configs. Implementations must make [cas] atomic. */
interface RepairConfigStore {
    fun load(profileId: Long): RepairConfig?

    /**
     * Compare-and-swap: writes [next] only if the stored config for
     * next.profileId currently has configVersion == [expectedVersion] and
     * next.configVersion > expectedVersion (monotonic). Returns success.
     */
    fun cas(expectedVersion: Long, next: RepairConfig): Boolean
}

class InMemoryRepairConfigStore(initial: Collection<RepairConfig> = emptyList()) : RepairConfigStore {
    private val map = ConcurrentHashMap<Long, RepairConfig>()

    init { initial.forEach { map[it.profileId] = it } }

    override fun load(profileId: Long): RepairConfig? = map[profileId]

    @Synchronized
    override fun cas(expectedVersion: Long, next: RepairConfig): Boolean {
        val cur = map[next.profileId] ?: return false
        if (cur.configVersion != expectedVersion) return false
        if (next.configVersion <= expectedVersion) return false
        map[next.profileId] = next
        return true
    }
}

/**
 * Timeout auto-adjust (design V1.1 §4.2): x1.5 rounded up to a multiple of 5,
 * at least +10s, capped at [RepairLimits.TIMEOUT_MAX_SEC] and at cumulative
 * baseline*2. Only ever increases; null when no increase is allowed.
 */
fun adjustedTimeout(currentSec: Int, baselineSec: Int): Int? {
    if (currentSec < RepairLimits.TIMEOUT_MIN_SEC || baselineSec < RepairLimits.TIMEOUT_MIN_SEC) return null
    val cumulativeCap = baselineSec * 2
    if (currentSec >= RepairLimits.TIMEOUT_MAX_SEC || currentSec >= cumulativeCap) return null
    val scaled = (currentSec * 3 + 1) / 2 // ceil(current * 1.5)
    val rounded = ((scaled + 4) / 5) * 5 // ceil to multiple of 5
    val candidate = maxOf(rounded, currentSec + 10)
    val capped = min(candidate, min(RepairLimits.TIMEOUT_MAX_SEC, cumulativeCap))
    return if (capped > currentSec) capped else null
}

private fun RepairConfig.sameFieldsAs(o: RepairConfig): Boolean =
    profileId == o.profileId && model == o.model && timeoutSec == o.timeoutSec &&
        routePreference == o.routePreference

private fun RepairConfig.sameSnapshotAs(o: RepairConfig): Boolean =
    sameFieldsAs(o) && configVersion == o.configVersion && lastModifiedBy == o.lastModifiedBy

/**
 * State machine: PREPARED -> APPLIED -> VERIFYING -> COMMITTED, or
 * ROLLED_BACK / ABORTED_CONFLICT (FAILED only when the profile vanished).
 * Illegal transitions return the tx unchanged and write nothing.
 *
 * Per-profile exclusion: at most one non-terminal tx per profile (registry),
 * and each operation runs under a per-profile [ReentrantLock] acquired with
 * tryLock — a concurrent operation on the same profile is rejected, never queued.
 */
class RepairTxManager(private val store: RepairConfigStore) {
    private val locks = ConcurrentHashMap<Long, ReentrantLock>()
    private val activeTxByProfile = ConcurrentHashMap<Long, String>()

    private fun lockFor(profileId: Long): ReentrantLock =
        locks.computeIfAbsent(profileId) { ReentrantLock() }

    private fun isTerminal(state: TxState): Boolean =
        state == TxState.COMMITTED || state == TxState.ROLLED_BACK ||
            state == TxState.ABORTED_CONFLICT || state == TxState.FAILED

    /** Clears the per-profile active slot if [tx] owns it. Caller holds the lock. */
    private fun finish(tx: RepairTx): RepairTx {
        if (isTerminal(tx.state)) activeTxByProfile.remove(tx.profileId, tx.id)
        return tx
    }

    /** True if another tx currently owns this profile. Caller holds the lock. */
    private fun ownedByOther(tx: RepairTx): Boolean {
        val active = activeTxByProfile[tx.profileId]
        return active != null && active != tx.id
    }

    /**
     * Snapshot current config as `before` and register a PREPARED tx.
     * [after] supplies the new field values; its configVersion/lastModifiedBy
     * are normalized to before.configVersion+1 / [RepairOwner.AI].
     * Returns null when rejected: profile missing, another tx active/lock busy,
     * no field change, timeout out of range, or ADJUST_TIMEOUT not an increase.
     */
    fun prepare(
        id: String,
        action: RepairActionType,
        after: RepairConfig,
        nowMs: Long,
    ): RepairTx? {
        val lock = lockFor(after.profileId)
        if (!lock.tryLock()) return null
        try {
            if (activeTxByProfile.containsKey(after.profileId)) return null
            val before = store.load(after.profileId) ?: return null
            if (after.sameFieldsAs(before)) return null
            if (after.timeoutSec !in RepairLimits.TIMEOUT_MIN_SEC..RepairLimits.TIMEOUT_MAX_SEC) return null
            if (action == RepairActionType.ADJUST_TIMEOUT && after.timeoutSec <= before.timeoutSec) return null
            val normalizedAfter = after.copy(
                configVersion = before.configVersion + 1,
                lastModifiedBy = RepairOwner.AI,
            )
            val tx = RepairTx(id, after.profileId, action, before, normalizedAfter, TxState.PREPARED, nowMs)
            activeTxByProfile[after.profileId] = id
            return tx
        } finally {
            lock.unlock()
        }
    }

    /** PREPARED -> APPLIED via CAS; any drift from `before` => ABORTED_CONFLICT. */
    fun apply(tx: RepairTx): RepairTx {
        if (tx.state != TxState.PREPARED) return tx
        val lock = lockFor(tx.profileId)
        if (!lock.tryLock()) return tx
        try {
            if (ownedByOther(tx)) return tx
            val cur = store.load(tx.profileId)
                ?: return finish(tx.copy(state = TxState.FAILED))
            // Manual modification after prepare: version moved, owner flipped
            // to user, or fields drifted — never overwrite the user's value.
            if (!cur.sameSnapshotAs(tx.before)) {
                return finish(tx.copy(state = TxState.ABORTED_CONFLICT))
            }
            return if (store.cas(tx.before.configVersion, tx.after)) {
                tx.copy(state = TxState.APPLIED)
            } else {
                finish(tx.copy(state = TxState.ABORTED_CONFLICT))
            }
        } finally {
            lock.unlock()
        }
    }

    /** APPLIED -> VERIFYING, re-checking that our write is still current. */
    fun beginVerify(tx: RepairTx): RepairTx {
        if (tx.state != TxState.APPLIED) return tx
        val lock = lockFor(tx.profileId)
        if (!lock.tryLock()) return tx
        try {
            if (ownedByOther(tx)) return tx
            val cur = store.load(tx.profileId)
                ?: return finish(tx.copy(state = TxState.FAILED))
            if (!cur.sameSnapshotAs(tx.after)) {
                return finish(tx.copy(state = TxState.ABORTED_CONFLICT))
            }
            return tx.copy(state = TxState.VERIFYING)
        } finally {
            lock.unlock()
        }
    }

    /**
     * APPLIED/VERIFYING -> COMMITTED when [verified], else roll back.
     * If the user modified the config meanwhile, ABORTED_CONFLICT either way.
     */
    fun verifyCommit(tx: RepairTx, verified: Boolean): RepairTx {
        if (tx.state != TxState.APPLIED && tx.state != TxState.VERIFYING) return tx
        if (!verified) return rollback(tx)
        val lock = lockFor(tx.profileId)
        if (!lock.tryLock()) return tx
        try {
            if (ownedByOther(tx)) return tx
            val cur = store.load(tx.profileId)
                ?: return finish(tx.copy(state = TxState.FAILED))
            if (!cur.sameSnapshotAs(tx.after)) {
                return finish(tx.copy(state = TxState.ABORTED_CONFLICT))
            }
            return finish(tx.copy(state = TxState.COMMITTED))
        } finally {
            lock.unlock()
        }
    }

    /**
     * PREPARED: nothing was written; ROLLED_BACK if config still equals
     * `before`, else ABORTED_CONFLICT. APPLIED/VERIFYING: CAS back to the
     * `before` fields (version+1, owner ai-repair) only while the current
     * config is provably our `after` write; otherwise ABORTED_CONFLICT.
     */
    fun rollback(tx: RepairTx): RepairTx {
        if (tx.state != TxState.PREPARED && tx.state != TxState.APPLIED &&
            tx.state != TxState.VERIFYING
        ) return tx
        val lock = lockFor(tx.profileId)
        if (!lock.tryLock()) return tx
        try {
            if (ownedByOther(tx)) return tx
            val cur = store.load(tx.profileId)
                ?: return finish(tx.copy(state = TxState.FAILED))
            if (tx.state == TxState.PREPARED) {
                return finish(
                    tx.copy(
                        state = if (cur.sameSnapshotAs(tx.before)) TxState.ROLLED_BACK
                        else TxState.ABORTED_CONFLICT
                    )
                )
            }
            if (!cur.sameSnapshotAs(tx.after)) {
                return finish(tx.copy(state = TxState.ABORTED_CONFLICT))
            }
            val restored = tx.before.copy(
                configVersion = tx.after.configVersion + 1,
                lastModifiedBy = RepairOwner.AI,
            )
            return finish(
                tx.copy(
                    state = if (store.cas(tx.after.configVersion, restored)) TxState.ROLLED_BACK
                    else TxState.ABORTED_CONFLICT
                )
            )
        } finally {
            lock.unlock()
        }
    }

    /**
     * Crash recovery on startup (design V1.1 §6.5). [current] is the config as
     * loaded at startup (null = profile deleted). APPLIED/VERIFYING tx whose
     * `after` write is still current and owned by ai-repair is rolled back to
     * `before`; a user-modified or otherwise unprovable current config is kept
     * and the tx ends ABORTED_CONFLICT. Idempotent for terminal/already-undone tx.
     */
    fun recoverOnStartup(tx: RepairTx, current: RepairConfig?): RepairTx {
        if (isTerminal(tx.state)) return tx
        val lock = lockFor(tx.profileId)
        if (!lock.tryLock()) return tx
        try {
            if (current == null) return finish(tx.copy(state = TxState.FAILED))
            return finish(
                when (tx.state) {
                    TxState.PREPARED -> tx.copy(
                        state = if (current.sameSnapshotAs(tx.before)) TxState.ROLLED_BACK
                        else TxState.ABORTED_CONFLICT
                    )
                    TxState.APPLIED, TxState.VERIFYING -> when {
                        current.sameSnapshotAs(tx.after) &&
                            current.lastModifiedBy == RepairOwner.AI -> {
                            val restored = tx.before.copy(
                                configVersion = tx.after.configVersion + 1,
                                lastModifiedBy = RepairOwner.AI,
                            )
                            tx.copy(
                                state = if (store.cas(tx.after.configVersion, restored))
                                    TxState.ROLLED_BACK else TxState.ABORTED_CONFLICT
                            )
                        }
                        // Already rolled back before the crash: fields back to
                        // `before`, still ai-owned, version beyond `after`.
                        current.sameFieldsAs(tx.before) &&
                            current.lastModifiedBy == RepairOwner.AI &&
                            current.configVersion > tx.after.configVersion ->
                            tx.copy(state = TxState.ROLLED_BACK)
                        // User-modified (owner=user / version moved / unknown
                        // value): keep current, never overwrite.
                        else -> tx.copy(state = TxState.ABORTED_CONFLICT)
                    }
                    else -> tx
                }
            )
        } finally {
            lock.unlock()
        }
    }
}
