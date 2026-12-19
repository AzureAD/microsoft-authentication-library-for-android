// Copyright (c) Microsoft Corporation.
// All rights reserved.
// Licensed under the MIT License.

package com.microsoft.identity.client

import com.microsoft.identity.common.java.providers.oauth2.OAuth2TokenCache
import com.microsoft.identity.common.java.util.SchemaUtil.MISSING_FROM_THE_TOKEN_RESPONSE
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner

/** Covers reconstruction of home and guest identities from cache records. */
@RunWith(RobolectricTestRunner::class)
class AccountAdapterBehaviorTest {
    @Test
    fun adapt_associatesGuestProfilesOnlyWithTheirHomeAccount() {
        val firstHome = ClassicMsalTestData.record(clientInfo = ClassicMsalTestData.clientInfo())
        val secondHome = ClassicMsalTestData.record(
            homeId = "second-user.second-tenant",
            localId = "second-user",
            realm = "second-tenant"
        )
        val guest = ClassicMsalTestData.record(localId = "guest-object", realm = "guest-tenant")
        val records = listOf(guest, secondHome, firstHome)

        val accounts = AccountAdapter.adapt(records).associateBy { it.id }
        val first = accounts.getValue("home-user") as MultiTenantAccount
        val second = accounts.getValue("second-user") as IMultiTenantAccount

        assertEquals(2, accounts.size)
        assertEquals("home-tenant", first.tenantId)
        assertEquals(ClassicMsalTestData.HOME_ID, first.homeAccountId)
        assertEquals(setOf("guest-tenant"), first.tenantProfiles.keys)
        val profile = first.tenantProfiles.getValue("guest-tenant") as TenantProfile
        assertEquals("guest-object", profile.id)
        assertEquals("guest-tenant", profile.tenantId)
        assertEquals(ClassicMsalTestData.ENVIRONMENT, profile.environment)
        assertTrue(second.tenantProfiles.isEmpty())
        assertEquals(3, records.size)
    }

    @Test
    fun adapt_bucketsRootlessGuestsByHomeIdentity() {
        val first = ClassicMsalTestData.record(localId = "guest-one", realm = "tenant-one")
        val second = ClassicMsalTestData.record(localId = "guest-two", realm = "tenant-two")
        val unrelated = ClassicMsalTestData.record(
            homeId = "another-user.another-tenant",
            localId = "guest-three",
            realm = "tenant-three"
        )

        val accounts = AccountAdapter.adapt(listOf(first, unrelated, second)).associateBy { it.id }
        val root = accounts.getValue("home-user") as MultiTenantAccount

        assertEquals(2, accounts.size)
        assertEquals("home-tenant", root.tenantId)
        assertEquals(ClassicMsalTestData.ENVIRONMENT, root.environment)
        assertNull(root.claims)
        assertNull(root.idToken)
        assertEquals(MISSING_FROM_THE_TOKEN_RESPONSE, root.username)
        assertEquals(setOf("tenant-one", "tenant-two"), root.tenantProfiles.keys)
        assertEquals("guest-one", root.tenantProfiles.getValue("tenant-one").id)
        assertEquals("guest-two", root.tenantProfiles.getValue("tenant-two").id)
        assertEquals(
            setOf("tenant-three"),
            (accounts.getValue("another-user") as IMultiTenantAccount).tenantProfiles.keys
        )
    }

    @Test
    fun adapt_doesNotLetGuestClientInfoOverrideTenantLocalObjectId() {
        val guest = ClassicMsalTestData.record(
            localId = "guest-object",
            realm = "guest-tenant",
            clientInfo = ClassicMsalTestData.clientInfo()
        )
        val home = ClassicMsalTestData.record(clientInfo = ClassicMsalTestData.clientInfo())

        val root = AccountAdapter.adapt(listOf(home, guest)).single() as IMultiTenantAccount

        assertEquals("home-user", root.id)
        assertEquals("guest-object", root.tenantProfiles.getValue("guest-tenant").id)
    }

