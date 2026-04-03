@file:OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)

package one.wabbit.web.adp

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.request.accept
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.Parameters
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import one.wabbit.web.common.Etiquette
import one.wabbit.web.common.RetryAction
import one.wabbit.web.common.RetryPolicy
import one.wabbit.web.common.Schedule
import one.wabbit.web.common.Timeouts
import one.wabbit.web.common.applyEtiquette
import one.wabbit.web.common.applyTimeouts
import one.wabbit.web.common.parseRetryAfterHeader
import one.wabbit.web.common.runWithRetry
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

private val AdpJson =
    Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

const val ADP_DEFAULT_BASE_URL: String = "https://api.adp.com"
const val ADP_DEFAULT_TOKEN_URL: String = "https://accounts.adp.com/auth/oauth/v2/token"
const val ADP_JSON_MASKED_FALSE: String = "application/json;masked=false"

@Serializable
data class AdpAccessTokenResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("token_type") val tokenType: String? = null,
    @SerialName("expires_in") val expiresIn: Long? = null,
    val scope: String? = null,
)

@Serializable
data class AdpCodeValue(
    @SerialName("codeValue") val codeValue: String? = null,
    @SerialName("shortName") val shortName: String? = null,
)

@Serializable
data class AdpUserMessage(
    @SerialName("messageTxt") val messageTxt: String? = null,
)

@Serializable
data class AdpProcessMessage(
    @SerialName("resourceStatusCode") val resourceStatusCode: AdpCodeValue? = null,
    @SerialName("userMessage") val userMessage: AdpUserMessage? = null,
)

@Serializable
data class AdpResourceMessage(
    @SerialName("processMessages") val processMessages: List<AdpProcessMessage> = emptyList(),
)

@Serializable
data class AdpConfirmMessage(
    @SerialName("protocolStatusCode") val protocolStatusCode: AdpCodeValue? = null,
    @SerialName("requestStatusCode") val requestStatusCode: AdpCodeValue? = null,
    @SerialName("resourceMessages") val resourceMessages: List<AdpResourceMessage> = emptyList(),
)

@Serializable
data class AdpConfirmEnvelope(
    @SerialName("confirmMessage") val confirmMessage: AdpConfirmMessage? = null,
) {
    fun firstUserMessage(): String? =
        confirmMessage
            ?.resourceMessages
            ?.asSequence()
            ?.flatMap { it.processMessages.asSequence() }
            ?.mapNotNull { it.userMessage?.messageTxt?.trim()?.takeIf { text -> text.isNotEmpty() } }
            ?.firstOrNull()
}

data class AdpRequestTrace(
    val endpoint: String,
    val url: String,
    val status: Int?,
    val duration: Duration?,
    val responseBody: String?,
    val error: AdpApiError?,
)

data class AdpODataQuery(
    val select: List<String> = emptyList(),
    val filter: String? = null,
    val top: Int? = null,
    val skip: Int? = null,
) {
    init {
        require(select.all { it.isNotBlank() }) { "select fields must not be blank" }
        require(filter == null || filter.isNotBlank()) { "filter must not be blank if provided" }
        require(top == null || top > 0) { "top must be positive if provided" }
        require(skip == null || skip >= 0) { "skip must be non-negative if provided" }
    }
}

data class AdpGetRequest(
    val path: String,
    val odata: AdpODataQuery = AdpODataQuery(),
    val masked: Boolean = true,
    val preventCache: Boolean = false,
    val extraParameters: Map<String, String> = emptyMap(),
    val extraHeaders: Map<String, String> = emptyMap(),
) {
    init {
        require(path.isNotBlank()) { "path must not be blank" }
        require(extraParameters.keys.all { it.isNotBlank() }) { "extra parameter names must not be blank" }
        require(extraParameters.values.all { it.isNotBlank() }) { "extra parameter values must not be blank" }
        require(extraHeaders.keys.all { it.isNotBlank() }) { "extra header names must not be blank" }
        require(extraHeaders.values.all { it.isNotBlank() }) { "extra header values must not be blank" }
        require(extraParameters.keys.none { it in ADP_RESERVED_PARAMETERS }) {
            "extraParameters must not override reserved ADP or OData parameters"
        }
    }
}

data class AdpEventRequest(
    val path: String,
    val payload: JsonObject,
    val masked: Boolean = true,
    val extraHeaders: Map<String, String> = emptyMap(),
) {
    init {
        require(path.isNotBlank()) { "path must not be blank" }
        require(extraHeaders.keys.all { it.isNotBlank() }) { "extra header names must not be blank" }
        require(extraHeaders.values.all { it.isNotBlank() }) { "extra header values must not be blank" }
    }
}

