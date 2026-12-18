// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.
@file:OptIn(ExperimentalMfaApi::class)

package com.microsoft.identity.nativeauth.mfa

import com.microsoft.identity.client.tokenprovider.TokenProvider
import com.microsoft.identity.client.tokenprovider.TokenProviderParameters
import com.microsoft.identity.client.tokenprovider.TokenProviderResult
import com.microsoft.identity.common.java.net.HttpClient
import com.microsoft.identity.nativeauth.mfa.MfaTestFixture.Companion.CALLBACK_PATH
import com.microsoft.identity.nativeauth.mfa.MfaTestFixture.Companion.GRAPH_DELETE
import com.microsoft.identity.nativeauth.mfa.MfaTestFixture.Companion.NEW_TOKEN
import com.microsoft.identity.nativeauth.mfa.MfaTestFixture.Companion.TOKEN
import com.microsoft.identity.nativeauth.mfa.MfaTestFixture.Companion.account
import com.microsoft.identity.nativeauth.mfa.MfaTestFixture.Companion.auth
import com.microsoft.identity.nativeauth.mfa.MfaTestFixture.Companion.registration
import com.microsoft.identity.nativeauth.mfa.MfaTestFixture.Companion.validation
import com.microsoft.identity.nativeauth.mfa.internal.MfaErrorCode
import com.microsoft.identity.nativeauth.mfa.internal.MfaProtocolException
import com.microsoft.identity.nativeauth.mfa.internal.MfaStoredState
import com.microsoft.identity.nativeauth.mfa.internal.MfaWireRequest
import com.microsoft.identity.nativeauth.mfa.internal.MfaWireResponse
import com.microsoft.identity.nativeauth.mfa.internal.MfaXml
import java.net.URI
import java.util.Collections
import java.util.Date
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

private const val GRAPH_SCOPE = "https://graph.microsoft.com/UserAuthenticationMethod.ReadWrite"
private const val OTHER_ID = "44444444-4444-4444-8444-444444444444"

class MfaDeletionTest {
    @Test
    fun `stored deletion guards reject inconsistent versions and malformed digests`() {
        val digest = "ab".repeat(32)
        val guarded = MfaStoredState(version = 2, deletedUpdateRoutes = setOf(digest))
        val invalidStates = mapOf(
            "v1 with guards" to guarded.copy(version = 1),
            "v2 without guards" to guarded.copy(deletedUpdateRoutes = emptySet()),
            "short digest" to guarded.copy(deletedUpdateRoutes = setOf(digest.dropLast(1))),
            "long digest" to guarded.copy(deletedUpdateRoutes = setOf(digest + "0")),
            "uppercase digest" to guarded.copy(deletedUpdateRoutes = setOf(digest.uppercase())),
            "non-hex among valid digests" to guarded.copy(deletedUpdateRoutes = setOf(digest, "g".repeat(64)))
        )
        for ((case, state) in invalidStates) {
            val failure = runCatching { state.validate() }.exceptionOrNull()
            assertEquals(case, MfaErrorCode.STORAGE_FAILURE, (failure as? MfaProtocolException)?.code)
        }
    }

    @Test
    fun `confirmed deletion removes only the selected registration after one authorized Graph DELETE`() = runBlocking {
        for (status in listOf(204, 404)) {
            val fixture = MfaTestFixture()
            fixture.graphDelete = { MfaWireResponse(status, byteArrayOf()) }
            val other = account("other").copy(endpoint = "https://other.mobileappcommunicator.auth.microsoft.com/pad")
            val submitted = "55555555-5555-4555-8555-555555555555"
            val store = MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(account(), other),
                submitted = setOf(submitted)))
            val manager = fixture.manager(store)
            val session = manager.handlePushNotification(auth()).single()
            // Identity comparison is case-insensitive and either Graph scope form is accepted.
            val provider = Provider { token(tenantId = account().tenantId.uppercase(),
                scopes = listOf("openid", "UserAuthenticationMethod.ReadWrite")) }

            manager.deleteAuthMethod(account().id, provider)

