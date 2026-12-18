// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.
@file:OptIn(ExperimentalMfaApi::class)

package com.microsoft.identity.nativeauth.mfa

import com.microsoft.identity.nativeauth.mfa.MfaTestFixture.Companion.ACTIVATION_PATH
import com.microsoft.identity.nativeauth.mfa.MfaTestFixture.Companion.CALLBACK_PATH
import com.microsoft.identity.nativeauth.mfa.MfaTestFixture.Companion.CUSTOMER_APP_ID
import com.microsoft.identity.nativeauth.mfa.MfaTestFixture.Companion.HOST
import com.microsoft.identity.nativeauth.mfa.MfaTestFixture.Companion.PACKAGE
import com.microsoft.identity.nativeauth.mfa.MfaTestFixture.Companion.TOKEN
import com.microsoft.identity.nativeauth.mfa.MfaTestFixture.Companion.NEW_TOKEN
import com.microsoft.identity.nativeauth.mfa.MfaTestFixture.Companion.GUID
import com.microsoft.identity.nativeauth.mfa.MfaTestFixture.Companion.account
import com.microsoft.identity.nativeauth.mfa.MfaTestFixture.Companion.expected
import com.microsoft.identity.nativeauth.mfa.MfaTestFixture.Companion.registration
import com.microsoft.identity.nativeauth.mfa.MfaTestFixture.Companion.validation
import com.microsoft.identity.nativeauth.mfa.MfaTestFixture.Companion.auth
import com.microsoft.identity.nativeauth.mfa.internal.*
import java.net.URI
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

private const val OTHER_GUID = "11111111-1111-4111-8111-111111111112"

class MfaSasIntegrationTest {
    @Test
    fun `unsafe version names use the Android version code in both headers and XML`() = runBlocking {
        val fixture = MfaTestFixture()
        val version = MfaServiceClient.resolveAppVersion("1.0-\u03b2", 42)
        val client = MfaServiceClient(fixture, PACKAGE, version, "16", "Synthetic")
        MfaEngine(registeredStore(), client).pull()
        val request = fixture.requests.first()
        assertEquals("42", request.headers["AppVersion"])
        assertEquals("42", MfaXml.parse(request.body).child("request").children.single().value("version"))
        assertEquals("1.0-beta", MfaServiceClient.resolveAppVersion("1.0-beta", 42))
        for (name in listOf(null, " ", "1.0\n", "a".repeat(4097))) {
            assertEquals("42", MfaServiceClient.resolveAppVersion(name, 42))
        }
    }

    @Test
    fun `invalid activation headers fail before confirmation even after early validation`() = runBlocking {
        for (invalid in listOf(account().copy(tenantId = "bad\ntenant"),
            account().copy(replicationScope = "s".repeat(4097)))) {
            val fixture = MfaTestFixture()
            fixture.activationAccount = invalid
            val store = MemoryMfaStore(MfaStoredState(token = TOKEN))
            val manager = fixture.manager(store)
            fixture.intercept = { op, _ ->
                if (op == "ActivateNew") manager.handlePushNotification(validation() - "tenantId")
                null
            }
            assertEquals("INVALID_RESPONSE", error { manager.registerAuthMethod(registration()) }.errorMessage)
            assertFalse("ConfirmActivation" in operations(fixture))
            assertTrue(store.state.accounts.isEmpty())
            assertTrue(store.state.enrollments.isNotEmpty())
        }
    }