data class AdpPayrollContext(
    val adpUserId: String,
    val sor: String,
    val realm: String,
    val serverSessionId: String,
    val orgOid: String,
    val associateOid: String,
    val roleCode: String,
    val consumerAppOid: String,
    val regionCode: String,
) {
    init {
        require(adpUserId.isNotBlank()) { "adpUserId must not be blank" }
        require(sor.isNotBlank()) { "sor must not be blank" }
        require(realm.isNotBlank()) { "realm must not be blank" }
        require(serverSessionId.isNotBlank()) { "serverSessionId must not be blank" }
        require(orgOid.isNotBlank()) { "orgOid must not be blank" }
        require(associateOid.isNotBlank()) { "associateOid must not be blank" }
        require(roleCode.isNotBlank()) { "roleCode must not be blank" }
        require(consumerAppOid.isNotBlank()) { "consumerAppOid must not be blank" }
        require(regionCode.isNotBlank()) { "regionCode must not be blank" }
    }

    fun headers(preferLevel: String? = null): Map<String, String> =
        buildMap {
            put("adp-userid", adpUserId.trim())
            put("sor", sor.trim())
            put("realm", realm.trim())
            put("sm_serversessionid", serverSessionId.trim())
            put("orgoid", orgOid.trim())
            put("associateoid", associateOid.trim())
            put("rolecode", roleCode.trim())
            put("consumerappoid", consumerAppOid.trim())
            put("ADPX-RegionCode", regionCode.trim())
            preferLevel?.trim()?.takeIf { it.isNotEmpty() }?.let { put("Prefer", "level=$it") }
        }
}

enum class AdpPayrollOutputLevel(val wireName: String) {
    DEFAULT("default"),
    PAYROLL("payroll"),
    PAY("pay"),
    PAY_DETAILS("payDetails"),
    DETAILS("details"),
    ACC("acc"),
    ACC_ALL("acc-all"),
    DROPPED_PAYS("dropped-pays"),
}

data class AdpJsonResponse(
    val url: String,
    val status: Int,
    val contentType: String?,
    val headers: Map<String, String>,
    val body: JsonElement,
    val duration: Duration,
) {
    fun jsonObjectOrNull(): JsonObject? = body as? JsonObject

    fun confirmEnvelopeOrNull(): AdpConfirmEnvelope? =
        jsonObjectOrNull()?.let { jsonObject ->
            runCatching { AdpJson.decodeFromJsonElement(AdpConfirmEnvelope.serializer(), jsonObject) }.getOrNull()
        }

    fun userMessageOrNull(): String? = confirmEnvelopeOrNull()?.firstUserMessage()
}

sealed class AdpApiError(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class InvalidInput(message: String) : AdpApiError(message)

    class Unauthorized(
        val url: String,
        val status: Int,
        val adpMessage: String?,
        val bodySample: String?,
        cause: Throwable? = null,
    ) : AdpApiError(
            buildString {
                append("Unauthorized response ")
                append(status)
                append(" from ")
                append(url)
                adpMessage?.takeIf { it.isNotBlank() }?.let {
                    append(": ")
                    append(it)
                }
                bodySample?.takeIf { it.isNotBlank() }?.let {
                    append(", body sample: ")
                    append(it.take(256))
                }
            },
            cause,
        )

    class RateLimit(
        val url: String,
        val retryAfter: String?,
        val adpMessage: String?,
        val bodySample: String?,
        cause: Throwable? = null,
    ) : AdpApiError(
            buildString {
                append("Rate limit exceeded for ")
                append(url)
                retryAfter?.takeIf { it.isNotBlank() }?.let {
                    append(" (Retry-After: ")
                    append(it)
                    append(')')
                }
                adpMessage?.takeIf { it.isNotBlank() }?.let {
                    append(": ")
                    append(it)
                }
                bodySample?.takeIf { it.isNotBlank() }?.let {
                    append(", body sample: ")
                    append(it.take(256))
                }
            },
            cause,
        )

    class Http(
        val url: String,
        val status: Int,
        val adpMessage: String?,
        val bodySample: String?,
        cause: Throwable? = null,
    ) : AdpApiError(
            buildString {
                append("HTTP ")
                append(status)
                append(" from ")
                append(url)
                adpMessage?.takeIf { it.isNotBlank() }?.let {
                    append(": ")
                    append(it)
                }
                bodySample?.takeIf { it.isNotBlank() }?.let {
                    append(", body sample: ")
                    append(it.take(256))
                }
            },
            cause,
        )

    class Network(
        val url: String,
        cause: Throwable,
    ) : AdpApiError("Network failure talking to $url: ${cause::class.simpleName}: ${cause.message}", cause)

    class Parse(
        val url: String,
        val bodySample: String,
        cause: Throwable,
    ) : AdpApiError(
            "Failed to parse ADP response from $url: ${cause::class.simpleName}: ${cause.message}; body sample: ${bodySample.take(256)}",
            cause,
        )
}

typealias AdpRetryPolicy = RetryPolicy<AdpApiError>

