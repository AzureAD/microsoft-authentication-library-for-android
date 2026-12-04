// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.

package com.microsoft.identity.client

import com.microsoft.identity.client.exception.MsalClientException
import com.microsoft.identity.client.exception.MsalException
import com.microsoft.identity.client.exception.MsalUiRequiredException
import com.microsoft.identity.client.internal.controllers.MSALControllerFactory
import com.microsoft.identity.common.internal.commands.GenerateShrCommand
import com.microsoft.identity.common.internal.commands.GetPreferredAuthMethodFromAuthenticator
import com.microsoft.identity.common.java.commands.CommandCallback
import com.microsoft.identity.common.java.commands.ICommandResult.ResultStatus
import com.microsoft.identity.common.java.commands.parameters.GenerateShrCommandParameters
import com.microsoft.identity.common.java.controllers.CommandDispatcher
import com.microsoft.identity.common.java.controllers.CommandResult
import com.microsoft.identity.common.java.exception.BaseException
import com.microsoft.identity.common.java.exception.ClientException
import com.microsoft.identity.common.java.result.FinalizableResultFuture
import com.microsoft.identity.common.java.result.GenerateShrResult
import com.microsoft.identity.common.java.ui.PreferredAuthMethod
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentCaptor
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Covers SHR and preferred-auth command dispatch/result contracts without executing controllers. */
@RunWith(RobolectricTestRunner::class)
class PublicClientApplicationCommandBehaviorTest {
    private val account = AccountAdapter.adapt(listOf(ClassicMsalTestData.record())).single()
    private val pop = PoPAuthenticationScheme.builder()
        .withUrl(URL("https://example.com/resource"))
        .withHttpMethod(HttpMethod.GET)
        .withNonce("test-nonce")
        .build()

    @Test
    fun signedRequest_syncReturnsShrAndPreservesAccountAndPoPInputs() {
        val application = ClassicMsalTestData.application()
        withShrDispatch({ command ->
            val parameters = command.parameters as GenerateShrCommandParameters
            assertEquals(ClassicMsalTestData.HOME_ID, parameters.homeAccountId)
            assertSame(pop, parameters.popParameters)
            shrCallback(command).onTaskCompleted(GenerateShrResult().apply { shr = "signed-request" })
        }) {
            assertEquals("signed-request", application.generateSignedHttpRequest(account, pop))
        }
    }

    @Test
    fun signedRequest_syncMissingAccountBecomesUiRequiredError() {
        val application = ClassicMsalTestData.application()
        withShrDispatch({ command ->
            shrCallback(command).onError(ClientException("NO_ACCOUNT_FOUND", "not present"))
        }) {
            try {
                application.generateSignedHttpRequest(account, pop)
                fail("An unavailable account must require UI")
            } catch (exception: MsalUiRequiredException) {
                assertEquals(GenerateShrResult.Errors.NO_ACCOUNT_FOUND, exception.errorCode)
                assertTrue(exception.message.orEmpty().contains("could not be located"))
            }
        }
    }

    @Test
    fun signedRequest_syncGenericClientErrorPreservesCause() {
        val application = ClassicMsalTestData.application()
        val cause = ClientException("keystore_failure", "test failure")
        withShrDispatch({ command -> shrCallback(command).onError(cause) }) {
            try {
                application.generateSignedHttpRequest(account, pop)
                fail("Signing failure must be returned")
            } catch (exception: MsalClientException) {
                assertEquals("keystore_failure", exception.errorCode)
                assertSame(cause, exception.cause)
            }
        }
    }

    @Test
    fun signedRequest_syncInterruptedWaitUsesPublicClientErrorAndPreservesCause() {
        val application = ClassicMsalTestData.application()
        withShrDispatch({ }) {
            try {
                Thread.currentThread().interrupt()
                application.generateSignedHttpRequest(account, pop)
                fail("Interrupted signing wait must not hang or return a token")
            } catch (exception: MsalClientException) {
                assertTrue(exception.cause is InterruptedException)
                assertEquals(MsalClientException.UNKNOWN_ERROR, exception.errorCode)
            } finally {
                Thread.interrupted()
            }
        }
    }

    @Test
    fun signedRequest_asyncDeliversShrWithoutExecutingSigningController() {
        val application = ClassicMsalTestData.application()
        val callback = Mockito.mock(IPublicClientApplication.SignedHttpRequestRequestCallback::class.java)
        withShrDispatch({ command ->
            shrCallback(command).onTaskCompleted(GenerateShrResult().apply { shr = "async-signed-request" })
        }) {
            application.generateSignedHttpRequest(account, pop, callback)
        }

        Mockito.verify(callback).onTaskCompleted("async-signed-request")
        Mockito.verify(callback, Mockito.never()).onError(Mockito.any())
    }

