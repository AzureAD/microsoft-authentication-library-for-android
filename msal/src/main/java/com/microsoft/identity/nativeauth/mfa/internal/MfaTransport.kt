// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.
package com.microsoft.identity.nativeauth.mfa.internal

import com.microsoft.identity.common.java.net.CancellationSignal
import com.microsoft.identity.common.java.net.HttpClient
import com.microsoft.identity.common.java.net.NoRetryPolicy
import com.microsoft.identity.common.java.net.UrlConnectionHttpClient
import com.microsoft.identity.nativeauth.mfa.internal.MfaProtocolException as MfaSdkException
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink

internal class MfaWireRequest(
    val endpoint: URI,
    val headers: Map<String, String>,
    val body: ByteArray,
    val method: HttpClient.HttpMethod = HttpClient.HttpMethod.POST
)
internal class MfaWireResponse(val statusCode: Int, val body: ByteArray)
internal interface MfaTransport {
    suspend fun send(request: MfaWireRequest): MfaWireResponse
}

internal class MfaHttpTransport(
    private val client: HttpClient = defaultClient(),
    private val requestTimeoutMillis: Long = 45_000,
    private val graphClient: () -> OkHttpClient = { defaultGraphClient }
) : MfaTransport {
    override suspend fun send(request: MfaWireRequest): MfaWireResponse = withTimeoutOrNull(requestTimeoutMillis) {
        currentCoroutineContext().ensureActive()
        if (request.method == HttpClient.HttpMethod.DELETE) {
            val endpoint = MfaEndpointPolicy.graph(request.endpoint.toString())
            requireMfa(request.body.isEmpty())
            val delete = Request.Builder().url(endpoint.toURL()).delete(emptyOneShotBody).apply {
                request.headers.forEach { (name, value) -> header(name, value) }
            }.build()
            // Never decode an error body or record a user-specific URL in Common HTTP telemetry.
            val call = graphClient().newCall(delete)
            execute(call::cancel) {
                call.execute().use { MfaWireResponse(it.code, ByteArray(0)) }
            }
        } else {
            val url = MfaEndpointPolicy.service(request.endpoint.toString()).toURL()
            val body = request.body.copyOf()
            val signal = CancellationSignal()
            execute(signal::cancel) {
                CancellationSignal.setForCurrentThread(signal)
                try {
                    val response = client.method(request.method, url, request.headers, body)
                    MfaWireResponse(response.statusCode, response.body.orEmpty().toByteArray(Charsets.UTF_8))
                } finally {
                    CancellationSignal.clearCurrentThread()
                }
            }
        }
    } ?: fail(MfaErrorCode.TRANSPORT_FAILURE)

    private suspend fun execute(cancel: () -> Unit, send: () -> MfaWireResponse): MfaWireResponse =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancel() }
            Dispatchers.IO.asExecutor().execute {
                val result = try {
                    Result.success(send())
                } catch (_: Exception) {
                    Result.failure(MfaSdkException(MfaErrorCode.TRANSPORT_FAILURE))
                }
                if (continuation.isActive) {
                    result.fold(continuation::resume, continuation::resumeWithException)
                }
            }
        }

    companion object {
        // Even with connection retries off, a 503 with Retry-After: 0 can trigger an HTTP follow-up.
        // A one-shot, zero-length body forbids replay without putting any payload on the wire.
        private val emptyOneShotBody = object : RequestBody() {
            override fun contentType() = null
            override fun contentLength() = 0L
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) = Unit
        }

        val defaultGraphClient: OkHttpClient by lazy {
            OkHttpClient.Builder().retryOnConnectionFailure(false).followRedirects(false)
                .followSslRedirects(false).connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS).build()
        }

        fun defaultClient(): HttpClient = UrlConnectionHttpClient.builder()
            .retryPolicy(NoRetryPolicy())
            .connectTimeoutMs(15_000).readTimeoutMs(30_000)
            // Fixed-length streaming stops HttpURLConnection from silently resending the body.
            .followRedirects(false).useFixedLengthStreamingMode(true).useCaches(false)
            .maxResponseBodyBytes(MfaXml.LIMIT).strictUtf8Decoding(true).redactIOExceptionDetails(true)
            .build()
    }
}