fun defaultAdpRetryPolicy(): AdpRetryPolicy {
    val schedule =
        Schedule.retries(
            maxRetries = 4,
            baseDelay = 200.milliseconds,
            maxDelay = 5.seconds,
            jitterFactor = 0.2,
        )

    return RetryPolicy(schedule) { error, _ ->
        when (error) {
            is AdpApiError.Network -> RetryAction.Retry()
            is AdpApiError.RateLimit -> RetryAction.Retry(parseRetryAfterHeader(error.retryAfter) ?: 1.seconds)
            is AdpApiError.Http ->
                if (error.status in setOf(500, 502, 503, 504)) RetryAction.Retry() else RetryAction.Stop
            else -> RetryAction.Stop
        }
    }
}

interface AdpTokenProvider {
    suspend fun getAccessToken(): String
}

enum class AdpClientCredentialsTransmission {
    BASIC_AUTH_HEADER,
    FORM_BODY,
}

class StaticAdpTokenProvider(
    private val accessToken: String,
) : AdpTokenProvider {
    init {
        require(accessToken.isNotBlank()) { "accessToken must not be blank" }
    }

    override suspend fun getAccessToken(): String = accessToken
}

data class AdpClientCredentialsTokenProviderConfig(
    val tokenUrl: String = ADP_DEFAULT_TOKEN_URL,
    val clientId: String,
    val clientSecret: String,
    val scope: String? = null,
    val credentialTransmission: AdpClientCredentialsTransmission = AdpClientCredentialsTransmission.BASIC_AUTH_HEADER,
    val etiquette: Etiquette = Etiquette("one.wabbit.web.adp/0.1"),
    val timeouts: Timeouts = Timeouts(
        request = 30.seconds,
        connect = 30.seconds,
        socket = 30.seconds,
    ),
    val retryPolicy: AdpRetryPolicy? = defaultAdpRetryPolicy(),
    val onRequestTrace: ((AdpRequestTrace) -> Unit)? = null,
) {
    init {
        require(tokenUrl.isNotBlank()) { "tokenUrl must not be blank" }
        require(clientId.isNotBlank()) { "clientId must not be blank" }
        require(clientSecret.isNotBlank()) { "clientSecret must not be blank" }
        require(scope == null || scope.isNotBlank()) { "scope must not be blank if provided" }
    }
}

class AdpClientCredentialsTokenProvider(
    private val httpClient: HttpClient,
    val config: AdpClientCredentialsTokenProviderConfig,
) : AdpTokenProvider {
    private val cacheMutex = Mutex()
    private var cachedToken: CachedAdpAccessToken? = null

    init {
        check(runCatching { httpClient.pluginOrNull(HttpTimeout) }.getOrNull() != null) {
            "HttpTimeout plugin must be installed on the provided HttpClient for per-request timeouts to work."
        }
    }

    suspend fun refreshAccessToken(): AdpAccessTokenResponse = fetchAccessToken(forceRefresh = true).response

    override suspend fun getAccessToken(): String = fetchAccessToken(forceRefresh = false).response.accessToken

    private suspend fun fetchAccessToken(forceRefresh: Boolean): CachedAdpAccessToken =
        cacheMutex.withLock {
            val existing = cachedToken
            if (!forceRefresh && existing != null && existing.isUsable()) return existing

            val execute =
                suspend {
                    val url = config.tokenUrl.normalizedBaseUrl()
                    val start = TimeSource.Monotonic.markNow()
                    val response =
                        try {
                            httpClient.post(url) {
                                expectSuccess = false
                                applyEtiquette(config.etiquette)
                                applyTimeouts(config.timeouts)
                                accept(ContentType.Application.Json)
                                contentType(ContentType.Application.FormUrlEncoded)
                                setBody(
                                    FormDataContent(
                                        Parameters.build {
                                            append("grant_type", "client_credentials")
                                            config.scope?.trim()?.takeIf { it.isNotEmpty() }?.let { append("scope", it) }
                                            if (config.credentialTransmission == AdpClientCredentialsTransmission.FORM_BODY) {
                                                append("client_id", config.clientId.trim())
                                                append("client_secret", config.clientSecret.trim())
                                            }
                                        },
                                    ),
                                )
                                if (config.credentialTransmission == AdpClientCredentialsTransmission.BASIC_AUTH_HEADER) {
                                    header(HttpHeaders.Authorization, basicAuthorizationHeader(config.clientId, config.clientSecret))
                                }
                            }
                        } catch (t: Throwable) {
                            if (t is CancellationException) throw t
                            val error = AdpApiError.Network(url, t)
                            emitTrace(config.onRequestTrace, "auth/oauth/v2/token", url, null, start.elapsedNow(), null, error)
                            throw error
                        }

                    val duration = start.elapsedNow()
                    val bodyText = response.readBodyAsText(url)
                    val error = response.toAdpError(url, bodyText)
                    if (error != null) {
                        emitTrace(config.onRequestTrace, "auth/oauth/v2/token", url, response.status.value, duration, bodyText, error)
                        throw error
                    }

                    val decoded =
                        try {
                            AdpJson.decodeFromString(AdpAccessTokenResponse.serializer(), bodyText)
                        } catch (t: Throwable) {
                            if (t is CancellationException) throw t
                            val error = AdpApiError.Parse(url, bodyText.safeBodySample(), t)
                            emitTrace(config.onRequestTrace, "auth/oauth/v2/token", url, response.status.value, duration, bodyText, error)
                            throw error
                        }

                    emitTrace(config.onRequestTrace, "auth/oauth/v2/token", url, response.status.value, duration, bodyText, null)
                    CachedAdpAccessToken(
                        response = decoded,
                        expiresAt = decoded.expiresIn?.takeIf { it > 0 }?.let { Clock.System.now() + it.seconds },
                    )
                }

            val retryPolicy = config.retryPolicy
            val token = if (retryPolicy != null) runWithRetry(retryPolicy, execute) else execute()
            cachedToken = token
            token
        }
}

