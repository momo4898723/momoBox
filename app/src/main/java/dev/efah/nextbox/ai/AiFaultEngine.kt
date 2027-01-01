package dev.efah.nextbox.ai

/**
 * 1.2.0 A组：确定性故障诊断引擎（纯 Kotlin，无 Android 依赖）。
 *
 * 规则（设计 V1.1 §3.2/§3.3 + A组任务书）：
 * - 分类只用结构化字段，优先级 code > type > status > param > HTTP 状态码；
 *   自由文本 message 不在 [FaultInput] 中，永不参与分类。
 * - 404 靠结构化字段区分模型问题与接口路径问题；403 靠结构化字段区分
 *   Key/权限/额度/区域，无结构化证据时归 UNKNOWN，不误判。
 * - 结构化结论与 HTTP 状态码冲突（如 404 + invalid_api_key）归 UNKNOWN，不自动修复。
 * - 自动重试仅当正文未开始发送（!bodySendStarted）且为网络/超时类，
 *   动作 TEMP_ROUTE_PROXY；已可能计费、429、一切 4xx/5xx 永不自动重试。
 */
object AiFaultEngine {

    fun diagnose(input: FaultInput): Diagnosis {
        val billed = input.bodySendStarted || input.responseReceived
        if (input.cancelled) {
            return diag(input, FaultCategory.CANCELLED, "已停止本次请求。", mayHaveBilled = billed)
        }
        return when (input.stage) {
            FaultStage.CONFIG ->
                diag(input, FaultCategory.CONFIG_INVALID, "配置不对，请检查接口地址和填写内容。")
            FaultStage.DNS -> network(input, FaultCategory.DNS_FAIL,
                "网络解析失败，找不到服务商地址。")
            FaultStage.CONNECT -> network(input, FaultCategory.CONNECT_FAIL,
                "连不上服务商，请检查网络或换条线路。")
            FaultStage.TLS -> network(input, FaultCategory.TLS_FAIL,
                "安全连接失败，请检查网络和接口地址。")
            FaultStage.WAIT_FIRST_BYTE -> timeout(input)
            FaultStage.STREAMING ->
                diag(input, FaultCategory.STREAM_INTERRUPTED,
                    "回复中断了，已收到的部分会保留。", mayHaveBilled = billed)
            FaultStage.HTTP, FaultStage.UNKNOWN -> http(input)
        }
    }

    /** 网络类（DNS/连接/TLS）：正文未发送才可临时换线路自动重试一次。 */
    private fun network(input: FaultInput, category: FaultCategory, message: String): Diagnosis {
        val retryable = !input.bodySendStarted && !input.responseReceived
        return diag(input, category, message, retryable = retryable,
            mayHaveBilled = input.bodySendStarted || input.responseReceived,
            autoAction = if (retryable) RepairActionType.TEMP_ROUTE_PROXY else null)
    }

    private fun timeout(input: FaultInput): Diagnosis {
        val retryable = !input.bodySendStarted && !input.responseReceived
        return diag(input, FaultCategory.TIMEOUT,
            if (retryable) "连接超时，可以换条线路再试。" else "服务商响应太慢，已停止，可手动重发。",
            retryable = retryable,
            mayHaveBilled = input.bodySendStarted || input.responseReceived,
            autoAction = when {
                retryable -> RepairActionType.TEMP_ROUTE_PROXY
                else -> RepairActionType.ADJUST_TIMEOUT
            })
    }

    private fun http(input: FaultInput): Diagnosis {
        val status = input.httpStatus
        // 优先级：code > type > status > param > HTTP。先命中且可映射者决定子类。
        val mapped = mapStructured(norm(input.error.code))
            ?: mapStructured(norm(input.error.type))
            ?: mapStructured(norm(input.error.status))
            ?: mapParam(norm(input.error.param), status)
        if (mapped != null) {
            if (status != null && !consistent(mapped, status)) {
                return unknown(input)
            }
            return forCategory(input, mapped)
        }
        // 无结构化证据：只对语义单一的状态码下结论，403 不猜子类。
        return when {
            status == null -> unknown(input)
            status == 401 -> forCategory(input, FaultCategory.KEY_INVALID)
            status == 402 -> forCategory(input, FaultCategory.QUOTA_EXCEEDED)
            status == 403 -> unknown(input)
            status == 404 -> diag(input, FaultCategory.CONFIG_INVALID,
                "接口地址可能不对，请核对服务商地址。")
            status == 408 -> timeout(input)
            status == 429 -> forCategory(input, FaultCategory.RATE_LIMITED)
            status in 300..399 -> diag(input, FaultCategory.CONFIG_INVALID,
                "接口地址可能需要更新，请核对服务商地址。")
            status in 400..499 -> forCategory(input, FaultCategory.REQUEST_INVALID)
            status in 500..599 -> forCategory(input, FaultCategory.PROVIDER_ERROR)
            else -> unknown(input)
        }
    }