            val parameters = provider.requests.single()
            assertEquals("https://login.microsoftonline.com/${account().tenantId}", parameters.authorityUrl)
            assertEquals(listOf(GRAPH_SCOPE), parameters.scopes)
            assertEquals("""{"access_token":{"amr":{"essential":true,"values":["ngcmfa"]}}}""",
                parameters.claimsRequestJson)
            assertEquals(account().tenantId, parameters.tenantId)
            assertEquals(account().objectId, parameters.objectId)
            assertEquals(account().username, parameters.loginHint)
            assertTrue(parameters.allowsInteraction)
            val delete = fixture.requests.single { it.method == HttpClient.HttpMethod.DELETE }
            assertEquals(URI("https://graph.microsoft.com/v1.0/users/${account().objectId}" +
                "/authentication/microsoftAuthenticatorMethods/${account().id}"), delete.endpoint)
            assertEquals("Bearer graph-token", delete.headers["Authorization"])
            assertEquals(parameters.correlationId.toString(), delete.headers["client-request-id"])
            assertEquals(0, delete.body.size)
            assertEquals(listOf(other), store.state.accounts)
            assertEquals(TOKEN, store.state.token)
            assertEquals(setOf(submitted), store.state.submitted)
            assertTrue(store.state.routes.isEmpty())
            val stale = error { manager.respond(session, MfaAction.Deny) }
            assertEquals("INVALID_SESSION", stale.errorMessage)
            assertTrue(stale.isInvalidChallenge())
            assertEquals(1, fixture.requests.count { it.headers["x-ms-mac-action"] == "PhoneAppAuthentication" })
        }
    }

    @Test
    fun `polling skips a registration deleted mid-poll and still returns other sessions`() = runBlocking {
        val fixture = MfaTestFixture()
        val other = account("other").copy(dosPreventer = "other",
            endpoint = "https://other.mobileappcommunicator.auth.microsoft.com$CALLBACK_PATH")
        val manager = fixture.manager(MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(account(), other))))
        val polling = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        fixture.intercept = { operation, fields ->
            if (operation == "PhoneAppCheckForAuthentication") {
                val deleted = fields.value("dosPreventer") == account().dosPreventer
                fixture.fetchedAccount = if (deleted) account() else other
                if (deleted) {
                    polling.complete(Unit)
                    resume.await()
                }
            }
            null
        }
        val pull = async { manager.pullPendingNotifications() }
        polling.await()
        manager.deleteAuthMethod(account().id, Provider { token() })
        resume.complete(Unit)
        assertEquals(listOf(other.id), pull.await().map { it.registrationId })
    }

    @Test
    fun `polling omits an earlier session whose registration is deleted before the poll finishes`() = runBlocking {
        val fixture = MfaTestFixture()
        val other = account("other").copy(dosPreventer = "other",
            endpoint = "https://other.mobileappcommunicator.auth.microsoft.com$CALLBACK_PATH")
        val manager = fixture.manager(MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(account(), other))))
        val polling = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        fixture.intercept = { operation, fields ->
            if (operation == "PhoneAppCheckForAuthentication") {
                val second = fields.value("dosPreventer") == other.dosPreventer
                fixture.fetchedAccount = if (second) other else account()
                if (second) {
                    polling.complete(Unit)
                    resume.await()
                }
            }
            null
        }
        val pull = async { manager.pullPendingNotifications() }
        polling.await()
        manager.deleteAuthMethod(account().id, Provider { token() })
        resume.complete(Unit)
        assertEquals(listOf(other.id), pull.await().map { it.registrationId })
    }

    @Test
    fun `polling skips a registration re-enrolled with the same id mid-poll`() = runBlocking {
        val fixture = MfaTestFixture()
        val other = account("other").copy(dosPreventer = "other",
            endpoint = "https://other.mobileappcommunicator.auth.microsoft.com$CALLBACK_PATH")
        val manager = fixture.manager(MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(account(), other))))
        val polling = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        fixture.intercept = { operation, fields ->
            when (operation) {
                "PhoneAppCheckForAuthentication" -> {
                    val first = fields.value("dosPreventer") == account().dosPreventer
                    fixture.fetchedAccount = if (first) account() else other
                    if (first && !polling.isCompleted) {
                        polling.complete(Unit)
                        resume.await()
                    }
                }
                "ActivateNew" -> manager.handlePushNotification(validation())
            }
            null
        }
        val pull = async { manager.pullPendingNotifications() }
        try {
            withTimeout(5_000) { polling.await() }
            manager.deleteAuthMethod(account().id, Provider { token() })
            manager.registerAuthMethod(registration())
        } finally {
            resume.complete(Unit)
        }
        assertEquals(listOf(other.id), withTimeout(5_000) { pull.await() }.map { it.registrationId })
    }

    @Test
    fun `polling skips a registration replaced before its turn`() = runBlocking {
        val fixture = MfaTestFixture()
        val first = account("first").copy(dosPreventer = "first",
            endpoint = "https://other.mobileappcommunicator.auth.microsoft.com$CALLBACK_PATH")
        val manager = fixture.manager(MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(first, account()))))
        fixture.intercept = { operation, fields ->
            if (operation == "ActivateNew") manager.handlePushNotification(validation())
            if (operation == "PhoneAppCheckForAuthentication" && fields.value("dosPreventer") == first.dosPreventer) {
                manager.registerAuthMethod(registration())
                fixture.phone(operation, listOf(MfaXml("checkForAuthenticationResult", "101")))
            } else null
        }
        assertTrue(manager.pullPendingNotifications().isEmpty())
        assertEquals(1, fixture.requests.count { it.headers["x-ms-mac-action"] == "PhoneAppCheckForAuthentication" })
    }

    @Test
    fun `polling omits a session answered then deleted while checking another registration`() = runBlocking {
        val fixture = MfaTestFixture()
        val other = account("other").copy(dosPreventer = "other",
            endpoint = "https://other.mobileappcommunicator.auth.microsoft.com$CALLBACK_PATH")
        val manager = fixture.manager(MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(account(), other))))
        val session = manager.handlePushNotification(auth()).single()
        fixture.intercept = { operation, fields ->
            if (operation == "PhoneAppCheckForAuthentication" && fields.value("dosPreventer") == other.dosPreventer) {
                assertEquals(MfaDecision.DENIED, manager.respond(session, MfaAction.Deny))
                manager.deleteAuthMethod(account().id, Provider { token() })
                fixture.phone(operation, listOf(MfaXml("checkForAuthenticationResult", "101")))
            } else null
        }
        assertTrue(manager.pullPendingNotifications().isEmpty())
    }

    @Test
    fun `provider errors propagate unchanged through both APIs without a Graph request`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = registeredStore()
        val manager = fixture.manager(store)
        val failure = Exception("Host sign-in failure")
        assertSame(failure, runCatching {
            manager.deleteAuthMethod(account().id, Provider { throw failure })
        }.exceptionOrNull())

        val delivered = CompletableDeferred<Exception>()
        manager.deleteAuthMethod(account().id, TokenProvider.from { _, callback ->
            callback.onError(failure)
            null
        }, object : MfaCallback<Void?> {
            override fun onSuccess(result: Void?) {
                delivered.completeExceptionally(AssertionError("Unexpected success"))
            }

            override fun onError(exception: Exception) {
                delivered.complete(exception)
            }
        })
        assertSame(failure, withTimeout(5_000) { delivered.await() })
        assertTrue(fixture.requests.isEmpty())
        assertEquals(listOf(account()), store.state.accounts)
    }

    @Test
    fun `mismatched or unusable token results are rejected before Graph`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = registeredStore()
        val manager = fixture.manager(store)
        for (result in listOf(token(tenantId = OTHER_ID), token(objectId = OTHER_ID))) {
            assertTrue(error { manager.deleteAuthMethod(account().id, Provider { result }) }
                .isUserSignedInWithMismatchedAccount())
        }
        for (result in listOf(token(expiresOn = null), token(expiresOn = Date(System.currentTimeMillis() - 1)),
            token(scheme = "PoP"), token(scopes = listOf("User.Read")), token(accessToken = ""),
            token(authorityHost = null), token(authorityHost = "login.microsoftonline.us"),
            token(accessToken = "graph token"), token(accessToken = "a:b"), token(accessToken = "a\"b"),
            token(accessToken = "a=b"), token(accessToken = "="))) {
            assertEquals("INVALID_TOKEN", error { manager.deleteAuthMethod(account().id, Provider { result }) }
                .also { assertTrue(it.isGeneralError()) }.errorMessage)
        }
        assertTrue(fixture.requests.isEmpty())
        assertEquals(listOf(account()), store.state.accounts)
    }

    @Test
    fun `old fetch cannot publish a session after delete and re-enroll with the same id`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = registeredStore()
        val manager = fixture.manager(store)
        val fetched = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        fixture.intercept = { operation, _ ->
            when (operation) {
                "PhoneAppAuthentication" -> { fetched.complete(Unit); resume.await() }
                "ActivateNew" -> manager.handlePushNotification(validation())
            }
            null
        }
        val oldFetch = async { runCatching { manager.handlePushNotification(auth()) } }
        try {
            withTimeout(5_000) { fetched.await() }
            manager.deleteAuthMethod(account().id, Provider {
                token(accessToken = "azAZ09-._~+/==", authorityHost = "LOGIN.WINDOWS.NET")
            })
            manager.registerAuthMethod(registration())
        } finally {
            resume.complete(Unit)
        }
        val stale = withTimeout(5_000) { oldFetch.await() }.exceptionOrNull() as MfaSdkException
        assertTrue(stale.isInvalidChallenge())
        assertTrue(store.state.routes.isEmpty())
        assertEquals(account().id, manager.handlePushNotification(auth()).single().registrationId)
    }

    @Test
    fun `late unlabelled rotation cannot consume enrollment validation after deletion`() = runBlocking {
        val fixture = MfaTestFixture()
        val target = account().copy(tokenUpdateEndpoint = account().endpoint)
        val store = MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(target),
            blockedTokenUpdates = setOf(target.id)))
        fixture.manager(store).deleteAuthMethod(target.id, Provider { token() })
        val restarted = fixture.manager(store)
        val enrolling = async { restarted.registerAuthMethod(registration()) }
        fixture.await("ActivateNew")
        val ambiguous = validation(rotation = true) - "validationScenario"
        for (late in listOf(ambiguous, ambiguous - "tenantId", validation(rotation = true))) {
            assertEquals("INVALID_NOTIFICATION", error { restarted.handlePushNotification(late) }.errorMessage)
        }
        assertTrue(fixture.requests.none { it.headers["x-ms-mac-action"] == "PhoneAppValidateDeviceToken" })
        restarted.handlePushNotification(validation())
        assertEquals(target.id, withTimeout(5_000) { enrolling.await() }.registrationId)
    }

    @Test
    fun `unlabelled enrollment validation still works for a distinguishable deleted update route`() = runBlocking {
        val fixture = MfaTestFixture()
        val target = account().copy(tokenUpdateEndpoint = "https://other.phonefactor.net/pad")
        val store = MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(target),
            blockedTokenUpdates = setOf(target.id)))
        val manager = fixture.manager(store)
        manager.deleteAuthMethod(target.id, Provider { token() })
        val enrolling = async { manager.registerAuthMethod(registration()) }
        fixture.await("ActivateNew")
        manager.handlePushNotification(validation() - "validationScenario")
        assertEquals(target.id, withTimeout(5_000) { enrolling.await() }.registrationId)
    }

    @Test
    fun `registration ids with dots and tildes are deleted as a single Graph path segment`() = runBlocking {
        val fixture = MfaTestFixture()
        val target = account("method.1~a")
        val store = MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(target)))
        fixture.manager(store).deleteAuthMethod(target.id, Provider { token() })
        assertEquals(URI("https://graph.microsoft.com/v1.0/users/${target.objectId}" +
            "/authentication/microsoftAuthenticatorMethods/method.1~a"),
            fixture.requests.single { it.method == HttpClient.HttpMethod.DELETE }.endpoint)
        assertTrue(store.state.accounts.isEmpty())
    }

    @Test
    fun `unknown or unsafe registrations fail before token acquisition`() = runBlocking {
        val provider = Provider { token() }
        val fixture = MfaTestFixture()
        assertTrue(error { fixture.manager(registeredStore()).deleteAuthMethod("missing", provider) }
            .isRegistrationNotFound())
        for (unsafe in listOf(account().copy(id = "../me"), account().copy(id = "."), account().copy(id = ".."),
            account().copy(tenantId = "contoso.example"))) {
            val store = MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(unsafe)))
            assertTrue(error { fixture.manager(store).deleteAuthMethod(unsafe.id, provider) }.isGeneralError())
        }
        assertTrue(provider.requests.isEmpty())
        assertTrue(fixture.requests.isEmpty())
    }

    @Test
    fun `rejected or uncertain Graph outcomes retain the registration until a retry confirms 404`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = registeredStore()
        val manager = fixture.manager(store)
        val provider = Provider { token() }
        for (outcome in listOf<suspend (MfaWireRequest) -> MfaWireResponse>(
            { MfaWireResponse(403, byteArrayOf()) },
            { throw MfaProtocolException(MfaErrorCode.TRANSPORT_FAILURE) }
        )) {
            fixture.graphDelete = outcome
            assertTrue(error { manager.deleteAuthMethod(account().id, provider) }.isGeneralError())
            assertEquals(listOf(account()), store.state.accounts)
        }
        fixture.graphDelete = { MfaWireResponse(404, byteArrayOf()) }
        manager.deleteAuthMethod(account().id, provider)
        assertTrue(store.state.accounts.isEmpty())
        assertEquals(3, fixture.requests.count { it.method == HttpClient.HttpMethod.DELETE })
    }

    @Test
    fun `decisions remain available during acquisition but an in-flight decision blocks submission`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = registeredStore()
        val manager = fixture.manager(store)
        val acquiring = CompletableDeferred<Unit>()
        val signedIn = CompletableDeferred<Unit>()
        val deletion = async {
            runCatching {
                manager.deleteAuthMethod(account().id, Provider {
                    acquiring.complete(Unit)
                    signedIn.await()
                    token()
                })
            }.exceptionOrNull()
        }
        acquiring.await()
        val decided = CompletableDeferred<Unit>()
        val acknowledge = CompletableDeferred<Unit>()
        fixture.intercept = { operation, _ ->
            if (operation == "PhoneAppAuthenticationResult") {
                decided.complete(Unit)
                acknowledge.await()
            }
            null
        }
        val session = manager.handlePushNotification(auth()).single()
        val decision = async { manager.respond(session, MfaAction.Deny) }
        decided.await()
        signedIn.complete(Unit)
        assertEquals("OPERATION_IN_PROGRESS", (deletion.await() as MfaSdkException).errorMessage)
        acknowledge.complete(Unit)
        assertEquals(MfaDecision.DENIED, decision.await())
        assertTrue(fixture.requests.none { it.method == HttpClient.HttpMethod.DELETE })
        assertEquals(listOf(account()), store.state.accounts)
    }

    @Test
    fun `reenrollment during token acquisition prevents deletion of the replacement`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = registeredStore()
        val manager = fixture.manager(store)
        val acquiring = CompletableDeferred<Unit>()
        val signedIn = CompletableDeferred<Unit>()
        val deletion = async {
            runCatching {
                manager.deleteAuthMethod(account().id, Provider {
                    acquiring.complete(Unit)
                    signedIn.await()
                    token()
                })
            }.exceptionOrNull()
        }
        withTimeout(5_000) { acquiring.await() }
        val replacement = account().copy(name = "Updated account", dosPreventer = "updated")
        fixture.activationAccount = replacement
        fixture.intercept = { operation, _ ->
            if (operation == "ActivateNew") manager.handlePushNotification(validation())
            null
        }
        try {
            manager.registerAuthMethod(registration())
        } finally {
            signedIn.complete(Unit)
        }
        assertTrue(withTimeout(5_000) { deletion.await() } is MfaSdkException)
        assertEquals(replacement.name, store.state.accounts.single().name)
        assertTrue(fixture.requests.none { it.method == HttpClient.HttpMethod.DELETE })
    }

    @Test
    fun `another registration cannot consume the recoverable save during Graph deletion`() = runBlocking {
        val fixture = MfaTestFixture()
        val target = account().copy(endpoint = "https://other.mobileappcommunicator.auth.microsoft.com$CALLBACK_PATH")
        val other = account("other")
        fixture.fetchedAccount = other
        val store = MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(target, other)))
        val manager = fixture.manager(store)
        val provider = Provider { token() }
        var saves = 0
        store.beforeSave = {
            if (++saves == 1) throw MfaProtocolException(MfaErrorCode.STORAGE_FAILURE)
        }
        val release = CompletableDeferred<Unit>()
        fixture.graphDelete = {
            release.await()
            MfaWireResponse(204, byteArrayOf())
        }
        val deletion = async { error { manager.deleteAuthMethod(target.id, provider) } }
        try {
            fixture.await(GRAPH_DELETE)
            assertEquals("OPERATION_IN_PROGRESS", error { manager.handlePushNotification(auth()) }.errorMessage)
            assertEquals(0, saves)
        } finally {
            release.complete(Unit)
        }
        assertEquals("STORAGE_FAILURE", deletion.await().errorMessage)
        manager.deleteAuthMethod(target.id, provider)
        assertEquals(listOf(other), store.state.accounts)
        assertEquals(1, provider.requests.size)
        assertEquals(1, fixture.requests.count { it.method == HttpClient.HttpMethod.DELETE })
        assertEquals(other.id, manager.handlePushNotification(auth()).single().registrationId)
    }

    @Test
    fun `submitted deletion blocks conflicting work and finishes cleanup after cancellation`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = registeredStore()
        val manager = fixture.manager(store)
        val session = manager.handlePushNotification(auth()).single()
        val release = CompletableDeferred<Unit>()
        fixture.graphDelete = {
            release.await()
            MfaWireResponse(204, byteArrayOf())
        }
        val deletion = async { manager.deleteAuthMethod(account().id, Provider { token() }) }
        fixture.await(GRAPH_DELETE)
        for (conflict in listOf<suspend () -> Any?>(
            { manager.respond(session, MfaAction.Deny) },
            { manager.registerAuthMethod(registration()) },
            { manager.updatePushRegistration(NEW_TOKEN) },
            { manager.deleteAuthMethod(account().id, Provider { token() }) }
        )) {
            assertEquals("OPERATION_IN_PROGRESS", error { conflict() }.errorMessage)
        }
        deletion.cancel()
        release.complete(Unit)
        deletion.join()
        assertTrue(store.state.accounts.isEmpty())
        assertEquals(1, fixture.requests.count { it.method == HttpClient.HttpMethod.DELETE })
    }

    private class Provider(private val result: suspend () -> TokenProviderResult) : TokenProvider {
        val requests: MutableList<TokenProviderParameters> = Collections.synchronizedList(mutableListOf())

        override suspend fun getAccessToken(parameters: TokenProviderParameters): TokenProviderResult {
            requests.add(parameters)
            return result()
        }
    }

    private fun token(
        accessToken: String = "graph-token",
        expiresOn: Date? = Date(System.currentTimeMillis() + 3_600_000),
        scopes: List<String> = listOf(GRAPH_SCOPE),
        tenantId: String = account().tenantId,
        objectId: String = account().objectId,
        scheme: String = "Bearer",
        authorityHost: String? = "login.microsoftonline.com"
    ) = TokenProviderResult(accessToken, expiresOn, scopes, tenantId, objectId, scheme, authorityHost)

    private fun registeredStore() = MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(account())))

    private suspend fun error(block: suspend () -> Any?): MfaSdkException {
        val result = runCatching { block() }.exceptionOrNull()
        assertTrue("Expected a sanitized MFA failure, got $result", result is MfaSdkException)
        assertNull(result?.cause)
        return result as MfaSdkException
    }
}
