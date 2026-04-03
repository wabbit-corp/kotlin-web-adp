package one.wabbit.web.adp

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AdpApiSpec {
    @Test
    fun `client credentials token provider posts basic auth form request and caches token`() = runTest {
        var authCalls = 0
        lateinit var capturedRequest: HttpRequestData
        val client =
            testClient { request ->
                capturedRequest = request
                authCalls += 1
                respondJson(
                    """
                    {
                      "access_token": "token-123",
                      "token_type": "Bearer",
                      "expires_in": 3600
                    }
                    """.trimIndent(),
                )
            }

        val provider =
            AdpClientCredentialsTokenProvider(
                client,
                AdpClientCredentialsTokenProviderConfig(
                    clientId = "client-id",
                    clientSecret = "client-secret",
                    retryPolicy = null,
                ),
            )

        val first = provider.getAccessToken()
        val second = provider.getAccessToken()

        assertEquals("token-123", first)
        assertEquals("token-123", second)
        assertEquals(1, authCalls)
        assertEquals(HttpMethod.Post, capturedRequest.method)
        assertEquals("/auth/oauth/v2/token", capturedRequest.url.encodedPath)
        assertEquals("Basic Y2xpZW50LWlkOmNsaWVudC1zZWNyZXQ=", capturedRequest.headers[HttpHeaders.Authorization])
        assertContains(capturedRequest.bodyText(), "grant_type=client_credentials")
    }

    @Test
    fun `client credentials token provider can send credentials in form body`() = runTest {
        lateinit var capturedRequest: HttpRequestData
        val client =
            testClient { request ->
                capturedRequest = request
                respondJson("""{"access_token":"token-456"}""")
            }

        val provider =
            AdpClientCredentialsTokenProvider(
                client,
                AdpClientCredentialsTokenProviderConfig(
                    clientId = "body-client",
                    clientSecret = "body-secret",
                    credentialTransmission = AdpClientCredentialsTransmission.FORM_BODY,
                    retryPolicy = null,
                ),
            )

        assertEquals("token-456", provider.getAccessToken())
        assertEquals("/auth/oauth/v2/token", capturedRequest.url.encodedPath)
        assertEquals(null, capturedRequest.headers[HttpHeaders.Authorization])
        assertContains(capturedRequest.bodyText(), "grant_type=client_credentials")
        assertContains(capturedRequest.bodyText(), "client_id=body-client")
        assertContains(capturedRequest.bodyText(), "client_secret=body-secret")
    }

    @Test
    fun `getWorkers applies OData and masked false accept header`() = runTest {
        lateinit var capturedRequest: HttpRequestData
        val client =
            testClient { request ->
                capturedRequest = request
                respondJson(
                    """
                    {
                      "workers": [
                        {
                          "associateOID": "AOID-1"
                        }
                      ]
                    }
                    """.trimIndent(),
                )
            }

        val api = KtorAdpApi(client, config = AdpApi.Config(staticAccessToken = "token", retryPolicy = null))
        val response =
            api.getWorkers(
                query =
                    AdpODataQuery(
                        select = listOf("workers/person/legalName", "workers/associateOID"),
                        filter = "workers/status/statusCode/codeValue eq 'A'",
                        top = 5,
                        skip = 10,
                    ),
                masked = false,
                preventCache = true,
            )

        assertEquals("/hr/v2/workers", capturedRequest.url.encodedPath)
        assertEquals("Bearer token", capturedRequest.headers[HttpHeaders.Authorization])
        assertEquals(ADP_JSON_MASKED_FALSE, capturedRequest.headers[HttpHeaders.Accept])
        assertEquals("workers/person/legalName,workers/associateOID", capturedRequest.url.parameters["\$select"])
        assertEquals("workers/status/statusCode/codeValue eq 'A'", capturedRequest.url.parameters["\$filter"])
        assertEquals("5", capturedRequest.url.parameters["\$top"])
        assertEquals("10", capturedRequest.url.parameters["\$skip"])
        assertTrue(capturedRequest.url.parameters["preventCache"]?.isNotBlank() == true)
        assertEquals(
            "AOID-1",
            response
                .jsonObjectOrNull()
                ?.get("workers")
                ?.jsonArray
                ?.firstOrNull()
                ?.jsonObject
                ?.get("associateOID")
                ?.jsonPrimitive
                ?.content,
        )
    }

    @Test
    fun `event metadata appends meta and submitEvent posts json payload`() = runTest {
        val seenPaths = mutableListOf<String>()
        val seenBodies = mutableListOf<String>()
        val client =
            testClient { request ->
                seenPaths += request.url.encodedPath
                if (request.method == HttpMethod.Post) {
                    seenBodies += request.bodyText()
                }
                respondJson("""{"status":"ok"}""")
            }

        val api = KtorAdpApi(client, config = AdpApi.Config(staticAccessToken = "token", retryPolicy = null))
        api.getEventMetadata("/events/hr/v1/worker.hire")
        api.submitEvent(
            AdpEventRequest(
                path = "/events/hr/v1/worker.hire",
                payload =
                    buildJsonObject {
                        put(
                            "events",
                            buildJsonObject {
                                put("example", "payload")
                            },
                        )
                    },
            ),
        )

        assertEquals("/events/hr/v1/worker.hire/meta", seenPaths[0])
        assertEquals("/events/hr/v1/worker.hire", seenPaths[1])
        assertContains(seenBodies.single(), "\"events\"")
    }

    @Test
    fun `worker operation status encodes select parameter`() = runTest {
        lateinit var capturedRequest: HttpRequestData
        val client =
            testClient { request ->
                capturedRequest = request
                respondJson("""{"processingStatus":"COMPLETE"}""")
            }

        val api = KtorAdpApi(client, config = AdpApi.Config(staticAccessToken = "token", retryPolicy = null))
        val response =
            api.getWorkerOperationStatus(
                operationKey = "abc123",
                select = listOf("processingStatus"),
            )

        assertEquals("/core/v1/operations/workerInformationManagement/hr.v2.workers/abc123", capturedRequest.url.encodedPath)
        assertEquals("processingStatus", capturedRequest.url.parameters["\$select"])
        assertEquals("COMPLETE", response.body.jsonObject["processingStatus"]?.jsonPrimitive?.content)
    }

    @Test
    fun `http errors extract ADP confirm message`() = runTest {
        val client =
            testClient {
                respondJson(
                    """
                    {
                      "confirmMessage": {
                        "resourceMessages": [
                          {
                            "processMessages": [
                              {
                                "userMessage": {
                                  "messageTxt": "Forbidden - No access for given employee ID!!!"
                                }
                              }
                            ]
                          }
                        ]
                      }
                    }
                    """.trimIndent(),
                    status = HttpStatusCode.Forbidden,
                )
            }

        val api = KtorAdpApi(client, config = AdpApi.Config(staticAccessToken = "token", retryPolicy = null))
        val error =
            assertFailsWith<AdpApiError.Http> {
                api.getWorkers()
            }

        assertEquals(403, error.status)
        assertContains(error.adpMessage.orEmpty(), "No access for given employee ID")
    }

    @Test
    fun `missing token configuration fails fast`() = runTest {
        val api = KtorAdpApi(testClient { error("Request should not run") }, config = AdpApi.Config(retryPolicy = null))

        val error =
            assertFailsWith<AdpApiError.InvalidInput> {
                api.getWorkers()
            }

        assertContains(error.message.orEmpty(), "staticAccessToken or tokenProvider")
    }

    @Test
    fun `payroll helpers send ADP payroll headers and expected level filter parameters`() = runTest {
        val seenRequests = mutableListOf<HttpRequestData>()
        val client =
            testClient { request ->
                seenRequests += request
                respondJson("""{"status":"ok"}""")
            }

        val api = KtorAdpApi(client, config = AdpApi.Config(staticAccessToken = "token", retryPolicy = null))
        val context = payrollContext()

        api.getPayrollOutputDefault(context)
        api.getPayrollSummary("item-1", context)
        api.getAssociatePayments("item-1", "assoc-1", context)
        api.getPayrollWageGarnishments("item-1", context)

        assertEquals("/payroll/v2/payroll-output", seenRequests[0].url.encodedPath)
        assertEquals("default", seenRequests[0].url.parameters["level"])
        assertPayrollHeaders(seenRequests[0], context)

        assertEquals("/payroll/v2/payroll-output", seenRequests[1].url.encodedPath)
        assertEquals("payroll", seenRequests[1].url.parameters["level"])
        assertEquals("itemID eq item-1", seenRequests[1].url.parameters["\$filter"])
        assertPayrollHeaders(seenRequests[1], context)

        assertEquals("/payroll/v2/payroll-output", seenRequests[2].url.encodedPath)
        assertEquals("pay", seenRequests[2].url.parameters["level"])
        assertEquals(
            "itemID eq item-1 and associatePayments/associateOID eq assoc-1",
            seenRequests[2].url.parameters["\$filter"],
        )
        assertPayrollHeaders(seenRequests[2], context)

        assertEquals("/payroll/v2/wage-garnishments", seenRequests[3].url.encodedPath)
        assertEquals("itemID eq item-1", seenRequests[3].url.parameters["\$filter"])
        assertPayrollHeaders(seenRequests[3], context)
    }

    @Test
    fun `payroll section helpers set prefer header for summary and allocation detail endpoints`() = runTest {
        val seenRequests = mutableListOf<HttpRequestData>()
        val client =
            testClient { request ->
                seenRequests += request
                respondJson("""{"status":"ok"}""")
            }

        val api = KtorAdpApi(client, config = AdpApi.Config(staticAccessToken = "token", retryPolicy = null))
        val context = payrollContext(roleCode = "employee")

        api.getAssociatePaymentSummaryEarnings("item-2", context)
        api.getAssociatePaymentAllocationsEarnings("item-2", context)

        assertEquals(
            "/payroll/v1/payroll-output/item-2/associate-payment-summary/earnings",
            seenRequests[0].url.encodedPath,
        )
        assertEquals("level=pay", seenRequests[0].headers["Prefer"])
        assertPayrollHeaders(seenRequests[0], context, prefer = "level=pay")

        assertEquals(
            "/payroll/v1/payroll-output/item-2/associate-payment-allocations/earnings",
            seenRequests[1].url.encodedPath,
        )
        assertEquals("level=details", seenRequests[1].headers["Prefer"])
        assertPayrollHeaders(seenRequests[1], context, prefer = "level=details")
    }

    @Test
    fun `skillmarket HR event helpers post the expected payloads and headers`() = runTest {
        val seenRequests = mutableListOf<HttpRequestData>()
        val client =
            testClient { request ->
                seenRequests += request
                respondJson("""{"events":[{"eventStatusCode":{"codeValue":"complete"}}]}""")
            }

        val api = KtorAdpApi(client, config = AdpApi.Config(staticAccessToken = "token", retryPolicy = null))
        val headers = mapOf("X-ADP-Test" to "skillmarket")

        api.saveGender(oid = "AOID-1", genderCode = "F", headers = headers)
        api.saveEthnicity(oid = "AOID-1", ethnicityCode = "213-5", headers = headers)
        api.saveRace(oid = "AOID-1", raceCode = "1002-5", headers = headers)

        assertEquals("/events/hr/v1/worker.gender.change", seenRequests[0].url.encodedPath)
        assertEquals("/events/hr/v1/worker.ethnicity.change", seenRequests[1].url.encodedPath)
        assertEquals("/events/hr/v1/worker.race.change", seenRequests[2].url.encodedPath)
        seenRequests.forEach { request ->
            assertEquals("skillmarket", request.headers["X-ADP-Test"])
            assertEquals("Bearer token", request.headers[HttpHeaders.Authorization])
            assertEquals(ContentType.Application.Json.toString(), request.headers[HttpHeaders.Accept])
        }
        assertContains(seenRequests[0].bodyText(), "\"genderCode\"")
        assertContains(seenRequests[0].bodyText(), "\"codeValue\":\"F\"")
        assertContains(seenRequests[1].bodyText(), "\"ethnicityCode\"")
        assertContains(seenRequests[1].bodyText(), "\"codeValue\":\"213-5\"")
        assertContains(seenRequests[2].bodyText(), "\"raceCode\"")
        assertContains(seenRequests[2].bodyText(), "\"identificationMethodCode\":{\"codeValue\":\"SID\"}")
    }
}

