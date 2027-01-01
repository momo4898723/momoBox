package dev.efah.nextbox.ai

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class AiRepairTxTest {
    private fun base(version: Long = 3, owner: String = RepairOwner.USER, timeout: Int = 30) =
        RepairConfig(1L, "model-a", timeout, "auto", version, owner)

    private fun after(timeout: Int = 45) =
        RepairConfig(1L, "model-a", timeout, "auto", 0, "ignored")

    /** Simulates a manual user edit through the same CAS the settings UI uses. */
    private fun userEdit(store: RepairConfigStore, timeout: Int) {
        val cur = store.load(1L)!!
        assertTrue(
            store.cas(
                cur.configVersion,
                cur.copy(timeoutSec = timeout, configVersion = cur.configVersion + 1, lastModifiedBy = RepairOwner.USER),
            )
        )
    }

    @Test fun commitHappyPath() {
        val store = InMemoryRepairConfigStore(listOf(base()))
        val mgr = RepairTxManager(store)
        val tx = mgr.prepare("tx1", RepairActionType.ADJUST_TIMEOUT, after(), 1000)!!
        assertEquals(TxState.PREPARED, tx.state)
        assertEquals(4L, tx.after.configVersion)
        assertEquals(RepairOwner.AI, tx.after.lastModifiedBy)
        val applied = mgr.apply(tx)
        assertEquals(TxState.APPLIED, applied.state)
        assertEquals(45, store.load(1L)!!.timeoutSec)
        val verifying = mgr.beginVerify(applied)
        assertEquals(TxState.VERIFYING, verifying.state)
        val committed = mgr.verifyCommit(verifying, verified = true)
        assertEquals(TxState.COMMITTED, committed.state)
        assertEquals(45, store.load(1L)!!.timeoutSec)
        // Terminal: further transitions are no-ops, profile free for a new tx.
        assertEquals(TxState.COMMITTED, mgr.rollback(committed).state)
        assertNotNull(mgr.prepare("tx2", RepairActionType.ADJUST_TIMEOUT, after(60), 2000))
    }

    @Test fun verifyFailureRollsBack() {
        val store = InMemoryRepairConfigStore(listOf(base()))
        val mgr = RepairTxManager(store)
        val tx = mgr.prepare("tx1", RepairActionType.ADJUST_TIMEOUT, after(), 0)!!
        val applied = mgr.apply(tx)
        val rolled = mgr.verifyCommit(applied, verified = false)
        assertEquals(TxState.ROLLED_BACK, rolled.state)
        val cur = store.load(1L)!!
        assertEquals(30, cur.timeoutSec)
        assertEquals(5L, cur.configVersion) // monotonic: 3 -> 4 (apply) -> 5 (rollback)
        assertEquals(RepairOwner.AI, cur.lastModifiedBy)
    }

    @Test fun manualEditAfterPrepareConflictsAndIsKept() {
        val store = InMemoryRepairConfigStore(listOf(base()))
        val mgr = RepairTxManager(store)
        val tx = mgr.prepare("tx1", RepairActionType.ADJUST_TIMEOUT, after(), 0)!!
        userEdit(store, timeout = 99)
        val result = mgr.apply(tx)
        assertEquals(TxState.ABORTED_CONFLICT, result.state)
        assertEquals(99, store.load(1L)!!.timeoutSec) // user value never overwritten
    }

    @Test fun manualEditAfterApplyBlocksCommitAndRollback() {
        val store = InMemoryRepairConfigStore(listOf(base()))
        val mgr = RepairTxManager(store)
        val tx = mgr.prepare("tx1", RepairActionType.ADJUST_TIMEOUT, after(), 0)!!
        val applied = mgr.apply(tx)
        userEdit(store, timeout = 99)
        assertEquals(TxState.ABORTED_CONFLICT, mgr.verifyCommit(applied, verified = true).state)
        assertEquals(99, store.load(1L)!!.timeoutSec)

        val store2 = InMemoryRepairConfigStore(listOf(base()))
        val mgr2 = RepairTxManager(store2)
        val tx2 = mgr2.prepare("tx1", RepairActionType.ADJUST_TIMEOUT, after(), 0)!!
        val applied2 = mgr2.apply(tx2)
        userEdit(store2, timeout = 99)
        assertEquals(TxState.ABORTED_CONFLICT, mgr2.rollback(applied2).state)
        assertEquals(99, store2.load(1L)!!.timeoutSec)
    }

    @Test fun concurrentTxOnSameProfileRejected() {
        val store = InMemoryRepairConfigStore(
            listOf(base(), base().copy(profileId = 2L))
        )
        val mgr = RepairTxManager(store)
        assertNotNull(mgr.prepare("tx1", RepairActionType.ADJUST_TIMEOUT, after(), 0))
        // Second tx for same profile rejected while first is non-terminal...
        assertNull(mgr.prepare("tx2", RepairActionType.ADJUST_TIMEOUT, after(60), 0))
        // ...but a different profile is unaffected.
        assertNotNull(
            mgr.prepare("tx3", RepairActionType.ADJUST_TIMEOUT, after().copy(profileId = 2L), 0)
        )
    }

    @Test fun concurrentOperationRejectedByTryLock() {
        val inner = InMemoryRepairConfigStore(listOf(base()))
        val enteredCas = CountDownLatch(1)
        val releaseCas = CountDownLatch(1)
        val blocking = object : RepairConfigStore {
            override fun load(profileId: Long) = inner.load(profileId)
            override fun cas(expectedVersion: Long, next: RepairConfig): Boolean {
                enteredCas.countDown()
                releaseCas.await(5, TimeUnit.SECONDS)
                return inner.cas(expectedVersion, next)
            }
        }
        val mgr = RepairTxManager(blocking)
        val tx = mgr.prepare("tx1", RepairActionType.ADJUST_TIMEOUT, after(), 0)!!
        val appliedRef = AtomicReference<RepairTx>()
        val t = Thread { appliedRef.set(mgr.apply(tx)) }
        t.start()
        assertTrue(enteredCas.await(5, TimeUnit.SECONDS))
        // While apply holds the per-profile lock, a concurrent op is rejected
        // (prepare -> null) instead of interleaving.
        assertNull(mgr.prepare("tx2", RepairActionType.ADJUST_TIMEOUT, after(60), 0))
        releaseCas.countDown()
        t.join(5000)
        assertEquals(TxState.APPLIED, appliedRef.get().state)
    }

    @Test fun adjustedTimeoutCaps() {
        assertEquals(45, adjustedTimeout(30, 30)) // x1.5
        assertEquals(70, adjustedTimeout(45, 60)) // 67.5 -> ceil to 70
        assertEquals(60, adjustedTimeout(45, 30)) // cumulative cap baseline*2
        assertEquals(90, adjustedTimeout(60, 60))
        assertEquals(180, adjustedTimeout(120, 120)) // hard cap
        assertEquals(180, adjustedTimeout(170, 170))
        assertEquals(20, adjustedTimeout(10, 10)) // min +10, capped at baseline*2
        assertNull(adjustedTimeout(180, 180)) // at max
        assertNull(adjustedTimeout(60, 30)) // at cumulative cap
        assertNull(adjustedTimeout(90, 30)) // beyond cumulative cap: never decreases
        assertNull(adjustedTimeout(0, 30))
        assertNull(adjustedTimeout(30, 0))
    }

    @Test fun prepareRejectsNonIncreaseAndNoChange() {
        val store = InMemoryRepairConfigStore(listOf(base()))
        val mgr = RepairTxManager(store)
        assertNull(mgr.prepare("a", RepairActionType.ADJUST_TIMEOUT, after(30), 0)) // no change
        assertNull(mgr.prepare("b", RepairActionType.ADJUST_TIMEOUT, after(20), 0)) // decrease
        assertNull(mgr.prepare("c", RepairActionType.ADJUST_TIMEOUT, after(999), 0)) // out of range
        assertNull(mgr.prepare("d", RepairActionType.ADJUST_TIMEOUT, after().copy(profileId = 9L), 0))
    }

    @Test fun recoveryRollsBackAppliedTx() {
        // Crash after APPLIED: store still holds our after-write.
        val before = base()
        val afterCfg = before.copy(timeoutSec = 45, configVersion = 4, lastModifiedBy = RepairOwner.AI)
        val store = InMemoryRepairConfigStore(listOf(afterCfg))
        val mgr = RepairTxManager(store) // fresh manager, as after restart
        val tx = RepairTx("tx1", 1L, RepairActionType.ADJUST_TIMEOUT, before, afterCfg, TxState.APPLIED, 0)
        val recovered = mgr.recoverOnStartup(tx, store.load(1L))
        assertEquals(TxState.ROLLED_BACK, recovered.state)
        val cur = store.load(1L)!!
        assertEquals(30, cur.timeoutSec)
        assertEquals(5L, cur.configVersion)
        // Idempotent: recovering the terminal tx again changes nothing.
        assertEquals(TxState.ROLLED_BACK, mgr.recoverOnStartup(recovered, store.load(1L)).state)
        assertEquals(5L, store.load(1L)!!.configVersion)
    }

    @Test fun recoveryKeepsUserModifiedConfig() {
        val before = base()
        val afterCfg = before.copy(timeoutSec = 45, configVersion = 4, lastModifiedBy = RepairOwner.AI)
        val userCfg = afterCfg.copy(timeoutSec = 99, configVersion = 5, lastModifiedBy = RepairOwner.USER)
        val store = InMemoryRepairConfigStore(listOf(userCfg))
        val mgr = RepairTxManager(store)
        val tx = RepairTx("tx1", 1L, RepairActionType.ADJUST_TIMEOUT, before, afterCfg, TxState.VERIFYING, 0)
        val recovered = mgr.recoverOnStartup(tx, store.load(1L))
        assertEquals(TxState.ABORTED_CONFLICT, recovered.state)
        assertEquals(99, store.load(1L)!!.timeoutSec) // user value kept
        assertEquals(5L, store.load(1L)!!.configVersion)
    }

    @Test fun recoveryPreparedAndDeletedProfile() {
        val before = base()
        val afterCfg = before.copy(timeoutSec = 45, configVersion = 4, lastModifiedBy = RepairOwner.AI)
        val tx = RepairTx("tx1", 1L, RepairActionType.ADJUST_TIMEOUT, before, afterCfg, TxState.PREPARED, 0)

        val store = InMemoryRepairConfigStore(listOf(before))
        val mgr = RepairTxManager(store)
        assertEquals(TxState.ROLLED_BACK, mgr.recoverOnStartup(tx, store.load(1L)).state)
        assertEquals(3L, store.load(1L)!!.configVersion) // nothing written

        val userCfg = before.copy(timeoutSec = 99, configVersion = 4, lastModifiedBy = RepairOwner.USER)
        val store2 = InMemoryRepairConfigStore(listOf(userCfg))
        assertEquals(
            TxState.ABORTED_CONFLICT,
            RepairTxManager(store2).recoverOnStartup(tx, store2.load(1L)).state,
        )
        assertEquals(99, store2.load(1L)!!.timeoutSec)

        assertEquals(TxState.FAILED, RepairTxManager(store).recoverOnStartup(tx, null).state)
    }

    @Test fun casSemantics() {
        val store = InMemoryRepairConfigStore(listOf(base()))
        assertFalse(store.cas(2, base(version = 3))) // expected mismatch
        assertFalse(store.cas(3, base(version = 3))) // version must increase
        assertTrue(store.cas(3, base(version = 4, timeout = 45)))
        assertEquals(45, store.load(1L)!!.timeoutSec)
        assertFalse(store.cas(3, base(version = 4))) // stale expected
    }
}