    @Test
    fun signedRequest_asyncMapsMissingAccountToUiRequired() {
        val application = ClassicMsalTestData.application()
        val callback = Mockito.mock(IPublicClientApplication.SignedHttpRequestRequestCallback::class.java)
        withShrDispatch({ command ->
            shrCallback(command).onError(ClientException(GenerateShrResult.Errors.NO_ACCOUNT_FOUND, "missing"))
        }) {
            application.generateSignedHttpRequest(account, pop, callback)
        }

        val error = ArgumentCaptor.forClass(MsalException::class.java)
        Mockito.verify(callback).onError(error.capture())
        assertTrue(error.value is MsalUiRequiredException)
        Mockito.verify(callback, Mockito.never()).onTaskCompleted(Mockito.anyString())
    }

    @Test
    fun preferredAuth_completedCommandReturnsPreferredMethod() {
        assertEquals(PreferredAuthMethod.QR, preferredAuthResult(ResultStatus.COMPLETED, PreferredAuthMethod.QR))
    }

    @Test
    fun preferredAuth_cancellationFallsBackToNone() {
        assertEquals(PreferredAuthMethod.NONE, preferredAuthResult(ResultStatus.CANCEL, "cancelled"))
    }

    @Test
    fun preferredAuth_errorRethrowsOriginalServiceOrClientFailure() {
        val cause = ClientException("broker_error", "test failure")
        try {
            preferredAuthResult(ResultStatus.ERROR, cause)
            fail("Broker failure must not look like a supported preferred method")
        } catch (exception: BaseException) {
            assertSame(cause, exception)
        }
    }

    @Test
    fun preferredAuth_timeoutFallsBackToNoneWithoutWaitingForRealTime() {
        assertEquals(PreferredAuthMethod.NONE,
            preferredAuthResult(ResultStatus.COMPLETED, PreferredAuthMethod.QR, timeout = true))
    }

    private fun withShrDispatch(deliver: (GenerateShrCommand) -> Unit, block: () -> Unit) {
        Mockito.mockConstruction(MSALControllerFactory::class.java).use {
            Mockito.mockStatic(CommandDispatcher::class.java).use { dispatcher ->
                dispatcher.`when`<Unit> {
                    CommandDispatcher.submitSilent(Mockito.any(GenerateShrCommand::class.java))
                }.thenAnswer {
                    deliver(it.getArgument(0))
                    null
                }
                block()
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun shrCallback(command: GenerateShrCommand) =
        command.callback as CommandCallback<GenerateShrResult, BaseException>

    @Suppress("UNCHECKED_CAST")
    private fun preferredAuthResult(
        status: ResultStatus,
        result: Any,
        timeout: Boolean = false
    ): PreferredAuthMethod {
        val application = ClassicMsalTestData.application()
        val future = Mockito.mock(FinalizableResultFuture::class.java) as
            FinalizableResultFuture<CommandResult<Any>>
        if (timeout) {
            Mockito.`when`(future.get(15L, TimeUnit.SECONDS)).thenThrow(TimeoutException("synthetic timeout"))
        } else {
            Mockito.`when`(future.get(15L, TimeUnit.SECONDS))
                .thenReturn(CommandResult.of(status, result, null))
        }
        Mockito.mockConstruction(MSALControllerFactory::class.java).use {
            Mockito.mockStatic(CommandDispatcher::class.java).use { dispatcher ->
                dispatcher.`when`<Any> {
                    CommandDispatcher.submitSilentReturningFuture(
                        Mockito.any(GetPreferredAuthMethodFromAuthenticator::class.java)
                    )
                }.thenAnswer { invocation ->
                    val command = invocation.getArgument<GetPreferredAuthMethodFromAuthenticator>(0)
                    val callback = command.callback as CommandCallback<PreferredAuthMethod, BaseException>
                    when (status) {
                        ResultStatus.COMPLETED -> callback.onTaskCompleted(PreferredAuthMethod.QR)
                        ResultStatus.ERROR -> callback.onError(result as BaseException)
                        ResultStatus.CANCEL -> callback.onCancel()
                        else -> Unit
                    }
                    future
                }
                return application.preferredAuthConfiguration
            }
        }
    }
}
