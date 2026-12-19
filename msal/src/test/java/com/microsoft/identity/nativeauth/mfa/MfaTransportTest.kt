// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.
@file:OptIn(ExperimentalMfaApi::class)

package com.microsoft.identity.nativeauth.mfa

import com.microsoft.identity.common.java.net.CancellationSignal
import com.microsoft.identity.common.java.net.HttpClient
import com.microsoft.identity.common.java.net.HttpResponse
import com.microsoft.identity.nativeauth.mfa.internal.MfaEndpointPolicy
import com.microsoft.identity.nativeauth.mfa.internal.MfaErrorCode
import com.microsoft.identity.nativeauth.mfa.internal.MfaProtocolException
import com.microsoft.identity.nativeauth.mfa.internal.MfaServiceClient
import com.microsoft.identity.nativeauth.mfa.internal.MfaWireRequest
import com.microsoft.identity.nativeauth.mfa.internal.MfaXml
import com.microsoft.identity.nativeauth.mfa.internal.UrlConnectionMfaTransport
import com.microsoft.identity.nativeauth.mfa.internal.mfaOperation
import java.net.URI
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.verifyNoInteractions

class MfaTransportTest {
    private fun HttpClient.loopback(url: URL): HttpClient = object : HttpClient by this {
        override fun method(
            httpMethod: HttpClient.HttpMethod, requestUrl: URL,
            requestHeaders: Map<String, String>, requestContent: ByteArray?
        ): HttpResponse = this@loopback.method(httpMethod, url, requestHeaders, requestContent)
    }

    @Test
    fun `request deadline cancels in-flight I O without retrying`() = runBlocking {
        val cancelled = CountDownLatch(1)
        val attempts = AtomicInteger()
        val client = object : HttpClient by UrlConnectionMfaTransport.defaultClient() {
            override fun method(
                httpMethod: HttpClient.HttpMethod, requestUrl: URL,
                requestHeaders: Map<String, String>, requestContent: ByteArray?
            ): HttpResponse {
                attempts.incrementAndGet()
                checkNotNull(CancellationSignal.getCurrentThreadSignal())
                    .registerOnCancel { cancelled.countDown() }
                check(cancelled.await(5, TimeUnit.SECONDS))
                return HttpResponse(200, "<response/>", emptyMap())
            }
        }
        val transport = UrlConnectionMfaTransport(client, requestTimeoutMillis = 1_000)
        val failure = runCatching {
            transport.send(MfaWireRequest(URI("https://${MfaTestFixture.HOST}/pad"), emptyMap(), byteArrayOf()))
        }.exceptionOrNull()
        assertEquals(MfaErrorCode.TRANSPORT_FAILURE, (failure as MfaProtocolException).code)
        assertTrue(cancelled.await(1, TimeUnit.SECONDS))
        assertEquals(1, attempts.get())
    }

    @Test
    fun `503 and redirect responses never replay or follow a mutation despite queued success`() = runBlocking {
        val first = listOf(
            MockResponse().setResponseCode(503).setHeader("Retry-After", "0"),
            MockResponse().setResponseCode(302).setHeader("Location", "/redirected")
        )
        for (response in first) {
            MockWebServer().use { server ->
                server.enqueue(response)
                val success = MfaTestFixture().soap("ActivateNew", listOf(MfaXml("ActivateNewResult", "true")))
                server.enqueue(MockResponse().setResponseCode(200).setBody(String(success.body, Charsets.UTF_8)))
                server.start()
                // Test-only redirection to a loopback server; the product client configuration is unchanged.
                val loopback = UrlConnectionMfaTransport.defaultClient().loopback(server.url("/sas").toUrl())
                val service = MfaServiceClient(UrlConnectionMfaTransport(loopback), "com.contoso.mfatest", "1", "16", "Synthetic")
                val result = runCatching {
                    mfaOperation {
                        service.activation("ActivateNew", URI("https://${MfaTestFixture.HOST}/PfPaWs.asmx"),
                            listOf(MfaXml("activationParams")))
                    }
                }
                assertTrue((result.exceptionOrNull() as MfaSdkException).isGeneralError())
                assertEquals(1, server.requestCount)
                assertEquals("POST", server.takeRequest(5, TimeUnit.SECONDS)?.method)
            }
        }
    }

    @Test
    fun `Graph uses only the status and never follows or replays a DELETE`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = UrlConnectionMfaTransport.defaultGraphClient().loopback(server.url("/graph").toUrl())
            val sas = mock(HttpClient::class.java)
            val transport = UrlConnectionMfaTransport(sas, requestTimeoutMillis = 2_000, graphClient = client)
            val service = MfaServiceClient(transport, "test", "1", "16", "Synthetic")
            val endpoint = MfaEndpointPolicy.authenticatorMethod(MfaTestFixture.account().objectId, "method-1")
            val responses = listOf(
                MockResponse().setResponseCode(204) to null,
                // Advertise a body but keep the connection open without sending it.
                MockResponse().setResponseCode(404).setHeader("Content-Length", "1") to null,
                MockResponse().setResponseCode(404).setBody(Buffer().write(ByteArray(MfaXml.LIMIT + 1) { -1 })) to null,
                MockResponse().setResponseCode(307).setHeader("Location", "/redirected") to MfaErrorCode.SERVICE_REJECTED,
                MockResponse().setResponseCode(503).setHeader("Retry-After", "0") to MfaErrorCode.SERVICE_REJECTED,
                MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) to MfaErrorCode.TRANSPORT_FAILURE,
                MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) to MfaErrorCode.TRANSPORT_FAILURE
            )
            for ((response, _) in responses) server.enqueue(response)
            // If the final ambiguous request is replayed, the second send would appear to succeed.
            server.enqueue(MockResponse().setResponseCode(404))
            for ((index, case) in responses.withIndex()) {
                val error = runCatching { service.deleteAuthenticatorMethod(endpoint, "graph-token") }.exceptionOrNull()
                if (case.second == null) assertNull(error) else assertEquals(case.second, (error as MfaProtocolException).code)
                assertEquals(index + 1, server.requestCount)
                val request = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
                assertEquals("DELETE", request.method)
                assertEquals("Bearer graph-token", request.getHeader("Authorization"))
                assertEquals(0L, request.bodySize)
            }
            val failure = runCatching {
                transport.send(MfaWireRequest(URI("https://${MfaTestFixture.HOST}/pad"), emptyMap(), byteArrayOf(),
                    HttpClient.HttpMethod.DELETE))
            }.exceptionOrNull()

            assertEquals(MfaErrorCode.UNTRUSTED_ENDPOINT, (failure as MfaProtocolException).code)
            assertEquals(responses.size, server.requestCount)
            verifyNoInteractions(sas)
        }
    }
}