private fun payrollContext(
    adpUserId: String = "any.user@adp.com",
    sor: String = "AutoPay",
    realm: String = "ISI",
    serverSessionId: String = "sess-1",
    orgOid: String = "ORG1",
    associateOid: String = "AOID1",
    roleCode: String = "practitioner",
    consumerAppOid: String = "APP1",
    regionCode: String = "APL3",
): AdpPayrollContext =
    AdpPayrollContext(
        adpUserId = adpUserId,
        sor = sor,
        realm = realm,
        serverSessionId = serverSessionId,
        orgOid = orgOid,
        associateOid = associateOid,
        roleCode = roleCode,
        consumerAppOid = consumerAppOid,
        regionCode = regionCode,
    )

private fun assertPayrollHeaders(
    request: HttpRequestData,
    context: AdpPayrollContext,
    prefer: String? = null,
) {
    assertEquals("Bearer token", request.headers[HttpHeaders.Authorization])
    assertEquals(ContentType.Application.Json.toString(), request.headers[HttpHeaders.Accept])
    assertEquals(context.adpUserId, request.headers["adp-userid"])
    assertEquals(context.sor, request.headers["sor"])
    assertEquals(context.realm, request.headers["realm"])
    assertEquals(context.serverSessionId, request.headers["sm_serversessionid"])
    assertEquals(context.orgOid, request.headers["orgoid"])
    assertEquals(context.associateOid, request.headers["associateoid"])
    assertEquals(context.roleCode, request.headers["rolecode"])
    assertEquals(context.consumerAppOid, request.headers["consumerappoid"])
    assertEquals(context.regionCode, request.headers["ADPX-RegionCode"])
    assertEquals(prefer, request.headers["Prefer"])
}