    @Test
    fun `invalid refresh headers cannot change routing or consume a session`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = registeredStore()
        val manager = fixture.manager(store)
        val session = manager.handlePushNotification(auth()).single()
        for (field in listOf(MfaXml("routingHint", "bad\nhint"), MfaXml("countryCode", "\u00e9"),
            MfaXml("replicationScope", "s".repeat(4097)))) {
            fixture.responseFields = { _, fields -> fields + field }
            assertEquals("INVALID_RESPONSE", error {
                manager.handlePushNotification(auth() + ("url" to "$HOST$CALLBACK_PATH?route=invalid"))
            }.errorMessage)
            assertEquals("INVALID_RESPONSE", error { manager.respond(session, MfaAction.Deny) }.errorMessage)
            assertEquals(account(), store.state.accounts.single())
            assertTrue(store.state.submitted.isEmpty())
        }
        fixture.responseFields = { _, fields -> fields }
        assertEquals(MfaDecision.DENIED, manager.respond(session, MfaAction.Deny))
        assertEquals(URI(account().endpoint), fixture.requests.last().endpoint)
    }

    @Test
    fun `invalid stored account headers fail on load before any service call`() = runBlocking {
        val fixture = MfaTestFixture()
        for (invalid in listOf(account().copy(tenantId = "bad\ttenant"), account().copy(countryCode = "\u00e9"),
            account().copy(replicationScope = "bad\nscope"), account().copy(routingHint = "h".repeat(4097)))) {
            val store = MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(invalid)))
            assertEquals("STORAGE_FAILURE", error { fixture.manager(store).registeredAuthMethods() }.errorMessage)
        }
        assertTrue(fixture.requests.isEmpty())
    }

    @Test
    fun `push lookup survives an unrelated failed account check but pull still fails`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = registeredStore()
        store.state = store.state.copy(accounts = listOf(account("unavailable").copy(dosPreventer = "other"), account()))
        fixture.intercept = { op, fields ->
            if (op == "PhoneAppCheckForAuthentication" && fields.value("dosPreventer") == "other")
                MfaWireResponse(503, byteArrayOf()) else null
        }
        val manager = fixture.manager(store)
        assertEquals(GUID, manager.handlePushNotification(auth()).single().guid)
        assertTrue(error { manager.pullPendingNotifications() }.isGeneralError())
    }

    @Test
    fun `shared host discovery uses the pushed GUID and endpoint despite different or empty polling routes`() = runBlocking {
        val fixture = MfaTestFixture()
        val other = account("other").copy(dosPreventer = "other")
        val store = MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(other, account())))
        fixture.intercept = { op, fields ->
            if (op == "PhoneAppCheckForAuthentication") {
                fixture.fetchedAccount = if (fields.value("dosPreventer") == other.dosPreventer) other else account()
            }
            null
        }
        fixture.responseFields = { op, fields ->
            if (op == "PhoneAppCheckForAuthentication") {
                val padUrl = if (fixture.fetchedAccount == other) "$HOST$CALLBACK_PATH?route=other" else ""
                fields.filterNot { it.name == "padUrl" } + MfaXml("padUrl", padUrl)
            } else if (op == "PhoneAppAuthentication" && fixture.fetchedAccount == other) {
                fields.filterNot { it.name == "guid" } + listOf(
                    MfaXml("guid", OTHER_GUID), MfaXml("routingHint", "unrelated"))
            } else fields
        }
        val pushUrl = "https://$HOST$CALLBACK_PATH?route=request"
        val session = fixture.manager(store).handlePushNotification(auth() + ("url" to pushUrl)).single()
        assertEquals(GUID, session.guid)
        assertEquals(account().id, session.registrationId)
        assertEquals(other, store.state.accounts.first())
        val fetches = fixture.requests.filter { it.headers["x-ms-mac-action"] == "PhoneAppAuthentication" }
        assertEquals(2, fetches.size)
        for (request in fetches) {
            assertEquals(URI(pushUrl), request.endpoint)
            val context = request.fields().child("phoneAppContext")
            assertEquals(GUID, context.value("guid"))
            assertEquals(MfaProof.validation(account().secret, 1234), context.value("oathCode"))
        }
    }

    @Test
    fun `late session fetch preserves the newer account endpoint and routing metadata`() {
        assertNewerRoutePreserved("https://$HOST$CALLBACK_PATH?route=new")
        assertNewerRoutePreserved(account().endpoint)
    }

    private fun assertNewerRoutePreserved(newEndpoint: String) = runBlocking {
        val fixture = MfaTestFixture()
        val store = registeredStore()
        val manager = fixture.manager(store)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fixture.intercept = { op, fields ->
            if (op == "PhoneAppAuthentication" && fields.child("phoneAppContext").value("guid") == GUID) {
                entered.complete(Unit)
                release.await()
            }
            null
        }
        val delayed = async { manager.handlePushNotification(auth()) }
        try {
            withTimeout(5_000) { entered.await() }
            fixture.responseFields = { _, fields -> fields.filterNot { it.name == "guid" } +
                listOf(MfaXml("guid", OTHER_GUID), MfaXml("routingHint", "updated")) }
            manager.handlePushNotification(auth() + mapOf("guid" to OTHER_GUID, "url" to newEndpoint))
        } finally {
            fixture.responseFields = { _, fields -> fields + MfaXml("routingHint", "stale") }
            release.complete(Unit)
        }
        val original = delayed.await().single()
        fixture.responseFields = { _, fields -> fields }
        assertEquals("updated", store.state.accounts.single().routingHint)
        assertEquals(newEndpoint, store.state.accounts.single().endpoint)
        assertEquals(MfaDecision.DENIED, manager.respond(original, MfaAction.Deny))
        assertEquals(URI(account().endpoint), fixture.requests.last().endpoint)
        assertEquals(newEndpoint, store.state.accounts.single().endpoint)
        assertEquals("updated", store.state.accounts.single().routingHint)
    }

    @Test
    fun `late duplicate push cannot revert the route used for a decision`() = runBlocking {
        val fixture = MfaTestFixture()
        val manager = fixture.manager(registeredStore())
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fixture.intercept = { _, _ ->
            if (entered.complete(Unit)) release.await()
            null
        }
        val delayed = async { manager.handlePushNotification(auth()).single() }
        val newEndpoint = "https://$HOST$CALLBACK_PATH?route=new"
        val session = try {
            withTimeout(5_000) { entered.await() }
            manager.handlePushNotification(auth() + ("url" to newEndpoint)).single()
        } finally {
            release.complete(Unit)
        }
        assertSame(session, delayed.await())
        assertEquals(MfaDecision.DENIED, manager.respond(session, MfaAction.Deny))
        assertEquals(URI(newEndpoint), fixture.requests.last().endpoint)
    }

    @Test
    fun `late discovery cannot replace a newer same GUID refresh at the original URL`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = registeredStore()
        val manager = fixture.manager(store)
        val release = CompletableDeferred<Unit>()
        fixture.intercept = { op, _ ->
            if (op == "PhoneAppCheckForAuthentication") release.await()
            null
        }
        fixture.responseFields = { op, fields ->
            if (op == "PhoneAppCheckForAuthentication") fields.filterNot { it.name == "padUrl" } +
                MfaXml("padUrl", "$HOST$CALLBACK_PATH?route=older") else fields
        }
        val poll = async { manager.pullPendingNotifications().single() }
        val session = try {
            fixture.await("PhoneAppCheckForAuthentication")
            manager.handlePushNotification(auth()).single()
        } finally {
            release.complete(Unit)
        }
        assertSame(session, poll.await())
        assertEquals(account().endpoint, store.state.accounts.single().endpoint)
        assertEquals(MfaDecision.DENIED, manager.respond(session, MfaAction.Deny))
        assertEquals(URI(account().endpoint), fixture.requests.last().endpoint)
    }

    @Test
    fun `unknown rotation is not success even for the old token`() = runBlocking {
        val store = registeredStore()
        store.state = store.state.copy(blockedTokenUpdates = setOf(account().id))
        val fixture = MfaTestFixture()
        assertTrue(error { fixture.manager(store).updatePushRegistration(TOKEN) }.isGeneralError())
        assertTrue(fixture.requests.isEmpty())
    }

    @Test
    fun `registration saved without customer app ID is not rotated with a guessed value`() = runBlocking {
        val legacy = account("legacy").copy(dosPreventer = "legacy", customerAppId = null)
        val store = MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(legacy)))
        val fixture = MfaTestFixture()
        val manager = fixture.manager(store)
        val failure = error { manager.updatePushRegistration(NEW_TOKEN) }
        assertTrue(failure.isReenrollmentRequired())
        assertFalse(failure.isGeneralError())
        assertEquals(listOf(legacy.id), failure.registrationIdsRequiringReenrollment)
        assertFalse(failure.toString().contains(legacy.id))
        assertTrue(fixture.requests.isEmpty())
        assertEquals(TOKEN, store.state.accounts.single().token)
        assertTrue(store.state.blockedTokenUpdates.isEmpty())
        assertNull(store.state.accounts.single().tokenUpdateEndpoint)
        // Other registrations still rotate, but the call cannot report success for the legacy one.
        store.state = store.state.copy(accounts = listOf(legacy, account()))
        val restarted = fixture.manager(store)
        val rotation = async { runCatching { restarted.updatePushRegistration(NEW_TOKEN) } }
        fixture.await("phoneAppStartDeviceTokenChangeV2Request")
        restarted.handlePushNotification(validation(rotation = true))
        val partial = rotation.await().exceptionOrNull() as MfaSdkException
        assertTrue(partial.isReenrollmentRequired())
        assertEquals(listOf(legacy.id), partial.registrationIdsRequiringReenrollment)
        assertEquals(listOf(TOKEN, NEW_TOKEN), store.state.accounts.map { it.token })
        assertEquals(2, fixture.requests.size)
    }

    @Test
    fun `invalid customer app ID fails before activation and is normalized when valid`() = runBlocking {
        val fixture = MfaTestFixture()
        val manager = fixture.manager()
        manager.updatePushRegistration(TOKEN)
        val url = "https://$HOST$ACTIVATION_PATH"
        for (id in listOf("", " ", "not-a-guid", "00000000-0000-0000-0000-000000000000",
            "{$CUSTOMER_APP_ID}", CUSTOMER_APP_ID.replace("-", ""))) {
            assertEquals(id, "INVALID_CONFIGURATION", error {
                manager.registerAuthMethod(MfaRegistrationParameters.Activation("code", url, id, expected()))
            }.errorMessage)
        }
        assertTrue(fixture.requests.isEmpty())
        assertEquals("abcdef01-2345-4678-89ab-cdef01234567", MfaActivationParser.parse(
            MfaRegistrationParameters.Activation("code", url, " ABCDEF01-2345-4678-89AB-CDEF01234567 ", expected())).customerAppId)
    }

    @Test
    fun `enrollment for a different signed-in account fails before confirmation`() = runBlocking {
        val a = account()
        val other = "55555555-5555-4555-8555-555555555555"
        for (expected in listOf(MfaExpectedAccount(other, a.objectId, a.username),
            MfaExpectedAccount(a.tenantId, other, a.username),
            MfaExpectedAccount(a.tenantId, a.objectId, "other@example.invalid"))) {
            val fixture = MfaTestFixture()
            val store = MemoryMfaStore(MfaStoredState(token = TOKEN))
            val manager = fixture.manager(store)
            fixture.intercept = { op, _ ->
                if (op == "ActivateNew") manager.handlePushNotification(validation() - "tenantId")
                null
            }
            val failure = error { manager.registerAuthMethod(MfaRegistrationParameters.Activation(
                "synthetic-code", "https://$HOST$ACTIVATION_PATH", CUSTOMER_APP_ID, expected)) }
            assertTrue(failure.isUserSignedInWithMismatchedAccount())
            assertFalse("ConfirmActivation" in operations(fixture))
            assertTrue(store.state.accounts.isEmpty())
        }
    }

    @Test
    fun `expected account matches case-insensitively`() = runBlocking {
        val a = account()
        val expected = MfaExpectedAccount(a.tenantId.uppercase(), a.objectId.uppercase(), a.username.uppercase())
        val fixture = MfaTestFixture()
        val manager = fixture.manager(MemoryMfaStore(MfaStoredState(token = TOKEN)))
        fixture.intercept = { op, _ ->
            if (op == "ActivateNew") manager.handlePushNotification(validation())
            null
        }
        assertEquals(a.id, manager.registerAuthMethod(MfaRegistrationParameters.Activation(
            "synthetic-code", "https://$HOST$ACTIVATION_PATH", CUSTOMER_APP_ID, expected)).registrationId)
    }

    @Test
    fun `malformed expected account fails before activation`() = runBlocking {
        val a = account()
        val fixture = MfaTestFixture()
        val manager = fixture.manager()
        manager.updatePushRegistration(TOKEN)
        for (expected in listOf(MfaExpectedAccount("tenant", a.objectId, a.username), MfaExpectedAccount(a.tenantId, "", a.username),
            MfaExpectedAccount(a.tenantId, a.objectId, " "))) {
            assertEquals("INVALID_CONFIGURATION", error { manager.registerAuthMethod(MfaRegistrationParameters.Activation(
                "code", "https://$HOST$ACTIVATION_PATH", CUSTOMER_APP_ID, expected)) }.errorMessage)
        }
        assertTrue(fixture.requests.isEmpty())
    }

    @Test
    fun `validation answered after ActivateNew returns is not bound to that activation`() = runBlocking {
        val fixture = MfaTestFixture().apply { simulatePrematureActivationSuccess = true }
        val store = MemoryMfaStore(MfaStoredState(token = TOKEN))
        val manager = fixture.manager(store)
        assertEquals("INVALID_NOTIFICATION", error { manager.registerAuthMethod(registration()) }.errorMessage)
        assertEquals("INVALID_NOTIFICATION", error { manager.handlePushNotification(validation()) }.errorMessage)
        assertEquals(listOf("ActivateNew"), operations(fixture))
        assertTrue(store.state.accounts.isEmpty())
    }

    @Test
    fun `enrollment at capacity does not start activation or consume a guard`() = runBlocking {
        val store = registeredStore()
        store.state = store.state.copy(accounts = (1..100).map { account("method-$it") })
        val fixture = MfaTestFixture()
        assertTrue(error { fixture.manager(store, timeout = 20).registerAuthMethod(registration()) }.isGeneralError())
        assertTrue(fixture.requests.isEmpty())
        assertTrue(store.state.enrollments.isEmpty())
    }

    @Test
    fun `authority aliases give the same enrollment guard`() {
        fun digest(url: String) = MfaActivationParser.parse(MfaRegistrationParameters.Activation("code", url, CUSTOMER_APP_ID, expected())).digest
        assertEquals(digest("https://$HOST$ACTIVATION_PATH"), digest("https://${HOST.uppercase()}:443$ACTIVATION_PATH"))
    }

    @Test
    fun `absolute polling URL retains its path and query`() {
        val url = "https://$HOST$CALLBACK_PATH?route=1"
        assertEquals(url, MfaEndpointPolicy.notification(url).toString())
        assertTrue(runCatching { MfaEndpointPolicy.notification("http://$HOST$CALLBACK_PATH") }.isFailure)
    }

    @Test
    fun `confirmed completion survives cancellation of rotation waiter`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = registeredStore()
        val manager = fixture.manager(store)
        val release = CompletableDeferred<Unit>()
        fixture.intercept = { operation, _ ->
            if (operation == "phoneAppCompleteDeviceTokenChangeV2Request") release.await()
            null
        }
        val waiter = async { manager.updatePushRegistration(NEW_TOKEN) }
        fixture.await("phoneAppStartDeviceTokenChangeV2Request")
        val push = async { runCatching { manager.handlePushNotification(validation(true)) } }
        fixture.await("phoneAppCompleteDeviceTokenChangeV2Request")
        waiter.cancelAndJoin()
        release.complete(Unit)
        push.await().getOrThrow()
        assertEquals(NEW_TOKEN, store.state.accounts.single().token)
        assertTrue(store.state.blockedTokenUpdates.isEmpty())
    }

    @Test
    fun `cancelling validation handler does not cancel its independent waiter`() = runBlocking {
        val fixture = MfaTestFixture()
        val manager = fixture.manager(registeredStore())
        fixture.intercept = { operation, _ ->
            if (operation == "phoneAppCompleteDeviceTokenChangeV2Request") CompletableDeferred<Unit>().await()
            null
        }
        val waiter = async { runCatching { manager.updatePushRegistration(NEW_TOKEN) } }
        fixture.await("phoneAppStartDeviceTokenChangeV2Request")
        val push = async { manager.handlePushNotification(validation(true)) }
        fixture.await("phoneAppCompleteDeviceTokenChangeV2Request")
        push.cancelAndJoin()
        assertTrue(waiter.await().exceptionOrNull() is MfaSdkException)
    }

    @Test
    fun `empty store and unrelated push make no service calls`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = MemoryMfaStore()
        var saves = 0
        store.beforeSave = { saves++ }
        val manager = fixture.manager(store)
        assertTrue(manager.registeredAuthMethods().isEmpty())
        assertTrue(manager.pullPendingNotifications().isEmpty())
        assertTrue(manager.handlePushNotification(mapOf("unrelated" to "data")).isEmpty())
        manager.updatePushRegistration(TOKEN)
        manager.updatePushRegistration(TOKEN)
        assertEquals(TOKEN, store.state.token)
        assertEquals(1, saves)
        assertTrue(fixture.requests.isEmpty())
        assertTrue(error { manager.updatePushRegistration("invalid token") }.isGeneralError())
    }

    @Test
    fun `enrollment needs a token and completes only after confirmation and save`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = MemoryMfaStore()
        val manager = fixture.manager(store)
        assertTrue(error { manager.registerAuthMethod(registration()) }.isPushTokenMissing())
        manager.updatePushRegistration(TOKEN)
        val enrolled = async { manager.registerAuthMethod(registration()) }
        fixture.await("ActivateNew")
        assertTrue(manager.registeredAuthMethods().isEmpty())
        assertTrue(manager.handlePushNotification(validation()).isEmpty())
        val result = withTimeout(5_000) { enrolled.await() }
        assertEquals(account().display(), result)
        assertEquals(listOf(result), fixture.manager(store).registeredAuthMethods())
        assertEquals(listOf("ActivateNew", "PhoneAppValidateDeviceToken", "ConfirmActivation"), operations(fixture))
        assertTrue(store.state.enrollments.isNotEmpty())
    }

    @Test
    fun `first rotation after enrollment uses activation replication scope if supplied`() = runBlocking {
        for ((scope, challengeScope) in listOf("" to null, "synthetic-scope" to null,
            "synthetic-scope" to "", "synthetic-scope" to "updated-scope")) {
            val fixture = MfaTestFixture()
            fixture.activationAccount = account().copy(replicationScope = scope)
            val store = MemoryMfaStore()
            val manager = fixture.manager(store)
            manager.updatePushRegistration(TOKEN)
            val enrollment = async { manager.registerAuthMethod(registration()) }
            fixture.await("ActivateNew")
            manager.handlePushNotification(validation())
            enrollment.await()

            if (challengeScope != null) {
                fixture.responseFields = { op, fields ->
                    if (op == "PhoneAppAuthentication") fields + MfaXml("replicationScope", challengeScope) else fields
                }
                manager.handlePushNotification(auth()).single()
            }
            val reopened = fixture.manager(store)
            val rotation = async { reopened.updatePushRegistration(NEW_TOKEN) }
            fixture.await("phoneAppStartDeviceTokenChangeV2Request")
            val start = fixture.requests.last()
            assertEquals("phoneAppStartDeviceTokenChangeV2Request", start.headers["x-ms-mac-action"])
            assertEquals(scope, start.headers["x-ms-client-replication-scope"])
            reopened.handlePushNotification(validation(rotation = true))
            rotation.await()
            val rotated = store.state.accounts.single()
            assertNull(rotated.firstRotationScope)
            assertEquals(challengeScope?.takeIf { it.isNotEmpty() } ?: scope, rotated.replicationScope)
        }
    }

    @Test
    fun `reenrollment replaces credentials and invalidates old sessions without clearing replay guards`() = runBlocking {
        val fixture = MfaTestFixture()
        val original = account().copy(token = NEW_TOKEN)
        val other = account("other").copy(dosPreventer = "other-enrollment")
        val store = MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(original, other),
            submitted = setOf(OTHER_GUID), blockedTokenUpdates = setOf(original.id)))
        val manager = fixture.manager(store)
        val check = "PhoneAppCheckForAuthentication"
        fixture.intercept = { op, fields ->
            if (op == check && fields.value("dosPreventer") == other.dosPreventer)
                fixture.phone(check, listOf(MfaXml("checkForAuthenticationResult", "101"))) else null
        }
        val oldSession = manager.pullPendingNotifications().single()

        val fetchStarted = CompletableDeferred<Unit>()
        val releaseFetch = CompletableDeferred<Unit>()
        val replacement = account().copy(name = "Updated account", dosPreventer = "updated",
            secret = "JBSWY3DPEHPK3PXP")
        fixture.activationAccount = replacement
        // Return a valid old response after confirmation, while the old session is being refreshed.
        val oldResponse = fixture.intercept
        fixture.intercept = { op, fields ->
            when {
                op == "PhoneAppAuthentication" -> {
                    fetchStarted.complete(Unit)
                    releaseFetch.await()
                    null
                }
                op == "ActivateNew" -> {
                    manager.handlePushNotification(validation())
                    null
                }
                else -> oldResponse(op, fields)
            }
        }
        val lateDecision = async { error { manager.respond(oldSession, MfaAction.Deny) } }
        try {
            withTimeout(5_000) { fetchStarted.await() }
            assertEquals(replacement.display(), manager.registerAuthMethod(registration()))
            assertEquals(listOf(replacement.display(), other.display()), manager.registeredAuthMethods())
            assertEquals(replacement.secret, store.state.accounts.first().secret)
            assertEquals(TOKEN, store.state.accounts.first().token)
            assertEquals(replacement.dosPreventer, store.state.accounts.first().dosPreventer)
            assertTrue(store.state.routes.isEmpty())
            assertEquals(setOf(OTHER_GUID), store.state.submitted)
            assertEquals(setOf(original.id), store.state.blockedTokenUpdates)
        } finally {
            releaseFetch.complete(Unit)
        }
        assertTrue(lateDecision.await().isInvalidChallenge())
        assertTrue(error { manager.respond(oldSession, MfaAction.Deny) }.isInvalidChallenge())
        assertFalse("PhoneAppAuthenticationResult" in operations(fixture))
        assertTrue(store.state.routes.isEmpty())

        fixture.fetchedAccount = replacement
        fixture.intercept = oldResponse
        val fresh = manager.pullPendingNotifications().single()
        assertNotSame(oldSession, fresh)
        assertEquals(replacement.name, fresh.accountName)
    }

    @Test
    fun `early validation executes while activation response is outstanding`() = runBlocking {
        val fixture = MfaTestFixture()
        val release = CompletableDeferred<Unit>()
        fixture.intercept = { operation, _ ->
            if (operation == "ActivateNew") release.await()
            null
        }
        val manager = fixture.manager()
        manager.updatePushRegistration(TOKEN)
        val enrollment = async { manager.registerAuthMethod(registration()) }
        fixture.await("ActivateNew")
        manager.handlePushNotification(validation() - "tenantId")
        assertFalse(enrollment.isCompleted)
        assertTrue(manager.registeredAuthMethods().isEmpty())
        release.complete(Unit)
        assertEquals(account().display(), withTimeout(5_000) { enrollment.await() })
    }

    @Test
    fun `wrong tenant cannot consume the validation attempt before the correct push`() = runBlocking {
        val fixture = MfaTestFixture()
        val manager = fixture.manager()
        manager.updatePushRegistration(TOKEN)
        val enrollment = async { manager.registerAuthMethod(registration()) }
        fixture.await("ActivateNew")
        val wrong = validation() + mapOf("tenantId" to "44444444-4444-4444-8444-444444444445", "guid" to OTHER_GUID)
        assertEquals("INVALID_NOTIFICATION", error { manager.handlePushNotification(wrong) }.errorMessage)
        assertEquals(listOf("ActivateNew"), operations(fixture))
        assertTrue(manager.registeredAuthMethods().isEmpty())
        manager.handlePushNotification(validation())
        assertEquals(account().display(), enrollment.await())
        assertEquals(listOf("ActivateNew", "PhoneAppValidateDeviceToken", "ConfirmActivation"), operations(fixture))
    }

    @Test
    fun `wrong validation identity cannot confirm registration`() = runBlocking {
        val fixture = MfaTestFixture()
        fixture.intercept = { operation, _ ->
            if (operation == "PhoneAppValidateDeviceToken") fixture.phone(operation, listOf(
                MfaXml("username", "other@example.invalid"), MfaXml("accountName", "Other"),
                MfaXml("dosPreventer", "synthetic-dos"))) else null
        }
        val manager = fixture.manager()
        manager.updatePushRegistration(TOKEN)
        val enrollment = async { runCatching { manager.registerAuthMethod(registration()) } }
        fixture.await("ActivateNew")
        manager.handlePushNotification(validation())
        assertTrue(withTimeout(5_000) { enrollment.await() }.exceptionOrNull() is MfaSdkException)
        assertFalse(operations(fixture).contains("ConfirmActivation"))
        assertTrue(manager.registeredAuthMethods().isEmpty())
    }

    @Test
    fun `blank or absent validation username confirms with the activation identity`() = runBlocking {
        for (username in listOf(MfaXml("username"), MfaXml("username", "  "), null)) {
            val fixture = MfaTestFixture()
            fixture.intercept = { operation, _ ->
                if (operation == "PhoneAppValidateDeviceToken") fixture.phone(operation, listOfNotNull(
                    username, MfaXml("groupKey", "callback-group"),
                    MfaXml("accountName", "Callback name"), MfaXml("dosPreventer", "callback-dos"))) else null
            }
            val store = MemoryMfaStore()
            val manager = fixture.manager(store)
            manager.updatePushRegistration(TOKEN)
            val enrollment = async { manager.registerAuthMethod(registration()) }
            fixture.await("ActivateNew")
            manager.handlePushNotification(validation())
            val result = withTimeout(5_000) { enrollment.await() }
            assertEquals(account().username, result.username)
            val stored = store.state.accounts.single()
            assertEquals(account().username, stored.username)
            assertEquals(account().tenantId, stored.tenantId)
            assertEquals(account().objectId, stored.objectId)
            assertEquals("Callback name", stored.name)
            assertEquals("callback-dos", stored.dosPreventer)
            assertEquals("callback-group", stored.groupKey)
            assertEquals(CUSTOMER_APP_ID, stored.customerAppId)
        }
    }

    @Test
    fun `blank username from a different activation in the same tenant cannot supply metadata`() = runBlocking {
        val fixture = MfaTestFixture().apply {
            activationGuid = OTHER_GUID
            responseFields = { op, fields ->
                if (op == "PhoneAppValidateDeviceToken") fields.filterNot { it.name == "username" } +
                    MfaXml("username") else fields
            }
        }
        val store = MemoryMfaStore(MfaStoredState(token = TOKEN))
        val manager = fixture.manager(store)
        fixture.intercept = { op, _ ->
            if (op == "ActivateNew") manager.handlePushNotification(validation())
            null
        }
        assertEquals("SERVICE_REJECTED", error { manager.registerAuthMethod(registration()) }.errorMessage)
        assertEquals(listOf("ActivateNew", "PhoneAppValidateDeviceToken"), operations(fixture))
        assertTrue(store.state.accounts.isEmpty())
    }

    @Test
    fun `validation without a pending activation is rejected without contacting SAS`() = runBlocking {
        val fixture = MfaTestFixture()
        val manager = fixture.manager()
        manager.updatePushRegistration(TOKEN)
        assertTrue(error { manager.handlePushNotification(validation()) }.isGeneralError())
        assertTrue(fixture.requests.isEmpty())
        assertTrue(manager.registeredAuthMethods().isEmpty())
    }

    @Test
    fun `cancelled activation cannot be replayed and pending enrollment is not restored`() = runBlocking {
        val fixture = MfaTestFixture()
        fixture.intercept = { operation, _ ->
            if (operation == "ActivateNew") CompletableDeferred<Unit>().await()
            null
        }
        val store = MemoryMfaStore()
        val manager = fixture.manager(store)
        manager.updatePushRegistration(TOKEN)
        val enrollment = async { manager.registerAuthMethod(registration()) }
        fixture.await("ActivateNew")
        enrollment.cancelAndJoin()
        val restored = fixture.manager(store)
        assertTrue(restored.registeredAuthMethods().isEmpty())
        assertTrue(error { restored.registerAuthMethod(registration()) }.isGeneralError())
        assertTrue(error { restored.handlePushNotification(validation()) }.isGeneralError())
        assertEquals(1, fixture.requests.size)
    }

    @Test
    fun `failed save after confirmation never reports registration`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = MemoryMfaStore()
        store.beforeSave = { if (it.accounts.isNotEmpty()) throw IllegalStateException("sensitive storage detail") }
        val manager = fixture.manager(store)
        manager.updatePushRegistration(TOKEN)
        val enrollment = async { runCatching { manager.registerAuthMethod(registration()) } }
        fixture.await("ActivateNew")
        manager.handlePushNotification(validation())
        val failure = withTimeout(5_000) { enrollment.await() }.exceptionOrNull() as MfaSdkException
        assertTrue(failure.isGeneralError())
        assertFalse(failure.toString().contains("sensitive"))
        assertTrue(store.state.accounts.isEmpty())
        assertTrue(error { manager.registerAuthMethod(registration()) }.isGeneralError())
    }

    @Test
    fun `identical refreshes still reach the service but only changed routing and the replay guard are saved`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = registeredStore()
        var saves = 0
        store.beforeSave = { saves++ }
        val manager = fixture.manager(store)
        val push = auth() + ("url" to "$HOST$CALLBACK_PATH?route=new")
        val session = manager.handlePushNotification(push).single()
        assertSame(session, manager.handlePushNotification(push).single())
        assertEquals(1, saves)
        assertEquals(MfaDecision.DENIED, manager.respond(session, MfaAction.Deny))
        assertEquals(3, operations(fixture).count { it == "PhoneAppAuthentication" })
        assertEquals(2, saves)
        assertTrue(GUID in store.state.submitted)
    }

    @Test
    fun `push retrieves bound session and submits number matching once`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = registeredStore()
        val manager = fixture.manager(store)
        val session = manager.handlePushNotification(auth()).single()
        assertEquals(account().id, session.registrationId)
        assertEquals(account().username, session.username)
        assertTrue(session.requiresNumberMatching)
        assertSame(session, manager.handlePushNotification(auth()).single())
        assertTrue(error { manager.respond(session, MfaAction.Approve()) }.isInvalidCode())
        assertTrue(error { manager.respond(session, MfaAction.Approve("not-a-number")) }.isInvalidCode())
        assertEquals(MfaDecision.APPROVED, manager.respond(session, MfaAction.Approve("42")))
        assertTrue(error { manager.respond(session, MfaAction.Deny) }.isInvalidChallenge())
        assertTrue(error { fixture.manager(store).handlePushNotification(auth()) }.isInvalidChallenge())
        assertEquals(1, operations(fixture).count { it == "PhoneAppPinValidation" })
    }

    @Test
    fun `overlapping taps that finish in order both refresh the current registration`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = registeredStore()
        val manager = fixture.manager(store)
        val original = manager.handlePushNotification(auth()).single()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fixture.intercept = { _, _ ->
            started.complete(Unit)
            release.await()
            null
        }
        val first = async { manager.handlePushNotification(original.notificationData) }
        withTimeout(5_000) { started.await() }
        fixture.intercept = { _, _ ->
            release.complete(Unit)
            first.await()
            fixture.responseFields = { _, fields -> fields + MfaXml("routingHint", "latest") }
            null
        }
        assertSame(original, manager.handlePushNotification(original.notificationData).single())
        assertEquals("latest", store.state.accounts.single().routingHint)
    }

    @Test
    fun `tap and decision use the tapped route with the current token after another push`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = registeredStore()
        val manager = fixture.manager(store)
        val firstUrl = "https://$HOST$CALLBACK_PATH?route=first"
        fixture.responseFields = { _, fields -> fields + MfaXml("routingHint", "first") }
        val first = manager.handlePushNotification(auth() + ("url" to firstUrl)).single()
        fixture.responseFields = { _, fields -> fields.filterNot { it.name == "guid" } +
            listOf(MfaXml("guid", OTHER_GUID), MfaXml("routingHint", "second")) }
        manager.handlePushNotification(auth() + mapOf("guid" to OTHER_GUID, "url" to "$HOST$CALLBACK_PATH?route=second"))
        fixture.responseFields = { _, fields -> fields }

        val update = async { manager.updatePushRegistration(NEW_TOKEN) }
        fixture.await("phoneAppStartDeviceTokenChangeV2Request")
        manager.handlePushNotification(validation(rotation = true))
        update.await()
        val latest = store.state.accounts.single()
        val before = fixture.requests.size
        assertSame(first, manager.handlePushNotification(first.notificationData).single())
        assertEquals(listOf("PhoneAppAuthentication"), operations(fixture).drop(before))
        assertTrue(store.state.submitted.isEmpty())
        assertEquals(MfaDecision.DENIED, manager.respond(first, MfaAction.Deny))
        for (request in fixture.requests.drop(before)) {
            assertEquals(URI(firstUrl), request.endpoint)
            assertEquals("first", request.headers["x-ms-routing-hint"])
            assertEquals(NEW_TOKEN, request.fields().child("phoneAppContext").value("deviceToken"))
        }
        assertEquals(latest, store.state.accounts.single())
    }

    @Test
    fun `tap and decision after restart use the persisted request route rather than a later account route`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = registeredStore()
        val manager = fixture.manager(store)
        val firstUrl = "https://$HOST$CALLBACK_PATH?route=first"
        fixture.responseFields = { _, fields -> fields + MfaXml("routingHint", "first") }
        val first = manager.handlePushNotification(auth() + ("url" to firstUrl)).single()
        fixture.responseFields = { _, fields -> fields.filterNot { it.name == "guid" } +
            listOf(MfaXml("guid", OTHER_GUID), MfaXml("routingHint", "second")) }
        manager.handlePushNotification(auth() + mapOf("guid" to OTHER_GUID, "url" to "$HOST$CALLBACK_PATH?route=second"))
        fixture.responseFields = { _, fields -> fields }
        val latest = store.state.accounts.single()
        assertEquals("second", latest.routingHint)

        val restarted = fixture.manager(store)
        val before = fixture.requests.size
        val refreshed = restarted.handlePushNotification(first.notificationData).single()
        assertEquals(MfaDecision.DENIED, restarted.respond(refreshed, MfaAction.Deny))
        assertEquals(listOf("PhoneAppAuthentication", "PhoneAppAuthentication", "PhoneAppAuthenticationResult"),
            operations(fixture).drop(before))
        for (request in fixture.requests.drop(before)) {
            assertEquals(URI(firstUrl), request.endpoint)
            assertEquals("first", request.headers["x-ms-routing-hint"])
        }
        assertEquals(latest, store.state.accounts.single())
        assertEquals(setOf(OTHER_GUID), store.state.routes.keys)
    }

    @Test
    fun `persisted request routes are capped per registration`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = registeredStore()
        val manager = fixture.manager(store)
        val guids = (0..MfaStoredState.MAX_ROUTES_PER_ACCOUNT).map { "11111111-1111-4111-8111-%012d".format(it) }
        for (guid in guids) {
            fixture.responseFields = { _, fields -> fields.filterNot { it.name == "guid" } + MfaXml("guid", guid) }
            manager.handlePushNotification(auth() + ("guid" to guid))
        }
        assertEquals(guids.drop(1).toSet(), store.state.routes.keys)
    }

    @Test
    fun `redelivered push keeps its request route after polling moves the registration to another host`() = runBlocking {
        for (restart in listOf(false, true)) {
            val fixture = MfaTestFixture()
            val store = registeredStore()
            val manager = fixture.manager(store)
            val first = manager.handlePushNotification(auth()).single()
            val movedHost = "moved.mobileappcommunicator.auth.microsoft.com"
            fixture.responseFields = { op, fields ->
                when (op) {
                    "PhoneAppCheckForAuthentication" -> fields.filterNot { it.name == "padUrl" } + MfaXml("padUrl", movedHost)
                    "PhoneAppAuthentication" -> fields.filterNot { it.name == "guid" } + MfaXml("guid", OTHER_GUID)
                    else -> fields
                }
            }
            assertEquals(OTHER_GUID, manager.pullPendingNotifications().single().guid)
            assertEquals(movedHost, URI(store.state.accounts.single().endpoint).host)
            fixture.responseFields = { _, fields -> fields }

            val target = if (restart) fixture.manager(store) else manager
            val before = fixture.requests.size
            val redelivered = target.handlePushNotification(auth()).single()
            if (!restart) assertSame(first, redelivered)
            assertEquals(listOf("PhoneAppAuthentication"), operations(fixture).drop(before))
            assertEquals(HOST, fixture.requests.last().endpoint.host)
            assertEquals(MfaDecision.DENIED, target.respond(redelivered, MfaAction.Deny))
            assertEquals(HOST, fixture.requests.last().endpoint.host)
            assertEquals(movedHost, URI(store.state.accounts.single().endpoint).host)
        }
    }

    @Test
    fun `redelivered push keeps its request routing metadata after another request reroutes the registration`() = runBlocking {
        for (restart in listOf(false, true)) {
            val fixture = MfaTestFixture()
            val store = registeredStore()
            val manager = fixture.manager(store)
            val firstUrl = "https://$HOST$CALLBACK_PATH?route=first"
            val push = auth() + ("url" to firstUrl)
            fixture.responseFields = { _, fields -> fields + MfaXml("routingHint", "first") }
            val first = manager.handlePushNotification(push).single()
            fixture.responseFields = { _, fields -> fields.filterNot { it.name == "guid" } +
                listOf(MfaXml("guid", OTHER_GUID), MfaXml("routingHint", "second")) }
            manager.handlePushNotification(auth() + mapOf("guid" to OTHER_GUID, "url" to "$HOST$CALLBACK_PATH?route=second"))
            // The redelivered request's responses omit every optional routing field.
            fixture.responseFields = { _, fields -> fields }
            val latest = store.state.accounts.single()
            assertEquals("second", latest.routingHint)

            val target = if (restart) fixture.manager(store) else manager
            val before = fixture.requests.size
            val redelivered = target.handlePushNotification(push).single()
            if (!restart) assertSame(first, redelivered)
            assertEquals("first", store.state.routes.getValue(GUID).routingHint)
            assertEquals(MfaDecision.DENIED, target.respond(redelivered, MfaAction.Deny))
            assertEquals(listOf("PhoneAppAuthentication", "PhoneAppAuthentication", "PhoneAppAuthenticationResult"),
                operations(fixture).drop(before))
            for (request in fixture.requests.drop(before)) {
                assertEquals(URI(firstUrl), request.endpoint)
                assertEquals("first", request.headers["x-ms-routing-hint"])
            }
            assertEquals(latest, store.state.accounts.single())
        }
    }

    @Test
    fun `token rotation rejects qualified or unrelated account results and keeps its guard`() = runBlocking {
        val entries = listOf<(List<MfaXml>) -> MfaXml>(
            { c -> MfaXml("ext:account", attributes = mapOf("xmlns:ext" to "urn:example:ext"),
                children = c.map { MfaXml("ext:${it.name}", it.text) }) },
            { c -> MfaXml("result", children = c) }
        )
        for (entry in entries) {
            val fixture = MfaTestFixture()
            val store = registeredStore()
            val manager = fixture.manager(store)
            fixture.responseFields = { op, fields ->
                if (op != "phoneAppCompleteDeviceTokenChangeV2Request") fields else fields.map { f ->
                    if (f.name == "accountValidationResults") {
                        MfaXml(f.name, children = listOf(entry(f.children.single().children)))
                    } else f
                }
            }
            val update = async { runCatching { manager.updatePushRegistration(NEW_TOKEN) } }
            fixture.await("phoneAppStartDeviceTokenChangeV2Request")
            assertTrue(error { manager.handlePushNotification(validation(true)) }.isGeneralError())
            assertTrue((update.await().exceptionOrNull() as MfaSdkException).isGeneralError())
            assertEquals(TOKEN, store.state.accounts.single().token)
            assertTrue(account().id in store.state.blockedTokenUpdates)
        }
    }

    @Test
    fun `polling skips a locally submitted request and still returns later accounts`() = runBlocking {
        val fixture = MfaTestFixture()
        val second = account("second").copy(dosPreventer = "second")
        val store = MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(account(), second)))
        val manager = fixture.manager(store)
        val submitted = manager.handlePushNotification(auth()).single()
        assertEquals(MfaDecision.DENIED, manager.respond(submitted, MfaAction.Deny))

        fixture.intercept = { op, fields ->
            if (op == "PhoneAppCheckForAuthentication") {
                fixture.fetchedAccount = if (fields.value("dosPreventer") == second.dosPreventer) second else account()
            }
            null
        }
        fixture.responseFields = { op, fields ->
            if (op == "PhoneAppAuthentication" && fixture.fetchedAccount.id == second.id) {
                fields.filterNot { it.name == "guid" } + MfaXml("guid", OTHER_GUID)
            } else fields
        }
        val pending = manager.pullPendingNotifications().single()
        assertEquals(OTHER_GUID, pending.guid)
        assertEquals(second.id, pending.registrationId)
        assertEquals(setOf(OTHER_GUID), store.state.routes.keys)
        assertTrue(GUID in store.state.submitted)
    }

    @Test
    fun `tap refreshes the exact pushed or pulled request after restart without submitting a decision`() = runBlocking {
        for (pull in listOf(false, true)) {
            val fixture = MfaTestFixture()
            val store = registeredStore()
            val manager = fixture.manager(store)
            val session = (if (pull) manager.pullPendingNotifications() else manager.handlePushNotification(auth())).single()
            val tap = session.notificationData
            val restarted = fixture.manager(store)
            val before = fixture.requests.size
            val unknownRegistration = error {
                restarted.handlePushNotification(tap + ("registrationId" to "unknown"))
            }
            assertTrue(unknownRegistration.isRegistrationNotFound())
            assertEquals("REGISTRATION_NOT_FOUND", unknownRegistration.errorMessage)
            assertEquals("INVALID_NOTIFICATION", error {
                restarted.handlePushNotification(tap + ("url" to HOST))
            }.errorMessage)
            assertEquals(before, fixture.requests.size)
            val refreshed = restarted.handlePushNotification(tap).single()
            assertEquals(session.guid, refreshed.guid)
            assertEquals(session.registrationId, refreshed.registrationId)
            assertEquals(listOf("PhoneAppAuthentication"), operations(fixture).drop(before))
            assertSame(refreshed, restarted.handlePushNotification(tap).single())
            assertEquals(before + 2, fixture.requests.size)
            assertEquals(MfaDecision.DENIED, restarted.respond(refreshed, MfaAction.Deny))
            assertTrue(error { fixture.manager(store).handlePushNotification(tap) }.isInvalidChallenge())
        }
    }

    @Test
    fun `pull uses registration proof and supplied routing without endpoint discovery`() = runBlocking {
        val fixture = MfaTestFixture()
        val account = account().copy(replicationScope = "synthetic-scope",
            endpoint = "https://$HOST$CALLBACK_PATH?route=synthetic")
        val manager = fixture.manager(MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(account))))
        val session = manager.pullPendingNotifications().single()
        assertEquals(account.id, session.registrationId)
        assertEquals(URI(account.endpoint), fixture.requests.first().endpoint)
        assertEquals(listOf("PhoneAppCheckForAuthentication", "PhoneAppAuthentication"), operations(fixture))
        assertEquals(MfaDecision.DENIED, manager.respond(session, MfaAction.Deny))
        assertEquals("PhoneAppAuthenticationResult", operations(fixture).last())
    }

    @Test
    fun `poll uses tokens confirmed during discovery for the fetch and the next account check`() = runBlocking {
        val fixture = MfaTestFixture()
        val second = account("second").copy(dosPreventer = "second")
        val store = MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(account(), second)))
        val manager = fixture.manager(store)
        val check = "PhoneAppCheckForAuthentication"
        val release = CompletableDeferred<Unit>()
        fixture.intercept = { op, fields ->
            if (op == check) release.await()
            if (op == check && fields.value("dosPreventer") == second.dosPreventer) {
                fixture.phone(op, listOf(MfaXml("checkForAuthenticationResult", "101"), MfaXml("padUrl")))
            } else null
        }

        val poll = async { manager.pullPendingNotifications() }
        try {
            fixture.await(check)
            val update = async { manager.updatePushRegistration(NEW_TOKEN) }
            for ((registered, guid) in listOf(account() to GUID, second to OTHER_GUID)) {
                fixture.await("phoneAppStartDeviceTokenChangeV2Request")
                fixture.fetchedAccount = registered
                manager.handlePushNotification(validation(true) + ("guid" to guid))
            }
            update.await()
            fixture.fetchedAccount = account()
        } finally {
            release.complete(Unit)
        }
        assertEquals(GUID, poll.await().single().guid)
        val (fetch, nextCheck) = fixture.requests.takeLast(2).map { it.fields() }
        assertEquals(NEW_TOKEN, fetch.child("phoneAppContext").value("deviceToken"))
        assertEquals(NEW_TOKEN, nextCheck.value("deviceToken"))
        assertEquals(TOKEN, nextCheck.value("previousDeviceToken"))
    }

    @Test
    fun `poll skips SAS InvalidDevice and checks later registrations`() = runBlocking {
        val fixture = MfaTestFixture()
        val first = account("empty").copy(dosPreventer = "empty")
        val store = MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(first, account())))
        val check = "PhoneAppCheckForAuthentication"
        fixture.intercept = { op, fields ->
            if (op == check && fields.value("dosPreventer") == first.dosPreventer)
                fixture.phone(check, listOf(MfaXml("checkForAuthenticationResult", "101"))) else null
        }
        assertEquals(account().id, fixture.manager(store).pullPendingNotifications().single().registrationId)
        assertEquals(listOf(check, check, "PhoneAppAuthentication"), operations(fixture))
    }

    @Test
    fun `successful poll without a usable destination fails instead of returning no sessions`() = runBlocking {
        val fixture = MfaTestFixture()
        val manager = fixture.manager(registeredStore())
        fixture.responseFields = { _, fields ->
            fields.filterNot { it.name == "padUrl" } + MfaXml("padUrl")
        }
        assertTrue(error { manager.pullPendingNotifications() }.isGeneralError())
        assertEquals(listOf("PhoneAppCheckForAuthentication"), operations(fixture))
    }

    @Test
    fun `polling an existing request refreshes the route without replacing the issued session`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = registeredStore()
        val manager = fixture.manager(store)
        val session = manager.handlePushNotification(auth() + ("url" to "$HOST$CALLBACK_PATH?route=push")).single()
        assertSame(session, manager.pullPendingNotifications().single())
        assertEquals(account().endpoint, store.state.accounts.single().endpoint)
        assertEquals(MfaDecision.DENIED, manager.respond(session, MfaAction.Deny))
        assertEquals(URI(account().endpoint), fixture.requests.last().endpoint)
    }

    @Test
    fun `decision acknowledgments use the pending account and do not require envelope version 1_6`() = runBlocking {
        for ((action, version) in listOf(MfaAction.Approve("42") to null, MfaAction.Deny to "1.7")) {
            val fixture = MfaTestFixture()
            val manager = fixture.manager(registeredStore())
            val session = manager.handlePushNotification(auth()).single()
            fixture.responseVersion = version
            fixture.responseFields = { op, fields ->
                if (op == "PhoneAppPinValidation" || op == "PhoneAppAuthenticationResult") fields +
                    listOf("tenantId", "azureObjectId", "username", "phoneAppAccountName").map { MfaXml(it, "other") }
                else fields
            }
            val expected = if (action is MfaAction.Approve) MfaDecision.APPROVED else MfaDecision.DENIED
            assertEquals(expected, manager.respond(session, action))
        }
    }

    @Test
    fun `mismatched account unsupported and ordinary policies fail retrieval`() = runBlocking {
        val fixture = MfaTestFixture()
        val manager = fixture.manager(registeredStore())
        fixture.fetchedAccount = account().copy(objectId = "other-object")
        assertTrue(error { manager.handlePushNotification(auth()) }.isGeneralError())
        fixture.fetchedAccount = account()
        fixture.credentialPolicy = "malformed"
        assertTrue(error { manager.handlePushNotification(auth()) }.isGeneralError())
        fixture.credentialPolicy = ""
        fixture.entropyChallenges.clear()
        assertTrue(error { manager.handlePushNotification(auth()) }.isGeneralError())
        assertFalse(operations(fixture).any { it in setOf("PhoneAppPinValidation", "PhoneAppAuthenticationResult") })
    }

    @Test
    fun `absent or empty credential policy with complete number matching is accepted`() = runBlocking {
        for (policy in listOf(null, "", "   ")) {
            val fixture = MfaTestFixture()
            fixture.responseFields = { op, fields ->
                if (op == "PhoneAppAuthentication") fields.filterNot { it.name == "userCredentialPolicy" } +
                    listOfNotNull(policy?.let { MfaXml("userCredentialPolicy", it) }) else fields
            }
            val manager = fixture.manager(registeredStore())
            val session = manager.handlePushNotification(auth()).single()
            assertTrue(session.requiresNumberMatching)
            assertEquals(MfaDecision.APPROVED, manager.respond(session, MfaAction.Approve("42")))
        }
    }

    @Test
    fun `absent or empty credential policy without number matching challenges is not accepted`() = runBlocking {
        for (policy in listOf(null, "")) {
            val fixture = MfaTestFixture()
            fixture.entropyChallenges.clear()
            fixture.responseFields = { op, fields ->
                if (op == "PhoneAppAuthentication") fields.filterNot { it.name == "userCredentialPolicy" } +
                    listOfNotNull(policy?.let { MfaXml("userCredentialPolicy", it) }) else fields
            }
            assertTrue(error { fixture.manager(registeredStore()).handlePushNotification(auth()) }.isGeneralError())
            assertFalse(operations(fixture).contains("PhoneAppPinValidation"))
        }
    }

    @Test
    fun `authoritative policy changes block decision before submission`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = registeredStore()
        val manager = fixture.manager(store)
        val session = manager.handlePushNotification(auth()).single()
        fixture.entropyChallenges.clear()
        assertTrue(error { manager.respond(session, MfaAction.Approve("42")) }.isGeneralError())
        assertTrue(store.state.submitted.isEmpty())
        assertFalse(operations(fixture).contains("PhoneAppPinValidation"))
    }

    @Test
    fun `older decision refresh cannot submit after a newer same GUID response is rejected`() = runBlocking {
        fun guid(value: String?): MfaTestFixture.() -> Unit = {
            responseFields = { _, fields -> fields.filterNot { it.name == "guid" } + listOfNotNull(value?.let { MfaXml("guid", it) }) }
        }
        // Each newer response is received but fails validation; a transport failure (null) carries no verdict.
        val newerResponses = listOf<Pair<String?, MfaTestFixture.() -> Unit>>(
            "UNSUPPORTED_POLICY" to {
                responseFields = { _, fields -> fields.filterNot { it.name == "isAppLockRequired" } +
                    MfaXml("isAppLockRequired", "yes") }
            },
            "INVALID_RESPONSE" to guid(null),
            "INVALID_RESPONSE" to guid("not-a-guid"),
            "INVALID_RESPONSE" to guid(OTHER_GUID),
            "SERVICE_REJECTED" to { intercept = { op, _ -> phone(op, emptyList(), disposition = "failure") } },
            null to { intercept = { _, _ -> MfaWireResponse(503, byteArrayOf()) } }
        )
        for ((code, newer) in newerResponses) for (action in listOf(MfaAction.Approve("42"), MfaAction.Deny)) {
            val fixture = MfaTestFixture()
            val store = registeredStore()
            val manager = fixture.manager(store)
            val session = manager.handlePushNotification(auth()).single()
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            fixture.intercept = { op, _ ->
                if (op == "PhoneAppAuthentication" && entered.complete(Unit)) release.await()
                null
            }
            val decision = async { runCatching { manager.respond(session, action) } }
            try {
                withTimeout(5_000) { entered.await() }
                fixture.newer()
                assertTrue(error { manager.handlePushNotification(session.notificationData) }.isGeneralError())
            } finally {
                fixture.responseFields = { _, fields -> fields }
                fixture.intercept = { _, _ -> null }
                release.complete(Unit)
            }
            val expected = if (action is MfaAction.Approve) MfaDecision.APPROVED else MfaDecision.DENIED
            if (code == null) {
                assertEquals(expected, decision.await().getOrThrow())
                continue
            }
            val failure = error { decision.await().getOrThrow() }
            assertTrue(failure.isGeneralError())
            assertEquals(code, failure.errorMessage)
            assertTrue(store.state.submitted.isEmpty())
            assertFalse(operations(fixture).any { it in setOf("PhoneAppPinValidation", "PhoneAppAuthenticationResult") })

            // The rejection does not consume the session; a newer supported refresh can still decide.
            assertEquals(expected, manager.respond(session, action))
        }
    }

    @Test
    fun `incomplete entropy challenges fail retrieval and refresh without consuming the session`() = runBlocking {
        for (field in listOf("firstEntropyChallenge", "secondEntropyChallenge", "thirdEntropyChallenge")) {
            for (value in listOf(null, "   ")) {
                val fixture = MfaTestFixture()
                val store = registeredStore()
                val manager = fixture.manager(store)
                val session = manager.handlePushNotification(auth()).single()
                if (value == null) fixture.entropyChallenges.remove(field) else fixture.entropyChallenges[field] = value
                assertEquals("INVALID_RESPONSE", error { fixture.manager(store).pullPendingNotifications() }.errorMessage)
                assertEquals("INVALID_RESPONSE", error { manager.respond(session, MfaAction.Approve("42")) }.errorMessage)
                assertTrue(store.state.submitted.isEmpty())
                assertFalse(operations(fixture).contains("PhoneAppPinValidation"))
            }
        }
    }

    @Test
    fun `session retrieval requires matching method identity even for the same user`() = runBlocking {
        for (methodId in listOf(null, "", "another-method")) {
            val fixture = MfaTestFixture()
            fixture.responseFields = { operation, fields ->
                if (operation == "PhoneAppAuthentication") fields.filterNot { it.name == "phoneAppDetailId" } +
                    (methodId?.let { listOf(MfaXml("phoneAppDetailId", it)) } ?: emptyList()) else fields
            }
            val manager = fixture.manager(registeredStore())
            assertTrue(error { manager.handlePushNotification(auth()) }.isGeneralError())
            assertFalse(operations(fixture).any {
                it in setOf("PhoneAppPinValidation", "PhoneAppAuthenticationResult")
            })
        }
    }

    @Test
    fun `pre-decision refresh requires the original method identity`() = runBlocking {
        for (methodId in listOf(null, "", "another-method")) {
            val fixture = MfaTestFixture()
            val store = registeredStore()
            val manager = fixture.manager(store)
            val session = manager.handlePushNotification(auth()).single()
            fixture.responseFields = { operation, fields ->
                if (operation == "PhoneAppAuthentication") fields.filterNot { it.name == "phoneAppDetailId" } +
                    (methodId?.let { listOf(MfaXml("phoneAppDetailId", it)) } ?: emptyList()) else fields
            }
            assertTrue(error { manager.respond(session, MfaAction.Approve("42")) }.isGeneralError())
            assertTrue(store.state.submitted.isEmpty())
            assertFalse(operations(fixture).contains("PhoneAppPinValidation"))
        }
    }

    @Test
    fun `absent policy flags are treated as false and permit number matching`() = runBlocking {
        val fixture = MfaTestFixture()
        val flags = setOf("returnLocationData", "isAppLockRequired", "pinChangeRequired", "userCredentialPolicy")
        fixture.responseFields = { operation, fields ->
            if (operation == "PhoneAppAuthentication") fields.filterNot { it.name in flags } else fields
        }
        val manager = fixture.manager(registeredStore())
        val session = manager.handlePushNotification(auth()).single()
        assertEquals(MfaDecision.APPROVED, manager.respond(session, MfaAction.Approve("42")))
    }

    @Test
    fun `empty or affirmative required policy flags never authorize sessions or decisions`() = runBlocking {
        for (flag in listOf("returnLocationData", "isSilent", "isAppLockRequired")) {
            for (value in if (flag == "isSilent") listOf(null, "", "yes") else listOf("", "yes")) {
                val fixture = MfaTestFixture()
                val store = registeredStore()
                val manager = fixture.manager(store)
                val session = manager.handlePushNotification(auth()).single()
                fixture.responseFields = { operation, fields ->
                    if (operation == "PhoneAppAuthentication") fields.filterNot { it.name == flag } +
                        (value?.let { listOf(MfaXml(flag, it)) } ?: emptyList()) else fields
                }
                assertTrue(error { fixture.manager(store).handlePushNotification(auth()) }.isGeneralError())
                assertTrue(error { manager.respond(session, MfaAction.Deny) }.isGeneralError())
                assertFalse(operations(fixture).any {
                    it in setOf("PhoneAppPinValidation", "PhoneAppAuthenticationResult")
                })
            }
        }
    }

    @Test
    fun `absent or explicitly false PIN change flag permits number matching`() = runBlocking {
        for (value in listOf(null, "No", "FALSE", "0")) {
            val fixture = MfaTestFixture()
            fixture.responseFields = { op, fields ->
                if (op == "PhoneAppAuthentication") fields.filterNot { it.name == "pinChangeRequired" } +
                    listOfNotNull(value?.let { MfaXml("pinChangeRequired", it) }) else fields
            }
            val manager = fixture.manager(registeredStore())
            val session = manager.handlePushNotification(auth()).single()
            assertTrue(session.requiresNumberMatching)
            assertEquals(MfaDecision.APPROVED, manager.respond(session, MfaAction.Approve("42")))
        }
    }

    @Test
    fun `present unsupported or malformed PIN change flag blocks retrieval and decision refresh`() = runBlocking {
        val flag = "pinChangeRequired"
        val invalidFields = listOf(
            listOf(MfaXml(flag, "true")), listOf(MfaXml(flag, "yes")), listOf(MfaXml(flag, "1")),
            listOf(MfaXml(flag, "")), listOf(MfaXml(flag, "unknown")),
            listOf(MfaXml(flag, children = listOf(MfaXml("value", "false")))),
            listOf(MfaXml(flag, "false"), MfaXml(flag, "false"))
        )
        for (replacement in invalidFields) {
            val fixture = MfaTestFixture()
            val store = registeredStore()
            val manager = fixture.manager(store)
            val session = manager.handlePushNotification(auth()).single()
            fixture.responseFields = { op, fields ->
                if (op == "PhoneAppAuthentication") fields.filterNot { it.name == flag } + replacement else fields
            }
            assertTrue(error { fixture.manager(store).handlePushNotification(auth()) }.isGeneralError())
            assertTrue(error { manager.respond(session, MfaAction.Deny) }.isGeneralError())
            assertTrue(store.state.submitted.isEmpty())
            assertFalse(operations(fixture).contains("PhoneAppAuthenticationResult"))
        }
    }

    @Test
    fun `inactive number match reports invalid challenge immediately and cannot be resubmitted`() = runBlocking {
        val fixture = MfaTestFixture()
        fixture.decisionCode = "5"
        val store = registeredStore()
        val manager = fixture.manager(store)
        val session = manager.handlePushNotification(auth()).single()
        assertTrue(error { manager.respond(session, MfaAction.Approve("42")) }.isInvalidChallenge())
        assertTrue(error { manager.respond(session, MfaAction.Deny) }.isInvalidChallenge())
        assertTrue(error { fixture.manager(store).handlePushNotification(auth()) }.isInvalidChallenge())
        assertEquals(1, operations(fixture).count { it == "PhoneAppPinValidation" })
        assertFalse(operations(fixture).contains("PhoneAppAuthenticationResult"))
    }

    @Test
    fun `result five on denial is not a number matching result`() = runBlocking {
        val fixture = MfaTestFixture()
        fixture.responseFields = { op, fields ->
            if (op == "PhoneAppAuthenticationResult") listOf(MfaXml("authenticationResultResult", "5")) else fields
        }
        val manager = fixture.manager(registeredStore())
        val session = manager.handlePushNotification(auth()).single()
        assertTrue(error { manager.respond(session, MfaAction.Deny) }.isGeneralError())
    }

    @Test
    fun `wrong number service rejection never returns denied or authorizes retry`() = runBlocking {
        val fixture = MfaTestFixture()
        fixture.decisionCode = "7"
        val manager = fixture.manager(registeredStore())
        val session = manager.handlePushNotification(auth()).single()
        assertTrue(error { manager.respond(session, MfaAction.Approve("42")) }.isGeneralError())
        assertTrue(error { manager.respond(session, MfaAction.Approve("42")) }.isInvalidChallenge())
        assertEquals(1, operations(fixture).count { it == "PhoneAppPinValidation" })
    }

    @Test
    fun `cancellation after decision submission preserves durable replay guard`() = runBlocking {
        val fixture = MfaTestFixture()
        fixture.intercept = { operation, _ ->
            if (operation == "PhoneAppPinValidation") CompletableDeferred<Unit>().await()
            null
        }
        val store = registeredStore()
        val manager = fixture.manager(store)
        val session = manager.handlePushNotification(auth()).single()
        val response = async { manager.respond(session, MfaAction.Approve("42")) }
        fixture.await("PhoneAppPinValidation")
        response.cancelAndJoin()
        assertTrue(store.state.submitted.contains(GUID))
        assertTrue(error { manager.respond(session, MfaAction.Deny) }.isInvalidChallenge())
    }

    @Test
    fun `V2 token update validates HMAC and persists previous token before success`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = registeredStore()
        val manager = fixture.manager(store)
        val update = async { manager.updatePushRegistration(NEW_TOKEN) }
        fixture.await("phoneAppStartDeviceTokenChangeV2Request")
        assertEquals(NEW_TOKEN, store.state.token)
        assertEquals(TOKEN, store.state.accounts.single().token)
        manager.handlePushNotification(validation(rotation = true))
        withTimeout(5_000) { update.await() }
        assertEquals(NEW_TOKEN, store.state.accounts.single().token)
        assertEquals(TOKEN, store.state.accounts.single().previousToken)
        assertTrue(store.state.blockedTokenUpdates.isEmpty())
        val count = fixture.requests.size
        manager.updatePushRegistration(NEW_TOKEN)
        assertEquals(count, fixture.requests.size)
        assertEquals(listOf("phoneAppStartDeviceTokenChangeV2Request", "phoneAppCompleteDeviceTokenChangeV2Request"),
            operations(fixture))
    }

    @Test
    fun `rotation requires the registered tenant but ignores UUID casing`() = runBlocking {
        val fixture = MfaTestFixture()
        val registered = account().copy(tenantId = "abcdef12-2222-4222-8222-222222222222")
        fixture.fetchedAccount = registered
        val store = MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(registered)))
        val manager = fixture.manager(store)
        val update = async { manager.updatePushRegistration(NEW_TOKEN) }
        fixture.await("phoneAppStartDeviceTokenChangeV2Request")
        val push = validation(rotation = true)
        assertEquals("INVALID_NOTIFICATION", error { manager.handlePushNotification(push - "tenantId") }.errorMessage)
        assertEquals("INVALID_NOTIFICATION", error { manager.handlePushNotification(push) }.errorMessage)
        manager.handlePushNotification(push + ("tenantId" to registered.tenantId.uppercase()))
        update.await()
        assertEquals(NEW_TOKEN, store.state.accounts.single().token)
        assertTrue(store.state.blockedTokenUpdates.isEmpty())
    }

    @Test
    fun `early V2 validation does not commit before start acknowledgment`() = runBlocking {
        val fixture = MfaTestFixture()
        val release = CompletableDeferred<Unit>()
        fixture.intercept = { operation, _ ->
            if (operation == "phoneAppStartDeviceTokenChangeV2Request") release.await()
            null
        }
        val store = registeredStore()
        val manager = fixture.manager(store)
        val update = async { manager.updatePushRegistration(NEW_TOKEN) }
        fixture.await("phoneAppStartDeviceTokenChangeV2Request")
        manager.handlePushNotification(validation(true))
        assertFalse(update.isCompleted)
        assertEquals(TOKEN, store.state.accounts.single().token)
        release.complete(Unit)
        withTimeout(5_000) { update.await() }
        assertEquals(NEW_TOKEN, store.state.accounts.single().token)
    }

    @Test
    fun `rotation skips unchanged accounts and preserves partial per-account progress`() = runBlocking {
        val fixture = MfaTestFixture()
        val first = account()
        val second = account("method-2").copy(objectId = "different-object")
        val unchanged = account("method-3").copy(token = NEW_TOKEN)
        val store = MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(first, second, unchanged)))
        val manager = fixture.manager(store)
        val update = async { runCatching { manager.updatePushRegistration(NEW_TOKEN) } }
        fixture.await("phoneAppStartDeviceTokenChangeV2Request")
        manager.handlePushNotification(validation(true))
        fixture.await("phoneAppStartDeviceTokenChangeV2Request")
        fixture.fetchedAccount = second
        assertTrue(error { manager.handlePushNotification(validation(true)) }.isGeneralError())
        fixture.completionAccountResult = "Rejected"
        assertTrue(error { manager.handlePushNotification(validation(true) + ("guid" to OTHER_GUID)) }.isGeneralError())
        assertTrue(withTimeout(5_000) { update.await() }.exceptionOrNull() is MfaSdkException)
        assertEquals(listOf(NEW_TOKEN, TOKEN, NEW_TOKEN), store.state.accounts.map { it.token })
        assertEquals(setOf(second.id), store.state.blockedTokenUpdates)
        store.state.validate()
        val count = fixture.requests.size
        assertTrue(error { fixture.manager(store).updatePushRegistration(NEW_TOKEN) }.isGeneralError())
        assertEquals(count, fixture.requests.size)
    }

    @Test
    fun `later call updates distinguishable accounts without replaying an uncertain start`() = runBlocking {
        val start = "phoneAppStartDeviceTokenChangeV2Request"
        val complete = "phoneAppCompleteDeviceTokenChangeV2Request"
        for (restart in listOf(false, true)) {
            val fixture = MfaTestFixture()
            val first = account()
            val ambiguous = account("same-route")
            val otherHost = "other.$HOST"
            val second = account("untouched").let {
                if (restart) it.copy(endpoint = "https://$otherHost$CALLBACK_PATH") else it.copy(tenantId = "other-tenant")
            }
            val store = MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(first, ambiguous, second)))
            val manager = fixture.manager(store)
            fixture.intercept = { op, _ -> if (op == start) MfaWireResponse(503, byteArrayOf()) else null }
            assertTrue(error { manager.updatePushRegistration(NEW_TOKEN) }.isGeneralError())
            assertEquals(listOf(start), operations(fixture))
            fixture.await(start)
            if (restart) {
                // A later polling response changed A's live route; its outstanding push still uses the old one.
                store.state = store.state.copy(accounts = store.state.accounts.map {
                    if (it.id == first.id) it.copy(endpoint = second.endpoint) else it
                })
            }
            val retry = if (restart) fixture.manager(store) else manager
            fixture.intercept = { _, _ -> null }
            fixture.fetchedAccount = second
            val result = async { runCatching { retry.updatePushRegistration(NEW_TOKEN) } }
            fixture.await(start)
            assertTrue(error { retry.handlePushNotification(validation(true)) }.isGeneralError())
            retry.handlePushNotification(validation(true) + mapOf(
                "tenantId" to second.tenantId, "url" to second.endpoint))
            assertTrue(result.await().exceptionOrNull() is MfaSdkException)
            assertEquals(listOf(TOKEN, TOKEN, NEW_TOKEN), store.state.accounts.map { it.token })
            assertEquals(setOf(first.id), store.state.blockedTokenUpdates)
            assertTrue(error { retry.updatePushRegistration(NEW_TOKEN) }.isGeneralError())
            assertEquals(listOf(start, start, complete), operations(fixture))
        }
    }

    @Test
    fun `legacy guard with unknown start host cannot be disambiguated by current host`() = runBlocking {
        val first = account()
        val second = account("other-method").copy(endpoint = "https://other.$HOST$CALLBACK_PATH")
        val store = MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(first, second),
            blockedTokenUpdates = setOf(first.id)))
        val fixture = MfaTestFixture()
        assertTrue(error { fixture.manager(store).updatePushRegistration(NEW_TOKEN) }.isGeneralError())
        assertTrue(fixture.requests.isEmpty())
        assertEquals(setOf(first.id), store.state.blockedTokenUpdates)
    }

    @Test
    fun `rotation cancellation and malformed validation never update token or replay`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = registeredStore()
        val manager = fixture.manager(store)
        val update = async { manager.updatePushRegistration(NEW_TOKEN) }
        fixture.await("phoneAppStartDeviceTokenChangeV2Request")
        assertTrue(error { manager.handlePushNotification(validation(true) + ("tenantId" to "wrong-tenant")) }.isGeneralError())
        assertTrue(error { manager.handlePushNotification(validation(true) + ("oathCounter" to "-1")) }.isGeneralError())
        update.cancelAndJoin()
        assertEquals(TOKEN, store.state.accounts.single().token)
        assertEquals(setOf(account().id), store.state.blockedTokenUpdates)
        assertTrue(error { fixture.manager(store).updatePushRegistration(NEW_TOKEN) }.isGeneralError())
        assertEquals(1, fixture.requests.size)
    }

    @Test
    fun `validation-only HTTP 200 never creates a registration decision or token update`() = runBlocking {
        val fixture = MfaTestFixture()
        val validationOnly = fixture.wire(MfaXml("eeidContractValidation", attributes = mapOf(
            "mode" to "validation-only", "contractValid" to "true", "workflowExecuted" to "false")))
        fixture.intercept = { _, _ -> validationOnly }
        val empty = fixture.manager()
        empty.updatePushRegistration(TOKEN)
        assertTrue(error { empty.registerAuthMethod(registration()) }.isGeneralError())
        assertTrue(empty.registeredAuthMethods().isEmpty())
        val store = registeredStore()
        val manager = fixture.manager(store)
        assertTrue(error { manager.updatePushRegistration(NEW_TOKEN) }.isGeneralError())
        assertEquals(TOKEN, store.state.accounts.single().token)
        fixture.intercept = { _, _ -> null }
        val session = manager.handlePushNotification(auth()).single()
        fixture.intercept = { operation, _ -> if (operation == "PhoneAppPinValidation") validationOnly else null }
        assertTrue(error { manager.respond(session, MfaAction.Approve("42")) }.isGeneralError())
        assertTrue(error { manager.respond(session, MfaAction.Deny) }.isInvalidChallenge())
    }

    @Test
    fun `push host matching ignores DNS case for both enrollment and authentication`() = runBlocking {
        val fixture = MfaTestFixture()
        val manager = fixture.manager()
        manager.updatePushRegistration(TOKEN)
        val enrollment = async { manager.registerAuthMethod(registration()) }
        fixture.await("ActivateNew")
        manager.handlePushNotification(validation() + ("url" to HOST.uppercase()))
        assertEquals(enrollment.await().registrationId, manager.handlePushNotification(auth()).single().registrationId)
    }

    @Test
    fun `a successful operation cannot override a missing or nonzero envelope error code`() = runBlocking {
        val fixture = MfaTestFixture()
        val client = MfaServiceClient(fixture, PACKAGE, "1", "16", "Synthetic")
        val endpoint = URI("https://$HOST/pad")
        for (code in listOf(null, "10")) {
            fixture.intercept = { op, _ ->
                fixture.soap(op, listOf(MfaXml("ConfirmActivationResult", "true"),
                    MfaXml("phoneAppDetailId", account().id)), errorCode = code)
            }
            assertTrue(runCatching { client.activation("ConfirmActivation", endpoint, emptyList()) }
                .exceptionOrNull() is MfaProtocolException)
            val errorId = code?.let { "<error-id>$it</error-id>" }.orEmpty()
            val body = """<pfpMessage version="1.6"><response><status disposition="success">$errorId</status>
                <phoneAppPinValidationResponse><validationResult>6</validationResult></phoneAppPinValidationResponse>
                </response></pfpMessage>"""
            fixture.intercept = { _, _ -> MfaWireResponse(200, body.toByteArray()) }
            assertTrue(runCatching { client.phoneApp("PhoneAppPinValidation", endpoint, emptyList()) }
                .exceptionOrNull() is MfaProtocolException)
        }
    }

    @Test
    fun `a namespaced mode does not establish the authentication policy`() = runBlocking {
        val fixture = MfaTestFixture()
        fixture.responseFields = { _, fields ->
            fields.map {
                if (it.name == "phoneAppInfo") MfaXml(it.name, children = it.children,
                    attributes = mapOf("xmlns:ext" to "urn:extension", "ext:mode" to "standard")) else it
            }
        }
        val manager = fixture.manager(registeredStore())
        assertEquals("UNSUPPORTED_POLICY", error { manager.handlePushNotification(auth()) }.errorMessage)
    }

    @Test
    fun `wire parsing rejects transport-only success malformed duplicate and hostile XML`() = runBlocking {
        val fixture = MfaTestFixture()
        val client = MfaServiceClient(fixture, PACKAGE, "1", "16", "Synthetic")
        val invalid = listOf(
            "<pfpMessage><response><status disposition=\"success\"><error-id>0</error-id></status></response></pfpMessage>",
            "<pfpMessage><response><status disposition=\"success\"/><status disposition=\"failure\"/></response></pfpMessage>",
            "<pfpMessage><response><status xmlns=\"urn:unexpected\" disposition=\"success\"/>" +
                "<phoneAppCheckForAuthenticationResponse/></response></pfpMessage>",
            "<pfpMessage xmlns:ext=\"urn:extension\"><response><status ext:disposition=\"success\">" +
                "<error-id>0</error-id></status><phoneAppCheckForAuthenticationResponse/></response></pfpMessage>",
            "<!DOCTYPE a [<!ENTITY x SYSTEM 'file:///sensitive'>]><a>&x;</a>",
            "<pfpMessage><response><status disposition=\"success\"><error-id>0</error-id></status><phoneAppCheckForAuthenticationResponse>" +
                "<checkForAuthenticationResult>1</checkForAuthenticationResult>" +
                "<eeidContractValidation workflowExecuted=\"false\"/>" +
                "</phoneAppCheckForAuthenticationResponse></response></pfpMessage>"
        )
        for (body in invalid) {
            fixture.intercept = { _, _ -> MfaWireResponse(200, body.toByteArray()) }
            assertTrue(runCatching { client.phoneApp("PhoneAppCheckForAuthentication",
                URI("https://$HOST/pad"), emptyList()) }.exceptionOrNull() is MfaProtocolException)
        }
        for (status in listOf(204, 301, 400, 401, 500)) {
            fixture.intercept = { _, _ -> MfaWireResponse(status, ByteArray(0)) }
            assertTrue(runCatching { client.phoneApp("PhoneAppCheckForAuthentication",
                URI("https://$HOST/pad"), emptyList()) }.exceptionOrNull() is MfaProtocolException)
        }
        assertTrue(runCatching { MfaXml.parse(ByteArray(MfaXml.LIMIT + 1)) }.isFailure)
    }

    @Test
    fun `routing preserves query and rejects non-allowlisted or ambiguous URLs`() {
        val url = "https://$HOST$ACTIVATION_PATH?route=synthetic&test=false"
        assertEquals(url, MfaActivationParser.parse(MfaRegistrationParameters.Activation("code", url, CUSTOMER_APP_ID, expected())).endpoint.toString())
        assertEquals("https://$HOST$CALLBACK_PATH?route=synthetic",
            MfaEndpointPolicy.notification("$HOST$CALLBACK_PATH?route=synthetic").toString())
        assertEquals("https://$HOST$CALLBACK_PATH?route=synthetic",
            MfaEndpointPolicy.notification("$HOST?route=synthetic").toString())
        for (endpoint in listOf("http://$HOST/pad", "https://evil.invalid/pad",
            "https://$HOST.evil.invalid/pad", "https://user@$HOST/pad", "https://$HOST/a/../pad",
            "https://$HOST/%2e%2e/pad", "https://$HOST:444/pad", "https://$HOST/pad#fragment")) {
            assertTrue(endpoint, runCatching { MfaEndpointPolicy.service(endpoint) }.isFailure)
        }
    }

    @Test
    fun `EEID callbacks accept only the confirmed MobileAppCommunicator path as supplied`() {
        for (supplied in listOf("https://$HOST$CALLBACK_PATH", "$HOST$CALLBACK_PATH/?su=1",
            "https://$HOST${CALLBACK_PATH.uppercase()}?su=1&ts=2")) {
            val expected = if (supplied.startsWith("https://")) supplied else "https://$supplied"
            assertEquals(expected, MfaEndpointPolicy.notification(supplied).toString())
        }
        for (path in listOf("/mac/MobileAppCommunicator.svc", "/mac/MobileAppCommunicator.svc/", "/pad",
            "/eeid/mac/MobileAppCommunicator.svc/extra", "/eeid/mac/Other.svc", "/eeid/mac/MobileAppCommunicator.svc//",
            "/x/eeid/mac/MobileAppCommunicator.svc")) {
            assertEquals(path, "UNTRUSTED_ENDPOINT", runCatching {
                MfaEndpointPolicy.notification("$HOST$path?su=1")
            }.exceptionOrNull()?.let { (it as MfaProtocolException).code.name })
        }
    }

    @Test
    fun `legacy callback URL in a sign-in push or poll response is rejected without a fetch`() = runBlocking {
        val legacy = "$HOST/mac/MobileAppCommunicator.svc/?su=1&ignored=ignored"
        val fixture = MfaTestFixture()
        val manager = fixture.manager(registeredStore())
        assertEquals("UNTRUSTED_ENDPOINT", error { manager.handlePushNotification(auth() + ("url" to legacy)) }.errorMessage)
        assertTrue(fixture.requests.isEmpty())
        fixture.responseFields = { op, fields ->
            if (op == "PhoneAppCheckForAuthentication") fields.filterNot { it.name == "padUrl" } +
                MfaXml("padUrl", legacy) else fields
        }
        assertEquals("UNTRUSTED_ENDPOINT", error { manager.pullPendingNotifications() }.errorMessage)
        assertEquals(listOf("PhoneAppCheckForAuthentication"), operations(fixture))
    }

    @Test
    fun `restored tap rejects legacy or missing callback paths without rewriting them`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = registeredStore()
        val tap = fixture.manager(store).handlePushNotification(auth()).single().notificationData
        val route = store.state.routes.getValue(GUID)
        val before = fixture.requests.size
        for (path in listOf("/mac/MobileAppCommunicator.svc", "/pad", "")) {
            val saved = route.copy(endpoint = "https://$HOST$path?route=old")
            store.state = store.state.copy(routes = mapOf(GUID to saved))
            val failure = error { fixture.manager(store).handlePushNotification(tap) }
            assertEquals("UNTRUSTED_ENDPOINT", failure.errorMessage)
            assertTrue(failure.registrationIdsRequiringReenrollment.isEmpty())
            assertEquals(saved, store.state.routes[GUID])
            assertEquals(before, fixture.requests.size)
        }
    }

    @Test
    fun `saved legacy route cannot be used for polling or V2 Start`() = runBlocking {
        val legacy = account().copy(endpoint = "https://$HOST/pad")
        val store = MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(legacy)))
        val fixture = MfaTestFixture()
        val manager = fixture.manager(store)
        assertEquals("UNTRUSTED_ENDPOINT", error { manager.pullPendingNotifications() }.errorMessage)
        assertEquals("UNTRUSTED_ENDPOINT", error { manager.updatePushRegistration(NEW_TOKEN) }.errorMessage)
        assertTrue(fixture.requests.isEmpty())
        assertTrue(store.state.blockedTokenUpdates.isEmpty())
    }

    @Test
    fun `activation accepts only the EEID activatev2 route`() {
        fun parse(url: String) = MfaActivationParser.parse(MfaRegistrationParameters.Activation("code", url, CUSTOMER_APP_ID, expected()))
        assertEquals("https://$HOST$ACTIVATION_PATH?su=1",
            parse("https://$HOST/eeid/activatev2/123456789/SASPUBTEST?su=1").endpoint.toString())
        for (path in listOf("", "/PfPaWs.asmx", "/service/PfPaWs.asmx", "/activatev2/1/T/PfPaWs.asmx",
            "/eeid/activatev2/1/PfPaWs.asmx", "/eeid/activatev2/1/T/extra/PfPaWs.asmx",
            "/eeid/mac/MobileAppCommunicator.svc")) {
            assertEquals(path, "UNTRUSTED_ENDPOINT", runCatching { parse("https://$HOST$path") }
                .exceptionOrNull()?.let { (it as MfaProtocolException).code.name })
        }
    }

    @Test
    fun `callback preserves committed registration when cancellation occurs during save`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = MemoryMfaStore()
        val manager = fixture.manager(store)
        manager.updatePushRegistration(TOKEN)
        val completed = CompletableDeferred<Result<MfaRegistrationResult>>()
        val operation = manager.registerAuthMethod(registration(), object : MfaCallback<MfaRegistrationResult> {
            override fun onSuccess(result: MfaRegistrationResult) { completed.complete(Result.success(result)) }
            override fun onError(exception: Exception) { completed.complete(Result.failure(exception)) }
        })
        fixture.await("ActivateNew")
        store.beforeSave = { if (it.accounts.isNotEmpty()) operation.cancel() }
        manager.handlePushNotification(validation())
        assertEquals(account().display(), withTimeout(5_000) { completed.await() }.getOrThrow())
        assertEquals(account().display(), store.state.accounts.single().display())
    }

    @Test
    fun `validation timeout and service rejection retain conservative update guard`() = runBlocking {
        val fixture = MfaTestFixture()
        val store = registeredStore()
        val manager = fixture.manager(store, timeout = 25)
        assertTrue(error { manager.updatePushRegistration(NEW_TOKEN) }.isGeneralError())
        assertEquals(TOKEN, store.state.accounts.single().token)
        assertTrue(store.state.blockedTokenUpdates.contains(account().id))
        val failure = error { manager.updatePushRegistration(NEW_TOKEN) }
        assertTrue(failure.isGeneralError())
        assertEquals(1, fixture.requests.size)
    }

    @Test
    fun `duplicate concurrent decisions submit only once`() = runBlocking {
        val fixture = MfaTestFixture()
        val manager = fixture.manager(registeredStore())
        val session = manager.handlePushNotification(auth()).single()
        val first = async { runCatching { manager.respond(session, MfaAction.Approve("42")) } }
        val second = async { runCatching { manager.respond(session, MfaAction.Deny) } }
        val results = listOf(first.await(), second.await())
        assertEquals(1, results.count { it.isSuccess })
        assertTrue((results.single { it.isFailure }.exceptionOrNull() as MfaSdkException).isInvalidChallenge())
        assertEquals(1, operations(fixture).count {
            it in setOf("PhoneAppPinValidation", "PhoneAppAuthenticationResult")
        })
    }

    @Test
    fun `wire failure correlation matches operation request without sensitive text`() = runBlocking {
        val fixture = MfaTestFixture()
        fixture.intercept = { _, _ -> throw IllegalStateException("credential-bearing detail") }
        val manager = fixture.manager(registeredStore())
        val failure = error { manager.pullPendingNotifications() }
        assertEquals(fixture.requests.single().headers["client-request-id"], failure.correlationId)
        assertFalse(failure.toString().contains("credential-bearing"))
    }

    private fun registeredStore() = MemoryMfaStore(MfaStoredState(token = TOKEN, accounts = listOf(account())))

    private fun MfaWireRequest.fields() = MfaXml.parse(body).child("request").children.single()

    private fun operations(fixture: MfaTestFixture): List<String> = fixture.requests.map {
        it.headers["x-ms-mac-action"] ?: MfaXml.parse(it.body).child("Body").children.single().name
    }

    private suspend fun error(block: suspend () -> Any?): MfaSdkException {
        val result = runCatching { block() }.exceptionOrNull()
        assertTrue("Expected a sanitized MFA failure, got $result", result is MfaSdkException)
        assertNull(result?.cause)
        return result as MfaSdkException
    }
}
