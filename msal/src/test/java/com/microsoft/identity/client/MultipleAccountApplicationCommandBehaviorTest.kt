// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.

package com.microsoft.identity.client

import com.microsoft.identity.client.exception.MsalClientException
import com.microsoft.identity.client.exception.MsalException
import com.microsoft.identity.client.internal.controllers.MSALControllerFactory
import com.microsoft.identity.common.internal.commands.LoadAccountCommand
import com.microsoft.identity.common.internal.commands.RemoveAccountCommand
import com.microsoft.identity.common.internal.migration.TokenMigrationCallback
import com.microsoft.identity.common.java.cache.ICacheRecord
import com.microsoft.identity.common.java.commands.CommandCallback
import com.microsoft.identity.common.java.commands.parameters.RemoveAccountCommandParameters
import com.microsoft.identity.common.java.controllers.CommandDispatcher
import com.microsoft.identity.common.java.exception.BaseException
import com.microsoft.identity.common.java.exception.ClientException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentCaptor
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner

/** Covers account-list/lookup callbacks and removal boundaries independently of migration and broker I/O. */
@RunWith(RobolectricTestRunner::class)
class MultipleAccountApplicationCommandBehaviorTest {
    @Test
    fun getAccounts_startsAfterMigrationAndDeliversAdaptedAccounts() {
        val application = application()
        val callback = Mockito.mock(IPublicClientApplication.LoadAccountsCallback::class.java)
        withLoadCommand({ command ->
            loadCallback(command).onTaskCompleted(listOf(ClassicMsalTestData.record()))
        }) {
            application.getAccounts(callback)
        }

        Mockito.verify(callback).onTaskCompleted(Mockito.argThat {
            it.size == 1 && it[0].id == "home-user"
        })
        Mockito.verify(application).performMigration(Mockito.any())
    }

    @Test
    fun getAccounts_mapsCommandFailureIntoPublicError() {
        val application = application()
        val callback = Mockito.mock(IPublicClientApplication.LoadAccountsCallback::class.java)
        val cause = ClientException("load_failed", "test failure")
        withLoadCommand({ command -> loadCallback(command).onError(cause) }) {
            application.getAccounts(callback)
        }

        val error = ArgumentCaptor.forClass(MsalException::class.java)
        Mockito.verify(callback).onError(error.capture())
        assertEquals("load_failed", error.value.errorCode)
        assertSame(cause, error.value.cause)
    }

    @Test
    fun getAccount_emptyCommandResultReturnsNullWithoutMatching() {
        val application = application()
        val callback = Mockito.mock(IMultipleAccountPublicClientApplication.GetAccountCallback::class.java)
        withLoadCommand({ command -> loadCallback(command).onTaskCompleted(emptyList()) }) {
            application.getAccount("unknown@example.com", callback)
        }

        Mockito.verify(callback).onTaskCompleted(null)
        Mockito.verify(callback, Mockito.never()).onError(Mockito.any())
    }

    @Test
    fun getAccount_commandErrorPreservesOriginalCause() {
        val application = application()
        val callback = Mockito.mock(IMultipleAccountPublicClientApplication.GetAccountCallback::class.java)
        val cause = ClientException("lookup_failed", "test failure")
        withLoadCommand({ command -> loadCallback(command).onError(cause) }) {
            application.getAccount("unknown@example.com", callback)
        }

        val error = ArgumentCaptor.forClass(MsalException::class.java)
        Mockito.verify(callback).onError(error.capture())
        assertSame(cause, error.value.cause)
        assertEquals("lookup_failed", error.value.errorCode)
    }

    @Test
    fun removeAccount_missingAccountFailsWithoutCreatingCommand() {
        val application = application()
        val callback = Mockito.mock(IMultipleAccountPublicClientApplication.RemoveAccountCallback::class.java)

        application.removeAccount(null, callback)

        val error = ArgumentCaptor.forClass(MsalException::class.java)
        Mockito.verify(callback).onError(error.capture())
        assertEquals(MsalClientException.INVALID_PARAMETER, error.value.errorCode)
    }

    @Test
    fun removeAccount_usesHomeIdentityAndEnvironmentAndSignalsCompletion() {
        val application = application()
        val callback = Mockito.mock(IMultipleAccountPublicClientApplication.RemoveAccountCallback::class.java)
        val account = AccountAdapter.adapt(listOf(ClassicMsalTestData.record())).single()
        Mockito.mockConstruction(MSALControllerFactory::class.java).use {
            Mockito.mockStatic(CommandDispatcher::class.java).use { dispatcher ->
                dispatcher.`when`<Unit> {
                    CommandDispatcher.submitSilent(Mockito.any(RemoveAccountCommand::class.java))
                }.thenAnswer { invocation ->
                    val command = invocation.getArgument<RemoveAccountCommand>(0)
                    val parameters = command.parameters as RemoveAccountCommandParameters
                    assertEquals(ClassicMsalTestData.HOME_ID, parameters.account.homeAccountId)
                    assertEquals(ClassicMsalTestData.ENVIRONMENT, parameters.account.environment)
                    @Suppress("UNCHECKED_CAST")
                    val bridge = command.callback as CommandCallback<Boolean, BaseException>
                    bridge.onTaskCompleted(true)
                    null
                }

                application.removeAccount(account, callback)
            }
        }

        Mockito.verify(callback).onRemoved()
        Mockito.verify(callback, Mockito.never()).onError(Mockito.any())
    }