private fun testClient(
    handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
): HttpClient =
    HttpClient(MockEngine(handler)) {
        install(HttpTimeout)
    }

private fun MockRequestHandleScope.respondJson(
    body: String,
    status: HttpStatusCode = HttpStatusCode.OK,
): HttpResponseData =
    respond(
        content = body,
        status = status,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
    )

private suspend fun HttpRequestData.bodyBytes(): ByteArray =
    when (val value = body) {
        is OutgoingContent.ByteArrayContent -> value.bytes()
        is OutgoingContent.ReadChannelContent -> readAll(value.readFrom())
        is OutgoingContent.WriteChannelContent -> {
            val channel = ByteChannel()
            value.writeTo(channel)
            channel.close()
            readAll(channel)
        }
        else -> value.toString().encodeToByteArray()
    }

private suspend fun HttpRequestData.bodyText(): String =
    when (val value = body) {
        is OutgoingContent.ByteArrayContent -> value.bytes().decodeToString()
        else -> bodyBytes().decodeToString()
    }

private suspend fun readAll(channel: ByteReadChannel): ByteArray {
    val chunks = mutableListOf<ByteArray>()
    val buffer = ByteArray(4096)
    var total = 0

    while (!channel.isClosedForRead) {
        val read = channel.readAvailable(buffer, 0, buffer.size)
        if (read < 0) break
        if (read == 0) continue
        chunks += buffer.copyOf(read)
        total += read
    }

    val out = ByteArray(total)
    var offset = 0
    chunks.forEach { chunk ->
        chunk.copyInto(out, destinationOffset = offset)
        offset += chunk.size
    }
    return out
}
