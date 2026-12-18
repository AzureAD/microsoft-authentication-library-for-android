// Copyright (c) Microsoft Corporation. All rights reserved.
// Licensed under the MIT License.
package com.microsoft.identity.mfa.sample

import com.microsoft.identity.client.tokenprovider.TokenProviderParameters
import com.microsoft.identity.client.tokenprovider.TokenProviderResult
import com.microsoft.identity.nativeauth.mfa.MfaExpectedAccount
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import java.util.Date

internal const val CUSTOMER = "11111111-1111-1111-1111-111111111111"
internal val alice = MfaExpectedAccount("22222222-2222-2222-2222-222222222222",
    "33333333-3333-3333-3333-333333333333", "alice@example.invalid")
internal val enrollment = Enrollment(CUSTOMER, alice)

class AccountActionsTest {
    @Test fun `browser can receive refresh then decision without allowing another account operation`() = runBlocking {
        val operations = SampleOperations(this) { throw it }
        val browser = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()
        operations.browser { browser.await() }
        operations.request { calls.add("refresh") }
        operations.request { fail("duplicate refresh") }
        yield()
        assertEquals(listOf("refresh"), calls)
        assertFalse(operations.canChangeAccount)
        operations.browser { fail("duplicate browser") }
        operations.enrollment { fail("enrollment during authorization") }
        operations.request { calls.add("decision") }
        operations.request { fail("duplicate decision") }
        yield()
        assertEquals(listOf("refresh", "decision"), calls)
        browser.complete(Unit)
        yield()
        assertTrue(operations.canChangeAccount)
    }

    @Test fun `browser cancellation does not release an ongoing request`() = runBlocking {
        val operations = SampleOperations(this) { throw it }
        val browser = CompletableDeferred<Unit>()
        val decision = CompletableDeferred<Unit>()
        operations.browser { browser.await() }
        operations.request { decision.await() }
        yield()
        browser.cancel()
        yield()
        assertFalse(operations.canChangeAccount)
        assertTrue(operations.requestBusy.value)
        decision.complete(Unit)
        yield()
        assertTrue(operations.canChangeAccount)
        operations.enrollment { }
        operations.browser { fail("authorization during enrollment") }
        operations.request { fail("request during enrollment") }
    }

    private val request = TokenProviderParameters("https://login.microsoftonline.com/${alice.tenantId}",
        listOf("https://graph.microsoft.com/UserAuthenticationMethod.ReadWrite"),
        """{"access_token":{"amr":{"essential":true,"values":["ngcmfa"]}}}""",
        alice.tenantId, alice.objectId, alice.username)

    @Test fun `both registration forms require a provisioned customer and signed in account`() {
        listOf("", "not-an-id", "00000000-0000-0000-0000-000000000000").forEach {
            assertTrue(runCatching { Enrollment(it, alice) }.isFailure)
        }
        listOf(enrollment.qr("qr"), enrollment.manual("code", "url")).forEach {
            assertEquals(CUSTOMER, it.customerAppId)
            assertEquals(alice, it.expectedAccount)
        }
    }

    @Test fun `delete must forward challenge and reject cross tenant or cross object results`() = runBlocking {
        fun result(tenant: String, user: String) = TokenProviderResult("test", Date(), request.scopes,
            tenant, user, "Bearer", "login.microsoftonline.com")
        val valid = result(alice.tenantId, alice.objectId)
        assertSame(valid, DeleteProvider { forwarded, claims ->
            assertSame(request, forwarded)
            val amr = claims.accessTokenClaimsRequested.single()
            assertEquals("amr", amr.name)
            assertEquals(true, amr.additionalInformation.essential)
            assertEquals(listOf("ngcmfa"), amr.additionalInformation.values)
            valid
        }.getAccessToken(request))
        for (wrong in listOf(result(CUSTOMER, alice.objectId), result(alice.tenantId, CUSTOMER))) {
            val error = runCatching { DeleteProvider { _, _ -> wrong }.getAccessToken(request) }.exceptionOrNull()
            assertTrue(error is WrongAccount)
        }
    }

    @Test fun `delete never opens browser with a downgraded challenge`() = runBlocking {
        var launched = false
        val invalid = TokenProviderParameters(request.authorityUrl, request.scopes, "{}",
            alice.tenantId, alice.objectId, alice.username)
        val failure = runCatching {
            DeleteProvider { _, _ -> launched = true; throw AuthCancelled() }.getAccessToken(invalid)
        }.exceptionOrNull()
        assertFalse(launched)
        assertTrue(failure is AuthFailed)
    }

    @Test fun `cancel stale row or failed delete never performs local cleanup`() = runBlocking {
        val rows = mutableListOf("a", "b")
        val calls = mutableListOf<String>()
        suspend fun remove(id: String?, fail: Boolean = false) {
            deleteConfirmed(id, rows, { calls.add(it); if (fail) throw AuthCancelled() }, { rows.remove(it) })
        }
        remove(null)
        remove("stale")
        assertTrue(calls.isEmpty())
        assertTrue(runCatching { remove("a", true) }.isFailure)
        assertEquals(listOf("a", "b"), rows)
        remove("a")
        assertEquals(listOf("b"), rows)
        assertEquals(listOf("a", "a"), calls)
    }

    @Test fun `uncertain and incomplete cleanup never report rejection or success`() {
        assertTrue(deleteFailure("SERVICE_REJECTED").startsWith("Delete failed"))
        assertTrue(deleteFailure("TRANSPORT_FAILURE").startsWith("Delete outcome unknown"))
        assertTrue(deleteFailure("STORAGE_FAILURE").contains("local cleanup"))
        assertTrue(deleteFailure(null).startsWith("Delete outcome unknown"))
    }
}