interface AdpApi {
    data class Config(
        val baseUrl: String = ADP_DEFAULT_BASE_URL,
        val staticAccessToken: String? = null,
        val tokenProvider: AdpTokenProvider? = null,
        val etiquette: Etiquette = Etiquette("one.wabbit.web.adp/0.1"),
        val timeouts: Timeouts = Timeouts(
            request = 30.seconds,
            connect = 30.seconds,
            socket = 30.seconds,
        ),
        val retryPolicy: AdpRetryPolicy? = defaultAdpRetryPolicy(),
        val onRequestTrace: ((AdpRequestTrace) -> Unit)? = null,
    ) {
        init {
            require(baseUrl.isNotBlank()) { "baseUrl must not be blank" }
            require(staticAccessToken == null || staticAccessToken.isNotBlank()) { "staticAccessToken must not be blank if provided" }
        }
    }

    val config: Config

    suspend fun get(request: AdpGetRequest): AdpJsonResponse

    suspend fun submitEvent(request: AdpEventRequest): AdpJsonResponse

    suspend fun getWorkers(
        query: AdpODataQuery = AdpODataQuery(),
        masked: Boolean = true,
        preventCache: Boolean = false,
    ): AdpJsonResponse =
        get(
            AdpGetRequest(
                path = "/hr/v2/workers",
                odata = query,
                masked = masked,
                preventCache = preventCache,
            ),
        )

    suspend fun getWorker(
        associateOid: String,
        masked: Boolean = true,
        preventCache: Boolean = false,
    ): AdpJsonResponse =
        get(
            AdpGetRequest(
                path = "/hr/v2/workers/${associateOid.trim()}",
                masked = masked,
                preventCache = preventCache,
            ),
        )

    suspend fun getWorkerDemographics(
        query: AdpODataQuery = AdpODataQuery(),
        masked: Boolean = true,
        preventCache: Boolean = false,
    ): AdpJsonResponse =
        get(
            AdpGetRequest(
                path = "/hr/v2/worker-demographics",
                odata = query,
                masked = masked,
                preventCache = preventCache,
            ),
        )

    suspend fun getWorkerDemographic(
        associateOid: String,
        masked: Boolean = true,
        preventCache: Boolean = false,
    ): AdpJsonResponse =
        get(
            AdpGetRequest(
                path = "/hr/v2/worker-demographics/${associateOid.trim()}",
                masked = masked,
                preventCache = preventCache,
            ),
        )

    suspend fun getWorkerOperationStatus(
        operationKey: String,
        select: List<String> = listOf("processingStatus"),
        masked: Boolean = true,
    ): AdpJsonResponse =
        get(
            AdpGetRequest(
                path = "/core/v1/operations/workerInformationManagement/hr.v2.workers/${operationKey.trim()}",
                odata = AdpODataQuery(select = select),
                masked = masked,
            ),
        )

    suspend fun getEventMetadata(
        eventPath: String,
        masked: Boolean = true,
    ): AdpJsonResponse =
        get(
            AdpGetRequest(
                path = eventPath.trim().ensureMetaPath(),
                masked = masked,
            ),
        )

    suspend fun getPayrollOutput(
        context: AdpPayrollContext,
        level: AdpPayrollOutputLevel? = null,
        filter: String? = null,
        masked: Boolean = true,
    ): AdpJsonResponse =
        get(
            AdpGetRequest(
                path = "/payroll/v2/payroll-output",
                masked = masked,
                extraParameters =
                    buildMap {
                        level?.let { put("level", it.wireName) }
                    },
                odata = AdpODataQuery(filter = filter),
                extraHeaders = context.headers(),
            ),
        )

    suspend fun getPayrollOutputDefault(
        context: AdpPayrollContext,
        masked: Boolean = true,
    ): AdpJsonResponse = getPayrollOutput(context = context, level = AdpPayrollOutputLevel.DEFAULT, masked = masked)

