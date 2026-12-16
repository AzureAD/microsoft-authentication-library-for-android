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
import org.junit.Assert.*
import org.junit.Test

class MfaTransportTest {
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
                val product = UrlConnectionMfaTransport.defaultClient()
                val loopback = object : HttpClient by product {
                    override fun method(
                        httpMethod: HttpClient.HttpMethod, requestUrl: URL,
                        requestHeaders: Map<String, String>, requestContent: ByteArray?
                    ): HttpResponse = product.method(httpMethod, server.url("/sas").toUrl(), requestHeaders, requestContent)
                }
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
    fun `Graph deletion sends one bodiless DELETE and rejects other DELETE destinations`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(204))
            server.start()
            val product = UrlConnectionMfaTransport.defaultClient()
            val loopback = object : HttpClient by product {
                override fun method(
                    httpMethod: HttpClient.HttpMethod, requestUrl: URL,
                    requestHeaders: Map<String, String>, requestContent: ByteArray?
                ): HttpResponse = product.method(httpMethod, server.url("/graph").toUrl(), requestHeaders, requestContent)
            }
            val transport = UrlConnectionMfaTransport(loopback)
            MfaServiceClient(transport, "com.contoso.mfatest", "1", "16", "Synthetic").deleteAuthenticatorMethod(
                MfaEndpointPolicy.authenticatorMethod(MfaTestFixture.account().objectId, "method-1"), "graph-token")
            val failure = runCatching {
                transport.send(MfaWireRequest(URI("https://${MfaTestFixture.HOST}/pad"), emptyMap(), byteArrayOf(),
                    HttpClient.HttpMethod.DELETE))
            }.exceptionOrNull()

            assertEquals(MfaErrorCode.UNTRUSTED_ENDPOINT, (failure as MfaProtocolException).code)
            assertEquals(1, server.requestCount)
            val request = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            assertEquals("DELETE", request.method)
            assertEquals("Bearer graph-token", request.getHeader("Authorization"))
            assertEquals(0L, request.bodySize)
        }
    }
}