    private fun forCategory(input: FaultInput, category: FaultCategory): Diagnosis {
        val billed = when (category) {
            // 服务端错误/超时/中断：正文已发或已收到响应即可能已计费。
            FaultCategory.PROVIDER_ERROR, FaultCategory.TIMEOUT,
            FaultCategory.STREAM_INTERRUPTED, FaultCategory.MODEL_UNAVAILABLE ->
                input.bodySendStarted || input.responseReceived
            // 明确的 4xx 拒绝（Key/额度/限流/模型不存在等）视为未计费。
            else -> false
        }
        val message = when (category) {
            FaultCategory.MODEL_NOT_FOUND -> "这个模型不可用，请选择其他模型。"
            FaultCategory.MODEL_UNAVAILABLE -> "这个模型暂时不可用，请稍后再试或换个模型。"
            FaultCategory.KEY_INVALID -> "Key 无效，请重新填一次。"
            FaultCategory.PERMISSION_DENIED -> "这个 Key 没有使用权限，请检查服务商账号。"
            FaultCategory.QUOTA_EXCEEDED -> "额度不足，请到服务商处充值或换个 Key。"
            FaultCategory.REGION_BLOCKED -> "当前区域不可用，请换条线路或换个服务商。"
            FaultCategory.RATE_LIMITED -> "服务商正在排队，请稍后重试。"
            FaultCategory.PROVIDER_ERROR -> "服务商暂时异常，稍后再发。"
            FaultCategory.REQUEST_INVALID -> "请求内容有问题，请检查模型和填写内容。"
            FaultCategory.CONFIG_INVALID -> "配置不对，请检查接口地址和填写内容。"
            else -> "服务商返回了无法识别的错误，详情见诊断记录。"
        }
        val action = when (category) {
            FaultCategory.MODEL_NOT_FOUND, FaultCategory.MODEL_UNAVAILABLE ->
                RepairActionType.SUGGEST_MODEL_CHANGE
            else -> null
        }
        // 429/4xx/5xx 一律不自动重试（重试只走 network/timeout 且未发送正文的路径）。
        return diag(input, category, message, mayHaveBilled = billed, autoAction = action)
    }

    private fun unknown(input: FaultInput): Diagnosis {
        val billed = (input.httpStatus ?: 0) in 500..599 &&
            (input.bodySendStarted || input.responseReceived)
        return diag(input, FaultCategory.UNKNOWN,
            "服务商返回了无法识别的错误，详情见诊断记录。", mayHaveBilled = billed)
    }

    private fun diag(input: FaultInput, category: FaultCategory, message: String,
        retryable: Boolean = false, mayHaveBilled: Boolean = false,
        autoAction: RepairActionType? = null) = Diagnosis(
        category = category, stage = input.stage, userMessage = message,
        retryable = retryable, mayHaveBilled = mayHaveBilled, autoAction = autoAction)

    /** 形态校验（§3.3）：不合规或纯数字（HTTP 镜像）视为缺失。 */
    private fun norm(value: String?): String? {
        val v = value?.trim()?.lowercase() ?: return null
        if (v.isEmpty() || v.length > 64) return null
        if (!v.all { it.isLetterOrDigit() || it == '_' || it == '.' || it == '-' }) return null
        if (v.all { it.isDigit() }) return null
        return v
    }

    /** 结构化值映射（白名单 + 结构化字段内的关键词；从不看自由文本）。 */
    private fun mapStructured(v: String?): FaultCategory? {
        if (v == null) return null
        return when {
            v.contains("model") && (v.contains("unavailable") || v.contains("not_available") ||
                v.contains("overloaded") || v.contains("capacity")) ->
                FaultCategory.MODEL_UNAVAILABLE
            v.contains("model") -> FaultCategory.MODEL_NOT_FOUND
            v.contains("quota") || v.contains("resource_exhausted") ||
                v.contains("insufficient_balance") || v.contains("billing") ->
                FaultCategory.QUOTA_EXCEEDED
            v.contains("rate_limit") || v.contains("too_many_requests") ||
                v.contains("throttl") -> FaultCategory.RATE_LIMITED
            v.contains("unsupported_country") || v.contains("region") ||
                v.contains("country") || v.contains("location") ->
                FaultCategory.REGION_BLOCKED
            v.contains("permission") || v == "forbidden" || v.contains("access_denied") ->
                FaultCategory.PERMISSION_DENIED
            v.contains("api_key") || v.contains("authentication") ||
                v.contains("unauthenticated") || v.contains("invalid_key") ||
                v.contains("unauthorized") -> FaultCategory.KEY_INVALID
            v.contains("overloaded") || v.contains("server_error") ||
                v.contains("internal") || v.contains("unavailable") ->
                FaultCategory.PROVIDER_ERROR
            v.contains("invalid_request") || v.contains("bad_request") ||
                v.contains("invalid_argument") || v.contains("validation") ->
                FaultCategory.REQUEST_INVALID
            else -> null
        }
    }

