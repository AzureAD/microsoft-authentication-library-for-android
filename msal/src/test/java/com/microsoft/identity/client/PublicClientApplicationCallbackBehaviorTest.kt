// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.

package com.microsoft.identity.client

import com.microsoft.identity.client.exception.MsalClientException
import com.microsoft.identity.client.exception.MsalDeclinedScopeException
import com.microsoft.identity.client.exception.MsalException
import com.microsoft.identity.common.java.cache.ICacheRecord
import com.microsoft.identity.common.java.commands.CommandCallback
import com.microsoft.identity.common.java.dto.AccessTokenRecord
import com.microsoft.identity.common.java.exception.BaseException
import com.microsoft.identity.common.java.exception.ClientException
import com.microsoft.identity.common.java.result.ILocalAuthenticationResult
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentCaptor
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner

/** Covers public callback routing and synchronous silent-result bridging without a dispatcher thread. */
@RunWith(RobolectricTestRunner::class)
class PublicClientApplicationCallbackBehaviorTest {
    @Test
    fun commandCallback_deliversAdaptedSuccessfulResult() {
        val application = ClassicMsalTestData.application()
        val callback = Mockito.mock(SilentAuthenticationCallback::class.java)
        val parameters = request()

        commandCallback(application, callback, parameters).onTaskCompleted(localResult())

        val result = ArgumentCaptor.forClass(IAuthenticationResult::class.java)
        Mockito.verify(callback).onSuccess(result.capture())
        assertEquals("home-user", result.value.account.id)
        assertEquals("Bearer test-access-token", result.value.authorizationHeader)
        Mockito.verify(callback, Mockito.never()).onError(Mockito.any())
    }

    @Test
    fun commandCallback_declinedScopesBecomeRecoverableErrorInsteadOfSuccess() {
        val application = ClassicMsalTestData.application()
        val callback = Mockito.mock(SilentAuthenticationCallback::class.java)
        val parameters = AcquireTokenSilentParameters.Builder()
            .withScopes(listOf("User.Read", "Mail.Read"))
            .build()

        commandCallback(application, callback, parameters).onTaskCompleted(localResult())

        val error = ArgumentCaptor.forClass(MsalException::class.java)
        Mockito.verify(callback).onError(error.capture())
        val declined = error.value as MsalDeclinedScopeException
        assertEquals(listOf("mail.read"), declined.declinedScopes)
        assertEquals(listOf("User.Read"), declined.silentParametersForGrantedScopes.scopes)
        Mockito.verify(callback, Mockito.never()).onSuccess(Mockito.any())
    }

    @Test
    fun commandCallback_preservesErrorCauseAndInteractiveCancellation() {
        val application = ClassicMsalTestData.application()
        val callback = Mockito.mock(AuthenticationCallback::class.java)
        val commandCallback = commandCallback(application, callback, request())
        val cause = ClientException("synthetic_error", "test failure")

        commandCallback.onError(cause)
        commandCallback.onCancel()

        val error = ArgumentCaptor.forClass(MsalException::class.java)
        Mockito.verify(callback).onError(error.capture())
        assertEquals("synthetic_error", error.value.errorCode)
        assertSame(cause, error.value.cause)
        Mockito.verify(callback).onCancel()
    }

    @Test
    fun commandCallback_silentCancellationIsRejectedRatherThanSilentlyLost() {
        val callback = Mockito.mock(SilentAuthenticationCallback::class.java)
        try {
            commandCallback(ClassicMsalTestData.application(), callback, request()).onCancel()
            fail("Silent cancellation must be rejected")
        } catch (exception: IllegalStateException) {
            assertEquals("Silent requests cannot be cancelled.", exception.message)
        }
        Mockito.verifyNoInteractions(callback)
    }

