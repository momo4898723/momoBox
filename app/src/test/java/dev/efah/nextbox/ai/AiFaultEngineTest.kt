package dev.efah.nextbox.ai
import org.junit.Assert.*
import org.junit.Test

class AiFaultEngineTest {
    private fun http(status: Int, code: String? = null, type: String? = null,
        errStatus: String? = null, param: String? = null,
        body: Boolean = true, response: Boolean = true) = AiFaultEngine.diagnose(
        FaultInput(FaultStage.HTTP, httpStatus = status,
            error = StructuredError(code, type, errStatus, param),
            bodySendStarted = body, responseReceived = response))

    @Test fun model404ByCodeAndParam() {
        val byCode = http(404, code = "model_not_found")
        assertEquals(FaultCategory.MODEL_NOT_FOUND, byCode.category)
        assertEquals(RepairActionType.SUGGEST_MODEL_CHANGE, byCode.autoAction)
        assertFalse(byCode.retryable); assertFalse(byCode.mayHaveBilled)
        assertEquals(FaultCategory.MODEL_NOT_FOUND, http(404, param = "model").category)
        assertEquals(FaultCategory.MODEL_NOT_FOUND, http(404, code = "invalid_model").category)
        assertEquals(FaultCategory.MODEL_UNAVAILABLE,
            http(404, code = "model_not_available").category)
    }

    @Test fun path404WithoutModelEvidence() {
        val d = http(404)
        assertEquals(FaultCategory.CONFIG_INVALID, d.category)
        assertTrue(d.userMessage.contains("地址"))
        assertNull(d.autoAction); assertFalse(d.retryable)
        // 数字 code 是 HTTP 镜像，不作独立证据
        assertEquals(FaultCategory.CONFIG_INVALID, http(404, code = "404").category)
        assertEquals(FaultCategory.CONFIG_INVALID, http(404, errStatus = "NOT_FOUND").category)
    }

    @Test fun forbidden403DistinguishedByStructured() {
        assertEquals(FaultCategory.QUOTA_EXCEEDED, http(403, code = "insufficient_quota").category)
        assertEquals(FaultCategory.PERMISSION_DENIED, http(403, type = "permission_error").category)
        assertEquals(FaultCategory.PERMISSION_DENIED,
            http(403, errStatus = "PERMISSION_DENIED").category)
        assertEquals(FaultCategory.REGION_BLOCKED, http(403, code = "unsupported_country").category)
        assertEquals(FaultCategory.KEY_INVALID, http(403, code = "invalid_api_key").category)
        // 无结构化证据不猜子类
        val unknown = http(403)
        assertEquals(FaultCategory.UNKNOWN, unknown.category)
        assertNull(unknown.autoAction); assertFalse(unknown.retryable)
    }

    @Test fun key401AndAnthropicGoogleForms() {
        assertEquals(FaultCategory.KEY_INVALID, http(401).category)
        assertEquals(FaultCategory.KEY_INVALID, http(401, type = "authentication_error").category)
        assertEquals(FaultCategory.KEY_INVALID, http(401, errStatus = "UNAUTHENTICATED").category)
        assertEquals(FaultCategory.QUOTA_EXCEEDED,
            http(429, errStatus = "RESOURCE_EXHAUSTED").category)
    }

    @Test fun priorityCodeOverTypeOverStatusOverParam() {
        assertEquals(FaultCategory.QUOTA_EXCEEDED,
            http(403, code = "insufficient_quota", type = "permission_error").category)
        assertEquals(FaultCategory.PERMISSION_DENIED,
            http(403, type = "permission_error", errStatus = "RESOURCE_EXHAUSTED").category)
        assertEquals(FaultCategory.QUOTA_EXCEEDED,
            http(403, errStatus = "RESOURCE_EXHAUSTED", param = "model").category)
    }

    @Test fun conflictGoesUnknown() {
        assertEquals(FaultCategory.UNKNOWN, http(404, code = "invalid_api_key").category)
        assertEquals(FaultCategory.UNKNOWN, http(401, code = "insufficient_quota").category)
        assertEquals(FaultCategory.UNKNOWN, http(200, code = "model_not_found").category)
    }

    @Test fun rateLimited429NeverRetries() {
        val d = http(429, type = "rate_limit_error")
        assertEquals(FaultCategory.RATE_LIMITED, d.category)
        assertFalse(d.retryable); assertNull(d.autoAction); assertFalse(d.mayHaveBilled)
        assertEquals(FaultCategory.RATE_LIMITED, http(429).category)
    }

