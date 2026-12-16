// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.
@file:OptIn(ExperimentalMfaApi::class)

package com.microsoft.identity.nativeauth.mfa

import com.microsoft.identity.common.java.net.HttpClient
import com.microsoft.identity.common.java.net.HttpResponse
import com.microsoft.identity.nativeauth.mfa.internal.MfaServiceClient
import com.microsoft.identity.nativeauth.mfa.internal.MfaXml
import com.microsoft.identity.nativeauth.mfa.internal.UrlConnectionMfaTransport
import com.microsoft.identity.nativeauth.mfa.internal.mfaOperation
import java.net.URI
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class MfaTransportTest {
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
}