    @Test
    fun loadAccountsCallback_preservesNullVersusEmptyAndMapsErrors() {
        val callback = Mockito.mock(IPublicClientApplication.LoadAccountsCallback::class.java)
        val bridge = PublicClientApplication.getLoadAccountsCallback(callback)

        bridge.onTaskCompleted(null)
        bridge.onTaskCompleted(emptyList())
        bridge.onTaskCompleted(listOf(ClassicMsalTestData.record()))
        val cause = ClientException("load_failed", "test failure")
        bridge.onError(cause)
        bridge.onCancel()

        Mockito.verify(callback).onTaskCompleted(null)
        Mockito.verify(callback).onTaskCompleted(emptyList())
        Mockito.verify(callback).onTaskCompleted(Mockito.argThat {
            it != null && it.size == 1 && it[0].id == "home-user"
        })
        val error = ArgumentCaptor.forClass(MsalException::class.java)
        Mockito.verify(callback).onError(error.capture())
        assertEquals("load_failed", error.value.errorCode)
        assertSame(cause, error.value.cause)
    }

    @Test
    fun synchronousSilent_acquiresCallbackResultWithoutChangingRequestIdentity() {
        val application = ClassicMsalTestData.application()
        val expected = Mockito.mock(IAuthenticationResult::class.java)
        val request = request()
        Mockito.doAnswer {
            it.getArgument<AcquireTokenSilentParameters>(0).callback.onSuccess(expected)
            null
        }.`when`(application).acquireTokenSilentAsyncInternal(Mockito.any(), Mockito.eq("test-api"))

        val actual = application.acquireTokenSilentInternal(request, "test-api")

        assertSame(expected, actual)
        Mockito.verify(application).acquireTokenSilentAsyncInternal(request, "test-api")
        assertNotNull(request.callback)
    }

    @Test
    fun synchronousSilent_throwsOriginalCallbackError() {
        val application = ClassicMsalTestData.application()
        val expected = MsalClientException("synthetic_error", "test failure")
        Mockito.doAnswer {
            it.getArgument<AcquireTokenSilentParameters>(0).callback.onError(expected)
            null
        }.`when`(application).acquireTokenSilentAsyncInternal(Mockito.any(), Mockito.eq("test-api"))

        try {
            application.acquireTokenSilentInternal(request(), "test-api")
            fail("Synchronous acquisition must propagate callback errors")
        } catch (exception: MsalException) {
            assertSame(expected, exception)
        }
    }

    @Test
    fun synchronousSilent_rejectsCallerCallbackBeforeStartingWork() {
        val application = ClassicMsalTestData.application()
        val callback = Mockito.mock(SilentAuthenticationCallback::class.java)
        val request = AcquireTokenSilentParameters.Builder()
            .withScopes(listOf("User.Read")).withCallback(callback).build()

        try {
            application.acquireTokenSilentInternal(request, "test-api")
            fail("Synchronous acquisition must own the callback")
        } catch (exception: IllegalArgumentException) {
            assertEquals("Do not provide callback for synchronous methods", exception.message)
        }
        Mockito.verify(application, Mockito.never()).acquireTokenSilentAsyncInternal(Mockito.any(), Mockito.anyString())
        Mockito.verifyNoInteractions(callback)
    }

    @Suppress("UNCHECKED_CAST")
    private fun commandCallback(
        application: PublicClientApplication,
        callback: SilentAuthenticationCallback,
        parameters: TokenParameters
    ) = application.getCommandCallback(callback, parameters) as
        CommandCallback<ILocalAuthenticationResult, BaseException>

    private fun request() = AcquireTokenSilentParameters.Builder()
        .withScopes(listOf("User.Read"))
        .fromAuthority("https://login.microsoftonline.com/home-tenant")
        .build()

    private fun localResult(): ILocalAuthenticationResult {
        val accessToken = AccessTokenRecord().apply {
            secret = "test-access-token"
            accessTokenType = "Bearer"
            expiresOn = "1700000000"
            target = "User.Read"
        }
        val result = Mockito.mock(ILocalAuthenticationResult::class.java)
        Mockito.`when`(result.scope).thenReturn(arrayOf("User.Read"))
        Mockito.`when`(result.cacheRecordWithTenantProfileData).thenReturn(
            listOf<ICacheRecord>(ClassicMsalTestData.record(accessToken = accessToken))
        )
        return result
    }
}