    suspend fun getPayrollSummary(
        itemId: String,
        context: AdpPayrollContext,
        masked: Boolean = true,
    ): AdpJsonResponse =
        getPayrollOutput(
            context = context,
            level = AdpPayrollOutputLevel.PAYROLL,
            filter = payrollItemIdFilter(itemId),
            masked = masked,
        )

    suspend fun getPayrollPay(
        itemId: String,
        context: AdpPayrollContext,
        masked: Boolean = true,
    ): AdpJsonResponse =
        getPayrollOutput(
            context = context,
            level = AdpPayrollOutputLevel.PAY,
            filter = payrollItemIdFilter(itemId),
            masked = masked,
        )

    suspend fun getPayrollPayDetails(
        itemId: String,
        context: AdpPayrollContext,
        masked: Boolean = true,
    ): AdpJsonResponse =
        getPayrollOutput(
            context = context,
            level = AdpPayrollOutputLevel.PAY_DETAILS,
            filter = payrollItemIdFilter(itemId),
            masked = masked,
        )

    suspend fun getAssociatePayments(
        itemId: String,
        associateOid: String,
        context: AdpPayrollContext,
        masked: Boolean = true,
    ): AdpJsonResponse =
        getPayrollOutput(
            context = context,
            level = AdpPayrollOutputLevel.PAY,
            filter = payrollAssociatePaymentsFilter(itemId, associateOid),
            masked = masked,
        )

    suspend fun getPayrollDetails(
        itemId: String,
        context: AdpPayrollContext,
        masked: Boolean = true,
    ): AdpJsonResponse =
        getPayrollOutput(
            context = context,
            level = AdpPayrollOutputLevel.DETAILS,
            filter = payrollItemIdFilter(itemId),
            masked = masked,
        )

    suspend fun getAssociatePaymentAllocations(
        itemId: String,
        associateOid: String,
        context: AdpPayrollContext,
        masked: Boolean = true,
    ): AdpJsonResponse =
        getPayrollOutput(
            context = context,
            level = AdpPayrollOutputLevel.DETAILS,
            filter = payrollAssociatePaymentsFilter(itemId, associateOid),
            masked = masked,
        )

    suspend fun getPayrollAccumulator(
        itemId: String,
        context: AdpPayrollContext,
        masked: Boolean = true,
    ): AdpJsonResponse =
        getPayrollOutput(
            context = context,
            level = AdpPayrollOutputLevel.ACC,
            filter = payrollItemIdFilter(itemId),
            masked = masked,
        )

    suspend fun getPayrollAccumulatorAll(
        payrollProcessingJobId: String,
        payrollGroupCode: String,
        context: AdpPayrollContext,
        masked: Boolean = true,
    ): AdpJsonResponse =
        getPayrollOutput(
            context = context,
            level = AdpPayrollOutputLevel.ACC_ALL,
            filter = payrollAccumulatorAllFilter(payrollProcessingJobId, payrollGroupCode),
            masked = masked,
        )

    suspend fun getPayrollDroppedPays(
        itemId: String,
        context: AdpPayrollContext,
        masked: Boolean = true,
    ): AdpJsonResponse =
        getPayrollOutput(
            context = context,
            level = AdpPayrollOutputLevel.DROPPED_PAYS,
            filter = payrollItemIdFilter(itemId),
            masked = masked,
        )

    suspend fun getPayrollWageGarnishments(
        itemId: String,
        context: AdpPayrollContext,
        masked: Boolean = true,
    ): AdpJsonResponse =
        get(
            AdpGetRequest(
                path = "/payroll/v2/wage-garnishments",
                masked = masked,
                odata = AdpODataQuery(filter = payrollItemIdFilter(itemId)),
                extraHeaders = context.headers(),
            ),
        )

    suspend fun getAssociatePaymentSummaryEarnings(
        itemId: String,
        context: AdpPayrollContext,
        masked: Boolean = true,
    ): AdpJsonResponse =
        getPayrollOutputSection(
            path = "/payroll/v1/payroll-output/${itemId.trim()}/associate-payment-summary/earnings",
            context = context,
            preferLevel = AdpPayrollOutputLevel.PAY,
            masked = masked,
        )

    suspend fun getAssociatePaymentSummaryReportableEarningsAndBenefits(
        itemId: String,
        context: AdpPayrollContext,
        masked: Boolean = true,
    ): AdpJsonResponse =
        getPayrollOutputSection(
            path = "/payroll/v1/payroll-output/${itemId.trim()}/associate-payment-summary/reportable-earnings-and-benefits/",
            context = context,
            preferLevel = AdpPayrollOutputLevel.PAY,
            masked = masked,
        )