    @Test
    fun adapt_fallsBackToV1IdTokenWhenV2TokenIsAbsent() {
        val rawV1Token = ClassicMsalTestData.rawToken(
            "oid" to "home-user",
            "tid" to "home-tenant",
            "upn" to "legacy@example.com"
        )
        val record = ClassicMsalTestData.record(rawIdToken = null, rawV1IdToken = rawV1Token)

        val account = AccountAdapter.adapt(listOf(record)).single()

        assertEquals("home-user", account.id)
        assertEquals("legacy@example.com", account.username)
        assertEquals(rawV1Token, account.idToken)
    }

    @Test
    fun adapt_prefersV2IdTokenWhenBothVersionsExist() {
        val record = ClassicMsalTestData.record(rawV1IdToken = "invalid-unused-v1-token")

        val account = AccountAdapter.adapt(listOf(record)).single()

        assertEquals(record.idToken.secret, account.idToken)
        assertEquals("test@example.com", account.username)
    }

    @Test
    fun adapt_restoresIdentityWithoutAnIdTokenFromHomeAccountId() {
        val account = AccountAdapter.adapt(
            listOf(ClassicMsalTestData.record(rawIdToken = null))
        ).single() as MultiTenantAccount

        assertEquals("home-user", account.id)
        assertEquals(ClassicMsalTestData.HOME_ID, account.homeAccountId)
        assertNull(account.claims)
        assertNull(account.idToken)
        assertEquals(MISSING_FROM_THE_TOKEN_RESPONSE, account.authority)
    }

    @Test
    fun adapt_skipsIncompleteRecordsWithoutLocalAccountId() {
        val incomplete = ClassicMsalTestData.record(localId = null)
        val complete = ClassicMsalTestData.record()

        val accounts = AccountAdapter.adapt(listOf(incomplete, complete))

        assertEquals(1, accounts.size)
        assertEquals("home-user", accounts.single().id)
        assertTrue((accounts.single() as IMultiTenantAccount).tenantProfiles.isEmpty())
    }

    @Test
    fun adapt_reportsCorruptCachedIdTokenRatherThanReturningPartialIdentity() {
        try {
            AccountAdapter.adapt(listOf(ClassicMsalTestData.record(rawIdToken = "not-a-jwt")))
            fail("Corrupt cached ID tokens must not produce an account")
        } catch (exception: IllegalStateException) {
            assertEquals("Failed to restore IdToken", exception.message)
        }
    }

    @Test
    fun adapt_doesNotExposeMutableTenantProfileMap() {
        val account = AccountAdapter.adapt(listOf(
            ClassicMsalTestData.record(),
            ClassicMsalTestData.record(localId = "guest", realm = "guest-tenant")
        )).single() as IMultiTenantAccount

        try {
            (account.tenantProfiles as MutableMap<String, ITenantProfile>).clear()
            fail("Callers must not be able to remove reconstructed tenant profiles")
        } catch (exception: UnsupportedOperationException) {
            assertEquals(setOf("guest-tenant"), account.tenantProfiles.keys)
        }
    }

    @Test
    fun getAccountInternal_usesHomeIdAndRealmButWildcardsEnvironment() {
        val cache = Mockito.mock(OAuth2TokenCache::class.java)
        val expected = ClassicMsalTestData.record().account
        Mockito.`when`(
            cache.getAccount(null, "client-id", ClassicMsalTestData.HOME_ID, "guest-tenant")
        ).thenReturn(expected)

        assertSame(expected, AccountAdapter.getAccountInternal(
            "client-id", cache, ClassicMsalTestData.HOME_ID, "guest-tenant"
        ))
        Mockito.verify(cache).getAccount(
            null, "client-id", ClassicMsalTestData.HOME_ID, "guest-tenant"
        )
    }

    @Test
    fun getAccountInternal_emptyHomeIdDoesNotQueryCache() {
        val cache = Mockito.mock(OAuth2TokenCache::class.java)

        assertNull(AccountAdapter.getAccountInternal("client-id", cache, "", null))

        Mockito.verifyNoInteractions(cache)
    }
}
