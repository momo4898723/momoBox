package dev.efah.nextbox.ai

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Integrator persistence: settings + redacted diag records only (no keys). */
object AiRepairStore {
    private const val PREFS = "ai_repair"
    private val json = Json { ignoreUnknownKeys = true }
    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun settings(ctx: Context): RepairSettings = prefs(ctx).run {
        RepairSettings(getBoolean("enabled", false), getBoolean("shown", false), getBoolean("declined", false))
    }
    fun saveSettings(ctx: Context, s: RepairSettings) {
        prefs(ctx).edit().putBoolean("enabled", s.autoRepairEnabled)
            .putBoolean("shown", s.promptShown).putBoolean("declined", s.promptDeclined).commit()
    }
    @Serializable private data class Rec(val id: String, val atMs: Long, val category: String,
        val stage: String, val httpStatus: Int?, val route: String, val elapsedMs: Long,
        val action: String?, val outcome: String, val detail: String)
    fun records(ctx: Context): List<DiagRecord> {
        val raw = prefs(ctx).getString("records", null) ?: return emptyList()
        val list = runCatching { json.decodeFromString<List<Rec>>(raw) }.getOrDefault(emptyList())
        val cutoff = System.currentTimeMillis() - RepairLimits.DIAG_MAX_AGE_MS
        return list.filter { it.atMs >= cutoff }.takeLast(RepairLimits.DIAG_MAX_RECORDS).map {
            DiagRecord(it.id, it.atMs, runCatching { FaultCategory.valueOf(it.category) }.getOrDefault(FaultCategory.UNKNOWN),
                runCatching { FaultStage.valueOf(it.stage) }.getOrDefault(FaultStage.UNKNOWN),
                it.httpStatus, it.route, it.elapsedMs,
                it.action?.let { a -> runCatching { RepairActionType.valueOf(a) }.getOrNull() }, it.outcome, it.detail)
        }
    }
    fun addRecord(ctx: Context, r: DiagRecord) {
        val store = DiagRecordStore(); records(ctx).forEach(store::add); store.add(r)
        val recs = store.list().map { Rec(it.id, it.atMs, it.category.name, it.stage.name, it.httpStatus,
            it.route, it.elapsedMs, it.action?.name, it.outcome, it.detailRedacted) }
        prefs(ctx).edit().putString("records", json.encodeToString(recs)).commit()
    }
    fun clearRecords(ctx: Context) { prefs(ctx).edit().remove("records").commit() }

    // 未完成修复事务落盘（崩溃恢复用）；不含 Key
    @Serializable private data class Cfg(val profileId: Long, val model: String, val timeoutSec: Int,
        val routePreference: String, val configVersion: Long, val lastModifiedBy: String)
    @Serializable private data class TxRec(val id: String, val profileId: Long, val action: String,
        val before: Cfg, val after: Cfg, val state: String, val createdAtMs: Long)
    private fun cfg(c: RepairConfig) = Cfg(c.profileId, c.model, c.timeoutSec, c.routePreference, c.configVersion, c.lastModifiedBy)
    private fun cfg(c: Cfg) = RepairConfig(c.profileId, c.model, c.timeoutSec, c.routePreference, c.configVersion, c.lastModifiedBy)
    fun saveTx(ctx: Context, tx: RepairTx?) {
        val e = prefs(ctx).edit()
        if (tx == null) e.remove("pending_tx") else e.putString("pending_tx", json.encodeToString(
            TxRec(tx.id, tx.profileId, tx.action.name, cfg(tx.before), cfg(tx.after), tx.state.name, tx.createdAtMs)))
        e.commit()
    }
    fun pendingTx(ctx: Context): RepairTx? = prefs(ctx).getString("pending_tx", null)?.let { raw ->
        runCatching { val r = json.decodeFromString<TxRec>(raw)
            RepairTx(r.id, r.profileId, RepairActionType.valueOf(r.action), cfg(r.before), cfg(r.after),
                TxState.valueOf(r.state), r.createdAtMs) }.getOrNull() }
}