    suspend fun getAssociatePaymentSummaryNonStatutoryDeductions(
        itemId: String,
        context: AdpPayrollContext,
        masked: Boolean = true,
    ): AdpJsonResponse =
        getPayrollOutputSection(
            path = "/payroll/v1/payroll-output/${itemId.trim()}/associate-payment-summary/non-statutory-deductions",
            context = context,
            preferLevel = AdpPayrollOutputLevel.PAY,
            masked = masked,
        )

    suspend fun getAssociatePaymentSummaryStatutoryDeductions(
        itemId: String,
        context: AdpPayrollContext,
        masked: Boolean = true,
    ): AdpJsonResponse =
        getPayrollOutputSection(
            path = "/payroll/v1/payroll-output/${itemId.trim()}/associate-payment-summary/statutory-deductions",
            context = context,
            preferLevel = AdpPayrollOutputLevel.PAY,
            masked = masked,
        )

    suspend fun getAssociatePaymentAllocationsEarnings(
        itemId: String,
        context: AdpPayrollContext,
        masked: Boolean = true,
    ): AdpJsonResponse =
        getPayrollOutputSection(
            path = "/payroll/v1/payroll-output/${itemId.trim()}/associate-payment-allocations/earnings",
            context = context,
            preferLevel = AdpPayrollOutputLevel.DETAILS,
            masked = masked,
        )

    suspend fun getAssociatePaymentAllocationsReportableEarningsAndBenefits(
        itemId: String,
        context: AdpPayrollContext,
        masked: Boolean = true,
    ): AdpJsonResponse =
        getPayrollOutputSection(
            path = "/payroll/v1/payroll-output/${itemId.trim()}/associate-payment-allocations/reportable-earnings-and-benefits/",
            context = context,
            preferLevel = AdpPayrollOutputLevel.DETAILS,
            masked = masked,
        )

    suspend fun getAssociatePaymentAllocationsNonStatutoryDeductions(
        itemId: String,
        context: AdpPayrollContext,
        masked: Boolean = true,
    ): AdpJsonResponse =
        getPayrollOutputSection(
            path = "/payroll/v1/payroll-output/${itemId.trim()}/associate-payment-allocations/non-statutory-deductions",
            context = context,
            preferLevel = AdpPayrollOutputLevel.DETAILS,
            masked = masked,
        )

    suspend fun getAssociatePaymentAllocationsStatutoryDeductions(
        itemId: String,
        context: AdpPayrollContext,
        masked: Boolean = true,
    ): AdpJsonResponse =
        getPayrollOutputSection(
            path = "/payroll/v1/payroll-output/${itemId.trim()}/associate-payment-allocations/statutory-deductions",
            context = context,
            preferLevel = AdpPayrollOutputLevel.DETAILS,
            masked = masked,
        )

    suspend fun saveGender(
        oid: String,
        genderCode: String,
        headers: Map<String, String>,
        masked: Boolean = true,
    ): AdpJsonResponse =
        submitPersonCodeChangeEvent(
            eventPath = "/events/hr/v1/worker.gender.change",
            associateOid = oid,
            fieldName = "genderCode",
            codeValue = genderCode,
            headers = headers,
            masked = masked,
        )

    suspend fun saveEthnicity(
        oid: String,
        ethnicityCode: String,
        headers: Map<String, String>,
        masked: Boolean = true,
    ): AdpJsonResponse =
        submitPersonCodeChangeEvent(
            eventPath = "/events/hr/v1/worker.ethnicity.change",
            associateOid = oid,
            fieldName = "ethnicityCode",
            codeValue = ethnicityCode,
            headers = headers,
            masked = masked,
        )

    suspend fun saveRace(
        oid: String,
        raceCode: String,
        headers: Map<String, String>,
        masked: Boolean = true,
    ): AdpJsonResponse =
        submitPersonCodeChangeEvent(
            eventPath = "/events/hr/v1/worker.race.change",
            associateOid = oid,
            fieldName = "raceCode",
            codeValue = raceCode,
            headers = headers,
            masked = masked,
            codeAugmenter = {
                putJsonObject("identificationMethodCode") {
                    put("codeValue", "SID")
                }
            },
        )

    private suspend fun getPayrollOutputSection(
        path: String,
        context: AdpPayrollContext,
        preferLevel: AdpPayrollOutputLevel,
        masked: Boolean,
    ): AdpJsonResponse =
        get(
            AdpGetRequest(
                path = path,
                masked = masked,
                extraHeaders = context.headers(preferLevel = preferLevel.wireName),
            ),
        )