    @Test
    fun removeAccount_commandFailureIsMappedWithoutSignalingRemoval() {
        val application = application()
        val callback = Mockito.mock(IMultipleAccountPublicClientApplication.RemoveAccountCallback::class.java)
        val account = AccountAdapter.adapt(listOf(ClassicMsalTestData.record())).single()
        val cause = ClientException("remove_failed", "test failure")
        Mockito.mockConstruction(MSALControllerFactory::class.java).use {
            Mockito.mockStatic(CommandDispatcher::class.java).use { dispatcher ->
                dispatcher.`when`<Unit> {
                    CommandDispatcher.submitSilent(Mockito.any(RemoveAccountCommand::class.java))
                }.thenAnswer { invocation ->
                    val command = invocation.getArgument<RemoveAccountCommand>(0)
                    @Suppress("UNCHECKED_CAST")
                    val bridge = command.callback as CommandCallback<Boolean, BaseException>
                    bridge.onError(cause)
                    bridge.onCancel()
                    null
                }
                application.removeAccount(account, callback)
            }
        }

        val error = ArgumentCaptor.forClass(MsalException::class.java)
        Mockito.verify(callback).onError(error.capture())
        assertSame(cause, error.value.cause)
        Mockito.verify(callback, Mockito.never()).onRemoved()
    }

    @Test
    fun synchronousGetAccounts_returnsAdaptedAccountsOffMainThread() {
        runBlocking(Dispatchers.Default) {
            val application = application()
            withLoadCommand({ command ->
                loadCallback(command).onTaskCompleted(listOf(ClassicMsalTestData.record()))
            }) {
                assertEquals("home-user", application.accounts.single().id)
            }
        }
    }

    @Test
    fun synchronousGetAccounts_throwsMappedCommandErrorOffMainThread() {
        runBlocking(Dispatchers.Default) {
            val application = application()
            val cause = ClientException("sync_load_failed", "test failure")
            withLoadCommand({ command -> loadCallback(command).onError(cause) }) {
                try {
                    application.accounts
                    fail("Synchronous account enumeration must propagate command failure")
                } catch (exception: MsalException) {
                    assertEquals("sync_load_failed", exception.errorCode)
                    assertSame(cause, exception.cause)
                }
            }
        }
    }

    @Test
    fun synchronousGetAccount_returnsNullForMissingAccountOffMainThread() {
        runBlocking(Dispatchers.Default) {
            val application = application()
            withLoadCommand({ command -> loadCallback(command).onTaskCompleted(emptyList()) }) {
                assertNull(application.getAccount("unknown@example.com"))
            }
        }
    }

    @Test
    fun synchronousGetAccount_throwsMappedLookupErrorOffMainThread() {
        runBlocking(Dispatchers.Default) {
            val application = application()
            val cause = ClientException("sync_lookup_failed", "test failure")
            withLoadCommand({ command -> loadCallback(command).onError(cause) }) {
                try {
                    application.getAccount("unknown@example.com")
                    fail("Synchronous account lookup must propagate command failure")
                } catch (exception: MsalException) {
                    assertSame(cause, exception.cause)
                }
            }
        }
    }

    @Test
    fun synchronousRemoveAccount_missingIdentityReturnsInvalidParameterError() {
        val application = application()
        try {
            application.removeAccount(null)
            fail("Missing account must be returned through the synchronous error bridge")
        } catch (exception: MsalException) {
            assertEquals(MsalClientException.INVALID_PARAMETER, exception.errorCode)
        }
    }

    @Test
    fun synchronousRemoveAccount_successReturnsTrue() {
        val application = application()
        val account = AccountAdapter.adapt(listOf(ClassicMsalTestData.record())).single()
        Mockito.mockConstruction(MSALControllerFactory::class.java).use {
            Mockito.mockStatic(CommandDispatcher::class.java).use { dispatcher ->
                dispatcher.`when`<Unit> {
                    CommandDispatcher.submitSilent(Mockito.any(RemoveAccountCommand::class.java))
                }.thenAnswer { invocation ->
                    val command = invocation.getArgument<RemoveAccountCommand>(0)
                    @Suppress("UNCHECKED_CAST")
                    val bridge = command.callback as CommandCallback<Boolean, BaseException>
                    bridge.onTaskCompleted(true)
                    null
                }

                assertTrue(application.removeAccount(account))
            }
        }
    }

    private fun application(): MultipleAccountPublicClientApplication {
        val configuration = ClassicMsalTestData.application().configuration
        val application = Mockito.mock(
            MultipleAccountPublicClientApplication::class.java, Mockito.CALLS_REAL_METHODS
        )
        application.mPublicClientConfiguration = configuration
        Mockito.doAnswer {
            it.getArgument<TokenMigrationCallback>(0).onMigrationFinished(0)
            null
        }.`when`(application).performMigration(Mockito.any())
        return application
    }

    private fun withLoadCommand(deliver: (LoadAccountCommand) -> Unit, block: () -> Unit) {
        Mockito.mockConstruction(MSALControllerFactory::class.java).use {
            Mockito.mockStatic(CommandDispatcher::class.java).use { dispatcher ->
                dispatcher.`when`<Unit> {
                    CommandDispatcher.submitSilent(Mockito.any(LoadAccountCommand::class.java))
                }.thenAnswer {
                    deliver(it.getArgument(0))
                    null
                }
                block()
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun loadCallback(command: LoadAccountCommand) =
        command.callback as CommandCallback<List<ICacheRecord>, BaseException>
}
