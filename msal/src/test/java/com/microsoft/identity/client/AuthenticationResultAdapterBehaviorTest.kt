// Copyright (c) Microsoft Corporation.
// All rights reserved.
// Licensed under the MIT License.

package com.microsoft.identity.client

import com.microsoft.identity.client.claims.ClaimsRequest
import com.microsoft.identity.common.java.cache.ICacheRecord
import com.microsoft.identity.common.java.dto.AccessTokenRecord
import com.microsoft.identity.common.java.result.ILocalAuthenticationResult
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import java.util.Locale
import java.util.UUID

/** Covers partial-consent recovery and cache-to-public-result conversion. */
@RunWith(RobolectricTestRunner::class)
class AuthenticationResultAdapterBehaviorTest {
    @Test
    fun declinedScopes_comparesCaseInsensitivelyAndDeduplicatesRequests() {
        val declined = AuthenticationResultAdapter.getDeclinedScopes(
            listOf("USER.READ", "openid", "extra.granted"),
            listOf("User.Read", "MAIL.READ", "Mail.Read", "Files.Read")
        )

        assertEquals(setOf("mail.read", "files.read"), declined.toSet())
        assertEquals(2, declined.size)
    }

    @Test
    fun declinedScopes_normalizesIndependentlyOfDeviceLocale() {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))

            val declined = AuthenticationResultAdapter.getDeclinedScopes(
                listOf("ITEM.READ"),
                listOf("item.read", "FILES.READ")
            )

            assertEquals(listOf("files.read"), declined)
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun declinedScopes_noGrantsReturnsAllUniqueRequestedScopes() {
        val declined = AuthenticationResultAdapter.getDeclinedScopes(
            emptyList(), listOf("User.Read", "USER.READ", "Mail.Read")
        )

        assertEquals(setOf("user.read", "mail.read"), declined.toSet())
        assertEquals(2, declined.size)
    }

    @Test
    fun declinedScopes_allRequestsGrantedDoesNotTreatExtraGrantsAsDeclined() {
        assertTrue(AuthenticationResultAdapter.getDeclinedScopes(
            listOf("User.Read", "Mail.Read"), listOf("user.read")
        ).isEmpty())
        assertTrue(AuthenticationResultAdapter.getDeclinedScopes(
            listOf("User.Read"), emptyList()
        ).isEmpty())
    }

    @Test
    fun declinedScopeException_silentRequestRetainsAccountCallbackClaimsAndRefreshPolicy() {
        val account = Account(null, null)
        val callback = Mockito.mock(SilentAuthenticationCallback::class.java)
        val claims = ClaimsRequest.getClaimsRequestFromJsonString(
            """{"access_token":{"deviceid":{"essential":true}}}"""
        )
        val request = AcquireTokenSilentParameters.Builder()
            .withScopes(listOf("User.Read", "Mail.Read"))
            .fromAuthority("https://login.microsoftonline.com/tenant")
            .forAccount(account)
            .withCallback(callback)
            .withClaims(claims)
            .forceRefresh(true)
            .build()
        val result = localResult(emptyList(), arrayOf("User.Read"))

        val exception = AuthenticationResultAdapter.declinedScopeExceptionFromResult(
            result, listOf("mail.read"), request
        )
        val retry = exception.silentParametersForGrantedScopes

        assertSame(request, retry)
        assertEquals(listOf("User.Read"), retry.scopes)
        assertEquals(listOf("User.Read"), exception.grantedScopes)
        assertEquals(listOf("mail.read"), exception.declinedScopes)
        assertSame(account, retry.account)
        assertSame(callback, retry.callback)
        assertSame(claims, retry.claimsRequest)
        assertTrue(retry.forceRefresh)
        assertEquals("https://login.microsoftonline.com/tenant", retry.authority)
    }

    @Test
    fun declinedScopeException_interactiveRequestBuildsSilentRetryForGrantedScopesOnly() {
        val callback = Mockito.mock(AuthenticationCallback::class.java)
        val claims = ClaimsRequest()
        val request = AcquireTokenParameters.Builder()
            .withScopes(listOf("User.Read", "Mail.Read"))
            .withClaims(claims)
            .withCallback(callback)
            .fromAuthority("https://login.microsoftonline.com/guest-tenant")
            .build()
        val result = localResult(listOf(
            ClassicMsalTestData.record(localId = "guest-object", realm = "guest-tenant"),
            ClassicMsalTestData.record()
        ), arrayOf("User.Read"))

        val exception = AuthenticationResultAdapter.declinedScopeExceptionFromResult(
            result, listOf("mail.read"), request
        )
        val retry = exception.silentParametersForGrantedScopes

        assertEquals(listOf("User.Read"), retry.scopes)
        assertEquals(listOf("User.Read", "Mail.Read"), request.scopes)
        assertSame(callback, retry.callback)
        assertSame(claims, retry.claimsRequest)
        assertEquals(request.authority, retry.authority)
        assertEquals("home-user", retry.account.id)
        assertEquals(
            "guest-object",
            (retry.account as IMultiTenantAccount).tenantProfiles.getValue("guest-tenant").id
        )
        assertFalse(retry.forceRefresh)
    }

    @Test
    fun silentParametersFromInteractive_canRecoverGuestWithoutHomeTenantToken() {
        val callback = Mockito.mock(AuthenticationCallback::class.java)
        val request = AcquireTokenParameters.Builder()
            .withScopes(listOf("User.Read"))
            .withCallback(callback)
            .fromAuthority("https://login.microsoftonline.com/guest-tenant")
            .build()
        val result = localResult(listOf(
            ClassicMsalTestData.record(localId = "guest-object", realm = "guest-tenant")
        ), arrayOf("User.Read"))

        val retry = TokenParametersAdapter.silentParametersFromInteractive(request, result)

        assertEquals("home-user", retry.account.id)
        assertNull(retry.account.idToken)
        assertEquals("guest-tenant", (retry.account as IMultiTenantAccount)
            .tenantProfiles.getValue("guest-tenant").tenantId)
        assertSame(callback, retry.callback)
        assertEquals(request.scopes, retry.scopes)
        assertEquals(request.authority, retry.authority)
        assertNull(retry.claimsRequest)
    }

    @Test
    fun adapt_convertsAccessTokenSchemeExpiryAndWhitespaceSeparatedScopes() {
        val accessToken = AccessTokenRecord().apply {
            secret = "test-access-token"
            accessTokenType = "PoP"
            expiresOn = "1700000000"
            target = "User.Read\tMail.Read openid"
        }
        val result = localResult(
            listOf(ClassicMsalTestData.record(accessToken = accessToken)),
            arrayOf("unused-local-scope")
        )
        val correlationId = UUID.fromString("12345678-1234-1234-1234-123456789abc")
        Mockito.`when`(result.correlationId).thenReturn(correlationId.toString())

        val adapted = AuthenticationResultAdapter.adapt(result)

        assertEquals("PoP test-access-token", adapted.authorizationHeader)
        assertEquals("PoP", adapted.authenticationScheme)
        assertEquals("test-access-token", adapted.accessToken)
        assertEquals(1700000000000L, adapted.expiresOn.time)
        assertArrayEquals(arrayOf("User.Read", "Mail.Read", "openid"), adapted.scope)
        assertEquals(correlationId, adapted.correlationId)
        assertEquals("home-user", adapted.account.id)
    }

    @Test
    fun adapt_usesRecentlyAuthorizedGuestTenantForTokenButHomeIdentityForAccount() {
        val accessToken = AccessTokenRecord().apply {
            secret = "guest-token"
            accessTokenType = "Bearer"
            expiresOn = "1700000000"
            target = "User.Read"
        }
        val result = localResult(listOf(
            ClassicMsalTestData.record(
                localId = "guest-object", realm = "guest-tenant", accessToken = accessToken
            ),
            ClassicMsalTestData.record()
        ), arrayOf("User.Read"))

        val adapted = AuthenticationResultAdapter.adapt(result)

        assertEquals("guest-tenant", adapted.tenantId)
        assertEquals("home-tenant", adapted.account.tenantId)
        assertEquals("home-user", adapted.account.id)
        assertEquals("Bearer guest-token", adapted.authorizationHeader)
        assertEquals("guest-object", (adapted.account as IMultiTenantAccount)
            .tenantProfiles.getValue("guest-tenant").id)
    }

    private fun localResult(
        records: List<ICacheRecord>,
        scopes: Array<String>
    ): ILocalAuthenticationResult {
        val result = Mockito.mock(ILocalAuthenticationResult::class.java)
        Mockito.`when`(result.cacheRecordWithTenantProfileData).thenReturn(records)
        Mockito.`when`(result.scope).thenReturn(scopes)
        return result
    }
}
