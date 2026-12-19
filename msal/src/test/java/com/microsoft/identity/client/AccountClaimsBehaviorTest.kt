// Copyright (c) Microsoft Corporation.
// All rights reserved.
// Licensed under the MIT License.

package com.microsoft.identity.client

import com.microsoft.identity.common.java.util.SchemaUtil.MISSING_FROM_THE_TOKEN_RESPONSE
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Exercises account identity precedence and issuer-derived authority behavior. */
@RunWith(RobolectricTestRunner::class)
class AccountClaimsBehaviorTest {
    @Test
    fun id_clientInfoPreservesB2CPolicySuffixInsteadOfUsingOidClaim() {
        val account = Account(
            ClassicMsalTestData.clientInfo("object-id-policy", "tenant"),
            ClassicMsalTestData.token("oid" to "object-id")
        )
        account.setTenantId("tenant")

        assertEquals("object-id-policy", account.id)
        assertEquals("object-id-policy.tenant", account.homeAccountId)
    }

    @Test
    fun id_malformedClientInfoFallsBackToIdToken() {
        val account = Account(
            ClassicMsalTestData.encode("not-json"),
            ClassicMsalTestData.token("oid" to "token-object")
        )

        assertEquals("token-object", account.id)
        assertEquals("token-object", account.claims?.get("oid"))
    }

    @Test
    fun id_missingOidFallsBackToHomeAccountIdForLegacyWorkplaceAccount() {
        val account = Account(null, ClassicMsalTestData.token("tid" to "tenant"))
        account.setHomeAccountId("workplace-user.tenant")

        assertEquals("workplace-user", account.id)
    }

    @Test
    fun id_emptyClientInfoUidFallsBackToHomeAccountId() {
        val account = Account(ClassicMsalTestData.clientInfo(""), null)
        account.setHomeAccountId("cached-user.tenant")

        assertEquals("cached-user", account.id)
    }

    @Test
    fun id_withoutAnyIdentityReturnsMissingSentinel() {
        val account = Account(null, null)

        assertEquals(MISSING_FROM_THE_TOKEN_RESPONSE, account.id)
        assertEquals(MISSING_FROM_THE_TOKEN_RESPONSE, account.username)
        assertEquals(MISSING_FROM_THE_TOKEN_RESPONSE, account.authority)
    }

    @Test
    fun username_prefersPreferredUsernameOverEmailAndUpn() {
        val account = Account(null, ClassicMsalTestData.token(
            "preferred_username" to "preferred@example.com",
            "email" to "email@example.com",
            "upn" to "upn@example.com"
        ))

        assertEquals("preferred@example.com", account.username)
    }

    @Test
    fun username_usesEmailWhenPreferredUsernameIsEmpty() {
        val account = Account(null, ClassicMsalTestData.token(
            "preferred_username" to "",
            "email" to "email@example.com",
            "upn" to "upn@example.com"
        ))

        assertEquals("email@example.com", account.username)
    }

    @Test
    fun authority_ciamIssuerUsesCustomEnvironmentAndTenantId() {
        val account = Account(null, ClassicMsalTestData.token(
            "iss" to "https://tenant.ciamlogin.com/issuer-tenant/v2.0"
        ))
        account.setEnvironment("https://login.example.com/")
        account.setTenantId("configured-tenant")

        assertEquals("https://login.example.com/configured-tenant", account.authority)
    }

    @Test
    fun authority_ciamIssuerWithoutEnvironmentIsReturnedUnchanged() {
        val issuer = "https://tenant.ciamlogin.com/issuer-tenant/v2.0"
        val account = Account(null, ClassicMsalTestData.token("iss" to issuer))
        account.setTenantId("configured-tenant")

        assertEquals(issuer, account.authority)
    }

    @Test
    fun authority_aadIssuerIsNotRewrittenUsingEnvironment() {
        val issuer = "https://login.microsoftonline.com/token-tenant/v2.0"
        val account = Account(null, ClassicMsalTestData.token("iss" to issuer))
        account.setEnvironment("login.example.com")
        account.setTenantId("different-tenant")

        assertEquals(issuer, account.authority)
    }

    @Test
    fun authority_emptyIssuerUsesMissingSentinel() {
        val account = Account(null, ClassicMsalTestData.token("iss" to ""))

        assertEquals(MISSING_FROM_THE_TOKEN_RESPONSE, account.authority)
    }

    @Test
    fun tenantProfile_usesTokenTenantRatherThanAssignedHomeTenant() {
        val profile = TenantProfile(null, ClassicMsalTestData.token(
            "oid" to "guest-object",
            "tid" to "guest-tenant"
        ))
        profile.setTenantId("home-tenant")

        assertEquals("guest-tenant", profile.tenantId)
        assertEquals("guest-object", profile.id)
        assertEquals("", TenantProfile(null, null).tenantId)
        assertEquals("", TenantProfile(null, ClassicMsalTestData.token("oid" to "guest")).tenantId)
    }
}