    @Test fun provider5xxBillingAndNoRetry() {
        val sent = http(503, body = true, response = true)
        assertEquals(FaultCategory.PROVIDER_ERROR, sent.category)
        assertTrue(sent.mayHaveBilled); assertFalse(sent.retryable)
        val notSent = http(500, body = false, response = false)
        assertFalse(notSent.mayHaveBilled); assertFalse(notSent.retryable)
        assertTrue(http(502, body = false, response = true).mayHaveBilled)
    }

    @Test fun networkStagesRetryOnlyBeforeBody() {
        for ((stage, cat) in listOf(
            FaultStage.DNS to FaultCategory.DNS_FAIL,
            FaultStage.CONNECT to FaultCategory.CONNECT_FAIL,
            FaultStage.TLS to FaultCategory.TLS_FAIL)) {
            val d = AiFaultEngine.diagnose(FaultInput(stage))
            assertEquals(cat, d.category); assertTrue(d.retryable)
            assertEquals(RepairActionType.TEMP_ROUTE_PROXY, d.autoAction)
            assertFalse(d.mayHaveBilled)
            val sent = AiFaultEngine.diagnose(FaultInput(stage, bodySendStarted = true))
            assertFalse(sent.retryable); assertNull(sent.autoAction); assertTrue(sent.mayHaveBilled)
        }
    }

    @Test fun timeoutStreamCancelledConfig() {
        val t = AiFaultEngine.diagnose(FaultInput(FaultStage.WAIT_FIRST_BYTE,
            bodySendStarted = true))
        assertEquals(FaultCategory.TIMEOUT, t.category)
        assertFalse(t.retryable); assertTrue(t.mayHaveBilled)
        assertEquals(RepairActionType.ADJUST_TIMEOUT, t.autoAction)
        val t2 = AiFaultEngine.diagnose(FaultInput(FaultStage.WAIT_FIRST_BYTE))
        assertTrue(t2.retryable)
        assertEquals(RepairActionType.TEMP_ROUTE_PROXY, t2.autoAction)

        val s = AiFaultEngine.diagnose(FaultInput(FaultStage.STREAMING,
            bodySendStarted = true, responseReceived = true))
        assertEquals(FaultCategory.STREAM_INTERRUPTED, s.category)
        assertTrue(s.mayHaveBilled); assertFalse(s.retryable)

        val c = AiFaultEngine.diagnose(FaultInput(FaultStage.STREAMING,
            bodySendStarted = true, cancelled = true))
        assertEquals(FaultCategory.CANCELLED, c.category)
        assertTrue(c.mayHaveBilled); assertFalse(c.retryable)
        val c2 = AiFaultEngine.diagnose(FaultInput(FaultStage.CONNECT, cancelled = true))
        assertEquals(FaultCategory.CANCELLED, c2.category); assertFalse(c2.mayHaveBilled)

        assertEquals(FaultCategory.CONFIG_INVALID,
            AiFaultEngine.diagnose(FaultInput(FaultStage.CONFIG)).category)
        assertEquals(FaultCategory.UNKNOWN,
            AiFaultEngine.diagnose(FaultInput(FaultStage.UNKNOWN)).category)
    }

    @Test fun miscHttp() {
        assertEquals(FaultCategory.QUOTA_EXCEEDED, http(402).category)
        assertEquals(FaultCategory.REQUEST_INVALID, http(400, type = "invalid_request_error").category)
        assertEquals(FaultCategory.REQUEST_INVALID, http(422).category)
        assertEquals(FaultCategory.CONFIG_INVALID, http(307).category)
        // 畸形结构化值视为缺失，不猜测
        assertEquals(FaultCategory.UNKNOWN, http(403, code = "quota exceeded!!").category)
        assertTrue(http(401).userMessage.isNotBlank())
    }

    @Test fun circuitBreakerTripsAndExpires() {
        val cb = AiFaultEngine.CircuitBreaker(threshold = 3, windowMs = 600_000)
        assertFalse(cb.record(FaultCategory.RATE_LIMITED, 0))
        assertFalse(cb.record(FaultCategory.RATE_LIMITED, 1_000))
        assertFalse(cb.isOpen(FaultCategory.RATE_LIMITED, 1_000))
        assertTrue(cb.record(FaultCategory.RATE_LIMITED, 2_000))
        assertTrue(cb.isOpen(FaultCategory.RATE_LIMITED, 2_000))
        assertTrue(cb.isOpen())
        // 其他类别不受影响
        assertFalse(cb.isOpen(FaultCategory.KEY_INVALID, 2_000))
        // 窗口滑出后恢复
        assertFalse(cb.isOpen(FaultCategory.RATE_LIMITED, 602_001))
        // reset 清零
        cb.record(FaultCategory.KEY_INVALID, 0)
        cb.record(FaultCategory.KEY_INVALID, 1)
        cb.reset(FaultCategory.KEY_INVALID)
        assertFalse(cb.record(FaultCategory.KEY_INVALID, 2))
    }
}
