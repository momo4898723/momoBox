package dev.efah.nextbox.ai

/** FROZEN 1.2.0 Alpha interface (521 integration). Modules A-D code against
 * this file only; changing it requires integrator approval. Pure Kotlin. */

enum class FaultStage { DNS, CONNECT, TLS, WAIT_FIRST_BYTE, STREAMING, HTTP, CONFIG, UNKNOWN }

enum class FaultCategory {
    CONFIG_INVALID, MODEL_NOT_FOUND, MODEL_UNAVAILABLE, KEY_INVALID, PERMISSION_DENIED,
    QUOTA_EXCEEDED, REGION_BLOCKED, RATE_LIMITED, PROVIDER_ERROR, REQUEST_INVALID,
    DNS_FAIL, CONNECT_FAIL, TLS_FAIL, TIMEOUT, STREAM_INTERRUPTED, CANCELLED, UNKNOWN
}

/** Structured provider error fields; message is untrusted, never for classification. */
data class StructuredError(val code: String? = null, val type: String? = null,
    val status: String? = null, val param: String? = null)

data class FaultInput(val stage: FaultStage, val httpStatus: Int? = null,
    val error: StructuredError = StructuredError(), val bodySendStarted: Boolean = false,
    val responseReceived: Boolean = false, val cancelled: Boolean = false,
    val elapsedMs: Long = 0, val route: String = "unknown")

data class Diagnosis(val category: FaultCategory, val stage: FaultStage,
    val userMessage: String, val retryable: Boolean, val mayHaveBilled: Boolean,
    val autoAction: RepairActionType? = null)

enum class RepairActionType { TEMP_ROUTE_PROXY, ADJUST_TIMEOUT, SUGGEST_MODEL_CHANGE,
    SET_PERMANENT_ROUTE, NONE }

enum class TxState { PREPARED, APPLIED, VERIFYING, COMMITTED, ROLLED_BACK, ABORTED_CONFLICT, FAILED }

/** Config snapshot for tx; never contains key plaintext. */
data class RepairConfig(val profileId: Long, val model: String, val timeoutSec: Int,
    val routePreference: String, val configVersion: Long, val lastModifiedBy: String)

data class RepairTx(val id: String, val profileId: Long, val action: RepairActionType,
    val before: RepairConfig, val after: RepairConfig, val state: TxState,
    val createdAtMs: Long)

data class DiagRecord(val id: String, val atMs: Long, val category: FaultCategory,
    val stage: FaultStage, val httpStatus: Int?, val route: String, val elapsedMs: Long,
    val action: RepairActionType?, val outcome: String, val detailRedacted: String = "")

data class ModelOption(val id: String, val priceNote: String = "价格未知")

object RepairLimits {
    const val TIMEOUT_MIN_SEC = 5
    const val TIMEOUT_MAX_SEC = 180
    const val DIAG_MAX_RECORDS = 100
    const val DIAG_MAX_AGE_MS = 7L * 24 * 3600 * 1000
    const val MAX_AUTO_RETRY_PER_REQUEST = 1
}
