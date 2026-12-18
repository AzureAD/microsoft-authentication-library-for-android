// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.
@file:OptIn(ExperimentalMfaApi::class)

package com.microsoft.identity.client.tokenprovider

import com.microsoft.identity.client.IAuthenticationResult
import com.microsoft.identity.client.exception.MsalClientException
import com.microsoft.identity.nativeauth.mfa.ExperimentalMfaApi
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock

class TokenProviderContractTest {
    @Test
    fun `callback provider runs off caller thread and accepts only its first completion`() = runBlocking {
        val caller = Thread.currentThread()
        val providerThread = AtomicReference<Thread>()
        val result = tokenResult()
        val provider = TokenProvider.from { _, callback ->
            providerThread.set(Thread.currentThread())
            callback.onSuccess(result)
            callback.onError(Exception("Late error"))
            callback.onSuccess(tokenResult())
            null
        }

        assertSame(result, provider.getAccessToken(parameters()))
        assertFalse(caller === providerThread.get())
    }

    @Test
    fun `callback and synchronous provider failures preserve identity including sign-in cancellation`() = runBlocking {
        for (error in listOf(Exception("Host failure"), CancellationException("Sign-in dismissed"))) {
            for (throwsDirectly in listOf(false, true)) {
                val provider = TokenProvider.from { _, callback ->
                    if (throwsDirectly) throw error
                    callback.onError(error)
                    null
                }
                assertSame(error, runCatching { provider.getAccessToken(parameters()) }.exceptionOrNull())
            }
        }
    }

    @Test
    fun `cancel during provider startup cancels eventual handle once and ignores late completion`() = runBlocking {
        val entered = CountDownLatch(1)
        val returnHandle = CountDownLatch(1)
        val cancellations = AtomicInteger()
        val callback = AtomicReference<CallbackTokenProvider.Callback>()
        val provider = TokenProvider.from { _, completion ->
            callback.set(completion)
            entered.countDown()
            check(returnHandle.await(5, TimeUnit.SECONDS))
            CallbackTokenProvider.Cancellation { cancellations.incrementAndGet() }
        }
        val result = async(start = CoroutineStart.UNDISPATCHED) { provider.getAccessToken(parameters()) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            result.cancel()
            result.cancel()
        } finally {
            returnHandle.countDown()
        }
        result.join()
        callback.get().onSuccess(tokenResult())
        callback.get().onError(Exception("Late error"))
        assertEquals(1, cancellations.get())
        assertTrue(result.isCancelled)
    }

    @Test
    fun `from rejects results that are not MSAL authentication results`() {
        assertThrows(MsalClientException::class.java) {
            TokenProviderResult.from(mock(IAuthenticationResult::class.java))
        }
    }

    @Test
    fun `request and result strings do not disclose tokens claims or account metadata`() {
        val sensitive = "sensitive-test-value"
        val parameters = TokenProviderParameters(sensitive, listOf(sensitive), sensitive, sensitive, sensitive, sensitive)
        val result = TokenProviderResult(sensitive, null, listOf(sensitive), sensitive, sensitive, sensitive)

        assertFalse(parameters.toString().contains(sensitive))
        assertFalse(result.toString().contains(sensitive))
    }

    private fun parameters() = TokenProviderParameters("https://example.invalid/tenant", listOf("scope"))

    private fun tokenResult() = TokenProviderResult("test-token", null, listOf("scope"), "tenant", "object", "Bearer")
}