    private suspend fun submitPersonCodeChangeEvent(
        eventPath: String,
        associateOid: String,
        fieldName: String,
        codeValue: String,
        headers: Map<String, String>,
        masked: Boolean,
        codeAugmenter: (kotlinx.serialization.json.JsonObjectBuilder.() -> Unit)? = null,
    ): AdpJsonResponse {
        require(associateOid.isNotBlank()) { "associateOid must not be blank" }
        require(codeValue.isNotBlank()) { "$fieldName must not be blank" }

        val payload =
            buildJsonObject {
                putJsonArray("events") {
                    add(
                        buildJsonObject {
                            putJsonObject("data") {
                                putJsonObject("eventContext") {
                                    putJsonObject("worker") {
                                        put("associateOID", associateOid.trim())
                                    }
                                }
                                putJsonObject("transform") {
                                    putJsonObject("worker") {
                                        putJsonObject("person") {
                                            putJsonObject(fieldName) {
                                                put("codeValue", codeValue.trim())
                                                codeAugmenter?.invoke(this)
                                            }
                                        }
                                    }
                                }
                            }
                        },
                    )
                }
            }

        return submitEvent(
            AdpEventRequest(
                path = eventPath,
                payload = payload,
                masked = masked,
                extraHeaders = headers,
            ),
        )
    }
}

class KtorAdpApi(
    private val httpClient: HttpClient,
    override val config: AdpApi.Config = AdpApi.Config(),
) : AdpApi {
    init {
        check(runCatching { httpClient.pluginOrNull(HttpTimeout) }.getOrNull() != null) {
            "HttpTimeout plugin must be installed on the provided HttpClient for per-request timeouts to work."
        }
    }

    override suspend fun get(request: AdpGetRequest): AdpJsonResponse {
        val url = buildUrl(request.path)
        return executeJsonRequest("GET ${request.path.normalizedPath()}".trim(), url) { authorizationHeader ->
            httpClient.get(url) {
                expectSuccess = false
                applyCommonRequest(
                    masked = request.masked,
                    authorizationHeader = authorizationHeader,
                    extraHeaders = request.extraHeaders,
                )
                request.applyODataParameters(this)
            }
        }
    }

    override suspend fun submitEvent(request: AdpEventRequest): AdpJsonResponse {
        val normalizedPath = request.path.normalizedPath()
        val url = buildUrl(normalizedPath)
        return executeJsonRequest("POST $normalizedPath", url) { authorizationHeader ->
            httpClient.post(url) {
                expectSuccess = false
                applyCommonRequest(
                    masked = request.masked,
                    authorizationHeader = authorizationHeader,
                    extraHeaders = request.extraHeaders,
                )
                contentType(ContentType.Application.Json)
                setBody(AdpJson.encodeToString(JsonObject.serializer(), request.payload))
            }
        }
    }

    private suspend fun executeJsonRequest(
        endpoint: String,
        url: String,
        requestFactory: suspend (authorizationHeader: String) -> HttpResponse,
    ): AdpJsonResponse {
        val execute =
            suspend {
                val authorizationHeader = resolveAuthorizationHeader()
                val start = TimeSource.Monotonic.markNow()
                val response =
                    try {
                        requestFactory(authorizationHeader)
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        val error = AdpApiError.Network(url, t)
                        emitTrace(config.onRequestTrace, endpoint, url, null, start.elapsedNow(), null, error)
                        throw error
                    }

                val duration = start.elapsedNow()
                val bodyText = response.readBodyAsText(url)
                val error = response.toAdpError(url, bodyText)
                if (error != null) {
                    emitTrace(config.onRequestTrace, endpoint, url, response.status.value, duration, bodyText, error)
                    throw error
                }

                val jsonElement =
                    try {
                        AdpJson.parseToJsonElement(bodyText)
                    } catch (t: Throwable) {
                        if (t is CancellationException) throw t
                        val error = AdpApiError.Parse(url, bodyText.safeBodySample(), t)
                        emitTrace(config.onRequestTrace, endpoint, url, response.status.value, duration, bodyText, error)
                        throw error
                    }

                val result =
                    AdpJsonResponse(
                        url = url,
                        status = response.status.value,
                        contentType = response.headers[HttpHeaders.ContentType],
                        headers = response.headers.asSingleValueMap(),
                        body = jsonElement,
                        duration = duration,
                    )

                emitTrace(config.onRequestTrace, endpoint, url, response.status.value, duration, bodyText, null)
                result
            }

        val retryPolicy = config.retryPolicy
        return if (retryPolicy != null) runWithRetry(retryPolicy, execute) else execute()
    }

    private suspend fun resolveAuthorizationHeader(): String {
        config.staticAccessToken?.trim()?.takeIf { it.isNotEmpty() }?.let { return it.asBearerToken() }
        val token = config.tokenProvider?.getAccessToken()?.trim().orEmpty()
        if (token.isNotEmpty()) return token.asBearerToken()
        throw AdpApiError.InvalidInput("AdpApi requires either staticAccessToken or tokenProvider")
    }

    private fun buildUrl(path: String): String = "${config.baseUrl.normalizedBaseUrl()}/${path.normalizedPath()}"

    private fun io.ktor.client.request.HttpRequestBuilder.applyCommonRequest(
        masked: Boolean,
        authorizationHeader: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        applyEtiquette(config.etiquette)
        applyTimeouts(config.timeouts)
        header(HttpHeaders.Authorization, authorizationHeader)
        header(HttpHeaders.Accept, if (masked) ContentType.Application.Json.toString() else ADP_JSON_MASKED_FALSE)
        extraHeaders.forEach { (name, value) -> header(name, value) }
    }
}