internal class MfaServiceClient(
    private val transport: MfaTransport,
    val appName: String,
    val appVersion: String,
    val osVersion: String,
    val deviceName: String
) {
    suspend fun activation(
        operation: String, endpoint: URI, fields: List<MfaXml>
    ): MfaXml {
        val method = MfaXml(operation, attributes = mapOf("xmlns" to NAMESPACE), children = fields)
        val envelope = MfaXml("soap:Envelope", attributes = mapOf("xmlns:soap" to SOAP),
            children = listOf(MfaXml("soap:Body", children = listOf(method))))
        val response = send(operation, endpoint, envelope, mapOf("SOAPAction" to "$NAMESPACE/$operation"))
        requireMfa(response.name == "Envelope" && response.namespace == SOAP)
        val body = response.child("Body")
        requireMfa(body.namespace == SOAP)
        if (body.children.any { it.name == "Fault" }) {
            throw MfaSdkException(MfaErrorCode.SERVICE_REJECTED, "SOAPFault")
        }
        val result = body.child(operation + "Response", NAMESPACE)
        requireMfa(result.namespace == NAMESPACE)
        val outcome = result.value(operation + "Result").trim().lowercase()
        requireMfa(outcome in setOf("true", "false", "1", "0"))
        val code = result.child("error").value("Code").trim()
        requireMfa(code.matches(Regex("[0-9]{1,10}")))
        if (outcome == "false" || outcome == "0" || code != "0") {
            throw MfaSdkException(MfaErrorCode.SERVICE_REJECTED, code)
        }
        return result
    }

    suspend fun phoneApp(
        operation: String,
        endpoint: URI,
        fields: List<MfaXml>,
        headers: Map<String, String> = emptyMap()
    ): MfaXml {
        val tag = operation.replaceFirstChar { it.lowercaseChar() }
        val body = MfaXml("pfpMessage", attributes = mapOf("version" to "1.6"), children = listOf(
            MfaXml("header", children = listOf(MfaXml("source", children = listOf(
                MfaXml("component", attributes = mapOf("type" to "pfsvc"),
                    children = listOf(MfaXml("host", attributes = mapOf(
                        "ip" to "", "hostname" to "", "serverId" to ""))))
            )))),
            MfaXml("request", attributes = mapOf("request-id" to UUID.randomUUID().toString(),
                "async" to "0", "response-url" to "", "language" to "en"), children = listOf(
                MfaXml(if (tag.endsWith("Request")) tag else tag + "Request", children = fields)
            ))
        ))
        val result = send(operation, endpoint, body, headers + ("x-ms-mac-action" to operation))
        requireMfa(result.name == "pfpMessage" && result.namespace.isEmpty())
        val response = result.child("response")
        val status = response.child("status")
        val code = status.value("error-id").trim()
        requireMfa(code.matches(Regex("[0-9]{1,10}")))
        if (status.attributes["disposition"] != "success" || code != "0") {
            throw MfaSdkException(MfaErrorCode.SERVICE_REJECTED, code)
        }
        return response.child(tag.removeSuffix("Request") + "Response")
    }

    private suspend fun send(
        operation: String, endpoint: URI, body: MfaXml, headers: Map<String, String>
    ): MfaXml {
        currentCoroutineContext().ensureActive()
        MfaEndpointPolicy.service(endpoint.toString())
        val requestId = currentCoroutineContext()[MfaCorrelation]?.id ?: UUID.randomUUID().toString()
        val allHeaders = mapOf(
            "Content-Type" to "text/xml; charset=utf-8",
            "client-request-id" to requestId,
            "AppName" to appName, "AppVersion" to appVersion
        ) + headers
        requireMfa(allHeaders.all { (key, value) ->
            key.matches(Regex("[A-Za-z0-9-]{1,128}")) && isValidHeaderValue(value)
        })
        val response = transport.send(MfaWireRequest(endpoint, allHeaders,
            body.encoded().toByteArray(Charsets.UTF_8)))
        if (response.statusCode != 200) throw MfaSdkException(MfaErrorCode.TRANSPORT_FAILURE, "HTTP")
        val xml = MfaXml.parse(response.body)
        // Contract validation is not execution, even when wrapped in an otherwise valid response.
        fun hasValidationOnly(node: MfaXml): Boolean =
            node.name == "eeidContractValidation" || node.children.any(::hasValidationOnly)
        requireMfa(!hasValidationOnly(xml))
        return xml
    }

    fun context(guid: String, token: String, proof: String = "", needsDos: Boolean): MfaXml =
        MfaXml("phoneAppContext", children = listOf(
            MfaXml("guid", guid), MfaXml("oathCode", proof),
            MfaXml("needDosPreventer", if (needsDos) "yes" else "no"),
            MfaXml("deviceToken", token), MfaXml("version", appVersion), MfaXml("osVersion", osVersion)
        ))

    /** Sends one Graph DELETE; only HTTP 204 or 404 confirms that the method no longer exists. */
    suspend fun deleteAuthenticatorMethod(endpoint: URI, accessToken: String) {
        val requestId = currentCoroutineContext()[MfaCorrelation]?.id ?: UUID.randomUUID().toString()
        val response = transport.send(MfaWireRequest(endpoint,
            mapOf("Authorization" to "Bearer $accessToken", "client-request-id" to requestId),
            ByteArray(0), HttpClient.HttpMethod.DELETE))
        if (response.statusCode != 204 && response.statusCode != 404) {
            throw MfaSdkException(MfaErrorCode.SERVICE_REJECTED, response.statusCode.toString())
        }
    }

    companion object {
        const val NAMESPACE = "http://www.phonefactor.com/PfPaWs"
        const val SOAP = "http://schemas.xmlsoap.org/soap/envelope/"

        fun resolveAppVersion(versionName: String?, versionCode: Int): String =
            versionName?.takeIf { isValidHeaderValue(it) && it.isNotBlank() } ?: versionCode.toString()

        fun isValidHeaderValue(value: String): Boolean =
            value.length <= 4096 && value.all { it in ' '..'~' }
    }
}