    /**
     * param 仅作辅助证据；但任务书要求 404 靠 param/code 含 model 区分模型与路径，
     * 故 400/403/404 下 param 指向明确时可决定子类。
     */
    private fun mapParam(param: String?, status: Int?): FaultCategory? {
        if (param == null || status == null) return null
        if (status !in intArrayOf(400, 401, 403, 404)) return null
        return when {
            param.contains("model") -> FaultCategory.MODEL_NOT_FOUND
            param.contains("api_key") || param == "key" -> FaultCategory.KEY_INVALID
            param.contains("quota") -> FaultCategory.QUOTA_EXCEEDED
            param.contains("region") || param.contains("country") ->
                FaultCategory.REGION_BLOCKED
            param.contains("permission") -> FaultCategory.PERMISSION_DENIED
            else -> null
        }
    }

    /** 结构化结论与 HTTP 状态码的一致性校验；冲突归 UNKNOWN（§3.3 规则 3）。 */
    private fun consistent(category: FaultCategory, status: Int): Boolean = when (category) {
        FaultCategory.MODEL_NOT_FOUND -> status in intArrayOf(400, 403, 404)
        FaultCategory.MODEL_UNAVAILABLE -> status in intArrayOf(400, 403, 404, 429, 500, 503)
        FaultCategory.KEY_INVALID -> status in intArrayOf(400, 401, 403)
        FaultCategory.PERMISSION_DENIED -> status in intArrayOf(401, 403)
        FaultCategory.QUOTA_EXCEEDED -> status in intArrayOf(402, 403, 429)
        FaultCategory.REGION_BLOCKED -> status in intArrayOf(400, 403)
        FaultCategory.RATE_LIMITED -> status == 429
        FaultCategory.PROVIDER_ERROR -> status in 500..599
        FaultCategory.REQUEST_INVALID -> status in intArrayOf(400, 404, 422)
        else -> false
    }

    /**
     * 同故障熔断（§3.2）：同一类别在时间窗内达到阈值即熔断，停止自动修复该类别。
     * 默认 10 分钟内 ≥3 次。线程安全；时间由调用方注入便于测试。
     */
    class CircuitBreaker(
        private val threshold: Int = 3,
        private val windowMs: Long = 10L * 60 * 1000,
    ) {
        private val hits = HashMap<FaultCategory, ArrayDeque<Long>>()
        private var lastAtMs: Long = Long.MIN_VALUE

        init {
            require(threshold > 0) { "threshold must be > 0" }
            require(windowMs > 0) { "windowMs must be > 0" }
        }

        /** 记录一次故障；返回该类别是否已熔断（tripped）。 */
        @Synchronized
        fun record(category: FaultCategory, atMs: Long): Boolean {
            lastAtMs = maxOf(lastAtMs, atMs)
            val deque = hits.getOrPut(category) { ArrayDeque() }
            deque.addLast(atMs)
            prune(deque, atMs)
            return deque.size >= threshold
        }

        /** 该类别在 atMs 时刻是否处于熔断（open）状态。 */
        @Synchronized
        fun isOpen(category: FaultCategory, atMs: Long): Boolean {
            val deque = hits[category] ?: return false
            prune(deque, atMs)
            return deque.size >= threshold
        }

        /** 任一类别在最近一次记录时刻是否熔断。 */
        @Synchronized
        fun isOpen(): Boolean =
            lastAtMs != Long.MIN_VALUE && hits.keys.any { isOpen(it, lastAtMs) }

        /** 手动成功后清零该类别计数（§3.2）。 */
        @Synchronized
        fun reset(category: FaultCategory) {
            hits.remove(category)
        }

        @Synchronized
        fun resetAll() {
            hits.clear()
            lastAtMs = Long.MIN_VALUE
        }

        private fun prune(deque: ArrayDeque<Long>, atMs: Long) {
            val cutoff = atMs - windowMs
            while (deque.isNotEmpty() && deque.first() <= cutoff) deque.removeFirst()
        }
    }
}
