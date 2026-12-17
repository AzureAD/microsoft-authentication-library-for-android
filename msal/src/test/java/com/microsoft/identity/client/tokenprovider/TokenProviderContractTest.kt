// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.
@file:OptIn(ExperimentalMfaApi::class)

package com.microsoft.identity.client.tokenprovider

import com.microsoft.identity.client.IAuthenticationResult
import com.microsoft.identity.client.IMultiTenantAccount
import com.microsoft.identity.client.ITenantProfile
import com.microsoft.identity.client.exception.MsalClientException
import com.microsoft.identity.common.java.util.SchemaUtil.MISSING_FROM_THE_TOKEN_RESPONSE
import com.microsoft.identity.nativeauth.mfa.ExperimentalMfaApi
import java.util.Date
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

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
    fun `MSAL results map the identity of the token's tenant profile`() {
        val home = profile<IMultiTenantAccount>("home-tenant", "home-object")
        val guest = profile<ITenantProfile>("guest-tenant", "guest-object")
        `when`(home.tenantProfiles).thenReturn(mapOf("guest-tenant" to guest))
        val expiresOn = Date(1_000L)

        val mapped = TokenProviderResult.from(authenticationResult("GUEST-TENANT", home, expiresOn))

        assertEquals("access-token", mapped.accessToken)
        assertEquals("GUEST-TENANT", mapped.tenantId)
        assertEquals("guest-object", mapped.objectId)
        assertEquals(expiresOn, mapped.expiresOn)
        assertEquals(listOf("scope"), mapped.scopes)
        assertEquals("Bearer", mapped.authenticationScheme)
        assertNull(mapped.authorityHost)
        assertEquals("home-object", TokenProviderResult.from(authenticationResult("home-tenant", home)).objectId)
        for (tenantId in listOf(null, "", "other-tenant")) {
            assertThrows(MsalClientException::class.java) {
                TokenProviderResult.from(authenticationResult(tenantId, home))
            }
        }
    }

    @Test
    fun `restored home metadata is usable only for its tenant and cannot mask conflicting claims`() {
        val home = mock(IMultiTenantAccount::class.java)
        `when`(home.claims).thenReturn(null)
        `when`(home.tenantId).thenReturn("home-tenant")
        `when`(home.id).thenReturn("home-object")
        val guest = profile<ITenantProfile>("guest-tenant", "guest-object")
        `when`(home.tenantProfiles).thenReturn(mapOf("guest-tenant" to guest))

        assertEquals("home-object", TokenProviderResult.from(authenticationResult("HOME-TENANT", home)).objectId)
        assertEquals("guest-object", TokenProviderResult.from(authenticationResult("GUEST-TENANT", home)).objectId)
        assertThrows(MsalClientException::class.java) { TokenProviderResult.from(authenticationResult("unrelated", home)) }
        for (invalid in listOf("", " ", MISSING_FROM_THE_TOKEN_RESPONSE)) {
            `when`(home.id).thenReturn(invalid)
            assertThrows(MsalClientException::class.java) { TokenProviderResult.from(authenticationResult("home-tenant", home)) }
        }
        `when`(home.id).thenReturn("home-object")
        val conflict = profile<ITenantProfile>("home-tenant", "different-object")
        `when`(home.tenantProfiles).thenReturn(mapOf("home-tenant" to conflict))
        assertThrows(MsalClientException::class.java) { TokenProviderResult.from(authenticationResult("home-tenant", home)) }
    }

    @Test
    fun `request and result strings do not disclose tokens claims or account metadata`() {
        val sensitive = "sensitive-test-value"
        val parameters = TokenProviderParameters(sensitive, listOf(sensitive), sensitive, sensitive, sensitive, sensitive)
        val result = TokenProviderResult(sensitive, null, listOf(sensitive), sensitive, sensitive, sensitive)

        assertFalse(parameters.toString().contains(sensitive))
        assertFalse(result.toString().contains(sensitive))
    }

    private inline fun <reified T : com.microsoft.identity.client.IAccount> profile(tenantId: String, objectId: String): T =
        mock(T::class.java).also { `when`(it.claims).thenReturn(mapOf("tid" to tenantId, "oid" to objectId)) }

    private fun authenticationResult(
        tenantId: String?,
        account: IMultiTenantAccount,
        expiresOn: Date = Date()
    ): IAuthenticationResult = mock(IAuthenticationResult::class.java).also {
        `when`(it.tenantId).thenReturn(tenantId)
        `when`(it.account).thenReturn(account)
        `when`(it.accessToken).thenReturn("access-token")
        `when`(it.expiresOn).thenReturn(expiresOn)
        `when`(it.scope).thenReturn(arrayOf("scope"))
        `when`(it.authenticationScheme).thenReturn("Bearer")
    }

    private fun parameters() = TokenProviderParameters("https://example.invalid/tenant", listOf("scope"))

    private fun tokenResult() = TokenProviderResult("test-token", null, listOf("scope"), "tenant", "object", "Bearer")
}