private data class CachedAdpAccessToken(
    val response: AdpAccessTokenResponse,
    val expiresAt: Instant?,
) {
    fun isUsable(now: Instant = Clock.System.now()): Boolean = expiresAt == null || now + 30.seconds < expiresAt
}

private suspend fun HttpResponse.readBodyAsText(url: String): String =
    try {
        body<String>()
    } catch (t: Throwable) {
        if (t is CancellationException) throw t
        throw AdpApiError.Network(url, t)
    }

private fun HttpResponse.toAdpError(
    url: String,
    bodyText: String,
): AdpApiError? {
    if (status.isSuccess()) return null

    val adpMessage = extractAdpMessage(bodyText)
    return when (status.value) {
        401 -> AdpApiError.Unauthorized(url, status.value, adpMessage, bodyText.safeBodySample())
        429 -> AdpApiError.RateLimit(url, headers[HttpHeaders.RetryAfter], adpMessage, bodyText.safeBodySample())
        else -> AdpApiError.Http(url, status.value, adpMessage, bodyText.safeBodySample())
    }
}

private fun extractAdpMessage(bodyText: String): String? =
    runCatching {
        AdpJson
            .decodeFromString(AdpConfirmEnvelope.serializer(), bodyText)
            .firstUserMessage()
    }.getOrNull()

private fun emitTrace(
    callback: ((AdpRequestTrace) -> Unit)?,
    endpoint: String,
    url: String,
    status: Int?,
    duration: Duration?,
    responseBody: String?,
    error: AdpApiError?,
) {
    runCatching {
        callback?.invoke(
            AdpRequestTrace(
                endpoint = endpoint,
                url = url,
                status = status,
                duration = duration,
                responseBody = responseBody,
                error = error,
            ),
        )
    }
}

private fun AdpGetRequest.applyODataParameters(
    builder: io.ktor.client.request.HttpRequestBuilder,
) {
    odata.select.takeIf { it.isNotEmpty() }?.let { fields ->
        builder.parameter("\$select", fields.joinToString(",") { it.trim() })
    }
    odata.filter?.trim()?.takeIf { it.isNotEmpty() }?.let { builder.parameter("\$filter", it) }
    odata.top?.let { builder.parameter("\$top", it) }
    odata.skip?.let { builder.parameter("\$skip", it) }
    if (preventCache) builder.parameter("preventCache", Clock.System.now().toEpochMilliseconds().toString())
    extraParameters.forEach { (name, value) -> builder.parameter(name, value) }
}

private fun payrollItemIdFilter(itemId: String): String {
    require(itemId.isNotBlank()) { "itemId must not be blank" }
    return "itemID eq ${itemId.trim()}"
}

private fun payrollAssociatePaymentsFilter(
    itemId: String,
    associateOid: String,
): String {
    require(associateOid.isNotBlank()) { "associateOid must not be blank" }
    return "${payrollItemIdFilter(itemId)} and associatePayments/associateOID eq ${associateOid.trim()}"
}

private fun payrollAccumulatorAllFilter(
    payrollProcessingJobId: String,
    payrollGroupCode: String,
): String {
    require(payrollProcessingJobId.isNotBlank()) { "payrollProcessingJobId must not be blank" }
    require(payrollGroupCode.isNotBlank()) { "payrollGroupCode must not be blank" }
    return "payrollProcessingJobID eq ${payrollProcessingJobId.trim()} and payrollGroupCode/codeValue eq ${payrollGroupCode.trim()}"
}

private fun basicAuthorizationHeader(
    clientId: String,
    clientSecret: String,
): String =
    "Basic ${Base64.Default.encode("${clientId.trim()}:${clientSecret.trim()}".encodeToByteArray())}"

private fun String.asBearerToken(): String = if (startsWith("Bearer ")) this else "Bearer $this"

private fun String.normalizedBaseUrl(): String = trim().trimEnd('/')

private fun String.normalizedPath(): String = trim().trim('/').ifEmpty { error("path must not be blank") }

private fun String.ensureMetaPath(): String = if (endsWith("/meta")) normalizedPath() else "${normalizedPath()}/meta"

private fun String.safeBodySample(maxLen: Int = 512): String = take(maxLen)

private fun io.ktor.http.Headers.asSingleValueMap(): Map<String, String> =
    names().associateWith { name -> getAll(name)?.joinToString(", ").orEmpty() }

private val ADP_RESERVED_PARAMETERS =
    setOf(
        "\$select",
        "\$filter",
        "\$top",
        "\$skip",
        "preventCache",
    )
